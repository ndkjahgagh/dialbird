package com.dialbird.app.data.config

/**
 * Classifies a configured M3U playlist location as a local document rather than an HTTP(S) URL.
 *
 * - Android/TV document picker: `content://…` (opened through the platform `ContentResolver`).
 * - Desktop file picker / typed paths: `file:` URIs, Windows drive paths (`C:\…`, `C:/…`), UNC paths
 *   (`\\server\share\…`) and absolute POSIX paths (`/home/…`).
 *
 * Local documents never go to the HTTP client (OkHttp rejects non-http(s) schemes); they are read
 * through a [com.dialbird.app.data.ingest.LocalDocumentOpener] instead.
 */
object LocalPlaylistReference {
    private val WINDOWS_DRIVE_PATH_RE = Regex("""^[A-Za-z]:[\\/].*""")

    fun isContentUri(raw: String): Boolean = raw.trim().startsWith("content://", ignoreCase = true)

    fun isFileReference(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        return t.startsWith("file:", ignoreCase = true) ||
            WINDOWS_DRIVE_PATH_RE.matches(t) ||
            t.startsWith("\\\\") ||
            (t.startsWith("/") && !t.startsWith("//"))
    }

    fun isLocal(raw: String): Boolean = isContentUri(raw) || isFileReference(raw)

    /**
     * True when [raw] names a file on another machine: a UNC path (`\\host\share\…`, `//host/…`, also
     * mixed `/\host`), a `file:` URI whose authority is a host other than `localhost`
     * (`file://host/share/…`), or a `file:` URI whose path is itself a UNC path (`file:////host/share/…`,
     * `file:/\\host\share\…`, `file://localhost//host/share/…`).
     *
     * The URI structure (is there an authority, where does it end) is read from the RAW text, exactly like
     * `java.net.URI` does; only the authority and the path are then percent-decoded. Decoding the whole URI first
     * would let an encoded separator after a single `file:/` (`file:/%2F%2Fhost/share/x.m3u`) pose as an empty
     * authority, although `File(URI)` / `Paths.get(URI)` decode that path to the UNC path `\\host\share\x.m3u`.
     * `%5C` / `%2F` (also double-encoded, see [decodeFileUriForClassification]) therefore count as separators in
     * the path.
     *
     * Resolving such a reference opens an SMB connection (and on Windows offers the user's NTLM
     * credentials) to that host, so it must never be probed for references that arrive from an
     * untrusted payload such as a restored backup.
     */
    fun isRemoteShare(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (leadingSeparators(trimmed) >= 2) return true
        if (!trimmed.startsWith("file:", ignoreCase = true)) return false
        val rest = trimmed.substring("file:".length)
        val rawPath = if (rest.length >= 2 && isSeparator(rest[0]) && isSeparator(rest[1])) {
            // `//authority/path` (two literal separators): the raw authority ends at the first raw separator.
            // Delimited by separators only: a raw or decoded `?` / `#` must not hide a userinfo@host that follows it.
            val afterAuthorityMarker = rest.substring(2)
            val rawAuthority = afterAuthorityMarker.takeWhile { !isSeparator(it) }
            val authority = decodeRepeatedly(rawAuthority).substringAfterLast('@')
            if (authority.isNotEmpty() && !authority.equals("localhost", ignoreCase = true)) return true
            val afterAuthority = afterAuthorityMarker.substring(rawAuthority.length)
            // `file://\host…` has no authority before a backslash: treat it like the UNC path it maps to.
            if (rawAuthority.isEmpty() && afterAuthority.startsWith("\\")) return true
            afterAuthority
        } else {
            // No authority (`file:/path`, `file:path`): the whole remainder is the path.
            rest
        }
        // file:////host/share, file:/%2F%2Fhost/share, file://localhost//host/share, file:\\host\share → UNC path
        return leadingSeparators(decodeRepeatedly(rawPath)) >= 2
    }

    /**
     * Percent-decodes a `file:` URI for classification only (never for opening). Decoding repeats until the text is
     * stable (bounded), so a double-encoded separator (`%255C`) is treated as the separator it could become.
     * Malformed escapes are kept verbatim. Non-`file:` input is returned unchanged.
     */
    fun decodeFileUriForClassification(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("file:", ignoreCase = true)) return trimmed
        return decodeRepeatedly(trimmed)
    }

    private fun decodeRepeatedly(s: String): String {
        var current = s
        repeat(MAX_DECODE_PASSES) {
            val decoded = percentDecodeOnce(current)
            if (decoded == current) return current
            current = decoded
        }
        return current
    }

    private const val MAX_DECODE_PASSES = 4

    private fun percentDecodeOnce(s: String): String {
        if ('%' !in s) return s
        val out = StringBuilder(s.length)
        val pending = ArrayList<Byte>()
        fun flush() {
            if (pending.isNotEmpty()) {
                out.append(pending.toByteArray().decodeToString())
                pending.clear()
            }
        }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = s[i + 1].digitToIntOrNull(16)
                val lo = s[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    pending.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
            }
            flush()
            out.append(c)
            i++
        }
        flush()
        return out.toString()
    }

    private fun isSeparator(c: Char): Boolean = c == '/' || c == '\\'

    private fun leadingSeparators(s: String): Int = s.takeWhile(::isSeparator).length
}
