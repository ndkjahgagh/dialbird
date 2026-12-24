package com.dialbird.app.ui.guide

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.NavSection
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.settings.SettingsScreen
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalTestApi::class)
class GuideAddSourceTest {

    @Test
    fun addSourceOnThePhoneGuideOpensTheSourcesSection() = runComposeUiTest {
        withTestDialbirdStore(channels = emptyList(), isTvDevice = false, initialSection = NavSection.TV_GUIDE) { store, _ ->
            setContent {
                val state by store.uiState.collectAsStateMultiplatform()
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            Box(Modifier.size(380.dp, 700.dp)) {
                                if (state.activeSection == NavSection.SETTINGS) {
                                    SettingsScreen(state, store, isPhoneCompact = true)
                                } else {
                                    TvGuideScreen(
                                        state.copy(sources = emptyList(), visibleChannels = emptyList(), hasLoadedCatalog = true),
                                        store,
                                        TimeZone.getTimeZone("UTC"),
                                        isPhoneCompact = true,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            onNodeWithText("Add source").performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.activeSection == NavSection.SETTINGS }
            waitForIdle()
            onNodeWithText("Paste or import M3U").assertIsDisplayed()
            onNode(hasText("Sources") and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)).assertExists()
            assertFalse(store.uiState.value.pendingOpenSources)
        }
    }
}
