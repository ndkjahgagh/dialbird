package com.dialbird.app.cast

enum class CastConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
}

enum class CastErrorReason {
    NONE,
    LOAD_FAILED,
    UNSUPPORTED_FORMAT_OR_HEADERS,
    NETWORK_UNREACHABLE,
    SESSION_START_FAILED,
}

data class CastSessionUiState(
    val isSupported: Boolean = false,
    val connectionState: CastConnectionState = CastConnectionState.DISCONNECTED,
    val deviceName: String = "",
    val activeTitle: String = "",
    val activeSubtitle: String = "",
    val activeArtworkUrl: String = "",
    val isLive: Boolean = true,
    val isPaused: Boolean = false,
    val isBuffering: Boolean = false,
    val canSeek: Boolean = false,
    val volume: Double = 1.0,
    val isMuted: Boolean = false,
    val errorReason: CastErrorReason = CastErrorReason.NONE,
    val deviceId: String = "",
    val hasActiveMedia: Boolean = false,
) {
    val isConnected: Boolean
        get() = connectionState == CastConnectionState.CONNECTED

    val isConnectingOrConnected: Boolean
        get() = connectionState != CastConnectionState.DISCONNECTED

    /** True only when the active Cast session has seekable non-live media (U03). */
    val allowsCastSeeking: Boolean
        get() = isConnected && hasActiveMedia && !isLive && canSeek
}

data class CastPlaybackProgress(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)
