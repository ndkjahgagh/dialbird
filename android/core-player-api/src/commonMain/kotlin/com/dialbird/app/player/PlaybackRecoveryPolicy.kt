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
 * codecs, resolution, bitrate, dropped frames, route summary, and recovery timeline while strictly
 * omitting URLs, IPs, hosts, local paths, titles, household IDs, and credentials (G03).
 */
object PlaybackDiagnosticsClipboardFormatter {
    private val sensitiveHeaderLinesRe = Regex(
        """(?:"(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token|plex-token|emby-token|mediabrowser-token))"\s*:\s*"(?:\\.|[^"\\\r\n])*")|""" +
            """(?:'(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token|plex-token|emby-token|mediabrowser-token))'\s*:\s*'(?:\\.|[^'\\\r\n])*')|""" +
            """(?:(?:^|\b)(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token|plex-token|emby-token|mediabrowser-token))\s*(?::|=)\s*[^\r\n]+)|""" +
            """(?:\bMediaBrowser\b[^\r\n]*\bToken\s*=\s*"?[^"\s,\r\n]+"?)""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
    )

    // Matches FeedbackDialog redaction rules while requiring `::` or 7 colons for unbracketed IPv6
    // so `HH:MM:SS` timestamps in `formatRedactedSummary` are never clobbered.
    private val privateDetailsRe = Regex(
        """[a-z][a-z0-9+.-]*://\S+|""" +
            """\\\\[^\s\\]+\\[^\s]+|""" +
            """\b(?:bearer|basic)\s+\S+|""" +
            """["']?(?:user(?:name)?|pass(?:word|phrase)?|pwd|token|auth(?:orization)?|api[_-]?key|x-plex-token|sig(?:nature)?|secret|cookie|mac|exportheadervalue|household[_-]?id|machine[_-]?identifier|server[_-]?machine[_-]?id|plex[_-]?user[_-]?uuid|client[_-]?identifier|media[_-]?title)["']?\s*(?::|=)\s*(?:"[^"\r\n]+"|'[^'\r\n]+'|\S+)|""" +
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
            """(?<![A-Za-z0-9])[A-Za-z]:[\\/][^\r\n"']+|""" +
            """(?:^|(?<=[\s"'(\[=:]))/(?:home|Users|mnt|media|Volumes|storage|sdcard|data|var|tmp|opt|srv|etc|proc|run)/[^\s"'\r\n]+""",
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

    private fun sanitizeLineToken(raw: String): String =
        raw.replace(lineBreakRe, " ").trim()

    private fun routeTierLabel(tier: PlaybackRouteTier): String = when (tier) {
        PlaybackRouteTier.OFFLINE -> "offline download"
        PlaybackRouteTier.LOCAL_FILE -> "local file"
        PlaybackRouteTier.LAN_SMB -> "local network (SMB)"
        PlaybackRouteTier.LAN_HTTP -> "local network"
        PlaybackRouteTier.TAILSCALE -> "Tailscale"
        PlaybackRouteTier.WAN -> "remote connection"
        PlaybackRouteTier.RELAY -> "relay"
        PlaybackRouteTier.PROXY_LOOPBACK -> "local proxy"
        PlaybackRouteTier.DOH_ROUTED -> "DoH route"
    }

    private fun isConversionRequested(method: String): Boolean {
        val lower = method.lowercase()
        return "transcode" in lower || "convert" in lower
    }

    /**
     * Builds a concise, confirmed-facts-only viewer explanation from [routeSummary] (G03).
     * Never claims conversion succeeded until [PlaybackRouteSummary.confirmedMethod] confirms it.
     */
    fun formatViewerExplanation(routeSummary: PlaybackRouteSummary): String {
        val parts = ArrayList<String>(6)
        val provider = sanitizeLineToken(routeSummary.providerKind).ifBlank { "Media" }
        parts += "$provider via ${routeTierLabel(routeSummary.routeTier)}."

        val confirmedMethod = sanitizeLineToken(routeSummary.confirmedMethod)
        val requestedMethod = sanitizeLineToken(routeSummary.requestedMethod)
        val confirmedVideo = sanitizeLineToken(routeSummary.confirmedVideoCodec)
        val observedVideo = sanitizeLineToken(routeSummary.observedVideoCodec)
        val confirmedAudio = sanitizeLineToken(routeSummary.confirmedAudioCodec)
        val reason = sanitizeLineToken(routeSummary.conversionReason)
        val evidence = routeSummary.conversionEvidence

        when (evidence) {
            ConversionEvidence.SERVER_DECLARED_COPY -> {
                parts += "Video unchanged."
            }
            ConversionEvidence.SERVER_DECLARED_TRANSCODE,
            ConversionEvidence.DECODER_OBSERVED_TRANSCODE,
            -> {
                val effectiveCodec = observedVideo.ifBlank { confirmedVideo }
                val codecNote = if (effectiveCodec.isNotBlank()) " ($effectiveCodec)" else ""
                val reasonNote = if (reason.isNotBlank()) " ($reason)" else ""
                parts += "Video converted$codecNote$reasonNote."
            }
            ConversionEvidence.UNKNOWN -> {
                if (isConversionRequested(requestedMethod) || isConversionRequested(confirmedMethod)) {
                    parts += "Conversion requested."
                }
            }
            null -> when {
                confirmedMethod.equals("DIRECT_PLAY", ignoreCase = true) ||
                    confirmedMethod.equals("COPY", ignoreCase = true) ||
                    confirmedMethod.equals("DIRECT_STREAM", ignoreCase = true) -> {
                    parts += "Video unchanged."
                }
                confirmedMethod.isNotBlank() && isConversionRequested(confirmedMethod) -> {
                    val effectiveCodec = observedVideo.ifBlank { confirmedVideo }
                    val codecNote = if (effectiveCodec.isNotBlank()) " ($effectiveCodec)" else ""
                    val reasonNote = if (reason.isNotBlank()) " ($reason)" else ""
                    parts += "Video converted$codecNote$reasonNote."
                }
                confirmedMethod.isBlank() && isConversionRequested(requestedMethod) -> {
                    parts += "Conversion requested."
                }
            }
        }

        if (confirmedAudio.isNotBlank()) {
            if (reason.contains("audio", ignoreCase = true)) {
                parts += "Audio converted ($confirmedAudio)."
            } else {
                parts += "Audio: $confirmedAudio."
            }
        }
        if (routeSummary.tunerWaitActive) {
            parts += "Waiting for previous tuner to release."
        }
        if (routeSummary.pendingSeekPositionMs != null &&
            routeSummary.pendingSeekPositionMs != routeSummary.confirmedPositionMs
        ) {
            parts += "Seek awaiting confirmation."
        }
        val subNote = sanitizeLineToken(routeSummary.unavailableSubtitleNote)
        if (subNote.isNotBlank()) {
            parts += if (subNote.endsWith(".")) subNote else "$subNote."
        }
        return scrubEndpointsAndCredentials(parts.joinToString(" "))
    }

    private fun collapseRecoveryEvents(events: List<PlaybackRecoveryEvent>): List<PlaybackRecoveryEvent> {
        if (events.isEmpty()) return emptyList()
        val collapsed = ArrayList<PlaybackRecoveryEvent>(events.size)
        for (ev in events) {
            val prev = collapsed.lastOrNull()
            if (prev != null &&
                prev.sessionId == ev.sessionId &&
                prev.selectionRevision == ev.selectionRevision &&
                prev.action == ev.action &&
                prev.detailCode == ev.detailCode
            ) {
                collapsed[collapsed.lastIndex] = prev.copy(
                    repeatCount = prev.repeatCount + ev.repeatCount.coerceAtLeast(1),
                    timestampMs = maxOf(prev.timestampMs, ev.timestampMs),
                )
            } else {
                collapsed.add(ev.copy(repeatCount = ev.repeatCount.coerceAtLeast(1)))
            }
        }
        return collapsed.takeLast(16)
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
        routeSummary: PlaybackRouteSummary? = null,
        recoveryEvents: List<PlaybackRecoveryEvent> = emptyList(),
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
            if (routeSummary != null) {
                val sid = sanitizeLineToken(routeSummary.sessionId).ifBlank { "-" }
                val provider = sanitizeLineToken(routeSummary.providerKind).ifBlank { "unknown" }
                val reqMethod = sanitizeLineToken(routeSummary.requestedMethod).ifBlank { "unspecified" }
                val serverDeclared = sanitizeLineToken(routeSummary.serverDeclaredMethod)
                val confMethod = sanitizeLineToken(routeSummary.confirmedMethod)
                val effectiveConfMethod = when {
                    routeSummary.conversionEvidence == ConversionEvidence.UNKNOWN &&
                        (isConversionRequested(reqMethod) || isConversionRequested(confMethod)) ->
                        "conversion requested (unconfirmed)"
                    confMethod.isNotBlank() -> confMethod
                    isConversionRequested(reqMethod) -> "conversion requested (unconfirmed)"
                    else -> "unconfirmed"
                }
                val reqVideo = sanitizeLineToken(routeSummary.requestedVideoCodec).ifBlank { "-" }
                val confVideo = sanitizeLineToken(routeSummary.confirmedVideoCodec).ifBlank { "unknown" }
                val obsVideo = sanitizeLineToken(routeSummary.observedVideoCodec)
                val confAudio = sanitizeLineToken(routeSummary.confirmedAudioCodec).ifBlank { "unknown" }
                appendLine("Session: $sid (rev=${routeSummary.selectionRevision})")
                appendLine("Provider: $provider | Route: ${routeSummary.routeTier.name}")
                appendLine("PlanRequested: $reqMethod (video=$reqVideo)")
                if (serverDeclared.isNotBlank()) {
                    appendLine("ServerDeclared: $serverDeclared")
                }
                if (routeSummary.conversionEvidence != null) {
                    appendLine("ConversionEvidence: ${routeSummary.conversionEvidence.name}")
                }
                appendLine("PlanConfirmed: $effectiveConfMethod (video=$confVideo, audio=$confAudio)")
                if (obsVideo.isNotBlank()) {
                    appendLine("ObservedVideoCodec: $obsVideo")
                }
                routeSummary.tuneTiming?.let { timing ->
                    val stages = buildList {
                        timing.headersLatencyMs?.let { add("headers=${it}ms") }
                        timing.firstPacketLatencyMs?.let { add("firstPacket=${it}ms") }
                        timing.firstKeyframeLatencyMs?.let { add("firstKeyframe=${it}ms") }
                        timing.firstDecodedLatencyMs?.let { add("firstDecoded=${it}ms") }
                        timing.firstRenderedLatencyMs?.let { add("firstRendered=${it}ms") }
                    }
                    if (stages.isNotEmpty()) {
                        appendLine("TuneTiming: ${stages.joinToString(", ")}")
                    }
                }
                val trackSummary = sanitizeLineToken(routeSummary.activeTrackSummary)
                if (trackSummary.isNotBlank()) appendLine("ActiveTracks: $trackSummary")
                val convReason = sanitizeLineToken(routeSummary.conversionReason)
                if (convReason.isNotBlank()) appendLine("ConversionReason: $convReason")
                if (routeSummary.confirmedPositionMs != null) {
                    appendLine("ConfirmedPositionMs: ${routeSummary.confirmedPositionMs}")
                }
                if (routeSummary.pendingSeekPositionMs != null) {
                    appendLine("PendingSeekPositionMs: ${routeSummary.pendingSeekPositionMs} (unconfirmed)")
                }
                if (routeSummary.lastAckProgressMs != null) {
                    appendLine("LastAckProgressMs: ${routeSummary.lastAckProgressMs}")
                }
                val outboxState = sanitizeLineToken(routeSummary.pendingOutboxState)
                if (outboxState.isNotBlank()) appendLine("OutboxState: $outboxState")
                if (routeSummary.tunerWaitActive) appendLine("TunerWait: ACTIVE")
                val subNote = sanitizeLineToken(routeSummary.unavailableSubtitleNote)
                if (subNote.isNotBlank()) appendLine("SubtitleNote: $subNote")
            }
            val collapsed = collapseRecoveryEvents(recoveryEvents)
            if (collapsed.isNotEmpty()) {
                appendLine("RecoveryTimeline:")
                for (ev in collapsed) {
                    val detail = sanitizeLineToken(ev.detailCode).takeIf { it.isNotEmpty() }?.let { "($it)" }.orEmpty()
                    val repeat = if (ev.repeatCount > 1) " x${ev.repeatCount}" else ""
                    val ts = if (ev.timestampMs > 0L) " @ ${formatUtcStamp(ev.timestampMs)}" else ""
                    appendLine("  - [rev=${ev.selectionRevision}] ${ev.action.name}$detail$repeat$ts")
                }
            }
        }.trimEnd()
        return scrubEndpointsAndCredentials(redactor(raw))
    }
}
