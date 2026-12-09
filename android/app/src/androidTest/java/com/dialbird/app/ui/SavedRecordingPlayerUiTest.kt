package com.dialbird.app.ui

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.requestFocus
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.directory
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SavedRecordingPlayerUiTest {
    @get:Rule(order = 0) val restorePreferences = RestoreDialbirdPreferencesRule()
    @get:Rule(order = 1) val compose = createComposeRule()

    @Test
    fun savedPlayerHybridOsdRendersAndControlsPlaybackWithoutPlayerView() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val db = DialbirdDatabase.getInstance(context)
        val now = System.currentTimeMillis()
        val recId = UUID.randomUUID().toString()
        val recording = Recording(
            id = recId,
            channelId = "ch-osd-smoke",
            sourceId = "src-osd-smoke",
            channelTitle = "Example Sports HD",
            groupKey = "Sports",
            feedKey = "feed-osd",
            title = "Saved Smoke Game",
            startMs = now - 60_000L,
            endMs = now,
            status = Recording.COMPLETE,
        )
        val dir = recording.directory(context)
        try {
            val tsBytes = instrument.context.assets.open("one-second.ts").use { it.readBytes() }
            dir.mkdirs()
            dir.resolve("stream.ts").writeBytes(tsBytes)
            dir.resolve("stream-1.ts").writeBytes(tsBytes)
            runBlocking {
                db.recordingDao().getAll().forEach { existing ->
                    db.recordingDao().deleteIdle(existing.id)
                    db.recordingDao().deleteSharedIndexCacheRow(existing.id)
                }
                db.recordingDao().upsert(recording)
            }
            compose.setContent {
                val model = viewModel<MainViewModel>()
                LaunchedEffect(model) {
                    model.configureDeviceFormFactor(isTv = true, pipSupported = false)
                    model.finishOnboarding()
                    model.selectSection(NavSection.RECORDINGS)
                }
                DialbirdRootApp(viewModel = model)
            }

            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithText("Saved Smoke Game", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Saved Smoke Game", substring = true).performScrollTo().assertIsDisplayed()
            // Collapse the overlaid TvNavigationRail by moving focus into RecordingsScreen first.
            val playButton = compose.onAllNodes(hasText("Play") and hasClickAction())[0]
            playButton.performScrollTo().requestFocus()
            compose.waitForIdle()
            playButton.performClick()

            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodes(hasAnyAncestor(isDialog()) and hasText("Close"))
                    .fetchSemanticsNodes().isNotEmpty()
            }

            compose.onNode(hasAnyAncestor(isDialog()) and hasText("Saved Smoke Game")).assertIsDisplayed()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("Start Over")).assertExists()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("-15s")).assertExists()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("+15s")).assertExists()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("1/2")).assertExists()
            compose.onNode(hasAnyAncestor(isDialog()) and hasContentDescription("Next part (2 of 2)")).assertExists()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("1.0x")).assertExists()
            compose.onNode(
                hasAnyAncestor(isDialog()) and (hasText("Pause") or hasText("Play")),
            ).assertExists()

            // Exercise transport OSD actions on the unified Compose player overlay.
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("+15s")).performClick()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("1.0x")).performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodes(hasAnyAncestor(isDialog()) and hasText("1.5x"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("1.5x")).performClick()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("1.5x")).assertExists()

            compose.onNode(hasAnyAncestor(isDialog()) and hasText("Close")).performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithText("Saved Smoke Game", substring = true).assertExists()
        } finally {
            runBlocking {
                RecordingScheduler.remove(context, recording)
            }
        }
    }
}
