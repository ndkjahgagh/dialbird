package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.recording.forSource
import com.dialbird.app.ui.guide.TvGuideFilterBar
import com.dialbird.app.ui.recording.RecordDialog
import com.dialbird.app.ui.settings.BackupRestoreDialog
import com.dialbird.app.ui.settings.ParentRestrictions
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import java.time.LocalDate
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class RemainingUiAuditTest {
    @Composable
    private fun AuditTheme(tv: Boolean, content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalIsTvDevice provides tv,
            LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
        ) {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                DialbirdAppTheme(locale = Locale.ENGLISH) { ProvidePlatformBackHost { content() } }
            }
        }
    }

    // #49. Simulate the space remaining above a landscape keyboard. The dialog
    // subtracts another 16 dp for margins. A wrapped, pinned footer used to
    // leave the fields with no height at all.
    @Test
    fun backupFormAndActionsShareAScrollRangeInShortWindows() {
        for (height in listOf(136, 196)) {
            runDesktopComposeUiTest(width = 360, height = height) {
                var saved: String? = null
                setContent {
                    AuditTheme(tv = false) {
                        BackupRestoreDialog(
                            onExportBackup = { _, _ -> error("Unexpected export") },
                            onImportBackup = { _, _ -> error("Unexpected import") },
                            onDismiss = {},
                            rememberSaveLauncher = { _ -> { _, text -> saved = text } },
                            rememberOpenLauncher = { _, _ -> { _ -> } },
                        )
                    }
                }
                val field = hasSetTextAction() and hasText("Backup JSON")
                val save = hasText("Save .json file")
                val body = onNode(hasScrollAction() and hasAnyDescendant(field) and hasAnyDescendant(save))
                body.assertIsDisplayed()
                assertTrue(body.fetchSemanticsNode().boundsInWindow.height > 0f)
                val json = """{"version":1}"""
                onNode(field).performScrollTo().assertIsDisplayed().performTextReplacement(json)
                waitUntil(timeoutMillis = 5_000L) {
                    onAllNodes(save and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                onNode(save).performScrollTo().assertIsDisplayed().performClick()
                runOnIdle { assertEquals(json, saved) }
                onNodeWithText("Export settings").performScrollTo().assertIsDisplayed()
            }
        }
    }

    @Composable
    private fun GuideBar(store: DialbirdStore) {
        val state by store.uiState.collectAsState()
        var compact by remember { mutableStateOf(false) }
        TvGuideFilterBar(
            state = state,
            viewModel = store,
            allChannelsCount = 1,
            favoriteChannelsCount = 0,
            offlineCount = 0,
            distinctBuckets = listOf("Local sports"),
            showFavoritesOnly = state.tvGuideFavoritesOnly,
            showReplaysOnly = state.tvGuideReplaysOnly,
            replaysLocked = false,
            canChooseDensity = true,
            compactGuide = compact,
            showGuideSearch = false,
            showGroupsDialog = false,
            dateJumpFocus = remember { FocusRequester() },
            searchBtnFocusRequester = remember { FocusRequester() },
            filterBarEntryFocusRequester = remember { FocusRequester() },
            onFocusBelowFilterBar = { false },
            shortWindow = false,
            onShowHealth = {},
            onJumpNow = {},
            onOpenDateJump = null,
            onToggleCompactGuide = { compact = !compact },
            onToggleViewMode = {},
            onOpenSearch = {},
            onOpenGroups = {},
        )
    }

    // #84
    @Test
    fun replaysKeepTheSelectedGroupVisibleAndCountBothFiltersWhenFolded() {
        val channel = ChannelEntity("local", "src-ui", "https://example.invalid/live", title = "Match", bucket = "Local sports")
        withTestDialbirdStore(listOf(channel), isTvDevice = true) { store, _ ->
            runDesktopComposeUiTest(width = 1600, height = 540) {
                setContent { AuditTheme(tv = true) { GuideBar(store) } }
                val group = onNodeWithText(channel.bucket)
                val replays = onNodeWithText("Replays")
                group.performClick()
                group.assertIsSelected()
                replays.performClick()
                replays.assertIsSelected()
                group.assertIsSelected()
                onNodeWithText("Hide preview").performClick()
                onNodeWithText("Filters (2)").performClick()
                group.assertIsSelected()
                replays.assertIsSelected().performClick()
                onNodeWithText("Filters (1)").assertIsDisplayed()
                group.assertIsSelected()
            }
        }
    }

    // #86
    @Test
    fun leapDayYearChangeStoresTheClampBeforeTheNextDayPress() {
        for ((action, year) in listOf("Increase" to 2029, "Decrease" to 2027)) {
            runDesktopComposeUiTest(width = 960, height = 720) {
                var chosen: LocalDate? = null
                setContent {
                    AuditTheme(tv = true) {
                        DialbirdDatePickerDialog(
                            initialDate = LocalDate.of(2028, 2, 29),
                            onDateSelected = { chosen = it },
                            onDismiss = {},
                        )
                    }
                }
                onNodeWithText("29").assertIsDisplayed()
                onNodeWithContentDescription("$action Year").performClick()
                onNodeWithText(year.toString()).assertIsDisplayed()
                onNodeWithText("28").assertIsDisplayed()
                onNodeWithContentDescription("Decrease Day").performClick()
                onNodeWithText("27").assertIsDisplayed()
                onNodeWithText("Confirm").performClick()
                runOnIdle { assertEquals(LocalDate.of(year, 2, 27), chosen) }
            }
        }
    }

    // #87. Exercise LazyColumn's real item keys. The same identifier is used by
    // the fixed heading, a user group and a channel with a distinct lock state.
    @Test
    fun parentalHeaderGroupAndChannelCanShareTheSameRawIdentifier() {
        val key = "parent_intro"
        val channel = ChannelEntity(key, "src-ui", "https://example.invalid/live", title = "Local news")
        withTestDialbirdStore(listOf(channel)) { store, _ ->
            val state = store.uiState.value.let {
                it.copy(
                    parent = it.parent.copy(enabled = true, unlocked = true, groups = setOf(key)),
                    allEnabledChannels = listOf(channel),
                    channelPrefs = mapOf(key to ChannelPrefEntity(key, customGroup = key)),
                )
            }
            runDesktopComposeUiTest(width = 1280, height = 1200) {
                setContent { AuditTheme(tv = false) { ParentRestrictions(state, store, onClose = {}) } }
                val group = "Locked · $key"
                val row = "Allowed · ${channel.title}"
                fun awaitRow(text: String) {
                    waitUntil(timeoutMillis = 5_000L) {
                        onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
                    }
                }
                awaitRow(group)
                onNodeWithText(group).assertIsDisplayed().assertIsSelected()
                onNodeWithText("Channels").performClick()
                awaitRow(row)
                onNodeWithText(row).assertIsDisplayed().assertIsNotSelected()
                onNodeWithText("Groups").performClick()
                awaitRow(group)
                onNodeWithText(group).assertIsSelected()
            }
        }
    }

    // #91. A future guide programme with a five-minute lead begins now.
    @Test
    fun paddedScheduleWarnsBeforeInterruptingAndChangingPaddingRevokesConfirmation() {
        val channel = ChannelEntity("match", "src-ui", "https://example.invalid/live", title = "Sports")
        withTestDialbirdStore(listOf(channel), isTvDevice = true, maxMultiViewSlots = 1) { store, _ ->
            val state = store.uiState.value
            val quota = ProviderQuota.forSource(channel.sourceId, state.sources, state.multiViewBudget.accountBySource)
            val viewer = Any()
            var paused = false
            try {
                assertTrue(StreamCapacity.device.watch(viewer, quota) { paused = true })
                assertTrue(store.recordingWillInterruptViewing(channel))
                val start = System.currentTimeMillis() / 1000L + 180L
                runDesktopComposeUiTest(width = 1280, height = 960) {
                    setContent {
                        AuditTheme(tv = true) {
                            RecordDialog(
                                channel = channel,
                                programTitle = "League match",
                                startSec = start,
                                endSec = start + 3600L,
                                zone = TimeZone.getTimeZone("UTC"),
                                viewModel = store,
                                onDismiss = { error("Recording must not be submitted") },
                            )
                        }
                    }
                    fun setPrePadding(minutes: Int) {
                        onNodeWithContentDescription("Pre-padding (start early): $minutes min").performClick()
                    }
                    val schedule = onNodeWithText("Schedule")
                    val warning = onNodeWithText("will stop a live view", substring = true)
                    val stop = onNodeWithText("Stop watching and record")
                    setPrePadding(5)
                    schedule.performClick()
                    warning.assertIsDisplayed()
                    stop.assertIsDisplayed()
                    schedule.assertDoesNotExist()
                    onNodeWithText("Keep watching").assertIsDisplayed()
                    setPrePadding(0)
                    schedule.assertIsDisplayed()
                    stop.assertDoesNotExist()
                    warning.assertDoesNotExist()
                    setPrePadding(5)
                    schedule.performClick()
                    stop.assertIsDisplayed()
                    assertFalse(paused)
                    assertTrue(StreamCapacity.device.owns(viewer))
                }
            } finally {
                StreamCapacity.device.release(viewer)
            }
        }
    }

    // #100. Selectable pills draw a check mark and expose selection semantics.
    @Test
    fun guidePreviewAnnouncesAnActionButtonInBothDirections() {
        withTestDialbirdStore(emptyList(), isTvDevice = true) { store, _ ->
            runDesktopComposeUiTest(width = 960, height = 540) {
                setContent { AuditTheme(tv = true) { GuideBar(store) } }
                fun previewButton(label: String) = onNodeWithText(label)
                    .assertIsDisplayed()
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                    .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
                    .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ToggleableState))
                previewButton("Hide preview").performClick()
                onNodeWithText("Hide preview").assertDoesNotExist()
                previewButton("Show preview").performClick()
                previewButton("Hide preview")
            }
        }
    }
}
