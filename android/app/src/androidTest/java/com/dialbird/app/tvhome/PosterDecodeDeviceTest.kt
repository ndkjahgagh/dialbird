package com.dialbird.app.tvhome

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.media.ExifInterface
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PosterDecodeDeviceTest {
    @Test
    fun missingPosterServesTheOriginalWebpOnFirstAndRepeatedReads() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // Resources.openRawResource also accepts file-backed drawables, including WebP.
        @Suppress("ResourceType")
        val expected = context.resources.openRawResource(com.dialbird.app.R.drawable.dialbird_banner)
            .use { it.readBytes() }
        assertEquals("RIFF", expected.decodeToString(0, 4))
        assertEquals("WEBP", expected.decodeToString(8, 12))
        val uri = TvPosterContentProvider.uriFor(context, "0".repeat(64) + ".webp")
        assertEquals("image/webp", context.contentResolver.getType(uri))
        repeat(2) {
            val actual = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
            assertArrayEquals(expected, actual)
        }
    }

    @Test
    fun corruptThenWideGamutRotatedJpegDecodesInDisplayOrientationAndSrgb() {
        assertTrue(runCatching { TvPosterCache.decodePoster(byteArrayOf(0, 1, 2)) }.isFailure)
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val file = File.createTempFile("poster-orientation-", ".jpg", cache)
        val image = Bitmap.createBitmap(960, 480, Bitmap.Config.ARGB_8888, false,
            ColorSpace.get(ColorSpace.Named.DISPLAY_P3))
        try {
            image.eraseColor(Color.BLUE)
            android.graphics.Canvas(image).drawRect(0f, 0f, 480f, 480f,
                android.graphics.Paint().apply { color = Color.RED })
            file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val decoded = TvPosterCache.decodePoster(file.readBytes())
            try {
                assertEquals(180, decoded.width)
                assertEquals(360, decoded.height)
                assertTrue(decoded.colorSpace?.isSrgb == true)
                assertTrue(Color.red(decoded.getPixel(90, 40)) > 200)
                assertTrue(Color.blue(decoded.getPixel(90, 320)) > 200)
            } finally {
                decoded.recycle()
            }
        } finally {
            image.recycle()
            file.delete()
        }
    }
}
