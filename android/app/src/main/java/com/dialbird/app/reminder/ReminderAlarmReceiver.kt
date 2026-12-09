package com.dialbird.app.reminder

import com.dialbird.app.data.config.runSuspendCatching
import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

class ReminderAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!isIptvLiveModuleEnabled(prefs)) {
            if (action == ReminderScheduler.ACTION_FIRE_REMINDER) {
                val reminderId = intent.getStringExtra(EXTRA_REMINDER_ID)
                    ?: intent.data?.schemeSpecificPart?.let(Uri::decode)
                if (!reminderId.isNullOrBlank()) {
                    ReminderScheduler.cancelReminder(appContext, reminderId)
                }
            }
            return
        }
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                when (action) {
                    ReminderScheduler.ACTION_FIRE_REMINDER -> handleReminderFired(appContext, intent)
                    Intent.ACTION_BOOT_COMPLETED,
                    Intent.ACTION_MY_PACKAGE_REPLACED,
                    Intent.ACTION_TIME_CHANGED,
                    AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                        ReminderScheduler.rescheduleAll(appContext)
                    }
                }
            } catch (e: Exception) {
                runCatching { android.util.Log.w("ReminderAlarmReceiver", "Reminder alarm handling failed", e) }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun handleReminderFired(context: Context, intent: Intent) {
        val reminderId = intent.getStringExtra(EXTRA_REMINDER_ID)
            ?: intent.data?.schemeSpecificPart?.let(Uri::decode)
            ?: return
        if (reminderId.isBlank()) return

        val db = DialbirdDatabase.getInstance(context)
        val reminder = db.reminderDao().getPending().firstOrNull { it.reminderId == reminderId } ?: return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedProfileId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: UserProfileEntity.DEFAULT_ID
        val activeProfile = runSuspendCatching {
            db.userProfileDao().getById(savedProfileId)
        }.getOrNull() ?: run {
            db.reminderDao().markFired(reminderId)
            return
        }
        val rawRules = ParentalControls(context).rules()
        val rules = ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(rawRules, activeProfile))
        if (rules.restricted && reminder.channelId.isBlank()) {
            db.reminderDao().markFired(reminderId)
            return
        }
        if (reminder.channelId.isNotBlank()) {
            val channel = db.channelDao().getById(reminder.channelId)
            val pref = db.channelPrefDao().getById(reminder.channelId)
            val customGroup = pref?.customGroup
            val sourceType = channel?.let { runSuspendCatching { db.playlistSourceDao().getById(it.sourceId)?.sourceType }.getOrNull() }
            val blocked = if (channel != null) {
                channel.visibility == "hidden" || pref?.hidden == true ||
                    !ParentalGate.allowsChannel(channel, rules, customGroup) ||
                    !ProfileController.allowsChannel(channel, activeProfile, customGroup, sourceType)
            } else {
                true
            }
            if (blocked) {
                db.reminderDao().markFired(reminderId)
                return
            }
        }

        if (ForegroundReminderCoordinator.tryHandleInForeground(reminder)) {
            // App is in foreground and has synchronously claimed this reminder for an in-app
            // auto-tune banner; keep fired=0 until tuned, dismissed, or handed off on backgrounding.
            return
        }

        db.reminderDao().markFired(reminderId)
        postReminderNotificationNow(context, reminder)
    }

    companion object {
        private val moduleJson = Json { ignoreUnknownKeys = true }

        internal fun isIptvLiveModuleEnabled(prefs: android.content.SharedPreferences): Boolean {
            if (prefs.contains(ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE)) {
                return prefs.getBoolean(ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE, true)
            }
            val raw = prefs.getString(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON, null)
                ?.takeIf { it.isNotBlank() }
            if (raw != null) {
                val decoded = runCatching { moduleJson.decodeFromString<EnabledAppModules>(raw) }.getOrNull()
                if (decoded != null) return decoded.iptvLive
            }
            return true
        }

        fun postReminderNotificationNow(context: Context, reminder: ReminderEntity) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }

            val localized = AppLocaleContext.wrap(context)
            ReminderScheduler.ensureNotificationChannel(localized)

            val watchIntent = buildWatchReminderIntent(context, reminder)

            val watchPendingIntent = PendingIntent.getActivity(
                context,
                reminder.reminderId.hashCode(),
                watchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val appName = localized.getString(R.string.app_name)
            val title = reminder.title.ifBlank { appName }
            val body = reminder.subtitle.ifBlank { localized.getString(R.string.notif_reminder_starting_soon, appName) }

            val notification = NotificationCompat.Builder(localized, ReminderScheduler.NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_dialbird)
                .setContentTitle(title)
                .setContentText(body)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(watchPendingIntent)
                .addAction(0, localized.getString(R.string.notif_reminder_watch_now), watchPendingIntent)
                .build()

            manager.notify(reminder.reminderId, ReminderScheduler.NOTIFICATION_ID_BASE, notification)
        }

        internal fun buildWatchReminderIntent(context: Context, reminder: ReminderEntity): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_WATCH_REMINDER)
                .setData(ReminderScheduler.reminderDataUri(reminder.reminderId))
                .putExtra(EXTRA_REMINDER_ID, reminder.reminderId)
                .putExtra(EXTRA_REMINDER_CHANNEL_ID, reminder.channelId)
                .putExtra(EXTRA_REMINDER_GAME_ID, reminder.gameId)
                .putExtra(EXTRA_INTERNAL_TOKEN, internalIntentToken(context))
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        const val ACTION_FIRE_REMINDER = ReminderScheduler.ACTION_FIRE_REMINDER
        const val ACTION_WATCH_REMINDER = ReminderScheduler.ACTION_WATCH_REMINDER
        const val EXTRA_REMINDER_ID = ReminderScheduler.EXTRA_REMINDER_ID
        const val EXTRA_REMINDER_CHANNEL_ID = ReminderScheduler.EXTRA_REMINDER_CHANNEL_ID
        const val EXTRA_REMINDER_GAME_ID = ReminderScheduler.EXTRA_REMINDER_GAME_ID
        const val EXTRA_INTERNAL_TOKEN = "com.dialbird.app.extra.INTERNAL_TOKEN"
        private const val PREFS_NAME = "dialbird_prefs"
        private const val PREF_INTENT_SECRET = "internal_intent_secret"
        private val tokenLock = Any()
        @Volatile
        private var cachedToken: String? = null

        fun internalIntentToken(context: Context): String {
            cachedToken?.let { return it }
            return synchronized(tokenLock) {
                cachedToken?.let { return it }
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val existing = prefs.getString(PREF_INTENT_SECRET, null)?.takeIf { it.length >= 16 }
                if (existing != null) {
                    cachedToken = existing
                    return existing
                }
                val fresh = ByteArray(16).also(SecureRandom()::nextBytes)
                val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(fresh)
                prefs.edit().putString(PREF_INTENT_SECRET, encoded).apply()
                cachedToken = encoded
                encoded
            }
        }

        fun verifyInternalIntentToken(context: Context, provided: String?): Boolean {
            if (provided.isNullOrBlank()) return false
            val expected = internalIntentToken(context)
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                provided.toByteArray(Charsets.UTF_8),
            )
        }
    }
}
