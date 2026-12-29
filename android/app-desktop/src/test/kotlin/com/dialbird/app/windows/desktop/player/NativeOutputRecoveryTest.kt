package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.windows.desktop.DesktopMainWindowPolicies
import com.dialbird.app.windows.desktop.player.RenderFailurePolicy.Action
import com.sun.jna.Pointer
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class NativeOutputRecoveryTest {
    @Test
    fun failedDimensionSyncReleasesTheImageAndLastRetiredRasterLease() {
        val info = ImageInfo(8, 8, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val data = Data.makeUninitialized(8 * 8 * 4)
        val slot = RasterPoolSlot(8, 8, info, data, Pointer(data.writableData()))
        val image = Image.makeRaster(info, data, 8 * 4)
        try {
            slot.inUseCount.incrementAndGet()
            slot.retire()
            assertFalse(data.isClosed)
            val frame = SlotRenderFrame(image, 8, 8, 1L, MpvRenderBackendMode.SW)
            frame.releaseHook = { slot.releaseUse() }
            val failure = IllegalStateException("simulated dimension synchronization failure")
            val observed = runCatching {
                frame.syncDimensionsBeforePublish { throw failure }
            }.exceptionOrNull()
            assertTrue(failure === observed)
            assertTrue(image.isClosed)
            assertTrue(data.isClosed)
            assertEquals(0, slot.inUseCount.get())
            assertFalse(frame.tryRetain())
        } finally {
            if (!image.isClosed) image.close()
            slot.close()
        }
    }

    @Test
    fun firstFrameRecoversFromAllocationFailureWithoutAnotherFrameSignal() {
        val attempts = AtomicInteger()
        val result = exerciseSingleSignal {
            if (attempts.incrementAndGet() == 1) throw OutOfMemoryError("simulated raster allocation failure")
            true
        }
        assertEquals(2, attempts.get())
        assertEquals("frame", result)
    }

    @Test
    fun oversizedRequestIsRejectedBeforeRasterAllocationAndRetriedAtSafeSize() {
        val attempts = AtomicInteger()
        val result = exerciseSingleSignal(
            dimensions = {
                if (attempts.incrementAndGet() == 1) Int.MAX_VALUE to 4 else 64 to 64
            },
        ) { true }
        assertEquals(2, attempts.get())
        assertEquals("frame", result)
    }

    @Test
    fun contextLossBeforeVideoDimensionsAreKnownEscalatesAfterBoundedRetries() {
        val attempts = AtomicInteger()
        val result = exerciseSingleSignal {
            attempts.incrementAndGet()
            false
        }
        assertEquals(3, attempts.get())
        assertEquals("software:42", result)
    }

    private fun exerciseSingleSignal(
        dimensions: () -> Pair<Int, Int> = { 64 to 64 },
        draw: () -> Boolean,
    ): String {
        val firstUpdate = AtomicBoolean(true)
        val completed = CountDownLatch(1)
        var outcome = ""
        val context = object : DesktopGlContext {
            override val sharedContextHandle: Pointer? = null
            override fun makeCurrent() = true
            override fun getProcAddress(name: String): Pointer? = null
            override fun ensureSize(w: Int, h: Int) = true
            override fun renderAndCopyBgra(
                w: Int,
                h: Int,
                dstNativePtr: Pointer,
                renderIntoFbo: (Int) -> Boolean,
            ): Boolean {
                check(w == 64 && h == 64)
                if (!draw()) return false
                dstNativePtr.setMemory(0L, w.toLong() * h * 4L, 0)
                return renderIntoFbo(1)
            }
            override fun close() = Unit
        }
        val pipeline = MpvRenderPipeline(
            slotId = 0,
            preferGlShared = false,
            forceSoftwareRender = true,
            sharedGlRegistry = SharedGlContextRegistry(),
            frameFlow = MutableStateFlow(null),
            isPoolEmpty = { true },
            isReleased = { false },
            isRenderPaused = { false },
            isWidMode = { false },
            isPausedState = { false },
            isMultiView = { false },
            currentOpenGeneration = { 42L },
            isCurrentMpv = { true },
            currentTargetDimensions = dimensions,
            hasNativeVideoDimensions = { false },
            ensureVideoDimensionsSynced = {},
            onFramePublished = { frame, hasFrame, _, _ ->
                frame.release()
                outcome = if (hasFrame) "frame" else "unattributed redraw"
                completed.countDown()
            },
            currentVideoOutputOwner = { context },
            onRepeatedFailure = { gen, useSoftware ->
                outcome = if (useSoftware) "software:$gen" else "error:$gen"
                completed.countDown()
            },
        )
        val previous = LibMpvNative.apiForTest
        val fake = FakeLibMpvApi()
        val handle = fake.mpv_create()
        LibMpvNative.apiForTest = object : LibMpvApi by fake {
            override fun mpv_render_context_update(ctx: Pointer): Long =
                if (firstUpdate.getAndSet(false)) LibMpvNative.MPV_RENDER_UPDATE_FRAME else 0L
        }
        try {
            assertTrue(pipeline.initRenderContextOnRenderThread(handle))
            pipeline.seedRasterSlotsForTest(64, 64, count = 0, gl = context)
            pipeline.requestInitialFrameDrain()
            assertTrue("single update must either recover or escalate", completed.await(5, TimeUnit.SECONDS))
            return outcome
        } finally {
            pipeline.quiesceForTeardown(handle, timeoutMs = 2_000, shutdownExecutorAfter = true)
            pipeline.finalizeRenderExecutorShutdown()
            LibMpvNative.apiForTest = previous
        }
    }

    @Test
    fun surfaceBoundsIgnoreUnchangedPositionsAndKeepClippedAndResizedRectangles() {
        val tracker = VideoBoundsChangeTracker()
        val initial = checkNotNull(tracker.update(12, 24, 812, 474))
        assertEquals(12, initial.left)
        assertEquals(474, initial.bottom)
        assertEquals(null, tracker.update(12, 24, 812, 474))
        val clipped = checkNotNull(tracker.update(12, 24, 412, 474))
        assertEquals(412, clipped.right)
        assertEquals(initial, tracker.update(12, 24, 812, 474))
        assertEquals(null, tracker.update(12, 24, 812, 474))
    }

    @Test
    fun firstFrameSamplesRepeatedInterlacedTunesAndClearsBeforeProgressivePlayback() {
        val latch = MpvInterlaceLatch()
        fun options(generation: Long, native: Boolean) = LibMpvPlaybackEngine.resolvePlaybackVideoOptions(
            config = PlayerEngineConfig(),
            enhancement = DesktopVideoEnhancementConfig(),
            directD3d11 = native,
            streamInterlaced = latch.active(generation),
        )
        // mpv need not send another property event when two different files both report true.
        for (generation in 1L..2L) {
            assertFalse(latch.active(generation))
            assertTrue(latch.sample(generation) { true })
            assertEquals("yes", options(generation, native = true)["deinterlace"])
            assertFalse(latch.sample(generation) { error("A post-filter frame must not undo the latch") })
            assertEquals("no", options(generation, native = false)["deinterlace"])
            assertEquals("bwdif=mode=send_field:deint=interlaced", options(generation, native = false)["vf"])
            assertEquals("yes", options(generation, native = true)["deinterlace"])
        }
        assertFalse(latch.sample(1L) { error("An old callback must be ignored") })
        assertFalse(latch.sample(3L) { false })
        assertEquals("no", options(3L, native = true)["deinterlace"])
        assertFalse(latch.sample(4L) { null })
        assertTrue(latch.sample(4L) { true })
    }

    @Test
    fun interlacedD3d11UsesNativeDeinterlacingAndResetsOnProgressiveVideo() {
        fun options(native: Boolean, interlaced: Boolean) = LibMpvPlaybackEngine.resolvePlaybackVideoOptions(
            config = PlayerEngineConfig(),
            enhancement = DesktopVideoEnhancementConfig(d3d11VsrEnabled = true),
            directD3d11 = native,
            streamInterlaced = interlaced,
        )
        val hardware = options(native = true, interlaced = true)
        assertEquals("yes", hardware["deinterlace"])
        assertEquals("", hardware["vf"])
        val copied = options(native = false, interlaced = true)
        assertEquals("no", copied["deinterlace"])
        assertEquals("bwdif=mode=send_field:deint=interlaced", copied["vf"])
        val progressive = options(native = true, interlaced = false)
        assertEquals("no", progressive["deinterlace"])
        assertEquals("d3d11vpp", progressive["vf"])
    }

    @Test
    fun retiringPeerWaitsForBothOldAndReplacementHandles() {
        var disposals = 0
        val lifetime = NativeWidLifetime { disposals++ }
        assertTrue(lifetime.tryAcquire())
        assertTrue(lifetime.tryAcquire())
        lifetime.retire()
        assertFalse(lifetime.tryAcquire())
        lifetime.release()
        assertEquals(0, disposals)
        lifetime.retire()
        lifetime.release()
        lifetime.retire()
        assertEquals(1, disposals)
    }

    @Test
    fun staleInitCannotAcquireAnAlreadyRetiredPeer() {
        var disposals = 0
        val lifetime = NativeWidLifetime { disposals++ }
        lifetime.retire()
        assertFalse(lifetime.tryAcquire())
        assertEquals(1, disposals)
    }

    @Test
    fun dragCoalescesAllocationsAndSettlesWithoutAnotherVideoFrame() {
        var now = 0L
        var redraws = 0
        val tasks = ArrayDeque<Pair<Runnable, Long>>()
        val viewport = ReadbackSize(
            initial = 1280 to 720,
            isCap = false,
            schedule = { task, delay -> tasks.addLast(task to now + delay) },
            onChanged = { redraws++ },
            clock = { now },
        )
        repeat(120) { event ->
            now += 8_000_000L
            if (tasks.firstOrNull()?.second?.let { it <= now } == true) tasks.removeFirst().first.run()
            val size = 640 + event * 2
            viewport.request(size, 360 + event)
            assertTrue(tasks.size <= 1)
            if (event == 0) assertEquals(640 to 360, viewport.applied)
        }
        val lastInput = now
        repeat(2) {
            val (settle, deadline) = tasks.removeFirstOrNull() ?: return@repeat
            now = deadline
            settle.run()
        }
        assertTrue(now - lastInput <= 96_000_000L)
        assertEquals(878 to 479, viewport.applied)
        assertEquals(3, redraws)
        viewport.request(878, 479)
        viewport.request(0, 0)
        assertTrue(tasks.isEmpty())
        assertEquals(878 to 479, viewport.applied)
    }

    @Test
    fun tighterCapsApplyImmediatelyAndPendingRaisesCannotOverrideANewerLimit() {
        var now = 0L
        var redraws = 0
        val tasks = ArrayDeque<Pair<Runnable, Long>>()
        val cap = ReadbackSize(
            initial = 960 to 540,
            isCap = true,
            schedule = { task, delay -> tasks.addLast(task to now + delay) },
            onChanged = { redraws++ },
            clock = { now },
        )
        cap.request(640, 360)
        assertEquals(640 to 360, cap.applied)
        now += 10_000_000L
        cap.request(960, 540)
        now += 20_000_000L
        cap.request(800, 270)
        assertEquals(640 to 270, cap.applied)
        val (obsoleteTick, earlyDeadline) = tasks.removeFirst()
        now = earlyDeadline
        obsoleteTick.run()
        assertEquals(640 to 270, cap.applied)
        val (settle, deadline) = tasks.removeFirst()
        now = deadline
        settle.run()
        assertEquals(800 to 270, cap.applied)
        assertEquals(3, redraws)
        cap.request(960, 540)
        cap.request(480, 270)
        now += 150_000_000L
        tasks.removeFirst().first.run()
        assertEquals(480 to 270, cap.applied)
        assertEquals(4, redraws)
        assertTrue(tasks.isEmpty())
    }

    @Test
    fun normalReadbackPrimingDoesNotDownscaleFramesOrTriggerRecovery() {
        val policy = RenderFailurePolicy()
        policy.begin(1)
        val size = 3840 to 2160
        repeat(5) {
            assertEquals(Action.WAIT, policy.onFailure(gl = true, mayBePriming = true))
            assertEquals(size, policy.boundedSize(size, softwareRecovery = false))
            policy.onSuccess()
        }
    }

    @Test
    fun sustainedGlFailureRetriesAtReducedSizeBeforeOneSoftwareFallbackPerContext() {
        val policy = RenderFailurePolicy()
        policy.begin(1)
        assertEquals(Action.RETRY, policy.onFailure(gl = true, mayBePriming = false))
        assertEquals(1920 to 1080, policy.boundedSize(3840 to 2160, softwareRecovery = false))
        assertEquals(1080 to 1920, policy.boundedSize(2160 to 3840, softwareRecovery = false))
        assertEquals(Action.RETRY, policy.onFailure(gl = true, mayBePriming = false))
        policy.begin(1)
        assertEquals(Action.SOFTWARE, policy.onFailure(gl = true, mayBePriming = false))
        assertEquals(Action.WAIT, policy.onFailure(gl = true, mayBePriming = false))
        policy.begin(2)
        assertEquals(3840 to 2160, policy.boundedSize(3840 to 2160, softwareRecovery = false))
        assertEquals(1920 to 1080, policy.boundedSize(3840 to 2160, softwareRecovery = true))
        assertEquals(640 to 360, policy.boundedSize(640 to 360, softwareRecovery = true))
    }

    @Test
    fun terminalSoftwareFailureIsReportedOnceWithoutReopenLoop() {
        val policy = RenderFailurePolicy()
        policy.begin(1)
        repeat(2) {
            assertEquals(Action.RETRY, policy.onFailure(gl = false, mayBePriming = false))
        }
        assertEquals(Action.ERROR, policy.onFailure(gl = false, mayBePriming = false))
        assertEquals(Action.WAIT, policy.onFailure(gl = false, mayBePriming = false))
    }

    @Test
    fun nativeLayerRequiresSupportedUnlockedLocalPlaybackAndExplicitOptIn() {
        fun native(
            windows: Boolean = true,
            optedIn: Boolean = true,
            supported: Boolean = true,
            playerOpen: Boolean = true,
            casting: Boolean = false,
            locked: Boolean = false,
        ) = DesktopMainWindowPolicies.useNativePlayerLayer(windows, optedIn, supported, playerOpen, casting, locked)

        assertTrue(native())
        assertFalse(native(windows = false))
        assertFalse(native(optedIn = false))
        assertFalse(native(supported = false))
        assertFalse(native(playerOpen = false))
        assertFalse(native(casting = true))
        assertFalse(native(locked = true))
    }
}
