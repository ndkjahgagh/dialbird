package com.dialbird.app.store

import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.StreamFormat
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock

internal data class StreamFormatHint(
    val sourceId: String,
    val format: StreamFormat,
    val flipXtreamUrl: Boolean,
    val expiresAtMs: Long,
    val engine: PlaybackEnginePreference = PlaybackEnginePreference.AUTO,
)

/**
 * Bounded, TTL-scoped in-memory cache of winning live-channel [StreamFormat] overrides learned
 * after a format-flip retry succeeded with video, and of the player that showed the channel after
 * the preferred one failed. Invalidated immediately on open failure or
 * source refresh/deletion.
 */
internal class StreamFormatHintCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val lock = SynchronizedObject()
    private val entries = LinkedHashMap<String, StreamFormatHint>(16)

    fun get(channelId: String): StreamFormatHint? {
        if (channelId.isBlank()) return null
        val now = clockMs()
        return synchronized(lock) {
            val existing = entries.remove(channelId) ?: return@synchronized null
            if (now >= existing.expiresAtMs) {
                null
            } else {
                entries[channelId] = existing
                existing
            }
        }
    }

    fun put(
        channelId: String,
        sourceId: String,
        format: StreamFormat,
        flipXtreamUrl: Boolean,
        engine: PlaybackEnginePreference = PlaybackEnginePreference.AUTO,
    ) {
        val hasEngine = engine != PlaybackEnginePreference.AUTO
        if (channelId.isBlank() || sourceId.isBlank() || (format == StreamFormat.AUTO && !hasEngine)) return
        val hint = StreamFormatHint(
            sourceId = sourceId,
            format = format,
            flipXtreamUrl = flipXtreamUrl,
            expiresAtMs = clockMs() + if (hasEngine) minOf(ttlMs, ENGINE_TTL_MS) else ttlMs,
            engine = engine,
        )
        synchronized(lock) {
            entries.remove(channelId)
            while (entries.size >= maxEntries) {
                val oldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(oldestKey)
            }
            entries[channelId] = hint
        }
    }

    fun invalidate(channelId: String) {
        if (channelId.isBlank()) return
        synchronized(lock) {
            entries.remove(channelId)
        }
    }

    fun invalidateSource(sourceId: String) {
        if (sourceId.isBlank()) return
        synchronized(lock) {
            val keysToRemove = entries.entries.filter { it.value.sourceId == sourceId }.map { it.key }
            keysToRemove.forEach { entries.remove(it) }
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 512
        const val DEFAULT_TTL_MS = 24L * 3600_000L
        const val ENGINE_TTL_MS = 4L * 3600_000L
    }
}
