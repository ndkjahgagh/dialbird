package com.dialbird.app.data.config

import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import com.dialbird.app.data.platformFileSystem
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Clock
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

@Serializable
data class CachedSourceSummary(
    val id: String,
    val name: String,
    val sourceType: String,
    val classificationMode: String,
    val priority: Int = 0,
    val maxConnections: Int = 1,
    val includeUnmatchedGroups: Boolean = false,
    val includeSportsReplayVod: Boolean = false,
    val epgOffsetMinutes: Int = 0,
    val enabled: Boolean = true,
    val lastSyncEpochSec: Long = 0L,
    val lastSyncChannelCount: Int = 0,
    val lastSyncEpgCount: Int = 0,
    val lastSyncError: String = "",
    val accountExpiryEpochSec: Long? = null,
    val serverTimezone: String = "",
    val lastSyncReadCount: Int = -1,
    val providerConnectionLimit: Int? = null,
    val includedGroupsJson: String? = null,
    val manualExpiryEpochSec: Long? = null,
)

@Serializable
data class CachedChannelProjection(
    val channelId: String,
    val sourceId: String,
    val tvgId: String = "",
    val tvgIdLower: String = "",
    val tvgName: String = "",
    val title: String,
    val rawGroup: String = "",
    val bucket: String = "",
    val visibility: String = "visible",
    val channelNumber: Int? = null,
    val logoUrl: String = "",
    val callSign: String = "",
    val network: String = "",
    val canonicalKey: String = "",
    val secondaryNetworkKey: String = "",
    val fpsTier: Int = 1,
    val heightPx: Int = 720,
    val hasCatchup: Boolean = false,
    val catchupDays: Int = 0,
    val sortOrder: Int = 0,
    val tvgShiftMinutes: Int = 0,
    val isAdult: Boolean = false,
    val catchupDisabled: Boolean = false,
)

@Serializable
data class CachedProgramSummary(
    val sourceId: String,
    val tvgIdLower: String,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val title: String,
    val subtitle: String = "",
    val category: String = "",
    val isLive: Boolean = false,
    val isNew: Boolean = false,
    val displayOffsetSeconds: Long = 0L,
    val feedKey: Long = 0L,
    val catchupId: String = "",
)

@Serializable
data class StartupCatalogSnapshot(
    val version: Int,
    val savedAtEpochSec: Long,
    val totalVisibleCount: Int,
    val sources: List<CachedSourceSummary>,
    val buckets: List<String>,
    val favoriteOrderIds: List<String> = emptyList(),
    val recentChannelIds: List<String> = emptyList(),
    val channels: List<CachedChannelProjection>,
    val guideSummaries: Map<String, List<CachedProgramSummary>> = emptyMap(),
    val profileId: String = "default",
)

data class StartupCacheStats(
    val exists: Boolean = false,
    val sizeBytes: Long = 0L,
    val channelCount: Int = 0,
    val epgChannelCount: Int = 0,
    val savedAtEpochSec: Long = 0L,
)

/**
 * Secret-free, pre-projected startup playlist/channel + guide summary cache for instant cold launch.
 *
 * Security & privacy invariants:
 * - Never persists `streamRef`, `catchupSource`, `streamReferer`, `streamUserAgent`, or any provider secrets.
 * - Stored under `context.noBackupFilesDir/cache/` (excluded from Android Auto Backup).
 * - Automatically bypassed and cleared atomically inside [writeLock] whenever Parental Controls
 *   are enabled so locked channels can never flash on screen or be written back by a background worker.
 */
@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class StartupCatalogCacheBase()

internal expect fun decodeStartupCatalogSnapshot(
    json: Json,
    file: Path,
    fs: FileSystem,
): StartupCatalogSnapshot?

object StartupCatalogCache : StartupCatalogCacheBase() {
    const val CURRENT_VERSION = 1
    const val PREF_ENABLED = "startup_catalog_cache_enabled"
    const val PREF_ACTIVE_PROFILE_RESTRICTED = "startup_cache_profile_restricted"
    const val PREF_ACTIVE_PROFILE_RESTRICTION_ID = "startup_cache_profile_restriction_id"
    const val MAX_CACHED_CHANNELS = 2_500
    const val MAX_CACHED_EPG_CHANNELS = 300
    private const val MAX_CACHE_BYTES = 4L * 1024L * 1024L
    const val FILE_NAME = "startup_catalog_v1.json"

    private val writeLock = SynchronizedObject()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private fun tempPathFor(file: Path): Path =
        file.parent?.resolve("$FILE_NAME.tmp") ?: "${file.name}.tmp".toPath()

    private fun deleteFilesLocked(
        file: Path,
        fs: FileSystem = platformFileSystem(),
        requireSuccess: Boolean = false,
    ) {
        for (path in listOf(file, tempPathFor(file))) {
            val result = runCatching { fs.delete(path) }
            if (requireSuccess) result.getOrThrow()
        }
    }

    fun buildSnapshot(
        sources: List<PlaylistSourceEntity>,
        visibleChannels: List<ChannelEntity>,
        buckets: List<String>,
        favoriteOrderIds: List<String>,
        recentChannelIds: List<String>,
        epgByChannelId: Map<String, List<EpgProgramEntity>> = emptyMap(),
        nowEpochSec: Long = Clock.System.now().toEpochMilliseconds() / 1000L,
        profileId: String = "default",
    ): StartupCatalogSnapshot {
        val cachedSources = sources.map { src ->
            CachedSourceSummary(
                id = src.id,
                name = src.name,
                sourceType = src.sourceType,
                classificationMode = src.classificationMode,
                priority = src.priority,
                maxConnections = src.maxConnections,
                includeUnmatchedGroups = src.includeUnmatchedGroups,
                includeSportsReplayVod = src.includeSportsReplayVod,
                epgOffsetMinutes = src.epgOffsetMinutes,
                enabled = src.enabled,
                lastSyncEpochSec = src.lastSyncEpochSec,
                lastSyncChannelCount = src.lastSyncChannelCount,
                lastSyncEpgCount = src.lastSyncEpgCount,
                lastSyncError = src.lastSyncError,
                accountExpiryEpochSec = src.accountExpiryEpochSec,
                serverTimezone = src.serverTimezone,
                lastSyncReadCount = src.lastSyncReadCount,
                providerConnectionLimit = src.providerConnectionLimit,
                includedGroupsJson = src.includedGroupsJson,
                manualExpiryEpochSec = src.manualExpiryEpochSec,
            )
        }
        val cleanFavIds = favoriteOrderIds.distinct().take(500)
        val cleanRecentIds = recentChannelIds.distinct().take(40)

        // When trimming huge catalogs (>2,500 channels), reserve room for recents and favorites
        // without starving recents, then filter visibleChannels in original order so guide sort is preserved.
        val cappedChannels = if (visibleChannels.size <= MAX_CACHED_CHANNELS) {
            visibleChannels
        } else {
            val visibleIdSet = visibleChannels.mapTo(HashSet(visibleChannels.size)) { it.channelId }
            val keepIds = HashSet<String>(MAX_CACHED_CHANNELS)
            for (id in cleanRecentIds) {
                if (id in visibleIdSet && keepIds.size < MAX_CACHED_CHANNELS) keepIds.add(id)
            }
            for (id in cleanFavIds) {
                if (id in visibleIdSet && keepIds.size < MAX_CACHED_CHANNELS) keepIds.add(id)
            }
            if (keepIds.size < MAX_CACHED_CHANNELS) {
                for (ch in visibleChannels) {
                    if (keepIds.add(ch.channelId) && keepIds.size >= MAX_CACHED_CHANNELS) break
                }
            }
            visibleChannels.filter { it.channelId in keepIds }
        }
        val projected = cappedChannels.map { ch ->
            CachedChannelProjection(
                channelId = ch.channelId,
                sourceId = ch.sourceId,
                tvgId = ch.tvgId,
                tvgIdLower = ch.tvgIdLower,
                tvgName = ch.tvgName,
                title = ch.title,
                rawGroup = ch.rawGroup,
                bucket = ch.bucket,
                visibility = ch.visibility,
                channelNumber = ch.channelNumber,
                logoUrl = ch.logoUrl,
                callSign = ch.callSign,
                network = ch.network,
                canonicalKey = ch.canonicalKey,
                secondaryNetworkKey = ch.secondaryNetworkKey,
                fpsTier = ch.fpsTier,
                heightPx = ch.heightPx,
                hasCatchup = ch.hasCatchup,
                catchupDays = ch.catchupDays,
                sortOrder = ch.sortOrder,
                tvgShiftMinutes = ch.tvgShiftMinutes,
                isAdult = ch.isAdult,
                catchupDisabled = ch.catchupDisabled,
            )
        }
        val guideMap = LinkedHashMap<String, List<CachedProgramSummary>>()
        if (epgByChannelId.isNotEmpty()) {
            val prioritySet = LinkedHashSet<String>(cleanFavIds.size + cleanRecentIds.size).apply {
                addAll(cleanFavIds)
                addAll(cleanRecentIds)
            }
            fun tryAddEpg(chId: String) {
                if (guideMap.size >= MAX_CACHED_EPG_CHANNELS || chId in guideMap) return
                val progs = epgByChannelId[chId].orEmpty()
                    .filter { it.endEpochSec > nowEpochSec }
                    .take(2)
                if (progs.isNotEmpty()) {
                    guideMap[chId] = progs.map { p ->
                        CachedProgramSummary(
                            sourceId = p.sourceId,
                            tvgIdLower = p.tvgIdLower,
                            startEpochSec = p.startEpochSec,
                            endEpochSec = p.endEpochSec,
                            title = p.title,
                            subtitle = p.subtitle,
                            category = p.category,
                            isLive = p.isLive,
                            isNew = p.isNew,
                            displayOffsetSeconds = p.startEpochSec - p.providerStartEpochSec(),
                            feedKey = p.feedKey,
                            catchupId = p.catchupId,
                        )
                    }
                }
            }
            for (ch in cappedChannels) {
                if (ch.channelId in prioritySet) tryAddEpg(ch.channelId)
            }
            for (ch in cappedChannels) {
                if (guideMap.size >= MAX_CACHED_EPG_CHANNELS) break
                tryAddEpg(ch.channelId)
            }
        }
        val represented = projected.mapTo(hashSetOf()) { it.channelId }
        return StartupCatalogSnapshot(
            version = CURRENT_VERSION,
            savedAtEpochSec = nowEpochSec,
            totalVisibleCount = visibleChannels.size,
            sources = cachedSources,
            buckets = buckets.filter { it.isNotEmpty() }.distinct(),
            favoriteOrderIds = cleanFavIds.filter { it in represented },
            recentChannelIds = cleanRecentIds.filter { it in represented },
            channels = projected,
            guideSummaries = guideMap,
            profileId = profileId.trim().ifBlank { "default" },
        )
    }

    fun toSourceEntities(snapshot: StartupCatalogSnapshot): List<PlaylistSourceEntity> =
        snapshot.sources.map { s ->
            PlaylistSourceEntity(
                id = s.id,
                name = s.name,
                sourceType = s.sourceType,
                classificationMode = s.classificationMode,
                priority = s.priority,
                maxConnections = s.maxConnections,
                includeUnmatchedGroups = s.includeUnmatchedGroups,
                includeSportsReplayVod = s.includeSportsReplayVod,
                epgOffsetMinutes = s.epgOffsetMinutes,
                enabled = s.enabled,
                lastSyncEpochSec = s.lastSyncEpochSec,
                lastSyncChannelCount = s.lastSyncChannelCount,
                lastSyncEpgCount = s.lastSyncEpgCount,
                lastSyncError = s.lastSyncError,
                accountExpiryEpochSec = s.accountExpiryEpochSec,
                serverTimezone = s.serverTimezone,
                lastSyncReadCount = s.lastSyncReadCount,
                providerConnectionLimit = s.providerConnectionLimit,
                includedGroupsJson = s.includedGroupsJson,
                manualExpiryEpochSec = SourceExpiryPolicy.sanitizeEpochSec(s.manualExpiryEpochSec),
            )
        }

    fun toChannelEntities(
        snapshot: StartupCatalogSnapshot,
        parentRules: ParentRules = ParentRules(),
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        activeProfile: UserProfileEntity? = null,
    ): List<ChannelEntity> {
        if (activeProfile != null && activeProfile.id != snapshot.profileId) return emptyList()
        val effective = if (activeProfile == null) parentRules else ParentalGate.effectiveRules(parentRules, activeProfile)
        return snapshot.channels.mapNotNull { c ->
            val entity = ChannelEntity(
                channelId = c.channelId,
                sourceId = c.sourceId,
                streamRef = "", // Intentionally blank; resolved from Room on tune if tapped before DB finishes hydrating.
                tvgId = c.tvgId,
                tvgIdLower = c.tvgIdLower,
                tvgName = c.tvgName,
                title = c.title,
                rawGroup = c.rawGroup,
                bucket = c.bucket,
                visibility = c.visibility,
                channelNumber = c.channelNumber,
                logoUrl = c.logoUrl,
                callSign = c.callSign,
                network = c.network,
                canonicalKey = c.canonicalKey,
                secondaryNetworkKey = c.secondaryNetworkKey,
                fpsTier = c.fpsTier,
                heightPx = c.heightPx,
                hasCatchup = c.hasCatchup,
                catchupDays = c.catchupDays,
                sortOrder = c.sortOrder,
                tvgShiftMinutes = c.tvgShiftMinutes.coerceIn(-1440, 1440),
                isAdult = c.isAdult,
                catchupDisabled = c.catchupDisabled,
            )
            if (ParentalGate.allowsChannel(entity, effective, channelPrefs[entity.channelId]?.customGroup)) entity else null
        }
    }

    fun toEpgSummaryMap(
        snapshot: StartupCatalogSnapshot,
        nowEpochSec: Long = Clock.System.now().toEpochMilliseconds() / 1000L,
    ): Map<String, List<EpgProgramEntity>> {
        if (snapshot.guideSummaries.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, List<EpgProgramEntity>>(snapshot.guideSummaries.size)
        for ((chId, items) in snapshot.guideSummaries) {
            val active = items.filter { it.endEpochSec > nowEpochSec }
            if (active.isNotEmpty()) {
                val mapped = active.map { p ->
                    val rawStart = p.startEpochSec - p.displayOffsetSeconds
                    val rawEnd = p.endEpochSec - p.displayOffsetSeconds
                    EpgProgramEntity(
                        sourceId = p.sourceId,
                        tvgIdLower = p.tvgIdLower,
                        startEpochSec = rawStart,
                        endEpochSec = rawEnd,
                        feedKey = p.feedKey,
                        title = p.title,
                        subtitle = p.subtitle,
                        category = p.category,
                        isLive = p.isLive,
                        isNew = p.isNew,
                        catchupId = p.catchupId,
                    ).withDisplayOffsetSeconds(p.displayOffsetSeconds)
                }
                val (cur, next) = com.dialbird.app.sports.EpgSelectionPolicy.selectCurrentAndNext(mapped, nowEpochSec)
                val selected = listOfNotNull(cur, next)
                if (selected.isNotEmpty()) {
                    out[chId] = selected
                }
            }
        }
        return out
    }

    fun encode(snapshot: StartupCatalogSnapshot): String = json.encodeToString(snapshot)

    fun decode(raw: String): StartupCatalogSnapshot? = runCatching {
        val decoded = json.decodeFromString(StartupCatalogSnapshot.serializer(), raw)
        if (decoded.version == CURRENT_VERSION) decoded else null
    }.getOrNull()

    private fun decodeFromFile(file: Path, fs: FileSystem): StartupCatalogSnapshot? =
        decodeStartupCatalogSnapshot(json, file, fs)?.takeIf { it.version == CURRENT_VERSION }

        fun savePath(
        enabled: Boolean,
        parentalEnabled: Boolean,
        target: Path,
        snapshot: StartupCatalogSnapshot,
        fs: FileSystem = platformFileSystem(),
    ): Boolean = saveWithStatsPath(enabled, parentalEnabled, target, snapshot, fs).first

    fun saveWithStatsPath(
        enabled: Boolean,
        parentalEnabled: Boolean,
        target: Path,
        snapshot: StartupCatalogSnapshot,
        fs: FileSystem = platformFileSystem(),
    ): Pair<Boolean, StartupCacheStats> = synchronized(writeLock) {
        if (!enabled || parentalEnabled) {
            deleteFilesLocked(target, fs)
            return false to StartupCacheStats()
        }
        val tmp = tempPathFor(target)
        return try {
            fun candidate(limit: Int, guide: Boolean): StartupCatalogSnapshot {
                val all = snapshot.channels.mapTo(hashSetOf()) { it.channelId }
                val keep = (snapshot.recentChannelIds.asSequence() + snapshot.favoriteOrderIds.asSequence() +
                    snapshot.channels.asSequence().map { it.channelId })
                    .filter { it in all }.distinct().take(limit).toSet()
                return snapshot.copy(
                    channels = snapshot.channels.filter { it.channelId in keep },
                    favoriteOrderIds = snapshot.favoriteOrderIds.filter { it in keep },
                    recentChannelIds = snapshot.recentChannelIds.filter { it in keep },
                    guideSummaries = if (guide) snapshot.guideSummaries.filterKeys { it in keep } else emptyMap(),
                )
            }
            // Serialize projections individually. Stop before allocating a second
            // complete copy of a candidate that cannot be published.
            fun boundedBytes(cand: StartupCatalogSnapshot): ByteArray? {
                val header = json.encodeToJsonElement(cand.copy(channels = emptyList())).jsonObject
                val sink = okio.Buffer().writeUtf8("{")
                for ((key, value) in header) {
                    if (key == "channels") continue
                    sink.writeUtf8(json.encodeToString(key)).writeUtf8(":").writeUtf8(value.toString()).writeUtf8(",")
                    if (sink.size > MAX_CACHE_BYTES) return null
                }
                sink.writeUtf8("\"channels\":[")
                cand.channels.forEachIndexed { index, channel ->
                    if (index != 0) sink.writeUtf8(",")
                    sink.writeUtf8(json.encodeToString(channel))
                    if (sink.size + 2 > MAX_CACHE_BYTES) return null
                }
                sink.writeUtf8("]}")
                return if (sink.size <= MAX_CACHE_BYTES) sink.readByteArray() else null
            }
            var chosen: StartupCatalogSnapshot? = null
            var fitBytes: ByteArray? = null
            for (tier in listOf(Int.MAX_VALUE, MAX_CACHED_CHANNELS, 1_000, 400)) {
                val cand = candidate(tier, tier == Int.MAX_VALUE)
                val bytes = boundedBytes(cand) ?: continue
                chosen = cand
                fitBytes = bytes
                break
            }
            if (fitBytes == null || chosen == null) {
                deleteFilesLocked(target, fs)
                return false to StartupCacheStats()
            }
            target.parent?.let { fs.createDirectories(it) }
            fs.write(tmp) { write(fitBytes) }
            fs.atomicMove(tmp, target)
            val savedStats = StartupCacheStats(
                exists = true,
                sizeBytes = fitBytes.size.toLong(),
                channelCount = chosen.channels.size,
                epgChannelCount = chosen.guideSummaries.size,
                savedAtEpochSec = chosen.savedAtEpochSec,
            )
            true to savedStats
        } catch (_: Exception) {
            // P2-29: Purge stale previous-profile cache file on failed write instead of leaving stale data intact.
            deleteFilesLocked(target, fs)
            false to StartupCacheStats()
        } finally {
            runCatching { fs.delete(tmp) }
        }
    }

    fun readPath(
        enabled: Boolean,
        parentalEnabled: Boolean,
        file: Path,
        fs: FileSystem = platformFileSystem(),
    ): StartupCatalogSnapshot? = readWithStatsPath(enabled, parentalEnabled, file, fs).first

    fun readWithStatsPath(
        enabled: Boolean,
        parentalEnabled: Boolean,
        file: Path,
        fs: FileSystem = platformFileSystem(),
    ): Pair<StartupCatalogSnapshot?, StartupCacheStats> = synchronized(writeLock) {
        if (parentalEnabled) {
            deleteFilesLocked(file, fs)
            return null to StartupCacheStats()
        }
        val meta = fs.metadataOrNull(file)
        if (meta == null || !meta.isRegularFile) return null to StartupCacheStats()
        val len = meta.size ?: 0L
        if (len !in 2L..MAX_CACHE_BYTES) {
            deleteFilesLocked(file, fs)
            return null to StartupCacheStats()
        }
        val snap = decodeFromFile(file, fs)
        if (snap == null) {
            deleteFilesLocked(file, fs)
            return null to StartupCacheStats()
        }
        val stats = StartupCacheStats(
            exists = true,
            sizeBytes = len,
            channelCount = snap.channels.size,
            epgChannelCount = snap.guideSummaries.size,
            savedAtEpochSec = snap.savedAtEpochSec,
        )
        val effectiveSnap = if (enabled) snap else null
        effectiveSnap to stats
    }

    fun clearPath(file: Path, fs: FileSystem = platformFileSystem(), requireSuccess: Boolean = false) = synchronized(writeLock) {
        deleteFilesLocked(file, fs, requireSuccess)
    }

    fun statsPath(file: Path, fs: FileSystem = platformFileSystem()): StartupCacheStats = synchronized(writeLock) {
        val meta = fs.metadataOrNull(file)
        if (meta == null || !meta.isRegularFile) return StartupCacheStats()
        val len = meta.size ?: 0L
        if (len !in 2L..MAX_CACHE_BYTES) {
            return StartupCacheStats(exists = true, sizeBytes = len)
        }
        val snap = decodeFromFile(file, fs)
        StartupCacheStats(
            exists = true,
            sizeBytes = len,
            channelCount = snap?.channels?.size ?: 0,
            epgChannelCount = snap?.guideSummaries?.size ?: 0,
            savedAtEpochSec = snap?.savedAtEpochSec ?: 0L,
        )
    }
}
