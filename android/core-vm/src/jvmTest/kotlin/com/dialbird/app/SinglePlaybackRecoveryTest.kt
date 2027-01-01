package com.dialbird.app

import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.SavedTrackDescriptor
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SinglePlaybackRecoveryTest {

    private fun source(id: String, maxConnections: Int = 1) = PlaylistSourceEntity(
        id = id,
        name = id,
        sourceType = SourceType.XTREAM.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        maxConnections = maxConnections,
    )

    private fun channel(id: String, streamId: Int, sourceId: String = "s1") = ChannelEntity(
        channelId = id,
        sourceId = sourceId,
        streamRef = "xtream:live:$streamId.ts",
        title = "News $id",
        rawGroup = "News",
    )

    private suspend fun seed(
        store: DialbirdStore,
        db: DialbirdDatabase,
        secrets: InMemorySecretStore,
        channels: List<ChannelEntity>,
        mirrors: List<String> = emptyList(),
        maxConnections: Int = 1,
    ) {
        channels.map { it.sourceId }.distinct().forEach { id ->
            db.playlistSourceDao().upsert(source(id, maxConnections))
            secrets.setSecrets(
                id,
                SourceSecrets(
                    xtreamBaseUrl = "https://$id.example.com",
                    xtreamUsername = "viewer-$id",
                    xtreamPassword = "p",
                    xtreamFallbackBaseUrls = mirrors,
                ),
            )
        }
        db.channelDao().insertBatch(channels)
        store.catalogProjection.reloadCatalogFromDb(force = true)
        assertTrue(awaitCondition { store.uiState.value.visibleChannels.size == channels.size })
    }

    private suspend fun tune(store: DialbirdStore, engine: StoreTestPlaybackEngine, channel: ChannelEntity) {
        val opens = engine.openCalls.size
        store.openChannelInSinglePlayer(channel)
        assertTrue(awaitCondition { engine.openCalls.size > opens && engine.slots.value[0]?.channelId == channel.channelId })
    }

    private fun DialbirdStore.fail(event: SlotErrorEvent) = singlePlayback.handleSlotPlayerError(0, event)

    @Test
    fun retryLimitsResetOnlyAfterUninterruptedPlayback() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        val playback = store.singlePlayback
        playback.sustainedPlayResetMs = 300L
        tune(store, engine, news)
        playback.singleSessionTriedChannelIds.add("tried")
        playback.backgroundLiveAudioReloadCount = 2

        engine.emitFirstFrame()
        delay(100L)
        store.fail(SlotErrorEvent(httpStatusCode = 500))
        delay(350L)
        assertTrue("tried" in playback.singleSessionTriedChannelIds)
        assertEquals(2, playback.backgroundLiveAudioReloadCount)
        assertTrue(awaitCondition { engine.slots.value[0]?.status == SlotPlaybackStatus.IDLE })

        engine.emitFirstFrame { it.copy(playWhenReady = true) }
        delay(150L)
        engine.emitStatus(0, SlotPlaybackStatus.BUFFERING)
        delay(50L)
        engine.emitStatus(0, SlotPlaybackStatus.READY)
        delay(200L)
        assertTrue("tried" in playback.singleSessionTriedChannelIds)

        assertTrue(awaitCondition { "tried" !in playback.singleSessionTriedChannelIds })
        assertEquals(0, playback.backgroundLiveAudioReloadCount)
    }

    @Test
    fun pausedTimeDoesNotCountTowardsResettingRetryLimits() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        val playback = store.singlePlayback
        playback.sustainedPlayResetMs = 400L
        tune(store, engine, news)
        playback.singleSessionTriedChannelIds.add("tried")

        engine.emitFirstFrame()
        delay(50L)
        engine.acquireSlot(0).pause()
        delay(600L)
        assertTrue("tried" in playback.singleSessionTriedChannelIds)
        engine.acquireSlot(0).play()
        delay(150L)
        assertTrue("tried" in playback.singleSessionTriedChannelIds)
        assertTrue(awaitCondition { "tried" !in playback.singleSessionTriedChannelIds })
    }

    @Test
    fun cleanEndOfAChannelOpenedFromItsLearnedAddressReopensThatAddress() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        store.streamFormatHintCache.put("one", "s1", StreamFormat.HLS, flipXtreamUrl = true)
        tune(store, engine, news)
        engine.emitFirstFrame()
        delay(100L)

        engine.emitStreamEnded(0)
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        assertTrue(engine.openCalls.last().request.url.endsWith("/101.m3u8"))
        assertEquals(engine.openCalls.first().request.url, engine.openCalls.last().request.url)
        assertEquals(StreamFormat.HLS, engine.openCalls.last().config.forcedFormat)
    }

    @Test
    fun displayModeHoldResumesTheSameLiveStream() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        engine.ownsCapacityLeaseFlag = true
        tune(store, engine, news)
        engine.emitFirstFrame()
        val opens = engine.openCalls.size
        suspend fun awaitPlaying() = awaitCondition { engine.slots.value.getValue(0).playWhenReady }

        store.applyAfrResyncPause(3_000)
        assertFalse(engine.slots.value.getValue(0).playWhenReady)
        store.completeAfrResyncPauseNow()
        assertTrue(awaitPlaying())

        store.applyAfrResyncPause(100)
        assertFalse(engine.slots.value.getValue(0).playWhenReady)
        assertTrue(awaitPlaying())
        delay(100L)
        assertEquals(opens, engine.openCalls.size)
        assertFalse(store.uiState.value.singlePlayer.isPaused)
    }

    private suspend fun openJellyfin(
        store: DialbirdStore,
        engine: StoreTestPlaybackEngine,
        durationMs: Long,
        id: String = "episode",
    ) {
        val item = JellyfinItem(id = id, name = id, type = "Episode", runTimeTicks = durationMs * 10_000L)
        store.activeTarget = ActivePlaybackTarget.JellyfinItemTarget(
            item = item,
            plan = JellyfinPlaybackPlan(id, id, "", "https://media.example.com/$id"),
            nextEpisode = item.copy(id = "next", name = "next"),
        )
        store.singlePlayback.nonLiveFinished = false
        store.uiStateHolder.update { cur ->
            cur.copy(
                autoPlayNextEpisode = true,
                singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, activeChannelId = id, isLiveStream = false),
            )
        }
        engine.acquireSlot(0).open(
            ResolvedPlaybackRequest(url = "https://media.example.com/$id", userAgent = ""),
            SlotPlaybackConfig(channelId = id, isLive = false, playWhenReady = true),
        )
        engine.emitFirstFrame()
    }

    @Test
    fun onDemandEndCountsAsFinishedOnlyNearTheKnownDuration() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        suspend fun endsFinished(positionMs: Long, playerMs: Long, listedMs: Long): Boolean {
            openJellyfin(store, engine, listedMs)
            engine.slotPositions[0] = positionMs
            engine.slotDurations[0] = playerMs
            store.singlePlayback.handleSlotStreamEnded(0)
            val finished = store.singlePlayback.nonLiveFinished
            assertEquals(finished, store.uiState.value.singlePlayer.upNextCountdownSec > 0)
            assertEquals(if (finished) null else positionMs, store.singlePlayback.interruptedPosition?.second)
            store.cancelUpNextCountdown()
            return finished
        }
        assertFalse(endsFinished(positionMs = 400_000L, playerMs = 1_000_000L, listedMs = 0L))
        assertTrue(endsFinished(positionMs = 950_000L, playerMs = 1_000_000L, listedMs = 0L))
        assertFalse(endsFinished(positionMs = 400_000L, playerMs = 0L, listedMs = 1_000_000L))
        assertTrue(endsFinished(positionMs = 400_000L, playerMs = 0L, listedMs = 0L))
    }

    @Test
    fun listedLengthOfAProviderFilmOnlyExposesAnEarlyEnd() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        val series = VodCatalogItem("series", "s1", VodKind.SERIES, "Series", categoryId = "1", categoryName = "Series")
        val episode = VodEpisodeItem("film", seasonNumber = 1, episodeNumber = 1, title = "Pilot", durationSec = 7_200)
        suspend fun endsFinished(positionMs: Long): Boolean {
            openJellyfin(store, engine, 0L, id = "film")
            store.activeTarget = ActivePlaybackTarget.IptvVodItem(series, episode)
            engine.slotPositions[0] = positionMs
            store.singlePlayback.handleSlotStreamEnded(0)
            return store.singlePlayback.nonLiveFinished
        }
        assertTrue(endsFinished(5_700_000L))
        assertFalse(endsFinished(2_400_000L))
    }

    private fun track(id: String, language: String, type: Int, selected: Boolean = false) = MediaTrackOption(
        groupIndex = 0, trackIndex = 0, label = language, language = language, isSelected = selected, trackType = type, trackId = id,
    )

    private suspend fun showTracks(engine: StoreTestPlaybackEngine, change: (PlayerSlotState) -> PlayerSlotState) {
        engine.seedSlotState(change(engine.slots.value.getValue(0)))
        engine.listeners.forEach { it.onTracksChanged(0) }
        delay(150L)
    }

    private fun platformWith(pref: VodTrackPreferenceEntry) = object : ControllableStorePlatformHost() {
        override fun getVodTrackPref(scopeKey: String) = pref
    }

    @Test
    fun savedAudioIsReappliedOnceAndWaitsForItsTrack() = runIsolatedStoreTest(
        platform = platformWith(VodTrackPreferenceEntry("k", audio = SavedTrackDescriptor(language = "fr", label = "fr"))),
    ) { store, _, engine, _, _, _ ->
        openJellyfin(store, engine, 0L)
        val english = track("en", "en", 1, selected = true)
        val french = track("fr", "fr", 1)
        showTracks(engine) { it.copy(audioTracks = listOf(english)) }
        assertEquals(emptyList<Any>(), engine.trackCalls)

        repeat(4) { showTracks(engine) { it.copy(audioTracks = listOf(english, french)) } }
        assertEquals(List(2) { TrackType.AUDIO to "fr" }, engine.trackCalls)

        openJellyfin(store, engine, 0L, id = "other")
        engine.trackCalls.clear()
        showTracks(engine) { it.copy(audioTracks = listOf(english, french)) }
        store.selectAudioTrack(english)
        repeat(2) { showTracks(engine) { it.copy(audioTracks = listOf(english, french)) } }
        assertEquals(listOf(TrackType.AUDIO to "fr", TrackType.AUDIO to "en"), engine.trackCalls)
    }

    @Test
    fun subtitlesTurnedOffStayOffWhenTheFirstRequestDoesNotTake() = runIsolatedStoreTest(
        platform = platformWith(VodTrackPreferenceEntry("k", subtitleMode = SavedSubtitleMode.OFF)),
    ) { store, _, engine, _, _, _ ->
        openJellyfin(store, engine, 0L)
        val shown = track("en", "en", 3, selected = true)
        repeat(2) { showTracks(engine) { it.copy(subtitleTracks = listOf(shown)) } }
        assertEquals(List(2) { TrackType.TEXT to null }, engine.trackCalls)
    }

    private fun host(url: String) = url.substringAfter("://").substringBefore('/')

    @Test
    fun accountRefusalWaitsOnceThenLeavesTheAccount() = runIsolatedStoreTest(
        platform = ControllableStorePlatformHost().apply { nowMs = System.currentTimeMillis() },
    ) { store, db, engine, _, secrets, _ ->
        val main = channel("one", 101)
        val sameAccount = channel("two", 102)
        val otherAccount = channel("three", 103, sourceId = "s2")
        seed(store, db, secrets, listOf(main, sameAccount, otherAccount), mirrors = listOf("https://mirror.example.com"))
        store.uiStateHolder.update {
            it.copy(channelPrefs = mapOf("one" to ChannelPrefEntity("one", backupChannelId = "two", backupChannelIdsJson = """["three"]""")))
        }
        store.streamFormatHintCache.put("one", "s1", StreamFormat.HLS, flipXtreamUrl = true)
        tune(store, engine, main)
        val hinted = engine.openCalls.last()

        store.fail(SlotErrorEvent(httpStatusCode = 458))
        assertTrue(awaitCondition(8_000L) { engine.openCalls.size == 2 })
        assertEquals(hinted.request.url, engine.openCalls.last().request.url)
        assertEquals(StreamFormat.HLS, engine.openCalls.last().config.forcedFormat)
        assertEquals(StreamFormat.HLS, store.streamFormatHintCache.get("one")?.format)

        store.fail(SlotErrorEvent(httpStatusCode = 458))
        assertTrue(awaitCondition { engine.openCalls.size == 3 })
        assertEquals("three", engine.openCalls.last().config.channelId)
        assertEquals("s2.example.com", host(engine.openCalls.last().request.url))
        assertEquals(emptySet<String>(), store.uiState.value.unhealthyChannelIds)
    }

    @Test
    fun manualRecoveryKeepsOriginalOrderAcrossBackupsAndSkipsHiddenChannels() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val main = channel("one", 101)
        seed(store, db, secrets, listOf(main, channel("two", 102), channel("three", 103), channel("four", 104)))
        store.uiStateHolder.update { it.copy(channelPrefs = mapOf(
            "one" to ChannelPrefEntity("one").withBackupChain(listOf("three", "two", "four")),
            "three" to ChannelPrefEntity("three", backupChannelId = "two"),
            "two" to ChannelPrefEntity("two", hidden = true),
        )) }
        tune(store, engine, main)
        store.tryNextBackupFeed()
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        assertEquals("three", engine.openCalls.last().config.channelId)
        store.tryNextBackupFeed()
        assertTrue(awaitCondition { engine.openCalls.size == 3 })
        assertEquals(listOf("one", "three", "four"), engine.openCalls.map { it.config.channelId })
    }

    @Test
    fun livePlayerHandoffOffersOneCompanionPreservesAudioAndUsesSelectedFeed() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val main = channel("one", 101)
        seed(store, db, secrets, listOf(main, channel("two", 102), channel("three", 103)), maxConnections = 2)
        tune(store, engine, main)
        val game = GameEventItem(
            gameId = "g", title = "Home vs Away", league = "nba", isLive = true,
            feeds = listOf(
                GameFeedOption(channelId = "two", sourceId = "s1", title = "Home"),
                GameFeedOption(channelId = "three", sourceId = "s1", title = "Away"),
            ),
            primaryChannelId = "two",
        )
        store.uiStateHolder.update { it.copy(
            enabledModules = it.enabledModules.copy(iptvLive = true, sportsHub = true),
            games = listOf(game),
            multiViewBudget = MultiViewBudget(2, 2, 2, true, listOf("2-split")),
            multiView = it.multiView.copy(layout = "2-split"),
            unhealthyChannelIds = setOf("two"),
        ) }
        assertFalse(store.playback.addLiveChannelToMultiView("two"))
        val recorder = Any()
        assertTrue(StreamCapacity.device.record(recorder, ProviderQuota("s1", 2)))
        try {
            assertFalse(store.playback.addLiveChannelToMultiView("three"))
            assertFalse(store.playback.startLiveMultiView())
            assertEquals("one", store.uiState.value.singlePlayer.activeChannelId)
            assertEquals(1, engine.openCalls.size)
        } finally {
            StreamCapacity.device.release(recorder)
        }
        assertTrue(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        val originalSection = store.uiState.value.activeSection
        assertTrue(store.playback.startLiveMultiView())
        assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        assertEquals(NavSection.MULTI_VIEW, store.uiState.value.activeSection)
        assertTrue(store.multiView.consumeLiveCompanionOffer())
        assertFalse(store.multiView.consumeLiveCompanionOffer())
        assertFalse(store.assignLiveMatchToTile(1, game, 0)) // Never substitute a different broadcast.
        assertEquals(listOf("one"), store.uiState.value.multiView.tileChannels.map { it.channelId })
        store.uiStateHolder.update { it.copy(unhealthyChannelIds = emptySet()) }
        var added = false
        store.pickLiveMatchToTile(1, game, 1) { added = true }
        assertTrue(awaitCondition { added })
        val grid = store.uiState.value.multiView
        assertEquals(listOf("one", "three"), grid.tileChannels.map { it.channelId })
        assertEquals(0, grid.audioPlayingTileIndex)
        assertFalse(store.playback.addLiveChannelToMultiView("two"))
        assertEquals(grid.tileChannels, store.uiState.value.multiView.tileChannels)
        store.focusMultiViewTile(1)
        assertEquals(1, store.uiState.value.multiView.audioPlayingTileIndex)
        assertTrue(store.playback.returnFromLiveMultiView())
        assertEquals(originalSection, store.uiState.value.activeSection)
        assertTrue(awaitCondition { store.uiState.value.singlePlayer.isSinglePlayerOpen && engine.slots.value[0]?.channelId == "one" })
        assertFalse(store.uiState.value.canReturnToMultiView)
        assertFalse(store.playback.returnFromLiveMultiView())
    }

    @Test
    fun liveGridRefusesStaleOrDisallowedReturnAndPreservesOrdinaryPromotion() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val main = channel("one", 101)
        seed(store, db, secrets, listOf(main, channel("two", 102)), maxConnections = 2)
        tune(store, engine, main)
        store.uiStateHolder.update { it.copy(
            enabledModules = it.enabledModules.copy(iptvLive = true),
            multiViewBudget = MultiViewBudget(2, 2, 2, true, listOf("2-split")),
            multiView = it.multiView.copy(layout = "2-split"),
        ) }
        assertTrue(store.playback.addLiveChannelToMultiView("two"))
        assertFalse(store.multiView.consumeLiveCompanionOffer())
        val grid = store.uiState.value
        for (blocked in listOf(
            grid.copy(catalogRevision = grid.catalogRevision + 1),
            grid.copy(activeProfile = grid.activeProfile.copy(id = "other")),
            grid.copy(channelPrefs = mapOf("one" to ChannelPrefEntity("one", hidden = true))),
            grid.copy(sources = grid.sources.map { it.copy(enabled = false) }),
        )) {
            store.uiStateHolder.update { blocked }
            assertFalse(store.playback.returnFromLiveMultiView())
            assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
        }
        store.uiStateHolder.update { grid }
        store.promoteMultiViewTileToFullscreen(1)
        assertTrue(awaitCondition { store.uiState.value.canReturnToMultiView })
        assertEquals("two", store.uiState.value.singlePlayer.activeChannelId)
        assertFalse(store.playback.returnFromLiveMultiView())
        store.returnToMultiView()
        assertEquals(listOf("one", "two"), store.uiState.value.multiView.tileChannels.map { it.channelId })
        assertTrue(store.playback.returnFromLiveMultiView())
        assertEquals("one", store.uiState.value.singlePlayer.activeChannelId)
        assertFalse(store.uiState.value.canReturnToMultiView)
    }

    @Test
    fun askingForABackupFeedTriesARefusedAccountAgain() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val main = channel("one", 101)
        seed(store, db, secrets, listOf(main, channel("two", 102)))
        store.uiStateHolder.update { it.copy(channelPrefs = mapOf("one" to ChannelPrefEntity("one", backupChannelId = "two"))) }
        tune(store, engine, main)
        store.singlePlayback.accountRefusals[store.singlePlayback.quotaFor(store.uiState.value, "s1").account] = true

        store.tryNextBackupFeed()
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        assertEquals("two", engine.openCalls.last().config.channelId)
    }

    @Test
    fun earlyForbiddenIsRetriedInPlaceOnlyOnSingleConnectionAccounts() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val single = channel("one", 101)
        seed(store, db, secrets, listOf(single), mirrors = listOf("https://mirror.example.com"))
        tune(store, engine, single)
        store.fail(SlotErrorEvent(httpStatusCode = 403))
        assertTrue(awaitCondition(8_000L) { engine.openCalls.size == 2 })
        store.fail(SlotErrorEvent(httpStatusCode = 403))
        assertTrue(awaitCondition { engine.openCalls.size == 3 })
        assertEquals(
            listOf("s1.example.com", "s1.example.com", "mirror.example.com"),
            engine.openCalls.map { host(it.request.url) },
        )
    }

    @Test
    fun earlyForbiddenGoesToTheMirrorWhenMoreConnectionsAreAllowed() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news), mirrors = listOf("https://mirror.example.com"), maxConnections = 2)
        tune(store, engine, news)
        store.fail(SlotErrorEvent(httpStatusCode = 403))
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        assertEquals("mirror.example.com", host(engine.openCalls.last().request.url))
    }

    private fun DialbirdStore.tuneFailed() = uiState.value.singlePlayer.errorMessage != null

    @Test
    fun liveTuneStopsAtTheTimeLimitAcrossMirrorsAndReportsTheLastFailure() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news), mirrors = listOf("https://mirror.example.com"), maxConnections = 2)
        store.singlePlayback.recovery.liveTuneLimitMs = 1_500L
        val started = System.nanoTime()
        tune(store, engine, news)
        delay(500L)
        store.fail(SlotErrorEvent(httpStatusCode = 503))
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        assertFalse(store.tuneFailed())
        assertTrue(awaitCondition { store.tuneFailed() })
        assertTrue((System.nanoTime() - started) / 1_000_000L < 2_300L)
        assertEquals(503, store.uiState.value.singlePlayer.lastFailureHttpCode)
        assertFalse(store.uiState.value.singlePlayer.isBuffering)
        assertEquals(SlotPlaybackStatus.IDLE, engine.slots.value[0]?.status)

        store.retryCurrentStream()
        assertTrue(awaitCondition { engine.openCalls.size == 3 })
        delay(300L)
        assertFalse(store.tuneFailed())
        assertTrue(awaitCondition { store.tuneFailed() })
    }

    @Test
    fun pictureRadioAndPauseEndTheTuneLimit() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        store.singlePlayback.recovery.liveTuneLimitMs = 400L

        tune(store, engine, news)
        engine.emitFirstFrame()
        delay(50L)
        engine.emitStatus(0, SlotPlaybackStatus.BUFFERING)
        delay(600L)
        assertFalse(store.tuneFailed())

        store.retryCurrentStream()
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        engine.seedSlotState(engine.slots.value.getValue(0).copy(isRadio = true, isPlaying = true, isBuffering = false))
        delay(600L)
        assertFalse(store.tuneFailed())

        store.retryCurrentStream()
        assertTrue(awaitCondition { engine.openCalls.size == 3 })
        store.pauseSinglePlayerIfPlaying()
        delay(600L)
        assertFalse(store.tuneFailed())
    }

    private fun DialbirdStore.stallShown() = uiState.value.singlePlayer.stallDetected

    /** Plays [channel] for a moment, then leaves it buffering past the stall limit. */
    private suspend fun playThenStall(
        store: DialbirdStore,
        engine: StoreTestPlaybackEngine,
        channel: ChannelEntity,
        watch: suspend () -> Unit = {},
    ) {
        tune(store, engine, channel)
        engine.emitFirstFrame { it.copy(isSeekable = true) }
        delay(50L)
        watch()
        engine.emitStatus(0, SlotPlaybackStatus.BUFFERING)
    }

    @Test
    fun stalledLiveChannelReconnectsOnceBeforeAsking() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        val playback = store.singlePlayback
        playback.stallLimitMs = 300L
        playback.sustainedPlayResetMs = 500L
        playThenStall(store, engine, news)
        playback.singleSessionTriedChannelIds.add("tried")
        playback.accountRefusals["account"] = true
        playback.backgroundLiveAudioReloadCount = 2
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        assertFalse(store.stallShown())
        assertEquals(engine.openCalls[0].request.url, engine.openCalls[1].request.url)
        assertTrue("tried" in playback.singleSessionTriedChannelIds)
        assertEquals(true, playback.accountRefusals["account"])
        assertEquals(2, playback.backgroundLiveAudioReloadCount)

        engine.emitFirstFrame()
        delay(50L)
        engine.emitStatus(0, SlotPlaybackStatus.BUFFERING)
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(2, engine.openCalls.size)

        engine.emitStatus(0, SlotPlaybackStatus.READY)
        assertTrue(awaitCondition { "tried" !in playback.singleSessionTriedChannelIds })
        engine.emitStatus(0, SlotPlaybackStatus.BUFFERING)
        assertTrue(awaitCondition { engine.openCalls.size == 3 })
        assertFalse(store.stallShown())
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(3, engine.openCalls.size)
    }

    @Test
    fun stalledFirstTuneAsksWithoutReconnecting() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        val sport = channel("two", 102)
        seed(store, db, secrets, listOf(news, sport))
        store.singlePlayback.stallLimitMs = 200L
        tune(store, engine, news)
        assertTrue(awaitCondition { store.stallShown() })
        engine.emitFirstFrame()
        delay(50L)
        tune(store, engine, sport)
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(2, engine.openCalls.size)
    }

    @Test
    fun stallBehindTheLiveEdgeAsksInsteadOfLosingThePosition() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val channels = listOf(channel("one", 101), channel("two", 102), channel("three", 103))
        seed(store, db, secrets, channels)
        store.singlePlayback.stallLimitMs = 200L
        store.setLiveTimeshiftSeconds(300)
        engine.ownsCapacityLeaseFlag = true
        engine.slotPositions[0] = 100_000L
        engine.slotLiveOffsets[0] = 20_000L
        playThenStall(store, engine, channels[0]) { store.seekRelativeSinglePlayer(-30_000L) }
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(1, engine.openCalls.size)

        playThenStall(store, engine, channels[1]) { store.seekToSinglePlayer(30_000L) }
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(2, engine.openCalls.size)

        playThenStall(store, engine, channels[2]) {
            store.pauseSinglePlayerIfPlaying()
            delay(50L)
            store.resumeSinglePlayerIfPaused()
            delay(50L)
        }
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(3, engine.openCalls.size)

        store.jumpToLiveEdge()
        assertTrue(awaitCondition { engine.openCalls.size == 4 })
        engine.emitFirstFrame()
        delay(50L)
        engine.emitStatus(0, SlotPlaybackStatus.BUFFERING)
        assertTrue("Back at the live edge", awaitCondition { engine.openCalls.size == 5 })
        assertFalse(store.stallShown())
    }

    @Test
    fun stallAtTheLiveEdgeOfASegmentedStreamReconnectsWithLiveRewindOn() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        store.singlePlayback.stallLimitMs = 200L
        store.setLiveTimeshiftSeconds(300)
        engine.slotLiveOffsets[0] = 20_000L
        playThenStall(store, engine, news)
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        assertFalse(store.stallShown())
    }

    @Test
    fun stallIsNotReconnectedWhilePausedCastingOrRecovering() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val channels = listOf(channel("one", 101), channel("two", 102), channel("three", 103))
        seed(store, db, secrets, channels)
        store.singlePlayback.stallLimitMs = 200L
        playThenStall(store, engine, channels[0])
        store.pauseSinglePlayerIfPlaying()
        delay(400L)
        assertEquals(1, engine.openCalls.size)
        assertFalse(store.stallShown())

        playThenStall(store, engine, channels[1])
        store.singlePlayback.recovery.startTuneDeadline()
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(2, engine.openCalls.size)

        playThenStall(store, engine, channels[2])
        store.uiStateHolder.update { it.copy(cast = it.cast.copy(connectionState = CastConnectionState.CONNECTING)) }
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(3, engine.openCalls.size)
    }

    @Test
    fun stalledFilmAsksWithoutReconnecting() = runIsolatedStoreTest { store, _, engine, _, _, _ ->
        store.singlePlayback.stallLimitMs = 200L
        openJellyfin(store, engine, 6_000_000L)
        delay(50L)
        engine.emitStatus(0, SlotPlaybackStatus.BUFFERING)
        assertTrue(awaitCondition { store.stallShown() })
        assertEquals(1, engine.openCalls.size)
    }

    @Test
    fun changingTheDecoderStartsTheTuneLimitAgain() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        store.singlePlayback.recovery.liveTuneLimitMs = 400L
        tune(store, engine, news)
        engine.emitFirstFrame()
        delay(50L)
        store.switchSinglePlayerDecoder(VideoDecoderMode.SOFTWARE)
        assertTrue(awaitCondition { engine.openCalls.size == 2 })
        assertFalse(store.tuneFailed())
        assertTrue(awaitCondition { store.tuneFailed() })
    }

    @Test
    fun rateLimitWaitExtendsTheTuneLimit() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        seed(store, db, secrets, listOf(news))
        store.singlePlayback.recovery.liveTuneLimitMs = 400L
        tune(store, engine, news)
        store.fail(SlotErrorEvent(httpStatusCode = 429))
        assertTrue(awaitCondition(8_000L) { engine.openCalls.size == 2 || store.tuneFailed() })
        assertFalse(store.tuneFailed())
        assertTrue(awaitCondition { store.tuneFailed() })
    }

    @Test
    fun channelThatNeededTheCompatibilityPlayerOpensInItNextTime() = runIsolatedStoreTest { store, db, engine, _, secrets, _ ->
        val news = channel("one", 101)
        val sport = channel("two", 102)
        seed(store, db, secrets, listOf(news, sport))
        engine.openedBackend = "Media3"
        fun lastEngine() = engine.openCalls.last().request.preferredEngine

        tune(store, engine, news)
        assertEquals(PlaybackEnginePreference.AUTO, lastEngine())
        engine.emitFirstFrame { it.copy(activeEngineBackend = "libmpv") }
        assertTrue(awaitCondition { store.streamFormatHintCache.get("one") != null })
        assertEquals(StreamFormat.AUTO, store.streamFormatHintCache.get("one")?.format)

        engine.openedBackend = "libmpv"
        tune(store, engine, sport)
        engine.emitFirstFrame()
        delay(100L)
        assertEquals(null, store.streamFormatHintCache.get("two"))

        tune(store, engine, news)
        assertEquals(PlaybackEnginePreference.COMPATIBILITY, lastEngine())
        store.fail(SlotErrorEvent(httpStatusCode = 500))
        assertTrue(awaitCondition { engine.openCalls.size == 4 })
        assertEquals(PlaybackEnginePreference.AUTO, lastEngine())

        store.streamFormatHintCache.put("one", "s1", StreamFormat.AUTO, false, PlaybackEnginePreference.COMPATIBILITY)
        store.uiStateHolder.update {
            it.copy(channelPrefs = mapOf("one" to ChannelPrefEntity("one", preferredEngine = "PRIMARY")))
        }
        store.retryCurrentStream()
        assertTrue(awaitCondition { engine.openCalls.size == 5 })
        assertEquals(PlaybackEnginePreference.PRIMARY, lastEngine())
    }

    private val plexFilm = PlexMediaItem(ratingKey = "7", key = "/library/metadata/7", type = "movie", title = "Film", durationMs = 6_000_000L)

    /** A server that lists [plexFilm] in [parts] files of equal length and agrees to convert it. */
    private fun plexServer(
        decisions: MutableList<String>,
        parts: Int,
        onDecisionRequest: (() -> Unit)? = null,
    ): okhttp3.OkHttpClient = IptvHttpClient.createGuardedClient(
        upstreamDns = object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("192.168.0.50"))
        },
        defaultAllowPrivateLan = false,
    ).newBuilder().addInterceptor { chain ->
        val url = chain.request().url.toString()
        if ("/transcode/universal/decision" in url) {
            decisions += url
            onDecisionRequest?.invoke()
        }
        val files = (0 until parts).joinToString(",") {
            """{"id":${2 + it},"key":"/library/parts/${2 + it}/file.mkv","duration":${6_000_000 / parts},"container":"mkv","Stream":[{"id":${30 + it},"streamType":1,"codec":"hevc"}]}"""
        }
        val body = when {
            "/identity" in url -> """{"MediaContainer":{"machineIdentifier":"srv-1","version":"1.41.0"}}"""
            "/transcode/universal/decision" in url ->
                """{"MediaContainer":{"generalDecisionCode":1001,"transcodeDecisionCode":1001,"Metadata":[{"Media":[{"container":"mpegts","bitrate":8000,"Part":[{"Stream":[{"streamType":1,"codec":"h264","decision":"transcode"}]}]}]}]}}"""
            "/library/metadata/7" in url ->
                """{"MediaContainer":{"Metadata":[{"ratingKey":"7","type":"movie","title":"Film","duration":6000000,"Media":[{"id":1,"container":"mkv","Part":[$files]}]}]}}"""
            else -> """{"MediaContainer":{"size":0}}"""
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun runPlexTest(
        parts: Int = 1,
        onDecisionRequest: (() -> Unit)? = null,
        block: suspend (DialbirdStore, StoreTestPlaybackEngine, CopyOnWriteArrayList<String>) -> Unit,
    ) {
        val decisions = CopyOnWriteArrayList<String>()
        val config = PlexConfig(
            enabled = true,
            accountToken = "token",
            serverAccessToken = "token",
            serverName = "Den",
            serverMachineId = "srv-1",
            lanBaseUrls = listOf("https://192-168-0-50.abc.plex.direct:32400"),
            clientIdentifier = "client",
        )
        val okClient = plexServer(decisions, parts, onDecisionRequest)
        try {
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setPlexConfig(config) },
                httpClient = IptvHttpClient(okClient),
            ) { store, _, engine, _, _, _ -> block(store, engine, decisions) }
        } finally {
            okClient.shutdownForTest()
        }
    }

    private suspend fun openPlexFilm(
        store: DialbirdStore,
        engine: StoreTestPlaybackEngine,
        mode: PlexPlaybackMode = PlexPlaybackMode.AUTO,
        offline: Boolean = false,
        transcode: Boolean = false,
        span: PlexPartSpan? = null,
    ) {
        store.uiStateHolder.update {
            it.copy(
                enabledModules = EnabledAppModules(plex = true),
                plex = it.plex.copy(isConfigured = true, serverMachineId = "srv-1"),
                singlePlayer = ActivePlaybackState(
                    isSinglePlayerOpen = true, activeChannelId = "7", isLiveStream = false, isPlexPlayback = true,
                ),
            )
        }
        store.activeTarget = ActivePlaybackTarget.PlexItemTarget(
            plexFilm,
            PlexPlaybackPlan(
                ratingKey = "7",
                sessionIdentifier = "session",
                playbackMode = mode,
                routeTier = PlexRouteTier.LAN_HTTP,
                primaryUrl = "https://192-168-0-50.abc.plex.direct:32400/library/parts/2/file.mkv",
                isDirectPlay = !transcode,
                isTranscode = transcode,
                isOffline = offline,
                partSpan = span,
            ),
        )
        engine.acquireSlot(0).open(
            ResolvedPlaybackRequest(url = "https://media.example.com/7", userAgent = ""),
            SlotPlaybackConfig(channelId = "7", isLive = false, playWhenReady = true),
        )
        engine.slotPositions[0] = 0L
    }

    @Test
    fun laterPartOfAPlexFilmThatFailsAtItsStartIsConvertedFromThere() = runPlexTest(parts = 2) { store, engine, decisions ->
        val second = PlexPartSpan(mediaId = 1L, partId = 3L, startMs = 3_000_000L, durationMs = 3_000_000L, totalMs = 6_000_000L)
        openPlexFilm(store, engine, span = second)
        store.fail(SlotErrorEvent(isUnrecognizedFormat = true))
        assertTrue(awaitCondition(8_000L) { engine.openCalls.size == 2 })
        assertEquals(1, decisions.size)
        val plan = (store.activeTarget as ActivePlaybackTarget.PlexItemTarget).plan
        assertTrue(plan.isTranscode)
        assertEquals(second, plan.partSpan)
    }

    @Test
    fun pausingWhilePlexPreparesTheConversionKeepsItPaused() {
        val decisionStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        val releaseDecision = CountDownLatch(1)
        try {
            runPlexTest(
                onDecisionRequest = {
                    decisionStarted.set(true)
                    releaseDecision.await(20, TimeUnit.SECONDS)
                },
            ) { store, engine, _ ->
                openPlexFilm(store, engine)
                store.fail(SlotErrorEvent(isUnrecognizedFormat = true))
                assertTrue(awaitCondition(8_000L) { decisionStarted.get() })
                store.togglePauseSinglePlayer()
                releaseDecision.countDown()
                assertTrue(awaitCondition(8_000L) { engine.openCalls.size == 2 })
                assertFalse(engine.openCalls.last().config.playWhenReady)
                assertTrue(store.uiState.value.singlePlayer.isPaused)
            }
        } finally {
            releaseDecision.countDown()
        }
    }

    /** Fails a Jellyfin file, runs [meanwhile] while the server prepares the conversion, then lets it answer. */
    private fun runJellyfinConversion(
        meanwhile: suspend (DialbirdStore, StoreTestPlaybackEngine) -> Unit,
        check: suspend (DialbirdStore, StoreTestPlaybackEngine, released: List<String>) -> Unit,
    ) {
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        val answer = CountDownLatch(1)
        val released = CopyOnWriteArrayList<String>()
        val server = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = true).newBuilder().addInterceptor { chain ->
            val url = chain.request().url
            if (url.encodedPath.endsWith("/ActiveEncodings")) released += url.queryParameter("playSessionId").orEmpty()
            val body = if (url.encodedPath.endsWith("/PlaybackInfo")) {
                started.set(true)
                answer.await(20, TimeUnit.SECONDS)
                """{"PlaySessionId":"converted","MediaSources":[{"Id":"film","Container":"mkv","SupportsDirectPlay":false,"SupportsTranscoding":true,"TranscodingUrl":"/videos/film/master.m3u8?PlaySessionId=converted","MediaStreams":[]}]}"""
            } else "{}"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val config = JellyfinConfig(
            enabled = true, serverUrl = "http://192.168.1.20:8096", serverName = "Den", userId = "u1", username = "sam",
            accessToken = "tok", deviceId = "dev-1",
        )
        try {
            runIsolatedStoreTest(
                secrets = InMemorySecretStore().apply { setJellyfinConfig(config) },
                httpClient = IptvHttpClient(server),
            ) { store, _, engine, _, _, _ ->
                store.jellyfin.getOrCreateJellyfinClient()
                openJellyfin(store, engine, durationMs = 6_000_000L, id = "film")
                store.fail(SlotErrorEvent(isUnrecognizedFormat = true))
                assertTrue(awaitCondition(8_000L) { started.get() })
                meanwhile(store, engine)
                answer.countDown()
                check(store, engine, released)
            }
        } finally {
            answer.countDown()
            server.shutdownForTest()
        }
    }

    @Test
    fun jellyfinConversionFollowsTheCurrentPauseState() {
        for (paused in listOf(false, true)) {
            runJellyfinConversion({ store, _ -> if (paused) store.togglePauseSinglePlayer() }) { store, engine, _ ->
                assertTrue(awaitCondition(8_000L) { engine.openCalls.size == 2 })
                assertEquals(!paused, engine.openCalls.last().config.playWhenReady)
                assertTrue((store.activeTarget as ActivePlaybackTarget.JellyfinItemTarget).usingTranscode)
            }
        }
    }

    @Test
    fun jellyfinConversionThatArrivesAfterANewAttemptIsDroppedQuietly() = runJellyfinConversion(
        meanwhile = { _, engine ->
            engine.acquireSlot(0).open(
                ResolvedPlaybackRequest(url = "https://media.example.com/film", userAgent = ""),
                SlotPlaybackConfig(channelId = "film", isLive = false, playWhenReady = true),
            )
        },
    ) { store, engine, released ->
        assertTrue(awaitCondition(8_000L) { released.isNotEmpty() })
        delay(100L)
        assertEquals(listOf("converted"), released.toList())
        assertEquals(null, store.uiState.value.singlePlayer.errorMessage)
        assertEquals(2, engine.openCalls.size)
    }

    @Test
    fun plexFileThatCannotBePlayedIsConvertedOnceFromTheSamePosition() {
        runPlexTest { store, engine, decisions ->
            suspend fun open(mode: PlexPlaybackMode, offline: Boolean = false, transcode: Boolean = false) {
                openPlexFilm(store, engine, mode, offline, transcode)
                store.singlePlayback.recordNonLivePosition(1_200_000L)
            }
            val planGen = store.plexController.plexPlaybackPlanGen
            val unplayable = SlotErrorEvent(isUnrecognizedFormat = true)

            suspend fun replans(event: SlotErrorEvent): Boolean {
                val before = planGen.get()
                store.fail(event)
                return planGen.get() != before
            }
            open(PlexPlaybackMode.FORCE_DIRECT_PLAY)
            assertFalse(replans(unplayable))
            open(PlexPlaybackMode.AUTO, offline = true)
            assertFalse(replans(unplayable))
            open(PlexPlaybackMode.AUTO, transcode = true)
            assertFalse(replans(unplayable))
            for (status in listOf(401, 403, 404, 410)) {
                open(PlexPlaybackMode.AUTO)
                assertFalse(replans(unplayable.copy(httpStatusCode = status, isDecoderFailure = true)))
            }

            // Media3 decoder start failure: the other audio decoder gets one try before the server is asked.
            val audioFailure = SlotErrorEvent(rawErrorCode = 4001, isAudioDecoderError = true, isDecoderFailure = true)
            open(PlexPlaybackMode.AUTO)
            var opens = engine.openCalls.size
            assertFalse(replans(audioFailure))
            assertTrue(awaitCondition { engine.openCalls.size > opens })
            assertTrue(engine.openCalls.last().config.preferExtensionAudio)
            engine.seedSlotState(engine.slots.value.getValue(0).copy(audioExtensionRetryAttempted = true))
            assertTrue(replans(audioFailure))
            assertTrue(awaitCondition(8_000L) { decisions.size == 1 && engine.openCalls.size > opens + 1 })
            decisions.clear()

            open(PlexPlaybackMode.AUTO)
            assertTrue(replans(SlotErrorEvent(isUnplayableInEveryPlayer = true)))
            open(PlexPlaybackMode.AUTO)
            assertFalse(replans(SlotErrorEvent()))
            store.singlePlayback.cancelSlot0Recovery()
            decisions.clear()

            open(PlexPlaybackMode.AUTO)
            opens = engine.openCalls.size
            assertTrue(replans(SlotErrorEvent(isDecoderFailure = true)))
            assertTrue(awaitCondition(8_000L) { engine.openCalls.size > opens })
            assertEquals(1, decisions.size)
            assertEquals(1_200_000L, engine.openCalls.last().config.startPositionMs)
            assertTrue(engine.openCalls.last().config.playWhenReady)
            val converted = (store.activeTarget as ActivePlaybackTarget.PlexItemTarget).plan
            assertTrue(converted.isTranscode)
            assertFalse(replans(unplayable))
        }
    }
}
