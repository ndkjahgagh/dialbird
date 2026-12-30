package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.recording.finalizeOpenHlsPlaylistsInDir
import java.io.File

/**
 * Crash/reboot recovery shared by the agent (`--recover`, `--daemon`) and the desktop GUI startup reconcile.
 *
 * D-24: an `ACTIVE` row whose capture process died is resumed (Android `resumedAfterRestart` parity) while its
 * window is still open: it goes back to `SCHEDULED` with [RecordingDetailCodes.INTERRUPTED_RESUMED] so the next
 * `--record` run captures the remainder into a new `session-N` part. Only rows whose window has ended are
 * finalized (PARTIAL when media exists, FAILED otherwise).
 *
 * Status changes happen while holding the recording's file lock, so a concurrent recovery in another process can
 * never rewrite a row that a freshly resumed capture has just claimed.
 */
object DesktopRecordingRecovery {
    /** Less than this much window left is not worth a new capture part. */
    const val RESUME_MIN_REMAINING_MS = 30_000L

    enum class Outcome {
        /** Another process still holds the capture lock; leave the row alone. */
        STILL_RUNNING,

        /** Row is `SCHEDULED` + [RecordingDetailCodes.INTERRUPTED_RESUMED]: launch `--record` for it now. */
        RESUME,

        /** Window over: row finalized to PARTIAL / FAILED and its task can be removed. */
        FINALIZED,

        /** Row changed concurrently; nothing done. */
        UNCHANGED,
    }

    enum class MediaCheck {
        PRESENT,
        ABSENT,
        UNKNOWN,
    }

    suspend fun recoverDeleting(
        dao: RecordingDao,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        smbConfigProvider: () -> SmbDvrConfig,
    ) {
        for (row in dao.deleting()) {
            val lock = WindowsRecordingStorage.tryAcquireRecordingLock(paths, row.id) ?: continue
            lock.use {
                val current = dao.find(row.id) ?: return@use
                if (current.status != Recording.DELETING) return@use
                when (checkRecoverableMedia(current, paths, prefs, smbConfigProvider)) {
                    MediaCheck.PRESENT -> dao.releaseDeleting(row.id, Recording.PARTIAL)
                    MediaCheck.UNKNOWN -> dao.releaseDeleting(row.id, Recording.FAILED)
                    MediaCheck.ABSENT -> dao.dismissClaimedScheduled(row.id)
                }
            }
        }
    }

    suspend fun recoverInterruptedActive(
        rec: Recording,
        dao: RecordingDao,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        smbConfigProvider: () -> SmbDvrConfig,
        nowMs: Long = System.currentTimeMillis(),
    ): Outcome {
        val lock = WindowsRecordingStorage.tryAcquireRecordingLock(paths, rec.id) ?: return Outcome.STILL_RUNNING
        return lock.use {
            val current = dao.find(rec.id) ?: return@use Outcome.UNCHANGED
            if (current.status != Recording.ACTIVE) return@use Outcome.UNCHANGED
            // M42: Repair open EVENT HLS playlists left behind by a crash/kill before resuming into session-N
            // or finalizing, so playback starts from segment 0 and reaches ENDLIST cleanly.
            for (dir in WindowsRecordingStorage.candidateRecordingDirs(current, paths, prefs)) {
                runCatching { finalizeOpenHlsPlaylistsInDir(dir) }
            }
            if (current.detailCode == RecordingDetailCodes.STOPPED_BY_USER) {
                val hasMedia = checkRecoverableMedia(current, paths, prefs, smbConfigProvider) != MediaCheck.ABSENT
                dao.transitionWithCode(
                    id = current.id, expected = Recording.ACTIVE, next = if (hasMedia) Recording.PARTIAL else Recording.FAILED,
                    detail = "", detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                )
                return@use Outcome.FINALIZED
            }
            if (current.endMs > nowMs + RESUME_MIN_REMAINING_MS) {
                val resumed = dao.transitionWithCode(
                    id = current.id,
                    expected = Recording.ACTIVE,
                    next = Recording.SCHEDULED,
                    detail = "",
                    detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED,
                )
                if (resumed == 1) Outcome.RESUME else Outcome.UNCHANGED
            } else {
                if (finalizeInterrupted(current, Recording.ACTIVE, dao, paths, prefs, smbConfigProvider) == 1) {
                    Outcome.FINALIZED
                } else {
                    Outcome.UNCHANGED
                }
            }
        }
    }

    /**
     * Ends an interrupted recording whose window can no longer be resumed: PARTIAL when any captured part exists
     * (local or NAS) or when NAS reachability is unknown (M41), FAILED only when media is confirmed absent.
     * Details stay blank so the Recordings UI shows localized text (D-45).
     */
    suspend fun finalizeInterrupted(
        rec: Recording,
        expected: String,
        dao: RecordingDao,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        smbConfigProvider: () -> SmbDvrConfig,
        /** The row was already resumed once; callers holding a freshly claimed `ACTIVE` copy pass it explicitly. */
        resumedBefore: Boolean = rec.detailCode == RecordingDetailCodes.INTERRUPTED_RESUMED,
    ): Int {
        val mediaCheck = checkRecoverableMedia(rec, paths, prefs, smbConfigProvider)
        val keepAsPartial = mediaCheck != MediaCheck.ABSENT
        return dao.transitionWithCode(
            id = rec.id,
            expected = expected,
            next = if (keepAsPartial) Recording.PARTIAL else Recording.FAILED,
            detail = "",
            detailCode = if (keepAsPartial && resumedBefore) {
                RecordingDetailCodes.INTERRUPTED_RESUMED
            } else {
                RecordingDetailCodes.INTERRUPTED
            },
        )
    }

    /** M41: Tri-state media check distinguishing confirmed NotFound from transient Unreachable/unconfigured NAS. */
    fun checkRecoverableMedia(
        rec: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        smbConfigProvider: () -> SmbDvrConfig,
    ): MediaCheck = checkRecoverableMedia(rec, paths, prefs, smbConfigProvider) { cfg, rel ->
        SmbRecordingStorage.recordingSizeResult(cfg, rel)
    }

    internal fun checkRecoverableMedia(
        rec: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        smbConfigProvider: () -> SmbDvrConfig,
        sizeProbe: (SmbDvrConfig, String) -> SmbSizeResult,
    ): MediaCheck {
        if (WindowsRecordingStorage.localMediaBytes(rec, paths, prefs) >= Recording.MIN_VALID_TS_BYTES) {
            return MediaCheck.PRESENT
        }
        // A disconnected capture volume and an empty recording both report zero bytes.
        val recordedDir = WindowsRecordingStorage.parseLocalDirectoryPath(rec.safDocumentUri)
        val root = recordedDir?.parentFile ?: WindowsRecordingStorage.parseLocalDirectoryPath(
            prefs.getString(Recording.PREF_DVR_SAF_TREE_URI),
        ) ?: paths.recordingsDir
        // A removable filesystem can leave a readable empty mount point behind.
        // When a specific capture directory was recorded, inspect that directory.
        // For DELETING rows, step 2 of deletion removes recordedDir itself; when its parent
        // root is healthy and readable (and either under the default recordingsDir or writable),
        // a deleted recordedDir confirms local media is ABSENT rather than resurrecting as FAILED.
        val recordedDirOk = when {
            recordedDir == null -> true
            recordedDir.isDirectory -> recordedDir.canRead()
            rec.status == Recording.DELETING -> !recordedDir.exists() &&
                (isUnderDefaultRecordingsRoot(root, paths) || root.canWrite())
            else -> false
        }
        val localResult = if (root.isDirectory && root.canRead() && recordedDirOk) {
            MediaCheck.ABSENT
        } else {
            MediaCheck.UNKNOWN
        }
        val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() } ?: return localResult
        val smbCfg = runCatching { smbConfigProvider() }.getOrNull() ?: return MediaCheck.UNKNOWN
        if (!smbCfg.isConfigured || !rec.matchesSmbConfig(smbCfg)) return MediaCheck.UNKNOWN
        return when (val res = runCatching { sizeProbe(smbCfg, rel) }.getOrNull()) {
            is SmbSizeResult.Found -> if (res.bytes >= Recording.MIN_VALID_TS_BYTES) MediaCheck.PRESENT else localResult
            is SmbSizeResult.NotFound -> localResult
            is SmbSizeResult.Unreachable, null -> MediaCheck.UNKNOWN
        }
    }

    suspend fun keepResumedPartial(
        rec: Recording,
        dao: RecordingDao,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        smbConfigProvider: () -> SmbDvrConfig,
    ): Boolean {
        if (checkRecoverableMedia(rec, paths, prefs, smbConfigProvider) == MediaCheck.ABSENT) return false
        return dao.transitionWithCode(
            id = rec.id,
            expected = Recording.ACTIVE,
            next = Recording.PARTIAL,
            detail = "",
            detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED,
        ) == 1
    }

    private fun isUnderDefaultRecordingsRoot(root: File, paths: WindowsPlatformPaths): Boolean {
        val rootPath = runCatching { root.canonicalFile.toPath().normalize() }.getOrNull() ?: return false
        val defaultPath = runCatching { paths.recordingsDir.canonicalFile.toPath().normalize() }.getOrNull() ?: return false
        return rootPath.startsWith(defaultPath)
    }
}
