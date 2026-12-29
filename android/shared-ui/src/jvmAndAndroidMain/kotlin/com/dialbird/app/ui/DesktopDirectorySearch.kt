package com.dialbird.app.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/** Window-scoped so Ctrl+F / Cmd+F and F5 / Ctrl+R / Cmd+R work from the navigation rail or before any control has focus. */
class DesktopDirectorySearch {
    internal var target: FocusRequester? = null
    internal var onOpenSearch: (() -> Unit)? = null
    internal var onRefresh: (() -> Unit)? = null

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (event.isDirectoryFindShortcut()) {
            val openAction = onOpenSearch
            if (openAction != null) {
                if (event.dialbirdRepeatCount == 0) openAction()
                return true
            }
            return target?.requestFocusSafely() == true
        }
        if (event.isDesktopRefreshShortcut()) {
            val refreshAction = onRefresh ?: return false
            if (event.dialbirdRepeatCount == 0) refreshAction()
            return true
        }
        return false
    }
}

val LocalDesktopDirectorySearch = staticCompositionLocalOf<DesktopDirectorySearch?> { null }

internal fun isMacOsDesktop(
    sdkInt: Int = PlatformSystemInfo.sdkInt,
    osName: String = System.getProperty("os.name").orEmpty(),
): Boolean = sdkInt == 0 && (osName.contains("mac", ignoreCase = true) || osName.contains("darwin", ignoreCase = true))

internal fun supportsDisplayAfr(
    sdkInt: Int = PlatformSystemInfo.sdkInt,
    osName: String = System.getProperty("os.name").orEmpty(),
): Boolean = sdkInt > 0 || osName.contains("win", ignoreCase = true)

internal fun KeyEvent.isDirectoryFindShortcut(isMacOs: Boolean = isMacOsDesktop()): Boolean {
    if (type != KeyEventType.KeyDown || isAltPressed || isShiftPressed || !isFKey()) return false
    return if (isMacOs) {
        isMetaPressed xor isCtrlPressed
    } else {
        isCtrlPressed && !isMetaPressed
    }
}

internal fun KeyEvent.isDesktopRefreshShortcut(isMacOs: Boolean = isMacOsDesktop()): Boolean {
    if (type != KeyEventType.KeyDown || isAltPressed || isShiftPressed) return false
    if (key == Key.F5 && !isCtrlPressed && !isMetaPressed) return true
    if (key != Key.R) return false
    return if (isMacOs) {
        isMetaPressed xor isCtrlPressed
    } else {
        isCtrlPressed && !isMetaPressed
    }
}

fun KeyEvent.isDesktopFullscreenShortcut(isMacOs: Boolean = isMacOsDesktop()): Boolean {
    if (type != KeyEventType.KeyDown) return false
    if (!isMacOs && key == Key.F11 && !isCtrlPressed && !isAltPressed && !isShiftPressed && !isMetaPressed) {
        return true
    }
    if ((key == Key.Enter || key == Key.NumPadEnter) && isAltPressed && !isCtrlPressed && !isShiftPressed && !isMetaPressed) {
        return true
    }
    return isMacOs && isCtrlPressed && isMetaPressed && !isAltPressed && !isShiftPressed && isFKey()
}
