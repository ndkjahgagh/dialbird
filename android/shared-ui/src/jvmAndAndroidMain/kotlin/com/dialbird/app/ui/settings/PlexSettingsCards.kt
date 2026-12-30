package com.dialbird.app.ui.settings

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
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import com.dialbird.app.ui.theme.dialbirdSliderColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.dialbird.app.i18n.LocaleFormatters
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.requestFocusSafely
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
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.vod.PlexHomePinDialog
import com.dialbird.app.ui.vod.PlexQuickSignInCard
import com.dialbird.app.ui.vod.plexPlaybackModeLabelRes
import com.dialbird.app.ui.vod.plexRouteTierLabelRes
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
            onCheckedChange = { checked -> viewModel.settings.setEnabledAppModules(mods.copy(plex = checked)) },
            modifier = Modifier.settingTargetAnchor(SettingTarget.PlexModule),
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.JellyfinModule],
            title = stringResource(Res.string.jellyfin_label),
            subtitle = stringResource(Res.string.onboarding_modules_jellyfin_subtitle),
            checked = mods.jellyfin,
            onCheckedChange = { checked -> viewModel.settings.setEnabledAppModules(mods.copy(jellyfin = checked)) },
            modifier = Modifier.settingTargetAnchor(SettingTarget.JellyfinModule),
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.LiveModule],
            title = stringResource(Res.string.onboarding_modules_iptv_live_title),
            subtitle = stringResource(Res.string.onboarding_modules_iptv_live_subtitle),
            checked = mods.iptvLive,
            onCheckedChange = { checked -> viewModel.settings.setEnabledAppModules(mods.copy(iptvLive = checked)) },
            modifier = Modifier.settingTargetAnchor(SettingTarget.LiveModule),
        )
        SettingToggleRow(
            title = stringResource(Res.string.onboarding_modules_sports_title),
            subtitle = stringResource(Res.string.onboarding_modules_sports_subtitle),
            checked = mods.sportsHub,
            enabled = mods.iptvLive,
            onCheckedChange = { checked -> viewModel.settings.setEnabledAppModules(mods.copy(sportsHub = checked)) },
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.DvrModule],
            title = stringResource(Res.string.onboarding_modules_dvr_title),
            subtitle = stringResource(Res.string.onboarding_modules_dvr_subtitle),
            checked = mods.dvrRecordings,
            enabled = mods.iptvLive,
            onCheckedChange = { checked -> viewModel.settings.setEnabledAppModules(mods.copy(dvrRecordings = checked)) },
            modifier = Modifier.settingTargetAnchor(SettingTarget.DvrModule),
        )
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.VodModule],
            title = stringResource(Res.string.onboarding_modules_iptv_vod_title),
            subtitle = stringResource(Res.string.onboarding_modules_iptv_vod_subtitle),
            checked = mods.iptvVod,
            onCheckedChange = { checked -> viewModel.settings.setEnabledAppModules(mods.copy(iptvVod = checked)) },
            modifier = Modifier.settingTargetAnchor(SettingTarget.VodModule),
        )
        SettingToggleRow(
            title = stringResource(Res.string.onboarding_modules_local_media_title),
            subtitle = stringResource(Res.string.onboarding_modules_local_media_subtitle),
            checked = mods.localMedia,
            onCheckedChange = { checked -> viewModel.settings.setEnabledAppModules(mods.copy(localMedia = checked)) },
        )
        SettingToggleRow(
            title = stringResource(Res.string.settings_modules_pin_plex_title),
            subtitle = stringResource(Res.string.settings_modules_pin_plex_subtitle),
            checked = mods.pinPlexRail,
            enabled = mods.plex,
            onCheckedChange = { checked -> viewModel.settings.setEnabledAppModules(mods.copy(pinPlexRail = checked)) },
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
    focusRestore: TvFocusRestoreScope? = null,
    onOpenSignInModal: () -> Unit,
    onOpenHomeUserSwitcher: () -> Unit,
    onConfirmDisconnect: () -> Unit,
) {
    val plex = state.plex
    val scope = rememberCoroutineScope()
    val isAndroidPlatform = PlatformSystemInfo.sdkInt > 0

    // Key SMB drafts on plex.isConfigured (never sessionRevision) so adding a path mapping never wipes unsaved edits.
    var smbDirty by remember(plex.isConfigured) { mutableStateOf(false) }
    var allowSmb by remember(plex.isConfigured) { mutableStateOf(plex.allowSmbDirectPath) }
    var smbHost by remember(plex.isConfigured) { mutableStateOf(plex.smbHostOverride) }
    var smbUser by remember(plex.isConfigured) { mutableStateOf(plex.smbUsername) }
    var smbPass by remember(plex.isConfigured) { mutableStateOf("") }
    var smbDomain by remember(plex.isConfigured) { mutableStateOf(plex.smbDomain) }
    var smbFallback by remember(plex.isConfigured) { mutableStateOf(plex.smbAllowUnencryptedSmb2Fallback) }
    var smbError by remember(plex.isConfigured) { mutableStateOf<String?>(null) }
    var savingSmb by remember(plex.isConfigured) { mutableStateOf(false) }
    var mappingError by remember(plex.isConfigured) { mutableStateOf<String?>(null) }

    LaunchedEffect(
        plex.allowSmbDirectPath,
        plex.smbHostOverride,
        plex.smbUsername,
        plex.smbDomain,
        plex.smbAllowUnencryptedSmb2Fallback,
    ) {
        if (!smbDirty) {
            allowSmb = plex.allowSmbDirectPath
            smbHost = plex.smbHostOverride
            smbUser = plex.smbUsername
            smbDomain = plex.smbDomain
            smbFallback = plex.smbAllowUnencryptedSmb2Fallback
        }
    }

    var newPrefix by rememberSaveable { mutableStateOf("") }
    var newShare by rememberSaveable { mutableStateOf("") }
    var newSubdir by rememberSaveable { mutableStateOf("") }

    val errNonLan = stringResource(Res.string.settings_dvr_smb_err_non_lan)
    val errInvalidShare = stringResource(Res.string.settings_dvr_smb_err_invalid_share)
    val errInvalidSubdir = stringResource(Res.string.settings_dvr_smb_err_invalid_subdir)

    SettingsCard(
        title = stringResource(if (state.enabledModules.plex) Res.string.settings_plex_av_title else Res.string.settings_cat_av),
        subtitle = stringResource(if (state.enabledModules.plex) Res.string.settings_plex_av_subtitle else Res.string.settings_av_only_subtitle),
        modifier = cardModifier,
    ) {
        // AND-09: Hide Plex account/server/transcode settings when the Plex module is disabled,
        // while keeping shared High-Quality A/V controls below accessible.
        if (state.enabledModules.plex) {
        // Plex Connection & Home User Status
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.PlexSignIn],
            modifier = Modifier.settingTargetAnchor(SettingTarget.PlexSignIn),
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
                    onClick = { viewModel.plex.raceEndpoints(forceRefresh = true) },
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
                .settingTargetAnchor(SettingTarget.PlexSmb)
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
                focusRequester = LocalSettingRequesters.current[SettingTarget.PlexSmb],
                title = stringResource(Res.string.settings_plex_smb_allow_direct_title),
                subtitle = stringResource(Res.string.settings_plex_smb_subtitle),
                checked = allowSmb,
                enabled = !savingSmb,
                onCheckedChange = { next ->
                    allowSmb = next
                    smbDirty = next
                    smbError = null
                    if (!next) {
                        viewModel.plex.updateSmbCredentials(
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
                    onValueChange = {
                        smbHost = it
                        smbDirty = true
                        smbError = null
                    },
                    enabled = !savingSmb,
                    label = { Text(stringResource(Res.string.settings_plex_smb_host_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = smbUser,
                    onValueChange = {
                        smbUser = it
                        smbDirty = true
                        smbError = null
                    },
                    enabled = !savingSmb,
                    label = { Text(stringResource(Res.string.settings_plex_smb_username_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = smbPass,
                    onValueChange = {
                        smbPass = it
                        smbDirty = true
                        smbError = null
                    },
                    enabled = !savingSmb,
                    label = { Text(stringResource(Res.string.settings_plex_smb_password_label), fontSize = 12.sp) },
                    supportingText = if (plex.hasSmbPassword && smbPass.isEmpty()) {
                        {
                            if (smbTargetChanged) {
                                Text(
                                    stringResource(Res.string.settings_smb_password_reenter_warning),
                                    color = DialbirdRose,
                                    fontSize = 12.sp,
                                )
                            } else {
                                Text(stringResource(Res.string.settings_smb_password_saved_hint), fontSize = 12.sp)
                            }
                        }
                    } else null,
                    singleLine = true,
                    forceLtr = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = smbDomain,
                    onValueChange = {
                        smbDomain = it
                        smbDirty = true
                        smbError = null
                    },
                    enabled = !savingSmb,
                    label = { Text(stringResource(Res.string.settings_plex_smb_domain_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                SettingToggleRow(
                    title = stringResource(Res.string.settings_plex_smb_fallback_title),
                    subtitle = stringResource(Res.string.settings_dvr_smb_legacy_subtitle),
                    checked = smbFallback,
                    enabled = !savingSmb,
                    onCheckedChange = {
                        smbFallback = it
                        smbDirty = true
                        smbError = null
                    },
                )
                smbError?.let { err ->
                    Text(
                        text = err,
                        color = DialbirdRose,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_plex_smb_save_btn),
                    selected = true,
                    accentTint = DialbirdLiveGreen,
                    enabled = !savingSmb && smbHost.trim().isNotEmpty() && smbUser.trim().isNotEmpty(),
                    onClick = {
                        if (savingSmb) return@DialbirdActionPill
                        val cleanHost = smbHost.trim()
                        val cleanUser = smbUser.trim()
                        val cleanDomain = smbDomain.trim()
                        val passSnapshot = smbPass
                        val keepPassword = passSnapshot.isEmpty() && !smbTargetChanged
                        val fallbackSnapshot = smbFallback
                        val allowSnapshot = allowSmb
                        savingSmb = true
                        smbError = null
                        scope.launch {
                            try {
                                val hostAllowed = withContext(Dispatchers.IO) {
                                    SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)
                                }
                                if (!hostAllowed) {
                                    smbError = errNonLan
                                    return@launch
                                }
                                viewModel.plex.updateSmbCredentials(
                                    allowSmbDirectPath = allowSnapshot,
                                    smbHostOverride = cleanHost,
                                    smbUsername = cleanUser,
                                    smbPassword = passSnapshot,
                                    keepExistingPassword = keepPassword,
                                    smbDomain = cleanDomain,
                                    smbAllowUnencryptedSmb2Fallback = fallbackSnapshot,
                                )
                                smbPass = ""
                                smbDirty = false
                            } finally {
                                savingSmb = false
                            }
                        }
                    },
                )

                Text(
                    text = stringResource(Res.string.settings_plex_smb_mappings_title, plex.smbMappings.size),
                    color = DialbirdWhite,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() },
                )
                val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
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
                            text = LocaleFormatters.isolateLtr("${mapping.serverPathPrefix} → $target", rtl),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        val deleteLabel = stringResource(Res.string.common_delete)
                        DialbirdActionPill(
                            label = deleteLabel,
                            contentDescription = "$deleteLabel · ${LocaleFormatters.isolateLtr(mapping.serverPathPrefix, rtl)}",
                            accentTint = DialbirdRose,
                            onClick = {
                                viewModel.plex.removeSmbMapping(mapping.id.ifBlank { mapping.serverPathPrefix })
                            },
                        )
                    }
                }
                ClubhouseTextField(
                    value = newPrefix,
                    onValueChange = {
                        newPrefix = it
                        mappingError = null
                    },
                    label = { Text(stringResource(Res.string.settings_plex_smb_prefix_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = newShare,
                    onValueChange = {
                        newShare = it
                        mappingError = null
                    },
                    label = { Text(stringResource(Res.string.settings_plex_smb_share_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = newSubdir,
                    onValueChange = {
                        newSubdir = it
                        mappingError = null
                    },
                    label = { Text(stringResource(Res.string.settings_plex_smb_subdir_label), fontSize = 12.sp) },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                mappingError?.let { err ->
                    Text(
                        text = err,
                        color = DialbirdRose,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_plex_smb_add_mapping_btn),
                    accentTint = DialbirdGold,
                    enabled = newPrefix.isNotBlank() && newShare.isNotBlank(),
                    onClick = {
                        val sanitizedShare = SmbRecordingStorage.sanitizeShareName(newShare.trim())
                        if (sanitizedShare == null) {
                            mappingError = errInvalidShare
                            return@DialbirdActionPill
                        }
                        val sanitizedSubdir = SmbRecordingStorage.sanitizeSubdir(newSubdir.trim())
                        if (sanitizedSubdir == null) {
                            mappingError = errInvalidSubdir
                            return@DialbirdActionPill
                        }
                        mappingError = null
                        viewModel.plex.upsertSmbMapping(
                            PlexSmbPathMapping(
                                serverPathPrefix = newPrefix.trim(),
                                smbShare = sanitizedShare,
                                smbSubdir = sanitizedSubdir,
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
            modifier = Modifier.settingTargetAnchor(SettingTarget.Mode),
            title = stringResource(Res.string.settings_plex_play_mode_title),
        ) {
            PlexPlaybackMode.entries.forEach { mode ->
                DialbirdActionPill(
                    label = stringResource(plexPlaybackModeLabelRes(mode)),
                    selected = plex.preferredPlaybackMode == mode,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.plex.setPreferredPlaybackMode(mode) },
                )
            }
        }

        // Remote Bitrate Cap
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Cap],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Cap),
            title = stringResource(Res.string.settings_plex_remote_cap_title),
        ) {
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
                    onClick = { viewModel.plex.setRemoteMaxBitrateKbps(kbps) },
                )
            }
        }

        // Hardware Transcode Cap
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Qsv],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Qsv),
            title = stringResource(Res.string.settings_plex_qsv_cap_title),
        ) {
            PLEX_QSV_CAP_KBPS.forEach { kbps ->
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_plex_bitrate_mbps, kbps / 1_000),
                    selected = plex.transcodeMaxBitrateKbps == kbps,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.plex.setTranscodeMaxBitrateKbps(kbps) },
                )
            }
        }
        } // end if (state.enabledModules.plex)

        // Android-HAL-only Dolby Vision Profile 7 & Forced TrueHD controls (hidden on Desktop libmpv).
        if (isAndroidPlatform) {
            OptionChipGroup(
                focusRequester = LocalSettingRequesters.current[SettingTarget.DolbyVision],
                modifier = Modifier.settingTargetAnchor(SettingTarget.DolbyVision),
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
                        label = stringResource(labelRes) + if (mode == DoviProfile7Mode.CONVERT_TO_8_1) " (Media3)" else "",
                        selected = state.doviProfile7Mode == mode,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = { viewModel.settings.setDoviProfile7Mode(mode) },
                    )
                }
            }
        }

        // eARC Audio Passthrough Codec Toggles (multi-select checkboxes)
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Passthrough],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Passthrough),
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
                    role = Role.Checkbox,
                    onClick = {
                        val next = state.plexAudioPassthroughCodecs.toMutableSet().apply {
                            if (active) remove(codec) else add(codec)
                        }
                        viewModel.settings.setPlexAudioPassthroughCodecs(next)
                    },
                )
            }
        }

        if (isAndroidPlatform) {
            SettingToggleRow(
                focusRequester = LocalSettingRequesters.current[SettingTarget.TrueHd],
                modifier = Modifier.settingTargetAnchor(SettingTarget.TrueHd),
                title = stringResource(Res.string.settings_av_force_truehd_title),
                subtitle = stringResource(Res.string.settings_av_force_truehd_subtitle),
                checked = state.forceTrueHdPassthrough,
                onCheckedChange = viewModel.settings::setForceTrueHdPassthrough,
            )
        }

        // PGS HDR Brightness Slider + Presets (display live sliderPct during drag)
        var sliderPct by remember(state.pgsHdrBrightnessPercent) {
            mutableStateOf(state.pgsHdrBrightnessPercent.toFloat())
        }
        val displayedPgsPct = if (!state.isTvDevice) sliderPct.roundToInt() else state.pgsHdrBrightnessPercent
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(DialbirdDrawerBlack)
                .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val brightnessLabel = stringResource(Res.string.settings_av_pgs_brightness_title, displayedPgsPct)
            Text(
                text = brightnessLabel,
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
                val percentage = stringResource(Res.string.settings_unit_percent_fmt, displayedPgsPct.toString())
                Slider(
                    modifier = Modifier.semantics {
                        contentDescription = brightnessLabel
                        stateDescription = percentage
                    },
                    value = sliderPct,
                    onValueChange = { sliderPct = it },
                    onValueChangeFinished = { viewModel.settings.setPgsHdrBrightnessPercent(sliderPct.roundToInt()) },
                    valueRange = 30f..100f,
                    steps = 13,
                    colors = dialbirdSliderColors(),
                )
            }
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PGS_BRIGHTNESS_PRESETS.forEach { pct ->
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_unit_percent_fmt, pct.toString()),
                        selected = displayedPgsPct == pct,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = {
                            sliderPct = pct.toFloat()
                            viewModel.settings.setPgsHdrBrightnessPercent(pct)
                        },
                    )
                }
            }
        }

        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Ass],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Ass),
            title = stringResource(Res.string.settings_av_libass_title),
            subtitle = stringResource(Res.string.settings_av_libass_subtitle),
            checked = state.useLibassForAss,
            onCheckedChange = viewModel.settings::setUseLibassForAss,
        )

        if (state.enabledModules.plex) {
            // Preferred Plex Subtitle Policy
            OptionChipGroup(
                focusRequester = LocalSettingRequesters.current[SettingTarget.Captions],
                modifier = Modifier.settingTargetAnchor(SettingTarget.Captions),
                title = stringResource(Res.string.settings_av_subtitle_policy_title),
            ) {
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
                        onClick = { viewModel.settings.setPlexSubtitlePolicy(policy) },
                    )
                }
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
    val primaryFocus = remember { FocusRequester() }
    val initialRevision = remember { state.plex.sessionRevision }

    // Auto-dismiss as soon as PIN authentication finishes and updates sessionRevision.
    LaunchedEffect(state.plex.sessionRevision, state.plex.isConfigured) {
        if (state.plex.sessionRevision > initialRevision && state.plex.isConfigured) {
            onDismiss()
        }
    }

    val qrMatrixProvider = remember(viewModel) {
        { url: String -> viewModel.generateQrMatrix(url, 220) }
    }

    AdaptiveDialogScaffold(
        secure = true,
        title = stringResource(Res.string.settings_plex_sign_in_btn),
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = primaryFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            PlexQuickSignInCard(
                plex = state.plex,
                qrMatrixProvider = qrMatrixProvider,
                onStartPinAuth = viewModel.plex::startPinAuth,
                onCancelPinAuth = viewModel.plex::cancelAuth,
                onConfigureManualServer = { url, token, name, machineId ->
                    scope.launch {
                        val ok = viewModel.plex.configureServerManually(url, token, name, machineId)
                        if (ok) onDismiss()
                    }
                },
                primaryFocusRequester = primaryFocus,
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
    homeSessionLocked: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val isTv = LocalIsTvDevice.current
    val firstUserFocus = remember { FocusRequester() }
    val focusRestore = rememberTvFocusRestoreScope()
    var busy by remember { mutableStateOf(false) }
    var wasBusy by remember { mutableStateOf(false) }
    var pendingPinUser by remember { mutableStateOf<PlexHomeUser?>(null) }

    // Reconcile pendingPinUser if users changes while the PIN overlay is open.
    LaunchedEffect(users) {
        val pending = pendingPinUser ?: return@LaunchedEffect
        if (users.none { it.uuid.equals(pending.uuid, ignoreCase = true) }) {
            pendingPinUser = null
        }
    }

    LaunchedEffect(busy, isTv) {
        if (wasBusy && !busy && isTv && pendingPinUser == null) {
            withFrameNanos { }
            val target = focusRestore.restoreTarget()
            if (target?.requestFocusSafely() != true) {
                firstUserFocus.requestFocusSafely()
            }
        }
        wasBusy = busy
    }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = pendingPinUser != null,
        restoreTargetProvider = { focusRestore.restoreTarget() },
        fallbackTarget = firstUserFocus,
        enabled = isTv,
    )

    AdaptiveDialogScaffold(
        secure = true,
        title = stringResource(Res.string.settings_plex_switch_user_btn),
        onDismissRequest = onDismiss,
        maxWidth = 420.dp,
        dismissEnabled = !busy,
        initialFocusRequester = firstUserFocus.takeIf { users.isNotEmpty() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            users.forEachIndexed { index, user ->
                val isActive = activeUserUuid.isNotBlank() && user.uuid.equals(activeUserUuid, ignoreCase = true)
                val label = if (user.protected) {
                    stringResource(Res.string.plex_profile_pin_protected_label, user.title)
                } else {
                    user.title
                }
                val userKey = "plex_home_${user.uuid}"
                val pillFocus = if (index == 0) {
                    firstUserFocus
                } else {
                    focusRestore.rememberRequester(userKey)
                }
                DialbirdActionPill(
                    label = label,
                    focusRequester = pillFocus,
                    enabled = !busy,
                    selected = isActive && !homeSessionLocked,
                    accentTint = DialbirdLiveGreen,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        if (isActive && !homeSessionLocked) {
                            onDismiss()
                            return@DialbirdActionPill
                        }
                        if (user.protected) {
                            if (index == 0) focusRestore.record(firstUserFocus) else focusRestore.mark(userKey)
                            pendingPinUser = user
                        } else {
                            if (index == 0) focusRestore.record(firstUserFocus) else focusRestore.mark(userKey)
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
