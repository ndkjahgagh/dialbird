package com.dialbird.app.windows.desktop.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeDialog
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.windows.desktop.NativePlayerControls
import com.dialbird.app.windows.desktop.NativeVideoOpening
import com.dialbird.app.windows.desktop.supportsNativePlayerLayer
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.RECT
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Robot
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class WindowsNativePresentationTest {
    @Test
    fun realWglReadbackNeverReturnsThePreviousChannelAcrossThirtyChanges() {
        assumeTrue(Platform.isWindows())
        val context = DesktopGlContext.createOffscreen()
        assumeTrue("WGL not available", context != null)
        context!!.use { gl ->
            assertTrue(gl.makeCurrent())
            fun function(name: String) = Function.getFunction(
                checkNotNull(gl.getProcAddress(name)), DesktopGlContext.glCallingConvention(),
            )
            val color = function("glClearColor")
            val clear = function("glClear")
            val packing = function("glPixelStorei")
            Memory(64L * 64 * 4).use { pixels ->
                repeat(30) { generation ->
                    if (generation % 5 == 4) gl.releaseTargets()
                    gl.requestImmediateReadback()
                    val red = generation % 2 == 0
                    assertTrue("readback $generation", gl.renderAndCopyBgra(64, 64, pixels) {
                        color.invokeVoid(arrayOf(if (red) 1f else 0f, 0f, if (red) 0f else 1f, 1f))
                        clear.invokeVoid(arrayOf(0x4000)) // GL_COLOR_BUFFER_BIT
                        // Simulate an external renderer leaving dirty pack offsets.
                        packing.invokeVoid(arrayOf(DesktopGlContext.GL_PACK_SKIP_ROWS, 2))
                        packing.invokeVoid(arrayOf(DesktopGlContext.GL_PACK_SKIP_PIXELS, 3))
                        true
                    })
                    assertEquals("first pixel of $generation", if (red) 0xFFFF0000.toInt() else 0xFF0000FF.toInt(), pixels.getInt(0))
                    assertEquals(pixels.getInt(0), pixels.getInt(pixels.size() - 4))
                }
            }
        }
    }

    @Test
    fun childHwndSurvivesAnchorRemovalOnlyWhileDecoderLeaseIsHeld() {
        assumeTrue(Platform.isWindows() && !GraphicsEnvironment.isHeadless())
        val peer = onEdt {
            val host = Frame()
            try {
                val canvas = Canvas()
                host.add(canvas)
                host.setSize(320, 180)
                host.addNotify()
                val attached = checkNotNull(RetainedVideoPeer.attach(canvas))
                assertTrue(attached.lifetime.tryAcquire())
                attached.park()
                attached
            } finally {
                host.dispose()
            }
        }
        val hwnd = HWND(Pointer(peer.hwnd))
        try {
            assertTrue(User32.INSTANCE.IsWindow(hwnd))
            assertFalse(User32.INSTANCE.IsWindowVisible(hwnd))
            assertFalse(peer.lifetime.tryAcquire())
        } finally {
            peer.lifetime.release()
        }
        onEdt { Unit } // Flush disposal posted by the final native release.
        assertFalse(User32.INSTANCE.IsWindow(hwnd))
    }

    @Test
    fun nativeWindowBeforeSlotPresentsVideoUnderLiveComposeControlsWithoutRestartingMpv() {
        assumeTrue(Platform.isWindows() && !GraphicsEnvironment.isHeadless() && LibMpvNative.isAvailable())
        // Gradle and isolated JVMs may have different java.io.tmpdir values but share a desktop.
        // Two topmost fixtures at the same location obscure each other and invalidate hit testing.
        val temp = File(System.getenv("TEMP") ?: System.getProperty("java.io.tmpdir"))
        val file = temp.resolve("dialbird-native-overlay-test.lock").toPath()
        FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val start = System.nanoTime()
            while (true) {
                val lease = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (lease != null) {
                    lease.use { verifyNativeOverlay() }
                    return
                }
                check(System.nanoTime() - start < 60_000_000_000L) { "Timed out acquiring exclusive test window" }
                Thread.sleep(50)
            }
        }
    }

    private fun verifyNativeOverlay() = runBlocking {
        val fixture = System.getProperty("dialbird.testMedia.dir")?.let { File(it, "test_1080p60_ch1.ts") }
            ?.takeIf { it.isFile } ?: File(requireNotNull(System.getProperty("dialbird.testMedia.demo")))
        val root = Files.createTempDirectory("dialbird-native-overlay").toFile()
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val controller = WindowsDisplayHdrController(
            backend = object : WindowsDisplayHdrBackend {
                override fun queryDisplayCapability(targetHwnd: Long) = null
                override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean =
                    error("test must not touch the monitor")
            },
            initialAutoToggleEnabled = false,
        )
        val engine = LibMpvPlaybackEngine(paths, displayHdrController = controller, audioEndpointMonitor = null)
        val initializations = AtomicInteger()
        val unavailable = AtomicInteger()
        val marker = mutableStateOf(true)
        val owner = onEdt { ComposeWindow() }
        try {
            assumeTrue("Per-pixel translucency unavailable", onEdt { supportsNativePlayerLayer(owner) })
            val local = fixture.copyTo(paths.recordingsDir.resolve(fixture.name))
            engine.nativeInitHookForTest = { initializations.incrementAndGet() }
            engine.setNativeWidPreferred(0, true)
            engine.setDefaultSlotVolume(0f)
            onEdt {
                owner.title = "Dialbird native video test"
                // Keep the disposable fixture visible even when Studio is active in front of other apps.
                owner.isAlwaysOnTop = true
                owner.setSize(480, 320)
                owner.setLocationRelativeTo(null)
                owner.setContent {
                    WindowsNativeWidCanvas(
                        engine, 0, null, Modifier.fillMaxSize(), description = "Test video",
                        onUnavailable = { unavailable.incrementAndGet() },
                    )
                    NativePlayerControls(
                        owner = owner, visible = true, fullscreen = false, onPreviewKeyEvent = { false },
                        onClose = {}, onFocus = {},
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            NativeVideoOpening(Modifier.fillMaxSize(), null, "Test video")
                            if (marker.value) Box(Modifier.size(72.dp).background(Color.Magenta))
                        }
                    }
                }
                owner.isVisible = true
            }
            val robot = Robot()
            val windowAt = NativeLibrary.getInstance("user32").getFunction("WindowFromPoint", Function.ALT_CONVENTION)
            fun markerVisible(): Boolean? {
                val point = onEdt {
                    val layer = owner.ownedWindows.filterIsInstance<ComposeDialog>().firstOrNull { it.isShowing }
                        ?: return@onEdt null
                    if (layer.size != owner.contentPane.size || layer.locationOnScreen != owner.contentPane.locationOnScreen) {
                        return@onEdt null
                    }
                    // AWT focus alone cannot establish visibility. Only sample a point owned by the control layer.
                    val rootHwnd = HWND(Native.getWindowPointer(layer))
                    val bounds = RECT()
                    if (!User32.INSTANCE.GetWindowRect(rootHwnd, bounds)) return@onEdt null
                    val transform = layer.graphicsConfiguration.defaultTransform
                    val x = bounds.left + (24 * transform.scaleX).toInt()
                    val y = bounds.top + (24 * transform.scaleY).toInt()
                    val packedPoint = (y.toLong() shl 32) or (x.toLong() and 0xffffffffL)
                    val hit = windowAt.invokePointer(arrayOf<Any>(packedPoint)) ?: return@onEdt null
                    if (User32.INSTANCE.GetAncestor(HWND(hit), 2) != rootHwnd) return@onEdt null
                    layer.locationOnScreen.apply { translate(24, 24) }
                } ?: return null
                val pixel = robot.getPixelColor(point.x, point.y)
                return pixel.red > 175 && pixel.blue > 175 && pixel.green < 80
            }
            suspend fun awaitMarker(visible: Boolean, phase: String, timeoutMs: Long = 3_000L) {
                var seen: Boolean? = null
                val matched = withTimeoutOrNull(timeoutMs) {
                    while (true) {
                        seen = markerVisible()
                        if (seen == visible) break
                        delay(30)
                    }
                    true
                }
                assertTrue("Overlay $phase expected=$visible observed=$seen (null means unowned or unaligned)", matched == true)
            }
            awaitMarker(true, "initial", 15_000L)
            assertEquals(0, unavailable.get())
            suspend fun openAndAwaitFirstFrame(channelId: String) {
                val slot = engine.acquireSlot(0)
                engine.setSlotMute(0, true)
                slot.open(
                    request = ResolvedPlaybackRequest(url = local.absolutePath, userAgent = "DialbirdTest/1.0"),
                    config = SlotPlaybackConfig(channelId = channelId, isLive = false, playWhenReady = true),
                )
                withTimeout(15_000L) {
                    while (engine.slots.value[0]?.let { it.channelId == channelId && it.firstFrameRendered } != true) {
                        delay(50)
                    }
                }
                assertTrue(engine.isUsingNativeWidSurface(0))
            }
            // Exercise a late slot allocation after the original HWND and viewport callbacks have settled.
            delay(500)
            openAndAwaitFirstFrame("native")
            repeat(30) { cycle ->
                if (cycle == 10) onEdt { owner.setSize(524, 346) }
                if (cycle == 20) onEdt { owner.setSize(480, 320) }
                onEdt { marker.value = false }
                awaitMarker(false, "hide $cycle")
                onEdt { marker.value = true }
                awaitMarker(true, "show $cycle")
            }
            assertEquals("controls must not recreate the decoder", 1, initializations.get())
            assertTrue(engine.isUsingNativeWidSurface(0))

            // Reuse the same canvas. Reacquiring a decoder cannot depend on a second addNotify or resize.
            engine.releaseSlot(0)
            openAndAwaitFirstFrame("reacquired")
            assertEquals(2, initializations.get())
            assertEquals(0, unavailable.get())
            awaitMarker(true, "reacquired")
        } finally {
            onEdt { owner.dispose() }
            engine.shutdown()
            root.deleteRecursively()
        }
    }

    private fun <T> onEdt(block: () -> T): T {
        val task = FutureTask { block() }
        EventQueue.invokeAndWait(task)
        return task.get()
    }
}
