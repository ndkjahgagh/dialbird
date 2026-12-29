package com.dialbird.app.ui.guide

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.key.Key
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.layout.layout
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalTestApi::class)
class CompactGuideRegressionTest {
    @Test
    fun partialProgramAtLargeTypeAvoidsBrokenWordsAndRecoversBothLinesAfterPan() {
        for (direction in LayoutDirection.entries) runComposeUiTest {
            val pan = ScrollState(0)
            val title = "Show 0 Slot 4"
            lateinit var scope: kotlinx.coroutines.CoroutineScope
            setContent {
                scope = rememberCoroutineScope()
                ProvideAppResourceLocale(Locale.ENGLISH) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalDensity provides Density(1f, 2f),
                            LocalLayoutDirection provides direction,
                            LocalIsTvDevice provides false,
                        ) {
                            Column(Modifier.width(240.dp)) {
                                Box(Modifier.horizontalScroll(pan).width(320.dp).height(20.dp))
                                Box(Modifier.followTimeline(pan, 320.dp).height(120.dp)) {
                                    androidx.compose.foundation.layout.Row {
                                        Box(Modifier.width(160.dp))
                                        Box(Modifier.width(160.dp)) {
                                            TimelineProgramCell(
                                                isGroup = false, title = title, a11yDescription = "Station 0, $title",
                                                wrapTitle = true, showTimeLeft = false, inspectorFocus = null,
                                                isLive = false, isPastCatchup = false, channelOptionsActionLabel = "Options",
                                                longPressScope = scope, onFocused = {}, onLongClick = {}, onClick = {},
                                                labelModifier = Modifier.visibleTimelineLabel(pan, 320.dp, 0.5),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            fun label(): TextLayoutResult {
                val layouts = mutableListOf<TextLayoutResult>()
                onNodeWithText(title, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                return layouts.single()
            }
            onNodeWithContentDescription("Station 0, $title").assertIsDisplayed()
            assertEquals(1, label().lineCount)
            assertTrue(label().isLineEllipsized(0))
            runOnIdle { scope.launch { pan.scrollTo(pan.maxValue) } }
            waitForIdle()
            val settled = label()
            assertEquals(2, settled.lineCount)
            assertFalse(settled.isLineEllipsized(1))
        }
    }

    @Test
    fun timelineHoverHighlightsWithoutTakingFocusAndRestoresTheOriginalFill() = runComposeUiTest {
        var entered = 0
        var exited = 0
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                CompositionLocalProvider(LocalIsTvDevice provides false) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(220.dp, 60.dp).testTag("target")) {
                            TimelineProgramCell(
                                isGroup = false, title = "News", a11yDescription = "Evening News",
                                wrapTitle = false, showTimeLeft = false, inspectorFocus = null,
                                isLive = false, isPastCatchup = false, channelOptionsActionLabel = "Options",
                                longPressScope = rememberCoroutineScope(), onFocused = {},
                                onHoverEnter = { entered++ }, onHoverExit = { exited++ },
                                onLongClick = {}, onClick = {},
                            )
                        }
                    }
                }
            }
        }
        val tile = onNodeWithTag("target")
        fun fill() = tile.captureToImage().toPixelMap().let { it[it.width * 3 / 4, it.height / 2] }
        val before = fill()
        tile.performMouseInput { enter(center) }
        waitForIdle()
        assertEquals(1, entered)
        assertTrue("Hover must change the cell fill", fill() != before)
        onNodeWithContentDescription("Evening News").assertIsNotFocused()
        tile.performMouseInput { exit() }
        waitForIdle()
        assertEquals(1, exited)
        assertEquals(before, fill())
    }

    @Test
    fun verticalWheelMovesTheGuideStripOnceInBothDirections() {
        for (direction in LayoutDirection.entries) runComposeUiTest {
            val pan = ScrollState(0)
            setContent {
                CompositionLocalProvider(LocalLayoutDirection provides direction, LocalDensity provides Density(1f)) {
                    Box(
                        Modifier.size(160.dp, 64.dp).testTag("actions")
                            .guideRowOverflow(pan, androidx.compose.ui.graphics.Color.Black)
                            .horizontalScroll(pan),
                    ) {
                        Box(Modifier.width(640.dp).height(64.dp))
                    }
                }
            }
            val actions = onNodeWithTag("actions")
            actions.performMouseInput { enter(center); scroll(1f) }
            waitForIdle()
            assertEquals(48, pan.value)
            actions.performMouseInput { scroll(-1f) }
            waitForIdle()
            assertEquals(0, pan.value)
        }
    }

    @Test
    fun largeTimeLabelsUseFewerSlotsWithoutLosingHalfHourPrecision() {
        assertEquals(6, guideVisibleSlots(652.dp, 1f))
        assertEquals(4, guideVisibleSlots(652.dp, 2f))
        assertEquals(2, guideVisibleSlots(245.dp, 2f))
    }

    @Test
    fun channelNumbersAreAnnouncedWithoutMovingFocus() = runComposeUiTest {
        val number = androidx.compose.runtime.mutableStateOf("42")
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                Box {
                    Box(Modifier.size(32.dp).testTag("channel").focusable())
                    TvGuideKeypadOverlay(number.value, isOverflow = false)
                }
            }
        }
        val polite = SemanticsMatcher.expectValue(
            SemanticsProperties.LiveRegion, androidx.compose.ui.semantics.LiveRegionMode.Polite,
        )
        val channel = onNodeWithTag("channel")
        channel.requestFocus()
        val noTarget = SemanticsMatcher.keyNotDefined(SemanticsProperties.Focused)
        onNode(polite and hasText("42")).assertIsDisplayed().assert(noTarget)
        channel.assertIsFocused()
        runOnIdle { number.value = "423" }
        onNode(polite and hasText("423")).assertIsDisplayed().assert(noTarget)
        channel.assertIsFocused()
    }

    @Test
    fun stationaryPointerKeepsTheGridInPlaceAsSpotlightMetadataChanges() {
        val first = channels.first()
        val start = System.currentTimeMillis() / 1000 - 600
        val show = EpgProgramEntity(
            sourceId = first.sourceId, tvgIdLower = "station", title = "Evening bulletin",
            startEpochSec = start, endEpochSec = start + 7200,
        )
        val title = androidx.compose.runtime.mutableStateOf(show.title)
        withTestDialbirdStore(channels, isTvDevice = false, initialSection = NavSection.TV_GUIDE) { store, _ ->
            runComposeUiTest {
                val initial = store.uiState.value.copy(
                    tvGuideGridMode = true, visibleChannels = channels, previewInGuide = false,
                    favoriteChannelIds = setOf(first.channelId),
                )
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalDensity provides Density(1f),
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                ProvidePlatformBackHost {
                                    val event = show.copy(title = title.value)
                                    val state = initial.copy(epgByChannelId = mapOf(first.channelId to listOf(event)))
                                    Box(Modifier.size(980.dp, 720.dp)) {
                                        TvGuideScreen(state, store, isPhoneCompact = false)
                                    }
                                }
                            }
                        }
                    }
                }
                val row = hasText(first.title) and hasClickAction()
                waitUntil(timeoutMillis = 5_000) { onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
                val station = onAllNodes(row).onLast()
                val startBounds = station.fetchSemanticsNode().boundsInRoot
                station.performMouseInput { enter(center) }
                repeat(6) { index ->
                    runOnIdle { title.value = if (index % 2 == 0) "Detailed news ".repeat(20) else show.title }
                    mainClock.advanceTimeBy(5_000)
                    waitForIdle()
                    assertEquals(startBounds, station.fetchSemanticsNode().boundsInRoot)
                }
                station.performMouseInput { exit() }
                station.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Favorite channel"))
            }
        }
    }

    @Test
    fun onePanRangeKeepsLongCellTextInViewInBothDirections() {
        for (direction in LayoutDirection.entries) runComposeUiTest {
            val pan = ScrollState(0)
            setContent {
                CompositionLocalProvider(LocalLayoutDirection provides direction, LocalDensity provides Density(1f)) {
                    Column(Modifier.width(220.dp)) {
                        Box(Modifier.horizontalScroll(pan).width(624.dp).height(24.dp))
                        Box(Modifier.followTimeline(pan, 624.dp).height(48.dp)) {
                            Box(Modifier.visibleTimelineLabel(pan, 624.dp, 0.0)) {
                                Box(Modifier.size(32.dp).testTag("program-title"))
                            }
                        }
                    }
                }
            }
            waitForIdle()
            assertEquals(404, pan.maxValue)
            val initial = onNodeWithTag("program-title").getUnclippedBoundsInRoot()
            runOnIdle { pan.dispatchRawDelta(380f) }
            waitForIdle()
            assertEquals(380, pan.value)
            assertEquals(initial, onNodeWithTag("program-title").getUnclippedBoundsInRoot())
            onNodeWithTag("program-title").assertIsDisplayed()
            assertEquals(1, onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
                .fetchSemanticsNodes().size)
        }
    }

    @Test
    fun panningMovesLabelsWithoutRemeasuringEachGlyphRunUntilSettle() = runComposeUiTest {
        val pan = ScrollState(0)
        val measures = java.util.concurrent.atomic.AtomicInteger()
        lateinit var scope: kotlinx.coroutines.CoroutineScope
        setContent {
            scope = rememberCoroutineScope()
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                Column(Modifier.width(220.dp)) {
                    Box(Modifier.horizontalScroll(pan).width(624.dp).height(24.dp))
                    Box(Modifier.followTimeline(pan, 624.dp).height(48.dp)) {
                        // Partially visible at first, fully visible after the pan.
                        Box(Modifier.visibleTimelineLabel(pan, 624.dp, 0.25)) {
                            Box(Modifier.layout { measurable, constraints ->
                                measures.incrementAndGet()
                                val child = measurable.measure(constraints)
                                layout(child.width, child.height) { child.place(0, 0) }
                            }.size(160.dp, 24.dp).testTag("panning-label"))
                        }
                    }
                }
            }
        }
        waitForIdle()
        val label = onNodeWithTag("panning-label")
        assertEquals(44.dp, label.getUnclippedBoundsInRoot().run { right - left })
        measures.set(0)
        mainClock.autoAdvance = false
        try {
            runOnUiThread {
                scope.launch {
                    pan.scroll {
                        repeat(16) {
                            scrollBy(9f)
                            androidx.compose.runtime.withFrameNanos { }
                        }
                    }
                }
            }
            repeat(20) { mainClock.advanceTimeByFrame() }
        } finally {
            mainClock.autoAdvance = true
        }
        waitForIdle()
        assertEquals(144, pan.value)
        assertFalse(pan.isScrollInProgress)
        assertEquals(160.dp, label.getUnclippedBoundsInRoot().run { right - left })
        assertTrue("Measured label ${measures.get()} times in 16 frames", measures.get() in 1..3)
    }

    @Test
    fun tvRowsFitLabelsAndProgressWhenCompactOrUsingTallScripts() {
        assertEquals(48f, guideTvRowMinimumHeight(1f, false, true))
        assertTrue(guideTvRowMinimumHeight(1.25f, true, false) >= 58f)
        assertEquals(0, timelineLabelShift(90, 120, 100))
        assertEquals(30, timelineLabelShift(150, 120, 100))
        assertEquals(100, timelineLabelShift(400, 120, 100))
    }

    private val channels = List(12) { index ->
        ChannelEntity(
            sourceId = "src-ui", channelId = "station-$index", title = "Station $index",
            streamRef = "https://example.invalid/$index.ts", bucket = "Local",
            hasCatchup = true, catchupDays = 3,
        )
    }

    @Test
    fun guideStillShowsAStationWithNoXmltvInShortLandscapeAndLargeText() {
        withTestDialbirdStore(channels, isTvDevice = false, initialSection = NavSection.TV_GUIDE) { store, _ ->
            for ((width, height, scale) in listOf(Triple(640, 196, 1f), Triple(800, 230, 1f), Triple(360, 500, 2f))) {
                runComposeUiTest {
                    val state = store.uiState.value.copy(
                        tvGuideGridMode = true, visibleChannels = channels,
                        guideHealth = GuideHealthSummary(status = GuideHealthStatus.NO_GUIDE_CONFIGURED, shouldShowBanner = true),
                    )
                    setContent {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalDensity provides Density(1f, scale),
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                ProvidePlatformBackHost {
                                    Box(Modifier.size(width.dp, height.dp)) {
                                        TvGuideScreen(state, store, TimeZone.getTimeZone("UTC"), isPhoneCompact = true)
                                    }
                                }
                            }
                        }
                    }
                    onNodeWithText("No guide configured").assertIsDisplayed()
                    val row = hasText("Station 0") and hasClickAction()
                    waitUntil(timeoutMillis = 5_000) { onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
                    val station = onAllNodes(row).onFirst().assertIsDisplayed()
                    assertTrue("Station target clipped at $width x $height", station.fetchSemanticsNode().boundsInRoot.height >= 48f)
                }
            }
        }
    }

    @Test
    fun unevenSlotWidthsShareExactEdgesWithProgrammeCellsInBothDirections() {
        // A weighted Row places the spare pixel first. At 625 px it belongs to slot 3.
        val edges = listOf(0, 104, 208, 313, 417, 521, 625)
        for (direction in LayoutDirection.entries) runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalLayoutDirection provides direction, LocalDensity provides Density(1f)) {
                    TimelineHeaderSlots(Modifier.width(625.dp).testTag("scale")) {
                        repeat(6) { Box(Modifier.height(24.dp).testTag("time-$it")) }
                    }
                }
            }
            val origin = onNodeWithTag("scale").getUnclippedBoundsInRoot().left
            repeat(6) { index ->
                val cell = onNodeWithTag("time-$index").getUnclippedBoundsInRoot()
                val left = if (direction == LayoutDirection.Ltr) edges[index] else 625 - edges[index + 1]
                assertEquals(left.dp, cell.left - origin)
                assertEquals((edges[index + 1] - edges[index]).dp, cell.right - cell.left)
                assertEquals(edges[index], timelineCellStart(index * 1800.0 / 10800, 625))
                assertEquals(edges[index + 1], timelinePixel((index + 1) * 1800.0 / 10800, 625))
            }
        }
        assertEquals(624, timelineCellStart(10799.0 / 10800, 625))
        assertEquals(625, timelinePixel(1.0, 625))
    }

    @Test
    fun compactTimelineSpansAtLeastTheActualHeaderViewport() {
        assertEquals(624.dp, guideTimelineWidth(360.dp, 144.dp, 6))
        assertEquals(640.dp, guideTimelineWidth(800.dp, 160.dp, 6))
        assertEquals(864.dp, guideTimelineWidth(1024.dp, 160.dp, 6))
        assertEquals(912.dp, guideTimelineWidth(640.dp, 208.dp, 6, labelScale = 2f))
    }

    @Test
    fun nowRestoresTheTimeStripOnRepeatedTapsAndAfterDayNavigation() {
        withTestDialbirdStore(channels, isTvDevice = false, initialSection = NavSection.TV_GUIDE) { store, _ ->
            for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
                runComposeUiTest {
                    val state = store.uiState.value.copy(
                        tvGuideGridMode = true, visibleChannels = channels, guideHealth = GuideHealthSummary(),
                    )
                    setContent {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                                    Box(Modifier.size(360.dp, 680.dp)) {
                                        TvGuideScreen(state, store, TimeZone.getTimeZone("UTC"), isPhoneCompact = true)
                                    }
                                }
                            }
                        }
                    }
                    val marker = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Current time slot")
                    val header = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(marker)
                    onNode(marker).assertIsDisplayed()
                    onNode(header).performTouchInput {
                        if (direction == LayoutDirection.Rtl) swipeRight() else swipeLeft()
                    }
                    waitForIdle()
                    onNode(marker).assertIsNotDisplayed()
                    val now = onNodeWithText("Now")
                    now.assertIsNotSelected()
                    repeat(2) {
                        now.performClick()
                        waitForIdle()
                        now.assertIsSelected()
                        onNode(marker).assertIsDisplayed()
                    }
                    onNodeWithText("Tomorrow").performScrollTo().performClick()
                    onNode(marker).assertDoesNotExist()
                    now.performScrollTo().performClick()
                    onNode(marker).assertIsDisplayed()
                }
            }
        }
    }

    @Test
    fun largeTextEmptyGuideCanScrollToAddSource() =
        withTestDialbirdStore(emptyList(), isTvDevice = false, initialSection = NavSection.TV_GUIDE) { store, _ ->
            runComposeUiTest {
                val state = store.uiState.value.copy(sources = emptyList(), visibleChannels = emptyList())
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalDensity provides Density(1f, 2f),
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                Box(Modifier.size(640.dp, 190.dp)) {
                                    TvGuideScreen(state, store, isPhoneCompact = true)
                                }
                            }
                        }
                    }
                }
                onNodeWithText("Add source").performScrollTo().assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 5_000) { store.uiState.value.activeSection == NavSection.SETTINGS }
            }
        }

    @Test
    fun focusedAndHoveredGapsRepublishWithoutAnotherInputEvent() {
        for (hover in listOf(false, true)) runComposeUiTest {
            val status = androidx.compose.runtime.mutableStateOf(GuideGapState.LOADING)
            var published = GuideGapState.NONE
            setContent {
                ProvideAppResourceLocale(Locale.ENGLISH) {
                    CompositionLocalProvider(LocalIsTvDevice provides !hover) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            val current = status.value
                            Box(Modifier.size(260.dp, 72.dp).testTag("gap-container")) {
                                TimelineProgramCell(
                                    isGroup = false, title = current.name, a11yDescription = "Station 0 gap",
                                    wrapTitle = false, showTimeLeft = false, inspectorFocus = null,
                                    isLive = false, isPastCatchup = false, gapState = current,
                                    cellStartSec = 900L, cellEndSec = 1800L, channelOptionsActionLabel = "Options",
                                    longPressScope = rememberCoroutineScope(),
                                    onFocused = { if (!hover) published = current },
                                    onHoverEnter = { if (hover) published = current },
                                    onLongClick = {}, onClick = {},
                                )
                            }
                        }
                    }
                }
            }
            val cell = onNodeWithContentDescription("Station 0 gap")
            if (hover) onNodeWithTag("gap-container").performMouseInput { enter(center) } else cell.requestFocus()
            for (expected in listOf(GuideGapState.LOADING, GuideGapState.UNKNOWN, GuideGapState.LOADING, GuideGapState.UNAVAILABLE)) {
                runOnIdle { status.value = expected }
                onNodeWithText(expected.name, useUnmergedTree = true).assertIsDisplayed()
                if (!hover) cell.assertIsFocused()
                runOnIdle { assertEquals(expected, published) }
            }
        }
    }

    @Test
    fun emptyFilterCannotRetainOrReopenADateDialog() =
        withTestDialbirdStore(channels, isTvDevice = true, initialSection = NavSection.TV_GUIDE) { store, _ ->
            runComposeUiTest {
                val empty = androidx.compose.runtime.mutableStateOf(false)
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true,
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                ProvidePlatformBackHost {
                                    TvGuideScreen(
                                        store.uiState.value.copy(
                                            tvGuideGridMode = true, tvGuideFavoritesOnly = empty.value,
                                            visibleChannels = channels, favoriteChannelIds = emptySet(),
                                        ),
                                        store, isPhoneCompact = false,
                                    )
                                }
                            }
                        }
                    }
                }
                val date = onNodeWithText("Date & time")
                date.performScrollTo().performClick()
                onNode(isDialog()).assertExists()
                runOnIdle { empty.value = true }
                waitUntil(timeoutMillis = 5_000) { onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
                date.assertDoesNotExist()
                val search = onNodeWithText("Search")
                search.performScrollTo().requestFocus()
                search.performKeyInput { pressKey(Key.Four) }
                onNodeWithText("4").assertIsDisplayed()
                search.performKeyInput { pressKey(Key.Escape) }
                onNodeWithText("4").assertDoesNotExist()
                runOnIdle { empty.value = false }
                date.performScrollTo().assertIsDisplayed()
                onNode(isDialog()).assertDoesNotExist()
            }
        }

    @Test
    fun replayListOffersTheActualEndedEventInsteadOfOpeningLive() {
        val channel = channels.first().copy(
            catchupType = "default",
            catchupSource = "https://example.invalid/archive/{utc}.m3u8",
        )
        val now = System.currentTimeMillis() / 1000
        fun program(title: String, start: Long) = EpgProgramEntity(
            sourceId = channel.sourceId, tvgIdLower = "station", title = title,
            startEpochSec = start, endEpochSec = start + 900,
        )
        val earlier = program("Morning archive", now - 7200)
        val recent = program("Lunchtime archive", now - 3600)
        withTestDialbirdStore(
            listOf(channel), isTvDevice = false, initialSection = NavSection.TV_GUIDE, startForeground = true,
        ) { store, engine ->
            runComposeUiTest {
                val state = store.uiState.value.copy(
                    tvGuideGridMode = false, tvGuideReplaysOnly = true, visibleChannels = listOf(channel),
                    replayWindowProgramsByChannelId = mapOf(channel.channelId to listOf(earlier, recent)),
                    epgByChannelId = mapOf(channel.channelId to listOf(program("Tomorrow", now + 86400))),
                )
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                ProvidePlatformBackHost { TvGuideScreen(state, store, isPhoneCompact = true) }
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(recent.title).fetchSemanticsNodes().isNotEmpty() }
                onNodeWithText(recent.title).performClick()
                onNodeWithText("Tomorrow").assertDoesNotExist()
                onNodeWithText(earlier.title).assertIsDisplayed().performClick()
                onNodeWithText(earlier.title).assertIsDisplayed()
                assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
                assertTrue(store.uiState.value.guidePreviewChannelId.isNullOrEmpty())
                onNodeWithText("Play Catch-Up Replay").assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 5_000) { engine.openedUrls.isNotEmpty() }
                assertEquals(listOf("https://example.invalid/archive/${earlier.startEpochSec}.m3u8"), engine.openedUrls)
                assertFalse(engine.openedConfigs.single().isLive)
                assertEquals(earlier.startEpochSec, store.uiState.value.singlePlayer.currentProgramStartSec)
            }
        }
    }
}
