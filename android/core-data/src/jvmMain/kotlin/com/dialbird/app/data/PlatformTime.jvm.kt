package com.dialbird.app.data

import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale

internal actual fun platformElapsedRealtimeMs(): Long = System.nanoTime() / 1_000_000L

internal actual fun platformBestDateTimePattern(locale: Locale, skeleton: String): String? =
    when (skeleton) {
        "jm" -> DateTimeFormatterBuilder.getLocalizedDateTimePattern(
            null,
            FormatStyle.SHORT,
            IsoChronology.INSTANCE,
            locale,
        )
        "hmma" -> "h:mm a"
        "Hm" -> "HH:mm"
        "EEEMMMd", "EEEEMMMd" -> "EEE, MMM d"
        "MMMd" -> "MMM d"
        else -> null
    }

internal actual fun platformDeviceLabel(): String {
    val host = runCatching { java.net.InetAddress.getLocalHost().hostName?.trim().orEmpty() }.getOrDefault("")
    val os = runCatching { System.getProperty("os.name").orEmpty().trim() }.getOrDefault("")
    return when {
        host.isNotEmpty() -> "Dialbird ($host)".take(40)
        os.isNotEmpty() -> "Dialbird ($os)".take(40)
        else -> "Dialbird DVR"
    }
}
