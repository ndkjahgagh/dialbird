package com.dialbird.app.recording

import androidx.core.content.edit
import androidx.core.net.toUri
import com.dialbird.app.data.config.runSuspendCatching
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.vm.core.isAppProcessInForeground
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PaddedRecordingWindow(
    val startMs: Long,
    val endMs: Long,
    val prePaddingMinutes: Int,
    val postPaddingMinutes: Int,
)

/** Structured per-booking result of attempting to arm an Android OS alarm (D05/D07). */
data class ScheduleAlarmOutcome(
    val scheduled: Boolean,
    val exact: Boolean,
    val error: Throwable? = null,
)

/**
 * Who is asking [RecordingScheduler] to schedule a recording. [BACKGROUND] callers (e.g. the
 * PeriodicSyncWorker's Auto-DVR pass) must not call startForegroundService directly for an
 * already-airing window, because Android 12+ rejects background FGS starts.
 */
enum class RecordingStartMode { FOREGROUND, BACKGROUND }

/** How an already-due (non-future) recording gets its capture service started. */
enum class ImmediateStartPath {
    /** Window is in the future; the regular start alarm covers it. */
    NONE,
    /** Caller is in the foreground: start the service directly. */
    DIRECT_START,
    /** Background caller with exact-alarm access: arm an exact alarm for "now" (FGS-start exempt). */
    EXACT_ALARM,
    /** Background caller without exact-alarm access: try a direct start, may be denied by Android. */
    BEST_EFFORT_DIRECT_START,
}

/** What to do when a row already holds the unique (channelId, startMs) slot. */
enum class ExistingSlotAction {
    /** No row occupies the slot: plain insert. */
    INSERT,
    /** The occupant is a retryable failure (Android denied the start): replace it. */
    REPLACE_RETRYABLE,
    /** The occupant is a real/terminal recording: reject as a duplicate. */
    CONFLICT,
}

/** Pure decisions used by [RecordingScheduler]; kept free of Android types for JVM unit tests. */
object RecordingStartPolicy {
    fun immediateStartPath(
        future: Boolean,
        startMode: RecordingStartMode,
        exactAlarmsAllowed: Boolean,
    ): ImmediateStartPath = when {
        future -> ImmediateStartPath.NONE
        startMode == RecordingStartMode.FOREGROUND -> ImmediateStartPath.DIRECT_START
        exactAlarmsAllowed -> ImmediateStartPath.EXACT_ALARM
        else -> ImmediateStartPath.BEST_EFFORT_DIRECT_START
    }

    /**
     * A FAILED row whose only problem was Android refusing to start the capture service is retryable:
     * a later evaluation (typically from the foreground app) may legitimately start it.
     */
    fun isRetryableFailure(status: String, detailCode: String?, detail: String): Boolean =
        status == Recording.FAILED && (
            detailCode == RecordingDetailCodes.ANDROID_LIMIT ||
                (detailCode == null && detail == RecordingScheduler.ANDROID_LIMIT)
            )

    fun existingSlotAction(existingStatus: String?, existingDetailCode: String?, existingDetail: String?): ExistingSlotAction = when {
        existingStatus == null -> ExistingSlotAction.INSERT
        isRetryableFailure(existingStatus, existingDetailCode, existingDetail.orEmpty()) -> ExistingSlotAction.REPLACE_RETRYABLE
        else -> ExistingSlotAction.CONFLICT
    }
}

object RecordingScheduler {
    // Debug timings omit stream metadata. The hashed recording key correlates a single
    // capture across alarm delivery, service startup and its first committed media.
    internal fun traceStart(context: Context, id: String, step: String, scheduledMs: Long? = null) {
        if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        android.util.Log.d(
            "DialbirdDvrTiming",
            "key=${id.hashCode()} step=$step at=${System.currentTimeMillis()} elapsed=${android.os.SystemClock.elapsedRealtime()}" +
                (scheduledMs?.let { " scheduled=$it" } ?: ""),
        )
    }

    const val START = "com.dialbird.app.RECORD"
    const val STOP = "com.dialbird.app.STOP_RECORDING"
    const val ANDROID_LIMIT = "Android did not allow background recording. Open Dialbird before starting another recording."
    const val AFTER_BOOT = RecordingDetailCodes.AFTER_BOOT_LEGACY_MESSAGE
    internal const val RESUME_HINT = 2802
    internal const val RESUME_CHANNEL = "dialbird_recording_resume"
    internal const val PREF_NEEDS_RECORDING_RECONCILE = "needs_recording_reconcile"
    internal const val PREF_NEEDS_RECORDING_RECONCILE_ACTION = "needs_recording_reconcile_action"
    private const val PREF_PENDING_NAS_REMOVALS = "pending_nas_manifest_removals"
    private val moduleJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private val inFlightDeletions = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<RecordingRemoveResult>>()
    private val schedulerMutex = Mutex()

    /** Structured outcome for ID-based Auto-DVR retiming (D07/D05). */
    sealed class RetimeOutcome {
        data object Retimed : RetimeOutcome()
        data object StartedNow : RetimeOutcome()
        data class Skipped(val reason: String) : RetimeOutcome()
        data class AlarmFailed(val reason: String) : RetimeOutcome()
    }

    internal val RECOVERY_SYSTEM_ACTIONS: Set<String> = setOf(
        Intent.ACTION_BOOT_COMPLETED,
        Intent.ACTION_MY_PACKAGE_REPLACED,
        Intent.ACTION_TIME_CHANGED,
        Intent.ACTION_TIMEZONE_CHANGED,
        AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
    )

    internal fun isAllowlistedRecoverySystemAction(action: String?): Boolean =
        action != null && action in RECOVERY_SYSTEM_ACTIONS

    internal fun isBootSystemAction(systemAction: String?): Boolean =
        systemAction == Intent.ACTION_BOOT_COMPLETED

    internal fun markNeedsRecordingReconcile(context: Context, systemAction: String? = null) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
            prefs.edit(commit = true) {
                putBoolean(PREF_NEEDS_RECORDING_RECONCILE, true)
                if (!systemAction.isNullOrBlank()) {
                    putString(PREF_NEEDS_RECORDING_RECONCILE_ACTION, systemAction)
                }
            }
        }
    }

    internal fun needsRecordingReconcile(context: Context): Boolean = runCatching {
        context.applicationContext
            .getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
            .getBoolean(PREF_NEEDS_RECORDING_RECONCILE, false)
    }.getOrDefault(false)

    internal fun readPendingReconcileAction(context: Context): String? = runCatching {
        context.applicationContext
            .getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
            .getString(PREF_NEEDS_RECORDING_RECONCILE_ACTION, null)
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    internal fun clearNeedsRecordingReconcile(context: Context) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
            prefs.edit(commit = true) {
                putBoolean(PREF_NEEDS_RECORDING_RECONCILE, false)
                remove(PREF_NEEDS_RECORDING_RECONCILE_ACTION)
            }
        }
    }

    fun isDeleting(id: String): Boolean = inFlightDeletions.containsKey(id)

    /** Returns true when both IPTV Live and DVR modules are enabled in shared preferences. */
    fun isDvrModuleEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        val decoded by lazy {
            prefs.getString(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON, null)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { moduleJson.decodeFromString<EnabledAppModules>(raw) }.getOrNull() }
        }
        val iptvLive = if (prefs.contains(ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE)) {
            prefs.getBoolean(ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE, true)
        } else {
            decoded?.iptvLive ?: true
        }
        if (!iptvLive) return false
        return if (prefs.contains(ModulePreferenceKeys.PREF_MODULE_DVR)) {
            prefs.getBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, true)
        } else {
            decoded?.effectiveDvr ?: true
        }
    }

    internal fun recordingDataUri(recordingId: String): Uri {
        val encoded = java.net.URLEncoder.encode(recordingId, "UTF-8").replace("+", "%20")
        return "dialbird-recording:$encoded".toUri()
    }

    // Request code 0 preserves the identity of starts already scheduled on older installs.
    private const val START_REQUEST = 0
    private const val FINALIZATION_REQUEST = 1
    private const val RETRY_REQUEST = 2
    internal const val EXTRA_RETRY = "recording_retry"

    internal fun cancelAlarmForRecording(context: Context, recordingId: String) {
        for (request in intArrayOf(START_REQUEST, FINALIZATION_REQUEST, RETRY_REQUEST)) {
            val existingAlarm = PendingIntent.getBroadcast(
                context,
                request,
                alarmIntent(context, recordingId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            ) ?: continue
            context.getSystemService(AlarmManager::class.java)?.cancel(existingAlarm)
            existingAlarm.cancel()
        }
        context.getSystemService(NotificationManager::class.java)?.cancel(recordingId, RESUME_HINT)
    }

    internal data class PendingNasManifestRemoval(
        val targetId: String,
        val subdir: String,
        val recordingId: String,
    ) {
        fun encode(): String = "$targetId|$subdir|$recordingId"
        companion object {
            fun decode(raw: String): PendingNasManifestRemoval? {
                val first = raw.indexOf('|')
                val last = raw.lastIndexOf('|')
                if (first <= 0 || last <= first) return null
                return PendingNasManifestRemoval(
                    targetId = raw.substring(0, first),
                    subdir = raw.substring(first + 1, last),
                    recordingId = raw.substring(last + 1),
                )
            }
        }
    }

    @Synchronized
    internal fun recordPendingNasManifestRemoval(context: Context, targetId: String, subdir: String, recordingId: String) {
        val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        val cur = LinkedHashSet(prefs.getStringSet(PREF_PENDING_NAS_REMOVALS, emptySet()).orEmpty())
        val entry = PendingNasManifestRemoval(targetId, subdir, recordingId).encode()
        if (entry in cur) return
        while (cur.size >= 4096) cur.remove(cur.first())
        cur.add(entry)
        prefs.edit(commit = true) { putStringSet(PREF_PENDING_NAS_REMOVALS, LinkedHashSet(cur)) }
    }

    @Synchronized
    internal fun readPendingNasManifestRemovals(context: Context): List<PendingNasManifestRemoval> {
        val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        val snapshot: Set<String> = prefs.getStringSet(PREF_PENDING_NAS_REMOVALS, emptySet())
            ?.let { LinkedHashSet(it).toSet() }
            ?: emptySet()
        return snapshot.mapNotNull(PendingNasManifestRemoval::decode)
    }

    @Synchronized
    internal fun clearPendingNasManifestRemoval(context: Context, entry: PendingNasManifestRemoval) {
        val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        val cur = LinkedHashSet(prefs.getStringSet(PREF_PENDING_NAS_REMOVALS, emptySet()).orEmpty())
        if (cur.remove(entry.encode())) {
            prefs.edit { putStringSet(PREF_PENDING_NAS_REMOVALS, LinkedHashSet(cur)) }
        }
    }

    internal fun peakConcurrentInWindow(
        intervals: List<Pair<Long, Long>>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): Int = peakRecordingConcurrency(intervals, windowStartMs, windowEndMs)

    fun androidLimitMessage(context: Context): String =
        AppLocaleContext.wrap(context).getString(R.string.recordings_detail_android_limit)

    fun afterBootMessage(context: Context): String =
        AppLocaleContext.wrap(context).getString(R.string.recordings_detail_after_boot)

    fun isAfterBoot(item: Recording): Boolean = RecordingDetailCodes.isAfterBoot(item)

    fun expiredReason(context: Context, item: Recording): String {
        val loc = AppLocaleContext.wrap(context)
        return when {
            isAfterBoot(item) -> loc.getString(R.string.recordings_detail_missed_restart)
            item.status == Recording.ACTIVE -> loc.getString(R.string.recordings_detail_interrupted)
            else -> loc.getString(R.string.recordings_detail_missed_window)
        }
    }

    fun expiredDetailCode(item: Recording): String = when {
        isAfterBoot(item) -> RecordingDetailCodes.AFTER_BOOT
        item.status == Recording.ACTIVE -> RecordingDetailCodes.INTERRUPTED
        else -> RecordingDetailCodes.MISSED_WINDOW
    }

    fun applyPadding(
        startMs: Long,
        endMs: Long,
        prePaddingMinutes: Int = 0,
        postPaddingMinutes: Int = 0,
        nowMs: Long = System.currentTimeMillis(),
    ): PaddedRecordingWindow {
        val pre = DvrPaddingPolicy.clampPre(prePaddingMinutes)
        val post = DvrPaddingPolicy.clampPost(postPaddingMinutes)
        val adjustedStart = if (pre > 0 && startMs > nowMs) {
            maxOf(nowMs, startMs - pre * 60_000L)
        } else {
            startMs
        }
        val actualPre = if (startMs > adjustedStart) {
            ((startMs - adjustedStart) / 60_000L).toInt().coerceIn(0, pre)
        } else {
            0
        }
        val adjustedEnd = endMs + post * 60_000L
        return PaddedRecordingWindow(
            startMs = adjustedStart,
            endMs = adjustedEnd,
            prePaddingMinutes = actualPre,
            postPaddingMinutes = post,
        )
    }

    private fun waitForForeground(
        context: Context,
        item: Recording,
        messageOverride: String? = null,
    ): Boolean {
        // Even a live recording started without exact-alarm access needs eventual finalization.
        val armed = armFinalizationAlarm(context, item)
        showForegroundHint(context, item, messageOverride)
        return armed
    }

    private fun showForegroundHint(context: Context, item: Recording, messageOverride: String?) {
        val localized = AppLocaleContext.wrap(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled() || (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED)) return
        manager.createNotificationChannel(
            NotificationChannel(RESUME_CHANNEL, localized.getString(R.string.notif_interrupted_recordings_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, com.dialbird.app.MainActivity::class.java)
                .setAction(RecordingService.OPEN_LIBRARY)
                .putExtra(
                    com.dialbird.app.reminder.ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN,
                    com.dialbird.app.reminder.ReminderAlarmReceiver.internalIntentToken(context),
                )
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            item.id,
            RESUME_HINT,
            NotificationCompat.Builder(localized, RESUME_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_dialbird)
                .setContentTitle(localized.getString(R.string.notif_recording_interrupted_title))
                .setContentText(messageOverride ?: localized.getString(R.string.recordings_detail_after_boot))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setTimeoutAfter((item.endMs - System.currentTimeMillis()).coerceAtLeast(1L))
                .build(),
        )
    }

    internal fun shouldNotifyRecordingOutcome(finalStatus: String, detailCode: String?): Boolean {
        if (detailCode == RecordingDetailCodes.STOPPED_BY_USER) return false
        return finalStatus == Recording.FAILED || finalStatus == Recording.PARTIAL
    }

    internal suspend fun notifyRecordingOutcome(
        context: Context,
        item: Recording,
        finalStatus: String,
        reason: String,
        detailCode: String?,
    ) {
        if (!shouldNotifyRecordingOutcome(finalStatus, detailCode)) return
        val localized = AppLocaleContext.wrap(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled() || (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED)) return
        manager.createNotificationChannel(
            NotificationChannel(
                RESUME_CHANNEL,
                localized.getString(R.string.notif_interrupted_recordings_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val open = PendingIntent.getActivity(
            context,
            item.id.hashCode(),
            Intent(context, com.dialbird.app.MainActivity::class.java)
                .setAction(RecordingService.OPEN_LIBRARY)
                .putExtra(
                    com.dialbird.app.reminder.ReminderAlarmReceiver.EXTRA_INTERNAL_TOKEN,
                    com.dialbird.app.reminder.ReminderAlarmReceiver.internalIntentToken(context),
                )
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val status = localized.getString(
            if (finalStatus == Recording.PARTIAL) R.string.recordings_outcome_partial else R.string.recordings_outcome_failed,
        )
        val restricted = runCatching {
            val profileId = context.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
                .getString(com.dialbird.app.vm.ProfileController.PREF_ACTIVE_PROFILE_ID, null)
            com.dialbird.app.vm.ExternalProfilePolicy.load(
                DialbirdDatabase.getInstance(context), profileId, com.dialbird.app.data.config.ParentalControls(context),
            ).mutationRestricted
        }.getOrDefault(true)
        val name = if (restricted) localized.getString(R.string.app_name) else item.title.ifBlank { item.channelTitle }
        val title = "$status · $name"
        val body = reason.ifBlank { localized.getString(R.string.recordings_detail_interrupted) }
        manager.notify(
            "outcome_${item.id}",
            RESUME_HINT + 1,
            NotificationCompat.Builder(localized, RESUME_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_dialbird)
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    suspend fun finishUnavailable(
        context: Context,
        id: String,
        reason: String,
        detailCode: String? = null,
        allowSmbProbe: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        val dao = DialbirdDatabase.getInstance(context).recordingDao()
        val item = dao.find(id) ?: return@withContext
        if (item.status == Recording.SCHEDULED || item.status == Recording.ACTIVE) {
            item.finalizeOpenHlsPlaylists(context)
            val status = if (item.hasSavedMedia(context, allowSmbProbe = allowSmbProbe)) Recording.PARTIAL else Recording.FAILED
            val resolvedCode = detailCode ?: when {
                reason == ANDROID_LIMIT -> RecordingDetailCodes.ANDROID_LIMIT
                status == Recording.PARTIAL -> RecordingDetailCodes.PARTIAL
                else -> expiredDetailCode(item)
            }
            if (dao.transitionWithCode(id, item.status, status, reason, resolvedCode) != 0) {
                runCatching { notifyRecordingOutcome(context, item, status, reason, resolvedCode) }
            }
        }
    }

    fun hasExactAccess(context: Context): Boolean = Build.VERSION.SDK_INT < 31 ||
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun alarmIntent(context: Context, id: String) =
        Intent(context, RecordingAlarmReceiver::class.java)
            .setAction(START)
            .setData(recordingDataUri(id))
            .putExtra("id", id)

    private fun alarm(context: Context, id: String, request: Int = START_REQUEST) = PendingIntent.getBroadcast(
        context,
        request,
        alarmIntent(context, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    internal fun nextAlarmRetryMs(attempt: Int): Long? = when (attempt) {
        0 -> 5_000L
        1 -> 15_000L
        2 -> 45_000L
        else -> null
    }

    /** Separate identity so a late retry never replaces a new start or finalization alarm. */
    @android.annotation.SuppressLint("ScheduleExactAlarm")
    internal fun retryFailedAlarm(context: Context, intent: Intent) {
        if (intent.action != START || !isDvrModuleEnabled(context)) return
        val id = intent.getStringExtra("id")?.takeIf { it.isNotBlank() } ?: intent.data?.schemeSpecificPart ?: return
        val attempt = intent.getIntExtra(EXTRA_RETRY, 0)
        val delayMs = nextAlarmRetryMs(attempt) ?: return
        val pending = PendingIntent.getBroadcast(
            context, RETRY_REQUEST, alarmIntent(context, id).putExtra(EXTRA_RETRY, attempt + 1),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val at = android.os.SystemClock.elapsedRealtime() + delayMs
        if (hasExactAccess(context)) {
            try {
                manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
                return
            } catch (_: SecurityException) {
                // Exact alarm access changed during recovery.
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
    }

    internal enum class BootOrAlarmRecoveryAction {
        EXPIRE,
        WAIT_FOR_FOREGROUND,
        START_SPECIAL_USE,
        REARM_FUTURE,
    }

    internal fun decideRecoveryAction(
        systemAction: String?,
        startMs: Long,
        endMs: Long,
        nowMs: Long,
        afterBoot: Boolean,
    ): BootOrAlarmRecoveryAction {
        val isBootAction = isBootSystemAction(systemAction)
        return when {
            endMs <= nowMs -> BootOrAlarmRecoveryAction.EXPIRE
            startMs > nowMs -> BootOrAlarmRecoveryAction.REARM_FUTURE
            isBootAction && afterBoot -> BootOrAlarmRecoveryAction.WAIT_FOR_FOREGROUND
            else -> BootOrAlarmRecoveryAction.START_SPECIAL_USE
        }
    }

    internal const val EXTRA_START_BRIDGE = "dialbird.extra.START_BRIDGE"
    internal const val EXTRA_BOOT_RECOVERY = "dialbird.extra.BOOT_RECOVERY"

    fun service(context: Context, action: String, id: String) =
        Intent(context, RecordingService::class.java).setAction(action).putExtra("id", id)

    suspend fun markAfterBootAndWaitForForeground(context: Context, id: String) = withContext(Dispatchers.IO) {
        val dao = DialbirdDatabase.getInstance(context).recordingDao()
        val item = dao.find(id) ?: return@withContext
        val now = System.currentTimeMillis()
        if (item.endMs <= now) {
            finishUnavailable(context, item.id, expiredReason(context, item), expiredDetailCode(item))
            return@withContext
        }
        if (dao.transitionWithCode(item.id, item.status, item.status, afterBootMessage(context), RecordingDetailCodes.AFTER_BOOT) != 0) {
            val updated = dao.find(id) ?: item
            waitForForeground(context, updated)
        }
    }

    @android.annotation.SuppressLint("ScheduleExactAlarm")
    private fun arm(context: Context, item: Recording) {
        check(hasExactAccess(context)) { AppLocaleContext.wrap(context).getString(R.string.recordings_err_exact_alarms) }
        context.getSystemService(AlarmManager::class.java).setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            item.startMs,
            alarm(context, item.id),
        )
        traceStart(context, item.id, "armed", item.startMs)
    }

    /**
     * Arms the recording's exact start alarm for "now" so [RecordingAlarmReceiver] starts the capture
     * service from an FGS-start-exempt alarm delivery. Returns false when exact alarms are unavailable.
     */
    private fun armImmediateAlarm(context: Context, item: Recording): Boolean = try {
        arm(context, item.copy(startMs = System.currentTimeMillis()))
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    // Android 10 can push even an exact alarm out to five seconds after registration.
    // A slow transaction can consume the entire lead time of an initially future booking.
    private const val FOREGROUND_START_GUARD_MS = 5_000L

    internal fun guardForegroundStart(
        scope: CoroutineScope,
        item: Recording,
        startMode: RecordingStartMode,
        find: suspend (String) -> Recording?,
        nowMs: () -> Long = System::currentTimeMillis,
        start: (String) -> Unit,
    ) {
        if (startMode != RecordingStartMode.FOREGROUND) return
        val committedAt = nowMs()
        if (item.endMs <= committedAt || item.startMs > committedAt + FOREGROUND_START_GUARD_MS) return
        scope.launch {
            // Leave the exact alarm intact if the process goes away or Android denies this attempt.
            runSuspendCatching {
                delay((item.startMs - nowMs()).coerceIn(0L, FOREGROUND_START_GUARD_MS))
                val row = find(item.id) ?: return@runSuspendCatching
                if (row.status != Recording.SCHEDULED || row.sourceId == Recording.NAS_SHARED_SOURCE_ID ||
                    row.startMs != item.startMs || isAfterBoot(row)) return@runSuspendCatching
                if (nowMs() in row.startMs until row.endMs) start(row.id)
            }
        }
    }

    /**
     * Schedules (or starts immediately) a recording with optional Sports Overtime pre/post padding,
     * clamped via [DvrPaddingPolicy]. Capture window timestamps are adjusted while padding metadata
     * is stored on the resulting [Recording].
     */
    suspend fun schedule(
        context: Context,
        item: Recording,
        prePaddingMinutes: Int = 0,
        postPaddingMinutes: Int = 0,
        trims: List<ScheduledWindowTrim> = emptyList(),
        startMode: RecordingStartMode = RecordingStartMode.FOREGROUND,
    ): Recording {
        val now = System.currentTimeMillis()
        val window = applyPadding(
            startMs = item.startMs,
            endMs = item.endMs,
            prePaddingMinutes = prePaddingMinutes,
            postPaddingMinutes = postPaddingMinutes,
            nowMs = now,
        )
        val padded = item.copy(
            startMs = window.startMs,
            endMs = window.endMs,
            prePaddingMinutes = window.prePaddingMinutes,
            postPaddingMinutes = window.postPaddingMinutes,
        )
        addInternal(context, padded, now, trims, startMode)
        return padded
    }

    suspend fun add(
        context: Context,
        item: Recording,
        prePaddingMinutes: Int = 0,
        postPaddingMinutes: Int = 0,
    ) {
        if (prePaddingMinutes != 0 || postPaddingMinutes != 0) {
            schedule(context, item, prePaddingMinutes, postPaddingMinutes)
        } else {
            val normalized = item.copy(
                prePaddingMinutes = DvrPaddingPolicy.clampPre(item.prePaddingMinutes),
                postPaddingMinutes = DvrPaddingPolicy.clampPost(item.postPaddingMinutes),
            )
            addInternal(context, normalized, System.currentTimeMillis(), emptyList())
        }
    }

    private suspend fun addInternal(
        context: Context,
        item: Recording,
        now: Long,
        trims: List<ScheduledWindowTrim>,
        startMode: RecordingStartMode = RecordingStartMode.FOREGROUND,
    ) = withContext(Dispatchers.IO) {
        schedulerMutex.withLock {
            check(isDvrModuleEnabled(context)) { "DVR module is disabled." }
            val loc = AppLocaleContext.wrap(context)
            val db = DialbirdDatabase.getInstance(context)
            val dao = db.recordingDao()
            require(item.endMs > maxOf(now, item.startMs)) { loc.getString(R.string.recordings_err_window_ended) }
            val future = item.startMs > now
            val sources = db.playlistSourceDao().getEnabled()
            require(sources.any { it.id == item.sourceId }) { loc.getString(R.string.recordings_err_enable_source) }
            val secrets = CredentialStore.getInstance(context)
            val groups = MultiViewBudgetPolicy.groupAccounts(sources, secrets::getSecrets)
            val quota = ProviderQuota.forSource(item.sourceId, sources, groups)
            val recordToInsert = item.copy(
                detailCode = item.detailCode ?: if (future) RecordingDetailCodes.SCHEDULED else RecordingDetailCodes.ACTIVE,
                alarmRevision = if (future) maxOf(item.alarmRevision, 1L) else item.alarmRevision,
                appliedAlarmRevision = if (future) 0L else item.appliedAlarmRevision,
            )
            val trimmedToRearm = ArrayList<Recording>()
            val priorTrimSnapshots = ArrayList<Recording>()
            val trimmedStartChangedIds = HashSet<String>()
            db.runInWriteTransaction {
                requireCurrentAutoDvrRule(db)
                for (trim in trims) {
                    val cur = dao.find(trim.recordingId) ?: continue
                    if (cur.status != Recording.SCHEDULED) continue
                    val effStart = if (trim.trimStart) maxOf(cur.startMs, trim.startMs) else cur.startMs
                    val effEnd = if (trim.trimEnd) minOf(cur.endMs, trim.endMs) else cur.endMs
                    val effPre = if (trim.trimStart) DvrPaddingPolicy.clampPre(minOf(cur.prePaddingMinutes, trim.prePaddingMinutes)) else cur.prePaddingMinutes
                    val effPost = if (trim.trimEnd) DvrPaddingPolicy.clampPost(minOf(cur.postPaddingMinutes, trim.postPaddingMinutes)) else cur.postPaddingMinutes
                    if (effEnd > effStart && (effStart != cur.startMs || effEnd != cur.endMs || effPre != cur.prePaddingMinutes || effPost != cur.postPaddingMinutes)) {
                        if (effStart != cur.startMs) {
                            if (dao.updateScheduledWindow(cur.id, effStart, effEnd, effPre, effPost) == 1) {
                                priorTrimSnapshots.add(cur)
                                trimmedStartChangedIds.add(cur.id)
                                trimmedToRearm.add(
                                    cur.copy(
                                        startMs = effStart,
                                        endMs = effEnd,
                                        prePaddingMinutes = effPre,
                                        postPaddingMinutes = effPost,
                                        alarmRevision = cur.alarmRevision + 1L,
                                    ),
                                )
                            }
                        } else {
                            // End-only/padding trim does not move the start alarm; avoid bumping alarmRevision.
                            if (dao.updateScheduledEndAndPadding(cur.id, cur.startMs, effEnd, effPre, effPost) == 1) {
                                priorTrimSnapshots.add(cur)
                            }
                        }
                    }
                }
                val allPending = dao.pending()
                val overlappingAny = allPending.filter {
                    it.startMs < recordToInsert.endMs && recordToInsert.startMs < it.endMs
                }
                require(overlappingAny.none { it.channelId == recordToInsert.channelId }) {
                    loc.getString(R.string.recordings_err_duplicate_time)
                }
                val accountIntervals = overlappingAny
                    .filter { (groups[it.sourceId] ?: it.sourceId) == quota.account }
                    .map { it.startMs to it.endMs }
                require(peakConcurrentInWindow(accountIntervals, recordToInsert.startMs, recordToInsert.endMs) < quota.limit) {
                    loc.getString(R.string.recordings_err_connection_overlap)
                }
                val deviceIntervals = overlappingAny.map { it.startMs to it.endMs }
                require(peakConcurrentInWindow(deviceIntervals, recordToInsert.startMs, recordToInsert.endMs) < ProviderQuota.DEVICE_LIMIT) {
                    loc.getString(R.string.recordings_err_device_limit, ProviderQuota.DEVICE_LIMIT)
                }
                // M241: Clear any hidden Dismissed tombstone on this slot when the user manually schedules it.
                dao.deleteDismissedAtSlot(recordToInsert.channelId, recordToInsert.startMs)
                // The (channelId, startMs) unique index would make a plain insert fail when an earlier
                // attempt for the same airing was rejected by Android (FAILED / ANDROID_LIMIT). Reuse that
                // slot so the retry actually records instead of being silently counted as skipped.
                val occupant = dao.findBySlot(recordToInsert.channelId, recordToInsert.startMs)
                when (RecordingStartPolicy.existingSlotAction(occupant?.status, occupant?.detailCode, occupant?.detail)) {
                    ExistingSlotAction.INSERT -> Unit
                    ExistingSlotAction.REPLACE_RETRYABLE -> {
                        require(occupant != null && dao.deleteIdle(occupant.id) == 1) {
                            loc.getString(R.string.recordings_err_duplicate_time)
                        }
                    }
                    ExistingSlotAction.CONFLICT -> throw IllegalArgumentException(loc.getString(R.string.recordings_err_duplicate_time))
                }
                dao.insert(recordToInsert)
            }
            // D05: Arm OS alarms OUTSIDE the DB write transaction so AlarmManager IPC never holds the
            // SQLite write lock and failures trigger explicit compensating cleanup.
            if (future) {
                try {
                    arm(context, recordToInsert)
                    runSuspendCatching { dao.markAlarmRevisionApplied(recordToInsert.id, recordToInsert.alarmRevision) }
                } catch (e: RuntimeException) {
                    cancelAlarmForRecording(context, recordToInsert.id)
                    withContext(NonCancellable) {
                        runSuspendCatching { dao.deleteIdle(recordToInsert.id) }
                        rollbackNeighborTrims(context, dao, priorTrimSnapshots, trimmedStartChangedIds)
                    }
                    throw e
                }
            }
            val postCommitNow = System.currentTimeMillis()
            for (trimmedRec in trimmedToRearm) {
                if (trimmedRec.startMs > postCommitNow) {
                    // M129 / D05: Propagate outcome and record appliedAlarmRevision only when arming succeeded.
                    val outcome = rearm(context, trimmedRec)
                    if (outcome.scheduled) {
                        runSuspendCatching { dao.markAlarmRevisionApplied(trimmedRec.id, trimmedRec.alarmRevision) }
                    } else {
                        markNeedsRecordingReconcile(context)
                    }
                } else if (trimmedRec.endMs > postCommitNow) {
                    // Same background FGS restriction as below: a background caller hands the start to the
                    // exempt exact-alarm path when it can, and only falls back to a direct start otherwise.
                    val trimPath = RecordingStartPolicy.immediateStartPath(false, startMode, hasExactAccess(context))
                    if (!(trimPath == ImmediateStartPath.EXACT_ALARM && armImmediateAlarm(context, trimmedRec))) {
                        startDue(context, trimmedRec.id)
                    }
                }
            }
            if (future) {
                val app = context.applicationContext
                guardForegroundStart(RecordingAlarmReceiver.alarmScope, recordToInsert, startMode, dao::find) { id ->
                    if (isAppProcessInForeground() && isDvrModuleEnabled(app) && !RecordingService.isRunning(id)) {
                        traceStart(app, id, "foreground", recordToInsert.startMs)
                        ContextCompat.startForegroundService(app, service(app, START, id))
                    }
                }
                return@withLock
            }
            val startPath = RecordingStartPolicy.immediateStartPath(false, startMode, hasExactAccess(context))
            // Background callers (WorkManager) may not start a foreground service on Android 12+. Delivery of
            // an exact alarm is exempt, so hand the start to RecordingAlarmReceiver; the row stays SCHEDULED,
            // which reconcile() also starts on the next app open if the alarm is somehow never delivered.
            val armedForNow = startPath == ImmediateStartPath.EXACT_ALARM &&
                armImmediateAlarm(context, recordToInsert)
            if (!armedForNow) try {
                ContextCompat.startForegroundService(context, service(context, START, recordToInsert.id))
            } catch (e: RuntimeException) {
                val limitMsg = androidLimitMessage(context)
                finishUnavailable(context, recordToInsert.id, limitMsg, RecordingDetailCodes.ANDROID_LIMIT)
                // Compensate neighbor trims owned by this rejected immediate recording.
                withContext(NonCancellable) {
                    rollbackNeighborTrims(context, dao, priorTrimSnapshots, trimmedStartChangedIds)
                }
                throw IllegalStateException(limitMsg, e)
            }
        }
    }

    internal suspend fun rollbackNeighborTrimsWithDao(
        dao: RecordingDao,
        priorTrimSnapshots: List<Recording>,
        trimmedStartChangedIds: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
        rearmRestored: (Recording) -> ScheduleAlarmOutcome,
        onAlarmFailure: () -> Unit,
    ) {
        for (orig in priorTrimSnapshots) {
            runSuspendCatching {
                val startChanged = orig.id in trimmedStartChangedIds
                val restoredRows = if (startChanged) {
                    dao.updateScheduledWindow(orig.id, orig.startMs, orig.endMs, orig.prePaddingMinutes, orig.postPaddingMinutes)
                } else {
                    dao.updateScheduledEndAndPadding(orig.id, orig.startMs, orig.endMs, orig.prePaddingMinutes, orig.postPaddingMinutes)
                }
                if (restoredRows == 1 && startChanged && orig.startMs > nowMs) {
                    // Read back the committed alarmRevision (not stale pre-trim orig.alarmRevision).
                    val restored = dao.find(orig.id) ?: orig
                    val outcome = rearmRestored(restored)
                    if (outcome.scheduled) {
                        if (restored.alarmRevision > 0L) {
                            runSuspendCatching { dao.markAlarmRevisionApplied(restored.id, restored.alarmRevision) }
                        }
                    } else {
                        onAlarmFailure()
                    }
                }
            }
        }
    }

    private suspend fun rollbackNeighborTrims(
        context: Context,
        dao: RecordingDao,
        priorTrimSnapshots: List<Recording>,
        trimmedStartChangedIds: Set<String>,
    ) {
        rollbackNeighborTrimsWithDao(
            dao = dao,
            priorTrimSnapshots = priorTrimSnapshots,
            trimmedStartChangedIds = trimmedStartChangedIds,
            nowMs = System.currentTimeMillis(),
            rearmRestored = { restored -> rearm(context, restored) },
            onAlarmFailure = {
                markNeedsRecordingReconcile(context)
                RecordingReconcileWorker.enqueue(context)
            },
        )
    }

    internal suspend fun reconcileDeletedNasMedia(
        queueRepair: () -> Unit,
        removeIndex: () -> Boolean,
        clearRepair: () -> Unit,
    ) = withContext(NonCancellable) {
        // The persisted DELETING claim protects the media operation. Once confirmed,
        // index repair is independent of the local row and must survive cancellation.
        queueRepair()
        val complete = runCatching { removeIndex() }.getOrDefault(false) || run {
            delay(400L)
            runCatching { removeIndex() }.getOrDefault(false)
        }
        if (complete) clearRepair()
    }

    // Keep the original id so the local directory stays playable and survives orphan sweeps.
    internal fun retainedLocalPart(current: Recording): Recording = current.copy(
        status = Recording.PARTIAL,
        detail = "",
        detailCode = RecordingDetailCodes.PARTIAL,
        smbRelativePath = null,
        smbTargetId = null,
        safDocumentUri = null,
        adMarkersJson = null,
    )

    suspend fun remove(
        context: Context,
        item: Recording,
        forceRemoveRowOnly: Boolean = false,
    ): RecordingRemoveResult = withContext(Dispatchers.IO) {
        val db = DialbirdDatabase.getInstance(context)
        val dao = db.recordingDao()
        val deferred = kotlinx.coroutines.CompletableDeferred<RecordingRemoveResult>()
        val existingInFlight = inFlightDeletions.putIfAbsent(item.id, deferred)
        if (existingInFlight != null) {
            return@withContext existingInFlight.await()
        }
        var claimedDeleting = false
        var priorStatus = item.status
        val outcome: RecordingRemoveResult = try {
            val current = dao.find(item.id)
            val isExpiredSharedNasActive = current != null &&
                current.sourceId == Recording.NAS_SHARED_SOURCE_ID &&
                current.status == Recording.ACTIVE &&
                current.endMs > 0L &&
                current.endMs + SmbSharedDvrIndex.STALE_ACTIVE_GRACE_MS < System.currentTimeMillis()
            if (current == null) {
                RecordingRemoveResult.Removed
            } else if ((current.status == Recording.ACTIVE && !isExpiredSharedNasActive) || RecordingService.isRunning(current.id)) {
                RecordingRemoveResult.BlockedActive
            } else {
                priorStatus = current.status
                // Atomically claim durable DELETING state BEFORE touching storage so RecordingService
                // and RecordingAlarmReceiver can never admit this recording concurrently.
                val claimed = if (item.status == Recording.SCHEDULED) {
                    dao.claimScheduledCancellation(current.id) == 1
                } else if (current.status == Recording.DELETING) {
                    true
                } else if (isExpiredSharedNasActive) {
                    dao.claimDeletingExpiredSharedNas(current.id) == 1
                } else {
                    dao.claimDeleting(current.id) == 1
                }
                if (!claimed) {
                    RecordingRemoveResult.BlockedActive
                } else {
                    claimedDeleting = true
                    var preDeleteError: RecordingRemoveResult? = null
                    // Cancelling a booking never authorizes deleting an earlier capture.
                    // Check after the claim so a new writer cannot start between the two.
                    val cancelling = item.status == Recording.SCHEDULED
                    val hasLocalPart = (cancelling || forceRemoveRowOnly) &&
                        current.sourceId != Recording.NAS_SHARED_SOURCE_ID &&
                        current.mediaParts(context).any { it.isFile && it.length() > 0L }
                    val retainCapture = cancelling &&
                        (hasLocalPart || !current.smbRelativePath.isNullOrBlank() || !current.safDocumentUri.isNullOrBlank())
                    if (!forceRemoveRowOnly && !retainCapture) {
                        val smbRel = current.smbRelativePath
                        if (!smbRel.isNullOrBlank()) {
                            val smbConfig = CredentialStore.getInstance(context).getSmbDvrConfig()
                            if (!current.matchesSmbConfig(smbConfig)) {
                                preDeleteError = RecordingRemoveResult.NasTargetMismatch
                            } else {
                                when (val smbRes = SmbRecordingStorage.deleteRecordingResult(smbConfig, smbRel)) {
                                    is SmbDeleteResult.Failed -> {
                                        preDeleteError = RecordingRemoveResult.StorageDeleteFailed("SMB", smbRes.reason)
                                    }
                                    is SmbDeleteResult.Deleted, is SmbDeleteResult.NotFound -> {
                                        val cleanRel = SmbRecordingStorage.sanitizeRelativeFilePath(smbRel)
                                        val origSubdir = cleanRel?.substringBeforeLast('\\', "").orEmpty()
                                        priorStatus = Recording.FAILED // Never restore a playable row after irreversible removal.
                                        val tid = current.smbTargetId ?: SmbRecordingStorage.computeTargetId(smbConfig).orEmpty()
                                        val repair = PendingNasManifestRemoval(tid, origSubdir, current.id)
                                        reconcileDeletedNasMedia(
                                            queueRepair = { recordPendingNasManifestRemoval(context, tid, origSubdir, current.id) },
                                            removeIndex = { SmbSharedDvrIndex.removeRecording(smbConfig, current.id, subdirOverride = origSubdir) },
                                            clearRepair = { clearPendingNasManifestRemoval(context, repair) },
                                        )
                                    }
                                }
                            }
                        }
                        if (preDeleteError == null && !current.safDocumentUri.isNullOrBlank()) {
                            when (val safRes = RecordingStorage.deleteSafDocumentResult(context, current.safDocumentUri)) {
                                is SafDeleteResult.Failed -> {
                                    preDeleteError = RecordingRemoveResult.StorageDeleteFailed("SAF", safRes.reason)
                                }
                                is SafDeleteResult.Deleted, is SafDeleteResult.NotFound -> Unit
                            }
                        }
                    }
                    if (preDeleteError != null) {
                        if (priorStatus != Recording.DELETING) {
                            withContext(NonCancellable) { runSuspendCatching { dao.releaseDeleting(current.id, priorStatus) } }
                        }
                        preDeleteError
                    } else if (retainCapture || (forceRemoveRowOnly && hasLocalPart)) {
                        withContext(NonCancellable) {
                            db.runInWriteTransaction {
                                check(dao.find(current.id)?.status == Recording.DELETING)
                                val retained = if (retainCapture) current.copy(
                                    status = Recording.PARTIAL, detail = "", detailCode = RecordingDetailCodes.PARTIAL,
                                ) else retainedLocalPart(current)
                                dao.upsert(retained)
                            }
                        }
                        claimedDeleting = false
                        cancelAlarmForRecording(context, current.id)
                        RecordingRemoveResult.Removed
                    } else if (
                        run {
                            val shouldDismiss = priorStatus == Recording.SCHEDULED &&
                                current.sourceId != Recording.NAS_SHARED_SOURCE_ID &&
                                current.endMs > System.currentTimeMillis()
                            if (shouldDismiss) {
                                dao.dismissClaimedScheduled(current.id) != 1
                            } else {
                                withContext(NonCancellable) { dao.deleteIdle(current.id) != 1 }
                            }
                        }
                    ) {
                        if (priorStatus != Recording.DELETING) {
                            withContext(NonCancellable) { runSuspendCatching { dao.releaseDeleting(current.id, priorStatus) } }
                        }
                        RecordingRemoveResult.BlockedActive
                    } else {
                        claimedDeleting = false
                        cancelAlarmForRecording(context, current.id)
                        if (!forceRemoveRowOnly && current.sourceId != Recording.NAS_SHARED_SOURCE_ID) {
                            runCatching { current.directory(context) }.getOrNull()
                                ?.takeIf { it.exists() }
                                ?.let { localDir -> runCatching { localDir.deleteRecursively() } }
                        }
                        RecordingRemoveResult.Removed
                    }
                }
            }
        } catch (t: Throwable) {
            if (claimedDeleting && priorStatus != Recording.DELETING) {
                withContext(NonCancellable) { runSuspendCatching { dao.releaseDeleting(item.id, priorStatus) } }
            }
            deferred.completeExceptionally(t)
            throw t
        } finally {
            inFlightDeletions.remove(item.id, deferred)
        }
        deferred.complete(outcome)
        outcome
    }

    internal enum class RecordingAlarmAction {
        REARM_FUTURE,
        REARM_FINALIZATION,
        START_DUE,
        FINISH_UNAVAILABLE,
    }

    internal fun decideRecordingAlarmAction(
        status: String,
        startMs: Long,
        endMs: Long,
        isAfterBoot: Boolean,
        nowMs: Long,
    ): RecordingAlarmAction = when {
        status == Recording.SCHEDULED && startMs > nowMs + 2_000L -> RecordingAlarmAction.REARM_FUTURE
        endMs <= nowMs -> RecordingAlarmAction.FINISH_UNAVAILABLE
        isAfterBoot -> RecordingAlarmAction.REARM_FINALIZATION
        else -> RecordingAlarmAction.START_DUE
    }

    @android.annotation.SuppressLint("ScheduleExactAlarm")
    internal fun armFinalizationAlarm(
        context: Context,
        item: Recording,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val triggerAt = maxOf(item.endMs, nowMs + 1_000L)
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return false
        val pending = alarm(context, item.id, FINALIZATION_REQUEST)
        if (hasExactAccess(context)) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                return true
            } catch (_: SecurityException) {
            } catch (_: IllegalStateException) {
            } catch (_: RuntimeException) {
                return false
            }
        }
        return try {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    internal fun rearmPublic(context: Context, item: Recording): ScheduleAlarmOutcome = rearm(context, item)

    internal fun rearmWithFallback(
        hasExactAccess: () -> Boolean,
        exact: () -> Unit,
        inexact: () -> Unit,
    ): ScheduleAlarmOutcome {
        if (hasExactAccess()) {
            try {
                exact()
                return ScheduleAlarmOutcome(scheduled = true, exact = true)
            } catch (e: SecurityException) {
                if (hasExactAccess()) {
                    return ScheduleAlarmOutcome(scheduled = false, exact = false, error = e)
                }
            } catch (e: IllegalStateException) {
                if (hasExactAccess()) {
                    return ScheduleAlarmOutcome(scheduled = false, exact = false, error = e)
                }
            } catch (e: RuntimeException) {
                return ScheduleAlarmOutcome(scheduled = false, exact = false, error = e)
            }
        }
        return try {
            inexact()
            ScheduleAlarmOutcome(scheduled = true, exact = false)
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            ScheduleAlarmOutcome(scheduled = false, exact = false, error = e)
        }
    }

    private fun rearm(context: Context, item: Recording): ScheduleAlarmOutcome = rearmWithFallback(
        hasExactAccess = { hasExactAccess(context) },
        exact = { arm(context, item) },
        inexact = {
            val alarms = context.getSystemService(AlarmManager::class.java)
                ?: throw IllegalStateException("AlarmManager unavailable")
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.startMs, alarm(context, item.id))
        },
    )

    /**
     * D07: ID-based Auto-DVR guide-shift retiming for an existing scheduled recording.
     * Updates Room by ID via [RecordingDao.updateScheduledWindow] (which increments `alarmRevision`
     * and enforces `status='Scheduled' AND userOverridden=0`), checks channel + account quota + device
     * concurrency (excluding itself), replaces the OS alarm atomically without pre-cancelling, and
     * marks `appliedAlarmRevision` ONLY when the OS alarm actually succeeded.
     */
    suspend fun retimeScheduledRecording(
        context: Context,
        recordingId: String,
        newStartMs: Long,
        newEndMs: Long,
        newTitle: String,
        programUid: String,
        startMode: RecordingStartMode = RecordingStartMode.BACKGROUND,
    ): RetimeOutcome = withContext(Dispatchers.IO) {
        schedulerMutex.withLock {
            if (!isDvrModuleEnabled(context)) return@withLock RetimeOutcome.Skipped("dvr_disabled")
            val db = DialbirdDatabase.getInstance(context)
            val dao = db.recordingDao()
            val sources = db.playlistSourceDao().getEnabled()
            val secrets = CredentialStore.getInstance(context)
            val groups = MultiViewBudgetPolicy.groupAccounts(sources, secrets::getSecrets)
            retimeScheduledRecordingWithDao(
                dao = dao,
                runInWriteTx = { block -> db.runInWriteTransaction { block() } },
                recordingId = recordingId,
                newStartMs = newStartMs,
                newEndMs = newEndMs,
                newTitle = newTitle,
                programUid = programUid,
                nowMs = System.currentTimeMillis(),
                accountGroup = { srcId -> groups[srcId] ?: srcId },
                quotaForSource = { srcId -> ProviderQuota.forSource(srcId, sources, groups) },
                armFutureAlarm = { rec -> rearm(context, rec) },
                startDueNow = { rec ->
                    val path = RecordingStartPolicy.immediateStartPath(false, startMode, hasExactAccess(context))
                    if (path == ImmediateStartPath.EXACT_ALARM && armImmediateAlarm(context, rec)) {
                        ScheduleAlarmOutcome(scheduled = true, exact = true)
                    } else {
                        startDue(context, rec.id)
                        val after = runSuspendCatching { dao.find(rec.id) }.getOrNull()
                        if (after == null || after.status != Recording.SCHEDULED || RecordingService.isRunning(rec.id)) {
                            ScheduleAlarmOutcome(scheduled = true, exact = false)
                        } else {
                            // Never re-arm a past startMs or mark appliedAlarmRevision when capture did not start.
                            ScheduleAlarmOutcome(scheduled = false, exact = false, error = IllegalStateException("Deferred start not launched"))
                        }
                    }
                },
                onAlarmFailure = {
                    RecordingReconcileWorker.enqueue(context)
                },
            )
        }
    }

    private sealed class RetimeTxResult {
        data class Proceed(val recording: Recording) : RetimeTxResult()
        data class Skipped(val reason: String) : RetimeTxResult()
    }

    internal suspend fun retimeScheduledRecordingWithDao(
        dao: RecordingDao,
        runInWriteTx: suspend (suspend () -> Any?) -> Any?,
        recordingId: String,
        newStartMs: Long,
        newEndMs: Long,
        newTitle: String,
        programUid: String,
        nowMs: Long = System.currentTimeMillis(),
        accountGroup: (String) -> String = { it },
        quotaForSource: (String) -> ProviderQuota = { srcId -> ProviderQuota(srcId, ProviderQuota.DEVICE_LIMIT) },
        armFutureAlarm: (Recording) -> ScheduleAlarmOutcome,
        startDueNow: suspend (Recording) -> ScheduleAlarmOutcome = { armFutureAlarm(it) },
        onAlarmFailure: () -> Unit = {},
    ): RetimeOutcome {
        if (recordingId.isBlank() || newEndMs <= newStartMs || newEndMs <= nowMs) {
            return RetimeOutcome.Skipped("invalid_window")
        }
        val txResult = runInWriteTx {
            val existing = dao.find(recordingId) ?: return@runInWriteTx RetimeTxResult.Skipped("not_found")
            if (existing.status != Recording.SCHEDULED || existing.userOverridden) {
                return@runInWriteTx RetimeTxResult.Skipped("ineligible")
            }
            val alreadyAtTarget = existing.startMs == newStartMs &&
                existing.endMs == newEndMs &&
                existing.title == newTitle &&
                existing.programUid == programUid
            if (alreadyAtTarget) {
                return@runInWriteTx if (existing.appliedAlarmRevision >= existing.alarmRevision && existing.startMs > nowMs) {
                    RetimeTxResult.Skipped("already_at_target")
                } else {
                    RetimeTxResult.Proceed(existing)
                }
            }
            // D07: Exclude [recordingId] itself when checking overlaps & concurrency so shifting a booking
            // onto an overlapping interval (e.g. 20:00 -> 19:40 or 20:00 -> 20:20) is never rejected.
            val otherPending = dao.pending().filter { it.id != existing.id }
            val overlappingOther = otherPending.filter { it.startMs < newEndMs && newStartMs < it.endMs }
            if (overlappingOther.any { it.channelId == existing.channelId }) {
                return@runInWriteTx RetimeTxResult.Skipped("channel_overlap")
            }
            val quota = quotaForSource(existing.sourceId)
            val accountIntervals = overlappingOther
                .filter { accountGroup(it.sourceId) == quota.account }
                .map { it.startMs to it.endMs }
            if (peakConcurrentInWindow(accountIntervals, newStartMs, newEndMs) >= quota.limit) {
                return@runInWriteTx RetimeTxResult.Skipped("connection_overlap")
            }
            val deviceIntervals = overlappingOther.map { it.startMs to it.endMs }
            if (peakConcurrentInWindow(deviceIntervals, newStartMs, newEndMs) >= ProviderQuota.DEVICE_LIMIT) {
                return@runInWriteTx RetimeTxResult.Skipped("device_limit")
            }
            if (newStartMs != existing.startMs) {
                dao.deleteDismissedAtSlot(existing.channelId, newStartMs)
                val occupant = dao.findBySlot(existing.channelId, newStartMs)
                if (occupant != null && occupant.id != existing.id) {
                    when (RecordingStartPolicy.existingSlotAction(occupant.status, occupant.detailCode, occupant.detail)) {
                        ExistingSlotAction.INSERT -> Unit
                        ExistingSlotAction.REPLACE_RETRYABLE -> {
                            if (dao.deleteIdle(occupant.id) != 1) {
                                return@runInWriteTx RetimeTxResult.Skipped("slot_occupant_busy")
                            }
                        }
                        ExistingSlotAction.CONFLICT -> return@runInWriteTx RetimeTxResult.Skipped("slot_conflict")
                    }
                }
            }
            val rows = dao.updateScheduledWindow(
                id = recordingId,
                startTimeMs = newStartMs,
                endTimeMs = newEndMs,
                title = newTitle,
                programUid = programUid,
            )
            if (rows == 1) {
                dao.find(recordingId)?.let(RetimeTxResult::Proceed) ?: RetimeTxResult.Skipped("not_found")
            } else {
                RetimeTxResult.Skipped("row_not_updated")
            }
        } as? RetimeTxResult ?: return RetimeOutcome.Skipped("tx_aborted")

        val updated = when (txResult) {
            is RetimeTxResult.Skipped -> return RetimeOutcome.Skipped(txResult.reason)
            is RetimeTxResult.Proceed -> txResult.recording
        }

        // Replace the OS alarm in-place via PendingIntent.FLAG_UPDATE_CURRENT (same request=0 & data URI)
        // instead of cancelling first, eliminating the zero-alarm window if arming fails or process dies.
        val isFuture = updated.startMs > nowMs
        val outcome = if (isFuture) {
            armFutureAlarm(updated)
        } else {
            startDueNow(updated)
        }
        if (outcome.scheduled) {
            if (updated.alarmRevision > 0L) {
                runSuspendCatching { dao.markAlarmRevisionApplied(updated.id, updated.alarmRevision) }
            }
            return if (isFuture) RetimeOutcome.Retimed else RetimeOutcome.StartedNow
        }
        onAlarmFailure()
        return RetimeOutcome.AlarmFailed(outcome.error?.message ?: "alarm_not_scheduled")
    }

    internal suspend fun reconcileFutureAlarmsWithDao(
        pendingItems: List<Recording>,
        dao: RecordingDao,
        systemAction: String?,
        nowMs: Long,
        rearmFuture: (Recording) -> ScheduleAlarmOutcome,
    ): Pair<Boolean, List<Pair<Recording, BootOrAlarmRecoveryAction>>> {
        var allFutureArmed = true
        val deferredItems = ArrayList<Pair<Recording, BootOrAlarmRecoveryAction>>()
        for (item in pendingItems) {
            val action = decideRecoveryAction(systemAction, item.startMs, item.endMs, nowMs, isAfterBoot(item))
            if (action == BootOrAlarmRecoveryAction.REARM_FUTURE) {
                // D05 / M129: Propagate per-booking outcome and record appliedAlarmRevision ONLY on success.
                val outcome = rearmFuture(item)
                if (outcome.scheduled) {
                    if (item.alarmRevision > 0L) {
                        runSuspendCatching { dao.markAlarmRevisionApplied(item.id, item.alarmRevision) }
                    }
                } else {
                    allFutureArmed = false
                }
            } else {
                deferredItems.add(item to action)
            }
        }
        return allFutureArmed to deferredItems
    }

    /**
     * Restore future alarms and continue interrupted windows without replacing any saved media.
     * Returns `true` when every scheduled booking reconciled cleanly (and the pending recovery marker
     * was cleared), or `false` when ANY booking failed to arm so recovery stays pending (D05).
     */
    suspend fun reconcile(context: Context, systemAction: String? = null): Boolean = withContext(Dispatchers.IO) {
        schedulerMutex.withLock {
            if (!isDvrModuleEnabled(context)) {
                clearNeedsRecordingReconcile(context)
                return@withLock true
            }
            val isBootAction = isBootSystemAction(systemAction)
            val exactAccessNow = hasExactAccess(context)
            val exactPermissionRestored = systemAction == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED &&
                exactAccessNow
            val dao = DialbirdDatabase.getInstance(context).recordingDao()
            val now = System.currentTimeMillis()
            // Re-arm future alarms and handle pending items FIRST so boot/system BroadcastReceiver
            // goAsync() budgets are never exhausted by slow storage/SMB recovery probes.
            val pendingRaw = dao.pending()
            val unapplied = runSuspendCatching { dao.pendingUnappliedAlarms() }.getOrDefault(emptyList())
            val pendingItems = (pendingRaw + unapplied)
                .distinctBy { it.id }
                .filter {
                    it.sourceId != Recording.NAS_SHARED_SOURCE_ID && !RecordingService.isRunning(it.id)
                }
            if (exactPermissionRestored) {
                val nm = context.getSystemService(NotificationManager::class.java)
                for (item in pendingItems) {
                    runCatching { nm?.cancel(item.id, RESUME_HINT) }
                }
            }
            var (allFutureArmed, deferredItems) = reconcileFutureAlarmsWithDao(
                pendingItems = pendingItems,
                dao = dao,
                systemAction = systemAction,
                nowMs = now,
                rearmFuture = { item -> rearm(context, item) },
            )
            if (!exactAccessNow) {
                val firstScheduled = pendingItems.firstOrNull { it.status == Recording.SCHEDULED && it.endMs > now }
                if (firstScheduled != null) {
                    runCatching {
                        // A permission hint must not schedule finalization for a future start.
                        showForegroundHint(
                            context = context,
                            item = firstScheduled,
                            messageOverride = AppLocaleContext.wrap(context).getString(R.string.recordings_err_exact_alarms),
                        )
                    }
                }
            }
            for ((item, action) in deferredItems) {
                when (action) {
                    BootOrAlarmRecoveryAction.EXPIRE -> {
                        traceStart(context, item.id, "expired_reconcile", item.startMs)
                        finishUnavailable(
                            context = context,
                            id = item.id,
                            reason = expiredReason(context, item),
                            detailCode = expiredDetailCode(item),
                            allowSmbProbe = systemAction == null,
                        )
                    }
                    BootOrAlarmRecoveryAction.WAIT_FOR_FOREGROUND -> {
                        // An earlier boot-recovery start was denied on this device; keep waiting until app open.
                        if (!waitForForeground(context, item)) {
                            allFutureArmed = false
                        }
                    }
                    BootOrAlarmRecoveryAction.START_SPECIAL_USE -> {
                        if (systemAction == null && isAfterBoot(item)) {
                            context.getSystemService(NotificationManager::class.java)?.cancel(item.id, RESUME_HINT)
                        }
                        startDue(
                            context = context,
                            id = item.id,
                            fromBootRecovery = isBootAction,
                            fromNonBootSystemAction = systemAction != null && !isBootAction,
                        )
                    }
                    BootOrAlarmRecoveryAction.REARM_FUTURE -> Unit
                }
            }
            // Recover any orphaned DELETING rows left behind if the process died mid-delete.
            // Skip remote SMB TCP probes during boot/system broadcasts so offline NAS never blocks
            // goAsync() or misclassifies valid NAS recordings as FAILED; foreground reconcile recovers them.
            val allowSmbProbe = systemAction == null
            for (orphan in dao.deleting()) {
                if (isDeleting(orphan.id)) continue
                if (!allowSmbProbe && !orphan.smbRelativePath.isNullOrBlank()) continue
                val fallbackStatus = if (orphan.hasSavedMedia(context, allowSmbProbe = allowSmbProbe)) {
                    Recording.PARTIAL
                } else {
                    Recording.FAILED
                }
                withContext(NonCancellable) { runSuspendCatching { dao.releaseDeleting(orphan.id, fallbackStatus) } }
            }
            // M48: Foreground-only orphan sweep for unreferenced internal recording directories (>5 min old).
            if (systemAction == null) {
                runSuspendCatching {
                    val rootDir = java.io.File(context.noBackupFilesDir, "recordings")
                    if (rootDir.isDirectory) {
                        val knownIds = dao.getAll().mapTo(HashSet()) { it.id }
                        val minAgeCutoff = System.currentTimeMillis() - 5L * 60_000L
                        rootDir.listFiles()?.forEach { child ->
                            if (child.isDirectory &&
                                child.name !in knownIds &&
                                !RecordingService.isRunning(child.name) &&
                                !isDeleting(child.name) &&
                                child.lastModified() < minAgeCutoff &&
                                runCatching { java.util.UUID.fromString(child.name) }.isSuccess
                            ) {
                                runCatching { child.deleteRecursively() }
                            }
                        }
                    }
                }
            }
            if (!allFutureArmed) {
                // D05: Retain durable reconcile marker whenever ANY booking failed to arm its OS alarm.
                markNeedsRecordingReconcile(context, systemAction)
                return@withLock false
            }
            // D05: Clear durable reconcile marker ONLY after all pending recordings completed without failure.
            clearNeedsRecordingReconcile(context)
            return@withLock true
        }
    }

    @Volatile
    private var foregroundDueWatcherJob: Job? = null

    /**
     * `M129`: While the host activity is in the foreground and exact-alarm access is revoked,
     * polls every 30 s for due `SCHEDULED` recordings so they start on time without relying on
     * background FGS exemptions.
     */
    fun startForegroundDueWatcher(context: Context, scope: CoroutineScope) {
        val appContext = context.applicationContext
        foregroundDueWatcherJob?.cancel()
        foregroundDueWatcherJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(30_000L)
                if (!isDvrModuleEnabled(appContext) || hasExactAccess(appContext)) continue
                runSuspendCatching {
                    val now = System.currentTimeMillis()
                    val dao = DialbirdDatabase.getInstance(appContext).recordingDao()
                    val due = dao.pending().filter {
                        it.status == Recording.SCHEDULED &&
                            it.sourceId != Recording.NAS_SHARED_SOURCE_ID &&
                            it.startMs <= now &&
                            it.endMs > now &&
                            !RecordingService.isRunning(it.id)
                    }
                    for (rec in due) {
                        startDue(appContext, rec.id)
                    }
                }
            }
        }
    }

    fun stopForegroundDueWatcher() {
        foregroundDueWatcherJob?.cancel()
        foregroundDueWatcherJob = null
    }

    /** `M129`: Keep a scheduled row intact instead of failing with `ANDROID_LIMIT` when exact-alarm access is revoked. */
    internal fun shouldKeepScheduledOnStartDenied(
        fromBootRecovery: Boolean,
        hasExactAlarmAccess: Boolean,
    ): Boolean = fromBootRecovery || !hasExactAlarmAccess

    private val startBridgeLock = Any()
    @Volatile
    private var startBridgeWakeLock: PowerManager.WakeLock? = null

    /**
     * M167: Reference-counted bridging wakelock covering the gap between [RecordingAlarmReceiver]
     * finishing its broadcast (`pending.finish()`) and [RecordingService.runRecording] acquiring its own lock.
     */
    internal fun acquireStartBridgeWakeLock(context: Context) {
        synchronized(startBridgeLock) {
            runCatching {
                val wl = startBridgeWakeLock ?: context.applicationContext
                    .getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dialbird:RecordingStart")
                    ?.apply { setReferenceCounted(true) }
                    ?.also { startBridgeWakeLock = it }
                wl?.acquire(60_000L)
            }
        }
    }

    internal fun releaseStartBridgeWakeLock() {
        synchronized(startBridgeLock) {
            runCatching {
                val wl = startBridgeWakeLock
                if (wl != null && wl.isHeld) {
                    wl.release()
                }
            }
        }
    }

    suspend fun startDue(
        context: Context,
        id: String,
        fromBootRecovery: Boolean = false,
        fromNonBootSystemAction: Boolean = false,
    ) {
        if (!isDvrModuleEnabled(context)) {
            cancelAlarmForRecording(context, id)
            return
        }
        val intent = service(context, START, id).apply {
            putExtra(EXTRA_START_BRIDGE, true)
            if (fromBootRecovery) putExtra(EXTRA_BOOT_RECOVERY, true)
        }
        acquireStartBridgeWakeLock(context)
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (_: RuntimeException) {
            releaseStartBridgeWakeLock()
            val hasExact = hasExactAccess(context)
            if (fromBootRecovery) {
                markAfterBootAndWaitForForeground(context, id)
            } else if (fromNonBootSystemAction) {
                // D05: TIME_SET / TIMEZONE_CHANGED / SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
                // must never stamp AFTER_BOOT on an active/scheduled recording or kill it with ANDROID_LIMIT.
                val item = runSuspendCatching {
                    withContext(Dispatchers.IO) { DialbirdDatabase.getInstance(context).recordingDao().find(id) }
                }.getOrNull()
                if (item != null && item.endMs > System.currentTimeMillis()) {
                    val handedToAlarm = hasExact && armImmediateAlarm(context, item)
                    if (!handedToAlarm) {
                        runCatching {
                            waitForForeground(
                                context = context,
                                item = item,
                                messageOverride = if (hasExact) {
                                    androidLimitMessage(context)
                                } else {
                                    AppLocaleContext.wrap(context).getString(R.string.recordings_err_exact_alarms)
                                },
                            )
                        }
                    }
                }
            } else if (shouldKeepScheduledOnStartDenied(fromBootRecovery = false, hasExactAlarmAccess = hasExact)) {
                // M129: Inexact alarm fired in background without exact-alarm FGS exemption;
                // leave the row SCHEDULED and prompt the user to open Dialbird instead of marking FAILED.
                val item = runSuspendCatching {
                    withContext(Dispatchers.IO) { DialbirdDatabase.getInstance(context).recordingDao().find(id) }
                }.getOrNull()
                if (item != null && item.endMs > System.currentTimeMillis()) {
                    runCatching {
                        waitForForeground(
                            context = context,
                            item = item,
                            messageOverride = AppLocaleContext.wrap(context).getString(R.string.recordings_err_exact_alarms),
                        )
                    }
                }
            } else {
                finishUnavailable(context, id, androidLimitMessage(context), RecordingDetailCodes.ANDROID_LIMIT)
            }
        }
    }
}

class RecordingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == RecordingScheduler.START) {
            intent.getStringExtra("id")?.let { RecordingScheduler.traceStart(context, it, "alarm") }
        }
        val appContext = context.applicationContext
        if (!RecordingScheduler.isDvrModuleEnabled(appContext)) {
            if (intent.action == RecordingScheduler.START) {
                val cancelId = intent.getStringExtra("id")?.takeIf { it.isNotBlank() }
                    ?: intent.data?.encodedSchemeSpecificPart?.let(Uri::decode)
                    ?: intent.data?.schemeSpecificPart
                cancelId?.let { id ->
                    RecordingScheduler.cancelAlarmForRecording(appContext, id)
                }
            }
            return
        }
        val isStartAction = intent.action == RecordingScheduler.START
        if (!isStartAction && !RecordingScheduler.isAllowlistedRecoverySystemAction(intent.action)) {
            return
        }
        if (!isStartAction) {
            // D05: Persist durable reconcile marker BEFORE entering goAsync() budget so a timeout,
            // exception, or process kill leaves follow-up work discoverable.
            RecordingScheduler.markNeedsRecordingReconcile(appContext, intent.action)
        }
        val pending = goAsync()
        launchBoundedBroadcast(
            onFinish = { pending.finish() },
            onFailure = {
                if (isStartAction) {
                    RecordingScheduler.retryFailedAlarm(appContext, intent)
                } else {
                    RecordingReconcileWorker.enqueue(appContext, intent.action)
                }
            },
        ) {
            if (isStartAction) {
                val id = intent.getStringExtra("id")?.takeIf { it.isNotBlank() }
                    ?: intent.data?.encodedSchemeSpecificPart?.let(Uri::decode)
                    ?: intent.data?.schemeSpecificPart
                    ?: return@launchBoundedBroadcast
                if (!RecordingScheduler.isDvrModuleEnabled(appContext)) {
                    RecordingScheduler.cancelAlarmForRecording(appContext, id)
                    return@launchBoundedBroadcast
                }
                RecordingScheduler.traceStart(appContext, id, "alarm_io")
                val dao = DialbirdDatabase.getInstance(appContext).recordingDao()
                val item = dao.find(id) ?: return@launchBoundedBroadcast
                RecordingScheduler.traceStart(appContext, id, "alarm_read", item.startMs)
                if (item.sourceId == Recording.NAS_SHARED_SOURCE_ID) return@launchBoundedBroadcast
                if (RecordingService.isRunning(id) || item.status !in setOf(Recording.ACTIVE, Recording.SCHEDULED)) return@launchBoundedBroadcast
                val now = System.currentTimeMillis()
                when (
                    RecordingScheduler.decideRecordingAlarmAction(
                        status = item.status,
                        startMs = item.startMs,
                        endMs = item.endMs,
                        isAfterBoot = RecordingScheduler.isAfterBoot(item),
                        nowMs = now,
                    )
                ) {
                    RecordingScheduler.RecordingAlarmAction.REARM_FUTURE -> {
                        // M129 / D05: Always propagate outcome and mark appliedAlarmRevision only on success.
                        val outcome = RecordingScheduler.rearmPublic(appContext, item)
                        if (outcome.scheduled) {
                            if (item.alarmRevision > 0L) {
                                runSuspendCatching { dao.markAlarmRevisionApplied(item.id, item.alarmRevision) }
                            }
                        } else {
                            RecordingReconcileWorker.enqueue(appContext)
                        }
                    }
                    RecordingScheduler.RecordingAlarmAction.REARM_FINALIZATION -> {
                        RecordingScheduler.armFinalizationAlarm(appContext, item, now)
                    }
                    RecordingScheduler.RecordingAlarmAction.START_DUE -> {
                        RecordingScheduler.startDue(appContext, id)
                    }
                    RecordingScheduler.RecordingAlarmAction.FINISH_UNAVAILABLE -> {
                        RecordingScheduler.traceStart(appContext, id, "expired_alarm", item.startMs)
                        RecordingScheduler.finishUnavailable(
                            appContext,
                            id,
                            RecordingScheduler.expiredReason(appContext, item),
                            RecordingScheduler.expiredDetailCode(item),
                            allowSmbProbe = false,
                        )
                    }
                }
            } else {
                val allReconciled = RecordingScheduler.reconcile(appContext, systemAction = intent.action)
                if (!allReconciled) {
                    RecordingReconcileWorker.enqueue(appContext, intent.action)
                }
            }
        }
    }

    companion object {
        internal const val BROADCAST_TIMEOUT_MS = 8_500L
        internal val alarmScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun launchBoundedBroadcast(
            scope: CoroutineScope = alarmScope,
            timeoutMs: Long = BROADCAST_TIMEOUT_MS,
            onFinish: () -> Unit,
            onFailure: () -> Unit = {},
            block: suspend () -> Unit,
        ): Job = scope.launch {
            try {
                val completed = try {
                    withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                        block()
                        true
                    } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!completed) runCatching { onFailure() }
            } finally {
                onFinish()
            }
        }
    }
}
