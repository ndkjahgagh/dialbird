package com.dialbird.app.windows.desktop.player

import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class DesktopGlBindingIsolationTest {
    private val active = Pointer(11L)
    private val retiring = Pointer(12L)

    @Test
    fun cglCloseAndReclaimRestoreThePriorContext() {
        var current: Pointer? = active
        val changes = mutableListOf<Pointer?>()
        val destroys = mutableListOf<Pointer>()
        val cgl = dispatch<MacOsCglGlContext.CglLib> { name, args ->
            when (name) {
                "CGLGetCurrentContext" -> current
                "CGLSetCurrentContext" -> {
                    current = args[0] as Pointer?
                    changes.add(current)
                    0
                }
                "CGLDestroyContext" -> {
                    destroys.add(args[0] as Pointer)
                    0
                }
                else -> error(name)
            }
        }
        // No targets are allocated. The dispatch double owns all context state.
        val surface = MacOsCglGlContext.CglOffscreenSurface(cgl, NativeLibrary.getProcess(), retiring)
        surface.releaseTargets()
        assertEquals(active, current)
        surface.close()
        surface.close()
        assertEquals(active, current)
        assertEquals(listOf(retiring, active, retiring, active), changes)
        assertEquals(listOf(retiring), destroys)
    }

    @Test
    fun eglRestoresBothSurfacesEvenWhenTargetReclamationThrows() {
        val egl = EglRecording()
        var releases = 0
        val surface = egl.surface {
            releases++
            error("injected release failure")
        }
        surface.releaseTargets()
        assertEquals(egl.previous, egl.binding)
        surface.close()
        surface.close()
        assertEquals(2, releases)
        assertEquals(listOf(egl.own, egl.previous, egl.own, egl.previous), egl.changes)
        assertEquals(egl.previous, egl.binding)
        assertEquals(listOf(retiring), egl.destroyed)
        assertEquals(0, egl.threadReleases)
    }

    @Test
    fun eglCloseOnAnotherThreadDoesNotChangeTheCallersBinding() {
        val egl = EglRecording()
        val surface = egl.surface {}
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit {
                surface.releaseTargets()
                surface.close()
            }.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdown()
        }
        assertEquals(egl.previous, egl.binding)
        assertEquals(0, egl.changes.size)
        assertEquals(listOf(retiring), egl.destroyed)
        assertEquals(0, egl.threadReleases)
    }

    @Test
    fun eglCloseClearsTheOwningContextAndReleasesItsThreadOnce() {
        val egl = EglRecording()
        egl.binding = egl.own
        val surface = egl.surface {}
        surface.close()
        surface.close()
        assertEquals(listOf(egl.own[0], null, null, null), egl.binding)
        assertEquals(1, egl.threadReleases)
        assertEquals(listOf(retiring), egl.destroyed)
    }

    private inner class EglRecording {
        val previous = listOf(Pointer(21L), Pointer(22L), Pointer(23L), active)
        val own = listOf(Pointer(31L), Pointer(32L), Pointer(32L), retiring)
        var binding: List<Pointer?> = previous
        val changes = mutableListOf<List<Pointer?>>()
        val destroyed = mutableListOf<Pointer>()
        var threadReleases = 0
        private val api = dispatch<LinuxEglGlContext.NativeEglLib> { name, args ->
            when (name) {
                "eglGetCurrentContext" -> binding[3]
                "eglGetCurrentDisplay" -> binding[0]
                "eglGetCurrentSurface" -> when (args[0]) {
                    0x3059 -> binding[1]
                    0x305A -> binding[2]
                    else -> error("Expected EGL_DRAW or EGL_READ")
                }
                "eglMakeCurrent" -> {
                    binding = args.map { it as Pointer? }
                    changes.add(binding)
                    true
                }
                "eglDestroyContext" -> {
                    destroyed.add(args[1] as Pointer)
                    true
                }
                "eglDestroySurface" -> true
                "eglReleaseThread" -> {
                    threadReleases++
                    true
                }
                else -> error(name)
            }
        }

        fun surface(onRelease: () -> Unit) = LinuxEglGlContext.EglOffscreenSurface(
            api, null, own[0], own[1], retiring, onReleaseTargets = onRelease,
        )
    }

    private inline fun <reified T : Any> dispatch(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args ?: emptyArray())
        } as T
}
