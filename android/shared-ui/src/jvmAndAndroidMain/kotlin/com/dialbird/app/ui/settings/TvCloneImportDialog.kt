package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.withFrameNanos
import com.dialbird.app.ui.requestFocusSafely
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.SasEntryResult
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.normalizedPinOrNull
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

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
    val cancelFocus = remember { FocusRequester() }
    val feedback = remember { BringIntoViewRequester() }
    val isTv = LocalIsTvDevice.current
    var wasPulling by remember { mutableStateOf(false) }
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
    val sasShortErr = pluralStringResource(
        Res.plurals.tv_clone_sas_err_short_plural,
        LanTvCloneClient.MIN_SAS_ENTRY_CHARS,
        LanTvCloneClient.MIN_SAS_ENTRY_CHARS,
    )
    val sasMismatchErr = stringResource(Res.string.tv_clone_sas_err_mismatch)
    val invalidPortErr = stringResource(Res.string.tv_clone_err_invalid_port)

    fun parseValidPortOrNull(raw: String): Int? =
        raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    fun launchCertProbe(targetHost: String, targetPort: Int) {
        val probe = onProbeFingerprint ?: return
        if (pulling || targetHost.isBlank() || targetPort !in 1..65535) return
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
            if (seq != probeSeq || host.trim() != targetHost.trim() || parseValidPortOrNull(port) != targetPort) {
                return@launch
            }
            probing = false
            res.onSuccess { certHex ->
                probedCertHex = certHex
            }.onFailure {
                // P1-20: Never expose raw exception messages to UI; use localized probe failure copy.
                errorText = getString(Res.string.tv_clone_err_probe_failed)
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

    LaunchedEffect(pulling) {
        if (wasPulling && !pulling && isTv) {
            withFrameNanos { }
            cancelFocus.requestFocusSafely()
        }
        wasPulling = pulling
    }
    LaunchedEffect(errorText, statusText) {
        if (errorText != null || statusText != null) {
            withFrameNanos { }
            feedback.bringIntoView()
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
        secure = true,
        title = stringResource(Res.string.tv_clone_import_title),
        onDismissRequest = onDismiss,
        maxWidth = 580.dp,
        dismissEnabled = !pulling,
        // Discovery disables Scan before the first frame. Cancel remains available throughout discovery.
        initialFocusRequester = cancelFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    stringResource(Res.string.common_cancel), enabled = !pulling,
                    focusRequester = cancelFocus, onClick = onDismiss,
                )
                DialbirdActionPill(
                    label = stringResource(if (pulling) Res.string.tv_clone_importing else Res.string.tv_clone_import_confirm),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !pulling,
                ) {
                    if (pulling) return@DialbirdActionPill
                    val parsedPort = parseValidPortOrNull(port)
                    if (parsedPort == null) {
                        statusText = null
                        errorText = invalidPortErr
                        return@DialbirdActionPill
                    }
                    // Never release the PIN until a fingerprint is pinned from a typed, matching
                    // Security Code (or a manually transcribed fingerprint).
                    if (!LanTvCloneClient.isPinReleaseAllowed(fingerprint)) {
                        statusText = null
                        errorText = sasRequiredErr
                        return@DialbirdActionPill
                    }
                    val hostSnapshot = host.trim()
                    val pinSnapshot = pin.trim()
                    val fpSnapshot = fingerprint.trim()
                    pulling = true
                    errorText = null
                    statusText = null
                    scope.launch {
                        val res = runSuspendCatching {
                            onPullAndImport(hostSnapshot, parsedPort, pinSnapshot, fpSnapshot)
                        }
                        pulling = false
                        res.onSuccess { msg ->
                            pin = ""
                            statusText = msg
                        }.onFailure { error ->
                            errorText = when (error) {
                                is com.dialbird.app.data.config.BackupValidationException ->
                                    localizeBackupValidationError(error, fallbackRes = Res.string.err_backup_invalid_json)
                                is com.dialbird.app.LocalizedBackupRestoreException ->
                                    error.message?.takeIf { it.isNotBlank() } ?: getString(Res.string.tv_clone_err_import_failed)
                                is com.dialbird.app.LocalizedCloneImportException ->
                                    error.message?.takeIf { it.isNotBlank() } ?: getString(Res.string.tv_clone_err_import_failed)
                                else -> getString(Res.string.tv_clone_err_import_failed)
                            }
                        }
                    }
                }
            }
        },
    ) {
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

                ) {
                    if (scanning || pulling) return@DialbirdActionPill
                    if (isTv) cancelFocus.requestFocusSafely()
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
                        val parsedPort = parseValidPortOrNull(port)
                        if (parsedPort == null) {
                            errorText = invalidPortErr
                        } else {
                            if (isTv) cancelFocus.requestFocusSafely()
                            launchCertProbe(host, parsedPort)
                        }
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
                            enabled = !pulling,
                        ) {
                            if (pulling) return@DialbirdActionPill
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
            probedCertHex?.let { certHex ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(SourceInsetShape)
                        .background(if (sasConfirmed) DialbirdLiveGreen.copy(alpha = 0.12f) else DialbirdCardSurfaceFocused)
                        .border(1.dp, if (sasConfirmed) DialbirdLiveGreen else DialbirdBorderSubtle, SourceInsetShape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        pluralStringResource(
                            Res.plurals.tv_clone_sas_verify_prompt_plural,
                            LanTvCloneClient.MIN_SAS_ENTRY_CHARS,
                            LanTvCloneClient.MIN_SAS_ENTRY_CHARS,
                        ),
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
                        placeholder = { Text("XXXX-XXXX-XXXX-XXXX") },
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
                        onDone = { if (!pulling && sasEntry.isNotBlank()) verifyTypedSasCode(certHex) },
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

            TvCloneHostPortFields(
                host = host,
                port = port,
                isTv = isTv,
                invalidPort = errorText == invalidPortErr,
                enabled = !pulling,
                onHostChange = {
                    host = it
                    clearProbedVerification()
                    errorText = null
                },
                onPortChange = {
                    if (it.length <= 5 && it.all(Char::isDigit)) {
                        port = it
                        clearProbedVerification()
                        errorText = null
                    }
                },
            )
            if (onProbeFingerprint != null) {
                DialbirdActionPill(
                    label = stringResource(if (showManualFingerprint) Res.string.tv_clone_hide_manual_fp else Res.string.tv_clone_manual_fp_toggle),
                    selected = showManualFingerprint,
                    enabled = !pulling,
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
                    enabled = !pulling,
                    isError = errorText == sasRequiredErr,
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
                enabled = !pulling,
                label = { Text(stringResource(Res.string.tv_clone_pin_label)) },
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.NumberPassword),
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            val feedbackText = errorText ?: statusText
            feedbackText?.let {
                Text(
                    it,
                    color = if (errorText == null) DialbirdLiveGreen else DialbirdRose,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.bringIntoViewRequester(feedback)
                        .semantics { liveRegion = LiveRegionMode.Polite },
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
    invalidPort: Boolean,
    enabled: Boolean,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
) {
    val hostField: @Composable (Modifier) -> Unit = { mod ->
        ClubhouseTextField(
            value = host,
            onValueChange = onHostChange,
            enabled = enabled,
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
            enabled = enabled,
            isError = invalidPort,
            label = { Text(stringResource(Res.string.tv_clone_port_label)) },
            singleLine = true,
            forceLtr = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = mod,
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (isTv || maxWidth < 440.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                hostField(Modifier.fillMaxWidth())
                portField(Modifier.fillMaxWidth())
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                hostField(Modifier.weight(.68f))
                portField(Modifier.weight(.32f))
            }
        }
    }
}
