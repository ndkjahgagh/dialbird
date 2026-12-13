package com.dialbird.app.ui.theme

import androidx.compose.foundation.LocalIndication
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.i18n.titleRes
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.staticCompositionLocalOf
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdCheckGlyph
import com.dialbird.app.ui.DialbirdChevronGlyph
import com.dialbird.app.ui.DialbirdSyncStatusGlyph
import com.dialbird.app.ui.dialbirdSecondaryClick
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.dialbird.app.ui.AdaptiveDialog
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.i18n.PlatformI18n
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.ui.LocalCastUiSlot
import com.dialbird.app.ui.LocalShowCastPicker
import com.dialbird.app.ui.LocalVectorBadge
import com.dialbird.app.ui.DialbirdFavoriteStarGlyph
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdIsLongPress
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKeyPress
import com.dialbird.app.ui.isInfoKey
import com.dialbird.app.ui.isMenuKey
import com.dialbird.app.ui.rememberDialbirdLocale
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.rememberPlexSansFontFamily
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

// Semantic theme accessors backed by LocalDialbirdColors (Clubhouse Light / Broadcast OLED Dark).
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

private val TALL_SCRIPT_LANGS = setOf("hi", "ar")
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

private data class ZoneClockFormatterKey(
    val pattern: String,
    val localeTag: String,
    val zoneId: String,
)

private const val MAX_CLOCK_CACHE_ENTRIES = 64
private val zoneClockFormatters = ConcurrentHashMap<ZoneClockFormatterKey, DateTimeFormatter>()

private fun clockWithZoneText(
    epochMs: Long,
    timeZone: TimeZone,
    use24Hour: Boolean,
    locale: Locale,
): String {
    val skeleton = if (use24Hour) "Hmz" else "hmz"
    val fallbackPattern = if (use24Hour) "HH:mm z" else "h:mm a z"
    val latnLocale = LocaleFormatters.westernDigitLocale(locale)
    val zoneId: ZoneId = timeZone.toZoneId()
    val key = ZoneClockFormatterKey(skeleton, latnLocale.toLanguageTag(), zoneId.id)
    val formatter = zoneClockFormatters[key] ?: run {
        if (zoneClockFormatters.size >= MAX_CLOCK_CACHE_ENTRIES) {
            zoneClockFormatters.clear()
        }
        val bestPattern = PlatformI18n.bestDateTimePattern(
            languageTag = latnLocale.toLanguageTag(),
            skeleton = skeleton,
            fallbackPattern = fallbackPattern,
        )
        val built = runCatching {
            DateTimeFormatter.ofPattern(bestPattern, latnLocale)
                .withDecimalStyle(DecimalStyle.STANDARD)
                .withZone(zoneId)
        }.getOrElse {
            DateTimeFormatter.ofPattern(fallbackPattern, latnLocale)
                .withDecimalStyle(DecimalStyle.STANDARD)
                .withZone(zoneId)
        }
        zoneClockFormatters[key] = built
        built
    }
    return formatter.format(Instant.ofEpochMilli(epochMs))
}

fun formatEpochMsInZone(
    epochMs: Long,
    timeZone: TimeZone,
    use24Hour: Boolean = false,
    locale: Locale = Locale.getDefault(),
): String {
    if (epochMs <= 0L) return ""
    return clockWithZoneText(epochMs, timeZone, use24Hour, locale)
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
    LaunchedEffect(summaryEpochSec) {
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
    val painter = rememberAsyncImagePainter(
        model = req,
        imageLoader = artworkHost.defaultImageLoader(),
        contentScale = ContentScale.Fit,
    )
    val painterState by painter.state.collectAsState()
    if (painterState is AsyncImagePainter.State.Success) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(DialbirdShapeControl)
                .background(plate)
                .border(1.dp, DialbirdCardDivider, DialbirdShapeControl),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(4.dp),
            )
        }
    } else {
        LocalVectorBadge(code = code, size = size)
    }
}

@Composable
private fun SyncStatusSubtitle(
    syncStatusTextFlow: StateFlow<String>,
    isSyncing: Boolean,
    hasError: Boolean,
    hasEnabledSources: Boolean,
    hasLoadedCatalog: Boolean,
    compactLandscape: Boolean,
    onOpenSources: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val statusColor = when {
        isSyncing -> DialbirdAccentText
        hasError -> DialbirdRose
        hasEnabledSources -> DialbirdLiveGreen
        else -> DialbirdTextSubtle
    }
    val syncStatusText by syncStatusTextFlow.collectAsStateMultiplatform()
    val statusLabel = syncStatusText.ifBlank {
        stringResource(
            if (hasLoadedCatalog) Res.string.common_no_sources_configured
            else Res.string.guide_loading_channels_title,
        )
    }
    val statusStateDesc = when {
        isSyncing -> stringResource(Res.string.a11y_sync_status_syncing, statusLabel)
        hasError -> stringResource(Res.string.a11y_sync_status_error, statusLabel)
        hasEnabledSources -> stringResource(Res.string.a11y_sync_status_ready, statusLabel)
        else -> statusLabel
    }
    val canTapError = hasError && !isSyncing && onOpenSources != null
    val clickModifier = if (canTapError) {
        modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onOpenSources!!)
            .padding(horizontal = 4.dp, vertical = 2.dp)
    } else {
        modifier
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compactLandscape) 4.dp else 6.dp),
        modifier = clickModifier.semantics(mergeDescendants = true) {
            liveRegion = LiveRegionMode.Polite
            contentDescription = statusStateDesc
        },
    ) {
        DialbirdSyncStatusGlyph(
            isSyncing = isSyncing,
            hasError = hasError,
            hasEnabledSources = hasEnabledSources,
            tint = statusColor,
            size = 9.dp,
        )
        Text(
            text = statusLabel,
            color = if (hasError && !isSyncing) DialbirdRose else DialbirdTextMuted,
            fontSize = if (compactLandscape) 11.sp else 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun DialbirdTopUtilityRow(
    state: MainUiState,
    syncStatusTextFlow: StateFlow<String> = MutableStateFlow(""),
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
    compactLandscape: Boolean = false,
    showMenuButton: Boolean = false,
    onToggleMenu: () -> Unit = {},
    onRefresh: () -> Unit,
    refreshFocusRequester: FocusRequester? = null,
    onOpenProfilePicker: (() -> Unit)? = null,
    onOpenSources: (() -> Unit)? = null,
) {
    val enabledSources = state.sources.count { it.enabled }
    val error = state.sources.any { it.enabled && it.lastSyncError.isNotBlank() }
    val activeLocale = rememberActiveDialbirdLocale()
    val sectionTitleFont = if (DialbirdLocales.needsSystemFont(activeLocale)) FontFamily.Default else FontFamily.Serif
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = if (compactLandscape) 40.dp else 48.dp),
        horizontalArrangement = Arrangement.spacedBy(if (isPhoneCompact || compactLandscape) 8.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showMenuButton) DialbirdActionPill(stringResource(Res.string.common_menu), maxLines = 1, onClick = onToggleMenu)
        if (compactLandscape) {
            // UI-P1-02: Slim single-line utility bar in short landscape windows keeping title, status, Sync, and Cast.
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(state.activeSection.titleRes()),
                    fontFamily = sectionTitleFont,
                    color = DialbirdWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                SyncStatusSubtitle(
                    syncStatusTextFlow = syncStatusTextFlow,
                    isSyncing = state.isSyncing,
                    hasError = error,
                    hasEnabledSources = enabledSources > 0,
                    hasLoadedCatalog = state.hasLoadedCatalog,
                    compactLandscape = true,
                    onOpenSources = onOpenSources,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        } else {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(state.activeSection.titleRes()),
                    fontFamily = sectionTitleFont,
                    color = DialbirdWhite,
                    fontSize = if (isPhoneCompact) 21.sp else 23.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                SyncStatusSubtitle(
                    syncStatusTextFlow = syncStatusTextFlow,
                    isSyncing = state.isSyncing,
                    hasError = error,
                    hasEnabledSources = enabledSources > 0,
                    hasLoadedCatalog = state.hasLoadedCatalog,
                    compactLandscape = false,
                    onOpenSources = onOpenSources,
                )
            }
        }
        if (enabledSources > 0 && state.activeSection != NavSection.SETTINGS && state.activeSection != NavSection.SPORTS) {
            DialbirdActionPill(
                label = when {
                    state.isSyncing -> stringResource(Res.string.common_syncing)
                    isPhoneCompact || compactLandscape -> stringResource(Res.string.common_sync)
                    else -> stringResource(Res.string.common_sync_now)
                },
                maxLines = 1,
                enabled = !state.isSyncing,
                focusRequester = refreshFocusRequester,
                onClick = onRefresh,
            )
        }
        val showCastPicker = LocalShowCastPicker.current
        val castUiSlot = LocalCastUiSlot.current
        if (!state.isTvDevice && state.cast.isSupported && showCastPicker != null && castUiSlot != null) {
            castUiSlot.ToolbarBadge(
                castState = state.cast,
                onClick = showCastPicker,
                modifier = Modifier,
            )
        }
        if (onOpenProfilePicker != null && state.profiles.size > 1) {
            DialbirdActionPill(
                label = if (state.activeProfile.isKidsProfile) {
                    "${state.activeProfile.name} · ${stringResource(Res.string.profiles_kids_badge)}"
                } else {
                    state.activeProfile.name
                },
                selected = state.activeProfile.isKidsProfile,
                accentTint = if (state.activeProfile.isKidsProfile) DialbirdLiveGreen else DialbirdGold,
                maxLines = 1,
                onClick = onOpenProfilePicker,
            )
        }
        if (!compactLandscape && (!isPhoneCompact || !state.useDeviceLocalTimezone)) {
            HeaderClock(activeTimeZone, state.use24HourTime)
        }
    }
}

@Composable
private fun HeaderClock(timeZone: TimeZone, use24Hour: Boolean) {
    val activeLocale = rememberActiveDialbirdLocale()
    val now = LocalMinuteClockEpoch.current
    val palette = LocalDialbirdColors.current
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(palette.card)
            .border(1.dp, palette.cardDivider, CircleShape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            formatEpochMsInZone(now, timeZone, use24Hour, activeLocale),
            color = DialbirdTextMuted,
            style = TabularTextStyle,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

// Keep the full 48dp input target outside while clipping the visual pill and press ripple cleanly inside.
private fun Modifier.controlSurface(
    fill: Color,
    outline: Color,
    focused: Boolean,
    innerGapColor: Color? = null,
): Modifier = drawWithCache {
    val sw = if (focused) 2.5.dp.toPx() else 1.dp.toPx()
    val stroke = Stroke(width = sw)
    val half = sw / 2f
    val origin = Offset(half, half)
    val bounds = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
    val baseRadiusPx = 8.dp.toPx()
    val radius = CornerRadius((baseRadiusPx - half).coerceAtLeast(0f))
    val gapStrokeWidth = 1.dp.toPx()
    val gapInset = sw + gapStrokeWidth / 2f
    val gapOrigin = Offset(gapInset, gapInset)
    val gapBounds = Size(
        (size.width - gapInset * 2f).coerceAtLeast(0f),
        (size.height - gapInset * 2f).coerceAtLeast(0f),
    )
    val gapRadius = CornerRadius((baseRadiusPx - gapInset).coerceAtLeast(0f))
    val gapStroke = Stroke(width = gapStrokeWidth)
    onDrawBehind {
        drawRoundRect(fill, origin, bounds, radius)
        if (innerGapColor != null && focused) {
            drawRoundRect(innerGapColor, gapOrigin, gapBounds, gapRadius, style = gapStroke)
        }
        drawRoundRect(outline, origin, bounds, radius, style = stroke)
    }
}

@Composable
fun DialbirdActionPill(
    label: String,
    selected: Boolean = false,
    accentTint: Color? = null,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onPillFocusChanged: ((Boolean) -> Unit)? = null,
    enabled: Boolean = true,
    selectable: Boolean = false,
    role: Role? = null,
    maxLines: Int = 2,
    contentDescription: String? = null,
    leadingIcon: (@Composable (Color) -> Unit)? = null,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val onDarkVideo = LocalVideoOverlaySurface.current
    val effectivePalette = if (onDarkVideo && !palette.isDark) BroadcastOledDarkPalette else palette
    val resolvedAccentTint = if (onDarkVideo && !palette.isDark && accentTint != null) {
        when (accentTint) {
            palette.accent -> effectivePalette.accent
            palette.accentText -> effectivePalette.accentText
            palette.liveGreen -> effectivePalette.liveGreen
            palette.error -> effectivePalette.error
            palette.warning -> effectivePalette.warning
            else -> accentTint
        }
    } else {
        accentTint
    }
    val accent = resolvedAccentTint ?: effectivePalette.accent
    val hasSemanticTint = resolvedAccentTint != null && resolvedAccentTint != effectivePalette.accent
    val bg = when {
        !enabled -> if (onDarkVideo) effectivePalette.overlayPillIdle.copy(alpha = 0.55f) else palette.pillIdle.copy(alpha = 0.72f)
        selected -> accent
        hasSemanticTint -> accent.copy(
            alpha = when {
                isFocused && onDarkVideo -> 0.26f
                isFocused -> 0.22f
                onDarkVideo -> 0.18f
                else -> 0.12f
            },
        )
        isFocused -> if (onDarkVideo) effectivePalette.overlayCardFocused else palette.cardFocused
        else -> if (onDarkVideo) effectivePalette.overlayPillIdle else palette.pillIdle
    }
    val borderColor = when {
        !enabled -> if (onDarkVideo) effectivePalette.overlayBorder.copy(alpha = 0.6f) else palette.cardDivider.copy(alpha = 0.75f)
        isFocused -> effectivePalette.focusRing
        selected -> accent.copy(alpha = 0.9f)
        hasSemanticTint -> accent.copy(alpha = 0.72f)
        else -> if (onDarkVideo) effectivePalette.overlayBorder else palette.borderSubtle
    }
    val selectedFg = if (accent.luminance() > 0.177f) Color(0xFF0A110E) else effectivePalette.onAccent
    val textColor = when {
        !enabled -> if (onDarkVideo) effectivePalette.overlayTextMuted.copy(alpha = 0.72f) else palette.textSubtle
        selected -> selectedFg
        hasSemanticTint -> accent
        isFocused -> if (onDarkVideo) effectivePalette.overlayText else palette.textPrimary
        else -> if (onDarkVideo) effectivePalette.overlayText else palette.pillTextIdle
    }
    val innerGapColor = if (enabled && selected && isFocused) {
        if (onDarkVideo) effectivePalette.overlayCard else palette.canvas
    } else null
    val baseMod = if (focusRequester != null) modifier.focusRequester(focusRequester) else modifier
    val resolvedRole = role ?: if (selectable) Role.RadioButton else Role.Button
    val interactionSource = remember { MutableInteractionSource() }
    val interactionMod = if (selectable) {
        Modifier.selectable(
            selected = selected,
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            role = resolvedRole,
            onClick = onClick,
        )
    } else {
        Modifier.clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            role = resolvedRole,
            onClick = onClick,
        )
    }
    val contentDescMod = if (contentDescription != null) {
        Modifier.clearAndSetSemantics { this.contentDescription = contentDescription }
    } else {
        Modifier
    }
    Box(
        modifier = baseMod
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .onFocusChanged {
                isFocused = it.hasFocus
                onPillFocusChanged?.invoke(it.hasFocus)
            }
            .then(interactionMod)
            .padding(vertical = 3.dp)
            .clip(DialbirdShapeControl)
            .controlSurface(bg, borderColor, isFocused, innerGapColor)
            .indication(interactionSource, LocalIndication.current)
            .padding(horizontal = 14.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = contentDescMod,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectable && selected) {
                DialbirdCheckGlyph(tint = textColor, size = 12.dp)
            }
            if (leadingIcon != null) {
                leadingIcon(textColor)
            }
            if (label.isNotEmpty()) {
                Text(
                    text = label,
                    color = textColor,
                    fontSize = 13.sp,
                    fontWeight = if (isFocused || selected) FontWeight.Bold else FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun DialbirdMetadataTag(text: String, tint: Color = DialbirdTextMuted) {
    val isTv = LocalIsTvDevice.current
    val isDark = LocalDialbirdColors.current.isDark || LocalVideoOverlaySurface.current
    val fillAlpha = if (isDark) 0.13f else 0.09f
    Box(
        modifier = Modifier
            .drawWithCache {
                val sw = 1.dp.toPx()
                val half = sw / 2f
                val r = 4.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                val fill = tint.copy(alpha = fillAlpha)
                val outline = tint.copy(alpha = 0.45f)
                onDrawBehind {
                    drawRoundRect(fill, cornerRadius = cr)
                    drawRoundRect(outline, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            color = tint,
            fontSize = if (isTv) 12.sp else 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.25.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private class CardKeyHoldState {
    var okDownArmed: Boolean = false
    var longPressConsumed: Boolean = false
    var menuKeyArmed: Boolean = false
    var longPressJob: Job? = null

    fun reset() {
        longPressJob?.cancel()
        longPressJob = null
        okDownArmed = false
        longPressConsumed = false
        menuKeyArmed = false
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DialbirdDoubleRingCard(
    modifier: Modifier = Modifier,
    onFocused: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    onClick: () -> Unit,
    content: @Composable (focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var hasEverFocused by remember { mutableStateOf(false) }
    val keyHold = remember { CardKeyHoldState() }
    val scope = rememberCoroutineScope()
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current

    DisposableEffect(Unit) {
        onDispose { keyHold.reset() }
    }

    val palette = LocalDialbirdColors.current
    val onDarkVideo = LocalVideoOverlaySurface.current
    val motionEnabled = rememberMotionEnabled()
    val isTv = LocalIsTvDevice.current
    val scaleAnim = remember(hasEverFocused) { if (hasEverFocused) Animatable(1f) else null }
    if (scaleAnim != null) {
        val targetScale = if (focused && motionEnabled && !onDarkVideo) (if (isTv) 1.03f else 1.015f) else 1f
        LaunchedEffect(targetScale) {
            if (scaleAnim.value != targetScale) {
                scaleAnim.animateTo(targetScale, tween(durationMillis = 120, easing = FastOutSlowInEasing))
            }
        }
    }
    val effectivePalette = if (onDarkVideo && !palette.isDark) BroadcastOledDarkPalette else palette
    val cardBg = if (onDarkVideo) {
        if (focused) effectivePalette.overlayCardFocused else effectivePalette.overlayCard
    } else {
        if (focused) palette.cardFocused else palette.card
    }
    val innerBorder = if (isTv) {
        Color.Transparent
    } else if (onDarkVideo) {
        if (focused) effectivePalette.overlayText.copy(alpha = 0.28f) else effectivePalette.overlayBorder
    } else {
        if (focused) palette.accentText.copy(alpha = 0.50f) else palette.cardDivider
    }

    val channelOptionsLabel = if (onLongClick != null) {
        longClickLabel ?: stringResource(Res.string.guide_channel_options)
    } else null

    // Keep the modifier chain structurally invariant across focus transitions so Compose never
    // detaches the active FocusTargetNode (which would drop TV D-pad focus back to the top tab bar).
    Box(
        modifier = modifier
            .graphicsLayer {
                val s = scaleAnim?.value ?: 1f
                scaleX = s
                scaleY = s
            }
            .then(
                if (onLongClick != null && channelOptionsLabel != null) {
                    Modifier.semantics {
                        customActions = listOf(
                            CustomAccessibilityAction(channelOptionsLabel) {
                                currentOnLongClick?.invoke()
                                true
                            },
                        )
                    }
                } else {
                    Modifier
                }
            )
            .drawWithCache {
                val outerSw = if (isTv) 2.5.dp.toPx() else 2.dp.toPx()
                val outerHalf = outerSw / 2f
                val outerR = 10.5.dp.toPx()
                val outerCr = CornerRadius((outerR - outerHalf).coerceAtLeast(0f))
                val outerSize = Size((size.width - outerSw).coerceAtLeast(0f), (size.height - outerSw).coerceAtLeast(0f))
                val outerStroke = Stroke(width = outerSw)
                val ringColor = effectivePalette.focusRing
                onDrawBehind {
                    if (focused) {
                        drawRoundRect(ringColor, Offset(outerHalf, outerHalf), outerSize, outerCr, style = outerStroke)
                    }
                }
            }
            .padding(2.5.dp)
            .drawWithCache {
                val sw = 1.dp.toPx()
                val half = sw / 2f
                val r = 8.dp.toPx()
                val cr = CornerRadius(r, r)
                val insetCr = CornerRadius((r - half).coerceAtLeast(0f))
                val insetSize = Size((size.width - sw).coerceAtLeast(0f), (size.height - sw).coerceAtLeast(0f))
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    drawRoundRect(cardBg, cornerRadius = cr)
                    drawRoundRect(innerBorder, Offset(half, half), insetSize, insetCr, style = stroke)
                }
            }
            .clip(DialbirdShapeControl)
            .onFocusChanged {
                focused = it.hasFocus
                if (it.hasFocus) {
                    if (!hasEverFocused) hasEverFocused = true
                    onFocused()
                } else {
                    keyHold.reset()
                }
            }
            .onPreviewKeyEvent { ev ->
                if (currentOnLongClick != null && (ev.isMenuKey() || ev.isInfoKey())) {
                    val repeatCount = ev.dialbirdRepeatCount
                    return@onPreviewKeyEvent when (ev.type) {
                        KeyEventType.KeyDown -> {
                            if (repeatCount == 0) keyHold.menuKeyArmed = true
                            true
                        }
                        KeyEventType.KeyUp -> {
                            val fire = keyHold.menuKeyArmed && !ev.dialbirdIsCanceled
                            keyHold.menuKeyArmed = false
                            if (fire) currentOnLongClick?.invoke()
                            true
                        }
                        else -> false
                    }
                }
                if (!ev.isConfirmKeyPress()) return@onPreviewKeyEvent false
                val repeatCount = ev.dialbirdRepeatCount
                when (ev.type) {
                    KeyEventType.KeyDown -> {
                        if (repeatCount == 0) {
                            keyHold.okDownArmed = true
                            keyHold.longPressConsumed = false
                            keyHold.longPressJob?.cancel()
                            keyHold.longPressJob = if (currentOnLongClick != null) {
                                scope.launch {
                                    delay(560L)
                                    if (keyHold.okDownArmed && !keyHold.longPressConsumed) {
                                        keyHold.longPressConsumed = true
                                        keyHold.okDownArmed = false
                                        currentOnLongClick?.invoke()
                                    }
                                }
                            } else {
                                null
                            }
                        } else if (currentOnLongClick != null && keyHold.okDownArmed && !keyHold.longPressConsumed &&
                            (ev.dialbirdIsLongPress || repeatCount >= 4)
                        ) {
                            keyHold.longPressJob?.cancel()
                            keyHold.longPressJob = null
                            keyHold.longPressConsumed = true
                            keyHold.okDownArmed = false
                            currentOnLongClick?.invoke()
                        }
                        true
                    }
                    KeyEventType.KeyUp -> {
                        keyHold.longPressJob?.cancel()
                        keyHold.longPressJob = null
                        val shouldClick = keyHold.okDownArmed && !keyHold.longPressConsumed && !ev.dialbirdIsCanceled
                        keyHold.okDownArmed = false
                        keyHold.longPressConsumed = false
                        if (shouldClick) currentOnClick()
                        true
                    }
                    else -> false
                }
            }
            .let { base ->
                val withSecondary = base.dialbirdSecondaryClick(onLongClick)
                if (onLongClick != null) {
                    withSecondary.combinedClickable(
                        interactionSource = interactionSource,
                        indication = indication,
                        onClick = onClick,
                        onLongClick = onLongClick,
                    )
                } else {
                    withSecondary.clickable(
                        interactionSource = interactionSource,
                        indication = indication,
                        onClick = onClick,
                    )
                }
            }
    ) {
        content(focused)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DialbirdInfoCard(
    title: String,
    body: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    actionFocusRequester: FocusRequester? = null,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val bodyLineHeight = if (activeLocale.language.lowercase(Locale.ROOT) in TALL_SCRIPT_LANGS) 22.sp else 19.sp
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DialbirdShapeCard)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdCardDivider, DialbirdShapeCard)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(text = title, color = DialbirdWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(text = body, color = DialbirdTextMuted, fontSize = 13.sp, lineHeight = bodyLineHeight)
        if ((actionLabel != null && onAction != null) || (secondaryActionLabel != null && onSecondaryAction != null)) {
            Spacer(modifier = Modifier.height(2.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (actionLabel != null && onAction != null) {
                    DialbirdActionPill(
                        label = actionLabel,
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = actionFocusRequester,
                        onClick = onAction,
                    )
                }
                if (secondaryActionLabel != null && onSecondaryAction != null) {
                    DialbirdActionPill(
                        label = secondaryActionLabel,
                        onClick = onSecondaryAction,
                    )
                }
            }
        }
    }
}

@Composable
fun DialbirdFavoritePill(
    isFavorite: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val onDarkVideo = LocalVideoOverlaySurface.current
    val effectivePalette = if (onDarkVideo && !palette.isDark) BroadcastOledDarkPalette else palette
    val starAccent = if (onDarkVideo) Color(0xFFF3C969) else palette.accentText
    val fill = when {
        focused -> if (onDarkVideo) effectivePalette.overlayCardFocused else palette.cardFocused
        isFavorite -> starAccent.copy(alpha = if (onDarkVideo) 0.22f else 0.17f)
        else -> if (onDarkVideo) effectivePalette.overlayPillIdle else palette.pillIdle
    }
    val outline = when {
        focused -> effectivePalette.focusRing
        isFavorite -> starAccent
        else -> if (onDarkVideo) effectivePalette.overlayBorder else palette.borderSubtle
    }
    val glyphTint = when {
        isFavorite -> starAccent
        focused -> if (onDarkVideo) effectivePalette.overlayText else palette.textPrimary
        else -> if (onDarkVideo) effectivePalette.overlayTextMuted else palette.textMuted
    }
    val favoriteDesc = stringResource(Res.string.a11y_favorite_channel)
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(48.dp)
            .semantics { contentDescription = favoriteDesc }
            .onFocusChanged { focused = it.hasFocus }
            .toggleable(
                value = isFavorite,
                interactionSource = interactionSource,
                indication = null,
                role = Role.Checkbox,
                onValueChange = { onClick() },
            )
            .padding(3.dp)
            .clip(DialbirdShapeControl)
            .controlSurface(fill, outline, focused)
            .indication(interactionSource, LocalIndication.current),
        contentAlignment = Alignment.Center,
    ) {
        DialbirdFavoriteStarGlyph(
            filled = isFavorite,
            tint = glyphTint,
            size = 18.dp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExternalPlayerWarningContent(
    onCancel: () -> Unit,
    onContinue: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val bodyLineHeight = if (activeLocale.language.lowercase(Locale.ROOT) in TALL_SCRIPT_LANGS) 22.sp else 19.sp
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(24L)
        runCatching { cancelFocus.requestFocus() }
    }
    CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(DialbirdShapeDialog)
                .background(DialbirdCardSurface)
                .border(1.dp, DialbirdBorderSubtle.copy(alpha = 0.78f), DialbirdShapeDialog)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(Res.string.guide_ext_warning_title),
                color = DialbirdWhite,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = stringResource(Res.string.guide_ext_warning_body),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                    lineHeight = bodyLineHeight,
                )
            }
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), selected = false, focusRequester = cancelFocus, onClick = onCancel)
                DialbirdActionPill(stringResource(Res.string.common_continue), selected = true, accentTint = DialbirdGold, onClick = onContinue)
            }
        }
    }
}

@Composable
fun ExternalPlayerWarningDialog(
    onCancel: () -> Unit,
    onContinue: () -> Unit,
) {
    AdaptiveDialog(onDismissRequest = onCancel, maxWidth = 460.dp) {
        ExternalPlayerWarningContent(onCancel = onCancel, onContinue = onContinue)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChannelContextMenuDialog(
    channel: ChannelEntity,
    isFavorite: Boolean,
    pref: ChannelPrefEntity?,
    hasAcknowledgedExternalWarning: Boolean,
    onAcknowledgeExternalWarning: () -> Unit,
    onToggleFavorite: () -> Unit,
    onToggleHidden: (() -> Unit)? = null,
    onSetDecoderOverride: (VideoDecoderMode?) -> Unit,
    onSetEpgOffset: (Int) -> Unit,
    onSetAudioModeOverride: ((AudioOutputMode?) -> Unit)? = null,
    onSetAudioOffsetMs: ((Int) -> Unit)? = null,
    onSetCustomEpgTvgId: ((String) -> Unit)? = null,
    currentCustomTitle: String? = pref?.customTitle,
    onRenameChannel: ((String?) -> Unit)? = null,
    currentCustomGroup: String? = pref?.customGroup,
    availableCustomGroups: List<String> = emptyList(),
    onAssignCustomGroup: ((String?) -> Unit)? = null,
    onSearchEpgChannels: (suspend (String) -> List<EpgChannelOption>)? = null,
    backupCandidates: List<ChannelEntity> = emptyList(),
    backupSources: List<PlaylistSourceEntity> = emptyList(),
    grouping: ChannelGrouping = ChannelGrouping.EMPTY,
    onEditGrouping: ((ChannelGrouping.Edit) -> Unit)? = null,
    onSetBackupChannelId: ((String?) -> Unit)? = null,
    onCastChannel: (() -> Unit)? = null,
    onOpenExternal: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val decMode = pref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
    val audioMode = pref?.preferredAudioMode?.takeIf { it != "AUTO" }?.let { AudioOutputMode.fromString(it) }
    val curAudioOffset = pref?.audioOffsetMs ?: 0
    val curOffset = pref?.epgOffsetMinutes ?: 0
    val effectiveTitle = currentCustomTitle?.trim()?.takeIf { it.isNotEmpty() } ?: channel.title
    val effectiveGroup = currentCustomGroup?.trim()?.takeIf { it.isNotEmpty() } ?: channel.bucket
    var customTitleDraft by rememberSaveable(channel.channelId, currentCustomTitle) { mutableStateOf(currentCustomTitle.orEmpty()) }
    var customGroupDraft by rememberSaveable(channel.channelId, currentCustomGroup) { mutableStateOf(currentCustomGroup.orEmpty()) }
    var customTvgDraft by rememberSaveable(channel.channelId, pref?.customEpgTvgId) { mutableStateOf(pref?.customEpgTvgId.orEmpty()) }
    var epgSearchQuery by rememberSaveable(channel.channelId) { mutableStateOf("") }
    var epgOptions by remember(channel.channelId) { mutableStateOf<List<EpgChannelOption>>(emptyList()) }
    var isSearchingEpg by remember(channel.channelId) { mutableStateOf(false) }
    var showManualTvgInput by rememberSaveable(channel.channelId) { mutableStateOf(false) }
    var backupSearchQuery by rememberSaveable(channel.channelId) { mutableStateOf("") }
    var showBackupPicker by rememberSaveable(channel.channelId) { mutableStateOf(false) }
    val hasActiveOverride = decMode != null || audioMode != null || curAudioOffset != 0 || curOffset != 0 ||
        (onEditGrouping != null && grouping.isManaged(channel.channelId)) ||
        !pref?.customEpgTvgId.isNullOrBlank() || !pref?.backupChannelId.isNullOrBlank()
    var showAdvancedOverrides by rememberSaveable(channel.channelId) { mutableStateOf(hasActiveOverride) }
    val firstFocus = remember { FocusRequester() }
    var showExternalWarning by remember(channel.channelId) { mutableStateOf(false) }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    if (onSetCustomEpgTvgId != null && onSearchEpgChannels != null && showAdvancedOverrides) {
        val currentOnSearchEpg by androidx.compose.runtime.rememberUpdatedState(onSearchEpgChannels)
        LaunchedEffect(channel.channelId, epgSearchQuery, showAdvancedOverrides) {
            isSearchingEpg = true
            if (epgSearchQuery.isNotBlank()) delay(180L)
            val hits = try {
                currentOnSearchEpg(epgSearchQuery.trim())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            epgOptions = hits
            isSearchingEpg = false
        }
    }

    if (showExternalWarning) {
        AdaptiveDialog(
            onDismissRequest = { showExternalWarning = false },
            maxWidth = 460.dp,
        ) {
            ExternalPlayerWarningContent(
                onCancel = { showExternalWarning = false },
                onContinue = {
                    showExternalWarning = false
                    onAcknowledgeExternalWarning()
                    onOpenExternal?.invoke()
                    onDismiss()
                },
            )
        }
        return
    }

    // UI-P3-01: Pinned header + sticky Close via AdaptiveDialogScaffold, progressive disclosure for advanced overrides.
    AdaptiveDialogScaffold(
        title = effectiveTitle,
        onDismissRequest = onDismiss,
        maxWidth = 540.dp,
        initialFocusRequester = firstFocus,
    ) {
        val displayEffectiveGroup = DialbirdStringMappers.localizedBucketLabel(effectiveGroup)
        val subtitle = if (effectiveTitle != channel.title) {
            listOf(displayEffectiveGroup, channel.title).filter { it.isNotBlank() }.joinToString(" · ")
        } else {
            displayEffectiveGroup
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChannelBadgeOrLogo(channel, size = 38.dp)
            Text(
                text = subtitle,
                color = DialbirdTextMuted,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(if (isFavorite) Res.string.guide_ctx_remove_favorite else Res.string.guide_ctx_add_favorite),
                    selected = isFavorite,
                    accentTint = DialbirdGold,
                    focusRequester = firstFocus,
                    onClick = {
                        onToggleFavorite()
                        onDismiss()
                    },
                )
                if (onCastChannel != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.cast_to_tv),
                        accentTint = DialbirdGold,
                        onClick = {
                            onCastChannel()
                            onDismiss()
                        },
                    )
                }
                if (onOpenExternal != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.guide_ctx_open_external),
                        onClick = {
                            if (hasAcknowledgedExternalWarning) {
                                onOpenExternal()
                                onDismiss()
                            } else {
                                showExternalWarning = true
                            }
                        },
                    )
                }
                if (onToggleHidden != null) {
                    DialbirdActionPill(
                        label = stringResource(if (pref?.hidden == true) Res.string.guide_ctx_unhide_channel else Res.string.guide_ctx_hide_channel),
                        accentTint = DialbirdRose,
                        onClick = {
                            onToggleHidden()
                            onDismiss()
                        },
                    )
                }
            }

            if (onRenameChannel != null || onAssignCustomGroup != null) {
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            }
            if (onRenameChannel != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (!currentCustomTitle.isNullOrBlank()) {
                            stringResource(Res.string.guide_ctx_rename_with_orig, channel.title)
                        } else {
                            stringResource(Res.string.guide_ctx_rename_channel)
                        },
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    ClubhouseTextField(
                        value = customTitleDraft,
                        onValueChange = { customTitleDraft = it },
                        label = { Text(stringResource(Res.string.guide_ctx_custom_channel_name)) },
                        placeholder = { Text(channel.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(stringResource(Res.string.guide_ctx_save_name), selected = true, accentTint = DialbirdGold) {
                            val trimmed = customTitleDraft.trim()
                            onRenameChannel(trimmed.ifEmpty { null })
                        }
                        if (customTitleDraft.isNotBlank() || !currentCustomTitle.isNullOrBlank()) {
                            DialbirdActionPill(stringResource(Res.string.guide_ctx_reset_name)) {
                                customTitleDraft = ""
                                onRenameChannel(null)
                            }
                        }
                    }
                }
            }

            if (onAssignCustomGroup != null) {
                val groupOptions = remember(availableCustomGroups, currentCustomGroup) {
                    (availableCustomGroups + listOfNotNull(currentCustomGroup))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                }
                val defaultBucketDisplay = if (channel.bucket.isBlank()) {
                    stringResource(Res.string.common_none)
                } else {
                    DialbirdStringMappers.localizedBucketLabel(channel.bucket)
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(Res.string.guide_ctx_assign_group_default, defaultBucketDisplay),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_default),
                            selected = currentCustomGroup.isNullOrBlank(),
                            selectable = true,
                        ) {
                            customGroupDraft = ""
                            onAssignCustomGroup(null)
                        }
                        groupOptions.forEach { groupName ->
                            DialbirdActionPill(
                                label = DialbirdStringMappers.localizedBucketLabel(groupName),
                                selected = currentCustomGroup.equals(groupName, ignoreCase = true),
                                accentTint = DialbirdGold,
                                selectable = true,
                            ) {
                                customGroupDraft = groupName
                                onAssignCustomGroup(groupName)
                            }
                        }
                    }
                    ClubhouseTextField(
                        value = customGroupDraft,
                        onValueChange = { customGroupDraft = it },
                        label = { Text(stringResource(Res.string.guide_ctx_custom_group_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.guide_ctx_assign_group),
                            selected = customGroupDraft.isNotBlank(),
                            accentTint = DialbirdGold,
                            enabled = customGroupDraft.isNotBlank(),
                        ) {
                            val trimmed = customGroupDraft.trim()
                            onAssignCustomGroup(trimmed.ifEmpty { null })
                        }
                        if (!currentCustomGroup.isNullOrBlank() || customGroupDraft.isNotBlank()) {
                            DialbirdActionPill(stringResource(Res.string.guide_ctx_clear_group)) {
                                customGroupDraft = ""
                                onAssignCustomGroup(null)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            // Progressive disclosure toggle for Stream & EPG power-user overrides (UI-P3-01)
            DialbirdActionPill(
                label = stringResource(
                    if (showAdvancedOverrides) Res.string.guide_ctx_hide_advanced_overrides
                    else Res.string.guide_ctx_show_advanced_overrides,
                ),
                selected = showAdvancedOverrides,
                leadingIcon = { tint -> DialbirdChevronGlyph(expanded = showAdvancedOverrides, tint = tint) },
                modifier = Modifier.fillMaxWidth(),
                onClick = { showAdvancedOverrides = !showAdvancedOverrides },
            )

            if (showAdvancedOverrides) {
                if (onSetBackupChannelId != null) {
                    val providerLabel = stringResource(Res.string.guide_ctx_backup_provider)
                    val providers = remember(backupSources, providerLabel) {
                        backupProviderNames(backupSources, providerLabel)
                    }
                    if (onEditGrouping != null) {
                        ChannelGroupingControls(
                            channel, grouping, backupCandidates, backupSources, providers, isRtl, onEditGrouping,
                        )
                    }
                    val activeBackupId = pref?.backupChannelId?.trim().orEmpty()
                    val activeBackupCh = remember(activeBackupId, backupCandidates) {
                        if (activeBackupId.isBlank()) null else backupCandidates.firstOrNull { it.channelId == activeBackupId }
                    }
                    val rankedBackups by produceState(
                        initialValue = emptyList<ChannelEntity>(),
                        showBackupPicker,
                        channel.channelId,
                        channel.canonicalKey,
                        channel.sourceId,
                        backupCandidates,
                        providers,
                        backupSearchQuery,
                    ) {
                        if (!showBackupPicker) {
                            value = emptyList()
                            return@produceState
                        }
                        val q = backupSearchQuery.trim()
                        if (q.isNotEmpty()) delay(120L)
                        value = withContext(Dispatchers.Default) {
                            rankedBackupChannels(channel, backupCandidates, providers, q)
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = when {
                                activeBackupCh != null -> stringResource(
                                    Res.string.guide_ctx_backup_active,
                                    backupChannelLabel(activeBackupCh, providers, isRtl),
                                )
                                activeBackupId.isNotEmpty() -> stringResource(
                                    Res.string.guide_ctx_backup_active, stringResource(Res.string.err_channel_unavailable),
                                )
                                else -> stringResource(Res.string.guide_ctx_backup_auto)
                            },
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(if (showBackupPicker) Res.string.common_hide else Res.string.guide_ctx_backup_choose),
                                selected = showBackupPicker,
                                accentTint = DialbirdGold,
                                enabled = backupCandidates.size > 1,
                            ) { showBackupPicker = !showBackupPicker }
                            if (activeBackupId.isNotEmpty()) {
                                DialbirdActionPill(stringResource(Res.string.common_reset_default)) {
                                    onSetBackupChannelId(null)
                                }
                            }
                        }
                        if (showBackupPicker) {
                            ClubhouseTextField(
                                value = backupSearchQuery,
                                onValueChange = { backupSearchQuery = it },
                                label = { Text(stringResource(Res.string.guide_ctx_backup_search), color = DialbirdTextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(
                                modifier = Modifier.selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                rankedBackups.forEach { cand ->
                                    DialbirdActionPill(
                                        label = backupChannelLabel(cand, providers, isRtl),
                                        selected = cand.channelId == activeBackupId,
                                        accentTint = DialbirdGold,
                                        selectable = true,
                                    ) {
                                        onSetBackupChannelId(cand.channelId)
                                        showBackupPicker = false
                                    }
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(Res.string.guide_ctx_per_channel_decoder), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DialbirdActionPill(stringResource(Res.string.common_auto), selected = decMode == null, selectable = true) { onSetDecoderOverride(null) }
                        DialbirdActionPill(stringResource(VideoDecoderMode.HARDWARE.labelRes()), selected = decMode == VideoDecoderMode.HARDWARE, selectable = true) { onSetDecoderOverride(VideoDecoderMode.HARDWARE) }
                        DialbirdActionPill(stringResource(VideoDecoderMode.SOFTWARE.labelRes()), selected = decMode == VideoDecoderMode.SOFTWARE, selectable = true) { onSetDecoderOverride(VideoDecoderMode.SOFTWARE) }
                    }
                }

                if (onSetAudioModeOverride != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(Res.string.guide_ctx_per_channel_audio), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(stringResource(Res.string.common_auto_global), selected = audioMode == null, selectable = true) { onSetAudioModeOverride(null) }
                            CTX_AUDIO_MODES.forEach { mode ->
                                DialbirdActionPill(stringResource(mode.labelRes()), selected = audioMode == mode, accentTint = DialbirdGold, selectable = true) {
                                    onSetAudioModeOverride(mode)
                                }
                            }
                        }
                    }
                }

                if (onSetAudioOffsetMs != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (curAudioOffset == 0) {
                                stringResource(Res.string.guide_ctx_per_channel_audio_sync_global)
                            } else {
                                stringResource(Res.string.guide_ctx_per_channel_audio_sync_ms, curAudioOffset)
                            },
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CTX_AUDIO_OFFSETS_MS.forEach { ms ->
                                val lbl = when {
                                    ms == 0 -> stringResource(Res.string.common_global)
                                    ms > 0 -> stringResource(Res.string.common_ms_plus_short, ms)
                                    else -> stringResource(Res.string.common_ms_short, ms)
                                }
                                DialbirdActionPill(lbl, selected = curAudioOffset == ms, accentTint = DialbirdGold, selectable = true) {
                                    onSetAudioOffsetMs(ms)
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(Res.string.guide_ctx_epg_offset_min, curOffset), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CTX_EPG_OFFSETS_MIN.forEach { m ->
                            val lbl = if (m > 0) stringResource(Res.string.common_minutes_plus_short, m) else stringResource(Res.string.common_minutes_short, m)
                            DialbirdActionPill(lbl, selected = curOffset == m, accentTint = DialbirdGold, selectable = true) { onSetEpgOffset(m) }
                        }
                    }
                }

                if (onSetCustomEpgTvgId != null) {
                    val activeCustomTvg = pref?.customEpgTvgId?.trim().orEmpty()
                    val effectiveTvgId = activeCustomTvg.ifEmpty { channel.tvgId.trim() }
                    val noneLower = stringResource(Res.string.common_none_lower)
                    val wrappedEffectiveTvg = if (effectiveTvgId.isBlank()) noneLower else LocaleFormatters.bidiWrap(effectiveTvgId, isRtl)
                    val wrappedDefaultTvg = if (channel.tvgId.isBlank()) noneLower else LocaleFormatters.bidiWrap(channel.tvgId, isRtl)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (onSearchEpgChannels != null) {
                                stringResource(Res.string.guide_ctx_epg_picker_active, wrappedEffectiveTvg)
                            } else {
                                stringResource(Res.string.guide_ctx_manual_tvgid_default, wrappedDefaultTvg)
                            },
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (onSearchEpgChannels != null) {
                            ClubhouseTextField(
                                value = epgSearchQuery,
                                onValueChange = { epgSearchQuery = it },
                                label = { Text(stringResource(Res.string.guide_ctx_search_epg_channels), color = DialbirdTextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val quickSeed = remember(channel.channelId, channel.callSign, channel.network, channel.title) {
                                channel.callSign.ifBlank {
                                    channel.network.ifBlank {
                                        com.dialbird.app.ui.takeGraphemes(channel.title.trim(), 18)
                                    }
                                }.trim()
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (epgSearchQuery.isBlank() && quickSeed.isNotBlank()) {
                                    DialbirdActionPill(stringResource(Res.string.guide_ctx_find_seed, quickSeed)) {
                                        epgSearchQuery = quickSeed
                                    }
                                }
                                if (epgSearchQuery.isNotBlank()) {
                                    DialbirdActionPill(stringResource(Res.string.guide_ctx_clear_search)) {
                                        epgSearchQuery = ""
                                    }
                                }
                                if (activeCustomTvg.isNotEmpty() || customTvgDraft.isNotBlank()) {
                                    DialbirdActionPill(stringResource(Res.string.common_reset_default)) {
                                        customTvgDraft = ""
                                        onSetCustomEpgTvgId("")
                                    }
                                }
                                DialbirdActionPill(
                                    label = stringResource(if (showManualTvgInput) Res.string.guide_ctx_hide_manual_tvgid else Res.string.guide_ctx_manual_tvgid),
                                    selected = showManualTvgInput,
                                ) {
                                    showManualTvgInput = !showManualTvgInput
                                }
                            }
                            when {
                                isSearchingEpg && epgOptions.isEmpty() -> {
                                    Text(stringResource(Res.string.guide_ctx_searching_epg), color = DialbirdTextMuted, fontSize = 12.sp)
                                }
                                epgOptions.isEmpty() -> {
                                    Text(
                                        stringResource(Res.string.guide_ctx_no_epg_matches),
                                        color = DialbirdTextMuted,
                                        fontSize = 12.sp,
                                    )
                                }
                                else -> {
                                    val displayed = epgOptions.take(12)
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        displayed.forEach { option ->
                                            EpgChannelOptionRow(
                                                option = option,
                                                selected = option.tvgId.equals(effectiveTvgId, ignoreCase = true),
                                                onClick = {
                                                    customTvgDraft = option.tvgId
                                                    onSetCustomEpgTvgId(option.tvgId)
                                                },
                                            )
                                        }
                                        if (epgOptions.size > displayed.size) {
                                            Text(
                                                stringResource(Res.string.guide_ctx_showing_epg_matches, displayed.size, epgOptions.size),
                                                color = DialbirdTextSubtle,
                                                fontSize = 11.sp,
                                            )
                                        }
                                    }
                                }
                            }
                            if (showManualTvgInput) {
                                ClubhouseTextField(
                                    value = customTvgDraft,
                                    onValueChange = { customTvgDraft = it },
                                    label = { Text(stringResource(Res.string.guide_ctx_custom_tvgid_label), color = DialbirdTextMuted, fontSize = 12.sp) },
                                    singleLine = true,
                                    forceLtr = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    DialbirdActionPill(stringResource(Res.string.guide_ctx_apply_epg_id), selected = true, accentTint = DialbirdGold) {
                                        onSetCustomEpgTvgId(customTvgDraft.trim())
                                    }
                                }
                            }
                        } else {
                            ClubhouseTextField(
                                value = customTvgDraft,
                                onValueChange = { customTvgDraft = it },
                                label = { Text(stringResource(Res.string.guide_ctx_custom_tvgid_label), color = DialbirdTextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                forceLtr = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                DialbirdActionPill(stringResource(Res.string.guide_ctx_apply_epg_id), selected = true, accentTint = DialbirdGold) {
                                    onSetCustomEpgTvgId(customTvgDraft.trim())
                                }
                                if (customTvgDraft.isNotBlank() || !pref?.customEpgTvgId.isNullOrBlank()) {
                                    DialbirdActionPill(stringResource(Res.string.common_reset_default)) {
                                        customTvgDraft = ""
                                        onSetCustomEpgTvgId("")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val CTX_AUDIO_MODES = AudioOutputMode.entries.filter { it != AudioOutputMode.AUTO }
private val CTX_AUDIO_OFFSETS_MS = listOf(-200, -100, -50, 0, 50, 100, 200)
private val CTX_EPG_OFFSETS_MIN = listOf(-60, -30, 0, 30, 60)

@Composable
private fun EpgChannelOptionRow(
    option: EpgChannelOption,
    selected: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val bg = if (focused || selected) palette.cardFocused else palette.pillIdle
    val borderColor = when {
        focused -> palette.focusRing
        selected -> palette.accentText
        else -> palette.borderSubtle
    }
    val borderWidth = if (focused) 2.dp else 1.dp
    val titleColor = if (selected) palette.accentText else palette.textPrimary
    val subtitleColor = if (selected || focused) palette.textPrimary else palette.textMuted
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(DialbirdShapeControl)
            .background(bg)
            .border(borderWidth, borderColor, DialbirdShapeControl)
            .onFocusChanged { focused = it.hasFocus }
            .clickable(
                interactionSource = interactionSource,
                indication = indication,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = LocaleFormatters.bidiWrap(option.tvgId, isRtl),
            color = titleColor,
            fontSize = 13.sp,
            fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (option.sampleTitle.isNotBlank()) {
            Text(
                text = option.sampleTitle,
                color = subtitleColor,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
