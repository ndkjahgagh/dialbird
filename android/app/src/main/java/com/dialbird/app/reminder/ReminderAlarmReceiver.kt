package com.dialbird.app.reminder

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
import androidx.core.content.edit
import com.dialbird.app.MainActivity
import com.dialbird.app.R
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.followRuleId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal enum class ReminderDeliveryDecision {
    DELIVER,
    SUPPRESS_KEEP_PENDING,
    MARK_FIRED_SKIP,
}

internal enum class ReminderTimingAction {
    DUE,
    REARM_FUTURE,
    EXPIRED,
}

class ReminderAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!isIptvLiveModuleEnabled(prefs)) {
            if (action == ReminderScheduler.ACTION_FIRE_REMINDER) {
                val reminderId = extractReminderIdFromIntent(intent)
                if (!reminderId.isNullOrBlank()) {
                    ReminderScheduler.cancelReminder(appContext, reminderId)
                }
            }
            return
        }
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                // Offload reschedule work to expedited WorkManager so BOOT_COMPLETED never hits
                // the 10s BroadcastReceiver ANR window under Room/sync contention.
                ReminderScheduler.enqueueReschedule(appContext)
                return
            }
            ReminderScheduler.ACTION_FIRE_REMINDER -> {
                val id = extractReminderIdFromIntent(intent)?.takeIf { it.isNotBlank() } ?: return
                ReminderScheduler.enqueueDelivery(appContext, id)
            }
        }
    }

    companion object {
        private data class ReminderFireEvaluation(
            val reminder: ReminderEntity? = null,
            val decision: ReminderDeliveryDecision? = null,
            val rearmFuture: Boolean = false,
        )

        internal suspend fun handleReminderFired(context: Context, reminderId: String) {
            val db = DialbirdDatabase.getInstance(context)
            // M168: Bound only the pre-delivery Room reads inside the 8s timeout; never wrap post/markFired
            // so a slow sync write lock cannot cancel notification delivery after markFired runs.
            val evaluated = withTimeoutOrNull(FIRE_HANDLER_TIMEOUT_MS) {
                val reminder = db.reminderDao().getPending().firstOrNull { it.reminderId == reminderId }
                    ?: return@withTimeoutOrNull ReminderFireEvaluation()

                val nowSec = System.currentTimeMillis() / 1000L
                when (classifyReminderTiming(reminder.triggerEpochSec, nowSec)) {
                    ReminderTimingAction.REARM_FUTURE ->
                        return@withTimeoutOrNull ReminderFireEvaluation(reminder = reminder, rearmFuture = true)
                    ReminderTimingAction.EXPIRED ->
                        return@withTimeoutOrNull ReminderFireEvaluation()
                    ReminderTimingAction.DUE -> Unit
                }
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val savedProfileId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: UserProfileEntity.DEFAULT_ID
                val followId = reminder.followRuleId()
                val ownerProfileId = if (followId != null) {
                    val owners = com.dialbird.app.data.config.UxPreferencesStore.activeFollowAlertOwnersOrNull(
                        com.dialbird.app.data.config.AndroidSharedPreferencesStore(prefs),
                    )
                    checkNotNull(owners) { "Could not read follow rules" }[followId]
                        ?: return@withTimeoutOrNull ReminderFireEvaluation(
                            reminder = reminder,
                            decision = ReminderDeliveryDecision.MARK_FIRED_SKIP,
                        )
                } else {
                    // Only legacy unowned reminders default to the Default profile.
                    ReminderScheduler.readReminderOwnerProfile(context, reminderId)
                }
                // Exceptions must reach the worker retry path. Only a successful empty
                // lookup is evidence that a source, preference or profile disappeared.
                val activeProfile = db.userProfileDao().getById(savedProfileId)
                val ownerProfile = if (ownerProfileId == savedProfileId) activeProfile else {
                    db.userProfileDao().getById(ownerProfileId)
                }
                if (ownerProfile == null && ownerProfileId != UserProfileEntity.DEFAULT_ID) {
                    return@withTimeoutOrNull ReminderFireEvaluation(
                        reminder = reminder,
                        decision = ReminderDeliveryDecision.MARK_FIRED_SKIP,
                    )
                }
                val rawRules = ParentalControls(context).rules()
                val channel = if (reminder.channelId.isNotBlank()) {
                    db.channelDao().getById(reminder.channelId)
                } else null
                val pref = if (reminder.channelId.isNotBlank()) {
                    db.channelPrefDao().getById(reminder.channelId)
                } else null
                val source = channel?.let {
                    db.playlistSourceDao().getById(it.sourceId)
                }

                val decision = evaluateReminderDelivery(
                    reminder = reminder,
                    activeProfile = activeProfile,
                    ownerProfile = ownerProfile,
                    rawRules = rawRules,
                    channel = channel,
                    pref = pref,
                    source = source,
                )
                val show = decision != ReminderDeliveryDecision.DELIVER ||
                    com.dialbird.app.vm.ReminderProgrammePolicy.allows(
                        db, reminder, channel, pref,
                        ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(rawRules, checkNotNull(ownerProfile))),
                        ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(rawRules, checkNotNull(activeProfile))),
                    )
                ReminderFireEvaluation(
                    reminder = reminder,
                    decision = if (show) decision else ReminderDeliveryDecision.SUPPRESS_KEEP_PENDING,
                )
            }

            checkNotNull(evaluated) { "Reminder lookup timed out" }
            if (evaluated.rearmFuture && evaluated.reminder != null) {
                // D05: Early wakeup / clock jump / postponed reminder — re-arm instead of dropping or firing early.
                ReminderScheduler.scheduleReminder(context, evaluated.reminder)
                return
            }
            val reminder = evaluated.reminder
            val decision = evaluated.decision
            if (reminder == null || decision == null) return

            when (decision) {
                ReminderDeliveryDecision.MARK_FIRED_SKIP -> {
                    withContext(NonCancellable) {
                        val updated = db.reminderDao().markFiredIfTriggerMatches(
                            reminder.reminderId,
                            reminder.triggerEpochSec,
                        )
                        if (updated > 0) {
                            ReminderScheduler.clearReminderOwnerProfile(context, reminderId)
                        }
                    }
                    return
                }
                ReminderDeliveryDecision.SUPPRESS_KEEP_PENDING -> {
                    // Keep fired=0 so adult reminders firing while Kids profile is temporarily active
                    // (or during a transient Room lookup failure) are never permanently burned.
                    return
                }
                ReminderDeliveryDecision.DELIVER -> Unit
            }

            if (ForegroundReminderCoordinator.tryHandleInForeground(reminder)) {
                // App is in foreground and has synchronously claimed this reminder for an in-app
                // auto-tune banner; keep fired=0 until tuned, dismissed, or handed off on backgrounding.
                return
            }

            // M168 & M238: Post the notification FIRST; if notifications or Android 13+ POST_NOTIFICATIONS
            // are denied, leave fired=0 so the foreground watcher can still present the reminder later.
            val posted = postReminderNotificationNow(context, reminder)
            if (!posted) return

            withContext(NonCancellable) {
                // D06: Conditional update ensures a stale broadcast can never mark a rescheduled future
                // reminder as fired.
                val updated = db.reminderDao().markFiredIfTriggerMatches(
                    reminder.reminderId,
                    reminder.triggerEpochSec,
                )
                if (updated > 0) {
                    ReminderScheduler.clearReminderOwnerProfile(context, reminderId)
                }
            }
        }

        internal const val EARLY_WAKEUP_REARM_THRESHOLD_SEC = 15L

        internal fun classifyReminderTiming(triggerEpochSec: Long, nowSec: Long): ReminderTimingAction = when {
            triggerEpochSec > nowSec -> ReminderTimingAction.REARM_FUTURE
            isDue(triggerEpochSec, nowSec) -> ReminderTimingAction.DUE
            else -> ReminderTimingAction.EXPIRED
        }

        internal fun isDue(trigger: Long, now: Long): Boolean =
            trigger in (now - ReminderScheduler.MAX_LATE_WINDOW_SEC)..now

        internal fun channelAllowsPosting(importance: Int?): Boolean =
            importance != null && importance != NotificationManager.IMPORTANCE_NONE

        private const val FIRE_HANDLER_TIMEOUT_MS = 8_000L
        private val moduleJson = Json { ignoreUnknownKeys = true }

        /**
         * Extracts the reminder ID without double-decoding `Uri.schemeSpecificPart` (which Android
         * already percent-decodes once). Uses `encodedSchemeSpecificPart` + single `Uri.decode`.
         */
        internal fun extractReminderIdFromIntent(intent: Intent?): String? {
            if (intent == null) return null
            val extraId = intent.getStringExtra(EXTRA_REMINDER_ID)?.takeIf { it.isNotBlank() }
            if (extraId != null) return extraId
            val encodedSsp = intent.data?.encodedSchemeSpecificPart
            return extractReminderIdFromRawData(extraId = null, encodedSchemeSpecificPart = encodedSsp)
        }

        internal fun extractReminderIdFromRawData(
            extraId: String?,
            encodedSchemeSpecificPart: String?,
        ): String? {
            val fromExtra = extraId?.takeIf { it.isNotBlank() }
            if (fromExtra != null) return fromExtra
            if (encodedSchemeSpecificPart.isNullOrBlank()) return null
            val decoded = runCatching { Uri.decode(encodedSchemeSpecificPart) }.getOrElse {
                runCatching {
                    URLDecoder.decode(encodedSchemeSpecificPart.replace("+", "%2B"), "UTF-8")
                }.getOrNull()
            }
            return decoded?.takeIf { it.isNotBlank() }
        }

        /**
         * Pure delivery policy for a due reminder:
         * - Skips and marks fired when the target channel is deleted/hidden or its source is disabled.
         * - Evaluates against the owning profile first; if invalid/blocked for its owner, marks fired.
         * - If valid for its owner (e.g., an adult profile) but blocked for the currently active
         *   profile (e.g., Kids profile) or if profile lookup failed transiently, suppresses display
         *   WITHOUT burning the reminder (`SUPPRESS_KEEP_PENDING`).
         */
        internal fun evaluateReminderDelivery(
            reminder: ReminderEntity,
            activeProfile: UserProfileEntity?,
            ownerProfile: UserProfileEntity?,
            rawRules: ParentRules,
            channel: ChannelEntity?,
            pref: ChannelPrefEntity?,
            source: PlaylistSourceEntity?,
        ): ReminderDeliveryDecision {
            if (reminder.channelId.isNotBlank()) {
                if (channel == null) return ReminderDeliveryDecision.MARK_FIRED_SKIP
                if (source == null || !source.enabled) return ReminderDeliveryDecision.MARK_FIRED_SKIP
                if (channel.visibility == "hidden" || pref?.hidden == true) {
                    return ReminderDeliveryDecision.MARK_FIRED_SKIP
                }
            }
            // Transient DB lookup failure: suppress without permanently burning the reminder.
            if (ownerProfile == null || activeProfile == null) {
                return ReminderDeliveryDecision.SUPPRESS_KEEP_PENDING
            }
            val customGroup = pref?.customGroup
            val sourceType = source?.sourceType
            val ownerRules = ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(rawRules, ownerProfile))
            val blockedForOwner = if (reminder.channelId.isBlank()) {
                ownerRules.restricted
            } else {
                val ch = channel!!
                !ParentalGate.allowsChannel(ch, ownerRules, customGroup) ||
                    !ProfileController.allowsChannel(ch, ownerProfile, customGroup, sourceType)
            }
            if (blockedForOwner) {
                return ReminderDeliveryDecision.MARK_FIRED_SKIP
            }

            val activeRules = ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(rawRules, activeProfile))
            val blockedForActive = if (reminder.channelId.isBlank()) {
                activeRules.restricted
            } else {
                val ch = channel!!
                !ParentalGate.allowsChannel(ch, activeRules, customGroup) ||
                    !ProfileController.allowsChannel(ch, activeProfile, customGroup, sourceType)
            }
            if (blockedForActive) {
                return ReminderDeliveryDecision.SUPPRESS_KEEP_PENDING
            }
            return ReminderDeliveryDecision.DELIVER
        }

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

        internal fun canPostNotifications(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            if (!manager.areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            return true
        }

        fun postReminderNotificationNow(context: Context, reminder: ReminderEntity): Boolean {
            if (!canPostNotifications(context)) return false
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false

            val localized = AppLocaleContext.wrap(context)
            ReminderScheduler.ensureNotificationChannel(localized)
            if (!channelAllowsPosting(manager.getNotificationChannel(ReminderScheduler.NOTIFICATION_CHANNEL_ID)?.importance)) return false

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
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(watchPendingIntent)
                .addAction(0, localized.getString(R.string.notif_reminder_watch_now), watchPendingIntent)
                .build()

            manager.notify(reminder.reminderId, ReminderScheduler.NOTIFICATION_ID_BASE, notification)
            return true
        }

        internal fun extractReminderTriggerEpochSec(intent: Intent?): Long? {
            if (intent == null) return null
            val hasExtra = intent.hasExtra(EXTRA_REMINDER_TRIGGER_EPOCH_SEC)
            val rawValue = if (hasExtra) intent.getLongExtra(EXTRA_REMINDER_TRIGGER_EPOCH_SEC, -1L) else -1L
            return extractReminderTriggerEpochSecRaw(hasExtra = hasExtra, rawValue = rawValue)
        }

        internal fun extractReminderTriggerEpochSecRaw(hasExtra: Boolean, rawValue: Long): Long? =
            if (hasExtra && rawValue > 0L) rawValue else null

        internal fun buildWatchReminderIntent(context: Context, reminder: ReminderEntity): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_WATCH_REMINDER)
                .setData(ReminderScheduler.reminderDataUri(reminder.reminderId))
                .putExtra(EXTRA_REMINDER_ID, reminder.reminderId)
                .putExtra(EXTRA_REMINDER_CHANNEL_ID, reminder.channelId)
                .putExtra(EXTRA_REMINDER_GAME_ID, reminder.gameId)
                .putExtra(EXTRA_REMINDER_TRIGGER_EPOCH_SEC, reminder.triggerEpochSec)
                .putExtra(EXTRA_INTERNAL_TOKEN, internalIntentToken(context))
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        const val ACTION_FIRE_REMINDER = ReminderScheduler.ACTION_FIRE_REMINDER
        const val ACTION_WATCH_REMINDER = ReminderScheduler.ACTION_WATCH_REMINDER
        const val EXTRA_REMINDER_ID = ReminderScheduler.EXTRA_REMINDER_ID
        const val EXTRA_REMINDER_CHANNEL_ID = ReminderScheduler.EXTRA_REMINDER_CHANNEL_ID
        const val EXTRA_REMINDER_GAME_ID = ReminderScheduler.EXTRA_REMINDER_GAME_ID
        const val EXTRA_REMINDER_TRIGGER_EPOCH_SEC = ReminderScheduler.EXTRA_REMINDER_TRIGGER_EPOCH_SEC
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
                // Synchronous commit prevents an immediate process kill from losing the freshly
                // generated secret after posting a PendingIntent notification carrying it.
                prefs.edit(commit = true) { putString(PREF_INTENT_SECRET, encoded) }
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
