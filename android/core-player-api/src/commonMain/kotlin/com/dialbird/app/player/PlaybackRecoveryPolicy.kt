package com.dialbird.app.player

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.roundToInt

enum class PlaybackFailureCategory {
    DECODER,
    AUTH,
    NOT_FOUND,
    RATE_LIMIT,
    SERVER,
    NETWORK,
    TRANSPORT_BLOCKED,
    RECORDING_HANDOFF,
    UNKNOWN,
}

enum class PlaybackRecoveryHint {
    DECODER,
    AUTH_HTTP_403,
    AUTH,
    NOT_FOUND,
    RATE_LIMIT,
    SERVER,
    NETWORK,
    TRANSPORT_BLOCKED,
    NONE,
}

object PlaybackRecoveryPolicy {
    fun classifyFailure(
        errorCode: PlaybackErrorCode,
        httpStatusCode: Int?,
        isDecoderFailure: Boolean,
    ): PlaybackFailureCategory = when {
        errorCode == PlaybackErrorCode.RECORDING_HANDOFF -> PlaybackFailureCategory.RECORDING_HANDOFF
        errorCode == PlaybackErrorCode.TRANSPORT_BLOCKED -> PlaybackFailureCategory.TRANSPORT_BLOCKED
        isDecoderFailure || errorCode == PlaybackErrorCode.CODEC_EXHAUSTED -> PlaybackFailureCategory.DECODER
        httpStatusCode == 401 || httpStatusCode == 403 -> PlaybackFailureCategory.AUTH
        httpStatusCode == 404 || httpStatusCode == 410 -> PlaybackFailureCategory.NOT_FOUND
        httpStatusCode == 429 -> PlaybackFailureCategory.RATE_LIMIT
        httpStatusCode != null && httpStatusCode in 500..599 -> PlaybackFailureCategory.SERVER
        httpStatusCode == null && errorCode == PlaybackErrorCode.UNAVAILABLE -> PlaybackFailureCategory.NETWORK
        else -> PlaybackFailureCategory.UNKNOWN
    }

    /** Maps the failure category and HTTP status to the user-facing recovery guidance hint. */
    fun resolveRecoveryHint(
        category: PlaybackFailureCategory,
        httpStatusCode: Int?,
    ): PlaybackRecoveryHint = when (category) {
        PlaybackFailureCategory.DECODER -> PlaybackRecoveryHint.DECODER
        PlaybackFailureCategory.AUTH ->
            if (httpStatusCode == 403) PlaybackRecoveryHint.AUTH_HTTP_403 else PlaybackRecoveryHint.AUTH
        PlaybackFailureCategory.NOT_FOUND -> PlaybackRecoveryHint.NOT_FOUND
        PlaybackFailureCategory.RATE_LIMIT -> PlaybackRecoveryHint.RATE_LIMIT
        PlaybackFailureCategory.SERVER -> PlaybackRecoveryHint.SERVER
        PlaybackFailureCategory.NETWORK -> PlaybackRecoveryHint.NETWORK
        PlaybackFailureCategory.TRANSPORT_BLOCKED -> PlaybackRecoveryHint.TRANSPORT_BLOCKED
        PlaybackFailureCategory.RECORDING_HANDOFF,
        PlaybackFailureCategory.UNKNOWN,
        -> if (httpStatusCode == 403) PlaybackRecoveryHint.AUTH_HTTP_403 else PlaybackRecoveryHint.NONE
    }

    fun shouldOfferSoftwareDecoding(
        category: PlaybackFailureCategory,
        currentDecoderOverride: VideoDecoderMode?,
        defaultDecoderMode: VideoDecoderMode,
        supportsSoftwareDecoding: Boolean,
    ): Boolean {
        if (!supportsSoftwareDecoding) return false
        if (category != PlaybackFailureCategory.DECODER) return false
        val effective = currentDecoderOverride ?: defaultDecoderMode
        return effective != VideoDecoderMode.SOFTWARE
    }
}

/**
 * Builds a concise technical summary safe for copying to clipboard: includes decoder, error code,
 * codecs, resolution, bitrate, and dropped frames while strictly omitting URLs, IPs, hosts, and credentials.
 */
object PlaybackDiagnosticsClipboardFormatter {
    private val schemeUrlRe = Regex("""(?:https?|rtsps?|rtmps?|rtmp|udp|rtp|smb)://\S+""", RegexOption.IGNORE_CASE)
    private val userInfoRe = Regex("""\b[^\s:@/]+:[^\s@/]+@[^\s/]+""")
    private val ipv4Re = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?\b""")
    private val bracketedIpv6Re = Regex("""\[[0-9A-Fa-f:]+\](?::\d{1,5})?""")

    fun scrubEndpointsAndCredentials(raw: String): String {
        var out = schemeUrlRe.replace(raw, "[redacted]")
        out = userInfoRe.replace(out, "[redacted]")
        out = ipv4Re.replace(out, "[redacted]")
        out = bracketedIpv6Re.replace(out, "[redacted]")
        return out
    }

    private fun pad2(v: Int): String = v.toString().padStart(2, '0')

    private fun formatUtcStamp(epochMs: Long): String {
        val dt = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.UTC)
        return "${dt.year.toString().padStart(4, '0')}-${pad2(dt.monthNumber)}-${pad2(dt.dayOfMonth)} " +
            "${pad2(dt.hour)}:${pad2(dt.minute)}:${pad2(dt.second)} UTC"
    }

    private fun formatFps(frameRate: Float): String {
        val scaled = (frameRate * 100f).roundToInt().coerceAtLeast(0)
        return " @ ${scaled / 100}.${pad2(scaled % 100)}fps"
    }

    fun formatRedactedSummary(
        appVersion: String,
        category: PlaybackFailureCategory,
        errorCode: PlaybackErrorCode,
        httpStatusCode: Int?,
        errorSummary: String?,
        diag: StreamDiagnosticsSnapshot?,
        fallbackDecoderMode: String,
        audioOutputMode: String,
        loudnessMode: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        redactor: (String) -> String = { it },
    ): String {
        val stamp = formatUtcStamp(nowMs)
        val resText = if (diag != null && diag.videoWidth > 0 && diag.videoHeight > 0) {
            val fpsPart = if (diag.frameRate > 0f && diag.frameRate.isFinite()) formatFps(diag.frameRate) else ""
            "${diag.videoWidth}x${diag.videoHeight}$fpsPart (${diag.hdrFormat})"
        } else {
            "unknown"
        }
        val bitrateText = when {
            diag == null || diag.videoBitrateKbps <= 0 -> "unknown"
            diag.bitrateEstimated -> "~${diag.videoBitrateKbps} kbps (est.)"
            else -> "${diag.videoBitrateKbps} kbps"
        }
        val safeSummary = errorSummary?.trim()?.takeIf { it.isNotEmpty() }?.let { scrubEndpointsAndCredentials(it) } ?: "none"
        val raw = buildString {
            appendLine("Dialbird $appVersion Playback Details")
            appendLine("Timestamp: $stamp")
            appendLine("Category: ${category.name}")
            appendLine("ErrorCode: ${errorCode.name}")
            if (httpStatusCode != null) appendLine("HTTPStatus: $httpStatusCode")
            appendLine("ErrorSummary: $safeSummary")
            appendLine("Decoder: ${diag?.decoderMode?.ifBlank { fallbackDecoderMode } ?: fallbackDecoderMode}")
            appendLine("VideoCodec: ${diag?.videoCodec?.ifBlank { "unknown" } ?: "unknown"} (${diag?.videoMime?.ifBlank { "-" } ?: "-"})")
            appendLine("Resolution: $resText")
            appendLine("Bitrate: $bitrateText")
            appendLine("DroppedFrames: ${diag?.droppedFrames ?: 0}")
            appendLine("AudioCodec: ${diag?.audioMime?.ifBlank { "unknown" } ?: "unknown"} (ch=${diag?.audioChannels ?: 0}, ${diag?.audioSampleRateHz ?: 0}Hz)")
            appendLine("AudioMode: $audioOutputMode | Loudness: $loudnessMode")
        }.trimEnd()
        return scrubEndpointsAndCredentials(redactor(raw))
    }
}
