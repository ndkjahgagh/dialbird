package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class CustomSeedBootstrapOverlayTest {
    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Test
    fun longSetupErrorScrollsAndWrapsActionsAtDoubleText() = checkRecovery(tv = false)

    @Test
    fun tvRetryReceivesFocusAndLeavesRoomForOverscanAtDoubleText() = checkRecovery(tv = true)

    @Test
    fun tvRecoveryKeepsFivePercentOfEachEdgeClear() =
        checkRecovery(tv = true, width = 1280, height = 720)

    private fun checkRecovery(
        tv: Boolean,
        width: Int = 248,
        height: Int = 256,
    ) = runDesktopComposeUiTest(width = width, height = height) {
        val retryLabel = label(Res.string.common_retry)
        val continueLabel = label(Res.string.common_continue)
        val message = "Missing required channel list. ".repeat(20)
        var mandatory by mutableStateOf(false)
        var retries = 0
        var continuations = 0
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides tv) {
                DialbirdAppTheme(locale = Locale.getDefault()) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                        CustomSeedBootstrapOverlay(
                            pending = false,
                            error = message,
                            recoveryRequired = mandatory,
                            isTvDevice = tv,
                            onRetry = { retries++ },
                            onContinue = { continuations++ },
                        )
                    }
                }
            }
        }
        waitForIdle()
        val retry = onNodeWithText(retryLabel)
        val proceed = onNodeWithText(continueLabel)
        val viewport = onNode(hasScrollAction()).fetchSemanticsNode()
        val scroll = viewport.config[SemanticsProperties.VerticalScrollAxisRange]
        val horizontal = if (tv) maxOf(24f, width * 0.05f) else 16f
        val vertical = if (tv) maxOf(16f, height * 0.05f) else 12f
        val frame = viewport.boundsInWindow
        assertTrue("Panel exceeds horizontal safe bounds $frame", frame.left >= horizontal && frame.right <= width - horizontal)
        assertTrue("Panel exceeds vertical safe bounds $frame", frame.top >= vertical && frame.bottom <= height - vertical)
        assertTrue("The long message requires scrolling", scroll.maxValue() > 0f)
        onNodeWithText("Missing required channel list.", substring = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        if (tv) retry.assertIsFocused().assertIsDisplayed()
        proceed.performScrollTo()
        waitForIdle()
        assertTrue("Controls must be reachable below the error", scroll.value() > 0f)
        val controls = listOf(retry, proceed).map { target ->
            val node = target.assertIsDisplayed().assertHasClickAction()
                .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).fetchSemanticsNode()
            val bounds = node.boundsInWindow
            assertEquals(node.size.width.toFloat(), bounds.width, 1f)
            assertEquals(node.size.height.toFloat(), bounds.height, 1f)
            assertTrue("Horizontal safe margin for $bounds", bounds.left >= horizontal && bounds.right <= width - horizontal)
            assertTrue("Vertical safe margin for $bounds", bounds.top >= vertical && bounds.bottom <= height - vertical)
            bounds
        }
        if (width == 248) {
            assertTrue("Retry and Continue must wrap", controls.first().bottom < controls.last().top)
        }
        proceed.performClick()
        assertEquals(1, continuations)
        assertEquals(0, retries)
        runOnIdle { mandatory = true }
        proceed.assertDoesNotExist()
        retry.performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, retries)
        assertEquals(1, continuations)
    }
}
