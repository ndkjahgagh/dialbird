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
 * `splice_insert` (`0x05`) `out_of_network_indicator` transitions and optional `break_duration`
 * (90 kHz ticks) to record commercial break intervals relative to capture start.
 */
class Scte35TsScanner(
    private val startElapsedMs: Long,
) {
    private val packetBuf = ByteArray(TS_PACKET_SIZE)
    private var packetFill = 0
    private val pmtPids = HashSet<Int>()
    private val scte35Pids = HashSet<Int>()
    private val markers = ArrayList<AdBreakMarker>()
    private var activeBreakStartMs: Long? = null
    private var activePlannedEndMs: Long? = null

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
            System.arraycopy(data, pos, packetBuf, packetFill, copyLen)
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

    fun snapshotMarkers(nowElapsedMs: Long): List<AdBreakMarker> {
        val copy = ArrayList<AdBreakMarker>(markers.size + 1)
        copy.addAll(markers)
        val openStart = activeBreakStartMs
        if (openStart != null) {
            val relNow = (nowElapsedMs - startElapsedMs).coerceAtLeast(openStart)
            val end = activePlannedEndMs ?: relNow
            if (end > openStart + 10_000L) {
                copy.add(AdBreakMarker(openStart, end, AdBreakMarker.SOURCE_SCTE35))
            }
        }
        return CommercialSkipMarkers.normalize(copy)
    }

    fun finish(endElapsedMs: Long): List<AdBreakMarker> {
        val openStart = activeBreakStartMs
        if (openStart != null) {
            val relEnd = (endElapsedMs - startElapsedMs).coerceAtLeast(openStart)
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
        val pointer = pkt[payloadOffset].toInt() and 0xFF
        val secStart = payloadOffset + 1 + pointer
        if (secStart + 3 >= TS_PACKET_SIZE) return

        val tableId = pkt[secStart].toInt() and 0xFF
        when {
            pid == 0x0000 && tableId == 0x00 -> parsePat(pkt, secStart)
            pid in pmtPids && tableId == 0x02 -> parsePmt(pkt, secStart)
            (pid in scte35Pids || tableId == 0xFC) && tableId == 0xFC -> parseScte35(pkt, secStart, nowElapsedMs)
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
                pmtPids.add(mapPid)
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
                scte35Pids.add(esPid)
            }
            i += 5 + esInfoLen
        }
    }

    private fun parseScte35(pkt: ByteArray, secStart: Int, nowElapsedMs: Long) {
        if (secStart + 16 >= TS_PACKET_SIZE) return
        val protocolVersion = pkt[secStart + 3].toInt() and 0xFF
        if (protocolVersion != 0) return
        val encrypted = (pkt[secStart + 4].toInt() and 0x80) != 0
        if (encrypted) return
        val spliceCommandLength = (((pkt[secStart + 11].toInt() and 0x0F) shl 8) or (pkt[secStart + 12].toInt() and 0xFF))
        val spliceCommandType = pkt[secStart + 13].toInt() and 0xFF
        val cmdOffset = secStart + 14
        if (spliceCommandType != 0x05) return // splice_insert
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
        if (programSpliceFlag && !spliceImmediateFlag) {
            if (cursor >= TS_PACKET_SIZE) return
            val timeSpecified = (pkt[cursor].toInt() and 0x80) != 0
            cursor += if (timeSpecified) 5 else 1
        } else if (!programSpliceFlag) {
            if (cursor >= TS_PACKET_SIZE) return
            val componentCount = pkt[cursor].toInt() and 0xFF
            cursor += 1
            repeat(componentCount) {
                if (cursor >= TS_PACKET_SIZE) return
                cursor += 1
                if (!spliceImmediateFlag) {
                    if (cursor >= TS_PACKET_SIZE) return
                    val tsFlag = (pkt[cursor].toInt() and 0x80) != 0
                    cursor += if (tsFlag) 5 else 1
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

        val relNowMs = (nowElapsedMs - startElapsedMs).coerceAtLeast(0L)
        if (outOfNetwork) {
            val prevStart = activeBreakStartMs
            if (prevStart != null && relNowMs - prevStart >= 10_000L) {
                markers.add(AdBreakMarker(prevStart, activePlannedEndMs ?: relNowMs, AdBreakMarker.SOURCE_SCTE35))
            }
            activeBreakStartMs = relNowMs
            activePlannedEndMs = breakDurationMs?.let { relNowMs + it }
        } else {
            val prevStart = activeBreakStartMs
            if (prevStart != null && relNowMs > prevStart + 10_000L) {
                markers.add(AdBreakMarker(prevStart, relNowMs, AdBreakMarker.SOURCE_SCTE35))
            }
            activeBreakStartMs = null
            activePlannedEndMs = null
        }
    }

    companion object {
        private const val TS_PACKET_SIZE = 188
        private const val TS_SYNC_BYTE = 0x47
    }
}
