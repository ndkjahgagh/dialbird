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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent

import androidx.compose.ui.text.input.ImeAction
import com.dialbird.app.data.mapping.CountryPreset
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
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
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.avatarColors
import com.dialbird.app.ui.theme.parseHexColor
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.vm.ProfileController
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.pluralStringResource
import kotlinx.coroutines.delay
import androidx.compose.runtime.withFrameNanos

internal val PROFILE_AVATAR_COLORS: List<String> = listOf(
    "#38BDF8",
    "#F59E0B",
    "#10B981",
    "#F43F5E",
    "#A78BFA",
    "#EC4899",
)

@Composable
private fun profileAvatarColorLabel(hex: String): String = when (hex.uppercase(java.util.Locale.ROOT)) {
    "#38BDF8" -> stringResource(Res.string.profile_color_sky)
    "#F59E0B" -> stringResource(Res.string.profile_color_amber)
    "#10B981" -> stringResource(Res.string.profile_color_emerald)
    "#F43F5E" -> stringResource(Res.string.profile_color_rose)
    "#A78BFA" -> stringResource(Res.string.profile_color_violet)
    "#EC4899" -> stringResource(Res.string.profile_color_pink)
    else -> hex
}

@Composable
fun ProfileAvatarBadge(
    name: String,
    avatarColorHex: String,
    size: Dp = 40.dp,
    modifier: Modifier = Modifier,
) {
    val bgColor = remember(avatarColorHex) { parseHexColor(avatarColorHex, Color(0xFF38BDF8)) }
    val palette = LocalDialbirdColors.current
    val colors = remember(palette, bgColor) { avatarColors(palette, bgColor) }
    val initial = remember(name) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            "D"
        } else {
            val firstGrapheme = takeGraphemes(trimmed, 1)
            val cp = firstGrapheme.codePointAt(0)
            if (firstGrapheme.length == Character.charCount(cp) && Character.isLetter(cp)) {
                firstGrapheme.uppercase(java.util.Locale.ROOT)
            } else {
                firstGrapheme
            }
        }
    }
    val density = LocalDensity.current
    val scaledFontSize = with(density) { (size * 0.42f).toSp() }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(colors.fill)
            .border(1.5.dp, bgColor, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            color = colors.ink,
            fontSize = scaledFontSize,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/** Checks whether switching from [current] to [target] requires a PIN prompt. */
internal fun requiresPinForProfileSwitch(
    state: MainUiState,
    target: UserProfileEntity,
): Boolean = ProfileController.profileSwitchPinSteps(state, target).requiresAnyPin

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
    onSwitchProfile: suspend (profileId: String, kidsExitPin: String?, targetPin: String?) -> Boolean,
    onCreateProfile: (suspend (
        name: String,
        avatarColor: String,
        isKidsProfile: Boolean,
        allowedGroupsJson: String?,
        countryFilterJson: String?,
        pin: String?,
    ) -> Unit)? = null,
    onDismiss: () -> Unit,
    /** D-19 step 1 check without switching; see [ProfileSwitchPinFlow]. */
    onVerifyKidsExitPin: (suspend (pin: String) -> Boolean)? = null,
    /** Inline lockout countdown source for the PIN prompts. */
    pinLockoutSeconds: (suspend (ProfileController.PinGate) -> Int?)? = null,
) {
    val profiles = state.profiles
    // D-17: a PIN-protected profile restored at launch must be picked again; the picker cannot be dismissed.
    val selectionRequired = state.isProfileSelectionRequired
    val currentDismiss = rememberUpdatedState(onDismiss)
    LaunchedEffect(profiles.size, selectionRequired) {
        if (profiles.size <= 1 && !selectionRequired) {
            currentDismiss.value()
        }
    }
    if (profiles.size <= 1 && !selectionRequired) return

    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    var pendingPinTarget by remember { mutableStateOf<UserProfileEntity?>(null) }
    var showCreateEditor by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var switchError by remember { mutableStateOf<String?>(null) }
    val switchFailedMsg = stringResource(Res.string.common_error_prefix, stringResource(Res.string.recordings_status_failed))

    AdaptiveDialogScaffold(
        secure = true,
        title = stringResource(Res.string.profiles_picker_title),
        onDismissRequest = { if (!busy && !selectionRequired) onDismiss() },
        maxWidth = 560.dp,
        dismissEnabled = !busy && !selectionRequired,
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
                if (!selectionRequired) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_dismiss),
                        enabled = !busy,
                        onClick = onDismiss,
                    )
                }
            }
        },
    ) {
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
                                    onSwitchProfile(profile.id, null, null)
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
                                val localizedGroups = groups.map { DialbirdStringMappers.localizedBucketLabel(it) }
                                Text(
                                    text = localizedGroups.joinToString(" · "),
                                    color = DialbirdTextMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (profile.isKidsProfile || profile.pinHash.isNotBlank() || isActive) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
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
            }
        }
    }

    pendingPinTarget?.let { target ->
        ProfileSwitchPinFlow(
            state = state,
            target = target,
            onSwitchProfile = onSwitchProfile,
            onSuccess = {
                pendingPinTarget = null
                onDismiss()
            },
            onDismiss = { pendingPinTarget = null },
            onVerifyKidsExitPin = onVerifyKidsExitPin,
            pinLockoutSeconds = pinLockoutSeconds,
        )
    }

    if (showCreateEditor && onCreateProfile != null) {
        ProfileEditorDialog(
            existing = null,
            availableGroups = state.buckets + state.availableCustomGroups,
            onSave = { name, color, isKids, groupsJson, countryJson, pin, _, _, _, _ ->
                onCreateProfile(name, color, isKids, groupsJson, countryJson, pin)
                showCreateEditor = false
            },
            onDismiss = { showCreateEditor = false },
        )
    }
}

/**
 * D-19: PIN prompts for switching to [target]. Leaving Kids Mode for a PIN-protected profile other than
 * Default asks for the parent/admin PIN first, then for the target profile's own PIN; each PIN is checked
 * only against its own gate. Step 1 is checked on its own through [onVerifyKidsExitPin] (no switch), so a
 * failed step 2 stays on the target-PIN step with its inline error; Back on step 2 returns to step 1. Without
 * [onVerifyKidsExitPin] a failed switch restarts at step 1 and carries the error over.
 */
@Composable
fun ProfileSwitchPinFlow(
    state: MainUiState,
    target: UserProfileEntity,
    onSwitchProfile: suspend (profileId: String, kidsExitPin: String?, targetPin: String?) -> Boolean,
    onSuccess: () -> Unit,
    onDismiss: () -> Unit,
    onVerifyKidsExitPin: (suspend (pin: String) -> Boolean)? = null,
    pinLockoutSeconds: (suspend (ProfileController.PinGate) -> Int?)? = null,
) {
    val steps = remember(state.activeProfile, state.profiles, state.parent.enabled, target) {
        ProfileController.profileSwitchPinSteps(state, target)
    }
    var capturedKidsExitPin by remember(target.id) { mutableStateOf<String?>(null) }
    var carriedError by remember(target.id) { mutableStateOf<String?>(null) }
    var switched by remember(target.id) { mutableStateOf(false) }
    val askingKidsExitPin = steps.kidsExitPin && capturedKidsExitPin == null
    val incorrectPinText = stringResource(Res.string.parental_incorrect_pin)
    val gate = if (askingKidsExitPin || !steps.targetPin) {
        ProfileController.PinGate.KIDS_EXIT
    } else {
        ProfileController.PinGate.TARGET_PROFILE
    }
    ProfilePinPromptDialog(
        title = stringResource(
            if (askingKidsExitPin) Res.string.profiles_kids_exit_pin_title else Res.string.profiles_pin_prompt_title,
        ),
        subtitle = if (askingKidsExitPin) {
            stringResource(Res.string.profiles_kids_exit_pin_body)
        } else {
            stringResource(Res.string.profiles_pin_prompt_body, target.name)
        },
        onSubmitPin = { pin ->
            if (askingKidsExitPin && steps.targetPin) {
                val verified = onVerifyKidsExitPin?.invoke(pin) ?: true
                if (verified) {
                    carriedError = null
                    capturedKidsExitPin = pin
                }
                verified
            } else {
                val kidsExitPin = if (steps.kidsExitPin) capturedKidsExitPin ?: pin else null
                val targetPin = if (steps.targetPin) pin else null
                val ok = onSwitchProfile(target.id, kidsExitPin, targetPin)
                if (ok) {
                    switched = true
                } else if (capturedKidsExitPin != null && onVerifyKidsExitPin == null) {
                    // Step 1 was never checked on its own, so either PIN may be wrong: restart at step 1.
                    carriedError = incorrectPinText
                    capturedKidsExitPin = null
                }
                ok
            }
        },
        onSuccess = { if (switched) onSuccess() },
        onDismiss = onDismiss,
        stepKey = askingKidsExitPin,
        initialError = carriedError,
        onBack = if (steps.kidsExitPin && !askingKidsExitPin) {
            {
                carriedError = null
                capturedKidsExitPin = null
            }
        } else {
            null
        },
        lockoutSeconds = pinLockoutSeconds?.let { provider -> { provider(gate) } },
    )
}

/**
 * PIN entry dialog (text field, or an on-screen keypad on TV). [stepKey] identifies the current step of a
 * multi-step flow: a new key clears the entry, shows [initialError] and moves focus to the PIN entry (TV
 * keypad or text field) without recreating the dialog window. [onBack], when set, handles Back/Escape (for
 * example to return to a previous step) while Cancel still dismisses. [lockoutSeconds] reports how long the
 * gate is locked out; the countdown is shown inline and submitting is disabled until it ends.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfilePinPromptDialog(
    title: String,
    subtitle: String,
    onSubmitPin: suspend (String) -> Boolean,
    onSuccess: () -> Unit,
    maxDigits: Int = 8,
    onDismiss: () -> Unit,
    stepKey: Any? = null,
    initialError: String? = null,
    onBack: (() -> Unit)? = null,
    lockoutSeconds: (suspend () -> Int?)? = null,
    autoSubmitOnComplete: Boolean = false,
) {
    val isTv = LocalIsTvDevice.current
    var pin by remember(stepKey) { mutableStateOf("") }
    var error by remember(stepKey) { mutableStateOf(initialError) }
    var busy by remember { mutableStateOf(false) }
    var lockoutCheck by remember { mutableStateOf(0) }
    var lockoutRemaining by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val initialFocus = remember { FocusRequester() }
    val submitFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    val incorrectPinText = stringResource(Res.string.parental_incorrect_pin)
    val lockedOut = (lockoutRemaining ?: 0) > 0

    fun focusPinEntry() {
        initialFocus.requestFocusSafely()
    }

    // Move focus to the PIN entry of a new step (the first composition is handled by the dialog scaffold).
    var focusedStepKey by remember { mutableStateOf(stepKey) }
    LaunchedEffect(stepKey) {
        if (stepKey != focusedStepKey) {
            focusedStepKey = stepKey
            withFrameNanos { }
            focusPinEntry()
        }
    }

    LaunchedEffect(lockoutCheck, stepKey) {
        val provider = lockoutSeconds
        if (provider == null) {
            lockoutRemaining = null
            return@LaunchedEffect
        }
        var remaining = provider()
        while (remaining != null && remaining > 0) {
            lockoutRemaining = remaining
            delay(1_000L)
            remaining -= 1
            if (remaining <= 0) remaining = provider()
        }
        lockoutRemaining = null
    }

    fun submitNow() {
        val candidate = pin
        if (busy || lockedOut || candidate.length !in 4..maxDigits) return
        busy = true
        error = null
        scope.launch {
            val ok = try {
                onSubmitPin(candidate)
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
                lockoutCheck++
            }
        }
    }

    // Trigger the request from an input event, never from recomposition or a restored value.
    fun editPin(next: String) {
        if (busy || lockedOut || next == pin || next.length > maxDigits) return
        pin = next
        error = null
        if (autoSubmitOnComplete && next.length == maxDigits) submitNow()
    }

    fun handlePinKey(ev: KeyEvent): Boolean = handleDialbirdPinKeyEvent(
        ev = ev,
        isTv = isTv,
        enabled = !busy && !lockedOut,
        blockNonTvDigitRepeats = autoSubmitOnComplete,
        onDigit = { digit -> editPin(pin + digit) },
        onBackspace = { editPin(pin.dropLast(1)) },
    )

    // The keypad is disabled while the request runs or locked out. Wait for the enabled keys to be mounted.
    var wasLockedOut by remember(stepKey) { mutableStateOf(false) }
    LaunchedEffect(lockoutCheck, stepKey, lockedOut, busy) {
        val unlockedFromLockout = wasLockedOut && !lockedOut
        wasLockedOut = lockedOut
        if (isTv && lockedOut && !busy) {
            withFrameNanos { }
            cancelFocus.requestFocusSafely()
        } else if ((lockoutCheck > 0 || unlockedFromLockout) && !lockedOut && !busy && pin.isEmpty()) {
            withFrameNanos { }
            focusPinEntry()
        }
    }

    val pinKeyInterceptor: (KeyEvent) -> Boolean = { ev ->
        (isTv || autoSubmitOnComplete) && handlePinKey(ev)
    }

    AdaptiveDialogScaffold(
        secure = true,
        title = title,
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 440.dp,
        dismissEnabled = !busy,
        initialFocusRequester = initialFocus,
        headerAction = {
            DialbirdActionPill(
                label = stringResource(Res.string.common_close),
                enabled = !busy,
                modifier = Modifier
                    .onPreviewKeyEvent(pinKeyInterceptor)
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
                    .onPreviewKeyEvent(pinKeyInterceptor),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(
                    stringResource(Res.string.common_cancel), enabled = !busy,
                    focusRequester = cancelFocus, onClick = onDismiss,
                )
                if (autoSubmitOnComplete) {
                    if (busy) CircularProgressIndicator(Modifier.size(24.dp), color = DialbirdAccentText)
                } else {
                    DialbirdActionPill(
                        label = stringResource(Res.string.parental_unlock),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !busy && !lockedOut && pin.length >= 4,
                        focusRequester = submitFocus,
                        onClick = ::submitNow,
                    )
                }
            }
        },
    ) {
        // Inside the dialog's own back host (Android dialog window / desktop dialog registry), so it runs before
        // the dialog's dismiss-on-back.
        if (onBack != null) {
            PlatformBackHandler(enabled = !busy) { onBack() }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .onPreviewKeyEvent(pinKeyInterceptor),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(subtitle, color = DialbirdTextMuted, fontSize = 13.sp)
            if (isTv) {
                DialbirdPinDotsDisplay(
                    length = pin.length,
                    isError = error != null,
                    dotColor = DialbirdGold,
                )
                DialbirdTvPinKeypad(
                    valueLength = pin.length,
                    maxDigits = maxDigits,
                    enabled = !busy && !lockedOut,
                    initialFocus = initialFocus,
                    fullFocusRequester = if (autoSubmitOnComplete) null else submitFocus,
                    onDigit = { digit -> editPin(pin + digit) },
                    onBackspace = { editPin(pin.dropLast(1)) },
                    onClear = { editPin("") },
                )
            } else {
                ClubhouseTextField(
                    forceLtr = true,
                    value = pin,
                    enabled = !busy && (!lockedOut || !autoSubmitOnComplete),
                    onValueChange = { input ->
                        input.normalizedPinOrNull(maxDigits)?.let { next ->
                            if (autoSubmitOnComplete) editPin(next) else {
                                pin = next
                                error = null
                            }
                        }
                    },
                    label = { Text(stringResource(Res.string.parental_pin_label)) },
                    singleLine = true,
                    isError = error != null,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    onDone = ::submitNow,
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
            lockoutRemaining?.takeIf { it > 0 }?.let { secs ->
                Text(
                    text = pluralStringResource(Res.plurals.parental_try_again_seconds, secs, secs),
                    color = DialbirdRose,
                    fontSize = 13.sp,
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
        authPin: String?,
    ) -> Unit,
    onDismiss: () -> Unit,
    /** D-18: PIN needed to save a PIN change/clear, Kids Mode off or a wider Kids allow-list for [existing]. */
    authRequirement: (
        changesPin: Boolean,
        turnsOffKids: Boolean,
        widensKidsScope: Boolean,
    ) -> ProfileController.ProfileManageAuth =
        { _, _, _ -> ProfileController.ProfileManageAuth.NONE },
) {
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    var nameDraft by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var avatarColor by remember(existing?.id) { mutableStateOf(existing?.avatarColor ?: PROFILE_AVATAR_COLORS.first()) }
    var isKidsProfile by remember(existing?.id) { mutableStateOf(existing?.isKidsProfile ?: false) }
    var pinDraft by remember(existing?.id) { mutableStateOf("") }
    var clearPin by remember(existing?.id) { mutableStateOf(false) }
    var authPinDraft by remember(existing?.id) { mutableStateOf("") }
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
    val turnsOffKids = existing != null && existing.isKidsProfile && !isKidsProfile
    // AND-6: clearing or growing a Kids profile's allowed groups / country filter is admin-gated like Kids-off.
    val encodedSelectedGroups = remember(selectedGroups) {
        if (selectedGroups.isEmpty()) null else Json.encodeToString(selectedGroups.sorted())
    }
    val encodedSelectedCountries = remember(initialCountryFilter, selectedCountries) {
        ProfileController.encodeCountryFilter(initialCountryFilter.copy(allowedCountries = selectedCountries))
    }
    val widensKidsScope = remember(existing, encodedSelectedGroups, encodedSelectedCountries, selectedGroups.isEmpty(), selectedCountries.isEmpty()) {
        existing != null && ProfileController.widensKidsScope(
            existing = existing,
            allowedGroupsJson = encodedSelectedGroups,
            countryFilterJson = encodedSelectedCountries,
            clearAllowedGroups = selectedGroups.isEmpty(),
            clearCountryFilter = selectedCountries.isEmpty(),
        )
    }
    val authRequired = if (existing == null) {
        ProfileController.ProfileManageAuth.NONE
    } else {
        authRequirement(pinDraft.isNotEmpty() || clearPin, turnsOffKids, widensKidsScope)
    }
    val authHint = when (authRequired) {
        ProfileController.ProfileManageAuth.NONE -> null
        ProfileController.ProfileManageAuth.TARGET_OR_ADMIN ->
            stringResource(Res.string.profiles_auth_pin_body, existing?.name.orEmpty())
        ProfileController.ProfileManageAuth.ADMIN_ONLY -> if (turnsOffKids) {
            stringResource(Res.string.profiles_auth_admin_pin_body)
        } else {
            stringResource(Res.string.profiles_auth_admin_pin_scope_body)
        }
    }
    val groupCandidates = remember(availableGroups, selectedGroups) {
        profileGroupCandidates(availableGroups, selectedGroups)
    }
    val activeLocale = rememberActiveDialbirdLocale()
    val selectedKeys = remember(selectedGroups) { selectedGroups.mapTo(hashSetOf()) { it.lowercase() } }
    var groupSearch by remember(existing?.id) { mutableStateOf("") }
    val groupResources = remember(groupCandidates) {
        groupCandidates.associateWith(DialbirdStringMappers::bucketLabelRes)
    }
    val distinctGroupResources = remember(groupResources) {
        groupResources.values.filterNotNull().distinct()
    }
    val translatedGroups = distinctGroupResources.map { stringResource(it) }
    val localizedGroups = remember(groupResources, translatedGroups) {
        val byResource = distinctGroupResources.zip(translatedGroups).toMap()
        groupResources.map { (raw, resource) -> raw to (resource?.let(byResource::get) ?: raw) }
    }
    val matchingGroups = remember(localizedGroups, groupSearch, activeLocale) {
        val q = groupSearch.trim()
        if (q.isEmpty()) localizedGroups
        else localizedGroups.filter { (raw, label) ->
            raw.contains(q, ignoreCase = true) || label.contains(q, ignoreCase = true)
        }
    }
    val countryPresets = remember(initialCountryFilter, activeLocale) {
        val presets = CountryChannelFilter.POPULAR_COUNTRIES
        val extra = initialCountryFilter.allowedCountries - presets.map { it.code }.toSet()
        presets + extra.sorted().map { CountryPreset(it, java.util.Locale("", it).getDisplayCountry(activeLocale)) }
    }

    AdaptiveDialogScaffold(
        secure = true,
        title = stringResource(if (existing == null) Res.string.profiles_create_title else Res.string.profiles_edit_title),
        onDismissRequest = { if (!busy) onDismiss() },
        maxWidth = 600.dp,
        dismissEnabled = !busy,
        initialFocusRequester = firstFocus,
        footer = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                error?.let { err ->
                    Text(
                        text = err,
                        color = DialbirdRose,
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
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
                        val cleanAuthPin = authPinDraft.trim()
                        if (authHint != null && cleanAuthPin.length !in 4..8) {
                            error = authHint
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
                                    cleanAuthPin.takeIf { authHint != null && it.isNotEmpty() },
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
            }
        },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("profile_fields") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ClubhouseTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it.take(40) },
                        label = { Text(stringResource(Res.string.profiles_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(Res.string.profiles_avatar_color_label), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PROFILE_AVATAR_COLORS.forEach { hex ->
                                val chipColor = parseHexColor(hex, DialbirdGold)
                                val colorLabel = profileAvatarColorLabel(hex)
                                DialbirdActionPill(
                                    label = colorLabel,
                                    selected = avatarColor.equals(hex, ignoreCase = true),
                                    accentTint = chipColor,
                                    selectable = true,
                                    leadingIcon = { ink ->
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(chipColor)
                                                .border(1.dp, ink, CircleShape),
                                        )
                                    },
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
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.NumberPassword,
                            autoCorrectEnabled = false,
                        ),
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
                    if (authHint != null) {
                        Text(authHint, color = DialbirdTextMuted, fontSize = 12.sp)
                        ClubhouseTextField(
                            value = authPinDraft,
                            onValueChange = { input ->
                                input.normalizedPinOrNull(8)?.let {
                                    authPinDraft = it
                                    error = null
                                }
                            },
                            label = { Text(stringResource(Res.string.profiles_auth_pin_label)) },
                            singleLine = true,
                            forceLtr = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.NumberPassword,
                                autoCorrectEnabled = false,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(Res.string.profiles_allowed_groups_label), color = DialbirdTextMuted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            DialbirdActionPill(
                                label = stringResource(Res.string.profiles_allowed_groups_all),
                                selected = selectedGroups.isEmpty(),
                                accentTint = DialbirdGold,
                                onClick = { selectedGroups = emptySet() },
                            )
                        if (groupCandidates.size > 12) {
                            ClubhouseTextField(
                                value = groupSearch, onValueChange = { groupSearch = it }, singleLine = true,
                                label = { Text(stringResource(Res.string.profiles_group_search)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
            items(matchingGroups, key = { (group, _) -> "group_$group" }) { (group, translated) ->
                val active = group.lowercase() in selectedKeys
                DialbirdActionPill(
                    label = if (translated == group) group else "$translated ($group)",
                    selected = active,
                    role = Role.Checkbox,
                    modifier = Modifier.semantics { toggleableState = ToggleableState(active) },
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
            item("profile_countries") {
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
                                role = Role.Checkbox,
                                modifier = Modifier.semantics { toggleableState = ToggleableState(active) },
                                accentTint = DialbirdAccentText,
                                onClick = {
                                    selectedCountries = if (active) selectedCountries - preset.code else selectedCountries + preset.code
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun profileGroupCandidates(available: List<String>, selected: Collection<String>): List<String> {
    // A preset is useful before import. Once the lineup exists, offer its real keys
    // and keep saved selections visible so they can be removed.
    val groups = if (available.none { it.isNotBlank() }) {
        listOf("Kids", "Movies", "Sports", "News", "Documentary", "Entertainment")
    } else available
    return (groups + selected).map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.sorted()
}
