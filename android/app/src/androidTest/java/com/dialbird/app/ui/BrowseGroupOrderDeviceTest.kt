package com.dialbird.app.ui

import android.view.KeyEvent
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.*
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.ui.browse.AllChannelsScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class BrowseGroupOrderDeviceTest : DialogStoreDeviceFixture() {
    private fun whileWriterIsBusy(checkUi: () -> Unit) = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writer = async(Dispatchers.IO) {
            database.runInWriteTransaction {
                entered.complete(Unit)
                withTimeout(30_000L) { release.await() }
            }
        }
        try {
            withTimeout(10_000L) { entered.await() }
            checkUi()
        } finally {
            release.complete(Unit)
            writer.await()
        }
    }

    @Test
    fun rapidRemoteMovesAndHideSurviveDelayedRoomPublicationAndReload() {
        // Two channels per group keep the Order button present. A transient empty
        // projection would remove this button even if the group label survived.
        seed(groups = 24, stations = 2)
        val store = loadStore(tv = true, visible = 48)
        val before = store.uiState.value.buckets
        assertEquals(24, before.size)
        val target = before[12]
        val move = hasContentDescription("Move $target down")
        val toggle = hasContentDescription("Show $target")
        val order = hasContentDescription("Reorder channels in $target")
        val first = hasContentDescription("Show ${before.first()}")
        val expected = before.toMutableList().apply { add(15, removeAt(12)) }

        mount(tv = true, fontScale = 1f) {
            AllChannelsScreen(store.uiState.collectAsState().value, store)
        }
        compose.onNodeWithText("Groups").assertIsEnabled().performClick()
        compose.waitUntil(10_000L) { compose.onAllNodes(first).fetchSemanticsNodes().isNotEmpty() }
        val list = hasScrollToIndexAction() and hasAnyAncestor(isDialog())
        compose.onNode(list).performScrollToIndex(12)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
        compose.onNode(move).requestFocus().assertIsFocused()
        whileWriterIsBusy {
            repeat(3) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER) }
            repeat(4) {
                compose.mainClock.advanceTimeByFrame()
                compose.onNode(move).assertIsDisplayed().assertIsFocused()
                compose.onNode(order).assertIsDisplayed()
                compose.onNode(first).assertIsNotDisplayed()
                assertEquals(before, store.uiState.value.buckets)
            }
        }
        compose.waitUntil(15_000L) {
            store.uiState.value.buckets == expected &&
                compose.onAllNodes(move and isFocused()).fetchSemanticsNodes().isNotEmpty() &&
                compose.onNode(move).isDisplayed()
        }
        compose.onNode(move).assertIsDisplayed().assertIsFocused()
        compose.onNode(first).assertIsNotDisplayed()
        compose.onNode(order).assertIsDisplayed()
        // On a compact phone the switch wraps to the START of the next
        // line. Traverse to the next control there, and use Right on the TV.
        val moveBounds = compose.onNode(move).fetchSemanticsNode().boundsInRoot
        val switchBounds = compose.onNode(toggle).fetchSemanticsNode().boundsInRoot
        val nextKey = if (switchBounds.left < moveBounds.left) KeyEvent.KEYCODE_TAB else KeyEvent.KEYCODE_DPAD_RIGHT
        instrumentation.sendKeyDownUpSync(nextKey)
        compose.onNode(toggle).assertIsFocused().assertIsOn()
        whileWriterIsBusy {
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.mainClock.advanceTimeBy(160)
            compose.onNode(toggle).assertIsDisplayed().assertIsFocused().assertIsOn()
            compose.onNode(first).assertIsNotDisplayed()
            assertEquals(expected, store.uiState.value.buckets)
        }
        compose.waitUntil(15_000L) {
            target !in store.uiState.value.buckets &&
                compose.onAllNodes(toggle and isFocused() and isOff()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(toggle).assertIsDisplayed().assertIsFocused().assertIsOff()
        compose.onNode(first).assertIsNotDisplayed()
        val persisted = runBlocking { database.groupPrefDao().getAll() }
        assertEquals(expected, persisted.sortedBy { it.sortOrder }.map { it.groupKey })
        val hidden = persisted.single { it.groupKey == target }
        assertTrue(hidden.hidden)
        assertEquals(15, hidden.sortOrder)

        // Rebuild the catalog through a fresh store, with only Room in common.
        val reloaded = loadStore(tv = true, visible = 46).uiState.value
        assertEquals(expected - target, reloaded.buckets)
        assertTrue(reloaded.groupPrefs.getValue(target).hidden)
        assertEquals(15, reloaded.groupPrefs.getValue(target).sortOrder)
    }
}
