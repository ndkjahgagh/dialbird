package com.dialbird.app.windows.agent
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.*
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.Assert.*

class NasTargetAuditTest {
    @Test fun missingTarget() = verify(null)
    @Test fun differentTarget() = verify("different")
    @Test fun blankTarget() = verify(" ")
    @Test fun confirmedTargetReachesTransport() = verify(null, confirmed = true)
    @Test fun unconfiguredShareStaysNetworkStorage() = verify(null, configured = false)

    private fun verify(target: String?, confirmed: Boolean = false, configured: Boolean = true) = runBlocking {
        val temp = Files.createTempDirectory("audit-smb-").toFile()
        val paths = WindowsPlatformPaths.detect(temp).ensureDirectories()
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val active = SmbDvrConfig(enabled=configured,host="mock.invalid",share="new")
        val called=mutableListOf<String>()
        val stub=Proxy.newProxyInstance(javaClass.classLoader,arrayOf(SmbPlatformTransport::class.java)) { _,method,args ->
            check(method.name=="deleteRecordingResult")
            called.add((args[0] as SmbDvrConfig).share+"/"+args[1])
            SmbDeleteResult.Failed("SIMULATED")
        }
        val storage=SmbRecordingStorage
        val field=storage.javaClass.getDeclaredField("testTransportOverride").also { it.isAccessible=true }
        val previous=field.get(storage)
        field.set(storage,stub)
        try {
            val rec=Recording(id="old_rec",channelId="ch",sourceId="src",channelTitle="Channel",groupKey="group",
                feedKey="feed",title="Test",startMs=1000L,endMs=20000L,status=Recording.COMPLETE,
                smbRelativePath="Dialbird/News.ts",smbTargetId=if (confirmed) SmbRecordingStorage.computeTargetId(active) else target)
            db.recordingDao().upsert(rec)
            assertEquals(confirmed, rec.matchesSmbConfig(active))
            WindowsRecordingScheduler(paths,WindowsPreferencesStore(paths),
                InMemorySecretStore().apply { setSmbDvrConfig(active) },{ db },registerWindowsTasks=false).use {
                val outcome=it.removeRecording(rec,false)
                if (!confirmed && configured) {
                    assertEquals(RecordingRemoveResult.NasTargetMismatch, outcome)
                } else {
                    assertTrue(outcome is RecordingRemoveResult.StorageDeleteFailed)
                    assertEquals("NAS", (outcome as RecordingRemoveResult.StorageDeleteFailed).storage)
                }
                assertEquals(if (confirmed) 1 else 0, called.size)
                assertEquals(Recording.COMPLETE, db.recordingDao().find(rec.id)?.status)
            }
        } finally {
            field.set(storage,previous)
            db.close()
            temp.deleteRecursively()
        }
    }
}
