package com.dialbird.app.data.config

/**
 * Compact storage format for the per-entry request headers an M3U playlist can attach to a stream
 * (`#EXTVLCOPT:http-cookie=`, `cookies="..."`, `url|Cookie=...&Origin=...`).
 *
 * Only an allow-list of header names is persisted. Values are sanitized with
 * [StreamUrlResolver.sanitizeHeaderValue], so they can never contain CR/LF, which makes a
 * newline-separated `Name: value` list unambiguous. The encoded blob is sealed with the source's
 * stream storage key before it reaches Room (cookies are session credentials).
 */
object StoredStreamHeaders {
    private val ALLOWED_NAMES = linkedMapOf(
        "cookie" to "Cookie",
        "origin" to "Origin",
    )
    private const val MAX_VALUE_CHARS = 4_096

    /** Canonical header name for [rawName] when it may be persisted, else null. */
    fun canonicalName(rawName: String): String? = ALLOWED_NAMES[rawName.trim().lowercase()]

    fun encode(headers: Map<String, String>): String {
        if (headers.isEmpty()) return ""
        val out = LinkedHashMap<String, String>()
        for ((rawName, rawValue) in headers) {
            val name = canonicalName(rawName) ?: continue
            val value = StreamUrlResolver.sanitizeHeaderValue(rawValue).take(MAX_VALUE_CHARS)
            if (value.isNotEmpty()) out[name] = value
        }
        if (out.isEmpty()) return ""
        return out.entries.joinToString("\n") { (k, v) -> "$k: $v" }
    }

    fun decode(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in raw.split('\n')) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val name = canonicalName(line.substring(0, idx)) ?: continue
            val value = StreamUrlResolver.sanitizeHeaderValue(line.substring(idx + 1).trim())
            if (value.isNotEmpty()) out[name] = value
        }
        return out
    }
}
