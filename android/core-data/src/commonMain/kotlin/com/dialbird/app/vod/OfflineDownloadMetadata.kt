package com.dialbird.app.vod

import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.plex.PlexMarker
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Backward-compatible metadata envelope stored inside existing Room v10
 * [com.dialbird.app.data.db.VodDownloadEntity.markersJson] without mutating the SQLite schema.
 * Legacy rows containing a JSON array `[...]` decode with `ratingKnown = false`.
 */
@Serializable
data class OfflineDownloadMetadataEnvelope(
    val v: Int = CURRENT_VERSION,
    val markers: List<PlexMarker> = emptyList(),
    val contentRating: String = "",
    val ratingKnown: Boolean = true,
    val serverIdentity: String = "",
    val userIdentity: String = "",
) {
    companion object {
        const val CURRENT_VERSION: Int = 1
    }
}

object OfflineDownloadMetadataCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    fun encode(
        markersJsonOrEmpty: String = "[]",
        markers: List<PlexMarker> = emptyList(),
        contentRating: String = "",
        ratingKnown: Boolean = true,
        serverIdentity: String = "",
        userIdentity: String = "",
    ): String {
        val resolvedMarkers = if (markers.isNotEmpty()) {
            markers
        } else {
            decodeMarkers(markersJsonOrEmpty)
        }
        val envelope = OfflineDownloadMetadataEnvelope(
            v = OfflineDownloadMetadataEnvelope.CURRENT_VERSION,
            markers = resolvedMarkers,
            contentRating = contentRating.trim(),
            ratingKnown = ratingKnown,
            serverIdentity = serverIdentity.trim(),
            userIdentity = userIdentity.trim(),
        )
        return runCatching { json.encodeToString(envelope) }.getOrDefault("[]")
    }

    fun decode(rawJson: String?): OfflineDownloadMetadataEnvelope {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "[]") {
            return OfflineDownloadMetadataEnvelope(
                v = 0,
                markers = emptyList(),
                contentRating = "",
                ratingKnown = false,
            )
        }
        if (trimmed.startsWith("{")) {
            return runCatching {
                json.decodeFromString<OfflineDownloadMetadataEnvelope>(trimmed)
            }.getOrElse {
                OfflineDownloadMetadataEnvelope(v = 0, ratingKnown = false)
            }
        }
        val legacyMarkers = runCatching {
            json.decodeFromString<List<PlexMarker>>(trimmed)
        }.getOrDefault(emptyList())
        return OfflineDownloadMetadataEnvelope(
            v = 0,
            markers = legacyMarkers,
            contentRating = "",
            ratingKnown = false,
        )
    }

    fun decodeMarkers(rawJson: String?): List<PlexMarker> = decode(rawJson).markers

    fun canonicalizeServerUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return ""
        return parsed.newBuilder()
            .host(parsed.host.trimEnd('.'))
            .username("")
            .password("")
            .query(null)
            .fragment(null)
            .build().toString().trimEnd('/')
    }
}

/**
 * Process-wide per-download mutex coordinator preventing foreground UI controllers and
 * WorkManager background sync workers (`A06`) from writing the same download artifacts concurrently.
 */
object ConcurrentDownloadCoordinator {
    private class ClaimedKeysContext(
        val keys: Set<String>,
    ) : AbstractCoroutineContextElement(ClaimedKeysContext) {
        companion object Key : CoroutineContext.Key<ClaimedKeysContext>
    }

    private class MutexEntry(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
    )

    private val mapLock = SynchronizedObject()
    private val entries = HashMap<String, MutexEntry>()

    suspend fun <T> withClaim(key: String, block: suspend () -> T): T {
        val held = currentCoroutineContext()[ClaimedKeysContext]?.keys.orEmpty()
        if (key in held) {
            return block()
        }
        val entry = synchronized(mapLock) {
            val e = entries.getOrPut(key) { MutexEntry() }
            e.waiters++
            e
        }
        return try {
            entry.mutex.withLock {
                withContext(ClaimedKeysContext(held + key)) {
                    block()
                }
            }
        } finally {
            synchronized(mapLock) {
                entry.waiters--
                if (entry.waiters <= 0 && entries[key] === entry) {
                    entries.remove(key)
                }
            }
        }
    }
}
