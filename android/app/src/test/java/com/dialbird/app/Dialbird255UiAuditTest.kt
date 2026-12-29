package com.dialbird.app

import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.WebSourceSubmission
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.extractBadgeCode
import com.dialbird.app.ui.takeGraphemes
import com.dialbird.app.ui.settings.hasMeaningfulRedactedFeedback
import com.dialbird.app.ui.settings.redactFeedbackText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Dialbird255UiAuditTest {

    @Test
    fun homeMonogramKeepsOneCompleteCharacterAcrossEmojiAndCombiningMarks() {
        for (initial in listOf("👩🏾‍💻", "🇧🇷", "⭐️", "e\u0301", "🏴‍☠️", "हि")) {
            assertEquals(initial, takeGraphemes(initial + " News", 1))
        }
        assertEquals("🇺🇸", takeGraphemes("🇺🇸🇨🇦", 1))
    }

    @Test
    fun extractBadgeCodeIsGraphemeSafeAcrossScriptsAndSpaces() {
        assertEquals("TV", extractBadgeCode("", maxGraphemes = 4, fallback = "TV"))
        assertEquals("TV", extractBadgeCode("   ", maxGraphemes = 4, fallback = "TV"))
        assertEquals("ESPN", extractBadgeCode("ESPN 2 HD", maxGraphemes = 4))
        assertEquals("FS1", extractBadgeCode("FS1", maxGraphemes = 4))
        assertEquals("NFL", extractBadgeCode("National Football League", maxGraphemes = 3))
        // Multi-codepoint Devanagari cluster must never split combining vowel signs/virama mid-grapheme.
        val hindiCode = extractBadgeCode("हिन्दी समाचार", maxGraphemes = 3)
        assertEquals("हिस", hindiCode)
        assertEquals("हिन्दी", extractBadgeCode("हिन्दी", maxGraphemes = 2))
        // Arabic text with spaces produces clean initial graphemes across words without slicing combining marks.
        val arabicCode = extractBadgeCode("بي إن سبورتس", maxGraphemes = 3)
        assertEquals("بإس", arabicCode)
    }

    private fun assertStrictlyAscending(label: String, values: List<Int>) {
        assertTrue("$label must not be empty", values.isNotEmpty())
        assertTrue("$label must be strictly ascending: $values", values.zipWithNext().all { (a, b) -> a < b })
    }

    @Test
    fun captionTextScalePresetsAreOrderedIncludeTheDefaultAndSurviveNormalization() {
        val presets = CaptionStylePresets.TEXT_SCALE_PERCENTS
        assertStrictlyAscending("TEXT_SCALE_PERCENTS", presets)
        assertTrue("100% (unscaled) must be offered", 100 in presets)
        assertTrue("both smaller and larger sizes must be offered", presets.any { it < 100 } && presets.any { it > 100 })
        assertTrue("the default scale must be selectable", CaptionStylePrefs().textScalePercent in presets)
        for (pct in presets) {
            assertEquals("preset $pct must be within the normalized bounds", pct, CaptionStylePrefs(textScalePercent = pct).normalized().textScalePercent)
        }
    }

    @Test
    fun captionBackgroundAlphaPresetsSpanTransparentToOpaque() {
        val presets = CaptionStylePresets.BG_ALPHA_PERCENTS
        assertStrictlyAscending("BG_ALPHA_PERCENTS", presets)
        assertEquals("a fully transparent option", 0, presets.first())
        assertEquals("a fully opaque option", 100, presets.last())
        assertTrue("the default opacity must be selectable", CaptionStylePrefs().bgAlphaPercent in presets)
        for (alpha in presets) {
            assertEquals(alpha, CaptionStylePrefs(bgAlphaPercent = alpha).normalized().bgAlphaPercent)
        }
    }

    @Test
    fun captionEdgeTypePresetsAreDistinctIncludeNoneAndTheDefault() {
        val presets = CaptionStylePresets.EDGE_TYPES
        assertEquals("edge types must be distinct: $presets", presets.size, presets.toSet().size)
        assertTrue("EDGE_TYPE_NONE (0) must be offered", 0 in presets)
        assertTrue("the default edge type must be selectable", CaptionStylePrefs().edgeType in presets)
        for (edge in presets) {
            assertEquals("edge type $edge must survive normalization", edge, CaptionStylePrefs(edgeType = edge).normalized().edgeType)
        }
    }

    @Test
    fun captionOffsetStepsAreSymmetricAndWithinTheClamp() {
        val steps = CaptionStylePresets.OFFSET_STEP_DELTAS_MS
        assertTrue(steps.contains(-500L))
        assertTrue(steps.contains(500L))
        for (d in steps) {
            assertTrue("step $d needs its mirror ${-d}", steps.contains(-d))
            assertTrue(d in CaptionStylePresets.MIN_OFFSET_MS..CaptionStylePresets.MAX_OFFSET_MS)
        }
    }

    @Test
    fun captionOverlayDelayAppliesOnlyToPositiveOffsets() {
        // Negative offsets never delay the overlay.
        assertEquals(0L, CaptionStylePresets.cueOverlayDelayMs(-1_500L))

        // Positive offsets delay SubtitleCueOverlay.
        assertEquals(750L, CaptionStylePresets.cueOverlayDelayMs(750L))

        // Zero offset produces zero delay.
        assertEquals(0L, CaptionStylePresets.cueOverlayDelayMs(0L))
    }

    @Test
    fun tvCloneVisualSasCodeAnd128BitPrefixAreDeterministicAndNormalized() {
        val certA = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:10:20:30:40:50:60:70:80:90:A0:B0:C0:D0:E0:F0:01"
        val certALowerNoColons = certA.replace(":", "").lowercase()
        val certB = "FF:EE:DD:CC:BB:AA:00:11:22:33:44:55:66:77:88:99:10:20:30:40:50:60:70:80:90:A0:B0:C0:D0:E0:F0:02"

        val sasA1 = LanTvCloneClient.formatVisualVerificationCode(certA)
        val sasA2 = LanTvCloneClient.formatVisualVerificationCode(certALowerNoColons)
        val sasB = LanTvCloneClient.formatVisualVerificationCode(certB)

        assertTrue(
            "SAS should match 80-bit XXXX-XXXX-XXXX-XXXX-XXXX format: $sasA1",
            Regex("^([0-9A-F]{4}-){4}[0-9A-F]{4}$").matches(sasA1),
        )
        assertEquals(sasA1, sasA2)
        assertNotEquals(sasA1, sasB)
        assertEquals("", LanTvCloneClient.formatVisualVerificationCode("short"))

        assertTrue(LanTvCloneClient.fingerprintMatchesPrefix(certA, "AABB CCDD EEFF 0011 2233 4455 6677 8899"))
        assertTrue(LanTvCloneClient.fingerprintMatchesPrefix(certALowerNoColons, "AABB CCDD EEFF 0011 2233 4455 6677 8899"))
    }

    @Test
    fun feedbackValidationRejectsBlankAndUrlOnlyRedactedInput() {
        assertFalse(hasMeaningfulRedactedFeedback(redactFeedbackText("")))
        assertFalse(hasMeaningfulRedactedFeedback(redactFeedbackText("   ")))
        assertFalse(hasMeaningfulRedactedFeedback(redactFeedbackText("ok")))
        assertFalse(hasMeaningfulRedactedFeedback(redactFeedbackText("https://my-private-iptv.example/playlist.m3u")))
        assertFalse(hasMeaningfulRedactedFeedback(redactFeedbackText("http://192.168.1.50:8080/live/user/pass/123.ts")))
        assertTrue(hasMeaningfulRedactedFeedback(redactFeedbackText("Guide crashes when switching back from Sports tab")))
        assertTrue(hasMeaningfulRedactedFeedback(redactFeedbackText("Stream stalled on https://provider.example/live.m3u8 after 2 minutes")))
    }

    @Test
    fun espnStatusTokenTranslationCoversHalftimeQuartersInningsAndOvertime() {
        val tr = { raw: String ->
            DialbirdStringMappers.translateEspnStatusTokens(
                raw = raw,
                halftimeLabel = "Descanso",
                endOfLabel = "Fin de",
                finalLabel = "Final",
                otLabel = "TE",
                delayedLabel = "Retrasado",
                topLabel = "Alta",
                botLabel = "Baja",
                midLabel = "Mitad",
                quarterPrefix = "C",
            )
        }
        assertEquals("Descanso", tr("Halftime"))
        assertEquals("Fin de 1st", tr("End of 1st"))
        assertEquals("Final/TE", tr("Final/OT"))
        assertEquals("4:12 - C4", tr("4:12 - Q4"))
        assertEquals("Alta 7th", tr("Top 7th"))
        assertEquals("Baja 9th", tr("Bot 9th"))
        assertEquals("Mitad 5th", tr("Mid 5th"))
        assertEquals("Retrasado", tr("Delayed"))
        assertEquals("", tr("   "))
    }

    @Test
    fun lanOnboardingWebUiImplementsAccessibilityDarkSchemeParityAndLocalizedErrors() {
        val server = LanOnboardingServer(
            onAddSource = { _, _ -> "ok" },
            onImportBackupJson = { "ok" },
        )
        for ((lang, _) in LanOnboardingServer.SUPPORTED_LANGUAGES) {
            val html = server.buildSetupHtml(lang)
            assertTrue("Missing dark color-scheme in $lang", html.contains("color-scheme: dark"))
            assertTrue("Missing WCAG border #626E69 in $lang", html.contains("#626E69"))
            assertTrue("Missing :focus-visible outline in $lang", html.contains(":focus-visible"))
            assertTrue("Missing viewport-fit=cover in $lang", html.contains("viewport-fit=cover"))
            assertTrue("Missing safe-area-inset-bottom in $lang", html.contains("env(safe-area-inset-bottom)"))
            assertTrue("Missing <label for=\"bakPass\"> in $lang", html.contains("""<label for="bakPass">"""))
            assertTrue("Missing type=\"url\" in $lang", html.contains("""type="url""""))
            assertTrue("Missing autocapitalize=\"none\" in $lang", html.contains("""autocapitalize="none""""))
            assertTrue("Missing Card 2 #restoreMsg in $lang", html.contains("""id="restoreMsg""""))
            assertTrue("Missing aria-live polite in $lang", html.contains("""aria-live="polite""""))
            assertTrue("Missing expiry preset helper in $lang", html.contains("setExpiryPreset("))
            assertTrue("Missing secret visibility toggle in $lang", html.contains("toggleSecret("))
            assertTrue("Missing mode unmatched toggle in $lang", html.contains("toggleModeFields()"))
            assertTrue("Missing draft persistence on language switch in $lang", html.contains("sessionStorage"))
        }

        // Localized field-length validation errors (Spanish & Arabic should differ from English)
        val longNameSub = WebSourceSubmission(name = "A".repeat(125))
        val enErr = server.validateSubmissionFieldLengths(longNameSub, "en")
        val esErr = server.validateSubmissionFieldLengths(longNameSub, "es")
        val arErr = server.validateSubmissionFieldLengths(longNameSub, "ar")
        assertNotNull(enErr)
        assertNotNull(esErr)
        assertNotNull(arErr)
        assertNotEquals(enErr, esErr)
        assertNotEquals(enErr, arErr)
    }
}
