package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SmbDvrSecretStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbTestResult
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.PendingNasManifestRemoval
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.agent.WindowsTaskScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Desktop [DvrPlatform] connecting `DialbirdStore` / `DvrController` cleanly to per-user
 * Windows Task Scheduler (`\Dialbird\DVR_<id>` launching headless `dialbird-dvr-agent.exe`),
 * shared Room WAL `dialbird.db`, local DVR directories, and SMB NAS recording storage.
 */
class WindowsRecordingScheduler(
    private val paths: WindowsPlatformPaths,
    private val prefs: PreferencesStore,
    private val smbSecretStore: SmbDvrSecretStore,
    private val dbProvider: () -> DialbirdDatabase,
    private val scheduler: WindowsTaskScheduler = WindowsTaskScheduler(paths),
) : DvrPlatform {

    private val deletingIds = ConcurrentHashMap.newKeySet<String>()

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

    override suspend fun scheduleRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
    ): Recording {
        val now = System.currentTimeMillis()
        val effectiveStart = (item.startMs - prePaddingMinutes * 60_000L).coerceAtLeast(now)
        val effectiveEnd = maxOf(item.endMs + postPaddingMinutes * 60_000L, effectiveStart + 60_000L)
        val updated = item.copy(
            startMs = effectiveStart,
            endMs = effectiveEnd,
            prePaddingMinutes = prePaddingMinutes,
            postPaddingMinutes = postPaddingMinutes,
            status = Recording.SCHEDULED,
        )
        withContext(Dispatchers.IO) {
            scheduler.scheduleRecordingTask(
                recordingId = updated.id,
                startEpochMs = effectiveStart,
                wakeToRun = true,
            )
            // If the recording starts immediately (manual Record button on live TV), launch right now.
            if (effectiveStart <= now + 5_000L) {
                scheduler.runTaskNow(scheduler.recordingTaskName(updated.id))
            }
        }
        return updated
    }

    override suspend fun scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int,
        postPaddingMinutes: Int,
        trims: List<ScheduledWindowTrim>,
    ) {
        withContext(Dispatchers.IO) {
            for (trim in trims) {
                scheduler.deleteRecordingTask(trim.recordingId)
            }
            val now = System.currentTimeMillis()
            scheduler.scheduleRecordingTask(
                recordingId = item.id,
                startEpochMs = item.startMs,
                wakeToRun = true,
            )
            if (item.startMs <= now + 5_000L) {
                scheduler.runTaskNow(scheduler.recordingTaskName(item.id))
            }
        }
    }

    override fun stopRecordingService(recordingId: String) {
        scheduler.deleteRecordingTask(recordingId)
    }

    override suspend fun removeRecording(
        item: Recording,
        forceRemoveRowOnly: Boolean,
    ): RecordingRemoveResult = withContext(Dispatchers.IO) {
        deletingIds.add(item.id)
        try {
            scheduler.deleteRecordingTask(item.id)
            WindowsRecordingStorage.deleteLocalMedia(item, paths, prefs)
            val smbRel = item.smbRelativePath?.takeIf { it.isNotBlank() }
            if (smbRel != null && !forceRemoveRowOnly) {
                val cfg = smbSecretStore.getSmbDvrConfig()
                if (!cfg.isConfigured) {
                    return@withContext RecordingRemoveResult.StorageDeleteFailed(
                        storage = "NAS",
                        reason = "SMB NAS storage is not configured.",
                    )
                }
                val currentTarget = SmbRecordingStorage.computeTargetId(cfg)
                if (!item.smbTargetId.isNullOrBlank() && item.smbTargetId != currentTarget) {
                    return@withContext RecordingRemoveResult.NasTargetMismatch
                }
                when (val delRes = SmbRecordingStorage.deleteRecordingResult(cfg, smbRel)) {
                    is SmbDeleteResult.Deleted, is SmbDeleteResult.NotFound -> {
                        val manifestRemoved = SmbSharedDvrIndex.removeRecording(cfg, item.id)
                        if (!manifestRemoved) {
                            recordPendingNasManifestRemoval(
                                PendingNasManifestRemoval(
                                    targetId = currentTarget.orEmpty(),
                                    subdir = cfg.subdir,
                                    recordingId = item.id,
                                ),
                            )
                        }
                    }
                    is SmbDeleteResult.Failed -> {
                        return@withContext RecordingRemoveResult.StorageDeleteFailed(
                            storage = "NAS",
                            reason = delRes.reason,
                        )
                    }
                }
            }
            RecordingRemoveResult.Removed
        } finally {
            deletingIds.remove(item.id)
        }
    }

    override fun clearSafTreeUri() {
        prefs.edit { remove(Recording.PREF_DVR_SAF_TREE_URI) }
    }

    override fun readConfiguredSafTreeUri(): String? =
        prefs.getString(Recording.PREF_DVR_SAF_TREE_URI)?.takeIf { it.isNotBlank() }

    override fun isValidContentTreeUri(uriString: String): Boolean {
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) return false
        return trimmed.startsWith("file:", ignoreCase = true) || File(trimmed).isAbsolute
    }

    override fun isSafTreeWritable(treeUri: String): Boolean {
        val dir = WindowsRecordingStorage.parseLocalDirectoryPath(treeUri)
        return WindowsRecordingStorage.isValidWritableDirectory(dir)
    }

    override fun persistSafTreeUri(treeUri: String): Boolean {
        val dir = WindowsRecordingStorage.parseLocalDirectoryPath(treeUri) ?: return false
        if (!WindowsRecordingStorage.isValidWritableDirectory(dir)) return false
        saveSafTreeUri(dir.toURI().toString())
        return true
    }

    override fun saveSafTreeUri(treeUri: String) {
        val normalized = WindowsRecordingStorage.parseLocalDirectoryPath(treeUri)?.toURI()?.toString() ?: treeUri
        prefs.edit { putString(Recording.PREF_DVR_SAF_TREE_URI, normalized) }
    }

    override fun describeConfiguredTree(): String {
        val custom = WindowsRecordingStorage.parseLocalDirectoryPath(readConfiguredSafTreeUri())
        return (custom ?: paths.recordingsDir).absolutePath
    }

    override fun resolvePlaybackUris(item: Recording): List<String> {
        val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(item, paths, prefs)
        if (localFiles.isNotEmpty()) {
            return localFiles.map { it.toURI().toString() }
        }
        val rel = item.smbRelativePath?.takeIf { it.isNotBlank() }
        if (rel != null) {
            SmbRecordingStorage.buildSmbUriString(rel)?.let { return listOf(it) }
        }
        return emptyList()
    }

    override fun isChasePlayReady(item: Recording): Boolean =
        WindowsRecordingStorage.isChasePlayReady(item, paths, smbSecretStore.getSmbDvrConfig(), prefs)

    override fun testSmbConnection(config: SmbDvrConfig): SmbTestResult =
        SmbRecordingStorage.testConnection(config)

    override fun isRecordingDeleting(recordingId: String): Boolean = recordingId in deletingIds

    override fun isRecordingServiceRunning(recordingId: String): Boolean {
        val row = runCatching { kotlinx.coroutines.runBlocking { dbProvider().recordingDao().find(recordingId) } }.getOrNull()
        return row?.status == Recording.ACTIVE
    }

    override fun hasLocalMediaParts(recording: Recording): Boolean =
        WindowsRecordingStorage.hasLocalMediaParts(recording, paths, prefs)

    override fun readPendingNasManifestRemovals(): List<PendingNasManifestRemoval> {
        val file = paths.pendingNasRemovalsFile
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines(Charsets.UTF_8).mapNotNull(PendingNasManifestRemoval::decode)
        }.getOrDefault(emptyList())
    }

    override fun clearPendingNasManifestRemoval(entry: PendingNasManifestRemoval) {
        val file = paths.pendingNasRemovalsFile
        if (!file.isFile) return
        synchronized(this) {
            val remaining = readPendingNasManifestRemovals().filterNot { it == entry }
            if (remaining.isEmpty()) {
                runCatching { file.delete() }
            } else {
                file.writeText(remaining.joinToString("\n") { it.encode() }, Charsets.UTF_8)
            }
        }
    }

    private fun recordPendingNasManifestRemoval(entry: PendingNasManifestRemoval) {
        synchronized(this) {
            val current = readPendingNasManifestRemovals()
            if (entry !in current) {
                paths.ensureDirectories()
                paths.pendingNasRemovalsFile.writeText(
                    (current + entry).joinToString("\n") { it.encode() },
                    Charsets.UTF_8,
                )
            }
        }
    }
}
