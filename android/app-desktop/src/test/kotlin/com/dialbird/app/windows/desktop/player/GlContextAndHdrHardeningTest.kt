package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.MpvSceneMaxLatch
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.windows.desktop.Win32DisplayNative
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral tests for Win32/OpenGL context hardening, GL error & PBO frame-0 priming correctness,
 * Multi-View readback capping/pacing, HDR controller coalesced async dispatch & multi-monitor A->B
 * restoration, and video surface overlay suppression / aspect-ratio geometry.
 */
class GlContextAndHdrHardeningTest {

    // ---------------------------------------------------------------- VP1-DSK-03 & VP1-DSK-16: Win32 & GL ABI

    @Test
    fun win32GlContextUsesHwndMessageStdCallCallbackAndThreadSafeWindowTeardown() {
        assertTrue(
            "WndProcCallback must extend StdCallCallback for Win32 WNDPROC ABI",
            StdCallLibrary.StdCallCallback::class.java.isAssignableFrom(Win32GlContext.WndProcCallback::class.java),
        )

        val spec = Win32GlContext.hiddenWindowCreationSpec()
        assertEquals(Win32GlContext.WS_POPUP, spec.dwStyle)
        assertEquals(Win32GlContext.HWND_MESSAGE_VALUE, Pointer.nativeValue(spec.hWndParent))

        assertEquals(Function.ALT_CONVENTION, DesktopGlContext.glCallingConvention(isWindows = true))
        assertEquals(Function.C_CONVENTION, DesktopGlContext.glCallingConvention(isWindows = false))

        // Same-thread teardown calls DestroyWindow directly; cross-thread posts WM_CLOSE instead.
        val dummyHwnd = Pointer.createConstant(0x1234L)
        var destroyed = 0
        var postedClose = 0
        assertTrue(
            Win32GlContext.destroyHiddenWindowForThread(
                hwnd = dummyHwnd,
                ownerThreadId = 42L,
                currentThreadId = 42L,
                destroyWindow = { destroyed++; true },
                postCloseMessage = { postedClose++; true },
            ),
        )
        assertEquals(1, destroyed)
        assertEquals(0, postedClose)

        assertTrue(
            Win32GlContext.destroyHiddenWindowForThread(
                hwnd = dummyHwnd,
                ownerThreadId = 42L,
                currentThreadId = 99L,
                destroyWindow = { destroyed++; true },
                postCloseMessage = { postedClose++; true },
            ),
        )
        assertEquals(1, destroyed)
        assertEquals(1, postedClose)
    }

    // ---------------------------------------------------------------- VP1-DSK-16: glGetError() & frame-0 PBO priming

    private class FakeGlBindings(
        private val oomOnTexImage: Boolean = false,
        private val oomOnBufferData: Boolean = false,
    ) : GlPipelineBindings {
        override val isComplete: Boolean = true
        private var pendingError: Int = DesktopGlContext.GL_NO_ERROR
        private var nextId = 1
        private var boundPbo = 0
        var boundFramebuffer = 0
            private set
        val readFramebuffers = mutableListOf<Int>()
        private var currentFrameMarker: Byte = 0
        private val pboStorage = HashMap<Int, Memory>()
        var deleteBuffersCalls = 0
        var deleteFramebuffersCalls = 0
        var deleteTexturesCalls = 0

        fun setNextRenderedByte(marker: Byte) {
            currentFrameMarker = marker
        }

        override fun getError(): Int {
            val e = pendingError
            pendingError = DesktopGlContext.GL_NO_ERROR
            return e
        }

        override fun genTextures(count: Int, outIds: Memory) {
            for (i in 0 until count) outIds.setInt(i * 4L, nextId++)
        }

        override fun deleteTextures(count: Int, ids: Memory) {
            deleteTexturesCalls++
        }

        override fun bindTexture(target: Int, texId: Int) = Unit
        override fun texParameteri(target: Int, pname: Int, param: Int) = Unit

        override fun texImage2D(
            target: Int,
            level: Int,
            internalFormat: Int,
            width: Int,
            height: Int,
            border: Int,
            format: Int,
            type: Int,
            pixels: Pointer?,
        ) {
            if (oomOnTexImage) pendingError = DesktopGlContext.GL_OUT_OF_MEMORY
        }

        val pixelStore = mutableMapOf<Int, Int>()
        var failMap = false
        override fun pixelStorei(pname: Int, param: Int) {
            pixelStore[pname] = param
        }

        override fun readPixels(x: Int, y: Int, width: Int, height: Int, format: Int, type: Int, pixels: Pointer?) {
            readFramebuffers += boundFramebuffer
            // As on a surfaceless context, framebuffer 0 has nothing to read.
            if (boundFramebuffer == 0) return
            val buf = pboStorage[boundPbo] ?: return
            val bytes = ByteArray(width * height * 4) { currentFrameMarker }
            buf.write(0L, bytes, 0, bytes.size)
        }

        override fun genFramebuffers(count: Int, outIds: Memory) {
            for (i in 0 until count) outIds.setInt(i * 4L, nextId++)
        }

        override fun bindFramebuffer(target: Int, fboId: Int) {
            boundFramebuffer = fboId
        }

        override fun framebufferTexture2D(target: Int, attachment: Int, texTarget: Int, texId: Int, level: Int) = Unit
        override fun checkFramebufferStatus(target: Int): Int = DesktopGlContext.GL_FRAMEBUFFER_COMPLETE

        override fun deleteFramebuffers(count: Int, ids: Memory) {
            deleteFramebuffersCalls++
        }

        override fun genBuffers(count: Int, outIds: Memory) {
            for (i in 0 until count) outIds.setInt(i * 4L, nextId++)
        }

        override fun deleteBuffers(count: Int, ids: Memory) {
            deleteBuffersCalls++
            pboStorage.clear()
        }

        override fun bindBuffer(target: Int, bufferId: Int) {
            boundPbo = bufferId
        }

        override fun bufferData(target: Int, size: Long, data: Pointer?, usage: Int) {
            if (oomOnBufferData) {
                pendingError = DesktopGlContext.GL_OUT_OF_MEMORY
                return
            }
            pboStorage[boundPbo] = Memory(size)
        }

        override fun mapBufferRange(target: Int, offset: Long, length: Long, access: Int): Pointer? =
            if (failMap) null else pboStorage[boundPbo]

        var failUnmap = false
        override fun unmapBuffer(target: Int) = !failUnmap
    }

    @Test
    fun failedImmediateMapNeverPublishesAPreSeekFrameOrDropsTheRetry() {
        val gl = FakeGlBindings()
        val pipeline = GlFboPboPipeline(gl) { true }
        Memory(64).use { dst ->
            fun render(marker: Byte) = pipeline.renderAndCopyBgra(4, 4, dst) {
                gl.setNextRenderedByte(marker)
                true
            }
            assertTrue(render(1))
            assertFalse(render(2)) // prime a pre-seek frame
            pipeline.requestImmediateReadback()
            gl.failMap = true
            assertFalse(render(3))
            gl.failMap = false
            assertTrue(render(4))
            assertEquals(4.toByte(), dst.getByte(0))
            assertFalse(render(5))
            assertTrue(render(6))
            assertEquals(5.toByte(), dst.getByte(0))
        }
    }

    @Test
    fun corruptUnmapDropsTheFrameAndRetriesImmediately() {
        val gl = FakeGlBindings()
        val pipeline = GlFboPboPipeline(gl) { true }
        Memory(64).use { dst ->
            gl.failUnmap = true
            assertFalse(pipeline.renderAndCopyBgra(4, 4, dst) { true })
            gl.failUnmap = false
            gl.setNextRenderedByte(12)
            assertTrue(pipeline.renderAndCopyBgra(4, 4, dst) { true })
            assertEquals(12.toByte(), dst.getByte(0))
        }
    }

    @Test
    fun resetsRendererPackOffsetsBeforeEachRead() {
        val gl = FakeGlBindings()
        val pipeline = GlFboPboPipeline(gl) { true }
        Memory(64).use { dst ->
            assertTrue(pipeline.renderAndCopyBgra(4, 4, dst) {
                // libmpv and readback share a context.
                for (key in 0x0D02..0x0D04) gl.pixelStorei(key, 3)
                true
            })
            for (key in 0x0D02..0x0D04) assertEquals(0, gl.pixelStore[key])
        }
    }

    @Test
    fun asynchronousSdrRestorationRequiresObservedConfirmation() {
        val delays = mutableListOf<Long>()
        val samples = listOf(true, null, true, false).iterator()
        assertTrue(WindowsDisplayHdrController.awaitSdr({ delays.add(it) }) { samples.next() })
        assertEquals(listOf(25L, 50L, 100L), delays)
        assertFalse(WindowsDisplayHdrController.awaitSdr({}) { null })
        assertFalse(WindowsDisplayHdrController.awaitSdr({}) { true })
    }

    @Test
    fun backgroundPresentationRestoresHdrAndResumesWithoutANewFormatEvent() {
        var hdr = false
        val backend = object : WindowsDisplayHdrBackend {
            override fun queryDisplayCapability(targetHwnd: Long) =
                DisplayHdrCapability(supported = true, currentlyEnabled = hdr, displayName = "A")
            override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean {
                hdr = enabled
                return true
            }
        }
        WindowsDisplayHdrController(backend).use { controller ->
            controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500)
            assertTrue(hdr)
            controller.setPresentationVisible(false)
            assertTrue(controller.awaitPendingAsyncForTest())
            assertFalse(hdr)
            controller.setPresentationVisible(true)
            assertTrue(controller.awaitPendingAsyncForTest())
            assertTrue(hdr)
        }
        assertFalse(hdr)
    }

    @Test
    fun fillPreservesSourceDetailWithinReadbackBudget() {
        fun size(mode: VideoAspectMode, multiView: Boolean = false) =
            MpvRenderPipeline.computeRenderTargetSize(
                viewportW = 900, viewportH = 900, videoW = 1920, videoH = 1080,
                isMultiView = multiView, maxMultiViewW = 960, maxMultiViewH = 540, aspectMode = mode,
            )
        assertEquals(900 to 506, size(VideoAspectMode.FIT))
        assertEquals(1600 to 900, size(VideoAspectMode.FILL))
        assertEquals(960 to 540, size(VideoAspectMode.FILL, multiView = true))
    }

    @Test
    fun sharedContextFailureRetriesIndependentGlAndRetainsActiveAnchor() {
        val registry = SharedGlContextRegistry()
        val attempts = mutableListOf<Pointer?>()
        fun create(share: Pointer?): DesktopGlContext? {
            attempts += share
            if (share != null) return null
            val handle = Pointer(attempts.size.toLong())
            return object : DesktopGlContext {
                override val sharedContextHandle = handle
                override fun makeCurrent() = true
                override fun getProcAddress(name: String): Pointer? = null
                override fun ensureSize(w: Int, h: Int) = true
                override fun renderAndCopyBgra(w: Int, h: Int, dstNativePtr: Pointer, renderIntoFbo: (Int) -> Boolean) = false
                override fun close() = Unit
            }
        }
        val first = registry.createOffscreenContext(true, ::create)
        assertTrue(first.second)
        val second = registry.createOffscreenContext(true, ::create)
        assertTrue(second.first != null)
        assertFalse(second.second)
        assertEquals(listOf(null, Pointer(1), null), attempts)
        registry.releaseRef(Pointer(1), poolIsEmpty = false)
        assertTrue(registry.createOffscreenContext(true, ::create).second)
        assertNull(attempts.last())
    }

    @Test
    fun reconnectingMonitorIsRestoredEvenWhileOtherDisplayOwnsHdr() {
        var selected = "A"
        var connected = true
        val enabledDisplays = mutableSetOf<String>()
        val backend = object : WindowsDisplayHdrBackend {
            override fun resolveMonitorKey(targetHwnd: Long) = selected
            override fun queryDisplayCapability(targetHwnd: Long) = queryMonitorCapability(selected, targetHwnd)
            override fun isMonitorDetached(monitorKey: String) = monitorKey == "A" && !connected
            override fun queryMonitorCapability(monitorKey: String, targetHwnd: Long) =
                if (isMonitorDetached(monitorKey)) null
                else DisplayHdrCapability(supported = true, currentlyEnabled = monitorKey in enabledDisplays, displayName = monitorKey)
            override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean) = error("Must target the owning monitor")
            override fun setAdvancedColorEnabledForMonitor(monitorKey: String, targetHwnd: Long, enabled: Boolean): Boolean {
                if (isMonitorDetached(monitorKey)) return false
                if (enabled) enabledDisplays.add(monitorKey) else enabledDisplays.remove(monitorKey)
                return true
            }
        }
        WindowsDisplayHdrController(backend).use { controller ->
            controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500)
            selected = "B"
            connected = false
            controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500)
            assertEquals(setOf("A", "B"), enabledDisplays)
            connected = true
            controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500)
            assertEquals(setOf("B"), enabledDisplays)
        }
        assertTrue(enabledDisplays.isEmpty())
    }

    @Test
    fun glPipelineFailsCleanlyOnGlOutOfMemoryDuringTextureAndPboAllocation() {
        val texOomGl = FakeGlBindings(oomOnTexImage = true)
        val texPipeline = GlFboPboPipeline(gl = texOomGl, makeCurrentFn = { true })
        assertFalse(texPipeline.ensureSize(64, 64))
        assertEquals("Texture must be released on GL_OUT_OF_MEMORY", 1, texOomGl.deleteTexturesCalls)

        val pboOomGl = FakeGlBindings(oomOnBufferData = true)
        val pboPipeline = GlFboPboPipeline(gl = pboOomGl, makeCurrentFn = { true })
        assertFalse(pboPipeline.ensureSize(64, 64))
        assertEquals("PBOs must be released on GL_OUT_OF_MEMORY", 1, pboOomGl.deleteBuffersCalls)
        assertEquals("FBO must be released on GL_OUT_OF_MEMORY", 1, pboOomGl.deleteFramebuffersCalls)
        assertEquals("Texture must be released on GL_OUT_OF_MEMORY", 1, pboOomGl.deleteTexturesCalls)
    }

    @Test
    fun glPipelineReadsItsOwnFramebufferAfterTheRendererBindsAnother() {
        val gl = FakeGlBindings()
        val pipeline = GlFboPboPipeline(gl = gl, makeCurrentFn = { true })
        val dst = Memory(4L * 4L * 4L)
        var target = 0
        gl.setNextRenderedByte(42)

        val copied = pipeline.renderAndCopyBgra(4, 4, dst) { fbo ->
            target = fbo
            // libmpv binds framebuffer 0 before returning.
            gl.bindFramebuffer(DesktopGlContext.GL_FRAMEBUFFER, 0)
            true
        }

        assertTrue(copied)
        assertTrue("render target must be an offscreen framebuffer", target != 0)
        assertEquals(listOf(target), gl.readFramebuffers)
        assertEquals(42.toByte(), dst.getByte(0L))
        assertEquals("the pipeline must not leave its framebuffer bound", 0, gl.boundFramebuffer)
    }

    @Test
    fun glPipelineFrameZeroPboPrimingNeverEmitsFrameZeroTwice() {
        val gl = FakeGlBindings()
        val pipeline = GlFboPboPipeline(gl = gl, makeCurrentFn = { true })
        val dst = Memory(4L * 4L * 4L)
        val emittedFrames = ArrayList<Byte>()

        fun renderFrame(marker: Byte) {
            gl.setNextRenderedByte(marker)
            val copied = pipeline.renderAndCopyBgra(4, 4, dst) { true }
            if (copied) {
                emittedFrames.add(dst.getByte(0L))
            }
        }

        // Frame 0 emits immediately; Frame 1 primes the async PBO ring without duplicating Frame 0;
        // Frame 2 emits Frame 1; Frame 3 emits Frame 2.
        renderFrame(10)
        renderFrame(20)
        renderFrame(30)
        renderFrame(40)
        assertEquals(listOf<Byte>(10, 20, 30), emittedFrames)

        // Immediate paused seek/flush drains Frame 50 right away, and resuming never duplicates Frame 50.
        pipeline.requestImmediateReadback()
        renderFrame(50)
        renderFrame(60)
        renderFrame(70)
        assertEquals(listOf<Byte>(10, 20, 30, 50, 60), emittedFrames)
    }

    // ---------------------------------------------------------------- VP2-DSK-02: Multi-View readback cap & pacing

    @Test
    fun multiViewCapsReadbackDimensionsAndPacesHighFrameRateTiles() {
        val (mvW, mvH) = MpvRenderPipeline.computeRenderTargetSize(
            viewportW = 1920,
            viewportH = 1080,
            videoW = 3840,
            videoH = 2160,
            isMultiView = true,
        )
        assertEquals(960, mvW)
        assertEquals(540, mvH)

        // Single-player still allows full 4K when viewport is 4K.
        val (spW, spH) = MpvRenderPipeline.computeRenderTargetSize(
            viewportW = 3840,
            viewportH = 2160,
            videoW = 3840,
            videoH = 2160,
            isMultiView = false,
        )
        assertEquals(3840, spW)
        assertEquals(2160, spH)

        // 60fps interval (16.6ms) in Multi-View is paced; single-player and paused/forced redraws are never paced.
        val t0 = 1_000_000_000L
        val delayMv = MpvRenderPipeline.multiViewPacingDelayNs(
            isMultiView = true,
            forceRedraw = false,
            isPaused = false,
            nowNs = t0 + 16_000_000L,
            lastRenderNs = t0,
        )
        assertTrue("Expected positive pacing delay for 60fps Multi-View tile, was $delayMv", delayMv > 15_000_000L)
        assertEquals(
            0L,
            MpvRenderPipeline.multiViewPacingDelayNs(
                isMultiView = false,
                forceRedraw = false,
                isPaused = false,
                nowNs = t0 + 16_000_000L,
                lastRenderNs = t0,
            ),
        )
        assertEquals(
            0L,
            MpvRenderPipeline.multiViewPacingDelayNs(
                isMultiView = true,
                forceRedraw = true,
                isPaused = false,
                nowNs = t0 + 1_000_000L,
                lastRenderNs = t0,
            ),
        )
    }

    // ---------------------------------------------------------------- VP1-DSK-13: HDR async coalescing & multi-monitor A->B

    @Test
    fun hdrControllerOffloadsAndCoalescesAsyncCallsWithoutBlockingCaller() {
        val firstCallStarted = CountDownLatch(1)
        val allowFirstCallFinish = CountDownLatch(1)
        val setCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val callCounter = AtomicInteger(0)
        val backend = object : WindowsDisplayHdrBackend {
            @Volatile var enabled = false
            override fun queryDisplayCapability(targetHwnd: Long): DisplayHdrCapability =
                DisplayHdrCapability(supported = true, currentlyEnabled = enabled, displayName = "\\\\.\\DISPLAY1")
            override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean =
                setAdvancedColorEnabledForMonitor("\\\\.\\DISPLAY1", targetHwnd, enabled)
            override fun setAdvancedColorEnabledForMonitor(monitorKey: String, targetHwnd: Long, enabled: Boolean): Boolean {
                if (callCounter.incrementAndGet() == 1) {
                    firstCallStarted.countDown()
                    allowFirstCallFinish.await(3, TimeUnit.SECONDS)
                }
                this.enabled = enabled
                setCalls.add(monitorKey to enabled)
                return true
            }
        }
        val controller = WindowsDisplayHdrController(backend = backend)
        try {
            val t0 = System.nanoTime()
            controller.onSlotFormatChangedAsync(0, "HDR10", targetHwnd = 1001L)
            assertTrue(firstCallStarted.await(2, TimeUnit.SECONDS))
            // Flood 20 rapid SDR/HDR transitions while DWM is stalled on call #1 -> must return immediately & coalesce!
            repeat(19) { idx ->
                controller.onSlotFormatChangedAsync(0, if (idx % 2 == 0) "SDR" else "HDR10", targetHwnd = 1001L)
            }
            controller.onSlotFormatChangedAsync(0, "SDR", targetHwnd = 1001L)
            val callerElapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue("Async HDR dispatch must never stall caller thread, took ${callerElapsedMs}ms", callerElapsedMs < 500L)

            allowFirstCallFinish.countDown()
            assertTrue(controller.awaitPendingAsyncForTest(3_000L))
            // Coalesced: initial enable(true) + single final restore(false) instead of 20 DWM switches!
            assertEquals(listOf("\\\\.\\DISPLAY1" to true, "\\\\.\\DISPLAY1" to false), setCalls)
            assertFalse(controller.toggledToHdrByDialbird)
        } finally {
            allowFirstCallFinish.countDown()
            controller.close()
        }
    }

    @Test
    fun hdrControllerMovesOnlyAfterConfirmedDisconnect() {
        var selected = "A"
        var detached = false
        val backend = object : WindowsDisplayHdrBackend {
            override fun resolveMonitorKey(targetHwnd: Long) = selected
            override fun queryDisplayCapability(targetHwnd: Long) =
                DisplayHdrCapability(supported = true, currentlyEnabled = false, displayName = selected)
            override fun isMonitorDetached(monitorKey: String) = detached && monitorKey == "A"
            override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean) = enabled
        }
        val controller = WindowsDisplayHdrController(backend = backend)
        try {
            assertEquals(HdrToggleDecision.ENABLE_SYSTEM_HDR, controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500L))
            selected = "B"
            assertEquals(HdrToggleDecision.NO_OP, controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500L))
            assertEquals("A", controller.activeMonitorKey)
            detached = true
            assertEquals(HdrToggleDecision.ENABLE_SYSTEM_HDR, controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500L))
            assertEquals("B", controller.activeMonitorKey)
        } finally {
            controller.close()
        }
    }

    @Test
    fun hdrControllerRestoresMonitorABeforeSwitchingToMonitorBOnWindowMove() {
        val monitorState = LinkedHashMap<String, DisplayHdrCapability>().apply {
            put("\\\\.\\DISPLAY1", DisplayHdrCapability(supported = true, currentlyEnabled = false, displayName = "\\\\.\\DISPLAY1"))
            put("\\\\.\\DISPLAY2", DisplayHdrCapability(supported = true, currentlyEnabled = false, displayName = "\\\\.\\DISPLAY2"))
            put("\\\\.\\DISPLAY3", DisplayHdrCapability(supported = false, currentlyEnabled = false, displayName = "\\\\.\\DISPLAY3"))
        }
        var currentWindowMonitor = "\\\\.\\DISPLAY1"
        val transitions = CopyOnWriteArrayList<Pair<String, Boolean>>()

        val backend = object : WindowsDisplayHdrBackend {
            override fun resolveMonitorKey(targetHwnd: Long): String = currentWindowMonitor
            override fun queryDisplayCapability(targetHwnd: Long): DisplayHdrCapability? = monitorState[currentWindowMonitor]
            override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean =
                setAdvancedColorEnabledForMonitor(currentWindowMonitor, targetHwnd, enabled)
            override fun setAdvancedColorEnabledForMonitor(monitorKey: String, targetHwnd: Long, enabled: Boolean): Boolean {
                transitions.add(monitorKey to enabled)
                val cur = monitorState[monitorKey] ?: return false
                monitorState[monitorKey] = cur.copy(currentlyEnabled = enabled)
                return true
            }
        }

        val controller = WindowsDisplayHdrController(backend = backend)
        try {
            // 1. Start HDR10 on Monitor A (DISPLAY1).
            assertEquals(HdrToggleDecision.ENABLE_SYSTEM_HDR, controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500L))
            assertEquals("\\\\.\\DISPLAY1", controller.activeMonitorKey)
            assertTrue(monitorState["\\\\.\\DISPLAY1"]!!.currentlyEnabled)

            // 2. Move the SAME window HWND from Monitor A -> Monitor B (DISPLAY2, HDR-capable SDR).
            currentWindowMonitor = "\\\\.\\DISPLAY2"
            assertEquals(HdrToggleDecision.ENABLE_SYSTEM_HDR, controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500L))
            assertEquals("\\\\.\\DISPLAY2", controller.activeMonitorKey)
            assertFalse("Monitor A must be restored to SDR", monitorState["\\\\.\\DISPLAY1"]!!.currentlyEnabled)
            assertTrue("Monitor B must now be in HDR", monitorState["\\\\.\\DISPLAY2"]!!.currentlyEnabled)

            // 3. Move window from Monitor B -> Monitor C (DISPLAY3, SDR-only): Monitor B restored, Monitor C untouched.
            currentWindowMonitor = "\\\\.\\DISPLAY3"
            assertEquals(HdrToggleDecision.RESTORE_SYSTEM_SDR, controller.onSlotFormatChanged(0, "HDR10", targetHwnd = 500L))
            assertNull(controller.activeMonitorKey)
            assertFalse(controller.toggledToHdrByDialbird)
            assertFalse(monitorState["\\\\.\\DISPLAY2"]!!.currentlyEnabled)

            assertEquals(
                listOf(
                    "\\\\.\\DISPLAY1" to true,
                    "\\\\.\\DISPLAY1" to false,
                    "\\\\.\\DISPLAY2" to true,
                    "\\\\.\\DISPLAY2" to false,
                ),
                transitions,
            )
        } finally {
            controller.close()
        }
    }

    // ---------------------------------------------------------------- VP1-DSK-16, VP2-DSK-10, VP3-DSK-04

    @Test
    fun videoSurfacesHonorOverlaySuppressionAspectModesAndSharedMonitorInfoStruct() {
        assertTrue(shouldUseNativeWidSurface(isWindows = true, isMultiView = false, preferNativeWid = true, enginePreferWid = false, suppressNativeOverlay = false))
        assertFalse(shouldUseNativeWidSurface(isWindows = true, isMultiView = false, preferNativeWid = true, enginePreferWid = true, suppressNativeOverlay = true))

        val fit = computeAspectDestRect(1920f, 1080f, 1280f, 720f, VideoAspectMode.FIT)
        val ratio43 = computeAspectDestRect(1920f, 1080f, 1280f, 720f, VideoAspectMode.RATIO_4_3)
        val fill = computeAspectDestRect(1920f, 1080f, 1280f, 960f, VideoAspectMode.FILL)
        assertEquals(1920f, fit.width, 0.5f)
        assertEquals(1440f, ratio43.width, 0.5f)
        assertEquals(1440f, fill.height, 0.5f)

        val info = Win32DisplayNative.MONITORINFOEXW()
        assertTrue(info.cbSize > 0)
        "\\\\.\\DISPLAY1".toCharArray().copyInto(info.szDevice)
        assertEquals("\\\\.\\DISPLAY1", info.deviceNameString())
    }

    // ---------------------------------------------------------------- DSK-01, DSK-02, DSK-06

    @Test
    fun surfaceModeMismatchDetectsHwndSwapEvenWhenWidModeRemainsTrue() {
        assertFalse(
            LibMpvPlaybackEngine.isSurfaceModeMismatched(
                wantWid = true,
                wid = 1001L,
                initializedInWidMode = true,
                initializedWid = 1001L,
            ),
        )
        assertTrue(
            "Replacing a destroyed HWND with a new HWND must trigger mpv reinitialization",
            LibMpvPlaybackEngine.isSurfaceModeMismatched(
                wantWid = true,
                wid = 2002L,
                initializedInWidMode = true,
                initializedWid = 1001L,
            ),
        )
        assertTrue(
            LibMpvPlaybackEngine.isSurfaceModeMismatched(
                wantWid = false,
                wid = 0L,
                initializedInWidMode = true,
                initializedWid = 1001L,
            ),
        )
        assertFalse(
            LibMpvPlaybackEngine.isSurfaceModeMismatched(
                wantWid = false,
                wid = 0L,
                initializedInWidMode = false,
                initializedWid = 0L,
            ),
        )
    }

    @Test
    fun hdrControllerStopFastPathDoesNotSpawnWorkerThreadWhenUntrackedAndSdr() {
        val backend = object : WindowsDisplayHdrBackend {
            override fun queryDisplayCapability(targetHwnd: Long): DisplayHdrCapability? = null
            override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean = false
        }
        val controller = WindowsDisplayHdrController(backend = backend)
        try {
            assertFalse(controller.hasAsyncExecutorForTest)
            controller.onSlotStoppedOrReleasedAsync(slotId = 0)
            controller.onSlotStoppedOrReleasedAsync(slotId = 99)
            assertFalse(
                "onSlotStoppedOrReleasedAsync must not spawn dialbird-win32-hdr-worker when slot was never HDR-active",
                controller.hasAsyncExecutorForTest,
            )
        } finally {
            controller.close()
        }
    }

    @Test
    fun sceneMaxLatchAndFpsDeadbandSuppressPerFramePropertyStorms() {
        assertFalse(
            "estimated-vf-fps must be handled directly with deadband rather than triggering full syncVideoDimensions",
            "estimated-vf-fps" in MpvHdrMetadataExtractor.VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES,
        )
        assertTrue(LibMpvPlaybackEngine.shouldAcceptFpsUpdate(0f, 23.976f))
        assertFalse(LibMpvPlaybackEngine.shouldAcceptFpsUpdate(23.976f, 23.980f))
        assertFalse(LibMpvPlaybackEngine.shouldAcceptFpsUpdate(23.976f, 23.950f))
        assertTrue(LibMpvPlaybackEngine.shouldAcceptFpsUpdate(23.976f, 59.94f))
        assertFalse(LibMpvPlaybackEngine.shouldAcceptFpsUpdate(23.976f, Float.NaN))

        val latch = MpvSceneMaxLatch()
        assertFalse(latch.hasPositiveSceneMax)
        // First positive value flips false -> true once.
        assertTrue(latch.onComponentUpdate("video-params/scene-max-r", 512.0, gen = 1L))
        assertTrue(latch.hasPositiveSceneMax)
        // Subsequent per-frame dynamic HDR10+ values do not trigger redundant syncs.
        assertFalse(latch.onComponentUpdate("video-params/scene-max-g", 480.0, gen = 1L))
        assertFalse(latch.onComponentUpdate("video-params/scene-max-b", 420.0, gen = 1L))
        assertFalse(latch.onComponentUpdate("video-params/scene-max-r", 700.0, gen = 1L))
        assertFalse(latch.onComponentUpdate("video-params/scene-max-b", 0.0, gen = 1L))
        // Only when ALL three drop to non-positive / null does true -> false edge fire.
        assertFalse(latch.onComponentUpdate("video-params/scene-max-r", 0.0, gen = 1L))
        assertTrue(latch.onComponentUpdate("video-params/scene-max-g", null, gen = 1L))
        assertFalse(latch.hasPositiveSceneMax)
        // New openGeneration resets cleanly and fires false -> true again.
        assertTrue(latch.onComponentUpdate("video-params/scene-max-b", 350.0, gen = 2L))
        assertTrue(latch.hasPositiveSceneMax)
    }
}
