package com.dialbird.app.ui.guide

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.shared.ui.generated.resources.common_now
import com.dialbird.shared.ui.generated.resources.common_tomorrow
import com.dialbird.shared.ui.generated.resources.guide_date_time
import com.dialbird.shared.ui.generated.resources.guide_column_channel
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TvGuidePagingAndFocusTest {

    private class NoOpPlaybackEngine : PlaybackEngine {
        private val listeners = CopyOnWriteArrayList<PlaybackEngineListener>()
        private val _slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        override val slots: StateFlow<Map<Int, PlayerSlotState>> = _slots.asStateFlow()

        override fun acquireSlot(slotId: Int): PlayerSlotHandle = object : PlayerSlotHandle {
            override suspend fun open(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) = Unit
            override fun play() = Unit
            override fun pause() = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun stop() = Unit
            override fun setVolume(volume: Float) = Unit
            override fun setPlaybackSpeed(speed: Float) = Unit
            override fun setAudioDelayMs(delayMs: Long) = Unit
            override fun setLoudnessMode(mode: BroadcastLoudnessMode) = Unit
            override fun selectTrack(type: TrackType, trackId: String?) = Unit
            override fun setVideoDecoderOverride(mode: VideoDecoderMode?) = Unit
            override fun snapshotDiagnostics(): StreamDiagnosticsSnapshot = StreamDiagnosticsSnapshot.EMPTY
        }

        override fun releaseSlot(slotId: Int) = Unit
        override fun supportsSoftwareVideoDecoder(): Boolean = false
        override fun recommendedMaxMultiViewSlots(): Int = 2
        override fun addListener(listener: PlaybackEngineListener) {
            listeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: PlaybackEngineListener) {
            listeners.remove(listener)
        }
    }

    private fun sampleProgram(
        title: String,
        startSec: Long,
        endSec: Long,
        tvgIdLower: String = "ch1.tv",
        sourceId: String = "src-guide",
    ) = EpgProgramEntity(
        sourceId = sourceId,
        tvgIdLower = tvgIdLower,
        startEpochSec = startSec,
        endEpochSec = endSec,
        title = title,
    )

    @Test
    fun resolveGuideRowProgramsPrefersCoveringLazySliceOverNonEmptySummaryInNormalAndReplaysModes() {
        val base = 1_760_000_000L
        val todayProg = sampleProgram("Today Headline", base, base + 3600L)
        val recentReplay = sampleProgram("Recent Replay", base - 7200L, base - 3600L)
        val yesterdayStart = base - 86_400L
        val yesterdayProg = sampleProgram("Yesterday Prime", yesterdayStart, yesterdayStart + 3600L)
        val tomorrowStart = base + 86_400L
        val tomorrowProg = sampleProgram("Tomorrow Briefing", tomorrowStart, tomorrowStart + 3600L)

        // P0-01 (Normal mode, Yesterday): non-empty summary EPG must NOT shadow covering lazy slice.
        val yesterdaySlice = LoadedGuideSlice(
            range = (yesterdayStart - 1800L)..(yesterdayStart + 12_600L),
            programs = listOf(yesterdayProg),
            revision = 1,
        )
        val resolvedYesterday = resolveGuideRowPrograms(
            lazySlice = yesterdaySlice,
            epgPrograms = listOf(todayProg),
            replayWindowPrograms = listOf(recentReplay),
            windowStartSec = yesterdayStart,
            windowEndSec = yesterdayStart + 10_800L,
            replaysOnly = false,
        )
        assertEquals(listOf("Yesterday Prime"), resolvedYesterday.map { it.title })

        // P0-01 (Normal mode, Tomorrow): non-empty summary EPG must NOT shadow covering lazy slice.
        val tomorrowSlice = LoadedGuideSlice(
            range = (tomorrowStart - 1800L)..(tomorrowStart + 12_600L),
            programs = listOf(tomorrowProg),
            revision = 2,
        )
        val resolvedTomorrow = resolveGuideRowPrograms(
            lazySlice = tomorrowSlice,
            epgPrograms = listOf(todayProg),
            replayWindowPrograms = emptyList(),
            windowStartSec = tomorrowStart,
            windowEndSec = tomorrowStart + 10_800L,
            replaysOnly = false,
        )
        assertEquals(listOf("Tomorrow Briefing"), resolvedTomorrow.map { it.title })

        // P0-01 (Replays-only mode, Yesterday): covering lazy slice must win even when replayWindow & summary are non-empty.
        val resolvedYesterdayReplay = resolveGuideRowPrograms(
            lazySlice = yesterdaySlice,
            epgPrograms = listOf(todayProg),
            replayWindowPrograms = listOf(recentReplay),
            windowStartSec = yesterdayStart,
            windowEndSec = yesterdayStart + 10_800L,
            replaysOnly = true,
        )
        assertEquals(listOf("Yesterday Prime"), resolvedYesterdayReplay.map { it.title })

        // Covered empty lazy slice is authoritative (does not leak unrelated summary programs).
        val emptyCoveringSlice = LoadedGuideSlice(
            range = (tomorrowStart - 1800L)..(tomorrowStart + 12_600L),
            programs = emptyList(),
            revision = 3,
        )
        assertTrue(
            resolveGuideRowPrograms(
                lazySlice = emptyCoveringSlice,
                epgPrograms = listOf(todayProg),
                replayWindowPrograms = listOf(recentReplay),
                windowStartSec = tomorrowStart,
                windowEndSec = tomorrowStart + 10_800L,
                replaysOnly = false,
            ).isEmpty(),
        )

        // Partial lazy slice merges fallback programs strictly outside the covered slice range.
        val partialSlice = LoadedGuideSlice(
            range = (base - 1800L)..(base + 3600L),
            programs = listOf(todayProg),
            revision = 4,
        )
        val laterToday = sampleProgram("Later Today", base + 3600L, base + 7200L)
        val partialMerged = resolveGuideRowPrograms(
            lazySlice = partialSlice,
            epgPrograms = listOf(todayProg, laterToday),
            replayWindowPrograms = null,
            windowStartSec = base,
            windowEndSec = base + 10_800L,
            replaysOnly = false,
        )
        assertEquals(listOf("Today Headline", "Later Today"), partialMerged.map { it.title })

        // No lazy slice yet falls back to a lossless merge of summary + replay-window EPG.
        val fallbackMerged = resolveGuideRowPrograms(
            lazySlice = null,
            epgPrograms = listOf(todayProg),
            replayWindowPrograms = listOf(recentReplay),
            windowStartSec = base - 7200L,
            windowEndSec = base + 3600L,
            replaysOnly = false,
        )
        assertEquals(listOf("Today Headline", "Recent Replay"), fallbackMerged.map { it.title })
    }

    @Test
    fun replayGridAppliesProviderChangesAndClockExpiryWithoutRescanningTheSchedule() = runComposeUiTest {
        val start = 1_760_000_000L
        val day = 86_400L
        val now = mutableStateOf(start + day + 1_800L)
        val channel = mutableStateOf(
            ChannelEntity(
                channelId = "ch-1", sourceId = "src-guide", streamRef = "local", title = "News",
                hasCatchup = true, catchupDays = 2,
            ),
        )
        val programs = listOf(
            sampleProgram("Later", start + 1_800L, start + 3_600L),
            sampleProgram("Past window", start - 900L, start),
            sampleProgram("Earlier", start, start + 1_800L),
            sampleProgram("Next window", start + 3_600L, start + 7_200L),
        )
        var reads = 0
        val schedule = object : AbstractList<EpgProgramEntity>() {
            override val size = programs.size
            override fun get(index: Int) = programs[index].also { reads++ }
        }
        setContent {
            val visible = rememberTimelinePrograms(
                schedule, start, start + 3_600L, channel.value,
                replaysOnly = true, allowCatchup = true, nowSec = now,
            )
            Text(visible.joinToString { it.title }.ifEmpty { "None" })
        }
        onNodeWithText("Earlier, Later").assertIsDisplayed()
        runOnIdle { channel.value = channel.value.copy(catchupDays = 1) }
        onNodeWithText("Earlier, Later").assertIsDisplayed() // inclusive replay deadline
        val readsBeforeTick = runOnIdle { reads }
        runOnIdle { now.value++ }
        onNodeWithText("Later").assertIsDisplayed()
        runOnIdle {
            assertEquals(readsBeforeTick, reads)
            channel.value = channel.value.copy(hasCatchup = false)
        }
        onNodeWithText("None").assertIsDisplayed()
        runOnIdle { channel.value = channel.value.copy(hasCatchup = true, catchupDays = 2) }
        onNodeWithText("Earlier, Later").assertIsDisplayed()
    }

    @Test
    fun tvGuideScreenPagesToYesterdayAndTomorrowWhenSummaryEpgIsNonEmpty() {
        val originalLocale = Locale.getDefault()
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "dialbird-guide-paging-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        var mainSet = false
        var tempDir: java.io.File? = null
        var db: DialbirdDatabase? = null
        var parentScope: CoroutineScope? = null
        var store: DialbirdStore? = null
        try {
            Locale.setDefault(Locale.ENGLISH)
            Dispatchers.setMain(mainDispatcher)
            mainSet = true
            val createdDir = Files.createTempDirectory("dialbird-guide-paging-").toFile().also { tempDir = it }
            val openedDb = DialbirdDatabase.buildJvmDatabase(createdDir.resolve("dialbird.db")).also { db = it }
            val activeScope = CoroutineScope(SupervisorJob() + mainDispatcher).also { parentScope = it }
            val utcZone = ZoneId.of("UTC")
            val nowSec = System.currentTimeMillis() / 1000L
            val slotFloor = GuideTimeGrid.localSlotFloorSec(nowSec, utcZone)
            val yesterdaySlot = slotFloor + GuideTimeGrid.dayJumpStep(slotFloor, utcZone, -1) * GuideTimeGrid.SLOT_SEC
            val tomorrowSlot = slotFloor + GuideTimeGrid.dayJumpStep(slotFloor, utcZone, 1) * GuideTimeGrid.SLOT_SEC
            val dayFiveSlot = slotFloor + GuideTimeGrid.dayJumpStep(slotFloor, utcZone, 5) * GuideTimeGrid.SLOT_SEC
            fun dayLabel(slotSec: Long) = LocaleFormatters.formatDayDate(slotSec * 1000L, utcZone, Locale.ENGLISH)

            val channel = ChannelEntity(
                channelId = "ch-1",
                sourceId = "src-guide",
                streamRef = "https://example.invalid/1.ts",
                tvgId = "ch1.tv",
                tvgIdLower = "ch1.tv",
                title = "Alpha News HD",
                visibility = "visible",
                hasCatchup = true,
                catchupDays = 3,
            )
            runBlocking {
                openedDb.playlistSourceDao().upsert(
                    PlaylistSourceEntity(
                        id = "src-guide",
                        name = "Guide IPTV",
                        sourceType = SourceType.M3U_PLAYLIST.name,
                        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
                        maxConnections = 2,
                        enabled = true,
                    ),
                )
                openedDb.channelDao().insertBatch(listOf(channel))
                openedDb.epgProgramDao().insertBatch(
                    listOf(
                        sampleProgram("Yesterday Prime Special", yesterdaySlot - 1800L, yesterdaySlot + 5400L),
                        sampleProgram("Today Headline News", slotFloor - 1800L, slotFloor + 5400L),
                        sampleProgram("Tomorrow Morning Briefing", tomorrowSlot - 1800L, tomorrowSlot + 5400L),
                        sampleProgram("Day Five Special", dayFiveSlot - 1800L, dayFiveSlot + 5400L),
                    ),
                )
            }
            val prefs = InMemoryPreferencesStore().apply {
                edit(commit = true) {
                    putBoolean("onboarding_completed", true)
                    putBoolean("sync_on_launch", false)
                    putBoolean("bg_sync_enabled", false)
                }
            }
            val noOpEspn = EspnFetcher { _, _, _, _, _ ->
                EspnFetchSnapshot(emptyMap(), emptyMap(), emptyList(), false, 0.0)
            }
            val createdStore = DialbirdStore(
                parentScope = activeScope,
                prefs = prefs,
                parental = ParentalControls(prefs),
                secretStore = InMemorySecretStore(),
                dbProvider = { openedDb },
                playbackEngine = NoOpPlaybackEngine(),
                storePlatform = object : StorePlatformHost {
                    override fun isTvDevice(): Boolean = false
                },
                espnFetcher = noOpEspn,
                mainImmediate = mainDispatcher,
            )
            store = createdStore
            createdStore.onForegroundStart()
            createdStore.selectSection(NavSection.TV_GUIDE)
            createdStore.setTvGuideGridMode(true)

            runBlocking {
                withTimeout(10_000) {
                    createdStore.uiState.first { st ->
                        st.hasLoadedCatalog &&
                            st.visibleChannels.any { it.channelId == "ch-1" } &&
                            st.epgByChannelId["ch-1"]?.isNotEmpty() == true
                    }
                }
            }

            val yesterdayLabel = runBlocking { getString(Res.string.common_yesterday) }
            val tomorrowLabel = runBlocking { getString(Res.string.common_tomorrow) }

            runComposeUiTest {
                setContent {
                    val st by createdStore.uiState.collectAsStateMultiplatform()
                    val bridge = remember { object : PlatformUiBridge {} }
                    val health = SourceGuideHealthEntry(sourceId = "src-guide", maxProgramEndEpochSec = dayFiveSlot + 5400L)
                    CompositionLocalProvider(
                        LocalIsTvDevice provides false,
                        LocalDialbirdPlatformUi provides bridge,
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                                TvGuideScreen(
                                    state = st.copy(guideHealthBySource = mapOf(health.sourceId to health)),
                                    viewModel = createdStore,
                                    activeTimeZone = TimeZone.getTimeZone("UTC"),
                                    isPhoneCompact = false,
                                )
                            }
                        }
                    }
                }

                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Today Headline News", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                onAllNodesWithText("Today Headline News", substring = true).onFirst().assertIsDisplayed()

                onNodeWithText(yesterdayLabel).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Yesterday Prime Special", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                onAllNodesWithText("Yesterday Prime Special", substring = true).onFirst().assertIsDisplayed()

                onNodeWithText(tomorrowLabel).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Tomorrow Morning Briefing", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                onAllNodesWithText("Tomorrow Morning Briefing", substring = true).onFirst().assertIsDisplayed()

                assertTrue(onAllNodesWithText(dayLabel(dayFiveSlot + 86_400L)).fetchSemanticsNodes().isEmpty())
                onNodeWithText(dayLabel(dayFiveSlot)).performClick()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("Day Five Special", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                onAllNodesWithText("Day Five Special", substring = true).onFirst().assertIsDisplayed()
            }
        } finally {
            runCatching { store?.onCleared() }
            runCatching {
                runBlocking {
                    withContext(NonCancellable) {
                        parentScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                    }
                }
            }
            runCatching { db?.close() }
            if (mainSet) {
                runCatching { Dispatchers.resetMain() }
            }
            runCatching { mainExecutor.shutdownNow() }
            runCatching { tempDir?.deleteRecursively() }
            Locale.setDefault(originalLocale)
        }
    }

    private val tvGuideChannels = listOf("Alpha News", "Bravo News").mapIndexed { index, title ->
        ChannelEntity(
            channelId = "ch-${index + 1}",
            sourceId = "src-ui",
            streamRef = "https://example.invalid/${index + 1}.ts",
            tvgId = "ch${index + 1}.tv",
            tvgIdLower = "ch${index + 1}.tv",
            title = title,
            visibility = "visible",
        )
    }

    private fun withTvGuide(
        gridMode: Boolean,
        programs: List<EpgProgramEntity>,
        block: ComposeUiTest.(DialbirdStore) -> Unit,
    ) = withTestDialbirdStore(
        channels = tvGuideChannels,
        isTvDevice = true,
        initialSection = NavSection.TV_GUIDE,
        startForeground = true,
        seedDb = { db -> if (programs.isNotEmpty()) db.epgProgramDao().insertBatch(programs) },
        configurePrefs = { prefs ->
            prefs.edit(commit = true) {
                putBoolean("sync_on_launch", false)
                putBoolean("bg_sync_enabled", false)
            }
        },
    ) { store, _ ->
        store.setTvGuideGridMode(gridMode)
        store.setAutoPreviewInGuide(false)
        runComposeUiTest {
            setContent {
                val st by store.uiState.collectAsStateMultiplatform()
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            TvGuideScreen(
                                state = st,
                                viewModel = store,
                                activeTimeZone = TimeZone.getTimeZone("UTC"),
                                isPhoneCompact = false,
                            )
                        }
                    }
                }
            }
            block(store)
        }
    }

    private fun guideCell(program: String): SemanticsMatcher =
        hasContentDescription(program, substring = true) and isFocusable()

    private fun ComposeUiTest.awaitNode(matcher: SemanticsMatcher) =
        waitUntil(timeoutMillis = 5_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun movingDownRightAfterPagingTheTvGuideKeepsFocusOnTheNewRow() {
        val slotFloor = GuideTimeGrid.localSlotFloorSec(System.currentTimeMillis() / 1000L, ZoneId.of("UTC"))
        val programs = listOf("Alpha Marathon", "Bravo Marathon").mapIndexed { index, title ->
            sampleProgram(title, slotFloor - 3_600L, slotFloor + 36_000L, tvgIdLower = "ch${index + 1}.tv", sourceId = "src-ui")
        }
        withTvGuide(gridMode = true, programs = programs) {
            awaitNode(guideCell("Alpha Marathon"))
            awaitNode(guideCell("Bravo Marathon"))
            onNode(guideCell("Alpha Marathon")).requestFocus()
            waitForIdle()

            // Hold the clock so Down arrives while the paged row is still waiting to restore focus.
            // pressKey would hold each key for 50 ms, which is longer than that wait.
            mainClock.autoAdvance = false
            try {
                onNode(isFocused()).performKeyInput { keyDown(Key.MediaFastForward) }
                mainClock.advanceTimeByFrame()
                onNode(isFocused()).performKeyInput {
                    keyDown(Key.DirectionDown)
                    keyUp(Key.DirectionDown)
                    keyUp(Key.MediaFastForward)
                }
            } finally {
                mainClock.autoAdvance = true
            }
            mainClock.advanceTimeBy(1_500L)
            waitForIdle()
            onNode(isFocused()).assertContentDescriptionContains("Bravo Marathon", substring = true)
        }
    }

    @Test
    fun pagingTheTvGuideMovesFocusWithinTheRowWhenTheFocusedProgrammeLeaves() {
        val slotFloor = GuideTimeGrid.localSlotFloorSec(System.currentTimeMillis() / 1000L, ZoneId.of("UTC"))
        val programs = (0 until 10).map { hour ->
            sampleProgram("Alpha Hour $hour", slotFloor + hour * 3_600L, slotFloor + (hour + 1) * 3_600L, sourceId = "src-ui")
        }
        withTvGuide(gridMode = true, programs = programs) {
            awaitNode(guideCell("Alpha Hour 0"))
            onNode(guideCell("Alpha Hour 0")).requestFocus()
            waitForIdle()
            onNode(isFocused()).performKeyInput { pressKey(Key.MediaFastForward) }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(guideCell("Alpha Hour 0")).fetchSemanticsNodes().isEmpty() &&
                    onAllNodes(guideCell("Alpha Hour") and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test
    fun theTvGuideHeaderNamesTheDayAfterAJumpAndReturnsToTheColumnTitleNow() {
        val utc = ZoneId.of("UTC")
        val slotFloor = GuideTimeGrid.localSlotFloorSec(System.currentTimeMillis() / 1000L, utc)
        val tomorrow = slotFloor + 86_400L
        withTvGuide(
            gridMode = true,
            programs = listOf(
                sampleProgram("Alpha Today", slotFloor, slotFloor + 3_600L, sourceId = "src-ui"),
                sampleProgram("Alpha Tomorrow", tomorrow, tomorrow + 3_600L, sourceId = "src-ui"),
            ),
        ) {
            val columnTitle = runBlocking { getString(Res.string.guide_column_channel) }
            val pickerLabel = runBlocking { getString(Res.string.guide_date_time) }
            val tomorrowLabel = runBlocking { getString(Res.string.common_tomorrow) }
            val nowLabel = runBlocking { getString(Res.string.common_now) }
            val day = LocaleFormatters.formatDayDate(tomorrow * 1000L, utc, Locale.ENGLISH)
            awaitNode(guideCell("Alpha Today"))
            onNodeWithText(columnTitle).assertExists()

            onNode(hasText(pickerLabel) and isFocusable()).performClick()
            awaitNode(isDialog())
            onNode(hasText(tomorrowLabel) and isFocusable()).performClick()
            awaitNode(guideCell("Alpha Tomorrow"))
            waitForIdle()
            onAllNodes(isDialog()).assertCountEquals(0)
            onNodeWithText(day).assertExists()
            onNodeWithText(columnTitle).assertDoesNotExist()

            onAllNodes(hasText(nowLabel) and isFocusable()).onFirst().performClick()
            awaitNode(guideCell("Alpha Today"))
            onNodeWithText(columnTitle).assertExists()
            onNodeWithText(day).assertDoesNotExist()
        }
    }

    @Test
    fun switchingToTheTimelineAfterClosingChannelOptionsKeepsFocusOnTheViewButton() =
        withTvGuide(gridMode = false, programs = emptyList()) { store ->
            val optionsLabel = runBlocking { getString(Res.string.guide_channel_options) }
            val closeLabel = runBlocking { getString(Res.string.common_close) }
            val timelineLabel = runBlocking { getString(Res.string.guide_timeline_view) }
            val listLabel = runBlocking { getString(Res.string.guide_list_view) }
            val row = hasText("Alpha News") and isFocusable() and
                SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)
            awaitNode(row)
            onNode(row).requestFocus()
            waitForIdle()
            val openOptions = onNode(row).fetchSemanticsNode().config[SemanticsActions.CustomActions]
                .first { it.label == optionsLabel }
            runOnIdle { openOptions.action() }
            waitForIdle()

            val close = onNode(hasText(closeLabel) and isFocusable() and hasAnyAncestor(isDialog()))
            close.requestFocus()
            waitForIdle()
            close.performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) { onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
            mainClock.advanceTimeBy(500L)
            waitForIdle()

            val timelinePill = onNode(hasText(timelineLabel) and isFocusable())
            timelinePill.requestFocus()
            waitForIdle()
            timelinePill.performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 5_000) { store.uiState.value.tvGuideGridMode }
            awaitNode(hasText(listLabel) and isFocusable())
            mainClock.advanceTimeBy(1_500L)
            waitForIdle()
            onNode(hasText(listLabel) and isFocusable()).assertIsFocused()
        }

    @Test
    fun guideWindowSliceCacheInvalidatesSnapshotFlowOnEmptyAndRepeatedFetches() = runBlocking {
        val cache = GuideWindowSliceCache(maxEntries = 2)
        val slot = cache.slot("ch-empty")

        // Initial empty fetch covering 1000..4600
        val firstSlice = Snapshot.withMutableSnapshot {
            cache.putFetched("ch-empty", 1_000L..4_600L, emptyList())
        }
        assertEquals(1, firstSlice.revision)
        assertTrue(cache.isCovered("ch-empty", 1_000L, 4_600L))
        assertFalse(cache.isCovered("ch-empty", 4_600L, 8_200L))

        // P1-9: Page to next window 4600..8200 where Room ALSO returns emptyList().
        // Waiting snapshotFlow must wake immediately instead of hanging on unchanged list equality.
        val subscribed = CompletableDeferred<Unit>()
        val waiter = async(Dispatchers.Default) {
            withTimeout(1_000L) {
                snapshotFlow {
                    val slice = slot.value
                    slice != null && slice.covers(4_600L, 8_200L)
                }.first { covered ->
                    if (!covered) subscribed.complete(Unit)
                    covered
                }
            }
        }
        withTimeout(1_000L) { subscribed.await() }
        val secondSlice = Snapshot.withMutableSnapshot {
            cache.putFetched("ch-empty", 2_800L..10_000L, emptyList())
        }
        assertTrue("snapshotFlow must wake immediately on empty-list range update", waiter.await())
        assertEquals(2, secondSlice.revision)

        // Even an identical range + empty list produces a strictly newer revision and snapshot inequality.
        val thirdSlice = Snapshot.withMutableSnapshot {
            cache.putFetched("ch-empty", 2_800L..10_000L, emptyList())
        }
        assertEquals(3, thirdSlice.revision)
        assertNotEquals(secondSlice, thirdSlice)

        // LRU eviction clears eldest entry beyond maxEntries (2).
        cache.putFetched("ch-2", 0L..3_600L, emptyList())
        cache.putFetched("ch-3", 0L..3_600L, emptyList())
        assertFalse(cache.isCovered("ch-empty", 4_600L, 8_200L))
        assertNull(slot.value)
        assertTrue(cache.isCovered("ch-2", 0L, 3_600L))
        assertTrue(cache.isCovered("ch-3", 0L, 3_600L))
    }

    @Test
    fun activeGuideObserversSeeTheNextPageAfterEvictionAndFastScrolling() {
        val cache = GuideWindowSliceCache(maxEntries = 2)
        val focus = cache.slot("target")
        val status = cache.loadStatusSlot("target")
        assertNull(focus.value)
        assertEquals(GuideSliceLoadStatus.IDLE, status.value)
        assertEquals(0, cache.slotCountForTesting())
        assertEquals(0, cache.statusCountForTesting())
        cache.putFetched("target", 0L..200L, emptyList())
        assertTrue(focus.value!!.covers(0L, 200L))
        cache.markPending(setOf("target"), 200L, 400L, true)
        repeat(100) {
            cache.putFetched("other-$it", 0L..200L, emptyList())
            cache.loadStatusSlot("other-$it").value
        }
        assertNull(focus.value)
        assertTrue(status.value.isPendingFor(200L, 400L))
        val page = cache.putFetched("target", 200L..400L, emptyList())
        cache.markPending(setOf("target"), 200L, 400L, false)
        assertEquals(page, focus.value)
        assertEquals(GuideSliceLoadStatus.IDLE, status.value)
    }

    @Test
    fun guideWindowSliceCacheBoundsNullSlotsDuringFastScroll() {
        val cache = GuideWindowSliceCache(maxEntries = 4)
        cache.putFetched("live-1", 0L..3_600L, emptyList())
        cache.putFetched("live-2", 0L..3_600L, emptyList())

        for (i in 0 until 500) {
            cache.slot("fast-scroll-$i")
        }

        assertTrue(
            "Expected slots map to remain bounded at <= 8 entries, got ${cache.slotCountForTesting()}",
            cache.slotCountForTesting() <= 8,
        )
        assertTrue(cache.isCovered("live-1", 0L, 3_600L))
        assertTrue(cache.isCovered("live-2", 0L, 3_600L))
        assertNotNull(cache.slot("live-1").value)
        assertNotNull(cache.slot("live-2").value)
    }

    @Test
    fun computeVerticalStepTargetAccumulatesRapidStepsAndEscapesAtBoundaries() {
        // Rapid Down presses while row 0 still has focus accumulate relative to pendingRowFocusIdx.
        val firstDown = computeVerticalStepTarget(pendingRowFocusIdx = null, currentRowIdx = 0, deltaRow = 1, channelCount = 5)
        assertEquals(1, firstDown)
        val secondDown = computeVerticalStepTarget(pendingRowFocusIdx = firstDown, currentRowIdx = 0, deltaRow = 1, channelCount = 5)
        assertEquals(2, secondDown)
        val thirdDown = computeVerticalStepTarget(pendingRowFocusIdx = secondDown, currentRowIdx = 0, deltaRow = 1, channelCount = 5)
        assertEquals(3, thirdDown)

        // Rapid reversal while jump is pending steps back relative to pendingRowFocusIdx.
        assertEquals(2, computeVerticalStepTarget(pendingRowFocusIdx = thirdDown, currentRowIdx = 0, deltaRow = -1, channelCount = 5))

        // Stepping past top (0) or bottom (lastIndex) returns null so focus can escape the grid.
        assertNull(computeVerticalStepTarget(pendingRowFocusIdx = null, currentRowIdx = 0, deltaRow = -1, channelCount = 5))
        assertNull(computeVerticalStepTarget(pendingRowFocusIdx = 4, currentRowIdx = 2, deltaRow = 1, channelCount = 5))
        assertNull(computeVerticalStepTarget(pendingRowFocusIdx = null, currentRowIdx = 0, deltaRow = 1, channelCount = 0))
    }

    @Test
    fun mapGuidePreviewSlotVisualStateIgnoresPlaybackTicksAndReactsToVisualTransitions() {
        val baseSlot = PlayerSlotState(
            slotId = 0,
            channelId = "ch-1",
            status = SlotPlaybackStatus.READY,
            firstFrameRendered = true,
            videoFps = 30,
            isPlaying = true,
        )
        val tickSlot = baseSlot.copy(videoFps = 60, audioGainPercent = 120)
        assertEquals(
            mapGuidePreviewSlotVisualState(baseSlot),
            mapGuidePreviewSlotVisualState(tickSlot),
        )

        val unrendered = baseSlot.copy(firstFrameRendered = false)
        assertEquals(
            GuidePreviewSlotVisualState(
                hasSlot = true,
                slotChannelId = "ch-1",
                status = SlotPlaybackStatus.READY,
                firstFrameRendered = false,
                renderedChannelId = null,
            ),
            mapGuidePreviewSlotVisualState(unrendered),
        )

        val errored = baseSlot.copy(status = SlotPlaybackStatus.ERROR)
        assertEquals(
            GuidePreviewSlotVisualState(
                hasSlot = true,
                slotChannelId = "ch-1",
                status = SlotPlaybackStatus.ERROR,
                firstFrameRendered = true,
                renderedChannelId = null,
            ),
            mapGuidePreviewSlotVisualState(errored),
        )

        assertEquals(GuidePreviewSlotVisualState(hasSlot = false, renderedChannelId = null), mapGuidePreviewSlotVisualState(null))
    }

    @Test
    fun programDetailDialogGatesRecordFollowAndReminderActionsWhenMutationRestricted() = runComposeUiTest {
        val nowSec = 1_760_000_000L
        val channel = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-1",
            streamRef = "https://example.invalid/1.ts",
            title = "Kids Science HD",
        )
        val futureProgram = sampleProgram(
            title = "Space Exploration Tonight",
            startSec = nowSec + 3600L,
            endSec = nowSec + 7200L,
        )
        val reminder = ReminderEntity(
            reminderId = "rem-1",
            title = futureProgram.title,
            channelId = channel.channelId,
            triggerEpochSec = futureProgram.startEpochSec,
        )
        val scheduleRecLabel = runBlocking { getString(Res.string.guide_schedule_recording) }
        val followLabel = runBlocking { getString(Res.string.guide_follow_programme) }
        val cancelReminderLabel = runBlocking { getString(Res.string.guide_cancel_reminder) }
        val tuneLabel = runBlocking { getString(Res.string.guide_tune_channel) }

        // Restricted Kids / parental profile: Record, Follow, and Reminder actions must NOT be exposed.
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProgramDetailDialog(
                        channel = channel,
                        program = futureProgram,
                        nowSec = nowSec,
                        activeTimeZone = TimeZone.getTimeZone("UTC"),
                        use24Hour = true,
                        reminders = listOf(reminder),
                        canRecord = false,
                        canFollowProgramme = false,
                        canManageReminders = false,
                        onRecord = {},
                        onWatchLive = {},
                        onPlayCatchup = {},
                        onToggleReminder = {},
                        onOpenChannelOptions = {},
                        onDismiss = {},
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithText(tuneLabel).assertIsDisplayed()
        assertTrue(onAllNodesWithText(scheduleRecLabel).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText(followLabel).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithText(cancelReminderLabel).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun programDetailDialogShowsMutationActionsWhenUnrestricted() = runComposeUiTest {
        val nowSec = 1_760_000_000L
        val channel = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-1",
            streamRef = "https://example.invalid/1.ts",
            title = "Prime News HD",
        )
        val futureProgram = sampleProgram(
            title = "Evening Report",
            startSec = nowSec + 3600L,
            endSec = nowSec + 7200L,
        )
        val scheduleRecLabel = runBlocking { getString(Res.string.guide_schedule_recording) }
        val followLabel = runBlocking { getString(Res.string.guide_follow_programme) }
        val setReminderLabel = runBlocking { getString(Res.string.guide_set_reminder) }

        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProgramDetailDialog(
                        channel = channel,
                        program = futureProgram,
                        nowSec = nowSec,
                        activeTimeZone = TimeZone.getTimeZone("UTC"),
                        use24Hour = true,
                        reminders = emptyList(),
                        canRecord = true,
                        canFollowProgramme = true,
                        canManageReminders = true,
                        onRecord = {},
                        onWatchLive = {},
                        onPlayCatchup = {},
                        onToggleReminder = {},
                        onOpenChannelOptions = {},
                        onDismiss = {},
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithText(scheduleRecLabel).assertIsDisplayed()
        onNodeWithText(followLabel).assertIsDisplayed()
        onNodeWithText(setReminderLabel).assertIsDisplayed()
    }

    @Test
    fun canOpenGuideLibraryHitAllowsUnrelatedStateUpdatesAndBlocksSecurityChanges() {
        val source = PlaylistSourceEntity(
            id = "src-vod",
            name = "VOD IPTV",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val snapshot = MainUiState(
            enabledModules = EnabledAppModules(plex = true, jellyfin = true, iptvVod = true),
            iptvVodEnabled = true,
            sources = listOf(source),
            plex = PlexUiState(isConfigured = true, sessionRevision = 2, accountScope = "acct-1", activeHomeUserUuid = "home-1"),
            jellyfin = JellyfinUiState(enabled = true, isConfigured = true, sessionRevision = 3, userId = "jf-user-1"),
            iptvVod = IptvVodUiState(selectedSourceId = "src-vod"),
        )
        val plexHit = GuideLibraryHit("plex:101", "Dune", "Plex") {}
        val jfHit = GuideLibraryHit("jf:202", "Arrival", "Jellyfin") {}
        val iptvHit = GuideLibraryHit("iptv:src-vod:MOVIE:303", "Heat", "IPTV") {}

        // Unrelated updates (loading spinners, latency probes, source sync timestamps) MUST NOT drop clicks.
        val benignUpdate = snapshot.copy(
            sources = listOf(source.copy(lastSyncEpochSec = 999_999L, lastSyncError = "transient")),
            plex = snapshot.plex.copy(isLoadingHome = true, activeRouteLatencyMs = 42L),
            jellyfin = snapshot.jellyfin.copy(isLoadingItems = true, browseNextStartIndex = 120),
            iptvVod = snapshot.iptvVod.copy(isLoadingItems = true, currentPage = 2),
        )
        assertTrue(canOpenGuideLibraryHit(snapshot, benignUpdate, plexHit))
        assertTrue(canOpenGuideLibraryHit(snapshot, benignUpdate, jfHit))
        assertTrue(canOpenGuideLibraryHit(snapshot, benignUpdate, iptvHit))
        assertFalse(canOpenGuideLibraryHit(snapshot, snapshot.copy(plex = snapshot.plex.copy(serverMachineId = "other")), plexHit))
        assertFalse(canOpenGuideLibraryHit(snapshot, snapshot.copy(jellyfin = snapshot.jellyfin.copy(serverId = "other")), jfHit))
        assertFalse(canOpenGuideLibraryHit(snapshot, snapshot.copy(jellyfin = snapshot.jellyfin.copy(serverUrl = "https://other.invalid")), jfHit))
        assertFalse(canOpenGuideLibraryHit(snapshot, snapshot.copy(catalogRevision = 11L), iptvHit))

        // Security / access changes MUST fail closed.
        assertFalse(canOpenGuideLibraryHit(snapshot, snapshot.copy(plex = snapshot.plex.copy(homeSessionLocked = true)), plexHit))
        assertFalse(canOpenGuideLibraryHit(snapshot, snapshot.copy(plex = snapshot.plex.copy(sessionRevision = 3)), plexHit))
        assertFalse(canOpenGuideLibraryHit(snapshot, snapshot.copy(jellyfin = snapshot.jellyfin.copy(userId = "jf-user-2")), jfHit))
        assertFalse(canOpenGuideLibraryHit(snapshot, snapshot.copy(sources = listOf(source.copy(enabled = false))), iptvHit))
        assertFalse(
            canOpenGuideLibraryHit(
                snapshot,
                snapshot.copy(activeProfile = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true)),
                plexHit,
            ),
        )
        assertFalse(
            canOpenGuideLibraryHit(
                snapshot,
                snapshot.copy(parent = ParentRules(enabled = true, lockReplays = true)),
                jfHit,
            ),
        )
        assertFalse(
            canOpenGuideLibraryHit(
                snapshot,
                snapshot.copy(enabledModules = snapshot.enabledModules.copy(plex = false)),
                plexHit,
            ),
        )
    }

    @Test
    fun isDayJumpSelectedMatchesLocalDateAcrossExtendedPagingAndDstTransitions() {
        val nyZone = ZoneId.of("America/New_York")
        // Spring-forward day in New York (2026-03-08 has 23 hours): Anchor at 20:00 local.
        val todayFloor = ZonedDateTime.of(2026, 3, 8, 20, 0, 0, 0, nyZone).toEpochSecond()

        // "Now" highlights only at step 0, not when paged +2h within today.
        assertTrue(GuideTimeGrid.isDayJumpSelected(0, 0, todayFloor, todayFloor, nyZone))
        assertFalse(GuideTimeGrid.isDayJumpSelected(0, 4, todayFloor, todayFloor + 4 * 1800L, nyZone))

        // Yesterday jump lands on 2026-03-07 20:00; paging back 12 hours (-24 steps, well beyond old ±12 cutoff)
        // stays on 2026-03-07 08:00 and must STILL highlight Yesterday!
        val yesterdayJump = GuideTimeGrid.dayJumpStep(todayFloor, nyZone, -1)
        val yesterdayMorningStep = yesterdayJump - 24
        val yesterdayMorningSec = todayFloor + yesterdayMorningStep * GuideTimeGrid.SLOT_SEC
        assertTrue(GuideTimeGrid.isDayJumpSelected(-1, yesterdayMorningStep, todayFloor, yesterdayMorningSec, nyZone))
        assertFalse(GuideTimeGrid.isDayJumpSelected(-2, yesterdayMorningStep, todayFloor, yesterdayMorningSec, nyZone))

        // Stepping across midnight into 2026-03-06 23:30 shifts the highlight cleanly from Yesterday to -2d.
        val twoDaysAgoLateSec = ZonedDateTime.of(2026, 3, 6, 23, 30, 0, 0, nyZone).toEpochSecond()
        val twoDaysAgoStep = ((twoDaysAgoLateSec - todayFloor) / GuideTimeGrid.SLOT_SEC).toInt()
        assertFalse(GuideTimeGrid.isDayJumpSelected(-1, twoDaysAgoStep, todayFloor, twoDaysAgoLateSec, nyZone))
        assertTrue(GuideTimeGrid.isDayJumpSelected(-2, twoDaysAgoStep, todayFloor, twoDaysAgoLateSec, nyZone))

        // Tomorrow jump (2026-03-09) paged -18h to 02:00 local stays highlighted as Tomorrow.
        val tomorrowEarlySec = ZonedDateTime.of(2026, 3, 9, 2, 0, 0, 0, nyZone).toEpochSecond()
        val tomorrowEarlyStep = ((tomorrowEarlySec - todayFloor) / GuideTimeGrid.SLOT_SEC).toInt()
        assertTrue(GuideTimeGrid.isDayJumpSelected(1, tomorrowEarlyStep, todayFloor, tomorrowEarlySec, nyZone))

        // Half-hour / 45-minute offset zone (Asia/Kathmandu +05:45) matches local calendar dates accurately.
        val kathmandu = ZoneId.of("Asia/Kathmandu")
        val ktmNow = ZonedDateTime.of(2026, 6, 15, 0, 30, 0, 0, kathmandu).toEpochSecond()
        val ktmYesterdayEnd = ZonedDateTime.of(2026, 6, 14, 23, 30, 0, 0, kathmandu).toEpochSecond()
        assertTrue(GuideTimeGrid.isDayJumpSelected(-1, -2, ktmNow, ktmYesterdayEnd, kathmandu))
    }

    @Test
    fun mergeChannelEpgProgramsAndProjectionMergeWithoutOverwritingAndDeduplicateChannels() {
        val nowSec = 1_760_000_000L
        val chCatchup = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-1",
            streamRef = "https://example.invalid/1.ts",
            title = "Sports Catchup HD",
            bucket = "Sports",
            hasCatchup = true,
            catchupDays = 3,
        )
        val chLiveOnly = ChannelEntity(
            channelId = "ch-2",
            sourceId = "src-1",
            streamRef = "https://example.invalid/2.ts",
            title = "News Live Only",
            bucket = "News",
            hasCatchup = false,
        )
        val chOffline = ChannelEntity(
            channelId = "ch-3",
            sourceId = "src-1",
            streamRef = "https://example.invalid/3.ts",
            title = "Offline Sports",
            bucket = "Sports",
            hasCatchup = true,
            catchupDays = 3,
        )

        val epgRecent = sampleProgram("Recent Summary Replay", nowSec - 3600L, nowSec - 1800L)
        val epgDup = sampleProgram("Recent Summary Replay (Dup)", nowSec - 3600L, nowSec - 1800L)
        val olderReplay = sampleProgram("Yesterday Replay", nowSec - 86_400L, nowSec - 82_800L)

        // P2-1: Merging epgByChannelId + replayWindowProgramsByChannelId must preserve BOTH entries (no putAll overwrite!).
        val merged = mergeChannelEpgPrograms(
            epgByChannelId = mapOf("ch-1" to listOf(epgRecent)),
            replayWindowProgramsByChannelId = mapOf("ch-1" to listOf(epgDup, olderReplay)),
        )
        assertEquals(
            listOf("Recent Summary Replay", "Yesterday Replay"),
            merged["ch-1"]?.map { it.title },
        )

        // Projection deduplicates duplicate channelIds, filters unhealthy feeds, and merges catch-up programs.
        val base = computeGuideBaseChannelProjection(
            allChannels = listOf(chCatchup, chCatchup, chLiveOnly, chOffline),
            selectedBucket = null,
            unhealthyChannelIds = setOf("ch-3"),
            showUnhealthyFeeds = false,
            favoriteChannelIds = setOf("ch-1", "ch-3"),
            showFavoritesOnly = false,
        )
        assertEquals(listOf("ch-1", "ch-2"), base.displayedChannels.map { it.channelId })
        assertEquals(mapOf("ch-1" to 0, "ch-2" to 1), base.rowIndexById)
        val projection = applyGuideReplayFilter(
            base = base,
            showReplaysOnly = true,
            epgByChannelId = mapOf("ch-1" to listOf(epgRecent)),
            replayWindowProgramsByChannelId = mapOf("ch-1" to listOf(olderReplay)),
            nowEpochSec = nowSec,
        )
        assertEquals(1, projection.offlineCount)
        assertEquals(listOf("ch-1"), projection.favoriteChannels.map { it.channelId })
        assertEquals(listOf("ch-1"), projection.displayedChannels.map { it.channelId })
        assertEquals(mapOf("ch-1" to 0), projection.rowIndexById)
        // Filtering moves rows, and an unfiltered guide reuses the positions it was given.
        val sports = listOf(chLiveOnly, chCatchup, chOffline)
        val positions = mapOf("ch-2" to 0, "ch-1" to 1, "ch-3" to 2)
        fun rows(bucket: String?) = computeGuideBaseChannelProjection(sports, bucket, emptySet(), true, emptySet(), false, positions).rowIndexById
        assertEquals(mapOf("ch-1" to 0, "ch-3" to 1), rows("Sports"))
        assertTrue(rows(null) === positions)
        assertEquals(
            listOf("Yesterday Replay", "Recent Summary Replay"),
            projection.replayFilterResult?.programsByChannelId?.get("ch-1")?.map { it.title },
        )
    }
}
