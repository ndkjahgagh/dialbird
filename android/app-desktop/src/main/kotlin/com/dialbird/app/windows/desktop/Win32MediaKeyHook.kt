package com.dialbird.app.windows.desktop

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import java.awt.Window
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Focused-window Win32 `WH_KEYBOARD` hook for hardware media keys (Play/Pause/Stop/Next/Prev),
 * since AWT maps Win32 `VK_MEDIA_*` (`0xB0..0xB3`) to `VK_UNDEFINED`.
 *
 * Hardening (VP1-DSK-10, VP3-DSK-04):
 * - Reuses [DesktopMediaKeys] `VK_MEDIA_*` constants instead of duplicating them.
 * - Deduplicates against an active Windows SMTC session (`skipWhenSmtcActive`): when SMTC is
 *   actively handling media buttons, skips dispatching duplicate `VK_MEDIA_*` presses so Play/Pause
 *   never double-toggles. When SMTC is inactive/disabled, consumes handled media keys (`LRESULT(1)`).
 * - Pins the callback while installed and guards dispatch with an [AtomicBoolean] closed flag so
 *   unhook/close races can never fire callbacks into disposed UI state or hit GC mid-callback.
 */
internal class Win32MediaKeyHook private constructor(
    private val hhook: WinUser.HHOOK,
    private val closed: AtomicBoolean,
    private val procRef: KeyboardHookProc,
) : Closeable {

    private interface KeyboardHookProc : WinUser.HOOKPROC {
        fun callback(nCode: Int, wParam: WinDef.WPARAM, lParam: WinDef.LPARAM): WinDef.LRESULT
    }

    internal enum class KeyHookDecision {
        PASS_THROUGH,
        DISPATCH_AND_CONSUME,
    }

    init {
        liveHooks.add(this)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            if (Platform.isWindows()) {
                runCatching { User32.INSTANCE.UnhookWindowsHookEx(hhook) }
            }
        } finally {
            liveHooks.remove(this)
        }
    }

    companion object {
        private const val HC_ACTION = 0
        private val liveHooks: MutableSet<Win32MediaKeyHook> = ConcurrentHashMap.newKeySet()

        /**
         * Pure decision helper for testing whether a keydown event should dispatch via this hook
         * and/or be consumed rather than forwarded to the next hook.
         */
        internal fun evaluateMediaKeyAction(
            vk: Int,
            isKeyDown: Boolean,
            wasUp: Boolean,
            closed: Boolean,
            smtcHandlingActive: Boolean,
        ): KeyHookDecision {
            if (closed || !isKeyDown || !wasUp) return KeyHookDecision.PASS_THROUGH
            if (vk !in DesktopMediaKeys.VK_MEDIA_NEXT_TRACK..DesktopMediaKeys.VK_MEDIA_PLAY_PAUSE) {
                return KeyHookDecision.PASS_THROUGH
            }
            if (smtcHandlingActive) {
                // SMTC delivers the hardware media command once; skip hook dispatch to prevent double-toggle.
                return KeyHookDecision.PASS_THROUGH
            }
            return KeyHookDecision.DISPATCH_AND_CONSUME
        }

        fun install(
            window: Window,
            isSmtcHandlingActive: () -> Boolean = { false },
            onMediaKey: (Int) -> Boolean,
        ): Win32MediaKeyHook? {
            if (!Platform.isWindows() || !window.isDisplayable) return null
            val hwndPtr = runCatching { Native.getWindowPointer(window) }.getOrNull() ?: return null
            val hwnd = WinDef.HWND(hwndPtr)
            val user32 = User32.INSTANCE
            val threadId = user32.GetWindowThreadProcessId(hwnd, null)
            if (threadId == 0) return null

            val closed = AtomicBoolean(false)
            val hookHandleRef = AtomicReference<WinUser.HHOOK?>(null)
            val proc = object : KeyboardHookProc {
                override fun callback(nCode: Int, wParam: WinDef.WPARAM, lParam: WinDef.LPARAM): WinDef.LRESULT {
                    if (nCode == HC_ACTION) {
                        val flags = lParam.toLong()
                        val isKeyDown = (flags and (1L shl 31)) == 0L
                        val wasUp = (flags and (1L shl 30)) == 0L
                        val vk = wParam.toInt()
                        val decision = evaluateMediaKeyAction(
                            vk = vk,
                            isKeyDown = isKeyDown,
                            wasUp = wasUp,
                            closed = closed.get(),
                            smtcHandlingActive = runCatching { isSmtcHandlingActive() }.getOrDefault(false),
                        )
                        if (decision == KeyHookDecision.DISPATCH_AND_CONSUME &&
                            runCatching { onMediaKey(vk) }.getOrDefault(false)
                        ) {
                            return WinDef.LRESULT(1)
                        }
                    }
                    return user32.CallNextHookEx(hookHandleRef.get(), nCode, wParam, lParam)
                }
            }
            val installed = user32.SetWindowsHookEx(WinUser.WH_KEYBOARD, proc, null, threadId)
            hookHandleRef.set(installed)
            return installed?.let { Win32MediaKeyHook(it, closed, proc) }
        }
    }
}
