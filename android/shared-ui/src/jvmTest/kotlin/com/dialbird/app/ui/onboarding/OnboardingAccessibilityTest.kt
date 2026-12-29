package com.dialbird.app.ui.onboarding

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class OnboardingAccessibilityTest {
    @Test
    fun compactModulePickerShowsFirstChoiceBeforeScrollingAndKeepsLastReachable() = runComposeUiTest {
        var modules by mutableStateOf(EnabledAppModules())
        val focus = FocusRequester()
        val first = getString(Res.string.onboarding_modules_plex_title)
        val last = getString(Res.string.onboarding_modules_iptv_vod_title)
        setContent {
            DialbirdAppTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                    Box(Modifier.requiredSize(292.dp, 128.dp)) {
                        ModulesStep(
                            firstFocus = focus,
                            modules = modules,
                            compact = true,
                            showValidationError = false,
                            onUpdateModules = { modules = it },
                        )
                    }
                }
            }
        }
        val plex = onNodeWithText(first)
        plex.assertIsDisplayed().assertIsOff().performClick()
        plex.assertIsOn()
        onNodeWithText(last).performScrollTo().assertIsDisplayed().performClick()
        runOnIdle { assertEquals(true, modules.plex && modules.iptvVod) }
    }

    @Test
    fun leagueChoicesRemainReachableInAShortWindowAtDoubleFontSize() = runComposeUiTest {
        val leagues = List(8) { LeagueMeta("test-$it", "League $it") }
        val focus = FocusRequester()
        var selected = ""
        setContent {
            DialbirdAppTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                    Box(Modifier.requiredSize(292.dp, 180.dp)) {
                        LeaguesStep(
                            firstFocus = focus,
                            leagues = leagues,
                            enabledLeagues = emptySet(),
                            onToggleLeague = { selected = it },
                            onSelectAll = {},
                            onClearAll = {},
                        )
                    }
                }
            }
        }
        onNode(hasScrollToIndexAction()).performScrollToNode(hasText("League 7"))
        onNodeWithText("League 7").assertIsDisplayed().performClick()
        runOnIdle { assertEquals("test-7", selected) }
    }
}
