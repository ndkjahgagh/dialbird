package com.dialbird.app.ui

import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.LanSetupUiState
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.ui.settings.LanSetupModal
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LanSetupRemoteDeviceTest {
    @get:Rule val compose = createComposeRule()

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun remoteCanReadCompleteFingerprintBeforeStoppingServer() {
        val code = List(32) { "A7" }.joinToString(":")
        val url = "https://example.test/"
        val setup = LanSetupUiState(
            isActive = true,
            url = url + "segment/".repeat(120),
            pin = "123456",
            qrMatrix = LanOnboardingServer.generateQrMatrix(url, 320),
            certificateFingerprint = code,
        )
        var dismissed = false
        compose.setTvContent {
            // TV layout alone does not switch a touchscreen emulator into D-pad mode.
            val input = LocalInputModeManager.current
            LaunchedEffect(input) { input.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                    ProvidePlatformBackHost { LanSetupModal(setup) { dismissed = true } }
                }
            }
        }
        fun press(key: Int) {
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(key)
            compose.waitForIdle()
        }
        val doneMatcher = hasText("Done / Stop Setup Server") and hasAnyAncestor(isDialog())
        val done = compose.onNode(doneMatcher)
        val fingerprint = compose.onNodeWithText(code, substring = true, useUnmergedTree = true)
        val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        // The scaffold waits for the dialog window and requests focus on a frame.
        // An idle host alone does not mean Android has focused its new window.
        compose.waitUntil(2_000L) {
            compose.onAllNodes(doneMatcher and isFocused()).fetchSemanticsNodes().isNotEmpty()
        }
        done.assertIsFocused()
        fingerprint.assertIsNotDisplayed()
        press(KeyEvent.KEYCODE_DPAD_UP)
        scroll.assertIsFocused()
        val range = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        while (range.value() < range.maxValue()) {
            val start = range.value()
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntil(2_000) { range.value() > start }
            scroll.assertIsFocused()
        }
        val node = fingerprint.assertIsDisplayed().fetchSemanticsNode()
        assertTrue("Fingerprint clipped", node.boundsInWindow.height >= node.size.height - 1)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        done.assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertTrue(dismissed) }
    }
}
