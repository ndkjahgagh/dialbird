package com.dialbird.app.recording

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.MultiViewBudgetPolicy
import kotlinx.coroutines.*

data class PaddedRecordingWindow(
    val startMs: Long,
    val endMs: Long,
    val prePaddingMinutes: Int,
    val postPaddingMinutes: Int,
)

object RecordingScheduler {
    const val START = "com.dialbird.app.RECORD"
    const val STOP = "com.dialbird.app.STOP_RECORDING"
    const val ANDROID_LIMIT = "Android did not allow background recording. Open Dialbird before starting another recording."
    const val AFTER_BOOT = "Open Dialbird to resume this recording after the device restart."
    private const val RESUME_HINT = 2802
    private const val RESUME_CHANNEL = "dialbird_recording_resume"
    private const val MISSED_RESTART = "The device restarted and the recording window ended before capture could resume."

    fun androidLimitMessage(context: Context): String =
        AppLocaleContext.wrap(context).getString(R.string.recordings_detail_android_limit)

    fun afterBootMessage(context: Context): String =
        AppLocaleContext.wrap(context).getString(R.string.recordings_detail_after_boot)

    fun isAfterBoot(item: Recording): Boolean =
        item.detailCode == RecordingDetailCodes.AFTER_BOOT || item.detail == AFTER_BOOT

    fun expiredReason(item: Recording): String = when {
        isAfterBoot(item) -> MISSED_RESTART
        item.status == Recording.ACTIVE -> "The recording was interrupted."
        else -> "The recording window was missed."
    }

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
        val adjustedEnd = endMs + post * 60_000L
        return PaddedRecordingWindow(
            startMs = adjustedStart,
            endMs = adjustedEnd,
            prePaddingMinutes = pre,
            postPaddingMinutes = post,
        )
    }

    private fun waitForForeground(context: Context, item: Recording) {
        val localized = AppLocaleContext.wrap(context)
        val alarms = context.getSystemService(AlarmManager::class.java)
        // Even a live recording started without exact-alarm access needs eventual finalization.
        if (hasExactAccess(context)) rearm(context, item.copy(startMs = item.endMs))
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.endMs, alarm(context, item.id))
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
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            item.id,
            RESUME_HINT,
            NotificationCompat.Builder(localized, RESUME_CHANNEL)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle(localized.getString(R.string.notif_recording_interrupted_title))
                .setContentText(localized.getString(R.string.recordings_detail_after_boot))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setTimeoutAfter((item.endMs - System.currentTimeMillis()).coerceAtLeast(1L))
                .build(),
        )
    }

    suspend fun finishUnavailable(
        context: Context,
        id: String,
        reason: String,
        detailCode: String? = null,
    ) = withContext(Dispatchers.IO) {
        val dao = DialbirdDatabase.getInstance(context).recordingDao()
        val item = dao.find(id) ?: return@withContext
        if (item.status == Recording.SCHEDULED || item.status == Recording.ACTIVE) {
            val status = if (item.hasSavedMedia(context)) Recording.PARTIAL else Recording.FAILED
            val resolvedCode = detailCode ?: when {
                reason == ANDROID_LIMIT -> RecordingDetailCodes.ANDROID_LIMIT
                status == Recording.PARTIAL -> RecordingDetailCodes.PARTIAL
                else -> expiredDetailCode(item)
            }
            dao.transitionWithCode(id, item.status, status, reason, resolvedCode)
        }
    }

    fun hasExactAccess(context: Context): Boolean = Build.VERSION.SDK_INT < 31 ||
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun alarm(context: Context, id: String) = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, RecordingAlarmReceiver::class.java).setAction(START).setData(Uri.parse("dialbird-recording:$id")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun service(context: Context, action: String, id: String) =
        Intent(context, RecordingService::class.java).setAction(action).putExtra("id", id)

    @android.annotation.SuppressLint("ScheduleExactAlarm")
    private fun arm(context: Context, item: Recording) {
        check(hasExactAccess(context)) { AppLocaleContext.wrap(context).getString(R.string.recordings_err_exact_alarms) }
        context.getSystemService(AlarmManager::class.java).setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            item.startMs,
            alarm(context, item.id),
        )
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
        addInternal(context, padded, now)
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
            addInternal(context, normalized, System.currentTimeMillis())
        }
    }

    private suspend fun addInternal(context: Context, item: Recording, now: Long) = withContext(Dispatchers.IO) {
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
        )
        db.withTransaction {
            val overlaps = dao.pending().filter {
                it.startMs < recordToInsert.endMs && recordToInsert.startMs < it.endMs &&
                    (groups[it.sourceId] ?: it.sourceId) == quota.account
            }
            require(overlaps.none { it.channelId == recordToInsert.channelId }) { loc.getString(R.string.recordings_err_duplicate_time) }
            val changes = overlaps.flatMap { listOf(maxOf(it.startMs, recordToInsert.startMs) to 1, it.endMs to -1) }
                .sortedWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { it.second })
            var used = 0
            for ((_, change) in changes) {
                used += change
                require(used < quota.limit) { loc.getString(R.string.recordings_err_connection_overlap) }
            }
            dao.insert(recordToInsert)
            if (future) arm(context, recordToInsert)
        }
        if (!future) try {
            ContextCompat.startForegroundService(context, service(context, START, recordToInsert.id))
        } catch (e: RuntimeException) {
            val limitMsg = androidLimitMessage(context)
            finishUnavailable(context, recordToInsert.id, limitMsg, RecordingDetailCodes.ANDROID_LIMIT)
            throw IllegalStateException(limitMsg, e)
        }
    }

    suspend fun remove(context: Context, item: Recording) = withContext(Dispatchers.IO) {
        val dao = DialbirdDatabase.getInstance(context).recordingDao()
        if (dao.deleteIdle(item.id) == 1) {
            context.getSystemService(AlarmManager::class.java).cancel(alarm(context, item.id))
            context.getSystemService(NotificationManager::class.java).cancel(item.id, RESUME_HINT)
            if (!item.smbRelativePath.isNullOrBlank()) {
                runCatching {
                    val smbConfig = CredentialStore.getInstance(context).getSmbDvrConfig()
                    SmbRecordingStorage.deleteRecording(smbConfig, item.smbRelativePath)
                    SmbSharedDvrIndex.removeRecording(smbConfig, item.id)
                }
            }
            RecordingStorage.deleteSafDocument(context, item.safDocumentUri)
            item.directory(context).deleteRecursively()
        }
    }

    private fun rearm(context: Context, item: Recording) {
        try { arm(context, item) }
        catch (e: SecurityException) { if (hasExactAccess(context)) throw e }
        catch (e: IllegalStateException) { if (hasExactAccess(context)) throw e }
    }

    /** Restore future alarms and continue interrupted windows without replacing any saved media. */
    suspend fun reconcile(context: Context, systemAction: String? = null) = withContext(Dispatchers.IO) {
        val dao = DialbirdDatabase.getInstance(context).recordingDao()
        val now = System.currentTimeMillis()
        for (item in dao.pending()) {
            if (RecordingService.isRunning(item.id)) continue
            if (item.endMs <= now) {
                finishUnavailable(context, item.id, expiredReason(context, item), expiredDetailCode(item))
                continue
            }
            if (systemAction != null && item.startMs <= now && (isAfterBoot(item) ||
                (systemAction == Intent.ACTION_BOOT_COMPLETED && Build.VERSION.SDK_INT >= 35))) {
                // Android attributes an immediate alarm during boot to BOOT_COMPLETED too.
                // Preserve the in-window row until opening the app can legitimately start capture.
                if (dao.transitionWithCode(item.id, item.status, item.status, afterBootMessage(context), RecordingDetailCodes.AFTER_BOOT) != 0)
                    waitForForeground(context, item)
            } else if (item.startMs > now || systemAction != null) {
                if (hasExactAccess(context)) rearm(context, item)
            } else {
                if (isAfterBoot(item))
                    context.getSystemService(NotificationManager::class.java).cancel(item.id, RESUME_HINT)
                startDue(context, item.id)
            }
        }
    }

    suspend fun startDue(context: Context, id: String) {
        try {
            ContextCompat.startForegroundService(context, service(context, START, id))
        } catch (_: RuntimeException) {
            finishUnavailable(context, id, androidLimitMessage(context), RecordingDetailCodes.ANDROID_LIMIT)
        }
    }
}

class RecordingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (intent.action == RecordingScheduler.START) {
                    val id = intent.data?.schemeSpecificPart ?: return@launch
                    val dao = DialbirdDatabase.getInstance(context).recordingDao()
                    val item = dao.find(id) ?: return@launch
                    if (RecordingService.isRunning(id) || item.status !in setOf(Recording.ACTIVE, Recording.SCHEDULED)) return@launch
                    if (item.endMs > System.currentTimeMillis()) {
                        if (!RecordingScheduler.isAfterBoot(item)) RecordingScheduler.startDue(context, id)
                    } else {
                        RecordingScheduler.finishUnavailable(
                            context,
                            id,
                            RecordingScheduler.expiredReason(context, item),
                            RecordingScheduler.expiredDetailCode(item),
                        )
                    }
                } else RecordingScheduler.reconcile(context, systemAction = intent.action)
            } finally { pending.finish() }
        }
    }
}
