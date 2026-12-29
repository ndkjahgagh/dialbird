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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.JellyfinSkipSegmentMode
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.JellyfinQualityPreset
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.data.mapping.TitleOptimizerConfig
import com.dialbird.app.i18n.LocaleFormatters
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.settings.LocalSettingRequesters
import com.dialbird.app.ui.settings.OptionChipGroup
import com.dialbird.app.ui.settings.SettingTarget
import com.dialbird.app.ui.settings.SettingToggleRow
import com.dialbird.app.ui.settings.SettingsCard
import com.dialbird.app.ui.settings.SettingsCardId
import com.dialbird.app.ui.settings.SettingsInsetShape
import com.dialbird.app.ui.settings.settingTargetAnchor
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.vod.jellyfinPresetLabel
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

private val SETTINGS_MV_DECODER_CAPS = listOf(1, 2, 3, 4)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChannelFiltersSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenCountryFilter: () -> Unit,
    onOpenTitleOptimizerWords: () -> Unit,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val activeCountriesSorted = remember(state.allowedCountries) { state.allowedCountries.sorted() }
    val countryCodes = LocaleFormatters.isolateLtr(activeCountriesSorted.joinToString(", "), isRtl)
    val countrySummary = when {
        activeCountriesSorted.isEmpty() -> stringResource(Res.string.settings_country_filter_all)
        state.countryFilterMode == CountryFilterMode.EXCLUDE_SELECTED -> stringResource(
            Res.string.settings_country_filter_excluded,
            countryCodes,
        )
        state.countryFilterIncludeUntagged -> stringResource(
            Res.string.settings_country_filter_active_with_untagged,
            countryCodes,
        )
        else -> stringResource(
            Res.string.settings_country_filter_active,
            countryCodes,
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
    val searchCountryFocus = LocalSettingRequesters.current[SettingTarget.CountryFilter]
    SettingsCard(
        title = stringResource(Res.string.settings_channel_filter_card_title),
        subtitle = stringResource(Res.string.settings_channel_filter_card_subtitle),
        modifier = cardModifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .settingTargetAnchor(SettingTarget.CountryFilter)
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
                    modifier = if (searchCountryFocus != null) Modifier.focusRequester(searchCountryFocus) else Modifier,
                ) {
                    onMarkFocus("country_filter_btn", SettingsCardId.CHANNEL_FILTERS)
                    onOpenCountryFilter()
                }
                if (activeCountriesSorted.isNotEmpty()) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_country_filter_reset_btn),
                    ) {
                        viewModel.settings.setAllowedCountries(emptySet())
                    }
                }
            }
        }
        if (activeCountriesSorted.isNotEmpty() && state.countryFilterMode == CountryFilterMode.INCLUDE_ONLY) {
            SettingToggleRow(
                title = stringResource(Res.string.settings_country_filter_include_untagged_title),
                subtitle = stringResource(Res.string.settings_country_filter_include_untagged_subtitle),
                checked = state.countryFilterIncludeUntagged,
                onCheckedChange = viewModel.settings::setCountryFilterIncludeUntagged,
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
            modifier = Modifier.settingTargetAnchor(SettingTarget.Optimize),
            title = stringResource(Res.string.settings_title_optimizer_title),
            subtitle = stringResource(Res.string.settings_title_optimizer_subtitle),
            checked = state.titleOptimizerEnabled,
            onCheckedChange = viewModel.settings::setTitleOptimizerEnabled,
        )
        if (state.titleOptimizerEnabled) {
            Text(
                text = stringResource(
                    Res.string.settings_title_optimizer_preview,
                    LocaleFormatters.isolateLtr(sampleRaw, isRtl),
                    LocaleFormatters.isolateLtr(sampleCleaned, isRtl),
                ),
                color = DialbirdLiveGreen,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            SettingToggleRow(
                title = stringResource(Res.string.settings_title_optimizer_strip_country_title),
                subtitle = stringResource(Res.string.settings_title_optimizer_strip_country_subtitle),
                checked = state.titleOptimizerStripCountryPrefixes,
                onCheckedChange = viewModel.settings::setTitleOptimizerStripCountryPrefixes,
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
                    onMarkFocus("title_opt_words_btn", SettingsCardId.CHANNEL_FILTERS)
                    onOpenTitleOptimizerWords()
                }
            }
        }
    }
}

@Composable
internal fun GuideAndMultiViewSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    isRtl: Boolean,
    cardModifier: Modifier = Modifier,
) {
    SettingsCard(
        title = stringResource(Res.string.settings_guide_tz_mv_title),
        subtitle = stringResource(Res.string.settings_guide_tz_mv_subtitle),
        modifier = cardModifier,
    ) {
        if (SettingTarget.Preview.available(state.enabledModules)) {
            var showPlaceholderPrograms by remember(
                viewModel, state.activeProfile.id, state.catalogRevision, state.userSyncStatus, state.isHostForeground,
            ) {
                mutableStateOf(viewModel.settings.isDummyEpgFallbackEnabled())
            }
            SettingToggleRow(
                title = stringResource(Res.string.settings_epg_fallback_title),
                subtitle = stringResource(Res.string.settings_epg_fallback_summary),
                checked = showPlaceholderPrograms,
                enabled = !state.isMutationRestricted,
                onCheckedChange = {
                    viewModel.settings.setDummyEpgFallbackEnabled(it)
                    showPlaceholderPrograms = viewModel.settings.isDummyEpgFallbackEnabled()
                },
            )
            SettingToggleRow(
                focusRequester = LocalSettingRequesters.current[SettingTarget.Preview],
                modifier = Modifier.settingTargetAnchor(SettingTarget.Preview),
                title = stringResource(Res.string.settings_preview_in_guide_title),
                subtitle = stringResource(Res.string.settings_preview_in_guide_subtitle),
                checked = state.previewInGuide,
                onCheckedChange = viewModel.settings::setPreviewInGuide,
            )
            SettingToggleRow(
                title = stringResource(Res.string.settings_auto_preview_guide_title),
                subtitle = stringResource(Res.string.settings_auto_preview_guide_subtitle),
                checked = state.autoPreviewInGuide,
                enabled = state.previewInGuide,
                onCheckedChange = viewModel.settings::setAutoPreviewInGuide,
            )
        }
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Clock],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Clock),
            title = stringResource(Res.string.settings_corner_clock_title),
            subtitle = stringResource(Res.string.settings_corner_clock_subtitle),
            checked = state.showCornerClock,
            onCheckedChange = viewModel.settings::setShowCornerClock,
        )
        if (SettingTarget.Zap.available(state.enabledModules)) SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Zap],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Zap),
            title = stringResource(Res.string.settings_invert_zap_title),
            subtitle = stringResource(Res.string.settings_invert_zap_subtitle),
            checked = state.invertChannelUpDown,
            onCheckedChange = viewModel.settings::setInvertChannelUpDown,
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.TimeFormat],
            modifier = Modifier.settingTargetAnchor(SettingTarget.TimeFormat),
            title = stringResource(Res.string.settings_use_24h_title),
            subtitle = stringResource(Res.string.settings_use_24h_subtitle),
            checked = state.use24HourTime,
            onCheckedChange = viewModel.settings::setUse24HourTime,
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.TimeZone],
            modifier = Modifier.settingTargetAnchor(SettingTarget.TimeZone),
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
            onCheckedChange = viewModel.settings::setUseDeviceLocalTimezone,
        )
        if (!state.useDeviceLocalTimezone) {
            OptionChipGroup(title = stringResource(Res.string.settings_manual_tz_override)) {
                SETTINGS_MANUAL_TIMEZONES.forEach { (id, lblRes) ->
                    DialbirdActionPill(stringResource(lblRes), selected = state.manualTimezoneId == id, accentTint = DialbirdGold, selectable = true) {
                        viewModel.settings.setManualTimezoneId(id)
                    }
                }
            }
        }
        if (SettingTarget.Resume.available(state.enabledModules)) SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Resume],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Resume),
            title = stringResource(Res.string.settings_auto_resume_title),
            subtitle = stringResource(Res.string.settings_auto_resume_subtitle),
            checked = state.autoResumeLastChannel,
            onCheckedChange = viewModel.settings::setAutoResumeLastChannel,
        )
        if (SettingTarget.Offline.available(state.enabledModules)) SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Offline],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Offline),
            title = stringResource(Res.string.settings_show_offline_title),
            subtitle = stringResource(Res.string.settings_show_offline_subtitle),
            checked = state.showUnhealthyFeeds,
            onCheckedChange = viewModel::setShowUnhealthyFeeds,
        )

        if (!SettingTarget.Scaling.available(state.enabledModules)) return@SettingsCard
        val mvBudget = state.multiViewBudget
        val recCap = viewModel.recommendedMultiViewDecoderCap
        val tilesPlural = pluralStringResource(
            Res.plurals.settings_mv_cap_tiles_plural,
            mvBudget.maxConcurrentTiles,
            mvBudget.maxConcurrentTiles,
        )
        OptionChipGroup(
            title = stringResource(Res.string.settings_mv_cap_title, recCap),
            subtitle = stringResource(
                Res.string.settings_mv_cap_subtitle_v2,
                mvBudget.sourceConnectionSum,
                mvBudget.deviceDecoderCap,
                tilesPlural,
                stringResource(if (mvBudget.isMultiViewSupported) Res.string.settings_mv_unlocked else Res.string.settings_mv_requires_two),
            ),
        ) {
            SETTINGS_MV_DECODER_CAPS.forEach { cap ->
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_mv_decoders_pill, cap),
                    selected = state.multiViewDecoderCap == cap,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.multiView.setMultiViewDecoderCap(cap) },
                )
            }
        }

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Scaling],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Scaling),
            title = stringResource(Res.string.settings_mv_smart_scaling_title),
            subtitle = stringResource(Res.string.settings_mv_smart_scaling_subtitle),
            checked = state.multiViewSmartScaling,
            onCheckedChange = viewModel.multiView::setMultiViewSmartScaling,
        )
    }
}

@Composable
internal fun OnDemandSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenJellyfinModal: () -> Unit,
    onConfirmDisconnectJellyfin: () -> Unit,
    onSaveTmdbToken: (String) -> Unit,
) {
    val jf = state.jellyfin
    val canConnect = SettingTarget.JellyfinConnect.available(state.enabledModules)
    SettingsCard(
        title = stringResource(Res.string.settings_on_demand_title),
        subtitle = stringResource(Res.string.settings_on_demand_subtitle),
        modifier = cardModifier,
    ) {
        // P1-16: Route IPTV VOD toggle through setEnabledAppModules so ensureValidSelection() & ModuleGatingPolicy stay in sync.
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Vod],
            title = stringResource(Res.string.settings_iptv_vod_title),
            subtitle = stringResource(Res.string.settings_iptv_vod_subtitle),
            checked = state.enabledModules.iptvVod,
            onCheckedChange = { checked ->
                viewModel.settings.setEnabledAppModules(state.enabledModules.copy(iptvVod = checked))
            },
            modifier = Modifier
                .settingTargetAnchor(SettingTarget.Vod)
                .focusProperties {
                    if (canConnect) down = focusRestore.rememberRequester("jellyfin_cfg")
                },
        )

        // A saved account can still be disconnected with the module off.
        if (canConnect || jf.isConfigured) OptionChipGroup(
            focusRequester = if (canConnect) LocalSettingRequesters.current[SettingTarget.JellyfinConnect] else null,
            modifier = if (canConnect) Modifier.settingTargetAnchor(SettingTarget.JellyfinConnect) else Modifier,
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
            if (canConnect) DialbirdActionPill(
                label = stringResource(if (jf.isConfigured) Res.string.settings_jellyfin_reconnect else Res.string.settings_jellyfin_connect_btn),
                selected = jf.isConfigured,
                accentTint = DialbirdGold,
                focusRequester = focusRestore.rememberRequester("jellyfin_cfg"),
            ) {
                onMarkFocus("jellyfin_cfg", SettingsCardId.ON_DEMAND)
                onOpenJellyfinModal()
            }
            if (jf.isConfigured) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_jellyfin_disconnect_btn),
                    accentTint = DialbirdRose,
                    focusRequester = focusRestore.rememberRequester("jellyfin_disconnect"),
                ) {
                    onMarkFocus("jellyfin_disconnect", SettingsCardId.ON_DEMAND)
                    onConfirmDisconnectJellyfin()
                }
            }
        }

        if (canConnect && jf.isConfigured) {
            val activePreset = JellyfinQualityPreset.fromBitrateBps(jf.maxStreamingBitrateBps)
            OptionChipGroup(
                title = stringResource(Res.string.settings_jellyfin_quality_title),
                subtitle = stringResource(Res.string.settings_jellyfin_quality_subtitle),
            ) {
                JellyfinQualityPreset.entries.forEach { preset ->
                    DialbirdActionPill(
                        label = jellyfinPresetLabel(preset),
                        selected = activePreset == preset,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = { viewModel.jellyfin.setJellyfinMaxBitrateBps(preset.maxBitrateBps) },
                    )
                }
            }
            SettingToggleRow(
                title = stringResource(Res.string.settings_jellyfin_live_tv_title),
                subtitle = stringResource(Res.string.settings_jellyfin_live_tv_sub),
                checked = state.jellyfinLiveTvEnabled,
                onCheckedChange = viewModel::setJellyfinLiveTvEnabled,
            )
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
                        onClick = { viewModel.jellyfin.setSkipSegmentMode(mode) },
                    )
                }
            }
        }

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.IntroDb],
            modifier = Modifier.settingTargetAnchor(SettingTarget.IntroDb),
            title = stringResource(Res.string.settings_introdb_title),
            subtitle = stringResource(Res.string.settings_introdb_subtitle),
            checked = state.introDbEnabled,
            onCheckedChange = viewModel.uxPersonalization::setIntroDbEnabled,
        )

        SettingToggleRow(
            title = stringResource(Res.string.settings_hide_episode_spoilers_title),
            subtitle = stringResource(Res.string.settings_hide_episode_spoilers_subtitle),
            checked = state.hideUnstartedEpisodeSpoilers,
            onCheckedChange = viewModel.uxPersonalization::setHideUnstartedEpisodeSpoilers,
        )

        // M222: Offline download storage cap (0 = Unlimited, synced with plex_offline_max_storage_gb).
        if (state.enabledModules.hasAnyVod || state.vodDownloads.isNotEmpty()) {
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            val activeLocale = rememberActiveDialbirdLocale()
            OptionChipGroup(
                title = stringResource(Res.string.settings_offline_max_storage_title),
            ) {
                val presets = listOf(0, 2, 5, 10, 20, 50)
                presets.forEach { gb ->
                    val label = if (gb == 0) {
                        stringResource(Res.string.settings_offline_max_storage_unlimited)
                    } else {
                        val formattedGb = String.format(LocaleFormatters.westernDigitLocale(activeLocale), "%d", gb)
                        LocaleFormatters.isolateLtr(stringResource(Res.string.settings_unit_gb_fmt, formattedGb), isRtl)
                    }
                    DialbirdActionPill(
                        label = label,
                        selected = state.offlineMaxStorageGb == gb,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = { viewModel.settings.setOfflineMaxStorageGb(gb) },
                    )
                }
            }
        }

        TmdbTokenSettingsSection(
            tmdbConfigured = state.tmdbConfigured,
            onSaveToken = onSaveTmdbToken,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TmdbTokenSettingsSection(
    tmdbConfigured: Boolean,
    onSaveToken: (String) -> Unit,
) {
    var tokenDraft by remember { mutableStateOf("") }
    val searchTmdbFocus = LocalSettingRequesters.current[SettingTarget.TmdbToken]
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .settingTargetAnchor(SettingTarget.TmdbToken)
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
                text = stringResource(if (tmdbConfigured) Res.string.tmdb_key_saved else Res.string.settings_tmdb_status_empty),
                tint = if (tmdbConfigured) DialbirdLiveGreen else DialbirdTextMuted,
            )
        }
        Text(
            text = stringResource(Res.string.settings_tmdb_subtitle),
            color = DialbirdTextMuted,
            fontSize = 12.sp,
        )
        val saveTmdbFocus = remember { FocusRequester() }
        ClubhouseTextField(
            value = tokenDraft,
            onValueChange = { tokenDraft = it },
            label = { Text(stringResource(Res.string.settings_tmdb_token_label)) },
            singleLine = true,
            forceLtr = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .focusProperties { if (tokenDraft.trim().isNotEmpty()) down = saveTmdbFocus }
                .then(if (searchTmdbFocus != null) Modifier.focusRequester(searchTmdbFocus) else Modifier),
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
                focusRequester = saveTmdbFocus,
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
internal fun HiddenChannelsSettingsCard(
    hiddenChannels: List<ChannelEntity>,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onRestoreChannel: (ChannelEntity) -> Unit,
    onOpenManageAll: () -> Unit,
    firstRestoreFocusRequester: FocusRequester? = null,
) {
    val previewHidden = remember(hiddenChannels) { hiddenChannels.take(8) }
    SettingsCard(
        title = stringResource(Res.string.settings_hidden_channels_title, hiddenChannels.size),
        subtitle = stringResource(Res.string.settings_hidden_channels_subtitle),
        modifier = cardModifier,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            previewHidden.forEachIndexed { idx, ch ->
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_restore_channel, ch.title),
                    accentTint = DialbirdLiveGreen,
                    focusRequester = if (idx == 0) firstRestoreFocusRequester else null,
                ) {
                    onRestoreChannel(ch)
                }
            }
            if (hiddenChannels.size > 8) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_hidden_manage_all, hiddenChannels.size),
                    selected = true,
                    accentTint = DialbirdGold,
                    focusRequester = focusRestore.rememberRequester("hidden_manage"),
                ) {
                    onMarkFocus("hidden_manage", SettingsCardId.HIDDEN_CHANNELS)
                    onOpenManageAll()
                }
            }
        }
    }
}

@Composable
internal fun AllHiddenChannelsDialog(
    hiddenChannels: List<ChannelEntity>,
    onRestoreChannel: (ChannelEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val closeHiddenFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_hidden_channels_title, hiddenChannels.size),
        onDismissRequest = onDismiss,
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
                    onRestoreChannel(ch)
                }
            }
        }
    }
}
