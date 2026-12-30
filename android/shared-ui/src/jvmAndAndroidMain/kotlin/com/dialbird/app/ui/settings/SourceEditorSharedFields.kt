package com.dialbird.app.ui.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.mapping.SourceFilterDsl
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.DialbirdDatePickerDialog
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vm.SourceSyncController
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone as KotlinTimeZone
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

// Keep credentials only in this editor's composition until the user confirms the first import.
internal class SourceImportDraft(
    val source: PlaylistSourceEntity,
    val secrets: SourceSecrets,
    val catchupOffset: Int,
    val filterExpression: String,
)

internal sealed interface SourceValidationOutcome {
    data object Proceed : SourceValidationOutcome
    data object Abort : SourceValidationOutcome
    data class Error(val messageRes: StringResource) : SourceValidationOutcome
}

internal class SourceEditorFocusRequesters {
    val selectedTypeFocus = FocusRequester()
    val chooseGroupsFocus = FocusRequester()
    val saveActionFocus = FocusRequester()
    val xtreamServerFocus = FocusRequester()
    val xtreamUserFocus = FocusRequester()
    val pasteUrlFocus = FocusRequester()
    val smartClassifierFocus = FocusRequester()
    val headerNameFocus = FocusRequester()
    val headerValueFocus = FocusRequester()
    val showAuthHeaderFocus = FocusRequester()
    val uaPresetFocus = FocusRequester()
    val userAgentFocus = FocusRequester()
    val epgOffsetFocus = FocusRequester()
    val catchupOffsetFocus = FocusRequester()
}

// Distinct instances let repeated invalid submissions reveal the same field again.
internal class SourceFieldRejection(val reason: StringResource, val message: String, val onEdited: () -> Unit)

internal class SourceEditorFormState(
    existing: PlaylistSourceEntity?,
    existingSecrets: SourceSecrets,
    private val presetType: SourceType,
    defaultName: String,
    initialCatchupOffsetMinutes: Int,
    initialFilterExpression: String,
    initialManualExpiryDate: String,
) {
    val existingIsDispatcharr: Boolean =
        existing?.let { SourceType.fromString(it.sourceType) } == SourceType.DISPATCHARR
    val existingHdhrBase: String? = existingSecrets.hdhomerunHost
        .takeIf { existing?.let { e -> SourceType.fromString(e.sourceType) } == SourceType.HDHOMERUN }
    val existingXtreamUser: String = if (existingIsDispatcharr) "" else existingSecrets.xtreamUsername
    val existingXtreamPass: String = if (existingIsDispatcharr) "" else existingSecrets.xtreamPassword
    val savedPrimaryNorm: String = StreamUrlResolver.normalizeXtreamBaseUrl(existingSecrets.xtreamBaseUrl)
    val savedXtreamUserNorm: String = existingXtreamUser.trim()
    val savedXtreamPass: String = existingXtreamPass
    val initialMirrorsText: String =
        formatXtreamMirrorInputs(existingSecrets.xtreamBackupBaseUrl, existingSecrets.xtreamFallbackBaseUrls)
    val initialMirrorsList: List<String> = parseXtreamMirrorInputs(initialMirrorsText)

    val existingDispatcharrUser: String = if (existingIsDispatcharr) existingSecrets.xtreamUsername else ""
    val existingDispatcharrPass: String = if (existingIsDispatcharr) existingSecrets.xtreamPassword else ""
    val existingDispatcharrApiUser: String = if (existingIsDispatcharr) existingSecrets.dispatcharrApiUsername else ""
    val existingDispatcharrApiPass: String = if (existingIsDispatcharr) existingSecrets.dispatcharrApiPassword else ""
    val existingDispatcharrApiToken: String = if (existingIsDispatcharr) existingSecrets.dispatcharrApiToken else ""
    val existingDispatcharrAuto: Boolean = !existingIsDispatcharr || existingSecrets.configuredMaxConnections == null
    val savedDispatcharrBase: String? = if (existingIsDispatcharr && existingSecrets.dispatcharrUrl.isNotBlank()) {
        DispatcharrUrls.normalizeBaseUrl(existingSecrets.dispatcharrUrl)?.baseUrl
            ?: existingSecrets.dispatcharrUrl.trim()
    } else {
        null
    }

    var sourceType by mutableStateOf(existing?.let { SourceType.fromString(it.sourceType) } ?: presetType)
    var classificationMode by mutableStateOf(
        existing?.let { ClassificationMode.fromString(it.classificationMode) } ?: ClassificationMode.RAW_PROVIDER_SMART_FILTER,
    )
    var name by mutableStateOf(existing?.name ?: defaultName)
    var nameEditedByUser by mutableStateOf(false)
    var showAdvanced by mutableStateOf(false)
    var priority by mutableIntStateOf(existing?.priority ?: 10)
    private var limitChosen = existing != null || existingSecrets.configuredMaxConnections != null
    private var streamLimit by mutableIntStateOf(
        (existingSecrets.configuredMaxConnections ?: existing?.maxConnections ?: 1).coerceAtLeast(1),
    )
    var maxConnections: Int
        get() = streamLimit
        set(value) {
            limitChosen = true
            streamLimit = value
        }

    fun applyDiscoveredTunerCount(count: Int) {
        if (!limitChosen && count > 0) streamLimit = count.coerceAtMost(5)
    }

    var includeUnmatched by mutableStateOf(existing?.includeUnmatchedGroups ?: false)
    var includeSportsVod by mutableStateOf(existing?.includeSportsReplayVod ?: true)
    var userAgent by mutableStateOf(existing?.userAgent.orEmpty())
    var epgOffset by mutableStateOf((existing?.epgOffsetMinutes ?: 0).toString())
    var catchupOffset by mutableStateOf(initialCatchupOffsetMinutes.toString())
    var filterExpression by mutableStateOf(initialFilterExpression)

    private var playlistAddress by mutableStateOf(existingSecrets.playlistUrl)
    private var guideAddress by mutableStateOf(existingSecrets.epgUrl)
    var playlistUrl: String
        get() = playlistAddress
        set(value) {
            checkHeaderOrigin(playlistAddress, value)
            playlistAddress = value
        }
    var xmltvUrl: String
        get() = guideAddress
        set(value) {
            checkHeaderOrigin(guideAddress, value)
            guideAddress = value
        }

    // Applies to typing, paste and document pickers. Never extend the header's trust
    // to another origin implicitly, including an independently edited guide.
    private fun checkHeaderOrigin(previous: String, next: String) {
        if (authHeaderValue.isBlank() || previous.trim() == next.trim()) return
        val trusted = SourceSecrets(playlistUrl = playlistAddress.trim(), epgUrl = guideAddress.trim())
        if (StreamUrlResolver.shouldAttachCustomHeadersForUrl(next.trim(), trusted)) return
        authHeaderValue = ""
        authHeaderName = ""
        showAuthHeaderVal = false
        showAdvanced = true
    }
    var authHeaderName by mutableStateOf(existingSecrets.exportHeaderName)
    var authHeaderValue by mutableStateOf(existingSecrets.exportHeaderValue)

    var portalUrl by mutableStateOf(existingSecrets.portalUrl)
    var portalMac by mutableStateOf(existingSecrets.portalMac)
    var portalUser by mutableStateOf(existingSecrets.portalUser)
    var portalPassword by mutableStateOf(existingSecrets.portalPassword)
    var portalSerial by mutableStateOf(existingSecrets.portalSerial)
    var portalDeviceId by mutableStateOf(existingSecrets.portalDeviceId)
    var portalDeviceId2 by mutableStateOf(existingSecrets.portalDeviceId2)
    var portalSignature by mutableStateOf(existingSecrets.portalSignature)

    var xtreamBase by mutableStateOf(existingSecrets.xtreamBaseUrl)
    var xtreamBackup by mutableStateOf(existingSecrets.xtreamBackupBaseUrl)
    var xtreamMirrors by mutableStateOf(initialMirrorsText)
    var xtreamMirrorsEditedByUser by mutableStateOf(false)
    var xtreamUser by mutableStateOf(existingXtreamUser)
    var xtreamPass by mutableStateOf(existingXtreamPass)

    var dispatcharrUrl by mutableStateOf(existingSecrets.dispatcharrUrl)
    var dispatcharrProfile by mutableStateOf(existingSecrets.dispatcharrProfile)
    var dispatcharrUser by mutableStateOf(existingDispatcharrUser)
    var dispatcharrPass by mutableStateOf(existingDispatcharrPass)
    var dispatcharrApiUser by mutableStateOf(existingDispatcharrApiUser)
    var dispatcharrApiPass by mutableStateOf(existingDispatcharrApiPass)
    var dispatcharrApiToken by mutableStateOf(existingDispatcharrApiToken)
    var showDispatcharrApiSecrets by mutableStateOf(false)
    var dispatcharrAutoConnections by mutableStateOf(existingDispatcharrAuto)
    var showDispatcharrPass by mutableStateOf(false)
    var testingDispatcharr by mutableStateOf(false)
    var dispatcharrTestSeq by mutableIntStateOf(0)
    var dispatcharrTestJob by mutableStateOf<Job?>(null)
    var dispatcharrTestMessage by mutableStateOf<String?>(null)
    var dispatcharrTestOk by mutableStateOf(false)
    val dispatcharrScan = SourceDiscovery()
    val findingDispatcharr: Boolean get() = dispatcharrScan.busy
    var discoveredDispatcharr by mutableStateOf<List<DiscoveredDispatcharr>>(emptyList())
    var dispatcharrFindNotice by mutableStateOf<String?>(null)

    var hdhrLooksLikeDispatcharr by mutableStateOf(false)
    var hdhrSaveProbeDone by mutableStateOf(false)
    var sharedConnectionAccount by mutableStateOf(existingSecrets.sharedConnectionAccount)
    var selectedDocument by mutableStateOf<String?>(null)
    var manualExpiryDate by mutableStateOf(initialManualExpiryDate)
    var hdhomerunHost by mutableStateOf(existingSecrets.hdhomerunHost)
    val hdhrScan = SourceDiscovery()
    val scanningHdhr: Boolean get() = hdhrScan.busy
    var discoveredTuners by mutableStateOf<List<DiscoveredHdHomeRunTuner>>(emptyList())
    var hdhrScanNotice by mutableStateOf<String?>(null)

    var showXtreamPass by mutableStateOf(false)
    var showPortalPass by mutableStateOf(false)
    var showAuthHeaderVal by mutableStateOf(false)
    var saving by mutableStateOf(false)
    var preparing by mutableStateOf(false)
    var pendingImport by mutableStateOf<SourceImportDraft?>(null)
    private var fieldRejection by mutableStateOf<SourceFieldRejection?>(null)
    private var generalError by mutableStateOf<String?>(null)
    var errorSequence by mutableIntStateOf(0)
        private set
    var validationError: String?
        get() = generalError
        set(value) {
            if (value != null) errorSequence++
            generalError = value
            fieldRejection = null
        }

    fun reject(reason: StringResource, message: String) {
        validationError = null
        when (reason) {
            Res.string.source_err_filter, Res.string.source_err_header_name, Res.string.source_err_header_value,
            Res.string.source_err_epg_offset, Res.string.source_err_catchup_offset -> showAdvanced = true
            Res.string.source_err_enter_name, Res.string.source_err_m3u_url, Res.string.source_err_doc_permission -> Unit
            Res.string.source_err_xmltv_http -> if (sourceType != SourceType.M3U_PLAYLIST && sourceType != SourceType.XTREAM) {
                validationError = message
                return
            }
            else -> {
                validationError = message
                return
            }
        }
        fieldRejection = SourceFieldRejection(reason, message) { fieldRejection = null }
    }

    fun errorFor(reason: StringResource): SourceFieldRejection? = fieldRejection?.takeIf { it.reason == reason }
    var showDiscardConfirm by mutableStateOf(false)
    var showExpiryDatePicker by mutableStateOf(false)

    val effectiveDispatcharrToken: String
        get() {
            val currentBase = DispatcharrUrls.normalizeBaseUrl(dispatcharrUrl)?.baseUrl
                ?: dispatcharrUrl.trim()
            val urlChanged = savedDispatcharrBase != null && currentBase != savedDispatcharrBase
            return if (dispatcharrApiToken == existingDispatcharrApiToken &&
                (urlChanged || dispatcharrApiUser != existingDispatcharrApiUser || dispatcharrApiPass != existingDispatcharrApiPass)
            ) {
                ""
            } else {
                dispatcharrApiToken
            }
        }

    fun canPasteXtream(existing: PlaylistSourceEntity?, fieldsEnabled: Boolean): Boolean =
        sourceType == SourceType.XTREAM && existing == null && fieldsEnabled &&
            xtreamBase.isEmpty() && xtreamUser.isEmpty() && xtreamPass.isEmpty() &&
            xtreamMirrors.isEmpty() && xtreamBackup.isEmpty() && xmltvUrl.isEmpty() &&
            sharedConnectionAccount.isEmpty()

    fun maybeClearUneditedXtreamMirrors(hasExisting: Boolean) {
        val editingPastedLogin = !hasExisting && !xtreamMirrorsEditedByUser && xtreamMirrors.isNotEmpty()
        if (editingPastedLogin) {
            xtreamBackup = ""
            xtreamMirrors = ""
        }
    }

    fun resetDispatcharrTest(clearValidationError: Boolean = true) {
        dispatcharrTestJob?.cancel()
        dispatcharrTestSeq++
        testingDispatcharr = false
        dispatcharrTestMessage = null
        if (clearValidationError) validationError = null
    }

    fun updateDispatcharrUrl(updated: String) {
        // Avoid reusing stored XC/API credentials or tokens on a replacement server (DA-6).
        val oldNorm = DispatcharrUrls.normalizeBaseUrl(dispatcharrUrl)?.baseUrl ?: dispatcharrUrl.trim()
        val newNorm = DispatcharrUrls.normalizeBaseUrl(updated)?.baseUrl ?: updated.trim()
        if (oldNorm != newNorm) {
            dispatcharrProfile = ""
            dispatcharrUser = ""
            dispatcharrPass = ""
            dispatcharrApiUser = ""
            dispatcharrApiPass = ""
            dispatcharrApiToken = ""
            showDispatcharrPass = false
            showDispatcharrApiSecrets = false
        }
        dispatcharrUrl = updated
        dispatcharrScan.cancel()
        resetDispatcharrTest(clearValidationError = true)
    }

    fun hasCleartextHttp(): Boolean = when (sourceType) {
        SourceType.M3U_PLAYLIST -> playlistUrl.trim().startsWith("http://", ignoreCase = true) ||
            xmltvUrl.trim().startsWith("http://", ignoreCase = true)
        SourceType.XTREAM -> xtreamBase.trim().startsWith("http://", ignoreCase = true) ||
            parseXtreamMirrorInputs(xtreamMirrors).any { it.startsWith("http://", ignoreCase = true) } ||
            xmltvUrl.trim().startsWith("http://", ignoreCase = true)
        SourceType.STALKER -> portalUrl.trim().startsWith("http://", ignoreCase = true) ||
            xmltvUrl.trim().startsWith("http://", ignoreCase = true)
        SourceType.HDHOMERUN -> xmltvUrl.trim().startsWith("http://", ignoreCase = true)
        SourceType.DISPATCHARR -> DispatcharrEditorValidation.shouldWarnCleartext(dispatcharrUrl, dispatcharrUser, dispatcharrPass)
        SourceType.JELLYFIN_LIVE -> false
    }

    fun isDirty(
        existing: PlaylistSourceEntity?,
        existingSecrets: SourceSecrets,
        initialFilterExpression: String,
        initialCatchupOffsetMinutes: Int,
        initialManualExpiryDate: String,
    ): Boolean {
        val existingManualLimit = (existingSecrets.configuredMaxConnections ?: existing?.maxConnections ?: 1).coerceAtLeast(1)
        val manualLimitChanged = (sourceType != SourceType.DISPATCHARR || !dispatcharrAutoConnections) &&
            maxConnections != existingManualLimit
        return if (existing == null) {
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
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceEditorConnectionsAndOrgSection(
    form: SourceEditorFormState,
    focus: SourceEditorFocusRequesters,
    fieldsEnabled: Boolean,
) {
    if (form.sourceType == SourceType.DISPATCHARR) {
        SourceFormSection {
            Text(stringResource(Res.string.source_dispatcharr_connections_label), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    stringResource(Res.string.source_dispatcharr_connections_auto),
                    selected = form.dispatcharrAutoConnections,
                    selectable = true,
                    enabled = fieldsEnabled,
                ) { form.dispatcharrAutoConnections = true }
                (1..ProviderQuota.DEVICE_LIMIT).forEach { c ->
                    DialbirdActionPill(
                        stringResource(Res.string.source_streams_count_short, c),
                        selected = !form.dispatcharrAutoConnections && form.maxConnections == c,
                        selectable = true,
                        enabled = fieldsEnabled,
                    ) {
                        form.dispatcharrAutoConnections = false
                        form.maxConnections = c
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
                    selected = form.classificationMode == ClassificationMode.RAW_PROVIDER_SMART_FILTER,
                    selectable = true,
                    enabled = fieldsEnabled,
                    focusRequester = focus.smartClassifierFocus,
                ) { form.classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER }
                DialbirdActionPill(
                    stringResource(Res.string.source_keep_playlist_groups),
                    selected = form.classificationMode == ClassificationMode.CURATED_PASSTHROUGH,
                    selectable = true,
                    enabled = fieldsEnabled,
                ) { form.classificationMode = ClassificationMode.CURATED_PASSTHROUGH }
            }
            if (form.classificationMode == ClassificationMode.RAW_PROVIDER_SMART_FILTER) {
                SettingToggleRow(
                    title = stringResource(Res.string.source_other_groups_title),
                    subtitle = stringResource(Res.string.source_other_groups_sub),
                    checked = form.includeUnmatched,
                    enabled = fieldsEnabled,
                    handleTvConfirmKey = true,
                    onCheckedChange = { form.includeUnmatched = it },
                )
            }
            SettingToggleRow(
                title = stringResource(Res.string.source_sports_replays_title),
                subtitle = stringResource(
                    if (form.sourceType != SourceType.M3U_PLAYLIST) Res.string.source_sports_replays_provider_sub
                    else Res.string.source_sports_replays_m3u_sub,
                ),
                checked = form.includeSportsVod,
                enabled = fieldsEnabled,
                handleTvConfirmKey = true,
                onCheckedChange = { form.includeSportsVod = it },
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
                        selected = form.maxConnections == c,
                        selectable = true,
                        enabled = fieldsEnabled,
                    ) { form.maxConnections = c }
                }
            }
            if (form.maxConnections >= 5) {
                Text(stringResource(Res.string.source_max_streams_5x_note), color = DialbirdTextMuted, fontSize = 12.sp)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceEditorAdvancedSection(
    form: SourceEditorFormState,
    focus: SourceEditorFocusRequesters,
    fieldsEnabled: Boolean,
    isTvEditor: Boolean,
    fieldWidth: Float,
    viewportWidth: Dp,
    viewportHeight: Dp,
) {
    val isSingleColumn = fieldWidth >= 0.99f
    val hasCatchupOffset = sourceHasCatchupOffset(form.sourceType)
    SourceFormSection {
        if (form.sourceType != SourceType.DISPATCHARR) {
            Text(stringResource(Res.string.source_priority_title), color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val options = if (form.sourceType == SourceType.JELLYFIN_LIVE) {
                    SOURCE_PRIORITY_OPTIONS + SourceSyncController.LOWEST_SOURCE_PRIORITY
                } else {
                    SOURCE_PRIORITY_OPTIONS
                }
                options.forEach { p ->
                    DialbirdActionPill(
                        "$p",
                        selected = form.priority == p,
                        selectable = true,
                        enabled = fieldsEnabled,
                    ) { form.priority = p }
                }
            }
            SourceTextField(
                value = form.filterExpression,
                rejection = form.errorFor(Res.string.source_err_filter),
                onValueChange = {
                    form.filterExpression = it.take(SourceFilterDsl.MAX_EXPRESSION_LENGTH)
                    form.validationError = null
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
            value = form.sharedConnectionAccount,
            onValueChange = { form.sharedConnectionAccount = it },
            enabled = fieldsEnabled,
            label = { Text(stringResource(Res.string.source_shared_conn_label)) },
            supportingText = { Text(stringResource(Res.string.source_shared_conn_hint)) },
            singleLine = true,
            colors = editorFieldColors(),
            modifier = Modifier
                .fillMaxWidth()
                .followEditorFocus(viewportWidth, viewportHeight)
                .focusProperties {
                    down = if (form.sourceType == SourceType.M3U_PLAYLIST) focus.headerNameFocus else focus.uaPresetFocus
                },
        )
        if (form.sourceType == SourceType.M3U_PLAYLIST) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SourceTextField(
                    value = form.authHeaderName,
                    rejection = form.errorFor(Res.string.source_err_header_name),
                    onValueChange = { form.authHeaderName = it },
                    enabled = fieldsEnabled,
                    label = { Text(stringResource(Res.string.source_header_name_label)) },
                    singleLine = true,
                    forceLtr = true,
                    colors = editorFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth(fieldWidth)
                        .focusRequester(focus.headerNameFocus)
                        .followEditorFocus(viewportWidth, viewportHeight)
                        .focusProperties { down = if (isSingleColumn) focus.headerValueFocus else focus.showAuthHeaderFocus },
                )
                SourceTextField(
                    value = form.authHeaderValue,
                    rejection = form.errorFor(Res.string.source_err_header_value),
                    onValueChange = { form.authHeaderValue = it },
                    enabled = fieldsEnabled,
                    label = { Text(stringResource(Res.string.source_header_value_label)) },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                    singleLine = true,
                    forceLtr = true,
                    visualTransformation = if (form.showAuthHeaderVal) VisualTransformation.None else PasswordVisualTransformation(),
                    colors = editorFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth(fieldWidth)
                        .focusRequester(focus.headerValueFocus)
                        .followEditorFocus(viewportWidth, viewportHeight)
                        .focusProperties { down = focus.showAuthHeaderFocus },
                )
            }
            DialbirdActionPill(
                label = stringResource(if (form.showAuthHeaderVal) Res.string.source_hide_header_value else Res.string.source_show_header_value),
                selected = form.showAuthHeaderVal,
                enabled = fieldsEnabled,
                focusRequester = focus.showAuthHeaderFocus,
                modifier = Modifier.focusProperties { down = focus.uaPresetFocus },
            ) { form.showAuthHeaderVal = !form.showAuthHeaderVal }
        }
        Text(
            text = stringResource(Res.string.ua_presets_label),
            color = DialbirdTextMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
        // P1-19: Omit blanket down/up overrides so 2D spatial TV focus traverses wrapped rows cleanly.
        UserAgentPresetRow(
            currentUserAgent = form.userAgent,
            includeDefaultOption = true,
            firstChipFocusRequester = focus.uaPresetFocus,
            enabled = fieldsEnabled,
            onSelectUserAgent = { form.userAgent = it },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SourceTextField(
                value = form.userAgent,
                onValueChange = { form.userAgent = it },
                enabled = fieldsEnabled,
                label = { Text(stringResource(Res.string.source_ua_override_label)) },
                singleLine = true,
                forceLtr = true,
                colors = editorFieldColors(),
                modifier = Modifier
                    .fillMaxWidth(fieldWidth)
                    .focusRequester(focus.userAgentFocus)
                    .followEditorFocus(viewportWidth, viewportHeight)
                    .focusProperties {
                        down = when {
                            isSingleColumn -> focus.epgOffsetFocus
                            hasCatchupOffset -> focus.catchupOffsetFocus
                            else -> focus.saveActionFocus
                        }
                    },
            )
            SourceTextField(
                value = form.epgOffset,
                rejection = form.errorFor(Res.string.source_err_epg_offset),
                onValueChange = { form.epgOffset = it },
                enabled = fieldsEnabled,
                label = { Text(stringResource(Res.string.source_epg_offset_label)) },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                singleLine = true,
                forceLtr = true,
                colors = editorFieldColors(),
                modifier = Modifier
                    .fillMaxWidth(fieldWidth)
                    .focusRequester(focus.epgOffsetFocus)
                    .followEditorFocus(viewportWidth, viewportHeight)
                    .focusProperties {
                        down = if (hasCatchupOffset) focus.catchupOffsetFocus else focus.saveActionFocus
                    },
            )
            if (hasCatchupOffset) {
                SourceTextField(
                    value = form.catchupOffset,
                    rejection = form.errorFor(Res.string.source_err_catchup_offset),
                    onValueChange = { form.catchupOffset = it },
                    enabled = fieldsEnabled,
                    label = { Text(stringResource(Res.string.source_catchup_offset_label)) },
                    placeholder = { Text("0", color = DialbirdTextSubtle, fontSize = 12.sp) },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                    singleLine = true,
                    forceLtr = true,
                    colors = editorFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth(fieldWidth)
                        .focusRequester(focus.catchupOffsetFocus)
                        .followEditorFocus(viewportWidth, viewportHeight)
                        .focusProperties { down = focus.saveActionFocus },
                )
                Text(
                    text = stringResource(Res.string.source_catchup_offset_hint),
                    color = DialbirdTextSubtle,
                    fontSize = if (isTvEditor) 13.sp else 11.sp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SourceEditorError(message: String, attempt: Int) {
    val reveal = remember { BringIntoViewRequester() }
    LaunchedEffect(attempt) {
        withFrameNanos { }
        reveal.bringIntoView()
    }
    Text(
        text = message,
        color = DialbirdRose,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(reveal)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun ColumnScope.SourceHttpWarning(sideActions: Boolean) {
    Text(
        stringResource(Res.string.source_http_warning),
        color = DialbirdAccentText,
        fontSize = if (sideActions && !LocalIsTvDevice.current) 11.sp else 13.sp,
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun SourceEditorExpiryDatePickerDialog(
    manualExpiryDate: String,
    activeKotlinZone: KotlinTimeZone,
    onDateChosen: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val minDate = LocalDate(SourceExpiryPolicy.MIN_YEAR, 1, 1)
    val maxDate = LocalDate(SourceExpiryPolicy.MAX_YEAR, 12, 31)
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
            onDateChosen(SourceExpiryPolicy.formatLocalDateIso(clamped))
        },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun SourceEditorDiscardConfirmDialog(
    onConfirmDiscard: () -> Unit,
    onDismiss: () -> Unit,
) {
    DialbirdConfirmDialog(
        title = stringResource(Res.string.source_discard_title),
        body = stringResource(Res.string.source_discard_body),
        confirmLabel = stringResource(Res.string.source_discard),
        cancelLabel = stringResource(Res.string.source_keep_editing),
        destructive = true,
        onConfirm = onConfirmDiscard,
        onDismiss = onDismiss,
    )
}

// Main-thread confined. A cancelled callback must never clear a newer scan's busy state.
internal class SourceDiscovery {
    private var job by mutableStateOf<Job?>(null)
    val busy get() = job != null

    fun cancel() {
        val old = job
        job = null
        old?.cancel()
    }

    fun <T> start(
        scope: CoroutineScope,
        scan: suspend () -> List<T>,
        publish: suspend (List<T>) -> Unit,
    ) {
        cancel()
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = runSuspendCatching { scan() }.getOrDefault(emptyList())
                ensureActive()
                publish(result)
            } finally {
                if (job === coroutineContext[Job]) job = null
            }
        }
        job = next
        if (!next.start() && job === next) job = null
    }
}
