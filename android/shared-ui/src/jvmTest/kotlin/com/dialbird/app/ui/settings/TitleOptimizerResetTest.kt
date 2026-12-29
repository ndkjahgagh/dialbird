package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TitleOptimizerResetTest {
    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Test
    fun cancelKeepsCustomWordsAndOnlyExplicitConfirmationRestoresDefaults() = runComposeUiTest {
        val reset = label(Res.string.settings_title_optimizer_reset_btn)
        val cancel = label(Res.string.common_cancel)
        val warning = label(Res.string.settings_title_optimizer_reset_confirm)
        assertNotEquals(label(Res.string.settings_title_optimizer_dialog_subtitle), warning)
        var words by mutableStateOf(listOf("Fixture"))
        var resets = 0
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        TitleOptimizerWordsDialog(
                            words = words,
                            onSaveWords = { error("Reset must use its dedicated callback") },
                            onResetDefaults = {
                                resets++
                                words = listOf("Default")
                            },
                            onDismiss = { error("The editor must remain open") },
                        )
                    }
                }
            }
        }

        onNodeWithText(reset).performScrollTo().performClick()
        onNodeWithText(warning).assertIsDisplayed()
        onNodeWithText(cancel).assertIsFocused().performClick()
        onNodeWithText(warning).assertDoesNotExist()
        assertEquals(0, resets)
        assertEquals(listOf("Fixture"), words)
        onNodeWithText(reset).assertIsFocused().performClick()
        onNodeWithText(warning).assertIsDisplayed()
        onNodeWithText(cancel).assertIsFocused()
        assertEquals(0, resets)
        // The underlying editor and the dialog title have the same reset label.
        onNode(hasText(reset) and hasClickAction() and hasAnySibling(hasText(cancel))).performClick()
        onNodeWithText(warning).assertDoesNotExist()
        onNodeWithText(reset).assertIsFocused()
        assertEquals(1, resets)
        assertEquals(listOf("Default"), words)
    }
}
