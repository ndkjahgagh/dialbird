package com.dialbird.app.windows.desktop.player

import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.awt.Component
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

internal object Win32GlContext {
    internal const val WS_POPUP = Int.MIN_VALUE // 0x80000000
    internal const val WM_CLOSE = 0x0010
    internal const val HWND_MESSAGE_VALUE = -3L
    internal val HWND_MESSAGE: Pointer = Pointer.createConstant(HWND_MESSAGE_VALUE)

    private const val PFD_DRAW_TO_WINDOW = 0x00000004
    private const val PFD_SUPPORT_OPENGL = 0x00000020
    private const val PFD_DOUBLEBUFFER = 0x00000001
    private const val PFD_TYPE_RGBA = 0
    private val log: Logger = Logger.getLogger("com.dialbird.app.gl.win32")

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

    internal interface WndProcCallback : StdCallLibrary.StdCallCallback {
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

    internal interface User32Gl : StdCallLibrary {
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
        fun PostMessageW(hWnd: Pointer?, msg: Int, wParam: Pointer?, lParam: Pointer?): Boolean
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
        fun wglGetCurrentContext(): Pointer?
        fun wglGetCurrentDC(): Pointer?
        fun wglGetProcAddress(name: String): Pointer?
        fun wglShareLists(hglrc1: Pointer, hglrc2: Pointer): Boolean

        companion object {
            val INSTANCE: OpenGl32 by lazy { Native.load("opengl32", OpenGl32::class.java) }
        }
    }

    private val classRegLock = Any()
    @Volatile
    private var classRegistered = false
    private const val ERROR_CLASS_ALREADY_EXISTS = 1410
    private const val WINDOW_CLASS = "DialbirdHiddenWglSurfaceClass"
    private val defWndProc = object : WndProcCallback {
        override fun invoke(hwnd: Pointer?, uMsg: Int, wParam: Pointer?, lParam: Pointer?): Pointer? {
            if (uMsg == WM_CLOSE && hwnd != null) {
                runCatching { User32Gl.INSTANCE.DestroyWindow(hwnd) }
                return null
            }
            return User32Gl.INSTANCE.DefWindowProcW(hwnd, uMsg, wParam, lParam)
        }
    }

    fun resolveComponentHwnd(component: Component?): Long {
        if (!Platform.isWindows() || component == null || !component.isDisplayable) return 0L
        return runCatching { Native.getComponentID(component) }.getOrDefault(0L)
    }

    internal fun destroyHiddenWindowForThread(
        hwnd: Pointer,
        ownerThreadId: Long,
        currentThreadId: Long = Thread.currentThread().id,
        destroyWindow: (Pointer) -> Boolean = { User32Gl.INSTANCE.DestroyWindow(it) },
        postCloseMessage: (Pointer) -> Boolean = { User32Gl.INSTANCE.PostMessageW(it, WM_CLOSE, null, null) },
    ): Boolean {
        if (currentThreadId == ownerThreadId) {
            return runCatching { destroyWindow(hwnd) }.getOrDefault(false)
        }
        log.warning(
            "Win32GlContext.close() invoked cross-thread (ownerThread=$ownerThreadId, currentThread=$currentThreadId); posting WM_CLOSE instead of calling DestroyWindow directly",
        )
        return runCatching { postCloseMessage(hwnd) }.getOrDefault(false)
    }

    internal data class HiddenWindowCreationSpec(
        val dwStyle: Int,
        val hWndParent: Pointer,
    )

    internal fun hiddenWindowCreationSpec(): HiddenWindowCreationSpec = HiddenWindowCreationSpec(
        dwStyle = WS_POPUP,
        hWndParent = HWND_MESSAGE,
    )

    /**
     * Offscreen WGL context + FBO + double-buffered PBO pipeline (`Approach A2 GL_PBO`)
     * unified on [GlFboPboPipeline]. Runs strictly on the owning slot render thread (`wglMakeCurrent` thread affinity).
     */
    class OffscreenPboSurface internal constructor(
        private val hwnd: Pointer,
        private val hdc: Pointer,
        val hglrc: Pointer,
        private val openGlLib: NativeLibrary,
        internal val ownerThreadId: Long = Thread.currentThread().id,
    ) : DesktopGlContext {
        private val opengl32 = OpenGl32.INSTANCE
        private val closed = AtomicBoolean(false)
        private val pipeline = GlFboPboPipeline(
            glLib = openGlLib,
            procResolver = ::getProcAddress,
            makeCurrentFn = ::makeCurrent,
        )

        val isReady: Boolean get() = pipeline.isReady

        override val sharedContextHandle: Pointer get() = hglrc

        override fun setImmediateReadbackMode(enabled: Boolean) {
            if (!closed.get()) pipeline.setImmediateReadbackMode(enabled)
        }

        override fun requestImmediateReadback() {
            if (!closed.get()) pipeline.requestImmediateReadback()
        }

        override fun releaseTargets() {
            if (closed.get() || Thread.currentThread().id != ownerThreadId) return
            runCatching { releaseOnOwner(closing = false) }
        }

        private fun releaseOnOwner(closing: Boolean) {
            val previous = opengl32.wglGetCurrentContext()
            val previousDc = if (previous != null && previous != hglrc) opengl32.wglGetCurrentDC() else null
            try {
                if (previous == hglrc || opengl32.wglMakeCurrent(hdc, hglrc)) pipeline.releaseTargets()
            } finally {
                // A failed wglMakeCurrent can also detach the calling thread's prior context.
                when {
                    previous != hglrc -> opengl32.wglMakeCurrent(previousDc, previous)
                    closing -> opengl32.wglMakeCurrent(null, null)
                }
            }
        }

        override fun makeCurrent(): Boolean =
            Thread.currentThread().id == ownerThreadId && !closed.get() && opengl32.wglMakeCurrent(hdc, hglrc)

        override fun getProcAddress(name: String): Pointer? {
            val wgl = opengl32.wglGetProcAddress(name)
            val addr = wgl?.let { Pointer.nativeValue(it) } ?: 0L
            if (addr > 3L || addr < -1L) return wgl
            return runCatching { openGlLib.getGlobalVariableAddress(name) }.getOrNull()
                ?: runCatching { openGlLib.getFunction(name, DesktopGlContext.glCallingConvention()) }.getOrNull()
        }

        override fun ensureSize(w: Int, h: Int): Boolean = !closed.get() && pipeline.ensureSize(w, h)

        override fun renderAndCopyBgra(
            w: Int,
            h: Int,
            dstNativePtr: Pointer,
            renderIntoFbo: (fbo: Int) -> Boolean,
        ): Boolean = !closed.get() && pipeline.renderAndCopyBgra(w, h, dstNativePtr, renderIntoFbo)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val onOwnerThread = Thread.currentThread().id == ownerThreadId
            if (onOwnerThread) runCatching { releaseOnOwner(closing = true) }
            runCatching { opengl32.wglDeleteContext(hglrc) }
            runCatching { User32Gl.INSTANCE.ReleaseDC(hwnd, hdc) }
            destroyHiddenWindowForThread(hwnd = hwnd, ownerThreadId = ownerThreadId)
        }
    }

    fun createOffscreenPboSurface(sharedContext: Pointer? = null): OffscreenPboSurface? {
        if (!Platform.isWindows()) return null
        return runCatching {
            val user32 = User32Gl.INSTANCE
            val gdi32 = Gdi32Gl.INSTANCE
            val opengl32 = OpenGl32.INSTANCE
            synchronized(classRegLock) {
                if (!classRegistered) {
                    val wc = WNDCLASSEXW().apply {
                        cbSize = size()
                        lpfnWndProc = defWndProc
                        lpszClassName = WString(WINDOW_CLASS)
                    }
                    val atom = user32.RegisterClassExW(wc)
                    if (atom.toInt() != 0 || Native.getLastError() == ERROR_CLASS_ALREADY_EXISTS) {
                        classRegistered = true
                    } else {
                        return null
                    }
                }
            }
            val spec = hiddenWindowCreationSpec()
            // Message-only window (HWND_MESSAGE + WS_POPUP) never receives or stalls HWND_BROADCAST messages.
            val hwnd = user32.CreateWindowExW(
                0,
                WString(WINDOW_CLASS),
                WString("DialbirdOffscreenGL"),
                spec.dwStyle,
                0, 0, 16, 16,
                spec.hWndParent, null, null, null,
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
            if (sharedContext != null && !opengl32.wglShareLists(sharedContext, hglrc)) {
                opengl32.wglDeleteContext(hglrc)
                user32.ReleaseDC(hwnd, hdc)
                user32.DestroyWindow(hwnd)
                return null
            }
            if (!opengl32.wglMakeCurrent(hdc, hglrc)) {
                opengl32.wglDeleteContext(hglrc)
                user32.ReleaseDC(hwnd, hdc)
                user32.DestroyWindow(hwnd)
                return null
            }
            val openGlLib = NativeLibrary.getInstance("opengl32")
            val surface = OffscreenPboSurface(
                hwnd = hwnd,
                hdc = hdc,
                hglrc = hglrc,
                openGlLib = openGlLib,
                ownerThreadId = Thread.currentThread().id,
            )
            if (!surface.isReady || isSoftwareGlRenderer(surface)) {
                surface.close()
                return null
            }
            surface
        }.getOrNull()
    }
}
