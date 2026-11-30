package com.dialbird.app.sports

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRequests
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class EspnFetchSnapshot(
    val scoreboardEventsByLeague: Map<String, List<GameEventItem>>,
    val teamSchedules: Map<String, List<GameEventItem>>,
    val allEvents: List<GameEventItem>,
    val scoresStale: Boolean,
    val lastSuccessEpochSec: Double,
)

class EspnClient(
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private data class CachedDay(
        val fetchedAtMs: Long,
        val events: List<GameEventItem>,
    )

    private val requestSlots = Semaphore(4)
    private val scoreboardCache = ConcurrentHashMap<String, CachedDay>()
    private val teamScheduleCache = ConcurrentHashMap<String, CachedDay>()

    suspend fun fetchMyTeamsAndLeague(
        myTeams: List<MyTeamConfig>,
        targetScoreboard: ScoreboardConfig?,
        allScoreboards: List<ScoreboardConfig>,
        forceRefresh: Boolean = false,
        enabledLeagues: Set<String> = emptySet(),
    ): EspnFetchSnapshot = SyncRequests.run {
        val localTz = TimeZone.getDefault()
        val nowMs = nowMillis()
        val staleCutoffMs = nowMs - CACHE_MAX_AGE_MS
        scoreboardCache.entries.removeIf { it.value.fetchedAtMs < staleCutoffMs }
        teamScheduleCache.entries.removeIf { it.value.fetchedAtMs < staleCutoffMs }

        val cal = Calendar.getInstance(localTz, Locale.US).apply { timeInMillis = nowMs }
        val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = localTz }
        val daysWindow = listOf(-1, 0, 1).map { offset ->
            (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, offset) }.let { dayFmt.format(it.time) }
        }
        val todayHour = cal.get(Calendar.HOUR_OF_DAY)

        val failCount = AtomicInteger(0)

        val sbToFetch = if (targetScoreboard != null) {
            listOf(targetScoreboard)
        } else {
            val myLeagueKeys = myTeams.flatMap { it.leagues }.map { it.leagueKey }.toSet()
            val allowed = enabledLeagues + myLeagueKeys
            val filteredPool = allScoreboards.filter { it.key in allowed }
            val prioritized = filteredPool.filter { it.key in myLeagueKeys } + filteredPool
            prioritized.distinctBy { it.key }.take(if (enabledLeagues.isNotEmpty()) 16 else 13)
        }

        val teamSchedules = ConcurrentHashMap<String, List<GameEventItem>>()
        val sbEventsByLeague = ConcurrentHashMap<String, List<GameEventItem>>()
        val mergedByGameId = ConcurrentHashMap<String, GameEventItem>()

        coroutineScope {
            val sbJobs = sbToFetch.map { sb ->
                async {
                    val dayLists = daysWindow.mapIndexed { dayIdx, dayStr ->
                        async {
                            val key = "${sb.key}:$dayStr"
                            val cached = scoreboardCache[key]
                            val hasActiveWindow = cached?.events?.let { hasImminentOrLiveEvent(it, nowMs) } == true
                            val ttlMs = when {
                                forceRefresh -> 0L
                                dayIdx == 0 && (todayHour < 4 || hasActiveWindow) -> 60_000L
                                dayIdx == 1 && hasActiveWindow -> 60_000L
                                dayIdx == 2 && hasActiveWindow -> 60_000L
                                else -> 900_000L
                            }
                            if (cached != null && (nowMs - cached.fetchedAtMs) < ttlMs) {
                                return@async cached.events
                            }
                            val params = LinkedHashMap<String, String>().apply {
                                put("dates", dayStr)
                                put("limit", "200")
                                putAll(sb.extraParams)
                            }
                            val qs = params.entries.joinToString("&") { (k, v) ->
                                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
                            }
                            val url = "$ESPN_SITE_BASE/${sb.sportPath}/scoreboard?$qs"
                            val fetched = runCatching {
                                val text = requestSlots.withPermit { httpClient.fetchText(url, maxBytes = 12 * 1024 * 1024) }
                                coroutineContext.ensureActive()
                                parseScoreboardJson(text, sb.key, sb.label, myTeams)
                            }
                            coroutineContext.ensureActive()
                            val list = fetched.getOrNull()
                            if (list != null) {
                                scoreboardCache[key] = CachedDay(nowMs, list)
                                list
                            } else {
                                failCount.incrementAndGet()
                                cached?.events ?: emptyList()
                            }
                        }
                    }.awaitAll().flatten().groupBy { it.gameId }.values.map { copies ->
                        // A rescheduled game may occur in two daily feeds with different statuses.
                        copies.maxWith(compareBy<GameEventItem> { it.isCompleted }.thenBy { it.isLive }.thenBy { it.period }.thenBy { it.startTs })
                    }.sortedBy { it.startTs }
                    sbEventsByLeague[sb.key] = dayLists
                    for (g in dayLists) {
                        mergedByGameId[g.gameId] = g
                    }
                }
            }

            val schedJobs = myTeams.flatMap { mt ->
                mt.leagues.map { lg ->
                    async {
                        val key = "${mt.key}:${lg.leagueKey}:${lg.espnId}"
                        val cached = teamScheduleCache[key]
                        val ttlMs = when {
                            forceRefresh -> 0L
                            cached?.events?.let { hasImminentOrLiveEvent(it, nowMs) } == true -> 60_000L
                            else -> 900_000L
                        }
                        val events = if (cached != null && (nowMs - cached.fetchedAtMs) < ttlMs) {
                            cached.events
                        } else if (!SAFE_SPORT_PATH_RE.matches(lg.sportPath) || !SAFE_ESPN_ID_RE.matches(lg.espnId)) {
                            emptyList()
                        } else {
                            val url = "$ESPN_SITE_BASE/${lg.sportPath}/teams/${lg.espnId}/schedule"
                            val fetched = runCatching {
                                val text = requestSlots.withPermit { httpClient.fetchText(url, maxBytes = 8 * 1024 * 1024) }
                                coroutineContext.ensureActive()
                                val minSec = (nowMs / 1000L) - (7L * 86_400L)
                                val maxSec = (nowMs / 1000L) + (14L * 86_400L)
                                parseScoreboardJson(text, lg.leagueKey, lg.leagueKey.uppercase(Locale.US), myTeams)
                                    .filter { g ->
                                        if (g.startTs !in minSec..maxSec) return@filter false
                                        val haystack = buildString {
                                            append(g.title).append(' ')
                                            append(g.shortTitle).append(' ')
                                            append(g.homeTeam.name).append(' ')
                                            append(g.awayTeam.name)
                                        }.lowercase(Locale.US)
                                        if (lg.expectedSubstr.isNotBlank() && lg.expectedSubstr.lowercase(Locale.US) !in haystack) {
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
                                            }.lowercase(Locale.US)
                                        } else {
                                            haystack
                                        }
                                        if (lg.forbiddenSubstrs.any { it.isNotBlank() && it.lowercase(Locale.US) in forbiddenTarget }) {
                                            return@filter false
                                        }
                                        true
                                    }
                                    .map { g ->
                                        if (mt.key in g.myTeamKeys) g else g.copy(myTeamKeys = g.myTeamKeys + mt.key)
                                    }
                            }
                            coroutineContext.ensureActive()
                            val parsed = fetched.getOrNull()
                            if (parsed != null) {
                                teamScheduleCache[key] = CachedDay(nowMs, parsed)
                                parsed
                            } else {
                                failCount.incrementAndGet()
                                cached?.events ?: emptyList()
                            }
                        }
                        events to mt.key
                    }
                }
            }

            sbJobs.awaitAll()
            val schedResults = schedJobs.awaitAll()
            val teamAccum = HashMap<String, MutableMap<String, GameEventItem>>()
            for (mt in myTeams) teamAccum[mt.key] = LinkedHashMap()

            for ((evs, tKey) in schedResults) {
                for (g in evs) {
                    val merged = mergedByGameId[g.gameId]?.let { existing ->
                        val keys = (existing.myTeamKeys + g.myTeamKeys + tKey).distinct()
                        existing.copy(myTeamKeys = keys)
                    } ?: g
                    mergedByGameId[merged.gameId] = merged
                    teamAccum.getOrPut(tKey) { LinkedHashMap() }[merged.gameId] = merged
                }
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

        val scoreTimes = sbToFetch.flatMap { league ->
            daysWindow.mapNotNull { date -> scoreboardCache["${league.key}:$date"]?.fetchedAtMs }
        }
        val scheduleTimes = myTeams.flatMap { team ->
            team.leagues.mapNotNull { league -> teamScheduleCache["${team.key}:${league.leagueKey}:${league.espnId}"]?.fetchedAtMs }
        }
        val lastSuccessEpochSec = ((scoreTimes + scheduleTimes).minOrNull() ?: 0L) / 1000.0
        val allSorted = mergedByGameId.values.sortedWith(
            compareBy<GameEventItem> { !it.isLive }.thenBy { it.startTs }.thenBy { it.gameId }
        )

        EspnFetchSnapshot(
            scoreboardEventsByLeague = sbEventsByLeague,
            teamSchedules = teamSchedules,
            allEvents = allSorted,
            scoresStale = failCount.get() > 0,
            lastSuccessEpochSec = lastSuccessEpochSec,
        )
    }

    internal fun parseScoreboardJson(
        rawJson: String,
        leagueKey: String,
        leagueLabel: String,
        myTeams: List<MyTeamConfig>,
    ): List<GameEventItem> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val eventsArr = root["events"] as? JsonArray ?: error("Missing scoreboard events")
        val out = ArrayList<GameEventItem>(eventsArr.size)
        for (el in eventsArr) {
            val ev = el as? JsonObject ?: continue
            parseSingleEvent(ev, leagueKey, leagueLabel, myTeams)?.let { out.add(it) }
        }
        return out
    }

    private fun parseSingleEvent(
        ev: JsonObject,
        leagueKey: String,
        leagueLabel: String,
        myTeams: List<MyTeamConfig>,
    ): GameEventItem? {
        val evId = ev.str("id")
        if (evId.isEmpty()) return null
        val startTs = parseIsoTimestampSec(ev.str("date"))
        val comps = ev["competitions"] as? JsonArray
        val comp = comps?.firstOrNull() as? JsonObject
        val statusObj = (comp?.get("status") as? JsonObject) ?: (ev["status"] as? JsonObject)
        val stType = statusObj?.get("type") as? JsonObject
        val stateName = stType?.str("name")?.ifBlank { "STATUS_SCHEDULED" } ?: "STATUS_SCHEDULED"
        val shortDetail = stType?.str("shortDetail")?.ifBlank { stType.str("detail") }.orEmpty()
        val completed = (stType?.get("completed") as? JsonPrimitive)?.booleanOrNull ?: false
        val period = (statusObj?.get("period") as? JsonPrimitive)?.intOrNull ?: 0

        var homeTeam = TeamCompetitor()
        var awayTeam = TeamCompetitor()
        val ranks = mutableListOf<Int>()
        var isSec = false

        val competitors = comp?.get("competitors") as? JsonArray
        if (competitors != null) {
            for (cEl in competitors) {
                val cObj = cEl as? JsonObject ?: continue
                val tObj = cObj["team"] as? JsonObject
                val curRank = ((cObj["curatedRank"] as? JsonObject)?.get("current") as? JsonPrimitive)
                    ?.intOrNull
                    ?.takeIf { it in 1..25 }
                if (curRank != null) ranks.add(curRank)
                if (tObj?.str("conferenceId") == "8") isSec = true

                val scoreEl = cObj["score"]
                val scoreStr = when (scoreEl) {
                    is JsonObject -> scoreEl.str("displayValue").ifBlank { scoreEl.str("value") }
                    is JsonPrimitive -> scoreEl.contentOrNull.orEmpty()
                    else -> ""
                }
                val info = TeamCompetitor(
                    espnId = tObj?.str("id").orEmpty(),
                    name = tObj?.str("displayName")?.ifBlank { tObj.str("shortDisplayName") }
                        ?.ifBlank { ev.str("name") }.orEmpty(),
                    shortName = tObj?.str("shortDisplayName")?.ifBlank { tObj.str("name") }.orEmpty(),
                    abbreviation = tObj?.str("abbreviation").orEmpty().uppercase(Locale.US),
                    location = tObj?.str("location").orEmpty(),
                    nickname = tObj?.str("name")?.ifBlank { tObj.str("nickname") }.orEmpty(),
                    score = scoreStr,
                    rank = curRank,
                )
                when (cObj.str("homeAway")) {
                    "away" -> awayTeam = info
                    "home" -> homeTeam = info
                    else -> if (homeTeam.name.isEmpty()) homeTeam = info else awayTeam = info
                }
            }
        }

        val bcasts = LinkedHashSet<String>()
        comp?.str("broadcast")?.split('/', ',')?.forEach { part ->
            val tok = SportsChannelMatcher.normalizeBroadcastToken(part)
            if (tok.isNotEmpty()) bcasts.add(tok)
        }
        (comp?.get("broadcasts") as? JsonArray)?.forEach { bEl ->
            val bObj = bEl as? JsonObject ?: return@forEach
            (bObj["names"] as? JsonArray)?.forEach { nEl ->
                val tok = SportsChannelMatcher.normalizeBroadcastToken((nEl as? JsonPrimitive)?.contentOrNull.orEmpty())
                if (tok.isNotEmpty()) bcasts.add(tok)
            }
            val mediaShort = (bObj["media"] as? JsonObject)?.str("shortName").orEmpty()
            val tok = SportsChannelMatcher.normalizeBroadcastToken(mediaShort)
            if (tok.isNotEmpty()) bcasts.add(tok)
        }
        (comp?.get("geoBroadcasts") as? JsonArray)?.forEach { gEl ->
            val gObj = gEl as? JsonObject ?: return@forEach
            val mediaShort = (gObj["media"] as? JsonObject)?.str("shortName").orEmpty()
            val tok = SportsChannelMatcher.normalizeBroadcastToken(mediaShort)
            if (tok.isNotEmpty()) bcasts.add(tok)
        }

        val title = ev.str("name").ifBlank { ev.str("shortName") }
            .ifBlank { "${awayTeam.name} at ${homeTeam.name}".trim() }
        val shortName = ev.str("shortName").ifBlank { title }

        val matchedTeams = mutableListOf<String>()
        for (mt in myTeams) {
            for (lg in mt.leagues) {
                if (lg.leagueKey == leagueKey && (lg.espnId == homeTeam.espnId || lg.espnId == awayTeam.espnId)) {
                    matchedTeams.add(mt.key)
                    if (lg.leagueKey == "sec") isSec = true
                }
            }
        }

        val stateUp = stateName.uppercase(Locale.US)
        val detailUp = shortDetail.uppercase(Locale.US)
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
            myTeamKeys = matchedTeams,
        )
    }

    private fun parseIsoTimestampSec(raw: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0L
        runCatching { OffsetDateTime.parse(trimmed).toEpochSecond() }.getOrNull()?.let { return it }

        val zNorm = TRAILING_Z_RE.replace(trimmed, "+0000")
        val offsetNorm = TZ_OFFSET_COLON_RE.replace(zNorm, "$1$2")
        val normalized = FRAC_SEC_RE.replace(offsetNorm) { m ->
            "." + m.groupValues[1].padEnd(3, '0').take(3)
        }
        val formatters = ISO_FORMATS.get() ?: return 0L
        for (fmt in formatters) {
            val parsed = runCatching { fmt.parse(normalized)?.time }.getOrNull()
            if (parsed != null) return parsed / 1000L
        }
        return 0L
    }

    private fun hasImminentOrLiveEvent(events: List<GameEventItem>, nowMs: Long): Boolean {
        val nowSec = nowMs / 1000L
        val winStart = nowSec - 4L * 3600L
        val winEnd = nowSec + 600L
        return events.any { g ->
            if (g.isLive) return@any true
            if (g.isCompleted) return@any false
            val statusUp = "${g.statusName} ${g.statusDetail}".uppercase(Locale.US)
            if ("POSTPONED" in statusUp || "CANCEL" in statusUp) return@any false
            g.startTs in winStart..winEnd
        }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()

    companion object {
        const val ESPN_SITE_BASE = "https://site.api.espn.com/apis/site/v2/sports"
        internal val SAFE_SPORT_PATH_RE = Regex("""^[a-z0-9-]+/[a-z0-9.-]+$""")
        internal val SAFE_ESPN_ID_RE = Regex("""^[A-Za-z0-9_-]{1,32}$""")
        private const val CACHE_MAX_AGE_MS = 3L * 3_600_000L
        private val TRAILING_Z_RE = Regex("""[zZ]$""")
        private val TZ_OFFSET_COLON_RE = Regex("""([+-]\d{2}):(\d{2})$""")
        private val FRAC_SEC_RE = Regex("""\.(\d+)(?=[+-]|$)""")
        private val ISO_FORMATS = object : ThreadLocal<List<SimpleDateFormat>>() {
            override fun initialValue(): List<SimpleDateFormat> {
                val utc = TimeZone.getTimeZone("UTC")
                return listOf("yyyy-MM-dd'T'HH:mm:ssZ", "yyyy-MM-dd'T'HH:mmZ", "yyyy-MM-dd'T'HH:mm:ss.SSSZ")
                    .map { pattern ->
                        SimpleDateFormat(pattern, Locale.US).apply { timeZone = utc }
                    }
            }
        }
    }
}
