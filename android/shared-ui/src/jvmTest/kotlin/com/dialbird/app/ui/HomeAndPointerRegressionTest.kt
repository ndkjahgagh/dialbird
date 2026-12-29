package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.contrastFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeAndPointerRegressionTest {
    @Test
    fun mutedHeroLabelAtColumnEdgeStaysReadableOverBlackAndWhiteArtInBothDirections() {
        for (palette in listOf(CinemaGlassDarkPalette, CinemaGlassLightPalette)) {
            for (rtl in listOf(false, true)) {
                val ramp = homeHeroScrim(palette.canvas, rtl)
                val end = if (rtl) 0.49f else 0.51f
                val position = end * ramp.lastIndex
                val start = position.toInt()
                val alpha = ramp[start].alpha + (ramp[start + 1].alpha - ramp[start].alpha) * (position - start)
                assertEquals(palette.canvas, if (rtl) ramp.last() else ramp.first())
                for (art in listOf(Color.White, Color.Black)) {
                    val background = palette.canvas.copy(alpha = alpha).compositeOver(art)
                    assertTrue(contrastFor(palette.textMuted, background) >= 4.5f)
                }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun nestedSecondaryClicksGoToTheInnermostEnabledCallbackAndFollowRecomposition() = runComposeUiTest {
        val action = mutableStateOf("first")
        val calls = mutableListOf<String>()
        setContent {
            val label = action.value
            Box(Modifier.size(80.dp).dialbirdSecondaryClick { calls += "parent" }) {
                Box(
                    Modifier.size(48.dp).testTag("inner")
                        .dialbirdSecondaryClick(if (label.isEmpty()) null else ({ calls += label })),
                )
            }
        }
        val target = onNodeWithTag("inner")
        target.performMouseInput { click() }
        assertTrue(calls.isEmpty())
        target.performMouseInput { click(button = MouseButton.Secondary) }
        runOnIdle { action.value = "updated" }
        target.performMouseInput { click(button = MouseButton.Secondary) }
        runOnIdle { action.value = "" }
        target.performMouseInput { click(button = MouseButton.Secondary) }
        assertEquals(listOf("first", "updated", "parent"), calls)
    }
}
