package com.dialbird.app.recording

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class RecordingFaultTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val sample get() = instrumentation.context.assets.open("one-second.ts").use { it.readBytes() }

    private fun capture(dir: File, name: String, ms: Long, serve: (String) -> Pair<Int, ByteArray>): LiveCapture {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (status, content) = serve(request.url.encodedPath)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture").code(status)
                .body(content.toResponseBody()).build()
        }.build()
        return LiveCapture(dir, ResolvedPlaybackRequest("https://fixture.invalid/$name", "Dialbird QA"),
            System.currentTimeMillis() + ms, http)
    }

    @Test fun hlsRetriesInitialManifestRefreshedManifestAndSegment() {
        val dir = File(context.cacheDir, UUID.randomUUID().toString())
        val requests = mutableMapOf<String, Int>()
        val segment = sample
        try {
            capture(dir, "fixture.m3u8", 18000) { path ->
                val n = (requests[path] ?: 0) + 1
                requests[path] = n
                when {
                    path.endsWith(".m3u8") && (n == 1 || n == 3) -> 503 to byteArrayOf()
                    path.endsWith(".m3u8") -> {
                        val tail = if (n >= 4) "#EXTINF:1,\nsecond.ts\n#EXT-X-ENDLIST\n" else ""
                        200 to ("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n" +
                            "#EXTINF:1,\nfirst.ts\n" + tail).toByteArray()
                    }
                    path == "/second.ts" && n == 1 -> 503 to byteArrayOf()
                    else -> 200 to segment
                }
            }.run()
            assertTrue(requests.getValue("/fixture.m3u8") >= 4)
            assertEquals(2, requests["/second.ts"])
            assertArrayEquals(segment, dir.resolve("index-0.ts").readBytes())
            assertArrayEquals(segment, dir.resolve("index-1.ts").readBytes())
            val lines = dir.resolve("index.m3u8").readLines()
            assertEquals(listOf("index-0.ts", "index-1.ts"), lines.filter { it.endsWith(".ts") })
            assertEquals("#EXT-X-ENDLIST", lines.last())
        } finally { dir.deleteRecursively() }
    }

    @Test fun tsRetriesInitialOpenAndReconnectWithoutReplacingEarlierParts() {
        val item = Recording(channelId = "test", sourceId = "fixture", channelTitle = "Test", groupKey = "",
            feedKey = "test", title = "Test", startMs = 0, endMs = Long.MAX_VALUE)
        val dir = item.directory(context)
        val ts = sample
        val fourth = CountDownLatch(1)
        var attempts = 0
        var capture: LiveCapture? = null
        var worker: Thread? = null
        val workerError = AtomicReference<Throwable?>()
        try {
            dir.mkdirs()
            dir.resolve("stream.ts").writeBytes(ts)
            capture = capture(item.newCaptureDirectory(context), "sample.ts", 20000) {
                attempts++
                when (attempts) {
                    1, 3 -> 503 to byteArrayOf()
                    else -> {
                        if (attempts == 4) fourth.countDown()
                        200 to ts
                    }
                }
            }
            val writer = capture
            worker = thread(name = "recording-fault-reconnect") {
                try {
                    writer.run()
                } catch (t: Throwable) {
                    workerError.set(t)
                }
            }
            assertTrue(fourth.await(15, TimeUnit.SECONDS))
            val until = System.currentTimeMillis() + 3000
            val last = dir.resolve("session-1/stream-1.ts")
            while (last.length() < ts.size && System.currentTimeMillis() < until) Thread.sleep(30)
            writer.stop()
            worker.join(3000)
            assertFalse(worker.isAlive)
            workerError.get()?.let { throw it }
            val parts = item.mediaParts(context)
            assertEquals(listOf("stream.ts", "session-1/stream.ts", "session-1/stream-1.ts"),
                parts.map { it.relativeTo(dir).invariantSeparatorsPath })
            parts.forEach { assertArrayEquals(ts, it.readBytes()) }
        } finally { capture?.stop(); worker?.join(3000); dir.deleteRecursively() }
    }

    @Test fun permanentDenialDoesNotRetryAndStopInterruptsTransientBackoff() {
        val dir = File(context.cacheDir, UUID.randomUUID().toString())
        try {
            var calls = 0
            val denied = capture(dir, "protected.ts", 30000) { calls++; 403 to byteArrayOf() }
            assertTrue(runCatching { denied.run() }.exceptionOrNull()?.message.orEmpty().contains("403"))
            assertEquals(1, calls)
            val started = CountDownLatch(1)
            val unavailable = capture(dir, "fault.ts", 30000) { started.countDown(); 503 to byteArrayOf() }
            val workerError = AtomicReference<Throwable?>()
            val worker = thread(name = "recording-fault-backoff") {
                try {
                    unavailable.run()
                } catch (t: Throwable) {
                    workerError.set(t)
                }
            }
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS))
                unavailable.stop()
                worker.join(2000)
                assertFalse(worker.isAlive)
                workerError.get()?.let { throw it }
                assertTrue(dir.listFiles().isNullOrEmpty())
            } finally {
                unavailable.stop()
                worker.join(2000)
            }
        } finally { dir.deleteRecursively() }
    }
}
