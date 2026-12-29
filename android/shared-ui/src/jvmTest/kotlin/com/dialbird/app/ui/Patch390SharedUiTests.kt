package com.dialbird.app.ui

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.store.channelPositions
import com.dialbird.app.ui.guide.GuideEdgeRestoreTarget
import com.dialbird.app.ui.guide.GuideFocusBand
import com.dialbird.app.ui.guide.GuideSliceLoadStatus
import com.dialbird.app.ui.guide.GuideWindowSliceCache
import com.dialbird.app.ui.guide.PendingRowFocus
import com.dialbird.app.ui.guide.computeGuideBaseChannelProjection
import com.dialbird.app.ui.guide.computeGuideUnfilteredProjectionOrNull
import com.dialbird.app.ui.guide.resolveEdgeRestoreTarget
import com.dialbird.app.ui.guide.resolveGuideVerticalFocusBands
import com.dialbird.app.ui.player.computeMiniGuideBaseChannels
import com.dialbird.app.ui.player.computeMiniGuideUnfilteredBaseOrNull
import com.dialbird.app.ui.settings.SettingTarget
import com.dialbird.app.ui.vod.VodWatchlistIndex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class Patch390SharedUiTests {

    @Before
    fun setUpKeys() = resetJvmKeyRepeatState()

    @After
    fun tearDownKeys() = resetJvmKeyRepeatState()

    private fun channel(id: String, bucket: String = "News") = ChannelEntity(
        channelId = id,
        sourceId = "src-1",
        streamRef = "https://example.invalid/live/$id.ts",
        tvgIdLower = id,
        title = "Channel $id",
        bucket = bucket,
    )

    @Test
    fun andBug3VerticalGuideFocusBandsIncludeHealthBannerBetweenFilterBarAndGrid() {
        assertEquals(
            listOf(
                GuideFocusBand.FILTER_BAR,
                GuideFocusBand.HEALTH_BANNER,
                GuideFocusBand.SPOTLIGHT,
                GuideFocusBand.GRID,
            ),
            resolveGuideVerticalFocusBands(hasFocusableHealthBanner = true, isSpotlightVisible = true),
        )
        assertEquals(
            listOf(
                GuideFocusBand.FILTER_BAR,
                GuideFocusBand.HEALTH_BANNER,
                GuideFocusBand.GRID,
            ),
            resolveGuideVerticalFocusBands(hasFocusableHealthBanner = true, isSpotlightVisible = false),
        )
        assertEquals(
            listOf(
                GuideFocusBand.FILTER_BAR,
                GuideFocusBand.SPOTLIGHT,
                GuideFocusBand.GRID,
            ),
            resolveGuideVerticalFocusBands(hasFocusableHealthBanner = false, isSpotlightVisible = true),
        )
    }

    @Test
    fun andBug4And5ChannelColumnVerticalStepAndBackwardTimePagePreserveColumn() {
        val channelStep = PendingRowFocus(rowIdx = 4, inChannelColumn = true)
        val programStep = PendingRowFocus(rowIdx = 4, inChannelColumn = false)
        assertTrue(channelStep.inChannelColumn)
        assertFalse(programStep.inChannelColumn)

        // -30m / +30m initiated from channel column stays anchored to CHANNEL_COLUMN (no ping-pong).
        assertEquals(
            GuideEdgeRestoreTarget.CHANNEL_COLUMN,
            resolveEdgeRestoreTarget(delta = -1, fromChannelColumn = true),
        )
        assertEquals(
            GuideEdgeRestoreTarget.CHANNEL_COLUMN,
            resolveEdgeRestoreTarget(delta = +1, fromChannelColumn = true),
        )
        // Paging from program cells restores FIRST_CELL (-30m) or LAST_CELL (+30m).
        assertEquals(
            GuideEdgeRestoreTarget.FIRST_CELL,
            resolveEdgeRestoreTarget(delta = -1, fromChannelColumn = false),
        )
        assertEquals(
            GuideEdgeRestoreTarget.LAST_CELL,
            resolveEdgeRestoreTarget(delta = +1, fromChannelColumn = false),
        )
    }

    @Test
    fun andPerf1SynchronousUnfilteredGuideAndMiniGuideProjectionsMatchAsyncPath() {
        val ch1 = channel("ch-1", bucket = "News")
        val ch2 = channel("ch-2", bucket = "Sports")
        val ch3 = channel("ch-3", bucket = "Movies")
        val channels = listOf(ch1, ch2, ch3)
        val positions = channelPositions(channels)
        // Custom favorite order (ch-3 before ch-1) must be preserved identically to resolveFavoriteChannels.
        val favOrder = linkedSetOf("ch-3", "ch-1", "ch-missing")
        val unhealthy = setOf("ch-2", "ch-other")

        val fastGuide = computeGuideUnfilteredProjectionOrNull(
            allChannels = channels,
            selectedBucket = null,
            unhealthyChannelIds = unhealthy,
            showUnhealthyFeeds = true,
            favoriteChannelIds = favOrder,
            showFavoritesOnly = false,
            showReplaysOnly = false,
            positions = positions,
        )
        val fullGuide = computeGuideBaseChannelProjection(
            allChannels = channels,
            selectedBucket = null,
            unhealthyChannelIds = unhealthy,
            showUnhealthyFeeds = true,
            favoriteChannelIds = favOrder,
            showFavoritesOnly = false,
            positions = positions,
        )
        assertNotNull(fastGuide)
        assertEquals(fullGuide.offlineCount, fastGuide!!.offlineCount)
        assertEquals(fullGuide.favoriteChannels, fastGuide.favoriteChannels)
        assertEquals(listOf(ch3, ch1), fastGuide.favoriteChannels)
        assertEquals(fullGuide.displayedChannels, fastGuide.displayedChannels)
        assertSame(positions, fastGuide.rowIndexById)

        // Filtered or hiding unhealthy feeds cleanly defers to background path (returns null).
        assertNull(
            computeGuideUnfilteredProjectionOrNull(
                allChannels = channels,
                selectedBucket = "Sports",
                unhealthyChannelIds = emptySet(),
                showUnhealthyFeeds = true,
                favoriteChannelIds = favOrder,
                showFavoritesOnly = false,
                showReplaysOnly = false,
                positions = positions,
            ),
        )
        assertNull(
            computeGuideUnfilteredProjectionOrNull(
                allChannels = channels,
                selectedBucket = null,
                unhealthyChannelIds = unhealthy,
                showUnhealthyFeeds = false,
                favoriteChannelIds = favOrder,
                showFavoritesOnly = false,
                showReplaysOnly = false,
                positions = positions,
            ),
        )

        // Mini-Guide synchronous fast path matches computeMiniGuideBaseChannels exactly.
        val fastMini = computeMiniGuideUnfilteredBaseOrNull(
            visibleChannels = channels,
            unhealthyChannelIds = unhealthy,
            showUnhealthyFeeds = true,
            favoriteIds = favOrder,
            activeChannelId = "ch-2",
            positions = positions,
        )
        val fullMini = computeMiniGuideBaseChannels(
            visibleChannels = channels,
            unhealthyChannelIds = unhealthy,
            showUnhealthyFeeds = true,
            favoriteIds = favOrder,
            activeChannelId = "ch-2",
        )
        assertEquals(fullMini, fastMini)
    }

    @Test
    fun andPerf2GuideWindowSliceCacheIsolatesPerChannelPendingAndFailedStatus() {
        val cache = GuideWindowSliceCache(maxEntries = 10)
        val wStart = 10_000L
        val wEnd = 20_800L

        cache.markPending(setOf("ch-1"), wStart, wEnd, pending = true)
        assertTrue(cache.loadStatusSlot("ch-1").value.isPendingFor(wStart, wEnd))
        assertEquals(GuideSliceLoadStatus.IDLE, cache.loadStatusSlot("ch-2").value)

        cache.markPending(setOf("ch-1"), wStart, wEnd, pending = false)
        cache.markFailed(setOf("ch-1"), wStart, wEnd, failed = true)
        assertFalse(cache.loadStatusSlot("ch-1").value.isPendingFor(wStart, wEnd))
        assertTrue(cache.loadStatusSlot("ch-1").value.isFailedFor(wStart, wEnd))
        assertFalse(cache.loadStatusSlot("ch-1").value.isFailedFor(wStart + 1800L, wEnd + 1800L))
        assertEquals(GuideSliceLoadStatus.IDLE, cache.loadStatusSlot("ch-2").value)

        cache.markFailed(setOf("ch-1"), wStart, wEnd, failed = false)
        assertEquals(GuideSliceLoadStatus.IDLE, cache.loadStatusSlot("ch-1").value)
    }

    @Test
    fun andPerf5VodWatchlistIndexMatchesCanonicalLegacySourcelessAndJellyfinEntries() {
        val entries = listOf(
            VodWatchlistItem(
                itemKey = "iptv_movie:src-1:m-42",
                itemKind = "iptv_movie",
                itemId = "m-42",
                sourceId = "src-1",
                title = "Movie 42",
            ),
            VodWatchlistItem(
                itemKey = "iptv_series:s-9",
                itemKind = "iptv_series",
                itemId = "s-9",
                sourceId = "",
                title = "Legacy Series 9",
            ),
            VodWatchlistItem(
                itemKey = "jellyfin:jellyfin:series-7",
                itemKind = "jellyfin_series",
                itemId = "series-7",
                sourceId = "jellyfin",
                title = "JF Show 7",
            ),
            VodWatchlistItem(
                itemKey = "iptv_movie:src-1:deleted-1",
                itemKind = "iptv_movie",
                itemId = "deleted-1",
                sourceId = "src-1",
                title = "Removed",
                deleted = true,
            ),
        )
        val index = VodWatchlistIndex(entries)

        assertTrue(index.contains("m-42", "iptv_movie", "src-1"))
        assertFalse(index.contains("m-42", "iptv_movie", "src-2"))
        assertTrue(index.contains("m-42", "iptv_movie", ""))
        assertTrue(index.contains("s-9", "iptv_series", "src-any"))
        assertFalse(index.contains("deleted-1", "iptv_movie", "src-1"))

        val episodeOfListedShow = JellyfinItem(
            id = "ep-101",
            name = "Pilot",
            type = "Episode",
            seriesId = "series-7",
        )
        val unlistedMovie = JellyfinItem(id = "mov-99", name = "Other", type = "Movie")
        assertTrue(index.containsJellyfin(episodeOfListedShow))
        assertFalse(index.containsJellyfin(unlistedMovie))
    }

    @Test
    @OptIn(InternalComposeUiApi::class)
    fun desktopShortcutsAndAfrPolicyMatchOsConventions() {
        assertTrue(isMacOsDesktop(sdkInt = 0, osName = "Mac OS X"))
        assertFalse(isMacOsDesktop(sdkInt = 35, osName = "Mac OS X"))
        assertFalse(isMacOsDesktop(sdkInt = 0, osName = "Windows 11"))
        assertFalse(isMacOsDesktop(sdkInt = 0, osName = "Linux"))

        assertTrue(supportsDisplayAfr(sdkInt = 34, osName = "Linux"))
        assertTrue(supportsDisplayAfr(sdkInt = 0, osName = "Windows 11"))
        assertFalse(supportsDisplayAfr(sdkInt = 0, osName = "Mac OS X"))
        assertFalse(supportsDisplayAfr(sdkInt = 0, osName = "Linux"))

        val modules = EnabledAppModules()
        assertTrue(SettingTarget.Refresh.available(modules, isAndroidPlatform = false, supportsAfr = true))
        assertTrue(SettingTarget.Delay.available(modules, isAndroidPlatform = false, supportsAfr = true))
        assertFalse(SettingTarget.Refresh.available(modules, isAndroidPlatform = false, supportsAfr = false))
        assertFalse(SettingTarget.Delay.available(modules, isAndroidPlatform = false, supportsAfr = false))

        val cmdF = KeyEvent(key = Key.F, type = KeyEventType.KeyDown, isMetaPressed = true)
        val ctrlF = KeyEvent(key = Key.F, type = KeyEventType.KeyDown, isCtrlPressed = true)
        val ctrlCmdF = KeyEvent(key = Key.F, type = KeyEventType.KeyDown, isCtrlPressed = true, isMetaPressed = true)
        val f11 = KeyEvent(key = Key.F11, type = KeyEventType.KeyDown)
        val f5 = KeyEvent(key = Key.F5, type = KeyEventType.KeyDown)
        val cmdR = KeyEvent(key = Key.R, type = KeyEventType.KeyDown, isMetaPressed = true)
        val ctrlR = KeyEvent(key = Key.R, type = KeyEventType.KeyDown, isCtrlPressed = true)

        assertTrue(cmdF.isDirectoryFindShortcut(isMacOs = true))
        assertFalse(cmdF.isDirectoryFindShortcut(isMacOs = false))
        assertTrue(ctrlF.isDirectoryFindShortcut(isMacOs = false))
        assertFalse(ctrlCmdF.isDirectoryFindShortcut(isMacOs = true))

        assertTrue(ctrlCmdF.isDesktopFullscreenShortcut(isMacOs = true))
        assertFalse(f11.isDesktopFullscreenShortcut(isMacOs = true))
        assertTrue(f11.isDesktopFullscreenShortcut(isMacOs = false))

        assertTrue(f5.isDesktopRefreshShortcut(isMacOs = false))
        assertTrue(f5.isDesktopRefreshShortcut(isMacOs = true))
        assertTrue(ctrlR.isDesktopRefreshShortcut(isMacOs = false))
        assertTrue(cmdR.isDesktopRefreshShortcut(isMacOs = true))
        assertFalse(cmdR.isDesktopRefreshShortcut(isMacOs = false))

        val search = DesktopDirectorySearch()
        var opened = 0
        var refreshed = 0
        search.onOpenSearch = { opened++ }
        search.onRefresh = { refreshed++ }
        try {
            assertTrue(search.handleKeyEvent(f5))
            assertEquals(1, refreshed)
            assertEquals(0, opened)
        } finally {
            observeJvmKeyUp(KeyEvent(key = Key.F5, type = KeyEventType.KeyUp))
            resetJvmKeyRepeatState()
        }
    }
}
