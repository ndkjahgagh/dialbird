package com.dialbird.app.ui.theme

import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp

internal data class ControlColors(val fill: Color, val ink: Color)

/** Preserve the intended ink when readable. At least one of black and white always clears 4.5. */
internal fun readableInk(background: Color, preferred: Color): Color = when {
    contrastFor(background, preferred.compositeOver(background)) >= 4.5f -> preferred
    contrastFor(background, Color.Black) >= contrastFor(background, Color.White) -> Color.Black
    else -> Color.White
}

internal fun DialbirdPalette.videoTint(tint: Color): Color = when (tint) {
    accent, accentText -> CinemaGlassDarkPalette.accentText
    liveGreen -> CinemaGlassDarkPalette.liveGreen
    error -> overlayErrorText
    warning -> overlayWarningText
    textPrimary -> overlayText
    textMuted, textSubtle -> overlayTextMuted
    else -> tint
}

/** Composite on a known plate before drawing so the video or parent focus color cannot change contrast. */
internal fun tintedPlate(base: Color, tint: Color, amount: Float): Color =
    tint.copy(alpha = amount).compositeOver(base.copy(alpha = 1f))

internal fun metadataColors(palette: DialbirdPalette, tint: Color, onVideo: Boolean): ControlColors {
    val color = if (onVideo) palette.videoTint(tint) else tint
    val base = if (onVideo) palette.overlayLogoPlate else palette.card
    val fill = tintedPlate(base, color, if (onVideo || palette.isDark) 0.13f else 0.09f)
    val primary = if (onVideo) palette.overlayText else palette.textPrimary
    val ink = if (contrastFor(color, fill) >= 4.5f) color else lerp(color, primary, 0.45f)
    return ControlColors(fill, readableInk(fill, ink))
}

internal fun avatarColors(palette: DialbirdPalette, tint: Color): ControlColors {
    val fill = tintedPlate(palette.card, tint, 0.22f)
    val ink = if (contrastFor(tint, fill) >= 4.5f) tint else palette.textPrimary
    return ControlColors(fill, readableInk(fill, ink))
}

internal data class BadgeColors(val top: Color, val bottom: Color, val ink: Color)

internal fun badgeColors(tint: Color): BadgeColors {
    val base = tint.copy(alpha = 1f)
    val ink = readableInk(base, CinemaGlassDarkPalette.onAccent)
    fun endpoint(toward: Color, amount: Float): Color {
        val shade = lerp(base, toward, amount)
        return if (contrastFor(ink, shade) >= 4.5f) shade else base
    }
    return BadgeColors(endpoint(Color.White, 0.10f), endpoint(Color.Black, 0.14f), ink)
}

@Composable
internal fun dialbirdSliderColors(): SliderColors {
    val palette = if (LocalVideoOverlaySurface.current) CinemaGlassDarkPalette else LocalDialbirdColors.current
    return SliderDefaults.colors(
        thumbColor = palette.accent,
        activeTrackColor = palette.accent,
        inactiveTrackColor = palette.fieldOutline,
        activeTickColor = palette.onAccent,
        inactiveTickColor = readableInk(palette.fieldOutline, palette.canvas),
    )
}
