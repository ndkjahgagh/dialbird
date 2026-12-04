package com.dialbird.app.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okio.FileSystem
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Pattern

internal actual val platformIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun platformFileSystem(): FileSystem = FileSystem.SYSTEM

internal actual fun platformNormalizeNfkd(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKD)

internal actual fun platformNormalizeNfc(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFC)

internal actual fun platformCountryDisplayName(isoCode: String): String =
    runCatching {
        Locale.Builder().setRegion(isoCode).build().getDisplayCountry(Locale.getDefault())
    }.getOrDefault("").trim()

internal actual fun platformCurrentTimeZoneId(): String = TimeZone.getDefault().id

internal actual fun platformDefaultLocaleTag(): String = Locale.getDefault().toLanguageTag()

internal actual fun unicodeIgnoreCaseRegex(pattern: String): Regex =
    Pattern.compile(pattern, Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE).toRegex()

internal actual fun platformFormatSportsDateTime(
    epochMs: Long,
    skeleton: String,
    fallbackPattern: String,
    timeZoneId: String,
    localeTag: String,
): String {
    val rawLocale = localeTag.trim().takeIf { it.isNotEmpty() }?.let(Locale::forLanguageTag) ?: Locale.getDefault()
    val latnLocale = runCatching {
        Locale.Builder().setLocale(rawLocale).setUnicodeLocaleKeyword("nu", "latn").build()
    }.getOrDefault(rawLocale)
    val best = runCatching { platformBestDateTimePattern(latnLocale, skeleton) }.getOrNull()
    val pattern = if (!best.isNullOrBlank()) best else fallbackPattern
    val tz = TimeZone.getTimeZone(timeZoneId.ifBlank { TimeZone.getDefault().id })
    return SimpleDateFormat(pattern, latnLocale).apply {
        timeZone = tz
    }.format(Date(epochMs))
}
