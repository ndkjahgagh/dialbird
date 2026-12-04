package com.dialbird.app.player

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
)

data class TextCue(
    val text: String,
    val line: Float? = null,
    val position: Float? = null,
    val size: Float? = null,
)

data class DeviceCapabilitySnapshot(
    val videoCodecs: Set<String>,
    val supportsDolbyVisionDisplay: Boolean,
    val passthroughAudioCodecs: Set<String>,
) {
    fun directPlayVideoCodecs(): List<String> {
        val ordered = listOf("h264", "hevc", "vp9", "vp8", "av1", "mpeg2video")
        val filtered = ordered.filter { it in videoCodecs }
        return if (filtered.isNotEmpty()) filtered else listOf("h264", "hevc", "vp9")
    }

    fun directPlayAudioCodecs(ffmpegAudioAvailable: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(listOf("aac", "mp3", "flac", "opus", "vorbis", "pcm"))
        out.addAll(passthroughAudioCodecs)
        if (ffmpegAudioAvailable) {
            out.addAll(listOf("ac3", "eac3", "dts", "truehd"))
        }
        return out.toList()
    }
}
