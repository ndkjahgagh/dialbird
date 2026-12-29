package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelGuideAliasRow
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UnchangedRows
import com.dialbird.app.data.db.commitStagedGuide
import com.dialbird.app.data.db.stageAgainstLive
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import okio.HashingSink
import okio.IOException
import okio.blackholeSink
import okio.buffer
import okio.use
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal data class EpgSyncOutcome(
    val keptCount: Int,
    val etag: String,
    val lastModified: String,
    val errorMessage: String = "",
    val parsedRawCount: Int = 0,
    val unmatchedChannelCount: Int = 0,
    val epgConfigured: Boolean = false,
    val emptyFeedReturned: Boolean = false,
    /** New rows were published. [keptCount] alone cannot tell, because a failure reports the retained rows. */
    val committedNewPrograms: Boolean = false,
) {
    /** One broken secondary feed must not keep a source permanently due. */
    val guideAdvanced: Boolean get() = errorMessage.isBlank() || committedNewPrograms
}

/**
 * Coordinates per-URL origin-zone EPG security policy (`P0-08`), O(1)-RAM scope hashing (`P2-21`),
 * priority-aware multi-feed XMLTV commits (`P1-39`), and shared Stalker inline guide ingestion
 * (`P3-1`, `P3-2`).
 */
internal object EpgSyncCoordinator {

    private fun isXmltvLimitExceeded(t: Throwable): Boolean {
        var cur: Throwable? = t
        var hops = 0
        while (cur != null && hops < 16) {
            if (cur is XmltvLimitExceededException) return true
            cur = cur.cause
            hops++
        }
        return false
    }

    /**
     * Computes a strict per-URL [IptvHttpClient.OriginZonePolicy] for an EPG fetch (`P0-08`):
     * - Public hostnames NEVER inherit `allowPrivateLan = true` from a LAN/local source, blocking
     *   DNS-rebinding and 302 cross-zone escapes onto the user's private LAN.
     * - Private-LAN hostnames require [allowLanForExplicitSource] == `true` and are pinned with
     *   `lanOnly = true` and `rootOriginHost = normalizedHost`.
     * - Returns `null` (fail-closed) when [candidateUrl] is unsafe or an unauthorized LAN address.
     */
    internal fun originZonePolicyForEpgUrl(
        candidateUrl: String,
        allowLanForExplicitSource: Boolean,
    ): IptvHttpClient.OriginZonePolicy? {
        val trimmed = candidateUrl.trim()
        if (trimmed.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(trimmed)) return null
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return null
        val normHost = StreamUrlResolver.normalizeHost(parsed.host)
        val isLanHost = StreamUrlResolver.isPrivateLanHostString(normHost)
        return if (isLanHost) {
            if (!allowLanForExplicitSource) return null
            IptvHttpClient.OriginZonePolicy(
                allowPrivateLan = true,
                lanOnly = true,
                rootOriginHost = normHost,
            )
        } else {
            IptvHttpClient.OriginZonePolicy(
                allowPrivateLan = false,
                lanOnly = false,
                rootOriginHost = null,
            )
        }
    }

    internal fun guideAliases(channels: List<ChannelGuideAliasRow>): Map<String, String> {
        val aliases = hashMapOf<String, String>()
        val ambiguous = hashSetOf<String>()
        fun recordAlias(label: String, tvgIdLower: String) {
            val name = SmartChannelMapper.normalizeSearchBlob(label)
            if (name.none(Char::isLetter) || name.count(Char::isLetterOrDigit) < 2) return
            val previous = aliases[name]
            if (previous == null) {
                aliases[name] = tvgIdLower
            } else if (previous != tvgIdLower) {
                ambiguous.add(name)
            }
        }
        for (channel in channels) {
            if (channel.tvgIdLower.isEmpty()) continue
            recordAlias(channel.title, channel.tvgIdLower)
            if (channel.tvgName.isNotEmpty() && channel.tvgName != channel.title) {
                recordAlias(channel.tvgName, channel.tvgIdLower)
            }
        }
        ambiguous.forEach(aliases::remove)
        return aliases
    }

    /** XMLTV channel IDs that name a channel only within feeds belonging to its own source. */
    internal fun sourceLocalGuideIds(channels: List<ChannelGuideAliasRow>): Map<String, String> = buildMap {
        for (channel in channels) {
            val id = channel.sourceLocalId.trim().lowercase()
            if (id.isNotEmpty()) put(id, channel.tvgIdLower)
        }
    }

    internal fun guideFallbackTargets(channels: List<ChannelGuideAliasRow>): List<XmltvFallbackTarget> {
        if (channels.isEmpty()) return emptyList()
        val out = ArrayList<XmltvFallbackTarget>(channels.size)
        for (channel in channels) {
            if (channel.tvgIdLower.isEmpty()) continue
            val rawId = if (channel.tvgIdLower.startsWith("dialbird-name:")) "" else channel.tvgIdLower
            out.add(
                XmltvFallbackTarget(
                    tvgIdLower = channel.tvgIdLower,
                    rawTvgId = rawId,
                    title = channel.title,
                    tvgName = channel.tvgName,
                    rawGroup = channel.rawGroup,
                ),
            )
        }
        return out
    }

    /**
     * Streams the catalog portion of the EPG cache-scope digest directly through [HashingSink.sha256] (`P2-21`)
     * in O(1) memory, allowing callers (e.g. `syncExtraEpgSources`) to compute the 150k-ID/alias sort+hash once
     * and combine it per feed URL via [computeEpgScopeForCatalogHash].
     */
    @OptIn(ExperimentalEncodingApi::class)
    internal fun computeEpgCatalogScopeHash(
        day: Long,
        catchupDays: Int,
        ids: Set<String>,
        displayNameToTvgLower: Map<String, String>,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        catchupDaysById: Map<String, Int> = emptyMap(),
    ): String {
        val hashingSink = HashingSink.sha256(blackholeSink())
        hashingSink.buffer().use { sink ->
            fun add(s: String) {
                sink.writeUtf8(s)
                sink.writeByte(0)
            }
            add("v4-a7-cat")
            add(day.toString())
            if (catchupDaysById.isEmpty()) {
                add(catchupDays.toString())
            } else {
                add("per-id")
                catchupDaysById.entries.sortedBy { it.key }.forEach { (id, days) ->
                    add(id)
                    add(days.toString())
                }
            }
            ids.sorted().forEach(::add)
            displayNameToTvgLower.entries.sortedBy { it.key }.forEach { (name, id) ->
                add(name)
                add(id)
            }
            fallbackTargets
                .sortedBy { it.tvgIdLower }
                .forEach { t ->
                    add(t.tvgIdLower)
                    add(t.title)
                    add(t.tvgName)
                    add(t.rawGroup)
                }
            sink.flush()
        }
        return Base64.encode(hashingSink.hash.toByteArray())
    }

    @OptIn(ExperimentalEncodingApi::class)
    internal fun computeEpgScopeForCatalogHash(
        url: String,
        catalogScopeHash: String,
    ): String {
        val hashingSink = HashingSink.sha256(blackholeSink())
        hashingSink.buffer().use { sink ->
            sink.writeUtf8("v4-a7-url")
            sink.writeByte(0)
            sink.writeUtf8(url)
            sink.writeByte(0)
            sink.writeUtf8(catalogScopeHash)
            sink.writeByte(0)
            sink.flush()
        }
        return Base64.encode(hashingSink.hash.toByteArray())
    }

    /**
     * Streams the EPG cache-scope digest directly through [HashingSink.sha256] (`P2-21`) in O(1)
     * memory instead of materializing a 20–30 MiB intermediate `okio.Buffer` + `ByteArray`.
     */
    internal fun computeEpgScope(
        url: String,
        day: Long,
        catchupDays: Int,
        ids: Set<String>,
        displayNameToTvgLower: Map<String, String>,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        catchupDaysById: Map<String, Int> = emptyMap(),
    ): String = computeEpgScopeForCatalogHash(
        url = url,
        catalogScopeHash = computeEpgCatalogScopeHash(
            day = day,
            catchupDays = catchupDays,
            ids = ids,
            displayNameToTvgLower = displayNameToTvgLower,
            fallbackTargets = fallbackTargets,
            catchupDaysById = catchupDaysById,
        ),
    )

    /**
     * Shared ingestion of a guide that comes from the server's own API, used by both EPG-only refresh and full
     * playlist sync (`P3-2`). [read] hands over rows of the staging source and returns how many there were.
     */
    internal suspend fun syncInlineGuideLocked(
        db: DialbirdDatabase,
        source: PlaylistSourceEntity,
        read: suspend (stagingId: String, onBatch: suspend (List<EpgProgramEntity>) -> Unit) -> Int,
        onFailure: () -> Unit = {},
        unavailableMessage: () -> String,
    ): EpgSyncOutcome {
        val stagingId = "${source.id}__staging"
        val unchanged = UnchangedRows()
        return try {
            val existingCount = db.epgProgramDao().countForSource(source.id)
            db.epgProgramDao().deleteStagingBySource(stagingId)
            val totalInserted = read(stagingId) { chunk ->
                db.stageAgainstLive(source.id, stagingId, chunk, unchanged, liveEmpty = existingCount == 0)
            }
            if (totalInserted > 0) {
                db.commitStagedGuide(stagingId, source.id, mapOf(0L to unchanged)) {
                    db.epgProgramDao().commitStagingPrograms(stagingId, source.id, mapOf(0L to unchanged))
                }
                EpgSyncOutcome(
                    keptCount = totalInserted,
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    parsedRawCount = totalInserted,
                    epgConfigured = true,
                    committedNewPrograms = true,
                )
            } else {
                db.epgProgramDao().deleteStagingBySource(stagingId)
                EpgSyncOutcome(
                    keptCount = db.epgProgramDao().countForSource(source.id),
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    parsedRawCount = 0,
                    epgConfigured = true,
                    emptyFeedReturned = true,
                    errorMessage = if (existingCount > 0 || source.lastSyncEpgCount > 0) unavailableMessage() else "",
                )
            }
        } catch (e: Exception) {
            withContext(NonCancellable) {
                runCatching { db.epgProgramDao().deleteStagingBySource(stagingId) }
                runCatching { db.epgProgramDao().deleteBySource(stagingId) }
            }
            if (e is CancellationException) throw e
            onFailure()
            EpgSyncOutcome(
                keptCount = db.epgProgramDao().countForSource(source.id),
                etag = source.epgEtag,
                lastModified = source.epgLastModified,
                epgConfigured = true,
                errorMessage = unavailableMessage(),
            )
        }
    }

    internal suspend fun syncEpgForSourceLocked(
        db: DialbirdDatabase,
        secretProvider: SourceSecretProvider,
        httpClient: IptvHttpClient,
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        epgUrls: List<String>,
        ua: String,
        activeTvgIdsLower: Set<String>,
        displayNameToTvgIdLower: Map<String, String>,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        sourceLocalIds: Map<String, String>,
        maxCatchupDays: Int,
        futureHours: Int,
        preferredXtreamDnsIndex: Int = 0,
        catchupDaysById: Map<String, Int> = emptyMap(),
        lowMemoryDevice: Boolean = false,
        sharedScope: String? = null,
        retryOnTransientAbort: suspend (maxRetries: Int, block: suspend () -> Unit) -> Unit,
        providerError: (Throwable, SourceSecrets) -> String,
        emptyXmltvPreservedMessage: () -> String,
        readFeedValidators: () -> String,
        saveFeedValidators: (String) -> Unit,
    ): EpgSyncOutcome {
        val existingCount = db.epgProgramDao().countForSource(source.id)
        if (epgUrls.isEmpty()) {
            return EpgSyncOutcome(
                keptCount = existingCount,
                etag = source.epgEtag,
                lastModified = source.epgLastModified,
                epgConfigured = false,
            )
        }
        if (activeTvgIdsLower.isEmpty() && displayNameToTvgIdLower.isEmpty() && fallbackTargets.isEmpty()) {
            return EpgSyncOutcome(
                keptCount = existingCount,
                etag = source.epgEtag,
                lastModified = source.epgLastModified,
                epgConfigured = true,
            )
        }

        val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
        val winStart = nowSec - (maxCatchupDays.coerceAtLeast(1) * 86_400L) - 14L * 3600L
        val winEnd = nowSec + futureHours * 3600L + 14L * 3600L
        val stagingId = "${source.id}__staging"
        val feedStagingId = "${source.id}__staging_feed"
        val keys = GuideFeedKeys.forSource(source.id, epgUrls)
        val pendingIds = LinkedHashMap<Long, Map<String, String>>()
        val unchanged = HashMap<Long, UnchangedRows>()
        val refreshedBodyKeys = LinkedHashSet<Long>()
        val succeededFeedKeys = LinkedHashSet<Long>()

        return runCatching {
            val singleFeed = epgUrls.size == 1
            val requestScope = computeEpgScope(
                url = epgUrls.joinToString("\n") + sharedScope?.let { "\ncontext=" + it }.orEmpty(),
                day = nowSec / 86_400L,
                catchupDays = maxCatchupDays,
                ids = if (sharedScope == null) activeTvgIdsLower else emptySet(),
                displayNameToTvgLower = displayNameToTvgIdLower,
                fallbackTargets = fallbackTargets,
                catchupDaysById = if (sharedScope == null) catchupDaysById else emptyMap(),
            ) + ":retention=$futureHours"
            val scope = if (singleFeed) requestScope else ""
            // Several feeds: the scope, then a "key, ETag, Last-Modified" line for each feed.
            val savedFeeds = if (singleFeed) emptyList() else readFeedValidators().split('\n')
            var reuseValidators = existingCount > 0 && requestScope == (if (singleFeed) secrets.epgCacheScope else savedFeeds[0])
            val feedValidators = LinkedHashMap<Long, String>()
            var latestEtag = source.epgEtag
            var latestLastMod = source.epgLastModified
            var totalKept = 0
            var totalParsedRaw = 0
            var totalUnmatchedChannel = 0
            var emptyXmltvFeedCount = 0
            var anyModified = false
            var anyFeedSucceeded = false
            val feedErrors = mutableListOf<String>()

            val baseSourceAllowsLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(
                SourceType.fromString(source.sourceType),
                secrets,
            )
            val explicitConfiguredEpgUrl = secrets.epgUrl.trim()

            suspend fun ingestModifiedFeed(
                condRes: ConditionalBufferedResult.Modified,
                targetStaging: String,
                promoteToParentStaging: Boolean,
                feedKey: Long,
                feedUrl: String,
                allowPrivateLan: Boolean,
            ): XmltvParseStats {
                val lanPin = if (allowPrivateLan) {
                    feedUrl.toParsedHttpUrlOrNull()?.let { LanArtworkOriginPolicy.pinOf(it.host, it.port) }
                } else null
                val same = UnchangedRows()
                val stats = condRes.response.use { resp ->
                    XmltvStreamParser.parseAndStreamBatchesAsync(
                        source = resp.source,
                        sourceId = targetStaging,
                        activeTvgIdsLower = activeTvgIdsLower,
                        windowStartEpochSec = winStart,
                        windowEndEpochSec = winEnd,
                        epgOffsetMinutes = 0, // Applied dynamically so offset tweaks don't need re-download
                        displayNameToTvgIdLower = displayNameToTvgIdLower,
                        batchSize = 500,
                        fallbackCharsetName = resp.charsetName,
                        fallbackTargets = fallbackTargets,
                        sourceLocalIds = sourceLocalIds,
                        deferCatchupPublication = true,
                        lanOrigin = lanPin,
                        catchupDaysById = catchupDaysById,
                        nowEpochSec = nowSec,
                        lowMemory = lowMemoryDevice,
                    ) { batch ->
                        db.stageAgainstLive(source.id, targetStaging, batch, same, feedKey, liveEmpty = existingCount == 0)
                    }
                }
                val validNonEmptyFeed = stats.programsKept > 0 || stats.programsParsedRaw > 0 || stats.programsSkipped > 0
                if (promoteToParentStaging) {
                    if (stats.programsKept > 0) {
                        // With a stored guide, a staged row can still lose its slot. The commit settles those overlaps.
                        if (existingCount == 0) db.epgProgramDao().removeLowerPriorityStagedListings(feedStagingId, stagingId)
                        db.epgProgramDao().promoteStagingFeed(feedStagingId, stagingId)
                    } else {
                        db.epgProgramDao().deleteStagingBySource(feedStagingId)
                    }
                }
                if (validNonEmptyFeed) {
                    succeededFeedKeys.add(feedKey)
                    refreshedBodyKeys.add(feedKey)
                }
                if (stats.programsKept > 0) {
                    pendingIds[feedKey] = stats.catchupIdsByProgramKey
                    unchanged[feedKey] = same
                }
                return stats
            }

            suspend fun commitStagedEpgLocked(stagedCount: Int): Int {
                if (stagedCount == 0) {
                    db.epgProgramDao().deleteStagingBySource(stagingId)
                    db.epgProgramDao().deleteStagingBySource(feedStagingId)
                    return 0
                }
                db.commitStagedGuide(stagingId, source.id, unchanged, winStart, keys.values - refreshedBodyKeys) {
                    if (existingCount > 0) {
                        db.epgProgramDao().commitStagingProgramsPreservingUnrefreshed(
                            stagingSourceId = stagingId,
                            liveSourceId = source.id,
                            winStart = winStart,
                            winEnd = winEnd,
                            configuredKeys = keys.values.toList(),
                            partialRefresh = succeededFeedKeys.size < keys.size,
                            refreshedBodyKeys = refreshedBodyKeys.toList(),
                            unchanged = unchanged,
                        )
                    } else {
                        db.epgProgramDao().commitStagingPrograms(stagingId, source.id)
                    }
                }
                return db.epgProgramDao().countForSource(source.id)
            }

            suspend fun fetchAndStageFeedWithFallback(
                epgUrl: String,
                promoteToParentStaging: Boolean,
                commitSingleFeed: Boolean,
            ) {
                val targetStaging = if (promoteToParentStaging) feedStagingId else stagingId
                val feedKey = keys.getValue(epgUrl)
                val isExplicitUserUrl = explicitConfiguredEpgUrl.isNotEmpty() && epgUrl.trim() == explicitConfiguredEpgUrl
                val candidateUrls = buildList {
                    add(epgUrl)
                    if (SourceType.fromString(source.sourceType) == SourceType.XTREAM) {
                        val candidates = StreamUrlResolver.resolveXtreamBaseCandidates(secrets)
                        val fallbackIndices = if (preferredXtreamDnsIndex >= 0) {
                            (preferredXtreamDnsIndex + 1 until candidates.size) +
                                (0 until preferredXtreamDnsIndex.coerceAtMost(candidates.size))
                        } else {
                            candidates.indices.toList()
                        }
                        for (idx in fallbackIndices) {
                            if (idx != preferredXtreamDnsIndex) {
                                val alt = StreamUrlResolver.resolveEffectiveEpgUrlAtDnsIndex(source, secrets, idx)
                                // P0-08: Gate Xtream alt EPG URLs strictly by source LAN authorization.
                                val altAllowed = if (baseSourceAllowsLan || isExplicitUserUrl) {
                                    StreamUrlResolver.isSafeHttpUrl(alt)
                                } else {
                                    StreamUrlResolver.isPublicNonLanHttpUrl(alt)
                                }
                                if (alt.isNotBlank() && alt != epgUrl && altAllowed) {
                                    add(alt)
                                }
                            }
                        }
                    }
                }.distinct()

                val saved = savedFeeds.drop(1).map { it.split('\t') }.firstOrNull { it[0] == feedKey.toString() }
                val savedEtag = if (singleFeed) source.epgEtag else saved?.getOrNull(1).orEmpty()
                val savedLastModified = if (singleFeed) source.epgLastModified else saved?.getOrNull(2).orEmpty()
                // A feed that fails keeps its rows, so what is known about them still holds.
                if (reuseValidators) feedValidators[feedKey] = "$feedKey\t$savedEtag\t$savedLastModified"
                var lastErr: Exception? = null
                for ((candIdx, candidateUrl) in candidateUrls.withIndex()) {
                    val usedBackup = candIdx > 0 || preferredXtreamDnsIndex > 0
                    val zonePolicy = originZonePolicyForEpgUrl(
                        candidateUrl = candidateUrl,
                        allowLanForExplicitSource = isExplicitUserUrl || baseSourceAllowsLan,
                    )
                    if (zonePolicy == null) {
                        lastErr = IOException("Blocked unsafe or unauthorized private-LAN EPG URL")
                        continue
                    }
                    val headers = StreamUrlResolver.safeCustomHeadersForUrl(candidateUrl, secrets)
                    val sendValidators = reuseValidators && !usedBackup
                    try {
                        retryOnTransientAbort(if (candIdx == 0) 2 else 1) {
                            db.epgProgramDao().deleteStagingBySource(targetStaging)
                            when (val condRes = httpClient.openStreamConditionalBufferedAsync(
                                url = candidateUrl,
                                userAgent = ua,
                                headers = headers,
                                etag = if (sendValidators) savedEtag else "",
                                lastModified = if (sendValidators) savedLastModified else "",
                                longGuideImport = true,
                                allowPrivateLan = zonePolicy.allowPrivateLan,
                                zonePolicy = zonePolicy,
                            )) {
                                ConditionalBufferedResult.NotModified -> {
                                    anyFeedSucceeded = true
                                    succeededFeedKeys.add(feedKey)
                                }
                                is ConditionalBufferedResult.Modified -> {
                                    val stats = ingestModifiedFeed(
                                        condRes,
                                        targetStaging,
                                        promoteToParentStaging,
                                        feedKey,
                                        feedUrl = candidateUrl,
                                        allowPrivateLan = zonePolicy.allowPrivateLan,
                                    )
                                    val kept = if (commitSingleFeed) {
                                        commitStagedEpgLocked(stats.programsKept)
                                    } else {
                                        stats.programsKept
                                    }
                                    anyFeedSucceeded = true
                                    anyModified = true
                                    // Lower feeds only hold what this one left free, so they are read again too.
                                    reuseValidators = false
                                    if (!usedBackup && feedKey in refreshedBodyKeys) {
                                        feedValidators[feedKey] = "$feedKey\t${condRes.etag}\t${condRes.lastModified}"
                                    } else {
                                        feedValidators.remove(feedKey)
                                    }
                                    latestEtag = if (singleFeed && !usedBackup) condRes.etag else ""
                                    latestLastMod = if (singleFeed && !usedBackup) condRes.lastModified else ""
                                    if (stats.programsKept == 0 && stats.programsParsedRaw == 0 && stats.programsSkipped == 0) {
                                        emptyXmltvFeedCount++
                                    }
                                    totalParsedRaw += stats.programsParsedRaw
                                    totalUnmatchedChannel += stats.programsUnmatchedChannel
                                    totalKept += kept
                                }
                            }
                        }
                        return
                    } catch (exc: Exception) {
                        runCatching { withContext(NonCancellable) { db.epgProgramDao().deleteStagingBySource(targetStaging) } }
                        if (exc is CancellationException) throw exc
                        if (isXmltvLimitExceeded(exc)) throw exc
                        lastErr = exc
                    }
                }
                if (lastErr != null) throw lastErr
            }

            if (singleFeed) {
                val feedRes = runCatching {
                    fetchAndStageFeedWithFallback(
                        epgUrl = epgUrls.single(),
                        promoteToParentStaging = false,
                        commitSingleFeed = true,
                    )
                }
                feedRes.onFailure { exc ->
                    runCatching { withContext(NonCancellable) { db.epgProgramDao().deleteStagingBySource(stagingId) } }
                    if (exc is CancellationException) throw exc
                    feedErrors.add(providerError(exc, secrets))
                }
                // This commit removed the rows of any other feed.
                if (totalKept > 0 && readFeedValidators().isNotEmpty()) saveFeedValidators("")
            } else {
                try {
                    db.epgProgramDao().deleteStagingBySource(stagingId)
                    db.epgProgramDao().deleteStagingBySource(feedStagingId)
                    for (epgUrl in keys.keys) {
                        val feedRes = runCatching {
                            fetchAndStageFeedWithFallback(
                                epgUrl = epgUrl,
                                promoteToParentStaging = true,
                                commitSingleFeed = false,
                            )
                        }
                        feedRes.onFailure { exc ->
                            runCatching { withContext(NonCancellable) { db.epgProgramDao().deleteStagingBySource(feedStagingId) } }
                            if (exc is CancellationException) throw exc
                            feedErrors.add(providerError(exc, secrets))
                        }
                    }
                    totalKept = commitStagedEpgLocked(totalKept)
                    if (totalKept > 0) saveFeedValidators((listOf(requestScope) + feedValidators.values).joinToString("\n"))
                } catch (c: CancellationException) {
                    runCatching {
                        withContext(NonCancellable) {
                            db.epgProgramDao().deleteStagingBySource(stagingId)
                            db.epgProgramDao().deleteStagingBySource(feedStagingId)
                        }
                    }
                    throw c
                }
            }

            if (totalKept > 0) {
                // Publish in reverse feed-priority order so higher-priority feeds win any legacy fallback lookup (P1-39).
                val orderedPendingIds = LinkedHashMap<Long, Map<String, String>>(pendingIds.size)
                for (fk in keys.values.reversed()) {
                    pendingIds[fk]?.let { orderedPendingIds[fk] = it }
                }
                StreamUrlResolver.publishProgrammeIds(source.id, orderedPendingIds)
                val partialSuccess = emptyXmltvFeedCount > 0 || feedErrors.isNotEmpty()
                val latestEpgSecrets = secretProvider.getSecrets(source.id)
                if (!partialSuccess && scope != latestEpgSecrets.epgCacheScope) {
                    secretProvider.setSecrets(source.id, latestEpgSecrets.copy(epgCacheScope = scope))
                }
                val warnMsg = feedErrors.firstOrNull()
                    ?: if (emptyXmltvFeedCount > 0 && existingCount > 0) emptyXmltvPreservedMessage() else ""
                EpgSyncOutcome(
                    keptCount = totalKept,
                    committedNewPrograms = true,
                    etag = if (partialSuccess) source.epgEtag else latestEtag,
                    lastModified = if (partialSuccess) source.epgLastModified else latestLastMod,
                    errorMessage = warnMsg,
                    parsedRawCount = totalParsedRaw,
                    unmatchedChannelCount = totalUnmatchedChannel,
                    epgConfigured = true,
                    emptyFeedReturned = emptyXmltvFeedCount > 0,
                )
            } else if (!anyModified && anyFeedSucceeded && feedErrors.isEmpty()) {
                EpgSyncOutcome(
                    keptCount = existingCount,
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    epgConfigured = true,
                )
            } else {
                val warnMsg = feedErrors.firstOrNull()
                    ?: if (existingCount > 0) emptyXmltvPreservedMessage() else ""
                EpgSyncOutcome(
                    keptCount = existingCount,
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    errorMessage = warnMsg,
                    parsedRawCount = totalParsedRaw,
                    unmatchedChannelCount = totalUnmatchedChannel,
                    epgConfigured = true,
                    emptyFeedReturned = emptyXmltvFeedCount > 0,
                )
            }
        }.getOrElse { exc ->
            withContext(NonCancellable) {
                runCatching { db.epgProgramDao().deleteStagingBySource(feedStagingId) }
                runCatching { db.epgProgramDao().deleteStagingBySource(stagingId) }
                runCatching { db.epgProgramDao().deleteBySource(feedStagingId) }
                runCatching { db.epgProgramDao().deleteBySource(stagingId) }
            }
            if (exc is CancellationException) throw exc
            val safeErr = providerError(exc, secrets)
            EpgSyncOutcome(
                keptCount = existingCount,
                etag = source.epgEtag,
                lastModified = source.epgLastModified,
                errorMessage = safeErr,
                epgConfigured = true,
            )
        }
    }
}
