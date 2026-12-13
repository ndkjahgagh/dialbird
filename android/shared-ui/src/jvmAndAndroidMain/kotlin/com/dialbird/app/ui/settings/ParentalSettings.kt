package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformDialogWindowEffect
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.dialbirdDigitCharOrNull
import com.dialbird.app.ui.isDeleteKey
import com.dialbird.app.ui.normalizedPinOrNull
import com.dialbird.app.ui.theme.*
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val TV_PIN_KEYPAD_ROWS = listOf(
    listOf('1', '2', '3', '4', '5'),
    listOf('6', '7', '8', '9', '0'),
)
private val PinDisplayShape = RoundedCornerShape(10.dp)

/** Rating-board codes (identical in every locale) for [ParentalGate.MAX_RATING_CHOICES]. */
private val MAX_RATING_CHOICE_LABELS = mapOf(
    "G" to "G / TV-G",
    "PG" to "PG / TV-PG",
    "PG-13" to "PG-13 / TV-14",
    "R" to "R / TV-MA",
)
private val PinStepBarShape = RoundedCornerShape(2.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParentPinDialog(store: DialbirdStore, create: Boolean, onDismiss: () -> Unit) {
    val isTv = LocalIsTvDevice.current
    val biometricEnabledFlow = remember(store) {
        store.uiState.map { it.biometricParentalEnabled }.distinctUntilChanged()
    }
    val biometricParentalEnabled by biometricEnabledFlow.collectAsStateMultiplatform(initial = false)
    val platformUi = LocalDialbirdPlatformUi.current
    val biometricReady by produceState(initialValue = false, platformUi) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            platformUi.isBiometricParentalAvailable()
        }
    }
    val showBiometricUnlock = !create && !isTv && biometricParentalEnabled && biometricReady
    val biometricTitle = stringResource(Res.string.parental_biometric_title)
    val biometricSubtitle = stringResource(Res.string.parental_biometric_subtitle)

    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var tvConfirmStep by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val pinsMustMatchError = stringResource(Res.string.parental_pins_must_match)
    // D-43: a fail-closed (missing, moved or modified) desktop parental store rejects every PIN; explain the reset.
    val integrityFailedMessage = stringResource(Res.string.parental_store_integrity_failed)
    val parentalStoreIntegrityFailed by produceState(initialValue = false, store, create) {
        value = !create && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            store.isParentalStoreIntegrityFailed()
        }
    }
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
            error = try {
                store.submitParentPin(pin, create)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                t.message?.takeIf { it.isNotBlank() } ?: pinsMustMatchError
            } finally {
                busy = false
            }
            if (error != null && !create && parentalStoreIntegrityFailed) error = integrityFailedMessage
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
        title = stringResource(if (create) Res.string.parental_create_pin_title else Res.string.parental_enter_pin_title),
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
                DialbirdActionPill(stringResource(Res.string.common_cancel), enabled = !busy, onClick = onDismiss)
                if (showBiometricUnlock) {
                    DialbirdActionPill(stringResource(Res.string.parental_use_biometrics), enabled = !busy, accentTint = DialbirdLiveGreen) {
                        error = null
                        platformUi.launchBiometricPrompt(
                            title = biometricTitle,
                            subtitle = biometricSubtitle,
                            onSuccess = {
                                store.unlockParentalWithBiometric()
                                onDismiss()
                            },
                            onKeyInvalidated = { store.handleBiometricKeyInvalidated() },
                            onFailure = { msg -> error = msg },
                        )
                    }
                }
                DialbirdActionPill(
                    label = stringResource(
                        when {
                            isTv && create && !tvConfirmStep -> Res.string.common_continue
                            create -> Res.string.parental_save_pin
                            else -> Res.string.parental_unlock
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
        PlatformDialogWindowEffect(secure = true)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .onPreviewKeyEvent { ev ->
                    if (!isTv || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val digit = ev.dialbirdDigitCharOrNull()
                    when {
                        digit != null -> {
                            appendTvDigit(digit)
                            true
                        }
                        ev.isDeleteKey() -> {
                            backspaceTvDigit()
                            true
                        }
                        else -> false
                    }
                },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(if (create) Res.string.parental_create_pin_body else Res.string.parental_enter_pin_body), color = DialbirdTextMuted, fontSize = 13.sp)
            if (parentalStoreIntegrityFailed && error == null) {
                Text(integrityFailedMessage, color = DialbirdRose, fontSize = 13.sp)
            }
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
                        if (create && tvConfirmStep) Res.string.parental_confirm_pin_label else Res.string.parental_pin_label,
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
                Text(stringResource(Res.string.parental_tv_pin_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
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
                        DialbirdActionPill(stringResource(Res.string.common_clear), enabled = !busy && activeTvValue.isNotEmpty()) {
                            if (create && tvConfirmStep) confirm = "" else pin = ""
                            error = null
                        }
                        DialbirdActionPill(
                            label = "⌫",
                            enabled = !busy && activeTvValue.isNotEmpty(),
                            contentDescription = stringResource(Res.string.common_delete),
                        ) { backspaceTvDigit() }
                    }
                }
            } else {
                @Composable
                fun pinField(label: String, value: String, isFirst: Boolean, set: (String) -> Unit) {
                    ClubhouseTextField(
                        value = value,
                        onValueChange = { input ->
                            input.normalizedPinOrNull(8)?.let {
                                set(it)
                                error = null
                            }
                        },
                        label = { Text(label) },
                        supportingText = {
                            if (value.length < 4) {
                                Text(stringResource(Res.string.parental_pin_length_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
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
                pinField(stringResource(Res.string.parental_pin_label), pin, isFirst = true) { pin = it }
                if (create) pinField(stringResource(Res.string.parental_confirm_pin_label), confirm, isFirst = false) { confirm = it }
            }
            if (activeTvValue.length < 4 && isTv) {
                Text(stringResource(Res.string.parental_pin_length_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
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
fun BiometricParentalToggleRow(
    state: MainUiState,
    store: DialbirdStore,
) {
    if (state.isTvDevice || !state.parent.enabled) return
    val platformUi = LocalDialbirdPlatformUi.current
    val biometricReady by produceState(initialValue = false, platformUi) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            platformUi.isBiometricParentalAvailable()
        }
    }
    val canToggle = biometricReady || state.biometricParentalEnabled
    SettingToggleRow(
        title = stringResource(Res.string.parental_biometric_toggle_title),
        subtitle = stringResource(if (biometricReady) Res.string.parental_biometric_ready_sub else Res.string.parental_biometric_not_set_sub),
        checked = state.biometricParentalEnabled,
        enabled = canToggle,
        onCheckedChange = { next ->
            if (!next || biometricReady) {
                store.setBiometricParentalEnabled(next)
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParentRestrictions(state: MainUiState, store: DialbirdStore, onClose: () -> Unit) {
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
    val groupResources = remember(allRawGroups, groupMode) {
        if (groupMode) allRawGroups.associateWith(DialbirdStringMappers::bucketLabelRes) else emptyMap()
    }
    val resources = remember(groupResources) { groupResources.values.filterNotNull().distinct() }
    val translations = resources.map { resource -> stringResource(resource) }
    val localizedGroups = remember(groupResources, translations) {
        val byResource = resources.zip(translations).toMap()
        groupResources.map { (raw, resource) -> raw to (resource?.let(byResource::get) ?: raw) }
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
        title = stringResource(Res.string.parental_restricted_content),
        onDismissRequest = onClose,
        maxWidth = 580.dp,
        initialFocusRequester = firstFocus,
    ) {
        PlatformDialogWindowEffect(secure = true)
        Text(stringResource(Res.string.parental_replay_controls_note), color = DialbirdTextMuted, fontSize = 13.sp)
        DialbirdActionPill(
            stringResource(Res.string.parental_lock_sports_replays),
            selected = rules.lockReplays,
            selectable = true,
            accentTint = if (rules.lockReplays) DialbirdRose else null,
            role = Role.Checkbox,
            focusRequester = firstFocus,
        ) {
            store.changeParentRules(rules.copy(lockReplays = !rules.lockReplays))
        }
        // D-44: content limits the engine (ParentalGate) enforces while locked.
        SettingToggleRow(
            title = stringResource(Res.string.parental_block_adult_title),
            subtitle = stringResource(Res.string.parental_block_adult_sub),
            checked = rules.blockAdult,
            onCheckedChange = { next -> store.changeParentRules(rules.copy(blockAdult = next)) },
        )
        Text(stringResource(Res.string.parental_max_rating_title), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Text(stringResource(Res.string.parental_max_rating_sub), color = DialbirdTextMuted, fontSize = 13.sp)
        val ratingChoice = ParentalGate.normalizeMaxRatingChoice(rules.maxRating)
        FlowRow(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(
                stringResource(Res.string.parental_max_rating_off),
                selected = ratingChoice == null,
                selectable = true,
                role = Role.RadioButton,
            ) {
                if (ratingChoice != null) store.changeParentRules(rules.copy(maxRating = null))
            }
            ParentalGate.MAX_RATING_CHOICES.forEach { choice ->
                DialbirdActionPill(
                    MAX_RATING_CHOICE_LABELS[choice] ?: choice,
                    selected = ratingChoice == choice,
                    selectable = true,
                    accentTint = if (ratingChoice == choice) DialbirdRose else null,
                    role = Role.RadioButton,
                ) {
                    if (ratingChoice != choice) store.changeParentRules(rules.copy(maxRating = choice))
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
        // UI-P1-15: Biometric toggle lives solely on the main Parental Controls Settings card (removed duplicate here).
        Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DialbirdActionPill(stringResource(Res.string.browse_groups), selected = groupMode, selectable = true, role = Role.Tab) { groupMode = true; search = "" }
            DialbirdActionPill(stringResource(Res.string.nav_channels_short), selected = !groupMode, selectable = true, role = Role.Tab) { groupMode = false; search = "" }
        }
        ClubhouseTextField(
            value = search,
            onValueChange = { search = it },
            singleLine = true,
            label = { Text(stringResource(Res.string.parental_filter_list)) },
            modifier = Modifier.fillMaxWidth(),
        )
        LazyColumn(modifier = Modifier.weight(1f, fill = false).heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (groupMode) items(groups, key = { it.first }, contentType = { "parent_group" }) { (group, grpLabel) ->
                val locked = group in rules.groups
                DialbirdActionPill(
                    stringResource(if (locked) Res.string.parental_locked_item else Res.string.parental_allowed_item, grpLabel),
                    selected = locked,
                    selectable = true,
                    accentTint = if (locked) DialbirdRose else null,
                    role = Role.Checkbox,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    store.changeParentRules(rules.copy(groups = if (locked) rules.groups - group else rules.groups + group))
                }
            } else items(channels, key = { it.channelId }, contentType = { "parent_ch" }) { ch ->
                val key = ch.canonicalKey.takeIf { it.isNotEmpty() }?.let { "feed:$it" } ?: ch.channelId
                val locked = key in rules.channels || ch.channelId in rules.channels
                DialbirdActionPill(
                    stringResource(if (locked) Res.string.parental_locked_item else Res.string.parental_allowed_item, ch.title),
                    selected = locked,
                    selectable = true,
                    accentTint = if (locked) DialbirdRose else null,
                    role = Role.Checkbox,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val keys = setOf(key, ch.channelId)
                    store.changeParentRules(rules.copy(channels = if (locked) rules.channels - keys else rules.channels + keys))
                }
            }
        }
    }
}
