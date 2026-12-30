package com.dialbird.app.player

import com.dialbird.app.player.api.LibMpvLiveEdgeMath
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave0PlayerApiContractsTest {

    @Test
    fun parseSeekableRangeSecHandlesMultipleRangesDiscontinuitiesFallbacksAndInvalidInput() {
        assertNull(LibMpvLiveEdgeMath.parseSeekableRangeSec(null, 50.0))
        assertNull(LibMpvLiveEdgeMath.parseSeekableRangeSec("", 50.0))
        assertNull(LibMpvLiveEdgeMath.parseSeekableRangeSec("not-json", 50.0))
        assertNull(LibMpvLiveEdgeMath.parseSeekableRangeSec("""{"seekable-ranges":[]}""", 50.0))

        val multiRangeJson = """
            {
              "cache-end": 125.5,
              "cache-duration": 35.5,
              "seekable-ranges": [
                {"start": 10.0, "end": 40.0},
                {"start": 90.0, "end": 125.5}
              ]
            }
        """.trimIndent()
        assertEquals(10.0 to 40.0, LibMpvLiveEdgeMath.parseSeekableRangeSec(multiRangeJson, 25.0))
        assertEquals(90.0 to 125.5, LibMpvLiveEdgeMath.parseSeekableRangeSec(multiRangeJson, 100.0))
        // Discontinuity gap outside tolerance selects latest live-edge range.
        assertEquals(90.0 to 125.5, LibMpvLiveEdgeMath.parseSeekableRangeSec(multiRangeJson, 65.0))
        assertEquals(90.0 to 125.5, LibMpvLiveEdgeMath.parseSeekableRangeSec(multiRangeJson, null))

        // Fallback to cache-end and cache-duration when seekable-ranges is absent.
        val fallbackJson = """{"cache-end": 100.0, "cache-duration": 15.0}"""
        assertEquals(85.0 to 100.0, LibMpvLiveEdgeMath.parseSeekableRangeSec(fallbackJson, 95.0))

        // Clamp negative start to 0 when cache-duration exceeds cache-end.
        val clampJson = """{"cache-end": 8.0, "cache-duration": 30.0}"""
        assertEquals(0.0 to 8.0, LibMpvLiveEdgeMath.parseSeekableRangeSec(clampJson, 5.0))

        // Reject degenerate/negative ranges.
        val badRangesJson = """{"seekable-ranges":[{"start":50.0,"end":50.0},{"start":-5.0,"end":10.0}]}"""
        assertNull(LibMpvLiveEdgeMath.parseSeekableRangeSec(badRangesJson, 5.0))
    }

    @Test
    fun seekableRangeAndSlotHandleDefaultsAreBackwardCompatible() {
        val valid = SeekableRangeMs(startMs = 90_000L, endMs = 100_000L)
        assertTrue(valid.isValid)
        assertEquals(10_000L, valid.durationMs)
        assertFalse(SeekableRangeMs(startMs = 100_000L, endMs = 100_000L).isValid)
        assertFalse(SeekableRangeMs(startMs = -1L, endMs = 5_000L).isValid)

        val stubHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun stop() = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
            override fun currentPositionMs(): Long = 42_000L
        }
        assertNull(stubHandle.seekableRangeMs())
        assertEquals(42_000L, stubHandle.confirmedPositionMs())
        assertNull(stubHandle.pendingSeekPositionMs())

        val listener = object : PlaybackEngineListener {}
        listener.onSeekCompleted(0, 42_000L)
    }

    @Test
    fun diagnosticsFormatterRedactsTokensPathsPrivateHostsAndDistinguishesUnconfirmedStates() {
        val route = PlaybackRouteSummary(
            sessionId = "sess-7",
            selectionRevision = 3L,
            providerKind = "Jellyfin",
            routeTier = PlaybackRouteTier.LAN_HTTP,
            requestedMethod = "TRANSCODE",
            confirmedMethod = "",
            requestedVideoCodec = "h264",
            confirmedVideoCodec = "",
            confirmedAudioCodec = "aac",
            activeTrackSummary = "audio=eng(aac) sub=off",
            conversionReason = "audio_unsupported",
            confirmedPositionMs = 120_000L,
            pendingSeekPositionMs = 300_000L,
            lastAckProgressMs = 115_000L,
            pendingOutboxState = "PENDING",
            tunerWaitActive = true,
            unavailableSubtitleNote = "French subtitles unavailable offline",
        )
        val events = listOf(
            PlaybackRecoveryEvent("sess-7", 3L, PlaybackRecoveryAction.TUNER_RELEASE_WAIT, "tuner_busy", 1_700_000_001_000L),
            PlaybackRecoveryEvent("sess-7", 3L, PlaybackRecoveryAction.TUNER_RELEASE_WAIT, "tuner_busy", 1_700_000_002_000L),
            PlaybackRecoveryEvent("sess-7", 3L, PlaybackRecoveryAction.TRANSCODE_FALLBACK, "codec_fail", 1_700_000_005_000L),
        )

        val viewerText = PlaybackDiagnosticsClipboardFormatter.formatViewerExplanation(route)
        assertTrue(viewerText.contains("Conversion requested."))
        assertFalse(viewerText.contains("Video converted"))
        assertTrue(viewerText.contains("Waiting for previous tuner"))
        assertTrue(viewerText.contains("Seek awaiting confirmation"))
        assertTrue(viewerText.contains("French subtitles unavailable offline"))

        val injectedError =
            "X-Plex-Token: plexTokSecret11 | " +
                "MediaBrowser Client=\"Dialbird\", Token=\"SuperSecretPlexTok99\" | " +
                "url=https://nas.example.invalid:8096/Videos/1/stream.mkv?api_key=plexQuery55&sig=deadbeef | " +
                "win=D:\\Movies\\PrivateFamilyFilm.mkv | " +
                "posix=/mnt/usb/PrivateFilm.mkv | " +
                "saf=content://com.android.externalstorage.documents/tree/primary%3AMovies | " +
                "file=file:///Volumes/MyDrive/Secret.mkv | " +
                "household_id=hh-999111 | " +
                "ip=192.168.1.50:32400"

        val summary = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
            appVersion = "3.9.1",
            category = PlaybackFailureCategory.DECODER,
            errorCode = PlaybackErrorCode.CODEC_EXHAUSTED,
            httpStatusCode = 503,
            errorSummary = injectedError,
            diag = StreamDiagnosticsSnapshot.EMPTY.copy(
                videoCodec = "h264",
                videoMime = "video/avc",
                audioMime = "audio/mp4a-latm",
                videoWidth = 1920,
                videoHeight = 1080,
                frameRate = 23.976f,
                decoderMode = "c2.qti.avc.decoder",
            ),
            fallbackDecoderMode = "HARDWARE",
            audioOutputMode = "AUTO",
            loudnessMode = "OFF",
            nowMs = 1_700_000_010_000L,
            routeSummary = route,
            recoveryEvents = events,
        )

        // Every synthetic sensitive marker must be scrubbed.
        val forbiddenMarkers = listOf(
            "plexTokSecret11",
            "SuperSecretPlexTok99",
            "plexQuery55",
            "deadbeef",
            "nas.example.invalid",
            "PrivateFamilyFilm",
            "PrivateFilm",
            "externalstorage.documents",
            "MyDrive",
            "hh-999111",
            "192.168.1.50",
        )
        for (marker in forbiddenMarkers) {
            assertFalse("Sensitive marker survived redaction: $marker\n$summary", summary.contains(marker))
        }

        // Legitimate diagnostics tokens and unconfirmed/collapsed state must survive.
        assertTrue(summary.contains("c2.qti.avc.decoder"))
        assertTrue(summary.contains("video/avc"))
        assertTrue(summary.contains("audio/mp4a-latm"))
        assertTrue(summary.contains("PlanConfirmed: conversion requested (unconfirmed)"))
        assertTrue(summary.contains("ConfirmedPositionMs: 120000"))
        assertTrue(summary.contains("PendingSeekPositionMs: 300000 (unconfirmed)"))
        assertTrue(summary.contains("TunerWait: ACTIVE"))
        assertTrue(summary.contains("TUNER_RELEASE_WAIT(tuner_busy) x2"))
        assertTrue(summary.contains("TRANSCODE_FALLBACK(codec_fail)"))
        val tsLine = summary.lineSequence().firstOrNull { it.startsWith("Timestamp:") }
        assertNotNull(tsLine)
        assertFalse(tsLine!!.contains("[redacted]"))
    }
}
