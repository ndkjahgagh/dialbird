package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.dialbird.app.data.platformFileSystem
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.concurrent.Volatile

enum class GuideHealthStatus {
    IMPORTING_GUIDE,
    NO_GUIDE_CONFIGURED,
    GUIDE_STALE,
    NO_CHANNELS_MATCHED,
    HEALTHY,
}

@Serializable
data class SourceGuideHealthEntry(
    val sourceId: String,
    val sourceName: String = "",
    val lastPlaylistSyncEpochSec: Long = 0L,
    val lastPlaylistError: String = "",
    val lastGuideAttemptEpochSec: Long = 0L,
    val lastGuideSuccessEpochSec: Long = 0L,
    val lastGuideError: String = "",
    val epgConfigured: Boolean = false,
    val programsParsedRaw: Int = 0,
    val programsUnmatchedChannel: Int = 0,
    val programsKept: Int = 0,
    val emptyFeedReturned: Boolean = false,
    val lastHealthyChannelCount: Int = 0,
    val updatedAtMs: Long = 0L,
    /** M184: Epoch seconds of the most recent sync attempt (success or failure) for failure backoff. */
    val lastAttemptEpochSec: Long = 0L,
    /** M184: Consecutive failure streak count for exponential backoff; reset to 0 on success. */
    val consecutiveFailures: Int = 0,
    val consecutiveGuideFailures: Int = 0,
    /** v3.6.0: Latest `epg_programs.endEpochSec` seen for this source (frozen horizon detection). */
    val maxProgramEndEpochSec: Long = 0L,
    /** v3.6.0: Last sync epoch seconds at which `maxProgramEndEpochSec` strictly increased. */
    val lastHorizonAdvanceEpochSec: Long = 0L,
    /** Entries in a much shorter playlist that was held back. A second one of this size is accepted. */
    val heldReadCount: Int = 0,
    /** A6: Visible channels in this source that currently have programmes from any enabled feed (-1 = unknown). */
    val matchedChannels: Int = -1,
    /** A6: Total visible channels in this source at the time [matchedChannels] was counted (-1 = unknown). */
    val guideChannels: Int = -1,
    /** A6: Standby channels in this source merged into another provider (-1 = unknown). */
    val mergedChannels: Int = -1,
    /** A9: Suggested EPG offset (minutes, non-zero only when >=50 shared ids & >=80% agreement & >=2 agreeing peers). */
    val suggestedEpgOffsetMinutes: Int = 0,
    /** A9: Suggested EPG offset (minutes) dismissed by the user; suppressed until the suggestion changes. */
    val dismissedSuggestedEpgOffsetMinutes: Int = 0,
)

data class GuideHealthSummary(
    val status: GuideHealthStatus = GuideHealthStatus.HEALTHY,
    val latestPlaylistSyncEpochSec: Long = 0L,
    val latestGuideSyncEpochSec: Long = 0L,
    val totalGuideProgramsKept: Int = 0,
    val affectedSourceNames: List<String> = emptyList(),
    val errorSummary: String = "",
    val sourceErrorLines: List<String> = emptyList(),
    val hasPlaylistSyncError: Boolean = false,
    val shouldShowBanner: Boolean = false,
    val horizonFrozen: Boolean = false,
)

/**
 * Pure TV Guide health classifier turning existing sync telemetry into clear explanations
 * (`Importing guide`, `No guide configured`, `Guide is stale`, `Guide loaded, but no channels matched`)
 * while preserving separate playlist vs. guide refresh timestamps without changing Room schema v8.
 */
object GuideHealthPolicy {

    const val STALE_AGE_SEC: Long = 24L * 3600L
    const val FROZEN_HORIZON_SEC: Long = 48L * 3600L

    /** A guide that still reaches this far is fine, even if its provider adds new days only once a week. */
    const val HEALTHY_HORIZON_SEC: Long = 62L * 3600L

    fun isHorizonFrozen(
        entry: SourceGuideHealthEntry?,
        nowEpochSec: Long = Clock.System.now().toEpochMilliseconds() / 1000L,
    ): Boolean {
        if (entry == null || !entry.epgConfigured || entry.programsKept <= 0) return false
        if (entry.maxProgramEndEpochSec <= 0L) return false
        if (entry.maxProgramEndEpochSec <= nowEpochSec) return true
        return entry.lastHorizonAdvanceEpochSec > 0L &&
            nowEpochSec > entry.lastHorizonAdvanceEpochSec &&
            (nowEpochSec - entry.lastHorizonAdvanceEpochSec) >= FROZEN_HORIZON_SEC
    }

    fun evaluate(
        enabledSources: List<PlaylistSourceEntity>,
        entriesBySourceId: Map<String, SourceGuideHealthEntry>,
        extraEpgSources: List<ExtraEpgSourceEntity>,
        totalVisibleChannels: Int,
        totalGuidePrograms: Int,
        isSyncing: Boolean,
        nowEpochSec: Long = Clock.System.now().toEpochMilliseconds() / 1000L,
    ): GuideHealthSummary {
        if (enabledSources.isEmpty()) {
            return GuideHealthSummary(
                status = GuideHealthStatus.HEALTHY,
                totalGuideProgramsKept = totalGuidePrograms,
                shouldShowBanner = false,
            )
        }
        if (totalVisibleChannels <= 0) {
            val playlistErrorSources = enabledSources.filter { src ->
                val pErr = entriesBySourceId[src.id]?.lastPlaylistError?.trim().orEmpty()
                pErr.isNotEmpty() || src.lastSyncError.isNotBlank()
            }
            val extraErrorSources = extraEpgSources.filter { it.enabled && !it.lastError.isNullOrBlank() }
            if (!isSyncing && (playlistErrorSources.isNotEmpty() || extraErrorSources.isNotEmpty())) {
                fun effectiveSrcErr(src: PlaylistSourceEntity): String =
                    entriesBySourceId[src.id]?.lastPlaylistError?.trim()?.takeIf { it.isNotEmpty() }
                        ?: src.lastSyncError
                val errorLines = playlistErrorSources.map { "${it.name}: ${effectiveSrcErr(it)}" } +
                    extraErrorSources.map { "${it.name}: ${it.lastError.orEmpty()}" }
                val rawFirstErr = playlistErrorSources.firstOrNull()?.let(::effectiveSrcErr)
                    ?: extraErrorSources.firstOrNull()?.lastError.orEmpty()
                return GuideHealthSummary(
                    status = GuideHealthStatus.GUIDE_STALE,
                    totalGuideProgramsKept = totalGuidePrograms,
                    affectedSourceNames = (playlistErrorSources.map { it.name } + extraErrorSources.map { it.name }).distinct(),
                    errorSummary = if (enabledSources.size == 1 && extraErrorSources.isEmpty()) rawFirstErr else errorLines.joinToString(" · ").ifEmpty { rawFirstErr },
                    sourceErrorLines = errorLines,
                    hasPlaylistSyncError = playlistErrorSources.isNotEmpty(),
                    shouldShowBanner = true,
                )
            }
            return GuideHealthSummary(
                status = GuideHealthStatus.HEALTHY,
                totalGuideProgramsKept = totalGuidePrograms,
                shouldShowBanner = false,
            )
        }

        val relevantEntries = enabledSources.mapNotNull { src -> entriesBySourceId[src.id] }
        val latestPlaylistSec = maxOf(
            relevantEntries.maxOfOrNull { it.lastPlaylistSyncEpochSec } ?: 0L,
            enabledSources.maxOfOrNull { it.lastSyncEpochSec } ?: 0L,
        )
        val latestGuideSuccessSec = maxOf(
            relevantEntries.maxOfOrNull { it.lastGuideSuccessEpochSec } ?: 0L,
            enabledSources.filter { it.lastSyncEpgCount > 0 }.maxOfOrNull { it.lastSyncEpochSec } ?: 0L,
        )
        val latestGuideAttemptSec = maxOf(
            relevantEntries.maxOfOrNull { maxOf(it.lastGuideAttemptEpochSec, it.lastGuideSuccessEpochSec) } ?: 0L,
            latestGuideSuccessSec,
        )
        val livePrograms = totalGuidePrograms.coerceAtLeast(0)
        val totalMatchedKept = if (isSyncing) {
            maxOf(livePrograms, relevantEntries.sumOf { it.programsKept.coerceAtLeast(0) })
        } else {
            livePrograms
        }

        if (isSyncing) {
            return GuideHealthSummary(
                status = GuideHealthStatus.IMPORTING_GUIDE,
                latestPlaylistSyncEpochSec = latestPlaylistSec,
                latestGuideSyncEpochSec = latestGuideAttemptSec,
                totalGuideProgramsKept = totalMatchedKept,
                shouldShowBanner = true,
            )
        }

        val extraHasSuccess = extraEpgSources.any { it.enabled && it.lastError.isNullOrBlank() && it.programCount > 0 }
        val extraHasError = extraEpgSources.filter { it.enabled && !it.lastError.isNullOrBlank() }

        val unmatchedSources = enabledSources.filter { src ->
            val e = entriesBySourceId[src.id]
            e != null && e.programsParsedRaw > 0 && e.programsKept == 0
        }
        fun combinedSourceError(src: PlaylistSourceEntity): String? {
            val e = entriesBySourceId[src.id]
            val pErr = e?.lastPlaylistError?.trim().orEmpty()
            val gErr = e?.lastGuideError?.trim().orEmpty()
            if (pErr.isNotEmpty() || gErr.isNotEmpty()) {
                return listOf(pErr, gErr)
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .joinToString(" · ")
            }
            return src.lastSyncError.trim().takeIf { it.isNotEmpty() }
        }
        val failingOrStale = enabledSources.filter { src ->
            val e = entriesBySourceId[src.id]
            val err = combinedSourceError(src)
            val lastOk = e?.lastGuideSuccessEpochSec?.takeIf { it > 0L } ?: src.lastSyncEpochSec.takeIf { src.lastSyncEpgCount > 0 && it > 0L } ?: 0L
            err != null || (lastOk > 0L && nowEpochSec > lastOk && (nowEpochSec - lastOk) >= STALE_AGE_SEC)
        }

        if (failingOrStale.isNotEmpty() || (extraHasError.isNotEmpty() && totalMatchedKept == 0)) {
            val names = (failingOrStale.map { it.name } + extraHasError.map { it.name }).distinct()
            val errorLines = buildList {
                for (src in failingOrStale) {
                    val err = combinedSourceError(src)
                    if (err != null) add("${src.name}: $err")
                }
                for (extra in extraHasError) {
                    add("${extra.name}: ${extra.lastError.orEmpty()}")
                }
            }
            val rawErrMsg = failingOrStale.firstNotNullOfOrNull(::combinedSourceError)
                ?: extraHasError.firstOrNull()?.lastError.orEmpty()
            val formattedSummary = if (enabledSources.size == 1 && extraHasError.isEmpty()) {
                rawErrMsg
            } else {
                errorLines.joinToString(" · ").ifEmpty { rawErrMsg }
            }
            val hasPlaylistErr = failingOrStale.any { src ->
                val pErr = entriesBySourceId[src.id]?.lastPlaylistError?.trim().orEmpty()
                // A6: Use lastSyncReadCount when populated so a fully-merged source is never marked failed.
                val noChannelsRead = src.lastSyncReadCount == 0 || (src.lastSyncReadCount < 0 && src.lastSyncChannelCount == 0)
                pErr.isNotEmpty() || (noChannelsRead && src.lastSyncError.isNotBlank())
            }
            return GuideHealthSummary(
                status = GuideHealthStatus.GUIDE_STALE,
                latestPlaylistSyncEpochSec = latestPlaylistSec,
                latestGuideSyncEpochSec = latestGuideSuccessSec.takeIf { it > 0L } ?: latestGuideAttemptSec,
                totalGuideProgramsKept = totalMatchedKept,
                affectedSourceNames = names,
                errorSummary = formattedSummary,
                sourceErrorLines = errorLines,
                hasPlaylistSyncError = hasPlaylistErr,
                shouldShowBanner = true,
            )
        }

        if (totalMatchedKept == 0) {
            if (unmatchedSources.isNotEmpty()) {
                return GuideHealthSummary(
                    status = GuideHealthStatus.NO_CHANNELS_MATCHED,
                    latestPlaylistSyncEpochSec = latestPlaylistSec,
                    latestGuideSyncEpochSec = latestGuideAttemptSec,
                    totalGuideProgramsKept = 0,
                    affectedSourceNames = unmatchedSources.map { it.name },
                    shouldShowBanner = true,
                )
            }
            if (!extraHasSuccess) {
                val allHaveEntries = enabledSources.all { entriesBySourceId.containsKey(it.id) }
                val anyConfigured = enabledSources.any { entriesBySourceId[it.id]?.epgConfigured == true } ||
                    extraEpgSources.any { it.enabled }
                val anyEmptyFeed = enabledSources.any { entriesBySourceId[it.id]?.emptyFeedReturned == true }
                if (allHaveEntries && (!anyConfigured || anyEmptyFeed)) {
                    return GuideHealthSummary(
                        status = GuideHealthStatus.NO_GUIDE_CONFIGURED,
                        latestPlaylistSyncEpochSec = latestPlaylistSec,
                        latestGuideSyncEpochSec = latestGuideSuccessSec,
                        totalGuideProgramsKept = 0,
                        shouldShowBanner = true,
                    )
                }
                if (!allHaveEntries && enabledSources.all { it.lastSyncEpochSec > 0L && it.lastSyncEpgCount == 0 }) {
                    return GuideHealthSummary(
                        status = GuideHealthStatus.NO_GUIDE_CONFIGURED,
                        latestPlaylistSyncEpochSec = latestPlaylistSec,
                        latestGuideSyncEpochSec = latestGuideSuccessSec,
                        totalGuideProgramsKept = 0,
                        shouldShowBanner = true,
                    )
                }
            }
            if (latestGuideSuccessSec > 0L || extraHasSuccess) {
                return GuideHealthSummary(
                    status = GuideHealthStatus.GUIDE_STALE,
                    latestPlaylistSyncEpochSec = latestPlaylistSec,
                    latestGuideSyncEpochSec = latestGuideSuccessSec.takeIf { it > 0L } ?: latestGuideAttemptSec,
                    totalGuideProgramsKept = 0,
                    affectedSourceNames = enabledSources.map { it.name },
                    shouldShowBanner = true,
                )
            }
        }

        val frozenSources = enabledSources.filter { src ->
            isHorizonFrozen(entriesBySourceId[src.id], nowEpochSec)
        }
        if (frozenSources.isNotEmpty()) {
            val frozenNames = frozenSources.map { it.name }.distinct()
            return GuideHealthSummary(
                status = GuideHealthStatus.GUIDE_STALE,
                latestPlaylistSyncEpochSec = latestPlaylistSec,
                latestGuideSyncEpochSec = latestGuideSuccessSec.takeIf { it > 0L } ?: latestGuideAttemptSec,
                totalGuideProgramsKept = totalMatchedKept,
                affectedSourceNames = frozenNames,
                shouldShowBanner = true,
                horizonFrozen = true,
            )
        }

        return GuideHealthSummary(
            status = GuideHealthStatus.HEALTHY,
            latestPlaylistSyncEpochSec = latestPlaylistSec,
            latestGuideSyncEpochSec = latestGuideSuccessSec.takeIf { it > 0L } ?: latestGuideAttemptSec,
            totalGuideProgramsKept = totalMatchedKept,
            shouldShowBanner = false,
        )
    }
}

/** Room-free JSON sidecar store persisting per-source Guide Health diagnostics cleanly on app filesDir. */
class GuideHealthStore(
    private val storagePath: Path? = null,
    private val fileSystem: FileSystem = platformFileSystem(),
) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = SynchronizedObject()
    private val entries = LinkedHashMap<String, SourceGuideHealthEntry>(16)

    @Volatile
    private var loaded = false

    private var lastLoadedSize: Long? = null
    private var lastLoadedModMs: Long? = null

    fun snapshot(): Map<String, SourceGuideHealthEntry> = synchronized(lock) {
        ensureLoadedLocked()
        entries.toMap()
    }

    fun recordPlaylistSync(
        sourceId: String,
        sourceName: String,
        syncEpochSec: Long,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        errorMessage: String = "",
    ) {
        if (sourceId.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[sourceId] ?: SourceGuideHealthEntry(sourceId = sourceId)
            val cleanErr = errorMessage.trim()
            entries[sourceId] = prev.copy(
                sourceName = sourceName.ifBlank { prev.sourceName },
                lastPlaylistSyncEpochSec = syncEpochSec,
                lastPlaylistError = cleanErr,
                updatedAtMs = nowMs,
                lastAttemptEpochSec = maxOf(prev.lastAttemptEpochSec, syncEpochSec),
                consecutiveFailures = if (cleanErr.isEmpty()) 0 else (prev.consecutiveFailures + 1).coerceAtMost(6),
                heldReadCount = 0,
            )
            trimLocked()
            persistLocked()
        }
    }

    fun recordHeldReadCount(sourceId: String, readCount: Int) = synchronized(lock) {
        ensureLoadedLocked()
        entries[sourceId] = (entries[sourceId] ?: SourceGuideHealthEntry(sourceId = sourceId)).copy(heldReadCount = readCount)
        trimLocked()
        persistLocked()
    }

    fun recordExtraGuideEnd(extraEpgId: String, endEpochSec: Long) {
        val key = extraEpgKey(extraEpgId) ?: return
        synchronized(lock) {
            ensureLoadedLocked()
            entries[key] = (entries[key] ?: SourceGuideHealthEntry(sourceId = key)).copy(maxProgramEndEpochSec = endEpochSec)
            trimLocked()
            persistLocked()
        }
    }

    fun recordPlaylistFailure(
        sourceId: String,
        sourceName: String,
        errorMessage: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        if (sourceId.isBlank()) return
        val attemptSec = (nowMs / 1000L).coerceAtLeast(1L)
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[sourceId] ?: SourceGuideHealthEntry(sourceId = sourceId)
            entries[sourceId] = prev.copy(
                sourceName = sourceName.ifBlank { prev.sourceName },
                lastPlaylistError = errorMessage.trim(),
                updatedAtMs = nowMs,
                lastAttemptEpochSec = maxOf(prev.lastAttemptEpochSec, attemptSec),
                consecutiveFailures = (prev.consecutiveFailures + 1).coerceAtMost(6),
            )
            trimLocked()
            persistLocked()
        }
    }

    fun recordGuideResult(
        sourceId: String,
        sourceName: String,
        attemptEpochSec: Long,
        succeeded: Boolean,
        epgConfigured: Boolean,
        programsParsedRaw: Int,
        programsUnmatchedChannel: Int,
        programsKept: Int,
        emptyFeedReturned: Boolean,
        errorMessage: String,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        maxProgramEndEpochSec: Long? = null,
        matchedChannels: Int = -1,
        guideChannels: Int = -1,
        mergedChannels: Int = -1,
    ) {
        if (sourceId.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[sourceId] ?: SourceGuideHealthEntry(sourceId = sourceId)
            val cleanErr = if (succeeded && errorMessage.isBlank()) "" else errorMessage.trim()
            val observedMax = maxProgramEndEpochSec?.takeIf { it > 0L }
            val nextMaxEnd = observedMax ?: prev.maxProgramEndEpochSec
            val nextAdvanceSec = when {
                observedMax == null -> prev.lastHorizonAdvanceEpochSec
                observedMax != prev.maxProgramEndEpochSec ||
                    observedMax >= attemptEpochSec + GuideHealthPolicy.HEALTHY_HORIZON_SEC -> attemptEpochSec
                prev.lastHorizonAdvanceEpochSec <= 0L && nextMaxEnd > 0L -> attemptEpochSec
                else -> prev.lastHorizonAdvanceEpochSec
            }
            entries[sourceId] = prev.copy(
                sourceName = sourceName.ifBlank { prev.sourceName },
                lastGuideAttemptEpochSec = attemptEpochSec,
                lastGuideSuccessEpochSec = if (succeeded && programsKept > 0) attemptEpochSec else prev.lastGuideSuccessEpochSec,
                lastGuideError = cleanErr,
                consecutiveGuideFailures = if (cleanErr.isEmpty()) 0 else (prev.consecutiveGuideFailures + 1).coerceAtMost(6),
                epgConfigured = epgConfigured,
                programsParsedRaw = programsParsedRaw,
                programsUnmatchedChannel = programsUnmatchedChannel,
                programsKept = programsKept,
                emptyFeedReturned = emptyFeedReturned,
                updatedAtMs = nowMs,
                lastAttemptEpochSec = if (prev.lastPlaylistError.isNotBlank()) prev.lastAttemptEpochSec else maxOf(prev.lastAttemptEpochSec, attemptEpochSec),
                consecutiveFailures = if (prev.lastPlaylistError.isNotBlank()) prev.consecutiveFailures
                    else if (cleanErr.isEmpty()) 0 else (prev.consecutiveFailures + 1).coerceAtMost(6),
                maxProgramEndEpochSec = nextMaxEnd,
                lastHorizonAdvanceEpochSec = nextAdvanceSec,
                matchedChannels = if (matchedChannels >= 0) matchedChannels else prev.matchedChannels,
                guideChannels = if (guideChannels >= 0) guideChannels else prev.guideChannels,
                mergedChannels = if (mergedChannels >= 0) mergedChannels else prev.mergedChannels,
            )
            trimLocked()
            persistLocked()
        }
    }

    /** A9: Persist or clear the suggested EPG offset (minutes) without touching user settings. */
    fun recordSuggestedOffset(sourceId: String, suggestedMinutes: Int) {
        if (sourceId.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[sourceId] ?: SourceGuideHealthEntry(sourceId = sourceId)
            if (suggestedMinutes != 0 && prev.dismissedSuggestedEpgOffsetMinutes == suggestedMinutes) {
                if (prev.suggestedEpgOffsetMinutes == 0) return
                entries[sourceId] = prev.copy(suggestedEpgOffsetMinutes = 0)
                trimLocked()
                persistLocked()
                return
            }
            val nextDismissed = if (suggestedMinutes == 0 || prev.dismissedSuggestedEpgOffsetMinutes != suggestedMinutes) {
                0
            } else {
                prev.dismissedSuggestedEpgOffsetMinutes
            }
            if (prev.suggestedEpgOffsetMinutes == suggestedMinutes &&
                prev.dismissedSuggestedEpgOffsetMinutes == nextDismissed
            ) return
            entries[sourceId] = prev.copy(
                suggestedEpgOffsetMinutes = suggestedMinutes,
                dismissedSuggestedEpgOffsetMinutes = nextDismissed,
            )
            trimLocked()
            persistLocked()
        }
    }

    /** A9: Dismiss the active suggested EPG offset so unchanged refreshes keep it hidden. */
    fun dismissSuggestedOffset(sourceId: String) {
        if (sourceId.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[sourceId] ?: return
            if (prev.suggestedEpgOffsetMinutes == 0) return
            entries[sourceId] = prev.copy(
                dismissedSuggestedEpgOffsetMinutes = prev.suggestedEpgOffsetMinutes,
                suggestedEpgOffsetMinutes = 0,
            )
            trimLocked()
            persistLocked()
        }
    }

    /** M184: Records an extra-EPG source sync attempt/outcome for failure backoff without schema changes. */
    fun recordExtraEpgOutcome(
        extraEpgId: String,
        sourceName: String,
        attemptEpochSec: Long,
        errorMessage: String?,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        val key = extraEpgKey(extraEpgId) ?: return
        val cleanErr = errorMessage?.trim().orEmpty()
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[key] ?: SourceGuideHealthEntry(sourceId = key)
            entries[key] = prev.copy(
                sourceName = sourceName.ifBlank { prev.sourceName },
                lastGuideAttemptEpochSec = attemptEpochSec,
                lastGuideSuccessEpochSec = if (cleanErr.isEmpty()) attemptEpochSec else prev.lastGuideSuccessEpochSec,
                lastGuideError = cleanErr,
                consecutiveGuideFailures = if (cleanErr.isEmpty()) 0 else (prev.consecutiveGuideFailures + 1).coerceAtMost(6),
                updatedAtMs = nowMs,
                lastAttemptEpochSec = maxOf(prev.lastAttemptEpochSec, attemptEpochSec),
                consecutiveFailures = if (cleanErr.isEmpty()) 0 else (prev.consecutiveFailures + 1).coerceAtMost(6),
            )
            trimLocked()
            persistLocked()
        }
    }

    fun getLastHealthyChannelCount(sourceId: String): Int {
        if (sourceId.isBlank()) return 0
        return synchronized(lock) {
            ensureLoadedLocked()
            entries[sourceId]?.lastHealthyChannelCount ?: 0
        }
    }

    fun recordHealthyChannelCount(
        sourceId: String,
        sourceName: String,
        channelCount: Int,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        if (sourceId.isBlank() || channelCount < 0) return
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[sourceId] ?: SourceGuideHealthEntry(sourceId = sourceId)
            if (prev.lastHealthyChannelCount == channelCount && (sourceName.isBlank() || prev.sourceName == sourceName)) {
                return
            }
            entries[sourceId] = prev.copy(
                sourceName = sourceName.ifBlank { prev.sourceName },
                lastHealthyChannelCount = channelCount,
                updatedAtMs = nowMs,
            )
            trimLocked()
            persistLocked()
        }
    }

    fun removeSource(sourceId: String) {
        if (sourceId.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked()
            if (entries.remove(sourceId) != null) persistLocked()
        }
    }

    private fun trimLocked() {
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.values.minByOrNull { it.updatedAtMs }?.sourceId ?: break
            entries.remove(oldest)
        }
    }

    private fun ensureLoadedLocked() {
        val p = storagePath
        if (p == null) {
            loaded = true
            return
        }
        val meta = fileSystem.metadataOrNull(p)
        val curSize = meta?.size
        val curModMs = meta?.lastModifiedAtMillis
        if (loaded && curSize == lastLoadedSize && curModMs == lastLoadedModMs) return
        loaded = true
        lastLoadedSize = curSize
        lastLoadedModMs = curModMs
        if (meta == null || !meta.isRegularFile || (curSize ?: 0L) !in 1L..MAX_DISK_BYTES) return
        val decoded = runCatching {
            val raw = fileSystem.read(p) { readUtf8() }
            json.decodeFromString<List<SourceGuideHealthEntry>>(raw)
        }.getOrNull() ?: return
        entries.clear()
        for (item in decoded) {
            if (item.sourceId.isNotBlank()) entries[item.sourceId] = item
        }
    }

    private fun persistLocked() {
        val p = storagePath ?: return
        runCatching {
            p.parent?.let { fileSystem.createDirectories(it) }
            val encodedPayload = json.encodeToString(entries.values.toList())
            val tmp = p.parent?.resolve("${p.name}.tmp") ?: "${p.name}.tmp".toPath()
            fileSystem.write(tmp) { writeUtf8(encodedPayload) }
            runCatching {
                fileSystem.atomicMove(tmp, p)
            }.onFailure {
                fileSystem.write(p) { writeUtf8(encodedPayload) }
                runCatching { fileSystem.delete(tmp) }
            }
            val meta = fileSystem.metadataOrNull(p)
            lastLoadedSize = meta?.size
            lastLoadedModMs = meta?.lastModifiedAtMillis
        }
    }

    companion object {
        const val FILE_NAME = "guide_health_v1.json"
        const val EXTRA_EPG_KEY_PREFIX = "extra:"
        private const val MAX_ENTRIES = 128
        private const val MAX_DISK_BYTES = 128L * 1024L

        fun extraEpgKey(extraEpgId: String): String? =
            extraEpgId.trim().takeIf { it.isNotEmpty() }?.let { "$EXTRA_EPG_KEY_PREFIX$it" }
    }
}
