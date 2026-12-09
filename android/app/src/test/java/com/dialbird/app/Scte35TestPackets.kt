package com.dialbird.app

/** Finalizes a synthetic SCTE-35 section with its transmitted MPEG-2 CRC. */
internal fun ByteArray.finishSpliceSection(start: Int, crcOffset: Int): ByteArray {
    val sectionLength = crcOffset + 4 - start - 3
    this[start + 1] = (0x30 or (sectionLength ushr 8)).toByte()
    this[start + 2] = sectionLength.toByte()
    var crc = -1
    for (index in start until crcOffset) {
        crc = crc xor ((this[index].toInt() and 0xff) shl 24)
        repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
    }
    for (i in 0..3) this[crcOffset + i] = (crc ushr (24 - 8 * i)).toByte()
    return this
}
