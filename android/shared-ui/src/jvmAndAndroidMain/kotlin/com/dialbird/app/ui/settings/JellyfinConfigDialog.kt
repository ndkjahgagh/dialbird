package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.jellyfin.JellyfinDiscoveredServer
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private val SettingsQuickConnectShape = RoundedCornerShape(12.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JellyfinConfigDialog(
    jellyfinState: JellyfinUiState,
    onStartQuickConnect: (String) -> Unit,
    onCancelQuickConnect: () -> Unit,
    onSignInPassword: (String, String, String) -> Unit,
    onDismiss: () -> Unit,
    onDiscoverServers: (suspend () -> List<JellyfinDiscoveredServer>)? = null,
) {
    var serverUrl by remember { mutableStateOf(jellyfinState.serverUrl) }
    var useQuickConnect by remember { mutableStateOf(true) }
    var username by remember { mutableStateOf(jellyfinState.username) }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    val initialRevision = remember { jellyfinState.sessionRevision }
    val firstFocus = remember { FocusRequester() }
    val quickConnectActionFocus = remember { FocusRequester() }
    val passwordSignInFocus = remember { FocusRequester() }
    val isTv = LocalIsTvDevice.current
    var hadQuickConnectCode by remember { mutableStateOf(jellyfinState.quickConnectCode.isNotBlank()) }
    var wasAuthBusy by remember { mutableStateOf(jellyfinState.authBusy) }
    val busy = jellyfinState.authBusy
    val scanScope = rememberCoroutineScope()
    val serverScan = remember { SourceDiscovery() }
    var discoveredServers by remember { mutableStateOf<List<JellyfinDiscoveredServer>>(emptyList()) }
    var scanFoundNothing by remember { mutableStateOf(false) }

    LaunchedEffect(jellyfinState.sessionRevision) {
        if (jellyfinState.sessionRevision > initialRevision && jellyfinState.isConfigured) {
            onDismiss()
        }
    }
    LaunchedEffect(isTv, useQuickConnect, jellyfinState.quickConnectCode.isNotBlank(), busy) {
        val hasCode = jellyfinState.quickConnectCode.isNotBlank()
        if (isTv) {
            if (useQuickConnect && (hasCode != hadQuickConnectCode || (wasAuthBusy && !busy))) {
                withFrameNanos { }
                if (!quickConnectActionFocus.requestFocusSafely()) firstFocus.requestFocusSafely()
            } else if (!useQuickConnect && wasAuthBusy && !busy) {
                withFrameNanos { }
                if (!passwordSignInFocus.requestFocusSafely()) firstFocus.requestFocusSafely()
            }
        }
        hadQuickConnectCode = hasCode
        wasAuthBusy = busy
    }

    AdaptiveDialogScaffold(
        secure = true,
        title = stringResource(Res.string.settings_jellyfin_dialog_title),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 560.dp,
        dismissEnabled = !busy,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ClubhouseTextField(
                value = serverUrl,
                onValueChange = {
                    serverUrl = it
                    serverScan.cancel()
                },
                enabled = !busy && jellyfinState.quickConnectCode.isBlank(),
                singleLine = true,
                forceLtr = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                label = { Text(stringResource(Res.string.settings_jellyfin_url_label)) },
                placeholder = { Text("http://192.168.1.50:8096") },
                modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
            )

            // A code on screen belongs to the address it was requested from, so no new address is offered then.
            if (onDiscoverServers != null && jellyfinState.quickConnectCode.isBlank()) {
                DialbirdActionPill(
                    label = stringResource(
                        if (serverScan.busy) Res.string.source_hdhr_scanning else Res.string.settings_jellyfin_find_servers,
                    ),
                    accentTint = DialbirdGold,
                    enabled = !busy,
                    onClick = {
                        // Stays enabled while scanning so a TV remote does not lose its focused control.
                        if (!serverScan.busy) {
                            discoveredServers = emptyList()
                            scanFoundNothing = false
                            serverScan.start(scanScope, onDiscoverServers) { found ->
                                discoveredServers = found
                                scanFoundNothing = found.isEmpty()
                            }
                        }
                    },
                )
                if (discoveredServers.isNotEmpty()) {
                    Text(
                        text = stringResource(Res.string.settings_jellyfin_pick_server_hint),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        discoveredServers.forEach { server ->
                            DialbirdActionPill(
                                // The address always shows: anything on the LAN can answer with any name.
                                label = if (server.name == server.address) server.address else "${server.name} · ${server.address}",
                                selected = serverUrl.trim().equals(server.address, ignoreCase = true),
                                selectable = true,
                                role = Role.RadioButton,
                                accentTint = DialbirdGold,
                                enabled = !busy,
                                onClick = { serverUrl = server.address },
                            )
                        }
                    }
                }
                if (scanFoundNothing) {
                    Text(
                        text = stringResource(Res.string.settings_jellyfin_no_servers_found),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }

            Row(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_jellyfin_quick_connect_tab),
                    selected = useQuickConnect,
                    selectable = true,
                    enabled = !busy,
                    role = Role.Tab,
                    accentTint = DialbirdGold,
                    onClick = { useQuickConnect = true },
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_jellyfin_password_tab),
                    selected = !useQuickConnect,
                    selectable = true,
                    enabled = !busy,
                    role = Role.Tab,
                    accentTint = DialbirdGold,
                    onClick = {
                        onCancelQuickConnect()
                        useQuickConnect = false
                    },
                )
            }

            if (useQuickConnect) {
                Text(
                    text = stringResource(Res.string.settings_jellyfin_quick_connect_hint),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )
                if (jellyfinState.quickConnectCode.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(SettingsQuickConnectShape)
                            .background(DialbirdObsidian)
                            .border(1.dp, DialbirdAccentText.copy(alpha = 0.65f), SettingsQuickConnectShape)
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = jellyfinState.quickConnectCode,
                            color = DialbirdAccentText,
                            style = TabularTextStyle,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 6.sp,
                        )
                        Text(
                            text = stringResource(Res.string.settings_jellyfin_quick_connect_waiting),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_cancel),
                            accentTint = DialbirdRose,
                            focusRequester = quickConnectActionFocus,
                            onClick = onCancelQuickConnect,
                        )
                    }
                } else {
                    DialbirdActionPill(
                        label = stringResource(
                            if (busy) Res.string.common_loading else Res.string.settings_jellyfin_get_code_btn,
                        ),
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        enabled = !busy && serverUrl.isNotBlank(),
                        focusRequester = quickConnectActionFocus,
                        onClick = { onStartQuickConnect(serverUrl) },
                    )
                }
            } else {
                ClubhouseTextField(
                    value = username,
                    onValueChange = { username = it },
                    enabled = !busy,
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    label = { Text(stringResource(Res.string.source_field_username)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                ClubhouseTextField(
                    value = password,
                    onValueChange = { password = it },
                    enabled = !busy,
                    singleLine = true,
                    forceLtr = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    label = { Text(stringResource(Res.string.source_field_password)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(if (showPassword) Res.string.common_hide else Res.string.common_show),
                        enabled = !busy,
                        onClick = { showPassword = !showPassword },
                    )
                    DialbirdActionPill(
                        label = stringResource(if (busy) Res.string.common_loading else Res.string.settings_jellyfin_sign_in_btn),
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        enabled = !busy && serverUrl.isNotBlank() && username.isNotBlank(),
                        focusRequester = passwordSignInFocus,
                        onClick = { onSignInPassword(serverUrl, username, password) },
                    )
                }
            }

            jellyfinState.authError?.let { err ->
                Text(
                    err,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}
