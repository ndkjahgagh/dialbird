package com.dialbird.app.ui

import android.content.pm.PackageManager
import android.os.Build
import android.view.KeyEvent
import androidx.compose.ui.test.*
import com.dialbird.app.NavSection
import com.dialbird.app.ui.multiview.MultiViewScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercise the full screen and platform dialog without depending on an upstream outage. */
class MultiViewInsetDeviceTest : DialogStoreDeviceFixture() {
    @Test
    fun failedInsetHasUnclippedActionsAndBackReturnsToTheSameTile() {
        val tv = instrumentation.targetContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        seed(groups = 3)
        val store = loadStore(tv, visible = 3)
        val catalog = store.uiState.value
        val state = catalog.copy(
            activeSection = NavSection.MULTI_VIEW,
            multiViewBudget = catalog.multiViewBudget.copy(
                maxConcurrentTiles = 2, isMultiViewSupported = true, allowedLayouts = listOf("PIP"),
            ),
            multiView = catalog.multiView.copy(
                layout = "PIP", tileChannels = catalog.visibleChannels.take(2),
                tileErrors = mapOf(1 to "offline"),
            ),
        )
        compose.runOnUiThread { store.mutableUiState.value = state }
        mount(tv, fontScale = 2f) { MultiViewScreen(state, store) }
        val failed = compose.onNode(hasContentDescription("offline", substring = true) and hasClickAction())
        val tile = failed.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val density = compose.activity.resources.displayMetrics.density
        // Measure against the activity's actual window bounds (decorView / WindowMetrics)
        // so edge-to-edge, cutout, or multi-window layouts match boundsInWindow() coordinates.
        val (windowW, windowH) = compose.runOnIdle {
            val decor = compose.activity.window.decorView
            when {
                decor.width > 0 && decor.height > 0 -> decor.width.toFloat() to decor.height.toFloat()
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    val bounds = compose.activity.windowManager.currentWindowMetrics.bounds
                    bounds.width().toFloat() to bounds.height().toFloat()
                }
                else -> {
                    val metrics = compose.activity.resources.displayMetrics
                    metrics.widthPixels.toFloat() to metrics.heightPixels.toFloat()
                }
            }
        }
        val smallestWidthDp = compose.activity.resources.configuration.smallestScreenWidthDp
        val widthDp = tile.width / density
        val heightDp = tile.height / density
        // Match the production contract in MultiViewLayout.kt: compact phones stay small,
        // while tablets/foldables size the PiP inset to 30%..45% width (<= 40% height) at 16:9.
        if (smallestWidthDp < 600 && !tv) {
            assertTrue("Expected a small phone inset $tile (${widthDp}x${heightDp}dp)", widthDp < 300f && heightDp < 240f)
        } else {
            val expectedW = maxOf(windowW * 0.30f, 120f * density).coerceAtMost(minOf(windowW * 0.45f, windowH * 0.40f * 16f / 9f))
            val expectedH = expectedW * 9f / 16f
            assertTrue("Inset $tile deviates from expected ${expectedW}x${expectedH}px",
                kotlin.math.abs(tile.width - expectedW) <= 4f && kotlin.math.abs(tile.height - expectedH) <= 4f)
            assertTrue("Inset exceeds 45% width or 40% height: $tile in ${windowW}x${windowH}",
                tile.width <= windowW * 0.45f + 2f && tile.height <= windowH * 0.40f + 2f)
        }
        val ratio = tile.width / tile.height
        assertEquals("PiP inset must stay 16:9 ($tile)", 16f / 9f, ratio, 0.03f)
        // Must sit cleanly inside the bottom-right corner with at least the 16dp edge margin (or 5% TV overscan).
        val minMarginX = if (tv) windowW * 0.05f else 16f * density
        val minMarginY = if (tv) windowH * 0.05f else 16f * density
        assertTrue("Inset right edge clipped or missing margin: $tile vs $windowW (minMargin=$minMarginX)",
            tile.right <= windowW - minMarginX + 2f && tile.left >= 0f)
        assertTrue("Inset bottom edge clipped or missing margin: $tile vs $windowH (minMargin=$minMarginY)",
            tile.bottom <= windowH - minMarginY + 2f && tile.top >= 0f)
        assertTrue("Inset smaller than touch target: $tile", tile.width >= 48f * density - 1f && tile.height >= 48f * density - 1f)
        fun key(code: Int) {
            instrumentation.sendKeyDownUpSync(code)
            compose.waitForIdle()
        }
        if (tv) {
            failed.requestFocus().assertIsFocused()
            key(KeyEvent.KEYCODE_DPAD_CENTER)
        } else {
            failed.performTouchInput { click() }
        }
        val dialog = hasAnyAncestor(isDialog())
        fun action(label: String): SemanticsNodeInteraction {
            val item = compose.onNode(dialog and hasText(label) and hasClickAction())
            val node = item.performScrollTo().assertIsEnabled().assertIsDisplayed().fetchSemanticsNode()
            assertEquals("$label clipped vertically", node.size.height.toFloat(), node.boundsInWindow.height, 1f)
            assertEquals("$label clipped horizontally", node.size.width.toFloat(), node.boundsInWindow.width, 1f)
            assertTrue("$label smaller than touch target", node.size.height >= 48f * density - 1)
            return item
        }
        val retry = action("Retry")
        if (tv) {
            retry.assertIsFocused()
            key(KeyEvent.KEYCODE_DPAD_DOWN)
        }
        val swap = action("Swap")
        if (tv) swap.assertIsFocused()
        key(KeyEvent.KEYCODE_BACK)
        compose.onNode(isDialog()).assertDoesNotExist()
        failed.assertIsDisplayed()
        if (tv) failed.assertIsFocused()
        assertEquals(0, store.uiState.value.multiView.primaryTileIndex)
        assertEquals(0, store.uiState.value.multiView.audioPlayingTileIndex)
    }
}
