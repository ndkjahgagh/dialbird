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
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import java.util.Locale
import java.util.TimeZone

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
) : ReminderAlarms {
    @Volatile override var activeBannerReminderId: String? = null

    /** The in-process watcher delivers the reminder on time while Dialbird runs, so no inexact-alarm warning applies. */
    override fun schedule(reminder: ReminderEntity): Boolean = true

    override fun cancel(reminderId: String) = Unit

    override fun postNotificationNow(reminder: ReminderEntity) {
        val (caption, body) = notificationText(reminder, languageTagProvider())
        runCatching { notifier(caption, body, reminder) }
    }

    override fun parentRules(): ParentRules = parental.rules()

    override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit

    override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit

    companion object {
        private const val APP_NAME = "Dialbird"

        /** Localized (caption, body) for a reminder notification, matching Android's reminder notification text. */
        internal fun notificationText(reminder: ReminderEntity, languageTag: String): Pair<String, String> {
            val tag = DialbirdLocales.resolveSupportedLocale(
                languageTag.ifBlank { Locale.getDefault().toLanguageTag() },
            ).tag
            val env = ComposeResourceStrings.environmentForTag(tag)
            val startingSoon = runCatching {
                runBlocking { getString(env, Res.string.notif_reminder_starting_soon, APP_NAME) }
            }.getOrDefault("Starting soon on $APP_NAME")
            val watchNow = runCatching {
                runBlocking { getString(env, Res.string.notif_reminder_watch_now) }
            }.getOrDefault("Watch Now")
            val caption = reminder.title.trim().ifBlank { APP_NAME }
            val detail = reminder.subtitle.trim().ifBlank { startingSoon }
            val body = if (reminder.channelId.isNotBlank()) "$detail\n$watchNow" else detail
            return caption to body
        }
    }
}

/**
 * HotSpot caches the default time zone for the life of the process (and records it in `user.timezone`), so a
 * Windows/macOS/Linux time-zone change is never seen by `TimeZone.getDefault()`, `ZoneId.systemDefault()` or
 * kotlinx `TimeZone.currentSystemDefault()`. [refresh] drops the cache and re-detects the OS zone; when it changed it
 * bumps [SystemTimeZoneRevision] so remembered display zones in the UI are recomputed.
 */
object DesktopTimeZoneRefresher {
    private val lock = Any()

    /** Returns true when the OS time zone differs from the cached default (which is now updated). */
    fun refresh(): Boolean {
        val changed = synchronized(lock) {
            val before = TimeZone.getDefault()
            val savedProperty = System.getProperty("user.timezone")
            val detected = runCatching {
                System.setProperty("user.timezone", "")
                TimeZone.setDefault(null)
                TimeZone.getDefault()
            }.getOrNull()
            if (detected == null) {
                // Detection failed: put the previous zone back rather than leaving the JVM on a fallback (GMT).
                runCatching {
                    if (savedProperty != null) System.setProperty("user.timezone", savedProperty)
                    TimeZone.setDefault(before)
                }
                false
            } else {
                detected.id != before.id || detected.rawOffset != before.rawOffset
            }
        }
        if (changed) SystemTimeZoneRevision.bump()
        return changed
    }
}
