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
 * macOS offscreen OpenGL context via CGL (`OpenGL.framework`).
 *
 * Returns `null` gracefully if CGL or FBO/PBO support is unavailable (e.g. headless VMs),
 * allowing [LibMpvPlaybackEngine] to fall back cleanly to `MPV_RENDER_API_TYPE_SW`.
 */
internal object MacOsCglGlContext {
    private const val OPENGL_FRAMEWORK = "/System/Library/Frameworks/OpenGL.framework/OpenGL"
    private const val KCGL_PFA_COLOR_SIZE = 8
    private const val KCGL_PFA_ALPHA_SIZE = 12
    private const val KCGL_PFA_ACCELERATED = 73
    private const val KCGL_PFA_ALLOW_OFFLINE_RENDERERS = 96
    private const val KCGL_PFA_OPENGL_PROFILE = 99
    private const val KCGL_OGLP_VERSION_3_2_CORE = 0x3200

    internal interface CglLib : Library {
        fun CGLChoosePixelFormat(attribs: IntArray, pix: PointerByReference, npix: IntByReference): Int
        fun CGLDestroyPixelFormat(pix: Pointer): Int
        fun CGLCreateContext(pix: Pointer, share: Pointer?, ctx: PointerByReference): Int
        fun CGLDestroyContext(ctx: Pointer): Int
        fun CGLGetCurrentContext(): Pointer?
        fun CGLSetCurrentContext(ctx: Pointer?): Int
    }

    private fun loadCglLib(): CglLib? = listOf(OPENGL_FRAMEWORK, "OpenGL").firstNotNullOfOrNull { name ->
        runCatching { Native.load(name, CglLib::class.java) }.getOrNull()
    }

    private fun loadGlNativeLib(): NativeLibrary? = listOf(OPENGL_FRAMEWORK, "OpenGL").firstNotNullOfOrNull { name ->
        runCatching { NativeLibrary.getInstance(name) }.getOrNull()
    }

    class CglOffscreenSurface internal constructor(
        private val cgl: CglLib,
        private val glLib: NativeLibrary,
        val cglContext: Pointer,
    ) : DesktopGlContext {
        private val ownerThread = Thread.currentThread()
        private val closed = AtomicBoolean(false)
        private val pipeline = GlFboPboPipeline(
            glLib = glLib,
            procResolver = ::getProcAddress,
            makeCurrentFn = ::makeCurrent,
        )

        val isReady: Boolean get() = pipeline.isReady

        override val sharedContextHandle: Pointer get() = cglContext

        override fun makeCurrent(): Boolean =
            Thread.currentThread() === ownerThread && !closed.get() && cgl.CGLSetCurrentContext(cglContext) == 0

        override fun getProcAddress(name: String): Pointer? =
            runCatching { glLib.getGlobalVariableAddress(name) }.getOrNull()
                ?: runCatching { glLib.getFunction(name) }.getOrNull()

        override fun ensureSize(w: Int, h: Int): Boolean = !closed.get() && pipeline.ensureSize(w, h)

        override fun setImmediateReadbackMode(enabled: Boolean) {
            if (!closed.get()) pipeline.setImmediateReadbackMode(enabled)
        }

        override fun requestImmediateReadback() {
            if (!closed.get()) pipeline.requestImmediateReadback()
        }

        override fun releaseTargets() {
            if (closed.get() || Thread.currentThread() !== ownerThread) return
            runCatching { releaseOnOwner(closing = false) }
        }

        private fun releaseOnOwner(closing: Boolean) {
            val previous = cgl.CGLGetCurrentContext()
            if (previous != cglContext && cgl.CGLSetCurrentContext(cglContext) != 0) return
            try {
                pipeline.releaseTargets()
            } finally {
                when {
                    previous != cglContext -> cgl.CGLSetCurrentContext(previous)
                    closing -> cgl.CGLSetCurrentContext(null)
                }
            }
        }

        override fun renderAndCopyBgra(
            w: Int,
            h: Int,
            dstNativePtr: Pointer,
            renderIntoFbo: (fbo: Int) -> Boolean,
        ): Boolean = !closed.get() && pipeline.renderAndCopyBgra(w, h, dstNativePtr, renderIntoFbo)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            if (Thread.currentThread() === ownerThread) runCatching { releaseOnOwner(closing = true) }
            runCatching { cgl.CGLDestroyContext(cglContext) }
        }
    }

    fun createOffscreenPboSurface(sharedContext: Pointer? = null): DesktopGlContext? {
        if (!Platform.isMac()) return null
        return runCatching {
            val cgl = loadCglLib() ?: return null
            val glLib = loadGlNativeLib() ?: return null

            val pixRef = PointerByReference()
            val nPixRef = IntByReference()
            val accelAttribs = intArrayOf(
                KCGL_PFA_OPENGL_PROFILE, KCGL_OGLP_VERSION_3_2_CORE,
                KCGL_PFA_COLOR_SIZE, 24,
                KCGL_PFA_ALPHA_SIZE, 8,
                KCGL_PFA_ACCELERATED,
                KCGL_PFA_ALLOW_OFFLINE_RENDERERS,
                0,
            )
            val err = cgl.CGLChoosePixelFormat(accelAttribs, pixRef, nPixRef)
            val pix = pixRef.value
            if (err != 0 || pix == null) return null

            val ctxRef = PointerByReference()
            val createErr = try {
                cgl.CGLCreateContext(pix, sharedContext, ctxRef)
            } finally {
                cgl.CGLDestroyPixelFormat(pix)
            }
            val ctx = ctxRef.value
            if (createErr != 0 || ctx == null) return null

            if (cgl.CGLSetCurrentContext(ctx) != 0) {
                cgl.CGLDestroyContext(ctx)
                return null
            }

            val surface = CglOffscreenSurface(cgl, glLib, ctx)
            if (!surface.isReady || isSoftwareGlRenderer(surface)) {
                surface.close()
                return null
            }
            surface
        }.getOrNull()
    }
}
