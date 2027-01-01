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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import kotlinx.coroutines.CompletableDeferred
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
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
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.LocalVectorBadge
import com.dialbird.app.ui.configureVodPosterBitmapPolicy
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.rememberDialbirdLocale
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.rememberPlexSansFontFamily
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.TimeZone

// Semantic theme accessors backed by LocalDialbirdColors (Cinema Glass Dark / Cinema Glass Light).
// Legacy aliases (DialbirdWhite -> textPrimary, DialbirdGold -> accent, ClubhouseFocus -> focusRing,
// DialbirdRose -> error, DialbirdInk -> onAccent) remain available for incremental Wave 2 migration.
val DialbirdObsidian: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.canvas
val DialbirdDrawerBlack: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.drawer
val DialbirdCardSurface: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.card
val DialbirdCardSurfaceFocused: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.cardFocused
val DialbirdPillIdle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.pillIdle
val DialbirdWhite: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textPrimary
val DialbirdInk: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.onAccent
val DialbirdTextMuted: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textMuted
val DialbirdTextSubtle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textSubtle
val DialbirdGold: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.accent
val DialbirdAccentText: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.accentText
val DialbirdLiveGreen: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.liveGreen
val DialbirdRose: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.error
val DialbirdBorderSubtle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.borderSubtle
val DialbirdCardDivider: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.cardDivider
val ClubhouseFocus: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.focusRing

val TabularTextStyle = TextStyle(fontFeatureSettings = "tnum")

val DialbirdShapeTag = RoundedCornerShape(CinemaTokens.RadiusTag)
val DialbirdShapeBadge = RoundedCornerShape(CinemaTokens.RadiusBadge)
val DialbirdShapeGuideCell = RoundedCornerShape(CinemaTokens.RadiusGuideCell)
val DialbirdShapeControl = RoundedCornerShape(CinemaTokens.RadiusControl)
val DialbirdShapeCard = RoundedCornerShape(CinemaTokens.RadiusCard)
val DialbirdShapeDialog = RoundedCornerShape(CinemaTokens.RadiusDialog)

@Composable
fun rememberMotionEnabled(): Boolean = LocalMotionEnabled.current

/** Optional shared shimmer phase scoped to a loading group via [ProvideSharedShimmerPhase]. */
val LocalShimmerProgress = compositionLocalOf<State<Float>?> { null }

/** Share one infinite shimmer animation phase across a group of placeholders. Returns null under reduced motion. */
@Composable
fun rememberShimmerProgress(): State<Float>? {
    if (!rememberMotionEnabled() || !LocalWindowInfo.current.isWindowFocused) return null
    val transition = rememberInfiniteTransition(label = "shimmer")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = CinemaTokens.SHIMMER_CYCLE_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerProgress",
    )
}

/** Provides a single shared shimmer animation phase to all descendant [DialbirdShimmerBox] placeholders. */
@Composable
fun ProvideSharedShimmerPhase(content: @Composable () -> Unit) {
    val progress = rememberShimmerProgress()
    CompositionLocalProvider(LocalShimmerProgress provides progress, content = content)
}

/** Layout-matched subtle directional shimmer placeholder honoring RTL and reduced motion (0 per-frame shader allocs). */
@Composable
fun DialbirdShimmerBox(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = CinemaTokens.RadiusGuideCell,
    progress: State<Float>? = LocalShimmerProgress.current ?: rememberShimmerProgress(),
) {
    val palette = LocalDialbirdColors.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val base = palette.card
    val highlight = palette.cardFocused
    val borderColor = palette.cardDivider.copy(alpha = 0.65f)
    val shape = remember(cornerRadius) {
        when (cornerRadius) {
            CinemaTokens.RadiusGuideCell -> DialbirdShapeGuideCell
            CinemaTokens.RadiusControl -> DialbirdShapeControl
            CinemaTokens.RadiusCard -> DialbirdShapeCard
            CinemaTokens.RadiusBadge -> DialbirdShapeBadge
            CinemaTokens.RadiusTag -> DialbirdShapeTag
            else -> RoundedCornerShape(cornerRadius)
        }
    }
    if (progress == null) {
        Box(
            modifier.drawWithCache {
                val sw = CinemaTokens.BorderWidthHairline.toPx()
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
                val bandSlope = if (isRtl) -48.dp.toPx() else 48.dp.toPx()
                val shimmerBrush = Brush.linearGradient(
                    colors = listOf(Color.Transparent, highlight, Color.Transparent),
                    start = Offset.Zero,
                    end = Offset(bandWidth, bandSlope),
                )
                val sw = CinemaTokens.BorderWidthHairline.toPx()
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

/** Shared display font family: IBM Plex Sans with system-script fallbacks for Arabic, Hindi, and CJK. */
@Composable
fun rememberDialbirdDisplayFontFamily(
    locale: Locale = rememberActiveDialbirdLocale(),
): FontFamily = if (DialbirdLocales.needsSystemFont(locale)) {
    FontFamily.Default
} else {
    LocalDialbirdSansFontFamily.current ?: rememberPlexSansFontFamily()
}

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
    val displayFont = if (useSystemFont) FontFamily.Default else plexSansFontFamily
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
        bodyLarge = defaultType.bodyLarge.adaptForScript(
            uiFont, FontWeight.Normal, lineHeightScale, isTallScript,
            preserveUnspecifiedLineHeight = !isTallScript,
        ),
        bodyMedium = defaultType.bodyMedium.adaptForScript(uiFont, FontWeight.Normal, lineHeightScale, isTallScript),
        bodySmall = defaultType.bodySmall.adaptForScript(uiFont, FontWeight.Normal, lineHeightScale, isTallScript),
        labelLarge = defaultType.labelLarge.adaptForScript(uiFont, FontWeight.SemiBold, lineHeightScale, isTallScript),
        labelMedium = defaultType.labelMedium.adaptForScript(uiFont, FontWeight.Medium, lineHeightScale, isTallScript),
        labelSmall = defaultType.labelSmall.adaptForScript(uiFont, FontWeight.Medium, lineHeightScale, isTallScript),
    )
}

/** Exposes the theme's loaded Plex Sans [FontFamily] (or null when a system-font locale is active). */
internal val LocalDialbirdSansFontFamily = staticCompositionLocalOf<FontFamily?> { null }
val LocalTopNavigation = compositionLocalOf<FocusRequester?> { null }

@Composable
fun rememberActiveDialbirdLocale(): Locale = rememberDialbirdLocale()

@Composable
fun DialbirdAppTheme(
    palette: DialbirdPalette = LocalDialbirdColors.current,
    locale: Locale = rememberActiveDialbirdLocale(),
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
    val colorScheme = remember(palette) { dialbirdColorScheme(palette) }
    CompositionLocalProvider(
        LocalDialbirdColors provides palette,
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
    checkedThumbColor = DialbirdInk,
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
fun confidenceColor(confidence: String): Color {
    val colors = if (LocalVideoOverlaySurface.current) CinemaGlassDarkPalette else LocalDialbirdColors.current
    return when (confidence) {
        "confirmed_xmltv" -> colors.liveGreen
        "inferred_home_dma", "inferred_team_feed" -> colors.inferredConfidence
        "confirmed_national" -> colors.nationalConfidence
        "verified_event", "team_in_arena", "live_event" -> colors.accentText
        else -> colors.textMuted
    }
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

internal fun resolveChannelLogoPlateColor(
    colors: DialbirdPalette,
    onVideoOverlay: Boolean,
): Color = if (onVideoOverlay) {
    colors.overlayLogoPlate
} else {
    colors.pillIdle
}

/** Live Dispatcharr: Reports runtime channel logo HTTP/decode failures separate from missing upstream logo URLs. */
val LocalChannelLogoLoadFailureReporter =
    staticCompositionLocalOf<((channelId: String, sourceId: String) -> Unit)?> { null }

internal fun shouldReportChannelLogoLoadFailure(logoUrl: String, isErrorState: Boolean): Boolean =
    isErrorState && logoUrl.trim().isNotEmpty()

@Composable
fun ChannelBadgeOrLogo(
    channel: ChannelEntity,
    size: Dp = 44.dp,
    logoBackingOverride: Color? = null,
    prioritize: Boolean = false,
    onLogoLoadFailed: ((channelId: String, sourceId: String) -> Unit)? = LocalChannelLogoLoadFailureReporter.current,
) {
    // A group often covers a whole lineup. Prefer the station's own initials for missing artwork.
    val code = channel.callSign.ifBlank { channel.network }.ifBlank { channel.title }
        .ifBlank { channel.bucket }.ifBlank { "TV" }
    val logoUrl = channel.logoUrl.trim()
    val colors = LocalDialbirdColors.current
    val onVideo = LocalVideoOverlaySurface.current
    val plate = resolveChannelLogoPlateColor(colors, onVideo)
    val border = if (onVideo) colors.overlayBorder else colors.cardDivider
    // Keep the normal plate around an inset, neutral backing for white and dark logo ink.
    val backing = logoBackingOverride ?: if (!colors.isDark && !onVideo) colors.fieldOutline else plate
    if (logoUrl.isEmpty()) {
        LocalVectorBadge(code = code, size = size)
        return
    }
    val platformCtx = LocalPlatformContext.current
    val loader = rememberPlatformArtworkHost().defaultImageLoader()
    val pixels = with(LocalDensity.current) { (size - 8.dp).roundToPx().coerceIn(1, 1080) }
    val req = remember(platformCtx, logoUrl, pixels) {
        ImageRequest.Builder(platformCtx)
            .data(logoUrl)
            .size(pixels, pixels)
            .configureVodPosterBitmapPolicy()
            .placeholderMemoryCacheKey(logoUrl)
            .crossfade(false)
            .build()
    }
    // Rebind the painter too. A callback for an old URL must never mark a recycled row as failed.
    key(req, loader, channel.channelId, channel.sourceId) {
        val complete = remember { CompletableDeferred<Unit>() }
        var admitted by remember { mutableStateOf<Boolean?>(null) }
        // A cursor change can promote a waiting request without restarting an active image.
        val priority = admitted ?: prioritize
        LaunchedEffect(priority) {
            LogoLoadGate.shared.run(priority) {
                admitted = priority
                complete.await()
            }
        }
        if (admitted == null) {
            LocalVectorBadge(code = code, size = size)
        } else {
            var loaded by remember(req, loader) {
                mutableStateOf(loader.memoryCache?.get(MemoryCache.Key(logoUrl)) != null)
            }
            var reportedFailure by remember(req, channel.channelId, channel.sourceId) { mutableStateOf(false) }
            val latestOnLogoLoadFailed by rememberUpdatedState(onLogoLoadFailed)
            val painter = rememberAsyncImagePainter(
                model = req,
                imageLoader = loader,
                contentScale = ContentScale.Fit,
                onState = { state ->
                    if (state is AsyncImagePainter.State.Success || state is AsyncImagePainter.State.Error) complete.complete(Unit)
                    loaded = state is AsyncImagePainter.State.Success ||
                        (state is AsyncImagePainter.State.Loading && state.painter != null)
                    if (!reportedFailure && shouldReportChannelLogoLoadFailure(logoUrl, state is AsyncImagePainter.State.Error)) {
                        reportedFailure = true
                        latestOnLogoLoadFailed?.invoke(channel.channelId, channel.sourceId)
                    }
                },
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
                            .border(1.dp, border, DialbirdShapeControl)
                    } else {
                        Modifier.fillMaxSize()
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painter,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().padding(4.dp)
                            .then(if (loaded) Modifier.clip(DialbirdShapeBadge).background(backing) else Modifier),
                    )
                }
            }
        }
    }
}
