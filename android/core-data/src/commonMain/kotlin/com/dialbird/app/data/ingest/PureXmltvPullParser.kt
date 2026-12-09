package com.dialbird.app.data.ingest

import okio.BufferedSource
import okio.EOFException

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
        for (i in 0 until n) {
            buf[i] = source.buffer[i.toLong()]
        }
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
    private val charBuf = CharArray(8192)
    private var bufPos = 0
    private var bufLen = 0
    private val pushback = IntArray(64)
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
        if (pushLen < pushback.size) {
            pushback[pushLen++] = ch
        }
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

    private fun refill(): Boolean {
        bufPos = 0
        bufLen = 0
        if (!source.request(1)) return false
        when (encoding) {
            XmlDecodedEncoding.Utf8 -> {
                while (bufLen < charBuf.size - 1) {
                    val buf = source.buffer
                    if (buf.size == 0L && !source.request(1)) break
                    val avail = source.buffer.size
                    if (avail == 0L) break
                    val b0 = source.buffer[0].toInt() and 0xFF
                    if (b0 < 0x80) {
                        val maxRun = minOf(avail, (charBuf.size - bufLen).toLong()).toInt()
                        var run = 0
                        while (run < maxRun && (source.buffer[run.toLong()].toInt() and 0xFF) < 0x80) {
                            charBuf[bufLen + run] = (source.buffer[run.toLong()].toInt() and 0xFF).toChar()
                            run++
                        }
                        source.skip(run.toLong())
                        bufLen += run
                    } else {
                        val cp = try {
                            source.readUtf8CodePoint()
                        } catch (_: EOFException) {
                            val skipN = minOf(source.buffer.size, 4L)
                            if (skipN > 0L) source.skip(skipN)
                            0xFFFD
                        }
                        appendCodePointToBuf(cp)
                    }
                }
            }
            is XmlDecodedEncoding.SingleByte -> {
                val table = encoding.table
                val toRead = minOf(source.buffer.size.takeIf { it > 0 } ?: 1L, charBuf.size.toLong()).toInt()
                var i = 0
                while (i < toRead && source.request(1)) {
                    val b = source.readByte().toInt() and 0xFF
                    charBuf[bufLen++] = table[b]
                    i++
                }
            }
            XmlDecodedEncoding.Utf16Be -> {
                while (bufLen < charBuf.size - 1 && source.request(2)) {
                    val hi = source.readByte().toInt() and 0xFF
                    val lo = source.readByte().toInt() and 0xFF
                    charBuf[bufLen++] = ((hi shl 8) or lo).toChar()
                }
                consumeTrailingIncompleteUnit(2L)
            }
            XmlDecodedEncoding.Utf16Le -> {
                while (bufLen < charBuf.size - 1 && source.request(2)) {
                    val lo = source.readByte().toInt() and 0xFF
                    val hi = source.readByte().toInt() and 0xFF
                    charBuf[bufLen++] = ((hi shl 8) or lo).toChar()
                }
                consumeTrailingIncompleteUnit(2L)
            }
            XmlDecodedEncoding.Utf32Be -> {
                while (bufLen < charBuf.size - 1 && source.request(4)) {
                    val b0 = source.readByte().toInt() and 0xFF
                    val b1 = source.readByte().toInt() and 0xFF
                    val b2 = source.readByte().toInt() and 0xFF
                    val b3 = source.readByte().toInt() and 0xFF
                    appendCodePointToBuf((b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3)
                }
                consumeTrailingIncompleteUnit(4L)
            }
            XmlDecodedEncoding.Utf32Le -> {
                while (bufLen < charBuf.size - 1 && source.request(4)) {
                    val b0 = source.readByte().toInt() and 0xFF
                    val b1 = source.readByte().toInt() and 0xFF
                    val b2 = source.readByte().toInt() and 0xFF
                    val b3 = source.readByte().toInt() and 0xFF
                    appendCodePointToBuf((b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0)
                }
                consumeTrailingIncompleteUnit(4L)
            }
        }
        return bufLen > 0
    }

    private fun consumeTrailingIncompleteUnit(unitBytes: Long) {
        if (bufLen < charBuf.size - 1 && !source.request(unitBytes) && source.buffer.size in 1L until unitBytes) {
            source.skip(source.buffer.size)
            appendCodePointToBuf(0xFFFD)
        }
    }

    private fun appendCodePointToBuf(cp: Int) {
        if (cp in 0..0xFFFF) {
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
}

internal interface XmltvPullCallbacks {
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
}

internal class PureXmltvPullParser(
    private val reader: StreamingXmlCharReader,
) {
    private val nameSb = StringBuilder(32)
    private val attrNameSb = StringBuilder(32)
    private val attrValSb = StringBuilder(128)
    private val textSb = StringBuilder(256)
    private val entityLookahead = IntArray(32)
    private val elementStack = ArrayList<String>(16)
    private var sawRootTv = false

    companion object {
        private const val MAX_ELEMENT_DEPTH = 256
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
        textSb.setLength(0)
        while (true) {
            val c = reader.nextChar()
            if (c < 0) break
            if (c == '<'.code) {
                reader.pushBack(c)
                break
            }
            if (c == '&'.code) {
                appendResolvedEntityOrLiteralAmp(textSb)
            } else {
                textSb.append(c.toChar())
            }
            if (textSb.length >= 4096) {
                callbacks.onCharacters(textSb.toString())
                textSb.setLength(0)
            }
        }
        if (textSb.isNotEmpty()) {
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
                nameSb.append(asciiLowerChar(c.toChar()))
            }
        }
        if (!closed) {
            throw okio.IOException("Truncated XMLTV: unterminated end tag </$nameSb>")
        }
        val tag = nameSb.toString()
        if (tag.isEmpty()) {
            throw okio.IOException("Malformed XMLTV: empty end tag </>")
        }
        if (elementStack.isEmpty() || elementStack.last() != tag) {
            val expected = elementStack.lastOrNull() ?: "<none>"
            throw okio.IOException("Malformed XMLTV: unexpected </$tag> (expected </$expected>)")
        }
        elementStack.removeAt(elementStack.size - 1)
        callbacks.onEndElement(tag)
    }

    private fun parseStartTag(callbacks: XmltvPullCallbacks) {
        nameSb.setLength(0)
        var c = reader.nextChar()
        while (c >= 0 && isXmlWhitespace(c)) {
            c = reader.nextChar()
        }
        while (c >= 0 && !isXmlWhitespace(c) && c != '>'.code && c != '/'.code) {
            nameSb.append(asciiLowerChar(c.toChar()))
            c = reader.nextChar()
        }
        val tagLower = nameSb.toString()
        if (tagLower.isEmpty() || c < 0) {
            throw okio.IOException("Malformed or truncated XMLTV start tag <$tagLower>")
        }

        val trackAttrs = tagLower == "channel" || tagLower == "programme" || tagLower == "icon" || tagLower == "episode-num"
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
                val attrName = if (trackAttrs) attrNameSb.toString() else ""
                val wantThisAttr = trackAttrs && when (tagLower) {
                    "channel" -> attrName == "id"
                    "programme" -> attrName == "channel" || attrName == "start" || attrName == "stop" || attrName == "catchup-id"
                    "icon" -> attrName == "src"
                    "episode-num" -> attrName == "system"
                    else -> false
                }
                attrValSb.setLength(0)
                if (c == '"'.code || c == '\''.code) {
                    val quote = c
                    c = reader.nextChar()
                    while (c >= 0 && c != quote) {
                        if (wantThisAttr) {
                            if (c == '&'.code) {
                                appendResolvedEntityOrLiteralAmp(attrValSb)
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
                        if (wantThisAttr) attrValSb.append(c.toChar())
                        c = reader.nextChar()
                    }
                }
                if (wantThisAttr) {
                    val v = attrValSb.toString()
                    when (attrName) {
                        "id" -> if (attrId == null) attrId = v
                        "channel" -> if (attrChannel == null) attrChannel = v
                        "start" -> if (attrStart == null) attrStart = v
                        "stop" -> if (attrStop == null) attrStop = v
                        "src" -> if (attrSrc == null) attrSrc = v
                        "catchup-id" -> if (attrCatchupId == null) attrCatchupId = v
                        "system" -> if (attrSystem == null) attrSystem = v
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
            if (tagLower != "tv") {
                throw okio.IOException("Invalid XMLTV root element <$tagLower>: expected <tv>")
            }
            sawRootTv = true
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
        }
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
                        appendCodePoint(out, cp)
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

    private fun appendCodePoint(out: StringBuilder, cp: Int) {
        if (cp <= 0xFFFF) {
            out.append(cp.toChar())
        } else {
            val off = cp - 0x10000
            out.append(((off ushr 10) + 0xD800).toChar())
            out.append(((off and 0x3FF) + 0xDC00).toChar())
        }
    }

    private fun isXmlWhitespace(c: Int): Boolean =
        c == ' '.code || c == '\t'.code || c == '\n'.code || c == '\r'.code

    private fun asciiLowerChar(ch: Char): Char =
        if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch
}
