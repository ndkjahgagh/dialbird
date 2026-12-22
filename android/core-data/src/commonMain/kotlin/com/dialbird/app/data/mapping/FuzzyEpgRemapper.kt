package com.dialbird.app.data.mapping

/**
 * Dry-run fuzzy EPG auto-remapper (Tier 2A #12) with zero `\p{L}`/`\p{N}` regexes.
 * Strips country prefixes, noise tags, and matches FCC callsigns / normalized names.
 */
object FuzzyEpgRemapper {
    data class ProposedMapping(
        val channelId: String,
        val channelTitle: String,
        val suggestedTvgId: String,
        val matchedLabel: String,
        val score: Double,
    )

    private val COUNTRY_PREFIXES = setOf(
        "us", "usa", "uk", "gb", "ca", "au", "de", "fr", "es", "it", "nl", "pl", "tr", "se", "gr", "ua", "ru", "jp", "kr",
    )
    private val AMBIGUOUS_WORDS = setOf("with", "west", "kids", "king", "kpop", "work", "wild", "week", "wide", "world")
    private val QUALITY_TAGS = setOf("hd", "fhd", "uhd", "4k", "sd", "hevc", "raw")
    private fun callsign(clean: String) = FCC_CALLSIGN_RE.findAll(clean).map { it.value.lowercase() }
        .firstOrNull { it !in AMBIGUOUS_WORDS }
    private val FCC_CALLSIGN_RE = Regex("""\b([kw][a-z]{3})\b""", RegexOption.IGNORE_CASE)

    fun normalizeForMatch(raw: String): String {
        val norm = SmartChannelMapper.normalizeProviderText(raw).lowercase()
        val tokens = com.dialbird.app.data.UnicodeTextUtils.splitAlnum(norm)
        val cleaned = if (tokens.size > 1 && tokens.first() in COUNTRY_PREFIXES) tokens.drop(1) else tokens
        return cleaned.filterNot { it in QUALITY_TAGS }.joinToString(" ")
    }

    /** XMLTV IDs often use a country suffix, e.g. espn.us. Preserve the original ID for saving. */
    private fun normalizeCandidate(label: String): String {
        val suffix = label.substringAfterLast('.', "").lowercase()
        return normalizeForMatch(if (suffix in COUNTRY_PREFIXES) label.substringBeforeLast('.') else label)
    }

    fun dryRun(
        unmappedChannels: List<Pair<String, String>>,
        epgCandidates: List<Pair<String, String>>,
        minScore: Double = 0.7,
    ): List<ProposedMapping> {
        if (unmappedChannels.isEmpty() || epgCandidates.isEmpty()) return emptyList()
        // Never guess between equally plausible stations just because one sorts first.
        val byExact = HashMap<String, Pair<String, String>?>()
        val byCallsign = HashMap<String, Pair<String, String>?>()
        fun index(map: MutableMap<String, Pair<String, String>?>, key: String, candidate: Pair<String, String>) {
            if (key !in map) map[key] = candidate
            else if (map[key]?.first != candidate.first) map[key] = null
        }
        val normEpg = epgCandidates.map { candidate ->
            val clean = normalizeCandidate(candidate.second)
            if (clean.isNotEmpty()) index(byExact, clean, candidate)
            callsign(clean)?.let { index(byCallsign, it, candidate) }
            Triple(candidate.first, candidate.second, BackupSuggestionEngine.tokenizeForJaccard(clean))
        }
        val out = ArrayList<ProposedMapping>()
        for ((chId, title) in unmappedChannels) {
            val clean = normalizeForMatch(title)
            if (clean.isEmpty()) continue
            byExact[clean]?.let { (tvgId, label) ->
                out.add(ProposedMapping(chId, title, tvgId, label, 1.0))
                continue
            }
            val csMatch = callsign(clean)?.let { byCallsign[it] }
            if (csMatch != null && minScore <= 0.92) {
                out.add(ProposedMapping(chId, title, csMatch.first, csMatch.second, 0.92))
                continue
            }
            val chTokens = BackupSuggestionEngine.tokenizeForJaccard(clean)
            var bestScore = 0.0
            var bestPair: Pair<String, String>? = null
            for ((tvgId, label, candTokens) in normEpg) {
                val score = BackupSuggestionEngine.jaccardSimilarity(chTokens, candTokens)
                if (score > bestScore) {
                    bestScore = score
                    bestPair = tvgId to label
                } else if (score == bestScore && bestPair?.first != tvgId) {
                    bestPair = null
                }
            }
            if (bestPair != null && bestScore >= minScore) {
                out.add(ProposedMapping(chId, title, bestPair.first, bestPair.second, bestScore))
            }
        }
        return out
    }
}
