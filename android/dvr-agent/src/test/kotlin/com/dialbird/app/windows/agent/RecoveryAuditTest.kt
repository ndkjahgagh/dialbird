package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import org.junit.Test
import org.junit.Assert.*

class RecoveryAuditTest {
    @Test fun stopPending() = checkRecovery(true)
    @Test fun ordinaryCrash() = checkRecovery(false)

    private fun checkRecovery(stopped:Boolean) = runBlocking {
        val temp = Files.createTempDirectory("audit-stop-").toFile()
        val paths = WindowsPlatformPaths.detect(temp).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val dao = db.recordingDao()
        val prefs = WindowsPreferencesStore(paths)
        try {
            val dir = paths.dvrRecordingDir("rec001").apply { mkdirs() }
            val now = System.currentTimeMillis()
            val rec = Recording(id="rec001",channelId="c",sourceId="s",channelTitle="Channel",groupKey="group",feedKey="feed",
                title="Test",startMs=now-600_000L,endMs=now-1000L,status=Recording.ACTIVE,
                detailCode=if (stopped) RecordingDetailCodes.STOPPED_BY_USER else RecordingDetailCodes.SCHEDULED,
                safDocumentUri=dir.toURI().toString())
            dao.upsert(rec)
            dir.resolve("seg_001.ts").writeBytes(ByteArray(1880))
            val m=dir.resolve("index.m3u8")
            m.writeText("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXTINF:6,\nseg_001.ts\n")
            val result = DesktopRecordingRecovery.recoverInterruptedActive(rec,dao,paths,prefs,{ SmbDvrConfig() },now)
            assertEquals(DesktopRecordingRecovery.Outcome.FINALIZED,result)
            assertEquals(Recording.PARTIAL,dao.find(rec.id)?.status)
            assertTrue("PARTIAL file is still open. " + m.readText(), "#EXT-X-ENDLIST" in m.readText())
            assertTrue("#EXT-X-PLAYLIST-TYPE:VOD" in m.readText())
        } finally {
            db.close()
            temp.deleteRecursively()
        }
    }
}
