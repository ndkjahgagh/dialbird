package com.dialbird.app.ui.settings

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdCheckGlyph
import com.dialbird.app.ui.LocalAdultSession
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.readBoundedDocumentText
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInk
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jetbrains.compose.resources.stringResource
import java.io.IOException
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Diagnostics are created from enum values. Arbitrary strings and application logs never enter this buffer. */
object FeedbackEvents {
    @Volatile
    var appVersionName: String = DialbirdBuildConstants.VERSION_NAME

    enum class Event { APP_OPENED, PLAYER_RECOVERY, SYNC_COMPLETED, SYNC_FAILED, JELLYFIN_ARTWORK_FAILED }
    enum class ArtworkFailureReason {
        HTTP_504_OFFLINE,
        HTTP_401,
        HTTP_403,
        HTTP_404,
        HTTP_500,
        HTTP_OTHER,
        NON_IMAGE,
        HTTP2_RESET,
        STREAM_EOF,
        TLS_ERROR,
        TIMEOUT,
        DNS_ERROR,
        DECODE_FAILED,
        CROSS_ORIGIN_BLOCKED,
        LAN_ZONE_BLOCKED,
        SPECIAL_IP_BLOCKED,
        TOO_MANY_REDIRECTS,
        REDIRECT_BLOCKED,
        UNSAFE_URL_BLOCKED,
        DNS_NXDOMAIN,
        LOAD_ERROR,
    }
    private val events = ArrayDeque<String>()
    @Synchronized fun record(event: Event) {
        if (events.size == 16) events.removeFirst()
        events.addLast("${System.currentTimeMillis() / 1000} ${event.name}")
    }
    @Synchronized fun recordArtworkFailure(reason: ArtworkFailureReason) {
        if (events.size == 16) events.removeFirst()
        events.addLast("${System.currentTimeMillis() / 1000} ${Event.JELLYFIN_ARTWORK_FAILED.name}:${reason.name}")
    }
    @Synchronized fun preview(): String =
        (listOf("Dialbird $appVersionName", PlatformSystemInfo.osLabel) + events).joinToString("\n")
}

private const val MAX_FEEDBACK_RESPONSE_BYTES = 8 * 1024

private val feedbackClient: OkHttpClient by lazy {
    IptvHttpClient.createGuardedClient(
        defaultAllowPrivateLan = false,
        blockHttpsToHttpDowngrade = true,
    ).newBuilder()
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()
}

private val FeedbackBoxShape = RoundedCornerShape(8.dp)
private val FeedbackCardShape = RoundedCornerShape(10.dp)

class CompiledSecretMatcher(val literal: String, val boundaryRegex: Regex?)

fun compileActiveSecretMatchers(): List<CompiledSecretMatcher> =
    compileActiveSecretMatchers(emptyList())

fun compileActiveSecretMatchers(extraSecrets: Collection<String>): List<CompiledSecretMatcher> {
    val active = StreamUrlResolver.activeConfiguredSecrets()
    val combined = if (extraSecrets.isEmpty()) {
        active
    } else {
        ArrayList<String>(active.size + extraSecrets.size).apply {
            addAll(active)
            addAll(extraSecrets)
        }
    }
    if (combined.isEmpty()) return emptyList()
    val variants = LinkedHashMap<String, String>(combined.size * 2)
    fun recordVariant(variant: String) {
        if (variant.length < 3) return
        val key = variant.lowercase(Locale.ROOT)
        variants.putIfAbsent(key, variant)
    }
    for (rawSecret in combined) {
        val secret = rawSecret.trim()
        if (secret.length < 3) continue
        recordVariant(secret)
        val formEnc = runCatching { URLEncoder.encode(secret, "UTF-8") }.getOrDefault("")
        if (formEnc.length >= 3 && !formEnc.equals(secret, ignoreCase = true)) {
            recordVariant(formEnc)
            val pctEnc = formEnc.replace("+", "%20")
            if (!pctEnc.equals(formEnc, ignoreCase = true)) {
                recordVariant(pctEnc)
            }
        }
    }
    if (variants.isEmpty()) return emptyList()
    // Match longer encoded variants before shorter raw substrings so partial remnants never survive.
    return variants.values
        .sortedByDescending { it.length }
        .map { variant ->
            val regex = if (variant.length < 5) {
                Regex(
                    """(?<![A-Za-z0-9])${Regex.escape(variant)}(?![A-Za-z0-9])""",
                    RegexOption.IGNORE_CASE,
                )
            } else {
                null
            }
            CompiledSecretMatcher(variant, regex)
        }
}

fun redactFeedbackText(raw: String, matchers: List<CompiledSecretMatcher>): String {
    var out = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(raw.trim())
    for (matcher in matchers) {
        out = matcher.boundaryRegex?.replace(out, "[redacted]")
            ?: out.replace(matcher.literal, "[redacted]", ignoreCase = true)
    }
    return out
}

fun redactFeedbackText(raw: String): String =
    redactFeedbackText(raw, compileActiveSecretMatchers())

/**
 * UI-P1-18: Reject messages that are empty or collapse solely to "[redacted]" tokens after PII stripping.
 */
fun hasMeaningfulRedactedFeedback(clean: String): Boolean {
    val unredacted = clean.replace("[redacted]", "").filter { it.isLetterOrDigit() }
    return unredacted.length >= 5
}

internal data class FeedbackSubmissionSnapshot(
    val message: String,
    val diagnostics: String?,
)

/**
 * Builds the exact immutable submission snapshot on the Main thread from the message and the
 * already-previewed diagnostics text, re-applying fresh secret matchers without pulling unpreviewed events.
 */
internal fun prepareFeedbackSubmissionSnapshot(
    rawMessage: String,
    includeDiagnostics: Boolean,
    previewedDiagnostics: String,
    matchers: List<CompiledSecretMatcher>,
): FeedbackSubmissionSnapshot = FeedbackSubmissionSnapshot(
    message = redactFeedbackText(rawMessage, matchers),
    diagnostics = if (includeDiagnostics) redactFeedbackText(previewedDiagnostics, matchers) else null,
)

internal suspend fun submitFeedbackPayload(
    endpointUrl: String,
    snapshot: FeedbackSubmissionSnapshot,
    client: OkHttpClient = feedbackClient,
): String = withContext(Dispatchers.IO) {
    val data = buildJsonObject {
        put("message", snapshot.message)
        snapshot.diagnostics?.let { put("diagnostics", it) }
    }
    val request = Request.Builder()
        .url(endpointUrl)
        .post(data.toString().toRequestBody("application/json".toMediaType()))
        .build()
    val call = client.newCall(request)
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val reference = response.use { res ->
                        check(res.code == 201) { "Unexpected feedback HTTP status ${res.code}" }
                        val bodyText = res.body?.byteStream()?.readBoundedDocumentText(MAX_FEEDBACK_RESPONSE_BYTES)
                            ?: error("Feedback response empty or exceeded $MAX_FEEDBACK_RESPONSE_BYTES bytes")
                        Json.parseToJsonElement(bodyText)
                            .jsonObject["reference"]?.jsonPrimitive?.content
                            ?.takeIf { it.isNotBlank() }
                            ?: error("Missing feedback reference")
                    }
                    if (cont.isActive) cont.resume(reference)
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            }
        })
    }
}

// Read the live session at the dialog boundary so a profile change also closes an open form.
@Composable
internal fun canContactSupport(state: MainUiState): Boolean =
    PlatformSystemInfo.sdkInt <= 0 || (
        LocalAdultSession.current && !state.activeProfile.isKidsProfile &&
            !state.isProfileSelectionRequired && !state.isProfilePickerVisible
        )

@Composable
fun FeedbackDialog(state: MainUiState, onDismiss: () -> Unit) {
    if (!canContactSupport(state)) {
        AdaptiveDialogScaffold(
            title = stringResource(Res.string.common_send_feedback),
            onDismissRequest = onDismiss,
            maxWidth = 540.dp,
            autoFocusCloseOnTv = true,
        ) {
            Text(
                text = stringResource(Res.string.family_support_parent_help),
                modifier = Modifier.verticalScroll(rememberScrollState()),
                color = DialbirdTextMuted,
                fontSize = 15.sp,
                lineHeight = 23.sp,
            )
        }
        return
    }
    key(if (PlatformSystemInfo.sdkInt > 0) state.activeProfile.id else null) {
        FeedbackDialogContent(
            onDismiss = onDismiss,
            onSubmit = { endpointUrl, snapshot -> submitFeedbackPayload(endpointUrl, snapshot) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FeedbackDialogContent(
    onDismiss: () -> Unit,
    onSubmit: suspend (endpointUrl: String, snapshot: FeedbackSubmissionSnapshot) -> String,
) {
    val platformUi = LocalDialbirdPlatformUi.current
    LaunchedEffect(platformUi) {
        FeedbackEvents.appVersionName = platformUi.versionName
    }
    val feedbackEndpointUrl = stringResource(Res.string.feedback_endpoint_url)
    var message by remember { mutableStateOf("") }
    var include by remember { mutableStateOf(false) }
    var secretMatchers by remember { mutableStateOf(compileActiveSecretMatchers()) }
    var diagnostics by remember {
        mutableStateOf(redactFeedbackText(FeedbackEvents.preview(), secretMatchers))
    }
    val clean = remember(message, secretMatchers) { redactFeedbackText(message, secretMatchers) }
    val meaningful = remember(clean) { hasMeaningfulRedactedFeedback(clean) }
    var sending by remember { mutableStateOf(false) }
    var caseId by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val deliveryFailedMsg = stringResource(Res.string.feedback_delivery_failed)
    val isTv = LocalIsTvDevice.current
    val messageFocus = remember { FocusRequester() }
    val sendFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    var wasSending by remember { mutableStateOf(false) }

    LaunchedEffect(sending, caseId, isTv) {
        if (isTv && caseId.isNotEmpty()) {
            withFrameNanos { }
            closeFocus.requestFocusSafely()
        } else if (isTv && wasSending && !sending) {
            withFrameNanos { }
            if (!sendFocus.requestFocusSafely()) messageFocus.requestFocusSafely()
        }
        wasSending = sending
    }

    // UI-P1-18: AdaptiveDialogScaffold (border, heading, initial TV focus, single scroll container).
    AdaptiveDialogScaffold(
        secure = true,
        title = stringResource(if (caseId.isEmpty()) Res.string.common_send_feedback else Res.string.feedback_received_title),
        onDismissRequest = { if (!sending) onDismiss() },
        maxWidth = 540.dp,
        dismissEnabled = !sending,
        closeFocusRequester = closeFocus,
        initialFocusRequester = if (caseId.isEmpty()) messageFocus else closeFocus,
        footer = if (caseId.isEmpty()) {
            {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DialbirdActionPill(stringResource(Res.string.common_cancel), enabled = !sending, onClick = onDismiss)
                    DialbirdActionPill(
                        label = stringResource(if (sending) Res.string.feedback_sending else Res.string.feedback_send),
                        selected = true,
                        accentTint = DialbirdGold,
                        enabled = !sending && meaningful,
                        focusRequester = sendFocus,
                    ) {
                        if (sending) return@DialbirdActionPill
                        val freshMatchers = compileActiveSecretMatchers()
                        secretMatchers = freshMatchers
                        val snapshot = prepareFeedbackSubmissionSnapshot(
                            rawMessage = message,
                            includeDiagnostics = include,
                            previewedDiagnostics = diagnostics,
                            matchers = freshMatchers,
                        )
                        if (snapshot.diagnostics != null) {
                            diagnostics = snapshot.diagnostics
                        }
                        if (hasMeaningfulRedactedFeedback(snapshot.message)) {
                            sending = true
                            error = ""
                            scope.launch {
                                try {
                                    val result = runSuspendCatching {
                                        onSubmit(feedbackEndpointUrl, snapshot)
                                    }
                                    result.onSuccess { caseId = it }.onFailure { error = deliveryFailedMsg }
                                } finally {
                                    sending = false
                                }
                            }
                        }
                    }
                }
            }
        } else null,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (caseId.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(FeedbackCardShape)
                        .background(DialbirdLiveGreen.copy(alpha = 0.12f))
                        .border(1.dp, DialbirdLiveGreen.copy(alpha = 0.55f), FeedbackCardShape)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialbirdCheckGlyph(tint = DialbirdLiveGreen, size = 18.dp)
                    Text(
                        text = stringResource(Res.string.feedback_case_reference, caseId),
                        color = DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        style = TabularTextStyle,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                ClubhouseTextField(
                    value = message,
                    onValueChange = { message = it.take(2000) },
                    label = { Text(stringResource(Res.string.feedback_what_happened)) },
                    supportingText = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(if (meaningful) Res.string.feedback_privacy_hint else Res.string.feedback_min_length_hint),
                                color = DialbirdTextSubtle,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "${message.length} / 2000",
                                color = if (message.length >= 1900) DialbirdRose else DialbirdTextSubtle,
                                fontSize = if (LocalIsTvDevice.current) 13.sp else 11.sp,
                                style = TabularTextStyle,
                            )
                        }
                    },
                    singleLine = false,
                    enabled = !sending,
                    modifier = Modifier.fillMaxWidth().focusRequester(messageFocus),
                    minLines = 3,
                    maxLines = 6,
                )
                if (clean != message.trim()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FeedbackBoxShape)
                            .background(DialbirdObsidian)
                            .border(1.dp, DialbirdCardDivider, FeedbackBoxShape)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = stringResource(Res.string.feedback_message_preview, clean),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
                var diagFocused by remember { mutableStateOf(false) }
                val diagInteractionSource = remember { MutableInteractionSource() }
                val diagIndication = LocalIndication.current
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(FeedbackBoxShape)
                        .background(if (diagFocused) DialbirdCardSurfaceFocused else DialbirdDrawerBlack)
                        .border(
                            width = if (diagFocused) 2.dp else 1.dp,
                            color = if (diagFocused) ClubhouseFocus else DialbirdCardDivider,
                            shape = FeedbackBoxShape,
                        )
                        .onFocusChanged { diagFocused = it.isFocused }
                        .toggleable(
                            value = include,
                            interactionSource = diagInteractionSource,
                            indication = diagIndication,
                            enabled = !sending,
                            role = Role.Checkbox,
                            onValueChange = { next ->
                                if (next) {
                                    val fresh = compileActiveSecretMatchers()
                                    secretMatchers = fresh
                                    diagnostics = redactFeedbackText(FeedbackEvents.preview(), fresh)
                                }
                                include = next
                            },
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = include,
                        onCheckedChange = null,
                        enabled = !sending,
                        colors = CheckboxDefaults.colors(
                            checkedColor = DialbirdAccentText,
                            checkmarkColor = DialbirdInk,
                            uncheckedColor = DialbirdTextMuted,
                        ),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(Res.string.feedback_include_diagnostics), color = DialbirdWhite, fontSize = 14.sp)
                }
                if (include) {
                    // Single outer scroll container (no nested verticalScroll!).
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(FeedbackBoxShape)
                            .background(DialbirdObsidian)
                            .border(1.dp, DialbirdCardDivider, FeedbackBoxShape)
                            .padding(10.dp),
                    ) {
                        Text(
                            text = diagnostics,
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                if (error.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(FeedbackBoxShape)
                            .background(DialbirdRose.copy(alpha = 0.12f))
                            .border(1.dp, DialbirdRose.copy(alpha = 0.55f), FeedbackBoxShape)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Text(error, color = DialbirdRose, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}
