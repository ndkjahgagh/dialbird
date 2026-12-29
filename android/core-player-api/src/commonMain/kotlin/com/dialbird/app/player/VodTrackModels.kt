package com.dialbird.app.player

import kotlinx.serialization.Serializable

@Serializable
data class SavedTrackDescriptor(
    val language: String = "",
    val label: String = "",
    val channelCount: Int = 0,
    val mimeType: String = "",
    val isForced: Boolean? = null,
    val isHearingImpaired: Boolean? = null,
)

@Serializable
enum class SavedSubtitleMode {
    UNSET,
    OFF,
    SELECTED,
}

@Serializable
data class VodTrackPreferenceEntry(
    val scopeKey: String,
    val audio: SavedTrackDescriptor? = null,
    val subtitleMode: SavedSubtitleMode = SavedSubtitleMode.UNSET,
    val subtitle: SavedTrackDescriptor? = null,
    val updatedAtMs: Long = 0L,
)

/** Builds privacy-safe scope keys for persistent VOD / Jellyfin / Catch-Up / Replay track memory. */
object VodTrackScope {
    fun jellyfinKey(itemId: String, seriesId: String): String? {
        val cleanSeries = seriesId.trim()
        if (cleanSeries.isNotEmpty()) return "jf_series:$cleanSeries"
        val cleanItem = itemId.trim()
        return cleanItem.takeIf { it.isNotEmpty() }?.let { "jf_item:$it" }
    }

    fun iptvVodKey(sourceId: String, itemId: String, isSeries: Boolean): String? {
        val src = sourceId.trim()
        val id = itemId.trim()
        if (src.isEmpty() || id.isEmpty()) return null
        return if (isSeries) "iptv_series:$src:$id" else "iptv_movie:$src:$id"
    }

    fun replayKey(replayId: String): String? =
        replayId.trim().takeIf { it.isNotEmpty() }?.let { "replay:$it" }

    fun catchupKey(channelId: String, programTitle: String): String? {
        val ch = channelId.trim().replace(CONTROL_CHAR_RE, "")
        val normTitle = programTitle
            .replace(CONTROL_CHAR_RE, " ")
            .trim()
            .lowercase()
            .replace(MULTI_SPACE_RE, " ")
            .take(MAX_CATCHUP_TITLE_CHARS)
            .trimEnd()
        if (ch.isEmpty() || normTitle.isEmpty()) return null
        return "catchup:$ch:$normTitle"
    }

    private const val MAX_CATCHUP_TITLE_CHARS = 128
    private val MULTI_SPACE_RE = Regex("""\s+""")
    private val CONTROL_CHAR_RE = Regex("""[\u0000-\u001F\u007F]""")
}

sealed interface SubtitleApplyDecision {
    data object NoAction : SubtitleApplyDecision
    data object TurnOff : SubtitleApplyDecision
    data class Select(val option: MediaTrackOption) : SubtitleApplyDecision
}

/** Pure language normalization & fuzzy descriptor matcher for VOD track restoration. */
object VodTrackMatcher {

    const val PREF_LANG_AUTO = ""
    const val PREF_LANG_OFF = "off"

    val SUPPORTED_LANGUAGE_OPTIONS = listOf(
        PREF_LANG_AUTO,
        "en",
        "es",
        "fr",
        "de",
        "pt",
        "it",
        "ar",
        "hi",
        "zh",
        "ja",
        "ko",
        "tr",
    )

    private val ISO_ALIASES = mapOf(
        "eng" to "en", "en" to "en",
        "spa" to "es", "es" to "es",
        "fre" to "fr", "fra" to "fr", "fr" to "fr",
        "ger" to "de", "deu" to "de", "de" to "de",
        "por" to "pt", "pt" to "pt",
        "ita" to "it", "it" to "it",
        "ara" to "ar", "ar" to "ar",
        "hin" to "hi", "hi" to "hi",
        "chi" to "zh", "zho" to "zh", "zh" to "zh",
        "jpn" to "ja", "ja" to "ja",
        "kor" to "ko", "ko" to "ko",
        "tur" to "tr", "tr" to "tr",
        "rus" to "ru", "ru" to "ru",
        "pol" to "pl", "pl" to "pl",
        "dut" to "nl", "nld" to "nl", "nl" to "nl",
        "swe" to "sv", "sv" to "sv",
        "nor" to "no", "nob" to "no", "nno" to "no", "no" to "no",
        "dan" to "da", "da" to "da",
        "fin" to "fi", "fi" to "fi",
        "ukr" to "uk", "uk" to "uk",
        "heb" to "he", "he" to "he",
        "tha" to "th", "th" to "th",
        "vie" to "vi", "vi" to "vi",
        "ces" to "cs", "cze" to "cs", "cs" to "cs",
        "gre" to "el", "ell" to "el", "el" to "el",
        "hun" to "hu", "hu" to "hu",
        "ron" to "ro", "rum" to "ro", "ro" to "ro",
    )

    fun normalizeLanguageCode(raw: String?): String {
        val cleaned = raw.orEmpty().trim().lowercase()
        if (cleaned.isEmpty() || cleaned == "und" || cleaned == "unknown") return ""
        if (cleaned == PREF_LANG_OFF) return PREF_LANG_OFF
        val primary = cleaned.substringBefore('-').substringBefore('_')
        return ISO_ALIASES[primary] ?: primary
    }

    fun matchAudioTrack(
        options: List<MediaTrackOption>,
        saved: SavedTrackDescriptor?,
        globalPreferredLang: String = PREF_LANG_AUTO,
    ): MediaTrackOption? {
        if (options.isEmpty()) return null
        if (saved != null) {
            bestDescriptorMatch(options, saved)?.let { return it }
        }
        val normGlobal = normalizeLanguageCode(globalPreferredLang)
        if (normGlobal.isEmpty()) return null
        return options.firstOrNull { normalizeLanguageCode(it.language) == normGlobal }
    }

    fun resolveSubtitleDecision(
        options: List<MediaTrackOption>,
        savedPref: VodTrackPreferenceEntry?,
        globalPreferredSubtitleLang: String = PREF_LANG_AUTO,
    ): SubtitleApplyDecision {
        val mode = savedPref?.subtitleMode ?: SavedSubtitleMode.UNSET
        if (mode == SavedSubtitleMode.OFF) {
            return if (options.any { it.isSelected }) SubtitleApplyDecision.TurnOff else SubtitleApplyDecision.NoAction
        }
        if (mode == SavedSubtitleMode.SELECTED && savedPref?.subtitle != null) {
            val match = bestDescriptorMatch(options, savedPref.subtitle)
            if (match != null) {
                return if (match.isSelected) SubtitleApplyDecision.NoAction else SubtitleApplyDecision.Select(match)
            }
            // Fall back to global preferred subtitle language when the saved descriptor is absent in this item.
            val fallbackLang = normalizeLanguageCode(globalPreferredSubtitleLang)
            if (fallbackLang == PREF_LANG_OFF) {
                return if (options.any { it.isSelected }) SubtitleApplyDecision.TurnOff else SubtitleApplyDecision.NoAction
            }
            if (fallbackLang.isNotEmpty() && options.isNotEmpty()) {
                if (options.any { it.isSelected && normalizeLanguageCode(it.language) == fallbackLang }) {
                    return SubtitleApplyDecision.NoAction
                }
                val fallback = options.firstOrNull { normalizeLanguageCode(it.language) == fallbackLang }
                    ?: return SubtitleApplyDecision.NoAction
                return if (fallback.isSelected) SubtitleApplyDecision.NoAction else SubtitleApplyDecision.Select(fallback)
            }
            return SubtitleApplyDecision.NoAction
        }
        val pref = normalizeLanguageCode(globalPreferredSubtitleLang)
        if (pref == PREF_LANG_OFF) {
            return if (options.any { it.isSelected }) SubtitleApplyDecision.TurnOff else SubtitleApplyDecision.NoAction
        }
        if (pref.isNotEmpty() && options.isNotEmpty()) {
            if (options.any { it.isSelected && normalizeLanguageCode(it.language) == pref }) return SubtitleApplyDecision.NoAction
            val match = options.firstOrNull { normalizeLanguageCode(it.language) == pref }
                ?: return SubtitleApplyDecision.NoAction
            return if (match.isSelected) SubtitleApplyDecision.NoAction else SubtitleApplyDecision.Select(match)
        }
        return SubtitleApplyDecision.NoAction
    }

    /** True if the saved subtitle mode or global subtitle language already matches the active track selection. */
    fun isSubtitlePreferenceSatisfied(
        options: List<MediaTrackOption>,
        savedPref: VodTrackPreferenceEntry?,
        globalPreferredSubtitleLang: String = PREF_LANG_AUTO,
    ): Boolean {
        val mode = savedPref?.subtitleMode ?: SavedSubtitleMode.UNSET
        if (mode == SavedSubtitleMode.OFF) return options.none { it.isSelected }
        if (mode == SavedSubtitleMode.SELECTED && savedPref?.subtitle != null) {
            val match = bestDescriptorMatch(options, savedPref.subtitle)
            if (match != null) return match.isSelected
            val fallbackLang = normalizeLanguageCode(globalPreferredSubtitleLang)
            if (fallbackLang == PREF_LANG_OFF) return options.none { it.isSelected }
            if (fallbackLang.isNotEmpty()) {
                return options.any { it.isSelected && normalizeLanguageCode(it.language) == fallbackLang }
            }
            return false
        }
        val pref = normalizeLanguageCode(globalPreferredSubtitleLang)
        if (pref == PREF_LANG_OFF) return options.none { it.isSelected }
        if (pref.isEmpty()) return true
        return options.any { it.isSelected && normalizeLanguageCode(it.language) == pref }
    }

    private fun bestDescriptorMatch(
        options: List<MediaTrackOption>,
        saved: SavedTrackDescriptor,
    ): MediaTrackOption? {
        val targetLang = normalizeLanguageCode(saved.language)
        val targetLabel = saved.label.trim().lowercase()
        val targetMime = saved.mimeType.trim().lowercase()
        var best: MediaTrackOption? = null
        var bestScore = 0
        for (opt in options) {
            val optLang = normalizeLanguageCode(opt.language)
            val optRawLabel = opt.rawLabel.trim().lowercase()
            val optFullLabel = opt.label.trim().lowercase()
            val optMime = opt.mimeType.trim().lowercase()

            var score = 0
            if (targetLang.isNotEmpty() && optLang == targetLang) {
                score += 100
            } else if (targetLang.isNotEmpty() && optLang.isNotEmpty() && optLang != targetLang) {
                continue
            }
            if (targetLabel.isNotEmpty()) {
                val candidateLabel = optRawLabel.ifEmpty { optFullLabel }
                when {
                    optRawLabel == targetLabel || optFullLabel == targetLabel -> score += 60
                    optFullLabel.contains(targetLabel) ||
                        (candidateLabel.isNotEmpty() && targetLabel.contains(candidateLabel)) -> score += 30
                }
            }
            if (saved.channelCount > 0 && opt.channelCount == saved.channelCount) score += 20
            if (targetMime.isNotEmpty() && optMime == targetMime) score += 10
            // Distinguish otherwise identical subtitles. Old saved preferences have no role flags.
            if (score > 0 && saved.isForced == opt.isForced) score += 40
            if (score > 0 && saved.isHearingImpaired == opt.isHearingImpaired) score += 40
            if (score > 0 && opt.isDefault) score += 2

            if (score > bestScore) {
                bestScore = score
                best = opt
            }
        }
        return if (bestScore > 0) best else null
    }
}
