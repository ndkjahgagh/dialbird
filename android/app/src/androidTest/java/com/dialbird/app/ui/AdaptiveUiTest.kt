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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.assertIsSelected
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastMiniControllerBar
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.ui.player.PlayerScreen
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** TV D-pad tests assume 1080p at 320 DPI, including the number of posters per row.
 * The override is confined to this composition and never changes global display settings. */
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
internal fun ComposeContentTestRule.setTvContent(content: @androidx.compose.runtime.Composable () -> Unit) {
    setContent {
        DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(960.dp, 540.dp))) {
            content()
        }
    }
}

class AdaptiveUiTest {
    @get:Rule(order = 0) val restorePreferences = RestoreDialbirdPreferencesRule()
    @get:Rule(order = 1) val compose = createComposeRule()

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun portraitPhoneFavoriteHandlesTouchThenKeyboard() {
        val selected = mutableStateOf(false)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(411.dp, 914.dp))) {
                val input = LocalInputModeManager.current
                LaunchedEffect(selected.value) {
                    if (selected.value) input.requestInputMode(InputMode.Keyboard)
                }
                DialbirdFavoritePill(selected.value) { selected.value = !selected.value }
            }
        }
        val favorite = compose.onNodeWithContentDescription("Favorite channel")
        favorite.assertIsOff().performTouchInput { click() }
        favorite.assertIsOn().requestFocus()
        favorite.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        favorite.assertIsOff()
    }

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

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun tvOnboardingAttachesItsPrimaryFocusButtonOnEachStep() {
        compose.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(input) { input.requestInputMode(InputMode.Keyboard) }
            val model = viewModel<MainViewModel>()
            OnboardingScreen(state = MainUiState(isTvDevice = true), viewModel = model.store)
        }
        // WELCOME -> MODULES -> MARKETS -> LEAGUES
        compose.onNodeWithText("Get Started").assertIsFocused().performClick()
        compose.onNodeWithText("Plex Media Server").assertIsFocused()
        compose.onNodeWithText("Continue").performClick()
        compose.onNode(hasSetTextAction()).assertIsFocused()
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Sports leagues").assertExists()
        // Empty league catalog falls back to the primary button.
        compose.onNodeWithText("Continue").assertIsFocused()
    }

    // The upgrade suite leaves its profiles and sources installed. Navigate the real
    // picker before driving the underlying page, without changing any profile locks.
    private fun enterRetainedFixtureIfNeeded() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("dialbird_prefs", 0)
        if (prefs.getInt("upgrade_fixture_origin", -1) != 394) return
        val ordinary = hasText("Ordinary") and hasClickAction() and hasAnyAncestor(isDialog())
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(ordinary).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithText("Guide").fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodes(ordinary).fetchSemanticsNodes().isNotEmpty()) {
            compose.onNode(ordinary).performScrollTo().performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodes(ordinary).fetchSemanticsNodes().isEmpty()
            }
        }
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
        enterRetainedFixtureIfNeeded()
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        ).performScrollToIndex(1)
        compose.onNodeWithText("Paste or import M3U").performScrollTo().performClick()
        val field = compose.onNode(hasSetTextAction() and hasText("Source Display Name"))
        field.performScrollTo().performTextReplacement("My stadium playlist")
        fun chooseType(name: String) {
            val option = compose.onNode(hasText(name) and hasClickAction() and hasAnyAncestor(isDialog()))
            option.performScrollTo().performClick()
            option.assertIsSelected()
        }
        chooseType("Xtream Codes")
        field.assertTextContains("My stadium playlist")
        chooseType("M3U playlist")
        for (step in listOf(700, 599, 840)) {
            compose.runOnIdle { width.value = step }
            field.assertTextContains("My stadium playlist")
        }
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test fun compactPhonePipHidesChromeAndCastMiniBarCoexistsWithBottomNav() {
        val showPlayerOverlay = mutableStateOf(false)
        val inPip = mutableStateOf(false)
        var capturedStore: com.dialbird.app.DialbirdStore? = null
        compose.setContent {
            val model = viewModel<MainViewModel>()
            capturedStore = model.store
            LaunchedEffect(model) {
                model.configureDeviceFormFactor(isTv = false, pipSupported = true)
                model.finishOnboarding()
                model.selectSection(NavSection.TV_GUIDE)
            }
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Box(Modifier.requiredSize(390.dp, 844.dp)) {
                    if (!showPlayerOverlay.value) {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                DialbirdRootApp(model)
                            }
                            ProvideAndroidPlatformUi(model) {
                                CastMiniControllerBar(
                                    castState = CastSessionUiState(
                                        isSupported = true,
                                        connectionState = CastConnectionState.CONNECTED,
                                        deviceName = "Living Room TV",
                                        activeTitle = "Night Game",
                                    ),
                                    onOpenRemote = {},
                                    onTogglePlayPause = {},
                                    onDisconnect = {},
                                )
                            }
                        }
                    } else {
                        ProvideAndroidPlatformUi(model) {
                            PlayerScreen(
                                viewModel = model.store,
                                state = MainUiState(
                                    isTvDevice = false,
                                    supportsHandheldPip = true,
                                    isInPictureInPictureMode = inPip.value,
                                    singlePlayer = ActivePlaybackState(
                                        isSinglePlayerOpen = true,
                                        title = "Live News",
                                    ),
                                ),
                            )
                        }
                    }
                }
            }
        }
        try {
            enterRetainedFixtureIfNeeded()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText("Guide").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Guide").assertIsDisplayed()
            compose.onNodeWithText("More").assertIsDisplayed()
            compose.onNodeWithText("Night Game").assertIsDisplayed()
            compose.onNodeWithContentDescription("Stop Casting").assertIsDisplayed()

            compose.runOnIdle { showPlayerOverlay.value = true }
            // On a compact phone the tools follow the transport controls in a scrollable row.
            compose.onNodeWithText("Lock controls").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("PiP").performScrollTo().assertIsDisplayed()

            compose.runOnIdle {
                inPip.value = true
                capturedStore?.setInPictureInPictureMode(true)
            }
            compose.waitForIdle()
            assertTrue(capturedStore!!.uiState.value.isInPictureInPictureMode)
            compose.onNodeWithText("PiP").assertDoesNotExist()
            compose.onNodeWithText("Lock controls").assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                inPip.value = false
                capturedStore?.setInPictureInPictureMode(false)
            }
        }
    }
}
