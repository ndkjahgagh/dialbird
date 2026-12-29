package com.dialbird.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_close
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class DesktopHeaderAndDialogPointerTest {
    @Test
    fun wheelRevealsAndActivatesTrailingTabsInLtr() = exerciseTabs(LayoutDirection.Ltr)

    @Test
    fun wheelRevealsAndActivatesTrailingTabsInRtl() = exerciseTabs(LayoutDirection.Rtl)

    private fun exerciseTabs(direction: LayoutDirection) =
        withTestDialbirdStore(channels = emptyList(), startForeground = true) { store, _ ->
            runComposeUiTest {
                val sections = listOf(
                    NavSection.HOME, NavSection.TV_GUIDE, NavSection.SPORTS, NavSection.VOD_LIBRARY,
                    NavSection.RECORDINGS, NavSection.FAVORITES, NavSection.ALL_CHANNELS, NavSection.SETTINGS,
                )
                val requesters = NavSection.entries.associateWith { FocusRequester() }
                val state = store.uiState.value.copy(enabledModules = EnabledAppModules(iptvLive = true, plex = true))
                fun title(section: NavSection) = runBlocking {
                    getString(DialbirdNavPolicy.navLabelRes(section, state.enabledModules, compact = false))
                }
                val all = title(NavSection.ALL_CHANNELS)
                val favorites = title(NavSection.FAVORITES)
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalLayoutDirection provides direction,
                            LocalDensity provides Density(1f),
                        ) {
                            Box(Modifier.size(756.dp, 84.dp)) {
                                ReimaginedHeader(
                                    state = state,
                                    store = store,
                                    sections = sections,
                                    selected = NavSection.HOME,
                                    requesters = requesters,
                                    entry = null,
                                    activeTimeZone = TimeZone.getTimeZone("UTC"),
                                    hasSyncError = false,
                                    hasSources = true,
                                    compact = false,
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                val tabs = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
                val range = tabs.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
                assertTrue(range.maxValue() > 0f)
                assertEquals(0f, range.value(), 0.1f)
                onNodeWithText(all).assertIsNotDisplayed()

                tabs.performMouseInput {
                    enter(center)
                    scroll(1f)
                }
                waitForIdle()
                assertEquals(48f, range.value(), 0.1f)
                tabs.performMouseInput { scroll(40f) }
                waitForIdle()
                assertEquals(range.maxValue(), range.value(), 0.1f)
                onNodeWithText(all).assertIsDisplayed()
                onNodeWithText(favorites).assertIsDisplayed().performMouseInput { click() }
                waitUntil(timeoutMillis = 3_000L) { store.uiState.value.activeSection == NavSection.FAVORITES }
                onNodeWithText(all).performMouseInput { click() }
                waitUntil(timeoutMillis = 3_000L) { store.uiState.value.activeSection == NavSection.ALL_CHANNELS }

                tabs.performMouseInput { scroll(-40f) }
                waitForIdle()
                assertEquals(0f, range.value(), 0.1f)
            }
        }

    @Test
    fun mouseOpenedDialogFocusesDefaultCloseAndOffersEscapeToNestedHandlerFirst() = runComposeUiTest {
        var showing by mutableStateOf(false)
        var nested by mutableStateOf(true)
        val calls = mutableListOf<String>()
        val close = runBlocking { getString(Res.string.common_close) }
        val pointer = object : InputModeManager {
            override val inputMode = InputMode.Touch
            override fun requestInputMode(inputMode: InputMode) = false
        }
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalInputModeManager provides pointer) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                    Box(Modifier.size(60.dp).testTag("open").clickable { showing = true })
                    if (showing) {
                        AdaptiveDialogScaffold(
                            title = "Library",
                            onDismissRequest = {
                                calls += "dialog"
                                showing = false
                            },
                        ) {
                            PlatformBackHandler(enabled = nested) {
                                calls += "nested"
                                nested = false
                            }
                            Box(Modifier.size(48.dp))
                        }
                    }
                }
            }
        }
        onNodeWithTag("open").performMouseInput { click() }
        waitForIdle()
        val target = onNodeWithText(close)
        target.assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals(listOf("nested"), calls)
        target.assertIsFocused().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        target.assertDoesNotExist()
        assertEquals(listOf("nested", "dialog"), calls)
    }
}
