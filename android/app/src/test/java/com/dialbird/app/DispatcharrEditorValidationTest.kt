package com.dialbird.app

import com.dialbird.app.data.ingest.DispatcharrProbeError
import com.dialbird.app.ui.settings.DispatcharrEditorValidation
import com.dialbird.app.ui.settings.DispatcharrEditorValidation.Error
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.source_dispatcharr_err_auth
import com.dialbird.shared.ui.generated.resources.source_dispatcharr_err_creds_pair
import com.dialbird.shared.ui.generated.resources.source_dispatcharr_err_profile
import com.dialbird.shared.ui.generated.resources.source_dispatcharr_err_url
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sanitized fixtures only (fake LAN host 192.168.1.50:9191, example.com hosts, fake credentials). */
class DispatcharrEditorValidationTest {
    private val lan = "http://192.168.1.50:9191"

    @Test
    fun urlValidation() {
        assertNull(DispatcharrEditorValidation.validateError(lan, "", ""))
        assertNull(DispatcharrEditorValidation.validateError("192.168.1.50:9191", "", ""))
        assertNull(DispatcharrEditorValidation.validateError("$lan/output/m3u/Kids", "", ""))
        assertNull(DispatcharrEditorValidation.validateError("https://tv.example.com/dispatcharr", "", ""))
        assertEquals(Error.INVALID_URL, DispatcharrEditorValidation.validateError("", "", ""))
        assertEquals(Error.INVALID_URL, DispatcharrEditorValidation.validateError("   ", "", ""))
        assertEquals(Error.INVALID_URL, DispatcharrEditorValidation.validateError("ftp://192.168.1.50:9191", "", ""))
        assertEquals(Error.INVALID_URL, DispatcharrEditorValidation.validateError("http://user:pw@192.168.1.50:9191", "", ""))
        assertEquals(Error.INVALID_URL, DispatcharrEditorValidation.validateError("http://169.254.169.254", "", ""))
        // URL errors win over the credential pair rule.
        assertEquals(Error.INVALID_URL, DispatcharrEditorValidation.validateError("ftp://x", "u", ""))

        assertEquals(Res.string.source_dispatcharr_err_url, DispatcharrEditorValidation.validate("", "", ""))
        assertNull(DispatcharrEditorValidation.validate(lan, "", ""))
    }

    @Test
    fun credentialsMustComeInPairs() {
        assertNull(DispatcharrEditorValidation.validateError(lan, "exampleuser", "examplepass"))
        assertEquals(Error.CREDS_PAIR, DispatcharrEditorValidation.validateError(lan, "exampleuser", ""))
        assertEquals(Error.CREDS_PAIR, DispatcharrEditorValidation.validateError(lan, "", "examplepass"))
        assertEquals(Error.CREDS_PAIR, DispatcharrEditorValidation.validateError(lan, "exampleuser", "   "))
        assertEquals(Res.string.source_dispatcharr_err_creds_pair, DispatcharrEditorValidation.validate(lan, "", "examplepass"))
    }

    @Test
    fun cleartextWarning() {
        // Plain http on the LAN is the normal Dispatcharr setup.
        assertFalse(DispatcharrEditorValidation.shouldWarnCleartext(lan, "", ""))
        assertFalse(DispatcharrEditorValidation.shouldWarnCleartext(lan, "exampleuser", "examplepass"))
        assertFalse(DispatcharrEditorValidation.shouldWarnCleartext("192.168.1.50:9191", "exampleuser", "examplepass"))
        // https never warns.
        assertFalse(DispatcharrEditorValidation.shouldWarnCleartext("https://tv.example.com/dispatcharr", "exampleuser", "examplepass"))
        // Public http warns, with or without credentials.
        assertTrue(DispatcharrEditorValidation.shouldWarnCleartext("http://tv.example.com:9191", "exampleuser", "examplepass"))
        assertTrue(DispatcharrEditorValidation.shouldWarnCleartext("http://tv.example.com:9191", "", ""))
        // Invalid input: the URL error is shown instead.
        assertFalse(DispatcharrEditorValidation.shouldWarnCleartext("ftp://tv.example.com", "", ""))
    }

    @Test
    fun secretsAndConnections() {
        val auto = DispatcharrEditorValidation.buildSecrets("$lan/output/m3u/Kids%20TV", "", "", "", autoConnections = true, selectedConnections = 3)
        assertNotNull(auto)
        assertEquals(lan, auto!!.dispatcharrUrl)
        assertEquals("Kids TV", auto.dispatcharrProfile)
        assertNull(auto.configuredMaxConnections)
        assertEquals("", auto.playlistUrl)
        assertEquals("", auto.epgUrl)

        val manual = DispatcharrEditorValidation.buildSecrets(
            "$lan/", " Sports ", " exampleuser ", "examplepass", autoConnections = false, selectedConnections = 9,
        )!!
        assertEquals(lan, manual.dispatcharrUrl)
        assertEquals("Sports", manual.dispatcharrProfile)
        assertEquals("exampleuser", manual.xtreamUsername)
        assertEquals("examplepass", manual.xtreamPassword)
        assertEquals(5, manual.configuredMaxConnections)

        assertNull(DispatcharrEditorValidation.buildSecrets(lan, "", "exampleuser", "", true, 2))
        assertNull(DispatcharrEditorValidation.buildSecrets("", "", "", "", true, 2))
        assertEquals(2, DispatcharrEditorValidation.connectionsOverride(false, 2))
        assertEquals(1, DispatcharrEditorValidation.connectionsOverride(false, 0))
        assertNull(DispatcharrEditorValidation.connectionsOverride(true, 4))
        // The profile the user typed wins over one pasted in the URL.
        assertEquals(
            "Typed",
            DispatcharrEditorValidation.buildSecrets("$lan/output/m3u/Kids", " Typed ", "", "", true, 2)?.dispatcharrProfile,
        )
        assertEquals(
            "Kids",
            DispatcharrEditorValidation.buildSecrets("$lan/output/m3u/Kids", "", "", "", true, 2)?.dispatcharrProfile,
        )
    }

    @Test
    fun hdhrBaseAndDisplayHelpers() {
        assertEquals(lan, DispatcharrEditorValidation.baseUrlFromHdhrBase("192.168.1.50:9191/hdhr"))
        assertEquals(lan, DispatcharrEditorValidation.baseUrlFromHdhrBase("http://192.168.1.50:9191/hdhr/discover.json"))
        assertEquals("", DispatcharrEditorValidation.baseUrlFromHdhrBase(""))
        assertEquals("192.168.1.50:9191", DispatcharrEditorValidation.displayAuthority(lan))
        assertEquals("tv.example.com/dispatcharr", DispatcharrEditorValidation.displayAuthority("https://tv.example.com/dispatcharr"))
    }

    @Test
    fun everyProbeErrorHasAMessage() {
        val mapped = DispatcharrProbeError.entries.map { DispatcharrEditorValidation.probeErrorRes(it) }.toSet()
        assertEquals(DispatcharrProbeError.entries.size, mapped.size)
        assertEquals(Res.string.source_dispatcharr_err_auth, DispatcharrEditorValidation.probeErrorRes(DispatcharrProbeError.AUTH_REQUIRED))
        assertEquals(Res.string.source_dispatcharr_err_profile, DispatcharrEditorValidation.probeErrorRes(DispatcharrProbeError.PROFILE_NOT_FOUND))
    }
}
