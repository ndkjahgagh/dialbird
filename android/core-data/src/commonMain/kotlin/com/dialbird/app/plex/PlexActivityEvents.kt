package com.dialbird.app.plex

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.jsonContentOrNull
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.SyncRequests
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import okio.BufferedSource
import okio.IOException
import okio.use

internal sealed class BoundedSseLine {
    data object Eof : BoundedSseLine()
    data class Text(val line: String) : BoundedSseLine()
    data object Oversized : BoundedSseLine()
}

/**
 * Reads a single SSE line up to [maxLineBytes] without throwing [okio.EOFException].
 * Any line longer than [maxLineBytes] is drained cleanly in bounded chunks up to the next newline
 * (or EOF) and reported as [BoundedSseLine.Oversized].
 */
internal fun readBoundedSseLine(
    source: BufferedSource,
    maxLineBytes: Int = PlexActivityEvents.MAX_FRAME,
    checkActive: () -> Unit = {},
): BoundedSseLine {
    checkActive()
    if (source.exhausted()) return BoundedSseLine.Eof
    val limit = maxLineBytes.toLong().coerceAtLeast(1L)
    val newlineIndex = source.indexOf('\n'.code.toByte(), 0L, limit + 1L)
    if (newlineIndex >= 0L) {
        val line = if (newlineIndex > 0L && source.buffer[newlineIndex - 1L] == '\r'.code.toByte()) {
            val text = source.readUtf8(newlineIndex - 1L)
            source.skip(2L)
            text
        } else {
            val text = source.readUtf8(newlineIndex)
            source.skip(1L)
            text
        }
        return BoundedSseLine.Text(line)
    }
    if (!source.request(limit + 1L)) {
        val rem = source.buffer.size
        if (rem == 0L) return BoundedSseLine.Eof
        val raw = source.readUtf8(rem)
        return BoundedSseLine.Text(if (raw.endsWith('\r')) raw.dropLast(1) else raw)
    }
    val drainChunk = 8_192L
    while (true) {
        checkActive()
        val nl = source.indexOf('\n'.code.toByte(), 0L, drainChunk)
        if (nl >= 0L) {
            source.skip(nl + 1L)
            break
        }
        if (!source.request(drainChunk)) {
            val rem = source.buffer.size
            if (rem > 0L) source.skip(rem)
            break
        }
        source.skip(drainChunk)
    }
    return BoundedSseLine.Oversized
}

/** The only information passed from the notification feed is an invalidation signal. */
internal class PlexActivityEvents(private val clientId: String) {
    private val data = StringBuilder()
    private var discarded = false

    fun discardCurrentFrame() {
        discarded = true
        data.clear()
    }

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
        if (container.jsonContentOrNull("type")?.let { it != "playing" } == true) return false
        val updates = when (val payload = container["PlaySessionStateNotification"]) {
            is JsonObject -> listOf(payload)
            is JsonArray -> payload
            else -> return false
        }
        return updates.any { raw ->
            val event = raw as? JsonObject ?: return@any false
            val origin = event.jsonContentOrNull("clientIdentifier")
                ?: (event["Player"] as? JsonObject)?.jsonContentOrNull("machineIdentifier")
            event.jsonContentOrNull("state") == "stopped" && (origin == null || origin != clientId)
        }
    }

    companion object { const val MAX_FRAME = 64 * 1024 }
}

suspend fun PlexClient.observeRemoteStops(
    baseUrl: String,
    token: String,
    clientId: String,
    onConnected: () -> Unit = {},
    onRemoteStop: () -> Unit,
) {
    val url = baseUrl.trimEnd('/')
    val host = url.toParsedHttpUrlOrNull()?.host ?: return
    if (token.isBlank() || clientId.isBlank()) return
    val headers = PlexClient.buildPlexHeaders(
        token, clientId, extraHeaders = mapOf("Accept" to "text/event-stream"),
    )
    val allowLan = StreamUrlResolver.isPrivateLanHostString(host) ||
        LanHostAddressPolicy.isTailscaleMagicDnsHost(host)
    SyncRequests.run {
        httpClient.openRawStreamAsync(
            HttpRequestSpec(
                url = "$url/:/eventsource/notifications?filters=playing",
                headers = headers,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = allowLan,
                    rootOriginHost = host,
                ),
                readTimeoutMs = 0L,
                callTimeoutMs = 0L,
            ),
        ).use { response ->
            val ctx = currentCoroutineContext()
            val cancelHandle = ctx[Job]?.invokeOnCompletion {
                runCatching { response.close() }
            }
            try {
                if (response.code !in 200..299) return@use
                if (response.contentType?.substringBefore(';')?.trim()?.lowercase() != "text/event-stream") return@use
                onConnected()
                val events = PlexActivityEvents(clientId)
                while (true) {
                    ctx.ensureActive()
                    val next = try {
                        readBoundedSseLine(
                            source = response.source,
                            maxLineBytes = PlexActivityEvents.MAX_FRAME,
                            checkActive = { ctx.ensureActive() },
                        )
                    } catch (e: IOException) {
                        ctx.ensureActive()
                        throw e
                    }
                    when (next) {
                        BoundedSseLine.Eof -> break
                        BoundedSseLine.Oversized -> events.discardCurrentFrame()
                        is BoundedSseLine.Text -> if (events.accept(next.line)) onRemoteStop()
                    }
                }
            } finally {
                cancelHandle?.dispose()
            }
        }
    }
}
