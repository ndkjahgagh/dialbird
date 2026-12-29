package com.dialbird.app.ui.onboarding

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.dialbird.app.ui.NoopSavedRecordingPlayer
import com.dialbird.app.ui.PlatformSavedRecordingPlayer
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.SavedRecordingPlayerFactory
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_back
import com.dialbird.shared.ui.generated.resources.common_pause
import com.dialbird.shared.ui.generated.resources.common_play
import com.dialbird.shared.ui.generated.resources.demo_error
import java.io.File
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LocalTvDemoTest {
    private val sample = byteArrayOf(1, 5, 7)
    private lateinit var clip: File
    private val createdClips = mutableListOf<File>()
    private val platform = object : PlatformUiBridge {
        override fun createDemoClipFile(): File =
            File.createTempFile("preview test ", ".mp4").also {
                clip = it
                createdClips += it
            }
    }

    @After
    fun cleanupTempClips() {
        createdClips.forEach { file ->
            if (file.exists()) {
                file.delete()
            }
        }
        createdClips.clear()
        if (::clip.isInitialized && clip.exists()) {
            clip.delete()
        }
    }
    private var released = 0
    private var failPrepare = false
    private val local = object : PlatformSavedRecordingPlayer by NoopSavedRecordingPlayer() {
        override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
            assertEquals(clip, File(URI(uriStrings.single())))
            assertArrayEquals(sample, clip.readBytes())
            assertEquals(0, startPartIndex)
            assertEquals(0L, startPositionMs)
        }

        override fun prepareAndPlay() {
            check(!failPrepare) { "decode failed" }
        }

        override fun release() {
            assertTrue(clip.exists())
            released++
        }
    }
    private val factory = SavedRecordingPlayerFactory { id, path, target, growing, headers, origin ->
        assertNull(id)
        assertTrue(path.isEmpty() && target.isEmpty() && headers.isEmpty())
        assertFalse(growing())
        assertNull(origin)
        local
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun shortDemoRetainsTransportAndAnnouncesFailureAtDoubleFontScale() = runComposeUiTest {
        val player = NoopSavedRecordingPlayer().apply { prepareAndPlay() }
        val failed = mutableStateOf(false)
        val focus = FocusRequester()
        val pause = getString(Res.string.common_pause)
        val play = getString(Res.string.common_play)
        val message = getString(Res.string.demo_error)
        val back = getString(Res.string.common_back)
        var exited = false
        setContent {
            DialbirdAppTheme {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                    Box(Modifier.requiredSize(284.dp, 170.dp)) {
                        DemoPlaybackFrame(player, failed.value, focus) { exited = true }
                    }
                }
            }
        }
        onNodeWithText(pause).assertIsDisplayed().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText(play).assertIsDisplayed().assertIsFocused()
        runOnIdle { failed.value = true }
        onNodeWithText(message).assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        onNodeWithText(back).assertIsDisplayed().assertIsFocused().performClick()
        runOnIdle { assertTrue(exited) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun demoFocusFollowsTheTransportAndFallsBackToBackOnError() = runComposeUiTest {
        val player = NoopSavedRecordingPlayer().apply { prepareAndPlay() }
        val focus = FocusRequester()
        val ready = mutableStateOf(false)
        val failed = mutableStateOf(false)
        var exited = false
        val pause = runBlocking { getString(Res.string.common_pause) }
        val play = runBlocking { getString(Res.string.common_play) }
        val back = runBlocking { getString(Res.string.common_back) }
        setContent {
            DialbirdAppTheme {
                DemoPlaybackFrame(if (ready.value) player else null, failed.value, focus) { exited = true }
            }
        }
        runOnIdle { ready.value = true }
        onNodeWithText(pause).assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        onNodeWithText(play).assertIsFocused()
        onNode(isFocused()).performKeyInput { pressKey(Key.MediaPlay) }
        onNodeWithText(pause).assertIsFocused()
        onNode(isFocused()).performKeyInput { pressKey(Key.MediaPause) }
        onNodeWithText(play).assertIsFocused()
        onNode(isFocused()).performKeyInput { pressKey(Key.MediaPlayPause) }
        onNodeWithText(pause).assertIsFocused()
        runOnIdle {
            assertFalse(exited)
            failed.value = true
        }
        onNodeWithText(back).assertIsFocused().performClick()
        runOnIdle { assertTrue(exited) }
    }

    @Test
    fun leavingPlaybackReleasesTheLocalPlayerBeforeDeletingItsOnlyFile() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val job = launch {
            runDemoClip(platform, factory, { sample }) {
                assertSame(local, it)
                ready.complete(Unit)
            }
        }
        try {
            withTimeout(5_000) { ready.await() }
            assertTrue(clip.exists())
            assertEquals(0, released)
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(1, released)
        assertFalse(clip.exists())
    }

    @Test
    fun familyPlatformGetsItsOwnWrittenFileWithoutAPrimaryPlayerFactory() = runBlocking {
        val owner = object : PlatformUiBridge by platform {
            override fun createDemoPlayer(file: File, factory: SavedRecordingPlayerFactory?): PlatformSavedRecordingPlayer {
                assertNull(factory)
                assertSame(clip, file)
                assertArrayEquals(sample, file.readBytes())
                return local
            }
        }
        val bound = CompletableDeferred<Unit>()
        val job = launch { runDemoClip(owner, null, { sample }) { bound.complete(Unit) } }
        try {
            withTimeout(5_000) { bound.await() }
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(1, released)
        assertFalse(clip.exists())
    }

    @Test
    fun preparationFailureDoesNotPublishAPlayerOrLeaveAFile() = runBlocking {
        failPrepare = true
        val result = runCatching {
            runDemoClip(platform, factory, { sample }) { fail("Unexpected binding") }
        }
        assertEquals("decode failed", result.exceptionOrNull()?.message)
        assertEquals(1, released)
        assertFalse(clip.exists())
    }
}
