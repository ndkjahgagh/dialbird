package com.dialbird.app.i18n

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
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
        SupportedLocale(tag = "fr", endonym = "Français", isRtl = false, needsSystemFont = false),
        SupportedLocale(tag = "pt-BR", endonym = "Português (Brasil)", isRtl = false, needsSystemFont = false),
        SupportedLocale(tag = "zh-CN", endonym = "简体中文", isRtl = false, needsSystemFont = true),
        SupportedLocale(tag = "hi", endonym = "हिन्दी", isRtl = false, needsSystemFont = true),
        SupportedLocale(tag = "ar", endonym = "العربية", isRtl = true, needsSystemFont = true),
    )

    private val RTL_LANGS = setOf("ar")
    private val SYSTEM_FONT_LANGS = setOf("zh", "hi", "ar")

    fun byTag(tag: String): SupportedLocale? {
        val normalized = normalizeTag(tag)
        if (normalized.isEmpty()) return null
        return SUPPORTED.firstOrNull { it.tag == normalized }
    }

    fun normalizeTag(raw: String): String {
        val cleaned = raw.trim().replace('_', '-')
        if (cleaned.isEmpty()) return SYSTEM_TAG
        // M264: Strip Unicode extensions (e.g. "-u-nu-latn") before matching so zh-CN-u-nu-latn resolves to zh-CN.
        val base = runCatching { Locale.forLanguageTag(cleaned).stripExtensions().toLanguageTag() }.getOrDefault(cleaned)
        val low = base.lowercase(Locale.ROOT)
        return when {
            low == "system" || low == "default" -> SYSTEM_TAG
            low == "en" || low.startsWith("en-") -> "en"
            low == "es" || low.startsWith("es-") -> "es"
            low == "fr" || low.startsWith("fr-") -> "fr"
            low == "pt" || low == "pt-br" || low.startsWith("pt-") -> "pt-BR"
            low == "zh" || low == "zh-cn" || low == "zh-hans" || low == "zh-hans-cn" ||
                low == "zh-sg" || low == "zh-hans-sg" || low.startsWith("zh-hans-") ||
                low.startsWith("zh-cn-") || low.startsWith("zh-sg-") -> "zh-CN"
            low == "hi" || low.startsWith("hi-") -> "hi"
            low == "ar" || low.startsWith("ar-") -> "ar"
            else -> SYSTEM_TAG
        }
    }

    fun resolveSupportedLocale(rawTag: String): SupportedLocale {
        val cleaned = rawTag.trim().replace('_', '-').lowercase(Locale.ROOT)
        if (cleaned.isEmpty() || cleaned == "system" || cleaned == "default") {
            return byTag(Locale.getDefault().toLanguageTag()) ?: SUPPORTED.first()
        }
        return byTag(rawTag) ?: SUPPORTED.first()
    }

    fun resolveLocaleForTag(rawTag: String): Locale =
        Locale.forLanguageTag(resolveSupportedLocale(rawTag).tag)

    fun isRtlLocale(locale: Locale): Boolean {
        val lang = locale.language.lowercase(Locale.ROOT)
        return lang in RTL_LANGS
    }

    fun needsSystemFont(locale: Locale): Boolean {
        val lang = locale.language.lowercase(Locale.ROOT)
        return lang in SYSTEM_FONT_LANGS
    }
}

sealed interface UiText {
    data class Res(
        val id: StringResource,
        val args: List<Any> = emptyList(),
    ) : UiText {
        companion object {
            fun of(id: StringResource, vararg args: Any): Res = Res(id, args.toList())
        }
    }

    data class Plural(
        val id: PluralStringResource,
        val quantity: Int,
        val args: List<Any> = emptyList(),
    ) : UiText {
        companion object {
            fun of(id: PluralStringResource, quantity: Int, vararg args: Any): Plural =
                Plural(id, quantity, args.toList())
        }
    }

    data class Raw(val value: String) : UiText

    suspend fun resolve(): String = when (this) {
        is Raw -> value
        is Res -> {
            if (args.isEmpty()) {
                getString(id)
            } else {
                val resolved = Array<Any>(args.size) { i ->
                    val arg = args[i]
                    if (arg is UiText) arg.resolve() else arg
                }
                getString(id, *resolved)
            }
        }
        is Plural -> {
            if (args.isEmpty()) {
                getPluralString(id, quantity, quantity)
            } else {
                val resolved = Array<Any>(args.size) { i ->
                    val arg = args[i]
                    if (arg is UiText) arg.resolve() else arg
                }
                getPluralString(id, quantity, *resolved)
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
                pluralStringResource(id, quantity, quantity)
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

    fun formatTimeWithZone(
        epochMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
        use24Hour: Boolean = false,
        locale: Locale = Locale.getDefault(),
    ): String {
        val skeleton = if (use24Hour) "Hmz" else "hmz"
        val fallback = if (use24Hour) "HH:mm z" else "h:mm a z"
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

    fun bidiWrap(text: String, isRtl: Boolean): String = PlatformI18n.bidiWrap(text, isRtl)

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
        val bestPattern = PlatformI18n.bestDateTimePattern(
            languageTag = latnLocale.toLanguageTag(),
            skeleton = skeleton,
            fallbackPattern = fallbackPattern,
        )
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
