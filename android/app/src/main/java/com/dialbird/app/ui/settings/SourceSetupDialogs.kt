package com.dialbird.app.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Switch
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import com.dialbird.app.ui.AdaptiveDialog
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.BoxWithConstraints
import android.net.Uri
import android.content.Intent
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.AlertDialog
import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.res.stringResource
import com.dialbird.app.LanSetupUiState
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexBorderSubtle
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexRose
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexTextSubtle
import com.dialbird.app.ui.theme.PlexWhite
import com.dialbird.app.ui.theme.clubhouseFieldColors
import com.dialbird.app.ui.theme.isConfirmKey
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import java.util.UUID

data class SourceEditorTarget(
    val existing: PlaylistSourceEntity?,
    val presetType: SourceType,
)

data class SourceEditorDraft(
    val sourceType: SourceType,
    val classificationMode: ClassificationMode,
    val name: String,
    val nameEditedByUser: Boolean,
    val showAdvanced: Boolean,
    val priority: Int,
    val maxConnections: Int,
    val includeUnmatched: Boolean,
    val includeSportsVod: Boolean,
    val userAgent: String,
    val epgOffset: String,
    val playlistUrl: String,
    val xmltvUrl: String,
    val authHeaderName: String,
    val authHeaderValue: String,
    val portalUrl: String,
    val portalMac: String,
    val portalUser: String,
    val portalPassword: String,
    val xtreamBase: String,
    val xtreamBackup: String,
    val xtreamUser: String,
    val xtreamPass: String,
    val sharedConnectionAccount: String,
    val selectedDocument: Uri?,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SourceEditorDialog(
    target: SourceEditorTarget,
    secretStore: CredentialStore,
    onDismiss: () -> Unit,
    onSave: (PlaylistSourceEntity, SourceSecrets, (Boolean) -> Unit) -> Unit,
    initialDraft: SourceEditorDraft? = null,
    onDraftChanged: ((SourceEditorDraft) -> Unit)? = null,
) {
    val selectedTypeFocus = remember { FocusRequester() }
    val saveActionFocus = remember { FocusRequester() }
    val xtreamUserFocus = remember { FocusRequester() }
    val pasteUrlFocus = remember { FocusRequester() }
    val smartClassifierFocus = remember { FocusRequester() }
    val headerNameFocus = remember { FocusRequester() }
    val showAuthHeaderFocus = remember { FocusRequester() }
    val userAgentFocus = remember { FocusRequester() }
    val existing = target.existing
    val existingId = existing?.id
    val presetType = target.presetType
    val context = LocalContext.current
    val existingSecrets = remember(existingId) { runCatching { existing?.let { secretStore.getSecrets(it.id) } ?: SourceSecrets() }.getOrNull() }
    if (existingSecrets == null) {
        AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.source_creds_unavailable_title)) },
            text = { Text(stringResource(R.string.source_creds_unavailable_body)) },
            confirmButton = { PlexActionPill(stringResource(R.string.common_close), onClick = onDismiss) })
        return
    }
    var sourceType by remember(existingId, presetType) {
        mutableStateOf(
            initialDraft?.sourceType
                ?: existing?.let { SourceType.fromString(it.sourceType) }
                ?: presetType
        )
    }
    var classificationMode by remember(existingId, presetType) {
        mutableStateOf(
            initialDraft?.classificationMode
                ?: existing?.let { ClassificationMode.fromString(it.classificationMode) }
                ?: ClassificationMode.RAW_PROVIDER_SMART_FILTER
        )
    }
    var name by remember(existingId, presetType) {
        mutableStateOf(
            initialDraft?.name ?: existing?.name ?: defaultSourceName(context, presetType)
        )
    }
    var nameEditedByUser by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.nameEditedByUser ?: false)
    }
    var showAdvanced by remember(existingId, presetType) { mutableStateOf(initialDraft?.showAdvanced ?: false) }
    var priority by remember(existingId, presetType) { mutableIntStateOf(initialDraft?.priority ?: existing?.priority ?: 10) }
    var maxConnections by remember(existingId, presetType) {
        mutableIntStateOf(initialDraft?.maxConnections ?: existingSecrets.configuredMaxConnections ?: existing?.maxConnections ?: 1)
    }
    var includeUnmatched by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.includeUnmatched ?: existing?.includeUnmatchedGroups ?: false)
    }
    var includeSportsVod by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.includeSportsVod ?: existing?.includeSportsReplayVod ?: true)
    }
    var userAgent by remember(existingId, presetType) { mutableStateOf(initialDraft?.userAgent ?: existing?.userAgent.orEmpty()) }
    var epgOffset by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.epgOffset ?: (existing?.epgOffsetMinutes ?: 0).toString())
    }

    var playlistUrl by remember(existingId, presetType) { mutableStateOf(initialDraft?.playlistUrl ?: existingSecrets.playlistUrl) }
    var xmltvUrl by remember(existingId, presetType) { mutableStateOf(initialDraft?.xmltvUrl ?: existingSecrets.epgUrl) }
    var authHeaderName by remember(existingId, presetType) { mutableStateOf(initialDraft?.authHeaderName ?: existingSecrets.exportHeaderName) }
    var authHeaderValue by remember(existingId, presetType) { mutableStateOf(initialDraft?.authHeaderValue ?: existingSecrets.exportHeaderValue) }

    var portalUrl by remember(existingId, presetType) { mutableStateOf(initialDraft?.portalUrl ?: existingSecrets.portalUrl) }
    var portalMac by remember(existingId, presetType) { mutableStateOf(initialDraft?.portalMac ?: existingSecrets.portalMac) }
    var portalUser by remember(existingId, presetType) { mutableStateOf(initialDraft?.portalUser ?: existingSecrets.portalUser) }
    var portalPassword by remember(existingId, presetType) { mutableStateOf(initialDraft?.portalPassword ?: existingSecrets.portalPassword) }
    var xtreamBase by remember(existingId, presetType) { mutableStateOf(initialDraft?.xtreamBase ?: existingSecrets.xtreamBaseUrl) }
    var xtreamBackup by remember(existingId, presetType) { mutableStateOf(initialDraft?.xtreamBackup ?: existingSecrets.xtreamBackupBaseUrl) }
    var xtreamUser by remember(existingId, presetType) { mutableStateOf(initialDraft?.xtreamUser ?: existingSecrets.xtreamUsername) }
    var xtreamPass by remember(existingId, presetType) { mutableStateOf(initialDraft?.xtreamPass ?: existingSecrets.xtreamPassword) }
    var sharedConnectionAccount by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.sharedConnectionAccount ?: existingSecrets.sharedConnectionAccount)
    }
    var selectedDocument by remember(existingId, presetType) { mutableStateOf(initialDraft?.selectedDocument) }
    var showXtreamPass by remember(existingId, presetType) { mutableStateOf(false) }
    var showPortalPass by remember(existingId, presetType) { mutableStateOf(false) }
    var showAuthHeaderVal by remember(existingId, presetType) { mutableStateOf(false) }
    var saving by remember(existingId, presetType) { mutableStateOf(false) }
    var validationError by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    var showDiscardConfirm by remember(existingId, presetType) { mutableStateOf(false) }

    if (onDraftChanged != null) {
        val currentDraft = SourceEditorDraft(
            sourceType = sourceType,
            classificationMode = classificationMode,
            name = name,
            nameEditedByUser = nameEditedByUser,
            showAdvanced = showAdvanced,
            priority = priority,
            maxConnections = maxConnections,
            includeUnmatched = includeUnmatched,
            includeSportsVod = includeSportsVod,
            userAgent = userAgent,
            epgOffset = epgOffset,
            playlistUrl = playlistUrl,
            xmltvUrl = xmltvUrl,
            authHeaderName = authHeaderName,
            authHeaderValue = authHeaderValue,
            portalUrl = portalUrl,
            portalMac = portalMac,
            portalUser = portalUser,
            portalPassword = portalPassword,
            xtreamBase = xtreamBase,
            xtreamBackup = xtreamBackup,
            xtreamUser = xtreamUser,
            xtreamPass = xtreamPass,
            sharedConnectionAccount = sharedConnectionAccount,
            selectedDocument = selectedDocument,
        )
        LaunchedEffect(currentDraft) {
            onDraftChanged(currentDraft)
        }
    }

    val isDirty = if (existing == null) {
        nameEditedByUser ||
            playlistUrl.isNotBlank() ||
            xmltvUrl.isNotBlank() ||
            authHeaderName.isNotBlank() ||
            authHeaderValue.isNotBlank() ||
            portalUrl.isNotBlank() ||
            portalMac.isNotBlank() ||
            portalUser.isNotBlank() ||
            portalPassword.isNotBlank() ||
            xtreamBase.isNotBlank() ||
            xtreamBackup.isNotBlank() ||
            xtreamUser.isNotBlank() ||
            xtreamPass.isNotBlank() ||
            sharedConnectionAccount.isNotBlank() ||
            userAgent.isNotBlank() ||
            epgOffset.trim().let { it.isNotEmpty() && it.toIntOrNull() != 0 }
    } else {
        name != existing.name ||
            sourceType != SourceType.fromString(existing.sourceType) ||
            classificationMode != ClassificationMode.fromString(existing.classificationMode) ||
            priority != existing.priority ||
            maxConnections != (existingSecrets.configuredMaxConnections ?: existing.maxConnections) ||
            includeUnmatched != existing.includeUnmatchedGroups ||
            includeSportsVod != existing.includeSportsReplayVod ||
            userAgent != existing.userAgent ||
            (epgOffset.trim().ifEmpty { "0" }).toIntOrNull() != existing.epgOffsetMinutes ||
            playlistUrl != existingSecrets.playlistUrl ||
            xmltvUrl != existingSecrets.epgUrl ||
            authHeaderName != existingSecrets.exportHeaderName ||
            authHeaderValue != existingSecrets.exportHeaderValue ||
            portalUrl != existingSecrets.portalUrl ||
            portalMac != existingSecrets.portalMac ||
            portalUser != existingSecrets.portalUser ||
            portalPassword != existingSecrets.portalPassword ||
            xtreamBase != existingSecrets.xtreamBaseUrl ||
            xtreamBackup != existingSecrets.xtreamBackupBaseUrl ||
            xtreamUser != existingSecrets.xtreamUsername ||
            xtreamPass != existingSecrets.xtreamPassword ||
            sharedConnectionAccount != existingSecrets.sharedConnectionAccount
    }

    val requestClose = {
        if (!saving) {
            if (isDirty) showDiscardConfirm = true else onDismiss()
        }
    }

    val documentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedDocument = uri
            playlistUrl = uri.toString()
            validationError = null
        }
    }

    AdaptiveDialog(onDismissRequest = requestClose, maxWidth = 680.dp) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose { dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        val viewportWidth = maxWidth
        val viewportHeight = maxHeight
        val compactHeight = viewportHeight < 420.dp
        val fieldWidth = if (maxWidth < 480.dp || LocalDensity.current.fontScale > 1.2f) 1f else 0.48f
        val sideActions = maxHeight < 160.dp && maxWidth >= 420.dp
        val keyboard = LocalSoftwareKeyboardController.current
        val finishTyping = sideActions && WindowInsets.isImeVisible
        SourceFormLayout(
            sideActions = sideActions,
            modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(max = 900.dp).fillMaxHeight()
                .clip(RoundedCornerShape(16.dp)).background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(16.dp))
                .padding(horizontal = if (compactHeight) 12.dp else 18.dp, vertical = if (compactHeight) 4.dp else 12.dp),
        ) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (existing == null) stringResource(R.string.source_editor_add_title) else stringResource(R.string.source_editor_edit_title, existing.name),
                    color = PlexWhite,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )

                androidx.compose.runtime.LaunchedEffect(Unit) { if (context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)) selectedTypeFocus.requestFocus() }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(SourceType.XTREAM, SourceType.M3U_PLAYLIST, SourceType.STALKER).forEach { st ->
                        val lbl = stringResource(DialbirdStringMappers.sourceTypeLabelRes(st))
                        PlexActionPill(lbl, selected = sourceType == st, focusRequester = if (sourceType == st) selectedTypeFocus else null) {
                            sourceType = st
                            if (existing == null && !nameEditedByUser) {
                                name = defaultSourceName(context, st)
                            }
                        }
                    }
                }

                SourceTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        nameEditedByUser = true
                    },
                    label = { Text(stringResource(R.string.source_field_display_name), color = PlexTextMuted, fontSize = 12.sp) },
                    singleLine = true,
                    colors = editorFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .followEditorFocus(viewportWidth, viewportHeight)
                        .then(
                            if (sourceType == SourceType.M3U_PLAYLIST) {
                                Modifier.focusProperties { down = pasteUrlFocus }
                            } else {
                                Modifier
                            }
                        ),
                )

                if (sourceType == SourceType.XTREAM) {
                    SourceTextField(
                        value = xtreamBase,
                        onValueChange = { xtreamBase = it },
                        label = { Text(stringResource(R.string.source_field_server_url), color = PlexTextMuted, fontSize = 12.sp) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        forceLtr = true,
                        colors = editorFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .followEditorFocus(viewportWidth, viewportHeight)
                            .focusProperties { down = xtreamUserFocus },
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SourceTextField(
                            value = xtreamUser,
                            onValueChange = { xtreamUser = it },
                            label = { Text(stringResource(R.string.source_field_username), color = PlexTextMuted, fontSize = 12.sp) },
                            singleLine = true,
                            forceLtr = true,
                            colors = editorFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth(fieldWidth)
                                .focusRequester(xtreamUserFocus)
                                .followEditorFocus(viewportWidth, viewportHeight),
                        )
                        SourceTextField(
                            value = xtreamPass,
                            onValueChange = { xtreamPass = it },
                            label = { Text(stringResource(R.string.source_field_password), color = PlexTextMuted, fontSize = 12.sp) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine = true,
                            forceLtr = true,
                            visualTransformation = if (showXtreamPass) VisualTransformation.None else PasswordVisualTransformation(),
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
                        )
                    }
                    PlexActionPill(
                        label = stringResource(if (showXtreamPass) R.string.source_hide_password else R.string.source_show_password),
                        selected = showXtreamPass,
                    ) { showXtreamPass = !showXtreamPass }
                    SourceTextField(
                        value = xtreamBackup,
                        onValueChange = { xtreamBackup = it },
                        label = { Text(stringResource(R.string.source_field_backup_dns), color = PlexTextMuted, fontSize = 12.sp) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        forceLtr = true,
                        colors = editorFieldColors(),
                        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                    )
                    SourceTextField(
                        value = xmltvUrl,
                        onValueChange = { xmltvUrl = it },
                        label = { Text(stringResource(R.string.source_field_custom_xmltv), color = PlexTextMuted, fontSize = 12.sp) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        forceLtr = true,
                        colors = editorFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .followEditorFocus(viewportWidth, viewportHeight)
                            .focusProperties { down = smartClassifierFocus },
                    )
                } else if (sourceType == SourceType.STALKER) {
                    val field = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight)
                    SourceTextField(portalUrl, { portalUrl = it }, modifier = field, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), forceLtr = true,
                        label = { Text(stringResource(R.string.source_field_portal_url)) }, colors = editorFieldColors())
                    SourceTextField(portalMac, { portalMac = it }, modifier = field, singleLine = true, forceLtr = true,
                        label = { Text(stringResource(R.string.source_field_portal_mac)) }, placeholder = { Text(stringResource(R.string.source_mac_placeholder)) }, colors = editorFieldColors())
                    SourceTextField(portalUser, { portalUser = it }, modifier = field, singleLine = true, forceLtr = true,
                        label = { Text(stringResource(R.string.source_field_portal_user)) }, colors = editorFieldColors())
                    SourceTextField(portalPassword, { portalPassword = it }, modifier = field, singleLine = true, forceLtr = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = if (showPortalPass) VisualTransformation.None else PasswordVisualTransformation(),
                        label = { Text(stringResource(R.string.source_field_portal_password)) }, colors = editorFieldColors())
                    PlexActionPill(
                        label = stringResource(if (showPortalPass) R.string.source_hide_portal_password else R.string.source_show_portal_password),
                        selected = showPortalPass,
                    ) { showPortalPass = !showPortalPass }
                    SourceTextField(xmltvUrl, { xmltvUrl = it },
                        modifier = field.focusProperties { down = smartClassifierFocus },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), forceLtr = true,
                        label = { Text(stringResource(R.string.source_field_xmltv_override)) }, colors = editorFieldColors())
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PlexActionPill(stringResource(R.string.source_paste_url), focusRequester = pasteUrlFocus) {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val pasted = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim()
                            if (pasted.isNullOrBlank()) validationError = AppLocaleContext.wrap(context).getString(R.string.source_err_copy_url_first)
                            else { playlistUrl = pasted; validationError = null }
                        }
                        PlexActionPill(stringResource(R.string.source_open_playlist_file)) { documentPicker.launch(arrayOf("*/*")) }
                    }
                    SourceTextField(
                        value = playlistUrl,
                        onValueChange = { playlistUrl = it },
                        label = { Text(stringResource(R.string.source_field_playlist_url), color = PlexTextMuted, fontSize = 12.sp) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        forceLtr = true,
                        colors = editorFieldColors(),
                        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                    )
                    SourceTextField(
                        value = xmltvUrl,
                        onValueChange = { xmltvUrl = it },
                        label = { Text(stringResource(R.string.source_field_guide_url), color = PlexTextMuted, fontSize = 12.sp) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        forceLtr = true,
                        colors = editorFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .followEditorFocus(viewportWidth, viewportHeight)
                            .focusProperties { down = smartClassifierFocus },
                    )

                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.source_channel_organization), color = PlexTextMuted, fontSize = 12.sp)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PlexActionPill(
                            stringResource(R.string.source_mode_smart_classifier),
                            selected = classificationMode == ClassificationMode.RAW_PROVIDER_SMART_FILTER,
                            focusRequester = smartClassifierFocus,
                        ) { classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER }
                        PlexActionPill(
                            stringResource(R.string.source_keep_playlist_groups),
                            selected = classificationMode == ClassificationMode.CURATED_PASSTHROUGH,
                        ) {
                            classificationMode = ClassificationMode.CURATED_PASSTHROUGH
                        }
                    }
                }

                if (classificationMode == ClassificationMode.RAW_PROVIDER_SMART_FILTER) SettingsDialogToggleRow(
                    title = stringResource(R.string.source_other_groups_title),
                    subtitle = stringResource(R.string.source_other_groups_sub),
                    checked = includeUnmatched,
                ) { includeUnmatched = it }

                SettingsDialogToggleRow(
                    title = stringResource(R.string.source_sports_replays_title),
                    subtitle = stringResource(
                        if (sourceType != SourceType.M3U_PLAYLIST) R.string.source_sports_replays_provider_sub
                        else R.string.source_sports_replays_m3u_sub
                    ),
                    checked = includeSportsVod,
                ) { includeSportsVod = it }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.source_max_streams_title), color = PlexTextMuted, fontSize = 12.sp)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                (1..5).forEach { c ->
                                    PlexActionPill("${c}x", selected = maxConnections == c) { maxConnections = c }
                                }
                            }
                            if (maxConnections >= 5) {
                                Text(stringResource(R.string.source_max_streams_5x_note), color = PlexTextMuted, fontSize = 12.sp)
                            }
                        }
                PlexActionPill(
                    label = stringResource(if (showAdvanced) R.string.source_hide_advanced else R.string.source_show_advanced),
                    modifier = if (!showAdvanced) Modifier.focusProperties { down = saveActionFocus } else Modifier,
                ) { showAdvanced = !showAdvanced }
                if (showAdvanced) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(stringResource(R.string.source_priority_title), color = PlexTextMuted, fontSize = 12.sp)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                listOf(0, 10, 20, 30).forEach { p ->
                                    PlexActionPill("$p", selected = priority == p) { priority = p }
                                }
                            }
                        }

                    }
                    SourceTextField(
                        value = sharedConnectionAccount,
                        onValueChange = { sharedConnectionAccount = it },
                        label = { Text(stringResource(R.string.source_shared_conn_label)) },
                        supportingText = { Text(stringResource(R.string.source_shared_conn_hint)) },
                        singleLine = true, colors = editorFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .followEditorFocus(viewportWidth, viewportHeight)
                            .focusProperties {
                                down = if (sourceType == SourceType.M3U_PLAYLIST) headerNameFocus else userAgentFocus
                            },
                    )
                    if (sourceType == SourceType.M3U_PLAYLIST) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SourceTextField(
                                value = authHeaderName,
                                onValueChange = { authHeaderName = it },
                                label = { Text(stringResource(R.string.source_header_name_label), color = PlexTextMuted, fontSize = 12.sp) },
                                singleLine = true,
                                forceLtr = true,
                                colors = editorFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth(fieldWidth)
                                    .focusRequester(headerNameFocus)
                                    .followEditorFocus(viewportWidth, viewportHeight)
                                    .focusProperties { down = showAuthHeaderFocus },
                            )
                            SourceTextField(
                                value = authHeaderValue,
                                onValueChange = { authHeaderValue = it },
                                label = { Text(stringResource(R.string.source_header_value_label), color = PlexTextMuted, fontSize = 12.sp) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                singleLine = true,
                                forceLtr = true,
                                visualTransformation = if (showAuthHeaderVal) VisualTransformation.None else PasswordVisualTransformation(),
                                colors = editorFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth(fieldWidth)
                                    .followEditorFocus(viewportWidth, viewportHeight)
                                    .focusProperties { down = showAuthHeaderFocus },
                            )
                        }
                        PlexActionPill(
                            label = stringResource(if (showAuthHeaderVal) R.string.source_hide_header_value else R.string.source_show_header_value),
                            selected = showAuthHeaderVal,
                            focusRequester = showAuthHeaderFocus,
                            modifier = Modifier.focusProperties { down = userAgentFocus },
                        ) { showAuthHeaderVal = !showAuthHeaderVal }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SourceTextField(
                            value = userAgent,
                            onValueChange = { userAgent = it },
                            label = { Text(stringResource(R.string.source_ua_override_label), color = PlexTextMuted, fontSize = 12.sp) },
                            singleLine = true,
                            forceLtr = true,
                            colors = editorFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth(fieldWidth)
                                .focusRequester(userAgentFocus)
                                .followEditorFocus(viewportWidth, viewportHeight)
                                .focusProperties { down = saveActionFocus },
                        )
                        SourceTextField(
                            value = epgOffset,
                            onValueChange = { epgOffset = it },
                            label = { Text(stringResource(R.string.source_epg_offset_label), color = PlexTextMuted, fontSize = 12.sp) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            forceLtr = true,
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight)
                                .focusProperties { down = saveActionFocus },
                        )
                    }
                }
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val hasCleartextHttp = when (sourceType) {
                    SourceType.M3U_PLAYLIST -> listOf(playlistUrl, xmltvUrl).any { it.trim().startsWith("http://", ignoreCase = true) }
                    SourceType.XTREAM, SourceType.STALKER -> xmltvUrl.trim().startsWith("http://", ignoreCase = true)
                }
                if (!sideActions && hasCleartextHttp) {
                    Text(
                        stringResource(R.string.source_http_warning),
                        color = com.dialbird.app.ui.theme.PlexAccentText, fontSize = 13.sp,
                    )
                }
                if (!sideActions) validationError?.let { err ->
                    Text(err, color = PlexRose, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    PlexActionPill(stringResource(R.string.common_cancel), enabled = !saving, onClick = requestClose)
                    PlexActionPill(
                        label = stringResource(
                            when {
                                saving -> R.string.source_saving
                                finishTyping -> R.string.common_done
                                sideActions -> R.string.common_save
                                else -> R.string.source_save_and_sync
                            }
                        ),
                        selected = true,
                        accentTint = PlexGold,
                        enabled = !saving,
                        focusRequester = saveActionFocus,
                    ) {
                        if (saving) return@PlexActionPill
                        if (finishTyping) { keyboard?.hide(); return@PlexActionPill }
                        val loc = AppLocaleContext.wrap(context)
                        val trimmedName = name.trim()
                        if (trimmedName.isEmpty()) {
                            validationError = loc.getString(R.string.source_err_enter_name)
                            return@PlexActionPill
                        }
                        if (sourceType == SourceType.XTREAM) {
                            val base = xtreamBase.trim()
                            if (!StreamUrlResolver.isCredentialSafeTransport(base, credentialed = true) || !StreamUrlResolver.isSafeHttpUrl(base) || xtreamUser.isBlank() || xtreamPass.isBlank()) {
                                validationError = loc.getString(R.string.source_err_xtream_fields)
                                return@PlexActionPill
                            }
                            val backupNorm = StreamUrlResolver.normalizeXtreamBaseUrl(xtreamBackup)
                            if (xtreamBackup.isNotBlank() && (!StreamUrlResolver.isCredentialSafeTransport(backupNorm, credentialed = true) || !StreamUrlResolver.isSafeHttpUrl(backupNorm))) {
                                validationError = loc.getString(R.string.source_err_xtream_backup)
                                return@PlexActionPill
                            }
                            if (xmltvUrl.isNotBlank() && (!StreamUrlResolver.isSafeHttpUrl(xmltvUrl.trim()) ||
                                    !StreamUrlResolver.isCredentialSafeTransport(xmltvUrl.trim(), credentialed = false))) {
                                validationError = loc.getString(R.string.source_err_xmltv_https)
                                return@PlexActionPill
                            }
                        } else if (sourceType == SourceType.STALKER) {
                            if (runCatching { StalkerPortal.endpoints(portalUrl) }.isFailure || !StalkerPortal.validMac(portalMac.trim())) {
                                validationError = loc.getString(R.string.source_err_stalker_fields)
                                return@PlexActionPill
                            }
                            if (portalUser.isBlank() != portalPassword.isBlank() || (xmltvUrl.isNotBlank() &&
                                    (!StreamUrlResolver.isSafeHttpUrl(xmltvUrl.trim()) ||
                                        !StreamUrlResolver.isCredentialSafeTransport(xmltvUrl.trim(), credentialed = false)))) {
                                validationError = loc.getString(R.string.source_err_stalker_optional)
                                return@PlexActionPill
                            }
                        } else {
                            val localDocument = selectedDocument?.toString() == playlistUrl.trim() || context.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri.toString() == playlistUrl.trim() }
                            if (!localDocument && !StreamUrlResolver.isSafeHttpUrl(playlistUrl.trim())) {
                                validationError = loc.getString(R.string.source_err_m3u_url)
                                return@PlexActionPill
                            }
                            if (xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(xmltvUrl.trim())) {
                                validationError = loc.getString(R.string.source_err_xmltv_http)
                                return@PlexActionPill
                            }
                            val sanitizedHeaderVal = StreamUrlResolver.sanitizeHeaderValue(authHeaderValue)
                            if (authHeaderValue.isNotBlank() && sanitizedHeaderVal.isEmpty()) {
                                validationError = loc.getString(R.string.source_err_header_value)
                                return@PlexActionPill
                            }
                            val remoteInputs = listOfNotNull(playlistUrl.trim().takeUnless { localDocument }, xmltvUrl.trim().takeIf { it.isNotEmpty() })
                            if (remoteInputs.any { !StreamUrlResolver.isCredentialSafeTransport(it, credentialed = sanitizedHeaderVal.isNotBlank()) }) {
                                validationError = loc.getString(R.string.source_err_https_creds)
                                return@PlexActionPill
                            }
                            if (authHeaderName.isNotBlank() && !StreamUrlResolver.isValidCustomHeaderName(authHeaderName.trim())) {
                                validationError = loc.getString(R.string.source_err_header_name)
                                return@PlexActionPill
                            }
                        }
                        val trimmedOffset = epgOffset.trim()
                        val parsedOffset = if (trimmedOffset.isEmpty()) 0 else trimmedOffset.toIntOrNull()
                        if (parsedOffset == null || parsedOffset !in -720..720) {
                            validationError = loc.getString(R.string.source_err_epg_offset)
                            return@PlexActionPill
                        }
                        val clampedOffset = parsedOffset
                        if (sourceType == SourceType.M3U_PLAYLIST && selectedDocument?.toString() == playlistUrl.trim()) {
                            val uri = selectedDocument ?: return@PlexActionPill
                            if (runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isFailure) {
                                validationError = loc.getString(R.string.source_err_doc_permission)
                                return@PlexActionPill
                            }
                        }
                        val id = existing?.id ?: "src_${UUID.randomUUID().toString().take(8)}"
                        val entity = PlaylistSourceEntity(
                            id = id,
                            name = trimmedName,
                            sourceType = sourceType.name,
                            classificationMode = classificationMode.name,
                            priority = priority,
                            maxConnections = maxConnections,
                            includeUnmatchedGroups = includeUnmatched,
                            includeSportsReplayVod = includeSportsVod,
                            userAgent = userAgent.trim(),
                            epgOffsetMinutes = clampedOffset,
                            enabled = existing?.enabled ?: true,
                        )
                        val secrets = SourceSecrets(
                            portalUrl = portalUrl.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                            portalMac = portalMac.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                            portalUser = portalUser.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                            portalPassword = portalPassword.takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                            sharedConnectionAccount = sharedConnectionAccount.trim(),
                            configuredMaxConnections = maxConnections,
                            playlistUrl = playlistUrl.trim().takeIf { sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                            epgUrl = xmltvUrl.trim(),
                            xtreamBaseUrl = StreamUrlResolver.normalizeXtreamBaseUrl(xtreamBase).takeIf { sourceType == SourceType.XTREAM }.orEmpty(),
                            xtreamBackupBaseUrl = StreamUrlResolver.normalizeXtreamBaseUrl(xtreamBackup).takeIf { sourceType == SourceType.XTREAM }.orEmpty(),
                            xtreamUsername = xtreamUser.trim().takeIf { sourceType == SourceType.XTREAM }.orEmpty(),
                            xtreamPassword = xtreamPass.takeIf { sourceType == SourceType.XTREAM }.orEmpty(),
                            exportHeaderName = authHeaderName.trim().takeIf { sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                            exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(authHeaderValue).takeIf { sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                        )
                        saving = true
                        onSave(entity, secrets) { success ->
                            saving = false
                            if (success) onDismiss() else validationError = loc.getString(R.string.source_err_save_failed)
                        }
                    }
                }
            }
        }
    }
    if (showDiscardConfirm) {
        AlertDialog(
            onDismissRequest = { showDiscardConfirm = false },
            title = { Text(stringResource(R.string.source_discard_title)) },
            text = { Text(stringResource(R.string.source_discard_body)) },
            dismissButton = { PlexActionPill(stringResource(R.string.source_keep_editing), selected = true) { showDiscardConfirm = false } },
            confirmButton = {
                PlexActionPill(stringResource(R.string.source_discard), accentTint = PlexRose) {
                    showDiscardConfirm = false
                    onDismiss()
                }
            },
        )
    }
}

@Composable
private fun SourceTextField(
    value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier,
    singleLine: Boolean = true, label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null, supportingText: @Composable (() -> Unit)? = null,
    colors: androidx.compose.material3.TextFieldColors = editorFieldColors(),
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    forceLtr: Boolean = false,
) {
    ClubhouseTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        singleLine = singleLine,
        label = label,
        placeholder = placeholder,
        supportingText = supportingText,
        colors = colors,
        keyboardOptions = keyboardOptions,
        visualTransformation = visualTransformation,
        forceLtr = forceLtr,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.followEditorFocus(width: Dp, height: Dp): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(focused, width, height) {
        if (focused) {
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    return this.bringIntoViewRequester(requester).onFocusChanged { focused = it.hasFocus }
}

// Keep the same field composition during rotation so the focused editor and IME survive.
@Composable
private fun SourceFormLayout(sideActions: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    Layout(modifier = modifier, content = content) { children, bounds ->
        val width = bounds.maxWidth
        val height = bounds.maxHeight
        val gap = 8.dp.roundToPx()
        val actionWidth = if (sideActions) (width / 3).coerceAtLeast(1) else width
        val actions = children[1].measure(Constraints(minWidth = actionWidth, maxWidth = actionWidth, maxHeight = height))
        val bodyWidth = if (sideActions) (width - actions.width - gap).coerceAtLeast(0) else width
        val bodyHeight = if (sideActions) height else (height - actions.height - gap).coerceAtLeast(0)
        val fields = children[0].measure(Constraints.fixed(bodyWidth, bodyHeight))
        layout(width, height) {
            fields.placeRelative(0, 0)
            if (sideActions) actions.placeRelative(width - actions.width, (height - actions.height) / 2)
            else actions.placeRelative(0, height - actions.height)
        }
    }
}

@Composable
fun LanSetupModal(
    lanSetup: LanSetupUiState,
    onDismiss: () -> Unit,
) {
    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 720.dp) {
        val shortWide = maxHeight < 480.dp && maxWidth >= 480.dp
        Column(
            Modifier.widthIn(max = if (shortWide) 720.dp else 520.dp).fillMaxWidth()
                .clip(RoundedCornerShape(18.dp)).background(PlexCardSurface)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(18.dp))
                .padding(if (shortWide) 10.dp else 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.source_lan_title), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.source_lan_pin, lanSetup.pin), color = PlexGold, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            val setupQrDesc = stringResource(R.string.a11y_setup_qr)
            val qrImage: @Composable () -> Unit = {
                lanSetup.qrBitmap?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(), contentDescription = setupQrDesc,
                        modifier = Modifier.size(if (shortWide) 154.dp else 200.dp)
                            .background(Color.White).padding(8.dp),
                    )
                }
            }
            val verification: @Composable () -> Unit = {
                Text(lanSetup.url, color = PlexGold, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(
                    stringResource(R.string.source_lan_instructions),
                    color = PlexTextMuted, fontSize = 13.sp,
                )
                Text(lanSetup.certificateFingerprint, color = PlexWhite, fontSize = 13.sp)
            }
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (shortWide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        qrImage()
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) { verification() }
                    }
                } else {
                    qrImage()
                    verification()
                }
            }
            PlexActionPill(stringResource(R.string.source_lan_done_stop), selected = true, onClick = onDismiss)
        }
    }
}

@Composable
private fun SettingsDialogToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var okArmed by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) com.dialbird.app.ui.theme.PlexCardSurfaceFocused else PlexCardSurface)
            .border(if (focused) 2.dp else 1.dp, if (focused) com.dialbird.app.ui.theme.ClubhouseFocus else PlexBorderSubtle, RoundedCornerShape(10.dp))
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) okArmed = false
            }
            .onKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                if (!isConfirmKey(native.keyCode)) return@onKeyEvent false
                when (native.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (native.repeatCount == 0) okArmed = true
                        true
                    }
                    KeyEvent.ACTION_UP -> {
                        if (okArmed) {
                            okArmed = false
                            onToggle(!checked)
                        }
                        true
                    }
                    else -> false
                }
            }
            .toggleable(value = checked, role = Role.Switch, onValueChange = onToggle)
            .heightIn(min = 48.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = PlexWhite, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = PlexTextMuted, fontSize = 13.sp, lineHeight = 20.sp)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
fun editorFieldColors() = clubhouseFieldColors()

private fun defaultSourceName(context: Context, type: SourceType): String {
    val resId = when (type) {
        SourceType.STALKER -> R.string.source_default_name_stalker
        SourceType.XTREAM -> R.string.source_default_name_xtream
        SourceType.M3U_PLAYLIST -> R.string.source_default_name_m3u
    }
    return AppLocaleContext.wrap(context).getString(resId)
}
