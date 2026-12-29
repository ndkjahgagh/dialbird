package com.dialbird.app

import android.view.SurfaceHolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class VideoSurfaceFrameRatesTest {
    private class Output(val name: String) {
        val callbacks = mutableSetOf<SurfaceHolder.Callback>()
        val holder = Proxy.newProxyInstance(
            SurfaceHolder::class.java.classLoader,
            arrayOf(SurfaceHolder::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addCallback" -> callbacks.add(args!![0] as SurfaceHolder.Callback)
                "removeCallback" -> callbacks.remove(args!![0] as SurfaceHolder.Callback)
                "toString" -> name
                else -> error("Unexpected holder access: ${method.name}")
            }
        } as SurfaceHolder
    }

    private val writes = mutableListOf<Pair<String, Float>>()
    private var ready = false
    private val rates = VideoSurfaceFrameRates { holder, fps ->
        if (ready) writes.add(holder.toString() to fps)
        ready
    }

    @Test
    fun earlyDecisionWaitsForCreationAndIsAppliedOncePerSurfaceGeneration() {
        val video = Output("video")
        rates.request(23.976f)
        rates.bind(video.holder)
        assertTrue(writes.isEmpty())
        ready = true
        val callback = video.callbacks.single()
        callback.surfaceCreated(video.holder)
        callback.surfaceChanged(video.holder, 0, 1920, 1080)
        rates.request(23.976f)
        assertEquals(listOf("video" to 23.976f), writes)
        callback.surfaceDestroyed(video.holder)
        callback.surfaceCreated(video.holder)
        assertEquals(listOf("video" to 23.976f, "video" to 23.976f), writes)
    }

    @Test
    fun replacementReleasesOnlyTheOldPlaneAndRejectsStaleOrUnregisteredCallbacks() {
        val old = Output("old")
        val current = Output("current")
        val subtitle = Output("subtitle")
        ready = true
        rates.bind(old.holder)
        rates.request(50f)
        rates.bind(current.holder)
        assertTrue(old.callbacks.isEmpty())
        rates.unbind(old.holder)
        rates.surfaceDestroyed(old.holder)
        rates.surfaceCreated(subtitle.holder)
        rates.surfaceChanged(old.holder, 0, 500, 300)
        rates.request(50f)
        rates.request(0f)
        assertFalse(current.callbacks.isEmpty())
        assertEquals(listOf("old" to 50f, "old" to 0f, "current" to 50f, "current" to 0f), writes)
    }

    @Test
    fun clearingBeforeReadinessPreventsAStaleHintAndInvalidFpsClearsOneActiveHint() {
        val video = Output("video")
        rates.bind(video.holder)
        rates.request(59.94f)
        rates.request(0f)
        ready = true
        rates.surfaceCreated(video.holder)
        assertTrue(writes.isEmpty())
        rates.request(25f)
        rates.request(Float.NaN)
        rates.request(Float.POSITIVE_INFINITY)
        rates.unbind(video.holder)
        assertEquals(listOf("video" to 25f, "video" to 0f), writes)
    }
}
