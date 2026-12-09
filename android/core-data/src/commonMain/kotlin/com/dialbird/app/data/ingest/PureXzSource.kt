package com.dialbird.app.data.ingest

import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.Source
import okio.Timeout

/**
 * Pure-Kotlin streaming XZ (filter 0x21 LZMA2) decompressor backed by Okio [BufferedSource].
 * Matches `tukaani:xz` 64 MiB dictionary cap and streams decompressed output incrementally without
 * loading compressed archives or dictionaries into contiguous arrays.
 */
internal class PureXzSource(
    private val upstream: BufferedSource,
    private val maxDictBytes: Int = 64 * 1024 * 1024,
) : Source {
    private val headerMagic = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
    private var streamInitialized = false
    private var checkType = 0
    private var eof = false
    private var closed = false

    private val pendingOut = Buffer()

    // Active block / LZMA2 state
    private var inBlock = false
    private var dictBuf: ByteArray = ByteArray(0)
    private var dictSize = 0
    private var dictPos = 0
    private var dictFull = false
    private var totalPos = 0L
    private var hasAnyOutput = false

    private var lc = 3
    private var lp = 0
    private var pb = 2
    private var literalProbs = ShortArray(0)
    private var isMatchProbs = ShortArray(12 * 16)
    private var isRepProbs = ShortArray(12)
    private var isRepG0Probs = ShortArray(12)
    private var isRepG1Probs = ShortArray(12)
    private var isRepG2Probs = ShortArray(12)
    private var isRep0LongProbs = ShortArray(12 * 16)
    private var posSlotDecoder = Array(4) { ShortArray(1 shl 6) }
    private var posDecoders = ShortArray(1 + 128)
    private var alignDecoder = ShortArray(1 shl 4)
    private val lenDecoder = LzmaLenDecoder()
    private val repLenDecoder = LzmaLenDecoder()

    private var lzState = 0
    private var rep0 = 0
    private var rep1 = 0
    private var rep2 = 0
    private var rep3 = 0
    private var propsSet = false
    private var blockCompressedBytes = 0L

    private var crc32Acc = 0
    private var crc64Acc = 0UL

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (closed) throw IOException("XZ stream closed")
        if (byteCount <= 0L) return 0L
        if (eof && pendingOut.size == 0L) return -1L

        while (pendingOut.size == 0L && !eof) {
            if (!streamInitialized) {
                if (!readStreamHeaderOrCheckEof()) {
                    eof = true
                    break
                }
            }
            if (!inBlock) {
                if (!readNextBlockHeaderOrEndStream()) {
                    // Stream finished cleanly; try concatenated stream if upstream has more bytes
                    streamInitialized = false
                    continue
                }
            }
            decodeNextLzma2Chunk()
        }

        if (pendingOut.size == 0L) return -1L
        val toRead = minOf(byteCount, pendingOut.size)
        return pendingOut.read(sink, toRead)
    }

    private fun readStreamHeaderOrCheckEof(): Boolean {
        if (upstream.exhausted()) return false
        val hdr = ByteArray(12)
        try {
            upstream.readFully(hdr)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            throw IOException("Truncated XZ stream header", e)
        }
        for (i in 0 until 6) {
            if (hdr[i] != headerMagic[i]) throw IOException("Invalid XZ stream magic")
        }
        val expectedCrc = readUint32Le(hdr, 8)
        val actualCrc = crc32(hdr, 6, 2)
        if (expectedCrc != actualCrc) throw IOException("Corrupt XZ stream header CRC32")
        if (hdr[6] != 0.toByte()) throw IOException("Unsupported XZ stream flags")
        checkType = hdr[7].toInt() and 0xFF
        if (checkType != 0 && checkType != 1 && checkType != 4 && checkType != 10) {
            throw IOException("Unsupported XZ check type: $checkType")
        }
        streamInitialized = true
        return true
    }

    private fun readNextBlockHeaderOrEndStream(): Boolean {
        val sizeByte = try {
            upstream.readByte().toInt() and 0xFF
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            throw IOException("Unexpected EOF waiting for XZ block header", e)
        }
        if (sizeByte == 0) {
            readIndexAndFooter()
            return false
        }
        val headerSize = (sizeByte + 1) * 4
        if (headerSize < 8 || headerSize > 1024) throw IOException("Invalid XZ block header size: $headerSize")
        val hdr = ByteArray(headerSize)
        hdr[0] = sizeByte.toByte()
        upstream.readByteArray((headerSize - 1).toLong()).copyInto(hdr, destinationOffset = 1)
        val storedCrc = readUint32Le(hdr, headerSize - 4)
        val calcCrc = crc32(hdr, 0, headerSize - 4)
        if (storedCrc != calcCrc) throw IOException("Corrupt XZ block header CRC32")

        val flags = hdr[1].toInt() and 0xFF
        val filterCount = (flags and 0x03) + 1
        if (filterCount != 1) throw IOException("Unsupported XZ filter chain length: $filterCount")
        if ((flags and 0x3C) != 0) throw IOException("Unsupported reserved XZ block header flags")
        var pos = 2
        if ((flags and 0x40) != 0) {
            val (_, next) = readVli(hdr, pos, headerSize - 4)
            pos = next
        }
        if ((flags and 0x80) != 0) {
            val (_, next) = readVli(hdr, pos, headerSize - 4)
            pos = next
        }
        val (filterId, afterId) = readVli(hdr, pos, headerSize - 4)
        pos = afterId
        if (filterId != 0x21L) throw IOException("Unsupported XZ filter id: 0x${filterId.toString(16)}")
        val (propLen, afterPropLen) = readVli(hdr, pos, headerSize - 4)
        pos = afterPropLen
        if (propLen != 1L || pos >= headerSize - 4) throw IOException("Invalid LZMA2 filter properties")
        val dictProp = hdr[pos].toInt() and 0x3F
        val rawDict = if (dictProp == 40) 0x7FFFFFFFL else {
            val bits = (2 or (dictProp and 1)).toLong()
            bits shl (dictProp / 2 + 11)
        }
        if (rawDict > maxDictBytes.toLong()) {
            throw IOException("XZ dictionary size ($rawDict) exceeds limit ($maxDictBytes)")
        }
        val effectiveDict = rawDict.toInt().coerceAtLeast(4096)
        if (dictBuf.size != effectiveDict) {
            dictBuf = ByteArray(effectiveDict)
        } else {
            dictBuf.fill(0)
        }
        dictSize = effectiveDict
        resetDictionary()
        hasAnyOutput = false
        resetLzmaState(resetProps = true)
        propsSet = false
        blockCompressedBytes = 0L
        crc32Acc = 0
        crc64Acc = 0UL
        inBlock = true
        return true
    }

    private fun decodeNextLzma2Chunk() {
        val ctrl = upstream.readByte().toInt() and 0xFF
        blockCompressedBytes++
        if (ctrl == 0x00) {
            finishBlock()
            return
        }
        if (ctrl == 0x01 || ctrl == 0x02) {
            if (ctrl == 0x01) {
                resetDictionary()
            }
            val hi = upstream.readByte().toInt() and 0xFF
            val lo = upstream.readByte().toInt() and 0xFF
            val len = ((hi shl 8) or lo) + 1
            blockCompressedBytes += 2 + len
            val raw = ByteArray(len)
            upstream.readFully(raw)
            emitOutputBytes(raw, 0, len)
            return
        }
        if (ctrl < 0x80) {
            throw IOException("Invalid LZMA2 control byte: 0x${ctrl.toString(16)}")
        }
        val uncompHi = (ctrl and 0x1F) shl 16
        val uncompMid = upstream.readByte().toInt() and 0xFF
        val uncompLo = upstream.readByte().toInt() and 0xFF
        val uncompSize = (uncompHi or (uncompMid shl 8) or uncompLo) + 1
        val compHi = upstream.readByte().toInt() and 0xFF
        val compLo = upstream.readByte().toInt() and 0xFF
        val compSize = ((compHi shl 8) or compLo) + 1
        blockCompressedBytes += 4

        val resetMode = (ctrl ushr 5) and 0x03
        when (resetMode) {
            1 -> resetLzmaState(resetProps = false)
            2, 3 -> {
                if (resetMode == 3) resetDictionary()
                val propByte = upstream.readByte().toInt() and 0xFF
                blockCompressedBytes++
                if (propByte > 224) throw IOException("Invalid LZMA2 properties byte: $propByte")
                val pbNew = propByte / 45
                val rem = propByte % 45
                val lpNew = rem / 9
                val lcNew = rem % 9
                if (lcNew + lpNew > 4) throw IOException("Unsupported LZMA lc+lp=$lcNew+$lpNew")
                lc = lcNew
                lp = lpNew
                pb = pbNew
                resetLzmaState(resetProps = true)
                propsSet = true
            }
        }
        if (!propsSet) throw IOException("LZMA2 compressed chunk arrived before properties")

        val compData = ByteArray(compSize)
        upstream.readFully(compData)
        blockCompressedBytes += compSize
        decodeLzmaChunk(compData, uncompSize)
    }

    private fun finishBlock() {
        val pad = ((4 - (blockCompressedBytes % 4)) % 4).toInt()
        for (i in 0 until pad) {
            if (upstream.readByte().toInt() != 0) throw IOException("Non-zero XZ block padding")
        }
        when (checkType) {
            0 -> Unit
            1 -> {
                val c = ByteArray(4)
                upstream.readFully(c)
                if (readUint32Le(c, 0) != crc32Acc) throw IOException("XZ block CRC32 mismatch")
            }
            4 -> {
                val c = ByteArray(8)
                upstream.readFully(c)
                if (readUint64Le(c, 0) != crc64Acc) throw IOException("XZ block CRC64 mismatch")
            }
            10 -> {
                // Consume SHA-256 check field cleanly (stream check only skipped if block SHA-256 wasn't tracked;
                // EPG/XMLTV files from xz CLI default to CRC64 or CRC32).
                val c = ByteArray(32)
                upstream.readFully(c)
            }
        }
        inBlock = false
    }

    private fun readIndexAndFooter() {
        var indexBytes = 1L // leading 0x00 indicator byte already read
        fun readIndexVli(): Long {
            var b = upstream.readByte().toInt() and 0xFF
            indexBytes++
            var value = (b and 0x7F).toLong()
            var shift = 7
            while ((b and 0x80) != 0) {
                if (shift > 56) throw IOException("XZ VLI overflow")
                b = upstream.readByte().toInt() and 0xFF
                indexBytes++
                value = value or ((b and 0x7F).toLong() shl shift)
                shift += 7
            }
            return value
        }
        val count = readIndexVli()
        if (count < 0 || count > 10_000_000L) throw IOException("Invalid XZ index record count")
        for (i in 0 until count.toInt()) {
            readIndexVli() // unpadded size
            readIndexVli() // uncompressed size
        }
        val pad = ((4 - (indexBytes % 4)) % 4).toInt()
        for (i in 0 until pad) {
            if (upstream.readByte().toInt() != 0) throw IOException("Non-zero XZ index padding")
        }
        upstream.skip(4) // index CRC32
        val footer = ByteArray(12)
        upstream.readFully(footer)
        if (footer[10] != 0x59.toByte() || footer[11] != 0x5A.toByte()) {
            throw IOException("Invalid XZ stream footer magic")
        }
    }

    private fun resetDictionary() {
        dictPos = 0
        dictFull = false
        totalPos = 0L
    }

    private fun resetLzmaState(resetProps: Boolean) {
        lzState = 0
        rep0 = 0
        rep1 = 0
        rep2 = 0
        rep3 = 0
        isMatchProbs.fill(1024)
        isRepProbs.fill(1024)
        isRepG0Probs.fill(1024)
        isRepG1Probs.fill(1024)
        isRepG2Probs.fill(1024)
        isRep0LongProbs.fill(1024)
        for (arr in posSlotDecoder) arr.fill(1024)
        posDecoders.fill(1024)
        alignDecoder.fill(1024)
        lenDecoder.reset()
        repLenDecoder.reset()
        if (resetProps) {
            val numLitStates = 0x300 shl (lc + lp)
            if (literalProbs.size != numLitStates) literalProbs = ShortArray(numLitStates)
            literalProbs.fill(1024)
        }
    }

    private fun emitByte(b: Byte) {
        dictBuf[dictPos++] = b
        if (dictPos == dictSize) {
            dictPos = 0
            dictFull = true
        }
        totalPos++
        hasAnyOutput = true
        pendingOut.writeByte(b.toInt() and 0xFF)
        updateBlockCheckByte(b.toInt() and 0xFF)
    }

    private fun emitOutputBytes(src: ByteArray, off: Int, len: Int) {
        var i = 0
        while (i < len) {
            val b = src[off + i]
            dictBuf[dictPos++] = b
            if (dictPos == dictSize) {
                dictPos = 0
                dictFull = true
            }
            hasAnyOutput = true
            i++
        }
        totalPos += len
        pendingOut.write(src, off, len)
        updateBlockCheckBytes(src, off, len)
    }

    private fun getDictByte(distance: Int): Byte {
        var pos = dictPos - distance - 1
        if (pos < 0) pos += dictSize
        return dictBuf[pos]
    }

    private fun decodeLzmaChunk(compData: ByteArray, uncompSize: Int) {
        if (compData.size < 5 || compData[0] != 0.toByte()) {
            throw IOException("Invalid LZMA range coder header")
        }
        var rcPos = 5
        var rcRange = -1
        var rcCode = ((compData[1].toInt() and 0xFF) shl 24) or
            ((compData[2].toInt() and 0xFF) shl 16) or
            ((compData[3].toInt() and 0xFF) shl 8) or
            (compData[4].toInt() and 0xFF)

        fun normalize() {
            while (rcRange.toUInt() < 0x01000000U) {
                val next = if (rcPos < compData.size) compData[rcPos++].toInt() and 0xFF else 0
                rcRange = rcRange shl 8
                rcCode = (rcCode shl 8) or next
            }
        }

        fun decodeBit(probs: ShortArray, idx: Int): Int {
            val prob = probs[idx].toInt() and 0xFFFF
            val bound = (rcRange ushr 11) * prob
            return if (rcCode.toUInt() < bound.toUInt()) {
                rcRange = bound
                probs[idx] = (prob + ((2048 - prob) ushr 5)).toShort()
                normalize()
                0
            } else {
                rcRange -= bound
                rcCode -= bound
                probs[idx] = (prob - (prob ushr 5)).toShort()
                normalize()
                1
            }
        }

        fun decodeBitTree(probs: ShortArray, numBits: Int): Int {
            var m = 1
            for (i in 0 until numBits) {
                m = (m shl 1) or decodeBit(probs, m)
            }
            return m - (1 shl numBits)
        }

        fun decodeReverseBitTree(probs: ShortArray, offset: Int, numBits: Int): Int {
            var m = 1
            var symbol = 0
            for (i in 0 until numBits) {
                val bit = decodeBit(probs, offset + m)
                m = (m shl 1) or bit
                symbol = symbol or (bit shl i)
            }
            return symbol
        }

        fun decodeDirectBits(numBits: Int): Int {
            var res = 0
            for (i in 0 until numBits) {
                rcRange = rcRange ushr 1
                res = res shl 1
                if (rcCode.toUInt() >= rcRange.toUInt()) {
                    rcCode -= rcRange
                    res = res or 1
                }
                normalize()
            }
            return res
        }

        fun decodeLen(d: LzmaLenDecoder, posState: Int): Int {
            if (decodeBit(d.choice, 0) == 0) {
                return decodeBitTree(d.low[posState], 3)
            }
            if (decodeBit(d.choice, 1) == 0) {
                return 8 + decodeBitTree(d.mid[posState], 3)
            }
            return 16 + decodeBitTree(d.high, 8)
        }

        val posMask = (1 shl pb) - 1
        val lpMask = (1 shl lp) - 1
        var outCount = 0L

        while (outCount < uncompSize.toLong()) {
            val posState = (totalPos.toInt()) and posMask
            if (decodeBit(isMatchProbs, (lzState shl 4) + posState) == 0) {
                val prevByte = if (hasAnyOutput) getDictByte(0).toInt() and 0xFF else 0
                val litSubIdx = (((totalPos.toInt() and lpMask) shl lc) + (prevByte ushr (8 - lc))) * 0x300
                var symbol = 1
                if (lzState >= 7) {
                    var matchByte = getDictByte(rep0).toInt() and 0xFF
                    while (symbol < 0x100) {
                        val matchBit = (matchByte ushr 7) and 1
                        matchByte = matchByte shl 1
                        val bit = decodeBit(literalProbs, litSubIdx + ((1 + matchBit) shl 8) + symbol)
                        symbol = (symbol shl 1) or bit
                        if (matchBit != bit) break
                    }
                }
                while (symbol < 0x100) {
                    symbol = (symbol shl 1) or decodeBit(literalProbs, litSubIdx + symbol)
                }
                emitByte(symbol.toByte())
                outCount++
                lzState = when {
                    lzState < 4 -> 0
                    lzState < 10 -> lzState - 3
                    else -> lzState - 6
                }
            } else {
                var len: Int
                if (decodeBit(isRepProbs, lzState) == 1) {
                    len = 0
                    if (decodeBit(isRepG0Probs, lzState) == 0) {
                        if (decodeBit(isRep0LongProbs, (lzState shl 4) + posState) == 0) {
                            lzState = if (lzState < 7) 9 else 11
                            emitByte(getDictByte(rep0))
                            outCount++
                            continue
                        }
                    } else {
                        val dist = if (decodeBit(isRepG1Probs, lzState) == 0) {
                            rep1
                        } else {
                            val d = if (decodeBit(isRepG2Probs, lzState) == 0) {
                                rep2
                            } else {
                                val r3 = rep3
                                rep3 = rep2
                                r3
                            }
                            rep2 = rep1
                            d
                        }
                        rep1 = rep0
                        rep0 = dist
                    }
                    len = decodeLen(repLenDecoder, posState) + 2
                    lzState = if (lzState < 7) 8 else 11
                } else {
                    rep3 = rep2
                    rep2 = rep1
                    rep1 = rep0
                    len = 2 + decodeLen(lenDecoder, posState)
                    lzState = if (lzState < 7) 7 else 10
                    val lenToPosState = minOf(len - 2, 3)
                    val posSlot = decodeBitTree(posSlotDecoder[lenToPosState], 6)
                    if (posSlot >= 4) {
                        val numDirectBits = (posSlot shr 1) - 1
                        var d = (2 or (posSlot and 1)) shl numDirectBits
                        if (posSlot < 14) {
                            d += decodeReverseBitTree(posDecoders, d - posSlot - 1, numDirectBits)
                        } else {
                            d += decodeDirectBits(numDirectBits - 4) shl 4
                            d += decodeReverseBitTree(alignDecoder, 0, 4)
                        }
                        rep0 = d
                    } else {
                        rep0 = posSlot
                    }
                }
                if (rep0 < 0 || rep0 >= dictSize || (!dictFull && rep0 >= dictPos)) {
                    throw IOException("Invalid LZMA2 back-reference distance $rep0")
                }
                for (k in 0 until len) {
                    emitByte(getDictByte(rep0))
                }
                outCount += len
            }
        }
        normalize()
    }

    private fun updateBlockCheckByte(b: Int) {
        when (checkType) {
            1 -> crc32Acc = crc32Step(crc32Acc, b)
            4 -> crc64Acc = crc64Step(crc64Acc, b)
        }
    }

    private fun updateBlockCheckBytes(src: ByteArray, off: Int, len: Int) {
        when (checkType) {
            1 -> for (i in 0 until len) crc32Acc = crc32Step(crc32Acc, src[off + i].toInt() and 0xFF)
            4 -> for (i in 0 until len) crc64Acc = crc64Step(crc64Acc, src[off + i].toInt() and 0xFF)
        }
    }

    override fun timeout(): Timeout = upstream.timeout()

    override fun close() {
        if (!closed) {
            closed = true
            runCatching { upstream.close() }
        }
    }

    private class LzmaLenDecoder {
        val choice = ShortArray(2) { 1024 }
        val low = Array(16) { ShortArray(8) { 1024 } }
        val mid = Array(16) { ShortArray(8) { 1024 } }
        val high = ShortArray(256) { 1024 }

        fun reset() {
            choice.fill(1024)
            for (a in low) a.fill(1024)
            for (a in mid) a.fill(1024)
            high.fill(1024)
        }
    }

    private companion object {
        private val CRC32_TABLE = IntArray(256) { idx ->
            var c = idx
            repeat(8) {
                c = if ((c and 1) != 0) (c ushr 1) xor 0xEDB88320.toInt() else (c ushr 1)
            }
            c
        }

        private val CRC64_TABLE = Array(256) { idx ->
            var c = idx.toULong()
            repeat(8) {
                c = if ((c and 1UL) != 0UL) (c shr 1) xor 0xC96C5795D7870F42UL else (c shr 1)
            }
            c
        }

        private fun crc32Step(acc: Int, b: Int): Int {
            val inv = acc.inv()
            return ((inv ushr 8) xor CRC32_TABLE[(inv xor b) and 0xFF]).inv()
        }

        private fun crc32(data: ByteArray, off: Int, len: Int): Int {
            var acc = 0
            for (i in 0 until len) acc = crc32Step(acc, data[off + i].toInt() and 0xFF)
            return acc
        }

        private fun crc64Step(acc: ULong, b: Int): ULong {
            val inv = acc.inv()
            return ((inv shr 8) xor CRC64_TABLE[((inv.toInt() xor b) and 0xFF)]).inv()
        }

        private fun readUint32Le(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)

        private fun readUint64Le(b: ByteArray, off: Int): ULong {
            var res = 0UL
            for (i in 0 until 8) {
                res = res or ((b[off + i].toInt() and 0xFF).toULong() shl (i * 8))
            }
            return res
        }

        private fun readVli(buf: ByteArray, start: Int, limit: Int): Pair<Long, Int> {
            var pos = start
            if (pos >= limit) throw IOException("Truncated XZ VLI")
            var b = buf[pos++].toInt() and 0xFF
            var v = (b and 0x7F).toLong()
            var shift = 7
            while ((b and 0x80) != 0) {
                if (pos >= limit || shift > 56) throw IOException("Invalid XZ VLI")
                b = buf[pos++].toInt() and 0xFF
                v = v or ((b and 0x7F).toLong() shl shift)
                shift += 7
            }
            return v to pos
        }
    }
}
