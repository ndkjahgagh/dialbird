package com.dialbird.app.windows.desktop

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.platform.win32.Wtsapi32
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D-20: reports when the desktop OS session is locked (Win+L, lock screen, idle lock, Fast User Switching, or a
 * dropped remote session) and unlocked across Windows, Linux, and macOS so unlocked Parental Controls / Kids
 * settings are re-locked once the user walks away and OS media session visibility can respond to lock state.
 *
 * - **Windows:** hidden message-loop window registered via `WTSRegisterSessionNotification` (`WTS_SESSION_LOCK`,
 *   `WTS_CONSOLE_DISCONNECT`, `WTS_REMOTE_DISCONNECT`, and `WTS_SESSION_UNLOCK`).
 * - **Linux:** long-lived D-Bus monitor watching `org.freedesktop.login1.Session` (`Lock`/`Unlock`/`LockedHint`)
 *   and session `ScreenSaver` (`ActiveChanged`) with `stderr` discarded and bounded shutdown.
 * - **macOS:** native CoreFoundation `CFNotificationCenterGetDistributedCenter()` observer for
 *   `com.apple.screenIsLocked` and `com.apple.screenIsUnlocked` on the main AppKit/AWT run loop.
 *
 * Callbacks run on the monitor thread; callers touching UI state should dispatch to the Swing EDT.
 */
internal class WindowsSessionLockMonitor private constructor(
    private val backend: AutoCloseable,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { backend.close() }
    }

    internal enum class SessionEvent {
        LOCKED,
        UNLOCKED,
    }

    private class Win32WtsBackend(
        private val onSessionLocked: () -> Unit,
        private val onSessionUnlocked: (() -> Unit)?,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        @Volatile
        private var hwnd: WinDef.HWND? = null
        private val className = "DialbirdSessionLockMonitor${System.identityHashCode(this)}"

        // Held in a field for the monitor's lifetime so JNA never garbage-collects the native callback.
        private val windowProc = object : WinUser.WindowProc {
            override fun callback(hwnd: WinDef.HWND?, uMsg: Int, wParam: WinDef.WPARAM?, lParam: WinDef.LPARAM?): WinDef.LRESULT {
                val wp = wParam?.toLong() ?: 0L
                when {
                    isSessionLockEvent(uMsg, wp) -> runCatching { onSessionLocked() }
                    isSessionUnlockEvent(uMsg, wp) -> onSessionUnlocked?.let { runCatching { it() } }
                }
                if (uMsg == WinUser.WM_DESTROY) {
                    runCatching { Wtsapi32.INSTANCE.WTSUnRegisterSessionNotification(hwnd) }
                    User32.INSTANCE.PostQuitMessage(0)
                    return WinDef.LRESULT(0)
                }
                return User32.INSTANCE.DefWindowProc(hwnd, uMsg, wParam, lParam)
            }
        }

        fun start() {
            Thread({ runCatching { runMessageLoop() } }, "dialbird-session-lock-monitor").apply {
                isDaemon = true
                start()
            }
        }

        private fun runMessageLoop() {
            val user32 = User32.INSTANCE
            val hInstance = Kernel32.INSTANCE.GetModuleHandle(null)
            val windowClass = WinUser.WNDCLASSEX().apply {
                this.hInstance = hInstance
                lpfnWndProc = windowProc
                lpszClassName = className
            }
            if (user32.RegisterClassEx(windowClass) == null) return
            try {
                val window = user32.CreateWindowEx(0, className, "Dialbird session monitor", 0, 0, 0, 0, 0, null, null, hInstance, null)
                    ?: return
                if (!Wtsapi32.INSTANCE.WTSRegisterSessionNotification(window, Wtsapi32.NOTIFY_FOR_THIS_SESSION)) {
                    user32.DestroyWindow(window)
                    return
                }
                hwnd = window
                if (closed.get()) {
                    user32.DestroyWindow(window)
                }
                val msg = WinUser.MSG()
                while (true) {
                    val result = user32.GetMessage(msg, null, 0, 0)
                    if (result == 0 || result == -1) break
                    user32.TranslateMessage(msg)
                    user32.DispatchMessage(msg)
                }
            } finally {
                hwnd = null
                runCatching { user32.UnregisterClass(className, hInstance) }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            hwnd?.let { window -> runCatching { User32.INSTANCE.PostMessage(window, WinUser.WM_CLOSE, null, null) } }
        }
    }

    /**
     * Stateful line parser supporting both `gdbus monitor` (single-line signals & `LockedHint` property updates)
     * and `dbus-monitor` (signal header followed by `boolean true`/`false` payload lines).
     */
    internal class LinuxDbusEventParser(private val sessionPath: String? = null) {
        private var unrelatedSignal = false
        private var awaitingScreenSaverBoolean = false
        private var awaitingLockedHintVariant = false

        fun feedLine(rawLine: String): SessionEvent? {
            val line = rawLine.trim()
            if (line.isEmpty()) return null

            if (sessionPath != null) {
                if (line.startsWith("signal ") || line.startsWith("method ") || line.startsWith("error ")) {
                    unrelatedSignal = line.substringAfter("path=", "").substringBefore(';').trim() != sessionPath
                } else if (line.startsWith('/')) {
                    unrelatedSignal = line.substringBefore(':') != sessionPath
                }
                if (unrelatedSignal) {
                    awaitingLockedHintVariant = false
                    awaitingScreenSaverBoolean = false
                    return null
                }
            }
            // Reset multi-line expectation when a new dbus-monitor header arrives.
            if (line.startsWith("signal ") || line.startsWith("method ") || line.startsWith("error ")) {
                awaitingScreenSaverBoolean = false
                awaitingLockedHintVariant = false

                // dbus-monitor: org.freedesktop.login1.Session Lock / Unlock
                if (line.contains("interface=org.freedesktop.login1.Session")) {
                    return when {
                        line.endsWith("member=Lock") || line.contains("member=Lock ") || line.contains("member=Lock;") ->
                            SessionEvent.LOCKED
                        line.endsWith("member=Unlock") || line.contains("member=Unlock ") || line.contains("member=Unlock;") ->
                            SessionEvent.UNLOCKED
                        else -> null
                    }
                }
                // dbus-monitor: org.*.ScreenSaver ActiveChanged (boolean follows on next line)
                if (line.contains("ScreenSaver") &&
                    (line.endsWith("member=ActiveChanged") || line.contains("member=ActiveChanged ") || line.contains("member=ActiveChanged;"))
                ) {
                    awaitingScreenSaverBoolean = true
                    return null
                }
                // dbus-monitor: login1 PropertiesChanged (LockedHint dict entry may follow)
                if (line.contains("interface=org.freedesktop.DBus.Properties") &&
                    line.contains("member=PropertiesChanged")
                ) {
                    awaitingLockedHintVariant = false
                    return null
                }
                return null
            }

            if (awaitingScreenSaverBoolean) {
                if (line.startsWith("boolean ")) {
                    awaitingScreenSaverBoolean = false
                    return when {
                        line.equals("boolean true", ignoreCase = true) -> SessionEvent.LOCKED
                        line.equals("boolean false", ignoreCase = true) -> SessionEvent.UNLOCKED
                        else -> null
                    }
                }
            }

            if (line == "string \"LockedHint\"" || line.contains("\"LockedHint\"")) {
                awaitingLockedHintVariant = true
                // Handle single-line gdbus monitor PropertiesChanged as well.
                val inlineLocked = parseGdbusLockedHint(line)
                if (inlineLocked != null) {
                    awaitingLockedHintVariant = false
                    return inlineLocked
                }
                return null
            }

            if (awaitingLockedHintVariant && line.contains("boolean ")) {
                awaitingLockedHintVariant = false
                return when {
                    line.contains("boolean true", ignoreCase = true) -> SessionEvent.LOCKED
                    line.contains("boolean false", ignoreCase = true) -> SessionEvent.UNLOCKED
                    else -> null
                }
            }

            // gdbus monitor single-line formats:
            //   /org/freedesktop/login1/session/_32: org.freedesktop.login1.Session.Lock ()
            //   /org/freedesktop/login1/session/_32: org.freedesktop.login1.Session.Unlock ()
            //   /org/freedesktop/ScreenSaver: org.freedesktop.ScreenSaver.ActiveChanged (true,)
            //   /org/freedesktop/login1/session/_32: org.freedesktop.DBus.Properties.PropertiesChanged ('org.freedesktop.login1.Session', {'LockedHint': <true>}, @as [])
            if (line.contains("org.freedesktop.login1.Session.Lock")) {
                return SessionEvent.LOCKED
            }
            if (line.contains("org.freedesktop.login1.Session.Unlock")) {
                return SessionEvent.UNLOCKED
            }
            if (line.contains("ScreenSaver.ActiveChanged")) {
                val lower = line.lowercase()
                return when {
                    "(true" in lower -> SessionEvent.LOCKED
                    "(false" in lower -> SessionEvent.UNLOCKED
                    else -> null
                }
            }
            return parseGdbusLockedHint(line)
        }

        private fun parseGdbusLockedHint(line: String): SessionEvent? {
            if (!line.contains("LockedHint")) return null
            val lower = line.lowercase()
            return when {
                "'lockedhint': <true>" in lower || "\"lockedhint\": <true>" in lower -> SessionEvent.LOCKED
                "'lockedhint': <false>" in lower || "\"lockedhint\": <false>" in lower -> SessionEvent.UNLOCKED
                else -> null
            }
        }
    }

    internal class LinuxDbusLockBackend(
        private val onSessionLocked: () -> Unit,
        private val onSessionUnlocked: (() -> Unit)?,
        private val processStarter: (List<String>) -> Process = { cmd ->
            ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        },
        private val shutdownTimeoutMs: Long = 250L,
        private val resolveSessionPath: () -> String? = { resolveLinuxLoginSessionPath() },
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private val processes = CopyOnWriteArrayList<Process>()
        private val threads = CopyOnWriteArrayList<Thread>()

        fun start() {
            spawnWatcher(
                name = "dialbird-linux-login1-lock",
                loginSession = true,
                commandCandidates = listOf(
                    listOf("gdbus", "monitor", "--system", "--dest", "org.freedesktop.login1"),
                    listOf(
                        "dbus-monitor",
                        "--system",
                        "type='signal',interface='org.freedesktop.login1.Session'",
                        "type='signal',interface='org.freedesktop.DBus.Properties',member='PropertiesChanged',arg0='org.freedesktop.login1.Session'",
                    ),
                ),
            )
            spawnWatcher(
                name = "dialbird-linux-screensaver-lock",
                commandCandidates = listOf(
                    listOf("dbus-monitor", "--session", "type='signal',member='ActiveChanged'"),
                    listOf("gdbus", "monitor", "--session", "--dest", "org.freedesktop.ScreenSaver"),
                ),
            )
        }

        private fun spawnWatcher(name: String, commandCandidates: List<List<String>>, loginSession: Boolean = false) {
            val t = Thread({
                // DSK-17: Resolve the current user's login1 session path (supporting systemd --user scopes,
                // dbus-send, XDG_SESSION_ID, and /run/systemd/users/<uid> for dbus-monitor-only hosts).
                // Keep session-path scoping mandatory so other users' system-bus signals are never trusted.
                val path = if (loginSession) resolveSessionPath() else null
                if (loginSession && path == null) return@Thread
                for (cmd in commandCandidates) {
                    if (closed.get()) break
                    val proc = runCatching { processStarter(cmd) }.getOrNull() ?: continue
                    if (closed.get()) {
                        destroyProcess(proc)
                        break
                    }
                    processes.add(proc)
                    if (closed.get()) {
                        processes.remove(proc)
                        destroyProcess(proc)
                        break
                    }
                    runCatching { proc.outputStream.close() }
                    val parser = LinuxDbusEventParser(path)
                    val startedAt = System.nanoTime()
                    try {
                        BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { br ->
                            while (!closed.get()) {
                                val line = br.readLine() ?: break
                                when (parser.feedLine(line)) {
                                    SessionEvent.LOCKED -> runCatching { onSessionLocked() }
                                    SessionEvent.UNLOCKED -> onSessionUnlocked?.let { runCatching { it() } }
                                    null -> Unit
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        processes.remove(proc)
                        destroyProcess(proc)
                    }
                    // If the primary monitor ran for > 2s before exiting (or we're closing), don't loop into fallback.
                    val livedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                    if (closed.get() || livedMs > 2_000L) break
                }
            }, name).apply {
                isDaemon = true
                start()
            }
            threads.add(t)
        }

        internal companion object {
            private val SESSION_PATH_RE = Regex("/org/freedesktop/login1/session/[A-Za-z0-9_]+")
            private val SAFE_SESSION_ID_RE = Regex("^[A-Za-z0-9_.-]+$")
            private val GDBUS_LIST_SESSION_RE = Regex(
                """\('[^']*',\s*uint32\s+(\d+),\s*'([^']*)',\s*'([^']*)',\s*objectpath\s*'(/org/freedesktop/login1/session/[A-Za-z0-9_]+)'\)""",
            )
            private val DBUS_SEND_LIST_SESSION_RE = Regex(
                """uint32\s+(\d+)\s+string\s+"([^"]*)"\s+string\s+"([^"]*)"\s+object path\s+"(/org/freedesktop/login1/session/[A-Za-z0-9_]+)"""",
            )

            /** Mirrors systemd's `bus_label_escape` for `/org/freedesktop/login1/session/<id>`. */
            internal fun escapeLogindSessionId(sessionId: String): String {
                if (sessionId.isEmpty()) return "_"
                return buildString(sessionId.length * 2) {
                    for ((index, ch) in sessionId.withIndex()) {
                        val code = ch.code
                        val isAsciiAlpha = ch in 'A'..'Z' || ch in 'a'..'z'
                        val isAsciiDigit = ch in '0'..'9'
                        if (isAsciiAlpha || (index > 0 && isAsciiDigit)) {
                            append(ch)
                        } else {
                            append('_')
                            append("%02x".format(java.util.Locale.ROOT, code and 0xFF))
                        }
                    }
                }
            }

            internal fun parseListSessionsForUid(output: String, currentUid: Long?, currentUser: String?): String? {
                var seatMatch: String? = null
                var anyMatch: String? = null
                fun consider(uidStr: String, user: String, seat: String, path: String) {
                    val uid = uidStr.toLongOrNull()
                    val matchesUser = (currentUid != null && uid == currentUid) ||
                        (currentUid == null && !currentUser.isNullOrBlank() && user == currentUser)
                    if (!matchesUser) return
                    if (seat.isNotBlank() && seatMatch == null) {
                        seatMatch = path
                    } else if (anyMatch == null) {
                        anyMatch = path
                    }
                }
                for (m in GDBUS_LIST_SESSION_RE.findAll(output)) {
                    consider(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                }
                if (seatMatch == null && anyMatch == null) {
                    for (m in DBUS_SEND_LIST_SESSION_RE.findAll(output)) {
                        consider(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                    }
                }
                return seatMatch ?: anyMatch
            }

            private fun readCurrentLinuxUid(): Long? = runCatching {
                java.io.File("/proc/self/status").useLines { lines ->
                    lines.firstOrNull { it.startsWith("Uid:") }
                        ?.removePrefix("Uid:")
                        ?.trim()
                        ?.split(Regex("\\s+"))
                        ?.firstOrNull()
                        ?.toLongOrNull()
                }
            }.getOrNull()

            private fun runQueryStdout(cmd: List<String>, runner: (List<String>) -> String?): String? =
                runCatching { runner(cmd) }.getOrNull()

            private fun defaultRunQuery(cmd: List<String>): String? {
                val proc = ProcessBuilder(cmd)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                return try {
                    runCatching { proc.outputStream.close() }
                    if (proc.waitFor(2, TimeUnit.SECONDS) && proc.exitValue() == 0) {
                        proc.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    } else {
                        null
                    }
                } finally {
                    if (proc.isAlive) proc.destroyForcibly()
                }
            }

            private fun readSystemdUserStateFile(uid: Long): String? = runCatching {
                val file = java.io.File("/run/systemd/users/$uid")
                if (file.isFile && file.canRead()) file.readText(StandardCharsets.UTF_8) else null
            }.getOrNull()

            internal fun parseSystemdUserDisplaySession(content: String): String? {
                var displaySession: String? = null
                var fallbackSession: String? = null
                for (rawLine in content.lineSequence()) {
                    val line = rawLine.trim()
                    if (line.startsWith("DISPLAY=")) {
                        val id = line.removePrefix("DISPLAY=").trim()
                        if (SAFE_SESSION_ID_RE.matches(id)) displaySession = id
                    } else if (line.startsWith("SESSIONS=")) {
                        val first = line.removePrefix("SESSIONS=")
                            .trim()
                            .split(Regex("\\s+"))
                            .firstOrNull { SAFE_SESSION_ID_RE.matches(it) }
                        if (first != null && fallbackSession == null) fallbackSession = first
                    }
                }
                return displaySession ?: fallbackSession
            }

            internal fun resolveLinuxLoginSessionPath(
                pid: Long = ProcessHandle.current().pid(),
                env: Map<String, String> = System.getenv(),
                currentUid: Long? = readCurrentLinuxUid(),
                currentUser: String? = System.getProperty("user.name"),
                queryRunner: (List<String>) -> String? = ::defaultRunQuery,
                systemdUserStateReader: (Long) -> String? = ::readSystemdUserStateFile,
            ): String? {
                fun findSinglePath(vararg commands: List<String>): String? {
                    for (cmd in commands) {
                        val out = runQueryStdout(cmd, queryRunner) ?: continue
                        val matched = SESSION_PATH_RE.find(out)?.value
                        if (matched != null) return matched
                    }
                    return null
                }

                // 1. Direct PID lookup (works in traditional PAM session scopes).
                findSinglePath(
                    listOf(
                        "gdbus", "call", "--system", "--dest", "org.freedesktop.login1",
                        "--object-path", "/org/freedesktop/login1", "--method",
                        "org.freedesktop.login1.Manager.GetSessionByPID", pid.toString(),
                    ),
                    listOf(
                        "dbus-send", "--system", "--print-reply", "--dest=org.freedesktop.login1",
                        "/org/freedesktop/login1", "org.freedesktop.login1.Manager.GetSessionByPID",
                        "uint32:$pid",
                    ),
                )?.let { return it }

                // 2. XDG_SESSION_ID lookup (works under systemd --user graphical scopes).
                val xdgSessionId = env["XDG_SESSION_ID"]?.trim()?.takeIf { SAFE_SESSION_ID_RE.matches(it) }
                if (xdgSessionId != null) {
                    findSinglePath(
                        listOf(
                            "gdbus", "call", "--system", "--dest", "org.freedesktop.login1",
                            "--object-path", "/org/freedesktop/login1", "--method",
                            "org.freedesktop.login1.Manager.GetSession", xdgSessionId,
                        ),
                        listOf(
                            "dbus-send", "--system", "--print-reply", "--dest=org.freedesktop.login1",
                            "/org/freedesktop/login1", "org.freedesktop.login1.Manager.GetSession",
                            "string:$xdgSessionId",
                        ),
                    )?.let { return it }
                }

                // 3. GetSession("auto") (supported by systemd-logind for user-service graphical sessions).
                findSinglePath(
                    listOf(
                        "gdbus", "call", "--system", "--dest", "org.freedesktop.login1",
                        "--object-path", "/org/freedesktop/login1", "--method",
                        "org.freedesktop.login1.Manager.GetSession", "auto",
                    ),
                    listOf(
                        "dbus-send", "--system", "--print-reply", "--dest=org.freedesktop.login1",
                        "/org/freedesktop/login1", "org.freedesktop.login1.Manager.GetSession",
                        "string:auto",
                    ),
                )?.let { return it }

                // 4. ListSessions filtered to current UID/user, preferring a seated graphical session.
                for (cmd in listOf(
                    listOf(
                        "gdbus", "call", "--system", "--dest", "org.freedesktop.login1",
                        "--object-path", "/org/freedesktop/login1", "--method",
                        "org.freedesktop.login1.Manager.ListSessions",
                    ),
                    listOf(
                        "dbus-send", "--system", "--print-reply", "--dest=org.freedesktop.login1",
                        "/org/freedesktop/login1", "org.freedesktop.login1.Manager.ListSessions",
                    ),
                )) {
                    val out = runQueryStdout(cmd, queryRunner) ?: continue
                    parseListSessionsForUid(out, currentUid, currentUser)?.let { return it }
                }

                // 5. Minimal dbus-monitor-only system (no gdbus or dbus-send): derive exact escaped path from XDG_SESSION_ID
                // or /run/systemd/users/<uid> (which records DISPLAY=<sessionId> for the user's graphical session).
                if (xdgSessionId != null) {
                    return "/org/freedesktop/login1/session/${escapeLogindSessionId(xdgSessionId)}"
                }
                if (currentUid != null) {
                    val stateText = runCatching { systemdUserStateReader(currentUid) }.getOrNull()
                    val sessionId = stateText?.let(::parseSystemdUserDisplaySession)
                    if (sessionId != null) {
                        return "/org/freedesktop/login1/session/${escapeLogindSessionId(sessionId)}"
                    }
                }
                return null
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            // Direct CopyOnWriteArrayList iteration snapshots atomically and avoids Kotlin toList() size==1 race.
            for (proc in processes) {
                processes.remove(proc)
                destroyProcess(proc)
            }
            for (t in threads) {
                t.interrupt()
            }
            threads.clear()
        }

        private fun destroyProcess(proc: Process) {
            runCatching { proc.outputStream.close() }
            runCatching { proc.destroy() }
            val exited = runCatching {
                proc.waitFor(shutdownTimeoutMs.coerceAtLeast(50L), TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            if (!exited && proc.isAlive) {
                runCatching { proc.destroyForcibly() }
            }
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
        }
    }

    private interface CoreFoundation : Library {
        interface CFNotificationCallback : Callback {
            fun invoke(
                center: Pointer?,
                observer: Pointer?,
                name: Pointer?,
                obj: Pointer?,
                userInfo: Pointer?,
            )
        }

        fun CFNotificationCenterGetDistributedCenter(): Pointer?
        fun CFNotificationCenterAddObserver(
            center: Pointer,
            observer: Pointer,
            callBack: CFNotificationCallback,
            name: Pointer?,
            obj: Pointer?,
            suspensionBehavior: NativeLong,
        )
        fun CFNotificationCenterRemoveEveryObserver(center: Pointer, observer: Pointer)
        fun CFStringCreateWithCString(alloc: Pointer?, cStr: String, encoding: Int): Pointer?
        fun CFStringGetCString(theString: Pointer, buffer: ByteArray, bufferSize: NativeLong, encoding: Int): Boolean
        fun CFRelease(cf: Pointer)

        companion object {
            val INSTANCE: CoreFoundation? by lazy {
                if (!Platform.isMac()) null
                else runCatching { Native.load("CoreFoundation", CoreFoundation::class.java) as CoreFoundation }.getOrNull()
            }
        }
    }

    private class MacOsScreenLockBackend(
        private val onSessionLocked: () -> Unit,
        private val onSessionUnlocked: (() -> Unit)?,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        @Volatile
        private var centerRef: Pointer? = null
        // Pinned unique token & callback for the lifetime of the observer so JNA never GCs them.
        private val observerToken = Memory(8)
        private val callback = object : CoreFoundation.CFNotificationCallback {
            override fun invoke(
                center: Pointer?,
                observer: Pointer?,
                name: Pointer?,
                obj: Pointer?,
                userInfo: Pointer?,
            ) {
                if (closed.get() || name == null) return
                val cf = CoreFoundation.INSTANCE ?: return
                val buf = ByteArray(128)
                if (!cf.CFStringGetCString(name, buf, NativeLong(buf.size.toLong()), K_CF_STRING_ENCODING_UTF8)) return
                val nul = buf.indexOf(0.toByte()).let { if (it < 0) buf.size else it }
                val notificationName = String(buf, 0, nul, StandardCharsets.UTF_8)
                when (classifyMacOsNotification(notificationName)) {
                    SessionEvent.LOCKED -> runCatching { onSessionLocked() }
                    SessionEvent.UNLOCKED -> onSessionUnlocked?.let { runCatching { it() } }
                    null -> Unit
                }
            }
        }

        // M16: Distributed notifications are always delivered to the main AppKit/AWT run loop on macOS,
        // so register directly in start() and keep observers active until close() instead of running
        // an empty private CFRunLoop that exits immediately and removes every observer.
        fun start(): Boolean {
            val cf = CoreFoundation.INSTANCE ?: return false
            val center = cf.CFNotificationCenterGetDistributedCenter() ?: return false
            centerRef = center
            val lockName = cf.CFStringCreateWithCString(null, MACOS_SCREEN_LOCKED_NOTIFICATION, K_CF_STRING_ENCODING_UTF8)
            val unlockName = cf.CFStringCreateWithCString(null, MACOS_SCREEN_UNLOCKED_NOTIFICATION, K_CF_STRING_ENCODING_UTF8)
            var registered = false
            try {
                if (lockName != null) {
                    cf.CFNotificationCenterAddObserver(
                        center = center,
                        observer = observerToken,
                        callBack = callback,
                        name = lockName,
                        obj = null,
                        suspensionBehavior = NativeLong(CF_NOTIFICATION_DELIVER_IMMEDIATELY),
                    )
                    registered = true
                }
                if (unlockName != null) {
                    cf.CFNotificationCenterAddObserver(
                        center = center,
                        observer = observerToken,
                        callBack = callback,
                        name = unlockName,
                        obj = null,
                        suspensionBehavior = NativeLong(CF_NOTIFICATION_DELIVER_IMMEDIATELY),
                    )
                    registered = true
                }
            } finally {
                if (lockName != null) runCatching { cf.CFRelease(lockName) }
                if (unlockName != null) runCatching { cf.CFRelease(unlockName) }
            }
            if (!registered) {
                centerRef = null
            }
            return registered
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val cf = CoreFoundation.INSTANCE ?: return
            val center = centerRef ?: return
            centerRef = null
            runCatching { cf.CFNotificationCenterRemoveEveryObserver(center, observerToken) }
        }
    }

    companion object {
        /** `WM_WTSSESSION_CHANGE`, sent to windows registered with `WTSRegisterSessionNotification`. */
        internal const val WM_WTSSESSION_CHANGE = 0x02B1
        internal const val WTS_CONSOLE_DISCONNECT = 0x2
        internal const val WTS_REMOTE_DISCONNECT = 0x4
        internal const val WTS_SESSION_LOCK = 0x7
        internal const val WTS_SESSION_UNLOCK = 0x8

        internal const val MACOS_SCREEN_LOCKED_NOTIFICATION = "com.apple.screenIsLocked"
        internal const val MACOS_SCREEN_UNLOCKED_NOTIFICATION = "com.apple.screenIsUnlocked"

        private const val K_CF_STRING_ENCODING_UTF8 = 0x08000100
        private const val CF_NOTIFICATION_DELIVER_IMMEDIATELY = 4L

        /** True for the session-change notifications after which the person at the PC may no longer be the user. */
        internal fun isSessionLockEvent(message: Int, wParam: Long): Boolean =
            message == WM_WTSSESSION_CHANGE &&
                wParam.toInt() in setOf(WTS_SESSION_LOCK, WTS_CONSOLE_DISCONNECT, WTS_REMOTE_DISCONNECT)

        /** True when the Windows session has been unlocked (`WTS_SESSION_UNLOCK`). */
        internal fun isSessionUnlockEvent(message: Int, wParam: Long): Boolean =
            message == WM_WTSSESSION_CHANGE && wParam.toInt() == WTS_SESSION_UNLOCK

        /** Maps macOS distributed notification names to session lock/unlock events. */
        internal fun classifyMacOsNotification(notificationName: String): SessionEvent? = when (notificationName.trim()) {
            MACOS_SCREEN_LOCKED_NOTIFICATION -> SessionEvent.LOCKED
            MACOS_SCREEN_UNLOCKED_NOTIFICATION -> SessionEvent.UNLOCKED
            else -> null
        }

        /** Starts the session lock monitor on Windows, Linux, or macOS. */
        fun start(onSessionLocked: () -> Unit): WindowsSessionLockMonitor? =
            start(onSessionLocked = onSessionLocked, onSessionUnlocked = null)

        /** Starts the session lock/unlock monitor on Windows, Linux, or macOS. */
        fun start(
            onSessionLocked: () -> Unit,
            onSessionUnlocked: (() -> Unit)?,
        ): WindowsSessionLockMonitor? = when {
            Platform.isWindows() -> runCatching {
                val backend = Win32WtsBackend(onSessionLocked, onSessionUnlocked).apply { start() }
                WindowsSessionLockMonitor(backend)
            }.getOrNull()
            Platform.isLinux() -> runCatching {
                val backend = LinuxDbusLockBackend(onSessionLocked, onSessionUnlocked).apply { start() }
                WindowsSessionLockMonitor(backend)
            }.getOrNull()
            Platform.isMac() -> runCatching {
                val backend = MacOsScreenLockBackend(onSessionLocked, onSessionUnlocked)
                if (backend.start()) WindowsSessionLockMonitor(backend) else null
            }.getOrNull()
            else -> null
        }
    }
}
