package com.dialbird.app.data.config

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.datetime.Clock

/**
 * Bounded, TTL-scoped negative cache remembering `(sourceId, origin)` pairs that rejected HTTP
 * `HEAD` with `405`/`501` (or `400` in explicit probe runners), so subsequent probes go directly
 * to `GET` with `Range: bytes=0-0` without leaking paths, tokens, or credentials into cache keys.
 */
class HeadUnsupportedCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val lock = SynchronizedObject()
    private val entries = BoundedLruCache<String, Long>(16, maxEntries.coerceAtLeast(1))

    fun isHeadUnsupported(sourceId: String, url: String): Boolean {
        val key = buildKey(sourceId, url) ?: return false
        val now = clockMs()
        return synchronized(lock) {
            val expiresAt = entries[key] ?: return@synchronized false
            if (now >= expiresAt) {
                entries.remove(key)
                false
            } else {
                true
            }
        }
    }

    fun recordHeadUnsupported(sourceId: String, url: String) {
        val key = buildKey(sourceId, url) ?: return
        val expiresAt = clockMs() + ttlMs
        synchronized(lock) {
            entries[key] = expiresAt
        }
    }

    fun invalidateSource(sourceId: String) {
        val prefix = normalizeSourceId(sourceId) + "|"
        if (prefix == "|") return
        synchronized(lock) {
            val toRemove = entries.keys.filter { it.startsWith(prefix) }
            toRemove.forEach { entries.remove(it) }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    internal fun buildKey(sourceId: String, url: String): String? {
        val parsed = url.trim().toParsedHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase()
        val host = parsed.host.lowercase()
        if (host.isEmpty()) return null
        val port = parsed.port
        val normalizedOrigin = if ((scheme == "http" && port == 80) || (scheme == "https" && port == 443) || port <= 0) {
            "$scheme://$host"
        } else {
            "$scheme://$host:$port"
        }
        return "${normalizeSourceId(sourceId)}|$normalizedOrigin"
    }

    private fun normalizeSourceId(sourceId: String): String = sourceId.trim()

    companion object {
        const val DEFAULT_MAX_ENTRIES = 128
        const val DEFAULT_TTL_MS = 6L * 3600_000L

        /** Process-wide shared cache used across `core-data`, `core-vm`, and platform probe runners. */
        val shared = HeadUnsupportedCache()
    }
}
