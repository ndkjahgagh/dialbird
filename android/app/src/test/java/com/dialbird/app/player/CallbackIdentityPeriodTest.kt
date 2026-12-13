package com.dialbird.app.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaPeriod
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

@UnstableApi
class CallbackIdentityPeriodTest {
    @Test
    fun mergingParentReceivesItsRegisteredPeriodEvenWhenInnerPeriodFiresCallbacks() {
        var childCallback: MediaPeriod.Callback? = null
        var preparedAtUs = -1L
        var seekAtUs = -1L
        val child = Proxy.newProxyInstance(
            MediaPeriod::class.java.classLoader,
            arrayOf(MediaPeriod::class.java),
        ) { _, method, args ->
            when (method.name) {
                "prepare" -> {
                    childCallback = args!![0] as MediaPeriod.Callback
                    preparedAtUs = args[1] as Long
                    null
                }
                "seekToUs" -> {
                    seekAtUs = args!![0] as Long
                    seekAtUs - 250L
                }
                "toString" -> "child"
                else -> error("Unexpected period call ${method.name}")
            }
        } as MediaPeriod

        // The HDR wrapper forwards prepare unchanged, so the callback sees the inner child.
        val hdr = object : MediaPeriod by child {}
        val registered = CallbackIdentityPeriod(hdr)
        val prepared = mutableListOf<MediaPeriod>()
        val loading = mutableListOf<MediaPeriod>()
        registered.prepare(object : MediaPeriod.Callback {
            override fun onPrepared(mediaPeriod: MediaPeriod) {
                prepared.add(mediaPeriod)
            }

            override fun onContinueLoadingRequested(source: MediaPeriod) {
                loading.add(source)
            }
        }, 12_345_000L)

        assertSame(hdr, registered.delegate)
        assertEquals(12_345_000L, preparedAtUs)
        val callback = checkNotNull(childCallback)
        callback.onPrepared(child)
        callback.onContinueLoadingRequested(child)
        assertSame(registered, prepared.single())
        assertSame(registered, loading.single())

        assertEquals(23_999_750L, registered.seekToUs(24_000_000L))
        assertEquals(24_000_000L, seekAtUs)
    }
}
