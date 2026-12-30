package com.dialbird.app.family

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.ui.theme.DialbirdAppTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
class FamilyEntryDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Before
    @After
    fun clearFamilyEntryTestPrefs() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.getSharedPreferences(TEST_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.deleteSharedPreferences(TEST_PREFS_NAME)
    }

    private fun mount(
        tv: Boolean = false,
        normalMode: Boolean = false,
        keyboardOnly: Boolean = false,
        isolatedPreferences: SharedPreferences? = null,
        light: Boolean = false,
        noDeviceCredential: Boolean = false,
    ) {
        compose.setContent {
            val base = LocalContext.current
            val context = remember(base) {
                object : ContextWrapper(base) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                        if (name == "family_access") {
                            isolatedPreferences ?: baseContext.getSharedPreferences(TEST_PREFS_NAME, mode)
                        } else baseContext.getSharedPreferences(name, mode)

                    override fun getNoBackupFilesDir() =
                        if (isolatedPreferences == null) baseContext.noBackupFilesDir
                        else java.io.File(cacheDir, "family-entry-empty-library")

                    // Emulate a TV with no system credential. The real parent challenge
                    // must still reject an incorrect answer and return to the library.
                    override fun getSystemService(name: String): Any? =
                        if (noDeviceCredential && name == Context.KEYGUARD_SERVICE) null
                        else super.getSystemService(name)
                }
            }
            val touch = !tv && !keyboardOnly
            val hostDevice = LocalConfiguration.current
            val device = remember(hostDevice, tv, touch) {
                Configuration(hostDevice).apply {
                    uiMode = if (tv && !normalMode) Configuration.UI_MODE_TYPE_TELEVISION else Configuration.UI_MODE_TYPE_NORMAL
                    touchscreen = if (touch) Configuration.TOUCHSCREEN_FINGER else Configuration.TOUCHSCREEN_NOTOUCH
                    navigation = if (tv) Configuration.NAVIGATION_DPAD else Configuration.NAVIGATION_NONAV
                    keyboard = if (tv) Configuration.KEYBOARD_NOKEYS else Configuration.KEYBOARD_QWERTY
                    hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO
                }
            }
            val hostInput = LocalInputModeManager.current
            val input = remember(hostInput, touch) {
                object : InputModeManager by hostInput {
                    override val inputMode = if (touch) InputMode.Touch else InputMode.Keyboard
                }
            }
            LaunchedEffect(hostInput) { if (!touch) hostInput.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(
                LocalContext provides context,
                LocalConfiguration provides device,
                com.dialbird.app.ui.theme.LocalIsTvDevice provides tv,
                LocalInputModeManager provides input,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = if (touch) 2f else 1f),
            ) {
                DialbirdAppTheme(palette = if (light) CinemaGlassLightPalette else CinemaGlassDarkPalette) {
                    Box(Modifier.requiredSize(320.dp, 350.dp)) {
                        // The host TV still has its own software keyboard even when
                        // we simulate a keyboard-only device. Let Compose focus the
                        // real field without starting the host's TV IME in that case.
                        InterceptPlatformTextInput(
                            interceptor = { request, next ->
                                if (keyboardOnly) awaitCancellation()
                                next.startInputMethod(request)
                            },
                        ) {
                            FamilyEntry(startInLibrary = false, onOpen = {}, onExit = {})
                        }
                    }
                }
            }
        }
    }

    @Test fun compactTouchEntryKeepsTheQuestionVisibleUntilTheUserSelectsTheField() {
        mount()
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        compose.onNodeWithText("What year were you born?").assertIsDisplayed()
        compose.onNodeWithText("Family library").performScrollTo().assertIsDisplayed()
    }

    @Test fun detachedFamilyTargetMovesToMountedFallbackWithoutOpeningAField() {
        val missing = FocusRequester()
        val backup = FocusRequester()
        compose.setContent {
            DialbirdAppTheme {
                androidx.compose.material3.Button(onClick = {}, modifier = Modifier.focusRequester(backup)) {
                    androidx.compose.material3.Text("Return")
                }
                LaunchedEffect(Unit) { missing.requestFamilyFocus(backup) }
            }
        }
        compose.onNodeWithText("Return").assertIsFocused()
    }

    @Test fun rejectedParentCheckOffersOnlyTheLibraryUntilDismissed() {
        var returned = false
        compose.setContent {
            DialbirdAppTheme {
                FamilyVerificationFailed { returned = true }
            }
        }
        compose.onNodeWithText("Parent verification failed. Return to the family library to try again.").assertIsDisplayed()
        compose.onNodeWithText("Open Dialbird").assertDoesNotExist()
        compose.onNodeWithText("Family library").performScrollTo().performClick()
        compose.runOnIdle { org.junit.Assert.assertTrue(returned) }
    }

    @Test fun physicalKeyboardStillStartsAtYearField() {
        // Drive the launch frames ourselves. The emulated TV host can keep
        // scheduling cursor frames for the simulated hardware keyboard.
        compose.mainClock.autoAdvance = false
        try {
            mount(keyboardOnly = true)
            compose.mainClock.advanceTimeBy(350)
            compose.onNode(hasSetTextAction()).assertIsFocused()
            compose.mainClock.advanceTimeBy(650)
            compose.onNode(hasSetTextAction()).assertIsFocused()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun disappearingTvTargetReturnsFocusToMountedControl() {
        val visible = mutableStateOf(true)
        val disappearing = FocusRequester()
        val fallback = FocusRequester()
        compose.setContent {
            DialbirdAppTheme(palette = CinemaGlassLightPalette) {
                androidx.compose.foundation.layout.Column {
                    if (visible.value) {
                        androidx.compose.material3.Button(
                            onClick = { visible.value = false },
                            modifier = Modifier.focusRequester(disappearing),
                        ) { androidx.compose.material3.Text("Temporary") }
                    }
                    androidx.compose.material3.Button(onClick = {}, modifier = Modifier.focusRequester(fallback)) {
                        androidx.compose.material3.Text("Return")
                    }
                }
                LaunchedEffect(visible.value) { disappearing.requestFamilyFocus(fallback) }
            }
        }
        compose.onNodeWithText("Temporary").assertIsFocused().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Temporary").assertDoesNotExist()
        compose.onNodeWithText("Return").assertIsFocused()
    }

    private fun withIsolatedGate(block: (SharedPreferences) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "family_entry_gate_test_" + java.util.UUID.randomUUID()
        try {
            block(context.getSharedPreferences(name, Context.MODE_PRIVATE))
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun tvRejectedPinClearsDigitsAndReopensFocusedRetryInLightTheme() = withIsolatedGate { prefs ->
        val enrolled = kotlin.random.Random.nextInt(1000, 10000).toString()
        assertEquals(PinResult.GRANTED, runBlocking { FamilyLock(prefs).check(enrolled, enrolling = true) })
        mount(tv = true, normalMode = true, isolatedPreferences = prefs, light = true)
        compose.onNodeWithText("Family PIN").assertIsFocused().performKeyInput { pressKey(Key.Zero) }
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(dialog and hasText("1")).assertIsFocused().performKeyInput {
            repeat(3) { pressKey(Key.Zero) }
        }
        compose.onNode(dialog and hasText("••••")).assertExists()
        compose.onNodeWithText("0000").assertDoesNotExist()
        compose.onNode(dialog and hasText("Continue")).performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        val retry = "Check your PIN and try again."
        compose.waitUntil(timeoutMillis = 10_000L) {
            compose.onAllNodes(hasText(retry)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(retry).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open Dialbird").assertDoesNotExist()
        compose.onNodeWithText("Family PIN").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.onNode(dialog and hasText("—")).assertExists()
        compose.onNode(dialog and hasText("Cancel")).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText("Family PIN").assertIsFocused()
    }

    @Test fun tvIncorrectParentAnswerReturnsToLibraryInDarkTheme() = withIsolatedGate { prefs ->
        assertTrue(prefs.edit().putBoolean("offline_library", true).commit())
        mount(tv = true, isolatedPreferences = prefs, noDeviceCredential = true)
        compose.onNodeWithText("For parents").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        val question = hasText("×", substring = true) and androidx.compose.ui.test.hasClickAction()
        compose.onNode(question).assertIsFocused().performKeyInput { pressKey(Key.Zero) }
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(dialog and hasText("Continue")).performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Parent verification failed. Return to the family library to try again.")
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open Dialbird").assertDoesNotExist()
        compose.onNodeWithText("Family library").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithText("Family videos").assertExists()
        compose.onNodeWithText("Open Dialbird").assertDoesNotExist()
    }

    @Test fun tvReturnsToTryDemoInsteadOfRestartingAtYearEntry() {
        mount(tv = true)
        compose.onNodeWithText("Year of birth").assertIsFocused()
        compose.onNodeWithText("Try demo").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Close").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Try demo").assertIsFocused()
    }

    private companion object {
        const val TEST_PREFS_NAME = "family_entry_ui_test"
    }
}
