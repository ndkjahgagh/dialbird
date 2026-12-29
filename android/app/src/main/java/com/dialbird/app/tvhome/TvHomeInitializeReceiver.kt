package com.dialbird.app.tvhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.tvprovider.media.tv.TvContractCompat
import com.dialbird.app.data.ingest.PeriodicSyncWorker

/**
 * Handles Android TV launcher `INITIALIZE_PROGRAMS`, Watch Next / Preview dismissal, and
 * Preview-to-Watch-Next broadcasts by validating and rate-limiting inputs synchronously and
 * offloading all DB/TvProvider/poster work to expedited unique [TvHomeSyncWorker] jobs (`P0-12`).
 */
class TvHomeInitializeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        val targetPkg = intent.component?.packageName ?: intent.`package`
        if (!TvHomeChannelPublisher.isTvHomeSupported(appCtx)) return
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val flags = PeriodicSyncWorker.readModuleFlags(prefs)
        val watchNextProgramId: Long
        val previewProgramId: Long
        try {
            watchNextProgramId = intent.getLongExtra(TvContractCompat.EXTRA_WATCH_NEXT_PROGRAM_ID, -1L)
            previewProgramId = intent.getLongExtra(TvContractCompat.EXTRA_PREVIEW_PROGRAM_ID, -1L)
        } catch (_: RuntimeException) {
            // An exported receiver may be sent a malformed extras bundle.
            return
        }
        val accepted = shouldDispatchBroadcast(
            action = action,
            targetPackage = targetPkg,
            appPackage = appCtx.packageName,
            iptvLiveEnabled = flags.iptvLive,
            plexEnabled = flags.plexEnabled,
            hasStoredChannelId = prefs.contains(PREF_TV_HOME_CHANNEL_ID),
            watchNextProgramId = watchNextProgramId,
            previewProgramId = previewProgramId,
        )
        if (!accepted) return
        val initializing = action == TvContractCompat.ACTION_INITIALIZE_PROGRAMS
        val nowMs = System.currentTimeMillis()
        if (initializing && TvPreviewChannelPublisher.shouldThrottleInitializePrograms(prefs, nowMs)) return
        val queued = TvHomeSyncWorker.enqueueAction(
            context = appCtx,
            action = action,
            previewProgramId = previewProgramId,
            watchNextProgramId = watchNextProgramId,
        )
        if (initializing && queued) TvPreviewChannelPublisher.recordInitializeProgramsAttempt(prefs, nowMs)
    }

    companion object {
        private const val PREFS_NAME = "dialbird_prefs"
        private const val PREF_TV_HOME_CHANNEL_ID = "tv_home_channel_id"
        private val SUPPORTED_ACTIONS = setOf(
            TvContractCompat.ACTION_INITIALIZE_PROGRAMS,
            TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED,
            TvContractCompat.ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED,
            TvContractCompat.ACTION_PREVIEW_PROGRAM_ADDED_TO_WATCH_NEXT,
        )

        internal fun shouldDispatchBroadcast(
            action: String?,
            targetPackage: String?,
            appPackage: String,
            iptvLiveEnabled: Boolean,
            plexEnabled: Boolean,
            hasStoredChannelId: Boolean,
            watchNextProgramId: Long,
            previewProgramId: Long,
        ): Boolean {
            if (action == null || action !in SUPPORTED_ACTIONS) return false
            if (targetPackage != null && targetPackage != appPackage) return false
            if (!iptvLiveEnabled && !plexEnabled) return false
            if (action == TvContractCompat.ACTION_INITIALIZE_PROGRAMS && !iptvLiveEnabled && !hasStoredChannelId) {
                return false
            }
            return when (action) {
                TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED -> watchNextProgramId > 0L
                TvContractCompat.ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED -> previewProgramId > 0L
                TvContractCompat.ACTION_PREVIEW_PROGRAM_ADDED_TO_WATCH_NEXT ->
                    watchNextProgramId > 0L || previewProgramId > 0L
                TvContractCompat.ACTION_INITIALIZE_PROGRAMS -> true
                else -> false
            }
        }
    }
}
