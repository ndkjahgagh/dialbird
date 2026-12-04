package com.dialbird.app.data.config

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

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
    const val DIALBIRD = StreamUrlResolver.DEFAULT_USER_AGENT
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

object SourceExpiryPolicy {
    const val MIN_YEAR: Int = 2000
    const val MAX_YEAR: Int = 2100
    const val EXPIRING_SOON_WINDOW_DAYS: Long = 7L
    const val EXPIRING_SOON_WINDOW_SEC: Long = EXPIRING_SOON_WINDOW_DAYS * 86_400L

    // Exact UTC bounds covering 2000-01-01..2100-12-31 in every IANA timezone (UTC-12..UTC+14).
    const val MIN_VALID_EPOCH_SEC: Long = 946_634_400L // 2000-01-01T00:00:00+14:00
    const val MAX_VALID_EPOCH_SEC: Long = 4_134_023_999L // 2100-12-31T23:59:59-12:00

    private val ISO_DATE_REGEX = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")

    fun sanitizeEpochSec(epochSec: Long?): Long? =
        epochSec?.takeIf { it in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC }

    fun isManualOverride(manualExpiryEpochSec: Long?): Boolean =
        sanitizeEpochSec(manualExpiryEpochSec) != null

    fun effectiveExpiryEpochSec(
        manualExpiryEpochSec: Long?,
        providerExpiryEpochSec: Long?,
    ): Long? = sanitizeEpochSec(manualExpiryEpochSec) ?: providerExpiryEpochSec?.takeIf { it > 0L }

    fun parseIsoDate(raw: String): LocalDate? {
        val match = ISO_DATE_REGEX.matchEntire(raw.trim()) ?: return null
        val year = match.groupValues[1].toIntOrNull() ?: return null
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        if (year !in MIN_YEAR..MAX_YEAR) return null
        return runCatching { LocalDate.of(year, month, day) }.getOrNull()
    }

    fun parseIsoDateToEndOfDayEpochSec(
        raw: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val date = parseIsoDate(raw) ?: return null
        return date.atTime(LocalTime.of(23, 59, 59)).atZone(zoneId).toEpochSecond()
    }

    fun formatLocalDateIso(date: LocalDate): String =
        String.format(Locale.ROOT, "%04d-%02d-%02d", date.year, date.monthValue, date.dayOfMonth)

    fun formatEpochSecToIsoDate(
        epochSec: Long?,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val valid = sanitizeEpochSec(epochSec) ?: return ""
        val date = Instant.ofEpochSecond(valid).atZone(zoneId).toLocalDate()
        return formatLocalDateIso(date)
    }

    fun presetDateIso(
        today: LocalDate,
        months: Long = 0L,
        days: Long = 0L,
    ): String {
        val maxDate = LocalDate.of(MAX_YEAR, 12, 31)
        val minDate = LocalDate.of(MIN_YEAR, 1, 1)
        val candidate = today.plusMonths(months).plusDays(days)
        val clamped = when {
            candidate.isAfter(maxDate) -> maxDate
            candidate.isBefore(minDate) -> minDate
            else -> candidate
        }
        return formatLocalDateIso(clamped)
    }

    fun classify(
        expiryEpochSec: Long?,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): SourceExpiryStatus {
        val target = expiryEpochSec?.takeIf { it > 0L } ?: return SourceExpiryStatus.NONE
        val remainingSec = target - nowEpochSec
        return when {
            remainingSec <= 0L -> SourceExpiryStatus.EXPIRED
            remainingSec <= EXPIRING_SOON_WINDOW_SEC -> SourceExpiryStatus.EXPIRING_SOON
            else -> SourceExpiryStatus.ACTIVE
        }
    }
}
