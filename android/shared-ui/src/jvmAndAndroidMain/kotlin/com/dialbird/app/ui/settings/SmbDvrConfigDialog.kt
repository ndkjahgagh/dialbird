package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.SmbDvrUiState
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SmbDvrConfigDialog(
    smbState: SmbDvrUiState,
    onTest: (
        host: String,
        share: String,
        subdir: String,
        username: String,
        password: String,
        keepExistingPassword: Boolean,
        domain: String,
        allowLegacySmb2: Boolean,
    ) -> Unit,
    onSave: (
        enabled: Boolean,
        host: String,
        share: String,
        subdir: String,
        username: String,
        password: String,
        keepExistingPassword: Boolean,
        domain: String,
        allowLegacySmb2: Boolean,
    ) -> Unit,
    onClear: ((Boolean) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val latestSmbState by rememberUpdatedState(smbState)
    var enabled by remember { mutableStateOf(smbState.enabled) }
    var host by remember { mutableStateOf(smbState.host) }
    var share by remember { mutableStateOf(smbState.share) }
    var subdir by remember { mutableStateOf(smbState.subdir.ifBlank { "Dialbird" }) }
    var username by remember { mutableStateOf(smbState.username) }
    var domain by remember { mutableStateOf(smbState.domain) }
    var password by remember { mutableStateOf("") }
    var passwordModified by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var allowLegacySmb2 by remember { mutableStateOf(smbState.allowUnencryptedSmb2Fallback) }
    var saving by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    var testedDraft by remember(host, share, subdir, username, domain, password, passwordModified, allowLegacySmb2) {
        mutableStateOf(false)
    }
    var confirmClearSmb by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    val clearFocus = remember { FocusRequester() }
    val testFocus = remember { FocusRequester() }
    val isTv = LocalIsTvDevice.current
    val saveFocus = remember { FocusRequester() }
    var wasTesting by remember { mutableStateOf(smbState.testing) }
    var wasSaving by remember { mutableStateOf(saving) }
    var wasClearing by remember { mutableStateOf(clearing) }
    val busy = saving || clearing || smbState.testing

    val targetOrFallbackChanged = !host.trim().equals(smbState.host.trim(), ignoreCase = true) ||
        !share.trim().equals(smbState.share.trim(), ignoreCase = true) ||
        username.trim() != smbState.username.trim() ||
        domain.trim() != smbState.domain.trim() ||
        (!smbState.allowUnencryptedSmb2Fallback && allowLegacySmb2)

    RestoreFocusOnOverlayDismiss(
        overlayOpen = confirmClearSmb,
        restoreTarget = clearFocus,
        fallbackTarget = firstFocus,
        enabled = isTv && !clearing,
    )
    LaunchedEffect(smbState.testing, isTv) {
        if (wasTesting && !smbState.testing && isTv) {
            withFrameNanos { }
            if (!testFocus.requestFocusSafely()) firstFocus.requestFocusSafely()
        }
        wasTesting = smbState.testing
    }
    LaunchedEffect(saving, isTv) {
        if (wasSaving && !saving && isTv) {
            withFrameNanos { }
            if (!saveFocus.requestFocusSafely()) firstFocus.requestFocusSafely()
        }
        wasSaving = saving
    }
    LaunchedEffect(clearing, isTv) {
        if (wasClearing && !clearing && isTv) {
            withFrameNanos { }
            if (!clearFocus.requestFocusSafely()) firstFocus.requestFocusSafely()
        }
        wasClearing = clearing
    }

    val errHostShare = stringResource(Res.string.settings_dvr_smb_err_host_share)
    val errNonLan = stringResource(Res.string.settings_dvr_smb_err_non_lan)
    val errInvalidShare = stringResource(Res.string.settings_dvr_smb_err_invalid_share)
    val errInvalidSubdir = stringResource(Res.string.settings_dvr_smb_err_invalid_subdir)
    val errSaveFailed = stringResource(Res.string.settings_smb_save_failed)
    val errClearFailed = stringResource(Res.string.err_source_change_failed)

    AdaptiveDialogScaffold(
        secure = true,
        title = stringResource(Res.string.settings_dvr_smb_dialog_title),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 580.dp,
        dismissEnabled = !busy,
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
                    testedDraft && !smbState.testResultMessage.isNullOrBlank() -> {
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
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_clear),
                        accentTint = DialbirdRose,
                        enabled = !busy,
                        focusRequester = clearFocus,
                    ) {
                        confirmClearSmb = true
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_user_sync_test_btn),
                        enabled = !busy && host.isNotBlank() && share.isNotBlank(),
                        focusRequester = testFocus,
                    ) {
                        localError = null
                        testedDraft = true
                        onTest(
                            host.trim(),
                            share.trim(),
                            subdir.trim(),
                            username.trim(),
                            password,
                            !passwordModified && password.isEmpty() && smbState.hasPassword && !targetOrFallbackChanged,
                            domain.trim(),
                            allowLegacySmb2,
                        )
                    }
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_save),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !busy,
                        focusRequester = saveFocus,
                    ) {
                        if (busy) return@DialbirdActionPill
                        val cleanHost = host.trim()
                        val cleanShare = share.trim()
                        val cleanSubdir = subdir.trim()
                        val cleanUser = username.trim()
                        val cleanDomain = domain.trim()
                        if (enabled && (cleanHost.isEmpty() || cleanShare.isEmpty())) {
                            localError = errHostShare
                            return@DialbirdActionPill
                        }
                        val sanitizedShare = if (cleanShare.isEmpty()) "" else {
                            SmbRecordingStorage.sanitizeShareName(cleanShare) ?: run {
                                localError = errInvalidShare
                                return@DialbirdActionPill
                            }
                        }
                        val sanitizedSubdir = SmbRecordingStorage.sanitizeSubdir(cleanSubdir) ?: run {
                            localError = errInvalidSubdir
                            return@DialbirdActionPill
                        }
                        val expectedEnabled = enabled && cleanHost.isNotEmpty() && sanitizedShare.isNotEmpty()
                        val expectedSubdir = sanitizedSubdir.ifEmpty { "Dialbird" }
                        val keepPassword = !passwordModified && password.isEmpty() && smbState.hasPassword && !targetOrFallbackChanged
                        val passwordSnapshot = password
                        val allowLegacySnapshot = allowLegacySmb2
                        val priorState = latestSmbState

                        fun matchesTarget(s: SmbDvrUiState): Boolean =
                            s.enabled == expectedEnabled &&
                                s.host == cleanHost &&
                                s.share == sanitizedShare &&
                                s.subdir == expectedSubdir &&
                                s.username == cleanUser &&
                                s.domain == cleanDomain &&
                                s.allowUnencryptedSmb2Fallback == allowLegacySnapshot &&
                                s.testResultOk == null &&
                                (!passwordModified || s.hasPassword == passwordSnapshot.isNotEmpty())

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
                                    sanitizedShare,
                                    sanitizedSubdir,
                                    cleanUser,
                                    passwordSnapshot,
                                    keepPassword,
                                    cleanDomain,
                                    allowLegacySnapshot,
                                )
                                // P1-21: Wait for async persistence via smbState before dismissing; stay open on failure.
                                val outcome = withTimeoutOrNull(4_000L) {
                                    snapshotFlow { latestSmbState }.first { current ->
                                        val isError = current.testResultOk == false &&
                                            !current.testResultMessage.isNullOrBlank() &&
                                            current != priorState
                                        val isSaved = matchesTarget(current) && current.saveRevision > priorState.saveRevision
                                        isError || isSaved
                                    }
                                }
                                when {
                                    outcome != null && outcome.testResultOk == false -> {
                                        localError = outcome.testResultMessage?.takeIf { it.isNotBlank() } ?: errSaveFailed
                                    }
                                    outcome != null && matchesTarget(outcome) -> {
                                        onDismiss()
                                    }
                                    else -> {
                                        localError = latestSmbState.testResultMessage
                                            ?.takeIf { latestSmbState.testResultOk == false && it.isNotBlank() }
                                            ?: errSaveFailed
                                    }
                                }
                            } finally {
                                saving = false
                            }
                        }
                    }
                }
            }
        },
    ) {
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
                enabled = !busy,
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
                enabled = !busy,
                isError = localError == errNonLan || (localError == errHostShare && host.isBlank()),
                label = { Text(stringResource(Res.string.settings_dvr_smb_host_label)) },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = share,
                onValueChange = {
                    share = it
                    localError = null
                },
                enabled = !busy,
                isError = localError == errInvalidShare || (localError == errHostShare && share.isBlank()),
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
                enabled = !busy,
                isError = localError == errInvalidSubdir,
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
                enabled = !busy,
                label = { Text(stringResource(Res.string.source_field_username)) },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = domain,
                onValueChange = {
                    domain = it
                    localError = null
                },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_plex_smb_domain_label)) },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = password,
                onValueChange = {
                    password = it
                    passwordModified = true
                    localError = null
                },
                enabled = !busy,
                label = { Text(stringResource(Res.string.source_field_password)) },
                supportingText = if (smbState.hasPassword && !passwordModified && password.isEmpty()) {
                    {
                        if (targetOrFallbackChanged) {
                            Text(
                                stringResource(Res.string.settings_smb_password_reenter_warning),
                                color = DialbirdRose,
                                fontSize = 12.sp,
                            )
                        } else {
                            Text(stringResource(Res.string.settings_dvr_smb_password_saved_hint))
                        }
                    }
                } else null,
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            DialbirdActionPill(
                label = stringResource(if (showPassword) Res.string.source_hide_password else Res.string.source_show_password),
                selected = showPassword,
                enabled = !busy,
            ) {
                showPassword = !showPassword
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            SettingToggleRow(
                title = stringResource(Res.string.settings_dvr_smb_legacy_title),
                subtitle = stringResource(Res.string.settings_dvr_smb_legacy_subtitle),
                checked = allowLegacySmb2,
                enabled = !busy,
                onCheckedChange = {
                    allowLegacySmb2 = it
                    localError = null
                },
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
                        domain = ""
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
