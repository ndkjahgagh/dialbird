package com.dialbird.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class HomeDirectionalLayoutTest {
    private val station = ChannelEntity(
        channelId = "one", sourceId = "src-ui", streamRef = "https://example.invalid/one.ts",
        title = "Evening highlights from the national tournament",
    )
    private val modules = EnabledAppModules(iptvLive = true)

    @Composable
    private fun Feed(
        store: DialbirdStore,
        tv: Boolean,
        hero: Boolean,
        activate: () -> Unit,
    ) {
        val state = store.uiState.value.copy(isTvDevice = tv, enabledModules = modules)
        val entry = remember { FocusRequester() }
        val now = remember { mutableLongStateOf(1_720_000_000L) }
        val host = rememberPlatformArtworkHost()
        val imageLoader = remember(host) { host.defaultImageLoader() }
        val tile = HomeTile(
            key = "one",
            title = if (hero) station.title else "Station one",
            subtitle = "Final round",
            channel = station,
            activate = activate,
        )
        val feed = HomeFeed(
            hero = tile.takeIf { hero },
            continuing = emptyList(),
            live = if (hero) emptyList() else listOf(tile, tile.copy(key = "two", title = "Station two")),
            recent = emptyList(),
            favorites = emptyList(),
        )
        LazyColumn(Modifier.fillMaxSize()) {
            reimaginedHomeItems(
                feed = feed, state = state, store = store, now = now, imageLoader = imageLoader,
                jellyfinLoader = null, entryFocus = entry, focusFor = { Modifier }, canShowVod = false,
                onEntryAttachedChanged = { _, _ -> },
            )
        }
    }

    @Test
    fun tvWatchLiveFitsBelowTheHeaderAtAllFourFontScales() =
        runDesktopComposeUiTest(width = 960, height = 540) {
            withTestDialbirdStore(listOf(station), isTvDevice = true) { store, _ ->
                var fontScale by mutableFloatStateOf(1f)
                var plays = 0
                val watch = runBlocking { getString(Res.string.guide_watch_live) }
                setContent {
                    DialbirdAppTheme(locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true,
                            LocalDensity provides Density(1f, fontScale = fontScale),
                        ) {
                            Box(Modifier.fillMaxSize().padding(top = 72.dp, bottom = 24.dp)) {
                                Feed(store, tv = true, hero = true) { plays++ }
                            }
                        }
                    }
                }
                for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
                    runOnIdle { fontScale = scale }
                    waitForIdle()
                    onNodeWithText(station.title).assertIsDisplayed()
                    val button = onNodeWithText(watch).assertIsDisplayed().assertHasClickAction()
                    val node = button.fetchSemanticsNode()
                    assertEquals("CTA at $scale", node.size.height.toFloat(), node.boundsInWindow.height, 1f)
                    assertTrue("CTA below header at $scale", node.boundsInWindow.top >= 72f)
                    assertTrue("CTA above lower safe area at $scale", node.boundsInWindow.bottom <= 516f)
                }
                assertEquals(0, plays)
                onNodeWithText(watch).requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                assertEquals(1, plays)
            }
        }

    @Test
    fun firstCardCanMoveLeftToRail() = verifyRail(LayoutDirection.Ltr, FocusDirection.Left)

    @Test
    fun firstCardCanMoveRightToMirroredRail() = verifyRail(LayoutDirection.Rtl, FocusDirection.Right)

    @Test
    fun largePhoneLabelsKeepTheirTextTargetsAndOrderOnSelection() {
        val previous = Locale.getDefault()
        try {
            for (locale in listOf(Locale.ENGLISH, Locale.FRENCH, Locale.forLanguageTag("ar"))) {
                Locale.setDefault(locale)
                verifyPhoneTabs(locale)
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    private fun verifyPhoneTabs(locale: Locale) =
        runDesktopComposeUiTest(width = 360, height = 180) {
            val sections = listOf(NavSection.HOME, NavSection.TV_GUIDE, NavSection.SPORTS, NavSection.RECORDINGS)
            val layout = PhoneNavLayout(sections, setOf(NavSection.SETTINGS), showMoreButton = true)
            val accessibleLabels = runBlocking {
                sections.map { getString(DialbirdNavPolicy.navLabelRes(it, modules, compact = true)) } +
                    getString(Res.string.common_more)
            }
            val labels = runBlocking {
                accessibleLabels.toMutableList().apply {
                    this[2] = getString(Res.string.nav_sports)
                    this[3] = getString(Res.string.nav_recordings_compact)
                }
            }
            var active by mutableStateOf(NavSection.TV_GUIDE)
            var openedMore = 0
            setContent {
                DialbirdAppTheme(locale = locale) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                        PhoneBottomNavBar(layout, modules, active, { active = it }, { openedMore++ })
                    }
                }
            }
            val tab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
            onAllNodes(tab).assertCountEquals(5)
            val targets = labels.mapIndexed { index, label ->
                onNode(tab and hasText(label)).assertHasClickAction().also { node ->
                    if (label != accessibleLabels[index]) node.assert(hasContentDescription(accessibleLabels[index]))
                }
            }
            val bounds = targets.map { it.fetchSemanticsNode().boundsInWindow }
            assertTrue("$locale order $bounds", bounds.zipWithNext().all { (a, b) ->
                if (locale.language == "ar") a.left >= b.right else a.right <= b.left
            })
            for (selected in listOf(1, 3)) {
                if (selected == 3) targets[3].assertIsNotSelected().performClick()
                targets[selected].assertIsSelected()
                labels.forEachIndexed { i, label ->
                    val node = targets[i].assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                        .fetchSemanticsNode()
                    assertEquals(label, bounds[i].left, node.boundsInWindow.left, 0.1f)
                    assertEquals(label, bounds[i].right, node.boundsInWindow.right, 0.1f)
                    val results = mutableListOf<TextLayoutResult>()
                    onNodeWithText(label, useUnmergedTree = true)
                        .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
                    val text = results.single()
                    assertTrue(label, !text.hasVisualOverflow && (0 until text.lineCount).none(text::isLineEllipsized))
                    assertEquals(label, label.length, text.getLineEnd(text.lineCount - 1, visibleEnd = true))
                    if (locale == Locale.ENGLISH) assertEquals(label, 1, text.lineCount)
                }
            }
            targets.last().performClick()
            assertEquals(1, openedMore)
        }

    @Test
    fun recordingRailLabelSurvivesSelectionAndLargeText() {
        val previous = Locale.getDefault()
        try {
            for (locale in listOf(Locale.ENGLISH, Locale.FRENCH)) {
                Locale.setDefault(locale)
                verifyRecordingLabel(locale)
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    private fun verifyRecordingLabel(locale: Locale) =
        runDesktopComposeUiTest(width = 800, height = 540) {
            var compact by mutableStateOf(true)
            var fontScale by mutableFloatStateOf(1f)
            var section by mutableStateOf(NavSection.HOME)
            val label = runBlocking { getString(Res.string.nav_recordings) }
            setContent {
                DialbirdAppTheme(locale = locale) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = fontScale)) {
                        Row(Modifier.fillMaxSize()) {
                            DialbirdNavigationRail(
                                sections = listOf(NavSection.HOME, NavSection.RECORDINGS),
                                modules = EnabledAppModules(iptvLive = true, dvrRecordings = true),
                                activeSection = section,
                                onSelectSection = { section = it },
                                modifier = Modifier.fillMaxHeight(),
                                compact = compact,
                            )
                        }
                    }
                }
            }
            for (stacked in listOf(true, false)) {
                for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
                    runOnIdle { compact = stacked; fontScale = scale; section = NavSection.HOME }
                    val target = onNodeWithText(label).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                    val width = target.fetchSemanticsNode().size.width
                    for (selected in listOf(false, true)) {
                        if (selected) target.performClick().assertIsSelected() else target.assertIsNotSelected()
                        val layouts = mutableListOf<TextLayoutResult>()
                        onNodeWithText(label, useUnmergedTree = true)
                            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                        val layout = layouts.single()
                        val details = "$label compact=$stacked scale=$scale selected=$selected"
                        assertEquals(details, width, target.fetchSemanticsNode().size.width)
                        assertTrue(details, !layout.hasVisualOverflow)
                        assertTrue(details, (0 until layout.lineCount).none(layout::isLineEllipsized))
                        assertEquals(details, label.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
                        if (stacked && locale == Locale.ENGLISH) assertEquals(details, 1, layout.lineCount)
                    }
                }
            }
        }

    private fun verifyRail(direction: LayoutDirection, towardRail: FocusDirection) =
        runDesktopComposeUiTest(width = 800, height = 540) {
            withTestDialbirdStore(listOf(station), isTvDevice = false) { store, _ ->
                lateinit var focus: FocusManager
                var selected: NavSection? = null
                val openList = runBlocking {
                    getString(DialbirdNavPolicy.navLabelRes(NavSection.ALL_CHANNELS, modules))
                }
                setContent {
                    DialbirdAppTheme(locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalLayoutDirection provides direction,
                            LocalIsTvDevice provides false,
                        ) {
                            focus = LocalFocusManager.current
                            Row(Modifier.fillMaxSize()) {
                                DialbirdNavigationRail(
                                    sections = listOf(NavSection.HOME),
                                    modules = modules,
                                    activeSection = NavSection.HOME,
                                    onSelectSection = { selected = it },
                                    modifier = Modifier.fillMaxHeight(),
                                    compact = true,
                                )
                                Box(Modifier.weight(1f)) {
                                    Feed(store, tv = false, hero = false) { error("Unexpected playback") }
                                }
                            }
                        }
                    }
                }
                val rail = onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
                val first = onNodeWithText("Station one").requestFocus().assertIsFocused()
                val railX = rail.fetchSemanticsNode().boundsInWindow.center.x
                val itemX = first.fetchSemanticsNode().boundsInWindow.center.x
                assertEquals(direction == LayoutDirection.Ltr, railX < itemX)
                runOnIdle { assertTrue(focus.moveFocus(FocusDirection.Up)) }
                onNodeWithText(openList).assertIsFocused()
                runOnIdle { assertTrue(focus.moveFocus(FocusDirection.Down)) }
                first.assertIsFocused()
                runOnIdle { assertTrue(focus.moveFocus(towardRail)) }
                rail.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                assertEquals(NavSection.HOME, selected)
            }
        }
}
