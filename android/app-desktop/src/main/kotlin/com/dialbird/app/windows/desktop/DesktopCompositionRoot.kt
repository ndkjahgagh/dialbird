package com.dialbird.app.windows.desktop

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.forgetCachedCompanionServerIdentity
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.CrossProcessRecordingInvalidator
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DesktopAppLocale
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.data.db.deviceConnectionBudget
import com.dialbird.app.ui.JvmPlatformArtworkHost
import com.dialbird.app.ui.SavedRecordingPlayerFactory
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.core.InProcessPeriodicSyncScheduler
import com.dialbird.app.vm.core.JvmJellyfinPlatform
import com.dialbird.app.vm.core.JvmMultiViewPlatform
import com.dialbird.app.vm.core.LazyRoomReminderStore
import com.dialbird.app.vm.core.PlaybackServiceHook
import com.dialbird.app.vm.core.PreferencesSportsPrefs
import com.dialbird.app.vm.core.PreferencesSyncPrefs
import com.dialbird.app.vm.core.TvHomeHook
import com.dialbird.app.windows.agent.DesktopDvrAgentLauncher
import com.dialbird.app.windows.agent.DesktopDvrSchedulers
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.agent.WindowsTaskScheduler
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import com.sun.jna.Platform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.SystemTray
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

internal const val PREF_WIN_X = "win_bounds_x"
internal const val PREF_WIN_Y = "win_bounds_y"
internal const val PREF_WIN_W = "win_bounds_w"
internal const val PREF_WIN_H = "win_bounds_h"
internal const val PREF_WIN_MAX = "win_bounds_maximized"
private const val EXTRA_EPG_SCOPE_PREFS_FILE = "extra-epg-scope.json"
private const val DESKTOP_AUTO_DVR_INITIAL_DELAY_MS = 10L * 60_000L
private const val DESKTOP_AUTO_DVR_INTERVAL_MS = 6L * 60L * 60_000L

internal data class SavedWindowBounds(
    val position: WindowPosition,
    val widthDp: Int,
    val heightDp: Int,
    val maximized: Boolean,
)

internal data class WindowBoundsSnapshot(
    val placement: WindowPlacement,
    val x: Int?,
    val y: Int?,
    val w: Int,
    val h: Int,
)

internal fun loadInitialWindowBounds(prefs: WindowsPreferencesStore): SavedWindowBounds {
    val displays = runCatching {
        val environment = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val primary = environment.defaultScreenDevice
        environment.screenDevices.sortedByDescending { it == primary }.mapNotNull {
            DesktopMainWindowPolicies.usableBoundsForConfig(it.defaultConfiguration)
        }
    }.getOrDefault(emptyList())
    return restoreDesktopWindowBounds(
        x = if (prefs.contains(PREF_WIN_X)) prefs.getInt(PREF_WIN_X) else null,
        y = if (prefs.contains(PREF_WIN_Y)) prefs.getInt(PREF_WIN_Y) else null,
        width = prefs.getInt(PREF_WIN_W, 1360),
        height = prefs.getInt(PREF_WIN_H, 820),
        maximized = prefs.getBoolean(PREF_WIN_MAX, false),
        displays = displays,
    )
}

internal fun restoreDesktopWindowBounds(
    x: Int?,
    y: Int?,
    width: Int,
    height: Int,
    maximized: Boolean,
    displays: List<Rectangle>,
): SavedWindowBounds {
    val screens = displays.filter { it.width > 0 && it.height > 0 }
    val saved = if (x != null && y != null) Rectangle(x, y, width, height) else null
    // Restore to the work area containing most of the window. The upper left corner can
    // be above the taskbar or just across a seam between two differently scaled displays.
    val match = saved?.let { bounds ->
        screens.mapNotNull { screen ->
            val overlap = screen.intersection(bounds)
            if (overlap.width < 120 || overlap.height < 120) null
            else screen to (overlap.width.toLong() * overlap.height)
        }.maxByOrNull { it.second }?.first
    }
    val target = match ?: screens.firstOrNull()
    val w = width.coerceAtLeast(840).coerceAtMost(target?.width ?: 3840)
    val h = height.coerceAtLeast(540).coerceAtMost(target?.height ?: 2160)
    val pos = if (match != null) {
        WindowPosition(
            saved.x.coerceIn(match.x, match.x + match.width - w).dp,
            saved.y.coerceIn(match.y, match.y + match.height - h).dp,
        )
    } else WindowPosition.PlatformDefault
    return SavedWindowBounds(pos, w, h, maximized)
}

/**
 * Fail-closed holder for DVR companion pairing secret and native agent availability resolved off
 * the pre-window startup path on [Dispatchers.IO]. Starts unavailable (`null` / `false`) until
 * off-EDT resolution completes so keyring/vault I/O and agent discovery never stall first frame.
 */
internal class DeferredCompanionPairingState(
    private val isPackaged: Boolean,
    private val secretLoader: () -> String?,
    private val commandLoader: () -> Pair<String, List<String>>?,
    private val secretRotator: () -> String = { throw UnsupportedOperationException("Pairing reset is unavailable") },
    private val onResolved: () -> Unit = {},
) {
    internal data class Snapshot(
        val pairingSecret: String? = null,
        val dvrAgentAvailable: Boolean = false,
        val secretResolved: Boolean = false,
    ) {
        val isCopyReady: Boolean get() = pairingSecret != null && dvrAgentAvailable
    }

    private val snapshotRef = AtomicReference(Snapshot())
    private val commandLock = Any()
    private val secretLock = Any()
    @Volatile private var commandResolved = false
    @Volatile private var cachedCommand: Pair<String, List<String>>? = null
    private val inFlightLoad = AtomicReference<CompletableFuture<Snapshot>?>(null)

    val snapshot: Snapshot get() = snapshotRef.get()
    val companionPairingSecret: String? get() = snapshotRef.get().pairingSecret
    val dvrAgentAvailable: Boolean get() = snapshotRef.get().dvrAgentAvailable
    val isCopyReady: Boolean get() = snapshotRef.get().isCopyReady

    /** Resolves and caches the native DVR agent launcher command at most once (safe to call off-EDT). */
    fun resolveDvrAgentCommand(): Pair<String, List<String>>? {
        if (commandResolved) return cachedCommand
        val resolved = commandLoader()
        synchronized(commandLock) {
            if (!commandResolved) {
                cachedCommand = resolved
                commandResolved = true
            }
            return cachedCommand
        }
    }

    /**
     * Resolves pairing secret and native agent availability off-EDT.
     * Single-flight guarded so concurrent callers await the shared in-flight resolution rather than
     * observing a stale unloaded snapshot; if a prior attempt returned a `null` secret (e.g. keyring
     * temporarily unavailable), a later explicit call (such as enabling DVR) may retry.
     */
    fun ensureLoaded(): Snapshot {
        while (true) {
            val current = snapshotRef.get()
            if (current.secretResolved && current.pairingSecret != null) {
                return current
            }
            val existing = inFlightLoad.get()
            if (existing != null) {
                return try {
                    existing.get()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    snapshotRef.get()
                } catch (_: Throwable) {
                    snapshotRef.get()
                }
            }
            val mine = CompletableFuture<Snapshot>()
            if (!inFlightLoad.compareAndSet(null, mine)) continue
            return try {
                val agentCmd = resolveDvrAgentCommand()
                val available = isPackaged || agentCmd != null
                val next = synchronized(secretLock) {
                    Snapshot(
                        pairingSecret = snapshotRef.get().pairingSecret ?: secretLoader(),
                        dvrAgentAvailable = available,
                        secretResolved = true,
                    ).also(snapshotRef::set)
                }
                onResolved()
                mine.complete(next)
                next
            } catch (t: Throwable) {
                mine.completeExceptionally(t)
                throw t
            } finally {
                inFlightLoad.compareAndSet(mine, null)
            }
        }
    }

    /**
     * Replaces the pairing secret and revokes every paired device. Blocking; call off-EDT. The cached secret is dropped
     * first, so the old one can never be copied afterwards. Also refreshes agent availability and resolution flags so
     * resetting before [ensureLoaded] still produces a copy-ready snapshot. If rotation fails, whatever the vault still
     * holds is reloaded (`null` when it cannot be read) and this returns false.
     */
    fun resetPairing(): Boolean {
        val agentCmd = resolveDvrAgentCommand()
        val available = isPackaged || agentCmd != null
        val rotated = synchronized(secretLock) {
            snapshotRef.updateAndGet {
                it.copy(
                    pairingSecret = null,
                    dvrAgentAvailable = available,
                    secretResolved = true,
                )
            }
            val fresh = try {
                secretRotator().takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                System.err.println("DialbirdDesktop: LAN DVR pairing reset failed (${e.javaClass.simpleName}).")
                null
            }
            val current = fresh ?: secretLoader()
            snapshotRef.updateAndGet {
                it.copy(
                    pairingSecret = current,
                    dvrAgentAvailable = available,
                    secretResolved = true,
                )
            }
            fresh != null
        }
        onResolved()
        return rotated
    }
}

/**
 * Revokes every paired device and returns the new pairing secret. Also replaces a TLS key vault that can no longer be
 * decrypted, without which the companion server cannot start. The server picks up the new certificate by itself.
 */
internal fun resetCompanionPairing(store: WindowsTlsKeyStore): String {
    val secret = store.rotateCompanionPairingSecret(clearClients = true)
    if (store.replaceUnreadableTlsKeyVault()) {
        store.registerGlobally()
        forgetCachedCompanionServerIdentity()
        PairingTls.loadOrCreateCompanionServerIdentity()
    }
    return secret
}

/**
 * Composition root for Dialbird Desktop (VP3-DSK-01).
 * Owns single-instance coordination, cross-process sync lease, database/invalidator,
 * stores, engines, OS bridges, and ordered off-EDT shutdown.
 */
internal class DesktopAppServices(
    val paths: WindowsPlatformPaths,
    val desktopPaths: DesktopPlatformPaths,
    val singleInstanceLock: DesktopSingleInstanceCoordinator?,
    val pendingRaiseBeforeUiReady: AtomicBoolean,
    val raiseExistingWindowCallback: AtomicReference<(() -> Unit)?>,
    val guiSyncLease: DesktopGuiSyncLease,
    val guiSyncLeaseScope: CoroutineScope,
    val dbWatchScope: CoroutineScope,
    private val recordingInvalidatorRef: AtomicReference<CrossProcessRecordingInvalidator?>,
    private val shutdownStarted: AtomicBoolean,
    private val companionPairingState: DeferredCompanionPairingState,
    val prefs: WindowsPreferencesStore,
    val appScope: CoroutineScope,
    val localMediaAccessRegistry: DesktopLocalMediaAccessRegistry,
    val localMediaPlatform: DesktopLocalMediaPlatform,
    val rawPlaybackEngine: LibMpvPlaybackEngine,
    val playbackEngine: DesktopPlaybackEngine,
    val initialNativeHdrSurface: Boolean,
    val languageTagState: MutableState<String>,
    val strings: ComposeResourceStrings,
    val artworkHost: JvmPlatformArtworkHost,
    val dvrPlatform: WindowsRecordingScheduler,
    val periodicSyncScheduler: InProcessPeriodicSyncScheduler,
    val trayManager: DesktopTrayManager,
    val store: DialbirdStore,
    val uiBridge: WindowsPlatformUiBridge,
    val volumeSyncListener: PlaybackEngineListener,
    val savedPlayerFactory: SavedRecordingPlayerFactory,
    val savedBounds: SavedWindowBounds,
    val startMinimized: Boolean,
) {
    val companionPairingSecret: String? get() = companionPairingState.companionPairingSecret
    val dvrAgentAvailable: Boolean get() = companionPairingState.dvrAgentAvailable
    fun isPairingSecretCopyReady(): Boolean = companionPairingState.isCopyReady

    /** Rotates the LAN DVR pairing secret and disconnects every paired device. False when the vault could not be updated. */
    suspend fun resetCompanionPairing(): Boolean = withContext(Dispatchers.IO) { companionPairingState.resetPairing() }

    /**
     * Ordered desktop shutdown (VP1-DSK-15):
     * 1. Flush stop reports while store/network are still active.
     * 2. Cancel [appScope] BEFORE calling [DialbirdStore.onCleared] on the Swing EDT so no EDT
     *    collector races `StreamCapacity` or store teardown.
     * 3. Cancel [guiSyncLease] + [guiSyncLeaseScope], close engines/bridges, wait for running work, then close DB/single-instance lock.
     */
    fun performShutdown(
        powerInhibitor: DesktopPowerInhibitor,
        afrManager: WindowsDisplayAfrManager,
        mediaAndTaskbarBridge: WindowsMediaAndTaskbarBridge,
        onCompleteOnEdt: () -> Unit,
    ) {
        Thread({
            shutdownStarted.set(true)
            runCatching {
                runBlocking {
                    runCatching { store.flushShutdownWatchProgress() }
                    store.flushShutdownStopReports(1_500L)
                }
            }
            runCatching { rawPlaybackEngine.removeListener(volumeSyncListener) }
            runCatching { periodicSyncScheduler.stop() }
            runCatching { recordingInvalidatorRef.getAndSet(null)?.close() }
            runCatching { dbWatchScope.cancel() }
            // VP1-DSK-15: cancel appScope before store.onCleared() so EDT coroutines stop before store teardown.
            runCatching { DesktopSensitiveClipboard.flush() }
            runCatching { appScope.cancel() }
            if (SwingUtilities.isEventDispatchThread()) {
                runCatching { store.onCleared() }
            } else {
                runCatching { SwingUtilities.invokeAndWait { runCatching { store.onCleared() } } }
            }
            runCatching { playbackEngine.shutdown() }
            runCatching { uiBridge.close() }
            runCatching { trayManager.finishPreferenceWrites() }
            runCatching { dvrPlatform.close() }
            runCatching { mediaAndTaskbarBridge.close() }
            runCatching { afrManager.close() }
            runCatching { powerInhibitor.close() }
            runCatching { artworkHost.shutdown() }
            runCatching { guiSyncLease.close() }
            runCatching { guiSyncLeaseScope.cancel() }
            // Do not close the database at exit: closing Room while a screen or Compact is still running
            // crashes natively. Quitting cuts off a running Compact and SQLite rolls it back at the next start.
            runBlocking {
                withTimeoutOrNull(3_000L) {
                    appScope.coroutineContext[Job]?.join()
                    dbWatchScope.coroutineContext[Job]?.join()
                }
            }
            runCatching { singleInstanceLock?.close() }
            SwingUtilities.invokeLater { onCompleteOnEdt() }
        }, "dialbird-desktop-shutdown").apply {
            isDaemon = false
            start()
        }
    }

    companion object {
        /**
         * D06: Captures `reminder.triggerEpochSec` alongside desktop reminder deep-link dispatch so
         * Wave 2B can forward `expectedTriggerEpochSec` in 1 line once `DialbirdStore.handleReminderDeepLink`
         * accepts the optional 4th parameter.
         */
        internal fun dispatchDesktopReminderDeepLink(
            store: DialbirdStore?,
            reminder: ReminderEntity,
        ): Long {
            store?.handleReminderDeepLink(
                reminderId = reminder.reminderId,
                channelId = reminder.channelId,
                gameId = reminder.gameId,
                expectedTriggerEpochSec = reminder.triggerEpochSec,
            )
            return reminder.triggerEpochSec
        }

        /**
         * Resolves the local provider quota for a recording mirrored into [StreamCapacity.device],
         * returning null for Dispatcharr server-managed captures so they never consume a local slot (VP1-DSK-07).
         */
        private fun mirroredRecordingQuotas(
            sources: List<PlaylistSourceEntity>,
            accountBySource: Map<String, String>,
        ): (Recording) -> ProviderQuota? {
            val bySource = sources.associateBy { it.id }
            val limits = HashMap<String, Int>()
            for (source in sources) {
                if (!source.enabled) continue
                val account = accountBySource[source.id] ?: source.id
                limits[account] = minOf(limits[account] ?: Int.MAX_VALUE, source.deviceConnectionBudget)
            }
            return fun(rec: Recording): ProviderQuota? {
                if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID) return null
                if (rec.originDevice?.contains("dispatcharr", ignoreCase = true) == true) return null
                val source = bySource[rec.sourceId]
                if (source != null && SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR &&
                    rec.smbRelativePath.isNullOrBlank() && rec.safDocumentUri.isNullOrBlank() &&
                    !rec.originDevice.isNullOrBlank()
                ) {
                    return null
                }
                val account = accountBySource[rec.sourceId] ?: rec.sourceId
                return ProviderQuota(account, limits[account] ?: 1)
            }
        }

        /** G01: Constructs the production Desktop read-only Local Media platform adapter (never NoOp). */
        internal fun createDesktopLocalMediaPlatform(
            prefs: com.dialbird.app.data.config.PreferencesStore,
            accessRegistry: DesktopLocalMediaAccessRegistry,
            dbProvider: (() -> DialbirdDatabase)? = null,
            folderPicker: (() -> File?)? = null,
            singleFilePicker: (() -> File?)? = null,
        ): DesktopLocalMediaPlatform = DesktopLocalMediaPlatform(
            prefs = prefs,
            accessRegistry = accessRegistry,
            dbProvider = dbProvider,
            folderPicker = folderPicker,
            singleFilePicker = singleFilePicker,
        )

        /**
         * Creates all desktop services, returning `null` if an already-running instance was raised and
         * this secondary process should exit cleanly.
         */
        fun initialize(
            args: Array<String>,
            desktopPaths: DesktopPlatformPaths,
            paths: WindowsPlatformPaths,
        ): DesktopAppServices? {
            val pendingRaiseBeforeUiReady = AtomicBoolean(false)
            val raiseExistingWindowCallback = AtomicReference<(() -> Unit)?>(null)
            val singleInstanceLock: DesktopSingleInstanceCoordinator? = when (
                val instanceResult = DesktopSingleInstanceCoordinator.acquireOrSignalExistingResult(
                    rootDir = paths.rootDir,
                    onRaiseRequested = {
                        // VP1-DSK-09: always dispatch Compose/AWT window raising onto the Swing EDT.
                        SwingUtilities.invokeLater {
                            val cb = raiseExistingWindowCallback.get()
                            if (cb != null) {
                                cb.invoke()
                            } else {
                                pendingRaiseBeforeUiReady.set(true)
                            }
                        }
                    },
                )
            ) {
                is DesktopSingleInstanceCoordinator.AcquireResult.Acquired -> instanceResult.coordinator
                DesktopSingleInstanceCoordinator.AcquireResult.SignaledExisting -> {
                    System.err.println(
                        "DialbirdDesktop is already running for ${paths.rootDir.absolutePath}; raised existing window.",
                    )
                    return null
                }
                is DesktopSingleInstanceCoordinator.AcquireResult.Failed -> {
                    if (instanceResult.contended) {
                        System.err.println("A running Dialbird instance is busy. Try again when it responds.")
                        return null
                    }
                    // VP1-DSK-09: degrade gracefully instead of aborting startup on NFS/FUSE filesystems without flock.
                    val detail = instanceResult.cause?.let { " (${it.javaClass.simpleName}: ${it.message})" }.orEmpty()
                    System.err.println(
                        "DialbirdDesktop single-instance lock unavailable for ${paths.rootDir.absolutePath}: " +
                            "${instanceResult.reason}$detail; continuing without single-instance lock.",
                    )
                    null
                }
            }
            if (singleInstanceLock != null) {
                Runtime.getRuntime().addShutdownHook(
                    Thread { runCatching { singleInstanceLock.close() } }.apply {
                        isDaemon = true
                        name = "dialbird-single-instance-release"
                    },
                )
            }

            // Cross-process guide/catalog sync lease shared with the DVR agent daemon.
            val guiSyncLeaseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val guiSyncLease = DesktopGuiSyncLease(paths.rootDir)
            guiSyncLease.start(guiSyncLeaseScope)
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    runCatching { guiSyncLease.close() }
                    runCatching { guiSyncLeaseScope.cancel() }
                }.apply {
                    isDaemon = true
                    name = "dialbird-sync-lease-release"
                },
            )

            // Keep TLS store registration synchronous (pure in-memory, no I/O) and parental store open
            // synchronous so the fail-closed parental gate is enforced before any window or content renders.
            val tlsStore = WindowsTlsKeyStore(desktopPaths).registerGlobally()
            val prefs = WindowsPreferencesStore(paths)
            val parentalPrefs = runCatching { prefs.openParentalStore(paths) }.getOrElse { e ->
                System.err.println(
                    "DialbirdDesktop: failed to open parental store (${e.javaClass.simpleName}); falling back to fail-closed store.",
                )
                WindowsPreferencesStore.failClosedParentalStore()
            }
            val creds = DesktopCredentialStore(desktopPaths)
            val plexSecretStore = WindowsPlexSecretStore(creds)
            val taskScheduler = DesktopDvrSchedulers.forCurrentOs(paths)
            val trayManagerRef = AtomicReference<DesktopTrayManager?>(null)
            // Defer pairing vault decrypt/keyring CLI and native DVR agent binary lookup off the pre-window path.
            val companionPairingState = DeferredCompanionPairingState(
                isPackaged = paths.isPackaged,
                secretLoader = {
                    tlsStore.companionPairingSecretOrNull { e ->
                        System.err.println(
                            "DialbirdDesktop: LAN DVR companion pairing disabled; pairing vault could not be keyed or decrypted " +
                                "(${e.javaClass.simpleName}). If this persists after the OS keyring is available, reset LAN DVR pairing from the tray or Settings.",
                        )
                    }
                },
                commandLoader = { DesktopDvrAgentLauncher.resolveNativeAgentCommand(paths, taskScheduler) },
                secretRotator = { resetCompanionPairing(tlsStore) },
                onResolved = { trayManagerRef.get()?.refreshCopyPairingSecretVisibility() },
            )
            val dvrOptedInAtLaunch = ModuleGatingPolicy.isDvrExplicitlyEnabledInPrefs(prefs)

            fun startDvrDaemonIfNeeded(dvrEnabled: Boolean) {
                val result = runCatching {
                    DesktopDvrAgentLauncher.startDaemonIfNeeded(
                        paths,
                        dvrEnabled,
                        commandResolver = { companionPairingState.resolveDvrAgentCommand() },
                    )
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

            // WP-01 / M174 / M182: Register logon recovery / auto-start DVR daemon only after explicit DVR opt-in.
            // Packaged MSIX installs rely on AppxManifest windows.startupTask (removed automatically on uninstall).
            if (dvrOptedInAtLaunch) {
                Thread {
                    if (paths.isPackaged) {
                        if (taskScheduler is WindowsTaskScheduler) {
                            taskScheduler.cleanupLegacyLogonRecoveryTasks()
                        }
                    } else {
                        val regRes = runCatching { taskScheduler.registerLogonRecoveryTask() }
                            .getOrElse { Result.failure(it) }
                        regRes.onFailure { err ->
                            System.err.println(
                                "DialbirdDesktop: failed to register logon recovery task (${err.javaClass.simpleName}): ${err.message}",
                            )
                        }
                    }
                    startDvrDaemonIfNeeded(dvrEnabled = true)
                }.apply {
                    isDaemon = true
                    name = "dialbird-logon-task-sync"
                }.start()
            }

            var dbInstance: DialbirdDatabase? = null
            val dbLock = Any()
            val dbWatchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val recordingInvalidatorRef = AtomicReference<CrossProcessRecordingInvalidator?>(null)
            val shutdownStarted = AtomicBoolean(false)
            fun getDb(): DialbirdDatabase = synchronized(dbLock) {
                dbInstance ?: DialbirdDatabase.buildJvmDatabase(paths.databaseFile).also { db ->
                    dbInstance = db
                    if (!shutdownStarted.get()) {
                        val invalidator = CrossProcessRecordingInvalidator(db, paths.databaseFile)
                        recordingInvalidatorRef.set(invalidator)
                        invalidator.start(dbWatchScope)
                    }
                }
            }

            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val localMediaAccessRegistry = DesktopLocalMediaAccessRegistry()
            val uiBridgeRef = AtomicReference<WindowsPlatformUiBridge?>(null)
            val localMediaPlatform = createDesktopLocalMediaPlatform(
                prefs = prefs,
                accessRegistry = localMediaAccessRegistry,
                dbProvider = ::getDb,
                folderPicker = { uiBridgeRef.get()?.pickLocalMediaFolder(null) },
                singleFilePicker = { uiBridgeRef.get()?.pickLocalMediaFile(null) },
            )
            val rawPlaybackEngine = LibMpvPlaybackEngine(
                paths = paths,
                plexConfigProvider = { plexSecretStore.getPlexConfig() },
                fallbackSmbDvrConfigProvider = { creds.getSmbDvrConfig() },
                extraAllowedLocalRootsProvider = localMediaAccessRegistry::allowedLocalRoots,
            )
            if (Platform.isWindows()) rawPlaybackEngine.displayHdrController.recoverCrashMarkerAsync()
        val initialNativeHdrSurface = Platform.isWindows() &&
                prefs.getBoolean(DesktopTrayManager.PREF_NATIVE_HDR_SURFACE, false)
            val playbackEngine = DesktopPlaybackEngine(rawPlaybackEngine)
            // P163: Persist LGPL DFA audit stamp in cacheDir (SHA-256 tamper verification still runs every launch).
            if (System.getProperty("dialbird.lgpl.auditCacheFile").isNullOrBlank()) {
                val stampFile = desktopPaths.cacheDir.resolve("lgpl_audit_v1.stamp")
                System.setProperty("dialbird.lgpl.auditCacheFile", stampFile.absolutePath)
            }
            val httpClient = IptvHttpClient()

            val languageTagState = mutableStateOf(prefs.getString(WindowsLocaleHost.PREF_APP_LANGUAGE).orEmpty())
            DesktopAppLocale.apply(languageTagState.value)
            FeedbackEvents.record(FeedbackEvents.Event.APP_OPENED)
            val localeHost = WindowsLocaleHost(prefs) { nextTag ->
                languageTagState.value = nextTag
            }
            val strings = ComposeResourceStrings { languageTagState.value }
            appScope.launch(Dispatchers.IO) {
                runSuspendCatching { strings.prewarmLanguageSwitches() }
            }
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
            val lastDvrModuleEnabled = AtomicBoolean(dvrOptedInAtLaunch)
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
                        appScope.launch(Dispatchers.IO) {
                            companionPairingState.ensureLoaded()
                            if (paths.isPackaged) {
                                if (taskScheduler is WindowsTaskScheduler) {
                                    taskScheduler.cleanupLegacyLogonRecoveryTasks()
                                }
                            } else {
                                val regRes = runCatching { taskScheduler.registerLogonRecoveryTask() }
                                    .getOrElse { Result.failure(it) }
                                regRes.onFailure { err ->
                                    System.err.println(
                                        "DialbirdDesktop: failed to register logon recovery task (${err.javaClass.simpleName}): ${err.message}",
                                    )
                                }
                            }
                            runSuspendCatching { storePlatformRef?.reconcileAlarmsAndRecordings() }
                            startDvrDaemonIfNeeded(dvrEnabled = true)
                        }
                    }
                },
                dbProvider = ::getDb,
                onShutdownJellyfinImageLoader = { artworkHost.shutdownJellyfinImageLoader() },
                onClearArtworkCache = { artworkHost.clearArtworkCaches() },
                syncMessageResolver = strings.syncMessages,
                extraEpgScopePrefs = WindowsPreferencesStore(File(paths.rootDir, EXTRA_EPG_SCOPE_PREFS_FILE)),
                credentialStore = creds,
            )
            storePlatformRef = storePlatform

            val plexPlatform = WindowsPlexPlatform(storePlatform = storePlatform)
            val lanPlatform = WindowsLanPlatform(
                localeHost = localeHost,
                assetReader = { name -> WindowsPlatformUiBridge.readBundledResourceText(name) },
            )
            var storeRef: DialbirdStore? = null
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
                cancelBooking = { taskScheduler.deleteRecordingTask(it) },
            )
            val espnFetcher = createDesktopEspnFetcher(
                httpClient = httpClient,
                isSportsModuleEnabled = { storeRef?.uiState?.value?.enabledModules?.effectiveSports != false },
            )
            val trayManager = DesktopTrayManager(prefs = prefs)
            trayManagerRef.set(trayManager)
            if (dvrOptedInAtLaunch) {
                appScope.launch(Dispatchers.IO) {
                    companionPairingState.ensureLoaded()
                }
            }
            val parentalControls = ParentalControls(
                prefs = parentalPrefs,
        messageResolver = strings,
                elapsed = storePlatform::elapsedRealtimeMs,
                bootCount = storePlatform::bootCount,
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
                vodDownloadPlatform = DesktopVodDownloadPlatformHost(
                    downloadsDir = paths.downloadsDir,
                    maxOfflineStorageBytesProvider = { DialbirdStore.readStoredOfflineMaxStorageBytes(prefs) },
                ),
                plexSecretStore = plexSecretStore,
                plexPlatform = plexPlatform,
                localMediaPlatform = localMediaPlatform,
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
                                SwingUtilities.invokeLater { raiseExistingWindowCallback.get()?.invoke() }
                                dispatchDesktopReminderDeepLink(storeRef, reminder)
                            }
                        }
                    },
                    notificationScope = appScope,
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

            appScope.launch {
                delay(DESKTOP_AUTO_DVR_INITIAL_DELAY_MS)
                while (isActive) {
                    store.evaluateAutoDvrRules()
                    delay(DESKTOP_AUTO_DVR_INTERVAL_MS)
                }
            }

            // D-06 & VP1-DSK-15: open Room DB on Dispatchers.IO so SQLite/migrations never block the Swing EDT.
            dbWatchScope.launch {
                runSuspendCatching {
                    getDb().localMediaDao().observeAllRoots().collect { roots ->
                        localMediaAccessRegistry.updateFromEntities(roots)
                    }
                }
            }
            playbackEngine.capacityMessages = DesktopCapacityMessages.forLanguage { languageTagState.value }
            val recordingCapacityMirror = DesktopRecordingCapacityMirror()
            appScope.launch {
                val recordingDao = withContext(Dispatchers.IO) { getDb().recordingDao() }
                combine(
                    recordingDao.observePending(),
                    store.uiState
                        .map { Triple(it.sources, it.multiViewBudget.accountBySource, it.enabledModules.effectiveDvr) }
                        .distinctUntilChanged(),
                ) { recordings, quotaInputs -> recordings to quotaInputs }
                    .collectLatest { (recordings, quotaInputs) ->
                        val (sources, accountBySource, dvrEnabled) = quotaInputs
                        val quotaForRecording = mirroredRecordingQuotas(sources, accountBySource)
                        while (true) {
                            val now = System.currentTimeMillis()
                            val nextBoundary = recordingCapacityMirror.syncRecordings(
                                recordings = if (dvrEnabled) recordings else emptyList(),
                                nowMs = now,
                                quotaForRecording = quotaForRecording,
                            ) ?: break
                            delay((nextBoundary - now).coerceIn(250L, 60_000L))
                        }
                    }
            }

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
                stopLeasedSlot = { playbackEngine.acquireSlot(0).stop() },
                initialDirProvider = { WindowsRecordingStorage.resolvePickerInitialDir(paths, prefs) },
                demoRoot = paths.downloadsDir,
                prefs = prefs,
            )
            uiBridgeRef.set(uiBridge)
            // VP2-DSK-05: syncSlotVolume(0) sets default volume without eagerly allocating slot 0.
            uiBridge.syncSlotVolume(0)
            val volumeSyncListener = object : PlaybackEngineListener {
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
                    sharedPrefs = prefs,
                    sharedProxy = rawPlaybackEngine.sharedOrOwnedPlaybackProxy(),
                    engineConfigProvider = { store.currentEngineConfig(channelId = recId) },
                    onReleased = { uiBridge.unregisterSavedRecordingPlayer(it) },
                ).also { uiBridge.registerSavedRecordingPlayer(it) }
            }

            val savedBounds = loadInitialWindowBounds(prefs)
            val traySupported = !GraphicsEnvironment.isHeadless() && SystemTray.isSupported()
            val startMinimized = args.contains("--minimized") && traySupported

            return DesktopAppServices(
                paths = paths,
                desktopPaths = desktopPaths,
                singleInstanceLock = singleInstanceLock,
                pendingRaiseBeforeUiReady = pendingRaiseBeforeUiReady,
                raiseExistingWindowCallback = raiseExistingWindowCallback,
                guiSyncLease = guiSyncLease,
                guiSyncLeaseScope = guiSyncLeaseScope,
                dbWatchScope = dbWatchScope,
                recordingInvalidatorRef = recordingInvalidatorRef,
                shutdownStarted = shutdownStarted,
                companionPairingState = companionPairingState,
                prefs = prefs,
                appScope = appScope,
                localMediaAccessRegistry = localMediaAccessRegistry,
                localMediaPlatform = localMediaPlatform,
                rawPlaybackEngine = rawPlaybackEngine,
                playbackEngine = playbackEngine,
                initialNativeHdrSurface = initialNativeHdrSurface,
                languageTagState = languageTagState,
                strings = strings,
                artworkHost = artworkHost,
                dvrPlatform = dvrPlatform,
                periodicSyncScheduler = periodicSyncScheduler,
                trayManager = trayManager,
                store = store,
                uiBridge = uiBridge,
                volumeSyncListener = volumeSyncListener,
                savedPlayerFactory = savedPlayerFactory,
                savedBounds = savedBounds,
                startMinimized = startMinimized,
            )
        }
    }
}
