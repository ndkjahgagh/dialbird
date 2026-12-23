package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Rating checks on automatic channel changes, and watch progress around failed opens and the end of a title. */
class PlaybackRatingAndResumeTest {

    private val vodSource = PlaylistSourceEntity(
        id = "src-vod",
        name = "Xtream VOD",
        sourceType = SourceType.XTREAM.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        enabled = true,
    )

    private fun movie(id: String, sourceId: String = vodSource.id) = VodCatalogItem(
        id = id,
        sourceId = sourceId,
        kind = VodKind.MOVIE,
        title = "Movie $id",
        categoryId = "cat-1",
        categoryName = "Sci-Fi",
        streamRef = "42",
        containerExt = "mp4",
    )

    private fun seedVod(store: DialbirdStore, engine: StoreTestPlaybackEngine, secrets: InMemorySecretStore) {
        engine.autoEmitReadyOnOpen = true
        secrets.setSecrets(
            vodSource.id,
            SourceSecrets(xtreamBaseUrl = "https://vod.example.com", xtreamUsername = "u", xtreamPassword = "p"),
        )
        store.uiStateAccess.update {
            it.copy(
                enabledModules = EnabledAppModules(iptvLive = true, iptvVod = true),
                iptvVodEnabled = true,
                sources = listOf(vodSource),
            )
        }
    }

    private suspend fun openMovie(store: DialbirdStore, engine: StoreTestPlaybackEngine, item: VodCatalogItem) {
        store.openIptvVodPlayback(item)
        assertTrue(awaitCondition { engine.slots.value[0]?.channelId == item.id && !store.singlePlayback.slot0AwaitingOpen })
        engine.seedSlotState(engine.slots.value.getValue(0).copy(isSeekable = true))
    }

    private suspend fun progress(db: DialbirdDatabase, itemId: String): PlaybackProgressEntity? =
        db.playbackProgressDao().getByKey(PlaybackProgressEntity.buildKey("iptv_vod", itemId))

    private fun savedRow(itemId: String, positionMs: Long) = PlaybackProgressEntity(
        itemKey = PlaybackProgressEntity.buildKey("iptv_vod", itemId),
        itemType = "iptv_vod",
        itemId = itemId,
        title = "Movie $itemId",
        channelId = null,
        positionMs = positionMs,
        durationMs = 3_600_000L,
        updatedAtEpochMs = 1L,
    )

    @Test
    fun unresolvableItemStopsThePreviousOneAndKeepsItsOwnProgress() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        seedVod(store, engine, secrets)
        db.playbackProgressDao().upsert(savedRow("b", 100_000L))
        openMovie(store, engine, movie("a"))
        engine.slotPositions[0] = 600_000L
        engine.slotDurations[0] = 3_600_000L

        store.openIptvVodPlayback(movie("b", sourceId = "missing"))

        assertEquals(PlaybackErrorCode.UNAVAILABLE, store.uiState.value.singlePlayer.errorCode)
        assertEquals(SlotPlaybackStatus.IDLE, engine.slots.value.getValue(0).status)
        store.closeSinglePlayer()
        assertTrue(awaitCondition { progress(db, "a")?.positionMs == 600_000L })
        delay(200L)
        assertEquals(100_000L, progress(db, "b")?.positionMs)
    }

    @Test
    fun savedProgressCarriesTheRatingAndTheAdultFlag() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        seedVod(store, engine, secrets)
        for ((item, expected) in listOf(movie("a").copy(rating = "R") to "R", movie("b").copy(isAdult = true) to "ADULT")) {
            openMovie(store, engine, item)
            engine.slotPositions[0] = 600_000L
            engine.slotDurations[0] = 3_600_000L
            store.closeSinglePlayer()
            assertTrue(awaitCondition { progress(db, item.id)?.positionMs == 600_000L })
            assertEquals(expected, progress(db, item.id)?.contentRating)
        }
    }

    @Test
    fun finishedItemIsNotSavedAgainWhenThePlayerCloses() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        seedVod(store, engine, secrets)
        openMovie(store, engine, movie("a"))
        db.playbackProgressDao().upsert(savedRow("a", 100_000L))
        engine.slotPositions[0] = 3_595_000L

        engine.emitStreamEnded(0)
        assertTrue(awaitCondition { progress(db, "a") == null })
        store.closeSinglePlayer()
        delay(200L)
        assertNull(progress(db, "a"))
    }

    @Test
    fun rewindAfterTheEndReopensAtTheChosenPositionAndSavesProgressAgain() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        seedVod(store, engine, secrets)
        openMovie(store, engine, movie("a"))
        engine.slotPositions[0] = 3_595_000L
        engine.emitStreamEnded(0)
        assertTrue(awaitCondition { store.uiState.value.singlePlayer.isPaused })

        store.seekRelativeSinglePlayer(-30_000L)
        // Some engines unload the file at its end and keep reporting the end position after a seek.
        engine.slotPositions[0] = 3_595_000L
        store.seekRelativeSinglePlayer(-30_000L)
        engine.slotPositions[0] = 3_595_000L
        assertEquals(listOf(3_565_000L, 3_535_000L), engine.seekCalls.map { it.second })

        store.resumeSinglePlayerIfPaused()
        assertTrue(awaitCondition { engine.openCalls.size == 2 && store.singlePlayback.soughtAfterEndMs == null })
        assertEquals(3_535_000L, engine.openCalls.last().config.startPositionMs)
        store.closeSinglePlayer()
        assertTrue(awaitCondition { progress(db, "a")?.positionMs == 3_535_000L })
    }

    @Test
    fun secondEndAfterARewindStartsUpNextAgain() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        val ep1 = VodEpisodeItem(id = "ep-1", seasonNumber = 1, episodeNumber = 1, title = "Pilot", streamRef = "http://example.com/e1.mp4")
        val ep2 = VodEpisodeItem(id = "ep-2", seasonNumber = 1, episodeNumber = 2, title = "Second", streamRef = "http://example.com/e2.mp4")
        val series = VodCatalogItem(id = "ser-1", sourceId = "src-vod", kind = VodKind.SERIES, title = "Show", categoryId = "1", categoryName = "Drama")
        store.activeTarget = ActivePlaybackTarget.IptvVodItem(item = series, episode = ep1, nextEpisode = ep2, episodeQueue = listOf(ep1, ep2))
        engine.seedSlotState(
            PlayerSlotState(
                slotId = 0, channelId = ep1.id, isLive = false, status = SlotPlaybackStatus.READY,
                playWhenReady = true, isPlaying = true, isSeekable = true, hasMediaItem = true, prepGen = 1L,
            ),
        )
        engine.slotPositions[0] = 60_000L
        engine.ownsCapacityLeaseFlag = true
        store.uiStateAccess.update {
            it.copy(
                autoPlayNextEpisode = true,
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true,
                    activeChannelId = ep1.id,
                    activeSourceId = "src-vod",
                    isLiveStream = false,
                    title = "Pilot",
                    hasNextEpisode = true,
                    nextEpisodeTitle = "Second",
                ),
            )
        }
        engine.emitStreamEnded(0)
        assertTrue(awaitCondition { store.uiState.value.singlePlayer.upNextCountdownSec > 0 })

        store.seekRelativeSinglePlayer(-30_000L)
        assertEquals(0, store.uiState.value.singlePlayer.upNextCountdownSec)
        // This engine seeks within the finished file, so Play continues the same prepared stream.
        engine.emitStatus(0, SlotPlaybackStatus.READY, isPlaying = false)
        store.resumeSinglePlayerIfPaused()
        assertTrue(engine.slots.value.getValue(0).playWhenReady)
        assertTrue(engine.openCalls.isEmpty())
        engine.slotPositions[0] = 60_000L
        engine.emitStreamEnded(0)
        assertTrue(awaitCondition { store.uiState.value.singlePlayer.upNextCountdownSec > 0 })
    }

    private fun live(id: String) = ChannelEntity(
        channelId = id,
        sourceId = "s1",
        title = "Channel $id",
        bucket = "News",
        tvgIdLower = id,
        streamRef = "https://example.invalid/$id.m3u8",
    )

    /** Channels c1 to c4 for a TV-G profile, with a TV-MA programme now airing on each of [overLimit]. */
    private suspend fun seedLive(
        store: DialbirdStore,
        db: DialbirdDatabase,
        engine: StoreTestPlaybackEngine,
        platform: ControllableStorePlatformHost,
        overLimit: Set<String>,
        prefs: Map<String, ChannelPrefEntity> = emptyMap(),
    ): List<ChannelEntity> {
        engine.autoEmitReadyOnOpen = true
        val channels = listOf("c1", "c2", "c3", "c4").map(::live)
        val source = PlaylistSourceEntity(
            id = "s1",
            name = "Source s1",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            enabled = true,
        )
        // Guide queries return programmes of enabled sources in the database only.
        db.playlistSourceDao().upsert(source)
        val nowSec = platform.nowMs / 1000L
        db.epgProgramDao().insertBatch(
            channels.map { ch ->
                EpgProgramEntity(
                    sourceId = "s1",
                    tvgIdLower = ch.tvgIdLower,
                    startEpochSec = nowSec - 600L,
                    endEpochSec = nowSec + 3_600L,
                    title = "Show ${ch.channelId}",
                    contentRating = if (ch.channelId in overLimit) "TV-MA" else "TV-G",
                )
            },
        )
        store.catalogProjection.rawEnabledChannelsById = channels.associateBy { it.channelId }
        store.catalogProjection.enabledChannelsById = channels.associateBy { it.channelId }
        store.uiStateAccess.update {
            it.copy(
                sources = listOf(source),
                allEnabledChannels = channels,
                visibleChannels = channels,
                channelPrefs = prefs,
                parent = ParentRules(enabled = true, unlocked = false, maxRating = "TV-G"),
            )
        }
        return channels
    }

    private suspend fun awaitPlaying(store: DialbirdStore, engine: StoreTestPlaybackEngine, channelId: String) {
        assertTrue(
            awaitCondition {
                store.uiState.value.singlePlayer.activeChannelId == channelId && engine.slots.value[0]?.channelId == channelId
            },
        )
    }

    @Test
    fun backupFeedShowingAnOverLimitProgrammeIsSkipped() = runIsolatedStoreTest { store, db, engine, _, _, platform ->
        val backups = ChannelPrefEntity(channelId = "c1", backupChannelId = "c2", backupChannelIdsJson = "[\"c3\"]")
        val channels = seedLive(store, db, engine, platform, overLimit = setOf("c2"), prefs = mapOf("c1" to backups))
        store.openChannelInSinglePlayer(channels[0])
        awaitPlaying(store, engine, "c1")

        store.tryNextBackupFeed()

        awaitPlaying(store, engine, "c3")
        assertEquals(listOf("c1", "c3"), engine.openCalls.map { it.config.channelId })
    }

    @Test
    fun playbackStaysOnTheChannelWhenEveryBackupFeedIsOverTheLimit() = runIsolatedStoreTest { store, db, engine, _, _, platform ->
        val backups = ChannelPrefEntity(channelId = "c1", backupChannelId = "c2")
        val channels = seedLive(store, db, engine, platform, overLimit = setOf("c2"), prefs = mapOf("c1" to backups))
        store.openChannelInSinglePlayer(channels[0])
        awaitPlaying(store, engine, "c1")

        store.tryNextBackupFeed()

        assertTrue(awaitCondition { "c2" in store.singlePlayback.singleSessionTriedChannelIds })
        delay(200L)
        assertEquals("c1", store.uiState.value.singlePlayer.activeChannelId)
        assertEquals(listOf("c1"), engine.openCalls.map { it.config.channelId })
    }

    @Test
    fun refusedFastZapShowsTheChannelThatIsStillPlaying() = runIsolatedStoreTest { store, db, engine, _, _, platform ->
        val channels = seedLive(store, db, engine, platform, overLimit = setOf("c3"))
        store.openChannelInSinglePlayer(channels[0])
        awaitPlaying(store, engine, "c1")
        store.zapChannel(1)
        awaitPlaying(store, engine, "c2")
        val playingTitle = store.uiState.value.singlePlayer.title
        val opens = engine.openCalls.size

        platform.elapsedMs += 80L
        store.zapChannel(1)
        assertNotNull(store.singlePlayback.pendingZapChannelId)
        assertTrue(store.uiState.value.singlePlayer.title != playingTitle)

        assertTrue(awaitCondition { store.uiState.value.activeSection == NavSection.SETTINGS })
        val player = store.uiState.value.singlePlayer
        assertEquals("c2", player.activeChannelId)
        assertEquals(playingTitle, player.title)
        assertEquals(false, player.isBuffering)
        assertEquals(opens, engine.openCalls.size)
    }
}
