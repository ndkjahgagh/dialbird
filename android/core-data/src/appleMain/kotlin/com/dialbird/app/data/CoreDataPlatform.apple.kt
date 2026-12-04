package com.dialbird.app.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import okio.FileSystem
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSString
import platform.Foundation.NSTimeZone
import platform.Foundation.currentLocale
import platform.Foundation.dateFormatFromTemplate
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.decomposedStringWithCompatibilityMapping
import platform.Foundation.localTimeZone
import platform.Foundation.localeIdentifier
import platform.Foundation.localeWithLocaleIdentifier
import platform.Foundation.localizedStringForCountryCode
import platform.Foundation.name
import platform.Foundation.precomposedStringWithCanonicalMapping
import platform.Foundation.timeZoneWithName

internal actual val platformIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun platformFileSystem(): FileSystem = FileSystem.SYSTEM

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

internal actual fun platformFormatSportsDateTime(
    epochMs: Long,
    skeleton: String,
    fallbackPattern: String,
    timeZoneId: String,
    localeTag: String,
): String {
    val nsLocale = if (localeTag.isNotBlank()) {
        NSLocale.localeWithLocaleIdentifier(localeTag.replace('-', '_') + "@numbers=latn")
    } else {
        NSLocale.localeWithLocaleIdentifier(NSLocale.currentLocale.localeIdentifier + "@numbers=latn")
    }
    val formatter = NSDateFormatter().apply {
        locale = nsLocale
        timeZone = NSTimeZone.timeZoneWithName(timeZoneId) ?: NSTimeZone.localTimeZone
        dateFormat = NSDateFormatter.dateFormatFromTemplate(skeleton, 0UL, nsLocale) ?: fallbackPattern
    }
    val date = NSDate.dateWithTimeIntervalSince1970(epochMs.toDouble() / 1000.0)
    return formatter.stringFromDate(date)
}
