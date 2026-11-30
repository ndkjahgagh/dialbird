package com.dialbird.app.data.mapping

import java.util.Locale

data class TitleOptimizerConfig(
    val enabled: Boolean = false,
    val stripCountryPrefixes: Boolean = true,
    val words: List<String> = TitleOptimizer.DEFAULT_WORDS,
)

/**
 * Non-destructive, display-time channel title cleaner.
 *
 * Pre-compiles rules once per catalog projection pass with an uppercase substring anchor fast-path
 * so 15,000+ channels clean in milliseconds with zero per-frame Compose allocations.
 * Raw titles remain intact in Room so SmartChannelMapper, SportsChannelMatcher, EPG matching,
 * and backups are never affected.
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

    class CompiledRule internal constructor(
        internal val anchorUpper: String,
        internal val regex: Regex,
    )

    class Compiled internal constructor(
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
                var upper = working.uppercase(Locale.ROOT)
                var changed = false
                for (rule in rules) {
                    if (!upper.contains(rule.anchorUpper)) continue
                    val next = rule.regex.replace(working, " ")
                    if (next != working) {
                        working = next
                        upper = working.uppercase(Locale.ROOT)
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
        if (end > 0 && Character.isHighSurrogate(s[end - 1])) {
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
            val key = clean.lowercase(Locale.ROOT)
            if (seen.add(key)) {
                out.add(clean)
                if (out.size >= MAX_CUSTOM_WORDS) break
            }
        }
        return out
    }

    fun compile(config: TitleOptimizerConfig): Compiled {
        if (!config.enabled) {
            return Compiled(enabled = false, stripCountryPrefixes = false, rules = emptyList())
        }
        val normalized = normalizeWords(config.words)
        val compiledRules = ArrayList<CompiledRule>(normalized.size)
        for (token in normalized) {
            val anchor = token.uppercase(Locale.ROOT)
            val escaped = Regex.escape(token)
            val isWordLike = token.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '+' }
            val pattern = if (isWordLike) {
                // Match paired brackets or Unicode-bounded standalone token without corrupting words like
                // "SHIELD" or stripping asymmetric brackets like "(HD - News)".
                """(?iu)(?:\(\s*$escaped\s*\)|\[\s*$escaped\s*\]|\{\s*$escaped\s*\}|(?<![\p{L}\p{N}])$escaped(?![\p{L}\p{N}]))"""
            } else {
                "(?iu)$escaped"
            }
            compiledRules.add(CompiledRule(anchor, Regex(pattern)))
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
        // Re-strip any dangling separators revealed after bracket removal (e.g. "ESPN | ()" -> "ESPN |")
        s = DANGLING_LEADING_RE.replace(s, "")
        s = DANGLING_TRAILING_RE.replace(s, "")
        return s.trim()
    }
}
