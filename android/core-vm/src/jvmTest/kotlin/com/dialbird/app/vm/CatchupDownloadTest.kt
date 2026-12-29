package com.dialbird.app.vm

import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.vod.VodDownloadManager
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.Path.Companion.toPath

class CatchupDownloadTest {
    private val sourceId = "s-catchup-dl"
    private val channel = ChannelEntity(channelId = "c", sourceId = sourceId, title = "Station",
        tvgIdLower = "station", streamRef = "xtream:live:11.ts", hasCatchup = true, catchupType = "xc", catchupDays = 1)
    private val program = EpgProgramEntity(sourceId = sourceId, tvgIdLower = "station", startEpochSec = 1700000000,
        endEpochSec = 1700003600, title = "Programme", feedKey = 77)
    private val source = PlaylistSourceEntity(sourceId, "Test", "XTREAM", "CURATED_PASSTHROUGH")
    private val credentials = SourceSecrets(xtreamBaseUrl = "https://archive.example", xtreamUsername = "fixture", xtreamPassword = "dummy")

    @Test fun deduplicationUsesProviderTimesAndOwner() {
        val ref = CatchupRef.from(channel, program)
        val shifted = CatchupRef.from(channel, program.withDisplayOffset(60))
        assertEquals(ref, shifted)
        assertEquals(ref, CatchupRef.decode(ref.encode()))
        assertEquals(ref.downloadId("one", "s"), shifted.downloadId("one", "s"))
        assertNotEquals(ref.downloadId("one", "s"), ref.downloadId("two", "s"))
        assertNotEquals(ref.downloadId("one", "s"), ref.copy(feedKey = 88).downloadId("one", "s"))
        assertNotEquals(ref.downloadId("one", "s"), ref.downloadId("one", "another"))
    }

    @Test fun requiresAnEndedClearProviderArchiveAndResolvesFreshCredentials() {
        fun url(ch: ChannelEntity = channel, offset: Int = 0, now: Long = program.endEpochSec + 120,
                secrets: SourceSecrets = credentials) =
            CatchupDownload.resolve(ch, program, source, secrets, offset, now, "test")?.url
        assertTrue(assertNotNull(url()).endsWith("/11.ts"))
        assertTrue(assertNotNull(url(secrets = credentials.copy(xtreamPassword = "renewed"))).contains("/renewed/"))
        assertNull(url(now = program.endEpochSec - 1))
        assertNull(url(offset = 3))
        assertNull(url(now = program.endEpochSec + 86401))
        assertNull(url(channel.copy(hasCatchup = false)))
        assertNull(url(channel.copy(drmScheme = "WIDEVINE")))
        assertNull(url(channel.copy(catchupSource = "https://archive.example/{duration}.m3u8")))
        assertNull(url(channel.copy(catchupSource = "https://archive.example/{catchup-id}.ts")))
        assertNull(url(channel.copy(catchupSource = "https://archive.example/live.ts")))
    }

    @Test fun aSourceThatLearnedTheQueryFormStillSavesTransportStreams() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val dir = Files.createTempDirectory("dialbird-archive-").toFile()
        try {
            CatchupTemplateEngine.setXtreamTimeshiftFormat(sourceId, "php|yyyy-MM-dd:HH-mm")
            fun resolve(ch: ChannelEntity) =
                CatchupDownload.resolve(ch, program, source, credentials, 0, program.endEpochSec + 120, "test")
            val request = assertNotNull(resolve(channel))
            assertTrue("/streaming/timeshift.php?username=fixture&password=dummy&stream=11&" in request.url)
            assertNull(resolve(channel.copy(catchupSource = "https://archive.example/other.php?d={duration}")))

            val packets = ByteArray(1880) { if (it % 188 == 0) 0x47 else if (it % 188 == 3) 0x10 else 0 }
            val down = AtomicBoolean(false)
            val manager = VodDownloadManager(
                dao = db.vodDownloadDao(), downloadsDir = dir.absolutePath.toPath(), minHostRequestIntervalMs = 0,
                streamOpener = { url, _, _, _ ->
                    if (down.get()) throw java.io.IOException("Refused $url")
                    HttpBufferedResponse(source = Buffer().write(packets), code = 200, finalUrl = url, contentLength = 1880L)
                },
            )
            suspend fun save(id: String) = manager.enqueue(
                downloadId = id, sourceId = sourceId, itemKind = VodDownloadManager.CATCHUP, itemId = id,
                title = "Programme", streamRef = "", containerExt = "ts",
            ).let { manager.download(id, request, maxStorageBytes = 0) }
            val saved = save("one")
            assertEquals(VodDownloadEntity.STATUS_COMPLETED, saved.status, saved.errorDetail)
            assertTrue(saved.localPath.endsWith(".ts"))
            down.set(true)
            val failed = save("two")
            for (row in listOf(saved, failed)) {
                assertFalse("fixture" in row.toString() || "dummy" in row.toString(), row.errorDetail)
            }
            assertTrue("timeshift.php" in failed.errorDetail, failed.errorDetail)
        } finally {
            CatchupTemplateEngine.removeXtreamTimeshiftFormat(sourceId)
            db.close()
            dir.deleteRecursively()
        }
    }
}
