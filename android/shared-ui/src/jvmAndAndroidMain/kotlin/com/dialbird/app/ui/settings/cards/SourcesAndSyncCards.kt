package com.dialbird.app.ui.settings.cards

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.hasServerManagedConnections
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGuideHealthEntry
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.guide.GuideDepthAndLogoDiagnosticsLines
import com.dialbird.app.ui.settings.LocalSettingRequesters
import com.dialbird.app.ui.settings.OptionChipGroup
import com.dialbird.app.ui.settings.SettingTarget
import com.dialbird.app.ui.settings.SettingToggleRow
import com.dialbird.app.ui.settings.SettingsCard
import com.dialbird.app.ui.settings.SettingsCardId
import com.dialbird.app.ui.settings.SettingsInsetShape
import com.dialbird.app.ui.settings.SettingsSwitchRingShape
import com.dialbird.app.ui.settings.SourceEditorTarget
import com.dialbird.app.ui.settings.SourceErrorCalloutBox
import com.dialbird.app.ui.settings.UserAgentPresetRow
import com.dialbird.app.ui.settings.settingTargetAnchor
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdGold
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
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourcesSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenSourceEditor: (SourceEditorTarget, String) -> Unit,
    onStartLanOnboarding: () -> Unit,
    onFilterGroups: (PlaylistSourceEntity) -> Unit,
    onRequestDeleteSource: (PlaylistSourceEntity) -> Unit,
) {
    SettingsCard(
        title = stringResource(Res.string.settings_sources_title, state.sources.size),
        subtitle = stringResource(Res.string.settings_sources_subtitle),
        modifier = cardModifier,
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
                onOpenSourceEditor(SourceEditorTarget(null, SourceType.M3U_PLAYLIST), "add_m3u")
            }
            DialbirdActionPill(
                stringResource(Res.string.onboarding_add_stalker),
                focusRequester = focusRestore.rememberRequester("add_stalker"),
            ) { onOpenSourceEditor(SourceEditorTarget(null, SourceType.STALKER), "add_stalker") }
            DialbirdActionPill(
                stringResource(Res.string.onboarding_add_xtream),
                focusRequester = focusRestore.rememberRequester("add_xtream"),
            ) { onOpenSourceEditor(SourceEditorTarget(null, SourceType.XTREAM), "add_xtream") }
            DialbirdActionPill(
                stringResource(Res.string.onboarding_add_hdhomerun),
                focusRequester = focusRestore.rememberRequester("add_hdhr"),
            ) { onOpenSourceEditor(SourceEditorTarget(null, SourceType.HDHOMERUN), "add_hdhr") }
            DialbirdActionPill(
                stringResource(Res.string.onboarding_add_dispatcharr),
                focusRequester = focusRestore.rememberRequester("add_dispatcharr"),
            ) { onOpenSourceEditor(SourceEditorTarget(null, SourceType.DISPATCHARR), "add_dispatcharr") }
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
                onMarkFocus("lan_pair", SettingsCardId.SOURCES)
                onStartLanOnboarding()
            }
            val phoneActive = state.lanSetup.isCompanionMode
            DialbirdActionPill(
                stringResource(if (phoneActive) Res.string.phone_remote_stop else Res.string.phone_remote_start),
                selected = phoneActive,
                enabled = phoneActive || (!state.isMutationRestricted && !state.activeProfile.isKidsProfile),
                focusRequester = focusRestore.rememberRequester("phone_remote"),
            ) {
                onMarkFocus("phone_remote", SettingsCardId.SOURCES)
                if (phoneActive) viewModel.stopLanOnboarding() else viewModel.startPhoneRemote()
            }
            DialbirdActionPill(
                stringResource(if (state.isSyncing) Res.string.common_syncing else Res.string.settings_sync_all),
                enabled = !state.isSyncing && state.sources.any { it.enabled },
                onClick = { viewModel.sync.syncAllSources() },
            )
        }
        val errorSummary = remember(state.sources, state.extraEpgSources) {
            val failingSources = state.sources.filter { it.enabled && it.lastSyncError.isNotBlank() }
            val failingExtraEpg = state.extraEpgSources.filter { it.enabled && !it.lastError.isNullOrBlank() }
            if (failingSources.isEmpty() && failingExtraEpg.isEmpty()) {
                ""
            } else {
                buildList {
                    failingSources.forEach { add("${it.name}: ${it.lastSyncError}") }
                    failingExtraEpg.forEach { add("${it.name}: ${it.lastError.orEmpty()}") }
                }.joinToString("\n")
            }
        }
        if (errorSummary.isNotEmpty()) {
            SourceErrorCalloutBox(
                text = errorSummary,
                borderAlpha = 0.48f,
                maxLines = 8,
            )
        }
        if (state.sources.isNotEmpty()) {
            val activeSyncSourceId by viewModel.sync.activeSyncSourceId.collectAsStateMultiplatform()
            val queuedSyncSourceIds by viewModel.sync.queuedSyncSourceIds.collectAsStateMultiplatform()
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
                            isActiveSyncSource = activeSyncSourceId == src.id,
                            isQueuedSyncSource = src.id in queuedSyncSourceIds,
                            onApplySuggestedOffset = { mins -> viewModel.sync.acceptSuggestedEpgOffset(src.id, mins) },
                            onDismissSuggestedOffset = { viewModel.sync.dismissSuggestedEpgOffset(src.id) },
                            editFocusRequester = focusRestore.rememberRequester(srcEditKey),
                            filterFocusRequester = focusRestore.rememberRequester(srcFilterKey),
                            deleteFocusRequester = focusRestore.rememberRequester(srcDelKey),
                            onToggleEnabled = { en -> viewModel.sync.toggleSourceEnabled(src, en) },
                            onSync = { viewModel.sync.syncSingleSource(src.id) },
                            onRetryGuide = { viewModel.sync.retryGuideForSource(src.id) },
                            onEdit = {
                                onOpenSourceEditor(SourceEditorTarget(src, SourceType.fromString(src.sourceType)), srcEditKey)
                            },
                            onFilterGroups = {
                                onMarkFocus(srcFilterKey, SettingsCardId.SOURCES)
                                onFilterGroups(src)
                            },
                            onDelete = {
                                onMarkFocus(srcDelKey, SettingsCardId.SOURCES)
                                onRequestDeleteSource(src)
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
internal fun ExtraEpgSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenAddModal: () -> Unit,
    onRequestDeleteExtraEpg: (ExtraEpgSourceEntity) -> Unit,
) {
    SettingsCard(
        title = stringResource(Res.string.settings_extra_epg_title, state.extraEpgSources.size),
        subtitle = stringResource(Res.string.settings_extra_epg_subtitle),
        modifier = cardModifier,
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
                onMarkFocus("add_epg", SettingsCardId.EXTRA_EPG)
                onOpenAddModal()
            }
            if (state.extraEpgSources.any { it.enabled }) {
                DialbirdActionPill(
                    label = stringResource(if (state.isSyncing) Res.string.common_syncing else Res.string.settings_sync_extra_epg),
                    enabled = !state.isSyncing,
                    onClick = { viewModel.sync.syncExtraEpgSourcesNow() },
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
                            onToggleEnabled = { viewModel.sync.toggleExtraEpgSource(epgSrc.id) },
                            onDelete = {
                                onMarkFocus(delKey, SettingsCardId.EXTRA_EPG)
                                onRequestDeleteExtraEpg(epgSrc)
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
internal fun BackgroundSyncSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    cardModifier: Modifier = Modifier,
) {
    val supportsBackgroundSync = PlatformSystemInfo.sdkInt > 0
    val isDesktopHost = !supportsBackgroundSync
    SettingsCard(
        title = stringResource(if (supportsBackgroundSync) Res.string.settings_bg_sync_card_title else Res.string.common_refresh),
        subtitle = stringResource(if (supportsBackgroundSync) Res.string.settings_bg_sync_card_subtitle else Res.string.settings_bg_sync_desktop_subtitle),
        modifier = cardModifier,
    ) {
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.BgSync],
            modifier = Modifier.settingTargetAnchor(SettingTarget.BgSync),
            title = stringResource(Res.string.settings_bg_sync_enable_title),
            subtitle = stringResource(
                if (isDesktopHost) Res.string.settings_bg_sync_enable_subtitle_desktop
                else Res.string.settings_bg_sync_enable_subtitle,
            ),
            checked = state.bgSyncEnabled,
            onCheckedChange = viewModel.sync::setBgSyncEnabled,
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
                    onClick = { viewModel.sync.setBgSyncScope(BackgroundSyncScope.FULL_CATALOG_AND_EPG) },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_bg_sync_scope_epg_only),
                    selected = state.bgSyncScope == BackgroundSyncScope.EPG_ONLY,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.sync.setBgSyncScope(BackgroundSyncScope.EPG_ONLY) },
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
                        onClick = { viewModel.sync.setEpgRefreshIntervalHours(hrs) },
                    )
                }
            }
        }
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Launch],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Launch),
            title = stringResource(Res.string.settings_sync_on_launch_title),
            subtitle = stringResource(Res.string.settings_sync_on_launch_subtitle),
            checked = state.syncOnLaunch,
            onCheckedChange = viewModel.sync::setSyncOnLaunch,
        )
        val cacheStats = state.startupCacheStats
        if (supportsBackgroundSync) {
            SettingToggleRow(
                title = stringResource(Res.string.settings_sync_metered_title),
                subtitle = stringResource(Res.string.settings_sync_metered_subtitle),
                checked = state.syncOnMetered,
                onCheckedChange = viewModel.sync::setSyncOnMetered,
            )
        }
        val cacheSubtitle = when {
            state.parent.enabled -> stringResource(Res.string.settings_startup_cache_parental_sub)
            !state.startupCatalogCacheEnabled -> stringResource(Res.string.settings_startup_cache_disabled_sub)
            cacheStats.exists -> {
                val sizeKb = ((cacheStats.sizeBytes + 1023L) / 1024L).coerceAtLeast(1L)
                val chPlural = pluralStringResource(
                    Res.plurals.channels,
                    cacheStats.channelCount,
                    cacheStats.channelCount,
                )
                val epgPlural = pluralStringResource(
                    Res.plurals.settings_startup_cache_epg_plural,
                    cacheStats.epgChannelCount,
                    cacheStats.epgChannelCount,
                )
                val sizeText = stringResource(Res.string.settings_unit_kib_fmt, sizeKb.toString())
                stringResource(Res.string.settings_startup_cache_stats_sub_v2, chPlural, epgPlural, sizeText)
            }
            else -> stringResource(Res.string.settings_startup_cache_empty_sub)
        }
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.StartupCache],
            modifier = Modifier.settingTargetAnchor(SettingTarget.StartupCache),
            title = stringResource(Res.string.settings_startup_cache_title),
            subtitle = cacheSubtitle,
            checked = state.startupCatalogCacheEnabled,
            onCheckedChange = viewModel.sync::setStartupCatalogCacheEnabled,
        )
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
                    onClick = { viewModel.sync.syncEpgOnlyNow() },
                )
            }
            if (cacheStats.exists) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_startup_cache_clear_btn),
                    onClick = { viewModel.sync.clearStartupCatalogCache() },
                )
            }
        }
        StorageMaintenanceSection(
            allowed = !state.isMutationRestricted && !state.isProfileSelectionRequired,
            syncing = state.isSyncing,
            onMeasure = viewModel.settings::measureStorageBreakdown,
            onQuickClean = viewModel.settings::quickCleanCaches,
            onCompact = { withContext(Dispatchers.IO) { viewModel.settings.runSafeVacuum() } },
        )
        DefaultUserAgentSection(
            defaultUserAgent = state.defaultUserAgent,
            onSaveUserAgent = viewModel.settings::setDefaultUserAgent,
        )
        val storedRelay = remember(viewModel, state.activeProfile.id, state.catalogRevision, state.userSyncStatus, state.isHostForeground) {
            viewModel.settings.getUdpxyBaseUrl()
        }
        key(state.activeProfile.id, storedRelay) {
            UdpxyRelaySection(
                loadAddress = viewModel.settings::getUdpxyBaseUrl,
                onSaveAddress = viewModel.settings::setUdpxyBaseUrl,
                enabled = !state.isMutationRestricted && !state.isProfileSelectionRequired,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UdpxyRelaySection(
    loadAddress: () -> String,
    onSaveAddress: (String) -> Boolean,
    enabled: Boolean,
) {
    var draft by remember { mutableStateOf(loadAddress()) }
    var rejected by remember { mutableStateOf(false) }
    fun save(address: String) {
        rejected = !onSaveAddress(address)
        if (!rejected) draft = loadAddress()
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ClubhouseTextField(
            value = draft,
            onValueChange = {
                draft = it
                rejected = false
            },
            enabled = enabled,
            label = { Text(stringResource(Res.string.settings_udpxy_label)) },
            placeholder = { Text("http://192.168.1.2:4022", color = DialbirdTextSubtle, fontSize = 12.sp) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            onDone = { if (enabled) save(draft) },
            isError = rejected,
            singleLine = true,
            forceLtr = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (rejected) {
            Text(
                stringResource(Res.string.settings_err_udpxy),
                color = DialbirdRose,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Text(stringResource(Res.string.settings_udpxy_hint), color = DialbirdTextMuted, fontSize = 12.sp)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(
                stringResource(Res.string.common_save),
                selected = true,
                accentTint = DialbirdGold,
                enabled = enabled,
            ) { save(draft) }
            DialbirdActionPill(stringResource(Res.string.common_clear), enabled = enabled) { save("") }
        }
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
        val saveUaFocus = remember { FocusRequester() }
        ClubhouseTextField(
            value = userAgentDraft,
            onValueChange = { userAgentDraft = it },
            label = { Text(stringResource(Res.string.settings_default_ua_label)) },
            singleLine = true,
            forceLtr = true,
            onDone = { onSaveUserAgent(userAgentDraft) },
            modifier = Modifier.fillMaxWidth().focusProperties { down = saveUaFocus },
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.settings_save_ua),
                selected = true,
                accentTint = DialbirdGold,
                focusRequester = saveUaFocus,
            ) {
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
private fun SourceEnabledSwitch(checked: Boolean, description: String, onChange: (Boolean) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = description }
            .toggleable(
                value = checked, role = Role.Switch,
                interactionSource = remember { MutableInteractionSource() }, indication = null,
                onValueChange = onChange,
            )
            .padding(vertical = 4.dp)
            .border(2.dp, if (focused) ClubhouseFocus else Color.Transparent, SettingsSwitchRingShape)
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Switch(checked = checked, onCheckedChange = null, colors = dialbirdSwitchColors())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceEntryCard(
    source: PlaylistSourceEntity,
    replayCount: Int = 0,
    guideHealthEntry: SourceGuideHealthEntry? = null,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    use24HourTime: Boolean = false,
    isSyncing: Boolean,
    isActiveSyncSource: Boolean = false,
    isQueuedSyncSource: Boolean = false,
    onApplySuggestedOffset: (Int) -> Unit = {},
    onDismissSuggestedOffset: () -> Unit = {},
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
        },
    )
    val enableSourceDesc = stringResource(Res.string.a11y_enable_source, source.name)
    val effectiveExpirySec = SourceExpiryPolicy.effectiveExpiryEpochSec(
        manualExpiryEpochSec = source.manualExpiryEpochSec,
        providerExpiryEpochSec = source.accountExpiryEpochSec,
    )
    val isManualExpiry = SourceExpiryPolicy.isManualOverride(source.manualExpiryEpochSec)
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
                    if (isActiveSyncSource) {
                        DialbirdMetadataTag(stringResource(Res.string.source_syncing_active), DialbirdLiveGreen)
                    } else if (isQueuedSyncSource) {
                        DialbirdMetadataTag(stringResource(Res.string.source_syncing_queued), DialbirdGold)
                    }
                    if (filteredGroupCount > 0) {
                        DialbirdMetadataTag(
                            text = pluralStringResource(Res.plurals.source_groups_badge_active, filteredGroupCount, filteredGroupCount),
                            tint = DialbirdAccentText,
                        )
                    }
                    if (source.enabled && guideHealthEntry != null) {
                        val healthBadge = when {
                            guideHealthEntry.hasHeldGuideFeed ->
                                Res.string.guide_health_badge_held to DialbirdGold
                            guideHealthEntry.lastGuideError.isNotBlank() ->
                                Res.string.guide_health_badge_stale to DialbirdRose
                            GuideHealthPolicy.isHorizonFrozen(guideHealthEntry) ->
                                Res.string.guide_health_badge_frozen to DialbirdGold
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
                // A6: Show guide coverage (matched / total visible) and merged standby count.
                val coverageText = if (guideHealthEntry != null && guideHealthEntry.matchedChannels >= 0 && guideHealthEntry.guideChannels >= 0) {
                    stringResource(Res.string.source_guide_coverage, guideHealthEntry.matchedChannels, guideHealthEntry.guideChannels)
                } else {
                    stringResource(Res.string.source_guide_coverage_unknown)
                }
                val mergedSuffix = if (guideHealthEntry != null && guideHealthEntry.mergedChannels > 0) {
                    " · " + stringResource(Res.string.source_merged_channels_count, guideHealthEntry.mergedChannels)
                } else ""
                Text(
                    text = coverageText + mergedSuffix,
                    color = DialbirdTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
                if (guideHealthEntry != null) {
                    GuideDepthAndLogoDiagnosticsLines(
                        depthMetrics = guideHealthEntry.depthMetrics,
                        logoDiagnostics = guideHealthEntry.logoDiagnostics,
                        fontSizeSp = 12,
                    )
                }
                // A9: Suggested guide offset (never auto-applied; saves via metadata without download).
                val suggestedOffset = guideHealthEntry?.suggestedEpgOffsetMinutes ?: 0
                if (source.enabled && suggestedOffset != 0) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(Res.string.source_epg_offset_suggestion, suggestedOffset),
                            color = DialbirdGold,
                            fontSize = 12.sp,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.source_epg_offset_apply),
                            selected = true,
                            accentTint = DialbirdGold,
                            onClick = { onApplySuggestedOffset(suggestedOffset) },
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.source_epg_offset_dismiss),
                            onClick = onDismissSuggestedOffset,
                        )
                    }
                }
                val neverLabel = stringResource(Res.string.guide_health_never)
                val playlistSyncSec = guideHealthEntry?.lastPlaylistSyncEpochSec?.takeIf { it > 0L }
                    ?: source.lastSyncEpochSec.takeIf { it > 0L } ?: 0L
                val guideSyncSec = guideHealthEntry?.lastGuideSuccessEpochSec?.takeIf { it > 0L }
                    ?: source.lastSyncEpochSec.takeIf { source.lastSyncEpgCount > 0 && it > 0L } ?: 0L
                if (playlistSyncSec > 0L || guideSyncSec > 0L) {
                    val formattedTimes = remember(playlistSyncSec, guideSyncSec, activeTimeZone, use24HourTime, activeLocale, neverLabel) {
                        val zoneId = activeTimeZone.toZoneId()
                        val plLabel = if (playlistSyncSec > 0L) {
                            LocaleFormatters.formatDateTimeWithZone(playlistSyncSec * 1000L, zoneId, use24HourTime, activeLocale)
                        } else neverLabel
                        val gLabel = if (guideSyncSec > 0L) {
                            LocaleFormatters.formatDateTimeWithZone(guideSyncSec * 1000L, zoneId, use24HourTime, activeLocale)
                        } else neverLabel
                        plLabel to gLabel
                    }
                    Text(
                        text = stringResource(Res.string.guide_health_times, formattedTimes.first, formattedTimes.second),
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
            SourceEnabledSwitch(source.enabled, enableSourceDesc, onToggleEnabled)
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(stringResource(Res.string.settings_user_sync_now_btn), enabled = !isSyncing, onClick = onSync)
            if (source.enabled) {
                DialbirdActionPill(stringResource(Res.string.guide_health_retry_btn), enabled = !isSyncing, onClick = onRetryGuide)
            }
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
            SourceEnabledSwitch(source.enabled, enableEpgDesc) { onToggleEnabled() }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DialbirdActionPill(stringResource(Res.string.common_delete), accentTint = DialbirdRose, focusRequester = deleteFocusRequester, onClick = onDelete)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AddExtraEpgDialog(
    onAdd: (String, String) -> String?,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val nameFocus = remember { FocusRequester() }
    val submit = {
        val err = onAdd(name, url)
        if (err == null) onDismiss() else error = err
    }

    AdaptiveDialogScaffold(
        secure = true,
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
                DialbirdActionPill(
                    stringResource(Res.string.settings_add_epg_confirm),
                    selected = true,
                    accentTint = DialbirdGold,
                    onClick = submit,
                )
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
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                onDone = submit,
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
