package com.dialbird.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.util.TreeMap

/**
 * Pure byte-offset and Cluster-header scanner helpers for seeking MKV VOD files that omit a Cues
 * index element (`CuelessMkvExtractor`), testable cleanly on JVM.
 */
internal object CuelessMkvSeekPolicy {

    const val CLUSTER_ID_0 = 0x1F.toByte()
    const val CLUSTER_ID_1 = 0x43.toByte()
    const val CLUSTER_ID_2 = 0xB6.toByte()
    const val CLUSTER_ID_3 = 0x75.toByte()

    data class SeekPointSample(
        val timeUs: Long,
        val byteOffset: Long,
    )

    class BoundedSeekIndex {
        private val pointsByTime = TreeMap<Long, Long>()

        @Synchronized
        fun recordCluster(timeUs: Long, byteOffset: Long) {
            if (timeUs < 0L || byteOffset <= 0L) return
            pointsByTime[timeUs] = byteOffset
            if (pointsByTime.size > 512) {
                val first = pointsByTime.firstKey()
                pointsByTime.remove(first)
            }
        }

        @Synchronized
        fun estimateByteOffset(
            targetTimeUs: Long,
            durationUs: Long,
            dataStartOffset: Long,
            totalLengthBytes: Long,
        ): Long {
            val safeStart = dataStartOffset.coerceAtLeast(0L)
            val safeEnd = (totalLengthBytes - 64L).coerceAtLeast(safeStart)
            if (durationUs <= 0L || safeEnd <= safeStart) return safeStart
            val clampedTarget = targetTimeUs.coerceIn(0L, durationUs)

            val floor = pointsByTime.floorEntry(clampedTarget)
            val ceil = pointsByTime.ceilingEntry(clampedTarget)
            if (floor != null && ceil != null && ceil.key > floor.key && ceil.value >= floor.value) {
                val frac = (clampedTarget - floor.key).toDouble() / (ceil.key - floor.key).toDouble()
                return (floor.value + ((ceil.value - floor.value) * frac).toLong()).coerceIn(safeStart, safeEnd)
            }
            if (floor != null && floor.key > 0L && durationUs > floor.key && safeEnd > floor.value) {
                val frac = (clampedTarget - floor.key).toDouble() / (durationUs - floor.key).toDouble()
                return (floor.value + ((safeEnd - floor.value) * frac).toLong()).coerceIn(floor.value, safeEnd)
            }
            if (floor == null && ceil != null && ceil.key > 0L && ceil.value >= safeStart) {
                val frac = clampedTarget.toDouble() / ceil.key.toDouble()
                return (safeStart + ((ceil.value - safeStart) * frac).toLong()).coerceIn(safeStart, ceil.value)
            }
            val frac = clampedTarget.toDouble() / durationUs.toDouble()
            return (safeStart + ((safeEnd - safeStart) * frac).toLong()).coerceIn(safeStart, safeEnd)
        }
    }

    /** Finds the first byte index of the 4-byte Matroska Cluster EBML ID (`1F 43 B6 75`) in [buf]. */
    fun findClusterMarkerIndex(buf: ByteArray, length: Int = buf.size): Int {
        val limit = (length - 4).coerceAtMost(buf.size - 4)
        for (i in 0..limit) {
            if (buf[i] == CLUSTER_ID_0 &&
                buf[i + 1] == CLUSTER_ID_1 &&
                buf[i + 2] == CLUSTER_ID_2 &&
                buf[i + 3] == CLUSTER_ID_3
            ) {
                return i
            }
        }
        return -1
    }
}

/**
 * Lightweight wrapper around Media3's [MatroskaExtractor] enabling approximate Cluster-aligned
 * seeking for IPTV VOD `.mkv` files that omit the `Cues` index table. Containers with a real
 * seekable `SeekMap` pass straight through untouched.
 */
@OptIn(UnstableApi::class)
internal class CuelessMkvExtractor(
    private val delegate: Extractor,
) : Extractor {

    private val seekIndex = CuelessMkvSeekPolicy.BoundedSeekIndex()
    private var totalLength = C.LENGTH_UNSET.toLong()
    private var declaredDurationUs = C.TIME_UNSET
    private var hasNativeSeekMap = false
    private var pendingAlignPosition = -1L
    private var pendingSeekTimeUs = 0L
    private var scanScratch: ByteArray? = null

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun getUnderlyingImplementation(): Extractor = delegate

    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)

            override fun endTracks() = output.endTracks()

            override fun seekMap(seekMap: SeekMap) {
                declaredDurationUs = seekMap.durationUs
                if (seekMap.isSeekable || seekMap.durationUs == C.TIME_UNSET || seekMap.durationUs <= 0L) {
                    hasNativeSeekMap = seekMap.isSeekable
                    output.seekMap(seekMap)
                } else {
                    hasNativeSeekMap = false
                    output.seekMap(CuelessSeekMap())
                }
            }
        })
    }

    override fun seek(position: Long, timeUs: Long) {
        if (!hasNativeSeekMap && position > 0L) {
            pendingAlignPosition = position
            pendingSeekTimeUs = timeUs
        } else {
            pendingAlignPosition = -1L
        }
        delegate.seek(position, timeUs)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val len = input.length
        if (len > 0L) totalLength = len

        if (!hasNativeSeekMap && pendingAlignPosition > 0L && input.position == pendingAlignPosition) {
            val alignedOffset = findClusterNear(input)
            pendingAlignPosition = -1L
            if (alignedOffset > input.position) {
                delegate.seek(alignedOffset, pendingSeekTimeUs)
                seekPosition.position = alignedOffset
                return Extractor.RESULT_SEEK
            }
        }
        return delegate.read(input, seekPosition)
    }

    override fun release() {
        scanScratch = null
        delegate.release()
    }

    private fun findClusterNear(input: ExtractorInput): Long {
        val len = input.length
        val startPos = input.position
        val available = if (len > 0L) (len - startPos).coerceIn(0L, MAX_SCAN_BYTES.toLong()).toInt() else SCAN_CHUNK_BYTES
        if (available < 8) return startPos
        val scratch = scanScratch ?: ByteArray(SCAN_CHUNK_BYTES).also { scanScratch = it }
        input.resetPeekPosition()
        try {
            var scanned = 0
            var carry = 0
            while (scanned < available) {
                val toRead = minOf(SCAN_CHUNK_BYTES - carry, available - scanned)
                if (toRead <= 0) break
                val ok = try {
                    input.peekFully(scratch, carry, toRead, true)
                } catch (_: java.io.EOFException) {
                    false
                }
                if (!ok) break
                val windowLen = carry + toRead
                val found = CuelessMkvSeekPolicy.findClusterMarkerIndex(scratch, windowLen)
                if (found >= 0) {
                    val matchOffset = startPos + (scanned - carry) + found
                    seekIndex.recordCluster(pendingSeekTimeUs, matchOffset)
                    return matchOffset
                }
                carry = 3.coerceAtMost(windowLen)
                System.arraycopy(scratch, windowLen - carry, scratch, 0, carry)
                scanned += toRead
            }
        } finally {
            runCatching { input.resetPeekPosition() }
        }
        return startPos
    }

    private inner class CuelessSeekMap : SeekMap {
        override fun isSeekable(): Boolean = totalLength > 0L && declaredDurationUs > 0L

        override fun getDurationUs(): Long = declaredDurationUs

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            if (!isSeekable) return SeekMap.SeekPoints(SeekPoint.START)
            val estByte = seekIndex.estimateByteOffset(
                targetTimeUs = timeUs,
                durationUs = declaredDurationUs,
                dataStartOffset = DEFAULT_HEADER_SKIP_BYTES,
                totalLengthBytes = totalLength,
            )
            return SeekMap.SeekPoints(SeekPoint(timeUs.coerceIn(0L, declaredDurationUs), estByte))
        }
    }

    companion object {
        private const val SCAN_CHUNK_BYTES = 64 * 1024
        private const val MAX_SCAN_BYTES = 2 * 1024 * 1024
        private const val DEFAULT_HEADER_SKIP_BYTES = 4_096L
    }
}
