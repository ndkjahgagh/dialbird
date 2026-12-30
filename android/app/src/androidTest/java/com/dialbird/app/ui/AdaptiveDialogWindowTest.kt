package com.dialbird.app.ui

import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.ui.settings.SourceEditorDialog
import com.dialbird.app.ui.settings.SourceEditorTarget
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AdaptiveDialogWindowTest {
    @get:Rule val compose = createComposeRule()

    private fun awaitFocusedWindow(): View {
        var focused: View? = null
        compose.waitUntil(timeoutMillis = 5_000L) {
            focused = compose.runOnIdle {
                WindowInspector.getGlobalWindowViews().filter { it.hasWindowFocus() }.singleOrNull()
            }
            focused != null
        }
        return checkNotNull(focused)
    }

    @Test
    fun invalidPlaylistShowsItsErrorAndCanBeCorrectedWithoutEnlargingTheWindow() {
        val saved = mutableListOf<String>()
        val secrets = InMemorySecretStore()
        val platform = object : PlatformUiBridge {}
        var dismissed = false
        compose.setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides platform) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    SourceEditorDialog(
                        target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                        secretStore = secrets,
                        onDismiss = { dismissed = true },
                        onSave = { _, values, _, done -> saved.add(values.playlistUrl); done(true) },
                        onLoadDraftGroups = { _, _ -> emptyList() },
                        onCatchupOffsetSaved = { _, _ -> },
                    )
                }
            }
        }
        val error = "Enter a valid playlist URL or use Open playlist file."
        val save = compose.onNodeWithText("Save & Sync Source")
        for (action in listOf(compose.onNodeWithText("Cancel"), save)) {
            val node = action.performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            assertEquals(node.size.height.toFloat(), node.boundsInWindow.height, 1f)
        }
        val field = compose.onNode(hasSetTextAction() and hasText("Playlist URL or document"))
        val beforeWindow = awaitFocusedWindow()
        val (beforeWidth, beforeHeight) = compose.runOnIdle { beforeWindow.width to beforeWindow.height }
        // Run the same transaction with a software keyboard on the phone matrix.
        // TV remotes and hardware-only keyboards have no IME inset to wait for.
        val useIme = InstrumentationRegistry.getArguments().getString("requireSourceIme") == "true"
        fun keyboardVisible() = compose.runOnIdle {
            WindowInspector.getGlobalWindowViews().any { view ->
                view.hasWindowFocus() &&
                    ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
        }
        if (useIme) {
            field.performScrollTo().performTouchInput { click() }
            compose.waitUntil(5_000) { keyboardVisible() }
            compose.waitForIdle()
            if (compose.onAllNodesWithText("Done").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText("Done").assertIsDisplayed().performTouchInput { click() }
                compose.waitUntil(5_000) { !keyboardVisible() }
            }
            save.performScrollTo().assertIsDisplayed().performTouchInput { click() }
        } else {
            save.performClick()
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(error).assertIsDisplayed()
        val afterWindow = awaitFocusedWindow()
        val (afterWidth, afterHeight) = compose.runOnIdle { afterWindow.width to afterWindow.height }
        assertTrue(
            "Validation error must not enlarge dialog window: before=${beforeWidth}x${beforeHeight}, after=${afterWidth}x${afterHeight}",
            afterWidth <= beforeWidth && afterHeight <= beforeHeight,
        )
        compose.runOnIdle { assertTrue(saved.isEmpty() && !dismissed) }
        val url = "https://example.invalid/test.m3u"
        // performTextReplacement requests focus. A late keyboard resize can move
        // Save after Android's touch injector has picked its coordinates.
        if (useIme) {
            field.performScrollTo().assertIsDisplayed().performTouchInput { click() }
            compose.waitUntil(5_000) { keyboardVisible() }
            field.performTextReplacement(url)
            compose.runOnIdle {
                checkNotNull(ViewCompat.getWindowInsetsController(afterWindow)).hide(WindowInsetsCompat.Type.ime())
            }
            compose.waitUntil(5_000) { !keyboardVisible() }
        } else {
            // Edit through the same SetText handler without summoning an IME.
            field.assertIsDisplayed().performSemanticsAction(SemanticsActions.SetText) {
                assertTrue(it(AnnotatedString(url)))
            }
            compose.onNode(hasSetTextAction() and hasText(url)).assertIsNotFocused()
        }
        compose.onNodeWithText(error).assertDoesNotExist()
        save.performScrollTo().assertIsEnabled().assertIsDisplayed().performTouchInput { click() }
        // The asynchronous validator calls onDismiss on the UI thread.
        compose.waitUntil(5_000) { compose.runOnIdle { dismissed } }
        compose.runOnIdle { assertEquals(listOf(url), saved) }
    }

    @Test
    fun secureInspectorKeepsProtectionDuringRecompositionAndDismissesOnlyOnBackdrop() {
        val width = mutableStateOf(140.dp)
        var dismissed = 0
        compose.setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                AdaptiveDialog(
                    onDismissRequest = { dismissed++ },
                    maxWidth = width.value,
                    alignEnd = true,
                    secure = true,
                ) {
                    Box(Modifier.size(width.value, 90.dp).testTag("inside"))
                }
            }
        }
        for (size in listOf(140.dp, 116.dp, 160.dp)) {
            compose.runOnIdle { width.value = size }
            compose.onNodeWithTag("inside").performTouchInput { click() }
            val window = awaitFocusedWindow()
            compose.runOnIdle {
                val flags = (window.layoutParams as WindowManager.LayoutParams).flags
                assertTrue(flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                assertEquals(0, dismissed)
            }
        }
        compose.onNode(isDialog()).performTouchInput { click(Offset(4f, center.y)) }
        compose.runOnIdle { assertEquals(1, dismissed) }
    }
}
