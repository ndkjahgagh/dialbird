package com.dialbird.app.player

import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.math.roundToInt

enum class PlaybackFailureCategory {
    DECODER,
    AUTH,
    PROVIDER_BLOCKED,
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
    PROVIDER_HTTP_456,
    NOT_FOUND,
    RATE_LIMIT,
    SERVER,
    NETWORK,
    TRANSPORT_BLOCKED,
    NONE,
}

object PlaybackRecoveryPolicy {
    /** The provider account is out of connections, whichever mirror or channel is asked. */
    fun isAccountRefusal(httpStatusCode: Int?): Boolean = httpStatusCode == 458 || httpStatusCode == 509

    fun classifyFailure(
        errorCode: PlaybackErrorCode,
        httpStatusCode: Int?,
        isDecoderFailure: Boolean,
    ): PlaybackFailureCategory = when {
        errorCode == PlaybackErrorCode.UNSUPPORTED -> PlaybackFailureCategory.UNKNOWN
        errorCode == PlaybackErrorCode.RECORDING_HANDOFF -> PlaybackFailureCategory.RECORDING_HANDOFF
        errorCode == PlaybackErrorCode.TRANSPORT_BLOCKED -> PlaybackFailureCategory.TRANSPORT_BLOCKED
        isDecoderFailure || errorCode == PlaybackErrorCode.CODEC_EXHAUSTED -> PlaybackFailureCategory.DECODER
        httpStatusCode == 401 || httpStatusCode == 403 -> PlaybackFailureCategory.AUTH
        httpStatusCode == 456 -> PlaybackFailureCategory.PROVIDER_BLOCKED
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
        PlaybackFailureCategory.AUTH -> if (httpStatusCode == 403) {
            PlaybackRecoveryHint.AUTH_HTTP_403
        } else {
            PlaybackRecoveryHint.AUTH
        }
        PlaybackFailureCategory.PROVIDER_BLOCKED -> PlaybackRecoveryHint.PROVIDER_HTTP_456
        PlaybackFailureCategory.NOT_FOUND -> PlaybackRecoveryHint.NOT_FOUND
        PlaybackFailureCategory.RATE_LIMIT -> PlaybackRecoveryHint.RATE_LIMIT
        PlaybackFailureCategory.SERVER -> PlaybackRecoveryHint.SERVER
        PlaybackFailureCategory.NETWORK -> PlaybackRecoveryHint.NETWORK
        PlaybackFailureCategory.TRANSPORT_BLOCKED -> PlaybackRecoveryHint.TRANSPORT_BLOCKED
        PlaybackFailureCategory.RECORDING_HANDOFF -> PlaybackRecoveryHint.NONE
        PlaybackFailureCategory.UNKNOWN -> when (httpStatusCode) {
            403 -> PlaybackRecoveryHint.AUTH_HTTP_403
            456 -> PlaybackRecoveryHint.PROVIDER_HTTP_456
            else -> PlaybackRecoveryHint.NONE
        }
    }

    /** True when a media server should convert the file because this device cannot play it as it is. */
    fun shouldFallbackToTranscode(
        errorCode: Int,
        httpCode: Int?,
        isUnrecognizedFormat: Boolean,
        isAudioErr: Boolean,
        audioRetryAttempted: Boolean,
    ): Boolean = httpCode !in setOf(401, 403, 404, 410) &&
        (isUnrecognizedFormat || errorCode in TRANSCODE_ERROR_CODES || (isAudioErr && audioRetryAttempted))

    /** Media3 decoder codes for an unavailable, failed or exceeded decoder. */
    private val TRANSCODE_ERROR_CODES = setOf(4001, 4003, 4004, 4005)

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
    private val sensitiveHeaderLinesRe = Regex(
        """(?:"(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token))"\s*:\s*"(?:\\.|[^"\\\r\n])*")|""" +
            """(?:'(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token))'\s*:\s*'(?:\\.|[^'\\\r\n])*')|""" +
            """(?:(?:^|\b)(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token))\s*(?::|=)\s*[^\r\n]+)""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
    )

    // Matches FeedbackDialog redaction rules while requiring `::` or 7 colons for unbracketed IPv6
    // so `HH:MM:SS` timestamps in `formatRedactedSummary` are never clobbered.
    private val privateDetailsRe = Regex(
        """[a-z][a-z0-9+.-]*://\S+|""" +
            """\\\\[^\s\\]+\\[^\s]+|""" +
            """\b(?:bearer|basic)\s+\S+|""" +
            """["']?(?:user(?:name)?|pass(?:word|phrase)?|pwd|token|auth(?:orization)?|api[_-]?key|secret|cookie|mac|exportheadervalue)["']?\s*(?::|=)\s*(?:"[^"\r\n]+"|'[^'\r\n]+'|\S+)|""" +
            """\b(?:[0-9a-f]{2}(?::|-)){5}[0-9a-f]{2}\b|""" +
            """\[[0-9:a-f]+\](?::\d{1,5})?(?:/\S*)?|""" +
            """(?<![A-Za-z0-9:])(?:(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}|(?:[0-9a-f]{1,4}:)*[0-9a-f]{0,4}::(?:[0-9a-f]{0,4}:)*(?:[0-9a-f]{1,4}|(?:\d{1,3}\.){3}\d{1,3})?)(?:/\d{1,3})?(?![A-Za-z0-9:])|""" +
            """\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?(?:/\S*)?\b|""" +
            """\blocalhost(?::\d{1,5})?(?:/\S*)?\b|""" +
            """\bwww\.[^\s]+|""" +
            """(?:[^\s/@]+@)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9-]+)+(?::\d{1,5})?(?:/\S*)?|""" +
            """\b[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+(?::\d{1,5}|/\S+)|""" +
            """(?<![A-Za-z0-9.-])(?!(?:c2|omx|vnd|java|javax|kotlin|kotlinx|android|androidx|okio|dalvik|ffmpeg|libmpv)\.|google\.[a-z0-9-]+\.decoder\b|com\.(?:dialbird|google\.android)\.)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,24}\b|""" +
            """\b(?:resolve\s+host|connect\s+to|hostname)\s*[:=]?\s*["']?[\w.-]+["']?|""" +
            """/(?:live|movie|series|timeshift)/[^/\s]+/[^/\s]+(?:/[^\s]*)?|""" +
            """(?:[a-z]:[\\/]Users[\\/]|/(?:home|Users)/)[^/\\\r\n]+(?:[/\\][^\r\n]*)?""",
        RegexOption.IGNORE_CASE,
    )

    fun scrubEndpointsAndCredentials(raw: String): String {
        var out = sensitiveHeaderLinesRe.replace(raw, "[redacted]")
        out = privateDetailsRe.replace(out, "[redacted]")
        return out
    }

    private fun pad2(v: Int): String = v.toString().padStart(2, '0')

    private fun formatUtcStamp(epochMs: Long): String {
        val dt = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.UTC)
        return "${dt.year.toString().padStart(4, '0')}-${pad2(dt.month.number)}-${pad2(dt.day)} " +
            "${pad2(dt.hour)}:${pad2(dt.minute)}:${pad2(dt.second)} UTC"
    }

    private fun formatFps(frameRate: Float): String {
        val scaled = (frameRate * 100f).roundToInt().coerceAtLeast(0)
        return " @ ${scaled / 100}.${pad2(scaled % 100)}fps"
    }

    private val lineBreakRe = Regex("""[\r\n]+""")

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
        val safeSummary = errorSummary
            ?.replace(lineBreakRe, " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "none"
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
