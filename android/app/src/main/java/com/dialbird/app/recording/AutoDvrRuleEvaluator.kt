package com.dialbird.app.recording

import android.content.Context
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.sports.GameEventItem
import java.util.Locale
import kotlin.math.abs

object AutoDvrRuleTypes {
    const val TEAM = "TEAM"
    const val KEYWORD = "KEYWORD"
    const val CHANNEL_SHOW = "CHANNEL_SHOW"

    fun normalize(raw: String): String = when (raw.trim().uppercase(Locale.US)) {
        TEAM -> TEAM
        CHANNEL_SHOW -> CHANNEL_SHOW
        else -> KEYWORD
    }
}

data class AutoDvrProgramCandidate(
    val rule: AutoDvrRuleEntity,
    val channel: ChannelEntity,
    val title: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val prePaddingMinutes: Int,
    val postPaddingMinutes: Int,
    val requiredTrims: List<ScheduledWindowTrim> = emptyList(),
)

data class ScheduledWindowTrim(
    val recordingId: String,
    val startMs: Long,
    val endMs: Long,
    val prePaddingMinutes: Int,
    val postPaddingMinutes: Int,
    val trimStart: Boolean = true,
    val trimEnd: Boolean = true,
)

data class AutoDvrSchedulePlan(
    val candidates: List<AutoDvrProgramCandidate>,
    val trims: List<ScheduledWindowTrim> = emptyList(),
)

data class AutoDvrEvaluationResult(
    val candidatesMatched: Int,
    val scheduledCount: Int,
    val skippedCount: Int,
)

object AutoDvrRuleEvaluator {
    private const val MIN_FUTURE_END_LEAD_SEC = 60L
    private const val DEDUP_START_TOLERANCE_MS = 15L * 60_000L
    private const val DEFAULT_GAME_DURATION_SEC = 3L * 3600L
    private const val LONG_GAME_DURATION_SEC = 3L * 3600L + 1800L

    private val DEDUP_STATUSES = setOf(
        Recording.SCHEDULED,
        Recording.ACTIVE,
        Recording.COMPLETE,
        Recording.PARTIAL,
    )

    private data class OccupiedSlot(
        val channelId: String,
        val rawStartMs: Long,
        val rawEndMs: Long,
        val paddedStartMs: Long,
        val paddedEndMs: Long,
        val selectedIndex: Int = -1,
        val existingRecordingId: String? = null,
        val existingStatus: String? = null,
        val existingPrePad: Int = 0,
        val existingPostPad: Int = 0,
    )

    private val AMBIGUOUS_LOCATION_TERMS = setOf(
        "arizona", "atlanta", "austin", "baltimore", "bay area", "boston", "brooklyn", "buffalo",
        "carolina", "charlotte", "chicago", "cincinnati", "cleveland", "colorado", "columbus",
        "connecticut", "dallas", "dc", "denver", "detroit", "dfw", "florida", "georgia",
        "golden state", "green bay", "hartford", "houston", "indiana", "indianapolis",
        "jacksonville", "kansas city", "kentucky", "la", "las vegas", "los angeles",
        "louisiana", "louisville", "memphis", "miami", "michigan", "milwaukee", "minneapolis",
        "minnesota", "nashville", "nebraska", "new england", "new jersey", "new orleans",
        "new york", "nyc", "oakland", "oklahoma", "oklahoma city", "omaha", "orlando",
        "philadelphia", "philly", "phoenix", "pittsburgh", "portland", "providence",
        "raleigh", "sacramento", "saint louis", "salt lake city", "san antonio", "san diego",
        "san francisco", "san jose", "seattle", "south florida", "st louis", "tampa",
        "tampa bay", "tennessee", "texas", "utah", "vegas", "virginia", "washington", "wisconsin",
    )

    internal fun sanitizeTeamAliasTerms(
        query: String,
        teamAliasesByQuery: Map<String, List<String>>,
    ): List<String> {
        val rawAliases = teamAliasesByQuery[query.lowercase(Locale.US)].orEmpty()
        val singleWordCounts = HashMap<String, Int>()
        val seenLists = HashSet<Int>()
        for (list in teamAliasesByQuery.values) {
            if (!seenLists.add(System.identityHashCode(list))) continue
            val seenWordsInTeam = HashSet<String>()
            for (term in list) {
                val low = term.trim().lowercase(Locale.US)
                if (low.length >= 2 && ' ' !in low && seenWordsInTeam.add(low)) {
                    singleWordCounts[low] = (singleWordCounts[low] ?: 0) + 1
                }
            }
        }
        val qLow = query.trim().lowercase(Locale.US)
        val out = LinkedHashSet<String>()
        if (qLow.length >= 2) out.add(query.trim())
        for (raw in rawAliases) {
            val clean = raw.trim()
            val low = clean.lowercase(Locale.US)
            if (low.length < 2) continue
            if (low != qLow) {
                if (low in AMBIGUOUS_LOCATION_TERMS) continue
                if (' ' !in low && (singleWordCounts[low] ?: 0) > 1) continue
            }
            out.add(clean)
        }
        return out.toList()
    }

    /**
     * P1-PERF-01: Bounded heap-safe loader shared between MainViewModel and PeriodicSyncWorker.
     * Avoids `getAllProgramsInWindow` across hundreds of thousands of EPG rows on low-RAM TV sticks.
     */
    suspend fun loadBoundedProgramsAndWinners(
        db: com.dialbird.app.data.db.DialbirdDatabase,
        rules: List<AutoDvrRuleEntity>,
        channels: List<ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        allSourcesById: Map<String, com.dialbird.app.data.db.PlaylistSourceEntity>,
        enabledSourcesById: Map<String, com.dialbird.app.data.db.PlaylistSourceEntity>,
        teamAliasesByQuery: Map<String, List<String>>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Pair<List<EpgProgramEntity>, Map<String, String>> {
        val activeRules = rules.filter { it.enabled }
        if (activeRules.isEmpty() || channels.isEmpty()) return emptyList<EpgProgramEntity>() to emptyMap()

        val epgDao = db.epgProgramDao()
        val dedup = LinkedHashMap<String, EpgProgramEntity>()
        fun acceptAll(rows: List<EpgProgramEntity>) {
            for (p in rows) {
                val k = "${p.sourceId}\u0000${p.tvgIdLower}\u0000${p.startEpochSec}\u0000${p.title}"
                if (k !in dedup) dedup[k] = p
            }
        }
        val channelTvgs = HashSet<String>()
        val chById = channels.associateBy { it.channelId }
        for (rule in activeRules) {
            val type = AutoDvrRuleTypes.normalize(rule.ruleType)
            val query = rule.matchQuery.trim()
            if (type == AutoDvrRuleTypes.CHANNEL_SHOW) {
                val ch = rule.channelId?.let { chById[it] } ?: continue
                val customTvg = channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty()
                val effTvg = customTvg.ifEmpty { ch.tvgIdLower.trim().lowercase(Locale.US) }
                if (effTvg.isNotEmpty()) channelTvgs.add(effTvg)
                continue
            }
            val searchTerms = if (type == AutoDvrRuleTypes.TEAM) {
                sanitizeTeamAliasTerms(query, teamAliasesByQuery).ifEmpty { listOf(query) }
            } else {
                listOf(query)
            }
            for (term in searchTerms.take(6)) {
                val clean = term.trim()
                if (clean.length < 2) continue
                val tokens = clean.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 2 }
                val ftsHits = if (tokens.isNotEmpty() && tokens.size == clean.trim().split(Regex("""\s+""")).size) {
                    val ftsExpr = tokens.joinToString(" AND ") { "${it.lowercase(Locale.US)}*" }
                    runCatching { epgDao.searchProgramsForAutoDvrFts(ftsExpr, windowStartSec, windowEndSec, limit = 200) }
                        .getOrNull()
                } else {
                    null
                }
                val rows = if (!ftsHits.isNullOrEmpty()) {
                    ftsHits
                } else {
                    epgDao.searchProgramsForAutoDvrLike(clean, windowStartSec, windowEndSec, limit = 200)
                }
                acceptAll(rows)
            }
        }
        if (channelTvgs.isNotEmpty()) {
            acceptAll(epgDao.getProgramsForTvgsInWindow(channelTvgs.toList(), windowStartSec, windowEndSec))
        }
        val matchedPrograms = dedup.values.map { prog ->
            val srcOff = enabledSourcesById[prog.sourceId]?.epgOffsetMinutes ?: 0
            if (srcOff != 0) prog.withDisplayOffset(srcOff) else prog
        }
        val matchedTvgs = matchedPrograms.mapTo(HashSet()) { it.tvgIdLower }
        val relevantChannels = if (matchedTvgs.isEmpty()) {
            emptyList()
        } else {
            channels.filter { ch ->
                val customTvg = channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty()
                val effTvg = customTvg.ifEmpty { ch.tvgIdLower.trim().lowercase(Locale.US) }
                effTvg in matchedTvgs
            }
        }
        val availPairs = if (matchedTvgs.isEmpty()) emptyList() else {
            epgDao.getAvailableTvgSourcePairs(matchedTvgs.toList(), windowStartSec)
        }
        val winners = com.dialbird.app.sports.GuideSummaryCache.resolveWinningSourceByChannel(
            channels = relevantChannels,
            availableTvgSources = availPairs,
            channelPrefs = channelPrefs,
            sourcesById = allSourcesById,
        )
        return matchedPrograms to winners
    }

    internal fun buildTeamWordBoundaryRegex(term: String): Regex? {
        val clean = term.trim()
        if (clean.length < 2) return null
        return Regex("""(?i)(?<![\p{L}\p{N}])${Regex.escape(clean)}(?![\p{L}\p{N}])""")
    }

    private fun defaultGameDurationSec(league: String): Long = when (league.trim().lowercase(Locale.US)) {
        "nfl", "cfb", "ncaaf", "mlb", "college-baseball" -> LONG_GAME_DURATION_SEC
        else -> DEFAULT_GAME_DURATION_SEC
    }

    private fun isDuplicateWindow(
        channelId: String,
        startEpochSec: Long,
        endEpochSec: Long,
        occupied: List<OccupiedSlot>,
    ): Boolean {
        val candStartMs = startEpochSec * 1000L
        val candEndMs = endEpochSec * 1000L
        return occupied.any { slot ->
            slot.channelId == channelId && (
                abs(slot.rawStartMs - candStartMs) <= DEDUP_START_TOLERANCE_MS ||
                    (minOf(slot.rawEndMs, candEndMs) - maxOf(slot.rawStartMs, candStartMs)) >= 60_000L
                )
        }
    }

    /**
     * Pure, unit-testable Auto-DVR matching & deduplication engine.
     *
     * Matches enabled [rules] against [upcomingPrograms] (and optionally matched [matchedGames]):
     * - `"TEAM"`: word-boundary case-insensitive team name match against program title/description
     *   and matched sports game titles/competitors.
     * - `"KEYWORD"`: case-insensitive substring match against program title/subtitle/description.
     * - `"CHANNEL_SHOW"`: exact `channelId` match + case-insensitive title match.
     *
     * Filters out past/ending programs (`endEpochSec <= nowSec + 60`), respects parental lock via
     * [parentAllows], and deduplicates against existing `SCHEDULED`/`ACTIVE`/`COMPLETE`/`PARTIAL`
     * recordings on the same channel within ±15 minutes of `startEpochSec` or overlapping windows.
     */
    private fun applyChannelEpgOffset(
        prog: EpgProgramEntity,
        channelId: String,
        channelPrefs: Map<String, ChannelPrefEntity>,
        nowSec: Long,
    ): EpgProgramEntity? {
        val offsetMin = channelPrefs[channelId]?.epgOffsetMinutes ?: 0
        val eff = if (offsetMin != 0) prog.withAdditionalDisplayOffset(offsetMin) else prog
        return if (eff.endEpochSec > nowSec + MIN_FUTURE_END_LEAD_SEC && eff.endEpochSec > eff.startEpochSec) eff else null
    }

    fun findNewProgramsToSchedule(
        rules: List<AutoDvrRuleEntity>,
        upcomingPrograms: List<EpgProgramEntity>,
        channels: List<ChannelEntity>,
        existingRecordings: List<Recording>,
        nowSec: Long,
        maxPerRule: Int = 5,
        matchedGames: List<GameEventItem> = emptyList(),
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        parentAllows: (ChannelEntity) -> Boolean = { true },
        teamAliasesByQuery: Map<String, List<String>> = emptyMap(),
    ): List<AutoDvrProgramCandidate> = planNewProgramsToSchedule(
        rules = rules,
        upcomingPrograms = upcomingPrograms,
        channels = channels,
        existingRecordings = existingRecordings,
        nowSec = nowSec,
        maxPerRule = maxPerRule,
        matchedGames = matchedGames,
        channelPrefs = channelPrefs,
        parentAllows = parentAllows,
        teamAliasesByQuery = teamAliasesByQuery,
    ).candidates

    fun planNewProgramsToSchedule(
        rules: List<AutoDvrRuleEntity>,
        upcomingPrograms: List<EpgProgramEntity>,
        channels: List<ChannelEntity>,
        existingRecordings: List<Recording>,
        nowSec: Long,
        maxPerRule: Int = 5,
        matchedGames: List<GameEventItem> = emptyList(),
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        parentAllows: (ChannelEntity) -> Boolean = { true },
        teamAliasesByQuery: Map<String, List<String>> = emptyMap(),
        winningSourceByChannelId: Map<String, String> = emptyMap(),
    ): AutoDvrSchedulePlan {
        val safeMaxPerRule = maxPerRule.coerceAtLeast(1)
        val activeRules = rules.filter { it.enabled && it.matchQuery.isNotBlank() }
        if (activeRules.isEmpty()) return AutoDvrSchedulePlan(emptyList())

        val allowedChannels = channels.filter(parentAllows)
        if (allowedChannels.isEmpty()) return AutoDvrSchedulePlan(emptyList())

        val channelById = allowedChannels.associateBy { it.channelId }
        val sortedAllowed = allowedChannels.sortedWith(
            compareByDescending<ChannelEntity> { it.visibility == "visible" }
                .thenByDescending { it.heightPx }
                .thenByDescending { it.fpsTier }
                .thenBy { it.channelNumber ?: Int.MAX_VALUE }
                .thenBy { it.sortOrder }
                .thenBy { it.title }
        )

        val channelsByTvg = HashMap<String, MutableList<ChannelEntity>>()
        val effectiveTvgByChannelId = HashMap<String, String>(sortedAllowed.size)
        for (ch in sortedAllowed) {
            val customTvg = channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US).orEmpty()
            val effTvg = customTvg.ifEmpty { ch.tvgIdLower.trim().lowercase(Locale.US) }
            if (effTvg.isNotEmpty()) {
                effectiveTvgByChannelId[ch.channelId] = effTvg
                channelsByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
            }
        }

        val maxPositiveChOffSec = channelPrefs.values
            .maxOfOrNull { it.epgOffsetMinutes.coerceAtLeast(0) }
            ?.times(60L) ?: 0L
        val validPrograms = upcomingPrograms
            .filter { it.endEpochSec + maxPositiveChOffSec > nowSec + MIN_FUTURE_END_LEAD_SEC && it.endEpochSec > it.startEpochSec }
            .sortedBy { it.startEpochSec }

        val validGames = matchedGames
            .filter { game ->
                if (game.isCompleted || game.startTs <= 0L) return@filter false
                val statusLow = "${game.statusName} ${game.statusDetail}".lowercase(Locale.US)
                if ("cancel" in statusLow || "postponed" in statusLow) return@filter false
                val estEnd = game.startTs + defaultGameDurationSec(game.league)
                estEnd > nowSec + MIN_FUTURE_END_LEAD_SEC
            }
            .sortedBy { it.startTs }

        val occupied = existingRecordings
            .filter { it.status in DEDUP_STATUSES }
            .map { rec ->
                val rawStart = (rec.startMs + rec.prePaddingMinutes * 60_000L).coerceAtMost(rec.endMs)
                val rawEnd = (rec.endMs - rec.postPaddingMinutes * 60_000L).coerceAtLeast(rawStart)
                OccupiedSlot(
                    channelId = rec.channelId,
                    rawStartMs = rawStart,
                    rawEndMs = rawEnd,
                    paddedStartMs = rec.startMs,
                    paddedEndMs = rec.endMs,
                    existingRecordingId = rec.id,
                    existingStatus = rec.status,
                    existingPrePad = rec.prePaddingMinutes,
                    existingPostPad = rec.postPaddingMinutes,
                )
            }
            .toMutableList()

        val selected = mutableListOf<AutoDvrProgramCandidate>()
        val trimsByRecordingId = LinkedHashMap<String, ScheduledWindowTrim>()

        for (rule in activeRules) {
            val query = rule.matchQuery.trim()
            val ruleType = AutoDvrRuleTypes.normalize(rule.ruleType)
            val prePad = DvrPaddingPolicy.clampPre(rule.prePaddingMinutes)
            val postPad = DvrPaddingPolicy.clampPost(rule.postPaddingMinutes)
            val ruleCandidates = mutableListOf<AutoDvrProgramCandidate>()

            when (ruleType) {
                AutoDvrRuleTypes.TEAM -> {
                    val terms = sanitizeTeamAliasTerms(query, teamAliasesByQuery)
                    val regexes = terms.mapNotNull(::buildTeamWordBoundaryRegex)
                    if (regexes.isEmpty()) continue

                    // 1. Match EPG programs against title + subtitle ONLY (not description) to prevent false team triggers (P1-DVR-01).
                    for (prog in validPrograms) {
                        val haystack = buildString {
                            append(prog.title)
                            if (prog.subtitle.isNotBlank()) append(' ').append(prog.subtitle)
                        }
                        if (regexes.none { it.containsMatchIn(haystack) }) continue
                        val ch = resolveChannelForProgram(prog, rule.channelId, channelById, channelsByTvg, effectiveTvgByChannelId, winningSourceByChannelId)
                            ?: continue
                        val effProg = applyChannelEpgOffset(prog, ch.channelId, channelPrefs, nowSec) ?: continue
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = ch,
                                title = effProg.title.ifBlank { ch.title },
                                startEpochSec = effProg.startEpochSec,
                                endEpochSec = effProg.endEpochSec,
                                prePaddingMinutes = prePad,
                                postPaddingMinutes = postPad,
                            )
                        )
                    }

                    // 2. Match sports games with resolved feeds
                    for (game in validGames) {
                        val gameHaystack = buildString {
                            append(game.title).append(' ')
                            append(game.shortTitle).append(' ')
                            append(game.homeTeam.name).append(' ')
                            append(game.homeTeam.shortName).append(' ')
                            append(game.homeTeam.nickname).append(' ')
                            append(game.awayTeam.name).append(' ')
                            append(game.awayTeam.shortName).append(' ')
                            append(game.awayTeam.nickname)
                        }
                        val teamKeyHit = game.myTeamKeys.any { it.equals(query, ignoreCase = true) }
                        if (!teamKeyHit && regexes.none { it.containsMatchIn(gameHaystack) }) continue

                        val matchedCh = game.feeds.firstNotNullOfOrNull { feed ->
                            val candidate = channelById[feed.channelId] ?: return@firstNotNullOfOrNull null
                            if (!rule.channelId.isNullOrBlank() && candidate.channelId != rule.channelId) {
                                null
                            } else {
                                candidate
                            }
                        } ?: continue

                        val estEndSec = game.startTs + defaultGameDurationSec(game.league)
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = matchedCh,
                                title = game.title.ifBlank { game.shortTitle.ifBlank { matchedCh.title } },
                                startEpochSec = game.startTs,
                                endEpochSec = estEndSec,
                                prePaddingMinutes = prePad,
                                postPaddingMinutes = postPad,
                            )
                        )
                    }
                }

                AutoDvrRuleTypes.KEYWORD -> {
                    for (prog in validPrograms) {
                        val matches = prog.title.contains(query, ignoreCase = true) ||
                            prog.subtitle.contains(query, ignoreCase = true) ||
                            prog.description.contains(query, ignoreCase = true)
                        if (!matches) continue
                        val ch = resolveChannelForProgram(prog, rule.channelId, channelById, channelsByTvg, effectiveTvgByChannelId, winningSourceByChannelId)
                            ?: continue
                        val effProg = applyChannelEpgOffset(prog, ch.channelId, channelPrefs, nowSec) ?: continue
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = ch,
                                title = effProg.title.ifBlank { ch.title },
                                startEpochSec = effProg.startEpochSec,
                                endEpochSec = effProg.endEpochSec,
                                prePaddingMinutes = prePad,
                                postPaddingMinutes = postPad,
                            )
                        )
                    }
                }

                AutoDvrRuleTypes.CHANNEL_SHOW -> {
                    val targetChId = rule.channelId?.trim().orEmpty()
                    if (targetChId.isEmpty()) continue
                    val targetCh = channelById[targetChId] ?: continue
                    val targetTvg = effectiveTvgByChannelId[targetChId] ?: continue

                    val winningSource = winningSourceByChannelId[targetCh.channelId]
                    val matchingProgs = validPrograms.filter { prog ->
                        prog.tvgIdLower.equals(targetTvg, ignoreCase = true) &&
                            (winningSource == null || prog.sourceId == winningSource) &&
                            (prog.title.contains(query, ignoreCase = true) || prog.subtitle.contains(query, ignoreCase = true))
                    }
                    val sourcePreferred = if (winningSource != null) {
                        matchingProgs
                    } else {
                        matchingProgs.filter { it.sourceId == targetCh.sourceId }.ifEmpty { matchingProgs }
                    }

                    for (prog in sourcePreferred) {
                        val effProg = applyChannelEpgOffset(prog, targetCh.channelId, channelPrefs, nowSec) ?: continue
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = targetCh,
                                title = effProg.title.ifBlank { targetCh.title },
                                startEpochSec = effProg.startEpochSec,
                                endEpochSec = effProg.endEpochSec,
                                prePaddingMinutes = prePad,
                                postPaddingMinutes = postPad,
                            )
                        )
                    }
                }
            }

            var addedForRule = 0
            for (cand in ruleCandidates.sortedBy { it.startEpochSec }) {
                if (addedForRule >= safeMaxPerRule) break
                if (isDuplicateWindow(cand.channel.channelId, cand.startEpochSec, cand.endEpochSec, occupied)) {
                    continue
                }
                val rawStartMs = cand.startEpochSec * 1000L
                val rawEndMs = cand.endEpochSec * 1000L
                var effectiveStartSec = cand.startEpochSec
                var effectiveEndSec = cand.endEpochSec
                var effectivePre = cand.prePaddingMinutes
                var effectivePost = cand.postPaddingMinutes

                val tentativeSelected = HashMap<Int, AutoDvrProgramCandidate>()
                val tentativeSlots = HashMap<Int, OccupiedSlot>()
                val tentativePlanTrims = HashMap<String, ScheduledWindowTrim>()
                val candidateTrims = ArrayList<ScheduledWindowTrim>()

                // Trim/clamp overlapping pre/post padding between back-to-back programs on the same channel
                // (both newly selected candidates and existing SCHEDULED/ACTIVE recordings) so neither
                // program is falsely dropped or rejected by RecordingScheduler's overlap check.
                for (slotIdx in occupied.indices) {
                    var slot = tentativeSlots[slotIdx] ?: occupied[slotIdx]
                    if (slot.channelId != cand.channel.channelId) continue
                    // Completed/partial historical rows only participate in duplicate-window dedup, not live overlap clamping.
                    if (slot.selectedIndex < 0 &&
                        slot.existingStatus != Recording.SCHEDULED &&
                        slot.existingStatus != Recording.ACTIVE
                    ) {
                        continue
                    }
                    // Preceding program on the same channel (including < 60s sub-minute boundary/padding overlap)
                    if (slot.rawStartMs < rawStartMs) {
                        if (slot.selectedIndex >= 0 && slot.paddedEndMs > rawStartMs) {
                            val prevCand = tentativeSelected[slot.selectedIndex] ?: selected[slot.selectedIndex]
                            val maxPrevPost = ((rawStartMs - slot.rawEndMs) / 60_000L).toInt().coerceAtLeast(0)
                            val trimmedPrevPost = minOf(prevCand.postPaddingMinutes, maxPrevPost)
                            if (trimmedPrevPost != prevCand.postPaddingMinutes) {
                                tentativeSelected[slot.selectedIndex] = prevCand.copy(postPaddingMinutes = trimmedPrevPost)
                                slot = slot.copy(paddedEndMs = slot.rawEndMs + trimmedPrevPost * 60_000L)
                                tentativeSlots[slotIdx] = slot
                            }
                        } else if (slot.existingStatus == Recording.SCHEDULED &&
                            slot.existingRecordingId != null &&
                            slot.paddedEndMs > rawStartMs
                        ) {
                            val recId = slot.existingRecordingId
                            val maxPrevPost = ((rawStartMs - slot.rawEndMs) / 60_000L).toInt().coerceAtLeast(0)
                            val trimmedPrevPost = minOf(slot.existingPostPad, maxPrevPost)
                            val newSlotEndMs = slot.rawEndMs + trimmedPrevPost * 60_000L
                            if (newSlotEndMs < slot.paddedEndMs && newSlotEndMs > slot.paddedStartMs) {
                                slot = slot.copy(paddedEndMs = newSlotEndMs, existingPostPad = trimmedPrevPost)
                                tentativeSlots[slotIdx] = slot
                                candidateTrims.add(
                                    ScheduledWindowTrim(
                                        recordingId = recId,
                                        startMs = slot.paddedStartMs,
                                        endMs = slot.paddedEndMs,
                                        prePaddingMinutes = slot.existingPrePad,
                                        postPaddingMinutes = slot.existingPostPad,
                                        trimStart = false,
                                        trimEnd = true,
                                    )
                                )
                                tentativePlanTrims[recId] = ScheduledWindowTrim(
                                    recordingId = recId,
                                    startMs = slot.paddedStartMs,
                                    endMs = slot.paddedEndMs,
                                    prePaddingMinutes = slot.existingPrePad,
                                    postPaddingMinutes = slot.existingPostPad,
                                    trimStart = trimsByRecordingId[recId]?.trimStart == true,
                                    trimEnd = true,
                                )
                            }
                        }
                        val updatedPrevEnd = slot.paddedEndMs
                        if (updatedPrevEnd > rawStartMs) {
                            effectivePre = 0
                            effectiveStartSec = maxOf(effectiveStartSec, (updatedPrevEnd + 999L) / 1000L)
                        } else {
                            val maxPre = ((rawStartMs - updatedPrevEnd) / 60_000L).toInt().coerceAtLeast(0)
                            effectivePre = minOf(effectivePre, maxPre)
                        }
                    }
                    // Following program on the same channel (including < 60s sub-minute boundary/padding overlap)
                    if (slot.rawStartMs > rawStartMs) {
                        if (slot.selectedIndex >= 0 && slot.paddedStartMs < rawEndMs) {
                            val nextCand = tentativeSelected[slot.selectedIndex] ?: selected[slot.selectedIndex]
                            val maxNextPre = ((slot.rawStartMs - rawEndMs) / 60_000L).toInt().coerceAtLeast(0)
                            val trimmedNextPre = minOf(nextCand.prePaddingMinutes, maxNextPre)
                            if (trimmedNextPre != nextCand.prePaddingMinutes) {
                                tentativeSelected[slot.selectedIndex] = nextCand.copy(prePaddingMinutes = trimmedNextPre)
                                slot = slot.copy(paddedStartMs = slot.rawStartMs - trimmedNextPre * 60_000L)
                                tentativeSlots[slotIdx] = slot
                            }
                        } else if (slot.existingStatus == Recording.SCHEDULED &&
                            slot.existingRecordingId != null &&
                            slot.paddedStartMs < rawEndMs
                        ) {
                            val recId = slot.existingRecordingId
                            val maxNextPre = ((slot.rawStartMs - rawEndMs) / 60_000L).toInt().coerceAtLeast(0)
                            val trimmedNextPre = minOf(slot.existingPrePad, maxNextPre)
                            val newSlotStartMs = slot.rawStartMs - trimmedNextPre * 60_000L
                            if (newSlotStartMs > slot.paddedStartMs && newSlotStartMs < slot.paddedEndMs) {
                                slot = slot.copy(paddedStartMs = newSlotStartMs, existingPrePad = trimmedNextPre)
                                tentativeSlots[slotIdx] = slot
                                candidateTrims.add(
                                    ScheduledWindowTrim(
                                        recordingId = recId,
                                        startMs = slot.paddedStartMs,
                                        endMs = slot.paddedEndMs,
                                        prePaddingMinutes = slot.existingPrePad,
                                        postPaddingMinutes = slot.existingPostPad,
                                        trimStart = true,
                                        trimEnd = false,
                                    )
                                )
                                tentativePlanTrims[recId] = ScheduledWindowTrim(
                                    recordingId = recId,
                                    startMs = slot.paddedStartMs,
                                    endMs = slot.paddedEndMs,
                                    prePaddingMinutes = slot.existingPrePad,
                                    postPaddingMinutes = slot.existingPostPad,
                                    trimStart = true,
                                    trimEnd = trimsByRecordingId[recId]?.trimEnd == true,
                                )
                            }
                        }
                        val updatedNextStart = slot.paddedStartMs
                        if (updatedNextStart < rawEndMs) {
                            effectivePost = 0
                            effectiveEndSec = minOf(effectiveEndSec, updatedNextStart / 1000L)
                        } else {
                            val maxPost = ((updatedNextStart - rawEndMs) / 60_000L).toInt().coerceAtLeast(0)
                            effectivePost = minOf(effectivePost, maxPost)
                        }
                    }
                }

                if (effectiveEndSec - effectiveStartSec < MIN_FUTURE_END_LEAD_SEC ||
                    effectiveEndSec <= nowSec + MIN_FUTURE_END_LEAD_SEC
                ) {
                    continue
                }

                for ((idx, upd) in tentativeSelected) selected[idx] = upd
                for ((idx, upd) in tentativeSlots) occupied[idx] = upd
                trimsByRecordingId.putAll(tentativePlanTrims)

                val adjusted = cand.copy(
                    startEpochSec = effectiveStartSec,
                    endEpochSec = effectiveEndSec,
                    prePaddingMinutes = effectivePre,
                    postPaddingMinutes = effectivePost,
                    requiredTrims = candidateTrims.toList(),
                )
                val newIdx = selected.size
                selected.add(adjusted)
                val adjStartMs = effectiveStartSec * 1000L
                val adjEndMs = effectiveEndSec * 1000L
                val paddedStartMs = adjStartMs - effectivePre * 60_000L
                val paddedEndMs = adjEndMs + effectivePost * 60_000L
                occupied.add(
                    OccupiedSlot(
                        channelId = cand.channel.channelId,
                        rawStartMs = adjStartMs,
                        rawEndMs = adjEndMs,
                        paddedStartMs = paddedStartMs,
                        paddedEndMs = paddedEndMs,
                        selectedIndex = newIdx,
                    )
                )
                addedForRule++
            }
        }

        return AutoDvrSchedulePlan(
            candidates = selected,
            trims = trimsByRecordingId.values.toList(),
        )
    }

    private fun resolveChannelForProgram(
        prog: EpgProgramEntity,
        restrictedChannelId: String?,
        channelById: Map<String, ChannelEntity>,
        channelsByTvg: Map<String, List<ChannelEntity>>,
        effectiveTvgByChannelId: Map<String, String>,
        winningSourceByChannelId: Map<String, String> = emptyMap(),
    ): ChannelEntity? {
        val tvg = prog.tvgIdLower.trim().lowercase(Locale.US)
        if (tvg.isEmpty()) return null
        fun matchesWinner(ch: ChannelEntity): Boolean {
            if (winningSourceByChannelId.isEmpty()) return true
            val winner = winningSourceByChannelId[ch.channelId] ?: return false
            return winner == prog.sourceId
        }
        if (!restrictedChannelId.isNullOrBlank()) {
            val ch = channelById[restrictedChannelId] ?: return null
            val effTvg = effectiveTvgByChannelId[ch.channelId] ?: return null
            return if (effTvg == tvg && matchesWinner(ch)) ch else null
        }
        val candidates = channelsByTvg[tvg]?.filter(::matchesWinner) ?: return null
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it.sourceId == prog.sourceId } ?: candidates.firstOrNull()
    }

    suspend fun evaluateAndSchedule(
        context: Context,
        rules: List<AutoDvrRuleEntity>,
        upcomingPrograms: List<EpgProgramEntity>,
        channels: List<ChannelEntity>,
        existingRecordings: List<Recording>,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        maxPerRule: Int = 5,
        matchedGames: List<GameEventItem> = emptyList(),
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        parentAllows: (ChannelEntity) -> Boolean = { true },
        teamAliasesByQuery: Map<String, List<String>> = emptyMap(),
        winningSourceByChannelId: Map<String, String> = emptyMap(),
        // BACKGROUND when invoked from WorkManager: already-airing matches are started via an exact
        // alarm instead of a (disallowed) direct background foreground-service start.
        startMode: RecordingStartMode = RecordingStartMode.FOREGROUND,
        scheduleFn: (suspend (Recording, Int, Int) -> Unit)? = null,
        trimFn: (suspend (ScheduledWindowTrim) -> Unit)? = null,
        scheduleWithTrimsFn: suspend (Recording, Int, Int, List<ScheduledWindowTrim>) -> Unit = { item, pre, post, trims ->
            if (scheduleFn != null) {
                scheduleFn(item, pre, post)
                if (trimFn != null) {
                    for (trim in trims) {
                        try {
                            trimFn(trim)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                }
            } else {
                RecordingScheduler.schedule(
                    context = context,
                    item = item,
                    prePaddingMinutes = pre,
                    postPaddingMinutes = post,
                    trims = trims,
                    startMode = startMode,
                )
            }
        },
    ): AutoDvrEvaluationResult {
        val plan = planNewProgramsToSchedule(
            rules = rules,
            upcomingPrograms = upcomingPrograms,
            channels = channels,
            existingRecordings = existingRecordings,
            nowSec = nowSec,
            maxPerRule = maxPerRule,
            matchedGames = matchedGames,
            channelPrefs = channelPrefs,
            parentAllows = parentAllows,
            teamAliasesByQuery = teamAliasesByQuery,
            winningSourceByChannelId = winningSourceByChannelId,
        )
        val candidates = plan.candidates
        var scheduled = 0
        var skipped = 0
        for (cand in candidates) {
            val effectiveGroup = channelPrefs[cand.channel.channelId]?.customGroup?.trim()?.takeIf { it.isNotEmpty() }
                ?: cand.channel.bucket
            val recording = Recording(
                channelId = cand.channel.channelId,
                sourceId = cand.channel.sourceId,
                channelTitle = cand.channel.title,
                groupKey = effectiveGroup,
                feedKey = cand.channel.canonicalKey,
                title = cand.title,
                startMs = cand.startEpochSec * 1000L,
                endMs = cand.endEpochSec * 1000L,
            )
            try {
                scheduleWithTrimsFn(recording, cand.prePaddingMinutes, cand.postPaddingMinutes, cand.requiredTrims)
                scheduled++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                skipped++
            }
        }
        return AutoDvrEvaluationResult(
            candidatesMatched = candidates.size,
            scheduledCount = scheduled,
            skippedCount = skipped,
        )
    }
}
