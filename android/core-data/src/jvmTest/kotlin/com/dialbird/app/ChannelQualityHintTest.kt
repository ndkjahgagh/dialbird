package com.dialbird.app

import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.ChannelDirectoryPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class ChannelQualityHintTest {
    @Test
    fun importedRankingIsNotAPlaybackMeasurement() {
        for ((suffix, expected) in listOf(
            "" to "4K", " 24" to "4K24", " 50" to "4K50", " 60" to "4K60",
            " 59.94 fps" to "4K59.94", " Sports 60" to "4K", " 600" to "4K",
        )) {
            val title = "Sunrise Documentary Channel UHD$suffix"
            val metrics = SmartChannelMapper.detectQualityMetrics(title, "")
            assertEquals(2160, metrics.second)
            assertEquals(expected, ChannelDirectoryPolicy.formatChannelHint(metrics.second, title, ""))
        }
    }

    @Test
    fun explicitTitleWinsAndProviderFallbackDoesNotInventARate() {
        fun hint(title: String, tvgName: String = "") =
            ChannelDirectoryPolicy.formatChannelHint(1080, title, tvgName)
        assertEquals("FHD", hint("RAW Sports FHD"))
        assertEquals("FHD50", hint("Sports 50FPS", "Sports 60 FPS"))
        assertEquals("FHD60", hint("Sports", "Sports 1080p60"))
        assertEquals("FHD", hint("News Channel 60"))
        assertEquals("FHD", hint("News 59.60 FPS"))
        assertEquals("", ChannelDirectoryPolicy.formatChannelHint(0, "No resolution", ""))
    }
}
