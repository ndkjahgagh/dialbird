package com.dialbird.app.ui.theme

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.LocalVectorBadge
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.rememberDialbirdLocale
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.rememberPlexSansFontFamily
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.TimeZone

// Semantic theme accessors backed by LocalDialbirdColors (Clubhouse Light / Broadcast OLED Dark).
val DialbirdObsidian: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.canvas
val DialbirdSurfaceDrawer: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.drawer
val DialbirdDrawerBlack: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.drawer
val DialbirdCardSurface: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.card
val DialbirdCardSurfaceFocused: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.cardFocused
val DialbirdPillIdle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.pillIdle
val DialbirdTextPrimary: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textPrimary
val DialbirdWhite: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textPrimary
val DialbirdInk: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.onAccent
val DialbirdTextMuted: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textMuted
val DialbirdTextSubtle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textSubtle
val DialbirdGold: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.accent
val DialbirdAccentText: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.accentText
val DialbirdLiveGreen: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.liveGreen
val DialbirdRose: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.error
val DialbirdWarning: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.warning
val DialbirdBorderSubtle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.borderSubtle
val DialbirdCardDivider: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.cardDivider
val DialbirdFieldOutline: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.fieldOutline
val ClubhouseFocus: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.focusRing

val TabularTextStyle = TextStyle(fontFeatureSettings = "tnum")

val DialbirdShapeTag = RoundedCornerShape(4.dp)
val DialbirdShapeBadge = RoundedCornerShape(6.dp)
val DialbirdShapeControl = RoundedCornerShape(8.dp)
val DialbirdShapeCardOuter = RoundedCornerShape(10.5.dp)
val DialbirdShapeCard = RoundedCornerShape(12.dp)
val DialbirdShapeDialog = RoundedCornerShape(16.dp)

@Composable
fun rememberMotionEnabled(): Boolean = LocalMotionEnabled.current

/** Share the state across a group of placeholders. Only their draw passes read the animated value. */
@Composable
internal fun rememberShimmerProgress(): State<Float>? {
    if (!rememberMotionEnabled()) return null
    val transition = rememberInfiniteTransition(label = "shimmer")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1250, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerProgress",
    )
}

/** Layout-matched subtle directional shimmer placeholder honoring RTL and reduced motion (0 per-frame shader allocs). */
@Composable
fun DialbirdShimmerBox(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 8.dp,
    progress: State<Float>? = rememberShimmerProgress(),
) {
    val palette = LocalDialbirdColors.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val base = palette.card
    val highlight = palette.cardFocused
    val borderColor = palette.cardDivider.copy(alpha = 0.65f)
    val shape = remember(cornerRadius) {
        when (cornerRadius) {
            8.dp -> DialbirdShapeControl
            12.dp -> DialbirdShapeCard
            6.dp -> DialbirdShapeBadge
            4.dp -> DialbirdShapeTag
            else -> RoundedCornerShape(cornerRadius)
        }
    }
    if (progress == null) {
        Box(
            modifier.drawWithCache {
                val sw = 1.dp.toPx()
                val half = sw / 2f
                val r = cornerRadius.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    drawRoundRect(base, cornerRadius = cr)
                    drawRoundRect(borderColor, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            },
        )
        return
    }
    Box(
        modifier
            .clip(shape)
            .drawWithCache {
                val bandWidth = (size.width * 0.55f).coerceIn(120.dp.toPx(), 280.dp.toPx())
                val bandSlope = 48.dp.toPx()
                val shimmerBrush = Brush.linearGradient(
                    colors = listOf(Color.Transparent, highlight, Color.Transparent),
                    start = Offset.Zero,
                    end = Offset(bandWidth, bandSlope),
                )
                val sw = 1.dp.toPx()
                val half = sw / 2f
                val r = cornerRadius.toPx()
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    drawRect(base)
                    val travel = size.width + bandWidth
                    val p = progress.value
                    val tx = if (isRtl) size.width - p * travel else -bandWidth + p * travel
                    translate(left = tx) {
                        drawRect(shimmerBrush, size = Size(bandWidth, size.height))
                    }
                    drawRoundRect(borderColor, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            },
    )
}

/** Brand wordmark ("Dialbird") stays explicitly Serif across all locales. */
val DialbirdWordmarkFontFamily: FontFamily = FontFamily.Serif

internal val TALL_SCRIPT_LANGS = setOf("hi", "ar")
private val defaultType = Typography()

private fun TextStyle.adaptForScript(
    fontFamily: FontFamily,
    fontWeight: FontWeight,
    lineHeightScale: Float,
    clearLetterSpacing: Boolean,
    preserveUnspecifiedLineHeight: Boolean = false,
): TextStyle {
    val nextLineHeight = when {
        preserveUnspecifiedLineHeight -> TextUnit.Unspecified
        lineHeightScale != 1f && lineHeight.isSpecified -> when {
            lineHeight.isSp -> (lineHeight.value * lineHeightScale).sp
            lineHeight.isEm -> (lineHeight.value * lineHeightScale).em
            else -> lineHeight
        }
        else -> lineHeight
    }
    val nextLetterSpacing = when {
        clearLetterSpacing -> 0.sp
        preserveUnspecifiedLineHeight -> 0.sp
        else -> letterSpacing
    }
    return copy(
        fontFamily = fontFamily,
        fontWeight = fontWeight,
        lineHeight = nextLineHeight,
        letterSpacing = nextLetterSpacing,
    )
}

fun buildDialbirdTypography(
    locale: Locale = Locale.getDefault(),
    plexSansFontFamily: FontFamily = FontFamily.SansSerif,
): Typography {
    val useSystemFont = DialbirdLocales.needsSystemFont(locale)
    val lang = locale.language.lowercase(Locale.ROOT)
    val isTallScript = lang in TALL_SCRIPT_LANGS
    val displayFont = if (useSystemFont) FontFamily.Default else FontFamily.Serif
    val uiFont = if (useSystemFont) FontFamily.Default else plexSansFontFamily
    val lineHeightScale = when {
        isTallScript -> 1.15f
        useSystemFont -> 1.06f
        else -> 1f
    }
    return Typography(
        displayLarge = defaultType.displayLarge.adaptForScript(displayFont, FontWeight.Bold, lineHeightScale, isTallScript),
        displayMedium = defaultType.displayMedium.adaptForScript(displayFont, FontWeight.Bold, lineHeightScale, isTallScript),
        displaySmall = defaultType.displaySmall.adaptForScript(displayFont, FontWeight.SemiBold, lineHeightScale, isTallScript),
        headlineLarge = defaultType.headlineLarge.adaptForScript(displayFont, FontWeight.Bold, lineHeightScale, isTallScript),
        headlineMedium = defaultType.headlineMedium.adaptForScript(displayFont, FontWeight.SemiBold, lineHeightScale, isTallScript),
        headlineSmall = defaultType.headlineSmall.adaptForScript(displayFont, FontWeight.SemiBold, lineHeightScale, isTallScript),
        titleLarge = defaultType.titleLarge.adaptForScript(uiFont, FontWeight.Bold, lineHeightScale, isTallScript),
        titleMedium = defaultType.titleMedium.adaptForScript(uiFont, FontWeight.SemiBold, lineHeightScale, isTallScript),
        titleSmall = defaultType.titleSmall.adaptForScript(uiFont, FontWeight.SemiBold, lineHeightScale, isTallScript),
        bodyLarge = defaultType.bodyLarge.adaptForScript(uiFont, FontWeight.Normal, lineHeightScale, isTallScript, preserveUnspecifiedLineHeight = true),
        bodyMedium = defaultType.bodyMedium.adaptForScript(uiFont, FontWeight.Normal, lineHeightScale, isTallScript),
        bodySmall = defaultType.bodySmall.adaptForScript(uiFont, FontWeight.Normal, lineHeightScale, isTallScript),
        labelLarge = defaultType.labelLarge.adaptForScript(uiFont, FontWeight.SemiBold, lineHeightScale, isTallScript),
        labelMedium = defaultType.labelMedium.adaptForScript(uiFont, FontWeight.Medium, lineHeightScale, isTallScript),
        labelSmall = defaultType.labelSmall.adaptForScript(uiFont, FontWeight.Medium, lineHeightScale, isTallScript),
    )
}

/** Exposes the theme's loaded Plex Sans [FontFamily] (or null when a system-font locale is active). */
internal val LocalDialbirdSansFontFamily = staticCompositionLocalOf<FontFamily?> { null }

@Composable
fun rememberActiveDialbirdLocale(): Locale = rememberDialbirdLocale()

@Composable
fun dialbirdTypographyForLocale(
    locale: Locale = rememberActiveDialbirdLocale(),
): Typography {
    val useSystemFont = DialbirdLocales.needsSystemFont(locale)
    val plexSans = if (useSystemFont) FontFamily.Default else rememberPlexSansFontFamily()
    return remember(locale.toLanguageTag(), plexSans) {
        buildDialbirdTypography(locale, plexSans)
    }
}

@Composable
fun DialbirdAppTheme(
    palette: DialbirdPalette = LocalDialbirdColors.current,
    locale: Locale = rememberActiveDialbirdLocale(),
    appearance: AppearancePreferences? = null,
    lowSmear: Boolean = false,
    content: @Composable () -> Unit,
) {
    val useSystemFont = DialbirdLocales.needsSystemFont(locale)
    val plexSans = if (useSystemFont) FontFamily.Default else rememberPlexSansFontFamily()
    val typography = remember(locale.toLanguageTag(), plexSans) {
        buildDialbirdTypography(locale, plexSans)
    }
    // UI-P0-01: Explicitly set Ltr when the selected in-app locale is LTR so Arabic/RTL OS users
    // switching Dialbird to English/Spanish/French/Hindi/Portuguese/Chinese aren't trapped in RTL.
    val effectiveLayoutDirection = if (DialbirdLocales.isRtlLocale(locale)) {
        LayoutDirection.Rtl
    } else {
        LayoutDirection.Ltr
    }
    val modern = appearance?.enabled == true
    val panel = appearance?.panelFor(palette.isDark) ?: if (palette.isDark) DisplayPanel.OLED else DisplayPanel.LED
    val colors = displayColors(palette.isDark, panel, lowSmear)
    val resolved = remember(palette, colors, modern) {
        if (modern) palette.reimagined(colors) else palette
    }
    val colorScheme = remember(resolved) { dialbirdColorScheme(resolved) }
    CompositionLocalProvider(
        LocalDialbirdColors provides resolved,
        LocalAppearance provides appearance,
        LocalReimagined provides modern,
        LocalReimaginedColors provides colors,
        LocalDialbirdLocale provides locale,
        LocalDialbirdSansFontFamily provides plexSans,
        LocalLayoutDirection provides effectiveLayoutDirection,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            content = content,
        )
    }
}

/** Unified Dialbird Switch color tokens shared across Settings, Browse, Source Setup & Parental (UI-P2-09). */
@Composable
fun dialbirdSwitchColors(): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = if (LocalDialbirdColors.current.isDark) Color(0xFF0A110E) else DialbirdInk,
    checkedTrackColor = DialbirdGold,
    checkedBorderColor = DialbirdGold,
    uncheckedThumbColor = DialbirdTextMuted,
    uncheckedTrackColor = DialbirdPillIdle,
    uncheckedBorderColor = DialbirdBorderSubtle,
)

fun parseHexColor(hex: String?, fallback: Color): Color =
    com.dialbird.app.ui.parseHexColor(hex) ?: fallback

fun resolveDisplayTimeZone(useDeviceLocal: Boolean, manualTimezoneId: String): TimeZone {
    if (useDeviceLocal || manualTimezoneId.isBlank()) {
        return TimeZone.getDefault()
    }
    return TimeZone.getTimeZone(manualTimezoneId.trim())
}

fun isConfirmKey(key: Key): Boolean =
    com.dialbird.app.ui.isConfirmKey(key)

@Composable
fun confidenceColor(confidence: String): Color = when (confidence) {
    "confirmed_xmltv" -> DialbirdLiveGreen
    "inferred_home_dma", "inferred_team_feed" -> if (LocalDialbirdColors.current.isDark) Color(0xFF60A5FA) else Color(0xFF24617A)
    "confirmed_national" -> if (LocalDialbirdColors.current.isDark) Color(0xFFA78BFA) else Color(0xFF494978)
    "verified_event", "team_in_arena", "live_event" -> DialbirdAccentText
    else -> DialbirdTextMuted
}

fun formatEpochMsInZone(
    epochMs: Long,
    timeZone: TimeZone,
    use24Hour: Boolean = false,
    locale: Locale = Locale.getDefault(),
): String {
    if (epochMs <= 0L) return ""
    return LocaleFormatters.formatTimeWithZone(
        epochMillis = epochMs,
        zoneId = timeZone.toZoneId(),
        use24Hour = use24Hour,
        locale = locale,
    )
}

fun formatEpochClock(
    epochSec: Long,
    timeZone: TimeZone,
    use24Hour: Boolean,
    locale: Locale = Locale.getDefault(),
): String {
    if (epochSec <= 0L) return ""
    return LocaleFormatters.formatTimeFromSeconds(
        epochSec = epochSec,
        zoneId = timeZone.toZoneId(),
        use24Hour = use24Hour,
        locale = locale,
    )
}

@Composable
fun rememberEpgNowBucketSecState(summaryEpochSec: Long = 0L): State<Long> {
    // A new now/next pair must be read against the same or a newer clock than the query.
    val nowSecState = remember(summaryEpochSec) { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    PlatformRepeatWhileStarted(summaryEpochSec) {
        nowSecState.longValue = System.currentTimeMillis() / 1000L
        while (true) {
            delay(30_000L)
            nowSecState.longValue = System.currentTimeMillis() / 1000L
        }
    }
    return nowSecState
}

@Composable
fun rememberEpgNowBucketSec(summaryEpochSec: Long = 0L): Long =
    rememberEpgNowBucketSecState(summaryEpochSec).value

private val ChannelLogoPlateColor = Color(0xFF161F1C)

internal fun resolveChannelLogoPlateColor(
    colors: DialbirdPalette,
    onVideoOverlay: Boolean,
): Color = if (onVideoOverlay) {
    ChannelLogoPlateColor
} else {
    colors.pillIdle
}

@Composable
fun ChannelBadgeOrLogo(
    channel: ChannelEntity,
    size: Dp = 44.dp,
) {
    val code = channel.callSign.ifBlank { channel.network.ifBlank { channel.bucket } }.ifBlank { "TV" }
    val logoUrl = channel.logoUrl.trim()
    val colors = LocalDialbirdColors.current
    val plate = resolveChannelLogoPlateColor(colors, LocalVideoOverlaySurface.current)
    if (logoUrl.isEmpty()) {
        LocalVectorBadge(code = code, size = size)
        return
    }
    val platformCtx = LocalPlatformContext.current
    val artworkHost = rememberPlatformArtworkHost()
    val req = remember(platformCtx, logoUrl) {
        ImageRequest.Builder(platformCtx)
            .data(logoUrl)
            .size(128, 128)
            .crossfade(false)
            .build()
    }
    var loaded by remember(logoUrl) { mutableStateOf(false) }
    val painter = rememberAsyncImagePainter(
        model = req,
        imageLoader = artworkHost.defaultImageLoader(),
        contentScale = ContentScale.Fit,
        onState = { state -> loaded = state is AsyncImagePainter.State.Success },
    )
    Box(
        modifier = Modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        if (!loaded) {
            LocalVectorBadge(code = code, size = size)
        }
        Box(
            modifier = if (loaded) {
                Modifier
                    .fillMaxSize()
                    .clip(DialbirdShapeControl)
                    .background(plate)
                    .border(1.dp, DialbirdCardDivider, DialbirdShapeControl)
            } else {
                Modifier.fillMaxSize()
            },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(4.dp),
            )
        }
    }
}
