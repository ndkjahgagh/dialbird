package com.dialbird.app.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DialbirdDatePickerDialog
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformDialogWindowEffect
import com.dialbird.app.ui.QrMatrixCanvas
import com.dialbird.app.ui.normalizedPinOrNull
import com.dialbird.app.ui.rememberPlatformOpenDocumentUriLauncher
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.LanSetupUiState
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.SasEntryResult
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.ProviderQuota
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinTimeZone
import kotlinx.datetime.toLocalDateTime
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.clubhouseFieldColors
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import kotlinx.coroutines.delay
import java.util.TimeZone
import java.util.UUID

private val SOURCE_EDITOR_TYPES = listOf(
    SourceType.DISPATCHARR,
    SourceType.XTREAM,
    SourceType.M3U_PLAYLIST,
    SourceType.STALKER,
    SourceType.HDHOMERUN,
)

/** Catch-up offset applies to provider types with catch-up archives (not OTA tuners or Dispatcharr). */
private fun sourceHasCatchupOffset(type: SourceType): Boolean =
    type != SourceType.HDHOMERUN && type != SourceType.DISPATCHARR
private val SOURCE_PRIORITY_OPTIONS = listOf(0, 10, 20, 30)
private val SourceDialogShape = RoundedCornerShape(16.dp)
private val SourceInsetShape = RoundedCornerShape(10.dp)
private val SourceQrFrameShape = RoundedCornerShape(12.dp)

@Composable
private fun SourceFormSection(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(SourceInsetShape)
            .background(DialbirdDrawerBlack)
            .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SourceInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

internal fun parseXtreamMirrorInputs(raw: String): List<String> =
    StreamUrlResolver.parseXtreamEditorFallbackUrls(raw)
        .asSequence()
        .map { StreamUrlResolver.normalizeXtreamBaseUrl(it) }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()

internal fun formatXtreamMirrorInputs(
    backupUrl: String,
    fallbackUrls: List<String>,
): String = buildList {
    add(backupUrl)
    addAll(fallbackUrls)
}
    .asSequence()
    .map { StreamUrlResolver.normalizeXtreamBaseUrl(it) }
    .filter { it.isNotEmpty() }
    .distinct()
    .joinToString(", ")

internal fun resolveCleanXtreamMirrorsForSave(
    rawMirrors: String,
    primaryBaseUrl: String,
): List<String> {
    val cleanPrimary = StreamUrlResolver.normalizeXtreamBaseUrl(primaryBaseUrl)
    return parseXtreamMirrorInputs(rawMirrors)
        .filter { it != cleanPrimary }
        .distinct()
}

internal fun shouldAutoClearUneditedXtreamMirrors(
    hasExistingSource: Boolean,
    xtreamMirrorsEditedByUser: Boolean,
    savedPrimaryUrl: String,
    savedUsername: String,
    savedPassword: String,
    nextPrimaryUrl: String,
    nextUsername: String,
    nextPassword: String,
): Boolean {
    if (!hasExistingSource || xtreamMirrorsEditedByUser) return false
    val prevPrimary = StreamUrlResolver.normalizeXtreamBaseUrl(savedPrimaryUrl)
    val nextPrimary = StreamUrlResolver.normalizeXtreamBaseUrl(nextPrimaryUrl)
    return nextPrimary != prevPrimary ||
        nextUsername.trim() != savedUsername.trim() ||
        nextPassword != savedPassword
}

data class SourceEditorTarget(
    val existing: PlaylistSourceEntity?,
    val presetType: SourceType,
)

data class SourceEditorDraft(
    val existingSourceId: String? = null,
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
    val xtreamMirrors: String = "",
    val xtreamMirrorsEditedByUser: Boolean = false,
    val xtreamUser: String,
    val xtreamPass: String,
    val sharedConnectionAccount: String,
    val selectedDocument: String?,
    val hdhomerunHost: String = "",
    val manualExpiryDate: String = "",
    val catchupOffset: String = "",
    val dispatcharrUrl: String = "",
    val dispatcharrProfile: String = "",
    val dispatcharrUser: String = "",
    val dispatcharrPass: String = "",
    val dispatcharrApiUser: String = "",
    val dispatcharrApiPass: String = "",
    val dispatcharrApiToken: String = "",
    val dispatcharrAutoConnections: Boolean = true,
) {
    override fun toString() = "SourceEditorDraft([redacted])"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SourceEditorDialog(
    target: SourceEditorTarget,
    secretStore: SourceSecretProvider,
    onDismiss: () -> Unit,
    onSave: (PlaylistSourceEntity, SourceSecrets, (Boolean) -> Unit) -> Unit,
    initialDraft: SourceEditorDraft? = null,
    onDraftChanged: ((SourceEditorDraft) -> Unit)? = null,
    onDiscoverHdHomeRun: (suspend () -> List<DiscoveredHdHomeRunTuner>)? = null,
    onTestDispatcharr: (suspend (url: String, profile: String, user: String, pass: String, apiUser: String, apiPass: String, apiToken: String) -> DispatcharrProbeResult)? = null,
    onDiscoverDispatcharr: (suspend () -> List<DiscoveredDispatcharr>)? = null,
    onProbeHdHomeRun: (suspend (String) -> HdHomeRunDiscoverInfo?)? = null,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    initialCatchupOffsetMinutes: Int = 0,
    onCatchupOffsetSaved: (String, Int) -> Unit = { _, _ -> },
) {
    val selectedTypeFocus = remember { FocusRequester() }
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
    val existingSecretsState by androidx.compose.runtime.produceState<Pair<Boolean, SourceSecrets?>>(
        initialValue = (existingId == null) to if (existingId == null) SourceSecrets() else null,
        key1 = existingId,
    ) {
        if (existingId != null) {
            val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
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
            initialDraft?.name ?: existing?.name ?: defaultNamesByType.getValue(presetType)
        )
    }
    var nameEditedByUser by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.nameEditedByUser ?: false)
    }
    var showAdvanced by remember(existingId, presetType) { mutableStateOf(initialDraft?.showAdvanced ?: false) }
    var priority by remember(existingId, presetType) { mutableIntStateOf(initialDraft?.priority ?: existing?.priority ?: 10) }
    // Server-managed Dispatcharr uses zero in storage. Keep the manual field valid if the source type changes.
    val existingManualLimit = (existingSecrets.configuredMaxConnections ?: existing?.maxConnections ?: 1).coerceAtLeast(1)
    var maxConnections by remember(existingId, presetType) {
        mutableIntStateOf((initialDraft?.maxConnections ?: existingManualLimit).coerceAtLeast(1))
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
    var catchupOffset by remember(existingId, presetType) {
        mutableStateOf(
            initialDraft?.catchupOffset?.takeIf { it.isNotEmpty() }
                ?: initialCatchupOffsetMinutes.toString(),
        )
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
    // A DISPATCHARR source stores its optional XC credentials in xtreamUsername/xtreamPassword; keep them out of the
    // Xtream fields so switching the type pill never carries them over to another provider.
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
    val initialMirrorsText = remember(existingId, presetType, initialDraft) {
        initialDraft?.xtreamMirrors
            ?: formatXtreamMirrorInputs(existingSecrets.xtreamBackupBaseUrl, existingSecrets.xtreamFallbackBaseUrls)
    }
    var xtreamMirrors by remember(existingId, presetType) { mutableStateOf(initialMirrorsText) }
    var xtreamMirrorsEditedByUser by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.xtreamMirrorsEditedByUser ?: false)
    }
    val existingDispatcharrUser = if (existingIsDispatcharr) existingSecrets.xtreamUsername else ""
    val existingDispatcharrPass = if (existingIsDispatcharr) existingSecrets.xtreamPassword else ""
    val existingDispatcharrApiUser = if (existingIsDispatcharr) existingSecrets.dispatcharrApiUsername else ""
    val existingDispatcharrApiPass = if (existingIsDispatcharr) existingSecrets.dispatcharrApiPassword else ""
    val existingDispatcharrApiToken = if (existingIsDispatcharr) existingSecrets.dispatcharrApiToken else ""
    val existingDispatcharrAuto = !existingIsDispatcharr || existingSecrets.configuredMaxConnections == null
    var xtreamUser by remember(existingId, presetType) { mutableStateOf(initialDraft?.xtreamUser ?: existingXtreamUser) }
    var xtreamPass by remember(existingId, presetType) { mutableStateOf(initialDraft?.xtreamPass ?: existingXtreamPass) }
    fun maybeClearUneditedXtreamMirrors(
        nextBase: String = xtreamBase,
        nextUser: String = xtreamUser,
        nextPass: String = xtreamPass,
    ) {
        // An untouched mirror from a pasted order belongs to that login only.
        val editingPastedLogin = existing == null && !xtreamMirrorsEditedByUser && xtreamMirrors.isNotEmpty()
        if (editingPastedLogin || shouldAutoClearUneditedXtreamMirrors(
                hasExistingSource = existing != null,
                xtreamMirrorsEditedByUser = xtreamMirrorsEditedByUser,
                savedPrimaryUrl = savedPrimaryNorm,
                savedUsername = savedXtreamUserNorm,
                savedPassword = savedXtreamPass,
                nextPrimaryUrl = nextBase,
                nextUsername = nextUser,
                nextPassword = nextPass,
            )
        ) {
            xtreamBackup = ""
            xtreamMirrors = ""
        }
    }
    var dispatcharrUrl by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.dispatcharrUrl ?: existingSecrets.dispatcharrUrl)
    }
    var dispatcharrProfile by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.dispatcharrProfile ?: existingSecrets.dispatcharrProfile)
    }
    var dispatcharrUser by remember(existingId, presetType) { mutableStateOf(initialDraft?.dispatcharrUser ?: existingDispatcharrUser) }
    var dispatcharrPass by remember(existingId, presetType) { mutableStateOf(initialDraft?.dispatcharrPass ?: existingDispatcharrPass) }
    var dispatcharrApiUser by remember(existingId, presetType) { mutableStateOf(initialDraft?.dispatcharrApiUser ?: existingDispatcharrApiUser) }
    var dispatcharrApiPass by remember(existingId, presetType) { mutableStateOf(initialDraft?.dispatcharrApiPass ?: existingDispatcharrApiPass) }
    var dispatcharrApiToken by remember(existingId, presetType) { mutableStateOf(initialDraft?.dispatcharrApiToken ?: existingDispatcharrApiToken) }
    var showDispatcharrApiSecrets by remember(existingId, presetType) { mutableStateOf(false) }
    var dispatcharrAutoConnections by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.dispatcharrAutoConnections ?: existingDispatcharrAuto)
    }
    var showDispatcharrPass by remember(existingId, presetType) { mutableStateOf(false) }
    var testingDispatcharr by remember(existingId, presetType) { mutableStateOf(false) }
    var dispatcharrTestSeq by remember(existingId, presetType) { mutableIntStateOf(0) }
    var dispatcharrTestMessage by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    var dispatcharrTestOk by remember(existingId, presetType) { mutableStateOf(false) }
    var findingDispatcharr by remember(existingId, presetType) { mutableStateOf(false) }
    var discoveredDispatcharr by remember(existingId, presetType) { mutableStateOf<List<DiscoveredDispatcharr>>(emptyList()) }
    var dispatcharrFindNotice by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    // HDHomeRun type pointed at Dispatcharr's /hdhr emulation (from a LAN scan or the probe run on Save).
    var hdhrLooksLikeDispatcharr by remember(existingId, presetType) { mutableStateOf(false) }
    var hdhrSaveProbeDone by remember(existingId, presetType) { mutableStateOf(false) }
    var sharedConnectionAccount by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.sharedConnectionAccount ?: existingSecrets.sharedConnectionAccount)
    }
    var selectedDocument by remember(existingId, presetType) { mutableStateOf(initialDraft?.selectedDocument) }
    val activeZoneId = remember(activeTimeZone) { activeTimeZone.toZoneId() }
    val activeKotlinZone = remember(activeZoneId) { activeZoneId.toKotlinTimeZone() }
    val activeLocale = rememberActiveDialbirdLocale()
    val palette = LocalDialbirdColors.current
    val initialManualExpiryDate = remember(existingId, existing?.manualExpiryEpochSec, activeKotlinZone) {
        SourceExpiryPolicy.formatEpochSecToIsoDate(existing?.manualExpiryEpochSec, activeKotlinZone)
    }
    var manualExpiryDate by remember(existingId, presetType) {
        mutableStateOf(initialDraft?.manualExpiryDate ?: initialManualExpiryDate)
    }
    var hdhomerunHost by remember(existingId, presetType) { mutableStateOf(initialDraft?.hdhomerunHost ?: existingSecrets.hdhomerunHost) }
    var scanningHdhr by remember(existingId, presetType) { mutableStateOf(false) }
    var discoveredTuners by remember(existingId, presetType) { mutableStateOf<List<DiscoveredHdHomeRunTuner>>(emptyList()) }
    var hdhrScanNotice by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    val editorScope = rememberCoroutineScope()
    var showXtreamPass by remember(existingId, presetType) { mutableStateOf(false) }
    var showPortalPass by remember(existingId, presetType) { mutableStateOf(false) }
    var showAuthHeaderVal by remember(existingId, presetType) { mutableStateOf(false) }
    var saving by remember(existingId, presetType) { mutableStateOf(false) }
    var validationError by remember(existingId, presetType) { mutableStateOf<String?>(null) }
    var showDiscardConfirm by remember(existingId, presetType) { mutableStateOf(false) }
    var showExpiryDatePicker by remember(existingId, presetType) { mutableStateOf(false) }
    var skipDraftPersist by remember(existingId, presetType) { mutableStateOf(false) }

    fun dismissCleanly() {
        skipDraftPersist = true
        onDismiss()
    }

    val currentOnDraftChanged by rememberUpdatedState(onDraftChanged)
    val buildDraft by rememberUpdatedState(
        newValue = {
            SourceEditorDraft(
                existingSourceId = existingId,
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
                xtreamBackup = parseXtreamMirrorInputs(xtreamMirrors).firstOrNull().orEmpty(),
                xtreamMirrors = xtreamMirrors,
                xtreamMirrorsEditedByUser = xtreamMirrorsEditedByUser,
                xtreamUser = xtreamUser,
                xtreamPass = xtreamPass,
                sharedConnectionAccount = sharedConnectionAccount,
                selectedDocument = selectedDocument,
                hdhomerunHost = hdhomerunHost,
                manualExpiryDate = manualExpiryDate,
                catchupOffset = catchupOffset,
                dispatcharrUrl = dispatcharrUrl,
                dispatcharrProfile = dispatcharrProfile,
                dispatcharrUser = dispatcharrUser,
                dispatcharrPass = dispatcharrPass,
                dispatcharrApiUser = dispatcharrApiUser,
                dispatcharrApiPass = dispatcharrApiPass,
                dispatcharrApiToken = dispatcharrApiToken,
                dispatcharrAutoConnections = dispatcharrAutoConnections,
            )
        },
    )
    DisposableEffect(existingId, presetType) {
        onDispose {
            if (!skipDraftPersist) {
                currentOnDraftChanged?.invoke(buildDraft())
            }
        }
    }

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

    val requestClose = {
        if (!saving) {
            if (isDirty) showDiscardConfirm = true else dismissCleanly()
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
        val isTvEditor = com.dialbird.app.ui.theme.LocalIsTvDevice.current
        val viewportWidth = maxWidth
        val viewportHeight = maxHeight
        val compactHeight = viewportHeight < 420.dp
        // Single-column stacked fields on TV guarantee linear D-pad Up/Down traversal (U-ST1).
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

                androidx.compose.runtime.LaunchedEffect(Unit) {
                    if (isTvEditor) {
                        androidx.compose.runtime.withFrameNanos { }
                        runCatching { selectedTypeFocus.requestFocus() }
                    }
                }
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SOURCE_EDITOR_TYPES.forEach { st ->
                        val lbl = stringResource(DialbirdStringMappers.sourceTypeLabelRes(st))
                        DialbirdActionPill(
                            lbl,
                            selected = sourceType == st,
                            selectable = true,
                            enabled = !saving && !testingDispatcharr,
                            focusRequester = if (sourceType == st) selectedTypeFocus else null,
                        ) {
                            sourceType = st
                            validationError = null
                            dispatcharrTestSeq++
                            if (existing == null && !nameEditedByUser) {
                                name = defaultNamesByType.getValue(st)
                            }
                        }
                    }
                }

                val canPasteXtream = sourceType == SourceType.XTREAM && existing == null && !saving &&
                    xtreamBase.isEmpty() && xtreamUser.isEmpty() && xtreamPass.isEmpty() &&
                    xtreamMirrors.isEmpty() && xtreamBackup.isEmpty() && xmltvUrl.isEmpty() &&
                    sharedConnectionAccount.isEmpty()
                SourceTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        nameEditedByUser = true
                    },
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
                            }
                        ),
                )

                if (sourceType == SourceType.XTREAM) {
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
                                xtreamMirrors = setup.backup
                                xtreamBackup = setup.backup
                                xtreamMirrorsEditedByUser = false
                                if (isTvEditor) xtreamServerFocus.requestFocus()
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
                    ) { showXtreamPass = !showXtreamPass }
                    SourceTextField(
                        value = xtreamMirrors,
                        onValueChange = {
                            xtreamMirrors = it
                            xtreamMirrorsEditedByUser = true
                            xtreamBackup = parseXtreamMirrorInputs(it).firstOrNull().orEmpty()
                        },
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
                } else if (sourceType == SourceType.STALKER) {
                    SourceTextField(portalUrl, { portalUrl = it }, modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), forceLtr = true,
                        label = { Text(stringResource(Res.string.source_field_portal_url)) }, colors = editorFieldColors())
                    SourceTextField(portalMac, { portalMac = it }, modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight), singleLine = true, forceLtr = true,
                        label = { Text(stringResource(Res.string.source_field_portal_mac)) }, placeholder = { Text(stringResource(Res.string.source_mac_placeholder)) }, colors = editorFieldColors())
                    SourceTextField(portalUser, { portalUser = it }, modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight), singleLine = true, forceLtr = true,
                        label = { Text(stringResource(Res.string.source_field_portal_user)) }, colors = editorFieldColors())
                    SourceTextField(portalPassword, { portalPassword = it }, modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight), singleLine = true, forceLtr = true,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                        visualTransformation = if (showPortalPass) VisualTransformation.None else PasswordVisualTransformation(),
                        label = { Text(stringResource(Res.string.source_field_portal_password)) }, colors = editorFieldColors())
                    DialbirdActionPill(
                        label = stringResource(if (showPortalPass) Res.string.source_hide_portal_password else Res.string.source_show_portal_password),
                        selected = showPortalPass,
                    ) { showPortalPass = !showPortalPass }
                    SourceTextField(xmltvUrl, { xmltvUrl = it },
                        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight).focusProperties { down = smartClassifierFocus },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), forceLtr = true,
                        label = { Text(stringResource(Res.string.source_field_xmltv_override)) }, colors = editorFieldColors())
                } else if (sourceType == SourceType.DISPATCHARR) {
                    Text(
                        text = stringResource(Res.string.source_dispatcharr_description),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                    )
                    SourceTextField(
                        value = dispatcharrUrl,
                        onValueChange = {
                            dispatcharrUrl = it
                            dispatcharrTestSeq++
                            testingDispatcharr = false
                            dispatcharrTestMessage = null
                            validationError = null
                        },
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
                            dispatcharrTestSeq++
                            testingDispatcharr = false
                            dispatcharrTestMessage = null
                        },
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
                                dispatcharrTestSeq++
                                testingDispatcharr = false
                                dispatcharrTestMessage = null
                                validationError = null
                            },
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
                                dispatcharrTestSeq++
                                testingDispatcharr = false
                                dispatcharrTestMessage = null
                                validationError = null
                            },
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
                                dispatcharrTestSeq++
                                testingDispatcharr = false
                                dispatcharrTestMessage = null
                                validationError = null
                            },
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
                                dispatcharrTestSeq++
                                testingDispatcharr = false
                                dispatcharrTestMessage = null
                                validationError = null
                            },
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
                            dispatcharrTestSeq++
                            testingDispatcharr = false
                            dispatcharrTestMessage = null
                            validationError = null
                        },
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
                        ) { showDispatcharrPass = !showDispatcharrPass }
                        DialbirdActionPill(
                            label = stringResource(if (showDispatcharrApiSecrets) Res.string.source_dispatcharr_hide_api_creds else Res.string.source_dispatcharr_show_api_creds),
                            selected = showDispatcharrApiSecrets,
                        ) { showDispatcharrApiSecrets = !showDispatcharrApiSecrets }
                        if (onTestDispatcharr != null) {
                            DialbirdActionPill(
                                label = stringResource(if (testingDispatcharr) Res.string.source_dispatcharr_testing else Res.string.source_dispatcharr_test),
                                selected = true,
                                accentTint = DialbirdGold,
                                enabled = !testingDispatcharr && !saving,
                            ) {
                            editorScope.launch {
                                val inputError = DispatcharrEditorValidation.validate(
                                    dispatcharrUrl,
                                    dispatcharrUser,
                                    dispatcharrPass,
                                    strictHttpsCredentials = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
                                    apiUser = dispatcharrApiUser,
                                    apiPass = dispatcharrApiPass,
                                    apiToken = dispatcharrApiToken,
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
                                val apiToken = dispatcharrApiToken
                                val result = try {
                                    onTestDispatcharr(url, profile, user, pass, apiUser, apiPass, apiToken)
                                } catch (c: kotlinx.coroutines.CancellationException) {
                                    if (testSeq == dispatcharrTestSeq) testingDispatcharr = false
                                    throw c
                                } catch (_: Exception) {
                                    DispatcharrProbeResult(ok = false, error = com.dialbird.app.data.ingest.DispatcharrProbeError.UNREACHABLE)
                                }
                                if (testSeq != dispatcharrTestSeq) return@launch
                                testingDispatcharr = false
                                dispatcharrTestOk = result.ok
                                dispatcharrTestMessage = if (result.ok) {
                                    val version = result.version.ifBlank { "?" }
                                    val tuners = result.tunerCount
                                    val baseMsg = if (tuners != null) {
                                        getString(Res.string.source_dispatcharr_test_ok, version, tuners, result.channelCount)
                                    } else {
                                        getString(Res.string.source_dispatcharr_test_ok_no_tuners, version, result.channelCount)
                                    }
                                    val dvrErr = result.dvrError
                                    val dvrSuffix = when {
                                        !dvrErr.isNullOrBlank() -> " · ${getString(Res.string.source_dispatcharr_dvr_status_err, dvrErr)}"
                                        result.dvrPrivilege == com.dialbird.app.data.ingest.DispatcharrDvrPrivilege.MANAGE ->
                                            " · ${getString(Res.string.source_dispatcharr_dvr_status_manage)}"
                                        result.dvrPrivilege == com.dialbird.app.data.ingest.DispatcharrDvrPrivilege.VIEW ->
                                            " · ${getString(Res.string.source_dispatcharr_dvr_status_view)}"
                                        result.dvrPrivilege == com.dialbird.app.data.ingest.DispatcharrDvrPrivilege.NONE ->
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
                                enabled = !findingDispatcharr,
                            ) {
                                findingDispatcharr = true
                                dispatcharrFindNotice = null
                                editorScope.launch {
                                    val found = try {
                                        onDiscoverDispatcharr()
                                    } catch (c: kotlinx.coroutines.CancellationException) {
                                        throw c
                                    } catch (_: Exception) {
                                        emptyList()
                                    }
                                    discoveredDispatcharr = found
                                    findingDispatcharr = false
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
                                ) {
                                    dispatcharrUrl = server.baseUrl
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
                } else if (sourceType == SourceType.HDHOMERUN) {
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
                                enabled = !scanningHdhr,
                            ) {
                                scanningHdhr = true
                                hdhrScanNotice = null
                                editorScope.launch {
                                    val found = runSuspendCatching { onDiscoverHdHomeRun() }.getOrDefault(emptyList())
                                    discoveredTuners = found
                                    scanningHdhr = false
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
                                ) {
                                    hdhomerunHost = tunerBase
                                    if (!nameEditedByUser) name = tuner.friendlyName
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
                            hdhrLooksLikeDispatcharr = false
                            hdhrSaveProbeDone = false
                            validationError = null
                        },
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
                } else {
                    val copyUrlFirstErr = stringResource(Res.string.source_err_copy_url_first)
                    val openDocErr = stringResource(Res.string.err_source_save_failed)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DialbirdActionPill(stringResource(Res.string.source_paste_url), focusRequester = pasteUrlFocus) {
                            val pasted = platformUi.readClipboardText().trim()
                            if (pasted.isEmpty()) validationError = copyUrlFirstErr
                            else { playlistUrl = pasted; validationError = null }
                        }
                        DialbirdActionPill(stringResource(Res.string.source_open_playlist_file)) {
                            runCatching { documentPicker(arrayOf("*/*")) }
                                .onFailure { validationError = openDocErr }
                        }
                    }
                    SourceTextField(
                        value = playlistUrl,
                        onValueChange = { playlistUrl = it },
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
                            ) { dispatcharrAutoConnections = true }
                            (1..ProviderQuota.DEVICE_LIMIT).forEach { c ->
                                DialbirdActionPill(
                                    stringResource(Res.string.source_streams_count_short, c),
                                    selected = !dispatcharrAutoConnections && maxConnections == c,
                                    selectable = true,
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
                                focusRequester = smartClassifierFocus,
                            ) { classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER }
                            DialbirdActionPill(
                                stringResource(Res.string.source_keep_playlist_groups),
                                selected = classificationMode == ClassificationMode.CURATED_PASSTHROUGH,
                                selectable = true,
                            ) {
                                classificationMode = ClassificationMode.CURATED_PASSTHROUGH
                            }
                        }
                        if (classificationMode == ClassificationMode.RAW_PROVIDER_SMART_FILTER) {
                            SettingToggleRow(
                                title = stringResource(Res.string.source_other_groups_title),
                                subtitle = stringResource(Res.string.source_other_groups_sub),
                                checked = includeUnmatched,
                                handleTvConfirmKey = true,
                                onCheckedChange = { includeUnmatched = it },
                            )
                        }
                        SettingToggleRow(
                            title = stringResource(Res.string.source_sports_replays_title),
                            subtitle = stringResource(
                                if (sourceType != SourceType.M3U_PLAYLIST) Res.string.source_sports_replays_provider_sub
                                else Res.string.source_sports_replays_m3u_sub
                            ),
                            checked = includeSportsVod,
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
                    modifier = if (!showAdvanced) Modifier.focusProperties { down = saveActionFocus } else Modifier,
                ) { showAdvanced = !showAdvanced }
                if (showAdvanced) {
                    val isSingleColumn = fieldWidth >= 0.99f
                    val hasCatchupOffset = sourceHasCatchupOffset(sourceType)
                    SourceFormSection {
                        // Dispatcharr rows never merge with other sources (unique canonical keys), so priority is moot.
                        if (sourceType != SourceType.DISPATCHARR) {
                            Text(stringResource(Res.string.source_priority_title), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                modifier = Modifier.selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SOURCE_PRIORITY_OPTIONS.forEach { p ->
                                    DialbirdActionPill("$p", selected = priority == p, selectable = true) { priority = p }
                                }
                            }
                        }
                        SourceTextField(
                            value = sharedConnectionAccount,
                            onValueChange = { sharedConnectionAccount = it },
                            label = { Text(stringResource(Res.string.source_shared_conn_label)) },
                            supportingText = { Text(stringResource(Res.string.source_shared_conn_hint)) },
                            singleLine = true, colors = editorFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .followEditorFocus(viewportWidth, viewportHeight)
                                .focusProperties {
                                    down = if (sourceType == SourceType.M3U_PLAYLIST) headerNameFocus else uaPresetFocus
                                },
                        )
                        if (sourceType == SourceType.M3U_PLAYLIST) {
                            // UI-P0-03: Preserve linear 1-column TV D-pad Down chain (headerName -> headerValue -> toggle).
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SourceTextField(
                                    value = authHeaderName,
                                    onValueChange = { authHeaderName = it },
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
                        UserAgentPresetRow(
                            currentUserAgent = userAgent,
                            includeDefaultOption = true,
                            firstChipFocusRequester = uaPresetFocus,
                            chipFocusModifier = Modifier.focusProperties { down = userAgentFocus },
                            onSelectUserAgent = { userAgent = it },
                        )
                        // UI-P0-03: Preserve linear 1-column TV D-pad Down chain (userAgent -> epgOffset -> Save).
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SourceTextField(
                                value = userAgent,
                                onValueChange = { userAgent = it },
                                label = { Text(stringResource(Res.string.source_ua_override_label)) },
                                singleLine = true,
                                forceLtr = true,
                                colors = editorFieldColors(),
                                modifier = Modifier
                                    .fillMaxWidth(fieldWidth)
                                    .focusRequester(userAgentFocus)
                                    .followEditorFocus(viewportWidth, viewportHeight)
                                    .focusProperties {
                                        up = uaPresetFocus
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
                    // Plain http to a LAN Dispatcharr is the normal setup; only public cleartext warns.
                    SourceType.DISPATCHARR -> DispatcharrEditorValidation.shouldWarnCleartext(dispatcharrUrl, dispatcharrUser, dispatcharrPass)
                }
                // UI-P0-02 & UI-P1-19: Keep validation error & HTTP warning scrollable inside weight(1f, fill = false)
                // so pinned Save/Cancel actions and form fields are never crushed to 0dp on short landscape IME windows.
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
                suspend fun attemptSave() {
                    if (saving) return
                    if (finishTyping) { keyboard?.hide(); return }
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
                            saving = true
                            editorScope.launch {
                                val info = try {
                                    probe(cleanHdhr)
                                } catch (c: kotlinx.coroutines.CancellationException) {
                                    throw c
                                } catch (_: Exception) {
                                    null
                                } finally {
                                    saving = false
                                }
                                if (cleanHdhr != HdHomeRunClient.normalizeBase(hdhomerunHost)) {
                                    return@launch
                                }
                                if (info != null && DispatcharrUrls.looksLikeDispatcharr(info.friendlyName)) {
                                    hdhrLooksLikeDispatcharr = true
                                    validationError = getString(Res.string.source_hdhr_dispatcharr_hint)
                                } else {
                                    attemptSave()
                                }
                            }
                            return
                        }
                    } else if (sourceType == SourceType.DISPATCHARR) {
                        val dspError = DispatcharrEditorValidation.validate(
                            dispatcharrUrl,
                            dispatcharrUser,
                            dispatcharrPass,
                            strictHttpsCredentials = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
                            apiUser = dispatcharrApiUser,
                            apiPass = dispatcharrApiPass,
                            apiToken = dispatcharrApiToken,
                        )
                        if (dspError != null) {
                            validationError = getString(dspError)
                            return
                        }
                    } else {
                        val playlistRef = playlistUrl.trim()
                        // Desktop resolves the path on disk (may block on network/mapped drives): keep it off the UI thread.
                        val localDocument = selectedDocument == playlistRef || withContext(Dispatchers.IO) { platformUi.hasPersistedReadPermission(playlistRef) }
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
                    // Picked documents, and file paths the user typed (they only get here after the platform accepted
                    // them as readable local documents above), are recorded as user-chosen so a backup restore may
                    // later reference them. Typed content:// URIs keep their existing grant and are not re-taken.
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
                    // Dispatcharr is the source of truth: passthrough mapping, no smart filters, no group filter.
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
                            apiToken = dispatcharrApiToken,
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
                        sharedConnectionAccount = sharedConnectionAccount.trim(),
                        configuredMaxConnections = maxConnections,
                        playlistUrl = playlistUrl.trim().takeIf { sourceType == SourceType.M3U_PLAYLIST }.orEmpty(),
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
                    saving = true
                    onSave(entity, secrets) { success ->
                        saving = false
                        if (success) {
                            onCatchupOffsetSaved(entity.id, clampedCatchupOffset)
                            dismissCleanly()
                        } else {
                            editorScope.launch {
                                validationError = getString(Res.string.source_err_save_failed)
                            }
                        }
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    DialbirdActionPill(stringResource(Res.string.common_cancel), enabled = !saving, onClick = requestClose)
                    DialbirdActionPill(
                        label = stringResource(
                            when {
                                saving -> Res.string.source_saving
                                finishTyping -> Res.string.common_done
                                sideActions -> Res.string.common_save
                                else -> Res.string.source_save_and_sync
                            }
                        ),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !saving,
                        focusRequester = saveActionFocus,
                    ) { editorScope.launch { attemptSave() } }
                }
            }
        }
    }
    if (showExpiryDatePicker) {
        val minDate = kotlinx.datetime.LocalDate(SourceExpiryPolicy.MIN_YEAR, 1, 1)
        val maxDate = kotlinx.datetime.LocalDate(SourceExpiryPolicy.MAX_YEAR, 12, 31)
        val todaySeed = remember(activeKotlinZone) {
            kotlinx.datetime.Instant.fromEpochMilliseconds(System.currentTimeMillis()).toLocalDateTime(activeKotlinZone).date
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
                dismissCleanly()
            },
            onDismiss = { showDiscardConfirm = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceExpirySection(
    existing: PlaylistSourceEntity?,
    sourceType: SourceType,
    manualExpiryDate: String,
    onManualExpiryDateChange: (String) -> Unit,
    onOpenDatePicker: () -> Unit,
    activeZoneId: java.time.ZoneId,
    activeLocale: java.util.Locale,
    isTvEditor: Boolean,
    viewportWidth: Dp,
    viewportHeight: Dp,
) {
    val palette = LocalDialbirdColors.current
    val activeKotlinZone = remember(activeZoneId) { activeZoneId.toKotlinTimeZone() }
    val minuteClockSec = LocalMinuteClockEpoch.current / 1000L
    SourceFormSection {
        Text(stringResource(Res.string.source_expiry_section_title), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        val providerExpirySec = existing?.accountExpiryEpochSec?.takeIf { it > 0L && sourceType == SourceType.XTREAM }
        if (providerExpirySec != null) {
            val providerFormatted = remember(providerExpirySec, activeZoneId, activeLocale) {
                LocaleFormatters.formatFullDate(
                    epochMillis = providerExpirySec * 1000L,
                    zoneId = activeZoneId,
                    locale = activeLocale,
                )
            }
            Text(
                text = stringResource(
                    if (manualExpiryDate.isBlank()) Res.string.source_expiry_provider_auto_note
                    else Res.string.source_expiry_provider_override_note,
                    providerFormatted,
                ),
                color = DialbirdTextSubtle,
                fontSize = 12.sp,
            )
        }
        val trimmedExpiryPreview = manualExpiryDate.trim()
        val parsedExpiryPreview = remember(trimmedExpiryPreview, activeKotlinZone) {
            if (trimmedExpiryPreview.isEmpty()) null
            else SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec(trimmedExpiryPreview, activeKotlinZone)
        }
        val expiryInvalid = trimmedExpiryPreview.isNotEmpty() && parsedExpiryPreview == null
        SourceTextField(
            value = manualExpiryDate,
            onValueChange = onManualExpiryDateChange,
            label = { Text(stringResource(Res.string.source_expiry_date_label)) },
            placeholder = { Text(stringResource(Res.string.source_expiry_date_placeholder), color = DialbirdTextSubtle, fontSize = 13.sp) },
            isError = expiryInvalid,
            supportingText = {
                when {
                    trimmedExpiryPreview.isEmpty() -> {
                        Text(stringResource(Res.string.source_expiry_date_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
                    }
                    parsedExpiryPreview != null -> {
                        val previewStatus = SourceExpiryPolicy.classify(parsedExpiryPreview, nowEpochSec = minuteClockSec)
                        val formattedPreview = LocaleFormatters.formatFullDate(
                            epochMillis = parsedExpiryPreview * 1000L,
                            zoneId = activeZoneId,
                            locale = activeLocale,
                        )
                        val previewColor = when (previewStatus) {
                            SourceExpiryStatus.EXPIRED -> DialbirdRose
                            SourceExpiryStatus.EXPIRING_SOON -> palette.warning
                            else -> DialbirdLiveGreen
                        }
                        val previewRes = when (previewStatus) {
                            SourceExpiryStatus.EXPIRED -> Res.string.source_expiry_expired
                            SourceExpiryStatus.EXPIRING_SOON -> Res.string.source_expiry_expires_soon
                            else -> Res.string.source_expiry_expires
                        }
                        Text(stringResource(previewRes, formattedPreview), color = previewColor, fontSize = 12.sp)
                    }
                    else -> {
                        Text(stringResource(Res.string.source_err_expiry_date), color = DialbirdRose, fontSize = 12.sp)
                    }
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            singleLine = true,
            forceLtr = true,
            colors = editorFieldColors(),
            modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        )
        val todayLocal = remember(minuteClockSec, activeKotlinZone) {
            kotlinx.datetime.Instant.fromEpochSeconds(minuteClockSec).toLocalDateTime(activeKotlinZone).date
        }
        val preset30d = remember(todayLocal) { SourceExpiryPolicy.presetDateIso(todayLocal, days = 30) }
        val preset90d = remember(todayLocal) { SourceExpiryPolicy.presetDateIso(todayLocal, days = 90) }
        val preset6m = remember(todayLocal) { SourceExpiryPolicy.presetDateIso(todayLocal, months = 6) }
        val preset1y = remember(todayLocal) { SourceExpiryPolicy.presetDateIso(todayLocal, months = 12) }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!isTvEditor) {
                DialbirdActionPill(stringResource(Res.string.source_expiry_pick_date), onClick = onOpenDatePicker)
            }
            DialbirdActionPill(
                label = stringResource(Res.string.source_expiry_preset_30d),
                selected = trimmedExpiryPreview == preset30d,
            ) { onManualExpiryDateChange(preset30d) }
            DialbirdActionPill(
                label = stringResource(Res.string.source_expiry_preset_90d),
                selected = trimmedExpiryPreview == preset90d,
            ) { onManualExpiryDateChange(preset90d) }
            DialbirdActionPill(
                label = stringResource(Res.string.source_expiry_preset_6m),
                selected = trimmedExpiryPreview == preset6m,
            ) { onManualExpiryDateChange(preset6m) }
            DialbirdActionPill(
                label = stringResource(Res.string.source_expiry_preset_1y),
                selected = trimmedExpiryPreview == preset1y,
            ) { onManualExpiryDateChange(preset1y) }
            if (manualExpiryDate.isNotBlank()) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_clear),
                    accentTint = DialbirdRose,
                ) { onManualExpiryDateChange("") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UserAgentPresetRow(
    currentUserAgent: String,
    includeDefaultOption: Boolean,
    firstChipFocusRequester: FocusRequester? = null,
    chipFocusModifier: Modifier = Modifier,
    onSelectUserAgent: (String) -> Unit,
) {
    val trimmed = currentUserAgent.trim()
    val matchedId = UserAgentPresets.matchingPreset(trimmed)?.id
    FlowRow(
        modifier = Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (includeDefaultOption) {
            DialbirdActionPill(
                label = stringResource(Res.string.source_ua_preset_default),
                selected = trimmed.isEmpty(),
                selectable = true,
                accentTint = DialbirdGold,
                focusRequester = firstChipFocusRequester,
                modifier = chipFocusModifier,
            ) { onSelectUserAgent("") }
        }
        UserAgentPresets.PRESETS.forEachIndexed { idx, preset ->
            val requester = if (!includeDefaultOption && idx == 0) firstChipFocusRequester else null
            DialbirdActionPill(
                label = preset.label,
                selected = matchedId == preset.id,
                selectable = true,
                accentTint = DialbirdGold,
                focusRequester = requester,
                modifier = chipFocusModifier,
            ) { onSelectUserAgent(preset.userAgent) }
        }
    }
}

@Composable
private fun SourceTextField(
    value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier,
    singleLine: Boolean = true, label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null, supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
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
        isError = isError,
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
        val minBodyHeight = if (sideActions) 0 else minOf(96.dp.roundToPx(), height / 2)
        val maxActionHeight = if (sideActions) {
            height.coerceAtLeast(1)
        } else {
            (height - minBodyHeight - gap).coerceAtLeast(minOf(height, 56.dp.roundToPx())).coerceAtLeast(1)
        }
        val actions = children[1].measure(Constraints(minWidth = actionWidth, maxWidth = actionWidth, maxHeight = maxActionHeight))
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
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val doneFocus = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            delay(36L)
            runCatching { doneFocus.requestFocus() }
        }
    }
    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 720.dp) {
        PlatformDialogWindowEffect(secure = true)
        val shortWide = maxHeight < 480.dp && maxWidth >= 480.dp
        val sasCode = remember(lanSetup.certificateFingerprint) {
            LanTvCloneClient.formatVisualVerificationCode(lanSetup.certificateFingerprint)
        }
        Column(
            Modifier.widthIn(max = if (shortWide) 720.dp else 520.dp).fillMaxWidth()
                .clip(SourceDialogShape).background(DialbirdCardSurface)
                .border(1.dp, DialbirdBorderSubtle, SourceDialogShape)
                .padding(if (shortWide) 12.dp else 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(if (lanSetup.isCloneShareMode) Res.string.tv_clone_share_title else Res.string.source_lan_title),
                color = DialbirdWhite,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            // Recessed PIN + SAS verification card for instant 10-foot TV legibility
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SourceInsetShape)
                    .background(DialbirdObsidian)
                    .border(1.dp, DialbirdAccentText.copy(alpha = 0.55f), SourceInsetShape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // UI-P1-09: Use DialbirdAccentText (WCAG AAA) instead of surface-fill DialbirdGold for text.
                Text(
                    stringResource(Res.string.source_lan_pin, LocaleFormatters.bidiWrap(lanSetup.pin, isRtl)),
                    color = DialbirdAccentText,
                    style = TabularTextStyle,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
                // UI-P1-14: Display 8-character SAS verification code prominently for zero-typing TV Clone matching.
                if (lanSetup.isCloneShareMode && sasCode.isNotEmpty()) {
                    Text(
                        stringResource(Res.string.tv_clone_sas_code_label, LocaleFormatters.bidiWrap(sasCode, isRtl)),
                        color = DialbirdLiveGreen,
                        style = TabularTextStyle,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            val setupQrDesc = stringResource(Res.string.a11y_setup_qr)
            val qrImage: @Composable () -> Unit = {
                lanSetup.qrMatrix?.let { matrix ->
                    Box(
                        modifier = Modifier
                            .clip(SourceQrFrameShape)
                            .background(Color.White)
                            .border(1.dp, DialbirdCardDivider, SourceQrFrameShape)
                            .padding(10.dp),
                    ) {
                        QrMatrixCanvas(
                            matrix = matrix,
                            contentDescription = setupQrDesc,
                            modifier = Modifier.size(if (shortWide) 144.dp else 192.dp),
                        )
                    }
                }
            }
            val verification: @Composable () -> Unit = {
                Text(
                    LocaleFormatters.bidiWrap(lanSetup.url, isRtl),
                    color = DialbirdAccentText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (!lanSetup.isCloneShareMode && lanSetup.url.isNotBlank()) {
                    Text(
                        stringResource(Res.string.source_lan_editor_hint, LocaleFormatters.bidiWrap("${lanSetup.url}/editor", isRtl)),
                        color = DialbirdLiveGreen,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                Text(
                    stringResource(
                        when {
                            lanSetup.isCloneShareMode && lanSetup.cloneIncludesCredentials -> Res.string.tv_clone_share_instructions_creds
                            lanSetup.isCloneShareMode -> Res.string.tv_clone_share_instructions_sanitized
                            else -> Res.string.source_lan_instructions
                        }
                    ),
                    color = DialbirdTextMuted, fontSize = 13.sp,
                )
                Text(
                    LocaleFormatters.bidiWrap(lanSetup.certificateFingerprint, isRtl),
                    color = DialbirdWhite,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
            }
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (shortWide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        qrImage()
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) { verification() }
                    }
                } else {
                    qrImage()
                    verification()
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
            DialbirdActionPill(
                stringResource(Res.string.source_lan_done_stop),
                selected = true,
                focusRequester = doneFocus,
                onClick = onDismiss,
            )
        }
    }
}

@Composable
fun editorFieldColors() = clubhouseFieldColors()

private fun defaultSourceNameRes(type: SourceType): StringResource = when (type) {
    SourceType.STALKER -> Res.string.source_default_name_stalker
    SourceType.XTREAM -> Res.string.source_default_name_xtream
    SourceType.M3U_PLAYLIST -> Res.string.source_default_name_m3u
    SourceType.HDHOMERUN -> Res.string.source_default_name_hdhomerun
    SourceType.DISPATCHARR -> Res.string.source_default_name_dispatcharr
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SourceGroupFilterDialog(
    source: PlaylistSourceEntity,
    onLoadGroups: suspend () -> List<SourceGroupSummary>,
    onSaveGroups: (Collection<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var loading by remember(source.id) { mutableStateOf(true) }
    var loadError by remember(source.id) { mutableStateOf<String?>(null) }
    var groups by remember(source.id) { mutableStateOf<List<SourceGroupSummary>>(emptyList()) }
    var search by remember(source.id) { mutableStateOf("") }
    var selectedKeys by remember(source.id, source.includedGroupsJson) {
        mutableStateOf(SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson))
    }
    val displayByKey = remember(groups) { groups.associate { SourceGroupFilter.normalizeKey(it.groupName) to it.groupName } }
    val importAllFocus = remember { FocusRequester() }

    LaunchedEffect(source.id) {
        loading = true
        loadError = null
        val res = runSuspendCatching { onLoadGroups() }
        res.onSuccess { list ->
            groups = list
            loading = false
        }.onFailure {
            loadError = getString(Res.string.source_groups_load_failed)
            loading = false
        }
    }

    val filtered = remember(groups, search) {
        val q = search.trim()
        if (q.isEmpty()) groups else groups.filter { it.groupName.contains(q, ignoreCase = true) }
    }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.source_groups_dialog_title, source.name),
        onDismissRequest = onDismiss,
        maxWidth = 600.dp,
        initialFocusRequester = importAllFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), onClick = onDismiss)
                DialbirdActionPill(
                    label = stringResource(Res.string.source_groups_save_sync),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !loading,
                ) {
                    val chosenDisplay = selectedKeys.map { displayByKey[it] ?: it }
                    onSaveGroups(chosenDisplay)
                    onDismiss()
                }
            }
        },
    ) {
        Text(
            text = if (selectedKeys.isEmpty()) {
                stringResource(Res.string.source_groups_dialog_all_subtitle)
            } else {
                pluralStringResource(
                    Res.plurals.source_groups_dialog_filtered_subtitle_plural,
                    selectedKeys.size,
                    selectedKeys.size,
                )
            },
            color = DialbirdTextMuted,
            fontSize = 13.sp,
        )
        ClubhouseTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text(stringResource(Res.string.source_groups_search_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DialbirdActionPill(
                label = stringResource(Res.string.source_groups_import_all),
                selected = selectedKeys.isEmpty(),
                accentTint = DialbirdGold,
                focusRequester = importAllFocus,
            ) { selectedKeys = emptySet() }
            if (filtered.isNotEmpty()) {
                DialbirdActionPill(stringResource(Res.string.source_groups_select_visible)) {
                    selectedKeys = selectedKeys + filtered.map { SourceGroupFilter.normalizeKey(it.groupName) }
                }
            }
        }
        when {
            loading -> Text(stringResource(Res.string.source_groups_loading), color = DialbirdTextMuted, fontSize = 13.sp)
            loadError != null -> Text(
                loadError.orEmpty(),
                color = DialbirdRose,
                fontSize = 13.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            filtered.isEmpty() -> Text(stringResource(Res.string.source_groups_empty), color = DialbirdTextMuted, fontSize = 13.sp)
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(filtered, key = { idx, g -> "${idx}_${g.groupName}" }, contentType = { _, _ -> "source_group" }) { _, g ->
                        val key = SourceGroupFilter.normalizeKey(g.groupName)
                        val isSelected = key in selectedKeys
                        DialbirdActionPill(
                            label = "${g.groupName} (${g.channelCount})",
                            selected = isSelected,
                            selectable = true,
                            role = Role.Checkbox,
                            accentTint = DialbirdGold,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            selectedKeys = if (isSelected) selectedKeys - key else selectedKeys + key
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvCloneImportDialog(
    onDiscoverTvs: suspend () -> List<DiscoveredCloneTv>,
    onPullAndImport: suspend (host: String, port: Int, pin: String, fingerprintPrefix: String) -> String,
    onDismiss: () -> Unit,
    onProbeFingerprint: (suspend (host: String, port: Int) -> String)? = null,
) {
    val scope = rememberCoroutineScope()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val scanBtnFocus = remember { FocusRequester() }
    var scanning by remember { mutableStateOf(false) }
    var probing by remember { mutableStateOf(false) }
    var probeSeq by remember { mutableIntStateOf(0) }
    var pulling by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<DiscoveredCloneTv>>(emptyList()) }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(LanOnboardingServer.DEFAULT_PORT.toString()) }
    var fingerprint by remember { mutableStateOf("") }
    var probedCertHex by remember { mutableStateOf<String?>(null) }
    var sasConfirmed by remember { mutableStateOf(false) }
    var sasEntry by remember { mutableStateOf("") }
    var sasEntryError by remember { mutableStateOf<String?>(null) }
    var showManualFingerprint by remember { mutableStateOf(onProbeFingerprint == null) }
    var pin by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val sasRequiredErr = stringResource(Res.string.tv_clone_sas_required)
    val sasShortErr = stringResource(Res.string.tv_clone_sas_err_short, LanTvCloneClient.MIN_SAS_ENTRY_CHARS)
    val sasMismatchErr = stringResource(Res.string.tv_clone_sas_err_mismatch)

    fun launchCertProbe(targetHost: String, targetPort: Int) {
        val probe = onProbeFingerprint ?: return
        if (targetHost.isBlank()) return
        val seq = ++probeSeq
        probing = true
        probedCertHex = null
        sasConfirmed = false
        sasEntry = ""
        sasEntryError = null
        fingerprint = ""
        errorText = null
        scope.launch {
            val res = runSuspendCatching { probe(targetHost.trim(), targetPort) }
            // Drop a late result if the user switched to another endpoint or started another probe.
            if (seq != probeSeq || host.trim() != targetHost.trim() || (port.toIntOrNull() ?: LanOnboardingServer.DEFAULT_PORT) != targetPort) {
                return@launch
            }
            probing = false
            res.onSuccess { certHex ->
                probedCertHex = certHex
            }.onFailure { err ->
                errorText = err.message?.takeIf { it.isNotBlank() }
                    ?: getString(Res.string.tv_clone_err_failed)
            }
        }
    }

    // Any endpoint change invalidates the probed certificate and a fingerprint pinned from it.
    fun clearProbedVerification() {
        probeSeq++
        probing = false
        if (sasConfirmed) fingerprint = ""
        probedCertHex = null
        sasConfirmed = false
        sasEntry = ""
        sasEntryError = null
    }

    // The user must TYPE the Security Code shown on the sharing TV; it is pinned only on a match.
    fun verifyTypedSasCode(certHex: String) {
        when (LanTvCloneClient.checkTypedVerificationCode(certHex, sasEntry)) {
            SasEntryResult.MATCH -> {
                sasConfirmed = true
                fingerprint = certHex
                sasEntryError = null
                errorText = null
            }
            SasEntryResult.TOO_SHORT -> {
                sasConfirmed = false
                sasEntryError = sasShortErr
            }
            SasEntryResult.INVALID, SasEntryResult.MISMATCH -> {
                sasConfirmed = false
                fingerprint = ""
                sasEntryError = sasMismatchErr
            }
        }
    }

    LaunchedEffect(Unit) {
        scanning = true
        discovered = runSuspendCatching { onDiscoverTvs() }.getOrDefault(emptyList())
        scanning = false
        // P1-LAN-01: Never auto-select or auto-probe when multiple LAN responders answer discovery.
        if (discovered.size == 1 && host.isBlank()) {
            val only = discovered.first()
            host = only.hostIp
            port = only.port.toString()
            if (onProbeFingerprint != null) {
                launchCertProbe(only.hostIp, only.port)
            }
        }
    }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.tv_clone_import_title),
        onDismissRequest = onDismiss,
        maxWidth = 580.dp,
        dismissEnabled = !pulling,
        initialFocusRequester = scanBtnFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), enabled = !pulling, onClick = onDismiss)
                DialbirdActionPill(
                    label = stringResource(if (pulling) Res.string.tv_clone_importing else Res.string.tv_clone_import_confirm),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !pulling,
                ) {
                    val parsedPort = port.toIntOrNull() ?: LanOnboardingServer.DEFAULT_PORT
                    // Never release the PIN until a fingerprint is pinned from a typed, matching
                    // Security Code (or a manually transcribed fingerprint).
                    if (!LanTvCloneClient.isPinReleaseAllowed(fingerprint)) {
                        statusText = null
                        errorText = sasRequiredErr
                        return@DialbirdActionPill
                    }
                    pulling = true
                    errorText = null
                    statusText = null
                    scope.launch {
                        val res = runSuspendCatching {
                            onPullAndImport(host.trim(), parsedPort, pin.trim(), fingerprint.trim())
                        }
                        pulling = false
                        res.onSuccess { msg ->
                            statusText = msg
                        }.onFailure { err ->
                            errorText = err.message?.takeIf { it.isNotBlank() }
                                ?: getString(Res.string.tv_clone_err_failed)
                        }
                    }
                }
            }
        },
    ) {
        PlatformDialogWindowEffect(secure = true)
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(Res.string.tv_clone_import_body), color = DialbirdTextMuted, fontSize = 13.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DialbirdActionPill(
                    label = stringResource(if (scanning) Res.string.tv_clone_scanning else Res.string.tv_clone_scan_lan),
                    selected = discovered.isEmpty(),
                    accentTint = DialbirdGold,
                    enabled = !scanning && !pulling,
                    focusRequester = scanBtnFocus,
                ) {
                    scanning = true
                    errorText = null
                    scope.launch {
                        discovered = runSuspendCatching { onDiscoverTvs() }.getOrDefault(emptyList())
                        scanning = false
                    }
                }
                if (onProbeFingerprint != null && host.isNotBlank()) {
                    DialbirdActionPill(
                        label = stringResource(if (probing) Res.string.tv_clone_verifying else Res.string.tv_clone_verify_btn),
                        selected = probedCertHex == null && !probing,
                        accentTint = DialbirdLiveGreen,
                        enabled = !probing && !pulling,
                    ) {
                        val parsedPort = port.toIntOrNull() ?: LanOnboardingServer.DEFAULT_PORT
                        launchCertProbe(host, parsedPort)
                    }
                }
            }
            if (discovered.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    discovered.forEach { tv ->
                        val endpoint = LocaleFormatters.bidiWrap("${tv.hostIp}:${tv.port}", isRtl)
                        DialbirdActionPill(
                            label = "${tv.deviceLabel} · $endpoint",
                            selected = host == tv.hostIp && port == tv.port.toString(),
                            accentTint = DialbirdGold,
                        ) {
                            host = tv.hostIp
                            port = tv.port.toString()
                            errorText = null
                            if (onProbeFingerprint != null) {
                                launchCertProbe(tv.hostIp, tv.port)
                            }
                        }
                    }
                }
            }
            // UI-P1-14 / P0-LAN-SAS: The probed (unauthenticated) certificate's Security Code is NEVER shown
            // here. The user must type the code displayed on the sharing TV; we pin only on a match, so a
            // LAN impostor answering discovery cannot get its own certificate confirmed with one tap.
            probedCertHex?.let { certHex ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(SourceInsetShape)
                        .background(if (sasConfirmed) DialbirdLiveGreen.copy(alpha = 0.12f) else com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused)
                        .border(1.dp, if (sasConfirmed) DialbirdLiveGreen else DialbirdBorderSubtle, SourceInsetShape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        stringResource(Res.string.tv_clone_sas_verify_prompt, LanTvCloneClient.MIN_SAS_ENTRY_CHARS),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                    Text(
                        LocaleFormatters.bidiWrap("${host.trim()}:${port.trim()}", isRtl),
                        color = DialbirdTextMuted,
                        style = TabularTextStyle,
                        fontSize = 12.sp,
                    )
                    ClubhouseTextField(
                        value = sasEntry,
                        onValueChange = {
                            if (it.length <= 32) {
                                sasEntry = it
                                if (sasConfirmed) {
                                    sasConfirmed = false
                                    fingerprint = ""
                                }
                                sasEntryError = null
                                errorText = null
                            }
                        },
                        label = { Text(stringResource(Res.string.tv_clone_sas_entry_label)) },
                        placeholder = { Text("XXXX-XXXX") },
                        singleLine = true,
                        forceLtr = true,
                        enabled = !pulling,
                        isError = sasEntryError != null,
                        errorMessage = sasEntryError,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Done,
                        ),
                        // Keep ClubhouseTextField's default Done handling (it exits TV edit mode and hides the
                        // IME); a custom KeyboardActions would replace it and leave the D-pad trapped in the field.
                        // The user confirms with the "Check Code" pill below.
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DialbirdActionPill(
                        label = stringResource(if (sasConfirmed) Res.string.tv_clone_sas_confirmed else Res.string.tv_clone_confirm_sas),
                        selected = sasConfirmed,
                        accentTint = DialbirdLiveGreen,
                        enabled = !pulling && sasEntry.isNotBlank(),
                    ) {
                        verifyTypedSasCode(certHex)
                    }
                }
            }
            val isTvClone = LocalIsTvDevice.current
            TvCloneHostPortFields(
                host = host,
                port = port,
                isTv = isTvClone,
                onHostChange = {
                    host = it
                    clearProbedVerification()
                    errorText = null
                },
                onPortChange = {
                    if (it.length <= 5 && it.all(Char::isDigit)) {
                        port = it
                        clearProbedVerification()
                    }
                },
            )
            if (onProbeFingerprint != null) {
                DialbirdActionPill(
                    label = stringResource(if (showManualFingerprint) Res.string.tv_clone_hide_manual_fp else Res.string.tv_clone_manual_fp_toggle),
                    selected = showManualFingerprint,
                ) { showManualFingerprint = !showManualFingerprint }
            }
            if (showManualFingerprint) {
                ClubhouseTextField(
                    value = fingerprint,
                    onValueChange = {
                        fingerprint = it
                        sasConfirmed = false
                        errorText = null
                    },
                    label = { Text(stringResource(Res.string.tv_clone_fp_label)) },
                    placeholder = { Text("AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99") },
                    singleLine = true,
                    forceLtr = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            ClubhouseTextField(
                value = pin,
                onValueChange = { input ->
                    input.normalizedPinOrNull(6)?.let {
                        pin = it
                        errorText = null
                    }
                },
                label = { Text(stringResource(Res.string.tv_clone_pin_label)) },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.NumberPassword),
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            statusText?.let {
                Text(
                    it,
                    color = DialbirdLiveGreen,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            errorText?.let {
                Text(
                    it,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

/** Shared Host and Port input fields for TV Clone import (stacked on TV, side-by-side on handheld). */
@Composable
private fun TvCloneHostPortFields(
    host: String,
    port: String,
    isTv: Boolean,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
) {
    val hostField: @Composable (Modifier) -> Unit = { mod ->
        ClubhouseTextField(
            value = host,
            onValueChange = onHostChange,
            label = { Text(stringResource(Res.string.tv_clone_host_label)) },
            placeholder = { Text(stringResource(Res.string.tv_clone_host_placeholder)) },
            singleLine = true,
            forceLtr = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = mod,
        )
    }
    val portField: @Composable (Modifier) -> Unit = { mod ->
        ClubhouseTextField(
            value = port,
            onValueChange = onPortChange,
            label = { Text(stringResource(Res.string.tv_clone_port_label)) },
            singleLine = true,
            forceLtr = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = mod,
        )
    }
    if (isTv) {
        hostField(Modifier.fillMaxWidth())
        portField(Modifier.fillMaxWidth())
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            hostField(Modifier.weight(0.68f))
            portField(Modifier.weight(0.32f))
        }
    }
}
