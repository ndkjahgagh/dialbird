package com.dialbird.app.data.ingest

import okio.BufferedSource
import okio.Closeable
import okio.IOException

enum class PureJsonToken {
    BEGIN_ARRAY,
    END_ARRAY,
    BEGIN_OBJECT,
    END_OBJECT,
    NAME,
    STRING,
    NUMBER,
    BOOLEAN,
    NULL,
    END_DOCUMENT,
}

/**
 * Pure-Kotlin streaming JSON pull parser backed by Okio [BufferedSource] with lenient parsing and
 * Gson-equivalent `peek()` / `nextName()` / `nextString()` / `nextBoolean()` / `nextNull()` / `skipValue()`
 * semantics so massive Xtream responses stream in constant memory across Android, Desktop, and Apple.
 */
internal class PureJsonReader(
    private val source: BufferedSource,
    private val lenient: Boolean = true,
    private val maxStringChars: Int = DEFAULT_MAX_STRING_CHARS,
) : Closeable {
    private val buf = ByteArray(8192)
    private var pos = 0
    private var limit = 0
    private var rawEof = false
    private var stack = IntArray(32)
    private var stackSize = 0
    private var peeked = PEEKED_NONE
    private var peekedString: String? = null
    private var isFirst = true

    init {
        pushScope(EMPTY_DOCUMENT)
    }

    fun peek(): PureJsonToken = when (effectivePeek()) {
        PEEKED_BEGIN_OBJECT -> PureJsonToken.BEGIN_OBJECT
        PEEKED_END_OBJECT -> PureJsonToken.END_OBJECT
        PEEKED_BEGIN_ARRAY -> PureJsonToken.BEGIN_ARRAY
        PEEKED_END_ARRAY -> PureJsonToken.END_ARRAY
        PEEKED_SINGLE_QUOTED_NAME, PEEKED_DOUBLE_QUOTED_NAME, PEEKED_UNQUOTED_NAME -> PureJsonToken.NAME
        PEEKED_TRUE, PEEKED_FALSE -> PureJsonToken.BOOLEAN
        PEEKED_NULL -> PureJsonToken.NULL
        PEEKED_SINGLE_QUOTED, PEEKED_DOUBLE_QUOTED, PEEKED_UNQUOTED -> PureJsonToken.STRING
        PEEKED_NUMBER -> PureJsonToken.NUMBER
        PEEKED_EOF -> PureJsonToken.END_DOCUMENT
        else -> throw IOException("Unexpected JSON peek state")
    }

    fun hasNext(): Boolean {
        val p = effectivePeek()
        return p != PEEKED_END_OBJECT && p != PEEKED_END_ARRAY && p != PEEKED_EOF
    }

    fun beginArray() {
        if (effectivePeek() != PEEKED_BEGIN_ARRAY) throw IOException("Expected BEGIN_ARRAY but was ${peek()}")
        pushScope(EMPTY_ARRAY)
        peeked = PEEKED_NONE
    }

    fun endArray() {
        if (effectivePeek() != PEEKED_END_ARRAY) throw IOException("Expected END_ARRAY but was ${peek()}")
        stackSize--
        peeked = PEEKED_NONE
    }

    fun beginObject() {
        if (effectivePeek() != PEEKED_BEGIN_OBJECT) throw IOException("Expected BEGIN_OBJECT but was ${peek()}")
        pushScope(EMPTY_OBJECT)
        peeked = PEEKED_NONE
    }

    fun endObject() {
        if (effectivePeek() != PEEKED_END_OBJECT) throw IOException("Expected END_OBJECT but was ${peek()}")
        stackSize--
        peeked = PEEKED_NONE
    }

    fun nextName(): String {
        val result = when (val p = effectivePeek()) {
            PEEKED_UNQUOTED_NAME -> nextUnquotedValue()
            PEEKED_SINGLE_QUOTED_NAME -> nextQuotedValue('\'')
            PEEKED_DOUBLE_QUOTED_NAME -> nextQuotedValue('"')
            else -> throw IOException("Expected a name but was ${peek()} ($p)")
        }
        peeked = PEEKED_NONE
        return result
    }

    fun nextString(): String {
        val result = when (val p = effectivePeek()) {
            PEEKED_UNQUOTED -> nextUnquotedValue()
            PEEKED_SINGLE_QUOTED -> nextQuotedValue('\'')
            PEEKED_DOUBLE_QUOTED -> nextQuotedValue('"')
            PEEKED_NUMBER -> peekedString ?: throw IOException("Missing number token")
            else -> throw IOException("Expected a string but was ${peek()} ($p)")
        }
        peeked = PEEKED_NONE
        peekedString = null
        return result
    }

    /**
     * Reads at most [maxChars] characters of the next string/number token and drains any remaining
     * characters of that token without allocating them on the heap.
     */
    fun nextStringTruncated(maxChars: Int): String {
        val cap = maxChars.coerceAtLeast(0)
        val result = when (val p = effectivePeek()) {
            PEEKED_UNQUOTED -> nextUnquotedValue(truncateAt = cap)
            PEEKED_SINGLE_QUOTED -> nextQuotedValue('\'', truncateAt = cap)
            PEEKED_DOUBLE_QUOTED -> nextQuotedValue('"', truncateAt = cap)
            PEEKED_NUMBER -> (peekedString ?: throw IOException("Missing number token")).take(cap)
            else -> throw IOException("Expected a string but was ${peek()} ($p)")
        }
        peeked = PEEKED_NONE
        peekedString = null
        return result
    }

    fun nextBoolean(): Boolean {
        val p = effectivePeek()
        peeked = PEEKED_NONE
        return when (p) {
            PEEKED_TRUE -> true
            PEEKED_FALSE -> false
            else -> throw IOException("Expected a boolean but was $p")
        }
    }

    fun nextNull() {
        if (effectivePeek() != PEEKED_NULL) throw IOException("Expected null but was ${peek()}")
        peeked = PEEKED_NONE
    }

    fun skipValue() {
        var count = 0
        do {
            when (effectivePeek()) {
                PEEKED_BEGIN_ARRAY -> {
                    pushScope(EMPTY_ARRAY)
                    count++
                }
                PEEKED_BEGIN_OBJECT -> {
                    pushScope(EMPTY_OBJECT)
                    count++
                }
                PEEKED_END_ARRAY, PEEKED_END_OBJECT -> {
                    if (count == 0) return
                    stackSize--
                    count--
                }
                PEEKED_UNQUOTED_NAME, PEEKED_UNQUOTED -> skipUnquotedValue()
                PEEKED_SINGLE_QUOTED_NAME, PEEKED_SINGLE_QUOTED -> skipQuotedValue('\'')
                PEEKED_DOUBLE_QUOTED_NAME, PEEKED_DOUBLE_QUOTED -> skipQuotedValue('"')
                PEEKED_NUMBER -> peekedString = null
                PEEKED_EOF -> {
                    peeked = PEEKED_NONE
                    return
                }
                else -> Unit
            }
            peeked = PEEKED_NONE
        } while (count > 0)
    }

    override fun close() {
        peeked = PEEKED_NONE
        stackSize = 0
        pos = 0
        limit = 0
        runCatching { source.close() }
    }

    private fun pushScope(newTop: Int) {
        if (stackSize > MAX_NESTING_DEPTH) {
            throw IOException("JSON nesting depth exceeds $MAX_NESTING_DEPTH")
        }
        if (stackSize == stack.size) {
            stack = stack.copyOf(minOf(stackSize * 2, MAX_NESTING_DEPTH + 1))
        }
        stack[stackSize++] = newTop
    }

    private fun effectivePeek(): Int {
        if (peeked == PEEKED_NONE) peeked = doPeek()
        return peeked
    }

    private fun doPeek(): Int {
        if (stackSize == 0) throw IOException("JsonReader is closed")
        val peekStack = stack[stackSize - 1]
        if (peekStack == EMPTY_ARRAY) {
            stack[stackSize - 1] = NONEMPTY_ARRAY
        } else if (peekStack == NONEMPTY_ARRAY) {
            when (val c = nextNonWhitespace(throwOnEof = true)) {
                ']'.code -> {
                    consumeByte()
                    return PEEKED_END_ARRAY.also { peeked = it }
                }
                ';'.code -> {
                    consumeByte()
                    checkLenient()
                }
                ','.code -> consumeByte()
                else -> throw IOException("Unterminated array")
            }
        } else if (peekStack == EMPTY_OBJECT || peekStack == NONEMPTY_OBJECT) {
            stack[stackSize - 1] = DANGLING_NAME
            if (peekStack == NONEMPTY_OBJECT) {
                when (nextNonWhitespace(throwOnEof = true)) {
                    '}'.code -> {
                        consumeByte()
                        return PEEKED_END_OBJECT.also { peeked = it }
                    }
                    ';'.code -> {
                        consumeByte()
                        checkLenient()
                    }
                    ','.code -> consumeByte()
                    else -> throw IOException("Unterminated object")
                }
            }
            val c = nextNonWhitespace(throwOnEof = true)
            return when (c) {
                '"'.code -> {
                    consumeByte()
                    PEEKED_DOUBLE_QUOTED_NAME.also { peeked = it }
                }
                '\''.code -> {
                    consumeByte()
                    checkLenient()
                    PEEKED_SINGLE_QUOTED_NAME.also { peeked = it }
                }
                '}'.code -> {
                    consumeByte()
                    if (peekStack != NONEMPTY_OBJECT || lenient) {
                        PEEKED_END_OBJECT.also { peeked = it }
                    } else {
                        throw IOException("Expected name")
                    }
                }
                else -> {
                    checkLenient()
                    if (isLiteralChar(c)) {
                        PEEKED_UNQUOTED_NAME.also { peeked = it }
                    } else {
                        throw IOException("Expected name")
                    }
                }
            }
        } else if (peekStack == DANGLING_NAME) {
            stack[stackSize - 1] = NONEMPTY_OBJECT
            val c = nextNonWhitespace(throwOnEof = true)
            consumeByte()
            if (c != ':'.code) {
                if (c == '='.code) {
                    checkLenient()
                    if (ensureBuffered(1) && peekByte() == '>'.code) consumeByte()
                } else {
                    throw IOException("Expected ':'")
                }
            }
        } else if (peekStack == EMPTY_DOCUMENT) {
            if (isFirst) {
                isFirst = false
                skipUtf8Bom()
                if (lenient) {
                    nextNonWhitespace(throwOnEof = false)
                    skipUtf8Bom()
                    consumeLenientNonExecutePrefix()
                    nextNonWhitespace(throwOnEof = false)
                }
                skipUtf8Bom()
            }
            stack[stackSize - 1] = NONEMPTY_DOCUMENT
        } else if (peekStack == NONEMPTY_DOCUMENT) {
            val c = nextNonWhitespace(throwOnEof = false)
            if (c < 0) return PEEKED_EOF.also { peeked = it }
            checkLenient()
        }

        val c = nextNonWhitespace(throwOnEof = peekStack != EMPTY_DOCUMENT)
        if (c < 0) return PEEKED_EOF.also { peeked = it }
        when (c) {
            ']'.code -> {
                if (peekStack == EMPTY_ARRAY || (peekStack == NONEMPTY_ARRAY && lenient)) {
                    consumeByte()
                    return PEEKED_END_ARRAY.also { peeked = it }
                }
                throw IOException("Unexpected ']'")
            }
            ';'.code, ','.code -> {
                checkLenient()
                throw IOException("Unexpected separator")
            }
            '\''.code -> {
                consumeByte()
                checkLenient()
                return PEEKED_SINGLE_QUOTED.also { peeked = it }
            }
            '"'.code -> {
                consumeByte()
                return PEEKED_DOUBLE_QUOTED.also { peeked = it }
            }
            '['.code -> {
                consumeByte()
                return PEEKED_BEGIN_ARRAY.also { peeked = it }
            }
            '{'.code -> {
                consumeByte()
                return PEEKED_BEGIN_OBJECT.also { peeked = it }
            }
        }

        peekKeyword()?.let { return it }
        peekNumber()?.let { return it }

        if (!isLiteralChar(c)) throw IOException("Expected value")
        checkLenient()
        return PEEKED_UNQUOTED.also { peeked = it }
    }

    private fun peekKeyword(): Int? {
        val c = peekByte()
        if (c < 0) return null
        val kw: String
        val kwUpper: String
        val peeking: Int
        when (c.toChar()) {
            't', 'T' -> {
                kw = "true"; kwUpper = "TRUE"; peeking = PEEKED_TRUE
            }
            'f', 'F' -> {
                kw = "false"; kwUpper = "FALSE"; peeking = PEEKED_FALSE
            }
            'n', 'N' -> {
                kw = "null"; kwUpper = "NULL"; peeking = PEEKED_NULL
            }
            else -> return null
        }
        val length = kw.length
        if (!ensureBuffered(length)) return null
        for (i in 0 until length) {
            val b = buf[pos + i].toInt() and 0xFF
            if (b != kw[i].code && b != kwUpper[i].code) return null
        }
        if (ensureBuffered(length + 1) && isLiteralChar(buf[pos + length].toInt() and 0xFF)) {
            return null
        }
        pos += length
        peeked = peeking
        return peeking
    }

    private fun peekNumber(): Int? {
        if (!ensureBuffered(1)) return null
        val c0 = buf[pos].toInt() and 0xFF
        if (c0 !in '0'.code..'9'.code && c0 != '-'.code) return null
        var len = 0
        while (ensureBuffered(len + 1)) {
            val b = buf[pos + len].toInt() and 0xFF
            if (!isLiteralChar(b)) break
            len++
            if (len > 64) return null
        }
        if (len == 0) return null
        val candidate = buildString(len) {
            for (k in 0 until len) append((buf[pos + k].toInt() and 0xFF).toChar())
        }
        if (!isValidJsonNumber(candidate)) return null
        pos += len
        peekedString = candidate
        peeked = PEEKED_NUMBER
        return PEEKED_NUMBER
    }

    private fun isValidJsonNumber(s: String): Boolean {
        if (s.isEmpty()) return false
        var i = 0
        if (s[i] == '-') i++
        if (i >= s.length) return false
        if (s[i] == '0') {
            i++
        } else if (s[i] in '1'..'9') {
            while (i < s.length && s[i] in '0'..'9') i++
        } else {
            return false
        }
        if (i < s.length && s[i] == '.') {
            i++
            if (i >= s.length || s[i] !in '0'..'9') return false
            while (i < s.length && s[i] in '0'..'9') i++
        }
        if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
            i++
            if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
            if (i >= s.length || s[i] !in '0'..'9') return false
            while (i < s.length && s[i] in '0'..'9') i++
        }
        return i == s.length
    }

    private fun nextQuotedValue(quote: Char, truncateAt: Int = -1): String {
        val quoteByte = quote.code
        val sb = StringBuilder(if (truncateAt in 0..32) truncateAt else 32)
        while (true) {
            if (pos >= limit && !ensureBuffered(1)) throw IOException("Unterminated string")
            val start = pos
            while (pos < limit) {
                val b = buf[pos].toInt()
                if (b < 0 || b == quoteByte || b == '\\'.code) break
                pos++
            }
            if (pos > start) {
                val runLen = pos - start
                if (truncateAt >= 0) {
                    val take = minOf(runLen, truncateAt - sb.length)
                    for (i in 0 until take) sb.append(buf[start + i].toInt().toChar())
                    if (sb.length >= truncateAt) {
                        skipQuotedValue(quote)
                        return sb.toString()
                    }
                } else {
                    if (sb.length + runLen > maxStringChars) {
                        throw IOException("JSON string exceeds $maxStringChars character limit")
                    }
                    for (i in 0 until runLen) sb.append(buf[start + i].toInt().toChar())
                }
            }
            if (pos >= limit) continue
            val b0 = buf[pos].toInt() and 0xFF
            when {
                b0 == quoteByte -> {
                    pos++
                    return sb.toString()
                }
                b0 == '\\'.code -> {
                    pos++
                    val esc = readEscapeCharacter()
                    if (truncateAt >= 0) {
                        if (sb.length < truncateAt) sb.append(esc.toChar())
                        if (sb.length >= truncateAt) {
                            skipQuotedValue(quote)
                            return sb.toString()
                        }
                    } else {
                        if (sb.length >= maxStringChars) {
                            throw IOException("JSON string exceeds $maxStringChars character limit")
                        }
                        sb.append(esc.toChar())
                    }
                }
                else -> {
                    val cp = readUtf8CodePointFromBuf()
                    val needed = if (cp in 0x10000..0x10FFFF) 2 else 1
                    if (truncateAt >= 0) {
                        if (sb.length + needed <= truncateAt) {
                            appendUtf16CodePoint(sb, cp)
                            if (sb.length >= truncateAt) {
                                skipQuotedValue(quote)
                                return sb.toString()
                            }
                        } else {
                            skipQuotedValue(quote)
                            return sb.toString()
                        }
                    } else {
                        if (sb.length + needed > maxStringChars) {
                            throw IOException("JSON string exceeds $maxStringChars character limit")
                        }
                        appendUtf16CodePoint(sb, cp)
                    }
                }
            }
        }
    }

    private fun skipQuotedValue(quote: Char) {
        val quoteByte = quote.code
        var skipped = 0L
        while (true) {
            if (pos >= limit && !ensureBuffered(1)) throw IOException("Unterminated string")
            val start = pos
            var escaped = false
            while (pos < limit) {
                val b = buf[pos].toInt() and 0xFF
                if (b == quoteByte) {
                    pos++
                    return
                }
                if (b == '\\'.code) {
                    pos++
                    skipped += (pos - start)
                    readEscapeCharacter()
                    skipped++
                    escaped = true
                    break
                }
                pos++
            }
            if (!escaped) {
                skipped += maxOf(0, pos - start)
            }
            if (skipped >= 65_536L) {
                skipped = 0L
                SyncRequests.checkActive()
            }
        }
    }

    private fun nextUnquotedValue(truncateAt: Int = -1): String {
        val sb = StringBuilder(if (truncateAt in 0..32) truncateAt else 32)
        while (pos < limit || ensureBuffered(1)) {
            val start = pos
            while (pos < limit) {
                val b = buf[pos].toInt()
                if (b < 0 || !isLiteralChar(b)) break
                pos++
            }
            if (pos > start) {
                val runLen = pos - start
                if (truncateAt >= 0) {
                    val take = minOf(runLen, truncateAt - sb.length)
                    for (i in 0 until take) sb.append(buf[start + i].toInt().toChar())
                    if (sb.length >= truncateAt) {
                        skipUnquotedValue()
                        return sb.toString()
                    }
                } else {
                    if (sb.length + runLen > maxStringChars) {
                        throw IOException("JSON string exceeds $maxStringChars character limit")
                    }
                    for (i in 0 until runLen) sb.append(buf[start + i].toInt().toChar())
                }
            }
            if (pos >= limit) continue
            val b0 = buf[pos].toInt() and 0xFF
            if (!isLiteralChar(b0)) break
            val cp = readUtf8CodePointFromBuf()
            val needed = if (cp in 0x10000..0x10FFFF) 2 else 1
            if (truncateAt >= 0) {
                if (sb.length + needed <= truncateAt) {
                    appendUtf16CodePoint(sb, cp)
                    if (sb.length >= truncateAt) {
                        skipUnquotedValue()
                        return sb.toString()
                    }
                } else {
                    skipUnquotedValue()
                    return sb.toString()
                }
            } else {
                if (sb.length + needed > maxStringChars) {
                    throw IOException("JSON string exceeds $maxStringChars character limit")
                }
                appendUtf16CodePoint(sb, cp)
            }
        }
        return sb.toString()
    }

    private fun skipUnquotedValue() {
        var skipped = 0L
        while (pos < limit || ensureBuffered(1)) {
            val start = pos
            while (pos < limit && isLiteralChar(buf[pos].toInt() and 0xFF)) {
                pos++
            }
            val moved = pos - start
            if (moved == 0) break
            skipped += moved
            if (skipped >= 65_536L) {
                skipped = 0L
                SyncRequests.checkActive()
            }
        }
    }

    private fun readEscapeCharacter(): Int {
        if (!ensureBuffered(1)) throw IOException("Unterminated escape sequence")
        return when (val esc = consumeByte()) {
            'u'.code -> {
                var result = 0
                repeat(4) {
                    if (!ensureBuffered(1)) throw IOException("Unterminated unicode escape")
                    val d = consumeByte().toChar().digitToIntOrNull(16) ?: throw IOException("Invalid \\u escape")
                    result = (result shl 4) or d
                }
                result
            }
            't'.code -> '\t'.code
            'b'.code -> '\b'.code
            'n'.code -> '\n'.code
            'r'.code -> '\r'.code
            'f'.code -> '\u000C'.code
            '\n'.code, '\''.code, '"'.code, '\\'.code, '/'.code -> esc
            else -> {
                if (!lenient) throw IOException("Invalid escape sequence")
                esc
            }
        }
    }

    private fun readUtf8CodePointFromBuf(): Int {
        if (!ensureBuffered(1)) return 0xFFFD
        val b0 = buf[pos].toInt() and 0xFF
        if (b0 < 0x80) {
            pos++
            return b0
        }
        val expectedLen = when {
            (b0 and 0xE0) == 0xC0 -> 2
            (b0 and 0xF0) == 0xE0 -> 3
            (b0 and 0xF8) == 0xF0 -> 4
            else -> {
                pos++
                return 0xFFFD
            }
        }
        if (!ensureBuffered(expectedLen)) {
            pos++
            while (pos < limit && ((buf[pos].toInt() and 0xC0) == 0x80)) pos++
            return 0xFFFD
        }
        val b1 = buf[pos + 1].toInt() and 0xFF
        if ((b1 and 0xC0) != 0x80) {
            pos++
            return 0xFFFD
        }
        return when (expectedLen) {
            2 -> {
                pos += 2
                val cp = ((b0 and 0x1F) shl 6) or (b1 and 0x3F)
                if (cp >= 0x80) cp else 0xFFFD
            }
            3 -> {
                val b2 = buf[pos + 2].toInt() and 0xFF
                if ((b2 and 0xC0) != 0x80) {
                    pos += 2
                    0xFFFD
                } else {
                    pos += 3
                    val cp = ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
                    if (cp >= 0x800 && cp !in 0xD800..0xDFFF) cp else 0xFFFD
                }
            }
            else -> {
                val b2 = buf[pos + 2].toInt() and 0xFF
                if ((b2 and 0xC0) != 0x80) {
                    pos += 2
                    0xFFFD
                } else {
                    val b3 = buf[pos + 3].toInt() and 0xFF
                    if ((b3 and 0xC0) != 0x80) {
                        pos += 3
                        0xFFFD
                    } else {
                        pos += 4
                        val cp = ((b0 and 0x07) shl 18) or ((b1 and 0x3F) shl 12) or ((b2 and 0x3F) shl 6) or (b3 and 0x3F)
                        if (cp in 0x10000..0x10FFFF) cp else 0xFFFD
                    }
                }
            }
        }
    }

    private fun ensureBuffered(minBytes: Int): Boolean {
        if (limit - pos >= minBytes) return true
        if (rawEof) return false
        val rem = limit - pos
        if (pos > 0) {
            if (rem > 0) buf.copyInto(buf, destinationOffset = 0, startIndex = pos, endIndex = limit)
            pos = 0
            limit = rem
        }
        while (limit < minBytes) {
            val n = source.read(buf, limit, buf.size - limit)
            if (n < 0) {
                rawEof = true
                return false
            }
            if (n == 0) continue
            limit += n
        }
        return true
    }

    private fun peekByte(): Int = if (pos < limit || ensureBuffered(1)) buf[pos].toInt() and 0xFF else -1

    private fun consumeByte(): Int {
        if (pos >= limit && !ensureBuffered(1)) throw IOException("End of JSON input")
        return buf[pos++].toInt() and 0xFF
    }

    private fun skipUtf8Bom() {
        if (ensureBuffered(3) &&
            buf[pos] == 0xEF.toByte() &&
            buf[pos + 1] == 0xBB.toByte() &&
            buf[pos + 2] == 0xBF.toByte()
        ) {
            pos += 3
        }
    }

    private fun consumeLenientNonExecutePrefix() {
        // Gson consumes optional ")]}'\n" (or CRLF variant) non-execute prefix in lenient mode
        if (ensureBuffered(5) &&
            buf[pos] == ')'.code.toByte() &&
            buf[pos + 1] == ']'.code.toByte() &&
            buf[pos + 2] == '}'.code.toByte() &&
            buf[pos + 3] == '\''.code.toByte()
        ) {
            if (buf[pos + 4] == '\n'.code.toByte()) {
                pos += 5
            } else if (ensureBuffered(6) &&
                buf[pos + 4] == '\r'.code.toByte() &&
                buf[pos + 5] == '\n'.code.toByte()
            ) {
                pos += 6
            }
        }
    }

    /** Leaves the returned non-whitespace byte buffered at `buf[pos]`. */
    private fun nextNonWhitespace(throwOnEof: Boolean): Int {
        while (pos < limit || ensureBuffered(1)) {
            while (pos < limit) {
                val c = buf[pos].toInt() and 0xFF
                if (c == '\n'.code || c == ' '.code || c == '\r'.code || c == '\t'.code) {
                    pos++
                    continue
                }
                if (c == '/'.code && ensureBuffered(2)) {
                    val second = buf[pos + 1].toInt() and 0xFF
                    when (second) {
                        '*'.code -> {
                            checkLenient()
                            pos += 2
                            skipCStyleComment()
                            continue
                        }
                        '/'.code -> {
                            checkLenient()
                            pos += 2
                            skipToEndOfLine()
                            continue
                        }
                        else -> return c
                    }
                }
                if (c == '#'.code) {
                    checkLenient()
                    pos++
                    skipToEndOfLine()
                    continue
                }
                return c
            }
        }
        if (throwOnEof) throw IOException("End of JSON input")
        return -1
    }

    private fun skipToEndOfLine() {
        while (pos < limit || ensureBuffered(1)) {
            val c = buf[pos++].toInt() and 0xFF
            if (c == '\n'.code || c == '\r'.code) break
        }
    }

    private fun skipCStyleComment() {
        while (pos < limit || ensureBuffered(1)) {
            val c = buf[pos++].toInt() and 0xFF
            if (c == '*'.code && (pos < limit || ensureBuffered(1)) && (buf[pos].toInt() and 0xFF) == '/'.code) {
                pos++
                return
            }
        }
        throw IOException("Unterminated comment")
    }

    private fun isLiteralChar(c: Int): Boolean = when (c) {
        '/'.code, '\\'.code, ';'.code, '#'.code, '='.code,
        '{'.code, '}'.code, '['.code, ']'.code, ':'.code, ','.code,
        ' '.code, '\t'.code, '\u000C'.code, '\r'.code, '\n'.code -> false
        else -> true
    }

    private fun checkLenient() {
        if (!lenient) throw IOException("Strict JSON syntax error")
    }

    internal companion object {
        const val MAX_NESTING_DEPTH = 256
        const val DEFAULT_MAX_STRING_CHARS = 262_144

        private const val EMPTY_ARRAY = 1
        private const val NONEMPTY_ARRAY = 2
        private const val EMPTY_OBJECT = 3
        private const val DANGLING_NAME = 4
        private const val NONEMPTY_OBJECT = 5
        private const val EMPTY_DOCUMENT = 6
        private const val NONEMPTY_DOCUMENT = 7

        private const val PEEKED_NONE = 0
        private const val PEEKED_BEGIN_OBJECT = 1
        private const val PEEKED_END_OBJECT = 2
        private const val PEEKED_BEGIN_ARRAY = 3
        private const val PEEKED_END_ARRAY = 4
        private const val PEEKED_TRUE = 5
        private const val PEEKED_FALSE = 6
        private const val PEEKED_NULL = 7
        private const val PEEKED_SINGLE_QUOTED = 8
        private const val PEEKED_DOUBLE_QUOTED = 9
        private const val PEEKED_UNQUOTED = 10
        private const val PEEKED_DOUBLE_QUOTED_NAME = 12
        private const val PEEKED_SINGLE_QUOTED_NAME = 13
        private const val PEEKED_UNQUOTED_NAME = 14
        private const val PEEKED_NUMBER = 16
        private const val PEEKED_EOF = 17
    }
}
