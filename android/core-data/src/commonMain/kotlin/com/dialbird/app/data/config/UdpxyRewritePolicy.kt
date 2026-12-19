package com.dialbird.app.data.config

import com.dialbird.app.data.net.toParsedHttpUrlOrNull

/**
 * Strictly LAN-fenced `udpxy` multicast-to-HTTP rewrite helper (Tier 2A #17).
 * Handles `udp://239.x.x.x:port` and `udp://@239.x.x.x:port` only when [udpxyBaseUrl]
 * points to a safe private LAN HTTP endpoint.
 */
object UdpxyRewritePolicy {
    fun rewriteIfEligible(
        rawStreamUrl: String,
        udpxyBaseUrl: String?,
        allowPrivateLan: Boolean,
    ): String? {
        if (!allowPrivateLan) return null
        val base = udpxyBaseUrl?.trim()?.trimEnd('/').orEmpty()
        if (base.isEmpty()) return null
        val parsedBase = base.toParsedHttpUrlOrNull() ?: return null
        if (parsedBase.scheme.lowercase() != "http" && parsedBase.scheme.lowercase() != "https") return null
        if (!UrlSecurityPolicy.isPrivateLanHostString(parsedBase.host)) return null

        val trimmed = rawStreamUrl.trim()
        val low = trimmed.lowercase()
        val rest = when {
            low.startsWith("udp://@") -> trimmed.substring(7)
            low.startsWith("udp://") -> trimmed.substring(6)
            else -> return null
        }.substringBefore('?').substringBefore('#').trimEnd('/')
        val colon = rest.lastIndexOf(':')
        if (colon <= 0 || colon == rest.lastIndex) return null
        val host = rest.substring(0, colon)
        val port = rest.substring(colon + 1).toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        if (!isIpv4Multicast(host)) return null
        return "$base/udp/$host:$port"
    }

    private fun isIpv4Multicast(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        return octets[0] in 224..239
    }
}
