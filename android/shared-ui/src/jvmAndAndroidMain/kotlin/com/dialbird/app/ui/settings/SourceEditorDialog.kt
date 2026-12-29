package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.mapping.SourceFilterDsl
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberPlatformOpenDocumentUriLauncher
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.toKotlinTimeZone
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SourceEditorDialog(
    target: SourceEditorTarget,
    secretStore: SourceSecretProvider,
    onDismiss: () -> Unit,
    onSave: (source: PlaylistSourceEntity, secrets: SourceSecrets, filterExpression: String, onSaved: (Boolean) -> Unit) -> Unit,
    onLoadDraftGroups: suspend (PlaylistSourceEntity, SourceSecrets) -> List<SourceGroupSummary>,
    onDiscoverHdHomeRun: (suspend () -> List<DiscoveredHdHomeRunTuner>)? = null,
    onTestDispatcharr: (suspend (url: String, profile: String, user: String, pass: String, apiUser: String, apiPass: String, apiToken: String) -> DispatcharrProbeResult)? = null,
    onDiscoverDispatcharr: (suspend () -> List<DiscoveredDispatcharr>)? = null,
    onProbeHdHomeRun: (suspend (String) -> HdHomeRunDiscoverInfo?)? = null,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    initialCatchupOffsetMinutes: Int = 0,
    initialFilterExpression: String = "",
    onCatchupOffsetSaved: (String, Int) -> Unit,
) {
    val focus = remember { SourceEditorFocusRequesters() }
    val existing = target.existing
    val existingId = existing?.id
    val presetType = target.presetType
    val platformUi = LocalDialbirdPlatformUi.current
    val defaultNamesByType = SourceType.entries.associateWith { stringResource(defaultSourceNameRes(it)) }
    val existingSecretsState by produceState<Pair<Boolean, SourceSecrets?>>(
        initialValue = (existingId == null) to if (existingId == null) SourceSecrets() else null,
        key1 = existingId,
    ) {
        if (existingId != null) {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { secretStore.getSecrets(existingId) }.getOrNull()
            }
            value = true to loaded
        }
    }
    if (!existingSecretsState.first) {
        return
    }
    val existingSecrets = existingSecretsState.second
    if (existingSecrets == null) {
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.err_source_creds_unavailable),
            onDismissRequest = onDismiss,
            maxWidth = 460.dp,
            autoFocusCloseOnTv = true,
        ) {
            Text(stringResource(Res.string.source_creds_unavailable_body), color = DialbirdTextMuted, fontSize = 13.sp)
        }
        return
    }

    val activeZoneId = remember(activeTimeZone) { activeTimeZone.toZoneId() }
    val activeKotlinZone = remember(activeZoneId) { activeZoneId.toKotlinTimeZone() }
    val activeLocale = rememberActiveDialbirdLocale()
    val initialManualExpiryDate = remember(existingId, existing?.manualExpiryEpochSec, activeKotlinZone) {
        SourceExpiryPolicy.formatEpochSecToIsoDate(existing?.manualExpiryEpochSec, activeKotlinZone)
    }
    val form = remember(existingId, presetType) {
        SourceEditorFormState(
            existing = existing,
            existingSecrets = existingSecrets,
            presetType = presetType,
            defaultName = defaultNamesByType.getValue(presetType),
            initialCatchupOffsetMinutes = initialCatchupOffsetMinutes,
            initialFilterExpression = initialFilterExpression,
            initialManualExpiryDate = initialManualExpiryDate,
        )
    }
    var allowPlaylistLan by remember(existingId, form.playlistUrl.trim()) {
        mutableStateOf(
            existingSecrets.allowPrivateLanForLocalPlaylist &&
                form.playlistUrl.trim() == existingSecrets.playlistUrl.trim(),
        )
    }
    val editorScope = rememberCoroutineScope()

    val isDirty = form.isDirty(
        existing = existing,
        existingSecrets = existingSecrets,
        initialFilterExpression = initialFilterExpression,
        initialCatchupOffsetMinutes = initialCatchupOffsetMinutes,
        initialManualExpiryDate = initialManualExpiryDate,
    ) || (form.sourceType == SourceType.M3U_PLAYLIST &&
        LocalPlaylistReference.isLocal(form.playlistUrl.trim()) &&
        allowPlaylistLan != existingSecrets.allowPrivateLanForLocalPlaylist)

    fun submit(source: PlaylistSourceEntity, secrets: SourceSecrets, catchupOffsetMinutes: Int, filter: String) {
        form.saving = true
        onSave(source, secrets, filter) { success ->
            form.saving = false
            if (success) {
                onCatchupOffsetSaved(source.id, catchupOffsetMinutes)
                onDismiss()
            } else {
                editorScope.launch { form.validationError = getString(Res.string.source_err_save_failed) }
            }
        }
    }

    val requestClose = {
        if (!form.saving && !form.preparing && form.pendingImport == null) {
            if (isDirty) form.showDiscardConfirm = true else onDismiss()
        }
    }

    val documentPicker = rememberPlatformOpenDocumentUriLauncher { uri ->
        if (uri != null) {
            form.selectedDocument = uri
            form.playlistUrl = uri
            form.validationError = null
        }
    }

    AdaptiveDialog(onDismissRequest = requestClose, maxWidth = 680.dp, secure = true) {
        val isTvEditor = LocalIsTvDevice.current
        val windowInfo = LocalWindowInfo.current
        val fieldsEnabled = !form.saving && !form.preparing && form.pendingImport == null
        val cancelFocus = remember { FocusRequester() }
        val expirySectionFocus = remember { FocusRequester() }
        var pendingFocus by remember(existingId, presetType) { mutableStateOf<FocusRequester?>(focus.selectedTypeFocus) }
        RestoreFocusOnOverlayDismiss(
            overlayOpen = form.showDiscardConfirm,
            restoreTarget = cancelFocus,
            fallbackTarget = focus.saveActionFocus,
            enabled = isTvEditor,
        )
        RestoreFocusOnOverlayDismiss(
            overlayOpen = form.showExpiryDatePicker,
            restoreTarget = expirySectionFocus,
            fallbackTarget = focus.saveActionFocus,
            enabled = isTvEditor,
        )
        // Disabling the form drops TV focus. Restore the initiating action after validation or picker dismissal.
        LaunchedEffect(isTvEditor, windowInfo.isWindowFocused, fieldsEnabled, pendingFocus) {
            val targetFocus = pendingFocus ?: return@LaunchedEffect
            if (!isTvEditor || !fieldsEnabled) return@LaunchedEffect
            val attempts = if (windowInfo.isWindowFocused) 5 else 1
            repeat(attempts) {
                withFrameNanos { }
                if (targetFocus.requestFocusSafely() && windowInfo.isWindowFocused) {
                    pendingFocus = null
                    return@LaunchedEffect
                }
            }
        }

        val viewportWidth = maxWidth
        val viewportHeight = maxHeight
        val compactHeight = viewportHeight < 420.dp
        val fieldWidth = if (isTvEditor || maxWidth < 480.dp || LocalDensity.current.fontScale > 1.2f) 1f else 0.48f
        val sideActions = !isTvEditor && maxHeight < 160.dp && maxWidth >= 420.dp
        val keyboard = LocalSoftwareKeyboardController.current
        val finishTyping = sideActions && WindowInsets.ime.getBottom(LocalDensity.current) > 0

        SourceFormLayout(
            sideActions = sideActions,
            modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(max = 900.dp).fillMaxHeight()
                .clip(SourceDialogShape).background(DialbirdCardSurface)
                .border(1.dp, DialbirdBorderSubtle, SourceDialogShape)
                .padding(horizontal = if (compactHeight) 12.dp else 18.dp, vertical = if (compactHeight) 4.dp else 12.dp),
        ) {
            /** Submits the source or opens its group picker. Returns the message to show if a field is refused. */
            suspend fun prepareSource(chooseGroups: Boolean): StringResource? {
                val trimmedName = form.name.trim()
                if (trimmedName.isEmpty()) {
                    return Res.string.source_err_enter_name
                }
                when (form.sourceType) {
                    SourceType.XTREAM -> validateXtreamSourceInputs(form)?.let { return it }
                    SourceType.STALKER -> validateStalkerSourceInputs(form)?.let { return it }
                    SourceType.HDHOMERUN -> when (val outcome = validateHdHomeRunSourceInputs(form, onProbeHdHomeRun)) {
                        SourceValidationOutcome.Proceed -> Unit
                        SourceValidationOutcome.Abort -> return null
                        is SourceValidationOutcome.Error -> return outcome.messageRes
                    }
                    SourceType.DISPATCHARR -> DispatcharrEditorValidation.validate(
                        form.dispatcharrUrl,
                        form.dispatcharrUser,
                        form.dispatcharrPass,
                        strictHttpsCredentials = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
                        apiUser = form.dispatcharrApiUser,
                        apiPass = form.dispatcharrApiPass,
                        apiToken = form.effectiveDispatcharrToken,
                    )?.let { return it }
                    SourceType.M3U_PLAYLIST -> validateM3uSourceInputs(form, platformUi)?.let { return it }
                    SourceType.JELLYFIN_LIVE -> Unit
                }
                val cleanFilter = if (form.sourceType == SourceType.DISPATCHARR) "" else form.filterExpression.trim()
                if (!SourceFilterDsl.isValid(cleanFilter)) {
                    form.showAdvanced = true
                    return Res.string.source_err_filter
                }
                val trimmedOffset = form.epgOffset.trim()
                val parsedOffset = if (trimmedOffset.isEmpty()) 0 else trimmedOffset.toIntOrNull()
                if (parsedOffset == null || parsedOffset !in -720..720) {
                    return Res.string.source_err_epg_offset
                }
                val trimmedCatchupOffset = form.catchupOffset.trim()
                val parsedCatchupOffset = if (!sourceHasCatchupOffset(form.sourceType) || trimmedCatchupOffset.isEmpty()) {
                    0
                } else {
                    trimmedCatchupOffset.toIntOrNull()
                }
                if (parsedCatchupOffset == null || parsedCatchupOffset !in -720..720) {
                    return Res.string.source_err_catchup_offset
                }
                val trimmedExpiry = form.manualExpiryDate.trim()
                val parsedManualExpiry: Long? = if (trimmedExpiry.isEmpty()) {
                    null
                } else {
                    SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec(trimmedExpiry, activeKotlinZone)
                        ?: return Res.string.source_err_expiry_date
                }
                takeM3uDocumentPermissionIfNeeded(form, platformUi)?.let { return it }

                val id = existing?.id ?: "src_${UUID.randomUUID().toString().take(8)}"
                val isDispatcharr = form.sourceType == SourceType.DISPATCHARR
                val dispatcharrOverride = DispatcharrEditorValidation.connectionsOverride(
                    form.dispatcharrAutoConnections,
                    form.maxConnections,
                )
                val entity = PlaylistSourceEntity(
                    id = id,
                    name = trimmedName,
                    sourceType = form.sourceType.name,
                    classificationMode = if (isDispatcharr) ClassificationMode.CURATED_PASSTHROUGH.name else form.classificationMode.name,
                    priority = if (isDispatcharr) 0 else form.priority,
                    maxConnections = if (isDispatcharr) {
                        DispatcharrConnectionBudget.effective(dispatcharrOverride)
                    } else {
                        form.maxConnections
                    },
                    includeUnmatchedGroups = if (isDispatcharr) true else form.includeUnmatched,
                    includeSportsReplayVod = if (isDispatcharr) false else form.includeSportsVod,
                    userAgent = form.userAgent.trim(),
                    epgOffsetMinutes = parsedOffset,
                    enabled = existing?.enabled ?: true,
                    includedGroupsJson = if (isDispatcharr) null else existing?.includedGroupsJson,
                    manualExpiryEpochSec = parsedManualExpiry,
                )
                val cleanHdhrSave = HdHomeRunClient.normalizeBase(form.hdhomerunHost)
                val dispatcharrSecrets = if (isDispatcharr) {
                    DispatcharrEditorValidation.buildSecrets(
                        strictHttpsCredentials = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
                        url = form.dispatcharrUrl,
                        profile = form.dispatcharrProfile,
                        user = form.dispatcharrUser,
                        pass = form.dispatcharrPass,
                        autoConnections = form.dispatcharrAutoConnections,
                        selectedConnections = form.maxConnections,
                        sharedConnectionAccount = form.sharedConnectionAccount,
                        apiUser = form.dispatcharrApiUser,
                        apiPass = form.dispatcharrApiPass,
                        apiToken = form.effectiveDispatcharrToken,
                    ) ?: return Res.string.source_dispatcharr_err_url
                } else {
                    null
                }
                val cleanMirrors = resolveXtreamMirrorsForSave(form, hasExistingSource = existing != null)
                val secrets = dispatcharrSecrets ?: SourceSecrets(
                    portalUrl = form.portalUrl.trim().takeIf { form.sourceType == SourceType.STALKER }.orEmpty(),
                    portalMac = form.portalMac.trim().takeIf { form.sourceType == SourceType.STALKER }.orEmpty(),
                    portalUser = form.portalUser.trim().takeIf { form.sourceType == SourceType.STALKER }.orEmpty(),
                    portalPassword = form.portalPassword.takeIf { form.sourceType == SourceType.STALKER }.orEmpty(),
                    portalSerial = form.portalSerial.trim().takeIf { form.sourceType == SourceType.STALKER }.orEmpty(),
                    portalDeviceId = form.portalDeviceId.trim().takeIf { form.sourceType == SourceType.STALKER }.orEmpty(),
                    portalDeviceId2 = form.portalDeviceId2.trim().takeIf { form.sourceType == SourceType.STALKER }.orEmpty(),
                    portalSignature = form.portalSignature.trim().takeIf { form.sourceType == SourceType.STALKER }.orEmpty(),
                    sharedConnectionAccount = form.sharedConnectionAccount.trim(),
                    configuredMaxConnections = form.maxConnections,
                    playlistUrl = form.playlistUrl.trim().takeIf { form.sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                    allowPrivateLanForLocalPlaylist = form.sourceType == SourceType.M3U_PLAYLIST &&
                        LocalPlaylistReference.isLocal(form.playlistUrl.trim()) && allowPlaylistLan,
                    epgUrl = form.xmltvUrl.trim(),
                    xtreamBaseUrl = StreamUrlResolver.normalizeXtreamBaseUrl(form.xtreamBase).takeIf { form.sourceType == SourceType.XTREAM }.orEmpty(),
                    xtreamBackupBaseUrl = cleanMirrors.firstOrNull().orEmpty(),
                    xtreamFallbackBaseUrls = cleanMirrors.drop(1),
                    xtreamUsername = form.xtreamUser.trim().takeIf { form.sourceType == SourceType.XTREAM }.orEmpty(),
                    xtreamPassword = form.xtreamPass.takeIf { form.sourceType == SourceType.XTREAM }.orEmpty(),
                    exportHeaderName = form.authHeaderName.trim().takeIf { form.sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                    exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(form.authHeaderValue).takeIf { form.sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                    hdhomerunHost = cleanHdhrSave.takeIf { form.sourceType == SourceType.HDHOMERUN }.orEmpty(),
                )
                form.validationError = null
                if (chooseGroups) {
                    form.pendingImport = SourceImportDraft(entity, secrets, parsedCatchupOffset, cleanFilter)
                } else {
                    submit(entity, secrets, parsedCatchupOffset, cleanFilter)
                }
                return null
            }

            fun attemptSave(chooseGroups: Boolean) {
                if (form.saving || form.preparing || form.pendingImport != null) return
                if (finishTyping) {
                    keyboard?.hide()
                    return
                }
                // Lock both actions before validation can suspend for document access or tuner discovery.
                if (isTvEditor) pendingFocus = if (chooseGroups) focus.chooseGroupsFocus else focus.saveActionFocus
                form.preparing = true
                editorScope.launch {
                    try {
                        prepareSource(chooseGroups)?.let { form.reject(it, getString(it)) }
                    } finally {
                        form.preparing = false
                    }
                }
            }

            // The footer has a hard height cap so fields keep a viewport. Move the optional
            // action into the scrollable form before a second row would clip Save.
            val groupsInBody = !isTvEditor && (compactHeight || LocalDensity.current.fontScale > 1.3f)
            val groupAction: @Composable () -> Unit = {
                if (existing == null && form.sourceType != SourceType.DISPATCHARR && !finishTyping) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.browse_choose_groups),
                        enabled = fieldsEnabled,
                        focusRequester = focus.chooseGroupsFocus,
                    ) { attemptSave(chooseGroups = true) }
                }
            }

            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (existing == null) stringResource(Res.string.source_editor_add_title) else stringResource(Res.string.source_editor_edit_title, existing.name),
                    color = DialbirdWhite,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )

                // A wrapped action bar can consume its entire height. General failures
                // belong to the scrolling form, independently of the HTTP warning.
                form.validationError?.let { SourceEditorError(it, form.errorSequence) }

                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val types = if (form.sourceType == SourceType.JELLYFIN_LIVE) listOf(form.sourceType) else SOURCE_EDITOR_TYPES
                    types.forEach { st ->
                        val lbl = stringResource(DialbirdStringMappers.sourceTypeLabelRes(st))
                        DialbirdActionPill(
                            lbl,
                            selected = form.sourceType == st,
                            selectable = true,
                            enabled = fieldsEnabled && !form.testingDispatcharr,
                            focusRequester = if (form.sourceType == st) focus.selectedTypeFocus else null,
                        ) {
                            form.sourceType = st
                            form.dispatcharrScan.cancel()
                            form.hdhrScan.cancel()
                            form.validationError = null
                            form.dispatcharrTestJob?.cancel()
                            form.dispatcharrTestSeq++
                            if (existing == null && !form.nameEditedByUser) {
                                form.name = defaultNamesByType.getValue(st)
                            }
                        }
                    }
                }

                val canPasteXtream = form.canPasteXtream(existing = existing, fieldsEnabled = fieldsEnabled)
                SourceTextField(
                    value = form.name,
                    rejection = form.errorFor(Res.string.source_err_enter_name),
                    onValueChange = {
                        form.name = it
                        form.nameEditedByUser = true
                    },
                    enabled = fieldsEnabled,
                    label = { Text(stringResource(Res.string.source_field_display_name)) },
                    singleLine = true,
                    colors = editorFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .followEditorFocus(viewportWidth, viewportHeight)
                        .then(
                            if (form.sourceType == SourceType.M3U_PLAYLIST || canPasteXtream) {
                                Modifier.focusProperties { down = focus.pasteUrlFocus }
                            } else {
                                Modifier
                            },
                        ),
                )

                when (form.sourceType) {
                    SourceType.XTREAM -> SourceEditorXtreamSection(
                        form = form,
                        focus = focus,
                        existing = existing,
                        canPasteXtream = canPasteXtream,
                        fieldsEnabled = fieldsEnabled,
                        isTvEditor = isTvEditor,
                        fieldWidth = fieldWidth,
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                        platformUi = platformUi,
                    )

                    SourceType.STALKER -> SourceEditorStalkerSection(
                        form = form,
                        focus = focus,
                        fieldsEnabled = fieldsEnabled,
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                    )

                    SourceType.DISPATCHARR -> SourceEditorDispatcharrSection(
                        form = form,
                        existing = existing,
                        fieldsEnabled = fieldsEnabled,
                        fieldWidth = fieldWidth,
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                        editorScope = editorScope,
                        onTestDispatcharr = onTestDispatcharr,
                        onDiscoverDispatcharr = onDiscoverDispatcharr,
                    )

                    SourceType.JELLYFIN_LIVE -> Text(
                        text = stringResource(Res.string.settings_jellyfin_live_tv_sub),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )

                    SourceType.HDHOMERUN -> SourceEditorHdHomeRunSection(
                        form = form,
                        focus = focus,
                        existing = existing,
                        defaultDispatcharrName = defaultNamesByType.getValue(SourceType.DISPATCHARR),
                        fieldsEnabled = fieldsEnabled,
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                        editorScope = editorScope,
                        onDiscoverHdHomeRun = onDiscoverHdHomeRun,
                    )

                    SourceType.M3U_PLAYLIST -> SourceEditorM3uSection(
                        form = form,
                        focus = focus,
                        fieldsEnabled = fieldsEnabled,
                        allowPlaylistLan = allowPlaylistLan,
                        onAllowPlaylistLanChange = { allowPlaylistLan = it },
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                        platformUi = platformUi,
                        onOpenDocumentPicker = { documentPicker(arrayOf("*/*")) },
                    )
                }

                SourceEditorConnectionsAndOrgSection(
                    form = form,
                    focus = focus,
                    fieldsEnabled = fieldsEnabled,
                )

                Box(Modifier.fillMaxWidth().focusRequester(expirySectionFocus).focusGroup()) {
                    SourceExpirySection(
                        existing = existing,
                        sourceType = form.sourceType,
                        manualExpiryDate = form.manualExpiryDate,
                        enabled = fieldsEnabled,
                        onManualExpiryDateChange = {
                            form.manualExpiryDate = it
                            form.validationError = null
                        },
                        onOpenDatePicker = { form.showExpiryDatePicker = true },
                        activeZoneId = activeZoneId,
                        activeLocale = activeLocale,
                        isTvEditor = isTvEditor,
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                    )
                }

                if (groupsInBody) groupAction()
                DialbirdActionPill(
                    label = stringResource(if (form.showAdvanced) Res.string.source_hide_advanced else Res.string.source_show_advanced),
                    enabled = fieldsEnabled,
                    modifier = if (!form.showAdvanced) Modifier.focusProperties { down = focus.saveActionFocus } else Modifier,
                ) { form.showAdvanced = !form.showAdvanced }

                if (form.showAdvanced) {
                    SourceEditorAdvancedSection(
                        form = form,
                        focus = focus,
                        fieldsEnabled = fieldsEnabled,
                        isTvEditor = isTvEditor,
                        fieldWidth = fieldWidth,
                        viewportWidth = viewportWidth,
                        viewportHeight = viewportHeight,
                    )
                }
            }

            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!sideActions) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                }
                if (form.hasCleartextHttp()) SourceHttpWarning(sideActions)

                FlowRow(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val compactRow = groupsInBody && !sideActions
                    DialbirdActionPill(
                        stringResource(Res.string.common_cancel),
                        modifier = if (compactRow) Modifier.weight(1f, fill = false) else Modifier,
                        enabled = fieldsEnabled,
                        focusRequester = cancelFocus,
                        onClick = requestClose,
                    )
                    if (!groupsInBody) groupAction()
                    DialbirdActionPill(
                        label = stringResource(
                            when {
                                form.saving -> Res.string.source_saving
                                finishTyping -> Res.string.common_done
                                sideActions -> Res.string.common_save
                                else -> Res.string.source_save_and_sync
                            },
                        ),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = fieldsEnabled,
                        modifier = if (compactRow) Modifier.weight(1.5f, fill = false) else Modifier,
                        focusRequester = focus.saveActionFocus,
                    ) { attemptSave(chooseGroups = false) }
                }
            }
        }
    }

    form.pendingImport?.let { draft ->
        SourceGroupFilterDialog(
            source = draft.source,
            onLoadGroups = { onLoadDraftGroups(draft.source, draft.secrets) },
            onSaveGroups = { groups ->
                if (form.pendingImport === draft && !form.saving) {
                    form.pendingImport = null
                    val filtered = draft.source.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(groups))
                    submit(filtered, draft.secrets, draft.catchupOffset, draft.filterExpression)
                }
            },
            onDismiss = { form.pendingImport = null },
        )
    }

    if (form.showExpiryDatePicker) {
        SourceEditorExpiryDatePickerDialog(
            manualExpiryDate = form.manualExpiryDate,
            activeKotlinZone = activeKotlinZone,
            onDateChosen = { formatted ->
                form.manualExpiryDate = formatted
                form.validationError = null
                form.showExpiryDatePicker = false
            },
            onDismiss = { form.showExpiryDatePicker = false },
        )
    }

    if (form.showDiscardConfirm) {
        SourceEditorDiscardConfirmDialog(
            onConfirmDiscard = {
                form.showDiscardConfirm = false
                onDismiss()
            },
            onDismiss = { form.showDiscardConfirm = false },
        )
    }
}
