package com.dialbird.app.data.ingest

import okio.BufferedSource

internal expect fun platformResolveSingleByteCharsetTable(charsetName: String): CharArray?

internal sealed class XmlDecodedEncoding {
    data object Utf8 : XmlDecodedEncoding()
    data object Utf16Be : XmlDecodedEncoding()
    data object Utf16Le : XmlDecodedEncoding()
    data object Utf32Be : XmlDecodedEncoding()
    data object Utf32Le : XmlDecodedEncoding()
    class SingleByte(val table: CharArray) : XmlDecodedEncoding()
}

internal object XmlCharsetSniffer {
    private const val PROLOG_SNIFF_BYTES = 1024
    private val XML_ENCODING_RE = Regex("""\bencoding\s*=\s*(?:"([A-Za-z][A-Za-z0-9._+-]*)"|'([A-Za-z][A-Za-z0-9._+-]*)')""")

    private val ISO_8859_1_TABLE = CharArray(256) { i -> i.toChar() }

    private val WINDOWS_1252_EXTRA = charArrayOf(
        '\u20AC', '\uFFFD', '\u201A', '\u0192', '\u201E', '\u2026', '\u2020', '\u2021',
        '\u02C6', '\u2030', '\u0160', '\u2039', '\u0152', '\uFFFD', '\u017D', '\uFFFD',
        '\uFFFD', '\u2018', '\u2019', '\u201C', '\u201D', '\u2022', '\u2013', '\u2014',
        '\u02DC', '\u2122', '\u0161', '\u203A', '\u0153', '\uFFFD', '\u017E', '\u0178',
    )

    private val WINDOWS_1252_TABLE = CharArray(256) { i ->
        if (i in 0x80..0x9F) WINDOWS_1252_EXTRA[i - 0x80] else i.toChar()
    }

    private fun isXmlPrologLeadByte(v: Int): Boolean =
        v == 0x3C || v == 0x3F || v == 0x20 || v == 0x09 || v == 0x0A || v == 0x0D

    fun sniffAndSkipBom(source: BufferedSource, fallbackCharsetName: String?): XmlDecodedEncoding {
        source.request(PROLOG_SNIFF_BYTES.toLong())
        val n = minOf(source.buffer.size, PROLOG_SNIFF_BYTES.toLong()).toInt()
        if (n == 0) {
            return resolveFallbackOrUtf8(fallbackCharsetName)
        }
        val buf = ByteArray(n)
        source.peek().readFully(buf)
        fun u(i: Int): Int = buf[i].toInt() and 0xFF

        // 1. BOM checks (4-byte before 2-byte)
        if (n >= 4 && u(0) == 0x00 && u(1) == 0x00 && u(2) == 0xFE && u(3) == 0xFF) {
            source.skip(4)
            return XmlDecodedEncoding.Utf32Be
        }
        if (n >= 4 && u(0) == 0xFF && u(1) == 0xFE && u(2) == 0x00 && u(3) == 0x00) {
            source.skip(4)
            return XmlDecodedEncoding.Utf32Le
        }
        if (n >= 3 && u(0) == 0xEF && u(1) == 0xBB && u(2) == 0xBF) {
            source.skip(3)
            return XmlDecodedEncoding.Utf8
        }
        if (n >= 2 && u(0) == 0xFE && u(1) == 0xFF) {
            source.skip(2)
            return XmlDecodedEncoding.Utf16Be
        }
        if (n >= 2 && u(0) == 0xFF && u(1) == 0xFE) {
            source.skip(2)
            return XmlDecodedEncoding.Utf16Le
        }

        // 2. BOM-less UTF-32 / UTF-16 prolog sniff
        if (n >= 4) {
            if (u(0) == 0x00 && u(1) == 0x00 && u(2) == 0x00 && isXmlPrologLeadByte(u(3))) {
                return XmlDecodedEncoding.Utf32Be
            }
            if (isXmlPrologLeadByte(u(0)) && u(1) == 0x00 && u(2) == 0x00 && u(3) == 0x00) {
                return XmlDecodedEncoding.Utf32Le
            }
            if (u(0) == 0x00 && isXmlPrologLeadByte(u(1)) && u(2) == 0x00 && u(3) in 0x09..0x7E) {
                return XmlDecodedEncoding.Utf16Be
            }
            if (isXmlPrologLeadByte(u(0)) && u(1) == 0x00 && u(2) in 0x09..0x7E && u(3) == 0x00) {
                return XmlDecodedEncoding.Utf16Le
            }
        }

        // 3. Single-byte XML declaration encoding="..."
        val prolog = buildString(n) {
            for (i in 0 until n) append(u(i).toChar())
        }.trimStart()
        if (prolog.startsWith("<?xml") && prolog.length > 5 && prolog[5].isWhitespace()) {
            val endDecl = prolog.indexOf("?>")
            if (endDecl > 5) {
                val decl = prolog.substring(0, endDecl)
                val encMatch = XML_ENCODING_RE.find(decl)
                val encName = encMatch?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                if (!encName.isNullOrBlank()) {
                    resolveCharsetName(encName)?.let { return it }
                }
            }
        }

        // 4. HTTP Content-Type charset fallback
        return resolveFallbackOrUtf8(fallbackCharsetName)
    }

    private fun resolveFallbackOrUtf8(charsetName: String?): XmlDecodedEncoding {
        if (charsetName.isNullOrBlank()) return XmlDecodedEncoding.Utf8
        val resolved = resolveCharsetName(charsetName) ?: return XmlDecodedEncoding.Utf8
        // HTTP header fallback should only switch single-byte ASCII-compatible or UTF-8
        return if (resolved is XmlDecodedEncoding.SingleByte || resolved is XmlDecodedEncoding.Utf8) {
            resolved
        } else {
            XmlDecodedEncoding.Utf8
        }
    }

    fun windows1252CodePoint(byte: Int): Int = WINDOWS_1252_TABLE[byte].code

    internal fun resolveCharsetName(rawName: String): XmlDecodedEncoding? {
        val norm = rawName.trim().uppercase().replace('_', '-')
        return when (norm) {
            "UTF-8", "UTF8" -> XmlDecodedEncoding.Utf8
            "UTF-16BE" -> XmlDecodedEncoding.Utf16Be
            "UTF-16LE" -> XmlDecodedEncoding.Utf16Le
            "UTF-32BE" -> XmlDecodedEncoding.Utf32Be
            "UTF-32LE" -> XmlDecodedEncoding.Utf32Le
            "ISO-8859-1", "ISO8859-1", "LATIN1", "ISO-LATIN-1", "US-ASCII", "ASCII" ->
                XmlDecodedEncoding.SingleByte(ISO_8859_1_TABLE)
            "WINDOWS-1252", "CP1252" ->
                XmlDecodedEncoding.SingleByte(WINDOWS_1252_TABLE)
            else -> {
                if (norm.startsWith("GB") || norm.startsWith("EUC") || norm.startsWith("BIG5") ||
                    norm.startsWith("ISO-2022") || norm in setOf("SHIFT-JIS", "SHIFTJIS", "SJIS", "MS-KANJI",
                        "WINDOWS-31J", "CP932", "CP936", "CP949", "CP950", "WINDOWS-936", "WINDOWS-949")
                ) throw okio.IOException("Unsupported multibyte XMLTV encoding: $norm")
                val table = platformResolveSingleByteCharsetTable(rawName.trim()) ?: return null
                XmlDecodedEncoding.SingleByte(table)
            }
        }
    }
}

internal class StreamingXmlCharReader(
    private val source: BufferedSource,
    private val encoding: XmlDecodedEncoding,
) {
    private val rawBuf = ByteArray(8192)
    private var rawPos = 0
    private var rawLen = 0
    private var rawEof = false

    private val charBuf = CharArray(8192)
    private var bufPos = 0
    private var bufLen = 0
    private var pushback = IntArray(64)
    private var pushLen = 0
    private var atStart = true

    fun nextChar(): Int {
        while (true) {
            val c = readRawChar()
            if (c < 0) return -1
            if (atStart) {
                atStart = false
                if (c == 0xFEFF) continue
            }
            if (isLegalXmlCharCode(c)) return c
        }
    }

    fun pushBack(ch: Int) {
        if (ch < 0) return
        if (pushLen >= pushback.size) {
            if (pushback.size >= MAX_PUSHBACK) {
                throw okio.IOException("XML pushback buffer overflow")
            }
            pushback = pushback.copyOf(minOf(pushback.size * 2, MAX_PUSHBACK))
        }
        pushback[pushLen++] = ch
    }

    /** Moves to the next [stop] and leaves it unread. False at the end of the document. */
    fun skipUntil(stop: Char): Boolean {
        while (pushLen > 0) {
            if (pushback[pushLen - 1] == stop.code) return true
            pushLen--
        }
        atStart = false
        while (bufPos < bufLen) {
            if (charBuf[bufPos] == stop) return true
            bufPos++
        }
        if (encoding === XmlDecodedEncoding.Utf8 && stop.code < 0x80) {
            val stopByte = stop.code.toByte()
            while (rawPos < rawLen || ensureRawBytes(1)) {
                while (rawPos < rawLen) {
                    if (rawBuf[rawPos] == stopByte) return true
                    rawPos++
                }
            }
            return false
        }
        while (refill()) {
            while (bufPos < bufLen) {
                if (charBuf[bufPos] == stop) return true
                bufPos++
            }
        }
        return false
    }

    /**
     * Advances past the remainder of a start tag (starting with already-read [initialChar]) through
     * its closing unquoted `'>'`. Returns `false` on EOF before `'>'`.
     */
    fun skipTagRemainder(initialChar: Int): Boolean {
        var cur = initialChar
        var quote = 0
        while (cur >= 0) {
            if (quote != 0) {
                if (cur == quote) quote = 0
            } else {
                if (cur == '>'.code) return true
                if (cur == '"'.code || cur == '\''.code) quote = cur
            }
            if (pushLen == 0) {
                while (bufPos < bufLen) {
                    val c = charBuf[bufPos++].code
                    if (quote != 0) {
                        if (c == quote) quote = 0
                    } else {
                        if (c == '>'.code) return true
                        if (c == '"'.code || c == '\''.code) quote = c
                    }
                }
                if (encoding === XmlDecodedEncoding.Utf8) {
                    while (rawPos < rawLen || ensureRawBytes(1)) {
                        while (rawPos < rawLen) {
                            val b = rawBuf[rawPos++].toInt()
                            if (quote != 0) {
                                if (b == quote) quote = 0
                            } else {
                                if (b == '>'.code) return true
                                if (b == '"'.code || b == '\''.code) quote = b
                            }
                        }
                    }
                    return false
                }
            }
            cur = nextChar()
        }
        return false
    }

    fun pushBackChars(chars: IntArray, count: Int) {
        for (i in count - 1 downTo 0) {
            pushBack(chars[i])
        }
    }

    private fun readRawChar(): Int {
        if (pushLen > 0) {
            return pushback[--pushLen]
        }
        if (bufPos >= bufLen) {
            if (!refill()) return -1
        }
        return charBuf[bufPos++].code
    }

    private fun ensureRawBytes(minBytes: Int): Boolean {
        if (rawLen - rawPos >= minBytes) return true
        if (rawEof) return false
        val rem = rawLen - rawPos
        if (rawPos > 0) {
            if (rem > 0) rawBuf.copyInto(rawBuf, destinationOffset = 0, startIndex = rawPos, endIndex = rawLen)
            rawPos = 0
            rawLen = rem
        }
        while (rawLen < minBytes) {
            val n = source.read(rawBuf, rawLen, rawBuf.size - rawLen)
            if (n < 0) {
                rawEof = true
                return false
            }
            if (n == 0) continue
            rawLen += n
        }
        return true
    }

    private fun refill(): Boolean {
        bufPos = 0
        bufLen = 0
        if (rawPos >= rawLen && !ensureRawBytes(1)) return false
        when (encoding) {
            XmlDecodedEncoding.Utf8 -> {
                while (bufLen < charBuf.size - 1) {
                    if (rawPos >= rawLen) {
                        if (bufLen > 0) break
                        if (!ensureRawBytes(1)) break
                    }
                    // Fast contiguous ASCII loop directly on rawBuf (zero Okio Buffer.get walks)
                    while (rawPos < rawLen && bufLen < charBuf.size - 1) {
                        val b = rawBuf[rawPos].toInt()
                        if (b < 0) break
                        charBuf[bufLen++] = b.toChar()
                        rawPos++
                    }
                    if (rawPos >= rawLen || bufLen >= charBuf.size - 1) continue
                    val b0 = rawBuf[rawPos].toInt() and 0xFF
                    val expectedLen = when {
                        (b0 and 0xE0) == 0xC0 -> 2
                        (b0 and 0xF0) == 0xE0 -> 3
                        (b0 and 0xF8) == 0xF0 -> 4
                        else -> 0
                    }
                    if (expectedLen == 0) {
                        rawPos++
                        appendCodePointToBuf(0xFFFD)
                        continue
                    }
                    if (rawLen - rawPos < expectedLen) {
                        if (bufLen > 0) break
                        if (!ensureRawBytes(expectedLen)) {
                            // EOF mid-sequence: consume lead + any continuation bytes and emit U+FFFD
                            rawPos++
                            while (rawPos < rawLen && ((rawBuf[rawPos].toInt() and 0xC0) == 0x80)) {
                                rawPos++
                            }
                            appendCodePointToBuf(0xFFFD)
                            continue
                        }
                    }
                    val b1 = rawBuf[rawPos + 1].toInt() and 0xFF
                    if ((b1 and 0xC0) != 0x80) {
                        rawPos++
                        appendCodePointToBuf(0xFFFD)
                        continue
                    }
                    when (expectedLen) {
                        2 -> {
                            rawPos += 2
                            val cp = ((b0 and 0x1F) shl 6) or (b1 and 0x3F)
                            appendCodePointToBuf(if (cp >= 0x80) cp else 0xFFFD)
                        }
                        3 -> {
                            val b2 = rawBuf[rawPos + 2].toInt() and 0xFF
                            if ((b2 and 0xC0) != 0x80) {
                                rawPos += 2
                                appendCodePointToBuf(0xFFFD)
                            } else {
                                rawPos += 3
                                val cp = ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
                                appendCodePointToBuf(if (cp >= 0x800 && cp !in 0xD800..0xDFFF) cp else 0xFFFD)
                            }
                        }
                        4 -> {
                            val b2 = rawBuf[rawPos + 2].toInt() and 0xFF
                            if ((b2 and 0xC0) != 0x80) {
                                rawPos += 2
                                appendCodePointToBuf(0xFFFD)
                            } else {
                                val b3 = rawBuf[rawPos + 3].toInt() and 0xFF
                                if ((b3 and 0xC0) != 0x80) {
                                    rawPos += 3
                                    appendCodePointToBuf(0xFFFD)
                                } else {
                                    rawPos += 4
                                    val cp = ((b0 and 0x07) shl 18) or ((b1 and 0x3F) shl 12) or ((b2 and 0x3F) shl 6) or (b3 and 0x3F)
                                    appendCodePointToBuf(if (cp in 0x10000..0x10FFFF) cp else 0xFFFD)
                                }
                            }
                        }
                    }
                }
            }
            is XmlDecodedEncoding.SingleByte -> {
                val table = encoding.table
                while (rawPos < rawLen && bufLen < charBuf.size) {
                    charBuf[bufLen++] = table[rawBuf[rawPos++].toInt() and 0xFF]
                }
            }
            XmlDecodedEncoding.Utf16Be -> {
                while (bufLen < charBuf.size - 1) {
                    if (rawLen - rawPos < 2) {
                        if (bufLen > 0) break
                        if (!ensureRawBytes(2)) {
                            consumeTrailingIncompleteUnit()
                            break
                        }
                    }
                    val hi = rawBuf[rawPos++].toInt() and 0xFF
                    val lo = rawBuf[rawPos++].toInt() and 0xFF
                    charBuf[bufLen++] = ((hi shl 8) or lo).toChar()
                }
            }
            XmlDecodedEncoding.Utf16Le -> {
                while (bufLen < charBuf.size - 1) {
                    if (rawLen - rawPos < 2) {
                        if (bufLen > 0) break
                        if (!ensureRawBytes(2)) {
                            consumeTrailingIncompleteUnit()
                            break
                        }
                    }
                    val lo = rawBuf[rawPos++].toInt() and 0xFF
                    val hi = rawBuf[rawPos++].toInt() and 0xFF
                    charBuf[bufLen++] = ((hi shl 8) or lo).toChar()
                }
            }
            XmlDecodedEncoding.Utf32Be -> {
                while (bufLen < charBuf.size - 1) {
                    if (rawLen - rawPos < 4) {
                        if (bufLen > 0) break
                        if (!ensureRawBytes(4)) {
                            consumeTrailingIncompleteUnit()
                            break
                        }
                    }
                    val b0 = rawBuf[rawPos++].toInt() and 0xFF
                    val b1 = rawBuf[rawPos++].toInt() and 0xFF
                    val b2 = rawBuf[rawPos++].toInt() and 0xFF
                    val b3 = rawBuf[rawPos++].toInt() and 0xFF
                    appendCodePointToBuf((b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3)
                }
            }
            XmlDecodedEncoding.Utf32Le -> {
                while (bufLen < charBuf.size - 1) {
                    if (rawLen - rawPos < 4) {
                        if (bufLen > 0) break
                        if (!ensureRawBytes(4)) {
                            consumeTrailingIncompleteUnit()
                            break
                        }
                    }
                    val b0 = rawBuf[rawPos++].toInt() and 0xFF
                    val b1 = rawBuf[rawPos++].toInt() and 0xFF
                    val b2 = rawBuf[rawPos++].toInt() and 0xFF
                    val b3 = rawBuf[rawPos++].toInt() and 0xFF
                    appendCodePointToBuf((b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0)
                }
            }
        }
        return bufLen > 0
    }

    private fun consumeTrailingIncompleteUnit() {
        if (bufLen < charBuf.size - 1 && rawLen > rawPos) {
            rawPos = rawLen
            appendCodePointToBuf(0xFFFD)
        }
    }

    private fun appendCodePointToBuf(cp: Int) {
        if (cp in 0..0xFFFF && cp !in 0xD800..0xDFFF) {
            charBuf[bufLen++] = cp.toChar()
        } else if (cp in 0x10000..0x10FFFF) {
            val off = cp - 0x10000
            charBuf[bufLen++] = ((off ushr 10) + 0xD800).toChar()
            charBuf[bufLen++] = ((off and 0x3FF) + 0xDC00).toChar()
        } else {
            charBuf[bufLen++] = '\uFFFD'
        }
    }

    private fun isLegalXmlCharCode(c: Int): Boolean {
        if (c < 0x20) return c == 0x09 || c == 0x0A || c == 0x0D
        if (c == 0xFFFE || c == 0xFFFF) return false
        return true
    }

    private companion object {
        private const val MAX_PUSHBACK = 4096
    }
}

internal interface XmltvPullCallbacks {
    fun wantsText(): Boolean = true

    /** Return `true` immediately after `onStartElement` to skip the element's entire subtree raw-byte fast. */
    fun shouldSkipElement(tagLower: String): Boolean = false

    fun onStartElement(
        tagLower: String,
        attrId: String?,
        attrChannel: String?,
        attrStart: String?,
        attrStop: String?,
        attrSrc: String?,
        attrCatchupId: String? = null,
        attrSystem: String? = null,
    )

    fun onCharacters(text: String)

    fun onEndElement(tagLower: String)

    /** The open programme or channel is malformed and will not get its end element. */
    fun onDiscardEntry() = Unit
}

internal class PureXmltvPullParser(
    private val reader: StreamingXmlCharReader,
) {
    private val nameSb = StringBuilder(32)
    private val attrNameSb = StringBuilder(32)
    private var attrValSb = StringBuilder(128)
    private val textSb = StringBuilder(256)
    private val entityLookahead = IntArray(32)
    private val elementStack = ArrayList<String>(16)
    private var sawRootTv = false
    private var damagedEntries = 0

    companion object {
        private const val MAX_ELEMENT_DEPTH = 256
        private const val MAX_DAMAGED_ENTRIES = 100
        internal const val MAX_NAME_CHARS = 256
        internal const val MAX_ATTR_VALUE_CHARS = 8_192
        private const val ATTR_SB_SHRINK_THRESHOLD = 1_024

        private const val TAG_TV = "tv"
        private const val TAG_NEW = "new"
        private const val TAG_DESC = "desc"
        private const val TAG_ICON = "icon"
        private const val TAG_LIVE = "live"
        private const val TAG_DATE = "date"
        private const val TAG_TITLE = "title"
        private const val TAG_VALUE = "value"
        private const val TAG_RATING = "rating"
        private const val TAG_CHANNEL = "channel"
        private const val TAG_CATEGORY = "category"
        private const val TAG_PREMIERE = "premiere"
        private const val TAG_PROGRAMME = "programme"
        private const val TAG_SUB_TITLE = "sub-title"
        private const val TAG_EPISODE_NUM = "episode-num"
        private const val TAG_STAR_RATING = "star-rating"
        private const val TAG_DISPLAY_NAME = "display-name"
        private const val TAG_PREVIOUSLY_SHOWN = "previously-shown"

        private const val ATTR_ID = "id"
        private const val ATTR_SRC = "src"
        private const val ATTR_STOP = "stop"
        private const val ATTR_START = "start"
        private const val ATTR_SYSTEM = "system"
        private const val ATTR_CHANNEL = "channel"
        private const val ATTR_CATCHUP_ID = "catchup-id"

        internal fun internTagName(sb: StringBuilder): String = when (sb.length) {
            2 -> if (TAG_TV.contentEquals(sb)) TAG_TV else sb.toString()
            3 -> if (TAG_NEW.contentEquals(sb)) TAG_NEW else sb.toString()
            4 -> when (sb[0]) {
                'd' -> when {
                    TAG_DESC.contentEquals(sb) -> TAG_DESC
                    TAG_DATE.contentEquals(sb) -> TAG_DATE
                    else -> sb.toString()
                }
                'i' -> if (TAG_ICON.contentEquals(sb)) TAG_ICON else sb.toString()
                'l' -> if (TAG_LIVE.contentEquals(sb)) TAG_LIVE else sb.toString()
                else -> sb.toString()
            }
            5 -> when (sb[0]) {
                't' -> if (TAG_TITLE.contentEquals(sb)) TAG_TITLE else sb.toString()
                'v' -> if (TAG_VALUE.contentEquals(sb)) TAG_VALUE else sb.toString()
                else -> sb.toString()
            }
            6 -> if (TAG_RATING.contentEquals(sb)) TAG_RATING else sb.toString()
            7 -> if (TAG_CHANNEL.contentEquals(sb)) TAG_CHANNEL else sb.toString()
            8 -> when (sb[0]) {
                'c' -> if (TAG_CATEGORY.contentEquals(sb)) TAG_CATEGORY else sb.toString()
                'p' -> if (TAG_PREMIERE.contentEquals(sb)) TAG_PREMIERE else sb.toString()
                else -> sb.toString()
            }
            9 -> when (sb[0]) {
                'p' -> if (TAG_PROGRAMME.contentEquals(sb)) TAG_PROGRAMME else sb.toString()
                's' -> if (TAG_SUB_TITLE.contentEquals(sb)) TAG_SUB_TITLE else sb.toString()
                else -> sb.toString()
            }
            11 -> when (sb[0]) {
                'e' -> if (TAG_EPISODE_NUM.contentEquals(sb)) TAG_EPISODE_NUM else sb.toString()
                's' -> if (TAG_STAR_RATING.contentEquals(sb)) TAG_STAR_RATING else sb.toString()
                else -> sb.toString()
            }
            12 -> if (TAG_DISPLAY_NAME.contentEquals(sb)) TAG_DISPLAY_NAME else sb.toString()
            16 -> if (TAG_PREVIOUSLY_SHOWN.contentEquals(sb)) TAG_PREVIOUSLY_SHOWN else sb.toString()
            else -> sb.toString()
        }
    }

    fun parse(callbacks: XmltvPullCallbacks) {
        while (parseStep(callbacks)) {
            // Pulls one XML token/text span per step
        }
    }

    fun parseStep(callbacks: XmltvPullCallbacks): Boolean {
        val c = reader.nextChar()
        if (c < 0) {
            if (!sawRootTv) {
                throw okio.IOException("Invalid or truncated XMLTV: missing <tv> root element")
            }
            if (elementStack.isNotEmpty()) {
                throw okio.IOException("Truncated XMLTV: unclosed <${elementStack.last()}> at EOF")
            }
            return false
        }
        if (c == '<'.code) {
            parseLtConstruct(callbacks)
        } else {
            reader.pushBack(c)
            parseText(callbacks)
        }
        return true
    }

    private fun parseText(callbacks: XmltvPullCallbacks) {
        if (!callbacks.wantsText()) {
            reader.skipUntil('<')
            return
        }
        textSb.setLength(0)
        var anyNonWhitespace = false
        var emittedChunk = false
        while (true) {
            val c = reader.nextChar()
            if (c < 0) break
            if (c == '<'.code) {
                reader.pushBack(c)
                break
            }
            if (c == '&'.code) {
                val beforeLen = textSb.length
                appendResolvedEntityOrLiteralAmp(textSb)
                if (!anyNonWhitespace) {
                    for (i in beforeLen until textSb.length) {
                        if (!isXmlWhitespace(textSb[i].code)) {
                            anyNonWhitespace = true
                            break
                        }
                    }
                }
            } else {
                if (!anyNonWhitespace && !isXmlWhitespace(c)) anyNonWhitespace = true
                textSb.append(c.toChar())
            }
            if (textSb.length >= 4096) {
                callbacks.onCharacters(textSb.toString())
                textSb.setLength(0)
                emittedChunk = true
            }
        }
        if (textSb.isNotEmpty() && (emittedChunk || anyNonWhitespace)) {
            callbacks.onCharacters(textSb.toString())
        }
    }

    private fun parseLtConstruct(callbacks: XmltvPullCallbacks) {
        val first = reader.nextChar()
        if (first < 0) throw okio.IOException("Truncated XMLTV: unexpected EOF after '<'")
        when (first) {
            '?'.code -> skipProcessingInstruction()
            '!'.code -> parseBangConstruct(callbacks)
            '/'.code -> parseEndTag(callbacks)
            else -> {
                reader.pushBack(first)
                parseStartTag(callbacks)
            }
        }
    }

    private fun parseEndTag(callbacks: XmltvPullCallbacks) {
        nameSb.setLength(0)
        var closed = false
        while (true) {
            val c = reader.nextChar()
            if (c < 0) break
            if (c == '>'.code) {
                closed = true
                break
            }
            if (!isXmlWhitespace(c)) {
                if (nameSb.length >= MAX_NAME_CHARS) {
                    throw okio.IOException("Malformed XMLTV: end tag name exceeds $MAX_NAME_CHARS characters")
                }
                nameSb.append(asciiLowerChar(c.toChar()))
            }
        }
        if (!closed) {
            throw okio.IOException("Truncated XMLTV: unterminated end tag </$nameSb>")
        }
        if (nameSb.isEmpty()) {
            throw okio.IOException("Malformed XMLTV: empty end tag </>")
        }
        val open = elementStack.lastOrNull()
            ?: throw okio.IOException("Malformed XMLTV: unexpected </$nameSb> outside <tv>")
        if (open.contentEquals(nameSb)) {
            elementStack.removeAt(elementStack.size - 1)
            callbacks.onEndElement(open)
        } else {
            // A stray end tag closes nothing. One that matches further out also closes what was left open inside it.
            val match = elementStack.lastIndexOf(internTagName(nameSb))
            if (match == 0) throw okio.IOException("Truncated XMLTV: </tv> inside <$open>")
            discardDamaged(callbacks, if (match < 0) elementStack.size else match)
        }
    }

    /** Drops the entry being read and closes the elements from [depth] on, so one damaged entry costs only itself. */
    private fun discardDamaged(callbacks: XmltvPullCallbacks, depth: Int) {
        if (++damagedEntries > MAX_DAMAGED_ENTRIES) {
            throw okio.IOException("Malformed XMLTV: more than $MAX_DAMAGED_ENTRIES damaged entries")
        }
        while (elementStack.size > depth) elementStack.removeAt(elementStack.size - 1)
        callbacks.onDiscardEntry()
    }

    private fun parseStartTag(callbacks: XmltvPullCallbacks) {
        nameSb.setLength(0)
        var c = reader.nextChar()
        while (c >= 0 && isXmlWhitespace(c)) {
            c = reader.nextChar()
        }
        while (c >= 0 && !isXmlWhitespace(c) && c != '>'.code && c != '/'.code) {
            if (nameSb.length >= MAX_NAME_CHARS) {
                throw okio.IOException("Malformed XMLTV: start tag name exceeds $MAX_NAME_CHARS characters")
            }
            nameSb.append(asciiLowerChar(c.toChar()))
            c = reader.nextChar()
        }
        if (nameSb.isEmpty() || c < 0) {
            throw okio.IOException("Malformed or truncated XMLTV start tag <$nameSb>")
        }
        finishStartTagLoop(internTagName(nameSb), c, callbacks)
    }

    private fun finishStartTagLoop(
        initialTagLower: String,
        initialChar: Int,
        callbacks: XmltvPullCallbacks,
    ) {
        var tagLower = initialTagLower
        var c = initialChar
        while (true) {
            val trackAttrs = tagLower == TAG_CHANNEL || tagLower == TAG_PROGRAMME || tagLower == TAG_ICON ||
                tagLower == TAG_EPISODE_NUM || tagLower == TAG_RATING
            var attrId: String? = null
            var attrChannel: String? = null
            var attrStart: String? = null
            var attrStop: String? = null
            var attrSrc: String? = null
            var attrCatchupId: String? = null
            var attrSystem: String? = null
            var selfClosing = false

            while (c >= 0) {
                while (c >= 0 && isXmlWhitespace(c)) {
                    c = reader.nextChar()
                }
                if (c < 0) break
                if (c == '>'.code) break
                if (c == '/'.code) {
                    val next = reader.nextChar()
                    if (next < 0) {
                        throw okio.IOException("Truncated XMLTV self-closing tag <$tagLower/>")
                    }
                    if (next == '>'.code) {
                        selfClosing = true
                        break
                    }
                    c = next
                    continue
                }

                // Attribute name
                attrNameSb.setLength(0)
                while (c >= 0 && !isXmlWhitespace(c) && c != '='.code && c != '>'.code && c != '/'.code) {
                    if (attrNameSb.length >= MAX_NAME_CHARS) {
                        throw okio.IOException("Malformed XMLTV: attribute name exceeds $MAX_NAME_CHARS characters")
                    }
                    attrNameSb.append(asciiLowerChar(c.toChar()))
                    c = reader.nextChar()
                }
                while (c >= 0 && isXmlWhitespace(c)) {
                    c = reader.nextChar()
                }
                if (c == '='.code) {
                    c = reader.nextChar()
                    while (c >= 0 && isXmlWhitespace(c)) {
                        c = reader.nextChar()
                    }
                    val matchedAttr: String? = if (!trackAttrs) null else when (tagLower) {
                        TAG_CHANNEL -> if (ATTR_ID.contentEquals(attrNameSb)) ATTR_ID else null
                        TAG_PROGRAMME -> when (attrNameSb.length) {
                            4 -> if (ATTR_STOP.contentEquals(attrNameSb)) ATTR_STOP else null
                            5 -> if (ATTR_START.contentEquals(attrNameSb)) ATTR_START else null
                            7 -> if (ATTR_CHANNEL.contentEquals(attrNameSb)) ATTR_CHANNEL else null
                            10 -> if (ATTR_CATCHUP_ID.contentEquals(attrNameSb)) ATTR_CATCHUP_ID else null
                            else -> null
                        }
                        TAG_ICON -> if (ATTR_SRC.contentEquals(attrNameSb)) ATTR_SRC else null
                        TAG_EPISODE_NUM, TAG_RATING -> if (ATTR_SYSTEM.contentEquals(attrNameSb)) ATTR_SYSTEM else null
                        else -> null
                    }
                    val wantThisAttr = matchedAttr != null
                    if (wantThisAttr) {
                        if (attrValSb.length > ATTR_SB_SHRINK_THRESHOLD) {
                            attrValSb = StringBuilder(128)
                        } else {
                            attrValSb.setLength(0)
                        }
                    }
                    if (c == '"'.code || c == '\''.code) {
                        val quote = c
                        c = reader.nextChar()
                        while (c >= 0 && c != quote) {
                            if (wantThisAttr && attrValSb.length < MAX_ATTR_VALUE_CHARS) {
                                if (c == '&'.code) {
                                    appendResolvedEntityOrLiteralAmp(attrValSb)
                                    if (attrValSb.length > MAX_ATTR_VALUE_CHARS) {
                                        attrValSb.setLength(MAX_ATTR_VALUE_CHARS)
                                    }
                                } else {
                                    attrValSb.append(c.toChar())
                                }
                            }
                            c = reader.nextChar()
                        }
                        if (c != quote) {
                            throw okio.IOException("Truncated XMLTV: unterminated attribute value in <$tagLower>")
                        }
                        c = reader.nextChar()
                    } else {
                        while (c >= 0 && !isXmlWhitespace(c) && c != '>'.code && c != '/'.code) {
                            if (wantThisAttr && attrValSb.length < MAX_ATTR_VALUE_CHARS) {
                                attrValSb.append(c.toChar())
                            }
                            c = reader.nextChar()
                        }
                    }
                    if (matchedAttr != null) {
                        val v = attrValSb.toString()
                        if (attrValSb.length > ATTR_SB_SHRINK_THRESHOLD) {
                            attrValSb = StringBuilder(128)
                        } else {
                            attrValSb.setLength(0)
                        }
                        when (matchedAttr) {
                            ATTR_ID -> if (attrId == null) attrId = v
                            ATTR_CHANNEL -> if (attrChannel == null) attrChannel = v
                            ATTR_START -> if (attrStart == null) attrStart = v
                            ATTR_STOP -> if (attrStop == null) attrStop = v
                            ATTR_SRC -> if (attrSrc == null) attrSrc = v
                            ATTR_CATCHUP_ID -> if (attrCatchupId == null) attrCatchupId = v
                            ATTR_SYSTEM -> if (attrSystem == null) attrSystem = v
                        }
                    }
                }
            }
            if (!selfClosing && c != '>'.code) {
                throw okio.IOException("Truncated XMLTV start tag <$tagLower>")
            }

            if (elementStack.isEmpty()) {
                if (sawRootTv) {
                    throw okio.IOException("Malformed XMLTV: unexpected root element <$tagLower> after </tv>")
                }
                if (tagLower != TAG_TV) {
                    throw okio.IOException("Invalid XMLTV root element <$tagLower>: expected <tv>")
                }
                sawRootTv = true
            }
            if (tagLower == TAG_PROGRAMME || tagLower == TAG_CHANNEL) {
                val unclosed = elementStack.indexOfFirst { it == TAG_PROGRAMME || it == TAG_CHANNEL }
                if (unclosed >= 0) discardDamaged(callbacks, unclosed)
            }
            if (elementStack.size >= MAX_ELEMENT_DEPTH) {
                throw okio.IOException("Malformed XMLTV: element nesting exceeds $MAX_ELEMENT_DEPTH")
            }
            elementStack.add(tagLower)

            callbacks.onStartElement(
                tagLower = tagLower,
                attrId = attrId,
                attrChannel = attrChannel,
                attrStart = attrStart,
                attrStop = attrStop,
                attrSrc = attrSrc,
                attrCatchupId = attrCatchupId,
                attrSystem = attrSystem,
            )
            if (selfClosing) {
                elementStack.removeAt(elementStack.size - 1)
                callbacks.onEndElement(tagLower)
                return
            }
            if (!callbacks.shouldSkipElement(tagLower)) {
                return
            }
            // Fast raw-byte skip over rejected <programme> / <channel> subtree without child tag allocations or entity decoding.
            val recoveredChar = skipElement(tagLower, callbacks)
            if (recoveredChar < 0) return
            // Unclosed rejected element ran into the next <programme> or <channel>; parse it iteratively.
            tagLower = internTagName(nameSb)
            c = recoveredChar
        }
    }

    /**
     * Raw-byte skips the body of the currently open [targetTag] (`programme` or `channel`) until its
     * matching closing tag. Returns `-1` when closed normally, or the first character after the tag name
     * in `nameSb` when an unclosed damaged element ran directly into a sibling `<programme>`/`<channel>`.
     */
    private fun skipElement(targetTag: String, callbacks: XmltvPullCallbacks): Int {
        while (true) {
            if (!reader.skipUntil('<')) {
                throw okio.IOException("Truncated XMLTV: unclosed <$targetTag> at EOF")
            }
            reader.nextChar() // consume '<'
            val first = reader.nextChar()
            if (first < 0) throw okio.IOException("Truncated XMLTV: unexpected EOF after '<'")
            when (first) {
                '?'.code -> skipProcessingInstruction()
                '!'.code -> skipBangConstruct()
                '/'.code -> {
                    nameSb.setLength(0)
                    var closed = false
                    while (true) {
                        val ch = reader.nextChar()
                        if (ch < 0) break
                        if (ch == '>'.code) {
                            closed = true
                            break
                        }
                        if (!isXmlWhitespace(ch)) {
                            if (nameSb.length >= MAX_NAME_CHARS) {
                                throw okio.IOException("Malformed XMLTV: end tag name exceeds $MAX_NAME_CHARS characters")
                            }
                            nameSb.append(asciiLowerChar(ch.toChar()))
                        }
                    }
                    if (!closed) {
                        throw okio.IOException("Truncated XMLTV: unterminated end tag </$nameSb>")
                    }
                    if (targetTag.contentEquals(nameSb)) {
                        elementStack.removeAt(elementStack.size - 1)
                        callbacks.onEndElement(targetTag)
                        return -1
                    }
                    if (TAG_TV.contentEquals(nameSb)) {
                        throw okio.IOException("Truncated XMLTV: </tv> inside <$targetTag>")
                    }
                }
                else -> {
                    nameSb.setLength(0)
                    var ch = first
                    while (ch >= 0 && isXmlWhitespace(ch)) {
                        ch = reader.nextChar()
                    }
                    while (ch >= 0 && !isXmlWhitespace(ch) && ch != '>'.code && ch != '/'.code) {
                        if (nameSb.length >= MAX_NAME_CHARS) {
                            throw okio.IOException("Malformed XMLTV: start tag name exceeds $MAX_NAME_CHARS characters")
                        }
                        nameSb.append(asciiLowerChar(ch.toChar()))
                        ch = reader.nextChar()
                    }
                    if (nameSb.isEmpty() || ch < 0) {
                        throw okio.IOException("Malformed or truncated XMLTV start tag <$nameSb>")
                    }
                    if (TAG_PROGRAMME.contentEquals(nameSb) || TAG_CHANNEL.contentEquals(nameSb)) {
                        val unclosed = elementStack.indexOfFirst { it == TAG_PROGRAMME || it == TAG_CHANNEL }
                        if (unclosed >= 0) discardDamaged(callbacks, unclosed)
                        return ch
                    }
                    if (!reader.skipTagRemainder(ch)) {
                        throw okio.IOException("Truncated XMLTV start tag <$nameSb>")
                    }
                }
            }
        }
    }

    private fun skipBangConstruct() {
        val c1 = reader.nextChar()
        if (c1 < 0) throw okio.IOException("Truncated XMLTV: unexpected EOF after '<!'")
        if (c1 == '-'.code) {
            val c2 = reader.nextChar()
            if (c2 < 0) throw okio.IOException("Truncated XMLTV: unterminated comment")
            if (c2 == '-'.code) {
                skipComment()
                return
            }
            if (c2 != '>'.code) skipUntilGt()
            return
        }
        if (c1 == '['.code) {
            val prefix = "CDATA["
            var matched = 0
            while (matched < prefix.length) {
                val ch = reader.nextChar()
                if (ch < 0) throw okio.IOException("Truncated XMLTV: unterminated <![ construct")
                if (ch != prefix[matched].code) {
                    if (ch != '>'.code) skipUntilGt()
                    return
                }
                matched++
            }
            while (reader.skipUntil(']')) {
                reader.nextChar()
                var c = reader.nextChar()
                if (c != ']'.code) continue
                while (c == ']'.code) c = reader.nextChar()
                if (c == '>'.code) return
            }
            throw okio.IOException("Truncated XMLTV: unterminated <![CDATA[")
        }
        var bracketDepth = 0
        var quote = 0
        var cur = c1
        while (cur >= 0) {
            if (quote != 0) {
                if (cur == quote) quote = 0
            } else {
                when (cur) {
                    '"'.code, '\''.code -> quote = cur
                    '['.code -> bracketDepth++
                    ']'.code -> if (bracketDepth > 0) bracketDepth--
                    '>'.code -> if (bracketDepth == 0) return
                }
            }
            cur = reader.nextChar()
        }
        throw okio.IOException("Truncated XMLTV: unterminated <!...> declaration")
    }

    private fun parseBangConstruct(callbacks: XmltvPullCallbacks) {
        val c1 = reader.nextChar()
        if (c1 < 0) throw okio.IOException("Truncated XMLTV: unexpected EOF after '<!'")
        if (c1 == '-'.code) {
            val c2 = reader.nextChar()
            if (c2 < 0) throw okio.IOException("Truncated XMLTV: unterminated comment")
            if (c2 == '-'.code) {
                skipComment()
                return
            }
            if (c2 != '>'.code) skipUntilGt()
            return
        }
        if (c1 == '['.code) {
            val prefix = "CDATA["
            var matched = 0
            while (matched < prefix.length) {
                val ch = reader.nextChar()
                if (ch < 0) throw okio.IOException("Truncated XMLTV: unterminated <![ construct")
                if (ch != prefix[matched].code) {
                    if (ch != '>'.code) skipUntilGt()
                    return
                }
                matched++
            }
            readCdata(callbacks)
            return
        }
        // <!DOCTYPE ... [ ... ]> or <!ENTITY ...> -> safely discard with zero external entity resolution
        var bracketDepth = 0
        var quote = 0
        var cur = c1
        while (cur >= 0) {
            if (quote != 0) {
                if (cur == quote) quote = 0
            } else {
                when (cur) {
                    '<'.code -> {
                        if (bracketDepth > 0) {
                            val n1 = reader.nextChar()
                            if (n1 == '!'.code) {
                                val n2 = reader.nextChar()
                                if (n2 == '-'.code) {
                                    val n3 = reader.nextChar()
                                    if (n3 == '-'.code) {
                                        skipComment()
                                        cur = reader.nextChar()
                                        continue
                                    }
                                    reader.pushBack(n3)
                                }
                                reader.pushBack(n2)
                            } else if (n1 == '?'.code) {
                                skipProcessingInstruction()
                                cur = reader.nextChar()
                                continue
                            } else {
                                reader.pushBack(n1)
                            }
                        }
                    }
                    '"'.code, '\''.code -> quote = cur
                    '['.code -> bracketDepth++
                    ']'.code -> if (bracketDepth > 0) bracketDepth--
                    '>'.code -> if (bracketDepth == 0) return
                }
            }
            cur = reader.nextChar()
        }
        throw okio.IOException("Truncated XMLTV: unterminated <!...> declaration")
    }

    private fun readCdata(callbacks: XmltvPullCallbacks) {
        if (!callbacks.wantsText()) {
            while (reader.skipUntil(']')) {
                reader.nextChar()
                var c = reader.nextChar()
                if (c != ']'.code) continue
                while (c == ']'.code) c = reader.nextChar()
                if (c == '>'.code) return
            }
            throw okio.IOException("Truncated XMLTV: unterminated <![CDATA[")
        }
        textSb.setLength(0)
        while (true) {
            val c = reader.nextChar()
            if (c < 0) throw okio.IOException("Truncated XMLTV: unterminated <![CDATA[")
            if (c == ']'.code) {
                val n1 = reader.nextChar()
                if (n1 < 0) throw okio.IOException("Truncated XMLTV: unterminated <![CDATA[")
                if (n1 == ']'.code) {
                    var n2 = reader.nextChar()
                    while (n2 == ']'.code) {
                        textSb.append(']')
                        n2 = reader.nextChar()
                    }
                    if (n2 < 0) throw okio.IOException("Truncated XMLTV: unterminated <![CDATA[")
                    if (n2 == '>'.code) break
                    textSb.append("]]")
                    textSb.append(n2.toChar())
                    continue
                }
                reader.pushBack(n1)
            }
            textSb.append(c.toChar())
            if (textSb.length >= 4096) {
                callbacks.onCharacters(textSb.toString())
                textSb.setLength(0)
            }
        }
        if (textSb.isNotEmpty()) {
            callbacks.onCharacters(textSb.toString())
        }
    }

    private fun skipComment() {
        var dashes = 0
        while (true) {
            val c = reader.nextChar()
            if (c < 0) throw okio.IOException("Truncated XMLTV: unterminated <!-- comment")
            when {
                c == '-'.code -> if (dashes < 2) dashes++
                c == '>'.code && dashes == 2 -> return
                else -> dashes = 0
            }
        }
    }

    private fun skipProcessingInstruction() {
        var prevQ = false
        while (true) {
            val c = reader.nextChar()
            if (c < 0) throw okio.IOException("Truncated XMLTV: unterminated <?...?> processing instruction")
            if (prevQ && c == '>'.code) return
            prevQ = (c == '?'.code)
        }
    }

    private fun skipUntilGt() {
        while (true) {
            val c = reader.nextChar()
            if (c < 0) throw okio.IOException("Truncated XMLTV: unexpected EOF before '>'")
            if (c == '>'.code) return
        }
    }

    private fun appendResolvedEntityOrLiteralAmp(out: StringBuilder) {
        var len = 0
        var endedWithSemi = false
        while (len < entityLookahead.size) {
            val ch = reader.nextChar()
            if (ch < 0) break
            if (ch == ';'.code) {
                entityLookahead[len++] = ch
                endedWithSemi = true
                break
            }
            if (ch == '<'.code || ch == '&'.code || ch == '"'.code || ch == '\''.code || isXmlWhitespace(ch)) {
                reader.pushBack(ch)
                break
            }
            entityLookahead[len++] = ch
        }
        if (endedWithSemi) {
            val bodyLen = len - 1
            // Standard XML named entities
            when (bodyLen) {
                2 -> {
                    if (entityLookahead[0] == 'l'.code && entityLookahead[1] == 't'.code) {
                        out.append('<'); return
                    }
                    if (entityLookahead[0] == 'g'.code && entityLookahead[1] == 't'.code) {
                        out.append('>'); return
                    }
                }
                3 -> {
                    if (entityLookahead[0] == 'a'.code && entityLookahead[1] == 'm'.code && entityLookahead[2] == 'p'.code) {
                        out.append('&'); return
                    }
                }
                4 -> {
                    if (entityLookahead[0] == 'q'.code && entityLookahead[1] == 'u'.code &&
                        entityLookahead[2] == 'o'.code && entityLookahead[3] == 't'.code
                    ) {
                        out.append('"'); return
                    }
                    if (entityLookahead[0] == 'a'.code && entityLookahead[1] == 'p'.code &&
                        entityLookahead[2] == 'o'.code && entityLookahead[3] == 's'.code
                    ) {
                        out.append('\''); return
                    }
                }
            }
            if (bodyLen >= 2 && entityLookahead[0] == '#'.code) {
                val cp = parseNumericEntity(entityLookahead, bodyLen)
                if (cp != null) {
                    if (isLegalNumericCodepoint(cp)) {
                        appendUtf16CodePoint(out, cp)
                    }
                    // Illegal numeric character ref is dropped silently (matches SanitizingXmlReader)
                    return
                }
            }
        }
        // Bare '&' or unrecognized/non-XML entity: preserve literally
        out.append('&')
        reader.pushBackChars(entityLookahead, len)
    }

    private fun parseNumericEntity(buf: IntArray, bodyLen: Int): Int? {
        if (bodyLen < 2 || buf[0] != '#'.code) return null
        val isHex = buf[1] == 'x'.code || buf[1] == 'X'.code
        val start = if (isHex) 2 else 1
        if (start >= bodyLen) return null
        var acc = 0L
        for (i in start until bodyLen) {
            val ch = buf[i].toChar()
            val d = if (isHex) ch.digitToIntOrNull(16) else ch.digitToIntOrNull(10)
            if (d == null) return null
            acc = (acc * if (isHex) 16 else 10) + d
            if (acc > 0x10FFFFL) return -1
        }
        return acc.toInt()
    }

    private fun isLegalNumericCodepoint(cp: Int): Boolean =
        cp == 0x09 || cp == 0x0A || cp == 0x0D ||
            cp in 0x20..0xD7FF || cp in 0xE000..0xFFFD || cp in 0x10000..0x10FFFF

    private fun isXmlWhitespace(c: Int): Boolean =
        c == ' '.code || c == '\t'.code || c == '\n'.code || c == '\r'.code

    private fun asciiLowerChar(ch: Char): Char =
        if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
}
