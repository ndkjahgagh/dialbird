package com.dialbird.app.data.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanLockoutMessageTest {

    @Test
    fun waitLabelUsesSecondsUpTo90AndRoundedUpMinutesAfter() {
        assertEquals("60s", LanOnboardingServer.lockoutWaitLabel("en", 60_000L))
        assertEquals("1s", LanOnboardingServer.lockoutWaitLabel("en", 1L))
        assertEquals("1s", LanOnboardingServer.lockoutWaitLabel("en", 0L))
        assertEquals("45s", LanOnboardingServer.lockoutWaitLabel("en", 44_001L))
        assertEquals("90s", LanOnboardingServer.lockoutWaitLabel("en", 90_000L))
        assertEquals("2 min", LanOnboardingServer.lockoutWaitLabel("en", 120_000L))
        assertEquals("3 min", LanOnboardingServer.lockoutWaitLabel("en", 120_001L))
        assertEquals("4 min", LanOnboardingServer.lockoutWaitLabel("en", 240_000L))
        assertEquals("10 min", LanOnboardingServer.lockoutWaitLabel("en", 600_000L))
    }

    @Test
    fun waitLabelIsLocalizedForAllSevenLanguages() {
        assertEquals("45 s", LanOnboardingServer.lockoutWaitLabel("es", 45_000L))
        assertEquals("8 min", LanOnboardingServer.lockoutWaitLabel("es-MX", 480_000L))
        assertEquals("45 秒", LanOnboardingServer.lockoutWaitLabel("zh-CN", 45_000L))
        assertEquals("2 分钟", LanOnboardingServer.lockoutWaitLabel("zh", 120_000L))
        assertEquals("45 सेकंड", LanOnboardingServer.lockoutWaitLabel("hi", 45_000L))
        assertEquals("4 मिनट", LanOnboardingServer.lockoutWaitLabel("hi-IN", 240_000L))
        assertEquals("45 s", LanOnboardingServer.lockoutWaitLabel("pt-BR", 45_000L))
        assertEquals("10 min", LanOnboardingServer.lockoutWaitLabel("fr", 600_000L))
    }

    @Test
    fun unsupportedLocaleFallsBackToEnglishWaitLabel() {
        assertEquals("60s", LanOnboardingServer.lockoutWaitLabel("de", 60_000L))
    }

    @Test
    fun arabicWaitLabelFollowsNumberAgreement() {
        assertEquals("ثانية واحدة", LanOnboardingServer.lockoutWaitLabel("ar", 1_000L))
        assertEquals("ثانيتين", LanOnboardingServer.lockoutWaitLabel("ar", 2_000L))
        assertEquals("5 ثوانٍ", LanOnboardingServer.lockoutWaitLabel("ar", 5_000L))
        assertEquals("60 ثانية", LanOnboardingServer.lockoutWaitLabel("ar", 60_000L))
        assertEquals("دقيقتين", LanOnboardingServer.lockoutWaitLabel("ar", 120_000L))
        assertEquals("8 دقائق", LanOnboardingServer.lockoutWaitLabel("ar", 480_000L))
        assertEquals("10 دقائق", LanOnboardingServer.lockoutWaitLabel("ar", 600_000L))
    }

    @Test
    fun pinLockoutMessageFillsThePlaceholder() {
        assertEquals(
            "locked for 4 min",
            LanOnboardingServer.pinLockoutMessage("locked for {wait}", "en", 240_000L),
        )
    }

    @Test
    fun serverLockoutMessagesStateTheActualRemainingWaitInEveryLanguage() {
        val langs = listOf("en", "es", "zh-CN", "hi", "ar", "pt-BR", "fr")
        for ((i, lang) in langs.withIndex()) {
            val server = LanOnboardingServer(
                onAddSource = { _, _ -> "ok" },
                onImportBackupJson = { "ok" },
            )
            val peer = "192.168.1.${60 + i}"
            repeat(4) { server.verifyPinResult(peer, "000000", lang) }
            val lockedNow = server.verifyPinResult(peer, "000000", lang)
            assertEquals("PIN_LOCKED_COOLDOWN", lockedNow.errorCode)
            assertFalse("$lang: placeholder must be filled", lockedNow.message.contains("{wait}"))
            val expectedFirst = LanOnboardingServer.lockoutWaitLabel(lang, 60_000L)
            assertTrue("$lang: '${lockedNow.message}' should state $expectedFirst", lockedNow.message.contains(expectedFirst))

            val stillLocked = server.verifyPinResult(peer, "000000", lang)
            assertEquals("PIN_LOCKED_COOLDOWN", stillLocked.errorCode)
            assertFalse("$lang: placeholder must be filled", stillLocked.message.contains("{wait}"))
            assertFalse("$lang: message must not be blank", stillLocked.message.isBlank())
        }
    }
}
