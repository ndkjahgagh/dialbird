package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.mapping.ChannelFeedKeys
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import com.dialbird.app.vm.core.PendingNasManifestRemoval
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Companion DVR scheduling, cancellation, and deletion handlers shared by [LanDvrCompanionServer].
 *
 * Enforces:
 * - `VP0-03`: restricts companion `streamUrl` fallbacks strictly to the normalized origin of an
 *   enabled [com.dialbird.app.data.db.PlaylistSourceEntity] and rejects unknown `sourceId` when
 *   `streamUrl` is supplied.
 * - `VP1-OPS-04`: schedules all main and trimmed tasks via [DvrSchedulePlanner.scheduleWindowTasks]
 *   (D-52 `scheduleRecordingWindowTask` with `endEpochMs`) and uses [DvrSchedulePlanner.ensureImmediateCaptureStarted]
 *   (D-46 `runTaskNow` + direct agent launch fallback + grace wait) on immediate recordings.
 * - `VP1-OPS-05`: guards immediate rows with [DvrSchedulePlanner.beginScheduleInProgress] so the daemon
 *   poll loop never races OS task registration, preserves and restores replaced `bySlot` (`FAILED`/`SKIPPED`)
 *   occupants and staged companion fallback files on rollback, and checks `status == SCHEDULED` before rolling back.
 */
internal class CompanionScheduleHandler(
    private val paths: WindowsPlatformPaths,
    private val prefs: WindowsPreferencesStore,
    private val creds: DesktopCredentialStore,
    private val scheduler: DesktopDvrScheduler,
    private val json: Json,
    private val allowLoopback: Boolean,
    private val scheduleWindowsTasks: Boolean,
    private val nowMsProvider: () -> Long,
    private val scheduleLock: Any,
    private val getDatabase: () -> DialbirdDatabase,
    private val loadPolicy: suspend (DialbirdDatabase) -> ExternalProfilePolicy,
    private val canAccessRecording: (DialbirdDatabase, Recording, Boolean, OutputStream) -> Boolean,
    private val outOfProcessRecordingLauncher: ((String) -> Boolean)? = null,
    private val dueStartGraceMs: Long = DvrSchedulePlanner.DEFAULT_DUE_START_GRACE_MS,
    private val smbByteSizeProbe: ((SmbDvrConfig, String) -> Long?)? = null,
    private val nasLeadCacheTtlMs: Long = DEFAULT_NAS_LEAD_CACHE_TTL_MS,
    private val onRecordingMutated: (String?) -> Unit = {},
    private val smbSizeResultProbe: ((SmbDvrConfig, String) -> SmbSizeResult)? = null,
    private val sharedNasLeadCache: ConcurrentHashMap<NasLeadCacheKey, NasLeadCacheEntry> = ConcurrentHashMap(),
) {
    private val deletingIds = ConcurrentHashMap.newKeySet<String>()

    private val effectiveSmbSizeProbe: (SmbDvrConfig, String) -> SmbSizeResult =
        smbSizeResultProbe ?: { cfg, rel ->
            val legacy = smbByteSizeProbe
            if (legacy != null) {
                when (val bytes = runCatching { legacy(cfg, rel) }.getOrNull()) {
                    null -> SmbSizeResult.Unreachable
                    0L -> SmbSizeResult.NotFound
                    else -> SmbSizeResult.Found(bytes)
                }
            } else {
                SmbRecordingStorage.recordingSizeResult(cfg, rel)
            }
        }

    internal fun invalidateNasLeadCache(recordingId: String? = null) {
        invalidateSharedNasLeadCache(sharedNasLeadCache, recordingId)
        onRecordingMutated(recordingId)
    }

    private fun probeCachedLeadingNasPart(
        rec: Recording,
        localFiles: List<java.io.File>,
        smbConfig: SmbDvrConfig,
    ): WindowsRecordingStorage.LeadingNasPartResult = probeLeadingNasCached(
        cache = sharedNasLeadCache,
        rec = rec,
        localFiles = localFiles,
        smbConfig = smbConfig,
        nowMsProvider = nowMsProvider,
        ttlMs = nasLeadCacheTtlMs,
        maxEntries = MAX_NAS_LEAD_CACHE_ENTRIES,
        probe = effectiveSmbSizeProbe,
    )

    private data class AppliedTrimRecord(
        val updated: Recording,
        val previous: Recording,
        val startChanged: Boolean,
    )

    private class AbortScheduleTxException(val outcome: ScheduleOutcome) : RuntimeException()

    private sealed class ScheduleOutcome {
        data class Created(
            val recording: Recording,
            val appliedTrims: List<AppliedTrimRecord> = emptyList(),
            val replacedSlotOccupant: Recording? = null,
            val previousOwnIdleRow: Recording? = null,
            val pendingFallback: WindowsRecordingStorage.CompanionStreamFallback? = null,
            val previousOwnFallback: WindowsRecordingStorage.CompanionStreamFallback? = null,
            val wroteOwnFallback: Boolean = false,
        ) : ScheduleOutcome()

        data class Updated(
            val recording: Recording,
            val previous: Recording,
            val startChanged: Boolean,
            val appliedTrims: List<AppliedTrimRecord> = emptyList(),
            val pendingFallback: WindowsRecordingStorage.CompanionStreamFallback? = null,
            val previousOwnFallback: WindowsRecordingStorage.CompanionStreamFallback? = null,
            val wroteOwnFallback: Boolean = false,
        ) : ScheduleOutcome()

        data class Existing(
            val recording: Recording,
            val confirmedTrims: List<Recording> = emptyList(),
        ) : ScheduleOutcome()

        data class Conflict(
            val message: String,
            val code: DvrScheduleErrorReason? = null,
        ) : ScheduleOutcome()

        data class Error(
            val statusCode: Int,
            val message: String,
            val code: DvrScheduleErrorReason? = null,
        ) : ScheduleOutcome()
    }

    fun toCompanionDto(
        rec: Recording,
        appliedTrims: List<CompanionRecordingDto> = emptyList(),
        precomputedRoots: WindowsRecordingStorage.StorageRootPaths? = null,
        precomputedSmbConfig: SmbDvrConfig? = null,
    ): CompanionRecordingDto {
        val localBytes = if (rec.status == Recording.SCHEDULED) {
            0L
        } else if (precomputedRoots != null) {
            WindowsRecordingStorage.localMediaBytes(rec, paths, precomputedRoots)
        } else {
            WindowsRecordingStorage.localMediaBytes(rec, paths, prefs)
        }
        val ready = localBytes >= Recording.MIN_VALID_TS_BYTES || !rec.smbRelativePath.isNullOrBlank()
        val segments: List<CompanionSegmentDto>
        val resolvedPartCount: Int
        val manifestRevision: String
        if (rec.status == Recording.SCHEDULED) {
            segments = emptyList()
            resolvedPartCount = 1
            manifestRevision = ""
        } else {
            val effectiveRoots = precomputedRoots ?: WindowsRecordingStorage.computeStorageRootPaths(paths, prefs)
            val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(rec, paths, effectiveRoots)
            val builtSegments = ArrayList<CompanionSegmentDto>(localFiles.size + 1)
            var nasSlotReserved = false
            val rawSmbRel = rec.smbRelativePath?.takeIf { it.isNotBlank() }
            if (rawSmbRel != null) {
                val smbConfig = precomputedSmbConfig ?: creds.getSmbDvrConfig()
                when (val probe = probeCachedLeadingNasPart(rec, localFiles, smbConfig)) {
                    is WindowsRecordingStorage.LeadingNasPartResult.Present -> {
                        nasSlotReserved = true
                        builtSegments.add(
                            CompanionSegmentDto(
                                segmentId = WindowsRecordingStorage.NAS_LEAD_SEGMENT_ID,
                                partIndex = 0,
                                storage = "nas",
                                availability = "available",
                                fileName = probe.relativePath.substringAfterLast('/').substringAfterLast('\\'),
                                sizeBytes = probe.sizeBytes,
                            ),
                        )
                    }
                    is WindowsRecordingStorage.LeadingNasPartResult.Unreachable -> {
                        // D04: Keep slot 0 reserved during transient NAS outage so local continuations never shift!
                        nasSlotReserved = true
                        builtSegments.add(
                            CompanionSegmentDto(
                                segmentId = WindowsRecordingStorage.NAS_LEAD_SEGMENT_ID,
                                partIndex = 0,
                                storage = "nas",
                                availability = "unavailable",
                                fileName = probe.relativePath.substringAfterLast('/').substringAfterLast('\\'),
                                sizeBytes = 0L,
                            ),
                        )
                    }
                    WindowsRecordingStorage.LeadingNasPartResult.Absent -> {
                        nasSlotReserved = false
                    }
                }
            }
            for ((idx, file) in localFiles.withIndex()) {
                val partIdx = if (nasSlotReserved) idx + 1 else idx
                builtSegments.add(
                    CompanionSegmentDto(
                        segmentId = WindowsRecordingStorage.localSegmentId(file, localFiles),
                        partIndex = partIdx,
                        storage = "local",
                        availability = "available",
                        fileName = file.name,
                        sizeBytes = runCatching { file.length() }.getOrDefault(0L),
                    ),
                )
            }
            segments = builtSegments
            resolvedPartCount = builtSegments.size.coerceAtLeast(1)
            manifestRevision = computeManifestRevision(rec, builtSegments)
        }
        return CompanionRecordingDto(
            id = rec.id,
            channelId = rec.channelId,
            sourceId = rec.sourceId,
            channelTitle = rec.channelTitle,
            groupKey = rec.groupKey,
            feedKey = rec.feedKey,
            title = rec.title,
            startMs = rec.startMs,
            endMs = rec.endMs,
            prePaddingMinutes = rec.prePaddingMinutes,
            postPaddingMinutes = rec.postPaddingMinutes,
            status = rec.status,
            detail = rec.detail,
            smbRelativePath = rec.smbRelativePath,
            localBytes = localBytes,
            streamReady = ready,
            appliedTrims = appliedTrims,
            detailCode = rec.detailCode,
            failoverCount = rec.failoverCount,
            partCount = resolvedPartCount,
            adMarkersJson = rec.adMarkersJson,
            contentRating = rec.contentRating,
            segments = segments,
            manifestRevision = manifestRevision,
        )
    }

    private fun computeManifestRevision(rec: Recording, segments: List<CompanionSegmentDto>): String {
        val canonical = buildString {
            append(rec.id).append('|').append(rec.status).append('|')
            for (seg in segments) {
                append(seg.segmentId).append(':')
                    .append(seg.partIndex).append(':')
                    .append(seg.storage).append(':')
                    .append(seg.availability).append(';')
            }
        }
        val digest = PlatformCrypto.sha256(canonical.encodeToByteArray())
        val hex = "0123456789abcdef"
        return buildString(16) {
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                append(hex[b ushr 4])
                append(hex[b and 0x0F])
            }
        }
    }

    fun handleSchedule(req: CompanionHttpRequest, output: OutputStream) {
        if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
            CompanionHttpCodec.writeErrorJson(json, output, 403, "DVR module is disabled")
            return
        }
        val body = runCatching {
            json.decodeFromString(CompanionScheduleRequest.serializer(), req.body.toString(Charsets.UTF_8))
        }.getOrNull() ?: run {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Invalid schedule payload")
            return
        }
        if (body.channelId.isBlank() || body.sourceId.isBlank() || body.title.isBlank() || body.endMs <= body.startMs) {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Missing channelId, sourceId, title, or valid window")
            return
        }
        val id = body.id?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Invalid recording id")
            return
        }
        if (body.trims.size > 32) {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Too many trims in request")
            return
        }
        val seenTrimIds = HashSet<String>(body.trims.size)
        for (trim in body.trims) {
            if (!WindowsTaskScheduler.isValidRecordingId(trim.recordingId)) {
                CompanionHttpCodec.writeErrorJson(json, output, 400, "Invalid trim recording id")
                return
            }
            if (trim.recordingId == id) {
                CompanionHttpCodec.writeErrorJson(json, output, 400, "Trim cannot reference target recording id")
                return
            }
            if (!seenTrimIds.add(trim.recordingId)) {
                CompanionHttpCodec.writeErrorJson(json, output, 400, "Duplicate trim recording id: ${trim.recordingId}")
                return
            }
            if (!trim.trimStart && !trim.trimEnd) {
                CompanionHttpCodec.writeErrorJson(json, output, 400, "Trim for ${trim.recordingId} must specify trimStart or trimEnd")
                return
            }
        }

        val fallbackUrl = body.streamUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (fallbackUrl != null) {
            val loopbackOk = allowLoopback && StreamUrlResolver.isLoopbackHttpUrl(fallbackUrl)
            if (!loopbackOk && !StreamUrlResolver.isSafeHttpUrl(fallbackUrl)) {
                CompanionHttpCodec.writeErrorJson(json, output, 400, "Unsafe or invalid streamUrl")
                return
            }
        }

        val now = nowMsProvider()
        val effectiveStartMs: Long
        val effectiveEndMs: Long
        val effectivePreMin: Int
        val clampedPost: Int
        if (body.applyPadding) {
            val padded = DvrSchedulePlanner.computePaddedWindow(
                startMs = body.startMs,
                endMs = body.endMs,
                prePaddingMinutes = body.prePaddingMinutes,
                postPaddingMinutes = body.postPaddingMinutes,
                nowMs = now,
            ) ?: run {
                CompanionHttpCodec.writeErrorJson(
                    json,
                    output,
                    400,
                    "Recording window has already ended",
                    DvrScheduleErrorReason.WINDOW_ENDED,
                )
                return
            }
            effectiveStartMs = padded.startMs
            effectiveEndMs = padded.endMs
            effectivePreMin = padded.prePaddingMinutes
            clampedPost = padded.postPaddingMinutes
        } else {
            if (body.endMs <= now) {
                CompanionHttpCodec.writeErrorJson(
                    json,
                    output,
                    400,
                    "Recording window has already ended",
                    DvrScheduleErrorReason.WINDOW_ENDED,
                )
                return
            }
            effectiveStartMs = body.startMs
            effectiveEndMs = body.endMs
            effectivePreMin = DvrPaddingPolicy.clampPre(body.prePaddingMinutes)
            clampedPost = DvrPaddingPolicy.clampPost(body.postPaddingMinutes)
        }

        val db = getDatabase()
        val guardedIds = buildList(1 + body.trims.size) {
            add(id)
            for (trim in body.trims) add(trim.recordingId)
        }
        val outcome: ScheduleOutcome = try {
            synchronized(scheduleLock) {
                var txOutcome: ScheduleOutcome
                var startScheduledTrims: List<AppliedTrimRecord> = emptyList()
                var mainNeedsImmediateStart = false
                var registrationOutcome: ScheduleOutcome? = null

                for (gid in guardedIds) DvrSchedulePlanner.beginScheduleInProgress(gid)
                try {
                    val committedOutcome = commitScheduleTransaction(
                        db = db,
                        body = body,
                        id = id,
                        fallbackUrl = fallbackUrl,
                        effectiveStartMs = effectiveStartMs,
                        effectiveEndMs = effectiveEndMs,
                        effectivePreMin = effectivePreMin,
                        clampedPost = clampedPost,
                    )
                    // DVR-05: Persist encrypted companion stream fallback outside the SQLite write transaction
                    // while still guarded by scheduleLock + beginScheduleInProgress, rolling back DB on failure.
                    txOutcome = persistPendingFallbackOrRollback(db, id, committedOutcome)

                    registrationOutcome = when (val activeOutcome = txOutcome) {
                        is ScheduleOutcome.Updated -> {
                            val rec = activeOutcome.recording
                            if (!scheduleWindowsTasks) {
                                activeOutcome
                            } else {
                                val (ok, rescheduledTrims) = registerUpdatedTasks(activeOutcome)
                                if (!ok) {
                                    rollbackUpdated(db, activeOutcome, mainTaskRegistered = false, rescheduledTrims = emptyList())
                                    ScheduleOutcome.Error(
                                        500,
                                        "Failed to schedule OS DVR task",
                                        DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
                                    )
                                } else {
                                    startScheduledTrims = rescheduledTrims
                                    mainNeedsImmediateStart = activeOutcome.startChanged &&
                                        rec.startMs <= nowMsProvider() + DvrSchedulePlanner.IMMEDIATE_START_HORIZON_MS
                                    null // Proceed to immediate-start phase outside in-progress gate
                                }
                            }
                        }

                        is ScheduleOutcome.Created -> {
                            val rec = activeOutcome.recording
                            if (!scheduleWindowsTasks) {
                                activeOutcome.replacedSlotOccupant?.let {
                                    WindowsRecordingStorage.deleteCompanionStreamFallback(paths, it.id)
                                }
                                activeOutcome
                            } else {
                                val (ok, rescheduledTrims) = registerCreatedTasks(activeOutcome)
                                if (!ok) {
                                    rollbackCreated(db, activeOutcome, mainTaskRegistered = false, rescheduledTrims = emptyList())
                                    ScheduleOutcome.Error(
                                        500,
                                        "Failed to schedule OS DVR task",
                                        DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
                                    )
                                } else {
                                    startScheduledTrims = rescheduledTrims
                                    mainNeedsImmediateStart = rec.startMs <= nowMsProvider() + DvrSchedulePlanner.IMMEDIATE_START_HORIZON_MS
                                    null // Proceed to immediate-start phase outside in-progress gate
                                }
                            }
                        }

                        else -> activeOutcome
                    }
                } finally {
                    for (gid in guardedIds) DvrSchedulePlanner.endScheduleInProgress(gid)
                }

                if (registrationOutcome != null) {
                    registrationOutcome
                } else {
                    // Launch due trimmed neighbors using D-46 helper (direct-launch fallback).
                    val nowSched = nowMsProvider()
                    for (trim in startScheduledTrims) {
                        if (trim.updated.startMs <= nowSched + DvrSchedulePlanner.IMMEDIATE_START_HORIZON_MS) {
                            runCatching {
                                DvrSchedulePlanner.startDueRecordingNow(
                                    paths = paths,
                                    scheduler = scheduler,
                                    recordingId = trim.updated.id,
                                    outOfProcessRecordingLauncher = outOfProcessRecordingLauncher,
                                )
                            }
                        }
                    }

                    when (txOutcome) {
                        is ScheduleOutcome.Updated -> {
                            if (mainNeedsImmediateStart) {
                                val started = runBlocking {
                                    DvrSchedulePlanner.ensureImmediateCaptureStarted(
                                        paths = paths,
                                        scheduler = scheduler,
                                        dao = db.recordingDao(),
                                        recordingId = txOutcome.recording.id,
                                        outOfProcessRecordingLauncher = outOfProcessRecordingLauncher,
                                        dueStartGraceMs = dueStartGraceMs,
                                    )
                                }
                                if (!started) {
                                    val rolledBack = rollbackUpdated(
                                        db = db,
                                        outcome = txOutcome,
                                        mainTaskRegistered = true,
                                        rescheduledTrims = startScheduledTrims,
                                    )
                                    if (rolledBack) {
                                        ScheduleOutcome.Error(
                                            500,
                                            "Failed to start immediate DVR recording",
                                            DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
                                        )
                                    } else {
                                        // Concurrently claimed before rollback; do not return false 500.
                                        txOutcome
                                    }
                                } else {
                                    txOutcome
                                }
                            } else {
                                txOutcome
                            }
                        }

                        is ScheduleOutcome.Created -> {
                            if (mainNeedsImmediateStart) {
                                val started = runBlocking {
                                    DvrSchedulePlanner.ensureImmediateCaptureStarted(
                                        paths = paths,
                                        scheduler = scheduler,
                                        dao = db.recordingDao(),
                                        recordingId = txOutcome.recording.id,
                                        outOfProcessRecordingLauncher = outOfProcessRecordingLauncher,
                                        dueStartGraceMs = dueStartGraceMs,
                                    )
                                }
                                if (!started) {
                                    val rolledBack = rollbackCreated(
                                        db = db,
                                        outcome = txOutcome,
                                        mainTaskRegistered = true,
                                        rescheduledTrims = startScheduledTrims,
                                    )
                                    if (rolledBack) {
                                        ScheduleOutcome.Error(
                                            500,
                                            "Failed to start immediate DVR recording",
                                            DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
                                        )
                                    } else {
                                        txOutcome.replacedSlotOccupant?.let {
                                            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, it.id)
                                        }
                                        txOutcome
                                    }
                                } else {
                                    txOutcome.replacedSlotOccupant?.let {
                                        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, it.id)
                                    }
                                    txOutcome
                                }
                            } else {
                                txOutcome.replacedSlotOccupant?.let {
                                    WindowsRecordingStorage.deleteCompanionStreamFallback(paths, it.id)
                                }
                                txOutcome
                            }
                        }

                        else -> txOutcome
                    }
                }
            }
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError) throw failure
            System.err.println("Companion scheduling failure: " + WindowsDvrExecutor.redactUrlAndSecrets(failure.toString()))
            CompanionHttpCodec.writeErrorJson(
                json,
                output,
                500,
                "Failed to schedule recording safely",
            )
            return
        }

        when (outcome) {
            is ScheduleOutcome.Error -> {
                CompanionHttpCodec.writeErrorJson(json, output, outcome.statusCode, outcome.message, outcome.code)
            }
            is ScheduleOutcome.Conflict -> {
                CompanionHttpCodec.writeErrorJson(json, output, 409, outcome.message, outcome.code)
            }
            is ScheduleOutcome.Existing -> {
                val trims = outcome.confirmedTrims.map { toCompanionDto(it) }
                val dto = toCompanionDto(outcome.recording, appliedTrims = trims)
                CompanionHttpCodec.writeJsonResponse(output, 200, json.encodeToString(CompanionRecordingDto.serializer(), dto))
            }
            is ScheduleOutcome.Updated -> {
                invalidateNasLeadCache(outcome.recording.id)
                for (trim in outcome.appliedTrims) invalidateNasLeadCache(trim.updated.id)
                val trimDtos = outcome.appliedTrims.map { toCompanionDto(it.updated) }
                val dto = toCompanionDto(outcome.recording, appliedTrims = trimDtos)
                CompanionHttpCodec.writeJsonResponse(output, 200, json.encodeToString(CompanionRecordingDto.serializer(), dto))
            }
            is ScheduleOutcome.Created -> {
                invalidateNasLeadCache(outcome.recording.id)
                for (trim in outcome.appliedTrims) invalidateNasLeadCache(trim.updated.id)
                val trimDtos = outcome.appliedTrims.map { toCompanionDto(it.updated) }
                val dto = toCompanionDto(outcome.recording, appliedTrims = trimDtos)
                CompanionHttpCodec.writeJsonResponse(output, 201, json.encodeToString(CompanionRecordingDto.serializer(), dto))
            }
        }
    }

    private fun commitScheduleTransaction(
        db: DialbirdDatabase,
        body: CompanionScheduleRequest,
        id: String,
        fallbackUrl: String?,
        effectiveStartMs: Long,
        effectiveEndMs: Long,
        effectivePreMin: Int,
        clampedPost: Int,
    ): ScheduleOutcome = runBlocking {
        // Opt #6: perform read-only catalog, policy, fallback validation, and vault account grouping
        // BEFORE acquiring SQLite's IMMEDIATE write lock (already serialized under scheduleLock).
        val direct = db.channelDao().getById(body.channelId)
        val matchedChannel = resolveCompanionChannel(db, body, direct)
        if (direct != null && matchedChannel == null) {
            return@runBlocking ScheduleOutcome.Conflict("Channel identity changed. Sync sources before scheduling")
        }
        val access = loadPolicy(db)
        if (!access.canScheduleAllowedChannel || !access.allowsChannel(matchedChannel) ||
            (fallbackUrl != null && access.hasChannelRestrictions)
        ) {
            return@runBlocking ScheduleOutcome.Error(403, "Scheduling access denied")
        }
        val resolvedChannelId = matchedChannel?.channelId ?: body.channelId
        val resolvedSourceId = matchedChannel?.sourceId ?: body.sourceId
        val resolvedFeedKey = matchedChannel?.canonicalKey?.takeIf { it.isNotBlank() } ?: body.feedKey
        val resolvedGroupKey = if (matchedChannel != null) {
            db.channelPrefDao().getById(matchedChannel.channelId)
                ?.customGroup
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: matchedChannel.bucket
        } else {
            body.groupKey
        }
        val resolvedChannelTitle = body.channelTitle.ifBlank { matchedChannel?.title ?: body.channelId }

        val sourceRow = db.playlistSourceDao().getById(resolvedSourceId)
        if (sourceRow != null && !sourceRow.enabled) {
            return@runBlocking ScheduleOutcome.Conflict("Playlist source is disabled", DvrScheduleErrorReason.SOURCE_DISABLED)
        }
        // H05: reject unmatched schedules that have neither a resolved enabled catalog channel nor a validated fallback URL
        // before modifying neighboring schedules or creating OS tasks.
        if (matchedChannel == null && fallbackUrl == null) {
            return@runBlocking ScheduleOutcome.Conflict(
                "Channel not found in desktop catalog; sync sources before scheduling",
            )
        }

        // VP0-03: restrict companion streamUrl fallback strictly to an enabled source's configured origin.
        val validatedFallback = if (fallbackUrl != null) {
            val sourceSecrets = sourceRow?.let { creds.getSecrets(it.id) } ?: SourceSecrets()
            when (
                val verdict = CompanionStreamFallbackPolicy.validateFallbackUrl(
                    rawUrl = fallbackUrl,
                    source = sourceRow,
                    secrets = sourceSecrets,
                    allowLoopback = allowLoopback,
                )
            ) {
                is CompanionStreamFallbackPolicy.ValidationResult.Allowed -> verdict
                is CompanionStreamFallbackPolicy.ValidationResult.Rejected -> {
                    return@runBlocking if (verdict.httpStatus == 409) {
                        ScheduleOutcome.Conflict(verdict.message, verdict.scheduleReason)
                    } else {
                        ScheduleOutcome.Error(verdict.httpStatus, verdict.message, verdict.scheduleReason)
                    }
                }
            }
        } else {
            null
        }

        val enabledSources = db.playlistSourceDao().getEnabled()
        val quota = DvrSchedulePlanner.resolveProviderQuota(resolvedSourceId, enabledSources) { srcId ->
            creds.getSecrets(srcId)
        }

        try {
            db.runInWriteTransaction {
                fun failTx(abortOutcome: ScheduleOutcome): Nothing {
                    throw AbortScheduleTxException(abortOutcome)
                }

                // Revalidate source enabled state inside the write tx against concurrent source disable/delete.
                val liveSourceRow = db.playlistSourceDao().getById(resolvedSourceId)
                if (liveSourceRow != null && !liveSourceRow.enabled) {
                    failTx(ScheduleOutcome.Conflict("Playlist source is disabled", DvrScheduleErrorReason.SOURCE_DISABLED))
                }

                val dao = db.recordingDao()
                val appliedTrims = ArrayList<AppliedTrimRecord>(body.trims.size)
                for (trim in body.trims) {
                    val target = dao.find(trim.recordingId)
                        ?: failTx(ScheduleOutcome.Conflict("Cannot trim recording ${trim.recordingId} (not found)"))
                    if (access.mutationRestricted || !access.allowsRecording(target)) {
                        failTx(ScheduleOutcome.Error(403, "Scheduling access denied"))
                    }
                    if (target.status != Recording.SCHEDULED) {
                        failTx(
                            ScheduleOutcome.Conflict(
                                "Cannot trim recording ${trim.recordingId} (not scheduled)",
                            ),
                        )
                    }
                    val clamped = DvrSchedulePlanner.computeClampedTrimWindow(
                        target = target,
                        trimStart = trim.trimStart,
                        trimEnd = trim.trimEnd,
                        requestedStartMs = trim.startMs,
                        requestedEndMs = trim.endMs,
                        requestedPrePaddingMinutes = trim.prePaddingMinutes,
                        requestedPostPaddingMinutes = trim.postPaddingMinutes,
                    )
                    if (clamped.isEmpty) {
                        failTx(ScheduleOutcome.Conflict("Trimmed window for ${trim.recordingId} is empty"))
                    }
                    val updatedTarget = target.copy(
                        startMs = clamped.startMs,
                        endMs = clamped.endMs,
                        prePaddingMinutes = clamped.prePaddingMinutes,
                        postPaddingMinutes = clamped.postPaddingMinutes,
                    )
                    if (updatedTarget != target &&
                        dao.updateScheduledWindow(
                            target.id,
                            clamped.startMs,
                            clamped.endMs,
                            clamped.prePaddingMinutes,
                            clamped.postPaddingMinutes,
                        ) != 1
                    ) {
                        failTx(ScheduleOutcome.Conflict("Cannot trim recording ${trim.recordingId} (state changed)"))
                    }
                    appliedTrims.add(
                        AppliedTrimRecord(
                            updated = updatedTarget,
                            previous = target,
                            startChanged = updatedTarget.startMs != target.startMs,
                        ),
                    )
                }

                val bySlot = dao.findBySlot(resolvedChannelId, effectiveStartMs)
                val byId = dao.find(id)
                val confirmedTrims = appliedTrims.filter { it.updated == it.previous }.map { it.updated }

                // Same-id SCHEDULED padding-trim update allowance: allow narrowing [startMs, endMs]
                // or adjusting padding in-place when channel + title match and slot isn't held by another id.
                if (byId != null &&
                    byId.status == Recording.SCHEDULED &&
                    (resolvedChannelId == byId.channelId || body.channelId == byId.channelId) &&
                    companionTitlesMatch(byId.title, body.title) &&
                    (bySlot == null || bySlot.id == byId.id) &&
                    effectiveStartMs >= byId.startMs &&
                    effectiveEndMs <= byId.endMs
                ) {
                    if (!access.allowsRecording(byId) || (access.mutationRestricted &&
                        (effectiveStartMs != byId.startMs || effectiveEndMs != byId.endMs ||
                            effectivePreMin != byId.prePaddingMinutes || clampedPost != byId.postPaddingMinutes))) {
                        failTx(ScheduleOutcome.Error(403, "Scheduling access denied"))
                    }
                    if (validatedFallback == null && byId.startMs == effectiveStartMs && byId.endMs == effectiveEndMs &&
                        byId.prePaddingMinutes == effectivePreMin && byId.postPaddingMinutes == clampedPost &&
                        confirmedTrims.size == appliedTrims.size
                    ) {
                        return@runInWriteTransaction ScheduleOutcome.Existing(byId, confirmedTrims)
                    }
                    dao.updateScheduledWindow(byId.id, effectiveStartMs, effectiveEndMs, effectivePreMin, clampedPost)
                    val pendingFallback = validatedFallback?.let {
                        WindowsRecordingStorage.CompanionStreamFallback(
                            streamUrl = it.url,
                            userAgent = StreamUrlResolver.sanitizeHeaderValue(body.userAgent.orEmpty()),
                            sourceId = it.sourceId,
                        )
                    }
                    val updated = dao.find(byId.id) ?: byId.copy(
                        startMs = effectiveStartMs,
                        endMs = effectiveEndMs,
                        prePaddingMinutes = effectivePreMin,
                        postPaddingMinutes = clampedPost,
                    )
                    return@runInWriteTransaction ScheduleOutcome.Updated(
                        recording = updated,
                        previous = byId,
                        startChanged = updated.startMs != byId.startMs,
                        appliedTrims = appliedTrims,
                        pendingFallback = pendingFallback,
                    )
                }

                if (byId != null && bySlot != null && byId.id != bySlot.id &&
                    byId.status in NON_REPLACEABLE_STATUSES
                ) {
                    failTx(
                        ScheduleOutcome.Conflict(
                            "Recording id already exists in ${byId.status.lowercase(Locale.ROOT)} state",
                        ),
                    )
                }

                val occupiedSlot = bySlot?.takeIf { it.status in ACTIVE_OR_PENDING_STATUSES }
                if (occupiedSlot != null) {
                    if (occupiedSlot.status != Recording.DELETING &&
                        isCompatibleSchedule(occupiedSlot, resolvedChannelId, body, effectiveStartMs, effectiveEndMs)
                    ) {
                        failTx(ScheduleOutcome.Existing(occupiedSlot, confirmedTrims))
                    } else {
                        failTx(
                            ScheduleOutcome.Conflict(
                                "Conflicting ${occupiedSlot.status.lowercase(Locale.ROOT)} recording exists for this slot",
                                DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
                            ),
                        )
                    }
                }

                if (bySlot != null && bySlot.status in PROTECTED_SAVED_STATUSES) {
                    failTx(
                        ScheduleOutcome.Conflict(
                            "Conflicting ${bySlot.status.lowercase(Locale.ROOT)} recording exists for this slot",
                            DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
                        ),
                    )
                }

                if (byId != null && byId.status in ACTIVE_OR_PENDING_STATUSES) {
                    if (byId.status != Recording.DELETING &&
                        isCompatibleSchedule(byId, resolvedChannelId, body, effectiveStartMs, effectiveEndMs)
                    ) {
                        failTx(ScheduleOutcome.Existing(byId, confirmedTrims))
                    } else {
                        failTx(
                            ScheduleOutcome.Conflict(
                                "Conflicting ${byId.status.lowercase(Locale.ROOT)} recording exists with id $id",
                            ),
                        )
                    }
                }

                if (byId != null && byId.status in PROTECTED_SAVED_STATUSES) {
                    failTx(
                        ScheduleOutcome.Conflict(
                            "Conflicting ${byId.status.lowercase(Locale.ROOT)} recording exists with id $id",
                        ),
                    )
                }

                when (
                    DvrSchedulePlanner.detectOverlapConflict(
                        pendingRecordings = dao.pending(),
                        candidateRecordingId = id,
                        candidateChannelId = resolvedChannelId,
                        windowStartMs = effectiveStartMs,
                        windowEndMs = effectiveEndMs,
                        quota = quota,
                    )
                ) {
                    DvrSchedulePlanner.OverlapConflictKind.CHANNEL_OVERLAP -> failTx(
                        ScheduleOutcome.Conflict(
                            "Another recording is already scheduled on this channel at that time",
                            DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
                        ),
                    )
                    DvrSchedulePlanner.OverlapConflictKind.PROVIDER_QUOTA_EXCEEDED -> failTx(
                        ScheduleOutcome.Conflict(
                            "This recording overlaps another recording using all available connections for this provider",
                            DvrScheduleErrorReason.CONNECTION_OVERLAP,
                        ),
                    )
                    DvrSchedulePlanner.OverlapConflictKind.DEVICE_LIMIT_EXCEEDED -> failTx(
                        ScheduleOutcome.Conflict(
                            "At most ${ProviderQuota.DEVICE_LIMIT} concurrent recordings are supported",
                            DvrScheduleErrorReason.DEVICE_LIMIT,
                        ),
                    )
                    null -> Unit
                }

                // Remove replaceable FAILED/SKIPPED rows explicitly; defer deleting bySlot's fallback
                // file until AFTER OS scheduling succeeds so rollback restores both row and fallback (`VP1-OPS-05`).
                var replacedSlotOccupant: Recording? = null
                if (bySlot != null && bySlot.id != id) {
                    if (dao.deleteIdle(bySlot.id) != 1) {
                        failTx(ScheduleOutcome.Conflict("Conflicting recording occupies this slot"))
                    }
                    replacedSlotOccupant = bySlot
                }
                var previousOwnIdleRow: Recording? = null
                if (byId != null) {
                    if (dao.deleteIdle(byId.id) != 1) {
                        failTx(ScheduleOutcome.Conflict("Recording id is currently busy"))
                    }
                    previousOwnIdleRow = byId
                }

                val rec = Recording(
                    id = id,
                    channelId = resolvedChannelId,
                    sourceId = resolvedSourceId,
                    channelTitle = resolvedChannelTitle,
                    groupKey = resolvedGroupKey,
                    feedKey = resolvedFeedKey,
                    title = body.title,
                    startMs = effectiveStartMs,
                    endMs = effectiveEndMs,
                    status = Recording.SCHEDULED,
                    detail = "", // D-45: localized from detailCode in the UI; originDevice names the client
                    prePaddingMinutes = effectivePreMin,
                    postPaddingMinutes = clampedPost,
                    detailCode = RecordingDetailCodes.SCHEDULED,
                    originDevice = body.originDevice,
                    contentRating = body.contentRating.trim().take(64),
                )
                dao.insert(rec)

                val pendingFallback = validatedFallback?.let {
                    WindowsRecordingStorage.CompanionStreamFallback(
                        streamUrl = it.url,
                        userAgent = StreamUrlResolver.sanitizeHeaderValue(body.userAgent.orEmpty()),
                        sourceId = it.sourceId,
                    )
                }
                ScheduleOutcome.Created(
                    recording = rec,
                    appliedTrims = appliedTrims,
                    replacedSlotOccupant = replacedSlotOccupant,
                    previousOwnIdleRow = previousOwnIdleRow,
                    pendingFallback = pendingFallback,
                )
            }
        } catch (abort: AbortScheduleTxException) {
            abort.outcome
        }
    }

    private fun persistPendingFallbackOrRollback(
        db: DialbirdDatabase,
        recordingId: String,
        outcome: ScheduleOutcome,
    ): ScheduleOutcome = when (outcome) {
        is ScheduleOutcome.Created -> {
            val pending = outcome.pendingFallback ?: return outcome
            val previousFallback = runCatching {
                WindowsRecordingStorage.readCompanionStreamFallback(paths, recordingId)
            }.getOrNull()
            try {
                WindowsRecordingStorage.saveCompanionStreamFallback(
                    paths = paths,
                    recordingId = recordingId,
                    streamUrl = pending.streamUrl,
                    userAgent = pending.userAgent,
                    sourceId = pending.sourceId,
                )
                outcome.copy(
                    previousOwnFallback = previousFallback,
                    wroteOwnFallback = true,
                )
            } catch (_: Throwable) {
                rollbackCreated(
                    db = db,
                    outcome = outcome.copy(wroteOwnFallback = false),
                    mainTaskRegistered = false,
                    rescheduledTrims = emptyList(),
                )
                ScheduleOutcome.Error(500, "Failed to persist stream fallback safely")
            }
        }
        is ScheduleOutcome.Updated -> {
            val pending = outcome.pendingFallback ?: return outcome
            val previousFallback = runCatching {
                WindowsRecordingStorage.readCompanionStreamFallback(paths, recordingId)
            }.getOrNull()
            try {
                WindowsRecordingStorage.saveCompanionStreamFallback(
                    paths = paths,
                    recordingId = recordingId,
                    streamUrl = pending.streamUrl,
                    userAgent = pending.userAgent,
                    sourceId = pending.sourceId,
                )
                outcome.copy(
                    previousOwnFallback = previousFallback,
                    wroteOwnFallback = true,
                )
            } catch (_: Throwable) {
                rollbackUpdated(
                    db = db,
                    outcome = outcome.copy(wroteOwnFallback = false),
                    mainTaskRegistered = false,
                    rescheduledTrims = emptyList(),
                )
                ScheduleOutcome.Error(500, "Failed to persist stream fallback safely")
            }
        }
        else -> outcome
    }

    /**
     * Registers D-52 window-bounded OS tasks (`scheduleRecordingWindowTask` with `endEpochMs`) for
     * trimmed recordings whose start changed. On failure, re-arms any already-rescheduled trims and
     * the failing trim back to their original windows.
     */
    private fun scheduleAppliedTrimTasks(trims: List<AppliedTrimRecord>): Pair<Boolean, List<AppliedTrimRecord>> {
        if (!scheduleWindowsTasks || trims.isEmpty()) return true to emptyList()
        val rescheduledTrims = ArrayList<AppliedTrimRecord>(trims.size)
        for (trim in trims) {
            if (!trim.startChanged) continue
            val res = DvrSchedulePlanner.scheduleWindowTasks(
                scheduler = scheduler,
                recordings = listOf(trim.updated),
                allowLoopback = allowLoopback,
                deleteBeforeSchedule = true,
            )
            if (res.error != null) {
                DvrSchedulePlanner.rearmOriginalWindowTasks(
                    scheduler = scheduler,
                    originals = rescheduledTrims.asReversed().map { it.previous },
                    allowLoopback = allowLoopback,
                    deleteBeforeRearm = true,
                )
                DvrSchedulePlanner.rearmOriginalWindowTasks(
                    scheduler = scheduler,
                    originals = listOf(trim.previous),
                    allowLoopback = allowLoopback,
                    deleteBeforeRearm = false,
                )
                return false to emptyList()
            }
            rescheduledTrims.add(trim)
        }
        return true to rescheduledTrims
    }

    private fun registerUpdatedTasks(outcome: ScheduleOutcome.Updated): Pair<Boolean, List<AppliedTrimRecord>> {
        val rec = outcome.recording
        var mainScheduled = false
        var mainOk = true
        if (outcome.startChanged) {
            val res = DvrSchedulePlanner.scheduleWindowTasks(
                scheduler = scheduler,
                recordings = listOf(rec),
                allowLoopback = allowLoopback,
                deleteBeforeSchedule = true,
            )
            mainOk = res.error == null
            mainScheduled = mainOk
        }
        val (trimsOk, rescheduledTrims) = if (mainOk) scheduleAppliedTrimTasks(outcome.appliedTrims) else (false to emptyList())
        if (!mainOk || !trimsOk) {
            if (mainScheduled) {
                runCatching { scheduler.deleteRecordingTask(rec.id) }
            }
            return false to emptyList()
        }
        return true to rescheduledTrims
    }

    private fun registerCreatedTasks(outcome: ScheduleOutcome.Created): Pair<Boolean, List<AppliedTrimRecord>> {
        val rec = outcome.recording
        val res = DvrSchedulePlanner.scheduleWindowTasks(
            scheduler = scheduler,
            recordings = listOf(rec),
            allowLoopback = allowLoopback,
            deleteBeforeSchedule = false,
        )
        val mainOk = res.error == null
        val (trimsOk, rescheduledTrims) = if (mainOk) scheduleAppliedTrimTasks(outcome.appliedTrims) else (false to emptyList())
        if (!mainOk || !trimsOk) {
            if (mainOk) {
                runCatching { scheduler.deleteRecordingTask(rec.id) }
            }
            return false to emptyList()
        }
        return true to rescheduledTrims
    }

    private fun restoreOwnFallback(
        recordingId: String,
        previousFallback: WindowsRecordingStorage.CompanionStreamFallback?,
        wroteFallback: Boolean,
    ) {
        if (!wroteFallback) return
        if (previousFallback != null) {
            WindowsRecordingStorage.saveCompanionStreamFallback(
                paths = paths,
                recordingId = recordingId,
                streamUrl = previousFallback.streamUrl,
                userAgent = previousFallback.userAgent,
                sourceId = previousFallback.sourceId,
            )
        } else {
            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, recordingId)
        }
    }

    private fun rollbackUpdated(
        db: DialbirdDatabase,
        outcome: ScheduleOutcome.Updated,
        mainTaskRegistered: Boolean,
        rescheduledTrims: List<AppliedTrimRecord>,
    ): Boolean {
        val rec = outcome.recording
        var rolledBackRow = false
        DvrSchedulePlanner.withScheduleInProgress(rec.id) {
            runCatching {
                runBlocking {
                    db.runInWriteTransaction {
                        val dao = db.recordingDao()
                        val current = dao.find(rec.id)
                        if (current != null &&
                            current.status == Recording.SCHEDULED &&
                            current.startMs == rec.startMs &&
                            current.endMs == rec.endMs &&
                            current.prePaddingMinutes == rec.prePaddingMinutes &&
                            current.postPaddingMinutes == rec.postPaddingMinutes
                        ) {
                            val restored = dao.updateScheduledWindow(
                                id = rec.id,
                                startMs = outcome.previous.startMs,
                                endMs = outcome.previous.endMs,
                                prePad = outcome.previous.prePaddingMinutes,
                                postPad = outcome.previous.postPaddingMinutes,
                            )
                            rolledBackRow = (restored == 1)
                            if (rolledBackRow) {
                                rollbackAppliedTrimRowsInTx(dao, outcome.appliedTrims)
                            }
                        }
                    }
                }
            }
        }
        if (rolledBackRow) {
            restoreOwnFallback(rec.id, outcome.previousOwnFallback, outcome.wroteOwnFallback)
            if (outcome.startChanged) {
                if (mainTaskRegistered) {
                    runCatching { scheduler.deleteRecordingTask(rec.id) }
                }
                DvrSchedulePlanner.rearmOriginalWindowTasks(
                    scheduler = scheduler,
                    originals = listOf(outcome.previous),
                    allowLoopback = allowLoopback,
                    deleteBeforeRearm = false,
                )
            }
            if (rescheduledTrims.isNotEmpty()) {
                DvrSchedulePlanner.rearmOriginalWindowTasks(
                    scheduler = scheduler,
                    originals = rescheduledTrims.asReversed().map { it.previous },
                    allowLoopback = allowLoopback,
                    deleteBeforeRearm = true,
                )
            }
        }
        return rolledBackRow
    }

    private fun rollbackCreated(
        db: DialbirdDatabase,
        outcome: ScheduleOutcome.Created,
        mainTaskRegistered: Boolean,
        rescheduledTrims: List<AppliedTrimRecord>,
    ): Boolean {
        val rec = outcome.recording
        var rolledBackCreated = false
        DvrSchedulePlanner.withScheduleInProgress(rec.id) {
            runCatching {
                runBlocking {
                    db.runInWriteTransaction {
                        val dao = db.recordingDao()
                        val current = dao.find(rec.id)
                        if (current != null &&
                            current.status == Recording.SCHEDULED &&
                            current.channelId == rec.channelId &&
                            current.startMs == rec.startMs &&
                            current.endMs == rec.endMs &&
                            current.prePaddingMinutes == rec.prePaddingMinutes &&
                            current.postPaddingMinutes == rec.postPaddingMinutes
                        ) {
                            val markedFailed = dao.transitionWithCode(
                                id = rec.id,
                                expected = Recording.SCHEDULED,
                                next = Recording.FAILED,
                                detail = "", // D-45: transient row, deleted below in this same transaction
                                detailCode = RecordingDetailCodes.STREAM_ERROR,
                            )
                            if (markedFailed == 1) {
                                rolledBackCreated = (dao.deleteIdle(rec.id) == 1)
                            }
                            if (rolledBackCreated) {
                                outcome.previousOwnIdleRow?.let { prevOwn ->
                                    if (dao.find(prevOwn.id) == null) {
                                        dao.upsert(prevOwn)
                                    }
                                }
                                outcome.replacedSlotOccupant?.let { occupant ->
                                    if (dao.find(occupant.id) == null) {
                                        dao.upsert(occupant)
                                    }
                                }
                                rollbackAppliedTrimRowsInTx(dao, outcome.appliedTrims)
                            }
                        }
                    }
                }
            }
        }
        if (rolledBackCreated) {
            if (mainTaskRegistered) {
                runCatching { scheduler.deleteRecordingTask(rec.id) }
            }
            restoreOwnFallback(rec.id, outcome.previousOwnFallback, outcome.wroteOwnFallback)
            if (rescheduledTrims.isNotEmpty()) {
                DvrSchedulePlanner.rearmOriginalWindowTasks(
                    scheduler = scheduler,
                    originals = rescheduledTrims.asReversed().map { it.previous },
                    allowLoopback = allowLoopback,
                    deleteBeforeRearm = true,
                )
            }
        }
        return rolledBackCreated
    }

    private suspend fun rollbackAppliedTrimRowsInTx(
        dao: RecordingDao,
        trims: List<AppliedTrimRecord>,
    ) {
        for (trim in trims) {
            val current = dao.find(trim.updated.id)
            if (current != null &&
                current.status == Recording.SCHEDULED &&
                current.startMs == trim.updated.startMs &&
                current.endMs == trim.updated.endMs &&
                current.prePaddingMinutes == trim.updated.prePaddingMinutes &&
                current.postPaddingMinutes == trim.updated.postPaddingMinutes
            ) {
                dao.updateScheduledWindow(
                    id = trim.updated.id,
                    startMs = trim.previous.startMs,
                    endMs = trim.previous.endMs,
                    prePad = trim.previous.prePaddingMinutes,
                    postPad = trim.previous.postPaddingMinutes,
                )
            }
        }
    }

    private suspend fun resolveCompanionChannel(
        db: DialbirdDatabase,
        body: CompanionScheduleRequest,
        direct: ChannelEntity?,
    ): ChannelEntity? {
        val channelDao = db.channelDao()
        val feed = body.feedKey.trim()
        if (feed.isNotEmpty()) {
            if (direct != null && ChannelFeedKeys.isBookedChannel(direct, body.channelId, body.sourceId, feed)) return direct
            // A recycled id must never outrank the stable feed, even with a supplied fallback URL.
            val matches = channelDao.getAllEnabledChannels().filter {
                it.canonicalKey == feed || ChannelFeedKeys.previousCanonicalKey(it) == feed
            }
            val preferred = matches.filter { it.sourceId == body.sourceId }.ifEmpty { matches }
            return preferred.firstOrNull()?.takeIf {
                preferred.distinctBy { row -> row.canonicalKey.ifBlank { row.channelId } }.size == 1
            }
        }
        if (direct != null && direct.sourceId == body.sourceId &&
            (body.tvgId.isBlank() || direct.tvgId.equals(body.tvgId.trim(), ignoreCase = true)) &&
            (body.channelTitle.isBlank() || companionTitlesMatch(direct.title, body.channelTitle))
        ) return direct
        val tvg = body.tvgId.trim().lowercase(Locale.ROOT)
        if (tvg.isNotEmpty()) {
            channelDao.getFirstEnabledByTvgIdLower(tvg)?.let { return it }
        }
        val title = body.channelTitle.trim()
        if (title.isEmpty()) return null
        val enabled = channelDao.getAllEnabledChannels()
        if (enabled.isEmpty()) return null
        val exact = enabled.filter { it.title.trim().equals(title, ignoreCase = true) }
        if (exact.isNotEmpty()) {
            val preferred = exact.filter { it.sourceId == body.sourceId }.ifEmpty { exact }
            // Source priority breaks ties only among copies of the same feed.
            return preferred.first().takeIf {
                preferred.distinctBy { row -> row.canonicalKey.ifBlank { row.channelId } }.size == 1
            }
        }
        val norm = normalizeTitle(title)
        if (norm.isNotEmpty()) {
            val fuzzy = enabled.filter { normalizeTitle(it.title) == norm }
            // M99: Reject ambiguous fuzzy matches so a schedule never silently binds to the wrong channel.
            if (fuzzy.isNotEmpty() && fuzzy.distinctBy { it.canonicalKey.ifBlank { it.channelId } }.size == 1) {
                return fuzzy.first()
            }
        }
        return null
    }

    private fun companionTitlesMatch(existingTitle: String, incomingTitle: String): Boolean {
        val normExisting = normalizeTitle(existingTitle)
        val normIncoming = normalizeTitle(incomingTitle)
        return if (normExisting.isNotEmpty() && normIncoming.isNotEmpty()) {
            normExisting == normIncoming
        } else {
            existingTitle == incomingTitle
        }
    }

    private fun isCompatibleSchedule(
        existing: Recording,
        resolvedChannelId: String,
        body: CompanionScheduleRequest,
        effectiveStartMs: Long,
        effectiveEndMs: Long,
    ): Boolean {
        if (existing.channelId != resolvedChannelId) return false
        if (existing.startMs != effectiveStartMs) return false
        if (existing.endMs != effectiveEndMs) return false
        val existingTitle = normalizeTitle(existing.title)
        val incomingTitle = normalizeTitle(body.title)
        if (existingTitle.isNotEmpty() && incomingTitle.isNotEmpty() && existingTitle != incomingTitle) {
            return false
        }
        return true
    }

    private fun waitForRecordingLockRelease(recordingId: String, timeoutMs: Long = ACTIVE_STOP_WAIT_MS): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)) {
            if (System.currentTimeMillis() >= deadline) return false
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return !WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)
            }
        }
        return true
    }

    private fun stopActiveAndFinalizeForCancel(
        dao: RecordingDao,
        id: String,
        output: OutputStream,
    ): Boolean {
        WindowsDvrExecutor.stopCaptureById(id, WindowsDvrExecutor.CaptureStopReason.USER_STOP)
        // Signal out-of-process capture watcher without prematurely downgrading ACTIVE -> PARTIAL.
        runBlocking {
            dao.transitionWithCode(
                id = id,
                expected = Recording.ACTIVE,
                next = Recording.ACTIVE,
                detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                detailCode = RecordingDetailCodes.STOPPED_BY_USER,
            )
        }
        if (!waitForRecordingLockRelease(id)) {
            CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording capture is still stopping")
            return false
        }
        val afterStop = runBlocking { dao.find(id) } ?: run {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording not found")
            return false
        }
        if (afterStop.status == Recording.ACTIVE) {
            val hasMedia = WindowsRecordingStorage.hasLocalMediaParts(afterStop, paths, prefs) ||
                !afterStop.smbRelativePath.isNullOrBlank()
            val nextStatus = if (hasMedia) Recording.PARTIAL else Recording.FAILED
            val finalized = runBlocking {
                dao.transitionWithCode(
                    id = id,
                    expected = Recording.ACTIVE,
                    next = nextStatus,
                    detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                    detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                )
            }
            if (finalized == 0) {
                val latest = runBlocking { dao.find(id) }
                if (latest == null) {
                    CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording not found")
                    return false
                }
                if (latest.status == Recording.ACTIVE || latest.status == Recording.DELETING) {
                    CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording capture state changed concurrently")
                    return false
                }
            }
        } else if (afterStop.status == Recording.DELETING) {
            CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording is currently being deleted")
            return false
        }
        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
        return true
    }

    fun handleCancel(id: String, output: OutputStream) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Invalid recording id")
            return
        }
        val db = getDatabase()
        val dao = db.recordingDao()
        val existing = runBlocking { dao.find(id) } ?: run {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording not found")
            return
        }
        if (!canAccessRecording(db, existing, true, output)) return
        when (existing.status) {
            Recording.SCHEDULED -> {
                var needsActiveCancel = false
                synchronized(scheduleLock) {
                    val cancelled = runBlocking {
                        dao.transitionWithCode(
                            id = id,
                            expected = Recording.SCHEDULED,
                            next = Recording.FAILED,
                            detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                            detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                        )
                    }
                    if (cancelled > 0) {
                        if (scheduleWindowsTasks) {
                            scheduler.deleteRecordingTask(id)
                        }
                        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
                    } else {
                        val current = runBlocking { dao.find(id) } ?: run {
                            CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording not found")
                            return@handleCancel
                        }
                        when (current.status) {
                            Recording.ACTIVE -> needsActiveCancel = true
                            Recording.DELETING -> {
                                CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording is currently being deleted")
                                return@handleCancel
                            }
                            Recording.SCHEDULED -> {
                                val retryCancelled = runBlocking {
                                    dao.transitionWithCode(
                                        id = id,
                                        expected = Recording.SCHEDULED,
                                        next = Recording.FAILED,
                                        detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                                        detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                                    )
                                }
                                if (retryCancelled == 0) {
                                    CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording state changed concurrently")
                                    return@handleCancel
                                }
                                if (scheduleWindowsTasks) {
                                    scheduler.deleteRecordingTask(id)
                                }
                                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
                            }
                            else -> {
                                if (scheduleWindowsTasks) {
                                    scheduler.deleteRecordingTask(id)
                                }
                                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
                            }
                        }
                    }
                }
                if (needsActiveCancel) {
                    if (!stopActiveAndFinalizeForCancel(dao, id, output)) return
                    if (scheduleWindowsTasks) {
                        scheduler.deleteRecordingTask(id)
                    }
                }
            }
            Recording.ACTIVE -> {
                if (!stopActiveAndFinalizeForCancel(dao, id, output)) return
                if (scheduleWindowsTasks) {
                    scheduler.deleteRecordingTask(id)
                }
            }
            Recording.DELETING -> {
                CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording is currently being deleted")
                return
            }
            else -> {
                if (scheduleWindowsTasks) {
                    scheduler.deleteRecordingTask(id)
                }
                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
            }
        }
        invalidateNasLeadCache(id)
        CompanionHttpCodec.writeJsonResponse(
            output,
            200,
            json.encodeToString(CompanionActionDto.serializer(), CompanionActionDto(ok = true, id = id)),
        )
    }

    fun handleDelete(id: String, rowOnly: Boolean, output: OutputStream) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Invalid recording id")
            return
        }
        if (!deletingIds.add(id)) {
            CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording is currently being deleted")
            return
        }
        try {
            val db = getDatabase()
            val dao = db.recordingDao()
            val existing = runBlocking { dao.find(id) } ?: run {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording not found")
                return
            }
            if (!canAccessRecording(db, existing, true, output)) return
            val shared = existing.sourceId == Recording.NAS_SHARED_SOURCE_ID
            val expiryCutoff = nowMsProvider() - SmbSharedDvrIndex.STALE_ACTIVE_GRACE_MS
            if (shared && existing.status == Recording.ACTIVE && existing.endMs !in 1L until expiryCutoff) {
                CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording is active on another device")
                return
            }
            if (!shared && existing.status == Recording.ACTIVE) {
                WindowsDvrExecutor.stopCaptureById(id, WindowsDvrExecutor.CaptureStopReason.USER_STOP)
                runBlocking {
                    dao.transitionWithCode(
                        id = id,
                        expected = Recording.ACTIVE,
                        next = Recording.ACTIVE,
                        detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                        detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                    )
                }
                if (!waitForRecordingLockRelease(id)) {
                    CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording capture is still stopping")
                    return
                }
            }

            // Acquire the cross-process recording lock so GUI and daemon deletes are strictly mutually exclusive
            // and never race an active capture or crash-recovery pass.
            val recordingLock = WindowsRecordingStorage.tryAcquireRecordingLock(paths, id) ?: run {
                CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording is currently active or being deleted")
                return
            }
            try {
                if (!shared && existing.status == Recording.ACTIVE) {
                    // If no executor finalized the row (e.g. test/orphaned ACTIVE row), transition before claiming DELETING.
                    runBlocking {
                        val postLock = dao.find(id)
                        if (postLock != null && postLock.status == Recording.ACTIVE) {
                            dao.transitionWithCode(
                                id = id,
                                expected = Recording.ACTIVE,
                                next = Recording.PARTIAL,
                                detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                                detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                            )
                        }
                    }
                }

                var priorStatus: String? = null
                var claimedRow: Recording? = null
                val claimed = runBlocking {
                    db.runInWriteTransaction {
                        val fresh = dao.find(id) ?: return@runInWriteTransaction 0
                        priorStatus = fresh.status
                        claimedRow = fresh
                        when {
                            // Holding the OS recording lock proves no other process is deleting or capturing
                            // this recording, so an existing DELETING row is a crashed prior delete safe to finish.
                            fresh.status == Recording.DELETING -> 1
                            fresh.sourceId == Recording.NAS_SHARED_SOURCE_ID && fresh.status == Recording.ACTIVE &&
                                fresh.endMs in 1L until expiryCutoff -> dao.claimDeletingExpiredSharedNas(id)
                            else -> dao.claimDeleting(id)
                        }
                    }
                }
                if (claimed == 0 || claimedRow == null) {
                    val stillExists = runBlocking { dao.find(id) } != null
                    if (!stillExists) {
                        CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording not found")
                    } else {
                        CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording busy")
                    }
                    return
                }

                val current = claimedRow!!
                val restoreStatus = priorStatus
                val rollbackStatus = restoreStatus?.takeUnless { it == Recording.DELETING } ?: Recording.PARTIAL
                try {
                    val smbRel = current.smbRelativePath?.takeIf { it.isNotBlank() }
                    if (smbRel != null && !rowOnly) {
                        val smbCfg: SmbDvrConfig = creds.getSmbDvrConfig()
                        if (!smbCfg.isConfigured) {
                            runBlocking { dao.releaseDeleting(id, rollbackStatus) }
                            CompanionHttpCodec.writeErrorJson(json, output, 409, "SMB NAS storage is not configured")
                            return
                        }
                        val currentTarget = SmbRecordingStorage.computeTargetId(smbCfg)
                        if (!current.matchesSmbConfig(smbCfg)) {
                            runBlocking { dao.releaseDeleting(id, rollbackStatus) }
                            CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording belongs to a different NAS share")
                            return
                        }
                        when (val delRes = SmbRecordingStorage.deleteRecordingResult(smbCfg, smbRel)) {
                            is SmbDeleteResult.Deleted, is SmbDeleteResult.NotFound -> {
                                if (!SmbSharedDvrIndex.removeRecording(smbCfg, id)) {
                                    val entry = PendingNasManifestRemoval(currentTarget.orEmpty(), smbCfg.subdir, id)
                                    paths.updatePendingNasRemovals { lines -> (lines + entry.encode()).distinct() }
                                }
                            }
                            is SmbDeleteResult.Failed -> {
                                runBlocking { dao.releaseDeleting(id, rollbackStatus) }
                                CompanionHttpCodec.writeErrorJson(json, output, 502, "Failed to delete SMB recording: ${delRes.reason}")
                                return
                            }
                        }
                    }

                    if (!rowOnly) {
                        val localDeleted = WindowsRecordingStorage.deleteLocalMediaResult(current, paths, prefs)
                        if (!localDeleted) {
                            runBlocking { dao.releaseDeleting(id, rollbackStatus) }
                            CompanionHttpCodec.writeErrorJson(json, output, 500, "Failed to delete local recording media")
                            return
                        }
                    }
                    if (scheduleWindowsTasks) {
                        runCatching { scheduler.deleteRecordingTask(id) }
                    }
                    WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
                    WindowsRecordingStorage.invalidateCachedLocalMediaBytes(id)
                    invalidateNasLeadCache(id)
                    val shouldDismiss = (restoreStatus == Recording.SCHEDULED ||
                        (restoreStatus == Recording.FAILED && current.detailCode == RecordingDetailCodes.STOPPED_BY_USER)) &&
                        current.endMs > nowMsProvider()
                    val deletedRows = runBlocking {
                        if (shared) {
                            dao.deleteClaimedSharedIndexRow(id)
                        } else if (shouldDismiss) {
                            dao.dismissClaimedScheduled(id)
                        } else {
                            dao.deleteIdle(id)
                        }
                    }
                    if (deletedRows == 0 && runBlocking { dao.find(id) } != null) {
                        runCatching { runBlocking { dao.releaseDeleting(id, rollbackStatus) } }
                        CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording became active during delete")
                        return
                    }
                    CompanionHttpCodec.writeJsonResponse(
                        output,
                        200,
                        json.encodeToString(CompanionActionDto.serializer(), CompanionActionDto(ok = true, id = id)),
                    )
                } catch (t: Throwable) {
                    runCatching { runBlocking { dao.releaseDeleting(id, rollbackStatus) } }
                    throw t
                }
            } finally {
                runCatching { recordingLock.close() }
                WindowsRecordingStorage.deleteRecordingLockIfIdle(paths, id)
            }
        } finally {
            deletingIds.remove(id)
        }
    }

    companion object {
        private const val ACTIVE_STOP_WAIT_MS = 5_000L
        internal const val DEFAULT_NAS_LEAD_CACHE_TTL_MS = 60_000L
        private const val MAX_NAS_LEAD_CACHE_ENTRIES = 512
        private val ACTIVE_OR_PENDING_STATUSES = setOf(Recording.ACTIVE, Recording.SCHEDULED, Recording.DELETING)
        private val PROTECTED_SAVED_STATUSES = setOf(Recording.COMPLETE, Recording.PARTIAL)
        private val NON_REPLACEABLE_STATUSES = ACTIVE_OR_PENDING_STATUSES + PROTECTED_SAVED_STATUSES
        private fun normalizeTitle(raw: String): String =
            DvrStreamRequestResolver.normalizeChannelTitle(raw)
    }
}
