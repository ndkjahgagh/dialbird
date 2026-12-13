package com.dialbird.app.ui.settings

import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.plex.PlexHomeUser
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformDialogWindowEffect
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.vod.PlexHomePinDialog
import com.dialbird.app.ui.vod.PlexQuickSignInCard
import com.dialbird.app.ui.vod.plexPlaybackModeLabelRes
import com.dialbird.app.ui.vod.plexRouteTierLabelRes
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

private val PLEX_REMOTE_CAP_KBPS = listOf(0, 40_000, 20_000, 12_000, 8_000, 4_000)
private val PLEX_QSV_CAP_KBPS = listOf(20_000, 12_000, 8_000, 4_000)
private val PGS_BRIGHTNESS_PRESETS = listOf(30, 50, 70, 85, 100)

@Composable
internal fun EnabledModulesSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    cardModifier: Modifier = Modifier,
) {
    val mods = state.enabledModules
    SettingsCard(
        title = stringResource(Res.string.settings_modules_title),
        subtitle = stringResource(Res.string.settings_modules_subtitle),
        modifier = cardModifier,
    ) {
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.PlexModule],
            title = stringResource(Res.string.onboarding_modules_plex_title),
            subtitle = stringResource(Res.string.onboarding_modules_plex_subtitle),
            checked = mods.plex,
            onCheckedChange = { checked -> viewModel.setEnabledAppModules(mods.copy(plex = checked)) },
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.JellyfinModule],
            title = stringResource(Res.string.onboarding_modules_jellyfin_title),
            subtitle = stringResource(Res.string.onboarding_modules_jellyfin_subtitle),
            checked = mods.jellyfin,
            onCheckedChange = { checked -> viewModel.setEnabledAppModules(mods.copy(jellyfin = checked)) },
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.LiveModule],
            title = stringResource(Res.string.onboarding_modules_iptv_live_title),
            subtitle = stringResource(Res.string.onboarding_modules_iptv_live_subtitle),
            checked = mods.iptvLive,
            onCheckedChange = { checked -> viewModel.setEnabledAppModules(mods.copy(iptvLive = checked)) },
        )
        SettingToggleRow(
            title = stringResource(Res.string.onboarding_modules_sports_title),
            subtitle = stringResource(Res.string.onboarding_modules_sports_subtitle),
            checked = mods.sportsHub,
            enabled = mods.iptvLive,
            onCheckedChange = { checked -> viewModel.setEnabledAppModules(mods.copy(sportsHub = checked)) },
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.DvrModule],
            title = stringResource(Res.string.onboarding_modules_dvr_title),
            subtitle = stringResource(Res.string.onboarding_modules_dvr_subtitle),
            checked = mods.dvrRecordings,
            enabled = mods.iptvLive,
            onCheckedChange = { checked -> viewModel.setEnabledAppModules(mods.copy(dvrRecordings = checked)) },
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.VodModule],
            title = stringResource(Res.string.onboarding_modules_iptv_vod_title),
            subtitle = stringResource(Res.string.onboarding_modules_iptv_vod_subtitle),
            checked = mods.iptvVod,
            onCheckedChange = { checked -> viewModel.setEnabledAppModules(mods.copy(iptvVod = checked)) },
        )
        SettingToggleRow(
            title = stringResource(Res.string.settings_modules_pin_plex_title),
            subtitle = stringResource(Res.string.settings_modules_pin_plex_subtitle),
            checked = mods.pinPlexRail,
            enabled = mods.plex,
            onCheckedChange = { checked -> viewModel.setEnabledAppModules(mods.copy(pinPlexRail = checked)) },
        )
    }
}

internal fun switchablePlexHomeUsersForSettings(state: MainUiState): List<PlexHomeUser> =
    state.plex.homeUsers.filter { user -> state.allowsPlexHomeSwitchTo(user.uuid) }

internal fun shouldShowPlexHomeSwitchAction(state: MainUiState): Boolean {
    val plex = state.plex
    if (!plex.isConfigured) return false
    val permitted = switchablePlexHomeUsersForSettings(state)
    if (permitted.isEmpty()) return false
    if (plex.homeSessionLocked) return true
    if (plex.homeUsers.size <= 1) return false
    val activeUuid = plex.activeHomeUserUuid.trim()
    return permitted.size > 1 || permitted.any { !it.uuid.trim().equals(activeUuid, ignoreCase = true) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlexAvSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    cardModifier: Modifier = Modifier,
    focusRestore: com.dialbird.app.ui.TvFocusRestoreScope? = null,
    onOpenSignInModal: () -> Unit,
    onOpenHomeUserSwitcher: () -> Unit,
    onConfirmDisconnect: () -> Unit,
) {
    val plex = state.plex
    var allowSmb by remember(plex.sessionRevision, plex.allowSmbDirectPath) { mutableStateOf(plex.allowSmbDirectPath) }
    var smbHost by remember(plex.sessionRevision, plex.smbHostOverride) { mutableStateOf(plex.smbHostOverride) }
    var smbUser by remember(plex.sessionRevision, plex.smbUsername) { mutableStateOf(plex.smbUsername) }
    var smbPass by remember(plex.sessionRevision, plex.smbHostOverride, plex.smbUsername, plex.smbDomain) { mutableStateOf("") }
    var smbDomain by remember(plex.sessionRevision, plex.smbDomain) { mutableStateOf(plex.smbDomain) }
    var smbFallback by remember(plex.sessionRevision, plex.smbAllowUnencryptedSmb2Fallback) {
        mutableStateOf(plex.smbAllowUnencryptedSmb2Fallback)
    }
    var newPrefix by rememberSaveable { mutableStateOf("") }
    var newShare by rememberSaveable { mutableStateOf("") }
    var newSubdir by rememberSaveable { mutableStateOf("") }

    SettingsCard(
        title = stringResource(Res.string.settings_plex_av_title),
        subtitle = stringResource(Res.string.settings_plex_av_subtitle),
        modifier = cardModifier,
    ) {
        // Plex Connection & Home User Status
        OptionChipGroup(
            title = if (plex.isConfigured) {
                stringResource(
                    Res.string.settings_plex_status_connected,
                    plex.serverName.ifBlank { stringResource(Res.string.plex_label) },
                    if (plex.homeSessionLocked) stringResource(Res.string.plex_choose_profile)
                    else plex.activeHomeUserTitle.ifBlank { plex.username.ifBlank { "Plex" } },
                )
            } else {
                stringResource(Res.string.settings_plex_status_disconnected)
            },
            isRadioGroup = false,
        ) {
            plex.activeRouteTier?.let { tier ->
                DialbirdMetadataTag(
                    text = stringResource(
                        Res.string.plex_route_latency_badge,
                        stringResource(plexRouteTierLabelRes(tier)),
                        plex.activeRouteLatencyMs.toInt().coerceAtLeast(0),
                    ),
                    tint = if (tier == PlexRouteTier.LAN_SMB) DialbirdLiveGreen else DialbirdGold,
                )
            }
            DialbirdActionPill(
                label = stringResource(Res.string.settings_plex_sign_in_btn),
                selected = !plex.isConfigured,
                accentTint = DialbirdGold,
                focusRequester = focusRestore?.rememberRequester("plex_signin"),
                onClick = {
                    focusRestore?.mark("plex_signin")
                    onOpenSignInModal()
                },
            )
            if (plex.isConfigured) {
                val canShowHomeSwitch = remember(
                    plex.isConfigured,
                    plex.homeUsers,
                    plex.activeHomeUserUuid,
                    plex.homeSessionLocked,
                    state.activeProfile,
                    state.parent,
                    state.kidsSettingsUnlocked,
                ) {
                    shouldShowPlexHomeSwitchAction(state)
                }
                if (canShowHomeSwitch) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_plex_switch_user_btn),
                        focusRequester = focusRestore?.rememberRequester("plex_switch"),
                        onClick = {
                            focusRestore?.mark("plex_switch")
                            onOpenHomeUserSwitcher()
                        },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.plex_race_route_btn),
                    onClick = { viewModel.racePlexEndpoints(forceRefresh = true) },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_plex_disconnect_btn),
                    accentTint = DialbirdRose,
                    focusRequester = focusRestore?.rememberRequester("plex_disconnect"),
                    onClick = {
                        focusRestore?.mark("plex_disconnect")
                        onConfirmDisconnect()
                    },
                )
            }
        }

        // Optimal LAN SMB Direct-Path Editor
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(DialbirdDrawerBlack)
                .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(Res.string.settings_plex_smb_title),
                color = DialbirdWhite,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(Res.string.settings_plex_smb_subtitle),
                color = DialbirdTextMuted,
                fontSize = 12.sp,
            )
            val smbTargetChanged = !smbHost.trim().equals(plex.smbHostOverride.trim(), ignoreCase = true) ||
                smbUser.trim() != plex.smbUsername.trim() ||
                smbDomain.trim() != plex.smbDomain.trim() ||
                (!plex.smbAllowUnencryptedSmb2Fallback && smbFallback)
            SettingToggleRow(
                title = stringResource(Res.string.settings_plex_smb_allow_direct_title),
                subtitle = stringResource(Res.string.settings_plex_smb_subtitle),
                checked = allowSmb,
                onCheckedChange = { next ->
                    allowSmb = next
                    if (!next) {
                        viewModel.updatePlexSmbCredentials(
                            allowSmbDirectPath = false,
                            smbHostOverride = plex.smbHostOverride,
                            smbUsername = plex.smbUsername,
                            smbPassword = "",
                            keepExistingPassword = true,
                            smbDomain = plex.smbDomain,
                            smbAllowUnencryptedSmb2Fallback = plex.smbAllowUnencryptedSmb2Fallback,
                        )
                    }
                },
            )
            if (allowSmb) {
                ClubhouseTextField(
                    value = smbHost,
                    onValueChange = { smbHost = it },
                    label = { Text(stringResource(Res.string.settings_plex_smb_host_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = smbUser,
                    onValueChange = { smbUser = it },
                    label = { Text(stringResource(Res.string.settings_plex_smb_username_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = smbPass,
                    onValueChange = { smbPass = it },
                    label = { Text(stringResource(Res.string.settings_plex_smb_password_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = smbDomain,
                    onValueChange = { smbDomain = it },
                    label = { Text(stringResource(Res.string.settings_plex_smb_domain_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                SettingToggleRow(
                    title = stringResource(Res.string.settings_plex_smb_fallback_title),
                    subtitle = stringResource(Res.string.settings_dvr_smb_legacy_subtitle),
                    checked = smbFallback,
                    onCheckedChange = { smbFallback = it },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_plex_smb_save_btn),
                    selected = true,
                    accentTint = DialbirdLiveGreen,
                    enabled = smbHost.trim().isNotEmpty() && smbUser.trim().isNotEmpty(),
                    onClick = {
                        viewModel.updatePlexSmbCredentials(
                            allowSmbDirectPath = allowSmb,
                            smbHostOverride = smbHost.trim(),
                            smbUsername = smbUser.trim(),
                            smbPassword = smbPass,
                            keepExistingPassword = smbPass.isBlank() && !smbTargetChanged,
                            smbDomain = smbDomain.trim(),
                            smbAllowUnencryptedSmb2Fallback = smbFallback,
                        )
                        viewModel.racePlexEndpoints(forceRefresh = true)
                    },
                )

                Text(
                    text = stringResource(Res.string.settings_plex_smb_mappings_title, plex.smbMappings.size),
                    color = DialbirdWhite,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                plex.smbMappings.forEach { mapping ->
                    val target = listOfNotNull(
                        mapping.smbShare.takeIf { it.isNotBlank() },
                        mapping.smbSubdir.takeIf { it.isNotBlank() },
                    ).joinToString("/")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${mapping.serverPathPrefix} → $target",
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_delete),
                            accentTint = DialbirdRose,
                            onClick = {
                                viewModel.removePlexSmbMapping(mapping.id.ifBlank { mapping.serverPathPrefix })
                            },
                        )
                    }
                }
                ClubhouseTextField(
                    value = newPrefix,
                    onValueChange = { newPrefix = it },
                    label = { Text(stringResource(Res.string.settings_plex_smb_prefix_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = newShare,
                    onValueChange = { newShare = it },
                    label = { Text(stringResource(Res.string.settings_plex_smb_share_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = newSubdir,
                    onValueChange = { newSubdir = it },
                    label = { Text(stringResource(Res.string.settings_plex_smb_subdir_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_plex_smb_add_mapping_btn),
                    accentTint = DialbirdGold,
                    enabled = newPrefix.isNotBlank() && newShare.isNotBlank(),
                    onClick = {
                        viewModel.upsertPlexSmbMapping(
                            PlexSmbPathMapping(
                                serverPathPrefix = newPrefix.trim(),
                                smbShare = newShare.trim(),
                                smbSubdir = newSubdir.trim(),
                            ),
                        )
                        newPrefix = ""
                        newShare = ""
                        newSubdir = ""
                    },
                )
            }
        }

        // Play Mode Default
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Mode],
            title = stringResource(Res.string.settings_plex_play_mode_title)) {
            PlexPlaybackMode.entries.forEach { mode ->
                DialbirdActionPill(
                    label = stringResource(plexPlaybackModeLabelRes(mode)),
                    selected = plex.preferredPlaybackMode == mode,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.setPlexPreferredPlaybackMode(mode) },
                )
            }
        }

        // Remote Bitrate Cap
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Cap],
            title = stringResource(Res.string.settings_plex_remote_cap_title)) {
            PLEX_REMOTE_CAP_KBPS.forEach { kbps ->
                DialbirdActionPill(
                    label = if (kbps <= 0) {
                        stringResource(Res.string.settings_plex_bitrate_original)
                    } else {
                        stringResource(Res.string.settings_plex_bitrate_mbps, kbps / 1_000)
                    },
                    selected = plex.remoteMaxBitrateKbps == kbps,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.setPlexRemoteMaxBitrateKbps(kbps) },
                )
            }
        }

        // QSV Transcode Cap
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Qsv],
            title = stringResource(Res.string.settings_plex_qsv_cap_title)) {
            PLEX_QSV_CAP_KBPS.forEach { kbps ->
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_plex_bitrate_mbps, kbps / 1_000),
                    selected = plex.transcodeMaxBitrateKbps == kbps,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.setPlexTranscodeMaxBitrateKbps(kbps) },
                )
            }
        }

        // Dolby Vision Profile 7 Mode
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.DolbyVision],
            title = stringResource(Res.string.settings_av_dovi_title),
            subtitle = stringResource(Res.string.settings_av_dovi_subtitle),
        ) {
            DoviProfile7Mode.entries.forEach { mode ->
                val labelRes = when (mode) {
                    DoviProfile7Mode.CONVERT_TO_8_1 -> Res.string.settings_av_dovi_convert_81
                    DoviProfile7Mode.PASS_RAW -> Res.string.settings_av_dovi_pass_raw
                    DoviProfile7Mode.FORCE_HDR10 -> Res.string.settings_av_dovi_force_hdr10
                }
                DialbirdActionPill(
                    label = stringResource(labelRes),
                    selected = state.doviProfile7Mode == mode,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.setDoviProfile7Mode(mode) },
                )
            }
        }

        // TCL eARC Audio Passthrough Codec Toggles
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Passthrough],
            title = stringResource(Res.string.settings_av_earc_codecs_title),
            subtitle = stringResource(Res.string.settings_av_earc_codecs_subtitle),
            isRadioGroup = false,
        ) {
            PlexAudioPassthroughCodec.entries.forEach { codec ->
                val active = codec in state.plexAudioPassthroughCodecs
                val label = when (codec) {
                    PlexAudioPassthroughCodec.EAC3_JOC -> "E-AC-3 JOC"
                    PlexAudioPassthroughCodec.DTS_HD -> "DTS-HD"
                    PlexAudioPassthroughCodec.TRUEHD -> "TrueHD"
                    else -> codec.name
                }
                DialbirdActionPill(
                    label = label,
                    selected = active,
                    accentTint = DialbirdLiveGreen,
                    selectable = true,
                    onClick = {
                        val next = state.plexAudioPassthroughCodecs.toMutableSet().apply {
                            if (active) remove(codec) else add(codec)
                        }
                        viewModel.setPlexAudioPassthroughCodecs(next)
                    },
                )
            }
        }

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.TrueHd],
            title = stringResource(Res.string.settings_av_force_truehd_title),
            subtitle = stringResource(Res.string.settings_av_force_truehd_subtitle),
            checked = state.forceTrueHdPassthrough,
            onCheckedChange = viewModel::setForceTrueHdPassthrough,
        )

        // PGS HDR Brightness Slider + Presets
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(DialbirdDrawerBlack)
                .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(Res.string.settings_av_pgs_brightness_title, state.pgsHdrBrightnessPercent),
                color = DialbirdWhite,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(Res.string.settings_av_pgs_brightness_subtitle),
                color = DialbirdTextMuted,
                fontSize = 12.sp,
            )
            if (!state.isTvDevice) {
                var sliderPct by remember(state.pgsHdrBrightnessPercent) {
                    mutableStateOf(state.pgsHdrBrightnessPercent.toFloat())
                }
                Slider(
                    value = sliderPct,
                    onValueChange = { sliderPct = it },
                    onValueChangeFinished = { viewModel.setPgsHdrBrightnessPercent(sliderPct.roundToInt()) },
                    valueRange = 30f..100f,
                    steps = 13,
                    colors = SliderDefaults.colors(
                        thumbColor = DialbirdGold,
                        activeTrackColor = DialbirdGold,
                    ),
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PGS_BRIGHTNESS_PRESETS.forEach { pct ->
                    DialbirdActionPill(
                        label = "$pct%",
                        selected = state.pgsHdrBrightnessPercent == pct,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = { viewModel.setPgsHdrBrightnessPercent(pct) },
                    )
                }
            }
        }

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Ass],
            title = stringResource(Res.string.settings_av_libass_title),
            subtitle = stringResource(Res.string.settings_av_libass_subtitle),
            checked = state.useLibassForAss,
            onCheckedChange = viewModel::setUseLibassForAss,
        )

        // Preferred Plex Subtitle Policy
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Captions],
            title = stringResource(Res.string.settings_av_subtitle_policy_title)) {
            PlexSubtitlePolicy.entries.forEach { policy ->
                val labelRes = when (policy) {
                    PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN -> Res.string.settings_av_subtitle_never_burn
                    PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED -> Res.string.settings_av_subtitle_allow_forced
                }
                DialbirdActionPill(
                    label = stringResource(labelRes),
                    selected = state.plexSubtitlePolicy == policy,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.setPlexSubtitlePolicy(policy) },
                )
            }
        }
    }
}

@Composable
internal fun PlexSignInSettingsDialog(
    state: MainUiState,
    viewModel: DialbirdStore,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_plex_sign_in_btn),
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
    ) {
        PlatformDialogWindowEffect(secure = true)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            PlexQuickSignInCard(
                plex = state.plex,
                qrMatrixProvider = { url -> viewModel.generateQrMatrix(url, 220) },
                onStartPinAuth = viewModel::startPlexPinAuth,
                onCancelPinAuth = viewModel::cancelPlexAuth,
                onConfigureManualServer = { url, token, name, machineId ->
                    scope.launch {
                        val ok = viewModel.configurePlexServerManually(url, token, name, machineId)
                        if (ok) onDismiss()
                    }
                },
            )
        }
    }
}

@Composable
internal fun PlexHomeUserSwitcherDialog(
    users: List<PlexHomeUser>,
    activeUserUuid: String,
    onSwitchUser: suspend (String, String?) -> Boolean,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val firstUserFocus = remember { FocusRequester() }
    var busy by remember { mutableStateOf(false) }
    var pendingPinUser by remember { mutableStateOf<PlexHomeUser?>(null) }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_plex_switch_user_btn),
        onDismissRequest = onDismiss,
        maxWidth = 420.dp,
        dismissEnabled = !busy,
        initialFocusRequester = firstUserFocus.takeIf { users.isNotEmpty() },
    ) {
        PlatformDialogWindowEffect(secure = true)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            users.forEachIndexed { index, user ->
                val isActive = activeUserUuid.isNotBlank() && user.uuid.equals(activeUserUuid, ignoreCase = true)
                val label = if (user.protected) "${user.title} 🔒" else user.title
                DialbirdActionPill(
                    label = label,
                    focusRequester = firstUserFocus.takeIf { index == 0 },
                    enabled = !busy,
                    selected = isActive,
                    accentTint = DialbirdLiveGreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (user.protected) {
                            pendingPinUser = user
                        } else {
                            busy = true
                            scope.launch {
                                try {
                                    if (onSwitchUser(user.uuid, null)) onDismiss()
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    },
                )
            }
        }
    }

    pendingPinUser?.let { target ->
        PlexHomePinDialog(
            user = target,
            onSubmitPin = { pin ->
                val ok = onSwitchUser(target.uuid, pin)
                if (ok) onDismiss()
                ok
            },
            onDismiss = { pendingPinUser = null },
        )
    }
}
