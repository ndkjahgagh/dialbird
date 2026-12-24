package com.dialbird.app.windows.desktop

import java.awt.Insets
import java.awt.Rectangle
import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopMultiMonitorBoundsTest {
    @Test
    fun p22_02_primaryUsesMaximumWindowBoundsAndSecondaryUsesScreenBoundsMinusInsets() {
        val primaryMax = Rectangle(0, 0, 1920, 1040)
        val primary = DesktopMainWindowPolicies.usableBoundsForScreen(
            screenBounds = Rectangle(0, 0, 1920, 1080),
            insets = Insets(0, 0, 40, 0),
            isDefaultScreen = true,
            primaryMaximumWindowBounds = primaryMax,
        )
        assertEquals(primaryMax, primary)

        val secondary = DesktopMainWindowPolicies.usableBoundsForScreen(
            screenBounds = Rectangle(1920, 0, 2560, 1440),
            insets = Insets(0, 0, 48, 0),
            isDefaultScreen = false,
            primaryMaximumWindowBounds = primaryMax,
        )
        assertEquals(Rectangle(1920, 0, 2560, 1392), secondary)
    }
}
