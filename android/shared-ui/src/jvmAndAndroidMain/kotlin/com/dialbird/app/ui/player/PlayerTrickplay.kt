package com.dialbird.app.ui.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Precision
import com.dialbird.app.JellyfinTrickplayTileSpec
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.ui.collectAsStateMultiplatform
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val TRICKPLAY_MAX_DECODE_WIDTH_PX = 1920
internal const val TRICKPLAY_MAX_DECODE_HEIGHT_PX = 1080

internal fun formatPlaybackSpeed(speed: Float): String = when {
    abs(speed - 0.75f) < 0.02f -> "0.75x"
    abs(speed - 1.0f) < 0.02f -> "1.0x"
    abs(speed - 1.25f) < 0.02f -> "1.25x"
    abs(speed - 1.5f) < 0.02f -> "1.5x"
    abs(speed - 2.0f) < 0.02f -> "2.0x"
    else -> String.format(Locale.US, "%.2fx", speed)
}

/**
 * Computes bounded sprite-sheet decode pixel dimensions so multi-tile trickplay sheets
 * never allocate unbounded 20MB+ ARGB_8888 bitmaps while preserving per-tile UV geometry.
 */
internal fun computeTrickplayDecodeBoundsPx(
    tileSpec: JellyfinTrickplayTileSpec,
    renderedTileWidthPx: Int,
    renderedTileHeightPx: Int,
): Pair<Int, Int> {
    val cols = tileSpec.gridColumns.coerceAtLeast(1)
    val rows = tileSpec.gridRows.coerceAtLeast(1)
    val fallbackTileW = renderedTileWidthPx.coerceAtLeast(160)
    val fallbackTileH = renderedTileHeightPx.coerceAtLeast(90)
    val nominalTileW = tileSpec.tileWidthPx.takeIf { it > 0 } ?: fallbackTileW
    val nominalTileH = tileSpec.tileHeightPx.takeIf { it > 0 } ?: fallbackTileH
    val desiredTileW = minOf(nominalTileW, fallbackTileW)
    val desiredTileH = minOf(nominalTileH, fallbackTileH)
    val rawWidth = (desiredTileW.toLong() * cols).coerceAtLeast(1L)
    val rawHeight = (desiredTileH.toLong() * rows).coerceAtLeast(1L)
    val scale = minOf(
        1.0,
        TRICKPLAY_MAX_DECODE_WIDTH_PX.toDouble() / rawWidth.toDouble(),
        TRICKPLAY_MAX_DECODE_HEIGHT_PX.toDouble() / rawHeight.toDouble(),
    )
    val boundedWidth = (rawWidth * scale).roundToInt().coerceIn(1, TRICKPLAY_MAX_DECODE_WIDTH_PX)
    val boundedHeight = (rawHeight * scale).roundToInt().coerceIn(1, TRICKPLAY_MAX_DECODE_HEIGHT_PX)
    return boundedWidth to boundedHeight
}

/**
 * Produces a profile- and session-scoped SHA-256 memory cache key for trickplay frames/sheets,
 * avoiding raw token strings in cache keys while permitting same-session in-memory reuse.
 */
internal fun buildTrickplayMemoryCacheKey(
    imageUrl: String,
    sessionCacheScope: String,
    decodeWidthPx: Int,
    decodeHeightPx: Int,
): String {
    val payload = "${sessionCacheScope.length}:$sessionCacheScope|${imageUrl.length}:$imageUrl|${decodeWidthPx}x${decodeHeightPx}"
    val digest = PlatformCrypto.sha256(payload.encodeToByteArray())
        .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    return "trickplay:v1:$digest"
}

internal fun buildTrickplayImageRequest(
    platformCtx: PlatformContext,
    tileSpec: JellyfinTrickplayTileSpec,
    decodeWidthPx: Int,
    decodeHeightPx: Int,
    sessionCacheScope: String,
): ImageRequest {
    val privateFrame = tileSpec.sessionOnly
    val memoryKey = if (sessionCacheScope.isNotBlank()) {
        buildTrickplayMemoryCacheKey(
            imageUrl = tileSpec.imageUrl,
            sessionCacheScope = sessionCacheScope,
            decodeWidthPx = decodeWidthPx,
            decodeHeightPx = decodeHeightPx,
        )
    } else {
        null
    }
    return ImageRequest.Builder(platformCtx)
        .data(tileSpec.imageUrl)
        .size(decodeWidthPx, decodeHeightPx)
        .precision(Precision.EXACT)
        .scale(coil3.size.Scale.FIT)
        .apply {
            if (privateFrame) {
                // Keep private Plex tokens/thumbnails strictly out of persistent disk cache while
                // allowing scoped in-memory reuse within the active profile/session.
                diskCachePolicy(CachePolicy.DISABLED)
                memoryCachePolicy(if (memoryKey != null) CachePolicy.ENABLED else CachePolicy.DISABLED)
            }
            if (memoryKey != null) {
                memoryCacheKey(memoryKey)
            }
        }
        .build()
}

internal fun trickplayDestination(width: Float, height: Float, tileWidth: Int, tileHeight: Int): Size {
    if (tileWidth <= 0 || tileHeight <= 0) return Size(width, height)
    val scale = minOf(width / tileWidth, height / tileHeight)
    return Size(tileWidth * scale, tileHeight * scale)
}

private data class TrickplayFrame(val painter: Painter, val tile: JellyfinTrickplayTileSpec)

@Composable
internal fun JellyfinTrickplayTilePreview(
    tileSpec: JellyfinTrickplayTileSpec,
    imageLoader: ImageLoader,
    sessionCacheScope: String = "",
) {
    val platformCtx = LocalPlatformContext.current
    val density = LocalDensity.current
    val previewW = 160.dp
    val previewH = 90.dp
    val renderedTileWidthPx = with(density) { previewW.roundToPx() }
    val renderedTileHeightPx = with(density) { previewH.roundToPx() }
    val (decodeWidthPx, decodeHeightPx) = remember(
        tileSpec.tileWidthPx,
        tileSpec.tileHeightPx,
        tileSpec.gridColumns,
        tileSpec.gridRows,
        renderedTileWidthPx,
        renderedTileHeightPx,
    ) {
        computeTrickplayDecodeBoundsPx(
            tileSpec = tileSpec,
            renderedTileWidthPx = renderedTileWidthPx,
            renderedTileHeightPx = renderedTileHeightPx,
        )
    }
    // The slot stays mounted during debounce, loading and failure. Retain at most one
    // frame within the same authenticated playback session, never across titles/users.
    val privateFrame = tileSpec.sessionOnly
    val scope = sessionCacheScope.ifBlank { tileSpec.imageUrl }
    var previous by remember(scope, imageLoader, privateFrame) { mutableStateOf<TrickplayFrame?>(null) }
    var ready by remember(scope, tileSpec.imageUrl, privateFrame) { mutableStateOf(!privateFrame) }
    if (privateFrame) {
        LaunchedEffect(scope, tileSpec.imageUrl) {
            delay(130L)
            ready = true
        }
    }
    val current = if (ready) {
        val req = remember(platformCtx, tileSpec.imageUrl, privateFrame, decodeWidthPx, decodeHeightPx, scope) {
            buildTrickplayImageRequest(platformCtx, tileSpec, decodeWidthPx, decodeHeightPx, sessionCacheScope)
        }
        key(req, imageLoader) {
            val painter = rememberAsyncImagePainter(
                model = req,
                imageLoader = imageLoader,
                contentScale = ContentScale.Fit,
            )
            val state by painter.state.collectAsStateMultiplatform()
            (state as? AsyncImagePainter.State.Success)?.let { TrickplayFrame(it.painter, tileSpec) }
        }
    } else null
    if (current != null) SideEffect { previous = current }
    val frame = current ?: previous
    Box(
        modifier = Modifier
            .size(previewW, previewH)
            .clip(RoundedCornerShape(8.dp))
            .background(CinemaGlassDarkPalette.overlayPanel)
            .border(1.dp, PlayerAccent, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (frame == null) return@Box
        Canvas(Modifier.matchParentSize()) {
            val tile = frame.tile
            val cols = tile.gridColumns.coerceAtLeast(1)
            val rows = tile.gridRows.coerceAtLeast(1)
            if (tile.column !in 0 until cols || tile.row !in 0 until rows) return@Canvas
            val cell = trickplayDestination(size.width, size.height, tile.tileWidthPx, tile.tileHeightPx)
            val left = (size.width - cell.width) * 0.5f
            val top = (size.height - cell.height) * 0.5f
            // Crop in draw space. No sheet-sized layout node or per-step bitmap copy.
            clipRect(left, top, left + cell.width, top + cell.height) {
                translate(left - tile.column * cell.width, top - tile.row * cell.height) {
                    with(frame.painter) { draw(Size(cell.width * cols, cell.height * rows)) }
                }
            }
        }
    }
}