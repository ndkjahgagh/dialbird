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

    private fun checkState(status: String) = runBlocking {
        val temp = Files.createTempDirectory("audit-cancel-").toFile()
        val paths = WindowsPlatformPaths.detect(temp).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val now = System.currentTimeMillis()
        val dao = db.recordingDao()
        try {
            val booking = Recording(id="sched001", channelId="ch", sourceId="src", channelTitle="Channel",
                groupKey="group", feedKey="feed", title="Weather", startMs=now-60000,
                endMs=if (status==Recording.ACTIVE) now+30000 else now-1000, status=Recording.SCHEDULED)
            dao.upsert(booking)
            val snapshot = requireNotNull(dao.find(booking.id))
            val dir = paths.dvrRecordingDir(booking.id).apply { mkdirs() }
            val segment = dir.resolve("seg_001.ts").apply { writeBytes(ByteArray(1880)) }
            dir.resolve("index.m3u8").writeText("#EXTM3U\n#EXTINF:10,\nseg_001.ts\n#EXT-X-ENDLIST\n")
            dao.upsert(booking.copy(status=status, safDocumentUri=dir.toURI().toString()))
            WindowsRecordingScheduler(paths,WindowsPreferencesStore(paths),
                InMemorySecretStore(),{ db },registerWindowsTasks=false).use {
                val outcome=it.removeRecording(snapshot,false)
                val row=dao.find(booking.id)
                assertTrue("Cancel schedule on $status returned $outcome, row=${row?.status}, segment=${segment.exists()}",
                    row?.status==status && segment.exists())
            }
        } finally {
            db.close()
            temp.deleteRecursively()
        }
    }
}
