package com.dialbird.app.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import java.awt.GraphicsEnvironment
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent as AwtKeyEvent
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

private object JvmKeyRepeatTracker {
    private const val MAX_SEEN_EVENTS = 64
    private val lock = Any()
    private val pressedRepeatCounts = HashMap<Long, Int>()
    private val pressedByAwtCode = HashMap<Int, Long>()
    private val seenEventOrder = ArrayDeque<Any>(MAX_SEEN_EVENTS)
    private val seenEvents = IdentityHashMap<Any, Int>()
    private val awtHookInstalled = AtomicBoolean(false)

    private fun ensureAwtReleaseHook() {
        if (!awtHookInstalled.compareAndSet(false, true)) return
        runCatching {
            if (!GraphicsEnvironment.isHeadless()) {
                KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(
                    KeyEventDispatcher { awtEvent ->
                        if (awtEvent.id == AwtKeyEvent.KEY_RELEASED) {
                            synchronized(lock) {
                                pressedByAwtCode.remove(awtEvent.keyCode)?.let { composeCode ->
                                    pressedRepeatCounts.remove(composeCode)
                                }
                                if (awtEvent.keyCode == AwtKeyEvent.VK_ESCAPE) {
                                    pressedRepeatCounts.remove(Key.Escape.keyCode)
                                    pressedRepeatCounts.remove(Key.Back.keyCode)
                                } else if (awtEvent.keyCode == AwtKeyEvent.VK_ENTER) {
                                    pressedRepeatCounts.remove(Key.Enter.keyCode)
                                    pressedRepeatCounts.remove(Key.NumPadEnter.keyCode)
                                }
                            }
                        }
                        false
                    },
                )
            }
        }
    }

    fun repeatCountFor(event: KeyEvent): Int {
        ensureAwtReleaseHook()
        val code = event.key.keyCode
        val native = event.nativeKeyEvent
        val awtCode = (native as? AwtKeyEvent)?.keyCode
        synchronized(lock) {
            seenEvents[native]?.let { return it }
            val count = when (event.type) {
                KeyEventType.KeyDown -> {
                    val next = pressedRepeatCounts[code]?.plus(1) ?: 0
                    pressedRepeatCounts[code] = next
                    if (awtCode != null) pressedByAwtCode[awtCode] = code
                    next
                }
                KeyEventType.KeyUp -> {
                    pressedRepeatCounts.remove(code)
                    if (awtCode != null) pressedByAwtCode.remove(awtCode)
                    0
                }
                else -> 0
            }
            if (seenEventOrder.size >= MAX_SEEN_EVENTS) {
                val oldest = seenEventOrder.removeFirst()
                seenEvents.remove(oldest)
            }
            seenEventOrder.addLast(native)
            seenEvents[native] = count
            return count
        }
    }

    fun observeKeyUp(event: KeyEvent) {
        if (event.type != KeyEventType.KeyUp) return
        val code = event.key.keyCode
        val awtCode = (event.nativeKeyEvent as? AwtKeyEvent)?.keyCode
        synchronized(lock) {
            pressedRepeatCounts.remove(code)
            if (awtCode != null) pressedByAwtCode.remove(awtCode)
        }
    }

    fun clearBackKeys() {
        synchronized(lock) {
            pressedRepeatCounts.remove(Key.Escape.keyCode)
            pressedRepeatCounts.remove(Key.Back.keyCode)
            pressedByAwtCode.remove(AwtKeyEvent.VK_ESCAPE)
        }
    }

    fun resetPressedKeys() {
        synchronized(lock) {
            pressedRepeatCounts.clear()
            pressedByAwtCode.clear()
        }
    }
}

internal fun resetJvmKeyRepeatState() {
    JvmKeyRepeatTracker.resetPressedKeys()
}

internal fun resetJvmBackKeyRepeatState() {
    JvmKeyRepeatTracker.clearBackKeys()
}

internal fun observeJvmKeyUp(event: KeyEvent) {
    JvmKeyRepeatTracker.observeKeyUp(event)
}

actual val KeyEvent.dialbirdRepeatCount: Int get() = JvmKeyRepeatTracker.repeatCountFor(this)
actual val KeyEvent.dialbirdIsCanceled: Boolean get() {
    JvmKeyRepeatTracker.observeKeyUp(this)
    return false
}
actual val KeyEvent.dialbirdIsLongPress: Boolean get() = false

actual fun KeyEvent.isMenuOrButtonY(): Boolean = key == Key.Menu || key == Key.ButtonY
actual fun KeyEvent.isMenuKey(): Boolean = key == Key.Menu
actual fun KeyEvent.isInfoKey(): Boolean = key == Key.Info
actual fun KeyEvent.isGuideKey(): Boolean = key == Key.Guide
actual fun KeyEvent.isTvKey(): Boolean = key == Key.Tv
actual fun KeyEvent.isSearchKey(): Boolean = key == Key.Search
actual fun KeyEvent.isChannelUpKey(): Boolean = key == Key.ChannelUp
actual fun KeyEvent.isChannelDownKey(): Boolean = key == Key.ChannelDown
actual fun KeyEvent.isMediaPlayPauseKey(): Boolean = key == Key.MediaPlayPause
actual fun KeyEvent.isMediaPlayKey(): Boolean = key == Key.MediaPlay
actual fun KeyEvent.isMediaPauseKey(): Boolean = key == Key.MediaPause
actual fun KeyEvent.isMediaFastForwardKey(): Boolean = key == Key.MediaFastForward
actual fun KeyEvent.isMediaRewindKey(): Boolean = key == Key.MediaRewind
actual fun KeyEvent.isCaptionsKey(): Boolean = key == Key.Captions
actual fun KeyEvent.isProgRedKey(): Boolean = key == Key.ProgramRed
actual fun KeyEvent.isProgGreenKey(): Boolean = key == Key.ProgramGreen
actual fun KeyEvent.isProgYellowKey(): Boolean = key == Key.ProgramYellow
actual fun KeyEvent.isProgBlueKey(): Boolean = key == Key.ProgramBlue
actual fun KeyEvent.isBackOrEscapeKey(): Boolean {
    JvmKeyRepeatTracker.observeKeyUp(this)
    return key == Key.Escape || key == Key.Back
}
actual fun KeyEvent.isEscapeKey(): Boolean {
    JvmKeyRepeatTracker.observeKeyUp(this)
    return key == Key.Escape
}
actual fun KeyEvent.isBackKey(): Boolean {
    JvmKeyRepeatTracker.observeKeyUp(this)
    return key == Key.Back
}
actual fun KeyEvent.isConfirmKeyPress(): Boolean {
    JvmKeyRepeatTracker.observeKeyUp(this)
    return isConfirmKey(key)
}
actual fun KeyEvent.isVolumeKey(): Boolean = key == Key.VolumeUp || key == Key.VolumeDown || key == Key.VolumeMute
actual fun KeyEvent.isDpadUpKey(): Boolean = key == Key.DirectionUp
actual fun KeyEvent.isDpadDownKey(): Boolean = key == Key.DirectionDown
actual fun KeyEvent.isDpadLeftKey(): Boolean = key == Key.DirectionLeft
actual fun KeyEvent.isDpadRightKey(): Boolean = key == Key.DirectionRight
actual fun KeyEvent.isPageUpKey(): Boolean = key == Key.PageUp
actual fun KeyEvent.isPageDownKey(): Boolean = key == Key.PageDown
actual fun KeyEvent.isSpaceKey(): Boolean = key == Key.Spacebar
actual fun KeyEvent.isFKey(): Boolean = key == Key.F
actual fun KeyEvent.isGKey(): Boolean = key == Key.G
actual fun KeyEvent.isMKey(): Boolean = key == Key.M
actual fun KeyEvent.isPlusKey(): Boolean = key == Key.Equals || key == Key.NumPadAdd
actual fun KeyEvent.isMinusKey(): Boolean = key == Key.Minus || key == Key.NumPadSubtract
actual fun KeyEvent.isDeleteKey(): Boolean = key == Key.Backspace || key == Key.Delete

actual fun KeyEvent.dialbirdDigitCharOrNull(): Char? {
    JvmKeyRepeatTracker.observeKeyUp(this)
    return when (key) {
        Key.Zero, Key.NumPad0 -> '0'
        Key.One, Key.NumPad1 -> '1'
        Key.Two, Key.NumPad2 -> '2'
        Key.Three, Key.NumPad3 -> '3'
        Key.Four, Key.NumPad4 -> '4'
        Key.Five, Key.NumPad5 -> '5'
        Key.Six, Key.NumPad6 -> '6'
        Key.Seven, Key.NumPad7 -> '7'
        Key.Eight, Key.NumPad8 -> '8'
        Key.Nine, Key.NumPad9 -> '9'
        else -> null
    }
}

actual fun KeyEvent.dialbirdKeyChar(): DialbirdKeyCharResult {
    val cp = utf16CodePoint
    return if (cp > 0 && !Character.isISOControl(cp) && Character.isValidCodePoint(cp)) {
        DialbirdKeyCharResult.Printable(String(Character.toChars(cp)))
    } else {
        DialbirdKeyCharResult.None
    }
}
