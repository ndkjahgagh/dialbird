package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.MainUiState
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.vod.PlexHomeShelf
import com.dialbird.app.ui.vod.PlexShelfKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Verifies [HomeVodAccessPolicy] and [WatchNowHomeScreen] access gating (UI-SH-P1-00b, UI-SH-P1-04):
 * Watchlist and Continue Watching shelves hide locked Plex Home items, Kids/Parental-restricted titles,
 * cross-profile/server/user items, and disabled-module items.
 */
@OptIn(ExperimentalTestApi::class)
class WatchNowHomeAccessTest {

    private val allModules = EnabledAppModules(
        iptvLive = true,
        sportsHub = true,
        dvrRecordings = true,
        iptvVod = true,
        plex = true,
        jellyfin = true,
    )

    @Test
    fun modernFeedDeduplicatesOnlyWithinSourceAndKeepsEpisodeAndEditionIds() {
        withTestDialbirdStore(channels = emptyList()) { store, engine ->
            val movie = PlexMediaItem("10", "/library/metadata/10", type = "movie", title = "Tonight",
                durationMs = 600_000, viewOffsetMs = 180_000)
            val edition = movie.copy(ratingKey = "11", editionTitle = "Extended")
            val missing = movie.copy(
                ratingKey = "9",
                media = listOf(PlexMediaVersion(parts = listOf(PlexMediaPart(9, "/part/9", exists = false)))),
            )
            val shared = UnifiedContinueWatchingItem("plex:10", ContinueWatchingSource.PLEX, movie.title,
                positionMs = 180_000, durationMs = 600_000, updatedAtEpochMs = 0, completionPercent = 30, plexItem = movie)
            val feed = buildHomeFeed(
                store, listOf(PlexHomeShelf(PlexShelfKind.CONTINUE, listOf(missing, movie, edition))),
                listOf(JellyfinItem("10", movie.title, "Movie")), listOf(shared),
                emptyList(), null, null, emptyList(), emptyList(), 90,
            )
            assertEquals("plex:10", feed.hero?.key)
            assertEquals(listOf("plex:10", "plex:11", "jellyfin:10"), feed.continuing.map { it.key })
            assertEquals(180_000L, feed.continuing.first().position)
            assertTrue(engine.openedChannelIds.isEmpty())
        }
    }

    @Test
    fun simpleModeRendersItsLiveShortcutWithoutStartingPlayback() {
        val first = ChannelEntity("one", "src-ui", "https://example.invalid/one.ts", title = "Local TV")
        val favorite = first.copy(channelId = "two", title = "Game Night", streamRef = "https://example.invalid/two.ts")
        withTestDialbirdStore(
            listOf(first, favorite),
            favorites = listOf(favorite.channelId),
            startForeground = true,
        ) { store, engine ->
            runComposeUiTest {
                val state = store.uiState.value.copy(
                    simpleTvMode = true,
                    visibleChannels = listOf(first, favorite),
                    favoriteChannelIds = setOf(favorite.channelId), lastChannelId = first.channelId,
                    enabledModules = allModules.copy(plex = false, jellyfin = false),
                )
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            Box(Modifier.size(380.dp, 700.dp)) {
                                WatchNowHomeScreen(state, store, remember { FocusRequester() })
                            }
                        }
                    }
                }
                waitForIdle()
                assertTrue(engine.openedChannelIds.isEmpty())
                onNodeWithText("Live TV").assertIsDisplayed()
            }
        }
    }

    @Test
    fun compactModernHomeLetsViewerStartFavoriteWithoutAutoplay() {
        val first = ChannelEntity("one", "src-ui", "https://example.invalid/one.ts", title = "Local TV")
        val favorite = first.copy(channelId = "two", title = "Game Night", streamRef = "https://example.invalid/two.ts")
        withTestDialbirdStore(
            listOf(first, favorite),
            favorites = listOf(favorite.channelId),
            startForeground = true,
        ) { store, engine ->
            runComposeUiTest {
                val state = store.uiState.value.copy(
                    visibleChannels = listOf(first, favorite),
                    favoriteChannelIds = setOf(favorite.channelId), lastChannelId = first.channelId,
                    enabledModules = allModules.copy(plex = false, jellyfin = false),
                )
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            Box(Modifier.size(380.dp, 700.dp)) {
                                WatchNowHomeScreen(state, store, remember { FocusRequester() })
                            }
                        }
                    }
                }
                waitForIdle()
                assertTrue(engine.openedChannelIds.isEmpty())
                onNodeWithText("Watch live").assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 5_000) { favorite.channelId in engine.openedChannelIds }
                assertEquals(listOf(favorite.channelId), engine.openedChannelIds.toList())
            }
        }
    }

    @Test
    fun watchlistFiltersLockedPlexHomeParentalRatingsAdultDisabledModulesAndCrossUserItems() {
        val allowedPlex = VodWatchlistItem(
            profileId = "p1",
            itemKey = "plex_movie:1",
            itemKind = "plex_movie",
            itemId = "1",
            sourceId = "plex",
            title = "Family Adventure",
            serverIdentity = "srv-a",
            userIdentity = "user-1",
            contentRating = "PG",
            categoryName = "Family",
        )
        val otherUserPlex = allowedPlex.copy(
            itemKey = "plex_movie:2",
            itemId = "2",
            title = "Other User Movie",
            userIdentity = "user-2",
        )
        val otherServerPlex = allowedPlex.copy(
            itemKey = "plex_movie:3",
            itemId = "3",
            title = "Other Server Movie",
            serverIdentity = "srv-b",
        )
        val ratedRPlex = allowedPlex.copy(
            itemKey = "plex_movie:4",
            itemId = "4",
            title = "Mature Thriller",
            contentRating = "R",
        )
        val unratedJellyfin = VodWatchlistItem(
            profileId = "p1",
            itemKey = "jellyfin_movie:5",
            itemKind = "jellyfin_movie",
            itemId = "5",
            sourceId = "jellyfin",
            title = "Unrated Indie",
            contentRating = "",
            categoryName = "Drama",
        )
        val adultIptv = VodWatchlistItem(
            profileId = "p1",
            itemKey = "iptv_movie:6",
            itemKind = "iptv_movie",
            itemId = "6",
            sourceId = "src-1",
            title = "Adult Late Night XXX",
            categoryName = "XXX Adult",
        )
        val otherProfileItem = allowedPlex.copy(
            profileId = "p2",
            itemKey = "plex_movie:7",
            itemId = "7",
            title = "Other Profile Movie",
        )
        val profile = UserProfileEntity(id = "p1", name = "Viewer")
        val baseState = MainUiState(
            activeProfile = profile,
            enabledModules = allModules,
            modulesConfigured = true,
            plex = PlexUiState(
                isConfigured = true,
                serverMachineId = "srv-a",
                activeHomeUserUuid = "user-1",
                homeSessionLocked = false,
            ),
            vodWatchlist = listOf(
                allowedPlex,
                otherUserPlex,
                otherServerPlex,
                ratedRPlex,
                unratedJellyfin,
                adultIptv,
                otherProfileItem,
            ),
        )

        // Unrestricted adult: filters out cross-user, cross-server, and cross-profile items.
        val unrestrictedIds = HomeVodAccessPolicy.filterWatchlist(
            state = baseState,
            showPlex = true,
            showJellyfin = true,
        ).map { it.itemId }
        assertEquals(listOf("1", "4", "5", "6"), unrestrictedIds)

        // Plex Home session locked: drops ALL Plex items while leaving non-Plex items intact.
        val lockedPlexIds = HomeVodAccessPolicy.filterWatchlist(
            state = baseState.copy(plex = baseState.plex.copy(homeSessionLocked = true)),
            showPlex = false,
            showJellyfin = true,
        ).map { it.itemId }
        assertEquals(listOf("5", "6"), lockedPlexIds)

        // Parental controls with PG ceiling + blockAdult: drops R, unrated, and XXX Adult.
        val parentalState = baseState.copy(
            parent = ParentRules(
                enabled = true,
                unlocked = false,
                blockAdult = true,
                maxRating = "PG",
            ),
        )
        val parentalIds = HomeVodAccessPolicy.filterWatchlist(
            state = parentalState,
            showPlex = true,
            showJellyfin = true,
        ).map { it.itemId }
        assertEquals(listOf("1"), parentalIds)

        // lockReplays active: empties the entire Watchlist shelf.
        assertTrue(
            HomeVodAccessPolicy.filterWatchlist(
                state = parentalState.copy(parent = parentalState.parent.copy(lockReplays = true)),
                showPlex = true,
                showJellyfin = true,
            ).isEmpty(),
        )

        // Disabled IPTV VOD module hides iptv_movie entries.
        val noIptvVodIds = HomeVodAccessPolicy.filterWatchlist(
            state = baseState.copy(enabledModules = allModules.copy(iptvVod = false)),
            showPlex = true,
            showJellyfin = true,
        ).map { it.itemId }
        assertEquals(listOf("1", "4", "5"), noIptvVodIds)
    }

    @Test
    fun localProgressFiltersDisabledModulesLockedPlexParentalChannelsAndCanPromote() {
        val allowedChannel = ChannelEntity(
            channelId = "ch-kids",
            sourceId = "src-1",
            streamRef = "https://example.invalid/kids.m3u8",
            title = "Kids Cartoons",
            bucket = "Kids",
        )
        val blockedChannel = ChannelEntity(
            channelId = "ch-adult",
            sourceId = "src-1",
            streamRef = "https://example.invalid/adult.m3u8",
            title = "Late Night XXX",
            bucket = "Adult",
        )
        val plexProgress = PlaybackProgressEntity(
            itemKey = "plex:10",
            itemType = "plex",
            itemId = "10",
            title = "Plex Episode",
            positionMs = 30_000L,
            durationMs = 600_000L,
            updatedAtEpochMs = 100L,
            profileId = "p1",
        )
        val dvrProgress = PlaybackProgressEntity(
            itemKey = "recording:11",
            itemType = "recording",
            itemId = "11",
            title = "Morning News Rec",
            channelId = "ch-kids",
            positionMs = 45_000L,
            durationMs = 600_000L,
            updatedAtEpochMs = 200L,
            profileId = "p1",
        )
        val adultChannelProgress = PlaybackProgressEntity(
            itemKey = "recording:12",
            itemType = "recording",
            itemId = "12",
            title = "Blocked Channel Rec",
            channelId = "ch-adult",
            positionMs = 45_000L,
            durationMs = 600_000L,
            updatedAtEpochMs = 300L,
            profileId = "p1",
        )
        val unknownChannelProgress = PlaybackProgressEntity(
            itemKey = "recording:13",
            itemType = "recording",
            itemId = "13",
            title = "Missing Channel Rec",
            channelId = "ch-deleted",
            positionMs = 45_000L,
            durationMs = 600_000L,
            updatedAtEpochMs = 400L,
            profileId = "p1",
        )
        val baseState = MainUiState(
            activeProfile = UserProfileEntity(id = "p1", name = "Kids", isKidsProfile = true),
            enabledModules = allModules,
            modulesConfigured = true,
            visibleChannels = listOf(allowedChannel, blockedChannel),
            plex = PlexUiState(isConfigured = true, homeSessionLocked = true),
            parent = ParentRules(enabled = true, unlocked = false, blockAdult = true),
            continueWatching = listOf(plexProgress, dvrProgress, adultChannelProgress, unknownChannelProgress),
        )

        val filtered = HomeVodAccessPolicy.filterLocalProgress(
            state = baseState,
            showIptv = true,
            showPlex = false,
            showJellyfin = true,
            canPromote = { it.itemId != "blocked-by-store" },
        )
        assertEquals(listOf("11"), filtered.map { it.itemId })

        // Disabling DVR hides recording progress.
        val noDvr = HomeVodAccessPolicy.filterLocalProgress(
            state = baseState.copy(enabledModules = allModules.copy(dvrRecordings = false)),
            showIptv = true,
            showPlex = false,
            showJellyfin = true,
            canPromote = { true },
        )
        assertTrue(noDvr.isEmpty())
    }

    @Test
    fun l147_l148_localProgressRetainsVodReplayWhenIptvLiveOffAndKeepsJellyfinCatchupDownloadsWhenPlexOff() {
        val vodProgress = PlaybackProgressEntity(
            itemKey = "iptv_vod:m1",
            itemType = "iptv_vod",
            itemId = "m1",
            title = "VOD Movie",
            positionMs = 25_000L,
            durationMs = 5_000_000L,
            updatedAtEpochMs = 600L,
            profileId = "p1",
        )
        val replayProgress = PlaybackProgressEntity(
            itemKey = "replay:r1",
            itemType = "replay",
            itemId = "r1",
            title = "Sports Replay",
            positionMs = 30_000L,
            durationMs = 3_600_000L,
            updatedAtEpochMs = 500L,
            profileId = "p1",
        )
        val jfOfflineProgress = PlaybackProgressEntity(
            itemKey = "offline_vod:dl-jf",
            itemType = "offline_vod",
            itemId = "dl-jf",
            title = "Offline JF Film",
            positionMs = 40_000L,
            durationMs = 4_000_000L,
            updatedAtEpochMs = 400L,
            profileId = "p1",
        )
        val catchupOfflineProgress = PlaybackProgressEntity(
            itemKey = "offline_vod:dl-cu",
            itemType = "offline_vod",
            itemId = "dl-cu",
            title = "Offline Catchup Show",
            positionMs = 50_000L,
            durationMs = 1_800_000L,
            updatedAtEpochMs = 300L,
            profileId = "p1",
        )
        val plexOfflineProgress = PlaybackProgressEntity(
            itemKey = "offline_vod:dl-plex",
            itemType = "offline_vod",
            itemId = "dl-plex",
            title = "Offline Plex Film",
            positionMs = 60_000L,
            durationMs = 5_000_000L,
            updatedAtEpochMs = 200L,
            profileId = "p1",
        )
        val liveCatchupFallbackProgress = PlaybackProgressEntity(
            itemKey = "catchup:c1",
            itemType = "catchup",
            itemId = "c1",
            title = "Live Channel Catchup",
            positionMs = 10_000L,
            durationMs = 1_800_000L,
            updatedAtEpochMs = 100L,
            profileId = "p1",
        )
        val state = MainUiState(
            activeProfile = UserProfileEntity(id = "p1", name = "Viewer"),
            enabledModules = allModules.copy(iptvLive = false, plex = false, iptvVod = true, jellyfin = true, sportsHub = true),
            modulesConfigured = true,
            iptvVodEnabled = true,
            vodDownloads = listOf(
                VodDownloadEntity(
                    downloadId = "dl-jf",
                    profileId = "p1",
                    sourceId = "jellyfin",
                    itemKind = "jellyfin_movie",
                    itemId = "jf-1",
                    title = "Offline JF Film",
                    streamRef = "https://jf.example.invalid/1",
                    localPath = "/tmp/jf.mkv",
                    status = VodDownloadEntity.STATUS_COMPLETED,
                ),
                VodDownloadEntity(
                    downloadId = "dl-cu",
                    profileId = "p1",
                    sourceId = "src-1",
                    itemKind = "catchup",
                    itemId = "cu-1",
                    title = "Offline Catchup Show",
                    streamRef = "https://iptv.example.invalid/cu.ts",
                    localPath = "/tmp/cu.ts",
                    status = VodDownloadEntity.STATUS_COMPLETED,
                ),
                VodDownloadEntity(
                    downloadId = "dl-plex",
                    profileId = "p1",
                    sourceId = "plex",
                    itemKind = "plex_movie",
                    itemId = "px-1",
                    title = "Offline Plex Film",
                    streamRef = "https://plex.example.invalid/1",
                    localPath = "/tmp/px.mkv",
                    status = VodDownloadEntity.STATUS_COMPLETED,
                ),
            ),
            continueWatching = listOf(
                vodProgress,
                replayProgress,
                jfOfflineProgress,
                catchupOfflineProgress,
                plexOfflineProgress,
                liveCatchupFallbackProgress,
            ),
        )

        val kept = HomeVodAccessPolicy.filterLocalProgress(
            state = state,
            showIptv = false,
            showPlex = false,
            showJellyfin = true,
            canPromote = { true },
        ).map { it.itemId }

        assertEquals(listOf("m1", "dl-jf", "dl-cu"), kept)
        assertFalse("Replay progress requires effectiveSports (iptvLive && sportsHub)", "r1" in kept)
        assertFalse("Plex offline download must remain hidden when plex=false", "dl-plex" in kept)
        assertFalse("Live-only channel progress must remain hidden when iptvLive=false", "c1" in kept)

        val sportsEnabledState = state.copy(
            enabledModules = allModules.copy(iptvLive = true, plex = false, iptvVod = false, jellyfin = true, sportsHub = true),
            iptvVodEnabled = false,
        )
        val keptWithSports = HomeVodAccessPolicy.filterLocalProgress(
            state = sportsEnabledState,
            showIptv = true,
            showPlex = false,
            showJellyfin = true,
            canPromote = { true },
        ).map { it.itemId }

        assertEquals(listOf("r1", "dl-jf", "dl-cu", "c1"), keptWithSports)
        assertFalse("IPTV VOD item must be hidden when iptvVod=false", "m1" in keptWithSports)
        assertFalse("Plex offline download must remain hidden when plex=false", "dl-plex" in keptWithSports)
    }

    @Test
    fun watchNowHomeScreenHidesLockedPlexWatchlistAndGatedOnDemandAction() {
        val ch = ChannelEntity(
            channelId = "ch-home-1",
            sourceId = "src-home",
            streamRef = "https://example.invalid/live/home.m3u8",
            title = "Home Live Channel",
            visibility = "visible",
        )
        withTestDialbirdStore(channels = listOf(ch), sourceId = "src-home") { store, _ ->
            runComposeUiTest {
                val lockedPlexState = store.uiState.value.copy(
                    enabledModules = allModules.copy(iptvVod = false, jellyfin = false, plex = true),
                    modulesConfigured = true,
                    plex = PlexUiState(
                        isConfigured = true,
                        serverMachineId = "srv-1",
                        activeHomeUserUuid = "u-1",
                        homeSessionLocked = true,
                    ),
                    vodWatchlist = listOf(
                        VodWatchlistItem(
                            profileId = store.uiState.value.activeProfile.id,
                            itemKey = "plex_movie:99",
                            itemKind = "plex_movie",
                            itemId = "99",
                            sourceId = "plex",
                            title = "Secret Locked Plex Movie",
                            serverIdentity = "srv-1",
                            userIdentity = "u-1",
                        ),
                    ),
                )
                setContent {
                    val entryFocus = remember { FocusRequester() }
                    val bridge = remember { object : PlatformUiBridge {} }
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDialbirdPlatformUi provides bridge,
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                WatchNowHomeScreen(
                                    state = lockedPlexState,
                                    viewModel = store,
                                    entryFocus = entryFocus,
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                onAllNodesWithText("Home Live Channel", substring = true)[0].assertIsDisplayed()
                assertEquals(
                    "Locked Plex Home watchlist item must not render on Watch Now Home",
                    0,
                    onAllNodesWithText("Secret Locked Plex Movie", substring = true).fetchSemanticsNodes().size,
                )
            }
        }
    }
}
