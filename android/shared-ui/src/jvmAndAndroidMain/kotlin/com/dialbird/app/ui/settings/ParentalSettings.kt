package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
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
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdPinDotsDisplay
import com.dialbird.app.ui.DialbirdPinStepIndicator
import com.dialbird.app.ui.DialbirdTvPinKeypad
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformDialogWindowEffect
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.handleDialbirdPinKeyEvent
import com.dialbird.app.ui.normalizedPinOrNull
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.*
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

/** Rating-board codes (identical in every locale) for [ParentalGate.MAX_RATING_CHOICES]. */
private val MAX_RATING_CHOICE_LABELS = mapOf(
    "G" to "G / TV-G",
    "PG" to "PG / TV-PG",
    "PG-13" to "PG-13 / TV-14",
    "R" to "R / TV-MA",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParentPinDialog(store: DialbirdStore, create: Boolean, onDismiss: () -> Unit) {
    // Capture create mode at open so toggling parent.enabled during submission never flickers the title.
    val createMode = remember { create }
    val isTv = LocalIsTvDevice.current
    val biometricEnabledFlow = remember(store) {
        store.uiState.map { it.biometricParentalEnabled }.distinctUntilChanged()
    }
    val biometricParentalEnabled by biometricEnabledFlow.collectAsStateMultiplatform(initial = false)
    val hostForegroundFlow = remember(store) {
        store.uiState.map { it.isHostForeground }.distinctUntilChanged()
    }
    val isHostForeground by hostForegroundFlow.collectAsStateMultiplatform(initial = true)
    val platformUi = LocalDialbirdPlatformUi.current
    val biometricReady by produceState(initialValue = false, platformUi, isHostForeground) {
        value = withContext(Dispatchers.IO) {
            platformUi.isBiometricParentalAvailable()
        }
    }
    val showBiometricUnlock = !createMode && !isTv && biometricParentalEnabled && biometricReady
    val biometricTitle = stringResource(Res.string.parental_biometric_title)
    val biometricSubtitle = stringResource(Res.string.parental_biometric_subtitle)
    val biometricUnavailableMsg = stringResource(Res.string.parental_biometric_unavailable)
    val biometricFailedOpenMsg = stringResource(Res.string.parental_biometric_failed_open)

    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var tvConfirmStep by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var focusRestoreSeq by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val pinsMustMatchError = stringResource(Res.string.parental_pins_must_match)
    // D-43: a fail-closed (missing, moved or modified) desktop parental store rejects every PIN; explain the reset.
    val integrityFailedMessage = stringResource(Res.string.parental_store_integrity_failed)
    val parentalStoreIntegrityFailed by produceState(initialValue = false, store, createMode) {
        value = !createMode && withContext(Dispatchers.IO) {
            store.isParentalStoreIntegrityFailed()
        }
    }
    val initialFocus = remember { FocusRequester() }
    val submitFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }

    fun appendTvDigit(d: Char) {
        if (busy) return
        error = null
        if (createMode && tvConfirmStep) {
            if (confirm.length < 8) confirm += d
        } else {
            if (pin.length < 8) pin += d
        }
    }

    fun backspaceTvDigit() {
        if (busy) return
        error = null
        if (createMode && tvConfirmStep) {
            if (confirm.isNotEmpty()) confirm = confirm.dropLast(1)
        } else {
            if (pin.isNotEmpty()) pin = pin.dropLast(1)
        }
    }

    fun clearTvDigits() {
        if (busy) return
        if (createMode && tvConfirmStep) confirm = "" else pin = ""
        error = null
    }

    fun handlePinKey(ev: KeyEvent): Boolean = handleDialbirdPinKeyEvent(
        ev = ev,
        isTv = isTv,
        enabled = !busy,
        onDigit = ::appendTvDigit,
        onBackspace = ::backspaceTvDigit,
    )

    fun submitNow() {
        if (busy) return
        if (isTv && createMode && !tvConfirmStep) {
            if (pin.length >= 4) {
                tvConfirmStep = true
                error = null
                focusRestoreSeq++
            }
            return
        }
        if (createMode && confirm != pin) {
            error = pinsMustMatchError
            if (isTv) {
                confirm = ""
                tvConfirmStep = false
                pin = ""
                focusRestoreSeq++
            }
            return
        }
        busy = true
        scope.launch {
            error = try {
                store.submitParentPin(pin, createMode)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                t.message?.takeIf { it.isNotBlank() } ?: pinsMustMatchError
            } finally {
                busy = false
            }
            if (error != null && !createMode && parentalStoreIntegrityFailed) error = integrityFailedMessage
            if (error == null) {
                onDismiss()
            } else {
                pin = ""
                confirm = ""
                tvConfirmStep = false
                focusRestoreSeq++
            }
        }
    }

    // Restore TV D-pad focus back to digit '1' whenever advancing create -> confirm or retrying after error.
    LaunchedEffect(isTv, tvConfirmStep, focusRestoreSeq, busy) {
        if (isTv && !busy && (tvConfirmStep || focusRestoreSeq > 0)) {
            withFrameNanos { }
            initialFocus.requestFocusSafely()
        }
    }

    val activeTvValue = if (createMode && tvConfirmStep) confirm else pin
    val canSubmit = if (isTv && createMode && !tvConfirmStep) {
        !busy && pin.length >= 4
    } else if (createMode) {
        !busy && pin.length >= 4 && confirm.length >= 4
    } else {
        !busy && pin.length >= 4
    }

    AdaptiveDialogScaffold(
        title = stringResource(if (createMode) Res.string.parental_create_pin_title else Res.string.parental_enter_pin_title),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 440.dp,
        dismissEnabled = !busy,
        closeFocusRequester = closeFocus,
        initialFocusRequester = initialFocus,
        headerAction = {
            DialbirdActionPill(
                label = stringResource(Res.string.common_close),
                focusRequester = closeFocus,
                enabled = !busy,
                modifier = Modifier
                    .onPreviewKeyEvent(::handlePinKey)
                    .focusProperties {
                        start = FocusRequester.Cancel
                        end = FocusRequester.Cancel
                        up = FocusRequester.Cancel
                    },
                onClick = { if (!busy) onDismiss() },
            )
        },
        footer = {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .onPreviewKeyEvent(::handlePinKey),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), enabled = !busy, onClick = onDismiss)
                if (showBiometricUnlock) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.parental_use_biometrics),
                        enabled = !busy,
                        accentTint = DialbirdLiveGreen,
                    ) {
                        if (busy) return@DialbirdActionPill
                        busy = true
                        error = null
                        val launched = runCatching {
                            platformUi.launchBiometricPrompt(
                                title = biometricTitle,
                                subtitle = biometricSubtitle,
                                onSuccess = {
                                    busy = false
                                    store.unlockParentalWithBiometric()
                                    if (store.uiState.value.parent.unlocked) {
                                        onDismiss()
                                    } else {
                                        error = biometricUnavailableMsg
                                    }
                                },
                                onKeyInvalidated = {
                                    busy = false
                                    store.handleBiometricKeyInvalidated()
                                },
                                onFailure = { msg ->
                                    busy = false
                                    error = msg?.takeIf { it.isNotBlank() } ?: biometricUnavailableMsg
                                },
                                onCancelled = {
                                    // H57: Always clear busy when user cancels biometric prompt so dialog stays interactive.
                                    busy = false
                                },
                            )
                        }
                        if (launched.isFailure) {
                            busy = false
                            error = biometricFailedOpenMsg
                        }
                    }
                }
                DialbirdActionPill(
                    label = stringResource(
                        when {
                            isTv && createMode && !tvConfirmStep -> Res.string.common_continue
                            createMode -> Res.string.parental_save_pin
                            else -> Res.string.parental_unlock
                        },
                    ),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = canSubmit,
                    focusRequester = submitFocus,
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
                .onPreviewKeyEvent(::handlePinKey),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(if (createMode) Res.string.parental_create_pin_body else Res.string.parental_enter_pin_body),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
            if (parentalStoreIntegrityFailed && error == null) {
                Text(integrityFailedMessage, color = DialbirdRose, fontSize = 13.sp)
            }
            if (isTv) {
                // UI-P1-15: Shared TV-safe masked keypad + repeat-filtered 0-9 remote keys.
                if (createMode) {
                    DialbirdPinStepIndicator(isSecondStep = tvConfirmStep)
                }
                Text(
                    text = stringResource(
                        if (createMode && tvConfirmStep) Res.string.parental_confirm_pin_label else Res.string.parental_pin_label,
                    ),
                    color = DialbirdAccentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                DialbirdPinDotsDisplay(
                    length = activeTvValue.length,
                    isError = error != null,
                    dotColor = DialbirdAccentText,
                    outlinedEmpty = true,
                )
                Text(stringResource(Res.string.parental_tv_pin_hint), color = DialbirdTextSubtle, fontSize = 12.sp)
                DialbirdTvPinKeypad(
                    valueLength = activeTvValue.length,
                    maxDigits = 8,
                    enabled = !busy,
                    initialFocus = initialFocus,
                    fullFocusRequester = submitFocus,
                    clearFirst = true,
                    maxRowWidth = 340.dp,
                    rowSpacing = 6.dp,
                    onDigit = ::appendTvDigit,
                    onBackspace = ::backspaceTvDigit,
                    onClear = ::clearTvDigits,
                )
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
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.NumberPassword,
                            autoCorrectEnabled = false,
                        ),
                        visualTransformation = PasswordVisualTransformation(),
                        forceLtr = true,
                    )
                }
                pinField(stringResource(Res.string.parental_pin_label), pin, isFirst = true) { pin = it }
                if (createMode) {
                    pinField(stringResource(Res.string.parental_confirm_pin_label), confirm, isFirst = false) { confirm = it }
                }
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
    val biometricReady by produceState(initialValue = false, platformUi, state.isHostForeground) {
        value = withContext(Dispatchers.IO) {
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

private data class ParentalCatalogSnapshot(
    val visibleChannels: List<ChannelEntity> = emptyList(),
    val siblingIdsByCanonicalKey: Map<String, Set<String>> = emptyMap(),
    val allRawGroups: List<String> = emptyList(),
)

private fun buildParentalCatalogSnapshot(
    allEnabledChannels: List<ChannelEntity>,
    channelPrefs: Map<String, ChannelPrefEntity>,
): ParentalCatalogSnapshot {
    val visible = ArrayList<ChannelEntity>(allEnabledChannels.size)
    val siblings = HashMap<String, HashSet<String>>()
    val rawGroupSet = HashSet<String>()
    for (ch in allEnabledChannels) {
        if (ch.visibility == "visible") {
            visible.add(ch)
            if (ch.bucket.isNotBlank()) rawGroupSet.add(ch.bucket)
        }
        if (ch.canonicalKey.isNotEmpty()) {
            siblings.getOrPut(ch.canonicalKey) { HashSet() }.add(ch.channelId)
        }
    }
    for (pref in channelPrefs.values) {
        val custom = pref.customGroup?.trim()
        if (!custom.isNullOrEmpty()) rawGroupSet.add(custom)
    }
    return ParentalCatalogSnapshot(
        visibleChannels = visible,
        siblingIdsByCanonicalKey = siblings,
        allRawGroups = rawGroupSet.sorted(),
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
    val catalogSnapshot by produceState(
        initialValue = ParentalCatalogSnapshot(),
        key1 = state.allEnabledChannels,
        key2 = state.channelPrefs,
    ) {
        value = withContext(Dispatchers.Default) {
            buildParentalCatalogSnapshot(state.allEnabledChannels, state.channelPrefs)
        }
    }
    val visibleChannels = catalogSnapshot.visibleChannels
    val siblingIdsByCanonicalKey = catalogSnapshot.siblingIdsByCanonicalKey
    val allRawGroups = catalogSnapshot.allRawGroups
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
        delay(120L)
        value = withContext(Dispatchers.Default) {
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
        val ratingChoice = ParentalGate.normalizeMaxRatingChoice(rules.maxRating)
        // Single vertical LazyColumn scroll container so compact/landscape/IME viewports never crush the list to 0dp.
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "parent_intro", contentType = "parent_header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    // UI-P1-15: Biometric toggle lives solely on the main Parental Controls Settings card.
                    Row(modifier = Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DialbirdActionPill(
                            stringResource(Res.string.browse_groups),
                            selected = groupMode,
                            selectable = true,
                            role = Role.Tab,
                        ) {
                            groupMode = true
                            search = ""
                        }
                        DialbirdActionPill(
                            stringResource(Res.string.nav_channels_short),
                            selected = !groupMode,
                            selectable = true,
                            role = Role.Tab,
                        ) {
                            groupMode = false
                            search = ""
                        }
                    }
                    ClubhouseTextField(
                        value = search,
                        onValueChange = { search = it },
                        singleLine = true,
                        label = { Text(stringResource(Res.string.parental_filter_list)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (groupMode) {
                items(groups, key = { it.first }, contentType = { "parent_group" }) { (group, grpLabel) ->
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
                }
            } else {
                items(channels, key = { it.channelId }, contentType = { "parent_ch" }) { ch ->
                    val key = ch.canonicalKey.takeIf { it.isNotEmpty() }?.let { "feed:$it" } ?: ch.channelId
                    val siblingIds = ch.canonicalKey.takeIf { it.isNotEmpty() }?.let { siblingIdsByCanonicalKey[it] }
                    val locked = key in rules.channels || ch.channelId in rules.channels ||
                        (siblingIds != null && siblingIds.any { it in rules.channels })
                    DialbirdActionPill(
                        stringResource(if (locked) Res.string.parental_locked_item else Res.string.parental_allowed_item, ch.title),
                        selected = locked,
                        selectable = true,
                        accentTint = if (locked) DialbirdRose else null,
                        role = Role.Checkbox,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val nextChannels = if (locked) {
                            val keysToRemove = buildSet {
                                add(key)
                                add(ch.channelId)
                                if (siblingIds != null) addAll(siblingIds)
                            }
                            rules.channels - keysToRemove
                        } else {
                            rules.channels + setOf(key, ch.channelId)
                        }
                        store.changeParentRules(rules.copy(channels = nextChannels))
                    }
                }
            }
        }
    }
}
