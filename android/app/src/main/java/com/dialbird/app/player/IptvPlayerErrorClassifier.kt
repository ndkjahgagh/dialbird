package com.dialbird.app.player

import android.media.MediaCodec
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import com.dialbird.app.R
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

/**
 * Pool of Media3 [androidx.media3.exoplayer.ExoPlayer] slots supporting single-view (live/VOD/DRM/SMB/HDR/ASS) and
 * Multi-View (`2x2`, `1+3`, `1+1`, `PiP`) playback.
 *
 * Modular architecture (`PL-P3-1`):
 * - [DialbirdRenderersFactory]: video/audio/text renderers, Multi-View VDEC QoS & temporal decimation
 * - [DialbirdAudioSinkWrapper]: AudioSink wrapper, LPCM/passthrough routing, stall detection
 * - [DialbirdMediaSourceFactory]: HLS/DASH/TS/MKV/SMB media sources, cookies, ClearKey, ABR
 * - [HdrBitstreamRewriters]: Dolby Vision/HDR10+/SPS parsing & MTK/Amlogic codec reuse rules
 * - [SlotWatchdogController]: black-screen & rendered-output watchdogs + FPS collapse detection
 * - [DialbirdMediaSessionAdapter]: Media3 MediaSession wrapper & callback
 */
import com.dialbird.app.player.IptvPlayerPool.Companion.STANDARD_RATES
import com.dialbird.app.player.IptvPlayerPool.VideoResolutionTier

/**
 * Phase 2 (`R3`): Pure playback error, codec-exhaustion, resolution step-down, and portal request
 * materialization helpers extracted from [IptvPlayerPool.Companion].
 */
@UnstableApi
internal object IptvPlayerErrorClassifier {
    fun snapStandardRefreshRate(rawFps: Float): Float {
        if (rawFps <= 1f || rawFps.isNaN()) return 0f
        var best = 0f
        var bestDiff = Float.MAX_VALUE
        for (cand in STANDARD_RATES) {
            val d = abs(rawFps - cand)
            if (d < bestDiff) {
                bestDiff = d
                best = cand
            }
        }
        return if (bestDiff <= 0.6f) best else rawFps.coerceIn(15f, 240f)
    }

    fun isSmbIoError(error: Throwable?): Boolean {
        if (error == null) return false
        if (error is PlaybackException &&
            error.errorCode in setOf(
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            )
        ) {
            return true
        }
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is IOException || cur is SMBApiException || cur is SMBRuntimeException) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    @JvmOverloads
    fun classifyErrorCode(error: Throwable?, isMultiView: Boolean = false): PlaybackErrorCode = when {
        error == null -> PlaybackErrorCode.NONE
        com.dialbird.app.data.ingest.CredentialTransportException.find(error) != null -> PlaybackErrorCode.TRANSPORT_BLOCKED
        isCodecResourceExhausted(error, isMultiView = isMultiView) -> PlaybackErrorCode.CODEC_EXHAUSTED
        else -> PlaybackErrorCode.UNAVAILABLE
    }

    fun httpResponse(error: Throwable?): HttpDataSource.InvalidResponseCodeException? {
        var cause = error
        repeat(12) {
            val current = cause ?: return null
            if (current is HttpDataSource.InvalidResponseCodeException) return current
            cause = current.cause
        }
        return null
    }

    fun extractHttpStatusCode(error: Throwable?): Int? = httpResponse(error)?.responseCode

    internal fun isOriginPolicyBlock(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(12).any {
            it is IOException && it.message?.startsWith("Blocked ", ignoreCase = true) == true
        }

    fun isUnrecognizedFormatError(error: Throwable?): Boolean {
        var cur = error
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is UnrecognizedInputFormatException) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun isAudioDecoderError(error: PlaybackException): Boolean {
        if (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        ) {
            return true
        }
        if (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
        ) {
            val renderer = error as? ExoPlaybackException
            when (MimeTypes.getTrackType(renderer?.rendererFormat?.sampleMimeType)) {
                C.TRACK_TYPE_VIDEO -> return false
                C.TRACK_TYPE_AUDIO -> return true
            }
            val msg = buildString {
                var c: Throwable? = error
                var d = 0
                while (c != null && d < 6) {
                    append(c.message.orEmpty()).append(' ')
                    c = c.cause
                    d++
                }
            }.lowercase(Locale.US)
            if ("video/" in msg || "videorenderer" in msg) return false
            if ("audio" in msg || "ac3" in msg || "ec-3" in msg || "truehd" in msg || "atmos" in msg || "mp2" in msg) {
                return true
            }
        }
        return false
    }

    fun isDecoderFailure(error: Throwable?): Boolean {
        val pex = error as? PlaybackException ?: return false
        return pex.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            pex.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
            pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            isAudioDecoderError(pex) ||
            isCodecResourceExhausted(pex)
    }

    @JvmOverloads
    fun isCodecResourceExhausted(error: Throwable?, isMultiView: Boolean = false): Boolean {
        if (error == null) return false
        val pex = error as? PlaybackException
        return isCodecResourceExhausted(
            error = error,
            errorCode = pex?.errorCode,
            isAudioError = pex != null && isAudioDecoderError(pex),
            isHttpError = httpResponse(error) != null,
            isMultiView = isMultiView,
        )
    }

    internal fun isCodecResourceExhausted(
        error: Throwable?,
        errorCode: Int?,
        isAudioError: Boolean,
        isHttpError: Boolean,
        isMultiView: Boolean = false,
    ): Boolean {
        if (error == null) return false
        val isDecoderInitFailed = errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        val isDecoderErrorCode = errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
            errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is MediaCodec.CodecException) {
                if (cur.isTransient ||
                    cur.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
                    cur.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED
                ) {
                    return true
                }
                val diag = runCatching { cur.diagnosticInfo }.getOrNull().orEmpty()
                if (hasResourceExhaustionDiagnostic(diag) || hasResourceExhaustionDiagnostic(cur.message.orEmpty())) {
                    return true
                }
            } else if (cur is IllegalStateException && isDecoderInitFailed && !isAudioError) {
                return true
            } else if (cur is OutOfMemoryError && !isHttpError && !isAudioError) {
                return true
            }
            if (!isHttpError && !isAudioError) {
                val isCodecOrMv = isDecoderErrorCode ||
                    isMultiView ||
                    cur is IllegalStateException ||
                    cur::class.java.simpleName.contains("Codec", ignoreCase = true) ||
                    cur::class.java.simpleName.contains("Decoder", ignoreCase = true)
                if (isCodecOrMv && hasResourceExhaustionDiagnostic(cur.message.orEmpty())) {
                    return true
                }
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun hasResourceExhaustionDiagnostic(text: String): Boolean {
        if (text.isBlank()) return false
        val lower = text.lowercase(Locale.US)
        return "no_memory" in lower ||
            "no memory" in lower ||
            "out of memory" in lower ||
            "decoder oom" in lower ||
            "codec oom" in lower ||
            "insufficient" in lower ||
            "reclaimed" in lower ||
            "no_more_instances" in lower ||
            "max concurrent" in lower ||
            "omx_errorinsufficientresources" in lower ||
            ("resource" in lower && ("exhaust" in lower || "unavailable" in lower || "busy" in lower || "limit" in lower)) ||
            ("too many" in lower && ("codec" in lower || "decoder" in lower || "instance" in lower))
    }

    internal fun isMedia3PinnedForCodecStepDown(
        slotIndex: Int,
        isMultiView: Boolean,
        request: ResolvedPlaybackRequest?,
        engineConfig: PlayerEngineConfig,
    ): Boolean {
        if (isMultiView || slotIndex != 0) return true
        val drm = request?.drmConfig
        if (drm != null && drm.scheme != DrmScheme.NONE) return true
        val effectivePref = if (request != null && request.preferredEngine != PlaybackEnginePreference.AUTO) {
            request.preferredEngine
        } else {
            engineConfig.playbackEnginePreference
        }
        return effectivePref != PlaybackEnginePreference.AUTO
    }

    internal fun nextResolutionStepDownTier(
        currentTier: VideoResolutionTier?,
        observedHeight: Int = 0,
        isMultiView: Boolean = false,
        displayMaxHeight: Int = 0,
    ): VideoResolutionTier? {
        if (currentTier != null) {
            val tiers = VideoResolutionTier.entries
            val nextIdx = currentTier.ordinal + 1
            return if (nextIdx < tiers.size) tiers[nextIdx] else null
        }
        val effectiveHeight = when {
            observedHeight > 0 -> observedHeight
            isMultiView -> 1080
            displayMaxHeight > 0 -> displayMaxHeight
            else -> 2160
        }
        return when {
            effectiveHeight > 2160 -> VideoResolutionTier.UHD_2160P
            effectiveHeight > 1080 -> VideoResolutionTier.FHD_1080P
            effectiveHeight > 720 -> VideoResolutionTier.HD_720P
            effectiveHeight > 480 -> VideoResolutionTier.SD_480P
            else -> null
        }
    }

    internal fun resolveCodecStepDownResumePositionMs(
        isLive: Boolean,
        currentPositionMs: Long,
        lastPositionMs: Long,
        lastStartPositionMs: Long,
    ): Long {
        if (isLive) return C.TIME_UNSET
        if (currentPositionMs > 0L) return currentPositionMs
        if (lastPositionMs > 0L) return lastPositionMs
        if (lastStartPositionMs > 0L) return lastStartPositionMs
        return C.TIME_UNSET
    }

    internal suspend fun materializePortalRequest(
        request: ResolvedPlaybackRequest,
    ): Result<ResolvedPlaybackRequest> {
        if (request.resolvePortalLink == null && request.resolvePortalLinkSuspend == null) {
            return Result.success(request)
        }
        return com.dialbird.app.data.config.runSuspendCatching {
            com.dialbird.app.data.ingest.SyncRequests.run { request.materializeAsync() }
        }
    }

    /** What to tell the viewer when [materializePortalRequest] got no address for [request]. */
    internal fun openFailureText(request: ResolvedPlaybackRequest): Int =
        if (request.url.startsWith(StreamUrlResolver.JELLYFIN_LIVE_SCHEME)) {
            R.string.err_jellyfin_open_channel
        } else {
            R.string.err_portal_open_channel
        }
}
