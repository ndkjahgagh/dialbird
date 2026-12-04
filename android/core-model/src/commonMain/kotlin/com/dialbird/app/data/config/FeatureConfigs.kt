package com.dialbird.app.data.config

import kotlinx.serialization.Serializable

@Serializable
enum class RemoteKeyAction {
    DEFAULT,
    NONE,
    MINI_GUIDE,
    RECENTS,
    AUDIO_CAPTIONS,
    AUDIO_TRACK,
    SUBTITLE_TRACK,
    START_OVER,
    RECORD,
    MULTI_VIEW,
    STATS_FOR_NERDS,
    SLEEP_TIMER,
    ASPECT_RATIO,
    LAST_CHANNEL,
    TV_GUIDE,
}

@Serializable
enum class JellyfinQualityPreset(val maxBitrateBps: Int) {
    AUTO_DIRECT(0),
    HD_1080P_10M(10_000_000),
    HD_720P_4M(4_000_000),
    SD_480P_1_5M(1_500_000),
    ;

    companion object {
        fun fromBitrateBps(bps: Int): JellyfinQualityPreset =
            entries.firstOrNull { it.maxBitrateBps == bps }
                ?: when {
                    bps <= 0 -> AUTO_DIRECT
                    bps <= 2_000_000 -> SD_480P_1_5M
                    bps <= 6_000_000 -> HD_720P_4M
                    else -> HD_1080P_10M
                }
    }
}

@Serializable
data class RemoteKeyBindings(
    val red: RemoteKeyAction = RemoteKeyAction.RECORD,
    val green: RemoteKeyAction = RemoteKeyAction.AUDIO_CAPTIONS,
    val yellow: RemoteKeyAction = RemoteKeyAction.MULTI_VIEW,
    val blue: RemoteKeyAction = RemoteKeyAction.STATS_FOR_NERDS,
    val okLongPress: RemoteKeyAction = RemoteKeyAction.LAST_CHANNEL,
)

@Serializable
data class CaptionStylePrefs(
    val textScalePercent: Int = 100,
    val textColorArgb: Int = 0xFFFFFFFF.toInt(),
    val bgAlphaPercent: Int = 70,
    val edgeType: Int = 1, // Maps to CaptionStyleCompat.EDGE_TYPE_*: 0 = none, 1 = outline, 2 = dropShadow
    val offsetMs: Long = 0L,
) {
    fun normalized(): CaptionStylePrefs = copy(
        textScalePercent = textScalePercent.coerceIn(50, 200),
        bgAlphaPercent = bgAlphaPercent.coerceIn(0, 100),
        edgeType = edgeType.coerceIn(0, 2),
        offsetMs = offsetMs.coerceIn(-10_000L, 10_000L),
    )
}

/** Single source of truth for caption style presets shared between Settings and Player Quick Options (UI-P1-11). */
object CaptionStylePresets {
    val TEXT_SCALE_PERCENTS: List<Int> = listOf(75, 100, 125, 150, 175, 200)
    val BG_ALPHA_PERCENTS: List<Int> = listOf(0, 25, 50, 70, 85, 100)
    val EDGE_TYPES: List<Int> = listOf(0, 1, 2)
    val OFFSET_STEP_DELTAS_MS: List<Long> = listOf(-500L, -250L, 0L, 250L, 500L)
    const val MIN_OFFSET_MS: Long = -10_000L
    const val MAX_OFFSET_MS: Long = 10_000L

    /** Computes the positive lead in microseconds applied to ExoPlayer's TextRenderer for negative offsets. */
    fun textRendererLeadUs(offsetMs: Long): Long {
        val clamped = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        return if (clamped < 0L) -clamped * 1_000L else 0L
    }

    /** Computes the positive display delay in milliseconds applied to SubtitleCueOverlay for positive offsets. */
    fun cueOverlayDelayMs(offsetMs: Long): Long {
        val clamped = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        return if (clamped > 0L) clamped else 0L
    }
}

object LiveTimeshiftPolicy {
    // RAM-only ExoPlayer back-buffer (`0s` / `30s` / `2m`): seekable live streams (HLS/DASH) keep
    // buffered segments in RAM without burning eMMC flash I/O on unseekable progressive TS streams.
    val OPTIONS_SEC: List<Int> = listOf(0, 30, 120)
    const val RAM_MAX_SEC: Int = 120

    fun clamp(sec: Int): Int {
        if (sec <= 0) return 0
        if (sec > RAM_MAX_SEC) return RAM_MAX_SEC
        if (sec in OPTIONS_SEC) return sec
        return OPTIONS_SEC.minByOrNull { kotlin.math.abs(it - sec) } ?: RAM_MAX_SEC
    }
}

@Serializable
enum class CommercialSkipMode {
    OFF,
    PROMPT,
    AUTO_SKIP,
    ;

    companion object {
        fun fromString(raw: String?): CommercialSkipMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: PROMPT
    }
}

object CommercialSkipPolicy {
    val JUMP_OPTIONS_SEC: List<Int> = listOf(30, 60, 120, 180)
    const val DEFAULT_JUMP_SEC: Int = 120

    fun clampJumpSec(sec: Int): Int = if (sec in JUMP_OPTIONS_SEC) sec else DEFAULT_JUMP_SEC
}

object DvrPaddingPolicy {
    val PRE_OPTIONS_MIN: List<Int> = listOf(0, 2, 5)
    val POST_OPTIONS_MIN: List<Int> = listOf(0, 5, 15, 30, 60)

    fun clampPre(m: Int): Int = m.coerceIn(0, 15)
    fun clampPost(m: Int): Int = m.coerceIn(0, 120)
}

@Serializable
enum class BackgroundSyncScope {
    FULL_CATALOG_AND_EPG,
    EPG_ONLY,
    ;

    companion object {
        fun fromString(raw: String?): BackgroundSyncScope =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: FULL_CATALOG_AND_EPG
    }
}

object BackgroundSyncPolicy {
    val INTERVAL_OPTIONS_HOURS: List<Int> = listOf(2, 4, 6, 12, 24)
    const val DEFAULT_INTERVAL_HOURS: Int = 12

    fun clampIntervalHours(hours: Int): Int {
        val clamped = hours.coerceIn(INTERVAL_OPTIONS_HOURS.first(), INTERVAL_OPTIONS_HOURS.last())
        return INTERVAL_OPTIONS_HOURS.minBy { kotlin.math.abs(it - clamped) }
    }
}

/** Quick-pick IPTV User-Agent preset shared across global Settings and per-source editors. */
data class UserAgentPreset(
    val id: String,
    val label: String,
    val userAgent: String,
)

/** Shared User-Agent presets for providers that gate streams by client User-Agent header. */
object UserAgentPresets {
    const val DIALBIRD = "Dialbird/2.5 (Android)"
    const val TIVIMATE = "TiviMate/4.7.0"
    const val VLC = "VLC/3.0.20"

    val PRESETS: List<UserAgentPreset> = listOf(
        UserAgentPreset(id = "dialbird", label = "Dialbird", userAgent = DIALBIRD),
        UserAgentPreset(id = "tivimate", label = "TiviMate", userAgent = TIVIMATE),
        UserAgentPreset(id = "vlc", label = "VLC", userAgent = VLC),
    )

    fun matchingPreset(userAgent: String): UserAgentPreset? {
        val clean = userAgent.trim()
        if (clean.isEmpty()) return null
        return PRESETS.firstOrNull { it.userAgent == clean }
    }
}

enum class SourceExpiryStatus {
    NONE,
    ACTIVE,
    EXPIRING_SOON,
    EXPIRED,
}
