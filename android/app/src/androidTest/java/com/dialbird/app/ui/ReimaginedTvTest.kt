package com.dialbird.app.ui

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.requestFocus
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import kotlinx.coroutines.cancelAndJoin
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith

/** The production root and navigation run against disposable local data. No account or stream is opened. */
@RunWith(AndroidJUnit4::class)
class ReimaginedTvTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var db: DialbirdDatabase
    private lateinit var store: DialbirdStore
    private var canvas = Color.Unspecified
    private var releases = 0
    private val engine = object : PlaybackEngine {
        override val slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override fun acquireSlot(slotId: Int): Nothing = error("Navigation must not open playback")
        override fun releaseSlot(slotId: Int) { if (slotId == 0) releases++ }
        override fun supportsSoftwareVideoDecoder() = false
        override fun recommendedMaxMultiViewSlots() = 2
    }

    @get:Rule(order = 0)
    val closeAfterComposition = object : ExternalResource() {
        override fun after() {
            try {
                instrument.runOnMainSync { if (::store.isInitialized) store.onCleared() }
            } finally {
                kotlinx.coroutines.runBlocking<Unit> {
                    scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
                }
                if (::db.isInitialized) db.close()
            }
        }
    }

    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    fun mount() {
        val now = System.currentTimeMillis() / 1_000L
        val start = now - now % 1_800L
        val source = PlaylistSourceEntity("studio", "Sample lineup", "M3U", "STANDARD")
        val lineup = listOf(
            "Wild Coast" to "Wings Over Water", "Field House" to "Sunday Match",
            "City Desk" to "The Daily Brief", "Skywatch" to "Beyond the Moon",
            "The Kitchen" to "Winter Harvest", "Road Trip" to "Island Trails",
            "Workshop" to "Oak and Ash", "Soundstage" to "Live at the Pier",
        )
        val channels = lineup.mapIndexed { i, (name, _) ->
            val id = "sample-$i"
            ChannelEntity(
                channelId = id, sourceId = source.id, title = name, channelNumber = 21 + i,
                tvgId = id, tvgIdLower = id, streamRef = "", bucket = "Sample",
            )
        }
        val next = listOf("Open Horizons", "The Lighthouse", "First Light", "Northern Skies", "The Crossing", "Riverside")
        val listings = channels.mapIndexed { i, channel ->
            channel.channelId to (0..5).map { j ->
                EpgProgramEntity(
                    sourceId = source.id, tvgIdLower = channel.tvgIdLower,
                    startEpochSec = start + 1_800L * j, endEpochSec = start + 1_800L * (j + 1),
                    title = if (j == 0) lineup[i].second else next[(i + j) % next.size],
                    subtitle = if (i + j == 0) "Season 1 · Coastal wetlands" else "",
                )
            }
        }.toMap()
        db = Room.inMemoryDatabaseBuilder(instrument.targetContext, DialbirdDatabase::class.java).build()
        runBlocking {
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(channels)
            db.epgProgramDao().insertBatch(listings.values.flatten())
        }
        compose.runOnUiThread {
            store = DialbirdStore(
                parentScope = scope,
                dbProvider = { db },
                playbackEngine = engine,
                autoStartStartupLoads = false,
                httpClient = IptvHttpClient(OkHttpClient.Builder().addInterceptor {
                    error("No HTTP expected in the local TV fixture")
                }.build()),
            )
            store.mutableUiState.value = MainUiState(
                isTvDevice = true, onboardingCompleted = true, modulesConfigured = true, hasLoadedCatalog = true,
                enabledModules = EnabledAppModules(iptvLive = true, sportsHub = false, plex = true),
                activeSection = NavSection.HOME, sources = listOf(source), buckets = listOf("Sample"),
                allEnabledChannels = channels, visibleChannels = channels, epgByChannelId = listings,
                epgSummaryEpochSec = now, previewInGuide = true, autoPreviewInGuide = false,
                favoriteChannelIds = setOf(channels.first().channelId),
            )
        }
        compose.setTvContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(input) { input.requestInputMode(InputMode.Keyboard) }
            val state by store.uiState.collectAsState()
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(
                    palette = if (state.themeMode == AppThemeMode.LIGHT) CinemaGlassLightPalette else CinemaGlassDarkPalette,
                    locale = Locale.ENGLISH,
                ) {
                    val colors = LocalDialbirdColors.current
                    SideEffect { canvas = colors.canvas }
                    androidx.compose.material3.Surface(color = colors.canvas) {
                        DialbirdRootApp(viewModel = store)
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun tab(label: String) = compose.onNode(
        hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
    )

    private fun press(key: Int) {
        instrument.sendKeyDownUpSync(key)
        instrument.waitForIdleSync()
        compose.waitForIdle()
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureReimagined") != "true") return
        compose.waitForIdle()
        // A Compose assertion can complete before the new window buffer reaches SurfaceFlinger.
        // Sample a settled frame, not the previous theme or a partially scrolled focus target.
        val drawn = java.util.concurrent.CountDownLatch(1)
        compose.runOnUiThread {
            check(compose.activity.hasWindowFocus())
            val view = compose.activity.window.decorView
            view.postOnAnimationDelayed({
                view.postOnAnimation { view.postOnAnimation { drawn.countDown() } }
            }, 500)
        }
        check(drawn.await(5, java.util.concurrent.TimeUnit.SECONDS))
        compose.waitForIdle()
        val frame = checkNotNull(instrument.uiAutomation.takeScreenshot())
        try {
            File(instrument.targetContext.cacheDir, "reimagined-$name.png").outputStream().use {
                check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            frame.recycle()
        }
    }

    @Test
    fun horizontalFocusWaitsForOkAndCompactGuideStopsPreview() {
        tab("Home").assertIsSelected().requestFocus()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithText("Watch live").assertIsFocused()
        capture("home")
        press(KeyEvent.KEYCODE_DPAD_UP)
        tab("Home").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        tab("Live TV").assertIsFocused().assertIsNotSelected()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        tab("Library").assertIsFocused().assertIsNotSelected()
        tab("Home").assertIsSelected()
        assertEquals(NavSection.HOME, store.uiState.value.activeSection)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        tab("Live TV").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        tab("Live TV").assertIsSelected()
        assertEquals(NavSection.TV_GUIDE, store.uiState.value.activeSection)
        // The 960 × 540 TV fixture opens the compact grid. Preview remains a
        // direct action even while the channel filters are collapsed.
        compose.onNodeWithText("Watch live").assertDoesNotExist()
        compose.onNodeWithText("Search").assertIsDisplayed()
        compose.onNodeWithText("Show preview").assertIsDisplayed().requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Hide preview").assertIsFocused()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(hasText("Watch live")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Watch live").assertIsDisplayed()
        capture("guide")
        compose.runOnUiThread {
            store.mutableUiState.update { it.copy(themeMode = AppThemeMode.LIGHT) }
        }
        compose.waitForIdle()
        capture("guide-light")
        compose.runOnUiThread {
            store.mutableUiState.update { it.copy(themeMode = AppThemeMode.DARK_OLED) }
        }
        compose.waitForIdle()

        // Supply only a preview selection. No player, media surface or network is needed.
        compose.runOnUiThread {
            store.mutableUiState.update { it.copy(guidePreviewChannelId = it.visibleChannels.first().channelId) }
        }
        compose.waitForIdle()
        val before = releases
        compose.onNodeWithText("Hide preview").requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Show preview").assertIsFocused()
        compose.onNodeWithText("Watch live").assertDoesNotExist()
        assertNull(store.uiState.value.guidePreviewChannelId)
        assertEquals(before + 1, releases)
        assertEquals(true, store.uiState.value.tvGuideGridMode)
        assertEquals(true, store.uiState.value.previewInGuide)
        capture("compact")
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("Hide preview").assertIsFocused()
        compose.onNodeWithText("Watch live").assertIsDisplayed()
    }

    @Test
    fun appearanceSwitchesBetweenOledDarkAndLightWithoutChangingSection() {
        assertEquals(Color.Black, canvas)
        compose.onNode(hasContentDescription("Theme Mode")).requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.onNodeWithText("OLED Light").assertIsDisplayed()
        compose.onNodeWithText("OLED Dark").assertIsDisplayed()
        compose.onNodeWithText("Auto").assertIsDisplayed()
        compose.onNodeWithText("OLED Light").requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(AppThemeMode.LIGHT, store.uiState.value.themeMode)
        assertEquals(Color(0xFFE2E8EE), canvas)
        capture("light")
        compose.onNode(hasContentDescription("Theme Mode")).requestFocus()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNode(hasContentDescription("Settings")).assertIsFocused()
        assertEquals(NavSection.HOME, store.uiState.value.activeSection)
    }

    @Test
    fun headerSearchOpensGuideSearchModalFromHome() {
        val beforeSeq = store.uiState.value.guideSearchRequestSeq
        compose.onNode(hasContentDescription("Search")).requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(NavSection.TV_GUIDE, store.uiState.value.activeSection)
        assertEquals(beforeSeq + 1, store.uiState.value.guideSearchRequestSeq)
    }

    @Test
    fun libraryDpadUpReturnsToTopNavTab() {
        tab("Library").requestFocus()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        tab("Library").assertIsSelected()
        assertEquals(NavSection.VOD_LIBRARY, store.uiState.value.activeSection)
        capture("library")
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        tab("Library").assertIsNotFocused()
        compose.onNode(isFocused() and hasAnyAncestor(hasTestTag("library-content"))).assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_UP)
        tab("Library").assertIsFocused()
    }

    @Test
    fun kidsModeHidesHeaderContrastToggleAndShowsKidsBadge() {
        compose.runOnUiThread {
            val kidsProfile = UserProfileEntity(
                id = "kids-1",
                name = "Sam",
                avatarColor = "#2E7D32",
                isKidsProfile = true,
            )
            store.mutableUiState.update {
                it.copy(activeProfile = kidsProfile, profiles = listOf(kidsProfile))
            }
        }
        compose.waitForIdle()
        compose.onNode(hasContentDescription("Theme Mode")).assertDoesNotExist()
        compose.onNode(hasContentDescription("Sam · Kids")).assertIsDisplayed()
    }
}
