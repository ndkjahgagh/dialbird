package com.dialbird.app.data.ingest

/**
 * Shared IEEE 802.3 CRC-32 helper (reflected polynomial `0xEDB88320`) used by [PureXzSource] and [HdHomeRunClient].
 */
internal object Crc32Util {
    private val TABLE = IntArray(256) { idx ->
        var c = idx
        repeat(8) {
            c = if ((c and 1) != 0) (c ushr 1) xor 0xEDB88320.toInt() else (c ushr 1)
        }
        c
    }

    /** Updates a running CRC-32 accumulator (initial value `0`) with one unsigned byte [b]. */
    fun step(acc: Int, b: Int): Int {
        val inv = acc.inv()
        return ((inv ushr 8) xor TABLE[(inv xor b) and 0xFF]).inv()
    }

    /** Computes the IEEE CRC-32 over `data[off until off + len]` as a signed 32-bit `Int`. */
    fun computeInt(data: ByteArray, off: Int = 0, len: Int = data.size - off): Int {
        var acc = 0
        for (i in 0 until len) {
            acc = step(acc, data[off + i].toInt() and 0xFF)
        }
        return acc
    }

    /** Computes the unsigned 32-bit IEEE CRC-32 over `data[off until off + len]`. */
    fun computeUnsigned(data: ByteArray, off: Int = 0, len: Int = data.size - off): Long =
        computeInt(data, off, len).toLong() and 0xFFFFFFFFL
}
