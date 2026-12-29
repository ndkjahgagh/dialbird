package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.ProfileController
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_dismiss
import com.dialbird.shared.ui.generated.resources.parental_incorrect_pin
import com.dialbird.shared.ui.generated.resources.parental_try_again_seconds
import com.dialbird.shared.ui.generated.resources.parental_unlock
import com.dialbird.shared.ui.generated.resources.profiles_kids_exit_pin_title
import com.dialbird.shared.ui.generated.resources.profiles_picker_title
import com.dialbird.shared.ui.generated.resources.profiles_pin_prompt_title
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/** v3.4.3: D-17 mandatory startup picker and D-19 two-step Kids exit PIN flow. */
@OptIn(ExperimentalTestApi::class)
class V343ProfilePickerUiTest {

    // The JVM key-repeat tracker is process-wide. An earlier test whose Escape key-down closed a dialog (so no
    // handler saw the key-up) leaves Escape marked as held, and the next Escape press here would read as a repeat
    // and be ignored by the back dispatcher. Start every test from released keys.
    @Before
    fun releaseTrackedKeys() {
        resetJvmKeyRepeatState()
    }

    @Test
    fun lockedStartupPickerStaysOpenWithoutDismissAction() = runComposeUiTest {
        val adult = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Adult", pinHash = "pbkdf2_sha256:x")
        var dismissed = false
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        ProfilePickerDialog(
                            state = MainUiState(
                                activeProfile = ProfileController.lockedPlaceholderProfile(),
                                profiles = listOf(adult),
                                showProfilePicker = true,
                            ),
                            onSwitchProfile = { _, _, _ -> false },
                            onDismiss = { dismissed = true },
                        )
                    }
                }
            }
        }
        val pickerTitle = runBlocking { getString(Res.string.profiles_picker_title) }
        val dismissLabel = runBlocking { getString(Res.string.common_dismiss) }
        waitForIdle()
        onNodeWithText(pickerTitle).assertIsDisplayed()
        onNodeWithText("Adult").assertIsDisplayed()
        assertEquals(0, onAllNodesWithText(dismissLabel).fetchSemanticsNodes().size)
        assertFalse("single-profile auto-skip must not bypass the locked picker", dismissed)
    }

    @Test
    fun kidsExitToPinProfileAsksParentPinThenTargetPin() = runComposeUiTest {
        val admin = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Admin", pinHash = "pbkdf2_sha256:a")
        val mom = UserProfileEntity(id = "mom", name = "Mom", pinHash = "pbkdf2_sha256:m")
        val kids = UserProfileEntity(id = "kids", name = "Kids Room", isKidsProfile = true)
        val calls = mutableListOf<Triple<String, String?, String?>>()
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        ProfilePickerDialog(
                            state = MainUiState(
                                activeProfile = kids,
                                profiles = listOf(admin, mom, kids),
                                showProfilePicker = true,
                            ),
                            onSwitchProfile = { id, kidsExitPin, targetPin ->
                                calls += Triple(id, kidsExitPin, targetPin)
                                true
                            },
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        val kidsExitTitle = runBlocking { getString(Res.string.profiles_kids_exit_pin_title) }
        val targetTitle = runBlocking { getString(Res.string.profiles_pin_prompt_title) }
        val unlock = runBlocking { getString(Res.string.parental_unlock) }
        waitForIdle()
        onNodeWithText("Mom").performClick()
        waitForIdle()
        onNodeWithText(kidsExitTitle).assertIsDisplayed()
        onNode(hasSetTextAction()).performTextInput("1111")
        onNodeWithText(unlock).performClick()
        waitForIdle()
        assertEquals("step 1 alone must not switch", 0, calls.size)
        onNodeWithText(targetTitle).assertIsDisplayed()
        onNode(hasSetTextAction()).performTextInput("2222")
        onNodeWithText(unlock).performClick()
        waitForIdle()
        assertEquals(listOf(Triple("mom", "1111", "2222")), calls)
    }

    private val admin = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Admin", pinHash = "pbkdf2_sha256:a")
    private val mom = UserProfileEntity(id = "mom", name = "Mom", pinHash = "pbkdf2_sha256:m")
    private val kids = UserProfileEntity(id = "kids", name = "Kids Room", isKidsProfile = true)
    private val kidsState = MainUiState(activeProfile = kids, profiles = listOf(admin, mom, kids), showProfilePicker = true)

    @Test
    fun failedTargetPinStaysOnStepTwoWithInlineErrorAndBackReturnsToStepOne() = runComposeUiTest {
        val verified = mutableListOf<String>()
        val calls = mutableListOf<Triple<String, String?, String?>>()
        var finished = false
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        ProfileSwitchPinFlow(
                            state = kidsState,
                            target = mom,
                            onSwitchProfile = { id, k, t -> calls += Triple(id, k, t); false },
                            onSuccess = { finished = true },
                            onDismiss = {},
                            onVerifyKidsExitPin = { pin -> verified += pin; pin == "1111" },
                        )
                    }
                }
            }
        }
        val kidsExitTitle = runBlocking { getString(Res.string.profiles_kids_exit_pin_title) }
        val targetTitle = runBlocking { getString(Res.string.profiles_pin_prompt_title) }
        val unlock = runBlocking { getString(Res.string.parental_unlock) }
        val incorrect = runBlocking { getString(Res.string.parental_incorrect_pin) }
        waitForIdle()

        // A wrong step-1 PIN is reported on step 1 itself (and rendered exactly once, UI-SH-P2-05).
        onNode(hasSetTextAction()).performTextInput("2222")
        onNodeWithText(unlock).performClick()
        waitForIdle()
        onNodeWithText(kidsExitTitle).assertIsDisplayed()
        assertEquals(1, onAllNodesWithText(incorrect).fetchSemanticsNodes().size)

        onNode(hasSetTextAction()).performTextInput("1111")
        onNodeWithText(unlock).performClick()
        waitForIdle()
        onNodeWithText(targetTitle).assertIsDisplayed()
        assertEquals("a new step starts clean", 0, onAllNodesWithText(incorrect).fetchSemanticsNodes().size)

        // Step 2 fails: the target-PIN step and its inline error stay visible (rendered exactly once).
        onNode(hasSetTextAction()).performTextInput("9999")
        onNodeWithText(unlock).performClick()
        waitForIdle()
        onNodeWithText(targetTitle).assertIsDisplayed()
        assertEquals(1, onAllNodesWithText(incorrect).fetchSemanticsNodes().size)
        assertEquals(listOf(Triple("mom", "1111", "9999")), calls)
        assertEquals(listOf("2222", "1111"), verified)
        assertFalse(finished)

        // Back (Escape) on step 2 returns to step 1 instead of closing the flow.
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithText(kidsExitTitle).assertIsDisplayed()
    }

    @Test
    fun unverifiedStepOneRestartCarriesTheError() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        ProfileSwitchPinFlow(
                            state = kidsState,
                            target = mom,
                            onSwitchProfile = { _, _, _ -> false },
                            onSuccess = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        val kidsExitTitle = runBlocking { getString(Res.string.profiles_kids_exit_pin_title) }
        val unlock = runBlocking { getString(Res.string.parental_unlock) }
        val incorrect = runBlocking { getString(Res.string.parental_incorrect_pin) }
        waitForIdle()
        onNode(hasSetTextAction()).performTextInput("1111")
        onNodeWithText(unlock).performClick()
        waitForIdle()
        onNode(hasSetTextAction()).performTextInput("2222")
        onNodeWithText(unlock).performClick()
        waitForIdle()
        onNodeWithText(kidsExitTitle).assertIsDisplayed()
        assertEquals("the error survives the restart without duplicating", 1, onAllNodesWithText(incorrect).fetchSemanticsNodes().size)
    }

    @Test
    fun tvKeypadFocusMovesToTheActivePinEntryOnStepTwo() = runComposeUiTest {
        val calls = mutableListOf<Triple<String, String?, String?>>()
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        ProfileSwitchPinFlow(
                            state = kidsState,
                            target = mom,
                            onSwitchProfile = { id, parent, child -> calls += Triple(id, parent, child); true },
                            onSuccess = {},
                            onDismiss = {},
                            onVerifyKidsExitPin = { true },
                        )
                    }
                }
            }
        }
        val targetTitle = runBlocking { getString(Res.string.profiles_pin_prompt_title) }
        val unlock = runBlocking { getString(Res.string.parental_unlock) }
        waitForIdle()
        repeat(4) { onNode(hasText("1") and isFocusable()).performClick() }
        onNodeWithText(unlock).performClick()
        waitForIdle()
        onNodeWithText(targetTitle).assertIsDisplayed()
        onNode(hasText("1") and isFocusable()).assertIsFocused()
        repeat(4) { onNode(hasText("2") and isFocusable()).performClick() }
        waitForIdle()
        assertTrue(calls.isEmpty())
        onNodeWithText(unlock).performClick()
        waitForIdle()
        assertEquals(listOf(Triple("mom", "1111", "2222")), calls)
    }

    @Test
    fun lockoutCountdownIsShownInlineAndBlocksUnlock() = runComposeUiTest {
        mainClock.autoAdvance = false
        try {
            var calls = 0
            setContent {
                CompositionLocalProvider(LocalIsTvDevice provides false) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            ProfilePinPromptDialog(
                                title = "PIN",
                                subtitle = "Enter PIN",
                                onSubmitPin = { calls++; false },
                                onSuccess = {},
                                onDismiss = {},
                                lockoutSeconds = { 42 },
                            )
                        }
                    }
                }
            }
            val unlock = runBlocking { getString(Res.string.parental_unlock) }
            val countdown42 = runBlocking { getPluralString(Res.plurals.parental_try_again_seconds, 42, 42) }
            val countdown41 = runBlocking { getPluralString(Res.plurals.parental_try_again_seconds, 41, 41) }
            repeat(5) { mainClock.advanceTimeByFrame() }
            onNodeWithText(countdown42).assertIsDisplayed()
            onNode(hasSetTextAction()).performTextInput("1234")
            repeat(2) { mainClock.advanceTimeByFrame() }
            onNodeWithText(unlock).assertIsNotEnabled()
            mainClock.advanceTimeBy(1_000L)
            repeat(2) { mainClock.advanceTimeByFrame() }
            onNodeWithText(countdown41).assertIsDisplayed()
            assertEquals(0, calls)
        } finally {
            mainClock.autoAdvance = true
        }
    }
}
