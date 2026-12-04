package com.dialbird.app

import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.ingest.CalmWorkGate
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.player.StreamBitrateEstimator
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class CoreModelJvmTest {

    @Test
    fun streamFieldCipherRoundTripsAndExpiryPolicyClassifies() {
        val key = StreamFieldCipher.newKey()
        val cipher = StreamFieldCipher(key)
        val sealed = cipher.seal("https://cdn.example/live/123.ts")
        assertTrue(sealed.startsWith(StreamFieldCipher.PREFIX))
        assertEquals("https://cdn.example/live/123.ts", StreamFieldCipher.open(sealed, SourceSecrets(streamStorageKey = key)))

        assertEquals("2026-12-03", SourceExpiryPolicy.formatLocalDateIso(LocalDate.of(2026, 12, 3)))
        assertEquals(SourceExpiryStatus.EXPIRING_SOON, SourceExpiryPolicy.classify(expiryEpochSec = 1000L, nowEpochSec = 900L))
    }

    @Test
    fun calmGateBreakerAndBitrateEstimatorWorkOnJvm() = runTest {
        CalmWorkGate.resetForTest()
        CalmWorkGate.recordUserInput(1_000L)
        assertFalse(CalmWorkGate.isCalm(nowUptimeMs = 2_000L))
        assertTrue(CalmWorkGate.isCalm(nowUptimeMs = 5_000L))

        val breaker = FailoverCircuitBreaker()
        val (disp, _) = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://cdn.example/stream.ts",
            isUnrecognizedFormat = true,
            nowMs = 10_000L,
        )
        assertEquals(PlaybackEventDisposition.RETRY_ALTERNATE_FORMAT_ZERO_PENALTY, disp)

        val estimator = StreamBitrateEstimator { 0L }
        estimator.onMediaSegmentLoaded(bytesLoaded = 1_000_000L, mediaDurationMs = 2_000L, nowMs = 5_000L)
        assertEquals(4_000, estimator.estimateKbps(nowMs = 6_000L))
    }
}
