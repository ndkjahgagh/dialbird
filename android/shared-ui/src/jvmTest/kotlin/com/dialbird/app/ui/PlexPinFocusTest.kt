package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.ui.theme.BroadcastOledDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.vod.PlexHomePinDialog
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.parental_unlock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class PlexPinFocusTest {
    private val attempts = mutableListOf<String>()
    private var response: CompletableDeferred<Boolean>? = null
    private var dismissals = 0
    private val unlock get() = runBlocking { getString(Res.string.parental_unlock) }

    @Before fun releaseKeys() = resetJvmKeyRepeatState()

    @Composable
    private fun Prompt(tv: Boolean, local: Boolean = false) {
        CompositionLocalProvider(LocalIsTvDevice provides tv) {
            DialbirdAppTheme(palette = BroadcastOledDarkPalette, locale = Locale.ENGLISH) {
                ProvidePlatformBackHost {
                    if (local) {
                        ProfilePinPromptDialog(
                            title = "Profile", subtitle = "PIN", onSuccess = {}, onDismiss = {},
                            onSubmitPin = { attempts += it; false },
                        )
                    } else {
                        PlexHomePinDialog(
                            user = PlexHomeUser(uuid = "member", title = "Member", protected = true),
                            onSubmitPin = { attempts += it; response?.await() ?: false },
                            onDismiss = { dismissals++ },
                        )
                    }
                }
            }
        }
    }

    @Test fun fourthDigitSubmitsThenFailureReturnsFocusToOneForRetry() = runComposeUiTest {
        setContent { Prompt(tv = true) }
        val one = onNode(hasText("1") and isFocusable())
        onNodeWithText(unlock).assertDoesNotExist()
        repeat(3) { one.performClick() }
        waitForIdle()
        assertTrue(attempts.isEmpty())
        one.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(listOf("1111"), attempts)
        assertEquals(0, dismissals)
        one.assertIsFocused()
        onNodeWithText(unlock).assertDoesNotExist()
        response = CompletableDeferred(true)
        "2430".forEach { onNodeWithText(it.toString()).performClick() }
        waitForIdle()
        assertEquals(listOf("1111", "2430"), attempts)
        assertEquals(1, dismissals)
    }

    @Test fun hardwareCorrectionPreservesLeadingZeroAndRepeatedDigits() = runComposeUiTest {
        setContent { Prompt(tv = true) }
        val one = onNode(hasText("1") and isFocusable())
        one.performKeyInput {
            pressKey(Key.Zero)
            pressKey(Key.One)
            pressKey(Key.Two)
            pressKey(Key.Backspace)
            pressKey(Key.One)
        }
        waitForIdle()
        assertTrue(attempts.isEmpty())
        one.performKeyInput { pressKey(Key.NumPad3) }
        waitForIdle()
        assertEquals(listOf("0113"), attempts)
        one.assertIsFocused()
    }

    @Test fun inFlightSubmissionIgnoresFurtherKeyPresses() = runComposeUiTest {
        val pending = CompletableDeferred<Boolean>()
        response = pending
        setContent { Prompt(tv = true) }
        val one = onNodeWithText("1")
        repeat(4) { one.performClick() }
        waitForIdle()
        assertEquals(listOf("1111"), attempts)
        one.assertIsNotEnabled().performKeyInput {
            repeat(4) { pressKey(Key.Two) }
            pressKey(Key.Enter)
        }
        waitForIdle()
        assertEquals(listOf("1111"), attempts)
        assertEquals(0, dismissals)
        pending.complete(true)
        waitForIdle()
        assertEquals(1, dismissals)
        assertEquals(listOf("1111"), attempts)
    }

    @Test fun textEntrySubmitsAtFourDigitsWithoutUnlock() = runComposeUiTest {
        setContent { Prompt(tv = false) }
        val field = onNode(hasSetTextAction())
        field.performTextInput("012")
        waitForIdle()
        assertTrue(attempts.isEmpty())
        field.performTextInput("3")
        waitForIdle()
        onNodeWithText(unlock).assertDoesNotExist()
        assertEquals(listOf("0123"), attempts)
        field.assertIsFocused()
    }

    @Test fun localPinAllowsEightDigitsWithoutStealingFocus() = runComposeUiTest {
        setContent { Prompt(tv = false, local = true) }
        val field = onNode(hasSetTextAction())
        field.performTextInput("1234")
        waitForIdle()
        assertTrue(attempts.isEmpty())
        field.assertIsFocused().performTextInput("5678")
        waitForIdle()
        assertTrue(attempts.isEmpty())
        onNodeWithText(unlock).performClick()
        waitForIdle()
        assertEquals(listOf("12345678"), attempts)
    }
}
