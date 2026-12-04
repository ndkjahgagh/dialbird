package com.dialbird.app.recording

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class AdBreakMarker(
    val startMs: Long,
    val endMs: Long,
    val source: String = SOURCE_SCTE35,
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
            .sortedBy { it.startMs }
        if (valid.isEmpty()) return emptyList()
        val merged = ArrayList<AdBreakMarker>(valid.size)
        for (m in valid) {
            val prev = merged.lastOrNull()
            if (prev != null && m.startMs <= prev.endMs + 2_000L) {
                val combinedEnd = maxOf(prev.endMs, m.endMs)
                if (combinedEnd - prev.startMs <= MAX_BREAK_MS) {
                    merged[merged.lastIndex] = prev.copy(endMs = combinedEnd)
                    continue
                }
            }
            if (merged.size < MAX_MARKERS) {
                merged.add(m)
            }
        }
        return merged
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
    private var pmtPids = IntArray(4)
    private var pmtPidCount = 0
    private var scte35Pids = IntArray(4)
    private var scte35PidCount = 0
    private val markers = ArrayList<AdBreakMarker>()
    private var activeBreakStartMs: Long? = null
    private var activePlannedEndMs: Long? = null
    private var baseMediaMs: Long = 0L
    private var firstPts90k: Long = NO_PTS
    private var latestPts90k: Long = NO_PTS
    private var lastPtsElapsedMs: Long = startElapsedMs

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
        firstPts90k = NO_PTS
        latestPts90k = NO_PTS
        lastPtsElapsedMs = nowElapsedMs
    }

    fun feed(data: ByteArray, offset: Int, length: Int, nowElapsedMs: Long) {
        if (length <= 0) return
        var pos = offset
        val limit = offset + length
        while (pos < limit) {
            if (packetFill == 0) {
                while (pos < limit && (data[pos].toInt() and 0xFF) != TS_SYNC_BYTE) {
                    pos++
                }
                if (pos >= limit) break
            }
            val need = TS_PACKET_SIZE - packetFill
            val copyLen = minOf(need, limit - pos)
            data.copyInto(packetBuf, destinationOffset = packetFill, startIndex = pos, endIndex = pos + copyLen)
            packetFill += copyLen
            pos += copyLen
            if (packetFill == TS_PACKET_SIZE) {
                packetFill = 0
                if ((packetBuf[0].toInt() and 0xFF) == TS_SYNC_BYTE) {
                    inspectPacket(packetBuf, nowElapsedMs)
                }
            }
        }
    }

    private fun currentMediaTimeMs(nowElapsedMs: Long): Long {
        val base = firstPts90k
        val cur = latestPts90k
        if (base != NO_PTS && cur != NO_PTS) {
            val deltaTicks = (cur - base) and PTS_MASK
            // Guard against backwards jumps (> half the 33-bit wrap period ~13.2h)
            if (deltaTicks < (PTS_MODULO ushr 1)) {
                return baseMediaMs + deltaTicks / 90L
            }
        }
        return maxOf(baseMediaMs, (nowElapsedMs - startElapsedMs).coerceAtLeast(0L))
    }

    private fun resolveCueTimeMs(splicePts90k: Long?, ptsAdjustment90k: Long, nowElapsedMs: Long): Long {
        val fallbackMs = currentMediaTimeMs(nowElapsedMs)
        val base = firstPts90k
        if (base == NO_PTS) return fallbackMs
        val rawPts = splicePts90k ?: return fallbackMs
        val adjustedPts = (rawPts + ptsAdjustment90k) and PTS_MASK
        val deltaTicks = (adjustedPts - base) and PTS_MASK
        if (deltaTicks >= (PTS_MODULO ushr 1)) return fallbackMs
        val cueMs = baseMediaMs + deltaTicks / 90L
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
        val openStart = activeBreakStartMs
        if (openStart != null) {
            val relNow = currentMediaTimeMs(nowElapsedMs).coerceAtLeast(openStart)
            val end = activePlannedEndMs ?: relNow
            if (end - openStart >= 10_000L) {
                copy.add(AdBreakMarker(openStart, end, AdBreakMarker.SOURCE_SCTE35))
            }
        }
        return CommercialSkipMarkers.normalize(copy)
    }

    fun finish(endElapsedMs: Long): List<AdBreakMarker> {
        val openStart = activeBreakStartMs
        if (openStart != null) {
            val relEnd = currentMediaTimeMs(endElapsedMs).coerceAtLeast(openStart)
            val resolvedEnd = activePlannedEndMs?.coerceAtMost(relEnd) ?: relEnd
            if (resolvedEnd - openStart >= 10_000L) {
                markers.add(AdBreakMarker(openStart, resolvedEnd, AdBreakMarker.SOURCE_SCTE35))
            }
            activeBreakStartMs = null
            activePlannedEndMs = null
        }
        return CommercialSkipMarkers.normalize(markers)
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
        var payloadOffset = 4
        if ((afc and 0x02) != 0) {
            val adaptLen = pkt[4].toInt() and 0xFF
            payloadOffset = 5 + adaptLen
        }
        if (payloadOffset >= TS_PACKET_SIZE) return
        if (!pusi) return

        // Track 90 kHz PES PTS clock from audio/video PES headers (start code 0x00 0x00 0x01).
        if (payloadOffset + 14 <= TS_PACKET_SIZE &&
            pkt[payloadOffset] == 0.toByte() &&
            pkt[payloadOffset + 1] == 0.toByte() &&
            pkt[payloadOffset + 2] == 1.toByte()
        ) {
            val streamId = pkt[payloadOffset + 3].toInt() and 0xFF
            if (streamId >= 0xC0) {
                val ptsDtsFlags = (pkt[payloadOffset + 7].toInt() and 0xC0)
                if ((ptsDtsFlags and 0x80) != 0) {
                    val pts = parsePesPts90k(pkt, payloadOffset + 9)
                    if (pts != NO_PTS) {
                        val prevLatest = latestPts90k
                        if (firstPts90k == NO_PTS || prevLatest == NO_PTS) {
                            firstPts90k = pts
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
                                    firstPts90k = pts
                                    latestPts90k = pts
                                    lastPtsElapsedMs = nowElapsedMs
                                }
                            } else {
                                val fwdMs = fwdTicks / 90L
                                if (fwdMs > 300_000L && fwdMs > wallStepMs + 60_000L) {
                                    // Massive forward PTS jump (e.g. unannounced upstream failover to another clock).
                                    baseMediaMs = currentMediaTimeMs(nowElapsedMs) + wallStepMs.coerceAtMost(60_000L)
                                    firstPts90k = pts
                                    latestPts90k = pts
                                    lastPtsElapsedMs = nowElapsedMs
                                } else {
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
        val secStart = payloadOffset + 1 + pointer
        if (secStart + 3 >= TS_PACKET_SIZE) return

        val tableId = pkt[secStart].toInt() and 0xFF
        when {
            pid == 0x0000 && tableId == 0x00 -> parsePat(pkt, secStart)
            tableId == 0x02 && containsPid(pmtPids, pmtPidCount, pid) -> parsePmt(pkt, secStart)
            tableId == 0xFC && (containsPid(scte35Pids, scte35PidCount, pid) || (scte35PidCount == 0 && pid >= 0x0020)) ->
                parseScte35(pkt, secStart, nowElapsedMs)
        }
    }

    private fun parsePesPts90k(pkt: ByteArray, o: Int): Long {
        if (o + 5 > TS_PACKET_SIZE) return NO_PTS
        val p0 = pkt[o].toInt() and 0xFF
        val p1 = pkt[o + 1].toInt() and 0xFF
        val p2 = pkt[o + 2].toInt() and 0xFF
        val p3 = pkt[o + 3].toInt() and 0xFF
        val p4 = pkt[o + 4].toInt() and 0xFF
        // Validate PES marker bits
        if ((p0 and 0x01) == 0 || (p2 and 0x01) == 0 || (p4 and 0x01) == 0) return NO_PTS
        val b32to30 = ((p0 ushr 1) and 0x07).toLong() shl 30
        val b29to22 = p1.toLong() shl 22
        val b21to15 = ((p2 ushr 1) and 0x7F).toLong() shl 15
        val b14to7 = p3.toLong() shl 7
        val b6to0 = ((p4 ushr 1) and 0x7F).toLong()
        return (b32to30 or b29to22 or b21to15 or b14to7 or b6to0) and PTS_MASK
    }

    private fun parseSpliceTimePts90k(pkt: ByteArray, cursor: Int): Pair<Long?, Int>? {
        if (cursor >= TS_PACKET_SIZE) return null
        val timeSpecified = (pkt[cursor].toInt() and 0x80) != 0
        if (!timeSpecified) return null to (cursor + 1)
        if (cursor + 5 > TS_PACKET_SIZE) return null
        val p0 = pkt[cursor].toLong() and 0x01L
        val p1 = pkt[cursor + 1].toLong() and 0xFFL
        val p2 = pkt[cursor + 2].toLong() and 0xFFL
        val p3 = pkt[cursor + 3].toLong() and 0xFFL
        val p4 = pkt[cursor + 4].toLong() and 0xFFL
        val pts = ((p0 shl 32) or (p1 shl 24) or (p2 shl 16) or (p3 shl 8) or p4) and PTS_MASK
        return pts to (cursor + 5)
    }

    private fun recordTransition(outOfNetwork: Boolean, cueTimeMs: Long, breakDurationMs: Long?) {
        if (outOfNetwork) {
            val prevStart = activeBreakStartMs
            if (prevStart != null) {
                val elapsed = cueTimeMs - prevStart
                if (elapsed >= 10_000L) {
                    markers.add(AdBreakMarker(prevStart, activePlannedEndMs ?: cueTimeMs, AdBreakMarker.SOURCE_SCTE35))
                    activeBreakStartMs = cueTimeMs
                    activePlannedEndMs = breakDurationMs?.let { cueTimeMs + it }
                } else {
                    // Repeated SCTE-35 out-of-network pre-roll cue for the same break:
                    // preserve the earliest break start and retain/extend the planned end.
                    activeBreakStartMs = minOf(prevStart, cueTimeMs)
                    activePlannedEndMs = when {
                        breakDurationMs != null && activePlannedEndMs != null ->
                            maxOf(activePlannedEndMs!!, cueTimeMs + breakDurationMs)
                        breakDurationMs != null -> cueTimeMs + breakDurationMs
                        else -> activePlannedEndMs
                    }
                }
            } else {
                activeBreakStartMs = cueTimeMs
                activePlannedEndMs = breakDurationMs?.let { cueTimeMs + it }
            }
        } else {
            val prevStart = activeBreakStartMs
            if (prevStart != null && cueTimeMs - prevStart >= 10_000L) {
                markers.add(AdBreakMarker(prevStart, cueTimeMs, AdBreakMarker.SOURCE_SCTE35))
            }
            activeBreakStartMs = null
            activePlannedEndMs = null
        }
    }

    private fun parsePat(pkt: ByteArray, secStart: Int) {
        val secLen = (((pkt[secStart + 1].toInt() and 0x0F) shl 8) or (pkt[secStart + 2].toInt() and 0xFF))
        val end = minOf(TS_PACKET_SIZE, secStart + 3 + secLen - 4)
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

    private fun parsePmt(pkt: ByteArray, secStart: Int) {
        if (secStart + 12 >= TS_PACKET_SIZE) return
        val secLen = (((pkt[secStart + 1].toInt() and 0x0F) shl 8) or (pkt[secStart + 2].toInt() and 0xFF))
        val end = minOf(TS_PACKET_SIZE, secStart + 3 + secLen - 4)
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
    }

    private fun parseScte35(pkt: ByteArray, secStart: Int, nowElapsedMs: Long) {
        if (secStart + 16 >= TS_PACKET_SIZE) return
        val secLen = (((pkt[secStart + 1].toInt() and 0x0F) shl 8) or (pkt[secStart + 2].toInt() and 0xFF))
        val secEnd = minOf(TS_PACKET_SIZE, secStart + 3 + secLen)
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
            0x05 -> parseSpliceInsert(pkt, cmdOffset, spliceCommandLength, ptsAdj, nowElapsedMs)
            0x06 -> parseTimeSignal(pkt, cmdOffset, spliceCommandLength, secEnd, ptsAdj, nowElapsedMs)
        }
    }

    private fun parseSpliceInsert(
        pkt: ByteArray,
        cmdOffset: Int,
        spliceCommandLength: Int,
        ptsAdj: Long,
        nowElapsedMs: Long,
    ) {
        if (cmdOffset + 6 >= TS_PACKET_SIZE) return
        if (spliceCommandLength in 1..4) return

        val cancelFlag = (pkt[cmdOffset + 4].toInt() and 0x80) != 0
        if (cancelFlag) return
        val flags = pkt[cmdOffset + 5].toInt() and 0xFF
        val outOfNetwork = (flags and 0x80) != 0
        val programSpliceFlag = (flags and 0x40) != 0
        val durationFlag = (flags and 0x20) != 0
        val spliceImmediateFlag = (flags and 0x10) != 0

        var cursor = cmdOffset + 6
        var splicePts90k: Long? = null
        if (programSpliceFlag && !spliceImmediateFlag) {
            val parsed = parseSpliceTimePts90k(pkt, cursor) ?: return
            splicePts90k = parsed.first
            cursor = parsed.second
        } else if (!programSpliceFlag) {
            if (cursor >= TS_PACKET_SIZE) return
            val componentCount = pkt[cursor].toInt() and 0xFF
            cursor += 1
            repeat(componentCount) {
                if (cursor >= TS_PACKET_SIZE) return
                cursor += 1
                if (!spliceImmediateFlag) {
                    val parsed = parseSpliceTimePts90k(pkt, cursor) ?: return
                    if (splicePts90k == null) splicePts90k = parsed.first
                    cursor = parsed.second
                }
            }
        }

        var breakDurationMs: Long? = null
        if (durationFlag && cursor + 4 < TS_PACKET_SIZE) {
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
        recordTransition(outOfNetwork = outOfNetwork, cueTimeMs = cueTimeMs, breakDurationMs = breakDurationMs)
    }

    private fun parseTimeSignal(
        pkt: ByteArray,
        cmdOffset: Int,
        spliceCommandLength: Int,
        secEnd: Int,
        ptsAdj: Long,
        nowElapsedMs: Long,
    ) {
        val parsed = parseSpliceTimePts90k(pkt, cmdOffset) ?: return
        val splicePts90k = parsed.first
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
            if (tag == 0x02 && len >= 12 &&
                pkt[body].toInt() == 'C'.code &&
                pkt[body + 1].toInt() == 'U'.code &&
                pkt[body + 2].toInt() == 'E'.code &&
                pkt[body + 3].toInt() == 'I'.code
            ) {
                val cancel = (pkt[body + 8].toInt() and 0x80) != 0
                if (!cancel && body + 10 < nextDesc) {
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
                            when (segTypeId) {
                                0x22, 0x30, 0x32, 0x34, 0x36 ->
                                    recordTransition(outOfNetwork = true, cueTimeMs = cueTimeMs, breakDurationMs = segDurationMs)
                                0x23, 0x31, 0x33, 0x35, 0x37 ->
                                    recordTransition(outOfNetwork = false, cueTimeMs = cueTimeMs, breakDurationMs = null)
                            }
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
        private const val PTS_MASK = 0x1FFFFFFFFL
        private const val PTS_MODULO = 0x200000000L
        private const val NO_PTS = -1L
    }
}
