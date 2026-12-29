package com.dialbird.app.recording

import com.dialbird.app.data.platformFileSystem
import io.ktor.http.Url
import io.ktor.http.decodeURLPart
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/** Thread-safe multipart recording duration timeline shared across Android, Desktop, and Apple DVR playback. */
class MultipartTimeline(initialPartCount: Int) {
    private var durationsMs = LongArray(initialPartCount.coerceAtLeast(1)) { -1L }
    private val lock = SynchronizedObject()
    private var starts: List<Long?>? = null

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
            if (!rawUri.startsWith("file:", ignoreCase = true)) return@forEachIndexed
            val pathStr = runCatching {
                Url(rawUri).encodedPath.decodeURLPart()
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            val normalizedPath = if (pathStr.length >= 3 && pathStr[0] == '/' && pathStr[2] == ':') {
                pathStr.substring(1)
            } else {
                pathStr
            }
            if (normalizedPath.endsWith(".m3u8", ignoreCase = true)) {
                val dur = parseLocalHlsDurationMsPath(normalizedPath.toPath())
                if (dur > 0L) updatePartDuration(idx, dur)
            }
        }
    }

    fun updatePartDuration(partIndex: Int, durationMs: Long) {
        if (durationMs <= 0L) return
        synchronized(lock) {
            if (partIndex in durationsMs.indices && durationsMs[partIndex] != durationMs) {
                starts = null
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
                if (dur > 0L && dur != durationsMs[i]) {
                    starts = null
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
                starts = null
            }
        }
    }

    /** Includes the end sentinel. Identical instance while durations stay unchanged. */
    fun partStartsMs(): List<Long?> = synchronized(lock) {
        starts ?: buildList<Long?> {
            var sum: Long? = 0L
            add(sum)
            for (duration in durationsMs) {
                sum = if (duration <= 0) null else sum?.plus(duration)
                add(sum)
            }
        }.also { starts = it }
    }

    fun knownPrefixMsOrNull(partIndex: Int): Long? {
        val offsets = partStartsMs()
        return offsets[partIndex.coerceIn(offsets.indices)]
    }

    fun cumulativePositionMsOrNull(partIndex: Int, partPositionMs: Long): Long? {
        val prefix = knownPrefixMsOrNull(partIndex) ?: return null
        return prefix + partPositionMs.coerceAtLeast(0L)
    }

    fun totalDurationMs(): Long = synchronized(lock) {
        var knownSum = 0L
        var allKnown = true
        for (d in durationsMs) {
            if (d > 0L) knownSum += d else allKnown = false
        }
        if (allKnown && knownSum > 0L) knownSum else 0L
    }

    fun resolvePartAndOffset(cumulativeTargetMs: Long): Pair<Int, Long>? = synchronized(lock) {
        var rem = cumulativeTargetMs.coerceAtLeast(0L)
        for (i in durationsMs.indices) {
            val d = durationsMs[i]
            if (d <= 0L) {
                return if (i == 0 && (durationsMs.size == 1 || rem == 0L)) 0 to rem else null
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
            val safeClamped = if (idx == currentPartIndex && d > 0L && safePos > d) safePos else clamped
            idx to safeClamped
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
        private val BANDWIDTH_RE = Regex("""BANDWIDTH=([0-9]+)""")

        private fun resolveSafeLocalRelativePath(parentDir: Path, rawRef: String): Path? {
            val clean = rawRef.substringBefore('?').substringBefore('#').trim()
            if (clean.isEmpty() || "://" in clean || clean.startsWith("/") || clean.startsWith("\\")) {
                return null
            }
            var resolved = parentDir
            var hasSegment = false
            for (seg in clean.split('/', '\\')) {
                if (seg.isEmpty() || seg == ".") continue
                if (seg == ".." || ':' in seg) return null
                resolved = resolved.resolve(seg)
                hasSegment = true
            }
            return if (hasSegment) resolved else null
        }

        fun parseLocalHlsDurationMsPath(
            playlistPath: Path,
            fs: FileSystem = platformFileSystem(),
        ): Long = runCatching {
            val meta = fs.metadataOrNull(playlistPath)
            if (meta == null || !meta.isRegularFile || (meta.size ?: 0L) > MAX_LOCAL_HLS_MANIFEST_BYTES) {
                return@runCatching -1L
            }
            var isMaster = false
            var awaitingVariantUri = false
            var pendingBandwidth = 0L
            var bestBandwidth = -1L
            var bestVariantUri: String? = null
            var totalSec = 0.0
            fs.source(playlistPath).buffer().use { src ->
                while (true) {
                    val rawLine = src.readUtf8Line() ?: break
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty()) continue
                    if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                        isMaster = true
                        awaitingVariantUri = true
                        pendingBandwidth = BANDWIDTH_RE.find(trimmed)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        continue
                    }
                    if (trimmed.startsWith("#")) {
                        val match = EXTINF_RE.find(trimmed)
                        if (match != null) {
                            totalSec += match.groupValues[1].toDoubleOrNull() ?: 0.0
                        }
                        continue
                    }
                    if (awaitingVariantUri) {
                        awaitingVariantUri = false
                        if (bestVariantUri == null || pendingBandwidth > bestBandwidth) {
                            bestBandwidth = pendingBandwidth
                            bestVariantUri = trimmed
                        }
                    }
                }
            }
            if (isMaster) {
                val parentDir = playlistPath.parent ?: return@runCatching -1L
                val variantRef = bestVariantUri ?: return@runCatching -1L
                val sub = resolveSafeLocalRelativePath(parentDir, variantRef) ?: return@runCatching -1L
                val subMeta = fs.metadataOrNull(sub)
                if (subMeta == null || !subMeta.isRegularFile || (subMeta.size ?: 0L) > MAX_LOCAL_HLS_MANIFEST_BYTES) {
                    return@runCatching -1L
                }
                totalSec = 0.0
                fs.source(sub).buffer().use { src ->
                    while (true) {
                        val rawLine = src.readUtf8Line() ?: break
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
