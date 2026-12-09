package com.dialbird.app.windows.desktop

import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.player.api.PlayerSlotState
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cross-OS desktop power/display sleep inhibitor for active media playback.
 *
 * - **Windows:** `kernel32.dll!SetThreadExecutionState(ES_CONTINUOUS | ES_DISPLAY_REQUIRED | ES_SYSTEM_REQUIRED)`
 *   executed on a dedicated single-threaded daemon executor so acquire & release run on the exact same Win32 thread.
 * - **macOS:** bounded `caffeinate -disu -w <pid>` child process destroyed cleanly on release & shutdown hook.
 * - **Linux:** `systemd-inhibit --what=idle:sleep` child process (or `gdbus` `org.freedesktop.ScreenSaver.Inhibit`/`UnInhibit`)
 *   with bounded timeout guards and shutdown hook cleanup.
 */
class DesktopPowerInhibitor(
    val os: DesktopOs = detectDesktopOs(),
    private val backend: PowerInhibitorBackend = defaultBackendForOs(os),
) : Closeable {

    interface PowerInhibitorBackend : Closeable {
        fun acquire(): Boolean
        fun release()
        override fun close() {
            release()
        }
    }

    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val asyncExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dialbird-power-inhibitor-owner").apply { isDaemon = true }
    }
    private val asyncDispatcher = asyncExecutor.asCoroutineDispatcher()
    private val asyncMutex = Mutex()

    @Volatile
    var isInhibited: Boolean = false
        private set

    /**
     * Serializes power-inhibitor acquire/release off the AWT Event Dispatch Thread on a dedicated
     * single-thread background owner.
     */
    suspend fun updatePlaybackActive(active: Boolean) {
        if (closed.get() || asyncExecutor.isShutdown) return
        try {
            withContext(asyncDispatcher) {
                asyncMutex.withLock {
                    if (!closed.get()) {
                        setPlaybackActive(active)
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Shutdown raced with async update; close() already releases any active inhibitor.
        }
    }

    fun setPlaybackActive(active: Boolean) {
        if (closed.get()) return
        synchronized(lock) {
            if (closed.get()) return
            if (active == isInhibited) return
            if (active) {
                isInhibited = runCatching { backend.acquire() }.getOrDefault(false)
            } else {
                runCatching { backend.release() }
                isInhibited = false
            }
        }
    }

    fun acquire() = setPlaybackActive(true)

    fun release() = setPlaybackActive(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            if (isInhibited) {
                runCatching { backend.release() }
                isInhibited = false
            }
            runCatching { backend.close() }
        }
        asyncExecutor.shutdownNow()
        runCatching { asyncDispatcher.close() }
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

    internal class WindowsPowerInhibitorBackend(
        private val setExecutionStateFn: ((Int) -> Int)? = null,
    ) : PowerInhibitorBackend {
        private val threadExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "dialbird-win32-power-inhibitor").apply { isDaemon = true }
        }

        private fun invokeState(flags: Int): Int {
            val custom = setExecutionStateFn
            if (custom != null) return custom(flags)
            val k32 = Kernel32Power.INSTANCE ?: return 0
            return k32.SetThreadExecutionState(flags)
        }

        override fun acquire(): Boolean = runCatching {
            val future = threadExecutor.submit(Callable {
                invokeState(ES_CONTINUOUS or ES_DISPLAY_REQUIRED or ES_SYSTEM_REQUIRED) != 0
            })
            future.get(1_500L, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)

        override fun release() {
            runCatching {
                val future = threadExecutor.submit(Callable {
                    invokeState(ES_CONTINUOUS)
                })
                future.get(1_000L, TimeUnit.MILLISECONDS)
            }
        }

        override fun close() {
            release()
            threadExecutor.shutdownNow()
        }
    }

    internal class MacOsCaffeinateBackend(
        private val pidProvider: () -> Long = { ProcessHandle.current().pid() },
        private val processStarter: (List<String>) -> Process = { cmd ->
            ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
        },
        private val shutdownTimeoutMs: Long = 500L,
    ) : PowerInhibitorBackend {
        private val lock = Any()
        private var process: Process? = null
        private var shutdownHook: Thread? = null

        override fun acquire(): Boolean = synchronized(lock) {
            if (process?.isAlive == true) return@synchronized true
            val pid = pidProvider().coerceAtLeast(1L)
            val cmd = listOf("caffeinate", "-disu", "-w", pid.toString())
            val proc = runCatching { processStarter(cmd) }.getOrNull() ?: return@synchronized false
            process = proc
            registerShutdownHookLocked()
            true
        }

        override fun release() {
            val procToStop: Process?
            val hookToRemove: Thread?
            synchronized(lock) {
                procToStop = process
                process = null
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

    internal class LinuxPowerInhibitorBackend(
        private val processStarter: (List<String>) -> Process = { cmd ->
            ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
        },
        private val commandTimeoutMs: Long = 1_500L,
        private val shutdownTimeoutMs: Long = 500L,
    ) : PowerInhibitorBackend {
        private val lock = Any()
        private var systemdProcess: Process? = null
        private var screenSaverCookie: Long? = null
        private var shutdownHook: Thread? = null

        override fun acquire(): Boolean = synchronized(lock) {
            if (systemdProcess?.isAlive == true || screenSaverCookie != null) {
                return@synchronized true
            }
            // Primary: systemd-inhibit holding an open long-lived child process so release/crash immediately drops the inhibitor.
            val systemdCmd = listOf(
                "systemd-inhibit",
                "--what=idle:sleep",
                "--who=Dialbird",
                "--why=Media playback",
                "--mode=block",
                "sleep",
                "infinity",
            )
            val proc = runCatching { processStarter(systemdCmd) }.getOrNull()
            if (proc != null) {
                // Brief check that systemd-inhibit didn't fail immediately (e.g. missing binary or polkit rejection).
                val exitedEarly = try {
                    proc.waitFor(120L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                if (!exitedEarly && proc.isAlive) {
                    systemdProcess = proc
                    registerShutdownHookLocked()
                    return@synchronized true
                }
                destroyBoundedProcess(proc, shutdownTimeoutMs)
            }

            // Secondary: persistent Python session-bus ScreenSaver.Inhibit keeping the D-Bus connection open until EOF/SIGTERM.
            val pythonDbusScript = """
                import sys
                try:
                    import gi
                    gi.require_version('Gio', '2.0')
                    from gi.repository import Gio, GLib
                    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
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
                    try:
                        sys.stdin.read()
                    finally:
                        try:
                            bus.call_sync(
                                'org.freedesktop.ScreenSaver',
                                '/org/freedesktop/ScreenSaver',
                                'org.freedesktop.ScreenSaver',
                                'UnInhibit',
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
            val pythonProc = runCatching {
                processStarter(listOf("python3", "-c", pythonDbusScript))
            }.getOrNull()
            if (pythonProc != null) {
                val exitedEarly = try {
                    pythonProc.waitFor(150L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                if (!exitedEarly && pythonProc.isAlive) {
                    systemdProcess = pythonProc
                    registerShutdownHookLocked()
                    return@synchronized true
                }
                destroyBoundedProcess(pythonProc, shutdownTimeoutMs)
            }

            // Fallback: gdbus ScreenSaver.Inhibit/UnInhibit with bounded timeout guard.
            val dbusProc = runCatching {
                processStarter(
                    listOf(
                        "gdbus",
                        "call",
                        "--session",
                        "--dest",
                        "org.freedesktop.ScreenSaver",
                        "--object-path",
                        "/org/freedesktop/ScreenSaver",
                        "--method",
                        "org.freedesktop.ScreenSaver.Inhibit",
                        "Dialbird",
                        "Active media playback",
                    ),
                )
            }.getOrNull() ?: return@synchronized false

            val completed = try {
                dbusProc.waitFor(commandTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!completed || dbusProc.exitValue() != 0) {
                destroyBoundedProcess(dbusProc, shutdownTimeoutMs)
                return@synchronized false
            }
            val output = runCatching {
                dbusProc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrDefault("")
            closeProcessStreamsQuietly(dbusProc)
            val cookie = parseDbusInhibitCookie(output) ?: return@synchronized false
            screenSaverCookie = cookie
            registerShutdownHookLocked()
            true
        }

        override fun release() {
            val procToStop: Process?
            val cookieToRelease: Long?
            val hookToRemove: Thread?
            synchronized(lock) {
                procToStop = systemdProcess
                systemdProcess = null
                cookieToRelease = screenSaverCookie
                screenSaverCookie = null
                hookToRemove = shutdownHook
                shutdownHook = null
            }
            if (hookToRemove != null) {
                runCatching { Runtime.getRuntime().removeShutdownHook(hookToRemove) }
            }
            releaseResources(procToStop, cookieToRelease)
        }

        private fun releaseResources(proc: Process?, cookie: Long?) {
            if (proc != null) {
                runCatching { proc.outputStream.close() }
                destroyBoundedProcess(proc, shutdownTimeoutMs)
            }
            if (cookie != null) {
                try {
                    val uninhibitProc = processStarter(
                        listOf(
                            "gdbus",
                            "call",
                            "--session",
                            "--dest",
                            "org.freedesktop.ScreenSaver",
                            "--object-path",
                            "/org/freedesktop/ScreenSaver",
                            "--method",
                            "org.freedesktop.ScreenSaver.UnInhibit",
                            cookie.toString(),
                        ),
                    )
                    try {
                        if (!uninhibitProc.waitFor(commandTimeoutMs, TimeUnit.MILLISECONDS)) {
                            uninhibitProc.destroyForcibly()
                        }
                    } finally {
                        closeProcessStreamsQuietly(uninhibitProc)
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Throwable) {
                }
            }
        }

        private fun registerShutdownHookLocked() {
            if (shutdownHook != null) return
            val hook = Thread({
                val (proc, cookie) = synchronized(lock) {
                    val pair = systemdProcess to screenSaverCookie
                    systemdProcess = null
                    screenSaverCookie = null
                    shutdownHook = null
                    pair
                }
                releaseResources(proc, cookie)
            }, "dialbird-linux-inhibit-cleanup").apply { isDaemon = true }
            if (runCatching { Runtime.getRuntime().addShutdownHook(hook) }.isSuccess) {
                shutdownHook = hook
            }
        }
    }

    companion object {
        const val ES_SYSTEM_REQUIRED = 0x00000001
        const val ES_DISPLAY_REQUIRED = 0x00000002
        const val ES_CONTINUOUS = 0x80000000.toInt()

        internal fun parseDbusInhibitCookie(output: String): Long? =
            Regex("""\(?\s*(?:uint32\s+)?(\d+)""").find(output)?.groupValues?.getOrNull(1)?.toLongOrNull()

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

        fun shouldInhibitDesktopSleep(
            state: MainUiState,
            slots: Map<Int, PlayerSlotState>,
            popOutMultiViewActive: Boolean = false,
        ): Boolean {
            if (state.cast.isConnected) return false
            val sp = state.singlePlayer
            if (sp.isSinglePlayerOpen) {
                return !sp.isPaused && sp.errorMessage == null
            }
            val inMultiView = (state.activeSection == NavSection.MULTI_VIEW || popOutMultiViewActive) &&
                state.multiView.tileChannels.isNotEmpty()
            if (inMultiView) {
                return slots.values.any { it.isPlaying || (it.playWhenReady && it.hasMediaItem) }
            }
            return false
        }
    }
}
