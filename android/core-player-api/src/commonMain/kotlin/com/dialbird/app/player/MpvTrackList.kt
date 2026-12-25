package com.dialbird.app.player

import com.dialbird.app.player.api.ExternalSubtitleConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** Read only on track change, never on the render loop. Some libmpv builds stringify nodes as text. */
object MpvTrackList {
    private const val MAX_TRACK_LIST_JSON_CHARS = 256 * 1024
    private val textFields = listOf("type", "lang", "title", "codec", "decoder-desc")
    private val numberFields = listOf("id", "ff-index", "demux-channel-count")
    private val flagFields = listOf("selected", "default", "forced", "hearing-impaired", "external", "albumart")

    private fun JsonObject.flagTrue(key: String): Boolean {
        val prim = this[key] as? JsonPrimitive ?: return false
        prim.booleanOrNull?.let { return it }
        val normalized = prim.content.trim().lowercase()
        return normalized == "true" || normalized == "yes" || normalized == "1"
    }

    /** Never hide a broken, disabled or unsupported video track behind a station screen. */
    fun audioOnly(tracks: JsonArray): Boolean {
        var audio = false
        for (element in tracks) {
            val item = element as? JsonObject ?: return false
            when ((item["type"] as? JsonPrimitive)?.content) {
                "video" -> if (!item.flagTrue("albumart")) return false
                "audio" -> if (item.flagTrue("selected")) audio = true
                "sub" -> Unit
                else -> return false
            }
        }
        return audio
    }

    fun read(property: (String) -> String?): JsonArray? {
        val raw = property("track-list")
        if (raw != null && raw.length <= MAX_TRACK_LIST_JSON_CHARS && raw.trimStart().startsWith('[')) {
            val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull()
            if (parsed != null && parsed.all { it is JsonObject }) return parsed
        }
        val count = property("track-list/count")?.toIntOrNull()?.coerceIn(0, 256) ?: return null
        return buildJsonArray {
            repeat(count) { index ->
                val prefix = "track-list/$index/"
                add(buildJsonObject {
                    for (key in textFields) property(prefix + key)?.let { put(key, it) }
                    for (key in numberFields) property(prefix + key)?.toIntOrNull()?.let { put(key, it) }
                    for (key in flagFields) {
                        put(key, when (property(prefix + key)) {
                            "yes", "true", "1" -> true
                            else -> false
                        })
                    }
                })
            }
        }
    }

    const val TRACK_TYPE_AUDIO: Int = 1
    const val TRACK_TYPE_TEXT: Int = 3

    data class SelectedAudioTrackMeta(
        val codec: String = "",
        val title: String = "",
        val decoderDesc: String = "",
        val language: String = "",
    )

    data class ParsedTrackList(
        val audioTracks: List<MediaTrackOption>,
        val subtitleTracks: List<MediaTrackOption>,
        val audioOnly: Boolean,
        val selectedAudio: SelectedAudioTrackMeta = SelectedAudioTrackMeta(),
    )

    /** ISO-639-2/B & ISO-639-2/T 3-letter codes mapped to ISO-639-1 2-letter tags. */
    val ISO_639_2B_TO_1: Map<String, String> = mapOf(
        "eng" to "en", "spa" to "es", "fra" to "fr", "fre" to "fr", "deu" to "de", "ger" to "de",
        "ita" to "it", "por" to "pt", "nld" to "nl", "dut" to "nl", "pol" to "pl", "tur" to "tr",
        "swe" to "sv", "ell" to "el", "gre" to "el", "ukr" to "uk", "rus" to "ru", "jpn" to "ja",
        "kor" to "ko", "zho" to "zh", "chi" to "zh", "ara" to "ar", "hin" to "hi", "ces" to "cs",
        "cze" to "cs", "ron" to "ro", "rum" to "ro", "slk" to "sk", "slo" to "sk", "cym" to "cy",
        "wel" to "cy", "isl" to "is", "ice" to "is", "nor" to "no", "dan" to "da", "fin" to "fi",
        "heb" to "he", "hun" to "hu", "vie" to "vi", "tha" to "th", "ind" to "id", "msa" to "ms",
        "may" to "ms", "fas" to "fa", "per" to "fa", "cat" to "ca", "hrv" to "hr", "srp" to "sr",
        "bul" to "bg", "lit" to "lt", "lav" to "lv", "est" to "et", "slv" to "sl", "mkd" to "mk",
        "mac" to "mk", "sqi" to "sq", "alb" to "sq", "kat" to "ka", "geo" to "ka", "hye" to "hy",
        "arm" to "hy", "eus" to "eu", "baq" to "eu", "glg" to "gl",
    )

    private val ISO_639_1_ENGLISH_NAMES: Map<String, String> = mapOf(
        "en" to "English", "es" to "Spanish", "fr" to "French", "de" to "German", "it" to "Italian",
        "pt" to "Portuguese", "nl" to "Dutch", "pl" to "Polish", "tr" to "Turkish", "sv" to "Swedish",
        "el" to "Greek", "uk" to "Ukrainian", "ru" to "Russian", "ja" to "Japanese", "ko" to "Korean",
        "zh" to "Chinese", "ar" to "Arabic", "hi" to "Hindi", "cs" to "Czech", "ro" to "Romanian",
        "sk" to "Slovak", "cy" to "Welsh", "is" to "Icelandic", "no" to "Norwegian", "da" to "Danish",
        "fi" to "Finnish", "he" to "Hebrew", "hu" to "Hungarian", "vi" to "Vietnamese", "th" to "Thai",
        "id" to "Indonesian", "ms" to "Malay", "fa" to "Persian", "ca" to "Catalan", "hr" to "Croatian",
        "sr" to "Serbian", "bg" to "Bulgarian", "lt" to "Lithuanian", "lv" to "Latvian", "et" to "Estonian",
        "sl" to "Slovenian", "mk" to "Macedonian", "sq" to "Albanian", "ka" to "Georgian", "hy" to "Armenian",
        "eu" to "Basque", "gl" to "Galician",
    )

    /** Normalizes an mpv `lang` tag (ISO-639-2B/2T or BCP-47) to a lowercase ISO-639-1 tag when known; empty for `und`/`unk`. */
    fun normalizeLanguageCode(rawCode: String): String {
        val code = rawCode.trim().lowercase()
        if (code.isEmpty() || code == "und" || code == "unk") return ""
        return ISO_639_2B_TO_1[code] ?: code
    }

    /** KMP-safe display name for an mpv `lang` tag (English fallback; platform callers may pass a localized formatter to [parse]). */
    fun defaultLanguageLabel(rawCode: String): String {
        val normalized = normalizeLanguageCode(rawCode)
        if (normalized.isEmpty()) return ""
        val primary = normalized.substringBefore('-').substringBefore('_')
        return ISO_639_1_ENGLISH_NAMES[primary] ?: rawCode.trim().uppercase()
    }

    private fun JsonObject.textField(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.intFieldOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    /**
     * Parses mpv's `track-list` [JsonArray] into audio and subtitle [MediaTrackOption] lists,
     * selected audio metadata (for object-audio/IMAX classification), and [audioOnly] state.
     */
    fun parse(
        tracks: JsonArray,
        activeSubtitles: List<ExternalSubtitleConfig> = emptyList(),
        audioTrackType: Int = TRACK_TYPE_AUDIO,
        subtitleTrackType: Int = TRACK_TYPE_TEXT,
        languageLabel: (String) -> String = ::defaultLanguageLabel,
        fallbackLabel: (type: TrackType, trackId: Int, ordinal1Based: Int) -> String = { _, id, _ -> "Track $id" },
    ): ParsedTrackList {
        val audioOpts = ArrayList<MediaTrackOption>()
        val subOpts = ArrayList<MediaTrackOption>()
        var selectedAudio = SelectedAudioTrackMeta()
        for ((idx, element) in tracks.withIndex()) {
            val obj = element as? JsonObject ?: continue
            val type = obj.textField("type")
            if (type != "audio" && type != "sub") continue
            val id = obj.intFieldOrNull("id") ?: continue
            val selected = obj.flagTrue("selected")
            val lang = obj.textField("lang")
            val title = obj.textField("title")
            val codec = obj.textField("codec")
            val decoderDesc = obj.textField("decoder-desc")
            val channels = obj.intFieldOrNull("demux-channel-count") ?: 0
            val isDefault = obj.flagTrue("default")
            val streamIndex = obj.intFieldOrNull("ff-index")
            val langDisplay = languageLabel(lang)
            val label = listOfNotNull(
                title.takeIf { it.isNotBlank() },
                langDisplay.takeIf { it.isNotBlank() },
                codec.takeIf { it.isNotBlank() }?.uppercase(),
            ).joinToString(" · ").ifBlank {
                if (type == "audio") {
                    fallbackLabel(TrackType.AUDIO, id, audioOpts.size + 1)
                } else {
                    fallbackLabel(TrackType.TEXT, id, subOpts.size + 1)
                }
            }
            when (type) {
                "audio" -> {
                    if (selected) {
                        selectedAudio = SelectedAudioTrackMeta(
                            codec = codec,
                            title = title,
                            decoderDesc = decoderDesc,
                            language = lang,
                        )
                    }
                    audioOpts.add(
                        MediaTrackOption(
                            groupIndex = 0,
                            trackIndex = idx,
                            label = label,
                            language = lang,
                            isSelected = selected,
                            trackType = audioTrackType,
                            rawLabel = title,
                            channelCount = channels,
                            mimeType = codec,
                            isDefault = isDefault,
                            trackId = id.toString(),
                            streamIndex = streamIndex,
                        ),
                    )
                }
                "sub" -> subOpts.add(
                    MediaTrackOption(
                        groupIndex = 1,
                        trackIndex = idx,
                        label = label,
                        language = lang,
                        isSelected = selected,
                        trackType = subtitleTrackType,
                        rawLabel = title,
                        channelCount = 0,
                        mimeType = codec,
                        isDefault = isDefault,
                        trackId = id.toString(),
                        isForced = obj.flagTrue("forced"),
                        isHearingImpaired = obj.flagTrue("hearing-impaired"),
                        isExternal = obj.flagTrue("external"),
                        streamIndex = streamIndex,
                    ),
                )
            }
        }
        return ParsedTrackList(
            audioTracks = audioOpts,
            subtitleTracks = attachSidecarRoles(subOpts, activeSubtitles),
            audioOnly = audioOnly(tracks),
            selectedAudio = selectedAudio,
        )
    }

    // Some MKVs advertise the SDH role in the track title only. Match an
    // explicit role marker, never the language or a partial word.
    private val sdhMarker = Regex("""\bSDH\b""", RegexOption.IGNORE_CASE)

    /** sub-add preserves title and language, but not the server stream ID or accessibility flags. */
    fun attachSidecarRoles(
        tracks: List<MediaTrackOption>,
        sidecars: List<ExternalSubtitleConfig>,
    ): List<MediaTrackOption> {
        return tracks.map { track ->
            val sidecar = if (track.isExternal && track.rawLabel.isNotBlank()) {
                sidecars.singleOrNull { it.label == track.rawLabel }
            } else null
            val sdh = track.isHearingImpaired || sidecar?.isHearingImpaired == true ||
                sdhMarker.containsMatchIn(track.rawLabel)
            if (sidecar == null && sdh == track.isHearingImpaired) return@map track
            track.copy(
                isForced = track.isForced || sidecar?.isForced == true,
                isHearingImpaired = sdh,
                externalStreamId = sidecar?.streamId ?: track.externalStreamId,
            )
        }
    }
}
