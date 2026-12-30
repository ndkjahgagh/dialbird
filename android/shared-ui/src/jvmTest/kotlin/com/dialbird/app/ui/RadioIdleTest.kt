package com.dialbird.app.ui
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.ui.theme.*
import com.dialbird.app.ui.player.PlayerRadioStationOverlay
import java.util.Locale
import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class RadioIdleTest {
    @Test fun stationFadesToBlackAndReturnsOnActivity() = runDesktopComposeUiTest(width = 480, height = 220) {
        val idle = mutableStateOf(false)
        val channel = ChannelEntity("station", "test", "https://example.invalid", title = "Radio", bucket = "Radio")
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                Box(Modifier.fillMaxSize()) {
                    PlayerRadioStationOverlay(channel, "Morning", "", true, false, idle.value)
                }
            }
        }
        fun litPixels(): Int {
            waitForIdle()
            val pixels = onRoot().captureToImage().toPixelMap()
            var count = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                if (pixels[x, y].toArgb() != 0xff000000.toInt()) count++
            }
            return count
        }
        assertTrue(litPixels() > 0)
        runOnIdle { idle.value = true }
        mainClock.advanceTimeBy(1000)
        assertEquals(0, litPixels())
        runOnIdle { idle.value = false }
        assertTrue(litPixels() > 0)
    }
}
