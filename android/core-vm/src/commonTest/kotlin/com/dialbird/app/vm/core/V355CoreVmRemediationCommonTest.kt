package com.dialbird.app.vm.core

import com.dialbird.app.GuideProgramFilter
import com.dialbird.app.MainUiState
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.SavedGuideSearches
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.DeviceMemoryTier
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.recording.Recording
import com.dialbird.app.store.CompositeJobRegistry
import com.dialbird.app.vm.PeriodicRefreshOutcome
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class V355CoreVmRemediationCommonTest {

    @Test
    fun mainUiStateParentPinVerifiedBlockedBehindProfileSelectionRequired() {
        val lockedPlaceholder = ProfileController.lockedPlaceholderProfile()
        val pickerState = MainUiState(
            activeProfile = lockedPlaceholder,
            parent = ParentRules(enabled = true, unlocked = true),
            kidsSettingsUnlocked = true,
        )
        assertTrue(pickerState.isProfileSelectionRequired)
        assertFalse(pickerState.isParentPinVerified)

        val adultUnlocked = MainUiState(
            activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Admin"),
            parent = ParentRules(enabled = true, unlocked = true),
        )
        assertFalse(adultUnlocked.isProfileSelectionRequired)
        assertTrue(adultUnlocked.isParentPinVerified)
    }

    @Test
    fun mainUiStateCatchupCapableSourceIdsCachesO1Lookup() {
        val src1 = PlaylistSourceEntity(
            id = "src-1",
            name = "Xtream",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val src2 = PlaylistSourceEntity(
            id = "src-2",
            name = "Disabled",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = false,
        )
        val src3 = PlaylistSourceEntity(
            id = "src-3",
            name = "HDHomeRun",
            sourceType = SourceType.HDHOMERUN.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val chCatchup = ChannelEntity(
            channelId = "c1",
            sourceId = "src-1",
            streamRef = "101",
            title = "Sports HD",
            hasCatchup = true,
        )
        val chPlain = ChannelEntity(
            channelId = "c3",
            sourceId = "src-3",
            streamRef = "http://example.com/live.m3u8",
            title = "News",
            hasCatchup = false,
        )
        val state = MainUiState(
            sources = listOf(src1, src2, src3),
            allEnabledChannels = listOf(chCatchup, chPlain),
        )
        assertEquals(setOf("src-1"), state.catchupCapableSourceIds)
        assertEquals(listOf("src-1"), state.vodCapableSources.map { it.id })
    }

    @Test
    fun pendingNasManifestRemovalJsonRoundTripsPipesAndDecodesLegacyFormat() {
        val entry = PendingNasManifestRemoval(
            targetId = "192.168.1.20/media|recordings",
            subdir = "Dialbird|TV/Show",
            recordingId = "rec|42",
        )
        val encoded = entry.encode()
        assertTrue(encoded.startsWith("{"))
        assertEquals(entry, PendingNasManifestRemoval.decode(encoded))

        val legacy = "192.168.1.20/media|Dialbird|rec-99"
        val decodedLegacy = PendingNasManifestRemoval.decode(legacy)
        assertNotNull(decodedLegacy)
        assertEquals("192.168.1.20/media", decodedLegacy.targetId)
        assertEquals("Dialbird", decodedLegacy.subdir)
        assertEquals("rec-99", decodedLegacy.recordingId)
    }

    @Test
    fun savedGuideSearchesIgnoresUnknownJsonKeysAndRemovesSymmetrically() {
        val prefs = InMemoryPreferencesStore()
        val owner = UserProfileEntity.DEFAULT_ID
        prefs.edit {
            putString(
                "guide_searches_v1_$owner",
                """[{"name":"  Playoffs ","query":"  NBA Playoffs ","category":"Sports","futureField":"ignored"}]""",
            )
        }
        val state = MainUiState(activeProfile = UserProfileEntity(id = owner, name = "Default"))
        val searches = SavedGuideSearches(prefs) { state }
        val loaded = searches.list(owner)
        assertEquals(1, loaded.size)
        assertEquals("  Playoffs ", loaded[0].name)

        val removed = searches.remove(
            owner,
            SavedGuideSearch(name = "playoffs", query = "nba playoffs", category = "SPORTS"),
        )
        assertTrue(removed)
        assertTrue(searches.list(owner).isEmpty())
    }

    @Test
    fun guideProgramFilterUsesPreIndexedRecordingLookup() {
        val ch1 = ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "1", title = "ESPN HD", bucket = "Sports")
        val ch2 = ChannelEntity(channelId = "c2", sourceId = "s1", streamRef = "2", title = "CNN", bucket = "News")
        val p1 = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "espn",
            startEpochSec = 1000L,
            endEpochSec = 2000L,
            title = "NBA Live",
            category = "Sports",
        )
        val p2 = EpgProgramEntity(
            sourceId = "s1",
            tvgIdLower = "cnn",
            startEpochSec = 1000L,
            endEpochSec = 2000L,
            title = "World News",
            category = "Sports",
        )
        val activeRec = Recording(
            id = "rec-1",
            channelId = "c1",
            sourceId = "s1",
            channelTitle = "ESPN HD",
            groupKey = "Sports",
            feedKey = "espn",
            title = "NBA Live",
            startMs = 900_000L,
            endMs = 2_100_000L,
            status = Recording.SCHEDULED,
        )
        val state = MainUiState(
            visibleChannels = listOf(ch1, ch2),
            recordings = listOf(activeRec),
        )
        val filter = GuideProgramFilter(
            search = SavedGuideSearch(name = "Sports", query = "Live", category = "Sports", excludeRecorded = true),
            zone = TimeZone.UTC,
            state = state,
        )
        assertFalse(filter.accepts(ch1, p1))
        assertTrue(filter.accepts(ch2, p2))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun compositeJobRegistryCancelsReplacedAndAllTrackedJobs() = runTest {
        val registry = CompositeJobRegistry()
        val firstStarted = CompletableDeferred<Unit>()
        val firstCancelled = CompletableDeferred<Unit>()
        val first = registry.launchKeyed(this, "k1") {
            firstStarted.complete(Unit)
            try {
                delay(60_000L)
            } finally {
                firstCancelled.complete(Unit)
            }
        }
        firstStarted.await()
        val secondStarted = CompletableDeferred<Unit>()
        val secondCancelled = CompletableDeferred<Unit>()
        val second = registry.launchKeyed(this, "k1") {
            secondStarted.complete(Unit)
            try {
                delay(60_000L)
            } finally {
                secondCancelled.complete(Unit)
            }
        }
        firstCancelled.await()
        secondStarted.await()
        assertTrue(first.isCancelled)
        assertTrue(second.isActive)

        val trackedStarted = CompletableDeferred<Unit>()
        val trackedCancelled = CompletableDeferred<Unit>()
        val tracked = registry.launchTracked(this) {
            trackedStarted.complete(Unit)
            try {
                delay(60_000L)
            } finally {
                trackedCancelled.complete(Unit)
            }
        }
        trackedStarted.await()
        assertTrue(tracked.isActive)

        registry.cancelAll()
        runCurrent()
        assertTrue(second.isCancelled)
        assertTrue(secondCancelled.isCompleted)
        assertTrue(tracked.isCancelled)
        assertTrue(trackedCancelled.isCompleted)
        assertTrue(registry.isCleared())

        val postClear = registry.launchTracked(this) { delay(60_000L) }
        assertTrue(postClear.isCancelled)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun periodicSyncSchedulerHonorsForceUpdateFromStoppedAndDrainsStaleWake() = runTest {
        val calls = mutableListOf<Boolean>()
        val done = CompletableDeferred<Unit>()
        val sched = InProcessPeriodicSyncScheduler(
            scope = this,
            refresh = { allowBusy ->
                calls.add(allowBusy)
                done.complete(Unit)
                PeriodicRefreshOutcome.STARTED
            },
            initialDelayMs = 60_000L,
            checkIntervalMs = 60_000L,
        )
        sched.nudge()
        sched.configure(intervalHours = 6, enabled = true, forceUpdate = true)
        runCurrent()
        assertTrue(done.isCompleted)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(1, calls.size)
        assertEquals(false, calls[0])
        sched.stop()
        assertFalse(sched.isRunning)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun playbackEngineTilePlaybackReplacesPendingOpenAtomicallyAndForwardsCaps() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val firstOpenStarted = CompletableDeferred<Unit>()
        val firstOpenCancelled = CompletableDeferred<Unit>()
        val firstOpenGate = CompletableDeferred<Unit>()
        val appliedCaps = mutableListOf<Int>()
        val videoCaps = mutableListOf<List<Int>>()

        val engine = object : PlaybackEngine {
            private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
            override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()
            override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
                override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                    if (request.url.endsWith("slow")) {
                        firstOpenStarted.complete(Unit)
                        try {
                            firstOpenGate.await()
                        } catch (c: CancellationException) {
                            firstOpenCancelled.complete(Unit)
                            throw c
                        }
                    }
                    _slots.value = _slots.value + (slotId to PlayerSlotState(slotId = slotId, channelId = config.channelId, currentStreamUrl = request.url))
                }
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
                override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot(
                    videoWidth = 0,
                    videoHeight = 0,
                    frameRate = 0f,
                    videoMime = "",
                    videoCodec = "",
                    videoBitrateKbps = 0,
                    bitrateEstimated = false,
                    audioMime = "",
                    audioChannels = 0,
                    audioSampleRateHz = 0,
                    bufferedDurationMs = 0L,
                    droppedFrames = 0,
                    decoderMode = "",
                    isLive = false,
                    playbackSpeed = 1f,
                )
            }
            override fun releaseSlot(slotId: Int) {
                _slots.value = _slots.value - slotId
            }
            override fun supportsSoftwareVideoDecoder(): Boolean = true
            override fun recommendedMaxMultiViewSlots(): Int = 4
            override fun applyLiveSettings(slotId: Int, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
                appliedCaps.add(slotId)
            }
            override fun updateMultiViewSlotVideoCap(slotId: Int, maxWidth: Int, maxHeight: Int, maxFps: Int) {
                videoCaps += listOf(slotId, maxWidth, maxHeight, maxFps)
            }
        }

        val tileScope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        try {
            val tiles = PlaybackEngineTilePlayback(engine, tileScope, dispatcher)
            val slot = tiles.getOrCreateSlot(slotIndex = 1, isMultiView = true)
            tiles.playStream(slot, "ch1", ResolvedPlaybackRequest(url = "https://example.com/slow", userAgent = "DialbirdTest/1.0"))
            runCurrent()
            assertTrue(firstOpenStarted.isCompleted)
            assertTrue(engine.slots.value.isEmpty())

            tiles.playStream(slot, "ch2", ResolvedPlaybackRequest(url = "https://example.com/fast", userAgent = "DialbirdTest/1.0"))
            runCurrent()
            assertTrue(firstOpenCancelled.isCompleted)
            firstOpenGate.complete(Unit)
            runCurrent()

            assertEquals("https://example.com/fast", engine.slots.value[1]?.currentStreamUrl)
            assertEquals("ch2", engine.slots.value[1]?.channelId)

            tiles.updateMultiViewTileVideoCaps(layout = "2x2", focusedSlotIndex = 1, tileCount = 2, smartScalingEnabled = true)
            assertTrue(1 in appliedCaps)
            val expected = MultiViewBudgetPolicy.computeTileVideoCap(
                layout = "2x2", tileIndex = 1, focusedTileIndex = 1, tileCount = 2,
                memoryTier = DeviceMemoryTier.STANDARD, smartScalingEnabled = true,
            )
            assertTrue(listOf(1, expected.maxWidth, expected.maxHeight, expected.maxFrameRate) in videoCaps)
        } finally {
            tileScope.cancel()
        }
    }
}
