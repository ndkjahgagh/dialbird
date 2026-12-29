package com.dialbird.app.ui.settings

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Release391PrivacyTest {
    private fun form(type: SourceType) = SourceEditorFormState(
        null, SourceSecrets(), type, "Provider", 0, "", "",
    )

    @Test fun exportHeaderCannotFollowAChangedOrigin() {
        val form = form(SourceType.M3U_PLAYLIST)
        form.playlistUrl = "https://one.invalid/list"
        form.authHeaderName = "X-Provider"
        form.authHeaderValue = "sample"
        form.playlistUrl = "https://one.invalid:443/updated"
        assertEquals("sample", form.authHeaderValue)
        form.xmltvUrl = "https://one.invalid/guide"
        assertEquals("sample", form.authHeaderValue)
        form.xmltvUrl = "https://two.invalid/guide"
        assertEquals("", form.authHeaderValue)
        form.authHeaderValue = "another"
        form.playlistUrl = "http://one.invalid/list"
        assertEquals("", form.authHeaderValue)
    }

    @Test fun switchingDispatcharrServerDropsAccountAndProfile() {
        val form = form(SourceType.DISPATCHARR)
        form.updateDispatcharrUrl("https://one.invalid")
        form.dispatcharrProfile = "old"
        form.dispatcharrUser = "user"
        form.dispatcharrPass = "sample"
        form.dispatcharrApiUser = "dvr"
        form.dispatcharrApiPass = "example"
        form.dispatcharrApiToken = "token"
        form.updateDispatcharrUrl(DispatcharrEditorValidation.baseUrlFromHdhrBase("192.168.1.42:9191/hdhr"))
        assertTrue(listOf(form.dispatcharrProfile, form.dispatcharrUser, form.dispatcharrPass,
            form.dispatcharrApiUser, form.dispatcharrApiPass, form.dispatcharrApiToken).all { it.isEmpty() })
    }

    @Test fun portalWarningUsesThePortalEvenWithoutAnOverride() {
        val form = form(SourceType.STALKER)
        form.portalUrl = "http://one.invalid"
        assertTrue(form.hasCleartextHttp())
        form.portalUrl = "https://one.invalid"
        assertFalse(form.hasCleartextHttp())
    }

    @Test fun staleBackupClassificationNeverAuthorizesAnotherPayload() {
        val clean = "{}"
        val other = """{"exportHeaderValue":"example"}"""
        val previous = BackupClassification.inspect(clean)
        assertFalse(previous.forInput(clean)!!.sensitive)
        assertNull(previous.forInput(other))
        assertTrue(BackupClassification.inspect(other).forInput(other)!!.plaintext)
    }

    @Test fun pastedPasswordKeepsTrailingParentheses() {
        val base = "https://tv.example.invalid/get.php?username=sample&password=fake"
        assertEquals("fake(2)", parseXtreamSetup("$base(2)")?.password)
        assertEquals("fake", parseXtreamSetup("$base (note)")?.password)
    }
}
