package com.dialbird.app

import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPlaybackPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlexTrackMatcherTest {
    private val part = PlexMediaPart(42, "/library/parts/42/file.mkv", streams = listOf(
        PlexMediaStream(50, 2, languageCode = "eng", index = 1),
        PlexMediaStream(51, 3, languageCode = "eng", index = 2),
        PlexMediaStream(52, 3, languageCode = "eng", index = 3, forced = true),
        PlexMediaStream(53, 3, languageCode = "eng", key = "/library/streams/53"),
    ))
    private val item = PlexMediaItem(
        "1", "/library/metadata/1", type = "movie", title = "Fixture",
        media = listOf(PlexMediaVersion(parts = listOf(part))),
    )
    private val first = MediaTrackOption(0, 0, "English", "en", false, 3)
    private val second = first.copy(trackIndex = 1, trackId = "0:1", isForced = true)
    private val sidecar = first.copy(trackId = "external-1", isExternal = true, externalStreamId = 53L)
    private val target = ActivePlaybackTarget.PlexItemTarget(
        item = item,
        plan = PlexPlaybackPlan(
            ratingKey = item.ratingKey, sessionIdentifier = "session-a",
            playbackMode = PlexPlaybackMode.AUTO, routeTier = PlexRouteTier.LAN_HTTP,
            primaryUrl = "/file.mkv", selectedSubtitleStreamId = 52L, explicitSubtitleSelection = true,
            selectedAudioStreamId = 50L, explicitAudioSelection = true,
            externalSubtitles = listOf(PlexExternalSubtitle(53L, url = "/sidecar")),
        ),
    )

    @Test
    fun doesNotUseServerIdsAsNativeTrackNumbers() {
        val options = listOf(sidecar, second, first)
        assertEquals(second, PlexTrackMatcher.match(item, 52L, options, true))
        assertEquals(first, PlexTrackMatcher.match(item, 51L, options, true))
        assertEquals(sidecar, PlexTrackMatcher.match(item, 53L, options, true))
        assertNull(PlexTrackMatcher.match(item, 0L, options, true))
        assertNull(PlexTrackMatcher.match(item, 52L, listOf(first), true))
        assertNull(PlexTrackMatcher.match(item, 53L, listOf(first, second), true))
    }

    @Test
    fun exactDemuxIndexSurvivesMissingTracksAndAnUnrelatedExternalTrack() {
        val indexed = first.copy(streamIndex = 3)
        assertEquals(indexed, PlexTrackMatcher.match(item, 52L, listOf(sidecar, indexed), true))
        val audio = first.copy(streamIndex = 1, trackType = 1)
        assertEquals(audio, PlexTrackMatcher.match(item, 50L, listOf(audio), false))
    }

    @Test
    fun localOffAndReselectReplaceDetailChoiceForTheNextDecoderPreparation() {
        val options = listOf(second, sidecar, first)
        val disabled = PlexTrackMatcher.afterSelection(target, part, null, options, subtitles = true)
        assertEquals(0L, disabled.selectedSubtitleStreamId)
        assertTrue(disabled.clientSubtitlesDisabled)
        assertTrue(disabled.explicitSubtitleSelection)
        assertEquals(50L, disabled.selectedAudioStreamId)
        val local = PlexTrackMatcher.afterSelection(target.copy(plan = disabled), part, first, options, true)
        assertEquals(51L, local.selectedSubtitleStreamId)
        assertFalse(local.clientSubtitlesDisabled)
        assertEquals(first, PlexTrackMatcher.match(item, local.selectedSubtitleStreamId, options, true))
        val external = PlexTrackMatcher.afterSelection(target, part, sidecar, options, true)
        assertEquals(53L, external.selectedSubtitleStreamId)
        assertTrue(external.externalSubtitles.single().isDefault)
    }

    @Test
    fun audioChangesDoNotResetSubtitlesAndUnidentifiedNativeTracksReleaseTheOldOverride() {
        val secondAudio = PlexMediaStream(61L, 2, languageCode = "fra", index = 8)
        val moreAudio = part.copy(streams = part.streams + secondAudio)
        val audioTarget = target.copy(item = item.copy(media = listOf(PlexMediaVersion(parts = listOf(moreAudio)))))
        val french = first.copy(trackId = "native-audio-2", language = "fr", streamIndex = 8, trackType = 1)
        val converted = audioTarget.copy(plan = audioTarget.plan.copy(grantedAudioStreamId = 50L))
        val changed = PlexTrackMatcher.afterSelection(converted, moreAudio, french, listOf(french), false)
        assertNull(changed.grantedAudioStreamId)
        assertEquals(61L, changed.selectedAudioStreamId)
        assertTrue(changed.explicitAudioSelection)
        assertEquals(52L, changed.selectedSubtitleStreamId)
        val unknown = PlexTrackMatcher.afterSelection(audioTarget, moreAudio, french, emptyList(), false)
        assertFalse(unknown.explicitAudioSelection)
        assertNull(unknown.selectedAudioStreamId)
        val native = PlexTrackMatcher.afterSelection(target, part, first, listOf(first), true)
        assertNull(native.selectedSubtitleStreamId)
        assertFalse(native.explicitSubtitleSelection)
    }

    @Test
    fun offCanOfferSidecarsWithoutAttachingThemOrExposingTheirUrls() {
        val disabled = target.plan.copy(
            apiBaseUrl = "https://media.invalid", selectedSubtitleStreamId = 0L, externalSubtitles = emptyList(),
        )
        val subtitle = part.streams.last().copy(
            key = "/library/streams/53?private=opaque", displayTitle = "https://media.invalid/?private=opaque",
            hearingImpaired = true,
        )
        val metadata = part.copy(streams = listOf(
            part.streams.first(), part.streams[1], subtitle, subtitle,
            subtitle.copy(id = 54, key = "https://other.invalid/stream"),
        ))
        val choice = PlexTrackMatcher.deferredSubtitles(disabled, metadata, listOf(first), 7L).single()
        assertTrue(PlexTrackMatcher.isDeferred(choice))
        assertTrue(choice.isExternal)
        assertTrue(choice.isHearingImpaired)
        assertFalse(choice.isSelected)
        assertEquals(53L, choice.externalStreamId)
        assertFalse(choice.toString().contains("opaque"))
        assertFalse(choice.toString().contains("media.invalid"))
        assertTrue(disabled.clientSubtitlesDisabled)
        assertTrue(disabled.externalSubtitles.isEmpty())
        assertFalse(PlexTrackMatcher.deferredSubtitles(disabled, metadata, listOf(first), 8L).contains(choice))
        assertTrue(PlexTrackMatcher.deferredSubtitles(disabled, metadata, listOf(sidecar), 7L).isEmpty())
        assertTrue(PlexTrackMatcher.deferredSubtitles(disabled.copy(isOffline = true), metadata, emptyList(), 7L).isEmpty())
        assertTrue(PlexTrackMatcher.deferredSubtitles(disabled.copy(subtitlesBurnedIn = true), metadata, emptyList(), 7L).isEmpty())
        val loading = disabled.copy(externalSubtitles = target.plan.externalSubtitles, selectedSubtitleStreamId = 53L)
        assertTrue(PlexTrackMatcher.deferredSubtitles(loading, metadata, emptyList(), 7L).isEmpty())
        assertFalse(PlexTrackMatcher.isDeferred(sidecar))
    }

    @Test
    fun burnedCaptionsOffUsesCurrentPositionIncludingZeroAndPreservesPausedPlayback() {
        val burned = target.copy(plan = target.plan.copy(subtitlesBurnedIn = true))
        val player = ActivePlaybackState(
            isSinglePlayerOpen = true, isPlexPlayback = true, isLiveStream = false, isPaused = true,
            playbackSpeed = 1.75f, videoDecoderOverride = VideoDecoderMode.SOFTWARE,
        )
        val handoff = assertNotNull(PlexTrackHandoff.capture(burned, burned, player, 0L, 80_000L))
        assertEquals(0L, handoff.positionMs)
        assertTrue(handoff.paused)
        assertEquals(1.75f, handoff.speed)
        assertEquals(VideoDecoderMode.SOFTWARE, handoff.decoder)
        val playing = player.copy(isPaused = false)
        val latest = assertNotNull(PlexTrackHandoff.capture(burned, burned, playing, 82_350L, 80_000L))
        assertFalse(latest.paused)
        assertEquals(82_350L, latest.positionMs)
        assertEquals(80_000L, PlexTrackHandoff.capture(burned, burned, playing, null, 80_000L)?.positionMs)
        val other = burned.copy(plan = burned.plan.copy(sessionIdentifier = "session-b"))
        assertNull(PlexTrackHandoff.capture(burned, other, player, 10L, 0L))
        assertNull(PlexTrackHandoff.capture(burned, null, player, 10L, 0L))
        assertNull(PlexTrackHandoff.capture(burned, burned, player.copy(isSinglePlayerOpen = false), 10L, 0L))
    }
}
