package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.*
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assert.*

class CancelSchedulerAuditTest {
    @Test fun cancelAfterCompletion() = checkState(Recording.COMPLETE)
    @Test fun cancelWhileActive() = checkState(Recording.ACTIVE)
    @Test fun cancelWhileWaitingForCrashResumeKeepsTheCapturedPart() = checkState(Recording.SCHEDULED)
    @Test fun staleListOnlyConfirmationCannotDismissARecoveredRecording() = checkState(Recording.SCHEDULED, rowOnly = true)
    @Test fun cancelOrdinaryBookingStillDismissesIt() = checkState(Recording.SCHEDULED, withMedia = false)

    private fun checkState(status: String, withMedia: Boolean = true, rowOnly: Boolean = false) = runBlocking {
        val temp = Files.createTempDirectory("audit-cancel-").toFile()
        val paths = WindowsPlatformPaths.detect(temp).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val now = System.currentTimeMillis()
        val dao = db.recordingDao()
        try {
            val booking = Recording(id="sched001", channelId="ch", sourceId="src", channelTitle="Channel",
                groupKey="group", feedKey="feed", title="Weather", startMs=now-60000,
                endMs=if (status==Recording.COMPLETE) now-1000 else now+60000, status=Recording.SCHEDULED)
            dao.upsert(booking)
            val snapshot = requireNotNull(dao.find(booking.id))
            val dir = paths.dvrRecordingDir(booking.id)
            val segment = dir.resolve("seg_001.ts")
            if (withMedia) {
                dir.mkdirs()
                segment.writeBytes(ByteArray(1880))
                dir.resolve("index.m3u8").writeText("#EXTM3U\n#EXTINF:10,\nseg_001.ts\n#EXT-X-ENDLIST\n")
                val captured = booking.copy(status=if (status == Recording.SCHEDULED) Recording.ACTIVE else status,
                    safDocumentUri=dir.toURI().toString())
                dao.upsert(captured)
                if (status == Recording.SCHEDULED) {
                    val recovery = DesktopRecordingRecovery.recoverInterruptedActive(captured, dao, paths,
                        WindowsPreferencesStore(paths), { com.dialbird.app.data.config.SmbDvrConfig() }, now)
                    assertEquals(DesktopRecordingRecovery.Outcome.RESUME, recovery)
                }
            }
            WindowsRecordingScheduler(paths,WindowsPreferencesStore(paths),
                InMemorySecretStore(),{ db },registerWindowsTasks=false).use {
                val outcome=it.removeRecording(snapshot,rowOnly)
                val row=dao.find(booking.id)
                val expected = when {
                    !withMedia -> Recording.DISMISSED
                    status == Recording.SCHEDULED -> Recording.PARTIAL
                    else -> status
                }
                assertEquals(if (status == Recording.SCHEDULED) RecordingRemoveResult.Removed else RecordingRemoveResult.BlockedActive, outcome)
                assertEquals(expected, row?.status)
                assertEquals(withMedia, segment.exists())
                if (expected == Recording.PARTIAL) assertEquals(RecordingDetailCodes.STOPPED_BY_USER, row?.detailCode)
            }
        } finally {
            db.close()
            temp.deleteRecursively()
        }
    }
}
