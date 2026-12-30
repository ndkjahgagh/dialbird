package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import com.dialbird.app.ui.theme.badgeColors
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.BreakIterator
import java.util.Locale
import com.dialbird.app.NavSection
import com.dialbird.app.ui.theme.LocalDialbirdSansFontFamily
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.Font

@Composable
fun rememberPlexSansFontFamily(): FontFamily {
    val reg = Font(Res.font.plex_sans_regular, FontWeight.Normal)
    val med = Font(Res.font.plex_sans_medium, FontWeight.Medium)
    val semi = Font(Res.font.plex_sans_semibold, FontWeight.SemiBold)
    val bold = Font(Res.font.plex_sans_bold, FontWeight.Bold)
    return remember(reg, med, semi, bold) { FontFamily(reg, med, semi, bold) }
}

private val BADGE_TOKEN_SPLIT_REGEX = Regex("""[\s\-_/|:·•]+""")

/**
 * Extracts a short, grapheme-safe badge label (up to [maxGraphemes]) without slicing across spaces,
 * combining diacritics (Arabic/Devanagari), or surrogate pairs.
 */
fun extractBadgeCode(raw: String, maxGraphemes: Int = 4, fallback: String = "TV"): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return fallback
    val words = trimmed.split(BADGE_TOKEN_SPLIT_REGEX).filter { it.isNotBlank() }
    val firstWord = words.firstOrNull().orEmpty()
    val firstWordGraphemes = takeGraphemes(firstWord, maxGraphemes + 1)
    val isShortAcronym = firstWord.isNotEmpty() &&
        firstWordGraphemes.length == firstWord.length &&
        firstWord.length in 2..maxGraphemes &&
        firstWord.any { it.isLetter() } &&
        firstWord.all { it.isUpperCase() || it.isDigit() }
    val candidate = when {
        words.size >= 2 && isShortAcronym -> firstWord
        words.size >= 2 -> words.take(maxGraphemes).joinToString("") { firstGrapheme(it) }
        else -> trimmed
    }
    return takeGraphemes(candidate, maxGraphemes).uppercase(Locale.ROOT).ifBlank { fallback }
}

private fun firstGrapheme(text: String): String = takeGraphemes(text, 1)

fun takeGraphemes(text: String, count: Int): String {
    if (text.isEmpty() || count <= 0) return ""
    val bi = BreakIterator.getCharacterInstance(Locale.ROOT)
    bi.setText(text)
    var end = bi.first()
    var seen = 0
    while (seen < count) {
        var next = bi.next()
        if (next == BreakIterator.DONE) break
        // Older desktop JDKs can split joined emoji, skin tones and country flags.
        while (next < text.length) {
            val before = text.codePointBefore(next)
            val after = text.codePointAt(next)
            val flagPair = before in 0x1F1E6..0x1F1FF && after in 0x1F1E6..0x1F1FF &&
                text.codePointCount(end, next) == 1
            if (!flagPair && before != 0x200D && after != 0x200D && after !in 0x1F3FB..0x1F3FF &&
                after !in 0xFE00..0xFE0F && after !in 0xE0020..0xE007F) break
            val following = bi.next()
            if (following == BreakIterator.DONE) break
            next = following
        }
        end = next
        seen++
    }
    return text.substring(0, end)
}

private val ALL_CHANNELS_ROW_Y = floatArrayOf(0.26f, 0.50f, 0.74f)

@Composable
fun LocalVectorBadge(
    code: String,
    primaryHex: String? = null,
    accentHex: String? = null,
    size: Dp = 44.dp,
) {
    val cleanCode = remember(code) { extractBadgeCode(code, maxGraphemes = 4, fallback = "TV") }
    val bgColor = remember(primaryHex, cleanCode) { parseHexColor(primaryHex) ?: defaultNetworkColor(cleanCode) }
    val explicitRing = remember(accentHex) { parseHexColor(accentHex) }
    val colors = remember(bgColor) { badgeColors(bgColor) }
    val density = LocalDensity.current
    // Size typography proportionally to the fixed badge box so 1.5x-2.0x fontScale never clips it.
    // Dp.toSp() already divides by fontScale, preserving exact dp height inside the badge.
    val badgeFontSize = with(density) {
        val ratio = if (cleanCode.length >= 4) 0.20f else 0.27f
        (size * ratio).toSp()
    }

    Box(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val radius = this.size.minDimension * 0.22f
                val corner = CornerRadius(radius, radius)
                val bgBrush = Brush.verticalGradient(
                    colors = listOf(
                        colors.top,
                        colors.bottom,
                    ),
                )
                val sw = if (explicitRing != null) {
                    (this.size.minDimension * 0.055f).coerceAtLeast(1.25.dp.toPx())
                } else {
                    1.dp.toPx()
                }
                val half = sw / 2f
                val insetRadius = (radius - half).coerceAtLeast(0f)
                val insetCorner = CornerRadius(insetRadius, insetRadius)
                val insetSize = Size(
                    (this.size.width - sw).coerceAtLeast(0f),
                    (this.size.height - sw).coerceAtLeast(0f),
                )
                val ringPaint = explicitRing?.copy(alpha = 0.88f) ?: Color.White.copy(alpha = 0.22f)
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    drawRoundRect(
                        brush = bgBrush,
                        cornerRadius = corner,
                    )
                    drawRoundRect(
                        color = ringPaint,
                        topLeft = Offset(half, half),
                        size = insetSize,
                        cornerRadius = insetCorner,
                        style = stroke,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = cleanCode,
            color = colors.ink,
            fontFamily = LocalDialbirdSansFontFamily.current ?: FontFamily.SansSerif,
            fontSize = badgeFontSize,
            fontWeight = FontWeight.Bold,
            letterSpacing = (-0.25).sp,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
fun DialbirdSectionIcon(
    section: NavSection,
    tint: Color,
    size: Dp = 20.dp,
    active: Boolean = false,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val stroke = Stroke(width = w * 0.105f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val duotoneFill = if (active) tint.copy(alpha = 0.20f) else Color.Transparent
                val cachedPath = when (section) {
                    NavSection.HOME -> Path().apply {
                        moveTo(w * 0.12f, h * 0.44f)
                        lineTo(w * 0.50f, h * 0.12f)
                        lineTo(w * 0.88f, h * 0.44f)
                        lineTo(w * 0.82f, h * 0.44f)
                        lineTo(w * 0.82f, h * 0.86f)
                        lineTo(w * 0.58f, h * 0.86f)
                        lineTo(w * 0.58f, h * 0.60f)
                        lineTo(w * 0.42f, h * 0.60f)
                        lineTo(w * 0.42f, h * 0.86f)
                        lineTo(w * 0.18f, h * 0.86f)
                        lineTo(w * 0.18f, h * 0.44f)
                        close()
                    }
                    NavSection.SPORTS -> Path().apply {
                        // Crisp championship trophy cup (eliminates star vs. Favorites star collision)
                        moveTo(w * 0.28f, h * 0.16f)
                        lineTo(w * 0.72f, h * 0.16f)
                        lineTo(w * 0.68f, h * 0.44f)
                        cubicTo(w * 0.66f, h * 0.58f, w * 0.58f, h * 0.65f, w * 0.50f, h * 0.65f)
                        cubicTo(w * 0.42f, h * 0.65f, w * 0.34f, h * 0.58f, w * 0.32f, h * 0.44f)
                        close()
                    }
                    NavSection.FAVORITES -> Path().apply {
                        moveTo(w * 0.50f, h * 0.84f)
                        cubicTo(w * 0.16f, h * 0.62f, w * 0.10f, h * 0.36f, w * 0.24f, h * 0.22f)
                        cubicTo(w * 0.35f, h * 0.12f, w * 0.48f, h * 0.20f, w * 0.50f, h * 0.31f)
                        cubicTo(w * 0.52f, h * 0.20f, w * 0.65f, h * 0.12f, w * 0.76f, h * 0.22f)
                        cubicTo(w * 0.90f, h * 0.36f, w * 0.84f, h * 0.62f, w * 0.50f, h * 0.84f)
                        close()
                    }
                    NavSection.VOD_LIBRARY -> Path().apply {
                        moveTo(w * 0.42f, h * 0.34f)
                        lineTo(w * 0.68f, h * 0.50f)
                        lineTo(w * 0.42f, h * 0.66f)
                        close()
                    }
                    else -> null
                }
                val sportsHandles = if (section == NavSection.SPORTS) {
                    Path().apply {
                        moveTo(w * 0.28f, h * 0.24f)
                        lineTo(w * 0.16f, h * 0.24f)
                        cubicTo(w * 0.12f, h * 0.40f, w * 0.18f, h * 0.48f, w * 0.31f, h * 0.48f)
                        moveTo(w * 0.72f, h * 0.24f)
                        lineTo(w * 0.84f, h * 0.24f)
                        cubicTo(w * 0.88f, h * 0.40f, w * 0.82f, h * 0.48f, w * 0.69f, h * 0.48f)
                    }
                } else null
                val gearTeeth = if (section == NavSection.SETTINGS) {
                    Array(6) { idx ->
                        val rad = Math.toRadians((idx * 60).toDouble())
                        val cos = kotlin.math.cos(rad)
                        val sin = kotlin.math.sin(rad)
                        Offset((w * 0.50 + cos * w * 0.27).toFloat(), (h * 0.50 + sin * h * 0.27).toFloat()) to
                            Offset((w * 0.50 + cos * w * 0.40).toFloat(), (h * 0.50 + sin * h * 0.40).toFloat())
                    }
                } else null
                onDrawBehind {
                    when (section) {
                        NavSection.HOME -> cachedPath?.let { house ->
                            if (active) drawPath(house, color = duotoneFill)
                            drawPath(house, tint, style = stroke)
                        }
                        NavSection.TV_GUIDE -> {
                            val cr = CornerRadius(w * 0.12f, w * 0.12f)
                            if (active) {
                                drawRoundRect(duotoneFill, Offset(w * 0.10f, h * 0.22f), Size(w * 0.80f, h * 0.54f), cr)
                            }
                            drawRoundRect(
                                color = tint,
                                topLeft = Offset(w * 0.10f, h * 0.22f),
                                size = Size(w * 0.80f, h * 0.54f),
                                cornerRadius = cr,
                                style = stroke,
                            )
                            drawLine(tint, Offset(w * 0.32f, h * 0.86f), Offset(w * 0.68f, h * 0.86f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                            drawLine(tint, Offset(w * 0.34f, h * 0.10f), Offset(w * 0.50f, h * 0.22f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                            drawLine(tint, Offset(w * 0.66f, h * 0.10f), Offset(w * 0.50f, h * 0.22f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                        }
                        NavSection.SPORTS -> {
                            cachedPath?.let { cup ->
                                if (active) drawPath(cup, color = duotoneFill)
                                drawPath(cup, color = tint, style = stroke)
                            }
                            sportsHandles?.let { drawPath(it, color = tint, style = stroke) }
                            drawLine(tint, Offset(w * 0.50f, h * 0.65f), Offset(w * 0.50f, h * 0.84f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                            drawLine(tint, Offset(w * 0.32f, h * 0.84f), Offset(w * 0.68f, h * 0.84f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                        }
                        NavSection.FAVORITES -> {
                            cachedPath?.let { heart ->
                                if (active) drawPath(heart, color = duotoneFill)
                                drawPath(heart, color = tint, style = stroke)
                            }
                        }
                        NavSection.ALL_CHANNELS -> {
                            val bulletX = if (isRtl) w * 0.82f else w * 0.18f
                            val lineStartX = if (isRtl) w * 0.14f else w * 0.34f
                            val lineEndX = if (isRtl) w * 0.66f else w * 0.86f
                            for (rowY in ALL_CHANNELS_ROW_Y) {
                                drawCircle(tint, radius = w * 0.06f, center = Offset(bulletX, h * rowY))
                                drawLine(tint, Offset(lineStartX, h * rowY), Offset(lineEndX, h * rowY), strokeWidth = stroke.width, cap = StrokeCap.Round)
                            }
                        }
                        NavSection.MULTI_VIEW -> {
                            val r = CornerRadius(w * 0.08f, w * 0.08f)
                            val q = Size(w * 0.33f, h * 0.33f)
                            if (active) {
                                drawRoundRect(duotoneFill, Offset(w * 0.12f, h * 0.12f), q, r)
                                drawRoundRect(duotoneFill, Offset(w * 0.55f, h * 0.12f), q, r)
                                drawRoundRect(duotoneFill, Offset(w * 0.12f, h * 0.55f), q, r)
                                drawRoundRect(duotoneFill, Offset(w * 0.55f, h * 0.55f), q, r)
                            }
                            drawRoundRect(tint, Offset(w * 0.12f, h * 0.12f), q, r, style = stroke)
                            drawRoundRect(tint, Offset(w * 0.55f, h * 0.12f), q, r, style = stroke)
                            drawRoundRect(tint, Offset(w * 0.12f, h * 0.55f), q, r, style = stroke)
                            drawRoundRect(tint, Offset(w * 0.55f, h * 0.55f), q, r, style = stroke)
                        }
                        NavSection.RECORDINGS -> {
                            val center = Offset(w / 2, h / 2)
                            if (active) drawCircle(duotoneFill, w * 0.37f, center)
                            drawCircle(tint, w * 0.37f, center, style = stroke)
                            drawCircle(tint, w * 0.17f, center)
                        }
                        NavSection.VOD_LIBRARY -> {
                            val cr = CornerRadius(w * 0.12f, w * 0.12f)
                            if (active) drawRoundRect(duotoneFill, Offset(w * 0.12f, h * 0.18f), Size(w * 0.76f, h * 0.64f), cr)
                            drawRoundRect(
                                color = tint,
                                topLeft = Offset(w * 0.12f, h * 0.18f),
                                size = Size(w * 0.76f, h * 0.64f),
                                cornerRadius = cr,
                                style = stroke,
                            )
                            cachedPath?.let { drawPath(it, color = tint) }
                        }
                        NavSection.LOCAL_LIBRARY -> {
                            val cr = CornerRadius(w * 0.10f, w * 0.10f)
                            if (active) drawRoundRect(duotoneFill, Offset(w * 0.12f, h * 0.28f), Size(w * 0.76f, h * 0.54f), cr)
                            drawRoundRect(
                                color = tint,
                                topLeft = Offset(w * 0.12f, h * 0.28f),
                                size = Size(w * 0.76f, h * 0.54f),
                                cornerRadius = cr,
                                style = stroke,
                            )
                            drawLine(
                                color = tint,
                                start = Offset(w * 0.14f, h * 0.28f),
                                end = Offset(w * 0.44f, h * 0.18f),
                                strokeWidth = stroke.width,
                                cap = StrokeCap.Round,
                            )
                        }
                        NavSection.SETTINGS -> {
                            val center = Offset(w * 0.50f, h * 0.50f)
                            if (active) drawCircle(duotoneFill, radius = w * 0.20f, center = center)
                            drawCircle(tint, radius = w * 0.20f, center = center, style = stroke)
                            gearTeeth?.forEach { (start, end) ->
                                drawLine(tint, start, end, strokeWidth = stroke.width, cap = StrokeCap.Round)
                            }
                        }
                    }
                }
            },
    )
}

@Composable
fun DialbirdCheckGlyph(tint: Color, size: Dp = 12.dp) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val stroke = Stroke(
                    width = (w * 0.16f).coerceAtLeast(1.4.dp.toPx()),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val check = Path().apply {
                    moveTo(w * 0.18f, h * 0.52f)
                    lineTo(w * 0.42f, h * 0.76f)
                    lineTo(w * 0.84f, h * 0.26f)
                }
                onDrawBehind {
                    drawPath(check, color = tint, style = stroke)
                }
            },
    )
}

@Composable
fun DialbirdMoreGlyph(tint: Color, size: Dp = 20.dp) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val r = w * 0.095f
                val cy = h * 0.50f
                val xs = floatArrayOf(w * 0.24f, w * 0.50f, w * 0.76f)
                onDrawBehind {
                    for (x in xs) {
                        drawCircle(tint, radius = r, center = Offset(x, cy))
                    }
                }
            },
    )
}

@Composable
fun DialbirdChevronGlyph(expanded: Boolean, tint: Color, size: Dp = 12.dp) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val stroke = Stroke(
                    width = (w * 0.15f).coerceAtLeast(1.3.dp.toPx()),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )
                val chevron = Path().apply {
                    if (expanded) {
                        moveTo(w * 0.20f, h * 0.64f)
                        lineTo(w * 0.50f, h * 0.34f)
                        lineTo(w * 0.80f, h * 0.64f)
                    } else {
                        moveTo(w * 0.20f, h * 0.36f)
                        lineTo(w * 0.50f, h * 0.66f)
                        lineTo(w * 0.80f, h * 0.36f)
                    }
                }
                onDrawBehind {
                    drawPath(chevron, color = tint, style = stroke)
                }
            },
    )
}

/** Play triangle stays strictly LTR across RTL locales per Material BiDi media guidelines. */
@Composable
fun DialbirdPlayGlyph(tint: Color, size: Dp = 18.dp) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val p = Path().apply {
                    moveTo(w * 0.24f, h * 0.16f)
                    lineTo(w * 0.84f, h * 0.50f)
                    lineTo(w * 0.24f, h * 0.84f)
                    close()
                }
                onDrawBehind {
                    drawPath(p, color = tint)
                }
            },
    )
}

@Composable
fun DialbirdPauseGlyph(tint: Color, size: Dp = 18.dp) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val cr = CornerRadius(w * 0.08f, w * 0.08f)
                onDrawBehind {
                    drawRoundRect(tint, Offset(w * 0.24f, h * 0.18f), Size(w * 0.19f, h * 0.64f), cr)
                    drawRoundRect(tint, Offset(w * 0.57f, h * 0.18f), Size(w * 0.19f, h * 0.64f), cr)
                }
            },
    )
}

@Composable
fun DialbirdFavoriteStarGlyph(filled: Boolean, tint: Color, size: Dp = 18.dp) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val star = Path().apply {
                    moveTo(w * 0.50f, h * 0.10f)
                    lineTo(w * 0.62f, h * 0.36f)
                    lineTo(w * 0.90f, h * 0.40f)
                    lineTo(w * 0.70f, h * 0.60f)
                    lineTo(w * 0.75f, h * 0.88f)
                    lineTo(w * 0.50f, h * 0.74f)
                    lineTo(w * 0.25f, h * 0.88f)
                    lineTo(w * 0.30f, h * 0.60f)
                    lineTo(w * 0.10f, h * 0.40f)
                    lineTo(w * 0.38f, h * 0.36f)
                    close()
                }
                val stroke = Stroke(width = (w * 0.10f).coerceAtLeast(1.dp.toPx()), cap = StrokeCap.Round, join = StrokeJoin.Round)
                onDrawBehind {
                    if (filled) {
                        drawPath(star, color = tint)
                    } else {
                        drawPath(star, color = tint, style = stroke)
                    }
                }
            },
    )
}

/** Crisp speaker glyph replacing Unicode emoji in Multi-View and audio indicators (UI-P2-07). */
@Composable
fun DialbirdSpeakerGlyph(tint: Color, size: Dp = 14.dp) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Spacer(
        modifier = Modifier
            .size(size)
            .graphicsLayer { scaleX = if (rtl) -1f else 1f }
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val body = Path().apply {
                    moveTo(w * 0.14f, h * 0.38f)
                    lineTo(w * 0.34f, h * 0.38f)
                    lineTo(w * 0.56f, h * 0.18f)
                    lineTo(w * 0.56f, h * 0.82f)
                    lineTo(w * 0.34f, h * 0.62f)
                    lineTo(w * 0.14f, h * 0.62f)
                    close()
                }
                val stroke = Stroke(width = (w * 0.10f).coerceAtLeast(1.dp.toPx()), cap = StrokeCap.Round)
                onDrawBehind {
                    drawPath(body, color = tint)
                    drawArc(
                        color = tint,
                        startAngle = -45f,
                        sweepAngle = 90f,
                        useCenter = false,
                        topLeft = Offset(w * 0.46f, h * 0.28f),
                        size = Size(w * 0.28f, h * 0.44f),
                        style = stroke,
                    )
                    drawArc(
                        color = tint,
                        startAngle = -50f,
                        sweepAngle = 100f,
                        useCenter = false,
                        topLeft = Offset(w * 0.48f, h * 0.14f),
                        size = Size(w * 0.42f, h * 0.72f),
                        style = stroke,
                    )
                }
            },
    )
}

/** Circular replay/catch-up glyph replacing raw Unicode arrows (UI-P2-07). */
@Composable
fun DialbirdReplayGlyph(tint: Color, size: Dp = 14.dp) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val stroke = Stroke(width = (w * 0.11f).coerceAtLeast(1.dp.toPx()), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.12f, h * 0.21f)
                    lineTo(w * 0.16f, h * 0.50f)
                    lineTo(w * 0.43f, h * 0.40f)
                }
                onDrawBehind {
                    drawArc(
                        color = tint,
                        startAngle = 180f,
                        sweepAngle = 270f,
                        useCenter = false,
                        topLeft = Offset(w * 0.16f, h * 0.16f),
                        size = Size(w * 0.68f, h * 0.68f),
                        style = stroke,
                    )
                    drawPath(arrow, color = tint, style = stroke)
                }
            },
    )
}

/**
 * Distinct non-color-only sync status shape indicator (UI-P1-08):
 * - Syncing: open double-arc ring
 * - Error: warning triangle
 * - Healthy: solid circle
 * - Idle: hollow ring
 */
@Composable
fun DialbirdSyncStatusGlyph(
    isSyncing: Boolean,
    hasError: Boolean,
    hasEnabledSources: Boolean,
    tint: Color,
    size: Dp = 10.dp,
) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val sw = (w * 0.18f).coerceAtLeast(1.dp.toPx())
                val half = sw / 2f
                val arcBounds = Size((w - sw).coerceAtLeast(0f), (h - sw).coerceAtLeast(0f))
                val arcOrigin = Offset(half, half)
                val stroke = Stroke(width = sw, cap = StrokeCap.Round)
                val tri = if (hasError && !isSyncing) {
                    Path().apply {
                        moveTo(w * 0.50f, h * 0.08f)
                        lineTo(w * 0.94f, h * 0.90f)
                        lineTo(w * 0.06f, h * 0.90f)
                        close()
                    }
                } else null
                onDrawBehind {
                    when {
                        isSyncing -> {
                            drawArc(tint, startAngle = -60f, sweepAngle = 140f, useCenter = false, topLeft = arcOrigin, size = arcBounds, style = stroke)
                            drawArc(tint, startAngle = 120f, sweepAngle = 140f, useCenter = false, topLeft = arcOrigin, size = arcBounds, style = stroke)
                        }
                        hasError -> {
                            tri?.let { drawPath(it, color = tint) }
                        }
                        hasEnabledSources -> {
                            drawCircle(color = tint, radius = w * 0.42f)
                        }
                        else -> {
                            drawCircle(color = tint, radius = (w * 0.48f - half).coerceAtLeast(0f), style = stroke)
                        }
                    }
                }
            },
    )
}

fun parseHexColor(hex: String?): Color? {
    val clean = hex?.trim()?.takeIf { it.startsWith("#") }?.substring(1) ?: return null
    val argbLong = when (clean.length) {
        3 -> {
            val r = clean[0]; val g = clean[1]; val b = clean[2]
            "FF$r$r$g$g$b$b".toLongOrNull(16) ?: return null
        }
        4 -> {
            val a = clean[0]; val r = clean[1]; val g = clean[2]; val b = clean[3]
            "$a$a$r$r$g$g$b$b".toLongOrNull(16) ?: return null
        }
        6 -> ("FF$clean").toLongOrNull(16) ?: return null
        8 -> clean.toLongOrNull(16) ?: return null
        else -> return null
    }
    return Color(argbLong.toInt())
}

private val GENERIC_BADGE_PALETTE = listOf(
    Color(0xFF1E3A8A),
    Color(0xFF0F4C81),
    Color(0xFF991B1B),
    Color(0xFF312E81),
    Color(0xFF065F46),
    Color(0xFF7C2D12),
    Color(0xFF4C1D95),
    Color(0xFF1E293B),
)

private fun defaultNetworkColor(code: String): Color = when {
    code.startsWith("FOX") || code == "FS1" || code == "FS2" -> Color(0xFF1E3A8A)
    code.startsWith("CBS") || code == "CBSS" -> Color(0xFF0F4C81)
    code.startsWith("ESPN") || code == "ABC" -> Color(0xFF991B1B)
    code.startsWith("NBC") || code == "NBCS" -> Color(0xFF312E81)
    code.startsWith("SEC") || code.startsWith("ACC") || code.startsWith("BTN") -> Color(0xFF7F1D1D)
    code == "TNT" || code == "TBS" -> Color(0xFF1F2937)
    code == "NFL" || code == "NBA" || code == "MLB" || code == "NHL" -> Color(0xFF0F172A)
    else -> GENERIC_BADGE_PALETTE[(code.hashCode() and 0x7FFFFFFF) % GENERIC_BADGE_PALETTE.size]
}
