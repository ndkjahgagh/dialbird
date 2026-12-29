package com.dialbird.app.ui

import android.content.Context
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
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
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.directory
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeFalse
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
        val uniqueTitle = "Saved Smoke Game ${recId.take(8)}"
        val recording = Recording(
            id = recId,
            channelId = "ch-osd-smoke",
            sourceId = "src-osd-smoke",
            channelTitle = "Example Sports HD",
            groupKey = "Sports",
            feedKey = "feed-osd",
            title = uniqueTitle,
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
            // Never wipe pre-existing user recordings on real devices (APP-P1-14): insert only our
            // uniquely named fixture row and remove only that row in finally.
            runBlocking {
                db.recordingDao().upsert(recording)
            }
            ModuleGatingPolicy.persistModules(
                AndroidSharedPreferencesStore(context.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)),
                EnabledAppModules(iptvLive = true, sportsHub = true, dvrRecordings = true),
                configured = true,
            )
            var activeModel: MainViewModel? = null
            compose.setTvContent {
                val model = viewModel<MainViewModel>()
                activeModel = model
                LaunchedEffect(model) {
                    model.configureDeviceFormFactor(isTv = true, pipSupported = false)
                    model.finishOnboarding()
                }
                DialbirdRootApp(viewModel = model)
            }

            // Startup can still choose the initial section after finishing onboarding.
            // Navigate through the real store only once startup navigation has settled.
            compose.waitUntil(timeoutMillis = 10_000) {
                activeModel?.let { it.uiState.value.onboardingCompleted && !it.store.isBackgroundInitActive } == true
            }
            val model = requireNotNull(activeModel)
            // Handle leftover multi-profile picker or retained-fixture lock UI cleanly (matches AdaptiveUiTest / LivePictureInPictureDeviceTest).
            val ordinaryProfile = hasText("Ordinary") and hasClickAction() and hasAnyAncestor(isDialog())
            if (model.uiState.value.isProfileSelectionRequired &&
                compose.onAllNodes(ordinaryProfile).fetchSemanticsNodes().isNotEmpty()
            ) {
                compose.onNode(ordinaryProfile).performScrollTo().performClick()
                compose.waitUntil(timeoutMillis = 5_000) {
                    !model.uiState.value.isProfileSelectionRequired && !model.uiState.value.isProfilePickerVisible
                }
            } else if (model.uiState.value.isProfilePickerVisible && !model.uiState.value.isProfileSelectionRequired) {
                compose.runOnUiThread { model.store.dismissProfilePicker() }
                compose.waitUntil(timeoutMillis = 5_000) { !model.uiState.value.isProfilePickerVisible }
            }
            val settled = model.uiState.value
            assumeFalse(
                "Saved recording UI test requires an unlocked non-Kids profile",
                settled.isProfileSelectionRequired || settled.activeProfile.isKidsProfile || settled.parent.restricted,
            )
            compose.runOnUiThread { model.selectSection(NavSection.RECORDINGS) }
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodesWithText(uniqueTitle, substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(uniqueTitle, substring = true).performScrollTo().assertIsDisplayed()
            // Target the Play action specifically for our inserted recording rather than wiping other rows.
            val playButton = compose.onAllNodes(
                hasText("Play") and hasClickAction() and hasAnySibling(hasText(uniqueTitle, substring = true)),
            )[0]
            playButton.performScrollTo().requestFocus()
            compose.waitForIdle()
            playButton.performClick()

            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodes(hasAnyAncestor(isDialog()) and hasText("Close"))
                    .fetchSemanticsNodes().isNotEmpty()
            }

            compose.onNode(hasAnyAncestor(isDialog()) and hasText(uniqueTitle)).assertIsDisplayed()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("Start Over")).assertExists()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("-15s")).assertExists()
            compose.onNode(hasAnyAncestor(isDialog()) and hasText("+15s")).assertExists()
            // The dialog shell appears before playlist preparation. Pause before
            // checking positions since either one-second fixture can already have ended.
            val withinPlayer = hasAnyAncestor(isDialog())
            val next = withinPlayer and hasContentDescription("Next part (2 of 2)")
            val previous = withinPlayer and hasContentDescription("Previous part (1 of 2)")
            val pause = withinPlayer and hasText("Pause")
            compose.waitUntil(timeoutMillis = 10_000L) {
                compose.onAllNodes(next).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(pause or (withinPlayer and hasText("2/2"))).fetchSemanticsNodes().isNotEmpty()
            }
            if (compose.onAllNodes(pause).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNode(pause).performClick()
            }
            fun awaitPart(label: String) {
                compose.waitUntil(timeoutMillis = 5_000L) {
                    compose.onAllNodes(withinPlayer and hasText(label)).fetchSemanticsNodes().isNotEmpty()
                }
            }
            awaitPart("Play")
            if (compose.onAllNodes(withinPlayer and hasText("2/2")).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNode(previous).performClick()
            }
            awaitPart("1/2")
            compose.onNode(next).performClick()
            awaitPart("2/2")
            compose.onNode(previous).performClick()
            awaitPart("1/2")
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
            compose.onNodeWithText(uniqueTitle, substring = true).assertExists()
        } finally {
            runBlocking {
                RecordingScheduler.remove(context, recording)
            }
        }
    }
}
