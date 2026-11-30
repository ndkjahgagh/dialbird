package com.dialbird.app.recording

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaExtractor
import android.net.Uri
import android.os.SystemClock
import android.view.Surface
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainActivity
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class RecorderDeviceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrument.targetContext

    /** A fresh, one-second H.264 test card per live window. Works entirely on the test device. */
    private class Feed(private val ts: ByteArray) : Closeable {
        private val socket = ServerSocket(0)
        private val start = SystemClock.elapsedRealtime()
        private val address = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().first { it.isSiteLocalAddress && !it.isLoopbackAddress }
        val base = "http://${address.hostAddress}:${socket.localPort}"
        private val worker = thread(isDaemon = true, name = "recording-fixture") {
            while (!socket.isClosed) {
                val peer = runCatching { socket.accept() }.getOrNull() ?: break
                peer.use {
                    runCatching {
                        peer.soTimeout = 4000
                        val input = peer.getInputStream().bufferedReader()
                        val path = input.readLine()?.split(" ")?.getOrNull(1).orEmpty()
                        while (!input.readLine().isNullOrEmpty()) { /* read headers */ }
                        val seq = (SystemClock.elapsedRealtime() - start) / 1000
                        val bytes = if (path.endsWith(".m3u8")) {
                            val protection = if (path == "/protected.m3u8") "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n" else ""
                            ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:$seq\n" +
                                "#EXT-X-DISCONTINUITY-SEQUENCE:$seq\n$protection#EXTINF:1,\n$seq.ts\n").toByteArray()
                        } else ts
                        val type = if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t"
                        val output = peer.getOutputStream()
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(bytes)
                        output.flush()
                    }
                }
            }
        }
        override fun close() { socket.close(); worker.join(4000) }
    }

    private fun feed() = Feed(instrument.context.assets.open("one-second.ts").use { it.readBytes() })

    @Test fun liveStopOfflinePlaybackAndAlarmWithActivityStopped() = runBlocking {
        val db = DialbirdDatabase.getInstance(context)
        val source = "rec-test-" + UUID.randomUUID()
        val now = System.currentTimeMillis()
        val live = Recording(channelId = source, sourceId = source, channelTitle = "Test sports", groupKey = "Sports",
            feedKey = source, title = "Live test", startMs = now, endMs = now + 120_000)
        val scheduled = mutableListOf<Recording>()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            feed().use { feed ->
                db.playlistSourceDao().upsert(PlaylistSourceEntity(source, "Recorder test", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 0))
                CredentialStore.getInstance(context).setSecrets(source, SourceSecrets(playlistUrl = feed.base + "/playlist.m3u"))
                db.channelDao().insertBatch(listOf(ChannelEntity(channelId = source, sourceId = source,
                    streamRef = feed.base + "/live.m3u8", title = "Test sports", bucket = "Sports")))
                RecordingScheduler.add(context, live)
                withTimeout(30_000) {
                    while (live.media(context) == null) {
                        val current = db.recordingDao().find(live.id)
                        if (current?.status == Recording.FAILED) {
                            fail("Live HLS recording failed before producing media: ${current.detail}")
                        }
                        delay(100)
                    }
                }
                val conflict = live.copy(id = UUID.randomUUID().toString(), startMs = now + 1)
                assertTrue(runCatching { RecordingScheduler.add(context, conflict) }.isFailure)
                context.startService(RecordingScheduler.service(context, RecordingScheduler.STOP, live.id))
                withTimeout(15_000) { while (db.recordingDao().find(live.id)?.status == Recording.ACTIVE) delay(100) }
                assertEquals(Recording.COMPLETE, db.recordingDao().find(live.id)?.status)
                assertTrue(live.media(context)!!.readText().contains("#EXT-X-ENDLIST"))
                assertFalse(live.media(context)!!.readText().contains("http"))
                assertTrue("Exact alarms must be enabled on the test device", RecordingScheduler.hasExactAccess(context))
                val start = System.currentTimeMillis() + 9000
                val timed = live.copy(id = UUID.randomUUID().toString(), title = "Future game", startMs = start, endMs = start + 8000)
                val next = timed.copy(id = UUID.randomUUID().toString(), title = "Next event",
                    startMs = timed.endMs, endMs = timed.endMs + 8000)
                scheduled.addAll(listOf(timed, next))
                scheduled.forEach { RecordingScheduler.add(context, it) }
                scenario.moveToState(Lifecycle.State.CREATED)
                withTimeout(45_000) {
                    for (item in scheduled)
                        while (db.recordingDao().find(item.id)?.status in listOf(Recording.SCHEDULED, Recording.ACTIVE)) delay(150)
                }
                for (item in scheduled) {
                    val saved = db.recordingDao().find(item.id)!!
                    assertEquals(saved.detail, Recording.COMPLETE, saved.status)
                    assertTrue(saved.media(context)!!.length() > 0)
                }
            }
            // The provider is offline. Verify that the actual saved playlist decodes a frame.
            scenario.moveToState(Lifecycle.State.RESUMED)
            val frame = CountDownLatch(1)
            var failure: PlaybackException? = null
            lateinit var texture: SurfaceTexture
            lateinit var surface: Surface
            lateinit var player: ExoPlayer
            instrument.runOnMainSync {
                texture = SurfaceTexture(false)
                surface = Surface(texture)
                player = ExoPlayer.Builder(context).build()
                player.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { frame.countDown() }
                    override fun onPlayerError(error: PlaybackException) { failure = error; frame.countDown() }
                })
                player.setVideoSurface(surface)
                player.setMediaItem(MediaItem.fromUri(Uri.fromFile(live.media(context)!!)))
                player.prepare()
                player.play()
            }
            try { assertTrue("Timed out waiting for the saved frame", frame.await(15, TimeUnit.SECONDS)); assertNull(failure) }
            finally { instrument.runOnMainSync { player.release(); surface.release(); texture.release() } }
        } finally {
            for (item in listOf(live) + scheduled) {
                if (RecordingService.isRunning(item.id)) {
                    context.startService(RecordingScheduler.service(context, RecordingScheduler.STOP, item.id))
                    withTimeout(15_000) { while (RecordingService.isRunning(item.id)) delay(100) }
                }
                RecordingScheduler.remove(context, item)
                assertFalse(item.directory(context).exists())
            }
            db.channelDao().deleteBySource(source)
            db.playlistSourceDao().deleteById(source)
            CredentialStore.getInstance(context).deleteSecrets(source)
            scenario.close()
        }
    }

    @Test fun rawTransportStreamAndProtectedHls() {
        val now = System.currentTimeMillis()
        val item = Recording(channelId = "raw-test", sourceId = "fixture", channelTitle = "Test", groupKey = "Sports",
            feedKey = "test", title = "Raw recording", startMs = now, endMs = now + 30_000)
        val dir = item.directory(context)
        try {
            feed().use { feed ->
                fun capture(path: String, sub: String) = LiveCapture(dir.resolve(sub),
                    ResolvedPlaybackRequest(feed.base + path, "Dialbird test"), System.currentTimeMillis() + 7200).run()
                assertTrue(capture("/sample.ts", ".").contains("unavailable"))
                val parts = item.mediaParts(context)
                assertTrue("Unexpected saved parts: ${parts.size}", parts.size >= 3)
                assertEquals(parts.indices.map { if (it == 0) "stream.ts" else "stream-$it.ts" }, parts.map { it.name })
                for (part in parts) {
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(part.absolutePath)
                        assertTrue(extractor.trackCount > 0)
                    } finally { extractor.release() }
                }
                val reachedLastPart = CountDownLatch(1)
                var playbackFailure: PlaybackException? = null
                lateinit var player: ExoPlayer
                instrument.runOnMainSync {
                    player = ExoPlayer.Builder(context).build()
                    player.addListener(object : Player.Listener {
                        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                            if (player.currentMediaItemIndex == parts.lastIndex) reachedLastPart.countDown()
                        }
                        override fun onPlayerError(error: PlaybackException) {
                            playbackFailure = error
                            reachedLastPart.countDown()
                        }
                    })
                    player.setMediaItems(parts.map { MediaItem.fromUri(Uri.fromFile(it)) })
                    player.prepare()
                    player.play()
                }
                try {
                    assertTrue("Saved playback did not reach the last part", reachedLastPart.await(20, TimeUnit.SECONDS))
                    assertNull(playbackFailure)
                } finally { instrument.runOnMainSync { player.release() } }
                val error = runCatching { capture("/protected.m3u8", "protected") }.exceptionOrNull()
                assertTrue(error?.message.orEmpty(), error is CaptureError)
                assertFalse(dir.resolve("protected/index.m3u8").exists())
            }
        } finally { dir.deleteRecursively() }
    }
}
