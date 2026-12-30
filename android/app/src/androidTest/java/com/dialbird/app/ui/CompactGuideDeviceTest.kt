package com.dialbird.app.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Exercises the production parser, Room publication, phone navigation chrome and timeline together. */
@OptIn(ExperimentalTestApi::class)
class CompactGuideDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var store: DialbirdStore
    private lateinit var db: DialbirdDatabase
    private val size = mutableStateOf(DpSize(360.dp, 720.dp))
    private val font = mutableStateOf(1f)
    private val originalLocales = android.os.LocaleList.getDefault()
    private val language = mutableStateOf(Locale.ENGLISH)
    private val light = mutableStateOf(false)
    private val direction = mutableStateOf(LayoutDirection.Ltr)
    private val engine = object : PlaybackEngine {
        override val slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override fun acquireSlot(slotId: Int): Nothing = error("Panning must not start playback")
        override fun releaseSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder() = false
        override fun recommendedMaxMultiViewSlots() = 2
    }

    @get:Rule(order = 0)
    val closeAfterComposition = object : ExternalResource() {
        override fun after() {
            try {
                if (::store.isInitialized) InstrumentationRegistry.getInstrumentation().runOnMainSync { store.onCleared() }
            } finally {
                android.os.LocaleList.setDefault(originalLocales)
                runBlocking<Unit> { scope.coroutineContext[Job]?.cancelAndJoin() }
                if (::db.isInitialized) db.close()
            }
        }
    }

    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule(order = 2) val testName = org.junit.rules.TestName()
    private val largeSchedule get() = testName.methodName in setOf("fullGuideInteractionFrames", "fullGuideRoundTripFrames")
    private val guideWorkload get() = largeSchedule ||
        testName.methodName in setOf("smallGuideInteractionFrames", "smallGuideRoundTripFrames")

    private val qualitySamples = mapOf(
        "Sunrise Documentary Channel UHD" to "4K",
        "Travel UHD 24" to "4K24",
        "Weather UHD 50" to "4K50",
        "World UHD 60" to "4K60",
    )

    @Before
    fun mount() {
        val source = PlaylistSourceEntity("short", "Short guide", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 0)
        val playlist = buildString {
            appendLine("#EXTM3U")
            repeat(if (largeSchedule) 512 else 12) { i ->
                val title = qualitySamples.keys.elementAtOrNull(i - 8) ?: "Station $i"
                appendLine("""#EXTINF:-1 tvg-id="tv$i" group-title="Local",$title""")
                appendLine("https://fixture.example/live/$i")
            }
        }
        val url = "https://fixture.example/playlist"
        val http = IptvHttpClient(OkHttpClient.Builder().addInterceptor { chain ->
            check(chain.request().url.toString() == url)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").body(playlist.toResponseBody()).build()
        }.build())
        db = Room.inMemoryDatabaseBuilder(context, DialbirdDatabase::class.java).build()
        val channels = runBlocking {
            val secrets = InMemorySecretStore()
            secrets.setSecrets(source.id, SourceSecrets(playlistUrl = url))
            db.playlistSourceDao().upsert(source)
            assertNull(SyncRepository(db, secrets, http).syncSingleSource(source.id))
            db.channelDao().getAllEnabledChannels()
        }
        assertEquals(if (largeSchedule) 512 else 12, channels.size)
        val start = System.currentTimeMillis() / 1_800_000L * 1800L
        val schedule = if (largeSchedule) {
            val events = channels.associate { ch ->
                ch.channelId to List(96) { slot ->
                    val time = start + (slot - 12) * 1800L
                    EpgProgramEntity(
                        sourceId = ch.sourceId, tvgIdLower = ch.tvgIdLower, title = "Bulletin ${ch.tvgIdLower} $slot",
                        startEpochSec = time, endEpochSec = time + 1800L,
                    )
                }
            }
            assertEquals(49_152, events.values.sumOf { it.size })
            runBlocking { events.values.flatten().chunked(512).forEach { db.epgProgramDao().insertBatch(it) } }
            events.mapValues { (_, entries) -> entries.subList(12, 14) }
        } else emptyMap()
        compose.runOnUiThread {
            store = DialbirdStore(
                parentScope = scope, dbProvider = { db }, playbackEngine = engine,
                autoStartStartupLoads = false, httpClient = http,
            )
            store.mutableUiState.value = MainUiState(
                isTvDevice = false, onboardingCompleted = true, modulesConfigured = true, hasLoadedCatalog = true,
                enabledModules = EnabledAppModules(iptvLive = true), activeSection = NavSection.TV_GUIDE,
                sources = listOf(source), allEnabledChannels = channels, visibleChannels = channels,
                buckets = listOf("Local"), tvGuideGridMode = true, previewInGuide = false,
                epgByChannelId = schedule,
                epgSummaryEpochSec = if (largeSchedule) start else 0L,
                guideHealth = if (largeSchedule) GuideHealthSummary(status = GuideHealthStatus.HEALTHY)
                    else GuideHealthSummary(status = GuideHealthStatus.NO_GUIDE_CONFIGURED, shouldShowBanner = true),
            )
        }
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(size.value) then
                    DeviceConfigurationOverride.Locales(androidx.compose.ui.text.intl.LocaleList(language.value.toLanguageTag())),
            ) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, font.value),
                    LocalIsTvDevice provides false,
                ) {
                    val palette = if (light.value) CinemaGlassLightPalette else CinemaGlassDarkPalette
                    DialbirdAppTheme(palette = palette, locale = language.value) {
                        CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                            androidx.compose.material3.Surface(color = palette.canvas) {
                                androidx.compose.runtime.key(language.value) {
                                    if (guideWorkload) {
                                        // Give both builds the same measured guide viewport. The root
                                        // navigation host changed signatures after the 394 snapshot.
                                        ProvidePlatformBackHost {
                                            val state = store.uiState.collectAsStateMultiplatform()
                                            com.dialbird.app.ui.guide.TvGuideScreen(
                                                state.value, store, isPhoneCompact = true,
                                            )
                                        }
                                    } else {
                                        DialbirdRootApp(viewModel = store)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private val marker = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Current time slot")

    @Test
    fun importedStationsAndScaleSurviveResizingAndLargeType() {
        val row = hasText("Station 0") and hasClickAction()
        val clipped = mutableListOf<String>()
        for ((width, height) in listOf(800 to 360, 640 to 320, 360 to 720)) {
            for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
                compose.runOnIdle {
                    size.value = DpSize(width.dp, height.dp)
                    font.value = scale
                }
                compose.waitUntil(5_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
                if (InstrumentationRegistry.getArguments().getString("captureGuide") == "true") {
                    val frame = compose.onRoot().captureToImage().asAndroidBitmap()
                    File(context.cacheDir, "guide-$width-$scale.png").outputStream().use {
                        check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                }
                val station = compose.onAllNodes(row).onFirst().fetchSemanticsNode()
                val visible = station.boundsInRoot.height
                if (visible < station.size.height - 1 || !compose.onAllNodes(row).onFirst().isDisplayed()) {
                    clipped += "${width}x$height/$scale: ${station.boundsInRoot}, expected ${station.size.height}px"
                }
                if (!compose.onNode(marker).isDisplayed()) clipped += "${width}x$height/$scale: missing time scale"
            }
        }
        assertTrue("Guide content clipped: $clipped", clipped.isEmpty())
    }

    @Test
    fun blankSyncTextDoesNotAnnounceAnEmptyCatalogWithImportedChannels() {
        compose.runOnIdle { size.value = DpSize(800.dp, 360.dp) }
        compose.onNodeWithText("Station 0").assertIsDisplayed()
        compose.onNodeWithText("No sources configured", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Active", useUnmergedTree = true).assertIsDisplayed()
    }

    private fun saveGuideFrame(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureGuide") != "true") return
        val frame = compose.onRoot().captureToImage().asAndroidBitmap()
        File(context.cacheDir, "guide-$name.png").outputStream().use {
            check(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun publishSchedule() {
        val state = store.uiState.value
        val start = System.currentTimeMillis() / 1_800_000L * 1800L
        val first = state.visibleChannels.first { it.title == "Station 0" }
        val feature = EpgProgramEntity(
            sourceId = first.sourceId, tvgIdLower = first.tvgIdLower,
            startEpochSec = start, endEpochSec = start + 7200L, title = "Archive feature",
        )
        // The grid deliberately prioritizes the persisted window over the current/next summary.
        runBlocking {
            db.epgProgramDao().deleteBySource(first.sourceId)
            db.epgProgramDao().insertBatch(listOf(feature))
        }
        compose.runOnIdle {
            store.mutableUiState.value = state.copy(
                epgRevision = state.epgRevision + 1,
                epgSummaryEpochSec = start,
                epgByChannelId = mapOf(first.channelId to listOf(feature)),
                guideHealth = GuideHealthSummary(status = GuideHealthStatus.HEALTHY),
            )
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Archive feature", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun translatedSyncFailureAndNormalScheduleRetainTheFirstStation() {
        val row = hasText("Station 0") and hasClickAction()
        for ((width, height) in listOf(640 to 320, 800 to 360, 360 to 720)) {
            compose.runOnIdle {
                size.value = DpSize(width.dp, height.dp)
                android.os.LocaleList.setDefault(android.os.LocaleList(Locale.FRENCH))
                language.value = Locale.FRENCH
                font.value = 2f
                val state = store.uiState.value
                store.mutableUiState.value = state.copy(
                    sources = state.sources.map { it.copy(lastSyncError = "Network unavailable") },
                    guideHealth = GuideHealthSummary(status = GuideHealthStatus.GUIDE_STALE, shouldShowBanner = true),
                )
            }
            saveGuideFrame("error-$width")
            compose.onNodeWithText("Le guide est obsolète", useUnmergedTree = true).assertIsDisplayed()
            val station = compose.onNode(row).assertIsDisplayed().fetchSemanticsNode()
            assertTrue("Clipped station at $width", station.boundsInRoot.height >= station.size.height - 1)
            compose.runOnIdle {
                val state = store.uiState.value
                store.mutableUiState.value = state.copy(sources = state.sources.map { it.copy(lastSyncError = "") })
            }
            publishSchedule()
            compose.onNode(row).assertIsDisplayed()
            saveGuideFrame("show-$width")
            compose.onNodeWithText("Archive feature", substring = true, useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test
    fun wideGapAndTwoHourShowKeepOneVisibleTitleDuringPanAndThemeChanges() {
        val strip = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(marker)
        compose.runOnIdle { size.value = DpSize(360.dp, 720.dp) }
        for (title in listOf("No Schedule Info", "Archive feature")) {
            if (title == "Archive feature") publishSchedule()
            val station = compose.onNode(hasText("Station 0") and hasClickAction())
            fun checkLabel() {
                val bounds = station.fetchSemanticsNode().boundsInRoot
                val drawnText = hasText(title, substring = true) and
                    SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult)
                val labels = compose.onAllNodes(drawnText, useUnmergedTree = true)
                    .fetchSemanticsNodes().filter {
                        val label = it.boundsInRoot
                        // Unplaced prefetched rows can have bounds at the list origin in the channel column.
                        label.left >= bounds.right && label.center.y in bounds.top..bounds.bottom &&
                            label.width > 0f && label.height > 0f
                    }
                assertEquals("Expected a single visible $title at $bounds. Found ${labels.map { it.boundsInRoot }}", 1, labels.size)
                val label = labels.single()
                assertTrue("Title clipped offscreen: ${label.boundsInRoot}",
                    label.boundsInRoot.width >= label.size.width - 1f)
            }
            checkLabel()
            compose.onNode(strip).performTouchInput {
                swipe(centerRight, center, durationMillis = 750)
            }
            saveGuideFrame("pan-${light.value}")
            checkLabel()
            compose.runOnIdle { light.value = !light.value }
            checkLabel()
            compose.onNode(strip).performTouchInput { swipeRight() }
            checkLabel()
        }
    }

    // Keep the exact badge assertions in their own test. The earlier build uses a
    // different formatter signature, independent of scrolling and schedule lookup.
    @Test
    fun importedQualityHintsRespectFrameRateAndResolution() {
        val channels = store.uiState.value.visibleChannels
        for ((name, label) in qualitySamples) {
            val sample = channels.single { it.title == name }
            assertEquals(label, ChannelDirectoryPolicy.formatChannelHint(sample.heightPx, sample.title, sample.tvgName))
        }
    }

    private fun revealGuideAction(label: SemanticsMatcher): SemanticsNodeInteraction {
        val action = label and hasClickAction()
        if (compose.onAllNodes(action).fetchSemanticsNodes().isEmpty()) {
            // The Now chip can leave composition while the lazy strip scrolls.
            compose.onNode(
                hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup),
            ).performScrollToNode(action)
        }
        return compose.onNode(action).performScrollTo().assertIsDisplayed()
    }

    private fun openGuideSearch() {
        revealGuideAction(hasText("Search")).performClick()
    }

    @Test
    fun compactSearchKeepsTheLastChannelReachableAcrossCatalogPublication() {
        compose.runOnIdle {
            size.value = DpSize(640.dp, 320.dp)
            font.value = 1.5f
        }
        // Search remains a primary action even when the short-window filters are folded.
        revealGuideAction(hasText("Filters (", substring = true)).assertIsNotSelected()
        revealGuideAction(hasText("Search")).performTouchInput { click() }
        compose.onNode(isDialog()).assertIsDisplayed()
        val field = compose.onNode(hasSetTextAction())
        field.performScrollTo().assertIsDisplayed().performTouchInput { click() }
        val verifyIme = InstrumentationRegistry.getArguments().getString("guideRealIme") == "true"
        fun keyboardVisible() = compose.runOnIdle {
            android.view.inspector.WindowInspector.getGlobalWindowViews().any { view ->
                view.hasWindowFocus() && androidx.core.view.ViewCompat.getRootWindowInsets(view)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            }
        }
        if (verifyIme) compose.waitUntil(8_000) { keyboardVisible() }
        field.performTextReplacement("Station")
        val dialog = hasAnyAncestor(isDialog())
        val list = dialog and hasScrollToIndexAction()
        compose.waitUntil(10_000) { compose.onAllNodes(list).fetchSemanticsNodes().isNotEmpty() }
        val last = dialog and hasText("Station 7")
        // Scroll the controls away before moving through the nested lazy results.
        compose.onNode(list).performScrollTo().performScrollToNode(last)
        val target = compose.onNode(last)
        target.performScrollTo()
        if (!target.isDisplayed()) {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.sendStatus(2, android.os.Bundle().apply {
                putString("searchGeometry", compose.onNode(isDialog()).printToString(maxDepth = 6).take(8_000))
            })
            if (InstrumentationRegistry.getArguments().getString("captureGuide") == "true") {
                val screen = instrumentation.uiAutomation.takeScreenshot()
                File(context.cacheDir, "guide-search-window.png").outputStream().use {
                    check(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                screen.recycle()
            }
        }
        target.assertIsDisplayed()
        if (verifyIme) assertTrue("Lost the IME before publishing", keyboardVisible())
        compose.runOnIdle {
            val state = store.uiState.value
            val updated = state.visibleChannels.map {
                if (it.title == "Station 7") it.copy(title = "Station 7 revised") else it
            }
            store.mutableUiState.value = state.copy(visibleChannels = updated, allEnabledChannels = updated)
        }
        val revised = dialog and hasText("Station 7 revised")
        compose.waitUntil(10_000) { compose.onAllNodes(revised).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(revised).assertIsDisplayed()
        field.assertTextContains("Station")
        if (verifyIme) assertTrue("Lost the IME after publishing", keyboardVisible())
        // Close is pinned outside both scroll containers and must stay tappable with IME up.
        compose.onNodeWithText("Close").assertIsDisplayed().performTouchInput { click() }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun smallGuideInteractionFrames() = measureGuideInteractions()

    @Test
    fun fullGuideInteractionFrames() = measureGuideInteractions()

    @Test
    fun smallGuideRoundTripFrames() = measureGuideInteractions(manualReturn = true)

    @Test
    fun fullGuideRoundTripFrames() = measureGuideInteractions(manualReturn = true)

    private fun measureGuideInteractions(manualReturn: Boolean = false) {
        val count = if (largeSchedule) 512 else 12
        assertEquals(count, store.uiState.value.visibleChannels.size)
        val strip = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(marker)
        val activity = compose.activity
        val metrics = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val droppedReports = java.util.concurrent.atomic.AtomicInteger()
        val collector = android.os.HandlerThread("guide-metrics").apply { start() }
        val handler = android.os.Handler(collector.looper)
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, frame, dropped ->
            val ns = frame.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            if (ns > 0) metrics.add(ns)
            droppedReports.addAndGet(dropped)
        }
        var listenerRegistered = false
        try {
            compose.onNode(marker).assertIsDisplayed()
            val failedReturns = mutableListOf<Int>()
            compose.runOnUiThread {
                activity.window.addOnFrameMetricsAvailableListener(listener, handler)
                listenerRegistered = true
            }
            repeat(5) { pass ->
                // Start each trial at the same edge, including on builds with the broken Now action.
                compose.onNode(strip).performTouchInput { swipeRight(durationMillis = 350) }
                compose.onNode(marker).assertIsDisplayed()
                val ready = java.util.concurrent.CountDownLatch(1)
                handler.post { ready.countDown() }
                assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
                metrics.clear()
                droppedReports.set(0)
                val start = android.os.SystemClock.elapsedRealtime()
                val cpu = android.os.Process.getElapsedCpuTime()
                compose.onNode(strip).performTouchInput { swipeLeft(durationMillis = 350) }
                compose.onNode(marker).assertIsNotDisplayed()
                if (manualReturn) {
                    // Both versions can complete this path even if the Now action is broken.
                    compose.onNode(strip).performTouchInput { swipeRight(durationMillis = 350) }
                    compose.onNode(marker).assertIsDisplayed()
                }
                compose.onNodeWithText("Now").performClick()
                // Report every failing pass after collecting timings for both builds.
                val returned = compose.onNode(marker).isDisplayed()
                val panCpu = android.os.Process.getElapsedCpuTime() - cpu
                val panWall = android.os.SystemClock.elapsedRealtime() - start
                if (!returned) failedReturns += pass
                openGuideSearch()
                compose.onNode(hasSetTextAction()).performTextInput("Station 0")
                compose.waitUntil(10_000) {
                    compose.onAllNodes(
                        hasText("Station 0", substring = true) and
                            hasAnyAncestor(isDialog()) and
                            hasSetTextAction().not(),
                    ).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText("Close").performClick()
                compose.onNode(isDialog()).assertDoesNotExist()
                compose.onNodeWithText("Now").performScrollTo()
                val searchCpu = android.os.Process.getElapsedCpuTime() - cpu - panCpu
                val searchWall = android.os.SystemClock.elapsedRealtime() - start - panWall
                // Equal real-time dwell after the work, independent of the Compose test clock.
                android.os.SystemClock.sleep(750)
                compose.waitForIdle()
                val flushed = java.util.concurrent.CountDownLatch(1)
                handler.post { flushed.countDown() }
                assertTrue(flushed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val frames = buildList { while (true) add(metrics.poll() ?: break) }.sorted()
                assertTrue("No host window frames", frames.isNotEmpty())
                val p95 = frames[(frames.size * 95 - 1) / 100] / 1_000_000.0
                val report = "channels=$count pass=$pass manual=$manualReturn returned=$returned frames=${frames.size} p95Ms=$p95 " +
                    "over16ms=${frames.count { it > 16_666_667L }} droppedReports=${droppedReports.getAndSet(0)} " +
                    "panCpuMs=$panCpu panWallMs=$panWall searchCpuMs=$searchCpu searchWallMs=$searchWall " +
                    "cpuMs=${android.os.Process.getElapsedCpuTime() - cpu} wallMs=${android.os.SystemClock.elapsedRealtime() - start}"
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                    putString("guideMetrics", report)
                })
            }
            assertTrue("Now left the current slot offscreen in passes $failedReturns", failedReturns.isEmpty())
        } finally {
            if (listenerRegistered) {
                runCatching {
                    compose.runOnUiThread { activity.window.removeOnFrameMetricsAvailableListener(listener) }
                }
            }
            collector.quitSafely()
            collector.join(5_000)
        }
    }

    @Test
    fun draggingTheScaleThenPressingNowReturnsToTheCurrentSlot() {
        val strip = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(marker)
        for (dir in LayoutDirection.entries) {
            compose.runOnIdle { direction.value = dir }
            compose.onNode(marker).assertIsDisplayed()
            compose.onNode(strip).performTouchInput {
                if (dir == LayoutDirection.Rtl) swipeRight() else swipeLeft()
            }
            compose.onNode(marker).assertIsNotDisplayed()
            val now = compose.onNodeWithText("Now")
            now.assertIsNotSelected()
            repeat(2) {
                now.performClick()
                now.assertIsSelected()
                compose.onNode(marker).assertIsDisplayed()
            }
            compose.onNodeWithText("Tomorrow").performScrollTo().performClick()
            compose.onNode(marker).assertDoesNotExist()
            now.performScrollTo().performClick()
            compose.onNode(marker).assertIsDisplayed()
        }
    }
}
