package com.dialbird.app

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.StreamFormat
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.store.JellyfinLiveTuner
import com.dialbird.app.vm.core.VmStringKey
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class JellyfinLiveTvStoreTest {
    private val calls = CopyOnWriteArrayList<String>()
    @Volatile private var signedInUser = "user"
    @Volatile private var tunersBusy = false
    private val okClient = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("203.0.113.42"))
        })
        .addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val token = req.header("Authorization").orEmpty().substringAfter("Token=\"").substringBefore('"')
            calls += listOfNotNull(path, req.url.queryParameter("liveStreamId"), token).joinToString(" ")
            val item = path.removePrefix("/Items/").removeSuffix("/PlaybackInfo")
            val reply = when {
                path == "/LiveTv/Channels" ->
                    """{"Items":[{"Id":"a","Name":"One","ChannelNumber":"1"},{"Id":"b","Name":"Two","ChannelNumber":"2"}],"TotalRecordCount":2}"""
                path == "/Users/AuthenticateByName" ->
                    """{"User":{"Id":"$signedInUser","Name":"viewer"},"AccessToken":"token-$signedInUser","ServerId":"server"}"""
                path == "/LiveTv/Programs" -> """{"Items":[]}"""
                path.endsWith("/PlaybackInfo") ->
                    """{"PlaySessionId":"s-$item","MediaSources":[{"Id":"ms","Container":"ts","LiveStreamId":"live-$item",
                        "SupportsDirectPlay":true,"MediaStreams":[{"Type":"Video","Index":0,"Codec":"h264"}]}]}"""
                else -> "{}"
            }
            val busy = tunersBusy && path.endsWith("/PlaybackInfo")
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (busy) 500 else 200).message("OK")
                .body(reply.toResponseBody("application/json".toMediaType())).build()
        }
        .build()
    private val http = IptvHttpClient(okClient)

    @AfterTest
    fun tearDown() {
        okClient.shutdownForTest()
    }
    private val account = JellyfinConfig(
        enabled = true, serverUrl = "https://media.example.com", serverName = "Home", userId = "user",
        username = "viewer", accessToken = "token-a", deviceId = "device",
    )

    private fun opened() = calls.filter { it.endsWith("/PlaybackInfo token-a") }
    private fun closed() = calls.filter { it.startsWith("/LiveStreams/Close") }

    private fun test(
        block: suspend (store: DialbirdStore, engine: StoreTestPlaybackEngine, one: ChannelEntity, two: ChannelEntity) -> Unit,
    ) = runIsolatedStoreTest(secrets = InMemorySecretStore().apply { setJellyfinConfig(account) }, httpClient = http) { store, db, engine, _, _, _ ->
        store.mutableUiState.update {
            it.copy(
                enabledModules = it.enabledModules.copy(jellyfin = true),
                jellyfin = store.jellyfin.jellyfinConfigToUiState(account),
                showOnboardingOverlay = false,
            )
        }
        assertFalse(store.uiState.value.jellyfinLiveTvEnabled)
        assertEquals(emptyList(), calls.filter { "LiveTv" in it })
        store.setJellyfinLiveTvEnabled(true)
        assertTrue(awaitCondition(10_000L) { store.uiState.value.visibleChannels.size == 2 && !store.uiState.value.isSyncing }, "channels")
        val saved = db.channelDao().getBySource(SourceType.JELLYFIN_LIVE_SOURCE_ID).sortedBy { it.sortOrder }
        calls.clear()
        block(store, engine, saved[0], saved[1])
    }

    /** Does what a real engine does inside `open`: asks for the address it is about to play. */
    private suspend fun StoreTestPlaybackEngine.materializeLast(slot: Int, channel: ChannelEntity): String {
        assertTrue(awaitCondition { openCalls.lastOrNull { it.slotId == slot }?.config?.channelId == channel.channelId }, "opened ${channel.title}")
        val request = openCalls.last { it.slotId == slot }.request
        assertEquals(channel.streamRef, request.url)
        return request.materializeAsync().also { assertEquals(request.quota, it.quota) }.url
    }

    @Test
    fun theSwitchAddsOneSourceThatEverythingElseComesBefore() = test { store, _, _, _ ->
        val source = store.uiState.value.sources.single()
        assertEquals(SourceType.JELLYFIN_LIVE_SOURCE_ID, source.id)
        assertEquals(listOf(100, 1), listOf(source.priority, source.maxConnections))
        assertEquals("Home TV", source.name)
        assertTrue(store.uiState.value.jellyfinLiveTvEnabled)
        assertEquals(emptyList(), store.uiState.value.vodCapableSources)

        store.sync.saveSourceAndSync(source.copy(name = "Attic"), SourceSecrets())
        assertTrue(awaitCondition(10_000L) { store.uiState.value.sources.single().name == "Attic" && !store.uiState.value.isSyncing }, "renamed")
        store.setJellyfinLiveTvEnabled(false)
        assertTrue(awaitCondition { !store.uiState.value.jellyfinLiveTvEnabled && store.uiState.value.visibleChannels.isEmpty() }, "off")
        store.setJellyfinLiveTvEnabled(true)
        assertTrue(awaitCondition(10_000L) { store.uiState.value.jellyfinLiveTvEnabled }, "on")
        assertEquals("Attic", store.uiState.value.sources.single().name)
    }

    @Test
    fun theSwitchRepairsARowThatAnOlderVersionTookForAPlaylist() = test { store, _, _, _ ->
        val right = store.uiState.value.sources.single()
        store.db.playlistSourceDao().upsert(
            right.copy(
                name = "Attic", sourceType = SourceType.M3U_PLAYLIST.name, classificationMode = "RAW_PROVIDER_SMART_FILTER",
                priority = 10, includeUnmatchedGroups = true, includeSportsReplayVod = true, userAgent = "agent", epgOffsetMinutes = 60,
            ),
        )
        store.catalogProjection.reloadCatalogFromDb()
        assertTrue(awaitCondition { store.uiState.value.sources.single().name == "Attic" }, "old row")
        assertFalse(store.uiState.value.jellyfinLiveTvEnabled)
        calls.clear()

        store.setJellyfinLiveTvEnabled(true)
        assertTrue(awaitCondition(10_000L) { store.uiState.value.jellyfinLiveTvEnabled && !store.uiState.value.isSyncing }, "on")
        assertTrue(awaitCondition { "/LiveTv/Channels token-a" in calls && store.uiState.value.visibleChannels.size == 2 }, "channels")
        val repaired = store.uiState.value.sources.single()
        assertEquals("", repaired.lastSyncError)
        val synced = repaired.copy(
            lastSyncEpochSec = right.lastSyncEpochSec, lastSyncReadCount = right.lastSyncReadCount, lineupDigest = right.lineupDigest,
            lastSyncChannelCount = right.lastSyncChannelCount, lastSyncEpgCount = right.lastSyncEpgCount,
        )
        assertEquals(right.copy(name = "Attic"), synced)
    }

    @Test
    fun aRestrictedProfileCannotUseTheSwitch() = test { store, _, _, _ ->
        store.mutableUiState.update { it.copy(parent = ParentRules(enabled = true, unlocked = false, blockAdult = true)) }
        store.setJellyfinLiveTvEnabled(false)
        delay(300L)
        assertTrue(store.uiState.value.jellyfinLiveTvEnabled)
    }

    @Test
    fun fullScreenOpensATunerAndClosingThePlayerReturnsIt() = test { store, engine, one, two ->
        store.openChannelInSinglePlayer(one)
        val url = engine.materializeLast(0, one)
        assertTrue(url.startsWith("https://media.example.com/Videos/a/stream") && "liveStreamId=live-a" in url, url)
        store.openChannelInSinglePlayer(two)
        engine.materializeLast(0, two)
        assertEquals(listOf("/LiveStreams/Close live-a token-a"), closed())
        store.closeSinglePlayer()
        assertTrue(awaitCondition(6_000L) { closed().size == 2 })
        assertEquals("/LiveStreams/Close live-b token-a", closed().last())
        assertEquals(2, opened().size)
    }

    /** What an engine reports once it plays [url] after trying the channel's other format. */
    private fun PlayerSlotState.flipped(url: String) = copy(
        currentStreamUrl = url, format = StreamFormat.HLS, formatFlipAttempted = true, firstFrameRendered = true,
    )

    /** Waits for the open after [before] ones, and checks that it asks the server for a stream of its own choice. */
    private suspend fun StoreTestPlaybackEngine.reopened(slot: Int, channel: ChannelEntity, before: Int): String {
        assertTrue(awaitCondition(6_000L) { openCalls.size > before }, "reopened")
        assertEquals(StreamFormat.AUTO, openCalls.last().config.forcedFormat)
        val asked = opened().size
        return materializeLast(slot, channel).also { assertEquals(asked + 1, opened().size) }
    }

    @Test
    fun everyReloadInFullScreenOpensATunerAgain() = test { store, engine, one, _ ->
        store.singlePlayback.stallLimitMs = 200L
        store.openChannelInSinglePlayer(one)
        var url = engine.materializeLast(0, one)
        val reloads = listOf<Pair<String, () -> Unit>>(
            "stall" to { engine.emitStatus(0, SlotPlaybackStatus.BUFFERING) },
            "end" to { engine.emitStreamEnded(0) },
            "retry" to { store.retryCurrentStream() },
        )
        for ((name, reload) in reloads) {
            engine.emitFirstFrame { it.flipped(url) }
            assertTrue(awaitCondition { store.streamFormatHintCache.get(one.channelId)?.format == StreamFormat.HLS }, name)
            delay(50L)
            val opens = engine.openCalls.size
            reload()
            url = engine.reopened(0, one, opens)
        }
    }

    /** Opens the last request added after [afterCalls] as an engine does and reports its failure via [report]. */
    private suspend fun StoreTestPlaybackEngine.failToOpen(
        slot: Int,
        channel: ChannelEntity,
        afterCalls: Int,
        report: (PlaybackEngineListener) -> Unit,
    ) {
        assertTrue(
            awaitCondition { openCalls.drop(afterCalls).lastOrNull { it.slotId == slot }?.config?.channelId == channel.channelId },
            "opened",
        )
        assertTrue(runCatching { openCalls.drop(afterCalls).last { it.slotId == slot }.request.materializeAsync() }.isFailure)
        seedSlotState(slots.value.getValue(slot).copy(status = SlotPlaybackStatus.ERROR, errorCode = PlaybackErrorCode.UNAVAILABLE))
        listeners.forEach(report)
    }

    /** Desktop and Apple devices report a slot error, Android an unavailable stream with a text of its own. */
    private fun failureReports(slot: Int, message: String) = listOf<(PlaybackEngineListener) -> Unit>(
        { it.onSlotError(slot, SlotErrorEvent(errorCode = PlaybackErrorCode.UNAVAILABLE, localizedMessage = message)) },
        { it.onStreamUnavailable(slot, PlaybackErrorCode.UNAVAILABLE, message) },
    )

    @Test
    fun aTunerThatCannotBeOpenedIsNotReportedAsAPortal() = test { store, engine, one, _ ->
        val expected = store.str(VmStringKey.ERR_JELLYFIN_OPEN_CHANNEL)
        for ((index, report) in failureReports(0, "portal text").withIndex()) {
            tunersBusy = true
            val beforeOpen = engine.openCalls.size
            store.openChannelInSinglePlayer(one)
            engine.failToOpen(0, one, beforeOpen, report)
            assertTrue(awaitCondition { store.uiState.value.singlePlayer.errorMessage != null }, "failed $index")
            assertEquals(expected, store.uiState.value.singlePlayer.errorMessage, "report $index")

            // A stream that did open and then fails is not a busy tuner.
            tunersBusy = false
            val opens = engine.openCalls.size
            store.retryCurrentStream()
            assertTrue(awaitCondition(6_000L) { engine.openCalls.size > opens }, "retry $index")
            engine.materializeLast(0, one)
            engine.listeners.forEach { it.onStreamUnavailable(0, PlaybackErrorCode.UNAVAILABLE, "portal text") }
            assertTrue(awaitCondition { store.uiState.value.singlePlayer.errorMessage == "portal text" }, "played $index")
            store.closeSinglePlayer()
            assertTrue(awaitCondition { !store.uiState.value.singlePlayer.isSinglePlayerOpen }, "closed $index")
        }
    }

    @Test
    fun aMultiViewTileSaysThatNoTunerCouldBeOpened() = test { store, engine, one, _ ->
        store.sync.saveSourceAndSync(store.uiState.value.sources.single().copy(maxConnections = 2), SourceSecrets())
        assertTrue(awaitCondition(10_000L) { store.uiState.value.multiViewBudget.isMultiViewSupported && !store.uiState.value.isSyncing })
        store.mutableUiState.update { it.copy(activeSection = NavSection.MULTI_VIEW) }
        tunersBusy = true
        val beforeOpen = engine.openCalls.size
        store.assignMultiViewChannels(listOf(one))
        assertTrue(awaitCondition { engine.openCalls.drop(beforeOpen).any { it.config.channelId == one.channelId } })
        val slot = engine.openCalls.drop(beforeOpen).last().slotId
        engine.failToOpen(slot, one, beforeOpen, failureReports(slot, "portal text").first())
        assertTrue(awaitCondition { store.uiState.value.multiView.tileErrors.isNotEmpty() }, "failed")
        assertEquals(listOf(store.str(VmStringKey.ERR_JELLYFIN_OPEN_CHANNEL)), store.uiState.value.multiView.tileErrors.values.toList())
    }

    @Test
    fun theGuidePreviewReturnsItsTuner() = test { store, engine, one, _ ->
        store.mutableUiState.update { it.copy(activeSection = NavSection.TV_GUIDE, previewInGuide = true) }
        store.previewChannelInGuide(one)
        engine.materializeLast(0, one)
        store.stopGuidePreview()
        assertTrue(awaitCondition(6_000L) { closed().size == 1 })
    }

    @Test
    fun leavingTheAppReturnsTheTunerAndComingBackOpensAnother() = test { store, engine, one, _ ->
        store.openChannelInSinglePlayer(one)
        engine.materializeLast(0, one)
        engine.emitFirstFrame()
        store.onBackgroundStop()
        assertTrue(awaitCondition(6_000L) { closed().size == 1 })
        val opens = engine.openCalls.size
        store.onForegroundStart()
        assertTrue(awaitCondition { engine.openCalls.size > opens })
        engine.materializeLast(0, one)
        assertEquals(2, opened().size)
        store.flushShutdownStopReports()
        assertEquals(2, closed().size)
    }

    @Test
    fun aMultiViewTileReturnsItsTunerWhenItIsRemoved() = test { store, engine, one, _ ->
        store.sync.saveSourceAndSync(store.uiState.value.sources.single().copy(maxConnections = 2), SourceSecrets())
        assertTrue(awaitCondition(10_000L) { store.uiState.value.multiViewBudget.isMultiViewSupported && !store.uiState.value.isSyncing })
        store.mutableUiState.update { it.copy(activeSection = NavSection.MULTI_VIEW) }
        store.assignMultiViewChannels(listOf(one))
        assertTrue(awaitCondition { engine.openCalls.any { it.config.channelId == one.channelId } })
        val slot = engine.openCalls.last().slotId
        engine.materializeLast(slot, one)
        store.releaseMultiViewPlayers()
        assertTrue(awaitCondition(6_000L) { closed().size == 1 })
    }

    @Test
    fun everyReloadOfAMultiViewTileOpensATunerAgain() = test { store, engine, one, _ ->
        store.sync.saveSourceAndSync(store.uiState.value.sources.single().copy(maxConnections = 2), SourceSecrets())
        assertTrue(awaitCondition(10_000L) { store.uiState.value.multiViewBudget.isMultiViewSupported && !store.uiState.value.isSyncing })
        store.mutableUiState.update { it.copy(activeSection = NavSection.MULTI_VIEW) }
        store.assignMultiViewChannels(listOf(one))
        assertTrue(awaitCondition { engine.openCalls.any { it.config.channelId == one.channelId } })
        val slot = engine.openCalls.last().slotId
        var url = engine.materializeLast(slot, one)
        store.streamFormatHintCache.put(one.channelId, one.sourceId, StreamFormat.HLS, flipXtreamUrl = false)
        for (reload in listOf({ engine.emitStreamEnded(slot) }, { store.retryMultiViewTile(slot) })) {
            engine.seedSlotState(engine.slots.value.getValue(slot).flipped(url))
            val opens = engine.openCalls.size
            reload()
            url = engine.reopened(slot, one, opens)
        }
    }

    @Test
    fun theFirstSignInKeepsLiveTvOnAndAnotherUserTurnsItOff() = test { store, _, _, _ ->
        // A restored backup can have the source without an account.
        store.jellyfinSecretStore.setJellyfinConfig(JellyfinConfig())
        store.signInJellyfinWithPassword(account.serverUrl, "viewer", "test-only")
        assertTrue(awaitCondition(10_000L) { "/LiveTv/Channels token-user" in calls && !store.uiState.value.isSyncing }, "loaded")
        assertTrue(store.uiState.value.jellyfinLiveTvEnabled)
        assertEquals(2, store.uiState.value.visibleChannels.size)

        signedInUser = "other"
        store.signInJellyfinWithPassword(account.serverUrl, "viewer", "test-only")
        assertTrue(awaitCondition(10_000L) { !store.uiState.value.jellyfinLiveTvEnabled }, "off")
    }

    @Test
    fun signingOutReturnsTheTunerBeforeTheTokenIsGivenUp() = test { store, engine, one, _ ->
        store.openChannelInSinglePlayer(one)
        engine.materializeLast(0, one)
        engine.emitStatus(0, SlotPlaybackStatus.READY)
        store.disconnectJellyfin()
        assertTrue(awaitCondition(6_000L) { calls.any { it.startsWith("/Sessions/Logout") } })
        val ends = calls.filter { it.startsWith("/LiveStreams/Close") || it.startsWith("/Sessions/Logout") }
        assertEquals(listOf("/LiveStreams/Close live-a token-a", "/Sessions/Logout token-a"), ends)
        assertTrue(awaitCondition { !store.uiState.value.jellyfinLiveTvEnabled })
    }

    @Test
    fun recordingIsRefusedWithoutAskingTheServer() = test { store, _, one, _ ->
        val start = System.currentTimeMillis() + 60_000L
        assertEquals(
            store.str(VmStringKey.ERR_RECORDING_JELLYFIN_LIVE),
            store.addRecording(one, "News", start, start + 60_000L),
        )
        assertFalse(store.dvr.scheduleFollowedProgrammeRecording(one, "News", start / 1000L, start / 1000L + 60L))
        assertFalse(store.canRecordAndWatch(one, desktop = true))
        // Handing the channel to another app or a cast device asks for its request, which opens nothing.
        assertNotNull(store.liveRequest(one))
        assertEquals(emptyList(), calls)
    }

    @Test
    fun aBackupKeepsTheSourceAndCarriesNoTuner() = test { store, engine, one, _ ->
        store.openChannelInSinglePlayer(one)
        engine.materializeLast(0, one)
        for (withCredentials in listOf(true, false)) {
            val passphrase = "test-only".takeIf { withCredentials }
            val backup = store.exportBackupJson(withCredentials, passphrase)
            val text = if (withCredentials) ConfigBackupCodec.decryptBackupJson(backup, "test-only") else backup
            assertFalse(JellyfinLiveTuner.PREF_OPEN_TUNERS in text || "live-a" in text)
            store.importBackupJson(backup, passphrase)
            assertTrue(awaitCondition { store.uiState.value.jellyfinLiveTvEnabled }, "$withCredentials")
            val source = store.uiState.value.sources.single()
            assertEquals(listOf(SourceType.JELLYFIN_LIVE.name, "100", "1"), source.run { listOf(sourceType, "$priority", "$maxConnections") })
        }
    }
}
