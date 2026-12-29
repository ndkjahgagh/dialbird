package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.ui.browse.BrowseGroupsAndOrderDialog
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class BrowseDelayedGroupOrderTest {
    private fun whileWriterIsBusy(database: DialbirdDatabase, block: () -> Unit) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writer = CoroutineScope(Dispatchers.IO).async {
            database.runInWriteTransaction {
                entered.complete(Unit)
                withTimeout(15_000L) { release.await() }
            }
        }
        try {
            runBlocking { withTimeout(5_000L) { entered.await() } }
            block()
        } finally {
            release.complete(Unit)
            runBlocking { withTimeout(5_000L) { writer.await() } }
        }
    }

    @Test
    fun movingThenHidingABelowFoldGroupMaintainsFocusThroughDelayedRoomWrites() =
        runDesktopComposeUiTest(width = 740, height = 540) {
            val groups = List(24) { "Station area " + it.toString().padStart(2, '0') }
            val channels = groups.mapIndexed { i, group ->
                ChannelEntity(
                    channelId = "station-$i", sourceId = "src-ui", title = "Station $i",
                    rawGroup = group, bucket = group, visibility = "visible",
                    streamRef = "https://example.invalid/$i.ts",
                )
            }
            lateinit var database: DialbirdDatabase
            withTestDialbirdStore(channels, isTvDevice = true, seedDb = { database = it }) { store, _ ->
                val initial = store.uiState.value.buckets
                val target = initial[12]
                val move = "Move $target down"
                val toggle = "Show $target"
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        CompositionLocalProvider(LocalIsTvDevice provides true) {
                            BrowseGroupsAndOrderDialog(
                                state = store.uiState.collectAsState().value,
                                viewModel = store,
                                reorderGroupName = null,
                                onChangeReorderGroup = {},
                                onDismiss = {},
                            )
                        }
                    }
                }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodes(hasContentDescription("Move ${initial.first()} down")).fetchSemanticsNodes().isNotEmpty()
                }
                onNode(hasScrollToIndexAction()).performScrollToIndex(12)
                onNodeWithContentDescription(move).requestFocus()
                whileWriterIsBusy(database) {
                    onNodeWithContentDescription(move).assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                    mainClock.advanceTimeBy(300L)
                    onNodeWithContentDescription(move).assertIsDisplayed().assertIsFocused()
                    assertEquals(12, store.uiState.value.buckets.indexOf(target))
                }
                waitUntil(timeoutMillis = 5_000) {
                    store.uiState.value.buckets.indexOf(target) == 13 &&
                        onAllNodes(hasContentDescription(move) and isFocused()).fetchSemanticsNodes().isNotEmpty()
                }
                val savedOrder = runBlocking { database.groupPrefDao().getAll() }
                assertEquals(13, savedOrder.single { it.groupKey == target }.sortOrder)
                onNodeWithContentDescription(toggle).requestFocus()
                whileWriterIsBusy(database) {
                    onNodeWithContentDescription(toggle).performClick()
                    mainClock.advanceTimeBy(300L)
                    onNodeWithContentDescription(toggle).assertIsDisplayed().assertIsFocused()
                }
                waitUntil(timeoutMillis = 5_000) {
                    target !in store.uiState.value.buckets &&
                        onAllNodes(hasContentDescription(toggle) and isFocused()).fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithContentDescription(toggle).assertIsDisplayed()
                val saved = runBlocking { database.groupPrefDao().getAll() }.single { it.groupKey == target }
                assertTrue(saved.hidden)
                assertEquals(13, saved.sortOrder)
            }
        }
}
