package com.dialbird.app.windows.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import com.dialbird.app.windows.desktop.player.videoLayout
import androidx.compose.ui.window.DialogWindow
import com.dialbird.app.ui.VideoBoundsPx
import java.awt.Dialog
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.WindowConstants


/** A retained modeless layer lets controls and native HDR coexist across transient UI changes. */
internal fun supportsNativePlayerLayer(window: ComposeWindow): Boolean =
    window.graphicsConfiguration?.device?.isWindowTranslucencySupported(
        GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT,
    ) == true

/** Clear just the video rectangle. A nonzero alpha keeps the hit target on layered Win32 windows. */
@Composable
internal fun NativeVideoOpening(
    modifier: Modifier,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
    description: String?,
) {
    Canvas(modifier.videoLayout(description = description, onBoundsChanged = onBoundsChanged)) {
        drawRect(Color.Black.copy(alpha = 1f / 255f), blendMode = BlendMode.Src)
    }
}

@Composable
internal fun NativePlayerControls(
    owner: ComposeWindow,
    visible: Boolean,
    fullscreen: Boolean,
    onPreviewKeyEvent: (KeyEvent) -> Boolean,
    onClose: () -> Unit,
    onFocus: (Boolean) -> Unit,
    onKeyEvent: (KeyEvent) -> Boolean = { false },
    content: @Composable () -> Unit,
) {
    val close = rememberUpdatedState(onClose)
    val focus = rememberUpdatedState(onFocus)
    val position = androidx.compose.runtime.remember(owner) {
        object : ComponentAdapter() {
            var layer: ComposeDialog? = null

            fun align() {
                val root = owner.contentPane
                if (!root.isShowing || root.width <= 0 || root.height <= 0) return
                val bounds = Rectangle(root.locationOnScreen, root.size)
                if (layer?.bounds != bounds) layer?.bounds = bounds
            }

            override fun componentResized(e: ComponentEvent) = align()
            override fun componentMoved(e: ComponentEvent) = align()
            override fun componentShown(e: ComponentEvent) = align()
        }
    }
    DialogWindow(
        visible = visible,
        onPreviewKeyEvent = onPreviewKeyEvent,
        onKeyEvent = onKeyEvent,
        create = {
            ComposeDialog(owner, Dialog.ModalityType.MODELESS, owner.graphicsConfiguration).apply {
                isUndecorated = true
                isResizable = false
                isTransparent = true
                defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
                val listener = object : WindowAdapter() {
                    override fun windowClosing(e: WindowEvent) = close.value()
                    override fun windowGainedFocus(e: WindowEvent) = focus.value(true)
                    override fun windowLostFocus(e: WindowEvent) = focus.value(e.oppositeWindow === owner)
                }
                addWindowListener(listener)
                addWindowFocusListener(listener)
                position.layer = this
                owner.addComponentListener(position)
                owner.contentPane.addComponentListener(position)
                position.align()
            }
        },
        update = { position.align() },
        dispose = { layer ->
            owner.removeComponentListener(position)
            owner.contentPane.removeComponentListener(position)
            position.layer = null
            layer.dispose()
        },
    ) {
        DesktopIdleCursorEffect(window, isFullscreen = fullscreen, isPlaybackActive = visible)
        content()
    }
}
