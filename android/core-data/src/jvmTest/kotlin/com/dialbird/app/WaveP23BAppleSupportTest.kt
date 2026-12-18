package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveP23BAppleSupportTest {

    @Test
    fun m237_isConfiguredLanArtworkUrlAllowsPinnedLanSourceAndBlocksUnconfiguredOrLoopback() {
        try {
            LanArtworkOriginPolicy.clear()
            assertFalse(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl("http://192.168.1.20:9191/api/channels/logos/12/cache/"))

            LanArtworkOriginPolicy.updateFromSecrets(
                listOf(
                    SourceSecrets(
                        dispatcharrUrl = "http://192.168.1.20:9191",
                    ),
                ),
            )
            assertTrue(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl("http://192.168.1.20:9191/api/channels/logos/12/cache/"))
            assertFalse(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl("http://192.168.1.99:9191/logo.png"))
            assertFalse(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl("http://192.168.1.20:8080/logo.png"))
            assertFalse(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl("http://127.0.0.1:9191/logo.png"))
            assertFalse(LanArtworkOriginPolicy.isConfiguredLanArtworkUrl("http://169.254.169.254/latest/meta-data"))
        } finally {
            LanArtworkOriginPolicy.clear()
        }
    }
}
