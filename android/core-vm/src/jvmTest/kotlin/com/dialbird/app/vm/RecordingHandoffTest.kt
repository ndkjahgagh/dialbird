package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.Recording
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordingHandoffTest {
    private val channel = ChannelEntity("c", "s", "local.ts", title = "Sports")
    private val source = PlaylistSourceEntity("s", "Local", SourceType.M3U_PLAYLIST.name, "test")
    private val state = MainUiState(
        sources = listOf(source),
        singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, activeChannelId = "c", activeSourceId = "s"),
    )

    @Test fun onlySupportedBackendsAndExplicitTransportStreamsCanHandoff() {
        val url = "https://example.test/live.ts?test=true"
        assertTrue(RecordingHandoff.supportedInput(true, "libmpv", url))
        assertTrue(RecordingHandoff.supportedInput(false, "Media3", url))
        assertFalse(RecordingHandoff.supportedInput(false, "libmpv", url))
        assertFalse(RecordingHandoff.supportedInput(true, "libmpv", "https://example.test/live.m3u8?t=.ts"))
        assertFalse(RecordingHandoff.supportedInput(false, "Media3", "https://example.test/radio.aac"))
    }

    @Test fun extensionlessHttpAcceptedOnlyWhenFormatIsProgressiveTs() {
        val extless = "https://example.test/proxy/ts/stream/abc-123"
        assertTrue(RecordingHandoff.supportedInput(false, "Media3", extless, com.dialbird.app.player.StreamFormat.PROGRESSIVE_TS))
        assertFalse(RecordingHandoff.supportedInput(false, "Media3", extless, com.dialbird.app.player.StreamFormat.HLS))
        assertFalse(RecordingHandoff.supportedInput(false, "Media3", extless, com.dialbird.app.player.StreamFormat.PROGRESSIVE_GENERIC))
        assertFalse(RecordingHandoff.supportedInput(false, "Media3", extless, com.dialbird.app.player.StreamFormat.AUTO))
        assertFalse(RecordingHandoff.supportedInput(false, "Media3", "https://example.test/live.m3u8", com.dialbird.app.player.StreamFormat.PROGRESSIVE_TS))
    }

    @Test fun onlyLocalClearPlaybackOfTheSameFeedQualifies() {
        assertTrue(RecordingHandoff.eligible(state, channel))
        assertFalse(RecordingHandoff.eligible(state, channel.copy(channelId = "backup")))
        assertFalse(RecordingHandoff.eligible(state, channel.copy(drmScheme = "protected")))
        assertFalse(RecordingHandoff.eligible(state.copy(dvrSafTreeUri = "external"), channel))
        assertFalse(RecordingHandoff.eligible(state.copy(sources = listOf(source.copy(sourceType = SourceType.DISPATCHARR.name))), channel))
        assertFalse(RecordingHandoff.eligible(state.copy(singlePlayer = state.singlePlayer.copy(isCatchupPlayback = true)), channel))
    }

    @Test fun handoffRequiresAnAllowedLocalDvrSession() {
        val locked = state.parent.copy(enabled = true, unlocked = false, lockReplays = true)
        assertTrue(RecordingHandoff.eligible(state, channel))
        val blocked = listOf(
            state.copy(parent = locked),
            state.copy(enabledModules = state.enabledModules.copy(dvrRecordings = false)),
            state.copy(
                profiles = listOf(state.activeProfile, state.activeProfile.copy(id = "second")),
                showProfilePicker = true,
            ),
            state.copy(activeProfile = state.activeProfile.copy(id = ProfileController.LOCKED_PROFILE_ID)),
            state.copy(cast = state.cast.copy(connectionState = com.dialbird.app.cast.CastConnectionState.CONNECTED)),
            state.copy(isInPictureInPictureMode = true),
            state.copy(smbDvr = state.smbDvr.copy(enabled = true)),
            state.copy(sources = listOf(source.copy(enabled = false))),
        )
        blocked.forEachIndexed { index, candidate ->
            assertFalse(RecordingHandoff.eligible(candidate, channel), "Blocked case $index")
        }
    }

    @Test fun followsOnlyTheConfirmedLocalCapture() {
        val item = Recording(channelId = "c", sourceId = "s", channelTitle = "Sports", groupKey = "g",
            feedKey = "f", title = "Game", startMs = 1L, endMs = 60001L)
        val current = item.copy(status = Recording.ACTIVE)
        assertTrue(RecordingHandoff.matches(current, item))
        assertFalse(RecordingHandoff.matches(item, item))
        assertFalse(RecordingHandoff.matches(current.copy(id = "old"), item))
        assertFalse(RecordingHandoff.matches(current.copy(sourceId = "other"), item))
        assertFalse(RecordingHandoff.matches(current.copy(safDocumentUri = "external"), item))
    }
}
