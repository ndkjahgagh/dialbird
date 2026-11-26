package com.dialbird.app.data.config

import kotlinx.serialization.Serializable

@Serializable
enum class RemoteKeyAction {
    DEFAULT,
    NONE,
    MINI_GUIDE,
    RECENTS,
    AUDIO_CAPTIONS,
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

object LiveTimeshiftPolicy {
    val OPTIONS_SEC: List<Int> = listOf(0, 30, 120)

    fun clamp(sec: Int): Int = if (sec in OPTIONS_SEC) sec else 0
}

object DvrPaddingPolicy {
    val PRE_OPTIONS_MIN: List<Int> = listOf(0, 2, 5)
    val POST_OPTIONS_MIN: List<Int> = listOf(0, 5, 15, 30, 60)

    fun clampPre(m: Int): Int = m.coerceIn(0, 15)
    fun clampPost(m: Int): Int = m.coerceIn(0, 120)
}
