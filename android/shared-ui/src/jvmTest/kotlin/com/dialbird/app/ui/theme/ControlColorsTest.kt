package com.dialbird.app.ui.theme

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.ui.PROFILE_AVATAR_COLORS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlColorsTest {
    private val palettes = listOf(CinemaGlassLightPalette, CinemaGlassDarkPalette)
    private val frames = listOf(Color.White, Color.Black)

    private fun verifyContrast(ink: Color, background: Color, min: Float = 4.5f) {
        val a = ink.compositeOver(background).luminance()
        val b = background.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("Contrast $ratio on $background with $ink", ratio >= min)
    }

    @Test
    fun avatarInitialsRemainReadableOnEveryIdleAndFocusedCard() {
        val colors = PROFILE_AVATAR_COLORS.map { parseHexColor(it, Color.Transparent) }
        assertEquals(6, colors.size)
        assertTrue(colors.none { it == Color.Transparent })
        for (palette in palettes) {
            for (tint in colors + listOf(Color(0xFF777777), Color.White, Color.Black, Color(0xFF00EEFF))) {
                val avatar = avatarColors(palette, tint)
                for (card in listOf(palette.card, palette.cardFocused)) {
                    verifyContrast(avatar.ink, avatar.fill.compositeOver(card))
                }
                verifyContrast(selectedPillInk(tint, palette), tint)
            }
        }
    }

    @Test
    fun metadataRemapsLightThemeSemanticsAndSurvivesVideoAndCardFocus() {
        for (palette in palettes) {
            val tints = listOf(
                palette.textMuted, palette.textSubtle, palette.error, palette.accent,
                palette.warning, palette.liveGreen, palette.inferredConfidence, palette.nationalConfidence,
            )
            for (tint in tints) {
                val tag = metadataColors(palette, tint, onVideo = false)
                for (card in listOf(palette.card, palette.cardFocused)) {
                    verifyContrast(tag.ink, tag.fill.compositeOver(card))
                }
                val overlay = metadataColors(palette, tint, onVideo = true)
                for (frame in frames) verifyContrast(overlay.ink, overlay.fill.compositeOver(frame))
            }
            assertEquals(palette.overlayErrorText, palette.videoTint(palette.error))
            assertEquals(palette.overlayTextMuted, palette.videoTint(palette.textSubtle))
        }
    }

    @Test
    fun semanticAndFavoritePillsKeepTheirBackingOverVideo() {
        for (palette in palettes) {
            for (frame in frames) {
                for (tint in listOf(palette.warning, palette.error, palette.liveGreen)) {
                    for (alpha in listOf(0.18f, 0.26f)) {
                        val fill = tintedPlate(palette.overlayPillIdle, palette.videoTint(tint), alpha)
                        verifyContrast(palette.overlayText, fill.compositeOver(frame))
                    }
                }
                val star = Color(0xFFF3C969)
                val fill = tintedPlate(palette.overlayPillIdle, star, 0.22f)
                verifyContrast(star, fill.compositeOver(frame), min = 3f)
            }
        }
    }

    @Test
    fun badgeInkClearsBothGradientEndpointsAcrossTheMidtoneBoundary() {
        val hues = listOf(Color.Blue, Color.Red, Color.Green, Color.Yellow, Color(0xFF6897AB))
        for (tint in hues + (0..255).map { Color(it, it, it) }) {
            val badge = badgeColors(tint)
            verifyContrast(badge.ink, badge.top)
            verifyContrast(badge.ink, badge.bottom)
        }
    }

    @Test
    fun lightContainerElevationIsMonotonicAndLogoBackingSupportsWhiteAndBlackInk() {
        val palette = CinemaGlassLightPalette
        val scheme = dialbirdColorScheme(palette)
        val levels = listOf(
            scheme.surfaceContainerLowest, scheme.surfaceContainerLow, scheme.surfaceContainer,
            scheme.surfaceContainerHigh, scheme.surfaceContainerHighest,
        )
        assertTrue(levels.zipWithNext().all { (a, b) -> a.luminance() >= b.luminance() })
        for (ink in frames) verifyContrast(ink, palette.fieldOutline, min = 3f)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun selectablePillDoesNotShiftAdjacentControlsWhenItsCheckmarkAppears() = runComposeUiTest {
        val selected = mutableStateOf(false)
        setContent {
            DialbirdActionPill(
                label = "Audio",
                selected = selected.value,
                selectable = true,
                modifier = Modifier.testTag("audio"),
            ) { selected.value = !selected.value }
        }
        val pill = onNodeWithTag("audio")
        pill.assertIsNotSelected()
        val width = pill.fetchSemanticsNode().boundsInRoot.width
        pill.performClick()
        pill.assertIsSelected()
        assertEquals(width, pill.fetchSemanticsNode().boundsInRoot.width, 0f)
    }
}
