package com.dialbird.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.ui.browse.FavoritesScreen
import com.dialbird.app.ui.settings.TvCloneImportDialog
import com.dialbird.app.ui.settings.cards.UdpxyRelaySection
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.browseInsert
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(InternalComposeUiApi::class, ExperimentalTestApi::class)
class KeyboardAndNavigationRegressionTest {
    @Before fun releaseBefore() = resetJvmKeyRepeatState()
    @After fun releaseAfter() = resetJvmKeyRepeatState()

    @Test
    fun heldRefreshKeysRunOnceAndRearmOnRelease() {
        val shortcuts = DesktopDirectorySearch()
        var count = 0
        shortcuts.onRefresh = { count++ }
        for (key in listOf(Key.R, Key.F5)) {
            val start = count
            repeat(2) { cycle ->
                repeat(4) {
                    val down = KeyEvent(key = key, type = KeyEventType.KeyDown, isCtrlPressed = key == Key.R)
                    assertTrue(shortcuts.handleKeyEvent(down))
                }
                assertEquals(start + cycle + 1, count)
                val up = KeyEvent(key = key, type = KeyEventType.KeyUp, isCtrlPressed = key == Key.R)
                observeJvmKeyUp(up)
                assertFalse(shortcuts.handleKeyEvent(up))
            }
        }
    }

    @Test
    fun printableInputReplacesReversedSelectionsWithoutSplittingGlyphs() {
        fun insert(value: String, range: TextRange) = browseInsert(TextFieldValue(value, range), "é")
        assertEquals(TextFieldValue("aéc", TextRange(2)), insert("abc", TextRange(2, 1)))
        assertEquals(TextFieldValue("aébc", TextRange(2)), insert("abc", TextRange(1)))
        assertEquals(TextFieldValue("a🦉éb", TextRange(4)), insert("a🦉b", TextRange(2)))
        assertEquals(TextFieldValue("aéb", TextRange(2)), insert("a🦉b", TextRange(1, 2)))
    }

    @Test
    fun enterReleaseFromAnotherFieldDoesNotSubmitSearch() = runComposeUiTest {
        var submits = 0
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    Column {
                        ClubhouseTextField("a", {}, Modifier.testTag("first"), onSearch = { submits++ })
                        ClubhouseTextField("b", {}, Modifier.testTag("second"), onSearch = { submits++ })
                    }
                }
            }
        }
        onNodeWithTag("first").requestFocus().performKeyInput { keyDown(Key.Enter) }
        onNodeWithTag("second").requestFocus().performKeyInput { keyUp(Key.Enter) }
        runOnIdle { assertEquals(0, submits) }
        onNodeWithTag("second").performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertEquals(1, submits) }
    }

    @Test
    fun tvHeroStaysBesideItsArtworkAtLargeText() {
        for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
            assertFalse(useCompactHomeFeature(864.dp, scale, tv = true))
            assertTrue(useCompactHomeFeature(360.dp, scale, tv = false))
        }
        assertTrue(useCompactHomeFeature(864.dp, 2f, tv = false))
    }

    @Test
    fun tvPinClearAndFinalDeleteReturnToFirstDigit() = runComposeUiTest {
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                CompositionLocalProvider(LocalIsTvDevice provides true) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            ProfilePinPromptDialog(
                                title = "Profile", subtitle = "PIN",
                                onSubmitPin = { false }, onSuccess = {}, onDismiss = {},
                            )
                        }
                    }
                }
            }
        }
        for (button in listOf(hasText("Clear"), hasContentDescription("Delete"))) {
            onNodeWithText("2").performClick()
            onNode(button).requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNode(button).assertIsNotEnabled()
            onNodeWithText("1").assertIsFocused()
        }
    }

    @Test
    fun tvCloneKeepsCancelFocusedThroughoutDiscovery() = runComposeUiTest {
        val finish = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        try {
            setContent {
                ProvideAppResourceLocale(Locale.ENGLISH) {
                    CompositionLocalProvider(LocalIsTvDevice provides true) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            ProvidePlatformBackHost {
                                TvCloneImportDialog(
                                    onDiscoverTvs = { started.complete(Unit); finish.await(); emptyList() },
                                    onPullAndImport = { _, _, _, _ -> error("Unexpected import") },
                                    onDismiss = {},
                                )
                            }
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000L) { started.isCompleted }
            onNodeWithText("Cancel").assertIsFocused()
            finish.complete(Unit)
            waitForIdle()
            onNodeWithText("Cancel").assertIsFocused()
        } finally {
            finish.complete(Unit)
        }
    }

    @Test
    fun favoriteReorderRowOnlyPermitsMovingTheChannel() {
        val channels = listOf("One", "Two").map {
            ChannelEntity(channelId = it, sourceId = "src-ui", title = "Local $it",
                visibility = "visible", streamRef = "https://example.invalid/$it.ts")
        }
        withTestDialbirdStore(
            channels, favorites = channels.map { it.channelId },
            initialSection = NavSection.FAVORITES, isTvDevice = false,
        ) { store, engine ->
            runDesktopComposeUiTest(width = 360, height = 610) {
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            FavoritesScreen(state = store.uiState.collectAsState().value, viewModel = store, isPhoneCompact = true)
                        }
                    }
                }
                onNodeWithText("Reorder").performClick()
                onNode(hasText("Local One") and hasClickAction()).assertDoesNotExist()
                onNodeWithText("Local One").assertIsDisplayed().performTouchInput { click() }
                onNodeWithContentDescription("Move Local One down").assertIsEnabled()
                waitForIdle()
                assertNull(store.uiState.value.guidePreviewChannelId)
                assertNull(engine.slots.value[0])
                assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            }
        }
    }

    @Test
    fun editingAProfileKeepsGroupSelectionsInOneScrollableList() = runDesktopComposeUiTest(width = 410, height = 520) {
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        ProfileEditorDialog(
                            existing = null, availableGroups = List(40) { "Station group $it" },
                            onSave = { _, _, _, _, _, _, _, _, _, _ -> error("Unexpected save") },
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        val group = hasText("Station group 26")
        onNode(hasScrollToIndexAction()).performScrollToNode(group)
        onNode(group).assertIsOff().performClick().assertIsOn()
        onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        onNode(hasScrollToIndexAction()).performScrollToNode(group)
        onNode(group).assertIsOn()
    }

    @Test
    fun relayDoneAndHardwareEnterSubmitTheCurrentDraftOnce() = runComposeUiTest {
        val saved = mutableListOf<String>()
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    UdpxyRelaySection(
                        loadAddress = { saved.lastOrNull().orEmpty() },
                        onSaveAddress = { saved.add(it) },
                        enabled = true,
                    )
                }
            }
        }
        val first = "http://192.168.1.2:4022"
        val second = "http://192.168.1.3:4022"
        onNode(hasSetTextAction()).performTextReplacement(first)
        onNode(hasSetTextAction()).performImeAction()
        runOnIdle { assertEquals(listOf(first), saved) }
        onNode(hasSetTextAction()).performTextReplacement(second)
        onNode(hasSetTextAction()).requestFocus().performKeyInput { pressKey(Key.Enter) }
        runOnIdle { assertEquals(listOf(first, second), saved) }
    }
}
