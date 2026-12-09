package com.dialbird.app.windows.desktop.player

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Linux offscreen OpenGL context via EGL pbuffer (`libEGL.so.1` + `libGL.so.1`).
 *
 * Returns `null` gracefully if EGL/OpenGL or FBO/PBO extensions are unavailable
 * (e.g., headless Wayland/X11-less environments or software-only VMs), so
 * [LibMpvPlaybackEngine] automatically falls back to `MPV_RENDER_API_TYPE_SW`.
 */
internal object LinuxEglGlContext {
    private const val EGL_SURFACE_TYPE = 0x3033
    private const val EGL_PBUFFER_BIT = 0x0001
    private const val EGL_RED_SIZE = 0x3024
    private const val EGL_GREEN_SIZE = 0x3023
    private const val EGL_BLUE_SIZE = 0x3022
    private const val EGL_ALPHA_SIZE = 0x3021
    private const val EGL_RENDERABLE_TYPE = 0x3040
    private const val EGL_OPENGL_BIT = 0x0008
    private const val EGL_WIDTH = 0x3057
    private const val EGL_HEIGHT = 0x3056
    private const val EGL_NONE = 0x3038
    private const val EGL_OPENGL_API = 0x30A2
    private const val EGL_CONTEXT_MAJOR_VERSION = 0x3098
    private const val EGL_CONTEXT_MINOR_VERSION = 0x30FB

    /**
     * Thread-safe process-wide reference counter per shared `EGLDisplay` handle.
     * Ensures `eglInitialize` runs on `0 -> 1` and `eglTerminate` runs ONLY on `1 -> 0`,
     * preventing Multi-View tile close from tearing down the shared display for sibling tiles.
     */
    internal class EglDisplayRefCounter {
        private val lock = Any()
        private val counts = HashMap<Long, Int>()

        fun acquire(displayHandle: Long, initializeDisplay: () -> Boolean): Boolean = synchronized(lock) {
            if (displayHandle == 0L) return false
            val current = counts[displayHandle] ?: 0
            if (current > 0) {
                counts[displayHandle] = current + 1
                return true
            }
            if (!initializeDisplay()) {
                return false
            }
            counts[displayHandle] = 1
            true
        }

        fun release(displayHandle: Long, terminateDisplay: () -> Boolean): Boolean = synchronized(lock) {
            if (displayHandle == 0L) return false
            val current = counts[displayHandle] ?: 0
            when {
                current <= 0 -> false
                current == 1 -> {
                    counts.remove(displayHandle)
                    terminateDisplay()
                    true
                }
                else -> {
                    counts[displayHandle] = current - 1
                    false
                }
            }
        }

        fun refCount(displayHandle: Long): Int = synchronized(lock) { counts[displayHandle] ?: 0 }
    }

    internal val sharedDisplayRefCounter = EglDisplayRefCounter()

    internal interface EglLib : Library {
        fun eglGetDisplay(displayId: Pointer?): Pointer?
        fun eglInitialize(dpy: Pointer, major: IntByReference?, minor: IntByReference?): Boolean
        fun eglBindAPI(api: Int): Boolean
        fun eglChooseConfig(
            dpy: Pointer,
            attribList: IntArray,
            configs: PointerByReference,
            configSize: Int,
            numConfig: IntByReference,
        ): Boolean
        fun eglCreatePbufferSurface(dpy: Pointer, config: Pointer, attribList: IntArray): Pointer?
        fun eglCreateContext(dpy: Pointer, config: Pointer, shareContext: Pointer?, attribList: IntArray): Pointer?
        fun eglMakeCurrent(dpy: Pointer, draw: Pointer?, read: Pointer?, ctx: Pointer?): Boolean
        fun eglDestroySurface(dpy: Pointer, surface: Pointer): Boolean
        fun eglDestroyContext(dpy: Pointer, ctx: Pointer): Boolean
        fun eglTerminate(dpy: Pointer): Boolean
        fun eglGetProcAddress(procname: String): Pointer?
    }

    private fun loadEglLib(): EglLib? = listOf("EGL", "libEGL.so.1").firstNotNullOfOrNull { name ->
        runCatching { Native.load(name, EglLib::class.java) }.getOrNull()
    }

    private fun loadGlNativeLib(): NativeLibrary? = listOf("GL", "libGL.so.1").firstNotNullOfOrNull { name ->
        runCatching { NativeLibrary.getInstance(name) }.getOrNull()
    }

    class EglOffscreenSurface internal constructor(
        private val egl: EglLib,
        private val glLib: NativeLibrary?,
        private val display: Pointer,
        private val surface: Pointer,
        val eglContext: Pointer,
        private val displayRefCounter: EglDisplayRefCounter = sharedDisplayRefCounter,
        private val onReleaseTargets: (() -> Unit)? = null,
    ) : DesktopGlContext {
        private val closed = AtomicBoolean(false)
        private val pipeline: GlFboPboPipeline? = glLib?.let {
            GlFboPboPipeline(
                glLib = it,
                procResolver = ::getProcAddress,
                makeCurrentFn = ::makeCurrent,
            )
        }

        val isReady: Boolean get() = pipeline?.isReady ?: false

        override val sharedContextHandle: Pointer get() = eglContext

        override fun makeCurrent(): Boolean =
            !closed.get() && egl.eglMakeCurrent(display, surface, surface, eglContext)

        override fun getProcAddress(name: String): Pointer? {
            val ptr = runCatching { egl.eglGetProcAddress(name) }.getOrNull()
            val addr = ptr?.let { Pointer.nativeValue(it) } ?: 0L
            if (addr > 3L || addr < -1L) return ptr
            val lib = glLib ?: return null
            return runCatching { lib.getGlobalVariableAddress(name) }.getOrNull()
                ?: runCatching { lib.getFunction(name) }.getOrNull()
        }

        override fun ensureSize(w: Int, h: Int): Boolean =
            !closed.get() && (pipeline?.ensureSize(w, h) ?: false)

        override fun setImmediateReadbackMode(enabled: Boolean) {
            if (!closed.get()) pipeline?.setImmediateReadbackMode(enabled)
        }

        override fun requestImmediateReadback() {
            if (!closed.get()) pipeline?.requestImmediateReadback()
        }

        override fun renderAndCopyBgra(
            w: Int,
            h: Int,
            dstNativePtr: Pointer,
            renderIntoFbo: (fbo: Int) -> Boolean,
        ): Boolean = !closed.get() && (pipeline?.renderAndCopyBgra(w, h, dstNativePtr, renderIntoFbo) ?: false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching {
                egl.eglMakeCurrent(display, surface, surface, eglContext)
                pipeline?.releaseTargets()
                onReleaseTargets?.invoke()
                egl.eglMakeCurrent(display, null, null, null)
            }
            runCatching { egl.eglDestroyContext(display, eglContext) }
            runCatching { egl.eglDestroySurface(display, surface) }
            displayRefCounter.release(Pointer.nativeValue(display)) {
                runCatching { egl.eglTerminate(display) }.getOrDefault(false)
            }
        }
    }

    fun createOffscreenPboSurface(sharedContext: Pointer? = null): DesktopGlContext? {
        if (!Platform.isLinux()) return null
        val egl = loadEglLib() ?: return null
        val glLib = loadGlNativeLib() ?: return null
        return createOffscreenPboSurfaceInternal(
            egl = egl,
            glLib = glLib,
            sharedContext = sharedContext,
            displayRefCounter = sharedDisplayRefCounter,
        )
    }

    internal fun createOffscreenPboSurfaceInternal(
        egl: EglLib,
        glLib: NativeLibrary?,
        sharedContext: Pointer? = null,
        displayRefCounter: EglDisplayRefCounter = sharedDisplayRefCounter,
        skipGlPipelineCheckForTest: Boolean = false,
    ): DesktopGlContext? {
        return runCatching {
            val display = egl.eglGetDisplay(null) ?: return null
            val displayHandle = Pointer.nativeValue(display)
            if (displayHandle == 0L) return null
            if (!displayRefCounter.acquire(displayHandle) {
                    egl.eglInitialize(display, IntByReference(), IntByReference())
                }
            ) {
                return null
            }

            var surface: Pointer? = null
            var ctx: Pointer? = null
            var transferredOwnership = false
            try {
                if (!egl.eglBindAPI(EGL_OPENGL_API)) {
                    return null
                }
                val cfgAttribs = intArrayOf(
                    EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                    EGL_RENDERABLE_TYPE, EGL_OPENGL_BIT,
                    EGL_RED_SIZE, 8,
                    EGL_GREEN_SIZE, 8,
                    EGL_BLUE_SIZE, 8,
                    EGL_ALPHA_SIZE, 8,
                    EGL_NONE,
                )
                val cfgRef = PointerByReference()
                val numCfg = IntByReference()
                if (!egl.eglChooseConfig(display, cfgAttribs, cfgRef, 1, numCfg) || numCfg.value < 1) {
                    return null
                }
                val config = cfgRef.value ?: return null
                val pbufAttribs = intArrayOf(EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE)
                surface = egl.eglCreatePbufferSurface(display, config, pbufAttribs) ?: return null
                val ctxAttribs32 = intArrayOf(
                    EGL_CONTEXT_MAJOR_VERSION, 3,
                    EGL_CONTEXT_MINOR_VERSION, 2,
                    EGL_NONE,
                )
                ctx = egl.eglCreateContext(display, config, sharedContext, ctxAttribs32)
                    ?: egl.eglCreateContext(display, config, sharedContext, intArrayOf(EGL_NONE))
                if (ctx == null) {
                    return null
                }
                if (!egl.eglMakeCurrent(display, surface, surface, ctx)) {
                    return null
                }
                val offscreen = EglOffscreenSurface(
                    egl = egl,
                    glLib = glLib,
                    display = display,
                    surface = surface,
                    eglContext = ctx,
                    displayRefCounter = displayRefCounter,
                )
                if (!skipGlPipelineCheckForTest && !offscreen.isReady) {
                    transferredOwnership = true
                    offscreen.close()
                    return null
                }
                transferredOwnership = true
                offscreen
            } finally {
                if (!transferredOwnership) {
                    runCatching { egl.eglMakeCurrent(display, null, null, null) }
                    ctx?.let { runCatching { egl.eglDestroyContext(display, it) } }
                    surface?.let { runCatching { egl.eglDestroySurface(display, it) } }
                    displayRefCounter.release(displayHandle) {
                        runCatching { egl.eglTerminate(display) }.getOrDefault(false)
                    }
                }
            }
        }.getOrNull()
    }
}
