package com.dialbird.app.store

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.supportsLiveChannelPreview
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.player.BackgroundAudioPolicy
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * Owns host foreground/background lifecycle, Desktop tray hide/show, FGS fallback, sleep timer,
 * AFR resync pause, shutdown stop-report flushing, and deterministic `onCleared()` teardown
 * (`P1-16`, `P1-20`, `P2-05`).
 */
internal class HostLifecycleCoordinator(
    private val store: DialbirdStore,
    initialSeedBootstrapGateComplete: Boolean,
) {
    // Capture before the first foreground callback can mark this new session dirty.
    val previousShutdownWasClean = store.prefs.getBoolean(StoreBootstrapCoordinator.PREF_DB_CLEAN_SHUTDOWN, true)
    @Volatile var isHostForeground: Boolean = false
    @Volatile var backgroundedSinceLaunch: Boolean = false
        private set
    @Volatile var hasCompletedSeedBootstrapGate: Boolean = initialSeedBootstrapGateComplete
    @Volatile var deferredForegroundStartPending: Boolean = false
    var deferredLangSyncStatusUpdate: Boolean = false

    var activeBgHandoffAttemptId: Long = 0L
    var backgroundLiveAudioActive: Boolean = false
        set(value) {
            field = value
            store.playbackEngine.setBackgroundAudioOnly(value)
        }
    var pausedByBackgroundStop: Boolean = false
    @Volatile var reminderWindowHidden: Boolean = false
        private set
    @Volatile var hostWindowHidden: Boolean = false
        private set
    var hostWindowTrayHidden: Boolean = false
    var multiViewReleasedByTrayHide: Boolean = false
    var autoResumeDeferredByTrayHide: Boolean = false
    var autoResumeDeferredByProfilePicker: Boolean = false
    var multiViewRestoreDeferredByProfilePicker: Boolean = false
    var pausedByAfrResync: Boolean = false
    var backgroundGuidePreviewChannelId: String? = null
    var autoResumedOnce: Boolean = false
    private val nextPipOwnerToken = VmAtomicLong(0L)
    @Volatile private var activePipOwnerToken: Long = 0L
    @Volatile private var activeSinglePlayerPipToken: Long = 0L
    private val _pipPlaybackGeneration = VmAtomicLong(0L)
    val pipPlaybackGeneration: Long get() = _pipPlaybackGeneration.get()

    var savedRecordingPipActive: Boolean = false
    var savedRecordingPipGeneration: Long = 0L
    private var savedRecordingPausedByBackgroundStop: Boolean = false
    @Volatile private var savedRecordingOpenBacking: Boolean = false

    val savedRecordingPlaybackActive: Boolean get() = savedRecordingOpenBacking

    private val _backgroundPipEndedRevision = MutableStateFlow(0)
    val backgroundPipEndedRevision: StateFlow<Int> = _backgroundPipEndedRevision.asStateFlow()

    var onSavedRecordingBackgroundPipEnded: (() -> Unit)? = null

    /**
     * U02: Allocates a monotonic opaque PiP owner token owned by [HostLifecycleCoordinator] for a
     * saved-recording playback session. Native hosts (e.g. Swift AVPlayer PiP delegates) echo this
     * exact token back into [onPictureInPictureStoppedWhileBackgrounded] instead of passing their
     * own unrelated native slot open counter.
     */
    fun beginSavedRecordingSession(): Long {
        val token = nextPipOwnerToken.incrementAndGet()
        savedRecordingOpenBacking = true
        activePipOwnerToken = token
        _pipPlaybackGeneration.set(token)
        savedRecordingPipActive = false
        savedRecordingPipGeneration = 0L
        savedRecordingPausedByBackgroundStop = false
        return token
    }

    /** U02: Returns the currently active opaque saved-recording PiP owner token, or `0L` if inactive. */
    fun currentSavedRecordingPipToken(): Long = activePipOwnerToken

    /**
     * U02: Backwards-compatible saved-recording session toggle returning the freshly allocated
     * opaque PiP owner token when [active] is `true`, or `0L` when `false` (clearing active token).
     */
    fun setSavedRecordingPlaybackActive(active: Boolean): Long =
        if (active) {
            beginSavedRecordingSession()
        } else {
            savedRecordingOpen = false
            0L
        }

    fun advancePipPlaybackGeneration(): Long {
        savedRecordingPipActive = false
        savedRecordingPipGeneration = 0L
        savedRecordingPausedByBackgroundStop = false
        activeSinglePlayerPipToken = 0L
        val token = nextPipOwnerToken.incrementAndGet()
        _pipPlaybackGeneration.set(token)
        activePipOwnerToken = if (savedRecordingOpenBacking) token else 0L
        return token
    }

    var savedRecordingOpen: Boolean
        get() = savedRecordingOpenBacking
        set(value) {
            val changed = savedRecordingOpenBacking != value
            if (value) {
                beginSavedRecordingSession()
            } else if (changed) {
                savedRecordingOpenBacking = false
                activePipOwnerToken = 0L
                savedRecordingPipActive = false
                savedRecordingPipGeneration = 0L
                savedRecordingPausedByBackgroundStop = false
                _pipPlaybackGeneration.set(nextPipOwnerToken.incrementAndGet())
            }
        }

    fun canKeepSavedRecordingPictureInPicture(state: MainUiState = store.uiStateHolder.value): Boolean =
        savedRecordingOpen &&
            !state.singlePlayer.isSinglePlayerOpen &&
            !state.isTvDevice &&
            !state.cast.isConnectingOrConnected &&
            state.enabledModules.effectiveDvr &&
            ParentalGate.allowsExternalHandoff(state.effectiveParentRules)

    private val _savedRecordingPlaying = MutableStateFlow(false)
    val savedRecordingPlaying: StateFlow<Boolean> = _savedRecordingPlaying.asStateFlow()

    fun setSavedRecordingPlaying(playing: Boolean) {
        _savedRecordingPlaying.value = playing
    }

    fun isGatedByCustomSeedBootstrap(): Boolean =
        !hasCompletedSeedBootstrapGate ||
            store.uiStateHolder.value.let { it.customSeedImportPending || it.customSeedImportError != null }

    fun setPlayerEngineUnavailable(unavailable: Boolean) {
        if (store.uiStateHolder.value.playerEngineUnavailable == unavailable) return
        store.uiStateHolder.update { it.copy(playerEngineUnavailable = unavailable) }
    }

    fun setSleepTimerMinutes(minutes: Int?) {
        store.jobs.cancel(JOB_SLEEP_TIMER)
        if (minutes == null || minutes <= 0) {
            store.setSleepTimerEndsAtMsInternal(null)
            store.showToast(store.str(VmStringKey.ERR_SLEEP_TIMER_CLEARED))
            return
        }
        val durationMs = minutes * 60_000L
        val endsAtMs = store.storePlatform.elapsedRealtimeMs() + durationMs
        store.setSleepTimerEndsAtMsInternal(endsAtMs)
        store.showToast(store.str(VmStringKey.ERR_SLEEP_TIMER_SET, minutes))
        store.jobs.launchKeyed(store.parentScope, JOB_SLEEP_TIMER) {
            delay(durationMs)
            val cur = store.uiStateHolder.value
            if (!cur.singlePlayer.isSinglePlayerOpen && !cur.cast.isConnected) {
                store.setSleepTimerEndsAtMsInternal(null)
                return@launchKeyed
            }
            store.setSleepTimerEndsAtMsInternal(null)
            store.showToast(store.str(VmStringKey.ERR_SLEEP_TIMER_FINISHED))
            if (cur.cast.isConnected) {
                store.disconnectCast()
            } else {
                store.closeSinglePlayer()
            }
        }
    }

    fun completeAfrResyncPauseNow() {
        if (!pausedByAfrResync) return
        store.jobs.cancel(JOB_AFR_RESYNC)
        pausedByAfrResync = false
        val liveState = store.slotState0Internal() ?: return
        if (store.playbackEngine.hasSlot(0) && store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen && liveState.channelId.isNotEmpty()) {
            resumeAfterAfrResync(liveState)
        }
    }

    /** The hold is short, so live keeps its buffer. A jump to the live edge could reopen the stream. */
    private fun resumeAfterAfrResync(slot: PlayerSlotState) {
        val handle = store.slot0HandleInternal()
        val buffered = !slot.isConnecting &&
            (slot.status == SlotPlaybackStatus.READY || slot.status == SlotPlaybackStatus.BUFFERING)
        if (slot.isLive && buffered && isHostForeground && handle.ownsCapacityLease()) {
            handle.play()
        } else {
            store.resumeSinglePlayerIfPaused()
        }
    }

    fun applyAfrResyncPause(delayMs: Int) {
        val waitMs = delayMs.coerceIn(0, 3000).toLong()
        if (waitMs <= 0L) return
        val state0 = store.slotState0Internal() ?: return
        if (!store.playbackEngine.hasSlot(0)) return
        val expectedGen = state0.prepGen
        val expectedCh = state0.channelId
        if ((!state0.playWhenReady && !pausedByAfrResync) || (store.uiStateHolder.value.singlePlayer.isPaused && !pausedByAfrResync)) return
        store.jobs.cancel(JOB_AFR_RESYNC)
        pausedByAfrResync = true
        if (state0.playWhenReady) {
            store.slot0HandleInternal().pause()
        }
        store.jobs.launchKeyed(store.parentScope, JOB_AFR_RESYNC) {
            delay(waitMs)
            if (!pausedByAfrResync) return@launchKeyed
            pausedByAfrResync = false
            val liveState = store.slotState0Internal() ?: return@launchKeyed
            if (store.playbackEngine.hasSlot(0) &&
                liveState.prepGen == expectedGen &&
                liveState.channelId == expectedCh &&
                store.uiStateHolder.value.singlePlayer.isSinglePlayerOpen
            ) {
                resumeAfterAfrResync(liveState)
            }
        }
    }

    fun onForegroundStart() {
        isHostForeground = true
        backgroundedSinceLaunch = false
        savedRecordingPipActive = false
        savedRecordingPipGeneration = 0L
        savedRecordingPausedByBackgroundStop = false
        activeSinglePlayerPipToken = 0L
        store.prefs.edit(commit = false) { putBoolean(StoreBootstrapCoordinator.PREF_DB_CLEAN_SHUTDOWN, false) }
        activeBgHandoffAttemptId = 0L
        val effectiveLang = store.localeHost.readEffectiveLanguageTag()
        val langChanged = effectiveLang != store.uiStateHolder.value.appLanguageTag
        store.uiStateHolder.update { cur ->
            if (!cur.isHostForeground || langChanged) {
                cur.copy(isHostForeground = true, appLanguageTag = effectiveLang)
            } else {
                cur
            }
        }
        store.lan.setDefaultLanguage(effectiveLang.ifEmpty { store.localeHost.activeLocaleTag() })
        if (isGatedByCustomSeedBootstrap()) {
            deferredForegroundStartPending = true
            if (langChanged) deferredLangSyncStatusUpdate = true
            return
        }
        deferredForegroundStartPending = false
        val shouldRefreshLangSyncStatus = langChanged || deferredLangSyncStatusUpdate
        deferredLangSyncStatusUpdate = false
        val mods = store.uiStateHolder.value.enabledModules
        if (mods.iptvLive) {
            store.sync.startDispatcharrWatcherIfNeeded()
            store.epgGuide.rebuildEpgAndSportsIndex(fromForeground = true)
            store.reminders.syncForegroundReminderHandler()
        }
        if (mods.plex) {
            store.plexController.onForeground()
        }
        store.jellyfin.flushOfflineProgress()
        store.jellyfinLiveTuner.closeLeftovers()
        val wasBgAudio = backgroundLiveAudioActive
        backgroundLiveAudioActive = false
        store.singlePlayback.backgroundLiveAudioReloadCount = 0
        if (store.singlePlayback.waitingForConnectivitySlot0 && store.sync.isNetworkOnline()) {
            store.singlePlayback.recovery.onConnectivityRestored()
        }
        if (shouldRefreshLangSyncStatus && !store.uiStateHolder.value.isSyncing) {
            val cur = store.uiStateHolder.value
            store.sync.publishSyncStatusText(store.sync.computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size))
        }
        if (mods.effectiveDvr) {
            store.jobs.launchTracked(store.parentScope) { store.storePlatform.reconcileAlarmsAndRecordings() }
        } else if (mods.iptvLive) {
            store.jobs.launchTracked(store.parentScope) { store.storePlatform.reconcileReminderAlarms() }
        }
        val st = store.uiStateHolder.value
        store.sports.setSportsForeground(mods.effectiveSports && !st.isInPictureInPictureMode)
        if (mods.iptvLive && !st.isInPictureInPictureMode) store.reminders.startReminderWatcher()
        val sp = st.singlePlayer
        if (mods.jellyfin && sp.isSinglePlayerOpen && !pausedByBackgroundStop && !st.cast.isConnectingOrConnected) {
            (store.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)?.let(store.jellyfin::startJellyfinProgressHeartbeat)
        }
        var ranDeepLinkCheck = false
        if (sp.isSinglePlayerOpen && wasBgAudio) {
            if (!sp.isLiveStream) store.singlePlayback.startWatchProgressTracker()
        } else if (sp.isSinglePlayerOpen && pausedByBackgroundStop) {
            pausedByBackgroundStop = false
            val resumeJf = (store.activeTarget as? ActivePlaybackTarget.JellyfinItemTarget)?.takeIf { mods.jellyfin && !st.cast.isConnectingOrConnected }
            val resumePlex = (store.activeTarget as? ActivePlaybackTarget.PlexItemTarget)?.takeIf { mods.plex && !st.cast.isConnectingOrConnected }
            if (resumeJf != null) {
                val resumePos = store.jellyfin.jellyfinBackgroundResumePosMs.takeIf { it > 0L }
                    ?: resumeJf.item.resumePositionMs.takeIf { it > 0L }
                    ?: PlaybackConstants.TIME_UNSET
                store.jellyfin.jellyfinBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                store.openJellyfinPlayback(
                    item = resumeJf.item,
                    nextEpisode = resumeJf.nextEpisode,
                    episodeQueue = resumeJf.episodeQueue,
                    startOver = false,
                    forceTranscode = resumeJf.usingTranscode,
                    overrideStartPositionMs = resumePos,
                )
            } else if (resumePlex != null) {
                val resumePos = store.plexController.plexBackgroundResumePosMs.takeIf { it > 0L }
                    ?: resumePlex.item.viewOffsetMs.takeIf { it > 0L }
                    ?: PlaybackConstants.TIME_UNSET
                store.plexController.plexBackgroundResumePosMs = PlaybackConstants.TIME_UNSET
                store.openPlexPlayback(
                    item = resumePlex.item,
                    nextEpisode = resumePlex.nextEpisode,
                    episodeQueue = resumePlex.episodeQueue,
                    startOver = false,
                    modeOverride = resumePlex.plan.playbackMode,
                    overrideStartPositionMs = resumePos,
                )
            } else {
                store.resumeSinglePlayerIfPaused()
                if (!sp.isLiveStream) store.singlePlayback.startWatchProgressTracker()
            }
        } else if (st.cast.isConnectingOrConnected) {
            backgroundGuidePreviewChannelId = null
        } else if (mods.iptvLive && st.activeSection == NavSection.MULTI_VIEW && st.multiView.tileChannels.isNotEmpty()) {
            store.assignMultiViewChannels(st.multiView.tileChannels)
        } else if (mods.iptvLive && st.activeSection.supportsLiveChannelPreview && st.previewInGuide && backgroundGuidePreviewChannelId != null) {
            val prevId = backgroundGuidePreviewChannelId
            backgroundGuidePreviewChannelId = null
            val ch = prevId?.let { store.catalogProjection.enabledChannel(it, st) }
            if (ch != null) store.previewChannelInGuide(ch)
        } else {
            backgroundGuidePreviewChannelId = null
            ranDeepLinkCheck = true
            val consumedDeepLink = store.deepLinks.maybeExecutePendingDeepLink()
            if (mods.iptvLive && !consumedDeepLink && store.deepLinks.pendingDeepLink == null) {
                store.deepLinks.maybeAutoResumeLastChannel(st.visibleChannels)
            }
        }
        if (!ranDeepLinkCheck) {
            store.deepLinks.maybeExecutePendingDeepLink()
        }
    }

    fun onBackgroundStop(
        keepLiveAudioAlive: Boolean = false,
        bgHandoffAttemptId: Long = 0L,
        keepPictureInPicture: Boolean = false,
    ) {
        store.parentalSession.parentSession++
        isHostForeground = false
        store.deepLinks.cancelCatchupLookup()
        store.jobs.cancel(JOB_CONTINUE_WATCHING_CATCHUP)
        backgroundedSinceLaunch = true
        store.prefs.edit(commit = false) { putBoolean(StoreBootstrapCoordinator.PREF_DB_CLEAN_SHUTDOWN, true) }
        deferredForegroundStartPending = false
        store.uiStateHolder.update { cur -> if (cur.isHostForeground) cur.copy(isHostForeground = false) else cur }
        store.sync.stopDispatcharrWatcher()
        store.reminders.syncForegroundReminderHandler()
        store.singlePlayback.persistActiveNonLiveProgress(includeJellyfin = store.uiStateHolder.value.cast.isConnected)
        store.catalogProjection.flushDeferredTvHomeWatchNextSync()
        val bgPosMs = store.singlePlayback.confirmedSlot0PositionMs()?.takeIf { it >= 0L }
        if (store.activeTarget is ActivePlaybackTarget.JellyfinItemTarget && bgPosMs != null && bgPosMs > 0L) {
            store.jellyfin.jellyfinBackgroundResumePosMs = bgPosMs
        }
        if (store.activeTarget is ActivePlaybackTarget.PlexItemTarget && bgPosMs != null && bgPosMs > 0L) {
            store.plexController.plexBackgroundResumePosMs = store.playerTitlePosition(bgPosMs)
        }
        // A surviving PiP slot still owns its chapters, skip markers and seek thumbnails.
        store.jellyfin.cancelPlanOnly()
        store.plexController.cancelPendingPlaybackPlan()
        // Relock parental/Kids sessions before checking whether PiP or background audio may stay active.
        if (store.uiStateHolder.value.parent.unlocked) {
            store.lockParentalControls(preserveAllowedPlayback = keepPictureInPicture || keepLiveAudioAlive)
        } else {
            store.lockKidsSettings()
        }
        store.sync.flushRecentsCacheSave()
        val preState = store.uiStateHolder.value
        val canKeepPip = keepPictureInPicture &&
            preState.singlePlayer.isSinglePlayerOpen &&
            !preState.isTvDevice &&
            store.canEnterPictureInPicture()
        if (!canKeepPip) {
            store.jellyfin.clearMediaSegments()
            store.singlePlayback.stopActiveJellyfinSessionIfNeeded(
                target = if (!preState.cast.isConnected) store.activeTarget else null,
                posMs = bgPosMs,
                isPaused = true,
            )
            store.singlePlayback.stopActivePlexSessionIfNeeded(
                target = if (!preState.cast.isConnected) store.activeTarget else null,
                posMs = bgPosMs,
            )
            store.jobs.cancel(JOB_WATCH_PROGRESS)
        }
        store.jobs.cancel(ParentalSessionCoordinator.JOB_EPG_RELOAD)
        store.sports.setSportsForeground(false)
        store.reminders.stopWatcher()
        store.dismissReminderBanner(acknowledge = false)
        store.lan.stopLanOnboarding()
        val wasRecovering = store.jobs.isActive(SettingsCoordinator.JOB_ERROR_RECOVERY)
        store.singlePlayback.cancelSlot0Recovery()
        store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
        val wasAfrPaused = pausedByAfrResync
        pausedByAfrResync = false
        store.jobs.cancel(JOB_AFR_RESYNC)
        val state = store.uiStateHolder.value
        if (state.singlePlayer.isSinglePlayerOpen) {
            savedRecordingPipActive = false
            savedRecordingPipGeneration = 0L
            savedRecordingPausedByBackgroundStop = false
            val canKeepBgAudio = keepLiveAudioAlive &&
                !state.isTvDevice &&
                state.bgAudioEnabled &&
                SinglePlaybackCoordinator.permitsUnattendedAudio(state) &&
                state.singlePlayer.isLiveStream &&
                !state.singlePlayer.isPaused &&
                store.canEnterPictureInPicture()
            if (canKeepPip || canKeepBgAudio) {
                if (canKeepPip) {
                    activeSinglePlayerPipToken = pipPlaybackGeneration.takeIf { it != 0L }
                        ?: nextPipOwnerToken.incrementAndGet().also { _pipPlaybackGeneration.set(it) }
                } else {
                    activeSinglePlayerPipToken = 0L
                }
                activeBgHandoffAttemptId = if (canKeepBgAudio) bgHandoffAttemptId else 0L
                backgroundLiveAudioActive = canKeepBgAudio
                pausedByBackgroundStop = false
                if (wasAfrPaused && store.playbackEngine.hasSlot(0)) {
                    store.slot0HandleInternal().play()
                }
            } else {
                store.singlePlayback.recordLiveHandoffIfEligible(state, (store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel)
                activeBgHandoffAttemptId = 0L
                suspendSlot0ForBackgroundStop(state, wasRecovering = wasRecovering, wasAfrPaused = wasAfrPaused)
            }
            store.multiView.releaseMultiViewSlotsOnly()
        } else {
            activeBgHandoffAttemptId = 0L
            backgroundLiveAudioActive = false
            store.playbackServiceHook.stop()
            backgroundGuidePreviewChannelId = state.guidePreviewChannelId
            store.stopGuidePreview()
            store.multiView.releaseMultiViewSlotsOnly()
            // M173 / U02: Preserve eligible saved-recording PiP across background entry;
            // pause immediately for non-PiP backgrounding or disallowed handoff.
            if (savedRecordingOpen) {
                val canKeepSavedRecordingPip = keepPictureInPicture &&
                    !state.isTvDevice &&
                    !state.cast.isConnectingOrConnected &&
                    state.enabledModules.effectiveDvr &&
                    ParentalGate.allowsExternalHandoff(state.effectiveParentRules)
                if (canKeepSavedRecordingPip) {
                    val token = activePipOwnerToken.takeIf { it != 0L } ?: beginSavedRecordingSession()
                    savedRecordingPipActive = true
                    savedRecordingPipGeneration = token
                    savedRecordingPausedByBackgroundStop = false
                } else {
                    savedRecordingPipActive = false
                    savedRecordingPipGeneration = 0L
                    savedRecordingPausedByBackgroundStop = true
                    if (store.playbackEngine.hasSlot(0)) {
                        store.slot0HandleInternal().pause()
                    }
                }
            } else {
                savedRecordingPipActive = false
                savedRecordingPipGeneration = 0L
                savedRecordingPausedByBackgroundStop = false
                store.playbackEngine.releaseAll()
            }
        }
    }

    fun setHostWindowHidden(hidden: Boolean, playbackVisibleElsewhere: Boolean = false) {
        val effectivelyHidden = hidden && !playbackVisibleElsewhere
        // Pop-outs show video but never render the primary window's reminder banner.
        val reminderVisibilityChanged = reminderWindowHidden != hidden
        reminderWindowHidden = hidden
        if (hostWindowHidden == effectivelyHidden) {
            if (reminderVisibilityChanged) store.reminders.syncForegroundReminderHandler()
            return
        }
        hostWindowHidden = effectivelyHidden
        store.uiStateHolder.update { cur ->
            val nextVisible = !effectivelyHidden
            if (cur.isHostWindowVisible == nextVisible) cur else cur.copy(isHostWindowVisible = nextVisible)
        }
        store.reminders.syncForegroundReminderHandler()
        if (isHostForeground) {
            if (effectivelyHidden) {
                store.jobs.cancel(ParentalSessionCoordinator.JOB_EPG_RELOAD)
                store.sync.stopDispatcharrWatcher()
                store.sports.setSportsForeground(false)
            } else {
                val mods = store.uiStateHolder.value.enabledModules
                if (mods.iptvLive) {
                    store.sync.startDispatcharrWatcherIfNeeded()
                    store.epgGuide.rebuildEpgAndSportsIndex(fromForeground = true)
                }
                if (mods.effectiveSports) store.sports.setSportsForeground(true)
            }
        }
    }

    fun onHostWindowHiddenToTray(playbackVisibleElsewhere: Boolean = false): Boolean {
        val keepLiveAudio = !playbackVisibleElsewhere && store.shouldContinueBackgroundLiveAudio()
        hostWindowTrayHidden = true
        setHostWindowHidden(true, playbackVisibleElsewhere = playbackVisibleElsewhere)
        store.stopGuidePreview()
        if (store.uiStateHolder.value.parent.unlocked) {
            store.lockParentalControls(preserveAllowedPlayback = playbackVisibleElsewhere)
        } else {
            store.lockKidsSettings()
        }
        if (playbackVisibleElsewhere) {
            // M111: Reassign released Multi-View tiles when popping out while hidden to the tray.
            if (multiViewReleasedByTrayHide) {
                multiViewReleasedByTrayHide = false
                val st = store.uiStateHolder.value
                if (isHostForeground && st.enabledModules.iptvLive &&
                    st.activeSection == NavSection.MULTI_VIEW &&
                    st.multiView.tileChannels.isNotEmpty()
                ) {
                    store.assignMultiViewChannels(st.multiView.tileChannels)
                }
            }
            return false
        }
        val st = store.uiStateHolder.value
        if (st.cast.isConnectingOrConnected) return false
        if (st.singlePlayer.isSinglePlayerOpen) {
            if (keepLiveAudio) return true
            if (st.singlePlayer.isLiveStream) {
                val wasRecovering = store.jobs.isActive(SettingsCoordinator.JOB_ERROR_RECOVERY)
                store.singlePlayback.cancelSlot0Recovery()
                store.jobs.cancel(SettingsCoordinator.JOB_ZAP_DEBOUNCE)
                val wasAfrPaused = pausedByAfrResync
                pausedByAfrResync = false
                store.jobs.cancel(JOB_AFR_RESYNC)
                store.singlePlayback.recordLiveHandoffIfEligible(st, (store.activeTarget as? ActivePlaybackTarget.LiveChannel)?.channel)
                suspendSlot0ForBackgroundStop(st, wasRecovering = wasRecovering, wasAfrPaused = wasAfrPaused)
            } else {
                val state0 = store.slotState0Internal()
                val wasPlaying = store.playbackEngine.hasSlot(0) && state0 != null &&
                    (state0.playWhenReady || pausedByAfrResync) && state0.status != SlotPlaybackStatus.ENDED
                store.pauseSinglePlayerIfPlaying()
                pausedByBackgroundStop = wasPlaying
            }
            return false
        }
        if (st.enabledModules.iptvLive && st.activeSection == NavSection.MULTI_VIEW && st.multiView.tileChannels.isNotEmpty()) {
            store.multiView.releaseMultiViewSlotsOnly()
            multiViewReleasedByTrayHide = true
        }
        return false
    }

    fun onHostWindowShownFromTray() {
        if (!hostWindowTrayHidden) return
        hostWindowTrayHidden = false
        setHostWindowHidden(false)
        val mvReleased = multiViewReleasedByTrayHide
        multiViewReleasedByTrayHide = false
        if (!isHostForeground) return
        val st = store.uiStateHolder.value
        if (st.singlePlayer.isSinglePlayerOpen) {
            if (pausedByBackgroundStop && !st.cast.isConnectingOrConnected) store.resumeSinglePlayerIfPaused()
        } else if (mvReleased && st.enabledModules.iptvLive && st.activeSection == NavSection.MULTI_VIEW &&
            st.multiView.tileChannels.isNotEmpty()
        ) {
            store.assignMultiViewChannels(st.multiView.tileChannels)
        } else if (autoResumeDeferredByTrayHide && st.enabledModules.iptvLive && store.deepLinks.pendingDeepLink == null) {
            autoResumeDeferredByTrayHide = false
            store.deepLinks.maybeAutoResumeLastChannel(st.visibleChannels)
        }
    }

    suspend fun runInProcessPeriodicRefresh(allowWhileBusy: Boolean): PeriodicRefreshOutcome {
        if (isGatedByCustomSeedBootstrap()) return PeriodicRefreshOutcome.DISABLED
        return store.sync.runPeriodicRefresh(allowWhileBusy)
    }

    /**
     * H40 / U02: Suspends slot 0 when iOS/iPadOS Picture-in-Picture closes or fails while the app is still
     * backgrounded, unless live background audio is explicitly allowed.
     *
     * [generation] carries the opaque `pipOwnerToken` allocated by [beginSavedRecordingSession] /
     * [currentSavedRecordingPipToken] (or `null` for legacy callers). Stale tokens from an older session
     * or unrelated native slot open counters are ignored completely without pausing the active session
     * or bumping [backgroundPipEndedRevision].
     */
    fun onPictureInPictureStoppedWhileBackgrounded(generation: Long? = null) {
        if (isHostForeground || backgroundLiveAudioActive) return
        val state = store.uiStateHolder.value
        if (!state.singlePlayer.isSinglePlayerOpen) {
            if (!savedRecordingOpen) return
            val expectedToken = activePipOwnerToken
            if (expectedToken == 0L) return
            if (generation != null && (generation == 0L || generation != expectedToken)) return
            val alreadyPaused = savedRecordingPausedByBackgroundStop
            savedRecordingPipActive = false
            savedRecordingPipGeneration = 0L
            if (alreadyPaused) return
            savedRecordingPausedByBackgroundStop = true
            if (store.playbackEngine.hasSlot(0)) {
                store.slot0HandleInternal().pause()
            }
            val nextRev = _backgroundPipEndedRevision.value + 1
            _backgroundPipEndedRevision.value = nextRev
            store.uiStateHolder.update { cur ->
                if (cur.backgroundPipEndedRevision == nextRev) cur else cur.copy(backgroundPipEndedRevision = nextRev)
            }
            onSavedRecordingBackgroundPipEnded?.invoke()
            return
        }
        if (generation != null) {
            val activeSpToken = activeSinglePlayerPipToken.takeIf { it != 0L } ?: pipPlaybackGeneration
            if (generation == 0L || generation != activeSpToken) return
        }
        activeSinglePlayerPipToken = 0L
        val canKeepBgAudio = !state.isTvDevice &&
            state.bgAudioEnabled &&
            SinglePlaybackCoordinator.permitsUnattendedAudio(state) &&
            state.singlePlayer.isLiveStream &&
            !state.singlePlayer.isPaused &&
            store.canEnterPictureInPicture()
        if (canKeepBgAudio) {
            backgroundLiveAudioActive = true
            pausedByBackgroundStop = false
            return
        }
        store.singlePlayback.persistActiveNonLiveProgress(includeJellyfin = state.cast.isConnected)
        val bgPosMs = store.singlePlayback.confirmedSlot0PositionMs()?.takeIf { it >= 0L }
        if (store.activeTarget is ActivePlaybackTarget.JellyfinItemTarget && bgPosMs != null && bgPosMs > 0L) {
            store.jellyfin.jellyfinBackgroundResumePosMs = bgPosMs
        }
        if (store.activeTarget is ActivePlaybackTarget.PlexItemTarget && bgPosMs != null && bgPosMs > 0L) {
            store.plexController.plexBackgroundResumePosMs = store.playerTitlePosition(bgPosMs)
        }
        store.singlePlayback.stopActiveJellyfinSessionIfNeeded(
            target = if (!state.cast.isConnected) store.activeTarget else null,
            posMs = bgPosMs,
            isPaused = true,
        )
        store.singlePlayback.stopActivePlexSessionIfNeeded(
            target = if (!state.cast.isConnected) store.activeTarget else null,
            posMs = bgPosMs,
        )
        store.jobs.cancel(JOB_WATCH_PROGRESS)
        suspendSlot0ForBackgroundStop(state, wasRecovering = false, wasAfrPaused = false)
    }

    fun onBackgroundFgsPromotionFailed(failedAttemptId: Long) {
        if (!BackgroundAudioPolicy.shouldFallbackOnPromotionFailure(
                failedAttemptId = failedAttemptId,
                activeAttemptId = activeBgHandoffAttemptId,
                isHostForeground = isHostForeground,
                backgroundLiveAudioActive = backgroundLiveAudioActive,
            )
        ) {
            return
        }
        activeBgHandoffAttemptId = 0L
        suspendSlot0ForBackgroundStop(store.uiStateHolder.value, wasRecovering = false, wasAfrPaused = false)
    }

    private fun suspendSlot0ForBackgroundStop(
        state: MainUiState,
        wasRecovering: Boolean,
        wasAfrPaused: Boolean,
    ) {
        val hadPendingOpen = store.jobs.isActive(JOB_OPEN_SLOT0)
        store.singlePlayback.cancelPendingSlot0Open()
        backgroundLiveAudioActive = false
        store.playbackServiceHook.stop()
        val state0 = store.slotState0Internal()
        val hasSlot0 = store.playbackEngine.hasSlot(0)
        if (hasSlot0 && state0 != null) {
            val wantsResume = state0.playWhenReady || wasAfrPaused || (hadPendingOpen && !state.singlePlayer.isPaused)
            pausedByBackgroundStop = wantsResume &&
                (state.singlePlayer.errorMessage == null || wasRecovering) &&
                (state0.status != SlotPlaybackStatus.ENDED || wasRecovering || hadPendingOpen)
            store.slot0HandleInternal().stop(clearItems = false)
        } else if (hadPendingOpen) {
            pausedByBackgroundStop = state.singlePlayer.errorMessage == null || wasRecovering
            if (hasSlot0) store.slot0HandleInternal().stop(clearItems = false)
        } else {
            pausedByBackgroundStop = false
        }
    }

    suspend fun flushShutdownStopReports(timeoutMs: Long = 1_500L) {
        val isCasting = store.uiStateHolder.value.cast.isConnected
        val target = store.activeTarget
        val posMs = store.singlePlayback.confirmedSlot0PositionMs()
        withTimeoutOrNull(timeoutMs.coerceAtLeast(100L)) {
            coroutineScope {
                val jfJob = async {
                    runSuspendCatching {
                        store.jellyfin.flushActiveSessionStops(
                            isCasting = isCasting,
                            activeTarget = target,
                            slot0PositionMs = posMs,
                        )
                    }
                }
                val pxJob = async {
                    runSuspendCatching {
                        // Pass raw slot-0 offset; PlexTimelineAndOutboxDelegate.prepareShutdownStopSnapshot applies partSpan.titleTime() once.
                        store.plexController.flushActiveSessionStops(
                            isCasting = isCasting,
                            activeTarget = target,
                            slot0PositionMs = posMs,
                        )
                    }
                }
                store.jellyfinLiveTuner.closeAll().join()
                jfJob.await()
                pxJob.await()
            }
        }
    }

    fun onCleared() {
        runCatching {
            store.prefs.edit(commit = true) {
                putBoolean(StoreBootstrapCoordinator.PREF_DB_CLEAN_SHUTDOWN, true)
            }
        }
        val posMs = store.singlePlayback.confirmedSlot0PositionMs()
        store.jellyfin.onCleared(
            isCasting = store.uiStateHolder.value.cast.isConnected,
            activeTarget = store.activeTarget,
            slot0PositionMs = posMs,
        )
        // Pass raw slot-0 offset; PlexTimelineAndOutboxDelegate.prepareShutdownStopSnapshot applies partSpan.titleTime() once.
        store.plexController.onCleared(
            isCasting = store.uiStateHolder.value.cast.isConnected,
            activeTarget = store.activeTarget,
            slot0PositionMs = posMs,
        )
        store.reminders.onCleared()
        store.cancelPendingPlexDownloadResolveJobsInternal()
        // P1-20: cancel all tracked & keyed jobs (including watchRecordingJob + previously untracked launches) and clear diagnostics.
        store.jobs.cancelAll()
        store.diagnostics.clear()
        store.uxPersonalization.onCleared()
        store.localMediaController.onCleared()
        store.vodDownloadController.onCleared()
        store.userSync.onCleared()
        store.profileController.onCleared()
        store.multiView.onCleared()
        store.vod.onCleared()
        store.sync.onCleared()
        store.dvr.onCleared()
        store.sports.onCleared()
        store.toasts.onCleared()
        store.singlePlayback.cancelPendingSlot0Open()
        store.castBridge.onCleared()
        activeBgHandoffAttemptId = 0L
        store.playbackServiceHook.setOnStartPromotionFailedListener(null)
        pausedByAfrResync = false
        pausedByBackgroundStop = false
        backgroundLiveAudioActive = false
        savedRecordingOpenBacking = false
        activePipOwnerToken = 0L
        activeSinglePlayerPipToken = 0L
        savedRecordingPipActive = false
        savedRecordingPipGeneration = 0L
        savedRecordingPausedByBackgroundStop = false
        onSavedRecordingBackgroundPipEnded = null
        store.singlePlayback.promotedMultiViewSnapshot = null
        store.singlePlayback.resetSessionTrackAndUpNextState()
        store.singlePlayback.activePlaybackOwnerProfileId = null
        store.singlePlayback.activeCastOwnerProfileId = null
        store.playbackServiceHook.stop()
        store.lan.onCleared()
        store.playbackEngine.removeListener(store.singlePlayback.engineListener)
        store.playbackEngine.releaseAll()
        store.jellyfinLiveTuner.shutdown()
        // P2-05: flush any asynchronous preference/stats writers before exit.
        store.storePlatform.flushPlatformStores()
    }

    companion object {
        internal const val JOB_SLEEP_TIMER = "sleep_timer"
        internal const val JOB_AFR_RESYNC = "afr_resync"
        internal const val JOB_WATCH_PROGRESS = "watch_progress"
        internal const val JOB_WATCH_RECORDING = "watch_recording"
        internal const val JOB_SLOT_OBSERVER = "slot_observer"
        internal const val JOB_BACKGROUND_INIT = "background_init"
        internal const val JOB_UP_NEXT = "up_next_countdown"
        internal const val JOB_OPEN_SLOT0 = "open_slot0"
        internal const val JOB_CONTINUE_WATCHING_CATCHUP = "continue_watching_catchup"
    }
}
