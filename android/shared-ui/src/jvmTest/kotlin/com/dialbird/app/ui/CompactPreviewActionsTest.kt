package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.browse.ChannelListPreviewController
import com.dialbird.app.ui.browse.ChannelListPreviewSection
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class CompactPreviewActionsTest {
    private fun label(id: StringResource) = runBlocking { getString(id) }

    @Test
    fun sameChannelIsDeduplicatedWhileHealthyButCanRetryAnErroredSlot() = runDesktopComposeUiTest {
        val channel = ChannelEntity(
            channelId = "news", sourceId = "src-ui", streamRef = "https://example.invalid/news.ts",
            title = "News Direct", visibility = "visible",
        )
        withTestDialbirdStore(
            channels = listOf(channel), initialSection = NavSection.ALL_CHANNELS,
            startForeground = true, markFirstFrameRendered = true,
        ) { store, engine ->
            store.setPreviewInGuide(true)
            store.previewChannelInGuide(channel)
            waitUntil(timeoutMillis = 5_000) { engine.slots.value[0]?.channelId == channel.channelId }
            store.previewChannelInGuide(channel)
            assertEquals(listOf("news"), engine.openedChannelIds.toList())
            engine.reportSlotError(0)
            store.previewChannelInGuide(channel)
            waitUntil(timeoutMillis = 5_000) { engine.openedChannelIds.size >= 2 }
            assertEquals(listOf("news", "news"), engine.openedChannelIds.toList())
            // Each callback is posted on the store's main dispatcher before Retry queues its
            // new open. Until that open runs both preparations have the same slot identity.
            val errors = listOf<PlaybackEngineListener.() -> Unit>(
                { onSlotError(0, SlotErrorEvent()) },
                { onStreamUnavailable(0, PlaybackErrorCode.UNAVAILABLE, "test preview unavailable") },
                { onStreamEnded(0) },
            )
            errors.forEachIndexed { index, event ->
                runBlocking(Dispatchers.Main) {
                    engine.reportSlotError(0)
                    engine.notifyPlaybackListeners(event)
                    store.previewChannelInGuide(channel)
                }
                waitUntil(timeoutMillis = 5_000) {
                    engine.openedChannelIds.size == index + 3 && engine.slots.value[0]?.status == SlotPlaybackStatus.READY
                }
                assertEquals(channel.channelId, store.uiState.value.guidePreviewChannelId)
            }
            // An error for the current owner must still tear the preview down.
            engine.reportSlotError(0)
            engine.notifyPlaybackListeners { onSlotError(0, SlotErrorEvent()) }
            waitUntil(timeoutMillis = 5_000) {
                engine.slots.value[0] == null && store.uiState.value.guidePreviewChannelId == null
            }
        }
    }

    @Test
    fun lateUnavailableDuringChannelHandoffMustNotCloseTheNewPreview() = runDesktopComposeUiTest {
        val channels = listOf("first", "second").map { id ->
            ChannelEntity(
                channelId = id, sourceId = "src-ui", streamRef = "https://example.invalid/$id.ts",
                title = id, visibility = "visible",
            )
        }
        withTestDialbirdStore(
            channels = channels, initialSection = NavSection.ALL_CHANNELS,
            startForeground = true, markFirstFrameRendered = true,
        ) { store, engine ->
            store.setPreviewInGuide(true)
            store.previewChannelInGuide(channels.first())
            waitUntil(timeoutMillis = 5_000) { engine.slots.value[0]?.channelId == "first" }
            runBlocking(Dispatchers.Main) {
                store.previewChannelInGuide(channels.last())
                // The requested owner has changed but the engine's new open is still queued.
                assertEquals("second", store.uiState.value.guidePreviewChannelId)
                assertEquals("first", engine.slots.value[0]?.channelId)
                engine.notifyPlaybackListeners {
                    onStreamUnavailable(0, PlaybackErrorCode.UNAVAILABLE, "previous channel")
                }
            }
            // A dispatcher round trip drains both the queued open and the late notification.
            runBlocking(Dispatchers.Main) {
                assertEquals(listOf("first", "second"), engine.openedChannelIds.toList())
                assertEquals("second", store.uiState.value.guidePreviewChannelId)
                assertEquals("second", engine.slots.value[0]?.channelId)
            }
            engine.notifyPlaybackListeners {
                onStreamUnavailable(0, PlaybackErrorCode.UNAVAILABLE, "current channel")
            }
            waitUntil(timeoutMillis = 5_000) {
                engine.slots.value[0] == null && store.uiState.value.guidePreviewChannelId == null
            }
        }
    }

    @Test
    fun doubleTextShowsBothTitlesAndAllowsRetryBeforeFailedSlotIsReleased() =
        runDesktopComposeUiTest(width = 360, height = 240) {
            val channel = ChannelEntity(
                channelId = "news", sourceId = "src-ui", streamRef = "https://example.invalid/news.ts",
                title = "News Direct", visibility = "visible",
            )
            val now = System.currentTimeMillis() / 1_000L
            val event = EpgProgramEntity(
                sourceId = channel.sourceId, tvgIdLower = channel.channelId, title = "World News",
                startEpochSec = now - 600, endEpochSec = now + 600,
            )
            withTestDialbirdStore(
                channels = listOf(channel), isTvDevice = false, initialSection = NavSection.ALL_CHANNELS,
                startForeground = true, markFirstFrameRendered = true,
            ) { store, engine ->
                store.setPreviewInGuide(true)
                store.setAutoPreviewInGuide(false)
                setContent {
                    val state by store.uiState.collectAsStateMultiplatform()
                    DialbirdAppTheme(locale = Locale.ENGLISH) {
                        CompositionLocalProvider(
                            LocalIsTvDevice provides false,
                            LocalDensity provides Density(1f, fontScale = 2f),
                            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                        ) {
                            ChannelListPreviewSection(
                                state = state.copy(epgByChannelId = mapOf(channel.channelId to listOf(event))),
                                viewModel = store,
                                previewableChannels = listOf(channel),
                                targetChannelId = channel.channelId,
                                nowSecState = remember { mutableLongStateOf(now) },
                                activeTimeZone = TimeZone.getTimeZone("UTC"),
                                isPhoneCompact = true,
                                controller = remember { ChannelListPreviewController() },
                                onToggleFavorite = { error("Unexpected favorite toggle") },
                            )
                        }
                    }
                }
                store.previewChannelInGuide(channel)
                waitUntil(timeoutMillis = 5_000) { engine.slots.value[0]?.channelId == channel.channelId }
                engine.reportSlotError(0)
                val retryText = label(Res.string.common_retry)
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(retryText).fetchSemanticsNodes().isNotEmpty() }
                for (name in listOf(channel.title, event.title)) {
                    val text = onNodeWithText(name).assertIsDisplayed()
                    val layouts = mutableListOf<TextLayoutResult>()
                    text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                    val layout = layouts.single()
                    val glyphs = name.indices.filterNot { name[it].isWhitespace() }.map(layout::getBoundingBox)
                    val bounds = text.fetchSemanticsNode().boundsInWindow
                    val end = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
                    val visible = glyphs.count { it.left >= -1f && it.right <= bounds.width + 1f }
                    val metrics = "Visible $visible/${glyphs.size}, end $end/${name.length}, " +
                        "right=${glyphs.maxOf { it.right }}, bounds=$bounds"
                    assertEquals(name, layout.layoutInput.text.text)
                    assertEquals(metrics, name.length, end)
                    assertEquals(metrics, glyphs.size, visible)
                    assertFalse(
                        "$name size=${layout.size}, paragraph=${layout.multiParagraph.width}×${layout.multiParagraph.height}, " +
                            "lines=${layout.lineCount}, ellipsis=${(0 until layout.lineCount).any(layout::isLineEllipsized)}, " +
                            metrics,
                        layout.hasVisualOverflow,
                    )
                    assertTrue(name, text.fetchSemanticsNode().boundsInWindow.width > 72f)
                }
                val retry = onNodeWithText(retryText)
                val stop = onNodeWithContentDescription(label(Res.string.a11y_stop_preview))
                for (control in listOf(onNodeWithText(label(Res.string.guide_watch_live)), retry, stop)) {
                    val node = control.assertIsDisplayed().assertHasClickAction()
                        .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).fetchSemanticsNode()
                    assertEquals(node.size.width.toFloat(), node.boundsInWindow.width, 1f)
                    assertEquals(node.size.height.toFloat(), node.boundsInWindow.height, 1f)
                }
                retry.performClick()
                waitUntil(timeoutMillis = 5_000) { engine.openedChannelIds.size >= 2 }
                assertEquals(listOf("news", "news"), engine.openedChannelIds.toList())
                retry.assertDoesNotExist()
                stop.assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 5_000) {
                    engine.slots.value[0] == null && store.uiState.value.guidePreviewChannelId == null
                }
            }
        }
}
