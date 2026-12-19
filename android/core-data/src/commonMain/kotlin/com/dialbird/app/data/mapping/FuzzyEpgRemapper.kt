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
    private val FCC_CALLSIGN_RE = Regex("""\b([kw][a-z]{3})\b""", RegexOption.IGNORE_CASE)

    fun normalizeForMatch(raw: String): String {
        val norm = SmartChannelMapper.normalizeProviderText(raw).lowercase()
        val tokens = ArrayList<String>()
        val cur = StringBuilder()
        for (ch in norm) {
            if (ch in 'a'..'z' || ch in '0'..'9') {
                cur.append(ch)
            } else if (cur.isNotEmpty()) {
                tokens.add(cur.toString())
                cur.setLength(0)
            }
        }
        if (cur.isNotEmpty()) tokens.add(cur.toString())
        val cleaned = if (tokens.size > 1 && tokens.first() in COUNTRY_PREFIXES) {
            tokens.drop(1)
        } else {
            tokens
        }
        return cleaned.filterNot { it in setOf("hd", "fhd", "uhd", "4k", "sd", "hevc", "raw") }.joinToString(" ")
    }

    fun dryRun(
        unmappedChannels: List<Pair<String, String>>,
        epgCandidates: List<Pair<String, String>>,
        minScore: Double = 0.7,
    ): List<ProposedMapping> {
        if (unmappedChannels.isEmpty() || epgCandidates.isEmpty()) return emptyList()
        val normEpg = epgCandidates.map { (id, label) ->
            val clean = normalizeForMatch(label)
            Triple(id, label, BackupSuggestionEngine.tokenizeForJaccard(clean))
        }
        val byExact = HashMap<String, Pair<String, String>>()
        val byCallsign = HashMap<String, Pair<String, String>>()
        for ((id, label) in epgCandidates) {
            val clean = normalizeForMatch(label)
            if (clean.isNotEmpty() && clean !in byExact) byExact[clean] = id to label
            FCC_CALLSIGN_RE.find(clean)?.groupValues?.get(1)?.lowercase()?.let { cs ->
                if (cs !in byCallsign) byCallsign[cs] = id to label
            }
        }
        val out = ArrayList<ProposedMapping>()
        for ((chId, title) in unmappedChannels) {
            val clean = normalizeForMatch(title)
            if (clean.isEmpty()) continue
            byExact[clean]?.let { (tvgId, label) ->
                out.add(ProposedMapping(chId, title, tvgId, label, 1.0))
                continue
            }
            val csMatch = FCC_CALLSIGN_RE.find(clean)?.groupValues?.get(1)?.lowercase()?.let { byCallsign[it] }
            if (csMatch != null) {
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
                }
            }
            if (bestPair != null && bestScore >= minScore) {
                out.add(ProposedMapping(chId, title, bestPair.first, bestPair.second, bestScore))
            }
        }
        return out
    }
}
