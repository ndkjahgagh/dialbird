package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.SmbRecordingStorage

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
            if (rec.endMs > nowMs + RESUME_MIN_REMAINING_MS) {
                val resumed = dao.transitionWithCode(
                    id = rec.id,
                    expected = Recording.ACTIVE,
                    next = Recording.SCHEDULED,
                    detail = "",
                    detailCode = RecordingDetailCodes.INTERRUPTED_RESUMED,
                )
                if (resumed == 1) Outcome.RESUME else Outcome.UNCHANGED
            } else {
                if (finalizeInterrupted(rec, Recording.ACTIVE, dao, paths, prefs, smbConfigProvider) == 1) {
                    Outcome.FINALIZED
                } else {
                    Outcome.UNCHANGED
                }
            }
        }
    }

    /**
     * Ends an interrupted recording whose window can no longer be resumed: PARTIAL when any captured part exists
     * (local or NAS), FAILED otherwise. Details stay blank so the Recordings UI shows localized text (D-45).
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
        val hasMedia = hasRecoverableMedia(rec, paths, prefs, smbConfigProvider)
        return dao.transitionWithCode(
            id = rec.id,
            expected = expected,
            next = if (hasMedia) Recording.PARTIAL else Recording.FAILED,
            detail = "",
            detailCode = if (hasMedia && resumedBefore) {
                RecordingDetailCodes.INTERRUPTED_RESUMED
            } else {
                RecordingDetailCodes.INTERRUPTED
            },
        )
    }

    fun hasRecoverableMedia(
        rec: Recording,
        paths: WindowsPlatformPaths,
        prefs: PreferencesStore,
        smbConfigProvider: () -> SmbDvrConfig,
    ): Boolean {
        if (WindowsRecordingStorage.localMediaBytes(rec, paths, prefs) >= Recording.MIN_VALID_TS_BYTES) return true
        val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() } ?: return false
        val smbCfg = runCatching { smbConfigProvider() }.getOrNull() ?: return false
        return smbCfg.isConfigured && rec.matchesSmbConfig(smbCfg) &&
            (runCatching { SmbRecordingStorage.recordingByteSize(smbCfg, rel) }.getOrNull() ?: 0L) >= Recording.MIN_VALID_TS_BYTES
    }
}
