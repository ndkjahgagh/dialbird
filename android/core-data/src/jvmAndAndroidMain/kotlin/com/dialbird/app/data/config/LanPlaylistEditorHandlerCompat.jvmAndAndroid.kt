package com.dialbird.app.data.config

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.platformElapsedRealtimeMs
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal actual fun defaultEditorProbeRunner(): EditorProbeRunner =
    OkHttpEditorProbeRunner(IptvHttpClient.sharedBaseClient)

private class OkHttpEditorProbeRunner(
    baseHttpClient: OkHttpClient,
) : EditorProbeRunner {
    private val probeHttpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(LanPlaylistEditorHandler.PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(LanPlaylistEditorHandler.PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(LanPlaylistEditorHandler.PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val activeProbeCalls = ConcurrentHashMap.newKeySet<Call>()

    private fun monotonicMs(): Long = try {
        platformElapsedRealtimeMs()
    } catch (_: RuntimeException) {
        System.nanoTime() / 1_000_000L
    }

    override suspend fun probeTarget(target: EditorProbeTarget, timeoutMs: Long): EditorProbeResult {
        val started = monotonicMs()
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(500L)
        val perCallClient = if (effectiveTimeoutMs == LanPlaylistEditorHandler.PROBE_TIMEOUT_MS) {
            probeHttpClient
        } else {
            probeHttpClient.newBuilder()
                .connectTimeout(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
        }
        suspend fun executeAttempt(method: String, rangeHeader: String?): Pair<Int, Boolean> {
            val rb = Request.Builder().url(target.url)
            if (method == "HEAD") rb.head() else rb.get()
            val sanitizedHeaders = IptvHttpSecurity.sanitizeRequestHeaders(
                userAgent = target.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value.orEmpty(),
                headers = target.headers,
            )
            sanitizedHeaders.forEach { (k, v) ->
                if (!k.equals("Host", ignoreCase = true) &&
                    !(rangeHeader != null && k.equals("Range", ignoreCase = true))
                ) {
                    rb.header(k, v)
                }
            }
            if (rangeHeader != null) rb.header("Range", rangeHeader)
            rb.tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(allowPrivateLan = target.allowPrivateLan),
            )
            val call = perCallClient.newCall(rb.build())
            activeProbeCalls.add(call)
            return try {
                IptvHttpClient.executeEnqueuedWithBodyCancellably(
                    call = call,
                    syncReqs = null,
                    registerWithSyncRequests = false,
                ) { resp ->
                    resp.code to (resp.isSuccessful || resp.code == 206)
                }
            } finally {
                activeProbeCalls.remove(call)
            }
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
            val latency = (monotonicMs() - started).coerceAtLeast(1L)
            EditorProbeResult(
                channelId = target.channelId,
                ok = ok,
                statusCode = code,
                latencyMs = latency,
                error = if (ok) "" else "HTTP_$code",
            )
        } catch (err: Exception) {
            if (err is CancellationException) throw err
            val latency = (monotonicMs() - started).coerceAtLeast(1L)
            EditorProbeResult(
                channelId = target.channelId,
                ok = false,
                latencyMs = latency,
                error = err.javaClass.simpleName.take(32),
            )
        }
    }

    override fun cancelAll() {
        // Weakly-consistent direct iteration avoids Kotlin Collection.toList()'s size==1 race.
        for (call in activeProbeCalls) {
            activeProbeCalls.remove(call)
            runCatching { call.cancel() }
        }
    }
}

fun LanPlaylistEditorHandler(
    isParentalRestricted: () -> Boolean,
    loadCatalogSnapshot: suspend () -> EditorCatalogPayload,
    applyChannelEdits: suspend (List<EditorChannelPatch>) -> EditorApplyResult,
    applyGroupEdits: suspend (List<EditorGroupPatch>) -> EditorApplyResult,
    addExtraEpg: suspend (name: String, url: String) -> String,
    toggleExtraEpg: suspend (id: String) -> Unit,
    removeExtraEpg: suspend (id: String) -> Unit,
    triggerEpgSync: suspend () -> String,
    resolveProbeTargets: suspend (List<String>) -> Map<String, EditorProbeTarget>,
    baseHttpClient: OkHttpClient,
): LanPlaylistEditorHandler = LanPlaylistEditorHandler(
    isParentalRestricted = isParentalRestricted,
    loadCatalogSnapshot = loadCatalogSnapshot,
    applyChannelEdits = applyChannelEdits,
    applyGroupEdits = applyGroupEdits,
    addExtraEpg = addExtraEpg,
    toggleExtraEpg = toggleExtraEpg,
    removeExtraEpg = removeExtraEpg,
    triggerEpgSync = triggerEpgSync,
    resolveProbeTargets = resolveProbeTargets,
    probeRunner = OkHttpEditorProbeRunner(baseHttpClient),
)
