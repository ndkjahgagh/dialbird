package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasScrollAction
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.source_lan_done_stop
import org.jetbrains.compose.resources.getString
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import com.dialbird.app.LanSetupUiState
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import org.junit.Test
import java.util.Locale
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LanSetupModalTest {
    @Test
    fun tvRemoteCanScrollToFingerprintAndReturnToDone() = runComposeUiTest {
        val fingerprint = List(32) { "AA" }.joinToString(":")
        val setup = LanSetupUiState(
            isActive = true,
            // Force overflow even with a tall desktop test viewport.
            url = "https://example.test/" + "segment/".repeat(130),
            pin = "123456",
            qrMatrix = LanOnboardingServer.generateQrMatrix("https://example.test/", 320),
            certificateFingerprint = fingerprint,
        )
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost { LanSetupModal(setup) {} }
                }
            }
        }
        waitForIdle()
        val done = onNodeWithText(getString(Res.string.source_lan_done_stop))
        done.assertIsFocused()
        val body = onNode(hasScrollAction())
        val code = onNodeWithText(fingerprint, substring = true, useUnmergedTree = true)
        code.assertIsNotDisplayed()
        done.performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        body.assertIsFocused()
        val range = body.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        while (range.value() < range.maxValue()) {
            val before = range.value()
            body.performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
            assertTrue(range.value() > before, "The remote should scroll until the body reaches its end")
        }
        code.assertIsDisplayed()
        body.performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        done.assertIsFocused()
    }
}
