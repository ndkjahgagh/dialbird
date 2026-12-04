package com.dialbird.windows.spike.mpv

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HDC
import com.sun.jna.platform.win32.WinDef.HGLRC
import com.sun.jna.platform.win32.WinDef.HMODULE
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.win32.W32APIOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder

object GlConstants {
    const val GL_TEXTURE_2D = 0x0DE1
    const val GL_RGBA = 0x1908
    const val GL_BGRA = 0x80E1
    const val GL_UNSIGNED_BYTE = 0x1401
    const val GL_RGBA8 = 0x8058
    const val GL_LINEAR = 0x2601
    const val GL_CLAMP_TO_EDGE = 0x812F
    const val GL_TEXTURE_MIN_FILTER = 0x2801
    const val GL_TEXTURE_MAG_FILTER = 0x2800
    const val GL_TEXTURE_WRAP_S = 0x2802
    const val GL_TEXTURE_WRAP_T = 0x2803
    const val GL_FRAMEBUFFER = 0x8D40
    const val GL_COLOR_ATTACHMENT0 = 0x8CE0
    const val GL_FRAMEBUFFER_COMPLETE = 0x8CD5
    const val GL_PIXEL_PACK_BUFFER = 0x88EB
    const val GL_STREAM_READ = 0x88E1
    const val GL_READ_ONLY = 0x88B8
    const val GL_VENDOR = 0x1F00
    const val GL_RENDERER = 0x1F01
    const val GL_VERSION = 0x1F02
    const val GL_SYNC_GPU_COMMANDS_COMPLETE = 0x9117
    const val GL_SYNC_FLUSH_COMMANDS_BIT = 0x00000001
    const val GL_TIMEOUT_IGNORED = -1L

    const val PFD_DRAW_TO_WINDOW = 0x00000004
    const val PFD_SUPPORT_OPENGL = 0x00000020
    const val PFD_DOUBLEBUFFER = 0x00000001
    const val PFD_TYPE_RGBA = 0.toByte()
    const val PFD_MAIN_PLANE = 0.toByte()
}

@Structure.FieldOrder(
    "nSize", "nVersion", "dwFlags", "iPixelType", "cColorBits",
    "cRedBits", "cRedShift", "cGreenBits", "cGreenShift", "cBlueBits", "cBlueShift",
    "cAlphaBits", "cAlphaShift", "cAccumBits", "cAccumRedBits", "cAccumGreenBits",
    "cAccumBlueBits", "cAccumAlphaBits", "cDepthBits", "cStencilBits", "cAuxBuffers",
    "iLayerType", "bReserved", "dwLayerMask", "dwVisibleMask", "dwDamageMask"
)
class PixelFormatDescriptor : Structure() {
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

interface Gdi32Gl : Library {
    fun ChoosePixelFormat(hdc: HDC, ppfd: PixelFormatDescriptor): Int
    fun SetPixelFormat(hdc: HDC, format: Int, ppfd: PixelFormatDescriptor): Boolean

    companion object {
        val INSTANCE: Gdi32Gl = Native.load("gdi32", Gdi32Gl::class.java, W32APIOptions.DEFAULT_OPTIONS)
    }
}

interface Kernel32Extra : Library {
    fun GetProcAddress(hModule: HMODULE, procName: String): Pointer?

    companion object {
        val INSTANCE: Kernel32Extra = Native.load("kernel32", Kernel32Extra::class.java)
    }
}

interface OpenGl32 : Library {
    fun wglCreateContext(hdc: HDC): HGLRC?
    fun wglDeleteContext(hglrc: HGLRC): Boolean
    fun wglMakeCurrent(hdc: HDC?, hglrc: HGLRC?): Boolean
    fun wglGetCurrentContext(): HGLRC?
    fun wglGetCurrentDC(): HDC?
    fun wglShareLists(hglrc1: HGLRC, hglrc2: HGLRC): Boolean
    fun wglGetProcAddress(name: String): Pointer?

    fun glGetError(): Int
    fun glGetString(name: Int): Pointer?
    fun glViewport(x: Int, y: Int, width: Int, height: Int)
    fun glClearColor(r: Float, g: Float, b: Float, a: Float)
    fun glClear(mask: Int)
    fun glFlush()
    fun glFinish()
    fun glGenTextures(n: Int, textures: IntArray)
    fun glDeleteTextures(n: Int, textures: IntArray)
    fun glBindTexture(target: Int, texture: Int)
    fun glTexParameteri(target: Int, pname: Int, param: Int)
    fun glTexImage2D(
        target: Int, level: Int, internalFormat: Int,
        width: Int, height: Int, border: Int,
        format: Int, type: Int, pixels: Pointer?
    )
    fun glReadPixels(x: Int, y: Int, width: Int, height: Int, format: Int, type: Int, pixels: Pointer?)

    companion object {
        val INSTANCE: OpenGl32 = Native.load("opengl32", OpenGl32::class.java)
    }
}

/**
 * Resolved OpenGL 3.0+ extension entrypoints obtained while a WGL context is current.
 */
class GlExtProcs(private val resolve: (String) -> Pointer?) {
    private fun fn(name: String): Function {
        val ptr = resolve(name) ?: error("Failed to resolve GL proc: $name")
        return Function.getFunction(ptr)
    }

    private val glGenFramebuffersFn = fn("glGenFramebuffers")
    private val glDeleteFramebuffersFn = fn("glDeleteFramebuffers")
    private val glBindFramebufferFn = fn("glBindFramebuffer")
    private val glFramebufferTexture2DFn = fn("glFramebufferTexture2D")
    private val glCheckFramebufferStatusFn = fn("glCheckFramebufferStatus")
    private val glGenBuffersFn = fn("glGenBuffers")
    private val glDeleteBuffersFn = fn("glDeleteBuffers")
    private val glBindBufferFn = fn("glBindBuffer")
    private val glBufferDataFn = fn("glBufferData")
    private val glMapBufferFn = fn("glMapBuffer")
    private val glUnmapBufferFn = fn("glUnmapBuffer")
    private val glFenceSyncFn = fn("glFenceSync")
    private val glClientWaitSyncFn = fn("glClientWaitSync")
    private val glDeleteSyncFn = fn("glDeleteSync")

    fun glGenFramebuffer(): Int {
        val arr = IntArray(1)
        glGenFramebuffersFn.invokeVoid(arrayOf(1, arr))
        return arr[0]
    }

    fun glDeleteFramebuffer(id: Int) {
        if (id != 0) glDeleteFramebuffersFn.invokeVoid(arrayOf(1, intArrayOf(id)))
    }

    fun glBindFramebuffer(target: Int, fbo: Int) {
        glBindFramebufferFn.invokeVoid(arrayOf(target, fbo))
    }

    fun glFramebufferTexture2D(target: Int, attachment: Int, textarget: Int, texture: Int, level: Int) {
        glFramebufferTexture2DFn.invokeVoid(arrayOf(target, attachment, textarget, texture, level))
    }

    fun glCheckFramebufferStatus(target: Int): Int =
        glCheckFramebufferStatusFn.invokeInt(arrayOf(target))

    fun glGenBuffer(): Int {
        val arr = IntArray(1)
        glGenBuffersFn.invokeVoid(arrayOf(1, arr))
        return arr[0]
    }

    fun glDeleteBuffer(id: Int) {
        if (id != 0) glDeleteBuffersFn.invokeVoid(arrayOf(1, intArrayOf(id)))
    }

    fun glBindBuffer(target: Int, buffer: Int) {
        glBindBufferFn.invokeVoid(arrayOf(target, buffer))
    }

    fun glBufferData(target: Int, size: Long, data: Pointer?, usage: Int) {
        glBufferDataFn.invokeVoid(arrayOf(target, size, data, usage))
    }

    fun glMapBuffer(target: Int, access: Int): Pointer? =
        glMapBufferFn.invokePointer(arrayOf(target, access))

    fun glUnmapBuffer(target: Int): Boolean =
        glUnmapBufferFn.invokeInt(arrayOf(target)) != 0

    fun glFenceSync(): Pointer? =
        glFenceSyncFn.invokePointer(arrayOf(GlConstants.GL_SYNC_GPU_COMMANDS_COMPLETE, 0))

    fun glClientWaitSync(sync: Pointer, timeoutNs: Long) {
        glClientWaitSyncFn.invokeInt(arrayOf(sync, GlConstants.GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs))
    }

    fun glDeleteSync(sync: Pointer) {
        glDeleteSyncFn.invokeVoid(arrayOf(sync))
    }
}

class OffscreenWglContext private constructor(
    val hwnd: HWND,
    val hdc: HDC,
    val hglrc: HGLRC,
    val glModule: HMODULE
) {
    fun makeCurrent(): Boolean = OpenGl32.INSTANCE.wglMakeCurrent(hdc, hglrc)

    fun clearCurrent() {
        OpenGl32.INSTANCE.wglMakeCurrent(null, null)
    }

    fun resolveGlProc(name: String): Pointer? {
        val p = OpenGl32.INSTANCE.wglGetProcAddress(name)
        val addr = Pointer.nativeValue(p)
        // wglGetProcAddress returns 0, 1, 2, 3, or -1 for invalid / GL 1.1 core functions
        if (addr != 0L && addr != 1L && addr != 2L && addr != 3L && addr != -1L) {
            return p
        }
        return Kernel32Extra.INSTANCE.GetProcAddress(glModule, name)
    }

    fun rendererString(): String {
        val p = OpenGl32.INSTANCE.glGetString(GlConstants.GL_RENDERER)
        return p?.getString(0, "ASCII") ?: "unknown"
    }

    fun dispose() {
        runCatching {
            if (OpenGl32.INSTANCE.wglGetCurrentContext() == hglrc) {
                OpenGl32.INSTANCE.wglMakeCurrent(null, null)
            }
            OpenGl32.INSTANCE.wglDeleteContext(hglrc)
            User32.INSTANCE.ReleaseDC(hwnd, hdc)
            User32.INSTANCE.DestroyWindow(hwnd)
        }
    }

    companion object {
        private var windowCounter = 0

        fun create(shareWith: HGLRC? = null): OffscreenWglContext {
            val glModule = Kernel32.INSTANCE.GetModuleHandle("opengl32.dll")
                ?: error("opengl32.dll module handle unavailable")

            val hInstance = Kernel32.INSTANCE.GetModuleHandle(null)
            val hwnd = User32.INSTANCE.CreateWindowEx(
                0,
                "STATIC",
                "DialbirdOffscreenGL_${++windowCounter}",
                0,
                0, 0, 64, 64,
                null, null, hInstance, null
            ) ?: error("CreateWindowEx failed for offscreen WGL context")

            val hdc = User32.INSTANCE.GetDC(hwnd)
                ?: run {
                    User32.INSTANCE.DestroyWindow(hwnd)
                    error("GetDC failed for offscreen WGL context")
                }

            val pfd = PixelFormatDescriptor().apply {
                dwFlags = GlConstants.PFD_DRAW_TO_WINDOW or GlConstants.PFD_SUPPORT_OPENGL or GlConstants.PFD_DOUBLEBUFFER
                iPixelType = GlConstants.PFD_TYPE_RGBA
                cColorBits = 32
                cAlphaBits = 8
                cDepthBits = 0
                cStencilBits = 0
                iLayerType = GlConstants.PFD_MAIN_PLANE
            }

            val pf = Gdi32Gl.INSTANCE.ChoosePixelFormat(hdc, pfd)
            if (pf == 0 || !Gdi32Gl.INSTANCE.SetPixelFormat(hdc, pf, pfd)) {
                User32.INSTANCE.ReleaseDC(hwnd, hdc)
                User32.INSTANCE.DestroyWindow(hwnd)
                error("ChoosePixelFormat/SetPixelFormat failed")
            }

            val hglrc = OpenGl32.INSTANCE.wglCreateContext(hdc)
                ?: run {
                    User32.INSTANCE.ReleaseDC(hwnd, hdc)
                    User32.INSTANCE.DestroyWindow(hwnd)
                    error("wglCreateContext failed")
                }

            if (shareWith != null) {
                val ok = OpenGl32.INSTANCE.wglShareLists(shareWith, hglrc)
                if (!ok) {
                    OpenGl32.INSTANCE.wglDeleteContext(hglrc)
                    User32.INSTANCE.ReleaseDC(hwnd, hdc)
                    User32.INSTANCE.DestroyWindow(hwnd)
                    error("wglShareLists failed (err=${Kernel32.INSTANCE.GetLastError()})")
                }
            }

            return OffscreenWglContext(hwnd, hdc, hglrc, glModule)
        }
    }
}
