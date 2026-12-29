package com.dialbird.app.player

import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.ui.anchoredBitmapStart
import com.dialbird.app.ui.subtitleBrightnessPercent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class SubtitleOutputRegressionTest {
    @Test
    fun liveHdrUpdatesResetForcedToneMappingWithoutClearingOtherFilters() {
        val modes = listOf(DoviProfile7Mode.CONVERT_TO_8_1, DoviProfile7Mode.PASS_RAW)
        for (mode in modes) {
            val options = mutableMapOf("vf" to "bwdif")
            options.putAll(AndroidMpvPlaybackEngine.liveHdrOptions(DoviProfile7Mode.FORCE_HDR10))
            assertEquals("bt.2446a", options["tone-mapping"])
            assertEquals("no", options["target-colorspace-hint"])
            options.putAll(AndroidMpvPlaybackEngine.liveHdrOptions(mode))
            assertEquals("auto", options["tone-mapping"])
            assertEquals("yes", options["target-colorspace-hint"])
            assertEquals("no", options["hdr-compute-peak"])
            assertEquals("bwdif", options["vf"])
        }
    }

    @Test
    fun mpvUsesSystemFontFilesWithoutFontconfigProbing() {
        val options = MpvOptionsBuilder.buildRuntimeMpvOptions(
            ResolvedPlaybackRequest(url = "https://example.com/sample.mp4", userAgent = "Dialbird test"),
            SlotPlaybackConfig(channelId = "sample"),
        )
        assertEquals("none", options["sub-font-provider"])
        assertEquals("/system/fonts", options["sub-fonts-dir"])
        assertEquals("Roboto", options["sub-font"])
    }

    @Test
    fun delayedBitmapTokensDistinguishEqualPlacementsAndExpireOnRetune() {
        val history = SubtitleBitmapHistory<String>(maxPixels = 10L, maxEntries = 3)
        val first = requireNotNull(history.retain("first", 4))
        val second = requireNotNull(history.retain("second", 5))
        val old = TextCue("", position = 0.5f, bitmapId = first)
        val next = old.copy(bitmapId = second)
        assertNotEquals(old, next)
        assertEquals("first", history[requireNotNull(old.bitmapId)])
        val newest = requireNotNull(history.retain("latest", 5))
        assertNull(history[first])
        assertEquals("second", history[second])
        assertEquals("latest", history[newest])
        assertNull(history.retain("over-budget", 11))
        history.clear()
        assertNull(history[second])
        assertNull(history[newest])
        assertNotEquals(first, history.retain("new playback", 5))
    }

    @Test
    fun bitmapQueueIsBoundedEvenForManyTinyImages() {
        val history = SubtitleBitmapHistory<Int>(maxPixels = 1_000L, maxEntries = 2)
        val old = requireNotNull(history.retain(1, 1))
        repeat(100) { history.retain(it, 1) }
        assertNull(history[old])
    }

    @Test
    fun oversizedDisplaySetIsReducedUniformlyAndNeverExceedsBudget() {
        val budget = PgsMergeSubtitleParserFactory.MAX_MERGED_PIXELS
        val size = requireNotNull(PgsMergeSubtitleParserFactory.boundedBitmapSize(3840, 2160, budget))
        assertTrue(size.first.toLong() * size.second in 1L..budget)
        assertEquals(16f / 9f, size.first.toFloat() / size.second, 0.002f)
        assertEquals(1920 to 1080, PgsMergeSubtitleParserFactory.boundedBitmapSize(1920, 1080, budget))
        assertEquals(1 to 1, PgsMergeSubtitleParserFactory.boundedBitmapSize(4096, 1, 1L))
        assertNull(PgsMergeSubtitleParserFactory.boundedBitmapSize(3840, 2160, 0L))
    }

    @Test
    fun bitmapPlacementAndDimmingRespectAnchorsAndDynamicRange() {
        assertEquals(90f, anchoredBitmapStart(90f, 40f, Cue.ANCHOR_TYPE_START), 0f)
        assertEquals(70f, anchoredBitmapStart(90f, 40f, Cue.ANCHOR_TYPE_MIDDLE), 0f)
        assertEquals(50f, anchoredBitmapStart(90f, 40f, Cue.ANCHOR_TYPE_END), 0f)
        assertEquals(100, subtitleBrightnessPercent("sdr", 45))
        assertEquals(100, subtitleBrightnessPercent("", 45))
        assertEquals(45, subtitleBrightnessPercent("HDR10", 45))
        assertEquals(45, subtitleBrightnessPercent("Dolby Vision", 45))
    }

    @Test
    fun pausedAssInvalidatesOnlyOnGeometryOrBrightnessChanges() {
        val controller = AssOverlayController()
        try {
            val initial = controller.renderRevision.value
            controller.setVideoSize(720, 576, 16f / 9f)
            assertEquals(initial + 1, controller.renderRevision.value)
            controller.setVideoSize(720, 576, 16f / 9f)
            assertEquals(initial + 1, controller.renderRevision.value)
            controller.setVideoSize(720, 576, 4f / 3f, cropToFill = true)
            assertEquals(initial + 2, controller.renderRevision.value)
            controller.setHdrBrightnessPercent(60)
            controller.setHdrBrightnessPercent(60)
            assertEquals(initial + 3, controller.renderRevision.value)
        } finally {
            controller.release()
        }
    }

    @Test
    fun assUsesOneUniformScaleForUhdAndCroppedAnamorphicFrames() {
        val uhd = assViewport(3840, 2160, 16f / 9f, fill = false)
        assertEquals(1920, uhd.width)
        assertEquals(1080, uhd.height)
        assertEquals(2f, uhd.scale, 0.001f)
        val crop = assViewport(1440, 1080, 16f / 9f, fill = true)
        assertEquals(1920, crop.width)
        assertEquals(1080, crop.height)
        assertEquals(-240f, crop.left, 0.001f)
        assertEquals(0f, crop.top, 0.001f)
    }
}
