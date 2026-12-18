package com.dialbird.app.data

/**
 * Kotlin/Native-safe Unicode text utilities.
 *
 * Kotlin/Native's `kotlin.text.Regex` engine does not support Unicode property escapes
 * (`\p{L}`, `\p{N}`) and throws at initialization time (`FileFailedToInitializeException`).
 * Using `Char.isLetter()` / `Char.isLetterOrDigit()` preserves full Unicode behavior across
 * JVM, Android, and Apple Native without relying on regex Unicode properties.
 */
internal object UnicodeTextUtils {
    /** Splits [text] on contiguous runs of characters that are not Unicode letters/digits (and optionally `*`). */
    fun splitAlnum(text: String, allowStar: Boolean = false): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var start = -1
        for (i in text.indices) {
            val c = text[i]
            val keep = c.isLetterOrDigit() || (allowStar && c == '*')
            if (keep) {
                if (start < 0) start = i
            } else if (start >= 0) {
                out.add(text.substring(start, i))
                start = -1
            }
        }
        if (start >= 0) out.add(text.substring(start))
        return out
    }

    /** Replaces each contiguous run of non-alphanumeric characters with a single ASCII space (`" "`). */
    fun replaceNonAlnumWithSpace(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var inNonAlnum = false
        for (i in text.indices) {
            val c = text[i]
            if (c.isLetterOrDigit()) {
                sb.append(c)
                inNonAlnum = false
            } else if (!inNonAlnum) {
                sb.append(' ')
                inNonAlnum = true
            }
        }
        return sb.toString()
    }

    /**
     * Collapses whitespace between a Unicode letter and a standalone digit run
     * (equivalent to `Regex("""([\p{L}])\s+(\d+\b)""").replace(text, "$1$2")`),
     * without using `\p{L}` which fails at init on Kotlin/Native.
     */
    fun collapseLetterDigitGap(text: String): String {
        if (text.length < 3) return text
        val n = text.length
        var i = 0
        var sb: StringBuilder? = null
        while (i < n) {
            val c = text[i]
            if (c.isLetter() && i + 2 < n && text[i + 1].isWhitespace()) {
                var wsEnd = i + 1
                while (wsEnd < n && text[wsEnd].isWhitespace()) wsEnd++
                if (wsEnd < n && text[wsEnd].isDigit()) {
                    var digEnd = wsEnd
                    while (digEnd < n && text[digEnd].isDigit()) digEnd++
                    val atWordBoundary = digEnd == n || !text[digEnd].isLetterOrDigit()
                    if (atWordBoundary) {
                        val out = sb ?: StringBuilder(n).also {
                            it.append(text, 0, i)
                            sb = it
                        }
                        out.append(c)
                        out.append(text, wsEnd, digEnd)
                        i = digEnd
                        continue
                    }
                }
            }
            sb?.append(c)
            i++
        }
        return sb?.toString() ?: text
    }

    /**
     * Equivalent to `Regex("""[\p{L}'’.-]+(?:\s+[\p{L}'’.-]+){1,3}""").matches(text)`:
     * 2 to 4 whitespace-separated tokens whose characters are Unicode letters or `'`, `’`, `.`, `-`.
     */
    fun isPersonName(text: String): Boolean {
        if (text.isEmpty() || text.first().isWhitespace() || text.last().isWhitespace()) return false
        var tokens = 0
        var i = 0
        val n = text.length
        while (i < n) {
            if (text[i].isWhitespace()) {
                while (i < n && text[i].isWhitespace()) i++
                continue
            }
            tokens++
            if (tokens > 4) return false
            while (i < n && !text[i].isWhitespace()) {
                val c = text[i]
                if (!c.isLetter() && c != '\'' && c != '\u2019' && c != '.' && c != '-') return false
                i++
            }
        }
        return tokens in 2..4
    }

    /**
     * Case-insensitive whole-word Unicode match equivalent to
     * `Regex("""(?i)(?<![\p{L}\p{N}])${Regex.escape(term)}(?![\p{L}\p{N}])""").containsMatchIn(text)`.
     */
    fun containsWordMatch(text: String, term: String): Boolean {
        val clean = term.trim()
        if (clean.isEmpty() || text.length < clean.length) return false
        var pos = 0
        while (pos <= text.length - clean.length) {
            val idx = text.indexOf(clean, startIndex = pos, ignoreCase = true)
            if (idx < 0) return false
            val end = idx + clean.length
            val startOk = idx == 0 || !text[idx - 1].isLetterOrDigit()
            val endOk = end == text.length || !text[end].isLetterOrDigit()
            if (startOk && endOk) return true
            pos = idx + 1
        }
        return false
    }

    /**
     * Replaces occurrences of [tokenRegex] in [text] with `" "` when Unicode word boundaries
     * (or matching enclosing `()`, `[]`, `{}` brackets when [isWordOrPhrase] is true) hold.
     */
    fun replaceTokenWithBoundaries(
        text: String,
        tokenRegex: Regex,
        isWordOrPhrase: Boolean,
        hasWordStart: Boolean,
        hasWordEnd: Boolean,
    ): String {
        val matches = tokenRegex.findAll(text).toList()
        if (matches.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var cursor = 0
        var replaced = false
        for (m in matches) {
            val mStart = m.range.first
            val mEnd = m.range.last + 1
            if (mStart < cursor) continue

            var repStart = mStart
            var repEnd = mEnd
            var accept = false

            if (isWordOrPhrase) {
                // Check enclosing (), [], or {} with optional inner whitespace first (matches original alternation order)
                var left = mStart - 1
                while (left >= cursor && text[left].isWhitespace()) left--
                var right = mEnd
                while (right < text.length && text[right].isWhitespace()) right++
                val openCh = if (left >= cursor) text[left] else '\u0000'
                val closeCh = if (right < text.length) text[right] else '\u0000'
                val matchingBrackets =
                    (openCh == '(' && closeCh == ')') ||
                        (openCh == '[' && closeCh == ']') ||
                        (openCh == '{' && closeCh == '}')
                if (matchingBrackets) {
                    repStart = left
                    repEnd = right + 1
                    accept = true
                } else {
                    val startOk = mStart == 0 || !text[mStart - 1].isLetterOrDigit()
                    val endOk = mEnd == text.length || !text[mEnd].isLetterOrDigit()
                    accept = startOk && endOk
                }
            } else if (hasWordStart || hasWordEnd) {
                val startOk = !hasWordStart || mStart == 0 || !text[mStart - 1].isLetterOrDigit()
                val endOk = !hasWordEnd || mEnd == text.length || !text[mEnd].isLetterOrDigit()
                accept = startOk && endOk
            } else {
                accept = true
            }

            if (accept) {
                sb.append(text, cursor, repStart)
                sb.append(' ')
                cursor = repEnd
                replaced = true
            }
        }
        if (!replaced) return text
        sb.append(text, cursor, text.length)
        return sb.toString()
    }
}
