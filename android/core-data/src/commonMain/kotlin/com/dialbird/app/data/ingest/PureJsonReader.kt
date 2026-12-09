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
) : Closeable {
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
                PEEKED_UNQUOTED_NAME, PEEKED_UNQUOTED -> nextUnquotedValue()
                PEEKED_SINGLE_QUOTED_NAME, PEEKED_SINGLE_QUOTED -> nextQuotedValue('\'')
                PEEKED_DOUBLE_QUOTED_NAME, PEEKED_DOUBLE_QUOTED -> nextQuotedValue('"')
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
        runCatching { source.close() }
    }

    private fun pushScope(newTop: Int) {
        if (stackSize == stack.size) {
            stack = stack.copyOf(stackSize * 2)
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
                    if (peekStack != NONEMPTY_OBJECT) {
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
                    if (source.request(1) && peekByte() == '>'.code) consumeByte()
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
                if (peekStack == EMPTY_ARRAY) {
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
        if (!source.request(length.toLong())) return null
        for (i in 0 until length) {
            val b = source.buffer[i.toLong()].toInt() and 0xFF
            if (b != kw[i].code && b != kwUpper[i].code) return null
        }
        if (source.request((length + 1).toLong()) && isLiteralChar(source.buffer[length.toLong()].toInt() and 0xFF)) {
            return null
        }
        source.skip(length.toLong())
        peeked = peeking
        return peeking
    }

    private fun peekNumber(): Int? {
        if (!source.request(1)) return null
        val c0 = source.buffer[0].toInt() and 0xFF
        if (c0 !in '0'.code..'9'.code && c0 != '-'.code) return null
        var idx = 0L
        while (source.request(idx + 1)) {
            val b = source.buffer[idx].toInt() and 0xFF
            if (!isLiteralChar(b)) break
            idx++
            if (idx > 64) return null
        }
        if (idx == 0L) return null
        val candidate = buildString(idx.toInt()) {
            for (k in 0 until idx.toInt()) append((source.buffer[k.toLong()].toInt() and 0xFF).toChar())
        }
        if (!isValidJsonNumber(candidate)) return null
        source.skip(idx)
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

    private fun nextQuotedValue(quote: Char): String {
        val sb = StringBuilder(32)
        while (true) {
            if (!source.request(1)) throw IOException("Unterminated string")
            val first = source.buffer[0].toInt() and 0xFF
            when {
                first == quote.code -> {
                    source.skip(1)
                    return sb.toString()
                }
                first == '\\'.code -> {
                    source.skip(1)
                    sb.appendCodePointCompat(readEscapeCharacter())
                }
                first < 0x80 -> {
                    source.skip(1)
                    sb.append(first.toChar())
                }
                else -> {
                    sb.appendCodePointCompat(source.readUtf8CodePoint())
                }
            }
        }
    }

    private fun nextUnquotedValue(): String {
        val sb = StringBuilder(32)
        while (source.request(1)) {
            val b = peekByte()
            if (!isLiteralChar(b)) break
            if (b < 0x80) {
                consumeByte()
                sb.append(b.toChar())
            } else {
                sb.appendCodePointCompat(source.readUtf8CodePoint())
            }
        }
        return sb.toString()
    }

    private fun readEscapeCharacter(): Int {
        if (!source.request(1)) throw IOException("Unterminated escape sequence")
        return when (val esc = consumeByte()) {
            'u'.code -> {
                var result = 0
                repeat(4) {
                    if (!source.request(1)) throw IOException("Unterminated unicode escape")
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

    private fun peekByte(): Int = if (source.request(1)) source.buffer[0].toInt() and 0xFF else -1

    private fun consumeByte(): Int = source.readByte().toInt() and 0xFF

    private fun skipUtf8Bom() {
        if (source.request(3) &&
            source.buffer[0] == 0xEF.toByte() &&
            source.buffer[1] == 0xBB.toByte() &&
            source.buffer[2] == 0xBF.toByte()
        ) {
            source.skip(3)
        }
    }

    private fun consumeLenientNonExecutePrefix() {
        // Gson consumes optional ")]}'\n" (or CRLF variant) non-execute prefix in lenient mode
        if (source.request(5) &&
            source.buffer[0] == ')'.code.toByte() &&
            source.buffer[1] == ']'.code.toByte() &&
            source.buffer[2] == '}'.code.toByte() &&
            source.buffer[3] == '\''.code.toByte()
        ) {
            if (source.buffer[4] == '\n'.code.toByte()) {
                source.skip(5)
            } else if (source.request(6) &&
                source.buffer[4] == '\r'.code.toByte() &&
                source.buffer[5] == '\n'.code.toByte()
            ) {
                source.skip(6)
            }
        }
    }

    /** Leaves the returned non-whitespace byte buffered as `source.buffer[0]`. */
    private fun nextNonWhitespace(throwOnEof: Boolean): Int {
        while (source.request(1)) {
            val c = peekByte()
            if (c == '\n'.code || c == ' '.code || c == '\r'.code || c == '\t'.code) {
                consumeByte()
                continue
            }
            if (c == '/'.code && source.request(2)) {
                val second = source.buffer[1].toInt() and 0xFF
                when (second) {
                    '*'.code -> {
                        checkLenient()
                        source.skip(2)
                        skipCStyleComment()
                        continue
                    }
                    '/'.code -> {
                        checkLenient()
                        source.skip(2)
                        skipToEndOfLine()
                        continue
                    }
                    else -> return c
                }
            }
            if (c == '#'.code) {
                checkLenient()
                consumeByte()
                skipToEndOfLine()
                continue
            }
            return c
        }
        if (throwOnEof) throw IOException("End of JSON input")
        return -1
    }

    private fun skipToEndOfLine() {
        while (source.request(1)) {
            val c = consumeByte()
            if (c == '\n'.code || c == '\r'.code) break
        }
    }

    private fun skipCStyleComment() {
        while (source.request(1)) {
            val c = consumeByte()
            if (c == '*'.code && source.request(1) && peekByte() == '/'.code) {
                consumeByte()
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

    private fun StringBuilder.appendCodePointCompat(cp: Int) {
        if (cp <= 0xFFFF) {
            append(cp.toChar())
        } else {
            val offset = cp - 0x10000
            append(((offset ushr 10) + 0xD800).toChar())
            append(((offset and 0x3FF) + 0xDC00).toChar())
        }
    }

    private companion object {
        const val EMPTY_ARRAY = 1
        const val NONEMPTY_ARRAY = 2
        const val EMPTY_OBJECT = 3
        const val DANGLING_NAME = 4
        const val NONEMPTY_OBJECT = 5
        const val EMPTY_DOCUMENT = 6
        const val NONEMPTY_DOCUMENT = 7

        const val PEEKED_NONE = 0
        const val PEEKED_BEGIN_OBJECT = 1
        const val PEEKED_END_OBJECT = 2
        const val PEEKED_BEGIN_ARRAY = 3
        const val PEEKED_END_ARRAY = 4
        const val PEEKED_TRUE = 5
        const val PEEKED_FALSE = 6
        const val PEEKED_NULL = 7
        const val PEEKED_SINGLE_QUOTED = 8
        const val PEEKED_DOUBLE_QUOTED = 9
        const val PEEKED_UNQUOTED = 10
        const val PEEKED_DOUBLE_QUOTED_NAME = 12
        const val PEEKED_SINGLE_QUOTED_NAME = 13
        const val PEEKED_UNQUOTED_NAME = 14
        const val PEEKED_NUMBER = 16
        const val PEEKED_EOF = 17
    }
}
