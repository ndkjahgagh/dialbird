package com.dialbird.app.windows.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopVideoOverlayContrastTest {
    @Test
    fun focusedPopOutControlsStandOutOnBothSidesOfTheBorderInEachTheme() {
        for (palette in listOf(CinemaGlassLightPalette, CinemaGlassDarkPalette)) {
            val ring = palette.videoOverlayFocusRing
            for (frame in listOf(Color.Black, Color.White)) {
                val panel = palette.overlayPanel.compositeOver(frame)
                val button = palette.overlayCardFocused.compositeOver(panel)
                for (surface in listOf(button, panel, Color.Black)) {
                    val ink = ring.compositeOver(surface).luminance()
                    val base = surface.luminance()
                    val ratio = (maxOf(ink, base) + 0.05f) / (minOf(ink, base) + 0.05f)
                    assertTrue("Focus contrast $ratio on $surface, dark=${palette.isDark}", ratio >= 3f)
                }
            }
        }
    }
}
