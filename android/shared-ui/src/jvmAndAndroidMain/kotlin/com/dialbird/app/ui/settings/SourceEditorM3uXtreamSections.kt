package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceEditorXtreamSection(
    form: SourceEditorFormState,
    focus: SourceEditorFocusRequesters,
    existing: PlaylistSourceEntity?,
    canPasteXtream: Boolean,
    fieldsEnabled: Boolean,
    isTvEditor: Boolean,
    fieldWidth: Float,
    viewportWidth: Dp,
    viewportHeight: Dp,
    platformUi: PlatformUiBridge,
) {
    val hasExisting = existing != null
    if (!hasExisting) {
        val copyFirst = stringResource(Res.string.source_err_copy_url_first)
        val invalidOrder = stringResource(Res.string.source_err_xtream_fields)
        var pasteError by remember(canPasteXtream) { mutableStateOf<String?>(null) }
        DialbirdActionPill(
            stringResource(Res.string.source_paste_url),
            enabled = canPasteXtream,
            focusRequester = focus.pasteUrlFocus,
        ) {
            val text = runCatching { platformUi.readClipboardText() }.getOrDefault("")
            val setup = parseXtreamSetup(text)
            form.validationError = null
            if (setup == null) {
                pasteError = if (text.isBlank()) copyFirst else invalidOrder
            } else {
                form.showXtreamPass = false
                form.xtreamBase = setup.server
                form.xtreamUser = setup.username
                form.xtreamPass = setup.password
                form.xtreamBackup = setup.backup
                form.xtreamMirrors = formatXtreamMirrorInputs(setup.backup, setup.fallbacks)
                form.xtreamMirrorsEditedByUser = false
                if (isTvEditor) runCatching { focus.xtreamServerFocus.requestFocus() }
            }
        }
        pasteError?.let { error ->
            Text(error, color = DialbirdRose, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
    SourceTextField(
        value = form.xtreamBase,
        onValueChange = {
            form.xtreamBase = it
            form.maybeClearUneditedXtreamMirrors(hasExisting)
        },
        enabled = fieldsEnabled,
        label = { Text(stringResource(Res.string.source_field_server_url)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        singleLine = true,
        forceLtr = true,
        colors = editorFieldColors(),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focus.xtreamServerFocus)
            .followEditorFocus(viewportWidth, viewportHeight)
            .focusProperties { down = focus.xtreamUserFocus },
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SourceTextField(
            value = form.xtreamUser,
            onValueChange = {
                form.xtreamUser = it
                form.maybeClearUneditedXtreamMirrors(hasExisting)
            },
            enabled = fieldsEnabled,
            label = { Text(stringResource(Res.string.source_field_username)) },
            singleLine = true,
            forceLtr = true,
            colors = editorFieldColors(),
            modifier = Modifier
                .fillMaxWidth(fieldWidth)
                .focusRequester(focus.xtreamUserFocus)
                .followEditorFocus(viewportWidth, viewportHeight),
        )
        SourceTextField(
            value = form.xtreamPass,
            onValueChange = {
                form.xtreamPass = it
                form.maybeClearUneditedXtreamMirrors(hasExisting)
            },
            enabled = fieldsEnabled,
            label = { Text(stringResource(Res.string.source_field_password)) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
            singleLine = true,
            forceLtr = true,
            visualTransformation = if (form.showXtreamPass) VisualTransformation.None else PasswordVisualTransformation(),
            colors = editorFieldColors(),
            modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
        )
    }
    DialbirdActionPill(
        label = stringResource(if (form.showXtreamPass) Res.string.source_hide_password else Res.string.source_show_password),
        selected = form.showXtreamPass,
        enabled = fieldsEnabled,
    ) { form.showXtreamPass = !form.showXtreamPass }
    SourceTextField(
        value = form.xtreamMirrors,
        onValueChange = {
            form.xtreamMirrors = it
            form.xtreamMirrorsEditedByUser = true
            form.xtreamBackup = parseXtreamMirrorInputs(it).firstOrNull().orEmpty()
        },
        enabled = fieldsEnabled,
        label = { Text(stringResource(Res.string.source_field_backup_dns)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        singleLine = true,
        forceLtr = true,
        colors = editorFieldColors(),
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
    )
    SourceTextField(
        value = form.xmltvUrl,
        rejection = form.errorFor(Res.string.source_err_xmltv_http),
        onValueChange = { form.xmltvUrl = it },
        enabled = fieldsEnabled,
        label = { Text(stringResource(Res.string.source_field_custom_xmltv)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        singleLine = true,
        forceLtr = true,
        colors = editorFieldColors(),
        modifier = Modifier
            .fillMaxWidth()
            .followEditorFocus(viewportWidth, viewportHeight)
            .focusProperties { down = focus.smartClassifierFocus },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceEditorM3uSection(
    form: SourceEditorFormState,
    focus: SourceEditorFocusRequesters,
    fieldsEnabled: Boolean,
    allowPlaylistLan: Boolean,
    onAllowPlaylistLanChange: (Boolean) -> Unit,
    viewportWidth: Dp,
    viewportHeight: Dp,
    platformUi: PlatformUiBridge,
    onOpenDocumentPicker: () -> Unit,
) {
    val copyUrlFirstErr = stringResource(Res.string.source_err_copy_url_first)
    val openDocErr = stringResource(Res.string.err_source_save_failed)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DialbirdActionPill(
            stringResource(Res.string.source_paste_url),
            enabled = fieldsEnabled,
            focusRequester = focus.pasteUrlFocus,
        ) {
            val pasted = runCatching { platformUi.readClipboardText() }.getOrDefault("").trim()
            if (pasted.isEmpty()) {
                form.validationError = copyUrlFirstErr
            } else {
                form.playlistUrl = pasted
                form.validationError = null
            }
        }
        DialbirdActionPill(stringResource(Res.string.source_open_playlist_file), enabled = fieldsEnabled) {
            runCatching { onOpenDocumentPicker() }
                .onFailure { form.validationError = openDocErr }
        }
    }
    val reference = form.playlistUrl.trim()
    if (LocalPlaylistReference.isLocal(reference)) {
        val picked = form.selectedDocument == reference
        var documentName by remember(reference, picked) { mutableStateOf<String?>(null) }
        LaunchedEffect(reference, picked, platformUi) {
            if (!LocalPlaylistReference.isContentUri(reference)) return@LaunchedEffect
            // Do not query arbitrary providers as the user types an address.
            documentName = withContext(Dispatchers.IO) {
                if (picked || platformUi.hasPersistedReadPermission(reference)) {
                    platformUi.playlistDocumentName(reference)?.trim()?.takeIf { it.isNotEmpty() }
                } else null
            }
        }
        SettingToggleRow(
            title = stringResource(Res.string.source_allow_private_lan_playlist),
            subtitle = documentName ?: if (LocalPlaylistReference.isFileReference(reference)) {
                reference.substringAfterLast('/').substringAfterLast('\\')
            } else {
                stringResource(Res.string.source_default_name_m3u)
            },
            checked = allowPlaylistLan,
            enabled = fieldsEnabled,
            handleTvConfirmKey = true,
            onCheckedChange = onAllowPlaylistLanChange,
        )
    }
    SourceTextField(
        value = form.playlistUrl,
        rejection = form.errorFor(Res.string.source_err_m3u_url) ?: form.errorFor(Res.string.source_err_doc_permission),
        onValueChange = { form.playlistUrl = it },
        enabled = fieldsEnabled,
        label = { Text(stringResource(Res.string.source_field_playlist_url)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        singleLine = true,
        forceLtr = true,
        colors = editorFieldColors(),
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
    )
    SourceTextField(
        value = form.xmltvUrl,
        rejection = form.errorFor(Res.string.source_err_xmltv_http),
        onValueChange = { form.xmltvUrl = it },
        enabled = fieldsEnabled,
        label = { Text(stringResource(Res.string.source_field_guide_url)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        singleLine = true,
        forceLtr = true,
        colors = editorFieldColors(),
        modifier = Modifier
            .fillMaxWidth()
            .followEditorFocus(viewportWidth, viewportHeight)
            .focusProperties { down = focus.smartClassifierFocus },
    )
}

internal fun validateXtreamSourceInputs(form: SourceEditorFormState): StringResource? {
    val base = StreamUrlResolver.normalizeXtreamBaseUrl(form.xtreamBase)
    if (!StreamUrlResolver.isSafeHttpUrl(base) || form.xtreamUser.isBlank() || form.xtreamPass.isBlank()) {
        return Res.string.source_err_xtream_fields
    }
    val strictHttps = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
    if (strictHttps && !base.startsWith("https://", ignoreCase = true)) {
        return Res.string.err_provider_requires_https
    }
    val mirrorCandidates = parseXtreamMirrorInputs(form.xtreamMirrors)
    if (mirrorCandidates.any { !StreamUrlResolver.isSafeHttpUrl(it) }) {
        return Res.string.source_err_xtream_backup
    }
    if (strictHttps && mirrorCandidates.any { !it.startsWith("https://", ignoreCase = true) }) {
        return Res.string.err_provider_requires_https
    }
    if (form.xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(form.xmltvUrl.trim())) {
        return Res.string.source_err_xmltv_http
    }
    return null
}

internal suspend fun validateM3uSourceInputs(
    form: SourceEditorFormState,
    platformUi: PlatformUiBridge,
): StringResource? {
    val playlistRef = form.playlistUrl.trim()
    val localDocument = form.selectedDocument == playlistRef ||
        withContext(Dispatchers.IO) { platformUi.hasPersistedReadPermission(playlistRef) }
    if (!localDocument && !StreamUrlResolver.isSafeHttpUrl(playlistRef)) {
        return Res.string.source_err_m3u_url
    }
    if (form.xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(form.xmltvUrl.trim())) {
        return Res.string.source_err_xmltv_http
    }
    val sanitizedHeaderVal = StreamUrlResolver.sanitizeHeaderValue(form.authHeaderValue)
    if (form.authHeaderValue.isNotBlank() && sanitizedHeaderVal.isEmpty()) {
        return Res.string.source_err_header_value
    }
    if (form.authHeaderName.isNotBlank() && !StreamUrlResolver.isValidCustomHeaderName(form.authHeaderName.trim())) {
        return Res.string.source_err_header_name
    }
    return null
}

internal suspend fun takeM3uDocumentPermissionIfNeeded(
    form: SourceEditorFormState,
    platformUi: PlatformUiBridge,
): StringResource? {
    val trimmedPlaylistRef = form.playlistUrl.trim()
    val chosenDocument = when {
        form.sourceType != SourceType.M3U_PLAYLIST -> null
        form.selectedDocument == trimmedPlaylistRef -> form.selectedDocument
        LocalPlaylistReference.isFileReference(trimmedPlaylistRef) -> trimmedPlaylistRef
        else -> null
    }
    if (chosenDocument != null) {
        val docUri: String = chosenDocument
        if (!withContext(Dispatchers.IO) { platformUi.takePersistableReadPermission(docUri) }) {
            return Res.string.source_err_doc_permission
        }
    }
    return null
}

internal fun resolveXtreamMirrorsForSave(
    form: SourceEditorFormState,
    hasExistingSource: Boolean,
): List<String> {
    if (form.sourceType != SourceType.XTREAM) return emptyList()
    return if (shouldAutoClearUneditedXtreamMirrors(
            hasExistingSource = hasExistingSource,
            xtreamMirrorsEditedByUser = form.xtreamMirrorsEditedByUser,
            savedPrimaryUrl = form.savedPrimaryNorm,
            savedUsername = form.savedXtreamUserNorm,
            savedPassword = form.savedXtreamPass,
            nextPrimaryUrl = form.xtreamBase,
            nextUsername = form.xtreamUser,
            nextPassword = form.xtreamPass,
        )
    ) {
        emptyList()
    } else {
        resolveCleanXtreamMirrorsForSave(form.xtreamMirrors, form.xtreamBase)
    }
}
