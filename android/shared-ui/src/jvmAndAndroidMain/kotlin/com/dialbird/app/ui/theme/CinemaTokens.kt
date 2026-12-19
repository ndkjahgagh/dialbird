package com.dialbird.app.ui.theme

import androidx.compose.ui.unit.dp

/**
 * Shared layout, radius, focus, and motion tokens for Dialbird's unified Cinema Glass design system.
 */
object CinemaTokens {
    // Spacing scale (4dp base grid)
    val SpaceBase = 4.dp
    val SpaceXs = 8.dp
    val SpaceSm = 12.dp
    val SpaceMd = 16.dp
    val SpaceLg = 24.dp
    val SpaceXl = 32.dp

    // Corner radii
    val RadiusTag = 4.dp
    val RadiusBadge = 6.dp
    val RadiusGuideCell = 8.dp
    val RadiusControl = 10.dp
    val RadiusCard = 12.dp
    val RadiusDialog = 16.dp

    // Focus affordance
    val FocusWidthCompact = 2.dp
    val FocusWidthTv = 2.5.dp
    const val FOCUS_SCALE_ARTWORK = 1.03f

    // Motion durations (ms)
    const val FOCUS_TRANSITION_MS = 120
    const val SCREEN_TRANSITION_MS = 180
    const val ARTWORK_TRANSITION_MS = 200
}
