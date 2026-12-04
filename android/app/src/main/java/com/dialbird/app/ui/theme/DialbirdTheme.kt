package com.dialbird.app.ui.theme

import androidx.annotation.StringRes
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.dialbird.app.R
import com.dialbird.app.i18n.LocaleFormatters
import java.time.ZoneOffset
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

enum class AppThemeMode(val prefValue: String, @StringRes val labelRes: Int) {
    LIGHT("LIGHT", R.string.theme_clubhouse_light),
    DARK_OLED("DARK_OLED", R.string.theme_dark_oled),
    DARK_CHARCOAL("DARK_CHARCOAL", R.string.theme_dark_charcoal),
    SYSTEM("SYSTEM", R.string.theme_follow_system),
    SCHEDULED("SCHEDULED", R.string.theme_scheduled);

    companion object {
        fun fromPref(raw: String?, isTvDefault: Boolean): AppThemeMode =
            entries.firstOrNull { it.prefValue.equals(raw, ignoreCase = true) }
                ?: if (isTvDefault) DARK_OLED else SYSTEM
    }
}

@Immutable
data class DialbirdPalette(
    val isDark: Boolean,
    val canvas: Color,
    val drawer: Color,
    val card: Color,
    val cardFocused: Color,
    val pillIdle: Color,
    val pillTextIdle: Color,
    val textPrimary: Color,
    val onAccent: Color,
    val textMuted: Color,
    val textSubtle: Color,
    val accent: Color,
    val accentText: Color,
    val liveGreen: Color,
    val error: Color,
    val warning: Color = error,
    val borderSubtle: Color,
    val cardDivider: Color = borderSubtle,
    val fieldOutline: Color = borderSubtle,
    val focusRing: Color,
    val overlayCard: Color,
    val overlayCardFocused: Color,
    val overlayPillIdle: Color,
    val overlayText: Color,
    val overlayTextMuted: Color,
    val overlayBorder: Color,
)

val ClubhouseLightPalette = DialbirdPalette(
    isDark = false,
    canvas = Color(0xFFF6F2E8),
    drawer = Color(0xFFF2EFE4),
    card = Color(0xFFFCFAF3),
    cardFocused = Color(0xFFE4EBDF),
    pillIdle = Color(0xFFF1EFE4),
    pillTextIdle = Color(0xFF334D40),
    textPrimary = Color(0xFF152C26),
    onAccent = Color(0xFFFFFCF1),
    textMuted = Color(0xFF475A50),
    textSubtle = Color(0xFF536359),
    accent = Color(0xFF183C32),
    accentText = Color(0xFF183C32),
    liveGreen = Color(0xFF276447),
    error = Color(0xFFA13723),
    warning = Color(0xFFA14A08),
    borderSubtle = Color(0xFF888B7F),
    cardDivider = Color(0xFFB5B9AA),
    fieldOutline = Color(0xFF888B7F),
    focusRing = Color(0xFFAF381F),
    overlayCard = Color(0xEE101715),
    overlayCardFocused = Color(0xFF1C2B25),
    overlayPillIdle = Color(0xDD141D1A),
    overlayText = Color(0xFFECE9E0),
    overlayTextMuted = Color(0xFFB5C2BA),
    overlayBorder = Color(0x66A5B2AA),
)

/** True-black OLED palette: #000000 canvas turns OLED pixels off; warm off-white prevents halation. */
val BroadcastOledDarkPalette = DialbirdPalette(
    isDark = true,
    canvas = Color(0xFF000000),
    drawer = Color(0xFF070908),
    card = Color(0xFF0D1110),
    cardFocused = Color(0xFF16201C),
    pillIdle = Color(0xFF121715),
    pillTextIdle = Color(0xFFD6DDD8),
    textPrimary = Color(0xFFECE9E0),
    onAccent = Color(0xFFF6F2E8),
    textMuted = Color(0xFFA5B2AA),
    textSubtle = Color(0xFF83928A),
    accent = Color(0xFF2E946B),
    accentText = Color(0xFF4FD1A5),
    liveGreen = Color(0xFF4ADE80),
    error = Color(0xFFF87171),
    warning = Color(0xFFF59E0B),
    borderSubtle = Color(0xFF626E69),
    cardDivider = Color(0xFF27322D),
    fieldOutline = Color(0xFF626E69),
    focusRing = Color(0xFFE07A47),
    overlayCard = Color(0xEE0D1110),
    overlayCardFocused = Color(0xFF1A2822),
    overlayPillIdle = Color(0xDD121715),
    overlayText = Color(0xFFECE9E0),
    overlayTextMuted = Color(0xFFA5B2AA),
    overlayBorder = Color(0x66A5B2AA),
)

/** Low-smear dark palette (#0B0E0D canvas) for OLED panels that show dark-to-black scroll smearing. */
val CharcoalDarkPalette = BroadcastOledDarkPalette.copy(
    canvas = Color(0xFF0B0E0D),
    drawer = Color(0xFF101513),
    card = Color(0xFF141A17),
    cardFocused = Color(0xFF1D2823),
    pillIdle = Color(0xFF181F1C),
    borderSubtle = Color(0xFF6A7671),
    cardDivider = Color(0xFF2D3A34),
    fieldOutline = Color(0xFF6A7671),
)


/** TV screens share layout and contrast roles across the daytime and OLED palettes. */
val HybridTvOledPalette = BroadcastOledDarkPalette.copy(
    drawer = Color(0xFF0B121D),
    card = Color(0xFF111C2B),
    cardFocused = Color(0xFF1C3248),
    pillIdle = Color(0xFF172435),
    pillTextIdle = Color(0xFFD5E1EF),
    textPrimary = Color(0xFFF2F6FB),
    onAccent = Color(0xFF041823),
    textMuted = Color(0xFFB1C1D4),
    textSubtle = Color(0xFF98ADBF),
    accent = Color(0xFF58CFF3),
    accentText = Color(0xFF8ADDFC),
    borderSubtle = Color(0xFF5D7389),
    cardDivider = Color(0xFF2A3D51),
    fieldOutline = Color(0xFF5D7389),
    focusRing = Color(0xFFB1E9FC),
    overlayCard = Color(0xF20D1724),
    overlayCardFocused = Color(0xFF20384F),
    overlayPillIdle = Color(0xF2162739),
    overlayText = Color(0xFFF2F6FB),
    overlayTextMuted = Color(0xFFC3D3E4),
    overlayBorder = Color(0xFF405972),
)

internal val HybridTvPlaybackCapsuleWidth = 640.dp
internal val HybridTvPlaybackCapsuleRadius = 22.dp

private val HybridTvCharcoalPalette = HybridTvOledPalette.copy(canvas = Color(0xFF0A1018))

private val HybridTvDaylightPalette = ClubhouseLightPalette.copy(
    canvas = Color(0xFFEFF4FA),
    drawer = Color(0xFFE2EBF5),
    card = Color(0xFFFBFDFF),
    cardFocused = Color(0xFFDCEFFC),
    pillIdle = Color(0xFFE6EEF7),
    pillTextIdle = Color(0xFF243F55),
    textPrimary = Color(0xFF101E30),
    onAccent = Color.White,
    textMuted = Color(0xFF3C536C),
    textSubtle = Color(0xFF4B6076),
    accent = Color(0xFF075F90),
    accentText = Color(0xFF075F90),
    liveGreen = Color(0xFF156244),
    borderSubtle = Color(0xFF6F849A),
    cardDivider = Color(0xFFBACBDD),
    fieldOutline = Color(0xFF6F849A),
    focusRing = Color(0xFF07577F),
    overlayCard = HybridTvOledPalette.overlayCard,
    overlayCardFocused = HybridTvOledPalette.overlayCardFocused,
    overlayPillIdle = HybridTvOledPalette.overlayPillIdle,
    overlayText = HybridTvOledPalette.overlayText,
    overlayTextMuted = HybridTvOledPalette.overlayTextMuted,
    overlayBorder = HybridTvOledPalette.overlayBorder,
)

val LocalDialbirdColors = compositionLocalOf { ClubhouseLightPalette }

/** True inside dark video playback overlays (Mini-Guide, Recents, Track Selection, Multi-View). */
val LocalVideoOverlaySurface = compositionLocalOf { false }

/** Cached TV form-factor flag provided once by MainActivity (avoids per-composable PackageManager IPCs). */
val LocalIsTvDevice = staticCompositionLocalOf { false }

/** Cached system animator motion flag provided once by MainActivity (avoids per-card Settings.Global IPCs). */
val LocalMotionEnabled = staticCompositionLocalOf { true }

/** Shared minute-resolution wall-clock ticker provided by MainActivity so expiry/schedule states never go stale (UI-P2-01). */
val LocalMinuteClockEpoch = compositionLocalOf { System.currentTimeMillis() }

/** Whether the current window allows explicit portrait/landscape orientation toggling (false on Android 16+ sw>=600dp or multi-window, UI-P1-13). */
val LocalCanForceOrientation = staticCompositionLocalOf { true }

/** Cached active Dialbird locale provided once at root DialbirdAppTheme to avoid per-cell binder IPCs (P2-PERF-11). */
val LocalDialbirdLocale = staticCompositionLocalOf<Locale?> { null }

fun dialbirdColorScheme(palette: DialbirdPalette): ColorScheme = if (palette.isDark) {
    val computedOnPrimary = if (palette.accent.luminance() > 0.177f) Color(0xFF0A110E) else palette.onAccent
    darkColorScheme(
        primary = palette.accent,
        onPrimary = computedOnPrimary,
        primaryContainer = palette.cardFocused,
        onPrimaryContainer = palette.textPrimary,
        secondary = palette.liveGreen,
        onSecondary = Color(0xFF07160F),
        background = palette.canvas,
        onBackground = palette.textPrimary,
        surface = palette.card,
        onSurface = palette.textPrimary,
        surfaceVariant = palette.cardFocused,
        onSurfaceVariant = palette.textMuted,
        surfaceContainerLowest = palette.canvas,
        surfaceContainerLow = palette.drawer,
        surfaceContainer = palette.card,
        surfaceContainerHigh = palette.pillIdle,
        surfaceContainerHighest = palette.cardFocused,
        surfaceTint = palette.accent,
        outline = palette.fieldOutline,
        outlineVariant = palette.cardDivider,
        error = palette.error,
        onError = Color(0xFF1A0706),
    )
} else {
    lightColorScheme(
        primary = palette.accent,
        onPrimary = palette.onAccent,
        primaryContainer = palette.cardFocused,
        onPrimaryContainer = palette.textPrimary,
        secondary = palette.liveGreen,
        onSecondary = palette.onAccent,
        background = palette.canvas,
        onBackground = palette.textPrimary,
        surface = palette.card,
        onSurface = palette.textPrimary,
        surfaceVariant = palette.cardFocused,
        onSurfaceVariant = palette.textMuted,
        surfaceContainerLowest = palette.card,
        surfaceContainerLow = palette.canvas,
        surfaceContainer = palette.drawer,
        surfaceContainerHigh = palette.card,
        surfaceContainerHighest = palette.cardFocused,
        surfaceTint = palette.accent,
        outline = palette.fieldOutline,
        outlineVariant = palette.cardDivider,
        error = palette.error,
        onError = palette.onAccent,
    )
}

/**
 * Resolves whether OLED dark mode should be active for the given [mode] and time.
 * For [AppThemeMode.SCHEDULED], light mode is active during [lightStartMin, darkStartMin)
 * (handling both normal daytime and overnight wraparound windows cleanly).
 */
fun resolveIsDarkTheme(
    mode: AppThemeMode,
    systemDark: Boolean,
    nowMs: Long,
    timeZone: TimeZone,
    lightStartMin: Int = 7 * 60,
    darkStartMin: Int = 20 * 60,
): Boolean = when (mode) {
    AppThemeMode.LIGHT -> false
    AppThemeMode.DARK_OLED, AppThemeMode.DARK_CHARCOAL -> true
    AppThemeMode.SYSTEM -> systemDark
    AppThemeMode.SCHEDULED -> {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val lightStart = lightStartMin.coerceIn(0, 1439)
        val darkStart = darkStartMin.coerceIn(0, 1439)
        val isLight = when {
            lightStart == darkStart -> false
            lightStart < darkStart -> minuteOfDay in lightStart until darkStart
            else -> minuteOfDay >= lightStart || minuteOfDay < darkStart
        }
        !isLight
    }
}

fun resolveDialbirdPalette(
    mode: AppThemeMode,
    systemDark: Boolean,
    nowMs: Long,
    timeZone: TimeZone,
    lightStartMin: Int = 7 * 60,
    darkStartMin: Int = 20 * 60,
    isTv: Boolean = false,
): DialbirdPalette {
    if (mode == AppThemeMode.DARK_CHARCOAL) {
        return if (isTv) HybridTvCharcoalPalette else CharcoalDarkPalette
    }
    val dark = resolveIsDarkTheme(mode, systemDark, nowMs, timeZone, lightStartMin, darkStartMin)
    return when {
        isTv && dark -> HybridTvOledPalette
        isTv -> HybridTvDaylightPalette
        dark -> BroadcastOledDarkPalette
        else -> ClubhouseLightPalette
    }
}

fun formatMinuteOfDay(
    minuteOfDay: Int,
    use24Hour: Boolean,
    locale: Locale = Locale.getDefault(),
): String {
    val clamped = minuteOfDay.coerceIn(0, 1439)
    return LocaleFormatters.formatTime(
        epochMillis = clamped * 60_000L,
        zoneId = ZoneOffset.UTC,
        use24Hour = use24Hour,
        locale = locale,
    )
}
