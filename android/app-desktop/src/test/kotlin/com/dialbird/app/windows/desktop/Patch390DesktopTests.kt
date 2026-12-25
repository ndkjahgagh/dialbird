package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.db.CrossProcessRecordingInvalidator
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.windows.desktop.player.DesktopGlContext
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.MpvRenderPipeline
import com.dialbird.app.windows.desktop.player.SharedGlContextRegistry
import com.dialbird.app.windows.desktop.player.SlotRenderFrame
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities

class Patch390DesktopTests {

    private class StubSmbStore : SmbDvrSecretStore {
        private var cfg = SmbDvrConfig()
        override fun getSmbDvrConfig(): SmbDvrConfig = cfg
        override fun setSmbDvrConfig(config: SmbDvrConfig) { cfg = config }
        override fun clearSmbDvrConfig() { cfg = SmbDvrConfig() }
    }

    @Test
    fun mpvRenderPipelineReclaimsIdleBuffersAfterGraceAndCancelsOnQuickZap() {
        val releasedTargets = AtomicInteger(0)
        val fakeGl = object : DesktopGlContext {
            override val sharedContextHandle: Pointer? = null
            override fun makeCurrent(): Boolean = true
            override fun getProcAddress(name: String): Pointer? = null
            override fun ensureSize(w: Int, h: Int): Boolean = true
            override fun releaseTargets() {
                releasedTargets.incrementAndGet()
            }
            override fun renderAndCopyBgra(w: Int, h: Int, dstNativePtr: Pointer, renderIntoFbo: (Int) -> Boolean): Boolean = false
            override fun close() = Unit
        }
        val frameFlow = MutableStateFlow<SlotRenderFrame?>(null)
        val pipeline = MpvRenderPipeline(
            slotId = 0,
            preferGlShared = false,
            forceSoftwareRender = true,
            sharedGlRegistry = SharedGlContextRegistry(),
            frameFlow = frameFlow,
            isPoolEmpty = { true },
            isReleased = { false },
            isRenderPaused = { false },
            isWidMode = { false },
            isPausedState = { false },
            isMultiView = { false },
            currentOpenGeneration = { 1L },
            isCurrentMpv = { false },
            currentTargetDimensions = { 64 to 64 },
            hasNativeVideoDimensions = { false },
            ensureVideoDimensionsSynced = {},
            onFramePublished = { _, _, _, _ -> },
            currentVideoOutputOwner = { Any() },
        )
        try {
            // 1. Quick zap cancels pending idle reclaim before grace elapses -> buffers stay intact.
            pipeline.seedRasterSlotsForTest(w = 64, h = 64, count = 2, gl = fakeGl)
            assertEquals(2, pipeline.allocatedRasterSlotCountForTest())
            pipeline.scheduleIdleBufferReclaim(delayMs = 250L)
            Thread.sleep(40L)
            pipeline.cancelIdleBufferReclaim()
            Thread.sleep(320L)
            assertEquals("Cancelled idle reclaim must NOT evict raster slots on quick zap", 2, pipeline.allocatedRasterSlotCountForTest())
            assertEquals(0, releasedTargets.get())

            // 2. Idle stop beyond grace period reclaims all raster slots and releases GL FBO/PBO targets.
            pipeline.scheduleIdleBufferReclaim(delayMs = 50L)
            val deadline = System.currentTimeMillis() + 3_000L
            while (pipeline.idleReclaimCountForTest.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(15L)
            }
            assertEquals(1, pipeline.idleReclaimCountForTest.get())
            assertEquals("Idle reclaim must release all Skia BGRA raster slots", 0, pipeline.allocatedRasterSlotCountForTest())
            assertEquals("Idle reclaim must release GL FBO/PBO targets", 1, releasedTargets.get())
        } finally {
            pipeline.quiesceRenderContextLocked()
            pipeline.finalizeRenderExecutorShutdown()
        }
    }

    @Test
    fun savedRecordingPlayerReleaseDoesNotBlockSwingEdt() {
        val tempDir = Files.createTempDirectory("dialbird-390-edt-close-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val player = WindowsSavedRecordingPlayer(
            paths = paths,
            smbSecretStore = StubSmbStore(),
            smbRelativePath = "",
            expectedTargetId = "",
            isGrowingProvider = { false },
            httpHeaders = emptyMap(),
            allowedHttpOriginBaseUrl = null,
            sharedPrefs = InMemoryPreferencesStore(),
        )
        val releaseHookGate = CountDownLatch(1)
        val teardownStarted = CountDownLatch(1)
        val teardownDone = CountDownLatch(1)
        val hookRanOnEdt = AtomicBoolean(true)
        player.blockingTeardownHookForTest = {
            hookRanOnEdt.set(SwingUtilities.isEventDispatchThread())
            teardownStarted.countDown()
            releaseHookGate.await(5, TimeUnit.SECONDS)
        }
        player.teardownDoneLatchForTest = teardownDone
        try {
            val edtDurationMs = AtomicLong(Long.MAX_VALUE)
            SwingUtilities.invokeAndWait {
                val startNs = System.nanoTime()
                player.release()
                edtDurationMs.set((System.nanoTime() - startNs) / 1_000_000L)
            }
            assertTrue(
                "release() on Swing EDT must offload blocking teardown instead of blocking EDT (took ${edtDurationMs.get()}ms)",
                edtDurationMs.get() < 500L,
            )
            assertTrue("Background teardown thread must start promptly", teardownStarted.await(3, TimeUnit.SECONDS))
            assertFalse("Blocking teardown must NOT execute on Swing EDT", hookRanOnEdt.get())
            releaseHookGate.countDown()
            assertTrue("Background teardown must finish cleanly", teardownDone.await(5, TimeUnit.SECONDS))
        } finally {
            releaseHookGate.countDown()
            teardownDone.await(2, TimeUnit.SECONDS)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun libMpvNativeForbiddenMarkersMatchCanonicalJsonTable() {
        var cursor: File? = File(System.getProperty("user.dir")).absoluteFile
        var jsonFile: File? = null
        repeat(5) {
            val dir = cursor ?: return@repeat
            for (rel in arrayOf("scripts/gpl-prohibited-markers.json", "android/scripts/gpl-prohibited-markers.json")) {
                val candidate = File(dir, rel)
                if (candidate.isFile) {
                    jsonFile = candidate
                    return@repeat
                }
            }
            cursor = dir.parentFile
        }
        assertNotNull("Expected canonical gpl-prohibited-markers.json in repo", jsonFile)
        val canonical = Json.parseToJsonElement(jsonFile!!.readText(Charsets.UTF_8))
            .jsonObject["forbidden_gpl_markers"]!!
            .jsonArray
            .map { it.jsonPrimitive.content }
        assertEquals(canonical, LibMpvNative.FORBIDDEN_GPL_MARKERS)
    }

    @Test
    fun linuxMprisDesktopEntryMatchesPackagedDesktopNameAndMacOsNowPlayingBridgePublishesState() {
        assertEquals("dialbird-desktop", MprisDbusBackend.DESKTOP_ENTRY_NAME)
        assertTrue(
            "MPRIS DesktopEntry must match dialbird-desktop.desktop",
            MprisDbusBackend.mprisScriptForTest().contains("'dialbird-desktop'"),
        )

        val events = ArrayList<Triple<Boolean, String, MacOsNowPlayingBackend.PlaybackState>>()
        val closed = AtomicBoolean(false)
        val backend = MacOsNowPlayingBackend(
            bridgeFactory = {
                object : MacOsNowPlayingBackend.ObjcNowPlayingBridge {
                    override fun updateNowPlaying(
                        active: Boolean,
                        title: String,
                        subtitle: String,
                        playbackRate: Double,
                        playbackState: MacOsNowPlayingBackend.PlaybackState,
                    ) {
                        events.add(Triple(active, title, playbackState))
                    }

                    override fun close() {
                        closed.set(true)
                    }
                }
            },
        )
        assertTrue(backend.attach(1L) {})
        backend.apply(WindowsSystemMediaControls.MediaState(active = true, title = "News HD", subtitle = "Live", isPlaying = true))
        backend.apply(WindowsSystemMediaControls.MediaState(active = true, title = "News HD", subtitle = "Live", isPlaying = false))
        backend.close()

        assertEquals(3, events.size)
        assertEquals(Triple(true, "News HD", MacOsNowPlayingBackend.PlaybackState.PLAYING), events[0])
        assertEquals(Triple(true, "News HD", MacOsNowPlayingBackend.PlaybackState.PAUSED), events[1])
        assertEquals(Triple(false, "", MacOsNowPlayingBackend.PlaybackState.STOPPED), events[2])
        assertTrue(closed.get())
    }

    @Test
    fun idleCursorControllerDefaultClockIsMonotonicAndInvalidatorClosesCleanlyOnShutdown() = runBlocking {
        // Monotonic default clock: tracks System.nanoTime() / 1_000_000L rather than wall-clock epoch millis.
        val beforeMonoMs = System.nanoTime() / 1_000_000L
        val controller = IdleCursorController(idleTimeoutMs = 3_000L)
        val afterMonoMs = System.nanoTime() / 1_000_000L
        assertTrue(
            "IdleCursorController default clock should match monotonic nanoTime millis (${controller.lastActivityMs} not in $beforeMonoMs..$afterMonoMs)",
            controller.lastActivityMs in (beforeMonoMs - 10L)..(afterMonoMs + 10L),
        )
        assertTrue(
            "IdleCursorController default clock must not use wall-clock System.currentTimeMillis()",
            kotlin.math.abs(controller.lastActivityMs - System.currentTimeMillis()) > 60_000L,
        )

        val tempDir = Files.createTempDirectory("dialbird-390-invalidator-").toFile()
        try {
            val dbFile = File(tempDir, "dialbird.db")
            val db = DialbirdDatabase.buildJvmDatabase(dbFile)
            val watchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val invalidator = CrossProcessRecordingInvalidator(db, dbFile, pollIntervalMs = 50L)
            try {
                val job = invalidator.start(watchScope)
                assertTrue(job.isActive)
                invalidator.close()
                watchScope.cancel()
                withTimeout(3_000L) {
                    watchScope.coroutineContext[Job]?.join()
                }
                assertFalse("Invalidator job must terminate cleanly on shutdown", job.isActive)
            } finally {
                runCatching { invalidator.close() }
                runCatching {
                    withTimeout(3_000L) {
                        watchScope.coroutineContext[Job]?.cancelAndJoin()
                    }
                }
                runCatching { db.close() }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
