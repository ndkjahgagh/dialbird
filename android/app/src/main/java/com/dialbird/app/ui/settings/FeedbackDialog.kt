package com.dialbird.app.ui.settings

import android.os.Build
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dialbird.app.BuildConfig
import com.dialbird.app.R
import com.dialbird.app.ui.AdaptiveDialog
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import com.dialbird.app.ui.theme.PlexActionPill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/** Diagnostics are created from enum values. Arbitrary strings and application logs never enter this buffer. */
object FeedbackEvents {
    enum class Event { APP_OPENED, PLAYER_RECOVERY, SYNC_COMPLETED, SYNC_FAILED }
    private val events = ArrayDeque<String>()
    @Synchronized fun record(event: Event) {
        if (events.size == 16) events.removeFirst()
        events.addLast("${System.currentTimeMillis() / 1000} ${event.name}")
    }
    @Synchronized fun preview(): String =
        (listOf("Dialbird ${BuildConfig.VERSION_NAME}", "Android API ${Build.VERSION.SDK_INT}") + events).joinToString("\n")
}

private val feedbackClient = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS)
    .followRedirects(false).retryOnConnectionFailure(false).build()
private val privateDetails = Regex(
    """[a-z][a-z0-9+.-]*://\S+|""" +
        """(?:user(?:name)?|pass(?:word)?|token|authorization|cookie|mac)\s*[:=]\s*\S+|""" +
        """\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b|""" +
        """\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{1,5})?(?:/\S*)?\b|""" +
        """\blocalhost(?::\d{1,5})?(?:/\S*)?\b|""" +
        """\bwww\.[^\s]+|""" +
        """(?:[^\s/@]+@)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9-]+)+(?::\d{1,5})?(?:/\S*)?|""" +
        """\b[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+(?::\d{1,5}|/\S+)|""" +
        """\b(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.){2,}[a-z]{2,12}\b|""" +
        """\b[a-z0-9][a-z0-9-]{1,61}\.(?:com|net|org|tv|io|me|cc|xyz|co|us|uk|ca|de|fr|es|br|in|cn|ru|info|biz|pro|app|site|live|stream|club|vip|top|online|host|gg|to|eu|nl|it|ch|au)\b""",
    RegexOption.IGNORE_CASE,
)

internal fun redactFeedbackText(raw: String): String =
    privateDetails.replace(raw.trim(), "[redacted]")

@Composable
fun FeedbackDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val feedbackEndpointUrl = remember(context) { context.getString(R.string.feedback_endpoint_url) }
    var message by rememberSaveable { mutableStateOf("") }
    var include by rememberSaveable { mutableStateOf(false) }
    val diagnostics = remember { redactFeedbackText(FeedbackEvents.preview()) }
    val clean = remember(message) { redactFeedbackText(message) }
    var sending by remember { mutableStateOf(false) }
    var caseId by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val deliveryFailedMsg = stringResource(R.string.feedback_delivery_failed)
    AdaptiveDialog(onDismissRequest = { if (!sending) onDismiss() }, maxWidth = 520.dp) {
        CompositionLocalProvider(LocalVideoOverlaySurface provides false) {
            Surface(shape = MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(if (caseId.isEmpty()) R.string.common_send_feedback else R.string.feedback_received_title), style = MaterialTheme.typography.headlineSmall)
                    Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (caseId.isNotEmpty()) {
                            Text(stringResource(R.string.feedback_case_reference, caseId))
                        } else {
                            ClubhouseTextField(
                                value = message,
                                onValueChange = { message = it.take(2000) },
                                label = { Text(stringResource(R.string.feedback_what_happened)) },
                                supportingText = { Text(stringResource(R.string.feedback_privacy_hint)) },
                                singleLine = false,
                                enabled = !sending,
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 2,
                                maxLines = 6,
                            )
                            if (clean != message.trim()) Text(stringResource(R.string.feedback_message_preview, clean))
                            var diagFocused by remember { mutableStateOf(false) }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(2.dp, if (diagFocused) ClubhouseFocus else Color.Transparent, RoundedCornerShape(8.dp))
                                    .onFocusChanged { diagFocused = it.isFocused }
                                    .toggleable(value = include, enabled = !sending, role = Role.Checkbox, onValueChange = { include = it })
                                    .padding(horizontal = 4.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            ) {
                                Checkbox(include, null, enabled = !sending)
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.feedback_include_diagnostics))
                            }
                            if (include) {
                                Column(Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                                    Text(diagnostics, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (caseId.isEmpty()) {
                            PlexActionPill(stringResource(if (sending) R.string.feedback_sending else R.string.feedback_send), selected = true, enabled = !sending && clean.isNotBlank()) {
                                if (!sending) {
                                    sending = true
                                    error = ""
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) { runCatching {
                                            val data = JSONObject().put("message", clean)
                                            if (include) data.put("diagnostics", diagnostics)
                                            val request = Request.Builder()
                                                .url(feedbackEndpointUrl)
                                                .post(data.toString().toRequestBody("application/json".toMediaType())).build()
                                            feedbackClient.newCall(request).execute().use { response ->
                                                check(response.code == 201)
                                                JSONObject(response.body!!.string()).getString("reference")
                                            }
                                        } }
                                        result.onSuccess { caseId = it }.onFailure { error = deliveryFailedMsg }
                                        sending = false
                                    }
                                }
                            }
                        }
                        PlexActionPill(stringResource(R.string.common_close), enabled = !sending, onClick = onDismiss)
                    }
                }
            }
        }
    }
}
