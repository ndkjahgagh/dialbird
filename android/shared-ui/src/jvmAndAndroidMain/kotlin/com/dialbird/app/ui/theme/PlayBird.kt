package com.dialbird.app.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/** Dialbird-Play.svg, 112-unit master. The eye and triangle reveal the underlying surface. */
private object PlayGeometry {
    val body = PathParser().parsePathString("M48 26.2C74 26.2 86 27.1 88.5 43.6L102.5 50.2Q106.8 52.4 102.6 55.2L88.8 62.2C88.6 84.8 83.2 89.9 50 89.9C15.5 89.9 10.6 84.4 10.6 58.9C10.6 33.4 15.2 26.2 48 26.2Z M36.3 48C36.3 43.8 39.8 41.8 43.4 44L61.3 54.7Q67.8 58.7 61.3 62.7L43.4 73.4C39.8 75.6 36.3 73.7 36.3 69.4Z M72.2 42.1a4.9 4.9 0 1 0 9.8 0a4.9 4.9 0 1 0-9.8 0Z").toPath().apply {
        fillType = PathFillType.EvenOdd
    }
    val antenna = PathParser().parsePathString("M11.6 18.9L32.5 31.8L22 7.6").toPath()
    val feet = PathParser().parsePathString("M34.5 87L28.7 104.7M21 101.1L30.9 96.4L38.6 101.4M63.4 87L69.6 104.7M60.1 101.6L66.7 96.4L77.1 101.3").toPath()
    val antennaStroke = Stroke(7f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val feetStroke = Stroke(6.2f, cap = StrokeCap.Round, join = StrokeJoin.Round)
}

@Composable
internal fun PlayBird(modifier: Modifier, description: String? = null) {
    val tint = if (LocalVideoOverlaySurface.current) CinemaGlassDarkPalette.accent else LocalDialbirdColors.current.accent
    val labeled = if (description == null) modifier else modifier.semantics {
        role = Role.Image
        contentDescription = description
    }
    Canvas(labeled) {
        val side = size.minDimension
        translate((size.width - side) / 2f, (size.height - side) / 2f) {
            scale(side / 112f, pivot = Offset.Zero) {
                drawPath(PlayGeometry.body, tint)
                drawPath(PlayGeometry.antenna, tint, style = PlayGeometry.antennaStroke)
                drawPath(PlayGeometry.feet, tint, style = PlayGeometry.feetStroke)
            }
        }
    }
}
