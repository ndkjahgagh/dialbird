package com.dialbird.app.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackgroundAudioPolicyTest {

    @Test
    fun serviceStopDelayMsHandlesErrorIdleEndedReadyBufferingAndMissingSession() {
        // P1-42: SlotPlaybackStatus.ERROR must schedule ERROR_STOP_GRACE_MS instead of leaking foreground service forever.
        assertEquals(
            BackgroundAudioPolicy.ERROR_STOP_GRACE_MS,
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = true,
                status = SlotPlaybackStatus.ERROR,
                hasPlayerError = false,
            ),
        )
        assertEquals(
            BackgroundAudioPolicy.ERROR_STOP_GRACE_MS,
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = true,
                status = SlotPlaybackStatus.ERROR,
                hasPlayerError = true,
            ),
        )
        assertEquals(
            BackgroundAudioPolicy.ERROR_STOP_GRACE_MS,
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = true,
                status = SlotPlaybackStatus.IDLE,
                hasPlayerError = true,
            ),
        )
        assertEquals(
            BackgroundAudioPolicy.IDLE_STOP_GRACE_MS,
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = true,
                status = SlotPlaybackStatus.IDLE,
                hasPlayerError = false,
            ),
        )
        assertEquals(
            BackgroundAudioPolicy.IDLE_STOP_GRACE_MS,
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = true,
                status = SlotPlaybackStatus.ENDED,
                hasPlayerError = false,
            ),
        )
        assertNull(
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = true,
                status = SlotPlaybackStatus.READY,
                hasPlayerError = false,
            ),
        )
        assertNull(
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = true,
                status = SlotPlaybackStatus.BUFFERING,
                hasPlayerError = false,
            ),
        )
        assertEquals(
            BackgroundAudioPolicy.MISSING_SESSION_STOP_GRACE_MS,
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = false,
                status = SlotPlaybackStatus.READY,
                hasPlayerError = false,
            ),
        )
        assertEquals(
            BackgroundAudioPolicy.MISSING_SESSION_STOP_GRACE_MS,
            BackgroundAudioPolicy.serviceStopDelayMs(
                hasSession = false,
                status = SlotPlaybackStatus.ERROR,
                hasPlayerError = true,
            ),
        )
    }

    @Test
    fun backgroundAudioStartAndContinuationPoliciesEnforceTvParentalAndSessionGates() {
        val baseInputs = BackgroundAudioPolicy.Inputs(
            isTvDevice = false,
            backgroundAudioEnabled = true,
            castActive = false,
            parentalUnlocked = false,
            singlePlayerOpen = true,
            isLiveStream = true,
            isPaused = false,
            hasError = false,
            contentAllowedWhileLocked = true,
            hasLocalPlayer = true,
            hasMediaSession = true,
            playWhenReady = true,
            playbackEnded = false,
        )
        assertTrue(BackgroundAudioPolicy.shouldContinueInBackground(baseInputs))
        assertFalse(BackgroundAudioPolicy.shouldContinueInBackground(baseInputs.copy(isTvDevice = true)))
        assertFalse(BackgroundAudioPolicy.shouldContinueInBackground(baseInputs.copy(parentalUnlocked = true)))
        assertFalse(BackgroundAudioPolicy.shouldContinueInBackground(baseInputs.copy(hasError = true)))
        assertFalse(BackgroundAudioPolicy.shouldContinueInBackground(baseInputs.copy(playbackEnded = true)))
        assertFalse(BackgroundAudioPolicy.shouldContinueInBackground(baseInputs.copy(hasMediaSession = false)))

        assertEquals(
            BackgroundAudioPolicy.StartDecision.START,
            BackgroundAudioPolicy.startDecision(startRequested = true, isTelevision = false, hasSession = true),
        )
        assertEquals(
            BackgroundAudioPolicy.StartDecision.REFUSE_NOT_REQUESTED,
            BackgroundAudioPolicy.startDecision(startRequested = false, isTelevision = false, hasSession = true),
        )
        assertEquals(
            BackgroundAudioPolicy.StartDecision.REFUSE_TELEVISION,
            BackgroundAudioPolicy.startDecision(startRequested = true, isTelevision = true, hasSession = true),
        )
        assertEquals(
            BackgroundAudioPolicy.StartDecision.REFUSE_NO_SESSION,
            BackgroundAudioPolicy.startDecision(startRequested = true, isTelevision = false, hasSession = false),
        )
        assertTrue(
            BackgroundAudioPolicy.isTelevisionLike(
                uiModeTelevision = false,
                hasLeanback = false,
                hasLegacyTelevision = false,
                hasTouchscreen = false,
                dpadNavigation = true,
            ),
        )
        assertTrue(
            BackgroundAudioPolicy.shouldFallbackOnPromotionFailure(
                failedAttemptId = 5L,
                activeAttemptId = 5L,
                isHostForeground = false,
                backgroundLiveAudioActive = true,
            ),
        )
        assertFalse(
            BackgroundAudioPolicy.shouldFallbackOnPromotionFailure(
                failedAttemptId = 5L,
                activeAttemptId = 6L,
                isHostForeground = false,
                backgroundLiveAudioActive = true,
            ),
        )
        assertTrue(BackgroundAudioPolicy.shouldExposeSession(serviceActive = true, hasSession = true))
        assertFalse(BackgroundAudioPolicy.shouldExposeSession(serviceActive = false, hasSession = true))
    }

    @Test
    fun mpvRenderSampleInspectsAllFreshPassesInsteadOfOnlyPassZero() {
        // Pass 0 has zero measurements while pass 1 carries real GPU timings -> must return non-null token.
        val multiPassA = """{"fresh":[{"samples":[0,0]},{"samples":[12000,15000]}]}"""
        val multiPassB = """{"fresh":[{"samples":[0,0]},{"samples":[12000,16000]}]}"""
        val tokenA = MpvRenderSample.freshToken(multiPassA)
        val tokenB = MpvRenderSample.freshToken(multiPassB)
        assertNotNull(tokenA)
        assertNotNull(tokenB)
        assertNotEquals(tokenA, tokenB)

        // Pass 0 empty array + pass 1 measured samples still works.
        assertNotNull(MpvRenderSample.freshToken("""{"fresh":[{"samples":[]},{"samples":[42]}]}"""))
        // All-zero passes still report null (timer unsupported).
        assertNull(MpvRenderSample.freshToken("""{"fresh":[{"samples":[0]},{"samples":[0,0]}]}"""))
        // Non-numeric sample rejected cleanly.
        assertNull(MpvRenderSample.freshToken("""{"fresh":[{"samples":[10]},{"samples":["bad"]}]}"""))
    }

    @Test
    fun mpvTrackListParsesStringifiedBooleansAndCapsOversizedTrackListJson() {
        val stringifiedTracks: JsonArray = Json.parseToJsonElement(
            """[
                {"type":"video","albumart":"true","selected":"false"},
                {"type":"audio","selected":"true"},
                {"type":"sub","selected":"false"}
            ]""",
        ).jsonArray
        assertTrue(MpvTrackList.audioOnly(stringifiedTracks))

        val stringifiedVideo: JsonArray = Json.parseToJsonElement(
            """[
                {"type":"video","albumart":"false","selected":"true"},
                {"type":"audio","selected":"true"}
            ]""",
        ).jsonArray
        assertFalse(MpvTrackList.audioOnly(stringifiedVideo))

        // Oversized JSON (> 256 KiB) must be ignored and fall back to scalar properties.
        val oversizedJson = "[" + " ".repeat(260 * 1024) + "]"
        val props = mapOf(
            "track-list" to oversizedJson,
            "track-list/count" to "1",
            "track-list/0/type" to "audio",
            "track-list/0/selected" to "yes",
        )
        val parsed = assertNotNull(MpvTrackList.read { props[it] })
        assertEquals(1, parsed.size)
        assertTrue(MpvTrackList.audioOnly(parsed))
    }

    @Test
    fun resolvedPlaybackRequestDefaultsAllowPrivateLanFalseAndRedactsToString() {
        val req = ResolvedPlaybackRequest(
            url = "https://user:secret@cdn.example/stream.m3u8?token=abc",
            userAgent = "Dialbird/3.5",
        )
        assertFalse(req.allowPrivateLan)
        assertFalse(req.toString().contains("secret"))
        assertFalse(req.toString().contains("cdn.example"))
        assertTrue(req.copy(allowPrivateLan = true).allowPrivateLan)
    }

    @Test
    fun vodTrackMatcherGuardsDefaultBonusFallsBackToGlobalLanguageAndCoversIsoCodes() {
        // ISO-639-2 codes added in P2-31
        assertEquals("sv", VodTrackMatcher.normalizeLanguageCode("swe"))
        assertEquals("no", VodTrackMatcher.normalizeLanguageCode("nor"))
        assertEquals("da", VodTrackMatcher.normalizeLanguageCode("dan"))
        assertEquals("fi", VodTrackMatcher.normalizeLanguageCode("fin"))
        assertEquals("uk", VodTrackMatcher.normalizeLanguageCode("ukr"))
        assertEquals("he", VodTrackMatcher.normalizeLanguageCode("heb"))
        assertEquals("th", VodTrackMatcher.normalizeLanguageCode("tha"))
        assertEquals("vi", VodTrackMatcher.normalizeLanguageCode("vie"))

        // Guard opt.isDefault with score > 0: an unrelated "und" default track must NOT win when saved lang is absent.
        val undDefaultAudio = MediaTrackOption(0, 0, "Track 1", "und", isSelected = true, trackType = 1, isDefault = true)
        val englishAudio = MediaTrackOption(0, 1, "English", "eng", isSelected = false, trackType = 1, isDefault = false)
        val matchedAudio = VodTrackMatcher.matchAudioTrack(
            options = listOf(undDefaultAudio, englishAudio),
            saved = SavedTrackDescriptor(language = "spa", label = "Spanish"),
            globalPreferredLang = "en",
        )
        assertEquals(englishAudio, matchedAudio)

        // When neither saved descriptor nor global preference matches, return null (not the unrelated "und" default track).
        assertNull(
            VodTrackMatcher.matchAudioTrack(
                options = listOf(undDefaultAudio),
                saved = SavedTrackDescriptor(language = "spa", label = "Spanish"),
                globalPreferredLang = "en",
            ),
        )

        // Subtitle descriptor miss falls back to globalPreferredSubtitleLang and keeps isSubtitlePreferenceSatisfied aligned.
        val undSub = MediaTrackOption(1, 0, "Unknown", "und", isSelected = false, trackType = 3, isDefault = true)
        val enSub = MediaTrackOption(1, 1, "English", "eng", isSelected = false, trackType = 3, isDefault = false)
        val savedSpanishSub = VodTrackPreferenceEntry(
            scopeKey = "jf_series:1",
            subtitleMode = SavedSubtitleMode.SELECTED,
            subtitle = SavedTrackDescriptor(language = "spa", label = "Spanish"),
        )
        assertEquals(
            SubtitleApplyDecision.Select(enSub),
            VodTrackMatcher.resolveSubtitleDecision(
                options = listOf(undSub, enSub),
                savedPref = savedSpanishSub,
                globalPreferredSubtitleLang = "en",
            ),
        )
        assertFalse(
            VodTrackMatcher.isSubtitlePreferenceSatisfied(
                options = listOf(undSub, enSub),
                savedPref = savedSpanishSub,
                globalPreferredSubtitleLang = "en",
            ),
        )
        assertTrue(
            VodTrackMatcher.isSubtitlePreferenceSatisfied(
                options = listOf(undSub, enSub.copy(isSelected = true)),
                savedPref = savedSpanishSub,
                globalPreferredSubtitleLang = "en",
            ),
        )

        // catchupKey strips control chars while keeping deterministic format
        assertEquals("catchup:ch_1:evening news", VodTrackScope.catchupKey("ch_1", "Evening\r\n  News"))
    }

    @Test
    fun recoveryPolicyReturnsNoneForRecordingHandoffAndFormatterPreservesClassNames() {
        assertEquals(
            PlaybackRecoveryHint.NONE,
            PlaybackRecoveryPolicy.resolveRecoveryHint(PlaybackFailureCategory.RECORDING_HANDOFF, 403),
        )
        assertEquals(
            PlaybackRecoveryHint.NONE,
            PlaybackRecoveryPolicy.resolveRecoveryHint(PlaybackFailureCategory.RECORDING_HANDOFF, 456),
        )

        var redactorCalls = 0
        val summary = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
            appVersion = "3.5.4",
            category = PlaybackFailureCategory.DECODER,
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = null,
            errorSummary = "java.io.IOException in androidx.media3.exoplayer.ExoPlaybackException via google.aac.decoder from https://user:pw@secret.provider.tv/live/1.ts",
            diag = StreamDiagnosticsSnapshot.EMPTY.copy(
                decoderMode = "c2.android.avc.decoder",
                audioMime = "audio/vnd.dts.hd",
            ),
            fallbackDecoderMode = "HARDWARE",
            audioOutputMode = "AUTO",
            loudnessMode = "OFF",
            nowMs = 1_700_000_000_000L,
            redactor = { input ->
                redactorCalls++
                input
            },
        )
        assertEquals(1, redactorCalls)
        assertTrue(summary.contains("java.io.IOException"), "Should preserve java.io.IOException: $summary")
        assertTrue(summary.contains("androidx.media3.exoplayer.ExoPlaybackException"), "Should preserve androidx.media3: $summary")
        assertTrue(summary.contains("google.aac.decoder"), "Should preserve google.aac.decoder: $summary")
        assertTrue(summary.contains("c2.android.avc.decoder"), "Should preserve c2 decoder: $summary")
        assertTrue(summary.contains("audio/vnd.dts.hd"), "Should preserve audio/vnd.dts.hd: $summary")
        assertFalse(summary.contains("secret.provider.tv"))
        assertFalse(summary.contains("user:pw"))
    }
}
