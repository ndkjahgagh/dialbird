package com.dialbird.app.data

import java.io.File
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale

internal actual fun platformElapsedRealtimeMs(): Long = System.nanoTime() / 1_000_000L

private fun dayFirstLocale(locale: Locale): Boolean {
    val lang = locale.language.lowercase(Locale.ROOT)
    val country = locale.country.uppercase(Locale.ROOT)
    return when {
        country == "US" -> false
        lang in setOf("zh", "ja", "ko") -> false
        else -> true
    }
}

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
        "EEEMMMd", "EEEEMMMd" -> when {
            locale.language.lowercase(Locale.ROOT) in setOf("zh", "ja", "ko") -> "MMM d (EEE)"
            dayFirstLocale(locale) -> "EEE, d MMM"
            else -> "EEE, MMM d"
        }
        "EEEMMMdjm" -> {
            val time = DateTimeFormatterBuilder.getLocalizedDateTimePattern(null, FormatStyle.SHORT, IsoChronology.INSTANCE, locale)
            val date = if (dayFirstLocale(locale)) "EEE, d MMM" else "EEE, MMM d"
            "$date, $time"
        }
        "MMMd" -> when {
            locale.language.lowercase(Locale.ROOT) in setOf("zh", "ja", "ko") -> "MMM d"
            dayFirstLocale(locale) -> "d MMM"
            else -> "MMM d"
        }
        "yMMMd" -> DateTimeFormatterBuilder.getLocalizedDateTimePattern(
            FormatStyle.MEDIUM,
            null,
            IsoChronology.INSTANCE,
            locale,
        )
        else -> null
    }

private val cachedLocalHostName: String by lazy {
    val fromEnv = System.getenv("COMPUTERNAME")?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv("HOSTNAME")?.trim()?.takeIf { it.isNotEmpty() }
    if (fromEnv != null) return@lazy fromEnv
    val etcHostname = runCatching {
        val f = File("/etc/hostname")
        if (f.isFile && f.length() in 1L..256L) f.readText(Charsets.UTF_8).lineSequence().firstOrNull()?.trim() else null
    }.getOrNull()?.takeIf { it.isNotEmpty() }
    etcHostname.orEmpty()
}

internal actual fun platformDeviceLabel(): String {
    val host = cachedLocalHostName
    val os = runCatching { System.getProperty("os.name").orEmpty().trim() }.getOrDefault("")
    return when {
        host.isNotEmpty() -> "Dialbird ($host)".take(40)
        os.isNotEmpty() -> "Dialbird ($os)".take(40)
        else -> "Dialbird DVR"
    }
}
