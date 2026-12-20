package com.dialbird.app.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.type

/** Window-scoped so Ctrl+F works from the navigation rail or before any control has focus. */
class DesktopDirectorySearch {
    internal var target: FocusRequester? = null

    fun handleKeyEvent(event: KeyEvent): Boolean =
        event.isDirectoryFindShortcut() && target?.requestFocusSafely() == true
}

val LocalDesktopDirectorySearch = staticCompositionLocalOf<DesktopDirectorySearch?> { null }

internal fun KeyEvent.isDirectoryFindShortcut(): Boolean =
    type == KeyEventType.KeyDown && isCtrlPressed && !isAltPressed && !isShiftPressed && !isMetaPressed && isFKey()
