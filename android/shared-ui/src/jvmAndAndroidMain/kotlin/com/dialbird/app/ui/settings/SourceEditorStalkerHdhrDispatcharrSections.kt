package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrProbeError
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.StalkerPortal
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SourceEditorStalkerSection(
    form: SourceEditorFormState,
    focus: SourceEditorFocusRequesters,
    fieldsEnabled: Boolean,
    viewportWidth: Dp,
    viewportHeight: Dp,
) {
    SourceTextField(
        form.portalUrl,
        { form.portalUrl = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        forceLtr = true,
        label = { Text(stringResource(Res.string.source_field_portal_url)) },
        colors = editorFieldColors(),
    )
    SourceTextField(
        form.portalMac,
        { form.portalMac = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        singleLine = true,
        forceLtr = true,
        label = { Text(stringResource(Res.string.source_field_portal_mac)) },
        placeholder = { Text(stringResource(Res.string.source_mac_placeholder)) },
        colors = editorFieldColors(),
    )
    SourceTextField(
        form.portalUser,
        { form.portalUser = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        singleLine = true,
        forceLtr = true,
        label = { Text(stringResource(Res.string.source_field_portal_user)) },
        colors = editorFieldColors(),
    )
    SourceTextField(
        form.portalPassword,
        { form.portalPassword = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        singleLine = true,
        forceLtr = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        visualTransformation = if (form.showPortalPass) VisualTransformation.None else PasswordVisualTransformation(),
        label = { Text(stringResource(Res.string.source_field_portal_password)) },
        colors = editorFieldColors(),
    )
    DialbirdActionPill(
        label = stringResource(if (form.showPortalPass) Res.string.source_hide_portal_password else Res.string.source_show_portal_password),
        selected = form.showPortalPass,
        enabled = fieldsEnabled,
    ) { form.showPortalPass = !form.showPortalPass }
    SourceTextField(
        form.portalSerial,
        { form.portalSerial = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        singleLine = true,
        forceLtr = true,
        label = { Text(stringResource(Res.string.source_field_portal_serial)) },
        colors = editorFieldColors(),
    )
    SourceTextField(
        form.portalDeviceId,
        { form.portalDeviceId = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        singleLine = true,
        forceLtr = true,
        label = { Text(stringResource(Res.string.source_field_portal_device_id)) },
        colors = editorFieldColors(),
    )
    SourceTextField(
        form.portalDeviceId2,
        { form.portalDeviceId2 = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        singleLine = true,
        forceLtr = true,
        label = { Text(stringResource(Res.string.source_field_portal_device_id2)) },
        colors = editorFieldColors(),
    )
    SourceTextField(
        form.portalSignature,
        { form.portalSignature = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
        singleLine = true,
        forceLtr = true,
        label = { Text(stringResource(Res.string.source_field_portal_signature)) },
        colors = editorFieldColors(),
    )
    SourceTextField(
        form.xmltvUrl,
        { form.xmltvUrl = it },
        enabled = fieldsEnabled,
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight).focusProperties { down = focus.smartClassifierFocus },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        forceLtr = true,
        label = { Text(stringResource(Res.string.source_field_xmltv_override)) },
        colors = editorFieldColors(),
    )
}

private suspend fun formatDispatcharrProbeMessage(result: DispatcharrProbeResult): String {
    if (!result.ok) {
        return getString(DispatcharrEditorValidation.probeErrorRes(result.error))
    }
    val version = result.version.ifBlank { "?" }
    val tuners = result.tunerCount
    val channelsText = getPluralString(
        Res.plurals.channels,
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
    return baseMsg + dvrSuffix
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceEditorDispatcharrSection(
    form: SourceEditorFormState,
    existing: PlaylistSourceEntity?,
    fieldsEnabled: Boolean,
    fieldWidth: Float,
    viewportWidth: Dp,
    viewportHeight: Dp,
    editorScope: CoroutineScope,
    onTestDispatcharr: (suspend (url: String, profile: String, user: String, pass: String, apiUser: String, apiPass: String, apiToken: String) -> DispatcharrProbeResult)?,
    onDiscoverDispatcharr: (suspend () -> List<DiscoveredDispatcharr>)?,
) {
    Text(
        text = stringResource(Res.string.source_dispatcharr_description),
        color = DialbirdTextMuted,
        fontSize = 13.sp,
    )
    SourceTextField(
        value = form.dispatcharrUrl,
        onValueChange = form::updateDispatcharrUrl,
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
        value = form.dispatcharrProfile,
        onValueChange = {
            form.dispatcharrProfile = it
            form.resetDispatcharrTest(clearValidationError = false)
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
            value = form.dispatcharrUser,
            onValueChange = {
                form.dispatcharrUser = it
                form.resetDispatcharrTest(clearValidationError = true)
            },
            enabled = fieldsEnabled,
            label = { Text(stringResource(Res.string.source_dispatcharr_xc_user_label)) },
            singleLine = true,
            forceLtr = true,
            colors = editorFieldColors(),
            modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
        )
        SourceTextField(
            value = form.dispatcharrPass,
            onValueChange = {
                form.dispatcharrPass = it
                form.resetDispatcharrTest(clearValidationError = true)
            },
            enabled = fieldsEnabled,
            label = { Text(stringResource(Res.string.source_dispatcharr_xc_pass_label)) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
            singleLine = true,
            forceLtr = true,
            visualTransformation = if (form.showDispatcharrPass) VisualTransformation.None else PasswordVisualTransformation(),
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
            value = form.dispatcharrApiUser,
            onValueChange = {
                form.dispatcharrApiUser = it
                form.resetDispatcharrTest(clearValidationError = true)
            },
            enabled = fieldsEnabled,
            label = { Text(stringResource(Res.string.source_dispatcharr_api_user_label)) },
            singleLine = true,
            forceLtr = true,
            colors = editorFieldColors(),
            modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
        )
        SourceTextField(
            value = form.dispatcharrApiPass,
            onValueChange = {
                form.dispatcharrApiPass = it
                form.resetDispatcharrTest(clearValidationError = true)
            },
            enabled = fieldsEnabled,
            label = { Text(stringResource(Res.string.source_dispatcharr_api_pass_label)) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
            singleLine = true,
            forceLtr = true,
            visualTransformation = if (form.showDispatcharrApiSecrets) VisualTransformation.None else PasswordVisualTransformation(),
            colors = editorFieldColors(),
            modifier = Modifier.fillMaxWidth(fieldWidth).followEditorFocus(viewportWidth, viewportHeight),
        )
    }
    SourceTextField(
        value = form.dispatcharrApiToken,
        onValueChange = {
            form.dispatcharrApiToken = it
            form.resetDispatcharrTest(clearValidationError = true)
        },
        enabled = fieldsEnabled,
        label = { Text(stringResource(Res.string.source_dispatcharr_api_token_label)) },
        supportingText = { Text(stringResource(Res.string.source_dispatcharr_dvr_hint)) },
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
        singleLine = true,
        forceLtr = true,
        visualTransformation = if (form.showDispatcharrApiSecrets) VisualTransformation.None else PasswordVisualTransformation(),
        colors = editorFieldColors(),
        modifier = Modifier.fillMaxWidth().followEditorFocus(viewportWidth, viewportHeight),
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DialbirdActionPill(
            label = stringResource(if (form.showDispatcharrPass) Res.string.source_hide_password else Res.string.source_show_password),
            selected = form.showDispatcharrPass,
            enabled = fieldsEnabled,
        ) { form.showDispatcharrPass = !form.showDispatcharrPass }
        DialbirdActionPill(
            label = stringResource(if (form.showDispatcharrApiSecrets) Res.string.source_dispatcharr_hide_api_creds else Res.string.source_dispatcharr_show_api_creds),
            selected = form.showDispatcharrApiSecrets,
            enabled = fieldsEnabled,
        ) { form.showDispatcharrApiSecrets = !form.showDispatcharrApiSecrets }
        if (onTestDispatcharr != null) {
            // Keep busy action pills enabled while ignoring duplicate presses so TV focus stays on the pressed pill (UI-26).
            DialbirdActionPill(
                label = stringResource(if (form.testingDispatcharr) Res.string.source_dispatcharr_testing else Res.string.source_dispatcharr_test),
                selected = true,
                accentTint = DialbirdGold,
                enabled = fieldsEnabled,
            ) {
                if (form.testingDispatcharr) return@DialbirdActionPill
                form.dispatcharrTestJob?.cancel()
                form.dispatcharrTestJob = editorScope.launch {
                    val effectiveToken = form.effectiveDispatcharrToken
                    val inputError = DispatcharrEditorValidation.validate(
                        form.dispatcharrUrl,
                        form.dispatcharrUser,
                        form.dispatcharrPass,
                        strictHttpsCredentials = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
                        apiUser = form.dispatcharrApiUser,
                        apiPass = form.dispatcharrApiPass,
                        apiToken = effectiveToken,
                    )
                    if (inputError != null) {
                        form.dispatcharrTestOk = false
                        form.dispatcharrTestMessage = getString(inputError)
                        return@launch
                    }
                    val testSeq = form.dispatcharrTestSeq
                    form.testingDispatcharr = true
                    form.dispatcharrTestMessage = null
                    val url = form.dispatcharrUrl
                    val profile = form.dispatcharrProfile
                    val user = form.dispatcharrUser
                    val pass = form.dispatcharrPass
                    val apiUser = form.dispatcharrApiUser
                    val apiPass = form.dispatcharrApiPass
                    val result = try {
                        onTestDispatcharr(url, profile, user, pass, apiUser, apiPass, effectiveToken)
                    } catch (c: CancellationException) {
                        if (testSeq == form.dispatcharrTestSeq) form.testingDispatcharr = false
                        throw c
                    } catch (_: Exception) {
                        DispatcharrProbeResult(ok = false, error = DispatcharrProbeError.UNREACHABLE)
                    }
                    if (testSeq != form.dispatcharrTestSeq) return@launch
                    form.testingDispatcharr = false
                    form.dispatcharrTestOk = result.ok
                    form.dispatcharrTestMessage = formatDispatcharrProbeMessage(result)
                    if (result.ok && existing == null && !form.nameEditedByUser && result.friendlyName.isNotBlank()) {
                        form.name = result.friendlyName.trim().take(80)
                    }
                }
            }
        }
        if (onDiscoverDispatcharr != null) {
            DialbirdActionPill(
                label = stringResource(if (form.findingDispatcharr) Res.string.source_dispatcharr_finding else Res.string.source_dispatcharr_find),
                enabled = fieldsEnabled,
            ) {
                if (form.findingDispatcharr) return@DialbirdActionPill
                form.dispatcharrFindNotice = null
                form.dispatcharrScan.start(editorScope, onDiscoverDispatcharr) { found ->
                    form.discoveredDispatcharr = found
                    if (found.isEmpty()) {
                        form.dispatcharrFindNotice = getString(Res.string.source_dispatcharr_none_found)
                    }
                }
            }
        }
    }
    if (form.discoveredDispatcharr.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            form.discoveredDispatcharr.forEach { server ->
                val version = server.version.takeIf { it.isNotBlank() }?.let { " (v$it)" }.orEmpty()
                val pillLabel = "${server.friendlyName.ifBlank { "Dispatcharr" }} · " +
                    "${DispatcharrEditorValidation.displayAuthority(server.baseUrl)}$version"
                DialbirdActionPill(
                    label = pillLabel,
                    selected = DispatcharrUrls.normalizeBaseUrl(form.dispatcharrUrl)?.baseUrl == server.baseUrl,
                    accentTint = DialbirdGold,
                    enabled = fieldsEnabled,
                ) {
                    form.updateDispatcharrUrl(server.baseUrl)
                }
            }
        }
    }
    form.dispatcharrFindNotice?.let { note ->
        Text(
            note,
            color = DialbirdTextMuted,
            fontSize = 12.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    form.dispatcharrTestMessage?.let { msg ->
        Text(
            msg,
            color = if (form.dispatcharrTestOk) DialbirdLiveGreen else DialbirdRose,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceEditorHdHomeRunSection(
    form: SourceEditorFormState,
    focus: SourceEditorFocusRequesters,
    existing: PlaylistSourceEntity?,
    defaultDispatcharrName: String,
    fieldsEnabled: Boolean,
    viewportWidth: Dp,
    viewportHeight: Dp,
    editorScope: CoroutineScope,
    onDiscoverHdHomeRun: (suspend () -> List<DiscoveredHdHomeRunTuner>)?,
) {
    Text(
        text = stringResource(Res.string.source_hdhr_description),
        color = DialbirdTextMuted,
        fontSize = 13.sp,
    )
    if (onDiscoverHdHomeRun != null) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DialbirdActionPill(
                label = stringResource(if (form.scanningHdhr) Res.string.source_hdhr_scanning else Res.string.source_hdhr_scan_lan),
                selected = true,
                accentTint = DialbirdGold,
                enabled = fieldsEnabled,
            ) {
                if (form.scanningHdhr) return@DialbirdActionPill
                form.hdhrScanNotice = null
                form.hdhrScan.start(editorScope, onDiscoverHdHomeRun) { found ->
                    form.discoveredTuners = found
                    if (found.isEmpty()) {
                        form.hdhrScanNotice = getString(Res.string.source_hdhr_none_found)
                    }
                }
            }
        }
    }
    if (form.discoveredTuners.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            form.discoveredTuners.forEach { tuner ->
                val pillLabel = "${tuner.friendlyName} · ${tuner.host} (${tuner.tunerCount}x)"
                val tunerBase = tuner.baseUrl
                    .takeIf { tuner.looksLikeDispatcharr && it.isNotBlank() }
                    ?.let { HdHomeRunClient.normalizeBase(it) }
                    ?.takeIf { it.isNotEmpty() }
                    ?: tuner.host
                DialbirdActionPill(
                    label = pillLabel,
                    selected = form.hdhomerunHost.trim().equals(tunerBase, ignoreCase = true),
                    accentTint = DialbirdGold,
                    enabled = fieldsEnabled,
                ) {
                    form.hdhomerunHost = tunerBase
                    form.hdhrScan.cancel()
                    // Guard auto-name with existing == null so editing a source never clobbers its custom name.
                    if (existing == null && !form.nameEditedByUser) form.name = tuner.friendlyName
                    form.maxConnections = tuner.tunerCount.coerceIn(1, 5)
                    form.hdhrLooksLikeDispatcharr = tuner.looksLikeDispatcharr
                    form.hdhrSaveProbeDone = false
                    form.validationError = null
                }
            }
        }
    }
    form.hdhrScanNotice?.let { note ->
        Text(
            note,
            color = DialbirdTextMuted,
            fontSize = 12.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    SourceTextField(
        value = form.hdhomerunHost,
        onValueChange = {
            form.hdhomerunHost = it
            form.hdhrScan.cancel()
            form.hdhrLooksLikeDispatcharr = false
            form.hdhrSaveProbeDone = false
            form.validationError = null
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
    if (form.hdhrLooksLikeDispatcharr) {
        Text(
            stringResource(Res.string.source_hdhr_dispatcharr_hint),
            color = DialbirdAccentText,
            fontSize = 13.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        val invalidDispatcharrUrl = stringResource(Res.string.source_dispatcharr_err_url)
        DialbirdActionPill(
            label = stringResource(Res.string.source_hdhr_use_dispatcharr),
            selected = true,
            accentTint = DialbirdGold,
            enabled = fieldsEnabled,
        ) {
            val host = form.hdhomerunHost.trim()
            val base = DispatcharrEditorValidation.baseUrlFromHdhrBase(
                if (host.startsWith("https://", true)) host else HdHomeRunClient.normalizeBase(host),
            )
            if (base.isEmpty()) {
                form.validationError = invalidDispatcharrUrl
                return@DialbirdActionPill
            }
            form.updateDispatcharrUrl(base)
            form.sourceType = SourceType.DISPATCHARR
            form.dispatcharrAutoConnections = true
            form.dispatcharrTestMessage = null
            if (existing == null && !form.nameEditedByUser) {
                form.name = defaultDispatcharrName
            }
            form.validationError = null
        }
    }
    SourceTextField(
        value = form.xmltvUrl,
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

internal fun validateStalkerSourceInputs(form: SourceEditorFormState): StringResource? {
    if (runCatching { StalkerPortal.endpoints(form.portalUrl) }.isFailure || !StalkerPortal.validMac(form.portalMac.trim())) {
        return Res.string.source_err_stalker_fields
    }
    if (form.portalUser.isBlank() != form.portalPassword.isBlank() ||
        (form.xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(form.xmltvUrl.trim()))
    ) {
        return Res.string.source_err_stalker_optional
    }
    return null
}

internal suspend fun validateHdHomeRunSourceInputs(
    form: SourceEditorFormState,
    onProbeHdHomeRun: (suspend (String) -> HdHomeRunDiscoverInfo?)?,
): SourceValidationOutcome {
    val cleanHdhr = HdHomeRunClient.normalizeBase(form.hdhomerunHost)
    if (cleanHdhr.isEmpty() || !HdHomeRunClient.isValidLanBase(cleanHdhr)) {
        return SourceValidationOutcome.Error(Res.string.source_hdhr_err_lan_host)
    }
    if (form.xmltvUrl.isNotBlank() && !StreamUrlResolver.isSafeHttpUrl(form.xmltvUrl.trim())) {
        return SourceValidationOutcome.Error(Res.string.source_err_xmltv_http)
    }
    if (onProbeHdHomeRun != null && !form.hdhrSaveProbeDone && !form.hdhrLooksLikeDispatcharr &&
        DispatcharrEditorValidation.shouldProbeHdhrOnSave(cleanHdhr, form.existingHdhrBase)
    ) {
        form.hdhrSaveProbeDone = true
        val info = runSuspendCatching { onProbeHdHomeRun(cleanHdhr) }.getOrNull()
        if (cleanHdhr != HdHomeRunClient.normalizeBase(form.hdhomerunHost)) {
            return SourceValidationOutcome.Abort
        }
        if (info != null) {
            // Adopt discovered tuner count on manual HDHR probe when the user left the default 1 stream (LA-03).
            if (form.maxConnections == 1 && info.tunerCount > 1) {
                form.maxConnections = info.tunerCount.coerceIn(1, 5)
            }
            if (DispatcharrUrls.looksLikeDispatcharr(info.friendlyName)) {
                form.hdhrLooksLikeDispatcharr = true
                return SourceValidationOutcome.Error(Res.string.source_hdhr_dispatcharr_hint)
            }
        }
    }
    return SourceValidationOutcome.Proceed
}
