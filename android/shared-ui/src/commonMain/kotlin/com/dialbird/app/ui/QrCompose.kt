package com.dialbird.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import com.dialbird.app.data.config.QrMatrix
import kotlin.math.ceil

/** Renders a [QrMatrix] directly in multiplatform Compose without allocating platform Bitmaps. */
@Composable
fun QrMatrixCanvas(
    matrix: QrMatrix,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier.semantics {
            this.contentDescription = contentDescription
            role = Role.Image
        },
    ) {
        drawRect(color = Color.White)
        if (matrix.width <= 0 || matrix.height <= 0) return@Canvas
        val cellW = size.width / matrix.width.toFloat()
        val cellH = size.height / matrix.height.toFloat()
        val cellSize = Size(ceil(cellW), ceil(cellH))
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(x * cellW, y * cellH),
                        size = cellSize,
                    )
                }
            }
        }
    }
}
