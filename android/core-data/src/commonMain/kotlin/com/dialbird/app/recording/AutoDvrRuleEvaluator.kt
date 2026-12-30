package com.dialbird.app.recording

import com.dialbird.app.data.UnicodeTextUtils
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.sports.GameEventItem
import kotlinx.datetime.DateTimeUnit
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs

/**
 * A booking can spend time in a platform queue after evaluation. Carry the exact
 * rule through that suspend call, without storing planning data in Recording.
 * Local schedulers must check again inside their write transaction before trims.
 */
private class EvaluatedRule(val rule: AutoDvrRuleEntity) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<EvaluatedRule>
}

private class ChangedAutoDvrRule : IllegalStateException("Recording rule changed")

suspend fun requireCurrentAutoDvrRule(db: com.dialbird.app.data.db.DialbirdDatabase) {
    val expected = kotlin.coroutines.coroutineContext[EvaluatedRule]?.rule ?: return
    if (db.autoDvrRuleDao().getEnabledById(expected.id) != expected) throw ChangedAutoDvrRule()
}

object AutoDvrRuleTypes {
    const val TEAM = "TEAM"
    const val KEYWORD = "KEYWORD"
    const val CHANNEL_SHOW = "CHANNEL_SHOW"
    const val RECURRING = "RECURRING"

    fun normalize(raw: String): String = when (raw.trim().uppercase()) {
        TEAM -> TEAM
        CHANNEL_SHOW -> CHANNEL_SHOW
        RECURRING -> RECURRING
        else -> KEYWORD
    }
}

enum class AutoDvrSkipReason {
    DISMISSED_BY_USER,
    ALREADY_BOOKED,
    CAPACITY_CONFLICT,
    PARENTAL_BLOCKED,
    T01_GUIDE_HELD,
    DUPLICATE_GAME_OR_SHOW,
}

data class SkippedAutoDvrCandidate(
    val ruleId: String,
    val channelId: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val reason: AutoDvrSkipReason,
    val detail: String = "",
)

data class AutoDvrProgramCandidate(
    val rule: AutoDvrRuleEntity,
    val channel: ChannelEntity,
    val title: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val prePaddingMinutes: Int,
    val postPaddingMinutes: Int,
    val requiredTrims: List<ScheduledWindowTrim> = emptyList(),
    val programUid: String = "",
)

typealias AutoDvrCandidate = AutoDvrProgramCandidate

sealed class AutoDvrReconcileDecision {
    data class Create(val candidate: AutoDvrProgramCandidate) : AutoDvrReconcileDecision()
    data class Unchanged(val recordingId: String, val ruleId: String) : AutoDvrReconcileDecision()
    data class Retime(
        val recordingId: String,
        val ruleId: String,
        val oldStartMs: Long,
        val oldEndMs: Long,
        val newStartMs: Long,
        val newEndMs: Long,
        val newTitle: String,
        val programUid: String,
        val prePaddingMinutes: Int = 0,
        val postPaddingMinutes: Int = 0,
    ) : AutoDvrReconcileDecision()
    data class Conflict(val ruleId: String, val title: String, val reason: String) : AutoDvrReconcileDecision()
    data class Skip(val skipped: SkippedAutoDvrCandidate) : AutoDvrReconcileDecision()
    data class Remove(val recordingId: String, val ruleId: String, val reason: String) : AutoDvrReconcileDecision()
}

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
    val skippedCandidates: List<SkippedAutoDvrCandidate> = emptyList(),
    val retimeDecisions: List<AutoDvrReconcileDecision.Retime> = emptyList(),
    val decisions: List<AutoDvrReconcileDecision> = emptyList(),
)

typealias AutoDvrPlanResult = AutoDvrSchedulePlan

data class AutoDvrEvaluationResult(
    val candidatesMatched: Int,
    val scheduledCount: Int,
    val skippedCount: Int,
    /** Subset of skipped submissions that failed outside booking validation or a changed rule. */
    val failedCount: Int = 0,
    /** Number of existing rule-owned scheduled recordings retimed from authoritative guide updates (D07). */
    val retimedCount: Int = 0,
)

object AutoDvrRuleEvaluator {
    fun resolveAutoDvrOwnerProfile(
        allProfiles: List<UserProfileEntity>,
        fallbackProfile: UserProfileEntity?,
    ): UserProfileEntity? =
        allProfiles.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile }
            ?: allProfiles.firstOrNull { !it.isKidsProfile && it.allowedGroupsJson.isNullOrBlank() }
            ?: allProfiles.firstOrNull { !it.isKidsProfile }
            ?: allProfiles.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID }
            ?: fallbackProfile

    private fun AutoDvrRuleEntity.isFollow() =
        id.startsWith("follow_") && AutoDvrRuleTypes.normalize(ruleType) == AutoDvrRuleTypes.KEYWORD

    private const val MIN_FUTURE_END_LEAD_SEC = 60L

    /** Guide times can still move, so a guide listing is booked automatically only this long before it starts. */
    const val MAX_BOOKING_LEAD_SEC = 62L * 3600L
    private const val DEDUP_START_TOLERANCE_MS = 15L * 60_000L
    private const val RETIME_SHIFT_WINDOW_MS = 3L * 3600L * 1000L
    private const val RETIME_UID_SHIFT_WINDOW_MS = 24L * 3600L * 1000L
    private const val DEFAULT_GAME_DURATION_SEC = 3L * 3600L
    private const val LONG_GAME_DURATION_SEC = 3L * 3600L + 1800L
    private const val SQLITE_IN_CHUNK_SIZE = 500
    private const val AUTO_DVR_TERM_PAGE_LIMIT = 500
    private const val MAX_AUTO_DVR_TERM_ROWS = 2_000
    private const val MAX_AUTO_DVR_TERM_SCANNED_PAGES = 20
    private const val MAX_AUTO_DVR_TERM_SCANNED_ROWS = MAX_AUTO_DVR_TERM_SCANNED_PAGES * AUTO_DVR_TERM_PAGE_LIMIT

    private val DEDUP_STATUSES = setOf(
        Recording.SCHEDULED,
        Recording.ACTIVE,
        Recording.COMPLETE,
        Recording.PARTIAL,
        Recording.DISMISSED,
    )

    private data class OccupiedSlot(
        val channelId: String,
        val rawStartMs: Long,
        val rawEndMs: Long,
        val paddedStartMs: Long,
        val paddedEndMs: Long,
        val normalizedTitle: String = "",
        val programUid: String = "",
        val autoRuleId: String? = null,
        val selectedIndex: Int = -1,
        val existingRecordingId: String? = null,
        val existingStatus: String? = null,
        val existingDetailCode: String? = null,
        val existingPrePad: Int = 0,
        val existingPostPad: Int = 0,
        val isLiveSlot: Boolean = selectedIndex >= 0 ||
            existingStatus == Recording.SCHEDULED ||
            existingStatus == Recording.ACTIVE,
    )

    private data class AcceptedWindow(
        val startMs: Long,
        val endMs: Long,
        val normalizedTitle: String,
        val skipReason: AutoDvrSkipReason = AutoDvrSkipReason.DUPLICATE_GAME_OR_SHOW,
    )

    private data class RetimePair(
        val rec: Recording,
        val candIdx: Int,
        val priorityTier: Int,
        val startDeltaMs: Long,
        val endDeltaMs: Long,
    )

    fun computeProgramUid(prog: EpgProgramEntity): String = prog.catchupId.trim()

    fun computeGameProgramUid(game: GameEventItem): String {
        val cleanId = game.gameId.trim()
        if (cleanId.isEmpty()) return ""
        val league = game.league.trim().lowercase()
        return if (league.isNotEmpty()) "game:$league:$cleanId" else "game:$cleanId"
    }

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

    private val SPORT_CATEGORY_RE = Regex(
        """sport|deporte|esporte|ball\b|f[u\u00FA]tbol|futebol|calcio|soccer|hockey|golf|tennis|racing|motor|boxing|wrestling|rugby|""" +
            """cricket|lacrosse|martial|olympic|\b(nfl|w?nba|mlb|nhl|mls|ncaa|ufc|mma|nascar)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_SPORT_CATEGORY_RE = Regex(
        """\b(news|newsmagazine|weather|talk|public affairs|movies?|films?|sitcom|drama|soap|reality|documentary|""" +
            """cooking|travel|children|kids|game show|religious|consumer|shopping)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val VERSUS_RE = Regex("""\bvs?\b""", RegexOption.IGNORE_CASE)

    /**
     * A college team's name is often just its state, so local news names it too. Only a guide that labels the
     * program as something else rules it out; unlabelled programs still count.
     */
    private fun isLabelledNonSport(prog: EpgProgramEntity): Boolean =
        NON_SPORT_CATEGORY_RE.containsMatchIn(prog.category) &&
            !SPORT_CATEGORY_RE.containsMatchIn(prog.category) &&
            !VERSUS_RE.containsMatchIn(prog.title) && !VERSUS_RE.containsMatchIn(prog.subtitle)

    fun sanitizeTeamAliasTerms(
        query: String,
        teamAliasesByQuery: Map<String, List<String>>,
    ): List<String> {
        val rawAliases = teamAliasesByQuery[query.lowercase()].orEmpty()
        val singleWordCounts = HashMap<String, Int>()
        val seenLists = ArrayList<List<String>>()
        for (list in teamAliasesByQuery.values) {
            if (seenLists.any { it === list }) continue; seenLists.add(list)
            val seenWordsInTeam = HashSet<String>()
            for (term in list) {
                val low = term.trim().lowercase()
                if (low.length >= 2 && ' ' !in low && seenWordsInTeam.add(low)) {
                    singleWordCounts[low] = (singleWordCounts[low] ?: 0) + 1
                }
            }
        }
        val qLow = query.trim().lowercase()
        val out = LinkedHashSet<String>()
        if (qLow.length >= 2) out.add(query.trim())
        for (raw in rawAliases) {
            val clean = raw.trim()
            val low = clean.lowercase()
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
     * Avoids reading the whole guide window across hundreds of thousands of EPG rows on low-RAM TV sticks.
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
        effectiveGuideIds: Map<String, String> = emptyMap(),
    ): Pair<List<EpgProgramEntity>, Map<String, String>> {
        val activeRules = rules.filter { it.enabled }
        if (activeRules.isEmpty() || channels.isEmpty()) return emptyList<EpgProgramEntity>() to emptyMap()

        val epgDao = db.epgProgramDao()
        fun effectiveTvg(ch: ChannelEntity): String =
            channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase().orEmpty()
                .ifEmpty { effectiveGuideIds[ch.channelId]?.trim()?.lowercase().orEmpty() }
                .ifEmpty { ch.tvgIdLower.trim().lowercase() }
        val channelsByTvg = channels.groupBy(::effectiveTvg)
        val resolvedTvgs = HashSet<String>()
        val winners = HashMap<String, String>()
        suspend fun resolveSources(rows: List<EpgProgramEntity>) {
            val needed = rows.mapNotNull { row ->
                row.tvgIdLower.takeIf { it.isNotEmpty() && it in channelsByTvg && resolvedTvgs.add(it) }
            }
            for (chunk in needed.chunked(SQLITE_IN_CHUNK_SIZE)) {
                winners.putAll(com.dialbird.app.sports.GuideSummaryCache.resolveWinningSourceByChannel(
                    channels = chunk.flatMap { channelsByTvg.getValue(it) },
                    availableTvgSources = epgDao.getAvailableTvgSourcePairs(chunk, windowStartSec),
                    channelPrefs = channelPrefs,
                    sourcesById = allSourcesById,
                    effectiveGuideIds = effectiveGuideIds,
                ))
            }
        }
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
            // B-M14: RECURRING wall-clock rules never inspect upcoming EPG rows.
            if (type == AutoDvrRuleTypes.RECURRING) continue
            val query = rule.matchQuery.trim()
            if (type == AutoDvrRuleTypes.CHANNEL_SHOW || !rule.channelId.isNullOrBlank()) {
                val ch = rule.channelId?.let { chById[it] } ?: continue
                val effTvg = effectiveTvg(ch)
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
                if (clean.isEmpty() || (type == AutoDvrRuleTypes.TEAM && clean.length < 2)) continue
                // Full-text prefixes suit team names, but can never exhaust a keyword's infix hits.
                val tokens = if (type == AutoDvrRuleTypes.TEAM) {
                    UnicodeTextUtils.splitAlnum(clean).filter { it.length >= 2 }
                } else {
                    emptyList()
                }
                var ftsExpr = if (tokens.isNotEmpty() && tokens.size == clean.split(WHITESPACE_SPLIT_RE).size) {
                    tokens.joinToString(" ") { "${it.lowercase()}*" }
                } else {
                    null
                }
                var afterStartSec = Long.MIN_VALUE
                var afterId = Long.MIN_VALUE
                var remaining = MAX_AUTO_DVR_TERM_ROWS
                var scannedPages = 0
                var scannedRows = 0
                while (windowStartSec < windowEndSec &&
                    remaining > 0 &&
                    scannedPages < MAX_AUTO_DVR_TERM_SCANNED_PAGES &&
                    scannedRows < MAX_AUTO_DVR_TERM_SCANNED_ROWS
                ) {
                    val pageLimit = minOf(AUTO_DVR_TERM_PAGE_LIMIT, MAX_AUTO_DVR_TERM_SCANNED_ROWS - scannedRows)
                    val ftsHits = ftsExpr?.let { expression ->
                        runSuspendCatching {
                            epgDao.searchProgramsForAutoDvrFts(
                                expression, windowStartSec, windowEndSec, pageLimit, afterStartSec, afterId,
                            )
                        }.getOrNull()
                    }
                    val rows = ftsHits ?: run {
                        ftsExpr = null
                        epgDao.searchProgramsForAutoDvrLike(
                            clean, windowStartSec, windowEndSec, pageLimit, afterStartSec, afterId,
                        )
                    }
                    scannedPages++
                    scannedRows += rows.size
                    // Advance over every raw hit, but only spend the bounded candidate budget on
                    // programs the selected channels can actually use. Do not shrink the query
                    // to one row at a time when only one candidate slot remains.
                    resolveSources(rows)
                    val eligible = rows.asSequence().filter { p ->
                        (!rule.newOnly || !p.isPreviouslyShown) &&
                            (!rule.isFollow() || UxPreferencesStore.matchesFollowedTitle(query, p.title)) &&
                            channelsByTvg[p.tvgIdLower]?.any { winners[it.channelId] == p.sourceId } == true
                    }.take(remaining).toList()
                    acceptAll(eligible)
                    remaining -= eligible.size
                    if (rows.size < pageLimit) break
                    afterStartSec = rows.last().startEpochSec
                    afterId = rows.last().id
                }
            }
        }
        if (channelTvgs.isNotEmpty()) {
            for (chunk in channelTvgs.toList().chunked(SQLITE_IN_CHUNK_SIZE)) {
                val rows = epgDao.getProgramsForTvgsInWindow(chunk, windowStartSec, windowEndSec)
                resolveSources(rows)
                acceptAll(rows)
            }
        }
        val matchedPrograms = dedup.values.map { prog ->
            val srcOff = enabledSourcesById[prog.sourceId]?.epgOffsetMinutes ?: 0
            if (srcOff != 0) prog.withDisplayOffset(srcOff) else prog
        }
        return matchedPrograms to winners
    }

    private val WHITESPACE_SPLIT_RE = Regex("""\s+""")

    fun buildTeamWordBoundaryRegex(term: String): Regex? {
        val clean = term.trim()
        if (clean.length < 2) return null
        return Regex("""(?i)(?<![A-Za-z0-9])${Regex.escape(clean)}(?![A-Za-z0-9])""")
    }

    private fun defaultGameDurationSec(league: String): Long = when (league.trim().lowercase()) {
        "nfl", "cfb", "ncaaf", "mlb", "college-baseball" -> LONG_GAME_DURATION_SEC
        else -> DEFAULT_GAME_DURATION_SEC
    }

    private fun isDismissedSlot(slot: OccupiedSlot): Boolean =
        slot.existingStatus == Recording.DISMISSED ||
            (slot.existingStatus == Recording.FAILED && slot.existingDetailCode == RecordingDetailCodes.STOPPED_BY_USER)

    private fun matchesSlotIdentity(
        slot: OccupiedSlot,
        candNormTitle: String,
        candProgramUid: String,
    ): Boolean {
        if (candProgramUid.isNotBlank() && slot.programUid.isNotBlank() && slot.programUid == candProgramUid) {
            return true
        }
        return candNormTitle.isNotEmpty() && slot.normalizedTitle == candNormTitle
    }

    fun blocksFollowRecording(
        rec: Recording,
        title: String,
        startMs: Long,
        endMs: Long,
        programUid: String = "",
    ): Boolean {
        if (rec.status !in DEDUP_STATUSES &&
            !(rec.status == Recording.FAILED && rec.detailCode == RecordingDetailCodes.STOPPED_BY_USER)
        ) return false
        val start = (rec.startMs + rec.prePaddingMinutes * 60_000L).coerceAtMost(rec.endMs)
        val end = (rec.endMs - rec.postPaddingMinutes * 60_000L).coerceAtLeast(start)
        // Two adjacent episodes can share a title and have starts only minutes apart.
        if (!(start < endMs && startMs < end)) return false
        val isLiveSlot = rec.status == Recording.SCHEDULED || rec.status == Recording.ACTIVE
        if (isLiveSlot) return true
        // Non-live/dismissed rows consume zero channel capacity: suppress only when identity matches.
        val candNormTitle = SmartChannelMapper.normalizeSearchBlob(title)
        val recNormTitle = SmartChannelMapper.normalizeSearchBlob(rec.title)
        val sameIdentity = (programUid.isNotBlank() && rec.programUid.isNotBlank() && rec.programUid == programUid) ||
            (candNormTitle.isNotEmpty() && recNormTitle == candNormTitle)
        if (!sameIdentity) return false
        return overlapsMajority(start, end, startMs, endMs) || abs(start - startMs) <= DEDUP_START_TOLERANCE_MS
    }

    /**
     * Classifies whether a same-channel [occupied] slot suppresses a candidate and returns the
     * structured [AutoDvrSkipReason] (D02).
     *
     * Live slots (`isLiveSlot == true`) enforce channel occupancy (`>= 60_000L` overlap) while
     * distinguishing `ALREADY_BOOKED` from `CAPACITY_CONFLICT`. Non-live/dismissed slots consume
     * zero capacity and suppress ONLY on matching identity (title / programUid / same rule with
     * majority overlap).
     */
    private fun findSameChannelSkipReason(
        channelId: String,
        ruleId: String,
        title: String,
        programUid: String,
        startEpochSec: Long,
        endEpochSec: Long,
        occupied: List<OccupiedSlot>,
    ): Pair<AutoDvrSkipReason, String>? {
        val candStartMs = startEpochSec * 1000L
        val candEndMs = endEpochSec * 1000L
        val candNormTitle = SmartChannelMapper.normalizeSearchBlob(title)

        // Pass 1: Identity matches (dismissed / already booked) take precedence over capacity conflict.
        for (slot in occupied) {
            if (slot.channelId != channelId) continue
            val sameIdentity = matchesSlotIdentity(slot, candNormTitle, programUid)
            val sameRuleMajority = !sameIdentity &&
                slot.autoRuleId != null &&
                slot.autoRuleId == ruleId &&
                overlapsMajority(slot.rawStartMs, slot.rawEndMs, candStartMs, candEndMs)
            if (!sameIdentity && !sameRuleMajority) continue

            val overlaps = slot.rawStartMs < candEndMs && candStartMs < slot.rawEndMs
            val majority = overlapsMajority(slot.rawStartMs, slot.rawEndMs, candStartMs, candEndMs)
            val withinTolerance = overlaps && abs(slot.rawStartMs - candStartMs) <= DEDUP_START_TOLERANCE_MS
            if (majority || withinTolerance) {
                return if (isDismissedSlot(slot)) {
                    AutoDvrSkipReason.DISMISSED_BY_USER to "Dismissed by user"
                } else {
                    AutoDvrSkipReason.ALREADY_BOOKED to "Programme already scheduled or recorded"
                }
            }
        }

        // Pass 2: Live channel occupancy (SCHEDULED / ACTIVE / newly selected) >= 60s overlap.
        // Non-live/dismissed rows consume ZERO tuner/channel capacity and never trigger CAPACITY_CONFLICT.
        for (slot in occupied) {
            if (slot.channelId != channelId || !slot.isLiveSlot) continue
            val overlapMs = minOf(slot.rawEndMs, candEndMs) - maxOf(slot.rawStartMs, candStartMs)
            if (overlapMs >= 60_000L) {
                return AutoDvrSkipReason.CAPACITY_CONFLICT to "Channel occupied by another live or scheduled recording"
            }
        }

        return null
    }

    private fun overlapsMajority(startA: Long, endA: Long, startB: Long, endB: Long): Boolean {
        val overlap = minOf(endA, endB) - maxOf(startA, startB)
        if (overlap <= 0L) return false
        // Simulcasts cover most of both broadcasts. A brief update wholly within a
        // game cannot stand in for the game, even if the update is in higher quality.
        return overlap * 2L > maxOf(endA - startA, endB - startB)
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
        channel: ChannelEntity,
        channelPrefs: Map<String, ChannelPrefEntity>,
        nowSec: Long,
    ): EpgProgramEntity? {
        // User override plus the playlist's per-channel tvg-shift (both are guide display offsets).
        val offsetMin = (channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes
        val eff = if (offsetMin != 0) prog.withAdditionalDisplayOffset(offsetMin) else prog
        return eff.takeIf {
            it.endEpochSec > nowSec + MIN_FUTURE_END_LEAD_SEC && it.endEpochSec > it.startEpochSec &&
                it.startEpochSec < nowSec + MAX_BOOKING_LEAD_SEC
        }
    }

    /**
     * Reconciles rule-owned scheduled recordings against authoritative upcoming guide listings,
     * returning explicit [AutoDvrReconcileDecision] items (`Create`, `Unchanged`, `Retime`,
     * `Conflict`, `Skip`, `Remove`) for D02 & D07.
     */
    fun reconcileRuleRecordings(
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
        parentAllowsProgram: (ChannelEntity, EpgProgramEntity) -> Boolean = { _, _ -> true },
        effectiveGuideIds: Map<String, String> = emptyMap(),
        heldSourceIds: Set<String> = emptySet(),
        parentAllowsRating: (String?) -> Boolean = { true },
    ): List<AutoDvrReconcileDecision> = planNewProgramsToSchedule(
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
        parentAllowsProgram = parentAllowsProgram,
        effectiveGuideIds = effectiveGuideIds,
        heldSourceIds = heldSourceIds,
        parentAllowsRating = parentAllowsRating,
    ).decisions

    /**
     * Unconditionally computes rating backfills (`recordingId to strictestRating`) for all
     * scheduled recordings with blank `contentRating`, independent of whether Auto-DVR rules
     * exist or parental controls are currently locked (D07).
     */
    fun backfillScheduledRatings(
        scheduledRecordings: List<Recording>,
        upcomingPrograms: List<EpgProgramEntity>,
        channels: List<ChannelEntity>,
        winningSourceByChannel: Map<String, String> = emptyMap(),
        nowSec: Long = 0L,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        sourcesById: Map<String, com.dialbird.app.data.db.PlaylistSourceEntity> = emptyMap(),
        effectiveGuideIds: Map<String, String> = emptyMap(),
    ): List<Pair<String, String>> {
        val booked = scheduledRecordings.filter {
            it.status == Recording.SCHEDULED &&
                it.contentRating.isBlank() &&
                (nowSec <= 0L || it.endMs > nowSec * 1000L)
        }
        if (booked.isEmpty() || upcomingPrograms.isEmpty() || channels.isEmpty()) return emptyList()
        val channelById = channels.associateBy { it.channelId }
        val programsByTvg = upcomingPrograms.groupBy { it.tvgIdLower.trim().lowercase() }
        val effectiveWinners = if (winningSourceByChannel.isNotEmpty() || sourcesById.isEmpty()) {
            winningSourceByChannel
        } else {
            val availablePairs = upcomingPrograms
                .map { com.dialbird.app.data.db.TvgSourcePair(it.tvgIdLower.trim().lowercase(), it.sourceId) }
                .distinct()
            com.dialbird.app.sports.GuideSummaryCache.resolveWinningSourceByChannel(
                channels = channels,
                availableTvgSources = availablePairs,
                channelPrefs = channelPrefs,
                sourcesById = sourcesById,
                effectiveGuideIds = effectiveGuideIds,
            )
        }
        val out = ArrayList<Pair<String, String>>()
        for (rec in booked) {
            val channel = channelById[rec.channelId] ?: continue
            val pref = channelPrefs[channel.channelId]
            val tvg = pref?.customEpgTvgId?.trim()?.lowercase().orEmpty()
                .ifEmpty { effectiveGuideIds[channel.channelId]?.trim()?.lowercase().orEmpty() }
                .ifEmpty { channel.tvgIdLower.trim().lowercase() }
            if (tvg.isEmpty()) continue
            val rawStart = rec.startMs / 1000L + rec.prePaddingMinutes * 60L
            val rawEnd = rec.endMs / 1000L - rec.postPaddingMinutes * 60L
            val winStart = if (rawEnd > rawStart) rawStart else rec.startMs / 1000L
            val winEnd = if (rawEnd > rawStart) rawEnd else rec.endMs / 1000L
            if (winEnd <= winStart) continue
            val chOffset = ((pref?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes) * 60L
            val overlapping = programsByTvg[tvg].orEmpty().filter { prog ->
                val shift = chOffset + (sourcesById[prog.sourceId]?.epgOffsetMinutes ?: 0) * 60L
                prog.startEpochSec + shift < winEnd && prog.endEpochSec + shift > winStart
            }
            if (overlapping.isEmpty()) continue
            val winner = effectiveWinners[channel.channelId] ?: channel.sourceId
            val selected = overlapping.filter { it.sourceId == winner }.ifEmpty { overlapping }
            val rating = ParentalGate.strictestRating(selected.map { it.contentRating })
            if (rating.isNotBlank()) {
                out.add(rec.id to rating)
            }
        }
        return out
    }

    /**
     * Unconditional DB rating backfill helper for scheduled recordings (D07). Safe to call even
     * when `rules.isEmpty()` or parental controls are locked.
     */
    suspend fun backfillScheduledRatingsInDb(
        db: com.dialbird.app.data.db.DialbirdDatabase,
        channels: List<ChannelEntity>,
        nowSec: Long,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        sourcesById: Map<String, com.dialbird.app.data.db.PlaylistSourceEntity> = emptyMap(),
        effectiveGuideIds: Map<String, String> = emptyMap(),
        winningSourceByChannel: Map<String, String> = emptyMap(),
        existingRecordings: List<Recording>? = null,
    ): Int {
        val scheduled = (existingRecordings ?: db.recordingDao().pending()).filter {
            it.status == Recording.SCHEDULED && it.contentRating.isBlank() && it.endMs > nowSec * 1000L
        }
        if (scheduled.isEmpty() || channels.isEmpty()) return 0
        val allSources = sourcesById.ifEmpty {
            db.playlistSourceDao().getAll().associateBy { it.id }
        }
        val enabledSources = allSources.filterValues { it.enabled }
        val margin = enabledSources.values.maxOfOrNull { abs(it.epgOffsetMinutes.toLong()) * 60L } ?: 0L
        val channelById = channels.associateBy { it.channelId }
        val epgDao = db.epgProgramDao()
        val winners = HashMap(winningSourceByChannel)
        var filled = 0
        for (rec in scheduled) {
            val channel = channelById[rec.channelId] ?: continue
            val pref = channelPrefs[channel.channelId]
            val tvg = pref?.customEpgTvgId?.trim()?.lowercase().orEmpty()
                .ifEmpty { effectiveGuideIds[channel.channelId]?.trim()?.lowercase().orEmpty() }
                .ifEmpty { channel.tvgIdLower.trim().lowercase() }
            if (tvg.isEmpty()) continue
            val rawStart = rec.startMs / 1000L + rec.prePaddingMinutes * 60L
            val rawEnd = rec.endMs / 1000L - rec.postPaddingMinutes * 60L
            val winStart = if (rawEnd > rawStart) rawStart else rec.startMs / 1000L
            val winEnd = if (rawEnd > rawStart) rawEnd else rec.endMs / 1000L
            if (winEnd <= winStart) continue
            val offset = ((pref?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes) * 60L
            val rows = epgDao.getProgramsForTvgsInWindow(
                listOf(tvg),
                winStart - offset - margin,
                winEnd - offset + margin,
            )
            if (rows.isEmpty()) continue
            val winner = winners.getOrPut(channel.channelId) {
                val pairs = rows.map { com.dialbird.app.data.db.TvgSourcePair(tvg, it.sourceId) }.distinct()
                com.dialbird.app.sports.GuideSummaryCache.resolveWinningSourceByChannel(
                    channels = listOf(channel),
                    availableTvgSources = pairs,
                    channelPrefs = channelPrefs,
                    sourcesById = allSources,
                    effectiveGuideIds = effectiveGuideIds,
                )[channel.channelId] ?: channel.sourceId
            }
            val overlapping = rows.filter {
                val shift = offset + (enabledSources[it.sourceId]?.epgOffsetMinutes ?: 0) * 60L
                it.startEpochSec + shift < winEnd && it.endEpochSec + shift > winStart
            }
            val selected = overlapping.filter { it.sourceId == winner }.ifEmpty { overlapping }
            val rating = ParentalGate.strictestRating(selected.map { it.contentRating })
            if (rating.isNotBlank() &&
                db.recordingDao().fillScheduledRating(rec.id, rec.startMs, rec.endMs, rating) > 0
            ) {
                filled++
            }
        }
        return filled
    }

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
        parentAllowsProgram: (ChannelEntity, EpgProgramEntity) -> Boolean = { _, _ -> true },
        effectiveGuideIds: Map<String, String> = emptyMap(),
        heldSourceIds: Set<String> = emptySet(),
        parentAllowsRating: (String?) -> Boolean = { true },
    ): AutoDvrSchedulePlan {
        val safeMaxPerRule = maxPerRule.coerceAtLeast(1)
        // A recurring rule follows the clock and needs no search term.
        val activeRules = rules.filter {
            it.enabled && (it.matchQuery.isNotBlank() || AutoDvrRuleTypes.normalize(it.ruleType) == AutoDvrRuleTypes.RECURRING)
        }
        if (activeRules.isEmpty()) return AutoDvrSchedulePlan(emptyList())

        // A Jellyfin tuner cannot be recorded, so a rule must pick the same channel from another source.
        val allowedChannels = channels.filter { !SourceType.playsOnlyInApp(it.sourceId) && parentAllows(it) }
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
            val customTvg = channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase().orEmpty()
            val effTvg = customTvg
                .ifEmpty { effectiveGuideIds[ch.channelId]?.trim()?.lowercase().orEmpty() }
                .ifEmpty { ch.tvgIdLower.trim().lowercase() }
            if (effTvg.isNotEmpty()) {
                effectiveTvgByChannelId[ch.channelId] = effTvg
                channelsByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
            }
        }

        val maxPositiveChOffSec = ((channelPrefs.values
            .maxOfOrNull { it.epgOffsetMinutes.coerceAtLeast(0) } ?: 0) +
            (sortedAllowed.maxOfOrNull { it.tvgShiftMinutes.coerceAtLeast(0) } ?: 0)) * 60L
        val validPrograms = upcomingPrograms
            .filter { it.endEpochSec + maxPositiveChOffSec > nowSec + MIN_FUTURE_END_LEAD_SEC && it.endEpochSec > it.startEpochSec }
            .sortedBy { it.startEpochSec }
        val validProgramsByTvg = validPrograms.groupBy { it.tvgIdLower.trim().lowercase() }

        val validGames = matchedGames
            .filter { game ->
                if (game.isCompleted || game.startTs <= 0L) return@filter false
                val statusLow = "${game.statusName} ${game.statusDetail}".lowercase()
                if ("cancel" in statusLow || "postponed" in statusLow) return@filter false
                val estEnd = game.startTs + defaultGameDurationSec(game.league)
                estEnd > nowSec + MIN_FUTURE_END_LEAD_SEC
            }
            .sortedBy { it.startTs }

        val occupied = existingRecordings
            .filter {
                it.status in DEDUP_STATUSES ||
                    (it.status == Recording.FAILED && it.detailCode == RecordingDetailCodes.STOPPED_BY_USER)
            }
            .map { rec ->
                val rawStart = (rec.startMs + rec.prePaddingMinutes * 60_000L).coerceAtMost(rec.endMs)
                val rawEnd = (rec.endMs - rec.postPaddingMinutes * 60_000L).coerceAtLeast(rawStart)
                OccupiedSlot(
                    channelId = rec.channelId,
                    rawStartMs = rawStart,
                    rawEndMs = rawEnd,
                    paddedStartMs = rec.startMs,
                    paddedEndMs = rec.endMs,
                    normalizedTitle = SmartChannelMapper.normalizeSearchBlob(rec.title),
                    programUid = rec.programUid.trim(),
                    autoRuleId = rec.autoRuleId,
                    existingRecordingId = rec.id,
                    existingStatus = rec.status,
                    existingDetailCode = rec.detailCode,
                    existingPrePad = rec.prePaddingMinutes,
                    existingPostPad = rec.postPaddingMinutes,
                    isLiveSlot = rec.status == Recording.SCHEDULED || rec.status == Recording.ACTIVE,
                )
            }
            .toMutableList()

        val selected = mutableListOf<AutoDvrProgramCandidate>()
        val trimsByRecordingId = LinkedHashMap<String, ScheduledWindowTrim>()
        val skippedCandidates = mutableListOf<SkippedAutoDvrCandidate>()
        val retimeDecisions = mutableListOf<AutoDvrReconcileDecision.Retime>()
        val decisions = mutableListOf<AutoDvrReconcileDecision>()
        val channelPrefOrder = sortedAllowed.withIndex().associate { it.value.channelId to it.index }
        val nowMs = nowSec * 1000L

        fun recordSkip(
            ruleId: String,
            channelId: String,
            title: String,
            startMs: Long,
            endMs: Long,
            reason: AutoDvrSkipReason,
            detail: String = "",
        ) {
            val skip = SkippedAutoDvrCandidate(
                ruleId = ruleId,
                channelId = channelId,
                title = title,
                startMs = startMs,
                endMs = endMs,
                reason = reason,
                detail = detail,
            )
            skippedCandidates.add(skip)
            decisions.add(AutoDvrReconcileDecision.Skip(skip))
        }

        fun isChannelGuideHeld(channel: ChannelEntity): Boolean =
            heldSourceIds.isNotEmpty() &&
                (channel.sourceId in heldSourceIds || winningSourceByChannelId[channel.channelId] in heldSourceIds)

        fun isRecordingGuideHeld(rec: Recording): Boolean =
            heldSourceIds.isNotEmpty() &&
                (rec.sourceId in heldSourceIds || winningSourceByChannelId[rec.channelId] in heldSourceIds)

        fun windowAllowedByParental(
            channel: ChannelEntity,
            startSec: Long,
            endSec: Long,
        ): Boolean {
            val tvg = effectiveTvgByChannelId[channel.channelId]
            val offsetSec = ((channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes) * 60L
            val overlapping = if (tvg != null) {
                val allForTvg = validProgramsByTvg[tvg].orEmpty().map { prog ->
                    if (offsetSec != 0L) prog.withAdditionalDisplayOffset((offsetSec / 60L).toInt()) else prog
                }.filter { it.startEpochSec < endSec && it.endEpochSec > startSec }
                val winner = winningSourceByChannelId[channel.channelId] ?: channel.sourceId
                allForTvg.filter { it.sourceId == winner }.ifEmpty { allForTvg }
            } else {
                emptyList()
            }
            if (overlapping.any { !parentAllowsProgram(channel, it) }) return false
            val strictest = ParentalGate.strictestRating(overlapping.map { it.contentRating })
            return parentAllowsRating(strictest)
        }

        for (rule in activeRules) {
            val query = rule.matchQuery.trim()
            val ruleType = AutoDvrRuleTypes.normalize(rule.ruleType)
            val prePad = DvrPaddingPolicy.clampPre(rule.prePaddingMinutes)
            val postPad = DvrPaddingPolicy.clampPost(rule.postPaddingMinutes)
            val ruleCandidates = mutableListOf<AutoDvrProgramCandidate>()
            val trackedProgramUids = existingRecordings.mapNotNullTo(HashSet()) { rec ->
                rec.programUid.trim().takeIf {
                    it.isNotEmpty() &&
                        rec.autoRuleId == rule.id &&
                        rec.status == Recording.SCHEDULED &&
                        !rec.userOverridden &&
                        rec.endMs > nowMs
                }
            }

            // Protect rule-owned bookings belonging to a T01-held guide source before matching/retiming.
            val t01ProtectedRecIds = HashSet<String>()
            if (heldSourceIds.isNotEmpty()) {
                for (rec in existingRecordings) {
                    if (rec.autoRuleId == rule.id &&
                        rec.status == Recording.SCHEDULED &&
                        rec.endMs > nowMs &&
                        isRecordingGuideHeld(rec)
                    ) {
                        t01ProtectedRecIds.add(rec.id)
                        decisions.add(AutoDvrReconcileDecision.Unchanged(rec.id, rule.id))
                        recordSkip(
                            ruleId = rule.id,
                            channelId = rec.channelId,
                            title = rec.title,
                            startMs = rec.startMs,
                            endMs = rec.endMs,
                            reason = AutoDvrSkipReason.T01_GUIDE_HELD,
                            detail = "Guide source is held under T01 protection",
                        )
                    }
                }
            }

            when (ruleType) {
                AutoDvrRuleTypes.TEAM -> {
                    val terms = sanitizeTeamAliasTerms(query, teamAliasesByQuery)
                    val cleanTerms = terms.map { it.trim() }.filter { it.length >= 2 }
                    if (cleanTerms.isEmpty()) continue

                    // 1. Match EPG programs against title + subtitle ONLY (not description) to prevent false team triggers (P1-DVR-01).
                    for (prog in validPrograms) {
                        if (rule.newOnly && prog.isPreviouslyShown) continue
                        if (SmartChannelMapper.isGuideFiller(prog.title, prog.subtitle) || isLabelledNonSport(prog)) continue
                        val haystack = buildString {
                            append(prog.title)
                            if (prog.subtitle.isNotBlank()) append(' ').append(prog.subtitle)
                        }
                        val trackedUidMatch = trackedProgramUids.isNotEmpty() &&
                            prog.catchupId.isNotBlank() &&
                            prog.catchupId.trim() in trackedProgramUids
                        if (!trackedUidMatch && cleanTerms.none { UnicodeTextUtils.containsWordMatch(haystack, it) }) continue
                        val ch = resolveChannelForProgram(prog, rule.channelId, channelById, channelsByTvg, effectiveTvgByChannelId, winningSourceByChannelId)
                            ?: continue
                        val effProg = applyChannelEpgOffset(prog, ch, channelPrefs, nowSec) ?: continue
                        val candTitle = effProg.title.ifBlank { ch.title }
                        if (prog.sourceId in heldSourceIds || isChannelGuideHeld(ch)) {
                            recordSkip(rule.id, ch.channelId, candTitle, effProg.startEpochSec * 1000L, effProg.endEpochSec * 1000L, AutoDvrSkipReason.T01_GUIDE_HELD, "Guide source is held under T01 protection")
                            continue
                        }
                        if (!parentAllowsProgram(ch, effProg) || !parentAllowsRating(effProg.contentRating)) {
                            recordSkip(rule.id, ch.channelId, candTitle, effProg.startEpochSec * 1000L, effProg.endEpochSec * 1000L, AutoDvrSkipReason.PARENTAL_BLOCKED, "Blocked by parental controls")
                            continue
                        }
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = ch,
                                title = candTitle,
                                startEpochSec = effProg.startEpochSec,
                                endEpochSec = effProg.endEpochSec,
                                prePaddingMinutes = prePad,
                                postPaddingMinutes = postPad,
                                programUid = computeProgramUid(effProg),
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
                        if (!teamKeyHit && cleanTerms.none { UnicodeTextUtils.containsWordMatch(gameHaystack, it) }) continue

                        val feed = game.feeds.firstOrNull {
                            it.channelId in channelById && (rule.channelId.isNullOrBlank() || it.channelId == rule.channelId)
                        } ?: continue
                        // A channel confirmed by the guide waits as long as the listing itself.
                        if (feed.carriageConfidence == "confirmed_xmltv" && game.startTs >= nowSec + MAX_BOOKING_LEAD_SEC) continue
                        val matchedCh = channelById.getValue(feed.channelId)
                        val estEndSec = game.startTs + defaultGameDurationSec(game.league)
                        val gameTitle = game.title.ifBlank { game.shortTitle.ifBlank { matchedCh.title } }
                        if (isChannelGuideHeld(matchedCh)) {
                            recordSkip(rule.id, matchedCh.channelId, gameTitle, game.startTs * 1000L, estEndSec * 1000L, AutoDvrSkipReason.T01_GUIDE_HELD, "Guide source is held under T01 protection")
                            continue
                        }
                        if (!windowAllowedByParental(matchedCh, game.startTs, estEndSec)) {
                            recordSkip(rule.id, matchedCh.channelId, gameTitle, game.startTs * 1000L, estEndSec * 1000L, AutoDvrSkipReason.PARENTAL_BLOCKED, "Blocked by parental controls")
                            continue
                        }
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = matchedCh,
                                title = gameTitle,
                                startEpochSec = game.startTs,
                                endEpochSec = estEndSec,
                                prePaddingMinutes = prePad,
                                postPaddingMinutes = postPad,
                                programUid = computeGameProgramUid(game),
                            )
                        )
                    }
                }

                AutoDvrRuleTypes.KEYWORD -> {
                    for (prog in validPrograms) {
                        if (rule.newOnly && prog.isPreviouslyShown) continue
                        if (SmartChannelMapper.isGuideFiller(prog.title, prog.subtitle)) continue
                        val trackedUidMatch = trackedProgramUids.isNotEmpty() &&
                            prog.catchupId.isNotBlank() &&
                            prog.catchupId.trim() in trackedProgramUids
                        val matches = trackedUidMatch || if (rule.isFollow()) {
                            UxPreferencesStore.matchesFollowedTitle(query, prog.title)
                        } else {
                            prog.title.contains(query, ignoreCase = true) ||
                                prog.subtitle.contains(query, ignoreCase = true) ||
                                prog.description.contains(query, ignoreCase = true)
                        }
                        if (!matches) continue
                        val ch = resolveChannelForProgram(prog, rule.channelId, channelById, channelsByTvg, effectiveTvgByChannelId, winningSourceByChannelId)
                            ?: continue
                        val effProg = applyChannelEpgOffset(prog, ch, channelPrefs, nowSec) ?: continue
                        val candTitle = effProg.title.ifBlank { ch.title }
                        if (prog.sourceId in heldSourceIds || isChannelGuideHeld(ch)) {
                            recordSkip(rule.id, ch.channelId, candTitle, effProg.startEpochSec * 1000L, effProg.endEpochSec * 1000L, AutoDvrSkipReason.T01_GUIDE_HELD, "Guide source is held under T01 protection")
                            continue
                        }
                        if (!parentAllowsProgram(ch, effProg) || !parentAllowsRating(effProg.contentRating)) {
                            recordSkip(rule.id, ch.channelId, candTitle, effProg.startEpochSec * 1000L, effProg.endEpochSec * 1000L, AutoDvrSkipReason.PARENTAL_BLOCKED, "Blocked by parental controls")
                            continue
                        }
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = ch,
                                title = candTitle,
                                startEpochSec = effProg.startEpochSec,
                                endEpochSec = effProg.endEpochSec,
                                prePaddingMinutes = prePad,
                                postPaddingMinutes = postPad,
                                programUid = computeProgramUid(effProg),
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
                        !(rule.newOnly && prog.isPreviouslyShown) &&
                            prog.tvgIdLower.equals(targetTvg, ignoreCase = true) &&
                            (winningSource == null || prog.sourceId == winningSource) &&
                            (prog.title.contains(query, ignoreCase = true) ||
                                prog.subtitle.contains(query, ignoreCase = true) ||
                                (trackedProgramUids.isNotEmpty() &&
                                    prog.catchupId.isNotBlank() &&
                                    prog.catchupId.trim() in trackedProgramUids))
                    }
                    val sourcePreferred = if (winningSource != null) {
                        matchingProgs
                    } else {
                        matchingProgs.filter { it.sourceId == targetCh.sourceId }.ifEmpty { matchingProgs }
                    }

                    for (prog in sourcePreferred) {
                        val effProg = applyChannelEpgOffset(prog, targetCh, channelPrefs, nowSec) ?: continue
                        val candTitle = effProg.title.ifBlank { targetCh.title }
                        if (prog.sourceId in heldSourceIds || isChannelGuideHeld(targetCh)) {
                            recordSkip(rule.id, targetCh.channelId, candTitle, effProg.startEpochSec * 1000L, effProg.endEpochSec * 1000L, AutoDvrSkipReason.T01_GUIDE_HELD, "Guide source is held under T01 protection")
                            continue
                        }
                        if (!parentAllowsProgram(targetCh, effProg) || !parentAllowsRating(effProg.contentRating)) {
                            recordSkip(rule.id, targetCh.channelId, candTitle, effProg.startEpochSec * 1000L, effProg.endEpochSec * 1000L, AutoDvrSkipReason.PARENTAL_BLOCKED, "Blocked by parental controls")
                            continue
                        }
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = targetCh,
                                title = candTitle,
                                startEpochSec = effProg.startEpochSec,
                                endEpochSec = effProg.endEpochSec,
                                prePaddingMinutes = prePad,
                                postPaddingMinutes = postPad,
                                programUid = computeProgramUid(effProg),
                            )
                        )
                    }
                }

                AutoDvrRuleTypes.RECURRING -> {
                    val targetChId = rule.channelId?.trim().orEmpty()
                    if (targetChId.isNotEmpty() && rule.recurrenceRule.isNotBlank() &&
                        rule.recurrenceStartMinutes in 0..1439 && rule.recurrenceDurationMinutes in 1..480
                    ) {
                        val targetCh = channelById[targetChId]
                        if (targetCh != null) {
                            val occurrences = expandRecurringOccurrencesUtc(
                                rule = rule,
                                nowSec = nowSec,
                                horizonDays = 7,
                                maxOccurrences = maxPerRule.coerceIn(1, 7),
                            )
                            val occTitle = rule.label.ifBlank { rule.matchQuery.ifBlank { targetCh.title } }
                            for ((occStart, occEnd) in occurrences) {
                                if (!windowAllowedByParental(targetCh, occStart, occEnd)) {
                                    recordSkip(rule.id, targetCh.channelId, occTitle, occStart * 1000L, occEnd * 1000L, AutoDvrSkipReason.PARENTAL_BLOCKED, "Blocked by parental controls")
                                    continue
                                }
                                ruleCandidates.add(
                                    AutoDvrProgramCandidate(
                                        rule = rule,
                                        channel = targetCh,
                                        title = occTitle,
                                        startEpochSec = occStart,
                                        endEpochSec = occEnd,
                                        prePaddingMinutes = prePad,
                                        postPaddingMinutes = postPad,
                                    )
                                )
                            }
                        }
                    }
                }
            }

            val ruleAcceptedWindows = ArrayList<AcceptedWindow>()
            val pairedCandidateIndices = HashSet<Int>()

            // D07: Reconcile rule-owned future recordings against authoritative guide changes (retime / title update / unchanged).
            if (ruleType != AutoDvrRuleTypes.RECURRING) {
                val ruleOwnedLive = existingRecordings.filter { rec ->
                    rec.autoRuleId == rule.id &&
                        rec.endMs > nowMs &&
                        (rec.status == Recording.SCHEDULED || rec.status == Recording.ACTIVE) &&
                        rec.id !in t01ProtectedRecIds
                }
                if (ruleOwnedLive.isNotEmpty()) {
                    val matchedRecIds = HashSet<String>()
                    val pairCandidates = ArrayList<RetimePair>()
                    for (rec in ruleOwnedLive) {
                        val recRawStartMs = (rec.startMs + rec.prePaddingMinutes * 60_000L).coerceAtMost(rec.endMs)
                        val recRawEndMs = (rec.endMs - rec.postPaddingMinutes * 60_000L).coerceAtLeast(recRawStartMs)
                        val recNormTitle = SmartChannelMapper.normalizeSearchBlob(rec.title)
                        val recUid = rec.programUid.trim()
                        for (candIdx in ruleCandidates.indices) {
                            val cand = ruleCandidates[candIdx]
                            if (cand.channel.channelId != rec.channelId) continue
                            val candStartMs = cand.startEpochSec * 1000L
                            val candEndMs = cand.endEpochSec * 1000L
                            val candNormTitle = SmartChannelMapper.normalizeSearchBlob(cand.title)
                            val candUid = cand.programUid.trim()
                            val startDelta = abs(candStartMs - recRawStartMs)
                            val endDelta = abs(candEndMs - recRawEndMs)
                            val exactWindow = candStartMs == recRawStartMs && candEndMs == recRawEndMs
                            val uidMatch = recUid.isNotEmpty() && candUid.isNotEmpty() && recUid == candUid
                            val titleMatch = recNormTitle.isNotEmpty() && candNormTitle == recNormTitle
                            val majority = overlapsMajority(recRawStartMs, recRawEndMs, candStartMs, candEndMs)

                            val tier = when {
                                exactWindow && (titleMatch || uidMatch) -> 0
                                exactWindow -> 1
                                uidMatch && startDelta <= RETIME_UID_SHIFT_WINDOW_MS -> 2
                                titleMatch && startDelta <= RETIME_SHIFT_WINDOW_MS -> 3
                                majority -> 4
                                else -> -1
                            }
                            if (tier >= 0) {
                                pairCandidates.add(RetimePair(rec, candIdx, tier, startDelta, endDelta))
                            }
                        }
                    }
                    pairCandidates.sortWith(
                        compareBy<RetimePair> { it.priorityTier }
                            .thenBy { it.startDeltaMs }
                            .thenBy { it.endDeltaMs }
                    )
                    for (pair in pairCandidates) {
                        if (pair.rec.id in matchedRecIds || pair.candIdx in pairedCandidateIndices) continue
                        matchedRecIds.add(pair.rec.id)
                        pairedCandidateIndices.add(pair.candIdx)
                        val rec = pair.rec
                        val cand = ruleCandidates[pair.candIdx]
                        val candStartMs = cand.startEpochSec * 1000L
                        val candEndMs = cand.endEpochSec * 1000L
                        val candNormTitle = SmartChannelMapper.normalizeSearchBlob(cand.title)
                        ruleAcceptedWindows.add(AcceptedWindow(candStartMs, candEndMs, candNormTitle, AutoDvrSkipReason.ALREADY_BOOKED))

                        if (rec.status == Recording.ACTIVE || rec.userOverridden) {
                            decisions.add(AutoDvrReconcileDecision.Unchanged(rec.id, rule.id))
                            continue
                        }
                        val effPre = rec.prePaddingMinutes.coerceAtLeast(0)
                        val effPost = rec.postPaddingMinutes.coerceAtLeast(0)
                        val newStartMs = if (effPre > 0 && candStartMs > nowMs) {
                            maxOf(nowMs, candStartMs - effPre * 60_000L)
                        } else {
                            candStartMs - effPre * 60_000L
                        }
                        val newEndMs = candEndMs + effPost * 60_000L
                        val newTitle = cand.title.ifBlank { rec.title }
                        val newUid = cand.programUid.ifBlank { rec.programUid }
                        val changed = newStartMs != rec.startMs ||
                            newEndMs != rec.endMs ||
                            newTitle != rec.title ||
                            (newUid.isNotBlank() && newUid != rec.programUid)
                        if (!changed) {
                            decisions.add(AutoDvrReconcileDecision.Unchanged(rec.id, rule.id))
                            continue
                        }
                        val windowMoved = newStartMs != rec.startMs || newEndMs != rec.endMs
                        val conflictSlot = if (windowMoved) {
                            occupied.firstOrNull { slot ->
                                slot.isLiveSlot &&
                                    slot.channelId == rec.channelId &&
                                    slot.existingRecordingId != rec.id &&
                                    slot.paddedStartMs < newEndMs && newStartMs < slot.paddedEndMs
                            }
                        } else {
                            null
                        }
                        if (conflictSlot != null) {
                            decisions.add(
                                AutoDvrReconcileDecision.Conflict(
                                    ruleId = rule.id,
                                    title = newTitle,
                                    reason = "Retimed window conflicts with existing recording ${conflictSlot.existingRecordingId ?: "scheduled"}",
                                )
                            )
                            continue
                        }
                        val retime = AutoDvrReconcileDecision.Retime(
                            recordingId = rec.id,
                            ruleId = rule.id,
                            oldStartMs = rec.startMs,
                            oldEndMs = rec.endMs,
                            newStartMs = newStartMs,
                            newEndMs = newEndMs,
                            newTitle = newTitle,
                            programUid = newUid,
                            prePaddingMinutes = effPre,
                            postPaddingMinutes = effPost,
                        )
                        retimeDecisions.add(retime)
                        decisions.add(retime)
                        val slotIdx = occupied.indexOfFirst { it.existingRecordingId == rec.id }
                        if (slotIdx >= 0) {
                            occupied[slotIdx] = occupied[slotIdx].copy(
                                rawStartMs = candStartMs,
                                rawEndMs = candEndMs,
                                paddedStartMs = newStartMs,
                                paddedEndMs = newEndMs,
                                normalizedTitle = SmartChannelMapper.normalizeSearchBlob(newTitle),
                                programUid = newUid.trim(),
                            )
                        }
                    }
                    // Unpaired rule-owned future recordings stay Unchanged (never auto-removed on transient empty guides).
                    for (rec in ruleOwnedLive) {
                        if (rec.id !in matchedRecIds) {
                            decisions.add(AutoDvrReconcileDecision.Unchanged(rec.id, rule.id))
                        }
                    }
                }
            }

            val ruleUnpinned = rule.channelId.isNullOrBlank()
            if (ruleUnpinned && ruleType == AutoDvrRuleTypes.TEAM) {
                // A game that is already booked (or dismissed) on one channel must not be booked again on
                // another channel that lists it under a different title. This runs before the main loop
                // because the other channel's airing can sort first. The booking must cover most of the
                // airing itself: a short show next to or inside the game is not a booking of the game.
                // Non-live/dismissed rows must also match identity (or same rule) so unrelated dismissals never suppress.
                for (cand in ruleCandidates) {
                    val candStartMs = cand.startEpochSec * 1000L
                    val candEndMs = cand.endEpochSec * 1000L
                    val candNormTitle = SmartChannelMapper.normalizeSearchBlob(cand.title)
                    val matchedSlot = occupied.firstOrNull { slot ->
                        slot.channelId == cand.channel.channelId &&
                            (minOf(slot.rawEndMs, candEndMs) - maxOf(slot.rawStartMs, candStartMs)) * 2L > candEndMs - candStartMs &&
                            (slot.isLiveSlot ||
                                matchesSlotIdentity(slot, candNormTitle, cand.programUid) ||
                                (slot.autoRuleId != null && slot.autoRuleId == rule.id))
                    }
                    if (matchedSlot != null) {
                        val reason = if (isDismissedSlot(matchedSlot)) {
                            AutoDvrSkipReason.DISMISSED_BY_USER
                        } else {
                            AutoDvrSkipReason.DUPLICATE_GAME_OR_SHOW
                        }
                        ruleAcceptedWindows.add(AcceptedWindow(candStartMs, candEndMs, "", reason))
                    }
                }
            }
            var addedForRule = 0
            val indexedCandidates = ruleCandidates.withIndex()
                .filter { it.index !in pairedCandidateIndices }
                .sortedWith(
                    compareBy<IndexedValue<AutoDvrProgramCandidate>> { it.value.startEpochSec }
                        .thenBy { channelPrefOrder[it.value.channel.channelId] ?: Int.MAX_VALUE }
                )
            for ((_, cand) in indexedCandidates) {
                if (addedForRule >= safeMaxPerRule) break
                val rawStartMs = cand.startEpochSec * 1000L
                val rawEndMs = cand.endEpochSec * 1000L
                val sameChSkip = findSameChannelSkipReason(
                    channelId = cand.channel.channelId,
                    ruleId = rule.id,
                    title = cand.title,
                    programUid = cand.programUid,
                    startEpochSec = cand.startEpochSec,
                    endEpochSec = cand.endEpochSec,
                    occupied = occupied,
                )
                if (sameChSkip != null) {
                    recordSkip(rule.id, cand.channel.channelId, cand.title, rawStartMs, rawEndMs, sameChSkip.first, sameChSkip.second)
                    continue
                }
                val candNormTitle = SmartChannelMapper.normalizeSearchBlob(cand.title)
                if (ruleUnpinned) {
                    // M93: Cross-channel dedup within the same unpinned rule.
                    val acceptedMatch = when (ruleType) {
                        AutoDvrRuleTypes.TEAM -> ruleAcceptedWindows.firstOrNull { w ->
                            overlapsMajority(w.startMs, w.endMs, rawStartMs, rawEndMs)
                        }
                        else -> if (candNormTitle.isNotEmpty()) {
                            ruleAcceptedWindows.firstOrNull { w ->
                                w.normalizedTitle == candNormTitle && overlapsMajority(w.startMs, w.endMs, rawStartMs, rawEndMs)
                            }
                        } else {
                            null
                        }
                    }
                    val crossSlotMatch = if (acceptedMatch == null) {
                        occupied.firstOrNull { slot ->
                            slot.channelId != cand.channel.channelId &&
                                overlapsMajority(slot.rawStartMs, slot.rawEndMs, rawStartMs, rawEndMs) &&
                                matchesSlotIdentity(slot, candNormTitle, cand.programUid)
                        }
                    } else {
                        null
                    }
                    if (acceptedMatch != null) {
                        recordSkip(
                            rule.id,
                            cand.channel.channelId,
                            cand.title,
                            rawStartMs,
                            rawEndMs,
                            acceptedMatch.skipReason,
                            "Same programme already handled on another channel",
                        )
                        continue
                    }
                    if (crossSlotMatch != null) {
                        val reason = if (isDismissedSlot(crossSlotMatch)) {
                            AutoDvrSkipReason.DISMISSED_BY_USER
                        } else {
                            AutoDvrSkipReason.DUPLICATE_GAME_OR_SHOW
                        }
                        recordSkip(
                            rule.id,
                            cand.channel.channelId,
                            cand.title,
                            rawStartMs,
                            rawEndMs,
                            reason,
                            "Matching programme already exists on another channel",
                        )
                        continue
                    }
                }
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
                    // Completed/partial/dismissed historical rows never participate in live overlap clamping.
                    if (!slot.isLiveSlot) {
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
                    recordSkip(
                        rule.id,
                        cand.channel.channelId,
                        cand.title,
                        rawStartMs,
                        rawEndMs,
                        AutoDvrSkipReason.CAPACITY_CONFLICT,
                        "Window trimmed below minimum duration by adjacent recording",
                    )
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
                decisions.add(AutoDvrReconcileDecision.Create(adjusted))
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
                        normalizedTitle = candNormTitle,
                        programUid = cand.programUid.trim(),
                        autoRuleId = rule.id,
                        selectedIndex = newIdx,
                        isLiveSlot = true,
                    )
                )
                ruleAcceptedWindows.add(AcceptedWindow(adjStartMs, adjEndMs, candNormTitle, AutoDvrSkipReason.DUPLICATE_GAME_OR_SHOW))
                addedForRule++
            }
        }

        // Refresh Create decisions with any subsequent padding trims applied to earlier selected candidates.
        val finalDecisions = decisions.map { dec ->
            if (dec is AutoDvrReconcileDecision.Create) {
                val updatedCand = selected.firstOrNull {
                    it.rule.id == dec.candidate.rule.id &&
                        it.channel.channelId == dec.candidate.channel.channelId &&
                        it.title == dec.candidate.title &&
                        it.startEpochSec == dec.candidate.startEpochSec
                } ?: dec.candidate
                AutoDvrReconcileDecision.Create(updatedCand)
            } else {
                dec
            }
        }

        return AutoDvrSchedulePlan(
            candidates = selected,
            trims = trimsByRecordingId.values.toList(),
            skippedCandidates = skippedCandidates,
            retimeDecisions = retimeDecisions,
            decisions = finalDecisions,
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
        val tvg = prog.tvgIdLower.trim().lowercase()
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
        rules: List<AutoDvrRuleEntity>,
        upcomingPrograms: List<EpgProgramEntity>,
        channels: List<ChannelEntity>,
        existingRecordings: List<Recording>,
        nowSec: Long = kotlin.time.Clock.System.now().toEpochMilliseconds() / 1000L,
        maxPerRule: Int = 5,
        matchedGames: List<GameEventItem> = emptyList(),
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        parentAllows: (ChannelEntity) -> Boolean = { true },
        teamAliasesByQuery: Map<String, List<String>> = emptyMap(),
        winningSourceByChannelId: Map<String, String> = emptyMap(),
        scheduleFn: (suspend (Recording, Int, Int) -> Unit)? = null,
        trimFn: (suspend (ScheduledWindowTrim) -> Unit)? = null,
        scheduleWithTrimsFn: (suspend (Recording, Int, Int, List<ScheduledWindowTrim>) -> Unit)? = null,
        parentAllowsProgram: (ChannelEntity, EpgProgramEntity) -> Boolean = { _, _ -> true },
        effectiveGuideIds: Map<String, String> = emptyMap(),
        guideDb: com.dialbird.app.data.db.DialbirdDatabase? = null,
        // Followed programmes are preference-backed and do not have a rule table row.
        persistedRules: Set<AutoDvrRuleEntity> = emptySet(),
        heldSourceIds: Set<String> = emptySet(),
        parentAllowsRating: (String?) -> Boolean = { true },
        retimeFn: (suspend (AutoDvrReconcileDecision.Retime) -> Unit)? = null,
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
            parentAllowsProgram = parentAllowsProgram,
            teamAliasesByQuery = teamAliasesByQuery,
            winningSourceByChannelId = winningSourceByChannelId,
            effectiveGuideIds = effectiveGuideIds,
            heldSourceIds = heldSourceIds,
            parentAllowsRating = parentAllowsRating,
        )
        val candidates = plan.candidates
        val currentWindowByRecId = HashMap<String, ScheduledWindowTrim>(existingRecordings.size)
        for (rec in existingRecordings) {
            currentWindowByRecId[rec.id] = ScheduledWindowTrim(
                recordingId = rec.id,
                startMs = rec.startMs,
                endMs = rec.endMs,
                prePaddingMinutes = rec.prePaddingMinutes,
                postPaddingMinutes = rec.postPaddingMinutes,
                trimStart = false,
                trimEnd = false,
            )
        }

        fun revalidateTrims(rawTrims: List<ScheduledWindowTrim>): List<ScheduledWindowTrim> {
            if (rawTrims.isEmpty()) return emptyList()
            val out = ArrayList<ScheduledWindowTrim>(rawTrims.size)
            for (trim in rawTrims) {
                val cur = currentWindowByRecId[trim.recordingId]
                val effective = if (cur != null) {
                    val mergedStartMs = if (trim.trimStart) trim.startMs else cur.startMs
                    val mergedEndMs = if (trim.trimEnd) trim.endMs else cur.endMs
                    val mergedPre = if (trim.trimStart) trim.prePaddingMinutes else cur.prePaddingMinutes
                    val mergedPost = if (trim.trimEnd) trim.postPaddingMinutes else cur.postPaddingMinutes
                    trim.copy(
                        startMs = mergedStartMs,
                        endMs = mergedEndMs,
                        prePaddingMinutes = mergedPre,
                        postPaddingMinutes = mergedPost,
                    )
                } else {
                    trim
                }
                if (effective.endMs > effective.startMs &&
                    (cur == null ||
                        effective.startMs != cur.startMs ||
                        effective.endMs != cur.endMs ||
                        effective.prePaddingMinutes != cur.prePaddingMinutes ||
                        effective.postPaddingMinutes != cur.postPaddingMinutes)
                ) {
                    out.add(effective)
                }
            }
            return out
        }

        val executor: suspend (Recording, Int, Int, List<ScheduledWindowTrim>) -> Unit =
            scheduleWithTrimsFn ?: { item, pre, post, trims ->
                if (scheduleFn != null) {
                    val appliedRollbacks = ArrayList<Pair<ScheduledWindowTrim, ScheduledWindowTrim?>>(trims.size)
                    if (trimFn != null && trims.isNotEmpty()) {
                        try {
                            for (trim in trims) {
                                val prev = currentWindowByRecId[trim.recordingId]
                                val rollback = prev?.let {
                                    ScheduledWindowTrim(
                                        recordingId = trim.recordingId,
                                        startMs = it.startMs,
                                        endMs = it.endMs,
                                        prePaddingMinutes = it.prePaddingMinutes,
                                        postPaddingMinutes = it.postPaddingMinutes,
                                        trimStart = trim.trimStart,
                                        trimEnd = trim.trimEnd,
                                    )
                                }
                                trimFn(trim)
                                appliedRollbacks.add(trim to rollback)
                                currentWindowByRecId[trim.recordingId] = trim
                            }
                        } catch (trimErr: Throwable) {
                            for ((applied, rb) in appliedRollbacks.asReversed()) {
                                if (rb != null) {
                                    runSuspendCatching { trimFn(rb) }
                                    currentWindowByRecId[applied.recordingId] = rb
                                }
                            }
                            throw trimErr
                        }
                    }
                    try {
                        scheduleFn(item, pre, post)
                    } catch (schedErr: Throwable) {
                        if (trimFn != null && appliedRollbacks.isNotEmpty()) {
                            for ((applied, rb) in appliedRollbacks.asReversed()) {
                                if (rb != null) {
                                    runSuspendCatching { trimFn(rb) }
                                    currentWindowByRecId[applied.recordingId] = rb
                                }
                            }
                        }
                        throw schedErr
                    }
                }
            }

        // The planner only reads a bounded set of title hits. Look up the actual
        // booked interval, including sports and later occurrences of repeating rules.
        val programsByTvg = if (guideDb == null) upcomingPrograms.groupBy { it.tvgIdLower.trim().lowercase() } else emptyMap()
        val allSourcesById = guideDb?.playlistSourceDao()?.getAll().orEmpty().associateBy { it.id }
        val sources = allSourcesById.filterValues { it.enabled }
        val margin = sources.values.maxOfOrNull { kotlin.math.abs(it.epgOffsetMinutes.toLong()) * 60L } ?: 0L
        suspend fun windowRating(channel: ChannelEntity, start: Long, end: Long): String {
            val pref = channelPrefs[channel.channelId]
            val tvg = pref?.customEpgTvgId?.trim()?.lowercase().orEmpty()
                .ifEmpty { effectiveGuideIds[channel.channelId]?.trim()?.lowercase().orEmpty() }
                .ifEmpty { channel.tvgIdLower.trim().lowercase() }
            if (tvg.isEmpty() || start >= end) return ""
            val offset = ((pref?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes) * 60L
            val rows = guideDb?.epgProgramDao()?.getProgramsForTvgsInWindow(
                listOf(tvg), start - offset - margin, end - offset + margin,
            ) ?: programsByTvg[tvg].orEmpty()
            val overlapping = rows.filter {
                val shift = offset + (sources[it.sourceId]?.epgOffsetMinutes ?: 0) * 60L
                it.startEpochSec + shift < end && it.endEpochSec + shift > start
            }
            val winner = winningSourceByChannelId[channel.channelId] ?: channel.sourceId
            val selected = overlapping.filter { it.sourceId == winner }.ifEmpty { overlapping }
            return ParentalGate.strictestRating(selected.map { it.contentRating })
        }
        if (guideDb != null) {
            backfillScheduledRatingsInDb(
                db = guideDb,
                channels = channels,
                nowSec = nowSec,
                channelPrefs = channelPrefs,
                sourcesById = allSourcesById,
                effectiveGuideIds = effectiveGuideIds,
                winningSourceByChannel = winningSourceByChannelId,
                existingRecordings = existingRecordings,
            )
        }

        var retimed = 0
        var scheduled = 0
        var skipped = 0
        var failed = 0

        if (retimeFn != null && plan.retimeDecisions.isNotEmpty()) {
            val persistedById = persistedRules.associateBy { it.id }
            for (retime in plan.retimeDecisions) {
                try {
                    val persistedRule = persistedById[retime.ruleId]
                    if (persistedRule != null && guideDb != null) {
                        kotlinx.coroutines.withContext(EvaluatedRule(persistedRule)) {
                            requireCurrentAutoDvrRule(guideDb)
                            retimeFn(retime)
                        }
                    } else {
                        retimeFn(retime)
                    }
                    currentWindowByRecId[retime.recordingId] = ScheduledWindowTrim(
                        recordingId = retime.recordingId,
                        startMs = retime.newStartMs,
                        endMs = retime.newEndMs,
                        prePaddingMinutes = retime.prePaddingMinutes,
                        postPaddingMinutes = retime.postPaddingMinutes,
                        trimStart = false,
                        trimEnd = false,
                    )
                    retimed++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (error: Exception) {
                    skipped++
                    if (error !is ChangedAutoDvrRule && error !is IllegalArgumentException) failed++
                }
            }
        }

        for (cand in candidates) {
            val resolvedRating = windowRating(cand.channel, cand.startEpochSec, cand.endEpochSec)
            if (!parentAllowsRating(resolvedRating)) {
                skipped++
                continue
            }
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
                contentRating = resolvedRating,
                autoRuleId = cand.rule.id.takeIf { it.isNotBlank() },
                programUid = cand.programUid,
            )
            val effectiveTrims = revalidateTrims(cand.requiredTrims)
            try {
                if (cand.rule in persistedRules) {
                    kotlinx.coroutines.withContext(EvaluatedRule(cand.rule)) {
                        requireCurrentAutoDvrRule(requireNotNull(guideDb))
                        executor(recording, cand.prePaddingMinutes, cand.postPaddingMinutes, effectiveTrims)
                    }
                } else {
                    executor(recording, cand.prePaddingMinutes, cand.postPaddingMinutes, effectiveTrims)
                }
                if (scheduleWithTrimsFn != null) {
                    for (t in effectiveTrims) {
                        currentWindowByRecId[t.recordingId] = t
                    }
                }
                scheduled++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: Exception) {
                skipped++
                // Keep evaluating other candidates while allowing a worker to retry
                // unavailable storage. Duplicate windows and quota checks use require().
                if (error !is ChangedAutoDvrRule && error !is IllegalArgumentException) failed++
            }
        }
        return AutoDvrEvaluationResult(
            candidatesMatched = candidates.size,
            scheduledCount = scheduled,
            skippedCount = skipped,
            failedCount = failed,
            retimedCount = retimed,
        )
    }

    /**
     * Expands a recurring wall-clock rule (`DAILY`, `WEEKDAYS`, `WEEKLY:<1..7>`, `MONTHLY:<1..31>`)
     * into upcoming `[startEpochSec, endEpochSec)` pairs in [timeZone] without cutting off active captures.
     */
    fun expandRecurringOccurrencesUtc(
        rule: AutoDvrRuleEntity,
        nowSec: Long,
        horizonDays: Int = 7,
        maxOccurrences: Int = 5,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
    ): List<Pair<Long, Long>> {
        val raw = rule.recurrenceRule.trim().uppercase()
        val startMin = rule.recurrenceStartMinutes
        val durMin = rule.recurrenceDurationMinutes
        if (raw.isEmpty() || startMin !in 0..1439 || durMin !in 1..480) return emptyList()
        val hour = startMin / 60
        val minute = startMin % 60
        val today = Instant.fromEpochSeconds(nowSec).toLocalDateTime(timeZone).date
        val out = ArrayList<Pair<Long, Long>>(maxOccurrences)
        // An occurrence that began yesterday can still be on air after local midnight.
        for (offset in -1..horizonDays.coerceIn(0, 31)) {
            if (out.size >= maxOccurrences) break
            val day = today.plus(offset, DateTimeUnit.DAY)
            val matches = when {
                raw == "DAILY" -> true
                raw == "WEEKDAYS" -> day.dayOfWeek.isoDayNumber in 1..5
                raw.startsWith("WEEKLY:") -> {
                    val targetIso = raw.removePrefix("WEEKLY:").toIntOrNull()
                    targetIso != null && day.dayOfWeek.isoDayNumber == targetIso
                }
                raw.startsWith("MONTHLY:") -> {
                    val targetDom = raw.removePrefix("MONTHLY:").toIntOrNull()
                    targetDom != null && day.day == targetDom
                }
                else -> false
            }
            if (!matches) continue
            val startInstant = LocalDateTime(day.year, day.month, day.day, hour, minute)
                .toInstant(timeZone)
            val startSec = startInstant.epochSeconds
            val endSec = startSec + durMin * 60L
            if (endSec > nowSec + MIN_FUTURE_END_LEAD_SEC) {
                out.add(startSec to endSec)
            }
        }
        return out
    }
}
