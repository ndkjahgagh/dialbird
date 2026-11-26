package com.dialbird.app.ui.settings

import android.app.UiModeManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.PersistableBundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.layout.BoxWithConstraints
import com.dialbird.app.ui.PlayQualityPolicies
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.dialbird.app.LocalLaunchDvrFolderPicker
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.R
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.RemoteKeyBindings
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
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.LiveBufferProfile
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexBorderSubtle
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexCardSurfaceFocused
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexInk
import com.dialbird.app.ui.theme.PlexLiveGreen
import com.dialbird.app.ui.theme.PlexMetadataTag
import com.dialbird.app.ui.theme.PlexObsidian
import com.dialbird.app.ui.theme.PlexRose
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexTextSubtle
import com.dialbird.app.ui.theme.PlexWhite
import com.dialbird.app.ui.theme.formatMinuteOfDay
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.TimeZone

private const val MAX_BACKUP_FILE_BYTES = 2 * 1024 * 1024

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun SettingsScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    isPhoneCompact: Boolean = false,
) {
    var pinOpen by remember { mutableStateOf(false) }
    var restrictionsOpen by remember { mutableStateOf(false) }
    // Preserve open Source Editor target & unsaved draft across Home/parental PIN relock (P3-3).
    var editorTarget by remember { mutableStateOf<SourceEditorTarget?>(null) }
    var editorDraft by remember { mutableStateOf<SourceEditorDraft?>(null) }
    var pendingDeleteSource by remember { mutableStateOf<PlaylistSourceEntity?>(null) }
    var showFeedback by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var showBackupModal by remember { mutableStateOf(false) }
    var showRemoteKeyModal by remember { mutableStateOf(false) }
    var showCaptionStyleModal by remember { mutableStateOf(false) }
    var showAddExtraEpgModal by remember { mutableStateOf(false) }
    var showSmbDvrModal by remember { mutableStateOf(false) }
    var filterGroupsSource by remember { mutableStateOf<PlaylistSourceEntity?>(null) }
    var showTvCloneImport by remember { mutableStateOf(false) }
    var showTvCloneShareDialog by remember { mutableStateOf(false) }
    var userAgentDraft by remember(state.defaultUserAgent) { mutableStateOf(state.defaultUserAgent) }
    val activeTimeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId) {
        resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
    }
    val activeLocale = rememberActiveDialbirdLocale()
    val launchDvrFolderPicker = LocalLaunchDvrFolderPicker.current

    if (pinOpen) ParentPinDialog(viewModel, create = !state.parent.enabled) { pinOpen = false }
    if (state.parent.restricted) {
        com.dialbird.app.ui.theme.PlexInfoCard(
            stringResource(R.string.parental_on_title),
            stringResource(R.string.parental_on_body),
            stringResource(R.string.parental_unlock_settings),
            { pinOpen = true },
        )
        return
    }
    if (restrictionsOpen) ParentRestrictions(state, viewModel) { restrictionsOpen = false }
    val hiddenChannels = remember(state.channelPrefs, state.allEnabledChannels) {
        state.allEnabledChannels.filter { state.channelPrefs[it.channelId]?.hidden == true }
    }

    fun openSourceEditor(target: SourceEditorTarget) {
        editorDraft = null
        editorTarget = target
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val cappedWidth = PlayQualityPolicies.largeScreenContentMaxWidthDp(state.isTvDevice, maxWidth.value)
        LazyVerticalGrid(
            columns = if (state.isTvDevice || isPhoneCompact) GridCells.Fixed(1) else GridCells.Adaptive(375.dp),
            modifier = Modifier
                .then(if (cappedWidth != null) Modifier.widthIn(max = cappedWidth.dp).fillMaxWidth() else Modifier.fillMaxSize())
                .focusRestorer(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
        ) {
        // IPTV Playlist & EPG Sources
        item {
            SettingsCard(
                title = stringResource(R.string.settings_sources_title, state.sources.size),
                subtitle = stringResource(R.string.settings_sources_subtitle),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlexActionPill(stringResource(R.string.settings_paste_import_m3u), selected = true, accentTint = PlexGold) {
                        openSourceEditor(SourceEditorTarget(null, SourceType.M3U_PLAYLIST))
                    }
                    PlexActionPill(stringResource(R.string.onboarding_add_stalker)) { openSourceEditor(SourceEditorTarget(null, SourceType.STALKER)) }
                    PlexActionPill(stringResource(R.string.onboarding_add_xtream)) { openSourceEditor(SourceEditorTarget(null, SourceType.XTREAM)) }
                    PlexActionPill(stringResource(R.string.onboarding_add_hdhomerun)) { openSourceEditor(SourceEditorTarget(null, SourceType.HDHOMERUN)) }
                    PlexActionPill(stringResource(R.string.settings_pair_qr)) { viewModel.startLanOnboarding() }
                    PlexActionPill(
                        stringResource(if (state.isSyncing) R.string.common_syncing else R.string.settings_sync_all),
                        enabled = !state.isSyncing && state.sources.any { it.enabled },
                        onClick = { viewModel.syncAllSources() },
                    )
                }
                if (state.sources.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (src in state.sources) {
                            SourceEntryCard(
                                source = src,
                                replayCount = state.replayCountsBySource[src.id] ?: 0,
                                activeTimeZone = activeTimeZone,
                                isSyncing = state.isSyncing,
                                onToggleEnabled = { en -> viewModel.toggleSourceEnabled(src, en) },
                                onSync = { viewModel.syncSingleSource(src.id) },
                                onEdit = {
                                    openSourceEditor(SourceEditorTarget(src, SourceType.fromString(src.sourceType)))
                                },
                                onFilterGroups = { filterGroupsSource = src },
                                onDelete = { pendingDeleteSource = src },
                            )
                        }
                    }
                }
            }
        }

        // Extra XMLTV EPG Sources
        item {
            SettingsCard(
                title = stringResource(R.string.settings_extra_epg_title, state.extraEpgSources.size),
                subtitle = stringResource(R.string.settings_extra_epg_subtitle),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlexActionPill(stringResource(R.string.settings_add_xmltv_feed), selected = true, accentTint = PlexGold) {
                        showAddExtraEpgModal = true
                    }
                    if (state.extraEpgSources.any { it.enabled }) {
                        PlexActionPill(
                            label = stringResource(if (state.isSyncing) R.string.common_syncing else R.string.settings_sync_extra_epg),
                            enabled = !state.isSyncing,
                            onClick = { viewModel.syncExtraEpgSourcesNow() },
                        )
                    }
                }
                if (state.extraEpgSources.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (epgSrc in state.extraEpgSources) {
                            ExtraEpgSourceCard(
                                source = epgSrc,
                                onToggleEnabled = { viewModel.toggleExtraEpgSource(epgSrc.id) },
                                onDelete = { viewModel.deleteExtraEpgSource(epgSrc.id) },
                            )
                        }
                    }
                }
            }
        }

        // Appearance, Language, OLED Dark Mode & Schedule
        item {
            SettingsCard(
                title = stringResource(R.string.settings_appearance_title),
                subtitle = stringResource(R.string.settings_appearance_subtitle),
            ) {
                OptionChipGroup(
                    title = stringResource(R.string.common_language),
                    subtitle = stringResource(R.string.settings_language_subtitle),
                ) {
                    PlexActionPill(
                        label = stringResource(R.string.common_system_default),
                        selected = state.appLanguageTag.isEmpty(),
                        accentTint = PlexGold,
                        onClick = { viewModel.setAppLanguage(DialbirdLocales.SYSTEM_TAG) },
                    )
                    DialbirdLocales.SUPPORTED.forEach { loc ->
                        PlexActionPill(
                            label = loc.endonym,
                            selected = state.appLanguageTag == loc.tag,
                            accentTint = PlexGold,
                            onClick = { viewModel.setAppLanguage(loc.tag) },
                        )
                    }
                }
                OptionChipGroup(title = stringResource(R.string.settings_theme_mode)) {
                    AppThemeMode.entries.forEach { mode ->
                        PlexActionPill(
                            label = stringResource(mode.labelRes),
                            selected = state.themeMode == mode,
                            accentTint = PlexGold,
                            onClick = { viewModel.setThemeMode(mode) },
                        )
                    }
                }
                if (state.themeMode == AppThemeMode.SCHEDULED) {
                    OptionChipGroup(
                        title = stringResource(R.string.settings_light_mode_start, formatMinuteOfDay(state.themeLightStartMin, state.use24HourTime, activeLocale)),
                        subtitle = stringResource(R.string.settings_light_mode_subtitle),
                    ) {
                        PlexActionPill(stringResource(R.string.settings_step_minus_1h)) { viewModel.setThemeLightStartMin(state.themeLightStartMin - 60) }
                        PlexActionPill(stringResource(R.string.settings_step_minus_30m)) { viewModel.setThemeLightStartMin(state.themeLightStartMin - 30) }
                        PlexActionPill(stringResource(R.string.settings_step_plus_30m)) { viewModel.setThemeLightStartMin(state.themeLightStartMin + 30) }
                        PlexActionPill(stringResource(R.string.settings_step_plus_1h)) { viewModel.setThemeLightStartMin(state.themeLightStartMin + 60) }
                    }
                    OptionChipGroup(
                        title = stringResource(R.string.settings_oled_dark_start, formatMinuteOfDay(state.themeDarkStartMin, state.use24HourTime, activeLocale)),
                        subtitle = stringResource(R.string.settings_oled_dark_subtitle),
                    ) {
                        PlexActionPill(stringResource(R.string.settings_step_minus_1h)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin - 60) }
                        PlexActionPill(stringResource(R.string.settings_step_minus_30m)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin - 30) }
                        PlexActionPill(stringResource(R.string.settings_step_plus_30m)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin + 30) }
                        PlexActionPill(stringResource(R.string.settings_step_plus_1h)) { viewModel.setThemeDarkStartMin(state.themeDarkStartMin + 60) }
                    }
                }
            }
        }

        // DVR Storage & Overtime Padding
        item {
            val isExternal = !state.dvrSafTreeUri.isNullOrBlank()
            SettingsCard(
                title = stringResource(R.string.settings_dvr_title),
                subtitle = stringResource(R.string.settings_dvr_subtitle),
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
                ) {
                    PlexActionPill(
                        label = stringResource(R.string.settings_dvr_choose_external),
                        selected = isExternal,
                        accentTint = PlexGold,
                        enabled = launchDvrFolderPicker != null,
                    ) {
                        launchDvrFolderPicker?.invoke {}
                    }
                    if (isExternal) {
                        PlexActionPill(stringResource(R.string.settings_dvr_reset_internal)) {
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
                ) {
                    PlexActionPill(
                        label = stringResource(R.string.settings_dvr_smb_configure),
                        selected = smbActive,
                        accentTint = PlexGold,
                    ) {
                        showSmbDvrModal = true
                    }
                    if (smbActive) {
                        PlexActionPill(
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
                    listOf(
                        CommercialSkipMode.OFF to R.string.common_off,
                        CommercialSkipMode.PROMPT to R.string.settings_dvr_ad_skip_prompt,
                        CommercialSkipMode.AUTO_SKIP to R.string.settings_dvr_ad_skip_auto,
                    ).forEach { (mode, lblRes) ->
                        PlexActionPill(
                            label = stringResource(lblRes),
                            selected = state.commercialSkipMode == mode,
                            accentTint = PlexGold,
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
                        PlexActionPill(lbl, selected = state.commercialJumpSec == sec, accentTint = PlexGold) {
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
                        PlexActionPill(lbl, selected = state.dvrPrePaddingMin == mins, accentTint = PlexGold) {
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
                        PlexActionPill(lbl, selected = state.dvrPostPaddingMin == mins, accentTint = PlexGold) {
                            viewModel.setDvrPadding(state.dvrPrePaddingMin, mins)
                        }
                    }
                }
            }
        }

        item {
            SettingsCard(
                stringResource(R.string.parental_card_title),
                stringResource(if (state.parent.enabled) R.string.parental_card_unlocked_sub else R.string.parental_card_disabled_sub),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.parent.enabled) {
                        PlexActionPill(stringResource(R.string.parental_restricted_content), selected = true) { restrictionsOpen = true }
                        PlexActionPill(stringResource(R.string.parental_lock_now)) { viewModel.lockParentalControls() }
                        PlexActionPill(stringResource(R.string.parental_turn_off_pin)) { viewModel.disableParentalControls() }
                    } else PlexActionPill(stringResource(R.string.parental_set_pin)) { pinOpen = true }
                }
                BiometricParentalToggleRow(state = state, viewModel = viewModel)
            }
        }
        // Quick Setup, Onboarding & Backup
        item {
            SettingsCard(
                title = stringResource(R.string.settings_personalization_title),
                subtitle = stringResource(R.string.settings_personalization_subtitle),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlexActionPill(stringResource(R.string.settings_cities_markets_count, state.selectedMetros.size)) {
                        viewModel.openOnboardingWizard(startStep = 1)
                    }
                    PlexActionPill(stringResource(R.string.settings_leagues_count, state.enabledLeagues.size)) {
                        viewModel.openOnboardingWizard(startStep = 2)
                    }
                    PlexActionPill(stringResource(R.string.settings_favorite_teams_count, state.myTeamEntities.count { it.enabled })) {
                        viewModel.openOnboardingWizard(startStep = 3)
                    }
                    PlexActionPill(stringResource(R.string.settings_rerun_wizard)) {
                        viewModel.openOnboardingWizard(startStep = 0)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlexActionPill(stringResource(R.string.settings_backup_restore_btn)) { showBackupModal = true }
                    PlexActionPill(stringResource(R.string.tv_clone_share_btn), accentTint = PlexGold) { showTvCloneShareDialog = true }
                    PlexActionPill(stringResource(R.string.tv_clone_import_btn)) { showTvCloneImport = true }
                }
            }
        }

        item {
            SettingsCard(title = stringResource(R.string.settings_help_title), subtitle = stringResource(R.string.settings_help_subtitle)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlexActionPill(stringResource(R.string.common_send_feedback)) { showFeedback = true }
                    PlexActionPill(stringResource(R.string.common_privacy_policy)) { showPrivacy = true }
                }
            }
        }

        // Video, AFR & Buffering
        item {
            SettingsCard(
                title = stringResource(R.string.settings_playback_title),
                subtitle = stringResource(R.string.settings_playback_subtitle),
            ) {
                OptionChipGroup(
                    title = stringResource(R.string.settings_afr_title),
                    subtitle = stringResource(R.string.settings_afr_subtitle),
                ) {
                    AfrMode.entries.forEach { mode ->
                        PlexActionPill(stringResource(mode.labelRes), selected = state.afrMode == mode, accentTint = PlexGold) {
                            viewModel.setAfrMode(mode)
                        }
                    }
                }

                OptionChipGroup(title = stringResource(R.string.settings_afr_delay_title), subtitle = stringResource(R.string.settings_afr_delay_subtitle)) {
                    listOf(0, 1000, 2000, 3000).forEach { ms ->
                        PlexActionPill(stringResource(R.string.common_seconds_short, ms / 1000), selected = state.afrSwitchDelayMs == ms, accentTint = PlexGold) {
                            viewModel.setAfrSwitchDelayMs(ms)
                        }
                    }
                }

                OptionChipGroup(title = stringResource(R.string.settings_live_buffer_title)) {
                    LiveBufferProfile.entries.forEach { prof ->
                        PlexActionPill(stringResource(prof.labelRes), selected = state.liveBufferProfile == prof, accentTint = PlexGold) {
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
                            LiveTimeshiftPolicy.isDiskBacked(sec) -> stringResource(R.string.settings_timeshift_disk_min, sec / 60)
                            else -> stringResource(R.string.common_minutes_label, sec / 60)
                        }
                        PlexActionPill(lbl, selected = state.liveTimeshiftSec == sec, accentTint = PlexGold) {
                            viewModel.setLiveTimeshiftSeconds(sec)
                        }
                    }
                }

                OptionChipGroup(title = stringResource(R.string.settings_decoder_title)) {
                    VideoDecoderMode.entries.forEach { mode ->
                        PlexActionPill(stringResource(mode.labelRes), selected = state.videoDecoderMode == mode, accentTint = PlexGold) {
                            viewModel.setVideoDecoderMode(mode)
                        }
                    }
                }

                OptionChipGroup(title = stringResource(R.string.settings_abr_title)) {
                    AbrPolicy.entries.forEach { pol ->
                        PlexActionPill(stringResource(pol.labelRes), selected = state.abrPolicy == pol, accentTint = PlexGold) {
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
                    title = stringResource(R.string.player_stats_for_nerds),
                    subtitle = stringResource(R.string.settings_stats_subtitle),
                    checked = state.showStatsForNerds,
                    onCheckedChange = viewModel::setShowStatsForNerds,
                )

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
                ) {
                    PlexActionPill(stringResource(R.string.settings_remote_key_mapping), accentTint = PlexGold) {
                        showRemoteKeyModal = true
                    }
                    PlexActionPill(stringResource(R.string.settings_caption_style_pct, state.captionStyle.textScalePercent), accentTint = PlexGold) {
                        showCaptionStyleModal = true
                    }
                }
            }
        }

        // Audio Settings
        item {
            SettingsCard(
                title = stringResource(R.string.settings_audio_title),
                subtitle = stringResource(R.string.settings_audio_subtitle),
            ) {
                OptionChipGroup(title = stringResource(R.string.settings_audio_output_mode)) {
                    AudioOutputMode.entries.forEach { mode ->
                        PlexActionPill(stringResource(mode.labelRes), selected = state.audioOutputMode == mode, accentTint = PlexGold) {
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
                OptionChipGroup(title = stringResource(R.string.settings_global_audio_offset, state.audioSyncOffsetMs)) {
                    listOf(-200, -100, -50, 0, 50, 100, 200).forEach { ms ->
                        val lbl = if (ms > 0) stringResource(R.string.common_ms_plus_short, ms) else stringResource(R.string.common_ms_short, ms)
                        PlexActionPill(lbl, selected = state.audioSyncOffsetMs == ms, accentTint = PlexGold) {
                            viewModel.setAudioSyncOffsetMs(ms)
                        }
                    }
                }
            }
        }

        // Guide, Remote, Timezone & Multi-View Hardware
        item {
            val mvBudget = state.multiViewBudget
            val recCap = viewModel.recommendedMultiViewDecoderCap
            SettingsCard(
                title = stringResource(R.string.settings_guide_tz_mv_title),
                subtitle = stringResource(R.string.settings_guide_tz_mv_subtitle),
            ) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_preview_in_guide_title),
                    subtitle = stringResource(R.string.settings_preview_in_guide_subtitle),
                    checked = state.previewInGuide,
                    onCheckedChange = viewModel::setPreviewInGuide,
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
                        stringResource(R.string.settings_using_device_tz, java.util.TimeZone.getDefault().id)
                    } else {
                        stringResource(R.string.settings_using_manual_tz, state.manualTimezoneId.ifBlank { java.util.TimeZone.getDefault().id })
                    },
                    checked = state.useDeviceLocalTimezone,
                    onCheckedChange = viewModel::setUseDeviceLocalTimezone,
                )
                if (!state.useDeviceLocalTimezone) {
                    OptionChipGroup(title = stringResource(R.string.settings_manual_tz_override)) {
                        listOf(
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
                        ).forEach { (id, lblRes) ->
                            PlexActionPill(stringResource(lblRes), selected = state.manualTimezoneId == id, accentTint = PlexGold) {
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
                    listOf(1, 2, 3, 4).forEach { cap ->
                        PlexActionPill(
                            label = stringResource(R.string.settings_mv_decoders_pill, cap),
                            selected = state.multiViewDecoderCap == cap,
                            accentTint = PlexGold,
                            onClick = { viewModel.setMultiViewDecoderCap(cap) },
                        )
                    }
                }

                SettingToggleRow(
                    title = stringResource(R.string.settings_sync_metered_title),
                    subtitle = stringResource(R.string.settings_sync_metered_subtitle),
                    checked = state.syncOnMetered,
                    onCheckedChange = viewModel::setSyncOnMetered,
                )
                OptionChipGroup(title = stringResource(R.string.settings_bg_refresh_title)) {
                    listOf(6, 12, 24).forEach { hrs ->
                        PlexActionPill(
                            label = stringResource(R.string.common_every_hours, hrs),
                            selected = state.epgRefreshIntervalHours == hrs,
                            accentTint = PlexGold,
                            onClick = { viewModel.setEpgRefreshIntervalHours(hrs) },
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ClubhouseTextField(
                        value = userAgentDraft,
                        onValueChange = { userAgentDraft = it },
                        label = { Text(stringResource(R.string.settings_default_ua_label), color = PlexTextMuted, fontSize = 12.sp) },
                        singleLine = true,
                        forceLtr = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PlexActionPill(stringResource(R.string.settings_save_ua), selected = true, accentTint = PlexGold) {
                            viewModel.setDefaultUserAgent(userAgentDraft)
                        }
                        PlexActionPill(stringResource(R.string.common_reset_default)) {
                            userAgentDraft = StreamUrlResolver.DEFAULT_USER_AGENT
                            viewModel.setDefaultUserAgent(StreamUrlResolver.DEFAULT_USER_AGENT)
                        }
                    }
                }
            }
        }

        if (hiddenChannels.isNotEmpty()) {
            item {
                SettingsCard(
                    title = stringResource(R.string.settings_hidden_channels_title, hiddenChannels.size),
                    subtitle = stringResource(R.string.settings_hidden_channels_subtitle),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        hiddenChannels.forEach { ch ->
                            PlexActionPill(stringResource(R.string.settings_restore_channel, ch.title), accentTint = PlexLiveGreen) {
                                viewModel.setChannelHidden(ch.channelId, hidden = false, title = ch.title)
                            }
                        }
                    }
                }
            }
        }
        }
    }

    if (showFeedback) FeedbackDialog { showFeedback = false }
    if (showPrivacy) PrivacyPolicyDialog { showPrivacy = false }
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
                editorDraft = null
            },
            onSave = viewModel::saveSourceAndSync,
            initialDraft = editorDraft,
            onDraftChanged = { editorDraft = it },
            onDiscoverHdHomeRun = viewModel::discoverHdHomeRunTuners,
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
        )
    }

    if (showTvCloneShareDialog) {
        AlertDialog(
            onDismissRequest = { showTvCloneShareDialog = false },
            title = { Text(stringResource(R.string.tv_clone_share_title)) },
            text = { Text(stringResource(R.string.tv_clone_share_choose_body)) },
            dismissButton = {
                PlexActionPill(stringResource(R.string.tv_clone_share_settings_only)) {
                    showTvCloneShareDialog = false
                    viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = false)
                }
            },
            confirmButton = {
                PlexActionPill(stringResource(R.string.tv_clone_share_with_creds), selected = true, accentTint = PlexGold) {
                    showTvCloneShareDialog = false
                    viewModel.startLanOnboarding(cloneShareMode = true, cloneIncludeCredentials = true)
                }
            },
        )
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
            onTest = { host, share, subdir, username, password, keepExistingPassword ->
                viewModel.testSmbDvrConnection(
                    host = host,
                    share = share,
                    subdir = subdir,
                    username = username,
                    password = password,
                    keepExistingPassword = keepExistingPassword,
                )
            },
            onSave = { enabled, host, share, subdir, username, password, keepExistingPassword ->
                viewModel.saveSmbDvrConfig(
                    enabled = enabled,
                    host = host,
                    share = share,
                    subdir = subdir,
                    username = username,
                    password = password,
                    keepExistingPassword = keepExistingPassword,
                )
            },
            onClear = { viewModel.clearSmbDvrConfig() },
            onDismiss = { showSmbDvrModal = false },
        )
    }

    pendingDeleteSource?.let { src ->
        AlertDialog(
            onDismissRequest = { pendingDeleteSource = null },
            title = { Text(stringResource(R.string.settings_delete_source_title)) },
            text = { Text(stringResource(R.string.settings_delete_source_body, src.name)) },
            dismissButton = { PlexActionPill(stringResource(R.string.common_cancel)) { pendingDeleteSource = null } },
            confirmButton = {
                PlexActionPill(stringResource(R.string.settings_delete_source_confirm), selected = true, accentTint = PlexRose) {
                    pendingDeleteSource = null
                    viewModel.deleteSource(src.id)
                }
            },
        )
    }
}

@Composable
private fun SettingsCard(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(PlexCardSurface)
            .border(1.dp, PlexBorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(subtitle, color = PlexTextMuted, fontSize = 14.sp, lineHeight = 20.sp)
        }
        content()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OptionChipGroup(
    title: String,
    subtitle: String? = null,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(com.dialbird.app.ui.theme.PlexDrawerBlack)
            .border(0.75.dp, PlexBorderSubtle.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        if (!subtitle.isNullOrBlank()) {
            Text(subtitle, color = PlexTextSubtle, fontSize = 12.sp)
        }
        FlowRow(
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
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isSyncing: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onSync: () -> Unit,
    onEdit: () -> Unit,
    onFilterGroups: () -> Unit = {},
    onDelete: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val palette = LocalDialbirdColors.current
    val typeLabel = stringResource(DialbirdStringMappers.sourceTypeLabelRes(SourceType.fromString(source.sourceType)))
    val modeLabel = stringResource(
        if (ClassificationMode.fromString(source.classificationMode) == ClassificationMode.CURATED_PASSTHROUGH) {
            R.string.source_mode_playlist_groups
        } else {
            R.string.source_mode_smart_classifier
        }
    )
    val enableSourceDesc = stringResource(R.string.a11y_enable_source, source.name)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(PlexObsidian)
            .border(1.dp, if (source.enabled) PlexBorderSubtle else Color(0x22F43F5E), RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(source.name, color = PlexWhite, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val capacity = pluralStringResource(R.plurals.source_max_streams, source.maxConnections, source.maxConnections)
                Text("$typeLabel · $modeLabel · $capacity", color = PlexTextMuted, fontSize = 13.sp)
                val replaySummary = if (replayCount > 0) " · ${pluralStringResource(R.plurals.source_replay_count, replayCount, replayCount)}" else ""
                val readPrefix = if (source.lastSyncReadCount >= 0) "${stringResource(R.string.source_meta_read_count, source.lastSyncReadCount)} · " else ""
                val priorityLabel = stringResource(R.string.source_meta_priority, source.priority)
                Text(
                    text = "$readPrefix${pluralStringResource(R.plurals.channels, source.lastSyncChannelCount, source.lastSyncChannelCount)}$replaySummary · ${pluralStringResource(R.plurals.epg_programs, source.lastSyncEpgCount, source.lastSyncEpgCount)} · $priorityLabel",
                    color = PlexTextSubtle,
                    fontSize = 12.sp,
                )
                source.accountExpiryEpochSec?.takeIf { it > 0L }?.let { expirySec ->
                    val nowSec = System.currentTimeMillis() / 1000L
                    val remainingSec = expirySec - nowSec
                    val formattedDate = LocaleFormatters.formatDayDate(
                        epochMillis = expirySec * 1000L,
                        zoneId = activeTimeZone.toZoneId(),
                        locale = activeLocale,
                    )
                    val isExpired = remainingSec <= 0L
                    val isExpiringSoon = remainingSec in 1L..(7L * 86_400L)
                    val warningAmber = if (palette.isDark) Color(0xFFF59E0B) else Color(0xFFB45309)
                    val expiryColor = when {
                        isExpired -> PlexRose
                        isExpiringSoon -> warningAmber
                        else -> PlexTextSubtle
                    }
                    val expiryText = stringResource(
                        when {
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
                    Text(stringResource(R.string.common_error_prefix, source.lastSyncError), color = PlexRose, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            var switchFocused by remember { mutableStateOf(false) }
            Switch(
                checked = source.enabled,
                onCheckedChange = onToggleEnabled,
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .border(2.dp, if (switchFocused) ClubhouseFocus else Color.Transparent, RoundedCornerShape(16.dp))
                    .onFocusChanged { switchFocused = it.isFocused }
                    .semantics { contentDescription = enableSourceDesc },
                colors = switchColors(),
            )
        }
        val filteredGroupCount = remember(source.includedGroupsJson) {
            SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson).size
        }
        if (filteredGroupCount > 0) {
            Text(
                text = stringResource(R.string.source_groups_badge_active, filteredGroupCount),
                color = com.dialbird.app.ui.theme.PlexAccentText,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PlexActionPill(stringResource(R.string.common_sync_now), enabled = !isSyncing, onClick = onSync)
            PlexActionPill(
                label = stringResource(R.string.source_groups_filter_btn),
                selected = filteredGroupCount > 0,
                accentTint = if (filteredGroupCount > 0) PlexGold else null,
                enabled = !isSyncing,
                onClick = onFilterGroups,
            )
            PlexActionPill(stringResource(R.string.common_edit), onClick = onEdit)
            PlexActionPill(stringResource(R.string.common_delete), accentTint = PlexRose, selected = false, onClick = onDelete)
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) PlexCardSurfaceFocused else com.dialbird.app.ui.theme.PlexDrawerBlack)
            .border(if (focused) 2.dp else 0.75.dp, if (focused) ClubhouseFocus else PlexBorderSubtle.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .onFocusChanged { focused = it.isFocused }
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = PlexTextSubtle, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = null, colors = switchColors())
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
    var includesCreds by remember { mutableStateOf(false) }
    var confirmShareWithCreds by remember { mutableStateOf(false) }
    var confirmCopyWithCreds by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<String, String>?>(null) }
    var restoring by remember { mutableStateOf(false) }
    var confirmSaveWithCreds by remember { mutableStateOf(false) }
    val initialStatus = stringResource(R.string.settings_backup_initial_status)
    var statusText by remember { mutableStateOf(initialStatus) }

    fun locStr(@StringRes id: Int, vararg args: Any): String {
        val wrapped = AppLocaleContext.wrap(ctx)
        return if (args.isEmpty()) wrapped.getString(id) else wrapped.getString(id, *args)
    }

    fun jsonHasSensitiveSecrets(raw: String): Boolean =
        includesCreds || ConfigBackupCodec.containsSensitiveSecrets(raw)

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

    AdaptiveDialog(onDismissRequest = { if (!restoring) onDismiss() }, maxWidth = 620.dp) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        val showingSensitive = jsonHasSensitiveSecrets(jsonText)
        DisposableEffect(dialogWindow, showingSensitive) {
            if (showingSensitive) {
                dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            onDispose {
                dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(14.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.settings_backup_title), color = PlexWhite, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                PlexActionPill(stringResource(R.string.common_close)) { if (!restoring) onDismiss() }
            }
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(statusText, color = PlexTextMuted, fontSize = 12.sp)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PlexActionPill(stringResource(R.string.settings_backup_export_settings), selected = !includesCreds, accentTint = PlexGold) {
                        scope.launch {
                            includesCreds = false
                            confirmShareWithCreds = false
                            confirmCopyWithCreds = false
                            confirmSaveWithCreds = false
                            runCatching { viewModel.exportBackupJson(includeCredentials = false) }
                                .onSuccess { jsonText = it; statusText = locStr(R.string.settings_backup_exported_sanitized) }
                                .onFailure { statusText = locStr(R.string.settings_backup_export_failed) }
                        }
                    }
                    PlexActionPill(stringResource(R.string.settings_backup_export_creds), selected = includesCreds && jsonText.isNotBlank()) {
                        scope.launch {
                            includesCreds = true
                            confirmShareWithCreds = false
                            confirmCopyWithCreds = false
                            confirmSaveWithCreds = false
                            runCatching { viewModel.exportBackupJson(includeCredentials = true) }
                                .onSuccess { jsonText = it; statusText = locStr(R.string.settings_backup_exported_full) }
                                .onFailure { statusText = locStr(R.string.settings_backup_export_failed) }
                        }
                    }
                    PlexActionPill(stringResource(R.string.settings_backup_open_file), enabled = !restoring) {
                        runCatching { openFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                            .onFailure { statusText = locStr(R.string.settings_backup_no_file_picker) }
                    }
                }
                ClubhouseTextField(
                    value = jsonText,
                    onValueChange = {
                        jsonText = it
                        confirmShareWithCreds = false
                        confirmCopyWithCreds = false
                        confirmSaveWithCreds = false
                    },
                    label = { Text(stringResource(R.string.settings_backup_json_label), color = PlexTextMuted, fontSize = 13.sp) },
                    singleLine = false,
                    forceLtr = true,
                    minLines = 3, maxLines = 7,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp, max = 210.dp),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PlexActionPill(
                        label = stringResource(if (confirmSaveWithCreds) R.string.settings_backup_confirm_save_creds else R.string.settings_backup_save_file),
                        accentTint = if (confirmSaveWithCreds) PlexRose else null,
                        selected = confirmSaveWithCreds,
                        enabled = !restoring && jsonText.isNotBlank(),
                    ) {
                        if (jsonText.isNotBlank()) {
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
                    PlexActionPill(
                        label = stringResource(if (confirmCopyWithCreds) R.string.settings_backup_confirm_copy_creds else R.string.settings_backup_copy),
                        accentTint = if (confirmCopyWithCreds) PlexRose else null,
                        selected = confirmCopyWithCreds,
                        enabled = !restoring && jsonText.isNotBlank(),
                    ) {
                        if (jsonText.isNotBlank()) {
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
                    PlexActionPill(
                        label = stringResource(if (confirmShareWithCreds) R.string.settings_backup_confirm_share_creds else R.string.settings_backup_share),
                        accentTint = if (confirmShareWithCreds) PlexRose else null,
                        selected = confirmShareWithCreds,
                        enabled = !restoring && jsonText.isNotBlank(),
                    ) {
                        if (jsonText.isNotBlank()) {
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
                    PlexActionPill(stringResource(if (restoring) R.string.settings_backup_restoring else R.string.settings_backup_preview_restore), selected = true, accentTint = PlexGold, enabled = !restoring && jsonText.isNotBlank()) {
                        if (restoring) return@PlexActionPill
                        val payload = jsonText.trim()
                        if (payload.isEmpty()) {
                            statusText = locStr(R.string.settings_backup_paste_first)
                        } else {
                            scope.launch {
                                runCatching { withContext(Dispatchers.Default) { ConfigBackupCodec.decodeJson(payload) } }
                                    .onSuccess { decoded ->
                                        val wrapped = AppLocaleContext.wrap(ctx)
                                        val credentials = decoded.sources.count { it.secrets != null }
                                        fun count(label: Int, n: Int) = wrapped.resources.getQuantityString(label, n, n)
                                        preview = payload to wrapped.getString(
                                            R.string.settings_backup_preview_summary,
                                            count(R.plurals.sources, decoded.sources.size),
                                            count(R.plurals.favorites, decoded.favoriteChannelIds.size),
                                            count(R.plurals.team_records, decoded.myTeams.size),
                                            count(R.plurals.sources, credentials),
                                        )
                                    }
                                    .onFailure { statusText = locStr(R.string.settings_backup_unsupported) }
                            }
                        }
                    }
                }
            }
        }
    }
    preview?.let { (raw, summary) ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(stringResource(R.string.settings_backup_restore_dialog_title)) },
            text = { Text(summary) },
            dismissButton = { PlexActionPill(stringResource(R.string.common_cancel)) { preview = null } },
            confirmButton = {
                PlexActionPill(stringResource(R.string.settings_backup_restore_action)) {
                    preview = null
                    restoring = true
                    scope.launch {
                        try {
                            statusText = viewModel.importBackupJson(raw)
                        } catch (failure: Exception) {
                            statusText = locStr(R.string.settings_backup_restore_failed, failure.message.orEmpty().take(160))
                        } finally {
                            restoring = false
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = PlexWhite,
    unfocusedTextColor = PlexWhite,
    focusedBorderColor = PlexWhite,
    unfocusedBorderColor = PlexBorderSubtle,
    cursorColor = com.dialbird.app.ui.theme.PlexAccentText,
)

@Composable
private fun switchColors() = SwitchDefaults.colors(
    checkedThumbColor = PlexInk,
    checkedTrackColor = PlexGold,
    uncheckedThumbColor = PlexWhite,
    uncheckedTrackColor = PlexBorderSubtle,
)

@Composable
fun PrivacyPolicyDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val tv = context.getSystemService(UiModeManager::class.java)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    val policyAddress = stringResource(R.string.privacy_policy_url)
    val contactAddress = policyAddress + "#contact"
    var browserUnavailable by remember { mutableStateOf(false) }
    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 560.dp) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .background(PlexCardSurface, RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.settings_privacy_title), color = PlexWhite, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_effective), color = PlexTextMuted)
            Text(stringResource(R.string.settings_privacy_h1), color = PlexWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b1), color = PlexTextMuted)
            Text(stringResource(R.string.settings_privacy_h2), color = PlexWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b2), color = PlexTextMuted)
            Text(stringResource(R.string.settings_privacy_h3), color = PlexWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b3), color = PlexTextMuted)
            Text(stringResource(R.string.settings_privacy_h4), color = PlexWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b4), color = PlexTextMuted)
            Text(stringResource(R.string.settings_privacy_b5), color = PlexTextMuted)
            Text(stringResource(R.string.settings_privacy_h5), color = PlexWhite, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_privacy_b6), color = PlexTextMuted)
            Text(contactAddress, color = com.dialbird.app.ui.theme.PlexAccentText)
            if (!tv) {
                PlexActionPill(stringResource(R.string.settings_privacy_open_public)) {
                    browserUnavailable = runCatching { uriHandler.openUri(policyAddress) }.isFailure
                }
                PlexActionPill(stringResource(R.string.settings_privacy_contact)) {
                    browserUnavailable = runCatching { uriHandler.openUri(contactAddress) }.isFailure
                }
                if (browserUnavailable) Text(stringResource(R.string.settings_privacy_browser_unavailable), color = PlexTextMuted)
            }
            PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtraEpgSourceCard(
    source: ExtraEpgSourceEntity,
    onToggleEnabled: () -> Unit,
    onDelete: () -> Unit,
) {
    val enableEpgDesc = stringResource(R.string.a11y_enable_source, source.name)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(PlexObsidian)
            .border(1.dp, if (source.enabled) PlexBorderSubtle else Color(0x22F43F5E), RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(source.name, color = PlexWhite, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(source.epgUrl, color = PlexTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = pluralStringResource(R.plurals.epg_programs, source.programCount, source.programCount),
                    color = PlexTextSubtle,
                    fontSize = 12.sp,
                )
                source.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(stringResource(R.string.common_error_prefix, err), color = PlexRose, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            var switchFocused by remember { mutableStateOf(false) }
            Switch(
                checked = source.enabled,
                onCheckedChange = { onToggleEnabled() },
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .border(2.dp, if (switchFocused) ClubhouseFocus else Color.Transparent, RoundedCornerShape(16.dp))
                    .onFocusChanged { switchFocused = it.isFocused }
                    .semantics { contentDescription = enableEpgDesc },
                colors = switchColors(),
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PlexActionPill(stringResource(R.string.common_delete), accentTint = PlexRose, onClick = onDelete)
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

    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 540.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.settings_add_epg_title), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.settings_add_epg_body), color = PlexTextMuted, fontSize = 13.sp)
            ClubhouseTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.settings_add_epg_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = url,
                onValueChange = { url = it; error = null },
                label = { Text(stringResource(R.string.settings_add_epg_url_label)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                singleLine = true,
                forceLtr = true,
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, color = PlexRose, fontSize = 13.sp) }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PlexActionPill(stringResource(R.string.common_cancel), onClick = onDismiss)
                PlexActionPill(stringResource(R.string.settings_add_epg_confirm), selected = true, accentTint = PlexGold) {
                    val err = onAdd(name, url)
                    if (err == null) onDismiss() else error = err
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmbDvrConfigDialog(
    smbState: SmbDvrUiState,
    onTest: (host: String, share: String, subdir: String, username: String, password: String, keepExistingPassword: Boolean) -> Unit,
    onSave: (enabled: Boolean, host: String, share: String, subdir: String, username: String, password: String, keepExistingPassword: Boolean) -> Unit,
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
    var saving by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }

    val errHostShare = stringResource(R.string.settings_dvr_smb_err_host_share)
    val errNonLan = stringResource(R.string.settings_dvr_smb_err_non_lan)
    val errInvalidShare = stringResource(R.string.settings_dvr_smb_err_invalid_share)
    val errInvalidSubdir = stringResource(R.string.settings_dvr_smb_err_invalid_subdir)

    AdaptiveDialog(onDismissRequest = { if (!saving) onDismiss() }, maxWidth = 580.dp) {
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
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(14.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_dvr_smb_dialog_title),
                    color = PlexWhite,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                PlexActionPill(stringResource(R.string.common_close), enabled = !saving, onClick = onDismiss)
            }
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_dvr_smb_dialog_body),
                    color = PlexTextMuted,
                    fontSize = 13.sp,
                )
                SettingToggleRow(
                    title = stringResource(R.string.settings_dvr_smb_enable_title),
                    subtitle = stringResource(R.string.settings_dvr_smb_enable_subtitle),
                    checked = enabled,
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
                PlexActionPill(
                    label = stringResource(if (showPassword) R.string.source_hide_password else R.string.source_show_password),
                    selected = showPassword,
                ) {
                    showPassword = !showPassword
                }
                when {
                    smbState.testing -> {
                        Text(
                            text = stringResource(R.string.settings_dvr_smb_testing),
                            color = com.dialbird.app.ui.theme.PlexAccentText,
                            fontSize = 13.sp,
                        )
                    }
                    localError != null -> {
                        Text(localError.orEmpty(), color = PlexRose, fontSize = 13.sp)
                    }
                    !smbState.testResultMessage.isNullOrBlank() -> {
                        val msg = smbState.testResultMessage.orEmpty()
                        val isOk = msg.startsWith("Connected", ignoreCase = true)
                        Text(
                            text = msg,
                            color = if (isOk) PlexLiveGreen else PlexRose,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PlexActionPill(
                    label = stringResource(R.string.common_clear),
                    accentTint = PlexRose,
                    enabled = !saving && !smbState.testing,
                ) {
                    enabled = false
                    host = ""
                    share = ""
                    subdir = "Dialbird"
                    username = ""
                    password = ""
                    passwordModified = false
                    showPassword = false
                    localError = null
                    onClear()
                }
                PlexActionPill(
                    label = stringResource(R.string.settings_dvr_smb_test_btn),
                    enabled = !saving && !smbState.testing && host.isNotBlank() && share.isNotBlank(),
                ) {
                    localError = null
                    onTest(
                        host,
                        share,
                        subdir,
                        username,
                        password,
                        !passwordModified && smbState.hasPassword,
                    )
                }
                PlexActionPill(
                    label = stringResource(R.string.common_save),
                    selected = true,
                    accentTint = PlexGold,
                    enabled = !saving && !smbState.testing,
                ) {
                    val cleanHost = host.trim()
                    val cleanShare = share.trim()
                    val cleanSubdir = subdir.trim()
                    if (enabled && (cleanHost.isEmpty() || cleanShare.isEmpty())) {
                        localError = errHostShare
                        return@PlexActionPill
                    }
                    if (cleanShare.isNotEmpty() && SmbRecordingStorage.sanitizeShareName(cleanShare) == null) {
                        localError = errInvalidShare
                        return@PlexActionPill
                    }
                    if (SmbRecordingStorage.sanitizeSubdir(cleanSubdir) == null) {
                        localError = errInvalidSubdir
                        return@PlexActionPill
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
                        )
                        onDismiss()
                    }
                }
            }
        }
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
    val currentAction = when (selectedSlot) {
        RemoteButtonSlot.RED -> bindings.red
        RemoteButtonSlot.GREEN -> bindings.green
        RemoteButtonSlot.YELLOW -> bindings.yellow
        RemoteButtonSlot.BLUE -> bindings.blue
        RemoteButtonSlot.OK_LONG -> bindings.okLongPress
    }

    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 620.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(14.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.settings_remote_key_mapping), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                PlexActionPill(stringResource(R.string.common_done), selected = true, accentTint = PlexGold, onClick = onDismiss)
            }
            Column(
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OptionChipGroup(
                    title = stringResource(R.string.remote_step_select_button),
                    subtitle = stringResource(R.string.remote_step_select_button_sub),
                ) {
                    RemoteButtonSlot.entries.forEach { slot ->
                        val assigned = when (slot) {
                            RemoteButtonSlot.RED -> bindings.red
                            RemoteButtonSlot.GREEN -> bindings.green
                            RemoteButtonSlot.YELLOW -> bindings.yellow
                            RemoteButtonSlot.BLUE -> bindings.blue
                            RemoteButtonSlot.OK_LONG -> bindings.okLongPress
                        }
                        PlexActionPill(
                            label = stringResource(
                                R.string.remote_slot_assigned,
                                stringResource(slot.labelRes),
                                stringResource(DialbirdStringMappers.remoteKeyActionLabelRes(assigned)),
                            ),
                            selected = selectedSlot == slot,
                            accentTint = PlexGold,
                            onClick = { selectedSlot = slot },
                        )
                    }
                }
                OptionChipGroup(
                    title = stringResource(R.string.remote_step_assign_action, stringResource(selectedSlot.labelRes)),
                ) {
                    RemoteKeyAction.entries.forEach { action ->
                        PlexActionPill(
                            label = stringResource(DialbirdStringMappers.remoteKeyActionLabelRes(action)),
                            selected = currentAction == action,
                            accentTint = PlexGold,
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
                    PlexActionPill(stringResource(R.string.remote_reset_defaults), onClick = onReset)
                }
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

    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 600.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(14.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.caption_style_title), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                PlexActionPill(stringResource(R.string.common_done), selected = true, accentTint = PlexGold, onClick = onDismiss)
            }
            Column(
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF101815))
                        .border(1.dp, PlexBorderSubtle, RoundedCornerShape(10.dp))
                        .padding(14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.caption_live_preview),
                        color = Color(norm.textColorArgb),
                        fontSize = previewFontSp,
                        style = TextStyle(shadow = previewShadow),
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(previewBg)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                OptionChipGroup(title = stringResource(R.string.caption_text_size, norm.textScalePercent)) {
                    listOf(75, 100, 125, 150, 175, 200).forEach { pct ->
                        PlexActionPill(stringResource(R.string.common_percent_value, pct), selected = norm.textScalePercent == pct, accentTint = PlexGold) {
                            onSave(norm.copy(textScalePercent = pct))
                        }
                    }
                }
                OptionChipGroup(title = stringResource(R.string.caption_text_color)) {
                    listOf(
                        R.string.caption_color_white to 0xFFFFFFFF.toInt(),
                        R.string.caption_color_yellow to 0xFFFFE066.toInt(),
                        R.string.caption_color_cyan to 0xFF67E8F9.toInt(),
                        R.string.caption_color_mint to 0xFF86EFAC.toInt(),
                    ).forEach { (labelRes, argb) ->
                        PlexActionPill(stringResource(labelRes), selected = norm.textColorArgb == argb, accentTint = PlexGold) {
                            onSave(norm.copy(textColorArgb = argb))
                        }
                    }
                }
                OptionChipGroup(title = stringResource(R.string.caption_bg_opacity, norm.bgAlphaPercent)) {
                    listOf(0, 25, 50, 70, 85, 100).forEach { alpha ->
                        PlexActionPill(stringResource(R.string.common_percent_value, alpha), selected = norm.bgAlphaPercent == alpha, accentTint = PlexGold) {
                            onSave(norm.copy(bgAlphaPercent = alpha))
                        }
                    }
                }
                OptionChipGroup(title = stringResource(R.string.caption_edge_style)) {
                    listOf(
                        0 to R.string.caption_edge_none,
                        1 to R.string.caption_edge_outline,
                        2 to R.string.caption_edge_drop_shadow,
                    ).forEach { (edge, labelRes) ->
                        PlexActionPill(stringResource(labelRes), selected = norm.edgeType == edge, accentTint = PlexGold) {
                            onSave(norm.copy(edgeType = edge))
                        }
                    }
                }
                OptionChipGroup(
                    title = stringResource(R.string.caption_timing_offset, offsetLabel),
                    subtitle = stringResource(R.string.caption_timing_offset_sub),
                ) {
                    PlexActionPill(stringResource(R.string.common_ms_short, -500)) { onSave(norm.copy(offsetMs = (norm.offsetMs - 500L).coerceIn(-10_000L, 10_000L))) }
                    PlexActionPill(stringResource(R.string.common_ms_short, -250)) { onSave(norm.copy(offsetMs = (norm.offsetMs - 250L).coerceIn(-10_000L, 10_000L))) }
                    PlexActionPill(stringResource(R.string.common_ms_short, 0), selected = norm.offsetMs == 0L, accentTint = PlexGold) {
                        onSave(norm.copy(offsetMs = 0L))
                    }
                    PlexActionPill(stringResource(R.string.common_ms_plus_short, 250)) { onSave(norm.copy(offsetMs = (norm.offsetMs + 250L).coerceIn(-10_000L, 10_000L))) }
                    PlexActionPill(stringResource(R.string.common_ms_plus_short, 500)) { onSave(norm.copy(offsetMs = (norm.offsetMs + 500L).coerceIn(-10_000L, 10_000L))) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlexActionPill(stringResource(R.string.common_reset_default), onClick = onReset)
                }
            }
        }
    }
}
