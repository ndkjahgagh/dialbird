package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.LocalizedBackupRestoreException
import com.dialbird.app.data.config.BackupValidationError
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.EncryptedBackupPassphraseRequiredException
import com.dialbird.app.data.config.InvalidBackupPassphraseException
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DocumentOpenOutcome
import com.dialbird.app.ui.DocumentOpenResult
import com.dialbird.app.ui.DocumentSaveOutcome
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberPlatformOpenTextDocumentResultLauncher
import com.dialbird.app.ui.rememberPlatformSaveTextDocumentLauncher
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

internal const val MAX_BACKUP_FILE_BYTES = ConfigBackupCodec.MAX_BACKUP_BYTES

internal suspend fun localizeBackupValidationError(
    err: BackupValidationException,
    fallbackRes: StringResource = Res.string.settings_backup_unsupported,
): String = when (err.code) {
    BackupValidationError.TOO_LARGE -> getString(Res.string.err_backup_too_large)
    BackupValidationError.PLAINTEXT_CREDENTIALS_REJECTED -> getString(Res.string.err_backup_plaintext_creds_blocked)
    BackupValidationError.INVALID_SOURCE_ID -> getString(Res.string.err_backup_invalid_source_id)
    BackupValidationError.INVALID_PRESET_ID -> getString(Res.string.err_backup_invalid_preset_id)
    BackupValidationError.INVALID_EXTRA_EPG_ID -> getString(Res.string.err_backup_invalid_extra_epg_id)
    BackupValidationError.INVALID_RULE_ID -> getString(Res.string.err_backup_invalid_autodvr)
    BackupValidationError.COLLIDING_SOURCE_AND_EPG_ID -> getString(Res.string.err_backup_id_collision)
    BackupValidationError.INVALID_FORMAT,
    BackupValidationError.UNSUPPORTED_VERSION,
    BackupValidationError.INCOMPLETE,
    -> getString(fallbackRes)
}

@Composable
internal fun BackupRestoreDialog(
    viewModel: DialbirdStore,
    onDismiss: () -> Unit,
) {
    BackupRestoreDialog(
        onExportBackup = { includeCredentials, passphrase ->
            viewModel.exportBackupJson(includeCredentials = includeCredentials, passphrase = passphrase)
        },
        onImportBackup = { raw, passphrase ->
            viewModel.importBackupJson(raw, passphrase = passphrase)
        },
        onImportDecodedBackup = { decoded ->
            viewModel.importDecodedBackup(decoded)
        },
        onDismiss = onDismiss,
    )
}

internal class BackupClassification private constructor(
    private val input: String,
    val plaintext: Boolean,
    val sensitive: Boolean,
) {
    // The async producer can still hold the previous result after the text changes.
    fun forInput(current: String): BackupClassification? = takeIf { current === input && current.isNotBlank() }

    companion object {
        fun inspect(raw: String): BackupClassification {
            val plain = raw.isNotBlank() && ConfigBackupCodec.containsSensitiveSecrets(raw)
            return BackupClassification(raw, plain, plain || ConfigBackupCodec.isEncryptedEnvelope(raw))
        }
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackupRestoreDialog(
    onExportBackup: suspend (includeCredentials: Boolean, passphrase: String?) -> String,
    onImportBackup: suspend (rawJson: String, passphrase: String?) -> String,
    onDismiss: () -> Unit,
    rememberSaveLauncher: @Composable ((DocumentSaveOutcome) -> Unit) -> (String, String) -> Unit = { onResult ->
        rememberPlatformSaveTextDocumentLauncher(onResult)
    },
    rememberOpenLauncher: @Composable (Int, (DocumentOpenResult) -> Unit) -> (Array<String>) -> Unit = { maxBytes, onResult ->
        rememberPlatformOpenTextDocumentResultLauncher(maxBytes, onResult)
    },
    onImportDecodedBackup: (suspend (com.dialbird.app.data.config.DialbirdBackupPayload) -> String)? = null,
) {
    val scope = rememberCoroutineScope()
    val platformUi = LocalDialbirdPlatformUi.current

    var jsonText by remember { mutableStateOf("") }
    var backupPassphrase by remember { mutableStateOf("") }
    var includesCreds by remember { mutableStateOf(false) }
    var confirmShareWithCreds by remember { mutableStateOf(false) }
    var confirmCopyWithCreds by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Pair<String, String>?>(null) }
    var previewDecoded by remember { mutableStateOf<Triple<String, String?, com.dialbird.app.data.config.DialbirdBackupPayload>?>(null) }
    var restoring by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }
    val busy = restoring || exporting || previewing
    var confirmSaveWithCreds by remember { mutableStateOf(false) }
    val initialStatus = stringResource(Res.string.settings_backup_initial_status)
    val clipLabel = stringResource(Res.string.settings_backup_clip_label)
    val shareChooserTitle = stringResource(Res.string.settings_backup_share_chooser)
    val isTv = LocalIsTvDevice.current
    var statusText by remember { mutableStateOf(initialStatus) }
    val firstFocus = remember { FocusRequester() }
    val exportCredsFocus = remember { FocusRequester() }
    val previewRestoreFocus = remember { FocusRequester() }
    var pendingBusyFocus by remember { mutableStateOf<FocusRequester?>(null) }
    var wasBusy by remember { mutableStateOf(busy) }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = preview != null,
        restoreTarget = previewRestoreFocus,
        fallbackTarget = firstFocus,
        enabled = isTv && !restoring,
    )
    LaunchedEffect(busy, preview != null, isTv) {
        if (preview != null) {
            pendingBusyFocus = null
        } else if (wasBusy && !busy && isTv) {
            val target = pendingBusyFocus
            pendingBusyFocus = null
            if (target != null) {
                withFrameNanos { }
                if (!target.requestFocusSafely()) firstFocus.requestFocusSafely()
            }
        }
        wasBusy = busy
    }

    fun updateStatus(res: StringResource, vararg args: Any) {
        scope.launch {
            statusText = getString(res, *args)
        }
    }

    val classificationInput = jsonText
    val classification by produceState<BackupClassification?>(null, classificationInput) {
        value = withContext(Dispatchers.Default) { BackupClassification.inspect(classificationInput) }
    }
    val canSend = !busy && classification?.forInput(jsonText) != null

    val saveFileLauncher = rememberSaveLauncher { outcome ->
        when (outcome) {
            DocumentSaveOutcome.SAVED -> updateStatus(Res.string.settings_backup_saved_file)
            DocumentSaveOutcome.FAILED -> updateStatus(Res.string.settings_backup_write_failed)
            DocumentSaveOutcome.UNAVAILABLE -> updateStatus(Res.string.settings_backup_no_doc_saver)
            // D-39: dismissing the save dialog is not an error; leave the status untouched.
            DocumentSaveOutcome.CANCELLED -> Unit
        }
    }
    val openFileLauncher = rememberOpenLauncher(MAX_BACKUP_FILE_BYTES) { result ->
        when (result.outcome) {
            DocumentOpenOutcome.LOADED -> {
                val content = result.content
                if (content != null) {
                    jsonText = content
                    includesCreds = false
                    preview = null
                    previewDecoded = null
                    confirmShareWithCreds = false
                    confirmCopyWithCreds = false
                    confirmSaveWithCreds = false
                    updateStatus(Res.string.settings_backup_loaded_file)
                } else {
                    updateStatus(Res.string.settings_backup_read_failed)
                }
            }
            DocumentOpenOutcome.CANCELLED -> Unit
            DocumentOpenOutcome.UNAVAILABLE -> updateStatus(Res.string.settings_backup_no_doc_picker)
            DocumentOpenOutcome.FAILED -> updateStatus(Res.string.settings_backup_read_failed)
        }
    }

    AdaptiveDialogScaffold(
        secure = true,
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
                    enabled = canSend,
                ) {
                    if (!busy) {
                        val flags = classification?.forInput(jsonText) ?: return@DialbirdActionPill
                        if (flags.plaintext) {
                            confirmSaveWithCreds = false
                            updateStatus(Res.string.settings_backup_refuse_plaintext_share)
                            return@DialbirdActionPill
                        }
                        val isSensitive = flags.sensitive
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
                    enabled = canSend,
                ) {
                    if (!busy) {
                        val flags = classification?.forInput(jsonText) ?: return@DialbirdActionPill
                        if (flags.plaintext) {
                            confirmCopyWithCreds = false
                            updateStatus(Res.string.settings_backup_refuse_plaintext_share)
                            return@DialbirdActionPill
                        }
                        val isSensitive = flags.sensitive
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
                                },
                            )
                        }
                    }
                }
                if (PlatformSystemInfo.sdkInt > 0) {
                    DialbirdActionPill(
                        label = stringResource(if (confirmShareWithCreds) Res.string.settings_backup_confirm_share_creds else Res.string.settings_backup_share),
                        accentTint = if (confirmShareWithCreds) DialbirdRose else null,
                        selected = confirmShareWithCreds,
                        enabled = canSend,
                    ) {
                        if (!busy) {
                            val flags = classification?.forInput(jsonText) ?: return@DialbirdActionPill
                            if (flags.plaintext) {
                                confirmShareWithCreds = false
                                updateStatus(Res.string.settings_backup_refuse_plaintext_share)
                                return@DialbirdActionPill
                            }
                            val isSensitive = flags.sensitive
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
                    focusRequester = previewRestoreFocus,
                ) {
                    if (busy) return@DialbirdActionPill
                    val payload = jsonText.trim()
                    if (payload.isEmpty()) {
                        updateStatus(Res.string.settings_backup_paste_first)
                    } else {
                        val pass = backupPassphrase.takeIf { it.isNotEmpty() }
                        pendingBusyFocus = previewRestoreFocus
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
                                        previewDecoded = Triple(payload, pass, decoded)
                                    }
                                    .onFailure { err ->
                                        statusText = when (err) {
                                            is EncryptedBackupPassphraseRequiredException ->
                                                getString(Res.string.settings_backup_passphrase_required, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
                                            is InvalidBackupPassphraseException ->
                                                getString(Res.string.settings_backup_passphrase_invalid)
                                            is BackupValidationException -> localizeBackupValidationError(err)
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
                    pendingBusyFocus = firstFocus
                    exporting = true
                    scope.launch {
                        try {
                            runSuspendCatching { onExportBackup(false, null) }
                                .onSuccess {
                                    includesCreds = false
                                    preview = null
                                    confirmShareWithCreds = false
                                    confirmCopyWithCreds = false
                                    confirmSaveWithCreds = false
                                    jsonText = it
                                    statusText = getString(Res.string.settings_backup_exported_sanitized)
                                }
                                .onFailure { err ->
                                    statusText = if (err is BackupValidationException &&
                                        err.code == BackupValidationError.TOO_LARGE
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
                    focusRequester = exportCredsFocus,
                ) {
                    if (busy) return@DialbirdActionPill
                    val pass = backupPassphrase
                    if (pass.length < ConfigBackupCodec.MIN_PASSPHRASE_LENGTH) {
                        updateStatus(Res.string.settings_backup_passphrase_required, ConfigBackupCodec.MIN_PASSPHRASE_LENGTH)
                        return@DialbirdActionPill
                    }
                    pendingBusyFocus = exportCredsFocus
                    exporting = true
                    scope.launch {
                        try {
                            runSuspendCatching { onExportBackup(true, pass) }
                                .onSuccess {
                                    includesCreds = true
                                    preview = null
                                    confirmShareWithCreds = false
                                    confirmCopyWithCreds = false
                                    confirmSaveWithCreds = false
                                    jsonText = it
                                    statusText = getString(Res.string.settings_backup_exported_full)
                                }
                                .onFailure { err ->
                                    statusText = if (err is BackupValidationException &&
                                        err.code == BackupValidationError.TOO_LARGE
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
                        .onFailure { updateStatus(Res.string.settings_backup_no_doc_picker) }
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
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    autoCorrectEnabled = false,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            if (backupPassphrase != backupPassphrase.trim()) {
                DialbirdActionPill(
                    stringResource(Res.string.settings_backup_trim_legacy),
                    enabled = !busy,
                ) { backupPassphrase = backupPassphrase.trim() }
            }
            ClubhouseTextField(
                value = jsonText,
                onValueChange = { next ->
                    if (next.length > MAX_BACKUP_FILE_BYTES ||
                        (next.length * 3L > MAX_BACKUP_FILE_BYTES.toLong() && next.toByteArray(Charsets.UTF_8).size > MAX_BACKUP_FILE_BYTES)
                    ) {
                        updateStatus(Res.string.err_backup_too_large)
                    } else {
                        jsonText = next
                        includesCreds = false
                        preview = null
                        confirmShareWithCreds = false
                        confirmCopyWithCreds = false
                        confirmSaveWithCreds = false
                    }
                },
                enabled = !busy,
                label = { Text(stringResource(Res.string.settings_backup_json_label)) },
                singleLine = false,
                forceLtr = true,
                minLines = 3,
                maxLines = 7,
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
                val cachedDecoded = previewDecoded
                pendingBusyFocus = previewRestoreFocus
                preview = null
                previewDecoded = null
                restoring = true
                val pass = backupPassphrase.takeIf { it.isNotEmpty() }
                scope.launch {
                    try {
                        statusText = if (onImportDecodedBackup != null &&
                            cachedDecoded != null &&
                            cachedDecoded.first == raw &&
                            cachedDecoded.second == pass
                        ) {
                            onImportDecodedBackup(cachedDecoded.third)
                        } else {
                            onImportBackup(raw, pass)
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (failure: LocalizedBackupRestoreException) {
                        statusText = getString(Res.string.settings_backup_restore_failed, failure.message.orEmpty().take(160))
                    } catch (_: Exception) {
                        statusText = getString(Res.string.settings_backup_restore_failed, getString(Res.string.err_backup_restore_generic))
                    } finally {
                        restoring = false
                    }
                }
            },
            onDismiss = {
                preview = null
                previewDecoded = null
            },
        )
    }
}
