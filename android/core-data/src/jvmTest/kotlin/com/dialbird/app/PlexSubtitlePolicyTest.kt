package com.dialbird.app

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.plex.PlexEndpointProbeResult
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.plex.PlexTranscodeDecision
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlexSubtitlePolicyTest {
    private val cfg = PlexConfig(enabled = true, serverAccessToken = "fixture", remoteMaxBitrateKbps = 8000)
    private val route = PlexEndpointProbeResult("https://plex.example.test", PlexRouteTier.WAN)
    private val part = PlexMediaPart(7, "/library/parts/7/file.mkv", streams = listOf(
        PlexMediaStream(20, 2, "aac"),
        PlexMediaStream(21, 3, "srt", key = "/library/streams/21", default = true, hearingImpaired = true),
        PlexMediaStream(22, 3, "srt", key = "/library/streams/22", selected = true, forced = true),
        PlexMediaStream(23, 3, "pgs", forced = true),
    ))
    private val item = PlexMediaItem(
        ratingKey = "42", key = "/library/metadata/42", type = "movie", title = "Fixture",
        media = listOf(PlexMediaVersion(bitrateKbps = 20000, parts = listOf(part))),
    )
    private var decisionUrl = ""
    private var decision = PlexTranscodeDecision(videoDecision = "transcode", subtitleDecision = "burn")
    private val planner = PlexPlaybackPlanner { url, _, _ ->
        decisionUrl = url
        decision
    }
    private suspend fun plan(
        selection: Long?,
        mode: PlexPlaybackMode = PlexPlaybackMode.CONTROLLED_TRANSCODE,
        policy: PlexSubtitlePolicy = PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED,
    ) = planner.planPlayback(
        cfg, item, route = route, modeOverride = mode,
        selectedSubtitleStreamId = selection, subtitlePolicy = policy,
    )

    @Test
    fun explicitOffOverridesForcedServerDefaultInAllModes() = runTest {
        decision = PlexTranscodeDecision(videoDecision = "copy")
        for (mode in PlexPlaybackMode.entries) {
            val result = plan(0L, mode)
            assertEquals(0L, result.selectedSubtitleStreamId)
            assertTrue(result.clientSubtitlesDisabled)
            assertTrue(result.externalSubtitles.isEmpty())
            assertFalse(result.primaryUrl.contains("subtitles=burn"))
        }
        val sidecar = PlexExternalSubtitle(22L, url = "file:///fixture.srt", isDefault = true)
        val offline = planner.planPlayback(
            cfg, item, localOfflinePath = "/fixture.mkv", offlineExternalSubtitles = listOf(sidecar),
            selectedSubtitleStreamId = 0L,
        )
        assertTrue(offline.clientSubtitlesDisabled)
        assertTrue(offline.externalSubtitles.isEmpty())
    }

    @Test
    fun forcedBurnNeedsExplicitValidSelectionAndOptInAndControlledTranscoding() = runTest {
        for (id in listOf(null, 0L, 20L, 21L, 999L)) {
            assertFalse(plan(id).subtitlesBurnedIn)
            assertTrue("subtitles=none" in decisionUrl)
        }
        val client = plan(22, policy = PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN)
        assertTrue("skipSubtitles=1" in client.primaryUrl)
        assertFalse(client.subtitlesBurnedIn)
        assertTrue(client.externalSubtitles.single { it.isDefault }.isForced)
        assertTrue(client.externalSubtitles.single { it.streamId == 21L }.isHearingImpaired)
        decision = PlexTranscodeDecision(videoDecision = "copy")
        assertTrue("subtitles=none" in plan(22, PlexPlaybackMode.FORCE_DIRECT_STREAM).primaryUrl)
        assertTrue("subtitles=none" in decisionUrl)
    }

    @Test
    fun confirmedBurnAvoidsSecondRendererAndOnlyTargetsChosenStream() = runTest {
        for (mode in listOf(PlexPlaybackMode.AUTO, PlexPlaybackMode.CONTROLLED_TRANSCODE)) {
            val result = plan(22L, mode)
            assertTrue(result.isTranscode && result.subtitlesBurnedIn && result.clientSubtitlesDisabled)
            assertTrue(result.externalSubtitles.isEmpty())
            for (url in listOf(decisionUrl, result.primaryUrl)) {
                assertTrue("subtitleStreamID=22" in url && "subtitles=burn" in url && "skipSubtitles=0" in url)
            }
        }
        assertTrue(plan(23L).subtitlesBurnedIn)
    }

    @Test
    fun rejectedOrUnavailableDecisionLeavesClientSidecarEnabled() = runTest {
        decision = PlexTranscodeDecision(subtitleDecision = "none")
        val rejected = plan(22L)
        assertTrue("subtitles=burn" in decisionUrl)
        assertTrue("subtitles=none" in rejected.primaryUrl)
        assertFalse(rejected.clientSubtitlesDisabled)
        assertEquals(22L, rejected.externalSubtitles.single { it.isDefault }.streamId)
        val unavailable = PlexPlaybackPlanner { _, _, _ -> error("Fixture unavailable") }.planPlayback(
            cfg, item, route = route, modeOverride = PlexPlaybackMode.CONTROLLED_TRANSCODE,
            selectedSubtitleStreamId = 22L, subtitlePolicy = PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED,
        )
        assertTrue("subtitles=none" in unavailable.primaryUrl)
        assertEquals(22L, unavailable.externalSubtitles.single { it.isDefault }.streamId)
    }
}
