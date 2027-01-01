package com.dialbird.app.plex

import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.jellyfin.JellyfinClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Group2aPlexJellyfinTests {
    @Test
    fun p08_03_offlineSubtitleMappingPreservesHearingImpairedLanguageTagAndTitle() {
        val part = PlexMediaPart(
            id = 10L,
            key = "/library/parts/10/file.mkv",
            streams = listOf(
                PlexMediaStream(
                    id = 99L,
                    streamType = 3,
                    codec = "srt",
                    key = "/library/streams/99",
                    language = "English",
                    languageCode = "",
                    languageTag = "en-US",
                    title = "SDH Dialogue",
                    hearingImpaired = true,
                    forced = false,
                ),
            ),
        )
        val subs = part.toOfflineSidecarSubtitles("https://plex.example:32400")
        assertEquals(1, subs.size)
        val sub = subs.single()
        assertEquals("en-US", sub.languageCode)
        assertEquals("SDH Dialogue", sub.displayTitle)
        assertTrue(sub.isHearingImpaired)
    }

    @Test
    fun b4_downloadSizingIncludesAudioAndFiltersLargerConvertedChoices() {
        val audio = PlexMediaStream(id = 2L, streamType = 2, codec = "eac3", channels = 6)
        val smallPart = PlexMediaPart(id = 1L, key = "k", sizeBytes = 100L * 1024L * 1024L, durationMs = 3_600_000L, streams = listOf(audio))
        val item = PlexMediaItem(ratingKey = "1", key = "/1", title = "Short", type = "movie", durationMs = 3_600_000L, media = listOf(PlexMediaVersion(parts = listOf(smallPart))))

        // 1 hour at 2 Mbps video + 384 kbps 5.1 audio = 2384 kbps * 3600 / 8 bytes = ~1.07 GB > 100 MB original.
        val est2m = PlexDownloadSizing.estimateDownloadBytes(item, smallPart, PlexDownloadMode.TRANSCODED_480P_2M)
        val videoOnly = (3_600_000L * 2_000L) / 8L
        assertTrue(est2m > videoOnly, "Estimate must include audio bitrate")
        assertEquals(listOf(PlexDownloadMode.ORIGINAL), PlexDownloadSizing.selectableModes(item, smallPart, canDirectPlayOriginal = true))
        assertEquals(
            listOf(PlexDownloadMode.ORIGINAL, PlexDownloadMode.TRANSCODED_480P_2M),
            PlexDownloadSizing.selectableModes(item, smallPart, canDirectPlayOriginal = false),
        )
    }

    @Test
    fun watchedRuleUsesEpisodeCountsForShowsAndSeasons() {
        val halfWatchedShow = PlexMediaItem(ratingKey = "s1", key = "/s1", title = "Show", type = "show", viewCount = 1, leafCount = 10, viewedLeafCount = 5)
        val fullWatchedShow = halfWatchedShow.copy(viewCount = 0, viewedLeafCount = 10)
        val halfWatchedSeason = halfWatchedShow.copy(type = "season")
        assertFalse(halfWatchedShow.isWatched)
        assertEquals(5, halfWatchedShow.unwatchedCount)
        assertTrue(fullWatchedShow.isWatched)
        assertEquals(0, fullWatchedShow.unwatchedCount)
        assertFalse(halfWatchedSeason.isWatched)
    }

    @Test
    fun f2_jellyfinEpisodePreservesStillAndBackdropOwnerId() {
        val json = """
            {
              "Items": [
                {
                  "Id": "ep-1",
                  "Name": "Pilot",
                  "Type": "Episode",
                  "SeriesId": "series-1",
                  "ImageTags": { "Primary": "ep-still-tag" },
                  "SeriesPrimaryImageTag": "series-poster-tag",
                  "ParentBackdropItemId": "series-1",
                  "ParentBackdropImageTags": ["series-bd-tag"],
                  "UserData": { "Played": false, "UnplayedItemCount": 3 }
                }
              ]
            }
        """.trimIndent()
        val item = JellyfinClient.parseItemsEnvelopePage(json).items.single()
        assertEquals("ep-still-tag", item.episodeStillImageTag)
        assertEquals("series-bd-tag", item.backdropImageTag)
        assertEquals("series-1", item.backdropImageItemId)
        assertEquals(3, item.unwatchedItemCount)
    }
}
