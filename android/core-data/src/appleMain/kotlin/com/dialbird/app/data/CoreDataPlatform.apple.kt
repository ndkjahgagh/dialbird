package com.dialbird.app.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import okio.FileSystem
import okio.Path
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSLocale
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSString
import platform.Foundation.NSTimeZone
import platform.Foundation.currentLocale
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.decomposedStringWithCompatibilityMapping
import platform.Foundation.localTimeZone
import platform.Foundation.localeIdentifier
import platform.Foundation.localeWithLocaleIdentifier
import platform.Foundation.localizedStringForCountryCode
import platform.Foundation.precomposedStringWithCanonicalMapping
import platform.Foundation.timeZoneWithName
import kotlin.native.concurrent.ThreadLocal

internal actual val platformIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun platformFileSystem(): FileSystem = FileSystem.SYSTEM

@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
internal actual fun platformUsableSpaceBytes(path: Path): Long {
    val fm = NSFileManager.defaultManager
    var cur: Path? = path
    while (cur != null && !fm.fileExistsAtPath(cur.toString())) {
        val parent = cur.parent
        if (parent == cur) break
        cur = parent
    }
    val existing = cur?.toString() ?: return -1L
    val attrs = runCatching { fm.attributesOfFileSystemForPath(existing, null) }.getOrNull() ?: return -1L
    val free = (attrs[NSFileSystemFreeSize] as? NSNumber)?.longLongValue ?: return -1L
    return if (free >= 0L) free else -1L
}

internal actual fun platformFreeSpaceReserveBytes(): Long = 1024L * 1024L * 1024L

internal actual fun platformNormalizeNfkd(text: String): String =
    (text as NSString).decomposedStringWithCompatibilityMapping

internal actual fun platformNormalizeNfc(text: String): String =
    (text as NSString).precomposedStringWithCanonicalMapping

internal actual fun platformCountryDisplayName(isoCode: String): String =
    (NSLocale.currentLocale.localizedStringForCountryCode(isoCode) ?: "").trim()

internal actual fun platformDeviceLabel(): String =
    NSProcessInfo.processInfo.hostName.trim().take(40).ifEmpty { "Dialbird Apple" }

internal actual fun platformCurrentTimeZoneId(): String =
    NSTimeZone.localTimeZone.name

internal actual fun platformDefaultLocaleTag(): String =
    NSLocale.currentLocale.localeIdentifier.replace('_', '-')

internal actual fun unicodeIgnoreCaseRegex(pattern: String): Regex =
    Regex(pattern, RegexOption.IGNORE_CASE)

private data class SportsFormatterKey(
    val skeleton: String,
    val fallbackPattern: String,
    val timeZoneId: String,
    val localeId: String,
)

private const val MAX_CACHED_SPORTS_FORMATTERS = 32

@ThreadLocal
private val sportsDateFormatters = LinkedHashMap<SportsFormatterKey, NSDateFormatter>()

internal actual fun platformFormatSportsDateTime(
    epochMs: Long,
    skeleton: String,
    fallbackPattern: String,
    timeZoneId: String,
    localeTag: String,
): String {
    val baseLocaleId = if (localeTag.isNotBlank()) {
        localeTag.replace('-', '_')
    } else {
        NSLocale.currentLocale.localeIdentifier
    }
    val effectiveLocaleId = when {
        baseLocaleId.contains("numbers=", ignoreCase = true) -> baseLocaleId
        '@' in baseLocaleId -> "$baseLocaleId;numbers=latn"
        else -> "$baseLocaleId@numbers=latn"
    }
    val effectiveTzId = timeZoneId.trim().ifEmpty { NSTimeZone.localTimeZone.name }
    val key = SportsFormatterKey(
        skeleton = skeleton,
        fallbackPattern = fallbackPattern,
        timeZoneId = effectiveTzId,
        localeId = effectiveLocaleId,
    )
    val formatter = sportsDateFormatters[key] ?: run {
        val nsLocale = NSLocale.localeWithLocaleIdentifier(effectiveLocaleId)
        val created = NSDateFormatter().apply {
            locale = nsLocale
            timeZone = NSTimeZone.timeZoneWithName(effectiveTzId) ?: NSTimeZone.localTimeZone
            dateFormat = NSDateFormatter.dateFormatFromTemplate(skeleton, 0UL, nsLocale) ?: fallbackPattern
        }
        if (sportsDateFormatters.size >= MAX_CACHED_SPORTS_FORMATTERS) {
            val eldest = sportsDateFormatters.keys.firstOrNull()
            if (eldest != null) sportsDateFormatters.remove(eldest)
        }
        sportsDateFormatters[key] = created
        created
    }
    val date = NSDate.dateWithTimeIntervalSince1970(epochMs.toDouble() / 1000.0)
    return formatter.stringFromDate(date)
}

internal actual val appleHlsTranscoding: Boolean = true
