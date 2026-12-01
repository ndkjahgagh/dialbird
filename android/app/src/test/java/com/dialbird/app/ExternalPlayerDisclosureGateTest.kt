package com.dialbird.app

import com.dialbird.app.player.ExternalPlayerLauncher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The stream URL (with Xtream login) may only reach another app after the one-time disclosure. */
class ExternalPlayerDisclosureGateTest {
    @Test
    fun launchIsRefusedUntilDisclosureAcknowledged() {
        assertEquals(ExternalPlayerLauncher.Result.DISCLOSURE_REQUIRED, ExternalPlayerLauncher.disclosureGate(acknowledged = false))
        assertNull(ExternalPlayerLauncher.disclosureGate(acknowledged = true))
    }

    @Test
    fun refusalCarriesUserVisibleMessage() {
        assertNotNull(ExternalPlayerLauncher.Result.DISCLOSURE_REQUIRED.messageRes)
    }

    @Test
    fun launcherReadsTheSamePersistedFlagTheUiWrites() {
        // MainViewModel.acknowledgeExternalPlayerWarning() persists this key in "dialbird_prefs".
        assertEquals("external_player_warning_ack", ExternalPlayerLauncher.PREF_DISCLOSURE_ACK)
    }
}
