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
        "united" to "us",
        "gbr" to "uk",
        "gb" to "uk",
        "can" to "ca",
        "aus" to "au",
        "deu" to "de",
        "fra" to "fr",
        "esp" to "es",
        "ita" to "it",
    )

    data class BackupSuggestion(
        val channel: ChannelEntity,
        val score: Double,
    )

    fun tokenizeForJaccard(rawTitle: String): Set<String> {
        val norm = SmartChannelMapper.normalizeProviderText(rawTitle).lowercase()
        if (norm.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        val cur = StringBuilder()
        for (ch in norm) {
            if (ch in 'a'..'z' || ch in '0'..'9') {
                cur.append(ch)
            } else if (cur.isNotEmpty()) {
                val raw = cur.toString()
                cur.setLength(0)
                val mapped = TOKEN_ALIASES[raw] ?: raw
                if (mapped !in NOISE_TOKENS) out.add(mapped)
            }
        }
        if (cur.isNotEmpty()) {
            val raw = cur.toString()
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
        if (targetTokens.isEmpty()) return emptyList()
        val results = ArrayList<BackupSuggestion>()
        for (cand in candidates) {
            if (cand.channelId == target.channelId) continue
            if (sourceTypeById[cand.sourceId] == SourceType.DISPATCHARR.name) continue
            val candTokens = tokenizeForJaccard(cand.title)
            val baseScore = jaccardSimilarity(targetTokens, candTokens)
            val bonus = if (cand.sourceId != target.sourceId) 0.05 else 0.0
            val total = (baseScore + bonus).coerceAtMost(1.0)
            if (baseScore >= minScore) {
                results.add(BackupSuggestion(channel = cand, score = total))
            }
        }
        return results
            .sortedWith(compareByDescending<BackupSuggestion> { it.score }.thenBy { it.channel.sourceId == target.sourceId }.thenBy { it.channel.title })
            .take(limit)
    }
}
