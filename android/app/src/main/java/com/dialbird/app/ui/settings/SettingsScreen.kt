package com.dialbird.app.ui.settings

import android.content.ClipData
import com.dialbird.app.i18n.labelRes
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.Image
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.BoxWithConstraints
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.PlayQualityPolicies
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import com.dialbird.app.LocalLaunchDvrFolderPicker
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.R
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.ui.toAndroidBitmap
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CaptionStylePresets
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import androidx.annotation.StringRes
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.AbrPolicy
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.BroadcastLoudnessMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInk
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.dialbirdSwitchColors
import com.dialbird.app.ui.theme.formatMinuteOfDay
import com.dialbird.app.ui.theme.isConfirmKey
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.TimeZone

private const val MAX_BACKUP_FILE_BYTES = ConfigBackupCodec.MAX_BACKUP_BYTES
private val SettingsCardShape = RoundedCornerShape(16.dp)
private val SettingsInsetShape = RoundedCornerShape(10.dp)
private val SettingsSwitchRingShape = RoundedCornerShape(20.dp)
private val SettingsQuickConnectShape = RoundedCornerShape(12.dp)
private val SettingsCaptionPreviewChipShape = RoundedCornerShape(4.dp)
private val SettingsCinemaPreviewBrush = Brush.verticalGradient(
    listOf(Color(0xFF14211D), Color(0xFF0A120F), Color(0xFF070B09)),
)
private val SETTINGS_COMMERCIAL_SKIP_MODES = listOf(
    CommercialSkipMode.OFF to R.string.common_off,
    CommercialSkipMode.PROMPT to R.string.settings_dvr_ad_skip_prompt,
    CommercialSkipMode.AUTO_SKIP to R.string.settings_dvr_ad_skip_auto,
)
private val SETTINGS_AFR_DELAY_OPTIONS_MS = listOf(0, 1000, 2000, 3000)
private val SETTINGS_AUDIO_OFFSET_OPTIONS_MS = listOf(-200, -100, -50, 0, 50, 100, 200)
private val SETTINGS_MV_DECODER_CAPS = listOf(1, 2, 3, 4)
private val SETTINGS_CAPTION_COLOR_OPTIONS = listOf(
    R.string.caption_color_white to 0xFFFFFFFF.toInt(),
    R.string.caption_color_yellow to 0xFFFFE066.toInt(),
    R.string.caption_color_cyan to 0xFF67E8F9.toInt(),
    R.string.caption_color_mint to 0xFF86EFAC.toInt(),
)
private val SETTINGS_MANUAL_TIMEZONES = listOf(
    "America/New_York" to R.string.settings_tz_eastern,
    "America/Chicago" to R.string.settings_tz_central,
    "America/Denver" to R.string.settings_tz_mountain,
    "America/Los_Angeles" to R.string.settings_tz_pacific,
    "America/Anchorage" to R.string.settings_tz_alaska,
    "Pacific/Honolulu" to R.string.settings_tz_hawaii,
    "America/Mexico_City" to R.string.settings_tz_mexico_city,
    "America/Sao_Paulo" to R.string.settings_tz_sao_paulo,
    "Europe/London" to R.string.settings_tz_uk_utc,
    "Europe/Madrid" to R.string.settings_tz_madrid,
    "Europe/Paris" to R.string.settings_tz_paris,
    "Asia/Riyadh" to R.string.settings_tz_riyadh,
    "Asia/Dubai" to R.string.settings_tz_dubai,
    "Asia/Kolkata" to R.string.settings_tz_india_ist,
    "Asia/Shanghai" to R.string.settings_tz_china_cst,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    viewModel: MainViewModel,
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
    var showCountryFilterModal by remember { mutableStateOf(false) }
    var showTitleOptimizerWordsModal by remember { mutableStateOf(false) }
    var filterGroupsSource by remember { mutableStateOf<PlaylistSourceEntity?>(null) }
    var showTvCloneImport by remember { mutableStateOf(false) }
    var showTvCloneShareDialog by remember { mutableStateOf(false) }
    var confirmDisablePin by remember { mutableStateOf(false) }
    var showAllHiddenDialog by remember { mutableStateOf(false) }
    val activeTimeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId) {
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
        showSmbDvrModal || showJellyfinModal || confirmDisconnectJellyfin || showCountryFilterModal || showTitleOptimizerWordsModal ||
        filterGroupsSource != null || showTvCloneImport || showTvCloneShareDialog ||
        state.lanSetup.isActive || confirmDisablePin || showAllHiddenDialog
    RestoreFocusOnOverlayDismiss(
        overlayOpen = anyModalOpen,
        restoreTargetProvider = { focusRestore.restoreTarget() },
        enabled = state.isTvDevice,
    )

    if (pinOpen) ParentPinDialog(viewModel, create = !state.parent.enabled) { pinOpen = false }
    if (state.parent.restricted) {
        val unlockKey = "unlock_settings"
        com.dialbird.app.ui.theme.DialbirdInfoCard(
            title = stringResource(R.string.parental_on_title),
            body = stringResource(R.string.parental_on_body),
            actionLabel = stringResource(R.string.parental_unlock_settings),
            onAction = {
                focusRestore.mark(unlockKey)
                pinOpen = true
            },
            actionFocusRequester = focusRestore.rememberRequester(unlockKey),
        )
        return
    }
    if (restrictionsOpen) ParentRestrictions(state, viewModel) { restrictionsOpen = false }
    val hiddenChannels = remember(state.channelPrefs, state.allEnabledChannels) {
        val hiddenIds = state.channelPrefs.values.filter { it.hidden }.mapTo(HashSet()) { it.channelId }
        if (hiddenIds.isEmpty()) emptyList() else state.allEnabledChannels.filter { it.channelId in hiddenIds }
    }

    fun openSourceEditor(target: SourceEditorTarget, focusKey: String) {
        focusRestore.mark(focusKey)
        editorDraftRef[0] = null
        editorTarget = target
    }

    // Grid item indices for UI-P3-02 quick category anchor rail:
    // 0: Sources, 1: Extra EPG, 2: Background Refresh, 3: Appearance, 4: DVR Storage,
    // 5: Parental Controls, 6: Personalization & Backup, 7: Help & Privacy,
    // 8: Playback & Video, 9: Audio, 10: Channel Filters & Titles, 11: Guide & Multi-View,
    // 12: On-Demand VOD & Jellyfin, 13: Hidden Channels (optional)
    val categoryAnchors = remember {
        listOf(
            R.string.settings_cat_sources to 0,
            R.string.settings_cat_appearance to 3,
            R.string.settings_cat_dvr_parental to 4,
            R.string.settings_cat_backup_privacy to 6,
            R.string.settings_cat_playback_audio to 8,
            R.string.settings_channel_filter_card_title to 10,
            R.string.settings_cat_guide_mv to 11,
            R.string.settings_cat_on_demand to 12,
        )
    }
    val anchorCardRequesters = remember(categoryAnchors) {
        categoryAnchors.associate { it.second to FocusRequester() }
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
            val activeAnchorTarget by remember(gridState, categoryAnchors) {
                derivedStateOf {
                    val lastTarget = categoryAnchors.last().second
                    val visibleItems = gridState.layoutInfo.visibleItemsInfo
                    if (!gridState.canScrollForward && visibleItems.any { it.index >= lastTarget }) {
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
                    items(categoryAnchors, key = { it.first }, contentType = { "settings_cat" }) { (labelRes, targetIndex) ->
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
        // 0: IPTV Playlist & EPG Sources
        item(key = "card_sources") {
            SettingsCard(
                title = stringResource(R.string.settings_sources_title, state.sources.size),
                subtitle = stringResource(R.string.settings_sources_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(0)).focusGroup(),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        stringResource(R.string.settings_paste_import_m3u),
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("add_m3u"),
                    ) {
                        openSourceEditor(SourceEditorTarget(null, SourceType.M3U_PLAYLIST), "add_m3u")
                    }
                    DialbirdActionPill(
                        stringResource(R.string.onboarding_add_stalker),
                        focusRequester = focusRestore.rememberRequester("add_stalker"),
                    ) { openSourceEditor(SourceEditorTarget(null, SourceType.STALKER), "add_stalker") }
                    DialbirdActionPill(
                        stringResource(R.string.onboarding_add_xtream),
                        focusRequester = focusRestore.rememberRequester("add_xtream"),
                    ) { openSourceEditor(SourceEditorTarget(null, SourceType.XTREAM), "add_xtream") }
                    DialbirdActionPill(
                        stringResource(R.string.onboarding_add_hdhomerun),
                        focusRequester = focusRestore.rememberRequester("add_hdhr"),
                    ) { openSourceEditor(SourceEditorTarget(null, SourceType.HDHOMERUN), "add_hdhr") }
                    DialbirdActionPill(
                        stringResource(R.string.onboarding_add_dispatcharr),
                        focusRequester = focusRestore.rememberRequester("add_dispatcharr"),
                    ) { openSourceEditor(SourceEditorTarget(null, SourceType.DISPATCHARR), "add_dispatcharr") }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        stringResource(R.string.settings_pair_qr),
                        focusRequester = focusRestore.rememberRequester("lan_pair"),
                    ) {
                        focusRestore.mark("lan_pair")
                        viewModel.startLanOnboarding()
                    }
                    DialbirdActionPill(
                        stringResource(R.string.settings_lan_editor_btn),
                        focusRequester = focusRestore.rememberRequester("lan_editor"),
                    ) {
                        focusRestore.mark("lan_editor")
                        viewModel.startLanOnboarding()
                    }
                    DialbirdActionPill(
                        stringResource(if (state.isSyncing) R.string.common_syncing else R.string.settings_sync_all),
                        enabled = !state.isSyncing && state.sources.any { it.enabled },
                        onClick = { viewModel.syncAllSources() },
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

        // 1: Extra XMLTV EPG Sources
        item(key = "card_extra_epg") {
            SettingsCard(
                title = stringResource(R.string.settings_extra_epg_title, state.extraEpgSources.size),
                subtitle = stringResource(R.string.settings_extra_epg_subtitle),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(
                        stringResource(R.string.settings_add_xmltv_feed),
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("add_epg"),
                    ) {
                        focusRestore.mark("add_epg")
                        showAddExtraEpgModal = true
                    }
                    if (state.extraEpgSources.any { it.enabled }) {
                        DialbirdActionPill(
                            label = stringResource(if (state.isSyncing) R.string.common_syncing else R.string.settings_sync_extra_epg),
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

        // 2: Background Refresh & Fast Startup Cache
        item(key = "card_bg_sync") {
            SettingsCard(
                title = stringResource(R.string.settings_bg_sync_card_title),
                subtitle = stringResource(R.string.settings_bg_sync_card_subtitle),
            ) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_bg_sync_enable_title),
                    subtitle = stringResource(R.string.settings_bg_sync_enable_subtitle),
                    checked = state.bgSyncEnabled,
                    onCheckedChange = viewModel::setBgSyncEnabled,
                )
                if (state.bgSyncEnabled) {
                    OptionChipGroup(
                        title = stringResource(R.string.settings_bg_sync_scope_title),
                        subtitle = stringResource(R.string.settings_bg_sync_scope_subtitle),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(R.string.settings_bg_sync_scope_full),
                            selected = state.bgSyncScope == BackgroundSyncScope.FULL_CATALOG_AND_EPG,
                            accentTint = DialbirdGold,
                            selectable = true,
                            onClick = { viewModel.setBgSyncScope(BackgroundSyncScope.FULL_CATALOG_AND_EPG) },
                        )
                        DialbirdActionPill(
                            label = stringResource(R.string.settings_bg_sync_scope_epg_only),
                            selected = state.bgSyncScope == BackgroundSyncScope.EPG_ONLY,
                            accentTint = DialbirdGold,
                            selectable = true,
                            onClick = { viewModel.setBgSyncScope(BackgroundSyncScope.EPG_ONLY) },
                        )
                    }
                    OptionChipGroup(
                        title = stringResource(R.string.settings_bg_refresh_title),
                        subtitle = stringResource(R.string.settings_bg_refresh_subtitle),
                    ) {
                        BackgroundSyncPolicy.INTERVAL_OPTIONS_HOURS.forEach { hrs ->
                            DialbirdActionPill(
                                label = stringResource(R.string.common_every_hours, hrs),
                                selected = state.epgRefreshIntervalHours == hrs,
                                accentTint = DialbirdGold,
                                selectable = true,
                                onClick = { viewModel.setEpgRefreshIntervalHours(hrs) },
                            )
                        }
                    }
                }
                SettingToggleRow(
                    title = stringResource(R.string.settings_sync_on_launch_title),
                    subtitle = stringResource(R.string.settings_sync_on_launch_subtitle),
                    checked = state.syncOnLaunch,
                    onCheckedChange = viewModel::setSyncOnLaunch,
                )
                SettingToggleRow(
                    title = stringResource(R.string.settings_sync_metered_title),
                    subtitle = stringResource(R.string.settings_sync_metered_subtitle),
                    checked = state.syncOnMetered,
                    onCheckedChange = viewModel::setSyncOnMetered,
                )
                val cacheStats = state.startupCacheStats
                val cacheSubtitle = when {
                    state.parent.enabled -> stringResource(R.string.settings_startup_cache_parental_sub)
                    !state.startupCatalogCacheEnabled -> stringResource(R.string.settings_startup_cache_disabled_sub)
                    cacheStats.exists -> {
                        val sizeKb = ((cacheStats.sizeBytes + 1023L) / 1024L).coerceAtLeast(1L)
                        stringResource(
                            R.string.settings_startup_cache_stats_sub,
                            cacheStats.channelCount,
                            cacheStats.epgChannelCount,
                            sizeKb,
                        )
                    }
                    else -> stringResource(R.string.settings_startup_cache_empty_sub)
                }
                SettingToggleRow(
                    title = stringResource(R.string.settings_startup_cache_title),
                    subtitle = cacheSubtitle,
                    checked = state.startupCatalogCacheEnabled,
                    onCheckedChange = viewModel::setStartupCatalogCacheEnabled,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.sources.any { it.enabled }) {
                        DialbirdActionPill(
                            label = stringResource(if (state.isSyncing) R.string.common_syncing else R.string.settings_refresh_epg_only_btn),
                            selected = true,
                            accentTint = DialbirdGold,
                            enabled = !state.isSyncing,
                            onClick = { viewModel.syncEpgOnlyNow() },
                        )
                    }
                    if (cacheStats.exists) {
                        DialbirdActionPill(
                            label = stringResource(R.string.settings_startup_cache_clear_btn),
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

        // 3: Appearance, Language, OLED Dark Mode & Schedule
        item(key = "card_appearance") {
            SettingsCard(
                title = stringResource(R.string.settings_appearance_title),
                subtitle = stringResource(R.string.settings_appearance_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(3)).focusGroup(),
            ) {
                OptionChipGroup(
                    title = stringResource(R.string.common_language),
                    subtitle = stringResource(R.string.settings_language_subtitle),
                ) {
                    DialbirdActionPill(
                        label = stringResource(R.string.common_system_default),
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
                OptionChipGroup(title = stringResource(R.string.settings_theme_mode)) {
                    AppThemeMode.entries.forEach { mode ->
                        DialbirdActionPill(
                            label = stringResource(if (state.isTvDevice && mode == AppThemeMode.LIGHT) R.string.theme_daylight_tv else mode.labelRes()),
                            selected = state.themeMode == mode,
                            accentTint = DialbirdGold,
                            selectable = true,
                            onClick = { viewModel.setThemeMode(mode) },
                        )
                    }
                }
                if (state.themeMode == AppThemeMode.SCHEDULED) {
                    OptionChipGroup(
                        title = stringResource(R.string.settings_light_mode_start, formatMinuteOfDay(state.themeLightStartMin, state.use24HourTime, activeLocale)),
                        subtitle = stringResource(R.string.settings_light_mode_subtitle),
                        isRadioGroup = false,
                    ) {
                        DialbirdActionPill(stringResource(R.string.settings_step_minus_1h)) { viewModel.setThemeLightStartMin(state.themeLightStartMin - 60) }
                        DialbirdActionPill(stringResource(R.string.settings_step_minus_30m)) { viewModel.setThemeLightStartMin(state.themeLightStartMin - 30) }
                        DialbirdActionPill(stringResource(R.string.settings_step_plus_30m)) { viewModel.setThemeLightStartMin(state.themeLightStartMin + 30) }
                        DialbirdActionPill(stringResource(R.string.settings_step_plus_1h)) { viewModel.setThemeLightStartMin(state.themeLightStartMin + 60) }
                    }
                    OptionChipGroup(
                        title = stringResource(R.string.settings_oled_dark_start, formatMinuteOfDay(state.themeDarkStartMin, state.use24HourTime, activeLocale)),
                        subtitle = stringResource(R.string.settings_oled_dark_subtitle),
                        isRadioGroup = false,
                    ) {
                        DialbirdActionPill(stringResource(R.string.settings_step_minus_1h)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin - 60) }
                        DialbirdActionPill(stringResource(R.string.settings_step_minus_30m)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin - 30) }
                        DialbirdActionPill(stringResource(R.string.settings_step_plus_30m)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin + 30) }
                        DialbirdActionPill(stringResource(R.string.settings_step_plus_1h)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin + 60) }
                    }
                }
            }
        }

        // 4: DVR Storage & Overtime Padding
        item(key = "card_dvr") {
            val isExternal = !state.dvrSafTreeUri.isNullOrBlank()
            SettingsCard(
                title = stringResource(R.string.settings_dvr_title),
                subtitle = stringResource(R.string.settings_dvr_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(4)).focusGroup(),
            ) {
                OptionChipGroup(
                    title = if (isExternal) {
                        stringResource(
                            R.string.settings_dvr_storage_external,
                            state.dvrSafFolderLabel ?: stringResource(R.string.settings_dvr_selected_folder_fallback),
                        )
                    } else {
                        stringResource(R.string.settings_dvr_storage_internal)
                    },
                    subtitle = stringResource(if (isExternal) R.string.settings_dvr_storage_external_sub else R.string.settings_dvr_storage_internal_sub),
                    isRadioGroup = false,
                ) {
                    DialbirdActionPill(
                        label = stringResource(R.string.settings_dvr_choose_external),
                        selected = isExternal,
                        accentTint = DialbirdGold,
                        enabled = launchDvrFolderPicker != null,
                    ) {
                        launchDvrFolderPicker?.invoke {}
                    }
                    if (isExternal) {
                        DialbirdActionPill(stringResource(R.string.settings_dvr_reset_internal)) {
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
                        stringResource(R.string.settings_dvr_smb_status_on, smbDisplayPath)
                    } else {
                        stringResource(R.string.settings_dvr_smb_status_off)
                    },
                    subtitle = stringResource(R.string.settings_dvr_smb_subtitle),
                    isRadioGroup = false,
                ) {
                    DialbirdActionPill(
                        label = stringResource(R.string.settings_dvr_smb_configure),
                        selected = smbActive,
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("smb_dvr"),
                    ) {
                        focusRestore.mark("smb_dvr")
                        showSmbDvrModal = true
                    }
                    if (smbActive) {
                        DialbirdActionPill(
                            label = stringResource(if (state.isSyncingNasLibrary) R.string.common_syncing else R.string.recordings_nas_sync_btn),
                            enabled = !state.isSyncingNasLibrary,
                        ) {
                            viewModel.syncSharedNasDvrLibrary()
                        }
                    }
                }
                OptionChipGroup(
                    title = stringResource(R.string.settings_dvr_ad_skip_title),
                    subtitle = stringResource(R.string.settings_dvr_ad_skip_subtitle),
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
                    title = stringResource(R.string.settings_dvr_ad_jump_title),
                    subtitle = stringResource(R.string.settings_dvr_ad_jump_subtitle),
                ) {
                    CommercialSkipPolicy.JUMP_OPTIONS_SEC.forEach { sec ->
                        val lbl = if (sec < 60) {
                            stringResource(R.string.common_seconds_short, sec)
                        } else {
                            stringResource(R.string.common_minutes_short, sec / 60)
                        }
                        DialbirdActionPill(lbl, selected = state.commercialJumpSec == sec, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setCommercialJumpSeconds(sec)
                        }
                    }
                }
                OptionChipGroup(
                    title = stringResource(R.string.settings_dvr_pre_padding_title),
                    subtitle = stringResource(R.string.settings_dvr_pre_padding_sub),
                ) {
                    DvrPaddingPolicy.PRE_OPTIONS_MIN.forEach { mins ->
                        val lbl = stringResource(R.string.common_minutes_short, mins)
                        DialbirdActionPill(lbl, selected = state.dvrPrePaddingMin == mins, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setDvrPadding(mins, state.dvrPostPaddingMin)
                        }
                    }
                }
                OptionChipGroup(
                    title = stringResource(R.string.settings_dvr_post_padding_title),
                    subtitle = stringResource(R.string.settings_dvr_post_padding_sub),
                ) {
                    DvrPaddingPolicy.POST_OPTIONS_MIN.forEach { mins ->
                        val lbl = if (mins == 0) stringResource(R.string.common_minutes_short, 0) else stringResource(R.string.common_minutes_plus_short, mins)
                        DialbirdActionPill(lbl, selected = state.dvrPostPaddingMin == mins, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setDvrPadding(state.dvrPrePaddingMin, mins)
                        }
                    }
                }
            }
        }

        // 5: Parental Controls
        item(key = "card_parental") {
            SettingsCard(
                stringResource(R.string.parental_card_title),
                stringResource(if (state.parent.enabled) R.string.parental_card_unlocked_sub else R.string.parental_card_disabled_sub),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.parent.enabled) {
                        DialbirdActionPill(
                            stringResource(R.string.parental_restricted_content),
                            selected = true,
                            focusRequester = focusRestore.rememberRequester("parent_restrictions"),
                        ) {
                            focusRestore.mark("parent_restrictions")
                            restrictionsOpen = true
                        }
                        DialbirdActionPill(stringResource(R.string.parental_lock_now)) { viewModel.lockParentalControls() }
                        // UI-P1-14: Gate "Turn off PIN" behind destructive confirmation dialog.
                        DialbirdActionPill(
                            stringResource(R.string.parental_turn_off_pin),
                            accentTint = DialbirdRose,
                            focusRequester = focusRestore.rememberRequester("parent_off"),
                        ) {
                            focusRestore.mark("parent_off")
                            confirmDisablePin = true
                        }
                    } else DialbirdActionPill(
                        stringResource(R.string.parental_set_pin),
                        focusRequester = focusRestore.rememberRequester("parent_set_pin"),
                    ) {
                        focusRestore.mark("parent_set_pin")
                        pinOpen = true
                    }
                }
                BiometricParentalToggleRow(state = state, viewModel = viewModel)
            }
        }
        // 6: Quick Setup, Onboarding & Backup
        item(key = "card_personalization_backup") {
            SettingsCard(
                title = stringResource(R.string.settings_personalization_title),
                subtitle = stringResource(R.string.settings_personalization_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(6)).focusGroup(),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialbirdActionPill(stringResource(R.string.settings_cities_markets_count, state.selectedMetros.size)) {
                        viewModel.openOnboardingWizard(startStep = 1)
                    }
                    DialbirdActionPill(stringResource(R.string.settings_leagues_count, state.enabledLeagues.size)) {
                        viewModel.openOnboardingWizard(startStep = 2)
                    }
                    DialbirdActionPill(stringResource(R.string.settings_favorite_teams_count, state.myTeamEntities.count { it.enabled })) {
                        viewModel.openOnboardingWizard(startStep = 3)
                    }
                    DialbirdActionPill(stringResource(R.string.settings_rerun_wizard)) {
                        viewModel.openOnboardingWizard(startStep = 0)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        stringResource(R.string.settings_backup_restore_btn),
                        focusRequester = focusRestore.rememberRequester("backup"),
                    ) {
                        focusRestore.mark("backup")
                        showBackupModal = true
                    }
                    DialbirdActionPill(
                        stringResource(R.string.tv_clone_share_btn),
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("clone_share"),
                    ) {
                        focusRestore.mark("clone_share")
                        showTvCloneShareDialog = true
                    }
                    DialbirdActionPill(
                        stringResource(R.string.tv_clone_import_btn),
                        focusRequester = focusRestore.rememberRequester("clone_import"),
                    ) {
                        focusRestore.mark("clone_import")
                        showTvCloneImport = true
                    }
                }
            }
        }

        // 7: Help & Privacy
        item(key = "card_help_privacy") {
            SettingsCard(title = stringResource(R.string.settings_help_title), subtitle = stringResource(R.string.settings_help_subtitle)) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_strict_https_title),
                    subtitle = stringResource(R.string.settings_strict_https_subtitle),
                    checked = state.strictHttpsCredentials,
                    onCheckedChange = viewModel::setStrictHttpsCredentials,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        stringResource(R.string.common_send_feedback),
                        focusRequester = focusRestore.rememberRequester("feedback"),
                    ) {
                        focusRestore.mark("feedback")
                        showFeedback = true
                    }
                    DialbirdActionPill(
                        stringResource(R.string.common_privacy_policy),
                        focusRequester = focusRestore.rememberRequester("privacy"),
                    ) {
                        focusRestore.mark("privacy")
                        showPrivacy = true
                    }
                    DialbirdActionPill(
                        stringResource(R.string.settings_licenses_title),
                        focusRequester = focusRestore.rememberRequester("licenses"),
                    ) {
                        focusRestore.mark("licenses")
                        showLicenses = true
                    }
                }
            }
        }

        // 8: Video, AFR & Buffering
        item(key = "card_playback") {
            SettingsCard(
                title = stringResource(R.string.settings_playback_title),
                subtitle = stringResource(R.string.settings_playback_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(8)).focusGroup(),
            ) {
                OptionChipGroup(
                    title = stringResource(R.string.settings_afr_title),
                    subtitle = stringResource(R.string.settings_afr_subtitle),
                ) {
                    AfrMode.entries.forEach { mode ->
                        DialbirdActionPill(stringResource(mode.labelRes()), selected = state.afrMode == mode, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAfrMode(mode)
                        }
                    }
                }

                if (state.afrMode != AfrMode.OFF) {
                    OptionChipGroup(
                        title = stringResource(R.string.settings_afr_scope_title),
                        subtitle = stringResource(R.string.settings_afr_scope_subtitle),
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

                OptionChipGroup(title = stringResource(R.string.settings_afr_delay_title), subtitle = stringResource(R.string.settings_afr_delay_subtitle)) {
                    SETTINGS_AFR_DELAY_OPTIONS_MS.forEach { ms ->
                        DialbirdActionPill(stringResource(R.string.common_seconds_short, ms / 1000), selected = state.afrSwitchDelayMs == ms, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAfrSwitchDelayMs(ms)
                        }
                    }
                }

                OptionChipGroup(title = stringResource(R.string.settings_live_buffer_title)) {
                    LiveBufferProfile.entries.forEach { prof ->
                        DialbirdActionPill(stringResource(prof.labelRes()), selected = state.liveBufferProfile == prof, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setLiveBufferProfile(prof)
                        }
                    }
                }

                OptionChipGroup(
                    title = stringResource(R.string.settings_timeshift_title),
                    subtitle = stringResource(R.string.settings_timeshift_subtitle),
                ) {
                    LiveTimeshiftPolicy.OPTIONS_SEC.forEach { sec ->
                        val lbl = when {
                            sec == 0 -> stringResource(R.string.common_off)
                            sec < 60 -> stringResource(R.string.common_seconds_short, sec)
                            else -> stringResource(R.string.common_minutes_label, sec / 60)
                        }
                        DialbirdActionPill(lbl, selected = state.liveTimeshiftSec == sec, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setLiveTimeshiftSeconds(sec)
                        }
                    }
                }

                OptionChipGroup(title = stringResource(R.string.settings_decoder_title)) {
                    VideoDecoderMode.entries.forEach { mode ->
                        DialbirdActionPill(stringResource(mode.labelRes()), selected = state.videoDecoderMode == mode, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setVideoDecoderMode(mode)
                        }
                    }
                }

                OptionChipGroup(title = stringResource(R.string.settings_abr_title)) {
                    AbrPolicy.entries.forEach { pol ->
                        DialbirdActionPill(stringResource(pol.labelRes()), selected = state.abrPolicy == pol, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAbrPolicy(pol)
                        }
                    }
                }

                SettingToggleRow(
                    title = stringResource(R.string.settings_tunneled_title),
                    subtitle = stringResource(R.string.settings_tunneled_subtitle),
                    checked = state.tunneledPlayback,
                    onCheckedChange = viewModel::setTunneledPlayback,
                )

                SettingToggleRow(
                    title = stringResource(R.string.settings_auto_play_next_title),
                    subtitle = stringResource(R.string.settings_auto_play_next_subtitle),
                    checked = state.autoPlayNextEpisode,
                    onCheckedChange = viewModel::setAutoPlayNextEpisode,
                )

                SettingToggleRow(
                    title = stringResource(R.string.player_stats_for_nerds),
                    subtitle = stringResource(R.string.settings_stats_subtitle),
                    checked = state.showStatsForNerds,
                    onCheckedChange = viewModel::setShowStatsForNerds,
                )

                SettingToggleRow(
                    title = stringResource(R.string.settings_score_alerts_title),
                    subtitle = stringResource(R.string.settings_score_alerts_subtitle),
                    checked = state.scoreAlertsEnabled,
                    onCheckedChange = viewModel::setScoreAlertsEnabled,
                )

                if (state.scoreAlertsEnabled) {
                    SettingToggleRow(
                        title = stringResource(R.string.settings_score_alerts_spoiler_safe_title),
                        subtitle = stringResource(R.string.settings_score_alerts_spoiler_safe_subtitle),
                        checked = state.scoreAlertsSpoilerSafe,
                        onCheckedChange = viewModel::setScoreAlertsSpoilerSafe,
                    )
                }

                if (!state.isTvDevice) {
                    SettingToggleRow(
                        title = stringResource(R.string.settings_bg_audio_title),
                        subtitle = stringResource(R.string.settings_bg_audio_subtitle),
                        checked = state.bgAudioEnabled,
                        onCheckedChange = viewModel::setBgAudioEnabled,
                    )
                }

                OptionChipGroup(
                    title = stringResource(R.string.settings_controls_subtitles_title),
                    subtitle = stringResource(R.string.settings_controls_subtitles_subtitle),
                    isRadioGroup = false,
                ) {
                    DialbirdActionPill(
                        stringResource(R.string.settings_remote_key_mapping),
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("remote_keys"),
                    ) {
                        focusRestore.mark("remote_keys")
                        showRemoteKeyModal = true
                    }
                    DialbirdActionPill(
                        stringResource(R.string.settings_caption_style_pct, state.captionStyle.textScalePercent),
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("caption_style"),
                    ) {
                        focusRestore.mark("caption_style")
                        showCaptionStyleModal = true
                    }
                }
            }
        }

        // 9: Audio Settings
        item(key = "card_audio") {
            SettingsCard(
                title = stringResource(R.string.settings_audio_title),
                subtitle = stringResource(R.string.settings_audio_subtitle),
            ) {
                OptionChipGroup(title = stringResource(R.string.settings_audio_output_mode)) {
                    AudioOutputMode.entries.forEach { mode ->
                        DialbirdActionPill(stringResource(mode.labelRes()), selected = state.audioOutputMode == mode, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAudioOutputMode(mode)
                        }
                    }
                }
                SettingToggleRow(
                    title = stringResource(R.string.settings_stereo_downmix_title),
                    subtitle = stringResource(R.string.settings_stereo_downmix_subtitle),
                    checked = state.stereoDownmix,
                    onCheckedChange = viewModel::setStereoDownmix,
                )
                OptionChipGroup(
                    title = stringResource(R.string.player_loudness_title),
                    subtitle = stringResource(
                        if (state.audioOutputMode == AudioOutputMode.HDMI_PASSTHROUGH) {
                            R.string.player_loudness_passthrough_hint
                        } else {
                            R.string.settings_loudness_subtitle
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
                OptionChipGroup(title = stringResource(R.string.settings_global_audio_offset, state.audioSyncOffsetMs)) {
                    SETTINGS_AUDIO_OFFSET_OPTIONS_MS.forEach { ms ->
                        val lbl = if (ms > 0) stringResource(R.string.common_ms_plus_short, ms) else stringResource(R.string.common_ms_short, ms)
                        DialbirdActionPill(lbl, selected = state.audioSyncOffsetMs == ms, accentTint = DialbirdGold, selectable = true) {
                            viewModel.setAudioSyncOffsetMs(ms)
                        }
                    }
                }
                OptionChipGroup(
                    title = stringResource(R.string.settings_preferred_vod_audio_title),
                    subtitle = stringResource(R.string.settings_preferred_vod_audio_subtitle),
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
                    title = stringResource(R.string.settings_preferred_vod_subtitle_title),
                    subtitle = stringResource(R.string.settings_preferred_vod_subtitle_subtitle),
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

        // 10: Country Channel Filter & Channel Title Optimizer
        item(key = "card_channel_filters") {
            val activeCountriesSorted = remember(state.allowedCountries) { state.allowedCountries.sorted() }
            val countrySummary = when {
                activeCountriesSorted.isEmpty() -> stringResource(R.string.settings_country_filter_all)
                state.countryFilterMode == CountryFilterMode.EXCLUDE_SELECTED -> stringResource(
                    R.string.settings_country_filter_excluded,
                    activeCountriesSorted.joinToString(", "),
                )
                state.countryFilterIncludeUntagged -> stringResource(
                    R.string.settings_country_filter_active_with_untagged,
                    activeCountriesSorted.joinToString(", "),
                )
                else -> stringResource(
                    R.string.settings_country_filter_active,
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
                title = stringResource(R.string.settings_channel_filter_card_title),
                subtitle = stringResource(R.string.settings_channel_filter_card_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(10)).focusGroup(),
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
                        text = stringResource(R.string.settings_country_filter_title),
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
                            label = stringResource(R.string.settings_country_filter_choose_btn),
                            selected = activeCountriesSorted.isNotEmpty(),
                            accentTint = DialbirdGold,
                            focusRequester = focusRestore.rememberRequester("country_filter_btn"),
                        ) {
                            focusRestore.mark("country_filter_btn")
                            showCountryFilterModal = true
                        }
                        if (activeCountriesSorted.isNotEmpty()) {
                            DialbirdActionPill(
                                label = stringResource(R.string.settings_country_filter_reset_btn),
                            ) {
                                viewModel.setAllowedCountries(emptySet())
                            }
                        }
                    }
                }
                if (activeCountriesSorted.isNotEmpty() && state.countryFilterMode == CountryFilterMode.INCLUDE_ONLY) {
                    SettingToggleRow(
                        title = stringResource(R.string.settings_country_filter_include_untagged_title),
                        subtitle = stringResource(R.string.settings_country_filter_include_untagged_subtitle),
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
                    title = stringResource(R.string.settings_title_optimizer_title),
                    subtitle = stringResource(R.string.settings_title_optimizer_subtitle),
                    checked = state.titleOptimizerEnabled,
                    onCheckedChange = viewModel::setTitleOptimizerEnabled,
                )
                if (state.titleOptimizerEnabled) {
                    Text(
                        text = stringResource(R.string.settings_title_optimizer_preview, sampleRaw, sampleCleaned),
                        color = DialbirdLiveGreen,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    SettingToggleRow(
                        title = stringResource(R.string.settings_title_optimizer_strip_country_title),
                        subtitle = stringResource(R.string.settings_title_optimizer_strip_country_subtitle),
                        checked = state.titleOptimizerStripCountryPrefixes,
                        onCheckedChange = viewModel::setTitleOptimizerStripCountryPrefixes,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(R.string.settings_title_optimizer_edit_words_btn, state.titleOptimizerWords.size),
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

        // 11: Guide, Remote, Timezone & Multi-View Hardware
        item(key = "card_guide_mv") {
            val mvBudget = state.multiViewBudget
            val recCap = viewModel.recommendedMultiViewDecoderCap
            SettingsCard(
                title = stringResource(R.string.settings_guide_tz_mv_title),
                subtitle = stringResource(R.string.settings_guide_tz_mv_subtitle),
                modifier = Modifier.focusRequester(anchorCardRequesters.getValue(11)).focusGroup(),
            ) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_preview_in_guide_title),
                    subtitle = stringResource(R.string.settings_preview_in_guide_subtitle),
                    checked = state.previewInGuide,
                    onCheckedChange = viewModel::setPreviewInGuide,
                )
                SettingToggleRow(
                    title = stringResource(R.string.settings_auto_preview_guide_title),
                    subtitle = stringResource(R.string.settings_auto_preview_guide_subtitle),
                    checked = state.autoPreviewInGuide,
                    enabled = state.previewInGuide,
                    onCheckedChange = viewModel::setAutoPreviewInGuide,
                )
                SettingToggleRow(
                    title = stringResource(R.string.settings_corner_clock_title),
                    subtitle = stringResource(R.string.settings_corner_clock_subtitle),
                    checked = state.showCornerClock,
                    onCheckedChange = viewModel::setShowCornerClock,
                )
                SettingToggleRow(
                    title = stringResource(R.string.settings_invert_zap_title),
                    subtitle = stringResource(R.string.settings_invert_zap_subtitle),
                    checked = state.invertChannelUpDown,
                    onCheckedChange = viewModel::setInvertChannelUpDown,
                )
                SettingToggleRow(
                    title = stringResource(R.string.settings_use_24h_title),
                    subtitle = stringResource(R.string.settings_use_24h_subtitle),
                    checked = state.use24HourTime,
                    onCheckedChange = viewModel::setUse24HourTime,
                )
                SettingToggleRow(
                    title = stringResource(R.string.settings_use_device_tz_title),
                    subtitle = if (state.useDeviceLocalTimezone) {
                        stringResource(R.string.settings_using_device_tz, LocaleFormatters.bidiWrap(java.util.TimeZone.getDefault().id, isRtl))
                    } else {
                        stringResource(
                            R.string.settings_using_manual_tz,
                            LocaleFormatters.bidiWrap(state.manualTimezoneId.ifBlank { java.util.TimeZone.getDefault().id }, isRtl),
                        )
                    },
                    checked = state.useDeviceLocalTimezone,
                    onCheckedChange = viewModel::setUseDeviceLocalTimezone,
                )
                if (!state.useDeviceLocalTimezone) {
                    OptionChipGroup(title = stringResource(R.string.settings_manual_tz_override)) {
                        SETTINGS_MANUAL_TIMEZONES.forEach { (id, lblRes) ->
                            DialbirdActionPill(stringResource(lblRes), selected = state.manualTimezoneId == id, accentTint = DialbirdGold, selectable = true) {
                                viewModel.setManualTimezoneId(id)
                            }
                        }
                    }
                }
                SettingToggleRow(
                    title = stringResource(R.string.settings_auto_resume_title),
                    subtitle = stringResource(R.string.settings_auto_resume_subtitle),
                    checked = state.autoResumeLastChannel,
                    onCheckedChange = viewModel::setAutoResumeLastChannel,
                )
                SettingToggleRow(
                    title = stringResource(R.string.settings_show_offline_title),
                    subtitle = stringResource(R.string.settings_show_offline_subtitle),
                    checked = state.showUnhealthyFeeds,
                    onCheckedChange = viewModel::setShowUnhealthyFeeds,
                )

                OptionChipGroup(
                    title = stringResource(R.string.settings_mv_cap_title, recCap),
                    subtitle = stringResource(
                        R.string.settings_mv_cap_subtitle,
                        mvBudget.sourceConnectionSum,
                        mvBudget.deviceDecoderCap,
                        mvBudget.maxConcurrentTiles,
                        stringResource(if (mvBudget.isMultiViewSupported) R.string.settings_mv_unlocked else R.string.settings_mv_requires_two),
                    ),
                ) {
                    SETTINGS_MV_DECODER_CAPS.forEach { cap ->
                        DialbirdActionPill(
                            label = stringResource(R.string.settings_mv_decoders_pill, cap),
                            selected = state.multiViewDecoderCap == cap,
                            accentTint = DialbirdGold,
                            selectable = true,
                            onClick = { viewModel.setMultiViewDecoderCap(cap) },
                        )
                    }
                }

                SettingToggleRow(
                    title = stringResource(R.string.settings_mv_smart_scaling_title),
                    subtitle = stringResource(R.string.settings_mv_smart_scaling_subtitle),
                    checked = state.multiViewSmartScaling,
                    onCheckedChange = viewModel::setMultiViewSmartScaling,
                )
            }
        }

        item(key = "card_on_demand") {
            val jf = state.jellyfin
            SettingsCard(
                title = stringResource(R.string.settings_on_demand_title),
                subtitle = stringResource(R.string.settings_on_demand_subtitle),
            ) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_iptv_vod_title),
                    subtitle = stringResource(R.string.settings_iptv_vod_subtitle),
                    checked = state.iptvVodEnabled,
                    onCheckedChange = viewModel::setIptvVodEnabled,
                    focusRequester = anchorCardRequesters.getValue(12),
                    modifier = Modifier.focusProperties {
                        down = focusRestore.rememberRequester("jellyfin_cfg")
                    },
                )

                OptionChipGroup(
                    title = if (jf.isConfigured) {
                        stringResource(
                            R.string.settings_jellyfin_status_on,
                            jf.serverName.ifBlank { jf.serverUrl },
                            jf.username.ifBlank { stringResource(R.string.jellyfin_label) },
                        )
                    } else {
                        stringResource(R.string.settings_jellyfin_status_off)
                    },
                    subtitle = stringResource(R.string.settings_jellyfin_subtitle),
                    isRadioGroup = false,
                ) {
                    DialbirdActionPill(
                        label = stringResource(if (jf.isConfigured) R.string.settings_jellyfin_reconnect else R.string.settings_jellyfin_connect_btn),
                        selected = jf.isConfigured,
                        accentTint = DialbirdGold,
                        focusRequester = focusRestore.rememberRequester("jellyfin_cfg"),
                    ) {
                        focusRestore.mark("jellyfin_cfg")
                        showJellyfinModal = true
                    }
                    if (jf.isConfigured) {
                        DialbirdActionPill(
                            label = stringResource(R.string.settings_jellyfin_disconnect_btn),
                            accentTint = DialbirdRose,
                        ) {
                            confirmDisconnectJellyfin = true
                        }
                    }
                }

                if (jf.isConfigured) {
                    val activePreset = com.dialbird.app.data.config.JellyfinQualityPreset.fromBitrateBps(jf.maxStreamingBitrateBps)
                    OptionChipGroup(
                        title = stringResource(R.string.settings_jellyfin_quality_title),
                        subtitle = stringResource(R.string.settings_jellyfin_quality_subtitle),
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
                }
            }
        }

        if (hiddenChannels.isNotEmpty()) {
            item(key = "card_hidden_channels") {
                // UI-P2-06: Cap inline FlowRow to 8 chips and open a virtualized LazyColumn dialog when > 8.
                val previewHidden = remember(hiddenChannels) { hiddenChannels.take(8) }
                SettingsCard(
                    title = stringResource(R.string.settings_hidden_channels_title, hiddenChannels.size),
                    subtitle = stringResource(R.string.settings_hidden_channels_subtitle),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        previewHidden.forEach { ch ->
                            DialbirdActionPill(stringResource(R.string.settings_restore_channel, ch.title), accentTint = DialbirdLiveGreen) {
                                viewModel.setChannelHidden(ch.channelId, hidden = false, title = ch.title)
                            }
                        }
                        if (hiddenChannels.size > 8) {
                            DialbirdActionPill(
                                label = stringResource(R.string.settings_hidden_manage_all, hiddenChannels.size),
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

    if (showAllHiddenDialog && hiddenChannels.isNotEmpty()) {
        val closeHiddenFocus = remember { FocusRequester() }
        AdaptiveDialogScaffold(
            title = stringResource(R.string.settings_hidden_channels_title, hiddenChannels.size),
            onDismissRequest = { showAllHiddenDialog = false },
            maxWidth = 540.dp,
            closeFocusRequester = closeHiddenFocus,
            autoFocusCloseOnTv = true,
        ) {
            Text(stringResource(R.string.settings_hidden_channels_subtitle), color = DialbirdTextMuted, fontSize = 13.sp)
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(hiddenChannels, key = { it.channelId }, contentType = { "hidden_ch" }) { ch ->
                    DialbirdActionPill(
                        label = stringResource(R.string.settings_restore_channel, ch.title),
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
            title = stringResource(R.string.parental_disable_pin_confirm_title),
            body = stringResource(R.string.parental_disable_pin_confirm_body),
            confirmLabel = stringResource(R.string.parental_turn_off_pin),
            cancelLabel = stringResource(R.string.common_cancel),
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
            initialDraft = editorDraftRef[0],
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
            title = stringResource(R.string.tv_clone_share_title),
            onDismissRequest = { showTvCloneShareDialog = false },
            maxWidth = 520.dp,
            initialFocusRequester = cancelCloneFocus,
            footer = {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    DialbirdActionPill(
                        label = stringResource(R.string.common_cancel),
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
                Text(stringResource(R.string.tv_clone_share_choose_body), color = DialbirdTextMuted, fontSize = 13.sp)
                DialbirdActionPill(
                    label = stringResource(R.string.tv_clone_share_settings_only),
                    selected = true,
                    accentTint = DialbirdGold,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    showTvCloneShareDialog = false
                    viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = false)
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DialbirdActionPill(
                        label = stringResource(R.string.tv_clone_share_with_creds),
                        accentTint = DialbirdRose,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        showTvCloneShareDialog = false
                        viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = true)
                    }
                    Text(
                        stringResource(R.string.tv_clone_share_creds_warning),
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
            onClear = { viewModel.clearSmbDvrConfig() },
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
            title = stringResource(R.string.settings_jellyfin_disconnect_title),
            body = stringResource(R.string.settings_jellyfin_disconnect_body),
            confirmLabel = stringResource(R.string.settings_jellyfin_disconnect_btn),
            destructive = true,
            onConfirm = {
                confirmDisconnectJellyfin = false
                viewModel.disconnectJellyfin()
            },
            onDismiss = { confirmDisconnectJellyfin = false },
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
            title = stringResource(R.string.settings_delete_epg_title),
            body = stringResource(R.string.settings_delete_epg_body, epg.name),
            confirmLabel = stringResource(R.string.common_delete),
            cancelLabel = stringResource(R.string.common_cancel),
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
            title = stringResource(R.string.settings_delete_source_title),
            body = stringResource(R.string.settings_delete_source_body, src.name),
            confirmLabel = stringResource(R.string.settings_delete_source_confirm),
            cancelLabel = stringResource(R.string.common_cancel),
            destructive = true,
            onConfirm = {
                pendingDeleteSource = null
                viewModel.deleteSource(src.id)
            },
            onDismiss = { pendingDeleteSource = null },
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
            text = stringResource(R.string.ua_presets_label),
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
            label = { Text(stringResource(R.string.settings_default_ua_label)) },
            singleLine = true,
            forceLtr = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(stringResource(R.string.settings_save_ua), selected = true, accentTint = DialbirdGold) {
                onSaveUserAgent(userAgentDraft)
            }
            DialbirdActionPill(stringResource(R.string.common_reset_default)) {
                userAgentDraft = StreamUrlResolver.DEFAULT_USER_AGENT
                onSaveUserAgent(StreamUrlResolver.DEFAULT_USER_AGENT)
            }
        }
    }
}

@Composable
private fun vodTrackLanguageLabel(code: String): String = when (code) {
    VodTrackMatcher.PREF_LANG_AUTO -> stringResource(R.string.settings_vod_lang_auto)
    VodTrackMatcher.PREF_LANG_OFF -> stringResource(R.string.common_off)
    else -> remember(code) {
        val loc = java.util.Locale.forLanguageTag(code)
        val name = loc.getDisplayLanguage(java.util.Locale.getDefault())
            .ifBlank { code.uppercase(java.util.Locale.US) }
        name.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(java.util.Locale.getDefault()) else ch.toString()
        }
    }
}

@Composable
private fun SettingsCard(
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
private fun OptionChipGroup(
    title: String,
    subtitle: String? = null,
    isRadioGroup: Boolean = true,
    content: @Composable () -> Unit,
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
            R.string.source_dispatcharr_managed_note
        } else if (ClassificationMode.fromString(source.classificationMode) == ClassificationMode.CURATED_PASSTHROUGH) {
            R.string.source_mode_playlist_groups
        } else {
            R.string.source_mode_smart_classifier
        }
    )
    val enableSourceDesc = stringResource(R.string.a11y_enable_source, source.name)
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
                            text = stringResource(R.string.source_groups_badge_active, filteredGroupCount),
                            tint = DialbirdAccentText,
                        )
                    }
                    if (source.enabled && guideHealthEntry != null) {
                        val healthBadge = when {
                            guideHealthEntry.lastGuideError.isNotBlank() ->
                                R.string.guide_health_badge_stale to DialbirdRose
                            guideHealthEntry.programsParsedRaw > 0 && guideHealthEntry.programsKept == 0 ->
                                R.string.guide_health_badge_unmatched to DialbirdGold
                            !guideHealthEntry.epgConfigured && source.lastSyncEpochSec > 0L ->
                                R.string.guide_health_badge_no_guide to DialbirdTextMuted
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
                val capacity = pluralStringResource(R.plurals.source_max_streams, source.maxConnections, source.maxConnections)
                Text("$modeLabel · $capacity", color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 13.sp)
                val replaySummary = if (replayCount > 0) " · ${pluralStringResource(R.plurals.source_replay_count, replayCount, replayCount)}" else ""
                val readPrefix = if (source.lastSyncReadCount >= 0) "${stringResource(R.string.source_meta_read_count, source.lastSyncReadCount)} · " else ""
                val priorityLabel = stringResource(R.string.source_meta_priority, source.priority)
                Text(
                    text = "$readPrefix${pluralStringResource(R.plurals.channels, source.lastSyncChannelCount, source.lastSyncChannelCount)}$replaySummary · ${pluralStringResource(R.plurals.epg_programs, source.lastSyncEpgCount, source.lastSyncEpgCount)} · $priorityLabel",
                    color = DialbirdTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
                val neverLabel = stringResource(R.string.guide_health_never)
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
                        text = stringResource(R.string.guide_health_times, plLabel, gLabel),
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
                            isExpired && isManualExpiry -> R.string.source_expiry_expired
                            isExpiringSoon && isManualExpiry -> R.string.source_expiry_expires_soon
                            isManualExpiry -> R.string.source_expiry_expires
                            isExpired -> R.string.source_account_expired
                            isExpiringSoon -> R.string.source_account_expires_soon
                            else -> R.string.source_account_expires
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
                    Text(stringResource(R.string.common_error_prefix, source.lastSyncError), color = DialbirdRose, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
            DialbirdActionPill(stringResource(R.string.common_sync_now), enabled = !isSyncing, onClick = onSync)
            if (source.enabled) {
                DialbirdActionPill(stringResource(R.string.guide_health_retry_btn), enabled = !isSyncing, onClick = onRetryGuide)
            }
            // Dispatcharr decides which groups/channels exist (group filter is ignored for it at sync).
            if (!isDispatcharr) {
                DialbirdActionPill(
                    label = stringResource(R.string.source_groups_filter_btn),
                    selected = filteredGroupCount > 0,
                    accentTint = if (filteredGroupCount > 0) DialbirdGold else null,
                    enabled = !isSyncing,
                    focusRequester = filterFocusRequester,
                    onClick = onFilterGroups,
                )
            }
            DialbirdActionPill(stringResource(R.string.common_edit), focusRequester = editFocusRequester, onClick = onEdit)
            DialbirdActionPill(stringResource(R.string.common_delete), accentTint = DialbirdRose, selected = false, focusRequester = deleteFocusRequester, onClick = onDelete)
        }
    }
}

@Composable
internal fun SettingToggleRow(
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
            val native = ev.nativeKeyEvent
            if (!enabled || !isConfirmKey(native.keyCode)) return@onKeyEvent false
            when (native.action) {
                android.view.KeyEvent.ACTION_DOWN -> {
                    if (native.repeatCount == 0) okArmed[0] = true
                    true
                }
                android.view.KeyEvent.ACTION_UP -> {
                    val fire = okArmed[0] && !native.isCanceled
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
    viewModel: MainViewModel,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current

    var jsonText by remember { mutableStateOf("") }
    var backupPassphrase by remember { mutableStateOf("") }
    var includesCreds by remember { mutableStateOf(false) }
    var confirmShareWithCreds by remember { mutableStateOf(false) }
    var confirmCopyWithCreds by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<String, String>?>(null) }
    var restoring by remember { mutableStateOf(false) }
    var confirmSaveWithCreds by remember { mutableStateOf(false) }
    val initialStatus = stringResource(R.string.settings_backup_initial_status)
    var statusText by remember { mutableStateOf(initialStatus) }
    val firstFocus = remember { FocusRequester() }

    fun locStr(@StringRes id: Int, vararg args: Any): String {
        val wrapped = AppLocaleContext.wrap(ctx)
        return if (args.isEmpty()) wrapped.getString(id) else wrapped.getString(id, *args)
    }

    fun jsonHasPlaintextSecrets(raw: String): Boolean =
        ConfigBackupCodec.containsSensitiveSecrets(raw)

    fun jsonHasSensitiveSecrets(raw: String): Boolean =
        jsonHasPlaintextSecrets(raw) || ConfigBackupCodec.isEncryptedEnvelope(raw)

    val saveFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && jsonText.isNotBlank()) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(jsonText.toByteArray(Charsets.UTF_8))
                        } != null
                    }.getOrDefault(false)
                }
                statusText = locStr(if (ok) R.string.settings_backup_saved_file else R.string.settings_backup_write_failed)
            }
        }
    }
    val openFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val content = withContext(Dispatchers.IO) {
                    runCatching {
                        val reportedSize = ctx.contentResolver.query(
                            uri,
                            arrayOf(OpenableColumns.SIZE),
                            null,
                            null,
                            null,
                        )?.use { cursor ->
                            val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) cursor.getLong(idx) else null
                        }
                        if (reportedSize != null && reportedSize > MAX_BACKUP_FILE_BYTES.toLong()) {
                            return@runCatching null
                        }
                        ctx.contentResolver.openInputStream(uri)?.use { inp ->
                            val out = ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            var total = 0
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_BACKUP_FILE_BYTES) return@use null
                                out.write(buf, 0, n)
                            }
                            String(out.toByteArray(), Charsets.UTF_8)
                        }
                    }.getOrNull()
                }
                if (content != null) {
                    jsonText = content
                    confirmShareWithCreds = false
                    confirmCopyWithCreds = false
                    confirmSaveWithCreds = false
                    statusText = locStr(R.string.settings_backup_loaded_file)
                } else {
                    statusText = locStr(R.string.settings_backup_read_failed)
                }
            }
        }
    }

    AdaptiveDialogScaffold(
        title = stringResource(R.string.settings_backup_title),
        onDismissRequest = { if (!restoring) onDismiss() },
        maxWidth = 620.dp,
        dismissEnabled = !restoring,
        initialFocusRequester = firstFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(if (confirmSaveWithCreds) R.string.settings_backup_confirm_save_creds else R.string.settings_backup_save_file),
                    accentTint = if (confirmSaveWithCreds) DialbirdRose else null,
                    selected = confirmSaveWithCreds,
                    enabled = !restoring && jsonText.isNotBlank(),
                ) {
                    if (jsonText.isNotBlank()) {
                        if (jsonHasPlaintextSecrets(jsonText)) {
                            confirmSaveWithCreds = false
                            statusText = locStr(R.string.settings_backup_refuse_plaintext_share)
                            return@DialbirdActionPill
                        }
                        val isSensitive = jsonHasSensitiveSecrets(jsonText)
                        if (isSensitive && !confirmSaveWithCreds) {
                            confirmSaveWithCreds = true
                            statusText = locStr(R.string.settings_backup_warn_save_creds)
                        } else {
                            confirmSaveWithCreds = false
                            runCatching { saveFileLauncher.launch("dialbird-backup.json") }
                                .onFailure { statusText = locStr(R.string.settings_backup_no_doc_saver) }
                        }
                    }
                }
                DialbirdActionPill(
                    label = stringResource(if (confirmCopyWithCreds) R.string.settings_backup_confirm_copy_creds else R.string.settings_backup_copy),
                    accentTint = if (confirmCopyWithCreds) DialbirdRose else null,
                    selected = confirmCopyWithCreds,
                    enabled = !restoring && jsonText.isNotBlank(),
                ) {
                    if (jsonText.isNotBlank()) {
                        if (jsonHasPlaintextSecrets(jsonText)) {
                            confirmCopyWithCreds = false
                            statusText = locStr(R.string.settings_backup_refuse_plaintext_share)
                            return@DialbirdActionPill
                        }
                        val isSensitive = jsonHasSensitiveSecrets(jsonText)
                        if (isSensitive && !confirmCopyWithCreds) {
                            confirmCopyWithCreds = true
                            statusText = locStr(R.string.settings_backup_warn_copy_creds)
                        } else {
                            confirmCopyWithCreds = false
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clip = ClipData.newPlainText(locStr(R.string.settings_backup_clip_label), jsonText).apply {
                                if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    description.extras = PersistableBundle().apply {
                                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                                    }
                                }
                            }
                            cm?.setPrimaryClip(clip)
                            statusText = locStr(
                                if (isSensitive) R.string.settings_backup_copied_sensitive
                                else R.string.settings_backup_copied_sanitized
                            )
                        }
                    }
                }
                DialbirdActionPill(
                    label = stringResource(if (confirmShareWithCreds) R.string.settings_backup_confirm_share_creds else R.string.settings_backup_share),
                    accentTint = if (confirmShareWithCreds) DialbirdRose else null,
                    selected = confirmShareWithCreds,
                    enabled = !restoring && jsonText.isNotBlank(),
                ) {
                    if (jsonText.isNotBlank()) {
                        if (jsonHasPlaintextSecrets(jsonText)) {
                            confirmShareWithCreds = false
                            statusText = locStr(R.string.settings_backup_refuse_plaintext_share)
                            return@DialbirdActionPill
                        }
                        val isSensitive = jsonHasSensitiveSecrets(jsonText)
                        if (isSensitive && !confirmShareWithCreds) {
                            confirmShareWithCreds = true
                            statusText = locStr(R.string.settings_backup_warn_share_creds)
                        } else {
                            confirmShareWithCreds = false
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "application/json"
                                putExtra(Intent.EXTRA_TEXT, jsonText)
                            }
                            runCatching { ctx.startActivity(Intent.createChooser(send, locStr(R.string.settings_backup_share_chooser))) }
                        }
                    }
                }
                DialbirdActionPill(
                    stringResource(if (restoring) R.string.settings_backup_restoring else R.string.settings_backup_preview_restore),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !restoring && jsonText.isNotBlank(),
                ) {
                    if (restoring) return@DialbirdActionPill
                    val payload = jsonText.trim()
                    if (payload.isEmpty()) {
                        statusText = locStr(R.string.settings_backup_paste_first)
                    } else {
                        val pass = backupPassphrase.trim().takeIf { it.isNotEmpty() }
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.Default) {
                                    ConfigBackupCodec.decodeJson(payload, pass, allowPlaintextCredentials = false)
                                }
                            }
                                .onSuccess { decoded ->
                                    val wrapped = AppLocaleContext.wrap(ctx)
                                    val credentials = decoded.sources.count { it.secrets != null }
                                    fun count(label: Int, n: Int) = wrapped.resources.getQuantityString(label, n, n)
                                    val baseSummary = wrapped.getString(
                                        R.string.settings_backup_preview_summary,
                                        count(R.plurals.sources, decoded.sources.size),
                                        count(R.plurals.favorites, decoded.favoriteChannelIds.size),
                                        count(R.plurals.team_records, decoded.myTeams.size),
                                        count(R.plurals.sources, credentials),
                                    )
                                    val smbHost = decoded.settings.smbHost.trim()
                                    val smbShare = decoded.settings.smbShare.trim()
                                    val smbTarget = "$smbHost/${smbShare.ifEmpty { "*" }}"
                                    val smbHasCreds = decoded.settings.smbUsername.isNotBlank() || decoded.settings.smbPassword.isNotBlank()
                                    val smbNote = when {
                                        smbHasCreds && smbHost.isNotEmpty() -> "\n" + wrapped.getString(R.string.settings_backup_smb_note_target_creds, smbTarget)
                                        smbHasCreds -> "\n" + wrapped.getString(R.string.settings_backup_smb_note_creds_only)
                                        decoded.settings.smbEnabled && smbHost.isNotEmpty() -> "\n" + wrapped.getString(R.string.settings_backup_smb_note_target_only, smbTarget)
                                        else -> ""
                                    }
                                    preview = payload to (baseSummary + smbNote)
                                }
                                .onFailure { err ->
                                    statusText = when (err) {
                                        is com.dialbird.app.data.config.EncryptedBackupPassphraseRequiredException ->
                                            locStr(R.string.settings_backup_passphrase_required, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
                                        is com.dialbird.app.data.config.InvalidBackupPassphraseException ->
                                            locStr(R.string.settings_backup_passphrase_invalid)
                                        is com.dialbird.app.data.config.BackupValidationException -> when (err.code) {
                                            com.dialbird.app.data.config.BackupValidationError.TOO_LARGE -> locStr(R.string.err_backup_too_large)
                                            com.dialbird.app.data.config.BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED -> locStr(R.string.err_backup_plaintext_creds_blocked)
                                            com.dialbird.app.data.config.BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID -> locStr(R.string.err_backup_id_collision)
                                            else -> locStr(R.string.settings_backup_unsupported)
                                        }
                                        else -> locStr(R.string.settings_backup_unsupported)
                                    }
                                }
                        }
                    }
                }
            }
        },
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose {
                dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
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
                    stringResource(R.string.settings_backup_export_settings),
                    selected = !includesCreds,
                    accentTint = DialbirdGold,
                    focusRequester = firstFocus,
                ) {
                    scope.launch {
                        includesCreds = false
                        confirmShareWithCreds = false
                        confirmCopyWithCreds = false
                        confirmSaveWithCreds = false
                        runCatching { viewModel.exportBackupJson(includeCredentials = false) }
                            .onSuccess { jsonText = it; statusText = locStr(R.string.settings_backup_exported_sanitized) }
                            .onFailure { err ->
                                statusText = if (err is com.dialbird.app.data.config.BackupValidationException &&
                                    err.code == com.dialbird.app.data.config.BackupValidationError.TOO_LARGE
                                ) {
                                    locStr(R.string.err_backup_too_large)
                                } else {
                                    locStr(R.string.settings_backup_export_failed)
                                }
                            }
                    }
                }
                DialbirdActionPill(stringResource(R.string.settings_backup_export_creds), selected = includesCreds && jsonText.isNotBlank()) {
                    val pass = backupPassphrase.trim()
                    if (pass.length < ConfigBackupCodec.MIN_PASSPHRASE_LENGTH) {
                        statusText = locStr(R.string.settings_backup_passphrase_required, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
                        return@DialbirdActionPill
                    }
                    scope.launch {
                        includesCreds = true
                        confirmShareWithCreds = false
                        confirmCopyWithCreds = false
                        confirmSaveWithCreds = false
                        runCatching { viewModel.exportBackupJson(includeCredentials = true, passphrase = pass) }
                            .onSuccess { jsonText = it; statusText = locStr(R.string.settings_backup_exported_full) }
                            .onFailure { err ->
                                statusText = if (err is com.dialbird.app.data.config.BackupValidationException &&
                                    err.code == com.dialbird.app.data.config.BackupValidationError.TOO_LARGE
                                ) {
                                    locStr(R.string.err_backup_too_large)
                                } else {
                                    locStr(R.string.settings_backup_export_failed)
                                }
                            }
                    }
                }
                DialbirdActionPill(stringResource(R.string.settings_backup_open_file), enabled = !restoring) {
                    runCatching { openFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                        .onFailure { statusText = locStr(R.string.settings_backup_no_file_picker) }
                }
            }
            ClubhouseTextField(
                value = backupPassphrase,
                onValueChange = { backupPassphrase = it },
                label = { Text(stringResource(R.string.settings_backup_passphrase_label)) },
                singleLine = true,
                forceLtr = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = jsonText,
                onValueChange = { next ->
                    if (next.length > MAX_BACKUP_FILE_BYTES || next.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_FILE_BYTES) {
                        statusText = locStr(R.string.err_backup_too_large)
                    } else {
                        jsonText = next
                        confirmShareWithCreds = false
                        confirmCopyWithCreds = false
                        confirmSaveWithCreds = false
                    }
                },
                label = { Text(stringResource(R.string.settings_backup_json_label)) },
                singleLine = false,
                forceLtr = true,
                minLines = 3, maxLines = 7,
                modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp, max = 210.dp),
            )
        }
    }
    preview?.let { (raw, summary) ->
        DialbirdConfirmDialog(
            title = stringResource(R.string.settings_backup_restore_dialog_title),
            body = summary,
            confirmLabel = stringResource(R.string.settings_backup_restore_action),
            cancelLabel = stringResource(R.string.common_cancel),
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
                        statusText = locStr(R.string.settings_backup_restore_failed, failure.message.orEmpty().take(160))
                    } catch (_: Exception) {
                        statusText = locStr(R.string.settings_backup_restore_failed, locStr(R.string.err_backup_restore_generic))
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
    val policyAddress = stringResource(R.string.privacy_policy_url)
    val contactAddress = policyAddress + "#contact"
    var browserUnavailable by remember { mutableStateOf(false) }
    var scrollFocused by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    val scrollScope = rememberCoroutineScope()
    val qrBitmap by produceState<android.graphics.Bitmap?>(initialValue = null, tv, policyAddress) {
        value = if (tv) {
            withContext(Dispatchers.Default) {
                com.dialbird.app.data.config.LanOnboardingServer.generateQrMatrix(policyAddress, 220)?.toAndroidBitmap()
            }
        } else {
            null
        }
    }
    // UI-P2-09: Single Close button in header (auto-focused on TV) + visible ClubhouseFocus border on TV scroll body.
    AdaptiveDialogScaffold(
        title = stringResource(R.string.settings_privacy_title),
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
                                val native = ev.nativeKeyEvent
                                if (native.action != android.view.KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                                when (native.keyCode) {
                                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
                                        if (scrollState.value < scrollState.maxValue) {
                                            scrollScope.launch { scrollState.animateScrollTo((scrollState.value + 160).coerceAtMost(scrollState.maxValue)) }
                                            true
                                        } else false
                                    }
                                    android.view.KeyEvent.KEYCODE_DPAD_UP -> {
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
            Text(stringResource(R.string.settings_privacy_effective), color = DialbirdTextMuted)
            Text(stringResource(R.string.settings_privacy_h1), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b1), color = DialbirdTextMuted)
            Text(stringResource(R.string.settings_privacy_h2), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b2), color = DialbirdTextMuted)
            Text(stringResource(R.string.settings_privacy_h3), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b3), color = DialbirdTextMuted)
            Text(stringResource(R.string.settings_privacy_h4), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b4), color = DialbirdTextMuted)
            Text(stringResource(R.string.settings_privacy_b5), color = DialbirdTextMuted)
            Text(stringResource(R.string.settings_privacy_h5), color = DialbirdWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b6), color = DialbirdTextMuted)
            Text(LocaleFormatters.bidiWrap(contactAddress, isRtl), color = com.dialbird.app.ui.theme.DialbirdAccentText)
            val resolvedQr = qrBitmap
            val resolvedQrImage = remember(resolvedQr) { resolvedQr?.asImageBitmap() }
            if (tv && resolvedQrImage != null) {
                Text(stringResource(R.string.settings_privacy_qr_hint), color = DialbirdTextMuted, fontSize = 12.sp)
                Image(
                    bitmap = resolvedQrImage,
                    contentDescription = policyAddress,
                    modifier = Modifier.size(160.dp).background(Color.White).padding(6.dp),
                )
            } else if (!tv) {
                DialbirdActionPill(stringResource(R.string.settings_privacy_open_public)) {
                    browserUnavailable = runCatching { uriHandler.openUri(policyAddress) }.isFailure
                }
                DialbirdActionPill(stringResource(R.string.settings_privacy_contact)) {
                    browserUnavailable = runCatching { uriHandler.openUri(contactAddress) }.isFailure
                }
                if (browserUnavailable) Text(stringResource(R.string.settings_privacy_browser_unavailable), color = DialbirdTextMuted)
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
    val enableEpgDesc = stringResource(R.string.a11y_enable_source, source.name)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val safeOrigin = displayOrigin.ifBlank { stringResource(R.string.settings_extra_epg_host_hidden) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(DialbirdObsidian)
            .border(1.dp, if (source.enabled) DialbirdBorderSubtle else DialbirdCardDivider, SettingsInsetShape)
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
                    text = pluralStringResource(R.plurals.epg_programs, source.programCount, source.programCount),
                    color = DialbirdTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
                source.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(stringResource(R.string.common_error_prefix, err), color = DialbirdRose, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
            DialbirdActionPill(stringResource(R.string.common_delete), accentTint = DialbirdRose, focusRequester = deleteFocusRequester, onClick = onDelete)
        }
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
        title = stringResource(R.string.settings_add_epg_title),
        onDismissRequest = onDismiss,
        maxWidth = 540.dp,
        initialFocusRequester = nameFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(R.string.common_cancel), onClick = onDismiss)
                DialbirdActionPill(stringResource(R.string.settings_add_epg_confirm), selected = true, accentTint = DialbirdGold) {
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
            Text(stringResource(R.string.settings_add_epg_body), color = DialbirdTextMuted, fontSize = 13.sp)
            ClubhouseTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.settings_add_epg_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(nameFocus),
            )
            ClubhouseTextField(
                value = url,
                onValueChange = { url = it; error = null },
                label = { Text(stringResource(R.string.settings_add_epg_url_label)) },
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
private fun JellyfinConfigDialog(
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
        title = stringResource(R.string.settings_jellyfin_dialog_title),
        onDismissRequest = onDismiss,
        maxWidth = 560.dp,
        initialFocusRequester = firstFocus,
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose {
                dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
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
                label = { Text(stringResource(R.string.settings_jellyfin_url_label)) },
                placeholder = { Text("http://192.168.1.50:8096") },
                modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
            )

            Row(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(R.string.settings_jellyfin_quick_connect_tab),
                    selected = useQuickConnect,
                    selectable = true,
                    role = Role.Tab,
                    accentTint = DialbirdGold,
                    onClick = { useQuickConnect = true },
                )
                DialbirdActionPill(
                    label = stringResource(R.string.settings_jellyfin_password_tab),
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
                    text = stringResource(R.string.settings_jellyfin_quick_connect_hint),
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
                            text = stringResource(R.string.settings_jellyfin_quick_connect_waiting),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                        )
                        DialbirdActionPill(
                            label = stringResource(R.string.common_cancel),
                            accentTint = DialbirdRose,
                            focusRequester = quickConnectActionFocus,
                            onClick = onCancelQuickConnect,
                        )
                    }
                } else {
                    DialbirdActionPill(
                        label = stringResource(
                            if (jellyfinState.authBusy) R.string.common_loading else R.string.settings_jellyfin_get_code_btn,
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
                    label = { Text(stringResource(R.string.source_field_username)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    label = { Text(stringResource(R.string.source_field_password)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DialbirdActionPill(
                        label = stringResource(if (showPassword) R.string.common_hide else R.string.common_show),
                        onClick = { showPassword = !showPassword },
                    )
                    DialbirdActionPill(
                        label = stringResource(if (jellyfinState.authBusy) R.string.common_loading else R.string.settings_jellyfin_sign_in_btn),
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
    onClear: () -> Unit,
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

    val errHostShare = stringResource(R.string.settings_dvr_smb_err_host_share)
    val errNonLan = stringResource(R.string.settings_dvr_smb_err_non_lan)
    val errInvalidShare = stringResource(R.string.settings_dvr_smb_err_invalid_share)
    val errInvalidSubdir = stringResource(R.string.settings_dvr_smb_err_invalid_subdir)

    AdaptiveDialogScaffold(
        title = stringResource(R.string.settings_dvr_smb_dialog_title),
        onDismissRequest = { if (!saving) onDismiss() },
        maxWidth = 580.dp,
        dismissEnabled = !saving,
        initialFocusRequester = firstFocus,
        footer = {
            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    smbState.testing -> {
                        Text(
                            text = stringResource(R.string.settings_dvr_smb_testing),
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
                        label = stringResource(R.string.common_clear),
                        accentTint = DialbirdRose,
                        enabled = !saving && !smbState.testing,
                        focusRequester = clearFocus,
                    ) {
                        confirmClearSmb = true
                    }
                    DialbirdActionPill(
                        label = stringResource(R.string.settings_dvr_smb_test_btn),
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
                        label = stringResource(R.string.common_save),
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
                            val hostAllowed = if (cleanHost.isEmpty()) true else {
                                withContext(Dispatchers.IO) { SmbRecordingStorage.isAllowedLanSmbHost(cleanHost) }
                            }
                            saving = false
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
                        }
                    }
                }
            }
        },
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose {
                dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_dvr_smb_dialog_body),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_dvr_smb_enable_title),
                subtitle = stringResource(R.string.settings_dvr_smb_enable_subtitle),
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
                label = { Text(stringResource(R.string.settings_dvr_smb_host_label)) },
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
                label = { Text(stringResource(R.string.settings_dvr_smb_share_label)) },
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
                label = { Text(stringResource(R.string.settings_dvr_smb_subdir_label)) },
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
                label = { Text(stringResource(R.string.source_field_username)) },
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
                label = { Text(stringResource(R.string.source_field_password)) },
                supportingText = if (smbState.hasPassword && !passwordModified && password.isEmpty()) {
                    { Text(stringResource(R.string.settings_dvr_smb_password_saved_hint)) }
                } else null,
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            DialbirdActionPill(
                label = stringResource(if (showPassword) R.string.source_hide_password else R.string.source_show_password),
                selected = showPassword,
            ) {
                showPassword = !showPassword
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            SettingToggleRow(
                title = stringResource(R.string.settings_dvr_smb_legacy_title),
                subtitle = stringResource(R.string.settings_dvr_smb_legacy_subtitle),
                checked = allowLegacySmb2,
                onCheckedChange = { allowLegacySmb2 = it },
            )
        }
    }

    if (confirmClearSmb) {
        DialbirdConfirmDialog(
            title = stringResource(R.string.settings_dvr_smb_clear_confirm_title),
            body = stringResource(R.string.settings_dvr_smb_clear_confirm_body),
            confirmLabel = stringResource(R.string.common_clear),
            cancelLabel = stringResource(R.string.common_cancel),
            destructive = true,
            onConfirm = {
                confirmClearSmb = false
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
                onClear()
            },
            onDismiss = { confirmClearSmb = false },
        )
    }
}

private enum class RemoteButtonSlot(@StringRes val labelRes: Int) {
    RED(R.string.remote_slot_red),
    GREEN(R.string.remote_slot_green),
    YELLOW(R.string.remote_slot_yellow),
    BLUE(R.string.remote_slot_blue),
    OK_LONG(R.string.remote_slot_ok_long),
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
        title = stringResource(R.string.settings_remote_key_mapping),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OptionChipGroup(
                title = stringResource(R.string.remote_step_select_button),
                subtitle = stringResource(R.string.remote_step_select_button_sub),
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
                            R.string.remote_slot_assigned,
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
                title = stringResource(R.string.remote_step_assign_action, stringResource(selectedSlot.labelRes)),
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
                DialbirdActionPill(stringResource(R.string.remote_reset_defaults), onClick = onReset)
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
        stringResource(R.string.common_ms_plus_short, norm.offsetMs.toInt())
    } else {
        stringResource(R.string.common_ms_short, norm.offsetMs.toInt())
    }

    // UI-P0-13 & UI-P1-11: AdaptiveDialogScaffold with pinned live preview above scroll body + circular color swatches.
    AdaptiveDialogScaffold(
        title = stringResource(R.string.caption_style_title),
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
                text = stringResource(R.string.caption_live_preview),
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
            OptionChipGroup(title = stringResource(R.string.caption_text_size, norm.textScalePercent)) {
                CaptionStylePresets.TEXT_SCALE_PERCENTS.forEachIndexed { idx, pct ->
                    DialbirdActionPill(
                        stringResource(R.string.common_percent_value, pct),
                        selected = norm.textScalePercent == pct,
                        accentTint = DialbirdGold,
                        selectable = true,
                        focusRequester = if (idx == 0) firstFocus else null,
                    ) {
                        onSave(norm.copy(textScalePercent = pct))
                    }
                }
            }
            OptionChipGroup(title = stringResource(R.string.caption_text_color)) {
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
            OptionChipGroup(title = stringResource(R.string.caption_bg_opacity, norm.bgAlphaPercent)) {
                CaptionStylePresets.BG_ALPHA_PERCENTS.forEach { alpha ->
                    DialbirdActionPill(stringResource(R.string.common_percent_value, alpha), selected = norm.bgAlphaPercent == alpha, accentTint = DialbirdGold, selectable = true) {
                        onSave(norm.copy(bgAlphaPercent = alpha))
                    }
                }
            }
            OptionChipGroup(title = stringResource(R.string.caption_edge_style)) {
                CaptionStylePresets.EDGE_TYPES.forEach { edge ->
                    val labelRes = when (edge) {
                        0 -> R.string.caption_edge_none
                        2 -> R.string.caption_edge_drop_shadow
                        else -> R.string.caption_edge_outline
                    }
                    DialbirdActionPill(stringResource(labelRes), selected = norm.edgeType == edge, accentTint = DialbirdGold, selectable = true) {
                        onSave(norm.copy(edgeType = edge))
                    }
                }
            }
            OptionChipGroup(
                title = stringResource(R.string.caption_timing_offset, offsetLabel),
                subtitle = stringResource(R.string.caption_timing_offset_sub),
                isRadioGroup = false,
            ) {
                CaptionStylePresets.OFFSET_STEP_DELTAS_MS.forEach { delta ->
                    if (delta == 0L) {
                        DialbirdActionPill(stringResource(R.string.common_ms_short, 0), selected = norm.offsetMs == 0L, accentTint = DialbirdGold) {
                            onSave(norm.copy(offsetMs = 0L))
                        }
                    } else {
                        val lbl = if (delta > 0L) {
                            stringResource(R.string.common_ms_plus_short, delta.toInt())
                        } else {
                            stringResource(R.string.common_ms_short, delta.toInt())
                        }
                        DialbirdActionPill(lbl) {
                            onSave(norm.copy(offsetMs = (norm.offsetMs + delta).coerceIn(-10_000L, 10_000L)))
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(stringResource(R.string.common_reset_default), onClick = onReset)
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
        title = stringResource(R.string.settings_country_filter_dialog_title),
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
                    label = stringResource(R.string.settings_country_filter_mode_include),
                    selected = mode == CountryFilterMode.INCLUDE_ONLY,
                    accentTint = DialbirdGold,
                    selectable = true,
                    role = Role.RadioButton,
                    focusRequester = firstFocus,
                    onClick = { onModeChanged(CountryFilterMode.INCLUDE_ONLY) },
                )
                DialbirdActionPill(
                    label = stringResource(R.string.settings_country_filter_mode_exclude),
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
                        R.string.settings_country_filter_dialog_subtitle_exclude
                    } else {
                        R.string.settings_country_filter_dialog_subtitle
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
                    label = stringResource(R.string.settings_country_filter_all),
                    selected = selectedCountries.isEmpty(),
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = onClearAll,
                )
            }
            if (mode == CountryFilterMode.INCLUDE_ONLY) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_country_filter_include_untagged_title),
                    subtitle = stringResource(R.string.settings_country_filter_include_untagged_subtitle),
                    checked = includeUntagged,
                    onCheckedChange = onIncludeUntaggedChanged,
                )
            }
            ClubhouseTextField(
                value = search,
                onValueChange = { search = it },
                label = { Text(stringResource(R.string.settings_country_filter_search_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (filteredDetected.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.settings_country_filter_detected_header),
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
                                R.string.settings_country_filter_chip_count,
                                CountryChannelFilter.labelForCode(code),
                                count,
                            ),
                            selected = isSelected,
                            selectable = true,
                            role = Role.Checkbox,
                            accentTint = DialbirdGold,
                            onClick = { onToggleCountry(code) },
                        )
                    }
                }
            }
            if (filteredPopular.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.settings_country_filter_popular_header),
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
                            accentTint = DialbirdGold,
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
        title = stringResource(R.string.settings_title_optimizer_dialog_title),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_title_optimizer_dialog_subtitle),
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
                    label = { Text(stringResource(R.string.settings_title_optimizer_add_label)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f).focusRequester(firstFocus),
                )
                DialbirdActionPill(
                    label = stringResource(R.string.settings_title_optimizer_add_btn),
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
                    label = stringResource(R.string.settings_title_optimizer_reset_btn),
                    accentTint = DialbirdGold,
                    onClick = onResetDefaults,
                )
            }
        }
    }
}
