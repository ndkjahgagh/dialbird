package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class HomeWorkCopyLinkTest {
    @Test
    fun simpleTvCanLinkTwoSeparateCopiesFromContinueWatching() = linkFromHome(simple = true)

    @Test
    fun regularHomeCanLinkTwoSeparateCopiesFromNonHeroCard() = linkFromHome(simple = false)

    private fun linkFromHome(simple: Boolean) {
        val now = System.currentTimeMillis()
        fun progress(id: String, title: String, updated: Long) = PlaybackProgressEntity(
            itemKey = "vod:$id", itemType = "vod", itemId = id, title = title,
            positionMs = 120_000L, durationMs = 600_000L, updatedAtEpochMs = updated,
        )
        val first = progress("first", "The Crossing", now)
        val second = progress("second", "The Crossing Extended", now - 1_000L)
        val link = runBlocking { getString(Res.string.work_copies_link_another_btn) }
        val confirm = runBlocking { getString(Res.string.work_copies_link_confirm_btn) }
        withTestDialbirdStore(
            channels = emptyList(),
            isTvDevice = simple,
            startForeground = true,
            seedDb = { db ->
                db.playbackProgressDao().upsert(first)
                db.playbackProgressDao().upsert(second)
            },
        ) { store, engine ->
            runDesktopComposeUiTest(width = 1280, height = 920) {
                waitUntil(timeoutMillis = 5_000) { store.uiState.value.unifiedContinueWatching.size == 2 }
                // Exercise the real override store and the isolated -> manual group transition.
                runBlocking { store.ungroupWorkCopy(second.itemKey) }
                waitUntil(timeoutMillis = 5_000) {
                    val groups = store.uiState.value.unifiedWorkCopyGroups
                    groups.size == 2 && groups.any { it.workGroupKey == "isolated:${second.itemKey}" }
                }
                setContent {
                    CompositionLocalProvider(
                        LocalIsTvDevice provides simple,
                        LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                    ) {
                        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                            ProvidePlatformBackHost {
                                WatchNowHomeScreen(
                                    state = store.uiState.collectAsState().value.copy(simpleTvMode = simple),
                                    viewModel = store,
                                    entryFocus = remember { FocusRequester() },
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                val action = onNodeWithContentDescription("$link, ${second.title}").assertIsDisplayed()
                if (simple) {
                    action.requestFocus()
                    action.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                } else {
                    action.performClick()
                }
                onNodeWithText(link).assertIsDisplayed().performClick()
                onNodeWithText(confirm).assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 5_000) {
                    store.uiState.value.unifiedWorkCopyGroups.singleOrNull()?.hasMultipleCopies == true
                }
                val merged = store.uiState.value.unifiedWorkCopyGroups.single()
                assertEquals("manual:${second.itemKey}", merged.workGroupKey)
                assertEquals(setOf(first.itemKey, second.itemKey), merged.copies.map { it.copyKey }.toSet())
                assertTrue(engine.openedUrls.isEmpty())
            }
        }
    }
}
