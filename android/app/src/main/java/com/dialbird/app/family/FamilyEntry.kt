package com.dialbird.app.family

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.res.Configuration
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalView
import androidx.activity.compose.BackHandler
import androidx.core.content.edit
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.dialbird.app.R
import com.dialbird.app.ui.FamilyMark
import com.dialbird.app.ui.OfflineFamilyDemo
import com.dialbird.app.ui.settings.FamilyPrivacy
import com.dialbird.app.ui.theme.LocalDialbirdColors
import java.time.Year
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class Page { START, PARENT, DEVICE_AUTH, DENIED, LIBRARY, CHOICES, SET_PIN, CONFIRM, MANAGE, DEMO, PRIVACY }

// Focusing an edit field on launch can open the IME and scroll the question off
// a compact phone's screen. TV remotes and physical keyboards still need a target.
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun needsEntryFocus(): Boolean {
    // Touch-capable devices can report an exposed keyboard even in touch mode.
    return isFamilyTelevision() || LocalConfiguration.current.touchscreen == Configuration.TOUCHSCREEN_NOTOUCH ||
        LocalInputModeManager.current.inputMode == InputMode.Keyboard
}

@Composable
internal fun FamilyEntry(
    startInLibrary: Boolean,
    onOpen: () -> Unit,
    onExit: () -> Unit,
    session: FamilySession? = null,
) {
    val palette = LocalDialbirdColors.current
    val context = LocalContext.current.applicationContext
    val prefs = remember { context.getSharedPreferences("family_access", Context.MODE_PRIVATE) }
    val lock = remember(context) {
        FamilyLock(
            prefs = prefs,
            bootCount = {
                runCatching {
                    android.provider.Settings.Global.getInt(
                        context.contentResolver,
                        android.provider.Settings.Global.BOOT_COUNT,
                        -1,
                    )
                }.getOrDefault(-1)
            },
        )
    }
    // Store only the preferred offline experience. Never retain the entered year.
    var familyOnly by remember { mutableStateOf(prefs.getBoolean("offline_library", false)) }
    var page by remember { mutableStateOf(if (startInLibrary || (familyOnly && !lock.configured)) Page.LIBRARY else Page.START) }
    val window = (LocalView.current.context as? Activity)?.window
    val protect = page != Page.PRIVACY && page != Page.DEMO
    DisposableEffect(window, protect) {
        if (protect) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (protect) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    val parentAuth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (page == Page.DEVICE_AUTH) page = if (it.resultCode == Activity.RESULT_OK) Page.START else Page.DENIED
    }
    val guard = remember { context.getSystemService(KeyguardManager::class.java) }
    var previous by remember { mutableStateOf(Page.START) }
    var restoreAction by remember { mutableStateOf<Page?>(null) }
    var confirmation by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun child() {
        session?.gateAuthorized = false
        confirmation = ""
        page = Page.LIBRARY
    }
    fun preview(destination: Page) {
        previous = page
        page = destination
    }
    fun back() {
        if (busy) return
        when (page) {
            Page.START, Page.LIBRARY -> onExit()
            Page.PARENT, Page.DEVICE_AUTH, Page.DENIED -> child()
            Page.DEMO, Page.PRIVACY -> {
                if (previous == Page.START) restoreAction = page
                page = previous
            }
            Page.SET_PIN, Page.CONFIRM -> {
                confirmation = ""
                page = Page.CHOICES
            }
            Page.MANAGE, Page.CHOICES -> child()
        }
    }
    BackHandler { back() }
    when (page) {
        Page.LIBRARY -> FamilyLibrary(
            onPlayDemo = { preview(Page.DEMO) },
            onAdultAction = {
                when {
                    lock.configured || !familyOnly -> page = Page.START
                    else -> {
                        try {
                            if (guard?.isDeviceSecure == true) {
                                @Suppress("DEPRECATION")
                                val request = guard.createConfirmDeviceCredentialIntent("Dialbird", null)
                                if (request == null) {
                                    page = Page.DENIED
                                } else {
                                    page = Page.DEVICE_AUTH
                                    parentAuth.launch(request)
                                }
                            } else {
                                page = Page.PARENT
                            }
                        } catch (_: android.content.ActivityNotFoundException) {
                            page = Page.DENIED
                        } catch (_: SecurityException) {
                            page = Page.DENIED
                        }
                    }
                }
            },
            onPrivacy = { preview(Page.PRIVACY) },
        )
        Page.DEVICE_AUTH -> Unit // The system credential activity owns input until the result arrives.
        // Devices without a credential require an adult task before returning to age entry.
        Page.PARENT -> ParentCheck(
            onVerified = { page = Page.START },
            onRejected = { page = Page.DENIED },
            onCancel = { child() },
        )
        Page.DENIED -> FamilyVerificationFailed { child() }
        Page.MANAGE -> ManageFamilyLibrary(
            canManage = { session?.canManage(android.os.SystemClock.elapsedRealtime()) != false },
            onDone = { child() },
        )
        Page.DEMO -> OfflineFamilyDemo(onExit = { back() })
        Page.PRIVACY -> FamilyPrivacy(onDismiss = { back() })
        else -> key(page) {
            val thisPage = page
            val usePin = remember { lock.configured || page == Page.SET_PIN || page == Page.CONFIRM }
            var entry by remember { mutableStateOf("") }
            var error by remember { mutableIntStateOf(0) }
            val keyboard = LocalSoftwareKeyboardController.current
            fun submit() {
                if (busy || thisPage != page) return
                val digits = entry
                keyboard?.hide()
                if (!usePin) {
                    when (classifyBirthYear(digits, Year.now().value)) {
                        AgeResult.INVALID -> error = R.string.fam_invalid
                        AgeResult.LOCAL -> {
                            familyOnly = true
                            prefs.edit { putBoolean("offline_library", true) }
                            child()
                        }
                        AgeResult.ADULT -> {
                            session?.gateAuthorized = true
                            page = Page.CHOICES
                        }
                    }
                    return
                }
                if (digits.length !in 4..8) {
                    error = R.string.fam_retry
                    return
                }
                entry = ""
                if (page == Page.SET_PIN) {
                    confirmation = digits
                    page = Page.CONFIRM
                    return
                }
                if (page == Page.CONFIRM && digits != confirmation) {
                    error = R.string.fam_mismatch
                    return
                }
                busy = true
                session?.checkingPin = true
                scope.launch {
                    try {
                        when (lock.check(digits, enrolling = thisPage == Page.CONFIRM)) {
                            PinResult.GRANTED -> {
                                session?.gateAuthorized = true
                                confirmation = ""
                                page = if (thisPage == Page.CONFIRM) Page.MANAGE else Page.CHOICES
                            }
                            PinResult.RETRY -> error = R.string.fam_retry
                            PinResult.LOCKED -> error = R.string.fam_locked
                            PinResult.ERROR -> error = R.string.fam_error
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        error = R.string.fam_error
                    } finally {
                        session?.checkingPin = false
                        busy = false
                    }
                }
            }
            val focus = remember { FocusRequester() }
            val demoFocus = remember { FocusRequester() }
            val privacyFocus = remember { FocusRequester() }
            val continueFocus = remember { FocusRequester() }
            val autoFocus = needsEntryFocus()
            LaunchedEffect(autoFocus, busy, error) {
                if (busy) return@LaunchedEffect
                val target = when (restoreAction) {
                    Page.DEMO -> demoFocus
                    Page.PRIVACY -> privacyFocus
                    else -> focus
                }
                restoreAction = null
                if (!autoFocus) return@LaunchedEffect
                val fallback = when {
                    target !== focus -> focus
                    thisPage != Page.CHOICES -> continueFocus
                    else -> null
                }
                target.requestFamilyFocus(fallback)
            }
            Box(
                Modifier.fillMaxSize().background(palette.canvas).safeDrawingPadding().padding(18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier.widthIn(max = 490.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FamilyMark(Modifier.size(40.dp))
                        Text("Dialbird", style = MaterialTheme.typography.headlineMedium,
                            color = palette.textPrimary, fontWeight = FontWeight.Bold)
                    }
                    if (thisPage == Page.CHOICES) {
                        FamilyAction(R.string.fam_open, Modifier.focusRequester(focus), primary = true, action = onOpen)
                        FamilyAction(R.string.fam_manage) {
                            page = if (lock.configured) Page.MANAGE else Page.SET_PIN
                        }
                        FamilyAction(R.string.fam_library) { child() }
                    } else {
                        val heading = when {
                            thisPage == Page.SET_PIN -> R.string.fam_setup
                            thisPage == Page.CONFIRM -> R.string.fam_confirm
                            usePin -> R.string.fam_unlock
                            else -> R.string.fam_year
                        }
                        Text(stringResource(heading), modifier = Modifier.semantics { heading() },
                            color = palette.textPrimary, style = MaterialTheme.typography.titleLarge)
                        Text(stringResource(if (usePin) R.string.fam_pin_help else R.string.fam_year_help),
                            color = palette.textMuted, style = MaterialTheme.typography.bodyMedium)
                        if (isFamilyTelevision()) {
                            FamilyTvInput(
                                stringResource(if (usePin) R.string.fam_pin else R.string.fam_digits),
                                entry, focus, pin = usePin, enabled = !busy,
                            ) { digits ->
                                entry = digits
                                error = 0
                                submit()
                            }
                        } else OutlinedTextField(
                            value = entry,
                            onValueChange = { raw ->
                                entry = raw.mapNotNull { it.digitToIntOrNull() }.take(if (usePin) 8 else 4).joinToString("")
                                error = 0
                            },
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            label = { Text(stringResource(if (usePin) R.string.fam_pin else R.string.fam_digits)) },
                            readOnly = busy, singleLine = true, isError = error != 0,
                            visualTransformation = if (usePin) PasswordVisualTransformation() else VisualTransformation.None,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword,
                                imeAction = ImeAction.Done, showKeyboardOnFocus = false),
                            keyboardActions = KeyboardActions(onDone = { submit() }),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = palette.textPrimary, unfocusedTextColor = palette.textPrimary,
                                focusedBorderColor = palette.accentText, focusedLabelColor = palette.accentText,
                                unfocusedLabelColor = palette.textMuted, cursorColor = palette.accentText,
                                errorTextColor = palette.textPrimary, errorLabelColor = palette.error,
                                errorBorderColor = palette.error, errorCursorColor = palette.accentText,
                            ),
                        )
                        if (error != 0) Text(
                            stringResource(error),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                            color = palette.error,
                        )
                        FamilyAction(R.string.fam_continue, Modifier.focusRequester(continueFocus), enabled = !busy, primary = true) { submit() }
                        if (thisPage == Page.START) {
                            FamilyAction(R.string.fam_library, enabled = !busy) { child() }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                FamilyAction(R.string.fam_demo, Modifier.weight(1f).focusRequester(demoFocus), enabled = !busy) { preview(Page.DEMO) }
                                FamilyAction(R.string.fam_privacy, Modifier.weight(1f).focusRequester(privacyFocus), enabled = !busy) { preview(Page.PRIVACY) }
                            }
                        } else {
                            FamilyAction(R.string.fam_cancel, enabled = !busy) { back() }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FamilyAction(
    label: Int,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    val palette = LocalDialbirdColors.current
    var focused by remember { mutableStateOf(false) }
    Button(
        onClick = action, enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).onFocusChanged { focused = it.isFocused },
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (focused) palette.textPrimary else if (primary) palette.accent else palette.pillIdle,
            contentColor = if (focused) palette.canvas else if (primary) palette.onAccent else palette.pillTextIdle,
        ),
    ) { Text(stringResource(label), fontWeight = FontWeight.SemiBold) }
}

@Composable
internal fun FamilyVerificationFailed(onReturn: () -> Unit) {
    val palette = LocalDialbirdColors.current
    val focus = remember { FocusRequester() }
    val autoFocus = needsEntryFocus()
    LaunchedEffect(autoFocus) { if (autoFocus) focus.requestFamilyFocus() }
    Box(Modifier.fillMaxSize().background(palette.canvas).safeDrawingPadding().padding(18.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                stringResource(R.string.fam_parent_failed),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                color = palette.error,
            )
            FamilyAction(R.string.fam_library, Modifier.focusRequester(focus), primary = true, action = onReturn)
        }
    }
}

@Composable
private fun ParentCheck(onVerified: () -> Unit, onRejected: () -> Unit, onCancel: () -> Unit) {
    val palette = LocalDialbirdColors.current
    // A fallback for TVs without a device credential. This is a parent handoff,
    // separate from the family PIN used once a library has been set up.
    val a = remember { kotlin.random.Random.nextInt(31, 98) }
    val b = remember { kotlin.random.Random.nextInt(11, 30) }
    var digits by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun submit() {
        keyboard?.hide()
        if (digits.toIntOrNull() == a * b) onVerified() else onRejected()
    }
    val autoFocus = needsEntryFocus()
    val cancelFocus = remember { FocusRequester() }
    LaunchedEffect(autoFocus) {
        if (autoFocus) focus.requestFamilyFocus(cancelFocus)
    }
    val question = "$a × $b = ?"
    Box(Modifier.fillMaxSize().background(palette.canvas).safeDrawingPadding().padding(18.dp), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.family_lib_parent), style = MaterialTheme.typography.headlineMedium, color = palette.textPrimary)
            Text(question, color = palette.accentText, style = MaterialTheme.typography.headlineSmall)
            if (isFamilyTelevision()) {
                FamilyTvInput(question, digits, focus) { answer ->
                    digits = answer
                    submit()
                }
            } else OutlinedTextField(
                value = digits, onValueChange = { raw ->
                    digits = raw.mapNotNull { it.digitToIntOrNull() }.take(4).joinToString("")
                },
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = question },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done, showKeyboardOnFocus = false),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = palette.textPrimary,
                    unfocusedTextColor = palette.textPrimary, focusedBorderColor = palette.accentText, cursorColor = palette.accentText),
            )
            FamilyAction(R.string.fam_continue, primary = true) { submit() }
            FamilyAction(R.string.fam_cancel, Modifier.focusRequester(cancelFocus), action = onCancel)
        }
    }
}
