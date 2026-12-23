package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class CompanionPairingResetDialogTest {

    private lateinit var previousLocale: Locale

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
    }

    @After
    fun tearDown() {
        Locale.setDefault(previousLocale)
    }

    private fun text(resource: StringResource): String = runBlocking { getString(resource) }

    private fun ComposeUiTest.showDialog(
        allowed: () -> Boolean = { true },
        onReset: suspend () -> Boolean,
        onDismiss: () -> Unit,
    ) {
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        CompanionPairingResetDialog(allowed = allowed(), onReset = onReset, onDismiss = onDismiss)
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitText(value: String) {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun nothingIsResetUntilConfirmedAndCancelHasInitialFocus() = runComposeUiTest {
        var resets = 0
        var dismissals = 0
        showDialog(onReset = { resets++; true }, onDismiss = { dismissals++ })

        onNodeWithText(text(Res.string.settings_companion_reset_confirm_body)).assertIsDisplayed()
        onNodeWithText(text(Res.string.common_cancel)).assertIsFocused().performClick()
        waitForIdle()

        assertEquals(0, resets)
        assertEquals(1, dismissals)
    }

    @Test
    fun confirmedResetBlocksRepeatsWhileRunningAndThenReportsSuccess() = runComposeUiTest {
        val result = CompletableDeferred<Boolean>()
        var resets = 0
        var dismissals = 0
        showDialog(onReset = { resets++; result.await() }, onDismiss = { dismissals++ })

        val confirm = text(Res.string.settings_companion_reset_confirm_action)
        onNodeWithText(confirm).performClick()
        awaitText(text(Res.string.settings_companion_reset_working))
        onNodeWithText(confirm).assertIsNotEnabled()
        onNodeWithText(text(Res.string.common_cancel)).assertIsNotEnabled()

        result.complete(true)
        awaitText(text(Res.string.settings_companion_reset_done))
        onNodeWithText(confirm).assertDoesNotExist()
        onNodeWithText(text(Res.string.common_close)).performClick()
        waitForIdle()

        assertEquals(1, resets)
        assertEquals(1, dismissals)
    }

    @Test
    fun refusedOrThrowingResetShowsAnErrorAndCanBeRetried() = runComposeUiTest {
        var resets = 0
        showDialog(
            onReset = {
                resets++
                when (resets) {
                    1 -> false
                    2 -> throw IllegalStateException("vault unavailable")
                    else -> true
                }
            },
            onDismiss = {},
        )
        val confirm = text(Res.string.settings_companion_reset_confirm_action)
        val failed = text(Res.string.settings_companion_reset_failed)

        onNodeWithText(confirm).performClick()
        awaitText(failed)
        onNodeWithText(confirm).assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000) { resets == 2 }
        awaitText(failed)
        onNodeWithText(confirm).assertIsEnabled().performClick()
        awaitText(text(Res.string.settings_companion_reset_done))
        assertEquals(3, resets)
    }

    @Test
    fun relockingClosesTheDialogWithoutResetting() = runComposeUiTest {
        var allowed by mutableStateOf(true)
        var resets = 0
        var dismissals = 0
        showDialog(allowed = { allowed }, onReset = { resets++; true }, onDismiss = { dismissals++ })

        allowed = false
        waitForIdle()

        onNodeWithText(text(Res.string.settings_companion_reset_confirm_action)).assertDoesNotExist()
        assertEquals(0, resets)
        assertEquals(1, dismissals)
    }
}
