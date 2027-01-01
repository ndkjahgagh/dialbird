package com.dialbird.app.ui.settings.cards

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.data.config.CommercialSkipMode
import com.dialbird.app.data.config.CommercialSkipPolicy
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.ui.LocalRequestCompanionPairingReset
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.ProfileAvatarBadge
import com.dialbird.app.ui.TvFocusRestoreScope
import com.dialbird.app.ui.settings.BiometricParentalToggleRow
import com.dialbird.app.ui.settings.LocalSettingRequesters
import com.dialbird.app.ui.settings.OptionChipGroup
import com.dialbird.app.ui.settings.SettingTarget
import com.dialbird.app.ui.settings.SettingToggleRow
import com.dialbird.app.ui.settings.SettingsCard
import com.dialbird.app.ui.settings.SettingsCardId
import com.dialbird.app.ui.settings.SettingsInsetShape
import com.dialbird.app.ui.settings.settingTargetAnchor
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.CinemaTokens
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.SystemTimeZoneRevision
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.formatMinuteOfDay
import com.dialbird.app.ui.theme.resolveDisplayTimeZone
import com.dialbird.app.vm.ParentalIdleRelockPolicy
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

private val SETTINGS_COMMERCIAL_SKIP_MODES = listOf(
    CommercialSkipMode.OFF to Res.string.common_off,
    CommercialSkipMode.PROMPT to Res.string.settings_dvr_ad_skip_prompt,
    CommercialSkipMode.AUTO_SKIP to Res.string.settings_dvr_ad_skip_auto,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppearanceSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeLocale: Locale,
    cardModifier: Modifier = Modifier,
) {
    SettingsCard(
        title = stringResource(Res.string.settings_appearance_title),
        subtitle = stringResource(Res.string.settings_appearance_subtitle),
        modifier = cardModifier,
    ) {
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Language],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Language),
            title = stringResource(Res.string.common_language),
            subtitle = stringResource(Res.string.settings_language_subtitle),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.common_system_default),
                selected = state.appLanguageTag.isEmpty(),
                accentTint = DialbirdGold,
                selectable = true,
                onClick = { viewModel.settings.setAppLanguage(DialbirdLocales.SYSTEM_TAG) },
            )
            DialbirdLocales.SUPPORTED.forEach { loc ->
                DialbirdActionPill(
                    label = loc.endonym,
                    selected = state.appLanguageTag == loc.tag,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.settings.setAppLanguage(loc.tag) },
                )
            }
        }
        val palette = LocalDialbirdColors.current
        val isAutoMode = state.themeMode == AppThemeMode.SYSTEM || state.themeMode == AppThemeMode.SCHEDULED
        var showEqualTimeHint by remember(state.themeLightStartMin, state.themeDarkStartMin, state.themeMode) {
            mutableStateOf(false)
        }
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Theme],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Theme),
            title = stringResource(Res.string.settings_theme_mode),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.settings_theme_oled_light),
                selected = state.themeMode == AppThemeMode.LIGHT,
                accentTint = DialbirdGold,
                selectable = true,
                onClick = { viewModel.settings.setThemeMode(AppThemeMode.LIGHT) },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.settings_theme_oled_dark),
                selected = state.themeMode == AppThemeMode.DARK_OLED,
                accentTint = DialbirdGold,
                selectable = true,
                onClick = { viewModel.settings.setThemeMode(AppThemeMode.DARK_OLED) },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.common_auto),
                selected = isAutoMode,
                accentTint = DialbirdGold,
                selectable = true,
                onClick = {
                    if (!isAutoMode) viewModel.settings.setThemeMode(AppThemeMode.SYSTEM)
                },
            )
        }
        if (isAutoMode) {
            OptionChipGroup(
                title = stringResource(Res.string.common_auto),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.theme_follow_system),
                    selected = state.themeMode == AppThemeMode.SYSTEM,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.settings.setThemeMode(AppThemeMode.SYSTEM) },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.theme_scheduled),
                    selected = state.themeMode == AppThemeMode.SCHEDULED,
                    accentTint = DialbirdGold,
                    selectable = true,
                    onClick = { viewModel.settings.setThemeMode(AppThemeMode.SCHEDULED) },
                )
            }
        }
        if (state.themeMode == AppThemeMode.SCHEDULED) {
            val activeZone = remember(state.useDeviceLocalTimezone, state.manualTimezoneId, SystemTimeZoneRevision.current) {
                resolveDisplayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
            }
            val daylight = activeZone.inDaylightTime(java.util.Date())
            val zoneLabel = remember(activeZone, activeLocale, daylight) {
                activeZone.getDisplayName(daylight, TimeZone.SHORT, activeLocale).ifBlank { activeZone.id }
            }
            val normalizedLight = ((state.themeLightStartMin % 1440) + 1440) % 1440
            val normalizedDark = ((state.themeDarkStartMin % 1440) + 1440) % 1440
            val timesEqual = normalizedLight == normalizedDark
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ScheduleTimeRow(
                    label = "${stringResource(Res.string.settings_schedule_start_time)} · ${stringResource(Res.string.settings_theme_oled_light)}",
                    subtitle = "${stringResource(Res.string.settings_light_mode_subtitle)} · $zoneLabel",
                    minuteOfDay = normalizedLight,
                    otherMinuteOfDay = normalizedDark,
                    use24Hour = state.use24HourTime,
                    locale = activeLocale,
                    onChange = { next ->
                        showEqualTimeHint = false
                        viewModel.settings.setThemeLightStartMin(next)
                    },
                    onEqualRejected = { showEqualTimeHint = true },
                )
                ScheduleTimeRow(
                    label = "${stringResource(Res.string.settings_schedule_end_time)} · ${stringResource(Res.string.settings_theme_oled_dark)}",
                    subtitle = "${stringResource(Res.string.settings_oled_dark_subtitle)} · $zoneLabel",
                    minuteOfDay = normalizedDark,
                    otherMinuteOfDay = normalizedLight,
                    use24Hour = state.use24HourTime,
                    locale = activeLocale,
                    onChange = { next ->
                        showEqualTimeHint = false
                        viewModel.settings.setThemeDarkStartMin(next)
                    },
                    onEqualRejected = { showEqualTimeHint = true },
                )
                if (showEqualTimeHint || timesEqual) {
                    Text(
                        text = stringResource(Res.string.settings_schedule_equal_time_hint),
                        color = palette.textPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(SettingsInsetShape)
                            .background(palette.card)
                            .border(CinemaTokens.BorderWidthSemantic, palette.warning, SettingsInsetShape)
                            .semantics { liveRegion = LiveRegionMode.Polite }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleTimeRow(
    label: String,
    subtitle: String,
    minuteOfDay: Int,
    otherMinuteOfDay: Int,
    use24Hour: Boolean,
    locale: Locale,
    onChange: (Int) -> Unit,
    onEqualRejected: () -> Unit,
) {
    val palette = LocalDialbirdColors.current
    val formatted = remember(minuteOfDay, use24Hour, locale) {
        formatMinuteOfDay(minuteOfDay, use24Hour, locale)
    }
    fun step(deltaMin: Int) {
        val next = ((minuteOfDay + deltaMin) % 1440 + 1440) % 1440
        if (next == otherMinuteOfDay) onEqualRejected() else onChange(next)
    }
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(palette.drawer)
            .border(CinemaTokens.BorderWidthHairline, palette.cardDivider, SettingsInsetShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                color = palette.textPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = subtitle,
                color = palette.textMuted,
                fontSize = 12.sp,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.settings_step_minus_30m),
                contentDescription = stringResource(Res.string.settings_picker_decrease_a11y, label),
                onClick = { step(-30) },
            )
            Text(
                text = formatted,
                color = palette.textPrimary,
                style = TabularTextStyle,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            DialbirdActionPill(
                label = stringResource(Res.string.settings_step_plus_30m),
                contentDescription = stringResource(Res.string.settings_picker_increase_a11y, label),
                onClick = { step(30) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DvrSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    launchDvrFolderPicker: (((String?) -> Unit) -> Unit)?,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenSmbDvrModal: () -> Unit,
) {
    val isExternal = !state.dvrSafTreeUri.isNullOrBlank()
    SettingsCard(
        title = stringResource(Res.string.settings_dvr_title),
        subtitle = stringResource(Res.string.settings_dvr_subtitle) +
            if (com.dialbird.app.ui.LocalDialbirdPlatformUi.current.recordingRequiresAwakeHost) {
                " " + stringResource(Res.string.settings_dvr_awake_host)
            } else "",
        modifier = cardModifier,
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
                    viewModel.dvr.setDvrSafTreeUri(null)
                }
            }
        }
        LocalRequestCompanionPairingReset.current?.let { requestReset ->
            OptionChipGroup(
                title = stringResource(Res.string.settings_companion_reset_title),
                subtitle = stringResource(Res.string.settings_companion_reset_subtitle),
                isRadioGroup = false,
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_companion_reset_action),
                    enabled = state.enabledModules.effectiveDvr && !state.isMutationRestricted,
                    onClick = requestReset,
                )
            }
        }
        // Keep folder access and the category anchor for existing recordings.
        // The indexed recording options share the same effective DVR gate as search.
        if (!state.enabledModules.effectiveDvr) return@SettingsCard
        val smb = state.smbDvr
        val smbActive = smb.enabled && smb.host.isNotBlank() && smb.share.isNotBlank()
        val smbDisplayPath = remember(smb.host, smb.share, smb.subdir) {
            val cleanSub = smb.subdir.trim().trim('\\', '/')
            val unc = if (cleanSub.isNotEmpty()) "\\\\${smb.host}\\${smb.share}\\$cleanSub" else "\\\\${smb.host}\\${smb.share}"
            "\u2066$unc\u2069"
        }
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.SmbDvr],
            modifier = Modifier.settingTargetAnchor(SettingTarget.SmbDvr),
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
                onMarkFocus("smb_dvr", SettingsCardId.DVR)
                onOpenSmbDvrModal()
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
            modifier = Modifier.settingTargetAnchor(SettingTarget.AdSkip),
            title = stringResource(Res.string.settings_dvr_ad_skip_title),
            subtitle = stringResource(Res.string.settings_dvr_ad_skip_subtitle),
        ) {
            SETTINGS_COMMERCIAL_SKIP_MODES.forEach { (mode, lblRes) ->
                DialbirdActionPill(
                    label = stringResource(lblRes),
                    selected = state.commercialSkipMode == mode,
                    accentTint = DialbirdGold,
                    selectable = true,
                ) { viewModel.dvr.setCommercialSkipMode(mode) }
            }
        }
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.AdJump],
            modifier = Modifier.settingTargetAnchor(SettingTarget.AdJump),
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
                    viewModel.dvr.setCommercialJumpSeconds(sec)
                }
            }
        }
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.PrePad],
            modifier = Modifier.settingTargetAnchor(SettingTarget.PrePad),
            title = stringResource(Res.string.settings_dvr_pre_padding_title),
            subtitle = stringResource(Res.string.settings_dvr_pre_padding_sub),
        ) {
            DvrPaddingPolicy.preChoices(state.dvrPrePaddingMin).forEach { mins ->
                val lbl = stringResource(Res.string.common_minutes_short, mins)
                DialbirdActionPill(lbl, selected = state.dvrPrePaddingMin == mins, accentTint = DialbirdGold, selectable = true) {
                    viewModel.dvr.setDvrPadding(mins, state.dvrPostPaddingMin)
                }
            }
        }
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.PostPad],
            modifier = Modifier.settingTargetAnchor(SettingTarget.PostPad),
            title = stringResource(Res.string.settings_dvr_post_padding_title),
            subtitle = stringResource(Res.string.settings_dvr_post_padding_sub),
        ) {
            DvrPaddingPolicy.postChoices(state.dvrPostPaddingMin).forEach { mins ->
                val lbl = if (mins == 0) stringResource(Res.string.common_minutes_short, 0) else stringResource(Res.string.common_minutes_plus_short, mins)
                DialbirdActionPill(lbl, selected = state.dvrPostPaddingMin == mins, accentTint = DialbirdGold, selectable = true) {
                    viewModel.dvr.setDvrPadding(state.dvrPrePaddingMin, mins)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ParentalSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenRestrictions: () -> Unit,
    onConfirmDisablePin: () -> Unit,
    onOpenPinDialog: () -> Unit,
) {
    val searchPinFocus = LocalSettingRequesters.current[SettingTarget.ParentalPin]
    val hasDesktopRelockTarget = remember(state.parent.enabled, state.profiles) {
        state.parent.enabled || state.profiles.any { it.isKidsProfile }
    }
    SettingsCard(
        title = stringResource(Res.string.parental_card_title),
        subtitle = stringResource(if (state.parent.enabled) Res.string.parental_card_unlocked_sub else Res.string.parental_card_disabled_sub),
        modifier = cardModifier,
    ) {
        FlowRow(
            modifier = Modifier
                .then(if (searchPinFocus != null) Modifier.focusRequester(searchPinFocus).focusGroup() else Modifier)
                .settingTargetAnchor(SettingTarget.ParentalPin),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.parent.enabled) {
                DialbirdActionPill(
                    stringResource(Res.string.parental_restricted_content),
                    selected = true,
                    focusRequester = focusRestore.rememberRequester("parent_restrictions"),
                ) {
                    onMarkFocus("parent_restrictions", SettingsCardId.PARENTAL)
                    onOpenRestrictions()
                }
                DialbirdActionPill(stringResource(Res.string.parental_lock_now)) { viewModel.lockParentalControls() }
                DialbirdActionPill(
                    stringResource(Res.string.parental_turn_off_pin),
                    accentTint = DialbirdRose,
                    focusRequester = focusRestore.rememberRequester("parent_off"),
                ) {
                    onMarkFocus("parent_off", SettingsCardId.PARENTAL)
                    onConfirmDisablePin()
                }
            } else {
                DialbirdActionPill(
                    stringResource(Res.string.parental_set_pin),
                    focusRequester = focusRestore.rememberRequester("parent_set_pin"),
                ) {
                    onMarkFocus("parent_set_pin", SettingsCardId.PARENTAL)
                    onOpenPinDialog()
                }
            }
        }
        if (PlatformSystemInfo.sdkInt > 0) {
            BiometricParentalToggleRow(state = state, store = viewModel)
        } else if (hasDesktopRelockTarget) {
            // P2-15: Hide Desktop inactivity re-lock when no PIN or Kids profile exists.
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
                        viewModel.settings.setParentalIdleRelockMinutes(mins)
                    }
                }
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
    focusRestore: TvFocusRestoreScope? = null,
) {
    val searchProfilesFocus = LocalSettingRequesters.current[SettingTarget.HouseholdProfiles]
    SettingsCard(
        title = stringResource(Res.string.profiles_card_title),
        subtitle = stringResource(Res.string.profiles_card_subtitle),
        modifier = cardModifier,
    ) {
        FlowRow(
            modifier = Modifier
                .then(if (searchProfilesFocus != null) Modifier.focusRequester(searchProfilesFocus).focusGroup() else Modifier)
                .settingTargetAnchor(SettingTarget.HouseholdProfiles),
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
internal fun PersonalizationBackupSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenBackup: () -> Unit,
    onOpenTvCloneShare: () -> Unit,
    onOpenTvCloneImport: () -> Unit,
) {
    val enabledTeamsCount = remember(state.myTeamEntities) { state.myTeamEntities.count { it.enabled } }
    val searchBackupFocus = LocalSettingRequesters.current[SettingTarget.BackupRestore]
    val searchCloneFocus = LocalSettingRequesters.current[SettingTarget.TvClone]
    SettingsCard(
        title = stringResource(Res.string.settings_personalization_title),
        subtitle = stringResource(Res.string.settings_personalization_subtitle),
        modifier = cardModifier,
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
                DialbirdActionPill(stringResource(Res.string.settings_favorite_teams_count, enabledTeamsCount)) {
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
                modifier = Modifier
                    .then(if (searchBackupFocus != null) Modifier.focusRequester(searchBackupFocus) else Modifier)
                    .settingTargetAnchor(SettingTarget.BackupRestore),
            ) {
                onMarkFocus("backup", SettingsCardId.PERSONALIZATION_BACKUP)
                onOpenBackup()
            }
            DialbirdActionPill(
                stringResource(Res.string.tv_clone_share_btn),
                accentTint = DialbirdGold,
                focusRequester = focusRestore.rememberRequester("clone_share"),
                modifier = Modifier
                    .then(if (searchCloneFocus != null) Modifier.focusRequester(searchCloneFocus) else Modifier)
                    .settingTargetAnchor(SettingTarget.TvClone),
            ) {
                onMarkFocus("clone_share", SettingsCardId.PERSONALIZATION_BACKUP)
                onOpenTvCloneShare()
            }
            DialbirdActionPill(
                stringResource(Res.string.tv_clone_import_btn),
                focusRequester = focusRestore.rememberRequester("clone_import"),
            ) {
                onMarkFocus("clone_import", SettingsCardId.PERSONALIZATION_BACKUP)
                onOpenTvCloneImport()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HelpPrivacySettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    focusRestore: TvFocusRestoreScope,
    cardModifier: Modifier = Modifier,
    onMarkFocus: (key: String, card: SettingsCardId) -> Unit,
    onOpenFeedback: () -> Unit,
    onOpenPrivacy: () -> Unit,
    onOpenLicenses: () -> Unit,
) {
    val searchFeedbackFocus = LocalSettingRequesters.current[SettingTarget.Feedback]
    val searchPrivacyFocus = LocalSettingRequesters.current[SettingTarget.PrivacyPolicy]
    val searchLicensesFocus = LocalSettingRequesters.current[SettingTarget.OpenSourceLicenses]
    SettingsCard(
        title = stringResource(Res.string.settings_help_title),
        subtitle = stringResource(Res.string.settings_help_subtitle),
        modifier = cardModifier,
    ) {
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.Https],
            modifier = Modifier.settingTargetAnchor(SettingTarget.Https),
            title = stringResource(Res.string.settings_strict_https_title),
            subtitle = stringResource(Res.string.settings_strict_https_subtitle),
            checked = state.strictHttpsCredentials,
            onCheckedChange = viewModel.settings::setStrictHttpsCredentials,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DialbirdActionPill(
                stringResource(Res.string.common_send_feedback),
                focusRequester = focusRestore.rememberRequester("feedback"),
                modifier = Modifier
                    .then(if (searchFeedbackFocus != null) Modifier.focusRequester(searchFeedbackFocus) else Modifier)
                    .settingTargetAnchor(SettingTarget.Feedback),
            ) {
                onMarkFocus("feedback", SettingsCardId.HELP_PRIVACY)
                onOpenFeedback()
            }
            DialbirdActionPill(
                stringResource(Res.string.common_privacy_policy),
                focusRequester = focusRestore.rememberRequester("privacy"),
                modifier = Modifier
                    .then(if (searchPrivacyFocus != null) Modifier.focusRequester(searchPrivacyFocus) else Modifier)
                    .settingTargetAnchor(SettingTarget.PrivacyPolicy),
            ) {
                onMarkFocus("privacy", SettingsCardId.HELP_PRIVACY)
                onOpenPrivacy()
            }
            DialbirdActionPill(
                stringResource(Res.string.settings_licenses_title),
                focusRequester = focusRestore.rememberRequester("licenses"),
                modifier = Modifier
                    .then(if (searchLicensesFocus != null) Modifier.focusRequester(searchLicensesFocus) else Modifier)
                    .settingTargetAnchor(SettingTarget.OpenSourceLicenses),
            ) {
                onMarkFocus("licenses", SettingsCardId.HELP_PRIVACY)
                onOpenLicenses()
            }
        }
    }
}
