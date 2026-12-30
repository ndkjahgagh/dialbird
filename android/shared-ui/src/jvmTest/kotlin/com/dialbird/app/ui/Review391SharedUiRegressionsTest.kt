package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.ui.vod.canResumeDetail
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.GuideHealthStatus
import com.dialbird.app.data.ingest.GuideHealthSummary
import com.dialbird.app.i18n.ComposeTemplateFormatter
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.ui.browse.AllChannelsScreen
import com.dialbird.app.ui.guide.TimelineChannelRowVirtualized
import com.dialbird.app.ui.guide.GuideHealthBanner
import com.dialbird.app.ui.settings.SourceEditorFormState
import com.dialbird.app.ui.settings.SourceValidationOutcome
import com.dialbird.app.ui.settings.validateHdHomeRunSourceInputs
import com.dialbird.app.ui.settings.validateXtreamSourceInputs
import com.dialbird.app.ui.sports.GameReplaysTab
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.err_provider_requires_https
import com.dialbird.shared.ui.generated.resources.source_hdhr_dispatcharr_hint
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/**
 * Regression tests for Dialbird 3.9.1 Wave 3 shared-ui fixes (UI-04, UI-05, LA-02, LA-03, LA-04c).
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class Review391SharedUiRegressionsTest {

    private val keyboardInputMode = object : InputModeManager {
        override val inputMode: InputMode = InputMode.Keyboard
        override fun requestInputMode(inputMode: InputMode): Boolean = true
    }

    @Test
    fun wrappedGuideHealthActionsStayReachableWithTheRemote() = runComposeUiTest {
        var exits = 0
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides true,
                        LocalDensity provides Density(1f, 2f),
                        LocalInputModeManager provides keyboardInputMode,
                    ) {
                        Box(Modifier.size(320.dp, 500.dp)) {
                            GuideHealthBanner(
                                health = GuideHealthSummary(
                                    status = GuideHealthStatus.GUIDE_STALE,
                                    hasPlaylistSyncError = true, errorSummary = "Sync failed",
                                ),
                                isSyncing = false, isTvDevice = true, activeTimeZone = TimeZone.getTimeZone("UTC"),
                                use24HourTime = true, primaryActionFocusRequester = null,
                                onNavigateUp = { exits++; true }, onNavigateDown = { exits++; true },
                                onSyncAll = {}, onRetryGuide = {}, onOpenSettings = {},
                            )
                        }
                    }
                }
            }
        }
        onNodeWithText("Sync failed").assertIsDisplayed()
        val sync = onNode(hasText("Sync Now") and isFocusable())
        val settings = onNode(hasText("Open settings") and isFocusable())
        sync.requestFocus()
        sync.assertIsFocused()
        assertTrue(settings.fetchSemanticsNode().boundsInRoot.top >= sync.fetchSemanticsNode().boundsInRoot.bottom)
        sync.performKeyInput { pressKey(Key.DirectionDown) }
        runOnIdle { assertEquals(0, exits) }
        settings.assertIsFocused()
        settings.performKeyInput { pressKey(Key.DirectionUp) }
        sync.assertIsFocused()
        runOnIdle { assertEquals(0, exits) }
        sync.performKeyInput { pressKey(Key.DirectionUp) }
        runOnIdle { assertEquals(1, exits) }
    }

    @Test
    fun largeTypeBoxScoresKeepIndividualPlayersFocusable() {
        assertEquals(1, com.dialbird.app.ui.sports.boxScoreAthletesPerCard(true, 2f))
        assertEquals(1, com.dialbird.app.ui.sports.boxScoreAthletesPerCard(false, 1.5f))
        assertEquals(2, com.dialbird.app.ui.sports.boxScoreAthletesPerCard(true, 1f))
    }

    @Test
    fun detailsOnlyOfferResumeForPositionsThePlayerWillRestore() {
        assertEquals(false, canResumeDetail(4_999L, 100_000L, 80))
        assertTrue(canResumeDetail(5_000L, 0L, 80))
        assertTrue(canResumeDetail(79_999L, 100_000L, 80))
        assertEquals(false, canResumeDetail(80_000L, 100_000L, 80))
        assertEquals(false, canResumeDetail(85_000L, 100_000L, 80))
    }

    @Before
    fun setUpGlobals() {
        resetJvmKeyRepeatState()
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    @After
    fun tearDownGlobals() {
        resetJvmKeyRepeatState()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private fun newForm(presetType: SourceType, saved: PlaylistSourceEntity? = null) = SourceEditorFormState(
        existing = saved,
        existingSecrets = SourceSecrets(),
        presetType = presetType,
        defaultName = "Regression Source",
        initialCatchupOffsetMinutes = 0,
        initialFilterExpression = "",
        initialManualExpiryDate = "",
    )

    @Test
    fun la02_xtreamValidationEnforcesStrictHttpsForPrimaryAndBackupMirrors() {
        val form = newForm(SourceType.XTREAM).apply {
            xtreamBase = "http://tv.example.invalid:8080"
            xtreamUser = "viewer"
            xtreamPass = "secret123"
            xtreamMirrors = "http://backup.example.invalid:8080"
        }

        val prevStrict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        try {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
            assertNull(validateXtreamSourceInputs(form))

            StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
            assertEquals(Res.string.err_provider_requires_https, validateXtreamSourceInputs(form))

            form.xtreamBase = "https://tv.example.invalid"
            assertEquals(Res.string.err_provider_requires_https, validateXtreamSourceInputs(form))

            form.xtreamMirrors = "https://backup.example.invalid"
            assertNull(validateXtreamSourceInputs(form))
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevStrict)
        }
    }

    @Test
    fun la03_manualHdhrProbeAdoptsTunerCountClampedAndPreservesExplicitStreamLimit() = runBlocking {
        // Default maxConnections == 1 adopts discovered tuner count from manual HDHR probe.
        val defaultForm = newForm(SourceType.HDHOMERUN).apply {
            hdhomerunHost = "192.168.1.50:5004"
        }
        assertEquals(1, defaultForm.maxConnections)
        val outcome = validateHdHomeRunSourceInputs(defaultForm) {
            HdHomeRunDiscoverInfo(friendlyName = "HDHomeRun FLEX 4K", tunerCount = 4)
        }
        assertEquals(SourceValidationOutcome.Proceed, outcome)
        assertEquals(4, defaultForm.maxConnections)
        assertTrue(defaultForm.hdhrSaveProbeDone)

        // Discovered tunerCount > 5 is clamped to the editor's maximum of 5 streams.
        val highTunerForm = newForm(SourceType.HDHOMERUN).apply {
            hdhomerunHost = "192.168.1.51:5004"
        }
        val highOutcome = validateHdHomeRunSourceInputs(highTunerForm) {
            HdHomeRunDiscoverInfo(friendlyName = "HDHomeRun PRIME 8", tunerCount = 8)
        }
        assertEquals(SourceValidationOutcome.Proceed, highOutcome)
        assertEquals(5, highTunerForm.maxConnections)

        // Explicit non-default maxConnections chosen by the user is preserved.
        val explicitForm = newForm(SourceType.HDHOMERUN).apply {
            hdhomerunHost = "192.168.1.52:5004"
            maxConnections = 2
        }
        val explicitOutcome = validateHdHomeRunSourceInputs(explicitForm) {
            HdHomeRunDiscoverInfo(friendlyName = "HDHomeRun FLEX 4K", tunerCount = 4)
        }
        assertEquals(SourceValidationOutcome.Proceed, explicitOutcome)
        assertEquals(2, explicitForm.maxConnections)

        val one = newForm(SourceType.HDHOMERUN).apply {
            maxConnections = 2
            maxConnections = 1
        }
        val saved = newForm(
            SourceType.HDHOMERUN,
            PlaylistSourceEntity("hdhr", "HDHR", "HDHOMERUN", "STANDARD", maxConnections = 1),
        )
        for (form in listOf(one, saved)) {
            form.hdhomerunHost = "192.168.1.54:5004"
            form.applyDiscoveredTunerCount(4)
            assertEquals(SourceValidationOutcome.Proceed, validateHdHomeRunSourceInputs(form) {
                HdHomeRunDiscoverInfo(friendlyName = "HDHomeRun FLEX 4K", tunerCount = 4)
            })
            assertEquals(1, form.maxConnections)
        }

        // Dispatcharr emulation still flags the hint while adopting tunerCount when default.
        val dispatcharrForm = newForm(SourceType.HDHOMERUN).apply {
            hdhomerunHost = "192.168.1.53:9191/hdhr"
        }
        val dispatcharrOutcome = validateHdHomeRunSourceInputs(dispatcharrForm) {
            HdHomeRunDiscoverInfo(friendlyName = "Dispatcharr HDHR", tunerCount = 3)
        }
        assertEquals(SourceValidationOutcome.Error(Res.string.source_hdhr_dispatcharr_hint), dispatcharrOutcome)
        assertTrue(dispatcharrForm.hdhrLooksLikeDispatcharr)
        assertEquals(3, dispatcharrForm.maxConnections)
    }

    @Test
    fun la04c_guideTimelineRowUsesNonBreakingSpaceAfterContinuedIndicatorInLtrAndRtl() {
        val channel = ChannelEntity(
            sourceId = "src-ui",
            channelId = "ch-1",
            title = "News 24",
            streamRef = "https://example.invalid/news.ts",
            bucket = "News",
        )
        val continued = EpgProgramEntity(
            sourceId = "src-ui",
            tvgIdLower = "ch-1",
            title = "Earlier Broadcast",
            startEpochSec = 3_600L,
            endEpochSec = 10_800L,
        )
        val utc = TimeZone.getTimeZone("UTC")
        for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            runComposeUiTest {
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true,
                            LocalDensity provides Density(1f, 1f),
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                                    Box(Modifier.size(width = 960.dp, height = 120.dp)) {
                                        TimelineChannelRowVirtualized(
                                            channel = channel,
                                            compactGuide = false,
                                            rowIndex = 0,
                                            totalRows = 1,
                                            programs = listOf(continued),
                                            windowStartSec = 7_200L,
                                            windowEndSec = 18_000L,
                                            nowSecState = remember { mutableStateOf(7_500L) },
                                            activeTimeZone = utc,
                                            use24HourTime = true,
                                            activeLocale = Locale.ENGLISH,
                                            anchorTimeEpoch = 7_200L,
                                            channelColWidth = 180.dp,
                                            pan = null,
                                            gridWidth = 600.dp,
                                            showOptions = false,
                                            isFavorite = false,
                                            isOffline = false,
                                            isPreviewing = false,
                                            focusRequester = null,
                                            restoreStart = null,
                                            longPressScope = rememberCoroutineScope(),
                                            onFocusItem = { _, _, _, _, _ -> },
                                            onOpenLive = {},
                                            onOpenProgramDetail = { _, _ -> },
                                            onLongClickChannel = { _, _, _ -> },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                waitForIdle()
                val start = formatEpochClock(continued.startEpochSec, utc, true, Locale.ENGLISH)
                val end = formatEpochClock(continued.endEpochSec, utc, true, Locale.ENGLISH)
                // The clipped cell starts at 02:00. Its spoken range must still start at 01:00.
                onNodeWithContentDescription("$start – $end", substring = true).assertIsDisplayed()
                if (direction == LayoutDirection.Ltr) {
                    val expected = "\u200E◂\uFE0E\u00A0\u2068Earlier Broadcast\u2069"
                    onNodeWithText(expected, useUnmergedTree = true).assertIsDisplayed()
                    assertTrue(
                        "LTR continued indicator must use non-breaking space \\u00A0, not ASCII space",
                        onAllNodesWithText("\u200E◂\uFE0E ", substring = true, useUnmergedTree = true)
                            .fetchSemanticsNodes().isEmpty(),
                    )
                } else {
                    val expected = "\u200F▸\uFE0E\u00A0" + LocaleFormatters.bidiWrap("Earlier Broadcast", true)
                    onNodeWithText(expected, useUnmergedTree = true).assertIsDisplayed()
                    assertTrue(
                        "RTL continued indicator must use non-breaking space \\u00A0, not ASCII space",
                        onAllNodesWithText("\u200F▸\uFE0E ", substring = true, useUnmergedTree = true)
                            .fetchSemanticsNodes().isEmpty(),
                    )
                }
            }
        }
    }

    @Test
    fun ui04_allChannelsScreenKeepsFilteredContentMountedAndPreservesFocusAcrossVisibleChannelUpdates() {
        val ch1 = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-ui",
            streamRef = "https://example.invalid/1.ts",
            title = "Alpha News",
            visibility = "visible",
        )
        val ch2 = ChannelEntity(
            channelId = "ch-2",
            sourceId = "src-ui",
            streamRef = "https://example.invalid/2.ts",
            title = "Bravo Weather",
            visibility = "visible",
        )
        val ch3 = ChannelEntity(
            channelId = "ch-3",
            sourceId = "src-ui",
            streamRef = "https://example.invalid/3.ts",
            title = "Charlie Sports",
            visibility = "visible",
        )
        withTestDialbirdStore(
            channels = listOf(ch1, ch2),
            favorites = listOf("ch-1"),
            isTvDevice = true,
            initialSection = NavSection.ALL_CHANNELS,
            startForeground = true,
        ) { store, _ ->
            runComposeUiTest {
                var screenState by mutableStateOf(
                    store.uiState.value.copy(
                        isTvDevice = true,
                        hasLoadedCatalog = true,
                        previewInGuide = false,
                        autoPreviewInGuide = false,
                        directoryFavoritesOnly = true,
                        favoriteChannelIds = setOf("ch-1", "ch-3"),
                        visibleChannels = listOf(ch1, ch2),
                    ),
                )
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true,
                            LocalInputModeManager provides keyboardInputMode,
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                ProvidePlatformBackHost {
                                    Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                        AllChannelsScreen(
                                            state = screenState,
                                            viewModel = store,
                                            activeTimeZone = TimeZone.getTimeZone("UTC"),
                                            isPhoneCompact = false,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                val alphaRow = hasText("Alpha News") and isFocusable()
                val charlieRow = hasText("Charlie Sports") and isFocusable()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(alphaRow).fetchSemanticsNodes().isNotEmpty()
                }
                onNode(alphaRow).requestFocus().assertIsFocused()
                val beforeNodeId = onNode(alphaRow).fetchSemanticsNode().id

                // Updating visibleChannels must keep existing filtered content mounted in place (no focus drop).
                runOnIdle {
                    screenState = screenState.copy(visibleChannels = listOf(ch1, ch2, ch3))
                }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(charlieRow).fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                onNode(alphaRow).assertIsDisplayed().assertIsFocused()
                assertEquals(
                    "AllChannelsScreen must update filtered rows in place without unmounting the focused item",
                    beforeNodeId,
                    onNode(alphaRow).fetchSemanticsNode().id,
                )
            }
        }
    }

    @Test
    fun ui05_gameReplaysTabKeepsContentMountedAndPreservesFocusAcrossFeedUpdates() =
        withTestDialbirdStore(channels = emptyList(), isTvDevice = true) { store, _ ->
            runComposeUiTest {
                val game1 = GameEventItem(
                    gameId = "g-1",
                    title = "Finals Game 1",
                    league = "nba",
                    leagueLabel = "NBA",
                    catchupChannelId = "ch-1",
                    catchupProgram = EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "ch-1",
                        title = "Game 1 Full Replay",
                        startEpochSec = 1_000L,
                        endEpochSec = 4_600L,
                    ),
                )
                val game2 = GameEventItem(
                    gameId = "g-2",
                    title = "Finals Game 2",
                    league = "nba",
                    leagueLabel = "NBA",
                    catchupChannelId = "ch-2",
                    catchupProgram = EpgProgramEntity(
                        sourceId = "src-1",
                        tvgIdLower = "ch-2",
                        title = "Game 2 Full Replay",
                        startEpochSec = 5_000L,
                        endEpochSec = 8_600L,
                    ),
                )
                val cw1 = PlaybackProgressEntity(
                    itemKey = "catchup:g-0",
                    itemType = "catchup",
                    itemId = "g-0",
                    title = "Opening Match Replay",
                    positionMs = 300_000L,
                    durationMs = 3_600_000L,
                    updatedAtEpochMs = 1_000L,
                )
                var catchup by mutableStateOf(listOf(game1))
                var screenState by mutableStateOf(
                    MainUiState(
                        isTvDevice = true,
                        continueWatching = listOf(cw1),
                    ),
                )
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides true,
                            LocalInputModeManager provides keyboardInputMode,
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                                ProvidePlatformBackHost {
                                    Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                        GameReplaysTab(
                                            catchup = catchup,
                                            state = screenState,
                                            viewModel = store,
                                            eventsReady = true,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                val game1Card = hasText("Finals Game 1") and isFocusable()
                val game2Card = hasText("Finals Game 2") and isFocusable()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(game1Card).fetchSemanticsNodes().isNotEmpty()
                }
                onNode(game1Card).requestFocus().assertIsFocused()
                val beforeNodeId = onNode(game1Card).fetchSemanticsNode().id

                // Refreshing catchup and continueWatching must update rows in place without flashing empty or dropping focus.
                runOnIdle {
                    catchup = listOf(game1, game2)
                    screenState = screenState.copy(
                        continueWatching = listOf(cw1.copy(positionMs = 600_000L)),
                    )
                }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(game2Card).fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                onNode(game1Card).assertIsDisplayed().assertIsFocused()
                assertEquals(
                    "GameReplaysTab must keep existing replay rows mounted across catchup/continueWatching refreshes",
                    beforeNodeId,
                    onNode(game1Card).fetchSemanticsNode().id,
                )
            }
        }

    @Test
    fun composeTemplateFormatterFormatsLocaleNumbersZeroPaddingAndPercentEscapes() {
        assertEquals("75%", ComposeTemplateFormatter.formatIfSimple("%1\$d%%", arrayOf(75), Locale.US))
        assertEquals("07:05", ComposeTemplateFormatter.formatIfSimple("%02d:%02d", arrayOf(7, 5), Locale.US))
        assertEquals("2.5 GB", ComposeTemplateFormatter.formatIfSimple("%1\$.1f GB", arrayOf(2.5), Locale.US))
        assertEquals("2,5 GB", ComposeTemplateFormatter.formatIfSimple("%1\$.1f GB", arrayOf(2.5), Locale.FRANCE))
    }
}
