package com.dialbird.app.vm

import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.OfflineSidecarCodec

/** Localize the same mandatory tracks for download cards, completion notices and playback. */
fun Strings.offlineSubtitleWarning(entry: VodDownloadEntity): String? {
    val missing = OfflineSidecarCodec.failedMandatorySidecars(entry.subtitleSidecarsJson)
    if (missing.isEmpty()) return null
    val details = missing.joinToString(", ") { track ->
        val name = track.displayTitle.ifBlank {
            track.language.ifBlank { str(VmStringKey.OFFLINE_SUBTITLE_TRACK, track.streamId.toString()) }
        }
        val roles = buildList {
            if (track.isForced) add(str(VmStringKey.OFFLINE_SUBTITLE_FORCED))
            if (track.isUserSelected) add(str(VmStringKey.OFFLINE_SUBTITLE_SELECTED))
            if (isEmpty()) add(str(VmStringKey.OFFLINE_SUBTITLE_REQUIRED))
        }
        // Never display arbitrary provider errors or URLs.
        val reason = when (track.unavailableReason.trim()) {
            "missing_delivery_url" -> VmStringKey.OFFLINE_SUBTITLE_NO_URL
            "unsafe_or_cross_origin_delivery_url" -> VmStringKey.OFFLINE_SUBTITLE_BLOCKED
            "unsupported_subtitle_codec" -> VmStringKey.OFFLINE_SUBTITLE_UNSUPPORTED
            "invalid_sidecar_url" -> VmStringKey.OFFLINE_SUBTITLE_INVALID
            else -> null
        }
        val label = "$name (${roles.joinToString(", ")})"
        if (reason == null) label else "$label - ${str(reason)}"
    }
    return if (missing.size == 1) {
        str(VmStringKey.OFFLINE_SUBTITLE_MISSING, details)
    } else {
        str(VmStringKey.OFFLINE_SUBTITLES_MISSING, missing.size, details)
    }
}
