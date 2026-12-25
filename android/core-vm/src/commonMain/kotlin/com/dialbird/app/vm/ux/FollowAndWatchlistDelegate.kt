package com.dialbird.app.vm.ux

import com.dialbird.app.FollowedProgrammeMatch
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.EffectiveGuideIdResolver
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.followRuleId
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** VOD watchlist management, Follow-a-Programme CRUD, and off-main EPG/auto-DVR evaluation. */
internal class FollowAndWatchlistDelegate(
    private val ctx: UxSharedContext,
) {
    private var followedEvalJob: Job? = null
    private val followedDedupLock = SynchronizedObject()
    private val notifiedFollowedKeys = LinkedHashSet<String>()
    private val scheduledFollowedDvrKeys = LinkedHashSet<String>()
    private val inFlightFollowedDvrKeys = HashSet<String>()

    // ==================== VOD WATCHLIST ====================

    fun buildVodWatchlistKey(itemId: String, kind: String, sourceId: String = ""): String {
        val cleanKind = com.dialbird.app.data.config.watchlistKind(kind, sourceId.trim())
        val cleanSource = sourceId.trim()
        val cleanId = itemId.trim()
        return if (cleanSource.isNotEmpty()) "$cleanKind:$cleanSource:$cleanId" else "$cleanKind:$cleanId"
    }

    fun isInVodWatchlist(itemId: String, kind: String, sourceId: String = ""): Boolean {
        val cleanId = itemId.trim()
        val cleanKind = kind.trim()
        val cleanSrc = sourceId.trim()
        if (cleanId.isEmpty()) return false
        val canonicalKey = buildVodWatchlistKey(cleanId, cleanKind, cleanSrc)
        val legacyKey = "${cleanKind.lowercase()}:$cleanId"
        return ctx.ui.value.vodWatchlist.any { item ->
            !item.deleted && (
                item.itemKey == canonicalKey ||
                    item.itemKey == legacyKey ||
                    (item.itemId == cleanId &&
                        item.itemKind.equals(cleanKind, ignoreCase = true) &&
                        (cleanSrc.isEmpty() || item.sourceId.isEmpty() || item.sourceId == cleanSrc))
                )
        }
    }

    fun isInVodWatchlist(itemKey: String): Boolean {
        val cleanKey = itemKey.trim()
        if (cleanKey.isEmpty()) return false
        return ctx.ui.value.vodWatchlist.any { !it.deleted && it.itemKey == cleanKey }
    }

    fun toggleVodWatchlist(item: VodWatchlistItem): Boolean {
        val st = ctx.ui.value
        if (st.isProfileSelectionRequired || (st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val profileId = st.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
        val now = ctx.nowMs()
        val effectiveKey = item.itemKey.trim().ifEmpty {
            buildVodWatchlistKey(item.itemId, item.itemKind, item.sourceId)
        }
        val (added, updated) = UxPreferencesStore.toggleVodWatchlistItem(
            prefs = ctx.prefs,
            profileId = profileId,
            item = item,
            effectiveKey = effectiveKey,
            nowMs = now,
            commit = false,
        )
        ctx.ui.update { it.copy(vodWatchlist = updated) }
        return added
    }

    // ==================== FOLLOW-A-PROGRAMME & AUTO-DVR HOOK ====================

    fun toggleFollowProgramme(
        title: String,
        channelId: String? = null,
        channelName: String? = null,
        notifyBeforeMinutes: Int = 10,
        notifyEnabled: Boolean = true,
        autoRecord: Boolean = false,
    ): FollowedProgrammeRule? {
        val st = ctx.ui.value
        if (ControllerAccessPolicy.isMutationBlocked(st)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return null
        }
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val cleanChannelId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanChannelId != null) {
            val targetCh = ctx.host.enabledChannel(cleanChannelId, st)
            val hasRestrictions = st.effectiveParentRules.restricted ||
                !st.activeProfile.allowedGroupsJson.isNullOrBlank() ||
                !st.activeProfile.countryFilterJson.isNullOrBlank()
            if (targetCh != null) {
                if (!ctx.host.allowsChannelWithPrefs(targetCh, st.effectiveParentRules, st.channelPrefs)) {
                    ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL))
                    return null
                }
            } else if (hasRestrictions) {
                ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL))
                return null
            }
        }
        val effectiveAutoRecord = autoRecord && ControllerAccessPolicy.allowsDvrMutation(st)
        val profileId = st.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
        val now = ctx.nowMs()
        val (createdRule, updated) = UxPreferencesStore.toggleFollowedProgramme(
            prefs = ctx.prefs,
            profileId = profileId,
            titleQuery = cleanTitle,
            channelId = cleanChannelId,
            createRule = {
                FollowedProgrammeRule(
                    id = "fp_${PlatformCrypto.generateUuid().take(12)}",
                    profileId = profileId,
                    titleQuery = cleanTitle,
                    channelId = cleanChannelId,
                    channelName = channelName?.trim()?.takeIf { it.isNotEmpty() },
                    notifyBeforeMinutes = notifyBeforeMinutes.coerceIn(0, 120),
                    notifyEnabled = notifyEnabled,
                    autoRecord = effectiveAutoRecord,
                    createdAtEpochMs = now,
                    updatedAtEpochMs = now,
                )
            },
            nowMs = now,
            commit = false,
        )
        ctx.ui.update { it.copy(followedProgrammes = updated) }
        val retained = updated.mapTo(hashSetOf()) { it.id }
        val withdrawn = st.followedProgrammes.filterNot { it.id in retained }
        withdrawn.forEach { ctx.host.forgetFollowAlerts(it.id) }
        if (withdrawn.isNotEmpty()) reconcileFollowAlerts()
        evaluateFollowedProgrammesAsync()
        return createdRule
    }

    fun removeFollowedProgramme(id: String) {
        val st = ctx.ui.value
        if (ControllerAccessPolicy.isMutationBlocked(st)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return
        val profileId = st.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
        val updated = UxPreferencesStore.removeFollowedProgramme(
            ctx.prefs,
            profileId,
            cleanId,
            nowMs = ctx.nowMs(),
            commit = false,
        )
        ctx.ui.update { it.copy(followedProgrammes = updated) }
        val retained = updated.mapTo(hashSetOf()) { it.id }
        val withdrawn = st.followedProgrammes.filterNot { it.id in retained }
        withdrawn.forEach { ctx.host.forgetFollowAlerts(it.id) }
        if (withdrawn.isNotEmpty()) reconcileFollowAlerts()
        evaluateFollowedProgrammesAsync()
    }

    fun reconcileFollowAlerts() {
        ctx.scope.launch(ctx.ioDispatcher) {
            runSuspendCatching {
                val dao = ctx.db.reminderDao()
                val pending = dao.getPending().mapNotNull { row -> row.followRuleId()?.let { it to row } }
                if (pending.isEmpty()) return@runSuspendCatching
                // All profiles share the alarm table. Do not drop another profile's
                // alerts just because its rules are absent from the current UI.
                val active = UxPreferencesStore.activeFollowAlertIdsOrNull(ctx.prefs) ?: return@runSuspendCatching
                val retired = pending.mapNotNullTo(mutableSetOf()) { (id, _) -> id.takeUnless { it in active } }
                if (retired.isEmpty()) return@runSuspendCatching
                withContext(ctx.mainImmediate) {
                    retired.forEach { ctx.host.forgetFollowAlerts(it) }
                }
                for ((id, row) in pending) {
                    if (id !in retired) continue
                    dao.deleteById(row.reminderId)
                    ctx.host.cancelFollowAlert(row.reminderId)
                }
            }
        }
    }

    fun cancelFollowedEvaluation() {
        followedEvalJob?.cancel()
        followedEvalJob = null
    }

    fun evaluateFollowedProgrammesAsync() {
        if (ctx.ui.value.followedProgrammes.isEmpty()) {
            cancelFollowedEvaluation()
            ctx.ui.update {
                if (it.upcomingFollowedMatches.isEmpty()) it else it.copy(upcomingFollowedMatches = emptyList())
            }
            return
        }
        followedEvalJob?.cancel()
        followedEvalJob = ctx.scope.launch(ctx.defaultDispatcher) {
            evaluateFollowedProgrammesInternal()
        }
    }

    private suspend fun evaluateFollowedProgrammesInternal(
        programsByChannel: Map<String, List<EpgProgramEntity>>? = null,
        nowEpochSec: Long = ctx.nowMs() / 1000L,
    ): List<FollowedProgrammeMatch> {
        val st = ctx.ui.value
        val expectedProfileId = st.activeProfile.id
        val expectedParentRules = st.effectiveParentRules
        val effectiveRules = ParentalGate.effectiveRules(expectedParentRules, st.activeProfile)
        val rules = st.followedProgrammes.filterNot { it.deleted }
        if (rules.isEmpty() || !st.enabledModules.iptvLive) {
            withContext(ctx.mainImmediate) {
                ctx.ui.update { cur ->
                    if (cur.activeProfile.id != expectedProfileId || cur.effectiveParentRules != expectedParentRules) {
                        cur
                    } else if (cur.upcomingFollowedMatches.isEmpty()) {
                        cur
                    } else {
                        cur.copy(upcomingFollowedMatches = emptyList())
                    }
                }
            }
            return emptyList()
        }
        val globalRules = ArrayList<FollowedProgrammeRule>()
        val rulesByChannelLower = HashMap<String, MutableList<FollowedProgrammeRule>>()
        for (rule in rules) {
            if (rule.titleQuery.isBlank()) continue
            val ruleChan = rule.channelId?.trim()?.takeIf { it.isNotEmpty() }
            if (ruleChan == null) {
                globalRules.add(rule)
            } else {
                rulesByChannelLower.getOrPut(ruleChan.lowercase()) { ArrayList(2) }.add(rule)
            }
        }
        if (globalRules.isEmpty() && rulesByChannelLower.isEmpty()) {
            withContext(ctx.mainImmediate) {
                ctx.ui.update { cur ->
                    if (cur.activeProfile.id != expectedProfileId || cur.effectiveParentRules != expectedParentRules) {
                        cur
                    } else if (cur.upcomingFollowedMatches.isEmpty()) {
                        cur
                    } else {
                        cur.copy(upcomingFollowedMatches = emptyList())
                    }
                }
            }
            return emptyList()
        }
        val candidates = if (globalRules.isNotEmpty()) st.allEnabledChannels else
            st.allEnabledChannels.filter { it.channelId.lowercase() in rulesByChannelLower }
        // H13: Query Room over the full 7-day EPG horizon instead of only ui.epgByChannelId (which holds current+next).
        val priorAlerts = withContext(ctx.ioDispatcher) {
            ctx.db.reminderDao().getPending().filter { it.followRuleId() != null }
        }
        val channelsWithAlerts = priorAlerts.mapTo(hashSetOf()) { it.channelId }
        val evaluatedGuideChannels = programsByChannel?.keys?.toHashSet() ?: HashSet<String>()
        val effectiveProgramsByChannel: Map<String, List<EpgProgramEntity>> = programsByChannel ?: run {
            val merged = LinkedHashMap<String, MutableList<EpgProgramEntity>>(candidates.size.coerceAtMost(256))
            // Summary rows already use display time. Preserve it if the Room
            // scan is unavailable or has no corresponding provider airing.
            for ((channelId, programs) in st.epgByChannelId) {
                if (programs.isNotEmpty() && (globalRules.isNotEmpty() || channelId.lowercase() in rulesByChannelLower)) merged[channelId] = programs.toMutableList()
            }
            val syntheticRules = (globalRules + rulesByChannelLower.values.flatten()).map { rule ->
                AutoDvrRuleEntity(
                    id = "follow_${rule.id}",
                    label = rule.titleQuery.take(80),
                    ruleType = AutoDvrRuleTypes.KEYWORD,
                    matchQuery = rule.titleQuery.trim().take(120),
                    channelId = rule.channelId?.trim()?.takeIf { it.isNotEmpty() },
                    enabled = true,
                )
            } + channelsWithAlerts.map { id ->
                // Include non-matching guide rows for channels with pending alerts. This lets a
                // replacement broadcast disarm the old alert even if the title vanished entirely.
                AutoDvrRuleEntity(
                    id = "pending_$id", label = "", ruleType = AutoDvrRuleTypes.CHANNEL_SHOW,
                    matchQuery = "", channelId = id, enabled = true,
                )
            }
            var resolvedGuideIds = st.effectiveGuideIds
            val roomLoaded = withContext(ctx.ioDispatcher) {
                runSuspendCatching {
                    val allSourcesById = st.sources.associateBy { it.id }
                    val enabledSourcesById = st.sources.filter { it.enabled }.associateBy { it.id }
                    if (resolvedGuideIds.isEmpty() && candidates.isNotEmpty()) {
                        val availableIds = runSuspendCatching {
                            ctx.db.epgProgramDao().getActiveDistinctTvgIds(nowEpochSec - 24L * 3600L).toHashSet()
                        }.getOrDefault(emptySet())
                        if (availableIds.isNotEmpty()) {
                            val blockedGuideIds = if (!expectedParentRules.restricted) {
                                emptySet()
                            } else {
                                val unfiltered = runSuspendCatching { ctx.db.channelDao().getAllEnabledChannels() }
                                    .getOrDefault(st.allEnabledChannels)
                                val allowedIds = HashSet<String>()
                                val blockedIds = HashSet<String>()
                                for (ch in unfiltered) {
                                    val own = ch.tvgIdLower
                                    if (own.isBlank() || own.startsWith("dialbird-name:")) continue
                                    if (ParentalGate.allowsChannel(ch, expectedParentRules, st.channelPrefs[ch.channelId]?.customGroup)) {
                                        allowedIds.add(own)
                                    } else {
                                        blockedIds.add(own)
                                    }
                                }
                                blockedIds - allowedIds
                            }
                            resolvedGuideIds = EffectiveGuideIdResolver.resolveAll(
                                channels = st.allEnabledChannels.ifEmpty { candidates },
                                channelPrefs = st.channelPrefs,
                                availableTvgIds = availableIds,
                                sourceTypeById = enabledSourcesById.mapValues { it.value.sourceType },
                                parentRules = expectedParentRules,
                                blockedGuideIds = blockedGuideIds,
                            )
                        }
                    }
                    val maxSrcOff = enabledSourcesById.values.maxOfOrNull {
                        abs(it.epgOffsetMinutes.toLong()).coerceAtMost(24L * 60L)
                    } ?: 0L
                    val maxChOff = (st.channelPrefs.values.maxOfOrNull {
                        abs(it.epgOffsetMinutes.toLong()).coerceAtMost(24L * 60L)
                    } ?: 0L) + (candidates.maxOfOrNull { abs(it.tvgShiftMinutes.toLong()) } ?: 0L)
                    val padSec = (maxSrcOff + maxChOff).coerceAtMost(24L * 60L) * 60L
                    AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
                        db = ctx.db,
                        rules = syntheticRules,
                        channels = candidates,
                        channelPrefs = st.channelPrefs,
                        allSourcesById = allSourcesById,
                        enabledSourcesById = enabledSourcesById,
                        teamAliasesByQuery = emptyMap(),
                        windowStartSec = nowEpochSec - padSec,
                        windowEndSec = nowEpochSec + 7L * 86_400L + padSec,
                        effectiveGuideIds = resolvedGuideIds,
                    )
                }.getOrNull()
            }
            if (roomLoaded != null) {
                val (shiftedPrograms, winningSourceByChannelId) = roomLoaded
                val bySourceAndTvg = HashMap<Pair<String, String>, MutableList<EpgProgramEntity>>()
                val byTvgAnySource = HashMap<String, MutableList<EpgProgramEntity>>()
                for (prog in shiftedPrograms) {
                    bySourceAndTvg.getOrPut(prog.sourceId to prog.tvgIdLower) { ArrayList(4) }.add(prog)
                    byTvgAnySource.getOrPut(prog.tvgIdLower) { ArrayList(4) }.add(prog)
                }
                for (ch in candidates) {
                    val tvgKey = st.channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                        ?: resolvedGuideIds[ch.channelId]?.takeIf { it.isNotEmpty() }
                        ?: ch.tvgIdLower
                    if (tvgKey.isEmpty()) continue
                    val winningSrc = winningSourceByChannelId[ch.channelId]
                    val hits = if (winningSrc != null) {
                        bySourceAndTvg[winningSrc to tvgKey]
                    } else {
                        bySourceAndTvg[ch.sourceId to tvgKey] ?: byTvgAnySource[tvgKey]
                    }
                    if (!hits.isNullOrEmpty()) {
                        evaluatedGuideChannels.add(ch.channelId)
                        val dest = merged.getOrPut(ch.channelId) { ArrayList(hits.size) }
                        if (ch.channelId in channelsWithAlerts) dest.clear()
                        val indices = HashMap<Long, Int>(dest.size + hits.size)
                        dest.forEachIndexed { index, row -> indices[row.providerStartEpochSec()] = index }
                        val offset = (st.channelPrefs[ch.channelId]?.epgOffsetMinutes ?: 0) + ch.tvgShiftMinutes
                        // Room already applied the source shift. Use the new channel
                        // correction exactly once, replacing any stale cached summary.
                        for (p in hits) {
                            val display = p.withAdditionalDisplayOffset(offset)
                            val index = indices.getOrPut(p.providerStartEpochSec()) { dest.size }
                            if (index == dest.size) dest.add(display) else dest[index] = display
                        }
                        dest.sortBy { it.startEpochSec }
                    }
                }
            }
            merged
        }
        val channelsById = candidates.associateBy { it.channelId }
        val allowsChannel = ctx.host.compileChannelPredicate(effectiveRules, st.channelPrefs)
        val matches = ArrayList<FollowedProgrammeMatch>()
        val seenMatches = HashSet<String>()
        val pendingFollows = priorAlerts.associateByTo(HashMap()) { it.reminderId }
        val alertCandidates = ArrayList<ReminderEntity>()
        val currentAlerts = hashSetOf<String>()
        var recordingsByChannel: MutableMap<String, MutableList<Recording>>? = null
        suspend fun loadRecordingsByChannel(): MutableMap<String, MutableList<Recording>> {
            recordingsByChannel?.let { return it }
            val dbRecs = withContext(ctx.ioDispatcher) {
                runSuspendCatching { ctx.db.recordingDao().getAllIncludingDismissed() }.getOrDefault(emptyList())
            }
            val grouped = HashMap<String, MutableList<Recording>>()
            val seenIds = HashSet<String>(dbRecs.size + st.recordings.size)
            for (rec in dbRecs) {
                if (seenIds.add(rec.id)) {
                    grouped.getOrPut(rec.channelId) { ArrayList(2) }.add(rec)
                }
            }
            for (rec in st.recordings) {
                if (seenIds.add(rec.id)) {
                    grouped.getOrPut(rec.channelId) { ArrayList(2) }.add(rec)
                }
            }
            recordingsByChannel = grouped
            return grouped
        }
        fun isSessionStillCurrent(): Boolean {
            val cur = ctx.ui.value
            return cur.activeProfile.id == expectedProfileId &&
                cur.effectiveParentRules == expectedParentRules &&
                cur.enabledModules.iptvLive && cur.followedProgrammes == st.followedProgrammes &&
                cur.channelPrefs == st.channelPrefs && cur.allEnabledChannels == st.allEnabledChannels &&
                cur.sources == st.sources
        }
        for ((chId, progs) in effectiveProgramsByChannel) {
            if (!isSessionStillCurrent()) return emptyList()
            val chSpecificRules = rulesByChannelLower[chId.trim().lowercase()]
            if (globalRules.isEmpty() && chSpecificRules.isNullOrEmpty()) continue
            val ch = channelsById[chId] ?: continue
            if (!allowsChannel(ch)) continue
            val chTitle = ctx.host.resolveDisplayChannelTitle(ch, st)
            val candidateRules = when {
                chSpecificRules.isNullOrEmpty() -> globalRules
                globalRules.isEmpty() -> chSpecificRules
                else -> globalRules + chSpecificRules
            }
            for (prog in progs) {
                if (prog.endEpochSec <= nowEpochSec) continue
                if (!ParentalGate.allowsEpgProgramRating(prog.contentRating, effectiveRules)) continue
                for (rule in candidateRules) {
                    if (!UxPreferencesStore.matchesFollowedProgramme(rule, prog.title, chId)) continue
                    if (SmartChannelMapper.isGuideFiller(prog.title, prog.subtitle)) continue
                    val dedupKey = "${rule.id}|$chId|${prog.providerStartEpochSec()}"
                    if (!seenMatches.add(dedupKey)) continue
                    val leadSec = rule.notifyBeforeMinutes.coerceIn(0, 120) * 60L
                    val inNotifyWindow = prog.startEpochSec <= nowEpochSec + leadSec
                    val shouldNotify = rule.notifyEnabled && inNotifyWindow && isSessionStillCurrent() && synchronized(followedDedupLock) {
                        addBoundedDedupKey(notifiedFollowedKeys, dedupKey)
                    }
                    if (shouldNotify) {
                        ctx.showToast(ctx.str(VmStringKey.FOLLOWED_PROGRAMME_TOAST, prog.title, chTitle))
                    }
                    // H13: Persist a ReminderEntity for future followed airings so background reminder schedulers fire even if the app closes.
                    if (rule.notifyEnabled && prog.startEpochSec > nowEpochSec && isSessionStillCurrent()) {
                        val remId = "follow_${rule.id}_${chId}_${prog.providerStartEpochSec()}"
                        currentAlerts.add(remId)
                        alertCandidates.add(
                            ReminderEntity(
                                reminderId = remId, title = prog.title, subtitle = chTitle, channelId = chId,
                                triggerEpochSec = (prog.startEpochSec - leadSec).coerceAtLeast(nowEpochSec),
                            ),
                        )
                    }
                    var scheduledDvr = false
                    val canAttemptDvr = rule.autoRecord &&
                        ControllerAccessPolicy.allowsDvrMutation(st) &&
                        !effectiveRules.restricted &&
                        prog.endEpochSec > nowEpochSec + 60L &&
                        prog.startEpochSec < nowEpochSec + AutoDvrRuleEvaluator.MAX_BOOKING_LEAD_SEC &&
                        isSessionStillCurrent() &&
                        synchronized(followedDedupLock) {
                            dedupKey !in scheduledFollowedDvrKeys && inFlightFollowedDvrKeys.add(dedupKey)
                        }
                    if (canAttemptDvr) {
                        var confirmedDuplicate = false
                        try {
                            val rawCh = ctx.host.resolveAuthoritativeChannel(ch)
                            val grouped = loadRecordingsByChannel()
                            val existingForChannel = buildList {
                                grouped[rawCh.channelId]?.let(::addAll)
                                if (chId != rawCh.channelId) grouped[chId]?.let(::addAll)
                            }
                            val targetStartMs = prog.startEpochSec * 1000L
                            confirmedDuplicate = existingForChannel.any {
                                AutoDvrRuleEvaluator.blocksFollowRecording(it, prog.title, targetStartMs, prog.endEpochSec * 1000L)
                            }
                            if (!confirmedDuplicate && isSessionStillCurrent()) {
                                scheduledDvr = ctx.host.scheduleFollowedProgrammeRecording(
                                    channel = ch,
                                    title = prog.title,
                                    startEpochSec = prog.startEpochSec,
                                    endEpochSec = prog.endEpochSec,
                                    existingRecordings = existingForChannel,
                                )
                                if (scheduledDvr) {
                                    grouped.getOrPut(rawCh.channelId) { ArrayList(2) }.add(
                                        Recording(
                                            id = "scheduled:$dedupKey",
                                            channelId = rawCh.channelId,
                                            sourceId = rawCh.sourceId,
                                            channelTitle = ch.title,
                                            groupKey = rawCh.bucket,
                                            feedKey = rawCh.canonicalKey,
                                            title = prog.title,
                                            startMs = targetStartMs,
                                            endMs = maxOf(prog.endEpochSec, prog.startEpochSec + 60L) * 1000L,
                                            status = Recording.SCHEDULED,
                                        ),
                                    )
                                }
                            }
                        } finally {
                            synchronized(followedDedupLock) {
                                inFlightFollowedDvrKeys.remove(dedupKey)
                            }
                        }
                        if (scheduledDvr || confirmedDuplicate) {
                            synchronized(followedDedupLock) {
                                addBoundedDedupKey(scheduledFollowedDvrKeys, dedupKey)
                            }
                        }
                    }
                    matches.add(
                        FollowedProgrammeMatch(
                            ruleId = rule.id,
                            channelId = chId,
                            channelTitle = chTitle,
                            programTitle = prog.title,
                            startEpochSec = prog.startEpochSec,
                            endEpochSec = prog.endEpochSec,
                        ),
                    )
                }
            }
        }
        if (evaluatedGuideChannels.isNotEmpty() && isSessionStillCurrent()) {
            val activeRules = rules.filter { it.notifyEnabled }.associateBy { it.id }
            withContext(ctx.ioDispatcher) {
                val dao = ctx.db.reminderDao()
                for (row in priorAlerts) {
                    if (row.triggerEpochSec <= nowEpochSec || row.triggerEpochSec > nowEpochSec + 7L * 86_400L ||
                        row.channelId !in evaluatedGuideChannels || row.reminderId in currentAlerts
                    ) continue
                    val rule = activeRules[row.followRuleId()] ?: continue
                    if (rule.channelId?.let { it.isNotBlank() && !it.equals(row.channelId, true) } == true) continue
                    if (!isSessionStillCurrent() || dao.getById(row.reminderId) != row) continue
                    dao.deleteById(row.reminderId)
                    ctx.host.cancelFollowAlert(row.reminderId)
                    pendingFollows.remove(row.reminderId)
                }
            }
        }
        bookFollowAlerts(
            candidates = alertCandidates,
            pending = pendingFollows,
            ownRuleIds = rules.mapTo(hashSetOf()) { it.id },
            profileId = expectedProfileId,
            nowEpochSec = nowEpochSec,
            isSessionStillCurrent = ::isSessionStillCurrent,
        )
        val sortedMatches = matches.sortedBy { it.startEpochSec }
        withContext(ctx.mainImmediate) {
            ctx.ui.update { cur ->
                if (cur.activeProfile.id != expectedProfileId ||
                    cur.effectiveParentRules != expectedParentRules ||
                    cur.followedProgrammes != st.followedProgrammes || !cur.enabledModules.iptvLive
                ) {
                    cur
                } else {
                    cur.copy(upcomingFollowedMatches = sortedMatches)
                }
            }
        }
        return sortedMatches
    }

    /**
     * Books the soonest [candidates] within the shared limit. When it is full, a sooner alert replaces the farthest one
     * of this profile's own rules; other profiles' alerts count towards the limit but are never replaced.
     */
    private suspend fun bookFollowAlerts(
        candidates: List<ReminderEntity>,
        pending: MutableMap<String, ReminderEntity>,
        ownRuleIds: Set<String>,
        profileId: String,
        nowEpochSec: Long,
        isSessionStillCurrent: () -> Boolean,
    ) {
        for (row in candidates.sortedWith(ALERT_ORDER)) {
            if (!isSessionStillCurrent()) return
            val replaced = if (row.reminderId in pending || pending.size < MAX_PENDING_FOLLOW_ALERTS) {
                null
            } else {
                pending.values.filter { it.followRuleId() in ownRuleIds }.maxWithOrNull(ALERT_ORDER)
                    ?.takeIf { ALERT_ORDER.compare(row, it) < 0 } ?: continue
            }
            // A fresh guide evaluation cancels this scan. Keep an already
            // started upsert and platform registration together in the
            // controller scope so a refresh cannot strand an unbooked row.
            val booked = ctx.scope.async(ctx.ioDispatcher) {
                runSuspendCatching {
                    val dao = ctx.db.reminderDao()
                    val previous = dao.getById(row.reminderId)
                    // Avoid moving an already due reminder forward at each tick.
                    if (previous?.fired == true || previous == row || !isSessionStillCurrent() ||
                        (previous != null && row.triggerEpochSec <= nowEpochSec && previous.triggerEpochSec <= nowEpochSec)
                    ) return@runSuspendCatching false
                    dao.upsert(row)
                    val ruleId = row.followRuleId()
                    if (ctx.ui.value.followedProgrammes.none { it.id == ruleId && it.notifyEnabled && !it.deleted } &&
                        ctx.ui.value.activeProfile.id == profileId
                    ) {
                        dao.deleteById(row.reminderId)
                        ctx.host.cancelFollowAlert(row.reminderId)
                        return@runSuspendCatching false
                    }
                    if (replaced != null) {
                        dao.deleteById(replaced.reminderId)
                        ctx.host.cancelFollowAlert(replaced.reminderId)
                    }
                    ctx.host.registerFollowAlert(row)
                    true
                }.getOrDefault(false)
            }.await()
            if (booked) {
                replaced?.let { pending.remove(it.reminderId) }
                pending[row.reminderId] = row
            }
        }
    }

    fun onCleared() {
        cancelFollowedEvaluation()
    }

    private fun addBoundedDedupKey(
        set: LinkedHashSet<String>,
        key: String,
        maxEntries: Int = MAX_FOLLOWED_DEDUP_KEYS,
    ): Boolean {
        if (!set.add(key)) return false
        while (set.size > maxEntries) {
            val oldest = set.iterator().let { if (it.hasNext()) it.next() else null } ?: break
            set.remove(oldest)
        }
        return true
    }

    companion object {
        private const val MAX_FOLLOWED_DEDUP_KEYS = 500
        private const val MAX_PENDING_FOLLOW_ALERTS = 200
        private val ALERT_ORDER = compareBy<ReminderEntity>({ it.triggerEpochSec }, { it.reminderId })
    }
}
