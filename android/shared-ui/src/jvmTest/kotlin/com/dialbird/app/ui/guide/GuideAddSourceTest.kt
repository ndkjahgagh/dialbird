package com.dialbird.app.ui.guide

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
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
import com.dialbird.app.ui.WatchNowHomeScreen
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.settings.SettingsScreen
import com.dialbird.app.ui.withTestDialbirdStore
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Locale
import java.util.TimeZone
import com.dialbird.app.ui.DialbirdUiTestHost

@OptIn(ExperimentalTestApi::class)
class GuideAddSourceTest {

    @Test
    fun addSourceOnThePhoneGuideOpensTheSourcesSection() = opensSources("Add source", NavSection.TV_GUIDE, isTv = false)

    @Test
    fun addSourceOnTheTvGuideOpensTheSourcesSection() = opensSources("Add Source in Settings", NavSection.TV_GUIDE, isTv = true)

    @Test
    fun addSourceOnHomeOpensTheSourcesSection() = opensSources("Add source", NavSection.HOME, isTv = true)

    private fun opensSources(button: String, from: NavSection, isTv: Boolean) =
        withTestDialbirdStore(channels = emptyList(), isTvDevice = isTv, initialSection = from) { store, _ ->
            runComposeUiTest {
                setContent {
                    val state by store.uiState.collectAsStateMultiplatform()
                    DialbirdUiTestHost(isTv = isTv) {
                        Box(if (isTv) Modifier.size(960.dp, 540.dp) else Modifier.size(380.dp, 700.dp)) {
                            if (state.activeSection == NavSection.SETTINGS) {
                                SettingsScreen(state, store, isPhoneCompact = !isTv)
                            } else {
                                val empty = state.copy(sources = emptyList(), visibleChannels = emptyList(), hasLoadedCatalog = true)
                                if (from == NavSection.HOME) {
                                    WatchNowHomeScreen(empty, store, remember { FocusRequester() })
                                } else {
                                    TvGuideScreen(empty, store, TimeZone.getTimeZone("UTC"), isPhoneCompact = !isTv)
                                }
                            }
                        }
                    }
                }
                onNodeWithText(button).performClick()
                waitUntil(timeoutMillis = 5_000) { store.uiState.value.activeSection == NavSection.SETTINGS }
                waitForIdle()
                onNodeWithText("Paste or import M3U").assertIsDisplayed()
                onNode(hasText("Sources") and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)).assertExists()
                assertFalse(store.uiState.value.pendingOpenSources)
            }
        }
}
