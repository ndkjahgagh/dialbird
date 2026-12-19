package com.dialbird.app.windows.desktop

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Image
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/** One cached AWT icon for the main window, pop-outs and system tray on Windows and Linux. */
internal object DesktopPlayIcon {
    private const val BASE_SIZE = 64

    val image: Image by lazy {
        val base = runCatching {
            javaClass.getResourceAsStream("/dialbird_tray.png")?.use { ImageIO.read(it) }
        }.getOrNull()?.takeIf { it.width == BASE_SIZE && it.height == BASE_SIZE }
        val sizes = intArrayOf(16, 20, 24, 32, 40, 48, BASE_SIZE, 128, 256)
        val variants = sizes.map { if (it == BASE_SIZE && base != null) base else render(it) }
        BaseMultiResolutionImage(sizes.indexOf(BASE_SIZE), *variants.toTypedArray())
    }

    /** Dialbird-Play.svg, 112-unit viewBox. Also works without resources, fonts or a display. */
    fun render(size: Int): BufferedImage {
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            graphics.scale(size / 112.0, size / 112.0)
            graphics.color = Color(0x52D1E8)
            graphics.fill(Path2D.Double(Path2D.WIND_EVEN_ODD).apply {
                moveTo(48.0, 26.2)
                curveTo(74.0, 26.2, 86.0, 27.1, 88.5, 43.6)
                lineTo(102.5, 50.2)
                quadTo(106.8, 52.4, 102.6, 55.2)
                lineTo(88.8, 62.2)
                curveTo(88.6, 84.8, 83.2, 89.9, 50.0, 89.9)
                curveTo(15.5, 89.9, 10.6, 84.4, 10.6, 58.9)
                curveTo(10.6, 33.4, 15.2, 26.2, 48.0, 26.2)
                closePath()
                moveTo(36.3, 48.0)
                curveTo(36.3, 43.8, 39.8, 41.8, 43.4, 44.0)
                lineTo(61.3, 54.7)
                quadTo(67.8, 58.7, 61.3, 62.7)
                lineTo(43.4, 73.4)
                curveTo(39.8, 75.6, 36.3, 73.7, 36.3, 69.4)
                closePath()
                append(Ellipse2D.Double(72.2, 37.2, 9.8, 9.8), false)
            })
            graphics.stroke = BasicStroke(7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            graphics.draw(Path2D.Double().apply {
                moveTo(11.6, 18.9)
                lineTo(32.5, 31.8)
                lineTo(22.0, 7.6)
            })
            graphics.stroke = BasicStroke(6.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            graphics.draw(Path2D.Double().apply {
                moveTo(34.5, 87.0)
                lineTo(28.7, 104.7)
                moveTo(21.0, 101.1)
                lineTo(30.9, 96.4)
                lineTo(38.6, 101.4)
                moveTo(63.4, 87.0)
                lineTo(69.6, 104.7)
                moveTo(60.1, 101.6)
                lineTo(66.7, 96.4)
                lineTo(77.1, 101.3)
            })
        } finally {
            graphics.dispose()
        }
        return image
    }
}
