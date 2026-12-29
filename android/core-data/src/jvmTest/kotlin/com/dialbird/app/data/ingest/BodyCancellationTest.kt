package com.dialbird.app.data.ingest

import com.dialbird.app.vod.useCancellableResponse
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import kotlin.test.Test
import kotlin.test.assertTrue

class BodyCancellationTest {
    @Test fun textOnlyDoesNotRetainBytesOrConsumeFailureBodies() = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val ok = chain.request().url.encodedPath == "/ok"
            Response.Builder().request(chain.request()).code(if (ok) 200 else 404)
                .message("fixture").protocol(Protocol.HTTP_1_1)
                .body(Buffer().writeUtf8(if (ok) "hello" else "failure".repeat(100)).asResponseBody()).build()
        }.build()
        try {
            val client = IptvHttpClient(http)
            for (path in listOf("ok", "missing")) {
                val result = client.executeRawAsync(HttpRequestSpec("https://fixture.invalid/$path",
                    registerWithSyncRequests = false, successTextOnly = true, maxResponseBytes = 5L))
                assertTrue(result.bodyBytes.isEmpty())
                assertTrue(result.bodyText == if (path == "ok") "hello" else "")
            }
        } finally {
            http.dispatcher.executorService.shutdown()
        }
    }

    private class StalledBody : Source {
        val reading = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val closed = CountDownLatch(1)
        override fun read(sink: Buffer, byteCount: Long): Long {
            reading.countDown()
            cancelled.await(8, TimeUnit.SECONDS)
            throw IOException("body interrupted")
        }
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() { closed.countDown() }
    }

    @Test fun cancelWhileReadingReachesOkHttpWithoutSyncScope() = runBlocking {
        for (raw in listOf(true, false)) {
            val body = StalledBody()
            val http = OkHttpClient.Builder()
                .eventListener(object : EventListener() {
                    override fun canceled(call: Call) { body.cancelled.countDown() }
                })
                .addInterceptor { chain ->
                    Response.Builder().request(chain.request()).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                        .body(body.buffer().asResponseBody()).build()
                }.build()
            val client = IptvHttpClient(http)
            val request = launch(Dispatchers.IO) {
                val url = "https://provider.invalid/fixture"
                if (raw) client.executeRawAsync(HttpRequestSpec(url, registerWithSyncRequests = false))
                else client.fetchTextAsync(url, "test", emptyMap(), 65536, false)
            }
            try {
                assertTrue(body.reading.await(3, TimeUnit.SECONDS))
                request.cancel()
                assertTrue(body.cancelled.await(3, TimeUnit.SECONDS), "OkHttp call still blocked, raw=$raw")
                withTimeout(3000) { request.join() }
                assertTrue(body.closed.await(1, TimeUnit.SECONDS))
            } finally {
                body.cancelled.countDown()
                request.cancelAndJoin()
                http.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test fun transferCancellationClosesReadBeforeManagerJoin() = runBlocking {
        val body = StalledBody()
        val response = HttpBufferedResponse(body.buffer(), 200, "https://provider.invalid", closeAction = {
            body.cancelled.countDown()
        })
        val job = launch(Dispatchers.IO) {
            runCatching { response.useCancellableResponse { it.source.readByte() } }
        }
        try {
            assertTrue(body.reading.await(3, TimeUnit.SECONDS))
            job.cancel()
            assertTrue(body.cancelled.await(3, TimeUnit.SECONDS))
            withTimeout(3000) { job.join() }
        } finally {
            body.cancelled.countDown()
            job.cancelAndJoin()
        }
    }
}
