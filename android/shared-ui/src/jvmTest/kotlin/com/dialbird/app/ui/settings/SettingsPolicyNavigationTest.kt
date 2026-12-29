package com.dialbird.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class SettingsPolicyNavigationTest {
    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Composable
    private fun Host(
        tv: Boolean,
        scale: Float = 1f,
        mode: InputMode = InputMode.Keyboard,
        content: @Composable () -> Unit,
    ) {
        val input = remember(mode) {
            object : InputModeManager {
                override val inputMode = mode
                override fun requestInputMode(inputMode: InputMode) = true
            }
        }
        CompositionLocalProvider(
            LocalIsTvDevice provides tv,
            LocalInputModeManager provides input,
            LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
        ) {
            DialbirdAppTheme(locale = Locale.getDefault()) {
                CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                    ProvidePlatformBackHost { content() }
                }
            }
        }
    }

    @Test
    fun offlineFamilyPrivacyScrollsByKeyboardWithoutContactActions() =
        runDesktopComposeUiTest(width = 640, height = 420) {
            setContent { Host(tv = false) { FamilyPrivacy(onDismiss = {}) } }
            val body = onNode(hasScrollAction() and isFocusable())
            body.requestFocus().assertIsFocused()
            fun scrollValue() = body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            val start = scrollValue()
            body.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
            val down = scrollValue()
            assertTrue("Arrow Down must advance the policy text", down > start)
            body.performKeyInput { pressKey(Key.PageDown) }
            waitForIdle()
            assertTrue("Page Down must advance farther than one line", scrollValue() > down * 2)
            body.performKeyInput { pressKey(Key.PageUp) }
            waitForIdle()
            assertEquals(down, scrollValue(), 1f)
            body.performKeyInput { pressKey(Key.DirectionUp) }
            waitForIdle()
            assertEquals(start, scrollValue(), 1f)
            body.assertIsFocused()
            onAllNodes(hasClickAction()).assertCountEquals(1)
        }

    @Test
    fun licensePillsKeepVerticalDpadNavigationWhileTheListCanScrollBack() =
        runDesktopComposeUiTest(width = 442, height = 688) {
            setContent { Host(tv = true) { OpenSourceLicensesDialog(onDismiss = {}) } }
            val list = hasScrollToIndexAction()
            onNode(list).performScrollToKey("licenses_pills")
            val pill = hasClickAction() and hasAnyAncestor(list)
            val pills = onAllNodes(pill)
            val finalIndex = pills.fetchSemanticsNodes().lastIndex
            assertTrue(finalIndex > 0)
            pills[finalIndex].performScrollTo().requestFocus().assertIsFocused()
            waitForIdle()
            val focused = onNode(pill and isFocused())
            val lower = focused.fetchSemanticsNode().boundsInRoot.top
            val range = onNode(list).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue("The parent must have content above the pills", range.value() > 0)
            focused.performKeyInput { pressKey(Key.DirectionUp) }
            waitForIdle()
            val upper = focused.fetchSemanticsNode().boundsInRoot.top
            assertTrue("Arrow Up must move focus to the previous row of pills", upper < lower)
            focused.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
            assertEquals(lower, focused.fetchSemanticsNode().boundsInRoot.top, 1f)
        }

    @Test
    fun cloneDiscoveryAlwaysLeavesAnEnabledTvEscapeTarget() =
        runDesktopComposeUiTest(width = 960, height = 620) {
            val scans = List(2) { CompletableDeferred<Unit>() }
            var calls = 0
            var cancels = 0
            setContent {
                Host(tv = true) {
                    TvCloneImportDialog(
                        onDiscoverTvs = { scans[calls++].await(); emptyList() },
                        onPullAndImport = { _, _, _, _ -> error("Unexpected import") },
                        onDismiss = { cancels++ },
                    )
                }
            }
            val cancel = onNodeWithText(label(Res.string.common_cancel))
            val scan = onNodeWithText(label(Res.string.tv_clone_scan_lan))
            val scanning = onNodeWithText(label(Res.string.tv_clone_scanning))
            scanning.assertIsNotEnabled()
            cancel.assertIsFocused().assertIsEnabled()
            runOnIdle { scans[0].complete(Unit) }
            scan.assertIsEnabled().performScrollTo().requestFocus().assertIsFocused()
            scan.performKeyInput { pressKey(Key.Enter) }
            scanning.assertIsNotEnabled()
            cancel.assertIsFocused().assertIsEnabled()
            runOnIdle { scans[1].complete(Unit) }
            scan.assertIsEnabled()
            cancel.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            runOnIdle {
                assertEquals(2, calls)
                assertEquals(1, cancels)
            }
        }

    @Test
    fun compactClonePortUsesTheWholeLineAndExposesInvalidInput() =
        runDesktopComposeUiTest(width = 360, height = 560) {
            var imported = false
            setContent {
                Host(tv = false, scale = 2f, mode = InputMode.Touch) {
                    TvCloneImportDialog(
                        onDiscoverTvs = { emptyList() },
                        onPullAndImport = { _, _, _, _ -> imported = true; "unexpected" },
                        onDismiss = {},
                    )
                }
            }
            val fields = onAllNodes(hasSetTextAction())
            val host = fields[0].performScrollTo().fetchSemanticsNode()
            val port = fields[1].performScrollTo()
            val node = port.fetchSemanticsNode()
            assertEquals(host.size.width, node.size.width)
            assertEquals(node.size.height.toFloat(), node.boundsInWindow.height, 1f)
            port.performTextReplacement("65536")
            onNodeWithText(label(Res.string.tv_clone_import_confirm)).performClick()
            onNodeWithText(label(Res.string.tv_clone_err_invalid_port)).assertIsDisplayed()
            port.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
            runOnIdle { assertTrue(!imported) }
        }
}
