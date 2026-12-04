package com.dialbird.app.data.config

import com.dialbird.app.data.platformElapsedRealtimeMs
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Serializable
data class EditorChannelItem(
    val channelId: String,
    val sourceId: String,
    val sourceName: String,
    val title: String,
    val rawGroup: String,
    val bucket: String,
    val tvgId: String,
    val canonicalKey: String,
    val hidden: Boolean,
    val favorite: Boolean,
    val customTitle: String = "",
    val customGroup: String = "",
    val customTvgId: String = "",
    val backupChannelId: String = "",
    val heightPx: Int = 0,
    val fpsTier: Int = 1,
    val verifiedBadge: String = "",
)

@Serializable
data class EditorGroupItem(
    val groupKey: String,
    val channelCount: Int,
    val hidden: Boolean,
    val sortOrder: Int,
)

@Serializable
data class EditorExtraEpgItem(
    val id: String,
    val name: String,
    val displayHost: String,
    val enabled: Boolean,
    val programCount: Int,
    val lastError: String = "",
)

@Serializable
data class EditorCatalogPayload(
    val ok: Boolean = true,
    val channels: List<EditorChannelItem>,
    val groups: List<EditorGroupItem>,
    val extraEpgs: List<EditorExtraEpgItem>,
)

@Serializable
data class EditorChannelPatch(
    val channelId: String,
    val hidden: Boolean? = null,
    val favorite: Boolean? = null,
    val customTitle: String? = null,
    val customGroup: String? = null,
    val customTvgId: String? = null,
    val backupChannelId: String? = null,
)

@Serializable
data class EditorChannelBatchRequest(
    val patches: List<EditorChannelPatch> = emptyList(),
)

@Serializable
data class EditorGroupPatch(
    val groupKey: String,
    val hidden: Boolean? = null,
    val sortOrder: Int? = null,
)

@Serializable
data class EditorGroupBatchRequest(
    val patches: List<EditorGroupPatch> = emptyList(),
)

@Serializable
data class EditorEpgActionRequest(
    val action: String = "",
    val id: String = "",
    val name: String = "",
    val url: String = "",
)

@Serializable
data class EditorProbeRequest(
    val channelIds: List<String> = emptyList(),
)

@Serializable
data class EditorProbeResult(
    val channelId: String,
    val ok: Boolean,
    val statusCode: Int = 0,
    val latencyMs: Long = 0L,
    val error: String = "",
)

@Serializable
data class EditorProbeResponse(
    val ok: Boolean = true,
    val results: List<EditorProbeResult>,
)

@Serializable
data class EditorApplyResult(
    val ok: Boolean = true,
    val updated: Int = 0,
    val message: String = "",
)

@Serializable
data class EditorProbeTarget(
    val channelId: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val allowPrivateLan: Boolean = false,
)

/**
 * Secret-free, parental-gated backend handler for Dialbird's LAN Playlist & EPG Web Editor.
 * All returned DTOs omit raw stream URLs, source tokens, and passwords, and probes run only against
 * server-resolved channel URLs with bounded concurrency and explicit cancellation support.
 */
class LanPlaylistEditorHandler(
    private val isParentalRestricted: () -> Boolean,
    private val loadCatalogSnapshot: suspend () -> EditorCatalogPayload,
    private val applyChannelEdits: suspend (List<EditorChannelPatch>) -> EditorApplyResult,
    private val applyGroupEdits: suspend (List<EditorGroupPatch>) -> EditorApplyResult,
    private val addExtraEpg: suspend (name: String, url: String) -> String,
    private val toggleExtraEpg: suspend (id: String) -> Unit,
    private val removeExtraEpg: suspend (id: String) -> Unit,
    private val triggerEpgSync: suspend () -> String,
    private val resolveProbeTargets: suspend (List<String>) -> Map<String, EditorProbeTarget>,
    baseHttpClient: OkHttpClient = IptvHttpClient.sharedBaseClient,
) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; encodeDefaults = true }
    private val probeHttpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val activeProbeJobs = ConcurrentHashMap.newKeySet<Job>()
    private val activeProbeCalls = ConcurrentHashMap.newKeySet<Call>()

    private fun errJson(msg: String): String =
        """{"ok":false,"error":${json.encodeToString(msg)}}"""

    suspend fun handleGetCatalog(): Pair<Int, String> {
        if (isParentalRestricted()) return 403 to errJson("Parental unlock required")
        return runCatching {
            val payload = loadCatalogSnapshot()
            200 to json.encodeToString(payload)
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            500 to errJson("Failed to load catalog")
        }
    }

    suspend fun handlePatchChannels(rawBody: String): Pair<Int, String> {
        if (isParentalRestricted()) return 403 to errJson("Parental unlock required")
        val req = runCatching { json.decodeFromString<EditorChannelBatchRequest>(rawBody) }.getOrNull()
            ?: return 400 to errJson("Malformed channel edit request")
        if (req.patches.isEmpty()) return 200 to json.encodeToString(EditorApplyResult(ok = true, updated = 0))
        if (req.patches.size > MAX_PATCH_BATCH) return 400 to errJson("Batch size limit exceeded")
        return runCatching {
            val res = applyChannelEdits(req.patches)
            200 to json.encodeToString(res)
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            val safeMsg = (err as? IllegalArgumentException)?.message?.take(160) ?: "Failed to apply channel edits"
            400 to errJson(safeMsg)
        }
    }

    suspend fun handlePatchGroups(rawBody: String): Pair<Int, String> {
        if (isParentalRestricted()) return 403 to errJson("Parental unlock required")
        val req = runCatching { json.decodeFromString<EditorGroupBatchRequest>(rawBody) }.getOrNull()
            ?: return 400 to errJson("Malformed group edit request")
        if (req.patches.isEmpty()) return 200 to json.encodeToString(EditorApplyResult(ok = true, updated = 0))
        if (req.patches.size > MAX_PATCH_BATCH) return 400 to errJson("Batch size limit exceeded")
        return runCatching {
            val res = applyGroupEdits(req.patches)
            200 to json.encodeToString(res)
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            400 to errJson("Failed to apply group edits")
        }
    }

    suspend fun handleEpgAction(rawBody: String): Pair<Int, String> {
        if (isParentalRestricted()) return 403 to errJson("Parental unlock required")
        val req = runCatching { json.decodeFromString<EditorEpgActionRequest>(rawBody) }.getOrNull()
            ?: return 400 to errJson("Malformed EPG action request")
        return when (req.action.trim().lowercase()) {
            "add" -> {
                val url = req.url.trim()
                if (url.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(url)) {
                    400 to errJson("Invalid XMLTV URL")
                } else {
                    runCatching {
                        val msg = addExtraEpg(req.name.trim(), url)
                        200 to json.encodeToString(EditorApplyResult(ok = true, message = msg))
                    }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        400 to errJson((err as? IllegalArgumentException)?.message?.take(160) ?: "Failed to add XMLTV source")
                    }
                }
            }
            "toggle" -> {
                val id = req.id.trim()
                if (id.isEmpty()) 400 to errJson("Missing EPG source ID") else {
                    toggleExtraEpg(id)
                    200 to json.encodeToString(EditorApplyResult(ok = true, message = "Updated EPG source"))
                }
            }
            "remove" -> {
                val id = req.id.trim()
                if (id.isEmpty()) 400 to errJson("Missing EPG source ID") else {
                    removeExtraEpg(id)
                    200 to json.encodeToString(EditorApplyResult(ok = true, message = "Removed EPG source"))
                }
            }
            "sync" -> {
                val msg = triggerEpgSync()
                200 to json.encodeToString(EditorApplyResult(ok = true, message = msg))
            }
            else -> 400 to errJson("Unknown EPG action")
        }
    }

    suspend fun handleProbe(rawBody: String): Pair<Int, String> {
        if (isParentalRestricted()) return 403 to errJson("Parental unlock required")
        val req = runCatching { json.decodeFromString<EditorProbeRequest>(rawBody) }.getOrNull()
            ?: return 400 to errJson("Malformed probe request")
        val requestedIds = req.channelIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_PROBE_CHANNELS)
        if (requestedIds.isEmpty()) {
            return 200 to json.encodeToString(EditorProbeResponse(ok = true, results = emptyList()))
        }
        val targets = resolveProbeTargets(requestedIds)
        val curJob = currentCoroutineContext().job
        activeProbeJobs.add(curJob)
        val sem = Semaphore(PROBE_CONCURRENCY)
        return try {
            val results = coroutineScope {
                requestedIds.map { chId ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            val target = targets[chId]
                            if (target == null || target.url.isBlank() || !StreamUrlResolver.isSafeHttpUrl(target.url)) {
                                EditorProbeResult(channelId = chId, ok = false, error = "UNAVAILABLE")
                            } else {
                                withTimeoutOrNull(PROBE_TIMEOUT_MS + 500L) {
                                    probeSingleTarget(target)
                                } ?: EditorProbeResult(channelId = chId, ok = false, latencyMs = PROBE_TIMEOUT_MS, error = "TIMEOUT")
                            }
                        }
                    }
                }.awaitAll()
            }
            200 to json.encodeToString(EditorProbeResponse(ok = true, results = results))
        } finally {
            activeProbeJobs.remove(curJob)
        }
    }

    fun handleCancelProbe(): Pair<Int, String> {
        if (isParentalRestricted()) return 403 to errJson("Parental unlock required")
        cancelAllProbes()
        return 200 to json.encodeToString(EditorApplyResult(ok = true, message = "Cancelled"))
    }

    fun cancelAllProbes() {
        val calls = activeProbeCalls.toList()
        activeProbeCalls.clear()
        calls.forEach { runCatching { it.cancel() } }
        val jobs = activeProbeJobs.toList()
        activeProbeJobs.clear()
        jobs.forEach { runCatching { it.cancel() } }
    }

    private fun monotonicMs(): Long = try {
        platformElapsedRealtimeMs()
    } catch (_: RuntimeException) {
        System.nanoTime() / 1_000_000L
    }

    private fun probeSingleTarget(target: EditorProbeTarget): EditorProbeResult {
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
        return try {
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

    companion object {
        const val MAX_PROBE_CHANNELS = 25
        const val PROBE_CONCURRENCY = 5
        const val PROBE_TIMEOUT_MS = 5_000L
        private const val MAX_PATCH_BATCH = 250
    }
}
