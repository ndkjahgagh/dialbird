package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class TvPinRecoveryFocusTest {
    @Before
    fun setUpKeys() = resetJvmKeyRepeatState()

    @After
    fun tearDownKeys() = resetJvmKeyRepeatState()

    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Test
    fun emptyingTheKeypadRestoresDigitFocusAndLockoutMovesItToCancel() =
        runDesktopComposeUiTest(width = 960, height = 720) {
            var remaining = 0
            var submits = 0
            setContent {
                CompositionLocalProvider(LocalIsTvDevice provides true) {
                    DialbirdAppTheme(locale = Locale.getDefault()) {
                        ProvidePlatformBackHost {
                            ProfilePinPromptDialog(
                                title = "Profile",
                                subtitle = "Test profile",
                                maxDigits = 4,
                                onSubmitPin = {
                                    submits++
                                    remaining = 2
                                    false
                                },
                                onSuccess = { error("The synthetic rejection cannot unlock") },
                                onDismiss = { error("The prompt must stay open") },
                                lockoutSeconds = { remaining.takeIf { it > 0 } },
                            )
                        }
                    }
                }
            }

            val first = onNodeWithText("1")
            val clear = onNodeWithText(label(Res.string.common_clear))
            val delete = onNodeWithContentDescription(label(Res.string.common_delete))
            val unlock = onNodeWithText(label(Res.string.parental_unlock))
            val cancel = onNodeWithText(label(Res.string.common_cancel))
            for (action in listOf(delete, clear)) {
                first.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                action.assertIsEnabled().requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                delete.assertIsNotEnabled()
                clear.assertIsNotEnabled()
                first.assertIsFocused()
            }
            assertEquals(0, submits)
            repeat(4) { first.assertIsFocused().performKeyInput { pressKey(Key.Enter) } }
            unlock.assertIsEnabled().assertIsFocused()
            mainClock.autoAdvance = false
            try {
                unlock.performKeyInput { pressKey(Key.Enter) }
                mainClock.advanceTimeBy(250)
                assertEquals(1, submits)
                first.assertIsNotEnabled()
                unlock.assertIsNotEnabled()
                cancel.assertIsEnabled().assertIsFocused()
                remaining = 0
                mainClock.advanceTimeBy(2_100)
                first.assertIsEnabled().assertIsFocused()
                unlock.assertIsNotEnabled()
                assertEquals(1, submits)
            } finally {
                mainClock.autoAdvance = true
            }
        }
}
