package com.dialbird.app.vm.dvr

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.recording.AutoDvrReconcileDecision
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.AutoDvrSchedulePlan
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.math.abs

/**
 * Immutable explanation entry surfaced for Auto-DVR rule preview/diagnostics (`D02` / `D07`) showing
 * why candidates were skipped (`DISMISSED_BY_USER`, `CAPACITY_CONFLICT`, `PARENTAL_BLOCKED`,
 * `T01_GUIDE_HELD`, etc.), retimed after a guide shift, or flagged as a conflict.
 */
data class AutoDvrRuleExplanation(
    val ruleId: String,
    val channelId: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val kind: String,
    val reason: String,
    val detail: String = "",
)

/** Auto-DVR rule management and EPG rule evaluation. */
internal class AutoDvrDelegate(
    private val ctx: DvrSharedContext,
    private val rescheduleRetimedRecording: (suspend (Recording) -> Unit)? = null,
) {
    private sealed interface SaveRecurringOutcome {
        data object Saved : SaveRecurringOutcome
        data object Missing : SaveRecurringOutcome
        data object LimitReached : SaveRecurringOutcome
        data class Overlap(val conflictingLabel: String) : SaveRecurringOutcome
    }

    @Volatile
    private var autoDvrEvalJob: Job? = null
    private val evalMutex = Mutex()
    private val _ruleExplanations = MutableStateFlow<List<AutoDvrRuleExplanation>>(emptyList())
    /** D02 / D07: Latest structured Auto-DVR skip, retime, and conflict explanations. */
    val ruleExplanations: StateFlow<List<AutoDvrRuleExplanation>> = _ruleExplanations.asStateFlow()
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun cancelEvaluation() {
        autoDvrEvalJob?.cancel()
        autoDvrEvalJob = null
    }

    /** Says so and returns true when a rule for [channelId] could never record. */
    private suspend fun refusesChannel(channelId: String?): Boolean {
        val channel = channelId?.let { ctx.db.channelDao().getById(it) } ?: return false
        return SourceType.playsOnlyInApp(channel.sourceId).also { refused ->
            if (refused) ctx.showToast(ctx.str(VmStringKey.ERR_RECORDING_JELLYFIN_LIVE))
        }
    }

    fun addAutoDvrRule(
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String?,
        prePad: Int,
        postPad: Int,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        val cleanQuery = matchQuery.trim().take(120)
        if (cleanQuery.isEmpty()) return
        val normalizedType = AutoDvrRuleTypes.normalize(ruleType)
        // A repeating rule needs a schedule, see [saveRecurringRule].
        if (normalizedType == AutoDvrRuleTypes.RECURRING) return
        val cleanChannelId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType == AutoDvrRuleTypes.CHANNEL_SHOW && cleanChannelId == null) return
        if (ctx.ui.value.autoDvrRules.size >= ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
            ctx.showToast(ctx.str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
            return
        }
        val cleanLabel = label.trim().take(80).ifBlank { cleanQuery.take(80) }
        val rule = AutoDvrRuleEntity(
            id = "autodvr_${PlatformCrypto.generateUuid().take(8)}",
            label = cleanLabel,
            ruleType = normalizedType,
            matchQuery = cleanQuery,
            channelId = cleanChannelId,
            prePaddingMinutes = DvrPaddingPolicy.clampPre(prePad),
            postPaddingMinutes = DvrPaddingPolicy.clampPost(postPad),
            enabled = true,
            createdAtEpochMs = ctx.nowMs(),
        )
        ctx.launchDvr(ctx.ioDispatcher) {
            if (refusesChannel(cleanChannelId)) return@launchDvr
            val inserted = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                ctx.db.runInWriteTransaction {
                    val existing = ctx.db.autoDvrRuleDao().getAll()
                    if (existing.none { it.id == rule.id } && existing.size >= ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
                        false
                    } else {
                        ctx.db.autoDvrRuleDao().upsert(rule)
                        true
                    }
                }
            }
            if (!inserted) {
                ctx.showToast(ctx.str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                return@launchDvr
            }
            evaluateAutoDvrRules()
        }
    }

    fun updateAutoDvrRule(
        id: String,
        label: String,
        ruleType: String,
        matchQuery: String,
        channelId: String?,
        prePad: Int,
        postPad: Int,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        val cleanId = id.trim()
        val cleanQuery = matchQuery.trim().take(120)
        if (cleanId.isEmpty() || cleanQuery.isEmpty()) return
        val normalizedType = AutoDvrRuleTypes.normalize(ruleType)
        // A repeating rule needs a schedule, see [saveRecurringRule].
        if (normalizedType == AutoDvrRuleTypes.RECURRING) return
        val cleanChannelId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType == AutoDvrRuleTypes.CHANNEL_SHOW && cleanChannelId == null) return
        val cleanLabel = label.trim().take(80).ifBlank { cleanQuery.take(80) }
        val clampedPre = DvrPaddingPolicy.clampPre(prePad)
        val clampedPost = DvrPaddingPolicy.clampPost(postPad)
        ctx.launchDvr(ctx.ioDispatcher) {
            if (refusesChannel(cleanChannelId)) return@launchDvr
            var previous: AutoDvrRuleEntity? = null
            val updated = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                previous = ctx.db.autoDvrRuleDao().getAll().firstOrNull { it.id == cleanId }
                ctx.db.autoDvrRuleDao().updateRule(
                    id = cleanId,
                    label = cleanLabel,
                    ruleType = normalizedType,
                    matchQuery = cleanQuery,
                    channelId = cleanChannelId,
                    prePaddingMinutes = clampedPre,
                    postPaddingMinutes = clampedPost,
                )
            }
            if (updated > 0) {
                previous?.let { old ->
                    val edited = ctx.db.autoDvrRuleDao().getAll().firstOrNull { it.id == cleanId }
                    if (edited != old) releaseBookingsOf(old, edited)
                }
                evaluateAutoDvrRules()
            }
        }
    }

    /**
     * Creates or edits a repeating rule. [recurrenceRules] comes from [RecurringSchedule.rulesForDays]; the
     * first entry goes to the rule [id] when editing and every other entry becomes a rule of its own.
     */
    fun saveRecurringRule(
        id: String?,
        label: String,
        channelId: String,
        recurrenceRules: List<String>,
        startMinutes: Int,
        durationMinutes: Int,
        prePad: Int,
        postPad: Int,
    ) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        val cleanChannelId = channelId.trim()
        val recurrences = recurrenceRules.map { it.trim().uppercase() }.distinct()
        if (cleanChannelId.isEmpty() || recurrences.isEmpty() || !recurrences.all(RecurringSchedule::isValidRecurrence)) return
        if (startMinutes !in 0..1439 || !RecurringSchedule.isValidDuration(durationMinutes)) return
        val editedId = id?.trim()?.takeIf { it.isNotEmpty() }
        ctx.launchDvr(ctx.ioDispatcher) {
            if (refusesChannel(cleanChannelId)) return@launchDvr
            var previous: AutoDvrRuleEntity? = null
            var current: AutoDvrRuleEntity? = null
            val saved = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                ctx.db.runInWriteTransaction<SaveRecurringOutcome> {
                    val dao = ctx.db.autoDvrRuleDao()
                    val existing = dao.getAll()
                    val edited = editedId?.let { target -> existing.firstOrNull { it.id == target } }
                    // Deleted while the editor was open.
                    if (editedId != null && edited == null) return@runInWriteTransaction SaveRecurringOutcome.Missing
                    val added = recurrences.size - if (edited != null) 1 else 0
                    if (added > 0 && existing.size + added > ConfigBackupCodec.MAX_AUTO_DVR_RULES) {
                        return@runInWriteTransaction SaveRecurringOutcome.LimitReached
                    }
                    val name = label.trim().take(80).ifBlank {
                        ctx.db.channelDao().getById(cleanChannelId)?.title?.trim()?.take(80).orEmpty()
                    }.ifBlank { cleanChannelId.take(80) }
                    val base = AutoDvrRuleEntity(
                        id = "",
                        label = name,
                        ruleType = AutoDvrRuleTypes.RECURRING,
                        // Older versions refuse a backup that has a rule without search text.
                        matchQuery = name,
                        channelId = cleanChannelId,
                        prePaddingMinutes = DvrPaddingPolicy.clampPre(prePad),
                        postPaddingMinutes = DvrPaddingPolicy.clampPost(postPad),
                        enabled = edited?.enabled ?: true,
                        createdAtEpochMs = ctx.nowMs(),
                        recurrenceStartMinutes = startMinutes,
                        recurrenceDurationMinutes = durationMinutes,
                    )
                    val rows = recurrences.mapIndexed { index, recurrence ->
                        if (index == 0 && edited != null) {
                            base.copy(
                                id = edited.id,
                                createdAtEpochMs = edited.createdAtEpochMs,
                                newOnly = edited.newOnly,
                                recurrenceRule = recurrence,
                            )
                        } else {
                            base.copy(
                                id = "autodvr_${PlatformCrypto.generateUuid().take(8)}",
                                recurrenceRule = recurrence,
                            )
                        }
                    }
                    if (base.enabled) {
                        val checked = if (edited != null) {
                            existing.filterNot { it.id == edited.id }.toMutableList()
                        } else {
                            existing.toMutableList()
                        }
                        for (row in rows) {
                            val conflict = RecurringSchedule.overlapWhenEnabled(checked, row)
                            if (conflict != null) {
                                return@runInWriteTransaction SaveRecurringOutcome.Overlap(conflict.label)
                            }
                            checked.add(row)
                        }
                    }
                    if (edited != null && rows.first() != edited) {
                        previous = edited
                        current = rows.first()
                    }
                    dao.upsertAll(rows)
                    SaveRecurringOutcome.Saved
                }
            }
            when (saved) {
                SaveRecurringOutcome.Missing -> return@launchDvr
                SaveRecurringOutcome.LimitReached ->
                    ctx.showToast(ctx.str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                is SaveRecurringOutcome.Overlap ->
                    ctx.showToast(ctx.str(VmStringKey.RECURRING_ERR_OVERLAP, saved.conflictingLabel))
                SaveRecurringOutcome.Saved -> {
                    previous?.let { releaseBookingsOf(it, current) }
                    evaluateAutoDvrRules()
                }
            }
        }
    }

    /**
     * Removes the upcoming recordings that repeating rule [old] booked, so that the [edited] rule can book its
     * own: a booking left at the old time would count as a duplicate wherever the two times overlap.
     *
     * Disabling a rule keeps its bookings, and a disabled rule books nothing again. So while it is disabled,
     * only a new time or channel removes them; a rename only changes the displayed title.
     */
    private suspend fun releaseBookingsOf(old: AutoDvrRuleEntity, edited: AutoDvrRuleEntity?) {
        if (AutoDvrRuleTypes.normalize(old.ruleType) != AutoDvrRuleTypes.RECURRING) return
        // An evaluation that already read the old rule would book it again.
        autoDvrEvalJob?.cancelAndJoin()
        evalMutex.withLock {
            val keep = edited != null && !edited.enabled && edited.ruleType == old.ruleType &&
                edited.channelId == old.channelId && edited.recurrenceRule == old.recurrenceRule &&
                edited.recurrenceStartMinutes == old.recurrenceStartMinutes &&
                edited.recurrenceDurationMinutes == old.recurrenceDurationMinutes
            for (booking in ctx.db.recordingDao().getAll()) {
                if (booking.status != Recording.SCHEDULED || booking.channelId != old.channelId) continue
                if (old.id.isBlank() || booking.autoRuleId != old.id) continue
                if (keep) {
                    val title = edited.label.ifBlank { edited.matchQuery }.ifBlank { booking.channelTitle }
                    if (title != booking.title) ctx.db.recordingDao().updateScheduledTitle(booking.id, title)
                    continue
                }
                val result = ctx.platform.removeRecording(booking, forceRemoveRowOnly = false)
                if (result is com.dialbird.app.recording.RecordingRemoveResult.Removed) {
                    ctx.db.recordingDao().deleteRuleDismissal(booking.id, old.id)
                }
            }
        }
    }

    fun addMyTeamsAutoDvrRules() {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        ctx.launchDvr(ctx.ioDispatcher) {
            if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
            val enabledTeams = ctx.db.myTeamDao().getEnabled()
            if (enabledTeams.isEmpty()) {
                ctx.showToast(ctx.str(VmStringKey.DVR_MY_TEAMS_NONE_ENABLED))
                return@launchDvr
            }
            val reachedCap = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                ctx.db.runInWriteTransaction {
                    val existingRules = ctx.db.autoDvrRuleDao().getAll()
                    val remainingCapacity = (ConfigBackupCodec.MAX_AUTO_DVR_RULES - existingRules.size).coerceAtLeast(0)
                    if (remainingCapacity == 0) return@runInWriteTransaction true
                    val existingRuleIds = existingRules.mapTo(HashSet()) { it.id }
                    val existingTeamQueries = existingRules
                        .filter { AutoDvrRuleTypes.normalize(it.ruleType) == AutoDvrRuleTypes.TEAM }
                        .map { it.matchQuery.trim().lowercase() }
                        .toHashSet()
                    val nowMs = ctx.nowMs()
                    val toInsert = enabledTeams.mapNotNull { team ->
                        val display = team.displayName.trim()
                        val short = team.shortName.trim()
                        val keyLow = team.teamKey.trim().lowercase()
                        if (display.isEmpty()) return@mapNotNull null
                        val alreadyExists = display.lowercase() in existingTeamQueries ||
                            (short.isNotEmpty() && short.lowercase() in existingTeamQueries) ||
                            keyLow in existingTeamQueries
                        if (alreadyExists || !existingRuleIds.add("autodvr_team_${team.teamKey}")) return@mapNotNull null
                        existingTeamQueries.add(display.lowercase())
                        AutoDvrRuleEntity(
                            id = "autodvr_team_${team.teamKey}",
                            label = display.take(80),
                            ruleType = AutoDvrRuleTypes.TEAM,
                            matchQuery = display,
                            channelId = null,
                            prePaddingMinutes = 2,
                            postPaddingMinutes = 30,
                            enabled = true,
                            createdAtEpochMs = nowMs,
                        )
                    }
                    if (toInsert.size > remainingCapacity) return@runInWriteTransaction true
                    if (toInsert.isNotEmpty()) {
                        ctx.db.autoDvrRuleDao().upsertAll(toInsert)
                    }
                    false
                }
            }
            if (reachedCap) {
                ctx.showToast(ctx.str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                return@launchDvr
            }
            evaluateAutoDvrRules()
        }
    }

    fun toggleAutoDvrRule(id: String, enabled: Boolean) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        if (id.isBlank()) return
        ctx.launchDvr(ctx.ioDispatcher) {
            if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
            if (enabled && refusesChannel(ctx.db.autoDvrRuleDao().getAll().firstOrNull { it.id == id }?.channelId)) return@launchDvr
            val overlapping = ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                ctx.db.runInWriteTransaction {
                    val dao = ctx.db.autoDvrRuleDao()
                    val rules = if (enabled) dao.getAll() else emptyList()
                    val conflict = rules.firstOrNull { it.id == id && !it.enabled }
                        ?.let { RecurringSchedule.overlapWhenEnabled(rules, it) }
                    if (conflict == null) dao.setEnabled(id, enabled)
                    conflict
                }
            }
            if (overlapping != null) {
                ctx.showToast(ctx.str(VmStringKey.RECURRING_ERR_OVERLAP, overlapping.label))
                return@launchDvr
            }
            // Invalidate the snapshot on disable too. Continue evaluating other enabled rules.
            evaluateAutoDvrRules()
        }
    }

    fun deleteAutoDvrRule(id: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.host.openSettings()
            return
        }
        if (id.isBlank()) return
        ctx.launchDvr(ctx.ioDispatcher) {
            if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
            ctx.configMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return@launchDvr
                ctx.db.autoDvrRuleDao().deleteById(id)
            }
            evaluateAutoDvrRules()
        }
    }

    fun evaluateAutoDvrRules() {
        autoDvrEvalJob?.cancel()
        if (!ctx.ui.value.enabledModules.effectiveDvr) {
            autoDvrEvalJob = null
            _ruleExplanations.value = emptyList()
            return
        }
        autoDvrEvalJob = ctx.launchDvr(ctx.ioDispatcher, silent = true) {
            evalMutex.withLock {
                if (!ctx.ui.value.enabledModules.effectiveDvr) {
                    _ruleExplanations.value = emptyList()
                    return@withLock
                }
                val state = ctx.ui.value
                val nowSec = ctx.nowMs() / 1000L
                val unratedScheduled = ctx.db.recordingDao().pending().filter {
                    it.status == Recording.SCHEDULED && it.contentRating.isBlank() && it.endMs > nowSec * 1000L
                }
                val canMutate = ControllerAccessPolicy.allowsDvrMutation(ctx.ui.value)
                val rules = if (canMutate) ctx.db.autoDvrRuleDao().getEnabled() else emptyList()
                if (unratedScheduled.isEmpty() && rules.isEmpty()) {
                    if (canMutate && rules.isEmpty()) _ruleExplanations.value = emptyList()
                    return@withLock
                }
                val channels = state.allEnabledChannels.ifEmpty { ctx.db.channelDao().getAllEnabledChannels() }
                if (channels.isEmpty()) return@withLock

                val allSourcesById = state.sources.associateBy { it.id }
                val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
                val chPrefs = state.channelPrefs
                val effectiveGuideIds = ctx.host.ensureEffectiveGuideIds(
                    if (state.allEnabledChannels.isEmpty()) state.copy(allEnabledChannels = channels) else state,
                )

                // D07: Backfill scheduled recording ratings UNCONDITIONALLY on EPG refresh
                // (even when rules.isEmpty() or parental controls are locked).
                if (unratedScheduled.isNotEmpty()) {
                    AutoDvrRuleEvaluator.backfillScheduledRatingsInDb(
                        db = ctx.db,
                        channels = channels,
                        nowSec = nowSec,
                        channelPrefs = chPrefs,
                        sourcesById = allSourcesById,
                        effectiveGuideIds = effectiveGuideIds,
                        existingRecordings = unratedScheduled,
                    )
                }

                if (!ControllerAccessPolicy.allowsDvrMutation(ctx.ui.value) || rules.isEmpty()) {
                    if (rules.isEmpty() && ControllerAccessPolicy.allowsDvrMutation(ctx.ui.value)) {
                        _ruleExplanations.value = emptyList()
                    }
                    return@withLock
                }

                val maxSrcOff = sourcesById.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
                val maxChOff = (chPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0) +
                    (channels.maxOfOrNull { abs(it.tvgShiftMinutes) } ?: 0)
                val padSec = ((maxSrcOff + maxChOff).coerceAtMost(24 * 60)) * 60L
                val windowEndSec = nowSec + AutoDvrRuleEvaluator.MAX_BOOKING_LEAD_SEC

                val teamAliases = HashMap<String, List<String>>()
                for (team in ctx.db.myTeamDao().getAll()) {
                    val aliases = runCatching { prefJson.decodeFromString<List<String>>(team.aliasesJson) }
                        .getOrDefault(emptyList())
                    val allNames = (listOf(team.displayName, team.shortName) + aliases)
                        .map { it.trim() }
                        .filter { it.length >= 2 }
                        .distinct()
                    if (allNames.isNotEmpty()) {
                        teamAliases[team.displayName.trim().lowercase()] = allNames
                        if (team.shortName.isNotBlank()) {
                            teamAliases[team.shortName.trim().lowercase()] = allNames
                        }
                        teamAliases[team.teamKey.trim().lowercase()] = allNames
                    }
                }
                val (shiftedPrograms, winningSourceByChannelId) = AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
                    db = ctx.db,
                    rules = rules,
                    channels = channels,
                    channelPrefs = chPrefs,
                    allSourcesById = allSourcesById,
                    enabledSourcesById = sourcesById,
                    teamAliasesByQuery = teamAliases,
                    windowStartSec = nowSec - padSec,
                    windowEndSec = windowEndSec + padSec,
                    effectiveGuideIds = effectiveGuideIds,
                )

                try {
                    ctx.db.recordingDao().pruneExpiredDismissed(nowSec * 1000L - 86_400_000L)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {
                }
                val existingRecordings = ctx.db.recordingDao().getAllIncludingDismissed()
                val matchedGames = buildList {
                    addAll(state.games)
                    addAll(state.providerEvents)
                    for (team in state.myTeams) {
                        team.liveGame?.let(::add)
                        team.nextGame?.let(::add)
                        addAll(team.upcoming14d)
                    }
                }.distinctBy { it.gameId }

                val heldSourceIds = ctx.ui.value.guideHealthBySource.entries
                    .filter { it.value.hasHeldGuideFeed }
                    .mapTo(HashSet()) { it.key }
                val parentAllowsFn: (com.dialbird.app.data.db.ChannelEntity) -> Boolean = { ch ->
                    val latest = ctx.ui.value
                    ControllerAccessPolicy.allowsDvrMutation(latest) && ctx.channelAllowedForState(ch, latest)
                }
                val parentAllowsProgramFn: (com.dialbird.app.data.db.ChannelEntity, com.dialbird.app.data.db.EpgProgramEntity) -> Boolean = { _, prog ->
                    ParentalGate.allowsEpgProgramRating(
                        prog.contentRating,
                        ctx.ui.value.effectiveParentRules,
                    )
                }
                val parentAllowsRatingFn: (String?) -> Boolean = { rating ->
                    ParentalGate.allowsEpgProgramRating(rating, ctx.ui.value.effectiveParentRules)
                }

                // D02 / D07: Compute rule preview explanations (skipped, retimed, conflict) before execution.
                val plan = AutoDvrRuleEvaluator.planNewProgramsToSchedule(
                    rules = rules,
                    upcomingPrograms = shiftedPrograms,
                    channels = channels,
                    existingRecordings = existingRecordings,
                    nowSec = nowSec,
                    maxPerRule = 5,
                    matchedGames = matchedGames,
                    channelPrefs = chPrefs,
                    parentAllows = parentAllowsFn,
                    teamAliasesByQuery = teamAliases,
                    winningSourceByChannelId = winningSourceByChannelId,
                    parentAllowsProgram = parentAllowsProgramFn,
                    effectiveGuideIds = effectiveGuideIds,
                    heldSourceIds = heldSourceIds,
                    parentAllowsRating = parentAllowsRatingFn,
                )
                _ruleExplanations.value = buildRuleExplanations(plan, existingRecordings.associateBy { it.id })

                AutoDvrRuleEvaluator.evaluateAndSchedule(
                    guideDb = ctx.db,
                    rules = rules,
                    upcomingPrograms = shiftedPrograms,
                    channels = channels,
                    existingRecordings = existingRecordings,
                    nowSec = nowSec,
                    maxPerRule = 5,
                    matchedGames = matchedGames,
                    channelPrefs = chPrefs,
                    parentAllows = parentAllowsFn,
                    parentAllowsProgram = parentAllowsProgramFn,
                    teamAliasesByQuery = teamAliases,
                    winningSourceByChannelId = winningSourceByChannelId,
                    persistedRules = rules.toSet(),
                    scheduleWithTrimsFn = ctx.platform::scheduleAutoDvrRecording,
                    effectiveGuideIds = effectiveGuideIds,
                    heldSourceIds = heldSourceIds,
                    parentAllowsRating = parentAllowsRatingFn,
                    retimeFn = ::applyRetimeDecision,
                )
            }
        }
    }

    /**
     * D07: Applies a guide-shift retime decision to a rule-owned scheduled recording (guarded by
     * `status='Scheduled' AND userOverridden=0`) through ID-based [com.dialbird.app.vm.core.DvrPlatform.retimeAutoDvrRecording]
     * without re-entering [com.dialbird.app.vm.core.DvrPlatform.scheduleAutoDvrRecording] (which would
     * conflict with the recording's own existing channel slot).
     */
    private suspend fun applyRetimeDecision(decision: AutoDvrReconcileDecision.Retime) {
        if (decision.newEndMs <= decision.newStartMs || decision.newEndMs <= ctx.nowMs()) return
        val preCheck = ctx.db.recordingDao().find(decision.recordingId) ?: return
        if (preCheck.status != Recording.SCHEDULED || preCheck.userOverridden) return

        val handledByPlatform = runSuspendCatching {
            ctx.platform.retimeAutoDvrRecording(
                recordingId = decision.recordingId,
                newStartMs = decision.newStartMs,
                newEndMs = decision.newEndMs,
                newTitle = decision.newTitle,
                programUid = decision.programUid,
            )
        }.getOrDefault(false)

        var needsFallbackPersist = !handledByPlatform
        val updatedRecording = if (handledByPlatform) {
            val afterPlatform = ctx.db.recordingDao().find(decision.recordingId)
            if (afterPlatform != null &&
                afterPlatform.startMs == decision.newStartMs &&
                afterPlatform.endMs == decision.newEndMs &&
                afterPlatform.title == decision.newTitle &&
                afterPlatform.programUid == decision.programUid
            ) {
                afterPlatform
            } else {
                needsFallbackPersist = true
                persistRetimedWindowInDb(decision)
            }
        } else {
            // Headless stub / default DvrPlatform returning false: update Room cleanly without
            // calling scheduleAutoDvrRecording (which would reject the row as a duplicate/overlap).
            persistRetimedWindowInDb(decision)
        } ?: return

        val windowChanged = decision.newStartMs != decision.oldStartMs || decision.newEndMs != decision.oldEndMs
        if (!windowChanged) return
        if (needsFallbackPersist) {
            rescheduleRetimedRecording?.invoke(updatedRecording)
        }
    }

    private suspend fun persistRetimedWindowInDb(
        decision: AutoDvrReconcileDecision.Retime,
    ): Recording? = ctx.db.runInWriteTransaction {
        val existing = ctx.db.recordingDao().find(decision.recordingId) ?: return@runInWriteTransaction null
        if (existing.status != Recording.SCHEDULED || existing.userOverridden) {
            return@runInWriteTransaction null
        }
        if (existing.startMs == decision.newStartMs &&
            existing.endMs == decision.newEndMs &&
            existing.title == decision.newTitle &&
            existing.programUid == decision.programUid
        ) {
            return@runInWriteTransaction existing
        }
        val otherPending = ctx.db.recordingDao().pending().filter { it.id != existing.id }
        if (otherPending.any {
                it.channelId == existing.channelId &&
                    it.startMs < decision.newEndMs &&
                    decision.newStartMs < it.endMs
            }
        ) {
            return@runInWriteTransaction null
        }
        if (decision.newStartMs != existing.startMs) {
            val slotOccupant = ctx.db.recordingDao().findBySlot(existing.channelId, decision.newStartMs)
            if (slotOccupant != null && slotOccupant.id != existing.id && slotOccupant.status != Recording.DISMISSED) {
                return@runInWriteTransaction null
            }
            ctx.db.recordingDao().deleteDismissedAtSlot(existing.channelId, decision.newStartMs)
        }
        val updatedRows = ctx.db.recordingDao().updateScheduledWindow(
            id = decision.recordingId,
            startTimeMs = decision.newStartMs,
            endTimeMs = decision.newEndMs,
            title = decision.newTitle,
            programUid = decision.programUid,
        )
        if (updatedRows > 0) ctx.db.recordingDao().find(decision.recordingId) else null
    }

    private fun buildRuleExplanations(
        plan: AutoDvrSchedulePlan,
        existingById: Map<String, Recording>,
    ): List<AutoDvrRuleExplanation> {
        val out = ArrayList<AutoDvrRuleExplanation>(
            plan.skippedCandidates.size + plan.retimeDecisions.size + plan.decisions.size,
        )
        for (skip in plan.skippedCandidates) {
            out.add(
                AutoDvrRuleExplanation(
                    ruleId = skip.ruleId,
                    channelId = skip.channelId,
                    title = skip.title,
                    startMs = skip.startMs,
                    endMs = skip.endMs,
                    kind = "SKIPPED",
                    reason = skip.reason.name,
                    detail = skip.detail,
                ),
            )
        }
        for (retime in plan.retimeDecisions) {
            val channelId = existingById[retime.recordingId]?.channelId.orEmpty()
            out.add(
                AutoDvrRuleExplanation(
                    ruleId = retime.ruleId,
                    channelId = channelId,
                    title = retime.newTitle,
                    startMs = retime.newStartMs,
                    endMs = retime.newEndMs,
                    kind = "RETIMED",
                    reason = "GUIDE_SHIFT_RETIMED",
                    detail = "Retimed from ${retime.oldStartMs}..${retime.oldEndMs} to ${retime.newStartMs}..${retime.newEndMs}",
                ),
            )
        }
        for (decision in plan.decisions) {
            if (decision is AutoDvrReconcileDecision.Conflict) {
                out.add(
                    AutoDvrRuleExplanation(
                        ruleId = decision.ruleId,
                        channelId = "",
                        title = decision.title,
                        startMs = 0L,
                        endMs = 0L,
                        kind = "CONFLICT",
                        reason = "CONFLICT",
                        detail = decision.reason,
                    ),
                )
            }
        }
        return out
    }
}
