package com.dialbird.app.player

import com.dialbird.app.player.api.ExternalSubtitleConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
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
