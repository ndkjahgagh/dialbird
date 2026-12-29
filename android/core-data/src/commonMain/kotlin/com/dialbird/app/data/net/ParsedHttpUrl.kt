package com.dialbird.app.data.net

import io.ktor.http.decodeURLPart
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLPath
import io.ktor.http.encodeURLPathPart

/**
 * Pure KMP HTTP/HTTPS URL wrapper backed by Ktor [Url] with OkHttp-aligned semantics:
 * - Only `http` / `https` schemes allowed
 * - Host never retains outer IPv6 `[...]` brackets in [host]
 * - [port] defaults to 80 / 443
 * - Query keys/values and path segments preserve OkHttp-compatible decoding & builders.
 */
class ParsedHttpUrl private constructor(
    val scheme: String,
    val host: String,
    val port: Int,
    val encodedUsername: String,
    val encodedPassword: String,
    val encodedPath: String,
    val pathSegments: List<String>,
    val encodedPathSegments: List<String>,
    val encodedQuery: String?,
    private val queryEntries: List<Pair<String, String?>>,
    val fragment: String?,
    val encodedFragment: String?,
    private val renderedString: String,
) {
    val isHttps: Boolean get() = scheme == "https"
    val username: String get() = safeDecodeUrlPart(encodedUsername)
    val password: String get() = safeDecodeUrlPart(encodedPassword)
    val querySize: Int get() = queryEntries.size
    val queryParameterNames: Set<String>
        get() = queryEntries.mapTo(LinkedHashSet()) { it.first }

    fun queryParameterName(index: Int): String = queryEntries[index].first
    fun queryParameterValue(index: Int): String? = queryEntries[index].second
    fun queryParameterValues(name: String): List<String?> =
        queryEntries.filter { it.first == name }.map { it.second }

    fun queryParameter(name: String): String? =
        queryEntries.firstOrNull { it.first == name }?.second

    fun newBuilder(): Builder = Builder(
        scheme = scheme,
        encodedUsername = encodedUsername,
        encodedPassword = encodedPassword,
        host = host,
        port = port,
        encodedPathSegments = encodedPathSegments.toMutableList(),
        queryEntries = queryEntries.toMutableList(),
        rawEncodedQuery = encodedQuery,
        encodedFragment = encodedFragment,
    )

    fun resolve(relative: String): ParsedHttpUrl? {
        val trimmed = relative.trim()
        if (trimmed.isEmpty()) return this
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return parseOrNull(trimmed)
        }
        if (URI_SCHEME_RE.containsMatchIn(trimmed)) {
            return null
        }
        if (trimmed.startsWith("//")) {
            return parseOrNull("$scheme:$trimmed")
        }
        if (trimmed.startsWith("?")) {
            val baseNoQ = renderedString.substringBefore('?').substringBefore('#')
            return parseOrNull("$baseNoQ$trimmed")
        }
        if (trimmed.startsWith("#")) {
            val baseNoFrag = renderedString.substringBefore('#')
            return parseOrNull("$baseNoFrag$trimmed")
        }
        val authorityPrefix = buildString {
            append(scheme).append("://")
            if (encodedUsername.isNotEmpty() || encodedPassword.isNotEmpty()) {
                append(encodedUsername)
                if (encodedPassword.isNotEmpty()) append(':').append(encodedPassword)
                append('@')
            }
            if (':' in host) append('[').append(host).append(']') else append(host)
            if (port != defaultPortFor(scheme)) append(':').append(port)
        }
        val cleanRel = trimmed.substringBefore('#')
        val fragSuffix = if ('#' in trimmed) "#" + trimmed.substringAfter('#') else ""
        if (cleanRel.startsWith("/")) {
            return parseOrNull("$authorityPrefix$cleanRel$fragSuffix")
        }
        val currentDir = encodedPath.let { p ->
            val slash = p.lastIndexOf('/')
            if (slash >= 0) p.substring(0, slash + 1) else "/"
        }
        return parseOrNull("$authorityPrefix$currentDir$cleanRel$fragSuffix")
    }

    override fun toString(): String = renderedString
    override fun equals(other: Any?): Boolean = other is ParsedHttpUrl && other.renderedString == renderedString
    override fun hashCode(): Int = renderedString.hashCode()

    class Builder internal constructor(
        private var scheme: String = "http",
        private var encodedUsername: String = "",
        private var encodedPassword: String = "",
        private var host: String = "",
        private var port: Int = 80,
        private val encodedPathSegments: MutableList<String> = mutableListOf(""),
        private val queryEntries: MutableList<Pair<String, String?>> = mutableListOf(),
        private var rawEncodedQuery: String? = null,
        private var encodedFragment: String? = null,
    ) {
        fun scheme(s: String): Builder = apply {
            val low = s.trim().lowercase()
            require(low == "http" || low == "https") { "unexpected scheme: $s" }
            if (port == defaultPortFor(scheme)) {
                port = defaultPortFor(low)
            }
            scheme = low
        }

        fun host(h: String): Builder = apply {
            var clean = h.trim()
            if (clean.startsWith("[") && clean.endsWith("]") && clean.length >= 2) {
                clean = clean.substring(1, clean.length - 1)
            }
            require(clean.isNotEmpty()) { "empty host" }
            val canonicalV6 = DialbirdIpUtils.parseIpv6Literal(clean)?.let(DialbirdIpUtils::canonicalizeIpv6Bytes)
            require(canonicalV6 != null || (
                '%' !in clean &&
                    ':' !in clean &&
                    '/' !in clean &&
                    '?' !in clean &&
                    '#' !in clean &&
                    '@' !in clean &&
                    '\\' !in clean &&
                    clean.none { it.isWhitespace() || it.code < 0x20 || it.code > 0x7E }
                )) { "invalid host" }
            host = canonicalV6 ?: canonicalizeHostLiteral(clean.lowercase())
        }

        fun port(p: Int): Builder = apply {
            require(p in 1..65535) { "unexpected port: $p" }
            port = p
        }

        fun query(raw: String?): Builder = apply {
            val normalized = raw?.let { q ->
                require(q.none { it.code < 0x20 || it.code == 0x7F }) { "unexpected control char in query" }
                if (' ' in q) q.replace(" ", "%20") else q
            }
            rawEncodedQuery = normalized
            queryEntries.clear()
            if (!normalized.isNullOrEmpty()) {
                queryEntries.addAll(parseQueryEntries(normalized))
            }
        }

        fun encodedQuery(raw: String?): Builder = query(raw)

        fun fragment(raw: String?): Builder = apply {
            encodedFragment = raw?.encodeURLPathPart()
        }

        fun username(raw: String): Builder = apply {
            encodedUsername = encodeOkHttpUserInfo(raw)
        }

        fun password(raw: String): Builder = apply {
            encodedPassword = encodeOkHttpUserInfo(raw)
        }

        fun addPathSegment(segment: String): Builder = apply {
            pushPathSegment(segment, alreadyEncoded = false)
        }

        fun addPathSegments(pathSegments: String): Builder = apply {
            var offset = 0
            do {
                val segmentEnd = pathSegments.indexOfAny(charArrayOf('/', '\\'), offset).let {
                    if (it < 0) pathSegments.length else it
                }
                val seg = pathSegments.substring(offset, segmentEnd)
                pushPathSegment(seg, alreadyEncoded = false)
                offset = segmentEnd + 1
            } while (offset <= pathSegments.length)
        }

        private fun pushPathSegment(segment: String, alreadyEncoded: Boolean) {
            val isDot = segment == "." || (alreadyEncoded && isDotSegment(segment))
            if (isDot) return
            val isDotDot = segment == ".." || (alreadyEncoded && isDotDotSegment(segment))
            if (isDotDot) {
                popPathSegment()
                return
            }
            val enc = if (alreadyEncoded) segment else encodeOkHttpPathSegment(segment)
            if (encodedPathSegments.isNotEmpty() && encodedPathSegments[encodedPathSegments.lastIndex].isEmpty()) {
                encodedPathSegments[encodedPathSegments.lastIndex] = enc
            } else {
                encodedPathSegments.add(enc)
            }
        }

        private fun popPathSegment() {
            if (encodedPathSegments.isEmpty()) {
                encodedPathSegments.add("")
                return
            }
            val removed = encodedPathSegments.removeAt(encodedPathSegments.lastIndex)
            if (removed.isEmpty() && encodedPathSegments.isNotEmpty()) {
                encodedPathSegments[encodedPathSegments.lastIndex] = ""
            } else {
                encodedPathSegments.add("")
            }
        }

        fun setEncodedPathSegment(index: Int, encodedSegment: String): Builder = apply {
            encodedPathSegments[index] = encodedSegment
        }

        fun encodedPath(raw: String): Builder = apply {
            require(raw.startsWith("/")) { "unexpected encodedPath: $raw" }
            require(raw.none { it.code < 0x20 || it.code == 0x7F }) { "unexpected control char in encodedPath" }
            require('\\' !in raw && '?' !in raw && '#' !in raw) { "unexpected delimiter in encodedPath" }
            require(!hasMalformedPercentEscape(raw)) { "malformed percent-escape in encodedPath" }
            encodedPathSegments.clear()
            encodedPathSegments.addAll(normalizeEncodedPathSegments(raw))
        }

        fun addQueryParameter(name: String, value: String?): Builder = apply {
            queryEntries.add(name to value)
            rawEncodedQuery = serializeQueryEntries(queryEntries)
        }

        fun removeAllQueryParameters(name: String): Builder = apply {
            if (queryEntries.removeAll { it.first == name }) {
                rawEncodedQuery = if (queryEntries.isEmpty()) null else serializeQueryEntries(queryEntries)
            }
        }

        fun build(): ParsedHttpUrl {
            val effectiveSegs = if (encodedPathSegments.isEmpty()) mutableListOf("") else encodedPathSegments
            val encPath = "/" + effectiveSegs.joinToString("/")
            val decSegs = effectiveSegs.map(::safeDecodeUrlPart)
            val queryStr = rawEncodedQuery
            val rendered = buildString {
                append(scheme).append("://")
                if (encodedUsername.isNotEmpty() || encodedPassword.isNotEmpty()) {
                    append(encodedUsername)
                    if (encodedPassword.isNotEmpty()) append(':').append(encodedPassword)
                    append('@')
                }
                if (':' in host) append('[').append(host).append(']') else append(host)
                if (port != defaultPortFor(scheme)) append(':').append(port)
                append(encPath)
                if (queryStr != null) append('?').append(queryStr)
                if (encodedFragment != null) append('#').append(encodedFragment)
            }
            return ParsedHttpUrl(
                scheme = scheme,
                host = host,
                port = port,
                encodedUsername = encodedUsername,
                encodedPassword = encodedPassword,
                encodedPath = encPath,
                pathSegments = decSegs,
                encodedPathSegments = effectiveSegs.toList(),
                encodedQuery = queryStr,
                queryEntries = queryEntries.toList(),
                fragment = encodedFragment?.let(::safeDecodeUrlPart),
                encodedFragment = encodedFragment,
                renderedString = rendered,
            )
        }
    }

    companion object {
        private val URI_SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        private const val PARSED_USERINFO_DISALLOWED = " \"<>@[]^`{}|/\\?#:"

        private fun isHexChar(c: Char): Boolean =
            c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private fun hasMalformedPercentEscape(raw: String): Boolean {
            var i = 0
            while (i < raw.length) {
                if (raw[i] == '%') {
                    if (i + 2 >= raw.length || !isHexChar(raw[i + 1]) || !isHexChar(raw[i + 2])) {
                        return true
                    }
                    i += 3
                } else {
                    i++
                }
            }
            return false
        }

        private fun isDotSegment(seg: String): Boolean =
            seg == "." || seg.equals("%2e", ignoreCase = true)

        private fun isDotDotSegment(seg: String): Boolean =
            seg == ".." ||
                seg.equals("%2e.", ignoreCase = true) ||
                seg.equals(".%2e", ignoreCase = true) ||
                seg.equals("%2e%2e", ignoreCase = true)

        private fun normalizeEncodedPathSegments(rawPath: String): List<String> {
            val pathPart = rawPath.removePrefix("/")
            if (pathPart.isEmpty()) return listOf("")
            val resolvedSegs = mutableListOf<String>()
            val rawSegs = pathPart.split('/')
            for ((idx, s) in rawSegs.withIndex()) {
                val isLast = idx == rawSegs.lastIndex
                when {
                    isDotSegment(s) -> {
                        if (isLast) resolvedSegs.add("")
                    }
                    isDotDotSegment(s) -> {
                        if (resolvedSegs.isNotEmpty()) resolvedSegs.removeAt(resolvedSegs.lastIndex)
                        if (isLast) resolvedSegs.add("")
                    }
                    else -> resolvedSegs.add(s)
                }
            }
            if (resolvedSegs.isEmpty()) resolvedSegs.add("")
            return resolvedSegs.map { seg ->
                if (seg.any { it.code < 0x20 || it == ' ' }) {
                    seg.encodeURLPath(encodeSlash = true, encodeEncoded = false)
                } else {
                    seg
                }
            }
        }

        private fun canonicalizeHostLiteral(lowerHost: String): String {
            val v4Candidate = if (lowerHost.endsWith('.') && !lowerHost.endsWith("..")) {
                lowerHost.dropLast(1)
            } else {
                lowerHost
            }
            val v4Bytes = DialbirdIpUtils.parseFlexibleIpv4Literal(v4Candidate)
            return if (v4Bytes != null) DialbirdIpUtils.canonicalizeIpv4Bytes(v4Bytes) else lowerHost
        }

        private fun encodeParsedUserInfoPart(raw: String): String {
            if (raw.isEmpty()) return ""
            val hex = "0123456789ABCDEF"
            val out = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '%' && i + 2 < raw.length && isHexChar(raw[i + 1]) && isHexChar(raw[i + 2])) {
                    out.append(ch).append(raw[i + 1]).append(raw[i + 2])
                    i += 3
                    continue
                }
                val code = ch.code
                val allowed = code in 0x21..0x7E && ch != '%' && ch !in PARSED_USERINFO_DISALLOWED
                if (allowed) {
                    out.append(ch)
                } else {
                    val bytes = ch.toString().encodeToByteArray()
                    for (byte in bytes) {
                        val b = byte.toInt() and 0xFF
                        out.append('%').append(hex[b ushr 4]).append(hex[b and 0x0F])
                    }
                }
                i++
            }
            return out.toString()
        }

        private fun safeDecodeUrlPart(raw: String): String =
            runCatching { raw.decodeURLPart() }.getOrDefault(raw)

        fun defaultPortFor(scheme: String): Int = if (scheme == "https") 443 else 80

        private fun parseQueryEntries(encodedQuery: String): List<Pair<String, String?>> {
            val out = ArrayList<Pair<String, String?>>()
            var pos = 0
            while (pos <= encodedQuery.length) {
                val amp = encodedQuery.indexOf('&', pos).let { if (it < 0) encodedQuery.length else it }
                var eq = pos
                while (eq < amp && encodedQuery[eq] != '=') eq++
                if (eq == amp) {
                    val key = encodedQuery.substring(pos, amp).decodeURLQueryComponent(plusIsSpace = true)
                    out.add(key to null)
                } else {
                    val key = encodedQuery.substring(pos, eq).decodeURLQueryComponent(plusIsSpace = true)
                    val value = encodedQuery.substring(eq + 1, amp).decodeURLQueryComponent(plusIsSpace = true)
                    out.add(key to value)
                }
                if (amp == encodedQuery.length) break
                pos = amp + 1
            }
            return out
        }

        private fun encodePercentAsciiExcluding(raw: String, disallowed: String): String {
            if (raw.isEmpty()) return ""
            val bytes = raw.encodeToByteArray()
            val hex = "0123456789ABCDEF"
            return buildString(bytes.size) {
                for (byte in bytes) {
                    val b = byte.toInt() and 0xFF
                    val ch = b.toChar()
                    val allowed = b in 0x21..0x7E && ch !in disallowed
                    if (allowed) {
                        append(ch)
                    } else {
                        append('%')
                        append(hex[b ushr 4])
                        append(hex[b and 0x0F])
                    }
                }
            }
        }

        private fun encodeOkHttpPathSegment(raw: String): String =
            encodePercentAsciiExcluding(raw, " \"<>^`{}|/\\?#%")

        private fun encodeOkHttpUserInfo(raw: String): String =
            encodePercentAsciiExcluding(raw, " \"':;<=>@[]^`{}|/\\?#%")

        private fun encodeOkHttpQueryComponent(raw: String): String {
            if (raw.isEmpty()) return ""
            val bytes = raw.encodeToByteArray()
            val hex = "0123456789ABCDEF"
            return buildString(bytes.size) {
                for (byte in bytes) {
                    val b = byte.toInt() and 0xFF
                    val ch = b.toChar()
                    val unreserved = (b in 'a'.code..'z'.code) ||
                        (b in 'A'.code..'Z'.code) ||
                        (b in '0'.code..'9'.code) ||
                        ch == '-' || ch == '.' || ch == '_' || ch == '~'
                    if (unreserved) {
                        append(ch)
                    } else {
                        append('%')
                        append(hex[b ushr 4])
                        append(hex[b and 0x0F])
                    }
                }
            }
        }

        private fun serializeQueryEntries(entries: List<Pair<String, String?>>): String? {
            if (entries.isEmpty()) return null
            return entries.joinToString("&") { (k, v) ->
                val encK = encodeOkHttpQueryComponent(k)
                if (v == null) encK else "$encK=${encodeOkHttpQueryComponent(v)}"
            }
        }

        fun parseOrNull(raw: String): ParsedHttpUrl? =
            runCatching { parseOrNullImpl(raw) }.getOrNull()

        private fun parseOrNullImpl(raw: String): ParsedHttpUrl? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val low = trimmed.lowercase()
            if (!low.startsWith("http://") && !low.startsWith("https://")) return null
            if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
            val beforeQuery = trimmed.substringBefore('?').substringBefore('#')
            if ('\\' in beforeQuery) return null

            val scheme = if (low.startsWith("https://")) "https" else "http"
            val afterScheme = trimmed.substring(scheme.length + 3)
            val pathStart = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
                if (it < 0) afterScheme.length else it
            }
            val authority = afterScheme.substring(0, pathStart)
            if (authority.isEmpty() || authority.any { it.isWhitespace() }) return null

            val atIdx = authority.lastIndexOf('@')
            val userInfo = if (atIdx >= 0) authority.substring(0, atIdx) else ""
            val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
            if (hostPort.isEmpty()) return null

            val (encUser, encPass) = if (userInfo.isNotEmpty()) {
                val colon = userInfo.indexOf(':')
                if (colon >= 0) {
                    encodeParsedUserInfoPart(userInfo.substring(0, colon)) to
                        encodeParsedUserInfoPart(userInfo.substring(colon + 1))
                } else {
                    encodeParsedUserInfoPart(userInfo) to ""
                }
            } else {
                "" to ""
            }

            val hostStr: String
            var port = defaultPortFor(scheme)
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close <= 1) return null
                val inner = hostPort.substring(1, close)
                val v6Bytes = DialbirdIpUtils.parseIpv6Literal(inner) ?: return null
                val rest = hostPort.substring(close + 1)
                if (rest.isNotEmpty()) {
                    if (!rest.startsWith(":")) return null
                    val p = rest.substring(1).toIntOrNull() ?: return null
                    if (p !in 1..65535) return null
                    port = p
                }
                hostStr = DialbirdIpUtils.canonicalizeIpv6Bytes(v6Bytes)
            } else {
                if ('%' in hostPort) return null
                val firstColon = hostPort.indexOf(':')
                val lastColon = hostPort.lastIndexOf(':')
                val rawHostLower = if (firstColon >= 0) {
                    if (firstColon != lastColon || firstColon == 0) return null
                    val p = hostPort.substring(lastColon + 1).toIntOrNull() ?: return null
                    if (p !in 1..65535) return null
                    port = p
                    hostPort.substring(0, lastColon).lowercase()
                } else {
                    hostPort.lowercase()
                }
                if (rawHostLower.isEmpty() || rawHostLower.any { it.isWhitespace() || it == '@' || it == '\\' || it.code < 0x20 || it.code > 0x7E }) {
                    return null
                }
                hostStr = canonicalizeHostLiteral(rawHostLower)
            }
            if (hostStr.isEmpty() || hostStr.any { it.isWhitespace() || it == '@' || it == '\\' || it.code < 0x20 || it.code > 0x7E }) {
                return null
            }

            val rest = afterScheme.substring(pathStart)
            val hashIdx = rest.indexOf('#')
            val beforeHash = if (hashIdx >= 0) rest.substring(0, hashIdx) else rest
            val rawFrag = if (hashIdx >= 0) rest.substring(hashIdx + 1) else null
            val qIdx = beforeHash.indexOf('?')
            val rawPath = if (qIdx >= 0) beforeHash.substring(0, qIdx) else beforeHash
            val rawQuery = if (qIdx >= 0) beforeHash.substring(qIdx + 1) else null

            if (hasMalformedPercentEscape(rawPath)) return null
            if (rawQuery != null && hasMalformedPercentEscape(rawQuery)) return null
            if (rawFrag != null && hasMalformedPercentEscape(rawFrag)) return null

            val normalizedQuery = rawQuery?.let { if (' ' in it) it.replace(" ", "%20") else it }
            val normalizedFrag = rawFrag?.let { if (' ' in it) it.replace(" ", "%20") else it }
            val outSegs = normalizeEncodedPathSegments(rawPath)
            return buildFromSegments(
                scheme = scheme,
                host = hostStr,
                port = port,
                encUser = encUser,
                encPass = encPass,
                encSegs = outSegs,
                rawQuery = normalizedQuery,
                rawFrag = normalizedFrag,
            )
        }

        private fun buildFromSegments(
            scheme: String,
            host: String,
            port: Int,
            encUser: String,
            encPass: String,
            encSegs: List<String>,
            rawQuery: String?,
            rawFrag: String?,
        ): ParsedHttpUrl {
            val safeSegs = if (encSegs.isEmpty()) listOf("") else encSegs
            val encPath = "/" + safeSegs.joinToString("/")
            val decSegs = safeSegs.map(::safeDecodeUrlPart)
            val queryEntries = if (rawQuery != null) parseQueryEntries(rawQuery) else emptyList()
            val rendered = buildString {
                append(scheme).append("://")
                if (encUser.isNotEmpty() || encPass.isNotEmpty()) {
                    append(encUser)
                    if (encPass.isNotEmpty()) append(':').append(encPass)
                    append('@')
                }
                if (':' in host) append('[').append(host).append(']') else append(host)
                if (port != defaultPortFor(scheme)) append(':').append(port)
                append(encPath)
                if (rawQuery != null) append('?').append(rawQuery)
                if (rawFrag != null) append('#').append(rawFrag)
            }
            return ParsedHttpUrl(
                scheme = scheme,
                host = host,
                port = port,
                encodedUsername = encUser,
                encodedPassword = encPass,
                encodedPath = encPath,
                pathSegments = decSegs,
                encodedPathSegments = safeSegs,
                encodedQuery = rawQuery,
                queryEntries = queryEntries,
                fragment = rawFrag?.let(::safeDecodeUrlPart),
                encodedFragment = rawFrag,
                renderedString = rendered,
            )
        }
    }
}

fun String.toParsedHttpUrlOrNull(): ParsedHttpUrl? = ParsedHttpUrl.parseOrNull(this)

fun urlEncodeFormUtf8(raw: String): String {
    if (raw.isEmpty()) return ""
    val bytes = raw.encodeToByteArray()
    val hex = "0123456789ABCDEF"
    return buildString(bytes.size) {
        for (byte in bytes) {
            val b = byte.toInt() and 0xFF
            when {
                b in 'a'.code..'z'.code ||
                    b in 'A'.code..'Z'.code ||
                    b in '0'.code..'9'.code ||
                    b == '.'.code || b == '-'.code || b == '*'.code || b == '_'.code -> append(b.toChar())
                b == ' '.code -> append('+')
                else -> {
                    append('%')
                    append(hex[b ushr 4])
                    append(hex[b and 0x0F])
                }
            }
        }
    }
}

/**
 * RFC 3986 percent-encoder for individual URL path segments (`' '` -> `%20`, `'+'` -> `%2B`,
 * leaving only unreserved `ALPHA / DIGIT / "-" / "." / "_" / "~"` unescaped).
 * Prefer this over [urlEncodeFormUtf8] when interpolating values into URL path segments.
 */
fun urlEncodePathSegmentUtf8(raw: String): String {
    if (raw.isEmpty()) return ""
    val bytes = raw.encodeToByteArray()
    val hex = "0123456789ABCDEF"
    return buildString(bytes.size) {
        for (byte in bytes) {
            val b = byte.toInt() and 0xFF
            val unreserved = (b in 'a'.code..'z'.code) ||
                (b in 'A'.code..'Z'.code) ||
                (b in '0'.code..'9'.code) ||
                b == '-'.code || b == '.'.code || b == '_'.code || b == '~'.code
            if (unreserved) {
                append(b.toChar())
            } else {
                append('%')
                append(hex[b ushr 4])
                append(hex[b and 0x0F])
            }
        }
    }
}
