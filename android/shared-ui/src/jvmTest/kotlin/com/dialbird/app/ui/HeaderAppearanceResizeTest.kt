package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.dialbird.app.NavSection
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
class HeaderAppearanceResizeTest {
    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Test
    fun openAppearanceChooserRetainsAllFiveOptionsAfterResize() =
        runDesktopComposeUiTest(width = 1280, height = 720) {
            val appearance = label(Res.string.settings_theme_mode)
            val light = label(Res.string.settings_theme_oled_light)
            val dark = label(Res.string.settings_theme_oled_dark)
            val auto = label(Res.string.common_auto)
            val system = label(Res.string.theme_follow_system)
            val scheduled = label(Res.string.theme_scheduled)

            withTestDialbirdStore(channels = emptyList(), startForeground = true) { store, _ ->
                store.setThemeMode(AppThemeMode.SYSTEM)
                val state = store.uiState.value.copy(themeMode = AppThemeMode.SYSTEM, isTvDevice = false)
                val tabs = NavSection.entries.associateWith { FocusRequester() }
                var compact by mutableStateOf(false)
                setContent {
                    val host = LocalWindowInfo.current
                    // The shortcut is intentionally hidden in a 320 dp header. Keep the chooser
                    // open while the window shrinks, as when a user enters split screen.
                    val window = remember(host, compact) {
                        object : WindowInfo by host {
                            override val containerSize = if (compact) IntSize(320, 240) else IntSize(1280, 720)
                        }
                    }
                    DialbirdAppTheme(locale = Locale.getDefault()) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalWindowInfo provides window,
                            LocalDensity provides Density(1f, fontScale = if (compact) 2f else 1f),
                        ) {
                            Box(Modifier.size(window.containerSize.width.dp, window.containerSize.height.dp)) {
                                ReimaginedHeader(
                                    state = state,
                                    store = store,
                                    sections = listOf(NavSection.HOME, NavSection.TV_GUIDE, NavSection.SETTINGS),
                                    selected = NavSection.TV_GUIDE,
                                    requesters = tabs,
                                    entry = null,
                                    activeTimeZone = TimeZone.getTimeZone("UTC"),
                                    hasSyncError = false,
                                    hasSources = false,
                                    compact = compact,
                                )
                            }
                        }
                    }
                }
                onNodeWithContentDescription(appearance).assertIsDisplayed().performClick()
                onNodeWithText(system).assertIsSelected()
                runOnIdle { compact = true }
                waitForIdle()
                onNodeWithContentDescription(appearance).assertDoesNotExist()
                val viewport = onNode(hasScrollAction() and SemanticsMatcher.keyIsDefined(
                    SemanticsProperties.VerticalScrollAxisRange,
                )).fetchSemanticsNode()
                assertTrue(viewport.boundsInWindow.width <= 320f)
                assertTrue(viewport.boundsInWindow.height <= 240f)
                assertTrue(viewport.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)

                for (choice in listOf(light, dark, auto, system, scheduled)) {
                    val button = onNode(hasClickAction() and hasText(choice))
                    button.performScrollTo().assertIsDisplayed().assertIsEnabled()
                    if (choice == auto || choice == system) button.assertIsSelected() else button.assertIsNotSelected()
                    val node = button.fetchSemanticsNode()
                    assertEquals(choice, node.size.width.toFloat(), node.boundsInWindow.width, 1f)
                    assertEquals(choice, node.size.height.toFloat(), node.boundsInWindow.height, 1f)
                }
                assertEquals(AppThemeMode.SYSTEM, store.uiState.value.themeMode)
                onNodeWithText(scheduled).performClick()
                onNodeWithText(scheduled).assertDoesNotExist()
                assertEquals(AppThemeMode.SCHEDULED, store.uiState.value.themeMode)
            }
        }
}
