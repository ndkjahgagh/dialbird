package com.dialbird.app.ui

import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.WindowManager.LayoutParams
import android.view.inspector.WindowInspector
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.recording.AdBreakMarker
import com.dialbird.app.recording.CommercialSkipMarkers
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.recording.RecordingsScreen
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Test the actual recording dialog, without media files, device accounts or stored parental settings. */
@OptIn(ExperimentalTestApi::class)
class SavedRecordingWindowDeviceTest : DialogStoreDeviceFixture(queuePlaybackEffects = true) {
    private val dialog = hasAnyAncestor(isDialog())
    private val tv: Boolean get() =
        compose.activity.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
            Configuration.UI_MODE_TYPE_TELEVISION
    private val uri = "file:///synthetic-saved-window.ts"
    private val resolved = CountDownLatch(1)
    private val resolverEntered = AtomicBoolean()
    private val prepareCount = AtomicInteger()
    private val releaseCount = AtomicInteger()
    private val unsecuredFrame = AtomicBoolean()
    private val playback = MutableStateFlow(
        SavedRecordingPlaybackState(durationMs = 120_000L, partDurationsMs = listOf(120_000L)),
    )
    private val player = object : PlatformSavedRecordingPlayer by NoopSavedRecordingPlayer() {
        override val state = playback

        override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
            assertEquals(listOf(uri), uriStrings)
            assertEquals(0, startPartIndex)
            assertEquals(0L, startPositionMs)
        }

        override fun prepareAndPlay() { prepareCount.incrementAndGet() }
        override fun seekTo(partIndex: Int, positionMs: Long) {
            assertEquals(0, partIndex)
            playback.update { it.copy(currentPositionMs = positionMs) }
        }
        override fun release() { releaseCount.incrementAndGet() }
    }

    private fun launch(available: Boolean, commercial: Boolean = false, font: Float = 1f) {
        seed(groups = 1)
        val dvr = object : DvrPlatform by JvmDvrPlatform(InMemoryPreferencesStore()) {
            override fun resolvePlaybackUris(item: Recording): List<String> {
                check(Looper.myLooper() != Looper.getMainLooper())
                resolverEntered.set(true)
                check(resolved.await(25, TimeUnit.SECONDS))
                return if (available) listOf(uri) else emptyList()
            }
        }
        val store = loadStore(tv, visible = 1, dvr = dvr)
        val channel = store.uiState.value.visibleChannels.single()
        val item = Recording(
            id = "window-fixture", sourceId = channel.sourceId, channelId = channel.channelId,
            channelTitle = channel.title, title = "Test replay", groupKey = channel.bucket,
            feedKey = channel.channelId, startMs = 0L, endMs = 120_000L, status = Recording.COMPLETE,
            adMarkersJson = CommercialSkipMarkers.encode(
                if (commercial) listOf(AdBreakMarker(startMs = 10_000L, endMs = 40_000L)) else emptyList(),
            ),
        )
        // Use the isolated Room stream so initial empty catalog publication
        // cannot overwrite a manually inserted state snapshot during opening.
        runBlocking {
            database.recordingDao().upsert(item)
            withTimeout(8_000L) { store.uiState.first { item in it.recordings } }
        }
        // This store uses an in-memory database and preferences. Supply one
        // synthetic session snapshot only, without invoking a PIN or unlock API.
        store.mutableUiState.update {
            it.copy(
                parent = ParentRules(enabled = true, unlocked = true),
                pendingOpenRecordingId = item.id,
                commercialSkipMode = CommercialSkipMode.PROMPT,
            )
        }
        val factory = SavedRecordingPlayerFactory { _, _, _, _, _, _ -> player }
        mount(tv, fontScale = font) {
            CompositionLocalProvider(LocalSavedRecordingPlayerFactory provides factory) {
                RecordingsScreen(store.uiState.collectAsState().value, store, TimeZone.getTimeZone("UTC"))
            }
        }
    }

    private fun awaitText(label: String): SemanticsNodeInteraction {
        val match = dialog and hasText(label)
        compose.waitUntil(8_000L) { compose.onAllNodes(match).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNode(match)
    }

    private fun flags(view: View) = (view.layoutParams as LayoutParams).flags

    @Suppress("DEPRECATION")
    private fun assertDialog(stage: String, keepAwake: Boolean, expected: View? = null): View {
        val host = compose.activity.window.decorView
        lateinit var focused: View
        var previous = ""
        compose.waitUntil(8_000L) {
            compose.runOnIdle {
                // A system prompt can temporarily own focus in immersive mode. Identify
                // the application's actual dialog independently of global input focus.
                val candidates = WindowInspector.getGlobalWindowViews().filter {
                    it !== host && it.isAttachedToWindow && it.isShown
                }
                val decor = candidates.singleOrNull()
                // On API 29 getRootWindowInsets retains the stable status inset
                // even when fullscreen. The view-aware conversion additionally
                // reads Android's applied windowSystemUiVisibility.
                val raw = decor?.let { ViewCompat.getRootWindowInsets(it) }
                val insets = decor?.let { view ->
                    view.rootWindowInsets?.let { WindowInsetsCompat.toWindowInsetsCompat(it, view) }
                }
                val status = insets?.isVisible(WindowInsetsCompat.Type.statusBars())
                val nav = insets?.isVisible(WindowInsetsCompat.Type.navigationBars())
                val flags = decor?.let { flags(it) } ?: 0
                val awake = flags and LayoutParams.FLAG_KEEP_SCREEN_ON != 0
                val ui = decor?.systemUiVisibility ?: 0
                val snapshot = "$stage sdk=${android.os.Build.VERSION.SDK_INT} dialogs=${candidates.size} " +
                    "focus=${decor?.hasWindowFocus()} flags=0x${flags.toUInt().toString(16)} " +
                    "secure=${flags and LayoutParams.FLAG_SECURE != 0} keepAwake=$awake " +
                    "systemUi=0x${ui.toString(16)} applied=0x${decor?.windowSystemUiVisibility?.toString(16)} " +
                    "rawTop=${raw?.getInsets(WindowInsetsCompat.Type.statusBars())?.top} " +
                    "statusVisible=$status navVisible=$nav " +
                    "statusTop=${insets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top}"
                if (snapshot != previous) {
                    instrumentation.sendStatus(2, Bundle().apply { putString("savedWindowFlags", snapshot) })
                    previous = snapshot
                }
                if (decor == null) return@runOnIdle false
                focused = decor
                status == false && awake == keepAwake
            }
        }
        compose.runOnIdle {
            if (expected != null) assertSame("Dialog was replaced during $stage", expected, focused)
            val secure = flags(focused) and LayoutParams.FLAG_SECURE != 0
            assertTrue("Exposed dialog at $stage", secure)
            assertFalse("Unprotected draw before $stage", unsecuredFrame.get())
            instrumentation.sendStatus(2, Bundle().apply {
                putString("savedWindow", "$stage secure=$secure keepAwake=$keepAwake statusBarsHidden=true")
            })
        }
        return focused
    }

    private fun open(available: Boolean, commercial: Boolean = false, font: Float = 1f): View {
        try {
            launch(available, commercial, font)
            awaitText("Opening recording…").assertIsDisplayed()
            compose.waitUntil(5_000L) { resolverEntered.get() }
            assertEquals(0, prepareCount.get())
            val opening = assertDialog("opening", keepAwake = false)
            compose.runOnIdle {
                opening.viewTreeObserver.addOnPreDrawListener {
                    if (flags(opening) and LayoutParams.FLAG_SECURE == 0) unsecuredFrame.set(true)
                    true
                }
            }
            return opening
        } finally {
            resolved.countDown()
        }
    }

    private fun close(label: String, releases: Int) {
        awaitText(label).assertIsDisplayed().performClick()
        compose.waitUntil(8_000L) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        assertFalse(unsecuredFrame.get())
        assertEquals(releases, releaseCount.get())
    }

    @Test
    fun protectedOpeningToUnavailableNeverCreatesAPlayer() {
        val opening = open(available = false)
        awaitText("Recording unavailable").assertIsDisplayed()
        assertDialog("unavailable", keepAwake = false, expected = opening)
        assertEquals(0, prepareCount.get())
        close("Back", releases = 0)
    }

    @Test
    fun protectedOpeningToReadyPlaybackAndDecoderFailureKeepsOneWindow() {
        val opening = open(available = true)
        awaitText("Test replay").assertIsDisplayed()
        assertEquals(1, prepareCount.get())
        assertDialog("prepared", keepAwake = false, expected = opening)
        playback.update { it.copy(isPlaying = true, playWhenReady = true) }
        awaitText("Pause").assertExists()
        assertDialog("playing", keepAwake = true, expected = opening)
        playback.update { it.copy(hasError = true) }
        awaitText("Unable to play recording").assertIsDisplayed()
        assertDialog("decoder error", keepAwake = false, expected = opening)
        close("Back", releases = 1)
    }

    @Test
    fun largeTextSkipAndConfirmationStayBetweenTopBarAndTransport() {
        val opening = open(available = true, commercial = true, font = 2f)
        val title = awaitText("Test replay").assertIsDisplayed()
        val closeButton = awaitText("Close").assertIsDisplayed()
        playback.update { it.copy(currentPositionMs = 12_000L, isPlaying = true, playWhenReady = true) }
        compose.mainClock.advanceTimeBy(650L)
        val skip = awaitText("Skip Commercial (OK)").performScrollTo().assertIsDisplayed()
        val topBottom = maxOf(
            title.fetchSemanticsNode().boundsInWindow.bottom,
            closeButton.fetchSemanticsNode().boundsInWindow.bottom,
        )
        assertTrue("Skip overlaps header", skip.fetchSemanticsNode().boundsInWindow.top >= topBottom)
        skip.performClick()
        assertEquals(40_000L, playback.value.currentPositionMs)
        val message = awaitText("Skipped commercial break").assertIsDisplayed()
        val banner = message.fetchSemanticsNode().boundsInWindow
        assertTrue("Feedback overlaps title or Close", banner.top >= topBottom)
        val timeline = compose.onNode(dialog and hasContentDescription("Playback timeline"))
        assertTrue("Feedback overlaps transport", banner.bottom <= timeline.fetchSemanticsNode().boundsInWindow.top)
        assertDialog("skip feedback", keepAwake = true, expected = opening)
        compose.mainClock.advanceTimeBy(2_700L)
        message.assertDoesNotExist()
        close("Close", releases = 1)
    }
}
