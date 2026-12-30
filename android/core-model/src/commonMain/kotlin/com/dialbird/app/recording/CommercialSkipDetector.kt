package com.dialbird.app.recording

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class AdBreakMarker(
    val startMs: Long,
    val endMs: Long,
    val source: String = SOURCE_SCTE35,
    /**
     * Optional 0-based recording part index (`M05`). When non-null, [startMs] and [endMs] are
     * relative to that part's own media timeline and are resolved against cumulative preceding
     * part durations once known; when null, legacy cumulative timeline milliseconds are assumed.
     */
    val partIndex: Int? = null,
) {
    val durationMs: Long
        get() = (endMs - startMs).coerceAtLeast(0L)

    companion object {
        const val SOURCE_SCTE35 = "scte35"
    }
}

object CommercialSkipMarkers {
    private const val MAX_MARKERS = 128
    private const val MIN_BREAK_MS = 10_000L
    private const val MAX_BREAK_MS = 600_000L
    private const val PROMPT_TAIL_GUARD_MS = 1_500L
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(markers: List<AdBreakMarker>): String? {
        val cleaned = normalize(markers)
        if (cleaned.isEmpty()) return null
        return json.encodeToString(cleaned)
    }

    fun decode(rawJson: String?): List<AdBreakMarker> {
        val raw = rawJson?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        val parsed = runCatching { json.decodeFromString<List<AdBreakMarker>>(raw) }.getOrNull()
            ?: return emptyList()
        return normalize(parsed)
    }

    fun normalize(markers: List<AdBreakMarker>): List<AdBreakMarker> {
        if (markers.isEmpty()) return emptyList()
        val valid = markers
            .filter { it.startMs >= 0L && it.endMs > it.startMs && (it.endMs - it.startMs) in MIN_BREAK_MS..MAX_BREAK_MS }
            .sortedWith(compareBy<AdBreakMarker>({ it.partIndex ?: -1 }, { it.startMs }))
        if (valid.isEmpty()) return emptyList()
        val merged = ArrayList<AdBreakMarker>(valid.size)
        for (m in valid) {
            val prev = merged.lastOrNull()
            if (prev != null && prev.partIndex == m.partIndex && m.startMs <= prev.endMs + 2_000L) {
                val combinedEnd = maxOf(prev.endMs, m.endMs)
                if (combinedEnd - prev.startMs <= MAX_BREAK_MS) {
                    merged[merged.lastIndex] = prev.copy(endMs = combinedEnd)
                    continue
                }
                if (m.startMs < prev.endMs) {
                    val clampedStart = prev.endMs
                    if (m.endMs - clampedStart < MIN_BREAK_MS) continue
                    if (merged.size < MAX_MARKERS) {
                        merged.add(m.copy(startMs = clampedStart))
                    }
                    continue
                }
            }
            if (merged.size < MAX_MARKERS) {
                merged.add(m)
            }
        }
        return merged
    }

    /**
     * Resolves mixed legacy cumulative and part-anchored (`partIndex != null`) markers onto the
     * cumulative playback timeline (`M05`). Any part-anchored marker whose preceding part start
     * offset is unknown (`partStartOffsetsMs.getOrNull(partIndex) == null`) is withheld until
     * the anchor duration is known so auto-skip never jumps into programme content.
     */
    fun resolveForTimeline(
        markers: List<AdBreakMarker>,
        partStartOffsetsMs: List<Long?>,
    ): List<AdBreakMarker> {
        if (markers.isEmpty()) return emptyList()
        val resolved = ArrayList<AdBreakMarker>(markers.size)
        for (m in markers) {
            val idx = m.partIndex
            if (idx == null) {
                resolved.add(m)
            } else {
                val offset = partStartOffsetsMs.getOrNull(idx) ?: continue
                resolved.add(
                    m.copy(
                        startMs = offset + m.startMs,
                        endMs = offset + m.endMs,
                        partIndex = null,
                    ),
                )
            }
        }
        return normalize(resolved)
    }

    fun findActiveBreak(markers: List<AdBreakMarker>, positionMs: Long): AdBreakMarker? {
        if (markers.isEmpty() || positionMs < 0L) return null
        return markers.firstOrNull { marker ->
            positionMs >= marker.startMs && positionMs < (marker.endMs - PROMPT_TAIL_GUARD_MS)
        }
    }
}

/**
 * Zero-allocation-per-packet 188-byte MPEG-TS SCTE-35 (`table_id = 0xFC`) cue detector.
 * Inspects PAT (PID 0x0000) -> PMT (`stream_type = 0x86` or `CUEI` descriptor) -> SCTE-35
 * `splice_insert` (`0x05`) and `time_signal` (`0x06` + `CUEI` `segmentation_descriptor`) cues,
 * using the 90 kHz PES PTS timeline (with wall-clock fallback) and `splice_time` PTS offsets
 * to record commercial break intervals relative to capture start.
 */
class Scte35TsScanner(
    private val startElapsedMs: Long,
) {
    private val packetBuf = ByteArray(TS_PACKET_SIZE)
    private var packetFill = 0
    private var synced = false
    private var pmtPids = IntArray(4)
    private var pmtPidCount = 0
    private var parsedPmt = false
    private var scte35Pids = IntArray(4)
    private var scte35PidCount = 0
    private val markers = ArrayList<AdBreakMarker>()
    private data class Segment(val startMs: Long, val plannedEndMs: Long?) {
        fun marker(endMs: Long) = AdBreakMarker(startMs, plannedEndMs?.coerceAtMost(endMs) ?: endMs, AdBreakMarker.SOURCE_SCTE35)
    }
    private val segments = mutableMapOf<Pair<Long, Int>, Segment>()
    private var sawPts = false
    private var activeBreakStartMs: Long? = null
    private var activePlannedEndMs: Long? = null
    private var activeEventId: Long? = null
    private var baseMediaMs: Long = 0L
    private var elapsedPts90k: Long = 0L
    private var latestPts90k: Long = NO_PTS
    private var lastPtsElapsedMs: Long = startElapsedMs
    private var scteAssemblers: Array<SectionAssembler>? = null
    private var activeAssemblerCount = 0

    private class SectionAssembler {
        var pid: Int = -1
        var tableId: Int = -1
        val buf = ByteArray(MAX_SCTE35_SECTION_BYTES)
        var len = 0
        var expectedLen = -1
        var lastCc = -1

        fun reset() {
            pid = -1
            tableId = -1
            len = 0
            expectedLen = -1
            lastCc = -1
        }
    }

    private fun findActiveAssembler(pid: Int): SectionAssembler? {
        val pool = scteAssemblers ?: return null
        for (slot in pool) {
            if (slot.pid == pid) return slot
        }
        return null
    }

    private fun obtainAssembler(pid: Int, tableId: Int): SectionAssembler? {
        val pool = scteAssemblers ?: Array(MAX_SCTE35_ASSEMBLERS) { SectionAssembler() }.also {
            scteAssemblers = it
        }
        for (slot in pool) {
            if (slot.pid == pid) {
                slot.tableId = tableId
                slot.len = 0
                slot.expectedLen = -1
                return slot
            }
        }
        for (slot in pool) {
            if (slot.pid < 0) {
                slot.pid = pid
                slot.tableId = tableId
                slot.len = 0
                slot.expectedLen = -1
                activeAssemblerCount++
                return slot
            }
        }
        return null
    }

    private fun resetAssembler(asm: SectionAssembler) {
        if (asm.pid >= 0) {
            asm.reset()
            activeAssemblerCount = (activeAssemblerCount - 1).coerceAtLeast(0)
        }
    }

    private fun clearAssemblers() {
        val pool = scteAssemblers ?: return
        for (slot in pool) slot.reset()
        activeAssemblerCount = 0
    }

    private fun containsPid(arr: IntArray, count: Int, pid: Int): Boolean {
        for (i in 0 until count) {
            if (arr[i] == pid) return true
        }
        return false
    }

    private fun addPmtPid(pid: Int) {
        if (containsPid(pmtPids, pmtPidCount, pid)) return
        if (pmtPidCount == pmtPids.size) {
            if (pmtPidCount >= 64) return
            pmtPids = pmtPids.copyOf(pmtPids.size * 2)
        }
        pmtPids[pmtPidCount++] = pid
    }

    private fun addScte35Pid(pid: Int) {
        if (containsPid(scte35Pids, scte35PidCount, pid)) return
        if (scte35PidCount == scte35Pids.size) {
            if (scte35PidCount >= 64) return
            scte35Pids = scte35Pids.copyOf(scte35Pids.size * 2)
        }
        scte35Pids[scte35PidCount++] = pid
    }

    fun onDiscontinuity(nowElapsedMs: Long) {
        baseMediaMs = currentMediaTimeMs(nowElapsedMs)
        // A missing return cue must never carry a commercial across a gap in the recording.
        activeBreakStartMs?.let { start ->
            activePlannedEndMs?.let { end -> appendMarker(Segment(start, end).marker(baseMediaMs)) }
        }
        activeBreakStartMs = null
        activePlannedEndMs = null
        activeEventId = null
        segments.values.filter { it.plannedEndMs != null }.forEach { appendMarker(it.marker(baseMediaMs)) }
        segments.clear()
        elapsedPts90k = 0L
        latestPts90k = NO_PTS
        lastPtsElapsedMs = nowElapsedMs
        packetFill = 0
        synced = false
        parsedPmt = false
        pmtPidCount = 0
        scte35PidCount = 0
        clearAssemblers()
    }

    fun feed(data: ByteArray, offset: Int, length: Int, nowElapsedMs: Long) {
        if (length <= 0) return
        require(offset >= 0 && length <= data.size - offset) {
            "Invalid buffer slice offset=$offset length=$length size=${data.size}"
        }
        var pos = offset
        val limit = offset + length
        while (pos < limit) {
            if (packetFill == 0) {
                if (synced && (data[pos].toInt() and 0xFF) != TS_SYNC_BYTE) {
                    synced = false
                }
                if (!synced) {
                    var found = -1
                    var i = pos
                    while (i < limit) {
                        if ((data[i].toInt() and 0xFF) == TS_SYNC_BYTE) {
                            if (i + TS_PACKET_SIZE < limit) {
                                if ((data[i + TS_PACKET_SIZE].toInt() and 0xFF) == TS_SYNC_BYTE) {
                                    synced = true
                                    found = i
                                    break
                                }
                            } else {
                                // Not enough remaining bytes in this chunk for a 2-packet lookahead
                                // (e.g. single 188-byte packet feeds): accept candidate sync byte.
                                found = i
                                break
                            }
                        }
                        i++
                    }
                    if (found < 0) break
                    pos = found
                }
            }
            val need = TS_PACKET_SIZE - packetFill
            val copyLen = minOf(need, limit - pos)
            data.copyInto(packetBuf, destinationOffset = packetFill, startIndex = pos, endIndex = pos + copyLen)
            packetFill += copyLen
            pos += copyLen
            if (packetFill == TS_PACKET_SIZE) {
                packetFill = 0
                if (!synced && pos < limit) {
                    if ((data[pos].toInt() and 0xFF) == TS_SYNC_BYTE) {
                        synced = true
                    } else {
                        // False sync across chunk boundary; discard bogus packet and resync.
                        continue
                    }
                }
                inspectPacket(packetBuf, nowElapsedMs)
            }
        }
    }

    private fun currentMediaTimeMs(nowElapsedMs: Long): Long {
        if (latestPts90k != NO_PTS) {
            return baseMediaMs + elapsedPts90k / 90L
        }
        if (sawPts) return baseMediaMs
        return maxOf(baseMediaMs, (nowElapsedMs - startElapsedMs).coerceAtLeast(0L))
    }

    private fun resolveCueTimeMs(splicePts90k: Long?, ptsAdjustment90k: Long, nowElapsedMs: Long): Long {
        val fallbackMs = currentMediaTimeMs(nowElapsedMs)
        val cur = latestPts90k
        if (cur == NO_PTS) return fallbackMs
        val rawPts = splicePts90k ?: return fallbackMs
        val adjustedPts = (rawPts + ptsAdjustment90k) and PTS_MASK
        val fwdTicks = (adjustedPts - cur) and PTS_MASK
        val signedDeltaTicks = if (fwdTicks < (PTS_MODULO ushr 1)) fwdTicks else fwdTicks - PTS_MODULO
        val cuePts90k = elapsedPts90k + signedDeltaTicks
        if (cuePts90k < 0L) return fallbackMs
        val cueMs = baseMediaMs + cuePts90k / 90L
        // Accept splice_time within [-30s, +120s] of current PES timeline (typical SCTE-35 pre-roll is 4-8s).
        return if (cueMs in (fallbackMs - 30_000L).coerceAtLeast(0L)..(fallbackMs + 120_000L)) {
            cueMs
        } else {
            fallbackMs
        }
    }

    fun snapshotMarkers(nowElapsedMs: Long): List<AdBreakMarker> {
        val copy = ArrayList<AdBreakMarker>(markers.size + 1)
        copy.addAll(markers)
        for (segment in segments.values) copy.add(segment.marker(currentMediaTimeMs(nowElapsedMs)))
        val openStart = activeBreakStartMs
        if (openStart != null) {
            val relNow = currentMediaTimeMs(nowElapsedMs).coerceAtLeast(openStart)
            val end = activePlannedEndMs?.coerceAtMost(relNow) ?: relNow
            if (end - openStart >= 10_000L) {
                copy.add(AdBreakMarker(openStart, end, AdBreakMarker.SOURCE_SCTE35))
            }
        }
        return CommercialSkipMarkers.normalize(copy)
    }

    fun finish(endElapsedMs: Long): List<AdBreakMarker> {
        for (segment in segments.values) appendMarker(segment.marker(currentMediaTimeMs(endElapsedMs)))
        segments.clear()
        val openStart = activeBreakStartMs
        if (openStart != null) {
            val relEnd = currentMediaTimeMs(endElapsedMs).coerceAtLeast(openStart)
            val resolvedEnd = activePlannedEndMs?.coerceAtMost(relEnd) ?: relEnd
            if (resolvedEnd - openStart >= 10_000L) {
                appendMarker(AdBreakMarker(openStart, resolvedEnd, AdBreakMarker.SOURCE_SCTE35))
            }
            activeBreakStartMs = null
            activePlannedEndMs = null
            activeEventId = null
        }
        return CommercialSkipMarkers.normalize(markers)
    }

    private fun appendMarker(marker: AdBreakMarker) {
        if (marker.durationMs < 10_000L) return
        if (markers.size >= MAX_INTERMEDIATE_MARKERS) {
            val compacted = CommercialSkipMarkers.normalize(markers)
            markers.clear()
            markers.addAll(compacted)
            if (markers.size >= MAX_INTERMEDIATE_MARKERS) return
        }
        markers.add(marker)
    }

    private fun inspectPacket(pkt: ByteArray, nowElapsedMs: Long) {
        val b1 = pkt[1].toInt() and 0xFF
        val b2 = pkt[2].toInt() and 0xFF
        val b3 = pkt[3].toInt() and 0xFF
        if ((b1 and 0x80) != 0) return // transport_error_indicator
        val pusi = (b1 and 0x40) != 0
        val pid = ((b1 and 0x1F) shl 8) or b2
        val afc = (b3 ushr 4) and 0x03
        if ((afc and 0x01) == 0) return // no payload
        val cc = b3 and 0x0F
        var payloadOffset = 4
        if ((afc and 0x02) != 0) {
            val adaptLen = pkt[4].toInt() and 0xFF
            payloadOffset = 5 + adaptLen
        }
        if (payloadOffset >= TS_PACKET_SIZE) return
        if (!pusi) {
            if (activeAssemblerCount == 0) return
            val asm = findActiveAssembler(pid) ?: return
            if (cc == asm.lastCc) return
            if (((asm.lastCc + 1) and 0x0F) != cc) {
                resetAssembler(asm)
                return
            }
            asm.lastCc = cc
            appendAndMaybeParseSection(asm, pkt, payloadOffset, TS_PACKET_SIZE, nowElapsedMs)
            return
        }

        // Track 90 kHz PES PTS clock from audio/video PES headers (start code 0x00 0x00 0x01, stream_id 0xC0..0xEF).
        if (payloadOffset + 14 <= TS_PACKET_SIZE &&
            pkt[payloadOffset] == 0.toByte() &&
            pkt[payloadOffset + 1] == 0.toByte() &&
            pkt[payloadOffset + 2] == 1.toByte()
        ) {
            val streamId = pkt[payloadOffset + 3].toInt() and 0xFF
            if (streamId in 0xC0..0xEF) {
                val ptsDtsFlags = pkt[payloadOffset + 7].toInt() and 0xC0
                val pesHeaderDataLen = pkt[payloadOffset + 8].toInt() and 0xFF
                if ((ptsDtsFlags == 0x80 || ptsDtsFlags == 0xC0) && pesHeaderDataLen >= 5) {
                    val pts = parsePesPts90k(pkt, payloadOffset + 9, ptsDtsFlags)
                    if (pts != NO_PTS) {
                        sawPts = true
                        val prevLatest = latestPts90k
                        if (prevLatest == NO_PTS) {
                            elapsedPts90k = 0L
                            latestPts90k = pts
                            lastPtsElapsedMs = nowElapsedMs
                        } else {
                            val fwdTicks = (pts - prevLatest) and PTS_MASK
                            val wallStepMs = (nowElapsedMs - lastPtsElapsedMs).coerceAtLeast(0L)
                            if (fwdTicks >= (PTS_MODULO ushr 1)) {
                                val backTicks = (prevLatest - pts) and PTS_MASK
                                if (backTicks > 5L * 90_000L) {
                                    // True backwards PTS reset (e.g. splicer/failover clock reset); re-anchor monotonically.
                                    baseMediaMs = currentMediaTimeMs(nowElapsedMs) + wallStepMs.coerceAtMost(60_000L)
                                    elapsedPts90k = 0L
                                    latestPts90k = pts
                                    lastPtsElapsedMs = nowElapsedMs
                                }
                            } else {
                                val fwdMs = fwdTicks / 90L
                                if (fwdMs > 300_000L && fwdMs > wallStepMs + 60_000L) {
                                    // Massive forward PTS jump (e.g. unannounced upstream failover to another clock).
                                    baseMediaMs = currentMediaTimeMs(nowElapsedMs) + wallStepMs.coerceAtMost(60_000L)
                                    elapsedPts90k = 0L
                                    latestPts90k = pts
                                    lastPtsElapsedMs = nowElapsedMs
                                } else {
                                    // Accumulate 64-bit 90 kHz ticks monotonically so streams >13.25h never wrap back to 0.
                                    elapsedPts90k += fwdTicks
                                    latestPts90k = pts
                                    lastPtsElapsedMs = nowElapsedMs
                                }
                            }
                        }
                    }
                }
            }
            return
        }

        val pointer = pkt[payloadOffset].toInt() and 0xFF
        val pointerEnd = minOf(TS_PACKET_SIZE, payloadOffset + 1 + pointer)
        if (activeAssemblerCount > 0) {
            findActiveAssembler(pid)?.let { asm ->
                // Ignore duplicate TS PUSI packets carrying the same continuity counter so active partial assembly survives.
                if (cc == asm.lastCc) return
                if (pointer > 0 && ((asm.lastCc + 1) and 0x0F) == cc) {
                    asm.lastCc = cc
                    appendAndMaybeParseSection(asm, pkt, payloadOffset + 1, pointerEnd, nowElapsedMs)
                }
                if (asm.pid == pid) resetAssembler(asm)
            }
        }
        var secStart = payloadOffset + 1 + pointer
        while (secStart < TS_PACKET_SIZE) {
            val tableId = pkt[secStart].toInt() and 0xFF
            if (tableId == 0xFF) break
            val shouldParse = when {
                pid == 0x0000 && tableId == 0x00 -> true
                tableId == 0x02 && containsPid(pmtPids, pmtPidCount, pid) -> true
                tableId == 0xFC && (containsPid(scte35Pids, scte35PidCount, pid) || (!parsedPmt && scte35PidCount == 0 && pid >= 0x0020)) -> true
                else -> false
            }

            if (secStart + 3 <= TS_PACKET_SIZE) {
                val secLen = (((pkt[secStart + 1].toInt() and 0x0F) shl 8) or (pkt[secStart + 2].toInt() and 0xFF))
                val totalLen = 3 + secLen
                if (totalLen > MAX_SCTE35_SECTION_BYTES) break
                if (secStart + totalLen <= TS_PACKET_SIZE) {
                    if (shouldParse) {
                        dispatchSection(tableId, pkt, secStart, secStart + totalLen, nowElapsedMs)
                    }
                    secStart += totalLen
                } else {
                    if (shouldParse) {
                        val asm = obtainAssembler(pid, tableId) ?: break
                        asm.lastCc = cc
                        asm.expectedLen = totalLen
                        val copyLen = TS_PACKET_SIZE - secStart
                        pkt.copyInto(asm.buf, destinationOffset = 0, startIndex = secStart, endIndex = TS_PACKET_SIZE)
                        asm.len = copyLen
                    }
                    break
                }
            } else {
                if (shouldParse) {
                    val asm = obtainAssembler(pid, tableId) ?: break
                    asm.lastCc = cc
                    asm.expectedLen = -1
                    val copyLen = TS_PACKET_SIZE - secStart
                    pkt.copyInto(asm.buf, destinationOffset = 0, startIndex = secStart, endIndex = TS_PACKET_SIZE)
                    asm.len = copyLen
                }
                break
            }
        }
    }

    private fun dispatchSection(
        tableId: Int,
        buf: ByteArray,
        secStart: Int,
        bufLimit: Int,
        nowElapsedMs: Long,
    ) {
        when (tableId) {
            0x00 -> if (verifyMpeg2PsiCrc32(buf, secStart, bufLimit)) parsePat(buf, secStart, bufLimit)
            0x02 -> if (verifyMpeg2PsiCrc32(buf, secStart, bufLimit)) parsePmt(buf, secStart, bufLimit)
            0xFC -> if (verifyMpeg2PsiCrc32(buf, secStart, bufLimit)) parseScte35(buf, secStart, bufLimit, nowElapsedMs)
        }
    }

    private fun appendAndMaybeParseSection(
        asm: SectionAssembler,
        src: ByteArray,
        start: Int,
        end: Int,
        nowElapsedMs: Long,
    ) {
        val avail = end - start
        if (avail <= 0) return
        val copyLen = minOf(avail, MAX_SCTE35_SECTION_BYTES - asm.len)
        if (copyLen > 0) {
            src.copyInto(asm.buf, destinationOffset = asm.len, startIndex = start, endIndex = start + copyLen)
            asm.len += copyLen
        }
        if (asm.expectedLen < 0 && asm.len >= 3) {
            val secLen = (((asm.buf[1].toInt() and 0x0F) shl 8) or (asm.buf[2].toInt() and 0xFF))
            val totalLen = 3 + secLen
            if (totalLen > MAX_SCTE35_SECTION_BYTES) {
                resetAssembler(asm)
                return
            }
            asm.expectedLen = totalLen
        }
        if (asm.expectedLen > 0 && asm.len >= asm.expectedLen) {
            val totalLen = asm.expectedLen
            dispatchSection(asm.tableId, asm.buf, 0, totalLen, nowElapsedMs)
            resetAssembler(asm)
        } else if (asm.len >= MAX_SCTE35_SECTION_BYTES) {
            resetAssembler(asm)
        }
    }

    private fun parsePesPts90k(pkt: ByteArray, o: Int, ptsDtsFlags: Int): Long {
        if (o + 5 > TS_PACKET_SIZE) return NO_PTS
        val p0 = pkt[o].toInt() and 0xFF
        val p1 = pkt[o + 1].toInt() and 0xFF
        val p2 = pkt[o + 2].toInt() and 0xFF
        val p3 = pkt[o + 3].toInt() and 0xFF
        val p4 = pkt[o + 4].toInt() and 0xFF
        // Validate ISO/IEC 13818-1 PTS top nibble (`0010` for PTS-only, `0011` for PTS+DTS) and marker bits.
        val expectedTopNibble = if (ptsDtsFlags == 0xC0) 0x30 else 0x20
        if ((p0 and 0xF0) != expectedTopNibble) return NO_PTS
        if ((p0 and 0x01) == 0 || (p2 and 0x01) == 0 || (p4 and 0x01) == 0) return NO_PTS
        val b32to30 = ((p0 ushr 1) and 0x07).toLong() shl 30
        val b29to22 = p1.toLong() shl 22
        val b21to15 = ((p2 ushr 1) and 0x7F).toLong() shl 15
        val b14to7 = p3.toLong() shl 7
        val b6to0 = ((p4 ushr 1) and 0x7F).toLong()
        return (b32to30 or b29to22 or b21to15 or b14to7 or b6to0) and PTS_MASK
    }

    private fun parseSpliceTimePts90k(pkt: ByteArray, cursor: Int, secEnd: Int): Pair<Long?, Int>? {
        if (cursor >= secEnd) return null
        val timeSpecified = (pkt[cursor].toInt() and 0x80) != 0
        if (!timeSpecified) return null to (cursor + 1)
        if (cursor + 5 > secEnd) return null
        val p0 = pkt[cursor].toLong() and 0x01L
        val p1 = pkt[cursor + 1].toLong() and 0xFFL
        val p2 = pkt[cursor + 2].toLong() and 0xFFL
        val p3 = pkt[cursor + 3].toLong() and 0xFFL
        val p4 = pkt[cursor + 4].toLong() and 0xFFL
        val pts = ((p0 shl 32) or (p1 shl 24) or (p2 shl 16) or (p3 shl 8) or p4) and PTS_MASK
        return pts to (cursor + 5)
    }

    internal fun recordSegmentation(eventId: Long, type: Int, cueMs: Long, durationMs: Long?) {
        when (type) {
            0x22, 0x30, 0x32, 0x34, 0x36 -> {
                val key = eventId to type
                // Splice times may lead the media clock by 120 s or trail it by 30 s.
                // Keep that window for out-of-order ends and cancellations. A fresh
                // start reusing a completed ID must also get its own tracking slot.
                val pending = segments.iterator()
                while (pending.hasNext()) {
                    val (id, segment) = pending.next()
                    val end = segment.plannedEndMs ?: continue
                    if (end <= cueMs && (id == key || cueMs - end >= 150_000L)) {
                        appendMarker(segment.marker(end))
                        pending.remove()
                    }
                }
                val existing = segments[key]
                if (existing == null && segments.size >= 64) return
                segments[key] = Segment(
                    existing?.startMs ?: cueMs,
                    existing?.plannedEndMs ?: durationMs?.let { cueMs + it },
                )
            }
            0x23, 0x31, 0x33, 0x35, 0x37 -> {
                val key = eventId to (type - 1)
                val segment = segments[key] ?: return
                if (cueMs <= segment.startMs) return // Late end for a previous use of this ID.
                segments.remove(key)
                appendMarker(segment.marker(cueMs))
                if (type == 0x23) {
                    val end = segment.plannedEndMs?.coerceAtMost(cueMs) ?: cueMs
                    val nested = segments.filter { (key, child) ->
                        key.second != 0x22 && child.startMs in segment.startMs..end
                    }
                    for ((key, child) in nested) {
                        appendMarker(child.marker(end))
                        segments.remove(key)
                    }
                }
            }
        }
    }

    private fun cancelActiveBreak(eventId: Long) {
        if (activeBreakStartMs != null && (activeEventId == null || activeEventId == eventId)) {
            activeBreakStartMs = null
            activePlannedEndMs = null
            activeEventId = null
        }
    }

    private fun recordTransition(
        outOfNetwork: Boolean,
        cueTimeMs: Long,
        breakDurationMs: Long?,
        eventId: Long? = null,
    ) {
        if (outOfNetwork) {
            val prevStart = activeBreakStartMs
            if (prevStart != null) {
                val elapsed = cueTimeMs - prevStart
                if (elapsed >= 10_000L) {
                    val closedEnd = activePlannedEndMs?.coerceAtMost(cueTimeMs) ?: cueTimeMs
                    if (closedEnd - prevStart >= 10_000L) {
                        appendMarker(AdBreakMarker(prevStart, closedEnd, AdBreakMarker.SOURCE_SCTE35))
                    }
                    activeBreakStartMs = cueTimeMs
                    activePlannedEndMs = breakDurationMs?.let { cueTimeMs + it }
                    activeEventId = eventId
                } else {
                    // Repeated SCTE-35 out-of-network pre-roll cue for the same break:
                    // preserve the earliest break start and retain/extend the planned end.
                    activeBreakStartMs = minOf(prevStart, cueTimeMs)
                    val prevPlannedEnd = activePlannedEndMs
                    activePlannedEndMs = when {
                        breakDurationMs != null && prevPlannedEnd != null ->
                            maxOf(prevPlannedEnd, cueTimeMs + breakDurationMs)
                        breakDurationMs != null -> cueTimeMs + breakDurationMs
                        else -> prevPlannedEnd
                    }
                    if (activeEventId == null && eventId != null) {
                        activeEventId = eventId
                    }
                }
            } else {
                activeBreakStartMs = cueTimeMs
                activePlannedEndMs = breakDurationMs?.let { cueTimeMs + it }
                activeEventId = eventId
            }
        } else {
            val prevStart = activeBreakStartMs
            if (prevStart != null) appendMarker(Segment(prevStart, activePlannedEndMs).marker(cueTimeMs))
            activeBreakStartMs = null
            activePlannedEndMs = null
            activeEventId = null
        }
    }

    private fun verifyMpeg2PsiCrc32(buf: ByteArray, secStart: Int, bufLimit: Int): Boolean {
        if (secStart + 3 > bufLimit) return false
        val sectionSyntax = (buf[secStart + 1].toInt() and 0x80) != 0
        if (!sectionSyntax && (buf[secStart].toInt() and 0xFF) != 0xFC) return false
        val secLen = (((buf[secStart + 1].toInt() and 0x0F) shl 8) or (buf[secStart + 2].toInt() and 0xFF))
        // Minimum PSI section: 5-byte syntax header + 4-byte CRC_32 = 9 bytes.
        if (secLen < 9) return false
        val totalLen = 3 + secLen
        if (secStart + totalLen > bufLimit) return false
        var crc = -1 // 0xFFFFFFFF
        for (idx in secStart until secStart + totalLen) {
            val tableIdx = ((crc ushr 24) xor (buf[idx].toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor MPEG2_CRC32_TABLE[tableIdx]
        }
        return crc == 0
    }

    private fun parsePat(pkt: ByteArray, secStart: Int, bufLimit: Int) {
        if (secStart + 12 > bufLimit) return
        val secLen = (((pkt[secStart + 1].toInt() and 0x0F) shl 8) or (pkt[secStart + 2].toInt() and 0xFF))
        val end = minOf(bufLimit, secStart + 3 + secLen - 4)
        var i = secStart + 8
        while (i + 3 < end) {
            val progNum = ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
            val mapPid = ((pkt[i + 2].toInt() and 0x1F) shl 8) or (pkt[i + 3].toInt() and 0xFF)
            if (progNum != 0 && mapPid in 0x0010..0x1FFE) {
                addPmtPid(mapPid)
            }
            i += 4
        }
    }

    private fun parsePmt(pkt: ByteArray, secStart: Int, bufLimit: Int) {
        if (secStart + 16 > bufLimit) return
        val secLen = (((pkt[secStart + 1].toInt() and 0x0F) shl 8) or (pkt[secStart + 2].toInt() and 0xFF))
        val end = minOf(bufLimit, secStart + 3 + secLen - 4)
        val progInfoLen = (((pkt[secStart + 10].toInt() and 0x0F) shl 8) or (pkt[secStart + 11].toInt() and 0xFF))
        var i = secStart + 12 + progInfoLen
        while (i + 4 < end) {
            val streamType = pkt[i].toInt() and 0xFF
            val esPid = ((pkt[i + 1].toInt() and 0x1F) shl 8) or (pkt[i + 2].toInt() and 0xFF)
            val esInfoLen = (((pkt[i + 3].toInt() and 0x0F) shl 8) or (pkt[i + 4].toInt() and 0xFF))
            var isScte35 = streamType == 0x86
            if (!isScte35 && esInfoLen >= 6 && i + 5 + esInfoLen <= end) {
                var d = i + 5
                val dEnd = i + 5 + esInfoLen
                while (d + 1 < dEnd) {
                    val tag = pkt[d].toInt() and 0xFF
                    val dLen = pkt[d + 1].toInt() and 0xFF
                    if (tag == 0x05 && dLen >= 4 && d + 6 <= dEnd &&
                        pkt[d + 2].toInt() == 'C'.code &&
                        pkt[d + 3].toInt() == 'U'.code &&
                        pkt[d + 4].toInt() == 'E'.code &&
                        pkt[d + 5].toInt() == 'I'.code
                    ) {
                        isScte35 = true
                        break
                    }
                    d += 2 + dLen
                }
            }
            if (isScte35 && esPid in 0x0010..0x1FFE) {
                addScte35Pid(esPid)
            }
            i += 5 + esInfoLen
        }
        if (i == end) parsedPmt = true
    }

    private fun parseScte35(pkt: ByteArray, secStart: Int, bufLimit: Int, nowElapsedMs: Long) {
        if (secStart + 16 >= bufLimit) return
        val secLen = (((pkt[secStart + 1].toInt() and 0x0F) shl 8) or (pkt[secStart + 2].toInt() and 0xFF))
        val secEnd = minOf(bufLimit, secStart + 3 + secLen - 4)
        val protocolVersion = pkt[secStart + 3].toInt() and 0xFF
        if (protocolVersion != 0) return
        val encrypted = (pkt[secStart + 4].toInt() and 0x80) != 0
        if (encrypted) return
        val ptsAdj = (((pkt[secStart + 4].toLong() and 0x01L) shl 32) or
            ((pkt[secStart + 5].toLong() and 0xFFL) shl 24) or
            ((pkt[secStart + 6].toLong() and 0xFFL) shl 16) or
            ((pkt[secStart + 7].toLong() and 0xFFL) shl 8) or
            (pkt[secStart + 8].toLong() and 0xFFL)) and PTS_MASK
        val spliceCommandLength = (((pkt[secStart + 11].toInt() and 0x0F) shl 8) or (pkt[secStart + 12].toInt() and 0xFF))
        val spliceCommandType = pkt[secStart + 13].toInt() and 0xFF
        val cmdOffset = secStart + 14

        when (spliceCommandType) {
            0x05 -> parseSpliceInsert(pkt, cmdOffset, spliceCommandLength, secEnd, ptsAdj, nowElapsedMs)
            0x06 -> parseTimeSignal(pkt, cmdOffset, spliceCommandLength, secEnd, ptsAdj, nowElapsedMs)
        }
    }

    private fun parseSpliceInsert(
        pkt: ByteArray,
        cmdOffset: Int,
        spliceCommandLength: Int,
        secEnd: Int,
        ptsAdj: Long,
        nowElapsedMs: Long,
    ) {
        if (cmdOffset + 5 > secEnd) return
        if (spliceCommandLength != 0x0FFF && spliceCommandLength < 5) return

        val spliceEventId = ((pkt[cmdOffset].toLong() and 0xFFL) shl 24) or
            ((pkt[cmdOffset + 1].toLong() and 0xFFL) shl 16) or
            ((pkt[cmdOffset + 2].toLong() and 0xFFL) shl 8) or
            (pkt[cmdOffset + 3].toLong() and 0xFFL)
        val cancelFlag = (pkt[cmdOffset + 4].toInt() and 0x80) != 0
        if (cancelFlag) {
            cancelActiveBreak(spliceEventId)
            return
        }
        if (cmdOffset + 6 > secEnd) return
        val flags = pkt[cmdOffset + 5].toInt() and 0xFF
        val outOfNetwork = (flags and 0x80) != 0
        val programSpliceFlag = (flags and 0x40) != 0
        val durationFlag = (flags and 0x20) != 0
        val spliceImmediateFlag = (flags and 0x10) != 0

        var cursor = cmdOffset + 6
        var splicePts90k: Long? = null
        if (programSpliceFlag && !spliceImmediateFlag) {
            val parsed = parseSpliceTimePts90k(pkt, cursor, secEnd) ?: return
            splicePts90k = parsed.first
            cursor = parsed.second
        } else if (!programSpliceFlag) {
            if (cursor >= secEnd) return
            val componentCount = pkt[cursor].toInt() and 0xFF
            cursor += 1
            repeat(componentCount) {
                if (cursor >= secEnd) return
                cursor += 1
                if (!spliceImmediateFlag) {
                    val parsed = parseSpliceTimePts90k(pkt, cursor, secEnd) ?: return
                    if (splicePts90k == null) splicePts90k = parsed.first
                    cursor = parsed.second
                }
            }
        }

        var breakDurationMs: Long? = null
        if (durationFlag && cursor + 5 <= secEnd) {
            val d0 = pkt[cursor].toLong() and 0x01L
            val d1 = pkt[cursor + 1].toLong() and 0xFFL
            val d2 = pkt[cursor + 2].toLong() and 0xFFL
            val d3 = pkt[cursor + 3].toLong() and 0xFFL
            val d4 = pkt[cursor + 4].toLong() and 0xFFL
            val ticks90k = (d0 shl 32) or (d1 shl 24) or (d2 shl 16) or (d3 shl 8) or d4
            val ms = ticks90k / 90L
            if (ms in 10_000L..600_000L) {
                breakDurationMs = ms
            }
        }

        val cueTimeMs = resolveCueTimeMs(splicePts90k, ptsAdj, nowElapsedMs)
        recordTransition(
            outOfNetwork = outOfNetwork,
            cueTimeMs = cueTimeMs,
            breakDurationMs = breakDurationMs,
            eventId = spliceEventId,
        )
    }

    private fun parseTimeSignal(
        pkt: ByteArray,
        cmdOffset: Int,
        spliceCommandLength: Int,
        secEnd: Int,
        ptsAdj: Long,
        nowElapsedMs: Long,
    ) {
        val parsed = parseSpliceTimePts90k(pkt, cmdOffset, secEnd) ?: return
        val splicePts90k = parsed.first
        val minCmdLen = parsed.second - cmdOffset
        if (spliceCommandLength != 0x0FFF && spliceCommandLength < minCmdLen) return
        val descLenOffset = if (spliceCommandLength != 0x0FFF) cmdOffset + spliceCommandLength else parsed.second
        if (descLenOffset + 2 > secEnd) return
        val descLoopLen = ((pkt[descLenOffset].toInt() and 0xFF) shl 8) or (pkt[descLenOffset + 1].toInt() and 0xFF)
        var d = descLenOffset + 2
        val dLimit = minOf(secEnd, d + descLoopLen)
        val cueTimeMs = resolveCueTimeMs(splicePts90k, ptsAdj, nowElapsedMs)

        while (d + 2 <= dLimit) {
            val tag = pkt[d].toInt() and 0xFF
            val len = pkt[d + 1].toInt() and 0xFF
            val body = d + 2
            val nextDesc = body + len
            if (nextDesc > dLimit) break
            // segmentation_descriptor (tag = 0x02, identifier = "CUEI")
            if (tag == 0x02 && len >= 9 &&
                pkt[body].toInt() == 'C'.code &&
                pkt[body + 1].toInt() == 'U'.code &&
                pkt[body + 2].toInt() == 'E'.code &&
                pkt[body + 3].toInt() == 'I'.code
            ) {
                val segEventId = ((pkt[body + 4].toLong() and 0xFFL) shl 24) or
                    ((pkt[body + 5].toLong() and 0xFFL) shl 16) or
                    ((pkt[body + 6].toLong() and 0xFFL) shl 8) or
                    (pkt[body + 7].toLong() and 0xFFL)
                val cancel = (pkt[body + 8].toInt() and 0x80) != 0
                if (cancel) {
                    segments.keys.removeAll { it.first == segEventId }
                } else if (len >= 12 && body + 10 < nextDesc) {
                    val segFlags = pkt[body + 9].toInt() and 0xFF
                    val programSegFlag = (segFlags and 0x80) != 0
                    val durationFlag = (segFlags and 0x40) != 0
                    var c = body + 10
                    if (!programSegFlag) {
                        if (c >= nextDesc) { d = nextDesc; continue }
                        val compCount = pkt[c].toInt() and 0xFF
                        c += 1 + compCount * 6
                    }
                    var segDurationMs: Long? = null
                    if (durationFlag) {
                        if (c + 5 > nextDesc) { d = nextDesc; continue }
                        val ticks = ((pkt[c].toLong() and 0xFFL) shl 32) or
                            ((pkt[c + 1].toLong() and 0xFFL) shl 24) or
                            ((pkt[c + 2].toLong() and 0xFFL) shl 16) or
                            ((pkt[c + 3].toLong() and 0xFFL) shl 8) or
                            (pkt[c + 4].toLong() and 0xFFL)
                        val ms = ticks / 90L
                        if (ms in 10_000L..600_000L) segDurationMs = ms
                        c += 5
                    }
                    if (c + 2 <= nextDesc) {
                        val upidLen = pkt[c + 1].toInt() and 0xFF
                        c += 2 + upidLen
                        if (c < nextDesc) {
                            val segTypeId = pkt[c].toInt() and 0xFF
                            recordSegmentation(segEventId, segTypeId, cueTimeMs, segDurationMs)
                        }
                    }
                }
            }
            d = nextDesc
        }
    }

    companion object {
        private const val TS_PACKET_SIZE = 188
        private const val TS_SYNC_BYTE = 0x47
        private const val MAX_SCTE35_SECTION_BYTES = 4096
        private const val MAX_SCTE35_ASSEMBLERS = 4
        private const val MAX_INTERMEDIATE_MARKERS = 256
        private const val PTS_MASK = 0x1FFFFFFFFL
        private const val PTS_MODULO = 0x200000000L
        private const val NO_PTS = -1L

        private val MPEG2_CRC32_TABLE: IntArray = IntArray(256) { i ->
            var c = i shl 24
            repeat(8) {
                c = if ((c and Int.MIN_VALUE) != 0) (c shl 1) xor 0x04C11DB7 else (c shl 1)
            }
            c
        }
    }
}
