package com.dialbird.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.ui.DialbirdNavPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReimaginedThemeTest {
    @Test
    fun previewIsAnInitialDefaultAndRollbackPersists() {
        val store = InMemoryPreferencesStore()
        assertFalse(AppearancePreferences(store, preview = false).enabled)
        val settings = AppearancePreferences(store, preview = true)
        assertTrue(settings.enabled)
        assertEquals(DisplayPanel.LED, settings.panelFor(dark = false))
        assertEquals(DisplayPanel.OLED, settings.panelFor(dark = true))
        settings.choosePanel(DisplayPanel.LED)
        settings.chooseLayout(false)
        val restored = AppearancePreferences(store, preview = true)
        assertFalse(restored.enabled)
        assertEquals(DisplayPanel.LED, restored.panelFor(dark = true))
        restored.chooseLayout(true)
        assertTrue(AppearancePreferences(store, preview = false).enabled)
    }

    @Test
    fun allFourSurfacesMeetTextActionAndFocusContrast() {
        fun contrast(a: Color, b: Color): Float {
            val high = maxOf(a.luminance(), b.luminance())
            val low = minOf(a.luminance(), b.luminance())
            return (high + .05f) / (low + .05f)
        }
        val backgrounds = mutableSetOf<Color>()
        for (dark in listOf(false, true)) for (panel in DisplayPanel.entries) {
            val palette = displayColors(dark, panel, lowSmear = false)
            backgrounds += palette.canvas
            for (surface in listOf(palette.canvas, palette.card)) {
                assertTrue(contrast(palette.text, surface) >= 4.5f)
                assertTrue(contrast(palette.secondary, surface) >= 4.5f)
                assertTrue(contrast(palette.focus, surface) >= 3f)
            }
            assertTrue(contrast(palette.action, palette.onAction) >= 4.5f)
        }
        assertEquals(4, backgrounds.size)
        assertEquals(Color.Black, displayColors(true, DisplayPanel.OLED, false).canvas)
        assertTrue(displayColors(true, DisplayPanel.OLED, true).canvas != Color.Black)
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
        assertEquals(listOf(NavSection.VOD_LIBRARY, NavSection.SETTINGS),
            DialbirdNavPolicy.handheldSectionsFor(plex, reimagined = true))
    }

    @Test
    fun semanticPillsAndMaterialOnColorsMeetWcagAaContrast() {
        fun contrast(a: Color, b: Color): Float {
            val high = maxOf(a.luminance(), b.luminance())
            val low = minOf(a.luminance(), b.luminance())
            return (high + 0.05f) / (low + 0.05f)
        }
        val palettes = buildList {
            add(BroadcastOledDarkPalette)
            add(ClubhouseLightPalette)
            for (dark in listOf(false, true)) {
                val base = if (dark) BroadcastOledDarkPalette else ClubhouseLightPalette
                for (panel in DisplayPanel.entries) {
                    add(base.reimagined(displayColors(dark, panel, lowSmear = false)))
                }
            }
        }
        for (palette in palettes) {
            val scheme = dialbirdColorScheme(palette)
            assertTrue("onPrimary/primary contrast < 4.5", contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
            assertTrue("onSecondary/secondary contrast < 4.5", contrast(scheme.onSecondary, scheme.secondary) >= 4.5f)
            assertTrue("onError/error contrast < 4.5", contrast(scheme.onError, scheme.error) >= 4.5f)
            assertTrue("accentText/canvas contrast < 4.5", contrast(palette.accentText, palette.canvas) >= 4.5f)
            assertTrue("accentText/card contrast < 4.5", contrast(palette.accentText, palette.card) >= 4.5f)
            assertTrue("fieldOutline/canvas contrast < 3.0", contrast(palette.fieldOutline, palette.canvas) >= 3.0f)
            assertTrue("fieldOutline/card contrast < 3.0", contrast(palette.fieldOutline, palette.card) >= 3.0f)
            for (tint in listOf(palette.accent, palette.liveGreen, palette.error)) {
                val ink = if (tint.luminance() > 0.177f) Color(0xFF0A110E) else Color.White
                assertTrue("selected pill ink/tint contrast < 4.5", contrast(ink, tint) >= 4.5f)
            }
        }
    }
}
