package com.dialbird.app.windows.desktop

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.platform.win32.Wtsapi32
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D-20: reports when the Windows session is locked (Win+L, lock screen, idle lock, Fast User Switching or a dropped
 * remote session) so an unlocked Parental Controls or Kids-settings session is re-locked once the user walks away.
 *
 * Best effort: a hidden, never-shown window on its own message-loop thread registered through
 * `WTSRegisterSessionNotification`. If the window or the registration cannot be created the monitor stays inert;
 * minimize and hide-to-tray re-locking keep working without it. [onSessionLocked] runs on the monitor thread.
 */
internal class WindowsSessionLockMonitor private constructor(
    private val onSessionLocked: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    @Volatile
    private var hwnd: WinDef.HWND? = null
    private val className = "DialbirdSessionLockMonitor${System.identityHashCode(this)}"

    // Held in a field for the monitor's lifetime so JNA never garbage-collects the native callback.
    private val windowProc = object : WinUser.WindowProc {
        override fun callback(hwnd: WinDef.HWND?, uMsg: Int, wParam: WinDef.WPARAM?, lParam: WinDef.LPARAM?): WinDef.LRESULT {
            if (isSessionLockEvent(uMsg, wParam?.toLong() ?: 0L)) {
                runCatching { onSessionLocked() }
            }
            if (uMsg == WinUser.WM_DESTROY) {
                runCatching { Wtsapi32.INSTANCE.WTSUnRegisterSessionNotification(hwnd) }
                User32.INSTANCE.PostQuitMessage(0)
                return WinDef.LRESULT(0)
            }
            return User32.INSTANCE.DefWindowProc(hwnd, uMsg, wParam, lParam)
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

    companion object {
        /** `WM_WTSSESSION_CHANGE`, sent to windows registered with `WTSRegisterSessionNotification`. */
        internal const val WM_WTSSESSION_CHANGE = 0x02B1
        internal const val WTS_CONSOLE_DISCONNECT = 0x2
        internal const val WTS_REMOTE_DISCONNECT = 0x4
        internal const val WTS_SESSION_LOCK = 0x7

        /** True for the session-change notifications after which the person at the PC may no longer be the user. */
        internal fun isSessionLockEvent(message: Int, wParam: Long): Boolean =
            message == WM_WTSSESSION_CHANGE &&
                wParam.toInt() in setOf(WTS_SESSION_LOCK, WTS_CONSOLE_DISCONNECT, WTS_REMOTE_DISCONNECT)

        /** Starts the monitor on Windows; returns null elsewhere or when the native libraries cannot be loaded. */
        fun start(onSessionLocked: () -> Unit): WindowsSessionLockMonitor? {
            if (!Platform.isWindows()) return null
            return runCatching {
                val monitor = WindowsSessionLockMonitor(onSessionLocked)
                Thread({ runCatching { monitor.runMessageLoop() } }, "dialbird-session-lock-monitor").apply {
                    isDaemon = true
                    start()
                }
                monitor
            }.getOrNull()
        }
    }
}
