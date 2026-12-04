package com.dialbird.app.i18n

import java.awt.ComponentOrientation
import java.util.Locale

actual object PlatformI18n {
    actual fun isRtlLocale(languageTag: String): Boolean = runCatching {
        val locale = Locale.forLanguageTag(languageTag)
        !ComponentOrientation.getOrientation(locale).isLeftToRight
    }.getOrDefault(false)

    actual fun bestDateTimePattern(
        languageTag: String,
        skeleton: String,
        fallbackPattern: String,
    ): String = when (skeleton) {
        "Hm" -> "HH:mm"
        "hm" -> "h:mm a"
        "EEEMMMd" -> "EEE, MMM d"
        "yMMMd" -> "MMM d, yyyy"
        "EEEMMMdHmz" -> "EEE, MMM d, HH:mm z"
        "EEEMMMdhmz" -> "EEE, MMM d, h:mm a z"
        else -> fallbackPattern
    }

    actual fun bidiWrap(text: String, isRtl: Boolean): String {
        if (text.isEmpty()) return text
        // Wrap strong directional runs with FSI..PDI (U+2068..U+2069) on pure JVM when no ICU BidiFormatter is present.
        return if (isRtl) "\u2068$text\u2069" else text
    }
}
