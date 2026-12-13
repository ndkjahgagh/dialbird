package com.dialbird.app.windows.desktop

import java.awt.image.BufferedImage
import java.awt.image.MultiResolutionImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopPlayIconTest {
    @Test
    fun taskbarAndTrayShareNativeScaleVariants() {
        val icon = DesktopTrayManager.loadTrayAwtImage()
        assertSame(icon, DesktopTrayManager.loadTrayAwtImage())
        assertEquals(64, icon.getWidth(null))
        val source = icon as MultiResolutionImage
        for (size in listOf(16, 20, 24, 32, 40, 48, 64, 128, 256)) {
            val raster = source.getResolutionVariant(size.toDouble(), size.toDouble()) as BufferedImage
            assertEquals(size, raster.width)
            assertEquals(size, raster.height)
            assertEquals(0, raster.getRGB(0, 0) ushr 24)
            assertTrue(raster.getRGB(size / 4, size / 2) ushr 24 > 240)
            assertTrue(raster.getRGB(size * 46 / 112, size * 58 / 112) ushr 24 < 16)
        }
    }

    @Test
    fun packagedAndFallbackMarksHaveOpenEyeAndTriangle() {
        val variants = DesktopPlayIcon.image as MultiResolutionImage
        val packaged = variants.getResolutionVariant(64.0, 64.0) as BufferedImage
        for (icon in listOf(packaged, DesktopTrayManager.createFallbackTrayIcon())) {
            assertEquals(0, icon.getRGB(0, 0) ushr 24)
            assertEquals(0, icon.getRGB(44, 24) ushr 24)
            assertEquals(0, icon.getRGB(26, 33) ushr 24)
            assertEquals(0xFFFFB313.toInt(), icon.getRGB(16, 33))
            assertEquals(0xFFFFB313.toInt(), icon.getRGB(54, 30))
        }
    }
}
