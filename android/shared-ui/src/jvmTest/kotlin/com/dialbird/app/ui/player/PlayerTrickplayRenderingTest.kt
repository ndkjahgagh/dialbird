package com.dialbird.app.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import com.dialbird.app.JellyfinTrickplayTileSpec
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class PlayerTrickplayRenderingTest {
    private fun calibrationSheet(): ByteArray {
        val image = BufferedImage(160, 90, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val color = when {
                y < 9 && x < 16 -> 0xff0000
                y >= 81 && x >= 144 -> 0x0000ff
                else -> 0x00ff00
            }
            image.setRGB(x, y, color)
        }
        return ByteArrayOutputStream().use { out ->
            check(ImageIO.write(image, "png", out))
            out.toByteArray()
        }
    }

    @Test
    fun sheetIsDecodedOnceAndPrivateFramesStayInTheirOriginalSessionDuringDebounce() = runComposeUiTest {
        val image = calibrationSheet()
        val requests = CopyOnWriteArrayList<String>()
        val loader = ImageLoader.Builder(PlatformContext.INSTANCE)
            .components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                        requests += chain.request.data.toString()
                        return chain.withRequest(chain.request.newBuilder().data(image).build()).proceed()
                    }
                })
            }
            .build()
        val sheet = JellyfinTrickplayTileSpec(
            imageUrl = "offline-sheet", authHeaderValue = "", allowPrivateLan = false,
            column = 0, row = 0, tileWidthPx = 16, tileHeightPx = 9,
            gridColumns = 10, gridRows = 10, sessionOnly = false,
        )
        var tile by mutableStateOf(sheet)
        var scope by mutableStateOf("original-session")
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.testTag("trickplay")) {
                    JellyfinTrickplayTilePreview(tile, loader, scope)
                }
            }
        }
        val node = onNodeWithTag("trickplay")
        fun pixel(x: Int = 80, y: Int = 45): Color {
            val pixels = node.captureToImage().toPixelMap()
            assertEquals(160, pixels.width)
            assertEquals(90, pixels.height)
            return pixels[x, y]
        }
        try {
            waitUntil(timeoutMillis = 5_000) { pixel() == Color.Red }
            for ((index, color) in listOf(99 to Color.Blue, 48 to Color.Green, 0 to Color.Red)) {
                runOnIdle { tile = sheet.copy(row = index / 10, column = index % 10) }
                waitForIdle()
                assertEquals(color, pixel())
            }
            assertEquals(listOf("offline-sheet"), requests.toList())
            runOnIdle {
                tile = sheet.copy(
                    imageUrl = "offline-private", sessionOnly = true,
                    gridColumns = 1, gridRows = 1, tileWidthPx = 160, tileHeightPx = 90,
                )
            }
            mainClock.advanceTimeBy(180)
            waitUntil(timeoutMillis = 5_000) { pixel() == Color.Green }
            mainClock.autoAdvance = false
            repeat(8) { step ->
                runOnIdle { tile = tile.copy(imageUrl = "offline-frame-$step") }
                mainClock.advanceTimeBy(32)
                assertEquals(Color.Green, pixel())
            }
            assertEquals(listOf("offline-sheet", "offline-private"), requests.toList())
            runOnIdle { scope = "second-session" }
            mainClock.advanceTimeBy(32)
            assertNotEquals(Color.Green, pixel())
            mainClock.autoAdvance = true
            mainClock.advanceTimeBy(180)
            waitUntil(timeoutMillis = 5_000) { pixel() == Color.Green }
            assertEquals(listOf("offline-sheet", "offline-private", "offline-frame-7"), requests.toList())
        } finally {
            mainClock.autoAdvance = true
            loader.shutdown()
        }
    }
}
