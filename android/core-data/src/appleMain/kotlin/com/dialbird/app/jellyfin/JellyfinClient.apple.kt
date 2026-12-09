package com.dialbird.app.jellyfin

import com.dialbird.app.data.net.DialbirdIpUtils
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import platform.posix.AF_INET
import platform.posix.POLLIN
import platform.posix.SOCK_DGRAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_BROADCAST
import platform.posix.close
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

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun discoverJellyfinServersUdpAsync(
    timeoutMs: Long,
    port: Int,
    targetAddresses: List<String>,
): List<JellyfinDiscoveredServer> = withContext(Dispatchers.IO) {
    val boundedTimeoutMs = timeoutMs.coerceIn(100L, 10_000L)
    val queryPacket = JellyfinClient.DISCOVERY_MESSAGE.encodeToByteArray()
    val discovered = LinkedHashMap<String, JellyfinDiscoveredServer>()
    val fd = socket(AF_INET, SOCK_DGRAM, 0)
    if (fd < 0) return@withContext emptyList()
    try {
        memScoped {
            val one = alloc<IntVar>().apply { value = 1 }
            setsockopt(fd, SOL_SOCKET, SO_BROADCAST, one.ptr, sizeOf<IntVar>().convert<socklen_t>())

            val dst = alloc<sockaddr_in>().apply {
                sin_len = sizeOf<sockaddr_in>().convert()
                sin_family = AF_INET.convert()
                sin_port = (((port and 0xFF) shl 8) or ((port ushr 8) and 0xFF)).toUShort()
            }
            val targetIps = if (targetAddresses.isNotEmpty()) {
                targetAddresses.mapNotNull(::parseIpv4BytesOrNull)
            } else {
                listOf(byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()))
            }
            if (targetIps.isEmpty()) return@withContext emptyList()
            for (ipBytes in targetIps) {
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

            val deadline = Clock.System.now().toEpochMilliseconds() + boundedTimeoutMs
            val recvBuf = ByteArray(4096)
            val pfd = alloc<pollfd>()
            val src = alloc<sockaddr_in>()
            val srcLen = alloc<socklen_tVar>()
            while (true) {
                coroutineContext.ensureActive()
                val remaining = deadline - Clock.System.now().toEpochMilliseconds()
                if (remaining <= 0L) break
                pfd.fd = fd
                pfd.events = POLLIN.convert()
                pfd.revents = 0.convert()
                val ready = poll(pfd.ptr, 1u.convert(), minOf(remaining, 250L).toInt())
                if (ready < 0) break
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
                if (targetAddresses.isEmpty() && !DialbirdIpUtils.isAllowedLanAddressBytes(ipBytes)) continue
                val ipStr = buildString(15) {
                    append(ipBytes[0].toInt() and 0xFF)
                    append('.')
                    append(ipBytes[1].toInt() and 0xFF)
                    append('.')
                    append(ipBytes[2].toInt() and 0xFF)
                    append('.')
                    append(ipBytes[3].toInt() and 0xFF)
                }
                val payload = recvBuf.decodeToString(0, n)
                val parsed = JellyfinClient.parseDiscoveryResponse(payload, sourceHost = ipStr)
                if (parsed != null) {
                    val key = parsed.id.ifBlank { parsed.address }
                    if (key !in discovered) discovered[key] = parsed
                }
            }
        }
    } finally {
        close(fd)
    }
    discovered.values.toList()
}
