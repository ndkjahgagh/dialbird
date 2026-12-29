package com.dialbird.app.ui.guide

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.key.Key
import androidx.compose.runtime.rememberCoroutineScope
import org.junit.Assert.assertTrue
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalTestApi::class)
class GuideDialogNavigationTest {
    private val channel = ChannelEntity(
        sourceId = "src-ui", channelId = "test", title = "Station 42",
        streamRef = "https://example.invalid/42.ts", bucket = "Local",
    )
    private val zone = TimeZone.getTimeZone("UTC")

    @Test
    fun shortTvGapFocusesTheActionAndTunesOnlyAfterActivation() = runComposeUiTest {
        var played = 0
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                CompositionLocalProvider(LocalIsTvDevice provides true, LocalDensity provides Density(1f, 2f)) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        GuideInspectedGapDialog(
                            channel, 3600, 4500, GuideGapState.UNKNOWN, zone, true, Locale.ENGLISH, false,
                            onDismiss = {}, onOpenLive = { played++ },
                        )
                    }
                }
            }
        }
        val tune = onNodeWithText("Tune live")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Tune live") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, played)
        tune.assertIsDisplayed().performClick()
        assertEquals(1, played)
    }

    @Test
    fun singleShortAiringHasAFullHeightListActionWithVerticalRemoteNavigation() {
        val event = EpgProgramEntity(
            sourceId = "src-ui", tvgIdLower = "42", title = "Brief news", startEpochSec = 3600, endEpochSec = 3660,
        )
        for (scale in listOf(1f, 1.5f, 2f)) runComposeUiTest {
            var selected: List<EpgProgramEntity> = emptyList()
            var focused = false
            val steps = mutableListOf<Int>()
            setContent {
                ProvideAppResourceLocale(Locale.ENGLISH) {
                    CompositionLocalProvider(LocalIsTvDevice provides true, LocalDensity provides Density(1f, scale)) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            TimelineChannelRowVirtualized(
                                channel = channel, compactGuide = true, rowIndex = 1, totalRows = 3,
                                programs = listOf(event), windowStartSec = 3600, windowEndSec = 14400,
                                nowSecState = remember { mutableStateOf(3620L) }, activeTimeZone = zone,
                                use24HourTime = true, activeLocale = Locale.ENGLISH,
                                fittedRowHeight = if (scale == 1f) 48.dp else null,
                                anchorTimeEpoch = 3600, channelColWidth = 180.dp, pan = null, gridWidth = 600.dp,
                                showOptions = false, isFavorite = false, isOffline = false, isPreviewing = true,
                                focusRequester = null, restoreStart = null, longPressScope = rememberCoroutineScope(),
                                onVerticalStepRow = { delta, inChannel -> steps.add(delta); inChannel },
                                onFocusItem = { program, _, _, _, _ -> focused = program == null },
                                onOpenLive = { error("Channel activation must not replace schedule selection") },
                                onOpenGroupedPrograms = { selected = it },
                                onOpenProgramDetail = { _, _ -> }, onLongClickChannel = { _, _, _ -> },
                            )
                        }
                    }
                }
            }
            val action = onNodeWithContentDescription("Guide · Station 42")
            val bounds = action.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Short program action $bounds", bounds.width >= 48f && bounds.height >= 48f)
            action.requestFocus()
            action.assertIsFocused()
            assertTrue(focused)
            action.performKeyInput {
                pressKey(Key.DirectionUp)
                pressKey(Key.DirectionDown)
                pressKey(Key.Enter)
            }
            waitForIdle()
            assertEquals(listOf(-1, 1), steps)
            assertEquals(listOf(event), selected)
        }
    }

    @Test
    fun groupedDialogFocusesTheFirstAiringAndKeepsTheSelection() = runComposeUiTest {
        val first = EpgProgramEntity(
            sourceId = "src-ui", tvgIdLower = "42", title = "Bulletin", startEpochSec = 3600, endEpochSec = 3660,
        )
        val second = first.copy(title = "Weather", startEpochSec = 3660, endEpochSec = 3720)
        val clock = mutableStateOf(3620L)
        var chosen: EpgProgramEntity? = null
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                CompositionLocalProvider(LocalIsTvDevice provides true) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        GuideGroupedProgramsDialog(
                            channel, listOf(first, second), clock, zone, true, Locale.ENGLISH, false,
                            false, emptySet(), {}, { _, event, _ -> chosen = event },
                        )
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Bulletin") and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        runOnIdle { clock.value = 3680L }
        onNodeWithText("Bulletin").assertIsFocused().performClick()
        assertEquals(first, chosen)
    }

    @Test
    fun channelAndJumpAreIndependentActionsInSearch() {
        val actions = mutableListOf<String>()
        withTestDialbirdStore(
            listOf(channel), isTvDevice = true, initialSection = NavSection.TV_GUIDE, startForeground = true,
        ) { store, _ ->
            runComposeUiTest {
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true,
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                ProvidePlatformBackHost {
                                    GuideProgramSearchDialog(
                                        catalog = store.uiState.value.copy(visibleChannels = listOf(channel), isTvDevice = true),
                                        guideStore = store, onLibraryHit = {}, initialQuery = "Station",
                                        nowSec = 3600L, activeTimeZone = zone, use24Hour = true,
                                        onSearchChannels = { listOf(channel) },
                                        onSelectChannel = { actions.add("play") },
                                        onJumpToGuideChannel = { actions.add("guide") },
                                        onSelectHit = {}, onDismiss = {},
                                    )
                                }
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(channel.title).fetchSemanticsNodes().isNotEmpty() }
                val jump = hasText("Guide") and hasClickAction()
                onNode(jump and hasAnyAncestor(hasClickAction())).assertDoesNotExist()
                onNode(jump).assertIsDisplayed().performClick()
                onNodeWithText(channel.title).assertIsDisplayed().performClick()
                assertEquals(listOf("guide", "play"), actions)
            }
        }
    }
}
