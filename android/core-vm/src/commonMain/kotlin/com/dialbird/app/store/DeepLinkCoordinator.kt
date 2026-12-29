package com.dialbird.app.store

import com.dialbird.app.DialbirdStore
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Owns external & reminder deep-link queueing, D-17 cold-start profile-gate deferral, freshness
 * enforcement, and dispatch (including `dialbird://offline_vod/<downloadId>` for `APP-P1-13`).
 */
internal class DeepLinkCoordinator(
    private val store: DialbirdStore,
) {
    sealed interface PendingDeepLink {
        val createdAtMs: Long
        val fromExternalLauncher: Boolean

        data class Channel(
            val channelId: String,
            val gameId: String? = null,
            val reminderId: String? = null,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class Replay(
            val replayId: String,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class Recording(
            val recordingId: String,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class Catchup(
            val channelId: String,
            val startEpochSec: Long,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class Plex(
            val serverMachineId: String,
            val ratingKey: String,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = false,
        ) : PendingDeepLink

        data class OfflineVod(
            val downloadId: String,
            override val createdAtMs: Long,
            override val fromExternalLauncher: Boolean = true,
        ) : PendingDeepLink

        fun withCreatedAt(nowMs: Long): PendingDeepLink = when (this) {
            is Channel -> copy(createdAtMs = nowMs)
            is Replay -> copy(createdAtMs = nowMs)
            is Recording -> copy(createdAtMs = nowMs)
            is Catchup -> copy(createdAtMs = nowMs)
            is Plex -> copy(createdAtMs = nowMs)
            is OfflineVod -> copy(createdAtMs = nowMs)
        }
    }

    private val catchupLookup = "deepLinkCatchupLookup"

    fun cancelCatchupLookup() = store.jobs.cancel(catchupLookup)

    var pendingDeepLink: PendingDeepLink? = null
        set(value) {
            if (value != null) cancelCatchupLookup()
            field = value
        }
    /** AND-1: the pending deep link waited behind the mandatory (D-17) profile picker; its age restarts once released. */
    var deepLinkHeldByProfilePicker: Boolean = false
    var deepLinkHeldByStartupHydration: Boolean = false
    private var awaitingCatalog: PendingDeepLink? = null

    fun handleReminderDeepLink(reminderId: String, channelId: String, gameId: String = "") {
        store.reminders.acknowledgeFromDeepLink(reminderId)
        if (channelId.isNotBlank()) {
            pendingDeepLink = PendingDeepLink.Channel(
                channelId = channelId,
                gameId = gameId.takeIf { it.isNotBlank() },
                reminderId = reminderId.takeIf { it.isNotBlank() },
                createdAtMs = store.storePlatform.elapsedRealtimeMs(),
            )
            maybeExecutePendingDeepLink()
        }
    }

    fun handleDeepLinkChannel(channelId: String) {
        if (channelId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Channel(
            channelId = channelId,
            createdAtMs = store.storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkReplay(replayId: String) {
        if (replayId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Replay(
            replayId = replayId,
            createdAtMs = store.storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkRecording(recordingId: String) {
        if (recordingId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Recording(
            recordingId = recordingId,
            createdAtMs = store.storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    /** In-app recording open that honors an already-unlocked parental session (unlike external launcher deep links). */
    fun openRecording(recordingId: String) {
        if (recordingId.isBlank()) return
        pendingDeepLink = PendingDeepLink.Recording(
            recordingId = recordingId,
            createdAtMs = store.storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = false,
        )
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkCatchup(channelId: String, startEpochSec: Long) {
        if (channelId.isBlank() || startEpochSec <= 0L) return
        pendingDeepLink = PendingDeepLink.Catchup(
            channelId = channelId,
            startEpochSec = startEpochSec,
            createdAtMs = store.storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun openPlexDeepLink(serverMachineId: String, ratingKey: String) {
        if (ratingKey.isBlank()) return
        pendingDeepLink = PendingDeepLink.Plex(
            serverMachineId = serverMachineId.trim(),
            ratingKey = ratingKey.trim(),
            createdAtMs = store.storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun handleDeepLinkOfflineVod(downloadId: String) {
        val cleanId = downloadId.trim()
        if (cleanId.isEmpty()) return
        pendingDeepLink = PendingDeepLink.OfflineVod(
            downloadId = cleanId,
            createdAtMs = store.storePlatform.elapsedRealtimeMs(),
            fromExternalLauncher = true,
        )
        maybeExecutePendingDeepLink()
    }

    fun consumePendingOpenRecordingId() {
        if (store.uiStateHolder.value.pendingOpenRecordingId != null) {
            store.uiStateHolder.update { it.copy(pendingOpenRecordingId = null) }
        }
    }

    fun maybeExecutePendingDeepLink(): Boolean {
        val queued = pendingDeepLink ?: return false
        if (!store.hostLifecycle.isHostForeground) return false
        val st = store.uiStateHolder.value
        if (!st.onboardingCompleted || st.showOnboardingOverlay) return false
        // D-17: hold launches until a PIN-verified profile replaces the locked startup placeholder.
        if (st.isProfileSelectionRequired) {
            deepLinkHeldByProfilePicker = true
            return false
        }
        // A cold link may arrive before the first Room emission for its target.
        // Cached targets may open immediately. Only suspend expiry for this link,
        // never for a later request or an already published but missing item.
        val catalog = store.catalogProjection
        val waiting = when (queued) {
            is PendingDeepLink.Channel, is PendingDeepLink.Catchup -> !st.catalogFromDatabase
            is PendingDeepLink.Recording -> !catalog.hasLoadedRecordings
            is PendingDeepLink.Replay -> !catalog.hasLoadedReplays
            is PendingDeepLink.OfflineVod -> !catalog.hasLoadedVodDownloads
            is PendingDeepLink.Plex -> !store.startupStateHydrated
        }
        val released = awaitingCatalog === queued && !waiting
        // AND-1 / H37: the 15 s freshness window must not count time spent picking a profile or awaiting cold-start hydration.
        val pending = if (released || deepLinkHeldByProfilePicker || (deepLinkHeldByStartupHydration && store.startupStateHydrated)) {
            deepLinkHeldByProfilePicker = false
            if (store.startupStateHydrated) deepLinkHeldByStartupHydration = false
            queued.withCreatedAt(store.storePlatform.elapsedRealtimeMs()).also { pendingDeepLink = it }
        } else {
            queued
        }
        awaitingCatalog = pending.takeIf { waiting }
        if (!waiting && store.storePlatform.elapsedRealtimeMs() - pending.createdAtMs > 15_000L) {
            pendingDeepLink = null
            store.showToast(store.str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
            return false
        }
        val baseRules = ParentalGate.effectiveRules(st.parent, st.activeProfile)
        val effectiveRules = if (pending.fromExternalLauncher) {
            ParentalGate.forExternalLauncher(baseRules)
        } else {
            baseRules
        }
        // M133: Only treat a missing channel as unavailable once the full Room catalog projection has
        // published; the 2,500-channel startup cache is only a subset.
        val fullCatalogLoaded = st.catalogFromDatabase &&
            st.sources.isNotEmpty() &&
            !st.isSyncing
        when (pending) {
            is PendingDeepLink.Channel -> {
                val ch = store.catalogProjection.enabledChannelsById[pending.channelId]
                if (ch == null) {
                    if (fullCatalogLoaded && st.allEnabledChannels.isNotEmpty()) {
                        pendingDeepLink = null
                        store.showToast(store.str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    }
                    return false
                }
                pendingDeepLink = null
                if (!store.parentalSession.allowsChannelWithPrefs(ch, effectiveRules, st.channelPrefs)) {
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                dismissOptionalProfilePickerForLaunch()
                store.openChannelInSinglePlayer(ch, gameId = pending.gameId)
                return true
            }
            is PendingDeepLink.Replay -> {
                if (effectiveRules.restricted && effectiveRules.lockReplays) {
                    pendingDeepLink = null
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                val replay = st.sportsReplays.firstOrNull { it.replayId == pending.replayId }
                if (replay == null) {
                    if (store.catalogProjection.hasLoadedReplays) {
                        pendingDeepLink = null
                        store.showToast(store.str(VmStringKey.ERR_REPLAY_UNAVAILABLE))
                    }
                    return false
                }
                pendingDeepLink = null
                if (!ParentalGate.allowsVodCategory(replay.categoryName, effectiveRules) ||
                    !ProfileController.allowsVodCategory(replay.categoryName, st.activeProfile)
                ) {
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                dismissOptionalProfilePickerForLaunch()
                store.openSportsReplay(replay)
                return true
            }
            is PendingDeepLink.Catchup -> {
                if (effectiveRules.restricted && effectiveRules.lockReplays) {
                    pendingDeepLink = null
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                val ch = store.catalogProjection.enabledChannelsById[pending.channelId]
                if (ch == null) {
                    if (fullCatalogLoaded && st.allEnabledChannels.isNotEmpty()) {
                        pendingDeepLink = null
                        store.showToast(store.str(VmStringKey.ERR_CHANNEL_NO_LONGER_AVAILABLE))
                    }
                    return false
                }
                pendingDeepLink = null
                if (!store.parentalSession.allowsChannelWithPrefs(ch, effectiveRules, st.channelPrefs)) {
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                dismissOptionalProfilePickerForLaunch()
                val sequence = store.singlePlayback.singlePlayerTargetSeq
                store.jobs.launchKeyed(store.parentScope, catchupLookup, store.mainImmediate) {
                    val prog = withContext(store.ioDispatcher) {
                        val candidates = store.epgGuide.queryChannelPrograms(
                            channels = listOf(ch),
                            windowStartSec = pending.startEpochSec - 3600L,
                            windowEndSec = pending.startEpochSec + 3600L,
                        )[ch.channelId].orEmpty()
                        candidates.minByOrNull {
                            minOf(
                                abs(it.providerStartEpochSec() - pending.startEpochSec),
                                abs(it.startEpochSec - pending.startEpochSec),
                            )
                        }?.takeIf {
                            abs(it.providerStartEpochSec() - pending.startEpochSec) <= 600L ||
                                abs(it.startEpochSec - pending.startEpochSec) <= 600L
                        }
                    }
                    val current = store.uiStateHolder.value
                    if (!store.hostLifecycle.isHostForeground || current.isProfileSelectionRequired ||
                        current.activeProfile.id != st.activeProfile.id || current.activeSection != st.activeSection ||
                        current.effectiveParentRules != baseRules || current.channelPrefs[ch.channelId]?.hidden == true ||
                        store.singlePlayback.singlePlayerTargetSeq != sequence ||
                        store.catalogProjection.enabledChannelsById[ch.channelId] != ch
                    ) return@launchKeyed
                    if (!store.parentalSession.allowsChannelWithPrefs(ch, effectiveRules, current.channelPrefs, current.activeProfile)) {
                        store.selectSection(NavSection.SETTINGS)
                        return@launchKeyed
                    }
                    if (prog != null) {
                        if (!ParentalGate.allowsEpgProgramRating(prog.contentRating, effectiveRules)) {
                            store.selectSection(NavSection.SETTINGS)
                            return@launchKeyed
                        }
                        store.openCatchupProgram(ch, prog)
                    } else {
                        store.openChannelInSinglePlayer(ch)
                    }
                }
                return true
            }
            is PendingDeepLink.Recording -> {
                if (pending.recordingId in st.trashedRecordingIds) {
                    pendingDeepLink = null
                    store.showToast(store.str(VmStringKey.ERR_RECORDING_UNAVAILABLE))
                    return false
                }
                val rec = st.recordings.firstOrNull { it.id == pending.recordingId }
                if (rec == null) {
                    if (store.catalogProjection.hasLoadedRecordings) {
                        pendingDeepLink = null
                        store.showToast(store.str(VmStringKey.ERR_RECORDING_UNAVAILABLE))
                    }
                    return false
                }
                pendingDeepLink = null
                val raw = store.catalogProjection.catalogIndex.ifEmpty(st.allEnabledChannels)
                val allowed = ParentalGate.allowsRecording(
                    recording = rec,
                    channelsById = raw.byId,
                    rules = effectiveRules,
                    channelPrefs = st.channelPrefs,
                    channelsByFeedKey = if (effectiveRules.restricted && rec.feedKey.isNotBlank()) raw.byFeedKey else null,
                    channelsByNormTitle = if (effectiveRules.restricted) raw.byNormTitle else null,
                )
                if (!allowed) {
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                dismissOptionalProfilePickerForLaunch()
                store.closeSinglePlayer()
                store.selectSection(NavSection.RECORDINGS)
                store.uiStateHolder.update { it.copy(pendingOpenRecordingId = rec.id) }
                return true
            }
            is PendingDeepLink.Plex -> {
                // H37: Hold cold-start Plex deep links until profile & Plex state hydration complete.
                if (!store.startupStateHydrated) {
                    deepLinkHeldByStartupHydration = true
                    return false
                }
                if (!st.enabledModules.plex || st.plex.homeSessionLocked || (effectiveRules.restricted && effectiveRules.lockReplays)) {
                    pendingDeepLink = null
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                pendingDeepLink = null
                store.jobs.launchTracked(store.parentScope) {
                    store.plexController.openDeepLinkItem(
                        serverMachineId = pending.serverMachineId,
                        ratingKey = pending.ratingKey,
                        parentalRules = effectiveRules,
                    ) { item ->
                        dismissOptionalProfilePickerForLaunch()
                        store.openPlexPlayback(item)
                    }
                }
                return true
            }
            is PendingDeepLink.OfflineVod -> {
                if (effectiveRules.restricted && effectiveRules.lockReplays) {
                    pendingDeepLink = null
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                val dl = st.vodDownloads.firstOrNull { it.downloadId == pending.downloadId }
                if (dl == null) {
                    if (store.catalogProjection.hasLoadedVodDownloads) {
                        pendingDeepLink = null
                        store.showToast(store.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
                    }
                    return false
                }
                pendingDeepLink = null
                if (!store.parentalSession.canAccessOfflineDownload(dl, st.copy(parent = effectiveRules))) {
                    store.showToast(store.str(VmStringKey.ERR_OFFLINE_DOWNLOAD_UNAVAILABLE_PROFILE))
                    store.selectSection(NavSection.SETTINGS)
                    return true
                }
                dismissOptionalProfilePickerForLaunch()
                store.playOfflineDownload(dl.downloadId)
                return true
            }
        }
    }

    /**
     * AND-7: an explicit launch that is about to start playback confirms the restored profile, so the optional
     * startup picker closes instead of the player running behind it.
     */
    fun dismissOptionalProfilePickerForLaunch() {
        val st = store.uiStateHolder.value
        if (!st.isProfilePickerVisible || st.isProfileSelectionRequired) return
        store.profileController.dismissProfilePicker()
        store.hostLifecycle.autoResumeDeferredByProfilePicker = false
    }

    fun maybeAutoResumeLastChannel(visible: List<ChannelEntity>) {
        if (pendingDeepLink != null) return
        val hl = store.hostLifecycle
        val st = store.uiStateHolder.value
        if (!hl.isHostForeground || hl.autoResumedOnce || !st.autoResumeLastChannel || st.singlePlayer.isSinglePlayerOpen) return
        if (hl.hostWindowTrayHidden) {
            hl.autoResumeDeferredByTrayHide = true
            return
        }
        if (st.isProfileSelectionRequired || st.isProfilePickerVisible) {
            hl.autoResumeDeferredByProfilePicker = true
            return
        }
        val lastId = st.lastChannelId ?: return
        val ch = visible.firstOrNull { it.channelId == lastId } ?: return
        hl.autoResumedOnce = true
        store.openChannelInSinglePlayer(ch)
    }

    /** D-17: runs the startup auto-resume that the profile picker deferred, once the picker has closed. */
    fun maybeResumeAfterProfilePicker() {
        val st = store.uiStateHolder.value
        if (st.isProfileSelectionRequired) return
        val hl = store.hostLifecycle
        if (hl.multiViewRestoreDeferredByProfilePicker) {
            hl.multiViewRestoreDeferredByProfilePicker = false
            store.multiView.maybeRestorePendingTiles(st.allEnabledChannels)
        }
        if (pendingDeepLink != null && maybeExecutePendingDeepLink()) {
            hl.autoResumeDeferredByProfilePicker = false
            return
        }
        if (!hl.autoResumeDeferredByProfilePicker) return
        if (st.isProfilePickerVisible) return
        hl.autoResumeDeferredByProfilePicker = false
        if (st.enabledModules.iptvLive && pendingDeepLink == null) {
            maybeAutoResumeLastChannel(st.visibleChannels)
        }
    }
}
