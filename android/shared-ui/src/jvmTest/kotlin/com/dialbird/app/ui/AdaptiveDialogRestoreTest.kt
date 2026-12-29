package com.dialbird.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class AdaptiveDialogRestoreTest {
    @Test
    fun deferredLibraryItemCanAttachAfterEarlyLookupAndEvictionStillForgetsIt() {
        val key = mutableStateOf<String?>("movie-17")
        val scope = TvFocusRestoreScope(key, maxEntries = 2)
        assertNull(scope.restoreTarget())
        assertEquals("movie-17", key.value)
        scope.rememberRequester("neighbor")
        assertNull(scope.restoreTarget())
        val attached = scope.rememberRequester("movie-17")
        assertSame(attached, scope.restoreTarget())
        scope.rememberRequester("next")
        scope.rememberRequester("last")
        assertFalse(scope.containsKey("movie-17"))
        assertNull(key.value)
        assertNull(scope.restoreTarget())
        scope.rememberRequester("movie-17")
        assertNull(scope.restoreTarget())
    }

    @Test
    fun saveableScopeReattachesByKeyWithoutSnapshotWritesDuringLazyEviction() {
        val scope = checkNotNull(TvFocusRestoreScope.scopeSaver.restore("selected"))
        assertNull(scope.restoreTarget())
        val target = scope.rememberRequester("selected")
        assertSame(target, scope.restoreTarget())
        val writes = mutableListOf<Any>()
        androidx.compose.runtime.snapshots.Snapshot.observe(
            readObserver = null, writeObserver = { writes += it },
        ) {
            repeat(TvFocusRestoreScope.DEFAULT_MAX_ENTRIES) { scope.rememberRequester("other-$it") }
        }
        assertEquals(emptyList<Any>(), writes)
        assertFalse(scope.containsKey("selected"))
        scope.rememberRequester("selected")
        assertNull(scope.restoreTarget())
    }

    @Test
    fun mouseLaunchGivesNestedEscapePriorityBeforeClosingTheDialog() = runComposeUiTest {
        var showing by mutableStateOf(false)
        var nested by mutableStateOf(true)
        val calls = mutableListOf<String>()
        val pointer = object : InputModeManager {
            override val inputMode = InputMode.Touch
            override fun requestInputMode(inputMode: InputMode) = false
        }
        val entry = FocusRequester()
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalInputModeManager provides pointer) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                    Box(Modifier.size(60.dp).testTag("open").clickable { showing = true })
                    if (showing) {
                        AdaptiveDialogScaffold(
                            title = "Library", initialFocusRequester = entry,
                            onDismissRequest = {
                                calls += "dialog"
                                showing = false
                            },
                        ) {
                            PlatformBackHandler(enabled = nested) {
                                calls += "nested"
                                nested = false
                            }
                            Box(Modifier.size(48.dp).testTag("entry").focusRequester(entry).focusable())
                        }
                    }
                }
            }
        }
        onNodeWithTag("open").performMouseInput { click() }
        waitForIdle()
        val target = onNodeWithTag("entry")
        target.assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(listOf("nested"), calls)
        target.assertIsFocused().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        target.assertDoesNotExist()
        assertEquals(listOf("nested", "dialog"), calls)
    }
}
