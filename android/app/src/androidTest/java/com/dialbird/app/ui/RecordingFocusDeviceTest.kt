package com.dialbird.app.ui

import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.ui.recording.RecordingsScreen
import com.dialbird.app.vm.core.DvrPlatform
import com.dialbird.app.vm.core.JvmDvrPlatform
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Delays and rejects synthetic DVR operations without touching device storage or alarms. */
class RecordingFocusDeviceTest : DialogStoreDeviceFixture() {
    private val dialog = hasAnyAncestor(isDialog())
    private val library = hasScrollToIndexAction() and !dialog
    private val item = Recording(
        id = "focus-recording", sourceId = "fixture", channelId = "station-0",
        title = "Last match", channelTitle = "Station 0", feedKey = "station-0",
        groupKey = "Station area 00", startMs = 1_700_000_000_000L, endMs = 1_700_000_120_000L,
        status = Recording.COMPLETE,
    )

    private fun load(platform: DvrPlatform): DialbirdStore {
        seed(groups = 1)
        runBlocking { database.recordingDao().upsert(item) }
        val store = loadStore(tv = true, visible = 1, dvr = platform)
        runBlocking {
            withTimeout(10_000L) { store.uiState.first { item in it.recordings } }
        }
        return store
    }

    private fun open(store: DialbirdStore) {
        mount(tv = true, fontScale = 1.3f) {
            RecordingsScreen(store.uiState.collectAsState().value, store, TimeZone.getTimeZone("UTC"))
        }
        ensureNonTouchMode()
    }

    private fun ensureNonTouchMode() {
        compose.waitForIdle()
        val inTouchMode = compose.runOnIdle { compose.activity.window.decorView.isInTouchMode }
        if (inTouchMode) {
            // Phone emulators boot in touch mode, where non-text buttons ignore requestFocus().
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            compose.waitForIdle()
        }
    }

    private fun button(label: String) = hasText(label) and hasClickAction()

    private fun awaitNode(target: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntil(8_000L) { compose.onAllNodes(target).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNode(target)
    }

    private fun press(target: SemanticsMatcher) {
        ensureNonTouchMode()
        awaitNode(target).requestFocus().assertIsFocused().assertIsDisplayed().assertIsEnabled()
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
    }

    private fun assertLibraryFocus(operation: String) {
        compose.onNode(isDialog()).assertDoesNotExist()
        val focus = isFocused() and hasClickAction() and isEnabled() and !dialog
        awaitNode(focus).assertIsDisplayed().assertIsFocused()
        instrumentation.sendStatus(2, Bundle().apply { putString("recordingFocus", operation) })
    }

    @Test
    fun delayedPermanentDeletionKeepsAnAttachedActionFocused() {
        val requested = CompletableDeferred<Recording>()
        val permit = CompletableDeferred<Unit>()
        val store = load(object : DvrPlatform by JvmDvrPlatform(InMemoryPreferencesStore()) {
            override suspend fun removeRecording(item: Recording, forceRemoveRowOnly: Boolean): RecordingRemoveResult {
                check(!forceRemoveRowOnly)
                requested.complete(item)
                permit.await()
                check(database.recordingDao().deleteIdle(item.id) == 1)
                return RecordingRemoveResult.Removed
            }
        })
        open(store)
        val more = button("More") and !dialog
        compose.onNode(library).performScrollToNode(button("Add Rule"))
        compose.onNode(library).performScrollToNode(more)
        press(more)
        awaitNode(dialog and button("Close") and isFocused()).assertIsDisplayed()
        press(dialog and button("Delete permanently"))
        awaitNode(dialog and button("Keep") and isFocused()).assertIsDisplayed()
        press(dialog and button("Delete permanently"))
        try {
            assertEquals(item, runBlocking { withTimeout(8_000L) { requested.await() } })
            // The confirmation has already returned focus to the row when
            // the asynchronous filesystem operation eventually completes.
            awaitNode(more and isFocused()).assertIsDisplayed()
            assertEquals(item, runBlocking { database.recordingDao().find(item.id) })
        } finally {
            permit.complete(Unit)
        }
        compose.waitUntil(8_000L) {
            store.uiState.value.recordings.isEmpty() && compose.onAllNodes(more).fetchSemanticsNodes().isEmpty()
        }
        assertNull(runBlocking { database.recordingDao().find(item.id) })
        assertLibraryFocus("after delayed removal")
    }

    @Test
    fun blockedRestoreRetainsFocusUntilRetryAndThenFallsBackToClose() {
        val blocked = AtomicBoolean()
        val rejected = AtomicBoolean()
        val store = load(object : DvrPlatform by JvmDvrPlatform(InMemoryPreferencesStore()) {
            override fun hasLocalMediaParts(recording: Recording) = recording == item
            override fun isRecordingDeleting(recordingId: String): Boolean {
                if (recordingId != item.id || !blocked.get()) return false
                rejected.set(true)
                return true
            }
        })
        val owner = store.uiState.value.activeProfile.id
        assertTrue(runBlocking { store.dvr.setLocalTrashed(store.prefs, owner, item, true) })
        open(store)
        val trash = button("Trash") and !dialog
        awaitNode(trash and isEnabled())
        press(trash)
        awaitNode(dialog and button("Close") and isFocused()).assertIsDisplayed()
        val restore = dialog and button("Restore")
        compose.onNode(dialog and hasScrollToIndexAction()).performScrollToNode(restore)
        blocked.set(true)
        press(restore)
        compose.waitUntil(8_000L) { rejected.get() }
        assertEquals(setOf(item.id), store.dvr.trashedIds(store.prefs, owner))
        compose.onNode(restore).assertIsFocused().assertIsDisplayed()
        blocked.set(false)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(8_000L) {
            store.dvr.trashedIds(store.prefs, owner).isEmpty() &&
                compose.onAllNodes(restore).fetchSemanticsNodes().isEmpty()
        }
        awaitNode(dialog and button("Close") and isFocused()).assertIsDisplayed()
        compose.onNode(dialog and hasScrollToIndexAction()).performScrollToNode(hasText("Trash is empty."))
        compose.onNode(dialog and hasText("Trash is empty.")).assertIsDisplayed()
        compose.onNode(dialog and button("Close")).assertIsFocused()
        assertTrue(store.dvr.trashedIds(store.prefs, owner).isEmpty())
        assertEquals(item, runBlocking { database.recordingDao().find(item.id) })
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.waitUntil(8_000L) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        compose.onNode(trash).assertIsNotEnabled()
        assertLibraryFocus("after final restore and dismissal")
    }
}
