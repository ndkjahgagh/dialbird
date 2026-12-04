package com.dialbird.app.data

import android.os.Build
import android.text.format.DateFormat
import java.util.Locale

internal actual fun platformElapsedRealtimeMs(): Long =
    runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

internal actual fun platformBestDateTimePattern(locale: Locale, skeleton: String): String? =
    runCatching { DateFormat.getBestDateTimePattern(locale, skeleton) }.getOrNull()

internal actual fun platformDeviceLabel(): String {
    val model = runCatching { Build.MODEL.orEmpty().trim() }.getOrDefault("")
    val brand = runCatching { Build.BRAND.orEmpty().trim() }.getOrDefault("")
    return when {
        model.isNotEmpty() && brand.isNotEmpty() && !model.startsWith(brand, ignoreCase = true) ->
            "$brand $model".take(40)
        model.isNotEmpty() -> model.take(40)
        else -> "Dialbird TV"
    }
}
