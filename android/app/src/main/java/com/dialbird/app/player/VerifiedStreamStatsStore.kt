package com.dialbird.app.player

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

@Serializable
data class VerifiedStreamStats(
    val width: Int,
    val height: Int,
    val fps: Int,
    val hdrFormat: String = "SDR",
    val titleHash: Int,
    val observedAtMs: Long,
)

/**
 * Bounded LRU persistence store (max 500 channels, < 25 KB JSON) recording actually decoded stream
 * resolution, frame rate, and HDR/Dolby Vision metadata per channel. Entries invalidate automatically
 * when a channel's title changes or exceed 30 days without playback.
 */
class VerifiedStreamStatsStore(
    private val storageFile: File? = null,
) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, FILE_NAME))

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val entries = object : LinkedHashMap<String, VerifiedStreamStats>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VerifiedStreamStats>?): Boolean =
            size > MAX_ENTRIES
    }
    @Volatile
    private var loaded = false

    fun load(nowMs: Long = System.currentTimeMillis()): Map<String, VerifiedStreamStats> {
        synchronized(lock) {
            if (!loaded) {
                loaded = true
                val f = storageFile
                if (f != null && f.isFile && f.length() in 1L..MAX_DISK_BYTES) {
                    val decoded = runCatching {
                        json.decodeFromString<Map<String, VerifiedStreamStats>>(f.readText(Charsets.UTF_8))
                    }.getOrNull()
                    if (decoded != null) {
                        entries.clear()
                        for ((k, v) in decoded) {
                            if (v.width > 0 && v.height > 0 && nowMs - v.observedAtMs <= MAX_AGE_MS) {
                                entries[k] = v
                            }
                        }
                    }
                }
            }
            return snapshotLocked(nowMs)
        }
    }

    fun record(
        channelId: String,
        channelTitle: String,
        width: Int,
        height: Int,
        fps: Int,
        hdrFormat: String = "SDR",
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (channelId.isBlank() || width <= 0 || height <= 0) return false
        val cleanHdr = normalizeHdrLabel(hdrFormat)
        val titleHash = channelTitle.hashCode()
        val safeFps = fps.coerceAtLeast(0)
        synchronized(lock) {
            if (!loaded && storageFile != null) {
                loadLockedInternal(nowMs)
            }
            val cur = entries[channelId]
            val unchanged = cur != null &&
                cur.width == width &&
                cur.height == height &&
                cur.fps == safeFps &&
                cur.hdrFormat == cleanHdr &&
                cur.titleHash == titleHash &&
                (nowMs - cur.observedAtMs) < 6L * 60L * 60L * 1000L
            if (unchanged) return false
            entries[channelId] = VerifiedStreamStats(
                width = width,
                height = height,
                fps = safeFps,
                hdrFormat = cleanHdr,
                titleHash = titleHash,
                observedAtMs = nowMs,
            )
            persistLocked()
            return true
        }
    }

    fun getVerified(
        channelId: String,
        channelTitle: String,
        nowMs: Long = System.currentTimeMillis(),
    ): VerifiedStreamStats? {
        if (channelId.isBlank()) return null
        val titleHash = channelTitle.hashCode()
        synchronized(lock) {
            if (!loaded && storageFile != null) {
                loadLockedInternal(nowMs)
            }
            val s = entries[channelId] ?: return null
            if (s.titleHash != titleHash || nowMs - s.observedAtMs > MAX_AGE_MS) {
                entries.remove(channelId)
                persistLocked()
                return null
            }
            return s
        }
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): Map<String, VerifiedStreamStats> =
        synchronized(lock) {
            if (!loaded && storageFile != null) {
                loadLockedInternal(nowMs)
            }
            snapshotLocked(nowMs)
        }

    private fun loadLockedInternal(nowMs: Long) {
        loaded = true
        val f = storageFile ?: return
        if (!f.isFile || f.length() !in 1L..MAX_DISK_BYTES) return
        val decoded = runCatching {
            json.decodeFromString<Map<String, VerifiedStreamStats>>(f.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        entries.clear()
        for ((k, v) in decoded) {
            if (v.width > 0 && v.height > 0 && nowMs - v.observedAtMs <= MAX_AGE_MS) {
                entries[k] = v
            }
        }
    }

    private fun snapshotLocked(nowMs: Long): Map<String, VerifiedStreamStats> {
        val it = entries.entries.iterator()
        var evicted = false
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value.observedAtMs > MAX_AGE_MS) {
                it.remove()
                evicted = true
            }
        }
        if (evicted) persistLocked()
        return LinkedHashMap(entries)
    }

    private fun persistLocked() {
        val target = storageFile ?: return
        runCatching {
            target.parentFile?.mkdirs()
            var encoded = json.encodeToString(entries.toMap())
            while (encoded.toByteArray(Charsets.UTF_8).size > MAX_DISK_BYTES && entries.isNotEmpty()) {
                val eldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(eldestKey)
                encoded = json.encodeToString(entries.toMap())
            }
            if (encoded.toByteArray(Charsets.UTF_8).size > MAX_DISK_BYTES) return
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        const val FILE_NAME = "verified_stream_stats.json"
        const val MAX_ENTRIES = 500
        const val MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L
        private const val MAX_DISK_BYTES = 128 * 1024L

        fun normalizeHdrLabel(raw: String): String {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.equals("SDR", ignoreCase = true)) return "SDR"
            val upper = clean.uppercase(Locale.US)
            return when {
                "DOLBY" in upper || upper == "DV" -> "DV"
                "HDR10+" in upper -> "HDR10+"
                "HLG" in upper -> "HLG"
                "HDR" in upper -> "HDR"
                else -> clean.take(12)
            }
        }

        fun formatBadge(stats: VerifiedStreamStats): String {
            val fps50Plus = stats.fps >= 48
            val base = when {
                stats.height >= 2160 && fps50Plus -> "4K${stats.fps} \u2713"
                stats.height >= 2160 -> "4K \u2713"
                stats.height >= 1080 && fps50Plus -> "1080p${stats.fps} \u2713"
                stats.height >= 1080 -> "1080p \u2713"
                stats.height >= 720 && fps50Plus -> "720p${stats.fps} \u2713"
                stats.height >= 720 -> "720p \u2713"
                stats.height > 0 && fps50Plus -> "${stats.height}p${stats.fps} \u2713"
                stats.height > 0 -> "${stats.height}p \u2713"
                else -> "\u2713"
            }
            val hdr = normalizeHdrLabel(stats.hdrFormat)
            return if (hdr == "SDR") base else "$base \u00B7 $hdr"
        }

        fun qualityRankScore(stats: VerifiedStreamStats?): Int {
            if (stats == null || stats.height <= 0) return 0
            val hdrBonus = if (!normalizeHdrLabel(stats.hdrFormat).equals("SDR", ignoreCase = true)) 10_000 else 0
            return stats.height * 100 + stats.fps.coerceAtLeast(0) + hdrBonus
        }
    }
}
