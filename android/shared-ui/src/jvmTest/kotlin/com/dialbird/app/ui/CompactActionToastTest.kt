package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.dialbird.app.ToastAction
import com.dialbird.app.ToastState
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class CompactActionToastTest {
    @Test
    fun doubleTextKeepsTheMessageAndBothActionsReachableAboveCastAndNavigation() =
        runDesktopComposeUiTest(width = 320, height = 240) {
            val message = "Recording removed"
            val undo = "Undo"
            val dismiss = runBlocking { getString(Res.string.common_dismiss) }
            var actions = 0
            var dismissals = 0
            val action = ToastAction(undo) { actions++ }
            val active = MutableStateFlow<ToastState?>(ToastState(message, action))
            setContent {
                DialbirdAppTheme(locale = Locale.getDefault()) {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDensity provides Density(1f, fontScale = 2f),
                    ) {
                        ProvidePlatformBackHost {
                            DialbirdToastOverlay(
                                toastStateFlow = active,
                                isTvDevice = false,
                                onVideo = false,
                                showMiniCastBar = true,
                                showPhoneBottomBarGlobal = true,
                                onSetDismissPaused = {},
                                onInvokeAction = action.onAction,
                                onDismiss = { dismissals++ },
                            )
                        }
                    }
                }
            }
            val text = onNodeWithText(message).performScrollTo().assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val layout = layouts.single()
            val glyphs = message.indices.filterNot { message[it].isWhitespace() }.map(layout::getBoundingBox)
            val bounds = text.fetchSemanticsNode().boundsInWindow
            val end = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
            val visible = glyphs.count { it.left >= -1f && it.right <= bounds.width + 1f }
            val metrics = "Visible $visible/${glyphs.size}, end $end/${message.length}, " +
                "right=${glyphs.maxOf { it.right }}, bounds=$bounds"
            assertEquals(message, layout.layoutInput.text.text)
            assertEquals(metrics, message.length, end)
            assertEquals(metrics, glyphs.size, visible)
            assertFalse(
                "Toast size=${layout.size}, paragraph=${layout.multiParagraph.width}×${layout.multiParagraph.height}, " +
                    "lines=${layout.lineCount}, ellipsis=${(0 until layout.lineCount).any(layout::isLineEllipsized)}, " +
                    metrics,
                layout.hasVisualOverflow,
            )
            assertFalse((0 until layout.lineCount).any { layout.isLineEllipsized(it) })
            val body = text.fetchSemanticsNode()
            assertTrue(body.boundsInWindow.width >= 120f)
            assertEquals(body.size.height.toFloat(), body.boundsInWindow.height, 1f)

            for (name in listOf(undo, dismiss)) {
                val control = onNodeWithText(name).performScrollTo().assertIsDisplayed()
                    .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                val node = control.fetchSemanticsNode()
                assertEquals(name, node.size.width.toFloat(), node.boundsInWindow.width, 1f)
                assertEquals(name, node.size.height.toFloat(), node.boundsInWindow.height, 1f)
                assertTrue(name, node.boundsInWindow.bottom <= 240f - 136f)
                control.performClick()
            }
            assertEquals(1, actions)
            assertEquals(1, dismissals)
        }
}
