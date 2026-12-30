package com.dialbird.app.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import androidx.room.useWriterConnection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class RecorderDeviceTest {
    @get:Rule val restorePreferences = com.dialbird.app.ui.RestoreDialbirdPreferencesRule()
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrument.targetContext

    /** A fresh, one-second H.264 test card per live window. Works entirely on the test device. */
    internal class Feed(private val ts: ByteArray, private val manifest: ByteArray? = null) : Closeable {
        private val address = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            .also { org.junit.Assume.assumeTrue("Requires RFC1918 IPv4 interface", it != null) }!!
        private val socket = ServerSocket(0, 4, address)
        private val start = SystemClock.elapsedRealtime()
        val replacementRequests = AtomicInteger()
        val recycledRequests = AtomicInteger()
        val base = "http://${address.hostAddress}:${socket.localPort}"
        private val worker = thread(isDaemon = true, name = "recording-fixture") {
            while (!socket.isClosed) {
                val peer = runCatching { socket.accept() }.getOrNull() ?: break
                peer.use {
                    runCatching {
                        peer.soTimeout = 4000
                        val input = peer.getInputStream().bufferedReader()
                        val path = input.readLine()?.split(" ")?.getOrNull(1).orEmpty()
                        if (path == "/replacement.m3u8") replacementRequests.incrementAndGet()
                        if (path == "/recycled.m3u8") recycledRequests.incrementAndGet()
                        while (!input.readLine().isNullOrEmpty()) { /* read headers */ }
                        val seq = (SystemClock.elapsedRealtime() - start) / 1000
                        val bytes = if (manifest != null && path == "/live.m3u8") {
                            manifest
                        } else if (path.endsWith(".m3u8")) {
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

    @Test fun cancellationAndListOnlyRemovalPreserveLocalRecordingParts() = runBlocking {
        val dao = DialbirdDatabase.getInstance(context).recordingDao()
        val id = UUID.randomUUID().toString()
        val item = Recording(
            channelId = id, sourceId = id, channelTitle = "Test", groupKey = "", feedKey = id,
            title = "Interrupted", startMs = 1L, endMs = 2L,
        )
        val folder = item.directory(context)
        val part = folder.resolve("session-1/stream.ts")
        val bytes = instrument.context.assets.open("one-second.ts").use { it.readBytes() }
        try {
            check(part.parentFile!!.mkdirs())
            part.writeBytes(bytes)
            dao.upsert(item)
            assertEquals(RecordingRemoveResult.Removed, RecordingScheduler.remove(context, item))
            val kept = checkNotNull(dao.find(item.id))
            assertEquals(Recording.PARTIAL, kept.status)
            assertArrayEquals(bytes, part.readBytes())
            val recovered = item.copy(smbRelativePath = "film.ts", smbTargetId = "old-nas")
            dao.upsert(recovered)
            assertEquals(RecordingRemoveResult.Removed, RecordingScheduler.remove(context, item, forceRemoveRowOnly = true))
            val preserved = checkNotNull(dao.find(item.id))
            assertEquals(Recording.PARTIAL, preserved.status)
            assertEquals("film.ts", preserved.smbRelativePath)
            assertEquals("old-nas", preserved.smbTargetId)
            val split = kept.copy(safDocumentUri = "content://offline.example/film")
            dao.upsert(split)
            assertEquals(RecordingRemoveResult.Removed, RecordingScheduler.remove(context, split, forceRemoveRowOnly = true))
            val local = checkNotNull(dao.find(item.id))
            assertNull(local.safDocumentUri)
            assertEquals(listOf(Uri.fromFile(part)), local.resolvePlaybackUris(context))
            assertArrayEquals(bytes, part.readBytes())
            assertEquals(RecordingRemoveResult.Removed, RecordingScheduler.remove(context, local))
            assertFalse(folder.exists())
        } finally {
            dao.deleteIdle(item.id)
            folder.deleteRecursively()
        }
    }

    @Test fun liveStopOfflinePlaybackAndAlarmWithActivityStopped() = adjacentRecordings(delaySecondAlarm = false)

    @Test fun adjacentRecordingSurvivesSecondAlarmDeliveredAfterEnd() = adjacentRecordings(delaySecondAlarm = true)

    private fun adjacentRecordings(delaySecondAlarm: Boolean) = runBlocking {
        val db = DialbirdDatabase.getInstance(context)
        val seededDefaultProfile = db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID) == null
        if (seededDefaultProfile) {
            // W5-LA-01: On a pristine fresh install MainActivity halts on the age gate before
            // creating the default profile; seed it so ExternalProfilePolicy stays fail-closed
            // in production while this test remains self-contained on a freshly wiped device.
            db.userProfileDao().upsert(
                UserProfileEntity(
                    id = UserProfileEntity.DEFAULT_ID,
                    name = "Default",
                    isKidsProfile = false,
                ),
            )
        }
        val source = "rec-test-" + UUID.randomUUID()
        val alternate = "$source-alternate"
        val now = System.currentTimeMillis()
        val live = Recording(channelId = source, sourceId = source, channelTitle = "Test sports", groupKey = "Sports",
            feedKey = source, title = "Live test", startMs = now, endMs = now + 120_000)
        val scheduled = mutableListOf<Recording>()
        ModuleGatingPolicy.persistModules(
            AndroidSharedPreferencesStore(context.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)),
            EnabledAppModules(iptvLive = true, sportsHub = true, dvrRecordings = true),
            configured = true,
        )
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var testFailure: Throwable? = null
        val hadExactAccessBefore = RecordingScheduler.hasExactAccess(context)
        try {
            feed().use { feed ->
                db.playlistSourceDao().upsert(PlaylistSourceEntity(source, "Recorder test", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 0))
                CredentialStore.getInstance(context).setSecrets(source, SourceSecrets(playlistUrl = feed.base + "/playlist.m3u"))
                val original = ChannelEntity(channelId = source, sourceId = source, canonicalKey = source,
                    streamRef = feed.base + "/live.m3u8", title = "Test sports", bucket = "Sports")
                db.channelDao().insertBatch(listOf(original))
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
                if (!hadExactAccessBefore) {
                    runCatching {
                        instrument.uiAutomation.executeShellCommand(
                            "appops set ${context.packageName} SCHEDULE_EXACT_ALARM allow",
                        ).use { pfd ->
                            FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
                        }
                    }
                }
                assertTrue("Exact alarms must be enabled on the test device", RecordingScheduler.hasExactAccess(context))
                val start = System.currentTimeMillis() + 9000
                val timed = live.copy(id = UUID.randomUUID().toString(), title = "Future game", startMs = start, endMs = start + 8000)
                val next = timed.copy(id = UUID.randomUUID().toString(), title = "Next event",
                    startMs = timed.endMs, endMs = timed.endMs + 8000)
                scheduled.addAll(listOf(timed, next))
                scheduled.forEach { RecordingScheduler.add(context, it) }
                // The old ID is now an unrelated, equally playable station. Only the
                // alternate source still carries the feed that was booked.
                db.playlistSourceDao().upsert(PlaylistSourceEntity(alternate, "Alternate", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 1))
                CredentialStore.getInstance(context).setSecrets(alternate, SourceSecrets(playlistUrl = feed.base + "/alternate.m3u"))
                db.channelDao().insertBatch(listOf(
                    original.copy(canonicalKey = "$source-other", title = "Other", streamRef = feed.base + "/recycled.m3u8"),
                    original.copy(channelId = alternate, sourceId = alternate, streamRef = feed.base + "/replacement.m3u8"),
                ))
                scenario.moveToState(Lifecycle.State.CREATED)
                if (delaySecondAlarm) {
                    // Withhold just the second wakeup. Replay its real receiver after expiry
                    // to check both continuity and idempotence of the late delivery.
                    RecordingScheduler.cancelAlarmForRecording(context, next.id)
                    delay((next.endMs + 500L - System.currentTimeMillis()).coerceAtLeast(0L))
                    deliverRecordingAlarm(context, next.id)
                }
                withTimeout(45_000) {
                    for (item in scheduled)
                        while (db.recordingDao().find(item.id)?.status in listOf(Recording.SCHEDULED, Recording.ACTIVE)) delay(150)
                }
                val outcomes = scheduled.mapIndexed { index, item ->
                    val saved = db.recordingDao().find(item.id)!!
                    val timing = "booking=${index + 1} elapsed=${SystemClock.elapsedRealtime()} key=${item.id.hashCode()} start=${item.startMs} end=${item.endMs} " +
                        "observed=${System.currentTimeMillis()} exact=${RecordingScheduler.hasExactAccess(context)} " +
                        "freeBytes=${context.filesDir.usableSpace} code=${saved.detailCode} status=${saved.status}"
                    android.util.Log.i("DialbirdDvrTiming", timing)
                    saved to timing
                }
                for ((saved, timing) in outcomes) {
                    assertEquals("$timing ${saved.detail}", Recording.COMPLETE, saved.status)
                    assertTrue(saved.media(context)!!.length() > 0)
                }
                assertTrue("No request for the booked feed", feed.replacementRequests.get() > 0)
                assertEquals("Tuned a recycled channel ID", 0, feed.recycledRequests.get())
            }
            // A stale Cancel action must leave the completed recording intact.
            assertEquals(RecordingRemoveResult.BlockedActive, RecordingScheduler.remove(context, live))
            assertEquals(Recording.COMPLETE, db.recordingDao().find(live.id)?.status)
            // The provider is offline. Verify that the actual saved playlist decodes a frame.
            scenario.moveToState(Lifecycle.State.RESUMED)
            val frame = CountDownLatch(1)
            var failure: PlaybackException? = null
            var texture: SurfaceTexture? = null
            var surface: Surface? = null
            var player: ExoPlayer? = null
            try {
                instrument.runOnMainSync {
                    val createdTexture = SurfaceTexture(false).also { texture = it }
                    val createdSurface = Surface(createdTexture).also { surface = it }
                    val createdPlayer = ExoPlayer.Builder(context).build().also { player = it }
                    createdPlayer.addListener(object : Player.Listener {
                        override fun onRenderedFirstFrame() { frame.countDown() }
                        override fun onPlayerError(error: PlaybackException) { failure = error; frame.countDown() }
                    })
                    createdPlayer.setVideoSurface(createdSurface)
                    createdPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(live.media(context)!!)))
                    createdPlayer.prepare()
                    createdPlayer.play()
                }
                assertTrue("Timed out waiting for the saved frame", frame.await(15, TimeUnit.SECONDS))
                assertNull(failure)
            } finally {
                instrument.runOnMainSync {
                    runCatching { player?.release() }
                    runCatching { surface?.release() }
                    runCatching { texture?.release() }
                }
            }
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            val cleanupErrors = mutableListOf<Throwable>()
            suspend fun cleanup(block: suspend () -> Unit) {
                try {
                    block()
                } catch (failure: Throwable) {
                    cleanupErrors.add(failure)
                }
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                for (item in listOf(live) + scheduled) {
                    cleanup {
                        if (RecordingService.isRunning(item.id)) {
                            if (!RecordingService.requestStop(item.id)) {
                                // Ensure the activity is foregrounded before falling back to startService on API 26+.
                                runCatching { scenario.moveToState(Lifecycle.State.RESUMED) }
                                context.startService(RecordingScheduler.service(context, RecordingScheduler.STOP, item.id))
                            }
                            withTimeout(15_000) { while (RecordingService.isRunning(item.id)) delay(100) }
                        }
                    }
                    cleanup {
                        // Delete the current row. The original SCHEDULED snapshot only authorizes cancellation.
                        db.recordingDao().find(item.id)?.let { current ->
                            assertEquals(RecordingRemoveResult.Removed, RecordingScheduler.remove(context, current))
                        }
                        assertFalse(item.directory(context).exists())
                    }
                }
                cleanup { db.channelDao().deleteBySource(source) }
                cleanup { db.playlistSourceDao().deleteById(source) }
                cleanup { CredentialStore.getInstance(context).deleteSecrets(source) }
                cleanup { db.channelDao().deleteBySource(alternate) }
                cleanup { db.playlistSourceDao().deleteById(alternate) }
                cleanup { CredentialStore.getInstance(context).deleteSecrets(alternate) }
                // Do not revoke SCHEDULE_EXACT_ALARM back to `default` inside the instrumented process:
                // on API 31–36 AppOpsService immediately terminates the app/instrumentation process,
                // aborting scenario.close() and subsequent tests (see FutureAlarmRetentionTest.kt).
                cleanup { scenario.close() }
                if (seededDefaultProfile) {
                    cleanup {
                        db.useWriterConnection { connection ->
                            connection.usePrepared("DELETE FROM user_profiles WHERE id = ?") { statement ->
                                statement.bindText(1, UserProfileEntity.DEFAULT_ID)
                                statement.step()
                            }
                        }
                    }
                }
            }
            if (cleanupErrors.isNotEmpty()) {
                val primary = testFailure ?: cleanupErrors.removeAt(0)
                cleanupErrors.forEach(primary::addSuppressed)
                if (testFailure == null) throw primary
            }
        }
    }

    @Test fun rawTransportStreamAndProtectedHls() {
        val now = System.currentTimeMillis()
        val item = Recording(channelId = "raw-test", sourceId = "fixture", channelTitle = "Test", groupKey = "Sports",
            feedKey = "test", title = "Raw recording", startMs = now, endMs = now + 30_000)
        val dir = item.directory(context)
        try {
            feed().use { feed ->
                // This test owns the server bound to the device's private interface.
                fun capture(path: String, sub: String) = LiveCapture(
                    dir.resolve(sub),
                    ResolvedPlaybackRequest(feed.base + path, "Dialbird test", allowPrivateLan = true),
                    System.currentTimeMillis() + 7200,
                ).run()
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
                var player: ExoPlayer? = null
                try {
                    instrument.runOnMainSync {
                        val createdPlayer = ExoPlayer.Builder(context).build().also { player = it }
                        createdPlayer.addListener(object : Player.Listener {
                            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                                if (createdPlayer.currentMediaItemIndex == parts.lastIndex) reachedLastPart.countDown()
                            }
                            override fun onPlayerError(error: PlaybackException) {
                                playbackFailure = error
                                reachedLastPart.countDown()
                            }
                        })
                        createdPlayer.setMediaItems(parts.map { MediaItem.fromUri(Uri.fromFile(it)) })
                        createdPlayer.prepare()
                        createdPlayer.play()
                    }
                    assertTrue("Saved playback did not reach the last part", reachedLastPart.await(20, TimeUnit.SECONDS))
                    assertNull(playbackFailure)
                } finally {
                    instrument.runOnMainSync { runCatching { player?.release() } }
                }
                val error = runCatching { capture("/protected.m3u8", "protected") }.exceptionOrNull()
                assertTrue(error?.message.orEmpty(), error is CaptureError)
                assertFalse(dir.resolve("protected/index.m3u8").exists())
            }
        } finally { dir.deleteRecursively() }
    }
}

/** Wait for the receiver's goAsync() work, including the expiry decision. */
internal fun deliverRecordingAlarm(context: Context, id: String) {
    val finished = CountDownLatch(1)
    val alarm = Intent(context, RecordingAlarmReceiver::class.java)
        .setAction(RecordingScheduler.START).putExtra("id", id)
    context.sendOrderedBroadcast(alarm, null, object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { finished.countDown() }
    }, null, 0, null, null)
    assertTrue("Late alarm did not finish", finished.await(12, TimeUnit.SECONDS))
}
