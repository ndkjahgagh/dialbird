package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cross-OS offscreen OpenGL context + FBO + double-buffered PBO readback abstraction
 * for `libmpv`'s `MPV_RENDER_API_TYPE_OPENGL` pipeline:
 * - Windows: [Win32GlContext] (WGL hidden HWND)
 * - Linux: [LinuxEglGlContext] (EGL offscreen pbuffer)
 * - macOS: [MacOsCglGlContext] (CGL offscreen context)
 *
 * Returns `null` from [createOffscreen] when OpenGL/FBO/PBO is unavailable (e.g. headless VM/CI),
 * allowing [LibMpvPlaybackEngine] to fall back cleanly to `MPV_RENDER_API_TYPE_SW`.
 */
interface DesktopGlContext : AutoCloseable {
    val sharedContextHandle: Pointer?

    fun makeCurrent(): Boolean

    fun getProcAddress(name: String): Pointer?

    fun ensureSize(w: Int, h: Int): Boolean

    fun setImmediateReadbackMode(enabled: Boolean) {}

    fun requestImmediateReadback() {}

    fun renderAndCopyBgra(
        w: Int,
        h: Int,
        dstNativePtr: Pointer,
        renderIntoFbo: (fbo: Int) -> Boolean,
    ): Boolean

    companion object {
        const val GL_TEXTURE_2D = 0x0DE1
        const val GL_UNSIGNED_BYTE = 0x1401
        const val GL_RGBA = 0x1908
        const val GL_BGRA = 0x80E1
        const val GL_RGBA8 = 0x8058
        const val GL_TEXTURE_MIN_FILTER = 0x2801
        const val GL_TEXTURE_MAG_FILTER = 0x2800
        const val GL_LINEAR = 0x2601
        const val GL_FRAMEBUFFER = 0x8D40
        const val GL_COLOR_ATTACHMENT0 = 0x8CE0
        const val GL_FRAMEBUFFER_COMPLETE = 0x8CD5
        const val GL_PIXEL_PACK_BUFFER = 0x88EB
        const val GL_STREAM_READ = 0x88E1
        const val GL_MAP_READ_BIT = 0x0001
        const val GL_PACK_ALIGNMENT = 0x0D05

        fun createOffscreen(
            sharedContext: Pointer? = null,
            os: DesktopOs = detectDesktopOs(),
        ): DesktopGlContext? = when (os) {
            DesktopOs.WINDOWS -> Win32GlContext.createOffscreenPboSurface(sharedContext)
            DesktopOs.LINUX -> LinuxEglGlContext.createOffscreenPboSurface(sharedContext)
            DesktopOs.MACOS -> MacOsCglGlContext.createOffscreenPboSurface(sharedContext)
        }
    }
}

/**
 * Shared OpenGL FBO + double-buffered PBO readback pipeline used by [Win32GlContext],
 * [LinuxEglGlContext], and [MacOsCglGlContext]. Must only be invoked on the owning slot
 * render thread while the associated GL context is current.
 */
internal class GlFboPboPipeline(
    private val glLib: NativeLibrary,
    private val procResolver: (String) -> Pointer?,
    private val makeCurrentFn: () -> Boolean,
) {
    private fun resolveFn(name: String): Function? {
        val ptr = runCatching { procResolver(name) }.getOrNull()
        val addr = ptr?.let { Pointer.nativeValue(it) } ?: 0L
        if (addr > 3L || addr < -1L) {
            return Function.getFunction(ptr)
        }
        return runCatching { glLib.getFunction(name) }.getOrNull()
    }

    private val glGenTextures = resolveFn("glGenTextures")
    private val glDeleteTextures = resolveFn("glDeleteTextures")
    private val glBindTexture = resolveFn("glBindTexture")
    private val glTexParameteri = resolveFn("glTexParameteri")
    private val glTexImage2D = resolveFn("glTexImage2D")
    private val glPixelStorei = resolveFn("glPixelStorei")
    private val glReadPixels = resolveFn("glReadPixels")

    private val glGenFramebuffers = resolveFn("glGenFramebuffers")
    private val glBindFramebuffer = resolveFn("glBindFramebuffer")
    private val glFramebufferTexture2D = resolveFn("glFramebufferTexture2D")
    private val glCheckFramebufferStatus = resolveFn("glCheckFramebufferStatus")
    private val glDeleteFramebuffers = resolveFn("glDeleteFramebuffers")

    private val glGenBuffers = resolveFn("glGenBuffers")
    private val glDeleteBuffers = resolveFn("glDeleteBuffers")
    private val glBindBuffer = resolveFn("glBindBuffer")
    private val glBufferData = resolveFn("glBufferData")
    private val glMapBufferRange = resolveFn("glMapBufferRange")
    private val glUnmapBuffer = resolveFn("glUnmapBuffer")

    val isReady: Boolean = listOf(
        glGenTextures, glDeleteTextures, glBindTexture, glTexParameteri, glTexImage2D,
        glPixelStorei, glReadPixels, glGenFramebuffers, glBindFramebuffer,
        glFramebufferTexture2D, glCheckFramebufferStatus, glDeleteFramebuffers,
        glGenBuffers, glDeleteBuffers, glBindBuffer,
        glBufferData, glMapBufferRange, glUnmapBuffer,
    ).all { it != null }

    private var fboId = 0
    private var texId = 0
    private val pboIds = IntArray(2)
    private var width = 0
    private var height = 0
    private var writeIndex = 0
    private var hasPrimedReadback = false
    private val idScratch = Memory(8)
    private val dstBufCache = HashMap<Long, Pair<Long, ByteBuffer>>(8)

    @Volatile
    private var immediateReadbackMode = false

    private val forceImmediateNextFrame = AtomicBoolean(false)

    fun setImmediateReadbackMode(enabled: Boolean) {
        immediateReadbackMode = enabled
        if (enabled) {
            forceImmediateNextFrame.set(true)
        }
    }

    fun requestImmediateReadback() {
        forceImmediateNextFrame.set(true)
    }

    fun ensureSize(w: Int, h: Int): Boolean {
        if (!isReady || !makeCurrentFn() || w <= 0 || h <= 0) return false
        if (w == width && h == height && fboId != 0) return true
        releaseTargets()

        idScratch.clear()
        glGenTextures!!.invoke(arrayOf(1, idScratch))
        texId = idScratch.getInt(0)
        glBindTexture!!.invoke(arrayOf(DesktopGlContext.GL_TEXTURE_2D, texId))
        glTexParameteri!!.invoke(arrayOf(DesktopGlContext.GL_TEXTURE_2D, DesktopGlContext.GL_TEXTURE_MIN_FILTER, DesktopGlContext.GL_LINEAR))
        glTexParameteri.invoke(arrayOf(DesktopGlContext.GL_TEXTURE_2D, DesktopGlContext.GL_TEXTURE_MAG_FILTER, DesktopGlContext.GL_LINEAR))
        glTexImage2D!!.invoke(
            arrayOf<Any?>(
                DesktopGlContext.GL_TEXTURE_2D,
                0,
                DesktopGlContext.GL_RGBA8,
                w,
                h,
                0,
                DesktopGlContext.GL_BGRA,
                DesktopGlContext.GL_UNSIGNED_BYTE,
                null,
            ),
        )
        glBindTexture.invoke(arrayOf(DesktopGlContext.GL_TEXTURE_2D, 0))

        idScratch.clear()
        glGenFramebuffers!!.invoke(arrayOf(1, idScratch))
        fboId = idScratch.getInt(0)
        glBindFramebuffer!!.invoke(arrayOf(DesktopGlContext.GL_FRAMEBUFFER, fboId))
        glFramebufferTexture2D!!.invoke(
            arrayOf(
                DesktopGlContext.GL_FRAMEBUFFER,
                DesktopGlContext.GL_COLOR_ATTACHMENT0,
                DesktopGlContext.GL_TEXTURE_2D,
                texId,
                0,
            ),
        )
        val status = glCheckFramebufferStatus!!.invokeInt(arrayOf(DesktopGlContext.GL_FRAMEBUFFER))
        glBindFramebuffer.invoke(arrayOf(DesktopGlContext.GL_FRAMEBUFFER, 0))
        if (status != DesktopGlContext.GL_FRAMEBUFFER_COMPLETE) {
            releaseTargets()
            return false
        }

        idScratch.clear()
        glGenBuffers!!.invoke(arrayOf(2, idScratch))
        pboIds[0] = idScratch.getInt(0)
        pboIds[1] = idScratch.getInt(4)
        val byteSize = w.toLong() * h.toLong() * 4L
        for (pbo in pboIds) {
            glBindBuffer!!.invoke(arrayOf(DesktopGlContext.GL_PIXEL_PACK_BUFFER, pbo))
            glBufferData!!.invoke(arrayOf<Any?>(DesktopGlContext.GL_PIXEL_PACK_BUFFER, byteSize, null, DesktopGlContext.GL_STREAM_READ))
        }
        glBindBuffer!!.invoke(arrayOf(DesktopGlContext.GL_PIXEL_PACK_BUFFER, 0))

        width = w
        height = h
        writeIndex = 0
        hasPrimedReadback = false
        return true
    }

    fun renderAndCopyBgra(
        w: Int,
        h: Int,
        dstNativePtr: Pointer,
        renderIntoFbo: (fbo: Int) -> Boolean,
    ): Boolean {
        if (!isReady || !makeCurrentFn()) return false
        if (!ensureSize(w, h)) return false

        glBindFramebuffer!!.invoke(arrayOf(DesktopGlContext.GL_FRAMEBUFFER, fboId))
        val rendered = renderIntoFbo(fboId)
        if (!rendered) {
            glBindFramebuffer.invoke(arrayOf(DesktopGlContext.GL_FRAMEBUFFER, 0))
            return false
        }

        val byteSize = w.toLong() * h.toLong() * 4L
        val currentPbo = pboIds[writeIndex]
        val prevPbo = pboIds[1 - writeIndex]

        glPixelStorei!!.invoke(arrayOf(DesktopGlContext.GL_PACK_ALIGNMENT, 4))
        glBindBuffer!!.invoke(arrayOf(DesktopGlContext.GL_PIXEL_PACK_BUFFER, currentPbo))
        glReadPixels!!.invoke(
            arrayOf<Any?>(0, 0, w, h, DesktopGlContext.GL_BGRA, DesktopGlContext.GL_UNSIGNED_BYTE, null),
        )
        glBindFramebuffer.invoke(arrayOf(DesktopGlContext.GL_FRAMEBUFFER, 0))

        // Drain currentPbo immediately when paused, on explicit paused-seek/step flush, or on frame 0 after resize.
        val forced = forceImmediateNextFrame.getAndSet(false)
        val immediate = immediateReadbackMode || forced || !hasPrimedReadback
        val readPbo = selectReadPbo(
            currentPbo = currentPbo,
            prevPbo = prevPbo,
            hasPrimedReadback = hasPrimedReadback,
            immediate = immediate,
        )
        hasPrimedReadback = !immediateReadbackMode
        writeIndex = 1 - writeIndex

        glBindBuffer.invoke(arrayOf(DesktopGlContext.GL_PIXEL_PACK_BUFFER, readPbo))
        val mapped = glMapBufferRange!!.invokePointer(
            arrayOf<Any?>(DesktopGlContext.GL_PIXEL_PACK_BUFFER, 0L, byteSize, DesktopGlContext.GL_MAP_READ_BIT),
        )
        if (mapped == null) {
            glBindBuffer.invoke(arrayOf(DesktopGlContext.GL_PIXEL_PACK_BUFFER, 0))
            return false
        }
        try {
            val srcBuf = mapped.getByteBuffer(0L, byteSize).order(ByteOrder.nativeOrder())
            val dstBuf = cachedDstBuffer(dstNativePtr, byteSize)
            dstBuf.clear()
            dstBuf.put(srcBuf)
        } finally {
            glUnmapBuffer!!.invoke(arrayOf(DesktopGlContext.GL_PIXEL_PACK_BUFFER))
            glBindBuffer.invoke(arrayOf(DesktopGlContext.GL_PIXEL_PACK_BUFFER, 0))
        }
        return true
    }

    private fun cachedDstBuffer(dstNativePtr: Pointer, byteSize: Long): ByteBuffer {
        val addr = Pointer.nativeValue(dstNativePtr)
        val cached = dstBufCache[addr]
        if (cached != null && cached.first == byteSize) {
            return cached.second
        }
        if (dstBufCache.size >= 8) {
            dstBufCache.clear()
        }
        val buf = dstNativePtr.getByteBuffer(0L, byteSize).order(ByteOrder.nativeOrder())
        dstBufCache[addr] = byteSize to buf
        return buf
    }

    fun releaseTargets() {
        dstBufCache.clear()
        if (pboIds[0] != 0 || pboIds[1] != 0) {
            idScratch.setInt(0, pboIds[0])
            idScratch.setInt(4, pboIds[1])
            runCatching { glDeleteBuffers?.invoke(arrayOf(2, idScratch)) }
            pboIds[0] = 0
            pboIds[1] = 0
        }
        if (fboId != 0) {
            idScratch.setInt(0, fboId)
            runCatching { glDeleteFramebuffers?.invoke(arrayOf(1, idScratch)) }
            fboId = 0
        }
        if (texId != 0) {
            idScratch.setInt(0, texId)
            runCatching { glDeleteTextures?.invoke(arrayOf(1, idScratch)) }
            texId = 0
        }
        width = 0
        height = 0
        hasPrimedReadback = false
    }

    companion object {
        internal fun selectReadPbo(
            currentPbo: Int,
            prevPbo: Int,
            hasPrimedReadback: Boolean,
            immediate: Boolean,
        ): Int = if (immediate || !hasPrimedReadback) currentPbo else prevPbo
    }
}
