package com.dialbird.app.windows.desktop.player

import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.ptr.PointerByReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.lang.ref.Reference
import java.nio.file.Files
import javax.imageio.ImageIO

/**
 * Upside-down video on the offscreen OpenGL path (Windows MSIX multi-view/previews, Linux EGL, macOS CGL).
 *
 * The production FBO + `glReadPixels` readback must hand Skia top-down rows. These tests drive a real libmpv
 * (the staged `libmpv-2.dll`) with a still image whose top half is red and bottom half is blue, and read back the
 * rendered pixels through the production [GlFboPboPipeline] and through the `sw` fallback. They are skipped where
 * no libmpv binary or no offscreen OpenGL context exists (CI images without a GPU/driver).
 */
class V343DesktopGlReadbackOrientationTest {

    @Test
    fun fboReadbackFlipConstantRendersUprightAndTheOldValueWasUpsideDown() {
        val api = loadLibMpvOrSkip()
        val gl = DesktopGlContext.createOffscreen()
        assumeTrue("no offscreen OpenGL context on this host", gl != null)
        gl!!
        val image = patternImage()
        val mpv = createMpv(api, image)
        var rCtx: Pointer? = null
        var getProc: MpvGlGetProcAddressCallback? = null
        try {
            assertTrue(gl.makeCurrent())
            getProc = object : MpvGlGetProcAddressCallback {
                override fun invoke(ctx: Pointer?, name: String): Pointer? = gl.getProcAddress(name)
            }
            val initMem = Memory(16).apply {
                setPointer(0L, CallbackReference.getFunctionPointer(getProc))
                setPointer(8L, null)
            }
            val create = LibMpvNative.RenderParamList(4).apply {
                addCString(LibMpvNative.MPV_RENDER_PARAM_API_TYPE, "opengl")
                addPointer(LibMpvNative.MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, initMem)
                finish()
            }
            val ref = PointerByReference()
            val rc = api.mpv_render_context_create(ref, mpv, create.memory)
            Reference.reachabilityFence(initMem)
            Reference.reachabilityFence(create)
            assumeTrue("mpv could not create an OpenGL render context (rc=$rc)", rc == 0 && ref.value != null)
            rCtx = ref.value
            loadAndAwaitFrame(api, mpv, rCtx!!, image)

            val dst = Memory(SIZE.toLong() * SIZE * 4)
            fun renderWithFlip(flip: Int): Pair<Rgb, Rgb> {
                val fboMem = Memory(16)
                val flipMem = Memory(4).apply { setInt(0, flip) }
                val params = LibMpvNative.RenderParamList(4)
                gl.requestImmediateReadback()
                val ok = gl.renderAndCopyBgra(SIZE, SIZE, dst) { fbo ->
                    fboMem.setInt(0L, fbo)
                    fboMem.setInt(4L, SIZE)
                    fboMem.setInt(8L, SIZE)
                    fboMem.setInt(12L, DesktopGlContext.GL_RGBA8)
                    params.clear()
                    params.addPointer(LibMpvNative.MPV_RENDER_PARAM_OPENGL_FBO, fboMem)
                    params.addPointer(LibMpvNative.MPV_RENDER_PARAM_FLIP_Y, flipMem)
                    params.finish()
                    api.mpv_render_context_render(rCtx!!, params.memory) == 0
                }
                assertTrue("GL render/readback failed (flip=$flip)", ok)
                if (DEBUG) System.err.println("flip=$flip top=${sampleBgra(dst, SIZE / 8)} bottom=${sampleBgra(dst, SIZE - 1 - SIZE / 8)}")
                return sampleBgra(dst, row = SIZE / 8) to sampleBgra(dst, row = SIZE - 1 - SIZE / 8)
            }

            // The first render(s) after the frame flag can still show black or stale texture contents while mpv
            // uploads the frame to the GPU: wait until the red/blue pattern is visible in either orientation.
            val warmDeadline = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < warmDeadline) {
                val (t, b) = renderWithFlip(LibMpvPlaybackEngine.FBO_READBACK_FLIP_Y)
                if ((t.isRed() && b.isBlue()) || (t.isBlue() && b.isRed())) break
                Thread.sleep(20)
            }
            val (prodTop, prodBottom) = renderWithFlip(LibMpvPlaybackEngine.FBO_READBACK_FLIP_Y)
            assertTrue("production flip: first readback row must be the red top half, was $prodTop", prodTop.isRed())
            assertTrue("production flip: last readback row must be the blue bottom half, was $prodBottom", prodBottom.isBlue())

            // Sensitivity check: the pre-fix value (1) really produced an upside-down frame on this path.
            val (oldTop, oldBottom) = renderWithFlip(1)
            assertTrue("flip_y=1 should invert the FBO readback, top was $oldTop", oldTop.isBlue())
            assertTrue("flip_y=1 should invert the FBO readback, bottom was $oldBottom", oldBottom.isRed())
        } finally {
            if (rCtx != null) {
                gl.makeCurrent()
                api.mpv_render_context_free(rCtx)
            }
            api.mpv_terminate_destroy(mpv)
            gl.close()
            Reference.reachabilityFence(getProc)
            image.delete()
        }
    }

    @Test
    fun softwareFallbackRendersUpright() {
        val api = loadLibMpvOrSkip()
        val image = patternImage()
        val mpv = createMpv(api, image)
        var rCtx: Pointer? = null
        try {
            val create = LibMpvNative.RenderParamList(2).apply {
                addCString(LibMpvNative.MPV_RENDER_PARAM_API_TYPE, "sw")
                finish()
            }
            val ref = PointerByReference()
            val rc = api.mpv_render_context_create(ref, mpv, create.memory)
            Reference.reachabilityFence(create)
            assertEquals("sw render context must always be available", 0, rc)
            rCtx = ref.value
            loadAndAwaitFrame(api, mpv, rCtx!!, image)

            val dst = Memory(SIZE.toLong() * SIZE * 4)
            val size = Memory(8).apply { setInt(0, SIZE); setInt(4, SIZE) }
            val stride = Memory(8).apply { setLong(0, SIZE * 4L) }
            val format = Memory(5).apply { write(0, "bgra\u0000".toByteArray(Charsets.US_ASCII), 0, 5) }
            val params = LibMpvNative.RenderParamList(6).apply {
                addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_SIZE, size)
                addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_FORMAT, format)
                addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_STRIDE, stride)
                addPointer(LibMpvNative.MPV_RENDER_PARAM_SW_POINTER, dst)
                finish()
            }
            assertEquals(0, api.mpv_render_context_render(rCtx, params.memory))
            val top = sampleBgra(dst, row = SIZE / 8)
            val bottom = sampleBgra(dst, row = SIZE - 1 - SIZE / 8)
            assertTrue("sw path: top row must be red, was $top", top.isRed())
            assertTrue("sw path: bottom row must be blue, was $bottom", bottom.isBlue())
        } finally {
            rCtx?.let { api.mpv_render_context_free(it) }
            api.mpv_terminate_destroy(mpv)
            image.delete()
        }
    }

    private data class Rgb(val r: Int, val g: Int, val b: Int) {
        fun isRed() = r > 150 && b < 100 && g < 100
        fun isBlue() = b > 150 && r < 100 && g < 100
    }

    private fun sampleBgra(mem: Memory, row: Int): Rgb {
        val off = (row.toLong() * SIZE + SIZE / 2) * 4
        return Rgb(
            r = mem.getByte(off + 2).toInt() and 0xFF,
            g = mem.getByte(off + 1).toInt() and 0xFF,
            b = mem.getByte(off).toInt() and 0xFF,
        )
    }

    private fun patternImage(): File {
        val img = BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color.RED
        g.fillRect(0, 0, SIZE, SIZE / 2)
        g.color = Color.BLUE
        g.fillRect(0, SIZE / 2, SIZE, SIZE / 2)
        g.dispose()
        val file = Files.createTempFile("dialbird-orientation-", ".png").toFile()
        ImageIO.write(img, "png", file)
        return file
    }

    private fun createMpv(api: LibMpvApi, image: File): Pointer {
        val mpv = api.mpv_create() ?: error("mpv_create failed")
        for ((k, v) in listOf(
            "vo" to "libmpv",
            "ao" to "null",
            "audio" to "no",
            "hwdec" to "no",
            "terminal" to "no",
            "config" to "no",
            "keep-open" to "yes",
            "image-display-duration" to "inf",
            "video-unscaled" to "no",
            "keepaspect" to "no",
        )) {
            api.mpv_set_option_string(mpv, k, v)
        }
        assertEquals("mpv_initialize", 0, api.mpv_initialize(mpv))
        if (DEBUG) api.mpv_request_log_messages(mpv, "v")
        check(image.isFile)
        return mpv
    }

    private fun loadAndAwaitFrame(api: LibMpvApi, mpv: Pointer, rCtx: Pointer, image: File) {
        assertEquals(0, api.mpv_command(mpv, StringArray(arrayOf("loadfile", image.absolutePath), "UTF-8")))
        val deadline = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < deadline) {
            val ev = api.mpv_wait_event(mpv, 0.05)
            if (DEBUG && ev != null && ev.event_id == LibMpvNative.MPV_EVENT_LOG_MESSAGE && ev.data != null) {
                val m = MpvEventLogMessage(ev.data!!)
                System.err.print("[mpv ${m.prefix}/${m.level}] ${m.text}")
            }
            if ((api.mpv_render_context_update(rCtx) and LibMpvNative.MPV_RENDER_UPDATE_FRAME) != 0L) return
        }
        error("libmpv produced no video frame for ${image.name} within 15 s")
    }

    private fun loadLibMpvOrSkip(): LibMpvApi {
        val candidates = listOfNotNull(
            System.getProperty("dialbird.mpv.dir"),
            System.getenv("DIALBIRD_MPV_DIR"),
            "build/desktop-app-resources/windows",
            "build/desktop-app-resources/linux",
            "build/desktop-app-resources/macos",
        ).map { File(it).absoluteFile }
        val names = LibMpvNative.candidateLibraryNames()
        val lib = candidates.firstNotNullOfOrNull { dir -> names.map { File(dir, it) }.firstOrNull { it.isFile } }
        assumeTrue("no staged libmpv binary (checked $candidates)", lib != null)
        lib!!
        NativeLibrary.addSearchPath(lib.name, lib.parentFile.absolutePath)
        if (Platform.isWindows()) {
            Kernel32DllDir.INSTANCE?.SetDllDirectoryW((lib.parentFile.absolutePath + "\u0000").toCharArray())
        }
        return runCatching { Native.load(lib.absolutePath, LibMpvApi::class.java) }
            .getOrElse { assumeTrue("libmpv failed to load: ${it.message}", false); error("unreachable") }
    }

    private companion object {
        const val SIZE = 64
        val DEBUG = System.getProperty("dialbird.test.mpvDebug") == "true"
    }
}
