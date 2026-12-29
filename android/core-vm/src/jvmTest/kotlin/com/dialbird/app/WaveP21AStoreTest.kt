package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class WaveP21AStoreTest {

    private class TrackingPreferencesStore(
        private val delegate: InMemoryPreferencesStore = InMemoryPreferencesStore(),
    ) : PreferencesStore by delegate {
        val syncCommitCount = AtomicInteger(0)
        val asyncApplyCount = AtomicInteger(0)

        override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
            if (commit) syncCommitCount.incrementAndGet() else asyncApplyCount.incrementAndGet()
            return delegate.edit(commit, block)
        }
    }

    private class FakeSlotHandle : PlayerSlotHandle {
        override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun stop() = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun setAudioDelayMs(delayMs: Long) = Unit
        override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
        override fun selectTrack(type: TrackType, trackId: String?) = Unit
        override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
        override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
    }

    private class FakeMultiViewEngine : PlaybackEngine {
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()
        override fun acquireSlot(slotId: Int): PlayerSlotHandle = FakeSlotHandle()
        override fun releaseSlot(slotId: Int) = Unit
        override fun setFocusedAudioSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 4
        override fun addListener(listener: PlaybackEngineListener) = Unit
        override fun removeListener(listener: PlaybackEngineListener) = Unit
        override fun releaseAll() = Unit
    }

    @Test
    fun m205_uiWatchlistAndUxSettingTogglesUseAsyncApply() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-p21a-m205-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep21a-m205")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = TrackingPreferencesStore()
        prefs.edit(commit = true) { putBoolean("onboarding_completed", true) }
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = FakeMultiViewEngine(),
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                val syncBefore = prefs.syncCommitCount.get()
                val asyncBefore = prefs.asyncApplyCount.get()

                val added = store.toggleVodWatchlist(
                    VodWatchlistItem(
                        itemKey = "movie:99",
                        itemKind = "movie",
                        itemId = "99",
                        title = "Example Movie",
                    ),
                )
                assertTrue(added)
                store.setShowFormatBadges(false)

                assertEquals(syncBefore, prefs.syncCommitCount.get())
                assertTrue(prefs.asyncApplyCount.get() >= asyncBefore + 2)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun m196_autoFillMultiViewPopulatesCacheAndAssignsTilesColdAndWarm() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-p21a-m196-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep21a-m196")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) { putBoolean("onboarding_completed", true) }
        }
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = FakeMultiViewEngine(),
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                val src = PlaylistSourceEntity(
                    id = "s1",
                    name = "Sports Provider",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.entries.first().name,
                    maxConnections = 4,
                    enabled = true,
                )
                val ch1 = ChannelEntity(
                    channelId = "sp1",
                    sourceId = "s1",
                    title = "ESPN HD",
                    bucket = "US Sports",
                    visibility = "visible",
                    streamRef = "https://cdn.example.com/1.ts",
                    heightPx = 1080,
                )
                val ch2 = ChannelEntity(
                    channelId = "sp2",
                    sourceId = "s1",
                    title = "NFL Network",
                    bucket = "US Sports",
                    visibility = "visible",
                    streamRef = "https://cdn.example.com/2.ts",
                    heightPx = 1080,
                )
                store.onForegroundStart()
                store.uiStateHolder.update { cur ->
                    cur.copy(
                        activeSection = NavSection.MULTI_VIEW,
                        sources = listOf(src),
                        visibleChannels = listOf(ch1, ch2),
                        allEnabledChannels = listOf(ch1, ch2),
                        catalogRevision = 42L,
                        multiViewBudget = MultiViewBudgetPolicy.computeBudget(
                            enabledSources = listOf(src),
                            deviceDecoderCap = 4,
                        ),
                    )
                }
                // Cold cache invocation
                store.autoFillMultiView()
                assertTrue(awaitCondition { store.uiState.value.multiView.tileChannels.size == 2 })
                // Warm cache invocation
                store.autoFillMultiView()
                assertTrue(awaitCondition { store.uiState.value.multiView.tileChannels.size == 2 })
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }
}
