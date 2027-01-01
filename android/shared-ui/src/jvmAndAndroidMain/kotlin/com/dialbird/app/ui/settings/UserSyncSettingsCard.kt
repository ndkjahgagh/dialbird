package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.OutboxSyncStatus
import com.dialbird.app.PersonalizationHealthState
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.UserSyncStatus
import com.dialbird.app.data.config.SyncParentalRelaxationKind
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncResult
import com.dialbird.app.data.db.PlexOfflineProgressOutboxEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.normalizedPinOrNull
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

/** S01: Per-store recovery policy preventing Keep-recoverable from wiping an unreadable store during partial damage. */
internal data class PersonalizationRepairUiPolicy(
    val canKeepWatchlist: Boolean,
    val canKeepFollowed: Boolean,
    val hasPartialMixedRecoverability: Boolean,
    val anyDamagedUnreadable: Boolean,
    val allowCombinedKeep: Boolean,
)

internal fun resolvePersonalizationRepairUiPolicy(health: PersonalizationHealthState): PersonalizationRepairUiPolicy {
    val canKeepWatch = health.watchlistDamaged && health.canKeepRecoverableWatchlist
    val canKeepFollow = health.followedDamaged && health.canKeepRecoverableFollowed
    val watchUnreadable = health.watchlistDamaged && !health.canKeepRecoverableWatchlist
    val followUnreadable = health.followedDamaged && !health.canKeepRecoverableFollowed
    val anyUnreadable = watchUnreadable || followUnreadable
    val mixed = health.watchlistDamaged && health.followedDamaged && (canKeepWatch != canKeepFollow)
    return PersonalizationRepairUiPolicy(
        canKeepWatchlist = canKeepWatch,
        canKeepFollowed = canKeepFollow,
        hasPartialMixedRecoverability = mixed,
        anyDamagedUnreadable = anyUnreadable,
        allowCombinedKeep = health.hasDamage && !anyUnreadable && (canKeepWatch || canKeepFollow),
    )
}

/** S01: Only allow combined keeping of recoverable items when EVERY damaged store has a readable base snapshot. */
internal fun canKeepRecoverablePersonalization(health: PersonalizationHealthState): Boolean =
    resolvePersonalizationRepairUiPolicy(health).allowCombinedKeep

/** S04: Distinguishes Plex vs Jellyfin ownership on scoped offline progress outbox rows. */
internal enum class OutboxProviderBadge {
    PLEX,
    JELLYFIN,
}

internal fun resolveOutboxProviderBadge(entry: PlexOfflineProgressOutboxEntity): OutboxProviderBadge =
    if (entry.serverMachineId.trimStart().startsWith("jellyfin:", ignoreCase = true)) {
        OutboxProviderBadge.JELLYFIN
    } else {
        OutboxProviderBadge.PLEX
    }

// Keep sensitive drafts in memory only. Lazy grid disposal must not cancel an approval.
internal class UserSyncDrafts(config: UserSyncConfig) {
    val isSaving = mutableStateOf(false)
    val selectedBackend = mutableStateOf(if (config.enabled) config.backend else UserSyncBackend.NONE)
    val webDavUrl = mutableStateOf(config.webDavBaseUrl)
    val webDavUser = mutableStateOf(config.webDavUsername)
    val webDavPass = mutableStateOf("")
    val allowLanHttp = mutableStateOf(config.webDavAllowPrivateLanHttp)
    val smbPath = mutableStateOf(config.smbRelativePath.ifBlank { "DialbirdSync/dialbird-sync.json" })
    val passphrase = mutableStateOf("")
    private var pendingReviewId: Long = 0L
    private val approvalErrorState = mutableStateOf<String?>(null)

    fun approvalErrorFor(reviewId: Long): String? =
        if (pendingReviewId == reviewId) approvalErrorState.value else null

    fun setApprovalErrorFor(reviewId: Long, message: String?) {
        pendingReviewId = reviewId
        approvalErrorState.value = message
    }

    fun hasChanges(config: UserSyncConfig): Boolean =
        selectedBackend.value != (if (config.enabled) config.backend else UserSyncBackend.NONE) ||
            webDavUrl.value.trim() != config.webDavBaseUrl || webDavUser.value.trim() != config.webDavUsername ||
            allowLanHttp.value != config.webDavAllowPrivateLanHttp || webDavPass.value.isNotEmpty() ||
            passphrase.value.isNotEmpty() ||
            smbPath.value.trim().ifBlank { "DialbirdSync/dialbird-sync.json" } !=
            config.smbRelativePath.ifBlank { "DialbirdSync/dialbird-sync.json" }
}

/** Unsaved input survives a completed sync, which republishes the same settings with a new timestamp. */
@Composable
internal fun rememberUserSyncDrafts(config: UserSyncConfig, owner: String? = null): UserSyncDrafts =
    remember(owner, config.copy(lastSyncEpochMs = 0L)) { UserSyncDrafts(config) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UserSyncSettingsCard(
    syncConfig: UserSyncConfig,
    syncStatus: UserSyncStatus,
    smbDvr: SmbDvrUiState,
    activeTimeZone: TimeZone,
    use24HourTime: Boolean,
    activeLocale: Locale,
    cardModifier: Modifier = Modifier,
    onConfigureSmbDvr: () -> Unit,
    onSaveSyncConfig: suspend (config: UserSyncConfig, passwordOrToken: String?, passphrase: String?) -> Boolean,
    onTestConnection: () -> Unit,
    onSyncNow: () -> Unit,
    syncPinOwner: String?,
    hasParentOrAdminPin: Boolean,
    onConfirmProfileSync: suspend (String?, Long) -> UserSyncResult,
    onDismissProfileSync: (Long) -> Unit,
    onClearSync: () -> Unit,
    scope: kotlinx.coroutines.CoroutineScope = rememberCoroutineScope(),
    drafts: UserSyncDrafts = rememberUserSyncDrafts(syncConfig),
    personalizationHealth: PersonalizationHealthState = PersonalizationHealthState(),
    outboxSyncStatus: OutboxSyncStatus = OutboxSyncStatus(),
    onRepairPersonalization: ((watchlist: Boolean, followed: Boolean, keepRecoverableBase: Boolean) -> Unit)? = null,
    onResolveOutboxUseLocal: ((PlexOfflineProgressOutboxEntity) -> Unit)? = null,
    onResolveOutboxUseServer: ((PlexOfflineProgressOutboxEntity) -> Unit)? = null,
    onRetryBlockedOutbox: ((PlexOfflineProgressOutboxEntity) -> Unit)? = null,
) {
    val isTv = LocalIsTvDevice.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val saveBtnFocus = remember { FocusRequester() }
    val testBtnFocus = remember { FocusRequester() }
    val syncNowBtnFocus = remember { FocusRequester() }
    val clearBtnFocus = remember { FocusRequester() }
    val pinFieldFocus = remember { FocusRequester() }
    var pendingBusyFocus by remember { mutableStateOf<FocusRequester?>(null) }
    var isSaving by drafts.isSaving
    var confirmClearSync by remember { mutableStateOf(false) }
    var pendingResetPersonalization by remember { mutableStateOf<Pair<Boolean, Boolean>?>(null) }
    var selectedBackend by drafts.selectedBackend
    var webDavUrl by drafts.webDavUrl
    var webDavUser by drafts.webDavUser
    var webDavPass by drafts.webDavPass
    var allowLanHttp by drafts.allowLanHttp
    var smbPath by drafts.smbPath
    var passphraseDraft by drafts.passphrase
    val busy = isSaving || syncStatus.isSyncing || syncStatus.isTesting
    val dirty = drafts.hasChanges(syncConfig)
    var wasBusy by remember { mutableStateOf(busy) }

    LaunchedEffect(busy, isTv) {
        if (wasBusy && !busy && isTv) {
            val target = pendingBusyFocus
            pendingBusyFocus = null
            if (target != null) {
                withFrameNanos { }
                if (!target.requestFocusSafely()) saveBtnFocus.requestFocusSafely()
            }
        }
        wasBusy = busy
    }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = confirmClearSync,
        restoreTarget = clearBtnFocus,
        fallbackTarget = saveBtnFocus,
        enabled = isTv,
    )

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
        if (personalizationHealth.hasDamage) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SettingsInsetShape)
                    .background(DialbirdRose.copy(alpha = 0.12f))
                    .border(1.dp, DialbirdRose.copy(alpha = 0.65f), SettingsInsetShape)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(Res.string.settings_personalization_damaged_title),
                    color = DialbirdRose,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics {
                        heading()
                        liveRegion = LiveRegionMode.Polite
                    },
                )
                if (personalizationHealth.watchlistDamaged) {
                    Text(
                        text = stringResource(
                            Res.string.settings_personalization_watchlist_damaged,
                            personalizationHealth.watchlistRecoverableCount,
                        ),
                        color = DialbirdWhite,
                        fontSize = 12.sp,
                    )
                }
                if (personalizationHealth.followedDamaged) {
                    Text(
                        text = stringResource(
                            Res.string.settings_personalization_followed_damaged,
                            personalizationHealth.followedRecoverableCount,
                        ),
                        color = DialbirdWhite,
                        fontSize = 12.sp,
                    )
                }
                if (personalizationHealth.watchlistRecoveryTruncated || personalizationHealth.followedRecoveryTruncated) {
                    Text(
                        text = stringResource(Res.string.settings_personalization_recovery_truncated_warning),
                        color = DialbirdGold,
                        fontSize = 12.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                val repairPolicy = resolvePersonalizationRepairUiPolicy(personalizationHealth)
                if (repairPolicy.hasPartialMixedRecoverability) {
                    Text(
                        text = stringResource(Res.string.settings_personalization_partial_no_base_hint),
                        color = DialbirdGold,
                        fontSize = 12.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                } else if (!repairPolicy.allowCombinedKeep) {
                    Text(
                        text = stringResource(Res.string.settings_personalization_no_recoverable_base_hint),
                        color = DialbirdGold,
                        fontSize = 12.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                if (onRepairPersonalization != null) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (repairPolicy.hasPartialMixedRecoverability) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_personalization_keep_watchlist_btn),
                                selected = repairPolicy.canKeepWatchlist,
                                enabled = repairPolicy.canKeepWatchlist,
                                accentTint = DialbirdGold,
                                onClick = {
                                    if (repairPolicy.canKeepWatchlist) {
                                        onRepairPersonalization(true, false, true)
                                    }
                                },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_personalization_reset_watchlist_btn),
                                selected = !repairPolicy.canKeepWatchlist,
                                accentTint = DialbirdRose,
                                onClick = { pendingResetPersonalization = true to false },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_personalization_keep_followed_btn),
                                selected = repairPolicy.canKeepFollowed,
                                enabled = repairPolicy.canKeepFollowed,
                                accentTint = DialbirdGold,
                                onClick = {
                                    if (repairPolicy.canKeepFollowed) {
                                        onRepairPersonalization(false, true, true)
                                    }
                                },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_personalization_reset_followed_btn),
                                selected = !repairPolicy.canKeepFollowed,
                                accentTint = DialbirdRose,
                                onClick = { pendingResetPersonalization = false to true },
                            )
                        } else {
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_personalization_keep_recoverable_btn),
                                selected = repairPolicy.allowCombinedKeep,
                                enabled = repairPolicy.allowCombinedKeep,
                                accentTint = DialbirdGold,
                                onClick = {
                                    if (repairPolicy.allowCombinedKeep) {
                                        onRepairPersonalization(
                                            personalizationHealth.watchlistDamaged,
                                            personalizationHealth.followedDamaged,
                                            true,
                                        )
                                    }
                                },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.settings_personalization_reset_list_btn),
                                selected = !repairPolicy.allowCombinedKeep,
                                accentTint = DialbirdRose,
                                onClick = {
                                    pendingResetPersonalization =
                                        personalizationHealth.watchlistDamaged to personalizationHealth.followedDamaged
                                },
                            )
                        }
                    }
                }
            }
        }
        val resetTarget = pendingResetPersonalization
        if (resetTarget != null && onRepairPersonalization != null) {
            val resetTitle = when (resetTarget) {
                true to false -> Res.string.settings_personalization_reset_watchlist_btn
                false to true -> Res.string.settings_personalization_reset_followed_btn
                else -> Res.string.settings_personalization_reset_list_btn
            }
            DialbirdConfirmDialog(
                title = stringResource(resetTitle),
                body = stringResource(Res.string.settings_personalization_reset_confirm_body),
                confirmLabel = stringResource(resetTitle),
                cancelLabel = stringResource(Res.string.common_cancel),
                destructive = true,
                onConfirm = {
                    pendingResetPersonalization = null
                    onRepairPersonalization(resetTarget.first, resetTarget.second, false)
                },
                onDismiss = { pendingResetPersonalization = null },
            )
        }
        OptionChipGroup(
            focusRequester = LocalSettingRequesters.current[SettingTarget.UserSync],
            modifier = Modifier.settingTargetAnchor(SettingTarget.UserSync),
            title = stringResource(Res.string.settings_user_sync_backend_label),
        ) {
            DialbirdActionPill(
                label = stringResource(Res.string.settings_user_sync_backend_disabled),
                selected = selectedBackend == UserSyncBackend.NONE,
                accentTint = DialbirdGold,
                selectable = true,
                enabled = !busy,
            ) { selectedBackend = UserSyncBackend.NONE }
            DialbirdActionPill(
                label = stringResource(Res.string.settings_user_sync_backend_smb),
                selected = selectedBackend == UserSyncBackend.SMB_NAS,
                accentTint = DialbirdGold,
                selectable = true,
                enabled = !busy,
            ) { selectedBackend = UserSyncBackend.SMB_NAS }
            DialbirdActionPill(
                label = stringResource(Res.string.settings_user_sync_backend_webdav),
                selected = selectedBackend == UserSyncBackend.WEBDAV,
                accentTint = DialbirdGold,
                selectable = true,
                enabled = !busy,
            ) { selectedBackend = UserSyncBackend.WEBDAV }
        }

        if (selectedBackend == UserSyncBackend.SMB_NAS) {
            val smbReady = smbDvr.enabled && smbDvr.host.isNotBlank() && smbDvr.share.isNotBlank()
            val uncDisplay = LocaleFormatters.bidiWrap("\\\\${smbDvr.host}\\${smbDvr.share}", isRtl)
            Text(
                text = if (smbReady) {
                    stringResource(Res.string.settings_user_sync_smb_status_ready, uncDisplay)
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
                    enabled = !busy,
                    onClick = onConfigureSmbDvr,
                )
            }
            ClubhouseTextField(
                value = smbPath,
                onValueChange = { smbPath = it },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_user_sync_smb_path_label)) },
                singleLine = true,
                forceLtr = true,
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (selectedBackend == UserSyncBackend.WEBDAV) {
            ClubhouseTextField(
                value = webDavUrl,
                onValueChange = { webDavUrl = it },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_user_sync_webdav_url_label)) },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = webDavUser,
                onValueChange = { webDavUser = it },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_user_sync_webdav_user_label)) },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = webDavPass,
                onValueChange = { webDavPass = it },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_user_sync_webdav_pass_label)) },
                supportingText = if (syncStatus.hasPassword) {
                    { Text(stringResource(Res.string.settings_user_sync_webdav_pass_saved_hint)) }
                } else {
                    null
                },
                singleLine = true,
                forceLtr = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            SettingToggleRow(
                title = stringResource(Res.string.settings_user_sync_webdav_lan_http_title),
                subtitle = stringResource(Res.string.settings_user_sync_webdav_lan_http_subtitle),
                checked = allowLanHttp,
                enabled = !busy,
                onCheckedChange = { allowLanHttp = it },
            )
        }

        if (selectedBackend != UserSyncBackend.NONE) {
            ClubhouseTextField(
                value = passphraseDraft,
                onValueChange = { passphraseDraft = it },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_user_sync_passphrase_label)) },
                supportingText = if (syncStatus.hasPassphrase) {
                    { Text(stringResource(Res.string.settings_user_sync_passphrase_saved_hint)) }
                } else {
                    null
                },
                singleLine = true,
                forceLtr = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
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
                enabled = !busy,
                focusRequester = saveBtnFocus,
                onClick = {
                    // Synchronous guard prevents concurrent saves on rapid double-taps (P1-24).
                    if (isSaving || syncStatus.isSyncing || syncStatus.isTesting) return@DialbirdActionPill
                    pendingBusyFocus = saveBtnFocus
                    isSaving = true
                    val candidate = syncConfig.copy(
                        enabled = selectedBackend != UserSyncBackend.NONE,
                        backend = selectedBackend,
                        webDavBaseUrl = webDavUrl.trim(),
                        webDavUsername = webDavUser.trim(),
                        webDavAllowPrivateLanHttp = allowLanHttp,
                        smbRelativePath = smbPath.trim().ifBlank { "DialbirdSync/dialbird-sync.json" },
                    )
                    val passSnapshot = webDavPass.takeIf { it.isNotEmpty() }
                    val phraseSnapshot = passphraseDraft.takeIf { it.isNotEmpty() }
                    scope.launch {
                        try {
                            val saved = onSaveSyncConfig(candidate, passSnapshot, phraseSnapshot)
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
                label = stringResource(if (syncStatus.isTesting) Res.string.source_dispatcharr_testing else Res.string.settings_user_sync_test_btn),
                enabled = syncStatus.isConfigured && !busy && !dirty,
                accentTint = DialbirdAccentText,
                focusRequester = testBtnFocus,
                onClick = {
                    pendingBusyFocus = testBtnFocus
                    onTestConnection()
                },
            )
            DialbirdActionPill(
                label = stringResource(if (syncStatus.isSyncing) Res.string.common_syncing else Res.string.settings_user_sync_now_btn),
                enabled = syncStatus.isConfigured && !busy && !dirty,
                accentTint = DialbirdLiveGreen,
                focusRequester = syncNowBtnFocus,
                onClick = {
                    pendingBusyFocus = syncNowBtnFocus
                    onSyncNow()
                },
            )
            if (syncStatus.isConfigured || syncConfig.backend != UserSyncBackend.NONE) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_user_sync_clear_btn),
                    accentTint = DialbirdRose,
                    enabled = !busy,
                    focusRequester = clearBtnFocus,
                    onClick = { confirmClearSync = true },
                )
            }
        }

        if (syncStatus.pendingParentalRelaxations.isNotEmpty()) {
            val reviewId = syncStatus.pendingParentalReviewId
            var pin by remember(reviewId) { mutableStateOf("") }
            val approvalError = drafts.approvalErrorFor(reviewId)
            val canApprove = hasParentOrAdminPin || syncPinOwner != null
            val normalizedPin = pin.normalizedPinOrNull(8)
            val canSubmit = !busy && reviewId > 0L && normalizedPin != null && normalizedPin.length >= 4
            Text(
                text = stringResource(Res.string.sync_review_title),
                color = DialbirdGold,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                },
            )
            for (change in syncStatus.pendingParentalRelaxations) {
                val action = when (change.kind) {
                    SyncParentalRelaxationKind.DELETE_KIDS_PROFILE,
                    SyncParentalRelaxationKind.DELETE_PROTECTED_PROFILE -> Res.string.profiles_delete_confirm_body
                    SyncParentalRelaxationKind.TURN_OFF_KIDS_MODE -> Res.string.sync_review_kids_off
                    SyncParentalRelaxationKind.CHANGE_PROFILE_PIN -> Res.string.sync_review_pin
                    SyncParentalRelaxationKind.WIDEN_KIDS_SCOPE -> Res.string.sync_review_scope
                }
                Text(
                    text = stringResource(action, LocaleFormatters.bidiWrap(change.profileName, isRtl)),
                    color = DialbirdWhite,
                    fontSize = 13.sp,
                )
            }
            Text(
                when {
                    syncPinOwner != null -> stringResource(Res.string.profiles_auth_pin_body, LocaleFormatters.bidiWrap(syncPinOwner, isRtl))
                    hasParentOrAdminPin -> stringResource(Res.string.sync_review_authorize)
                    else -> stringResource(Res.string.sync_review_setup)
                },
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
            if (canApprove) {
                ClubhouseTextField(
                    value = pin,
                    // Keep one excess character to reject overlong input without
                    // silently approving the first eight digits of a pasted value.
                    onValueChange = { pin = it.take(9) },
                    label = { Text(stringResource(Res.string.parental_pin_label)) },
                    enabled = !busy,
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().focusRequester(pinFieldFocus),
                )
                approvalError?.let {
                    Text(
                        it,
                        color = DialbirdRose,
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canApprove) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_confirm),
                        enabled = canSubmit,
                        accentTint = DialbirdGold,
                        onClick = {
                            val submitted = normalizedPin
                            if (isSaving || !canSubmit || submitted == null) return@DialbirdActionPill
                            pendingBusyFocus = pinFieldFocus
                            isSaving = true
                            pin = ""
                            drafts.setApprovalErrorFor(reviewId, null)
                            scope.launch {
                                try {
                                    val result = onConfirmProfileSync(submitted, reviewId)
                                    if (result is UserSyncResult.Failed) {
                                        drafts.setApprovalErrorFor(reviewId, result.reason)
                                    }
                                } finally {
                                    isSaving = false
                                }
                            }
                        },
                    )
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.common_dismiss),
                    enabled = !busy,
                    accentTint = DialbirdAccentText,
                    onClick = {
                        pin = ""
                        drafts.setApprovalErrorFor(reviewId, null)
                        onDismissProfileSync(reviewId)
                    },
                )
            }
        }

        if (confirmClearSync) {
            DialbirdConfirmDialog(
                title = stringResource(Res.string.settings_user_sync_clear_btn),
                body = stringResource(Res.string.settings_user_sync_clear_confirm_body),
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
        syncStatus.testMessage?.takeIf { !dirty && it.isNotBlank() }?.let { msg ->
            val msgColor = when (syncStatus.testOk) {
                true -> DialbirdLiveGreen
                false -> DialbirdRose
                null -> DialbirdAccentText
            }
            Text(
                text = msg,
                color = msgColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        syncStatus.lastSyncError?.takeIf { it.isNotBlank() && syncStatus.pendingParentalRelaxations.isEmpty() }?.let { err ->
            Text(
                text = err,
                color = DialbirdRose,
                fontSize = 12.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (outboxSyncStatus.hasUnresolved || outboxSyncStatus.pendingCount > 0) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SettingsInsetShape)
                    .background(DialbirdObsidian)
                    .border(
                        1.dp,
                        if (outboxSyncStatus.hasUnresolved) DialbirdGold.copy(alpha = 0.65f) else DialbirdBorderSubtle,
                        SettingsInsetShape,
                    )
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(Res.string.settings_outbox_title),
                    color = DialbirdAccentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = stringResource(
                        Res.string.settings_outbox_counts,
                        outboxSyncStatus.pendingCount,
                        outboxSyncStatus.conflictCount,
                        outboxSyncStatus.blockedCount,
                    ),
                    color = DialbirdWhite,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
                val watchedLabel = stringResource(Res.string.vod_watched)
                val unwatchedLabel = stringResource(Res.string.settings_outbox_unwatched)
                val plexBadgeLabel = stringResource(Res.string.plex_label)
                val jellyfinBadgeLabel = stringResource(Res.string.jellyfin_label)
                outboxSyncStatus.conflicts.forEach { entry ->
                    val provider = resolveOutboxProviderBadge(entry)
                    val providerLabel = if (provider == OutboxProviderBadge.JELLYFIN) jellyfinBadgeLabel else plexBadgeLabel
                    val providerTint = if (provider == OutboxProviderBadge.JELLYFIN) DialbirdAccentText else DialbirdGold
                    val localDesc = when {
                        entry.markedWatched -> watchedLabel
                        entry.positionMs > 0L -> LocaleFormatters.formatDuration(entry.positionMs, isRtl)
                        else -> unwatchedLabel
                    }
                    val remoteDesc = when {
                        entry.conflictRemoteWatched -> watchedLabel
                        entry.conflictRemotePositionMs > 0L -> LocaleFormatters.formatDuration(entry.conflictRemotePositionMs, isRtl)
                        else -> unwatchedLabel
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(SettingsInsetShape)
                            .background(DialbirdGold.copy(alpha = 0.10f))
                            .border(1.dp, DialbirdGold.copy(alpha = 0.45f), SettingsInsetShape)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            DialbirdMetadataTag(text = providerLabel, tint = providerTint)
                            Text(
                                text = entry.ratingKey,
                                color = DialbirdWhite,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = stringResource(Res.string.settings_outbox_conflict_compare, localDesc, remoteDesc),
                            color = DialbirdTextMuted,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (onResolveOutboxUseLocal != null) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.settings_outbox_use_local_btn),
                                    selected = true,
                                    accentTint = DialbirdGold,
                                    onClick = { onResolveOutboxUseLocal(entry) },
                                )
                            }
                            if (onResolveOutboxUseServer != null) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.settings_outbox_use_server_btn),
                                    accentTint = DialbirdAccentText,
                                    onClick = { onResolveOutboxUseServer(entry) },
                                )
                            }
                        }
                    }
                }
                outboxSyncStatus.blocked.forEach { entry ->
                    val provider = resolveOutboxProviderBadge(entry)
                    val providerLabel = if (provider == OutboxProviderBadge.JELLYFIN) jellyfinBadgeLabel else plexBadgeLabel
                    val providerTint = if (provider == OutboxProviderBadge.JELLYFIN) DialbirdAccentText else DialbirdGold
                    val statusSuffix = if (entry.lastHttpStatus > 0) " (HTTP ${entry.lastHttpStatus})" else ""
                    val opLabel = entry.failedOperation.ifBlank { entry.syncState }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(SettingsInsetShape)
                            .background(DialbirdRose.copy(alpha = 0.10f))
                            .border(1.dp, DialbirdRose.copy(alpha = 0.45f), SettingsInsetShape)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            DialbirdMetadataTag(text = providerLabel, tint = providerTint)
                            Text(
                                text = entry.ratingKey,
                                color = DialbirdWhite,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = stringResource(Res.string.settings_outbox_blocked_detail, opLabel, statusSuffix),
                            color = DialbirdRose,
                            fontSize = 12.sp,
                        )
                        if (entry.lastError.isNotBlank()) {
                            Text(
                                text = entry.lastError,
                                color = DialbirdTextMuted,
                                fontSize = 11.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (onRetryBlockedOutbox != null) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_retry),
                                accentTint = DialbirdGold,
                                onClick = { onRetryBlockedOutbox(entry) },
                            )
                        }
                    }
                }
            }
        }
    }
}
