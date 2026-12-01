package com.dialbird.app.ui.settings

import android.content.Context
import android.content.ContextWrapper
import android.view.KeyEvent
import android.view.WindowManager
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private const val PARENTAL_BIOMETRIC_AUTHENTICATORS =
    BiometricManager.Authenticators.BIOMETRIC_STRONG
private val TV_PIN_KEYPAD_ROWS = listOf(
    listOf('1', '2', '3', '4', '5'),
    listOf('6', '7', '8', '9', '0'),
)
private val PinDisplayShape = RoundedCornerShape(10.dp)
private val PinStepBarShape = RoundedCornerShape(2.dp)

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
    onInvalidated: () -> Unit,
    onFallbackToPin: (String?) -> Unit,
) {
    val localized = AppLocaleContext.wrap(activity)
    val cipher = com.dialbird.app.data.config.ParentalBiometricKey.preparePromptCipher(
        onInvalidated = onInvalidated,
    )
    if (cipher == null) {
        onFallbackToPin(localized.getString(R.string.parental_biometric_unavailable))
        return
    }
    val executor = ContextCompat.getMainExecutor(activity)
    val prompt = BiometricPrompt(
        activity,
        executor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (com.dialbird.app.data.config.ParentalBiometricKey.verifyAuthenticatedCipher(result.cryptoObject?.cipher)) {
                    onAuthenticated()
                } else {
                    onFallbackToPin(localized.getString(R.string.parental_biometric_unavailable))
                }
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
    runCatching { prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher)) }
        .onFailure { onFallbackToPin(localized.getString(R.string.parental_biometric_failed_open)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ParentPinDialog(viewModel: MainViewModel, create: Boolean, onDismiss: () -> Unit) {
    val isTv = LocalIsTvDevice.current
    val biometricEnabledFlow = remember(viewModel) {
        viewModel.uiState.map { it.biometricParentalEnabled }.distinctUntilChanged()
    }
    val biometricParentalEnabled by biometricEnabledFlow.collectAsStateWithLifecycle(initialValue = false)
    val context = LocalContext.current
    val activity = remember(context) { context.findFragmentActivity() }
    val biometricReady by androidx.compose.runtime.produceState(initialValue = false, context) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            isBiometricParentalAvailable(context)
        }
    }
    val showBiometricUnlock = !create && !isTv && biometricParentalEnabled && biometricReady && activity != null

    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var tvConfirmStep by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val pinsMustMatchError = stringResource(R.string.parental_pins_must_match)
    val initialFocus = remember { FocusRequester() }

    fun appendTvDigit(d: Char) {
        if (busy) return
        error = null
        if (create && tvConfirmStep) {
            if (confirm.length < 8) confirm += d
        } else {
            if (pin.length < 8) pin += d
        }
    }

    fun backspaceTvDigit() {
        if (busy) return
        error = null
        if (create && tvConfirmStep) {
            if (confirm.isNotEmpty()) confirm = confirm.dropLast(1)
        } else {
            if (pin.isNotEmpty()) pin = pin.dropLast(1)
        }
    }

    fun submitNow() {
        if (busy) return
        if (isTv && create && !tvConfirmStep) {
            if (pin.length >= 4) {
                tvConfirmStep = true
                error = null
            }
            return
        }
        if (create && confirm != pin) {
            error = pinsMustMatchError
            if (isTv) {
                confirm = ""
                tvConfirmStep = false
                pin = ""
            }
            return
        }
        busy = true
        scope.launch {
            error = viewModel.submitParentPin(pin, create)
            busy = false
            if (error == null) onDismiss() else {
                pin = ""
                confirm = ""
                tvConfirmStep = false
            }
        }
    }

    val activeTvValue = if (create && tvConfirmStep) confirm else pin
    val canSubmit = if (isTv && create && !tvConfirmStep) {
        !busy && pin.length >= 4
    } else if (create) {
        !busy && pin.length >= 4 && confirm.length >= 4
    } else {
        !busy && pin.length >= 4
    }

    AdaptiveDialogScaffold(
        title = stringResource(if (create) R.string.parental_create_pin_title else R.string.parental_enter_pin_title),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 440.dp,
        dismissEnabled = !busy,
        initialFocusRequester = initialFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(R.string.common_cancel), enabled = !busy, onClick = onDismiss)
                if (showBiometricUnlock) {
                    DialbirdActionPill(stringResource(R.string.parental_use_biometrics), enabled = !busy, accentTint = DialbirdLiveGreen) {
                        error = null
                        val hostActivity = activity ?: return@DialbirdActionPill
                        launchParentalBiometricPrompt(
                            activity = hostActivity,
                            onAuthenticated = {
                                viewModel.unlockParentalWithBiometric()
                                onDismiss()
                            },
                            onInvalidated = { viewModel.handleBiometricKeyInvalidated() },
                            onFallbackToPin = { msg -> error = msg },
                        )
                    }
                }
                DialbirdActionPill(
                    label = stringResource(
                        when {
                            isTv && create && !tvConfirmStep -> R.string.common_continue
                            create -> R.string.parental_save_pin
                            else -> R.string.parental_unlock
                        }
                    ),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = canSubmit,
                    onClick = ::submitNow,
                )
            }
        },
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose { dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .onPreviewKeyEvent { ev ->
                    if (!isTv || ev.nativeKeyEvent.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                    val kc = ev.nativeKeyEvent.keyCode
                    when {
                        kc in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                            appendTvDigit(('0'.code + (kc - KeyEvent.KEYCODE_0)).toChar())
                            true
                        }
                        kc == KeyEvent.KEYCODE_DEL -> {
                            backspaceTvDigit()
                            true
                        }
                        else -> false
                    }
                },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(if (create) R.string.parental_create_pin_body else R.string.parental_enter_pin_body), color = DialbirdTextMuted, fontSize = 13.sp)
            if (isTv) {
                // UI-P1-15: TV-safe masked keypad + direct 0-9 remote keys (avoids full-screen TV soft keyboard exposure).
                if (create) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(4.dp)
                                .clip(PinStepBarShape)
                                .background(if (tvConfirmStep) DialbirdLiveGreen else DialbirdAccentText),
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(4.dp)
                                .clip(PinStepBarShape)
                                .background(if (tvConfirmStep) DialbirdAccentText else DialbirdCardDivider),
                        )
                    }
                }
                Text(
                    text = stringResource(
                        if (create && tvConfirmStep) R.string.parental_confirm_pin_label else R.string.parental_pin_label,
                    ),
                    color = DialbirdAccentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PinDisplayShape)
                        .background(DialbirdObsidian)
                        .border(1.dp, if (error != null) DialbirdRose else DialbirdBorderSubtle, PinDisplayShape)
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val slotCount = maxOf(4, activeTvValue.length)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (idx in 0 until slotCount) {
                            val filled = idx < activeTvValue.length
                            Box(
                                modifier = Modifier
                                    .size(14.dp)
                                    .clip(CircleShape)
                                    .background(if (filled) DialbirdAccentText else Color.Transparent)
                                    .border(
                                        width = if (filled) 0.dp else 1.5.dp,
                                        color = if (filled) Color.Transparent else DialbirdBorderSubtle,
                                        shape = CircleShape,
                                    ),
                            )
                        }
                    }
                }
                Text(stringResource(R.string.parental_tv_pin_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TV_PIN_KEYPAD_ROWS.forEachIndexed { rowIdx, digits ->
                        Row(
                            modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            digits.forEachIndexed { colIdx, digit ->
                                DialbirdActionPill(
                                    label = digit.toString(),
                                    enabled = !busy && activeTvValue.length < 8,
                                    focusRequester = if (rowIdx == 0 && colIdx == 0) initialFocus else null,
                                    modifier = Modifier.weight(1f),
                                ) { appendTvDigit(digit) }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
                        DialbirdActionPill(stringResource(R.string.common_clear), enabled = !busy && activeTvValue.isNotEmpty()) {
                            if (create && tvConfirmStep) confirm = "" else pin = ""
                            error = null
                        }
                        DialbirdActionPill(
                            label = "⌫",
                            enabled = !busy && activeTvValue.isNotEmpty(),
                            contentDescription = stringResource(R.string.common_delete),
                        ) { backspaceTvDigit() }
                    }
                }
            } else {
                @Composable
                fun pinField(label: String, value: String, isFirst: Boolean, set: (String) -> Unit) {
                    ClubhouseTextField(
                        value = value,
                        onValueChange = { if (it.length <= 8 && it.all { c -> c in '0'..'9' }) { set(it); error = null } },
                        label = { Text(label) },
                        supportingText = {
                            if (value.length < 4) {
                                Text(stringResource(R.string.parental_pin_length_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
                            }
                        },
                        isError = error != null,
                        enabled = !busy,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().let { if (isFirst) it.focusRequester(initialFocus) else it },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = PasswordVisualTransformation(),
                        forceLtr = true,
                    )
                }
                pinField(stringResource(R.string.parental_pin_label), pin, isFirst = true) { pin = it }
                if (create) pinField(stringResource(R.string.parental_confirm_pin_label), confirm, isFirst = false) { confirm = it }
            }
            if (activeTvValue.length < 4 && isTv) {
                Text(stringResource(R.string.parental_pin_length_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
            }
            error?.let {
                Text(
                    it,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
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
    val biometricReady by androidx.compose.runtime.produceState(initialValue = false, context) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            isBiometricParentalAvailable(context)
        }
    }
    val canToggle = biometricReady || state.biometricParentalEnabled
    SettingToggleRow(
        title = stringResource(R.string.parental_biometric_toggle_title),
        subtitle = stringResource(if (biometricReady) R.string.parental_biometric_ready_sub else R.string.parental_biometric_not_set_sub),
        checked = state.biometricParentalEnabled,
        enabled = canToggle,
        onCheckedChange = { next ->
            if (!next || biometricReady) {
                viewModel.setBiometricParentalEnabled(next)
            }
        },
    )
}

@Composable
internal fun ParentRestrictions(state: MainUiState, viewModel: MainViewModel, onClose: () -> Unit) {
    val rules = state.parent
    if (!rules.unlocked) return
    var groupMode by remember { mutableStateOf(true) }
    var search by remember { mutableStateOf("") }
    val firstFocus = remember { FocusRequester() }
    val visibleChannels = remember(state.allEnabledChannels) {
        state.allEnabledChannels.filter { it.visibility == "visible" }
    }
    val allRawGroups = remember(visibleChannels, state.channelPrefs) {
        (visibleChannels.map { it.bucket } + state.channelPrefs.values.mapNotNull { it.customGroup?.trim() })
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
    }
    // UI-P1-15: Match search against localized bucket display labels (e.g., Arabic/Spanish) as well as raw keys.
    val localizedGroups = if (groupMode) {
        allRawGroups.map { raw -> raw to DialbirdStringMappers.localizedBucketLabel(raw) }
    } else {
        emptyList()
    }
    val groups = remember(localizedGroups, search, groupMode) {
        if (!groupMode) emptyList()
        else if (search.isBlank()) localizedGroups
        else localizedGroups.filter { (raw, label) ->
            raw.contains(search, ignoreCase = true) || label.contains(search, ignoreCase = true)
        }
    }
    val channels by produceState(
        initialValue = if (groupMode) emptyList() else visibleChannels,
        key1 = visibleChannels,
        key2 = search,
        key3 = groupMode,
    ) {
        if (groupMode) {
            value = emptyList()
            return@produceState
        }
        val q = search.trim()
        if (q.isEmpty()) {
            value = visibleChannels
            return@produceState
        }
        kotlinx.coroutines.delay(120L)
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            visibleChannels.filter { it.title.contains(q, ignoreCase = true) }
        }
    }

    AdaptiveDialogScaffold(
        title = stringResource(R.string.parental_restricted_content),
        onDismissRequest = onClose,
        maxWidth = 580.dp,
        initialFocusRequester = firstFocus,
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose { dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        Text(stringResource(R.string.parental_replay_controls_note), color = DialbirdTextMuted, fontSize = 13.sp)
        DialbirdActionPill(
            stringResource(R.string.parental_lock_sports_replays),
            selected = rules.lockReplays,
            selectable = true,
            accentTint = if (rules.lockReplays) DialbirdRose else null,
            role = Role.Checkbox,
            focusRequester = firstFocus,
        ) {
            viewModel.changeParentRules(rules.copy(lockReplays = !rules.lockReplays))
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
        // UI-P1-15: Biometric toggle lives solely on the main Parental Controls Settings card (removed duplicate here).
        Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DialbirdActionPill(stringResource(R.string.browse_groups), selected = groupMode, selectable = true, role = Role.Tab) { groupMode = true; search = "" }
            DialbirdActionPill(stringResource(R.string.nav_channels_short), selected = !groupMode, selectable = true, role = Role.Tab) { groupMode = false; search = "" }
        }
        ClubhouseTextField(
            value = search,
            onValueChange = { search = it },
            singleLine = true,
            label = { Text(stringResource(R.string.parental_filter_list)) },
            modifier = Modifier.fillMaxWidth(),
        )
        LazyColumn(modifier = Modifier.weight(1f, fill = false).heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (groupMode) items(groups, key = { it.first }, contentType = { "parent_group" }) { (group, grpLabel) ->
                val locked = group in rules.groups
                DialbirdActionPill(
                    stringResource(if (locked) R.string.parental_locked_item else R.string.parental_allowed_item, grpLabel),
                    selected = locked,
                    selectable = true,
                    accentTint = if (locked) DialbirdRose else null,
                    role = Role.Checkbox,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    viewModel.changeParentRules(rules.copy(groups = if (locked) rules.groups - group else rules.groups + group))
                }
            } else items(channels, key = { it.channelId }, contentType = { "parent_ch" }) { ch ->
                val key = ch.canonicalKey.takeIf { it.isNotEmpty() }?.let { "feed:$it" } ?: ch.channelId
                val locked = key in rules.channels || ch.channelId in rules.channels
                DialbirdActionPill(
                    stringResource(if (locked) R.string.parental_locked_item else R.string.parental_allowed_item, ch.title),
                    selected = locked,
                    selectable = true,
                    accentTint = if (locked) DialbirdRose else null,
                    role = Role.Checkbox,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val keys = setOf(key, ch.channelId)
                    viewModel.changeParentRules(rules.copy(channels = if (locked) rules.channels - keys else rules.channels + keys))
                }
            }
        }
    }
}
