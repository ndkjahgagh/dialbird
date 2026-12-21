package com.dialbird.app.vod

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class IptvDownloadIdentityTest {
    private val db = DialbirdDatabase.buildJvmInMemoryDatabase()
    private val fs = FakeFileSystem()
    private val dir = "/downloads".toPath().also { fs.createDirectories(it) }
    private val manager = VodDownloadManager(
        db.vodDownloadDao(), dir, fileSystem = fs, minHostRequestIntervalMs = 0L,
        streamOpener = { url, _, _, _ ->
            val bytes = if (url.endsWith("first.mp4")) "aaaaaa" else "bbbbbb"
            HttpBufferedResponse(source = Buffer().writeUtf8(bytes), code = 200, finalUrl = url, contentLength = 6L)
        },
    )
    private val first = "st_vod:source:a/b"
    private val second = "st_vod:source:a?b"

    @After fun close() = db.close()

    private fun id(item: String, profile: String = "default", source: String = "source") =
        VodDownloadManager.buildScopedIptvDownloadId(profile, source, "iptv_movie", item)

    private suspend fun enqueue(item: String, downloadId: String = id(item)) = manager.enqueue(
        downloadId = downloadId, sourceId = "source", itemKind = "iptv_movie", itemId = item,
        title = "Same title", streamRef = "https://fixture.invalid/video.mp4",
    )

    private suspend fun complete(item: String, downloadId: String = id(item)): VodDownloadEntity {
        val row = enqueue(item, downloadId)
        val file = if (item == first) "first.mp4" else "second.mp4"
        return manager.download(row.downloadId, ResolvedPlaybackRequest("https://fixture.invalid/$file", "fixture"))
            .also { assertEquals(VodDownloadEntity.STATUS_COMPLETED, it.status) }
    }

    @Test
    fun rawTupleIsDistinctBeforeNormalizationAndTruncation() {
        assertNotEquals(id(first), id(second))
        assertNotEquals(id("a".repeat(200) + "1"), id("a".repeat(200) + "2"))
        assertNotEquals(id("1", "profile_a", "b"), id("1", "profile", "a_b"))
        assertNotEquals(id("ép"), id("ep"))
        assertNotEquals(id("A").lowercase(), id("a").lowercase())
        assertEquals("default_source_iptv_movie_123", id("123"))
    }

    @Test
    fun collidingNamesWriteTwoFilesAndCancelIndependently() = runBlocking {
        val a = complete(first)
        val b = complete(second)
        assertNotEquals(a.downloadId, b.downloadId)
        assertNotEquals(a.localPath.lowercase(), b.localPath.lowercase())
        assertEquals(second, b.itemId)
        assertEquals("bbbbbb", fs.read(b.localPath.toPath()) { readUtf8() })
        manager.cancel(b.downloadId, deleteRecord = true)
        assertEquals(a, db.vodDownloadDao().getById(a.downloadId))
        assertEquals("aaaaaa", fs.read(a.localPath.toPath()) { readUtf8() })
    }

    @Test
    fun exactLegacyOwnerReusesCompletedMediaButAnotherItemCannot() = runBlocking {
        val old = VodDownloadManager.sanitizeIdComponent("default_source_iptv_movie_$first")
        val saved = complete(first, old)
        assertEquals(saved, enqueue(first))
        assertFailsWith<IllegalArgumentException> { enqueue(second, old) }
        val fresh = complete(second)
        assertNotEquals(saved.localPath, fresh.localPath)
        assertEquals("aaaaaa", fs.read(saved.localPath.toPath()) { readUtf8() })
        assertEquals(saved, db.vodDownloadDao().getById(old))
    }

    @Test
    fun legacyPartialAndCheckpointStayWithTheirOriginalItem() = runBlocking {
        val old = VodDownloadManager.buildLegacyDownloadId("default", "iptv_movie", first)
        val row = enqueue(first, old)
        val part = manager.partPathFor(row.localPath.toPath())
        val checkpoint = manager.checkpointPathFor(row.localPath.toPath())
        fs.write(part) { writeUtf8("part") }
        fs.write(checkpoint) { writeUtf8("checkpoint") }
        val other = enqueue(second)
        assertEquals(0L, other.bytesDownloaded)
        val resumed = enqueue(first)
        assertEquals(old, resumed.downloadId)
        assertEquals(row.localPath, resumed.localPath)
        assertEquals(4L, resumed.bytesDownloaded)
        assertEquals("part", fs.read(part) { readUtf8() })
        assertEquals("checkpoint", fs.read(checkpoint) { readUtf8() })
    }
}
