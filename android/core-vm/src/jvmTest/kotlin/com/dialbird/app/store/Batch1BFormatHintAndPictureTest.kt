package com.dialbird.app.store

import com.dialbird.app.player.PictureAdjustments
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.StreamFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Batch1BFormatHintAndPictureTest {

    @Test
    fun streamFormatHintCacheHandlesTtlLruAndInvalidation() {
        var nowMs = 10_000L
        val cache = StreamFormatHintCache(maxEntries = 2, ttlMs = 30_000L, clockMs = { nowMs })

        // AUTO is ignored
        cache.put("ch_auto", "src1", StreamFormat.AUTO, flipXtreamUrl = false)
        assertNull(cache.get("ch_auto"))

        cache.put("ch1", "src1", StreamFormat.HLS, flipXtreamUrl = true)
        val hit = cache.get("ch1")
        assertNotNull(hit)
        assertEquals(StreamFormat.HLS, hit?.format)
        assertTrue(hit?.flipXtreamUrl == true)

        cache.put("ch2", "src1", StreamFormat.PROGRESSIVE_TS, flipXtreamUrl = false)
        cache.put("ch3", "src2", StreamFormat.HLS, flipXtreamUrl = false)
        assertNull(cache.get("ch1")) // evicted by LRU bound=2
        assertNotNull(cache.get("ch2"))
        assertNotNull(cache.get("ch3"))

        cache.invalidateSource("src1")
        assertNull(cache.get("ch2"))
        assertNotNull(cache.get("ch3"))

        nowMs += 30_000L
        assertNull(cache.get("ch3"))
    }

    @Test
    fun rememberedPlayerExpiresSoonerThanARememberedFormat() {
        var nowMs = 0L
        val cache = StreamFormatHintCache(clockMs = { nowMs })
        cache.put("format", "src1", StreamFormat.HLS, flipXtreamUrl = false)
        cache.put("player", "src1", StreamFormat.AUTO, flipXtreamUrl = false, engine = PlaybackEnginePreference.COMPATIBILITY)
        assertEquals(PlaybackEnginePreference.COMPATIBILITY, cache.get("player")?.engine)

        nowMs = StreamFormatHintCache.ENGINE_TTL_MS
        assertNull(cache.get("player"))
        assertNotNull(cache.get("format"))
    }

    @Test
    fun pictureAdjustmentsNormalizeHueAndUnifiedSharpenBounds() {
        assertTrue(PictureAdjustments.DEFAULT.isDefault)
        val clamped = PictureAdjustments(
            contrast = 140,
            brightness = -150,
            saturation = 15,
            gamma = -200,
            hue = 199,
            sharpen = 3.5f,
        ).normalized()
        assertFalse(clamped.isDefault)
        assertEquals(100, clamped.contrast)
        assertEquals(-100, clamped.brightness)
        assertEquals(15, clamped.saturation)
        assertEquals(-100, clamped.gamma)
        assertEquals(100, clamped.hue)
        assertEquals(PictureAdjustments.MAX_SHARPEN, clamped.sharpen, 0.001f)
        assertEquals(0f, PictureAdjustments(sharpen = Float.NaN).normalized().sharpen, 0.001f)
    }
}
