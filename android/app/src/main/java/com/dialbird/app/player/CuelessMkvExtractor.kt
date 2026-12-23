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
import java.math.BigInteger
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



    const val DEFAULT_TIMECODE_SCALE_NS = 1_000_000L

    private const val EBML_ID_CLUSTER_TIMECODE = 0xE7
    private const val EBML_ID_SIMPLE_BLOCK = 0xA3
    private const val EBML_ID_BLOCK_GROUP = 0xA0
    private const val EBML_ID_TIMECODE_SCALE = 0x2AD7B1
    private const val MAX_HEADER_CHILDREN_TO_SCAN = 16
    private const val MAX_INFO_CHILDREN_TO_SCAN = 32

    data class SeekPointSample(
        val timeUs: Long,
        val byteOffset: Long,
    )

    private data class EbmlVint(
        val value: Long,
        val length: Int,
        val isUnknownSize: Boolean,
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
        internal fun size(): Int = pointsByTime.size

        @Synchronized
        internal fun recordedTimeUsForOffset(byteOffset: Long): Long? =
            pointsByTime.entries.firstOrNull { it.value == byteOffset }?.key

        @Synchronized
        internal fun floorClusterFor(targetTimeUs: Long): SeekPointSample? {
            val entry = pointsByTime.floorEntry(targetTimeUs.coerceAtLeast(0L)) ?: return null
            return SeekPointSample(timeUs = entry.key, byteOffset = entry.value)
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
    fun findClusterMarkerIndex(buf: ByteArray, length: Int = buf.size, fromIndex: Int = 0): Int {
        val limit = (length - 4).coerceAtMost(buf.size - 4)
        for (i in fromIndex.coerceAtLeast(0)..limit) {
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

    /**
     * Parses the Matroska `Info` (`0x1549A966`) element's `TimecodeScale` (`0x2AD7B1`) child in
     * nanoseconds from [buf], or returns `null` if absent or malformed.
     */
    fun parseInfoTimecodeScaleNs(buf: ByteArray, length: Int = buf.size): Long? {
        val safeLen = length.coerceIn(0, buf.size)
        // Walk only top-level elements and direct Segment children. SeekHead
        // contains Info's ID in a SeekID payload, not an Info element.
        var header = 0
        var limit = safeLen
        var inSegment = false
        var childrenStart = -1
        while (header < limit) {
            val id = readElementIdVint(buf, header, limit) ?: return null
            val size = readDataSizeVint(buf, header + id.length, limit) ?: return null
            val payload = header + id.length + size.length
            val end = if (size.isUnknownSize) limit else minOf(limit.toLong(), payload + size.value).toInt()
            when (id.value) {
                0x18538067L -> {
                    if (inSegment) return null
                    inSegment = true
                    header = payload
                    limit = end
                }
                0x1549A966L -> {
                    childrenStart = payload
                    limit = end
                    break
                }
                else -> header = end
            }
        }
        if (childrenStart < 0) return null
        val infoEnd = limit
        var cursor = childrenStart
        var childrenScanned = 0
        while (cursor < infoEnd && childrenScanned < MAX_INFO_CHILDREN_TO_SCAN) {
            val idVint = readElementIdVint(buf, cursor, infoEnd) ?: break
            val childSize = readDataSizeVint(buf, cursor + idVint.length, infoEnd) ?: break
            if (childSize.isUnknownSize) break
            val payloadStart = cursor + idVint.length + childSize.length
            val payloadEndLong = payloadStart.toLong() + childSize.value
            if (payloadEndLong > infoEnd.toLong()) break
            if (idVint.value.toInt() == EBML_ID_TIMECODE_SCALE) {
                val scale = readUnsignedInt(buf, payloadStart, childSize.value.toInt())
                return scale?.takeIf { it > 0L }
            }
            cursor = payloadEndLong.toInt()
            childrenScanned++
        }
        return null
    }

    /**
     * Parses a Matroska Cluster starting at [clusterOffset] (`1F 43 B6 75`), reading its EBML size
     * VINT and immediate header child `0xE7` (Cluster Timecode), and converts the raw timecode to
     * microseconds using [timecodeScaleNs] (default `1_000_000` ns = 1 ms).
     *
     * Returns `null` if the marker, size VINT, or `0xE7` Timecode child cannot be validly parsed.
     */
    fun parseClusterTimecodeUs(
        buf: ByteArray,
        clusterOffset: Int,
        length: Int = buf.size,
        timecodeScaleNs: Long = DEFAULT_TIMECODE_SCALE_NS,
    ): Long? {
        val safeLen = length.coerceIn(0, buf.size)
        if (clusterOffset < 0 || clusterOffset + 5 > safeLen || timecodeScaleNs <= 0L) return null
        if (buf[clusterOffset] != CLUSTER_ID_0 ||
            buf[clusterOffset + 1] != CLUSTER_ID_1 ||
            buf[clusterOffset + 2] != CLUSTER_ID_2 ||
            buf[clusterOffset + 3] != CLUSTER_ID_3
        ) {
            return null
        }
        val clusterSize = readDataSizeVint(buf, clusterOffset + 4, safeLen) ?: return null
        val childrenStart = clusterOffset + 4 + clusterSize.length
        val clusterEnd = if (clusterSize.isUnknownSize) {
            safeLen
        } else {
            minOf(safeLen.toLong(), childrenStart.toLong() + clusterSize.value).toInt()
        }

        var cursor = childrenStart
        var childrenScanned = 0
        while (cursor < clusterEnd && childrenScanned < MAX_HEADER_CHILDREN_TO_SCAN) {
            val idVint = readElementIdVint(buf, cursor, clusterEnd) ?: return null
            val idInt = idVint.value.toInt()
            if (idInt == EBML_ID_SIMPLE_BLOCK || idInt == EBML_ID_BLOCK_GROUP) {
                return null
            }
            val childSize = readDataSizeVint(buf, cursor + idVint.length, clusterEnd) ?: return null
            if (childSize.isUnknownSize) return null
            val payloadStart = cursor + idVint.length + childSize.length
            val payloadEndLong = payloadStart.toLong() + childSize.value
            if (payloadEndLong > clusterEnd.toLong()) return null

            if (idInt == EBML_ID_CLUSTER_TIMECODE) {
                val rawTimecode = readUnsignedInt(buf, payloadStart, childSize.value.toInt()) ?: return null
                return scaleTimecodeToUs(rawTimecode, timecodeScaleNs)
            }
            cursor = payloadEndLong.toInt()
            childrenScanned++
        }
        return null
    }

    internal fun scaleTimecodeToUs(rawTimecode: Long, timecodeScaleNs: Long): Long? {
        if (rawTimecode < 0L || timecodeScaleNs <= 0L) return null
        if (rawTimecode == 0L) return 0L
        if (timecodeScaleNs == DEFAULT_TIMECODE_SCALE_NS) {
            return if (rawTimecode <= Long.MAX_VALUE / 1_000L) rawTimecode * 1_000L else null
        }
        if (rawTimecode <= Long.MAX_VALUE / timecodeScaleNs) {
            return (rawTimecode * timecodeScaleNs) / 1_000L
        }
        val scaled = BigInteger.valueOf(rawTimecode)
            .multiply(BigInteger.valueOf(timecodeScaleNs))
            .divide(BigInteger.valueOf(1_000L))
        return if (scaled <= BigInteger.valueOf(Long.MAX_VALUE)) scaled.toLong() else null
    }

    private fun readElementIdVint(buf: ByteArray, offset: Int, limit: Int): EbmlVint? {
        if (offset >= limit) return null
        val first = buf[offset].toInt() and 0xFF
        if (first == 0) return null
        val len = Integer.numberOfLeadingZeros(first) - 23
        if (len !in 1..4 || offset + len > limit) return null
        var value = first.toLong()
        for (i in 1 until len) {
            value = (value shl 8) or (buf[offset + i].toLong() and 0xFFL)
        }
        return EbmlVint(value = value, length = len, isUnknownSize = false)
    }

    private fun readDataSizeVint(buf: ByteArray, offset: Int, limit: Int): EbmlVint? {
        if (offset >= limit) return null
        val first = buf[offset].toInt() and 0xFF
        if (first == 0) return null
        val len = Integer.numberOfLeadingZeros(first) - 23
        if (len !in 1..8 || offset + len > limit) return null
        val mask = 0xFF ushr len
        var value = (first and mask).toLong()
        for (i in 1 until len) {
            value = (value shl 8) or (buf[offset + i].toLong() and 0xFFL)
        }
        val unknownSentinel = (1L shl (7 * len)) - 1L
        return EbmlVint(value = value, length = len, isUnknownSize = value == unknownSentinel)
    }

    private fun readUnsignedInt(buf: ByteArray, offset: Int, byteLength: Int): Long? {
        if (byteLength < 0 || byteLength > 8 || offset + byteLength > buf.size) return null
        if (byteLength == 0) return 0L
        if (byteLength == 8 && (buf[offset].toInt() and 0x80) != 0) return null
        var value = 0L
        for (i in 0 until byteLength) {
            value = (value shl 8) or (buf[offset + i].toLong() and 0xFFL)
        }
        return value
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
    private var alignBytesScanned = 0L
    private var alignEstimate = 0L
    private var backwardScanStart = -1L
    private var backwardScanEnd = -1L
    private var backwardScanLimit = 0L
    private var earliestLaterCluster: ClusterMatch? = null
    private var timecodeScaleNs = CuelessMkvSeekPolicy.DEFAULT_TIMECODE_SCALE_NS
    private var timecodeScaleProbed = false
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
        alignBytesScanned = 0L
        backwardScanStart = -1L
        earliestLaterCluster = null
        if (!hasNativeSeekMap && position > 0L) {
            pendingAlignPosition = position
            alignEstimate = position
            pendingSeekTimeUs = timeUs
        } else {
            pendingAlignPosition = -1L
        }
        delegate.seek(position, timeUs)
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val len = input.length
        if (len > 0L) totalLength = len

        if (!timecodeScaleProbed && input.position == 0L) {
            timecodeScaleProbed = true
            probeTimecodeScale(input)
        }

        if (!hasNativeSeekMap && backwardScanStart > 0L && input.position == backwardScanStart) {
            return scanPrecedingWindow(input, seekPosition)
        }

        if (!hasNativeSeekMap && pendingAlignPosition > 0L && input.position == pendingAlignPosition) {
            // M122: Never fall through to delegate.read at an unaligned byte offset when a
            // Cluster marker is not within the first 2 MiB window; keep scanning across windows
            // up to MAX_TOTAL_ALIGN_SCAN_BYTES, then look behind the estimate for the last Cluster,
            // and only then fall back cleanly to a known Cluster / offset 0.
            when (val scan = findClusterNear(input)) {
                is ClusterScanResult.Found -> {
                    pendingAlignPosition = -1L
                    alignBytesScanned = 0L
                    if (scan.match.offset > input.position) {
                        delegate.seek(scan.match.offset, scan.match.timeUs)
                        seekPosition.position = scan.match.offset
                        return Extractor.RESULT_SEEK
                    }
                }
                is ClusterScanResult.Missed -> {
                    alignBytesScanned += scan.bytesScanned.toLong()
                    val reachedEnd = len > 0L && (input.position + scan.bytesScanned.toLong()) >= len
                    if (!reachedEnd && scan.bytesScanned > 3 && alignBytesScanned < MAX_TOTAL_ALIGN_SCAN_BYTES) {
                        val nextPos = input.position + (scan.bytesScanned - 3).toLong()
                        pendingAlignPosition = nextPos
                        seekPosition.position = nextPos
                        return Extractor.RESULT_SEEK
                    }
                    pendingAlignPosition = -1L
                    alignBytesScanned = 0L
                    // A target inside the final Cluster estimates past its header. Clusters at or
                    // before the recorded floor cannot improve on it, so never scan behind that.
                    backwardScanLimit = maxOf(
                        DEFAULT_HEADER_SKIP_BYTES,
                        alignEstimate - MAX_BACKWARD_SCAN_BYTES,
                        seekIndex.floorClusterFor(pendingSeekTimeUs)?.byteOffset ?: 0L,
                    )
                    return seekToPrecedingWindow(alignEstimate, seekPosition)
                }
            }
        }
        return delegate.read(input, seekPosition)
    }

    /** Requests the window ending at [windowEnd], or the best fallback once the limit is reached. */
    private fun seekToPrecedingWindow(windowEnd: Long, seekPosition: PositionHolder): Int {
        if (windowEnd > backwardScanLimit) {
            backwardScanEnd = windowEnd
            backwardScanStart = maxOf(backwardScanLimit, windowEnd - MAX_SCAN_BYTES)
            seekPosition.position = backwardScanStart
            return Extractor.RESULT_SEEK
        }
        val recorded = seekIndex.floorClusterFor(pendingSeekTimeUs)
        val later = earliestLaterCluster
        if (later != null && later.offset > (recorded?.byteOffset ?: 0L)) {
            seekIndex.recordCluster(later.timeUs, later.offset)
            return resumeAt(later.offset, later.timeUs, seekPosition)
        }
        return resumeAt(recorded?.byteOffset ?: 0L, recorded?.timeUs ?: 0L, seekPosition)
    }

    private fun scanPrecedingWindow(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val windowStart = backwardScanStart
        val windowEnd = backwardScanEnd
        // Read slightly past the window so a Cluster header straddling its end still parses.
        val wanted = windowEnd - windowStart + CLUSTER_HEADER_PEEK_BYTES
        val available = if (input.length > 0L) minOf(wanted, input.length - windowStart) else wanted
        var floor: ClusterMatch? = null
        scanClusters(input, available.toInt()) { match ->
            if (match.offset < windowEnd) {
                if (match.timeUs <= pendingSeekTimeUs) {
                    floor = match
                } else if (match.offset < (earliestLaterCluster?.offset ?: Long.MAX_VALUE)) {
                    earliestLaterCluster = match
                }
            }
            false
        }
        return floor?.let { match ->
            seekIndex.recordCluster(match.timeUs, match.offset)
            resumeAt(match.offset, match.timeUs, seekPosition)
        } ?: seekToPrecedingWindow(windowStart, seekPosition)
    }

    private fun resumeAt(offset: Long, timeUs: Long, seekPosition: PositionHolder): Int {
        backwardScanStart = -1L
        earliestLaterCluster = null
        delegate.seek(offset, timeUs)
        seekPosition.position = offset
        return Extractor.RESULT_SEEK
    }

    override fun release() {
        scanScratch = null
        delegate.release()
    }

    private data class ClusterMatch(
        val offset: Long,
        val timeUs: Long,
    )

    private sealed interface ClusterScanResult {
        data class Found(val match: ClusterMatch) : ClusterScanResult
        data class Missed(val bytesScanned: Int) : ClusterScanResult
    }

    private fun probeTimecodeScale(input: ExtractorInput) {
        val len = input.length
        val available = if (len > 0L) len.coerceAtMost(INFO_PROBE_BYTES.toLong()).toInt() else INFO_PROBE_BYTES
        if (available < 16) return
        val scratch = scanScratch ?: ByteArray(SCAN_CHUNK_BYTES).also { scanScratch = it }
        val probeLen = available.coerceAtMost(scratch.size)
        input.resetPeekPosition()
        try {
            val ok = try {
                input.peekFully(scratch, 0, probeLen, true)
            } catch (_: java.io.EOFException) {
                false
            }
            if (ok) {
                CuelessMkvSeekPolicy.parseInfoTimecodeScaleNs(scratch, probeLen)?.let { scale ->
                    timecodeScaleNs = scale
                }
            }
        } finally {
            runCatching { input.resetPeekPosition() }
        }
    }

    private fun findClusterNear(input: ExtractorInput): ClusterScanResult {
        val len = input.length
        val startPos = input.position
        val available = if (len > 0L) (len - startPos).coerceIn(0L, MAX_SCAN_BYTES.toLong()).toInt() else SCAN_CHUNK_BYTES
        if (available < 8) return ClusterScanResult.Missed(0)
        var match: ClusterMatch? = null
        val scanned = scanClusters(input, available) { candidate ->
            match = candidate
            true
        }
        return match?.let { found ->
            seekIndex.recordCluster(found.timeUs, found.offset)
            ClusterScanResult.Found(found)
        } ?: ClusterScanResult.Missed(scanned)
    }

    /**
     * Peeks up to [available] bytes and reports each Cluster with a verified 0xE7 timestamp in
     * file order until [onCluster] returns true. Returns the number of bytes scanned.
     */
    private fun scanClusters(
        input: ExtractorInput,
        available: Int,
        onCluster: (ClusterMatch) -> Boolean,
    ): Int {
        val startPos = input.position
        val scratch = scanScratch ?: ByteArray(SCAN_CHUNK_BYTES).also { scanScratch = it }
        input.resetPeekPosition()
        var scanned = 0
        try {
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
                var found = CuelessMkvSeekPolicy.findClusterMarkerIndex(scratch, windowLen)
                while (found >= 0) {
                    val matchOffset = startPos + (scanned - carry) + found
                    val actualTimeUs = parseClusterTimecodeFromWindow(
                        input = input,
                        scratch = scratch,
                        found = found,
                        windowLen = windowLen,
                        remainingAfterWindow = (available - (scanned + toRead)).coerceAtLeast(0),
                    )
                    // Only report verified EBML 0xE7 Cluster timestamps; never poison the index
                    // with the guessed pendingSeekTimeUs when 0xE7 cannot be parsed.
                    if (actualTimeUs != null && onCluster(ClusterMatch(offset = matchOffset, timeUs = actualTimeUs))) {
                        return scanned + toRead
                    }
                    if (windowLen - found < CLUSTER_HEADER_PEEK_BYTES) {
                        input.resetPeekPosition()
                        input.advancePeekPosition(scanned + toRead)
                    }
                    found = CuelessMkvSeekPolicy.findClusterMarkerIndex(scratch, windowLen, found + 4)
                }
                carry = 3.coerceAtMost(windowLen)
                System.arraycopy(scratch, windowLen - carry, scratch, 0, carry)
                scanned += toRead
            }
        } finally {
            runCatching { input.resetPeekPosition() }
        }
        return scanned
    }

    private fun parseClusterTimecodeFromWindow(
        input: ExtractorInput,
        scratch: ByteArray,
        found: Int,
        windowLen: Int,
        remainingAfterWindow: Int,
    ): Long? {
        val bytesInWindow = windowLen - found
        if (bytesInWindow >= CLUSTER_HEADER_PEEK_BYTES || remainingAfterWindow <= 0) {
            return CuelessMkvSeekPolicy.parseClusterTimecodeUs(
                buf = scratch,
                clusterOffset = found,
                length = windowLen,
                timecodeScaleNs = timecodeScaleNs,
            )
        }
        val extraNeeded = minOf(CLUSTER_HEADER_PEEK_BYTES - bytesInWindow, remainingAfterWindow)
        val headerBuf = ByteArray(bytesInWindow + extraNeeded)
        System.arraycopy(scratch, found, headerBuf, 0, bytesInWindow)
        val extraRead = try {
            if (input.peekFully(headerBuf, bytesInWindow, extraNeeded, true)) extraNeeded else 0
        } catch (_: java.io.EOFException) {
            0
        }
        return CuelessMkvSeekPolicy.parseClusterTimecodeUs(
            buf = headerBuf,
            clusterOffset = 0,
            length = bytesInWindow + extraRead,
            timecodeScaleNs = timecodeScaleNs,
        )
    }

    private inner class CuelessSeekMap : SeekMap {
        override fun isSeekable(): Boolean = totalLength > 0L && declaredDurationUs > 0L

        override fun getDurationUs(): Long = declaredDurationUs

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            // M122: Always seek directly to offset 0 when targeting the start of the stream so
            // large pre-cluster font/attachment headers never trigger an unaligned seek scan.
            if (!isSeekable || timeUs <= 0L) return SeekMap.SeekPoints(SeekPoint.START)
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
        private const val MAX_TOTAL_ALIGN_SCAN_BYTES = 32L * 1024L * 1024L
        private const val MAX_BACKWARD_SCAN_BYTES = 16L * 1024L * 1024L
        private const val INFO_PROBE_BYTES = 16 * 1024
        private const val CLUSTER_HEADER_PEEK_BYTES = 64
        private const val DEFAULT_HEADER_SKIP_BYTES = 4_096L
    }
}
