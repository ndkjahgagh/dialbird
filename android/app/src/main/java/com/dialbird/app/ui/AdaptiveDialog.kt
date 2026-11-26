package com.dialbird.app.ui

import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

@Composable
internal fun AdaptiveDialog(
    onDismissRequest: () -> Unit,
    maxWidth: Dp = 640.dp,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    // Older Compose dialogs can measure against the full screen, even when Android places
    // their native window between the status bar/cutout and gesture navigation area.
    val host = LocalView.current.rootView
    var hostSize by remember(host) { mutableStateOf(IntSize(host.width, host.height)) }
    DisposableEffect(host) {
        val listener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            hostSize = IntSize(view.width, view.height)
        }
        host.addOnLayoutChangeListener(listener)
        onDispose { host.removeOnLayoutChangeListener(listener) }
    }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    val width = with(density) { (hostSize.width - insets.getLeft(this, direction) - insets.getRight(this, direction)).toDp() }
    val height = with(density) { (hostSize.height - insets.getTop(this) - insets.getBottom(this)).toDp() }

    Dialog(onDismissRequest = onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        BoxWithConstraints(
            Modifier.widthIn(max = (width - 24.dp).coerceIn(1.dp, maxWidth))
                .heightIn(max = (height - 16.dp).coerceAtLeast(1.dp)).imePadding(),
            contentAlignment = Alignment.Center, content = content,
        )
    }
}
