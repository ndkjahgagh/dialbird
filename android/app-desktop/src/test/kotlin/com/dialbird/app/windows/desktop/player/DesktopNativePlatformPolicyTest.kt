package com.dialbird.app.windows.desktop.player

import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class DesktopNativePlatformPolicyTest {
    @Test
    fun softwareRendererNamesDoNotRouteHardwareDriversToSoftwareFallback() {
        for (renderer in listOf(
            "GDI Generic", "ANGLE (Microsoft Basic Render Driver)", "Apple Software Renderer",
            "llvmpipe (LLVM 18.1.8)", "SwiftShader Device", "softpipe", "Mesa swrast", "lavapipe",
        )) {
            assertTrue(renderer, isSoftwareRendererName(renderer))
        }
        for (renderer in listOf("", "Intel(R) Iris Xe", "AMD Radeon", "NVIDIA GeForce", "Apple M3")) {
            assertFalse(renderer, isSoftwareRendererName(renderer))
        }
    }

    @Test
    fun loadingPinnedWindowsMpvPreservesTheProcessDllSearchDirectory() {
        assumeTrue(Platform.isWindows())
        val dir = System.getProperty("dialbird.mpv.dir")?.let(::File)
        assumeTrue("No pinned Windows binary", dir != null && dir.resolve("libmpv-2.dll").isFile)
        val read = NativeLibrary.getInstance("kernel32").getFunction("GetDllDirectoryW", Function.ALT_CONVENTION)
        fun dllDir(): String = Memory(32768L * 2).use { buffer ->
            val count = read.invokeInt(arrayOf<Any>(32768, buffer))
            check(count in 0 until 32768)
            if (count == 0) "" else buffer.getWideString(0)
        }
        val before = dllDir()
        assertTrue(LibMpvNative.isAvailable())
        assertTrue("Loading the packaged DLL altered unrelated native searches", before == dllDir())
    }

    @Test
    fun secondWglSlotWorksWithCurrentAnchorAndReleasesOnItsOwnThread() {
        assumeTrue(Platform.isWindows())
        val registry = SharedGlContextRegistry()
        val (root, registered) = registry.createOffscreenContext(preferShared = true)
        assumeTrue("WGL unavailable", root != null)
        val anchor = requireNotNull(root)
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(registered)
            assertTrue(anchor.makeCurrent())
            val handle = anchor.sharedContextHandle
            val ready = executor.submit<Boolean> {
                val (next, shared) = registry.createOffscreenContext(preferShared = true)
                val child = checkNotNull(next)
                try {
                    assertTrue(handle != child.sharedContextHandle)
                    assertTrue(child.makeCurrent())
                    assertTrue(child.ensureSize(96, 64))
                    if (shared) registry.releaseRef(checkNotNull(child.sharedContextHandle), poolIsEmpty = false)
                    true
                } finally {
                    child.close()
                }
            }
            assertEquals(true, ready.get(15, TimeUnit.SECONDS))
            assertTrue(anchor.makeCurrent())
            assertTrue(anchor.ensureSize(128, 96))
        } finally {
            executor.shutdown()
            executor.awaitTermination(15, TimeUnit.SECONDS)
            registry.releaseRef(checkNotNull(anchor.sharedContextHandle), poolIsEmpty = true)
            anchor.close()
        }
    }

    @Test
    fun closingOrReclaimingAnInactiveWglSurfacePreservesTheOtherCurrentContext() {
        assumeTrue(Platform.isWindows())
        val current = NativeLibrary.getInstance("opengl32").getFunction("wglGetCurrentContext", Function.ALT_CONVENTION)
        val retiring = DesktopGlContext.createOffscreen()
        assumeTrue("WGL unavailable", retiring != null)
        requireNotNull(retiring).use {
            assertTrue(retiring.ensureSize(64, 64))
            checkNotNull(DesktopGlContext.createOffscreen()).use { active ->
                assertTrue(active.makeCurrent())
                val handle = checkNotNull(active.sharedContextHandle)
                assertEquals(handle, current.invokePointer(emptyArray()))
                retiring.releaseTargets()
                assertEquals("reclaim displaced the active surface", handle, current.invokePointer(emptyArray()))
                retiring.close()
                assertEquals("close displaced the active surface", handle, current.invokePointer(emptyArray()))
                assertTrue(active.ensureSize(64, 64))
            }
        }
    }

    @Test
    fun threeIndependentRenderThreadsKeepWorkingAfterTheAnchorClosesFirst() {
        assumeTrue(Platform.isWindows())
        val registry = SharedGlContextRegistry()
        val (root, registered) = registry.createOffscreenContext(preferShared = true)
        assumeTrue("WGL unavailable", root != null)
        val anchor = requireNotNull(root)
        val workers = List(3) { Executors.newSingleThreadExecutor() }
        val children = mutableListOf<Pair<DesktopGlContext, Boolean>>()
        try {
            assertTrue(registered)
            assertTrue(anchor.makeCurrent())
            workers.forEach { worker ->
                children += worker.submit<Pair<DesktopGlContext, Boolean>> {
                    val (gl, shared) = registry.createOffscreenContext(preferShared = true)
                    checkNotNull(gl) to shared
                }.get(15, TimeUnit.SECONDS)
            }
            assertEquals(4, (children.map { it.first.sharedContextHandle } + anchor.sharedContextHandle).distinct().size)
            registry.releaseRef(checkNotNull(anchor.sharedContextHandle), poolIsEmpty = false)
            anchor.close()
            children.forEachIndexed { index, (child) ->
                assertTrue(workers[index].submit<Boolean> {
                    child.makeCurrent() && child.ensureSize(128, 96)
                }.get(15, TimeUnit.SECONDS))
            }
        } finally {
            children.forEachIndexed { index, (child, shared) ->
                workers[index].submit {
                    if (shared) registry.releaseRef(checkNotNull(child.sharedContextHandle), poolIsEmpty = true)
                    child.close()
                }
            }
            workers.forEach { it.shutdown() }
            workers.forEach { assertTrue(it.awaitTermination(15, TimeUnit.SECONDS)) }
            registry.releaseRef(checkNotNull(anchor.sharedContextHandle), poolIsEmpty = true)
            anchor.close()
        }
    }
}
