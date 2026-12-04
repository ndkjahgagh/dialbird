package com.dialbird.app.windows.desktop.player

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

internal object Win32GlContext {
    private const val WS_OVERLAPPEDWINDOW = 0x00CF0000
    private const val PFD_DRAW_TO_WINDOW = 0x00000004
    private const val PFD_SUPPORT_OPENGL = 0x00000020
    private const val PFD_DOUBLEBUFFER = 0x00000001
    private const val PFD_TYPE_RGBA = 0

    // OpenGL constants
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

    @Structure.FieldOrder(
        "nSize", "nVersion", "dwFlags", "iPixelType", "cColorBits", "cRedBits", "cRedShift",
        "cGreenBits", "cGreenShift", "cBlueBits", "cBlueShift", "cAlphaBits", "cAlphaShift",
        "cAccumBits", "cAccumRedBits", "cAccumGreenBits", "cAccumBlueBits", "cAccumAlphaBits",
        "cDepthBits", "cStencilBits", "cAuxBuffers", "iLayerType", "bReserved", "dwLayerMask",
        "dwVisibleMask", "dwDamageMask",
    )
    class PIXELFORMATDESCRIPTOR : Structure() {
        @JvmField var nSize: Short = 40
        @JvmField var nVersion: Short = 1
        @JvmField var dwFlags: Int = 0
        @JvmField var iPixelType: Byte = 0
        @JvmField var cColorBits: Byte = 0
        @JvmField var cRedBits: Byte = 0
        @JvmField var cRedShift: Byte = 0
        @JvmField var cGreenBits: Byte = 0
        @JvmField var cGreenShift: Byte = 0
        @JvmField var cBlueBits: Byte = 0
        @JvmField var cBlueShift: Byte = 0
        @JvmField var cAlphaBits: Byte = 0
        @JvmField var cAlphaShift: Byte = 0
        @JvmField var cAccumBits: Byte = 0
        @JvmField var cAccumRedBits: Byte = 0
        @JvmField var cAccumGreenBits: Byte = 0
        @JvmField var cAccumBlueBits: Byte = 0
        @JvmField var cAccumAlphaBits: Byte = 0
        @JvmField var cDepthBits: Byte = 0
        @JvmField var cStencilBits: Byte = 0
        @JvmField var cAuxBuffers: Byte = 0
        @JvmField var iLayerType: Byte = 0
        @JvmField var bReserved: Byte = 0
        @JvmField var dwLayerMask: Int = 0
        @JvmField var dwVisibleMask: Int = 0
        @JvmField var dwDamageMask: Int = 0
    }

    internal interface WndProcCallback : Callback {
        fun invoke(hwnd: Pointer?, uMsg: Int, wParam: Pointer?, lParam: Pointer?): Pointer?
    }

    @Structure.FieldOrder(
        "cbSize", "style", "lpfnWndProc", "cbClsExtra", "cbWndExtra",
        "hInstance", "hIcon", "hCursor", "hbrBackground", "lpszMenuName", "lpszClassName", "hIconSm",
    )
    class WNDCLASSEXW : Structure() {
        @JvmField var cbSize: Int = 0
        @JvmField var style: Int = 0x0020 // CS_OWNDC
        @JvmField var lpfnWndProc: WndProcCallback? = null
        @JvmField var cbClsExtra: Int = 0
        @JvmField var cbWndExtra: Int = 0
        @JvmField var hInstance: Pointer? = null
        @JvmField var hIcon: Pointer? = null
        @JvmField var hCursor: Pointer? = null
        @JvmField var hbrBackground: Pointer? = null
        @JvmField var lpszMenuName: WString? = null
        @JvmField var lpszClassName: WString? = null
        @JvmField var hIconSm: Pointer? = null
    }

    private interface User32Gl : StdCallLibrary {
        fun RegisterClassExW(lpwcx: WNDCLASSEXW): Short
        fun CreateWindowExW(
            dwExStyle: Int,
            lpClassName: WString,
            lpWindowName: WString,
            dwStyle: Int,
            x: Int,
            y: Int,
            nWidth: Int,
            nHeight: Int,
            hWndParent: Pointer?,
            hMenu: Pointer?,
            hInstance: Pointer?,
            lpParam: Pointer?,
        ): Pointer?
        fun DefWindowProcW(hWnd: Pointer?, Msg: Int, wParam: Pointer?, lParam: Pointer?): Pointer?
        fun DestroyWindow(hWnd: Pointer?): Boolean
        fun GetDC(hWnd: Pointer?): Pointer?
        fun ReleaseDC(hWnd: Pointer?, hDC: Pointer?): Int

        companion object {
            val INSTANCE: User32Gl by lazy { Native.load("user32", User32Gl::class.java, W32APIOptions.UNICODE_OPTIONS) }
        }
    }

    private interface Gdi32Gl : StdCallLibrary {
        fun ChoosePixelFormat(hdc: Pointer, ppfd: PIXELFORMATDESCRIPTOR): Int
        fun SetPixelFormat(hdc: Pointer, format: Int, ppfd: PIXELFORMATDESCRIPTOR): Boolean

        companion object {
            val INSTANCE: Gdi32Gl by lazy { Native.load("gdi32", Gdi32Gl::class.java) }
        }
    }

    private interface OpenGl32 : StdCallLibrary {
        fun wglCreateContext(hdc: Pointer): Pointer?
        fun wglDeleteContext(hglrc: Pointer): Boolean
        fun wglMakeCurrent(hdc: Pointer?, hglrc: Pointer?): Boolean
        fun wglGetProcAddress(name: String): Pointer?
        fun wglShareLists(hglrc1: Pointer, hglrc2: Pointer): Boolean
        fun glGenTextures(n: Int, textures: IntByReference)
        fun glDeleteTextures(n: Int, textures: IntByReference)
        fun glBindTexture(target: Int, texture: Int)
        fun glTexParameteri(target: Int, pname: Int, param: Int)
        fun glTexImage2D(target: Int, level: Int, internalformat: Int, width: Int, height: Int, border: Int, format: Int, type: Int, pixels: Pointer?)
        fun glPixelStorei(pname: Int, param: Int)
        fun glReadPixels(x: Int, y: Int, width: Int, height: Int, format: Int, type: Int, pixels: Pointer?)
        fun glFinish()
        fun glFlush()

        companion object {
            val INSTANCE: OpenGl32 by lazy { Native.load("opengl32", OpenGl32::class.java) }
        }
    }

    private interface GlGenFramebuffersFn : StdCallLibrary {
        fun invoke(n: Int, ids: Pointer)
    }

    private interface GlBindFramebufferFn : StdCallLibrary {
        fun invoke(target: Int, framebuffer: Int)
    }

    private interface GlFramebufferTexture2DFn : StdCallLibrary {
        fun invoke(target: Int, attachment: Int, textarget: Int, texture: Int, level: Int)
    }

    private interface GlCheckFramebufferStatusFn : StdCallLibrary {
        fun invoke(target: Int): Int
    }

    private interface GlDeleteFramebuffersFn : StdCallLibrary {
        fun invoke(n: Int, ids: Pointer)
    }

    private interface GlGenBuffersFn : StdCallLibrary {
        fun invoke(n: Int, ids: Pointer)
    }

    private interface GlDeleteBuffersFn : StdCallLibrary {
        fun invoke(n: Int, ids: Pointer)
    }

    private interface GlBindBufferFn : StdCallLibrary {
        fun invoke(target: Int, buffer: Int)
    }

    private interface GlBufferDataFn : StdCallLibrary {
        fun invoke(target: Int, size: Long, data: Pointer?, usage: Int)
    }

    private interface GlMapBufferRangeFn : StdCallLibrary {
        fun invoke(target: Int, offset: Long, length: Long, access: Int): Pointer?
    }

    private interface GlUnmapBufferFn : StdCallLibrary {
        fun invoke(target: Int): Boolean
    }

    internal class DynGl(private val openGlLib: NativeLibrary) {
        private fun resolveProc(name: String): com.sun.jna.Function? {
            val ptr = OpenGl32.INSTANCE.wglGetProcAddress(name)
            val addr = ptr?.let { Pointer.nativeValue(it) } ?: 0L
            // WGL returns 0, 1, 2, 3, or -1 for invalid/core-1.1 functions.
            if (addr > 3L || addr < -1L) {
                return com.sun.jna.Function.getFunction(ptr)
            }
            return runCatching { openGlLib.getFunction(name) }.getOrNull()
        }

        val glGenFramebuffers = resolveProc("glGenFramebuffers")
        val glBindFramebuffer = resolveProc("glBindFramebuffer")
        val glFramebufferTexture2D = resolveProc("glFramebufferTexture2D")
        val glCheckFramebufferStatus = resolveProc("glCheckFramebufferStatus")
        val glDeleteFramebuffers = resolveProc("glDeleteFramebuffers")
        val glGenBuffers = resolveProc("glGenBuffers")
        val glDeleteBuffers = resolveProc("glDeleteBuffers")
        val glBindBuffer = resolveProc("glBindBuffer")
        val glBufferData = resolveProc("glBufferData")
        val glMapBufferRange = resolveProc("glMapBufferRange")
        val glUnmapBuffer = resolveProc("glUnmapBuffer")

        val isReady: Boolean = listOf(
            glGenFramebuffers, glBindFramebuffer, glFramebufferTexture2D,
            glCheckFramebufferStatus, glGenBuffers, glBindBuffer, glBufferData,
            glMapBufferRange, glUnmapBuffer,
        ).all { it != null }
    }

    private val classRegistered = AtomicBoolean(false)
    private const val WINDOW_CLASS = "DialbirdHiddenWglSurfaceClass"
    private val defWndProc = object : WndProcCallback {
        override fun invoke(hwnd: Pointer?, uMsg: Int, wParam: Pointer?, lParam: Pointer?): Pointer? =
            User32Gl.INSTANCE.DefWindowProcW(hwnd, uMsg, wParam, lParam)
    }

    /**
     * Offscreen WGL context + FBO + double-buffered PBO pipeline (`Approach A2 GL_PBO`).
     * Runs strictly on the owning slot render thread (`wglMakeCurrent` thread affinity).
     */
    class OffscreenPboSurface internal constructor(
        private val hwnd: Pointer,
        private val hdc: Pointer,
        val hglrc: Pointer,
        private val dyn: DynGl,
    ) : AutoCloseable {
        private val opengl32 = OpenGl32.INSTANCE
        private var fboId = 0
        private var texId = 0
        private val pboIds = IntArray(2)
        private var width = 0
        private var height = 0
        private var writeIndex = 0
        private var hasPrimedReadback = false

        fun makeCurrent(): Boolean = opengl32.wglMakeCurrent(hdc, hglrc)

        fun getProcAddress(name: String): Pointer? {
            val wgl = opengl32.wglGetProcAddress(name)
            val addr = wgl?.let { Pointer.nativeValue(it) } ?: 0L
            if (addr > 3L || addr < -1L) return wgl
            return runCatching { NativeLibrary.getInstance("opengl32").getGlobalVariableAddress(name) }.getOrNull()
                ?: runCatching { NativeLibrary.getInstance("opengl32").getFunction(name) }.getOrNull()
        }

        fun ensureSize(w: Int, h: Int): Boolean {
            if (w <= 0 || h <= 0) return false
            if (w == width && h == height && fboId != 0) return true
            releaseTargets()

            val texRef = IntByReference()
            opengl32.glGenTextures(1, texRef)
            texId = texRef.value
            opengl32.glBindTexture(GL_TEXTURE_2D, texId)
            opengl32.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            opengl32.glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            opengl32.glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_BGRA, GL_UNSIGNED_BYTE, null)
            opengl32.glBindTexture(GL_TEXTURE_2D, 0)

            val fboMem = Memory(4)
            dyn.glGenFramebuffers!!.invoke(arrayOf(1, fboMem))
            fboId = fboMem.getInt(0)
            dyn.glBindFramebuffer!!.invoke(arrayOf(GL_FRAMEBUFFER, fboId))
            dyn.glFramebufferTexture2D!!.invoke(arrayOf(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texId, 0))
            val status = dyn.glCheckFramebufferStatus!!.invokeInt(arrayOf(GL_FRAMEBUFFER))
            dyn.glBindFramebuffer.invoke(arrayOf(GL_FRAMEBUFFER, 0))
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                releaseTargets()
                return false
            }

            val pbosMem = Memory(8)
            dyn.glGenBuffers!!.invoke(arrayOf(2, pbosMem))
            pboIds[0] = pbosMem.getInt(0)
            pboIds[1] = pbosMem.getInt(4)
            val byteSize = w.toLong() * h.toLong() * 4L
            for (pbo in pboIds) {
                dyn.glBindBuffer!!.invoke(arrayOf(GL_PIXEL_PACK_BUFFER, pbo))
                dyn.glBufferData!!.invoke(arrayOf<Any?>(GL_PIXEL_PACK_BUFFER, byteSize, null, GL_STREAM_READ))
            }
            dyn.glBindBuffer!!.invoke(arrayOf(GL_PIXEL_PACK_BUFFER, 0))

            width = w
            height = h
            writeIndex = 0
            hasPrimedReadback = false
            return true
        }

        /**
         * Renders into [fboId], initiates async DMA into `pboIds[writeIndex]`, and copies the
         * ready PBO pixels directly into [dstNativePtr] (`BGRA_8888`, zero Java array allocation).
         */
        fun renderAndCopyBgra(
            w: Int,
            h: Int,
            dstNativePtr: Pointer,
            renderIntoFbo: (fbo: Int) -> Boolean,
        ): Boolean {
            if (!makeCurrent()) return false
            if (!ensureSize(w, h)) return false

            dyn.glBindFramebuffer!!.invoke(arrayOf(GL_FRAMEBUFFER, fboId))
            val rendered = renderIntoFbo(fboId)
            if (!rendered) {
                dyn.glBindFramebuffer.invoke(arrayOf(GL_FRAMEBUFFER, 0))
                return false
            }

            val byteSize = w.toLong() * h.toLong() * 4L
            val currentPbo = pboIds[writeIndex]
            val prevPbo = pboIds[1 - writeIndex]

            opengl32.glPixelStorei(GL_PACK_ALIGNMENT, 4)
            dyn.glBindBuffer!!.invoke(arrayOf(GL_PIXEL_PACK_BUFFER, currentPbo))
            opengl32.glReadPixels(0, 0, w, h, GL_BGRA, GL_UNSIGNED_BYTE, null)
            dyn.glBindFramebuffer.invoke(arrayOf(GL_FRAMEBUFFER, 0))

            // On the very first frame after resize, read back immediately so frame 0 renders instantly.
            val readPbo = if (hasPrimedReadback) prevPbo else currentPbo
            hasPrimedReadback = true
            writeIndex = 1 - writeIndex

            dyn.glBindBuffer.invoke(arrayOf(GL_PIXEL_PACK_BUFFER, readPbo))
            val mapped = dyn.glMapBufferRange!!.invokePointer(arrayOf<Any?>(GL_PIXEL_PACK_BUFFER, 0L, byteSize, GL_MAP_READ_BIT))
            if (mapped == null) {
                dyn.glBindBuffer.invoke(arrayOf(GL_PIXEL_PACK_BUFFER, 0))
                return false
            }
            try {
                val srcBuf = mapped.getByteBuffer(0L, byteSize).order(ByteOrder.nativeOrder())
                val dstBuf = dstNativePtr.getByteBuffer(0L, byteSize).order(ByteOrder.nativeOrder())
                dstBuf.clear()
                dstBuf.put(srcBuf)
            } finally {
                dyn.glUnmapBuffer!!.invoke(arrayOf(GL_PIXEL_PACK_BUFFER))
                dyn.glBindBuffer.invoke(arrayOf(GL_PIXEL_PACK_BUFFER, 0))
            }
            return true
        }

        private fun releaseTargets() {
            if (pboIds[0] != 0 || pboIds[1] != 0) {
                val m = Memory(8)
                m.setInt(0, pboIds[0])
                m.setInt(4, pboIds[1])
                runCatching { dyn.glDeleteBuffers?.invoke(arrayOf(2, m)) }
                pboIds[0] = 0
                pboIds[1] = 0
            }
            if (fboId != 0) {
                val m = Memory(4)
                m.setInt(0, fboId)
                runCatching { dyn.glDeleteFramebuffers?.invoke(arrayOf(1, m)) }
                fboId = 0
            }
            if (texId != 0) {
                runCatching { opengl32.glDeleteTextures(1, IntByReference(texId)) }
                texId = 0
            }
            width = 0
            height = 0
            hasPrimedReadback = false
        }

        override fun close() {
            runCatching {
                makeCurrent()
                releaseTargets()
                opengl32.wglMakeCurrent(null, null)
                opengl32.wglDeleteContext(hglrc)
            }
            runCatching { User32Gl.INSTANCE.ReleaseDC(hwnd, hdc) }
            runCatching { User32Gl.INSTANCE.DestroyWindow(hwnd) }
        }
    }

    fun createOffscreenPboSurface(sharedContext: Pointer? = null): OffscreenPboSurface? {
        if (!Platform.isWindows()) return null
        return runCatching {
            val user32 = User32Gl.INSTANCE
            val gdi32 = Gdi32Gl.INSTANCE
            val opengl32 = OpenGl32.INSTANCE
            if (classRegistered.compareAndSet(false, true)) {
                val wc = WNDCLASSEXW().apply {
                    cbSize = size()
                    lpfnWndProc = defWndProc
                    lpszClassName = WString(WINDOW_CLASS)
                }
                user32.RegisterClassExW(wc)
            }
            val hwnd = user32.CreateWindowExW(
                0,
                WString(WINDOW_CLASS),
                WString("DialbirdOffscreenGL"),
                WS_OVERLAPPEDWINDOW,
                0, 0, 16, 16,
                null, null, null, null,
            ) ?: return null
            val hdc = user32.GetDC(hwnd) ?: run {
                user32.DestroyWindow(hwnd)
                return null
            }
            val pfd = PIXELFORMATDESCRIPTOR().apply {
                nSize = 40
                nVersion = 1
                dwFlags = PFD_DRAW_TO_WINDOW or PFD_SUPPORT_OPENGL or PFD_DOUBLEBUFFER
                iPixelType = PFD_TYPE_RGBA.toByte()
                cColorBits = 32
                cAlphaBits = 8
            }
            val fmt = gdi32.ChoosePixelFormat(hdc, pfd)
            if (fmt == 0 || !gdi32.SetPixelFormat(hdc, fmt, pfd)) {
                user32.ReleaseDC(hwnd, hdc)
                user32.DestroyWindow(hwnd)
                return null
            }
            val hglrc = opengl32.wglCreateContext(hdc) ?: run {
                user32.ReleaseDC(hwnd, hdc)
                user32.DestroyWindow(hwnd)
                return null
            }
            if (sharedContext != null) {
                opengl32.wglShareLists(sharedContext, hglrc)
            }
            if (!opengl32.wglMakeCurrent(hdc, hglrc)) {
                opengl32.wglDeleteContext(hglrc)
                user32.ReleaseDC(hwnd, hdc)
                user32.DestroyWindow(hwnd)
                return null
            }
            val dyn = DynGl(NativeLibrary.getInstance("opengl32"))
            if (!dyn.isReady) {
                opengl32.wglMakeCurrent(null, null)
                opengl32.wglDeleteContext(hglrc)
                user32.ReleaseDC(hwnd, hdc)
                user32.DestroyWindow(hwnd)
                return null
            }
            OffscreenPboSurface(hwnd, hdc, hglrc, dyn)
        }.getOrNull()
    }
}
