package com.dialbird.app.plex

import com.dialbird.app.data.config.PlexDownloadMode

/**
 * B4: Single shared Plex download size estimator and mode picker used by the download dialog,
 * smart rules, downloader, and Apple client. Includes estimated audio bitrate so transcoded
 * size projections match actual converted files instead of silently undercounting audio.
 */
object PlexDownloadSizing {
    private fun estimatedAudioBitrateKbps(part: PlexMediaPart?): Int {
        val audio = part?.streams?.firstOrNull { it.isAudio && it.selected }
            ?: part?.streams?.firstOrNull { it.isAudio && it.default }
            ?: part?.streams?.firstOrNull { it.isAudio }
        val channels = audio?.channels ?: 0
        return when {
            channels >= 6 -> 384
            channels >= 3 -> 256
            else -> 192
        }
    }

    /** Estimated total bytes (video + audio) for downloading [item]/[part] in [mode]. */
    fun estimateDownloadBytes(
        item: PlexMediaItem,
        part: PlexMediaPart?,
        mode: PlexDownloadMode,
        conservativeFloorForRules: Boolean = false,
    ): Long {
        if (mode == PlexDownloadMode.ORIGINAL) return (part?.sizeBytes ?: 0L).coerceAtLeast(0L)
        val durMs = (part?.durationMs ?: 0L).takeIf { it > 0L } ?: item.durationMs.coerceAtLeast(0L)
        if (durMs <= 0L || mode.bitrateKbps <= 0) return 0L
        val totalKbps = mode.bitrateKbps.toLong() + estimatedAudioBitrateKbps(part).toLong()
        val exactBytes = (durMs * totalKbps) / 8L
        return if (conservativeFloorForRules) (exactBytes * 4L) / 5L else exactBytes
    }

    /**
     * Returns download modes whose estimated size is strictly smaller than [PlexDownloadMode.ORIGINAL]
     * (always keeping `ORIGINAL`), or keeps one lowest-bitrate converted choice if the device cannot
     * direct-play the original and every converted choice would exceed original size.
     */
    fun selectableModes(
        item: PlexMediaItem,
        part: PlexMediaPart?,
        canDirectPlayOriginal: Boolean = true,
    ): List<PlexDownloadMode> {
        val originalBytes = estimateDownloadBytes(item, part, PlexDownloadMode.ORIGINAL)
        val durMs = (part?.durationMs ?: 0L).takeIf { it > 0L } ?: item.durationMs.coerceAtLeast(0L)
        val transcoded = PlexDownloadMode.entries.filter { it != PlexDownloadMode.ORIGINAL }
        if (originalBytes <= 0L || durMs <= 0L) return PlexDownloadMode.entries
        val smaller = transcoded.filter { mode ->
            val est = estimateDownloadBytes(item, part, mode)
            est in 1L until originalBytes
        }
        val out = ArrayList<PlexDownloadMode>(PlexDownloadMode.entries.size)
        out.add(PlexDownloadMode.ORIGINAL)
        if (smaller.isNotEmpty()) {
            out.addAll(smaller)
        } else if (!canDirectPlayOriginal) {
            // Keep one converted fallback so an unplayable original still has an offline option.
            val fallback = transcoded.minByOrNull { it.bitrateKbps }
            if (fallback != null) out.add(fallback)
        }
        return out
    }
}
