package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain

/** The long-running guide loop must keep publishing while unrelated state changes around it. */
@OptIn(ExperimentalCoroutinesApi::class)
class EpgLoopPublishTest {

    /** Runs [beforeDispatch] just before a block is queued, like another writer that wins the race to Main. */
    private class RacingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        var beforeDispatch: () -> Unit = {}
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            beforeDispatch()
            delegate.dispatch(context, block)
        }
    }

    private class Harness(
        val store: DialbirdStore,
        val main: RacingDispatcher,
        val startSec: Long,
        private val platform: ControllableStorePlatformHost,
        private val scheduler: TestCoroutineScheduler,
    ) {
        suspend fun driveUntil(what: String, stepMs: Long, maxSteps: Int, condition: () -> Boolean) {
            repeat(maxSteps) {
                if (condition()) return
                platform.nowMs += stepMs
                platform.elapsedMs += stepMs
                scheduler.advanceTimeBy(stepMs)
                scheduler.runCurrent()
                // Room answers on its own threads.
                delay(10L)
            }
            if (!condition()) fail("Timed out waiting for $what")
        }
    }

    private val sportsChannel = ChannelEntity(
        channelId = "sports-1",
        sourceId = "s1",
        streamRef = "https://example.com/1.ts",
        tvgId = "sports1",
        tvgIdLower = "sports1",
        title = "Arena 1",
        rawGroup = "Sports Events",
        bucket = "Sports Events",
    )
    private val shortGuideChannel = sportsChannel.copy(
        channelId = "short-1",
        streamRef = "https://example.com/2.ts",
        tvgId = "",
        tvgIdLower = "",
        title = "Local 2",
        rawGroup = "Local",
        bucket = "Local",
    )

    private fun program(title: String, start: Long, end: Long) = EpgProgramEntity(
        sourceId = "s1",
        tvgIdLower = "sports1",
        startEpochSec = start,
        endEpochSec = end,
        title = title,
    )

    private fun withGuideLoop(block: suspend (Harness) -> Unit) = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val worker = StandardTestDispatcher(scheduler)
        val main = RacingDispatcher(worker)
        Dispatchers.setMain(worker)
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>().setDriver(BundledSQLiteDriver()).build()
        val scope = CoroutineScope(SupervisorJob() + worker)
        val platform = ControllableStorePlatformHost()
        val startSec = platform.nowMs / 1000L
        var store: DialbirdStore? = null
        try {
            val source = PlaylistSourceEntity(
                id = "s1",
                name = "Live",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            )
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(listOf(sportsChannel, shortGuideChannel))
            db.epgProgramDao().insertBatch(
                listOf(
                    program("Lions vs Bears", startSec - 600L, startSec + EVENT_SWITCH_SEC),
                    program("Hawks vs Rams", startSec + EVENT_SWITCH_SEC, startSec + 4L * EVENT_SWITCH_SEC),
                ),
            )
            val created = DialbirdStore(
                parentScope = scope,
                dbProvider = { db },
                playbackEngine = StoreTestPlaybackEngine(),
                storePlatform = platform,
                ioDispatcher = worker,
                mainImmediate = main,
                autoStartStartupLoads = false,
            ).also { store = it }
            val channels = listOf(sportsChannel, shortGuideChannel)
            created.hostLifecycle.isHostForeground = true
            created.catalogProjection.enabledChannelsById = channels.associateBy { it.channelId }
            created.uiStateHolder.update {
                it.copy(sources = listOf(source), allEnabledChannels = channels, visibleChannels = channels)
            }
            block(Harness(created, main, startSec, platform, scheduler))
        } finally {
            main.beforeDispatch = {}
            store?.onCleared()
            scope.cancel()
            scheduler.runCurrent()
            db.close()
            Dispatchers.resetMain()
        }
    }

    private fun DialbirdStore.setDecoder(mode: String) = uiStateHolder.update {
        it.copy(channelPrefs = mapOf("sports-1" to ChannelPrefEntity(channelId = "sports-1", preferredVideoDecoder = mode)))
    }

    private fun DialbirdStore.liveEvents() = uiState.value.providerEvents.filter { it.isLive }.map { it.title }

    private suspend fun Harness.assertNextEventGoesLive() {
        driveUntil("the next event to go live", stepMs = 30_000L, maxSteps = 120) { store.liveEvents() == listOf("Hawks vs Rams") }
        assertEquals(listOf("Hawks vs Rams"), store.uiState.value.providerEvents.map { it.title })
    }

    @Test
    fun decoderChangeBeforeTheLoopStartsKeepsEventCardsUpdating() = withGuideLoop { h ->
        h.store.epgGuide.rebuildEpgAndSportsIndex()
        h.store.setDecoder("SOFTWARE")
        h.assertNextEventGoesLive()
    }

    @Test
    fun decoderChangeBeforeTheFirstEventSweepKeepsEventCardsUpdating() = withGuideLoop { h ->
        h.store.epgGuide.rebuildEpgAndSportsIndex()
        h.driveUntil("the guide summary", stepMs = 1_000L, maxSteps = 500) { h.store.uiState.value.epgByChannelId.isNotEmpty() }
        h.store.setDecoder("SOFTWARE")
        h.assertNextEventGoesLive()
    }

    @Test
    fun decoderChangeAfterTheFirstEventSweepKeepsEventCardsUpdating() = withGuideLoop { h ->
        h.store.epgGuide.rebuildEpgAndSportsIndex()
        h.driveUntil("the first event", stepMs = 1_000L, maxSteps = 500) { h.store.liveEvents() == listOf("Lions vs Bears") }
        h.store.setDecoder("SOFTWARE")
        h.assertNextEventGoesLive()
    }

    @Test
    fun guideSummariesSurviveConcurrentShortGuideWrites() = withGuideLoop { h ->
        val shortGuide = listOf(program("Local News", h.startSec - 600L, h.startSec + 4L * EVENT_SWITCH_SEC))
        h.main.beforeDispatch = {
            h.store.uiStateHolder.update { it.copy(epgByChannelId = it.epgByChannelId + ("short-1" to shortGuide)) }
        }
        h.store.epgGuide.rebuildEpgAndSportsIndex()
        h.driveUntil("the guide summary", stepMs = 1_000L, maxSteps = 500) { "sports-1" in h.store.uiState.value.epgByChannelId }
        val guide = h.store.uiState.value.epgByChannelId
        assertEquals("Lions vs Bears", guide.getValue("sports-1").first().title)
        assertTrue("short-1" in guide, "the concurrent write is kept")
    }

    private companion object {
        const val EVENT_SWITCH_SEC = 1_800L
    }
}
