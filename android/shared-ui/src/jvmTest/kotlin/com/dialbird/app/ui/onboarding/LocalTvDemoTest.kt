package com.dialbird.app.ui.onboarding

import com.dialbird.app.ui.NoopSavedRecordingPlayer
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.SavedRecordingPlayerFactory
import java.io.File
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class LocalTvDemoTest {
    private val sample = byteArrayOf(1, 5, 7)
    private lateinit var clip: File
    private val platform = object : PlatformUiBridge {
        override fun createDemoClipFile(): File =
            File.createTempFile("preview test ", ".mp4").also { clip = it }
    }
    private var released = 0
    private var failPrepare = false
    private val local = object : PlatformSavedRecordingPlayer by NoopSavedRecordingPlayer() {
        override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
            assertEquals(clip, File(URI(uriStrings.single())))
            assertArrayEquals(sample, clip.readBytes())
            assertEquals(0, startPartIndex)
            assertEquals(0L, startPositionMs)
        }

        override fun prepareAndPlay() {
            check(!failPrepare) { "decode failed" }
        }

        override fun release() {
            assertTrue(clip.exists())
            released++
        }
    }
    private val factory = SavedRecordingPlayerFactory { id, path, target, growing, headers, origin ->
        assertNull(id)
        assertTrue(path.isEmpty() && target.isEmpty() && headers.isEmpty())
        assertFalse(growing())
        assertNull(origin)
        local
    }

    @Test
    fun leavingPlaybackReleasesTheLocalPlayerBeforeDeletingItsOnlyFile() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val job = launch {
            runDemoClip(platform, factory, { sample }) {
                assertSame(local, it)
                ready.complete(Unit)
            }
        }
        try {
            withTimeout(5_000) { ready.await() }
            assertTrue(clip.exists())
            assertEquals(0, released)
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(1, released)
        assertFalse(clip.exists())
    }

    @Test
    fun preparationFailureDoesNotPublishAPlayerOrLeaveAFile() = runBlocking {
        failPrepare = true
        val result = runCatching {
            runDemoClip(platform, factory, { sample }) { fail("Unexpected binding") }
        }
        assertEquals("decode failed", result.exceptionOrNull()?.message)
        assertEquals(1, released)
        assertFalse(clip.exists())
    }
}
