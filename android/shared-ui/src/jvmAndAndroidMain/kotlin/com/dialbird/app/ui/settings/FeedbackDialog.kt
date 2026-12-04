package com.dialbird.app.ui.settings

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdCheckGlyph
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInk
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/** Diagnostics are created from enum values. Arbitrary strings and application logs never enter this buffer. */
object FeedbackEvents {
    @Volatile
    var appVersionName: String = "dev"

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

private val feedbackClient = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS)
    .followRedirects(false).retryOnConnectionFailure(false).build()
private val sensitiveHeaderLines = Regex(
    """(?:"(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token))"\s*:\s*"(?:\\.|[^"\\\r\n])*")|""" +
        """(?:'(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token))'\s*:\s*'(?:\\.|[^'\\\r\n])*')|""" +
        """(?:(?:^|\b)(?:(?:proxy-)?authorization|(?:set-)?cookie2?|x-(?:api-key|auth-token|access-token|session-token))\s*(?::|=)\s*[^\r\n]+)""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
)
// Avoid `[:` / `:]` inside character classes — Android ICU parses them as POSIX/UnicodeSet property syntax.
private val privateDetails = Regex(
    """[a-z][a-z0-9+.-]*://\S+|""" +
        """\\\\[^\s\\]+\\[^\s]+|""" +
        """\b(?:bearer|basic)\s+\S+|""" +
        """["']?(?:user(?:name)?|pass(?:word|phrase)?|pwd|token|auth(?:orization)?|api[_-]?key|secret|cookie|mac|exportheadervalue)["']?\s*(?::|=)\s*(?:"[^"\r\n]+"|'[^'\r\n]+'|\S+)|""" +
        """\b(?:[0-9a-f]{2}(?::|-)){5}[0-9a-f]{2}\b|""" +
        """\[[0-9:a-f]+\](?::\d{1,5})?(?:/\S*)?|""" +
        """\b(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}\b|""" +
        """\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?(?:/\S*)?\b|""" +
        """\blocalhost(?::\d{1,5})?(?:/\S*)?\b|""" +
        """\bwww\.[^\s]+|""" +
        """(?:[^\s/@]+@)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9-]+)+(?::\d{1,5})?(?:/\S*)?|""" +
        """\b[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+(?::\d{1,5}|/\S+)|""" +
        """\b(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.){2,}[a-z]{2,12}\b|""" +
        """\b[a-z0-9][a-z0-9-]{1,61}\.(?:com|net|org|tv|io|me|cc|xyz|co|us|uk|ca|de|fr|es|br|in|cn|ru|info|biz|pro|app|site|live|stream|club|vip|top|online|host|gg|to|eu|nl|it|ch|au|local|lan|internal|home\.arpa|home|localdomain|corp|intranet)\b""",
    RegexOption.IGNORE_CASE,
)

private val FeedbackBoxShape = RoundedCornerShape(8.dp)
private val FeedbackCardShape = RoundedCornerShape(10.dp)

class CompiledSecretMatcher(val literal: String, val boundaryRegex: Regex?)

fun compileActiveSecretMatchers(): List<CompiledSecretMatcher> {
    val secrets = com.dialbird.app.data.config.StreamUrlResolver.activeConfiguredSecrets()
    if (secrets.isEmpty()) return emptyList()
    val out = ArrayList<CompiledSecretMatcher>(secrets.size * 2)
    fun addVariant(variant: String) {
        if (variant.length < 3) return
        val regex = if (variant.length < 5) {
            Regex("""(?<![A-Za-z0-9])${Regex.escape(variant)}(?![A-Za-z0-9])""")
        } else {
            null
        }
        out.add(CompiledSecretMatcher(variant, regex))
    }
    for (rawSecret in secrets) {
        val secret = rawSecret.trim()
        if (secret.length < 3) continue
        addVariant(secret)
        val formEnc = runCatching { java.net.URLEncoder.encode(secret, "UTF-8") }.getOrDefault("")
        if (formEnc.length >= 3 && formEnc != secret) {
            addVariant(formEnc)
            val pctEnc = formEnc.replace("+", "%20")
            if (pctEnc != formEnc) {
                addVariant(pctEnc)
            }
        }
    }
    return out
}

fun redactFeedbackText(raw: String, matchers: List<CompiledSecretMatcher>): String {
    var out = sensitiveHeaderLines.replace(raw.trim(), "[redacted]")
    out = privateDetails.replace(out, "[redacted]")
    for (matcher in matchers) {
        out = matcher.boundaryRegex?.replace(out, "[redacted]")
            ?: out.replace(matcher.literal, "[redacted]")
    }
    return out
}

fun redactFeedbackText(raw: String): String =
    redactFeedbackText(raw, compileActiveSecretMatchers())

fun hasMeaningfulRedactedFeedback(clean: String): Boolean {
    val unredacted = clean.replace("[redacted]", "").filter { it.isLetterOrDigit() }
    return unredacted.length >= 5
}

/**
 * UI-P1-18: Reject messages that are empty or collapse solely to "[redacted]" tokens after PII stripping.
 */
fun hasMeaningfulFeedback(raw: String): Boolean =
    hasMeaningfulRedactedFeedback(redactFeedbackText(raw))

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FeedbackDialog(onDismiss: () -> Unit) {
    val platformUi = LocalDialbirdPlatformUi.current
    LaunchedEffect(platformUi) {
        FeedbackEvents.appVersionName = platformUi.versionName
    }
    val feedbackEndpointUrl = stringResource(Res.string.feedback_endpoint_url)
    var message by rememberSaveable { mutableStateOf("") }
    var include by rememberSaveable { mutableStateOf(false) }
    val secretMatchers = remember { compileActiveSecretMatchers() }
    val diagnostics = remember(secretMatchers) { redactFeedbackText(FeedbackEvents.preview(), secretMatchers) }
    val clean = remember(message, secretMatchers) { redactFeedbackText(message, secretMatchers) }
    val meaningful = remember(clean) { hasMeaningfulRedactedFeedback(clean) }
    var sending by remember { mutableStateOf(false) }
    var caseId by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val deliveryFailedMsg = stringResource(Res.string.feedback_delivery_failed)
    val messageFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }

    // UI-P1-18: AdaptiveDialogScaffold (border, heading, initial TV focus, single scroll container).
    AdaptiveDialogScaffold(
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
                    ) {
                        val rawSnapshot = message
                        val submitClean = redactFeedbackText(rawSnapshot, secretMatchers)
                        val submitDiagnostics = redactFeedbackText(FeedbackEvents.preview(), secretMatchers)
                        if (!sending && hasMeaningfulRedactedFeedback(submitClean)) {
                            sending = true
                            error = ""
                            scope.launch {
                                val result = withContext(Dispatchers.IO) { runCatching {
                                    val data = buildJsonObject {
                                        put("message", submitClean)
                                        if (include) put("diagnostics", submitDiagnostics)
                                    }
                                    val request = Request.Builder()
                                        .url(feedbackEndpointUrl)
                                        .post(data.toString().toRequestBody("application/json".toMediaType())).build()
                                    feedbackClient.newCall(request).execute().use { response ->
                                        check(response.code == 201)
                                        Json.parseToJsonElement(response.body!!.string())
                                            .jsonObject["reference"]!!.jsonPrimitive.content
                                    }
                                } }
                                result.onSuccess { caseId = it }.onFailure { error = deliveryFailedMsg }
                                sending = false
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
                                fontSize = 11.sp,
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
                            onValueChange = { include = it },
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = include,
                        onCheckedChange = null,
                        enabled = !sending,
                        colors = CheckboxDefaults.colors(
                            checkedColor = DialbirdGold,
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
