package com.dialbird.app.ui.theme

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.verticalScroll
import android.graphics.Bitmap
import android.provider.Settings
import android.text.format.DateFormat
import android.view.KeyEvent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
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
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.R
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.ui.LocalVectorBadge
import com.dialbird.app.ui.PlexFavoriteStarGlyph
import com.dialbird.app.ui.PlexSansFontFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

// Semantic theme accessors backed by LocalDialbirdColors (Clubhouse Light / Broadcast OLED Dark).
val PlexObsidian: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.canvas
val PlexDrawerBlack: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.drawer
val PlexCardSurface: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.card
val PlexCardSurfaceFocused: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.cardFocused
val PlexPillIdle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.pillIdle
val PlexWhite: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textPrimary
val PlexInk: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.onAccent
val PlexTextMuted: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textMuted
val PlexTextSubtle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.textSubtle
val PlexGold: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.accent
val PlexAccentText: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.accentText
val PlexLiveGreen: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.liveGreen
val PlexRose: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.error
val PlexBorderSubtle: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.borderSubtle
val PlexCardDivider: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.cardDivider
val PlexFieldOutline: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.fieldOutline
val ClubhouseFocus: Color @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalDialbirdColors.current.focusRing

val DialbirdDefaultColorScheme = dialbirdColorScheme(ClubhouseLightPalette)
val TabularTextStyle = TextStyle(fontFeatureSettings = "tnum")

@Composable
fun rememberMotionEnabled(): Boolean {
    val ctx = LocalContext.current
    return remember(ctx) {
        runCatching {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
        }.getOrDefault(true)
    }
}

/** Layout-matched subtle directional shimmer placeholder honoring RTL and reduced motion. */
@Composable
fun DialbirdShimmerBox(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 8.dp,
) {
    val palette = LocalDialbirdColors.current
    val motionEnabled = rememberMotionEnabled()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val base = palette.card
    val highlight = palette.cardFocused
    val shape = RoundedCornerShape(cornerRadius)
    if (!motionEnabled) {
        Box(modifier.clip(shape).background(base).border(1.dp, palette.cardDivider.copy(alpha = 0.65f), shape))
        return
    }
    val transition = rememberInfiniteTransition(label = "shimmer")
    val progress = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1250, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmerProgress",
    )
    Box(
        modifier
            .clip(shape)
            .drawBehind {
                val bandWidth = 320f
                val travel = size.width + bandWidth
                val p = progress.value
                val startX = if (isRtl) (size.width + bandWidth) - p * travel else -bandWidth + p * travel
                val endX = if (isRtl) startX - bandWidth else startX + bandWidth
                drawRect(
                    brush = Brush.linearGradient(
                        colors = listOf(base, highlight, base),
                        start = Offset(startX, 0f),
                        end = Offset(endX, 120f),
                    ),
                )
            }
            .border(1.dp, palette.cardDivider.copy(alpha = 0.65f), shape),
    )
}

/** Brand wordmark ("Dialbird") stays explicitly Serif across all locales. */
val DialbirdWordmarkFontFamily: FontFamily = FontFamily.Serif

private val TALL_SCRIPT_LANGS = setOf("hi", "ar", "fa", "ur", "th")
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

fun buildDialbirdTypography(locale: Locale = Locale.getDefault()): Typography {
    val useSystemFont = DialbirdLocales.needsSystemFont(locale)
    val lang = locale.language.lowercase(Locale.ROOT)
    val isTallScript = lang in TALL_SCRIPT_LANGS
    val displayFont = if (useSystemFont) FontFamily.Default else FontFamily.Serif
    val uiFont = if (useSystemFont) FontFamily.Default else PlexSansFontFamily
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

val DialbirdTypography = buildDialbirdTypography(Locale.ENGLISH)

@Composable
fun rememberActiveDialbirdLocale(): Locale {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) {
        DialbirdLocales.activeLocale(context)
    }
}

@Composable
fun dialbirdTypographyForLocale(
    locale: Locale = rememberActiveDialbirdLocale(),
): Typography = remember(locale.toLanguageTag()) {
    buildDialbirdTypography(locale)
}

@Composable
fun DialbirdAppTheme(
    palette: DialbirdPalette = LocalDialbirdColors.current,
    locale: Locale = rememberActiveDialbirdLocale(),
    content: @Composable () -> Unit,
) {
    val typography = dialbirdTypographyForLocale(locale)
    val effectiveLayoutDirection = if (DialbirdLocales.isRtlLocale(locale)) {
        LayoutDirection.Rtl
    } else {
        LocalLayoutDirection.current
    }
    CompositionLocalProvider(
        LocalDialbirdColors provides palette,
        LocalLayoutDirection provides effectiveLayoutDirection,
    ) {
        MaterialTheme(
            colorScheme = dialbirdColorScheme(palette),
            typography = typography,
            content = content,
        )
    }
}

fun parseHexColor(hex: String?, fallback: Color): Color {
    if (hex.isNullOrBlank()) return fallback
    return runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(fallback)
}

fun resolveDisplayTimeZone(useDeviceLocal: Boolean, manualTimezoneId: String): TimeZone {
    if (useDeviceLocal || manualTimezoneId.isBlank()) {
        return TimeZone.getDefault()
    }
    return TimeZone.getTimeZone(manualTimezoneId.trim())
}

fun isConfirmKey(keyCode: Int): Boolean =
    keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

@Composable
fun confidenceColor(confidence: String): Color = when (confidence) {
    "confirmed_xmltv" -> PlexLiveGreen
    "inferred_home_dma", "inferred_team_feed" -> if (LocalDialbirdColors.current.isDark) Color(0xFF60A5FA) else Color(0xFF24617A)
    "confirmed_national" -> if (LocalDialbirdColors.current.isDark) Color(0xFFA78BFA) else Color(0xFF494978)
    "verified_event", "team_in_arena", "live_event" -> PlexAccentText
    else -> PlexTextMuted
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
        val bestPattern = runCatching {
            DateFormat.getBestDateTimePattern(latnLocale, skeleton)
        }.getOrNull().orEmpty().ifBlank { fallbackPattern }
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

fun formatEpochClockInZone(
    epochSec: Long,
    timeZone: TimeZone,
    locale: Locale = Locale.getDefault(),
): String = formatEpochClock(epochSec, timeZone, use24Hour = false, locale = locale)

fun formatEpochClock24InZone(
    epochSec: Long,
    timeZone: TimeZone,
    locale: Locale = Locale.getDefault(),
): String = formatEpochClock(epochSec, timeZone, use24Hour = true, locale = locale)

@Composable
fun rememberEpgNowBucketSec(summaryEpochSec: Long = 0L): Long {
    // A new now/next pair must be read against the same or a newer clock than the query.
    var nowSec by remember(summaryEpochSec) { mutableLongStateOf(System.currentTimeMillis() / 1000L) }
    LaunchedEffect(summaryEpochSec) {
        while (true) {
            delay(30_000L)
            nowSec = System.currentTimeMillis() / 1000L
        }
    }
    return nowSec
}

@Composable
fun PlexAtmosphericBackdrop(
    primary: Color,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Box(modifier.background(PlexObsidian))
}

@Composable
fun ChannelBadgeOrLogo(
    channel: ChannelEntity,
    size: Dp = 44.dp,
) {
    val code = channel.callSign.ifBlank { channel.network.ifBlank { channel.bucket.take(3) } }.ifBlank { "TV" }
    val logoUrl = channel.logoUrl.trim()
    if (logoUrl.isEmpty()) {
        LocalVectorBadge(code = code, size = size)
        return
    }
    val ctx = LocalContext.current
    val req = remember(ctx, logoUrl) {
        ImageRequest.Builder(ctx)
            .data(logoUrl)
            .size(128, 128)
            .bitmapConfig(Bitmap.Config.ARGB_8888)
            .crossfade(false)
            .build()
    }
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF111520))
            .border(1.dp, PlexCardDivider, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        val painter = rememberAsyncImagePainter(req, contentScale = ContentScale.Fit)
        if (painter.state is AsyncImagePainter.State.Success) {
            Image(painter, contentDescription = null, contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(4.dp))
        } else {
            LocalVectorBadge(code = code, size = size)
        }
    }
}

@Composable
fun PlexTopUtilityRow(
    state: MainUiState,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
    showMenuButton: Boolean = false,
    onToggleMenu: () -> Unit = {},
    onRefresh: () -> Unit,
    refreshFocusRequester: FocusRequester? = null,
) {
    val enabledSources = state.sources.count { it.enabled }
    val error = state.sources.any { it.enabled && it.lastSyncError.isNotBlank() }
    val activeLocale = rememberActiveDialbirdLocale()
    val sectionTitleFont = if (DialbirdLocales.needsSystemFont(activeLocale)) FontFamily.Default else FontFamily.Serif
    val statusColor = when {
        state.isSyncing -> PlexAccentText
        error -> PlexRose
        enabledSources > 0 -> PlexLiveGreen
        else -> PlexTextSubtle
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (isPhoneCompact) 8.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showMenuButton) PlexActionPill(stringResource(R.string.common_menu), onClick = onToggleMenu)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(state.activeSection.titleRes), fontFamily = sectionTitleFont, color = PlexWhite, fontSize = if (isPhoneCompact) 21.sp else 23.sp,
                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(6.dp).background(statusColor, CircleShape))
                Text(state.syncStatusText.ifBlank { stringResource(R.string.common_no_sources_configured) }, color = PlexTextMuted,
                    fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (enabledSources > 0 && state.activeSection != NavSection.SETTINGS && state.activeSection != NavSection.SPORTS) {
            PlexActionPill(
                label = when {
                    state.isSyncing -> stringResource(R.string.common_syncing)
                    isPhoneCompact -> stringResource(R.string.common_sync)
                    else -> stringResource(R.string.common_sync_now)
                },
                enabled = !state.isSyncing, focusRequester = refreshFocusRequester, onClick = onRefresh,
            )
        }
        if (!isPhoneCompact || !state.useDeviceLocalTimezone) HeaderClock(activeTimeZone, state.use24HourTime)
    }
}

@Composable
private fun HeaderClock(timeZone: TimeZone, use24Hour: Boolean) {
    val activeLocale = rememberActiveDialbirdLocale()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(60_000L - now % 60_000L)
        }
    }
    Text(formatEpochMsInZone(now, timeZone, use24Hour, activeLocale), color = PlexTextMuted,
        style = TabularTextStyle, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
}

// Keep the full input target while leaving visual space between neighboring controls.
private fun Modifier.controlSurface(fill: Color, outline: Color, focused: Boolean): Modifier = drawWithCache {
    val stroke = Stroke(width = if (focused) 2.dp.toPx() else 1.dp.toPx())
    val half = stroke.width / 2f
    val vertical = 3.dp.toPx() + half
    val origin = Offset(half, vertical)
    val bounds = Size((size.width - stroke.width).coerceAtLeast(0f), (size.height - 2f * vertical).coerceAtLeast(0f))
    val radius = CornerRadius(8.dp.toPx())
    onDrawBehind {
        drawRoundRect(fill, origin, bounds, radius)
        drawRoundRect(outline, origin, bounds, radius, style = stroke)
    }
}

@Composable
fun PlexActionPill(
    label: String,
    selected: Boolean = false,
    accentTint: Color? = null,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onPillFocusChanged: ((Boolean) -> Unit)? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val onDarkVideo = LocalVideoOverlaySurface.current
    val accent = accentTint ?: palette.accent
    val bg = when {
        !enabled -> if (onDarkVideo) palette.overlayPillIdle.copy(alpha = 0.6f) else palette.pillIdle
        isFocused -> if (onDarkVideo) palette.overlayCardFocused else palette.accent
        selected -> accent
        else -> if (onDarkVideo) palette.overlayPillIdle else palette.pillIdle
    }
    val borderColor = when {
        !enabled -> if (onDarkVideo) palette.overlayBorder else palette.borderSubtle
        isFocused -> palette.focusRing
        selected -> accent.copy(alpha = 0.85f)
        else -> if (onDarkVideo) palette.overlayBorder else palette.borderSubtle
    }
    val selectedFg = if (accent.luminance() > 0.177f) Color(0xFF0A110E) else palette.onAccent
    val focusedBgFg = if (palette.accent.luminance() > 0.177f) Color(0xFF0A110E) else palette.onAccent
    val textColor = when {
        !enabled -> if (onDarkVideo) palette.overlayTextMuted else palette.textMuted
        isFocused -> if (onDarkVideo) palette.overlayText else focusedBgFg
        selected -> selectedFg
        else -> if (onDarkVideo) palette.overlayText else palette.pillTextIdle
    }
    val baseMod = if (focusRequester != null) modifier.focusRequester(focusRequester) else modifier
    Box(
        modifier = baseMod
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .controlSurface(bg, borderColor, isFocused)
            .onFocusChanged {
                isFocused = it.hasFocus
                onPillFocusChanged?.invoke(it.hasFocus)
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 13.sp,
            fontWeight = if (isFocused || selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun PlexMetadataTag(text: String, tint: Color = PlexTextMuted) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .border(1.dp, tint.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            color = tint,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlexDoubleRingCard(
    modifier: Modifier = Modifier,
    onFocused: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
    content: @Composable (focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var okDownArmed by remember { mutableStateOf(false) }
    var longPressConsumed by remember { mutableStateOf(false) }
    var menuKeyArmed by remember { mutableStateOf(false) }
    var longPressJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnLongClick by rememberUpdatedState(onLongClick)

    fun cancelPendingKeys() {
        longPressJob?.cancel()
        longPressJob = null
        okDownArmed = false
        longPressConsumed = false
        menuKeyArmed = false
    }

    DisposableEffect(Unit) {
        onDispose { cancelPendingKeys() }
    }

    val palette = LocalDialbirdColors.current
    val onDarkVideo = LocalVideoOverlaySurface.current
    val motionEnabled = rememberMotionEnabled()
    val focusScale by animateFloatAsState(
        targetValue = if (focused && motionEnabled && !onDarkVideo) 1.022f else 1f,
        animationSpec = spring(dampingRatio = 0.82f, stiffness = 520f),
        label = "cardFocusScale",
    )
    val cardBg = if (onDarkVideo) {
        if (focused) palette.overlayCardFocused else palette.overlayCard
    } else {
        if (focused) palette.cardFocused else palette.card
    }
    val cardBorder = if (onDarkVideo) {
        if (focused) palette.focusRing else palette.overlayBorder
    } else {
        if (focused) palette.focusRing else palette.cardDivider
    }

    val channelOptionsLabel = stringResource(R.string.guide_channel_options)

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = focusScale
                scaleY = focusScale
            }
            .then(
                if (onLongClick != null) {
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
            .then(
                if (focused) {
                    Modifier
                        .border(2.dp, palette.focusRing, RoundedCornerShape(10.dp))
                        .padding(2.5.dp)
                } else {
                    Modifier.padding(2.5.dp)
                }
            )
            .clip(RoundedCornerShape(8.dp))
            .background(cardBg)
            .border(1.dp, cardBorder, RoundedCornerShape(8.dp))
            .onFocusChanged {
                focused = it.hasFocus
                if (!it.hasFocus) cancelPendingKeys()
                if (it.hasFocus) onFocused()
            }
            .onPreviewKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                val kc = native.keyCode
                if (currentOnLongClick != null && (kc == KeyEvent.KEYCODE_MENU || kc == KeyEvent.KEYCODE_INFO)) {
                    return@onPreviewKeyEvent when (native.action) {
                        KeyEvent.ACTION_DOWN -> {
                            if (native.repeatCount == 0) menuKeyArmed = true
                            true
                        }
                        KeyEvent.ACTION_UP -> {
                            val fire = menuKeyArmed && !native.isCanceled
                            menuKeyArmed = false
                            if (fire) currentOnLongClick?.invoke()
                            true
                        }
                        else -> false
                    }
                }
                if (!isConfirmKey(kc)) return@onPreviewKeyEvent false
                when (native.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (native.repeatCount == 0) {
                            okDownArmed = true
                            longPressConsumed = false
                            longPressJob?.cancel()
                            longPressJob = if (currentOnLongClick != null) {
                                scope.launch {
                                    delay(560L)
                                    if (okDownArmed && !longPressConsumed) {
                                        longPressConsumed = true
                                        okDownArmed = false
                                        currentOnLongClick?.invoke()
                                    }
                                }
                            } else {
                                null
                            }
                        } else if (currentOnLongClick != null && okDownArmed && !longPressConsumed &&
                            (native.isLongPress || native.repeatCount >= 4)
                        ) {
                            longPressJob?.cancel()
                            longPressJob = null
                            longPressConsumed = true
                            okDownArmed = false
                            currentOnLongClick?.invoke()
                        }
                        true
                    }
                    KeyEvent.ACTION_UP -> {
                        longPressJob?.cancel()
                        longPressJob = null
                        val shouldClick = okDownArmed && !longPressConsumed && !native.isCanceled
                        okDownArmed = false
                        longPressConsumed = false
                        if (shouldClick) currentOnClick()
                        true
                    }
                    else -> false
                }
            }
            .let { base ->
                if (onLongClick != null) {
                    base.combinedClickable(onClick = onClick, onLongClick = onLongClick)
                } else {
                    base.clickable(onClick = onClick)
                }
            }
    ) {
        content(focused)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlexInfoCard(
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
            .clip(RoundedCornerShape(12.dp))
            .background(PlexCardSurface)
            .border(1.dp, PlexCardDivider, RoundedCornerShape(12.dp))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(text = title, color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(text = body, color = PlexTextMuted, fontSize = 13.sp, lineHeight = bodyLineHeight)
        if ((actionLabel != null && onAction != null) || (secondaryActionLabel != null && onSecondaryAction != null)) {
            Spacer(modifier = Modifier.height(2.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (actionLabel != null && onAction != null) {
                    PlexActionPill(
                        label = actionLabel,
                        selected = true,
                        accentTint = PlexGold,
                        focusRequester = actionFocusRequester,
                        onClick = onAction,
                    )
                }
                if (secondaryActionLabel != null && onSecondaryAction != null) {
                    PlexActionPill(
                        label = secondaryActionLabel,
                        onClick = onSecondaryAction,
                    )
                }
            }
        }
    }
}

@Composable
fun PlexFavoritePill(
    isFavorite: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val palette = LocalDialbirdColors.current
    val fill = if (focused) PlexWhite else if (isFavorite) PlexAccentText.copy(alpha = 0.17f) else PlexPillIdle
    val outline = if (focused) PlexWhite else if (isFavorite) PlexAccentText else PlexBorderSubtle
    val focusedTint = if (palette.isDark) Color(0xFF0A110E) else palette.onAccent
    val favoriteDesc = stringResource(R.string.a11y_favorite_channel)
    Box(
        modifier = Modifier
            .size(48.dp)
            .semantics { contentDescription = favoriteDesc }
            .clip(RoundedCornerShape(8.dp))
            .controlSurface(fill, outline, focused)
            .onFocusChanged { focused = it.hasFocus }
            .toggleable(value = isFavorite, role = Role.Checkbox, onValueChange = { onClick() }),
        contentAlignment = Alignment.Center,
    ) {
        PlexFavoriteStarGlyph(
            filled = isFavorite,
            tint = if (focused) focusedTint else if (isFavorite) PlexAccentText else PlexTextMuted,
            size = 18.dp,
        )
    }
}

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
                .verticalScroll(rememberScrollState())
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(14.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.guide_ext_warning_title), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(
                text = stringResource(R.string.guide_ext_warning_body),
                color = PlexTextMuted,
                fontSize = 13.sp,
                lineHeight = bodyLineHeight,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            ) {
                PlexActionPill(stringResource(R.string.common_cancel), selected = false, focusRequester = cancelFocus, onClick = onCancel)
                PlexActionPill(stringResource(R.string.common_continue), selected = true, accentTint = PlexGold, onClick = onContinue)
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
    onToggleHidden: () -> Unit,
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
    onSetBackupChannelId: ((String?) -> Unit)? = null,
    onOpenExternal: () -> Unit,
    onDismiss: () -> Unit,
) {
    val decMode = pref?.preferredVideoDecoder?.takeIf { it != "AUTO" }?.let { VideoDecoderMode.fromString(it) }
    val audioMode = pref?.preferredAudioMode?.takeIf { it != "AUTO" }?.let { AudioOutputMode.fromString(it) }
    val curAudioOffset = pref?.audioOffsetMs ?: 0
    val curOffset = pref?.epgOffsetMinutes ?: 0
    val effectiveTitle = currentCustomTitle?.trim()?.takeIf { it.isNotEmpty() } ?: channel.title
    val effectiveGroup = currentCustomGroup?.trim()?.takeIf { it.isNotEmpty() } ?: channel.bucket
    var customTitleDraft by remember(channel.channelId, currentCustomTitle) { mutableStateOf(currentCustomTitle.orEmpty()) }
    var customGroupDraft by remember(channel.channelId, currentCustomGroup) { mutableStateOf(currentCustomGroup.orEmpty()) }
    var customTvgDraft by remember(channel.channelId, pref?.customEpgTvgId) { mutableStateOf(pref?.customEpgTvgId.orEmpty()) }
    var epgSearchQuery by remember(channel.channelId) { mutableStateOf("") }
    var epgOptions by remember(channel.channelId) { mutableStateOf<List<EpgChannelOption>>(emptyList()) }
    var isSearchingEpg by remember(channel.channelId) { mutableStateOf(false) }
    var showManualTvgInput by remember(channel.channelId) { mutableStateOf(false) }
    var backupSearchQuery by remember(channel.channelId) { mutableStateOf("") }
    var showBackupPicker by remember(channel.channelId) { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    var showExternalWarning by remember(channel.channelId) { mutableStateOf(false) }

    if (onSetCustomEpgTvgId != null && onSearchEpgChannels != null) {
        LaunchedEffect(channel.channelId, epgSearchQuery, onSearchEpgChannels) {
            isSearchingEpg = true
            if (epgSearchQuery.isNotBlank()) delay(180L)
            val hits = try {
                onSearchEpgChannels(epgSearchQuery.trim())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            epgOptions = hits
            isSearchingEpg = false
        }
    }

    AdaptiveDialog(
        onDismissRequest = {
            if (showExternalWarning) showExternalWarning = false else onDismiss()
        },
        maxWidth = 540.dp,
    ) {
        if (showExternalWarning) {
            ExternalPlayerWarningContent(
                onCancel = { showExternalWarning = false },
                onContinue = {
                    showExternalWarning = false
                    onAcknowledgeExternalWarning()
                    onOpenExternal()
                    onDismiss()
                },
            )
            return@AdaptiveDialog
        }
        LaunchedEffect(channel.channelId) { runCatching { firstFocus.requestFocus() } }
        CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .clip(RoundedCornerShape(14.dp))
                    .background(PlexCardSurface)
                    .border(1.dp, PlexBorderSubtle, RoundedCornerShape(14.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ChannelBadgeOrLogo(channel, size = 38.dp)
                        Column {
                            Text(effectiveTitle, color = PlexWhite, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val displayEffectiveGroup = DialbirdStringMappers.localizedBucketLabel(effectiveGroup)
                            val subtitle = if (effectiveTitle != channel.title) {
                                listOf(displayEffectiveGroup, channel.title).filter { it.isNotBlank() }.joinToString(" · ")
                            } else {
                                displayEffectiveGroup
                            }
                            Text(subtitle, color = PlexTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss)
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlexActionPill(
                        label = stringResource(if (isFavorite) R.string.guide_ctx_remove_favorite else R.string.guide_ctx_add_favorite),
                        selected = isFavorite,
                        accentTint = PlexGold,
                        focusRequester = firstFocus,
                        onClick = {
                            onToggleFavorite()
                            onDismiss()
                        },
                    )
                    PlexActionPill(
                        label = stringResource(R.string.guide_ctx_open_external),
                        onClick = {
                            if (hasAcknowledgedExternalWarning) {
                                onOpenExternal()
                                onDismiss()
                            } else {
                                showExternalWarning = true
                            }
                        },
                    )
                    PlexActionPill(
                        label = stringResource(if (pref?.hidden == true) R.string.guide_ctx_unhide_channel else R.string.guide_ctx_hide_channel),
                        accentTint = PlexRose,
                        onClick = {
                            onToggleHidden()
                            onDismiss()
                        },
                    )
                }

                if (onRenameChannel != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (!currentCustomTitle.isNullOrBlank()) {
                                stringResource(R.string.guide_ctx_rename_with_orig, channel.title)
                            } else {
                                stringResource(R.string.guide_ctx_rename_channel)
                            },
                            color = PlexTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        ClubhouseTextField(
                            value = customTitleDraft,
                            onValueChange = { customTitleDraft = it },
                            label = { Text(stringResource(R.string.guide_ctx_custom_channel_name), color = PlexTextMuted, fontSize = 12.sp) },
                            placeholder = { Text(channel.title, color = PlexTextSubtle, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PlexActionPill(stringResource(R.string.guide_ctx_save_name), selected = true, accentTint = PlexGold) {
                                val trimmed = customTitleDraft.trim()
                                onRenameChannel(trimmed.ifEmpty { null })
                            }
                            if (customTitleDraft.isNotBlank() || !currentCustomTitle.isNullOrBlank()) {
                                PlexActionPill(stringResource(R.string.guide_ctx_reset_name)) {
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
                        stringResource(R.string.common_none)
                    } else {
                        DialbirdStringMappers.localizedBucketLabel(channel.bucket)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.guide_ctx_assign_group_default, defaultBucketDisplay),
                            color = PlexTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PlexActionPill(
                                label = stringResource(R.string.common_default),
                                selected = currentCustomGroup.isNullOrBlank(),
                            ) {
                                customGroupDraft = ""
                                onAssignCustomGroup(null)
                            }
                            groupOptions.forEach { groupName ->
                                PlexActionPill(
                                    label = DialbirdStringMappers.localizedBucketLabel(groupName),
                                    selected = currentCustomGroup.equals(groupName, ignoreCase = true),
                                    accentTint = PlexGold,
                                ) {
                                    customGroupDraft = groupName
                                    onAssignCustomGroup(groupName)
                                }
                            }
                        }
                        ClubhouseTextField(
                            value = customGroupDraft,
                            onValueChange = { customGroupDraft = it },
                            label = { Text(stringResource(R.string.guide_ctx_custom_group_name), color = PlexTextMuted, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PlexActionPill(
                                label = stringResource(R.string.guide_ctx_assign_group),
                                selected = customGroupDraft.isNotBlank(),
                                accentTint = PlexGold,
                                enabled = customGroupDraft.isNotBlank(),
                            ) {
                                val trimmed = customGroupDraft.trim()
                                onAssignCustomGroup(trimmed.ifEmpty { null })
                            }
                            if (!currentCustomGroup.isNullOrBlank() || customGroupDraft.isNotBlank()) {
                                PlexActionPill(stringResource(R.string.guide_ctx_clear_group)) {
                                    customGroupDraft = ""
                                    onAssignCustomGroup(null)
                                }
                            }
                        }
                    }
                }

                if (onSetBackupChannelId != null) {
                    val activeBackupId = pref?.backupChannelId?.trim().orEmpty()
                    val activeBackupCh = remember(activeBackupId, backupCandidates) {
                        backupCandidates.firstOrNull { it.channelId == activeBackupId }
                    }
                    val rankedBackups = remember(channel, backupCandidates, backupSearchQuery) {
                        val q = backupSearchQuery.trim()
                        backupCandidates
                            .asSequence()
                            .filter { it.channelId != channel.channelId }
                            .filter { q.isEmpty() || it.title.contains(q, ignoreCase = true) || it.callSign.contains(q, ignoreCase = true) }
                            .sortedWith(
                                compareByDescending<ChannelEntity> {
                                    channel.canonicalKey.isNotBlank() && it.canonicalKey == channel.canonicalKey
                                }.thenByDescending {
                                    it.sourceId != channel.sourceId
                                }.thenBy { it.title }
                            )
                            .take(12)
                            .toList()
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (activeBackupCh != null) {
                                stringResource(R.string.guide_ctx_backup_active, activeBackupCh.title)
                            } else {
                                stringResource(R.string.guide_ctx_backup_auto)
                            },
                            color = PlexTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PlexActionPill(
                                label = stringResource(if (showBackupPicker) R.string.common_hide else R.string.guide_ctx_backup_choose),
                                selected = showBackupPicker,
                                accentTint = PlexGold,
                                enabled = backupCandidates.size > 1,
                            ) { showBackupPicker = !showBackupPicker }
                            if (activeBackupId.isNotEmpty()) {
                                PlexActionPill(stringResource(R.string.common_reset_default)) {
                                    onSetBackupChannelId(null)
                                }
                            }
                        }
                        if (showBackupPicker) {
                            ClubhouseTextField(
                                value = backupSearchQuery,
                                onValueChange = { backupSearchQuery = it },
                                label = { Text(stringResource(R.string.guide_ctx_backup_search), color = PlexTextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                rankedBackups.forEach { cand ->
                                    PlexActionPill(
                                        label = cand.title,
                                        selected = cand.channelId == activeBackupId,
                                        accentTint = PlexGold,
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
                    Text(stringResource(R.string.guide_ctx_per_channel_decoder), color = PlexTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PlexActionPill(stringResource(R.string.common_auto), selected = decMode == null) { onSetDecoderOverride(null) }
                        PlexActionPill(stringResource(VideoDecoderMode.HARDWARE.labelRes), selected = decMode == VideoDecoderMode.HARDWARE) { onSetDecoderOverride(VideoDecoderMode.HARDWARE) }
                        PlexActionPill(stringResource(VideoDecoderMode.SOFTWARE.labelRes), selected = decMode == VideoDecoderMode.SOFTWARE) { onSetDecoderOverride(VideoDecoderMode.SOFTWARE) }
                    }
                }

                if (onSetAudioModeOverride != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.guide_ctx_per_channel_audio), color = PlexTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PlexActionPill(stringResource(R.string.common_auto_global), selected = audioMode == null) { onSetAudioModeOverride(null) }
                            AudioOutputMode.entries.filter { it != AudioOutputMode.AUTO }.forEach { mode ->
                                PlexActionPill(stringResource(mode.labelRes), selected = audioMode == mode, accentTint = PlexGold) {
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
                                stringResource(R.string.guide_ctx_per_channel_audio_sync_global)
                            } else {
                                stringResource(R.string.guide_ctx_per_channel_audio_sync_ms, curAudioOffset)
                            },
                            color = PlexTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(-200, -100, -50, 0, 50, 100, 200).forEach { ms ->
                                val lbl = when {
                                    ms == 0 -> stringResource(R.string.common_global)
                                    ms > 0 -> stringResource(R.string.common_ms_plus_short, ms)
                                    else -> stringResource(R.string.common_ms_short, ms)
                                }
                                PlexActionPill(lbl, selected = curAudioOffset == ms, accentTint = PlexGold) {
                                    onSetAudioOffsetMs(ms)
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.guide_ctx_epg_offset_min, curOffset), color = PlexTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(-60, -30, 0, 30, 60).forEach { m ->
                            val lbl = if (m > 0) stringResource(R.string.common_minutes_plus_short, m) else stringResource(R.string.common_minutes_short, m)
                            PlexActionPill(lbl, selected = curOffset == m, accentTint = PlexGold) { onSetEpgOffset(m) }
                        }
                    }
                }

                if (onSetCustomEpgTvgId != null) {
                    val activeCustomTvg = pref?.customEpgTvgId?.trim().orEmpty()
                    val effectiveTvgId = activeCustomTvg.ifEmpty { channel.tvgId.trim() }
                    val noneLower = stringResource(R.string.common_none_lower)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (onSearchEpgChannels != null) {
                                stringResource(R.string.guide_ctx_epg_picker_active, effectiveTvgId.ifBlank { noneLower })
                            } else {
                                stringResource(R.string.guide_ctx_manual_tvgid_default, channel.tvgId.ifBlank { noneLower })
                            },
                            color = PlexTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (onSearchEpgChannels != null) {
                            ClubhouseTextField(
                                value = epgSearchQuery,
                                onValueChange = { epgSearchQuery = it },
                                label = { Text(stringResource(R.string.guide_ctx_search_epg_channels), color = PlexTextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val quickSeed = remember(channel.channelId, channel.callSign, channel.network, channel.title) {
                                channel.callSign.ifBlank { channel.network.ifBlank { channel.title.take(18) } }.trim()
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (epgSearchQuery.isBlank() && quickSeed.isNotBlank()) {
                                    PlexActionPill(stringResource(R.string.guide_ctx_find_seed, quickSeed)) {
                                        epgSearchQuery = quickSeed
                                    }
                                }
                                if (epgSearchQuery.isNotBlank()) {
                                    PlexActionPill(stringResource(R.string.guide_ctx_clear_search)) {
                                        epgSearchQuery = ""
                                    }
                                }
                                if (activeCustomTvg.isNotEmpty() || customTvgDraft.isNotBlank()) {
                                    PlexActionPill(stringResource(R.string.common_reset_default)) {
                                        customTvgDraft = ""
                                        onSetCustomEpgTvgId("")
                                    }
                                }
                                PlexActionPill(
                                    label = stringResource(if (showManualTvgInput) R.string.guide_ctx_hide_manual_tvgid else R.string.guide_ctx_manual_tvgid),
                                    selected = showManualTvgInput,
                                ) {
                                    showManualTvgInput = !showManualTvgInput
                                }
                            }
                            when {
                                isSearchingEpg && epgOptions.isEmpty() -> {
                                    Text(stringResource(R.string.guide_ctx_searching_epg), color = PlexTextMuted, fontSize = 12.sp)
                                }
                                epgOptions.isEmpty() -> {
                                    Text(
                                        stringResource(R.string.guide_ctx_no_epg_matches),
                                        color = PlexTextMuted,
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
                                                stringResource(R.string.guide_ctx_showing_epg_matches, displayed.size, epgOptions.size),
                                                color = PlexTextSubtle,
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
                                    label = { Text(stringResource(R.string.guide_ctx_custom_tvgid_label), color = PlexTextMuted, fontSize = 12.sp) },
                                    singleLine = true,
                                    forceLtr = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    PlexActionPill(stringResource(R.string.guide_ctx_apply_epg_id), selected = true, accentTint = PlexGold) {
                                        onSetCustomEpgTvgId(customTvgDraft.trim())
                                    }
                                }
                            }
                        } else {
                            ClubhouseTextField(
                                value = customTvgDraft,
                                onValueChange = { customTvgDraft = it },
                                label = { Text(stringResource(R.string.guide_ctx_custom_tvgid_label), color = PlexTextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                forceLtr = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PlexActionPill(stringResource(R.string.guide_ctx_apply_epg_id), selected = true, accentTint = PlexGold) {
                                    onSetCustomEpgTvgId(customTvgDraft.trim())
                                }
                                if (customTvgDraft.isNotBlank() || !pref?.customEpgTvgId.isNullOrBlank()) {
                                    PlexActionPill(stringResource(R.string.common_reset_default)) {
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(borderWidth, borderColor, RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.hasFocus }
            .clickable(role = Role.Button, onClick = onClick)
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
