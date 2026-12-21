package com.dialbird.app.player

import kotlinx.serialization.Serializable

@Serializable
data class VerifiedStreamStats(
    val width: Int,
    val height: Int,
    val fps: Int,
    val hdrFormat: String = "SDR",
    val titleHash: Int,
    val observedAtMs: Long,
)

/** Multiplatform formatting & ranking helpers for decoded [VerifiedStreamStats]. */
object VerifiedStreamStatsFormatter {
    fun normalizeHdrLabel(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty() || clean.equals("SDR", ignoreCase = true)) return "SDR"
        val upper = clean.uppercase()
        return when {
            "DOLBY" in upper || "DOVI" in upper || upper == "DV" ||
                upper.startsWith("DV ") || upper.startsWith("DVH") ||
                upper.startsWith("DVA") || upper.startsWith("DAV1") -> "DV"
            "HDR10+" in upper || "HDR10PLUS" in upper || "HDR10_PLUS" in upper || "SMPTE2094" in upper -> "HDR10+"
            "HLG" in upper || "ARIB-STD-B67" in upper -> "HLG"
            "HDR" in upper || "SMPTE2084" in upper || upper == "PQ" -> "HDR"
            else -> clean.take(12)
        }
    }

    fun formatBadge(stats: VerifiedStreamStats): String {
        val resolution = PremiumFormatFormatter.formatResolutionPill(stats.width, stats.height)
        val suffix = if (stats.fps >= 48) stats.fps.toString() else ""
        val base = if (resolution == null) "\u2713" else "$resolution$suffix \u2713"
        val hdr = normalizeHdrLabel(stats.hdrFormat)
        return if (hdr == "SDR") base else "$base \u00B7 $hdr"
    }

    fun qualityRankScore(stats: VerifiedStreamStats?): Int {
        if (stats == null || stats.height <= 0) return 0
        val hdrBonus = if (!normalizeHdrLabel(stats.hdrFormat).equals("SDR", ignoreCase = true)) 10_000 else 0
        return stats.height * 100 + stats.fps.coerceAtLeast(0) + hdrBonus
    }
}
