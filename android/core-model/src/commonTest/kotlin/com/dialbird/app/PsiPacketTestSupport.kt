package com.dialbird.app

internal fun appendPsiCrc32(withoutCrc: ByteArray): ByteArray {
    var crc = -1
    for (byte in withoutCrc) {
        var cur = (byte.toInt() and 0xFF) shl 24
        repeat(8) {
            val msb = ((crc xor cur) ushr 31) and 1
            crc = crc shl 1
            if (msb != 0) crc = crc xor 0x04C11DB7
            cur = cur shl 1
        }
    }
    return withoutCrc + byteArrayOf(
        (crc ushr 24).toByte(),
        (crc ushr 16).toByte(),
        (crc ushr 8).toByte(),
        crc.toByte(),
    )
}
