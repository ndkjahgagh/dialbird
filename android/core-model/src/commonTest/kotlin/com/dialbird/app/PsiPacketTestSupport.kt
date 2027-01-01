package com.dialbird.app

import com.dialbird.app.recording.Scte35TsScanner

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

internal fun buildSpliceInsertSection(
    eventId: Int = 1,
    cancel: Boolean = false,
    outOfNetwork: Boolean = true,
    durationTicks90k: Long? = null,
): ByteArray {
    val cmdLen = if (cancel) 5 else (10 + if (durationTicks90k != null) 5 else 0)
    val secLen = 11 + cmdLen + 2 + 4
    val b = ByteArray(3 + secLen - 4)
    b[0] = 0xFC.toByte()
    b[1] = (0x30 or ((secLen ushr 8) and 0x0F)).toByte()
    b[2] = (secLen and 0xFF).toByte()
    b[10] = 0xFF.toByte() // tier = 0xFFF
    b[11] = (0xF0 or ((cmdLen ushr 8) and 0x0F)).toByte()
    b[12] = (cmdLen and 0xFF).toByte()
    b[13] = 0x05 // splice_insert
    b[14] = ((eventId ushr 24) and 0xFF).toByte()
    b[15] = ((eventId ushr 16) and 0xFF).toByte()
    b[16] = ((eventId ushr 8) and 0xFF).toByte()
    b[17] = (eventId and 0xFF).toByte()
    b[18] = if (cancel) 0x80.toByte() else 0x00
    if (!cancel) {
        val durFlag = if (durationTicks90k != null) 0x20 else 0x00
        val oonFlag = if (outOfNetwork) 0x80 else 0x00
        b[19] = (oonFlag or 0x40 or durFlag or 0x10).toByte()
        if (durationTicks90k != null) {
            b[20] = (0xFE or ((durationTicks90k ushr 32) and 0x01L).toInt()).toByte()
            b[21] = ((durationTicks90k ushr 24) and 0xFFL).toByte()
            b[22] = ((durationTicks90k ushr 16) and 0xFFL).toByte()
            b[23] = ((durationTicks90k ushr 8) and 0xFFL).toByte()
            b[24] = (durationTicks90k and 0xFFL).toByte()
        }
    }
    return appendPsiCrc32(b)
}

internal fun buildTsPsiPackets(pid: Int, section: ByteArray, startCc: Int = 0): List<ByteArray> {
    val packets = ArrayList<ByteArray>()
    var pos = 0
    var cc = startCc and 0x0F
    while (pos < section.size || packets.isEmpty()) {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        val isFirst = packets.isEmpty()
        pkt[0] = 0x47
        pkt[1] = ((if (isFirst) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x10 or cc).toByte()
        cc = (cc + 1) and 0x0F
        var dst = 4
        if (isFirst) {
            pkt[dst++] = 0x00 // pointer_field = 0
        }
        val copyLen = minOf(188 - dst, section.size - pos)
        section.copyInto(pkt, destinationOffset = dst, startIndex = pos, endIndex = pos + copyLen)
        pos += copyLen
        packets.add(pkt)
    }
    return packets
}

internal fun buildTsPsiPacket(pid: Int, cc: Int, payload: ByteArray): ByteArray =
    buildTsPsiPackets(pid = pid, section = payload, startCc = cc).first()

internal fun feedPsiSection(scanner: Scte35TsScanner, pid: Int, section: ByteArray, elapsedMs: Long) {
    for (pkt in buildTsPsiPackets(pid = pid, section = section)) {
        scanner.feed(pkt, 0, pkt.size, elapsedMs)
    }
}
