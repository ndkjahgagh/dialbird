package com.dialbird.app.windows.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.i18n.DesktopAppLocale
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.DialbirdPalette
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.resolveDialbirdPalette
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.sun.jna.Platform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.AWTEvent
import java.awt.Desktop
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.Toolkit
import java.awt.Window
import java.awt.desktop.AppReopenedListener
import java.awt.desktop.QuitResponse
import java.awt.event.AWTEventListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowStateListener
import java.beans.PropertyChangeListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger
import javax.swing.SwingUtilities

internal data class DesktopOsPreferences(
    val activePalette: DialbirdPalette,
    val activeLocale: Locale,
    val motionEnabled: Boolean,
    val minuteClockEpochMs: Long,
)

@Composable
internal fun DesktopPlaybackEffects(
    powerInhibitor: DesktopPowerInhibitor,
    displayActive: Boolean,
    systemActive: Boolean,
    dispatchMediaKey: (Int) -> Boolean,
    holdMediaKeys: Boolean,
) {
    LaunchedEffect(powerInhibitor, displayActive, systemActive) {
        powerInhibitor.updatePlaybackActive(displayActive, systemActive)
        // A platform helper can exit even while playback state stays constant.
        while (displayActive || systemActive) {
            delay(15_000)
            powerInhibitor.updatePlaybackActive(displayActive, systemActive)
        }
    }
    val keys = remember(dispatchMediaKey) {
        DesktopGlobalMediaKeys.createForCurrentOs { key -> dispatchMediaKey(key) }
    }
    DisposableEffect(keys) {
        onDispose { keys.close() }
    }
    LaunchedEffect(keys, holdMediaKeys) {
        withContext(Dispatchers.IO) { keys.setActive(holdMediaKeys) }
    }
}

/** M176: Route macOS Cmd+Q through ordered shutdown and Dock click reopen through raiseMainWindowOnEdt. */
@Composable
internal fun DesktopMacAppHandlersEffect(
    shuttingDown: AtomicBoolean,
    pendingQuitResponse: AtomicReference<QuitResponse?>,
    onRaiseMainWindow: () -> Unit,
    onShutdownUiKeepDvrActive: () -> Unit,
) {
    val latestRaise by rememberUpdatedState(onRaiseMainWindow)
    val latestShutdown by rememberUpdatedState(onShutdownUiKeepDvrActive)
    DisposableEffect(Unit) {
        if (!Desktop.isDesktopSupported()) {
            onDispose { }
        } else {
            val desktop = Desktop.getDesktop()
            val installedQuit = runCatching {
                if (desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
                    desktop.setQuitHandler { _, response ->
                        pendingQuitResponse.set(response)
                        if (!shuttingDown.get()) {
                            SwingUtilities.invokeLater { latestShutdown() }
                        }
                    }
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            val reopenListener = AppReopenedListener { latestRaise() }
            val installedReopen = runCatching {
                if (desktop.isSupported(Desktop.Action.APP_EVENT_REOPENED)) {
                    desktop.addAppEventListener(reopenListener)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            onDispose {
                if (installedQuit) runCatching { desktop.setQuitHandler(null) }
                if (installedReopen) runCatching { desktop.removeAppEventListener(reopenListener) }
            }
        }
    }
}

@Composable
internal fun rememberDesktopSystemMediaControlsActiveProvider(
    store: DialbirdStore,
    rawPlaybackEngine: LibMpvPlaybackEngine,
    mediaInput: DesktopMediaInput,
    primaryWindow: Window?,
    uiState: MainUiState,
    slot0ActivelyPlaying: Boolean,
    sessionLocked: Boolean,
    onRaiseMainWindow: () -> Unit,
): () -> Boolean {
    val latestRaise by rememberUpdatedState(onRaiseMainWindow)
    val systemMediaControls = remember {
        WindowsSystemMediaControls(
            backendFactory = {
                WindowsSystemMediaControls.defaultBackendForCurrentOs {
                    mediaInput.submitRaise { latestRaise() }
                }
            },
            onButton = { button ->
                mediaInput.submit {
                    val slot0PlayingNow = DesktopGlobalMediaKeys.isSlotActivelyPlaying(
                        rawPlaybackEngine.slots.value[0],
                        store.uiState.value.singlePlayer.isPaused,
                    )
                    WindowsSystemMediaControls.dispatch(
                        store,
                        button,
                        isPlaying = slot0PlayingNow,
                        allowStart = DesktopGlobalMediaKeys.allowsStartFromMediaButton(
                            windowVisible = mediaInput.isWindowVisibleAndUnminimized,
                            isActivelyPlaying = slot0PlayingNow,
                        ),
                    )
                }
            },
        )
    }
    DisposableEffect(systemMediaControls) {
        onDispose { systemMediaControls.close() }
    }
    val mediaSessionState = DesktopMainWindowPolicies.buildMediaSessionState(
        state = uiState,
        slot0ActivelyPlaying = slot0ActivelyPlaying,
        sessionLocked = sessionLocked,
    )
    val latestMediaSessionActive by rememberUpdatedState(mediaSessionState.active)
    LaunchedEffect(systemMediaControls, primaryWindow, mediaSessionState) {
        systemMediaControls.update(primaryWindow, mediaSessionState)
    }
    return remember {
        { systemMediaControls.isBackendAttached && latestMediaSessionActive }
    }
}

@Composable
internal fun DesktopDisplayAndAfrEffects(
    rawPlaybackEngine: LibMpvPlaybackEngine,
    uiBridge: WindowsPlatformUiBridge,
    afrManager: WindowsDisplayAfrManager,
    fullscreenState: DesktopFullscreenToggleState,
    primaryWindow: Window?,
    isVisible: Boolean,
    windowMinimized: Boolean,
    primaryFocused: Boolean,
    sessionLocked: Boolean,
    uiState: MainUiState,
    playbackSlots: Map<Int, PlayerSlotState>,
) {
    // M12 / P106 / P123: track monitor moves and display-configuration changes without recomposing on every drag frame.
    var displayTopologyRevision by remember { mutableIntStateOf(0) }
    DisposableEffect(primaryWindow) {
        val w = primaryWindow ?: return@DisposableEffect onDispose {}
        fun displaySignature() = runCatching {
            val gc = w.graphicsConfiguration
            val dev = gc?.device
            val dm = dev?.displayMode
            val scale = gc?.defaultTransform
            "${dev?.iDstring.orEmpty()}|${dm?.width}x${dm?.height}@${dm?.refreshRate}|${scale?.scaleX}x${scale?.scaleY}"
        }.getOrDefault("")
        var lastDisplaySig = displaySignature()
        fun maybeBumpTopology() {
            val nextSig = displaySignature()
            if (nextSig != lastDisplaySig) {
                lastDisplaySig = nextSig
                rawPlaybackEngine.displayHdrController.onDisplayTopologyChanged()
                displayTopologyRevision++
            }
        }
        val isWindows = Platform.isWindows()
        val compListener = if (isWindows) {
            object : ComponentAdapter() {
                override fun componentMoved(e: ComponentEvent?) = maybeBumpTopology()
                override fun componentResized(e: ComponentEvent?) = maybeBumpTopology()
            }
        } else {
            null
        }
        val gcListener = PropertyChangeListener { maybeBumpTopology() }
        if (compListener != null) w.addComponentListener(compListener)
        w.addPropertyChangeListener("graphicsConfiguration", gcListener)
        onDispose {
            if (compListener != null) w.removeComponentListener(compListener)
            w.removePropertyChangeListener("graphicsConfiguration", gcListener)
        }
    }

    // VP1-DSK-17: Require visible, unminimized window before holding a cinema AFR refresh rate.
    val currentAfrRequest by rememberUpdatedState(
        WindowsDisplayAfrManager.AfrUpdateRequest(
            afrMode = uiState.afrMode,
            afrScope = uiState.afrScope,
            videoActive = DesktopMainWindowPolicies.isAfrVideoActive(
                windowVisible = isVisible,
                windowMinimized = windowMinimized,
                state = uiState,
                isFullscreen = fullscreenState.isFullscreen,
                windowFocused = primaryFocused && !sessionLocked,
            ),
            isLiveStream = uiState.singlePlayer.isLiveStream,
            videoFpsFloat = DesktopMainWindowPolicies.quantizeAfrFps(
                playbackSlots[0]?.videoFpsFloat?.takeIf { it > 1f }
                    ?: uiState.singlePlayer.decodedFpsFloat,
            ),
            isMultiView = uiState.activeSection == NavSection.MULTI_VIEW && !uiState.singlePlayer.isSinglePlayerOpen,
            isCasting = uiState.cast.isConnected,
            holdTransition = uiState.activeSection == NavSection.SETTINGS ||
                uiState.showOnboardingOverlay ||
                uiState.showProfilePicker ||
                uiState.showCastCredentialWarning ||
                uiState.lanSetup.isActive ||
                uiState.activeReminderBanner != null ||
                uiState.catchupDiagnostics.isLoading ||
                uiState.catchupDiagnostics.report != null,
            window = primaryWindow,
            displayTopologyRevision = displayTopologyRevision,
        ),
    )
    DisposableEffect(uiBridge, fullscreenState) {
        // The AFR collector below releases the display immediately when fullscreen ends.
        uiBridge.onExternalPlayerStarted = fullscreenState::exitFullscreen
        onDispose { uiBridge.onExternalPlayerStarted = null }
    }
    val afrSwitchDelay by rememberUpdatedState(uiState.afrSwitchDelayMs)
    LaunchedEffect(afrManager) {
        snapshotFlow { currentAfrRequest to afrSwitchDelay }
            .distinctUntilChanged()
            .collectLatest { (req, delayMs) ->
                if (req.videoActive && !req.holdTransition && req.videoFpsFloat > 1f &&
                    req.afrMode != AfrMode.OFF
                ) delay(delayMs.coerceAtLeast(0).toLong())
                afrManager.updateForPlaybackAsync(req)
            }
    }
}

@Composable
internal fun DesktopWindowBoundsAndTaskbarEffects(
    prefs: PreferencesStore,
    windowState: WindowState,
    playbackEngine: DesktopPlaybackEngine,
    mediaAndTaskbarBridge: WindowsMediaAndTaskbarBridge,
    primaryWindow: Window?,
    isVisible: Boolean,
    uiState: MainUiState,
    playbackSlots: Map<Int, PlayerSlotState>,
) {
    // VP2-DSK-05: Only run the 1s ITaskbarList3 shell progress loop on Windows, keyed on minimal
    // derived state rather than the whole uiState.singlePlayer / recordings / downloads snapshots.
    val latestUiStateForTaskbar by rememberUpdatedState(uiState)
    val taskbarSinglePlayerOpen = uiState.singlePlayer.isSinglePlayerOpen
    val taskbarActiveChannelId = uiState.singlePlayer.activeChannelId
    val taskbarActiveTitle = uiState.singlePlayer.title
    val taskbarSinglePlayerPaused = uiState.singlePlayer.isPaused
    val taskbarActiveRecordingCount = uiState.recordings.count { it.status == Recording.ACTIVE }
    val taskbarActiveDownloadCount = uiState.vodDownloads.count { it.status == VodDownloadEntity.STATUS_DOWNLOADING }
    val taskbarCastConnected = uiState.cast.isConnected
    val taskbarSlot0Playing = playbackSlots[0]?.isPlaying == true
    val taskbarSlot0Buffering = playbackSlots[0]?.isBuffering == true
    LaunchedEffect(
        taskbarSinglePlayerOpen,
        taskbarActiveChannelId,
        taskbarActiveTitle,
        taskbarSinglePlayerPaused,
        taskbarActiveRecordingCount,
        taskbarActiveDownloadCount,
        taskbarCastConnected,
        uiState.vodDownloads.count { it.status == VodDownloadEntity.STATUS_PAUSED },
        isVisible,
        windowState.isMinimized,
        taskbarSlot0Playing,
        taskbarSlot0Buffering,
        primaryWindow,
    ) {
        if (!Platform.isWindows()) return@LaunchedEffect
        val win = primaryWindow
        if (!isVisible) {
            mediaAndTaskbarBridge.clearTaskbarProgress(win)
            return@LaunchedEffect
        }
        val hasPeriodicWork = taskbarSinglePlayerOpen ||
            taskbarActiveRecordingCount > 0 ||
            taskbarActiveDownloadCount > 0
        while (true) {
            val slot0 = if (playbackEngine.hasSlot(0)) playbackEngine.acquireSlot(0) else null
            val posMs = slot0?.currentPositionMs()?.takeIf { it >= 0L } ?: 0L
            val durMs = slot0?.durationMs()?.takeIf { it > 0L } ?: 0L
            mediaAndTaskbarBridge.updateFromUiState(
                window = win,
                state = latestUiStateForTaskbar,
                playbackPositionMs = posMs,
                playbackDurationMs = durMs,
            )
            if (!hasPeriodicWork) break
            delay(1_000L)
        }
    }

    @OptIn(FlowPreview::class)
    LaunchedEffect(windowState) {
        snapshotFlow {
            WindowBoundsSnapshot(
                placement = windowState.placement,
                x = (windowState.position as? WindowPosition.Absolute)?.x?.value?.toInt(),
                y = (windowState.position as? WindowPosition.Absolute)?.y?.value?.toInt(),
                w = windowState.size.width.value.toInt(),
                h = windowState.size.height.value.toInt(),
            )
        }
            .debounce(400L)
            .collect { snap ->
                if (snap.placement == WindowPlacement.Fullscreen) return@collect
                withContext(Dispatchers.IO) {
                    prefs.edit {
                        putBoolean(PREF_WIN_MAX, snap.placement == WindowPlacement.Maximized)
                        if (snap.placement == WindowPlacement.Floating && snap.w >= 480 && snap.h >= 320) {
                            putInt(PREF_WIN_W, snap.w)
                            putInt(PREF_WIN_H, snap.h)
                            if (snap.x != null && snap.y != null) {
                                putInt(PREF_WIN_X, snap.x)
                                putInt(PREF_WIN_Y, snap.y)
                            }
                        }
                    }
                }
            }
    }
}

@Composable
internal fun rememberDesktopOsPreferences(
    services: DesktopAppServices,
    uiState: MainUiState,
    isVisible: Boolean,
    windowMinimized: Boolean,
    primaryFocused: Boolean,
): DesktopOsPreferences {
    val store = services.store
    val periodicSyncScheduler = services.periodicSyncScheduler
    val activeTimeZone = remember(uiState.useDeviceLocalTimezone, uiState.manualTimezoneId, SystemTimeZoneRevision.current) {
        resolveDisplayTimeZone(uiState.useDeviceLocalTimezone, uiState.manualTimezoneId)
    }
    LaunchedEffect(store) {
        reconcileDvrOnTimeZoneChange(snapshotFlow { SystemTimeZoneRevision.current }) {
            store.storePlatform.reconcileAlarmsAndRecordings()
        }
    }
    var systemDark by remember { mutableStateOf(true) }
    var motionEnabled by remember { mutableStateOf(true) }
    var minuteClockEpochMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        var lastTickMs = System.currentTimeMillis()
        while (true) {
            val now = System.currentTimeMillis()
            if (now - lastTickMs > 3L * 60_000L || now < lastTickMs) {
                withContext(Dispatchers.IO) { DesktopTimeZoneRefresher.refresh() }
                periodicSyncScheduler.nudge()
            }
            lastTickMs = now
            minuteClockEpochMs = now
            val toNextMinute = (60_000L - (now % 60_000L)).coerceIn(1_000L, 60_000L)
            delay(toNextMinute)
        }
    }
    // VP1-DSK-12: Track OS dark mode across Windows, Linux (XDG Portal), and macOS.
    // Pause polling while hidden to tray or minimized, and re-probe immediately on restore.
    LaunchedEffect(uiState.themeMode, isVisible, windowMinimized) {
        if (uiState.themeMode != AppThemeMode.SYSTEM || !isVisible || windowMinimized) {
            return@LaunchedEffect
        }
        val pollIntervalMs = DesktopOsDarkModeMonitor.pollIntervalMs()
        while (true) {
            val latestDark = withContext(Dispatchers.IO) { DesktopOsDarkModeMonitor.isSystemDarkMode() }
            if (latestDark != systemDark) {
                systemDark = latestDark
            }
            delay(pollIntervalMs)
        }
    }
    LaunchedEffect(isVisible, windowMinimized, primaryFocused) {
        if (!isVisible || windowMinimized) return@LaunchedEffect
        val latestMotionEnabled = withContext(Dispatchers.IO) {
            DesktopReducedMotionProbe.isMotionEnabled()
        }
        if (latestMotionEnabled != motionEnabled) {
            motionEnabled = latestMotionEnabled
        }
    }
    LaunchedEffect(services.languageTagState.value) {
        withContext(Dispatchers.IO) {
            runSuspendCatching { services.strings.prewarm(services.languageTagState.value) }
            runSuspendCatching { DesktopReminderAlarms.prewarm(services.languageTagState.value) }
        }
    }
    val activePalette = remember(
        uiState.themeMode,
        systemDark,
        minuteClockEpochMs,
        activeTimeZone,
        uiState.themeLightStartMin,
        uiState.themeDarkStartMin,
    ) {
        resolveDialbirdPalette(
            mode = uiState.themeMode,
            systemDark = systemDark,
            nowMs = if (uiState.themeMode == AppThemeMode.SCHEDULED) minuteClockEpochMs else 0L,
            timeZone = activeTimeZone,
            lightStartMin = uiState.themeLightStartMin,
            darkStartMin = uiState.themeDarkStartMin,
        )
    }
    val activeLocale = remember(services.languageTagState.value) {
        DesktopAppLocale.resolve(services.languageTagState.value)
    }
    return DesktopOsPreferences(
        activePalette = activePalette,
        activeLocale = activeLocale,
        motionEnabled = motionEnabled,
        minuteClockEpochMs = minuteClockEpochMs,
    )
}

@Composable
internal fun DesktopTrayEffects(
    services: DesktopAppServices,
    mediaInput: DesktopMediaInput,
    ioScope: CoroutineScope,
    uiState: MainUiState,
    activeLocale: Locale,
    canCopyPairingSecret: Boolean,
    pairingAllowedNow: () -> Boolean,
    isVisible: Boolean,
    onSetVisible: (Boolean) -> Unit,
    onRaiseMainWindow: () -> Unit,
    onTogglePopOutMultiViewWorkspace: () -> Unit,
    onShutdownUiKeepDvrActive: () -> Unit,
    onPreferNativeHdrSurfaceChanged: (Boolean) -> Unit,
    onPairingFingerprintChanged: (String?) -> Unit,
    onShowPairingReset: () -> Unit,
    onCancelFingerprintRequest: () -> Unit,
    onSetFingerprintRequest: (Job?) -> Unit,
) {
    val store = services.store
    val trayManager = services.trayManager
    val activeCount = uiState.recordings.count { it.status == Recording.ACTIVE }
    val scheduledCount = uiState.recordings.count { it.status == Recording.SCHEDULED }

    val latestPairingAllowedNow by rememberUpdatedState(pairingAllowedNow)
    val latestRaise by rememberUpdatedState(onRaiseMainWindow)
    val latestTogglePopOut by rememberUpdatedState(onTogglePopOutMultiViewWorkspace)
    val latestShutdown by rememberUpdatedState(onShutdownUiKeepDvrActive)
    val latestPreferNativeHdr by rememberUpdatedState(onPreferNativeHdrSurfaceChanged)
    val latestFingerprintChanged by rememberUpdatedState(onPairingFingerprintChanged)
    val latestShowPairingReset by rememberUpdatedState(onShowPairingReset)
    val latestCancelFingerprint by rememberUpdatedState(onCancelFingerprintRequest)
    val latestSetFingerprint by rememberUpdatedState(onSetFingerprintRequest)

    LaunchedEffect(canCopyPairingSecret, uiState.activeProfile.id) {
        latestCancelFingerprint()
        latestFingerprintChanged(null)
    }

    // VP0-02: Gate tray pairing secret visibility AND action on !isMutationRestricted and use sensitive Win32 clipboard.
    DisposableEffect(Unit) {
        val installed = trayManager.install(
            onOpen = { latestRaise() },
            onTogglePause = { mediaInput.submit(fromTray = true) { store.togglePauseSinglePlayer() } },
            onPopOutMultiView = {
                if (mediaInput.acceptsInput(store.uiState.value)) latestTogglePopOut()
            },
            onQuit = { latestShutdown() },
            onToggleNativeHdrSurface = { enabled ->
                latestPreferNativeHdr(Platform.isWindows() && enabled)
            },
            onCopyPairingSecret = {
                val secret = services.companionPairingSecret
                if (secret != null &&
                    services.isPairingSecretCopyReady() &&
                    latestPairingAllowedNow()
                ) {
                    DesktopTrayManager.copySensitiveTextToClipboard(secret)
                    latestCancelFingerprint()
                    val profileId = store.uiState.value.activeProfile.id
                    latestSetFingerprint(
                        ioScope.launch {
                            val fingerprint = withContext(Dispatchers.IO) {
                                runSuspendCatching {
                                    val (_, chain) = PairingTls.loadOrCreateCompanionServerIdentity()
                                    PairingTls.certificateFingerprintCompact(chain.first())
                                }.getOrNull()
                            }
                            if (fingerprint != null && latestPairingAllowedNow() && store.uiState.value.activeProfile.id == profileId) {
                                latestRaise()
                                latestFingerprintChanged(fingerprint)
                            }
                        },
                    )
                }
            },
            initialLanguageTag = activeLocale.toLanguageTag(),
            copyPairingSecretVisible = canCopyPairingSecret,
            canCopyPairingSecret = {
                services.isPairingSecretCopyReady() && latestPairingAllowedNow()
            },
            onResetPairing = {
                SwingUtilities.invokeLater {
                    if (latestPairingAllowedNow()) {
                        latestCancelFingerprint()
                        latestFingerprintChanged(null)
                        latestShowPairingReset()
                        latestRaise()
                    }
                }
            },
            canResetPairing = { latestPairingAllowedNow() },
        )
        if (!installed && !isVisible) {
            onSetVisible(true)
        }
        onDispose { trayManager.uninstall() }
    }
    LaunchedEffect(activeLocale) {
        trayManager.updateLocale(activeLocale.toLanguageTag())
    }
    LaunchedEffect(activeCount, scheduledCount) {
        trayManager.updateDvrSummary(activeCount, scheduledCount)
    }
    LaunchedEffect(canCopyPairingSecret) {
        trayManager.setCopyPairingSecretVisible(canCopyPairingSecret)
    }
    LaunchedEffect(
        uiState.singlePlayer.isSinglePlayerOpen,
        uiState.singlePlayer.isPaused,
        uiState.activeSection,
        uiState.multiView.tileChannels.size,
    ) {
        trayManager.updatePlaybackAndMultiViewState(
            isPlayerOpen = uiState.singlePlayer.isSinglePlayerOpen,
            isPaused = uiState.singlePlayer.isPaused,
            hasMultiViewTiles = uiState.activeSection == NavSection.MULTI_VIEW && uiState.multiView.tileChannels.isNotEmpty(),
        )
    }
}

@Composable
internal fun DesktopWindowLifecycleAndInputEffects(
    window: ComposeWindow,
    services: DesktopAppServices,
    windowState: WindowState,
    fullscreenState: DesktopFullscreenToggleState,
    ioScope: CoroutineScope,
    desktopWindowIcons: List<Image>,
    uiState: MainUiState,
    savedRecordingPlaying: Boolean,
    isPlaybackActiveForCursor: Boolean,
    isVisible: Boolean,
    startFullscreen: Boolean,
    activePaletteIsDark: Boolean,
    smtcHandlingActiveProvider: () -> Boolean,
    dispatchMediaKey: (Int) -> Boolean,
    onPrimaryWindowChanged: (Window) -> Unit,
    onPrimaryFocusedChanged: (Boolean) -> Unit,
    onSetVisible: (Boolean) -> Unit,
    onFullscreenIdleChanged: (Boolean) -> Unit,
) {
    val store = services.store
    val trayManager = services.trayManager
    val latestIsVisible by rememberUpdatedState(isVisible)
    val latestOnPrimaryWindow by rememberUpdatedState(onPrimaryWindowChanged)
    val latestOnPrimaryFocused by rememberUpdatedState(onPrimaryFocusedChanged)
    val latestOnSetVisible by rememberUpdatedState(onSetVisible)

    LaunchedEffect(window) {
        latestOnPrimaryWindow(window)
        trayManager.windowRef = window
        // LNX-04 / P22-02: Clamp minimum window size and bounds to the window's own monitor work area.
        val usableBounds = DesktopMainWindowPolicies.usableBoundsForConfig(window.graphicsConfiguration)
        val minW = usableBounds?.width?.takeIf { it > 0 }
            ?.let { minOf(840, (it * 0.92).toInt()).coerceAtLeast(360) } ?: 840
        val minH = usableBounds?.height?.takeIf { it > 0 }
            ?.let { minOf(540, (it * 0.92).toInt()).coerceAtLeast(320) } ?: 540
        window.minimumSize = Dimension(minW, minH)
        usableBounds?.takeIf {
            windowState.placement == WindowPlacement.Floating && !(startFullscreen && !services.startMinimized)
        }?.let { ub ->
            val targetW = window.width.coerceAtMost((ub.width - 24).coerceAtLeast(minW))
            val targetH = window.height.coerceAtMost((ub.height - 48).coerceAtLeast(minH))
            if (targetW != window.width || targetH != window.height) {
                window.setSize(targetW, targetH)
            }
            val clampedX = window.x.coerceIn(ub.x, (ub.x + ub.width - targetW).coerceAtLeast(ub.x))
            val clampedY = window.y.coerceIn(ub.y, (ub.y + ub.height - targetH).coerceAtLeast(ub.y))
            if (clampedX != window.x || clampedY != window.y) {
                window.setLocation(clampedX, clampedY)
            }
        }
        // A hidden launch has no foreground owner until the first actual show.
        snapshotFlow { latestIsVisible && !windowState.isMinimized }.first { it }
        val renderer = window.renderApi
        Logger.getLogger("com.dialbird.app.desktop").info("Desktop Skiko renderer: $renderer")
        store.onForegroundStart()
    }

    // VP2-DSK-06, VP2-DSK-09 & H42: refresh OS timezone off-EDT, clear stale tray click action,
    // and periodically trigger stale Plex route re-race on focus after laptop roaming/sleep.
    val lastFocusRouteCheckMs = remember { AtomicLong(monotonicNowMs()) }
    DisposableEffect(window) {
        window.iconImages = desktopWindowIcons
        latestOnPrimaryFocused(window.isFocused)
        val focusListener = object : WindowAdapter() {
            override fun windowLostFocus(e: WindowEvent?) {
                fullscreenState.cancelPendingEscape()
                latestOnPrimaryFocused(e?.oppositeWindow?.owner === window)
            }

            override fun windowGainedFocus(e: WindowEvent?) {
                latestOnPrimaryFocused(true)
                trayManager.clearPendingNotificationAction()
                ioScope.launch(Dispatchers.IO) { DesktopTimeZoneRefresher.refresh() }
                val nowMs = monotonicNowMs()
                val prevMs = lastFocusRouteCheckMs.get()
                if (nowMs - prevMs >= 60_000L && lastFocusRouteCheckMs.compareAndSet(prevMs, nowMs)) {
                    store.onHostWindowRefocused()
                }
            }
        }
        window.addWindowFocusListener(focusListener)
        onDispose { window.removeWindowFocusListener(focusListener) }
    }

    DisposableEffect(window) {
        val stateListener = WindowStateListener { e ->
            val iconified = (e.newState and Frame.ICONIFIED) != 0 && (e.oldState and Frame.ICONIFIED) == 0
            if (iconified) {
                DesktopMainWindowPolicies.handleWindowIconified(
                    trayInstalled = trayManager.isInstalled,
                    minimizeToTrayEnabled = trayManager.isMinimizeToTrayEnabled(),
                    onHideToTray = { SwingUtilities.invokeLater { latestOnSetVisible(false) } },
                    onRelockImmediately = { store.relockOnHostDeactivated() },
                )
            }
        }
        window.addWindowStateListener(stateListener)
        onDispose { window.removeWindowStateListener(stateListener) }
    }

    DesktopIdleCursorEffect(
        window = window,
        isFullscreen = fullscreenState.isFullscreen,
        isPlaybackActive = isPlaybackActiveForCursor && isVisible && !windowState.isMinimized,
        onIdleChanged = onFullscreenIdleChanged,
    )

    // D-20: inactivity parental / Kids-settings auto-relock using monotonic clock and app-wide AWT input events.
    val lastUserActivityMs = remember { AtomicLong(monotonicNowMs()) }
    DisposableEffect(Unit) {
        if (GraphicsEnvironment.isHeadless()) {
            onDispose { }
        } else {
            val toolkit = Toolkit.getDefaultToolkit()
            val activityListener = AWTEventListener { lastUserActivityMs.set(monotonicNowMs()) }
            toolkit.addAWTEventListener(
                activityListener,
                AWTEvent.MOUSE_EVENT_MASK or
                    AWTEvent.MOUSE_MOTION_EVENT_MASK or
                    AWTEvent.MOUSE_WHEEL_EVENT_MASK or
                    AWTEvent.KEY_EVENT_MASK,
            )
            onDispose { toolkit.removeAWTEventListener(activityListener) }
        }
    }
    val idleRelockUnlocked = ParentalIdleRelockPolicy.hasUnlockedState(
        parentUnlocked = uiState.parent.unlocked,
        kidsSettingsUnlocked = uiState.kidsSettingsUnlocked,
        activeProfileIsKids = uiState.activeProfile.isKidsProfile,
    )
    val idleRelockVideoPlaying = ParentalIdleRelockPolicy.isVideoPlaying(uiState)
    val idleRelockPlaybackActive = idleRelockVideoPlaying || savedRecordingPlaying
    LaunchedEffect(uiState.parentalIdleRelockMinutes, idleRelockUnlocked, idleRelockPlaybackActive) {
        lastUserActivityMs.set(monotonicNowMs())
        ParentalIdleRelockPolicy.runTimer(
            minutes = uiState.parentalIdleRelockMinutes,
            hasUnlockedState = idleRelockUnlocked,
            playbackActive = idleRelockPlaybackActive,
            nowMs = ::monotonicNowMs,
            lastActivityMs = lastUserActivityMs::get,
            relock = store::relockOnHostDeactivated,
        )
    }

    DisposableEffect(window, store, isVisible) {
        val mediaHook = if (Platform.isWindows() && isVisible) {
            Win32MediaKeyHook.install(
                window = window,
                isSmtcHandlingActive = smtcHandlingActiveProvider,
                onMediaKey = dispatchMediaKey,
            )
        } else {
            null
        }
        onDispose { mediaHook?.close() }
    }

    if (Platform.isWindows()) {
        LaunchedEffect(window, activePaletteIsDark, isVisible) {
            if (isVisible) {
                Win32WindowStyle.applyTitlebarTheme(window, activePaletteIsDark)
            }
        }
    }
}
