package com.dialbird.app

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.SavedTrackDescriptor
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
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
        streamRef = streamId.toString(),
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

        engine.emitFirstFrame()
        delay(150L)
        engine.emitStatus(0, SlotPlaybackStatus.BUFFERING)
        delay(50L)
        engine.emitStatus(0, SlotPlaybackStatus.READY)
        delay(200L)
        assertTrue("tried" in playback.singleSessionTriedChannelIds)

        assertTrue(awaitCondition { "tried" !in playback.singleSessionTriedChannelIds })
        assertEquals(0, playback.backgroundLiveAudioReloadCount)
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
}
