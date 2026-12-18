package com.dialbird.app.data.mapping

import com.dialbird.app.data.UnicodeTextUtils
import com.dialbird.app.data.unicodeIgnoreCaseRegex

data class TitleOptimizerConfig(
    val enabled: Boolean = false,
    val stripCountryPrefixes: Boolean = true,
    val words: List<String> = TitleOptimizer.DEFAULT_WORDS,
)

/**
 * Non-destructive, display-time channel title cleaner.
 */
object TitleOptimizer {
    const val MAX_CUSTOM_WORDS = 100
    const val MAX_WORD_LENGTH = 40

    val DEFAULT_WORDS: List<String> = listOf(
        "VIP", "RAW", "4K", "UHD", "FHD", "HD", "SD", "HQ",
        "HEVC", "H265", "H264", "H.265", "H.264", "x265", "x264",
        "HDR", "HDR10", "DV", "10bit", "8bit", "1080p", "720p", "480p",
        "MULTI", "MULTISUB",
    )

    private val BRACKET_OPEN_DANGLING_SEP_RE = Regex("""([\(\[\{])\s*[\|:\-•·/\*~_]+\s*""")
    private val BRACKET_CLOSE_DANGLING_SEP_RE = Regex("""\s*[\|:\-•·/\*~_]+\s*([\)\]\}])""")
    private val EMPTY_BRACKETS_RE = Regex("""[\(\[\{]\s*[\)\]\}]""")
    private val REPEATED_DELIM_SEPARATORS_RE = Regex("""\s*([|:/•·])(?:\s*\1)+\s*""")
    private val REPEATED_DASH_SEPARATORS_RE = Regex("""\s+-(?:\s+-)+\s+""")
    private val DANGLING_LEADING_RE = Regex("""^[\s\|:\-•·/\*~_]+""")
    private val DANGLING_TRAILING_RE = Regex("""[\s\|:\-•·/\*~_]+$""")
    private val MULTI_SPACE_RE = Regex("""\s{2,}""")

    class CompiledRule constructor(
        val anchorUpper: String,
        val regex: Regex,
        val isWordOrPhrase: Boolean = false,
        val hasWordStart: Boolean = false,
        val hasWordEnd: Boolean = false,
    )

    class Compiled constructor(
        private val enabled: Boolean,
        private val stripCountryPrefixes: Boolean,
        private val rules: List<CompiledRule>,
    ) {
        fun clean(rawTitle: String): String {
            if (!enabled) return rawTitle
            val original = rawTitle.trim()
            if (original.isEmpty()) return rawTitle
            var working = if (stripCountryPrefixes) {
                CountryChannelFilter.stripLeadingCountryPrefix(original)
            } else {
                original
            }
            if (rules.isNotEmpty() && working.isNotEmpty()) {
                var asciiUpper = toAsciiUpper(working)
                var changed = false
                for (rule in rules) {
                    if (rule.anchorUpper.isNotEmpty() && !asciiUpper.contains(rule.anchorUpper)) continue
                    val next = UnicodeTextUtils.replaceTokenWithBoundaries(
                        text = working,
                        tokenRegex = rule.regex,
                        isWordOrPhrase = rule.isWordOrPhrase,
                        hasWordStart = rule.hasWordStart,
                        hasWordEnd = rule.hasWordEnd,
                    )
                    if (next != working) {
                        working = next
                        asciiUpper = toAsciiUpper(working)
                        changed = true
                    }
                }
                if (changed || working != original) {
                    working = postCleanSeparators(working)
                }
            } else if (working != original) {
                working = postCleanSeparators(working)
            }
            return working.ifBlank { original }
        }
    }

    private fun safeTakeChars(s: String, maxChars: Int): String {
        if (s.length <= maxChars) return s
        var end = maxChars
        if (end > 0 && s[end - 1].isHighSurrogate()) {
            end--
        }
        return s.substring(0, end)
    }

    fun normalizeWords(raw: Collection<String>): List<String> {
        if (raw.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>(raw.size.coerceAtMost(MAX_CUSTOM_WORDS))
        for (item in raw) {
            val clean = safeTakeChars(item.trim(), MAX_WORD_LENGTH).trim()
            if (clean.isEmpty()) continue
            val key = clean.lowercase()
            if (seen.add(key)) {
                out.add(clean)
                if (out.size >= MAX_CUSTOM_WORDS) break
            }
        }
        return out
    }

    private fun toAsciiUpper(s: String): String {
        val n = s.length
        var changed = false
        for (i in 0 until n) {
            val c = s[i]
            if (c in 'a'..'z') {
                changed = true
                break
            }
        }
        if (!changed) return s
        val out = CharArray(n)
        for (i in 0 until n) {
            val c = s[i]
            out[i] = if (c in 'a'..'z') (c.code - 32).toChar() else c
        }
        return out.concatToString()
    }

    private fun isPureAscii(s: String): Boolean {
        for (i in s.indices) {
            if (s[i].code >= 0x80) return false
        }
        return true
    }

    fun compile(config: TitleOptimizerConfig): Compiled {
        if (!config.enabled) {
            return Compiled(enabled = false, stripCountryPrefixes = false, rules = emptyList())
        }
        val normalized = normalizeWords(config.words)
        val compiledRules = ArrayList<CompiledRule>(normalized.size)
        for (token in normalized) {
            // Only use the fast ASCII pre-filter anchor for pure-ASCII tokens so locale/Unicode
            // case folding (e.g., ß/SS, İ/i, accented chars) is never skipped by pre-filtering.
            val anchor = if (isPureAscii(token)) toAsciiUpper(token) else ""
            val escaped = Regex.escape(token)
            val hasWordStart = token.first().isLetterOrDigit()
            val hasWordEnd = token.last().isLetterOrDigit()
            val isWordOrPhrase = hasWordStart && hasWordEnd &&
                token.all { it.isLetterOrDigit() || it == ' ' || it == '.' || it == '-' || it == '+' }
            compiledRules.add(
                CompiledRule(
                    anchorUpper = anchor,
                    regex = unicodeIgnoreCaseRegex(escaped),
                    isWordOrPhrase = isWordOrPhrase,
                    hasWordStart = hasWordStart,
                    hasWordEnd = hasWordEnd,
                ),
            )
        }
        return Compiled(
            enabled = true,
            stripCountryPrefixes = config.stripCountryPrefixes,
            rules = compiledRules,
        )
    }

    fun cleanSingle(rawTitle: String, config: TitleOptimizerConfig): String =
        compile(config).clean(rawTitle)

    private fun postCleanSeparators(text: String): String {
        var s = BRACKET_OPEN_DANGLING_SEP_RE.replace(text, "$1")
        s = BRACKET_CLOSE_DANGLING_SEP_RE.replace(s, "$1")
        s = EMPTY_BRACKETS_RE.replace(s, " ")
        s = REPEATED_DELIM_SEPARATORS_RE.replace(s, " $1 ")
        s = REPEATED_DASH_SEPARATORS_RE.replace(s, " - ")
        s = DANGLING_LEADING_RE.replace(s, "")
        s = DANGLING_TRAILING_RE.replace(s, "")
        s = MULTI_SPACE_RE.replace(s, " ").trim()
        s = DANGLING_LEADING_RE.replace(s, "")
        s = DANGLING_TRAILING_RE.replace(s, "")
        return s.trim()
    }
}
