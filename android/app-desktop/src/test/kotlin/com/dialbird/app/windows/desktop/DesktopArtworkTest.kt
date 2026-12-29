package com.dialbird.app.windows.desktop

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopArtworkTest {
    private val output: File
        get() = File(requireNotNull(System.getProperty("dialbird.test.artworkDir")))

    @Test
    fun windowsLogosHaveAllFiveNativeScalesAndAStableDarkPlate() {
        val tiles = output.resolve("msix/Assets")
        val names = mapOf(
            "Square44x44Logo" to (44 to 44),
            "StoreLogo" to (50 to 50),
            "Square150x150Logo" to (150 to 150),
            "Wide310x150Logo" to (310 to 150),
        )
        for ((name, size) in names) {
            for (scale in listOf(100, 125, 150, 200, 400)) {
                val icon = ImageIO.read(tiles.resolve("$name.scale-$scale.png"))
                assertEquals((size.first * scale + 50) / 100, icon.width)
                assertEquals((size.second * scale + 50) / 100, icon.height)
                verifyPlate(icon)
            }
        }
        val linux = ImageIO.read(output.resolve("DialbirdDesktop.png"))
        assertEquals(512, linux.width)
        verifyPlate(linux)
    }

    private fun verifyPlate(icon: BufferedImage) {
        val x = icon.width / 2
        val y = icon.height / 2
        assertEquals(0xFF0B141C.toInt(), icon.getRGB(x, icon.height / 16))
        assertEquals(0xFF52D1E8.toInt(), icon.getRGB(x - icon.height / 5, y))
        assertEquals(0xFF0B141C.toInt(), icon.getRGB(x - icon.height / 16, y))
    }

    @Test
    fun windowsIconDirectoryPointsToDecodableNativeImages() {
        val bytes = output.resolve("DialbirdDesktop.ico").readBytes()
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, data.short.toInt())
        assertEquals(1, data.short.toInt())
        val sizes = DesktopPlayIcon.windowIcons.map { it.getWidth(null) }
        assertEquals(sizes.size, data.short.toInt())
        for (size in sizes) {
            assertEquals(size and 255, data.get().toInt() and 255)
            assertEquals(size and 255, data.get().toInt() and 255)
            data.position(data.position() + 6)
            val length = data.int
            val offset = data.int
            val decoded = ImageIO.read(ByteArrayInputStream(bytes, offset, length))
            assertEquals(size, decoded.width)
            assertEquals(size, decoded.height)
        }
    }

    @Test
    fun macIconContainsStandardAndRetinaChunksWithNativePngPayloads() {
        val bytes = output.resolve("DialbirdDesktop.icns").readBytes()
        val data = ByteBuffer.wrap(bytes)
        assertEquals(0x69636E73, data.int)
        assertEquals(bytes.size, data.int)
        val sizes = mutableMapOf<String, Int>()
        while (data.hasRemaining()) {
            val tag = String(bytes, data.position(), 4, Charsets.US_ASCII)
            data.position(data.position() + 4)
            val length = data.int - 8
            assertTrue(length in 1..data.remaining())
            val decoded = ImageIO.read(ByteArrayInputStream(bytes, data.position(), length))
            sizes[tag] = decoded.width
            data.position(data.position() + length)
        }
        assertEquals(16, sizes["icp4"])
        assertEquals(32, sizes["ic11"])
        assertEquals(512, sizes["ic09"])
        assertEquals(1024, sizes["ic10"])
    }

    @Test
    fun nativeTrayAndWindowMarksRetainAnExteriorRimAtEveryDpi() {
        for (variant in DesktopPlayIcon.windowIcons) {
            val icon = variant as BufferedImage
            val row = icon.height / 2
            val edge = (0 until icon.width / 4).map { icon.getRGB(it, row) }
            assertTrue("No dark rim at ${icon.width}px", edge.any { (it ushr 24) > 100 && (it and 255) < 150 })
        }
    }

    @Test
    fun trayBidiWrappingIsLimitedToRtlMenusAndKeepsDvrCounts() {
        val raw = DesktopTrayAndDialogStrings.forLanguageTag("ar")
        val ar = DesktopTrayAndDialogStrings.forTray("ar")
        assertEquals("\u200F\u2067${raw.openApp}\u2069\u200F", ar.openApp)
        assertEquals("\u200F\u2067${raw.dvrRecordingFmt(2, 4)}\u2069\u200F", ar.dvrRecordingFmt(2, 4))
        assertEquals(raw.selectDvrFolderTitle, ar.selectDvrFolderTitle)
        val english = DesktopTrayAndDialogStrings.forLanguageTag("en-US")
        assertEquals(english.openApp, DesktopTrayAndDialogStrings.forTray("en-US").openApp)
    }
}
