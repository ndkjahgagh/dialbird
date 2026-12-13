package com.dialbird.app.plex

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okio.use

/** The only information passed from the notification feed is an invalidation signal. */
internal class PlexActivityEvents(private val clientId: String) {
    private val data = StringBuilder()
    private var discarded = false

    fun accept(line: String): Boolean {
        if (line.isEmpty()) {
            val changed = !discarded && data.isNotEmpty() && hasRemoteStop(data.toString())
            data.clear()
            discarded = false
            return changed
        }
        if (discarded || !line.startsWith("data:")) return false
        if (data.length + line.length > MAX_FRAME) {
            discarded = true
            return false
        }
        data.appendLine(line.substring(5).trimStart())
        return false
    }

    private fun hasRemoteStop(body: String): Boolean {
        val root = try { Json.parseToJsonElement(body) as? JsonObject } catch (_: IllegalArgumentException) { null }
            ?: return false
        val container = root["NotificationContainer"] as? JsonObject ?: root
        fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
        if (container.field("type")?.let { it != "playing" } == true) return false
        val updates = container["PlaySessionStateNotification"] as? JsonArray ?: return false
        return updates.any { raw ->
            val event = raw as? JsonObject ?: return@any false
            val origin = event.field("clientIdentifier") ?: (event["Player"] as? JsonObject)?.field("machineIdentifier")
            event.field("state") == "stopped" && (origin == null || origin != clientId)
        }
    }

    companion object { const val MAX_FRAME = 64 * 1024 }
}

suspend fun PlexClient.observeRemoteStops(
    baseUrl: String,
    token: String,
    clientId: String,
    onRemoteStop: () -> Unit,
) {
    val url = baseUrl.trimEnd('/')
    val host = url.toParsedHttpUrlOrNull()?.host ?: return
    if (token.isBlank() || clientId.isBlank()) return
    val headers = PlexClient.buildPlexHeaders(
        token, clientId, extraHeaders = mapOf("Accept" to "text/event-stream"),
    )
    SyncRequests.run {
        httpClient.openStreamBufferedAsync(
            url = "$url/:/eventsource/notifications?filters=playing",
            headers = headers,
            allowPrivateLan = StreamUrlResolver.isPrivateLanHostString(host),
        ).use { response ->
            if (response.contentType?.substringBefore(';')?.trim()?.lowercase() != "text/event-stream") return@use
            val events = PlexActivityEvents(clientId)
            while (!response.source.exhausted()) {
                currentCoroutineContext().ensureActive()
                if (events.accept(response.source.readUtf8LineStrict(PlexActivityEvents.MAX_FRAME.toLong()))) onRemoteStop()
            }
        }
    }
}
