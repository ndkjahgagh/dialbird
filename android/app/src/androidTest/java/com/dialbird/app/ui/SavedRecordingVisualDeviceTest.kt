package com.dialbird.app.ui

import android.os.Bundle
import android.os.LocaleList
import android.view.KeyEvent
import android.view.WindowManager.LayoutParams
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.LayoutDirection
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.recording.RecordingsScreen
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Only synthetic, nonprotected data and color swatches. No physical media or account is involved. */
@OptIn(ExperimentalTestApi::class)
class SavedRecordingVisualDeviceTest : DialogStoreDeviceFixture(queuePlaybackEffects = true) {
    private val dialog = hasAnyAncestor(isDialog())
    private val surfaceColor = mutableStateOf(Color.Black)
    private val position = MutableStateFlow(SavedRecordingPlaybackState())
    private val seeks = mutableListOf<Long>()
    private var surfaceWindow: View? = null

    private fun open(
        tv: Boolean,
        locale: Locale,
        parts: Int = 1,
        breaks: List<AdBreakMarker> = emptyList(),
    ) {
        seed(groups = 1)
        val dvr = object : DvrPlatform by JvmDvrPlatform(InMemoryPreferencesStore()) {
            override fun resolvePlaybackUris(item: Recording) = List(parts) { "file:///synthetic-swatch-$it.ts" }
        }
        val store = loadStore(tv, visible = 1, dvr = dvr)
        val channel = store.uiState.value.visibleChannels.single()
        val item = Recording(
            id = "visual-fixture", sourceId = channel.sourceId, channelId = channel.channelId,
            channelTitle = channel.title, title = "Fixture", groupKey = channel.bucket,
            feedKey = channel.channelId, startMs = 0L, endMs = 120_000L, status = Recording.COMPLETE,
            adMarkersJson = CommercialSkipMarkers.encode(breaks),
        )
        // Use the isolated Room stream so initial empty catalog publication
        // cannot overwrite a manually inserted state snapshot during opening.
        runBlocking {
            database.recordingDao().upsert(item)
            withTimeout(8_000L) { store.uiState.first { item in it.recordings } }
        }
        check(!store.uiState.value.parent.enabled)
        store.mutableUiState.update { it.copy(pendingOpenRecordingId = item.id) }
        val player = object : PlatformSavedRecordingPlayer by NoopSavedRecordingPlayer() {
            override val state = position
            override fun seekTo(partIndex: Int, positionMs: Long) {
                assertEquals(0, partIndex)
                seeks.add(positionMs)
                position.update { it.copy(currentPositionMs = positionMs) }
            }
        }
        val factory = SavedRecordingPlayerFactory { _, _, _, _, _, _ -> player }
        val surface: @Composable (PlatformSavedRecordingPlayer, Modifier) -> Unit = { _, modifier ->
            val window = LocalView.current.rootView
            DisposableEffect(window) {
                surfaceWindow = window
                onDispose { surfaceWindow = null }
            }
            Box(modifier.background(surfaceColor.value).testTag("test-surface"))
        }
        LocaleList.setDefault(LocaleList(locale))
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.Locales(androidx.compose.ui.text.intl.LocaleList(locale.toLanguageTag())),
            ) {
                CompositionLocalProvider(
                    LocalIsTvDevice provides tv,
                    LocalLayoutDirection provides if (locale.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                    LocalSavedRecordingPlayerFactory provides factory,
                    LocalPlatformSavedVideoSurface provides surface,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = locale) {
                        if (tv) check(LocalLayoutDirection.current == LayoutDirection.Rtl)
                        RecordingsScreen(store.uiState.collectAsState().value, store, TimeZone.getTimeZone("UTC"))
                    }
                }
            }
        }
        compose.waitUntil(10_000L) {
            compose.onAllNodes(dialog and hasText("Fixture")).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun arabicTvTimelineRetainsChronologicalButtonsAndHardwareSeekDirection() {
        position.value = SavedRecordingPlaybackState(
            currentPositionMs = 45_000L, durationMs = 120_000L, partDurationsMs = listOf(120_000L),
        )
        open(tv = true, locale = Locale.forLanguageTag("ar"))
        compose.onNode(dialog and hasText("إغلاق")).assertIsDisplayed()
        val left = compose.onNode(dialog and hasText("-15", substring = true)).assertIsDisplayed()
        val right = compose.onNode(dialog and hasText("+15", substring = true)).assertIsDisplayed()
        assertTrue(left.fetchSemanticsNode().boundsInWindow.right < right.fetchSemanticsNode().boundsInWindow.left)
        val timeline = compose.onNode(dialog and hasContentDescription("شريط وقت التشغيل", substring = true))
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
        timeline.performScrollTo().requestFocus().assertIsFocused().assertIsDisplayed()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.waitUntil(5_000L) { position.value.currentPositionMs == 60_000L }
        timeline.assertIsFocused()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.waitUntil(5_000L) { position.value.currentPositionMs == 45_000L }
        compose.runOnIdle { assertEquals(listOf(60_000L, 45_000L), seeks) }
    }

    private fun sampleSyntheticSurface() = compose.run {
        runOnIdle {
            val window = checkNotNull(surfaceWindow) { "No synthetic video window" }
            check(window.isAttachedToWindow && window.isShown)
            val flags = (window.layoutParams as LayoutParams).flags
            check(flags and LayoutParams.FLAG_SECURE == 0) { "Protected windows cannot be sampled" }
        }
        onNodeWithTag("test-surface", useUnmergedTree = true).captureToImage().toPixelMap()
    }

    @Test
    fun partRelativeCommercialAndPartBoundaryMatchCumulativeTime() {
        position.value = SavedRecordingPlaybackState(
            currentPositionMs = 4_000L, durationMs = 30_000L, partDurationsMs = listOf(30_000L, 90_000L),
        )
        open(
            tv = false,
            locale = Locale.ENGLISH,
            parts = 2,
            breaks = listOf(AdBreakMarker(partIndex = 1, startMs = 30_000L, endMs = 60_000L)),
        )
        val time = compose.onNode(dialog and hasText("1/2")).performScrollTo().assertIsDisplayed()
            .fetchSemanticsNode().boundsInWindow
        val timeline = compose.onNode(dialog and hasContentDescription("Playback timeline"))
        val track = timeline.assertIsEnabled().assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val surface = compose.onNodeWithTag("test-surface", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInWindow
        val pixels = sampleSyntheticSurface()
        // Locate the actual marker band between the timer and the scrubber.
        // The accessible slider target can exceed its visible track height.
        val rows = (time.bottom - surface.top).roundToInt() until (track.top - surface.top).roundToInt()
        // The slider's accessibility hit area extends beyond the artwork.
        // The two counters sit at the physical ends of the same fill-width
        // column as the marker canvas, independently of the marker pixels.
        val counters = compose.onAllNodes(dialog and hasText(":", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes().map { it.boundsInWindow }
            .filter { it.top < time.bottom && it.bottom > time.top }.sortedBy { it.left }
        assertEquals("Missing timeline counters: $counters", 2, counters.size)
        val start = counters.first().left
        val end = counters.last().right
        assertTrue(start >= track.left && end <= track.right)
        assertEquals("Scrubber and markers must be centred", track.center.x, (start + end) / 2f, 1f)
        val left = (start - surface.left).roundToInt()
        val width = (end - start).roundToInt()
        check(rows.first >= 0 && rows.last < pixels.height && left >= 0 && left + width <= pixels.width)
        fun matchingColumns(color: Color, y: Int) = (0 until width).filter { x ->
            val pixel = pixels[left + x, y]
            abs(pixel.red - color.red) < 0.06f && abs(pixel.green - color.green) < 0.06f &&
                abs(pixel.blue - color.blue) < 0.06f
        }
        val marked = rows.filter { matchingColumns(CinemaGlassDarkPalette.accent, it).isNotEmpty() }
        val samples = rows.map { pixels[left + width * 5 / 8, it] }.distinct().take(5)
        assertTrue("No commercial between $rows at $left+$width, sampled $samples", marked.size >= 2)
        val y = marked[marked.size / 2]
        val ad = matchingColumns(CinemaGlassDarkPalette.accent, y)
        val divider = matchingColumns(CinemaGlassDarkPalette.overlayText, y)
        assertTrue("No part divider at y=$y", divider.isNotEmpty())
        val partCenter = (divider.first() + divider.last()) / 2f
        instrumentation.sendStatus(2, Bundle().apply {
            putString("savedMarkers", "hitTarget=${track.width} width=$width part=$partCenter ad=${ad.first()}..${ad.last()}")
        })
        // First part ends 30s into a 120s programme. The second-part cue is
        // therefore 60..90 seconds, and must never appear at 30..60 seconds.
        assertEquals(width * 0.25f, partCenter, 2f)
        assertEquals(width * 0.50f, ad.first().toFloat(), 2f)
        assertEquals(width * 0.75f, ad.last() + 1f, 2f)
        assertEquals(ad.last() - ad.first() + 1, ad.size)
    }

    @Test
    fun disabledSliderRemainsDistinctOverBlackAndWhiteInLightTheme() {
        open(tv = false, locale = Locale.ENGLISH)
        val timeline = compose.onNode(dialog and hasContentDescription("Playback timeline"))
        timeline.performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        for (swatch in listOf(Color.Black, Color.White)) {
            compose.runOnIdle { surfaceColor.value = swatch }
            compose.waitForIdle()
            val surface = sampleSyntheticSurface()
            assertEquals(swatch.luminance(), surface[surface.width / 2, surface.height / 2].luminance(), 0.05f)
            val pixels = timeline.assertIsNotEnabled().captureToImage().toPixelMap()
            val ratios = listOf(3, 5, 7).map { tenth ->
                val x = pixels.width * tenth / 10
                val track = pixels[x, pixels.height / 2].luminance()
                val backing = pixels[x, pixels.height / 8].luminance()
                (maxOf(track, backing) + 0.05f) / (minOf(track, backing) + 0.05f)
            }
            instrumentation.sendStatus(2, Bundle().apply {
                putString("savedSlider", "swatch=${swatch.luminance()} contrast=$ratios")
            })
            assertTrue("Disabled track contrast $ratios", ratios.all { it >= 3f })
        }
    }
}
