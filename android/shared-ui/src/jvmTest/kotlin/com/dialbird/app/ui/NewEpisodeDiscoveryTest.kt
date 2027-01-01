package com.dialbird.app.ui

import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.plex.PlexHub
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NewEpisodeDiscoveryTest {
    private val prefs = InMemoryPreferencesStore()
    private val watched = PlexMediaItem(
        "1", "/1", type = "episode", title = "Pilot", grandparentRatingKey = "show",
        grandparentTitle = "Series", parentIndex = 1, index = 1, viewCount = 1,
        lastViewedAt = 10, librarySectionTitle = "Drama",
    )
    private val second = watched.copy(ratingKey = "2", index = 2, viewCount = 0, lastViewedAt = 0)
    private val third = second.copy(ratingKey = "3", index = 3, guid = "imdb://tt1234567")
    private fun state(vararg episodes: PlexMediaItem) = MainUiState(
        enabledModules = EnabledAppModules(iptvLive = false, sportsHub = false, dvrRecordings = false,
            iptvVod = true, plex = true, jellyfin = true),
        modulesConfigured = true,
        plex = PlexUiState(isConfigured = true, serverMachineId = "machine",
            hubs = listOf(PlexHub("recent", "Recent", items = episodes.toList()))),
    )

    @Test
    fun baselineReorderAndSpecialsAreSilentThenOneCardUntilPlayback() {
        fun scan(vararg items: PlexMediaItem) = NewEpisodeDiscovery.scan(state(*items), prefs)
        assertTrue(scan(watched, second).isEmpty())
        assertTrue(scan(second, watched, third.copy(parentIndex = 0)).isEmpty())
        assertTrue(scan(third.copy(grandparentRatingKey = "unrelated")).isEmpty())
        val actual = scan(third, third, second, watched).single()
        assertEquals(3, actual.number)
        assertEquals("Plex", actual.source)
        assertEquals(actual.key, scan(second, third).single().key)
        assertTrue(scan(third.copy(viewOffsetMs = 5000), third).isEmpty())
        assertTrue(scan(third).isEmpty())
    }

    @Test
    fun refreshOrOwnerChangeInvalidatesOldActionsAndStaleScanCannotSeedTheBaseline() {
        val old = state(watched)
        val inputs = episodeScope(old)
        assertNotEquals(inputs, episodeScope(old.copy(plex = old.plex.copy(sessionRevision = 1))))
        assertNotEquals(inputs, episodeScope(old.copy(jellyfin = old.jellyfin.copy(userId = "new"))))
        assertNotEquals(inputs, episodeScope(old.copy(catalogRevision = 1)))
        assertNotEquals(inputs, episodeScope(state(watched, second)))
        var reads = 0
        assertTrue(NewEpisodeDiscovery.scan(old, prefs) { ++reads == 1 }.isEmpty())
        assertTrue(NewEpisodeDiscovery.scan(state(watched, second), prefs).isEmpty())
    }

    @Test
    fun baselineAndEligibilityAreScopedToOwnerAndProvider() {
        NewEpisodeDiscovery.scan(state(watched), prefs)
        val updated = state(watched, third)
        val profile = UserProfileEntity(id = "other", name = "Other")
        assertTrue(NewEpisodeDiscovery.scan(updated.copy(activeProfile = profile), prefs).isEmpty())
        assertTrue(NewEpisodeDiscovery.scan(updated.copy(plex = updated.plex.copy(homeSessionLocked = true)), prefs).isEmpty())
        assertTrue(NewEpisodeDiscovery.scan(updated.copy(plex = updated.plex.copy(serverMachineId = "other")), prefs).isEmpty())
        val blocked = updated.activeProfile.copy(allowedGroupsJson = """["Other"]""")
        assertTrue(NewEpisodeDiscovery.scan(updated.copy(activeProfile = blocked), prefs).isEmpty())
        assertEquals(3, NewEpisodeDiscovery.scan(updated, prefs).single().number)
    }

    @Test
    fun nextUpAdvancingThroughOldEpisodesIsSilentButANewLibraryAdditionIsOffered() {
        val jf = JellyfinItem("first", "Pilot", "Episode", played = true, lastPlayedEpochMs = 50_000,
            seriesId = "jfSeries", seriesName = "Series", seasonNumber = 1, episodeNumber = 1)
        val session = JellyfinUiState(enabled = true, isConfigured = true, userId = "user", serverId = "server",
            resumeItems = listOf(jf))
        assertTrue(NewEpisodeDiscovery.scan(state().copy(jellyfin = session), prefs).isEmpty())
        fun next(number: Int, created: Long): List<HomeEpisode> {
            val episode = jf.copy(id = "episode$number", played = false, lastPlayedEpochMs = 0,
                episodeNumber = number, dateCreatedEpochMs = created)
            return NewEpisodeDiscovery.scan(state().copy(jellyfin = session.copy(
                resumeItems = emptyList(), nextUpItems = listOf(episode))), prefs)
        }
        assertTrue(next(2, 0L).isEmpty())
        assertTrue(next(3, 10_000L).isEmpty())
        assertEquals(4, next(4, System.currentTimeMillis() + 1_000).single().number)
    }

    @Test
    fun verifiedCopiesPreferRecentlyWatchedSourceWithoutMatchingOnTitle() {
        val jf = JellyfinItem("jf1", "Pilot", "Episode", played = true, lastPlayedEpochMs = 50_000,
            seriesId = "jfSeries", seriesName = "Series", seasonNumber = 1, episodeNumber = 1)
        val copy = jf.copy(id = "jf3", episodeNumber = 3, played = false, lastPlayedEpochMs = 0,
            providerIds = mapOf("imdb" to "tt1234567"))
        val session = JellyfinUiState(enabled = true, isConfigured = true, userId = "user", serverId = "server",
            resumeItems = listOf(jf))
        assertTrue(NewEpisodeDiscovery.scan(state(watched).copy(jellyfin = session), prefs).isEmpty())
        val updated = state(watched, third)
        val matching = updated.copy(jellyfin = session.copy(latestItems = listOf(copy)))
        assertEquals("Jellyfin", NewEpisodeDiscovery.scan(matching, prefs).single().source)
        val distinct = updated.copy(jellyfin = session.copy(latestItems = listOf(copy.copy(providerIds = emptyMap()))))
        assertEquals(2, NewEpisodeDiscovery.scan(distinct, prefs).size)
    }

    @Test
    fun cachedIptvEpisodesRequireCurrentProfileProgressAndEnabledSource() {
        val item = VodCatalogItem("id", "iptv", VodKind.SERIES, "Series", "c", "Drama")
        val first = VodEpisodeItem("ep1", 1, 1, "Pilot")
        val next = first.copy(id = "ep2", episodeNumber = 2)
        val key = PlaybackProgressEntity.buildKey("iptv_vod", first.id)
        val progress = PlaybackProgressEntity(key, "iptv_vod", first.id, first.title,
            positionMs = 10_000, durationMs = 20_000, updatedAtEpochMs = 1000)
        val source = PlaylistSourceEntity("iptv", "Home server", "M3U_PLAYLIST", "CURATED_PASSTHROUGH")
        val current = state().copy(iptvVodEnabled = true, sources = listOf(source), progressByKey = mapOf(key to progress))
        fun scan(owner: MainUiState, vararg episodes: VodEpisodeItem) = NewEpisodeDiscovery.scan(
            owner, prefs, listOf(VodDetailInfo(item, seasons = mapOf(1 to episodes.toList()))),
        )
        assertTrue(scan(current, first).isEmpty())
        assertTrue(scan(current.copy(sources = listOf(source.copy(enabled = false))), first, next).isEmpty())
        assertEquals("Home server", scan(current, first, next).single().source)
        val other = current.copy(activeProfile = UserProfileEntity(id = "another", name = "Another"))
        assertTrue(scan(other, first).isEmpty())
        assertTrue(scan(other, first, next).isEmpty())
    }
}
