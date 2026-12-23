package com.dialbird.app.data.ingest

import com.dialbird.app.data.net.DialbirdIpUtils
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.AF_INET
import platform.posix.memcpy
import platform.posix.size_t
import platform.posix.sockaddr_in

private const val DARWIN_IFF_UP = 0x1u
private const val DARWIN_IFF_BROADCAST = 0x2u
private const val DARWIN_IFF_LOOPBACK = 0x8u

/**
 * IPv4 broadcast addresses of the interfaces that are on a LAN, then the limited broadcast address.
 * Both the interface and its broadcast address must be LAN addresses, so probes never leave the local network.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun lanIpv4BroadcastTargets(): List<ByteArray> = memScoped {
    val out = ArrayList<ByteArray>(4)
    val seen = HashSet<String>()
    fun addTarget(bytes: ByteArray) {
        if (seen.add(bytes.joinToString("."))) out.add(bytes)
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
                    val bcastIp = ByteArray(4)
                    val bcastSin = bcast.reinterpret<sockaddr_in>().pointed
                    bcastIp.usePinned { p -> memcpy(p.addressOf(0), bcastSin.sin_addr.ptr, 4.convert<size_t>()) }
                    if (DialbirdIpUtils.isAllowedLanAddressBytes(ifaceIp) && DialbirdIpUtils.isAllowedLanAddressBytes(bcastIp)) {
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
