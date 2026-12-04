package com.dialbird.app.data.config

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.platformElapsedRealtimeMs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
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

    override suspend fun probeTarget(target: EditorProbeTarget, timeoutMs: Long): EditorProbeResult =
        runInterruptible(Dispatchers.IO) {
            val started = monotonicMs()
            fun executeAttempt(method: String, rangeHeader: String?): Pair<Int, Boolean> {
                val rb = Request.Builder().url(target.url)
                if (method == "HEAD") rb.head() else rb.get()
                if (rangeHeader != null) rb.header("Range", rangeHeader)
                target.headers.forEach { (k, v) ->
                    if (k.isNotBlank() && !k.equals("Host", ignoreCase = true)) {
                        rb.header(k, v)
                    }
                }
                rb.tag(
                    IptvHttpClient.OriginZonePolicy::class.java,
                    IptvHttpClient.OriginZonePolicy(allowPrivateLan = target.allowPrivateLan),
                )
                val call = probeHttpClient.newCall(rb.build())
                activeProbeCalls.add(call)
                return try {
                    call.execute().use { resp ->
                        resp.code to (resp.isSuccessful || resp.code == 206)
                    }
                } finally {
                    activeProbeCalls.remove(call)
                }
            }
            try {
                var (code, ok) = executeAttempt("HEAD", null)
                if (!ok && (code == 405 || code == 501 || code == 400)) {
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
        val calls = activeProbeCalls.toList()
        activeProbeCalls.clear()
        calls.forEach { runCatching { it.cancel() } }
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
