package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vm.core.PlaybackEngineTilePlayback
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.MpvAudioMatrix
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** D-06: provider connection limits shared between Desktop live viewing and the out-of-process DVR agent. */
class V343DesktopStreamCapacityTest {
    private val quotaA = ProviderQuota(account = "acct-a", limit = 1)

    private fun rec(
        id: String,
        status: String,
        startMs: Long,
        endMs: Long,
        sourceId: String = "src-a",
    ) = Recording(
        id = id,
        channelId = "ch-$id",
        sourceId = sourceId,
        channelTitle = "Channel $id",
        groupKey = "g",
        feedKey = "ch-$id",
        title = "Show $id",
        startMs = startMs,
        endMs = endMs,
        status = status,
    )

    private fun quotaFor(sourceId: String): ProviderQuota =
        if (sourceId == "src-a") quotaA else ProviderQuota(sourceId, ProviderQuota.DEVICE_LIMIT)

    @Test
    fun delayedCapacityFailureCannotStopReplacement() = runBlocking {
        val capacity = StreamCapacity()
        val leases = DesktopViewerCapacityLeases(capacity, Dispatchers.Unconfined)
        assertTrue(capacity.record(Any(), quotaA))
        val generation = leases.beginOpen(0)
        assertEquals(
            DesktopViewerCapacityLeases.AcquireResult.LIMIT_REACHED,
            leases.acquire(0, generation, quotaA, isAudible = { true }, onPreempted = {}),
        )
        var failed = 0
        leases.failIfCurrent(0, generation) { failed++ }
        leases.forget(0)
        leases.failIfCurrent(0, generation) { failed++ }
        assertEquals(1, failed)
    }

    @Test
    fun scheduledCapturePreemptsContendedViewerAtStartAndRefusesNewViewersWhileActive() {
        val capacity = StreamCapacity()
        val mirror = DesktopRecordingCapacityMirror(capacity = capacity)
        var viewerPaused = 0
        val viewer = Any()
        assertTrue(capacity.watch(viewer, quotaA) { viewerPaused++ })
        // recordingWillInterruptViewing on Desktop: the live viewer holds the account's only connection.
        assertTrue(capacity.willInterruptViewing(quotaA))

        val start = 1_000_000L
        val scheduled = rec("r1", Recording.SCHEDULED, startMs = start, endMs = start + 3_600_000L)
        val wake = mirror.sync(listOf(scheduled), nowMs = start - 60_000L, quotaFor = ::quotaFor)
        assertEquals("next boundary is the pre-emption lead before start", start - DesktopRecordingCapacityMirror.START_LEAD_MS, wake)
        assertEquals(0, viewerPaused)
        assertTrue(capacity.owns(viewer))

        mirror.sync(listOf(scheduled), nowMs = start - 1_000L, quotaFor = ::quotaFor)
        assertEquals("the contended live viewer is paused before the agent connects", 1, viewerPaused)
        assertFalse(capacity.owns(viewer))
        assertEquals(setOf("r1"), mirror.heldRecordingIds())

        // While the agent captures, a new viewer on the same account is refused (provider limit), another account is fine.
        val active = scheduled.copy(status = Recording.ACTIVE)
        mirror.sync(listOf(active), nowMs = start + 5_000L, quotaFor = ::quotaFor)
        assertFalse(capacity.watch(Any(), quotaA) {})
        assertTrue(capacity.watch(Any(), ProviderQuota("acct-b", 1)) {})
        // Re-syncing an already-held capture is idempotent.
        mirror.sync(listOf(active), nowMs = start + 6_000L, quotaFor = ::quotaFor)
        assertEquals(1, viewerPaused)

        // Capture finished: the connection is free again.
        val done = active.copy(status = Recording.COMPLETE)
        assertNull(mirror.sync(listOf(done), nowMs = start + 3_700_000L, quotaFor = ::quotaFor))
        assertTrue(mirror.heldRecordingIds().isEmpty())
        assertTrue(capacity.watch(Any(), quotaA) {})
    }

    @Test
    fun staleScheduledRowsNasRowsAndDisabledDvrNeverBlockViewing() {
        val capacity = StreamCapacity()
        val mirror = DesktopRecordingCapacityMirror(capacity = capacity)
        val start = 5_000_000L
        val nas = rec("nas", Recording.ACTIVE, start, start + 600_000L, sourceId = Recording.NAS_SHARED_SOURCE_ID)
        val neverStarted = rec("stale", Recording.SCHEDULED, start, start + 3_600_000L)

        mirror.sync(listOf(nas), nowMs = start + 1_000L, quotaFor = ::quotaFor)
        assertTrue("shared-NAS rows are other devices' captures", mirror.heldRecordingIds().isEmpty())

        mirror.sync(listOf(neverStarted), nowMs = start + 1_000L, quotaFor = ::quotaFor)
        assertEquals(setOf("stale"), mirror.heldRecordingIds())
        // The agent never turned it ACTIVE: stop holding the connection after the grace period.
        mirror.sync(listOf(neverStarted), nowMs = start + DesktopRecordingCapacityMirror.SCHEDULED_GRACE_MS + 1L, quotaFor = ::quotaFor)
        assertTrue(mirror.heldRecordingIds().isEmpty())
        assertTrue(capacity.watch(Any(), quotaA) {})

        // DVR module disabled -> DesktopMain passes an empty list -> nothing held.
        mirror.sync(emptyList(), nowMs = start, quotaFor = ::quotaFor)
        assertTrue(mirror.heldRecordingIds().isEmpty())
    }

    @Test
    fun captureThatCannotGetAConnectionIsNotHeld() {
        val capacity = StreamCapacity()
        val mirror = DesktopRecordingCapacityMirror(capacity = capacity)
        val start = 9_000_000L
        val first = rec("a", Recording.ACTIVE, start, start + 600_000L)
        val second = rec("b", Recording.ACTIVE, start, start + 600_000L).copy(channelId = "ch-other")
        mirror.sync(listOf(first, second), nowMs = start + 1_000L, quotaFor = ::quotaFor)
        assertEquals("only one capture fits a 1-connection account", 1, mirror.heldRecordingIds().size)
        mirror.releaseAll()
        assertTrue(capacity.watch(Any(), quotaA) {})
    }

    @Test
    fun desktopSlotsHoldWatchLeasesAndStopWithRecordingHandoff() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-capacity-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val raw = LibMpvPlaybackEngine(paths = paths)
        raw.nativeInitHookForTest = { throw UnsatisfiedLinkError("test: libmpv-2.dll unavailable") }
        val capacity = StreamCapacity()
        val engine = DesktopPlaybackEngine(
            delegate = raw,
            viewerLeases = DesktopViewerCapacityLeases(capacity = capacity, ownerDispatcher = Dispatchers.Unconfined),
        )
        val unavailable = CopyOnWriteArrayList<Triple<Int, PlaybackErrorCode, String>>()
        engine.addListener(
            object : PlaybackEngineListener {
                override fun onStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) {
                    unavailable.add(Triple(slotId, errorCode, message))
                }
            },
        )
        val request = ResolvedPlaybackRequest(
            url = "http://192.168.1.50:8080/live/ch1.ts",
            userAgent = "DialbirdDesktopTest/3.4.3",
            allowPrivateLan = true,
            quota = quotaA,
        )
        try {
            val live = engine.acquireSlot(0)
            live.open(request, SlotPlaybackConfig(channelId = "ch-1", isLive = true, playWhenReady = true))
            assertTrue("the live slot holds the account's watch lease", live.ownsCapacityLease())
            assertTrue(capacity.willInterruptViewing(quotaA))
            // Shared multi-view code checks StreamCapacity.owns(tile.capacityOwner): it must resolve to the lease token.
            val tilePlayback = PlaybackEngineTilePlayback(engine, CoroutineScope(Dispatchers.Unconfined))
            val tileOwner = tilePlayback.getSlot(0)?.capacityOwner
            assertTrue(tileOwner === engine.capacityLeaseOwner(0))
            assertTrue(capacity.owns(tileOwner!!))

            // A multi-view tile on the same 1-connection account is refused with the provider-limit reason.
            val tile = engine.acquireSlot(1)
            tile.open(request, SlotPlaybackConfig(channelId = "ch-2", isLive = true, isMultiView = true))
            withTimeout(5_000L) { while (unavailable.none { it.first == 1 }) delay(10) }
            val refused = unavailable.first { it.first == 1 }
            assertEquals(PlaybackErrorCode.UNAVAILABLE, refused.second)
            assertEquals(DesktopCapacityMessages.English.providerConnectionLimit(), refused.third)
            assertFalse(tile.ownsCapacityLease())

            // A capture starting on that account takes the connection: the live slot stops with RECORDING_HANDOFF.
            assertTrue(capacity.record(Any(), quotaA))
            withTimeout(5_000L) { while (unavailable.none { it.first == 0 }) delay(10) }
            val handoff = unavailable.first { it.first == 0 }
            assertEquals(PlaybackErrorCode.RECORDING_HANDOFF, handoff.second)
            assertEquals(DesktopCapacityMessages.English.recordingHandoff(), handoff.third)
            assertFalse("resume must re-open instead of un-pausing a dropped stream", live.ownsCapacityLease())
            withTimeout(5_000L) {
                while (engine.slots.value[0]?.errorCode != PlaybackErrorCode.RECORDING_HANDOFF) delay(10)
            }
            assertEquals(SlotPlaybackStatus.ERROR, engine.slots.value[0]?.status)
            assertEquals(false, engine.slots.value[0]?.playWhenReady)

            // Streams without a provider quota (local/Plex/recording playback) need no lease.
            live.open(request.copy(quota = null), SlotPlaybackConfig(channelId = "local", isLive = false))
            assertTrue(live.ownsCapacityLease())

            // Stopping a leased slot returns its connection.
            val otherAccount = ProviderQuota("acct-c", 1)
            tile.open(request.copy(quota = otherAccount), SlotPlaybackConfig(channelId = "ch-3", isLive = true))
            assertTrue(tile.ownsCapacityLease())
            tile.stop()
            assertTrue(capacity.watch(Any(), otherAccount) {})
        } finally {
            engine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rejectedProviderSwitchReleasesTheOldLeaseAndKeepsTheOtherRecorder() = runBlocking {
        val capacity = StreamCapacity()
        val leases = DesktopViewerCapacityLeases(capacity, Dispatchers.Unconfined)
        val quotaB = ProviderQuota(account = "acct-b", limit = 1)
        val recorder = Any()
        val first = leases.beginOpen(0)
        assertEquals(DesktopViewerCapacityLeases.AcquireResult.ACQUIRED, leases.acquire(0, first, quotaA, { true }) {})
        assertTrue(capacity.record(recorder, quotaB))
        val second = leases.beginOpen(0)
        assertEquals(DesktopViewerCapacityLeases.AcquireResult.LIMIT_REACHED, leases.acquire(0, second, quotaB, { true }) {})
        assertEquals(0, capacity.accountUsage(quotaA.account))
        assertFalse(leases.ownsLease(0))
        leases.releaseIfCurrent(0, second)
        leases.forget(0)
        leases.releaseAll()
        assertTrue(capacity.owns(recorder))
        assertEquals(1, capacity.accountUsage(quotaB.account))
        assertTrue(capacity.watch(Any(), quotaA) {})
    }

    @Test
    fun failedOrCancelledOpenNeverLeaksItsViewerLease() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-capacity-leak-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val raw = LibMpvPlaybackEngine(paths = paths)
        raw.nativeInitHookForTest = { throw UnsatisfiedLinkError("test: libmpv-2.dll unavailable") }
        val capacity = StreamCapacity()
        val leases = DesktopViewerCapacityLeases(capacity = capacity, ownerDispatcher = Dispatchers.Unconfined)
        val request = ResolvedPlaybackRequest(
            url = "http://192.168.1.50:8080/live/ch1.ts",
            userAgent = "DialbirdDesktopTest/3.4.3",
            allowPrivateLan = true,
            quota = quotaA,
        )
        val config = SlotPlaybackConfig(channelId = "ch-1", isLive = true, playWhenReady = true)
        val realSlot = raw.acquireSlot(0)
        val openStarted = CompletableDeferred<Unit>()
        var mode = "throw"
        val inner = object : com.dialbird.app.player.api.PlayerSlotHandle by realSlot {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
                when (mode) {
                    "throw" -> throw IOException("test: demuxer failed")
                    else -> {
                        openStarted.complete(Unit)
                        awaitCancellation()
                    }
                }
            }
        }
        val handle = CapacityLeasedSlotHandle(
            slotId = 0,
            inner = inner,
            engine = raw,
            leases = leases,
            messages = { DesktopCapacityMessages.English },
            failureScope = CoroutineScope(Dispatchers.Unconfined),
        )
        try {
            // A failing open propagates its error and hands the account's only connection back.
            try {
                handle.open(request, config)
                fail("the inner open failure must propagate")
            } catch (expected: IOException) {
                assertEquals("test: demuxer failed", expected.message)
            }
            assertFalse(capacity.owns(leases.capacityOwner(0)))
            val probe = Any()
            assertTrue("no leaked lease may block the next viewer", capacity.watch(probe, quotaA) {})
            capacity.release(probe)

            // A cancelled open (the lease was granted, the stream never finished opening) releases it as well.
            mode = "suspend"
            val job = launch(Dispatchers.Default) { handle.open(request, config) }
            withTimeout(5_000L) { openStarted.await() }
            assertTrue("the open in flight holds the lease", capacity.owns(leases.capacityOwner(0)))
            job.cancelAndJoin()
            assertFalse("cancellation must release the lease", capacity.owns(leases.capacityOwner(0)))
            val next = Any()
            assertTrue(capacity.watch(next, quotaA) {})
            capacity.release(next)
        } finally {
            raw.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun forgetOrStopWhileAcquireWaitsForTheOwnerThreadSupersedesIt() = runBlocking {
        val capacity = StreamCapacity()
        val leases = DesktopViewerCapacityLeases(capacity = capacity, ownerDispatcher = Dispatchers.Unconfined)

        // releaseSlot() -> forget() lands between the open's beginOpen() and its dispatched acquire.
        val forgotten = leases.beginOpen(3)
        leases.forget(3)
        assertEquals(
            DesktopViewerCapacityLeases.AcquireResult.SUPERSEDED,
            leases.acquire(3, forgotten, quotaA, isAudible = { true }, onPreempted = {}),
        )
        assertFalse("a released slot must not resurrect its lease", capacity.owns(leases.capacityOwner(3)))
        assertTrue(leases.ownsLease(3))

        // stop() in the same window also wins.
        val stopped = leases.beginOpen(3)
        leases.release(3)
        assertEquals(
            DesktopViewerCapacityLeases.AcquireResult.SUPERSEDED,
            leases.acquire(3, stopped, quotaA, isAudible = { true }, onPreempted = {}),
        )
        assertFalse(capacity.owns(leases.capacityOwner(3)))

        // A failed older open never drops the lease a newer open on the same slot acquired.
        val older = leases.beginOpen(3)
        val newer = leases.beginOpen(3)
        assertEquals(
            DesktopViewerCapacityLeases.AcquireResult.ACQUIRED,
            leases.acquire(3, newer, quotaA, isAudible = { true }, onPreempted = {}),
        )
        leases.releaseIfCurrent(3, older)
        assertTrue(capacity.owns(leases.capacityOwner(3)))
        leases.releaseIfCurrent(3, newer)
        assertFalse(capacity.owns(leases.capacityOwner(3)))
    }

    @Test
    fun forgetOrStopLandingBetweenTheGenerationCheckAndTheWatchStillWins() = runBlocking {
        val capacity = StreamCapacity()
        val leases = DesktopViewerCapacityLeases(capacity = capacity, ownerDispatcher = Dispatchers.Unconfined)

        // An off-EDT forget() runs after acquire() passed its generation check but before the slot is marked held,
        // so its held.remove() finds nothing to release: acquire itself must give the lease back.
        val forgotten = leases.beginOpen(5)
        leases.afterGenerationCheckForTest = {
            leases.afterGenerationCheckForTest = null
            val other = Thread { leases.forget(5) }
            other.start()
            other.join()
        }
        assertEquals(
            DesktopViewerCapacityLeases.AcquireResult.SUPERSEDED,
            leases.acquire(5, forgotten, quotaA, isAudible = { true }, onPreempted = {}),
        )
        assertFalse("the forgotten slot must not keep the watch lease", capacity.owns(leases.capacityOwner(5)))
        assertTrue("a forgotten slot needs no lease", leases.ownsLease(5))
        assertTrue("the account's only connection is free again", capacity.watch(Any(), quotaA) {})
    }

    @Test
    fun releaseIfCurrentNeverSupersedesANewerOpenThatRacesIt() {
        val leases = DesktopViewerCapacityLeases(capacity = StreamCapacity(), ownerDispatcher = Dispatchers.Unconfined)
        // A cancelled open's finally (IO thread) races the next open's beginOpen() (EDT) on the same slot.
        repeat(2_000) { round ->
            val failed = leases.beginOpen(6)
            val start = java.util.concurrent.CountDownLatch(1)
            val releaser = Thread {
                start.await()
                leases.releaseIfCurrent(6, failed)
            }
            releaser.start()
            start.countDown()
            val newer = leases.beginOpen(6)
            releaser.join()
            val result = runBlocking {
                leases.acquire(6, newer, ProviderQuota("acct-race", 1), isAudible = { true }, onPreempted = {})
            }
            assertEquals("round $round: the newer open keeps its generation", DesktopViewerCapacityLeases.AcquireResult.ACQUIRED, result)
            leases.release(6)
        }
    }

    @Test
    fun releaseAllSupersedesOpensStillWaitingForTheOwnerThread() = runBlocking {
        val capacity = StreamCapacity()
        val leases = DesktopViewerCapacityLeases(capacity = capacity, ownerDispatcher = Dispatchers.Unconfined)
        val holding = leases.beginOpen(1)
        assertEquals(
            DesktopViewerCapacityLeases.AcquireResult.ACQUIRED,
            leases.acquire(1, holding, ProviderQuota("acct-b", 2), isAudible = { true }, onPreempted = {}),
        )
        // Slot 2's open has begun, but its acquire has not reached the owner thread yet (nothing held for it).
        val waiting = leases.beginOpen(2)

        leases.releaseAll()

        assertFalse(capacity.owns(leases.capacityOwner(1)))
        assertEquals(
            "an open that began before releaseAll() never takes a lease after it",
            DesktopViewerCapacityLeases.AcquireResult.SUPERSEDED,
            leases.acquire(2, waiting, quotaA, isAudible = { true }, onPreempted = {}),
        )
        assertFalse(capacity.owns(leases.capacityOwner(2)))
    }

    @Test
    fun capacityAudibilityFollowsMuteVolumeAndMultiViewAudioFocus() {
        // Same rule as mpv's effective mute: only the focused multi-view tile with volume > 0 is heard.
        assertTrue(MpvAudioMatrix.isAudibleSlot(false, 1f, isMultiView = false, slotId = 2, focusedAudioSlotId = 0))
        assertTrue(MpvAudioMatrix.isAudibleSlot(false, 1f, isMultiView = true, slotId = 2, focusedAudioSlotId = 2))
        assertFalse(MpvAudioMatrix.isAudibleSlot(false, 1f, isMultiView = true, slotId = 2, focusedAudioSlotId = 0))
        assertFalse(MpvAudioMatrix.isAudibleSlot(true, 1f, isMultiView = false, slotId = 0, focusedAudioSlotId = 0))
        assertFalse(MpvAudioMatrix.isAudibleSlot(false, 0.0005f, isMultiView = false, slotId = 0, focusedAudioSlotId = 0))

        val tempDir = Files.createTempDirectory("dialbird-v343-capacity-audible-").toFile()
        val raw = LibMpvPlaybackEngine(paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories())
        raw.nativeInitHookForTest = { throw UnsatisfiedLinkError("test: libmpv-2.dll unavailable") }
        try {
            val slot = raw.acquireSlot(0)
            assertTrue(raw.isSlotEffectivelyAudible(0))
            slot.setVolume(0f)
            assertFalse("a zero-volume viewer is silent and should be pre-empted first", raw.isSlotEffectivelyAudible(0))
            slot.setVolume(0.8f)
            raw.setSlotMute(0, true)
            assertFalse(raw.isSlotEffectivelyAudible(0))
            assertFalse("unknown slots are never audible", raw.isSlotEffectivelyAudible(7))
        } finally {
            raw.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun desktopPlaybackEngineReuseAfterReleaseAllStillDeliversRecordingHandoff() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-capacity-reuse-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val raw = LibMpvPlaybackEngine(paths = paths)
        raw.nativeInitHookForTest = { throw UnsatisfiedLinkError("test: libmpv-2.dll unavailable") }
        val capacity = StreamCapacity()
        val engine = DesktopPlaybackEngine(
            delegate = raw,
            viewerLeases = DesktopViewerCapacityLeases(capacity = capacity, ownerDispatcher = Dispatchers.Unconfined),
        )
        val unavailable = CopyOnWriteArrayList<Triple<Int, PlaybackErrorCode, String>>()
        engine.addListener(
            object : PlaybackEngineListener {
                override fun onStreamUnavailable(slotId: Int, errorCode: PlaybackErrorCode, message: String) {
                    unavailable.add(Triple(slotId, errorCode, message))
                }
            },
        )
        try {
            // VP1-DSK-07: releaseAll() must cancel children only so subsequent opens still receive RECORDING_HANDOFF.
            engine.releaseAll()
            val slot = engine.acquireSlot(0)
            val request = ResolvedPlaybackRequest(
                url = "http://192.168.1.50:8080/live/ch1.ts",
                userAgent = "DialbirdDesktopTest",
                allowPrivateLan = true,
                quota = quotaA,
            )
            slot.open(request, SlotPlaybackConfig(channelId = "ch-reused", isLive = true, playWhenReady = true))
            assertTrue(slot.ownsCapacityLease())
            assertTrue(capacity.record(Any(), quotaA))
            withTimeout(5_000L) { while (unavailable.none { it.first == 0 && it.second == PlaybackErrorCode.RECORDING_HANDOFF }) delay(10) }
            assertEquals(PlaybackErrorCode.RECORDING_HANDOFF, unavailable.first { it.first == 0 }.second)
        } finally {
            engine.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun stopCallsForgetSoQueuedPreemptionNeverClobbersStoppedSlot() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-v343-capacity-stop-race-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val raw = LibMpvPlaybackEngine(paths = paths)
        raw.nativeInitHookForTest = { throw UnsatisfiedLinkError("test: libmpv-2.dll unavailable") }
        val capacity = StreamCapacity()
        val leases = DesktopViewerCapacityLeases(capacity = capacity, ownerDispatcher = Dispatchers.Unconfined)
        val deferredFailureDispatcher = kotlinx.coroutines.test.StandardTestDispatcher()
        val failureScope = CoroutineScope(deferredFailureDispatcher)
        val handle = CapacityLeasedSlotHandle(
            slotId = 0,
            inner = raw.acquireSlot(0),
            engine = raw,
            leases = leases,
            messages = { DesktopCapacityMessages.English },
            failureScope = failureScope,
        )
        val request = ResolvedPlaybackRequest(
            url = "http://192.168.1.50:8080/live/ch1.ts",
            userAgent = "DialbirdDesktopTest",
            allowPrivateLan = true,
            quota = quotaA,
        )
        try {
            handle.open(request, SlotPlaybackConfig(channelId = "ch-1", isLive = true, playWhenReady = true))
            assertTrue(handle.ownsCapacityLease())

            // Preemption queues onPreempted on deferredFailureDispatcher, then stop() runs BEFORE the queued coroutine executes.
            assertTrue(capacity.record(Any(), quotaA))
            handle.stop()
            assertTrue("stop() must call forget() so ownsCapacityLease returns true", handle.ownsCapacityLease())

            // Now let the queued onPreempted coroutine run: it must NOT overwrite the stopped slot with RECORDING_HANDOFF.
            deferredFailureDispatcher.scheduler.advanceUntilIdle()
            assertFalse(
                "queued preemption must not overwrite a stopped slot with RECORDING_HANDOFF",
                raw.slots.value[0]?.errorCode == PlaybackErrorCode.RECORDING_HANDOFF,
            )
        } finally {
            raw.shutdown()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun quotaIsResolvedOncePerCandidateAcrossLeadGraceAndSharedAccountPreemption() {
        val capacity = StreamCapacity()
        val mirror = DesktopRecordingCapacityMirror(
            capacity = capacity, startLeadMs = 5_000L, scheduledGraceMs = 20_000L, activeGraceMs = 8_000L,
        )
        val start = 5_000_000L
        val active = rec("active", Recording.ACTIVE, start - 2_000L, start + 90_000L)
        val scheduled = rec("booked", Recording.SCHEDULED, start + 10_000L, start + 70_000L, "src-b")
        val managed = active.copy(id = "server", originDevice = "Dispatcharr")
        val shared = active.copy(id = "nas", sourceId = Recording.NAS_SHARED_SOURCE_ID)
        val exempt = active.copy(id = "opt-out", endMs = start + 1L)
        val quota = ProviderQuota("shared-account", 2)
        var preemptions = 0
        assertTrue(capacity.watch(Any(), quota) { preemptions++ })
        fun reconcile(at: Long): Long? {
            val calls = mutableListOf<String>()
            val next = mirror.syncRecordings(listOf(active, scheduled, managed, shared, exempt), at) { recording ->
                calls += recording.id
                if (recording.id == exempt.id) null else quota
            }
            assertEquals(listOf(active.id, scheduled.id, exempt.id), calls)
            return next
        }
        assertEquals(start + 5_000L, reconcile(start))
        assertEquals(setOf("active"), mirror.heldRecordingIds())
        assertEquals(0, preemptions)
        assertEquals(start + 30_000L, reconcile(start + 5_000L))
        assertEquals(setOf("active", "booked"), mirror.heldRecordingIds())
        assertEquals(1, preemptions)
        assertEquals(start + 98_000L, reconcile(start + 30_000L))
        assertEquals(setOf("active"), mirror.heldRecordingIds())
        assertNull(reconcile(start + 98_000L))
        assertTrue(mirror.heldRecordingIds().isEmpty())
        assertEquals(1, preemptions)
    }

    @Test
    fun recordingCapacityMirrorExemptsDispatcharrServerManagedAndNullQuotaCaptures() {
        val capacity = StreamCapacity()
        val mirror = DesktopRecordingCapacityMirror(capacity = capacity)
        val start = 20_000_000L
        val dispatcharrServerRec = rec("disp-1", Recording.ACTIVE, start, start + 600_000L, sourceId = "src-disp")
            .copy(originDevice = "Dispatcharr")
        val nullQuotaRec = rec("local-exempt", Recording.ACTIVE, start, start + 600_000L, sourceId = "src-null")

        val next = mirror.syncRecordings(
            recordings = listOf(dispatcharrServerRec, nullQuotaRec),
            nowMs = start + 1_000L,
        ) { r ->
            if (r.sourceId == "src-null") null else quotaA
        }
        assertNull("exempt server-managed and null-quota recordings must schedule no boundary", next)
        assertTrue("exempt recordings must not consume local stream capacity", mirror.heldRecordingIds().isEmpty())
        assertTrue(capacity.watch(Any(), quotaA) {})
    }
}
