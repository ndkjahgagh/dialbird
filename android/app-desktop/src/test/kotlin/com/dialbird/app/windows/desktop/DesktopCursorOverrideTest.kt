package com.dialbird.app.windows.desktop

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.awt.Canvas
import java.awt.Cursor
import javax.swing.JPanel
import javax.swing.SwingUtilities

class DesktopCursorOverrideTest {
    @Test
    fun hidesHeavyweightChildAndRestoresExplicitAndInheritedCursors() {
        SwingUtilities.invokeAndWait {
            val parent = JPanel()
            val layer = JPanel()
            val video = Canvas()
            parent.add(layer)
            layer.add(video)
            parent.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            layer.cursor = null
            video.cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
            val blank = Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)
            val cursors = DesktopCursorOverride(blank)
            cursors.hide(parent)
            cursors.hide(parent)
            assertSame(blank, layer.cursor)
            assertSame(blank, video.cursor)
            cursors.restore()
            assertSame(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR), parent.cursor)
            assertFalse(layer.isCursorSet)
            assertSame(Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR), video.cursor)
        }
    }

    @Test
    fun aNewPointerOverrideDuringIdleIsPreservedOnWakeup() {
        SwingUtilities.invokeAndWait {
            val layer = JPanel()
            val cursors = DesktopCursorOverride(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR))
            cursors.hide(layer)
            val temporary = Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR)
            layer.cursor = temporary
            cursors.restore()
            assertSame(temporary, layer.cursor)
        }
    }
}
