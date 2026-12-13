package com.dialbird.app.data

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.coroutines.runBlocking
import okio.Buffer
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CatchupTransferTest {
    private val request = ResolvedPlaybackRequest("https://media.example/archive.ts", "test")
    private fun packets(count: Int, fill: Int = 0) = ByteArray(count * 188) {
        when (it % 188) { 0 -> 0x47; 3 -> 0x10; else -> fill.toByte() }
    }

    @Test fun restartsOrAppendsOnlyAfterStrongValidation() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val fs = FakeFileSystem()
            val root = "/archives".toPath()
            fs.createDirectories(root)
            val complete = packets(10, 9)
            val tag = "\"stable\""
            for (variant in listOf("same", "different", "rangeIgnored", "wrongOffset", "weak", "missing", "short", "hls", "unbounded", "scrambled", "lowSpace")) {
                var opens = 0
                val manager = VodDownloadManager(
                    dao = db.vodDownloadDao(), downloadsDir = root, fileSystem = fs,
                    minHostRequestIntervalMs = 0,
                    streamOpener = { url, _, headers, _ ->
                        opens++
                        val ranged = headers["Range"] != null && variant != "rangeIgnored"
                        if (ranged) {
                            assertEquals("bytes=751-", headers["Range"])
                            assertEquals(tag, headers["If-Range"])
                        }
                        val offset = if (ranged) 751 else 0
                        val bytes = complete.copyOfRange(offset, complete.size).also {
                            if (variant == "hls") it[0] = '#'.code.toByte()
                            if (variant == "scrambled") it[3] = 0x90.toByte()
                        }
                        HttpBufferedResponse(
                            source = Buffer().write(bytes, 0, bytes.size - if (variant == "short") 1 else 0),
                            code = if (ranged) 206 else 200, finalUrl = url,
                            contentLength = if (variant == "unbounded") -1L else bytes.size.toLong(),
                            contentRangeHeader = if (ranged) "bytes ${if (variant == "wrongOffset") 750 else offset}-1879/1880" else null,
                            etagHeader = if (variant == "different") "\"changed\"" else tag,
                        )
                    },
                )
                val row = manager.enqueue(downloadId = variant, sourceId = "src",
                    itemKind = VodDownloadManager.CATCHUP, itemId = variant, title = "Fixture", streamRef = "", containerExt = "ts")
                val path = row.localPath.toPath()
                if (variant in setOf("same", "different", "rangeIgnored", "wrongOffset", "weak", "missing")) {
                    val prior = if (variant == "same") complete else packets(10, 7)
                    fs.write(manager.partPathFor(path)) { write(prior, 0, 751) }
                    if (variant != "missing") {
                        VodDownloadManager.writeDownloadCheckpoint(fs, manager.checkpointPathFor(path),
                            VodDownloadManager.Companion.VodDownloadCheckpoint(if (variant == "weak") "W/$tag" else tag, totalBytes = 1880))
                    }
                }
                val result = manager.download(variant, request, maxStorageBytes = if (variant == "lowSpace") 5 else 0)
                if (variant in setOf("short", "hls", "unbounded", "scrambled", "lowSpace")) {
                    assertEquals(VodDownloadEntity.STATUS_FAILED, result.status, variant)
                    assertFalse(fs.exists(path), variant)
                } else {
                    assertEquals(VodDownloadEntity.STATUS_COMPLETED, result.status, variant)
                    assertEquals(if (variant in setOf("different", "wrongOffset")) 2 else 1, opens, variant)
                    assertContentEquals(complete, fs.read(path) { readByteArray() }, variant)
                    assertTrue(result.streamRef.isBlank())
                }
            }
            fs.checkNoOpenFiles()
        } finally { db.close() }
    }
}
