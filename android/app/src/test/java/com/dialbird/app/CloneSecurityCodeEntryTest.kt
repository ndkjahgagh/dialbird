package com.dialbird.app

import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.SasEntryResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TV-to-TV clone: the receiving TV may only pin the probed certificate (and release the PIN) after the
 * user typed the Security Code shown on the sharing TV and it matches the probed certificate's code.
 */
class CloneSecurityCodeEntryTest {
    // Same colon-hex SHA-256 format produced by PairingTls (sharing TV) and the receiving TV's probe.
    private val realCert = (0 until 32).joinToString(":") { String.format("%02X", it) }
    private val impostorCert = (0 until 32).joinToString(":") { String.format("%02X", 255 - it) }

    private fun sharingTvDisplay(cert: String) = LanTvCloneClient.formatVisualVerificationCode(cert)

    @Test
    fun fullCodeAsDisplayedOnSharingTvMatches() {
        val shown = sharingTvDisplay(realCert)
        assertEquals(24, shown.length) // XXXX-XXXX-XXXX-XXXX-XXXX
        assertEquals(SasEntryResult.MATCH, LanTvCloneClient.checkTypedVerificationCode(realCert, shown))
    }

    @Test
    fun sharingAndReceivingSidesDeriveTheSameCodeRegardlessOfFingerprintFormatting() {
        val plainHex = realCert.replace(":", "").lowercase()
        assertEquals(sharingTvDisplay(realCert), sharingTvDisplay(plainHex))
    }

    @Test
    fun leadingSixteenCharsCaseInsensitiveIgnoringSpacesAndDashesMatches() {
        val first16 = LanTvCloneClient.normalizeFingerprintHex(sharingTvDisplay(realCert)).take(16)
        val typed = " " + first16.substring(0, 4).lowercase() + " - " + first16.substring(4, 8) +
            " - " + first16.substring(8, 12).lowercase() + " - " + first16.substring(12) + " "
        assertEquals(SasEntryResult.MATCH, LanTvCloneClient.checkTypedVerificationCode(realCert, typed))
    }

    @Test
    fun fewerThanMinimumCharsIsTooShort() {
        val first8 = LanTvCloneClient.normalizeFingerprintHex(sharingTvDisplay(realCert)).take(8)
        assertEquals(SasEntryResult.TOO_SHORT, LanTvCloneClient.checkTypedVerificationCode(realCert, first8))
        val first15 = LanTvCloneClient.normalizeFingerprintHex(sharingTvDisplay(realCert)).take(15)
        assertEquals(SasEntryResult.TOO_SHORT, LanTvCloneClient.checkTypedVerificationCode(realCert, first15))
        assertEquals(SasEntryResult.TOO_SHORT, LanTvCloneClient.checkTypedVerificationCode(realCert, ""))
        assertEquals(16, LanTvCloneClient.MIN_SAS_ENTRY_CHARS)
    }

    @Test
    fun impostorCertificateIsRejectedWhenUserTypesRealTvCode() {
        val realShown = sharingTvDisplay(realCert)
        assertNotEquals(
            LanTvCloneClient.normalizeFingerprintHex(realShown).take(8),
            LanTvCloneClient.normalizeFingerprintHex(sharingTvDisplay(impostorCert)).take(8),
        )
        assertEquals(SasEntryResult.MISMATCH, LanTvCloneClient.checkTypedVerificationCode(impostorCert, realShown))
        assertEquals(
            SasEntryResult.MISMATCH,
            LanTvCloneClient.checkTypedVerificationCode(impostorCert, realShown.take(19)),
        )
    }

    @Test
    fun nonPrefixOrOverlongEntryIsMismatch() {
        val norm = LanTvCloneClient.normalizeFingerprintHex(sharingTvDisplay(realCert))
        // Correct characters but not from the start of the code.
        assertEquals(SasEntryResult.MISMATCH, LanTvCloneClient.checkTypedVerificationCode(realCert, norm.substring(1, 17)))
        // Longer than the 20-char code.
        assertEquals(SasEntryResult.MISMATCH, LanTvCloneClient.checkTypedVerificationCode(realCert, norm + "0"))
    }

    @Test
    fun nonHexCharactersAreInvalid() {
        assertEquals(SasEntryResult.INVALID, LanTvCloneClient.checkTypedVerificationCode(realCert, "ZZZZ-ZZZZ"))
        assertNull(LanTvCloneClient.normalizeSasEntry("ABCD#123"))
    }

    @Test
    fun normalizationFoldsLookAlikesAndNonLatinDigits() {
        assertEquals("ABCD0111", LanTvCloneClient.normalizeSasEntry("ab-cd o1 Il"))
        // Arabic-Indic, Devanagari and full-width digits/letters typed from localized keyboards.
        assertEquals("12", LanTvCloneClient.normalizeSasEntry("١٢"))
        assertEquals("34", LanTvCloneClient.normalizeSasEntry("३४"))
        assertEquals("5A", LanTvCloneClient.normalizeSasEntry("５ａ"))
        assertEquals("ABCD", LanTvCloneClient.normalizeSasEntry("AB–CD"))
    }

    @Test
    fun invalidProbedFingerprintNeverMatches() {
        assertEquals(SasEntryResult.MISMATCH, LanTvCloneClient.checkTypedVerificationCode("AB:CD", "ABCD1234"))
        assertEquals(SasEntryResult.MISMATCH, LanTvCloneClient.checkTypedVerificationCode("", "00000000"))
    }

    @Test
    fun pinIsOnlyReleasedOncePinnedFingerprintIsPresent() {
        assertFalse(LanTvCloneClient.isPinReleaseAllowed(""))
        assertFalse(LanTvCloneClient.isPinReleaseAllowed("0123456789abcdef0123456789abcde"))
        assertTrue(LanTvCloneClient.isPinReleaseAllowed(realCert))
        assertTrue(LanTvCloneClient.isPinReleaseAllowed("0123456789abcdef0123456789abcdef"))
    }
}
