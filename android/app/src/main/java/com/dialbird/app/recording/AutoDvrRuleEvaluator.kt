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
        val startMs: Long,
        val endMs: Long,
    )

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
                abs(slot.startMs - candStartMs) <= DEDUP_START_TOLERANCE_MS ||
                    (slot.startMs < candEndMs && candStartMs < slot.endMs)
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
    ): List<AutoDvrProgramCandidate> {
        val safeMaxPerRule = maxPerRule.coerceAtLeast(1)
        val activeRules = rules.filter { it.enabled && it.matchQuery.isNotBlank() }
        if (activeRules.isEmpty()) return emptyList()

        val allowedChannels = channels.filter(parentAllows)
        if (allowedChannels.isEmpty()) return emptyList()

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

        val validPrograms = upcomingPrograms
            .filter { it.endEpochSec > nowSec + MIN_FUTURE_END_LEAD_SEC && it.endEpochSec > it.startEpochSec }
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
            .map { OccupiedSlot(it.channelId, it.startMs, it.endMs) }
            .toMutableList()

        val selected = mutableListOf<AutoDvrProgramCandidate>()

        for (rule in activeRules) {
            val query = rule.matchQuery.trim()
            val ruleType = AutoDvrRuleTypes.normalize(rule.ruleType)
            val prePad = DvrPaddingPolicy.clampPre(rule.prePaddingMinutes)
            val postPad = DvrPaddingPolicy.clampPost(rule.postPaddingMinutes)
            val ruleCandidates = mutableListOf<AutoDvrProgramCandidate>()

            when (ruleType) {
                AutoDvrRuleTypes.TEAM -> {
                    val terms = buildList {
                        add(query)
                        teamAliasesByQuery[query.lowercase(Locale.US)].orEmpty().forEach(::add)
                    }.map { it.trim() }.filter { it.length >= 2 }.distinctBy { it.lowercase(Locale.US) }
                    val regexes = terms.mapNotNull(::buildTeamWordBoundaryRegex)
                    if (regexes.isEmpty()) continue

                    // 1. Match EPG programs
                    for (prog in validPrograms) {
                        val haystack = buildString {
                            append(prog.title)
                            if (prog.subtitle.isNotBlank()) append(' ').append(prog.subtitle)
                            if (prog.description.isNotBlank()) append(' ').append(prog.description)
                        }
                        if (regexes.none { it.containsMatchIn(haystack) }) continue
                        val ch = resolveChannelForProgram(prog, rule.channelId, channelById, channelsByTvg, effectiveTvgByChannelId)
                            ?: continue
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = ch,
                                title = prog.title.ifBlank { ch.title },
                                startEpochSec = prog.startEpochSec,
                                endEpochSec = prog.endEpochSec,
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
                        val ch = resolveChannelForProgram(prog, rule.channelId, channelById, channelsByTvg, effectiveTvgByChannelId)
                            ?: continue
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = ch,
                                title = prog.title.ifBlank { ch.title },
                                startEpochSec = prog.startEpochSec,
                                endEpochSec = prog.endEpochSec,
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

                    val matchingProgs = validPrograms.filter { prog ->
                        prog.tvgIdLower.equals(targetTvg, ignoreCase = true) &&
                            (prog.title.contains(query, ignoreCase = true) || prog.subtitle.contains(query, ignoreCase = true))
                    }
                    val sourcePreferred = matchingProgs.filter { it.sourceId == targetCh.sourceId }
                        .ifEmpty { matchingProgs }

                    for (prog in sourcePreferred) {
                        ruleCandidates.add(
                            AutoDvrProgramCandidate(
                                rule = rule,
                                channel = targetCh,
                                title = prog.title.ifBlank { targetCh.title },
                                startEpochSec = prog.startEpochSec,
                                endEpochSec = prog.endEpochSec,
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
                selected.add(cand)
                val paddedStartMs = (cand.startEpochSec * 1000L) - cand.prePaddingMinutes * 60_000L
                val paddedEndMs = (cand.endEpochSec * 1000L) + cand.postPaddingMinutes * 60_000L
                occupied.add(OccupiedSlot(cand.channel.channelId, paddedStartMs, paddedEndMs))
                addedForRule++
            }
        }

        return selected
    }

    private fun resolveChannelForProgram(
        prog: EpgProgramEntity,
        restrictedChannelId: String?,
        channelById: Map<String, ChannelEntity>,
        channelsByTvg: Map<String, List<ChannelEntity>>,
        effectiveTvgByChannelId: Map<String, String>,
    ): ChannelEntity? {
        val tvg = prog.tvgIdLower.trim().lowercase(Locale.US)
        if (tvg.isEmpty()) return null
        if (!restrictedChannelId.isNullOrBlank()) {
            val ch = channelById[restrictedChannelId] ?: return null
            val effTvg = effectiveTvgByChannelId[ch.channelId] ?: return null
            return if (effTvg == tvg) ch else null
        }
        val candidates = channelsByTvg[tvg] ?: return null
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
        scheduleFn: suspend (Recording, Int, Int) -> Unit = { item, pre, post ->
            RecordingScheduler.schedule(
                context = context,
                item = item,
                prePaddingMinutes = pre,
                postPaddingMinutes = post,
            )
        },
    ): AutoDvrEvaluationResult {
        val candidates = findNewProgramsToSchedule(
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
        )
        var scheduled = 0
        var skipped = 0
        for (cand in candidates) {
            val recording = Recording(
                channelId = cand.channel.channelId,
                sourceId = cand.channel.sourceId,
                channelTitle = cand.channel.title,
                groupKey = cand.channel.bucket,
                feedKey = cand.channel.canonicalKey,
                title = cand.title,
                startMs = cand.startEpochSec * 1000L,
                endMs = cand.endEpochSec * 1000L,
            )
            try {
                scheduleFn(recording, cand.prePaddingMinutes, cand.postPaddingMinutes)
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
