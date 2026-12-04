package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.dialbird.app.data.platformFileSystem
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.datetime.Clock
import okio.FileSystem
import okio.Path
import okio.use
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
    val lastGuideAttemptEpochSec: Long = 0L,
    val lastGuideSuccessEpochSec: Long = 0L,
    val lastGuideError: String = "",
    val epgConfigured: Boolean = false,
    val programsParsedRaw: Int = 0,
    val programsUnmatchedChannel: Int = 0,
    val programsKept: Int = 0,
    val emptyFeedReturned: Boolean = false,
    val updatedAtMs: Long = 0L,
)

data class GuideHealthSummary(
    val status: GuideHealthStatus = GuideHealthStatus.HEALTHY,
    val latestPlaylistSyncEpochSec: Long = 0L,
    val latestGuideSyncEpochSec: Long = 0L,
    val totalGuideProgramsKept: Int = 0,
    val affectedSourceNames: List<String> = emptyList(),
    val errorSummary: String = "",
    val shouldShowBanner: Boolean = false,
)

/**
 * Pure TV Guide health classifier turning existing sync telemetry into clear explanations
 * (`Importing guide`, `No guide configured`, `Guide is stale`, `Guide loaded, but no channels matched`)
 * while preserving separate playlist vs. guide refresh timestamps without changing Room schema v8.
 */
object GuideHealthPolicy {

    const val STALE_AGE_SEC: Long = 24L * 3600L

    fun evaluate(
        enabledSources: List<PlaylistSourceEntity>,
        entriesBySourceId: Map<String, SourceGuideHealthEntry>,
        extraEpgSources: List<ExtraEpgSourceEntity>,
        totalVisibleChannels: Int,
        totalGuidePrograms: Int,
        isSyncing: Boolean,
        nowEpochSec: Long = Clock.System.now().toEpochMilliseconds() / 1000L,
    ): GuideHealthSummary {
        if (enabledSources.isEmpty() || totalVisibleChannels <= 0) {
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
        val totalMatchedKept = maxOf(
            totalGuidePrograms,
            relevantEntries.sumOf { it.programsKept.coerceAtLeast(0) },
        )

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
        val failingOrStale = enabledSources.filter { src ->
            val e = entriesBySourceId[src.id]
            val err = e?.lastGuideError?.takeIf { it.isNotBlank() } ?: src.lastSyncError.takeIf { it.isNotBlank() }
            val lastOk = e?.lastGuideSuccessEpochSec?.takeIf { it > 0L } ?: src.lastSyncEpochSec.takeIf { src.lastSyncEpgCount > 0 && it > 0L } ?: 0L
            err != null || (lastOk > 0L && nowEpochSec > lastOk && (nowEpochSec - lastOk) >= STALE_AGE_SEC)
        }

        if (failingOrStale.isNotEmpty() || (extraHasError.isNotEmpty() && totalMatchedKept == 0)) {
            val names = (failingOrStale.map { it.name } + extraHasError.map { it.name }).distinct()
            val errMsg = failingOrStale.firstNotNullOfOrNull { src ->
                entriesBySourceId[src.id]?.lastGuideError?.takeIf { it.isNotBlank() } ?: src.lastSyncError.takeIf { it.isNotBlank() }
            } ?: extraHasError.firstOrNull()?.lastError.orEmpty()
            return GuideHealthSummary(
                status = GuideHealthStatus.GUIDE_STALE,
                latestPlaylistSyncEpochSec = latestPlaylistSec,
                latestGuideSyncEpochSec = latestGuideSuccessSec.takeIf { it > 0L } ?: latestGuideAttemptSec,
                totalGuideProgramsKept = totalMatchedKept,
                affectedSourceNames = names,
                errorSummary = errMsg,
                shouldShowBanner = true,
            )
        }

        if (totalMatchedKept == 0 && !extraHasSuccess) {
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
            val allHaveEntries = enabledSources.all { entriesBySourceId.containsKey(it.id) }
            val anyConfigured = enabledSources.any { entriesBySourceId[it.id]?.epgConfigured == true } ||
                extraEpgSources.any { it.enabled }
            val anyEmptyFeed = enabledSources.any { entriesBySourceId[it.id]?.emptyFeedReturned == true }
            if (allHaveEntries && (!anyConfigured || anyEmptyFeed)) {
                return GuideHealthSummary(
                    status = GuideHealthStatus.NO_GUIDE_CONFIGURED,
                    latestPlaylistSyncEpochSec = latestPlaylistSec,
                    latestGuideSyncEpochSec = latestGuideAttemptSec,
                    totalGuideProgramsKept = 0,
                    shouldShowBanner = true,
                )
            }
            if (!allHaveEntries && enabledSources.all { it.lastSyncEpochSec > 0L && it.lastSyncEpgCount == 0 }) {
                return GuideHealthSummary(
                    status = GuideHealthStatus.NO_GUIDE_CONFIGURED,
                    latestPlaylistSyncEpochSec = latestPlaylistSec,
                    latestGuideSyncEpochSec = latestGuideAttemptSec,
                    totalGuideProgramsKept = 0,
                    shouldShowBanner = true,
                )
            }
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

    fun snapshot(): Map<String, SourceGuideHealthEntry> = synchronized(lock) {
        ensureLoadedLocked()
        entries.toMap()
    }

    fun recordPlaylistSync(
        sourceId: String,
        sourceName: String,
        syncEpochSec: Long,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        if (sourceId.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[sourceId] ?: SourceGuideHealthEntry(sourceId = sourceId)
            entries[sourceId] = prev.copy(
                sourceName = sourceName.ifBlank { prev.sourceName },
                lastPlaylistSyncEpochSec = syncEpochSec,
                updatedAtMs = nowMs,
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
    ) {
        if (sourceId.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked()
            val prev = entries[sourceId] ?: SourceGuideHealthEntry(sourceId = sourceId)
            entries[sourceId] = prev.copy(
                sourceName = sourceName.ifBlank { prev.sourceName },
                lastGuideAttemptEpochSec = attemptEpochSec,
                lastGuideSuccessEpochSec = if (succeeded && programsKept > 0) attemptEpochSec else prev.lastGuideSuccessEpochSec,
                lastGuideError = if (succeeded && errorMessage.isBlank()) "" else errorMessage.trim(),
                epgConfigured = epgConfigured,
                programsParsedRaw = programsParsedRaw,
                programsUnmatchedChannel = programsUnmatchedChannel,
                programsKept = programsKept,
                emptyFeedReturned = emptyFeedReturned,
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
        if (loaded) return
        loaded = true
        val p = storagePath ?: return
        val meta = fileSystem.metadataOrNull(p) ?: return
        if (!meta.isRegularFile || (meta.size ?: 0L) !in 1L..MAX_DISK_BYTES) return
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
            val tmp = (p.parent ?: p).resolve("$FILE_NAME.tmp")
            fileSystem.write(tmp) { writeUtf8(json.encodeToString(entries.values.toList())) }
            runCatching {
                fileSystem.atomicMove(tmp, p)
            }.onFailure {
                fileSystem.write(p) { writeUtf8(fileSystem.read(tmp) { readUtf8() }) }
                runCatching { fileSystem.delete(tmp) }
            }
        }
    }

    companion object {
        const val FILE_NAME = "guide_health_v1.json"
        private const val MAX_ENTRIES = 128
        private const val MAX_DISK_BYTES = 128L * 1024L
    }
}
