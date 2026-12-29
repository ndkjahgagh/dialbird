package com.dialbird.app.ui

import kotlin.math.roundToInt
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performScrollToIndex
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.requestFocus
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainActivity
import com.dialbird.app.NavSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SourceEditorWindowTest {
    @get:Rule(order = 0) val restorePreferences = RestoreDialbirdPreferencesRule()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    @Test fun sourceEditorActionsFitTheActualActivitySafeAreaWhenFieldsScroll() {
        val model = compose.activityRule.scenario.enterPlayerForTest()
        val activity = compose.activity
        var isTv = false
        compose.runOnIdle {
            model.finishOnboarding()
            model.selectSection(NavSection.SETTINGS)
            isTv = model.uiState.value.isTvDevice
        }
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        ).performScrollToIndex(1)
        val pasteM3u = compose.onNode(hasText("Paste or import M3U") and hasClickAction())
        pasteM3u.performScrollTo()
        if (isTv) {
            // Collapse the overlaid 198.dp TV navigation rail by moving focus into Settings content first.
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            compose.waitForIdle()
            pasteM3u.requestFocus()
            compose.waitForIdle()
        }
        pasteM3u.performClick()
        val decor = activity.window.decorView
        // A keyboard from a previous activity can still be closing as this dialog opens.
        // This scrolling test compares field positions with the keyboard closed.
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.runOnIdle {
                ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        fun activitySafeArea(): Rect = compose.runOnIdle {
            val insetTypes = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            val inset = requireNotNull(ViewCompat.getRootWindowInsets(decor)).getInsets(insetTypes)
            val position = IntArray(2)
            decor.getLocationOnScreen(position)
            Rect(position[0] + inset.left, position[1] + inset.top,
                position[0] + decor.width - inset.right, position[1] + decor.height - inset.bottom)
        }
        fun actualBounds(label: String): Rect {
            compose.waitForIdle()
            val node = compose.onNodeWithText(label).fetchSemanticsNode()
            // positionOnScreen includes the native floating window's offset. boundsInWindow
            // alone cannot detect a full-screen measurement positioned below the status bar.
            val origin = node.positionOnScreen
            val left = origin.x.roundToInt()
            val top = origin.y.roundToInt()
            val rect = Rect(left, top, left + node.size.width, top + node.size.height)
            val safe = activitySafeArea()
            assertTrue("$label outside activity safe area $safe: $rect", safe.contains(rect))
            assertTrue("$label target is too short: $rect", rect.height() >= 48 * activity.resources.displayMetrics.density - 1)
            assertEquals("$label clipped vertically", node.size.height.toFloat(), node.boundsInWindow.height, 1f)
            assertEquals("$label clipped horizontally", node.size.width.toFloat(), node.boundsInWindow.width, 1f)
            return rect
        }
        fun assertSecureSourceWindow() {
            var focusedWindow: View? = null
            compose.waitUntil(timeoutMillis = 5_000L) {
                focusedWindow = compose.runOnIdle {
                    WindowInspector.getGlobalWindowViews().filter { it.hasWindowFocus() }.singleOrNull()
                }
                focusedWindow != null && focusedWindow !== decor
            }
            compose.runOnIdle {
                val window = checkNotNull(focusedWindow)
                assertTrue("Expected a separate editor window", window !== decor)
                val flags = (window.layoutParams as WindowManager.LayoutParams).flags
                assertTrue("Source credentials must be protected", flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
        }
        assertSecureSourceWindow()
        val labels = listOf("Cancel", "Save & Sync Source")
        val initial = labels.map(::actualBounds)
        compose.onNodeWithText("Advanced options").performScrollTo().performClick()
        compose.onNodeWithText("EPG Offset (min)").performScrollTo()
        assertEquals(initial, labels.map(::actualBounds))
        assertSecureSourceWindow()
    }
}
