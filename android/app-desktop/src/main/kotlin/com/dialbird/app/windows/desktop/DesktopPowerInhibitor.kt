package com.dialbird.app.windows.desktop

import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cross-OS desktop power/display sleep inhibitor for active media playback.
 *
 * All acquire/release/close backend transitions execute on a single dedicated daemon owner thread so Win32
 * thread-affine `SetThreadExecutionState` calls always run on the exact same OS thread without redundant
 * nested executors.
 *
 * - **Windows:** `kernel32.dll!SetThreadExecutionState` with `ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED`
 *   for visible playback, `ES_CONTINUOUS | ES_SYSTEM_REQUIRED` for hidden-to-tray background audio, and
 *   `ES_CONTINUOUS` on release.
 * - **macOS:** bounded `caffeinate` child process (`-disu` for display+system, `-is` for system-only) with
 *   stdout/stderr discarded and clean shutdown hook teardown.
 * - **Linux:** long-lived `systemd-inhibit` (`--what=idle:sleep` or `--what=sleep`) or persistent `python3`
 *   session-bus `ScreenSaver.Inhibit` helper with an explicit stdout `READY` handshake, stderr discarded, and a
 *   stdin-EOF grace period before `SIGTERM`.
 */
class DesktopPowerInhibitor(
    val os: DesktopOs = detectDesktopOs(),
    private val backend: PowerInhibitorBackend = defaultBackendForOs(os),
) : Closeable {

    enum class InhibitionLevel {
        NONE,
        SYSTEM_ONLY,
        DISPLAY_AND_SYSTEM,
    }

    interface PowerInhibitorBackend : Closeable {
        fun acquire(): Boolean
        fun acquire(level: InhibitionLevel): Boolean = when (level) {
            InhibitionLevel.NONE -> {
                release()
                false
            }
            InhibitionLevel.SYSTEM_ONLY, InhibitionLevel.DISPLAY_AND_SYSTEM -> acquire()
        }
        fun release()
        override fun close() {
            release()
        }
    }

    private val closed = AtomicBoolean(false)

    @Volatile
    private var ownerThread: Thread? = null

    private val ownerExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dialbird-power-inhibitor-owner").apply {
            isDaemon = true
            ownerThread = this
        }
    }
    private val ownerDispatcher = ownerExecutor.asCoroutineDispatcher()
    private val asyncMutex = Mutex()

    @Volatile
    var inhibitionLevel: InhibitionLevel = InhibitionLevel.NONE
        private set

    @Volatile
    var isInhibited: Boolean = false
        private set

    /**
     * Serializes power-inhibitor acquire/release off the AWT Event Dispatch Thread on the dedicated
     * single-thread background owner.
     */
    suspend fun updatePlaybackActive(active: Boolean) {
        updatePlaybackActive(displayActive = active, systemActive = active)
    }

    /**
     * Updates display and system sleep inhibition independently so hidden-to-tray background audio can
     * hold system-only wake (`ES_SYSTEM_REQUIRED` / `caffeinate -is` / `systemd-inhibit --what=sleep`)
     * without holding display wake (`ES_DISPLAY_REQUIRED`).
     */
    suspend fun updatePlaybackActive(displayActive: Boolean, systemActive: Boolean = displayActive) {
        if (closed.get() || ownerExecutor.isShutdown) return
        val targetLevel = resolveLevel(displayActive = displayActive, systemActive = systemActive)
        try {
            withContext(ownerDispatcher) {
                asyncMutex.withLock {
                    if (!closed.get()) {
                        applyLevelOnOwnerThread(targetLevel)
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Shutdown raced with async update; close() already releases any active inhibitor.
        }
    }

    fun setPlaybackActive(active: Boolean) {
        setPlaybackActive(displayActive = active, systemActive = active)
    }

    fun setPlaybackActive(displayActive: Boolean, systemActive: Boolean) {
        if (closed.get()) return
        val targetLevel = resolveLevel(displayActive = displayActive, systemActive = systemActive)
        if (Thread.currentThread() === ownerThread) {
            applyLevelOnOwnerThread(targetLevel)
            return
        }
        if (ownerExecutor.isShutdown) return
        try {
            val future = ownerExecutor.submit(Callable {
                if (!closed.get()) {
                    applyLevelOnOwnerThread(targetLevel)
                }
            })
            future.get(OWNER_TASK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Throwable) {
        }
    }

    private fun applyLevelOnOwnerThread(targetLevel: InhibitionLevel) {
        if (closed.get()) return
        if (targetLevel == inhibitionLevel) return
        if (targetLevel == InhibitionLevel.NONE) {
            runCatching { backend.release() }
            inhibitionLevel = InhibitionLevel.NONE
            isInhibited = false
            return
        }
        val ok = runCatching { backend.acquire(targetLevel) }.getOrDefault(false)
        if (closed.get()) {
            if (ok) runCatching { backend.release() }
            inhibitionLevel = InhibitionLevel.NONE
            isInhibited = false
            return
        }
        if (ok) {
            inhibitionLevel = targetLevel
            isInhibited = true
        } else {
            if (inhibitionLevel != InhibitionLevel.NONE) {
                runCatching { backend.release() }
            }
            inhibitionLevel = InhibitionLevel.NONE
            isInhibited = false
        }
    }

    fun acquire() = setPlaybackActive(true)

    fun release() = setPlaybackActive(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val cleanupRan = AtomicBoolean(false)
        val cleanup = Runnable {
            if (!cleanupRan.compareAndSet(false, true)) return@Runnable
            if (inhibitionLevel != InhibitionLevel.NONE) {
                runCatching { backend.release() }
                inhibitionLevel = InhibitionLevel.NONE
                isInhibited = false
            }
            runCatching { backend.close() }
        }
        if (Thread.currentThread() === ownerThread) {
            cleanup.run()
        } else if (!ownerExecutor.isShutdown) {
            try {
                ownerExecutor.submit(cleanup).get(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Throwable) {
            }
        }
        ownerExecutor.shutdownNow()
        if (cleanupRan.compareAndSet(false, true)) {
            inhibitionLevel = InhibitionLevel.NONE
            isInhibited = false
            runCatching { backend.close() }
        }
        runCatching { ownerDispatcher.close() }
    }

    internal interface Kernel32Power : StdCallLibrary {
        fun SetThreadExecutionState(esFlags: Int): Int

        companion object {
            val INSTANCE: Kernel32Power? by lazy {
                if (!Platform.isWindows()) null
                else runCatching { Native.load("kernel32", Kernel32Power::class.java) }.getOrNull()
            }
        }
    }

    /**
     * Win32 `SetThreadExecutionState` backend. Executed directly on [DesktopPowerInhibitor]'s single owner
     * thread (avoiding a redundant second single-thread executor).
     */
    internal class WindowsPowerInhibitorBackend(
        private val setExecutionStateFn: ((Int) -> Int)? = null,
    ) : PowerInhibitorBackend {
        private var active = false

        private fun invokeState(flags: Int): Int {
            val custom = setExecutionStateFn
            if (custom != null) return custom(flags)
            val k32 = Kernel32Power.INSTANCE ?: return 0
            return k32.SetThreadExecutionState(flags)
        }

        override fun acquire(): Boolean = acquire(InhibitionLevel.DISPLAY_AND_SYSTEM)

        override fun acquire(level: InhibitionLevel): Boolean {
            if (level == InhibitionLevel.NONE) {
                release()
                return false
            }
            val flags = when (level) {
                InhibitionLevel.DISPLAY_AND_SYSTEM -> ES_CONTINUOUS or ES_DISPLAY_REQUIRED or ES_SYSTEM_REQUIRED
                InhibitionLevel.SYSTEM_ONLY -> ES_CONTINUOUS or ES_SYSTEM_REQUIRED
                InhibitionLevel.NONE -> ES_CONTINUOUS
            }
            val ok = runCatching { invokeState(flags) != 0 }.getOrDefault(false)
            active = ok
            return ok
        }

        override fun release() {
            active = false
            runCatching { invokeState(ES_CONTINUOUS) }
        }

        override fun close() {
            if (active) {
                release()
            }
        }
    }

    internal class MacOsCaffeinateBackend(
        private val pidProvider: () -> Long = { ProcessHandle.current().pid() },
        private val processStarter: (List<String>) -> Process = { cmd ->
            ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        },
        private val shutdownTimeoutMs: Long = 500L,
    ) : PowerInhibitorBackend {
        private val lock = Any()
        @Volatile private var closed = false
        private var process: Process? = null
        private var activeLevel: InhibitionLevel = InhibitionLevel.NONE
        private var shutdownHook: Thread? = null

        override fun acquire(): Boolean = acquire(InhibitionLevel.DISPLAY_AND_SYSTEM)

        override fun acquire(level: InhibitionLevel): Boolean {
            if (level == InhibitionLevel.NONE) {
                release()
                return false
            }
            var procToReplace: Process? = null
            synchronized(lock) {
                if (closed) return false
                if (process?.isAlive == true && activeLevel == level) return true
                procToReplace = process
                process = null
                activeLevel = InhibitionLevel.NONE
            }
            if (procToReplace != null) {
                destroyBoundedProcess(procToReplace, shutdownTimeoutMs)
            }
            val pid = pidProvider().coerceAtLeast(1L)
            val flags = if (level == InhibitionLevel.DISPLAY_AND_SYSTEM) "-disu" else "-is"
            val cmd = listOf("caffeinate", flags, "-w", pid.toString())
            if (closed || Thread.currentThread().isInterrupted) return false
            val proc = runCatching { processStarter(cmd) }.getOrNull() ?: return false
            runCatching { proc.outputStream.close() }
            val rejected = synchronized(lock) {
                if (closed || Thread.currentThread().isInterrupted) {
                    true
                } else {
                    process = proc
                    activeLevel = level
                    registerShutdownHookLocked()
                    false
                }
            }
            if (rejected) {
                destroyBoundedProcess(proc, shutdownTimeoutMs)
                return false
            }
            return true
        }

        override fun close() {
            synchronized(lock) { closed = true }
            release()
        }

        override fun release() {
            val procToStop: Process?
            val hookToRemove: Thread?
            synchronized(lock) {
                procToStop = process
                process = null
                activeLevel = InhibitionLevel.NONE
                hookToRemove = shutdownHook
                shutdownHook = null
            }
            if (hookToRemove != null) {
                runCatching { Runtime.getRuntime().removeShutdownHook(hookToRemove) }
            }
            destroyBoundedProcess(procToStop, shutdownTimeoutMs)
        }

        private fun registerShutdownHookLocked() {
            if (shutdownHook != null) return
            val hook = Thread({
                val proc = synchronized(lock) {
                    val p = process
                    process = null
                    activeLevel = InhibitionLevel.NONE
                    shutdownHook = null
                    p
                }
                destroyBoundedProcess(proc, shutdownTimeoutMs)
            }, "dialbird-macos-caffeinate-cleanup").apply { isDaemon = true }
            if (runCatching { Runtime.getRuntime().addShutdownHook(hook) }.isSuccess) {
                shutdownHook = hook
            }
        }
    }

    /**
     * Long-lived Linux sleep inhibitor.
     *
     * Uses `systemd-inhibit` wrapping `sh -c "printf 'READY\n'; exec cat"` (primary) and a persistent `python3`
     * `org.freedesktop.ScreenSaver.Inhibit` helper (secondary for display+system). Both emit a `READY` line on
     * stdout ONLY after the OS inhibitor lock is acquired, discard stderr to prevent pipe stalls, and release
     * cleanly on stdin EOF before falling back to bounded `SIGTERM`/`SIGKILL`.
     */
    internal class LinuxPowerInhibitorBackend(
        private val processStarter: (List<String>) -> Process = { cmd ->
            ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        },
        private val commandTimeoutMs: Long = 1_500L,
        private val graceExitTimeoutMs: Long = 300L,
        private val shutdownTimeoutMs: Long = 500L,
    ) : PowerInhibitorBackend {
        private val lock = Any()
        @Volatile private var closed = false
        private var activeProcesses: MutableList<Process> = mutableListOf()
        private var activeLevel: InhibitionLevel = InhibitionLevel.NONE
        private var shutdownHook: Thread? = null

        override fun acquire(): Boolean = acquire(InhibitionLevel.DISPLAY_AND_SYSTEM)

        override fun acquire(level: InhibitionLevel): Boolean {
            if (level == InhibitionLevel.NONE) {
                release()
                return false
            }
            val oldProcs: List<Process>
            synchronized(lock) {
                if (closed) return false
                if (activeProcesses.isNotEmpty() && activeProcesses.all { it.isAlive } && activeLevel == level) {
                    return true
                }
                oldProcs = activeProcesses.toList()
                activeProcesses.clear()
                activeLevel = InhibitionLevel.NONE
            }
            for (oldProc in oldProcs) {
                stopInhibitorProcess(oldProc)
            }

            // Spawn & await READY outside `lock` so concurrent close() cannot block or miss live children.
            val started = mutableListOf<Process>()
            val what = if (level == InhibitionLevel.DISPLAY_AND_SYSTEM) "idle:sleep" else "sleep"
            val systemdCmd = listOf(
                "systemd-inhibit",
                "--what=$what",
                "--who=Dialbird",
                "--why=Media playback",
                "--mode=block",
                "sh",
                "-c",
                "printf 'READY\\n'; exec cat",
            )
            if (!closed && !Thread.currentThread().isInterrupted) {
                startAndAwaitReady(systemdCmd)?.let { proc ->
                    started.add(proc)
                }
            }

            // H39: For DISPLAY_AND_SYSTEM, ALSO start the session-bus ScreenSaver/GNOME SessionManager
            // inhibitor even when systemd-inhibit succeeds, because GNOME Shell / gsd-power ignore
            // logind idle inhibitors and require a session-bus inhibitor to keep the display awake.
            if (level == InhibitionLevel.DISPLAY_AND_SYSTEM && !closed && !Thread.currentThread().isInterrupted) {
                val pythonCmd = listOf("python3", "-u", "-c", PYTHON_SCREENSAVER_INHIBIT_SCRIPT)
                startAndAwaitReady(pythonCmd)?.let { proc ->
                    started.add(proc)
                }
            }

            val rejected = synchronized(lock) {
                if (closed || Thread.currentThread().isInterrupted || started.isEmpty()) {
                    true
                } else {
                    activeProcesses.addAll(started)
                    activeLevel = level
                    registerShutdownHookLocked()
                    false
                }
            }
            if (rejected) {
                for (proc in started) {
                    stopInhibitorProcess(proc)
                }
                return false
            }
            return true
        }

        override fun close() {
            synchronized(lock) { closed = true }
            release()
        }

        private fun startAndAwaitReady(cmd: List<String>): Process? {
            val proc = runCatching { processStarter(cmd) }.getOrNull() ?: return null
            val readyLatch = CountDownLatch(1)
            val readySeen = AtomicBoolean(false)
            // Single daemon reader: signals READY handshake, then drains any residual stdout until EOF.
            Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { br ->
                        while (true) {
                            val line = br.readLine() ?: break
                            if (!readySeen.get() && line.trim() == READY_TOKEN) {
                                readySeen.set(true)
                                readyLatch.countDown()
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    readyLatch.countDown()
                }
            }, "dialbird-linux-inhibit-stdout").apply {
                isDaemon = true
                start()
            }

            val signaled = try {
                readyLatch.await(commandTimeoutMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (signaled && readySeen.get() && proc.isAlive) {
                return proc
            }
            stopInhibitorProcess(proc)
            return null
        }

        override fun release() {
            val procsToStop: List<Process>
            val hookToRemove: Thread?
            synchronized(lock) {
                procsToStop = activeProcesses.toList()
                activeProcesses.clear()
                activeLevel = InhibitionLevel.NONE
                hookToRemove = shutdownHook
                shutdownHook = null
            }
            if (hookToRemove != null) {
                runCatching { Runtime.getRuntime().removeShutdownHook(hookToRemove) }
            }
            for (proc in procsToStop) {
                stopInhibitorProcess(proc)
            }
        }

        private fun stopInhibitorProcess(proc: Process) {
            try {
                // Close stdin first and give the helper a brief grace wait so UnInhibit() / clean exit completes.
                runCatching { proc.outputStream.close() }
                val exitedCleanly = try {
                    proc.waitFor(graceExitTimeoutMs.coerceAtLeast(50L), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                if (!exitedCleanly && proc.isAlive) {
                    destroyBoundedProcess(proc, shutdownTimeoutMs)
                } else {
                    closeProcessStreamsQuietly(proc)
                }
            } catch (_: Throwable) {
                destroyBoundedProcess(proc, shutdownTimeoutMs)
            }
        }

        private fun registerShutdownHookLocked() {
            if (shutdownHook != null) return
            val hook = Thread({
                val procs = synchronized(lock) {
                    val list = activeProcesses.toList()
                    activeProcesses.clear()
                    activeLevel = InhibitionLevel.NONE
                    shutdownHook = null
                    list
                }
                for (proc in procs) {
                    stopInhibitorProcess(proc)
                }
            }, "dialbird-linux-inhibit-cleanup").apply { isDaemon = true }
            if (runCatching { Runtime.getRuntime().addShutdownHook(hook) }.isSuccess) {
                shutdownHook = hook
            }
        }

        internal companion object {
            const val READY_TOKEN = "READY"

            val PYTHON_SCREENSAVER_INHIBIT_SCRIPT = """
                import sys
                try:
                    import gi
                    gi.require_version('Gio', '2.0')
                    from gi.repository import Gio, GLib
                    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
                    un_dest = 'org.freedesktop.ScreenSaver'
                    un_path = '/org/freedesktop/ScreenSaver'
                    un_iface = 'org.freedesktop.ScreenSaver'
                    un_method = 'UnInhibit'
                    try:
                        res = bus.call_sync(
                            'org.freedesktop.ScreenSaver',
                            '/org/freedesktop/ScreenSaver',
                            'org.freedesktop.ScreenSaver',
                            'Inhibit',
                            GLib.Variant('(ss)', ('Dialbird', 'Media playback')),
                            GLib.VariantType('(u)'),
                            Gio.DBusCallFlags.NONE,
                            1500,
                            None,
                        )
                        cookie = res.unpack()[0]
                    except Exception:
                        res = bus.call_sync(
                            'org.gnome.SessionManager',
                            '/org/gnome/SessionManager',
                            'org.gnome.SessionManager',
                            'Inhibit',
                            GLib.Variant('(susu)', ('Dialbird', 0, 'Media playback', 8)),
                            GLib.VariantType('(u)'),
                            Gio.DBusCallFlags.NONE,
                            1500,
                            None,
                        )
                        cookie = res.unpack()[0]
                        un_dest = 'org.gnome.SessionManager'
                        un_path = '/org/gnome/SessionManager'
                        un_iface = 'org.gnome.SessionManager'
                        un_method = 'Uninhibit'
                    sys.stdout.write('READY\n')
                    sys.stdout.flush()
                    try:
                        sys.stdin.read()
                    finally:
                        try:
                            bus.call_sync(
                                un_dest,
                                un_path,
                                un_iface,
                                un_method,
                                GLib.Variant('(u)', (cookie,)),
                                None,
                                Gio.DBusCallFlags.NONE,
                                1000,
                                None,
                            )
                        except Exception:
                            pass
                except Exception:
                    sys.exit(1)
            """.trimIndent()
        }
    }

    companion object {
        const val ES_SYSTEM_REQUIRED = 0x00000001
        const val ES_DISPLAY_REQUIRED = 0x00000002
        const val ES_CONTINUOUS = 0x80000000.toInt()

        private const val OWNER_TASK_TIMEOUT_MS = 2_500L
        private const val CLOSE_TIMEOUT_MS = 1_000L

        internal fun resolveLevel(displayActive: Boolean, systemActive: Boolean): InhibitionLevel = when {
            displayActive -> InhibitionLevel.DISPLAY_AND_SYSTEM
            systemActive -> InhibitionLevel.SYSTEM_ONLY
            else -> InhibitionLevel.NONE
        }

        private fun closeProcessStreamsQuietly(proc: Process) {
            runCatching { proc.outputStream.close() }
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
        }

        internal fun destroyBoundedProcess(proc: Process?, timeoutMs: Long) {
            if (proc == null) return
            try {
                proc.destroy()
                if (!proc.waitFor(timeoutMs.coerceAtLeast(50L), TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                runCatching { proc.destroyForcibly() }
            } catch (_: Throwable) {
                runCatching { proc.destroyForcibly() }
            } finally {
                closeProcessStreamsQuietly(proc)
            }
        }

        internal fun defaultBackendForOs(os: DesktopOs): PowerInhibitorBackend = when (os) {
            DesktopOs.WINDOWS -> WindowsPowerInhibitorBackend()
            DesktopOs.MACOS -> MacOsCaffeinateBackend()
            DesktopOs.LINUX -> LinuxPowerInhibitorBackend()
        }

        private fun isSlotActivelyPlaying(slot: PlayerSlotState?): Boolean =
            slot != null && slot.playWhenReady &&
                (slot.status == SlotPlaybackStatus.READY || slot.status == SlotPlaybackStatus.BUFFERING)

        /**
         * Returns true when display sleep should be inhibited (keeps screen/OLED awake).
         * Requires a visible window (or popped-out Multi-View) AND active playback (`playWhenReady` with
         * `READY` or `BUFFERING` status) so `ENDED`/`ERROR` VODs and hidden-to-tray audio never keep
         * displays awake indefinitely.
         */
        fun shouldInhibitDesktopSleep(
            state: MainUiState,
            slots: Map<Int, PlayerSlotState>,
            popOutMultiViewActive: Boolean = false,
            windowVisible: Boolean = true,
            savedRecordingKeepAwake: Boolean = false,
        ): Boolean {
            if (state.cast.isConnected) return false
            if (savedRecordingKeepAwake && windowVisible) return true
            val sp = state.singlePlayer
            if (sp.isSinglePlayerOpen) {
                if (!windowVisible || sp.isPaused || sp.errorMessage != null) return false
                return isSlotActivelyPlaying(slots[0])
            }
            val inMultiView = (state.activeSection == NavSection.MULTI_VIEW || popOutMultiViewActive) &&
                state.multiView.tileChannels.isNotEmpty()
            if (inMultiView) {
                if (!windowVisible && !popOutMultiViewActive) return false
                return slots.values.any { isSlotActivelyPlaying(it) }
            }
            return false
        }

        /**
         * Returns true when system sleep should be inhibited (even when the window is hidden to the tray
         * for background live audio, where display sleep is permitted).
         */
        fun shouldInhibitDesktopSystemSleep(
            state: MainUiState,
            slots: Map<Int, PlayerSlotState>,
            popOutMultiViewActive: Boolean = false,
            savedRecordingKeepAwake: Boolean = false,
        ): Boolean {
            if (state.cast.isConnected) return false
            if (savedRecordingKeepAwake) return true
            val sp = state.singlePlayer
            if (sp.isSinglePlayerOpen) {
                if (sp.isPaused || sp.errorMessage != null) return false
                return isSlotActivelyPlaying(slots[0])
            }
            val inMultiView = (state.activeSection == NavSection.MULTI_VIEW || popOutMultiViewActive) &&
                state.multiView.tileChannels.isNotEmpty()
            if (inMultiView) {
                return slots.values.any { isSlotActivelyPlaying(it) }
            }
            return false
        }
    }
}
