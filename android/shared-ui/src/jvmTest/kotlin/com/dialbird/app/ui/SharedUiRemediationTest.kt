package com.dialbird.app.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.MainUiState
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.SyncParentalRelaxation
import com.dialbird.app.data.config.SyncParentalRelaxationKind
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.PlatformI18n
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackFailureCategory
import com.dialbird.app.player.PlaybackRecoveryHint
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.ui.browse.effectiveChannelGroup
import com.dialbird.app.ui.browse.DirectoryFilterKey
import com.dialbird.app.ui.browse.filterDirectoryChannels
import com.dialbird.app.ui.guide.ChannelGuideRow
import com.dialbird.app.ui.guide.buildTimelineCells
import com.dialbird.app.ui.guide.findTimelineFocusTransferIndex
import com.dialbird.app.ui.player.GoBackToCatchupDialog
import com.dialbird.app.ui.player.PlayerSkipSegmentOverlay
import com.dialbird.app.ui.player.resolveRecoveryReasonRes
import com.dialbird.app.ui.player.resolveStatsSubtitleRendererLabel
import com.dialbird.app.ui.settings.UserSyncDrafts
import com.dialbird.app.ui.settings.UserSyncSettingsCard
import com.dialbird.app.ui.settings.rememberUserSyncDrafts
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.resolveChannelLogoPlateColor
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.a11y_next_part
import com.dialbird.shared.ui.generated.resources.a11y_previous_part
import com.dialbird.shared.ui.generated.resources.common_off
import com.dialbird.shared.ui.generated.resources.common_confirm
import com.dialbird.shared.ui.generated.resources.common_dismiss
import com.dialbird.shared.ui.generated.resources.parental_pin_label
import com.dialbird.shared.ui.generated.resources.sync_review_title
import com.dialbird.shared.ui.generated.resources.common_offline
import com.dialbird.shared.ui.generated.resources.player_lookback_15m
import com.dialbird.shared.ui.generated.resources.player_lookback_1h
import com.dialbird.shared.ui.generated.resources.player_lookback_2h
import com.dialbird.shared.ui.generated.resources.player_lookback_30m
import com.dialbird.shared.ui.generated.resources.player_lookback_3h
import com.dialbird.shared.ui.generated.resources.player_lookback_6h
import com.dialbird.shared.ui.generated.resources.player_recovery_reason_http_456
import com.dialbird.shared.ui.generated.resources.player_skip_credits
import com.dialbird.shared.ui.generated.resources.player_skip_intro
import com.dialbird.shared.ui.generated.resources.profiles_kids_exit_pin_title
import com.dialbird.shared.ui.generated.resources.profiles_picker_title
import com.dialbird.shared.ui.generated.resources.settings_user_sync_backend_webdav
import com.dialbird.shared.ui.generated.resources.settings_user_sync_now_btn
import com.dialbird.shared.ui.generated.resources.settings_user_sync_save_btn
import com.dialbird.shared.ui.generated.resources.settings_user_sync_subtitle
import com.dialbird.shared.ui.generated.resources.settings_user_sync_test_btn
import com.dialbird.shared.ui.generated.resources.settings_user_sync_title
import com.dialbird.shared.ui.generated.resources.settings_user_sync_webdav_pass_label
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalTestApi::class)
class SharedUiRemediationTest {

    // Escape key-downs that dismiss a test dialog never reach a key-up handler in these hostless tests; release
    // the process-wide JVM key-repeat state so later tests do not see the next Escape as a repeat.
    @After
    fun releaseTrackedKeys() {
        resetJvmKeyRepeatState()
    }

    @Test
    fun desktopAdaptiveDialogEscapeDispatchesPlatformBackHandlerBeforeDismiss() = runComposeUiTest {
        var outerBackCount = 0
        var nestedStep by mutableIntStateOf(1)
        var dialogOpen by mutableStateOf(true)
        var dismissCount = 0

        setContent {
            ProvidePlatformBackHost {
                Box(Modifier.size(800.dp, 600.dp).dialbirdPlatformBackDispatch()) {
                    PlatformBackHandler(enabled = true) { outerBackCount++ }
                    if (dialogOpen) {
                        AdaptiveDialog(
                            onDismissRequest = {
                                dismissCount++
                                dialogOpen = false
                            },
                        ) {
                            val btnFocus = remember { FocusRequester() }
                            PlatformBackHandler(enabled = nestedStep > 0) {
                                nestedStep = 0
                            }
                            Button(
                                onClick = {},
                                modifier = Modifier
                                    .testTag("dialog_inner_btn")
                                    .focusRequester(btnFocus)
                                    .focusable(),
                            ) {
                                Text("Step $nestedStep")
                            }
                            androidx.compose.runtime.LaunchedEffect(Unit) {
                                runCatching { btnFocus.requestFocus() }
                            }
                        }
                    }
                }
            }
        }

        waitForIdle()
        onNodeWithTag("dialog_inner_btn").performKeyInput {
            pressKey(Key.Escape)
        }
        waitForIdle()

        assertEquals("Nested PlatformBackHandler should handle first Escape", 0, nestedStep)
        assertEquals("Dialog should stay open when nested back handler consumes Escape", 0, dismissCount)
        assertEquals("Outer PlatformBackHandler must not fire from inside dialog", 0, outerBackCount)
        assertTrue(dialogOpen)

        onNodeWithTag("dialog_inner_btn").performKeyInput {
            pressKey(Key.Escape)
        }
        waitForIdle()

        assertEquals("Second Escape with no enabled dialog handler should dismiss dialog", 1, dismissCount)
        assertFalse(dialogOpen)
        assertEquals("Outer PlatformBackHandler must remain untouched", 0, outerBackCount)
    }

    @Test
    fun channelLogoPlateColorAdaptsToLightThemeAndDarkOverlays() {
        val lightPlate = resolveChannelLogoPlateColor(CinemaGlassLightPalette, onVideoOverlay = false)
        assertEquals(CinemaGlassLightPalette.pillIdle, lightPlate)
        assertNotEquals(Color(0xFF161F1C), lightPlate)

        val darkPlate = resolveChannelLogoPlateColor(CinemaGlassDarkPalette, onVideoOverlay = false)
        assertEquals(CinemaGlassDarkPalette.pillIdle, darkPlate)

        val overlayPlate = resolveChannelLogoPlateColor(CinemaGlassLightPalette, onVideoOverlay = true)
        assertEquals(Color(0xFF101923), overlayPlate)
    }

    @Test
    fun tvGuideEmptyPlaceholderFocusTransfersToLoadedProgramAndOfflineTagVisible() = runComposeUiTest {
        val ch = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-1",
            streamRef = "https://example.invalid/live/1.m3u8",
            title = "Channel One HD",
            bucket = "Very Long Category Name That Would Clip",
            hasCatchup = true,
            heightPx = 1080,
        )
        val emptyCells = buildTimelineCells(
            channel = ch,
            programs = emptyList(),
            windowStartSec = 1_000L,
            windowEndSec = 4_600L,
            nowSec = 1_500L,
            liveBroadcastFallback = "Live Broadcast",
            noScheduleLabel = "No schedule",
            schedulePendingLabel = "Pending",
        )
        assertEquals(listOf("empty_ch-1"), emptyCells.map { it.key })

        val prog = EpgProgramEntity(
            sourceId = "src-1",
            tvgIdLower = "ch-1",
            startEpochSec = 1_000L,
            endEpochSec = 2_800L,
            title = "Morning News",
        )
        val loadedCells = buildTimelineCells(
            channel = ch,
            programs = listOf(prog),
            windowStartSec = 1_000L,
            windowEndSec = 4_600L,
            nowSec = 1_500L,
            liveBroadcastFallback = "Live Broadcast",
            noScheduleLabel = "No schedule",
            schedulePendingLabel = "Pending",
        )
        assertEquals("p_1000_2800", loadedCells.first().key)

        val transferIdx = findTimelineFocusTransferIndex(
            cells = loadedCells,
            lostCellKey = "empty_ch-1",
            lostCellMidSec = 2_800L,
            anchorCellIndex = 0,
            channelId = "ch-1",
        )
        assertEquals(0, transferIdx)

        assertNull(
            findTimelineFocusTransferIndex(
                cells = loadedCells,
                lostCellKey = "p_1000_2800",
                lostCellMidSec = 1_900L,
                anchorCellIndex = 0,
                channelId = "ch-1",
            ),
        )
        assertNull(
            findTimelineFocusTransferIndex(
                cells = loadedCells,
                lostCellKey = null,
                lostCellMidSec = null,
                anchorCellIndex = 0,
                channelId = "ch-1",
            ),
        )

        val offlineLabel = runBlocking { getString(Res.string.common_offline) }
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                    Box(Modifier.size(width = 500.dp, height = 160.dp)) {
                        ChannelGuideRow(
                            channel = ch,
                            programs = listOf(prog),
                            nowSec = 1_500L,
                            isUnhealthy = true,
                            onClick = {},
                        )
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText(offlineLabel, substring = true).assertIsDisplayed()
    }

    @Test
    fun playerScreenHttp456MapsToProviderBlockedAndLocalizedAcrossAllSevenLocales() = runBlocking {
        val category = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = PlaybackErrorCode.UNAVAILABLE,
            httpStatusCode = 456,
            isDecoderFailure = false,
        )
        assertEquals(PlaybackFailureCategory.PROVIDER_BLOCKED, category)

        val hint = PlaybackRecoveryPolicy.resolveRecoveryHint(category, 456)
        assertEquals(PlaybackRecoveryHint.PROVIDER_HTTP_456, hint)
        assertEquals(Res.string.player_recovery_reason_http_456, resolveRecoveryReasonRes(hint))

        for (entry in PlaybackRecoveryHint.entries) {
            val res = resolveRecoveryReasonRes(entry)
            if (entry == PlaybackRecoveryHint.NONE) {
                assertNull(res)
            } else {
                assertNotNull("Expected localized string for $entry", res)
            }
        }

        val originalLocale = Locale.getDefault()
        val tags = DialbirdLocales.SUPPORTED.map { it.tag }
        assertEquals(7, tags.size)
        try {
            for (tag in tags) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                val msg456 = getString(Res.string.player_recovery_reason_http_456)
                val prevPart = getString(Res.string.a11y_previous_part, 1, 3)
                val nextPart = getString(Res.string.a11y_next_part, 2, 3)
                assertTrue("$tag 456 blank", msg456.isNotBlank())
                assertTrue("$tag 456 missing 456 code", msg456.contains("456"))
                assertTrue("$tag prevPart missing indices", prevPart.contains("1") && prevPart.contains("3"))
                assertTrue("$tag nextPart missing indices", nextPart.contains("2") && nextPart.contains("3"))
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun platformI18nAndBrowseGroupHelpersBehaveAsExpected() {
        val enDay = PlatformI18n.bestDateTimePattern("en-US", "EEEMMMd", "EEE, MMM d")
        val esDay = PlatformI18n.bestDateTimePattern("es", "EEEMMMd", "EEE, MMM d")
        val zhDay = PlatformI18n.bestDateTimePattern("zh-CN", "EEEMMMd", "EEE, MMM d")
        assertEquals("EEE, MMM d", enDay)
        assertEquals("EEE, d MMM", esDay)
        assertNotEquals(enDay, zhDay)

        val enYear = PlatformI18n.bestDateTimePattern("en-US", "yMMMd", "MMM d, yyyy")
        val zhYear = PlatformI18n.bestDateTimePattern("zh-CN", "yMMMd", "MMM d, yyyy")
        assertNotEquals(enYear, zhYear)

        val ch1 = ChannelEntity(
            channelId = "c1",
            sourceId = "s1",
            streamRef = "https://example.invalid/live/c1.m3u8",
            title = "News 1",
            bucket = "News",
        )
        val ch2 = ChannelEntity(
            channelId = "c2",
            sourceId = "s1",
            streamRef = "https://example.invalid/live/c2.m3u8",
            title = "Sports 2",
            bucket = "Sports",
        )
        val prefs = mapOf(
            "c1" to ChannelPrefEntity(channelId = "c1", customGroup = "My Custom News"),
            "c2" to ChannelPrefEntity(channelId = "c2", customGroup = "   "),
        )
        assertEquals("My Custom News", effectiveChannelGroup(ch1, prefs))
        assertEquals("Sports", effectiveChannelGroup(ch2, prefs))

        val filtered = checkNotNull(filterDirectoryChannels(
            DirectoryFilterKey(listOf(ch1, ch2), "news", setOf("c1"), setOf("c1"), favoritesOnly = true),
            mapOf("c1" to 0, "c2" to 1),
        ))
        assertEquals(listOf("c1"), filtered.channels.map { it.channelId })
    }

    @Test
    fun rememberPlatformExactAlarmSettingsLauncherUsesLatestOnUnavailable() = runComposeUiTest {
        var callback by mutableStateOf("first")
        var observed = ""
        lateinit var trigger: () -> Unit

        setContent {
            val currentLabel = callback
            trigger = rememberPlatformExactAlarmSettingsLauncher(
                onReturned = {},
                onUnavailable = { observed = currentLabel },
            )
        }

        waitForIdle()
        callback = "updated"
        waitForIdle()
        trigger()
        assertEquals("updated", observed)
    }

    @Test
    fun profilePickerDialogAutoSkipsSingleProfileAndPromptsPinOnKidsExit() = runComposeUiTest {
        val adult = UserProfileEntity(
            id = UserProfileEntity.DEFAULT_ID,
            name = "Adult",
            isKidsProfile = false,
            pinHash = "hashed-pin",
        )
        val kids = UserProfileEntity(
            id = "kids-1",
            name = "Kids Room",
            isKidsProfile = true,
        )

        var singleDismissed = false
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        ProfilePickerDialog(
                            state = MainUiState(
                                activeProfile = adult,
                                profiles = listOf(adult),
                                showProfilePicker = true,
                            ),
                            onSwitchProfile = { _, _, _ -> true },
                            onDismiss = { singleDismissed = true },
                        )
                    }
                }
            }
        }
        waitForIdle()
        assertTrue("Single-profile household should auto-skip ProfilePickerDialog", singleDismissed)
    }

    @Test
    fun profilePickerDialogPromptsPinWhenExitingKidsProfile() = runComposeUiTest {
        val adult = UserProfileEntity(
            id = UserProfileEntity.DEFAULT_ID,
            name = "Adult",
            isKidsProfile = false,
            pinHash = "hashed-pin",
        )
        val kids = UserProfileEntity(
            id = "kids-1",
            name = "Kids Room",
            isKidsProfile = true,
        )
        var switchCalls = 0
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        ProfilePickerDialog(
                            state = MainUiState(
                                activeProfile = kids,
                                profiles = listOf(adult, kids),
                                showProfilePicker = true,
                            ),
                            onSwitchProfile = { _, _, _ ->
                                switchCalls++
                                true
                            },
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        val pickerTitle = runBlocking { getString(Res.string.profiles_picker_title) }
        val unlockKidsTitle = runBlocking { getString(Res.string.profiles_kids_exit_pin_title) }
        waitForIdle()
        onNodeWithText(pickerTitle).assertIsDisplayed()
        onNodeWithText("Kids Room").assertIsDisplayed()
        onNodeWithText("Adult").assertIsDisplayed()
        onNodeWithText("Adult").performClick()
        waitForIdle()
        assertEquals("Switching out of Kids Mode must prompt for PIN before calling switch", 0, switchCalls)
        onNodeWithText(unlockKidsTitle).assertIsDisplayed()
    }

    @Test
    fun playerSkipSegmentOverlayShowsIntroAndCreditsPillsAndInvokesSkip() = runComposeUiTest {
        val skipIntroLabel = runBlocking { getString(Res.string.player_skip_intro) }
        val skipCreditsLabel = runBlocking { getString(Res.string.player_skip_credits) }
        var activeSegment by mutableStateOf<JellyfinMediaSegment?>(
            JellyfinMediaSegment(id = "seg-intro", type = MediaSegmentType.INTRO, startMs = 1_000L, endMs = 30_000L),
        )
        var skipClicks = 0
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    Box(Modifier.size(640.dp, 360.dp)) {
                        PlayerSkipSegmentOverlay(
                            segment = activeSegment,
                            showOsd = false,
                            isTvDevice = false,
                            localOsdInteractive = false,
                            restoreSurfaceFocus = null,
                            onSkipSegment = { skipClicks++ },
                        )
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText(skipIntroLabel).assertIsDisplayed()
        onNodeWithText(skipIntroLabel).performClick()
        waitForIdle()
        assertEquals(1, skipClicks)

        activeSegment = JellyfinMediaSegment(
            id = "seg-outro",
            type = MediaSegmentType.OUTRO,
            startMs = 120_000L,
            endMs = 150_000L,
        )
        waitForIdle()
        onNodeWithText(skipCreditsLabel).assertIsDisplayed()
        onNodeWithText(skipCreditsLabel).performClick()
        waitForIdle()
        assertEquals(2, skipClicks)
    }

    @Test
    fun goBackToCatchupDialogShowsLookbackPresetsAndInvokesCallback() = runComposeUiTest {
        val label15m = runBlocking { getString(Res.string.player_lookback_15m) }
        val label30m = runBlocking { getString(Res.string.player_lookback_30m) }
        val label1h = runBlocking { getString(Res.string.player_lookback_1h) }
        val label2h = runBlocking { getString(Res.string.player_lookback_2h) }
        val label3h = runBlocking { getString(Res.string.player_lookback_3h) }
        val label6h = runBlocking { getString(Res.string.player_lookback_6h) }
        var selectedStart = -1L
        var selectedMinutes = -1
        val fixedNowSec = 1_700_000_000L
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        GoBackToCatchupDialog(
                            channelTitle = "News HD",
                            nowEpochSecProvider = { fixedNowSec },
                            onSelectLookback = { startEpochSec, durationMinutes ->
                                selectedStart = startEpochSec
                                selectedMinutes = durationMinutes
                            },
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText(label15m).assertIsDisplayed()
        onNodeWithText(label30m).assertIsDisplayed()
        onNodeWithText(label1h).assertIsDisplayed()
        onNodeWithText(label2h).assertIsDisplayed()
        onNodeWithText(label3h).assertIsDisplayed()
        onNodeWithText(label6h).assertIsDisplayed()

        onNodeWithText(label2h).performClick()
        waitForIdle()
        assertEquals(120, selectedMinutes)
        assertEquals(fixedNowSec - 7_200L, selectedStart)
    }

    @Test
    fun userSyncSettingsCardDisplaysZeroCloudCopyBackendAndSyncStatus() = runComposeUiTest {
        val syncTitle = runBlocking { getString(Res.string.settings_user_sync_title) }
        val syncSubtitle = runBlocking { getString(Res.string.settings_user_sync_subtitle) }
        val webDavLabel = runBlocking { getString(Res.string.settings_user_sync_backend_webdav) }
        val testConnLabel = runBlocking { getString(Res.string.settings_user_sync_test_btn) }
        val syncNowLabel = runBlocking { getString(Res.string.settings_user_sync_now_btn) }
        var testClicks = 0
        var syncClicks = 0
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        Box(Modifier.size(960.dp, 900.dp).verticalScroll(rememberScrollState())) {
                            UserSyncSettingsCard(
                                syncConfig = UserSyncConfig(
                                    enabled = true,
                                    backend = UserSyncBackend.WEBDAV,
                                    webDavBaseUrl = "https://nas.example.invalid/dav",
                                ),
                                syncStatus = UserSyncStatus(
                                    isConfigured = true,
                                    lastSyncEpochMs = 1_700_000_000_000L,
                                    lastSyncSummary = "Synced 2 profiles",
                                    lastSyncError = null,
                                ),
                                smbDvr = SmbDvrUiState(),
                                activeTimeZone = TimeZone.getTimeZone("UTC"),
                                use24HourTime = true,
                                activeLocale = Locale.ENGLISH,
                                onConfigureSmbDvr = {},
                                onSaveSyncConfig = { _, _, _ -> true },
                                onTestConnection = { testClicks++ },
                                onSyncNow = { syncClicks++ },
                                syncPinOwner = null,
                                hasParentOrAdminPin = false,
                                onConfirmProfileSync = { _, _ -> error("No profile changes pending") },
                                onDismissProfileSync = {},
                                onClearSync = {},
                            )
                        }
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText(syncTitle).assertIsDisplayed()
        onNodeWithText(syncSubtitle).assertIsDisplayed()
        onNodeWithText(webDavLabel).assertIsDisplayed()
        onNodeWithText("Synced 2 profiles").performScrollTo().assertIsDisplayed()
        onNodeWithText(testConnLabel).performScrollTo().performClick()
        onNodeWithText(syncNowLabel).performScrollTo().performClick()
        waitForIdle()
        assertEquals(1, testClicks)
        assertEquals(1, syncClicks)
    }

    @Test
    fun protectedSyncApprovesOnlyTheDisplayedReviewAndClearsOldPinDrafts() = runComposeUiTest {
        val title = runBlocking { getString(Res.string.sync_review_title) }
        val pin = runBlocking { getString(Res.string.parental_pin_label) }
        val confirm = runBlocking { getString(Res.string.common_confirm) }
        val dismiss = runBlocking { getString(Res.string.common_dismiss) }
        val approval = mutableListOf<Pair<String?, Long>>()
        val dismissals = mutableListOf<Long>()
        var reviewId by mutableStateOf(11L)
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        Box(Modifier.size(960.dp, 900.dp).verticalScroll(rememberScrollState())) {
                            UserSyncSettingsCard(
                                syncConfig = UserSyncConfig(),
                                syncStatus = UserSyncStatus(
                                    isConfigured = true,
                                    pendingParentalReviewId = reviewId,
                                    pendingParentalRelaxations = listOf(
                                        SyncParentalRelaxation("kids", "Junior", SyncParentalRelaxationKind.DELETE_KIDS_PROFILE),
                                    ),
                                ),
                                smbDvr = SmbDvrUiState(),
                                activeTimeZone = TimeZone.getTimeZone("UTC"),
                                use24HourTime = true,
                                activeLocale = Locale.ENGLISH,
                                onConfigureSmbDvr = {},
                                onSaveSyncConfig = { _, _, _ -> false },
                                onTestConnection = {},
                                onSyncNow = { error("Approval is separate from Sync Now") },
                                syncPinOwner = null,
                                hasParentOrAdminPin = true,
                                onConfirmProfileSync = { submitted, id ->
                                    approval += submitted to id
                                    UserSyncResult.Failed("Try a different PIN")
                                },
                                onDismissProfileSync = { dismissals += it },
                                onClearSync = { error("Dismiss must leave the configuration intact") },
                            )
                        }
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText(title).performScrollTo().assertIsDisplayed()
        onNodeWithText("Junior", substring = true).performScrollTo().assertIsDisplayed()
        onNodeWithText(confirm).assertIsNotEnabled()
        onNodeWithText(pin).performScrollTo().performTextInput("4321")
        onNodeWithText(confirm).assertIsEnabled()
        runOnIdle { reviewId = 12L }
        waitForIdle()
        onNodeWithText(confirm).assertIsNotEnabled()
        onNodeWithText(pin).performScrollTo().performTextInput("0012")
        onNodeWithText(confirm).performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf("0012" to 12L), approval)
        onNodeWithText("Try a different PIN").performScrollTo().assertIsDisplayed()
        onNodeWithText(confirm).assertIsNotEnabled()
        onNodeWithText(dismiss).performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf(12L), dismissals)
    }

    @Test
    fun userSyncSettingsCardRetainsSecretDraftsUntilSaveSucceeds() = runComposeUiTest {
        val passLabel = runBlocking { getString(Res.string.settings_user_sync_webdav_pass_label) }
        val saveLabel = runBlocking { getString(Res.string.settings_user_sync_save_btn) }
        var nextSaveSucceeds = false
        val savedPasswords = mutableListOf<String?>()

        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        Box(Modifier.size(960.dp, 900.dp).verticalScroll(rememberScrollState())) {
                            UserSyncSettingsCard(
                                syncConfig = UserSyncConfig(
                                    enabled = true,
                                    backend = UserSyncBackend.WEBDAV,
                                    webDavBaseUrl = "https://nas.example.invalid/dav",
                                ),
                                syncStatus = UserSyncStatus(),
                                smbDvr = SmbDvrUiState(),
                                activeTimeZone = TimeZone.getTimeZone("UTC"),
                                use24HourTime = true,
                                activeLocale = Locale.ENGLISH,
                                onConfigureSmbDvr = {},
                                onSaveSyncConfig = { _, pass, _ ->
                                    savedPasswords += pass
                                    nextSaveSucceeds
                                },
                                onTestConnection = {},
                                onSyncNow = {},
                                syncPinOwner = null,
                                hasParentOrAdminPin = false,
                                onConfirmProfileSync = { _, _ -> error("No profile changes pending") },
                                onDismissProfileSync = {},
                                onClearSync = {},
                            )
                        }
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText(passLabel).performScrollTo().performTextInput("hunter2")
        onNodeWithText(saveLabel).performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf<String?>("hunter2"), savedPasswords)

        nextSaveSucceeds = true
        onNodeWithText(saveLabel).performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf<String?>("hunter2", "hunter2"), savedPasswords)

        onNodeWithText(saveLabel).performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf<String?>("hunter2", "hunter2", null), savedPasswords)
    }

    @Test
    fun completedSyncKeepsUnsavedDraftsAndChangedSettingsReplaceThem() = runComposeUiTest {
        var config by mutableStateOf(
            UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://nas.example.invalid/dav",
                lastSyncEpochMs = 1L,
            ),
        )
        var profile by mutableStateOf("first")
        lateinit var drafts: UserSyncDrafts
        setContent { drafts = rememberUserSyncDrafts(config, profile) }
        fun type() = runOnIdle {
            drafts.webDavUrl.value = "https://new.example.invalid/dav"
            drafts.webDavPass.value = "typed-password"
            drafts.passphrase.value = "typed-passphrase"
        }

        type()
        runOnIdle { config = config.copy(lastSyncEpochMs = 2L) }
        runOnIdle {
            assertEquals("https://new.example.invalid/dav", drafts.webDavUrl.value)
            assertEquals("typed-password", drafts.webDavPass.value)
            assertEquals("typed-passphrase", drafts.passphrase.value)
            config = config.copy(webDavBaseUrl = "https://other.example.invalid/dav")
        }
        runOnIdle {
            assertEquals("https://other.example.invalid/dav", drafts.webDavUrl.value)
            assertEquals("", drafts.webDavPass.value)
        }

        type()
        runOnIdle { profile = "second" }
        runOnIdle { assertEquals("", drafts.passphrase.value) }
    }

    @Test
    fun playerStatsTelemetryAvoidsFalseIec61937AndReportsOffWhenNoSubtitleSelected() = runComposeUiTest {
        val pcm = com.dialbird.app.player.AudioOutput.mpv("float", 2, 48000)
        assertEquals("PCM 2ch 48000Hz", pcm?.label)
        assertEquals(null, com.dialbird.app.player.AudioOutput.mpv(null, 8, 192000))

        val offLabel = runBlocking { getString(Res.string.common_off) }
        var resolvedOff = ""
        var resolvedLibass = ""
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                resolvedOff = resolveStatsSubtitleRendererLabel(
                    engineBackend = "libmpv",
                    subtitleTracks = listOf(
                        MediaTrackOption(
                            groupIndex = 0,
                            trackIndex = 0,
                            label = "Off",
                            language = "",
                            isSelected = true,
                            trackType = 3,
                            trackId = "off",
                        ),
                    ),
                    useLibassForAss = true,
                    pgsHdrBrightnessPercent = 100,
                )
                resolvedLibass = resolveStatsSubtitleRendererLabel(
                    engineBackend = "libmpv",
                    subtitleTracks = listOf(
                        MediaTrackOption(
                            groupIndex = 0,
                            trackIndex = 1,
                            label = "English",
                            language = "en",
                            isSelected = true,
                            trackType = 3,
                            trackId = "0:1",
                        ),
                    ),
                    useLibassForAss = true,
                    pgsHdrBrightnessPercent = 100,
                )
            }
        }
        waitForIdle()
        assertEquals(offLabel, resolvedOff)
        assertEquals("libass", resolvedLibass)
    }

    @Test
    fun profileAvatarBadgePreservesFullAstralEmojiGrapheme() = runComposeUiTest {
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                ProfileAvatarBadge(name = "👶 Kids", avatarColorHex = "#38BDF8")
            }
        }
        waitForIdle()
        onNodeWithText("👶").assertIsDisplayed()
    }
}
