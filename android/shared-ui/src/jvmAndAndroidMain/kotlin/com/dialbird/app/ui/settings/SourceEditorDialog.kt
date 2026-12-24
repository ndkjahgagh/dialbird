package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrProbeError
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.mapping.SourceFilterDsl
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DialbirdDatePickerDialog
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformDialogWindowEffect
import com.dialbird.app.ui.rememberPlatformOpenDocumentUriLauncher
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.vm.SourceSyncController
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinTimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone
import java.util.UUID

// Keep credentials only in this editor's composition until the user confirms the first import.
private class SourceImportDraft(
    val source: PlaylistSourceEntity,
    val secrets: SourceSecrets,
    val catchupOffset: Int,
    val filterExpression: String,
)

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
    val selectedTypeFocus = remember { FocusRequester() }
    val chooseGroupsFocus = remember { FocusRequester() }
    val saveActionFocus = remember { FocusRequester() }
    val xtreamServerFocus = remember { FocusRequester() }
    val xtreamUserFocus = remember { FocusRequester() }
    val pasteUrlFocus = remember { FocusRequester() }
    val smartClassifierFocus = remember { FocusRequester() }
    val headerNameFocus = remember { FocusRequester() }
    val headerValueFocus = remember { FocusRequester() }
    val showAuthHeaderFocus = remember { FocusRequester() }
    val uaPresetFocus = remember { FocusRequester() }
    val userAgentFocus = remember { FocusRequester() }
    val epgOffsetFocus = remember { FocusRequester() }
    val catchupOffsetFocus = remember { FocusRequester() }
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
            title = stringResource(Res.string.source_creds_unavailable_title),
            onDismissRequest = onDismiss,
            maxWidth = 460.dp,
            autoFocusCloseOnTv = true,
        ) {
            Text(stringResource(Res.string.source_creds_unavailable_body), color = DialbirdTextMuted, fontSize = 13.sp)
        }
        return
    }

    var sourceType by remember(existingId, presetType) {
        mutableStateOf(existing?.let { SourceType.fromString(it.sourceType) } ?: presetType)
    }
    var classificationMode by remember(existingId, presetType) {
        mutableStateOf(existing?.let { ClassificationMode.fromString(it.classificationMode) } ?: ClassificationMode.RAW_PROVIDER_SMART_FILTER)
    }
    var name by remember(existingId, presetType) {
        mutableStateOf(existing?.name ?: defaultNamesByType.getValue(presetType))
    }
    var nameEditedByUser by remember(existingId, presetType) { mutableStateOf(false) }
    var showAdvanced by remember(existingId, presetType) { mutableStateOf(false) }
    var priority by remember(existingId, presetType) { mutableIntStateOf(existing?.priority ?: 10) }
    val existingManualLimit = (existingSecrets.configuredMaxConnections ?: existing?.maxConnections ?: 1).coerceAtLeast(1)
    var maxConnections by remember(existingId, presetType) { mutableIntStateOf(existingManualLimit) }
    var includeUnmatched by remember(existingId, presetType) { mutableStateOf(existing?.includeUnmatchedGroups ?: false) }
    var includeSportsVod by remember(existingId, presetType) { mutableStateOf(existing?.includeSportsReplayVod ?: true) }
    var userAgent by remember(existingId, presetType) { mutableStateOf(existing?.userAgent.orEmpty()) }
    var epgOffset by remember(existingId, presetType) { mutableStateOf((existing?.epgOffsetMinutes ?: 0).toString()) }
    var catchupOffset by remember(existingId, presetType) { mutableStateOf(initialCatchupOffsetMinutes.toString()) }

    var filterExpression by remember(existingId, presetType) { mutableStateOf(initialFilterExpression) }

    var playlistUrl by remember(existingId, presetType) { mutableStateOf(existingSecrets.playlistUrl) }
    var allowPlaylistLan by remember(existingId, playlistUrl.trim()) {
        mutableStateOf(existingSecrets.allowPrivateLanForLocalPlaylist && playlistUrl.trim() == existingSecrets.playlistUrl.trim())
    }
    var xmltvUrl by remember(existingId, presetType) { mutableStateOf(existingSecrets.epgUrl) }
    var authHeaderName by remember(existingId, presetType) { mutableStateOf(existingSecrets.exportHeaderName) }
    var authHeaderValue by remember(existingId, presetType) { mutableStateOf(existingSecrets.exportHeaderValue) }

    var portalUrl by remember(existingId, presetType) { mutableStateOf(existingSecrets.portalUrl) }
    var portalMac by remember(existingId, presetType) { mutableStateOf(existingSecrets.portalMac) }
    var portalUser by remember(existingId, presetType) { mutableStateOf(existingSecrets.portalUser) }
    var portalPassword by remember(existingId, presetType) { mutableStateOf(existingSecrets.portalPassword) }
    var portalSerial by remember(existingId, presetType) { mutableStateOf(existingSecrets.portalSerial) }
    var portalDeviceId by remember(existingId, presetType) { mutableStateOf(existingSecrets.portalDeviceId) }
    var portalDeviceId2 by remember(existingId, presetType) { mutableStateOf(existingSecrets.portalDeviceId2) }
    var portalSignature by remember(existingId, presetType) { mutableStateOf(existingSecrets.portalSignature) }
    var xtreamBase by remember(existingId, presetType) { mutableStateOf(existingSecrets.xtreamBaseUrl) }
    var xtreamBackup by remember(existingId, presetType) { mutableStateOf(existingSecrets.xtreamBackupBaseUrl) }

    val existingIsDispatcharr = existing?.let { SourceType.fromString(it.sourceType) } == SourceType.DISPATCHARR
    val existingHdhrBase = existingSecrets.hdhomerunHost
        .takeIf { existing?.let { e -> SourceType.fromString(e.sourceType) } == SourceType.HDHOMERUN }
    val existingXtreamUser = if (existingIsDispatcharr) "" else existingSecrets.xtreamUsername
    val existingXtreamPass = if (existingIsDispatcharr) "" else existingSecrets.xtreamPassword
    val savedPrimaryNorm = remember(existingId) { StreamUrlResolver.normalizeXtreamBaseUrl(existingSecrets.xtreamBaseUrl) }
    val savedXtreamUserNorm = remember(existingId) { existingXtreamUser.trim() }
    val savedXtreamPass = remember(existingId) { existingXtreamPass }
    val initialMirrorsList = remember(existingId, existingSecrets.xtreamBackupBaseUrl, existingSecrets.xtreamFallbackBaseUrls) {
        parseXtreamMirrorInputs(
            formatXtreamMirrorInputs(existingSecrets.xtreamBackupBaseUrl, existingSecrets.xtreamFallbackBaseUrls),
        )
    }
    val initialMirrorsText = remember(existingId, presetType) {
        formatXtreamMirrorInputs(existingSecrets.xtreamBackupBaseUrl, existingSecrets.xtreamFallbackBaseUrls)
    }
    var xtreamMirrors by remember(existingId, presetType) { mutableStateOf(initialMirrorsText) }
    var xtreamMirrorsEditedByUser by remember(existingId, presetType) { mutableStateOf(false) }

    val existingDispatcharrUser = if (existingIsDispatcharr) existingSecrets.xtreamUsername else ""
    val existingDispatcharrPass = if (existingIsDispatcharr) existingSecrets.xtreamPassword else ""
    val existingDispatcharrApiUser = if (existingIsDispatcharr) existingSecrets.dispatcharrApiUsername else ""
    val existingDispatcharrApiPass = if (existingIsDispatcharr) existingSecrets.dispatcharrApiPassword else ""
    val existingDispatcharrApiToken = if (existingIsDispatcharr) existingSecrets.dispatcharrApiToken else ""
    val existingDispatcharrAuto = !existingIsDispatcharr || existingSecrets.configuredMaxConnections == null
    var xtreamUser by remember(existingId, presetType) { mutableStateOf(existingXtreamUser) }
    var xtreamPass by remember(existingId, presetType) { mutableStateOf(existingXtreamPass) }

    fun maybeClearUneditedXtreamMirrors(
        nextBase: String = xtreamBase,
        nextUser: String = xtreamUser,
        nextPass: String = xtreamPass,
    ) {
        val editingPastedLogin = existing == null && !xtreamMirrorsEditedByUser && xtreamMirrors.isNotEmpty()
        if (editingPastedLogin) {
            xtreamBackup = ""
            xtreamMirrors = ""
        }
    }

    var dispatcharrUrl by remember(existingId, presetType) { mutableStateOf(existingSecrets.dispatcharrUrl) }
    var dispatcharrProfile by remember(existingId, presetType) { mutableStateOf(existingSecrets.dispatcharrProfile) }
    var dispatcharrUser by remember(existingId, presetType) { mutableStateOf(existingDispatcharrUser) }
    var dispatcharrPass by remember(existingId, presetType) { mutableStateOf(existingDispatcharrPass) }
    var dispatcharrApiUser by remember(existingId, presetType) { mutableStateOf(existingDispatcharrApiUser) }
    var dispatcharrApiPass by remember(existingId, presetType) { mutableStateOf(existingDispatcharrApiPass) }
    var dispatcharrApiToken by remember(existingId, presetType) { mutableStateOf(existingDispatcharrApiToken) }
    val effectiveDispatcharrToken = if (dispatcharrApiToken == existingDispatcharrApiToken &&
        (dispatcharrApiUser != existingDispatcharrApiUser || dispatcharrApiPass != existingDispatcharrApiPass)
    ) "" else dispatcharrApiToken
    var showDispatcharrApiSecrets by remember(existingId, presetType) { mutableStateOf(false) }
    var dispatcharrAutoConnections by remember(existingId, presetType) { mutableStateOf(existingDispatcharrAuto) }
    var showDispatcharrPass by remember(existingId, presetType) { mutableStateOf(false) }
    var testingDispatcharr by remember(existingId, presetType) { mutableStateOf(false) }
    var dispatcharrTestSeq by remember(existingId, presetType) { mutableIntStateOf(0) }
    var dispatcharrTestJob by remember(existingId, presetType) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var dispatcharrTestMessage by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    var dispatcharrTestOk by remember(existingId, presetType) { mutableStateOf(false) }
    val dispatcharrScan = remember(existingId, presetType) { SourceDiscovery() }
    val findingDispatcharr = dispatcharrScan.busy
    var discoveredDispatcharr by remember(existingId, presetType) { mutableStateOf<List<DiscoveredDispatcharr>>(emptyList()) }
    var dispatcharrFindNotice by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    var hdhrLooksLikeDispatcharr by remember(existingId, presetType) { mutableStateOf(false) }
    var hdhrSaveProbeDone by remember(existingId, presetType) { mutableStateOf(false) }
    var sharedConnectionAccount by remember(existingId, presetType) { mutableStateOf(existingSecrets.sharedConnectionAccount) }
    var selectedDocument by remember(existingId, presetType) { mutableStateOf<String?>(null) }

    val activeZoneId = remember(activeTimeZone) { activeTimeZone.toZoneId() }
    val activeKotlinZone = remember(activeZoneId) { activeZoneId.toKotlinTimeZone() }
    val activeLocale = rememberActiveDialbirdLocale()
    val initialManualExpiryDate = remember(existingId, existing?.manualExpiryEpochSec, activeKotlinZone) {
        SourceExpiryPolicy.formatEpochSecToIsoDate(existing?.manualExpiryEpochSec, activeKotlinZone)
    }
    var manualExpiryDate by remember(existingId, presetType) { mutableStateOf(initialManualExpiryDate) }
    var hdhomerunHost by remember(existingId, presetType) { mutableStateOf(existingSecrets.hdhomerunHost) }
    val hdhrScan = remember(existingId, presetType) { SourceDiscovery() }
    val scanningHdhr = hdhrScan.busy
    var discoveredTuners by remember(existingId, presetType) { mutableStateOf<List<DiscoveredHdHomeRunTuner>>(emptyList()) }
    var hdhrScanNotice by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    val editorScope = rememberCoroutineScope()
    var showXtreamPass by remember(existingId, presetType) { mutableStateOf(false) }
    var showPortalPass by remember(existingId, presetType) { mutableStateOf(false) }
    var showAuthHeaderVal by remember(existingId, presetType) { mutableStateOf(false) }
    var saving by remember(existingId, presetType) { mutableStateOf(false) }
    var preparing by remember(existingId, presetType) { mutableStateOf(false) }
    var pendingImport by remember(existingId, presetType) { mutableStateOf<SourceImportDraft?>(null) }
    var validationError by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    var showDiscardConfirm by remember(existingId, presetType) { mutableStateOf(false) }
    var showExpiryDatePicker by remember(existingId, presetType) { mutableStateOf(false) }

    val manualLimitChanged = (sourceType != SourceType.DISPATCHARR || !dispatcharrAutoConnections) &&
        maxConnections != existingManualLimit
    val isDirty = if (existing == null) {
        nameEditedByUser || sourceType != presetType ||
            classificationMode != ClassificationMode.RAW_PROVIDER_SMART_FILTER ||
            priority != 10 || manualLimitChanged || includeUnmatched || !includeSportsVod ||
            !dispatcharrAutoConnections ||
            playlistUrl.isNotBlank() ||
            xmltvUrl.isNotBlank() ||
            authHeaderName.isNotBlank() ||
            authHeaderValue.isNotBlank() ||
            portalUrl.isNotBlank() ||
            portalMac.isNotBlank() ||
            portalUser.isNotBlank() ||
            portalPassword.isNotBlank() ||
            portalSerial.isNotBlank() ||
            portalDeviceId.isNotBlank() ||
            portalDeviceId2.isNotBlank() ||
            portalSignature.isNotBlank() ||
            xtreamBase.isNotBlank() ||
            xtreamBackup.isNotBlank() ||
            xtreamMirrors.isNotBlank() ||
            xtreamUser.isNotBlank() ||
            xtreamPass.isNotBlank() ||
            hdhomerunHost.isNotBlank() ||
            dispatcharrUrl.isNotBlank() ||
            dispatcharrProfile.isNotBlank() ||
            dispatcharrUser.isNotBlank() ||
            dispatcharrPass.isNotBlank() ||
            dispatcharrApiUser.isNotBlank() ||
            dispatcharrApiPass.isNotBlank() ||
            dispatcharrApiToken.isNotBlank() ||
            manualExpiryDate.isNotBlank() ||
            sharedConnectionAccount.isNotBlank() ||
            filterExpression.isNotBlank() ||
            userAgent.isNotBlank() ||
            epgOffset.trim().let { it.isNotEmpty() && it.toIntOrNull() != 0 } ||
            catchupOffset.trim().let { it.isNotEmpty() && it.toIntOrNull() != 0 }
    } else {
        name != existing.name ||
            sourceType != SourceType.fromString(existing.sourceType) ||
            classificationMode != ClassificationMode.fromString(existing.classificationMode) ||
            priority != existing.priority ||
            manualLimitChanged ||
            includeUnmatched != existing.includeUnmatchedGroups ||
            includeSportsVod != existing.includeSportsReplayVod ||
            userAgent != existing.userAgent ||
            filterExpression.trim() != initialFilterExpression ||
            (epgOffset.trim().ifEmpty { "0" }).toIntOrNull() != existing.epgOffsetMinutes ||
            (catchupOffset.trim().ifEmpty { "0" }).toIntOrNull() != initialCatchupOffsetMinutes ||
            playlistUrl != existingSecrets.playlistUrl ||
            xmltvUrl != existingSecrets.epgUrl ||
            authHeaderName != existingSecrets.exportHeaderName ||
            authHeaderValue != existingSecrets.exportHeaderValue ||
            portalUrl != existingSecrets.portalUrl ||
            portalMac != existingSecrets.portalMac ||
            portalUser != existingSecrets.portalUser ||
            portalPassword != existingSecrets.portalPassword ||
            portalSerial != existingSecrets.portalSerial ||
            portalDeviceId != existingSecrets.portalDeviceId ||
            portalDeviceId2 != existingSecrets.portalDeviceId2 ||
            portalSignature != existingSecrets.portalSignature ||
            xtreamBase != existingSecrets.xtreamBaseUrl ||
            parseXtreamMirrorInputs(xtreamMirrors) != initialMirrorsList ||
            xtreamUser != existingXtreamUser ||
            xtreamPass != existingXtreamPass ||
            hdhomerunHost != existingSecrets.hdhomerunHost ||
            dispatcharrUrl != existingSecrets.dispatcharrUrl ||
            dispatcharrProfile != existingSecrets.dispatcharrProfile ||
            dispatcharrUser != existingDispatcharrUser ||
            dispatcharrPass != existingDispatcharrPass ||
            dispatcharrApiUser != existingDispatcharrApiUser ||
            dispatcharrApiPass != existingDispatcharrApiPass ||
            dispatcharrApiToken != existingDispatcharrApiToken ||
            dispatcharrAutoConnections != existingDispatcharrAuto ||
            manualExpiryDate.trim() != initialManualExpiryDate ||
            sharedConnectionAccount != existingSecrets.sharedConnectionAccount
    }

    fun submit(source: PlaylistSourceEntity, secrets: SourceSecrets, catchupOffsetMinutes: Int, filter: String) {
        saving = true
        onSave(source, secrets, filter) { success ->
            saving = false
            if (success) {
                onCatchupOffsetSaved(source.id, catchupOffsetMinutes)
                onDismiss()
            } else {
                editorScope.launch { validationError = getString(Res.string.source_err_save_failed) }
            }
        }
    }

    val requestClose = {
        if (!saving && !preparing && pendingImport == null) {
            if (isDirty) showDiscardConfirm = true else onDismiss()
        }
    }

    val documentPicker = rememberPlatformOpenDocumentUriLauncher { uri ->
        if (uri != null) {
            selectedDocument = uri
            playlistUrl = uri
            validationError = null
        }
    }

    AdaptiveDialog(onDismissRequest = requestClose, maxWidth = 680.dp) {
        PlatformDialogWindowEffect(secure = true)
        val isTvEditor = LocalIsTvDevice.current
        val windowInfo = LocalWindowInfo.current
        val fieldsEnabled = !saving && !preparing && pendingImport == null
        var pendingFocus by remember(existingId, presetType) { mutableStateOf<FocusRequester?>(selectedTypeFocus) }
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

                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val types = if (sourceType == SourceType.JELLYFIN_LIVE) listOf(sourceType) else SOURCE_EDITOR_TYPES
                    types.forEach { st ->
                        val lbl = stringResource(DialbirdStringMappers.sourceTypeLabelRes(st))
                        DialbirdActionPill(
                            lbl,
                            selected = sourceType == st,
                            selectable = true,
                            enabled = fieldsEnabled && !testingDispatcharr,
                            focusRequester = if (sourceType == st) selectedTypeFocus else null,
                        ) {
                            sourceType = st
                            dispatcharrScan.cancel()
                            hdhrScan.cancel()
                            validationError = null
                            dispatcharrTestJob?.cancel()
                            dispatcharrTestSeq++
                            if (existing == null && !nameEditedByUser) {
                                name = defaultNamesByType.getValue(st)
                            }
                        }
                    }
                }

                val canPasteXtream = sourceType == SourceType.XTREAM && existing == null && fieldsEnabled &&
                    xtreamBase.isEmpty() && xtreamUser.isEmpty() && xtreamPass.isEmpty() &&
                    xtreamMirrors.isEmpty() && xtreamBackup.isEmpty() && xmltvUrl.isEmpty() &&
                    sharedConnectionAccount.isEmpty()
                SourceTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        nameEditedByUser = true
                    },
                    enabled = fieldsEnabled,
                    label = { Text(stringResource(Res.string.source_field_display_name)) },
                    singleLine = true,
                    colors = editorFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .followEditorFocus(viewportWidth, viewportHeight)
                        .then(
                            if (sourceType == SourceType.M3U_PLAYLIST || canPasteXtream) {
                                Modifier.focusProperties { down = pasteUrlFocus }
                            } else {
                                Modifier
                            },
                        ),
                )

                when (sourceType) {
                    SourceType.XTREAM -> {
                        if (existing == null) {
                            val copyFirst = stringResource(Res.string.source_err_copy_url_first)
                            val invalidOrder = stringResource(Res.string.source_err_xtream_fields)
                            var pasteError by remember(canPasteXtream) { mutableStateOf<String?>(null) }
                            DialbirdActionPill(
                                stringResource(Res.string.source_paste_url),
                                enabled = canPasteXtream,
                                focusRequester = pasteUrlFocus,
                            ) {
                                val text = runCatching { platformUi.readClipboardText() }.getOrDefault("")
                                val setup = parseXtreamSetup(text)
                                validationError = null
                                if (setup == null) {
                                    pasteError = if (text.isBlank()) copyFirst else invalidOrder
                                } else {
                                    showXtreamPass = false
                                    xtreamBase = setup.server
                                    xtreamUser = setup.username
                                    xtreamPass = setup.password
                                    xtreamBackup = setup.backup
                                    xtreamMirrors = formatXtreamMirrorInputs(setup.backup, setup.fallbacks)
                                    xtreamMirrorsEditedByUser = false
                                    if (isTvEditor) runCatching { xtreamServerFocus.requestFocus() }
                                }
                            }
                            pasteError?.let { error ->
                                Text(error, color = DialbirdRose, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                            }
                        }
                        SourceTextField(
                            value = xtreamBase,
                            onValueChange = {
                                xtreamBase = it
                                maybeClearUneditedXtreamMirrors(nextBase = it)
                            },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_field_server_url)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            singleLine = true,
                            forceLtr = true,
                            colors = editorFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(xtreamServerFocus)
                                .followEditorFocus(viewportWidth, viewportHeight)
                                .focusProperties { down = xtreamUserFocus },
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SourceTextField(
                                value = xtreamUser,
                                onValueChange = {
                                    xtreamUser = it
                                    maybeClearUneditedXtreamMirrors(nextUser = it)
                                },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_field_username)) },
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
                                onValueChange = {
                                    xtreamPass = it
                                    maybeClearUneditedXtreamMirrors(nextPass = it)
                                },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_field_password)) },
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                                singleLine = true,
                                forceLtr = true,
                                visualTransformation = if (showXtreamPass) VisualTransformation.None else PasswordVisualTransformation(),
                                colors = editorFieldColors(),
                                modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
                            )
                        }
                        DialbirdActionPill(
                            label = stringResource(if (showXtreamPass) Res.string.source_hide_password else Res.string.source_show_password),
                            selected = showXtreamPass,
                            enabled = fieldsEnabled,
                        ) { showXtreamPass = !showXtreamPass }
                        SourceTextField(
                            value = xtreamMirrors,
                            onValueChange = {
                                xtreamMirrors = it
                                xtreamMirrorsEditedByUser = true
                                xtreamBackup = parseXtreamMirrorInputs(it).firstOrNull().orEmpty()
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
                            value = xmltvUrl,
                            onValueChange = { xmltvUrl = it },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_field_custom_xmltv)) },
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

                    SourceType.STALKER -> {
                        SourceTextField(
                            portalUrl,
                            { portalUrl = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            forceLtr = true,
                            label = { Text(stringResource(Res.string.source_field_portal_url)) },
                            colors = editorFieldColors(),
                        )
                        SourceTextField(
                            portalMac,
                            { portalMac = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            singleLine = true,
                            forceLtr = true,
                            label = { Text(stringResource(Res.string.source_field_portal_mac)) },
                            placeholder = { Text(stringResource(Res.string.source_mac_placeholder)) },
                            colors = editorFieldColors(),
                        )
                        SourceTextField(
                            portalUser,
                            { portalUser = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            singleLine = true,
                            forceLtr = true,
                            label = { Text(stringResource(Res.string.source_field_portal_user)) },
                            colors = editorFieldColors(),
                        )
                        SourceTextField(
                            portalPassword,
                            { portalPassword = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            singleLine = true,
                            forceLtr = true,
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                            visualTransformation = if (showPortalPass) VisualTransformation.None else PasswordVisualTransformation(),
                            label = { Text(stringResource(Res.string.source_field_portal_password)) },
                            colors = editorFieldColors(),
                        )
                        DialbirdActionPill(
                            label = stringResource(if (showPortalPass) Res.string.source_hide_portal_password else Res.string.source_show_portal_password),
                            selected = showPortalPass,
                            enabled = fieldsEnabled,
                        ) { showPortalPass = !showPortalPass }
                        SourceTextField(
                            portalSerial,
                            { portalSerial = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            singleLine = true,
                            forceLtr = true,
                            label = { Text(stringResource(Res.string.source_field_portal_serial)) },
                            colors = editorFieldColors(),
                        )
                        SourceTextField(
                            portalDeviceId,
                            { portalDeviceId = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            singleLine = true,
                            forceLtr = true,
                            label = { Text(stringResource(Res.string.source_field_portal_device_id)) },
                            colors = editorFieldColors(),
                        )
                        SourceTextField(
                            portalDeviceId2,
                            { portalDeviceId2 = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            singleLine = true,
                            forceLtr = true,
                            label = { Text(stringResource(Res.string.source_field_portal_device_id2)) },
                            colors = editorFieldColors(),
                        )
                        SourceTextField(
                            portalSignature,
                            { portalSignature = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            singleLine = true,
                            forceLtr = true,
                            label = { Text(stringResource(Res.string.source_field_portal_signature)) },
                            colors = editorFieldColors(),
                        )
                        SourceTextField(
                            xmltvUrl,
                            { xmltvUrl = it },
                            enabled = fieldsEnabled,
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight).focusProperties { down = smartClassifierFocus },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            forceLtr = true,
                            label = { Text(stringResource(Res.string.source_field_xmltv_override)) },
                            colors = editorFieldColors(),
                        )
                    }

                    SourceType.DISPATCHARR -> {
                        Text(
                            text = stringResource(Res.string.source_dispatcharr_description),
                            color = DialbirdTextMuted,
                            fontSize = 13.sp,
                        )
                        SourceTextField(
                            value = dispatcharrUrl,
                            onValueChange = {
                                dispatcharrUrl = it
                                dispatcharrScan.cancel()
                                dispatcharrTestJob?.cancel()
                                dispatcharrTestSeq++
                                testingDispatcharr = false
                                dispatcharrTestMessage = null
                                validationError = null
                            },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_dispatcharr_url_label)) },
                            placeholder = {
                                Text(stringResource(Res.string.source_dispatcharr_url_placeholder), color = DialbirdTextSubtle, fontSize = 12.sp)
                            },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            singleLine = true,
                            forceLtr = true,
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                        )
                        SourceTextField(
                            value = dispatcharrProfile,
                            onValueChange = {
                                dispatcharrProfile = it
                                dispatcharrTestJob?.cancel()
                                dispatcharrTestSeq++
                                testingDispatcharr = false
                                dispatcharrTestMessage = null
                            },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_dispatcharr_profile_label)) },
                            supportingText = { Text(stringResource(Res.string.source_dispatcharr_profile_hint)) },
                            singleLine = true,
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SourceTextField(
                                value = dispatcharrUser,
                                onValueChange = {
                                    dispatcharrUser = it
                                    dispatcharrTestJob?.cancel()
                                    dispatcharrTestSeq++
                                    testingDispatcharr = false
                                    dispatcharrTestMessage = null
                                    validationError = null
                                },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_dispatcharr_xc_user_label)) },
                                singleLine = true,
                                forceLtr = true,
                                colors = editorFieldColors(),
                                modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
                            )
                            SourceTextField(
                                value = dispatcharrPass,
                                onValueChange = {
                                    dispatcharrPass = it
                                    dispatcharrTestJob?.cancel()
                                    dispatcharrTestSeq++
                                    testingDispatcharr = false
                                    dispatcharrTestMessage = null
                                    validationError = null
                                },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_dispatcharr_xc_pass_label)) },
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                                singleLine = true,
                                forceLtr = true,
                                visualTransformation = if (showDispatcharrPass) VisualTransformation.None else PasswordVisualTransformation(),
                                colors = editorFieldColors(),
                                modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
                            )
                        }
                        Text(stringResource(Res.string.source_dispatcharr_xc_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(Res.string.source_dispatcharr_dvr_section_title),
                            color = DialbirdWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SourceTextField(
                                value = dispatcharrApiUser,
                                onValueChange = {
                                    dispatcharrApiUser = it
                                    dispatcharrTestJob?.cancel()
                                    dispatcharrTestSeq++
                                    testingDispatcharr = false
                                    dispatcharrTestMessage = null
                                    validationError = null
                                },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_dispatcharr_api_user_label)) },
                                singleLine = true,
                                forceLtr = true,
                                colors = editorFieldColors(),
                                modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
                            )
                            SourceTextField(
                                value = dispatcharrApiPass,
                                onValueChange = {
                                    dispatcharrApiPass = it
                                    dispatcharrTestJob?.cancel()
                                    dispatcharrTestSeq++
                                    testingDispatcharr = false
                                    dispatcharrTestMessage = null
                                    validationError = null
                                },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_dispatcharr_api_pass_label)) },
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                                singleLine = true,
                                forceLtr = true,
                                visualTransformation = if (showDispatcharrApiSecrets) VisualTransformation.None else PasswordVisualTransformation(),
                                colors = editorFieldColors(),
                                modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
                            )
                        }
                        SourceTextField(
                            value = dispatcharrApiToken,
                            onValueChange = {
                                dispatcharrApiToken = it
                                dispatcharrTestJob?.cancel()
                                dispatcharrTestSeq++
                                testingDispatcharr = false
                                dispatcharrTestMessage = null
                                validationError = null
                            },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_dispatcharr_api_token_label)) },
                            supportingText = { Text(stringResource(Res.string.source_dispatcharr_dvr_hint)) },
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                            singleLine = true,
                            forceLtr = true,
                            visualTransformation = if (showDispatcharrApiSecrets) VisualTransformation.None else PasswordVisualTransformation(),
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            DialbirdActionPill(
                                label = stringResource(if (showDispatcharrPass) Res.string.source_hide_password else Res.string.source_show_password),
                                selected = showDispatcharrPass,
                                enabled = fieldsEnabled,
                            ) { showDispatcharrPass = !showDispatcharrPass }
                            DialbirdActionPill(
                                label = stringResource(if (showDispatcharrApiSecrets) Res.string.source_dispatcharr_hide_api_creds else Res.string.source_dispatcharr_show_api_creds),
                                selected = showDispatcharrApiSecrets,
                                enabled = fieldsEnabled,
                            ) { showDispatcharrApiSecrets = !showDispatcharrApiSecrets }
                            if (onTestDispatcharr != null) {
                                DialbirdActionPill(
                                    label = stringResource(if (testingDispatcharr) Res.string.source_dispatcharr_testing else Res.string.source_dispatcharr_test),
                                    selected = true,
                                    accentTint = DialbirdGold,
                                    enabled = !testingDispatcharr && fieldsEnabled,
                                ) {
                                    dispatcharrTestJob?.cancel()
                                    dispatcharrTestJob = editorScope.launch {
                                        val inputError = DispatcharrEditorValidation.validate(
                                            dispatcharrUrl,
                                            dispatcharrUser,
                                            dispatcharrPass,
                                            strictHttpsCredentials = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
                                            apiUser = dispatcharrApiUser,
                                            apiPass = dispatcharrApiPass,
                                            apiToken = effectiveDispatcharrToken,
                                        )
                                        if (inputError != null) {
                                            dispatcharrTestOk = false
                                            dispatcharrTestMessage = getString(inputError)
                                            return@launch
                                        }
                                        val testSeq = dispatcharrTestSeq
                                        testingDispatcharr = true
                                        dispatcharrTestMessage = null
                                        val url = dispatcharrUrl
                                        val profile = dispatcharrProfile
                                        val user = dispatcharrUser
                                        val pass = dispatcharrPass
                                        val apiUser = dispatcharrApiUser
                                        val apiPass = dispatcharrApiPass
                                        val apiToken = effectiveDispatcharrToken
                                        val result = try {
                                            onTestDispatcharr(url, profile, user, pass, apiUser, apiPass, apiToken)
                                        } catch (c: CancellationException) {
                                            if (testSeq == dispatcharrTestSeq) testingDispatcharr = false
                                            throw c
                                        } catch (_: Exception) {
                                            DispatcharrProbeResult(ok = false, error = DispatcharrProbeError.UNREACHABLE)
                                        }
                                        if (testSeq != dispatcharrTestSeq) return@launch
                                        testingDispatcharr = false
                                        dispatcharrTestOk = result.ok
                                        dispatcharrTestMessage = if (result.ok) {
                                            val version = result.version.ifBlank { "?" }
                                            val tuners = result.tunerCount
                                            val channelsText = getPluralString(
                                                Res.plurals.source_dispatcharr_channels_plural,
                                                result.channelCount,
                                                result.channelCount,
                                            )
                                            val baseMsg = if (tuners != null) {
                                                val tunersText = getPluralString(
                                                    Res.plurals.source_dispatcharr_tuners_plural,
                                                    tuners,
                                                    tuners,
                                                )
                                                getString(Res.string.source_dispatcharr_test_ok_v2, version, tunersText, channelsText)
                                            } else {
                                                getString(Res.string.source_dispatcharr_test_ok_no_tuners_v2, version, channelsText)
                                            }
                                            val dvrErr = result.dvrError
                                            val dvrSuffix = when {
                                                !dvrErr.isNullOrBlank() -> " · ${getString(Res.string.source_dispatcharr_dvr_status_err, dvrErr)}"
                                                result.dvrPrivilege == DispatcharrDvrPrivilege.MANAGE ->
                                                    " · ${getString(Res.string.source_dispatcharr_dvr_status_manage)}"
                                                result.dvrPrivilege == DispatcharrDvrPrivilege.VIEW ->
                                                    " · ${getString(Res.string.source_dispatcharr_dvr_status_view)}"
                                                result.dvrPrivilege == DispatcharrDvrPrivilege.NONE ->
                                                    " · ${getString(Res.string.source_dispatcharr_dvr_status_none)}"
                                                else -> ""
                                            }
                                            baseMsg + dvrSuffix
                                        } else {
                                            getString(DispatcharrEditorValidation.probeErrorRes(result.error))
                                        }
                                        if (result.ok && existing == null && !nameEditedByUser && result.friendlyName.isNotBlank()) {
                                            name = result.friendlyName.trim().take(80)
                                        }
                                    }
                                }
                            }
                            if (onDiscoverDispatcharr != null) {
                                DialbirdActionPill(
                                    label = stringResource(if (findingDispatcharr) Res.string.source_dispatcharr_finding else Res.string.source_dispatcharr_find),
                                    enabled = !findingDispatcharr && fieldsEnabled,
                                ) {
                                    dispatcharrFindNotice = null
                                    dispatcharrScan.start(editorScope, onDiscoverDispatcharr) { found ->
                                        discoveredDispatcharr = found
                                        if (found.isEmpty()) {
                                            dispatcharrFindNotice = getString(Res.string.source_dispatcharr_none_found)
                                        }
                                    }
                                }
                            }
                        }
                        if (discoveredDispatcharr.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                discoveredDispatcharr.forEach { server ->
                                    val version = server.version.takeIf { it.isNotBlank() }?.let { " (v$it)" }.orEmpty()
                                    val pillLabel = "${server.friendlyName.ifBlank { "Dispatcharr" }} · " +
                                        "${DispatcharrEditorValidation.displayAuthority(server.baseUrl)}$version"
                                    DialbirdActionPill(
                                        label = pillLabel,
                                        selected = DispatcharrUrls.normalizeBaseUrl(dispatcharrUrl)?.baseUrl == server.baseUrl,
                                        accentTint = DialbirdGold,
                                        enabled = fieldsEnabled,
                                    ) {
                                        dispatcharrUrl = server.baseUrl
                                        dispatcharrScan.cancel()
                                        dispatcharrTestJob?.cancel()
                                        dispatcharrTestSeq++
                                        testingDispatcharr = false
                                        dispatcharrTestMessage = null
                                        validationError = null
                                    }
                                }
                            }
                        }
                        dispatcharrFindNotice?.let { note ->
                            Text(note, color = DialbirdTextMuted, fontSize = 12.sp)
                        }
                        dispatcharrTestMessage?.let { msg ->
                            Text(
                                msg,
                                color = if (dispatcharrTestOk) DialbirdLiveGreen else DialbirdRose,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }

                    SourceType.JELLYFIN_LIVE -> Text(
                        text = stringResource(Res.string.settings_jellyfin_live_tv_sub),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )

                    SourceType.HDHOMERUN -> {
                        Text(
                            text = stringResource(Res.string.source_hdhr_description),
                            color = DialbirdTextMuted,
                            fontSize = 13.sp,
                        )
                        if (onDiscoverHdHomeRun != null) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                DialbirdActionPill(
                                    label = stringResource(if (scanningHdhr) Res.string.source_hdhr_scanning else Res.string.source_hdhr_scan_lan),
                                    selected = true,
                                    accentTint = DialbirdGold,
                                    enabled = !scanningHdhr && fieldsEnabled,
                                ) {
                                    hdhrScanNotice = null
                                    hdhrScan.start(editorScope, onDiscoverHdHomeRun) { found ->
                                        discoveredTuners = found
                                        if (found.isEmpty()) {
                                            hdhrScanNotice = getString(Res.string.source_hdhr_none_found)
                                        }
                                    }
                                }
                            }
                        }
                        if (discoveredTuners.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                discoveredTuners.forEach { tuner ->
                                    val pillLabel = "${tuner.friendlyName} · ${tuner.host} (${tuner.tunerCount}x)"
                                    val tunerBase = tuner.baseUrl
                                        .takeIf { tuner.looksLikeDispatcharr && it.isNotBlank() }
                                        ?.let { HdHomeRunClient.normalizeBase(it) }
                                        ?.takeIf { it.isNotEmpty() }
                                        ?: tuner.host
                                    DialbirdActionPill(
                                        label = pillLabel,
                                        selected = hdhomerunHost.trim().equals(tunerBase, ignoreCase = true),
                                        accentTint = DialbirdGold,
                                        enabled = fieldsEnabled,
                                    ) {
                                        hdhomerunHost = tunerBase
                                        hdhrScan.cancel()
                                        // Guard auto-name with existing == null so editing a source never clobbers its custom name.
                                        if (existing == null && !nameEditedByUser) name = tuner.friendlyName
                                        maxConnections = tuner.tunerCount.coerceIn(1, 5)
                                        hdhrLooksLikeDispatcharr = tuner.looksLikeDispatcharr
                                        hdhrSaveProbeDone = false
                                        validationError = null
                                    }
                                }
                            }
                        }
                        hdhrScanNotice?.let { note ->
                            Text(note, color = DialbirdTextMuted, fontSize = 12.sp)
                        }
                        SourceTextField(
                            value = hdhomerunHost,
                            onValueChange = {
                                hdhomerunHost = it
                                hdhrScan.cancel()
                                hdhrLooksLikeDispatcharr = false
                                hdhrSaveProbeDone = false
                                validationError = null
                            },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_hdhr_host_label)) },
                            placeholder = { Text(stringResource(Res.string.source_hdhr_host_placeholder), color = DialbirdTextSubtle, fontSize = 12.sp) },
                            supportingText = { Text(stringResource(Res.string.source_hdhr_base_hint)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            singleLine = true,
                            forceLtr = true,
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                        )
                        if (hdhrLooksLikeDispatcharr) {
                            Text(
                                stringResource(Res.string.source_hdhr_dispatcharr_hint),
                                color = DialbirdAccentText,
                                fontSize = 13.sp,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.source_hdhr_use_dispatcharr),
                                selected = true,
                                accentTint = DialbirdGold,
                                enabled = fieldsEnabled,
                            ) {
                                val base = DispatcharrEditorValidation.baseUrlFromHdhrBase(HdHomeRunClient.normalizeBase(hdhomerunHost))
                                sourceType = SourceType.DISPATCHARR
                                if (base.isNotEmpty()) dispatcharrUrl = base
                                dispatcharrAutoConnections = true
                                dispatcharrTestMessage = null
                                if (existing == null && !nameEditedByUser) {
                                    name = defaultNamesByType.getValue(SourceType.DISPATCHARR)
                                }
                                validationError = null
                            }
                        }
                        SourceTextField(
                            value = xmltvUrl,
                            onValueChange = { xmltvUrl = it },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_field_guide_url)) },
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

                    SourceType.M3U_PLAYLIST -> {
                        val copyUrlFirstErr = stringResource(Res.string.source_err_copy_url_first)
                        val openDocErr = stringResource(Res.string.err_source_save_failed)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DialbirdActionPill(
                                stringResource(Res.string.source_paste_url),
                                enabled = fieldsEnabled,
                                focusRequester = pasteUrlFocus,
                            ) {
                                val pasted = runCatching { platformUi.readClipboardText() }.getOrDefault("").trim()
                                if (pasted.isEmpty()) validationError = copyUrlFirstErr
                                else {
                                    playlistUrl = pasted
                                    validationError = null
                                }
                            }
                            DialbirdActionPill(stringResource(Res.string.source_open_playlist_file), enabled = fieldsEnabled) {
                                runCatching { documentPicker(arrayOf("*/*")) }
                                    .onFailure { validationError = openDocErr }
                            }
                        }
                        if (LocalPlaylistReference.isLocal(playlistUrl.trim())) {
                            SettingToggleRow(
                                title = stringResource(Res.string.source_allow_private_lan_playlist),
                                subtitle = playlistUrl.trim().substringAfterLast('/'),
                                checked = allowPlaylistLan,
                                enabled = fieldsEnabled,
                                handleTvConfirmKey = true,
                                onCheckedChange = { allowPlaylistLan = it },
                            )
                        }
                        SourceTextField(
                            value = playlistUrl,
                            onValueChange = { playlistUrl = it },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_field_playlist_url)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            singleLine = true,
                            forceLtr = true,
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                        )
                        SourceTextField(
                            value = xmltvUrl,
                            onValueChange = { xmltvUrl = it },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_field_guide_url)) },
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
                }

                if (sourceType == SourceType.DISPATCHARR) {
                    SourceFormSection {
                        Text(stringResource(Res.string.source_dispatcharr_connections_label), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(
                                stringResource(Res.string.source_dispatcharr_connections_auto),
                                selected = dispatcharrAutoConnections,
                                selectable = true,
                                enabled = fieldsEnabled,
                            ) { dispatcharrAutoConnections = true }
                            (1..ProviderQuota.DEVICE_LIMIT).forEach { c ->
                                DialbirdActionPill(
                                    stringResource(Res.string.source_streams_count_short, c),
                                    selected = !dispatcharrAutoConnections && maxConnections == c,
                                    selectable = true,
                                    enabled = fieldsEnabled,
                                ) {
                                    dispatcharrAutoConnections = false
                                    maxConnections = c
                                }
                            }
                        }
                        Text(stringResource(Res.string.source_dispatcharr_connections_hint), color = DialbirdTextMuted, fontSize = 12.sp)
                    }
                } else {
                    SourceFormSection {
                        Text(stringResource(Res.string.source_channel_organization), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(
                                stringResource(Res.string.source_mode_smart_classifier),
                                selected = classificationMode == ClassificationMode.RAW_PROVIDER_SMART_FILTER,
                                selectable = true,
                                enabled = fieldsEnabled,
                                focusRequester = smartClassifierFocus,
                            ) { classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER }
                            DialbirdActionPill(
                                stringResource(Res.string.source_keep_playlist_groups),
                                selected = classificationMode == ClassificationMode.CURATED_PASSTHROUGH,
                                selectable = true,
                                enabled = fieldsEnabled,
                            ) { classificationMode = ClassificationMode.CURATED_PASSTHROUGH }
                        }
                        if (classificationMode == ClassificationMode.RAW_PROVIDER_SMART_FILTER) {
                            SettingToggleRow(
                                title = stringResource(Res.string.source_other_groups_title),
                                subtitle = stringResource(Res.string.source_other_groups_sub),
                                checked = includeUnmatched,
                                enabled = fieldsEnabled,
                                handleTvConfirmKey = true,
                                onCheckedChange = { includeUnmatched = it },
                            )
                        }
                        SettingToggleRow(
                            title = stringResource(Res.string.source_sports_replays_title),
                            subtitle = stringResource(
                                if (sourceType != SourceType.M3U_PLAYLIST) Res.string.source_sports_replays_provider_sub
                                else Res.string.source_sports_replays_m3u_sub,
                            ),
                            checked = includeSportsVod,
                            enabled = fieldsEnabled,
                            handleTvConfirmKey = true,
                            onCheckedChange = { includeSportsVod = it },
                        )
                    }

                    SourceFormSection {
                        Text(stringResource(Res.string.source_max_streams_title), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            (1..5).forEach { c ->
                                DialbirdActionPill(
                                    stringResource(Res.string.source_streams_count_short, c),
                                    selected = maxConnections == c,
                                    selectable = true,
                                    enabled = fieldsEnabled,
                                ) { maxConnections = c }
                            }
                        }
                        if (maxConnections >= 5) {
                            Text(stringResource(Res.string.source_max_streams_5x_note), color = DialbirdTextMuted, fontSize = 12.sp)
                        }
                    }
                }

                SourceExpirySection(
                    existing = existing,
                    sourceType = sourceType,
                    manualExpiryDate = manualExpiryDate,
                    enabled = fieldsEnabled,
                    onManualExpiryDateChange = {
                        manualExpiryDate = it
                        validationError = null
                    },
                    onOpenDatePicker = { showExpiryDatePicker = true },
                    activeZoneId = activeZoneId,
                    activeLocale = activeLocale,
                    isTvEditor = isTvEditor,
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                )

                DialbirdActionPill(
                    label = stringResource(if (showAdvanced) Res.string.source_hide_advanced else Res.string.source_show_advanced),
                    enabled = fieldsEnabled,
                    modifier = if (!showAdvanced) Modifier.focusProperties { down = saveActionFocus } else Modifier,
                ) { showAdvanced = !showAdvanced }

                if (showAdvanced) {
                    val isSingleColumn = fieldWidth >= 0.99f
                    val hasCatchupOffset = sourceHasCatchupOffset(sourceType)
                    SourceFormSection {
                        if (sourceType != SourceType.DISPATCHARR) {
                            Text(stringResource(Res.string.source_priority_title), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                modifier = Modifier.selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val options = if (sourceType == SourceType.JELLYFIN_LIVE) {
                                    SOURCE_PRIORITY_OPTIONS + SourceSyncController.LOWEST_SOURCE_PRIORITY
                                } else {
                                    SOURCE_PRIORITY_OPTIONS
                                }
                                options.forEach { p ->
                                    DialbirdActionPill(
                                        "$p",
                                        selected = priority == p,
                                        selectable = true,
                                        enabled = fieldsEnabled,
                                    ) { priority = p }
                                }
                            }
                            SourceTextField(
                                value = filterExpression,
                                onValueChange = {
                                    filterExpression = it.take(SourceFilterDsl.MAX_EXPRESSION_LENGTH)
                                    validationError = null
                                },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_filter_label)) },
                                supportingText = { Text(stringResource(Res.string.source_filter_hint)) },
                                // Rules can also be separated by commas, so a TV remote never needs a line break.
                                singleLine = isTvEditor,
                                keyboardOptions = KeyboardOptions(
                                    autoCorrectEnabled = false,
                                    imeAction = if (isTvEditor) ImeAction.Done else ImeAction.Default,
                                ),
                                colors = editorFieldColors(),
                                modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
                            )
                        }
                        SourceTextField(
                            value = sharedConnectionAccount,
                            onValueChange = { sharedConnectionAccount = it },
                            enabled = fieldsEnabled,
                            label = { Text(stringResource(Res.string.source_shared_conn_label)) },
                            supportingText = { Text(stringResource(Res.string.source_shared_conn_hint)) },
                            singleLine = true,
                            colors = editorFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .followEditorFocus(viewportWidth, viewportHeight)
                                .focusProperties {
                                    down = if (sourceType == SourceType.M3U_PLAYLIST) headerNameFocus else uaPresetFocus
                                },
                        )
                        if (sourceType == SourceType.M3U_PLAYLIST) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SourceTextField(
                                    value = authHeaderName,
                                    onValueChange = { authHeaderName = it },
                                    enabled = fieldsEnabled,
                                    label = { Text(stringResource(Res.string.source_header_name_label)) },
                                    singleLine = true,
                                    forceLtr = true,
                                    colors = editorFieldColors(),
                                    modifier = Modifier
                                        .fillMaxWidth(fieldWidth)
                                        .focusRequester(headerNameFocus)
                                        .followEditorFocus(viewportWidth, viewportHeight)
                                        .focusProperties { down = if (isSingleColumn) headerValueFocus else showAuthHeaderFocus },
                                )
                                SourceTextField(
                                    value = authHeaderValue,
                                    onValueChange = { authHeaderValue = it },
                                    enabled = fieldsEnabled,
                                    label = { Text(stringResource(Res.string.source_header_value_label)) },
                                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                                    singleLine = true,
                                    forceLtr = true,
                                    visualTransformation = if (showAuthHeaderVal) VisualTransformation.None else PasswordVisualTransformation(),
                                    colors = editorFieldColors(),
                                    modifier = Modifier
                                        .fillMaxWidth(fieldWidth)
                                        .focusRequester(headerValueFocus)
                                        .followEditorFocus(viewportWidth, viewportHeight)
                                        .focusProperties { down = showAuthHeaderFocus },
                                )
                            }
                            DialbirdActionPill(
                                label = stringResource(if (showAuthHeaderVal) Res.string.source_hide_header_value else Res.string.source_show_header_value),
                                selected = showAuthHeaderVal,
                                enabled = fieldsEnabled,
                                focusRequester = showAuthHeaderFocus,
                                modifier = Modifier.focusProperties { down = uaPresetFocus },
                            ) { showAuthHeaderVal = !showAuthHeaderVal }
                        }
                        Text(
                            text = stringResource(Res.string.ua_presets_label),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        // P1-19: Omit blanket down/up overrides so 2D spatial TV focus traverses wrapped rows cleanly.
                        UserAgentPresetRow(
                            currentUserAgent = userAgent,
                            includeDefaultOption = true,
                            firstChipFocusRequester = uaPresetFocus,
                            enabled = fieldsEnabled,
                            onSelectUserAgent = { userAgent = it },
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SourceTextField(
                                value = userAgent,
                                onValueChange = { userAgent = it },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_ua_override_label)) },
                                singleLine = true,
                                forceLtr = true,
                                colors = editorFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth(fieldWidth)
                                    .focusRequester(userAgentFocus)
                                    .followEditorFocus(viewportWidth, viewportHeight)
                                    .focusProperties {
                                        down = when {
                                            isSingleColumn -> epgOffsetFocus
                                            hasCatchupOffset -> catchupOffsetFocus
                                            else -> saveActionFocus
                                        }
                                    },
                            )
                            SourceTextField(
                                value = epgOffset,
                                onValueChange = { epgOffset = it },
                                enabled = fieldsEnabled,
                                label = { Text(stringResource(Res.string.source_epg_offset_label)) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                forceLtr = true,
                                colors = editorFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth(fieldWidth)
                                    .focusRequester(epgOffsetFocus)
                                    .followEditorFocus(viewportWidth, viewportHeight)
                                    .focusProperties {
                                        down = if (hasCatchupOffset) catchupOffsetFocus else saveActionFocus
                                    },
                            )
                            if (hasCatchupOffset) {
                                SourceTextField(
                                    value = catchupOffset,
                                    onValueChange = { catchupOffset = it },
                                    enabled = fieldsEnabled,
                                    label = { Text(stringResource(Res.string.source_catchup_offset_label)) },
                                    placeholder = { Text("0", color = DialbirdTextSubtle, fontSize = 12.sp) },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    forceLtr = true,
                                    colors = editorFieldColors(),
                                    modifier = Modifier
                                        .fillMaxWidth(fieldWidth)
                                        .focusRequester(catchupOffsetFocus)
                                        .followEditorFocus(viewportWidth, viewportHeight)
                                        .focusProperties { down = saveActionFocus },
                                )
                                Text(
                                    text = stringResource(Res.string.source_catchup_offset_hint),
                                    color = DialbirdTextSubtle,
                                    fontSize = 11.sp,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }

            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!sideActions) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                }
                val hasCleartextHttp = when (sourceType) {
                    SourceType.M3U_PLAYLIST -> playlistUrl.trim().startsWith("http://", ignoreCase = true) ||
                        xmltvUrl.trim().startsWith("http://", ignoreCase = true)
                    SourceType.XTREAM -> xtreamBase.trim().startsWith("http://", ignoreCase = true) ||
                        parseXtreamMirrorInputs(xtreamMirrors).any { it.startsWith("http://", ignoreCase = true) } ||
                        xmltvUrl.trim().startsWith("http://", ignoreCase = true)
                    SourceType.STALKER, SourceType.HDHOMERUN -> xmltvUrl.trim().startsWith("http://", ignoreCase = true)
                    SourceType.DISPATCHARR -> DispatcharrEditorValidation.shouldWarnCleartext(dispatcharrUrl, dispatcharrUser, dispatcharrPass)
                    SourceType.JELLYFIN_LIVE -> false
                }
                if (hasCleartextHttp || validationError != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (hasCleartextHttp) {
                            Text(
                                stringResource(Res.string.source_http_warning),
                                color = DialbirdAccentText,
                                fontSize = if (sideActions) 11.sp else 13.sp,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        validationError?.let { err ->
                            Text(
                                err,
                                color = DialbirdRose,
                                fontSize = if (sideActions) 11.sp else 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }

                suspend fun prepareSource(chooseGroups: Boolean) {
                    val trimmedName = name.trim()
                    if (trimmedName.isEmpty()) {
                        validationError = getString(Res.string.source_err_enter_name)
                        return
                    }
                    if (sourceType == SourceType.XTREAM) {
                        val base = StreamUrlResolver.normalizeXtreamBaseUrl(xtreamBase)
                        if (!StreamUrlResolver.isSafeHttpUrl(base) || xtreamUser.isBlank() || xtreamPass.isBlank()) {
                            validationError = getString(Res.string.source_err_xtream_fields)
                            return
                        }
                        val mirrorCandidates = parseXtreamMirrorInputs(xtreamMirrors)
                        if (mirrorCandidates.any { !StreamUrlResolver.isSafeHttpUrl(it) }) {
                            validationError = getString(Res.string.source_err_xtream_backup)
                            return
                        }
                        if (xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(xmltvUrl.trim())) {
                            validationError = getString(Res.string.source_err_xmltv_http)
                            return
                        }
                    } else if (sourceType == SourceType.STALKER) {
                        if (runCatching { StalkerPortal.endpoints(portalUrl) }.isFailure || !StalkerPortal.validMac(portalMac.trim())) {
                            validationError = getString(Res.string.source_err_stalker_fields)
                            return
                        }
                        if (portalUser.isBlank() != portalPassword.isBlank() ||
                            (xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(xmltvUrl.trim()))
                        ) {
                            validationError = getString(Res.string.source_err_stalker_optional)
                            return
                        }
                    } else if (sourceType == SourceType.HDHOMERUN) {
                        val cleanHdhr = HdHomeRunClient.normalizeBase(hdhomerunHost)
                        if (cleanHdhr.isEmpty() || !HdHomeRunClient.isValidLanBase(cleanHdhr)) {
                            validationError = getString(Res.string.source_hdhr_err_lan_host)
                            return
                        }
                        if (xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(xmltvUrl.trim())) {
                            validationError = getString(Res.string.source_err_xmltv_http)
                            return
                        }
                        val probe = onProbeHdHomeRun
                        if (probe != null && !hdhrSaveProbeDone && !hdhrLooksLikeDispatcharr &&
                            DispatcharrEditorValidation.shouldProbeHdhrOnSave(cleanHdhr, existingHdhrBase)
                        ) {
                            hdhrSaveProbeDone = true
                            val info = runSuspendCatching { probe(cleanHdhr) }.getOrNull()
                            if (cleanHdhr != HdHomeRunClient.normalizeBase(hdhomerunHost)) return
                            if (info != null && DispatcharrUrls.looksLikeDispatcharr(info.friendlyName)) {
                                hdhrLooksLikeDispatcharr = true
                                validationError = getString(Res.string.source_hdhr_dispatcharr_hint)
                                return
                            }
                        }
                    } else if (sourceType == SourceType.DISPATCHARR) {
                        val dspError = DispatcharrEditorValidation.validate(
                            dispatcharrUrl,
                            dispatcharrUser,
                            dispatcharrPass,
                            strictHttpsCredentials = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
                            apiUser = dispatcharrApiUser,
                            apiPass = dispatcharrApiPass,
                            apiToken = effectiveDispatcharrToken,
                        )
                        if (dspError != null) {
                            validationError = getString(dspError)
                            return
                        }
                    } else if (sourceType != SourceType.JELLYFIN_LIVE) {
                        val playlistRef = playlistUrl.trim()
                        val localDocument = selectedDocument == playlistRef ||
                            withContext(Dispatchers.IO) { platformUi.hasPersistedReadPermission(playlistRef) }
                        if (!localDocument && !StreamUrlResolver.isSafeHttpUrl(playlistUrl.trim())) {
                            validationError = getString(Res.string.source_err_m3u_url)
                            return
                        }
                        if (xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(xmltvUrl.trim())) {
                            validationError = getString(Res.string.source_err_xmltv_http)
                            return
                        }
                        val sanitizedHeaderVal = StreamUrlResolver.sanitizeHeaderValue(authHeaderValue)
                        if (authHeaderValue.isNotBlank() && sanitizedHeaderVal.isEmpty()) {
                            validationError = getString(Res.string.source_err_header_value)
                            return
                        }
                        if (authHeaderName.isNotBlank() && !StreamUrlResolver.isValidCustomHeaderName(authHeaderName.trim())) {
                            validationError = getString(Res.string.source_err_header_name)
                            return
                        }
                    }
                    val cleanFilter = if (sourceType == SourceType.DISPATCHARR) "" else filterExpression.trim()
                    if (!SourceFilterDsl.isValid(cleanFilter)) {
                        showAdvanced = true
                        validationError = getString(Res.string.source_err_filter)
                        return
                    }
                    val trimmedOffset = epgOffset.trim()
                    val parsedOffset = if (trimmedOffset.isEmpty()) 0 else trimmedOffset.toIntOrNull()
                    if (parsedOffset == null || parsedOffset !in -720..720) {
                        validationError = getString(Res.string.source_err_epg_offset)
                        return
                    }
                    val clampedOffset = parsedOffset
                    val trimmedCatchupOffset = catchupOffset.trim()
                    val parsedCatchupOffset = if (!sourceHasCatchupOffset(sourceType) || trimmedCatchupOffset.isEmpty()) {
                        0
                    } else {
                        trimmedCatchupOffset.toIntOrNull()
                    }
                    if (parsedCatchupOffset == null || parsedCatchupOffset !in -720..720) {
                        validationError = getString(Res.string.source_err_catchup_offset)
                        return
                    }
                    val clampedCatchupOffset = parsedCatchupOffset
                    val trimmedExpiry = manualExpiryDate.trim()
                    val parsedManualExpiry: Long? = if (trimmedExpiry.isEmpty()) {
                        null
                    } else {
                        SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec(trimmedExpiry, activeZoneId.toKotlinTimeZone())
                            ?: run {
                                validationError = getString(Res.string.source_err_expiry_date)
                                return
                            }
                    }
                    val trimmedPlaylistRef = playlistUrl.trim()
                    val chosenDocument = when {
                        sourceType != SourceType.M3U_PLAYLIST -> null
                        selectedDocument == trimmedPlaylistRef -> selectedDocument
                        LocalPlaylistReference.isFileReference(trimmedPlaylistRef) -> trimmedPlaylistRef
                        else -> null
                    }
                    if (chosenDocument != null) {
                        val docUri: String = chosenDocument
                        if (!withContext(Dispatchers.IO) { platformUi.takePersistableReadPermission(docUri) }) {
                            validationError = getString(Res.string.source_err_doc_permission)
                            return
                        }
                    }
                    val id = existing?.id ?: "src_${UUID.randomUUID().toString().take(8)}"
                    val isDispatcharr = sourceType == SourceType.DISPATCHARR
                    val dispatcharrOverride = DispatcharrEditorValidation.connectionsOverride(dispatcharrAutoConnections, maxConnections)
                    val entity = PlaylistSourceEntity(
                        id = id,
                        name = trimmedName,
                        sourceType = sourceType.name,
                        classificationMode = if (isDispatcharr) ClassificationMode.CURATED_PASSTHROUGH.name else classificationMode.name,
                        priority = if (isDispatcharr) 0 else priority,
                        maxConnections = if (isDispatcharr) {
                            DispatcharrConnectionBudget.effective(dispatcharrOverride)
                        } else {
                            maxConnections
                        },
                        includeUnmatchedGroups = if (isDispatcharr) true else includeUnmatched,
                        includeSportsReplayVod = if (isDispatcharr) false else includeSportsVod,
                        userAgent = userAgent.trim(),
                        epgOffsetMinutes = clampedOffset,
                        enabled = existing?.enabled ?: true,
                        includedGroupsJson = if (isDispatcharr) null else existing?.includedGroupsJson,
                        manualExpiryEpochSec = parsedManualExpiry,
                    )
                    val cleanHdhrSave = HdHomeRunClient.normalizeBase(hdhomerunHost)
                    val dispatcharrSecrets = if (isDispatcharr) {
                        DispatcharrEditorValidation.buildSecrets(
                            strictHttpsCredentials = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
                            url = dispatcharrUrl,
                            profile = dispatcharrProfile,
                            user = dispatcharrUser,
                            pass = dispatcharrPass,
                            autoConnections = dispatcharrAutoConnections,
                            selectedConnections = maxConnections,
                            sharedConnectionAccount = sharedConnectionAccount,
                            apiUser = dispatcharrApiUser,
                            apiPass = dispatcharrApiPass,
                            apiToken = effectiveDispatcharrToken,
                        ) ?: run {
                            validationError = getString(Res.string.source_dispatcharr_err_url)
                            return
                        }
                    } else {
                        null
                    }
                    val cleanMirrors = if (sourceType == SourceType.XTREAM) {
                        if (shouldAutoClearUneditedXtreamMirrors(
                                hasExistingSource = existing != null,
                                xtreamMirrorsEditedByUser = xtreamMirrorsEditedByUser,
                                savedPrimaryUrl = savedPrimaryNorm,
                                savedUsername = savedXtreamUserNorm,
                                savedPassword = savedXtreamPass,
                                nextPrimaryUrl = xtreamBase,
                                nextUsername = xtreamUser,
                                nextPassword = xtreamPass,
                            )
                        ) {
                            emptyList()
                        } else {
                            resolveCleanXtreamMirrorsForSave(xtreamMirrors, xtreamBase)
                        }
                    } else {
                        emptyList()
                    }
                    val secrets = dispatcharrSecrets ?: SourceSecrets(
                        portalUrl = portalUrl.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                        portalMac = portalMac.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                        portalUser = portalUser.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                        portalPassword = portalPassword.takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                        portalSerial = portalSerial.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                        portalDeviceId = portalDeviceId.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                        portalDeviceId2 = portalDeviceId2.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                        portalSignature = portalSignature.trim().takeIf { sourceType == SourceType.STALKER }.orEmpty(),
                        sharedConnectionAccount = sharedConnectionAccount.trim(),
                        configuredMaxConnections = maxConnections,
                        playlistUrl = playlistUrl.trim().takeIf { sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                        allowPrivateLanForLocalPlaylist = sourceType == SourceType.M3U_PLAYLIST &&
                            LocalPlaylistReference.isLocal(playlistUrl.trim()) && allowPlaylistLan,
                        epgUrl = xmltvUrl.trim(),
                        xtreamBaseUrl = StreamUrlResolver.normalizeXtreamBaseUrl(xtreamBase).takeIf { sourceType == SourceType.XTREAM }.orEmpty(),
                        xtreamBackupBaseUrl = cleanMirrors.firstOrNull().orEmpty(),
                        xtreamFallbackBaseUrls = cleanMirrors.drop(1),
                        xtreamUsername = xtreamUser.trim().takeIf { sourceType == SourceType.XTREAM }.orEmpty(),
                        xtreamPassword = xtreamPass.takeIf { sourceType == SourceType.XTREAM }.orEmpty(),
                        exportHeaderName = authHeaderName.trim().takeIf { sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                        exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(authHeaderValue).takeIf { sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
                        hdhomerunHost = cleanHdhrSave.takeIf { sourceType == SourceType.HDHOMERUN }.orEmpty(),
                    )
                    validationError = null
                    if (chooseGroups) {
                        pendingImport = SourceImportDraft(entity, secrets, clampedCatchupOffset, cleanFilter)
                    } else {
                        submit(entity, secrets, clampedCatchupOffset, cleanFilter)
                    }
                }

                fun attemptSave(chooseGroups: Boolean) {
                    if (saving || preparing || pendingImport != null) return
                    if (finishTyping) {
                        keyboard?.hide()
                        return
                    }
                    // Lock both actions before validation can suspend for document access or tuner discovery.
                    if (isTvEditor) pendingFocus = if (chooseGroups) chooseGroupsFocus else saveActionFocus
                    preparing = true
                    editorScope.launch {
                        try {
                            prepareSource(chooseGroups)
                        } finally {
                            preparing = false
                        }
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    DialbirdActionPill(stringResource(Res.string.common_cancel), enabled = fieldsEnabled, onClick = requestClose)
                    if (existing == null && sourceType != SourceType.DISPATCHARR && !finishTyping) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.browse_choose_groups),
                            enabled = fieldsEnabled,
                            focusRequester = chooseGroupsFocus,
                        ) { attemptSave(chooseGroups = true) }
                    }
                    DialbirdActionPill(
                        label = stringResource(
                            when {
                                saving -> Res.string.source_saving
                                finishTyping -> Res.string.common_done
                                sideActions -> Res.string.common_save
                                else -> Res.string.source_save_and_sync
                            },
                        ),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = fieldsEnabled,
                        focusRequester = saveActionFocus,
                    ) { attemptSave(chooseGroups = false) }
                }
            }
        }
    }

    pendingImport?.let { draft ->
        SourceGroupFilterDialog(
            source = draft.source,
            onLoadGroups = { onLoadDraftGroups(draft.source, draft.secrets) },
            onSaveGroups = { groups ->
                if (pendingImport === draft && !saving) {
                    pendingImport = null
                    val filtered = draft.source.copy(includedGroupsJson = SourceGroupFilter.encodeAllowedGroups(groups))
                    submit(filtered, draft.secrets, draft.catchupOffset, draft.filterExpression)
                }
            },
            onDismiss = { pendingImport = null },
        )
    }

    if (showExpiryDatePicker) {
        val minDate = kotlinx.datetime.LocalDate(SourceExpiryPolicy.MIN_YEAR, 1, 1)
        val maxDate = kotlinx.datetime.LocalDate(SourceExpiryPolicy.MAX_YEAR, 12, 31)
        val todaySeed = remember(activeKotlinZone) {
            kotlin.time.Instant.fromEpochMilliseconds(System.currentTimeMillis()).toLocalDateTime(activeKotlinZone).date
        }
        val rawSeed = SourceExpiryPolicy.parseIsoDate(manualExpiryDate) ?: todaySeed
        val seed = when {
            rawSeed < minDate -> minDate
            rawSeed > maxDate -> maxDate
            else -> rawSeed
        }
        DialbirdDatePickerDialog(
            initialDate = seed.toJavaLocalDate(),
            title = stringResource(Res.string.source_expiry_pick_date),
            onDateSelected = { chosen ->
                val chosenKtx = chosen.toKotlinLocalDate()
                val clamped = when {
                    chosenKtx < minDate -> minDate
                    chosenKtx > maxDate -> maxDate
                    else -> chosenKtx
                }
                manualExpiryDate = SourceExpiryPolicy.formatLocalDateIso(clamped)
                validationError = null
                showExpiryDatePicker = false
            },
            onDismiss = { showExpiryDatePicker = false },
        )
    }

    if (showDiscardConfirm) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.source_discard_title),
            body = stringResource(Res.string.source_discard_body),
            confirmLabel = stringResource(Res.string.source_discard),
            cancelLabel = stringResource(Res.string.source_keep_editing),
            destructive = true,
            onConfirm = {
                showDiscardConfirm = false
                onDismiss()
            },
            onDismiss = { showDiscardConfirm = false },
        )
    }
}


// Main-thread confined. A cancelled callback must never clear a newer scan's busy state.
internal class SourceDiscovery {
    private var job by mutableStateOf<kotlinx.coroutines.Job?>(null)
    val busy get() = job != null

    fun cancel() {
        val old = job
        job = null
        old?.cancel()
    }

    fun <T> start(
        scope: kotlinx.coroutines.CoroutineScope,
        scan: suspend () -> List<T>,
        publish: suspend (List<T>) -> Unit,
    ) {
        cancel()
        val next = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val result = runSuspendCatching { scan() }.getOrDefault(emptyList())
                ensureActive()
                publish(result)
            } finally {
                if (job === coroutineContext[kotlinx.coroutines.Job]) job = null
            }
        }
        job = next
        if (!next.start() && job === next) job = null
    }
}
