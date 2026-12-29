package com.dialbird.app

import android.app.Service
import android.content.Intent
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AndroidMpvPlaybackEngine.AudioPassthroughStage
import com.dialbird.app.player.AssOverlayController
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.MpvOptionsBuilder
import com.dialbird.app.player.PgsMergeSubtitleParserFactory
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.testing.DialbirdGlobalStateRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Dialbird 3.9.1 adversarial review regression tests for Android `:app` Wave 3 fixes
 * (`AND-HIGH-1`, `AND-HIGH-3`, `AND-MEDIUM-6`).
 * (`AND-HIGH-2` is covered in `CastLeaseTest`, `AND-MEDIUM-7` in `FamilyAccessTest`,
 * and `AND-MEDIUM-8` in `Media3MultiViewRemediationTest`.)
 */
@OptIn(ExperimentalCoroutinesApi::class)
@UnstableApi
class Review391AndroidAppRegressionsTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    // ---- AND-HIGH-1: RecordingService adjacent handoff FGS refusal & grace window -----------------------

    @Test
    fun andHigh1_recordingServiceAdjacentHandoffKeepsServiceAliveAndRefusesFinishUnavailableOnFgsDenial() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val service = RecordingService()
        try {
            assertFalse(service.hasActiveOrPendingWork())

            // Registering a pending adjacent handoff holds the foreground service open across the gap
            // between back-to-back recordings even when tasks is momentarily empty.
            service.registerPendingAdjacentHandoff("rec-adjacent-2")
            assertTrue(service.hasActiveOrPendingWork())
            assertTrue(service.pendingAdjacentHandoffs.containsKey("rec-adjacent-2"))

            // Delivering a STOP intent for the pending adjacent recording cancels its pending handoff
            // without throwing on pure JVM when another pending handoff still keeps the service busy.
            service.registerPendingAdjacentHandoff("rec-adjacent-3")
            val stopIntent = object : Intent() {
                override fun getAction(): String = RecordingScheduler.STOP
                override fun getStringExtra(name: String?): String? =
                    if (name == "id") "rec-adjacent-2" else null
            }
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(stopIntent, 0, 1))
            assertFalse(service.pendingAdjacentHandoffs.containsKey("rec-adjacent-2"))
            assertTrue(service.hasActiveOrPendingWork())

            // Timeout shutdown supersedes pending adjacent handoffs so onTimeout stops promptly.
            service.isTimeoutShutdown.set(true)
            assertFalse(service.hasActiveOrPendingWork())
            service.isTimeoutShutdown.set(false)
            service.clearPendingAdjacentHandoffs()
            assertFalse(service.hasActiveOrPendingWork())

            // Guard the FGS-denial branch in RecordingService.kt: an adjacent handoff must trace
            // handoff_fgs_denied and return START_NOT_STICKY before the finishUnavailable(..., ANDROID_LIMIT) path
            // so the armed exact alarm and SCHEDULED row remain intact.
            val src = File(
                DialbirdGlobalStateRule.resolveAppDir(),
                "src/main/java/com/dialbird/app/recording/RecordingService.kt",
            ).readText()
            val adjacentFlagIdx = src.indexOf("val isAdjacentHandoff = !isRedelivery && intent?.hasExtra(EXTRA_ADJACENT_START) == true")
            val adjacentGuardIdx = src.indexOf("if (isAdjacentHandoff)")
            val handoffDeniedTraceIdx = src.indexOf("\"handoff_fgs_denied\"")
            val finishUnavailableIdx = src.indexOf("RecordingScheduler.finishUnavailable(")
            assertTrue("Expected isAdjacentHandoff detection in RecordingService.kt", adjacentFlagIdx >= 0)
            assertTrue("Expected isAdjacentHandoff branch inside FGS catch", adjacentGuardIdx > adjacentFlagIdx)
            assertTrue("Expected handoff_fgs_denied trace in isAdjacentHandoff branch", handoffDeniedTraceIdx > adjacentGuardIdx)
            assertTrue(
                "isAdjacentHandoff early return must execute before finishUnavailable(..., ANDROID_LIMIT)",
                handoffDeniedTraceIdx < finishUnavailableIdx,
            )
        } finally {
            service.clearPendingAdjacentHandoffs()
            service.scope.cancel()
            Dispatchers.resetMain()
        }
    }

    // ---- AND-HIGH-3: Slot-0 MKV keeps PgsMergeSubtitleParserFactory wrapper -----------------------------

    @Test
    fun andHigh3_slot0ProgressiveMkvKeepsPgsMergeSubtitleParserFactory() {
        val factory = AssOverlayController.createSubtitleParserFactory(assHandler = null)
        assertTrue(
            "AssOverlayController.createSubtitleParserFactory must return PgsMergeSubtitleParserFactory",
            factory is PgsMergeSubtitleParserFactory,
        )
        val pgsFormat = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_PGS).build()
        assertEquals(
            Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE,
            factory.getCueReplacementBehavior(pgsFormat),
        )
        // Verify 4K PGS bitmap budget downscaling remains intact.
        val scaled4k = PgsMergeSubtitleParserFactory.boundedBitmapSize(
            3840,
            2160,
            PgsMergeSubtitleParserFactory.MAX_MERGED_PIXELS,
        )
        assertNotNull(scaled4k)
        assertTrue(scaled4k!!.first.toLong() * scaled4k.second <= PgsMergeSubtitleParserFactory.MAX_MERGED_PIXELS)

        // Guard DialbirdMediaSourceFactory PROGRESSIVE_GENERIC MKV wiring: AssMatroskaExtractor must
        // receive the PgsMergeSubtitleParserFactory-wrapped subtitleParserFactory, never a raw AssSubtitleParserFactory.
        val factorySrc = File(
            DialbirdGlobalStateRule.resolveAppDir(),
            "src/main/java/com/dialbird/app/player/DialbirdMediaSourceFactory.kt",
        ).readText()
        val progressiveSection = factorySrc
            .substringAfter("StreamFormat.PROGRESSIVE_GENERIC ->")
            .substringBefore("StreamFormat.PROGRESSIVE_TS")
        assertTrue(
            "PROGRESSIVE_GENERIC MKV extractor must wrap AssMatroskaExtractor with subtitleParserFactory",
            progressiveSection.contains("AssMatroskaExtractor(subtitleParserFactory, slotAssHandler)"),
        )
        assertFalse(
            "PROGRESSIVE_GENERIC must not bypass PgsMergeSubtitleParserFactory with a fresh AssSubtitleParserFactory",
            progressiveSection.contains("AssSubtitleParserFactory("),
        )
    }

    // ---- AND-MEDIUM-6: MpvOptionsBuilder forces LPCM for Broadcast Loudness or >100% Audio Gain ---------

    @Test
    fun andMedium6_mpvOptionsBuilderForcesLpcmWhenBroadcastLoudnessOrAudioGainExceeds100Percent() {
        assertFalse(MpvOptionsBuilder.requiresLocalPcmForDsp(BroadcastLoudnessMode.OFF, 100))
        assertTrue(MpvOptionsBuilder.requiresLocalPcmForDsp(BroadcastLoudnessMode.STANDARD, 100))
        assertTrue(MpvOptionsBuilder.requiresLocalPcmForDsp(BroadcastLoudnessMode.SPEECH, 100))
        assertTrue(MpvOptionsBuilder.requiresLocalPcmForDsp(BroadcastLoudnessMode.NIGHT, 100))
        assertTrue(MpvOptionsBuilder.requiresLocalPcmForDsp(BroadcastLoudnessMode.OFF, 150))

        val passthroughConfig = PlayerEngineConfig(
            audioOutputMode = AudioOutputMode.AUTO,
            stereoDownmix = false,
            plexAudioPassthroughCodecs = setOf(
                PlexAudioPassthroughCodec.AC3,
                PlexAudioPassthroughCodec.EAC3,
            ),
            audioGainPercent = 100,
            broadcastLoudnessMode = BroadcastLoudnessMode.OFF,
        )

        // Baseline: passthrough allowed when loudness is OFF and gain == 100%.
        assertEquals(
            AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            MpvOptionsBuilder.selectInitialAudioPassthroughStage(
                config = passthroughConfig,
                bluetoothAudioActive = false,
                supportsIec192k8ch = true,
                supportsRawDirectBitstream = true,
                loudnessMode = BroadcastLoudnessMode.OFF,
            ),
        )

        // Enabling Broadcast Loudness must force LPCM fallback so lavfi filter chain applies.
        assertEquals(
            AudioPassthroughStage.LPCM_7_1_FALLBACK,
            MpvOptionsBuilder.selectInitialAudioPassthroughStage(
                config = passthroughConfig,
                bluetoothAudioActive = false,
                supportsIec192k8ch = true,
                supportsRawDirectBitstream = true,
                loudnessMode = BroadcastLoudnessMode.NIGHT,
            ),
        )

        // Raising audioGainPercent > 100% must force LPCM fallback even when loudnessMode is OFF.
        assertEquals(
            AudioPassthroughStage.LPCM_7_1_FALLBACK,
            MpvOptionsBuilder.selectInitialAudioPassthroughStage(
                config = passthroughConfig.copy(audioGainPercent = 150),
                bluetoothAudioActive = false,
                supportsIec192k8ch = true,
                supportsRawDirectBitstream = true,
                loudnessMode = BroadcastLoudnessMode.OFF,
            ),
        )

        val request = ResolvedPlaybackRequest(
            url = "https://cdn.example.com/movie.mkv",
            userAgent = "Dialbird/3.9.1",
        )

        // Runtime options with passthrough baseline keep audio-spdif and omit af.
        val baselineOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = request,
            config = SlotPlaybackConfig(
                isLive = false,
                engineConfig = passthroughConfig,
                loudnessMode = BroadcastLoudnessMode.OFF,
            ),
            audioAttemptStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            loudnessMode = BroadcastLoudnessMode.OFF,
        )
        assertTrue(baselineOpts["audio-spdif"].orEmpty().isNotEmpty())
        assertNull(baselineOpts["af"])

        // Runtime options with Broadcast Loudness clear audio-spdif and emit lavfi af chain.
        val loudnessOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = request,
            config = SlotPlaybackConfig(
                isLive = false,
                engineConfig = passthroughConfig,
                loudnessMode = BroadcastLoudnessMode.STANDARD,
            ),
            audioAttemptStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            loudnessMode = BroadcastLoudnessMode.STANDARD,
        )
        assertEquals("", loudnessOpts["audio-spdif"])
        assertEquals("s24", loudnessOpts["audio-format"])
        assertTrue(
            "Expected lavfi loudness filter chain, got: ${loudnessOpts["af"]}",
            loudnessOpts["af"].orEmpty().contains("acompressor="),
        )

        // Runtime options with >100% gain clear audio-spdif and emit lavfi volume+limiter chain.
        val gainOpts = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = request,
            config = SlotPlaybackConfig(
                isLive = false,
                engineConfig = passthroughConfig.copy(audioGainPercent = 150),
                loudnessMode = BroadcastLoudnessMode.OFF,
            ),
            audioAttemptStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
            loudnessMode = BroadcastLoudnessMode.OFF,
        )
        assertEquals("", gainOpts["audio-spdif"])
        assertEquals("s24", gainOpts["audio-format"])
        assertTrue(
            "Expected lavfi volume gain filter chain, got: ${gainOpts["af"]}",
            gainOpts["af"].orEmpty().contains("volume=") && gainOpts["af"].orEmpty().contains("alimiter="),
        )
    }
}
