package com.dialbird.app

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.smb.SmbLoopbackHttpProxy
import com.dialbird.app.data.smb.SmbReadSession
import com.dialbird.app.data.smb.SmbSessionPool
import com.dialbird.app.player.MediaPlaybackService
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.tvhome.TvWatchNextPublisher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class Review391LifecycleTest {
    @Test fun subPacketSafSizeCannotOverrideSuccessfulWrites() {
        assertEquals(10_485_760L, RecordingStorage.resolveSafDocumentByteSize({ 100L }, { 10_485_760L }))
        assertEquals(-1L, RecordingStorage.resolveSafDocumentByteSize({ 100L }, { -1L }))
        assertSame(RecordingStorage.SafSizeProbe.Indeterminate, RecordingStorage.classifySafSize(100L, 10_485_760L))
        assertSame(RecordingStorage.SafSizeProbe.Empty, RecordingStorage.classifySafSize(0L, 0L))
    }

    @Test fun failedPromotionIsLatchedOnlyForItsOwnAttempt() {
        MediaPlaybackService.resetStateForTest()
        try {
            MediaPlaybackService.reportPromotionFailure(42L)
            assertEquals(0L, MediaPlaybackService.usableAttempt(42L))
            assertEquals(43L, MediaPlaybackService.usableAttempt(43L))
        } finally {
            MediaPlaybackService.resetStateForTest()
        }
    }

    @Test fun failedShelfReadRetriesFromScratchAndNeverInventsEmptyShelf() = runBlocking {
        var attempts = 0
        val rows = TvWatchNextPublisher.readCompleteShelf {
            if (++attempts == 1) error("cursor failed")
            listOf(17, 18)
        }
        assertEquals(listOf(17, 18), rows)
        assertTrue(runCatching { TvWatchNextPublisher.readCompleteShelf<List<Int>> { error("offline") } }.isFailure)
    }

    private class Reader(private val eof: Boolean = false) : SmbReadSession {
        var closed = false
        override val fileLength = 4L
        override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int {
            if (eof) return 0
            dst[dstOffset] = 7
            return 1
        }
        override fun close() { closed = true }
    }

    @Test fun credentialRotationDiscardsOldSessionAndEvictionDetachesBeforeClosing() {
        val pending = mutableListOf<Runnable>()
        val cfg = SmbDvrConfig(username = "old")
        SmbSessionPool(sessionOpener = { _, _ -> Reader() }, closeExecutor = { pending.add(it) }).use { pool ->
            val first = pool.acquire("file", cfg, "abc").also { it.close() }
            val next = pool.acquire("file", cfg.copy(username = "new"), "abc")
            assertFalse(next.reused)
            assertTrue((first.session as Reader).closed)
            pool.evictRoute("file")
            assertTrue(next.isBroken())
            assertEquals(0, pool.activeLeaseCount())
            next.close()
            val reader = next.session as Reader
            assertFalse(reader.closed)
            pending.single().run()
            assertTrue(reader.closed)
            assertTrue(runCatching { pool.acquireFresh("revoked", cfg, "abc") { false } }.isFailure)
        }
    }

    @Test fun revokedDuringOpenClosesNewSessionAndAllowsIndependentReplacement() {
        val opened = Reader()
        var revoke = true
        lateinit var pool: SmbSessionPool
        pool = SmbSessionPool(sessionOpener = { _, _ ->
            if (revoke) pool.evictRoute("route")
            if (revoke) opened else Reader()
        })
        pool.use {
            assertTrue(runCatching { pool.acquireFresh("route", SmbDvrConfig(), "file") }.isFailure)
            assertTrue(opened.closed)
            assertEquals(0, pool.activeLeaseCount())
            revoke = false
            pool.acquireFresh("route", SmbDvrConfig(), "file").close()
        }
    }

    @Test fun startupCanSendFirstShortReadWithoutWaitingForFullReadAhead() {
        val buffer = com.dialbird.app.data.smb.SmbReadAheadBuffer(128)
        var requests = 0
        val read = buffer.read(0L, ByteArray(8), 0, 8, true, 128, allowShortFill = true) { _, _, _, _ ->
            requests++
            2
        }
        assertEquals(2, read)
        assertEquals(1, requests)
    }

    @Test fun prematureEofReturns502InsteadOfCachingBrokenReader() {
        SmbLoopbackHttpProxy(sessionOpener = { _, _ -> Reader(eof = true) }).use { proxy ->
            val url = checkNotNull(proxy.registerTarget(SmbDvrConfig(), "movie.mkv"))
            val request = URL(url).openConnection() as HttpURLConnection
            request.readTimeout = 3000
            try {
                assertEquals(502, request.responseCode)
                assertEquals(0, proxy.idlePooledSessionCount())
            } finally {
                request.disconnect()
            }
        }
    }
}
