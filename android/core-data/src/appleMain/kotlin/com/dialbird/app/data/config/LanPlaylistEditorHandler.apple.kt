package com.dialbird.app.data.config

import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.platformElapsedRealtimeMs
import kotlinx.coroutines.CancellationException

internal actual fun defaultEditorProbeRunner(): EditorProbeRunner = AppleEditorProbeRunner(IptvHttpClient())

private class AppleEditorProbeRunner(
    private val httpClient: IptvHttpClient,
) : EditorProbeRunner {
    override suspend fun probeTarget(target: EditorProbeTarget, timeoutMs: Long): EditorProbeResult {
        val started = platformElapsedRealtimeMs()
        suspend fun executeAttempt(method: String, rangeHeader: String?): Pair<Int, Boolean> {
            val headers = LinkedHashMap<String, String>()
            for ((k, v) in target.headers) {
                if (k.isNotBlank() &&
                    !k.equals("Host", ignoreCase = true) &&
                    !(rangeHeader != null && k.equals("Range", ignoreCase = true))
                ) {
                    headers[k] = v
                }
            }
            if (rangeHeader != null) headers["Range"] = rangeHeader
            val code = httpClient.probeStatusAsync(
                HttpRequestSpec(
                    url = target.url,
                    method = method,
                    headers = headers,
                    zonePolicy = IptvHttpClient.OriginZonePolicy(allowPrivateLan = target.allowPrivateLan),
                    connectTimeoutMs = timeoutMs,
                    readTimeoutMs = timeoutMs,
                    callTimeoutMs = timeoutMs,
                    maxResponseBytes = 0L,
                ),
            )
            return code to (code in 200..299 || code == 206)
        }
        return try {
            val skipHead = HeadUnsupportedCache.shared.isHeadUnsupported("", target.url)
            var (code, ok) = if (skipHead) {
                executeAttempt("GET", "bytes=0-0")
            } else {
                executeAttempt("HEAD", null)
            }
            if (!skipHead && !ok && (code == 405 || code == 501 || code == 400)) {
                HeadUnsupportedCache.shared.recordHeadUnsupported("", target.url)
                val retry = executeAttempt("GET", "bytes=0-0")
                code = retry.first
                ok = retry.second
            }
            val latency = (platformElapsedRealtimeMs() - started).coerceAtLeast(1L)
            EditorProbeResult(
                channelId = target.channelId,
                ok = ok,
                statusCode = code,
                latencyMs = latency,
                error = if (ok) "" else "HTTP_$code",
            )
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            val latency = (platformElapsedRealtimeMs() - started).coerceAtLeast(1L)
            EditorProbeResult(
                channelId = target.channelId,
                ok = false,
                latencyMs = latency,
                error = (err::class.simpleName ?: "IOException").take(32),
            )
        }
    }

    override fun cancelAll() {
        // Active probe coroutines are cancelled directly by LanPlaylistEditorHandler.cancelAllProbes.
    }
}
