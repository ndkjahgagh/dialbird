package com.dialbird.app.ui.settings

import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.res.stringResource
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.theme.*
import kotlinx.coroutines.launch

private const val PARENTAL_BIOMETRIC_AUTHENTICATORS =
    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.BIOMETRIC_WEAK

private fun Context.findFragmentActivity(): FragmentActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is FragmentActivity) return current
        current = current.baseContext
    }
    return current as? FragmentActivity
}

internal fun isBiometricParentalAvailable(context: Context): Boolean = runCatching {
    BiometricManager.from(context).canAuthenticate(PARENTAL_BIOMETRIC_AUTHENTICATORS) ==
        BiometricManager.BIOMETRIC_SUCCESS
}.getOrDefault(false)

private fun launchParentalBiometricPrompt(
    activity: FragmentActivity,
    onAuthenticated: () -> Unit,
    onFallbackToPin: (String?) -> Unit,
) {
    val localized = AppLocaleContext.wrap(activity)
    val executor = ContextCompat.getMainExecutor(activity)
    val prompt = BiometricPrompt(
        activity,
        executor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                onAuthenticated()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                val userFallback = errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                    errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                    errorCode == BiometricPrompt.ERROR_CANCELED
                onFallbackToPin(
                    if (userFallback) null
                    else errString.toString().ifBlank { localized.getString(R.string.parental_biometric_unavailable) },
                )
            }
        },
    )
    val info = BiometricPrompt.PromptInfo.Builder()
        .setTitle(localized.getString(R.string.parental_biometric_title))
        .setSubtitle(localized.getString(R.string.parental_biometric_subtitle))
        .setNegativeButtonText(localized.getString(R.string.parental_biometric_negative))
        .setAllowedAuthenticators(PARENTAL_BIOMETRIC_AUTHENTICATORS)
        .build()
    runCatching { prompt.authenticate(info) }
        .onFailure { onFallbackToPin(localized.getString(R.string.parental_biometric_failed_open)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ParentPinDialog(viewModel: MainViewModel, create: Boolean, onDismiss: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = remember(context) { context.findFragmentActivity() }
    val biometricReady = remember(context) { isBiometricParentalAvailable(context) }
    val showBiometricUnlock = !create && !state.isTvDevice && state.biometricParentalEnabled && biometricReady && activity != null

    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val pinsMustMatchError = stringResource(R.string.parental_pins_must_match)
    AdaptiveDialog(onDismissRequest = { if (!busy) onDismiss() }, maxWidth = 420.dp) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose { dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        Column(Modifier.fillMaxWidth().background(PlexCardSurface, RoundedCornerShape(14.dp))
            .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(if (create) R.string.parental_create_pin_title else R.string.parental_enter_pin_title), color = PlexWhite)
            Text(stringResource(if (create) R.string.parental_create_pin_body else R.string.parental_enter_pin_body), color = PlexTextMuted)
            @Composable fun pinField(label: String, value: String, set: (String) -> Unit) {
                ClubhouseTextField(value, { if (it.length <= 8 && it.all { c -> c in '0'..'9' }) set(it) },
                    label = { Text(label) }, enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    visualTransformation = PasswordVisualTransformation(),
                    forceLtr = true)
            }
            pinField(stringResource(R.string.parental_pin_label), pin) { pin = it }
            if (create) pinField(stringResource(R.string.parental_confirm_pin_label), confirm) { confirm = it }
            error?.let { Text(it, color = PlexRose) }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PlexActionPill(stringResource(R.string.common_cancel), enabled = !busy, onClick = onDismiss)
                if (showBiometricUnlock) {
                    PlexActionPill(stringResource(R.string.parental_use_biometrics), enabled = !busy, accentTint = PlexLiveGreen) {
                        error = null
                        val hostActivity = activity ?: return@PlexActionPill
                        launchParentalBiometricPrompt(
                            activity = hostActivity,
                            onAuthenticated = {
                                viewModel.unlockParentalWithBiometric()
                                onDismiss()
                            },
                            onFallbackToPin = { msg -> error = msg },
                        )
                    }
                }
                PlexActionPill(stringResource(if (create) R.string.parental_save_pin else R.string.parental_unlock), selected = true, enabled = !busy && pin.length >= 4) {
                    if (create && confirm != pin) { error = pinsMustMatchError; return@PlexActionPill }
                    busy = true
                    scope.launch {
                        error = viewModel.submitParentPin(pin, create)
                        busy = false
                        if (error == null) onDismiss() else pin = ""
                    }
                }
            }
        }
    }
}

@Composable
internal fun BiometricParentalToggleRow(
    state: MainUiState,
    viewModel: MainViewModel,
) {
    if (state.isTvDevice || !state.parent.enabled) return
    val context = LocalContext.current
    val biometricReady = remember(context) { isBiometricParentalAvailable(context) }
    val canToggle = biometricReady || state.biometricParentalEnabled
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) PlexCardSurfaceFocused else PlexDrawerBlack)
            .border(
                width = if (focused) 2.dp else 0.75.dp,
                color = if (focused) ClubhouseFocus else PlexBorderSubtle.copy(alpha = 0.45f),
                shape = RoundedCornerShape(10.dp),
            )
            .onFocusChanged { focused = it.isFocused }
            .toggleable(
                value = state.biometricParentalEnabled,
                enabled = canToggle,
                role = Role.Switch,
                onValueChange = { next ->
                    if (!next || biometricReady) {
                        viewModel.setBiometricParentalEnabled(next)
                    }
                },
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(R.string.parental_biometric_toggle_title), color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = stringResource(if (biometricReady) R.string.parental_biometric_ready_sub else R.string.parental_biometric_not_set_sub),
                color = PlexTextSubtle,
                fontSize = 12.sp,
            )
        }
        Switch(
            checked = state.biometricParentalEnabled,
            onCheckedChange = null,
            enabled = canToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = PlexInk,
                checkedTrackColor = PlexGold,
                uncheckedThumbColor = PlexWhite,
                uncheckedTrackColor = PlexBorderSubtle,
            ),
        )
    }
}

@Composable
internal fun ParentRestrictions(state: MainUiState, viewModel: MainViewModel, onClose: () -> Unit) {
    val rules = state.parent
    if (!rules.unlocked) return
    var groupMode by remember { mutableStateOf(true) }
    var search by remember { mutableStateOf("") }
    val visibleChannels = remember(state.allEnabledChannels) {
        state.allEnabledChannels.filter { it.visibility == "visible" }
    }
    val groups = remember(visibleChannels, search) {
        visibleChannels.map { it.bucket }.filter { it.isNotBlank() }.distinct().filter { it.contains(search, true) }.sorted()
    }
    val channels = remember(visibleChannels, search) { visibleChannels.filter { it.title.contains(search, true) } }
    AdaptiveDialog(onClose, maxWidth = 580.dp) {
        Column(Modifier.fillMaxWidth().heightIn(max = 620.dp).background(PlexCardSurface, RoundedCornerShape(14.dp))
            .padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.parental_restricted_content), color = PlexWhite)
                PlexActionPill(stringResource(R.string.common_done), onClick = onClose)
            }
            Text(stringResource(R.string.parental_replay_controls_note), color = PlexTextMuted)
            PlexActionPill(stringResource(R.string.parental_lock_sports_replays), selected = rules.lockReplays) {
                viewModel.changeParentRules(rules.copy(lockReplays = !rules.lockReplays))
            }
            BiometricParentalToggleRow(state = state, viewModel = viewModel)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PlexActionPill(stringResource(R.string.browse_groups), selected = groupMode) { groupMode = true; search = "" }
                PlexActionPill(stringResource(R.string.nav_channels_short), selected = !groupMode) { groupMode = false; search = "" }
            }
            ClubhouseTextField(search, { search = it }, singleLine = true, label = { Text(stringResource(R.string.parental_filter_list)) }, modifier = Modifier.fillMaxWidth())
            LazyColumn(modifier = Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (groupMode) items(groups, key = { it }) { group ->
                    val locked = group in rules.groups
                    val grpLabel = DialbirdStringMappers.localizedBucketLabel(group)
                    PlexActionPill(
                        stringResource(if (locked) R.string.parental_locked_item else R.string.parental_allowed_item, grpLabel),
                        selected = locked,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        viewModel.changeParentRules(rules.copy(groups = if (locked) rules.groups - group else rules.groups + group))
                    }
                } else items(channels, key = { it.channelId }) { ch ->
                    val key = ch.canonicalKey.takeIf { it.isNotEmpty() }?.let { "feed:$it" } ?: ch.channelId
                    val keys = setOf(key, ch.channelId)
                    val locked = keys.any { it in rules.channels }
                    PlexActionPill(
                        stringResource(if (locked) R.string.parental_locked_item else R.string.parental_allowed_item, ch.title),
                        selected = locked,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        viewModel.changeParentRules(rules.copy(channels = if (locked) rules.channels - keys else rules.channels + keys))
                    }
                }
            }
        }
    }
}
