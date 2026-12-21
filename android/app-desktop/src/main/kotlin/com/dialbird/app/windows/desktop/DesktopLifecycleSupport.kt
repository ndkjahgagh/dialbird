package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.notif_reminder_starting_soon
import com.dialbird.shared.ui.generated.resources.notif_reminder_watch_now
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Desktop [ReminderAlarms]. Reminders are timed by the store's in-process reminder watcher, which keeps running while
 * the window is hidden to the tray or minimized (the process stays alive), so no OS alarm is registered. When the
 * window cannot be seen the watcher hands due reminders to [postNotificationNow], which shows a native tray
 * notification through [notifier] instead of auto-tuning the channel into the hidden window.
 */
class DesktopReminderAlarms(
    private val parental: ParentalControls,
    private val languageTagProvider: () -> String,
    /** Shows the notification; returns false when no tray/notification surface is available. */
    private val notifier: (caption: String, body: String, reminder: ReminderEntity) -> Boolean,
    /** Do not post after the window and its notification surface have been disposed. */
    private val notificationScope: CoroutineScope? = null,
) : ReminderAlarms {
    @Volatile override var activeBannerReminderId: String? = null

    /** The in-process watcher delivers the reminder on time while Dialbird runs, so no inexact-alarm warning applies. */
    override fun schedule(reminder: ReminderEntity): Boolean = true

    override fun cancel(reminderId: String) = Unit

    // The caller already dispatches delivery off the UI thread. Launching another
    // coroutine here would turn a rejected tray notification into a false success.
    override fun postNotificationNow(reminder: ReminderEntity): Boolean {
        if (notificationScope?.isActive == false) return false
        val (caption, body) = notificationText(reminder, languageTagProvider())
        return runCatching { notifier(caption, body, reminder) }.getOrDefault(false)
    }

    override suspend fun postNotificationConfirmed(reminder: ReminderEntity): Boolean {
        if (notificationScope?.isActive == false) return false
        val (caption, body) = notificationTextAsync(reminder, languageTagProvider())
        return runCatching { notifier(caption, body, reminder) }.getOrDefault(false)
    }

    override fun parentRules(): ParentRules = parental.rules()

    override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit

    override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit

    companion object {
        private const val APP_NAME = "Dialbird"
        private val localizedDefaultsCache = ConcurrentHashMap<String, Pair<String, String>>()

        private fun normalizeTag(languageTag: String): String = DialbirdLocales.resolveSupportedLocale(
            languageTag.ifBlank { Locale.getDefault().toLanguageTag() },
        ).tag

        /** Pre-resolves localized reminder templates in a suspending context so notifications never block. */
        suspend fun prewarm(languageTag: String) {
            resolveLocalizedTemplatesAsync(normalizeTag(languageTag))
        }

        private suspend fun resolveLocalizedTemplatesAsync(tag: String): Pair<String, String> {
            localizedDefaultsCache[tag]?.let { return it }
            val env = ComposeResourceStrings.environmentForTag(tag)
            val startingSoon = runCatching {
                getString(env, Res.string.notif_reminder_starting_soon, APP_NAME)
            }.getOrDefault("Starting soon on $APP_NAME")
            val watchNow = runCatching {
                getString(env, Res.string.notif_reminder_watch_now)
            }.getOrDefault("Watch Now")
            return (startingSoon to watchNow).also { localizedDefaultsCache[tag] = it }
        }

        private fun formatNotification(reminder: ReminderEntity, templates: Pair<String, String>): Pair<String, String> {
            val (startingSoon, watchNow) = templates
            val caption = reminder.title.trim().ifBlank { APP_NAME }
            val detail = reminder.subtitle.trim().ifBlank { startingSoon }
            val body = if (reminder.channelId.isNotBlank()) "$detail\n$watchNow" else detail
            return caption to body
        }

        /** Suspending localized (caption, body) builder — avoids `runBlocking` in coroutine contexts. */
        internal suspend fun notificationTextAsync(reminder: ReminderEntity, languageTag: String): Pair<String, String> {
            val templates = resolveLocalizedTemplatesAsync(normalizeTag(languageTag))
            return formatNotification(reminder, templates)
        }

        /** Localized (caption, body) for a reminder notification, matching Android's reminder notification text. */
        internal fun notificationText(reminder: ReminderEntity, languageTag: String): Pair<String, String> {
            val tag = normalizeTag(languageTag)
            val cached = localizedDefaultsCache[tag]
            if (cached != null) return formatNotification(reminder, cached)
            val resolved = runBlocking { resolveLocalizedTemplatesAsync(tag) }
            return formatNotification(reminder, resolved)
        }
    }
}

/**
 * HotSpot caches the default time zone for the life of the process (and records it in `user.timezone`), so a
 * Windows/macOS/Linux time-zone change is never seen by `TimeZone.getDefault()`, `ZoneId.systemDefault()` or
 * kotlinx `TimeZone.currentSystemDefault()`.
 *
 * [refresh] queries the OS time zone directly and atomically updates [TimeZone.setDefault] without ever clearing
 * `user.timezone` or `TimeZone.setDefault(null)` globally (eliminating transient UTC/GMT race windows for
 * concurrent threads). Call from an IO thread rather than the Swing EDT.
 */
object DesktopTimeZoneRefresher {
    private val lock = Any()

    /** Returns true when the OS time zone differs from the cached default (which is now updated). */
    fun refresh(osZoneIdProvider: () -> String? = ::detectOsTimeZoneId): Boolean {
        val changed = synchronized(lock) {
            val before = TimeZone.getDefault()
            val detectedId = runCatching { osZoneIdProvider()?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
                ?: return@synchronized false
            val zoneId = runCatching { ZoneId.of(detectedId) }.getOrNull() ?: return@synchronized false
            val detected = TimeZone.getTimeZone(zoneId)
            val differed = detected.id != before.id || detected.rawOffset != before.rawOffset
            if (differed) {
                TimeZone.setDefault(detected)
                runCatching { System.setProperty("user.timezone", detected.id) }
            }
            differed
        }
        if (changed) SystemTimeZoneRevision.bump()
        return changed
    }

    internal fun detectOsTimeZoneId(): String? {
        System.getenv("TZ")?.trim()?.takeIf { it.isNotEmpty() }?.let { rawTz ->
            val candidate = rawTz.removePrefix(":")
            if (runCatching { ZoneId.of(candidate) }.isSuccess) return candidate
        }
        return when {
            Platform.isWindows() -> detectWindowsIanaTimeZoneId()
            else -> detectUnixIanaTimeZoneId()
        }
    }

    private fun detectUnixIanaTimeZoneId(): String? {
        // /etc/localtime symlink -> .../zoneinfo/<Region/City> (Linux & macOS).
        runCatching {
            val localtime = File("/etc/localtime").toPath()
            if (Files.exists(localtime)) {
                val target = localtime.toRealPath().toString().replace('\\', '/')
                val marker = "/zoneinfo/"
                val idx = target.indexOf(marker)
                if (idx >= 0) {
                    val iana = target.substring(idx + marker.length).trim('/')
                    if (iana.isNotEmpty() && runCatching { ZoneId.of(iana) }.isSuccess) {
                        return iana
                    }
                }
            }
        }
        // Debian/Ubuntu /etc/timezone fallback.
        runCatching {
            val tzFile = File("/etc/timezone")
            if (tzFile.isFile) {
                val line = tzFile.readText(Charsets.UTF_8).trim()
                if (line.isNotEmpty() && runCatching { ZoneId.of(line) }.isSuccess) {
                    return line
                }
            }
        }
        return null
    }

    private fun detectWindowsIanaTimeZoneId(): String? {
        val winKey = runCatching {
            Advapi32Util.registryGetStringValue(
                WinReg.HKEY_LOCAL_MACHINE,
                "SYSTEM\\CurrentControlSet\\Control\\TimeZoneInformation",
                "TimeZoneKeyName",
            ).trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val geoRegion = runCatching {
            Advapi32Util.registryGetStringValue(
                WinReg.HKEY_CURRENT_USER,
                "Control Panel\\International\\Geo",
                "Name",
            ).trim().uppercase(Locale.ROOT)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "001"
        return resolveWindowsZoneFromJdkMappings(winKey, geoRegion)
            ?: COMMON_WINDOWS_ZONES[winKey]
    }

    internal fun resolveWindowsZoneFromJdkMappings(
        windowsKeyName: String,
        regionCode: String = "001",
        javaHome: String? = System.getProperty("java.home"),
    ): String? {
        val home = javaHome?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val mappingsFile = File(home, "lib/tzmappings")
        if (!mappingsFile.isFile) return null
        return runCatching {
            parseJdkTzMappings(mappingsFile.readLines(Charsets.UTF_8), windowsKeyName, regionCode)
        }.getOrNull()
    }

    internal fun parseJdkTzMappings(
        lines: List<String>,
        windowsKeyName: String,
        regionCode: String = "001",
    ): String? {
        var defaultMatch: String? = null
        var anyMatch: String? = null
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(':')
            if (parts.size < 3) continue
            val winName = parts[0].trim()
            if (!winName.equals(windowsKeyName, ignoreCase = true)) continue
            val region = parts[1].trim()
            val iana = parts[2].trim()
            if (iana.isEmpty() || runCatching { ZoneId.of(iana) }.isFailure) continue
            if (region.equals(regionCode, ignoreCase = true)) return iana
            if (region == "001" && defaultMatch == null) defaultMatch = iana
            if (anyMatch == null) anyMatch = iana
        }
        return defaultMatch ?: anyMatch
    }

    private val COMMON_WINDOWS_ZONES = mapOf(
        "UTC" to "Etc/UTC",
        "GMT Standard Time" to "Europe/London",
        "Eastern Standard Time" to "America/New_York",
        "Central Standard Time" to "America/Chicago",
        "Mountain Standard Time" to "America/Denver",
        "Pacific Standard Time" to "America/Los_Angeles",
        "Alaskan Standard Time" to "America/Anchorage",
        "Hawaiian Standard Time" to "Pacific/Honolulu",
        "Atlantic Standard Time" to "America/Halifax",
        "W. Europe Standard Time" to "Europe/Berlin",
        "Romance Standard Time" to "Europe/Paris",
        "Central European Standard Time" to "Europe/Warsaw",
        "India Standard Time" to "Asia/Kolkata",
        "China Standard Time" to "Asia/Shanghai",
        "Tokyo Standard Time" to "Asia/Tokyo",
        "AUS Eastern Standard Time" to "Australia/Sydney",
        "E. South America Standard Time" to "America/Sao_Paulo",
        "Arab Standard Time" to "Asia/Riyadh",
    )
}
