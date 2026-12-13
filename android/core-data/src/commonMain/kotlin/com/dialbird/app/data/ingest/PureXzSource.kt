package com.dialbird.app.data.ingest

import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.Source
import okio.Timeout

/**
 * Pure-Kotlin streaming XZ (filter 0x21 LZMA2) decompressor backed by Okio [BufferedSource].
 * Enforces a bounded dictionary cap (default 16 MiB) with lazy allocation so crafted headers
 * cannot trigger large upfront allocations, and verifies CRC32, CRC64, SHA-256, index CRC32,
 * and stream footer integrity.
 */
internal class PureXzSource(
    private val upstream: BufferedSource,
    private val maxDictBytes: Int = DEFAULT_MAX_DICT_BYTES,
) : Source {
    private val headerMagic = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
    private var streamInitialized = false
    private var seenStream = false
    private var streamFlagsByte0: Byte = 0
    private var streamFlagsByte1: Byte = 0
    private var streamBlockCount = 0L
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
    private var sha256Acc: StreamingSha256? = null

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (closed) throw IOException("XZ stream closed")
        if (byteCount < 0L) throw IllegalArgumentException("byteCount < 0: $byteCount")
        if (byteCount == 0L) return 0L
        if (eof && pendingOut.size == 0L) return -1L

        while (pendingOut.size == 0L && !eof) {
            SyncRequests.checkActive()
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
        var firstByte: Int? = null
        if (seenStream) {
            // XZ spec allows multiples of 4 zero bytes of Stream Padding between concatenated streams.
            var padZeroCount = 0
            while (!upstream.exhausted()) {
                val b = upstream.readByte().toInt() and 0xFF
                if (b == 0) {
                    padZeroCount++
                } else {
                    if (padZeroCount % 4 != 0) throw IOException("Invalid XZ stream padding alignment")
                    firstByte = b
                    break
                }
            }
            if (firstByte == null) {
                if (padZeroCount % 4 != 0) throw IOException("Invalid XZ trailing stream padding alignment")
                return false
            }
        } else {
            if (upstream.exhausted()) return false
        }
        val hdr = ByteArray(12)
        try {
            if (firstByte != null) {
                hdr[0] = firstByte.toByte()
                upstream.readByteArray(11L).copyInto(hdr, destinationOffset = 1)
            } else {
                upstream.readFully(hdr)
            }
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
        streamFlagsByte0 = hdr[6]
        streamFlagsByte1 = hdr[7]
        checkType = hdr[7].toInt() and 0xFF
        if (checkType != 0 && checkType != 1 && checkType != 4 && checkType != 10) {
            throw IOException("Unsupported XZ check type: $checkType")
        }
        streamBlockCount = 0L
        streamInitialized = true
        seenStream = true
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
        val rawDictProp = hdr[pos].toInt() and 0xFF
        if ((rawDictProp and 0xC0) != 0 || rawDictProp > 40) {
            throw IOException("Invalid LZMA2 dictionary property byte: 0x${rawDictProp.toString(16)}")
        }
        val dictProp = rawDictProp and 0x3F
        val rawDict = if (dictProp == 40) 0x7FFFFFFFL else {
            val bits = (2 or (dictProp and 1)).toLong()
            bits shl (dictProp / 2 + 11)
        }
        val effectiveCap = maxDictBytes.coerceIn(4096, HARD_MAX_DICT_BYTES)
        if (rawDict > effectiveCap.toLong()) {
            throw IOException("XZ dictionary size ($rawDict) exceeds limit ($effectiveCap)")
        }
        val effectiveDict = rawDict.toInt().coerceAtLeast(4096)
        if (dictBuf.size > effectiveDict) {
            dictBuf = ByteArray(0)
        }
        dictSize = effectiveDict
        resetDictionary()
        resetLzmaState(resetProps = true)
        propsSet = false
        blockCompressedBytes = 0L
        crc32Acc = 0
        crc64Acc = 0UL
        sha256Acc = if (checkType == 10) StreamingSha256() else null
        streamBlockCount++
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
                val expected = ByteArray(32)
                upstream.readFully(expected)
                val actual = sha256Acc?.finish() ?: throw IOException("Missing XZ SHA-256 state")
                if (!actual.contentEquals(expected)) throw IOException("XZ block SHA-256 mismatch")
                sha256Acc = null
            }
        }
        inBlock = false
    }

    private fun readIndexAndFooter() {
        var indexBytes = 1L // leading 0x00 indicator byte already read
        var indexCrc = crc32Step(0, 0)
        fun readIndexByte(): Int {
            val b = upstream.readByte().toInt() and 0xFF
            indexBytes++
            indexCrc = crc32Step(indexCrc, b)
            return b
        }
        fun readIndexVli(): Long {
            var b = readIndexByte()
            var value = (b and 0x7F).toLong()
            var shift = 7
            while ((b and 0x80) != 0) {
                if (shift > 56) throw IOException("XZ VLI overflow")
                b = readIndexByte()
                value = value or ((b and 0x7F).toLong() shl shift)
                shift += 7
            }
            return value
        }
        val count = readIndexVli()
        if (count < 0 || count != streamBlockCount || count > MAX_INDEX_RECORDS) {
            throw IOException("Invalid XZ index record count ($count != $streamBlockCount)")
        }
        for (i in 0 until count.toInt()) {
            if ((i and 0xFFF) == 0) SyncRequests.checkActive()
            readIndexVli() // unpadded size
            readIndexVli() // uncompressed size
        }
        val pad = ((4 - (indexBytes % 4)) % 4).toInt()
        for (i in 0 until pad) {
            if (readIndexByte() != 0) throw IOException("Non-zero XZ index padding")
        }
        val storedIndexCrcBuf = ByteArray(4)
        upstream.readFully(storedIndexCrcBuf)
        if (readUint32Le(storedIndexCrcBuf, 0) != indexCrc) {
            throw IOException("Corrupt XZ index CRC32")
        }
        val totalIndexSize = indexBytes + 4L
        val footer = ByteArray(12)
        upstream.readFully(footer)
        if (footer[10] != 0x59.toByte() || footer[11] != 0x5A.toByte()) {
            throw IOException("Invalid XZ stream footer magic")
        }
        val storedFooterCrc = readUint32Le(footer, 0)
        val calcFooterCrc = crc32(footer, 4, 6)
        if (storedFooterCrc != calcFooterCrc) {
            throw IOException("Corrupt XZ stream footer CRC32")
        }
        val backwardSize = ((readUint32Le(footer, 4).toLong() and 0xFFFFFFFFL) + 1L) * 4L
        if (backwardSize != totalIndexSize) {
            throw IOException("XZ stream footer backward size mismatch")
        }
        if (footer[8] != streamFlagsByte0 || footer[9] != streamFlagsByte1) {
            throw IOException("XZ stream footer flags mismatch")
        }
    }

    private fun resetDictionary() {
        dictPos = 0
        dictFull = false
        totalPos = 0L
        hasAnyOutput = false
    }

    private fun ensureDictCapacity(minRequired: Int) {
        if (dictBuf.size >= minRequired) return
        val cappedTarget = minOf(minRequired, dictSize)
        var nextSize = maxOf(dictBuf.size, INITIAL_DICT_ALLOC_BYTES)
        while (nextSize < cappedTarget && nextSize < dictSize) {
            val doubled = nextSize * 2
            nextSize = if (doubled <= 0 || doubled > dictSize) dictSize else doubled
        }
        nextSize = minOf(maxOf(nextSize, cappedTarget), dictSize)
        val next = ByteArray(nextSize)
        if (dictPos > 0 && dictBuf.isNotEmpty()) {
            dictBuf.copyInto(next, destinationOffset = 0, startIndex = 0, endIndex = minOf(dictPos, dictBuf.size))
        }
        dictBuf = next
    }

    private fun checkDistance(distance: Int) {
        if (distance < 0 || distance >= dictSize || (!dictFull && distance >= dictPos)) {
            throw IOException("Invalid LZMA2 back-reference distance $distance")
        }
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
        if (dictPos >= dictBuf.size) {
            ensureDictCapacity(dictPos + 1)
        }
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
        if (len <= 0) return
        if (!dictFull && dictPos + len > dictBuf.size) {
            ensureDictCapacity(minOf(dictPos + len, dictSize))
        }
        var i = 0
        while (i < len) {
            if (dictPos >= dictBuf.size) {
                ensureDictCapacity(dictPos + 1)
            }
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
                    checkDistance(rep0)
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
                            checkDistance(rep0)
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
                checkDistance(rep0)
                if (outCount + len.toLong() > uncompSize.toLong()) {
                    throw IOException("LZMA2 match overruns chunk uncompressed size")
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
            10 -> sha256Acc?.updateByte(b)
        }
    }

    private fun updateBlockCheckBytes(src: ByteArray, off: Int, len: Int) {
        when (checkType) {
            1 -> for (i in 0 until len) crc32Acc = crc32Step(crc32Acc, src[off + i].toInt() and 0xFF)
            4 -> for (i in 0 until len) crc64Acc = crc64Step(crc64Acc, src[off + i].toInt() and 0xFF)
            10 -> sha256Acc?.update(src, off, len)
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

    private class StreamingSha256 {
        private val h = intArrayOf(
            0x6a09e667, -0x4498517b, 0x3c6ef372, -0x5ab00ac6,
            0x510e527f, -0x64fa9774, 0x1f83d9ab, 0x5be0cd19,
        )
        private val block = ByteArray(64)
        private val w = IntArray(64)
        private var blockPos = 0
        private var totalBytes = 0L

        fun updateByte(b: Int) {
            block[blockPos++] = b.toByte()
            totalBytes++
            if (blockPos == 64) {
                compressBlock(block, 0)
                blockPos = 0
            }
        }

        fun update(src: ByteArray, off: Int, len: Int) {
            var pos = off
            var rem = len
            totalBytes += len.toLong()
            if (blockPos > 0) {
                val take = minOf(rem, 64 - blockPos)
                src.copyInto(block, destinationOffset = blockPos, startIndex = pos, endIndex = pos + take)
                blockPos += take
                pos += take
                rem -= take
                if (blockPos == 64) {
                    compressBlock(block, 0)
                    blockPos = 0
                }
            }
            while (rem >= 64) {
                compressBlock(src, pos)
                pos += 64
                rem -= 64
            }
            if (rem > 0) {
                src.copyInto(block, destinationOffset = 0, startIndex = pos, endIndex = pos + rem)
                blockPos = rem
            }
        }

        fun finish(): ByteArray {
            val bitLen = totalBytes * 8L
            block[blockPos++] = 0x80.toByte()
            if (blockPos > 56) {
                block.fill(0, blockPos, 64)
                compressBlock(block, 0)
                blockPos = 0
            }
            block.fill(0, blockPos, 56)
            for (i in 0 until 8) {
                block[56 + i] = ((bitLen ushr (56 - i * 8)) and 0xFFL).toByte()
            }
            compressBlock(block, 0)
            blockPos = 0
            return ByteArray(32).also { out ->
                for (i in 0 until 8) {
                    val v = h[i]
                    out[i * 4] = (v ushr 24).toByte()
                    out[i * 4 + 1] = (v ushr 16).toByte()
                    out[i * 4 + 2] = (v ushr 8).toByte()
                    out[i * 4 + 3] = v.toByte()
                }
            }
        }

        private fun compressBlock(data: ByteArray, off: Int) {
            for (t in 0 until 16) {
                val base = off + t * 4
                w[t] = ((data[base].toInt() and 0xFF) shl 24) or
                    ((data[base + 1].toInt() and 0xFF) shl 16) or
                    ((data[base + 2].toInt() and 0xFF) shl 8) or
                    (data[base + 3].toInt() and 0xFF)
            }
            for (t in 16 until 64) {
                val wm15 = w[t - 15]
                val s0 = wm15.rotateRight(7) xor wm15.rotateRight(18) xor (wm15 ushr 3)
                val wm2 = w[t - 2]
                val s1 = wm2.rotateRight(17) xor wm2.rotateRight(19) xor (wm2 ushr 10)
                w[t] = w[t - 16] + s0 + w[t - 7] + s1
            }
            var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
            var e = h[4]; var f = h[5]; var g = h[6]; var hv = h[7]
            for (t in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = hv + s1 + ch + SHA256_K[t] + w[t]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj
                hv = g; g = f; f = e; e = d + temp1
                d = c; c = b; b = a; a = temp1 + temp2
            }
            h[0] += a; h[1] += b; h[2] += c; h[3] += d
            h[4] += e; h[5] += f; h[6] += g; h[7] += hv
        }
    }

    private companion object {
        private const val DEFAULT_MAX_DICT_BYTES = 16 * 1024 * 1024
        private const val HARD_MAX_DICT_BYTES = 16 * 1024 * 1024
        private const val INITIAL_DICT_ALLOC_BYTES = 64 * 1024
        private const val MAX_INDEX_RECORDS = 1_000_000L

        private val SHA256_K = intArrayOf(
            0x428a2f98, 0x71374491, -0x4a3f0431, -0x164a245b, 0x3956c25b, 0x59f111f1, -0x6dc07d5c, -0x54e3a12b,
            -0x27f85568, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, -0x7f214e02, -0x6423f959, -0x3e640e8c,
            -0x1b64963f, -0x1041b87a, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            -0x67c1aeae, -0x57ce3993, -0x4ffcd838, -0x40a68039, -0x391ff40d, -0x2a586eb9, 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, -0x7e3d36d2, -0x6d8dd37b,
            -0x5d40175f, -0x57e599b5, -0x3db47490, -0x3893ae5d, -0x2e6d17e7, -0x2966f9dc, -0x0bf1ca7b, 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
            0x748f82ee, 0x78a5636f, -0x7b3787ec, -0x7338fdf8, -0x6f410006, -0x5baf9315, -0x41065c09, -0x398e870e,
        )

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
