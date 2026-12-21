package com.dialbird.app.windows.desktop.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AdversarialProxyConcurrencyTest {
    @Test
    fun lastWorkerCanDisconnectBetweenSizeAndIteration() {
        Socket().use { lastClient ->
            // Force the exact interleaving that trips Kotlin's single-element toList()
            // shortcut. The worker removes and closes the socket after the size read.
            val clients = object : ConcurrentHashMap<Socket, Boolean>() {
                override val size: Int
                    get() = super.size.also {
                        if (remove(lastClient) != null) lastClient.close()
                    }
            }.keySet(true)
            clients.add(lastClient)
            val server = ProxyHttpServer { _, _ -> error("No requests expected") }
            server.use {
                // Inject a real concurrent key set without a test hook in the accept loop.
                ProxyHttpServer::class.java.getDeclaredField("activeClientSockets").apply {
                    isAccessible = true
                    set(server, clients)
                }
                server.close()
                assertTrue(lastClient.isClosed)
                assertTrue(clients.isEmpty())
            }
        }
    }

    @Test
    fun repeatedCloseDuringLastRequestLeavesNoOpenClients() {
        repeat(40) {
            val serving = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val listener = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
            ProxyHttpServer(serverSocketFactory = { listener }) { _, _ ->
                serving.countDown()
                try {
                    finish.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    // shutdownNow can interrupt the worker as it exits.
                }
                ProxyHttpServer.RequestOutcome(keepAlive = false)
            }.use { server ->
                server.start()
                Socket("127.0.0.1", server.boundPort).use { client ->
                    client.soTimeout = 5_000
                    client.getOutputStream().write("GET /ping HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    assertTrue(serving.await(5, TimeUnit.SECONDS))
                    assertEquals(1, server.activeClientSocketCount)
                    finish.countDown()
                    server.close()
                    server.close()
                    assertTrue(listener.isClosed)
                    assertEquals(-1, client.getInputStream().read())
                    assertEquals(0, server.activeClientSocketCount)
                }
            }
        }
    }

    @Test
    fun shutdownBeforeStartClosesListenerAndPreventsLateStart() {
        val listener = ServerSocket()
        ProxyHttpServer(serverSocketFactory = { listener }) { _, _ -> error("No requests expected") }.use { server ->
            server.close()
            server.start()
            assertTrue(listener.isClosed)
            assertTrue(server.isClosed)
            assertEquals(0, server.activeClientSocketCount)
        }
    }

    @Test
    fun oversizedHeaderIsRejectedBeforeDispatch() {
        ProxyHttpServer { _, _ -> error("Oversized request reached the handler") }.use { server ->
            server.start()
            Socket("127.0.0.1", server.boundPort).use { client ->
                client.soTimeout = 5_000
                val head = "GET / HTTP/1.1\r\nX-Pad: ".padEnd(ProxyHttpServer.MAX_HEADER_BYTES, 'A')
                client.getOutputStream().write(head.toByteArray())
                assertEquals(
                    "HTTP/1.1 431 Request Header Fields Too Large",
                    client.getInputStream().bufferedReader().readLine(),
                )
            }
        }
    }
}
