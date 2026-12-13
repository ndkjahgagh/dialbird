package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.ui.LocalDesktopPrimaryWindow
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.CrossProcessRecordingInvalidator
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopDiagnosticsLogging
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.ComposeSyncMessageResolver
import com.dialbird.app.i18n.DesktopAppLocale
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.forSource
import com.dialbird.app.ui.DialbirdRootApp
import com.dialbird.app.ui.JvmPlatformArtworkHost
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
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.LocalCanForceOrientation
import com.dialbird.app.ui.theme.LocalDialbirdLocale
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.resolveDialbirdPalette
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.vm.core.JvmJellyfinPlatform
import com.dialbird.app.vm.core.JvmMultiViewPlatform
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.core.InProcessPeriodicSyncScheduler
import com.dialbird.app.vm.core.LazyRoomReminderStore
import com.dialbird.app.vm.core.PlaybackServiceHook
import com.dialbird.app.vm.core.PreferencesSportsPrefs
import com.dialbird.app.vm.core.PreferencesSyncPrefs
import com.dialbird.app.vm.core.TvHomeHook
import com.dialbird.app.windows.agent.DesktopDvrAgentLauncher
import com.dialbird.app.windows.agent.DesktopDvrSchedulers
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.WindowsLiveVideoSurface
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import com.dialbird.app.windows.desktop.player.WindowsSavedVideoSurface
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.awt.AWTEvent
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.WindowStateListener
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.math.roundToInt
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
/** Per-extra-EPG cache scope (ETag reuse across restarts), kept out of the main prefs file like Android does. */
private const val EXTRA_EPG_SCOPE_PREFS_FILE = "extra-epg-scope.json"
private const val DESKTOP_AUTO_DVR_INITIAL_DELAY_MS = 10L * 60_000L
private const val DESKTOP_AUTO_DVR_INTERVAL_MS = 6L * 60L * 60_000L

private val desktopProbeJson = Json { prettyPrint = false }

private fun findCliArgValue(args: Array<String>, flag: String): String? {
    val idx = args.indexOf(flag)
    return if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--dvr-agent") {
        com.dialbird.app.windows.agent.main(args.drop(1).toTypedArray())
        return
    }
    val dataDir = findCliArgValue(args, "--data-dir")?.let(::File)
    val desktopPaths = DesktopPlatformPaths.detect(dataDir).ensureDirectories()
    val paths = WindowsPlatformPaths.detect(desktopPaths.rootDir).ensureDirectories()

    if (args.contains("--probe")) {
        val libAvailable = LibMpvNative.isAvailable()
        val payload = DesktopProbeResult(
            ok = true,
            app = "DialbirdDesktop",
            packaged = paths.isPackaged,
            libmpvLoaded = libAvailable,
            libmpvPath = LibMpvNative.resolvedLibraryFile?.absolutePath,
            rootDir = paths.rootDir.absolutePath,
            databasePath = paths.databaseFile.absolutePath,
        )
        println(desktopProbeJson.encodeToString(DesktopProbeResult.serializer(), payload))
        if (!libAvailable) {
            exitProcess(1)
        }
        return
    }
    // GUI-subsystem launcher: without this, stderr diagnostics, SLF4J output and crashes are lost.
    DesktopDiagnosticsLogging.install(desktopPaths.logsDir, DesktopDiagnosticsLogging.DESKTOP_LOG_BASE_NAME)

    val pendingRaiseBeforeUiReady = AtomicBoolean(false)
    val raiseExistingWindowCallback = AtomicReference<(() -> Unit)?>(null)
    val singleInstanceLock = when (
        val instanceResult = DesktopSingleInstanceCoordinator.acquireOrSignalExistingResult(
            rootDir = paths.rootDir,
            onRaiseRequested = {
                val cb = raiseExistingWindowCallback.get()
                if (cb != null) {
                    cb.invoke()
                } else {
                    pendingRaiseBeforeUiReady.set(true)
                }
            },
        )
    ) {
        is DesktopSingleInstanceCoordinator.AcquireResult.Acquired -> instanceResult.coordinator
        DesktopSingleInstanceCoordinator.AcquireResult.SignaledExisting -> {
            System.err.println("DialbirdDesktop is already running for ${paths.rootDir.absolutePath}; raised existing window.")
            return
        }
        is DesktopSingleInstanceCoordinator.AcquireResult.Failed -> {
            val detail = instanceResult.cause?.let { " (${it.javaClass.simpleName}: ${it.message})" }.orEmpty()
            System.err.println(
                "DialbirdDesktop failed to initialize single-instance lock for ${paths.rootDir.absolutePath}: " +
                    "${instanceResult.reason}$detail",
            )
            exitProcess(1)
        }
    }
    Runtime.getRuntime().addShutdownHook(
        Thread { runCatching { singleInstanceLock.close() } }.apply {
            isDaemon = true
            name = "dialbird-single-instance-release"
        },
    )
    // Cross-process guide/catalog sync lease shared with the DVR agent daemon: taken before the store exists, so a
    // daemon guide refresh still in flight finishes before this GUI syncs anything (no concurrent sync on the DB).
    val guiSyncLease = DesktopGuiSyncLease(paths.rootDir)
    guiSyncLease.start(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    // Also keeps the lease (and its FileChannel) strongly reachable for the whole process lifetime.
    Runtime.getRuntime().addShutdownHook(
        Thread { runCatching { guiSyncLease.close() } }.apply {
            isDaemon = true
            name = "dialbird-sync-lease-release"
        },
    )

    val tlsStore = WindowsTlsKeyStore(desktopPaths).registerGlobally()
    // The pairing secret only serves the optional LAN DVR companion: fail closed for that feature (no tray copy
    // item) instead of aborting startup when the vault cannot be keyed/decrypted. The vault file is left untouched.
    val companionPairingSecret: String? = tlsStore.companionPairingSecretOrNull { e ->
        System.err.println(
            "DialbirdDesktop: LAN DVR companion pairing disabled; pairing vault could not be keyed or decrypted " +
                "(${e.javaClass.simpleName}). If this persists after the OS keyring is available, remove the paired-clients vault to reset pairing.",
        )
    }
    val prefs = WindowsPreferencesStore(paths)
    val parentalPrefs = prefs.openParentalStore(paths)
    val creds = DesktopCredentialStore(desktopPaths)
    val plexSecretStore = WindowsPlexSecretStore(creds)
    val taskScheduler = DesktopDvrSchedulers.forCurrentOs(paths)
    // The LAN DVR Companion server, mDNS advertiser and the closed-app due-recording / Auto-DVR loop only run in
    // `dialbird-dvr-agent --daemon`. MSIX also launches it from its StartupTask, but only at logon; portable/unpackaged
    // installs (and Linux/macOS) have no such launcher. Start it here whenever DVR is on and a native agent exists
    // (D-21); the daemon's own instance lock rejects duplicates. Dev runs have no native agent: nothing is spawned.
    val dvrAgentCommand = DesktopDvrAgentLauncher.resolveNativeAgentCommand(paths, taskScheduler)
    val dvrAgentAvailable = paths.isPackaged || dvrAgentCommand != null
    fun startDvrDaemonIfNeeded(dvrEnabled: Boolean) {
        val result = runCatching {
            DesktopDvrAgentLauncher.startDaemonIfNeeded(paths, dvrEnabled, commandResolver = { dvrAgentCommand })
        }.getOrDefault(DesktopDvrAgentLauncher.DaemonStartResult.FAILED)
        when (result) {
            DesktopDvrAgentLauncher.DaemonStartResult.UNAVAILABLE -> System.err.println(
                "DialbirdDesktop: no native dialbird-dvr-agent launcher (development run); LAN DVR companion daemon not started.",
            )
            DesktopDvrAgentLauncher.DaemonStartResult.FAILED -> System.err.println(
                "DialbirdDesktop: the DVR agent daemon could not be started (packaged=${paths.isPackaged}).",
            )
            else -> Unit
        }
    }
    // Register logon DVR recovery silently without UAC when the DVR module is enabled.
    if (ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
        Thread {
            runCatching { taskScheduler.registerLogonRecoveryTask() }
            startDvrDaemonIfNeeded(dvrEnabled = true)
        }.apply {
            isDaemon = true
            name = "dialbird-logon-task-sync"
        }.start()
    }

    var dbInstance: DialbirdDatabase? = null
    var dbInvalidator: CrossProcessRecordingInvalidator? = null
    val dbLock = Any()
    val dbWatchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun getDb(): DialbirdDatabase = synchronized(dbLock) {
        dbInstance ?: DialbirdDatabase.buildJvmDatabase(paths.databaseFile).also { db ->
            dbInstance = db
            // D-05: the DVR agent writes recording status from its own process; replay those writes into this
            // process's Room observers so Recordings, tray counts and taskbar progress follow the capture.
            dbInvalidator = CrossProcessRecordingInvalidator(db, paths.databaseFile).also { it.start(dbWatchScope) }
        }
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val rawPlaybackEngine = LibMpvPlaybackEngine(
        paths = paths,
        plexConfigProvider = { plexSecretStore.getPlexConfig() },
        fallbackSmbDvrConfigProvider = { creds.getSmbDvrConfig() },
    )
    val initialNativeHdrSurface = Platform.isWindows() &&
        prefs.getBoolean(DesktopTrayManager.PREF_NATIVE_HDR_SURFACE, false)
    val playbackEngine = DesktopPlaybackEngine(rawPlaybackEngine)
    val httpClient = IptvHttpClient()

    val languageTagState = mutableStateOf(prefs.getString(WindowsLocaleHost.PREF_APP_LANGUAGE).orEmpty())
    // D-07: capture the OS locale, then apply the stored in-app language before any UI composes.
    DesktopAppLocale.apply(languageTagState.value)
    // D-40: diagnostics ring buffer gets the app-open marker (Android records it in MainActivity.onCreate).
    FeedbackEvents.record(FeedbackEvents.Event.APP_OPENED)
    val localeHost = WindowsLocaleHost(prefs) { nextTag ->
        languageTagState.value = nextTag
    }
    val strings = ComposeResourceStrings { languageTagState.value }
    val artworkHost = JvmPlatformArtworkHost(cacheRootDir = desktopPaths.cacheDir)
    val dvrPlatform = WindowsRecordingScheduler(
        paths = paths,
        prefs = prefs,
        smbSecretStore = creds,
        dbProvider = ::getDb,
        scheduler = taskScheduler,
    )
    appScope.launch(Dispatchers.IO) {
        runSuspendCatching { dvrPlatform.cancelScheduledDvrWorkIfDisabled() }
    }
    var storePlatformRef: WindowsStorePlatformHost? = null
    val lastDvrModuleEnabled = AtomicBoolean(ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs))
    val storePlatform = WindowsStorePlatformHost(
        paths = paths,
        prefs = prefs,
        scheduler = taskScheduler,
        onModulesChanged = { modules ->
            val wasDvrEnabled = lastDvrModuleEnabled.getAndSet(modules.effectiveDvr)
            if (!modules.effectiveDvr) {
                appScope.launch(Dispatchers.IO) {
                    runSuspendCatching { dvrPlatform.cancelScheduledDvrWorkIfDisabled() }
                }
            } else if (!wasDvrEnabled) {
                // D-23: disabling DVR deleted every \Dialbird\DVR_<id> task but kept the rows SCHEDULED, and the
                // daemon exits while DVR is off. Turning it back on must re-arm them now, not at the next restart.
                appScope.launch(Dispatchers.IO) {
                    runCatching { taskScheduler.registerLogonRecoveryTask() }
                    runSuspendCatching { storePlatformRef?.reconcileAlarmsAndRecordings() }
                    startDvrDaemonIfNeeded(dvrEnabled = true)
                }
            }
        },
        dbProvider = ::getDb,
        onShutdownJellyfinImageLoader = { artworkHost.shutdownJellyfinImageLoader() },
        syncMessageResolver = ComposeSyncMessageResolver { languageTagState.value },
        extraEpgScopePrefs = WindowsPreferencesStore(File(paths.rootDir, EXTRA_EPG_SCOPE_PREFS_FILE)),
    )
    storePlatformRef = storePlatform
    val plexPlatform = WindowsPlexPlatform(storePlatform = storePlatform)
    val lanPlatform = WindowsLanPlatform(
        localeHost = localeHost,
        assetReader = { name -> WindowsPlatformUiBridge.readBundledResourceText(name) },
    )
    var storeRef: DialbirdStore? = null
    // No WorkManager on desktop: refresh playlists/EPG in-process on the Settings interval while the app runs (tray too).
    val periodicSyncScheduler = InProcessPeriodicSyncScheduler(
        scope = appScope,
        refresh = { allowWhileBusy ->
            storeRef?.runInProcessPeriodicRefresh(allowWhileBusy) ?: PeriodicRefreshOutcome.DISABLED
        },
    )
    val sourceSyncPlatform = WindowsSourceSyncPlatform(
        playbackActiveProvider = { playbackEngine.hasActivePlayback() },
        runningRecordingsProvider = {
            storeRef?.uiState?.value?.recordings?.any { it.status == Recording.ACTIVE } == true
        },
        periodicScheduler = periodicSyncScheduler,
        startupCatalogStore = storePlatform.startupCatalogStore,
    )

    val espnFetcher = createDesktopEspnFetcher(
        httpClient = httpClient,
        isSportsModuleEnabled = { storeRef?.uiState?.value?.enabledModules?.effectiveSports != false },
    )

    val trayManager = DesktopTrayManager(prefs = prefs)
    val parentalControls = ParentalControls(
        prefs = parentalPrefs,
        elapsed = storePlatform::elapsedRealtimeMs,
        bootCount = { storePlatform.bootSessionToken },
    )
    val store = DialbirdStore(
        parentScope = appScope,
        prefs = prefs,
        parental = parentalControls,
        secretStore = creds,
        smbSecretStore = creds,
        jellyfinSecretStore = creds,
        tmdbSecretStore = creds,
        userSyncSecretStore = creds,
        vodDownloadPlatform = DesktopVodDownloadPlatformHost(paths.downloadsDir),
        plexSecretStore = plexSecretStore,
        plexPlatform = plexPlatform,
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
        reminderAlarms = DesktopReminderAlarms(
            parental = parentalControls,
            languageTagProvider = { languageTagState.value },
            notifier = { caption, body, reminder ->
                trayManager.showNotification(caption, body) {
                    appScope.launch {
                        raiseExistingWindowCallback.get()?.invoke()
                        storeRef?.handleReminderDeepLink(reminder.reminderId, reminder.channelId, reminder.gameId)
                    }
                }
            },
        ),
        reminderStore = LazyRoomReminderStore(::getDb),
        sportsPrefs = PreferencesSportsPrefs(prefs),
        espnFetcher = espnFetcher,
        lanPlatform = lanPlatform,
        strings = strings,
        httpClient = httpClient,
        mainImmediate = Dispatchers.Main.immediate,
    )
    storeRef = store
    // D-22: no WorkManager on desktop. Re-run Auto-DVR rules on a timer while the app (or tray) is open, so new
    // airings beyond the first batch (5 per rule, 7-day window) keep getting scheduled even without a sync.
    appScope.launch {
        delay(DESKTOP_AUTO_DVR_INITIAL_DELAY_MS)
        while (isActive) {
            store.evaluateAutoDvrRules()
            delay(DESKTOP_AUTO_DVR_INTERVAL_MS)
        }
    }
    // D-06: live/multi-view slots hold provider watch leases; mirror the out-of-process DVR agent's captures into the
    // same StreamCapacity so a starting recording pauses the contended viewer (RECORDING_HANDOFF) like Android, new
    // viewers respect the provider limit, and recordingWillInterruptViewing counts running captures.
    playbackEngine.capacityMessages = DesktopCapacityMessages.forLanguage { languageTagState.value }
    val recordingCapacityMirror = DesktopRecordingCapacityMirror()
    appScope.launch {
        combine(
            getDb().recordingDao().observe(),
            store.uiState
                .map { Triple(it.sources, it.multiViewBudget.accountBySource, it.enabledModules.effectiveDvr) }
                .distinctUntilChanged(),
        ) { recordings, quotaInputs -> recordings to quotaInputs }
            .collectLatest { (recordings, quotaInputs) ->
                val (sources, accountBySource, dvrEnabled) = quotaInputs
                while (true) {
                    val now = System.currentTimeMillis()
                    val nextBoundary = recordingCapacityMirror.sync(
                        recordings = if (dvrEnabled) recordings else emptyList(),
                        nowMs = now,
                    ) { sourceId -> ProviderQuota.forSource(sourceId, sources, accountBySource) } ?: break
                    delay((nextBoundary - now).coerceIn(250L, 60_000L))
                }
            }
    }
    // Surface a missing/quarantined/non-LGPL libmpv at startup (persistent banner, D-25) instead of only when the
    // first stream fails or as a toast that disappears.
    appScope.launch(Dispatchers.IO) {
        if (!LibMpvNative.isAvailable()) {
            System.err.println("Dialbird: libmpv unavailable: ${LibMpvNative.lastLoadDiagnostic.orEmpty()}")
            withContext(Dispatchers.Main) {
                store.setPlayerEngineUnavailable(true)
            }
        }
    }

    val uiBridge = WindowsPlatformUiBridge(
        localeHost = localeHost,
        playbackEngine = rawPlaybackEngine,
        initialDirProvider = { WindowsRecordingStorage.resolveConfiguredRootDir(paths, prefs) },
        demoRoot = paths.downloadsDir,
        prefs = prefs,
    )
    uiBridge.syncSlotVolume(0)
    val volumeSyncListener = object : com.dialbird.app.player.api.PlaybackEngineListener {
        override fun onPoolChanged() {
            appScope.launch(Dispatchers.Main.immediate) {
                for (id in 0..3) {
                    if (rawPlaybackEngine.hasSlot(id)) {
                        uiBridge.syncSlotVolume(id)
                    }
                }
            }
        }
    }
    rawPlaybackEngine.addListener(volumeSyncListener)
    val savedPlayerFactory = SavedRecordingPlayerFactory { recId, smbRelativePath, expectedTargetId, isGrowingProvider, httpHeaders, allowedHttpOriginBaseUrl ->
        WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = creds,
            smbRelativePath = smbRelativePath,
            expectedTargetId = expectedTargetId,
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
            recordingId = recId.orEmpty(),
        )
    }

    val savedBounds = loadInitialWindowBounds(prefs)
    val traySupported = !GraphicsEnvironment.isHeadless() && SystemTray.isSupported()
    val startMinimized = args.contains("--minimized") && traySupported

    application(exitProcessOnExit = true) {
        var isVisible by remember { mutableStateOf(!startMinimized) }
        var isFullscreen by remember { mutableStateOf(false) }
        var consumeNextEscapeKeyUp by remember { mutableStateOf(false) }
        var preFullscreenPlacement by remember {
            mutableStateOf(if (savedBounds.maximized) WindowPlacement.Maximized else WindowPlacement.Floating)
        }
        val windowState = rememberWindowState(
            placement = if (savedBounds.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
            position = savedBounds.position,
            size = DpSize(savedBounds.widthDp.dp, savedBounds.heightDp.dp),
        )
        var primaryWindow by remember { mutableStateOf<java.awt.Window?>(null) }
        val uiState by store.uiState.collectAsState()
        val playbackSlots by playbackEngine.slots.collectAsState()
        val ioScope = rememberCoroutineScope()

        var popOutMultiViewWorkspace by remember { mutableStateOf(false) }
        var poppedOutTileIndices by remember { mutableStateOf<Set<Int>>(emptySet()) }
        var volumeOsdPercent by remember { mutableStateOf<Int?>(null) }
        var volumeOsdSeq by remember { mutableIntStateOf(0) }
        var preferNativeHdrSurface by remember { mutableStateOf(initialNativeHdrSurface) }

        LaunchedEffect(preferNativeHdrSurface, uiState.singlePlayer.isSinglePlayerOpen) {
            rawPlaybackEngine.setNativeWidPreferred(
                0,
                Platform.isWindows() && preferNativeHdrSurface && uiState.singlePlayer.isSinglePlayerOpen,
            )
        }

        LaunchedEffect(isVisible, popOutMultiViewWorkspace, poppedOutTileIndices) {
            if (isVisible) {
                rawPlaybackEngine.setBackgroundAudioOnly(false)
                store.onHostWindowShownFromTray()
                // Restored from the tray: the guide may be stale and the OS time zone may have changed meanwhile.
                DesktopTimeZoneRefresher.refresh()
                periodicSyncScheduler.nudge()
            } else {
                val playbackVisibleElsewhere = popOutMultiViewWorkspace || poppedOutTileIndices.isNotEmpty()
                // Background Live Audio + parental lock decide (store.shouldContinueBackgroundLiveAudio); reminders,
                // LAN onboarding, periodic sync and EPG refresh keep running while hidden in the tray.
                store.onHostWindowHiddenToTray(playbackVisibleElsewhere = playbackVisibleElsewhere)
                rawPlaybackEngine.setBackgroundAudioOnly(!playbackVisibleElsewhere)
            }
        }
        // Reminders become tray notifications (never auto-tune) while the window is hidden or minimized.
        LaunchedEffect(isVisible, windowState.isMinimized) {
            store.setHostWindowHidden((!isVisible || windowState.isMinimized) && trayManager.isInstalled)
            if (isVisible && !windowState.isMinimized) {
                DesktopTimeZoneRefresher.refresh()
                periodicSyncScheduler.nudge()
            }
        }

        val powerInhibitor = remember { DesktopPowerInhibitor() }
        val afrManager = remember { WindowsDisplayAfrManager() }
        val mediaAndTaskbarBridge = remember { WindowsMediaAndTaskbarBridge() }
        val desktopWindowIcon = remember { DesktopTrayManager.loadTrayAwtImage() }
        val shuttingDown = remember { AtomicBoolean(false) }

        fun showVolumeOsd(fraction: Float) {
            volumeOsdPercent = (fraction * 100f).roundToInt().coerceIn(0, 100)
            volumeOsdSeq++
        }

        LaunchedEffect(volumeOsdSeq) {
            if (volumeOsdPercent != null) {
                delay(1_400L)
                volumeOsdPercent = null
            }
        }

        fun raiseMainWindow() {
            windowState.isMinimized = false
            isVisible = true
            DesktopSingleInstanceCoordinator.raiseAwtWindow(trayManager.windowRef)
        }

        DisposableEffect(Unit) {
            raiseExistingWindowCallback.set { raiseMainWindow() }
            if (pendingRaiseBeforeUiReady.compareAndSet(true, false)) {
                raiseMainWindow()
            }
            onDispose {
                raiseExistingWindowCallback.set(null)
                runCatching { mediaAndTaskbarBridge.close() }
                runCatching { afrManager.close() }
                runCatching { powerInhibitor.close() }
            }
        }

        // D-20: locking the Windows session (Win+L, idle lock, user switch) re-locks Parental Controls and Kids
        // settings without stopping playback the locked rules still allow.
        DisposableEffect(Unit) {
            val sessionLockMonitor = WindowsSessionLockMonitor.start {
                SwingUtilities.invokeLater { store.relockOnHostDeactivated() }
            }
            onDispose { sessionLockMonitor?.close() }
        }

        fun shutdownUiKeepDvrActive() {
            if (!shuttingDown.compareAndSet(false, true)) return
            isVisible = false
            popOutMultiViewWorkspace = false
            poppedOutTileIndices = emptySet()
            runCatching { rawPlaybackEngine.detachNativeWindow(0) }
            runCatching { mediaAndTaskbarBridge.clearTaskbarProgress(trayManager.windowRef) }
            runCatching { trayManager.uninstall() }
            // Run native mpv/COM/DB/artwork teardown off the AWT EDT to avoid Win32 HWND cross-thread deadlocks.
            Thread({
                runCatching {
                    kotlinx.coroutines.runBlocking {
                        store.flushShutdownStopReports(1_500L)
                    }
                }
                runCatching { rawPlaybackEngine.removeListener(volumeSyncListener) }
                runCatching { uiBridge.close() }
                runCatching { trayManager.finishPreferenceWrites() }
                runCatching { periodicSyncScheduler.stop() }
                runCatching { store.onCleared() }
                runCatching { appScope.cancel() }
                runCatching { dvrPlatform.close() }
                runCatching { mediaAndTaskbarBridge.close() }
                runCatching { afrManager.close() }
                runCatching { powerInhibitor.close() }
                runCatching { artworkHost.shutdown() }
                synchronized(dbLock) {
                    // Wait for a poll/nudge in flight before closing the database it writes through (the poller never
                    // takes dbLock, so awaiting it here cannot deadlock).
                    runCatching { dbInvalidator?.closeAndAwait() }
                    dbInvalidator = null
                    runCatching { dbWatchScope.cancel() }
                    runCatching { dbInstance?.close() }
                    dbInstance = null
                }
                runCatching { singleInstanceLock.close() }
                SwingUtilities.invokeLater { exitApplication() }
            }, "dialbird-desktop-shutdown").apply {
                isDaemon = false
                start()
            }
        }

        fun enterFullscreen() {
            if (isFullscreen) return
            preFullscreenPlacement = if (windowState.placement == WindowPlacement.Maximized) {
                WindowPlacement.Maximized
            } else {
                WindowPlacement.Floating
            }
            isFullscreen = true
            windowState.placement = WindowPlacement.Fullscreen
        }

        fun exitFullscreen() {
            if (!isFullscreen) return
            isFullscreen = false
            windowState.placement = preFullscreenPlacement
        }

        fun toggleFullscreen() {
            if (isFullscreen) exitFullscreen() else enterFullscreen()
        }

        fun toggleActiveSlotMute() {
            val tile = if (uiState.activeSection == NavSection.MULTI_VIEW && !uiState.singlePlayer.isSinglePlayerOpen) {
                uiState.multiView.availableAudioTile(uiState.multiView.audioPlayingTileIndex).takeIf { it >= 0 } ?: return
            } else 0
            val muted = uiBridge.toggleMuteSlot(tile)
            showVolumeOsd(if (muted) 0f else uiBridge.getMediaVolumeFraction())
        }

        fun togglePopOutMultiViewWorkspace() {
            if (uiState.activeSection == NavSection.MULTI_VIEW && uiState.multiView.tileChannels.isNotEmpty()) {
                popOutMultiViewWorkspace = !popOutMultiViewWorkspace
            }
        }

        fun togglePopOutTile(tileIndex: Int) {
            val tiles = uiState.multiView.tileChannels
            if (uiState.activeSection != NavSection.MULTI_VIEW || tileIndex !in tiles.indices) return
            poppedOutTileIndices = if (tileIndex in poppedOutTileIndices) {
                poppedOutTileIndices - tileIndex
            } else {
                poppedOutTileIndices + tileIndex
            }
        }

        // Prune popped-out Multi-View windows if Multi-View exits or tiles shrink.
        LaunchedEffect(uiState.activeSection, uiState.multiView.tileChannels.size) {
            val tileCount = uiState.multiView.tileChannels.size
            if (uiState.activeSection != NavSection.MULTI_VIEW || tileCount == 0) {
                popOutMultiViewWorkspace = false
                poppedOutTileIndices = emptySet()
            } else if (poppedOutTileIndices.any { it !in 0 until tileCount }) {
                poppedOutTileIndices = poppedOutTileIndices.filterTo(LinkedHashSet()) { it in 0 until tileCount }
            }
        }

        // Prevent OS display/system sleep during active playback off the AWT EDT.
        val playbackActive by remember {
            derivedStateOf {
                DesktopPowerInhibitor.shouldInhibitDesktopSleep(
                    state = uiState,
                    slots = playbackSlots,
                    popOutMultiViewActive = popOutMultiViewWorkspace || poppedOutTileIndices.isNotEmpty(),
                )
            }
        }
        val latestPlaybackActive by rememberUpdatedState(playbackActive)
        LaunchedEffect(powerInhibitor) {
            snapshotFlow { latestPlaybackActive }
                .distinctUntilChanged()
                .collect { active ->
                    powerInhibitor.updatePlaybackActive(active)
                }
        }

        // D-38: slot 0 is really playing (engine state, not just "player open"): a paused VOD or a live channel that
        // hide-to-tray stopped (D-16) is not, so it neither holds the global media keys nor publishes Playing.
        val slot0ActivelyPlaying = DesktopGlobalMediaKeys.isSlotActivelyPlaying(
            slot = playbackSlots[0],
            isPaused = uiState.singlePlayer.isPaused,
        )
        val latestSlot0ActivelyPlaying by rememberUpdatedState(slot0ActivelyPlaying)
        val latestWindowVisible by rememberUpdatedState(isVisible)
        // D-38: claim the hardware media keys system-wide only while playback is running, so Play/Pause/Next/Prev
        // keep working when another app has focus or the window is hidden to the tray with background live audio,
        // and other media apps get their keys back as soon as Dialbird pauses, stops or is suspended.
        val globalMediaKeys = remember {
            DesktopGlobalMediaKeys.createForCurrentOs { vkCode ->
                appScope.launch { DesktopMediaKeys.dispatch(store, vkCode) }
            }
        }
        DisposableEffect(globalMediaKeys) {
            onDispose { globalMediaKeys.close() }
        }
        LaunchedEffect(globalMediaKeys) {
            snapshotFlow {
                DesktopGlobalMediaKeys.shouldHoldMediaKeys(
                    isSinglePlayerOpen = uiState.singlePlayer.isSinglePlayerOpen,
                    isCasting = uiState.cast.isConnected,
                    isActivelyPlaying = latestSlot0ActivelyPlaying,
                )
            }
                .distinctUntilChanged()
                .collect { hold -> withContext(Dispatchers.IO) { globalMediaKeys.setActive(hold) } }
        }
        // D-38: OS media session (Windows SMTC): title in the media flyout / lock screen and its Play, Pause,
        // Stop, Next and Previous buttons (also Bluetooth headsets) routed back into the player.
        val systemMediaControls = remember {
            WindowsSystemMediaControls(
                onButton = { button ->
                    appScope.launch {
                        WindowsSystemMediaControls.dispatch(
                            store,
                            button,
                            isPlaying = latestSlot0ActivelyPlaying,
                            allowStart = DesktopGlobalMediaKeys.allowsStartFromMediaButton(
                                windowVisible = latestWindowVisible,
                                isActivelyPlaying = latestSlot0ActivelyPlaying,
                            ),
                        )
                    }
                },
            )
        }
        DisposableEffect(systemMediaControls) {
            onDispose { systemMediaControls.close() }
        }
        val mediaSessionState = WindowsSystemMediaControls.MediaState(
            active = uiState.singlePlayer.isSinglePlayerOpen && !uiState.cast.isConnected,
            title = uiState.singlePlayer.title,
            subtitle = uiState.singlePlayer.currentProgramTitle.ifBlank { uiState.singlePlayer.subtitle },
            isPlaying = slot0ActivelyPlaying,
            canSkip = uiState.singlePlayer.isLiveStream,
        )
        LaunchedEffect(systemMediaControls, primaryWindow, mediaSessionState) {
            systemMediaControls.update(primaryWindow, mediaSessionState)
        }

        // Sync Windows Display Auto Frame Rate (AFR) off-EDT; keep matched rate across brief pause/resume.
        val currentAfrRequest by rememberUpdatedState(
            WindowsDisplayAfrManager.AfrUpdateRequest(
                afrMode = uiState.afrMode,
                afrScope = uiState.afrScope,
                videoActive = uiState.singlePlayer.isSinglePlayerOpen &&
                    uiState.singlePlayer.errorMessage == null,
                isLiveStream = uiState.singlePlayer.isLiveStream,
                videoFpsFloat = playbackSlots[0]?.videoFpsFloat?.takeIf { it > 1f }
                    ?: uiState.singlePlayer.decodedFpsFloat,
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
            ),
        )
        LaunchedEffect(afrManager) {
            snapshotFlow { currentAfrRequest }
                .distinctUntilChanged()
                .collect { req ->
                    afrManager.updateForPlaybackAsync(req)
                }
        }

        // Keep ITaskbarList3 shell progress synced cleanly off the UI thread.
        LaunchedEffect(
            uiState.singlePlayer,
            uiState.vodDownloads,
            uiState.recordings,
            uiState.cast.isConnected,
            playbackSlots[0]?.isPlaying,
            playbackSlots[0]?.isBuffering,
            primaryWindow,
        ) {
            val win = primaryWindow
            val hasPeriodicWork = uiState.singlePlayer.isSinglePlayerOpen ||
                uiState.recordings.any { it.status == Recording.ACTIVE } ||
                uiState.vodDownloads.any { it.status == com.dialbird.app.data.db.VodDownloadEntity.STATUS_DOWNLOADING }
            while (true) {
                val slot0 = if (playbackEngine.hasSlot(0)) playbackEngine.acquireSlot(0) else null
                val posMs = slot0?.currentPositionMs()?.takeIf { it >= 0L } ?: 0L
                val durMs = slot0?.durationMs()?.takeIf { it > 0L } ?: 0L
                mediaAndTaskbarBridge.updateFromUiState(
                    window = win,
                    state = uiState,
                    playbackPositionMs = posMs,
                    playbackDurationMs = durMs,
                )
                if (!hasPeriodicWork) break
                delay(1_000L)
            }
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

        val activeTimeZone = remember(uiState.useDeviceLocalTimezone, uiState.manualTimezoneId, SystemTimeZoneRevision.current) {
            resolveDisplayTimeZone(uiState.useDeviceLocalTimezone, uiState.manualTimezoneId)
        }
        var systemDark by remember { mutableStateOf(true) }
        var minuteClockEpochMs by remember { mutableStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) {
            var lastTickMs = System.currentTimeMillis()
            while (true) {
                val now = System.currentTimeMillis()
                if (now - lastTickMs > 3L * 60_000L || now < lastTickMs) {
                    // Wall clock jumped (resume from sleep/hibernate or clock change): re-check zone and guide freshness.
                    withContext(Dispatchers.IO) { DesktopTimeZoneRefresher.refresh() }
                    periodicSyncScheduler.nudge()
                }
                lastTickMs = now
                minuteClockEpochMs = now
                val toNextMinute = (60_000L - (now % 60_000L)).coerceIn(1_000L, 60_000L)
                delay(toNextMinute)
            }
        }
        LaunchedEffect(uiState.themeMode) {
            if (!Platform.isWindows() || uiState.themeMode != AppThemeMode.SYSTEM) return@LaunchedEffect
            while (true) {
                val latestDark = withContext(Dispatchers.IO) { Win32WindowStyle.isSystemDarkMode() }
                if (latestDark != systemDark) {
                    systemDark = latestDark
                }
                delay(5_000L)
            }
        }
        LaunchedEffect(languageTagState.value) {
            withContext(Dispatchers.IO) {
                runSuspendCatching { strings.prewarm(languageTagState.value) }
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
                nowMs = minuteClockEpochMs,
                timeZone = activeTimeZone,
                lightStartMin = uiState.themeLightStartMin,
                darkStartMin = uiState.themeDarkStartMin,
                isTv = false,
            )
        }
        val activeLocale = remember(languageTagState.value) {
            DesktopAppLocale.resolve(languageTagState.value)
        }

        val activeCount = uiState.recordings.count { it.status == Recording.ACTIVE }
        val scheduledCount = uiState.recordings.count { it.status == Recording.SCHEDULED }

        // System Tray integration (Open Dialbird, Pause/Resume, Pop Out Multi-View, DVR summary, Close to Tray, Quit).
        DisposableEffect(Unit) {
            val installed = trayManager.install(
                onOpen = { raiseMainWindow() },
                onTogglePause = { appScope.launch { store.togglePauseSinglePlayer() } },
                onPopOutMultiView = { togglePopOutMultiViewWorkspace() },
                onQuit = { shutdownUiKeepDvrActive() },
                onToggleNativeHdrSurface = { enabled ->
                    preferNativeHdrSurface = Platform.isWindows() && enabled
                },
                // Only offer pairing when a DVR agent daemon can actually serve the LAN companion (D-21).
                onCopyPairingSecret = if (companionPairingSecret != null && dvrAgentAvailable) {
                    { DesktopTrayManager.copyTextToClipboard(companionPairingSecret) }
                } else {
                    null
                },
                initialLanguageTag = activeLocale.toLanguageTag(),
                copyPairingSecretVisible = uiState.enabledModules.effectiveDvr,
            )
            if (!installed && !isVisible) {
                isVisible = true
            }
            onDispose { trayManager.uninstall() }
        }
        LaunchedEffect(activeLocale) {
            trayManager.updateLocale(activeLocale.toLanguageTag())
        }
        LaunchedEffect(activeCount, scheduledCount) {
            trayManager.updateDvrSummary(activeCount, scheduledCount)
        }
        // The daemon (and so LAN pairing) stops while DVR is off: keep the tray item in step with the module toggle.
        LaunchedEffect(uiState.enabledModules.effectiveDvr) {
            trayManager.setCopyPairingSecretVisible(uiState.enabledModules.effectiveDvr)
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

        val activeDesktopStrings = remember(activeLocale) {
            DesktopUiStrings.forLanguageTag(activeLocale.toLanguageTag())
        }

        Window(
            onCloseRequest = {
                if (trayManager.resolveCloseBehavior() == DesktopTrayManager.CloseBehavior.HIDE_TO_TRAY) {
                    isVisible = false
                } else {
                    shutdownUiKeepDvrActive()
                }
            },
            visible = isVisible,
            state = windowState,
            title = "Dialbird",
            onPreviewKeyEvent = { ev ->
                when {
                    ev.type == KeyEventType.KeyDown && ev.key == Key.F11 -> {
                        toggleFullscreen()
                        true
                    }
                    ev.type == KeyEventType.KeyDown &&
                        ev.isAltPressed &&
                        (ev.key == Key.Enter || ev.key == Key.NumPadEnter) -> {
                        toggleFullscreen()
                        true
                    }
                    ev.type == KeyEventType.KeyDown && ev.key == Key.Escape && isFullscreen -> {
                        consumeNextEscapeKeyUp = true
                        exitFullscreen()
                        true
                    }
                    ev.type == KeyEventType.KeyUp && ev.key == Key.Escape && consumeNextEscapeKeyUp -> {
                        consumeNextEscapeKeyUp = false
                        true
                    }
                    ev.type == KeyEventType.KeyDown && ev.isCtrlPressed && ev.isShiftPressed && ev.key == Key.M -> {
                        togglePopOutMultiViewWorkspace()
                        true
                    }
                    ev.type == KeyEventType.KeyDown && ev.isCtrlPressed && ev.isShiftPressed && ev.key == Key.One -> {
                        togglePopOutTile(0)
                        true
                    }
                    ev.type == KeyEventType.KeyDown && ev.isCtrlPressed && ev.isShiftPressed && ev.key == Key.Two -> {
                        togglePopOutTile(1)
                        true
                    }
                    ev.type == KeyEventType.KeyDown && ev.isCtrlPressed && ev.isShiftPressed && ev.key == Key.Three -> {
                        togglePopOutTile(2)
                        true
                    }
                    ev.type == KeyEventType.KeyDown && ev.isCtrlPressed && ev.isShiftPressed && ev.key == Key.Four -> {
                        togglePopOutTile(3)
                        true
                    }
                    else -> false
                }
            },
        ) {
            LaunchedEffect(window) {
                primaryWindow = window
                trayManager.windowRef = window
                window.minimumSize = java.awt.Dimension(840, 540)
                window.iconImage = desktopWindowIcon
                store.onForegroundStart()
            }

            // A Windows/macOS time-zone change is only picked up when the JVM re-reads it: do that on focus.
            DisposableEffect(window) {
                val focusListener = object : java.awt.event.WindowAdapter() {
                    override fun windowGainedFocus(e: java.awt.event.WindowEvent?) {
                        DesktopTimeZoneRefresher.refresh()
                    }
                }
                window.addWindowFocusListener(focusListener)
                onDispose { window.removeWindowFocusListener(focusListener) }
            }

            // Optional minimize-to-tray when explicitly enabled and tray is available. A plain minimize keeps playing
            // but re-locks Parental Controls and Kids settings (D-20); hide-to-tray re-locks in onHostWindowHiddenToTray.
            DisposableEffect(window) {
                val stateListener = WindowStateListener { e ->
                    val iconified = (e.newState and Frame.ICONIFIED) != 0 && (e.oldState and Frame.ICONIFIED) == 0
                    if (iconified && trayManager.isInstalled && trayManager.isMinimizeToTrayEnabled()) {
                        SwingUtilities.invokeLater {
                            isVisible = false
                        }
                    } else if (iconified) {
                        store.relockOnHostDeactivated()
                    }
                }
                window.addWindowStateListener(stateListener)
                onDispose { window.removeWindowStateListener(stateListener) }
            }

            // Idle cursor auto-hide (~3s) during fullscreen playback; restores immediately on motion/key/exit fullscreen.
            val idleCursorController = remember { IdleCursorController() }
            val blankCursor = remember { IdleCursorController.createTransparentBlankCursor() }
            val isPlaybackActiveForCursor = uiState.singlePlayer.isSinglePlayerOpen ||
                (uiState.activeSection == NavSection.MULTI_VIEW && uiState.multiView.tileChannels.isNotEmpty())

            DisposableEffect(window, blankCursor) {
                if (GraphicsEnvironment.isHeadless()) {
                    onDispose { }
                } else {
                    val toolkit = Toolkit.getDefaultToolkit()
                    val awtListener = AWTEventListener { event ->
                        val src = event.source
                        val belongsToWindow = src === window ||
                            (src is java.awt.Component && SwingUtilities.getWindowAncestor(src) === window)
                        if (belongsToWindow) {
                            val wasHidden = idleCursorController.onUserActivity()
                            if (wasHidden) {
                                IdleCursorController.applyCursorHidden(window, blankCursor, hidden = false)
                            }
                        }
                    }
                    val mask = AWTEvent.MOUSE_MOTION_EVENT_MASK or
                        AWTEvent.MOUSE_EVENT_MASK or
                        AWTEvent.MOUSE_WHEEL_EVENT_MASK or
                        AWTEvent.KEY_EVENT_MASK
                    toolkit.addAWTEventListener(awtListener, mask)
                    onDispose {
                        toolkit.removeAWTEventListener(awtListener)
                        IdleCursorController.applyCursorHidden(window, blankCursor, hidden = false)
                    }
                }
            }

            LaunchedEffect(window, isFullscreen, isPlaybackActiveForCursor) {
                val shouldHideNow = idleCursorController.updatePlaybackContext(
                    fullscreen = isFullscreen,
                    playbackActive = isPlaybackActiveForCursor,
                )
                if (!isFullscreen || !isPlaybackActiveForCursor) {
                    IdleCursorController.applyCursorHidden(window, blankCursor, hidden = false)
                    return@LaunchedEffect
                }
                if (shouldHideNow) {
                    IdleCursorController.applyCursorHidden(window, blankCursor, hidden = true)
                } else {
                    IdleCursorController.applyCursorHidden(window, blankCursor, hidden = false)
                }
                while (true) {
                    val sleepMs = if (idleCursorController.isCursorHidden) {
                        500L
                    } else {
                        idleCursorController.remainingUntilHideMs().coerceAtLeast(100L)
                    }
                    delay(sleepMs)
                    if (!idleCursorController.isCursorHidden && idleCursorController.evaluate()) {
                        IdleCursorController.applyCursorHidden(window, blankCursor, hidden = true)
                    }
                }
            }

            // D-20: re-lock an unlocked parental / Kids-settings session after Settings > Parental Controls >
            // "Auto re-lock when idle" without keyboard or mouse input in any Dialbird window (default 10 min,
            // Off available). Video that is playing counts as activity; minimize, hide-to-tray and session lock re-lock
            // immediately regardless of this setting.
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
            // Only video that is actually playing holds the timer off: a paused, failed or stalled player (or a
            // Multi-View page whose tiles all failed) still re-locks, counting from when playback stopped.
            val idleRelockVideoPlaying = ParentalIdleRelockPolicy.isVideoPlaying(uiState)
            LaunchedEffect(uiState.parentalIdleRelockMinutes, idleRelockUnlocked, idleRelockVideoPlaying) {
                // Unlocking, changing the delay and pausing or ending playback all count as activity.
                lastUserActivityMs.set(monotonicNowMs())
                ParentalIdleRelockPolicy.runTimer(
                    minutes = uiState.parentalIdleRelockMinutes,
                    hasUnlockedState = idleRelockUnlocked,
                    playbackActive = idleRelockVideoPlaying,
                    nowMs = ::monotonicNowMs,
                    lastActivityMs = lastUserActivityMs::get,
                    relock = store::relockOnHostDeactivated,
                )
            }

            // Focused-window Win32 WH_KEYBOARD hook for hardware media keys (Play/Pause/Stop/Next/Prev),
            // since AWT maps Win32 VK_MEDIA_* (0xB0..0xB3) to VK_UNDEFINED rather than 176..179.
            DisposableEffect(window, store, isVisible) {
                val mediaHook = if (Platform.isWindows() && isVisible) {
                    Win32MediaKeyHook.install(window) { vkCode ->
                        appScope.launch { DesktopMediaKeys.dispatch(store, vkCode) }
                    }
                } else {
                    null
                }
                onDispose { mediaHook?.close() }
            }

            // Sync Win32 dark/light titlebar with Dialbird palette whenever window becomes visible.
            if (Platform.isWindows()) {
                LaunchedEffect(window, activePalette.isDark, isVisible) {
                    if (isVisible) {
                        Win32WindowStyle.applyTitlebarTheme(window, activePalette.isDark)
                    }
                }
            }

            val isMultiViewGridVisible by remember {
                derivedStateOf {
                    uiState.activeSection == NavSection.MULTI_VIEW &&
                        !uiState.singlePlayer.isSinglePlayerOpen &&
                        uiState.multiView.tileChannels.isNotEmpty()
                }
            }
            val currentDesktopStrings by rememberUpdatedState(activeDesktopStrings)
            val videoSurfaceRenderer = remember {
                @Composable { slotId: Int,
                              aspectMode: VideoAspectMode,
                              _: Boolean,
                              _: Boolean,
                              onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
                              modifier: Modifier ->
                    val poppedOut = isMultiViewGridVisible &&
                        (popOutMultiViewWorkspace || slotId in poppedOutTileIndices)
                    if (poppedOut) {
                        onBoundsChanged?.invoke(null)
                        DesktopPoppedOutSlotPlaceholder(
                            slotId = slotId,
                            desktopStrings = currentDesktopStrings,
                            onReturnToGrid = {
                                if (popOutMultiViewWorkspace && slotId !in poppedOutTileIndices) {
                                    popOutMultiViewWorkspace = false
                                } else {
                                    poppedOutTileIndices = poppedOutTileIndices - slotId
                                }
                            },
                            modifier = modifier,
                        )
                    } else {
                        WindowsLiveVideoSurface(
                            engine = rawPlaybackEngine,
                            slotId = slotId,
                            aspectMode = aspectMode,
                            onBoundsChanged = onBoundsChanged,
                            modifier = modifier,
                            preferNativeWid = preferNativeHdrSurface && slotId == 0 && uiState.singlePlayer.isSinglePlayerOpen,
                        )
                    }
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
                        val picked = uiBridge.pickDvrFolder(window)
                        val uriString = picked?.toURI()?.toString()
                        withContext(Dispatchers.Main) {
                            if (uriString != null) {
                                store.setDvrSafTreeUri(uriString)
                            }
                            callback(uriString)
                        }
                    }
                }
            }

            CompositionLocalProvider(
                LocalDesktopPrimaryWindow provides window,
                LocalDialbirdPlatformUi provides uiBridge,
                LocalPlatformArtworkHost provides artworkHost,
                LocalPlatformVideoSurface provides videoSurfaceRenderer,
                LocalPlatformSavedVideoSurface provides savedSurfaceRenderer,
                LocalSavedRecordingPlayerFactory provides savedPlayerFactory,
                LocalLaunchDvrFolderPicker provides folderPickerLauncher,
                LocalToggleFullscreen provides ::toggleFullscreen,
                LocalDesktopMuteToggle provides ::toggleActiveSlotMute,
                LocalPlatformExtraOssComponents provides WindowsPlatformUiBridge.DESKTOP_EXTRA_OSS_COMPONENTS,
                LocalIsTvDevice provides false,
                LocalCanForceOrientation provides false,
                LocalMinuteClockEpoch provides minuteClockEpochMs,
                LocalDialbirdLocale provides activeLocale,
            ) {
                ProvideAppResourceLocale(activeLocale) {
                    DialbirdAppTheme(
                        palette = activePalette,
                        locale = activeLocale,
                    ) {
                        val rootBg = if (uiState.singlePlayer.isSinglePlayerOpen) Color.Black else activePalette.canvas
                        val wheelVolumeEligible = uiState.singlePlayer.isSinglePlayerOpen ||
                            (uiState.activeSection == NavSection.MULTI_VIEW && uiState.multiView.tileChannels.isNotEmpty())
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(rootBg)
                                .desktopVolumeWheel(enabled = wheelVolumeEligible) { deltaY ->
                                    adjustVolumeFromWheelDelta(
                                        scrollDeltaY = deltaY,
                                        uiBridge = uiBridge,
                                    )?.also(::showVolumeOsd)
                                },
                        ) {
                            DialbirdRootApp(viewModel = store)

                            if (uiState.playerEngineUnavailable) {
                                val engineUnavailableText = remember(activeLocale) {
                                    strings.str(com.dialbird.app.vm.core.VmStringKey.ERR_PLAYER_ENGINE_UNAVAILABLE)
                                }
                                DesktopPlayerEngineUnavailableBanner(
                                    message = engineUnavailableText,
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(top = 12.dp, start = 16.dp, end = 16.dp),
                                )
                            }

                            if (uiState.activeSection == NavSection.MULTI_VIEW &&
                                uiState.multiView.tileChannels.isNotEmpty() &&
                                !uiState.singlePlayer.isSinglePlayerOpen
                            ) {
                                val focusedIdx = uiState.multiView.focusedTileIndex
                                    .coerceIn(0, uiState.multiView.tileChannels.lastIndex)
                                DesktopMultiViewPopOutBar(
                                    focusedTileIndex = focusedIdx,
                                    isTilePoppedOut = focusedIdx in poppedOutTileIndices,
                                    isWorkspacePoppedOut = popOutMultiViewWorkspace,
                                    desktopStrings = activeDesktopStrings,
                                    onTogglePopOutTile = { togglePopOutTile(focusedIdx) },
                                    onTogglePopOutWorkspace = { togglePopOutMultiViewWorkspace() },
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .padding(16.dp),
                                )
                            }

                            volumeOsdPercent?.let { pct ->
                                DesktopVolumeOsdPill(
                                    volumePercent = pct,
                                    desktopStrings = activeDesktopStrings,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(top = 24.dp, end = 24.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Pop-out Multi-View Workspace window synced with shared DialbirdStore & playback slots.
        if (popOutMultiViewWorkspace &&
            uiState.activeSection == NavSection.MULTI_VIEW &&
            !uiState.singlePlayer.isSinglePlayerOpen &&
            uiState.multiView.tileChannels.isNotEmpty()
        ) {
            val mv = uiState.multiView
            val workspaceWindowState = rememberWindowState(width = 1120.dp, height = 660.dp)
            Window(
                onCloseRequest = { popOutMultiViewWorkspace = false },
                state = workspaceWindowState,
                title = activeDesktopStrings.workspaceWindowTitle(mv.tileChannels.size),
            ) {
                LaunchedEffect(window) {
                    window.minimumSize = java.awt.Dimension(640, 380)
                    window.iconImage = desktopWindowIcon
                }
                if (Platform.isWindows()) {
                    LaunchedEffect(window, activePalette.isDark) {
                        Win32WindowStyle.applyTitlebarTheme(window, activePalette.isDark)
                    }
                }
                CompositionLocalProvider(LocalDialbirdLocale provides activeLocale) {
                    ProvideAppResourceLocale(activeLocale) {
                        DialbirdAppTheme(palette = activePalette, locale = activeLocale) {
                            PopOutMultiViewWorkspaceContent(
                                tileChannels = mv.tileChannels,
                                focusedTileIndex = mv.focusedTileIndex,
                                audioPlayingTileIndex = mv.audioPlayingTileIndex,
                                tileErrors = mv.tileErrors,
                                playbackSlots = playbackSlots,
                                playbackEngine = rawPlaybackEngine,
                                poppedOutTileIndices = poppedOutTileIndices,
                                desktopStrings = activeDesktopStrings,
                                onReturnTile = { poppedOutTileIndices = poppedOutTileIndices - it },
                                onFocusTile = { store.focusMultiViewTile(it) },
                                onPromoteTile = {
                                    popOutMultiViewWorkspace = false
                                    store.promoteMultiViewTileToFullscreen(it)
                                },
                                onScrollVolume = { deltaY ->
                                    adjustVolumeFromWheelDelta(deltaY, uiBridge)?.also(::showVolumeOsd)
                                },
                                volumeOsdPercent = volumeOsdPercent,
                            )
                        }
                    }
                }
            }
        }

        // Individual Pop-out Multi-View Tile windows synced with shared DialbirdStore & slot [tileIdx].
        if (!uiState.singlePlayer.isSinglePlayerOpen && uiState.activeSection == NavSection.MULTI_VIEW) {
            for (tileIdx in poppedOutTileIndices.sorted()) {
                val channel = uiState.multiView.tileChannels.getOrNull(tileIdx) ?: continue
                key(tileIdx) {
                    val tileWindowState = rememberWindowState(width = 720.dp, height = 430.dp)
                    Window(
                        onCloseRequest = { poppedOutTileIndices = poppedOutTileIndices - tileIdx },
                        state = tileWindowState,
                        title = activeDesktopStrings.tileWindowTitle(channel.title, tileIdx + 1),
                    ) {
                        LaunchedEffect(window) {
                            window.minimumSize = java.awt.Dimension(400, 250)
                            window.iconImage = desktopWindowIcon
                        }
                        if (Platform.isWindows()) {
                            LaunchedEffect(window, activePalette.isDark) {
                                Win32WindowStyle.applyTitlebarTheme(window, activePalette.isDark)
                            }
                        }
                        CompositionLocalProvider(LocalDialbirdLocale provides activeLocale) {
                            ProvideAppResourceLocale(activeLocale) {
                                DialbirdAppTheme(palette = activePalette, locale = activeLocale) {
                                    PopOutMultiViewTileContent(
                                        tileIndex = tileIdx,
                                        channel = channel,
                                        isFocusedAudio = uiState.multiView.audioPlayingTileIndex == tileIdx,
                                        errorMessage = uiState.multiView.tileErrors[tileIdx],
                                        slotState = playbackSlots[tileIdx],
                                        playbackEngine = rawPlaybackEngine,
                                        desktopStrings = activeDesktopStrings,
                                        onFocusAudio = { store.focusMultiViewTile(tileIdx) },
                                        onPromoteFullscreen = {
                                            poppedOutTileIndices = poppedOutTileIndices - tileIdx
                                            store.promoteMultiViewTileToFullscreen(tileIdx)
                                        },
                                        onScrollVolume = { deltaY ->
                                            adjustVolumeFromWheelDelta(deltaY, uiBridge)?.also(::showVolumeOsd)
                                        },
                                        volumeOsdPercent = volumeOsdPercent,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun adjustVolumeFromWheelDelta(
    scrollDeltaY: Float,
    uiBridge: WindowsPlatformUiBridge,
    stepFraction: Float = WindowsPlatformUiBridge.WHEEL_VOLUME_STEP_FRACTION,
): Float? {
    if (scrollDeltaY == 0f || scrollDeltaY.isNaN()) return null
    val delta = if (scrollDeltaY < 0f) stepFraction else -stepFraction
    return uiBridge.adjustMediaVolumeByStep(delta)
}

private fun Modifier.desktopVolumeWheel(
    enabled: Boolean = true,
    onScrollDelta: (Float) -> Any?,
): Modifier = pointerInput(enabled, onScrollDelta) {
    if (!enabled) return@pointerInput
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            if (event.type == PointerEventType.Scroll) {
                val unconsumed = event.changes.firstOrNull { !it.isConsumed && it.scrollDelta.y != 0f }
                if (unconsumed != null) {
                    if (onScrollDelta(unconsumed.scrollDelta.y) != null) {
                        unconsumed.consume()
                    }
                }
            }
        }
    }
}

private data class DesktopUiStrings(
    val mutedZero: String,
    val volumeFmt: (Int) -> String,
    val returnTileFmt: (Int) -> String,
    val popOutTileFmt: (Int) -> String,
    val closePopOutGrid: String,
    val popOutGrid: String,
    val tilePoppedOutFmt: (Int) -> String,
    val returnToGrid: String,
    val audioActive: String,
    val clickForAudio: String,
    val workspaceWindowTitle: (Int) -> String,
    val tileWindowTitle: (String, Int) -> String,
) {
    companion object {
        fun forLanguageTag(rawTag: String): DesktopUiStrings {
            val norm = DialbirdLocales.normalizeTag(rawTag).lowercase()
            return when {
                norm.startsWith("es") -> DesktopUiStrings(
                    mutedZero = "Silenciado (0%)",
                    volumeFmt = { "Volumen $it%" },
                    returnTileFmt = { "Devolver mosaico $it" },
                    popOutTileFmt = { "Desacoplar mosaico $it" },
                    closePopOutGrid = "Cerrar cuadrícula externa",
                    popOutGrid = "Desacoplar cuadrícula",
                    tilePoppedOutFmt = { "Mosaico $it — Desacoplado" },
                    returnToGrid = "Volver a la cuadrícula",
                    audioActive = "AUDIO",
                    clickForAudio = "CLIC PARA AUDIO",
                    workspaceWindowTitle = { "Dialbird — Multivista ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (Mosaico $idx)" },
                )
                norm.startsWith("zh") -> DesktopUiStrings(
                    mutedZero = "已静音 (0%)",
                    volumeFmt = { "音量 $it%" },
                    returnTileFmt = { "还原分屏 $it" },
                    popOutTileFmt = { "弹出分屏 $it" },
                    closePopOutGrid = "关闭弹出多画面",
                    popOutGrid = "弹出多画面网格",
                    tilePoppedOutFmt = { "分屏 $it — 已弹出" },
                    returnToGrid = "返回网格",
                    audioActive = "音频",
                    clickForAudio = "点击切换音频",
                    workspaceWindowTitle = { "Dialbird — 多画面 ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (分屏 $idx)" },
                )
                norm.startsWith("hi") -> DesktopUiStrings(
                    mutedZero = "म्यूट (0%)",
                    volumeFmt = { "वॉल्यूम $it%" },
                    returnTileFmt = { "टाइल $it वापस करें" },
                    popOutTileFmt = { "टाइल $it पॉप-आउट करें" },
                    closePopOutGrid = "पॉप-आउट ग्रिड बंद करें",
                    popOutGrid = "ग्रिड पॉप-आउट करें",
                    tilePoppedOutFmt = { "टाइल $it — पॉप-आउट" },
                    returnToGrid = "ग्रिड पर लौटें",
                    audioActive = "ऑडियो",
                    clickForAudio = "ऑडियो के लिए क्लिक करें",
                    workspaceWindowTitle = { "Dialbird — मल्टी-व्यू ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (टाइल $idx)" },
                )
                norm.startsWith("ar") -> DesktopUiStrings(
                    mutedZero = "مكتوم (0%)",
                    volumeFmt = { "مستوى الصوت $it%" },
                    returnTileFmt = { "إرجاع الإطار $it" },
                    popOutTileFmt = { "فصل الإطار $it" },
                    closePopOutGrid = "إغلاق الشبكة المنبثقة",
                    popOutGrid = "فصل الشبكة",
                    tilePoppedOutFmt = { "الإطار $it — نافذة منفصلة" },
                    returnToGrid = "العودة إلى الشبكة",
                    audioActive = "صوت",
                    clickForAudio = "انقر للصوت",
                    workspaceWindowTitle = { "Dialbird — العرض المتعدد ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (الإطار $idx)" },
                )
                norm.startsWith("pt") -> DesktopUiStrings(
                    mutedZero = "Sem som (0%)",
                    volumeFmt = { "Volume $it%" },
                    returnTileFmt = { "Recolocar bloco $it" },
                    popOutTileFmt = { "Destacar bloco $it" },
                    closePopOutGrid = "Fechar grade destacada",
                    popOutGrid = "Destacar grade",
                    tilePoppedOutFmt = { "Bloco $it — Destacado" },
                    returnToGrid = "Voltar para a grade",
                    audioActive = "ÁUDIO",
                    clickForAudio = "CLIQUE PARA ÁUDIO",
                    workspaceWindowTitle = { "Dialbird — Multivisualização ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (Bloco $idx)" },
                )
                norm.startsWith("fr") -> DesktopUiStrings(
                    mutedZero = "Muet (0%)",
                    volumeFmt = { "Volume $it%" },
                    returnTileFmt = { "Rattacher la vignette $it" },
                    popOutTileFmt = { "Détacher la vignette $it" },
                    closePopOutGrid = "Fermer la grille détachée",
                    popOutGrid = "Détacher la grille",
                    tilePoppedOutFmt = { "Vignette $it — Détachée" },
                    returnToGrid = "Revenir à la grille",
                    audioActive = "AUDIO",
                    clickForAudio = "CLIQUER POUR L'AUDIO",
                    workspaceWindowTitle = { "Dialbird — Multi-Vues ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (Vignette $idx)" },
                )
                else -> DesktopUiStrings(
                    mutedZero = "Muted (0%)",
                    volumeFmt = { "Volume $it%" },
                    returnTileFmt = { "Return Tile $it" },
                    popOutTileFmt = { "Pop Out Tile $it" },
                    closePopOutGrid = "Close Pop-Out Grid",
                    popOutGrid = "Pop Out Grid",
                    tilePoppedOutFmt = { "Tile $it — Popped out" },
                    returnToGrid = "Return to Grid",
                    audioActive = "AUDIO",
                    clickForAudio = "CLICK FOR AUDIO",
                    workspaceWindowTitle = { "Dialbird — Multi-View ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (Tile $idx)" },
                )
            }
        }
    }
}

@Composable
private fun DesktopVolumeOsdPill(
    volumePercent: Int,
    desktopStrings: DesktopUiStrings,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    val clamped = volumePercent.coerceIn(0, 100)
    Column(
        modifier = modifier
            .width(164.dp)
            .clip(shape)
            .background(Color(0xDE0A110E))
            .border(1.dp, Color(0x55DCAF4A), shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = if (clamped == 0) desktopStrings.mutedZero else desktopStrings.volumeFmt(clamped),
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color(0x33FFFFFF)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped / 100f)
                    .fillMaxHeight()
                    .background(DialbirdGold),
            )
        }
    }
}

/** D-25: persistent (non-expiring) notice that the libmpv video engine could not be loaded/started. */
@Composable
private fun DesktopPlayerEngineUnavailableBanner(
    message: String,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .widthIn(max = 760.dp)
            .clip(shape)
            .background(Color(0xF0301010))
            .border(1.dp, Color(0xAAE57373), shape)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text = message,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun DesktopMultiViewPopOutBar(
    focusedTileIndex: Int,
    isTilePoppedOut: Boolean,
    isWorkspacePoppedOut: Boolean,
    desktopStrings: DesktopUiStrings,
    onTogglePopOutTile: () -> Unit,
    onTogglePopOutWorkspace: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .background(Color(0xD80A110E))
            .border(1.dp, Color(0x47A5B2AA), shape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DesktopPopOutButton(
            label = if (isTilePoppedOut) desktopStrings.returnTileFmt(focusedTileIndex + 1) else desktopStrings.popOutTileFmt(focusedTileIndex + 1),
            active = isTilePoppedOut,
            onClick = onTogglePopOutTile,
        )
        DesktopPopOutButton(
            label = if (isWorkspacePoppedOut) desktopStrings.closePopOutGrid else desktopStrings.popOutGrid,
            active = isWorkspacePoppedOut,
            onClick = onTogglePopOutWorkspace,
        )
    }
}

@Composable
private fun DesktopPopOutButton(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val pillShape = RoundedCornerShape(7.dp)
    val borderColor = if (active) DialbirdGold else Color(0x47A5B2AA)
    val fillColor = if (active) Color(0x33DCAF4A) else Color(0xAA131C18)
    Box(
        modifier = Modifier
            .clip(pillShape)
            .background(fillColor)
            .border(1.dp, borderColor, pillShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = if (active) DialbirdGold else Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun DesktopPoppedOutSlotPlaceholder(
    slotId: Int,
    desktopStrings: DesktopUiStrings,
    onReturnToGrid: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .background(Color(0xFF0A110E))
            .border(1.dp, Color(0x47DCAF4A), RoundedCornerShape(6.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(12.dp),
        ) {
            Text(
                text = desktopStrings.tilePoppedOutFmt(slotId + 1),
                color = DialbirdGold,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            DesktopPopOutButton(
                label = desktopStrings.returnToGrid,
                active = true,
                onClick = onReturnToGrid,
            )
        }
    }
}

@Composable
private fun PopOutMultiViewWorkspaceContent(
    tileChannels: List<ChannelEntity>,
    focusedTileIndex: Int,
    audioPlayingTileIndex: Int,
    tileErrors: Map<Int, String>,
    playbackSlots: Map<Int, PlayerSlotState>,
    playbackEngine: LibMpvPlaybackEngine,
    poppedOutTileIndices: Set<Int>,
    desktopStrings: DesktopUiStrings,
    onReturnTile: (Int) -> Unit,
    onFocusTile: (Int) -> Unit,
    onPromoteTile: (Int) -> Unit,
    onScrollVolume: (Float) -> Any?,
    volumeOsdPercent: Int?,
) {
    val rows = if (tileChannels.size <= 2) {
        listOf(tileChannels.indices.toList())
    } else {
        tileChannels.indices.toList().chunked(2)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .desktopVolumeWheel(onScrollDelta = onScrollVolume),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            rows.forEach { rowIndices ->
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    rowIndices.forEach { idx ->
                        val ch = tileChannels[idx]
                        if (idx in poppedOutTileIndices) {
                            DesktopPoppedOutSlotPlaceholder(
                                slotId = idx,
                                desktopStrings = desktopStrings,
                                onReturnToGrid = { onReturnTile(idx) },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        } else {
                            PopOutMultiViewTileSurface(
                                tileIndex = idx,
                                channel = ch,
                                isFocused = idx == focusedTileIndex,
                                isAudio = idx == audioPlayingTileIndex && idx !in tileErrors,
                                errorMessage = tileErrors[idx],
                                slotState = playbackSlots[idx],
                                playbackEngine = playbackEngine,
                                desktopStrings = desktopStrings,
                                onClick = { onFocusTile(idx) },
                                onDoubleClick = { onPromoteTile(idx) },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
                }
            }
        }
        volumeOsdPercent?.let { pct ->
            DesktopVolumeOsdPill(
                volumePercent = pct,
                desktopStrings = desktopStrings,
                modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
            )
        }
    }
}

@Composable
private fun PopOutMultiViewTileContent(
    tileIndex: Int,
    channel: ChannelEntity,
    isFocusedAudio: Boolean,
    errorMessage: String?,
    slotState: PlayerSlotState?,
    playbackEngine: LibMpvPlaybackEngine,
    desktopStrings: DesktopUiStrings,
    onFocusAudio: () -> Unit,
    onPromoteFullscreen: () -> Unit,
    onScrollVolume: (Float) -> Any?,
    volumeOsdPercent: Int?,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .desktopVolumeWheel(onScrollDelta = onScrollVolume),
    ) {
        PopOutMultiViewTileSurface(
            tileIndex = tileIndex,
            channel = channel,
            isFocused = isFocusedAudio,
            isAudio = isFocusedAudio && errorMessage == null,
            errorMessage = errorMessage,
            slotState = slotState,
            playbackEngine = playbackEngine,
            desktopStrings = desktopStrings,
            onClick = onFocusAudio,
            onDoubleClick = onPromoteFullscreen,
            modifier = Modifier.fillMaxSize(),
        )
        volumeOsdPercent?.let { pct ->
            DesktopVolumeOsdPill(
                volumePercent = pct,
                desktopStrings = desktopStrings,
                modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
            )
        }
    }
}

@Composable
private fun PopOutMultiViewTileSurface(
    tileIndex: Int,
    channel: ChannelEntity,
    isFocused: Boolean,
    isAudio: Boolean,
    errorMessage: String?,
    slotState: PlayerSlotState?,
    playbackEngine: LibMpvPlaybackEngine,
    desktopStrings: DesktopUiStrings,
    onClick: () -> Unit,
    onDoubleClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor = when {
        isAudio -> DialbirdGold
        isFocused -> DialbirdLiveGreen
        else -> Color(0x33A5B2AA)
    }
    val showPicture = slotState != null &&
        slotState.firstFrameRendered &&
        slotState.status != SlotPlaybackStatus.ERROR &&
        slotState.channelId == channel.channelId
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black)
            .border(2.dp, borderColor, RoundedCornerShape(6.dp))
            .pointerInput(tileIndex) {
                detectTapGestures(
                    onTap = { onClick() },
                    onDoubleTap = { onDoubleClick() },
                )
            },
    ) {
        if (showPicture) {
            WindowsLiveVideoSurface(
                engine = playbackEngine,
                slotId = tileIndex,
                aspectMode = VideoAspectMode.FIT,
                onBoundsChanged = null,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (errorMessage != null) {
            Text(
                text = errorMessage,
                color = Color(0xFFFCA5A5),
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center).padding(16.dp),
            )
        }
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color(0xB8070B09))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${tileIndex + 1}. ${channel.title}",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (isAudio) desktopStrings.audioActive else desktopStrings.clickForAudio,
                color = if (isAudio) DialbirdGold else Color(0xFFA5B2AA),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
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

private class Win32MediaKeyHook private constructor(
    private val hhook: WinUser.HHOOK,
    @Suppress("unused") private val procRef: KeyboardHookProc,
) : java.io.Closeable {

    private interface KeyboardHookProc : WinUser.HOOKPROC {
        fun callback(nCode: Int, wParam: WinDef.WPARAM, lParam: WinDef.LPARAM): WinDef.LRESULT
    }

    override fun close() {
        if (Platform.isWindows()) {
            runCatching { User32.INSTANCE.UnhookWindowsHookEx(hhook) }
        }
    }

    companion object {
        const val VK_MEDIA_NEXT_TRACK = 0xB0
        const val VK_MEDIA_PREV_TRACK = 0xB1
        const val VK_MEDIA_STOP = 0xB2
        const val VK_MEDIA_PLAY_PAUSE = 0xB3
        private const val HC_ACTION = 0

        fun install(window: java.awt.Window, onMediaKey: (Int) -> Unit): Win32MediaKeyHook? {
            if (!Platform.isWindows() || !window.isDisplayable) return null
            val hwndPtr = runCatching { Native.getWindowPointer(window) }.getOrNull() ?: return null
            val hwnd = WinDef.HWND(hwndPtr)
            val user32 = User32.INSTANCE
            val threadId = user32.GetWindowThreadProcessId(hwnd, null)
            if (threadId == 0) return null

            var hookHandle: WinUser.HHOOK? = null
            val proc = object : KeyboardHookProc {
                override fun callback(nCode: Int, wParam: WinDef.WPARAM, lParam: WinDef.LPARAM): WinDef.LRESULT {
                    if (nCode == HC_ACTION) {
                        val flags = lParam.toLong()
                        val isKeyDown = (flags and (1L shl 31)) == 0L
                        val wasUp = (flags and (1L shl 30)) == 0L
                        if (isKeyDown && wasUp) {
                            val vk = wParam.toInt()
                            if (vk in VK_MEDIA_NEXT_TRACK..VK_MEDIA_PLAY_PAUSE) {
                                onMediaKey(vk)
                            }
                        }
                    }
                    return user32.CallNextHookEx(hookHandle, nCode, wParam, lParam)
                }
            }
            hookHandle = user32.SetWindowsHookEx(WinUser.WH_KEYBOARD, proc, null, threadId)
            return hookHandle?.let { Win32MediaKeyHook(it, proc) }
        }
    }
}

/** Monotonic milliseconds (immune to wall-clock changes) for inactivity timers. */
private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L
