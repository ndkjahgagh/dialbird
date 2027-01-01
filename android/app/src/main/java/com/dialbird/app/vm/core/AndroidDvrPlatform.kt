package com.dialbird.app.vm.core

import android.app.Application
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.recording.RecordingStartMode
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.recording.isChasePlayReady
import com.dialbird.app.recording.mediaParts
import com.dialbird.app.recording.resolvePlaybackUris

/** Production [DvrPlatform]: Android SAF/RecordingScheduler/SMB storage bindings. */
class AndroidDvrPlatform(
    private val app: Application,
    private val prefs: SharedPreferences,
    private val isAppForegroundProvider: () -> Boolean = ::isAppProcessInForeground,
) : DvrPlatform {
    override fun putDvrPadding(pre: Int, post: Int) {
        prefs.edit {
            putInt("dvr_pre_padding_min", pre)
            putInt("dvr_post_padding_min", post)
        }
    }

    override fun putCommercialSkipMode(mode: CommercialSkipMode) {
        prefs.edit { putString("commercial_skip_mode", mode.name) }
    }

    override fun putCommercialJumpSec(sec: Int) {
        prefs.edit { putInt("commercial_jump_sec", sec) }
    }

    override suspend fun scheduleRecording(item: Recording, prePaddingMinutes: Int, postPaddingMinutes: Int): Recording =
        RecordingScheduler.schedule(
            context = app,
            item = item,
            prePaddingMinutes = prePaddingMinutes,
            postPaddingMinutes = postPaddingMinutes,
        )

    override suspend fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ) {
        // M169: Use BACKGROUND startMode when a post-sync Auto-DVR evaluation completes while the
        // activity is stopped so already-airing matches use the exempt exact-alarm path instead of
        // failing with ANDROID_LIMIT.
        val mode = if (isAppForegroundProvider()) {
            RecordingStartMode.FOREGROUND
        } else {
            RecordingStartMode.BACKGROUND
        }
        RecordingScheduler.schedule(
            context = app,
            item = item,
            prePaddingMinutes = prePaddingMinutes,
            postPaddingMinutes = postPaddingMinutes,
            trims = trims,
            startMode = mode,
        )
    }

    override suspend fun retimeAutoDvrRecording(
        recordingId: String,
        newStartMs: Long,
        newEndMs: Long,
        newTitle: String,
        programUid: String,
    ): Boolean {
        val mode = if (isAppForegroundProvider()) {
            RecordingStartMode.FOREGROUND
        } else {
            RecordingStartMode.BACKGROUND
        }
        return when (
            val outcome = RecordingScheduler.retimeScheduledRecording(
                context = app,
                recordingId = recordingId,
                newStartMs = newStartMs,
                newEndMs = newEndMs,
                newTitle = newTitle,
                programUid = programUid,
                startMode = mode,
            )
        ) {
            is RecordingScheduler.RetimeOutcome.Retimed,
            is RecordingScheduler.RetimeOutcome.StartedNow,
            -> true
            is RecordingScheduler.RetimeOutcome.Skipped -> false
            is RecordingScheduler.RetimeOutcome.AlarmFailed -> {
                throw IllegalStateException("Failed to arm retimed recording $recordingId: ${outcome.reason}")
            }
        }
    }

    override fun stopRecordingService(recordingId: String) {
        // Android 8+ rejects startService() when the app is in the background; signal the active
        // in-process RecordingService directly and only fall back to stopService() when safe.
        if (RecordingService.requestStop(recordingId)) {
            return
        }
        if (!RecordingService.hasRunningRecordings()) {
            runCatching {
                app.stopService(Intent(app, RecordingService::class.java))
            }
        }
    }

    override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult =
        RecordingScheduler.remove(app, item, forceRemoveRowOnly = forceRemoveRowOnly)

    override fun clearSafTreeUri() = RecordingStorage.clearSafTreeUri(app)

    override fun readConfiguredSafTreeUri(): String? = RecordingStorage.readSafTreeUri(app)?.toString()

    override fun isValidContentTreeUri(uriString: String): Boolean {
        val parsed = runCatching { uriString.trim().toUri() }.getOrNull() ?: return false
        return parsed.scheme.equals("content", ignoreCase = true)
    }

    override fun isSafTreeWritable(treeUri: String): Boolean =
        RecordingStorage.isSafTreeWritable(app, treeUri.toUri())

    override fun persistSafTreeUri(treeUri: String): Boolean =
        RecordingStorage.persistSafTreeUri(app, treeUri.toUri())

    override fun saveSafTreeUri(treeUri: String) =
        RecordingStorage.saveSafTreeUri(app, treeUri.toUri())

    override fun describeConfiguredTree(): String? = RecordingStorage.describeConfiguredTree(app)

    override fun resolvePlaybackUris(item: Recording): List<String> =
        item.resolvePlaybackUris(app).map(Uri::toString)

    override fun isChasePlayReady(item: Recording): Boolean = item.isChasePlayReady(app)

    override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult = SmbRecordingStorage.testConnection(config)

    override fun isRecordingDeleting(recordingId: String): Boolean =
        RecordingScheduler.isDeleting(recordingId)

    override fun isRecordingServiceRunning(recordingId: String): Boolean =
        RecordingService.isRunning(recordingId)

    override fun hasLocalMediaParts(recording: Recording): Boolean =
        recording.mediaParts(app).any { it.isFile && it.length() > 0L }

    override fun readPendingNasManifestRemovals(): List<PendingNasManifestRemoval> =
        RecordingScheduler.readPendingNasManifestRemovals(app).map {
            PendingNasManifestRemoval(
                targetId = it.targetId,
                subdir = it.subdir,
                recordingId = it.recordingId,
            )
        }

    override fun clearPendingNasManifestRemoval(entry: PendingNasManifestRemoval) {
        RecordingScheduler.clearPendingNasManifestRemoval(
            app,
            RecordingScheduler.PendingNasManifestRemoval(
                targetId = entry.targetId,
                subdir = entry.subdir,
                recordingId = entry.recordingId,
            ),
        )
    }
}

class CredentialSmbDvrSecretStore(private val storeProvider: () -> CredentialStore) : SmbDvrSecretStore {
    constructor(store: CredentialStore) : this({ store })

    override fun getSmbDvrConfig(): SmbDvrConfig = storeProvider().getSmbDvrConfig()
    override fun setSmbDvrConfig(config: SmbDvrConfig) = storeProvider().setSmbDvrConfig(config)
    override fun clearSmbDvrConfig() = storeProvider().clearSmbDvrConfig()
}
