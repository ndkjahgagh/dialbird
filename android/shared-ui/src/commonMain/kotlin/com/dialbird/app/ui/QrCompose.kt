package com.dialbird.app.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import com.dialbird.app.data.config.QrMatrix
import kotlin.math.roundToInt

/** Draw the whole, immutable QR with one cached path per matrix and measured size. */
@Composable
fun QrMatrixCanvas(
    matrix: QrMatrix,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val qr = remember(matrix) {
        Modifier.drawWithCache {
            val dark = Path()
            matrix.forEachQrRun(size.width.roundToInt(), size.height.roundToInt()) { left, top, right, bottom ->
                dark.addRect(Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()))
            }
            onDrawBehind {
                drawRect(Color.White)
                drawPath(dark, Color.Black)
            }
        }
    }
    Spacer(
        modifier.semantics {
            this.contentDescription = contentDescription
            role = Role.Image
        }.then(qr),
    )
}

private const val QUIET_MODULES = 4

/** Emit non-overlapping, half-open pixel rectangles, keeping narrow and wide targets square. */
internal fun QrMatrix.forEachQrRun(
    widthPx: Int,
    heightPx: Int,
    draw: (left: Int, top: Int, right: Int, bottom: Int) -> Unit,
) {
    val size = minOf(widthPx, heightPx)
    if (size <= 0 || width == 0 || height == 0) return

    // The encoder supplies an already scaled raster with variable padding. The first row of the
    // top-left finder spans seven modules, and the opposite finders mark the other two edges.
    var top = 0
    var left = 0
    while (top < height) {
        while (left < width && !this[left, top]) left++
        if (left < width) break
        left = 0
        top++
    }
    if (top == height) return
    var end = left
    while (end < width && this[end, top]) end++
    var right = width - 1
    while (!this[right, top]) right--
    var bottom = height - 1
    while (!this[left, bottom]) bottom--
    val pitch = (end - left) / 7
    val span = right - left + 1
    val modules = if (pitch > 0) span / pitch else 0
    val regular = modules in 21..177 && (modules - 21) % 4 == 0 &&
        end - left == 7 * pitch && span == modules * pitch && span == bottom - top + 1

    // Retain the original raster for non-standard input. Round shared edges once, so a dark
    // pixel is never expanded into its neighbour. A small target can have zero-width runs.
    val columns = if (regular) modules else width
    val rows = if (regular) modules else height
    val step = if (regular) pitch else 1
    val originX = if (regular) left else 0
    val originY = if (regular) top else 0
    val padded = modules + 2 * QUIET_MODULES
    val side = when {
        !regular -> size
        size >= padded -> (size / padded) * modules
        else -> (size * modules) / padded
    }
    val dx = (widthPx - side) / 2
    val dy = (heightPx - side) / 2
    fun xEdge(column: Int) = dx + (column * side + columns / 2) / columns
    fun yEdge(row: Int) = dy + (row * side + rows / 2) / rows
    for (row in 0 until rows) {
        val y = originY + row * step
        val y0 = yEdge(row)
        val y1 = yEdge(row + 1)
        if (y0 == y1) continue
        var column = 0
        while (column < columns) {
            if (!this[originX + column * step, y]) {
                column++
                continue
            }
            val start = column++
            while (column < columns && this[originX + column * step, y]) column++
            val x0 = xEdge(start)
            val x1 = xEdge(column)
            if (x0 < x1) draw(x0, y0, x1, y1)
        }
    }
}
