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

internal actual fun platformUsableSpaceBytes(path: okio.Path): Long {
    var cur: java.io.File? = java.io.File(path.toString())
    while (cur != null && !cur.exists()) {
        cur = cur.parentFile
    }
    // A successful zero must fail the reserve check before a partial is replaced.
    return runCatching { cur?.usableSpace }.getOrNull() ?: -1L
}

internal actual fun platformFreeSpaceReserveBytes(): Long = 512L * 1024L * 1024L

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

private data class SportsDateFormatKey(
    val localeTag: String,
    val skeleton: String,
    val fallbackPattern: String,
    val timeZoneId: String,
)

private val sportsDateFormatCache: ThreadLocal<LinkedHashMap<SportsDateFormatKey, SimpleDateFormat>> =
    ThreadLocal.withInitial {
        object : LinkedHashMap<SportsDateFormatKey, SimpleDateFormat>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SportsDateFormatKey, SimpleDateFormat>?): Boolean =
                size > 32
        }
    }

internal actual fun platformFormatSportsDateTime(
    epochMs: Long,
    skeleton: String,
    fallbackPattern: String,
    timeZoneId: String,
    localeTag: String,
): String {
    val effectiveTz = timeZoneId.ifBlank { TimeZone.getDefault().id }
    val effectiveLocaleTag = localeTag.trim().ifEmpty { Locale.getDefault().toLanguageTag() }
    val key = SportsDateFormatKey(effectiveLocaleTag, skeleton, fallbackPattern, effectiveTz)
    val cache = sportsDateFormatCache.get()
    val formatter = cache[key] ?: run {
        val rawLocale = Locale.forLanguageTag(effectiveLocaleTag)
        val latnLocale = runCatching {
            Locale.Builder().setLocale(rawLocale).setUnicodeLocaleKeyword("nu", "latn").build()
        }.getOrDefault(rawLocale)
        val best = runCatching { platformBestDateTimePattern(latnLocale, skeleton) }.getOrNull()
        val pattern = if (!best.isNullOrBlank()) best else fallbackPattern
        val tz = TimeZone.getTimeZone(effectiveTz)
        SimpleDateFormat(pattern, latnLocale).apply { timeZone = tz }.also { cache[key] = it }
    }
    return formatter.format(Date(epochMs))
}

internal actual val appleHlsTranscoding: Boolean = false
