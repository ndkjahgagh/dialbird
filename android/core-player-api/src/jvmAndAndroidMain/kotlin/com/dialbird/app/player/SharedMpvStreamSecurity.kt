package com.dialbird.app.player

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale

/**
 * Shared JVM/Android `libmpv` playback URL security, scheme allowlist, FFmpeg `protocol_whitelist`
 * / `lavf` option hardening, TLS CA bundle requirements, strict percent decoding, ClearKey option
 * formatting, and mpv HTTP/TLS log diagnostics.
 *
 * Enforces a single canonical remote scheme allowlist across Android and Desktop (including
 * `rtsps` and `rtmps` with TLS verification and CA bundle enforcement).
 */
object SharedMpvStreamSecurity {
    const val MPV_LOG_LEVEL_WARN: Int = 30
    private const val PLEX_SMB_SCHEME = "plexsmb"

    /**
     * Canonical allowlist of remote stream schemes permitted for `libmpv` playback on both
     * Android and Desktop. Local schemes (`file`, `content`, native paths, UNC) require
     * platform-verified local file checks before acceptance.
     */
    val ALLOWED_REMOTE_PLAYBACK_SCHEMES: Set<String> = setOf(
        "http",
        "https",
        "smb",
        "plexsmb",
        "udp",
        "rtp",
        "rtsp",
        "rtsps",
        "rtmp",
        "rtmps",
        "srt",
    )

    val LOCAL_PLAYBACK_SCHEMES: Set<String> = setOf(
        "content",
        "file",
    )

    val HTTP_SCHEMES: Set<String> = setOf("http", "https")

    val NATIVE_NETWORK_SCHEMES: Set<String> =
        ALLOWED_REMOTE_PLAYBACK_SCHEMES - setOf("http", "https", "smb", "plexsmb")

    val NATIVE_NON_TLS_PINNABLE_SCHEMES: Set<String> = setOf("rtsp", "rtmp", "srt", "udp", "rtp")
    val NATIVE_TLS_SCHEMES: Set<String> = setOf("rtsps", "rtmps")
    val NATIVE_REDIRECT_CAPABLE_SCHEMES: Set<String> = setOf("rtsp", "rtsps", "rtmp", "rtmps")
    val MULTICAST_CAPABLE_SCHEMES: Set<String> = setOf("udp", "rtp")

    val SENSITIVE_AUTH_HEADER_NAMES: Set<String> = setOf(
        "authorization",
        "proxy-authorization",
        "x-plex-token",
        "x-emby-token",
        "x-emby-authorization",
        "x-mediabrowser-token",
        "cookie",
        "x-api-key",
        "api-key",
        "x-auth-token",
        "x-access-token",
    )

    /**
     * FFmpeg protocols an HTTP(S) stream's demuxer may open directly (HLS/DASH playlists,
     * AES-128 `crypto`, inline `data:` URIs — never `file`, `smb`, or `ftp`).
     */
    val HTTP_DEMUXER_PROTOCOLS: List<String> = listOf("http", "https", "tls", "tcp", "crypto", "data")
    val PROXIED_HTTP_PROTOCOLS: List<String> = listOf("http", "tcp", "crypto", "data")
    val LOCAL_FILE_PROTOCOLS: List<String> = listOf("file", "crypto", "data")
    val LOCAL_ONLY_PROTOCOLS: Set<String> = setOf("file", "concat", "concatf", "subfile", "pipe", "fd")

    val NATIVE_SCHEME_PROTOCOLS: Map<String, List<String>> = mapOf(
        "udp" to listOf("udp"),
        "rtp" to listOf("rtp", "udp"),
        "rtsp" to listOf("rtsp", "rtp", "udp", "tcp"),
        "rtsps" to listOf("rtsps", "rtsp", "rtp", "srtp", "udp", "tcp", "tls"),
        "rtmp" to listOf("rtmp", "tcp"),
        "rtmps" to listOf("rtmps", "rtmp", "tls", "tcp"),
        "srt" to listOf("srt"),
        "smb" to listOf("smb"),
    )

    private val SCHEME_PREFIX_RE = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
    private val HEX_128_BIT_KEY_RE = Regex("^[0-9a-fA-F]{32}$")

    private val MPV_HTTP_STATUS_PATTERNS = listOf(
        Regex("""\bHTTP\s+error\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
        Regex("""\bServer\s+returned\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
        Regex("""\bHTTP/\d(?:\.\d)?\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
        Regex("""\bhttp[_ ]?(?:status|code)\s*[:= ]\s*(\d{3})\b""", RegexOption.IGNORE_CASE),
    )

    private val TLS_ERROR_MARKERS = listOf(
        "mbedtls",
        "tls:",
        "tls_",
        "certificate verify failed",
        "self signed certificate",
        "self-signed certificate",
        "unable to get local issuer certificate",
        "bad certificate",
        "certificate has expired",
        "hostname mismatch",
        "tls handshake",
        "ssl handshake",
        "x509",
    )

    data class ParsedNetworkAuthority(
        val scheme: String,
        val userInfoPrefix: String,
        val host: String,
        val portText: String,
        val tail: String,
    )

    fun hasControlChars(raw: String): Boolean =
        raw.any { it.code < 0x20 || it == '\u007F' }

    fun extractScheme(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return null
        return trimmed.substring(0, schemeSep).lowercase(Locale.ROOT)
    }

    fun extractPrefixScheme(rawUrl: String): String? =
        SCHEME_PREFIX_RE.find(rawUrl.trim())?.groupValues?.get(1)?.lowercase(Locale.ROOT)

    fun isHttpsUrl(rawUrl: String): Boolean =
        extractScheme(rawUrl) == "https"

    fun isHttpOrHttpsUrl(rawUrl: String): Boolean =
        extractScheme(rawUrl) in HTTP_SCHEMES

    fun isPlexSmbUri(uriString: String?): Boolean =
        uriString != null && uriString.trimStart().startsWith("$PLEX_SMB_SCHEME://", ignoreCase = true)

    fun isLocalFileOrContentUrl(rawUrl: String): Boolean =
        extractScheme(rawUrl) in LOCAL_PLAYBACK_SCHEMES

    fun isAllowedRemotePlaybackUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim() ?: return false
        if (trimmed.isEmpty() || hasControlChars(trimmed)) return false
        val scheme = extractScheme(trimmed) ?: return false
        return scheme in ALLOWED_REMOTE_PLAYBACK_SCHEMES
    }

    /**
     * Returns `true` whenever `libmpv`/FFmpeg itself performs TLS and therefore requires an exported
     * PEM CA bundle (`tls-ca-file`):
     * - `rtsps://` and `rtmps://` ALWAYS connect directly via `libmpv`/FFmpeg TLS -> `true`.
     * - `https://` -> `true` when loaded directly (`!usingHttpProxy`), `false` when proxied.
     */
    fun requiresMpvTlsCaBundle(loadTargetUrl: String, usingHttpProxy: Boolean): Boolean {
        val scheme = extractPrefixScheme(loadTargetUrl) ?: return false
        return when (scheme) {
            "rtsps", "rtmps" -> true
            "https" -> !usingHttpProxy
            else -> false
        }
    }

    fun hasSensitiveAuthHeaders(headers: Map<String, String>): Boolean =
        headers.entries.any { (key, value) ->
            value.isNotBlank() && key.trim().lowercase(Locale.ROOT) in SENSITIVE_AUTH_HEADER_NAMES
        }

    fun extractSmbFallbackHeader(headers: Map<String, String>): String? =
        headers.entries.firstOrNull {
            it.key.equals(PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true)
        }?.value?.trim()?.takeIf { it.isNotEmpty() }

    fun stripSmbFallbackHeader(headers: Map<String, String>): Map<String, String> =
        if (headers.keys.any { it.equals(PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) }) {
            headers.filterKeys { !it.equals(PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) }
        } else {
            headers
        }

    /**
     * Parses `scheme://[userinfo@]host[:port][/path?query#frag]` for native network URLs,
     * rejecting control characters, backslashes, malformed IPv6 brackets, or out-of-range ports.
     */
    fun parseNetworkAuthority(rawUrl: String, rejectBackslash: Boolean = true): ParsedNetworkAuthority? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || hasControlChars(trimmed) || (rejectBackslash && '\\' in trimmed)) return null
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = trimmed.substring(0, schemeSep).lowercase(Locale.ROOT)
        val afterScheme = trimmed.substring(schemeSep + 3)
        val tailStart = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val rawAuthority = if (tailStart >= 0) afterScheme.substring(0, tailStart) else afterScheme
        val tail = if (tailStart >= 0) afterScheme.substring(tailStart) else ""

        val atIdx = rawAuthority.lastIndexOf('@')
        val userInfoPrefix = if (atIdx >= 0) rawAuthority.substring(0, atIdx + 1) else ""
        val hostPort = if (atIdx >= 0) rawAuthority.substring(atIdx + 1) else rawAuthority
        val host: String
        val portText: String
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close <= 1) return null
            host = hostPort.substring(1, close)
            val rest = hostPort.substring(close + 1)
            if (rest.isNotEmpty() && !rest.startsWith(":")) return null
            portText = rest.removePrefix(":")
        } else {
            if (hostPort.count { it == ':' } > 1) return null
            host = hostPort.substringBefore(':')
            portText = hostPort.substringAfter(':', "")
        }
        if (host.isBlank()) return null
        if (portText.isNotEmpty() && (portText.length > 5 || !portText.all { it in '0'..'9' } || portText.toInt() !in 1..65535)) {
            return null
        }
        return ParsedNetworkAuthority(
            scheme = scheme,
            userInfoPrefix = userInfoPrefix,
            host = host,
            portText = portText,
            tail = tail,
        )
    }

    /**
     * Strictly decodes percent-encoded UTF-8 sequences, returning `null` on truncated/invalid hex
     * escapes or malformed UTF-8 byte sequences.
     */
    fun decodePercentEncodedUtf8(raw: String): String? {
        if ('%' !in raw) return raw
        val bytes = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= raw.length) return null
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                bytes.write((hi shl 4) or lo)
                i += 3
            } else {
                val end = raw.indexOf('%', startIndex = i).let { if (it < 0) raw.length else it }
                val chunk = raw.substring(i, end).toByteArray(Charsets.UTF_8)
                bytes.write(chunk, 0, chunk.size)
                i = end
            }
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return runCatching {
            decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        }.getOrNull()
    }

    /** Returns `true` iff [targetFile]'s canonical path is equal to or nested under one of [allowedRoots]. */
    fun isWithinAllowedRoots(targetFile: File, allowedRoots: List<File>): Boolean {
        val targetCanon = runCatching { targetFile.canonicalFile }.getOrNull() ?: return false
        val targetPath = targetCanon.path
        return allowedRoots.any { root ->
            val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
            val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separatorChar
            targetPath == rootCanon.path || targetPath.startsWith(rootPrefix)
        }
    }

    fun extractSmbAuthorityHost(authority: String): String? {
        val trimmed = authority.trim()
        if (trimmed.isEmpty() || '@' in trimmed) return null
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            if (close <= 1) return null
            return trimmed.substring(1, close).trim().takeIf { it.isNotEmpty() }
        }
        val colon = trimmed.indexOf(':')
        return (if (colon >= 0) trimmed.substring(0, colon) else trimmed).trim().takeIf { it.isNotEmpty() }
    }

    fun parseUncHostAndShare(uncPath: String): Pair<String, String>? {
        if (!uncPath.startsWith("\\\\")) return null
        val body = uncPath.substring(2)
        if (body.isEmpty() || '@' in body) return null
        val parts = body.split('\\', '/')
        if (parts.size < 3) return null
        val host = parts[0].trim()
        val share = parts[1].trim()
        if (host.isEmpty() || share.isEmpty()) return null
        if (parts.drop(2).all { it.isBlank() }) return null
        if (parts.any { it == ".." }) return null
        return host to share
    }

    fun ffmpegProtocolWhitelist(loadUrl: String, isVerifiedLocalFile: Boolean): List<String> {
        if (isVerifiedLocalFile) return LOCAL_FILE_PROTOCOLS
        val scheme = extractPrefixScheme(loadUrl)
        return when (scheme) {
            "http" -> PROXIED_HTTP_PROTOCOLS
            "https" -> listOf("https", "tls") + PROXIED_HTTP_PROTOCOLS
            null -> emptyList()
            else -> NATIVE_SCHEME_PROTOCOLS[scheme] ?: listOf(scheme).filter { it !in LOCAL_ONLY_PROTOCOLS }
        }
    }

    fun ffmpegStreamProtocolWhitelist(demuxerWhitelist: List<String>): List<String> =
        (demuxerWhitelist + listOf("http", "tcp")).distinct()

    /**
     * `protocol_whitelist=[a,b]`: mpv key/value lists split on `,`, so a value containing commas
     * must be `[...]`-quoted or mpv rejects or splits the option.
     */
    fun protocolWhitelistLavfOption(protocols: List<String>): String =
        "protocol_whitelist=[${protocols.joinToString(",")}]"

    fun joinLavfOptions(vararg parts: String): String =
        parts.filter { it.isNotBlank() }.joinToString(",")

    /**
     * Builds per-open `demuxer-lavf-o`: pairs the target `protocol_whitelist` with optional
     * `enable_drefs=0`, disables FFmpeg redirects on native redirect-capable schemes (`rtsp`,
     * `rtsps`, `rtmp`, `rtmps`), and appends any ClearKey CENC or extra lavf options.
     */
    fun buildRuntimeDemuxerLavfOptions(
        effectiveLoadUrl: String,
        isVerifiedLocalFile: Boolean,
        includeDisableDrefs: Boolean = true,
        drmDemuxerLavfOpts: String = "",
    ): String {
        val whitelist = ffmpegProtocolWhitelist(effectiveLoadUrl, isVerifiedLocalFile)
        val scheme = if (isVerifiedLocalFile) null else extractPrefixScheme(effectiveLoadUrl)
        val redirectGuard = if (scheme in NATIVE_REDIRECT_CAPABLE_SCHEMES) "follow_redirects=0" else ""
        return joinLavfOptions(
            protocolWhitelistLavfOption(whitelist),
            if (includeDisableDrefs) "enable_drefs=0" else "",
            redirectGuard,
            drmDemuxerLavfOpts,
        )
    }

    /**
     * Builds per-open `stream-lavf-o`: stream-level `protocol_whitelist` plus `follow_redirects=0`
     * on native redirect-capable schemes (`rtsp`, `rtsps`, `rtmp`, `rtmps`).
     */
    fun buildRuntimeStreamLavfOptions(
        effectiveLoadUrl: String,
        isVerifiedLocalFile: Boolean,
    ): String {
        val demuxerWhitelist = ffmpegProtocolWhitelist(effectiveLoadUrl, isVerifiedLocalFile)
        val streamWhitelist = ffmpegStreamProtocolWhitelist(demuxerWhitelist)
        val scheme = if (isVerifiedLocalFile) null else extractPrefixScheme(effectiveLoadUrl)
        val redirectGuard = if (scheme in NATIVE_REDIRECT_CAPABLE_SCHEMES) "follow_redirects=0" else ""
        return joinLavfOptions(
            protocolWhitelistLavfOption(streamWhitelist),
            redirectGuard,
        )
    }

    /**
     * Builds core startup security-hardening `libmpv` options shared across Android and Desktop:
     * `tls-verify=yes`, `load-unsafe-playlists=no`, `ordered-chapters=no`,
     * `input-default-bindings=no`, `ytdl=no`, plus optional default lavf whitelists and `tls-ca-file`.
     */
    fun buildBaseMpvSecurityOptions(
        caBundlePath: String? = null,
        includeDefaultLavfWhitelists: Boolean = false,
        includeOrderedChapters: Boolean = true,
    ): LinkedHashMap<String, String> {
        val opts = LinkedHashMap<String, String>(8)
        opts["tls-verify"] = "yes"
        opts["load-unsafe-playlists"] = "no"
        if (includeOrderedChapters) {
            opts["ordered-chapters"] = "no"
        }
        opts["input-default-bindings"] = "no"
        opts["ytdl"] = "no"
        if (includeDefaultLavfWhitelists) {
            val defaultWhitelist = protocolWhitelistLavfOption(PROXIED_HTTP_PROTOCOLS)
            opts["stream-lavf-o"] = defaultWhitelist
            opts["demuxer-lavf-o"] = defaultWhitelist
        }
        if (!caBundlePath.isNullOrBlank()) {
            opts["tls-ca-file"] = SharedMpvOptions.sanitizeMpvOptionValue(caBundlePath)
        }
        return opts
    }

    fun normalizeClearKeyHex(raw: String): String? {
        val trimmed = raw.trim()
        val dehyphenated = trimmed.replace("-", "")
        if (HEX_128_BIT_KEY_RE.matches(dehyphenated)) return dehyphenated.lowercase(Locale.ROOT)
        val b64 = trimmed.replace('-', '+').replace('_', '/').trimEnd('=')
        if (b64.isEmpty() || b64.length > 24) return null
        val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
        val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
        if (bytes.size != 16) return null
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun buildClearKeyDemuxerLavfOptions(kidKeyHexPairs: List<Pair<String, String>>): String {
        require(kidKeyHexPairs.isNotEmpty())
        val firstKey = kidKeyHexPairs.first().second
        val opts = mutableListOf("decryption_key=$firstKey", "cenc_decryption_key=$firstKey")
        if (kidKeyHexPairs.size > 1) {
            opts += "decryption_keys=" + kidKeyHexPairs.joinToString(":") { (kid, key) -> "$kid=$key" }
        }
        return opts.joinToString(",")
    }

    /** Extracts an HTTP 4xx/5xx error status code from libmpv / FFmpeg log text. */
    fun parseHttpStatusFromMpvLog(text: String): Int? {
        for (pattern in MPV_HTTP_STATUS_PATTERNS) {
            val code = pattern.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (code != null && code in 400..599) return code
        }
        return null
    }

    /** Extracts a sanitized TLS/mbedtls diagnostic summary from a libmpv log line. */
    fun parseTlsErrorFromMpvLog(
        prefix: String,
        level: Int,
        text: String,
        warnLogLevel: Int = MPV_LOG_LEVEL_WARN,
    ): String? {
        val lowerPrefix = prefix.lowercase(Locale.US)
        val lowerText = text.lowercase(Locale.US)
        val isRelevantPrefix = lowerPrefix == "tls" ||
            lowerPrefix == "mbedtls" ||
            lowerPrefix.startsWith("ffmpeg") ||
            lowerPrefix == "stream"
        if (!isRelevantPrefix && level > warnLogLevel) {
            return null
        }
        val matched = TLS_ERROR_MARKERS.any { marker -> marker in lowerText }
        if (!matched) return null
        val sanitized = text.replace("\r", " ")
            .replace("\n", " ")
            .replace("\u0000", "")
            .trim()
            .take(160)
        return sanitized.ifEmpty { "TLS/mbedtls handshake error" }
    }
}
