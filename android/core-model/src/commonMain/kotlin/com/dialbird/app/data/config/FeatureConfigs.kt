package com.dialbird.app.data.config

import com.dialbird.app.DialbirdBuildConstants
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
    ALTERNATE_FEEDS,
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

    fun clampJumpSec(sec: Int): Int {
        val clamped = sec.coerceIn(JUMP_OPTIONS_SEC.first(), JUMP_OPTIONS_SEC.last())
        return JUMP_OPTIONS_SEC.minBy { kotlin.math.abs(it - clamped) }
    }
}

object DvrPaddingPolicy {
    val PRE_OPTIONS_MIN: List<Int> = listOf(0, 2, 5)
    val POST_OPTIONS_MIN: List<Int> = listOf(0, 5, 15, 30, 60)

    // Preserve saved values from other clients without widening the guide's booking-match rules.
    fun preChoices(saved: Int): List<Int> = choices(PRE_OPTIONS_MIN, clampPre(saved))
    fun postChoices(saved: Int): List<Int> = choices(POST_OPTIONS_MIN, clampPost(saved))

    private fun choices(presets: List<Int>, saved: Int): List<Int> =
        if (saved in presets) presets else (presets + saved).sorted()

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
    const val DIALBIRD = "Dialbird/${DialbirdBuildConstants.VERSION_NAME}"
    const val TIVIMATE = "TiviMate/4.7.0"
    const val VLC = "VLC/3.0.20"
    private val LEGACY_DIALBIRD_UA_RE = Regex("^Dialbird/\\d+\\.\\d+(?:\\.\\d+)?$")

    val PRESETS: List<UserAgentPreset> = listOf(
        UserAgentPreset(id = "dialbird", label = "Dialbird", userAgent = DIALBIRD),
        UserAgentPreset(id = "tivimate", label = "TiviMate", userAgent = TIVIMATE),
        UserAgentPreset(id = "vlc", label = "VLC", userAgent = VLC),
    )

    fun isDialbirdDefaultOrLegacy(userAgent: String): Boolean =
        LEGACY_DIALBIRD_UA_RE.matches(userAgent.trim())

    fun normalizeUpgradedUserAgent(userAgent: String): String {
        val clean = userAgent.trim()
        return if (isDialbirdDefaultOrLegacy(clean)) DIALBIRD else clean
    }

    fun matchingPreset(userAgent: String): UserAgentPreset? {
        val clean = userAgent.trim()
        if (clean.isEmpty()) return null
        if (isDialbirdDefaultOrLegacy(clean)) {
            return PRESETS.firstOrNull { it.id == "dialbird" }
        }
        return PRESETS.firstOrNull { it.userAgent == clean }
    }
}

enum class SourceExpiryStatus {
    NONE,
    ACTIVE,
    EXPIRING_SOON,
    EXPIRED,
}

@Serializable
data class EnabledAppModules(
    val iptvLive: Boolean = true,
    val sportsHub: Boolean = true,
    val dvrRecordings: Boolean = true,
    val iptvVod: Boolean = false,
    val plex: Boolean = false,
    val jellyfin: Boolean = false,
    val pinPlexRail: Boolean = false,
    val localMedia: Boolean = false,
) {
    val effectiveSports: Boolean get() = iptvLive && sportsHub
    val effectiveDvr: Boolean get() = iptvLive && dvrRecordings
    val hasAnyVod: Boolean get() = plex || jellyfin || iptvVod
    val hasAnyPrimaryModule: Boolean get() = iptvLive || hasAnyVod || localMedia
    val isPlexOnly: Boolean get() = plex && !iptvLive && !iptvVod && !jellyfin && !localMedia
    val isLocalMediaOnly: Boolean get() = localMedia && !iptvLive && !hasAnyVod

    fun ensureValidSelection(): EnabledAppModules =
        if (!hasAnyPrimaryModule) copy(iptvLive = true) else this
}

@Serializable
enum class DoviProfile7Mode {
    CONVERT_TO_8_1,
    PASS_RAW,
    FORCE_HDR10,
    ;

    companion object {
        fun fromString(raw: String?): DoviProfile7Mode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CONVERT_TO_8_1
    }
}

@Serializable
enum class PlexPlaybackMode {
    AUTO,
    FORCE_DIRECT_PLAY,
    FORCE_DIRECT_STREAM,
    CONTROLLED_TRANSCODE,
    ;

    companion object {
        fun fromString(raw: String?): PlexPlaybackMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

@Serializable
enum class PlexRouteTier {
    OFFLINE,
    LAN_SMB,
    LAN_HTTP,
    TAILSCALE,
    WAN,
    /** Plex's own relay: the last resort, slow, and never stored. */
    RELAY,
    ;

    /** Crosses the internet, so it never gets private-network access. */
    val isRemote: Boolean get() = this == WAN || this == RELAY

    companion object {
        fun fromString(raw: String?): PlexRouteTier =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: WAN
    }
}

@Serializable
enum class PlexSubtitlePolicy {
    CLIENT_SIDE_NEVER_BURN,
    ALLOW_BURN_IF_FORCED,
    ;

    companion object {
        fun fromString(raw: String?): PlexSubtitlePolicy =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CLIENT_SIDE_NEVER_BURN
    }
}

@Serializable
enum class PlexDownloadMode(
    val maxResolution: String,
    val bitrateKbps: Int,
) {
    ORIGINAL(maxResolution = "", bitrateKbps = 0),
    TRANSCODED_1080P_8M(maxResolution = "1920x1080", bitrateKbps = 8_000),
    TRANSCODED_720P_4M(maxResolution = "1280x720", bitrateKbps = 4_000),
    TRANSCODED_480P_2M(maxResolution = "854x480", bitrateKbps = 2_000),
    ;

    companion object {
        fun fromString(raw: String?): PlexDownloadMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ORIGINAL
    }
}

@Serializable
enum class PlexAudioPassthroughCodec {
    AC3,
    EAC3,
    EAC3_JOC,
    DTS,
    DTS_HD,
    TRUEHD,
    ;

    companion object {
        fun fromStringOrNull(raw: String?): PlexAudioPassthroughCodec? =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }

        fun fromString(raw: String?): PlexAudioPassthroughCodec =
            fromStringOrNull(raw) ?: AC3
    }
}
