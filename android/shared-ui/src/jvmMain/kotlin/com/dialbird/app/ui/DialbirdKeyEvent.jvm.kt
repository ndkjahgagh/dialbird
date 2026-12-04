package com.dialbird.app.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.utf16CodePoint

actual val KeyEvent.dialbirdRepeatCount: Int get() = 0
actual val KeyEvent.dialbirdIsCanceled: Boolean get() = false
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
actual fun KeyEvent.isBackOrEscapeKey(): Boolean = key == Key.Escape || key == Key.Back
actual fun KeyEvent.isEscapeKey(): Boolean = key == Key.Escape
actual fun KeyEvent.isBackKey(): Boolean = key == Key.Back
actual fun KeyEvent.isConfirmKeyPress(): Boolean = isConfirmKey(key)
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

actual fun KeyEvent.dialbirdDigitCharOrNull(): Char? = when (key) {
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

actual fun KeyEvent.dialbirdKeyChar(): DialbirdKeyCharResult {
    val cp = utf16CodePoint
    return if (cp > 0 && !Character.isISOControl(cp)) {
        DialbirdKeyCharResult.Printable(cp.toChar().toString())
    } else {
        DialbirdKeyCharResult.None
    }
}
