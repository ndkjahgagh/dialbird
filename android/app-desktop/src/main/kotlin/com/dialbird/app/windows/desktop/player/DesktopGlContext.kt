package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cross-OS offscreen OpenGL context + FBO + double-buffered PBO readback abstraction
 * for `libmpv`'s `MPV_RENDER_API_TYPE_OPENGL` pipeline:
 * - Windows: [Win32GlContext] (WGL message-only hidden HWND)
 * - Linux: [LinuxEglGlContext] (EGL surfaceless Mesa / offscreen pbuffer)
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

    /** Releases offscreen FBO/texture/PBO allocations while keeping the GL context alive for fast resume. */
    fun releaseTargets() {}

    fun renderAndCopyBgra(
        w: Int,
        h: Int,
        dstNativePtr: Pointer,
        renderIntoFbo: (fbo: Int) -> Boolean,
    ): Boolean

    companion object {
        const val GL_NO_ERROR = 0
        const val GL_OUT_OF_MEMORY = 0x0505
        const val GL_TEXTURE_2D = 0x0DE1
        const val GL_UNSIGNED_BYTE = 0x1401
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
        const val GL_PACK_ROW_LENGTH = 0x0D02
        const val GL_PACK_SKIP_ROWS = 0x0D03
        const val GL_PACK_SKIP_PIXELS = 0x0D04

        internal fun glCallingConvention(isWindows: Boolean = Platform.isWindows()): Int =
            if (isWindows) Function.ALT_CONVENTION else Function.C_CONVENTION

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

/** CPU-rendered GL followed by PBO readback is slower than the direct software output. */
internal fun isSoftwareRendererName(renderer: String): Boolean {
    val name = renderer.trim().lowercase()
    return "llvmpipe" in name || "softpipe" in name || "swrast" in name || "lavapipe" in name ||
        "swiftshader" in name || "software rasterizer" in name || "apple software renderer" in name ||
        "gdi generic" in name || "microsoft basic render driver" in name
}

internal fun isSoftwareGlRenderer(context: DesktopGlContext): Boolean {
    if (java.lang.Boolean.getBoolean("dialbird.mpv.allowSoftwareGlPbo")) return false
    val renderer = runCatching {
        val ptr = context.getProcAddress("glGetString") ?: return@runCatching null
        val getString = Function.getFunction(ptr, DesktopGlContext.glCallingConvention())
        getString.invokePointer(arrayOf<Any?>(0x1F01 /* GL_RENDERER */))?.getString(0L)
    }.getOrNull() ?: return false
    return isSoftwareRendererName(renderer)
}

/**
 * Low-level OpenGL function table used by [GlFboPboPipeline], enabling both native JNA bindings
 * (with platform-correct calling convention) and deterministic unit testing of GL error paths and
 * double-buffered PBO priming.
 */
internal interface GlPipelineBindings {
    val isComplete: Boolean
    fun getError(): Int
    fun genTextures(count: Int, outIds: Memory)
    fun deleteTextures(count: Int, ids: Memory)
    fun bindTexture(target: Int, texId: Int)
    fun texParameteri(target: Int, pname: Int, param: Int)
    fun texImage2D(target: Int, level: Int, internalFormat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: Pointer?)
    fun pixelStorei(pname: Int, param: Int)
    fun readPixels(x: Int, y: Int, width: Int, height: Int, format: Int, type: Int, pixels: Pointer?)
    fun genFramebuffers(count: Int, outIds: Memory)
    fun bindFramebuffer(target: Int, fboId: Int)
    fun framebufferTexture2D(target: Int, attachment: Int, texTarget: Int, texId: Int, level: Int)
    fun checkFramebufferStatus(target: Int): Int
    fun deleteFramebuffers(count: Int, ids: Memory)
    fun genBuffers(count: Int, outIds: Memory)
    fun deleteBuffers(count: Int, ids: Memory)
    fun bindBuffer(target: Int, bufferId: Int)
    fun bufferData(target: Int, size: Long, data: Pointer?, usage: Int)
    fun mapBufferRange(target: Int, offset: Long, length: Long, access: Int): Pointer?
    fun unmapBuffer(target: Int): Boolean
}

internal class JnaGlPipelineBindings(
    private val glLib: NativeLibrary,
    private val procResolver: (String) -> Pointer?,
    private val callConv: Int = DesktopGlContext.glCallingConvention(),
) : GlPipelineBindings {
    private fun resolveFn(name: String): Function? {
        val ptr = runCatching { procResolver(name) }.getOrNull()
        val addr = ptr?.let { Pointer.nativeValue(it) } ?: 0L
        if (addr > 3L || addr < -1L) {
            return Function.getFunction(ptr, callConv)
        }
        return runCatching { glLib.getFunction(name, callConv) }.getOrNull()
    }

    private val glGetErrorFn = resolveFn("glGetError")
    private val glGenTexturesFn = resolveFn("glGenTextures")
    private val glDeleteTexturesFn = resolveFn("glDeleteTextures")
    private val glBindTextureFn = resolveFn("glBindTexture")
    private val glTexParameteriFn = resolveFn("glTexParameteri")
    private val glTexImage2DFn = resolveFn("glTexImage2D")
    private val glPixelStoreiFn = resolveFn("glPixelStorei")
    private val glReadPixelsFn = resolveFn("glReadPixels")

    private val glGenFramebuffersFn = resolveFn("glGenFramebuffers")
    private val glBindFramebufferFn = resolveFn("glBindFramebuffer")
    private val glFramebufferTexture2DFn = resolveFn("glFramebufferTexture2D")
    private val glCheckFramebufferStatusFn = resolveFn("glCheckFramebufferStatus")
    private val glDeleteFramebuffersFn = resolveFn("glDeleteFramebuffers")

    private val glGenBuffersFn = resolveFn("glGenBuffers")
    private val glDeleteBuffersFn = resolveFn("glDeleteBuffers")
    private val glBindBufferFn = resolveFn("glBindBuffer")
    private val glBufferDataFn = resolveFn("glBufferData")
    private val glMapBufferRangeFn = resolveFn("glMapBufferRange")
    private val glUnmapBufferFn = resolveFn("glUnmapBuffer")

    override val isComplete: Boolean = listOf(
        glGetErrorFn, glGenTexturesFn, glDeleteTexturesFn, glBindTextureFn, glTexParameteriFn,
        glTexImage2DFn, glPixelStoreiFn, glReadPixelsFn, glGenFramebuffersFn, glBindFramebufferFn,
        glFramebufferTexture2DFn, glCheckFramebufferStatusFn, glDeleteFramebuffersFn,
        glGenBuffersFn, glDeleteBuffersFn, glBindBufferFn,
        glBufferDataFn, glMapBufferRangeFn, glUnmapBufferFn,
    ).all { it != null }

    // Pre-allocated per-instance JNA argument arrays (strictly single-threaded on the owning GL
    // render thread) to eliminate per-frame Object[] and GL-enum Integer boxing allocations.
    private val args0 = emptyArray<Any?>()
    private val args1 = arrayOfNulls<Any?>(1)
    private val args2 = arrayOfNulls<Any?>(2)
    private val args3 = arrayOfNulls<Any?>(3)
    private val args4 = arrayOfNulls<Any?>(4)
    private val args5 = arrayOfNulls<Any?>(5)
    private val args7 = arrayOfNulls<Any?>(7)
    private val args9 = arrayOfNulls<Any?>(9)

    override fun getError(): Int = glGetErrorFn?.invokeInt(args0) ?: DesktopGlContext.GL_NO_ERROR

    override fun genTextures(count: Int, outIds: Memory) {
        args2[0] = count
        args2[1] = outIds
        try {
            glGenTexturesFn!!.invoke(args2)
        } finally {
            args2[1] = null
        }
    }

    override fun deleteTextures(count: Int, ids: Memory) {
        val fn = glDeleteTexturesFn ?: return
        args2[0] = count
        args2[1] = ids
        try {
            fn.invoke(args2)
        } finally {
            args2[1] = null
        }
    }

    override fun bindTexture(target: Int, texId: Int) {
        args2[0] = boxGlEnum(target)
        args2[1] = texId
        glBindTextureFn!!.invoke(args2)
    }

    override fun texParameteri(target: Int, pname: Int, param: Int) {
        args3[0] = boxGlEnum(target)
        args3[1] = pname
        args3[2] = param
        glTexParameteriFn!!.invoke(args3)
    }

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
        args9[0] = boxGlEnum(target)
        args9[1] = level
        args9[2] = internalFormat
        args9[3] = width
        args9[4] = height
        args9[5] = border
        args9[6] = boxGlEnum(format)
        args9[7] = boxGlEnum(type)
        args9[8] = pixels
        try {
            glTexImage2DFn!!.invoke(args9)
        } finally {
            args9[8] = null
        }
    }

    override fun pixelStorei(pname: Int, param: Int) {
        args2[0] = boxGlEnum(pname)
        args2[1] = param
        glPixelStoreiFn!!.invoke(args2)
    }

    override fun readPixels(x: Int, y: Int, width: Int, height: Int, format: Int, type: Int, pixels: Pointer?) {
        args7[0] = x
        args7[1] = y
        args7[2] = width
        args7[3] = height
        args7[4] = boxGlEnum(format)
        args7[5] = boxGlEnum(type)
        args7[6] = pixels
        try {
            glReadPixelsFn!!.invoke(args7)
        } finally {
            args7[6] = null
        }
    }

    override fun genFramebuffers(count: Int, outIds: Memory) {
        args2[0] = count
        args2[1] = outIds
        try {
            glGenFramebuffersFn!!.invoke(args2)
        } finally {
            args2[1] = null
        }
    }

    override fun bindFramebuffer(target: Int, fboId: Int) {
        args2[0] = boxGlEnum(target)
        args2[1] = fboId
        glBindFramebufferFn!!.invoke(args2)
    }

    override fun framebufferTexture2D(target: Int, attachment: Int, texTarget: Int, texId: Int, level: Int) {
        args5[0] = boxGlEnum(target)
        args5[1] = attachment
        args5[2] = boxGlEnum(texTarget)
        args5[3] = texId
        args5[4] = level
        glFramebufferTexture2DFn!!.invoke(args5)
    }

    override fun checkFramebufferStatus(target: Int): Int {
        args1[0] = boxGlEnum(target)
        return glCheckFramebufferStatusFn!!.invokeInt(args1)
    }

    override fun deleteFramebuffers(count: Int, ids: Memory) {
        val fn = glDeleteFramebuffersFn ?: return
        args2[0] = count
        args2[1] = ids
        try {
            fn.invoke(args2)
        } finally {
            args2[1] = null
        }
    }

    override fun genBuffers(count: Int, outIds: Memory) {
        args2[0] = count
        args2[1] = outIds
        try {
            glGenBuffersFn!!.invoke(args2)
        } finally {
            args2[1] = null
        }
    }

    override fun deleteBuffers(count: Int, ids: Memory) {
        val fn = glDeleteBuffersFn ?: return
        args2[0] = count
        args2[1] = ids
        try {
            fn.invoke(args2)
        } finally {
            args2[1] = null
        }
    }

    override fun bindBuffer(target: Int, bufferId: Int) {
        args2[0] = boxGlEnum(target)
        args2[1] = bufferId
        glBindBufferFn!!.invoke(args2)
    }

    override fun bufferData(target: Int, size: Long, data: Pointer?, usage: Int) {
        args4[0] = boxGlEnum(target)
        args4[1] = pointerSized(size)
        args4[2] = data
        args4[3] = usage
        try {
            glBufferDataFn!!.invoke(args4)
        } finally {
            args4[2] = null
        }
    }

    override fun mapBufferRange(target: Int, offset: Long, length: Long, access: Int): Pointer? {
        args4[0] = boxGlEnum(target)
        args4[1] = pointerSized(offset)
        args4[2] = pointerSized(length)
        args4[3] = boxGlEnum(access)
        return glMapBufferRangeFn!!.invokePointer(args4)
    }

    private fun pointerSized(value: Long): Number =
        if (Native.POINTER_SIZE == 8) value else Math.toIntExact(value)

    override fun unmapBuffer(target: Int): Boolean {
        args1[0] = boxGlEnum(target)
        return glUnmapBufferFn!!.invokeInt(args1) and 0xff != 0
    }

    private companion object {
        val BOXED_GL_TEXTURE_2D: Any = DesktopGlContext.GL_TEXTURE_2D
        val BOXED_GL_UNSIGNED_BYTE: Any = DesktopGlContext.GL_UNSIGNED_BYTE
        val BOXED_GL_BGRA: Any = DesktopGlContext.GL_BGRA
        val BOXED_GL_FRAMEBUFFER: Any = DesktopGlContext.GL_FRAMEBUFFER
        val BOXED_GL_PIXEL_PACK_BUFFER: Any = DesktopGlContext.GL_PIXEL_PACK_BUFFER
        val BOXED_GL_MAP_READ_BIT: Any = DesktopGlContext.GL_MAP_READ_BIT
        val BOXED_GL_PACK_ALIGNMENT: Any = DesktopGlContext.GL_PACK_ALIGNMENT

        fun boxGlEnum(v: Int): Any = when (v) {
            DesktopGlContext.GL_FRAMEBUFFER -> BOXED_GL_FRAMEBUFFER
            DesktopGlContext.GL_PIXEL_PACK_BUFFER -> BOXED_GL_PIXEL_PACK_BUFFER
            DesktopGlContext.GL_PACK_ALIGNMENT -> BOXED_GL_PACK_ALIGNMENT
            DesktopGlContext.GL_BGRA -> BOXED_GL_BGRA
            DesktopGlContext.GL_UNSIGNED_BYTE -> BOXED_GL_UNSIGNED_BYTE
            DesktopGlContext.GL_MAP_READ_BIT -> BOXED_GL_MAP_READ_BIT
            DesktopGlContext.GL_TEXTURE_2D -> BOXED_GL_TEXTURE_2D
            else -> v
        }
    }
}

/**
 * Shared OpenGL FBO + double-buffered PBO readback pipeline used by [Win32GlContext],
 * [LinuxEglGlContext], and [MacOsCglGlContext]. Must only be invoked on the owning slot
 * render thread while the associated GL context is current.
 */
internal class GlFboPboPipeline internal constructor(
    private val gl: GlPipelineBindings,
    private val makeCurrentFn: () -> Boolean,
) {
    constructor(
        glLib: NativeLibrary,
        procResolver: (String) -> Pointer?,
        makeCurrentFn: () -> Boolean,
    ) : this(
        gl = JnaGlPipelineBindings(glLib, procResolver),
        makeCurrentFn = makeCurrentFn,
    )

    val isReady: Boolean = gl.isComplete

    private var fboId = 0
    private var texId = 0
    private val pboIds = IntArray(2)
    private var width = 0
    private var height = 0
    private var writeIndex = 0
    private var hasEmittedInitialFrame = false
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

    private fun drainGlErrors(): Int {
        var firstError = DesktopGlContext.GL_NO_ERROR
        for (i in 0 until MAX_GL_ERROR_DRAIN_ITERS) {
            val err = runCatching { gl.getError() }.getOrDefault(DesktopGlContext.GL_NO_ERROR)
            if (err == DesktopGlContext.GL_NO_ERROR) break
            if (firstError == DesktopGlContext.GL_NO_ERROR) {
                firstError = err
            }
        }
        return firstError
    }

    fun ensureSize(w: Int, h: Int): Boolean {
        if (!isReady || !makeCurrentFn()) return false
        return ensureSizeCurrent(w, h)
    }

    private fun ensureSizeCurrent(w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0) return false
        val byteSize = w.toLong() * h.toLong() * 4L
        if (byteSize <= 0L || byteSize > Int.MAX_VALUE.toLong()) return false
        if (w == width && h == height && fboId != 0) return true
        releaseTargets()

        // Clear any stale GL errors left by libmpv before validating our allocations.
        drainGlErrors()

        idScratch.clear()
        gl.genTextures(1, idScratch)
        texId = idScratch.getInt(0)
        if (texId == 0) {
            releaseTargets()
            return false
        }
        gl.bindTexture(DesktopGlContext.GL_TEXTURE_2D, texId)
        gl.texParameteri(DesktopGlContext.GL_TEXTURE_2D, DesktopGlContext.GL_TEXTURE_MIN_FILTER, DesktopGlContext.GL_LINEAR)
        gl.texParameteri(DesktopGlContext.GL_TEXTURE_2D, DesktopGlContext.GL_TEXTURE_MAG_FILTER, DesktopGlContext.GL_LINEAR)
        gl.texImage2D(
            DesktopGlContext.GL_TEXTURE_2D,
            0,
            DesktopGlContext.GL_RGBA8,
            w,
            h,
            0,
            DesktopGlContext.GL_BGRA,
            DesktopGlContext.GL_UNSIGNED_BYTE,
            null,
        )
        gl.bindTexture(DesktopGlContext.GL_TEXTURE_2D, 0)
        if (drainGlErrors() != DesktopGlContext.GL_NO_ERROR) {
            releaseTargets()
            return false
        }

        idScratch.clear()
        gl.genFramebuffers(1, idScratch)
        fboId = idScratch.getInt(0)
        if (fboId == 0) {
            releaseTargets()
            return false
        }
        gl.bindFramebuffer(DesktopGlContext.GL_FRAMEBUFFER, fboId)
        gl.framebufferTexture2D(
            DesktopGlContext.GL_FRAMEBUFFER,
            DesktopGlContext.GL_COLOR_ATTACHMENT0,
            DesktopGlContext.GL_TEXTURE_2D,
            texId,
            0,
        )
        val status = gl.checkFramebufferStatus(DesktopGlContext.GL_FRAMEBUFFER)
        gl.bindFramebuffer(DesktopGlContext.GL_FRAMEBUFFER, 0)
        if (status != DesktopGlContext.GL_FRAMEBUFFER_COMPLETE || drainGlErrors() != DesktopGlContext.GL_NO_ERROR) {
            releaseTargets()
            return false
        }

        idScratch.clear()
        gl.genBuffers(2, idScratch)
        pboIds[0] = idScratch.getInt(0)
        pboIds[1] = idScratch.getInt(4)
        if (pboIds[0] == 0 || pboIds[1] == 0) {
            releaseTargets()
            return false
        }
        for (pbo in pboIds) {
            gl.bindBuffer(DesktopGlContext.GL_PIXEL_PACK_BUFFER, pbo)
            gl.bufferData(DesktopGlContext.GL_PIXEL_PACK_BUFFER, byteSize, null, DesktopGlContext.GL_STREAM_READ)
            if (drainGlErrors() != DesktopGlContext.GL_NO_ERROR) {
                gl.bindBuffer(DesktopGlContext.GL_PIXEL_PACK_BUFFER, 0)
                releaseTargets()
                return false
            }
        }
        gl.bindBuffer(DesktopGlContext.GL_PIXEL_PACK_BUFFER, 0)

        width = w
        height = h
        writeIndex = 0
        hasEmittedInitialFrame = false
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
        if (!ensureSizeCurrent(w, h)) return false

        gl.bindFramebuffer(DesktopGlContext.GL_FRAMEBUFFER, fboId)
        try {
            if (!renderIntoFbo(fboId)) return false
        } finally {
            gl.bindFramebuffer(DesktopGlContext.GL_FRAMEBUFFER, 0)
        }

        val byteSize = w.toLong() * h.toLong() * 4L
        val currentPbo = pboIds[writeIndex]
        val prevPbo = pboIds[1 - writeIndex]

        // libmpv leaves framebuffer 0 bound after rendering. A surfaceless EGL context has no default framebuffer,
        // so reading without rebinding fails and shows black.
        gl.bindFramebuffer(DesktopGlContext.GL_FRAMEBUFFER, fboId)
        try {
            gl.pixelStorei(DesktopGlContext.GL_PACK_ALIGNMENT, 4)
            gl.pixelStorei(DesktopGlContext.GL_PACK_ROW_LENGTH, 0)
            gl.pixelStorei(DesktopGlContext.GL_PACK_SKIP_ROWS, 0)
            gl.pixelStorei(DesktopGlContext.GL_PACK_SKIP_PIXELS, 0)
            gl.bindBuffer(DesktopGlContext.GL_PIXEL_PACK_BUFFER, currentPbo)
            gl.readPixels(0, 0, w, h, DesktopGlContext.GL_BGRA, DesktopGlContext.GL_UNSIGNED_BYTE, null)
            if (drainGlErrors() != DesktopGlContext.GL_NO_ERROR) {
                forceImmediateNextFrame.set(true)
                return false
            }
        } finally {
            gl.bindFramebuffer(DesktopGlContext.GL_FRAMEBUFFER, 0)
            gl.bindBuffer(DesktopGlContext.GL_PIXEL_PACK_BUFFER, 0)
        }

        val forced = forceImmediateNextFrame.getAndSet(false)
        val immediate = immediateReadbackMode || forced
        val action = decideReadbackAction(
            hasEmittedInitialFrame = hasEmittedInitialFrame,
            hasPrimedReadback = hasPrimedReadback,
            immediate = immediate,
        )
        if (action == ReadbackAction.PRIME_ONLY_SKIP_READ) {
            hasPrimedReadback = true
            writeIndex = 1 - writeIndex
            return false
        }
        val readPbo = if (action == ReadbackAction.READ_CURRENT_IMMEDIATE) currentPbo else prevPbo
        if (!mapAndCopyPbo(readPbo, dstNativePtr, byteSize)) {
            // A failed map or corrupted unmap cannot consume an immediate flush.
            // Discard the queued previous stream frame, including on a same-size seek.
            forceImmediateNextFrame.set(true)
            return false
        }
        hasEmittedInitialFrame = true
        hasPrimedReadback = action == ReadbackAction.READ_PREV_ASYNC
        writeIndex = 1 - writeIndex
        return true
    }

    private fun mapAndCopyPbo(readPbo: Int, dstNativePtr: Pointer, byteSize: Long): Boolean {
        gl.bindBuffer(DesktopGlContext.GL_PIXEL_PACK_BUFFER, readPbo)
        try {
            val mapped = gl.mapBufferRange(
                DesktopGlContext.GL_PIXEL_PACK_BUFFER,
                0L,
                byteSize,
                DesktopGlContext.GL_MAP_READ_BIT,
            ) ?: return false
            var valid = false
            try {
                val srcBuf = mapped.getByteBuffer(0L, byteSize).order(ByteOrder.nativeOrder())
                val dstBuf = cachedDstBuffer(dstNativePtr, byteSize)
                dstBuf.clear()
                dstBuf.put(srcBuf)
            } finally {
                valid = gl.unmapBuffer(DesktopGlContext.GL_PIXEL_PACK_BUFFER)
            }
            return valid
        } finally {
            gl.bindBuffer(DesktopGlContext.GL_PIXEL_PACK_BUFFER, 0)
        }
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
            runCatching { gl.deleteBuffers(2, idScratch) }
            pboIds[0] = 0
            pboIds[1] = 0
        }
        if (fboId != 0) {
            idScratch.setInt(0, fboId)
            runCatching { gl.deleteFramebuffers(1, idScratch) }
            fboId = 0
        }
        if (texId != 0) {
            idScratch.setInt(0, texId)
            runCatching { gl.deleteTextures(1, idScratch) }
            texId = 0
        }
        width = 0
        height = 0
        hasEmittedInitialFrame = false
        hasPrimedReadback = false
    }

    companion object {
        private const val MAX_GL_ERROR_DRAIN_ITERS = 16

        internal enum class ReadbackAction {
            READ_CURRENT_IMMEDIATE,
            PRIME_ONLY_SKIP_READ,
            READ_PREV_ASYNC,
        }

        internal fun decideReadbackAction(
            hasEmittedInitialFrame: Boolean,
            hasPrimedReadback: Boolean,
            immediate: Boolean,
        ): ReadbackAction = when {
            immediate || !hasEmittedInitialFrame -> ReadbackAction.READ_CURRENT_IMMEDIATE
            !hasPrimedReadback -> ReadbackAction.PRIME_ONLY_SKIP_READ
            else -> ReadbackAction.READ_PREV_ASYNC
        }
    }
}
