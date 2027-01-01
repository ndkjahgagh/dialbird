package com.dialbird.app.ui

import com.dialbird.app.PlexUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.ui.guide.guideProgramOverlapsWindow
import com.dialbird.app.ui.player.computeMiniGuideBaseChannels
import com.dialbird.app.ui.player.computeMiniGuideFastFilteredState
import com.dialbird.app.ui.player.computeMiniGuideGroupChannels
import com.dialbird.app.ui.vod.plexItemArtworkUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.util.Locale

class WaveP33ASharedUiTest {

    // M264: zh-CN with -u-nu-latn Unicode extension must still normalize to zh-CN and format native Chinese dates/times.
    @Test
    fun m264_zhCnWithLatinDigitsExtensionNormalizesAndFormatsNativeOrder() {
        assertEquals("zh-CN", DialbirdLocales.normalizeTag("zh-CN-u-nu-latn"))
        assertEquals("zh-CN", DialbirdLocales.normalizeTag("zh-Hans-CN-u-nu-latn"))

        val zhCn = Locale.forLanguageTag("zh-CN")
        val utc = ZoneOffset.UTC
        // 2026-12-17T15:45:00Z -> afternoon (下午) in UTC
        val epochSec = 1797522300L
        val time12 = LocaleFormatters.formatTime(epochSec, utc, use24Hour = false, locale = zhCn)
        assertTrue(
            "Expected zh-CN 12h time to start with 上午 or 下午, got: '$time12'",
            time12.startsWith("上午") || time12.startsWith("下午"),
        )
        val dayDate = LocaleFormatters.formatDayDate(epochSec, utc, locale = zhCn)
        assertTrue(
            "Expected zh-CN day-date to use native 月/日 order, got: '$dayDate'",
            dayDate.contains("月") && dayDate.contains("日"),
        )
    }

    // M107: Relative Plex thumb paths resolve to absolute URLs when Plex activeBaseUrl is configured.
    @Test
    fun m107_plexItemArtworkUrlResolvesRelativeThumbPathToAbsoluteUrl() {
        val plex = PlexUiState(
            isConfigured = true,
            activeBaseUrl = "https://plex.example.com:32400",
            serverMachineId = "srv-1",
        )
        val item = PlexMediaItem(
            ratingKey = "123",
            key = "/library/metadata/123",
            title = "Inception",
            type = "movie",
            thumb = "/library/metadata/123/thumb/1700000000",
        )
        val resolved = plexItemArtworkUrl(plex, item)
        assertTrue(
            "Expected absolute HTTPS Plex photo transcode URL, got: '$resolved'",
            resolved.startsWith("https://plex.example.com:32400/"),
        )
        assertTrue(resolved.contains("library") && resolved.contains("123"))
        assertEquals("", plexItemArtworkUrl(PlexUiState(), item))
    }

    // M245: computeMiniGuideGroupChannels tags its snapshot with filterKey = favoritesOnly to selectedGroup.
    @Test
    fun m245_computeMiniGuideGroupChannelsSetsMatchingFilterKey() {
        val chNews = ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "https://ex/1.ts", title = "News", bucket = "News")
        val chSports = ChannelEntity(channelId = "c2", sourceId = "s1", streamRef = "https://ex/2.ts", title = "Sports", bucket = "Sports")
        val base = computeMiniGuideBaseChannels(
            visibleChannels = listOf(chNews, chSports),
            unhealthyChannelIds = emptySet(),
            showUnhealthyFeeds = true,
            favoriteIds = setOf("c2"),
            activeChannelId = "c2",
        )
        val allState = checkNotNull(computeMiniGuideFastFilteredState(base, favoritesOnly = false, selectedGroup = null))
        assertEquals(false to null, allState.filterKey)
        assertEquals(1, allState.activeIdx)

        val favState = checkNotNull(computeMiniGuideFastFilteredState(base, favoritesOnly = true, selectedGroup = null))
        assertEquals(true to null, favState.filterKey)
        assertEquals(0, favState.activeIdx)

        val newsState = computeMiniGuideGroupChannels(base, selectedGroup = "News", activeChannelId = "c2")
        assertEquals(false to "News", newsState.filterKey)
        assertEquals(0, newsState.activeIdx)
    }

    // M244: A currently airing programme that began before windowStartSec still overlaps the Now window.
    @Test
    fun m244_guideProgramOverlapsWindowKeepsNowWindowForInProgressProgram() {
        val windowStart = 10_000L
        val windowEnd = windowStart + 3 * 3600L // 3-hour Now window
        // Started 2 hours ago, ends 1 hour into Now window -> overlaps (must NOT page backward)
        assertTrue(
            guideProgramOverlapsWindow(
                programStartSec = windowStart - 7200L,
                programEndSec = windowStart + 3600L,
                windowStartSec = windowStart,
                windowEndSec = windowEnd,
            ),
        )
        // Ended before windowStart -> does NOT overlap (past catch-up SHOULD page backward)
        assertFalse(
            guideProgramOverlapsWindow(
                programStartSec = windowStart - 7200L,
                programEndSec = windowStart - 1800L,
                windowStartSec = windowStart,
                windowEndSec = windowEnd,
            ),
        )
        // Unknown end time falls back to start-in-window check
        assertFalse(
            guideProgramOverlapsWindow(
                programStartSec = windowStart - 1800L,
                programEndSec = null,
                windowStartSec = windowStart,
                windowEndSec = windowEnd,
            ),
        )
        assertTrue(
            guideProgramOverlapsWindow(
                programStartSec = windowStart + 1800L,
                programEndSec = null,
                windowStartSec = windowStart,
                windowEndSec = windowEnd,
            ),
        )
    }
}
