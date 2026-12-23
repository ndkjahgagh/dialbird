package com.dialbird.app.data.playback

import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ProxySessionIsolationTest {
    private val client = OkHttpClient.Builder().build()

    @After
    fun tearDown() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun get(url: String): String =
        client.newCall(Request.Builder().url(url).build()).execute().use {
            assertEquals(200, it.code)
            it.body.string()
        }

    @Test
    fun anIdleUpstreamSocketServesItsSessionAgainAndClosesWithIt() {
        val connections = AtomicInteger()
        val upstreamClosed = CountDownLatch(1)
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                while (true) {
                    val socket = try { server.accept() } catch (_: IOException) { break }
                    connections.incrementAndGet()
                    thread(isDaemon = true) {
                        try {
                            val input = socket.getInputStream().bufferedReader()
                            while (input.readLine() != null) {
                                while (!input.readLine().isNullOrEmpty()) { /* drain headers */ }
                                socket.getOutputStream().write(
                                    "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: 5\r\n\r\nvideo".toByteArray(),
                                )
                            }
                        } catch (_: IOException) {
                            // Closed by the proxy.
                        }
                        upstreamClosed.countDown()
                    }
                }
            }
            OriginBoundPlaybackProxy().use { proxy ->
                val route = proxy.registerSession(
                    "http://127.0.0.1:${server.localPort}/live.ts", "Playback test", emptyMap(), allowPrivateLan = true,
                )
                repeat(2) { assertEquals("video", get(route)) }
                assertEquals("Requests of one session share a connection", 1, connections.get())
                assertEquals(1L, upstreamClosed.count)
                proxy.unregisterSession(route)
                assertTrue("The idle socket outlived its session", upstreamClosed.await(3, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun aRefererCrossesOriginsOnlyForSessionsThatAskForIt() {
        val publicDns = object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(byteArrayOf(93, 12, 20, 30)))
        }
        val requests = CopyOnWriteArrayList<Request>()
        val upstream = OkHttpClient.Builder().dns(publicDns).addInterceptor { chain ->
            val request = chain.request().also(requests::add)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
                .body("video".toResponseBody("video/mp2t".toMediaType()))
            if (request.url.host == "cdn.example.com") {
                response.code(200).build()
            } else {
                response.code(302).header("Location", "https://cdn.example.com/live.ts").build()
            }
        }.build()
        val headers = mapOf(
            "Referer" to "https://portal.example.com/",
            "Cookie" to "session=fixture",
            "Authorization" to "Bearer fixture",
            "X-Provider-Id" to "fixture",
        )
        OriginBoundPlaybackProxy(upstream).use { proxy ->
            fun cdnRequest(forward: Boolean?): Request {
                requests.clear()
                val target = "https://media.example.com/live.ts"
                val route = if (forward == null) {
                    proxy.registerSession(target, "Playback test", headers, allowPrivateLan = false)
                } else {
                    proxy.registerSession(
                        target, "Playback test", headers, allowPrivateLan = false, forwardReferrerCrossOrigin = forward,
                    )
                }
                assertEquals("video", get(route))
                assertEquals("https://portal.example.com/", requests.first().header("Referer"))
                return requests.last().also { assertEquals("cdn.example.com", it.url.host) }
            }
            assertNull(cdnRequest(null).header("Referer"))
            assertNull(cdnRequest(false).header("Referer"))
            val forwarded = cdnRequest(true)
            assertEquals("https://portal.example.com/", forwarded.header("Referer"))
            for (name in listOf("Cookie", "Authorization", "X-Provider-Id")) assertNull(name, forwarded.header(name))
        }
    }

    @Test
    fun onlyPublicUrlsWithoutAnythingSecretCountAsCredentialFreeReferrers() {
        fun kept(value: String) =
            OriginBoundPlaybackProxy.credentialFreeReferrerHeaders(mapOf("referer" to value))["Referer"]
        for (value in listOf(
            "https://portal.example.com",
            "https://portal.example.com/player/index.html",
            "http://portal.example.com/watch?ch=12&lang=en",
        )) assertEquals(value, kept(value))
        for (value in listOf(
            "",
            "private-referrer",
            "https://viewer:fixture@portal.example.com/",
            "https://portal.example.com/watch?token=fixture",
            "https://portal.example.com/watch?wmsAuthSign=fixture",
            "https://portal.example.com/watch?v=a1b2c3d4e5f6a7b8c9d0",
            "https://portal.example.com/a1b2c3d4e5f6a7b8c9d0/index.html",
            "https://portal.example.com/a1b2c3d4e5f6a7b8c9d0.html",
            "https://portal.example.com/token=fixture",
            "http://portal.example.com/live/viewer/fixture/12.ts",
            "https://portal.example.com/#fixture",
            "http://192.168.1.10/",
            "http://localhost/",
        )) assertNull(value, kept(value))
        assertEquals(
            mapOf("Referer" to "https://portal.example.com/", "Origin" to "https://portal.example.com"),
            OriginBoundPlaybackProxy.credentialFreeReferrerHeaders(
                mapOf(
                    "Referrer" to "https://portal.example.com/",
                    "ORIGIN" to "https://portal.example.com",
                    "Cookie" to "session=fixture",
                    "X-Referer" to "https://portal.example.com/",
                ),
            ),
        )
    }
}
