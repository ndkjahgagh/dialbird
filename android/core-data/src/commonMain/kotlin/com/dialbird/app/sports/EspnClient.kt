package com.dialbird.app.sports

import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.net.urlEncodeFormUtf8
import okio.IOException
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.time.Clock
import kotlinx.datetime.DateTimeUnit
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

data class EspnFetchSnapshot(
    val scoreboardEventsByLeague: Map<String, List<GameEventItem>>,
    val teamSchedules: Map<String, List<GameEventItem>>,
    val allEvents: List<GameEventItem>,
    val scoresStale: Boolean,
    val lastSuccessEpochSec: Double,
)

class EspnClient(
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val baseRateLimitBackoffMs: Long = DEFAULT_RATE_LIMIT_BACKOFF_MS,
    private val maxRateLimitBackoffMs: Long = MAX_RATE_LIMIT_BACKOFF_MS,
    private val jitterMsProvider: (Long) -> Long = { maxJitter ->
        if (maxJitter <= 0L) 0L else kotlin.random.Random.nextLong(maxJitter + 1L)
    },
    internal val textFetcher: (suspend (String) -> String)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    // Include transfer in the permit lifetime so a queue of full response strings cannot build up.
    private val parseSemaphore = Semaphore(2)

    @Serializable
    private data class EspnScoreboardDto(
        val events: List<EspnEventDto>? = null,
    )

    @Serializable
    private data class EspnEventDto(
        val id: String = "",
        val date: String = "",
        val name: String = "",
        val shortName: String = "",
        val status: EspnStatusDto? = null,
        val competitions: List<EspnCompetitionDto> = emptyList(),
    )

    @Serializable
    private data class EspnCompetitionDto(
        val status: EspnStatusDto? = null,
        val competitors: List<EspnCompetitorDto> = emptyList(),
        val broadcast: String = "",
        val broadcasts: List<EspnBroadcastDto> = emptyList(),
        val geoBroadcasts: List<EspnBroadcastDto> = emptyList(),
    )

    @Serializable
    private data class EspnStatusDto(
        val period: Int = 0,
        val type: EspnStatusTypeDto? = null,
    )

    @Serializable
    private data class EspnStatusTypeDto(
        val name: String = "",
        val shortDetail: String = "",
        val detail: String = "",
        val completed: Boolean = false,
    )

    @Serializable
    private data class EspnCompetitorDto(
        val homeAway: String = "",
        val score: JsonElement? = null,
        val team: EspnTeamDto? = null,
        val curatedRank: EspnCuratedRankDto? = null,
    )

    @Serializable
    private data class EspnTeamDto(
        val id: String = "",
        val displayName: String = "",
        val shortDisplayName: String = "",
        val abbreviation: String = "",
        val location: String = "",
        val name: String = "",
        val nickname: String = "",
        val conferenceId: String = "",
    )

    @Serializable
    private data class EspnCuratedRankDto(
        val current: Int? = null,
    )

    @Serializable
    private data class EspnBroadcastDto(
        val names: List<String> = emptyList(),
        val media: EspnBroadcastMediaDto? = null,
    )

    @Serializable
    private data class EspnBroadcastMediaDto(
        val shortName: String = "",
    )

    private data class CachedDay(
        val fetchedAtMs: Long,
        val events: List<GameEventItem>,
    )

    private data class CachedStandings(
        val fetchedAtMs: Long,
        val standings: LeagueStandings,
    )

    private data class CachedBoxScore(
        val fetchedAtMs: Long,
        val boxScore: GameBoxScore,
    )

    private data class EndpointBackoffState(
        val consecutiveFailures: Int,
        val blockedUntilMs: Long,
        val lastStatusCode: Int,
        val epoch: Long = 0L,
    )

    private val requestSlots = Semaphore(4)
    private val cacheLock = SynchronizedObject()
    private var nextBackoffEpoch: Long = 0L
    private val scoreboardCache = HashMap<String, CachedDay>()
    private val teamScheduleCache = HashMap<String, CachedDay>()
    private val standingsCache = HashMap<String, CachedStandings>()
    private val boxScoreCache = HashMap<String, CachedBoxScore>()
    private val backoffByBucket = HashMap<String, EndpointBackoffState>()

    fun isEndpointBackedOff(bucketKey: String): Boolean {
        val now = nowMillis()
        return synchronized(cacheLock) {
            val state = backoffByBucket[bucketKey]
            state != null && now < state.blockedUntilMs
        }
    }

    private class HttpStatusException(val statusCode: Int) : IOException("HTTP $statusCode")

    private suspend fun fetchTextWithRateLimitBackoff(
        bucketKey: String,
        url: String,
        maxBytes: Int,
    ): String? {
        fun isBlocked(): Boolean {
            val now = nowMillis()
            return synchronized(cacheLock) {
                val state = backoffByBucket[bucketKey]
                state != null && now < state.blockedUntilMs
            }
        }
        if (isBlocked()) return null

        return try {
            var epochBeforeFetch = 0L
            val text = requestSlots.withPermit {
                if (isBlocked()) return@withPermit null
                epochBeforeFetch = synchronized(cacheLock) { backoffByBucket[bucketKey]?.epoch ?: 0L }
                val fetcher = textFetcher
                if (fetcher != null) {
                    fetcher.invoke(url)
                } else {
                    val resp = httpClient.executeRawAsync(
                        HttpRequestSpec(
                            url = url,
                            maxResponseBytes = maxBytes.toLong(),
                            allowPrivateLan = false,
                        ),
                    )
                    if (resp.code !in 200..299) {
                        throw HttpStatusException(resp.code)
                    }
                    resp.bodyText
                }
            } ?: return null
            synchronized(cacheLock) {
                val cur = backoffByBucket[bucketKey]
                // Never let an older concurrent sibling request wipe a fresher 403/429 backoff recorded mid-flight.
                if (cur != null && cur.epoch == epochBeforeFetch) {
                    backoffByBucket.remove(bucketKey)
                }
            }
            text
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            val code = extractRateLimitHttpCode(t)
            if (code == 403 || code == 429) {
                val failNow = nowMillis()
                synchronized(cacheLock) {
                    val prev = backoffByBucket[bucketKey]
                    // Do not compound consecutiveFailures for sibling concurrent requests that started before backoff engaged.
                    if (prev == null || failNow >= prev.blockedUntilMs) {
                        val nextCount = (prev?.consecutiveFailures ?: 0) + 1
                        val shift = (nextCount - 1).coerceIn(0, 6)
                        val expMs = (baseRateLimitBackoffMs * (1L shl shift)).coerceAtMost(maxRateLimitBackoffMs)
                        val maxJitter = (expMs / 5L).coerceAtMost(MAX_JITTER_MS).coerceAtLeast(0L)
                        val jitter = jitterMsProvider(maxJitter).coerceIn(0L, maxJitter)
                        backoffByBucket[bucketKey] = EndpointBackoffState(
                            consecutiveFailures = nextCount,
                            blockedUntilMs = failNow + expMs + jitter,
                            lastStatusCode = code,
                            epoch = ++nextBackoffEpoch,
                        )
                    }
                }
            }
            null
        }
    }

    suspend fun fetchMyTeamsAndLeague(
        myTeams: List<MyTeamConfig>,
        targetScoreboard: ScoreboardConfig?,
        allScoreboards: List<ScoreboardConfig>,
        forceRefresh: Boolean = false,
        enabledLeagues: Set<String> = emptySet(),
        alertOnly: Boolean = false,
    ): EspnFetchSnapshot = SyncRequests.run {
        val localTz = if (alertOnly) TimeZone.of("America/New_York") else TimeZone.currentSystemDefault()
        val nowMs = nowMillis()
        val staleCutoffMs = nowMs - CACHE_MAX_AGE_MS
        synchronized(cacheLock) {
            scoreboardCache.entries.removeAll { it.value.fetchedAtMs < staleCutoffMs }
            teamScheduleCache.entries.removeAll { it.value.fetchedAtMs < staleCutoffMs }
        }

        val localDt = Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(localTz)
        val todayDate = localDt.date
        val todayHour = localDt.hour
        // P53: Alert-only background polling only needs today (plus yesterday before 04:00 Eastern)
        // and only the leagues of followed teams.
        val dayOffsets = if (alertOnly) {
            if (todayHour < 4) listOf(-1, 0) else listOf(0)
        } else {
            listOf(-1, 0, 1)
        }
        val daysWindow = dayOffsets.map { offset ->
            val d = todayDate.plus(offset, DateTimeUnit.DAY)
            "${d.year.toString().padStart(4, '0')}${d.month.number.toString().padStart(2, '0')}${d.day.toString().padStart(2, '0')}"
        }

        val failCount = atomic(0)

        val sbToFetch = when {
            alertOnly -> {
                val myLeagueKeys = myTeams.flatMap { it.leagues }.map { it.leagueKey }.toSet()
                allScoreboards.filter { it.key in myLeagueKeys }
            }
            targetScoreboard != null -> listOf(targetScoreboard)
            else -> {
                val myLeagueKeys = myTeams.flatMap { it.leagues }.map { it.leagueKey }.toSet()
                val allowed = enabledLeagues + myLeagueKeys
                val filteredPool = allScoreboards.filter { it.key in allowed }
                val prioritized = filteredPool.filter { it.key in myLeagueKeys } + filteredPool
                prioritized.distinctBy { it.key }.take(if (enabledLeagues.isNotEmpty()) 16 else 13)
            }
        }

        val teamSchedules = HashMap<String, List<GameEventItem>>()
        val sbEventsByLeague = HashMap<String, List<GameEventItem>>()
        val mergedByGameId = HashMap<String, GameEventItem>()
        val observedAt = HashMap<String, Long>()
        var oldestFetch: Long? = null
        fun recordFetch(day: CachedDay) {
            oldestFetch = minOf(oldestFetch ?: day.fetchedAtMs, day.fetchedAtMs)
        }

        coroutineScope {
            val sbJobs = sbToFetch.map { sb ->
                async {
                    val dayLists = daysWindow.mapIndexed { dayIdx, dayStr ->
                        async {
                            val key = "${sb.key}:$dayStr"
                            val cached = synchronized(cacheLock) { scoreboardCache[key] }
                            val hasActiveWindow = cached?.events?.let { hasImminentOrLiveEvent(it, nowMs) } == true
                            val ttlMs = when {
                                forceRefresh -> 0L
                                dayIdx == 0 && (todayHour < 4 || hasActiveWindow) -> 60_000L
                                dayIdx == 1 && hasActiveWindow -> 60_000L
                                dayIdx == 2 && hasActiveWindow -> 60_000L
                                else -> 900_000L
                            }
                            if (cached != null && (nowMs - cached.fetchedAtMs) < ttlMs) {
                                return@async cached
                            }
                            val cleanSportPath = sb.sportPath.trim().trim('/')
                            if (!SAFE_SPORT_PATH_RE.matches(cleanSportPath)) {
                                return@async cached
                            }
                            val params = LinkedHashMap<String, String>().apply {
                                put("dates", dayStr)
                                put("limit", "200")
                                putAll(sb.extraParams)
                            }
                            val qs = params.entries.joinToString("&") { (k, v) ->
                                "${urlEncodeFormUtf8(k)}=${urlEncodeFormUtf8(v)}"
                            }
                            val url = "$ESPN_SITE_BASE/$cleanSportPath/scoreboard?$qs"
                        val fetched = parseSemaphore.withPermit {
                            val text = fetchTextWithRateLimitBackoff(
                                bucketKey = "scoreboard:${sb.key}",
                                url = url,
                                maxBytes = 12 * 1024 * 1024,
                            )
                            coroutineContext.ensureActive()
                            if (text != null) {
                                runCatching { parseScoreboardJson(text, sb.key, sb.label, myTeams) }
                            } else {
                                Result.failure(IllegalStateException("Unavailable"))
                            }
                        }
                            coroutineContext.ensureActive()
                            val list = fetched.getOrNull()
                            if (list != null) {
                                CachedDay(nowMs, list).also { synchronized(cacheLock) { scoreboardCache[key] = it } }
                            } else {
                                failCount.incrementAndGet()
                                cached
                            }
                        }
                    }.awaitAll().filterNotNull()
                    sb.key to dayLists
                }
            }

            val sbLeagueKeys = sbToFetch.mapTo(HashSet(sbToFetch.size)) { it.key }
            val schedJobs = myTeams.flatMap { mt ->
                mt.leagues.map { lg ->
                    async {
                        val key = "${mt.key}:${lg.leagueKey}:${lg.espnId}"
                        val cached = synchronized(cacheLock) { teamScheduleCache[key] }
                        val coveredByScoreboard = lg.leagueKey in sbLeagueKeys
                        val ttlMs = when {
                            forceRefresh -> 0L
                            !coveredByScoreboard && cached?.events?.let { hasImminentOrLiveEvent(it, nowMs) } == true -> 60_000L
                            else -> 900_000L
                        }
                        val schedule = if (cached != null && (nowMs - cached.fetchedAtMs) < ttlMs) {
                            cached
                        } else if (!SAFE_SPORT_PATH_RE.matches(lg.sportPath) || !SAFE_ESPN_ID_RE.matches(lg.espnId)) {
                            null
                        } else {
                            val url = "$ESPN_SITE_BASE/${lg.sportPath}/teams/${lg.espnId}/schedule"
                            val fetched = parseSemaphore.withPermit {
                                val text = fetchTextWithRateLimitBackoff(
                                    bucketKey = "schedule:${lg.leagueKey}",
                                    url = url,
                                    maxBytes = 8 * 1024 * 1024,
                                )
                                coroutineContext.ensureActive()
                                if (text != null) {
                                    runCatching {
                                        val minSec = (nowMs / 1000L) - (7L * 86_400L)
                                        val maxSec = (nowMs / 1000L) + (14L * 86_400L)
                                        parseScoreboardJson(text, lg.leagueKey, lg.leagueKey.uppercase(), myTeams)
                                            .filter { g ->
                                                if (g.startTs !in minSec..maxSec) return@filter false
                                                val haystack = buildString {
                                                    append(g.title).append(' ')
                                                    append(g.shortTitle).append(' ')
                                                    append(g.homeTeam.name).append(' ')
                                                    append(g.awayTeam.name)
                                                }.lowercase()
                                                if (lg.expectedSubstr.isNotBlank() && lg.expectedSubstr.lowercase() !in haystack) {
                                                    return@filter false
                                                }
                                                val ownTeam = when {
                                                    lg.espnId.isNotBlank() && g.homeTeam.espnId == lg.espnId -> g.homeTeam
                                                    lg.espnId.isNotBlank() && g.awayTeam.espnId == lg.espnId -> g.awayTeam
                                                    else -> null
                                                }
                                                val forbiddenTarget = if (ownTeam != null) {
                                                    buildString {
                                                        append(ownTeam.name).append(' ')
                                                        append(ownTeam.shortName).append(' ')
                                                        append(ownTeam.location).append(' ')
                                                        append(ownTeam.nickname)
                                                    }.lowercase()
                                                } else {
                                                    haystack
                                                }
                                                if (lg.forbiddenSubstrs.any { it.isNotBlank() && it.lowercase() in forbiddenTarget }) {
                                                    return@filter false
                                                }
                                                true
                                            }
                                            .map { g ->
                                                if (mt.key in g.myTeamKeys) g else g.copy(myTeamKeys = g.myTeamKeys + mt.key)
                                            }
                                    }
                                } else {
                                    Result.failure(IllegalStateException("Unavailable"))
                                }
                            }
                            coroutineContext.ensureActive()
                            val parsed = fetched.getOrNull()
                            if (parsed != null) {
                                CachedDay(nowMs, parsed).also { synchronized(cacheLock) { teamScheduleCache[key] = it } }
                            } else {
                                failCount.incrementAndGet()
                                cached
                            }
                        }
                        schedule to mt.key
                    }
                }
            }

            val priority = compareBy<GameEventItem> { it.isCompleted }.thenBy { it.isLive }
                .thenBy { it.period }.thenBy { it.startTs }
            for ((sbKey, days) in sbJobs.awaitAll()) {
                val selected = LinkedHashMap<String, GameEventItem>()
                for (day in days) {
                    recordFetch(day)
                    for (game in day.events) {
                        val previous = selected[game.gameId]
                        if (previous != null) {
                            val order = priority.compare(game, previous)
                            if (order < 0 || (order == 0 && day.fetchedAtMs <= observedAt.getValue(game.gameId))) continue
                        }
                        selected[game.gameId] = game
                        observedAt[game.gameId] = day.fetchedAtMs
                    }
                }
                sbEventsByLeague[sbKey] = selected.values.sortedBy { it.startTs }
                mergedByGameId.putAll(selected)
            }

            val schedResults = schedJobs.awaitAll()
            val teamAccum = HashMap<String, MutableMap<String, GameEventItem>>()
            for (mt in myTeams) teamAccum[mt.key] = LinkedHashMap()

            for ((schedule, tKey) in schedResults) {
                if (schedule == null) continue
                recordFetch(schedule)
                for (g in schedule.events) {
                    val existing = mergedByGameId[g.gameId]
                    val keys = (existing?.myTeamKeys.orEmpty() + g.myTeamKeys + tKey).distinct()
                    val newer = schedule.fetchedAtMs > (observedAt[g.gameId] ?: Long.MIN_VALUE)
                    val useSchedule = existing == null || (newer && when {
                        existing.isCompleted -> g.isCompleted
                        existing.isLive -> g.isLive || g.isCompleted
                        else -> true
                    })
                    val merged = if (useSchedule) {
                        observedAt[g.gameId] = schedule.fetchedAtMs
                        g.copy(
                            myTeamKeys = keys,
                            broadcastNetworks = g.broadcastNetworks.ifEmpty { existing?.broadcastNetworks.orEmpty() },
                        )
                    } else {
                        checkNotNull(existing).copy(myTeamKeys = keys)
                    }
                    mergedByGameId[merged.gameId] = merged
                    teamAccum.getOrPut(tKey) { LinkedHashMap() }[merged.gameId] = merged
                }
            }
            for ((league, events) in sbEventsByLeague.toMap()) {
                sbEventsByLeague[league] = events.map { mergedByGameId[it.gameId] ?: it }.sortedBy { it.startTs }
            }
            for (g in mergedByGameId.values) {
                for (tk in g.myTeamKeys) {
                    teamAccum[tk]?.set(g.gameId, g)
                }
            }
            for ((tk, map) in teamAccum) {
                teamSchedules[tk] = map.values.sortedBy { it.startTs }
            }
        }

        // Live search uses one timestamp for the whole result. Keep the oldest observation
        // actually supplying a live score, excluding inactive days and shadowed schedules.
        val oldestLive = mergedByGameId.values.asSequence().filter { it.isLive && !it.isCompleted }
            .mapNotNull { observedAt[it.gameId] }.minOrNull()
        val lastSuccessEpochSec = (oldestLive ?: oldestFetch ?: 0L) / 1000.0
        val allSorted = mergedByGameId.values.sortedWith(
            compareBy<GameEventItem> { !it.isLive }.thenBy { it.startTs }.thenBy { it.gameId },
        )

        EspnFetchSnapshot(
            scoreboardEventsByLeague = sbEventsByLeague,
            teamSchedules = teamSchedules,
            allEvents = allSorted,
            scoresStale = failCount.value > 0,
            lastSuccessEpochSec = lastSuccessEpochSec,
        )
    }

    private fun scoreElementToString(el: JsonElement?): String {
        if (el == null) return ""
        if (el is JsonPrimitive) return el.contentOrNull?.trim().orEmpty()
        if (el is JsonObject) {
            val dv = (el["displayValue"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (dv.isNotEmpty()) return dv
            return (el["value"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        }
        return ""
    }

    fun parseScoreboardJson(
        rawJson: String,
        leagueKey: String,
        leagueLabel: String,
        myTeams: List<MyTeamConfig>,
    ): List<GameEventItem> {
        val dto = json.decodeFromString<EspnScoreboardDto>(rawJson)
        val events = dto.events ?: error("Missing scoreboard events")
        val out = ArrayList<GameEventItem>(events.size)
        for (ev in events) {
            parseSingleEventDto(ev, leagueKey, leagueLabel, myTeams)?.let { out.add(it) }
        }
        return out
    }

    /**
     * A fight card or race weekend lists every bout or session as its own competition, so the first
     * one says nothing about whether the whole event has finished.
     */
    private fun multiCompetitionStatus(ev: EspnEventDto): EspnStatusDto? {
        if (ev.status?.type != null) return ev.status
        val statuses = ev.competitions.map { it.status }
        fun isCalledOff(status: EspnStatusDto?): Boolean {
            val name = status?.type?.name.orEmpty().uppercase()
            return "CANCEL" in name || "POSTPONED" in name
        }
        return statuses.firstOrNull { status ->
            val type = status?.type
            type != null && !type.completed && "IN_PROGRESS" in type.name.uppercase()
        }
            ?: statuses.firstOrNull { it?.type?.completed != true && !isCalledOff(it) }
            ?: statuses.lastOrNull { it?.type?.completed == true }
            ?: statuses.last()
    }

    private fun parseSingleEventDto(
        ev: EspnEventDto,
        leagueKey: String,
        leagueLabel: String,
        myTeams: List<MyTeamConfig>,
    ): GameEventItem? {
        val evId = ev.id.trim()
        if (evId.isEmpty()) return null
        val startTs = parseIsoTimestampSec(ev.date.trim())
        val comp = ev.competitions.firstOrNull()
        val statusObj = if (ev.competitions.size > 1) multiCompetitionStatus(ev) else comp?.status ?: ev.status
        val stType = statusObj?.type
        val stateName = stType?.name?.trim()?.ifBlank { "STATUS_SCHEDULED" } ?: "STATUS_SCHEDULED"
        val shortDetail = stType?.shortDetail?.trim()?.ifBlank { stType.detail.trim() }.orEmpty()
        val completed = stType?.completed ?: false
        val period = statusObj?.period ?: 0

        var homeTeam = TeamCompetitor()
        var awayTeam = TeamCompetitor()
        val ranks = mutableListOf<Int>()
        var isSec = false

        val isNcaaLeague = leagueKey.trim().lowercase() in NCAA_LEAGUES
        if (comp != null) {
            for (cObj in comp.competitors) {
                val tObj = cObj.team
                val curRank = cObj.curatedRank?.current?.takeIf { it in 1..25 }
                if (curRank != null) ranks.add(curRank)
                if (isNcaaLeague && tObj?.conferenceId?.trim() == "8") isSec = true

                val scoreStr = scoreElementToString(cObj.score)
                val info = TeamCompetitor(
                    espnId = tObj?.id?.trim().orEmpty(),
                    name = tObj?.displayName?.trim()?.ifBlank { tObj.shortDisplayName.trim() }
                        ?.ifBlank { ev.name.trim() }.orEmpty(),
                    shortName = tObj?.shortDisplayName?.trim()?.ifBlank { tObj.name.trim() }.orEmpty(),
                    abbreviation = tObj?.abbreviation?.trim().orEmpty().uppercase(),
                    location = tObj?.location?.trim().orEmpty(),
                    nickname = tObj?.name?.trim()?.ifBlank { tObj.nickname.trim() }.orEmpty(),
                    score = scoreStr,
                    rank = curRank,
                )
                when (cObj.homeAway.trim()) {
                    "away" -> awayTeam = info
                    "home" -> homeTeam = info
                    else -> if (homeTeam.name.isEmpty()) homeTeam = info else awayTeam = info
                }
            }
        }

        // B-M16: Aggregate broadcasts across all competitions on multi-competition events
        // (e.g. UFC fight cards / F1 race weekends) so main-event channels are not dropped.
        val bcasts = LinkedHashSet<String>()
        for (c in ev.competitions) {
            c.broadcast.split('/', ',').forEach { part ->
                val tok = SportsChannelMatcher.normalizeBroadcastToken(part)
                if (tok.isNotEmpty()) bcasts.add(tok)
            }
            c.broadcasts.forEach { bObj ->
                bObj.names.forEach { n ->
                    val tok = SportsChannelMatcher.normalizeBroadcastToken(n)
                    if (tok.isNotEmpty()) bcasts.add(tok)
                }
                val tok = SportsChannelMatcher.normalizeBroadcastToken(bObj.media?.shortName.orEmpty())
                if (tok.isNotEmpty()) bcasts.add(tok)
            }
            c.geoBroadcasts.forEach { gObj ->
                val tok = SportsChannelMatcher.normalizeBroadcastToken(gObj.media?.shortName.orEmpty())
                if (tok.isNotEmpty()) bcasts.add(tok)
            }
        }

        val title = ev.name.trim().ifBlank { ev.shortName.trim() }
            .ifBlank { "${awayTeam.name} at ${homeTeam.name}".trim() }
        val shortName = ev.shortName.trim().ifBlank { title }

        val matchedTeams = LinkedHashSet<String>()
        for (mt in myTeams) {
            for (lg in mt.leagues) {
                if (lg.leagueKey == leagueKey &&
                    lg.espnId.isNotBlank() &&
                    (lg.espnId == homeTeam.espnId || lg.espnId == awayTeam.espnId)
                ) {
                    matchedTeams.add(mt.key)
                    if (lg.leagueKey == "sec") isSec = true
                }
            }
        }

        val stateUp = stateName.uppercase()
        val detailUp = shortDetail.uppercase()
        val isPostponedOrCanceled = "POSTPONED" in stateUp || "CANCEL" in stateUp ||
            "POSTPONED" in detailUp || "CANCEL" in detailUp
        val isDelayedOrSuspended = "DELAY" in stateUp || "SUSPEND" in stateUp ||
            "DELAY" in detailUp || "SUSPEND" in detailUp
        val isLive = !isPostponedOrCanceled && (
            stateName == "STATUS_IN_PROGRESS" ||
                "IN_PROGRESS" in stateName ||
                (!completed && !isDelayedOrSuspended && period > 0 && stateName != "STATUS_SCHEDULED")
            )

        return GameEventItem(
            gameId = "${leagueKey}_$evId",
            espnEventId = evId,
            league = leagueKey,
            leagueLabel = leagueLabel,
            title = title,
            shortTitle = shortName,
            startTs = startTs,
            statusName = stateName,
            statusDetail = shortDetail,
            isLive = isLive,
            isCompleted = completed,
            period = period,
            homeTeam = homeTeam,
            awayTeam = awayTeam,
            broadcastNetworks = bcasts.toList(),
            isTop25 = ranks.isNotEmpty(),
            bestRank = ranks.minOrNull(),
            isSec = isSec,
            myTeamKeys = matchedTeams.toList(),
        )
    }

    private fun parseIsoTimestampSec(raw: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0L
        runCatching { Instant.parse(trimmed).epochSeconds }.getOrNull()?.let { return it }
        val m = ISO_FALLBACK_RE.matchEntire(trimmed) ?: return 0L
        val y = m.groupValues[1].toIntOrNull() ?: return 0L
        val mo = m.groupValues[2].toIntOrNull() ?: return 0L
        val d = m.groupValues[3].toIntOrNull() ?: return 0L
        val hh = m.groupValues[4].toIntOrNull() ?: return 0L
        val mm = m.groupValues[5].toIntOrNull() ?: return 0L
        val ss = m.groupValues[6].toIntOrNull() ?: 0
        return runCatching {
            val offset = if (m.groupValues[8].isNotEmpty()) {
                val sign = if (m.groupValues[8] == "-") -1 else 1
                val oh = m.groupValues[9].toIntOrNull() ?: return 0L
                val om = m.groupValues[10].toIntOrNull() ?: return 0L
                UtcOffset(hours = sign * oh, minutes = sign * om)
            } else {
                UtcOffset.ZERO
            }
            LocalDateTime(y, mo, d, hh, mm, ss).toInstant(offset).epochSeconds
        }.getOrDefault(0L)
    }

    private fun hasImminentOrLiveEvent(events: List<GameEventItem>, nowMs: Long): Boolean {
        val nowSec = nowMs / 1000L
        val winStart = nowSec - 4L * 3600L
        val winEnd = nowSec + 600L
        return events.any { g ->
            if (g.isLive) return@any true
            if (g.isCompleted) return@any false
            val statusUp = "${g.statusName} ${g.statusDetail}".uppercase()
            if ("POSTPONED" in statusUp || "CANCEL" in statusUp) return@any false
            g.startTs in winStart..winEnd
        }
    }

    suspend fun fetchLeagueStandings(
        leagueKey: String,
        leagueLabel: String,
        sportPath: String,
        forceRefresh: Boolean = false,
    ): LeagueStandings? = SyncRequests.run {
        val cleanPath = sportPath.trim().trim('/')
        if (!SAFE_SPORT_PATH_RE.matches(cleanPath)) return@run null
        val nowMs = nowMillis()
        val cacheKey = "${leagueKey.trim().lowercase()}|$cleanPath"
        val cached = synchronized(cacheLock) {
            standingsCache.entries.removeAll { (nowMs - it.value.fetchedAtMs) > CACHE_MAX_AGE_MS }
            standingsCache[cacheKey]
        }
        if (!forceRefresh && cached != null && (nowMs - cached.fetchedAtMs) < STANDINGS_TTL_MS) {
            return@run cached.standings
        }
        val url = "$ESPN_STANDINGS_BASE/$cleanPath/standings"
        val text = fetchTextWithRateLimitBackoff(
            bucketKey = "standings:${leagueKey.trim().lowercase()}",
            url = url,
            maxBytes = 8 * 1024 * 1024,
        ) ?: return@run cached?.standings
        currentCoroutineContext().ensureActive()
        val parsed = runCatching {
            parseStandingsJson(text, leagueKey, leagueLabel, fetchedAtMs = nowMs)
        }.getOrNull()
        if (parsed != null) {
            synchronized(cacheLock) {
                if (standingsCache.size >= 32) {
                    standingsCache.entries.minByOrNull { it.value.fetchedAtMs }?.key?.let { standingsCache.remove(it) }
                }
                standingsCache[cacheKey] = CachedStandings(nowMs, parsed)
            }
            parsed
        } else {
            cached?.standings
        }
    }

    suspend fun fetchGameBoxScore(
        game: GameEventItem,
        sportPath: String,
        forceRefresh: Boolean = false,
    ): GameBoxScore? = fetchGameBoxScore(
        gameId = game.gameId,
        espnEventId = game.espnEventId,
        leagueKey = game.league,
        sportPath = sportPath,
        isLive = game.isLive,
        isCompleted = game.isCompleted,
        forceRefresh = forceRefresh,
    )

    suspend fun fetchGameBoxScore(
        gameId: String,
        espnEventId: String,
        leagueKey: String,
        sportPath: String,
        isLive: Boolean = true,
        isCompleted: Boolean = false,
        forceRefresh: Boolean = false,
    ): GameBoxScore? = SyncRequests.run {
        val cleanPath = sportPath.trim().trim('/')
        val cleanEventId = espnEventId.trim()
        if (!SAFE_SPORT_PATH_RE.matches(cleanPath) || !SAFE_ESPN_ID_RE.matches(cleanEventId)) return@run null
        val nowMs = nowMillis()
        val cacheKey = "${leagueKey.trim().lowercase()}|$cleanEventId"
        val cached = synchronized(cacheLock) {
            boxScoreCache.entries.removeAll { (nowMs - it.value.fetchedAtMs) > CACHE_MAX_AGE_MS }
            // A completed scoreboard can arrive before the summary. Never promote or
            // return the cached live period as a final result, even on a failed refresh.
            boxScoreCache[cacheKey]?.takeUnless { isCompleted && !it.boxScore.isFinal }
        }
        val ttlMs = when {
            forceRefresh -> 0L
            cached?.boxScore?.isFinal == true -> STANDINGS_TTL_MS
            isLive -> LIVE_BOXSCORE_TTL_MS
            else -> 120_000L
        }
        if (cached != null && (nowMs - cached.fetchedAtMs) < ttlMs) {
            return@run cached.boxScore
        }
        val url = "$ESPN_SITE_BASE/$cleanPath/summary?event=${urlEncodeFormUtf8(cleanEventId)}"
        val text = fetchTextWithRateLimitBackoff(
            bucketKey = "boxscore:${leagueKey.trim().lowercase()}",
            url = url,
            maxBytes = 8 * 1024 * 1024,
        ) ?: return@run cached?.boxScore
        currentCoroutineContext().ensureActive()
        val parsed = runCatching {
            parseBoxScoreJson(text, gameId, cleanEventId, leagueKey, fetchedAtMs = nowMs)
        }.getOrNull()?.takeUnless { isCompleted && !it.isFinal && it.statusDetail.isNotBlank() }
        if (parsed != null) {
            synchronized(cacheLock) {
                if (boxScoreCache.size >= 64) {
                    boxScoreCache.entries.minByOrNull { it.value.fetchedAtMs }?.key?.let { boxScoreCache.remove(it) }
                }
                boxScoreCache[cacheKey] = CachedBoxScore(
                    fetchedAtMs = nowMs,
                    boxScore = parsed,
                )
            }
            parsed
        } else {
            cached?.boxScore
        }
    }

    fun parseStandingsJson(
        rawJson: String,
        leagueKey: String,
        leagueLabel: String,
        fetchedAtMs: Long = nowMillis(),
    ): LeagueStandings {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val seasonLabel = (root["season"] as? JsonObject)?.str("displayName").orEmpty()
            .ifBlank { root.str("name") }
        val groups = ArrayList<StandingGroup>()

        fun collectStandingsNode(node: JsonObject, parentPrefix: String, depth: Int) {
            if (depth > 4) return
            val nodeName = node.str("name").ifBlank { node.str("shortName") }.ifBlank { node.str("abbreviation") }
            val fullName = when {
                parentPrefix.isNotEmpty() && nodeName.isNotEmpty() && !nodeName.equals(parentPrefix, ignoreCase = true) ->
                    "$parentPrefix · $nodeName"
                nodeName.isNotEmpty() -> nodeName
                else -> parentPrefix
            }
            val standingsObj = node["standings"] as? JsonObject
            val entriesArr = standingsObj?.get("entries") as? JsonArray
            if (entriesArr != null && entriesArr.isNotEmpty()) {
                val rows = entriesArr.mapNotNull { el -> (el as? JsonObject)?.let(::parseStandingRow) }
                if (rows.isNotEmpty()) {
                    groups.add(StandingGroup(name = fullName.ifBlank { leagueLabel }, entries = orderStandingRows(rows)))
                }
            }
            val children = node["children"] as? JsonArray
            if (children != null) {
                for (childEl in children) {
                    val childObj = childEl as? JsonObject ?: continue
                    collectStandingsNode(childObj, fullName, depth + 1)
                }
            }
        }

        collectStandingsNode(root, "", 0)
        return LeagueStandings(
            leagueKey = leagueKey,
            leagueLabel = leagueLabel,
            seasonLabel = seasonLabel,
            groups = groups,
            fetchedAtMs = fetchedAtMs,
        )
    }

    private fun orderStandingRows(rows: List<TeamStandingRow>): List<TeamStandingRow> {
        // Seeds can restart in each conference and have gaps within a division.
        val seeds = rows.mapNotNull { it.seed }.toSet()
        if (seeds.size == rows.size) return rows.sortedBy { it.seed }
        if (seeds.isEmpty()) return rows

        // Keep feed order when the ranking is ambiguous. Use row numbers throughout
        // the group so partial seeds cannot duplicate them. Raw stats remain available.
        return rows.map { if (it.seed == null) it else it.copy(seed = null) }
    }

    private fun parseStandingRow(entryObj: JsonObject): TeamStandingRow? {
        val teamObj = entryObj["team"] as? JsonObject ?: return null
        val teamId = teamObj.str("id")
        val teamName = teamObj.str("displayName").ifBlank { teamObj.str("shortDisplayName") }.ifBlank { teamObj.str("name") }
        if (teamName.isEmpty()) return null
        val abbr = teamObj.str("abbreviation").uppercase()
        val statsArr = entryObj["stats"] as? JsonArray
        val cells = ArrayList<StandingStatCell>(statsArr?.size ?: 0)
        val byName = HashMap<String, String>()
        if (statsArr != null) {
            for (sEl in statsArr) {
                val sObj = sEl as? JsonObject ?: continue
                val sName = sObj.str("name")
                val sAbbr = sObj.str("abbreviation")
                val disp = sObj.str("displayValue").ifBlank { sObj.str("value") }
                if (sName.isNotEmpty() || sAbbr.isNotEmpty()) {
                    cells.add(StandingStatCell(name = sName, abbreviation = sAbbr, displayValue = disp))
                    if (sName.isNotEmpty()) byName[sName.lowercase()] = disp
                    if (sAbbr.isNotEmpty()) {
                        val abbrKey = sAbbr.lowercase()
                        if (abbrKey !in byName) byName[abbrKey] = disp
                    }
                }
            }
        }
        return TeamStandingRow(
            teamId = teamId,
            teamName = teamName,
            abbreviation = abbr,
            wins = byName["wins"] ?: byName["w"].orEmpty(),
            losses = byName["losses"] ?: byName["l"].orEmpty(),
            ties = byName["ties"] ?: byName["t"] ?: byName["otlosses"] ?: byName["otl"].orEmpty(),
            winPercent = byName["winpercent"] ?: byName["pct"].orEmpty(),
            points = byName["points"] ?: byName["pts"].orEmpty(),
            gamesBack = byName["gamesbehind"] ?: byName["gb"].orEmpty(),
            streak = byName["streak"] ?: byName["strk"].orEmpty(),
            pointsFor = byName["pointsfor"] ?: byName["pf"].orEmpty(),
            pointsAgainst = byName["pointsagainst"] ?: byName["pa"].orEmpty(),
            seed = (byName["playoffseed"] ?: byName["seed"])?.toIntOrNull()?.takeIf { it > 0 },
            stats = cells,
        )
    }

    fun parseBoxScoreJson(
        rawJson: String,
        gameId: String,
        espnEventId: String,
        leagueKey: String,
        fetchedAtMs: Long = nowMillis(),
    ): GameBoxScore {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val header = root["header"] as? JsonObject
        val headerComp = (header?.get("competitions") as? JsonArray)?.firstOrNull() as? JsonObject
        val statusType = (headerComp?.get("status") as? JsonObject)?.get("type") as? JsonObject
        val statusDetail = statusType?.str("shortDetail")?.ifBlank { statusType.str("detail") }.orEmpty()

        class MutableTeamSection(
            var teamId: String = "",
            var teamName: String = "",
            var abbreviation: String = "",
            var score: String = "",
            var linescores: List<String> = emptyList(),
            var teamStats: List<TeamBoxScoreStat> = emptyList(),
            var playerCategories: List<PlayerBoxScoreCategory> = emptyList(),
        ) {
            fun toImmutable() = TeamBoxScoreSection(
                teamId = teamId,
                teamName = teamName,
                abbreviation = abbreviation,
                score = score,
                linescores = linescores,
                teamStats = teamStats,
                playerCategories = playerCategories,
            )
        }

        val home = MutableTeamSection()
        val away = MutableTeamSection()
        val sectionByTeamId = HashMap<String, MutableTeamSection>()

        val competitors = headerComp?.get("competitors") as? JsonArray
        if (competitors != null) {
            for (cEl in competitors) {
                val cObj = cEl as? JsonObject ?: continue
                val tObj = cObj["team"] as? JsonObject
                val target = if (cObj.str("homeAway").equals("away", ignoreCase = true)) away else home
                target.teamId = tObj?.str("id").orEmpty()
                target.teamName = tObj?.str("displayName")?.ifBlank { tObj.str("name") }.orEmpty()
                target.abbreviation = tObj?.str("abbreviation").orEmpty().uppercase()
                target.score = cObj.scoreStr()
                target.linescores = (cObj["linescores"] as? JsonArray)?.mapNotNull { lsEl ->
                    (lsEl as? JsonObject)?.str("displayValue")?.takeIf { it.isNotEmpty() }
                }.orEmpty()
                if (target.teamId.isNotEmpty()) sectionByTeamId[target.teamId] = target
            }
        }

        val boxscoreObj = root["boxscore"] as? JsonObject
        val teamsArr = boxscoreObj?.get("teams") as? JsonArray
        if (teamsArr != null) {
            for ((idx, tEl) in teamsArr.withIndex()) {
                val entry = tEl as? JsonObject ?: continue
                val tObj = entry["team"] as? JsonObject
                val tId = tObj?.str("id").orEmpty()
                val ha = entry.str("homeAway").lowercase()
                val target = when {
                    ha == "home" -> home
                    ha == "away" -> away
                    tId.isNotEmpty() && tId in sectionByTeamId -> sectionByTeamId[tId]!!
                    idx == 0 -> away
                    else -> home
                }
                if (target.teamId.isEmpty()) target.teamId = tId
                if (target.teamName.isEmpty()) {
                    target.teamName = tObj?.str("displayName")?.ifBlank { tObj.str("shortDisplayName") }.orEmpty()
                }
                if (target.abbreviation.isEmpty()) target.abbreviation = tObj?.str("abbreviation").orEmpty().uppercase()
                if (target.teamId.isNotEmpty()) sectionByTeamId[target.teamId] = target

                val statsList = (entry["statistics"] as? JsonArray)?.mapNotNull { sEl ->
                    val sObj = sEl as? JsonObject ?: return@mapNotNull null
                    val disp = sObj.str("displayValue")
                    val lbl = sObj.str("label").ifBlank { sObj.str("name") }
                    if (lbl.isEmpty() && disp.isEmpty()) null
                    else TeamBoxScoreStat(name = sObj.str("name"), label = lbl, displayValue = disp)
                }.orEmpty()
                target.teamStats = statsList
            }
        }

        val playersArr = boxscoreObj?.get("players") as? JsonArray
        if (playersArr != null) {
            for ((idx, pEl) in playersArr.withIndex()) {
                val entry = pEl as? JsonObject ?: continue
                val tObj = entry["team"] as? JsonObject
                val tId = tObj?.str("id").orEmpty()
                val ha = entry.str("homeAway").lowercase()
                val target = when {
                    ha == "home" -> home
                    ha == "away" -> away
                    tId.isNotEmpty() && tId in sectionByTeamId -> sectionByTeamId[tId]!!
                    idx == 0 -> away
                    else -> home
                }
                val cats = (entry["statistics"] as? JsonArray)?.mapNotNull { catEl ->
                    val catObj = catEl as? JsonObject ?: return@mapNotNull null
                    val catName = catObj.str("name").ifBlank { catObj.str("text") }
                    val labels = (catObj["labels"] as? JsonArray)?.map {
                        (it as? JsonPrimitive)?.contentOrNull.orEmpty()
                    }.orEmpty()
                    val athletes = (catObj["athletes"] as? JsonArray)?.mapNotNull { aEl ->
                        val aWrapper = aEl as? JsonObject ?: return@mapNotNull null
                        val aObj = aWrapper["athlete"] as? JsonObject ?: return@mapNotNull null
                        val dispName = aObj.str("displayName").ifBlank { aObj.str("shortName") }
                        if (dispName.isEmpty()) return@mapNotNull null
                        val rawStats = (aWrapper["stats"] as? JsonArray)?.map {
                            (it as? JsonPrimitive)?.contentOrNull.orEmpty()
                        }.orEmpty()
                        val pairedStats = rawStats.mapIndexed { sIdx, valStr ->
                            labels.getOrElse(sIdx) { "S$sIdx" } to valStr
                        }
                        PlayerBoxScoreLine(
                            playerId = aObj.str("id"),
                            displayName = dispName,
                            jersey = aObj.str("jersey"),
                            position = (aObj["position"] as? JsonObject)?.str("abbreviation").orEmpty(),
                            stats = pairedStats,
                        )
                    }.orEmpty()
                    if (catName.isEmpty() && athletes.isEmpty()) null
                    else PlayerBoxScoreCategory(name = catName, labels = labels, athletes = athletes)
                }.orEmpty()
                target.playerCategories = cats
            }
        }

        val leadersSummary = (root["leaders"] as? JsonArray)?.flatMap { teamLeaderEl ->
            val tlObj = teamLeaderEl as? JsonObject ?: return@flatMap emptyList()
            val teamAbbr = (tlObj["team"] as? JsonObject)?.str("abbreviation").orEmpty().uppercase()
            (tlObj["leaders"] as? JsonArray)?.mapNotNull { catEl ->
                val catObj = catEl as? JsonObject ?: return@mapNotNull null
                val catDisp = catObj.str("shortDisplayName").ifBlank { catObj.str("displayName") }
                val top = (catObj["leaders"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return@mapNotNull null
                val athlete = (top["athlete"] as? JsonObject)?.str("shortName")
                    ?.ifBlank { (top["athlete"] as? JsonObject)?.str("displayName") }.orEmpty()
                val valStr = top.str("displayValue")
                if (athlete.isEmpty() || valStr.isEmpty()) null
                else listOfNotNull(teamAbbr.takeIf { it.isNotEmpty() }, catDisp, athlete, valStr).joinToString(" · ")
            }.orEmpty()
        }.orEmpty()

        return GameBoxScore(
            gameId = gameId,
            espnEventId = espnEventId,
            leagueKey = leagueKey,
            statusDetail = statusDetail,
            homeTeam = home.takeIf { it.teamName.isNotEmpty() || it.teamStats.isNotEmpty() || it.playerCategories.isNotEmpty() }?.toImmutable(),
            awayTeam = away.takeIf { it.teamName.isNotEmpty() || it.teamStats.isNotEmpty() || it.playerCategories.isNotEmpty() }?.toImmutable(),
            leadersSummary = leadersSummary,
            fetchedAtMs = fetchedAtMs,
            isFinal = statusType?.str("completed")?.toBooleanStrictOrNull()
                ?: statusDetail.startsWith("Final", ignoreCase = true),
        )
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()

    private fun JsonObject.scoreStr(key: String = "score"): String = when (val el = this[key]) {
        is JsonObject -> el.str("displayValue").ifBlank { el.str("value") }
        is JsonPrimitive -> el.contentOrNull.orEmpty().trim()
        else -> ""
    }

    companion object {
        const val ESPN_SITE_BASE = "https://site.api.espn.com/apis/site/v2/sports"
        const val ESPN_STANDINGS_BASE = "https://site.api.espn.com/apis/v2/sports"
        val SAFE_SPORT_PATH_RE = Regex("""^[a-z0-9-]+/[a-z0-9.-]+$""")
        val SAFE_ESPN_ID_RE = Regex("""^[A-Za-z0-9_-]{1,32}$""")
        private val NCAA_LEAGUES = setOf("cfb", "ncaaf", "ncaab", "ncaaw", "college-baseball", "college-softball", "sec")
        private const val CACHE_MAX_AGE_MS = 3L * 3_600_000L
        private const val STANDINGS_TTL_MS = 900_000L
        private const val LIVE_BOXSCORE_TTL_MS = 30_000L
        const val DEFAULT_RATE_LIMIT_BACKOFF_MS = 30_000L
        const val MAX_RATE_LIMIT_BACKOFF_MS = 900_000L
        private const val MAX_JITTER_MS = 15_000L
        private val HTTP_RATE_LIMIT_CODE_RE = Regex(
            """\b(?:HTTP(?:/\d(?:\.\d)?)?|status(?:\s*code)?)\s*[:=]?\s*(403|429)\b""",
            RegexOption.IGNORE_CASE,
        )
        private val ISO_FALLBACK_RE = Regex(
            """^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?(?:([zZ])|([+-])(\d{2}):?(\d{2}))?$""",
        )

        internal fun extractRateLimitHttpCode(t: Throwable): Int? {
            for (err in generateSequence(t) { it.cause }.take(8)) {
                if (err is HttpStatusException && (err.statusCode == 403 || err.statusCode == 429)) {
                    return err.statusCode
                }
                val parsed = err.message?.let { msg ->
                    HTTP_RATE_LIMIT_CODE_RE.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
                }
                if (parsed != null) return parsed
            }
            return null
        }
    }
}
