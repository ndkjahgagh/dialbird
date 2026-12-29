package com.dialbird.app.player

import android.view.SurfaceView
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.AndroidMpvPlaybackEngine.AudioPassthroughStage
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.testing.DialbirdGlobalStateRule
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MpvSlotCoordinationTest {

    @get:Rule
    val globalStateRule = DialbirdGlobalStateRule()

    @Test
    fun es2UsesClassicVideoOutputWithoutDisablingHardwareDecodeOrChangingHdrOptions() {
        fun options(version: Int?) = MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(url = "https://live.example.invalid/stream.m3u8", userAgent = "Test"),
            config = SlotPlaybackConfig(isLive = true),
            useGpuNext = MpvOptionsBuilder.allowGpuNext(version),
        )

        val es2 = options(0x0002_0000)
        val es3 = options(0x0003_0000)
        assertEquals("gpu", es2["vo"])
        assertEquals("mediacodec-copy", es2["hwdec"])
        assertEquals("gpu-next", es3["vo"])
        assertEquals(es3 - "vo", es2 - "vo")
        assertEquals(es3, options(0x0003_0002))
        assertEquals(es3, options(0))
        assertEquals(es3, options(null))
    }

    private val executor = MpvSerialExecutor(slotId = 0, prepGen = 1L)
    private val gate = CountDownLatch(1)

    @After
    fun tearDown() {
        gate.countDown()
        executor.dispose(quiesce = {}, destroy = {})
    }

    private fun blockExecutor() {
        val blocked = CountDownLatch(1)
        assertTrue(
            executor.submit {
                blocked.countDown()
                gate.await(10, TimeUnit.SECONDS)
            },
        )
        assertTrue(blocked.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun recorderPreemptionWaitsUntilNativeStopAndSettleFinish() = runBlocking {
        val capacity = StreamCapacity()
        val quota = ProviderQuota("acct_single", 1)
        val viewer = Any()
        val drain = MpvProviderDrain()
        assertTrue(
            capacity.watch(viewer, quota) {
                drain.stopNative(executor) { gate.await(10, TimeUnit.SECONDS) }
                capacity.release(viewer)
            },
        )
        drain.onLeaseAcquired(quota.account)

        assertTrue(capacity.record(Any(), quota))
        assertNull(withTimeoutOrNull(200L) { ViewerTransport.awaitHandoff(quota.account) })

        val stoppedAt = System.nanoTime()
        gate.countDown()
        assertTrue(ViewerTransport.awaitHandoff(quota.account))
        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stoppedAt)
        assertTrue("settle window skipped: ${waitedMs}ms", waitedMs >= 240L)
    }

    @Test
    fun disposalOvertakingQueuedStopStillCompletesTheDrain() = runBlocking {
        val drain = MpvProviderDrain().apply { onLeaseAcquired("acct_dispose") }
        val stopRan = AtomicBoolean(false)
        blockExecutor()
        drain.stopNative(executor) { stopRan.set(true) }
        assertTrue(executor.dispose(quiesce = {}, destroy = { drain.complete() }))
        assertNull(withTimeoutOrNull(100L) { ViewerTransport.awaitHandoff("acct_dispose") })

        gate.countDown()
        assertEquals(true, withTimeoutOrNull(5_000L) { ViewerTransport.awaitHandoff("acct_dispose") })
        assertFalse(stopRan.get())
    }

    @Test
    fun repeatedBeginAndRejectedStopNeverLeakADrain() = runBlocking {
        val drain = MpvProviderDrain().apply { onLeaseAcquired("acct_rejected") }
        drain.begin()
        drain.begin()
        executor.dispose(quiesce = {}, destroy = {})
        drain.stopNative(executor) {}
        assertEquals(true, withTimeoutOrNull(5_000L) { ViewerTransport.awaitHandoff("acct_rejected") })
    }

    @Test
    fun severalErrorLinesFromOneFailedOutputAdvanceOnlyOneStage() {
        val fallback = MpvAudioFallbackGate()
        var stage = AudioPassthroughStage.IEC_CARRIER_8CH_192K
        var reloads = 0
        fun fail(attempt: Int) {
            fallback.nextStage(attempt, stage, bluetoothAudioActive = false)?.let {
                stage = it
                reloads++
            }
        }

        val first = fallback.currentAttempt()
        fail(first)
        fail(first)
        assertEquals(AudioPassthroughStage.RAW_DIRECT_FORMAT, stage)
        fallback.onReloadStarting()
        fail(first)
        assertEquals(AudioPassthroughStage.RAW_DIRECT_FORMAT, stage)
        assertEquals(1, reloads)

        fail(fallback.currentAttempt())
        assertEquals(AudioPassthroughStage.LPCM_7_1_FALLBACK, stage)
        assertEquals(2, reloads)
    }

    @Test
    fun routingReloadIgnoresOldOutputErrorsAndRestartsTheSequence() {
        val fallback = MpvAudioFallbackGate()
        val iec = AudioPassthroughStage.IEC_CARRIER_8CH_192K
        val old = fallback.currentAttempt()
        assertEquals(AudioPassthroughStage.RAW_DIRECT_FORMAT, fallback.nextStage(old, iec, false))
        fallback.onRoutingReloadQueued()
        fallback.onReloadStarting()
        assertNull(fallback.nextStage(fallback.currentAttempt(), iec, false))
        fallback.onReloadStarting()
        assertNull(fallback.nextStage(old, iec, false))
        assertEquals(
            AudioPassthroughStage.LPCM_7_1_FALLBACK,
            fallback.nextStage(fallback.currentAttempt(), iec, bluetoothAudioActive = true),
        )
    }

    private class FakeCacheTarget(override val cacheLimits: MpvCacheLimits) : MpvCacheTarget {
        override var cacheShed = false
        var disposed = false
        val applied = mutableListOf<MpvCacheLimits>()
        override fun isDisposedOrDestroying() = disposed
        override fun applyCacheLimits(limits: MpvCacheLimits) {
            applied += limits
        }
    }

    private class FakeScheduler {
        val pending = mutableListOf<Pair<Runnable, Long>>()
        fun controller(vararg targets: MpvCacheTarget) = MpvCachePressureController(
            postDelayed = { runnable, delayMs -> pending += runnable to delayMs },
            removeCallbacks = { runnable -> pending.removeAll { it.first === runnable } },
            targets = { targets.toList() },
        )
    }

    private fun vodHighTierLimits() = MpvCacheLimits.fromOptions(
        MpvOptionsBuilder.buildRuntimeMpvOptions(
            request = ResolvedPlaybackRequest(url = "https://vod.example.invalid/movie.mkv", userAgent = "Test"),
            config = SlotPlaybackConfig(isLive = false),
            memoryTier = DeviceMemoryTier.HIGH,
        ),
    )

    @Test
    fun cacheShedByMemoryPressureIsRestoredAfterDelay() {
        val baseline = vodHighTierLimits()
        assertEquals(MpvCacheLimits("64MiB", "16MiB", 30), baseline)
        val target = FakeCacheTarget(baseline)
        val scheduler = FakeScheduler()
        val controller = scheduler.controller(target)

        controller.shed(critical = false)
        controller.shed(critical = true)
        assertEquals(MpvCachePressureController.CRITICAL_LIMITS, target.applied.last())
        assertEquals(listOf(60_000L), scheduler.pending.map { it.second })

        scheduler.pending.single().first.run()
        assertEquals(baseline, target.applied.last())
        assertTrue(scheduler.pending.isEmpty())
        assertFalse(target.cacheShed)
    }

    @Test
    fun foregroundRestoresOnlyShedLiveTargetsWithTheirOwnLimits() {
        val timeshift = MpvCacheLimits("32MiB", "64MiB", 1_800)
        val live = FakeCacheTarget(timeshift)
        val disposed = FakeCacheTarget(vodHighTierLimits())
        val scheduler = FakeScheduler()
        val controller = scheduler.controller(live, disposed)

        controller.restore()
        assertTrue(live.applied.isEmpty())

        controller.shed(critical = true)
        disposed.disposed = true
        controller.restore()
        assertEquals(listOf(MpvCachePressureController.CRITICAL_LIMITS, timeshift), live.applied)
        assertEquals(1, disposed.applied.size)
        assertTrue(scheduler.pending.isEmpty())
    }

    private class FakeSurfaceTarget(
        override val nativeExecutor: MpvSerialExecutor,
        override val nativeSurface: MpvNativeSurfaceState,
    ) : MpvSurfaceTarget {
        @Volatile
        var nativeCalls = 0
        override val slotId = 0
        override val mpv: MPVLib
            get() {
                nativeCalls++
                error("native library is unavailable on the JVM")
            }
        override val activeVo = "gpu"
        override val aspectMode = VideoAspectMode.FIT
        override var attachedSurfaceView: SurfaceView? = null
        override var surfaceAttachedToMpv = false
        override fun isDisposedOrDestroying() = nativeExecutor.isDisposedOrDestroying
        override fun interruptOutputObservation() = Unit
    }

    @Test
    fun attachQueuedByRetiredHolderIsVisibleToTheHolderReusingTheHandle() {
        val coordinator = MpvSurfaceCoordinator(stateLock = Any(), isBackgroundAudioOnly = { false })
        val retired = FakeSurfaceTarget(executor, MpvNativeSurfaceState())
        blockExecutor()
        executor.submit { retired.nativeSurfaceAttached = true }
        val reusing = FakeSurfaceTarget(executor, retired.nativeSurface).apply { surfaceAttachedToMpv = true }
        assertFalse(reusing.nativeSurfaceAttached)

        gate.countDown()
        assertEquals(true, executor.querySync(timeoutMs = 5_000L) { reusing.nativeSurfaceAttached })

        coordinator.detachSurfaceFromHolder(reusing, awaitDetach = true)
        assertFalse(reusing.nativeSurfaceAttached)
        assertEquals("vo reset and one surface detach", 2, reusing.nativeCalls)
        coordinator.detachSurfaceFromHolder(reusing, awaitDetach = true)
        assertEquals(2, reusing.nativeCalls)
    }
}
