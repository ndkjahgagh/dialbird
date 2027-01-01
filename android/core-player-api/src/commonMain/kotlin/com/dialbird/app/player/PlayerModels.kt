package com.dialbird.app.player

import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexSubtitlePolicy
import kotlinx.serialization.Serializable

enum class StreamFormat {
    AUTO,
    HLS,
    DASH,
    PROGRESSIVE_TS,
    PROGRESSIVE_GENERIC,
}

fun StreamFormat.alternateLiveFormat(): StreamFormat = when (this) {
    StreamFormat.PROGRESSIVE_TS, StreamFormat.AUTO -> StreamFormat.HLS
    StreamFormat.HLS -> StreamFormat.PROGRESSIVE_TS
    else -> StreamFormat.HLS
}

object PlaybackConstants {
    /** Sentinel unset timestamp matching Media3 `C.TIME_UNSET` without Media3 dependency. */
    const val TIME_UNSET: Long = Long.MIN_VALUE + 1L
    const val MAX_LIVE_BACK_BUFFER_MS: Int = 120_000
    const val MIN_PLAYBACK_SPEED: Float = 0.5f
    const val MAX_PLAYBACK_SPEED: Float = 2.0f
    const val MIN_AUDIO_GAIN_PERCENT: Int = 100
    const val MAX_AUDIO_GAIN_PERCENT: Int = 200
    const val PLEX_SMB_FALLBACK_URL_HEADER: String = "X-Dialbird-Smb-Fallback-Url"

    fun clampAudioGainPercent(percent: Int): Int =
        percent.coerceIn(MIN_AUDIO_GAIN_PERCENT, MAX_AUDIO_GAIN_PERCENT)
}

@Serializable
enum class PlaybackEnginePreference {
    AUTO,
    PRIMARY,
    COMPATIBILITY,
    ;

    companion object {
        fun fromString(raw: String?): PlaybackEnginePreference =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

@Serializable
enum class DrmScheme {
    NONE,
    WIDEVINE,
    CLEARKEY,
}

@Serializable
data class DrmPlaybackConfig(
    val scheme: DrmScheme = DrmScheme.NONE,
    val licenseUrl: String? = null,
    val clearKeyPairs: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val manifestType: String = "",
) {
    override fun toString(): String = "DrmPlaybackConfig([redacted])"
}

enum class VideoAspectMode {
    FIT,
    FILL,
    RATIO_16_9,
    RATIO_4_3,
}

enum class LiveBufferProfile(
    val minMs: Int,
    val maxMs: Int,
    val playMs: Int,
    val rebufferMs: Int,
    val targetBytes: Int,
) {
    FAST_ZAP(1_500, 12_000, 400, 1_200, 16 * 1024 * 1024),
    NORMAL(2_500, 22_000, 650, 1_800, 32 * 1024 * 1024),
    LARGE(5_000, 40_000, 1_500, 3_500, 48 * 1024 * 1024),
    EXTRA_LARGE(8_000, 60_000, 2_500, 5_000, 64 * 1024 * 1024),
    ;

    companion object {
        fun fromString(raw: String?): LiveBufferProfile =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: NORMAL
    }
}

enum class AfrMode {
    OFF,
    SEAMLESS_ONLY,
    ALWAYS_MATCH,
    ;

    companion object {
        fun fromString(raw: String?): AfrMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: SEAMLESS_ONLY
    }
}

enum class AfrScope {
    ALL,
    VOD_ONLY,
    LIVE_ONLY,
    ;

    fun appliesTo(isLiveStream: Boolean): Boolean = when (this) {
        ALL -> true
        VOD_ONLY -> !isLiveStream
        LIVE_ONLY -> isLiveStream
    }

    companion object {
        fun fromString(raw: String?): AfrScope =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}

enum class AudioOutputMode {
    AUTO,
    HDMI_PASSTHROUGH,
    SOFTWARE_PCM,
    ;

    companion object {
        fun fromString(raw: String?): AudioOutputMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class VideoDecoderMode {
    HARDWARE,
    SOFTWARE,
    ;

    companion object {
        fun fromString(raw: String?): VideoDecoderMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: HARDWARE
    }
}

enum class AbrPolicy {
    AUTO_ABR,
    FORCE_MAX,
    ;

    companion object {
        fun fromString(raw: String?): AbrPolicy =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO_ABR
    }
}

enum class BroadcastLoudnessMode {
    OFF,
    STANDARD,
    SPEECH,
    NIGHT,
    ;

    companion object {
        fun fromString(raw: String?): BroadcastLoudnessMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: OFF
    }
}

enum class PlaybackErrorCode {
    NONE,
    RECORDING_HANDOFF,
    TRANSPORT_BLOCKED,
    CODEC_EXHAUSTED,
    UNAVAILABLE,
    UNSUPPORTED,
}

enum class TrackType {
    AUDIO,
    TEXT,
    VIDEO,
}

data class MediaTrackOption(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String,
    val language: String,
    val isSelected: Boolean,
    val trackType: Int,
    val rawLabel: String = "",
    val channelCount: Int = 0,
    val mimeType: String = "",
    val isDefault: Boolean = false,
    val trackId: String = "$groupIndex:$trackIndex",
    val isForced: Boolean = false,
    val isHearingImpaired: Boolean = false,
    val isExternal: Boolean = false,
    val streamIndex: Int? = null,
    val externalStreamId: Long? = null,
)

data class StreamDiagnosticsSnapshot(
    val videoWidth: Int,
    val videoHeight: Int,
    val frameRate: Float,
    val videoMime: String,
    val videoCodec: String,
    val videoBitrateKbps: Int,
    val bitrateEstimated: Boolean = false,
    val audioMime: String,
    val audioChannels: Int,
    val audioSampleRateHz: Int,
    val bufferedDurationMs: Long,
    val droppedFrames: Int,
    val decoderMode: String,
    val isLive: Boolean,
    val playbackSpeed: Float,
    val hdrFormat: String = "SDR",
    val audioUnderrunCount: Int = 0,
    val rebufferCount: Int = 0,
    val hdr10PlusPresent: Boolean = false,
    val dolbyVisionProfile: Int = 0,
    val audioObjectFormat: String = "",
    val isImaxEnhanced: Boolean = false,
    val thermalStatus: Int = 0,
    val audioOutput: AudioOutput? = null,
) {
    companion object {
        val EMPTY = StreamDiagnosticsSnapshot(
            videoWidth = 0,
            videoHeight = 0,
            frameRate = 0f,
            videoMime = "",
            videoCodec = "",
            videoBitrateKbps = 0,
            bitrateEstimated = false,
            audioMime = "",
            audioChannels = 0,
            audioSampleRateHz = 0,
            bufferedDurationMs = 0L,
            droppedFrames = 0,
            decoderMode = "",
            isLive = false,
            playbackSpeed = 1.0f,
            hdrFormat = "SDR",
        )
    }
}

data class PictureAdjustments(
    val contrast: Int = 0,
    val brightness: Int = 0,
    val saturation: Int = 0,
    val gamma: Int = 0,
    val hue: Int = 0,
    val sharpen: Float = 0f,
) {
    fun normalized(): PictureAdjustments = copy(
        contrast = contrast.coerceIn(MIN_ADJUSTMENT, MAX_ADJUSTMENT),
        brightness = brightness.coerceIn(MIN_ADJUSTMENT, MAX_ADJUSTMENT),
        saturation = saturation.coerceIn(MIN_ADJUSTMENT, MAX_ADJUSTMENT),
        gamma = gamma.coerceIn(MIN_ADJUSTMENT, MAX_ADJUSTMENT),
        hue = hue.coerceIn(MIN_ADJUSTMENT, MAX_ADJUSTMENT),
        sharpen = if (sharpen.isFinite()) sharpen.coerceIn(0f, MAX_SHARPEN) else 0f,
    )

    fun clamped(): PictureAdjustments = normalized()

    val isDefault: Boolean
        get() = contrast == 0 && brightness == 0 && saturation == 0 && gamma == 0 && hue == 0 && sharpen <= 0f

    companion object {
        const val MIN_ADJUSTMENT: Int = -100
        const val MAX_ADJUSTMENT: Int = 100
        const val MAX_SHARPEN: Float = 2f
        val DEFAULT = PictureAdjustments()
    }
}

data class PlayerEngineConfig(
    val liveBufferProfile: LiveBufferProfile = LiveBufferProfile.NORMAL,
    val audioOutputMode: AudioOutputMode = AudioOutputMode.AUTO,
    val videoDecoderMode: VideoDecoderMode = VideoDecoderMode.HARDWARE,
    val abrPolicy: AbrPolicy = AbrPolicy.AUTO_ABR,
    val tunneledPlayback: Boolean = false,
    val stereoDownmix: Boolean = false,
    val afrMode: AfrMode = AfrMode.SEAMLESS_ONLY,
    val audioSyncOffsetMs: Int = 0,
    val multiViewTileCount: Int = 1,
    val liveBackBufferMs: Int = 0,
    val liveTimeshiftSec: Int = 0,
    val broadcastLoudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF,
    val audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
    val playbackEnginePreference: PlaybackEnginePreference = PlaybackEnginePreference.AUTO,
    val doviProfile7Mode: DoviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
    val pgsHdrBrightnessPercent: Int = 70,
    val useLibassForAss: Boolean = true,
    val forceTrueHdPassthrough: Boolean = false,
    val plexAudioPassthroughCodecs: Set<PlexAudioPassthroughCodec> = DEFAULT_PLEX_PASSTHROUGH_CODECS,
    val plexSubtitlePolicy: PlexSubtitlePolicy = PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN,
) {
    val clampedAudioGainPercent: Int
        get() = PlaybackConstants.clampAudioGainPercent(audioGainPercent)

    val clampedPgsHdrBrightnessPercent: Int
        get() = pgsHdrBrightnessPercent.coerceIn(MIN_PGS_HDR_BRIGHTNESS_PERCENT, MAX_PGS_HDR_BRIGHTNESS_PERCENT)

    fun normalized(): PlayerEngineConfig = copy(
        audioSyncOffsetMs = audioSyncOffsetMs.coerceIn(MIN_AUDIO_SYNC_OFFSET_MS, MAX_AUDIO_SYNC_OFFSET_MS),
        multiViewTileCount = multiViewTileCount.coerceIn(1, MAX_MULTI_VIEW_TILE_COUNT),
        liveBackBufferMs = liveBackBufferMs.coerceIn(0, PlaybackConstants.MAX_LIVE_BACK_BUFFER_MS),
        liveTimeshiftSec = liveTimeshiftSec.coerceIn(0, LiveTimeshiftPolicy.RAM_MAX_SEC),
        audioGainPercent = clampedAudioGainPercent,
        pgsHdrBrightnessPercent = clampedPgsHdrBrightnessPercent,
    )

    companion object {
        const val MIN_AUDIO_SYNC_OFFSET_MS: Int = -1_000
        const val MAX_AUDIO_SYNC_OFFSET_MS: Int = 1_000
        const val MAX_MULTI_VIEW_TILE_COUNT: Int = 4
        const val MIN_PGS_HDR_BRIGHTNESS_PERCENT: Int = 30
        const val MAX_PGS_HDR_BRIGHTNESS_PERCENT: Int = 100
        val DEFAULT_PLEX_PASSTHROUGH_CODECS: Set<PlexAudioPassthroughCodec> = setOf(
            PlexAudioPassthroughCodec.AC3,
            PlexAudioPassthroughCodec.EAC3,
            PlexAudioPassthroughCodec.EAC3_JOC,
            PlexAudioPassthroughCodec.DTS,
            PlexAudioPassthroughCodec.DTS_HD,
        )
    }
}

data class TextCue(
    val text: String,
    val line: Float? = null,
    val position: Float? = null,
    val size: Float? = null,
    /** Opaque playback-scoped key. Keep native bitmaps out of the shared delay queue. */
    val bitmapId: Long? = null,
    // Preserve native placement through delayed rendering. In particular, negative
    // line numbers count up from the bottom and are not fractions of the viewport.
    val lineType: Int? = null,
    val lineAnchor: Int? = null,
    val positionAnchor: Int? = null,
    val textAlignment: String? = null,
    val multiRowAlignment: String? = null,
    val verticalType: Int? = null,
)

data class VideoLimits(val maxWidth: Int, val maxHeight: Int, val maxBitDepth: Int) {
    fun supports(width: Int, height: Int, depth: Int): Boolean =
        width <= maxWidth && height <= maxHeight && depth <= maxBitDepth

    /** Jellyfin's per-codec conditions form one rectangle. Advertise a real decoder. */
    fun orBetter(other: VideoLimits): VideoLimits {
        val area = maxWidth.toLong() * maxHeight
        val otherArea = other.maxWidth.toLong() * other.maxHeight
        return if (otherArea > area || (otherArea == area && other.maxBitDepth > maxBitDepth)) other else this
    }
}

data class DeviceCapabilitySnapshot(
    val videoCodecs: Set<String>,
    val supportsDolbyVisionDisplay: Boolean,
    val passthroughAudioCodecs: Set<String>,
    val supportsSpatializer: Boolean = false,
    val supportsHdr10PlusDisplay: Boolean = false,
    val supportsVvcHardware: Boolean = false,
    val supportsVc1Hardware: Boolean = false,
    val supportsDvProfile10: Boolean = false,
    val bluetoothAudioActive: Boolean = false,
    /** Limits by codec name. A codec that is missing has no known limit. */
    val videoLimits: Map<String, VideoLimits> = emptyMap(),
    val decoderVideoLimits: Map<String, List<VideoLimits>> = emptyMap(),
) {
    fun supportsVideoFormat(codec: String, width: Int, height: Int, depth: Int): Boolean {
        val decoders = decoderVideoLimits[codec]
        return if (decoders.isNullOrEmpty()) videoLimits[codec]?.supports(width, height, depth) != false
        else decoders.any { it.supports(width, height, depth) }
    }

    fun directPlayVideoCodecs(): List<String> {
        val ordered = listOf("h264", "hevc", "vp9", "vp8", "av1", "mpeg2video", "vvc", "vc1")
        val normalizedVideo = videoCodecs.mapTo(HashSet(videoCodecs.size)) { it.trim().lowercase() }
        val filtered = ordered.filter { codec ->
            codec in normalizedVideo ||
                (codec == "vvc" && supportsVvcHardware) ||
                (codec == "vc1" && supportsVc1Hardware)
        }
        return if (filtered.isNotEmpty()) filtered else listOf("h264", "hevc", "vp9")
    }

    fun directPlayAudioCodecs(ffmpegAudioAvailable: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(listOf("aac", "mp3", "flac", "opus", "vorbis", "pcm", "xhe-aac"))
        val normalizedPassthrough = passthroughAudioCodecs
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        if (!bluetoothAudioActive) {
            out.addAll(normalizedPassthrough)
        }
        if (supportsSpatializer || (!bluetoothAudioActive && "iamf" in normalizedPassthrough)) {
            out.add("iamf")
        }
        if (ffmpegAudioAvailable) {
            out.addAll(
                listOf(
                    "ac3", "eac3", "dts", "truehd",
                    "ac4", "mlp", "wavpack", "wmapro", "wmalossless", "wmav2", "ape",
                ),
            )
        }
        return out.toList()
    }
}

/**
 * Backend-reported media seekable range in milliseconds (T04).
 */
data class SeekableRangeMs(
    val startMs: Long,
    val endMs: Long,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    val isValid: Boolean get() = startMs >= 0L && endMs > startMs
}

/**
 * Enum-only route classification across all playback sources (G03).
 */
@Serializable
enum class PlaybackRouteTier {
    OFFLINE,
    LOCAL_FILE,
    LAN_SMB,
    LAN_HTTP,
    TAILSCALE,
    WAN,
    RELAY,
    PROXY_LOOPBACK,
    DOH_ROUTED,
}

/**
 * Enum-only recovery decision actions captured in bounded local diagnostics (G03).
 */
@Serializable
enum class PlaybackRecoveryAction {
    FORMAT_FLIP,
    BACKUP_DNS,
    PEER_FAILOVER,
    SW_DECODER_FALLBACK,
    TRANSCODE_FALLBACK,
    TUNER_RELEASE_WAIT,
    STALL_RECONNECT,
    CONNECTIVITY_WAIT,
    MANUAL_RETRY,
}

/**
 * Separates requested, server-declared, and decoder-observed video conversion facts (G03).
 */
@Serializable
enum class ConversionEvidence {
    /** Opaque or unverified route: no explicit server codec declaration or decoder observation yet. */
    UNKNOWN,
    /** Server explicitly declared direct play / video stream copy (video unchanged). */
    SERVER_DECLARED_COPY,
    /** Server explicitly declared video transcoding (e.g., non-copy target VideoCodec). */
    SERVER_DECLARED_TRANSCODE,
    /** Local decoder positively observed a converted video stream. */
    DECODER_OBSERVED_TRANSCODE,
}

/**
 * Privacy-safe per-stage channel/stream tune latency timestamps in monotonic milliseconds (Live Dispatcharr).
 * Legacy callers passing wall-clock epoch ms remain compatible; negative deltas (clock skew or out-of-order
 * samples) return `null` rather than being masked as `0ms`.
 */
@Serializable
data class TuneTimingBreakdown(
    val requestStartMs: Long = 0L,
    val responseHeadersMs: Long? = null,
    val firstPacketMs: Long? = null,
    val firstKeyframeMs: Long? = null,
    val firstDecodedFrameMs: Long? = null,
    val firstRenderedFrameMs: Long? = null,
) {
    private fun monotonicDeltaOrNull(stageMs: Long?): Long? {
        if (stageMs == null || requestStartMs <= 0L || stageMs < requestStartMs) return null
        return stageMs - requestStartMs
    }

    val headersLatencyMs: Long?
        get() = monotonicDeltaOrNull(responseHeadersMs)
    val firstPacketLatencyMs: Long?
        get() = monotonicDeltaOrNull(firstPacketMs)
    val firstKeyframeLatencyMs: Long?
        get() = monotonicDeltaOrNull(firstKeyframeMs)
    val firstDecodedLatencyMs: Long?
        get() = monotonicDeltaOrNull(firstDecodedFrameMs)
    val firstRenderedLatencyMs: Long?
        get() = monotonicDeltaOrNull(firstRenderedFrameMs)
}

/**
 * Immutable, privacy-safe summary of the active playback route and confirmed-vs-requested state (G03).
 * Never store URLs, credentials, file paths, media titles, or household identifiers in these fields.
 */
data class PlaybackRouteSummary(
    val sessionId: String = "",
    val selectionRevision: Long = 0L,
    val providerKind: String = "",
    val routeTier: PlaybackRouteTier = PlaybackRouteTier.WAN,
    val requestedMethod: String = "",
    val confirmedMethod: String = "",
    val requestedVideoCodec: String = "",
    val confirmedVideoCodec: String = "",
    val confirmedAudioCodec: String = "",
    val activeTrackSummary: String = "",
    val conversionReason: String = "",
    val confirmedPositionMs: Long? = null,
    val pendingSeekPositionMs: Long? = null,
    val lastAckProgressMs: Long? = null,
    val pendingOutboxState: String = "",
    val tunerWaitActive: Boolean = false,
    val unavailableSubtitleNote: String = "",
    val serverDeclaredMethod: String = "",
    val observedVideoCodec: String = "",
    val conversionEvidence: ConversionEvidence? = null,
    val tuneTiming: TuneTimingBreakdown? = null,
)

/**
 * Bounded recovery timeline event for playback diagnostics (G03).
 */
data class PlaybackRecoveryEvent(
    val sessionId: String,
    val selectionRevision: Long,
    val action: PlaybackRecoveryAction,
    val detailCode: String = "",
    val timestampMs: Long = 0L,
    val repeatCount: Int = 1,
)
