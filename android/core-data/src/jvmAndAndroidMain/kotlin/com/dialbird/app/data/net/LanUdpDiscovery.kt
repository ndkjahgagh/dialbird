package com.dialbird.app.data.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * Shared JVM/Android LAN UDP broadcast discovery helper used by Jellyfin, HDHomeRun,
 * and LAN TV Clone discovery.
 */
internal object LanUdpDiscovery {
    const val MAX_RESPONDERS: Int = 64

    fun collectBroadcastTargets(
        explicitAddresses: List<String> = emptyList(),
        allowExplicitTarget: (InetAddress) -> Boolean = { true },
        allowInterfaceBroadcast: (localAddress: InetAddress, broadcastAddress: InetAddress) -> Boolean,
    ): LinkedHashSet<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        if (explicitAddresses.isNotEmpty()) {
            for (addr in explicitAddresses) {
                val clean = addr.trim()
                if (clean.isNotEmpty()) {
                    runCatching { InetAddress.getAllByName(clean) }.getOrNull()?.forEach { resolved ->
                        if (allowExplicitTarget(resolved)) {
                            targets.add(resolved)
                        }
                    }
                }
            }
            return targets
        }
        runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()?.let { targets.add(it) }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val bcast = ifaceAddr.broadcast ?: continue
                    val localAddr = ifaceAddr.address ?: continue
                    if (allowInterfaceBroadcast(localAddr, bcast)) {
                        targets.add(bcast)
                    }
                }
            }
        }
        return targets
    }

    fun collectIpv4LanBroadcastTargets(
        isAllowedLanAddress: (InetAddress) -> Boolean,
    ): LinkedHashSet<InetAddress> = collectBroadcastTargets(
        allowInterfaceBroadcast = { localAddr, bcast ->
            bcast is Inet4Address && isAllowedLanAddress(localAddr)
        },
    )

    suspend inline fun <T> withCancellableSocket(
        closeOnNormalCompletion: Boolean = false,
        block: (DatagramSocket) -> T,
    ): T? {
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return null
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (closeOnNormalCompletion || cause != null) runCatching { socket.close() }
        }
        return try {
            socket.use { sock ->
                runCatching { sock.broadcast = true }
                block(sock)
            }
        } finally {
            cancelHandle?.dispose()
        }
    }

    fun sendProbe(
        socket: DatagramSocket,
        payload: ByteArray,
        targets: Collection<InetAddress>,
        port: Int,
    ) {
        for (dest in targets) {
            runCatching {
                socket.send(DatagramPacket(payload, payload.size, dest, port))
            }
        }
    }

    suspend inline fun sendAndReceiveLoop(
        socket: DatagramSocket,
        payload: ByteArray,
        targets: Collection<InetAddress>,
        port: Int,
        timeoutMs: Long,
        soTimeoutMs: Int,
        recvBufferSize: Int,
        resendAtThirdWindow: Boolean = false,
        maxResults: Int = MAX_RESPONDERS,
        currentResultCount: () -> Int,
        onPacket: (address: InetAddress, data: ByteArray, offset: Int, length: Int) -> Unit,
    ) {
        socket.soTimeout = soTimeoutMs
        sendProbe(socket, payload, targets, port)
        val startNs = System.nanoTime()
        val windowNs = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var resent = false
        val recvBuf = ByteArray(recvBufferSize)
        while (currentResultCount() < maxResults) {
            currentCoroutineContext().ensureActive()
            val elapsedNs = System.nanoTime() - startNs
            if (elapsedNs >= windowNs) break
            if (resendAtThirdWindow && !resent && elapsedNs >= windowNs / 3) {
                resent = true
                sendProbe(socket, payload, targets, port)
            }
            val pkt = DatagramPacket(recvBuf, recvBuf.size)
            try {
                socket.receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                break
            }
            val addr = pkt.address ?: continue
            if (pkt.length <= 0) continue
            onPacket(addr, pkt.data, pkt.offset, pkt.length)
        }
    }

    inline fun sendAndReceiveBlocking(
        payload: ByteArray,
        targets: Collection<InetAddress>,
        port: Int,
        timeoutMs: Long,
        soTimeoutMs: Int,
        recvBufferSize: Int,
        maxResults: Int = MAX_RESPONDERS,
        currentResultCount: () -> Int,
        onPacket: (address: InetAddress, data: ByteArray, offset: Int, length: Int) -> Unit,
    ) {
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return
        socket.use { sock ->
            runCatching { sock.broadcast = true }
            sock.soTimeout = soTimeoutMs
            sendProbe(sock, payload, targets, port)
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val recvBuf = ByteArray(recvBufferSize)
            while (System.nanoTime() - deadlineNs < 0L && currentResultCount() < maxResults) {
                val pkt = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                val addr = pkt.address ?: continue
                if (pkt.length <= 0) continue
                onPacket(addr, pkt.data, pkt.offset, pkt.length)
            }
        }
    }
}
