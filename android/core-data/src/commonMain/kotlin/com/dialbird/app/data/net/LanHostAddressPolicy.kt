package com.dialbird.app.data.net

/**
 * Pure KMP LAN host/authority validation shared across SMB, HDHomeRun, and URL policies.
 */
object LanHostAddressPolicy {
    const val DEFAULT_SMB_PORT = 445

    private val SCHEME_PREFIX_RE = Regex("""^[A-Za-z][A-Za-z0-9+.\-]*://""")
    private val HOSTNAME_RE = Regex("""^[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?)*$""")
    private val BASE_PATH_RE = Regex("""^[A-Za-z0-9._~%\-/]+$""")
    private val DEVICE_DOC_RE = Regex("""^(?:discover|lineup)\.json$""", RegexOption.IGNORE_CASE)
    private val BLOCKED_HOSTNAMES = setOf(
        "localhost",
        "localhost.localdomain",
        "ip6-localhost",
        "ip6-loopback",
        "metadata",
        "metadata.goog",
        "metadata.google.internal",
        "169.254.169.254",
        "169.254.170.2",
        "169.254.170.23",
        "169.254.169.253",
        "169.254.169.123",
        "100.100.100.200",
    )

    private fun isBlockedHostname(normalizedHost: String): Boolean =
        normalizedHost in BLOCKED_HOSTNAMES ||
            normalizedHost.endsWith(".localhost") ||
            normalizedHost.endsWith(".localhost.localdomain")

    fun parseHostAndPort(rawHost: String, defaultPort: Int = DEFAULT_SMB_PORT): Pair<String, Int>? {
        if (rawHost.any { it.code < 0x20 || it.code >= 0x7F }) return null
        var trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code >= 0x7F } ||
            '/' in trimmed || '\\' in trimmed || '@' in trimmed || '?' in trimmed || '#' in trimmed
        ) {
            return null
        }

        var port = defaultPort
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1) return null
            val inside = trimmed.substring(1, closeIdx)
            val tail = trimmed.substring(closeIdx + 1)
            if (tail.isNotEmpty()) {
                if (!tail.startsWith(":")) return null
                port = tail.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            }
            trimmed = inside
        } else {
            val firstColon = trimmed.indexOf(':')
            val lastColon = trimmed.lastIndexOf(':')
            if (firstColon > 0 && firstColon == lastColon) {
                val parsedPort = trimmed.substring(lastColon + 1).toIntOrNull()
                if (parsedPort != null && parsedPort in 1..65535) {
                    port = parsedPort
                    trimmed = trimmed.substring(0, lastColon)
                } else {
                    return null
                }
            }
        }

        val zoneIdx = trimmed.indexOf('%')
        if (zoneIdx >= 0 && ':' !in trimmed.substring(0, zoneIdx)) return null
        if (zoneIdx >= 0) trimmed = trimmed.substring(0, zoneIdx)
        while (trimmed.endsWith('.')) trimmed = trimmed.dropLast(1)
        val normalized = trimmed.lowercase()
        if (normalized.isEmpty()) return null
        return normalized to port
    }

    /**
     * Returns `true` when [host] is a valid Tailscale MagicDNS hostname (`*.ts.net`,
     * case-insensitive after trimming whitespace and trailing dots, rejecting bare `"ts.net"`).
     * Intentionally excludes raw RFC 6598 CGNAT IPs (`100.64.0.0/10`) so ISP WAN CGNAT vs
     * Tailscale NIC routing distinction remains intact.
     */
    fun isTailscaleMagicDnsHost(host: String): Boolean {
        if (host.any { it.code < 0x20 || it.code >= 0x7F }) return false
        val trimmed = host.trim()
        if (trimmed.isEmpty() ||
            trimmed.any { it.isWhitespace() || it == '/' || it == '\\' || it == '@' || it == '?' || it == '#' || it == ':' || it == '[' || it == ']' }
        ) {
            return false
        }
        var normalized = trimmed.lowercase()
        while (normalized.endsWith('.')) normalized = normalized.dropLast(1)
        if (!normalized.endsWith(".ts.net") || normalized.length <= ".ts.net".length) return false
        return HOSTNAME_RE.matches(normalized)
    }

    /**
     * Syntactic private-LAN host check (for IP literals, `.local`/`.lan`/`.home.arpa`/`.internal`,
     * Tailscale MagicDNS `*.ts.net`, and single-label LAN hostnames).
     * Hosts with DNS resolution additionally check resolved IPs in JVM/Android SMB storage.
     */
    fun isAllowedLanHostString(host: String): Boolean {
        val (normalized, _) = parseHostAndPort(host) ?: return false
        if (isBlockedHostname(normalized)) return false

        DialbirdIpUtils.parseFlexibleIpv4Literal(normalized)?.let { bytes ->
            return DialbirdIpUtils.isAllowedLanAddressBytes(bytes)
        }
        if (':' in normalized) {
            val bytes = DialbirdIpUtils.parseIpv6Literal(normalized) ?: return false
            return DialbirdIpUtils.isAllowedLanAddressBytes(bytes)
        }
        if (!HOSTNAME_RE.matches(normalized)) return false
        val isLocalMdns = listOf(".local", ".lan", ".home.arpa", ".internal").any {
            normalized.endsWith(it) && normalized.length > it.length
        }
        val isSingleLabelLan = '.' !in normalized && normalized.any { it in 'a'..'z' }
        return isLocalMdns || isSingleLabelLan || isTailscaleMagicDnsHost(normalized)
    }

    fun isSafeHostString(rawHost: String): Boolean {
        if (rawHost.any { it.code < 0x20 || it.code >= 0x7F }) return false
        var host = rawHost.trim().lowercase()
        if (host.isEmpty() ||
            host.any { it.isWhitespace() || it == '/' || it == '\\' || it == '@' || it == '?' || it == '#' }
        ) {
            return false
        }
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") || host.endsWith("]")) {
            if (!host.startsWith("[") || !host.endsWith("]") || host.length <= 2) return false
            host = host.substring(1, host.length - 1)
            // Brackets are only valid for IPv6 literals; reject bracketed hostnames/IPv4 (e.g. "[localhost.]").
            if (':' !in host) return false
        }
        if ('[' in host || ']' in host) return false
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return false
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.isEmpty() || isBlockedHostname(host)) return false
        DialbirdIpUtils.parseFlexibleIpv4Literal(host)?.let { bytes ->
            return !DialbirdIpUtils.isBlockedSpecialAddressBytes(bytes)
        }
        if (':' in host) {
            val bytes = DialbirdIpUtils.parseIpv6Literal(host) ?: return false
            return !DialbirdIpUtils.isBlockedSpecialAddressBytes(bytes)
        }
        parsePlexDirectIpBytes(host)?.let { plexIp ->
            if (DialbirdIpUtils.isBlockedSpecialAddressBytes(plexIp)) return false
        }
        return true
    }

    fun hdhomerunParseAuthority(raw: String): Pair<String, Int?>? {
        if (raw.any { it.code < 0x20 || it.code >= 0x7F }) return null
        var cleaned = raw.trim()
        if (cleaned.isEmpty()) return null
        cleaned = cleaned.replaceFirst(SCHEME_PREFIX_RE, "")
        cleaned = cleaned.substringBefore('/').substringBefore('?').substringBefore('#').trim()
        if (cleaned.isEmpty() || '@' in cleaned || '\\' in cleaned || cleaned.any { it.isWhitespace() || it.code < 0x20 || it.code >= 0x7F }) return null

        val host: String
        var port: Int? = null
        if (cleaned.startsWith("[")) {
            val close = cleaned.indexOf(']')
            if (close <= 1) return null
            host = cleaned.substring(1, close).trim()
            val rest = cleaned.substring(close + 1).trim()
            if (rest.isNotEmpty()) {
                if (!rest.startsWith(":")) return null
                port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            }
        } else {
            val firstColon = cleaned.indexOf(':')
            val lastColon = cleaned.lastIndexOf(':')
            if (firstColon >= 0 && firstColon == lastColon) {
                host = cleaned.substring(0, firstColon).trim()
                port = cleaned.substring(firstColon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            } else {
                host = cleaned
            }
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0 && ':' !in host.substring(0, zoneIdx)) return null
        val cleanHost = (if (zoneIdx >= 0) host.substring(0, zoneIdx) else host).trimEnd('.')
        if (cleanHost.isEmpty()) return null
        return cleanHost to port
    }

    fun hdhomerunFormatAuthority(host: String, port: Int?): String {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        val bracketed = if (':' in clean) "[$clean]" else clean
        return if (port != null) "$bracketed:$port" else bracketed
    }

    fun hdhomerunNormalizeHost(raw: String): String {
        val parsed = hdhomerunParseAuthority(raw) ?: return ""
        val canonical = "http://${hdhomerunFormatAuthority(parsed.first, parsed.second)}".toParsedHttpUrlOrNull()
        return if (canonical != null) {
            hdhomerunFormatAuthority(canonical.host, parsed.second)
        } else {
            hdhomerunFormatAuthority(parsed.first, parsed.second)
        }
    }

    fun hdhomerunIsValidLanHost(rawHost: String): Boolean {
        val parsed = hdhomerunParseAuthority(rawHost) ?: return false
        val authority = hdhomerunNormalizeHost(rawHost)
        if (authority.isEmpty()) return false
        if ("http://$authority/discover.json".toParsedHttpUrlOrNull() == null) return false
        return isAllowedLanHostString(authority) && isSafeHostString(parsed.first)
    }

    fun hdhomerunNormalizeBase(raw: String): String {
        val noScheme = raw.trim().replaceFirst(SCHEME_PREFIX_RE, "")
        val cut = noScheme.substringBefore('?').substringBefore('#').trim()
        if (cut.isEmpty() || cut.any { it.isWhitespace() || it == '\\' }) return ""
        val slash = cut.indexOf('/')
        val authorityPart = if (slash >= 0) cut.substring(0, slash) else cut
        val rawPath = if (slash >= 0) cut.substring(slash + 1) else ""
        val authority = hdhomerunNormalizeHost(authorityPart)
        if (authority.isEmpty()) return ""
        val segs = rawPath.split('/').filter { it.isNotEmpty() }.toMutableList()
        if (segs.isNotEmpty() && DEVICE_DOC_RE.matches(segs.last())) segs.removeAt(segs.size - 1)
        if (segs.isEmpty()) return authority
        if (segs.any { it == "." || it == ".." }) return ""
        val path = segs.joinToString("/")
        if (!BASE_PATH_RE.matches(path) || path.length > 512) return ""
        return "$authority/$path"
    }

    fun hdhomerunIsValidLanBase(raw: String): Boolean {
        val base = hdhomerunNormalizeBase(raw)
        if (base.isEmpty()) return false
        val authority = base.substringBefore('/')
        if (!hdhomerunIsValidLanHost(authority)) return false
        return "http://$base/discover.json".toParsedHttpUrlOrNull() != null
    }

    /**
     * Parses the IPv4/IPv6 bytes encoded in the first label of a `*.plex.direct` hostname
     * (e.g. `192-168-0-50.<hash>.plex.direct` or `100-64-1-2.<hash>.plex.direct`).
     * Returns `null` if [rawHost] is not a `*.plex.direct` host with an encoded IP prefix.
     */
    fun parsePlexDirectIpBytes(rawHost: String): ByteArray? {
        var host = rawHost.trim().lowercase()
        while (host.endsWith('.')) host = host.dropLast(1)
        if (!host.endsWith(".plex.direct")) return null
        val firstDot = host.indexOf('.')
        if (firstDot <= 0) return null
        val prefix = host.substring(0, firstDot)
        val dashParts = prefix.split('-')
        if (dashParts.size == 4 && dashParts.all { part -> part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) }) {
            val bytes = ByteArray(4)
            for (i in 0 until 4) {
                val octet = dashParts[i].toIntOrNull() ?: return null
                if (octet !in 0..255) return null
                bytes[i] = octet.toByte()
            }
            return bytes
        }
        if ('-' in prefix) {
            val v6Candidate = prefix.replace('-', ':')
            DialbirdIpUtils.parseIpv6Literal(v6Candidate)?.let { return it }
        }
        return null
    }

    /**
     * DNS-rebinding-safe `*.plex.direct` URL rewriter for libmpv/FFmpeg: the pinned URL and its TLS verify host.
     * A public address keeps its name, because an IP literal is sent without a TLS server name and a relay may
     * need it. The playback proxy resolves such a name to the address written in it.
     */
    fun rewritePlexDirectForMpv(url: String): Pair<String, String?> {
        val trimmed = url.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return url to null
        val scheme = trimmed.substring(0, schemeSep)
        if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
            return url to null
        }
        val afterScheme = trimmed.substring(schemeSep + 3)
        val pathIdx = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (pathIdx >= 0) afterScheme.substring(0, pathIdx) else afterScheme
        val tail = if (pathIdx >= 0) afterScheme.substring(pathIdx) else ""
        if (authority.isEmpty() || '@' in authority) return url to null

        val host: String
        val portSuffix: String
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 1) return url to null
            host = authority.substring(1, close)
            portSuffix = authority.substring(close + 1)
        } else {
            val colon = authority.lastIndexOf(':')
            if (colon > 0 && authority.indexOf(':') == colon) {
                host = authority.substring(0, colon)
                portSuffix = authority.substring(colon)
            } else {
                host = authority
                portSuffix = ""
            }
        }

        if (!isPlexDirectPrivateHost(host)) return url to null
        val ipBytes = parsePlexDirectIpBytes(host) ?: return url to null
        val ipLiteral = formatIpBytesLiteral(ipBytes) ?: return url to null
        val rewritten = "$scheme://$ipLiteral$portSuffix$tail"
        val verifyHost = if (scheme.equals("https", ignoreCase = true)) host.trimEnd('.') else null
        return rewritten to verifyHost
    }

    fun formatIpBytesLiteral(bytes: ByteArray): String? = when (bytes.size) {
        4 -> "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
        16 -> {
            val groups = (0 until 16 step 2).joinToString(":") { idx ->
                val v = ((bytes[idx].toInt() and 0xFF) shl 8) or (bytes[idx + 1].toInt() and 0xFF)
                v.toString(16)
            }
            "[$groups]"
        }
        else -> null
    }

    /**
     * Returns `true` when [rawHost] is a `*.plex.direct` hostname encoding a private RFC1918,
     * ULA, or Tailscale CGNAT (`100.64.0.0/10`) address (and NOT a special/blocked address).
     */
    fun isPlexDirectPrivateHost(rawHost: String): Boolean {
        val bytes = parsePlexDirectIpBytes(rawHost) ?: return false
        return !DialbirdIpUtils.isBlockedSpecialAddressBytes(bytes) &&
            DialbirdIpUtils.isPrivateLanAddressBytes(bytes)
    }
}
