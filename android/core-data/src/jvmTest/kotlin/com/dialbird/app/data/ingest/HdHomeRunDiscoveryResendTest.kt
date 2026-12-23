package com.dialbird.app.data.ingest

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import kotlin.concurrent.thread

class HdHomeRunDiscoveryResendTest {
    private val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun tunerThatMissedTheFirstQueryIsFoundByTheSecond() {
        val (found, queries) = discover(ignoredQueries = 1)
        assertEquals(listOf("127.0.0.1"), found)
        assertEquals(2, queries)
    }

    @Test
    fun tunerAnsweringBothQueriesIsListedOnce() {
        val (found, queries) = discover(ignoredQueries = 0)
        assertEquals(listOf("127.0.0.1"), found)
        assertEquals(2, queries)
    }

    private fun discover(ignoredQueries: Int): Pair<List<String>, Int> {
        val queries = AtomicInteger()
        val tuner = DatagramSocket(0, loopback)
        val responder = thread(isDaemon = true) {
            val buf = ByteArray(1024)
            try {
                while (true) {
                    val query = DatagramPacket(buf, buf.size)
                    tuner.receive(query)
                    if (queries.incrementAndGet() > ignoredQueries) {
                        val reply = discoveryReply()
                        tuner.send(DatagramPacket(reply, reply.size, query.socketAddress))
                    }
                }
            } catch (_: SocketException) {
                // Closed below once discovery has finished.
            }
        }
        val found = try {
            DatagramSocket(0, loopback).use { sock ->
                runBlocking {
                    collectHdHomeRunResponders(
                        sock = sock,
                        queryPacket = HdHomeRunClient.buildDiscoveryRequestPacket(),
                        port = tuner.localPort,
                        targets = listOf(loopback),
                        timeoutMs = 1_500L,
                        isAllowedResponder = { it == loopback },
                    )
                }
            }
        } finally {
            tuner.close()
            responder.join(2_000L)
        }
        return found to queries.get()
    }

    private fun discoveryReply(): ByteArray {
        val body = byteArrayOf(0x00, 0x03, 0x00, 0x06, 0x01, 0x04, 0x00, 0x00, 0x00, 0x01)
        val crc = CRC32().apply { update(body) }.value
        return body + ByteArray(4) { i -> (crc ushr (8 * i)).toByte() }
    }
}
