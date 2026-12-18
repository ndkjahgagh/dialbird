package com.dialbird.app.jellyfin

import com.dialbird.app.data.net.DialbirdIpUtils
import kotlin.time.TimeSource
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.AF_INET
import platform.posix.EINTR
import platform.posix.IFF_BROADCAST
import platform.posix.IFF_LOOPBACK
import platform.posix.IFF_UP
import platform.posix.POLLIN
import platform.posix.SOCK_DGRAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_BROADCAST
import platform.posix.close
import platform.posix.errno
import platform.posix.memcpy
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recvfrom
import platform.posix.sendto
import platform.posix.setsockopt
import platform.posix.size_t
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_t
import platform.posix.socklen_tVar

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class JellyfinClientBase actual constructor()

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class JellyfinClientCompanionBase actual constructor()

private const val MAX_DISCOVERED_SERVERS = 64

private fun parseIpv4BytesOrNull(host: String): ByteArray? {
    val parts = host.trim().split('.')
    if (parts.size != 4) return null
    val out = ByteArray(4)
    for (i in 0 until 4) {
        val octet = parts[i].toIntOrNull() ?: return null
        if (octet !in 0..255) return null
        out[i] = octet.toByte()
    }
    return out
}

private fun isLimitedBroadcastIpv4(bytes: ByteArray): Boolean =
    bytes.size == 4 && bytes.all { (it.toInt() and 0xFF) == 255 }

private fun isAllowedLanUdpTargetBytes(bytes: ByteArray): Boolean =
    DialbirdIpUtils.isAllowedLanAddressBytes(bytes) || isLimitedBroadcastIpv4(bytes)

private fun formatIpv4(bytes: ByteArray): String = buildString(15) {
    append(bytes[0].toInt() and 0xFF)
    append('.')
    append(bytes[1].toInt() and 0xFF)
    append('.')
    append(bytes[2].toInt() and 0xFF)
    append('.')
    append(bytes[3].toInt() and 0xFF)
}

@OptIn(ExperimentalForeignApi::class)
private fun enumerateInterfaceBroadcastIpv4Targets(): List<ByteArray> = memScoped {
    val out = LinkedHashMap<String, ByteArray>()
    val limited = byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte())
    out["255.255.255.255"] = limited
    val headVar = alloc<CPointerVar<ifaddrs>>()
    if (getifaddrs(headVar.ptr) != 0) return out.values.toList()
    val head = headVar.value ?: return out.values.toList()
    try {
        var cur = headVar.value
        while (cur != null) {
            val iface = cur.pointed
            val flags = iface.ifa_flags.toInt()
            val isUp = (flags and IFF_UP) != 0
            val isLoopback = (flags and IFF_LOOPBACK) != 0
            val hasBroadcast = (flags and IFF_BROADCAST) != 0
            val addr = iface.ifa_addr
            val bcast = iface.ifa_dstaddr
            if (isUp && !isLoopback && hasBroadcast &&
                addr != null && addr.pointed.sa_family.toInt() == AF_INET &&
                bcast != null && bcast.pointed.sa_family.toInt() == AF_INET
            ) {
                val bcastIn = bcast.reinterpret<sockaddr_in>()
                val bcastBytes = ByteArray(4)
                bcastBytes.usePinned { pinned ->
                    memcpy(pinned.addressOf(0), bcastIn.pointed.sin_addr.ptr, 4.convert<size_t>())
                }
                if (isAllowedLanUdpTargetBytes(bcastBytes)) {
                    val key = formatIpv4(bcastBytes)
                    if (!out.containsKey(key)) out[key] = bcastBytes
                }
            }
            cur = iface.ifa_next
        }
    } finally {
        freeifaddrs(head)
    }
    out.values.toList()
}

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun discoverJellyfinServersUdpAsync(
    timeoutMs: Long,
    port: Int,
    targetAddresses: List<String>,
): List<JellyfinDiscoveredServer> = withContext(Dispatchers.IO) {
    val boundedTimeoutMs = timeoutMs.coerceIn(100L, 10_000L)
    val targetIps = if (targetAddresses.isNotEmpty()) {
        val dedup = LinkedHashMap<String, ByteArray>()
        for (addr in targetAddresses) {
            val bytes = parseIpv4BytesOrNull(addr) ?: continue
            if (isAllowedLanUdpTargetBytes(bytes)) {
                val key = formatIpv4(bytes)
                if (!dedup.containsKey(key)) dedup[key] = bytes
            }
        }
        dedup.values.toList()
    } else {
        enumerateInterfaceBroadcastIpv4Targets()
    }
    if (targetIps.isEmpty()) return@withContext emptyList()

    val queryPacket = JellyfinClient.DISCOVERY_MESSAGE.encodeToByteArray()
    val discovered = LinkedHashMap<String, JellyfinDiscoveredServer>()
    val fd = socket(AF_INET, SOCK_DGRAM, 0)
    if (fd < 0) return@withContext emptyList()
    val fdClosed = atomic(false)
    fun closeSocketOnce() {
        if (fdClosed.compareAndSet(false, true)) {
            close(fd)
        }
    }
    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
        closeSocketOnce()
    }
    try {
        memScoped {
            val one = alloc<IntVar>().apply { value = 1 }
            setsockopt(fd, SOL_SOCKET, SO_BROADCAST, one.ptr, sizeOf<IntVar>().convert<socklen_t>())

            val dst = alloc<sockaddr_in>().apply {
                sin_len = sizeOf<sockaddr_in>().convert()
                sin_family = AF_INET.convert()
                sin_port = (((port and 0xFF) shl 8) or ((port ushr 8) and 0xFF)).toUShort()
            }
            for (ipBytes in targetIps) {
                currentCoroutineContext().ensureActive()
                ipBytes.usePinned { pinned ->
                    memcpy(dst.sin_addr.ptr, pinned.addressOf(0), 4.convert<size_t>())
                }
                queryPacket.usePinned { pinned ->
                    sendto(
                        fd,
                        pinned.addressOf(0),
                        queryPacket.size.convert(),
                        0,
                        dst.ptr.reinterpret(),
                        sizeOf<sockaddr_in>().convert(),
                    )
                }
            }

            val startMark = TimeSource.Monotonic.markNow()
            val recvBuf = ByteArray(4096)
            val pfd = alloc<pollfd>()
            val src = alloc<sockaddr_in>()
            val srcLen = alloc<socklen_tVar>()
            while (discovered.size < MAX_DISCOVERED_SERVERS) {
                currentCoroutineContext().ensureActive()
                val remaining = boundedTimeoutMs - startMark.elapsedNow().inWholeMilliseconds
                if (remaining <= 0L) break
                pfd.fd = fd
                pfd.events = POLLIN.convert()
                pfd.revents = 0.convert()
                val ready = poll(pfd.ptr, 1u.convert(), minOf(remaining, 250L).toInt())
                if (ready < 0) {
                    if (errno == EINTR) continue
                    break
                }
                if (ready == 0 || (pfd.revents.toInt() and POLLIN) == 0) continue

                srcLen.value = sizeOf<sockaddr_in>().convert()
                val n = recvBuf.usePinned { recvPinned ->
                    recvfrom(
                        fd,
                        recvPinned.addressOf(0),
                        recvBuf.size.convert(),
                        0,
                        src.ptr.reinterpret(),
                        srcLen.ptr,
                    ).toInt()
                }
                if (n <= 0 || src.sin_family.toInt() != AF_INET) continue
                val ipBytes = ByteArray(4)
                ipBytes.usePinned { ipPinned ->
                    memcpy(ipPinned.addressOf(0), src.sin_addr.ptr, 4.convert<size_t>())
                }
                if (!DialbirdIpUtils.isAllowedLanAddressBytes(ipBytes)) continue
                val ipStr = formatIpv4(ipBytes)
                val payload = recvBuf.decodeToString(0, n)
                val parsed = JellyfinClient.parseDiscoveryResponse(payload, sourceHost = ipStr)
                if (parsed != null) {
                    val key = parsed.id.ifBlank { parsed.address }
                    if (key !in discovered) discovered[key] = parsed
                }
            }
            currentCoroutineContext().ensureActive()
        }
    } finally {
        cancelHandle?.dispose()
        closeSocketOnce()
    }
    discovered.values.toList()
}
