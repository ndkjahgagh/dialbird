package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType

/**
 * Pure read-only Jaccard backup channel suggestion helper using NFKD-normalized tokens
 * with noise-token stripping and region aliases. Never auto-mutates Dispatcharr sources.
 */
object BackupSuggestionEngine {
    private val NOISE_TOKENS = setOf(
        "hd", "fhd", "uhd", "4k", "8k", "sd", "hevc", "h265", "h264", "x265", "x264",
        "live", "tv", "raw", "50fps", "60fps", "1080p", "720p", "2160p", "backup", "alt",
    )

    private val TOKEN_ALIASES = mapOf(
        "usa" to "us",
        "gbr" to "uk",
        "gb" to "uk",
        "can" to "ca",
        "aus" to "au",
        "deu" to "de",
        "fra" to "fr",
        "esp" to "es",
        "ita" to "it",
    )

    private val TIMESHIFT_PLUS_RE = Regex("""(?<=\s)\+\s*(\d{1,2})\b""")
    private val TIME_ZONE_SHIFT_RE = Regex("""\b(west|pacific|mountain|east|eastern)\b""")

    data class BackupSuggestion(
        val channel: ChannelEntity,
        val score: Double,
    )

    fun tokenizeForJaccard(rawTitle: String): Set<String> {
        var norm = SmartChannelMapper.normalizeProviderText(rawTitle).lowercase()
        if (norm.isEmpty()) return emptySet()
        // P26-02: Preserve '+' and '+N' time-shift semantics so "ESPN+" != "ESPN" and "BBC +1" != "BBC 1".
        norm = TIMESHIFT_PLUS_RE.replace(norm, " plus$1 ").replace("+", " plus ")
        val out = LinkedHashSet<String>()
        for (raw in com.dialbird.app.data.UnicodeTextUtils.splitAlnum(norm)) {
            val mapped = TOKEN_ALIASES[raw] ?: raw
            if (mapped !in NOISE_TOKENS) out.add(mapped)
        }
        return out
    }

    fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var intersect = 0
        for (t in a) {
            if (t in b) intersect++
        }
        val union = a.size + b.size - intersect
        return if (union <= 0) 0.0 else intersect.toDouble() / union.toDouble()
    }

    fun suggestBackups(
        target: ChannelEntity,
        candidates: List<ChannelEntity>,
        sourceTypeById: Map<String, String> = emptyMap(),
        minScore: Double = 0.5,
        limit: Int = 5,
    ): List<BackupSuggestion> {
        if (limit <= 0 || candidates.isEmpty()) return emptyList()
        // Never suggest auto-mutating or cross-linking Dispatcharr-owned channels here.
        if (sourceTypeById[target.sourceId] == SourceType.DISPATCHARR.name) return emptyList()
        val targetTokens = tokenizeForJaccard(target.title)
        if (targetTokens.none { token -> token.any(Char::isLetter) }) return emptyList()
        val targetPlus = SmartChannelMapper.plusMarkers(targetTokens)
        val targetCountry = CountryChannelFilter.detectCountry(target)
        val targetZone = TIME_ZONE_SHIFT_RE.find(SmartChannelMapper.normalizeProviderText(target.title).lowercase())?.groupValues?.get(1)
        val results = ArrayList<Pair<Boolean, BackupSuggestion>>()
        for (cand in candidates) {
            if (cand.channelId == target.channelId) continue
            if (sourceTypeById[cand.sourceId] == SourceType.DISPATCHARR.name) continue
            val isExactKey = target.canonicalKey.isNotEmpty() && cand.canonicalKey == target.canonicalKey
            if (!isExactKey) {
                val candCountry = CountryChannelFilter.detectCountry(cand)
                if (targetCountry != null && candCountry != null && candCountry != targetCountry) continue
                if (!SmartChannelMapper.networksCompatibleForSameCallSign(target, cand)) continue
                val candZone = TIME_ZONE_SHIFT_RE.find(SmartChannelMapper.normalizeProviderText(cand.title).lowercase())?.groupValues?.get(1)
                if (targetZone != candZone) continue
            }
            val candTokens = tokenizeForJaccard(cand.title)
            if (!isExactKey && SmartChannelMapper.plusMarkers(candTokens) != targetPlus) continue
            if (!isExactKey && targetTokens.none { it in candTokens && it.any(Char::isLetter) }) continue
            val baseScore = if (isExactKey) 1.0 else jaccardSimilarity(targetTokens, candTokens)
            val bonus = if (cand.sourceId != target.sourceId) 0.05 else 0.0
            val total = (baseScore + bonus).coerceAtMost(1.0)
            if (isExactKey || baseScore >= minScore) {
                results.add(isExactKey to BackupSuggestion(channel = cand, score = total))
            }
        }
        return results
            .sortedWith(
                compareByDescending<Pair<Boolean, BackupSuggestion>> { it.first }
                    .thenByDescending { it.second.score }
                    .thenBy { it.second.channel.sourceId == target.sourceId }
                    .thenBy { it.second.channel.title },
            )
            .map { it.second }
            .take(limit)
    }
}
