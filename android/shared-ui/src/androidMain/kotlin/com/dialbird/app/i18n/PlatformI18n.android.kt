package com.dialbird.app.i18n

import android.text.format.DateFormat
import android.view.View
import androidx.core.text.BidiFormatter
import androidx.core.text.TextUtilsCompat
import java.util.Locale

actual object PlatformI18n {
    private fun resolveAndroidLocale(languageTag: String): Locale {
        val tag = languageTag.trim()
        return if (tag.isEmpty() || tag.equals("system", ignoreCase = true) || tag.equals("default", ignoreCase = true)) {
            Locale.getDefault()
        } else {
            Locale.forLanguageTag(tag)
        }
    }

    actual fun isRtlLocale(languageTag: String): Boolean = runCatching {
        val locale = resolveAndroidLocale(languageTag)
        TextUtilsCompat.getLayoutDirectionFromLocale(locale) == View.LAYOUT_DIRECTION_RTL
    }.getOrDefault(false)

    actual fun bestDateTimePattern(
        languageTag: String,
        skeleton: String,
        fallbackPattern: String,
    ): String = runCatching {
        val locale = resolveAndroidLocale(languageTag)
        DateFormat.getBestDateTimePattern(locale, skeleton)
    }.getOrNull().orEmpty().ifBlank { fallbackPattern }

    actual fun bidiWrap(text: String, isRtl: Boolean): String {
        if (text.isEmpty()) return text
        return runCatching {
            BidiFormatter.getInstance(isRtl).unicodeWrap(text)
        }.getOrElse {
            if (isRtl) "\u2068$text\u2069" else text
        }
    }
}
