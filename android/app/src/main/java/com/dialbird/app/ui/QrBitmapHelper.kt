package com.dialbird.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import com.dialbird.app.data.config.QrMatrix

fun QrMatrix.toAndroidBitmap(): Bitmap? = runCatching {
    val pixels = IntArray(width * height) { idx ->
        if (bits[idx]) Color.BLACK else Color.WHITE
    }
    Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}.getOrNull()
