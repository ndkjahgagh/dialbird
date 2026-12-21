package com.dialbird.app.data.config

import com.dialbird.app.data.platformIoDispatcher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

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
    val renameTo: String? = null,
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
) {
    override fun toString(): String = "EditorProbeTarget([redacted])"
}

internal interface EditorProbeRunner {
    suspend fun probeTarget(target: EditorProbeTarget, timeoutMs: Long): EditorProbeResult
    fun cancelAll()
}

internal expect fun defaultEditorProbeRunner(): EditorProbeRunner

/**
 * Secret-free, parental-gated backend handler for Dialbird's LAN Playlist & EPG Web Editor.
 * All returned DTOs omit raw stream URLs, source tokens, and passwords, and probes run only against
 * server-resolved channel URLs with bounded concurrency and explicit cancellation support.
 */
class LanPlaylistEditorHandler internal constructor(
    private val isParentalRestricted: () -> Boolean,
    private val loadCatalogSnapshot: suspend () -> EditorCatalogPayload,
    private val applyChannelEdits: suspend (List<EditorChannelPatch>) -> EditorApplyResult,
    private val applyGroupEdits: suspend (List<EditorGroupPatch>) -> EditorApplyResult,
    private val addExtraEpg: suspend (name: String, url: String) -> String,
    private val toggleExtraEpg: suspend (id: String) -> Unit,
    private val removeExtraEpg: suspend (id: String) -> Unit,
    private val triggerEpgSync: suspend () -> String,
    private val resolveProbeTargets: suspend (List<String>) -> Map<String, EditorProbeTarget>,
    private val probeRunner: EditorProbeRunner,
) {
    constructor(
        isParentalRestricted: () -> Boolean,
        loadCatalogSnapshot: suspend () -> EditorCatalogPayload,
        applyChannelEdits: suspend (List<EditorChannelPatch>) -> EditorApplyResult,
        applyGroupEdits: suspend (List<EditorGroupPatch>) -> EditorApplyResult,
        addExtraEpg: suspend (name: String, url: String) -> String,
        toggleExtraEpg: suspend (id: String) -> Unit,
        removeExtraEpg: suspend (id: String) -> Unit,
        triggerEpgSync: suspend () -> String,
        resolveProbeTargets: suspend (List<String>) -> Map<String, EditorProbeTarget>,
    ) : this(
        isParentalRestricted = isParentalRestricted,
        loadCatalogSnapshot = loadCatalogSnapshot,
        applyChannelEdits = applyChannelEdits,
        applyGroupEdits = applyGroupEdits,
        addExtraEpg = addExtraEpg,
        toggleExtraEpg = toggleExtraEpg,
        removeExtraEpg = removeExtraEpg,
        triggerEpgSync = triggerEpgSync,
        resolveProbeTargets = resolveProbeTargets,
        probeRunner = defaultEditorProbeRunner(),
    )

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; encodeDefaults = true }
    private val jobsLock = SynchronizedObject()
    private val activeProbeJobs = HashSet<Job>()
    // P1-45: Shared across concurrent POST /probe requests so callers cannot amplify upstream probe concurrency.
    private val probeSemaphore = Semaphore(PROBE_CONCURRENCY)

    private fun errJson(msg: String): String =
        """{"ok":false,"error":${json.encodeToString(msg)}}"""

    internal val catalogJson: Json get() = json

    /**
     * P52: Returns `(status, payload, errorJson)` so JVM/Android HTTP dispatchers can stream
     * [EditorCatalogPayload] directly through `Json.encodeToStream` + gzip without building a
     * multi-megabyte intermediate `String` and `ByteArray`.
     */
    suspend fun loadCatalogForStreaming(): Triple<Int, EditorCatalogPayload?, String> {
        if (isParentalRestricted()) return Triple(403, null, errJson("Parental unlock required"))
        return runCatching {
            Triple(200, loadCatalogSnapshot(), "")
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            Triple(500, null, errJson("Failed to load catalog"))
        }
    }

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
        if (req.patches.size != 1 && req.patches.any { it.renameTo != null }) {
            return 400 to errJson("Group renames must be submitted separately")
        }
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
                if (url.isEmpty() ||
                    !StreamUrlResolver.isSafeHttpUrl(url) ||
                    !StreamUrlResolver.isSafePlaybackOrProviderTransport(url)
                ) {
                    400 to errJson("Invalid XMLTV URL")
                } else {
                    runSuspendCatching {
                        val msg = addExtraEpg(req.name.trim(), url)
                        200 to json.encodeToString(EditorApplyResult(ok = true, message = msg))
                    }.getOrElse { err ->
                        400 to errJson((err as? IllegalArgumentException)?.message?.take(160) ?: "Failed to add XMLTV source")
                    }
                }
            }
            "toggle" -> {
                val id = req.id.trim()
                if (id.isEmpty()) 400 to errJson("Missing EPG source ID") else {
                    runSuspendCatching {
                        toggleExtraEpg(id)
                        200 to json.encodeToString(EditorApplyResult(ok = true, message = "Updated EPG source"))
                    }.getOrElse {
                        500 to errJson("Failed to update EPG source")
                    }
                }
            }
            "remove" -> {
                val id = req.id.trim()
                if (id.isEmpty()) 400 to errJson("Missing EPG source ID") else {
                    runSuspendCatching {
                        removeExtraEpg(id)
                        200 to json.encodeToString(EditorApplyResult(ok = true, message = "Removed EPG source"))
                    }.getOrElse {
                        500 to errJson("Failed to remove EPG source")
                    }
                }
            }
            "sync" -> {
                runSuspendCatching {
                    val msg = triggerEpgSync()
                    200 to json.encodeToString(EditorApplyResult(ok = true, message = msg))
                }.getOrElse {
                    500 to errJson("Failed to sync EPG")
                }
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
        // P1-45: Run probe target resolution and HTTP probes in a tracked child Job created BEFORE
        // resolveProbeTargets so cancelAllProbes() cancels the probes cleanly without killing the caller's HTTP coroutine.
        val callerJob = currentCoroutineContext().job
        val probeJob = Job(callerJob)
        synchronized(jobsLock) { activeProbeJobs.add(probeJob) }
        return try {
            val results = withContext(probeJob) {
                val targets = resolveProbeTargets(requestedIds)
                coroutineScope {
                    requestedIds.map { chId ->
                        async(platformIoDispatcher) {
                            probeSemaphore.withPermit {
                                val target = targets[chId]
                                if (target == null || target.url.isBlank() || !StreamUrlResolver.isSafePlaybackOrProviderTransport(target.url, hasPrivateHeaders = StreamUrlResolver.hasPrivateHeaders(target.headers))) {
                                    EditorProbeResult(channelId = chId, ok = false, error = "UNAVAILABLE")
                                } else {
                                    withTimeoutOrNull(PROBE_TIMEOUT_MS + 500L) {
                                        probeRunner.probeTarget(target, PROBE_TIMEOUT_MS)
                                    } ?: EditorProbeResult(channelId = chId, ok = false, latencyMs = PROBE_TIMEOUT_MS, error = "TIMEOUT")
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
            200 to json.encodeToString(EditorProbeResponse(ok = true, results = results))
        } catch (c: CancellationException) {
            if (!callerJob.isActive) throw c
            200 to json.encodeToString(EditorProbeResponse(ok = false, results = emptyList()))
        } catch (_: Exception) {
            500 to errJson("Failed to probe channels")
        } finally {
            probeJob.cancel()
            synchronized(jobsLock) { activeProbeJobs.remove(probeJob) }
        }
    }

    fun handleCancelProbe(): Pair<Int, String> {
        if (isParentalRestricted()) return 403 to errJson("Parental unlock required")
        cancelAllProbes()
        return 200 to json.encodeToString(EditorApplyResult(ok = true, message = "Cancelled"))
    }

    fun cancelAllProbes() {
        probeRunner.cancelAll()
        val jobs = synchronized(jobsLock) {
            val snapshot = activeProbeJobs.toList()
            activeProbeJobs.clear()
            snapshot
        }
        jobs.forEach { runCatching { it.cancel() } }
    }

    companion object {
        const val MAX_PROBE_CHANNELS = 25
        const val PROBE_CONCURRENCY = 5
        const val PROBE_TIMEOUT_MS = 5_000L
        private const val MAX_PATCH_BATCH = 5_000
    }
}
