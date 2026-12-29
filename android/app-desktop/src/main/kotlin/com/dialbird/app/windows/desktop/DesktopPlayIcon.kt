package com.dialbird.app.windows.desktop

import java.awt.Image
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage

/** Cache native-size rasters once. AWT window peers select from a list, tray peers need a multi-resolution image. */
internal object DesktopPlayIcon {
    private const val BASE_SIZE = 64
    private val sizes = intArrayOf(16, 20, 24, 32, 40, 48, BASE_SIZE, 128, 256)

    val windowIcons: List<Image> by lazy { sizes.map(::render) }
    val image: Image by lazy {
        BaseMultiResolutionImage(sizes.indexOf(BASE_SIZE), *windowIcons.toTypedArray())
    }

    fun render(size: Int): BufferedImage = DesktopMark.render(size, size, false)
}
