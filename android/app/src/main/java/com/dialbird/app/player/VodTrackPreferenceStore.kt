package com.dialbird.app.player

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

@Serializable
data class SavedTrackDescriptor(
    val language: String = "",
    val label: String = "",
    val channelCount: Int = 0,
    val mimeType: String = "",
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
        val ch = channelId.trim()
        val normTitle = programTitle.trim().lowercase(Locale.US).replace(MULTI_SPACE_RE, " ")
        if (ch.isEmpty() || normTitle.isEmpty()) return null
        return "catchup:$ch:$normTitle"
    }

    private val MULTI_SPACE_RE = Regex("""\s+""")
}

/**
 * Bounded LRU JSON store (max 500 entries, zero URLs/credentials) persisting user-selected
 * audio and subtitle track preferences across VOD items, Jellyfin series, and replays/catch-up.
 */
class VodTrackPreferenceStore(
    private val storageFile: File? = null,
) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, FILE_NAME))

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val entries = object : LinkedHashMap<String, VodTrackPreferenceEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VodTrackPreferenceEntry>?): Boolean =
            size > MAX_ENTRIES
    }

    @Volatile
    private var loaded = false

    fun get(scopeKey: String, nowMs: Long = System.currentTimeMillis()): VodTrackPreferenceEntry? {
        if (scopeKey.isBlank()) return null
        synchronized(lock) {
            ensureLoadedLocked(nowMs)
            return entries[scopeKey]
        }
    }

    fun saveAudio(
        scopeKey: String,
        option: MediaTrackOption,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (scopeKey.isBlank()) return
        val descriptor = SavedTrackDescriptor(
            language = VodTrackMatcher.normalizeLanguageCode(option.language),
            label = option.rawLabel.ifBlank { option.label }.trim(),
            channelCount = option.channelCount.coerceAtLeast(0),
            mimeType = option.mimeType.trim(),
        )
        synchronized(lock) {
            ensureLoadedLocked(nowMs)
            val prev = entries[scopeKey]
            entries[scopeKey] = (prev ?: VodTrackPreferenceEntry(scopeKey = scopeKey)).copy(
                audio = descriptor,
                updatedAtMs = nowMs,
            )
            persistLocked()
        }
    }

    fun saveSubtitle(
        scopeKey: String,
        option: MediaTrackOption?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (scopeKey.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked(nowMs)
            val prev = entries[scopeKey]
            val base = prev ?: VodTrackPreferenceEntry(scopeKey = scopeKey)
            entries[scopeKey] = if (option == null) {
                base.copy(
                    subtitleMode = SavedSubtitleMode.OFF,
                    subtitle = null,
                    updatedAtMs = nowMs,
                )
            } else {
                base.copy(
                    subtitleMode = SavedSubtitleMode.SELECTED,
                    subtitle = SavedTrackDescriptor(
                        language = VodTrackMatcher.normalizeLanguageCode(option.language),
                        label = option.rawLabel.ifBlank { option.label }.trim(),
                        channelCount = 0,
                        mimeType = option.mimeType.trim(),
                    ),
                    updatedAtMs = nowMs,
                )
            }
            persistLocked()
        }
    }

    private fun ensureLoadedLocked(nowMs: Long) {
        if (loaded) return
        loaded = true
        val f = storageFile ?: return
        if (!f.isFile || f.length() !in 1L..MAX_DISK_BYTES) return
        val decoded = runCatching {
            json.decodeFromString<List<VodTrackPreferenceEntry>>(f.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        entries.clear()
        for (item in decoded) {
            if (item.scopeKey.isNotBlank() && (nowMs - item.updatedAtMs) <= MAX_AGE_MS) {
                entries[item.scopeKey] = item
            }
        }
    }

    private fun persistLocked() {
        val f = storageFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(entries.values.toList()), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        const val FILE_NAME = "vod_track_prefs_v1.json"
        const val MAX_ENTRIES = 500
        private const val MAX_DISK_BYTES = 256L * 1024L
        private const val MAX_AGE_MS = 365L * 24L * 60L * 60L * 1000L
    }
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
    )

    fun normalizeLanguageCode(raw: String?): String {
        val cleaned = raw.orEmpty().trim().lowercase(Locale.US)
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
            return bestDescriptorMatch(options, saved)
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
            val match = bestDescriptorMatch(options, savedPref.subtitle) ?: return SubtitleApplyDecision.NoAction
            return if (match.isSelected) SubtitleApplyDecision.NoAction else SubtitleApplyDecision.Select(match)
        }
        val pref = normalizeLanguageCode(globalPreferredSubtitleLang)
        if (pref == PREF_LANG_OFF) {
            return if (options.any { it.isSelected }) SubtitleApplyDecision.TurnOff else SubtitleApplyDecision.NoAction
        }
        if (pref.isNotEmpty() && options.isNotEmpty()) {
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
            return bestDescriptorMatch(options, savedPref.subtitle)?.isSelected == true
        }
        val pref = normalizeLanguageCode(globalPreferredSubtitleLang)
        if (pref == PREF_LANG_OFF) return options.none { it.isSelected }
        if (pref.isEmpty()) return true
        return options.firstOrNull { normalizeLanguageCode(it.language) == pref }?.isSelected == true
    }

    private fun bestDescriptorMatch(
        options: List<MediaTrackOption>,
        saved: SavedTrackDescriptor,
    ): MediaTrackOption? {
        val targetLang = normalizeLanguageCode(saved.language)
        val targetLabel = saved.label.trim().lowercase(Locale.US)
        val targetMime = saved.mimeType.trim().lowercase(Locale.US)
        var best: MediaTrackOption? = null
        var bestScore = 0
        for (opt in options) {
            val optLang = normalizeLanguageCode(opt.language)
            val optRawLabel = opt.rawLabel.trim().lowercase(Locale.US)
            val optFullLabel = opt.label.trim().lowercase(Locale.US)
            val optMime = opt.mimeType.trim().lowercase(Locale.US)

            var score = 0
            if (targetLang.isNotEmpty() && optLang == targetLang) {
                score += 100
            } else if (targetLang.isNotEmpty() && optLang.isNotEmpty() && optLang != targetLang) {
                continue
            }
            if (targetLabel.isNotEmpty()) {
                when {
                    optRawLabel == targetLabel || optFullLabel == targetLabel -> score += 60
                    optFullLabel.contains(targetLabel) || targetLabel.contains(optRawLabel.ifEmpty { optFullLabel }) -> score += 30
                }
            }
            if (saved.channelCount > 0 && opt.channelCount == saved.channelCount) score += 20
            if (targetMime.isNotEmpty() && optMime == targetMime) score += 10
            if (opt.isDefault) score += 2

            if (score > bestScore) {
                bestScore = score
                best = opt
            }
        }
        return if (bestScore > 0) best else null
    }
}
