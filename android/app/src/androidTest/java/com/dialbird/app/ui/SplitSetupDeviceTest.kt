package com.dialbird.app.ui

import android.os.Bundle
import android.os.LocaleList
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.ui.guide.TvGuideScreen
import com.dialbird.app.ui.onboarding.OnboardingScreen
import com.dialbird.app.ui.settings.SourceEditorDialog
import com.dialbird.app.ui.settings.SourceEditorTarget
import com.dialbird.app.ui.settings.SourceGroupFilterDialog
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.jetbrains.compose.resources.getString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Real activity windows. The launcher can require a system split, IME or D-pad without changing app settings. */
@OptIn(ExperimentalTestApi::class)
class SplitSetupDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val requireSplit = args.getString("requireSetupSplit") == "true"
    private val requireIme = args.getString("requireSourceIme") == "true"
    private val useDpad = args.getString("setupDpad") == "true"
    private val locale = Locale.forLanguageTag(args.getString("setupLanguage") ?: "en")
    private val originalLocales = LocaleList.getDefault()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var store: DialbirdStore
    private lateinit var db: DialbirdDatabase

    @get:Rule(order = 0)
    val closeAfterComposition = object : ExternalResource() {
        override fun after() {
            try {
                if (::store.isInitialized) instrumentation.runOnMainSync { store.onCleared() }
            } finally {
                LocaleList.setDefault(originalLocales)
                runBlocking<Unit> { scope.coroutineContext[Job]?.cancelAndJoin() }
                if (::db.isInitialized) db.close()
            }
        }
    }

    @get:Rule(order = 1) val compose = createAndroidComposeRule<ComponentActivity>()

    private fun mount(content: @Composable () -> Unit) {
        if (requireSplit) {
            compose.waitUntil(10_000) { compose.activity.isInMultiWindowMode && compose.activity.hasWindowFocus() }
        }
        // Compose resource selection on Android also consults the process locale.
        // The outer rule restores this test-only override after the root is disposed.
        LocaleList.setDefault(LocaleList(locale))
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.Locales(androidx.compose.ui.text.intl.LocaleList(locale.toLanguageTag())),
            ) {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = locale) {
                        Surface(Modifier.fillMaxSize(), color = LocalDialbirdColors.current.canvas) {
                            ProvidePlatformBackHost { content() }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        verifyPane("mounted")
    }

    private fun verifyPane(step: String) {
        val activity = compose.activity
        val config = activity.resources.configuration
        val split = activity.isInMultiWindowMode
        val ime = keyboardVisible()
        instrumentation.sendStatus(2, Bundle().apply {
            putString("setupPane", "$step split=$split ${config.screenWidthDp}x${config.screenHeightDp}dp " +
                "font=${config.fontScale} language=${locale.language} ime=$ime dpad=$useDpad")
        })
        if (requireSplit) assertTrue("Lost split screen during $step", split)
    }

    private fun keyboardVisible(): Boolean = compose.runOnIdle {
        WindowInspector.getGlobalWindowViews().any {
            it.hasWindowFocus() && ViewCompat.getRootWindowInsets(it)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
    }

    private fun activate(action: SemanticsNodeInteraction) {
        val node = action.assertIsDisplayed().fetchSemanticsNode()
        assertEquals("Clipped action", node.size.height.toFloat(), node.boundsInWindow.height, 1f)
        if (useDpad) {
            // The launcher selects its split pane by touch. A hardware Tab enters keyboard
            // mode before requesting focus, including after an editable field took input.
            if (requireIme) instrumentation.uiAutomation.waitForIdle(250, 3_000)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            if (requireIme) instrumentation.uiAutomation.waitForIdle(250, 3_000)
            compose.waitForIdle()
            action.requestFocus().assertIsFocused()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        } else {
            action.performTouchInput { click() }
        }
        compose.waitForIdle()
    }

    private fun createOfflineStore(state: MainUiState) {
        db = Room.inMemoryDatabaseBuilder(instrumentation.targetContext, DialbirdDatabase::class.java).build()
        val offline = IptvHttpClient(OkHttpClient.Builder().addInterceptor { error("Unexpected network request") }.build())
        val engine = object : PlaybackEngine {
            override val slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
            override fun acquireSlot(slotId: Int): Nothing = error("Unexpected playback")
            override fun releaseSlot(slotId: Int) = Unit
            override fun supportsSoftwareVideoDecoder() = false
            override fun recommendedMaxMultiViewSlots() = 2
        }
        compose.runOnUiThread {
            store = DialbirdStore(
                parentScope = scope, dbProvider = { db }, playbackEngine = engine,
                autoStartStartupLoads = false, httpClient = offline,
            )
            store.mutableUiState.value = state
        }
    }

    @Test
    fun firstModuleIsVisibleAndAllChoicesRemainReachable() {
        val state = MainUiState(isTvDevice = false, onboardingInitialStep = 1)
        createOfflineStore(state)
        mount { OnboardingScreen(state = state, viewModel = store) }
        val skipLabel = runBlocking { getString(Res.string.onboarding_skip_setup) }
        val skip = compose.onNode(hasContentDescription(skipLabel) or hasText(skipLabel))
        skip.assertIsDisplayed().assertHasClickAction().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val names = runBlocking {
            listOf(
                Res.string.onboarding_modules_plex_title, Res.string.jellyfin_label,
                Res.string.onboarding_modules_iptv_live_title, Res.string.onboarding_modules_sports_title,
                Res.string.onboarding_modules_dvr_title, Res.string.onboarding_modules_iptv_vod_title,
            ).map { getString(it) }
        }
        val first = compose.onNodeWithText(names.first())
        val title = compose.onNodeWithText(names.first(), useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode()
        assertEquals(title.size.height.toFloat(), title.boundsInWindow.height, 1f)
        first.assertIsDisplayed().assertIsOff().performTouchInput { click() }
        first.assertIsOn()
        verifyPane("first module selected")
        for (name in names.drop(1)) {
            compose.onNodeWithText(name, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText(names.last()).assertIsOff().performClick().assertIsOn()
        first.performScrollTo().assertIsOn()
        verifyPane("all six modules reached")
    }

    @Test
    fun compactBottomDestinationsExposeEveryLabelWithoutEllipsis() {
        val state = MainUiState(
            isTvDevice = false, onboardingCompleted = true, modulesConfigured = true, hasLoadedCatalog = true,
            enabledModules = EnabledAppModules(iptvLive = true, sportsHub = true, dvrRecordings = true),
            activeSection = NavSection.TV_GUIDE, tvGuideGridMode = true, previewInGuide = false,
        )
        createOfflineStore(state)
        // Measure the pane available to navigation, not the entire device display.
        var pane = DpSize.Zero
        mount {
            val density = LocalDensity.current
            Spacer(
                Modifier.fillMaxSize()
                    .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
                    .onSizeChanged { pane = with(density) { DpSize(it.width.toDp(), it.height.toDp()) } },
            )
            DialbirdRootApp(viewModel = store)
        }
        val metrics = compose.activity.resources.displayMetrics
        val short = pane.height < 480.dp
        val header = !short && pane.width >= 1100.dp
        val rail = !header && pane.width >= (if (short) 520.dp else 600.dp)
        val bottom = !header && !rail
        val compactLabels = short || pane.width < 840.dp
        val mode = when {
            header -> "header"
            bottom -> "bottom"
            compactLabels -> "compact rail"
            else -> "expanded rail"
        }
        val tabs = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        val labels = compose.onAllNodes(
            hasAnyAncestor(tabs) and SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
            useUnmergedTree = true,
        )
        val handheldSections = DialbirdNavPolicy.handheldSectionsFor(state)
        val expectedSections = when {
            bottom -> listOf(NavSection.HOME, NavSection.TV_GUIDE, NavSection.SPORTS, NavSection.RECORDINGS)
            header -> DialbirdNavPolicy.headerTabSectionsFor(handheldSections)
            else -> handheldSections
        }
        val expected = runBlocking {
            expectedSections.map { section ->
                val labelRes = when {
                    header && section == NavSection.TV_GUIDE -> Res.string.re_ui_live_tv
                    header && section == NavSection.VOD_LIBRARY &&
                        !DialbirdNavPolicy.usePlexLabelForVod(state.enabledModules) -> Res.string.vod_library_heading
                    else -> DialbirdNavPolicy.navLabelRes(section, state.enabledModules, compact = compactLabels)
                }
                getString(labelRes)
            } + if (bottom) listOf(getString(Res.string.common_more)) else emptyList()
        }
        compose.waitUntil(5_000) { labels.fetchSemanticsNodes().size >= expected.size }
        labels.assertCountEquals(expected.size)
        val measured = (0 until expected.size).map { index ->
            val layouts = mutableListOf<TextLayoutResult>()
            val label = labels[index]
            if (rail) label.performScrollTo()
            label.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            layouts.single().also { layout ->
                instrumentation.sendStatus(2, Bundle().apply {
                    putString("navLayout", "$mode ${layout.layoutInput.text.text} size=${layout.size} " +
                        "paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height} " +
                        "lines=${layout.lineCount} overflow=${layout.hasVisualOverflow}")
                })
            }
        }
        val rendered = measured.map { layout ->
            val name = layout.layoutInput.text.text
            assertTrue(name.isNotBlank())
            if (!header) {
                assertFalse("Overflow on $name", layout.hasVisualOverflow)
                if (rail && compactLabels && name == "Recordings") {
                    assertEquals("Orphaned letter in $mode at $pane", 1, layout.lineCount)
                }
            } else {
                // HeaderTab uses softWrap=false inside horizontalScroll (maxWidth=Infinity),
                // so multiParagraph.width is Int.MAX_VALUE; verify actual glyph bounds instead.
                assertFalse("Height overflow on $name", layout.didOverflowHeight)
                assertTrue("Glyph clipped on $name (${layout.getLineRight(0)} > ${layout.size.width})",
                    layout.getLineRight(0) <= layout.size.width + 1f)
            }
            assertFalse("Ellipsis on $name", (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
            name
        }
        assertEquals(expected.size, rendered.toSet().size)
        assertEquals(expected.toSet(), rendered.toSet())
        fun target(label: String): SemanticsNodeInteraction {
            val tab = compose.onNode(tabs and hasText(label))
            if (rail) tab.performScrollTo()
            return tab.assertIsDisplayed().assertHasClickAction().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        }
        val targets = expected.map { label ->
            target(label).also {
                val node = it.fetchSemanticsNode()
                assertEquals("$mode clipped $label", node.size.height.toFloat(), node.boundsInWindow.height, 1f)
                assertEquals("$mode clipped $label", node.size.width.toFloat(), node.boundsInWindow.width, 1f)
            }
        }
        if (rail) {
            // All rows share a scroll offset. Compare their unclipped positions at the same offset.
            val nodes = targets.map { it.fetchSemanticsNode() }
            assertTrue("Incorrect order or overlap in $mode", nodes.zipWithNext().all { (a, b) ->
                a.positionInRoot.y + a.size.height <= b.positionInRoot.y + 1f
            })
        } else {
            val rects = targets.map { it.fetchSemanticsNode().boundsInWindow }
            assertTrue("Tab clipped offscreen: $rects in ${metrics.widthPixels}px",
                rects.all { it.left >= 0f && it.right <= metrics.widthPixels + 1f })
            val centers = rects.map { it.center.x }
            val rtl = android.text.TextUtils.getLayoutDirectionFromLocale(locale) == android.view.View.LAYOUT_DIRECTION_RTL
            assertTrue("Wrong tab order $centers", centers.zipWithNext().all { (a, b) -> if (rtl) a > b else a < b })
            assertTrue("Adjacent tabs overlap: $rects", rects.zipWithNext().all { (a, b) ->
                if (rtl) a.left >= b.right - 1f else a.right <= b.left + 1f
            })
        }
        fun destination(section: NavSection) = target(expected[expectedSections.indexOf(section)])
        fun open(section: NavSection) {
            destination(section).assertIsNotSelected().performTouchInput { click() }
            compose.waitUntil(5_000) { store.uiState.value.activeSection == section }
            destination(section).assertIsSelected()
        }
        destination(NavSection.TV_GUIDE).assertIsSelected()
        open(NavSection.RECORDINGS)
        if (NavSection.FAVORITES in expectedSections) {
            open(NavSection.FAVORITES)
        }
        open(NavSection.TV_GUIDE)
        verifyPane("$mode at $pane, ${expected.size} labels, tap targets, order and navigation")
    }

    @Test
    fun emptyGuideOpensSourcesFromVisibleAction() {
        val state = MainUiState(
            isTvDevice = false, onboardingCompleted = true, modulesConfigured = true, hasLoadedCatalog = true,
            enabledModules = EnabledAppModules(iptvLive = true), activeSection = NavSection.TV_GUIDE,
            tvGuideGridMode = true, previewInGuide = false,
        )
        createOfflineStore(state)
        mount { TvGuideScreen(state, store, isPhoneCompact = true) }
        activate(compose.onNodeWithText("Add source").performScrollTo())
        compose.waitUntil(5_000) {
            store.uiState.value.activeSection == NavSection.SETTINGS && store.uiState.value.pendingOpenSources
        }
        verifyPane("sources requested")
    }

    @Test
    fun groupSearchCanSelectFirstAndLastResults() {
        val source = PlaylistSourceEntity(
            id = "fixture", name = "Provider", sourceType = SourceType.XTREAM.name,
            classificationMode = "CURATED_PASSTHROUGH",
            includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(listOf("Local")),
        )
        var saved: Collection<String>? = null
        mount {
            SourceGroupFilterDialog(
                source = source,
                onLoadGroups = { List(32) { SourceGroupSummary("Feed $it", -1) } },
                onSaveGroups = { saved = it },
                onDismiss = {},
            )
        }
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertIsDisplayed()
        compose.onNodeWithText(runBlocking { getString(Res.string.common_cancel) }).assertIsDisplayed()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasSetTextAction())
        val search = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        search.performTouchInput { click() }
        if (requireIme) compose.waitUntil(5_000) { keyboardVisible() }
        search.assertIsFocused().performTextReplacement("Feed")
        verifyPane("filtered")
        val french = locale.language == "fr"
        val bulk = if (french) "Sélectionner visibles" else "Select Visible"
        list.performScrollToNode(hasText(bulk))
        compose.onNodeWithText(bulk).assertIsDisplayed()
        for (label in listOf("Feed 0", "Feed 31")) {
            // Finding a partially visible lazy row does not align it with the viewport.
            list.performScrollToKey("group:${SourceGroupFilter.normalizeKey(label)}")
            if (requireIme) assertTrue("IME closed before $label", keyboardVisible())
            activate(compose.onNodeWithText(label))
            verifyPane(label)
        }
        activate(compose.onNodeWithText(if (french) "Enregistrer & synchroniser" else "Save & Sync").assertIsEnabled())
        compose.runOnIdle { assertEquals(setOf("Local", "Feed 0", "Feed 31"), saved?.toSet()) }
    }

    @Test
    fun collapsedOffsetsRevealAndClearEachRejection() {
        val secrets = InMemorySecretStore()
        val saved = mutableListOf<Int>()
        var catchup: Int? = null
        mount {
            SourceEditorDialog(
                target = SourceEditorTarget(null, SourceType.M3U_PLAYLIST),
                secretStore = secrets,
                onDismiss = {},
                onSave = { source, _, _, done -> saved += source.epgOffsetMinutes; done(true) },
                onLoadDraftGroups = { _, _ -> emptyList() },
                onCatchupOffsetSaved = { _, minutes -> catchup = minutes },
            )
        }
        fun settleIme() {
            instrumentation.uiAutomation.waitForIdle(250, 3_000)
            compose.waitForIdle()
        }
        fun submitSave() {
            settleIme()
            if (compose.onAllNodes(hasText("Done") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()) {
                activate(compose.onNode(hasText("Done") and hasClickAction()).performScrollTo())
                compose.waitUntil(5_000) { !keyboardVisible() }
                settleIme()
            }
            activate(compose.onNode((hasText("Save & Sync Source") or hasText("Save")) and hasClickAction()).performScrollTo())
        }
        compose.onNode(hasSetTextAction() and hasText("Playlist URL or document"))
            .performScrollTo().performTextReplacement("https://example.invalid/fixture.m3u")
        settleIme()
        activate(compose.onNodeWithText("Advanced options").performScrollTo())
        for ((label, error) in listOf(
            "EPG Offset (min)" to "EPG offset must be whole minutes (-720 to 720).",
            "Catch-Up Offset (min)" to "Catch-up offset must be whole minutes (-720 to 720).",
        )) {
            val field = compose.onNode(hasSetTextAction() and hasText(label))
            for (invalid in listOf("721", "-721")) {
                field.performScrollTo()
                if (requireIme) {
                    if (useDpad) {
                        instrumentation.uiAutomation.waitForIdle(250, 3_000)
                        field.requestFocus().assertIsFocused()
                    }
                    field.performTouchInput { click() }
                    compose.waitUntil(5_000) { keyboardVisible() }
                }
                field.performTextReplacement(invalid)
                settleIme()
                activate(compose.onNodeWithText("Hide advanced options").performScrollTo())
                field.assertDoesNotExist()
                submitSave()
                compose.waitUntil(5_000) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                assertTrue(saved.isEmpty())
                compose.onNodeWithText(error).assertIsDisplayed()
                verifyPane("rejected $invalid in $label")
                field.assertIsDisplayed().performTextReplacement("30")
                compose.onNodeWithText(error).assertDoesNotExist()
            }
        }
        submitSave()
        compose.waitUntil(5_000) { saved.isNotEmpty() }
        assertEquals(listOf(30), saved)
        assertEquals(30, catchup)
        verifyPane("both corrections saved in memory")
    }
}
