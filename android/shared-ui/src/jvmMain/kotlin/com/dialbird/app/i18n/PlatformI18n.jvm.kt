package com.dialbird.app.i18n

import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale

private val DAY_FIRST_LANGS = setOf("ar", "es", "fr", "hi", "pt")
private val DAY_FIRST_EN_REGIONS = setOf("AU", "GB", "IE", "IN", "NZ", "SG", "ZA")

actual object PlatformI18n {
    actual fun isRtlLocale(languageTag: String): Boolean {
        val tag = languageTag.trim()
        return if (tag.isEmpty()) {
            DialbirdLocales.isRtlLocale(Locale.getDefault())
        } else {
            DialbirdLocales.normalizeTag(tag) == "ar"
        }
    }

    actual fun bestDateTimePattern(
        languageTag: String,
        skeleton: String,
        fallbackPattern: String,
    ): String {
        val rawTag = languageTag.trim().replace('_', '-')
        val requestedLocale = if (
            rawTag.isEmpty() ||
            rawTag.equals("system", ignoreCase = true) ||
            rawTag.equals("default", ignoreCase = true)
        ) {
            Locale.getDefault()
        } else {
            Locale.forLanguageTag(rawTag)
        }
        val cleanRequested = requestedLocale.stripExtensions()
        val locale = DialbirdLocales.resolveLocaleForTag(cleanRequested.toLanguageTag())
        val lang = locale.language.lowercase(Locale.ROOT)
        // Extract region before resolveLocaleForTag normalizes en-GB/en-AU/etc. to regionless "en".
        val region = requestedLocale.country.ifBlank { Locale.getDefault().country }.uppercase(Locale.ROOT)
        val isDayFirst = lang in DAY_FIRST_LANGS || (lang == "en" && region in DAY_FIRST_EN_REGIONS)
        val patternLocale = if (region.isNotEmpty() && locale.country.isEmpty()) {
            runCatching {
                Locale.Builder().setLanguage(lang).setRegion(region).build()
            }.getOrDefault(locale)
        } else {
            locale
        }

        val pattern24 = "HH:mm"
        val pattern12 = if (lang == "zh") "ah:mm" else "h:mm a"
        val dayDatePattern = when {
            lang == "zh" -> "M月d日 EEE"
            lang == "pt" -> "EEE, d 'de' MMM"
            isDayFirst -> "EEE, d MMM"
            else -> "EEE, MMM d"
        }

        return when (skeleton) {
            "Hm" -> pattern24
            "hm" -> pattern12
            "Hmz" -> "$pattern24 z"
            "hmz" -> "$pattern12 z"
            "jm" -> runCatching {
                DateTimeFormatterBuilder.getLocalizedDateTimePattern(
                    null,
                    FormatStyle.SHORT,
                    IsoChronology.INSTANCE,
                    patternLocale,
                )
            }.getOrNull().orEmpty().ifBlank { fallbackPattern }
            "EEEMMMd" -> dayDatePattern
            "yMMMd" -> runCatching {
                DateTimeFormatterBuilder.getLocalizedDateTimePattern(
                    FormatStyle.MEDIUM,
                    null,
                    IsoChronology.INSTANCE,
                    patternLocale,
                )
            }.getOrNull().orEmpty().ifBlank { if (isDayFirst) "d MMM y" else "MMM d, yyyy" }
            "EEEMMMdHmz" -> if (lang == "zh") "$dayDatePattern $pattern24 z" else "$dayDatePattern, $pattern24 z"
            "EEEMMMdhmz" -> if (lang == "zh") "$dayDatePattern $pattern12 z" else "$dayDatePattern, $pattern12 z"
            else -> fallbackPattern
        }
    }

    actual fun bidiWrap(text: String, isRtl: Boolean): String {
        if (text.isEmpty()) return text
        // Wrap strong directional runs with FSI..PDI (U+2068..U+2069) on pure JVM when no ICU BidiFormatter is present.
        return if (isRtl) "\u2068$text\u2069" else text
    }
}
