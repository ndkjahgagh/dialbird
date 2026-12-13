package com.dialbird.app.vod

import com.dialbird.app.data.ingest.HttpBufferedResponse
import okio.Buffer
import okio.IOException

/** A completed catch-up export is one finite, clear, 188-byte transport stream. */
internal object CatchupTransfer {
    private const val PACKET = 188L
    private const val MIN_BYTES = 3L * PACKET

    fun strongTag(value: String?): String? = value?.trim()?.takeIf {
        it.length in 3..512 && it.first() == '"' && it.last() == '"' &&
            it.substring(1, it.lastIndex).all { c -> c.code in 33..126 && c != '"' }
    }

    fun checkResponse(response: HttpBufferedResponse, offset: Long, total: Long, expectedEnd: Long) {
        if (response.code !in setOf(200, 206) ||
            total < MIN_BYTES || total % PACKET != 0L || expectedEnd !in (offset + 1)..total ||
            (response.contentLength >= 0L && response.contentLength != expectedEnd - offset) ||
            response.contentType.orEmpty().contains("mpegurl", ignoreCase = true)
        ) throw IOException("Unsupported or unbounded catch-up response")
    }

    /** Validate in the existing transfer loop, including reads split across packet headers. */
    fun checkBytes(data: Buffer, offset: Long, count: Long, expectedEnd: Long) {
        if (count > expectedEnd - offset) throw IOException("Excess archive data")
        var header = -(offset % PACKET)
        while (header < count) {
            if (header >= 0L && data[header].toInt() != 0x47) throw IOException("Invalid MPEG-TS archive")
            val flags = header + 3
            if (flags in 0L until count && (data[flags].toInt() and 0xc0) != 0) {
                throw IOException("Protected MPEG-TS archive")
            }
            header += PACKET
        }
    }
}
