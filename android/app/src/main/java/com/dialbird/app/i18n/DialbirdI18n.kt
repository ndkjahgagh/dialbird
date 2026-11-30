package com.dialbird.app.i18n

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.text.format.DateFormat
import android.view.View
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.core.text.BidiFormatter
import androidx.core.text.TextUtilsCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class SupportedLocale(
    val tag: String,
    val endonym: String,
    val isRtl: Boolean = false,
    val needsSystemFont: Boolean = false,
)

object DialbirdLocales {
    const val SYSTEM_TAG = ""

    val SUPPORTED: List<SupportedLocale> = listOf(
        SupportedLocale(tag = "en", endonym = "English", isRtl = false, needsSystemFont = false),
        SupportedLocale(tag = "es", endonym = "Español", isRtl = false, needsSystemFont = false),
        SupportedLocale(tag = "zh-CN", endonym = "简体中文", isRtl = false, needsSystemFont = true),
        SupportedLocale(tag = "hi", endonym = "हिन्दी", isRtl = false, needsSystemFont = true),
        SupportedLocale(tag = "ar", endonym = "العربية", isRtl = true, needsSystemFont = true),
        SupportedLocale(tag = "pt-BR", endonym = "Português (Brasil)", isRtl = false, needsSystemFont = false),
        SupportedLocale(tag = "fr", endonym = "Français", isRtl = false, needsSystemFont = false),
    )

    private val RTL_LANGS = setOf("ar", "he", "iw", "fa", "ur", "ps", "sd", "yi", "ug", "dv")
    private val SYSTEM_FONT_LANGS = setOf("zh", "hi", "ar", "ja", "ko", "th", "he", "iw", "fa", "ur")

    fun byTag(tag: String): SupportedLocale? {
        val normalized = normalizeTag(tag)
        if (normalized.isEmpty()) return null
        return SUPPORTED.firstOrNull { it.tag == normalized }
    }

    fun normalizeTag(raw: String): String {
        val cleaned = raw.trim().replace('_', '-')
        if (cleaned.isEmpty()) return SYSTEM_TAG
        val low = cleaned.lowercase(Locale.ROOT)
        return when {
            low == "system" || low == "default" -> SYSTEM_TAG
            low == "en" || low.startsWith("en-") -> "en"
            low == "es" || low.startsWith("es-") -> "es"
            low == "zh" || low == "zh-cn" || low == "zh-hans" || low == "zh-hans-cn" ||
                low == "zh-sg" || low == "zh-hans-sg" || low.startsWith("zh-hans-") -> "zh-CN"
            low == "hi" || low.startsWith("hi-") -> "hi"
            low == "ar" || low.startsWith("ar-") -> "ar"
            low == "pt" || low == "pt-br" -> "pt-BR"
            low == "fr" || low.startsWith("fr-") -> "fr"
            else -> SYSTEM_TAG
        }
    }

    fun activeLocale(context: Context): Locale {
        val appLocales = runCatching { AppCompatDelegate.getApplicationLocales() }.getOrNull()
        if (appLocales != null && !appLocales.isEmpty) {
            appLocales[0]?.let { return it }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val storedTag = AppLocaleContext.readStoredTag(context)
            if (storedTag.isNotEmpty()) {
                return Locale.forLanguageTag(storedTag)
            }
        }
        val configLocale = runCatching {
            val locales = context.resources.configuration.locales
            if (!locales.isEmpty) locales[0] else null
        }.getOrNull()
        return configLocale ?: Locale.getDefault()
    }

    fun isRtlLocale(locale: Locale): Boolean {
        val lang = locale.language.lowercase(Locale.ROOT)
        if (lang in RTL_LANGS) return true
        return runCatching {
            TextUtilsCompat.getLayoutDirectionFromLocale(locale) == View.LAYOUT_DIRECTION_RTL
        }.getOrDefault(false)
    }

    fun needsSystemFont(locale: Locale): Boolean {
        val lang = locale.language.lowercase(Locale.ROOT)
        return lang in SYSTEM_FONT_LANGS
    }
}

sealed interface UiText {
    data class Res(
        @StringRes val id: Int,
        val args: List<Any> = emptyList(),
    ) : UiText {
        companion object {
            fun of(@StringRes id: Int, vararg args: Any): Res = Res(id, args.toList())
        }
    }

    data class Plural(
        @PluralsRes val id: Int,
        val quantity: Int,
        val args: List<Any> = emptyList(),
    ) : UiText {
        companion object {
            fun of(@PluralsRes id: Int, quantity: Int, vararg args: Any): Plural =
                Plural(id, quantity, args.toList())
        }
    }

    data class Raw(val value: String) : UiText

    fun resolve(context: Context): String = when (this) {
        is Raw -> value
        is Res -> {
            if (args.isEmpty()) {
                context.getString(id)
            } else {
                val resolved = Array<Any>(args.size) { i ->
                    val arg = args[i]
                    if (arg is UiText) arg.resolve(context) else arg
                }
                context.getString(id, *resolved)
            }
        }
        is Plural -> {
            if (args.isEmpty()) {
                context.resources.getQuantityString(id, quantity)
            } else {
                val resolved = Array<Any>(args.size) { i ->
                    val arg = args[i]
                    if (arg is UiText) arg.resolve(context) else arg
                }
                context.resources.getQuantityString(id, quantity, *resolved)
            }
        }
    }

    @Composable
    fun asString(): String = when (this) {
        is Raw -> value
        is Res -> {
            if (args.isEmpty()) {
                stringResource(id)
            } else {
                val resolved = Array<Any>(args.size) { i ->
                    val arg = args[i]
                    if (arg is UiText) arg.asString() else arg
                }
                stringResource(id, *resolved)
            }
        }
        is Plural -> {
            if (args.isEmpty()) {
                pluralStringResource(id, quantity)
            } else {
                val resolved = Array<Any>(args.size) { i ->
                    val arg = args[i]
                    if (arg is UiText) arg.asString() else arg
                }
                pluralStringResource(id, quantity, *resolved)
            }
        }
    }
}

object AppLocaleContext {
    const val PREFS_NAME = "dialbird_prefs"
    const val PREF_APP_LANGUAGE_TAG = "app_language_tag"

    fun readStoredTag(context: Context): String {
        val raw = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_APP_LANGUAGE_TAG, "")
        }.getOrNull().orEmpty()
        return DialbirdLocales.normalizeTag(raw)
    }

    fun writeStoredTag(context: Context, rawTag: String): String {
        val normalized = DialbirdLocales.normalizeTag(rawTag)
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_APP_LANGUAGE_TAG, normalized)
                .apply()
        }
        return normalized
    }

    fun wrap(context: Context): Context {
        val targetLocale = resolveOverrideLocale(context) ?: return context
        val config = Configuration(context.resources.configuration)
        config.setLocales(LocaleList(targetLocale))
        config.setLayoutDirection(targetLocale)
        return context.createConfigurationContext(config)
    }

    private fun resolveOverrideLocale(context: Context): Locale? {
        val appLocales = runCatching { AppCompatDelegate.getApplicationLocales() }.getOrNull()
        if (appLocales != null && !appLocales.isEmpty) {
            appLocales[0]?.let { return it }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val tag = readStoredTag(context)
            if (tag.isNotEmpty()) {
                return Locale.forLanguageTag(tag)
            }
        }
        return null
    }
}

object LocaleFormatters {
    private const val MAX_CACHE_ENTRIES = 128
    private const val LRI = "\u2066"
    private const val PDI = "\u2069"

    private data class FormatterKey(
        val skeleton: String,
        val localeTag: String,
        val zoneId: String,
    )

    private val cache = ConcurrentHashMap<FormatterKey, DateTimeFormatter>()

    fun westernDigitLocale(base: Locale = Locale.getDefault()): Locale {
        return runCatching {
            Locale.Builder()
                .setLocale(base)
                .setUnicodeLocaleKeyword("nu", "latn")
                .build()
        }.getOrElse {
            runCatching {
                Locale.Builder()
                    .setLanguage(base.language.ifBlank { "en" })
                    .apply { if (base.country.isNotBlank()) setRegion(base.country) }
                    .setUnicodeLocaleKeyword("nu", "latn")
                    .build()
            }.getOrDefault(base)
        }
    }

    fun formatTime(
        epochMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        use24Hour: Boolean = false,
        locale: Locale = Locale.getDefault(),
    ): String {
        val skeleton = if (use24Hour) "Hm" else "hm"
        val fallback = if (use24Hour) "HH:mm" else "h:mm a"
        return formatterFor(skeleton, fallback, locale, zoneId).format(Instant.ofEpochMilli(epochMillis))
    }

    fun formatTimeFromSeconds(
        epochSec: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        use24Hour: Boolean = false,
        locale: Locale = Locale.getDefault(),
    ): String = formatTime(epochSec * 1000L, zoneId, use24Hour, locale)

    fun formatDayDate(
        epochMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        return formatterFor("EEEMMMd", "EEE, MMM d", locale, zoneId).format(Instant.ofEpochMilli(epochMillis))
    }

    fun formatFullDate(
        epochMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        return formatterFor("yMMMd", "MMM d, yyyy", locale, zoneId).format(Instant.ofEpochMilli(epochMillis))
    }

    fun formatDateTimeWithZone(
        epochMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        use24Hour: Boolean = false,
        locale: Locale = Locale.getDefault(),
    ): String {
        val skeleton = if (use24Hour) "EEEMMMdHmz" else "EEEMMMdhmz"
        val fallback = if (use24Hour) "EEE, MMM d, HH:mm z" else "EEE, MMM d, h:mm a z"
        return formatterFor(skeleton, fallback, locale, zoneId).format(Instant.ofEpochMilli(epochMillis))
    }

    fun formatClockLabel(
        epochMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        use24Hour: Boolean = false,
        locale: Locale = Locale.getDefault(),
    ): String = formatTime(epochMillis, zoneId, use24Hour, locale)

    fun formatDuration(
        durationMs: Long,
        isRtl: Boolean = DialbirdLocales.isRtlLocale(Locale.getDefault()),
    ): String {
        val totalSec = durationMs.coerceAtLeast(0L) / 1000L
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        val formatted = if (hours > 0L) {
            String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
        }
        return if (isRtl) "$LRI$formatted$PDI" else formatted
    }

    fun bidiWrap(text: String, isRtl: Boolean): String {
        if (text.isEmpty()) return text
        return runCatching {
            BidiFormatter.getInstance(isRtl).unicodeWrap(text)
        }.getOrElse {
            if (isRtl) "\u2068$text$PDI" else text
        }
    }

    private fun formatterFor(
        skeleton: String,
        fallbackPattern: String,
        locale: Locale,
        zoneId: ZoneId,
    ): DateTimeFormatter {
        val rawTag = locale.toLanguageTag()
        val key = FormatterKey(skeleton, rawTag, zoneId.id)
        cache[key]?.let { return it }
        val latnLocale = westernDigitLocale(locale)
        if (cache.size >= MAX_CACHE_ENTRIES) {
            cache.clear()
        }
        val bestPattern = runCatching {
            DateFormat.getBestDateTimePattern(latnLocale, skeleton)
        }.getOrNull().orEmpty().ifBlank { fallbackPattern }
        val built = runCatching {
            DateTimeFormatter.ofPattern(bestPattern, latnLocale)
                .withDecimalStyle(DecimalStyle.STANDARD)
                .withZone(zoneId)
        }.getOrElse {
            DateTimeFormatter.ofPattern(fallbackPattern, latnLocale)
                .withDecimalStyle(DecimalStyle.STANDARD)
                .withZone(zoneId)
        }
        cache[key] = built
        return built
    }
}
