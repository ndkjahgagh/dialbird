package com.dialbird.app.data.ingest

import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.platformElapsedRealtimeMs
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.AF_INET
import platform.posix.EINTR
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
actual open class HdHomeRunClientBase actual constructor()

private const val MAX_HDHR_DISCOVERED_RESPONDERS = 64
private const val DARWIN_IFF_UP = 0x1u
private const val DARWIN_IFF_BROADCAST = 0x2u
private const val DARWIN_IFF_LOOPBACK = 0x8u

@OptIn(ExperimentalForeignApi::class)
private fun collectLanIpv4BroadcastTargets(): List<ByteArray> = memScoped {
    val out = ArrayList<ByteArray>(4)
    val seen = HashSet<String>()
    fun addTarget(bytes: ByteArray) {
        if (bytes.size != 4) return
        val key = "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
        if (seen.add(key)) out.add(bytes)
    }
    val headPtr = alloc<CPointerVar<ifaddrs>>()
    if (getifaddrs(headPtr.ptr) == 0 && headPtr.value != null) {
        try {
            var cur = headPtr.value
            while (cur != null) {
                val ifa = cur.pointed
                val flags = ifa.ifa_flags
                val isUpBroadcast = (flags and DARWIN_IFF_UP) != 0u &&
                    (flags and DARWIN_IFF_BROADCAST) != 0u &&
                    (flags and DARWIN_IFF_LOOPBACK) == 0u
                val addr = ifa.ifa_addr
                val bcast = ifa.ifa_dstaddr
                if (isUpBroadcast && addr != null && bcast != null &&
                    addr.pointed.sa_family.toInt() == AF_INET &&
                    bcast.pointed.sa_family.toInt() == AF_INET
                ) {
                    val ifaceIp = ByteArray(4)
                    val ifaceSin = addr.reinterpret<sockaddr_in>().pointed
                    ifaceIp.usePinned { p -> memcpy(p.addressOf(0), ifaceSin.sin_addr.ptr, 4.convert<size_t>()) }
                    if (DialbirdIpUtils.isAllowedLanAddressBytes(ifaceIp)) {
                        val bcastIp = ByteArray(4)
                        val bcastSin = bcast.reinterpret<sockaddr_in>().pointed
                        bcastIp.usePinned { p -> memcpy(p.addressOf(0), bcastSin.sin_addr.ptr, 4.convert<size_t>()) }
                        addTarget(bcastIp)
                    }
                }
                cur = ifa.ifa_next
            }
        } finally {
            freeifaddrs(headPtr.value)
        }
    }
    addTarget(byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()))
    out
}

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun platformDiscoverHdHomeRunIps(
    queryPacket: ByteArray,
    port: Int,
    timeoutMs: Long,
): List<String> = withContext(Dispatchers.IO) {
    val respondingIps = LinkedHashSet<String>()
    val fd = socket(AF_INET, SOCK_DGRAM, 0)
    if (fd < 0) return@withContext emptyList()
    try {
        memScoped {
            val one = alloc<IntVar>().apply { value = 1 }
            setsockopt(fd, SOL_SOCKET, SO_BROADCAST, one.ptr, sizeOf<IntVar>().convert<socklen_t>())

            val dst = alloc<sockaddr_in>().apply {
                sin_len = sizeOf<sockaddr_in>().convert()
                sin_family = AF_INET.convert()
                // Apple arm64 / x86_64 targets are little-endian; swap to network byte order (big-endian).
                sin_port = (((port and 0xFF) shl 8) or ((port ushr 8) and 0xFF)).toUShort()
            }
            val targets = collectLanIpv4BroadcastTargets()
            fun sendQueries() {
                for (bcastBytes in targets) {
                    bcastBytes.usePinned { pinned ->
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
            }
            sendQueries()

            val windowMs = timeoutMs.coerceIn(400L, 3_500L)
            val deadline = platformElapsedRealtimeMs() + windowMs
            // Wi-Fi power save or a short burst can drop all of the back-to-back first datagrams, so query once more.
            val resendAt = deadline - windowMs * 2L / 3L
            var resent = false
            val recvBuf = ByteArray(1024)
            val pfd = alloc<pollfd>()
            val src = alloc<sockaddr_in>()
            val srcLen = alloc<socklen_tVar>()
            while (respondingIps.size < MAX_HDHR_DISCOVERED_RESPONDERS) {
                coroutineContext.ensureActive()
                val remaining = deadline - platformElapsedRealtimeMs()
                if (remaining <= 0L) break
                if (!resent && platformElapsedRealtimeMs() >= resendAt) {
                    resent = true
                    sendQueries()
                }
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
                if (n <= 0) continue
                if (src.sin_family.toInt() != AF_INET) continue
                val ipBytes = ByteArray(4)
                ipBytes.usePinned { ipPinned ->
                    memcpy(ipPinned.addressOf(0), src.sin_addr.ptr, 4.convert<size_t>())
                }
                if (!DialbirdIpUtils.isAllowedLanAddressBytes(ipBytes)) continue
                if (n >= 8 && HdHomeRunClient.isDiscoveryReplyPacket(recvBuf, n)) {
                    val ipStr = buildString(15) {
                        append(ipBytes[0].toInt() and 0xFF)
                        append('.')
                        append(ipBytes[1].toInt() and 0xFF)
                        append('.')
                        append(ipBytes[2].toInt() and 0xFF)
                        append('.')
                        append(ipBytes[3].toInt() and 0xFF)
                    }
                    respondingIps.add(ipStr)
                }
            }
        }
    } finally {
        close(fd)
    }
    respondingIps.toList()
}
