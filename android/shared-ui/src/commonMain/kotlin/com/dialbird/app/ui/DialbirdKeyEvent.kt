package com.dialbird.app.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key

sealed interface DialbirdKeyCharResult {
    data object None : DialbirdKeyCharResult
    data object CombiningAccent : DialbirdKeyCharResult
    data class Printable(val text: String) : DialbirdKeyCharResult
}

fun isConfirmKey(key: Key): Boolean =
    key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter

expect val KeyEvent.dialbirdRepeatCount: Int
expect val KeyEvent.dialbirdIsCanceled: Boolean
expect val KeyEvent.dialbirdIsLongPress: Boolean

expect fun KeyEvent.isMenuOrButtonY(): Boolean
expect fun KeyEvent.isMenuKey(): Boolean
expect fun KeyEvent.isInfoKey(): Boolean
expect fun KeyEvent.isGuideKey(): Boolean
expect fun KeyEvent.isTvKey(): Boolean
expect fun KeyEvent.isSearchKey(): Boolean
expect fun KeyEvent.isChannelUpKey(): Boolean
expect fun KeyEvent.isChannelDownKey(): Boolean
expect fun KeyEvent.isMediaPlayPauseKey(): Boolean
expect fun KeyEvent.isMediaPlayKey(): Boolean
expect fun KeyEvent.isMediaPauseKey(): Boolean
expect fun KeyEvent.isMediaFastForwardKey(): Boolean
expect fun KeyEvent.isMediaRewindKey(): Boolean
expect fun KeyEvent.isCaptionsKey(): Boolean
expect fun KeyEvent.isProgRedKey(): Boolean
expect fun KeyEvent.isProgGreenKey(): Boolean
expect fun KeyEvent.isProgYellowKey(): Boolean
expect fun KeyEvent.isProgBlueKey(): Boolean
expect fun KeyEvent.isBackOrEscapeKey(): Boolean
expect fun KeyEvent.isEscapeKey(): Boolean
expect fun KeyEvent.isBackKey(): Boolean
expect fun KeyEvent.isConfirmKeyPress(): Boolean
expect fun KeyEvent.isVolumeKey(): Boolean
expect fun KeyEvent.isDpadUpKey(): Boolean
expect fun KeyEvent.isDpadDownKey(): Boolean
expect fun KeyEvent.isDpadLeftKey(): Boolean
expect fun KeyEvent.isDpadRightKey(): Boolean
expect fun KeyEvent.isPageUpKey(): Boolean
expect fun KeyEvent.isPageDownKey(): Boolean
expect fun KeyEvent.isSpaceKey(): Boolean
expect fun KeyEvent.isFKey(): Boolean
expect fun KeyEvent.isGKey(): Boolean
expect fun KeyEvent.isMKey(): Boolean
expect fun KeyEvent.isPlusKey(): Boolean
expect fun KeyEvent.isMinusKey(): Boolean
expect fun KeyEvent.isDeleteKey(): Boolean
expect fun KeyEvent.dialbirdDigitCharOrNull(): Char?
expect fun KeyEvent.dialbirdKeyChar(): DialbirdKeyCharResult
