package com.dialbird.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.dialbird.app.i18n.LocaleFormatters
import java.time.ZoneOffset
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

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
    val overlayPanel: Color = Color(DialbirdPaletteTokens.CinemaGlassDark.overlayPanel),
    val overlayScrim: Color = Color(DialbirdPaletteTokens.CinemaGlassDark.overlayScrim),
    val overlayScrimStrong: Color = Color(DialbirdPaletteTokens.CinemaGlassDark.overlayScrimStrong),
    val overlayErrorText: Color = Color(DialbirdPaletteTokens.CinemaGlassDark.overlayErrorText),
    val overlayWarningText: Color = Color(DialbirdPaletteTokens.CinemaGlassDark.overlayWarningText),
    val overlayDivider: Color = Color(DialbirdPaletteTokens.CinemaGlassDark.overlayDivider),
    val overlayLogoPlate: Color = Color(DialbirdPaletteTokens.CinemaGlassDark.overlayLogoPlate),
    val inferredConfidence: Color = if (isDark) Color(0xFF60A5FA) else Color(0xFF24617A),
    val nationalConfidence: Color = if (isDark) Color(0xFFA78BFA) else Color(0xFF494978),
)

private fun DialbirdPaletteTokenSet.toComposePalette(): DialbirdPalette = DialbirdPalette(
    isDark = isDark,
    canvas = Color(canvas),
    drawer = Color(drawer),
    card = Color(card),
    cardFocused = Color(cardFocused),
    pillIdle = Color(pillIdle),
    pillTextIdle = Color(pillTextIdle),
    textPrimary = Color(textPrimary),
    onAccent = Color(onAccent),
    textMuted = Color(textMuted),
    textSubtle = Color(textSubtle),
    accent = Color(accent),
    accentText = Color(accentText),
    liveGreen = Color(liveGreen),
    error = Color(error),
    warning = Color(warning),
    borderSubtle = Color(borderSubtle),
    cardDivider = Color(cardDivider),
    fieldOutline = Color(fieldOutline),
    focusRing = Color(focusRing),
    overlayCard = Color(overlayCard),
    overlayCardFocused = Color(overlayCardFocused),
    overlayPillIdle = Color(overlayPillIdle),
    overlayText = Color(overlayText),
    overlayTextMuted = Color(overlayTextMuted),
    overlayBorder = Color(overlayBorder),
    overlayPanel = Color(overlayPanel),
    overlayScrim = Color(overlayScrim),
    overlayScrimStrong = Color(overlayScrimStrong),
    overlayErrorText = Color(overlayErrorText),
    overlayWarningText = Color(overlayWarningText),
    overlayDivider = Color(overlayDivider),
    overlayLogoPlate = Color(overlayLogoPlate),
)

/** Canonical Cinema Glass OLED dark palette (#000000 canvas, Arctic Teal accent). */
val CinemaGlassDarkPalette = DialbirdPaletteTokens.CinemaGlassDark.toComposePalette()

/** Canonical Cinema Glass OLED light palette (#E2E8EE glare-tamed mist canvas, Arctic Teal accent). */
val CinemaGlassLightPalette = DialbirdPaletteTokens.CinemaGlassLight.toComposePalette()

val HybridTvPlaybackCapsuleWidth = 640.dp
val HybridTvPlaybackCapsuleRadius = 22.dp

val LocalDialbirdColors = compositionLocalOf { CinemaGlassDarkPalette }

/** True inside dark video playback overlays (Mini-Guide, Recents, Track Selection, Multi-View). */
val LocalVideoOverlaySurface = compositionLocalOf { false }

/** Cached TV form-factor flag provided once by root host (avoids per-composable IPCs). */
val LocalIsTvDevice = staticCompositionLocalOf { false }

/** Cached system animator motion flag provided once by root host (avoids per-card IPCs). */
val LocalMotionEnabled = staticCompositionLocalOf { true }

/** Shared minute-resolution wall-clock ticker provided by root host so expiry/schedule states never go stale (UI-P2-01). */
val LocalMinuteClockEpoch = compositionLocalOf { System.currentTimeMillis() }

/** Whether the current window allows explicit portrait/landscape orientation toggling (UI-P1-13). */
val LocalCanForceOrientation = staticCompositionLocalOf { true }

/** Cached active Dialbird locale provided once at root DialbirdAppTheme to avoid per-cell binder IPCs (P2-PERF-11). */
val LocalDialbirdLocale = staticCompositionLocalOf<Locale?> { null }

private val DarkErrorInk = Color(0xFF1A0706)

fun dialbirdColorScheme(palette: DialbirdPalette): ColorScheme = if (palette.isDark) {
    val computedOnPrimary = if (palette.accent.luminance() > 0.177f) palette.onAccent.takeIf { contrastFor(it, palette.accent) >= 4.5f } ?: CinemaGlassDarkPalette.onAccent else palette.onAccent
    darkColorScheme(
        primary = palette.accent,
        onPrimary = computedOnPrimary,
        primaryContainer = palette.cardFocused,
        onPrimaryContainer = palette.textPrimary,
        secondary = palette.liveGreen,
        onSecondary = if (palette.liveGreen.luminance() > 0.177f) CinemaGlassDarkPalette.onAccent else Color.White,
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
        onError = if (palette.error.luminance() > 0.177f) DarkErrorInk else Color.White,
    )
} else {
    lightColorScheme(
        primary = palette.accent,
        onPrimary = palette.onAccent,
        primaryContainer = palette.cardFocused,
        onPrimaryContainer = palette.textPrimary,
        secondary = palette.liveGreen,
        onSecondary = if (palette.liveGreen.luminance() > 0.177f) CinemaGlassDarkPalette.onAccent else Color.White,
        background = palette.canvas,
        onBackground = palette.textPrimary,
        surface = palette.card,
        onSurface = palette.textPrimary,
        surfaceVariant = palette.cardFocused,
        onSurfaceVariant = palette.textMuted,
        surfaceContainerLowest = palette.card,
        surfaceContainerLow = palette.canvas,
        surfaceContainer = palette.drawer,
        surfaceContainerHigh = palette.cardFocused,
        surfaceContainerHighest = palette.pillIdle,
        surfaceTint = palette.accent,
        outline = palette.fieldOutline,
        outlineVariant = palette.cardDivider,
        error = palette.error,
        onError = if (palette.error.luminance() > 0.177f) CinemaGlassDarkPalette.onAccent else Color.White,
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
    AppThemeMode.DARK_OLED -> true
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

internal fun contrastFor(a: Color, b: Color): Float {
    val high = maxOf(a.luminance(), b.luminance())
    val low = minOf(a.luminance(), b.luminance())
    return (high + 0.05f) / (low + 0.05f)
}

@Suppress("DEPRECATION")
fun resolveDialbirdPalette(
    mode: AppThemeMode,
    systemDark: Boolean,
    nowMs: Long,
    timeZone: TimeZone,
    lightStartMin: Int = 7 * 60,
    darkStartMin: Int = 20 * 60,
): DialbirdPalette {
    val dark = resolveIsDarkTheme(mode, systemDark, nowMs, timeZone, lightStartMin, darkStartMin)
    return if (dark) CinemaGlassDarkPalette else CinemaGlassLightPalette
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
