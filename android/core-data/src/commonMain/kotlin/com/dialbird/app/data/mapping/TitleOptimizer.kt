package com.dialbird.app.data.mapping

import com.dialbird.app.data.UnicodeTextUtils
import com.dialbird.app.data.unicodeIgnoreCaseRegex
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

data class TitleOptimizerConfig(
    val enabled: Boolean = TitleOptimizer.DEFAULT_ENABLED,
    val stripCountryPrefixes: Boolean = true,
    val words: List<String> = TitleOptimizer.DEFAULT_WORDS,
)

/**
 * Non-destructive, display-time channel title cleaner.
 */
object TitleOptimizer {
    const val DEFAULT_ENABLED = true
    const val MAX_CUSTOM_WORDS = 100
    const val MAX_WORD_LENGTH = 40

    val DEFAULT_WORDS: List<String> = listOf(
        "VIP", "RAW", "4K", "UHD", "FHD", "HD", "SD", "HQ",
        "HEVC", "H265", "H264", "H.265", "H.264", "x265", "x264",
        "HDR", "HDR10", "DV", "10bit", "8bit", "1080p", "720p", "480p",
        "MULTI", "MULTISUB", "2160p", "3840p", "1080i", "8K", "HDTV",
        "60FPS", "50FPS", "30FPS", "25FPS", "60 FPS", "50 FPS", "30 FPS", "25 FPS",
        "BACKUP", "MIRROR", "HLS", "LQ", "F HD", "Multi-Sub",
    )

    private val defaultTokens = DEFAULT_WORDS.mapTo(HashSet()) { it.uppercase() }
    private val edgeIcons = listOf("🔥", "⚡", "⭐", "🔴", "🟢", "★", "☆")
    private const val EDGE_SEPARATORS = "|:–—-•·/*~_┃│║»«◉"
    private val tierFields = setOf("PRIME", "PREM", "GOLD", "TV", "T2")
    private val categoryFields = setOf("NEWS", "MUSIC", "SPORTS")
    private val extraMarketFields = setOf(
        "ALB", "BIH", "CRO", "NPL", "SRB", "TRK", "SYR", "EGYPT", "IRAQ",
        "KRD", "LAM", "LAT", "EX-YU", "HI", "HE",
    )
    private val fieldDelimiters = charArrayOf(':', '|')
    private val compoundMarketField = Regex("""^([A-Z]{2})-[A-Z]{1,5}\s*\|\s*""")
    private val providerSuffix = Regex("""\|\s*[\p{L}\d]{2,24}\s+Premium\s*$""", RegexOption.IGNORE_CASE)
    private val timeShift = Regex("""\|\s*([-+]\d{1,2}[hH])$""")
    private val secondaryMarket = Regex("""^(?:[A-Z]{2,3}\s*[:|]|\([A-Z]{2,3}\)\s)""")
    private const val SUPERSCRIPT_DIGITS = "⁰¹²³⁴⁵⁶⁷⁸⁹"
    private fun Char.isTagChar() = isLetterOrDigit() || (code > 127 && this in SUPERSCRIPT_DIGITS)

    // Strip only recognized decorations at the edges. In particular, never trim '+' or
    // punctuation inside a call sign, a time shift, a subchannel number or a station name.
    private fun trimDecorations(text: String): String {
        var start = 0
        var end = text.length
        while (start < end) {
            val c = text[start]
            if (c.isWhitespace() || c in EDGE_SEPARATORS || c == '\uFE0F') start++
            else if (c.isLetterOrDigit()) break
            else start += edgeIcons.firstOrNull { text.startsWith(it, start) }?.length ?: break
        }
        while (end > start) {
            val c = text[end - 1]
            if (c.isWhitespace() || c in EDGE_SEPARATORS || c == '\uFE0F') end--
            else if (c.isLetterOrDigit()) break
            else end -= edgeIcons.firstOrNull { end - start >= it.length && text.startsWith(it, end - it.length) }?.length ?: break
        }
        return if (start == 0 && end == text.length) text else text.substring(start, end)
    }

    // Most catalogs use the stock words. Scan each distinct title once instead of running
    // a regex for each word. Only allocate the output buffer after finding a complete tag.
    private fun stripDefaultTags(title: String, tags: Set<String>): String {
        var result: StringBuilder? = null
        var copied = 0
        var i = 0
        while (i < title.length) {
            if (!title[i].isTagChar()) {
                i++
                continue
            }
            val start = i
            while (i < title.length && title[i].isTagChar()) i++
            if (i == start + 1 && title[start].equals('H', ignoreCase = true) && title.getOrNull(i) == '.') {
                i++
                while (i < title.length && title[i].isLetterOrDigit()) i++
            }
            // Some providers split the FHD tag. Keep standalone letters in names intact.
            if (i == start + 1 && title[start].equals('F', ignoreCase = true) && "F HD" in tags && title.startsWith(" HD", i, ignoreCase = true) &&
                title.getOrNull(i + 3)?.isLetterOrDigit() != true
            ) i += 3
            if (i - start !in 2..8) continue
            var token = title.substring(start, i)
            // The catalog normalizes most superscripts on import. Handle the remaining
            // modifier V and titles arriving directly from a search or playback result.
            if (token.any { it.code > 127 && (it in '\u1D2C'..'\u1DBF' || it == 'ⱽ' || it in SUPERSCRIPT_DIGITS) }) {
                token = SmartChannelMapper.normalizeDisplayText(token.replace('ⱽ', 'V'))
            }
            token = toAsciiUpper(token)
            if (token.length == 2 && token[0].isDigit() && title.getOrNull(i)?.isWhitespace() == true) {
                var next = i + 1
                while (next < title.length && title[next].isWhitespace()) next++
                if (title.startsWith("FPS", next, ignoreCase = true) && title.getOrNull(next + 3)?.isLetterOrDigit() != true &&
                    "$token FPS" in tags
                ) {
                    token += " FPS"
                    i = next + 3
                }
            }
            if (token == "MULTI" && title.startsWith("-Sub", i, ignoreCase = true) &&
                title.getOrNull(i + 4)?.isTagChar() != true
            ) {
                token = "MULTI-SUB"
                i += 4
            }
            if (token !in tags) continue
            if (token == "RAW" && (title.precededBy(start, "WWE ") || title.precededBy(start, "Monday Night "))
            ) continue
            // Mirror Now and Black Mirror are valid names. Only treat MIRROR as a
            // routing label in its own delimited field, such as [Mirror].
            if (token == "MIRROR") {
                var before = start - 1
                while (before >= 0 && title[before].isWhitespace()) before--
                var after = i
                while (after < title.length && title[after].isWhitespace()) after++
                if ((before >= 0 && title[before].isLetterOrDigit()) ||
                    (after < title.length && title[after].isLetterOrDigit())
                ) continue
            }
            if (result == null) result = StringBuilder(title.length)
            result.append(title, copied, start).append(' ')
            copied = i
        }
        return result?.append(title, copied, title.length)?.toString() ?: title
    }

    private fun String.precededBy(start: Int, prefix: String): Boolean =
        start >= prefix.length && startsWith(prefix, start - prefix.length, ignoreCase = true)

    private fun cleanTags(original: String, stripCountry: Boolean, tags: Set<String>): String {
        val untagged = if (tags.isEmpty()) original else stripDefaultTags(original, tags)
        val providerFields = tags.size == defaultTokens.size
        if (!providerFields && original == untagged && !stripCountry) return original
        val trimmed = trimDecorations(if (untagged != original) postCleanSeparators(untagged) else original)
        var name = stripLeadingFields(trimmed, stripCountry, providerFields)
        if (providerFields && '|' in name) {
            // Strip a separate provider field only after resolving the market. In
            // "RU | Amedia Premium" the text after the pipe is the entire station.
            if (name.endsWith("Premium", ignoreCase = true) &&
                (stripCountry || CountryChannelFilter.stripLeadingCountryPrefix(name) == name)
            ) name = providerSuffix.replace(name, "").trimEnd()
            if (name.endsWith('H', ignoreCase = true)) {
                timeShift.find(name)?.let { name = name.substring(0, it.range.first).trimEnd() + " " + it.groupValues[1] }
            }
        }
        return name
    }

    private fun stripLeadingFields(name: String, stripCountry: Boolean, providerFields: Boolean): String {
        // Only remove known routing fields with their delimiter. Network identifiers
        // such as "ABC: Austin TX KVUE" and "FOX 2 (KTVU)" must remain visible.
        val sep = name.indexOfAny(fieldDelimiters)
        if (providerFields && sep in 2..10) {
            val field = name.substring(0, sep).trimEnd()
            if ((name[sep] == ':' && field in tierFields) ||
                (name[sep] == '|' && field in categoryFields) ||
                (stripCountry && field in extraMarketFields)
            ) return trimDecorations(name.substring(sep + 1))
            if (stripCountry && name.getOrNull(2) == '-') {
                val match = compoundMarketField.find(name)
                if (match != null && CountryChannelFilter.normalizeCode(match.groupValues[1]) != null) {
                    return trimDecorations(name.substring(match.range.last + 1))
                }
            }
        }
        if (!stripCountry) return name
        // Avoid confusing station initials with a space-delimited market.
        if (name.getOrNull(2) == ' ') {
            if (name.length == 5 && name.endsWith(" TV")) return name
            if (name.getOrNull(3)?.isDigit() == true && name.drop(3).all { it.isDigit() }) return name
            if (name.startsWith("CN Cartoon Network", ignoreCase = true) ||
                name.startsWith("BR Fernsehen", ignoreCase = true) ||
                name.startsWith("GB News", ignoreCase = true) || name.startsWith("DE Pelicula", ignoreCase = true)
            ) return name
        }
        val station = CountryChannelFilter.stripLeadingCountryPrefix(name)
        if (station != name && name.startsWith('(') && station.startsWith('(')) {
            val label = station.substringBefore(' ')
            if (label == "(IZ)" || label == "(M)" || label == "(VF)") {
                return trimDecorations(station.substring(label.length))
            }
        }
        // A second market must have an explicit delimiter. "PT | AR TV" keeps AR.
        if (station != name && secondaryMarket.containsMatchIn(station)) {
            return trimDecorations(CountryChannelFilter.stripLeadingCountryPrefix(station))
        }
        return trimDecorations(station)
    }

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
        private val cacheLock: SynchronizedObject? = null,
        cleanedCache: HashMap<String, String>? = null,
        private val tags: Set<String> = emptySet(),
    ) {
        // C5: Two-generation bounded cache eliminates the 50k wipe cliff on 50k–150k channel catalogs.
        private var currentCache: HashMap<String, String>? = cleanedCache
        private var previousCache: HashMap<String, String>? = null

        fun clean(rawTitle: String): String {
            if (!enabled) return rawTitle
            if (cacheLock != null && currentCache != null) {
                synchronized(cacheLock) {
                    val cur = currentCache!!
                    cur[rawTitle]?.let { return it }
                    previousCache?.get(rawTitle)?.let { hit ->
                        if (cur.size < MAX_CLEANED_CACHE_ENTRIES) {
                            cur[rawTitle] = hit
                        }
                        return hit
                    }
                }
            }
            val original = rawTitle.trim()
            if (original.isEmpty()) return rawTitle
            var working = original
            if (rules.isNotEmpty() && working.isNotEmpty()) {
                val asciiInput = isPureAscii(working)
                var asciiUpper = if (asciiInput) toAsciiUpper(working) else ""
                var changed = false
                for (rule in rules) {
                    if (asciiInput && rule.anchorUpper.isNotEmpty() && !asciiUpper.contains(rule.anchorUpper)) continue
                    val next = UnicodeTextUtils.replaceTokenWithBoundaries(
                        text = working,
                        tokenRegex = rule.regex,
                        isWordOrPhrase = rule.isWordOrPhrase,
                        hasWordStart = rule.hasWordStart,
                        hasWordEnd = rule.hasWordEnd,
                    )
                    if (next != working) {
                        working = next
                        if (asciiInput) asciiUpper = toAsciiUpper(working)
                        changed = true
                    }
                }
                if (changed) {
                    working = postCleanSeparators(working)
                }
            }
            working = cleanTags(working, stripCountryPrefixes, tags)
            val result = if (working.any { it.isLetterOrDigit() }) working else original
            if (cacheLock != null && currentCache != null) {
                synchronized(cacheLock) {
                    val cur = currentCache!!
                    if (cur.size >= MAX_CLEANED_CACHE_ENTRIES) {
                        previousCache = cur
                        val next = HashMap<String, String>(4096)
                        next[rawTitle] = result
                        currentCache = next
                    } else {
                        cur[rawTitle] = result
                    }
                }
            }
            return result
        }
    }

    private const val MAX_CLEANED_CACHE_ENTRIES = 65_536
    private val compileCacheLock = SynchronizedObject()
    private var cachedConfigKey: TitleOptimizerConfig? = null
    private var cachedCompiled: Compiled? = null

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
        val defaults = config.words == DEFAULT_WORDS
        val normalized = if (defaults) DEFAULT_WORDS else normalizeWords(config.words)
        val fingerprint = TitleOptimizerConfig(
            enabled = true,
            stripCountryPrefixes = config.stripCountryPrefixes,
            words = if (defaults) DEFAULT_WORDS else normalized.map { it.lowercase() },
        )
        synchronized(compileCacheLock) {
            if (cachedConfigKey == fingerprint) {
                cachedCompiled?.let { return it }
            }
        }
        // Keep stock tag protections even when the user adds or removes a word.
        // Only genuinely custom phrases need a separate regex.
        val compiledRules = ArrayList<CompiledRule>()
        val tags = HashSet<String>()
        for (token in if (defaults) emptyList() else normalized) {
            val stock = toAsciiUpper(token)
            if (stock in defaultTokens) {
                tags.add(stock)
                continue
            }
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
        val compiled = Compiled(
            enabled = true,
            stripCountryPrefixes = config.stripCountryPrefixes,
            rules = compiledRules,
            cacheLock = SynchronizedObject(),
            cleanedCache = HashMap(256),
            tags = if (defaults) defaultTokens else tags,
        )
        synchronized(compileCacheLock) {
            cachedConfigKey = fingerprint
            cachedCompiled = compiled
        }
        return compiled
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
