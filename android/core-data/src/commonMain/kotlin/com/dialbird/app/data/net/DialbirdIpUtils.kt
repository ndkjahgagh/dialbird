package com.dialbird.app.data.net

/**
 * Pure-Kotlin IPv4/IPv6 literal parser and SSRF / LAN CIDR classifier shared across JVM, Android, and Apple.
 */
object DialbirdIpUtils {
    private val AWS_IPV6_METADATA_BYTES = byteArrayOf(
        0xFD.toByte(), 0x00, 0x0E, 0xC2.toByte(),
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x02, 0x54,
    )

    fun parseFlexibleIpv4Literal(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4 || parts.any { it.isEmpty() }) return null
        val nums = LongArray(parts.size)
        for (i in parts.indices) {
            val p = parts[i]
            if (p[0] !in '0'..'9') return null
            val parsed = when {
                p.startsWith("0x", ignoreCase = true) -> p.substring(2).takeIf { it.isNotEmpty() }?.toLongOrNull(16)
                p.length > 1 && p.startsWith("0") -> p.toLongOrNull(8)
                else -> p.toLongOrNull(10)
            } ?: return null
            if (parsed < 0L || parsed > 0xFFFFFFFFL) return null
            nums[i] = parsed
        }
        val combined = when (nums.size) {
            1 -> nums[0]
            2 -> {
                if (nums[0] > 0xFF || nums[1] > 0xFFFFFF) return null
                (nums[0] shl 24) or nums[1]
            }
            3 -> {
                if (nums[0] > 0xFF || nums[1] > 0xFF || nums[2] > 0xFFFF) return null
                (nums[0] shl 24) or (nums[1] shl 16) or nums[2]
            }
            4 -> {
                if (nums.any { it > 0xFF }) return null
                (nums[0] shl 24) or (nums[1] shl 16) or (nums[2] shl 8) or nums[3]
            }
            else -> return null
        }
        return byteArrayOf(
            ((combined ushr 24) and 0xFF).toByte(),
            ((combined ushr 16) and 0xFF).toByte(),
            ((combined ushr 8) and 0xFF).toByte(),
            (combined and 0xFF).toByte(),
        )
    }

    /** Parses a literal IPv6 string (with or without outer brackets or `%zone`), including `::` and dotted IPv4 tail. */
    fun parseIpv6Literal(rawHost: String): ByteArray? {
        var host = rawHost.trim()
        if (host.startsWith("[") && host.endsWith("]") && host.length >= 2) {
            host = host.substring(1, host.length - 1)
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return null
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (':' !in host || host.length < 2) return null

        val address = ByteArray(16)
        var i = 0
        var b = 0
        var compressOffset = -1

        if (host[0] == ':') {
            if (host.length < 2 || host[1] != ':') return null
            i = 1
        }
        while (i < host.length) {
            if (host[i] == ':') {
                if (compressOffset != -1) return null
                i++
                if (i == host.length) {
                    compressOffset = b
                    break
                }
                compressOffset = b
                continue
            }
            var value = 0
            val groupStart = i
            while (i < host.length && i - groupStart < 4) {
                val hexDigit = host[i].digitToIntOrNull(16) ?: break
                value = (value shl 4) + hexDigit
                i++
            }
            if (i == groupStart) return null
            if (i < host.length && host[i] == '.') {
                // Dotted IPv4 suffix (4 bytes)
                if (b + 4 > 16) return null
                val ipv4Tail = host.substring(groupStart)
                val v4 = parseStrictDecimalIpv4(ipv4Tail) ?: return null
                v4.copyInto(address, b)
                b += 4
                i = host.length
                break
            }
            if (b + 2 > 16) return null
            address[b++] = (value ushr 8).toByte()
            address[b++] = (value and 0xFF).toByte()
            if (i < host.length) {
                if (host[i] != ':') return null
                i++
                if (i == host.length) return null
            }
        }
        if (b != 16) {
            if (compressOffset == -1) return null
            val tailSize = b - compressOffset
            val shift = 16 - tailSize
            for (k in tailSize - 1 downTo 0) {
                address[shift + k] = address[compressOffset + k]
            }
            address.fill(0, compressOffset, shift)
        } else if (compressOffset != -1 && b == 16) {
            // `::` had 0 omitted groups -> invalid
            return null
        }
        return address
    }

    private fun parseStrictDecimalIpv4(raw: String): ByteArray? {
        val parts = raw.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (idx in 0 until 4) {
            val p = parts[idx]
            if (p.isEmpty() || p.length > 3 || (p.length > 1 && p[0] == '0')) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[idx] = v.toByte()
        }
        return out
    }

    /** Formats a 4-byte IPv4 address into canonical dotted-decimal form (`a.b.c.d`). */
    fun canonicalizeIpv4Bytes(address: ByteArray): String {
        if (address.size != 4) return ""
        return "${address[0].toInt() and 0xFF}.${address[1].toInt() and 0xFF}.${address[2].toInt() and 0xFF}.${address[3].toInt() and 0xFF}"
    }

    /** Formats a 16-byte IPv6 address into RFC 5952 canonical lowercase form (matching OkHttp / InetAddress). */
    fun canonicalizeIpv6Bytes(address: ByteArray): String {
        if (address.size != 16) return ""
        val hextets = IntArray(8) { idx ->
            ((address[idx * 2].toInt() and 0xFF) shl 8) or (address[idx * 2 + 1].toInt() and 0xFF)
        }
        var longestRunOffset = -1
        var longestRunLength = 0
        var i = 0
        while (i < 8) {
            if (hextets[i] == 0) {
                val runStart = i
                while (i < 8 && hextets[i] == 0) i++
                val runLen = i - runStart
                if (runLen >= 2 && runLen > longestRunLength) {
                    longestRunOffset = runStart
                    longestRunLength = runLen
                }
            } else {
                i++
            }
        }
        val sb = StringBuilder(39)
        var skip = false
        for (idx in 0 until 8) {
            if (idx in longestRunOffset until longestRunOffset + longestRunLength) {
                if (!skip) {
                    sb.append("::")
                    skip = true
                }
                continue
            }
            if (idx > 0 && !skip) sb.append(':')
            skip = false
            sb.append(hextets[idx].toString(16))
        }
        return sb.toString()
    }

    fun parseIpLiteralBytes(rawHost: String): ByteArray? {
        var host = rawHost.trim().lowercase()
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return null
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return null
        return parseFlexibleIpv4Literal(host) ?: if (':' in host) parseIpv6Literal(host) else null
    }

    fun isWellKnownNat64Prefix(bytes: ByteArray): Boolean =
        bytes.size == 16 &&
            (bytes[0].toInt() and 0xFF) == 0x00 &&
            (bytes[1].toInt() and 0xFF) == 0x64 &&
            (bytes[2].toInt() and 0xFF) == 0xFF &&
            (bytes[3].toInt() and 0xFF) == 0x9B &&
            !isLocalUseNat64Prefix(bytes)

    fun isLocalUseNat64Prefix(bytes: ByteArray): Boolean =
        bytes.size == 16 &&
            (bytes[0].toInt() and 0xFF) == 0x00 &&
            (bytes[1].toInt() and 0xFF) == 0x64 &&
            (bytes[2].toInt() and 0xFF) == 0xFF &&
            (bytes[3].toInt() and 0xFF) == 0x9B &&
            (bytes[4].toInt() and 0xFF) == 0x00 &&
            (bytes[5].toInt() and 0xFF) == 0x01

    fun extractEmbeddedIpv4(bytes: ByteArray): ByteArray? {
        if (bytes.size != 16) return null
        fun b(i: Int): Int = bytes[i].toInt() and 0xFF
        if ((0..9).all { bytes[it] == 0.toByte() } &&
            ((b(10) == 0xFF && b(11) == 0xFF) || (b(10) == 0x00 && b(11) == 0x00))
        ) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        if ((0..7).all { bytes[it] == 0.toByte() } &&
            b(8) == 0xFF && b(9) == 0xFF && b(10) == 0x00 && b(11) == 0x00
        ) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        if (isWellKnownNat64Prefix(bytes) && (4..11).all { bytes[it] == 0.toByte() }) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        if (isLocalUseNat64Prefix(bytes) && (8..11).all { bytes[it] == 0.toByte() }) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        if ((b(8) and 0xFC) == 0x00 && b(9) == 0x00 && b(10) == 0x5E && b(11) == 0xFE) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        if (b(0) == 0x20 && b(1) == 0x02) {
            return byteArrayOf(bytes[2], bytes[3], bytes[4], bytes[5])
        }
        if (b(0) == 0x20 && b(1) == 0x01 && b(2) == 0x00 && b(3) == 0x00) {
            return byteArrayOf(
                (bytes[12].toInt() xor 0xFF).toByte(),
                (bytes[13].toInt() xor 0xFF).toByte(),
                (bytes[14].toInt() xor 0xFF).toByte(),
                (bytes[15].toInt() xor 0xFF).toByte(),
            )
        }
        return null
    }

    fun isEmbeddedIpv4AddressBytes(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        return isWellKnownNat64Prefix(bytes) || isLocalUseNat64Prefix(bytes) || extractEmbeddedIpv4(bytes) != null
    }

    /**
     * Allows well-formed RFC 6052 Well-Known NAT64 (`64:ff9b::/96`) through so [isBlockedSpecialAddressBytes]
     * and [isPrivateLanAddressBytes] can inspect the embedded IPv4 address directly, while still rejecting
     * IPv4-mapped, IPv4-compatible, local-use NAT64 (`64:ff9b:1::/48`), ISATAP, 6to4, and Teredo prefixes.
     */
    fun isNonNat64TransitionOrMappedIpv6Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        return isLocalUseNat64Prefix(bytes) || (!isWellKnownNat64Prefix(bytes) && extractEmbeddedIpv4(bytes) != null)
    }

    fun isBlockedSpecialAddressBytes(bytes: ByteArray): Boolean {
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            val c = bytes[2].toInt() and 0xFF
            val d = bytes[3].toInt() and 0xFF
            // 0/8, 127/8 loopback, 169.254/16 link-local, 224.0.0.0/3 (multicast >=224 + reserved >=240)
            if (a == 0 || a == 127 || (a == 169 && b == 254) || a >= 224) return true
            if (a == 100 && b == 100 && c == 100 && d == 200) return true
            return false
        }
        if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // :: (any-local) or ::1 (loopback)
            if ((0..14).all { bytes[it] == 0.toByte() } && (bytes[15] == 0.toByte() || bytes[15] == 1.toByte())) {
                return true
            }
            // fe80::/10 link-local
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            // ff00::/8 multicast
            if (b0 == 0xFF) return true
            if (isWellKnownNat64Prefix(bytes) && (4..11).any { bytes[it] != 0.toByte() }) return true
            if (isLocalUseNat64Prefix(bytes) && (8..11).any { bytes[it] != 0.toByte() }) return true
            extractEmbeddedIpv4(bytes)?.let { v4 ->
                if (isBlockedSpecialAddressBytes(v4)) return true
            }
            if (bytes.contentEquals(AWS_IPV6_METADATA_BYTES)) return true
            return false
        }
        return true
    }

    fun isPrivateLanAddressBytes(bytes: ByteArray): Boolean {
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            return when {
                a == 10 -> true // 10.0.0.0/8
                a == 172 && b in 16..31 -> true // 172.16.0.0/12
                a == 192 && b == 168 -> true // 192.168.0.0/16
                a == 100 && b in 64..127 -> true // RFC 6598 CGNAT 100.64.0.0/10
                else -> false
            }
        }
        if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // fec0::/10 deprecated site-local + fc00::/7 ULA
            if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true
            if ((b0 and 0xFE) == 0xFC) return true
            if (isLocalUseNat64Prefix(bytes)) return true
            extractEmbeddedIpv4(bytes)?.let { v4 ->
                if (isPrivateLanAddressBytes(v4)) return true
            }
            return false
        }
        return false
    }

    private fun isCloudLinkLocalMetadataIpv4(a: Int, b: Int, c: Int, d: Int): Boolean =
        a == 169 && b == 254 && (
            (c == 169 && (d == 254 || d == 253 || d == 123)) ||
                (c == 170 && (d == 2 || d == 23))
            )

    fun isAllowedLanAddressBytes(bytes: ByteArray): Boolean {
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            val c = bytes[2].toInt() and 0xFF
            val d = bytes[3].toInt() and 0xFF
            if (a == 0 || a == 127 || a >= 224) return false
            if (isCloudLinkLocalMetadataIpv4(a, b, c, d)) return false
            if (a == 100 && b == 100 && c == 100 && d == 200) return false
            return when {
                a == 10 -> true
                a == 172 && b in 16..31 -> true
                a == 192 && b == 168 -> true
                a == 100 && b in 64..127 -> true
                a == 169 && b == 254 -> true
                else -> false
            }
        }
        if (bytes.size == 16) {
            if ((0..14).all { bytes[it] == 0.toByte() } && (bytes[15] == 0.toByte() || bytes[15] == 1.toByte())) {
                return false
            }
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF) return false
            if (bytes.contentEquals(AWS_IPV6_METADATA_BYTES)) return false
            if ((0..9).all { bytes[it] == 0.toByte() } && (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF) {
                return isAllowedLanAddressBytes(byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15]))
            }
            extractEmbeddedIpv4(bytes)?.let { embedded ->
                if (isBlockedSpecialAddressBytes(embedded)) return false
            }
            val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80
            val isUla = (b0 and 0xFE) == 0xFC
            val isSiteLocal = b0 == 0xFE && (b1 and 0xC0) == 0xC0
            return isLinkLocal || isUla || isSiteLocal
        }
        return false
    }

    /** Returns `true` for RFC 2365 IPv4 Administratively Scoped Multicast (`239.0.0.0/8`). */
    fun isAdministrativelyScopedMulticast(address: ByteArray): Boolean =
        address.size == 4 && (address[0].toInt() and 0xFF) == 239

    /**
     * Reach of a multicast group, deciding which `allowPrivateLan` policy a `udp`/`rtp` join follows. Shared by the
     * Android and Desktop libmpv network-target checks so a playlist entry gets the same verdict on both.
     *
     * IPv4: 224.0.0.0/24 (Local Network Control Block, never forwarded), 239.192.0.0/14 (RFC 2365 IPv4
     * Organization-Local Scope), and 239.252.0.0/14 (RFC 2365 IPv4 Local Scope 239.255/16 and reserved expansions)
     * are [MulticastScope.LOCAL_NETWORK]; when [strictRfc2365] is `true`, the entire RFC 2365 `239.0.0.0/8` block is
     * classified as [MulticastScope.LOCAL_NETWORK]. Every other group is [MulticastScope.ROUTED]. IPv6 uses the
     * RFC 4291 scope nibble: 0/1/F -> node-local/reserved, 2..5 -> local network, anything wider -> routed. Callers
     * pass the bytes of an address already known to be multicast.
     */
    fun classifyMulticastScope(address: ByteArray): MulticastScope =
        classifyMulticastScope(address, strictRfc2365 = false)

    fun classifyMulticastScope(address: ByteArray, strictRfc2365: Boolean): MulticastScope = when (address.size) {
        4 -> {
            val a = address[0].toInt() and 0xFF
            val b = address[1].toInt() and 0xFF
            val c = address[2].toInt() and 0xFF
            when {
                a == 224 && b == 0 && c == 0 -> MulticastScope.LOCAL_NETWORK
                strictRfc2365 && a == 239 -> MulticastScope.LOCAL_NETWORK
                a == 239 && (b in 192..195 || b >= 252) -> MulticastScope.LOCAL_NETWORK
                else -> MulticastScope.ROUTED
            }
        }
        16 -> when (address[1].toInt() and 0x0F) {
            0x0, 0x1, 0xF -> MulticastScope.NODE_LOCAL
            0x2, 0x3, 0x4, 0x5 -> MulticastScope.LOCAL_NETWORK
            else -> MulticastScope.ROUTED
        }
        else -> MulticastScope.NODE_LOCAL
    }

    /** Whether a multicast group of [scope] may be joined: node-local never, local-network only with LAN access. */
    fun isMulticastScopeAllowed(scope: MulticastScope, allowPrivateLan: Boolean): Boolean = when (scope) {
        MulticastScope.NODE_LOCAL -> false
        MulticastScope.LOCAL_NETWORK -> allowPrivateLan
        MulticastScope.ROUTED -> true
    }
}

/** See [DialbirdIpUtils.classifyMulticastScope]. */
enum class MulticastScope {
    /** Interface/node-local or reserved scope: only this host, rejected like loopback. */
    NODE_LOCAL,

    /** Link/realm/admin/site-local groups (incl. mDNS/SSDP/LLMNR): local network, like private LAN. */
    LOCAL_NETWORK,

    /** Routed (organization/global, SSM, GLOP, admin-scoped ISP IPTV 239.0-251.x) groups. */
    ROUTED,
}
