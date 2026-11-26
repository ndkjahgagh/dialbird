package com.dialbird.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.NavSection
import com.dialbird.app.R

val PlexSansFontFamily = FontFamily(
    Font(R.font.plex_sans_regular, FontWeight.Normal),
    Font(R.font.plex_sans_medium, FontWeight.Medium),
    Font(R.font.plex_sans_semibold, FontWeight.SemiBold),
    Font(R.font.plex_sans_bold, FontWeight.Bold),
)

@Composable
fun LocalVectorBadge(
    code: String,
    primaryHex: String? = null,
    accentHex: String? = null,
    size: Dp = 44.dp,
) {
    val cleanCode = code.trim().uppercase().take(4).ifEmpty { "TV" }
    val bgColor = parseHexColor(primaryHex) ?: defaultNetworkColor(cleanCode)
    val ringColor = parseHexColor(accentHex) ?: Color(0xFFE5A00D)

    Box(
        modifier = Modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val radius = this.size.minDimension * 0.24f
            drawRoundRect(
                color = bgColor,
                cornerRadius = CornerRadius(radius, radius),
            )
            drawRoundRect(
                color = ringColor.copy(alpha = 0.85f),
                cornerRadius = CornerRadius(radius, radius),
                style = Stroke(width = 2.5f),
            )
        }
        Text(
            text = cleanCode,
            color = Color.White,
            fontFamily = PlexSansFontFamily,
            fontSize = if (cleanCode.length >= 4) 11.sp else 13.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

@Composable
fun PlexSectionIcon(
    section: NavSection,
    tint: Color,
    size: Dp = 20.dp,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.105f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (section) {
            NavSection.TV_GUIDE -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.10f, h * 0.22f),
                    size = Size(w * 0.80f, h * 0.54f),
                    cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.32f, h * 0.86f), Offset(w * 0.68f, h * 0.86f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.34f, h * 0.10f), Offset(w * 0.50f, h * 0.22f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.66f, h * 0.10f), Offset(w * 0.50f, h * 0.22f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
            NavSection.SPORTS -> {
                val p = Path().apply {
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
                drawPath(p, color = tint, style = stroke)
            }
            NavSection.FAVORITES -> {
                val heart = Path().apply {
                    moveTo(w * 0.50f, h * 0.84f)
                    cubicTo(w * 0.16f, h * 0.62f, w * 0.10f, h * 0.36f, w * 0.24f, h * 0.22f)
                    cubicTo(w * 0.35f, h * 0.12f, w * 0.48f, h * 0.20f, w * 0.50f, h * 0.31f)
                    cubicTo(w * 0.52f, h * 0.20f, w * 0.65f, h * 0.12f, w * 0.76f, h * 0.22f)
                    cubicTo(w * 0.90f, h * 0.36f, w * 0.84f, h * 0.62f, w * 0.50f, h * 0.84f)
                    close()
                }
                drawPath(heart, color = tint, style = stroke)
            }
            NavSection.ALL_CHANNELS -> {
                val bulletX = if (isRtl) w * 0.82f else w * 0.18f
                val lineStartX = if (isRtl) w * 0.14f else w * 0.34f
                val lineEndX = if (isRtl) w * 0.66f else w * 0.86f
                for (rowY in listOf(0.26f, 0.50f, 0.74f)) {
                    drawCircle(tint, radius = w * 0.06f, center = Offset(bulletX, h * rowY))
                    drawLine(tint, Offset(lineStartX, h * rowY), Offset(lineEndX, h * rowY), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
            }
            NavSection.MULTI_VIEW -> {
                val r = CornerRadius(w * 0.08f, w * 0.08f)
                val q = Size(w * 0.33f, h * 0.33f)
                drawRoundRect(tint, Offset(w * 0.12f, h * 0.12f), q, r, style = stroke)
                drawRoundRect(tint, Offset(w * 0.55f, h * 0.12f), q, r, style = stroke)
                drawRoundRect(tint, Offset(w * 0.12f, h * 0.55f), q, r, style = stroke)
                drawRoundRect(tint, Offset(w * 0.55f, h * 0.55f), q, r, style = stroke)
            }
            NavSection.RECORDINGS -> {
                val center = Offset(w / 2, h / 2)
                drawCircle(tint, w * 0.37f, center, style = stroke)
                drawCircle(tint, w * 0.17f, center)
            }
            NavSection.SETTINGS -> {
                drawCircle(tint, radius = w * 0.20f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                for (deg in 0 until 360 step 60) {
                    val rad = Math.toRadians(deg.toDouble())
                    val sx = (w * 0.50 + kotlin.math.cos(rad) * w * 0.27).toFloat()
                    val sy = (h * 0.50 + kotlin.math.sin(rad) * h * 0.27).toFloat()
                    val ex = (w * 0.50 + kotlin.math.cos(rad) * w * 0.40).toFloat()
                    val ey = (h * 0.50 + kotlin.math.sin(rad) * h * 0.40).toFloat()
                    drawLine(tint, Offset(sx, sy), Offset(ex, ey), strokeWidth = stroke.width, cap = StrokeCap.Round)
                }
            }
        }
    }
}

/** Play triangle stays strictly LTR across RTL locales per Material BiDi media guidelines. */
@Composable
fun PlexPlayGlyph(tint: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val p = Path().apply {
            moveTo(w * 0.24f, h * 0.16f)
            lineTo(w * 0.84f, h * 0.50f)
            lineTo(w * 0.24f, h * 0.84f)
            close()
        }
        drawPath(p, color = tint)
    }
}

@Composable
fun PlexPauseGlyph(tint: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        drawRoundRect(tint, Offset(w * 0.24f, h * 0.18f), Size(w * 0.19f, h * 0.64f), CornerRadius(3f, 3f))
        drawRoundRect(tint, Offset(w * 0.57f, h * 0.18f), Size(w * 0.19f, h * 0.64f), CornerRadius(3f, 3f))
    }
}

@Composable
fun PlexFavoriteStarGlyph(filled: Boolean, tint: Color, size: Dp = 18.dp) {
    Canvas(modifier = Modifier.size(size)) {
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
        if (filled) {
            drawPath(star, color = tint)
        } else {
            val stroke = Stroke(width = (w * 0.10f).coerceAtLeast(1.5f), cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawPath(star, color = tint, style = stroke)
        }
    }
}

fun parseHexColor(hex: String?): Color? {
    if (hex.isNullOrBlank()) return null
    return runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrNull()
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
