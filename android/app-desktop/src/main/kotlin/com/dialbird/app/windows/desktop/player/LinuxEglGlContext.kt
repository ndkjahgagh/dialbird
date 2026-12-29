package com.dialbird.app.windows.desktop.player

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Linux offscreen OpenGL context via EGL (`libEGL.so.1` + `libGL.so.1`).
 *
 * Prefers `EGL_PLATFORM_SURFACELESS_MESA` (`0x31DD`) + `EGL_KHR_surfaceless_context` so pure
 * Wayland and headless Mesa sessions render via GPU without requiring an X11 `DISPLAY`, and falls
 * back to `EGL_DEFAULT_DISPLAY` PBuffer when surfaceless EGL is unavailable.
 *
 * Never terminates a display. Every caller gets the same process-wide display, and terminating the default
 * one invalidates Compose/Skiko's contexts. Terminating the surfaceless one unloads the graphics driver, and
 * a thread that used it then crashes the process when it exits. `eglInitialize` may be called repeatedly.
 */
internal object LinuxEglGlContext {
    internal const val EGL_PLATFORM_SURFACELESS_MESA = 0x31DD
    internal const val EGL_EXTENSIONS = 0x3055

    private const val EGL_SURFACE_TYPE = 0x3033
    private const val EGL_PBUFFER_BIT = 0x0001
    private const val EGL_RED_SIZE = 0x3024
    private const val EGL_GREEN_SIZE = 0x3023
    private const val EGL_BLUE_SIZE = 0x3022
    private const val EGL_ALPHA_SIZE = 0x3021
    private const val EGL_RENDERABLE_TYPE = 0x3040
    private const val EGL_OPENGL_BIT = 0x0008
    private const val EGL_DRAW = 0x3059
    private const val EGL_READ = 0x305A
    private const val EGL_WIDTH = 0x3057
    private const val EGL_HEIGHT = 0x3056
    private const val EGL_NONE = 0x3038
    private const val EGL_OPENGL_API = 0x30A2
    private const val EGL_CONTEXT_MAJOR_VERSION = 0x3098
    private const val EGL_CONTEXT_MINOR_VERSION = 0x30FB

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
        fun eglGetProcAddress(procname: String): Pointer?
        fun eglQueryString(dpy: Pointer?, name: Int): String?
    }

    internal interface NativeEglLib : EglLib {
        fun eglGetCurrentContext(): Pointer?
        fun eglGetCurrentDisplay(): Pointer?
        fun eglGetCurrentSurface(which: Int): Pointer?
        fun eglReleaseThread(): Boolean
    }

    private fun loadEglLib(): EglLib? = listOf("EGL", "libEGL.so.1").firstNotNullOfOrNull { name ->
        runCatching { Native.load(name, NativeEglLib::class.java) }.getOrNull()
    }

    private fun loadGlNativeLib(): NativeLibrary? = listOf("OpenGL", "libOpenGL.so.0", "GL", "libGL.so.1").firstNotNullOfOrNull { name ->
        runCatching { NativeLibrary.getInstance(name) }.getOrNull()
    }

    class EglOffscreenSurface internal constructor(
        private val egl: EglLib,
        private val glLib: NativeLibrary?,
        private val display: Pointer,
        private val surface: Pointer?,
        val eglContext: Pointer,
        internal val isSurfaceless: Boolean = surface == null,
        internal val isDefaultDisplay: Boolean = !isSurfaceless,
        private val onReleaseTargets: (() -> Unit)? = null,
    ) : DesktopGlContext {
        private val ownerThread = Thread.currentThread()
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
            Thread.currentThread() === ownerThread && !closed.get() && egl.eglMakeCurrent(display, surface, surface, eglContext)

        override fun getProcAddress(name: String): Pointer? {
            val ptr = runCatching { egl.eglGetProcAddress(name) }.getOrNull()
            val addr = ptr?.let { Pointer.nativeValue(it) } ?: 0L
            if (addr > 3L || addr < -1L) return ptr
            val lib = glLib ?: return null
            return runCatching { lib.getGlobalVariableAddress(name) }.getOrNull()
                ?: runCatching { lib.getFunction(name, Function.C_CONVENTION) }.getOrNull()
        }

        override fun ensureSize(w: Int, h: Int): Boolean =
            !closed.get() && (pipeline?.ensureSize(w, h) ?: false)

        override fun setImmediateReadbackMode(enabled: Boolean) {
            if (!closed.get()) pipeline?.setImmediateReadbackMode(enabled)
        }

        override fun requestImmediateReadback() {
            if (!closed.get()) pipeline?.requestImmediateReadback()
        }

        override fun releaseTargets() {
            if (closed.get() || Thread.currentThread() !== ownerThread) return
            runCatching { releaseOnOwner(closing = false) }
        }

        private fun releaseOnOwner(closing: Boolean) {
            val native = egl as? NativeEglLib
            val previous = native?.eglGetCurrentContext()
            val other = native?.takeIf { previous != null && previous != eglContext }
            val previousDisplay = other?.eglGetCurrentDisplay()
            val previousDraw = other?.eglGetCurrentSurface(EGL_DRAW)
            val previousRead = other?.eglGetCurrentSurface(EGL_READ)
            if (other != null && previousDisplay == null) return
            if (previous != eglContext && !egl.eglMakeCurrent(display, surface, surface, eglContext)) return
            try {
                pipeline?.releaseTargets()
                onReleaseTargets?.invoke()
            } finally {
                when {
                    previousDisplay != null -> egl.eglMakeCurrent(previousDisplay, previousDraw, previousRead, previous)
                    closing || previous == null -> egl.eglMakeCurrent(display, null, null, null)
                }
            }
        }

        override fun renderAndCopyBgra(
            w: Int,
            h: Int,
            dstNativePtr: Pointer,
            renderIntoFbo: (fbo: Int) -> Boolean,
        ): Boolean = !closed.get() && (pipeline?.renderAndCopyBgra(w, h, dstNativePtr, renderIntoFbo) ?: false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val owner = Thread.currentThread() === ownerThread
            if (owner) runCatching { releaseOnOwner(closing = true) }
            runCatching { egl.eglDestroyContext(display, eglContext) }
            surface?.let { s ->
                runCatching { egl.eglDestroySurface(display, s) }
            }
            val native = egl as? NativeEglLib
            if (owner && native != null) runCatching {
                // eglReleaseThread would also detach any unrelated context just restored above.
                if (native.eglGetCurrentContext() == null) native.eglReleaseThread()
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
        )
    }

    private fun hasEglExtension(extensions: String?, name: String): Boolean {
        if (extensions.isNullOrBlank()) return false
        return extensions.split(' ', '\t', '\r', '\n').any { it == name }
    }

    private fun defaultGetPlatformDisplayExt(egl: EglLib): ((Int, Pointer?, IntArray?) -> Pointer?)? {
        val ptr = runCatching { egl.eglGetProcAddress("eglGetPlatformDisplayEXT") }.getOrNull() ?: return null
        val addr = Pointer.nativeValue(ptr)
        if (addr <= 3L && addr >= -1L) return null
        val fn = runCatching { Function.getFunction(ptr, Function.C_CONVENTION) }.getOrNull() ?: return null
        return { platform, nativeDisplay, attribList ->
            runCatching { fn.invokePointer(arrayOf<Any?>(platform, nativeDisplay, attribList)) }.getOrNull()
        }
    }

    internal fun createOffscreenPboSurfaceInternal(
        egl: EglLib,
        glLib: NativeLibrary?,
        sharedContext: Pointer? = null,
        skipGlPipelineCheckForTest: Boolean = false,
        getPlatformDisplayExt: ((platform: Int, nativeDisplay: Pointer?, attribList: IntArray?) -> Pointer?)? = null,
    ): DesktopGlContext? {
        // 1. Prefer EGL_PLATFORM_SURFACELESS_MESA + EGL_KHR_surfaceless_context (pure Wayland & headless Mesa).
        val surfaceless = tryCreateSurfacelessMesaSurface(
            egl = egl,
            glLib = glLib,
            sharedContext = sharedContext,
            skipGlPipelineCheckForTest = skipGlPipelineCheckForTest,
            getPlatformDisplayExt = getPlatformDisplayExt,
        )
        if (surfaceless != null) return surfaceless

        // 2. Fall back to EGL_DEFAULT_DISPLAY PBuffer.
        return tryCreateDefaultDisplayPbufferSurface(
            egl = egl,
            glLib = glLib,
            sharedContext = sharedContext,
            skipGlPipelineCheckForTest = skipGlPipelineCheckForTest,
        )
    }

    private fun tryCreateSurfacelessMesaSurface(
        egl: EglLib,
        glLib: NativeLibrary?,
        sharedContext: Pointer?,
        skipGlPipelineCheckForTest: Boolean,
        getPlatformDisplayExt: ((Int, Pointer?, IntArray?) -> Pointer?)?,
    ): DesktopGlContext? = runCatching {
        val clientExts = runCatching { egl.eglQueryString(null, EGL_EXTENSIONS) }.getOrNull()
        if (!hasEglExtension(clientExts, "EGL_MESA_platform_surfaceless")) {
            return null
        }
        val platformDisplayFn = getPlatformDisplayExt ?: defaultGetPlatformDisplayExt(egl) ?: return null
        val display = platformDisplayFn(EGL_PLATFORM_SURFACELESS_MESA, null, null) ?: return null
        if (Pointer.nativeValue(display) == 0L) return null
        if (!egl.eglInitialize(display, IntByReference(), IntByReference())) return null

        var ctx: Pointer? = null
        var transferredOwnership = false
        try {
            val dpyExts = runCatching { egl.eglQueryString(display, EGL_EXTENSIONS) }.getOrNull()
            if (!hasEglExtension(dpyExts, "EGL_KHR_surfaceless_context")) {
                return null
            }
            if (!egl.eglBindAPI(EGL_OPENGL_API)) {
                return null
            }
            val cfgAttribs = intArrayOf(
                EGL_SURFACE_TYPE, 0, // A surfaceless context needs no window or pbuffer capability.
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
            ctx = createOpenGlContext(egl, display, config, sharedContext) ?: return null
            if (!egl.eglMakeCurrent(display, null, null, ctx)) {
                return null
            }
            val offscreen = EglOffscreenSurface(
                egl = egl,
                glLib = glLib,
                display = display,
                surface = null,
                eglContext = ctx,
                isSurfaceless = true,
                isDefaultDisplay = false,
            )
            if (!skipGlPipelineCheckForTest && (!offscreen.isReady || isSoftwareGlRenderer(offscreen))) {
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
            }
        }
    }.getOrNull()

    private fun tryCreateDefaultDisplayPbufferSurface(
        egl: EglLib,
        glLib: NativeLibrary?,
        sharedContext: Pointer?,
        skipGlPipelineCheckForTest: Boolean,
    ): DesktopGlContext? = runCatching {
        val display = egl.eglGetDisplay(null) ?: return null
        if (Pointer.nativeValue(display) == 0L) return null
        if (!egl.eglInitialize(display, IntByReference(), IntByReference())) return null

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
            ctx = createOpenGlContext(egl, display, config, sharedContext) ?: return null
            if (!egl.eglMakeCurrent(display, surface, surface, ctx)) {
                return null
            }
            val offscreen = EglOffscreenSurface(
                egl = egl,
                glLib = glLib,
                display = display,
                surface = surface,
                eglContext = ctx,
                isSurfaceless = false,
                isDefaultDisplay = true,
            )
            if (!skipGlPipelineCheckForTest && (!offscreen.isReady || isSoftwareGlRenderer(offscreen))) {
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
            }
        }
    }.getOrNull()

    private fun createOpenGlContext(
        egl: EglLib,
        display: Pointer,
        config: Pointer,
        sharedContext: Pointer?,
    ): Pointer? {
        val ctxAttribs32 = intArrayOf(
            EGL_CONTEXT_MAJOR_VERSION, 3,
            EGL_CONTEXT_MINOR_VERSION, 2,
            EGL_NONE,
        )
        return egl.eglCreateContext(display, config, sharedContext, ctxAttribs32)
            ?: egl.eglCreateContext(display, config, sharedContext, intArrayOf(EGL_NONE))
    }
}
