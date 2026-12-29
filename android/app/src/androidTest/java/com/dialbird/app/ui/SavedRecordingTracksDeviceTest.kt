package com.dialbird.app.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.TrackType
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.recording.RecordingsScreen
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Verifies saved-recording audio and subtitle track pickers, dynamic track disappearance,
 * menu Back handling, and TV focus fallback using synthetic tracks and an isolated store.
 */
@OptIn(ExperimentalTestApi::class)
class SavedRecordingTracksDeviceTest : DialogStoreDeviceFixture(queuePlaybackEffects = true) {
    private val dialog = hasAnyAncestor(isDialog())
    private val tracksFlow = MutableStateFlow(SavedRecordingTracks())
    private val playbackFlow = MutableStateFlow(
        SavedRecordingPlaybackState(
            isPlaying = true,
            playWhenReady = true,
            currentPositionMs = 15_000L,
            durationMs = 120_000L,
            partDurationsMs = listOf(120_000L),
        ),
    )
    private val selections = mutableListOf<Pair<TrackType, MediaTrackOption?>>()

    private fun openWithTracks(tv: Boolean, initialTracks: SavedRecordingTracks) {
        tracksFlow.value = initialTracks
        selections.clear()
        seed(groups = 1)
        val dvr = object : DvrPlatform by JvmDvrPlatform(InMemoryPreferencesStore()) {
            override fun resolvePlaybackUris(item: Recording) = listOf("file:///synthetic-tracks.ts")
        }
        val store = loadStore(tv, visible = 1, dvr = dvr)
        val channel = store.uiState.value.visibleChannels.single()
        val item = Recording(
            id = "tracks-fixture",
            sourceId = channel.sourceId,
            channelId = channel.channelId,
            channelTitle = channel.title,
            title = "Track Fixture",
            groupKey = channel.bucket,
            feedKey = channel.channelId,
            startMs = 0L,
            endMs = 120_000L,
            status = Recording.COMPLETE,
        )
        runBlocking {
            database.recordingDao().upsert(item)
            withTimeout(8_000L) { store.uiState.first { item in it.recordings } }
        }
        store.mutableUiState.update { it.copy(pendingOpenRecordingId = item.id) }
        val player = object : PlatformSavedRecordingPlayer by NoopSavedRecordingPlayer() {
            override val state = playbackFlow
            override val tracks = tracksFlow
            override fun selectTrack(type: TrackType, option: MediaTrackOption?) {
                selections += type to option
                tracksFlow.update { current ->
                    when (type) {
                        TrackType.AUDIO -> current.copy(
                            audio = current.audio.map { it.copy(isSelected = it.trackId == option?.trackId) },
                        )
                        TrackType.TEXT -> current.copy(
                            subtitles = current.subtitles.map { it.copy(isSelected = it.trackId == option?.trackId) },
                        )
                        TrackType.VIDEO -> current
                    }
                }
            }
        }
        val factory = SavedRecordingPlayerFactory { _, _, _, _, _, _ -> player }
        val surface: @Composable (PlatformSavedRecordingPlayer, Modifier) -> Unit = { _, modifier ->
            Box(modifier.background(Color.Black).testTag("tracks-surface"))
        }
        compose.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(tv, inputMode) {
                if (tv) inputMode.requestInputMode(InputMode.Keyboard)
            }
            CompositionLocalProvider(
                LocalIsTvDevice provides tv,
                LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                LocalSavedRecordingPlayerFactory provides factory,
                LocalPlatformSavedVideoSurface provides surface,
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    RecordingsScreen(store.uiState.collectAsState().value, store, TimeZone.getTimeZone("UTC"))
                }
            }
        }
        compose.waitUntil(10_000L) {
            compose.onAllNodes(dialog and hasText("Track Fixture")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun audioOption(index: Int, label: String, lang: String, selected: Boolean) = MediaTrackOption(
        groupIndex = 0,
        trackIndex = index,
        label = label,
        language = lang,
        isSelected = selected,
        trackType = 1,
        trackId = "a:$index",
    )

    private fun subtitleOption(index: Int, label: String, lang: String, selected: Boolean) = MediaTrackOption(
        groupIndex = 1,
        trackIndex = index,
        label = label,
        language = lang,
        isSelected = selected,
        trackType = 3,
        trackId = "t:$index",
    )

    @Test
    fun audioAndSubtitleMenusHideWhenUnavailableAndDispatchSelection() {
        val enAudio = audioOption(0, "English 5.1", "en", selected = true)
        val esAudio = audioOption(1, "Spanish Stereo", "es", selected = false)
        val enSub = subtitleOption(0, "English CC", "en", selected = false)
        val frSub = subtitleOption(1, "French", "fr", selected = false)

        openWithTracks(
            tv = false,
            initialTracks = SavedRecordingTracks(audio = listOf(enAudio), subtitles = emptyList()),
        )

        compose.onNode(dialog and hasText("Audio")).assertDoesNotExist()
        compose.onNode(dialog and hasText("Captions")).assertDoesNotExist()

        compose.runOnIdle {
            tracksFlow.value = SavedRecordingTracks(
                audio = listOf(enAudio, esAudio),
                subtitles = listOf(enSub, frSub),
            )
        }
        compose.waitForIdle()

        compose.onNode(dialog and hasText("Audio")).performScrollTo().assertIsDisplayed().performClick()
        compose.onNode(dialog and hasText("Spanish Stereo")).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(TrackType.AUDIO, selections.last().first)
        assertEquals("a:1", selections.last().second?.trackId)
        compose.onNode(dialog and hasText("Spanish Stereo")).assertDoesNotExist()

        compose.onNode(dialog and hasText("Captions")).performScrollTo().assertIsDisplayed().performClick()
        compose.onNode(dialog and hasText("French")).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(TrackType.TEXT, selections.last().first)
        assertEquals("t:1", selections.last().second?.trackId)
        compose.onNode(dialog and hasText("French")).assertDoesNotExist()

        compose.onNode(dialog and hasText("Captions")).performScrollTo().assertIsDisplayed().performClick()
        compose.onNode(dialog and hasText("Off / Disable Captions")).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(TrackType.TEXT, selections.last().first)
        assertNull(selections.last().second)
        compose.onNode(dialog and hasText("French")).assertDoesNotExist()
    }

    @Test
    fun disappearingTracksCloseMenuAndRestoreTvFocusToSpeedToggle() {
        val enAudio = audioOption(0, "English", "en", selected = false)
        val esAudio = audioOption(1, "Spanish", "es", selected = true)
        val enSub = subtitleOption(0, "English CC", "en", selected = false)

        openWithTracks(
            tv = true,
            initialTracks = SavedRecordingTracks(
                audio = listOf(enAudio, esAudio),
                subtitles = listOf(enSub),
            ),
        )

        val audioBtn = compose.onNode(dialog and hasText("Audio")).performScrollTo().assertIsDisplayed()
        audioBtn.performClick()
        compose.waitForIdle()
        compose.onNode(dialog and hasText("Spanish")).assertIsDisplayed().assertIsFocused()

        // Shrinking back to one audio track removes both the menu and the Audio button.
        compose.runOnIdle {
            tracksFlow.value = SavedRecordingTracks(
                audio = listOf(enAudio.copy(isSelected = true)),
                subtitles = listOf(enSub),
            )
        }
        compose.waitForIdle()
        compose.onNode(dialog and hasText("Spanish")).assertDoesNotExist()
        compose.onNode(dialog and hasText("Audio")).assertDoesNotExist()
        compose.onNode(dialog and hasText("1.0x")).assertIsDisplayed().assertIsFocused()

        // Back closes an open subtitle menu without dismissing the recording dialog.
        compose.onNode(dialog and hasText("Captions")).performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNode(dialog and hasText("Off / Disable Captions")).assertIsDisplayed().assertIsFocused()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
        compose.onNode(dialog and hasText("Off / Disable Captions")).assertDoesNotExist()
        compose.onNode(dialog and hasText("Track Fixture")).assertIsDisplayed()
    }
}
