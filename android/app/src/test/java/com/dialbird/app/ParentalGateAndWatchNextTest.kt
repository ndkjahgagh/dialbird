package com.dialbird.app

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.TeamCompetitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParentalGateAndWatchNextTest {

    private val allowedChannel = ChannelEntity(
        channelId = "ch_news",
        sourceId = "src_1",
        title = "World News",
        bucket = "US News",
        canonicalKey = "world_news",
        streamRef = "https://iptv.example.com/news",
    )

    private val blockedGroupChannel = ChannelEntity(
        channelId = "ch_late",
        sourceId = "src_1",
        title = "Late Night",
        bucket = "Late Night",
        canonicalKey = "late_night",
        streamRef = "https://iptv.example.com/late",
    )

    private val blockedFeedChannel = ChannelEntity(
        channelId = "ch_feed_alt",
        sourceId = "src_2",
        title = "Blocked Feed Alt",
        bucket = "US Sports",
        canonicalKey = "restricted_feed_key",
        streamRef = "https://iptv.example.com/alt",
    )

    private val lockedRules = ParentRules(
        enabled = true,
        unlocked = false,
        channels = setOf("feed:restricted_feed_key"),
        groups = setOf("Late Night"),
        lockReplays = true,
    )

    @Test
    fun externalLauncher_alwaysForcesLockedEvaluationWhenParentalEnabled() {
        val unlockedInApp = lockedRules.copy(unlocked = true)
        assertFalse(unlockedInApp.restricted)
        val launcherRules = ParentalGate.forExternalLauncher(unlockedInApp)
        assertTrue(launcherRules.restricted)
        assertFalse(ParentalGate.allowsChannel(blockedGroupChannel, launcherRules))
        assertTrue(ParentalGate.allowsChannel(allowedChannel, launcherRules))
    }

    @Test
    fun allowsChannelIdAndRecording_failClosedOnUnresolvableIdsWhenRestricted() {
        val chMap = listOf(allowedChannel, blockedGroupChannel, blockedFeedChannel).associateBy { it.channelId }
        assertTrue(ParentalGate.allowsChannelId("ch_news", chMap, lockedRules))
        assertFalse(ParentalGate.allowsChannelId("ch_late", chMap, lockedRules))
        assertFalse(ParentalGate.allowsChannelId("ch_feed_alt", chMap, lockedRules))
        assertFalse(ParentalGate.allowsChannelId("deleted_channel", chMap, lockedRules))
        assertFalse(ParentalGate.allowsChannelId("", chMap, lockedRules))

        val unknownLocalRec = Recording(
            id = "rec_orphan",
            channelId = "deleted_ch",
            sourceId = "src_1",
            channelTitle = "Deleted",
            groupKey = "US News",
            feedKey = "",
            title = "Orphan Rec",
            startMs = 1L,
            endMs = 2L,
        )
        assertFalse(ParentalGate.allowsRecording(unknownLocalRec, chMap, lockedRules))

        val blockedNasRec = unknownLocalRec.copy(
            id = "rec_nas_blocked",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            groupKey = "Late Night",
        )
        assertFalse(ParentalGate.allowsRecording(blockedNasRec, chMap, lockedRules))

        val blankGroupNasRec = unknownLocalRec.copy(
            id = "rec_nas_blank",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            groupKey = "",
        )
        assertFalse(ParentalGate.allowsRecording(blankGroupNasRec, chMap, lockedRules))

        // Unmatched shared NAS recording (cannot be resolved to any local channel) MUST fail closed
        // under restricted parental controls (P0-02 / P0-15).
        val unmatchedNasRec = unknownLocalRec.copy(
            id = "rec_nas_unmatched",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            groupKey = "US News",
        )
        assertFalse(ParentalGate.allowsRecording(unmatchedNasRec, chMap, lockedRules))

        // Shared NAS recording matching an allowed local channel by feedKey/title is permitted.
        val allowedNasRec = unknownLocalRec.copy(
            id = "rec_nas_ok",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            channelTitle = allowedChannel.title,
            groupKey = allowedChannel.bucket,
            feedKey = allowedChannel.canonicalKey,
        )
        assertTrue(ParentalGate.allowsRecording(allowedNasRec, chMap, lockedRules))

        // Shared NAS recording matching a restricted feed channel must remain blocked even if groupKey looks safe.
        val spoofedGroupBlockedFeedNasRec = unknownLocalRec.copy(
            id = "rec_nas_blocked_feed",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            channelTitle = blockedFeedChannel.title,
            groupKey = "US News",
            feedKey = blockedFeedChannel.canonicalKey,
        )
        assertFalse(ParentalGate.allowsRecording(spoofedGroupBlockedFeedNasRec, chMap, lockedRules))
    }

    @Test
    fun filterContinueWatchingAndLiveGames_enforcesReplayCatchupRecordingAndFeedLocks() {
        val allChannels = listOf(allowedChannel, blockedGroupChannel, blockedFeedChannel)
        val okRec = Recording(
            id = "rec_ok",
            channelId = allowedChannel.channelId,
            sourceId = "src_1",
            channelTitle = allowedChannel.title,
            groupKey = allowedChannel.bucket,
            feedKey = allowedChannel.canonicalKey,
            title = "Morning News",
            startMs = 1L,
            endMs = 2L,
        )
        val blockedRec = okRec.copy(
            id = "rec_bad",
            channelId = blockedGroupChannel.channelId,
            groupKey = blockedGroupChannel.bucket,
            feedKey = blockedGroupChannel.canonicalKey,
        )
        val progress = listOf(
            PlaybackProgressEntity("replay:r1", "replay", "r1", "Locked Replay", null, 10_000L, 60_000L, 100L),
            PlaybackProgressEntity("catchup:c1", "catchup", "c1", "Unresolved Catchup", null, 10_000L, 60_000L, 100L),
            PlaybackProgressEntity("catchup:c2", "catchup", "c2", "Blocked Catchup", blockedGroupChannel.channelId, 10_000L, 60_000L, 100L),
            PlaybackProgressEntity("recording:rec_ok", "recording", "rec_ok", "Morning News", allowedChannel.channelId, 10_000L, 60_000L, 100L),
            PlaybackProgressEntity("recording:rec_bad", "recording", "rec_bad", "Late Show", blockedGroupChannel.channelId, 10_000L, 60_000L, 100L),
        )

        val filtered = ParentalGate.filterContinueWatching(
            items = progress,
            rules = lockedRules,
            recordings = listOf(okRec, blockedRec),
            allEnabledChannels = allChannels,
        )
        assertEquals(listOf("recording:rec_ok"), filtered.map { it.itemKey })

        val okGame = GameEventItem(
            gameId = "g_ok",
            league = "nba",
            leagueLabel = "NBA",
            title = "Game OK",
            startTs = 100L,
            isLive = true,
            homeTeam = TeamCompetitor("1", "A", "A", "A", "A", "A"),
            awayTeam = TeamCompetitor("2", "B", "B", "B", "B", "B"),
            primaryChannelId = allowedChannel.channelId,
        )
        val blockedGame = okGame.copy(gameId = "g_bad", primaryChannelId = blockedFeedChannel.channelId)
        val missingGame = okGame.copy(gameId = "g_missing", primaryChannelId = "unknown_ch")
        val filteredGames = ParentalGate.filterLiveGames(
            games = listOf(okGame, blockedGame, missingGame),
            channelsById = allChannels.associateBy { it.channelId },
            rules = lockedRules,
        )
        assertEquals(listOf("g_ok"), filteredGames.map { it.gameId })
    }

    @Test
    fun customGroupParentalBlock_blocksChannelRecordingContinueWatchingAndLiveGames() {
        val customGroupPrefs = mapOf(
            allowedChannel.channelId to com.dialbird.app.data.db.ChannelPrefEntity(
                channelId = allowedChannel.channelId,
                customGroup = "Late Night",
            )
        )
        val chMap = mapOf(allowedChannel.channelId to allowedChannel)
        assertFalse(ParentalGate.allowsChannel(allowedChannel, lockedRules, customGroup = "Late Night"))
        assertFalse(ParentalGate.allowsChannelId(allowedChannel.channelId, chMap, lockedRules, customGroupPrefs))

        val rec = Recording(
            id = "rec_custom_blocked",
            channelId = allowedChannel.channelId,
            sourceId = "src_1",
            channelTitle = allowedChannel.title,
            groupKey = allowedChannel.bucket, // original unblocked bucket
            feedKey = allowedChannel.canonicalKey,
            title = "Reassigned Show",
            startMs = 1L,
            endMs = 2L,
        )
        assertFalse(ParentalGate.allowsRecording(rec, chMap, lockedRules, customGroupPrefs))

        val progress = listOf(
            PlaybackProgressEntity("recording:rec_custom_blocked", "recording", "rec_custom_blocked", "Reassigned Show", allowedChannel.channelId, 10_000L, 60_000L, 100L),
        )
        assertTrue(
            ParentalGate.filterContinueWatching(
                items = progress,
                rules = lockedRules,
                recordings = listOf(rec),
                allEnabledChannels = listOf(allowedChannel),
                channelPrefs = customGroupPrefs,
            ).isEmpty()
        )

        val game = GameEventItem(
            gameId = "g_custom_blocked",
            league = "nba",
            leagueLabel = "NBA",
            title = "Late Game",
            startTs = 100L,
            isLive = true,
            homeTeam = TeamCompetitor("1", "A", "A", "A", "A", "A"),
            awayTeam = TeamCompetitor("2", "B", "B", "B", "B", "B"),
            primaryChannelId = allowedChannel.channelId,
        )
        assertTrue(
            ParentalGate.filterLiveGames(
                games = listOf(game),
                channelsById = chMap,
                rules = lockedRules,
                channelPrefs = customGroupPrefs,
            ).isEmpty()
        )
    }
}
