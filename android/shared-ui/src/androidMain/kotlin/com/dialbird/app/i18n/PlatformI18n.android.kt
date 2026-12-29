package com.dialbird.app.i18n

import android.text.format.DateFormat

actual object PlatformI18n {
    actual fun isRtlLocale(languageTag: String): Boolean =
        DialbirdLocales.isRtlLocale(DialbirdLocales.requestedLocale(languageTag))

    actual fun bestDateTimePattern(
        languageTag: String,
        skeleton: String,
        fallbackPattern: String,
    ): String = runCatching {
        val locale = DialbirdLocales.resourceLocale(DialbirdLocales.requestedLocale(languageTag))
        DateFormat.getBestDateTimePattern(locale, skeleton)
    }.getOrNull().orEmpty().ifBlank { fallbackPattern }

    actual fun bidiWrap(text: String, isRtl: Boolean): String =
        if (isRtl && text.isNotEmpty()) "\u2068$text\u2069" else text
}
