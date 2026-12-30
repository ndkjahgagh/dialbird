package com.dialbird.app.ui

import android.graphics.Bitmap
import android.provider.Settings
import android.view.KeyEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinLibraryView
import com.dialbird.app.player.PlaybackErrorCode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import coil3.ImageLoader
import coil3.SingletonImageLoader
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodCategory
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class OnDemandTvFocusTest {
    @get:Rule(order = 0) val restorePreferences = RestoreDialbirdPreferencesRule()
    @get:Rule(order = 1) val compose = createComposeRule()

    private fun setUiState(vm: MainViewModel, transform: (MainUiState) -> MainUiState) {
        vm.store.mutableUiState.update(transform)
    }

    private fun setHomeStale(vm: MainViewModel, stale: Boolean) {
        vm.store.jellyfin.jellyfinHomeStale = stale
    }

    private fun focusedText(): String {
        val nodes = compose.onAllNodes(isFocused(), useUnmergedTree = false).fetchSemanticsNodes()
        if (nodes.isEmpty()) return "<NONE>"
        return nodes.joinToString(" | ") { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.joinToString("/") { it.text }.orEmpty()
        }
    }

    private fun focusedLabel(): String {
        val nodes = compose.onAllNodes(isFocused(), useUnmergedTree = false).fetchSemanticsNodes()
        if (nodes.isEmpty()) return "<NONE>"
        return nodes.joinToString(" | ") { node ->
            val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("/") { it.text }.orEmpty()
            val desc = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("/").orEmpty()
            listOf(text, desc).filter { it.isNotEmpty() }.joinToString(" ")
        }
    }

    private fun onRailNode(label: String) =
        compose.onNode(
            (hasText(label) or hasContentDescription(label)) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        )

    // Episode titles and their action pills are siblings. Verify the action under the
    // expected heading, even when other episodes have identically labelled controls.
    private fun assertEpisodeAction(title: String, download: Boolean = false) {
        val dialog = hasAnyAncestor(isDialog())
        val action = if (download) hasText("Download") else hasText("Play") or hasText("Download")
        val focused = compose.onNode(dialog and isFocused() and action).assertIsDisplayed().fetchSemanticsNode()
        val heading = compose.onAllNodes(dialog and hasText("S2E", substring = true))
            .fetchSemanticsNodes()
            .filter { it.boundsInRoot.top < focused.boundsInRoot.center.y }
            .maxByOrNull { it.boundsInRoot.top }
        val actual = heading?.config?.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
        assertEquals("Wrong episode for focused action ${focusedText()}", title, actual)
    }

    private fun pressKey(keyCode: Int, settleMs: Long = 160L): String {
        val before = focusedLabel()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(keyCode)
        compose.waitForIdle()
        if (settleMs > 0L) {
            // Return as soon as focus lands on a different node rather than sleeping unconditionally.
            runCatching {
                compose.waitUntil(timeoutMillis = settleMs) {
                    val current = focusedLabel()
                    current != before && current != "<NONE>"
                }
            }
            compose.waitForIdle()
        }
        return focusedText()
    }

    private fun sampleViews(): List<JellyfinLibraryView> = listOf(
        JellyfinLibraryView(id = "v_movies", name = "Movies", collectionType = "movies"),
        JellyfinLibraryView(id = "v_shows", name = "TV Shows", collectionType = "tvshows"),
        JellyfinLibraryView(id = "v_docs", name = "Documentaries", collectionType = "movies"),
    )

    private fun sampleItems(prefix: String, count: Int, imageTag: String = ""): List<JellyfinItem> = (1..count).map { i ->
        JellyfinItem(
            id = "${prefix}_$i",
            name = "$prefix Movie $i",
            type = "Movie",
            productionYear = 2020 + (i % 6),
            communityRating = 7.5f,
            overview = "Sample movie overview $i",
            primaryImageTag = imageTag,
        )
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    private fun mountTvRoot(
        initialSection: NavSection = NavSection.VOD_LIBRARY,
        serverUrl: String = "http://127.0.0.1:8096",
        selectedViewId: String? = null,
        withXtreamSource: Boolean = false,
        jellyfinConfigured: Boolean = true,
        imageTag: String = "",
        artworkHost: PlatformArtworkHost? = null,
    ): MainViewModel {
        var vmRef: MainViewModel? = null
        compose.setTvContent {
            val vm = viewModel<MainViewModel>()
            vmRef = vm
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(vm, inputMode) {
                inputMode.requestInputMode(InputMode.Keyboard)
                vm.configureDeviceFormFactor(isTv = true, pipSupported = false)
                vm.finishOnboarding()
            }
            val motionEnabled = runCatching {
                val ctx = InstrumentationRegistry.getInstrumentation().targetContext
                Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
            }.getOrDefault(true)
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalMotionEnabled provides motionEnabled,
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                    if (artworkHost != null) {
                        ProvideAndroidPlatformUi(viewModel = vm) {
                            CompositionLocalProvider(LocalPlatformArtworkHost provides artworkHost) {
                                DialbirdRootApp(viewModel = vm.store)
                            }
                        }
                    } else {
                        DialbirdRootApp(viewModel = vm)
                    }
                }
            }
        }
        compose.waitUntil(timeoutMillis = 10_000L) {
            vmRef != null &&
                vmRef!!.uiState.value.onboardingCompleted &&
                !vmRef!!.store.isBackgroundInitActive
        }
        compose.waitForIdle()
        val vm = vmRef!!
        compose.runOnUiThread {
            if (vm.uiState.value.isProfilePickerVisible) vm.store.dismissProfilePicker()
            setHomeStale(vm, false)
            setUiState(vm) { cur ->
                val resolvedModules = if (!jellyfinConfigured && !withXtreamSource) {
                    EnabledAppModules(
                        iptvLive = false,
                        sportsHub = false,
                        dvrRecordings = false,
                        iptvVod = false,
                        plex = false,
                        jellyfin = true,
                    )
                } else {
                    cur.enabledModules.copy(
                        iptvVod = withXtreamSource,
                        jellyfin = jellyfinConfigured,
                    )
                }
                cur.copy(
                    isTvDevice = true,
                    onboardingCompleted = true,
                    showOnboardingOverlay = false,
                    enabledModules = resolvedModules,
                    activeSection = initialSection,
                    iptvVodEnabled = withXtreamSource,
                    selectedOnDemandSourceKey = if (jellyfinConfigured) "jellyfin" else "",
                    sources = if (withXtreamSource) {
                        listOf(
                            PlaylistSourceEntity(
                                id = "xtream_1",
                                name = "Xtream VOD",
                                sourceType = "XTREAM",
                                classificationMode = "STANDARD",
                                enabled = true,
                            ),
                        )
                    } else {
                        emptyList()
                    },
                    jellyfin = if (jellyfinConfigured) {
                        JellyfinUiState(
                            enabled = true,
                            isConfigured = true,
                            serverUrl = serverUrl,
                            serverName = "Home Jellyfin",
                            username = "tester",
                            views = sampleViews(),
                            selectedViewId = selectedViewId,
                            resumeItems = sampleItems("Resume", 8, imageTag),
                            nextUpItems = sampleItems("NextUp", 8, imageTag),
                            latestItems = sampleItems("Latest", 8, imageTag),
                            browseItems = sampleItems("Browse", 24, imageTag),
                        )
                    } else {
                        JellyfinUiState()
                    },
                )
            }
        }
        compose.waitForIdle()
        return vm
    }

    @Test
    fun tabSelectOnDemandKeepsTabFocusAndEntersJellyfinShelvesCleanly() {
        val vm = mountTvRoot(initialSection = NavSection.TV_GUIDE)
        onRailNode("Live TV").requestFocus()
        compose.waitForIdle()
        assertEquals("Live TV", focusedText())

        // Traverse horizontal TV top navigation bar right until Library tab is focused, then select it with DPAD_CENTER.
        var reachedLibrary = false
        for (step in 1..6) {
            if (pressKey(KeyEvent.KEYCODE_DPAD_RIGHT) == "Library") {
                reachedLibrary = true
                break
            }
        }
        assertTrue("Expected to reach Library tab via DPAD_RIGHT", reachedLibrary)
        val afterSelect = pressKey(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(NavSection.VOD_LIBRARY, vm.uiState.value.activeSection)
        assertEquals("Selecting Library tab must keep focus on Library tab", "Library", afterSelect)

        // Enter content down: Library -> Home Jellyfin -> Home -> Search -> Resume Movie -> NextUp Movie -> Latest Movie
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Home", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue("Expected Search bar focus, got: ${focusedText()}", pressKey(KeyEvent.KEYCODE_DPAD_DOWN).contains("Search titles"))

        val firstPoster = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("First focus from Search must land on Resume Movie 1, got: $firstPoster", firstPoster.contains("Resume Movie 1"))

        // Traverse right across 3 untouched poster cards — focus must never sling back to top bar.
        val right1 = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected next Resume card on RIGHT#1, got: $right1", right1.contains("Resume Movie") && right1 != firstPoster)
        val right2 = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected next Resume card on RIGHT#2, got: $right2", right2.contains("Resume Movie") && right2 != right1)
        val left1 = pressKey(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("Expected LEFT#1 to return to previous Resume card", right1, left1)

        // Go down across Next Up and Recently Added shelves (all untouched cards).
        val nextUpCard = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected NextUp card on DOWN, got: $nextUpCard", nextUpCard.contains("NextUp Movie"))
        val latestCard = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected Latest card on DOWN, got: $latestCard", latestCard.contains("Latest Movie"))

        // Select the Latest poster with DPAD_CENTER -> opens detail dialog with Play focused -> Back restores focus.
        val dialogFocus = pressKey(KeyEvent.KEYCODE_DPAD_CENTER, settleMs = 400L)
        assertNotNull("Expected JellyfinDetailDialog to open on OK", vm.uiState.value.jellyfin.selectedDetailItem)
        assertTrue("Expected JellyfinDetailDialog initial focus on Play, got: $dialogFocus", dialogFocus.contains("Play"))

        val restored = pressKey(KeyEvent.KEYCODE_BACK, settleMs = 600L)
        assertNull("Expected JellyfinDetailDialog to dismiss on BACK", vm.uiState.value.jellyfin.selectedDetailItem)
        assertEquals("Expected focus to restore to the selected Latest card", latestCard, restored)

        // Navigate UP through Home Jellyfin and back to Library top tab cleanly; LEFT stays clamped.
        val up1 = pressKey(KeyEvent.KEYCODE_DPAD_UP, settleMs = 200L)
        assertTrue("UP#1 must move directly into NextUp shelf, got: $up1", up1.contains("NextUp Movie"))
        val up2 = pressKey(KeyEvent.KEYCODE_DPAD_UP, settleMs = 200L)
        assertTrue("UP#2 must move into Resume shelf, got: $up2", up2.contains("Resume Movie"))
        val up3 = pressKey(KeyEvent.KEYCODE_DPAD_UP, settleMs = 200L)
        assertTrue("UP#3 must move into Search bar, got: $up3", up3.contains("Search titles"))
        val up4 = pressKey(KeyEvent.KEYCODE_DPAD_UP, settleMs = 200L)
        assertTrue("UP#4 must move into folder view row, got: $up4", up4 in setOf("Home", "Movies", "TV Shows", "Documentaries") || up4.startsWith("Quality:"))
        val up5 = pressKey(KeyEvent.KEYCODE_DPAD_UP, settleMs = 200L)
        assertEquals("UP#5 must move to Home Jellyfin", "Home Jellyfin", up5)
        assertEquals("LEFT from Home Jellyfin must stay clamped", "Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_LEFT, settleMs = 200L))
        assertEquals("UP from Home Jellyfin must return to Library tab", "Library", pressKey(KeyEvent.KEYCODE_DPAD_UP, settleMs = 200L))
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_DOWN, settleMs = 200L))
        assertEquals("UP from Home Jellyfin must return to Library tab", "Library", pressKey(KeyEvent.KEYCODE_DPAD_UP, settleMs = 200L))
    }

    @Test
    fun jellyfinBrowseGridDpadNavigationAndSelectionNeverSlingsFocus() {
        val vm = mountTvRoot(initialSection = NavSection.VOD_LIBRARY, selectedViewId = "v_movies")
        onRailNode("Library").requestFocus()
        compose.waitForIdle()

        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        val viewRowFocus = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected folder view row focus, got: $viewRowFocus", viewRowFocus in setOf("Home", "Movies", "TV Shows", "Documentaries") || viewRowFocus.startsWith("Quality:"))
        assertTrue(pressKey(KeyEvent.KEYCODE_DPAD_DOWN).contains("Search titles"))

        val gridCard1 = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected Browse Movie 1 on DOWN from Search, got: $gridCard1", gridCard1.contains("Browse Movie 1"))

        val gridRight = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected adjacent Browse grid poster on RIGHT, got: $gridRight", gridRight.contains("Browse Movie") && gridRight != gridCard1)

        val gridRow2 = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected second-row Browse grid poster on DOWN, got: $gridRow2", gridRow2.contains("Browse Movie") && gridRow2 != gridRight)

        // Move right within row 2, then left back to gridRow2 (works even if BeyondBounds landed on col 1).
        val gridRow2Right = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected right sibling in row 2, got: $gridRow2Right (from $gridRow2)", gridRow2Right.contains("Browse Movie") && gridRow2Right != gridRow2)
        val gridRow2BackLeft = pressKey(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("Expected LEFT to return to previous row 2 card", gridRow2, gridRow2BackLeft)

        val dialogFocus = pressKey(KeyEvent.KEYCODE_DPAD_CENTER, settleMs = 400L)
        assertNotNull("Expected detail dialog for grid item", vm.uiState.value.jellyfin.selectedDetailItem)
        assertTrue("Expected JellyfinDetailDialog initial focus on Play, got: $dialogFocus", dialogFocus.contains("Play"))

        val afterDismiss = pressKey(KeyEvent.KEYCODE_BACK, settleMs = 500L)
        assertNull(vm.uiState.value.jellyfin.selectedDetailItem)
        assertEquals(gridRow2, afterDismiss)
    }

    @Test
    fun multiSourceOnDemandHeaderAndBodyFocusTraversal() {
        mountTvRoot(initialSection = NavSection.VOD_LIBRARY, withXtreamSource = true)
        onRailNode("Library").requestFocus()
        compose.waitForIdle()

        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("Library", pressKey(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Home", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(pressKey(KeyEvent.KEYCODE_DPAD_DOWN).contains("Search titles"))
        val poster = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected Resume poster in multi-source mode, got: $poster", poster.contains("Resume Movie"))

        // Traverse UP back through search -> views -> source switcher -> Library top tab.
        assertTrue(pressKey(KeyEvent.KEYCODE_DPAD_UP).contains("Search titles"))
        val backView = pressKey(KeyEvent.KEYCODE_DPAD_UP)
        assertTrue("Expected view row pill on UP, got: $backView", backView in setOf("Home", "Movies", "TV Shows", "Documentaries") || backView.startsWith("Quality:"))
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("Library", pressKey(KeyEvent.KEYCODE_DPAD_UP))
    }

    @Test
    fun emptyOnDemandRefreshDpadDownDoesNotCrash() {
        mountTvRoot(initialSection = NavSection.VOD_LIBRARY, jellyfinConfigured = false, withXtreamSource = false)
        compose.onNodeWithText("Refresh").requestFocus()
        compose.waitForIdle()
        assertEquals("Refresh", focusedText())
        // Must not throw IllegalStateException("FocusRequester is not initialized").
        val afterDown = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("Refresh", afterDown)
    }

    @Test
    fun jellyfinPostersWithLiveHttpArtworkLoadKeepFocusDuringDpadNavigation() {
        val pngBytes = ByteArrayOutputStream().use { out ->
            val bmp = Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(0xFF1F6F5B.toInt())
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        }
        val running = AtomicBoolean(true)
        val served = java.util.concurrent.atomic.AtomicInteger()
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        s.soTimeout = 1500
                        val reader = s.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${pngBytes.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().write(hdr.toByteArray())
                        s.getOutputStream().write(pngBytes)
                        s.getOutputStream().flush()
                        served.incrementAndGet()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val appContext = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val expectedPort = server.localPort
        val testHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val url = chain.request().url
                if (url.scheme != "http" || url.host != "127.0.0.1" || url.port != expectedPort) {
                    throw java.io.IOException("Test artwork host blocked unexpected origin: $url")
                }
                chain.proceed(chain.request())
            }
            .build()
        val testImageLoader = ImageLoader.Builder(appContext)
            .components {
                add(dialbirdOkHttpFetcherFactory { testHttpClient })
            }
            .build()
        val testArtworkHost = object : PlatformArtworkHost {
            override fun defaultImageLoader(): ImageLoader = SingletonImageLoader.get(appContext)
            override fun getOrCreateJellyfinImageLoader(allowedOrigin: HttpUrl?): ImageLoader? {
                if (allowedOrigin == null) return null
                if (allowedOrigin.scheme != "http" || allowedOrigin.host != "127.0.0.1" || allowedOrigin.port != expectedPort) {
                    return null
                }
                return testImageLoader
            }
        }

        try {
            val vm = mountTvRoot(
                initialSection = NavSection.VOD_LIBRARY,
                serverUrl = "http://127.0.0.1:${server.localPort}",
                imageTag = "imgtag1",
                artworkHost = testArtworkHost,
            )
            compose.waitUntil(timeoutMillis = 5_000L) { served.get() > 0 }
            onRailNode("Library").requestFocus()
            compose.waitForIdle()
            assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
            assertEquals("Home", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
            assertTrue(pressKey(KeyEvent.KEYCODE_DPAD_DOWN).contains("Search titles"))
            val poster = pressKey(KeyEvent.KEYCODE_DPAD_DOWN, settleMs = 300L)
            assertTrue("Expected poster focus with live artwork, got: $poster", poster.contains("Resume Movie"))
            val nextPoster = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT, settleMs = 300L)
            assertTrue("Expected adjacent poster focus with live artwork, got: $nextPoster", nextPoster.contains("Resume Movie") && nextPoster != poster)
            pressKey(KeyEvent.KEYCODE_DPAD_CENTER, settleMs = 250L)
            assertNotNull("Expected detail dialog to open after artwork loaded", vm.uiState.value.jellyfin.selectedDetailItem)
        } finally {
            running.set(false)
            runCatching { testImageLoader.shutdown() }
            runCatching { server.close() }
            serverThread.join(1000)
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test
    fun plexDoubleRingCardStandaloneFocusRetentionOnFirstAndRepeatedFocus() {
        var clickedLabel = ""
        compose.setTvContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(inputMode) { inputMode.requestInputMode(InputMode.Keyboard) }
            val motionEnabled = runCatching {
                val ctx = InstrumentationRegistry.getInstrumentation().targetContext
                Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
            }.getOrDefault(true)
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalMotionEnabled provides motionEnabled,
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(24.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            for (i in 1..3) {
                                DialbirdDoubleRingCard(
                                    modifier = Modifier.width(120.dp),
                                    onClick = { clickedLabel = "Plain $i" },
                                ) {
                                    Text("Plain $i", color = DialbirdWhite, modifier = Modifier.padding(16.dp))
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            for (i in 1..3) {
                                DialbirdDoubleRingCard(
                                    modifier = Modifier.width(120.dp),
                                    onLongClick = {},
                                    onClick = { clickedLabel = "Long $i" },
                                ) {
                                    Text("Long $i", color = DialbirdWhite, modifier = Modifier.padding(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Plain 1").requestFocus()
        compose.waitForIdle()
        assertEquals("Plain 1", focusedText())
        assertEquals("Plain 2", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("Plain 3", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("Long 3", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Long 2", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("Long 1", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        pressKey(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals("Long 1", clickedLabel)
    }

    @Test
    fun jellyfinShelvesGridViewRowAndRefreshEdgesNeverSlingFocus() {
        val vm = mountTvRoot(initialSection = NavSection.VOD_LIBRARY, selectedViewId = null)
        val shortResume = sampleItems("Short", 4)
        val partialGrid = sampleItems("Grid", 10)
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        views = listOf(JellyfinLibraryView("v_movies", "Movies", "movies")),
                        resumeItems = shortResume,
                        nextUpItems = emptyList(),
                        latestItems = sampleItems("Latest", 4),
                        browseItems = partialGrid,
                    ),
                )
            }
        }
        compose.waitForIdle()

        // Header Refresh RIGHT stays on Refresh; LEFT returns across Downloads -> Home Jellyfin (clamped at start).
        compose.onNodeWithText("Refresh").requestFocus()
        compose.waitForIdle()
        assertEquals("Refresh", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("Downloads", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("Library", pressKey(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Home", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("Home", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Movies", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        val quality = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected Quality pill, got: $quality", quality.startsWith("Quality:"))
        assertEquals("View row right edge must not sling to Search", quality, pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))

        // Short shelf (4 items): LEFT on #1 stays on #1; RIGHT past #4 stays on #4 (never slings to Search).
        assertTrue(pressKey(KeyEvent.KEYCODE_DPAD_DOWN).contains("Search titles"))
        val s1 = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected Short Movie 1, got: $s1", s1.contains("Short Movie 1"))
        assertEquals("Shelf left edge must stay on Short Movie 1", s1, pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        val s4 = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected Short Movie 4, got: $s4", s4.contains("Short Movie 4"))
        assertEquals("Shelf right edge must stay on Short Movie 4 (never sling to Search)", s4, pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))

        // Switch to Browse Grid (10 items -> Row 1 full + Row 2 partial): RIGHT edge of Row 1 AND Row 2 stay inside grid.
        compose.runOnUiThread {
            setUiState(vm) { cur -> cur.copy(jellyfin = cur.jellyfin.copy(selectedViewId = "v_movies")) }
        }
        compose.waitForIdle()
        onRailNode("Library").requestFocus()
        compose.waitForIdle()
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN) // Home Jellyfin source row
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN) // view row
        assertTrue(pressKey(KeyEvent.KEYCODE_DPAD_DOWN).contains("Search titles"))
        val g1 = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected Grid Movie 1, got: $g1", g1.contains("Grid Movie 1"))
        assertEquals("Grid col 0 LEFT must stay on Grid Movie 1", g1, pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        var cur = g1
        for (i in 1..8) {
            cur = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertTrue("Row 1 RIGHT#$i must stay inside Grid (never sling to Search), got: $cur", cur.contains("Grid Movie"))
        }
        // Go down into partial Row 2 and press RIGHT past Grid Movie 10.
        val row2 = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected partial Row 2 item, got: $row2", row2.contains("Grid Movie"))
        var row2Cur = row2
        for (i in 1..5) {
            row2Cur = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertTrue("Row 2 RIGHT#$i must stay inside Grid, got: $row2Cur", row2Cur.contains("Grid Movie"))
        }
        assertTrue("Expected Row 2 right edge to rest on Grid Movie 10, got: $row2Cur", row2Cur.contains("Grid Movie 10"))
    }

    @Test
    fun jellyfinDetailDialogsLongOverviewMovieAndAsyncSeriesSeasons() {
        val longOverview = (1..25).joinToString(" ") { "Long plot sentence $it detailing dramatic story events." }
        val longMovie = JellyfinItem(
            id = "m_long",
            name = "Epic Long Movie",
            type = "Movie",
            productionYear = 2024,
            overview = longOverview,
            playbackPositionTicks = 120_000L * 10_000L,
            runTimeTicks = 3_600_000L * 10_000L,
        )
        val vm = mountTvRoot(initialSection = NavSection.VOD_LIBRARY)
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(jellyfin = cur.jellyfin.copy(selectedDetailItem = longMovie, isLoadingDetail = false))
            }
        }
        compose.waitUntil(timeoutMillis = 3_000L) { focusedText().contains("Resume") }
        val fMovieInit = focusedText()
        assertTrue("Long-overview movie must still focus Resume immediately (pinned footer), got: $fMovieInit", fMovieInit.contains("Resume"))
        val fPlayStart = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected Play From Start on RIGHT, got: $fPlayStart", fPlayStart.contains("Play From Start"))
        val fPlayStartRight = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected Download after Play From Start, got: $fPlayStartRight", fPlayStartRight.contains("Download"))
        assertEquals("LEFT must return to Play From Start", fPlayStart, pressKey(KeyEvent.KEYCODE_DPAD_LEFT))

        // Now test async Jellyfin Series load -> Season 1 -> switch to Season 2 -> Episodes.
        val series = JellyfinItem(
            id = "ser_1",
            name = "Async Series",
            type = "Series",
            productionYear = 2024,
            overview = longOverview,
        )
        val seasons = (1..4).map { s -> JellyfinItem(id = "season_$s", name = "Season $s", type = "Season") }
        val s1Eps = (1..3).map { e -> JellyfinItem(id = "s1_e$e", name = "S1 Ep $e", type = "Episode", seasonNumber = 1, episodeNumber = e) }
        val s2Eps = (1..3).map { e -> JellyfinItem(id = "s2_e$e", name = "S2 Ep $e", type = "Episode", seasonNumber = 2, episodeNumber = e) }
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        selectedDetailItem = series,
                        isLoadingDetail = true,
                        detailSeasons = emptyList(),
                        selectedSeasonId = null,
                        detailEpisodes = emptyList(),
                    ),
                )
            }
        }
        compose.waitUntil(timeoutMillis = 3_000L) { focusedText().contains("Close") }
        assertTrue("Expected Close while Series is loading, got: ${focusedText()}", focusedText().contains("Close"))

        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    jellyfin = cur.jellyfin.copy(
                        isLoadingDetail = false,
                        detailSeasons = seasons,
                        selectedSeasonId = "season_1",
                        detailEpisodes = s1Eps,
                    ),
                )
            }
        }
        compose.waitUntil(timeoutMillis = 3_000L) { focusedText().contains("Season 1") }
        assertTrue("Expected Season 1 focused after async load even with long overview, got: ${focusedText()}", focusedText().contains("Season 1"))
        assertTrue("Expected Season 2 hovered on RIGHT", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT).contains("Season 2"))

        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(jellyfin = cur.jellyfin.copy(selectedSeasonId = "season_2", detailEpisodes = s2Eps))
            }
        }
        compose.waitUntil(timeoutMillis = 3_000L) { focusedText().contains("Season 2") }
        assertTrue("Expected Season 2 to retain focus after selection, got: ${focusedText()}", focusedText().contains("Season 2"))
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEpisodeAction("S2E1 · S2 Ep 1")
        pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEpisodeAction("S2E1 · S2 Ep 1", download = true)
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEpisodeAction("S2E2 · S2 Ep 2")
    }

    @Test
    fun manyJellyfinViewsScrollAndSelectKeepsFocusAndEntersGrid() {
        val views = (1..12).map { i -> JellyfinLibraryView("v_$i", "Library $i", "movies") }
        val films = sampleItems("Film", 12)
        val vm = mountTvRoot(initialSection = NavSection.VOD_LIBRARY)
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(jellyfin = cur.jellyfin.copy(views = views, browseItems = films))
            }
        }
        compose.waitForIdle()
        onRailNode("Library").requestFocus()
        compose.waitForIdle()
        assertEquals("Home Jellyfin", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Home", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))

        var reachedLib8 = false
        for (i in 1..12) {
            if (pressKey(KeyEvent.KEYCODE_DPAD_RIGHT) == "Library 8") {
                reachedLib8 = true
                break
            }
        }
        assertTrue("Expected to scroll right to Library 8", reachedLib8)
        // Simulate real click selecting Library 8 (triggers viewRowState.scrollToItem(8))
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(jellyfin = cur.jellyfin.copy(selectedViewId = "v_8", isLoadingItems = false, browseItems = films))
            }
        }
        compose.waitUntil(timeoutMillis = 3_000L) { focusedText() == "Library 8" }
        assertEquals("Library 8 must retain focus after scrollToItem", "Library 8", focusedText())
        assertTrue(pressKey(KeyEvent.KEYCODE_DPAD_DOWN).contains("Search titles"))
        val firstFilm = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected Film Movie 1 in grid, got: $firstFilm", firstFilm.contains("Film Movie 1"))
    }

    @Test
    fun iptvVodBodyAndSeriesDetailDialogDpadTraversal() {
        val cats = listOf(
            VodCategory("c1", "Action", VodKind.SERIES),
            VodCategory("c2", "Drama", VodKind.SERIES),
        )
        val items = (1..4).map { i ->
            VodCatalogItem("vod_$i", "xtream_1", VodKind.SERIES, "VOD Show $i", "c1", "Action", year = "2024")
        }
        val detail = VodDetailInfo(
            item = items[0],
            plot = "Series plot",
            seasons = mapOf(
                1 to listOf(VodEpisodeItem("e1", 1, 1, "S1 First", "http://127.0.0.1/e1.mp4", 1800, "")),
                2 to listOf(VodEpisodeItem("e2", 2, 1, "S2 First", "http://127.0.0.1/e2.mp4", 1800, "")),
            ),
        )
        val vm = mountTvRoot(
            initialSection = NavSection.VOD_LIBRARY,
            jellyfinConfigured = false,
            withXtreamSource = true,
        )
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    selectedOnDemandSourceKey = "xtream_1",
                    iptvVod = IptvVodUiState(
                        selectedSourceId = "xtream_1",
                        selectedKind = VodKind.SERIES,
                        categories = cats,
                        selectedCategoryId = "c1",
                        items = items,
                    ),
                )
            }
        }
        compose.waitForIdle()
        onRailNode("Library").requestFocus()
        compose.waitForIdle()

        assertEquals("Xtream VOD", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Xtream VOD", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("Library", pressKey(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("Xtream VOD", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Movies", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Series", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertTrue("Series->RIGHT must focus Search titles… on single-row TV header, got: ${focusedText()}", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT).contains("Search titles"))
        assertEquals("Xtream VOD", pressKey(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals("Downloads", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("Refresh", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("Refresh", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("Downloads", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("Xtream VOD", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("Xtream VOD", pressKey(KeyEvent.KEYCODE_DPAD_LEFT))

        // Movies -> DOWN lands directly on the category row (Action) since Search shares the TV header row (AND-04).
        assertEquals("Movies", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Action", pressKey(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals("Drama", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals("Drama right edge must not sling to Search", "Drama", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        val p1 = pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue("Expected VOD Show 1, got: $p1", p1.contains("VOD Show 1"))
        pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        val p4 = pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue("Expected VOD Show 4, got: $p4", p4.contains("VOD Show 4"))
        assertEquals("VOD grid right edge must stay on VOD Show 4", p4, pressKey(KeyEvent.KEYCODE_DPAD_RIGHT))

        // Open IPTV Series Detail dialog and verify Season 1 -> Season 2 switch -> Episode focus.
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(iptvVod = cur.iptvVod.copy(selectedDetail = detail, isLoadingDetail = false))
            }
        }
        compose.waitUntil(timeoutMillis = 3_000L) { focusedText().contains("Season 1") }
        assertTrue("Expected Season 1 focused, got: ${focusedText()}", focusedText().contains("Season 1"))
        assertTrue("Expected Season 2 hovered, got: ${focusedText()}", pressKey(KeyEvent.KEYCODE_DPAD_RIGHT).contains("Season 2"))
        assertTrue("Expected Season 2 to keep focus on OK, got: ${focusedText()}", pressKey(KeyEvent.KEYCODE_DPAD_CENTER, settleMs = 300L).contains("Season 2"))
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEpisodeAction("S2E1 · S2 First")
    }

    @Test
    fun tvGuideTimelineProgramCellVerticalStepKeepsFocus() {
        val channels = (1..5).map { i ->
            ChannelEntity(
                channelId = "ch_$i",
                sourceId = "src_1",
                streamRef = "http://127.0.0.1/live/$i.m3u8",
                title = "Channel $i",
                bucket = "Entertainment",
                callSign = "CH$i",
                network = "NET$i",
                tvgId = "tvg_$i",
                tvgIdLower = "tvg_$i",
                channelNumber = i,
            )
        }
        val vm = mountTvRoot(initialSection = NavSection.TV_GUIDE)
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    hasLoadedCatalog = true,
                    tvGuideGridMode = true,
                    sources = listOf(PlaylistSourceEntity("src_1", "Main IPTV", "M3U", "STANDARD", enabled = true)),
                    visibleChannels = channels,
                    allEnabledChannels = channels,
                    buckets = listOf("Entertainment"),
                )
            }
        }
        compose.waitForIdle()
        onRailNode("Live TV").requestFocus()
        compose.waitForIdle()
        // Step down through filter bar / spotlight into TimelineProgramCell row 1
        var reachedRow1 = false
        for (i in 1..8) {
            pressKey(KeyEvent.KEYCODE_DPAD_DOWN, settleMs = 220L)
            if (focusedLabel().contains("Channel 1")) {
                reachedRow1 = true
                break
            }
        }
        assertTrue("Expected to reach Channel 1 timeline row", reachedRow1)
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN, settleMs = 260L)
        val row2 = focusedLabel()
        assertTrue("Expected Channel 2 on DOWN, got: $row2", row2.contains("Channel 2"))
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN, settleMs = 260L)
        val row3 = focusedLabel()
        assertTrue("Expected Channel 3 on DOWN#2, got: $row3", row3.contains("Channel 3"))
        pressKey(KeyEvent.KEYCODE_DPAD_UP, settleMs = 260L)
        val backRow2 = focusedLabel()
        assertTrue("Expected Channel 2 on UP, got: $backRow2", backRow2.contains("Channel 2"))
    }

    @Test
    fun tvGuideScrollAutoPreviewDebouncesRapidDpadAndKeepsFocusStable() {
        val channels = (1..5).map { i ->
            ChannelEntity(
                channelId = "ch_auto_$i",
                sourceId = "src_1",
                streamRef = "http://127.0.0.1/live/$i.m3u8",
                title = "Auto Channel $i",
                bucket = "Entertainment",
                callSign = "AC$i",
                network = "NET$i",
                tvgId = "tvg_auto_$i",
                tvgIdLower = "tvg_auto_$i",
                channelNumber = i,
            )
        }
        val vm = mountTvRoot(initialSection = NavSection.TV_GUIDE)
        compose.runOnUiThread {
            vm.onForegroundStart()
            setUiState(vm) { cur ->
                cur.copy(
                    hasLoadedCatalog = true,
                    tvGuideGridMode = true,
                    previewInGuide = true,
                    autoPreviewInGuide = true,
                    sources = listOf(PlaylistSourceEntity("src_1", "Main IPTV", "M3U", "STANDARD", enabled = true)),
                    visibleChannels = channels,
                    allEnabledChannels = channels,
                    buckets = listOf("Entertainment"),
                )
            }
        }
        compose.waitForIdle()
        // The 960 × 540 TV fixture starts compact. Opt in through the real
        // control so the grid's dwell policy is eligible before the D-pad burst.
        compose.onNodeWithText("Show preview").assertIsDisplayed().performClick()
        compose.onNodeWithText("Hide preview").assertIsDisplayed()
        onRailNode("Live TV").requestFocus()
        compose.waitForIdle()

        try {
            var reachedRow1 = false
            for (i in 1..8) {
                pressKey(KeyEvent.KEYCODE_DPAD_DOWN, settleMs = 150L)
                if (focusedLabel().contains("Auto Channel 1")) {
                    reachedRow1 = true
                    break
                }
            }
            assertTrue("Expected to reach Auto Channel 1 row", reachedRow1)
            val rapidStartMs = android.os.SystemClock.elapsedRealtime()
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            // Dispatch rapid D-pad presses without inter-key waitForIdle()/sleep so the burst stays inside the 750ms dwell delay.
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            compose.waitUntil(timeoutMillis = 2_000L) { focusedLabel().contains("Auto Channel 3") }
            val rapidElapsedMs = android.os.SystemClock.elapsedRealtime() - rapidStartMs
            val row3 = focusedLabel()
            assertTrue("Expected Auto Channel 3 on rapid scroll, got: $row3", row3.contains("Auto Channel 3"))
            assertNotEquals("Transient channel 1 must not start preview", "ch_auto_1", vm.uiState.value.guidePreviewChannelId)
            assertNotEquals("Transient channel 2 must not start preview", "ch_auto_2", vm.uiState.value.guidePreviewChannelId)
            // Rapid scroll (< 750ms dwell) must not have triggered preview yet when delivered within the dwell window.
            if (rapidElapsedMs < 700L) {
                assertNull(
                    "Rapid scroll (${rapidElapsedMs}ms) must debounce preview before 750ms dwell",
                    vm.uiState.value.guidePreviewChannelId,
                )
            }

            // Positive control proves the real foreground preview path was eligible after dwell.
            compose.waitUntil(timeoutMillis = 4_000L) { vm.uiState.value.guidePreviewChannelId == "ch_auto_3" }
            compose.waitForIdle()
            assertTrue("Expected Auto Channel 3 to keep focus after dwell settle, got: ${focusedLabel()}", focusedLabel().contains("Auto Channel 3"))
        } finally {
            runCatching { compose.runOnUiThread { vm.store.stopGuidePreview() } }
        }
    }

    @Test
    fun tvGuideHealthBannerShowsStatusAndRetryAction() {
        val channels = listOf(
            ChannelEntity(
                channelId = "ch_gh_1",
                sourceId = "src_1",
                streamRef = "http://127.0.0.1/live/1.m3u8",
                title = "News 1",
                bucket = "News",
                tvgId = "news1",
                tvgIdLower = "news1",
                channelNumber = 1,
            ),
        )
        val vm = mountTvRoot(initialSection = NavSection.TV_GUIDE)
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    hasLoadedCatalog = true,
                    tvGuideGridMode = true,
                    sources = listOf(PlaylistSourceEntity("src_1", "Main IPTV", "M3U", "STANDARD", enabled = true)),
                    visibleChannels = channels,
                    allEnabledChannels = channels,
                    buckets = listOf("News"),
                    guideHealth = GuideHealthSummary(
                        status = GuideHealthStatus.GUIDE_STALE,
                        latestPlaylistSyncEpochSec = 1_700_050_000L,
                        latestGuideSyncEpochSec = 1_700_000_000L,
                        totalGuideProgramsKept = 12,
                        affectedSourceNames = listOf("Main IPTV"),
                        errorSummary = "HTTP 503",
                        shouldShowBanner = true,
                    ),
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Guide is stale").assertIsDisplayed()
        compose.onNodeWithText("Retry guide").assertIsDisplayed()
        // Saved channels stay visible underneath stale guide banner.
        assertTrue(
            compose.onAllNodesWithText("News 1", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun tvGuideReplaysFilterRestoresExactProgramFocusOnBack() {
        verifyReplayGuide(grid = true)
    }

    @Test
    fun tvGuideListCanSelectAnEndedReplayAndReturnToItsChannel() {
        verifyReplayGuide(grid = false)
    }

    @Test
    fun tvGuideRemoteActivatesTheSelectedArchiveStart() {
        verifyReplayGuide(grid = false, playSelection = true)
    }

    private fun verifyReplayGuide(grid: Boolean, playSelection: Boolean = false) {
        val sourceId = "replay-focus-${UUID.randomUUID()}"
        val source = PlaylistSourceEntity(sourceId, "Main IPTV", "M3U_PLAYLIST", "STANDARD", enabled = true)
        val nowSec = System.currentTimeMillis() / 1000L
        val slotFloor = (nowSec / 1800L) * 1800L
        val pastStart = slotFloor - 3600L
        val pastEnd = pastStart + 1800L
        val catchupCh = ChannelEntity(
            channelId = "${sourceId}_replay",
            sourceId = sourceId,
            streamRef = "http://127.0.0.1/live/10.ts",
            title = "Replay Sports 1",
            bucket = "Sports",
            tvgId = sourceId,
            tvgIdLower = sourceId,
            channelNumber = 10,
            hasCatchup = true,
            catchupType = "xc",
            catchupDays = 3,
        )
        val liveOnlyCh = ChannelEntity(
            channelId = "${sourceId}_live",
            sourceId = sourceId,
            streamRef = "http://127.0.0.1/live/11.ts",
            title = "Live Only News",
            bucket = "News",
            hasCatchup = false,
            channelNumber = 11,
        )
        val pastProgram = EpgProgramEntity(
            sourceId = sourceId,
            tvgIdLower = catchupCh.tvgIdLower,
            startEpochSec = pastStart,
            endEpochSec = pastEnd,
            title = "Championship Encore",
        )
        // Persist both channels as well as the guide row before the store starts. Otherwise
        // its asynchronous startup projection can replace the test's channels with an empty list.
        val db = DialbirdDatabase.getInstance(InstrumentationRegistry.getInstrumentation().targetContext)
        var vmRef: MainViewModel? = null
        try {
            val storedProgram = runBlocking {
                db.playlistSourceDao().upsert(source)
                db.channelDao().insertBatch(listOf(catchupCh, liveOnlyCh))
                db.epgProgramDao().insertBatch(listOf(pastProgram))
                db.epgProgramDao().getProgramsForTvgsInWindow(listOf(catchupCh.tvgIdLower), pastStart, pastEnd).single()
            }
            val vm = mountTvRoot(initialSection = NavSection.TV_GUIDE).also { vmRef = it }
            compose.waitUntil(timeoutMillis = 5_000L) { vm.uiState.value.hasLoadedCatalog }
            compose.runOnUiThread {
                setUiState(vm) { cur ->
                    cur.copy(
                        hasLoadedCatalog = true,
                        tvGuideGridMode = grid,
                        tvGuideReplaysOnly = true,
                        sources = listOf(source),
                        visibleChannels = listOf(catchupCh, liveOnlyCh),
                        allEnabledChannels = listOf(catchupCh, liveOnlyCh),
                        buckets = listOf("Sports", "News"),
                        replayWindowProgramsByChannelId = mapOf(catchupCh.channelId to listOf(storedProgram)),
                        lastReturnedChannelId = catchupCh.channelId,
                        lastReturnedProgramStartSec = pastStart,
                        pendingDirectoryFocusRestore = true,
                        returnToDirectoryFocusSeq = 1,
                    )
                }
            }
            compose.waitUntil(timeoutMillis = 3_000L) { focusedText().contains("Championship Encore") }
            compose.onNode(hasText("Championship Encore", substring = true) and isFocused()).assertIsDisplayed()
            compose.onNodeWithText("Live Only News", substring = true).assertDoesNotExist()
            assertTrue(
                "Expected focus restored on Championship Encore, got: ${focusedText()}",
                focusedText().contains("Championship Encore"),
            )
            if (!grid) {
                pressKey(KeyEvent.KEYCODE_DPAD_CENTER)
                compose.waitUntil(timeoutMillis = 3_000L) {
                    compose.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty() &&
                        focusedText().contains("Championship Encore")
                }
                pressKey(KeyEvent.KEYCODE_DPAD_CENTER)
                compose.waitUntil(timeoutMillis = 3_000L) { focusedText().contains("Play Catch-Up Replay") }
                compose.onNodeWithText("Play Catch-Up Replay").assertIsDisplayed()
                if (playSelection) {
                    pressKey(KeyEvent.KEYCODE_DPAD_CENTER)
                    compose.waitUntil(timeoutMillis = 5_000L) { vm.uiState.value.singlePlayer.isCatchupPlayback }
                    val player = vm.uiState.value.singlePlayer
                    assertEquals(catchupCh.channelId, player.activeChannelId)
                    assertEquals(pastStart, player.currentProgramStartSec)
                    assertEquals(pastProgram.title, player.currentProgramTitle)
                    return
                }
                pressKey(KeyEvent.KEYCODE_BACK)
                compose.waitUntil(timeoutMillis = 3_000L) { focusedText().contains("Replay Sports 1") }
                compose.onNode(hasText("Championship Encore", substring = true) and isFocused()).assertIsDisplayed()
            }
        } finally {
            vmRef?.let { vm ->
                runCatching {
                    compose.runOnUiThread {
                        if (vm.uiState.value.singlePlayer.isSinglePlayerOpen) {
                            vm.closeSinglePlayer(resumeGuidePreview = false)
                        }
                    }
                }
                runCatching { compose.waitForIdle() }
            }
            runBlocking {
                db.epgProgramDao().deleteBySource(sourceId)
                db.channelDao().deleteBySource(sourceId)
                db.playlistSourceDao().deleteById(sourceId)
            }
        }
    }

    @Test
    fun playbackRecoveryShowsSwDecodeAndCopiesRedactedDetails() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val cb = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cb.setPrimaryClip(android.content.ClipData.newPlainText("clear", ""))
        try {
            val vm = mountTvRoot(initialSection = NavSection.TV_GUIDE)
            compose.runOnUiThread {
                setUiState(vm) { cur ->
                    cur.copy(
                        singlePlayer = ActivePlaybackState(
                            isSinglePlayerOpen = true,
                            title = "Sample 4K",
                            activeChannelId = "ch_dec",
                            activeSourceId = "src_1",
                            isLiveStream = true,
                            isBuffering = false,
                            errorMessage = "Hardware decoder failed on https://secretuser:secretpass@192.0.2.44:8080/live/1.ts",
                            errorCode = PlaybackErrorCode.UNAVAILABLE,
                            isDecoderFailure = true,
                            videoDecoderOverride = null,
                        ),
                    )
                }
            }
            compose.waitForIdle()
            compose.onNodeWithText("Try software decoding").assertIsDisplayed()
            compose.onNodeWithText("Copy playback details").assertDoesNotExist()
            compose.onAllNodes(
                androidx.compose.ui.test.hasText("Options") and androidx.compose.ui.test.hasClickAction(),
            ).onFirst().assertIsDisplayed().performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Copy playback details").assertIsDisplayed()
            compose.onNodeWithText("Copy playback details").performClick()
            compose.waitForIdle()

            val copied = cb.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            assertTrue("Expected non-empty copied diagnostics", copied.contains("Playback Details"))
            assertTrue("Expected category in copied diagnostics", copied.contains("DECODER"))
            assertTrue("Expected no http:// URL in copied text: $copied", !copied.contains("http://") && !copied.contains("https://"))
            assertTrue("Expected no IP address in copied text: $copied", !copied.contains("192.0.2.44"))
            assertTrue("Expected no secret user/pass in copied text: $copied", !copied.contains("secretuser") && !copied.contains("secretpass"))
        } finally {
            cb.setPrimaryClip(android.content.ClipData.newPlainText("clear", ""))
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test
    fun and04_focusedMovieTitleStaysVisibleInsideViewportWithContinueWatching() {
        val vm = mountTvRoot(initialSection = NavSection.VOD_LIBRARY, jellyfinConfigured = false, withXtreamSource = true)
        val movies = (1..4).map { idx ->
            VodCatalogItem(
                id = "m_$idx",
                sourceId = "xtream_1",
                kind = VodKind.MOVIE,
                title = "Feature Film $idx",
                categoryId = "c1",
                categoryName = "Movies",
                year = "2026",
            )
        }
        val cwItem = UnifiedContinueWatchingItem(
            key = "iptv_vod:m_1",
            source = ContinueWatchingSource.OFFLINE_VOD,
            title = "Feature Film 1",
            subtitle = "Resume",
            positionMs = 15_000L,
            durationMs = 120_000L,
            updatedAtEpochMs = System.currentTimeMillis(),
            completionPercent = 12,
        )
        compose.runOnUiThread {
            setUiState(vm) { cur ->
                cur.copy(
                    selectedOnDemandSourceKey = "xtream_1",
                    unifiedContinueWatching = listOf(cwItem),
                    iptvVod = IptvVodUiState(
                        selectedSourceId = "xtream_1",
                        selectedKind = VodKind.MOVIE,
                        categories = listOf(VodCategory("c1", "Movies", VodKind.MOVIE)),
                        selectedCategoryId = "c1",
                        items = movies,
                    ),
                )
            }
        }
        compose.waitForIdle()
        compose.onAllNodes(hasText("Feature Film 1"))[0].requestFocus()
        compose.waitForIdle()
        // Move Down from Continue Watching into the movie row below and verify title is NOT clipped.
        pressKey(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.waitForIdle()
        val inVerticalGrid = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        val inHorizontalRail = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
        val focusedMovieNode = compose.onNode(
            isFocused() and hasText("Feature Film", substring = true) and inVerticalGrid and !inHorizontalRail,
        ).assertIsDisplayed().fetchSemanticsNode()
        compose.runOnIdle {
            // The TV focus animation scales the card. Transform both edges without clipping
            // so the expected height uses the same root pixels as the visible bounds.
            val coords = focusedMovieNode.layoutInfo.coordinates
            val top = coords.localToRoot(Offset.Zero).y
            val bottom = coords.localToRoot(Offset(0f, focusedMovieNode.size.height.toFloat())).y
            assertEquals("Focused grid tile must be fully visible", bottom - top, focusedMovieNode.boundsInRoot.height, 1f)
        }
    }
}
