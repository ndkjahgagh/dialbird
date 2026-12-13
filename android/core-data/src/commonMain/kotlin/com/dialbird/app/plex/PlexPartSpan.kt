package com.dialbird.app.plex

import kotlinx.serialization.Serializable

/** One decoder clock within one version. No interpolation over missing or inaccessible files. */
@Serializable
data class PlexPartSpan(
    val mediaId: Long, val partId: Long, val startMs: Long, val durationMs: Long, val totalMs: Long,
) {
    val endMs get() = startMs + durationMs
    fun titleTime(local: Long) = startMs + local.coerceIn(0L, durationMs)
    fun localTime(title: Long) = (title.coerceAtLeast(0L) - startMs).coerceIn(0L, durationMs)
    fun contains(time: Long) = time >= startMs && (time < endMs || time == totalMs && endMs == totalMs)

    companion object {
        fun resolve(item: PlexMediaItem, selected: PlexMediaPart?, time: Long?): PlexPartSpan? {
            if (selected == null || selected.id <= 0L) return null
            val version = item.media.singleOrNull { v -> v.parts.any { it.id == selected.id } } ?: return null
            val parts = version.parts
            if (parts.size < 2 || parts.distinctBy { it.id }.size != parts.size) return null
            var total = 0L
            for (part in parts) {
                if (!part.exists || !part.accessible || part.id <= 0 || part.key.isBlank() ||
                    part.durationMs <= 0L || total > Long.MAX_VALUE - part.durationMs) return null
                total += part.durationMs
            }
            if (item.durationMs > 0L && kotlin.math.abs(total - item.durationMs) > 2_000L) return null
            var start = 0L
            for (part in parts) {
                val span = PlexPartSpan(version.id, part.id, start, part.durationMs, total)
                if (if (time == null) part.id == selected.id else span.contains(time)) return span
                start += part.durationMs
            }
            return null
        }
    }
}
