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
        "metadata",
        "metadata.google.internal",
        "169.254.169.254",
        "100.100.100.200",
    )

    fun parseHostAndPort(rawHost: String, defaultPort: Int = DEFAULT_SMB_PORT): Pair<String, Int>? {
        var trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 } ||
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
        if (zoneIdx >= 0) trimmed = trimmed.substring(0, zoneIdx)
        while (trimmed.endsWith('.')) trimmed = trimmed.dropLast(1)
        val normalized = trimmed.lowercase()
        if (normalized.isEmpty()) return null
        return normalized to port
    }

    /**
     * Syntactic private-LAN host check (for IP literals, `.local`, and single-label LAN hostnames).
     * Hosts with DNS resolution additionally check resolved IPs in JVM/Android SMB storage.
     */
    fun isAllowedLanHostString(host: String): Boolean {
        val (normalized, _) = parseHostAndPort(host) ?: return false
        if (normalized in BLOCKED_HOSTNAMES) return false

        DialbirdIpUtils.parseFlexibleIpv4Literal(normalized)?.let { bytes ->
            return DialbirdIpUtils.isAllowedLanAddressBytes(bytes)
        }
        if (':' in normalized) {
            val bytes = DialbirdIpUtils.parseIpv6Literal(normalized) ?: return false
            return DialbirdIpUtils.isAllowedLanAddressBytes(bytes)
        }
        if (!HOSTNAME_RE.matches(normalized)) return false
        val isLocalMdns = normalized.endsWith(".local") && normalized.length > ".local".length
        val isSingleLabelLan = '.' !in normalized && normalized.any { it in 'a'..'z' }
        return isLocalMdns || isSingleLabelLan
    }

    fun isSafeHostString(rawHost: String): Boolean {
        var host = rawHost.trim().lowercase()
        while (host.endsWith('.')) host = host.dropLast(1)
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty() || host in BLOCKED_HOSTNAMES) return false
        DialbirdIpUtils.parseFlexibleIpv4Literal(host)?.let { bytes ->
            return !DialbirdIpUtils.isBlockedSpecialAddressBytes(bytes)
        }
        if (':' in host) {
            val bytes = DialbirdIpUtils.parseIpv6Literal(host) ?: return false
            return !DialbirdIpUtils.isBlockedSpecialAddressBytes(bytes)
        }
        return true
    }

    fun hdhomerunParseAuthority(raw: String): Pair<String, Int?>? {
        var cleaned = raw.trim()
        if (cleaned.isEmpty()) return null
        cleaned = cleaned.replaceFirst(SCHEME_PREFIX_RE, "")
        cleaned = cleaned.substringBefore('/').substringBefore('?').substringBefore('#').trim()
        if (cleaned.isEmpty() || '@' in cleaned || '\\' in cleaned || cleaned.any(Char::isWhitespace)) return null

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
}
