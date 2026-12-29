package com.dialbird.app

import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.tvhome.TvPosterCache
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ArtworkPipelinePolicyTest {
    @Test
    fun trimHonorsSeverityAndLeavesTheDiskCacheAlone() {
        fun target(level: Int) = AndroidArtworkLoaders.imageTrimTarget(level, 8192L)
        assertNull(target(0))
        assertEquals(4096L, target(DialbirdApplication.TRIM_LEVEL_RUNNING_MODERATE))
        assertEquals(4096L, target(DialbirdApplication.TRIM_LEVEL_UI_HIDDEN))
        for (level in listOf(
            DialbirdApplication.TRIM_LEVEL_RUNNING_LOW,
            DialbirdApplication.TRIM_LEVEL_RUNNING_CRITICAL,
            DialbirdApplication.TRIM_LEVEL_BACKGROUND,
            DialbirdApplication.TRIM_LEVEL_COMPLETE,
        )) assertEquals(0L, target(level))
    }

    @Test
    fun queuedDeletionAfterTwoAccountSwitchesNeverDeletesReopenedPath() {
        val root = Files.createTempDirectory("art-switch-").toFile()
        try {
            val origin = "https://example.invalid".toHttpUrl()
            val first = AndroidArtworkLoaders.stableJellyfinCacheDir(root, origin, "profile-one")
            val second = AndroidArtworkLoaders.stableJellyfinCacheDir(root, origin, "profile-two")
            assertTrue(first.mkdir())
            File(first, "old").writeText("expired")
            assertTrue(second.mkdir())
            val retired = AndroidArtworkLoaders.collectRetiredJellyfinCacheDirs(root, first, second.name)
            assertTrue(first.mkdir())
            File(first, "new").writeText("current")
            val again = AndroidArtworkLoaders.collectRetiredJellyfinCacheDirs(root, second, first.name)
            (retired + again).forEach { it.deleteRecursively() }
            assertEquals(listOf("new"), first.list()?.toList())
            assertEquals(listOf(first.name), root.list()?.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun response(
        status: Int = 200,
        mime: String = "image/jpeg",
        bytes: ByteArray = byteArrayOf(1, 2),
        range: Boolean = false,
    ): ByteArray? = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/poster").build())
        .protocol(Protocol.HTTP_1_1)
        .code(status).message("fixture")
        .apply { if (range) header("Content-Range", "bytes 0-1/64") }
        .body(bytes.toResponseBody(mime.toMediaType()))
        .build().use(TvPosterCache::readPosterResponse)

    @Test
    fun posterTransportAcceptsOnlyCompleteBoundedImagesBeforeDecode() {
        for (status in listOf(202, 204, 206, 401, 403, 404, 500)) assertNull(response(status))
        assertNull(response(range = true))
        assertNull(response(mime = "text/html"))
        assertNull(response(bytes = byteArrayOf()))
        assertNull(response(bytes = ByteArray(2 * 1024 * 1024 + 1)))
        assertArrayEquals(byteArrayOf(1, 2), response())
    }

    @Test
    fun posterDecodeBoundsUseOrientedAspectAndNeverUpscale() {
        assertEquals(640 to 360, TvPosterCache.posterTargetSize(3840, 2160))
        assertEquals(202 to 360, TvPosterCache.posterTargetSize(2160, 3840))
        assertEquals(90 to 120, TvPosterCache.posterTargetSize(90, 120))
        assertEquals(1 to 360, TvPosterCache.posterTargetSize(1, Int.MAX_VALUE))
    }

    @Test
    fun posterPruningPreservesTheNewestGenerationAndSkipsInProgressWrites() {
        val root = Files.createTempDirectory("poster-lru-").toFile()
        try {
            val oldest = File(root, "old.webp").apply {
                writeText("old")
                assertTrue(setLastModified(1_500_000_000_000L))
            }
            repeat(160) { File(root, "$it.webp").writeText("new") }
            val writing = File(root, "pending.webp.tmp").apply { writeText("pending") }
            TvPosterCache.prunePosterCacheLru(root)
            assertTrue(!oldest.exists())
            assertEquals(160, root.listFiles()?.count { it.extension == "webp" })
            assertTrue(writing.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
