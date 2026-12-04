package com.dialbird.app.recording

import java.io.File
import java.net.URI

/** Thread-safe multipart recording duration timeline shared across Android and Desktop DVR playback. */
class MultipartTimeline(initialPartCount: Int) {
    @Volatile
    private var durationsMs = LongArray(initialPartCount.coerceAtLeast(1)) { -1L }
    private val lock = Any()

    constructor(initialDurationsMs: LongArray) : this(initialDurationsMs.size) {
        if (initialDurationsMs.isNotEmpty()) {
            initialDurationsMs.copyInto(durationsMs)
        }
    }

    val partCount: Int
        get() = synchronized(lock) { durationsMs.size }

    fun prefillFromUriStrings(uris: List<String>) {
        val currentSize = synchronized(lock) { durationsMs.size }
        uris.forEachIndexed { idx, rawUri ->
            if (idx >= currentSize) return@forEachIndexed
            val parsed = runCatching { URI.create(rawUri) }.getOrNull() ?: return@forEachIndexed
            if (!parsed.scheme.equals("file", ignoreCase = true)) return@forEachIndexed
            val path = parsed.path ?: return@forEachIndexed
            val file = File(path)
            if (file.isFile && file.name.endsWith(".m3u8", ignoreCase = true)) {
                val dur = parseLocalHlsDurationMs(file)
                if (dur > 0L) updatePartDuration(idx, dur)
            }
        }
    }

    fun updatePartDuration(partIndex: Int, durationMs: Long) {
        if (durationMs <= 0L) return
        synchronized(lock) {
            if (partIndex in durationsMs.indices) {
                durationsMs[partIndex] = durationMs
            }
        }
    }

    fun syncFromPartDurations(partDurationsMs: List<Long>) {
        if (partDurationsMs.isEmpty()) return
        synchronized(lock) {
            val count = minOf(durationsMs.size, partDurationsMs.size)
            for (i in 0 until count) {
                val dur = partDurationsMs[i]
                if (dur > 0L) {
                    durationsMs[i] = dur
                }
            }
        }
    }

    fun expandTo(newPartCount: Int) {
        synchronized(lock) {
            if (newPartCount > durationsMs.size) {
                val expanded = LongArray(newPartCount) { idx -> if (idx < durationsMs.size) durationsMs[idx] else -1L }
                durationsMs = expanded
            }
        }
    }

    fun knownPrefixMsOrNull(partIndex: Int): Long? = synchronized(lock) {
        var sum = 0L
        val limit = partIndex.coerceIn(0, durationsMs.size)
        for (i in 0 until limit) {
            val d = durationsMs[i]
            if (d <= 0L) return null
            sum += d
        }
        sum
    }

    fun knownPrefixMs(partIndex: Int): Long = knownPrefixMsOrNull(partIndex) ?: 0L

    fun cumulativePositionMsOrNull(partIndex: Int, partPositionMs: Long): Long? {
        val prefix = knownPrefixMsOrNull(partIndex) ?: return null
        return prefix + partPositionMs.coerceAtLeast(0L)
    }

    fun cumulativePositionMs(partIndex: Int, partPositionMs: Long): Long =
        knownPrefixMs(partIndex) + partPositionMs.coerceAtLeast(0L)

    fun totalDurationMs(fallbackDurationMs: Long): Long = synchronized(lock) {
        var knownSum = 0L
        var allKnown = true
        for (d in durationsMs) {
            if (d > 0L) knownSum += d else allKnown = false
        }
        if (allKnown && knownSum > 0L) knownSum else maxOf(knownSum, fallbackDurationMs.coerceAtLeast(0L))
    }

    fun resolvePartAndOffset(cumulativeTargetMs: Long): Pair<Int, Long>? = synchronized(lock) {
        var rem = cumulativeTargetMs.coerceAtLeast(0L)
        for (i in durationsMs.indices) {
            val d = durationsMs[i]
            if (d <= 0L) {
                return if (i == 0) 0 to rem else null
            }
            if (rem < d || i == durationsMs.lastIndex) {
                val maxPos = if (i == durationsMs.lastIndex) (d - 1_000L).coerceAtLeast(0L) else (d - 1L).coerceAtLeast(0L)
                return i to rem.coerceIn(0L, maxPos)
            }
            rem -= d
        }
        null
    }

    fun resolveRelativeJump(currentPartIndex: Int, currentPartPosMs: Long, deltaMs: Long): Pair<Int, Long> = synchronized(lock) {
        var idx = currentPartIndex.coerceIn(0, durationsMs.lastIndex)
        val safePos = currentPartPosMs.coerceAtLeast(0L)
        var target = if (deltaMs > 0L && safePos > Long.MAX_VALUE - deltaMs) Long.MAX_VALUE else safePos + deltaMs
        if (deltaMs >= 0L) {
            while (idx < durationsMs.lastIndex) {
                val d = durationsMs[idx]
                if (d <= 0L || target < d) break
                target -= d
                idx++
            }
            val d = durationsMs[idx]
            val maxPos = if (idx == durationsMs.lastIndex) {
                (d - 1_000L).coerceAtLeast(0L)
            } else {
                (d - 1L).coerceAtLeast(0L)
            }
            val clamped = if (d > 0L) target.coerceIn(0L, maxPos) else target.coerceAtLeast(0L)
            idx to clamped
        } else {
            while (idx > 0 && target < 0L) {
                val prevDur = durationsMs[idx - 1]
                if (prevDur <= 0L) {
                    target = 0L
                    break
                }
                idx--
                target += prevDur
            }
            idx to target.coerceAtLeast(0L)
        }
    }

    companion object {
        private const val MAX_LOCAL_HLS_MANIFEST_BYTES = 4L * 1024L * 1024L
        private val EXTINF_RE = Regex("""^#EXTINF:([0-9]+(?:\.[0-9]+)?)""")

        fun parseLocalHlsDurationMs(playlistFile: File): Long = runCatching {
            if (!playlistFile.isFile || playlistFile.length() > MAX_LOCAL_HLS_MANIFEST_BYTES) {
                return@runCatching -1L
            }
            var isMaster = false
            var totalSec = 0.0
            playlistFile.bufferedReader().useLines { lines ->
                for (rawLine in lines) {
                    val trimmed = rawLine.trim()
                    if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                        isMaster = true
                        break
                    }
                    val match = EXTINF_RE.find(trimmed)
                    if (match != null) {
                        totalSec += match.groupValues[1].toDoubleOrNull() ?: 0.0
                    }
                }
            }
            if (isMaster) {
                val sub = File(playlistFile.parentFile, "video.m3u8")
                if (!sub.isFile || sub.length() > MAX_LOCAL_HLS_MANIFEST_BYTES) return@runCatching -1L
                totalSec = 0.0
                sub.bufferedReader().useLines { lines ->
                    for (rawLine in lines) {
                        val match = EXTINF_RE.find(rawLine.trim())
                        if (match != null) {
                            totalSec += match.groupValues[1].toDoubleOrNull() ?: 0.0
                        }
                    }
                }
            }
            if (totalSec > 0.0) (totalSec * 1000.0).toLong() else -1L
        }.getOrDefault(-1L)
    }
}
