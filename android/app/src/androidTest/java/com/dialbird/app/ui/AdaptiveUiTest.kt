package com.dialbird.app.ui

import com.dialbird.app.ui.sports.BroadcastPickerDialog
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import com.dialbird.app.ui.onboarding.OnboardingScreen
import com.dialbird.app.MainUiState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import org.junit.Rule
import org.junit.Test

class AdaptiveUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun favoriteHasSpokenStateAndATouchSizedTarget() {
        val selected = mutableStateOf(false)
        compose.setContent { DialbirdFavoritePill(selected.value) { selected.value = !selected.value } }
        compose.onNodeWithContentDescription("Favorite channel")
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).assertIsOff().performClick().assertIsOn()
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun emptyBroadcastPickerFocusesCloseForKeyboardInput() {
        compose.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(input) { input.requestInputMode(InputMode.Keyboard) }
            BroadcastPickerDialog(
                title = "Game", feeds = emptyList(), recommendedIndex = 0, activeIndex = 0,
                onSelectFeed = {}, onDismiss = {},
            )
        }
        compose.onNodeWithText("Close").assertIsFocused()
    }

    @Test fun tvOnboardingAttachesItsPrimaryFocusButtonOnEachStep() {
        compose.setContent {
            val model = viewModel<MainViewModel>()
            OnboardingScreen(state = MainUiState(isTvDevice = true), viewModel = model)
        }
        compose.onNodeWithText("Get Started").performClick()
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Sports leagues").assertExists()
    }

    @Test fun sourceDraftSurvivesCompactAndExpandedBreakpoints() {
        val width = mutableStateOf(900)
        compose.setContent {
            val model = viewModel<MainViewModel>()
            LaunchedEffect(model) {
                model.configureDeviceFormFactor(isTv = false, pipSupported = false)
                model.finishOnboarding()
                model.selectSection(NavSection.SETTINGS)
            }
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(width.value.dp, 700.dp)) { DialbirdRootApp(model) }
            }
        }
        compose.onNodeWithText("Paste or import M3U").performScrollTo().performClick()
        val field = compose.onNode(hasSetTextAction() and hasText("Source Display Name"))
        field.performScrollTo().performTextReplacement("My stadium playlist")
        compose.onNodeWithText("Xtream Codes").performScrollTo().performClick()
        field.assertTextContains("My stadium playlist")
        compose.onNodeWithText("M3U playlist").performScrollTo().performClick()
        for (step in listOf(700, 599, 840)) {
            compose.runOnIdle { width.value = step }
            field.assertTextContains("My stadium playlist")
        }
        compose.onNodeWithText("Cancel").performClick()
    }
}
