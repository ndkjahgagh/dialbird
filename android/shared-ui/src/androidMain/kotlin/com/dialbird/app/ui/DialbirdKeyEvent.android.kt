package com.dialbird.app.ui

import android.view.KeyCharacterMap
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.ui.input.key.KeyEvent

actual val KeyEvent.dialbirdRepeatCount: Int get() = nativeKeyEvent.repeatCount
actual val KeyEvent.dialbirdIsCanceled: Boolean get() = nativeKeyEvent.isCanceled
actual val KeyEvent.dialbirdIsLongPress: Boolean get() = nativeKeyEvent.isLongPress

actual fun KeyEvent.isMenuOrButtonY(): Boolean {
    val kc = nativeKeyEvent.keyCode
    return kc == AndroidKeyEvent.KEYCODE_MENU || kc == AndroidKeyEvent.KEYCODE_BUTTON_Y
}

actual fun KeyEvent.isMenuKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MENU
actual fun KeyEvent.isInfoKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_INFO
actual fun KeyEvent.isGuideKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_GUIDE
actual fun KeyEvent.isTvKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_TV
actual fun KeyEvent.isSearchKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_SEARCH
actual fun KeyEvent.isChannelUpKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_CHANNEL_UP
actual fun KeyEvent.isChannelDownKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_CHANNEL_DOWN
actual fun KeyEvent.isMediaPlayPauseKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
actual fun KeyEvent.isMediaPlayKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PLAY
actual fun KeyEvent.isMediaPauseKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PAUSE
actual fun KeyEvent.isMediaFastForwardKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD
actual fun KeyEvent.isMediaRewindKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MEDIA_REWIND
actual fun KeyEvent.isCaptionsKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_CAPTIONS
actual fun KeyEvent.isProgRedKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_PROG_RED
actual fun KeyEvent.isProgGreenKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_PROG_GREEN
actual fun KeyEvent.isProgYellowKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_PROG_YELLOW
actual fun KeyEvent.isProgBlueKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_PROG_BLUE
actual fun KeyEvent.isBackOrEscapeKey(): Boolean {
    val kc = nativeKeyEvent.keyCode
    return kc == AndroidKeyEvent.KEYCODE_BACK || kc == AndroidKeyEvent.KEYCODE_ESCAPE
}
actual fun KeyEvent.isEscapeKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_ESCAPE
actual fun KeyEvent.isBackKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_BACK

actual fun KeyEvent.isConfirmKeyPress(): Boolean {
    val kc = nativeKeyEvent.keyCode
    return kc == AndroidKeyEvent.KEYCODE_DPAD_CENTER ||
        kc == AndroidKeyEvent.KEYCODE_ENTER ||
        kc == AndroidKeyEvent.KEYCODE_NUMPAD_ENTER
}

actual fun KeyEvent.isVolumeKey(): Boolean {
    val kc = nativeKeyEvent.keyCode
    return kc == AndroidKeyEvent.KEYCODE_VOLUME_UP ||
        kc == AndroidKeyEvent.KEYCODE_VOLUME_DOWN ||
        kc == AndroidKeyEvent.KEYCODE_VOLUME_MUTE
}

actual fun KeyEvent.isDpadUpKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_DPAD_UP
actual fun KeyEvent.isDpadDownKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_DPAD_DOWN
actual fun KeyEvent.isDpadLeftKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_DPAD_LEFT
actual fun KeyEvent.isDpadRightKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_DPAD_RIGHT
actual fun KeyEvent.isPageUpKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_PAGE_UP
actual fun KeyEvent.isPageDownKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_PAGE_DOWN
actual fun KeyEvent.isSpaceKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_SPACE
actual fun KeyEvent.isFKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_F
actual fun KeyEvent.isGKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_G
actual fun KeyEvent.isMKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_M
actual fun KeyEvent.isPlusKey(): Boolean =
    nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_EQUALS ||
        nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_PLUS ||
        nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_NUMPAD_ADD
actual fun KeyEvent.isMinusKey(): Boolean =
    nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_MINUS ||
        nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_NUMPAD_SUBTRACT
actual fun KeyEvent.isDeleteKey(): Boolean = nativeKeyEvent.keyCode == AndroidKeyEvent.KEYCODE_DEL

actual fun KeyEvent.dialbirdDigitCharOrNull(): Char? {
    val kc = nativeKeyEvent.keyCode
    return when (kc) {
        in AndroidKeyEvent.KEYCODE_0..AndroidKeyEvent.KEYCODE_9 -> ('0'.code + (kc - AndroidKeyEvent.KEYCODE_0)).toChar()
        in AndroidKeyEvent.KEYCODE_NUMPAD_0..AndroidKeyEvent.KEYCODE_NUMPAD_9 -> ('0'.code + (kc - AndroidKeyEvent.KEYCODE_NUMPAD_0)).toChar()
        else -> null
    }
}

actual fun KeyEvent.dialbirdKeyChar(): DialbirdKeyCharResult {
    val ch = nativeKeyEvent.unicodeChar
    return when {
        (ch and KeyCharacterMap.COMBINING_ACCENT) != 0 -> DialbirdKeyCharResult.CombiningAccent
        ch > 0 && Character.isValidCodePoint(ch) && !Character.isISOControl(ch) ->
            DialbirdKeyCharResult.Printable(String(Character.toChars(ch)))
        else -> DialbirdKeyCharResult.None
    }
}
