package com.dialbird.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.ui.DialbirdNavPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReimaginedThemeTest {
    @Test
    fun sportsProfilesKeepOnlyTheRealAndSavedGroupKeys() {
        assertEquals(listOf("US Sports"), com.dialbird.app.ui.profileGroupCandidates(listOf("US Sports"), emptySet()))
        assertEquals(listOf("Sports", "US Sports"), com.dialbird.app.ui.profileGroupCandidates(listOf("US Sports", "Sports"), emptySet()))
        assertEquals(listOf("Sports", "US Sports"), com.dialbird.app.ui.profileGroupCandidates(listOf("US Sports"), setOf("Sports")))
    }

    @Test
    fun browseBackspaceDeletesWholeClustersAndRespectsTheCursor() {
        fun delete(text: String, start: Int, end: Int = start) = browseBackspace(
            androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(start, end))
        ).text
        assertEquals("A", delete("A\ud83d\ude00", 3))
        assertEquals("AB", delete("Ae\u0301B", 3))
        assertEquals("AB", delete("A\ud83d\ude00B", 2, 3))
        assertEquals("A", delete("A", 0))
    }

    private fun contrast(a: Color, b: Color): Float {
        val high = maxOf(a.luminance(), b.luminance())
        val low = minOf(a.luminance(), b.luminance())
        return (high + 0.05f) / (low + 0.05f)
    }

    @Test
    fun cinemaGlassDarkAndLightMeetTextActionFocusAndOutlineContrast() {
        assertEquals(Color.Black, CinemaGlassDarkPalette.canvas)
        assertEquals(Color(0xFFE2E8EE), CinemaGlassLightPalette.canvas)
        assertEquals(CinemaGlassDarkPalette.overlayCard, CinemaGlassLightPalette.overlayCard)
        for (palette in listOf(CinemaGlassDarkPalette, CinemaGlassLightPalette)) {
            for (surface in listOf(palette.canvas, palette.card)) {
                assertTrue("textPrimary contrast < 4.5", contrast(palette.textPrimary, surface) >= 4.5f)
                assertTrue("textMuted contrast < 4.5", contrast(palette.textMuted, surface) >= 4.5f)
                assertTrue("focusRing contrast < 3.0", contrast(palette.focusRing, surface) >= 3f)
                assertTrue("fieldOutline contrast < 3.0", contrast(palette.fieldOutline, surface) >= 3f)
            }
            assertTrue("accent/onAccent contrast < 4.5", contrast(palette.accent, palette.onAccent) >= 4.5f)
            assertTrue("overlayText/overlayCard contrast < 4.5", contrast(palette.overlayText, palette.overlayCard) >= 4.5f)
            assertTrue("overlayTextMuted/overlayCard contrast < 4.5", contrast(palette.overlayTextMuted, palette.overlayCard) >= 4.5f)
            assertTrue("overlayBorder/overlayCard contrast < 3.0", contrast(palette.overlayBorder, palette.overlayCard) >= 3f)
        }
    }

    @Test
    fun phoneOverflowPreservesAllEnabledSectionsAndPlexOnlyLanding() {
        val state = MainUiState(enabledModules = EnabledAppModules(plex = true), modulesConfigured = true)
        val modern = DialbirdNavPolicy.handheldSectionsFor(state, reimagined = true)
        assertEquals(NavSection.HOME, modern.first())
        assertEquals(DialbirdNavPolicy.handheldSectionsFor(state).toSet() + NavSection.HOME, modern.toSet())
        val phone = DialbirdNavPolicy.phoneBottomLayoutFor(modern, true, true, true)
        assertEquals(modern, phone.bottomTabs + phone.moreSections)
        val plex = state.copy(enabledModules = EnabledAppModules(iptvLive = false, plex = true))
        assertEquals(
            listOf(NavSection.VOD_LIBRARY, NavSection.SETTINGS),
            DialbirdNavPolicy.handheldSectionsFor(plex, reimagined = true),
        )
    }

    @Test
    fun semanticPillsAndMaterialOnColorsMeetWcagAaContrast() {
        for (palette in listOf(CinemaGlassDarkPalette, CinemaGlassLightPalette)) {
            val scheme = dialbirdColorScheme(palette)
            assertTrue("onPrimary/primary contrast < 4.5", contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
            assertTrue("onSecondary/secondary contrast < 4.5", contrast(scheme.onSecondary, scheme.secondary) >= 4.5f)
            assertTrue("onError/error contrast < 4.5", contrast(scheme.onError, scheme.error) >= 4.5f)
            assertTrue("accentText/canvas contrast < 4.5", contrast(palette.accentText, palette.canvas) >= 4.5f)
            assertTrue("accentText/card contrast < 4.5", contrast(palette.accentText, palette.card) >= 4.5f)
            assertTrue("textSubtle/card contrast < 3.0", contrast(palette.textSubtle, palette.card) >= 3.0f)
            assertTrue("warning/card contrast < 4.5", contrast(palette.warning, palette.card) >= 4.5f)
            for (tint in listOf(palette.accent, palette.liveGreen, palette.error)) {
                val ink = if (tint.luminance() > 0.177f) Color(0xFF061820) else Color.White
                assertTrue("selected pill ink/tint contrast < 4.5", contrast(ink, tint) >= 4.5f)
            }
        }
    }
}
