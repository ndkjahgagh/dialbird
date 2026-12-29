package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.ui.browse.AllChannelsScreen
import com.dialbird.app.ui.browse.BindReorderFocusEffect
import com.dialbird.app.ui.browse.BrowseGroupsAndOrderDialog
import com.dialbird.app.ui.browse.ReorderFocusTarget
import com.dialbird.app.ui.browse.FavoritesScreen
import com.dialbird.app.ui.guide.GuideAutoPreviewPolicy
import com.dialbird.app.ui.guide.ProgramDetailHost
import com.dialbird.app.ui.guide.TvGuideScreen
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.vod.FocusLibrarySearch
import com.dialbird.app.ui.vod.LibrarySearchTarget
import com.dialbird.app.ui.vod.LocalLibrarySearch
import com.dialbird.app.ui.vod.OnDemandScreen
import com.dialbird.app.ui.vod.observeLibraryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTestApi::class)
class ChannelListPreviewUiTest {

    private fun withChannelListUiEnv(
        channels: List<ChannelEntity>,
        favorites: List<String> = emptyList(),
        isTvDevice: Boolean = false,
        initialSection: NavSection = NavSection.ALL_CHANNELS,
        block: (
            store: DialbirdStore,
            engine: RecordingStubPlaybackEngine,
        ) -> Unit,
    ) = withTestDialbirdStore(
        channels = channels,
        favorites = favorites,
        isTvDevice = isTvDevice,
        initialSection = initialSection,
        startForeground = true,
        markFirstFrameRendered = true,
        threadName = "dialbird-ch-preview-ui-main",
        tempDirPrefix = "dialbird-ch-preview-ui-",
        block = block,
    )

    @Test
    @OptIn(InternalComposeUiApi::class)
    fun undefinedDesktopKeysDoNotInsertTextAndUnicodeRemainsPrintable() {
        fun result(code: Int) =
            KeyEvent(key = Key.F11, type = KeyEventType.KeyDown, codePoint = code).dialbirdKeyChar()

        assertEquals(DialbirdKeyCharResult.None, result(java.awt.event.KeyEvent.CHAR_UNDEFINED.code))
        assertEquals(DialbirdKeyCharResult.None, result('\n'.code))
        assertEquals(DialbirdKeyCharResult.None, result(0xd800))
        assertEquals(DialbirdKeyCharResult.Printable("é"), result('é'.code))
        assertEquals(DialbirdKeyCharResult.Printable("📺"), result(0x1f4fa))
    }

    @Test
    fun libraryEntryTracksOnlyTheMountedProviderAndFallsBackOnDetach() = runComposeUiTest {
        val entry = FocusRequester()
        val nested = FocusRequester()
        val fallback = FocusRequester()
        val tracker = LibrarySearchTarget(entry)
        val stage = mutableStateOf("first")
        val enabled = mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalLibrarySearch provides tracker) {
                DialbirdAppTheme {
                    androidx.compose.foundation.layout.Column {
                        androidx.compose.material3.Button(onClick = {}, modifier = Modifier.focusRequester(fallback)) {
                            androidx.compose.material3.Text("Header")
                        }
                        androidx.compose.material3.Button(
                            onClick = {}, modifier = Modifier.observeLibraryEntry(nested).focusRequester(nested),
                        ) { androidx.compose.material3.Text("Body") }
                        if (stage.value.isNotEmpty()) androidx.compose.runtime.key(stage.value) {
                            androidx.compose.material3.Button(
                                onClick = {}, enabled = enabled.value,
                                modifier = Modifier.observeLibraryEntry(entry, enabled.value).focusRequester(entry),
                            ) { androidx.compose.material3.Text(stage.value) }
                        }
                    }
                }
            }
        }
        fun checkEntry(expected: String?) {
            waitForIdle()
            runOnIdle {
                assertEquals(expected != null, tracker.entryAttached)
                val target = if (tracker.entryAttached) entry else fallback
                assertTrue(target.requestFocusSafely())
            }
            onNodeWithText(expected ?: "Header").assertIsFocused()
        }
        checkEntry("first")
        runOnIdle { enabled.value = false }
        checkEntry(null)
        runOnIdle { enabled.value = true }
        checkEntry("first")
        runOnIdle { stage.value = "" }
        checkEntry(null)
        runOnIdle { stage.value = "replacement" }
        checkEntry("replacement")
    }

    @Test
    fun libraryEntryMovesBetweenSourceHeaderAndPlexSignIn() = runComposeUiTest {
        withChannelListUiEnv(emptyList(), isTvDevice = true) { store, _ ->
            val entry = FocusRequester()
            val tracker = LibrarySearchTarget(entry)
            val plexOnly = mutableStateOf(false)
            val visible = mutableStateOf(true)
            val state = store.uiState.value.copy(isTvDevice = true, activeSection = NavSection.VOD_LIBRARY)
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalLibrarySearch provides tracker,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        val modules = state.enabledModules.copy(
                            iptvLive = false, sportsHub = false, dvrRecordings = false,
                            iptvVod = !plexOnly.value, plex = true, jellyfin = false,
                        )
                        if (visible.value) OnDemandScreen(
                            state.copy(enabledModules = modules), store,
                            isPhoneCompact = false, contentEntryFocusRequester = entry,
                        )
                    }
                }
            }
            for (single in listOf(false, true, false)) {
                runOnIdle { plexOnly.value = single }
                waitForIdle()
                runOnIdle {
                    assertTrue(tracker.entryAttached)
                    assertTrue(entry.requestFocusSafely())
                }
                onNode(isFocused()).assertIsDisplayed()
            }
            runOnIdle { visible.value = false }
            waitForIdle()
            runOnIdle { assertFalse(tracker.entryAttached) }
        }
    }

    @Test
    fun libraryShortcutFallsBackToMountedHeaderAndCanFocusReplacementSearch() = runComposeUiTest {
        val search = LibrarySearchTarget().apply { pending = true }
        val server = mutableStateOf("first")
        val header = FocusRequester()
        val mounted = mutableStateOf(false)
        setContent {
            CompositionLocalProvider(LocalLibrarySearch provides search) {
                DialbirdAppTheme {
                    androidx.compose.runtime.key(server.value) {
                        val field = remember { FocusRequester() }
                        FocusLibrarySearch(field, header)
                        if (mounted.value) {
                            androidx.compose.foundation.text.BasicTextField(
                                value = server.value, onValueChange = {}, modifier = Modifier.focusRequester(field),
                            )
                        }
                    }
                    androidx.compose.material3.Button(onClick = {}, modifier = Modifier.focusRequester(header)) {
                        androidx.compose.material3.Text("Library home")
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Library home").assertIsFocused()
        runOnIdle {
            assertFalse(search.pending)
            mounted.value = true
            search.pending = true
        }
        waitForIdle()
        onNode(hasSetTextAction()).assertIsFocused()
        runOnIdle {
            assertFalse(search.pending)
            server.value = "replacement"
            search.pending = true
        }
        waitForIdle()
        onNode(hasText("replacement") and hasSetTextAction()).assertIsFocused()
        runOnIdle {
            assertFalse(search.pending)
            mounted.value = false
            search.pending = true
        }
        waitForIdle()
        onNode(hasSetTextAction()).assertDoesNotExist()
        onNodeWithText("Library home").assertIsFocused()
        runOnIdle { assertFalse(search.pending) }
    }

    @Test
    @OptIn(InternalComposeUiApi::class)
    fun desktopCtrlFFocusesAllChannelsFromRailAndReleasesOnNavigation() = runComposeUiTest {
        val search = DesktopDirectorySearch()
        val ctrlF = KeyEvent(key = Key.F, type = KeyEventType.KeyDown, isCtrlPressed = true)
        val channel = ChannelEntity(
            channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts",
            title = "Alpha Sports HD", visibility = "visible",
        )
        withChannelListUiEnv(channels = listOf(channel)) { store, _ ->
            setContent {
                CompositionLocalProvider(LocalDesktopDirectorySearch provides search, LocalIsTvDevice provides false) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.requiredSize(width = 1000.dp, height = 720.dp)) {
                            DialbirdRootApp(viewModel = store)
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            val rail = onNode(hasText("All Channels") and isFocusable())
            rail.requestFocus()
            rail.assertIsFocused()
            runOnIdle {
                assertFalse(search.handleKeyEvent(KeyEvent(key = Key.F, type = KeyEventType.KeyDown)))
                assertFalse(search.handleKeyEvent(KeyEvent(key = Key.F, type = KeyEventType.KeyUp, isCtrlPressed = true)))
                assertTrue(search.handleKeyEvent(ctrlF))
            }
            onNode(hasSetTextAction()).assertIsFocused()
            store.selectSection(NavSection.FAVORITES)
            waitUntil(timeoutMillis = 5_000) { search.target == null }
            runOnIdle { assertFalse(search.handleKeyEvent(ctrlF)) }
        }
    }

    @Test
    fun shortTvSearchShowsProgramMatchesWithoutChannelNameMatches() = runComposeUiTest {
        val channel = ChannelEntity(
            channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts",
            title = "Alpha", visibility = "visible",
        )
        val now = System.currentTimeMillis() / 1000
        val event = EpgProgramEntity(
            sourceId = "src-ui", tvgIdLower = channel.channelId, title = "Evening Match",
            startEpochSec = now + 600, endEpochSec = now + 1800,
        )
        withChannelListUiEnv(listOf(channel), isTvDevice = true) { store, _ ->
            val state = store.uiState.value.copy(
                visibleChannels = listOf(channel), hasLoadedCatalog = true,
                directorySearchQuery = "Evening", ftsSearchChannelIds = emptySet(),
                epgSearchResults = listOf(com.dialbird.app.EpgSearchResult(channel, event)),
            )
            val height = mutableStateOf(396)
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.requiredSize(864.dp, height.value.dp)) { AllChannelsScreen(state, store) }
                    }
                }
            }
            val result = onNode(hasText(event.title) and hasClickAction())
            for (available in listOf(396, 519, 520, 521, 649, 650, 651)) {
                runOnIdle { height.value = available }
                waitForIdle()
                result.assertIsDisplayed().requestFocus()
                result.assertIsFocused()
            }
        }
    }

    @Test
    fun reorderRestoresMountedFallbackWhenMovedChannelDisappears() = runComposeUiTest {
        val fallback = FocusRequester()
        val missing = FocusRequester()
        var consumed = false
        setContent {
            DialbirdAppTheme {
                BindReorderFocusEffect(
                    orderedKeys = listOf("other"), target = ReorderFocusTarget("removed", 1, 0),
                    focusRequester = missing, fallback = fallback, onConsumed = { consumed = true },
                )
                androidx.compose.material3.Button(onClick = {}, modifier = Modifier.focusRequester(fallback)) {
                    androidx.compose.material3.Text("Back to groups")
                }
            }
        }
        waitForIdle()
        onNodeWithText("Back to groups").assertIsFocused()
        runOnIdle { assertTrue(consumed) }
    }

    @Test
    fun movingAChannelToTheEndKeepsFocusOnItsRemainingAction() = runComposeUiTest {
        val channels = listOf("Alpha", "Bravo").map { name ->
            ChannelEntity(
                channelId = name, sourceId = "src-ui", streamRef = "https://example.invalid/$name.ts",
                title = name, bucket = "Local", visibility = "visible",
            )
        }
        withChannelListUiEnv(channels, isTvDevice = true) { store, _ ->
            val input = mutableStateOf(store.uiState.value.copy(
                visibleChannels = channels, allEnabledChannels = channels, buckets = listOf("Local"),
            ))
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        BrowseGroupsAndOrderDialog(
                            state = input.value, viewModel = store, reorderGroupName = "Local",
                            onChangeReorderGroup = {}, onDismiss = {},
                        )
                    }
                }
            }
            val move = "Move Alpha down"
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasContentDescription(move)).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithContentDescription(move).requestFocus()
            onNodeWithContentDescription(move).assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            // Apply the next catalog projection independently of database timing.
            runOnIdle { input.value = input.value.copy(visibleChannels = channels.reversed()) }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasContentDescription("Move Alpha up") and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("No visible channels in this group.").assertDoesNotExist()
        }
    }

    @Test
    fun shortTvFavoritesRetainsRecentChannelsAndSavedChannelsTogether() = runComposeUiTest {
        val channels = listOf("Alpha", "Bravo").map { name ->
            ChannelEntity(
                channelId = name, sourceId = "src-ui", streamRef = "https://example.invalid/$name.ts",
                title = name, visibility = "visible",
            )
        }
        withChannelListUiEnv(channels, favorites = listOf("Bravo"), isTvDevice = true, initialSection = NavSection.FAVORITES) { store, _ ->
            val input = store.uiState.value.copy(
                visibleChannels = channels, allEnabledChannels = channels, hasLoadedCatalog = true,
                favoriteOrderIds = listOf("Bravo"), favoriteChannelIds = setOf("Bravo"),
                recentChannelIds = listOf("Alpha"), previewInGuide = false,
            )
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.requiredSize(864.dp, 396.dp)) { FavoritesScreen(input, store) }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Recently Watched").assertIsDisplayed()
            onNode(hasText("Alpha") and hasClickAction()).assertIsDisplayed()
            onNode(hasText("Bravo") and hasClickAction()).assertIsDisplayed()
        }
    }

    @Test
    fun allChannelsReusesFilteredResultsUntilSearchChanges() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha Sports", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo News", visibility = "visible"),
        )
        val lookups = AtomicInteger()
        val matches = object : Set<String> by setOf("ch-1") {
            override fun contains(element: String): Boolean {
                lookups.incrementAndGet()
                return element == "ch-1"
            }
        }
        withChannelListUiEnv(channels) { store, _ ->
            val input = mutableStateOf(
                store.uiState.value.copy(
                    visibleChannels = channels, directorySearchQuery = "Alpha", ftsSearchChannelIds = matches,
                ),
            )
            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides bridge) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.requiredSize(1000.dp, 720.dp)) {
                            AllChannelsScreen(state = input.value, viewModel = store)
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Alpha Sports") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasText("Alpha Sports") and hasClickAction()).assertIsDisplayed()
            val before = runOnIdle { lookups.get() }
            assertTrue(before > 0)
            runOnIdle { input.value = input.value.copy(use24HourTime = !input.value.use24HourTime) }
            runOnIdle {
                assertEquals("Changing clock format must not rescan the playlist", before, lookups.get())
                input.value = input.value.copy(directorySearchQuery = "Bravo", ftsSearchChannelIds = setOf("ch-2"))
            }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Bravo News") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasText("Alpha Sports") and hasClickAction()).assertDoesNotExist()
        }
    }

    @Test
    fun allChannelsRestoresFocusToTheReturnedChannelInAFilteredList() = runComposeUiTest {
        val channels = (1..40).map {
            ChannelEntity(channelId = "ch-$it", sourceId = "src-ui", streamRef = "https://example.invalid/$it.ts", title = "Station $it.", visibility = "visible")
        }
        val favorites = channels.map { it.channelId }.filterIndexed { i, _ -> i % 2 == 1 }
        withChannelListUiEnv(channels, favorites = favorites, isTvDevice = true) { store, _ ->
            val state = store.uiState.value.copy(
                visibleChannels = channels,
                favoriteChannelIds = favorites.toSet(),
                directoryFavoritesOnly = true,
                lastReturnedChannelId = "ch-30",
                pendingDirectoryFocusRestore = true,
                returnToDirectoryFocusSeq = 1,
            )
            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(LocalIsTvDevice provides true, LocalDialbirdPlatformUi provides bridge) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.requiredSize(1000.dp, 720.dp)) { AllChannelsScreen(state = state, viewModel = store) }
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Station 30.") and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasText("Station 29.") and hasClickAction()).assertDoesNotExist()
        }
    }

    @Test
    fun allChannelsFirstClickPreviewsAndSecondClickOpensFullscreen() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha Sports HD", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo News HD", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = false, initialSection = NavSection.ALL_CHANNELS) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            AllChannelsScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Bravo News") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
            }

            // First click starts inline mini-preview without opening fullscreen.
            onNodeWithText("Bravo News HD").assertDoesNotExist()
            onNode(hasText("Bravo News") and hasClickAction()).performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.guidePreviewChannelId == "ch-2" }
            assertFalse(store.uiState.value.singlePlayer.isSinglePlayerOpen)
            onNodeWithText("Watch live").assertIsDisplayed()
            onNodeWithContentDescription("Stop preview").assertIsDisplayed()

            // Clicking Stop preview closes mini-preview and releases slot 0; clicking the channel row again re-previews, and 2nd click opens fullscreen.
            onNodeWithContentDescription("Stop preview").performClick()
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == null && engine.slots.value[0] == null
            }
            assertNull(engine.slots.value[0])

            onNode(hasText("Bravo News") and hasClickAction()).performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.guidePreviewChannelId == "ch-2" }

            onNode(hasText("Bravo News") and hasClickAction()).performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.singlePlayer.isSinglePlayerOpen }
            assertEquals("ch-2", store.uiState.value.singlePlayer.activeChannelId)
            assertEquals("Bravo News", store.uiState.value.singlePlayer.title)
        }
    }

    @Test
    fun favoritesScreenReorderModeStopsActivePreview() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Fav One", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Fav Two", visibility = "visible"),
        )
        withChannelListUiEnv(
            channels = channels,
            favorites = listOf("ch-1", "ch-2"),
            isTvDevice = false,
            initialSection = NavSection.FAVORITES,
        ) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            FavoritesScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Fav Two") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
            }
            onNode(hasText("Fav Two") and hasClickAction()).performClick()
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.guidePreviewChannelId == "ch-2" }

            onNodeWithText("Reorder").performClick()
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == null && engine.slots.value[0] == null
            }
            assertNull(store.uiState.value.guidePreviewChannelId)
            assertNull(engine.slots.value[0])
        }
    }

    @Test
    fun tvGuideListViewAndAllChannelsAutoPreviewDebouncesRapidFocusBeforeDwellSettles() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Rapid One", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Rapid Two", visibility = "visible"),
            ChannelEntity(channelId = "ch-3", sourceId = "src-ui", streamRef = "https://example.invalid/3.ts", title = "Rapid Three", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = true, initialSection = NavSection.TV_GUIDE) { store, engine ->
            store.setTvGuideGridMode(false)
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(true)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            TvGuideScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Rapid Three") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }

            // Move focus rapidly across rows before 750ms elapses; intermediate ch-2 must be skipped.
            mainClock.autoAdvance = false
            try {
                onNode(hasText("Rapid One") and isFocusable()).requestFocus()
                mainClock.advanceTimeBy(50L)
                onNode(hasText("Rapid Two") and isFocusable()).requestFocus()
                mainClock.advanceTimeBy(50L)
                onNode(hasText("Rapid Three") and isFocusable()).requestFocus()
                mainClock.advanceTimeBy(50L)
                assertFalse("Transient ch-2 must be debounced", engine.openedChannelIds.contains("ch-2"))
            } finally {
                mainClock.autoAdvance = true
            }

            mainClock.advanceTimeBy(GuideAutoPreviewPolicy.DWELL_DELAY_MS + 100L)
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == "ch-3" && engine.slots.value[0]?.channelId == "ch-3"
            }
            assertFalse("Transient ch-2 must not have opened during rapid focus", engine.openedChannelIds.contains("ch-2"))
            assertTrue(engine.openedChannelIds.contains("ch-3"))
            assertEquals("ch-3", engine.slots.value[0]?.channelId)
        }
    }

    @Test
    fun allChannelsAutoPreviewDebouncesRapidFocusBeforeDwellSettles() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Rapid One", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Rapid Two", visibility = "visible"),
            ChannelEntity(channelId = "ch-3", sourceId = "src-ui", streamRef = "https://example.invalid/3.ts", title = "Rapid Three", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = true, initialSection = NavSection.ALL_CHANNELS) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(true)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            AllChannelsScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Rapid Three") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }

            mainClock.autoAdvance = false
            try {
                onNode(hasText("Rapid One") and isFocusable()).requestFocus()
                mainClock.advanceTimeBy(50L)
                onNode(hasText("Rapid Two") and isFocusable()).requestFocus()
                mainClock.advanceTimeBy(50L)
                onNode(hasText("Rapid Three") and isFocusable()).requestFocus()
                mainClock.advanceTimeBy(50L)
                assertFalse("Transient ch-2 must be debounced on AllChannelsScreen", engine.openedChannelIds.contains("ch-2"))
            } finally {
                mainClock.autoAdvance = true
            }

            mainClock.advanceTimeBy(GuideAutoPreviewPolicy.DWELL_DELAY_MS + 100L)
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == "ch-3" && engine.slots.value[0]?.channelId == "ch-3"
            }
            assertFalse("Transient ch-2 must not have opened during rapid focus", engine.openedChannelIds.contains("ch-2"))
            assertTrue(engine.openedChannelIds.contains("ch-3"))
            assertEquals("ch-3", engine.slots.value[0]?.channelId)
        }
    }

    @Test
    fun allChannelsSearchFilteredTvFocusRestoreAndResumeGuidePreview() = runComposeUiTest {
        val ch1 = ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha One", visibility = "visible")
        val ch2 = ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo Match", visibility = "visible")
        val ch3 = ChannelEntity(channelId = "ch-3", sourceId = "src-ui", streamRef = "https://example.invalid/3.ts", title = "Charlie Match", visibility = "visible")
        withChannelListUiEnv(
            channels = listOf(ch1, ch2, ch3),
            isTvDevice = true,
            initialSection = NavSection.ALL_CHANNELS,
        ) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)
            store.setDirectorySearchQuery("Match")

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            if (!st.singlePlayer.isSinglePlayerOpen) {
                                AllChannelsScreen(state = st, viewModel = store)
                            }
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Charlie Match") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Alpha One").assertDoesNotExist()

            // Open ch-3 fullscreen (unmounts AllChannelsScreen while SinglePlayer is open).
            store.openChannelInSinglePlayer(ch3)
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.singlePlayer.isSinglePlayerOpen &&
                    onAllNodes(hasText("Charlie Match")).fetchSemanticsNodes().isEmpty()
            }

            // User-initiated Back/Close from SinglePlayer resumes preview and restores TV focus to Charlie Match.
            store.closeSinglePlayer(resumeGuidePreview = true)
            waitUntil(timeoutMillis = 5_000) {
                !store.uiState.value.singlePlayer.isSinglePlayerOpen &&
                    !store.uiState.value.pendingDirectoryFocusRestore &&
                    store.uiState.value.guidePreviewChannelId == "ch-3" &&
                    engine.slots.value[0]?.channelId == "ch-3"
            }

            onNode(hasText("Charlie Match") and isFocusable()).assertIsFocused()
            assertEquals("ch-3", store.uiState.value.guidePreviewChannelId)
            assertEquals("ch-3", engine.slots.value[0]?.channelId)
        }
    }

    @Test
    fun allChannelsTvStopPreviewRetainsFocusAndReleasesSlot0() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha Sports HD", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo News HD", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = true, initialSection = NavSection.ALL_CHANNELS) { store, engine ->
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            AllChannelsScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Bravo News") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }

            onNode(hasText("Bravo News") and isFocusable()).requestFocus()
            waitForIdle()
            onNode(hasText("Bravo News") and isFocusable()).performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == "ch-2" && engine.slots.value[0]?.channelId == "ch-2"
            }

            onNodeWithContentDescription("Stop preview").requestFocus()
            waitForIdle()
            onNodeWithContentDescription("Stop preview").assertIsFocused()

            onNodeWithContentDescription("Stop preview").performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == null &&
                    !store.uiState.value.pendingDirectoryFocusRestore &&
                    engine.slots.value[0] == null
            }
            waitForIdle()
            assertNull(engine.slots.value[0])
            onNode(hasText("Bravo News") and isFocusable()).assertIsFocused()
        }
    }

    @Test
    fun tvGuideGridModeStopPreviewRetainsFocusAndReleasesSlot0() = runComposeUiTest {
        val channels = listOf(
            ChannelEntity(channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha Sports HD", visibility = "visible"),
            ChannelEntity(channelId = "ch-2", sourceId = "src-ui", streamRef = "https://example.invalid/2.ts", title = "Bravo News HD", visibility = "visible"),
        )
        withChannelListUiEnv(channels = channels, isTvDevice = true, initialSection = NavSection.TV_GUIDE) { store, engine ->
            store.setTvGuideGridMode(true)
            store.setPreviewInGuide(true)
            store.setAutoPreviewInGuide(false)

            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            TvGuideScreen(state = st, viewModel = store)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasText("Bravo News") and isFocusable()).fetchSemanticsNodes().isNotEmpty()
            }

            onNode(hasText("Bravo News") and isFocusable()).requestFocus()
            waitForIdle()
            onNode(hasText("Bravo News") and isFocusable()).performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == "ch-2" && engine.slots.value[0]?.channelId == "ch-2"
            }

            onNodeWithContentDescription("Stop preview").requestFocus()
            waitForIdle()
            onNodeWithContentDescription("Stop preview").assertIsFocused()

            onNodeWithContentDescription("Stop preview").performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) {
                store.uiState.value.guidePreviewChannelId == null &&
                    !store.uiState.value.pendingDirectoryFocusRestore &&
                    engine.slots.value[0] == null
            }
            waitForIdle()
            assertNull(engine.slots.value[0])
            onNode(hasText("Bravo News") and isFocusable()).assertIsFocused()
        }
    }

    @Test
    fun programmeDetailsStartOverIgnoresTheSavedPositionAndFollowsTheReplayLock() = runComposeUiTest {
        val nowSec = System.currentTimeMillis() / 1000L
        val channel = ChannelEntity(
            channelId = "ch-1", sourceId = "src-ui", streamRef = "https://example.invalid/1.ts", title = "Alpha Sports",
            visibility = "visible", hasCatchup = true, catchupDays = 3, catchupType = "append", catchupSource = "?utc={utc}",
        )
        val program = EpgProgramEntity(
            sourceId = "src-ui", tvgIdLower = "ch-1", title = "Evening Match",
            startEpochSec = nowSec - 1_800L, endEpochSec = nowSec + 1_800L,
        )
        val saved = PlaybackProgressEntity(
            itemKey = "catchup:ch-1:${program.startEpochSec}", itemType = "catchup",
            itemId = "ch-1:${program.startEpochSec}", title = program.title,
            positionMs = 600_000L, durationMs = 3_600_000L, updatedAtEpochMs = nowSec * 1000L,
        )
        withTestDialbirdStore(
            channels = listOf(channel),
            startForeground = true,
            markFirstFrameRendered = true,
            seedDb = { it.playbackProgressDao().upsert(saved) },
        ) { store, engine ->
            waitUntil(timeoutMillis = 5_000) { saved.itemKey in store.uiState.value.progressByKey }
            val allowCatchup = mutableStateOf(false)
            val open = mutableStateOf(true)
            setContent {
                CompositionLocalProvider(LocalIsTvDevice provides false) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        if (open.value) {
                            ProgramDetailHost(
                                channel = channel,
                                program = program,
                                state = store.uiState.value,
                                viewModel = store,
                                nowSec = nowSec,
                                activeTimeZone = TimeZone.getTimeZone("UTC"),
                                allowCatchup = allowCatchup.value,
                                requestNotifyPermission = {},
                                onRecord = {},
                                onWatchLive = {},
                                onOpenChannelOptions = {},
                                onDismiss = { open.value = false },
                            )
                        }
                    }
                }
            }
            onNodeWithText("Evening Match").assertExists()
            onNodeWithText("Start Over (Catch-Up)").assertDoesNotExist()
            runOnIdle { allowCatchup.value = true }
            onNodeWithText("Start Over (Catch-Up)").performClick()
            waitUntil(timeoutMillis = 5_000) { engine.openedConfigs.isNotEmpty() }
            assertFalse(open.value)
            assertTrue("Start over must not resume", (engine.openedConfigs.single().startPositionMs ?: 0L) <= 0L)
        }
    }
}
