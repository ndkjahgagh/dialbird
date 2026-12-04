package com.dialbird.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CorePlayerApiJvmTest {

    @Test
    fun recoveryPolicyAndClipboardFormatterClassifyAndRedactSecrets() {
        val cat = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = 403,
            isDecoderFailure = false,
        )
        assertEquals(PlaybackFailureCategory.AUTH, cat)
        assertEquals(PlaybackRecoveryHint.AUTH_HTTP_403, PlaybackRecoveryPolicy.resolveRecoveryHint(cat, 403))

        val summary = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
            appVersion = "3.2.0",
            category = PlaybackFailureCategory.AUTH,
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = 403,
            errorSummary = "HTTP 403 from https://user:secret@192.168.1.50:8080/live/stream.ts",
            diag = StreamDiagnosticsSnapshot.EMPTY.copy(videoWidth = 1920, videoHeight = 1080, frameRate = 59.94f),
            fallbackDecoderMode = "HARDWARE",
            audioOutputMode = "AUTO",
            loudnessMode = "OFF",
            nowMs = 1_700_000_000_000L,
        )
        assertFalse(summary.contains("secret"))
        assertFalse(summary.contains("192.168.1.50"))
        assertTrue(summary.contains("[redacted]"))
        assertTrue(summary.contains("HTTPStatus: 403"))
    }
}
