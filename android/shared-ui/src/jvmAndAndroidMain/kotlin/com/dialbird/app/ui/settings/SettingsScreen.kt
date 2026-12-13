package com.dialbird.app.ui.settings

import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.MainUiState
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.hasServerManagedConnections
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.i18n.labelRes
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.LocalLaunchDvrFolderPicker
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.PlatformDialogWindowEffect
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.ProfileAvatarBadge
import com.dialbird.app.ui.ProfileEditorDialog
import com.dialbird.app.ui.ProfilePinPromptDialog
import com.dialbird.app.ui.ProfileSwitchPinFlow
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.ui.QrMatrixCanvas
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.requiresPinForKidsUnlock
import com.dialbird.app.ui.requiresPinForProfileSwitch
import com.dialbird.app.ui.dialbirdIsCanceled
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isConfirmKey
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.DocumentSaveOutcome
import com.dialbird.app.ui.rememberPlatformOpenTextDocumentLauncher
import com.dialbird.app.ui.rememberPlatformSaveTextDocumentLauncher
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.dialbirdSwitchColors
import com.dialbird.app.ui.theme.formatMinuteOfDay
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.shared.ui.generated.resources.*
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

private const val MAX_BACKUP_FILE_BYTES = ConfigBackupCodec.MAX_BACKUP_BYTES

/**
 * D-39: the "Tunneled Video Playback (Android TV)" toggle only applies to Android's MediaCodec path.
 * Hidden on Desktop (sdkInt == 0); shown on Android TV, and on other Android devices only while
 * the flag is already on so it can still be turned off.
 */
internal fun showTunneledPlaybackToggle(sdkInt: Int, isTvDevice: Boolean, tunneledPlayback: Boolean): Boolean =
    sdkInt > 0 && (isTvDevice || tunneledPlayback)
private val SettingsCardShape = RoundedCornerShape(16.dp)
private val SettingsInsetShape = RoundedCornerShape(10.dp)
private val SettingsSwitchRingShape = RoundedCornerShape(20.dp)
private val SettingsQuickConnectShape = RoundedCornerShape(12.dp)
private val SettingsCaptionPreviewChipShape = RoundedCornerShape(4.dp)
private val SettingsCinemaPreviewBrush = Brush.verticalGradient(
    listOf(Color(0xFF14211D), Color(0xFF0A120F), Color(0xFF070B09)),
)
private val SETTINGS_COMMERCIAL_SKIP_MODES = listOf(
    CommercialSkipMode.OFF to Res.string.common_off,
    CommercialSkipMode.PROMPT to Res.string.settings_dvr_ad_skip_prompt,
    CommercialSkipMode.AUTO_SKIP to Res.string.settings_dvr_ad_skip_auto,
)
private val SETTINGS_AFR_DELAY_OPTIONS_MS = listOf(0, 1000, 2000, 3000)
private val SETTINGS_AUDIO_OFFSET_OPTIONS_MS = listOf(-200, -100, -50, 0, 50, 100, 200)
private val SETTINGS_AUDIO_GAIN_OPTIONS_PCT = listOf(100, 120, 140, 160, 180, 200)
private val SETTINGS_MV_DECODER_CAPS = listOf(1, 2, 3, 4)
private val SETTINGS_REWIND_ON_RESUME_OPTIONS_SEC = listOf(0, 5, 10, 15)
private val SETTINGS_WATCHED_THRESHOLD_OPTIONS_PCT = listOf(80, 85, 90, 95)
private val SETTINGS_CAPTION_COLOR_OPTIONS = listOf(
    Res.string.caption_color_white to 0xFFFFFFFF.toInt(),
    Res.string.caption_color_yellow to 0xFFFFE066.toInt(),
    Res.string.caption_color_cyan to 0xFF67E8F9.toInt(),
    Res.string.caption_color_mint to 0xFF86EFAC.toInt(),
)
private val SETTINGS_MANUAL_TIMEZONES = listOf(
    "America/New_York" to Res.string.settings_tz_eastern,
    "America/Chicago" to Res.string.settings_tz_central,
    "America/Denver" to Res.string.settings_tz_mountain,
    "America/Los_Angeles" to Res.string.settings_tz_pacific,
    "America/Anchorage" to Res.string.settings_tz_alaska,
    "Pacific/Honolulu" to Res.string.settings_tz_hawaii,
    "America/Mexico_City" to Res.string.settings_tz_mexico_city,
    "America/Sao_Paulo" to Res.string.settings_tz_sao_paulo,
    "Europe/London" to Res.string.settings_tz_uk_utc,
    "Europe/Madrid" to Res.string.settings_tz_madrid,
    "Europe/Paris" to Res.string.settings_tz_paris,
    "Asia/Riyadh" to Res.string.settings_tz_riyadh,
    "Asia/Dubai" to Res.string.settings_tz_dubai,
    "Asia/Kolkata" to Res.string.settings_tz_india_ist,
    "Asia/Shanghai" to Res.string.settings_tz_china_cst,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    isPhoneCompact: Boolean = false,
) {
    var pinOpen by remember { mutableStateOf(false) }
    var restrictionsOpen by remember { mutableStateOf(false) }
    // Preserve open Source Editor target & unsaved draft across Home/parental PIN relock (P3-3) without recomposing SettingsScreen per keystroke.
    var editorTarget by remember { mutableStateOf<SourceEditorTarget?>(null) }
    val editorDraftRef = remember { arrayOfNulls<SourceEditorDraft?>(1) }
    var pendingDeleteSource by remember { mutableStateOf<PlaylistSourceEntity?>(null) }
    var pendingDeleteExtraEpg by remember { mutableStateOf<ExtraEpgSourceEntity?>(null) }
    var showFeedback by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    var showBackupModal by remember { mutableStateOf(false) }
    var showRemoteKeyModal by remember { mutableStateOf(false) }
    var showCaptionStyleModal by remember { mutableStateOf(false) }
    var showAddExtraEpgModal by remember { mutableStateOf(false) }
    var showSmbDvrModal by remember { mutableStateOf(false) }
    var showJellyfinModal by remember { mutableStateOf(false) }
    var confirmDisconnectJellyfin by remember { mutableStateOf(false) }
    var showPlexSignInModal by remember { mutableStateOf(false) }
    var showPlexHomeSwitcherModal by remember { mutableStateOf(false) }
    var confirmDisconnectPlex by remember { mutableStateOf(false) }
    var showCountryFilterModal by remember { mutableStateOf(false) }
    var showTitleOptimizerWordsModal by remember { mutableStateOf(false) }
    var filterGroupsSource by remember { mutableStateOf<PlaylistSourceEntity?>(null) }
    var showTvCloneImport by remember { mutableStateOf(false) }
    var showTvCloneShareDialog by remember { mutableStateOf(false) }
    var confirmDisablePin by remember { mutableStateOf(false) }
    var showAllHiddenDialog by remember { mutableStateOf(false) }
    var showKidsUnlockPinDialog by remember { mutableStateOf(false) }
    var showCreateProfileDialog by remember { mutableStateOf(false) }
    var editingProfileTarget by remember { mutableStateOf<UserProfileEntity?>(null) }
    var pendingDeleteProfile by remember { mutableStateOf<UserProfileEntity?>(null) }
    var pendingSwitchPinProfile by remember { mutableStateOf<UserProfileEntity?>(null) }
    var pendingDeleteAuthProfile by remember { mutableStateOf<UserProfileEntity?>(null) }
    val activeTimeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId, SystemTimeZoneRevision.current) {
        resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
    }
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val launchDvrFolderPicker = LocalLaunchDvrFolderPicker.current
    val focusRestore = rememberTvFocusRestoreScope()
    val gridState = rememberLazyGridState()
    val jumpScope = rememberCoroutineScope()

    val anyModalOpen = pinOpen || restrictionsOpen || editorTarget != null ||
        pendingDeleteSource != null || pendingDeleteExtraEpg != null || showFeedback || showPrivacy || showLicenses ||
        showBackupModal || showRemoteKeyModal || showCaptionStyleModal || showAddExtraEpgModal ||
        showSmbDvrModal || showJellyfinModal || confirmDisconnectJellyfin ||
        showPlexSignInModal || showPlexHomeSwitcherModal || confirmDisconnectPlex ||
        showCountryFilterModal || showTitleOptimizerWordsModal ||
        filterGroupsSource != null || showTvCloneImport || showTvCloneShareDialog ||
        state.lanSetup.isActive || confirmDisablePin || showAllHiddenDialog ||
        showKidsUnlockPinDialog || showCreateProfileDialog || editingProfileTarget != null ||
        pendingDeleteProfile != null || pendingSwitchPinProfile != null || pendingDeleteAuthProfile != null
    RestoreFocusOnOverlayDismiss(
        overlayOpen = anyModalOpen,
        restoreTargetProvider = { focusRestore.restoreTarget() },
        enabled = state.isTvDevice,
    )
    LaunchedEffect(state.isMutationRestricted) {
        if (state.isMutationRestricted) {
            restrictionsOpen = false
            editorTarget = null
            editorDraftRef[0] = null
            pendingDeleteSource = null
            pendingDeleteExtraEpg = null
            showFeedback = false
            showPrivacy = false
            showLicenses = false
            showBackupModal = false
            showRemoteKeyModal = false
            showCaptionStyleModal = false
            showAddExtraEpgModal = false
            showSmbDvrModal = false
            if (showJellyfinModal) viewModel.cancelJellyfinQuickConnect()
            showJellyfinModal = false
            confirmDisconnectJellyfin = false
            if (showPlexSignInModal) viewModel.cancelPlexAuth()
            showPlexSignInModal = false
            showPlexHomeSwitcherModal = false
            confirmDisconnectPlex = false
            showCountryFilterModal = false
            showTitleOptimizerWordsModal = false
            filterGroupsSource = null
            showTvCloneImport = false
            showTvCloneShareDialog = false
            confirmDisablePin = false
            showAllHiddenDialog = false
            showCreateProfileDialog = false
            editingProfileTarget = null
            pendingDeleteProfile = null
            pendingSwitchPinProfile = null
            pendingDeleteAuthProfile = null
        }
    }

    if (pinOpen) ParentPinDialog(viewModel, create = !state.parent.enabled) { pinOpen = false }
    if (showKidsUnlockPinDialog) {
        ProfilePinPromptDialog(
            title = stringResource(Res.string.profiles_unlock_kids_settings),
            subtitle = stringResource(Res.string.profiles_kids_locked_body),
            onSubmitPin = { pin -> viewModel.unlockKidsSettings(pin) },
            onSuccess = { showKidsUnlockPinDialog = false },
            onDismiss = { showKidsUnlockPinDialog = false },
            lockoutSeconds = { viewModel.pinLockoutRemainingSeconds(ProfileController.PinGate.KIDS_EXIT) },
        )
    }
    if (state.parent.restricted) {
        val unlockKey = "unlock_settings"
        com.dialbird.app.ui.theme.DialbirdInfoCard(
            title = stringResource(Res.string.parental_on_title),
            body = stringResource(Res.string.parental_on_body),
            actionLabel = stringResource(Res.string.parental_unlock_settings),
            onAction = {
                focusRestore.mark(unlockKey)
                pinOpen = true
            },
            actionFocusRequester = focusRestore.rememberRequester(unlockKey),
        )
        return
    }
    if (state.isKidsModeRestricted) {
        val kidsUnlockKey = "unlock_kids_settings"
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            com.dialbird.app.ui.theme.DialbirdInfoCard(
                title = stringResource(Res.string.profiles_kids_locked_title),
                body = stringResource(Res.string.profiles_kids_locked_body),
                actionLabel = stringResource(Res.string.profiles_unlock_kids_settings),
                onAction = {
                    focusRestore.mark(kidsUnlockKey)
                    if (requiresPinForKidsUnlock(state)) {
                        showKidsUnlockPinDialog = true
                    } else {
                        jumpScope.launch { viewModel.unlockKidsSettings(null) }
                    }
                },
                actionFocusRequester = focusRestore.rememberRequester(kidsUnlockKey),
            )
            if (state.profiles.size > 1) {
                DialbirdActionPill(
                    label = stringResource(Res.string.profiles_switch_btn),
                    accentTint = DialbirdGold,
                ) {
                    viewModel.openProfilePicker()
                }
            }
        }
        return
    }
    if (restrictionsOpen) ParentRestrictions(state, viewModel) { restrictionsOpen = false }
    val hiddenChannels = remember(state.channelPrefs, state.allEnabledChannels) {
        val hiddenIds = state.channelPrefs.values.filter { it.hidden }.mapTo(HashSet()) { it.channelId }
        if (hiddenIds.isEmpty()) emptyList() else state.allEnabledChannels.filter { it.channelId in hiddenIds }
    }
    LaunchedEffect(hiddenChannels.isEmpty()) {
        if (hiddenChannels.isEmpty() && showAllHiddenDialog) {
            showAllHiddenDialog = false
        }
    }

    fun openSourceEditor(target: SourceEditorTarget, focusKey: String) {
        focusRestore.mark(focusKey)
        editorDraftRef[0] = null
        editorTarget = target
    }

    // Grid item indices for UI-P3-02 quick category anchor rail:
    // 0: App Features / Modules, 1: Sources, 2: Extra EPG, 3: Background Refresh, 4: Appearance,
    // 5: DVR Storage, 6: Parental Controls, 7: Household Profiles & Kids Mode, 8: Personalization & Backup,
    // 9: Self-Hosted Encrypted Sync, 10: Help & Privacy, 11: Playback & Engine, 12: Audio,
    // 13: Channel Filters & Titles, 14: Guide & Multi-View, 15: On-Demand VOD, Jellyfin & TMDB,
    // 16: Plex & High-Quality A/V, 17: Network & Diagnostics, 18: Hidden Channels (optional)
    val categoryAnchors = remember {
        listOf(
            Res.string.settings_cat_modules to 0,
            Res.string.settings_cat_sources to 1,
            Res.string.settings_cat_appearance to 4,
            Res.string.settings_cat_dvr_parental to 5,
            Res.string.settings_cat_profiles to 7,
            Res.string.settings_cat_backup_privacy to 8,
            Res.string.settings_cat_sync to 9,
            Res.string.settings_cat_playback_audio to 11,
            Res.string.settings_channel_filter_card_title to 13,
            Res.string.settings_cat_guide_mv to 14,
            Res.string.settings_cat_on_demand to 15,
            Res.string.settings_cat_plex_av to 16,
            Res.string.settings_speed_test_title to 17,
        )
    }
    val anchorCardRequesters = remember(categoryAnchors) {
        categoryAnchors.associate { it.second to FocusRequester() }
    }
    val targets = remember(state.activeProfile.id) { SettingTarget.entries.associateWith { FocusRequester() } }
    var searchOpen by remember(targets) { mutableStateOf(false) }
    var searchQuery by remember(targets) { mutableStateOf("") }
    var unavailable by remember(targets) { mutableStateOf(false) }
    var pendingJump by remember(targets) { mutableStateOf<SettingTarget?>(null) }
    val passthrough = state.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH
    if (searchOpen) {
        SettingsSearchDialog(
            modules = state.enabledModules,
            passthrough = passthrough,
            query = searchQuery,
            unavailable = unavailable,
            onQuery = { searchQuery = it; unavailable = false },
            onSelect = { searchOpen = false; pendingJump = it; unavailable = false },
            onDismiss = { searchOpen = false; searchQuery = ""; unavailable = false },
        )
    }
    LaunchedEffect(pendingJump, state.enabledModules, targets, passthrough) {
        val target = pendingJump ?: return@LaunchedEffect
        val focused = target.available(state.enabledModules, passthrough) && withTimeoutOrNull(900L) {
            gridState.scrollToItem(target.card)
            snapshotFlow { gridState.layoutInfo.visibleItemsInfo.any { it.index == target.card } }.first { it }
            // Wait for the dialog to release focus and the destination's focus node to attach.
            do {
                delay(32L)
                val acquired = runCatching { targets.getValue(target).requestFocus() }.getOrDefault(false)
            } while (!acquired)
            true
        } == true
        pendingJump = null
        if (!focused) {
            unavailable = true
            searchOpen = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val cappedWidth = PlayQualityPolicies.largeScreenContentMaxWidthDp(state.isTvDevice, maxWidth.value)
        // Use single-column on TV, compact phones, and mid-size tablets (< 860dp) so chip rows never wrap awkwardly (U-ST3)
        val gridColumns = if (state.isTvDevice || isPhoneCompact || maxWidth < 860.dp) GridCells.Fixed(1) else GridCells.Adaptive(420.dp)
        Column(
            modifier = Modifier
                .then(if (cappedWidth != null) Modifier.widthIn(max = cappedWidth.dp).fillMaxWidth() else Modifier.fillMaxSize()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // UI-P3-02: Lightweight quick-jump category chip rail; derivedStateOf eliminates per-frame scroll recompositions.
            // An adaptive grid can put two categories on the same row. Scrolling to
            // the right-hand card still reports the left-hand card as first visible.
            var requestedCategory by remember { mutableStateOf<Int?>(null) }
            val activeAnchorTarget by remember(gridState, categoryAnchors) {
                derivedStateOf {
                    val lastTarget = categoryAnchors.last().second
                    val visibleItems = gridState.layoutInfo.visibleItemsInfo
                    val first = visibleItems.firstOrNull { it.index == gridState.firstVisibleItemIndex }
                    val requested = visibleItems.firstOrNull { it.index == requestedCategory }
                    if (requested != null && (requested.row == first?.row || !gridState.canScrollForward)) {
                        requested.index
                    } else if (!gridState.canScrollForward && visibleItems.any { it.index >= lastTarget }) {
                        lastTarget
                    } else {
                        val currentFirst = gridState.firstVisibleItemIndex
                        categoryAnchors.lastOrNull { currentFirst >= it.second }?.second ?: categoryAnchors.first().second
                    }
                }
            }
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().focusGroup().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "settings_search") {
                        DialbirdActionPill(label = stringResource(Res.string.settings_search_controls)) { searchOpen = true }
                    }
                    items(categoryAnchors, key = { "cat_${it.second}_${it.first.key}" }, contentType = { "settings_cat" }) { (labelRes, targetIndex) ->
                        DialbirdActionPill(
                            label = stringResource(labelRes),
                            selected = activeAnchorTarget == targetIndex,
                            selectable = true,
                            role = Role.Tab,
                            accentTint = DialbirdGold,
                            modifier = Modifier.focusProperties {
                                val targetVisible = gridState.layoutInfo.visibleItemsInfo.any { it.index == targetIndex }
                                if (targetVisible) {
                                    down = anchorCardRequesters[targetIndex] ?: FocusRequester.Default
                                }
                            },
                        ) {
                            jumpScope.launch {
                                requestedCategory = targetIndex
                                gridState.animateScrollToItem(targetIndex)
                                withTimeoutOrNull(450L) {
                                    snapshotFlow {
                                        gridState.layoutInfo.visibleItemsInfo.any { it.index == targetIndex }
                                    }.first { it }
                                }
                                delay(32L)
                                runCatching { anchorCardRequesters[targetIndex]?.requestFocus() }
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            }
            CompositionLocalProvider(LocalSettingRequesters provides targets) {
            LazyVerticalGrid(
                state = gridState,
                columns = gridColumns,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(bottom = 160.dp),
            ) {
        // 0: App Features & Enabled Modules
        item(key = "card_modules") {
            EnabledModulesSettingsCard(
                state = state,
                viewModel = viewModel,
                cardModifier = Modifier.focusRequester(anchorCardRequesters.getValue(0)).focusGroup(),
            )
        }
        // 1: IPTV Playlist & EPG Sources
        item(key = "card_sources") {
            SettingsCard(
                title = stringResource(Res.string.settings_sources_title, state.sources.size),
                subtitle = stringResource(Res.string.settings_sources_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(1)).focusGroup(),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        stringResource(Res.string.settings_paste_import_m3u),
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("add_m3u"),
                    ) {
                        openSourceEditor(SourceEditorTarget(null, SourceType.M3U_PLAYLIST), "add_m3u")
                    }
                    DialbirdActionPill(
                        stringResource(Res.string.onboarding_add_stalker),
                        focusRequester = focusRestore.rememberRequester("add_stalker"),
                    ) { openSourceEditor(SourceEditorTarget(null, SourceType.STALKER), "add_stalker") }
                    DialbirdActionPill(
                        stringResource(Res.string.onboarding_add_xtream),
                        focusRequester = focusRestore.rememberRequester("add_xtream"),
                    ) { openSourceEditor(SourceEditorTarget(null, SourceType.XTREAM), "add_xtream") }
                    DialbirdActionPill(
                        stringResource(Res.string.onboarding_add_hdhomerun),
                        focusRequester = focusRestore.rememberRequester("add_hdhr"),
                    ) { openSourceEditor(SourceEditorTarget(null, SourceType.HDHOMERUN), "add_hdhr") }
                    DialbirdActionPill(
                        stringResource(Res.string.onboarding_add_dispatcharr),
                        focusRequester = focusRestore.rememberRequester("add_dispatcharr"),
                    ) { openSourceEditor(SourceEditorTarget(null, SourceType.DISPATCHARR), "add_dispatcharr") }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        stringResource(Res.string.settings_pair_qr),
                        focusRequester = focusRestore.rememberRequester("lan_pair"),
                    ) {
                        focusRestore.mark("lan_pair")
                        viewModel.startLanOnboarding()
                    }
                    DialbirdActionPill(
                        stringResource(if (state.isSyncing) Res.string.common_syncing else Res.string.settings_sync_all),
                        enabled = !state.isSyncing && state.sources.any { it.enabled },
                        onClick = { viewModel.syncAllSources() },
                    )
                }
                val failingSources = state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
                val failingExtraEpg = state.extraEpgSources.filter { it.enabled && !it.lastError.isNullOrBlank() }
                if (failingSources.isNotEmpty() || failingExtraEpg.isNotEmpty()) {
                    val summaryLines = buildList {
                        failingSources.forEach { add("${it.name}: ${it.lastSyncError}") }
                        failingExtraEpg.forEach { add("${it.name}: ${it.lastError.orEmpty()}") }
                    }
                    SourceErrorCalloutBox(
                        text = summaryLines.joinToString("\n"),
                        borderAlpha = 0.48f,
                        maxLines = 8,
                    )
                }
                if (state.sources.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (src in state.sources) {
                            key(src.id) {
                                val srcEditKey = "src_edit_${src.id}"
                                val srcFilterKey = "src_filter_${src.id}"
                                val srcDelKey = "src_del_${src.id}"
                                SourceEntryCard(
                                    source = src,
                                    replayCount = state.replayCountsBySource[src.id] ?: 0,
                                    guideHealthEntry = state.guideHealthBySource[src.id],
                                    activeTimeZone = activeTimeZone,
                                    use24HourTime = state.use24HourTime,
                                    isSyncing = state.isSyncing,
                                    editFocusRequester = focusRestore.rememberRequester(srcEditKey),
                                    filterFocusRequester = focusRestore.rememberRequester(srcFilterKey),
                                    deleteFocusRequester = focusRestore.rememberRequester(srcDelKey),
                                    onToggleEnabled = { en -> viewModel.toggleSourceEnabled(src, en) },
                                    onSync = { viewModel.syncSingleSource(src.id) },
                                    onRetryGuide = { viewModel.syncEpgOnlyNow() },
                                    onEdit = {
                                        openSourceEditor(SourceEditorTarget(src, SourceType.fromString(src.sourceType)), srcEditKey)
                                    },
                                    onFilterGroups = {
                                        focusRestore.mark(srcFilterKey)
                                        filterGroupsSource = src
                                    },
                                    onDelete = {
                                        focusRestore.mark(srcDelKey)
                                        pendingDeleteSource = src
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2: Extra XMLTV EPG Sources
        item(key = "card_extra_epg") {
            SettingsCard(
                title = stringResource(Res.string.settings_extra_epg_title, state.extraEpgSources.size),
                subtitle = stringResource(Res.string.settings_extra_epg_subtitle),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        stringResource(Res.string.settings_add_xmltv_feed),
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("add_epg"),
                    ) {
                        focusRestore.mark("add_epg")
                        showAddExtraEpgModal = true
                    }
                    if (state.extraEpgSources.any { it.enabled }) {
                        DialbirdActionPill(
                            label = stringResource(if (state.isSyncing) Res.string.common_syncing else Res.string.settings_sync_extra_epg),
                            enabled = !state.isSyncing,
                            onClick = { viewModel.syncExtraEpgSourcesNow() },
                        )
                    }
                }
                if (state.extraEpgSources.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (epgSrc in state.extraEpgSources) {
                            key(epgSrc.id) {
                                val delKey = "epg_del_${epgSrc.id}"
                                ExtraEpgSourceCard(
                                    source = epgSrc,
                                    displayOrigin = state.extraEpgDisplayHosts[epgSrc.id].orEmpty(),
                                    deleteFocusRequester = focusRestore.rememberRequester(delKey),
                                    onToggleEnabled = { viewModel.toggleExtraEpgSource(epgSrc.id) },
                                    onDelete = {
                                        focusRestore.mark(delKey)
                                        pendingDeleteExtraEpg = epgSrc
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3: Background Refresh & Fast Startup Cache
        item(key = "card_bg_sync") {
            val supportsBackgroundSync = PlatformSystemInfo.sdkInt > 0
            // Desktop refreshes in-process on the same interval/scope settings (no WorkManager there).
            val isDesktopHost = !supportsBackgroundSync
            SettingsCard(
                title = stringResource(if (supportsBackgroundSync) Res.string.settings_bg_sync_card_title else Res.string.common_refresh),
                subtitle = stringResource(if (supportsBackgroundSync) Res.string.settings_bg_sync_card_subtitle else Res.string.settings_bg_sync_desktop_subtitle),
            ) {
                run {
                    SettingToggleRow(
                        title = stringResource(Res.string.settings_bg_sync_enable_title),
                        subtitle = stringResource(
                            if (isDesktopHost) Res.string.settings_bg_sync_enable_subtitle_desktop
                            else Res.string.settings_bg_sync_enable_subtitle,
                        ),
                        checked = state.bgSyncEnabled,
                        onCheckedChange = viewModel::setBgSyncEnabled,
                    )
                    if (state.bgSyncEnabled) {
                        OptionChipGroup(
                            title = stringResource(Res.string.settings_bg_sync_scope_title),
                            subtitle = stringResource(Res.string.settings_bg_sync_scope_subtitle),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_bg_sync_scope_full),
                                selected = state.bgSyncScope == BackgroundSyncScope.FULL_CATALOG_AND_EPG,
                                accentTint = DialbirdGold,
                                selectable = true,
                                onClick = { viewModel.setBgSyncScope(BackgroundSyncScope.FULL_CATALOG_AND_EPG) },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_bg_sync_scope_epg_only),
                                selected = state.bgSyncScope == BackgroundSyncScope.EPG_ONLY,
                                accentTint = DialbirdGold,
                                selectable = true,
                                onClick = { viewModel.setBgSyncScope(BackgroundSyncScope.EPG_ONLY) },
                            )
                        }
                        OptionChipGroup(
                            title = stringResource(Res.string.settings_bg_refresh_title),
                            subtitle = stringResource(Res.string.settings_bg_refresh_subtitle),
                        ) {
                            BackgroundSyncPolicy.INTERVAL_OPTIONS_HOURS.forEach { hrs ->
                                DialbirdActionPill(
                                    label = stringResource(Res.string.common_every_hours, hrs),
                                    selected = state.epgRefreshIntervalHours == hrs,
                                    accentTint = DialbirdGold,
                                    selectable = true,
                                    onClick = { viewModel.setEpgRefreshIntervalHours(hrs) },
                                )
                            }
                        }
                    }
                }
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Launch],
                    title = stringResource(Res.string.settings_sync_on_launch_title),
                    subtitle = stringResource(Res.string.settings_sync_on_launch_subtitle),
                    checked = state.syncOnLaunch,
                    onCheckedChange = viewModel::setSyncOnLaunch,
                )
                val cacheStats = state.startupCacheStats
                if (supportsBackgroundSync) {
                    SettingToggleRow(
                        title = stringResource(Res.string.settings_sync_metered_title),
                        subtitle = stringResource(Res.string.settings_sync_metered_subtitle),
                        checked = state.syncOnMetered,
                        onCheckedChange = viewModel::setSyncOnMetered,
                    )
                }
                // Startup catalog cache is backed on Android, Apple and Desktop (D-35), so it is not gated on
                // WorkManager background-sync support.
                run {
                    val cacheSubtitle = when {
                        state.parent.enabled -> stringResource(Res.string.settings_startup_cache_parental_sub)
                        !state.startupCatalogCacheEnabled -> stringResource(Res.string.settings_startup_cache_disabled_sub)
                        cacheStats.exists -> {
                            val sizeKb = ((cacheStats.sizeBytes + 1023L) / 1024L).coerceAtLeast(1L)
                            stringResource(
                                Res.string.settings_startup_cache_stats_sub,
                                cacheStats.channelCount,
                                cacheStats.epgChannelCount,
                                sizeKb,
                            )
                        }
                        else -> stringResource(Res.string.settings_startup_cache_empty_sub)
                    }
                    SettingToggleRow(
                        title = stringResource(Res.string.settings_startup_cache_title),
                        subtitle = cacheSubtitle,
                        checked = state.startupCatalogCacheEnabled,
                        onCheckedChange = viewModel::setStartupCatalogCacheEnabled,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.sources.any { it.enabled }) {
                        DialbirdActionPill(
                            label = stringResource(if (state.isSyncing) Res.string.common_syncing else Res.string.settings_refresh_epg_only_btn),
                            selected = true,
                            accentTint = DialbirdGold,
                            enabled = !state.isSyncing,
                            onClick = { viewModel.syncEpgOnlyNow() },
                        )
                    }
                    if (cacheStats.exists) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_startup_cache_clear_btn),
                            onClick = { viewModel.clearStartupCatalogCache() },
                        )
                    }
                }
                DefaultUserAgentSection(
                    defaultUserAgent = state.defaultUserAgent,
                    onSaveUserAgent = viewModel::setDefaultUserAgent,
                )
            }
        }

        // 4: Appearance, Language, OLED Dark Mode & Schedule
        item(key = "card_appearance") {
            SettingsCard(
                title = stringResource(Res.string.settings_appearance_title),
                subtitle = stringResource(Res.string.settings_appearance_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(4)).focusGroup(),
            ) {
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Language],
                    title = stringResource(Res.string.common_language),
                    subtitle = stringResource(Res.string.settings_language_subtitle),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_system_default),
                        selected = state.appLanguageTag.isEmpty(),
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = { viewModel.setAppLanguage(DialbirdLocales.SYSTEM_TAG) },
                    )
                    DialbirdLocales.SUPPORTED.forEach { loc ->
                        DialbirdActionPill(
                            label = loc.endonym,
                            selected = state.appLanguageTag == loc.tag,
                            accentTint = DialbirdGold,
                            selectable = true,
                            onClick = { viewModel.setAppLanguage(loc.tag) },
                        )
                    }
                }
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Theme],
                    title = stringResource(Res.string.settings_theme_mode)) {
                    AppThemeMode.entries.forEach { mode ->
                        DialbirdActionPill(
                            label = stringResource(if (state.isTvDevice && mode == AppThemeMode.LIGHT) Res.string.theme_daylight_tv else mode.labelRes()),
                            selected = state.themeMode == mode,
                            accentTint = DialbirdGold,
                            selectable = true,
                            onClick = { viewModel.setThemeMode(mode) },
                        )
                    }
                }
                if (state.themeMode == AppThemeMode.SCHEDULED) {
                    OptionChipGroup(
                        title = stringResource(Res.string.settings_light_mode_start, formatMinuteOfDay(state.themeLightStartMin, state.use24HourTime, activeLocale)),
                        subtitle = stringResource(Res.string.settings_light_mode_subtitle),
                        isRadioGroup = false,
                    ) {
                        DialbirdActionPill(stringResource(Res.string.settings_step_minus_1h)) { viewModel.setThemeLightStartMin(state.themeLightStartMin - 60) }
                        DialbirdActionPill(stringResource(Res.string.settings_step_minus_30m)) { viewModel.setThemeLightStartMin(state.themeLightStartMin - 30) }
                        DialbirdActionPill(stringResource(Res.string.settings_step_plus_30m)) { viewModel.setThemeLightStartMin(state.themeLightStartMin + 30) }
                        DialbirdActionPill(stringResource(Res.string.settings_step_plus_1h)) { viewModel.setThemeLightStartMin(state.themeLightStartMin + 60) }
                    }
                    OptionChipGroup(
                        title = stringResource(Res.string.settings_oled_dark_start, formatMinuteOfDay(state.themeDarkStartMin, state.use24HourTime, activeLocale)),
                        subtitle = stringResource(Res.string.settings_oled_dark_subtitle),
                        isRadioGroup = false,
                    ) {
                        DialbirdActionPill(stringResource(Res.string.settings_step_minus_1h)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin - 60) }
                        DialbirdActionPill(stringResource(Res.string.settings_step_minus_30m)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin - 30) }
                        DialbirdActionPill(stringResource(Res.string.settings_step_plus_30m)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin + 30) }
                        DialbirdActionPill(stringResource(Res.string.settings_step_plus_1h)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin + 60) }
                    }
                }
            }
        }

        // 5: DVR Storage & Overtime Padding
        item(key = "card_dvr") {
            val isExternal = !state.dvrSafTreeUri.isNullOrBlank()
            SettingsCard(
                title = stringResource(Res.string.settings_dvr_title),
                subtitle = stringResource(Res.string.settings_dvr_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(5)).focusGroup(),
            ) {
                OptionChipGroup(
                    title = if (isExternal) {
                        stringResource(
                            Res.string.settings_dvr_storage_external,
                            state.dvrSafFolderLabel ?: stringResource(Res.string.settings_dvr_selected_folder_fallback),
                        )
                    } else {
                        stringResource(Res.string.settings_dvr_storage_internal)
                    },
                    subtitle = stringResource(if (isExternal) Res.string.settings_dvr_storage_external_sub else Res.string.settings_dvr_storage_internal_sub),
                    isRadioGroup = false,
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_dvr_choose_external),
                        selected = isExternal,
                        accentTint = DialbirdGold,
                        enabled = launchDvrFolderPicker != null,
                    ) {
                        launchDvrFolderPicker?.invoke {}
                    }
                    if (isExternal) {
                        DialbirdActionPill(stringResource(Res.string.settings_dvr_reset_internal)) {
                            viewModel.setDvrSafTreeUri(null)
                        }
                    }
                }
                val smb = state.smbDvr
                val smbActive = smb.enabled && smb.host.isNotBlank() && smb.share.isNotBlank()
                val smbDisplayPath = remember(smb.host, smb.share, smb.subdir) {
                    val cleanSub = smb.subdir.trim().trim('\\', '/')
                    val unc = if (cleanSub.isNotEmpty()) "\\\\${smb.host}\\${smb.share}\\$cleanSub" else "\\\\${smb.host}\\${smb.share}"
                    "\u2066$unc\u2069"
                }
                OptionChipGroup(
                    title = if (smbActive) {
                        stringResource(Res.string.settings_dvr_smb_status_on, smbDisplayPath)
                    } else {
                        stringResource(Res.string.settings_dvr_smb_status_off)
                    },
                    subtitle = stringResource(Res.string.settings_dvr_smb_subtitle),
                    isRadioGroup = false,
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_dvr_smb_configure),
                        selected = smbActive,
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("smb_dvr"),
                    ) {
                        focusRestore.mark("smb_dvr")
                        showSmbDvrModal = true
                    }
                    if (smbActive) {
                        DialbirdActionPill(
                            label = stringResource(if (state.isSyncingNasLibrary) Res.string.common_syncing else Res.string.recordings_nas_sync_btn),
                            enabled = !state.isSyncingNasLibrary,
                        ) {
                            viewModel.syncSharedNasDvrLibrary()
                        }
                    }
                }
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.AdSkip],
                    title = stringResource(Res.string.settings_dvr_ad_skip_title),
                    subtitle = stringResource(Res.string.settings_dvr_ad_skip_subtitle),
                ) {
                    SETTINGS_COMMERCIAL_SKIP_MODES.forEach { (mode, lblRes) ->
                        DialbirdActionPill(
                            label = stringResource(lblRes),
                            selected = state.commercialSkipMode == mode,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) { viewModel.setCommercialSkipMode(mode) }
                    }
                }
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.AdJump],
                    title = stringResource(Res.string.settings_dvr_ad_jump_title),
                    subtitle = stringResource(Res.string.settings_dvr_ad_jump_subtitle),
                ) {
                    CommercialSkipPolicy.JUMP_OPTIONS_SEC.forEach { sec ->
                        val lbl = if (sec < 60) {
                            stringResource(Res.string.common_seconds_short, sec)
                        } else {
                            stringResource(Res.string.common_minutes_short, sec / 60)
                        }
                        DialbirdActionPill(lbl, selected = state.commercialJumpSec == sec, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setCommercialJumpSeconds(sec)
                        }
                    }
                }
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.PrePad],
                    title = stringResource(Res.string.settings_dvr_pre_padding_title),
                    subtitle = stringResource(Res.string.settings_dvr_pre_padding_sub),
                ) {
                    DvrPaddingPolicy.PRE_OPTIONS_MIN.forEach { mins ->
                        val lbl = stringResource(Res.string.common_minutes_short, mins)
                        DialbirdActionPill(lbl, selected = state.dvrPrePaddingMin == mins, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setDvrPadding(mins, state.dvrPostPaddingMin)
                        }
                    }
                }
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.PostPad],
                    title = stringResource(Res.string.settings_dvr_post_padding_title),
                    subtitle = stringResource(Res.string.settings_dvr_post_padding_sub),
                ) {
                    DvrPaddingPolicy.POST_OPTIONS_MIN.forEach { mins ->
                        val lbl = if (mins == 0) stringResource(Res.string.common_minutes_short, 0) else stringResource(Res.string.common_minutes_plus_short, mins)
                        DialbirdActionPill(lbl, selected = state.dvrPostPaddingMin == mins, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setDvrPadding(state.dvrPrePaddingMin, mins)
                        }
                    }
                }
            }
        }

        // 6: Parental Controls
        item(key = "card_parental") {
            SettingsCard(
                stringResource(Res.string.parental_card_title),
                stringResource(if (state.parent.enabled) Res.string.parental_card_unlocked_sub else Res.string.parental_card_disabled_sub),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.parent.enabled) {
                        DialbirdActionPill(
                            stringResource(Res.string.parental_restricted_content),
                            selected = true,
                            focusRequester = focusRestore.rememberRequester("parent_restrictions"),
                        ) {
                            focusRestore.mark("parent_restrictions")
                            restrictionsOpen = true
                        }
                        DialbirdActionPill(stringResource(Res.string.parental_lock_now)) { viewModel.lockParentalControls() }
                        // UI-P1-14: Gate "Turn off PIN" behind destructive confirmation dialog.
                        DialbirdActionPill(
                            stringResource(Res.string.parental_turn_off_pin),
                            accentTint = DialbirdRose,
                            focusRequester = focusRestore.rememberRequester("parent_off"),
                        ) {
                            focusRestore.mark("parent_off")
                            confirmDisablePin = true
                        }
                    } else DialbirdActionPill(
                        stringResource(Res.string.parental_set_pin),
                        focusRequester = focusRestore.rememberRequester("parent_set_pin"),
                    ) {
                        focusRestore.mark("parent_set_pin")
                        pinOpen = true
                    }
                }
                if (PlatformSystemInfo.sdkInt > 0) {
                    BiometricParentalToggleRow(state = state, store = viewModel)
                } else {
                    // D-20 (Desktop): re-lock an unlocked parental / Kids-settings session after inactivity.
                    OptionChipGroup(
                        title = stringResource(Res.string.settings_parental_idle_relock_title),
                        subtitle = stringResource(Res.string.settings_parental_idle_relock_sub),
                    ) {
                        ParentalIdleRelockPolicy.OPTIONS_MIN.forEach { mins ->
                            val lbl = if (mins == ParentalIdleRelockPolicy.OFF) {
                                stringResource(Res.string.common_off)
                            } else {
                                stringResource(Res.string.common_minutes_short, mins)
                            }
                            DialbirdActionPill(
                                lbl,
                                selected = state.parentalIdleRelockMinutes == mins,
                                accentTint = DialbirdGold,
                                selectable = true,
                            ) {
                                viewModel.setParentalIdleRelockMinutes(mins)
                            }
                        }
                    }
                }
            }
        }
        // 7: Household Profiles & Kids Mode
        item(key = "card_profiles") {
            ProfilesSettingsCard(
                state = state,
                cardModifier = Modifier.focusRequester(anchorCardRequesters.getValue(7)).focusGroup(),
                onSwitchProfile = { profile ->
                    if (requiresPinForProfileSwitch(state, profile)) {
                        pendingSwitchPinProfile = profile
                    } else {
                        viewModel.switchProfileAsync(profile.id, null)
                    }
                },
                onOpenProfilePicker = {
                    focusRestore.mark("prof_switch")
                    viewModel.openProfilePicker()
                },
                onAddProfile = {
                    focusRestore.mark("prof_add")
                    showCreateProfileDialog = true
                },
                onEditProfile = { profile ->
                    focusRestore.mark("prof_edit_${profile.id}")
                    editingProfileTarget = profile
                },
                onDeleteProfile = { profile ->
                    focusRestore.mark("prof_del_${profile.id}")
                    pendingDeleteProfile = profile
                },
                onLockKidsSettings = viewModel::lockKidsSettings,
                focusRestore = focusRestore,
            )
        }
        // 8: Quick Setup, Onboarding & Backup
        item(key = "card_personalization_backup") {
            SettingsCard(
                title = stringResource(Res.string.settings_personalization_title),
                subtitle = stringResource(Res.string.settings_personalization_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(8)).focusGroup(),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.enabledModules.effectiveSports) {
                        DialbirdActionPill(stringResource(Res.string.settings_cities_markets_count, state.selectedMetros.size)) {
                            viewModel.openOnboardingWizard(OnboardingStepKind.MARKETS)
                        }
                        DialbirdActionPill(stringResource(Res.string.settings_leagues_count, state.enabledLeagues.size)) {
                            viewModel.openOnboardingWizard(OnboardingStepKind.LEAGUES)
                        }
                        DialbirdActionPill(stringResource(Res.string.settings_favorite_teams_count, state.myTeamEntities.count { it.enabled })) {
                            viewModel.openOnboardingWizard(OnboardingStepKind.TEAMS)
                        }
                    }
                    DialbirdActionPill(stringResource(Res.string.settings_rerun_wizard)) {
                        viewModel.openOnboardingWizard(OnboardingStepKind.WELCOME)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        stringResource(Res.string.settings_backup_restore_btn),
                        focusRequester = focusRestore.rememberRequester("backup"),
                    ) {
                        focusRestore.mark("backup")
                        showBackupModal = true
                    }
                    DialbirdActionPill(
                        stringResource(Res.string.tv_clone_share_btn),
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("clone_share"),
                    ) {
                        focusRestore.mark("clone_share")
                        showTvCloneShareDialog = true
                    }
                    DialbirdActionPill(
                        stringResource(Res.string.tv_clone_import_btn),
                        focusRequester = focusRestore.rememberRequester("clone_import"),
                    ) {
                        focusRestore.mark("clone_import")
                        showTvCloneImport = true
                    }
                }
            }
        }

        // 9: Your Own Encrypted Sync Target (SMB NAS or WebDAV)
        item(key = "card_user_sync") {
            UserSyncSettingsCard(
                syncConfig = state.userSyncConfig,
                syncStatus = state.userSyncStatus,
                smbDvr = state.smbDvr,
                activeTimeZone = activeTimeZone,
                use24HourTime = state.use24HourTime,
                activeLocale = activeLocale,
                cardModifier = Modifier.focusRequester(anchorCardRequesters.getValue(9)).focusGroup(),
                onConfigureSmbDvr = { showSmbDvrModal = true },
                onSaveSyncConfig = { cfg, pass, phrase ->
                    viewModel.saveUserSyncConfig(cfg, pass, phrase)
                },
                onTestConnection = viewModel::testUserSyncConnection,
                onSyncNow = viewModel::syncNowWithUserRemote,
                onClearSync = { jumpScope.launch { viewModel.clearUserSyncConfigOnIo() } },
            )
        }

        // 10: Help & Privacy
        item(key = "card_help_privacy") {
            SettingsCard(title = stringResource(Res.string.settings_help_title), subtitle = stringResource(Res.string.settings_help_subtitle)) {
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Https],
                    title = stringResource(Res.string.settings_strict_https_title),
                    subtitle = stringResource(Res.string.settings_strict_https_subtitle),
                    checked = state.strictHttpsCredentials,
                    onCheckedChange = viewModel::setStrictHttpsCredentials,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        stringResource(Res.string.common_send_feedback),
                        focusRequester = focusRestore.rememberRequester("feedback"),
                    ) {
                        focusRestore.mark("feedback")
                        showFeedback = true
                    }
                    DialbirdActionPill(
                        stringResource(Res.string.common_privacy_policy),
                        focusRequester = focusRestore.rememberRequester("privacy"),
                    ) {
                        focusRestore.mark("privacy")
                        showPrivacy = true
                    }
                    DialbirdActionPill(
                        stringResource(Res.string.settings_licenses_title),
                        focusRequester = focusRestore.rememberRequester("licenses"),
                    ) {
                        focusRestore.mark("licenses")
                        showLicenses = true
                    }
                }
            }
        }

        // 11: Video, AFR, Engine & Buffering
        item(key = "card_playback") {
            SettingsCard(
                title = stringResource(Res.string.settings_playback_title),
                subtitle = stringResource(Res.string.settings_playback_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(11)).focusGroup(),
            ) {
                if (PlatformSystemInfo.sdkInt > 0) {
                    OptionChipGroup(
                        title = stringResource(Res.string.settings_engine_default_title),
                        subtitle = stringResource(Res.string.settings_engine_default_subtitle),
                    ) {
                        PlaybackEnginePreference.entries.forEach { pref ->
                            DialbirdActionPill(
                                label = stringResource(pref.labelRes()),
                                selected = state.playbackEnginePreference == pref,
                                accentTint = DialbirdGold,
                                selectable = true,
                            ) {
                                viewModel.setPlaybackEnginePreference(pref)
                            }
                        }
                    }
                }
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Refresh],
                    title = stringResource(Res.string.settings_afr_title),
                    // D-15: Windows maps Seamless Only to a refresh-only, judder-only switch; say so on Desktop.
                    subtitle = stringResource(
                        if (PlatformSystemInfo.sdkInt > 0) Res.string.settings_afr_subtitle
                        else Res.string.settings_afr_subtitle_desktop,
                    ),
                ) {
                    AfrMode.entries.forEach { mode ->
                        DialbirdActionPill(stringResource(mode.labelRes()), selected = state.afrMode == mode, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAfrMode(mode)
                        }
                    }
                }

                if (state.afrMode != AfrMode.OFF) {
                    OptionChipGroup(
                        title = stringResource(Res.string.settings_afr_scope_title),
                        subtitle = stringResource(Res.string.settings_afr_scope_subtitle),
                    ) {
                        AfrScope.entries.forEach { scope ->
                            DialbirdActionPill(
                                label = stringResource(scope.labelRes()),
                                selected = state.afrScope == scope,
                                accentTint = DialbirdGold,
                                selectable = true,
                            ) {
                                viewModel.setAfrScope(scope)
                            }
                        }
                    }
                }

                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Delay],
                    title = stringResource(Res.string.settings_afr_delay_title), subtitle = stringResource(Res.string.settings_afr_delay_subtitle)) {
                    SETTINGS_AFR_DELAY_OPTIONS_MS.forEach { ms ->
                        DialbirdActionPill(stringResource(Res.string.common_seconds_short, ms / 1000), selected = state.afrSwitchDelayMs == ms, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAfrSwitchDelayMs(ms)
                        }
                    }
                }

                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Buffer],
                    title = stringResource(Res.string.settings_live_buffer_title)) {
                    LiveBufferProfile.entries.forEach { prof ->
                        DialbirdActionPill(stringResource(prof.labelRes()), selected = state.liveBufferProfile == prof, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setLiveBufferProfile(prof)
                        }
                    }
                }

                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Timeshift],
                    title = stringResource(Res.string.settings_timeshift_title),
                    subtitle = stringResource(Res.string.settings_timeshift_subtitle),
                ) {
                    LiveTimeshiftPolicy.OPTIONS_SEC.forEach { sec ->
                        val lbl = when {
                            sec == 0 -> stringResource(Res.string.common_off)
                            sec < 60 -> stringResource(Res.string.common_seconds_short, sec)
                            else -> stringResource(Res.string.common_minutes_label, sec / 60)
                        }
                        DialbirdActionPill(lbl, selected = state.liveTimeshiftSec == sec, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setLiveTimeshiftSeconds(sec)
                        }
                    }
                }

                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Decode],
                    title = stringResource(Res.string.settings_decoder_title)) {
                    VideoDecoderMode.entries.forEach { mode ->
                        DialbirdActionPill(stringResource(mode.labelRes()), selected = state.videoDecoderMode == mode, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setVideoDecoderMode(mode)
                        }
                    }
                }

                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Bitrate],
                    title = stringResource(Res.string.settings_abr_title)) {
                    AbrPolicy.entries.forEach { pol ->
                        DialbirdActionPill(stringResource(pol.labelRes()), selected = state.abrPolicy == pol, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAbrPolicy(pol)
                        }
                    }
                }

                // D-39: tunneled playback is an Android TV MediaCodec feature; libmpv (Desktop) ignores it.
                // Non-TV Android still shows the row while the flag is on so it can be switched off.
                if (showTunneledPlaybackToggle(PlatformSystemInfo.sdkInt, state.isTvDevice, state.tunneledPlayback)) {
                    SettingToggleRow(
                        title = stringResource(Res.string.settings_tunneled_title),
                        subtitle = stringResource(Res.string.settings_tunneled_subtitle),
                        checked = state.tunneledPlayback,
                        onCheckedChange = viewModel::setTunneledPlayback,
                    )
                }

                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Autoplay],
                    title = stringResource(Res.string.settings_auto_play_next_title),
                    subtitle = stringResource(Res.string.settings_auto_play_next_subtitle),
                    checked = state.autoPlayNextEpisode,
                    onCheckedChange = viewModel::setAutoPlayNextEpisode,
                )

                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Stats],
                    title = stringResource(Res.string.player_stats_for_nerds),
                    subtitle = stringResource(Res.string.settings_stats_subtitle),
                    checked = state.showStatsForNerds,
                    onCheckedChange = viewModel::setShowStatsForNerds,
                )

                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Badges],
                    title = stringResource(Res.string.player_format_badges_title),
                    subtitle = stringResource(Res.string.player_format_badges_subtitle),
                    checked = state.showFormatBadges,
                    onCheckedChange = viewModel::setShowFormatBadges,
                )

                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Margins],
                    title = stringResource(Res.string.player_sub_use_margins_title),
                    subtitle = stringResource(Res.string.player_sub_use_margins_subtitle),
                    checked = state.subUseMargins,
                    onCheckedChange = viewModel::setSubUseMargins,
                )

                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.SimpleTv],
                    title = stringResource(Res.string.settings_simple_tv_title),
                    subtitle = stringResource(Res.string.settings_simple_tv_subtitle),
                    checked = state.simpleTvMode,
                    onCheckedChange = viewModel::setSimpleTvMode,
                )

                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Rewind],
                    title = stringResource(Res.string.settings_rewind_on_resume_title),
                    subtitle = stringResource(Res.string.settings_rewind_on_resume_subtitle),
                ) {
                    SETTINGS_REWIND_ON_RESUME_OPTIONS_SEC.forEach { sec ->
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_seconds_short, sec),
                            selected = state.rewindOnResumeSec == sec,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) {
                            viewModel.setRewindOnResumeSec(sec)
                        }
                    }
                }

                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Watched],
                    title = stringResource(Res.string.settings_watched_threshold_title),
                    subtitle = stringResource(Res.string.settings_watched_threshold_subtitle),
                ) {
                    SETTINGS_WATCHED_THRESHOLD_OPTIONS_PCT.forEach { pct ->
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_percent_value, pct),
                            selected = state.watchedThresholdPercent == pct,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) {
                            viewModel.setWatchedThresholdPercent(pct)
                        }
                    }
                }

                SettingToggleRow(
                    title = stringResource(Res.string.settings_score_alerts_title),
                    subtitle = stringResource(Res.string.settings_score_alerts_subtitle),
                    checked = state.scoreAlertsEnabled,
                    onCheckedChange = viewModel::setScoreAlertsEnabled,
                )

                if (state.scoreAlertsEnabled) {
                    SettingToggleRow(
                        title = stringResource(Res.string.settings_score_alerts_spoiler_safe_title),
                        subtitle = stringResource(Res.string.settings_score_alerts_spoiler_safe_subtitle),
                        checked = state.scoreAlertsSpoilerSafe,
                        onCheckedChange = viewModel::setScoreAlertsSpoilerSafe,
                    )
                }

                if (!state.isTvDevice) {
                    SettingToggleRow(
                        title = stringResource(Res.string.settings_bg_audio_title),
                        subtitle = stringResource(
                            if (PlatformSystemInfo.sdkInt > 0) Res.string.settings_bg_audio_subtitle
                            else Res.string.settings_bg_audio_subtitle_desktop,
                        ),
                        checked = state.bgAudioEnabled,
                        onCheckedChange = viewModel::setBgAudioEnabled,
                    )
                }

                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Controls],
                    title = stringResource(Res.string.settings_controls_subtitles_title),
                    subtitle = stringResource(Res.string.settings_controls_subtitles_subtitle),
                    isRadioGroup = false,
                ) {
                    DialbirdActionPill(
                        stringResource(Res.string.settings_remote_key_mapping),
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("remote_keys"),
                    ) {
                        focusRestore.mark("remote_keys")
                        showRemoteKeyModal = true
                    }
                    DialbirdActionPill(
                        stringResource(Res.string.settings_caption_style_pct, state.captionStyle.textScalePercent),
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("caption_style"),
                    ) {
                        focusRestore.mark("caption_style")
                        showCaptionStyleModal = true
                    }
                }
            }
        }

        // 12: Audio Settings
        item(key = "card_audio") {
            SettingsCard(
                title = stringResource(Res.string.settings_audio_title),
                subtitle = stringResource(Res.string.settings_audio_subtitle),
            ) {
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Output],
                    title = stringResource(Res.string.settings_audio_output_mode)) {
                    AudioOutputMode.entries.forEach { mode ->
                        DialbirdActionPill(stringResource(mode.labelRes()), selected = state.audioOutputMode == mode, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAudioOutputMode(mode)
                        }
                    }
                }
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Stereo],
                    title = stringResource(Res.string.settings_stereo_downmix_title),
                    subtitle = stringResource(Res.string.settings_stereo_downmix_subtitle),
                    checked = state.stereoDownmix,
                    onCheckedChange = viewModel::setStereoDownmix,
                )
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Loudness],
                    title = stringResource(Res.string.player_loudness_title),
                    subtitle = stringResource(
                        if (state.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH) {
                            Res.string.player_loudness_passthrough_hint
                        } else {
                            Res.string.settings_loudness_subtitle
                        }
                    ),
                ) {
                    BroadcastLoudnessMode.entries.forEach { mode ->
                        DialbirdActionPill(
                            label = stringResource(mode.labelRes()),
                            selected = state.broadcastLoudnessMode == mode,
                            accentTint = DialbirdGold,
                            enabled = state.audioOutputMode != AudioOutputMode.HDMI_PASSTHROUGH,
                            selectable = true,
                        ) {
                            viewModel.setBroadcastLoudnessMode(mode)
                        }
                    }
                }
                OptionChipGroup(title = stringResource(Res.string.settings_global_audio_offset, state.audioSyncOffsetMs)) {
                    SETTINGS_AUDIO_OFFSET_OPTIONS_MS.forEach { ms ->
                        val lbl = if (ms > 0) stringResource(Res.string.common_ms_plus_short, ms) else stringResource(Res.string.common_ms_short, ms)
                        DialbirdActionPill(lbl, selected = state.audioSyncOffsetMs == ms, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAudioSyncOffsetMs(ms)
                        }
                    }
                }
                OptionChipGroup(title = stringResource(Res.string.player_volume_boost_label, state.audioGainPercent)) {
                    SETTINGS_AUDIO_GAIN_OPTIONS_PCT.forEach { pct ->
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_percent_value, pct),
                            selected = state.audioGainPercent == pct,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) {
                            viewModel.setAudioGainPercent(pct)
                        }
                    }
                }
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.AudioLanguage],
                    title = stringResource(Res.string.settings_preferred_vod_audio_title),
                    subtitle = stringResource(Res.string.settings_preferred_vod_audio_subtitle),
                ) {
                    VodTrackMatcher.SUPPORTED_LANGUAGE_OPTIONS.forEach { code ->
                        DialbirdActionPill(
                            label = vodTrackLanguageLabel(code),
                            selected = state.preferredVodAudioLang == code,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) {
                            viewModel.setPreferredVodAudioLang(code)
                        }
                    }
                }
                OptionChipGroup(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.CaptionLanguage],
                    title = stringResource(Res.string.settings_preferred_vod_subtitle_title),
                    subtitle = stringResource(Res.string.settings_preferred_vod_subtitle_subtitle),
                ) {
                    val subOptions = remember {
                        listOf(VodTrackMatcher.PREF_LANG_AUTO, VodTrackMatcher.PREF_LANG_OFF) +
                            VodTrackMatcher.SUPPORTED_LANGUAGE_OPTIONS.filter {
                                it != VodTrackMatcher.PREF_LANG_AUTO && it != VodTrackMatcher.PREF_LANG_OFF
                            }
                    }
                    subOptions.forEach { code ->
                        DialbirdActionPill(
                            label = vodTrackLanguageLabel(code),
                            selected = state.preferredVodSubtitleLang == code,
                            accentTint = DialbirdGold,
                            selectable = true,
                        ) {
                            viewModel.setPreferredVodSubtitleLang(code)
                        }
                    }
                }
            }
        }

        // 13: Country Channel Filter & Channel Title Optimizer
        item(key = "card_channel_filters") {
            val activeCountriesSorted = remember(state.allowedCountries) { state.allowedCountries.sorted() }
            val countrySummary = when {
                activeCountriesSorted.isEmpty() -> stringResource(Res.string.settings_country_filter_all)
                state.countryFilterMode == CountryFilterMode.EXCLUDE_SELECTED -> stringResource(
                    Res.string.settings_country_filter_excluded,
                    activeCountriesSorted.joinToString(", "),
                )
                state.countryFilterIncludeUntagged -> stringResource(
                    Res.string.settings_country_filter_active_with_untagged,
                    activeCountriesSorted.joinToString(", "),
                )
                else -> stringResource(
                    Res.string.settings_country_filter_active,
                    activeCountriesSorted.joinToString(", "),
                )
            }
            val sampleRaw = "US| ESPN HD (HEVC) [VIP]"
            val sampleCleaned = remember(
                state.titleOptimizerEnabled,
                state.titleOptimizerStripCountryPrefixes,
                state.titleOptimizerWords,
            ) {
                TitleOptimizer.cleanSingle(
                    sampleRaw,
                    TitleOptimizerConfig(
                        enabled = true,
                        stripCountryPrefixes = state.titleOptimizerStripCountryPrefixes,
                        words = state.titleOptimizerWords,
                    ),
                )
            }
            SettingsCard(
                title = stringResource(Res.string.settings_channel_filter_card_title),
                subtitle = stringResource(Res.string.settings_channel_filter_card_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(13)).focusGroup(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(SettingsInsetShape)
                        .background(DialbirdDrawerBlack)
                        .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.settings_country_filter_title),
                        color = DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = countrySummary,
                        color = if (activeCountriesSorted.isNotEmpty()) DialbirdAccentText else DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_country_filter_choose_btn),
                            selected = activeCountriesSorted.isNotEmpty(),
                            accentTint = DialbirdGold,
                            focusRequester = focusRestore.rememberRequester("country_filter_btn"),
                        ) {
                            focusRestore.mark("country_filter_btn")
                            showCountryFilterModal = true
                        }
                        if (activeCountriesSorted.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_country_filter_reset_btn),
                            ) {
                                viewModel.setAllowedCountries(emptySet())
                            }
                        }
                    }
                }
                if (activeCountriesSorted.isNotEmpty() && state.countryFilterMode == CountryFilterMode.INCLUDE_ONLY) {
                    SettingToggleRow(
                        title = stringResource(Res.string.settings_country_filter_include_untagged_title),
                        subtitle = stringResource(Res.string.settings_country_filter_include_untagged_subtitle),
                        checked = state.countryFilterIncludeUntagged,
                        onCheckedChange = viewModel::setCountryFilterIncludeUntagged,
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(DialbirdBorderSubtle.copy(alpha = 0.5f)),
                )

                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Optimize],
                    title = stringResource(Res.string.settings_title_optimizer_title),
                    subtitle = stringResource(Res.string.settings_title_optimizer_subtitle),
                    checked = state.titleOptimizerEnabled,
                    onCheckedChange = viewModel::setTitleOptimizerEnabled,
                )
                if (state.titleOptimizerEnabled) {
                    Text(
                        text = stringResource(Res.string.settings_title_optimizer_preview, sampleRaw, sampleCleaned),
                        color = DialbirdLiveGreen,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    SettingToggleRow(
                        title = stringResource(Res.string.settings_title_optimizer_strip_country_title),
                        subtitle = stringResource(Res.string.settings_title_optimizer_strip_country_subtitle),
                        checked = state.titleOptimizerStripCountryPrefixes,
                        onCheckedChange = viewModel::setTitleOptimizerStripCountryPrefixes,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_title_optimizer_edit_words_btn, state.titleOptimizerWords.size),
                            accentTint = DialbirdGold,
                            focusRequester = focusRestore.rememberRequester("title_opt_words_btn"),
                        ) {
                            focusRestore.mark("title_opt_words_btn")
                            showTitleOptimizerWordsModal = true
                        }
                    }
                }
            }
        }

        // 14: Guide, Remote, Timezone & Multi-View Hardware
        item(key = "card_guide_mv") {
            val mvBudget = state.multiViewBudget
            val recCap = viewModel.recommendedMultiViewDecoderCap
            SettingsCard(
                title = stringResource(Res.string.settings_guide_tz_mv_title),
                subtitle = stringResource(Res.string.settings_guide_tz_mv_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(14)).focusGroup(),
            ) {
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Preview],
                    title = stringResource(Res.string.settings_preview_in_guide_title),
                    subtitle = stringResource(Res.string.settings_preview_in_guide_subtitle),
                    checked = state.previewInGuide,
                    onCheckedChange = viewModel::setPreviewInGuide,
                )
                SettingToggleRow(
                    title = stringResource(Res.string.settings_auto_preview_guide_title),
                    subtitle = stringResource(Res.string.settings_auto_preview_guide_subtitle),
                    checked = state.autoPreviewInGuide,
                    enabled = state.previewInGuide,
                    onCheckedChange = viewModel::setAutoPreviewInGuide,
                )
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Clock],
                    title = stringResource(Res.string.settings_corner_clock_title),
                    subtitle = stringResource(Res.string.settings_corner_clock_subtitle),
                    checked = state.showCornerClock,
                    onCheckedChange = viewModel::setShowCornerClock,
                )
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Zap],
                    title = stringResource(Res.string.settings_invert_zap_title),
                    subtitle = stringResource(Res.string.settings_invert_zap_subtitle),
                    checked = state.invertChannelUpDown,
                    onCheckedChange = viewModel::setInvertChannelUpDown,
                )
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.TimeFormat],
                    title = stringResource(Res.string.settings_use_24h_title),
                    subtitle = stringResource(Res.string.settings_use_24h_subtitle),
                    checked = state.use24HourTime,
                    onCheckedChange = viewModel::setUse24HourTime,
                )
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.TimeZone],
                    title = stringResource(Res.string.settings_use_device_tz_title),
                    subtitle = if (state.useDeviceLocalTimezone) {
                        stringResource(Res.string.settings_using_device_tz, LocaleFormatters.bidiWrap(activeTimeZone.id, isRtl))
                    } else {
                        stringResource(
                            Res.string.settings_using_manual_tz,
                            LocaleFormatters.bidiWrap(state.manualTimezoneId.ifBlank { activeTimeZone.id }, isRtl),
                        )
                    },
                    checked = state.useDeviceLocalTimezone,
                    onCheckedChange = viewModel::setUseDeviceLocalTimezone,
                )
                if (!state.useDeviceLocalTimezone) {
                    OptionChipGroup(title = stringResource(Res.string.settings_manual_tz_override)) {
                        SETTINGS_MANUAL_TIMEZONES.forEach { (id, lblRes) ->
                            DialbirdActionPill(stringResource(lblRes), selected = state.manualTimezoneId == id, accentTint = DialbirdGold, selectable = true) {
                                viewModel.setManualTimezoneId(id)
                            }
                        }
                    }
                }
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Resume],
                    title = stringResource(Res.string.settings_auto_resume_title),
                    subtitle = stringResource(Res.string.settings_auto_resume_subtitle),
                    checked = state.autoResumeLastChannel,
                    onCheckedChange = viewModel::setAutoResumeLastChannel,
                )
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Offline],
                    title = stringResource(Res.string.settings_show_offline_title),
                    subtitle = stringResource(Res.string.settings_show_offline_subtitle),
                    checked = state.showUnhealthyFeeds,
                    onCheckedChange = viewModel::setShowUnhealthyFeeds,
                )

                OptionChipGroup(
                    title = stringResource(Res.string.settings_mv_cap_title, recCap),
                    subtitle = stringResource(
                        Res.string.settings_mv_cap_subtitle,
                        mvBudget.sourceConnectionSum,
                        mvBudget.deviceDecoderCap,
                        mvBudget.maxConcurrentTiles,
                        stringResource(if (mvBudget.isMultiViewSupported) Res.string.settings_mv_unlocked else Res.string.settings_mv_requires_two),
                    ),
                ) {
                    SETTINGS_MV_DECODER_CAPS.forEach { cap ->
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_mv_decoders_pill, cap),
                            selected = state.multiViewDecoderCap == cap,
                            accentTint = DialbirdGold,
                            selectable = true,
                            onClick = { viewModel.setMultiViewDecoderCap(cap) },
                        )
                    }
                }

                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Scaling],
                    title = stringResource(Res.string.settings_mv_smart_scaling_title),
                    subtitle = stringResource(Res.string.settings_mv_smart_scaling_subtitle),
                    checked = state.multiViewSmartScaling,
                    onCheckedChange = viewModel::setMultiViewSmartScaling,
                )
            }
        }

        item(key = "card_on_demand") {
            val jf = state.jellyfin
            SettingsCard(
                title = stringResource(Res.string.settings_on_demand_title),
                subtitle = stringResource(Res.string.settings_on_demand_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(15)).focusGroup(),
            ) {
                SettingToggleRow(
                    focusRequester = LocalSettingRequesters.current[SettingTarget.Vod],
                    title = stringResource(Res.string.settings_iptv_vod_title),
                    subtitle = stringResource(Res.string.settings_iptv_vod_subtitle),
                    checked = state.iptvVodEnabled,
                    onCheckedChange = viewModel::setIptvVodEnabled,
                    modifier = Modifier.focusProperties {
                        down = focusRestore.rememberRequester("jellyfin_cfg")
                    },
                )

                OptionChipGroup(
                    title = if (jf.isConfigured) {
                        stringResource(
                            Res.string.settings_jellyfin_status_on,
                            jf.serverName.ifBlank { jf.serverUrl },
                            jf.username.ifBlank { stringResource(Res.string.jellyfin_label) },
                        )
                    } else {
                        stringResource(Res.string.settings_jellyfin_status_off)
                    },
                    subtitle = stringResource(Res.string.settings_jellyfin_subtitle),
                    isRadioGroup = false,
                ) {
                    DialbirdActionPill(
                        label = stringResource(if (jf.isConfigured) Res.string.settings_jellyfin_reconnect else Res.string.settings_jellyfin_connect_btn),
                        selected = jf.isConfigured,
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("jellyfin_cfg"),
                    ) {
                        focusRestore.mark("jellyfin_cfg")
                        showJellyfinModal = true
                    }
                    if (jf.isConfigured) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_jellyfin_disconnect_btn),
                            accentTint = DialbirdRose,
                            focusRequester = focusRestore.rememberRequester("jellyfin_disconnect"),
                        ) {
                            focusRestore.mark("jellyfin_disconnect")
                            confirmDisconnectJellyfin = true
                        }
                    }
                }

                if (jf.isConfigured) {
                    val activePreset = com.dialbird.app.data.config.JellyfinQualityPreset.fromBitrateBps(jf.maxStreamingBitrateBps)
                    OptionChipGroup(
                        title = stringResource(Res.string.settings_jellyfin_quality_title),
                        subtitle = stringResource(Res.string.settings_jellyfin_quality_subtitle),
                    ) {
                        com.dialbird.app.data.config.JellyfinQualityPreset.entries.forEach { preset ->
                            DialbirdActionPill(
                                label = com.dialbird.app.ui.vod.jellyfinPresetLabel(preset),
                                selected = activePreset == preset,
                                accentTint = DialbirdGold,
                                selectable = true,
                                onClick = { viewModel.setJellyfinMaxBitrateBps(preset.maxBitrateBps) },
                            )
                        }
                    }
                    if (state.enabledModules.jellyfin) {
                        OptionChipGroup(
                            title = stringResource(Res.string.settings_jellyfin_skip_mode_title),
                        ) {
                            JellyfinSkipSegmentMode.entries.forEach { mode ->
                                val modeLabelRes = when (mode) {
                                    JellyfinSkipSegmentMode.OFF -> Res.string.settings_jellyfin_skip_off
                                    JellyfinSkipSegmentMode.PROMPT -> Res.string.settings_jellyfin_skip_prompt
                                    JellyfinSkipSegmentMode.AUTO_SKIP -> Res.string.settings_jellyfin_skip_auto
                                }
                                DialbirdActionPill(
                                    label = stringResource(modeLabelRes),
                                    selected = state.jellyfinSkipMode == mode,
                                    accentTint = DialbirdGold,
                                    selectable = true,
                                    onClick = { viewModel.setJellyfinSkipSegmentMode(mode) },
                                )
                            }
                        }
                    }
                }

                SettingToggleRow(
                    title = stringResource(Res.string.settings_introdb_title),
                    subtitle = stringResource(Res.string.settings_introdb_subtitle),
                    checked = state.introDbEnabled,
                    onCheckedChange = viewModel::setIntroDbEnabled,
                )

                TmdbTokenSettingsSection(
                    tmdbConfigured = state.tmdbConfigured,
                    onSaveToken = { token -> jumpScope.launch { viewModel.setTmdbReadTokenOnIo(token) } },
                )
            }
        }

        // 16: Plex & High-Quality A/V
        item(key = "card_plex_av") {
            PlexAvSettingsCard(
                state = state,
                viewModel = viewModel,
                cardModifier = Modifier.focusRequester(anchorCardRequesters.getValue(16)).focusGroup(),
                onOpenSignInModal = { showPlexSignInModal = true },
                onOpenHomeUserSwitcher = { showPlexHomeSwitcherModal = true },
                onConfirmDisconnect = { confirmDisconnectPlex = true },
                focusRestore = focusRestore,
            )
        }

        // 17: Network, DoH & Diagnostics
        item(key = "card_network_diagnostics") {
            NetworkDiagnosticsSettingsCard(
                state = state,
                viewModel = viewModel,
                activeTimeZone = activeTimeZone,
                activeLocale = activeLocale,
                cardModifier = Modifier.focusRequester(anchorCardRequesters.getValue(17)).focusGroup(),
            )
        }

        if (hiddenChannels.isNotEmpty()) {
            item(key = "card_hidden_channels") {
                // UI-P2-06: Cap inline FlowRow to 8 chips and open a virtualized LazyColumn dialog when > 8.
                val previewHidden = remember(hiddenChannels) { hiddenChannels.take(8) }
                SettingsCard(
                    title = stringResource(Res.string.settings_hidden_channels_title, hiddenChannels.size),
                    subtitle = stringResource(Res.string.settings_hidden_channels_subtitle),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        previewHidden.forEach { ch ->
                            DialbirdActionPill(stringResource(Res.string.settings_restore_channel, ch.title), accentTint = DialbirdLiveGreen) {
                                viewModel.setChannelHidden(ch.channelId, hidden = false, title = ch.title)
                            }
                        }
                        if (hiddenChannels.size > 8) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_hidden_manage_all, hiddenChannels.size),
                                selected = true,
                                accentTint = DialbirdGold,
                                focusRequester = focusRestore.rememberRequester("hidden_manage"),
                            ) {
                                focusRestore.mark("hidden_manage")
                                showAllHiddenDialog = true
                            }
                        }
                    }
                }
            }
        }
            }
        }
        }
    }

    if (showAllHiddenDialog && hiddenChannels.isNotEmpty()) {
        val closeHiddenFocus = remember { FocusRequester() }
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.settings_hidden_channels_title, hiddenChannels.size),
            onDismissRequest = { showAllHiddenDialog = false },
            maxWidth = 540.dp,
            closeFocusRequester = closeHiddenFocus,
            autoFocusCloseOnTv = true,
        ) {
            Text(stringResource(Res.string.settings_hidden_channels_subtitle), color = DialbirdTextMuted, fontSize = 13.sp)
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(hiddenChannels, key = { it.channelId }, contentType = { "hidden_ch" }) { ch ->
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_restore_channel, ch.title),
                        accentTint = DialbirdLiveGreen,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        viewModel.setChannelHidden(ch.channelId, hidden = false, title = ch.title)
                    }
                }
            }
        }
    }

    if (confirmDisablePin) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.parental_disable_pin_confirm_title),
            body = stringResource(Res.string.parental_disable_pin_confirm_body),
            confirmLabel = stringResource(Res.string.parental_turn_off_pin),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                confirmDisablePin = false
                viewModel.disableParentalControls()
            },
            onDismiss = { confirmDisablePin = false },
        )
    }

    if (showFeedback) FeedbackDialog { showFeedback = false }
    if (showPrivacy) PrivacyPolicyDialog { showPrivacy = false }
    if (showLicenses) OpenSourceLicensesDialog { showLicenses = false }
    if (state.lanSetup.isActive) {
        LanSetupModal(
            lanSetup = state.lanSetup,
            onDismiss = { viewModel.stopLanOnboarding() },
        )
    }

    editorTarget?.let { target ->
        SourceEditorDialog(
            target = target,
            secretStore = viewModel.secretStore,
            onDismiss = {
                editorTarget = null
                editorDraftRef[0] = null
            },
            onSave = viewModel::saveSourceAndSync,
            initialDraft = editorDraftRef[0]?.takeIf { it.existingSourceId == target.existing?.id },
            onDraftChanged = { editorDraftRef[0] = it },
            onDiscoverHdHomeRun = viewModel::discoverHdHomeRunTuners,
            onTestDispatcharr = viewModel::testDispatcharrConnection,
            onDiscoverDispatcharr = viewModel::discoverDispatcharrServers,
            onProbeHdHomeRun = viewModel::probeHdHomeRunBase,
            activeTimeZone = activeTimeZone,
            initialCatchupOffsetMinutes = state.sourceCatchupOffsets[target.existing?.id] ?: 0,
            onCatchupOffsetSaved = viewModel::setSourceCatchupOffsetMinutes,
        )
    }

    filterGroupsSource?.let { src ->
        SourceGroupFilterDialog(
            source = src,
            onLoadGroups = { viewModel.fetchSourceAvailableGroups(src.id) },
            onSaveGroups = { chosen -> viewModel.updateSourceIncludedGroups(src.id, chosen) },
            onDismiss = { filterGroupsSource = null },
        )
    }

    if (showTvCloneImport) {
        TvCloneImportDialog(
            onDiscoverTvs = viewModel::discoverLanCloneTvs,
            onPullAndImport = viewModel::pullLanCloneAndImport,
            onDismiss = { showTvCloneImport = false },
            onProbeFingerprint = viewModel::probeLanCloneFingerprint,
        )
    }

    // UI-P0-12: AdaptiveDialogScaffold with 3 explicit vertical options and safe Cancel focused first on TV.
    if (showTvCloneShareDialog) {
        val cancelCloneFocus = remember { FocusRequester() }
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.tv_clone_share_title),
            onDismissRequest = { showTvCloneShareDialog = false },
            maxWidth = 520.dp,
            initialFocusRequester = cancelCloneFocus,
            footer = {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_cancel),
                        focusRequester = cancelCloneFocus,
                        onClick = { showTvCloneShareDialog = false },
                    )
                }
            },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(Res.string.tv_clone_share_choose_body), color = DialbirdTextMuted, fontSize = 13.sp)
                DialbirdActionPill(
                    label = stringResource(Res.string.tv_clone_share_settings_only),
                    selected = true,
                    accentTint = DialbirdGold,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    showTvCloneShareDialog = false
                    viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = false)
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.tv_clone_share_with_creds),
                        accentTint = DialbirdRose,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        showTvCloneShareDialog = false
                        viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = true)
                    }
                    Text(
                        stringResource(Res.string.tv_clone_share_creds_warning),
                        color = DialbirdTextSubtle,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }

    if (showBackupModal) {
        BackupRestoreDialog(
            viewModel = viewModel,
            onDismiss = { showBackupModal = false },
        )
    }

    if (showRemoteKeyModal) {
        RemoteKeyMappingDialog(
            bindings = state.remoteKeyBindings,
            onSave = viewModel::setRemoteKeyBindings,
            onReset = viewModel::resetRemoteKeyBindings,
            onDismiss = { showRemoteKeyModal = false },
        )
    }

    if (showCaptionStyleModal) {
        CaptionStyleDialog(
            style = state.captionStyle,
            onSave = viewModel::setCaptionStyle,
            onReset = viewModel::resetCaptionStyle,
            onDismiss = { showCaptionStyleModal = false },
        )
    }

    if (showAddExtraEpgModal) {
        AddExtraEpgDialog(
            onAdd = viewModel::addExtraEpgSource,
            onDismiss = { showAddExtraEpgModal = false },
        )
    }

    if (showSmbDvrModal) {
        SmbDvrConfigDialog(
            smbState = state.smbDvr,
            onTest = { host, share, subdir, username, password, keepExistingPassword, allowLegacySmb2 ->
                viewModel.testSmbDvrConnection(
                    host = host,
                    share = share,
                    subdir = subdir,
                    username = username,
                    password = password,
                    keepExistingPassword = keepExistingPassword,
                    allowUnencryptedSmb2Fallback = allowLegacySmb2,
                )
            },
            onSave = { enabled, host, share, subdir, username, password, keepExistingPassword, allowLegacySmb2 ->
                viewModel.saveSmbDvrConfig(
                    enabled = enabled,
                    host = host,
                    share = share,
                    subdir = subdir,
                    username = username,
                    password = password,
                    keepExistingPassword = keepExistingPassword,
                    allowUnencryptedSmb2Fallback = allowLegacySmb2,
                )
            },
            onClear = { onCleared -> viewModel.clearSmbDvrConfig(onCleared) },
            onDismiss = { showSmbDvrModal = false },
        )
    }

    if (showJellyfinModal) {
        JellyfinConfigDialog(
            jellyfinState = state.jellyfin,
            onStartQuickConnect = viewModel::startJellyfinQuickConnect,
            onCancelQuickConnect = viewModel::cancelJellyfinQuickConnect,
            onSignInPassword = viewModel::signInJellyfinWithPassword,
            onDismiss = {
                viewModel.cancelJellyfinQuickConnect()
                showJellyfinModal = false
            },
        )
    }

    if (confirmDisconnectJellyfin) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_jellyfin_disconnect_title),
            body = stringResource(Res.string.settings_jellyfin_disconnect_body),
            confirmLabel = stringResource(Res.string.settings_jellyfin_disconnect_btn),
            destructive = true,
            onConfirm = {
                confirmDisconnectJellyfin = false
                viewModel.disconnectJellyfin()
            },
            onDismiss = { confirmDisconnectJellyfin = false },
        )
    }

    if (showPlexSignInModal) {
        PlexSignInSettingsDialog(
            state = state,
            viewModel = viewModel,
            onDismiss = {
                viewModel.cancelPlexAuth()
                showPlexSignInModal = false
            },
        )
    }

    if (showPlexHomeSwitcherModal) {
        val switchableHomeUsers = remember(
            state.plex.homeUsers,
            state.activeProfile,
            state.parent,
            state.kidsSettingsUnlocked,
        ) {
            switchablePlexHomeUsersForSettings(state)
        }
        if (switchableHomeUsers.isEmpty()) {
            LaunchedEffect(Unit) { showPlexHomeSwitcherModal = false }
        } else {
            PlexHomeUserSwitcherDialog(
                users = switchableHomeUsers,
                activeUserUuid = state.plex.activeHomeUserUuid.takeUnless { state.plex.homeSessionLocked }.orEmpty(),
                onSwitchUser = viewModel::switchPlexHomeUser,
                onDismiss = { showPlexHomeSwitcherModal = false },
            )
        }
    }

    if (confirmDisconnectPlex) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_plex_disconnect_title),
            body = stringResource(Res.string.settings_plex_disconnect_body),
            confirmLabel = stringResource(Res.string.settings_plex_disconnect_btn),
            destructive = true,
            onConfirm = {
                confirmDisconnectPlex = false
                viewModel.disconnectPlex()
            },
            onDismiss = { confirmDisconnectPlex = false },
        )
    }

    if (showCountryFilterModal) {
        CountryFilterDialog(
            selectedCountries = state.allowedCountries,
            includeUntagged = state.countryFilterIncludeUntagged,
            mode = state.countryFilterMode,
            allEnabledChannels = state.allEnabledChannels,
            onToggleCountry = viewModel::toggleAllowedCountry,
            onClearAll = { viewModel.setAllowedCountries(emptySet()) },
            onIncludeUntaggedChanged = viewModel::setCountryFilterIncludeUntagged,
            onModeChanged = viewModel::setCountryFilterMode,
            onDismiss = { showCountryFilterModal = false },
        )
    }

    if (showTitleOptimizerWordsModal) {
        TitleOptimizerWordsDialog(
            words = state.titleOptimizerWords,
            onSaveWords = viewModel::setTitleOptimizerWords,
            onResetDefaults = viewModel::resetTitleOptimizerWords,
            onDismiss = { showTitleOptimizerWordsModal = false },
        )
    }

    pendingDeleteExtraEpg?.let { epg ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_delete_epg_title),
            body = stringResource(Res.string.settings_delete_epg_body, epg.name),
            confirmLabel = stringResource(Res.string.common_delete),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                val id = epg.id
                pendingDeleteExtraEpg = null
                viewModel.deleteExtraEpgSource(id)
            },
            onDismiss = { pendingDeleteExtraEpg = null },
        )
    }

    pendingDeleteSource?.let { src ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_delete_source_title),
            body = stringResource(Res.string.settings_delete_source_body, src.name),
            confirmLabel = stringResource(Res.string.settings_delete_source_confirm),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                pendingDeleteSource = null
                viewModel.deleteSource(src.id)
            },
            onDismiss = { pendingDeleteSource = null },
        )
    }

    if (showCreateProfileDialog) {
        ProfileEditorDialog(
            existing = null,
            availableGroups = state.buckets + state.availableCustomGroups,
            onSave = { name, color, isKids, groupsJson, countryJson, pin, _, _, _, _ ->
                viewModel.createProfile(
                    name = name,
                    avatarColor = color,
                    isKidsProfile = isKids,
                    allowedGroupsJson = groupsJson,
                    countryFilterJson = countryJson,
                    pin = pin,
                )
                showCreateProfileDialog = false
            },
            onDismiss = { showCreateProfileDialog = false },
        )
    }

    editingProfileTarget?.let { target ->
        ProfileEditorDialog(
            existing = target,
            availableGroups = state.buckets + state.availableCustomGroups,
            onSave = { name, color, isKids, groupsJson, countryJson, pin, clearPinFlag, clearGroupsFlag, clearCountryFlag, authPin ->
                viewModel.updateProfile(
                    profileId = target.id,
                    name = name,
                    avatarColor = color,
                    isKidsProfile = isKids,
                    allowedGroupsJson = groupsJson,
                    countryFilterJson = countryJson,
                    pin = pin,
                    clearPin = clearPinFlag,
                    clearAllowedGroups = clearGroupsFlag,
                    clearCountryFilter = clearCountryFlag,
                    authPin = authPin,
                )
                editingProfileTarget = null
            },
            onDismiss = { editingProfileTarget = null },
            authRequirement = { changesPin, turnsOffKids, widensKidsScope ->
                ProfileController.manageAuthRequirement(
                    state = state,
                    existing = target,
                    changesPin = changesPin,
                    turnsOffKids = turnsOffKids,
                    widensKidsScope = widensKidsScope,
                    deleting = false,
                )
            },
        )
    }

    pendingDeleteProfile?.let { target ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.profiles_delete_confirm_title),
            body = stringResource(Res.string.profiles_delete_confirm_body, target.name),
            confirmLabel = stringResource(Res.string.common_delete),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                val id = target.id
                pendingDeleteProfile = null
                // D-18: a PIN-protected profile needs its own PIN or the admin/parent PIN to be deleted.
                val authRequired = ProfileController.manageAuthRequirement(
                    state = state,
                    existing = target,
                    changesPin = false,
                    turnsOffKids = false,
                    deleting = true,
                ) != ProfileController.ProfileManageAuth.NONE
                if (authRequired) {
                    pendingDeleteAuthProfile = target
                } else {
                    jumpScope.launch { viewModel.deleteProfile(id) }
                }
            },
            onDismiss = { pendingDeleteProfile = null },
        )
    }

    pendingDeleteAuthProfile?.let { target ->
        ProfilePinPromptDialog(
            title = stringResource(Res.string.profiles_delete_confirm_title),
            subtitle = stringResource(Res.string.profiles_auth_pin_body, target.name),
            onSubmitPin = { pin -> viewModel.deleteProfile(target.id, pin) },
            onSuccess = { pendingDeleteAuthProfile = null },
            onDismiss = { pendingDeleteAuthProfile = null },
            lockoutSeconds = { viewModel.pinLockoutRemainingSeconds(ProfileController.PinGate.PROFILE_MANAGEMENT) },
        )
    }

    pendingSwitchPinProfile?.let { target ->
        ProfileSwitchPinFlow(
            state = state,
            target = target,
            onSwitchProfile = { profileId, kidsExitPin, targetPin ->
                viewModel.switchProfile(profileId, kidsExitPin, targetPin)
            },
            onSuccess = { pendingSwitchPinProfile = null },
            onDismiss = { pendingSwitchPinProfile = null },
            onVerifyKidsExitPin = { pin -> viewModel.verifyKidsExitPin(pin) },
            pinLockoutSeconds = { gate -> viewModel.pinLockoutRemainingSeconds(gate) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefaultUserAgentSection(
    defaultUserAgent: String,
    onSaveUserAgent: (String) -> Unit,
) {
    var userAgentDraft by remember(defaultUserAgent) { mutableStateOf(defaultUserAgent) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(Res.string.ua_presets_label),
            color = DialbirdTextMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
        UserAgentPresetRow(
            currentUserAgent = userAgentDraft,
            includeDefaultOption = false,
            onSelectUserAgent = { presetUa ->
                userAgentDraft = presetUa
                onSaveUserAgent(presetUa)
            },
        )
        ClubhouseTextField(
            value = userAgentDraft,
            onValueChange = { userAgentDraft = it },
            label = { Text(stringResource(Res.string.settings_default_ua_label)) },
            singleLine = true,
            forceLtr = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(stringResource(Res.string.settings_save_ua), selected = true, accentTint = DialbirdGold) {
                onSaveUserAgent(userAgentDraft)
            }
            DialbirdActionPill(stringResource(Res.string.common_reset_default)) {
                userAgentDraft = StreamUrlResolver.DEFAULT_USER_AGENT
                onSaveUserAgent(StreamUrlResolver.DEFAULT_USER_AGENT)
            }
        }
    }
}

@Composable
private fun vodTrackLanguageLabel(code: String): String = when (code) {
    VodTrackMatcher.PREF_LANG_AUTO -> stringResource(Res.string.settings_vod_lang_auto)
    VodTrackMatcher.PREF_LANG_OFF -> stringResource(Res.string.common_off)
    else -> {
        val activeLocale = rememberActiveDialbirdLocale()
        remember(code, activeLocale) {
            val loc = java.util.Locale.forLanguageTag(code)
            val name = loc.getDisplayLanguage(activeLocale)
                .ifBlank { code.uppercase(java.util.Locale.US) }
            name.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(activeLocale) else ch.toString()
            }
        }
    }
}

@Composable
internal fun SettingsCard(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(SettingsCardShape)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdBorderSubtle.copy(alpha = 0.7f), SettingsCardShape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = DialbirdWhite,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(subtitle, color = DialbirdTextMuted, fontSize = 14.sp, lineHeight = 20.sp)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OptionChipGroup(
    title: String,
    subtitle: String? = null,
    isRadioGroup: Boolean = true,
    focusRequester: FocusRequester? = null,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .then(if (focusRequester == null) Modifier else Modifier.focusRequester(focusRequester).focusGroup())
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(DialbirdDrawerBlack)
            .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, color = DialbirdWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        if (!subtitle.isNullOrBlank()) {
            Text(subtitle, color = DialbirdTextSubtle, fontSize = 12.sp)
        }
        FlowRow(
            modifier = if (isRadioGroup) Modifier.selectableGroup() else Modifier,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceEntryCard(
    source: PlaylistSourceEntity,
    replayCount: Int = 0,
    guideHealthEntry: com.dialbird.app.data.ingest.SourceGuideHealthEntry? = null,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    use24HourTime: Boolean = false,
    isSyncing: Boolean,
    editFocusRequester: FocusRequester? = null,
    filterFocusRequester: FocusRequester? = null,
    deleteFocusRequester: FocusRequester? = null,
    onToggleEnabled: (Boolean) -> Unit,
    onSync: () -> Unit,
    onRetryGuide: () -> Unit = {},
    onEdit: () -> Unit,
    onFilterGroups: () -> Unit = {},
    onDelete: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val palette = LocalDialbirdColors.current
    val typeLabel = stringResource(DialbirdStringMappers.sourceTypeLabelRes(SourceType.fromString(source.sourceType)))
    val isDispatcharr = SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR
    val modeLabel = stringResource(
        if (isDispatcharr) {
            Res.string.source_dispatcharr_managed_note
        } else if (ClassificationMode.fromString(source.classificationMode) == ClassificationMode.CURATED_PASSTHROUGH) {
            Res.string.source_mode_playlist_groups
        } else {
            Res.string.source_mode_smart_classifier
        }
    )
    val enableSourceDesc = stringResource(Res.string.a11y_enable_source, source.name)
    val effectiveExpirySec = SourceExpiryPolicy.effectiveExpiryEpochSec(
        manualExpiryEpochSec = source.manualExpiryEpochSec,
        providerExpiryEpochSec = source.accountExpiryEpochSec,
    )
    val isManualExpiry = SourceExpiryPolicy.isManualOverride(source.manualExpiryEpochSec)
    // UI-P2-01: Read live minute ticker ONLY when this source actually has an expiry date.
    val expiryStatus = if (effectiveExpirySec != null) {
        val nowSec = LocalMinuteClockEpoch.current / 1000L
        SourceExpiryPolicy.classify(effectiveExpirySec, nowSec)
    } else {
        SourceExpiryStatus.NONE
    }
    val cardBorderColor = when {
        !source.enabled -> DialbirdCardDivider
        source.lastSyncError.isNotBlank() -> DialbirdRose.copy(alpha = 0.55f)
        expiryStatus == SourceExpiryStatus.EXPIRED -> DialbirdRose.copy(alpha = 0.55f)
        expiryStatus == SourceExpiryStatus.EXPIRING_SOON -> palette.warning.copy(alpha = 0.45f)
        else -> DialbirdBorderSubtle
    }
    val filteredGroupCount = remember(source.includedGroupsJson) {
        SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson).size
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(DialbirdObsidian)
            .border(1.dp, cardBorderColor, SettingsInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = source.name,
                        color = if (source.enabled) DialbirdWhite else DialbirdTextMuted,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    DialbirdMetadataTag(typeLabel, if (source.enabled) DialbirdAccentText else DialbirdTextMuted)
                    if (filteredGroupCount > 0) {
                        DialbirdMetadataTag(
                            text = stringResource(Res.string.source_groups_badge_active, filteredGroupCount),
                            tint = DialbirdAccentText,
                        )
                    }
                    if (source.enabled && guideHealthEntry != null) {
                        val healthBadge = when {
                            guideHealthEntry.lastGuideError.isNotBlank() ->
                                Res.string.guide_health_badge_stale to DialbirdRose
                            guideHealthEntry.programsParsedRaw > 0 && guideHealthEntry.programsKept == 0 ->
                                Res.string.guide_health_badge_unmatched to DialbirdGold
                            !guideHealthEntry.epgConfigured && source.lastSyncEpochSec > 0L ->
                                Res.string.guide_health_badge_no_guide to DialbirdTextMuted
                            else -> null
                        }
                        if (healthBadge != null) {
                            DialbirdMetadataTag(
                                text = stringResource(healthBadge.first),
                                tint = healthBadge.second,
                            )
                        }
                    }
                }
                val capacity = if (source.hasServerManagedConnections) {
                    stringResource(Res.string.source_dispatcharr_connections_auto)
                } else {
                    pluralStringResource(Res.plurals.source_max_streams, source.maxConnections, source.maxConnections)
                }
                Text("$modeLabel · $capacity", color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
                val replaySummary = if (replayCount > 0) " · ${pluralStringResource(Res.plurals.source_replay_count, replayCount, replayCount)}" else ""
                val readPrefix = if (source.lastSyncReadCount >= 0) "${stringResource(Res.string.source_meta_read_count, source.lastSyncReadCount)} · " else ""
                val priorityLabel = stringResource(Res.string.source_meta_priority, source.priority)
                Text(
                    text = "$readPrefix${pluralStringResource(Res.plurals.channels, source.lastSyncChannelCount, source.lastSyncChannelCount)}$replaySummary · ${pluralStringResource(Res.plurals.epg_programs, source.lastSyncEpgCount, source.lastSyncEpgCount)} · $priorityLabel",
                    color = DialbirdTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
                val neverLabel = stringResource(Res.string.guide_health_never)
                val playlistSyncSec = guideHealthEntry?.lastPlaylistSyncEpochSec?.takeIf { it > 0L }
                    ?: source.lastSyncEpochSec.takeIf { it > 0L } ?: 0L
                val guideSyncSec = guideHealthEntry?.lastGuideSuccessEpochSec?.takeIf { it > 0L }
                    ?: source.lastSyncEpochSec.takeIf { source.lastSyncEpgCount > 0 && it > 0L } ?: 0L
                if (playlistSyncSec > 0L || guideSyncSec > 0L) {
                    val zoneId = activeTimeZone.toZoneId()
                    val plLabel = if (playlistSyncSec > 0L) {
                        LocaleFormatters.formatDateTimeWithZone(playlistSyncSec * 1000L, zoneId, use24HourTime, activeLocale)
                    } else neverLabel
                    val gLabel = if (guideSyncSec > 0L) {
                        LocaleFormatters.formatDateTimeWithZone(guideSyncSec * 1000L, zoneId, use24HourTime, activeLocale)
                    } else neverLabel
                    Text(
                        text = stringResource(Res.string.guide_health_times, plLabel, gLabel),
                        color = DialbirdTextSubtle,
                        style = TabularTextStyle,
                        fontSize = 12.sp,
                    )
                }
                effectiveExpirySec?.let { expirySec ->
                    val formattedDate = remember(expirySec, activeTimeZone, activeLocale) {
                        LocaleFormatters.formatFullDate(
                            epochMillis = expirySec * 1000L,
                            zoneId = activeTimeZone.toZoneId(),
                            locale = activeLocale,
                        )
                    }
                    val isExpired = expiryStatus == SourceExpiryStatus.EXPIRED
                    val isExpiringSoon = expiryStatus == SourceExpiryStatus.EXPIRING_SOON
                    val expiryColor = when {
                        isExpired -> DialbirdRose
                        isExpiringSoon -> palette.warning
                        else -> DialbirdTextSubtle
                    }
                    val expiryText = stringResource(
                        when {
                            isExpired && isManualExpiry -> Res.string.source_expiry_expired
                            isExpiringSoon && isManualExpiry -> Res.string.source_expiry_expires_soon
                            isManualExpiry -> Res.string.source_expiry_expires
                            isExpired -> Res.string.source_account_expired
                            isExpiringSoon -> Res.string.source_account_expires_soon
                            else -> Res.string.source_account_expires
                        },
                        formattedDate,
                    )
                    Text(
                        text = expiryText,
                        color = expiryColor,
                        fontSize = 12.sp,
                        fontWeight = if (isExpired || isExpiringSoon) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
                if (source.lastSyncError.isNotBlank()) {
                    SourceErrorCalloutBox(
                        text = stringResource(Res.string.common_error_prefix, source.lastSyncError),
                        maxLines = 6,
                    )
                }
            }
            var switchFocused by remember { mutableStateOf(false) }
            Box(
                modifier = Modifier
                    .border(2.dp, if (switchFocused) ClubhouseFocus else Color.Transparent, SettingsSwitchRingShape)
                    .padding(2.dp),
            ) {
                Switch(
                    checked = source.enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier
                        .onFocusChanged { switchFocused = it.isFocused }
                        .semantics { contentDescription = enableSourceDesc },
                    colors = dialbirdSwitchColors(),
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(stringResource(Res.string.common_sync_now), enabled = !isSyncing, onClick = onSync)
            if (source.enabled) {
                DialbirdActionPill(stringResource(Res.string.guide_health_retry_btn), enabled = !isSyncing, onClick = onRetryGuide)
            }
            // Dispatcharr decides which groups/channels exist (group filter is ignored for it at sync).
            if (!isDispatcharr) {
                DialbirdActionPill(
                    label = stringResource(Res.string.source_groups_filter_btn),
                    selected = filteredGroupCount > 0,
                    accentTint = if (filteredGroupCount > 0) DialbirdGold else null,
                    enabled = !isSyncing,
                    focusRequester = filterFocusRequester,
                    onClick = onFilterGroups,
                )
            }
            DialbirdActionPill(stringResource(Res.string.common_edit), focusRequester = editFocusRequester, onClick = onEdit)
            DialbirdActionPill(stringResource(Res.string.common_delete), accentTint = DialbirdRose, selected = false, focusRequester = deleteFocusRequester, onClick = onDelete)
        }
    }
}

@Composable
fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    handleTvConfirmKey: Boolean = false,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val okArmed = remember { BooleanArray(1) }
    val keyMod = if (handleTvConfirmKey) {
        Modifier.onKeyEvent { ev ->
            if (!enabled || !isConfirmKey(ev.key)) return@onKeyEvent false
            when (ev.type) {
                KeyEventType.KeyDown -> {
                    if (ev.dialbirdRepeatCount == 0) okArmed[0] = true
                    true
                }
                KeyEventType.KeyUp -> {
                    val fire = okArmed[0] && !ev.dialbirdIsCanceled
                    okArmed[0] = false
                    if (fire) onCheckedChange(!checked)
                    true
                }
                else -> false
            }
        }
    } else {
        Modifier
    }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clip(SettingsInsetShape)
            .background(if (focused) DialbirdCardSurfaceFocused else DialbirdDrawerBlack)
            .border(
                width = if (focused) 2.dp else 0.75.dp,
                color = if (focused) ClubhouseFocus else DialbirdBorderSubtle.copy(alpha = 0.45f),
                shape = SettingsInsetShape,
            )
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) okArmed[0] = false
            }
            .then(keyMod)
            .toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = indication,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = if (enabled) DialbirdWhite else DialbirdTextMuted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = DialbirdTextSubtle, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled, colors = dialbirdSwitchColors())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupRestoreDialog(
    viewModel: DialbirdStore,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val platformUi = LocalDialbirdPlatformUi.current

    var jsonText by remember { mutableStateOf("") }
    var backupPassphrase by remember { mutableStateOf("") }
    var includesCreds by remember { mutableStateOf(false) }
    var confirmShareWithCreds by remember { mutableStateOf(false) }
    var confirmCopyWithCreds by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<String, String>?>(null) }
    var restoring by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }
    val busy = restoring || exporting || previewing
    var confirmSaveWithCreds by remember { mutableStateOf(false) }
    val initialStatus = stringResource(Res.string.settings_backup_initial_status)
    val clipLabel = stringResource(Res.string.settings_backup_clip_label)
    val shareChooserTitle = stringResource(Res.string.settings_backup_share_chooser)
    var statusText by remember { mutableStateOf(initialStatus) }
    val firstFocus = remember { FocusRequester() }

    fun updateStatus(res: StringResource, vararg args: Any) {
        scope.launch {
            statusText = getString(res, *args)
        }
    }

    fun jsonHasPlaintextSecrets(raw: String): Boolean =
        ConfigBackupCodec.containsSensitiveSecrets(raw)

    fun jsonHasSensitiveSecrets(raw: String): Boolean =
        jsonHasPlaintextSecrets(raw) || ConfigBackupCodec.isEncryptedEnvelope(raw)

    val saveFileLauncher = rememberPlatformSaveTextDocumentLauncher { outcome ->
        when (outcome) {
            DocumentSaveOutcome.SAVED -> updateStatus(Res.string.settings_backup_saved_file)
            DocumentSaveOutcome.FAILED -> updateStatus(Res.string.settings_backup_write_failed)
            // D-39: dismissing the save dialog is not an error; leave the status untouched.
            DocumentSaveOutcome.CANCELLED -> Unit
        }
    }
    val openFileLauncher = rememberPlatformOpenTextDocumentLauncher(MAX_BACKUP_FILE_BYTES) { content ->
        if (content != null) {
            jsonText = content
            confirmShareWithCreds = false
            confirmCopyWithCreds = false
            confirmSaveWithCreds = false
            updateStatus(Res.string.settings_backup_loaded_file)
        } else {
            updateStatus(Res.string.settings_backup_read_failed)
        }
    }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_backup_title),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 620.dp,
        dismissEnabled = !busy,
        initialFocusRequester = firstFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(if (confirmSaveWithCreds) Res.string.settings_backup_confirm_save_creds else Res.string.settings_backup_save_file),
                    accentTint = if (confirmSaveWithCreds) DialbirdRose else null,
                    selected = confirmSaveWithCreds,
                    enabled = !busy && jsonText.isNotBlank(),
                ) {
                    if (jsonText.isNotBlank()) {
                        if (jsonHasPlaintextSecrets(jsonText)) {
                            confirmSaveWithCreds = false
                            updateStatus(Res.string.settings_backup_refuse_plaintext_share)
                            return@DialbirdActionPill
                        }
                        val isSensitive = jsonHasSensitiveSecrets(jsonText)
                        if (isSensitive && !confirmSaveWithCreds) {
                            confirmSaveWithCreds = true
                            updateStatus(Res.string.settings_backup_warn_save_creds)
                        } else {
                            confirmSaveWithCreds = false
                            runCatching { saveFileLauncher("dialbird-backup.json", jsonText) }
                                .onFailure { updateStatus(Res.string.settings_backup_no_doc_saver) }
                        }
                    }
                }
                DialbirdActionPill(
                    label = stringResource(if (confirmCopyWithCreds) Res.string.settings_backup_confirm_copy_creds else Res.string.settings_backup_copy),
                    accentTint = if (confirmCopyWithCreds) DialbirdRose else null,
                    selected = confirmCopyWithCreds,
                    enabled = !busy && jsonText.isNotBlank(),
                ) {
                    if (jsonText.isNotBlank()) {
                        if (jsonHasPlaintextSecrets(jsonText)) {
                            confirmCopyWithCreds = false
                            updateStatus(Res.string.settings_backup_refuse_plaintext_share)
                            return@DialbirdActionPill
                        }
                        val isSensitive = jsonHasSensitiveSecrets(jsonText)
                        if (isSensitive && !confirmCopyWithCreds) {
                            confirmCopyWithCreds = true
                            updateStatus(Res.string.settings_backup_warn_copy_creds)
                        } else {
                            confirmCopyWithCreds = false
                            val copied = platformUi.copyToClipboard(clipLabel, jsonText, sensitive = isSensitive)
                            updateStatus(
                                when {
                                    !copied -> Res.string.settings_backup_action_failed
                                    isSensitive -> Res.string.settings_backup_copied_sensitive
                                    else -> Res.string.settings_backup_copied_sanitized
                                }
                            )
                        }
                    }
                }
                if (PlatformSystemInfo.sdkInt > 0) {
                    DialbirdActionPill(
                        label = stringResource(if (confirmShareWithCreds) Res.string.settings_backup_confirm_share_creds else Res.string.settings_backup_share),
                        accentTint = if (confirmShareWithCreds) DialbirdRose else null,
                        selected = confirmShareWithCreds,
                        enabled = !busy && jsonText.isNotBlank(),
                    ) {
                        if (jsonText.isNotBlank()) {
                            if (jsonHasPlaintextSecrets(jsonText)) {
                                confirmShareWithCreds = false
                                updateStatus(Res.string.settings_backup_refuse_plaintext_share)
                                return@DialbirdActionPill
                            }
                            val isSensitive = jsonHasSensitiveSecrets(jsonText)
                            if (isSensitive && !confirmShareWithCreds) {
                                confirmShareWithCreds = true
                                updateStatus(Res.string.settings_backup_warn_share_creds)
                            } else {
                                confirmShareWithCreds = false
                                if (!platformUi.sharePlainText(shareChooserTitle, jsonText)) {
                                    updateStatus(Res.string.settings_backup_action_failed)
                                }
                            }
                        }
                    }
                }
                DialbirdActionPill(
                    stringResource(if (restoring) Res.string.settings_backup_restoring else Res.string.settings_backup_preview_restore),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !busy && jsonText.isNotBlank(),
                ) {
                    if (busy) return@DialbirdActionPill
                    val payload = jsonText.trim()
                    if (payload.isEmpty()) {
                        updateStatus(Res.string.settings_backup_paste_first)
                    } else {
                        val pass = backupPassphrase.trim().takeIf { it.isNotEmpty() }
                        previewing = true
                        scope.launch {
                            try {
                                runSuspendCatching {
                                    withContext(Dispatchers.Default) {
                                        ConfigBackupCodec.decodeJson(payload, pass, allowPlaintextCredentials = false)
                                    }
                                }
                                    .onSuccess { decoded ->
                                        val credentials = decoded.sources.count { it.secrets != null }
                                        suspend fun count(label: PluralStringResource, n: Int) = getPluralString(label, n, n)
                                        val baseSummary = getString(
                                            Res.string.settings_backup_preview_summary,
                                            count(Res.plurals.sources, decoded.sources.size),
                                            count(Res.plurals.favorites, decoded.favoriteChannelIds.size),
                                            count(Res.plurals.team_records, decoded.myTeams.size),
                                            count(Res.plurals.sources, credentials),
                                        )
                                        val smbHost = decoded.settings.smbHost.trim()
                                        val smbShare = decoded.settings.smbShare.trim()
                                        val smbTarget = "$smbHost/${smbShare.ifEmpty { "*" }}"
                                        val smbHasCreds = decoded.settings.smbUsername.isNotBlank() || decoded.settings.smbPassword.isNotBlank()
                                        val smbNote = when {
                                            smbHasCreds && smbHost.isNotEmpty() -> "\n" + getString(Res.string.settings_backup_smb_note_target_creds, smbTarget)
                                            smbHasCreds -> "\n" + getString(Res.string.settings_backup_smb_note_creds_only)
                                            decoded.settings.smbEnabled && smbHost.isNotEmpty() -> "\n" + getString(Res.string.settings_backup_smb_note_target_only, smbTarget)
                                            else -> ""
                                        }
                                        preview = payload to (baseSummary + smbNote)
                                    }
                                    .onFailure { err ->
                                        statusText = when (err) {
                                            is com.dialbird.app.data.config.EncryptedBackupPassphraseRequiredException ->
                                                getString(Res.string.settings_backup_passphrase_required, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
                                            is com.dialbird.app.data.config.InvalidBackupPassphraseException ->
                                                getString(Res.string.settings_backup_passphrase_invalid)
                                            is com.dialbird.app.data.config.BackupValidationException -> when (err.code) {
                                                com.dialbird.app.data.config.BackupValidationError.TOO_LARGE -> getString(Res.string.err_backup_too_large)
                                                com.dialbird.app.data.config.BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED -> getString(Res.string.err_backup_plaintext_creds_blocked)
                                                com.dialbird.app.data.config.BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID -> getString(Res.string.err_backup_id_collision)
                                                else -> getString(Res.string.settings_backup_unsupported)
                                            }
                                            else -> getString(Res.string.settings_backup_unsupported)
                                        }
                                    }
                            } finally {
                                previewing = false
                            }
                        }
                    }
                }
            }
        },
    ) {
        PlatformDialogWindowEffect(secure = true)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val isWarningConfirm = confirmSaveWithCreds || confirmCopyWithCreds || confirmShareWithCreds
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SettingsInsetShape)
                    .background(if (isWarningConfirm) DialbirdRose.copy(alpha = 0.12f) else DialbirdObsidian)
                    .border(
                        1.dp,
                        if (isWarningConfirm) DialbirdRose.copy(alpha = 0.55f) else DialbirdCardDivider,
                        SettingsInsetShape,
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    statusText,
                    color = if (isWarningConfirm) DialbirdRose else DialbirdTextMuted,
                    fontSize = 12.sp,
                    fontWeight = if (isWarningConfirm) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    stringResource(Res.string.settings_backup_export_settings),
                    selected = !includesCreds,
                    accentTint = DialbirdGold,
                    enabled = !busy,
                    focusRequester = firstFocus,
                ) {
                    if (busy) return@DialbirdActionPill
                    exporting = true
                    scope.launch {
                        try {
                            runSuspendCatching { viewModel.exportBackupJson(includeCredentials = false) }
                                .onSuccess {
                                    includesCreds = false
                                    confirmShareWithCreds = false
                                    confirmCopyWithCreds = false
                                    confirmSaveWithCreds = false
                                    jsonText = it
                                    statusText = getString(Res.string.settings_backup_exported_sanitized)
                                }
                                .onFailure { err ->
                                    statusText = if (err is com.dialbird.app.data.config.BackupValidationException &&
                                        err.code == com.dialbird.app.data.config.BackupValidationError.TOO_LARGE
                                    ) {
                                        getString(Res.string.err_backup_too_large)
                                    } else {
                                        getString(Res.string.settings_backup_export_failed)
                                    }
                                }
                        } finally {
                            exporting = false
                        }
                    }
                }
                DialbirdActionPill(
                    stringResource(Res.string.settings_backup_export_creds),
                    selected = includesCreds && jsonText.isNotBlank(),
                    enabled = !busy,
                ) {
                    if (busy) return@DialbirdActionPill
                    val pass = backupPassphrase.trim()
                    if (pass.length < ConfigBackupCodec.MIN_PASSPHRASE_LENGTH) {
                        updateStatus(Res.string.settings_backup_passphrase_required, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
                        return@DialbirdActionPill
                    }
                    exporting = true
                    scope.launch {
                        try {
                            runSuspendCatching { viewModel.exportBackupJson(includeCredentials = true, passphrase = pass) }
                                .onSuccess {
                                    includesCreds = true
                                    confirmShareWithCreds = false
                                    confirmCopyWithCreds = false
                                    confirmSaveWithCreds = false
                                    jsonText = it
                                    statusText = getString(Res.string.settings_backup_exported_full)
                                }
                                .onFailure { err ->
                                    statusText = if (err is com.dialbird.app.data.config.BackupValidationException &&
                                        err.code == com.dialbird.app.data.config.BackupValidationError.TOO_LARGE
                                    ) {
                                        getString(Res.string.err_backup_too_large)
                                    } else {
                                        getString(Res.string.settings_backup_export_failed)
                                    }
                                }
                        } finally {
                            exporting = false
                        }
                    }
                }
                DialbirdActionPill(stringResource(Res.string.settings_backup_open_file), enabled = !busy) {
                    runCatching { openFileLauncher(arrayOf("application/json", "text/plain", "*/*")) }
                        .onFailure { updateStatus(Res.string.settings_backup_no_file_picker) }
                }
            }
            ClubhouseTextField(
                value = backupPassphrase,
                onValueChange = { backupPassphrase = it },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_backup_passphrase_label)) },
                singleLine = true,
                forceLtr = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = jsonText,
                onValueChange = { next ->
                    if (next.length > MAX_BACKUP_FILE_BYTES || (next.length * 3L > MAX_BACKUP_FILE_BYTES.toLong() && next.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_FILE_BYTES)) {
                        updateStatus(Res.string.err_backup_too_large)
                    } else {
                        jsonText = next
                        confirmShareWithCreds = false
                        confirmCopyWithCreds = false
                        confirmSaveWithCreds = false
                    }
                },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_backup_json_label)) },
                singleLine = false,
                forceLtr = true,
                minLines = 3, maxLines = 7,
                modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp, max = 210.dp),
            )
        }
    }
    preview?.let { (raw, summary) ->
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_backup_restore_dialog_title),
            body = summary,
            confirmLabel = stringResource(Res.string.settings_backup_restore_action),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = false,
            onConfirm = {
                preview = null
                restoring = true
                val pass = backupPassphrase.trim().takeIf { it.isNotEmpty() }
                scope.launch {
                    try {
                        statusText = viewModel.importBackupJson(raw, passphrase = pass)
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        throw c
                    } catch (failure: com.dialbird.app.LocalizedBackupRestoreException) {
                        statusText = getString(Res.string.settings_backup_restore_failed, failure.message.orEmpty().take(160))
                    } catch (_: Exception) {
                        statusText = getString(Res.string.settings_backup_restore_failed, getString(Res.string.err_backup_restore_generic))
                    } finally {
                        restoring = false
                    }
                }
            },
            onDismiss = { preview = null },
        )
    }
}

@Composable
fun PrivacyPolicyDialog(onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    val tv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val policyAddress = stringResource(Res.string.privacy_policy_url)
    val contactAddress = policyAddress + "#contact"
    var browserUnavailable by remember { mutableStateOf(false) }
    var scrollFocused by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    val scrollScope = rememberCoroutineScope()
    val qrMatrix by produceState<QrMatrix?>(initialValue = null, tv, policyAddress) {
        value = if (tv) {
            withContext(Dispatchers.Default) {
                LanOnboardingServer.generateQrMatrix(policyAddress, 220)
            }
        } else {
            null
        }
    }
    // UI-P2-09: Single Close button in header (auto-focused on TV) + visible ClubhouseFocus border on TV scroll body.
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_privacy_title),
        onDismissRequest = onDismiss,
        maxWidth = 580.dp,
        autoFocusCloseOnTv = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(SettingsInsetShape)
                .border(
                    width = if (tv && scrollFocused) 2.dp else 0.dp,
                    color = if (tv && scrollFocused) ClubhouseFocus else Color.Transparent,
                    shape = SettingsInsetShape,
                )
                .padding(if (tv) 6.dp else 0.dp)
                .verticalScroll(scrollState)
                .then(
                    if (tv) {
                        Modifier
                            .onFocusChanged { scrollFocused = it.isFocused }
                            .focusable()
                            .onPreviewKeyEvent { ev ->
                                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                when {
                                    ev.isDpadDownKey() -> {
                                        if (scrollState.value < scrollState.maxValue) {
                                            scrollScope.launch { scrollState.animateScrollTo((scrollState.value + 160).coerceAtMost(scrollState.maxValue)) }
                                            true
                                        } else false
                                    }
                                    ev.isDpadUpKey() -> {
                                        if (scrollState.value > 0) {
                                            scrollScope.launch { scrollState.animateScrollTo((scrollState.value - 160).coerceAtLeast(0)) }
                                            true
                                        } else false
                                    }
                                    else -> false
                                }
                            }
                    } else Modifier
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(Res.string.settings_privacy_effective), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h1), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b1), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h2), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b2), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h3), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b3), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h4), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b4), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_b5), color = DialbirdTextMuted)
            Text(stringResource(Res.string.settings_privacy_h5), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(Res.string.settings_privacy_b6), color = DialbirdTextMuted)
            Text(LocaleFormatters.bidiWrap(contactAddress, isRtl), color = DialbirdAccentText)
            val resolvedQr = qrMatrix
            if (tv && resolvedQr != null) {
                Text(stringResource(Res.string.settings_privacy_qr_hint), color = DialbirdTextMuted, fontSize = 12.sp)
                QrMatrixCanvas(
                    matrix = resolvedQr,
                    contentDescription = policyAddress,
                    modifier = Modifier.size(160.dp).background(Color.White).padding(6.dp),
                )
            } else if (!tv) {
                DialbirdActionPill(stringResource(Res.string.settings_privacy_open_public)) {
                    browserUnavailable = runCatching { uriHandler.openUri(policyAddress) }.isFailure
                }
                DialbirdActionPill(stringResource(Res.string.settings_privacy_contact)) {
                    browserUnavailable = runCatching { uriHandler.openUri(contactAddress) }.isFailure
                }
                if (browserUnavailable) Text(stringResource(Res.string.settings_privacy_browser_unavailable), color = DialbirdTextMuted)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtraEpgSourceCard(
    source: ExtraEpgSourceEntity,
    displayOrigin: String = "",
    deleteFocusRequester: FocusRequester? = null,
    onToggleEnabled: () -> Unit,
    onDelete: () -> Unit,
) {
    val enableEpgDesc = stringResource(Res.string.a11y_enable_source, source.name)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val safeOrigin = displayOrigin.ifBlank { stringResource(Res.string.settings_extra_epg_host_hidden) }
    val extraBorderColor = when {
        !source.enabled -> DialbirdCardDivider
        !source.lastError.isNullOrBlank() -> DialbirdRose.copy(alpha = 0.55f)
        else -> DialbirdBorderSubtle
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(DialbirdObsidian)
            .border(1.dp, extraBorderColor, SettingsInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(source.name, color = if (source.enabled) DialbirdWhite else DialbirdTextMuted, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(LocaleFormatters.bidiWrap(safeOrigin, isRtl), color = DialbirdTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = pluralStringResource(Res.plurals.epg_programs, source.programCount, source.programCount),
                    color = DialbirdTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
                source.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    SourceErrorCalloutBox(
                        text = stringResource(Res.string.common_error_prefix, err),
                        maxLines = 6,
                    )
                }
            }
            var switchFocused by remember { mutableStateOf(false) }
            Box(
                modifier = Modifier
                    .border(2.dp, if (switchFocused) ClubhouseFocus else Color.Transparent, SettingsSwitchRingShape)
                    .padding(2.dp),
            ) {
                Switch(
                    checked = source.enabled,
                    onCheckedChange = { onToggleEnabled() },
                    modifier = Modifier
                        .onFocusChanged { switchFocused = it.isFocused }
                        .semantics { contentDescription = enableEpgDesc },
                    colors = dialbirdSwitchColors(),
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DialbirdActionPill(stringResource(Res.string.common_delete), accentTint = DialbirdRose, focusRequester = deleteFocusRequester, onClick = onDelete)
        }
    }
}

@Composable
private fun SourceErrorCalloutBox(
    text: String,
    borderAlpha: Float = 0.38f,
    maxLines: Int = 6,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(DialbirdRose.copy(alpha = 0.10f))
            .border(1.dp, DialbirdRose.copy(alpha = borderAlpha), shape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            color = DialbirdRose,
            fontSize = 12.sp,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddExtraEpgDialog(
    onAdd: (String, String) -> String?,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val nameFocus = remember { FocusRequester() }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_add_epg_title),
        onDismissRequest = onDismiss,
        maxWidth = 540.dp,
        initialFocusRequester = nameFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), onClick = onDismiss)
                DialbirdActionPill(stringResource(Res.string.settings_add_epg_confirm), selected = true, accentTint = DialbirdGold) {
                    val err = onAdd(name, url)
                    if (err == null) onDismiss() else error = err
                }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(Res.string.settings_add_epg_body), color = DialbirdTextMuted, fontSize = 13.sp)
            ClubhouseTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(Res.string.settings_add_epg_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(nameFocus),
            )
            ClubhouseTextField(
                value = url,
                onValueChange = { url = it; error = null },
                label = { Text(stringResource(Res.string.settings_add_epg_url_label)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                singleLine = true,
                forceLtr = true,
                isError = error != null,
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let {
                Text(
                    it,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JellyfinConfigDialog(
    jellyfinState: com.dialbird.app.JellyfinUiState,
    onStartQuickConnect: (String) -> Unit,
    onCancelQuickConnect: () -> Unit,
    onSignInPassword: (String, String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var serverUrl by remember { mutableStateOf(jellyfinState.serverUrl) }
    var useQuickConnect by remember { mutableStateOf(true) }
    var username by remember { mutableStateOf(jellyfinState.username) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    val initialRevision = remember { jellyfinState.sessionRevision }
    val firstFocus = remember { FocusRequester() }
    val quickConnectActionFocus = remember { FocusRequester() }
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    var hadQuickConnectCode by remember { mutableStateOf(jellyfinState.quickConnectCode.isNotBlank()) }
    var wasAuthBusy by remember { mutableStateOf(jellyfinState.authBusy) }

    LaunchedEffect(jellyfinState.sessionRevision) {
        if (jellyfinState.sessionRevision > initialRevision && jellyfinState.isConfigured) {
            onDismiss()
        }
    }
    LaunchedEffect(isTv, useQuickConnect, jellyfinState.quickConnectCode.isNotBlank(), jellyfinState.authBusy) {
        val hasCode = jellyfinState.quickConnectCode.isNotBlank()
        if (isTv && useQuickConnect && (hasCode != hadQuickConnectCode || (wasAuthBusy && !jellyfinState.authBusy))) {
            androidx.compose.runtime.withFrameNanos { }
            val ok = runCatching { quickConnectActionFocus.requestFocus() }.isSuccess
            if (!ok) runCatching { firstFocus.requestFocus() }
        }
        hadQuickConnectCode = hasCode
        wasAuthBusy = jellyfinState.authBusy
    }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_jellyfin_dialog_title),
        onDismissRequest = onDismiss,
        maxWidth = 560.dp,
        initialFocusRequester = firstFocus,
    ) {
        PlatformDialogWindowEffect(secure = true)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ClubhouseTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                label = { Text(stringResource(Res.string.settings_jellyfin_url_label)) },
                placeholder = { Text("http://192.168.1.50:8096") },
                modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
            )

            Row(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_jellyfin_quick_connect_tab),
                    selected = useQuickConnect,
                    selectable = true,
                    role = Role.Tab,
                    accentTint = DialbirdGold,
                    onClick = { useQuickConnect = true },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_jellyfin_password_tab),
                    selected = !useQuickConnect,
                    selectable = true,
                    role = Role.Tab,
                    accentTint = DialbirdGold,
                    onClick = {
                        onCancelQuickConnect()
                        useQuickConnect = false
                    },
                )
            }

            if (useQuickConnect) {
                Text(
                    text = stringResource(Res.string.settings_jellyfin_quick_connect_hint),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )
                if (jellyfinState.quickConnectCode.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(SettingsQuickConnectShape)
                            .background(DialbirdObsidian)
                            .border(1.dp, DialbirdAccentText.copy(alpha = 0.65f), SettingsQuickConnectShape)
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = jellyfinState.quickConnectCode,
                            color = DialbirdAccentText,
                            style = TabularTextStyle,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 6.sp,
                        )
                        Text(
                            text = stringResource(Res.string.settings_jellyfin_quick_connect_waiting),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_cancel),
                            accentTint = DialbirdRose,
                            focusRequester = quickConnectActionFocus,
                            onClick = onCancelQuickConnect,
                        )
                    }
                } else {
                    DialbirdActionPill(
                        label = stringResource(
                            if (jellyfinState.authBusy) Res.string.common_loading else Res.string.settings_jellyfin_get_code_btn,
                        ),
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        enabled = !jellyfinState.authBusy && serverUrl.isNotBlank(),
                        focusRequester = quickConnectActionFocus,
                        onClick = { onStartQuickConnect(serverUrl) },
                    )
                }
            } else {
                ClubhouseTextField(
                    value = username,
                    onValueChange = { username = it },
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    label = { Text(stringResource(Res.string.source_field_username)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    label = { Text(stringResource(Res.string.source_field_password)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        label = stringResource(if (showPassword) Res.string.common_hide else Res.string.common_show),
                        onClick = { showPassword = !showPassword },
                    )
                    DialbirdActionPill(
                        label = stringResource(if (jellyfinState.authBusy) Res.string.common_loading else Res.string.settings_jellyfin_sign_in_btn),
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        enabled = !jellyfinState.authBusy && serverUrl.isNotBlank() && username.isNotBlank(),
                        onClick = { onSignInPassword(serverUrl, username, password) },
                    )
                }
            }

            jellyfinState.authError?.let { err ->
                Text(
                    err,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmbDvrConfigDialog(
    smbState: SmbDvrUiState,
    onTest: (host: String, share: String, subdir: String, username: String, password: String, keepExistingPassword: Boolean, allowLegacySmb2: Boolean) -> Unit,
    onSave: (enabled: Boolean, host: String, share: String, subdir: String, username: String, password: String, keepExistingPassword: Boolean, allowLegacySmb2: Boolean) -> Unit,
    onClear: ((Boolean) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(smbState.enabled) }
    var host by remember { mutableStateOf(smbState.host) }
    var share by remember { mutableStateOf(smbState.share) }
    var subdir by remember { mutableStateOf(smbState.subdir.ifBlank { "Dialbird" }) }
    var username by remember { mutableStateOf(smbState.username) }
    var password by remember { mutableStateOf("") }
    var passwordModified by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var allowLegacySmb2 by remember { mutableStateOf(smbState.allowUnencryptedSmb2Fallback) }
    var saving by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    var confirmClearSmb by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    val clearFocus = remember { FocusRequester() }
    val testFocus = remember { FocusRequester() }
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    var wasTesting by remember { mutableStateOf(smbState.testing) }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = confirmClearSmb,
        restoreTarget = clearFocus,
        enabled = isTv,
    )
    LaunchedEffect(smbState.testing, isTv) {
        if (wasTesting && !smbState.testing && isTv) {
            androidx.compose.runtime.withFrameNanos { }
            val ok = runCatching { testFocus.requestFocus() }.isSuccess
            if (!ok) runCatching { firstFocus.requestFocus() }
        }
        wasTesting = smbState.testing
    }

    val errHostShare = stringResource(Res.string.settings_dvr_smb_err_host_share)
    val errNonLan = stringResource(Res.string.settings_dvr_smb_err_non_lan)
    val errInvalidShare = stringResource(Res.string.settings_dvr_smb_err_invalid_share)
    val errInvalidSubdir = stringResource(Res.string.settings_dvr_smb_err_invalid_subdir)
    val errClearFailed = stringResource(Res.string.err_source_change_failed)

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_dvr_smb_dialog_title),
        onDismissRequest = { if (!saving && !clearing) onDismiss() },
        maxWidth = 580.dp,
        dismissEnabled = !saving && !clearing,
        initialFocusRequester = firstFocus,
        footer = {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    smbState.testing -> {
                        Text(
                            text = stringResource(Res.string.settings_dvr_smb_testing),
                            color = DialbirdAccentText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    localError != null -> {
                        Text(
                            localError.orEmpty(),
                            color = DialbirdRose,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    !smbState.testResultMessage.isNullOrBlank() -> {
                        val msg = smbState.testResultMessage.orEmpty()
                        val isOk = smbState.testResultOk == true
                        Text(
                            text = msg,
                            color = if (isOk) DialbirdLiveGreen else DialbirdRose,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // UI-P1-14: Gate destructive Clear behind DialbirdConfirmDialog.
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_clear),
                        accentTint = DialbirdRose,
                        enabled = !saving && !clearing && !smbState.testing,
                        focusRequester = clearFocus,
                    ) {
                        confirmClearSmb = true
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_dvr_smb_test_btn),
                        enabled = !saving && !smbState.testing && host.isNotBlank() && share.isNotBlank(),
                        focusRequester = testFocus,
                    ) {
                        localError = null
                        onTest(
                            host,
                            share,
                            subdir,
                            username,
                            password,
                            !passwordModified && smbState.hasPassword,
                            allowLegacySmb2,
                        )
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_save),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !saving && !smbState.testing,
                    ) {
                        val cleanHost = host.trim()
                        val cleanShare = share.trim()
                        val cleanSubdir = subdir.trim()
                        if (enabled && (cleanHost.isEmpty() || cleanShare.isEmpty())) {
                            localError = errHostShare
                            return@DialbirdActionPill
                        }
                        if (cleanShare.isNotEmpty() && SmbRecordingStorage.sanitizeShareName(cleanShare) == null) {
                            localError = errInvalidShare
                            return@DialbirdActionPill
                        }
                        if (SmbRecordingStorage.sanitizeSubdir(cleanSubdir) == null) {
                            localError = errInvalidSubdir
                            return@DialbirdActionPill
                        }
                        saving = true
                        localError = null
                        scope.launch {
                            try {
                                val hostAllowed = if (cleanHost.isEmpty()) true else {
                                    withContext(Dispatchers.IO) { SmbRecordingStorage.isAllowedLanSmbHost(cleanHost) }
                                }
                                if (!hostAllowed) {
                                    localError = errNonLan
                                    return@launch
                                }
                                onSave(
                                    enabled,
                                    cleanHost,
                                    cleanShare,
                                    cleanSubdir,
                                    username,
                                    password,
                                    !passwordModified && smbState.hasPassword,
                                    allowLegacySmb2,
                                )
                                onDismiss()
                            } finally {
                                saving = false
                            }
                        }
                    }
                }
            }
        },
    ) {
        PlatformDialogWindowEffect(secure = true)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(Res.string.settings_dvr_smb_dialog_body),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
            SettingToggleRow(
                title = stringResource(Res.string.settings_dvr_smb_enable_title),
                subtitle = stringResource(Res.string.settings_dvr_smb_enable_subtitle),
                checked = enabled,
                focusRequester = firstFocus,
                onCheckedChange = {
                    enabled = it
                    localError = null
                },
            )
            ClubhouseTextField(
                value = host,
                onValueChange = {
                    host = it
                    localError = null
                },
                label = { Text(stringResource(Res.string.settings_dvr_smb_host_label)) },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = share,
                onValueChange = {
                    share = it
                    localError = null
                },
                label = { Text(stringResource(Res.string.settings_dvr_smb_share_label)) },
                singleLine = true,
                forceLtr = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = subdir,
                onValueChange = {
                    subdir = it
                    localError = null
                },
                label = { Text(stringResource(Res.string.settings_dvr_smb_subdir_label)) },
                singleLine = true,
                forceLtr = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            ClubhouseTextField(
                value = username,
                onValueChange = {
                    username = it
                    localError = null
                },
                label = { Text(stringResource(Res.string.source_field_username)) },
                singleLine = true,
                forceLtr = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = password,
                onValueChange = {
                    password = it
                    passwordModified = true
                    localError = null
                },
                label = { Text(stringResource(Res.string.source_field_password)) },
                supportingText = if (smbState.hasPassword && !passwordModified && password.isEmpty()) {
                    { Text(stringResource(Res.string.settings_dvr_smb_password_saved_hint)) }
                } else null,
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            DialbirdActionPill(
                label = stringResource(if (showPassword) Res.string.source_hide_password else Res.string.source_show_password),
                selected = showPassword,
            ) {
                showPassword = !showPassword
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            SettingToggleRow(
                title = stringResource(Res.string.settings_dvr_smb_legacy_title),
                subtitle = stringResource(Res.string.settings_dvr_smb_legacy_subtitle),
                checked = allowLegacySmb2,
                onCheckedChange = { allowLegacySmb2 = it },
            )
        }
    }

    if (confirmClearSmb) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_dvr_smb_clear_confirm_title),
            body = stringResource(Res.string.settings_dvr_smb_clear_confirm_body),
            confirmLabel = stringResource(Res.string.common_clear),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                if (clearing) return@DialbirdConfirmDialog
                clearing = true
                localError = null
                onClear { success ->
                    clearing = false
                    confirmClearSmb = false
                    if (success) {
                        enabled = false
                        host = ""
                        share = ""
                        subdir = "Dialbird"
                        username = ""
                        password = ""
                        passwordModified = false
                        showPassword = false
                        allowLegacySmb2 = false
                        localError = null
                    } else {
                        localError = errClearFailed
                    }
                }
            },
            onDismiss = { confirmClearSmb = false },
        )
    }
}

private enum class RemoteButtonSlot(val labelRes: StringResource) {
    RED(Res.string.remote_slot_red),
    GREEN(Res.string.remote_slot_green),
    YELLOW(Res.string.remote_slot_yellow),
    BLUE(Res.string.remote_slot_blue),
    OK_LONG(Res.string.remote_slot_ok_long),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteKeyMappingDialog(
    bindings: RemoteKeyBindings,
    onSave: (RemoteKeyBindings) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedSlot by remember { mutableStateOf(RemoteButtonSlot.RED) }
    val firstFocus = remember { FocusRequester() }
    val currentAction = when (selectedSlot) {
        RemoteButtonSlot.RED -> bindings.red
        RemoteButtonSlot.GREEN -> bindings.green
        RemoteButtonSlot.YELLOW -> bindings.yellow
        RemoteButtonSlot.BLUE -> bindings.blue
        RemoteButtonSlot.OK_LONG -> bindings.okLongPress
    }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_remote_key_mapping),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OptionChipGroup(
                title = stringResource(Res.string.remote_step_select_button),
                subtitle = stringResource(Res.string.remote_step_select_button_sub),
            ) {
                RemoteButtonSlot.entries.forEachIndexed { idx, slot ->
                    val assigned = when (slot) {
                        RemoteButtonSlot.RED -> bindings.red
                        RemoteButtonSlot.GREEN -> bindings.green
                        RemoteButtonSlot.YELLOW -> bindings.yellow
                        RemoteButtonSlot.BLUE -> bindings.blue
                        RemoteButtonSlot.OK_LONG -> bindings.okLongPress
                    }
                    DialbirdActionPill(
                        label = stringResource(
                            Res.string.remote_slot_assigned,
                            stringResource(slot.labelRes),
                            stringResource(DialbirdStringMappers.remoteKeyActionLabelRes(assigned)),
                        ),
                        selected = selectedSlot == slot,
                        accentTint = DialbirdGold,
                        selectable = true,
                        focusRequester = if (idx == 0) firstFocus else null,
                        onClick = { selectedSlot = slot },
                    )
                }
            }
            OptionChipGroup(
                title = stringResource(Res.string.remote_step_assign_action, stringResource(selectedSlot.labelRes)),
            ) {
                RemoteKeyAction.entries.forEach { action ->
                    DialbirdActionPill(
                        label = stringResource(DialbirdStringMappers.remoteKeyActionLabelRes(action)),
                        selected = currentAction == action,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = {
                            val next = when (selectedSlot) {
                                RemoteButtonSlot.RED -> bindings.copy(red = action)
                                RemoteButtonSlot.GREEN -> bindings.copy(green = action)
                                RemoteButtonSlot.YELLOW -> bindings.copy(yellow = action)
                                RemoteButtonSlot.BLUE -> bindings.copy(blue = action)
                                RemoteButtonSlot.OK_LONG -> bindings.copy(okLongPress = action)
                            }
                            onSave(next)
                        },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(stringResource(Res.string.remote_reset_defaults), onClick = onReset)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CaptionStyleDialog(
    style: CaptionStylePrefs,
    onSave: (CaptionStylePrefs) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val norm = style.normalized()
    val firstFocus = remember { FocusRequester() }
    val previewFontSp = (16f * (norm.textScalePercent / 100f)).coerceIn(11f, 30f).sp
    val previewBg = Color.Black.copy(alpha = (norm.bgAlphaPercent / 100f).coerceIn(0f, 1f))
    val previewShadow = when (norm.edgeType) {
        1 -> Shadow(color = Color.Black, offset = Offset(0f, 0f), blurRadius = 6f)
        2 -> Shadow(color = Color.Black, offset = Offset(2f, 2f), blurRadius = 4f)
        else -> null
    }
    val offsetLabel = if (norm.offsetMs > 0L) {
        stringResource(Res.string.common_ms_plus_short, norm.offsetMs.toInt())
    } else {
        stringResource(Res.string.common_ms_short, norm.offsetMs.toInt())
    }

    // UI-P0-13 & UI-P1-11: AdaptiveDialogScaffold with pinned live preview above scroll body + circular color swatches.
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.caption_style_title),
        onDismissRequest = onDismiss,
        maxWidth = 600.dp,
        initialFocusRequester = firstFocus,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(SettingsInsetShape)
                .background(SettingsCinemaPreviewBrush)
                .border(1.dp, DialbirdBorderSubtle, SettingsInsetShape)
                .padding(14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(Res.string.caption_live_preview),
                color = Color(norm.textColorArgb),
                fontSize = previewFontSp,
                style = TextStyle(shadow = previewShadow),
                modifier = Modifier
                    .clip(SettingsCaptionPreviewChipShape)
                    .background(previewBg)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OptionChipGroup(title = stringResource(Res.string.caption_text_size, norm.textScalePercent)) {
                CaptionStylePresets.TEXT_SCALE_PERCENTS.forEachIndexed { idx, pct ->
                    DialbirdActionPill(
                        stringResource(Res.string.common_percent_value, pct),
                        selected = norm.textScalePercent == pct,
                        accentTint = DialbirdGold,
                        selectable = true,
                        focusRequester = if (idx == 0) firstFocus else null,
                    ) {
                        onSave(norm.copy(textScalePercent = pct))
                    }
                }
            }
            OptionChipGroup(title = stringResource(Res.string.caption_text_color)) {
                SETTINGS_CAPTION_COLOR_OPTIONS.forEach { (labelRes, argb) ->
                    val swatchColor = Color(argb)
                    DialbirdActionPill(
                        label = stringResource(labelRes),
                        selected = norm.textColorArgb == argb,
                        accentTint = DialbirdGold,
                        selectable = true,
                        leadingIcon = {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(swatchColor)
                                    .border(1.dp, Color(0x880A110E), CircleShape),
                            )
                        },
                    ) {
                        onSave(norm.copy(textColorArgb = argb))
                    }
                }
            }
            OptionChipGroup(title = stringResource(Res.string.caption_bg_opacity, norm.bgAlphaPercent)) {
                CaptionStylePresets.BG_ALPHA_PERCENTS.forEach { alpha ->
                    DialbirdActionPill(stringResource(Res.string.common_percent_value, alpha), selected = norm.bgAlphaPercent == alpha, accentTint = DialbirdGold, selectable = true) {
                        onSave(norm.copy(bgAlphaPercent = alpha))
                    }
                }
            }
            OptionChipGroup(title = stringResource(Res.string.caption_edge_style)) {
                CaptionStylePresets.EDGE_TYPES.forEach { edge ->
                    val labelRes = when (edge) {
                        0 -> Res.string.caption_edge_none
                        2 -> Res.string.caption_edge_drop_shadow
                        else -> Res.string.caption_edge_outline
                    }
                    DialbirdActionPill(stringResource(labelRes), selected = norm.edgeType == edge, accentTint = DialbirdGold, selectable = true) {
                        onSave(norm.copy(edgeType = edge))
                    }
                }
            }
            OptionChipGroup(
                title = stringResource(Res.string.caption_timing_offset, offsetLabel),
                subtitle = stringResource(Res.string.caption_timing_offset_sub),
                isRadioGroup = false,
            ) {
                CaptionStylePresets.OFFSET_STEP_DELTAS_MS.forEach { delta ->
                    if (delta == 0L) {
                        DialbirdActionPill(stringResource(Res.string.common_ms_short, 0), selected = norm.offsetMs == 0L, accentTint = DialbirdGold) {
                            onSave(norm.copy(offsetMs = 0L))
                        }
                    } else {
                        val lbl = if (delta > 0L) {
                            stringResource(Res.string.common_ms_plus_short, delta.toInt())
                        } else {
                            stringResource(Res.string.common_ms_short, delta.toInt())
                        }
                        DialbirdActionPill(lbl) {
                            onSave(norm.copy(offsetMs = (norm.offsetMs + delta).coerceIn(-10_000L, 10_000L)))
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(stringResource(Res.string.common_reset_default), onClick = onReset)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CountryFilterDialog(
    selectedCountries: Set<String>,
    includeUntagged: Boolean,
    mode: CountryFilterMode,
    allEnabledChannels: List<com.dialbird.app.data.db.ChannelEntity>,
    onToggleCountry: (String) -> Unit,
    onClearAll: () -> Unit,
    onIncludeUntaggedChanged: (Boolean) -> Unit,
    onModeChanged: (CountryFilterMode) -> Unit,
    onDismiss: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val detectedCountries by androidx.compose.runtime.produceState(
        initialValue = emptyList<Pair<String, Int>>(),
        key1 = allEnabledChannels,
    ) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            CountryChannelFilter.discoverCatalogCountries(allEnabledChannels)
        }
    }
    val detectedCodes = remember(detectedCountries) { detectedCountries.map { it.first }.toSet() }
    val q = search.trim()
    val filteredDetected = remember(detectedCountries, q) {
        if (q.isEmpty()) detectedCountries
        else detectedCountries.filter { (code, _) ->
            code.contains(q, ignoreCase = true) || CountryChannelFilter.labelForCode(code).contains(q, ignoreCase = true)
        }
    }
    val filteredPopular = remember(detectedCodes, q) {
        CountryChannelFilter.POPULAR_COUNTRIES
            .filter { it.code !in detectedCodes }
            .filter { preset ->
                q.isEmpty() || preset.code.contains(q, ignoreCase = true) || preset.label.contains(q, ignoreCase = true)
            }
    }
    val firstFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_country_filter_dialog_title),
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_country_filter_mode_include),
                    selected = mode == CountryFilterMode.INCLUDE_ONLY,
                    accentTint = DialbirdGold,
                    selectable = true,
                    role = Role.RadioButton,
                    focusRequester = firstFocus,
                    onClick = { onModeChanged(CountryFilterMode.INCLUDE_ONLY) },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_country_filter_mode_exclude),
                    selected = mode == CountryFilterMode.EXCLUDE_SELECTED,
                    accentTint = DialbirdGold,
                    selectable = true,
                    role = Role.RadioButton,
                    onClick = { onModeChanged(CountryFilterMode.EXCLUDE_SELECTED) },
                )
            }
            Text(
                text = stringResource(
                    if (mode == CountryFilterMode.EXCLUDE_SELECTED) {
                        Res.string.settings_country_filter_dialog_subtitle_exclude
                    } else {
                        Res.string.settings_country_filter_dialog_subtitle
                    },
                ),
                color = DialbirdTextMuted,
                fontSize = 12.sp,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_country_filter_all),
                    selected = selectedCountries.isEmpty(),
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = onClearAll,
                )
            }
            if (mode == CountryFilterMode.INCLUDE_ONLY) {
                SettingToggleRow(
                    title = stringResource(Res.string.settings_country_filter_include_untagged_title),
                    subtitle = stringResource(Res.string.settings_country_filter_include_untagged_subtitle),
                    checked = includeUntagged,
                    onCheckedChange = onIncludeUntaggedChanged,
                )
            }
            ClubhouseTextField(
                value = search,
                onValueChange = { search = it },
                label = { Text(stringResource(Res.string.settings_country_filter_search_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val chipAccentTint = if (mode == CountryFilterMode.EXCLUDE_SELECTED) DialbirdRose else DialbirdGold
            if (filteredDetected.isNotEmpty()) {
                Text(
                    text = stringResource(Res.string.settings_country_filter_detected_header),
                    color = DialbirdWhite,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    filteredDetected.forEach { (code, count) ->
                        val isSelected = code in selectedCountries
                        DialbirdActionPill(
                            label = stringResource(
                                Res.string.settings_country_filter_chip_count,
                                CountryChannelFilter.labelForCode(code),
                                count,
                            ),
                            selected = isSelected,
                            selectable = true,
                            role = Role.Checkbox,
                            accentTint = chipAccentTint,
                            onClick = { onToggleCountry(code) },
                        )
                    }
                }
            }
            if (filteredPopular.isNotEmpty()) {
                Text(
                    text = stringResource(Res.string.settings_country_filter_popular_header),
                    color = DialbirdWhite,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    filteredPopular.forEach { preset ->
                        val isSelected = preset.code in selectedCountries
                        DialbirdActionPill(
                            label = preset.label,
                            selected = isSelected,
                            selectable = true,
                            role = Role.Checkbox,
                            accentTint = chipAccentTint,
                            onClick = { onToggleCountry(preset.code) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TitleOptimizerWordsDialog(
    words: List<String>,
    onSaveWords: (List<String>) -> Unit,
    onResetDefaults: () -> Unit,
    onDismiss: () -> Unit,
) {
    var draftWord by remember { mutableStateOf("") }
    val firstFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_title_optimizer_dialog_title),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(Res.string.settings_title_optimizer_dialog_subtitle),
                color = DialbirdTextMuted,
                fontSize = 12.sp,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ClubhouseTextField(
                    value = draftWord,
                    onValueChange = { if (it.length <= TitleOptimizer.MAX_WORD_LENGTH) draftWord = it },
                    label = { Text(stringResource(Res.string.settings_title_optimizer_add_label)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f).focusRequester(firstFocus),
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_title_optimizer_add_btn),
                    accentTint = DialbirdLiveGreen,
                    onClick = {
                        val trimmed = draftWord.trim()
                        if (trimmed.isNotEmpty()) {
                            onSaveWords(words + trimmed)
                            draftWord = ""
                        }
                    },
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                words.forEach { token ->
                    DialbirdActionPill(
                        label = "$token ✕",
                        accentTint = DialbirdRose,
                        onClick = { onSaveWords(words.filterNot { it.equals(token, ignoreCase = true) }) },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_title_optimizer_reset_btn),
                    accentTint = DialbirdGold,
                    onClick = onResetDefaults,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfilesSettingsCard(
    state: MainUiState,
    cardModifier: Modifier = Modifier,
    onSwitchProfile: (UserProfileEntity) -> Unit,
    onOpenProfilePicker: () -> Unit,
    onAddProfile: () -> Unit,
    onEditProfile: (UserProfileEntity) -> Unit,
    onDeleteProfile: (UserProfileEntity) -> Unit,
    onLockKidsSettings: () -> Unit,
    focusRestore: com.dialbird.app.ui.TvFocusRestoreScope? = null,
) {
    SettingsCard(
        title = stringResource(Res.string.profiles_card_title),
        subtitle = stringResource(Res.string.profiles_card_subtitle),
        modifier = cardModifier,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.profiles_add_profile),
                selected = true,
                accentTint = DialbirdGold,
                focusRequester = focusRestore?.rememberRequester("prof_add"),
                onClick = {
                    focusRestore?.mark("prof_add")
                    onAddProfile()
                },
            )
            if (state.profiles.size > 1) {
                DialbirdActionPill(
                    label = stringResource(Res.string.profiles_switch_btn),
                    accentTint = DialbirdAccentText,
                    focusRequester = focusRestore?.rememberRequester("prof_switch"),
                    onClick = {
                        focusRestore?.mark("prof_switch")
                        onOpenProfilePicker()
                    },
                )
            }
            if (state.activeProfile.isKidsProfile && state.kidsSettingsUnlocked) {
                DialbirdActionPill(
                    label = stringResource(Res.string.profiles_lock_kids_settings),
                    accentTint = DialbirdLiveGreen,
                    onClick = onLockKidsSettings,
                )
            }
        }
        state.profiles.forEach { profile ->
            val isActive = profile.id == state.activeProfile.id
            val canDelete = profile.id != UserProfileEntity.DEFAULT_ID && !isActive
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SettingsInsetShape)
                    .background(DialbirdDrawerBlack)
                    .border(0.75.dp, if (isActive) DialbirdGold.copy(alpha = 0.65f) else DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ProfileAvatarBadge(name = profile.name, avatarColorHex = profile.avatarColor, size = 34.dp)
                    Text(
                        text = profile.name,
                        color = DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (profile.isKidsProfile) {
                        DialbirdMetadataTag(stringResource(Res.string.profiles_kids_badge), DialbirdLiveGreen)
                    }
                    if (isActive) {
                        DialbirdMetadataTag(stringResource(Res.string.profiles_active_badge), DialbirdGold)
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!isActive) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.profiles_switch_btn),
                            accentTint = DialbirdLiveGreen,
                            focusRequester = focusRestore?.rememberRequester("prof_switch_${profile.id}"),
                            onClick = {
                                focusRestore?.mark("prof_switch_${profile.id}")
                                onSwitchProfile(profile)
                            },
                        )
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_edit),
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore?.rememberRequester("prof_edit_${profile.id}"),
                        onClick = {
                            focusRestore?.mark("prof_edit_${profile.id}")
                            onEditProfile(profile)
                        },
                    )
                    if (canDelete) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_delete),
                            accentTint = DialbirdRose,
                            focusRequester = focusRestore?.rememberRequester("prof_del_${profile.id}"),
                            onClick = {
                                focusRestore?.mark("prof_del_${profile.id}")
                                onDeleteProfile(profile)
                            },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TmdbTokenSettingsSection(
    tmdbConfigured: Boolean,
    onSaveToken: (String) -> Unit,
) {
    var tokenDraft by remember { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(DialbirdDrawerBlack)
            .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(Res.string.settings_tmdb_title),
                color = DialbirdWhite,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            DialbirdMetadataTag(
                text = stringResource(if (tmdbConfigured) Res.string.settings_tmdb_status_saved else Res.string.settings_tmdb_status_empty),
                tint = if (tmdbConfigured) DialbirdLiveGreen else DialbirdTextMuted,
            )
        }
        Text(
            text = stringResource(Res.string.settings_tmdb_subtitle),
            color = DialbirdTextMuted,
            fontSize = 12.sp,
        )
        ClubhouseTextField(
            value = tokenDraft,
            onValueChange = { tokenDraft = it },
            label = { Text(stringResource(Res.string.settings_tmdb_token_label)) },
            singleLine = true,
            forceLtr = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.settings_tmdb_save_btn),
                selected = true,
                accentTint = DialbirdGold,
                enabled = tokenDraft.trim().isNotEmpty(),
                onClick = {
                    onSaveToken(tokenDraft.trim())
                    tokenDraft = ""
                },
            )
            if (tmdbConfigured) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_tmdb_clear_btn),
                    accentTint = DialbirdRose,
                    onClick = {
                        tokenDraft = ""
                        onSaveToken("")
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UserSyncSettingsCard(
    syncConfig: UserSyncConfig,
    syncStatus: UserSyncStatus,
    smbDvr: SmbDvrUiState,
    activeTimeZone: java.util.TimeZone,
    use24HourTime: Boolean,
    activeLocale: java.util.Locale,
    cardModifier: Modifier = Modifier,
    onConfigureSmbDvr: () -> Unit,
    onSaveSyncConfig: suspend (config: UserSyncConfig, passwordOrToken: String?, passphrase: String?) -> Boolean,
    onTestConnection: () -> Unit,
    onSyncNow: () -> Unit,
    onClearSync: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var isSaving by remember { mutableStateOf(false) }
    var confirmClearSync by remember { mutableStateOf(false) }
    var selectedBackend by remember(syncConfig.backend, syncConfig.enabled) {
        mutableStateOf(if (syncConfig.enabled) syncConfig.backend else UserSyncBackend.NONE)
    }
    var webDavUrl by remember(syncConfig.webDavBaseUrl) { mutableStateOf(syncConfig.webDavBaseUrl) }
    var webDavUser by remember(syncConfig.webDavUsername) { mutableStateOf(syncConfig.webDavUsername) }
    var webDavPass by remember { mutableStateOf("") }
    var allowLanHttp by remember(syncConfig.webDavAllowPrivateLanHttp) { mutableStateOf(syncConfig.webDavAllowPrivateLanHttp) }
    var smbPath by remember(syncConfig.smbRelativePath) { mutableStateOf(syncConfig.smbRelativePath.ifBlank { "DialbirdSync/dialbird-sync.json" }) }
    var passphraseDraft by remember { mutableStateOf("") }

    SettingsCard(
        title = stringResource(Res.string.settings_user_sync_title),
        subtitle = stringResource(Res.string.settings_user_sync_subtitle),
        modifier = cardModifier,
    ) {
        Text(
            text = stringResource(Res.string.settings_e2e_sync_expanded_hint),
            color = DialbirdTextMuted,
            fontSize = 12.sp,
        )
        OptionChipGroup(title = stringResource(Res.string.settings_user_sync_backend_label)) {
            DialbirdActionPill(
                label = stringResource(Res.string.settings_user_sync_backend_disabled),
                selected = selectedBackend == UserSyncBackend.NONE,
                accentTint = DialbirdGold,
                selectable = true,
            ) { selectedBackend = UserSyncBackend.NONE }
            DialbirdActionPill(
                label = stringResource(Res.string.settings_user_sync_backend_smb),
                selected = selectedBackend == UserSyncBackend.SMB_NAS,
                accentTint = DialbirdGold,
                selectable = true,
            ) { selectedBackend = UserSyncBackend.SMB_NAS }
            DialbirdActionPill(
                label = stringResource(Res.string.settings_user_sync_backend_webdav),
                selected = selectedBackend == UserSyncBackend.WEBDAV,
                accentTint = DialbirdGold,
                selectable = true,
            ) { selectedBackend = UserSyncBackend.WEBDAV }
        }

        if (selectedBackend == UserSyncBackend.SMB_NAS) {
            val smbReady = smbDvr.enabled && smbDvr.host.isNotBlank() && smbDvr.share.isNotBlank()
            Text(
                text = if (smbReady) {
                    stringResource(Res.string.settings_user_sync_smb_status_ready, "\\\\${smbDvr.host}\\${smbDvr.share}")
                } else {
                    stringResource(Res.string.settings_user_sync_smb_status_missing)
                },
                color = if (smbReady) DialbirdLiveGreen else DialbirdGold,
                fontSize = 12.sp,
            )
            if (!smbReady) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_dvr_smb_configure),
                    accentTint = DialbirdGold,
                    onClick = onConfigureSmbDvr,
                )
            }
            ClubhouseTextField(
                value = smbPath,
                onValueChange = { smbPath = it },
                label = { Text(stringResource(Res.string.settings_user_sync_smb_path_label)) },
                singleLine = true,
                forceLtr = true,
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (selectedBackend == UserSyncBackend.WEBDAV) {
            ClubhouseTextField(
                value = webDavUrl,
                onValueChange = { webDavUrl = it },
                label = { Text(stringResource(Res.string.settings_user_sync_webdav_url_label)) },
                singleLine = true,
                forceLtr = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = webDavUser,
                onValueChange = { webDavUser = it },
                label = { Text(stringResource(Res.string.settings_user_sync_webdav_user_label)) },
                singleLine = true,
                forceLtr = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = webDavPass,
                onValueChange = { webDavPass = it },
                label = { Text(stringResource(Res.string.settings_user_sync_webdav_pass_label)) },
                supportingText = if (syncStatus.hasPassword) {
                    { Text(stringResource(Res.string.settings_user_sync_webdav_pass_saved_hint)) }
                } else {
                    null
                },
                singleLine = true,
                forceLtr = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            SettingToggleRow(
                title = stringResource(Res.string.settings_user_sync_webdav_lan_http_title),
                subtitle = stringResource(Res.string.settings_user_sync_webdav_lan_http_subtitle),
                checked = allowLanHttp,
                onCheckedChange = { allowLanHttp = it },
            )
        }

        if (selectedBackend != UserSyncBackend.NONE) {
            ClubhouseTextField(
                value = passphraseDraft,
                onValueChange = { passphraseDraft = it },
                label = { Text(stringResource(Res.string.settings_user_sync_passphrase_label)) },
                supportingText = if (syncStatus.hasPassphrase) {
                    { Text(stringResource(Res.string.settings_user_sync_passphrase_saved_hint)) }
                } else {
                    null
                },
                singleLine = true,
                forceLtr = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.settings_user_sync_save_btn),
                selected = true,
                accentTint = DialbirdGold,
                enabled = !isSaving && !syncStatus.isSyncing && !syncStatus.isTesting,
                onClick = {
                    val candidate = syncConfig.copy(
                        enabled = selectedBackend != UserSyncBackend.NONE,
                        backend = selectedBackend,
                        webDavBaseUrl = webDavUrl.trim(),
                        webDavUsername = webDavUser.trim(),
                        webDavAllowPrivateLanHttp = allowLanHttp,
                        smbRelativePath = smbPath.trim().ifBlank { "DialbirdSync/dialbird-sync.json" },
                    )
                    scope.launch {
                        isSaving = true
                        try {
                            val saved = onSaveSyncConfig(
                                candidate,
                                webDavPass.takeIf { it.isNotEmpty() },
                                passphraseDraft.takeIf { it.isNotEmpty() },
                            )
                            if (saved) {
                                webDavPass = ""
                                passphraseDraft = ""
                            }
                        } finally {
                            isSaving = false
                        }
                    }
                },
            )
            DialbirdActionPill(
                label = stringResource(if (syncStatus.isTesting) Res.string.settings_user_sync_testing else Res.string.settings_user_sync_test_btn),
                enabled = syncStatus.isConfigured && !syncStatus.isTesting && !syncStatus.isSyncing,
                accentTint = DialbirdAccentText,
                onClick = onTestConnection,
            )
            DialbirdActionPill(
                label = stringResource(if (syncStatus.isSyncing) Res.string.settings_user_sync_syncing else Res.string.settings_user_sync_now_btn),
                enabled = syncStatus.isConfigured && !syncStatus.isSyncing && !syncStatus.isTesting,
                accentTint = DialbirdLiveGreen,
                onClick = onSyncNow,
            )
            if (syncStatus.isConfigured || syncConfig.backend != UserSyncBackend.NONE) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_user_sync_clear_btn),
                    accentTint = DialbirdRose,
                    enabled = !syncStatus.isSyncing && !syncStatus.isTesting,
                    onClick = { confirmClearSync = true },
                )
            }
        }

        if (confirmClearSync) {
            DialbirdConfirmDialog(
                title = stringResource(Res.string.settings_user_sync_clear_btn),
                body = stringResource(Res.string.settings_user_sync_subtitle),
                confirmLabel = stringResource(Res.string.settings_user_sync_clear_btn),
                destructive = true,
                onConfirm = {
                    confirmClearSync = false
                    selectedBackend = UserSyncBackend.NONE
                    webDavPass = ""
                    passphraseDraft = ""
                    onClearSync()
                },
                onDismiss = { confirmClearSync = false },
            )
        }

        val lastSyncLabel = if (syncStatus.lastSyncEpochMs > 0L) {
            stringResource(
                Res.string.settings_user_sync_last_sync,
                LocaleFormatters.formatDateTimeWithZone(syncStatus.lastSyncEpochMs, activeTimeZone.toZoneId(), use24HourTime, activeLocale),
            )
        } else {
            stringResource(Res.string.settings_user_sync_never)
        }
        Text(text = lastSyncLabel, color = DialbirdTextMuted, fontSize = 12.sp)
        if (syncStatus.lastSyncSummary.isNotBlank()) {
            Text(text = syncStatus.lastSyncSummary, color = DialbirdLiveGreen, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
        syncStatus.testMessage?.takeIf { it.isNotBlank() }?.let { msg ->
            val msgColor = when (syncStatus.testOk) {
                true -> DialbirdLiveGreen
                false -> DialbirdRose
                null -> DialbirdAccentText
            }
            Text(text = msg, color = msgColor, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
        syncStatus.lastSyncError?.takeIf { it.isNotBlank() }?.let { err ->
            Text(text = err, color = DialbirdRose, fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NetworkDiagnosticsSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    activeLocale: Locale,
    cardModifier: Modifier = Modifier,
) {
    SettingsCard(
        title = stringResource(Res.string.settings_speed_test_title),
        subtitle = stringResource(Res.string.settings_doh_subtitle),
        modifier = cardModifier,
    ) {
        ProviderDiagnosticsPanel(state, viewModel)
        SettingToggleRow(
            title = stringResource(Res.string.settings_doh_title),
            subtitle = stringResource(Res.string.settings_doh_subtitle),
            checked = state.dohEnabled,
            onCheckedChange = { enabled -> viewModel.setDohSettings(enabled, state.dohProvider) },
        )

        if (state.dohEnabled) {
            OptionChipGroup(title = stringResource(Res.string.settings_doh_provider_label)) {
                DohProvider.entries.forEach { provider ->
                    DialbirdActionPill(
                        label = provider.displayName,
                        selected = state.dohProvider == provider,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = { viewModel.setDohSettings(true, provider) },
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(SettingsInsetShape)
                .background(DialbirdDrawerBlack)
                .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(if (state.speedTest.isRunning) Res.string.common_syncing else Res.string.settings_speed_test_run),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !state.speedTest.isRunning,
                    onClick = { viewModel.runNetworkSpeedTest() },
                )
                if (state.speedTest.isRunning) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_cancel),
                        accentTint = DialbirdRose,
                        onClick = { viewModel.cancelNetworkSpeedTest() },
                    )
                }
                if (state.speedTest.history.isNotEmpty() && !state.speedTest.isRunning) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_clear),
                        onClick = { viewModel.clearSpeedTestHistory() },
                    )
                }
            }
            state.speedTest.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(text = err, color = DialbirdRose, fontSize = 12.sp)
            }
            state.speedTest.lastResult?.let { res ->
                val mbpsText = String.format(Locale.ROOT, "%.2f Mbps", res.downloadMbps)
                val summary = listOfNotNull(
                    res.targetLabel.takeIf { it.isNotBlank() },
                    mbpsText,
                    stringResource(Res.string.common_ms_short, res.latencyMs),
                    res.protocol.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                Text(
                    text = summary,
                    color = DialbirdLiveGreen,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (state.speedTest.history.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.speedTest.history.take(5).forEach { entry ->
                        val whenLabel = LocaleFormatters.formatDateTimeWithZone(
                            epochMillis = entry.testedAtEpochMs,
                            zoneId = activeTimeZone.toZoneId(),
                            use24Hour = state.use24HourTime,
                            locale = activeLocale,
                        )
                        val mbpsText = String.format(Locale.ROOT, "%.2f Mbps", entry.downloadMbps)
                        Text(
                            text = "$whenLabel · $mbpsText · ${stringResource(Res.string.common_ms_short, entry.latencyMs)}",
                            color = DialbirdTextMuted,
                            style = TabularTextStyle,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }

        ChannelDiagnostics30sCard(
            diagnosticsFlow = viewModel.channelDiagnostics30sFlow,
            activePlayerChannelId = state.singlePlayer.activeChannelId,
            lastChannelId = state.lastChannelId,
            visibleChannels = state.visibleChannels,
            allEnabledChannels = state.allEnabledChannels,
            onRunDiagnostics = viewModel::runChannelDiagnostics30s,
            onCancelDiagnostics = viewModel::cancelChannelDiagnostics30s,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChannelDiagnostics30sCard(
    diagnosticsFlow: kotlinx.coroutines.flow.StateFlow<ChannelDiagnostics30sState>,
    activePlayerChannelId: String,
    lastChannelId: String?,
    visibleChannels: List<com.dialbird.app.data.db.ChannelEntity>,
    allEnabledChannels: List<com.dialbird.app.data.db.ChannelEntity>,
    onRunDiagnostics: (String) -> Unit,
    onCancelDiagnostics: () -> Unit,
) {
    val diag by diagnosticsFlow.collectAsStateMultiplatform()
    val diagChannelId = remember(
        diag.channelId,
        activePlayerChannelId,
        lastChannelId,
        visibleChannels,
    ) {
        diag.channelId.ifBlank {
            activePlayerChannelId.ifBlank {
                lastChannelId ?: visibleChannels.firstOrNull()?.channelId.orEmpty()
            }
        }
    }
    val diagChannelTitle = remember(diag.channelTitle, diagChannelId, visibleChannels, allEnabledChannels) {
        diag.channelTitle.ifBlank {
            visibleChannels.firstOrNull { it.channelId == diagChannelId }?.title
                ?: allEnabledChannels.firstOrNull { it.channelId == diagChannelId }?.title
                ?: diagChannelId
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(DialbirdDrawerBlack)
            .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (diagChannelTitle.isNotBlank()) {
            Text(
                text = diagChannelTitle,
                color = DialbirdWhite,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (diag.isRunning) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_channel_diag_30s_stop),
                    selected = true,
                    accentTint = DialbirdRose,
                    onClick = onCancelDiagnostics,
                )
            } else {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_channel_diag_30s_run),
                    selected = true,
                    accentTint = DialbirdAccentText,
                    enabled = diagChannelId.isNotBlank(),
                    onClick = { onRunDiagnostics(diagChannelId) },
                )
            }
        }
        if (diag.isRunning) {
            val latest = diag.samples.lastOrNull()
            val liveLine = if (latest != null) {
                val fpsText = String.format(Locale.ROOT, "%.1f", latest.fps)
                "${diag.elapsedSec}/${stringResource(Res.string.common_seconds_short, diag.totalDurationSec)} · ${latest.bitrateKbps} kbps · ${fpsText} fps"
            } else {
                "${diag.elapsedSec}/${stringResource(Res.string.common_seconds_short, diag.totalDurationSec)}"
            }
            Text(
                text = liveLine,
                color = DialbirdAccentText,
                style = TabularTextStyle,
                fontSize = 12.sp,
            )
        }
        diag.error?.takeIf { it.isNotBlank() }?.let { err ->
            Text(text = err, color = DialbirdRose, fontSize = 12.sp)
        }
        diag.report?.let { report ->
            val avgFpsText = String.format(Locale.ROOT, "%.1f", report.avgFps)
            Text(
                text = "${report.channelTitle} · ${report.avgBitrateKbps} kbps (${report.minBitrateKbps}–${report.maxBitrateKbps}) · ${avgFpsText} fps · ${report.bufferStabilityScore}/100",
                color = DialbirdLiveGreen,
                style = TabularTextStyle,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(Res.string.player_stats_rebuffers_line, report.totalRebuffers, report.totalAudioUnderruns),
                color = DialbirdTextMuted,
                style = TabularTextStyle,
                fontSize = 11.sp,
            )
        }
    }
}
