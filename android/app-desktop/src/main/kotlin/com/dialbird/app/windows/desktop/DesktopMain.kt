package com.dialbird.app.windows.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import coil3.PlatformContext
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.DialbirdRootApp
import com.dialbird.app.ui.LocalDesktopMuteToggle
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalLaunchDvrFolderPicker
import com.dialbird.app.ui.LocalPlatformArtworkHost
import com.dialbird.app.ui.LocalPlatformExtraOssComponents
import com.dialbird.app.ui.LocalPlatformSavedVideoSurface
import com.dialbird.app.ui.LocalPlatformVideoSurface
import com.dialbird.app.ui.LocalSavedRecordingPlayerFactory
import com.dialbird.app.ui.LocalToggleFullscreen
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.SavedRecordingPlayerFactory
import com.dialbird.app.ui.VideoBoundsPx
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.resolveDialbirdPalette
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.JvmJellyfinPlatform
import com.dialbird.app.vm.core.JvmMultiViewPlatform
import com.dialbird.app.vm.core.JvmReminderAlarms
import com.dialbird.app.vm.core.LazyRoomReminderStore
import com.dialbird.app.vm.core.PlaybackServiceHook
import com.dialbird.app.vm.core.PreferencesSportsPrefs
import com.dialbird.app.vm.core.PreferencesSyncPrefs
import com.dialbird.app.vm.core.TvHomeHook
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.agent.WindowsTaskScheduler
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.WindowsLiveVideoSurface
import com.dialbird.app.windows.desktop.player.WindowsSavedVideoSurface
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.awt.AWTEvent
import java.awt.BasicStroke
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

@Serializable
private data class DesktopProbeResult(
    val ok: Boolean,
    val app: String,
    val packaged: Boolean,
    val libmpvLoaded: Boolean,
    val libmpvPath: String? = null,
    val rootDir: String,
    val databasePath: String,
)

private const val PREF_WIN_X = "win_bounds_x"
private const val PREF_WIN_Y = "win_bounds_y"
private const val PREF_WIN_W = "win_bounds_w"
private const val PREF_WIN_H = "win_bounds_h"
private const val PREF_WIN_MAX = "win_bounds_maximized"

private val desktopProbeJson = Json { prettyPrint = false }

private fun findCliArgValue(args: Array<String>, flag: String): String? {
    val idx = args.indexOf(flag)
    return if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
}

fun main(args: Array<String>) {
    val dataDir = findCliArgValue(args, "--data-dir")?.let(::File)
    val paths = WindowsPlatformPaths.detect(dataDir).ensureDirectories()

    if (args.contains("--probe")) {
        val libAvailable = LibMpvNative.isAvailable()
        val payload = DesktopProbeResult(
            ok = true,
            app = "DialbirdDesktop",
            packaged = paths.isPackaged,
            libmpvLoaded = libAvailable,
            libmpvPath = LibMpvNative.resolvedDllFile?.absolutePath,
            rootDir = paths.rootDir.absolutePath,
            databasePath = paths.databaseFile.absolutePath,
        )
        println(desktopProbeJson.encodeToString(DesktopProbeResult.serializer(), payload))
        if (!libAvailable) {
            exitProcess(1)
        }
        return
    }

    val tlsStore = WindowsTlsKeyStore(paths).registerGlobally()
    tlsStore.getOrCreateCompanionPairingSecret()
    val prefs = WindowsPreferencesStore(paths)
    val creds = WindowsCredentialStore(paths)
    val taskScheduler = WindowsTaskScheduler(paths)
    // Register logon DVR recovery silently without UAC.
    Thread { runCatching { taskScheduler.registerLogonRecoveryTask() } }.apply {
        isDaemon = true
        name = "dialbird-logon-task-sync"
    }.start()

    var dbInstance: DialbirdDatabase? = null
    val dbLock = Any()
    fun getDb(): DialbirdDatabase = synchronized(dbLock) {
        dbInstance ?: DialbirdDatabase.buildJvmDatabase(paths.databaseFile).also { dbInstance = it }
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val playbackEngine = LibMpvPlaybackEngine(paths = paths)

    val languageTagState = mutableStateOf(prefs.getString(WindowsLocaleHost.PREF_APP_LANGUAGE).orEmpty())
    val localeHost = WindowsLocaleHost(prefs) { nextTag ->
        languageTagState.value = nextTag
    }
    val strings = ComposeResourceStrings { languageTagState.value }
    val storePlatform = WindowsStorePlatformHost(paths = paths, prefs = prefs, scheduler = taskScheduler)
    val dvrPlatform = WindowsRecordingScheduler(
        paths = paths,
        prefs = prefs,
        smbSecretStore = creds,
        dbProvider = ::getDb,
        scheduler = taskScheduler,
    )
    val lanPlatform = WindowsLanPlatform(
        localeHost = localeHost,
        assetReader = { name -> WindowsPlatformUiBridge.readBundledResourceText(name) },
    )
    var storeRef: DialbirdStore? = null
    val sourceSyncPlatform = WindowsSourceSyncPlatform(
        playbackActiveProvider = { playbackEngine.hasActivePlayback() },
        runningRecordingsProvider = {
            storeRef?.uiState?.value?.recordings?.any { it.status == Recording.ACTIVE } == true
        },
    )

    val espnFetcher = EspnFetcher { _, _, _, _, _ ->
        EspnFetchSnapshot(
            scoreboardEventsByLeague = emptyMap(),
            teamSchedules = emptyMap(),
            allEvents = emptyList(),
            scoresStale = false,
            lastSuccessEpochSec = 0.0,
        )
    }

    val store = DialbirdStore(
        parentScope = appScope,
        prefs = prefs,
        parental = ParentalControls(prefs),
        secretStore = creds,
        smbSecretStore = creds,
        jellyfinSecretStore = creds,
        dbProvider = ::getDb,
        playbackEngine = playbackEngine,
        storePlatform = storePlatform,
        playbackServiceHook = PlaybackServiceHook.NoOp,
        tvHomeHook = TvHomeHook.NoOp,
        localeHost = localeHost,
        dvrPlatform = dvrPlatform,
        jellyfinPlatform = JvmJellyfinPlatform(storePlatform),
        sourceSyncPlatform = sourceSyncPlatform,
        syncPrefs = PreferencesSyncPrefs(prefs),
        multiViewPlatform = JvmMultiViewPlatform(prefs, storePlatform, playbackEngine),
        reminderAlarms = JvmReminderAlarms(ParentalControls(prefs)),
        reminderStore = LazyRoomReminderStore(::getDb),
        sportsPrefs = PreferencesSportsPrefs(prefs),
        espnFetcher = espnFetcher,
        lanPlatform = lanPlatform,
        strings = strings,
        httpClient = IptvHttpClient(),
        mainImmediate = Dispatchers.Main.immediate,
    )
    storeRef = store

    // Ensure LAN onboarding server uses Windows DPAPI TLS identity cleanly.
    val lanServerCleanup: () -> Unit = {
        runCatching { LanOnboardingServer::class }
    }

    val uiBridge = WindowsPlatformUiBridge(
        localeHost = localeHost,
        playbackEngine = playbackEngine,
        initialDirProvider = { WindowsRecordingStorage.resolveConfiguredRootDir(paths, prefs) },
    )
    val artworkHost = WindowsPlatformArtworkHost(PlatformContext.INSTANCE)
    val savedPlayerFactory = SavedRecordingPlayerFactory { _, smbRelativePath, expectedTargetId, isGrowingProvider, httpHeaders, allowedHttpOriginBaseUrl ->
        WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = creds,
            smbRelativePath = smbRelativePath,
            expectedTargetId = expectedTargetId,
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
        )
    }

    val savedBounds = loadInitialWindowBounds(prefs)
    val startMinimized = args.contains("--minimized")

    application(exitProcessOnExit = true) {
        var isVisible by remember { mutableStateOf(!startMinimized) }
        var isFullscreen by remember { mutableStateOf(false) }
        var preFullscreenPlacement by remember {
            mutableStateOf(if (savedBounds.maximized) WindowPlacement.Maximized else WindowPlacement.Floating)
        }
        val windowState = rememberWindowState(
            placement = if (savedBounds.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            position = savedBounds.position,
            size = DpSize(savedBounds.widthDp.dp, savedBounds.heightDp.dp),
        )
        val uiState by store.uiState.collectAsState()
        val ioScope = rememberCoroutineScope()

        fun shutdownUiKeepDvrActive() {
            runCatching { store.onCleared() }
            runCatching { playbackEngine.releaseAll() }
            runCatching { appScope.cancel() }
            synchronized(dbLock) {
                runCatching { dbInstance?.close() }
                dbInstance = null
            }
            lanServerCleanup()
            exitApplication()
        }

        fun toggleFullscreen() {
            if (isFullscreen) {
                isFullscreen = false
                windowState.placement = preFullscreenPlacement
            } else {
                preFullscreenPlacement = if (windowState.placement == WindowPlacement.Maximized) {
                    WindowPlacement.Maximized
                } else {
                    WindowPlacement.Floating
                }
                isFullscreen = true
                windowState.placement = WindowPlacement.Fullscreen
            }
        }

        fun toggleMuteSlot0() {
            val slot = playbackEngine.acquireSlot(0)
            val nextMute = !playbackEngine.getSlotMute(0)
            playbackEngine.setSlotMute(0, nextMute)
            slot.setVolume(if (nextMute) 0f else 1f)
        }

        // Persist window position & dimensions whenever floating geometry changes.
        @OptIn(kotlinx.coroutines.FlowPreview::class)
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

        val activeTimeZone = remember(uiState.useDeviceLocalTimezone, uiState.manualTimezoneId) {
            resolveDisplayTimeZone(uiState.useDeviceLocalTimezone, uiState.manualTimezoneId)
        }
        val systemDark = remember { Win32WindowStyle.isSystemDarkMode() }
        val activePalette = remember(
            uiState.themeMode,
            systemDark,
            activeTimeZone,
            uiState.themeLightStartMin,
            uiState.themeDarkStartMin,
        ) {
            resolveDialbirdPalette(
                mode = uiState.themeMode,
                systemDark = systemDark,
                nowMs = System.currentTimeMillis(),
                timeZone = activeTimeZone,
                lightStartMin = uiState.themeLightStartMin,
                darkStartMin = uiState.themeDarkStartMin,
                isTv = false,
            )
        }
        val activeLocale = remember(languageTagState.value) {
            val tag = languageTagState.value.ifBlank { Locale.getDefault().toLanguageTag() }
            DialbirdLocales.resolveLocaleForTag(tag).also { resolved ->
                Locale.setDefault(resolved)
            }
        }

        val activeCount = uiState.recordings.count { it.status == Recording.ACTIVE }
        val scheduledCount = uiState.recordings.count { it.status == Recording.SCHEDULED }

        // System Tray integration (Open Dialbird, DVR summary, Quit UI — Keep DVR Active).
        val trayStateHolder = remember { DesktopTrayHolder() }
        DisposableEffect(Unit) {
            trayStateHolder.install(
                onOpen = {
                    isVisible = true
                    SwingUtilities.invokeLater {
                        trayStateHolder.windowRef?.let { win ->
                            win.isVisible = true
                            (win as? Frame)?.let { f ->
                                f.extendedState = f.extendedState and Frame.ICONIFIED.inv()
                            }
                            win.toFront()
                        }
                    }
                },
                onQuit = { shutdownUiKeepDvrActive() },
            )
            onDispose { trayStateHolder.uninstall() }
        }
        LaunchedEffect(activeCount, scheduledCount) {
            trayStateHolder.updateDvrSummary(activeCount, scheduledCount)
        }

        // Global AWT Media Key dispatch (VK_MEDIA_PLAY_PAUSE / NEXT / PREV / STOP) when focused.
        DisposableEffect(store) {
            val listener = AWTEventListener { event ->
                val ke = event as? KeyEvent ?: return@AWTEventListener
                if (ke.id != KeyEvent.KEY_PRESSED) return@AWTEventListener
                when (ke.keyCode) {
                    179 -> store.togglePauseSinglePlayer() // VK_MEDIA_PLAY_PAUSE
                    178 -> if (store.uiState.value.singlePlayer.isSinglePlayerOpen) store.closeSinglePlayer() // VK_MEDIA_STOP
                    176 -> if (store.uiState.value.singlePlayer.isSinglePlayerOpen) store.zapChannel(1) // VK_MEDIA_NEXT_TRACK
                    177 -> if (store.uiState.value.singlePlayer.isSinglePlayerOpen) store.zapChannel(-1) // VK_MEDIA_PREV_TRACK
                }
            }
            Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.KEY_EVENT_MASK)
            onDispose { Toolkit.getDefaultToolkit().removeAWTEventListener(listener) }
        }

        Window(
            onCloseRequest = { shutdownUiKeepDvrActive() },
            visible = isVisible,
            state = windowState,
            title = "Dialbird",
            onPreviewKeyEvent = { ev ->
                if (ev.type == KeyEventType.KeyDown && ev.key == Key.F11) {
                    toggleFullscreen()
                    true
                } else {
                    false
                }
            },
        ) {
            LaunchedEffect(window) {
                trayStateHolder.windowRef = window
                window.minimumSize = java.awt.Dimension(840, 540)
                loadTrayAwtImage()?.let { window.iconImage = it }
                store.onForegroundStart()
            }

            // Sync Win32 dark/light titlebar with Dialbird palette.
            LaunchedEffect(window, activePalette.isDark) {
                Win32WindowStyle.applyTitlebarTheme(window, activePalette.isDark)
            }

            val videoSurfaceRenderer = remember {
                @Composable { slotId: Int,
                              aspectMode: VideoAspectMode,
                              _: Boolean,
                              _: Boolean,
                              onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
                              modifier: Modifier ->
                    WindowsLiveVideoSurface(
                        engine = playbackEngine,
                        slotId = slotId,
                        aspectMode = aspectMode,
                        onBoundsChanged = onBoundsChanged,
                        modifier = modifier,
                    )
                }
            }
            val savedSurfaceRenderer = remember {
                @Composable { player: PlatformSavedRecordingPlayer, modifier: Modifier ->
                    WindowsSavedVideoSurface(player = player, modifier = modifier)
                }
            }
            val folderPickerLauncher: ((String?) -> Unit) -> Unit = remember {
                { callback ->
                    ioScope.launch(Dispatchers.IO) {
                        val picked = uiBridge.pickDvrFolder()
                        val uriString = picked?.toURI()?.toString()
                        if (uriString != null) {
                            store.setDvrSafTreeUri(uriString)
                        }
                        callback(uriString)
                    }
                }
            }

            CompositionLocalProvider(
                LocalDialbirdPlatformUi provides uiBridge,
                LocalPlatformArtworkHost provides artworkHost,
                LocalPlatformVideoSurface provides videoSurfaceRenderer,
                LocalPlatformSavedVideoSurface provides savedSurfaceRenderer,
                LocalSavedRecordingPlayerFactory provides savedPlayerFactory,
                LocalLaunchDvrFolderPicker provides folderPickerLauncher,
                LocalToggleFullscreen provides ::toggleFullscreen,
                LocalDesktopMuteToggle provides ::toggleMuteSlot0,
                LocalPlatformExtraOssComponents provides WindowsPlatformUiBridge.DESKTOP_EXTRA_OSS_COMPONENTS,
            ) {
                key(activeLocale.toLanguageTag()) {
                    DialbirdAppTheme(
                        palette = activePalette,
                        locale = activeLocale,
                    ) {
                        val rootBg = if (uiState.singlePlayer.isSinglePlayerOpen) Color.Black else activePalette.canvas
                        Box(modifier = Modifier.fillMaxSize().background(rootBg)) {
                            DialbirdRootApp(viewModel = store)
                        }
                    }
                }
            }
        }
    }
}

private data class SavedWindowBounds(
    val position: WindowPosition,
    val widthDp: Int,
    val heightDp: Int,
    val maximized: Boolean,
)

private data class WindowBoundsSnapshot(
    val placement: WindowPlacement,
    val x: Int?,
    val y: Int?,
    val w: Int,
    val h: Int,
)

private fun loadInitialWindowBounds(prefs: WindowsPreferencesStore): SavedWindowBounds {
    val w = prefs.getInt(PREF_WIN_W, 1360).coerceIn(840, 3840)
    val h = prefs.getInt(PREF_WIN_H, 820).coerceIn(540, 2160)
    val maximized = prefs.getBoolean(PREF_WIN_MAX, false)
    val hasPos = prefs.contains(PREF_WIN_X) && prefs.contains(PREF_WIN_Y)
    if (!hasPos) {
        return SavedWindowBounds(WindowPosition.PlatformDefault, w, h, maximized)
    }
    val x = prefs.getInt(PREF_WIN_X, 80)
    val y = prefs.getInt(PREF_WIN_Y, 80)
    val visibleOnAnyDisplay = runCatching {
        GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any { dev ->
            val b = dev.defaultConfiguration.bounds
            x in (b.x - 100)..(b.x + b.width - 120) && y in (b.y - 20)..(b.y + b.height - 120)
        }
    }.getOrDefault(false)
    val pos = if (visibleOnAnyDisplay) WindowPosition(x.dp, y.dp) else WindowPosition.PlatformDefault
    return SavedWindowBounds(pos, w, h, maximized)
}

private class DesktopTrayHolder {
    @Volatile
    var windowRef: java.awt.Window? = null
    private var trayIcon: TrayIcon? = null
    private var statusItem: MenuItem? = null

    fun install(onOpen: () -> Unit, onQuit: () -> Unit) {
        if (!SystemTray.isSupported()) return
        runCatching {
            val img = loadTrayAwtImage() ?: createFallbackIcon()
            val popup = PopupMenu()
            val openItem = MenuItem("Open Dialbird").apply { addActionListener { onOpen() } }
            val dvrStatus = MenuItem("DVR: Ready (0 active · 0 scheduled)").apply { isEnabled = false }
            val quitItem = MenuItem("Quit UI — Keep DVR Active").apply { addActionListener { onQuit() } }
            popup.add(openItem)
            popup.add(dvrStatus)
            popup.addSeparator()
            popup.add(quitItem)
            val icon = TrayIcon(img, "Dialbird Desktop", popup).apply {
                isImageAutoSize = true
                addActionListener { onOpen() }
            }
            SystemTray.getSystemTray().add(icon)
            statusItem = dvrStatus
            trayIcon = icon
        }
    }

    fun updateDvrSummary(activeCount: Int, scheduledCount: Int) {
        val label = if (activeCount > 0) {
            "DVR: Recording $activeCount active · $scheduledCount scheduled"
        } else {
            "DVR: $scheduledCount scheduled"
        }
        SwingUtilities.invokeLater {
            statusItem?.label = label
            trayIcon?.toolTip = "Dialbird — $label"
        }
    }

    fun uninstall() {
        trayIcon?.let { icon ->
            runCatching { SystemTray.getSystemTray().remove(icon) }
        }
        trayIcon = null
        statusItem = null
    }
}

private fun loadTrayAwtImage(): BufferedImage? = runCatching {
    WindowsPlatformUiBridge::class.java.classLoader
        .getResourceAsStream("dialbird_tray.png")
        ?.use { ImageIO.read(it) }
}.getOrNull() ?: createFallbackIcon()

private fun createFallbackIcon(): BufferedImage {
    val size = 64
    val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g = img.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.color = java.awt.Color(0x0A, 0x11, 0x0E)
    g.fillRoundRect(2, 2, size - 4, size - 4, 16, 16)
    g.color = java.awt.Color(0xDC, 0xAF, 0x4A)
    g.stroke = BasicStroke(4f)
    g.drawOval(14, 14, 36, 36)
    g.fillPolygon(intArrayOf(27, 27, 43), intArrayOf(23, 41, 32), 3)
    g.dispose()
    return img
}
