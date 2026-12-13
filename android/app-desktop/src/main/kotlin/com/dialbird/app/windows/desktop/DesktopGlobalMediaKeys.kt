package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdStore
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Win32 virtual-key codes for the hardware media keys (AWT maps them to VK_UNDEFINED). */
object DesktopMediaKeys {
    const val VK_MEDIA_NEXT_TRACK = 0xB0
    const val VK_MEDIA_PREV_TRACK = 0xB1
    const val VK_MEDIA_STOP = 0xB2
    const val VK_MEDIA_PLAY_PAUSE = 0xB3

    val ALL: List<Int> = listOf(VK_MEDIA_PLAY_PAUSE, VK_MEDIA_STOP, VK_MEDIA_NEXT_TRACK, VK_MEDIA_PREV_TRACK)

    /** Single dispatch used by both the focused-window hook and the global (unfocused / tray) hot keys. */
    fun dispatch(store: DialbirdStore, vkCode: Int) {
        val playerOpen = store.uiState.value.singlePlayer.isSinglePlayerOpen
        when (vkCode) {
            VK_MEDIA_PLAY_PAUSE -> store.togglePauseSinglePlayer()
            VK_MEDIA_STOP -> if (playerOpen) store.closeSinglePlayer()
            VK_MEDIA_NEXT_TRACK -> if (playerOpen) store.zapChannel(1)
            VK_MEDIA_PREV_TRACK -> if (playerOpen) store.zapChannel(-1)
        }
    }
}

/**
 * D-38: system-wide hardware media keys while Dialbird is actually playing, including when another app has focus or
 * the window is hidden to the tray with background live audio (the focused-window `WH_KEYBOARD` hook only sees keys
 * while Dialbird's own window is focused and visible).
 *
 * `RegisterHotKey` pre-empts the shell's media-session arbitration for every other app, so keys are claimed only
 * while slot 0 is really playing (not paused, not stopped/suspended by hide-to-tray, not ended or failed) and are
 * released otherwise; a paused or suspended Dialbird is still reachable through its Windows media session
 * ([WindowsSystemMediaControls]) when the shell considers it current. A key another program already holds is skipped.
 */
class DesktopGlobalMediaKeys(
    private val backend: Backend?,
) : Closeable {

    interface Backend : Closeable {
        /** Claims (`true`) or releases (`false`) the media keys; idempotent. */
        fun setRegistered(registered: Boolean)
    }

    private val lock = Any()
    private var active = false
    private var closed = false

    val isActive: Boolean get() = synchronized(lock) { active }

    fun setActive(shouldHold: Boolean) {
        val b = backend ?: return
        synchronized(lock) {
            if (closed || active == shouldHold) return
            active = shouldHold
        }
        runCatching { b.setRegistered(shouldHold) }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            active = false
        }
        runCatching { backend?.close() }
    }

    companion object {
        /**
         * Slot 0 is playing or buffering towards play: a paused player, a slot stopped by hide-to-tray (D-16), and an
         * ended or failed stream all report false.
         */
        fun isSlotActivelyPlaying(slot: PlayerSlotState?, isPaused: Boolean): Boolean =
            !isPaused && slot != null && slot.playWhenReady &&
                (slot.status == SlotPlaybackStatus.READY || slot.status == SlotPlaybackStatus.BUFFERING)

        /** Media keys are claimed globally only while a single (non multi-view, not cast) player is actively playing. */
        fun shouldHoldMediaKeys(isSinglePlayerOpen: Boolean, isCasting: Boolean, isActivelyPlaying: Boolean): Boolean =
            isSinglePlayerOpen && !isCasting && isActivelyPlaying

        /**
         * Whether an unfocused media button may start or switch playback. While the window is hidden to the tray only
         * already-running (background live audio) playback may be driven; a player that hide-to-tray stopped or
         * paused must not be restarted invisibly (Background Live Audio off, parental lock).
         */
        fun allowsStartFromMediaButton(windowVisible: Boolean, isActivelyPlaying: Boolean): Boolean =
            windowVisible || isActivelyPlaying

        fun createForCurrentOs(onMediaKey: (Int) -> Unit): DesktopGlobalMediaKeys =
            DesktopGlobalMediaKeys(if (Platform.isWindows()) Win32HotKeyBackend(onMediaKey) else null)
    }
}

/**
 * `RegisterHotKey(NULL, ...)` posts `WM_HOTKEY` to the registering thread's queue, so registration, the message
 * loop and unregistration all run on one dedicated daemon thread driven by `PostThreadMessage`.
 */
private class Win32HotKeyBackend(
    private val onMediaKey: (Int) -> Unit,
) : DesktopGlobalMediaKeys.Backend {
    private val ready = CountDownLatch(1)

    @Volatile
    private var threadId = 0

    @Volatile
    private var started = false

    private val registeredIds = HashSet<Int>()

    private fun ensureThread(): Boolean {
        if (!started) {
            synchronized(this) {
                if (!started) {
                    started = true
                    Thread(::runLoop, "dialbird-global-media-keys").apply {
                        isDaemon = true
                        start()
                    }
                }
            }
        }
        return ready.await(2, TimeUnit.SECONDS) && threadId != 0
    }

    private fun runLoop() {
        val user32 = User32.INSTANCE
        val msg = WinUser.MSG()
        try {
            threadId = Kernel32.INSTANCE.GetCurrentThreadId()
            // Force creation of this thread's message queue before anyone posts to it.
            user32.PeekMessage(msg, null, 0, 0, PM_NOREMOVE)
        } finally {
            ready.countDown()
        }
        while (true) {
            val r = user32.GetMessage(msg, null, 0, 0)
            if (r == 0 || r == -1) break
            when (msg.message) {
                WinUser.WM_HOTKEY -> {
                    val vk = HOTKEY_ID_BASE.let { base -> msg.wParam.toInt() - base }
                        .takeIf { it in 0 until DesktopMediaKeys.ALL.size }
                        ?.let { DesktopMediaKeys.ALL[it] }
                    if (vk != null) runCatching { onMediaKey(vk) }
                }
                WM_APP_REGISTER -> registerAll(user32)
                WM_APP_UNREGISTER -> unregisterAll(user32)
            }
        }
        unregisterAll(user32)
    }

    private fun registerAll(user32: User32) {
        DesktopMediaKeys.ALL.forEachIndexed { index, vk ->
            val id = HOTKEY_ID_BASE + index
            if (id in registeredIds) return@forEachIndexed
            if (runCatching { user32.RegisterHotKey(null, id, MOD_NOREPEAT, vk) }.getOrDefault(false)) {
                registeredIds.add(id)
            }
        }
    }

    private fun unregisterAll(user32: User32) {
        registeredIds.forEach { id -> runCatching { user32.UnregisterHotKey(null, id) } }
        registeredIds.clear()
    }

    override fun setRegistered(registered: Boolean) {
        if (!registered && !started) return
        if (!ensureThread()) return
        User32.INSTANCE.PostThreadMessage(
            threadId,
            if (registered) WM_APP_REGISTER else WM_APP_UNREGISTER,
            WinDef.WPARAM(0),
            WinDef.LPARAM(0),
        )
    }

    override fun close() {
        if (!started || threadId == 0) return
        User32.INSTANCE.PostThreadMessage(threadId, WinUser.WM_QUIT, WinDef.WPARAM(0), WinDef.LPARAM(0))
    }

    private companion object {
        const val HOTKEY_ID_BASE = 0xB100
        const val MOD_NOREPEAT = 0x4000
        const val PM_NOREMOVE = 0x0000
        const val WM_APP_REGISTER = 0x8000 + 0x31
        const val WM_APP_UNREGISTER = 0x8000 + 0x32
    }
}
