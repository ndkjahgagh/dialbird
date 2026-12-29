package com.dialbird.app.ui.recording

import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.TrackType
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.NoopSavedRecordingPlayer
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.SavedRecordingPlaybackState
import com.dialbird.app.ui.SavedRecordingTracks
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class DvrInteractionRegressionTest {
    @Before
    fun setUpKeys() = resetJvmKeyRepeatState()

    @After
    fun tearDownKeys() = resetJvmKeyRepeatState()
    private val item = Recording(
        id = "first", channelId = "alpha", sourceId = "src", channelTitle = "Alpha One",
        groupKey = "g", feedKey = "feed", title = "Local recording",
        startMs = 0L, endMs = 120_000L, status = Recording.COMPLETE,
    )

    @Composable
    private fun Fixture(tv: Boolean = true, scale: Float = 1f, content: @Composable () -> Unit) {
        val input = remember(tv) {
            object : InputModeManager {
                override val inputMode = if (tv) InputMode.Keyboard else InputMode.Touch
                override fun requestInputMode(inputMode: InputMode) = true
            }
        }
        ProvideAppResourceLocale(Locale.ENGLISH) {
            CompositionLocalProvider(LocalIsTvDevice provides tv, LocalInputModeManager provides input) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = scale)) { content() }
                }
            }
        }
    }

    @Test
    fun restoringTwoTrashRowsReturnsFocusToRemainingActionThenClose() = runDesktopComposeUiTest(width = 800, height = 620) {
        var rows by mutableStateOf(listOf(item, item.copy(id = "second", title = "Next recording")))
        val restored = mutableListOf<String>()
        setContent {
            Fixture {
                RecordingTrashDialog(
                    trashed = rows, zone = TimeZone.getTimeZone("UTC"), use24HourTime = true, isTv = true,
                    onRestore = { entry ->
                        restored += entry.id
                        rows = rows.filterNot { it.id == entry.id }
                    },
                    onDismiss = { error("Restoring must not close the dialog") },
                )
            }
        }
        onAllNodesWithText("Restore")[0].requestFocus().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Next recording").assertIsDisplayed()
        onNodeWithText("Restore").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText("Trash is empty.").assertIsDisplayed()
        onNodeWithText("Close").assertIsFocused()
        assertEquals(listOf("first", "second"), restored)
    }

    @Test
    fun tvTrackPickerStartsOnActiveAudioAndCaptionOff() = runDesktopComposeUiTest(width = 960, height = 540) {
        val english = MediaTrackOption(0, 0, "English audio", "en", false, 1)
        val french = MediaTrackOption(0, 1, "French audio", "fr", true, 1)
        val subtitles = MediaTrackOption(1, 0, "English subtitles", "en", false, 3)
        val choices = mutableListOf<Pair<TrackType, String?>>()
        val player = object : PlatformSavedRecordingPlayer by NoopSavedRecordingPlayer() {
            override val tracks = MutableStateFlow(SavedRecordingTracks(listOf(english, french), listOf(subtitles)))
            override fun selectTrack(type: TrackType, option: MediaTrackOption?) {
                choices.add(type to option?.trackId)
            }
        }
        val events = Channel<Unit>(Channel.CONFLATED)
        var menu by mutableStateOf<TrackType?>(null)
        var speed by mutableStateOf(false)
        try {
            setContent {
                Fixture {
                    SavedPlayerTopBar(
                        item = item, player = player, onEnterPip = null, trackMenu = menu,
                        onTrackMenuChange = { menu = it }, isTvDevice = true, commercialJumpSec = 30,
                        playbackSpeed = 1.25f, showSpeedPicker = speed, speedToggleFocus = remember { FocusRequester() },
                        tvSafeX = 0.dp, tvSafeY = 0.dp, osdKeepAlive = events,
                        onFocusChanged = {}, onClose = {}, onStartOver = {}, onAdJump = {},
                        onToggleSpeedPicker = { speed = !speed }, onSelectSpeed = { speed = false },
                    )
                }
            }
            onNodeWithText("Audio").requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("French audio").assertIsSelected().assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Captions").requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("Off / Disable Captions").assertIsSelected().assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            assertEquals(listOf(TrackType.AUDIO to french.trackId, TrackType.TEXT to null), choices)
            onNodeWithText(formatSpeedLabel(1.25f)).requestFocus().performKeyInput { pressKey(Key.Enter) }
            onNode(hasText(formatSpeedLabel(1.25f)) and isFocused()).assertIsSelected()
            onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
            runOnIdle { assertFalse(speed) }
        } finally {
            events.close()
        }
    }

    @Test
    fun largeTextRecurringRuleFitsPhone() = recurring(width = 320, height = 480, tv = false)

    @Test
    fun largeTextRecurringRuleFitsShortTv() = recurring(width = 640, height = 300, tv = true)

    private fun recurring(width: Int, height: Int, tv: Boolean) = runDesktopComposeUiTest(width = width, height = height) {
        var dismissed = false
        val saved = mutableListOf<Pair<String, List<String>>>()
        val channel = ChannelEntity(
            channelId = "alpha", sourceId = "src", streamRef = "https://example.invalid/alpha.ts",
            title = "Alpha One", visibility = "visible",
        )
        setContent {
            Fixture(tv = tv, scale = 2f) {
                AddAutoDvrRuleDialog(
                    channels = listOf(channel), defaultPrePad = 2, defaultPostPad = 30,
                    use24HourTime = true, locale = Locale.ENGLISH,
                    onSaveRecurring = { _, id, rules, _, _, _, _ -> saved += id to rules },
                    onSave = { _, _, _, _, _, _ -> error("Unexpected non-repeating rule") },
                    onDismiss = { dismissed = true },
                )
            }
        }
        fun press(label: String) {
            val button = onNodeWithText(label).performScrollTo().assertIsDisplayed()
            val node = button.fetchSemanticsNode()
            assertTrue("$label clipped vertically", node.boundsInWindow.height >= 44f)
            assertEquals(node.size.width.toFloat(), node.boundsInWindow.width, 1f)
            if (tv) button.requestFocus().performKeyInput { pressKey(Key.Enter) } else button.performClick()
        }
        press("Repeating time")
        press("Save Rule")
        onNodeWithText("Choose a channel to record.").assertIsDisplayed()
        assertFalse(dismissed)
        assertTrue(saved.isEmpty())
        press("Choose a channel")
        val channelAction = onNodeWithText("Alpha One")
        if (tv) {
            // TV fields expose their text before OK enters edit mode, with no SetText action yet.
            onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText))
                .assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
            channelAction.assertIsFocused()
        } else {
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Alpha One"))
        }
        val row = channelAction.assertIsDisplayed().fetchSemanticsNode()
        assertEquals(row.size.height.toFloat(), row.boundsInWindow.height, 1f)
        if (tv) channelAction.performKeyInput { pressKey(Key.Enter) } else channelAction.performClick()
        press("Monday")
        press("Save Rule")
        runOnIdle {
            assertTrue(dismissed)
            assertEquals(listOf("alpha" to listOf("WEEKLY:1")), saved)
        }
    }

    @Test
    fun releasedScrubberTracksDelayedAcknowledgementAndRecoversFromRefusal() =
        runDesktopComposeUiTest(width = 800, height = 480) {
            val playback = MutableStateFlow(
                SavedRecordingPlaybackState(
                    isPlaying = false, playWhenReady = false,
                    durationMs = 120_000L, partDurationsMs = listOf(120_000L),
                ),
            )
            val player = object : PlatformSavedRecordingPlayer by NoopSavedRecordingPlayer() {
                override val state = playback
            }
            val timeline = MultipartTimeline(1).apply { updatePartDuration(0, 120_000L) }
            val events = Channel<Unit>(Channel.CONFLATED)
            val seeks = mutableListOf<Long>()
            var accept = true
            try {
                setContent {
                    Fixture(tv = false) {
                        SavedPlayerTransportBar(
                            player = player, sessionKey = "scrub", multipartTimeline = timeline,
                            probedStarts = remember { mutableStateOf(timeline.partStartsMs()) },
                            adMarkers = emptyList(), trackedPartCount = 1, isTvDevice = false, isRtl = false,
                            playbackPalette = CinemaGlassDarkPalette,
                            playPauseFocus = remember { FocusRequester() },
                            tvTimelineFocusRequester = remember { FocusRequester() },
                            coalescedSeekTargetCumMs = null, tvSafeX = 0.dp, tvSafeY = 0.dp, osdKeepAlive = events,
                            onFocusChanged = {}, onScrubbingChanged = {},
                            onSeekToCumulativeMs = { target ->
                                seeks += target
                                accept
                            },
                            onSeekRelativeCumulativeMs = {}, onCoalescedSeekStep = { _, _ -> },
                            onCoalescedSeekFlush = {}, onSeekToPartStart = {}, onTogglePlayPause = {}, onBumpOsd = {},
                        )
                    }
                }
                val slider = onNodeWithContentDescription("Playback timeline").assertIsEnabled()
                fun fraction() = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
                mainClock.autoAdvance = false
                slider.performTouchInput { click(percentOffset(.75f, .5f)) }
                mainClock.advanceTimeBy(300)
                val target = seeks.single()
                assertTrue("Touch seek must move near three quarters", target in 84_000L..96_000L)
                assertEquals(target / 120_000f, fraction(), 0.001f)
                playback.value = playback.value.copy(currentPositionMs = target)
                mainClock.advanceTimeBy(100)
                playback.value = playback.value.copy(currentPositionMs = 60_000L)
                mainClock.advanceTimeBy(100)
                assertEquals(0.5f, fraction(), 0.001f)
                accept = false
                slider.performTouchInput { click(percentOffset(.25f, .5f)) }
                mainClock.advanceTimeBy(100)
                assertEquals(2, seeks.size)
                assertEquals(0.5f, fraction(), 0.001f)
                accept = true
                slider.performTouchInput { click(percentOffset(.25f, .5f)) }
                mainClock.advanceTimeBy(100)
                assertEquals(3, seeks.size)
                assertEquals(seeks.last() / 120_000f, fraction(), 0.001f)
                mainClock.advanceTimeBy(1_600)
                assertEquals(0.5f, fraction(), 0.001f)
            } finally {
                mainClock.autoAdvance = true
                events.close()
            }
        }

    @Test
    fun dispatcharrCardDropsPlaybackAndProgressAsSoonAsAccessChanges() =
        runDesktopComposeUiTest(width = 480, height = 540) {
            var privilege by mutableStateOf(DispatcharrDvrPrivilege.VIEW)
            var restricted by mutableStateOf(false)
            var locked by mutableStateOf(false)
            val starts = mutableListOf<Boolean>()
            val row = DispatcharrServerRecording(
                id = 48L, channelId = 12, channelName = "Studio 12", title = "Evening programme",
                status = DispatcharrRecordingStatus.COMPLETED, fileUrl = "https://example.invalid/twelve.ts",
                sourceId = "source",
            )
            val saved = PlaybackProgressEntity(
                itemKey = "recording:48", itemType = "recording", itemId = "48", title = row.title,
                positionMs = 30_000L, durationMs = 120_000L, updatedAtEpochMs = 0L,
            )
            setContent {
                Fixture(tv = false) {
                    DispatcharrRecordingCard(
                        rec = row, privilege = privilege, isMutationRestricted = restricted, replaysLocked = locked,
                        savedProgress = saved, zone = TimeZone.getTimeZone("UTC"), use24HourTime = true,
                        activeLocale = Locale.ENGLISH, isRtl = false, focusRestore = rememberTvFocusRestoreScope(),
                        onPlay = { _, restart -> starts += restart }, onStop = { error("Cannot stop a completed recording") },
                        onDelete = { error("Unexpected deletion") },
                    )
                }
            }
            val progress = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            fun assertNoPlayback() {
                onNodeWithText("Resume").assertDoesNotExist()
                onNodeWithText("Play").assertDoesNotExist()
                onNodeWithText("Start Over").assertDoesNotExist()
                progress.assertDoesNotExist()
            }
            onNodeWithText("Delete").assertDoesNotExist()
            assertEquals(.25f, progress.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, .001f)
            onNodeWithText("Resume").performClick()
            onNodeWithText("Start Over").performClick()
            assertEquals(listOf(false, true), starts)
            for (denied in listOf(DispatcharrDvrPrivilege.NONE, DispatcharrDvrPrivilege.UNKNOWN)) {
                runOnIdle { privilege = denied }
                assertNoPlayback()
                onNodeWithText("Delete").assertDoesNotExist()
            }
            runOnIdle { privilege = DispatcharrDvrPrivilege.MANAGE }
            onNodeWithText("Delete").assertIsDisplayed()
            onNodeWithText("Resume").assertIsDisplayed()
            runOnIdle { restricted = true }
            onNodeWithText("Delete").assertDoesNotExist()
            onNodeWithText("Resume").assertIsDisplayed()
            runOnIdle { locked = true }
            assertNoPlayback()
            assertEquals(listOf(false, true), starts)
        }
}
