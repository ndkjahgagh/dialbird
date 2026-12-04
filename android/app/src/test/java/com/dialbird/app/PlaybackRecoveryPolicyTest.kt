package com.dialbird.app

import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.VideoDecoderMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRecoveryPolicyTest {
    @Test
    fun offersSoftwareDecodingOnlyOnHardwareDecoderFailures() {
        assertEquals(
            PlaybackFailureCategory.DECODER,
            PlaybackRecoveryPolicy.classifyFailure(PlaybackErrorCode.UNAVAILABLE, httpStatusCode = null, isDecoderFailure = true),
        )
        assertTrue(
            PlaybackRecoveryPolicy.shouldOfferSoftwareDecoding(
                category = PlaybackFailureCategory.DECODER,
                currentDecoderOverride = null,
                defaultDecoderMode = VideoDecoderMode.HARDWARE,
                supportsSoftwareDecoding = true,
            ),
        )
        assertFalse(
            PlaybackRecoveryPolicy.shouldOfferSoftwareDecoding(
                category = PlaybackFailureCategory.DECODER,
                currentDecoderOverride = VideoDecoderMode.SOFTWARE,
                defaultDecoderMode = VideoDecoderMode.HARDWARE,
                supportsSoftwareDecoding = true,
            ),
        )
        assertFalse(
            PlaybackRecoveryPolicy.shouldOfferSoftwareDecoding(
                category = PlaybackFailureCategory.NOT_FOUND,
                currentDecoderOverride = null,
                defaultDecoderMode = VideoDecoderMode.HARDWARE,
                supportsSoftwareDecoding = true,
            ),
        )
    }

    @Test
    fun clipboardSummaryIncludesDiagnosticsWhileOmittingUrlsHostsAndCredentials() {
        val diag = StreamDiagnosticsSnapshot(
            videoWidth = 1920,
            videoHeight = 1080,
            frameRate = 59.94f,
            videoMime = "video/hevc",
            videoCodec = "HEVC",
            videoBitrateKbps = 6400,
            bitrateEstimated = true,
            audioMime = "audio/eac3",
            audioChannels = 6,
            audioSampleRateHz = 48000,
            bufferedDurationMs = 2400L,
            droppedFrames = 14,
            decoderMode = "HW (c2.qti.hevc.decoder)",
            isLive = true,
            playbackSpeed = 1.0f,
            hdrFormat = "HDR10",
        )
        val text = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
            appVersion = "3.2.0",
            category = PlaybackFailureCategory.DECODER,
            errorCode = PlaybackErrorCode.CODEC_EXHAUSTED,
            httpStatusCode = 403,
            errorSummary = "Failed playing https://secretuser:secretpass@198.51.100.77:8080/live/99.ts?token=abc123",
            diag = diag,
            fallbackDecoderMode = "HARDWARE",
            audioOutputMode = "AUTO",
            loudnessMode = "NIGHT",
            nowMs = 1_700_000_000_000L,
            redactor = { it.replace("secretuser", "[redacted]").replace("secretpass", "[redacted]") },
        )
        assertTrue(text.contains("3.2.0"))
        assertTrue(text.contains("CODEC_EXHAUSTED"))
        assertTrue(text.contains("HW (c2.qti.hevc.decoder)"))
        assertTrue(text.contains("HEVC"))
        assertTrue(text.contains("~6400 kbps (est.)"))
        assertTrue(text.contains("DroppedFrames: 14"))
        assertFalse(text.contains("https://"))
        assertFalse(text.contains("198.51.100.77"))
        assertFalse(text.contains("secretuser"))
        assertFalse(text.contains("secretpass"))
        assertFalse(text.contains("abc123"))
    }

    @Test
    fun http403AndAuthFailuresMapToUserAgentPresetRecoveryHints() {
        val cat403 = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = 403,
            isDecoderFailure = false,
        )
        assertEquals(PlaybackFailureCategory.AUTH, cat403)
        assertEquals(
            PlaybackRecoveryHint.AUTH_HTTP_403,
            PlaybackRecoveryPolicy.resolveRecoveryHint(cat403, httpStatusCode = 403),
        )
        assertEquals(
            PlaybackRecoveryHint.AUTH,
            PlaybackRecoveryPolicy.resolveRecoveryHint(PlaybackFailureCategory.AUTH, httpStatusCode = 401),
        )
        assertEquals(
            PlaybackRecoveryHint.AUTH,
            PlaybackRecoveryPolicy.resolveRecoveryHint(PlaybackFailureCategory.AUTH, httpStatusCode = null),
        )
        assertEquals(
            PlaybackRecoveryHint.DECODER,
            PlaybackRecoveryPolicy.resolveRecoveryHint(PlaybackFailureCategory.DECODER, httpStatusCode = 403),
        )
    }
}
