package com.dialbird.app.vm.dvr

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlin.math.abs

/** Auto-DVR rule management and EPG rule evaluation. */
internal class AutoDvrDelegate(
    private val ctx: DvrSharedContext,
) {
    private var autoDvrEvalJob: Job? = null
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
                ctx.db.runInWriteTransaction {
                    val dao = ctx.db.autoDvrRuleDao()
                    val existing = dao.getAll()
                    val edited = editedId?.let { target -> existing.firstOrNull { it.id == target } }
                    // Deleted while the editor was open.
                    if (editedId != null && edited == null) return@runInWriteTransaction null
                    val added = recurrences.size - if (edited != null) 1 else 0
                    if (added > 0 && existing.size + added > ConfigBackupCodec.MAX_AUTO_DVR_RULES) return@runInWriteTransaction false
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
                    if (edited != null && rows.first() != edited) {
                        previous = edited
                        current = rows.first()
                    }
                    dao.upsertAll(rows)
                    true
                }
            }
            when (saved) {
                null -> return@launchDvr
                false -> ctx.showToast(ctx.str(VmStringKey.ERR_LIMIT_AUTODVR_RULES, ConfigBackupCodec.MAX_AUTO_DVR_RULES))
                true -> {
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
     * only a new time or channel removes them; after a rename they take the new name, which finds them later.
     */
    private suspend fun releaseBookingsOf(old: AutoDvrRuleEntity, edited: AutoDvrRuleEntity?) {
        if (AutoDvrRuleTypes.normalize(old.ruleType) != AutoDvrRuleTypes.RECURRING) return
        // An evaluation that already read the old rule would book it again.
        autoDvrEvalJob?.cancelAndJoin()
        val starts = AutoDvrRuleEvaluator
            .expandRecurringOccurrencesUtc(old, ctx.nowMs() / 1000L, horizonDays = 8, maxOccurrences = 16)
            .mapTo(HashSet()) { it.first * 1000L }
        val oldTitle = old.label.ifBlank { old.matchQuery }
        val keep = edited != null && !edited.enabled && edited.ruleType == old.ruleType &&
            edited.channelId == old.channelId && edited.recurrenceRule == old.recurrenceRule &&
            edited.recurrenceStartMinutes == old.recurrenceStartMinutes &&
            edited.recurrenceDurationMinutes == old.recurrenceDurationMinutes
        for (booking in ctx.db.recordingDao().getAll()) {
            if (booking.status != Recording.SCHEDULED || booking.channelId != old.channelId) continue
            if (booking.title != oldTitle.ifBlank { booking.channelTitle }) continue
            if (booking.startMs + booking.prePaddingMinutes * 60_000L !in starts) continue
            if (keep) {
                val title = edited.label.ifBlank { edited.matchQuery }.ifBlank { booking.channelTitle }
                if (title != booking.title) ctx.db.recordingDao().updateScheduledTitle(booking.id, title)
                continue
            }
            ctx.platform.removeRecording(booking, forceRemoveRowOnly = false)
            // The dismissed marker is for recordings the user removes; here it would block the new booking.
            ctx.db.recordingDao().deleteDismissedAtSlot(booking.channelId, booking.startMs)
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
                    }.take(remainingCapacity)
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
            if (enabled) {
                evaluateAutoDvrRules()
            }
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
            ctx.db.autoDvrRuleDao().deleteById(id)
        }
    }

    fun evaluateAutoDvrRules() {
        autoDvrEvalJob?.cancel()
        if (!ControllerAccessPolicy.allowsDvrMutation(ctx.ui.value)) {
            autoDvrEvalJob = null
            return
        }
        autoDvrEvalJob = ctx.launchDvr(ctx.ioDispatcher, silent = true) {
            if (!ControllerAccessPolicy.allowsDvrMutation(ctx.ui.value)) return@launchDvr
            val rules = ctx.db.autoDvrRuleDao().getEnabled()
            if (rules.isEmpty()) return@launchDvr
            val state = ctx.ui.value
            if (!ControllerAccessPolicy.allowsDvrMutation(state)) return@launchDvr
            val nowSec = ctx.nowMs() / 1000L
            val channels = state.allEnabledChannels.ifEmpty { ctx.db.channelDao().getAllEnabledChannels() }
            if (channels.isEmpty()) return@launchDvr

            val allSourcesById = state.sources.associateBy { it.id }
            val sourcesById = state.sources.filter { it.enabled }.associateBy { it.id }
            val chPrefs = state.channelPrefs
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
            val effectiveGuideIds = state.effectiveGuideIds.ifEmpty {
                val availableIds = runSuspendCatching {
                    ctx.db.epgProgramDao().getActiveDistinctTvgIds(nowSec - 24L * 3600L).toHashSet()
                }.getOrDefault(emptySet())
                if (availableIds.isEmpty()) {
                    emptyMap()
                } else {
                    val effRules = state.effectiveParentRules
                    val blockedGuideIds = if (!effRules.restricted) {
                        emptySet()
                    } else {
                        val unfiltered = runSuspendCatching { ctx.db.channelDao().getAllEnabledChannels() }
                            .getOrDefault(channels)
                        val allowedIds = HashSet<String>()
                        val blockedIds = HashSet<String>()
                        for (ch in unfiltered) {
                            val own = ch.tvgIdLower
                            if (own.isBlank() || own.startsWith("dialbird-name:")) continue
                            if (ParentalGate.allowsChannel(ch, effRules, chPrefs[ch.channelId]?.customGroup)) {
                                allowedIds.add(own)
                            } else {
                                blockedIds.add(own)
                            }
                        }
                        blockedIds - allowedIds
                    }
                    EffectiveGuideIdResolver.resolveAll(
                        channels = channels,
                        channelPrefs = chPrefs,
                        availableTvgIds = availableIds,
                        sourceTypeById = sourcesById.mapValues { it.value.sourceType },
                        parentRules = effRules,
                        blockedGuideIds = blockedGuideIds,
                    )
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

            AutoDvrRuleEvaluator.evaluateAndSchedule(
                rules = rules,
                upcomingPrograms = shiftedPrograms,
                channels = channels,
                existingRecordings = existingRecordings,
                nowSec = nowSec,
                maxPerRule = 5,
                matchedGames = matchedGames,
                channelPrefs = chPrefs,
                parentAllows = { ch ->
                    val latest = ctx.ui.value
                    ControllerAccessPolicy.allowsDvrMutation(latest) && ctx.channelAllowedForState(ch, latest)
                },
                parentAllowsProgram = { _, prog ->
                    com.dialbird.app.data.config.ParentalGate.allowsEpgProgramRating(
                        prog.contentRating,
                        ctx.ui.value.effectiveParentRules,
                    )
                },
                teamAliasesByQuery = teamAliases,
                winningSourceByChannelId = winningSourceByChannelId,
                scheduleWithTrimsFn = ctx.platform::scheduleAutoDvrRecording,
                effectiveGuideIds = effectiveGuideIds,
            )
        }
    }
}
