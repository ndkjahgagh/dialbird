package com.dialbird.app.player

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Bounded LRU persistence store (max 500 channels, < 25 KB JSON) recording actually decoded stream
 * resolution, frame rate, and HDR/Dolby Vision metadata per channel. Entries invalidate automatically
 * when a channel's title changes or exceed 30 days without playback.
 */
class VerifiedStreamStatsStore(
    private val storageFile: File? = null,
    /** Persist on a background writer thread (production hosts); tests write synchronously. */
    private val asyncPersist: Boolean = false,
) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val loadLock = Any()
    private val entries = BoundedLruMap<VerifiedStreamStats>(MAX_ENTRIES)
    @Volatile
    private var loaded = false

    fun load(nowMs: Long = System.currentTimeMillis()): Map<String, VerifiedStreamStats> {
        ensureLoadedOffLock(nowMs)
        synchronized(lock) {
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
        ensureLoadedOffLock(nowMs)
        val cleanHdr = normalizeHdrLabel(hdrFormat)
        val titleHash = channelTitle.hashCode()
        val safeFps = fps.coerceAtLeast(0)
        synchronized(lock) {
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
        ensureLoadedOffLock(nowMs)
        val titleHash = channelTitle.hashCode()
        synchronized(lock) {
            val s = entries[channelId] ?: return null
            if (s.titleHash != titleHash || nowMs - s.observedAtMs > MAX_AGE_MS) {
                entries.remove(channelId)
                persistLocked()
                return null
            }
            return s
        }
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): Map<String, VerifiedStreamStats> {
        ensureLoadedOffLock(nowMs)
        return synchronized(lock) {
            snapshotLocked(nowMs)
        }
    }

    fun flush() {
        if (asyncPersist) AtomicJsonFileWriter.flush()
    }

    private fun ensureLoadedOffLock(nowMs: Long) {
        if (loaded) return
        val f = storageFile
        if (f == null) {
            loaded = true
            return
        }
        synchronized(loadLock) {
            if (loaded) return
            val decoded = if (f.isFile && f.length() in 1L..MAX_DISK_BYTES) {
                runCatching {
                    json.decodeFromString<Map<String, VerifiedStreamStats>>(f.readText(Charsets.UTF_8))
                }.getOrNull()
            } else {
                null
            }
            synchronized(lock) {
                if (!loaded) {
                    if (decoded != null) {
                        val existing = entries.toMap()
                        entries.clear()
                        for ((k, v) in decoded) {
                            if (v.width > 0 && v.height > 0 && nowMs - v.observedAtMs <= MAX_AGE_MS) {
                                entries[k] = v
                            }
                        }
                        for ((k, v) in existing) {
                            entries[k] = v
                        }
                    }
                    loaded = true
                }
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
        return entries.toMap()
    }

    private fun persistLocked() {
        val target = storageFile ?: return
        runCatching {
            var encoded = json.encodeToString(entries.toMap())
            while (encoded.toByteArray(Charsets.UTF_8).size > MAX_DISK_BYTES && entries.isNotEmpty()) {
                val dropCount = maxOf(1, entries.keys.size / 10)
                repeat(dropCount) {
                    val eldestKey = entries.keys.firstOrNull() ?: return@repeat
                    entries.remove(eldestKey)
                }
                encoded = json.encodeToString(entries.toMap())
            }
            if (encoded.toByteArray(Charsets.UTF_8).size > MAX_DISK_BYTES) return
            AtomicJsonFileWriter.write(target, encoded, async = asyncPersist)
        }
    }

    companion object {
        const val FILE_NAME = "verified_stream_stats.json"
        const val MAX_ENTRIES = 500
        const val MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L
        private const val MAX_DISK_BYTES = 128 * 1024L

        fun normalizeHdrLabel(raw: String): String =
            VerifiedStreamStatsFormatter.normalizeHdrLabel(raw)

        fun formatBadge(stats: VerifiedStreamStats): String =
            VerifiedStreamStatsFormatter.formatBadge(stats)

        fun qualityRankScore(stats: VerifiedStreamStats?): Int =
            VerifiedStreamStatsFormatter.qualityRankScore(stats)
    }
}
