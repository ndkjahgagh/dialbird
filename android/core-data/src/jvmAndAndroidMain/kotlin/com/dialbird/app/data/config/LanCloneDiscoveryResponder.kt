package com.dialbird.app.data.config

import com.dialbird.app.recording.SmbSharedDvrIndex
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * UDP LAN discovery responder for TV Clone export sessions.
 * Synchronizes socket registration against the owning session generation so concurrent
 * [close] / restart transitions never leak an open UDP socket.
 */
internal class LanCloneDiscoveryResponder {
    private val socketLock = Any()
    private var activeSocket: DatagramSocket? = null
    private var activeGeneration: Long = -1L

    fun close() {
        val toClose = synchronized(socketLock) {
            val s = activeSocket
            activeSocket = null
            activeGeneration = -1L
            s
        }
        runCatching { toClose?.close() }
    }

    fun runLoop(
        expectedGeneration: Long,
        boundPort: Int,
        listenerAddress: java.net.InetAddress,
        isSessionActive: (Long) -> Boolean,
    ) {
        if (listenerAddress !is java.net.Inet4Address || !isSessionActive(expectedGeneration)) return
        val rawSock = runCatching { DatagramSocket(null) }.getOrNull() ?: return
        val sock = try {
            rawSock.apply {
                reuseAddress = true
                bind(InetSocketAddress(LanTvCloneClient.DISCOVERY_PORT))
                soTimeout = 600
            }
        } catch (_: Exception) {
            runCatching { rawSock.close() }
            return
        }
        val registered = synchronized(socketLock) {
            if (!isSessionActive(expectedGeneration)) {
                false
            } else {
                val previous = activeSocket
                activeSocket = sock
                activeGeneration = expectedGeneration
                runCatching { previous?.close() }
                true
            }
        }
        if (!registered) {
            runCatching { sock.close() }
            return
        }
        val deviceLabel = SmbSharedDvrIndex.localDeviceLabel()
            .replace('|', ' ')
            .take(36)
        // Never broadcast TLS fingerprint bytes over unauthenticated UDP; importing TVs must
        // read >=32 hex characters directly from the sharing TV's screen.
        val replyBytes = "${LanTvCloneClient.DISCOVERY_REPLY_PREFIX}$boundPort|VERIFY_ON_TV|$deviceLabel"
            .toByteArray(Charsets.UTF_8)
        val recvBuf = ByteArray(256)
        try {
            sock.use { s ->
                while (isSessionActive(expectedGeneration) && !s.isClosed) {
                    val pkt = DatagramPacket(recvBuf, recvBuf.size)
                    try {
                        s.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    if (!LanHttpFrameParser.isAllowedLanAddress(pkt.address)) continue
                    val msg = String(pkt.data, 0, pkt.length, Charsets.US_ASCII).trim()
                    if (msg == LanTvCloneClient.DISCOVERY_QUERY) {
                        runCatching {
                            // Broadcast reception needs the wildcard socket. Reply only if
                        // the OS would route this peer over the actual HTTPS address.
                        DatagramSocket().use { reply ->
                            reply.connect(pkt.address, pkt.port)
                            if (reply.localAddress == listenerAddress && isSessionActive(expectedGeneration)) {
                                reply.send(DatagramPacket(replyBytes, replyBytes.size, pkt.address, pkt.port))
                            }
                        }
                        }
                    }
                }
            }
        } finally {
            synchronized(socketLock) {
                if (activeSocket === sock && activeGeneration == expectedGeneration) {
                    activeSocket = null
                    activeGeneration = -1L
                }
            }
        }
    }
}
