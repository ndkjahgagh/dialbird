package com.dialbird.app.ui

import androidx.compose.runtime.rememberUpdatedState
import com.dialbird.app.data.mapping.CountryFilterConfig
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.ui.settings.SettingToggleRow
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.parseHexColor
import com.dialbird.app.vm.ProfileController
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.compose.resources.stringResource

internal val PROFILE_AVATAR_COLORS: List<String> = listOf(
    "#38BDF8",
    "#F59E0B",
    "#10B981",
    "#F43F5E",
    "#A78BFA",
    "#EC4899",
)

private val TV_PROFILE_PIN_ROWS = listOf(
    listOf('1', '2', '3', '4', '5'),
    listOf('6', '7', '8', '9', '0'),
)

private val PinBoxShape = RoundedCornerShape(10.dp)

@Composable
fun ProfileAvatarBadge(
    name: String,
    avatarColorHex: String,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val bgColor = remember(avatarColorHex) { parseHexColor(avatarColorHex, Color(0xFF38BDF8)) }
    val initial = remember(name) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            "D"
        } else {
            val cp = trimmed.codePointAt(0)
            val count = Character.charCount(cp)
            val firstGrapheme = trimmed.substring(0, count)
            if (Character.isLetter(cp)) firstGrapheme.uppercase(java.util.Locale.ROOT) else firstGrapheme
        }
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(bgColor.copy(alpha = 0.22f))
            .border(1.5.dp, bgColor, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = bgColor,
            fontSize = (size.value * 0.42f).sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/** Checks whether switching from [current] to [target] requires a PIN prompt. */
internal fun requiresPinForProfileSwitch(
    state: MainUiState,
    target: UserProfileEntity,
): Boolean {
    if (target.id == state.activeProfile.id) return false
    if (target.pinHash.isNotBlank()) return true
    val leavingKids = state.activeProfile.isKidsProfile && !target.isKidsProfile
    if (!leavingKids) return false
    val adminPinSet = state.profiles.any {
        it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile && it.pinHash.isNotBlank()
    }
    return state.parent.enabled || adminPinSet
}

/** Checks whether unlocking Kids Settings requires a PIN prompt. */
internal fun requiresPinForKidsUnlock(state: MainUiState): Boolean {
    if (!state.activeProfile.isKidsProfile) return false
    val adminPinSet = state.profiles.any {
        it.id == UserProfileEntity.DEFAULT_ID && !it.isKidsProfile && it.pinHash.isNotBlank()
    }
    return state.parent.enabled || adminPinSet
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfilePickerDialog(
    state: MainUiState,
    onSwitchProfile: suspend (profileId: String, pin: String?) -> Boolean,
    onCreateProfile: (suspend (
        name: String,
        avatarColor: String,
        isKidsProfile: Boolean,
        allowedGroupsJson: String?,
        countryFilterJson: String?,
        pin: String?,
    ) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val profiles = state.profiles
    val currentDismiss = rememberUpdatedState(onDismiss)
    LaunchedEffect(profiles.size) {
        if (profiles.size <= 1) {
            currentDismiss.value()
        }
    }
    if (profiles.size <= 1) return

    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    var pendingPinTarget by remember { mutableStateOf<UserProfileEntity?>(null) }
    var showCreateEditor by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var switchError by remember { mutableStateOf<String?>(null) }
    val switchFailedMsg = stringResource(Res.string.common_error_prefix, stringResource(Res.string.recordings_status_failed))

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.profiles_picker_title),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 560.dp,
        dismissEnabled = !busy,
        initialFocusRequester = firstFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onCreateProfile != null && !state.isMutationRestricted) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.profiles_add_profile),
                        accentTint = DialbirdGold,
                        enabled = !busy,
                    ) {
                        showCreateEditor = true
                    }
                }
                DialbirdActionPill(
                    label = stringResource(Res.string.common_dismiss),
                    enabled = !busy,
                    onClick = onDismiss,
                )
            }
        },
    ) {
        PlatformDialogWindowEffect(secure = true)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(Res.string.profiles_picker_subtitle),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
            switchError?.let { err ->
                Text(
                    text = err,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            profiles.forEachIndexed { idx, profile ->
                val isActive = profile.id == state.activeProfile.id
                DialbirdDoubleRingCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .let { if (idx == 0) it.focusRequester(firstFocus) else it },
                    onClick = {
                        if (busy) return@DialbirdDoubleRingCard
                        switchError = null
                        if (isActive) {
                            onDismiss()
                        } else if (requiresPinForProfileSwitch(state, profile)) {
                            pendingPinTarget = profile
                        } else {
                            busy = true
                            scope.launch {
                                val ok = try {
                                    onSwitchProfile(profile.id, null)
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (t: Throwable) {
                                    switchError = t.message?.takeIf { it.isNotBlank() } ?: switchFailedMsg
                                    false
                                } finally {
                                    busy = false
                                }
                                if (ok) {
                                    onDismiss()
                                } else if (switchError == null) {
                                    switchError = switchFailedMsg
                                }
                            }
                        }
                    },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ProfileAvatarBadge(
                            name = profile.name,
                            avatarColorHex = profile.avatarColor,
                            size = 42.dp,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = profile.name,
                                color = DialbirdWhite,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val groups = remember(profile.allowedGroupsJson) {
                                ProfileController.parseAllowedGroups(profile.allowedGroupsJson)
                            }
                            if (groups.isNotEmpty()) {
                                Text(
                                    text = groups.joinToString(" · "),
                                    color = DialbirdTextMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (profile.isKidsProfile) {
                            DialbirdMetadataTag(
                                text = stringResource(Res.string.profiles_kids_badge),
                                tint = DialbirdLiveGreen,
                            )
                        }
                        if (profile.pinHash.isNotBlank()) {
                            DialbirdMetadataTag(
                                text = stringResource(Res.string.parental_pin_label),
                                tint = DialbirdAccentText,
                            )
                        }
                        if (isActive) {
                            DialbirdMetadataTag(
                                text = stringResource(Res.string.profiles_active_badge),
                                tint = DialbirdGold,
                            )
                        }
                    }
                }
            }
        }
    }

    pendingPinTarget?.let { target ->
        val exitingKids = state.activeProfile.isKidsProfile && !target.isKidsProfile
        ProfilePinPromptDialog(
            title = stringResource(
                if (exitingKids) Res.string.profiles_kids_exit_pin_title else Res.string.profiles_pin_prompt_title,
            ),
            subtitle = if (exitingKids) {
                stringResource(Res.string.profiles_kids_exit_pin_body)
            } else {
                stringResource(Res.string.profiles_pin_prompt_body, target.name)
            },
            onSubmitPin = { pin -> onSwitchProfile(target.id, pin) },
            onSuccess = {
                pendingPinTarget = null
                onDismiss()
            },
            onDismiss = { pendingPinTarget = null },
        )
    }

    if (showCreateEditor && onCreateProfile != null) {
        ProfileEditorDialog(
            existing = null,
            availableGroups = state.buckets + state.availableCustomGroups,
            onSave = { name, color, isKids, groupsJson, countryJson, pin, _, _, _ ->
                onCreateProfile(name, color, isKids, groupsJson, countryJson, pin)
                showCreateEditor = false
            },
            onDismiss = { showCreateEditor = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfilePinPromptDialog(
    title: String,
    subtitle: String,
    onSubmitPin: suspend (String) -> Boolean,
    onSuccess: () -> Unit,
    maxDigits: Int = 8,
    onDismiss: () -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val initialFocus = remember { FocusRequester() }
    val incorrectPinText = stringResource(Res.string.parental_incorrect_pin)

    fun submitNow() {
        if (busy || pin.length < 4) return
        busy = true
        error = null
        scope.launch {
            val ok = try {
                onSubmitPin(pin)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                false
            } finally {
                busy = false
            }
            if (ok) {
                onSuccess()
            } else {
                error = incorrectPinText
                pin = ""
            }
        }
    }

    AdaptiveDialogScaffold(
        title = title,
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
                DialbirdActionPill(
                    label = stringResource(Res.string.parental_unlock),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !busy && pin.length >= 4,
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
                            if (!busy && pin.length < maxDigits) {
                                error = null
                                pin += digit
                            }
                            true
                        }
                        ev.isDeleteKey() -> {
                            if (!busy && pin.isNotEmpty()) {
                                error = null
                                pin = pin.dropLast(1)
                            }
                            true
                        }
                        else -> false
                    }
                },
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(subtitle, color = DialbirdTextMuted, fontSize = 13.sp)
            if (isTv) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PinBoxShape)
                        .background(DialbirdObsidian)
                        .border(1.dp, if (error != null) DialbirdRose else DialbirdBorderSubtle, PinBoxShape)
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val slotCount = maxOf(4, pin.length)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        for (i in 0 until slotCount) {
                            val filled = i < pin.length
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(if (filled) DialbirdGold else DialbirdCardDivider),
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TV_PROFILE_PIN_ROWS.forEachIndexed { rowIdx, rowDigits ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowDigits.forEachIndexed { colIdx, digit ->
                                DialbirdActionPill(
                                    label = digit.toString(),
                                    enabled = !busy && pin.length < maxDigits,
                                    focusRequester = if (rowIdx == 0 && colIdx == 0) initialFocus else null,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    error = null
                                    if (pin.length < maxDigits) pin += digit
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DialbirdActionPill(
                            label = "⌫",
                            contentDescription = stringResource(Res.string.common_delete),
                            enabled = !busy && pin.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            error = null
                            if (pin.isNotEmpty()) pin = pin.dropLast(1)
                        }
                        DialbirdActionPill(
                            label = stringResource(Res.string.common_clear),
                            enabled = !busy && pin.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            error = null
                            pin = ""
                        }
                    }
                }
            } else {
                ClubhouseTextField(
                    forceLtr = true,
                    value = pin,
                    onValueChange = { input ->
                        input.normalizedPinOrNull(maxDigits)?.let {
                            pin = it
                            error = null
                        }
                    },
                    label = { Text(stringResource(Res.string.parental_pin_label)) },
                    singleLine = true,
                    isError = error != null,
                    errorMessage = error,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth().focusRequester(initialFocus),
                )
            }
            error?.let { err ->
                Text(
                    text = err,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfileEditorDialog(
    existing: UserProfileEntity?,
    availableGroups: List<String>,
    onSave: suspend (
        name: String,
        avatarColor: String,
        isKidsProfile: Boolean,
        allowedGroupsJson: String?,
        countryFilterJson: String?,
        pin: String?,
        clearPin: Boolean,
        clearAllowedGroups: Boolean,
        clearCountryFilter: Boolean,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    var nameDraft by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var avatarColor by remember(existing?.id) { mutableStateOf(existing?.avatarColor ?: PROFILE_AVATAR_COLORS.first()) }
    var isKidsProfile by remember(existing?.id) { mutableStateOf(existing?.isKidsProfile ?: false) }
    var pinDraft by remember(existing?.id) { mutableStateOf("") }
    var clearPin by remember(existing?.id) { mutableStateOf(false) }
    val initialGroups = remember(existing?.id, existing?.allowedGroupsJson) {
        ProfileController.parseAllowedGroups(existing?.allowedGroupsJson)
    }
    var selectedGroups by remember(existing?.id) { mutableStateOf(initialGroups) }
    val initialCountryFilter = remember(existing?.id, existing?.countryFilterJson) {
        ProfileController.parseCountryFilter(existing?.countryFilterJson) ?: CountryFilterConfig(includeUntagged = false)
    }
    var selectedCountries by remember(existing?.id, initialCountryFilter) { mutableStateOf(initialCountryFilter.allowedCountries) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val pinInvalidMsg = stringResource(Res.string.profiles_pin_invalid)
    val genericSaveErrMsg = stringResource(Res.string.recordings_status_failed)
    val groupCandidates = remember(availableGroups, selectedGroups) {
        (availableGroups + listOf("Kids", "Movies", "Sports", "News", "Documentary", "Entertainment") + selectedGroups)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .sorted()
    }
    val countryPresets = remember { CountryChannelFilter.POPULAR_COUNTRIES.take(12) }

    AdaptiveDialogScaffold(
        title = stringResource(if (existing == null) Res.string.profiles_create_title else Res.string.profiles_edit_title),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 600.dp,
        dismissEnabled = !busy,
        initialFocusRequester = firstFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), enabled = !busy, onClick = onDismiss)
                DialbirdActionPill(
                    label = stringResource(Res.string.common_save),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !busy && nameDraft.trim().isNotEmpty(),
                    onClick = {
                        val cleanPin = pinDraft.trim()
                        if (cleanPin.isNotEmpty() && cleanPin.length !in 4..8) {
                            error = pinInvalidMsg
                            return@DialbirdActionPill
                        }
                        busy = true
                        error = null
                        val groupsJson = if (selectedGroups.isEmpty()) null else Json.encodeToString(selectedGroups.sorted())
                        val countriesJson = ProfileController.encodeCountryFilter(initialCountryFilter.copy(allowedCountries = selectedCountries))
                        scope.launch {
                            try {
                                onSave(
                                    nameDraft.trim(),
                                    avatarColor,
                                    isKidsProfile,
                                    groupsJson,
                                    countriesJson,
                                    cleanPin.takeIf { it.isNotEmpty() },
                                    clearPin && cleanPin.isEmpty(),
                                    selectedGroups.isEmpty(),
                                    selectedCountries.isEmpty(),
                                )
                            } catch (c: CancellationException) {
                                throw c
                            } catch (t: Throwable) {
                                error = t.message?.takeIf { it.isNotBlank() } ?: genericSaveErrMsg
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
        },
    ) {
        PlatformDialogWindowEffect(secure = true)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ClubhouseTextField(
                value = nameDraft,
                onValueChange = { nameDraft = it.take(40) },
                label = { Text(stringResource(Res.string.profiles_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(Res.string.profiles_avatar_color_label), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PROFILE_AVATAR_COLORS.forEach { hex ->
                        val chipColor = parseHexColor(hex, DialbirdGold)
                        DialbirdActionPill(
                            label = hex,
                            selected = avatarColor.equals(hex, ignoreCase = true),
                            accentTint = chipColor,
                            selectable = true,
                            onClick = { avatarColor = hex },
                        )
                    }
                }
            }

            if (existing?.id != UserProfileEntity.DEFAULT_ID) {
                SettingToggleRow(
                    title = stringResource(Res.string.profiles_kids_mode_title),
                    subtitle = stringResource(Res.string.profiles_kids_mode_subtitle),
                    checked = isKidsProfile,
                    onCheckedChange = { isKidsProfile = it },
                )
            }

            ClubhouseTextField(
                value = pinDraft,
                onValueChange = { input ->
                    input.normalizedPinOrNull(8)?.let {
                        pinDraft = it
                        clearPin = false
                        error = null
                    }
                },
                label = { Text(stringResource(Res.string.profiles_pin_optional_label)) },
                singleLine = true,
                forceLtr = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth(),
            )
            if (existing != null && existing.pinHash.isNotBlank() && pinDraft.isEmpty()) {
                DialbirdActionPill(
                    label = stringResource(Res.string.profiles_pin_clear),
                    selected = clearPin,
                    accentTint = DialbirdRose,
                    onClick = { clearPin = !clearPin },
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(Res.string.profiles_allowed_groups_label), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.profiles_allowed_groups_all),
                        selected = selectedGroups.isEmpty(),
                        accentTint = DialbirdGold,
                        onClick = { selectedGroups = emptySet() },
                    )
                    groupCandidates.forEach { group ->
                        val active = selectedGroups.any { it.equals(group, ignoreCase = true) }
                        DialbirdActionPill(
                            label = DialbirdStringMappers.localizedBucketLabel(group),
                            selected = active,
                            accentTint = DialbirdLiveGreen,
                            onClick = {
                                selectedGroups = if (active) {
                                    selectedGroups.filterNot { it.equals(group, ignoreCase = true) }.toSet()
                                } else {
                                    selectedGroups + group
                                }
                            },
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(Res.string.profiles_country_preset_label), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.profiles_country_preset_all),
                        selected = selectedCountries.isEmpty(),
                        accentTint = DialbirdGold,
                        onClick = { selectedCountries = emptySet() },
                    )
                    countryPresets.forEach { preset ->
                        val active = preset.code in selectedCountries
                        DialbirdActionPill(
                            label = "${preset.code} · ${preset.label}",
                            selected = active,
                            accentTint = DialbirdAccentText,
                            onClick = {
                                selectedCountries = if (active) selectedCountries - preset.code else selectedCountries + preset.code
                            },
                        )
                    }
                }
            }

            error?.let { err ->
                Text(err, color = DialbirdRose, fontSize = 13.sp)
            }
        }
    }
}
