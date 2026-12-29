package com.dialbird.app.ui

import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.QrMatrix
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QrComposeTest {
    @Test
    fun resizedRunsMatchAnIndependentEncodingAtEachDisplaySize() {
        for (payload in listOf("https://192.168.1.10:8443", "https://[fd00::1]:8443/editor?lang=zh-CN")) {
            for (sourceSize in listOf(220, 320)) {
                val source = assertNotNull(LanOnboardingServer.generateQrMatrix(payload, sourceSize))
                for (size in listOf(144, 192, 219, 320, 384)) {
                    val expected = assertNotNull(LanOnboardingServer.generateQrMatrix(payload, size))
                    val actual = rasterize(source, size + 32, size)
                    for (y in 0 until size) {
                        for (x in 0 until size + 32) {
                            val dark = x in 16 until size + 16 && expected[x - 16, y]
                            if (dark != actual[x, y]) {
                                assertEquals(dark, actual[x, y], "Resized $sourceSize to $size at ($x, $y)")
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun emptyAndTinyTargetsAreSafeAndRawMatrixRunsDoNotBleed() {
        val blank = QrMatrix(0, 0, BooleanArray(0))
        assertTrue(rasterize(blank, 40, 40).bits.none { it })
        val raw = QrMatrix(3, 3, booleanArrayOf(true, true, false, false, true, false, true, false, true))
        assertEquals(raw, rasterize(raw, 3, 3))
        assertTrue(rasterize(raw, 0, 1).bits.isEmpty())
        val source = assertNotNull(LanOnboardingServer.generateQrMatrix("https://example.test", 220))
        rasterize(source, 17, 17)
    }

    private fun rasterize(source: QrMatrix, width: Int, height: Int): QrMatrix {
        val pixels = BooleanArray(width * height)
        source.forEachQrRun(width, height) { left, top, right, bottom ->
            assertTrue(left >= 0 && left < right && right <= width)
            assertTrue(top >= 0 && top < bottom && bottom <= height)
            for (y in top until bottom) {
                for (x in left until right) {
                    val index = y * width + x
                    assertTrue(!pixels[index], "Overlapping dark runs")
                    pixels[index] = true
                }
            }
        }
        return QrMatrix(width, height, pixels)
    }
}
