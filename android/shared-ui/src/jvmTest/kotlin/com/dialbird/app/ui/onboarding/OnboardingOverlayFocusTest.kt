package com.dialbird.app.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.resolveOnboardingSteps
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class OnboardingOverlayFocusTest {
    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Test
    fun privacyCloseRestoresItsButtonInsteadOfGetStarted() = verifyDismissal(
        OnboardingStepKind.WELCOME,
        initial = Res.string.onboarding_get_started,
        trigger = Res.string.common_privacy_policy,
        dismiss = Res.string.common_close,
    )

    @Test
    fun cancellingAnM3uDraftRestoresItsButtonInsteadOfQrSetup() = verifyDismissal(
        OnboardingStepKind.PLAYLIST,
        initial = Res.string.onboarding_scan_qr,
        trigger = Res.string.onboarding_add_m3u_tv,
        dismiss = Res.string.common_cancel,
    )

    private fun verifyDismissal(
        step: OnboardingStepKind,
        initial: StringResource,
        trigger: StringResource,
        dismiss: StringResource,
    ) = runDesktopComposeUiTest(width = 960, height = 540) {
        withTestDialbirdStore(channels = emptyList(), isTvDevice = true) { store, _ ->
            val modules = EnabledAppModules(iptvLive = true)
            val start = resolveOnboardingSteps(modules).indexOf(step)
            assertTrue("Step is in the selected modules", start >= 0)
            val state = store.uiState.value.copy(
                isTvDevice = true,
                onboardingCompleted = false,
                onboardingInitialStep = start,
                enabledModules = modules,
                modulesConfigured = true,
                sources = emptyList(),
            )
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
                ) {
                    DialbirdAppTheme(locale = Locale.getDefault()) {
                        ProvidePlatformBackHost {
                            OnboardingScreen(state = state, viewModel = store)
                        }
                    }
                }
            }
            val default = onNodeWithText(label(initial))
            val opener = onNodeWithText(label(trigger))
            val close = onNodeWithText(label(dismiss))
            default.assertIsFocused()
            opener.performScrollTo().requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            close.assertIsDisplayed().requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            close.assertDoesNotExist()
            // Let both deferred initial focus and dismissal restoration run.
            mainClock.advanceTimeBy(160)
            waitForIdle()
            opener.assertIsDisplayed().assertIsFocused()
            default.assertIsNotFocused()
        }
    }
}
