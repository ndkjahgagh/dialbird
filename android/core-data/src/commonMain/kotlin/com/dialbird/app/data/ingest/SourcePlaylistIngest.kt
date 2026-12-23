package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelStagingEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runWithDeferredFtsRebuild
import com.dialbird.app.data.db.toStaging
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.ProviderQuota
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.use

/** Use exactly the text presented in the picker for comparisons on every provider. */
internal fun providerGroupLabel(raw: String): String =
    SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(raw))

/** Shared mutable context for a single source playlist ingest run. */
internal class PlaylistIngestContext(
    val source: PlaylistSourceEntity,
    val secrets: SourceSecrets,
    val ua: String,
    val stagingId: String,
    val configuredMax: Int,
    val resolvedPrevSourceCount: Int,
    val allowedGroupKeys: Set<String>,
    val primaryMapper: (MappedChannelCandidate) -> ChannelEntity?,
    val originalMapper: (MappedChannelCandidate) -> ChannelEntity?,
    val prefetchedDispatcharrPlaylist: ByteArray?,
    private val db: DialbirdDatabase,
    private val msg: (SyncStringKey, String) -> String,
    private val pluralMsg: (SyncStringKey, Int, String) -> String,
    val filterDsl: com.dialbird.app.data.mapping.SourceFilterDsl.CompiledFilter? = null,
    val udpxyBaseUrl: String? = null,
    private val pruneCandidates: MutableSet<String>? = null,
    val preferenceIds: Set<String> = emptySet(),
    val protectedIds: Set<String> = emptySet(),
    /** Runs inside the commit transaction, before stored channel rows are replaced. */
    val onCatalogCommit: () -> Unit = {},
) {
    var remapped = ChannelIdRemapper.Effects()
    var unresolvedIds = emptySet<String>()
    var sawVisible: Boolean = false
    var rawCount: Int = 0
    var fallbackNotice: String = ""

    private var parsedBeforeFilter = 0

    fun guardEmptyCatalogOverwrite(parsed: Int = parsedBeforeFilter) {
        if (parsed > 0 && rawCount == 0 && (allowedGroupKeys.isNotEmpty() || filterDsl != null)) {
            throw IOException(pluralMsg(SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN, parsed,
                "Read $parsed live entries. No channels match your selected groups or filter."))
        }
        // D-H1: Never wipe a previously populated source when provider returns 0 channels.
        if (resolvedPrevSourceCount > 0 && rawCount == 0) {
            throw IOException(msg(SyncStringKey.ERR_INVALID_PLAYLIST, "Invalid playlist. Existing catalog retained."))
        }
    }

    private var lastGroup: String? = null
    private var lastGroupAccepted = false

    fun acceptsGroup(raw: String): Boolean {
        if (allowedGroupKeys.isEmpty()) return true
        if (lastGroup != raw) {
            lastGroupAccepted = SourceGroupFilter.shouldInclude(providerGroupLabel(raw), allowedGroupKeys)
            lastGroup = raw
        }
        return lastGroupAccepted
    }

    fun mapChannel(candidate: MappedChannelCandidate, m3u: M3uChannelStorage? = null): ChannelEntity? {
        parsedBeforeFilter++
        if (!acceptsGroup(candidate.rawGroup)) return null
        if (source.sourceType != SourceType.DISPATCHARR.name &&
            filterDsl != null &&
            !filterDsl.matches(candidate.rawGroup, candidate.title)
        ) return null
        rawCount++
        primaryMapper(candidate)?.let { return it }
        if (source.classificationMode == ClassificationMode.CURATED_PASSTHROUGH.name) return null

        // Smart rejection is not evidence that a provider removed a channel. Keep only
        // saved IDs in memory, and never claim an M3U ID or persist a rejected stream.
        val fallback = !sawVisible || allowedGroupKeys.isNotEmpty()
        val tracking = !pruneCandidates.isNullOrEmpty()
        val trackM3u = m3u != null && (tracking || m3u.hasInstalledRows)
        val original = if (fallback || trackM3u) originalMapper(candidate) else null
        if (tracking && pruneCandidates != null) {
            val id = original?.channelId ?: SmartChannelMapper.makeDeterministicChannelId(
                source.id, candidate.identityKey.ifBlank { candidate.streamRef },
            )
            pruneCandidates.remove(id)
        }
        if (trackM3u && original != null) m3u?.preserveFilteredIds(original, pruneCandidates)
        return if (fallback) original?.copy(visibility = "import_fallback") else null
    }

    private suspend fun restoreSelectedGroups(): Int {
        // SQL NOCASE only folds ASCII. Compare the same Unicode keys as the picker,
        // then update the exact stored spellings in batches below SQLite's bind limit.
        val dao = db.channelDao()
        val groups = dao.stagedGroupVisibility(stagingId)
        val visibleKeys = groups.filter { it.hasVisible }.mapTo(hashSetOf()) { SourceGroupFilter.normalizeKey(it.rawGroup) }
        val unmatched = groups.map { it.rawGroup }.filter { SourceGroupFilter.normalizeKey(it) !in visibleKeys }
        return unmatched.chunked(450).sumOf { dao.restoreUnmatchedStagingGroups(stagingId, it) }
    }

    suspend fun finishGroups(visible: Int): Int {
        if (visible > 0) {
            // Apply the existing empty-lineup fallback per explicit group. A smart match in
            // another group must not hide a whole selected market, or revive rejected peers.
            val restored = if (allowedGroupKeys.isNotEmpty() &&
                source.classificationMode != ClassificationMode.CURATED_PASSTHROUGH.name
            ) restoreSelectedGroups() else 0
            db.channelDao().discardStagingFallback(stagingId)
            return visible + restored
        }
        val count = db.channelDao().keepStagingOriginalGroups(stagingId)
        // Only treat zero-channel outcomes as a sync warning; graceful fallback to original groups is informational, not an error.
        fallbackNotice = when {
            count > 0 -> ""
            rawCount > 0 -> pluralMsg(SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN, rawCount, "Read $rawCount live entries. None could be shown.")
            else -> ""
        }
        return count
    }

    val authenticated: suspend (XtreamAccountInfo) -> Unit = { account ->
        val allowed = account.maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
        db.playlistSourceDao().saveVerifiedLimit(source.id, allowed, minOf(configuredMax, allowed))
    }
}

/**
 * Per-source-type playlist sync outputs returned from [SourcePlaylistIngest] to [SyncRepository].
 */
internal data class SourcePlaylistOutcome(
    val effectiveMaxConn: Int,
    val accountExpiry: Long?,
    val newPlaylistEtag: String,
    val newPlaylistLastMod: String,
    val newServerTz: String,
    val preferredXtreamDnsIndex: Int = 0,
    val visibleCount: Int,
    val freshCatalog: Boolean = true,
    val replayWarning: String = "",
    val discoveredEpgUrls: List<String> = emptyList(),
    val inlineGuideOutcome: EpgSyncOutcome? = null,
)

/**
 * Phase 2 (`R1`): Per-source-type playlist ingestion extracted from `SyncRepository.syncPlaylistLocked`
 * so each [SourceType] has a small, self-contained suspend function instead of one monolithic state machine.
 */
internal class SourcePlaylistIngest(
    private val db: DialbirdDatabase,
    private val secretProvider: SourceSecretProvider,
    private val httpClient: IptvHttpClient,
    private val localDocumentOpener: LocalDocumentOpener?,
    private val xtreamClient: XtreamClient,
    private val hdHomeRunClient: HdHomeRunClient,
    private val dispatcharrClient: DispatcharrClient,
    private val guidePublications: MutableStateFlow<Long>,
    private val msg: (SyncStringKey, String) -> String,
    private val pluralMsg: (SyncStringKey, Int, String) -> String,
    private val persistStreamStorageKeyPreCommit: (sourceId: String, initialKey: String, targetKey: String, keyRotated: Boolean) -> Unit,
    private val remapChannelIdsLocked: suspend (Map<String, String>) -> ChannelIdRemapper.Effects,
    private val retryTransient: suspend (maxRetries: Int, block: suspend () -> Any?) -> Any?,
) {
    private fun isLocalPlaylistDocument(url: String): Boolean =
        localDocumentOpener?.handles(url) == true || LocalPlaylistReference.isLocal(url)

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> retryOnTransientStreamAbort(
        maxRetries: Int = 2,
        block: suspend () -> T,
    ): T = retryTransient(maxRetries) { block() } as T

    suspend fun syncXtream(ctx: PlaylistIngestContext): SourcePlaylistOutcome {
        val source = ctx.source
        val secrets = ctx.secrets
        val stagingId = ctx.stagingId
        val batch = ArrayList<ChannelStagingEntity>(500)
        val seenIds = HashSet<String>()
        var vis = 0

        suspend fun acceptXtreamCandidate(cand: MappedChannelCandidate) {
            val ent = ctx.mapChannel(cand)
            if (ent != null && seenIds.add(ent.channelId)) {
                if (ent.visibility == "visible") {
                    ctx.sawVisible = true
                    vis++
                }
                batch.add(ent.toStaging(stagingId))
                if (batch.size >= 500) {
                    db.channelDao().insertStagingBatch(batch)
                    batch.clear()
                }
            }
        }

        suspend fun ingestXtreamAttempt(backupDnsIndex: Int, scoped: Boolean = true): XtreamStreamingStats {
            batch.clear()
            seenIds.clear()
            vis = 0
            ctx.sawVisible = false
            ctx.rawCount = 0
            ctx.fallbackNotice = ""
            try {
                db.channelDao().deleteStagingBySource(stagingId)
                val stats = xtreamClient.fetchXtreamSourceStreamingAtDnsIndexAsync(
                    sourceId = source.id,
                    secrets = secrets,
                    userAgent = ctx.ua,
                    includeSportsReplayVod = source.includeSportsReplayVod,
                    backupDnsIndex = backupDnsIndex,
                    allowedGroupKeys = if (scoped) ctx.allowedGroupKeys else emptySet(),
                    onAuthenticated = ctx.authenticated,
                    onLiveCandidate = ::acceptXtreamCandidate,
                )
                if (batch.isNotEmpty()) {
                    db.channelDao().insertStagingBatch(batch)
                    batch.clear()
                }
                return db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                    ctx.guardEmptyCatalogOverwrite()
                    vis = ctx.finishGroups(vis)
                    val xtreamRemap = if (ctx.resolvedPrevSourceCount > 0) {
                        ChannelIdRemapper.computeRemapByStreamRef(db, source.id, seenIds, ctx.preferenceIds)
                    } else {
                        emptyMap()
                    }
                    ctx.onCatalogCommit()
                    db.channelDao().commitStagingChannels(stagingId, source.id)
                    db.playlistSourceDao().saveProvisionalCounts(source.id, ctx.rawCount, vis)
                    ctx.remapped = remapChannelIdsLocked(xtreamRemap)
                    if (!stats.replayRefreshFailed) {
                        db.sportsReplayDao().replaceSourceReplays(source.id, stats.sportsReplays)
                    }
                    stats
                }
            } catch (e: Exception) {
                batch.clear()
                runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
                if (scoped && e is UnsupportedLiveCategory) {
                    // This provider ignores category_id. Start over with clean staging, keeping the
                    // local allowlist in mapChannel even when we must read the entire response.
                    SyncRequests.checkActiveSuspend()
                    return ingestXtreamAttempt(backupDnsIndex, scoped = false)
                }
                throw e
            }
        }

        var usedXtreamDnsIndex = 0
        val xtreamCandidates = StreamUrlResolver.resolveXtreamBaseCandidates(secrets)
        val fetchStats = try {
            retryOnTransientStreamAbort { ingestXtreamAttempt(backupDnsIndex = 0) }
        } catch (primaryErr: Exception) {
            if (primaryErr is CancellationException) throw primaryErr
            if (xtreamCandidates.size <= 1 || primaryErr.message == "HTTP 429") {
                throw primaryErr
            }
            var succeededStats: XtreamStreamingStats? = null
            var lastBackupErr: Exception = primaryErr
            for (idx in 1 until xtreamCandidates.size) {
                try {
                    succeededStats = retryOnTransientStreamAbort(maxRetries = 1) { ingestXtreamAttempt(backupDnsIndex = idx) }
                    usedXtreamDnsIndex = idx
                    break
                } catch (e: Exception) {
                    if (e is CancellationException || e.message == "HTTP 429") throw e
                    lastBackupErr = e
                }
            }
            succeededStats ?: throw lastBackupErr
        }
        val latestXtreamSecrets = secretProvider.getSecrets(source.id)
        if (latestXtreamSecrets.configuredMaxConnections == null) {
            secretProvider.setSecrets(source.id, latestXtreamSecrets.copy(configuredMaxConnections = ctx.configuredMax))
        }
        val effectiveMaxConn = minOf(ctx.configuredMax, fetchStats.accountInfo.maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT))
        val replayWarning = if (fetchStats.replayRefreshFailed) {
            msg(SyncStringKey.ERR_REPLAY_INCOMPLETE, "Replay refresh incomplete. Existing replays retained.")
        } else {
            ""
        }
        return SourcePlaylistOutcome(
            effectiveMaxConn = effectiveMaxConn,
            accountExpiry = fetchStats.accountInfo.expiryEpochSec,
            newPlaylistEtag = source.playlistEtag,
            newPlaylistLastMod = source.playlistLastModified,
            newServerTz = fetchStats.accountInfo.serverTimezone,
            preferredXtreamDnsIndex = usedXtreamDnsIndex,
            visibleCount = vis,
            replayWarning = replayWarning,
        )
    }

    suspend fun syncStalker(ctx: PlaylistIngestContext): SourcePlaylistOutcome {
        val source = ctx.source
        val secrets = ctx.secrets
        val stagingId = ctx.stagingId
        val stalkerKeyRotated = secrets.streamStorageKey.isBlank()
        val secured = if (stalkerKeyRotated) {
            secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
        } else {
            secrets
        }
        val cipher = StreamFieldCipher(secured.streamStorageKey)
        val portal = StalkerPortal(secured, ctx.ua, httpClient).connectAsync()
        val batch = ArrayList<ChannelStagingEntity>(500)
        val epgIds = mutableMapOf<String, String>()
        val seenGuideIds = HashSet<String>()
        val seen = HashSet<String>()
        var visibleCount = 0
        try {
            db.channelDao().deleteStagingBySource(stagingId)
            portal.channelsAsync { candidate, command ->
                SyncRequests.checkActive()
                val portalId = candidate.streamRef.removePrefix("stalker:")
                val channel = ctx.mapChannel(candidate)?.let {
                    // tvgIdLower is already private to this channel. Keep the number so an XMLTV
                    // feed configured for this portal can still match it.
                    if (it.tvgId.isBlank()) it.copy(tvgId = SmartChannelMapper.sanitizeMetadataField(portalId)) else it
                }
                if (channel != null && seen.add(channel.channelId)) {
                    if (seenGuideIds.add(channel.tvgIdLower)) epgIds[portalId] = channel.tvgIdLower
                    if (channel.visibility == "visible") {
                        ctx.sawVisible = true
                        visibleCount++
                    }
                    batch += channel.copy(streamRef = cipher.seal(command)).toStaging(stagingId)
                    if (batch.size == 500) {
                        db.channelDao().insertStagingBatch(batch)
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) {
                db.channelDao().insertStagingBatch(batch)
                batch.clear()
            }
            db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                ctx.guardEmptyCatalogOverwrite()
                visibleCount = ctx.finishGroups(visibleCount)
                // Stage 2: Durably persist streamStorageKey BEFORE committing live rows so published
                // sealed rows can never outlive an unpersisted key, while failed fetches never mutate Keystore.
                persistStreamStorageKeyPreCommit(
                    source.id,
                    secrets.streamStorageKey,
                    secured.streamStorageKey,
                    stalkerKeyRotated,
                )
                ctx.onCatalogCommit()
                db.channelDao().commitStagingChannels(stagingId, source.id)
                db.playlistSourceDao().saveProvisionalCounts(source.id, ctx.rawCount, visibleCount)
            }
        } catch (e: Exception) {
            batch.clear()
            runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
            throw e
        }
        var replayWarning = ""
        try {
            val replays = if (source.includeSportsReplayVod) portal.sportsReplaysAsync(source.id, cipher::seal) else emptyList()
            db.sportsReplayDao().replaceSourceReplays(source.id, replays)
        } catch (_: IOException) {
            replayWarning = msg(SyncStringKey.ERR_PORTAL_REPLAYS_UNAVAILABLE, "Portal replay catalog unavailable. Existing sports replays retained.")
        }
        val inlineGuideOutcome = if (secured.epgUrl.isBlank()) {
            EpgSyncCoordinator.syncStalkerInlineGuideLocked(
                db = db,
                source = source,
                portal = portal,
                epgIds = epgIds,
                onPublished = { guidePublications.update { it + 1 } },
                unavailableMessage = {
                    msg(
                        SyncStringKey.ERR_PORTAL_GUIDE_UNAVAILABLE,
                        "Portal guide unavailable. You can add an XMLTV URL.",
                    )
                },
            )
        } else {
            null
        }
        return SourcePlaylistOutcome(
            effectiveMaxConn = ctx.configuredMax,
            accountExpiry = source.accountExpiryEpochSec,
            newPlaylistEtag = source.playlistEtag,
            newPlaylistLastMod = source.playlistLastModified,
            newServerTz = source.serverTimezone,
            visibleCount = visibleCount,
            replayWarning = replayWarning,
            inlineGuideOutcome = inlineGuideOutcome,
        )
    }

    private suspend fun canUseM3uConditionalCache(
        source: PlaylistSourceEntity,
        storedSecrets: SourceSecrets,
        cipher: StreamFieldCipher,
        hasExistingChannels: Boolean,
        keyRotated: Boolean,
    ): Boolean {
        val sampleRef = if (hasExistingChannels && !keyRotated) db.channelDao().sampleSealedStreamRef(source.id) else null
        val keyMatchesRows = sampleRef == null || runCatching {
            cipher.open(sampleRef, allowLegacyV1WithoutAad = true)
        }.isSuccess
        val sampleReplayRef = if (hasExistingChannels && !keyRotated && keyMatchesRows) {
            db.sportsReplayDao().sampleSealedStreamRef(source.id)
        } else {
            null
        }
        val replaysKeyMatch = sampleReplayRef == null || runCatching {
            cipher.open(sampleReplayRef, allowLegacyV1WithoutAad = true)
        }.isSuccess
        fun hasUnexpandableField(raw: String): Boolean {
            if (raw.isEmpty()) return false
            val plain = runCatching {
                cipher.open(raw, allowLegacyPlaintext = true, allowLegacyV1WithoutAad = true)
            }.getOrNull() ?: return false
            return StreamUrlResolver.hasUnexpandablePlaceholder(plain, storedSecrets)
        }
        val canCheckPlaceholders = hasExistingChannels && !keyRotated && keyMatchesRows && replaysKeyMatch &&
            (source.playlistEtag.isNotBlank() || source.playlistLastModified.isNotBlank()) &&
            !db.channelDao().needsStreamProtection(source.id) &&
            !db.sportsReplayDao().needsStreamProtection(source.id)
        val hasLegacyPlaceholder = canCheckPlaceholders &&
            db.channelDao().storedChannelRefs(source.id).any { refs ->
                hasUnexpandableField(refs.streamRef) ||
                    hasUnexpandableField(refs.catchupSource) ||
                    hasUnexpandableField(refs.drmLicenseRef)
            }
        return canCheckPlaceholders && !hasLegacyPlaceholder
    }

    suspend fun syncM3u(ctx: PlaylistIngestContext): SourcePlaylistOutcome {
        val source = ctx.source
        val secrets = ctx.secrets
        val stagingId = ctx.stagingId
        val url = secrets.playlistUrl.trim()
        require(url.isNotEmpty()) { msg(SyncStringKey.ERR_PLAYLIST_URL_BLANK, "Playlist URL is blank") }
        val hasExistingChannels = ctx.resolvedPrevSourceCount > 0
        val keyRotated = secrets.streamStorageKey.isBlank()
        val storedSecrets = if (keyRotated) {
            secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
        } else {
            secrets
        }
        val allowLanM3u = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, storedSecrets)
        val cipher = StreamFieldCipher(storedSecrets.streamStorageKey)
        val tokenContext = StreamUrlResolver.buildRedactionContext(source.id, storedSecrets)
        var detectedXtreamProbeSecrets: SourceSecrets? = null

        fun tryCaptureXtreamProbe(streamRef: String) {
            if (detectedXtreamProbeSecrets != null) return
            val expanded = StreamUrlResolver.expandTokens(streamRef, storedSecrets)
            val parsed = expanded.toParsedHttpUrlOrNull() ?: return
            val segs = parsed.pathSegments
            val liveIdx = segs.indexOfFirst { it.equals("live", ignoreCase = true) }
            if (liveIdx < 0 || liveIdx + 3 >= segs.size) return
            val user = segs[liveIdx + 1].trim()
            val pass = segs[liveIdx + 2].trim()
            val streamLeaf = segs[liveIdx + 3].substringBefore('.').trim()
            if (user.isEmpty() || pass.isEmpty() || streamLeaf.isEmpty()) return
            val portSuffix = if ((parsed.scheme.equals("http", true) && parsed.port == 80) ||
                (parsed.scheme.equals("https", true) && parsed.port == 443)
            ) "" else ":${parsed.port}"
            val hostFormatted = if (':' in parsed.host && !parsed.host.startsWith("[")) "[${parsed.host}]" else parsed.host
            val prefixPath = if (liveIdx > 0) "/" + segs.subList(0, liveIdx).joinToString("/") else ""
            val baseUrl = "${parsed.scheme.lowercase()}://$hostFormatted$portSuffix$prefixPath"
            val urlAllowed = if (allowLanM3u) {
                StreamUrlResolver.isSafeHttpUrl(baseUrl)
            } else {
                StreamUrlResolver.isPublicNonLanHttpUrl(baseUrl)
            }
            if (!urlAllowed) return
            detectedXtreamProbeSecrets = SourceSecrets(
                xtreamBaseUrl = baseUrl,
                xtreamUsername = user,
                xtreamPassword = pass,
            )
        }

        suspend fun parseAndCommit(stream: BufferedSource): Pair<M3uStreamStats, Int> {
            val storage = M3uChannelStorage(db.channelDao().storedIdentities(source.id), storedSecrets, source.id, ctx.protectedIds)
            val batch = ArrayList<ChannelStagingEntity>(500)
            val seenIds = HashSet<String>()
            var visible = 0
            ctx.rawCount = 0
            ctx.sawVisible = false
            ctx.fallbackNotice = ""
            try {
                db.channelDao().deleteStagingBySource(stagingId)
                val udpxyBase = ctx.udpxyBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
                val udpxyRewrite: ((String) -> String)? = if (udpxyBase != null && allowLanM3u) {
                    { raw ->
                        com.dialbird.app.data.config.UdpxyRewritePolicy.rewriteIfEligible(raw, udpxyBase, allowPrivateLan = true) ?: raw
                    }
                } else {
                    null
                }
                val stats = M3uStreamParser.parseStreamingWithCommunityFallbackAsync(
                    stream,
                    tokenContext,
                    includeSportsReplayVod = source.includeSportsReplayVod,
                    allowPrivateLan = allowLanM3u,
                    lanOrigin = if (allowLanM3u) XtreamClient.lanPinForUrl(storedSecrets.playlistUrl) else null,
                    rewriteStreamUrl = udpxyRewrite,
                    acceptLiveGroup = if (ctx.allowedGroupKeys.isEmpty()) null else ctx::acceptsGroup,
                ) { candidate ->
                    tryCaptureXtreamProbe(candidate.streamRef)
                    val mapped = ctx.mapChannel(candidate, storage)
                    if (mapped != null && seenIds.add(mapped.channelId)) {
                        val row = storage.prepareForStaging(mapped)
                        if (row.visibility == "visible") {
                            ctx.sawVisible = true
                            visible++
                        }
                        batch.add(row.toStaging(stagingId))
                        if (batch.size >= 500) {
                            db.channelDao().insertStagingBatch(batch)
                            batch.clear()
                        }
                    }
                }
                if (stats.truncated) throw IOException(msg(SyncStringKey.ERR_PLAYLIST_CATALOG_LIMIT, "Playlist exceeds the catalog limit. Existing channels retained."))
                if (batch.isNotEmpty()) {
                    db.channelDao().insertStagingBatch(batch)
                    batch.clear()
                }
                return db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                    ctx.guardEmptyCatalogOverwrite(stats.parsedCount)
                    visible = ctx.finishGroups(visible)
                    if ((stats.parsedCount == 0 && stats.discoveredReplays.isEmpty() && !stats.validHeader) ||
                        (hasExistingChannels && stats.parsedCount == 0 && stats.discoveredReplays.isEmpty())
                    ) {
                        throw IOException(msg(SyncStringKey.ERR_INVALID_PLAYLIST, "Invalid playlist. Existing catalog retained."))
                    }
                    val replays = stats.discoveredReplays.map { it.copy(streamRef = cipher.seal(it.streamRef)) }
                    ctx.unresolvedIds = storage.resolveStagedMoves(db, stagingId, ctx.preferenceIds)
                    // Stage 2: Durably persist streamStorageKey BEFORE atomic Room commit so published
                    // sealed rows never reference a lost key (while failed fetches/parses never mutate Keystore).
                    persistStreamStorageKeyPreCommit(
                        source.id,
                        secrets.streamStorageKey,
                        storedSecrets.streamStorageKey,
                        keyRotated,
                    )
                    ctx.onCatalogCommit()
                    db.channelDao().commitStagingChannels(stagingId, source.id)
                    ctx.remapped = remapChannelIdsLocked(storage.filteredRemaps(db, ctx.allowedGroupKeys.isNotEmpty() || ctx.filterDsl != null, ctx.preferenceIds))
                    db.playlistSourceDao().saveProvisionalCounts(source.id, ctx.rawCount, visible)
                    db.sportsReplayDao().replaceSourceReplays(source.id, replays)
                    stats to visible
                }
            } catch (e: Exception) {
                batch.clear()
                runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
                throw e
            }
        }

        var newPlaylistEtag = source.playlistEtag
        var newPlaylistLastMod = source.playlistLastModified
        val result = if (isLocalPlaylistDocument(url)) {
            val opener = localDocumentOpener?.takeIf { it.handles(url) }
                ?: throw IOException(msg(SyncStringKey.ERR_LOCAL_DOC_UNAVAILABLE, "Local document access unavailable"))
            require(opener.hasPersistedReadPermission(url)) {
                msg(SyncStringKey.ERR_SELECT_DOC_AGAIN, "Select the playlist document again to grant read access")
            }
            newPlaylistEtag = ""
            newPlaylistLastMod = ""
            opener.openBufferedSource(url)?.use { parseAndCommit(it) }
                ?: throw IOException(msg(SyncStringKey.ERR_PLAYLIST_DOC_UNAVAILABLE, "Playlist document unavailable"))
        } else {
            val canUseCache = canUseM3uConditionalCache(source, storedSecrets, cipher, hasExistingChannels, keyRotated)
            retryOnTransientStreamAbort {
                when (
                    val response = httpClient.openStreamConditionalBufferedAsync(
                        url,
                        ctx.ua,
                        StreamUrlResolver.safeCustomHeadersForUrl(url, storedSecrets),
                        etag = if (canUseCache) source.playlistEtag else "",
                        lastModified = if (canUseCache) source.playlistLastModified else "",
                        longGuideImport = true,
                        allowPrivateLan = allowLanM3u,
                    )
                ) {
                    ConditionalBufferedResult.NotModified -> null
                    is ConditionalBufferedResult.Modified -> {
                        val committed = response.response.use { parseAndCommit(it.source) }
                        newPlaylistEtag = response.etag
                        newPlaylistLastMod = response.lastModified
                        committed
                    }
                }
            }
        }

        var freshCatalog = true
        var visibleCount = source.lastSyncChannelCount
        var replayWarning = ""
        val discoveredEpgUrls = mutableListOf<String>()
        if (result == null) {
            freshCatalog = false
            discoveredEpgUrls.addAll(
                storedSecrets.discoveredEpgUrls.filter {
                    if (allowLanM3u) StreamUrlResolver.isSafeHttpUrl(it) else StreamUrlResolver.isPublicNonLanHttpUrl(it)
                },
            )
        } else {
            val (stats, visible) = result
            if (stats.insecureLiveEntries > 0 && StreamUrlResolver.isStrictHttpsCredentialsEnabled()) {
                replayWarning = pluralMsg(
                    SyncStringKey.PLURAL_INSECURE_LIVE_ENTRIES,
                    stats.insecureLiveEntries,
                    "Playback requires HTTPS for ${stats.insecureLiveEntries} credentialed channel addresses. Ask your provider for secure stream URLs.",
                )
            }
            visibleCount = visible
            discoveredEpgUrls.addAll(stats.discoveredEpgUrls)
            val safeUrls = discoveredEpgUrls.filter {
                if (allowLanM3u) StreamUrlResolver.isSafeHttpUrl(it) else StreamUrlResolver.isPublicNonLanHttpUrl(it)
            }.distinct().take(4)
            val latestM3uPost = secretProvider.getSecrets(source.id)
            if (safeUrls != latestM3uPost.discoveredEpgUrls) {
                secretProvider.setSecrets(
                    source.id,
                    latestM3uPost.copy(discoveredEpgUrls = safeUrls),
                )
            }
        }
        val probedServerTz = detectedXtreamProbeSecrets?.let { probeSecrets ->
            try {
                xtreamClient.checkAccount(probeSecrets, ctx.ua).serverTimezone.trim()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                ""
            }
        }.orEmpty()
        return SourcePlaylistOutcome(
            effectiveMaxConn = ctx.configuredMax,
            accountExpiry = source.accountExpiryEpochSec,
            newPlaylistEtag = newPlaylistEtag,
            newPlaylistLastMod = newPlaylistLastMod,
            newServerTz = probedServerTz.ifBlank { source.serverTimezone },
            visibleCount = visibleCount,
            freshCatalog = freshCatalog,
            replayWarning = replayWarning,
            discoveredEpgUrls = discoveredEpgUrls,
        )
    }

    suspend fun syncDispatcharr(ctx: PlaylistIngestContext): SourcePlaylistOutcome {
        val source = ctx.source
        val secrets = ctx.secrets
        val stagingId = ctx.stagingId
        // Dispatcharr is the single source of truth: no group filter, no smart mapper, no fallback.
        val cfg = DispatcharrConfig.fromSecrets(secrets)
            ?: throw IOException(
                msg(SyncStringKey.ERR_DISPATCHARR_URL_INVALID, "The Dispatcharr server address is missing or invalid. Edit the source."),
            )
        val hasExistingChannels = ctx.resolvedPrevSourceCount > 0
        val keyRotated = secrets.streamStorageKey.isBlank()
        val storedSecrets = if (keyRotated) {
            secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
        } else {
            secrets
        }
        val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.DISPATCHARR, storedSecrets)
        val cipher = StreamFieldCipher(storedSecrets.streamStorageKey)
        val tokenContext = StreamUrlResolver.buildRedactionContext(source.id, storedSecrets)
        val bytes = ctx.prefetchedDispatcharrPlaylist ?: dispatcharrClient.fetchPlaylistBytesAsync(cfg, ctx.ua)
        val fp = DispatcharrIngest.fingerprint(cfg, bytes)
        val sampleRef = if (hasExistingChannels && !keyRotated) db.channelDao().sampleSealedStreamRef(source.id) else null
        val keyMatchesRows = sampleRef == null || runCatching { StreamFieldCipher.open(sampleRef, storedSecrets) }.isSuccess
        val canUseCache = hasExistingChannels && !keyRotated && keyMatchesRows &&
            fp == source.playlistEtag && !db.channelDao().needsStreamProtection(source.id)
        var freshCatalog = true
        var visibleCount = source.lastSyncChannelCount
        if (canUseCache) {
            freshCatalog = false
        } else {
            var vis = 0
            val batch = ArrayList<ChannelStagingEntity>(500)
            val seenIds = HashSet<String>()
            val newIdByTvgLower = HashMap<String, String>()
            val newIdByNum = HashMap<Int, String?>()
            val titles = HashMap<String, String>()
            // Parse, seal, and stage OUTSIDE runWithDeferredFtsRebuild so UI writes are not blocked (P1-45).
            try {
                db.channelDao().deleteStagingBySource(stagingId)
                val stats = DispatcharrIngest.parsePlaylistAsync(
                    source = Buffer().write(bytes),
                    cfg = cfg,
                    redactionCtx = tokenContext,
                    allowPrivateLan = allowLan,
                ) { cand ->
                    SyncRequests.checkActive()
                    ctx.rawCount++
                    val ent = com.dialbird.app.data.mapping.SmartChannelMapper.mapDispatcharrCandidate(source, cand)
                    if (seenIds.add(ent.channelId)) {
                        titles[ent.channelId] = ent.title
                        if (ent.tvgIdLower.isNotBlank() && !ent.tvgIdLower.startsWith("dialbird-name:")) {
                            newIdByTvgLower[ent.tvgIdLower] = if (ent.tvgIdLower in newIdByTvgLower) "" else ent.channelId
                        }
                        ent.channelNumber?.let { num ->
                            if (newIdByNum.containsKey(num)) newIdByNum[num] = null else newIdByNum[num] = ent.channelId
                        }
                        ctx.sawVisible = true
                        vis++
                        batch.add(
                            ent.copy(
                                streamRef = cipher.seal(ent.streamRef),
                                streamReferer = cipher.seal(ent.streamReferer),
                                catchupSource = cipher.seal(ent.catchupSource),
                                drmLicenseRef = cipher.seal(ent.drmLicenseRef),
                                streamHeadersRef = cipher.seal(ent.streamHeadersRef),
                            ).toStaging(stagingId),
                        )
                        if (batch.size >= 500) {
                            db.channelDao().insertStagingBatch(batch)
                            batch.clear()
                        }
                    }
                }
                if (stats.truncated) {
                    throw IOException(msg(SyncStringKey.ERR_PLAYLIST_CATALOG_LIMIT, "Playlist exceeds the catalog limit. Existing channels retained."))
                }
                if (batch.isNotEmpty()) {
                    db.channelDao().insertStagingBatch(batch)
                    batch.clear()
                }
                val emptyValidDispatcharrExport = stats.isGenuinelyEmptyValidExport
                if (!emptyValidDispatcharrExport &&
                    ((stats.parsedCount == 0 && !stats.validHeader) || (hasExistingChannels && stats.parsedCount == 0))
                ) {
                    throw IOException(msg(SyncStringKey.ERR_INVALID_PLAYLIST, "Invalid playlist. Existing catalog retained."))
                }
                db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                    if (!emptyValidDispatcharrExport) {
                        ctx.guardEmptyCatalogOverwrite()
                    }
                    // Durably persist streamStorageKey BEFORE committing sealed rows (same contract as M3U).
                    persistStreamStorageKeyPreCommit(
                        source.id,
                        secrets.streamStorageKey,
                        storedSecrets.streamStorageKey,
                        keyRotated,
                    )
                    // Keep favorites/prefs when a channel's identity changes (e.g. auth mode switch) by
                    // re-pointing them via tvg-id (Dispatcharr default: the channel number) or number.
                    val dspRemap = if (hasExistingChannels) {
                        ChannelIdRemapper.computeRemapByTvgOrNumber(
                            db = db,
                            sourceId = source.id,
                            seenIds = seenIds,
                            newIdByTvgLower = newIdByTvgLower,
                            preferenceIds = ctx.preferenceIds,
                            newIdByNum = newIdByNum,
                            dispatcharrTitles = titles,
                        )
                    } else {
                        emptyMap()
                    }
                    ctx.onCatalogCommit()
                    db.channelDao().commitStagingChannels(stagingId, source.id)
                    db.playlistSourceDao().saveProvisionalCounts(source.id, ctx.rawCount, vis)
                    ctx.remapped = remapChannelIdsLocked(dspRemap)
                    db.sportsReplayDao().replaceSourceReplays(source.id, emptyList())
                }
            } catch (e: Exception) {
                batch.clear()
                runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
                throw e
            }
            visibleCount = vis
        }
        // Discovery describes aggregate tuners, not account capacity. Only probe on demand.
        val effectiveMaxConn = DispatcharrConnectionBudget.effective(secrets.configuredMaxConnections)
        if (source.providerConnectionLimit != null || source.maxConnections != effectiveMaxConn) {
            db.playlistSourceDao().clearVerifiedLimit(source.id, effectiveMaxConn)
        }
        return SourcePlaylistOutcome(
            effectiveMaxConn = effectiveMaxConn,
            accountExpiry = source.accountExpiryEpochSec,
            newPlaylistEtag = fp,
            newPlaylistLastMod = "",
            newServerTz = source.serverTimezone,
            visibleCount = visibleCount,
            freshCatalog = freshCatalog,
        )
    }

    suspend fun syncHdHomeRun(ctx: PlaylistIngestContext): SourcePlaylistOutcome {
        val source = ctx.source
        val secrets = ctx.secrets
        val stagingId = ctx.stagingId
        val host = hdHomeRunClient.normalizeBase(secrets.hdhomerunHost)
        require(host.isNotEmpty() && hdHomeRunClient.isValidLanBase(host)) {
            "HDHomeRun host must be a private LAN IP address or local hostname."
        }
        val lineup = hdHomeRunClient.fetchLineupAsync(host, ctx.ua)
        if (!lineup.discoverVerified && ctx.resolvedPrevSourceCount > 0) {
            throw IOException("HDHomeRun discovery failed; existing channels retained.")
        }
        val batch = ArrayList<ChannelStagingEntity>(128)
        val seenIds = HashSet<String>()
        val newIdByTvgLower = HashMap<String, String>()
        var vis = 0
        // Map and stage OUTSIDE runWithDeferredFtsRebuild so UI writes are not blocked (P1-45).
        try {
            db.channelDao().deleteStagingBySource(stagingId)
            for (cand in lineup.candidates) {
                SyncRequests.checkActive()
                val ent = ctx.mapChannel(cand)
                if (ent != null && seenIds.add(ent.channelId)) {
                    if (ent.tvgIdLower.isNotEmpty() && !ent.tvgIdLower.startsWith("dialbird-name:") && ent.tvgIdLower !in newIdByTvgLower) {
                        newIdByTvgLower[ent.tvgIdLower] = ent.channelId
                    }
                    if (ent.visibility == "visible") {
                        ctx.sawVisible = true
                        vis++
                    }
                    batch.add(ent.toStaging(stagingId))
                    if (batch.size >= 500) {
                        db.channelDao().insertStagingBatch(ArrayList(batch))
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) {
                db.channelDao().insertStagingBatch(batch)
                batch.clear()
            }
            db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                ctx.guardEmptyCatalogOverwrite()
                vis = ctx.finishGroups(vis)
                val hdhrRemap = if (ctx.resolvedPrevSourceCount > 0) {
                    ChannelIdRemapper.computeRemapByTvgOrNumber(
                        db = db,
                        sourceId = source.id,
                        seenIds = seenIds,
                        newIdByTvgLower = newIdByTvgLower,
                        preferenceIds = ctx.preferenceIds,
                    )
                } else {
                    emptyMap()
                }
                ctx.onCatalogCommit()
                db.channelDao().commitStagingChannels(stagingId, source.id)
                db.playlistSourceDao().saveProvisionalCounts(source.id, ctx.rawCount, vis)
                ctx.remapped = remapChannelIdsLocked(hdhrRemap)
                db.sportsReplayDao().replaceSourceReplays(source.id, emptyList())
            }
        } catch (e: Exception) {
            batch.clear()
            runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
            throw e
        }
        val effectiveMaxConn = if (lineup.discoverVerified) {
            val tunerLimit = lineup.info.tunerCount.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            db.playlistSourceDao().saveVerifiedLimit(source.id, tunerLimit, minOf(ctx.configuredMax, tunerLimit))
            minOf(ctx.configuredMax, tunerLimit)
        } else {
            source.providerConnectionLimit?.let { minOf(ctx.configuredMax, it) } ?: ctx.configuredMax
        }
        return SourcePlaylistOutcome(
            effectiveMaxConn = effectiveMaxConn,
            accountExpiry = source.accountExpiryEpochSec,
            newPlaylistEtag = source.playlistEtag,
            newPlaylistLastMod = source.playlistLastModified,
            newServerTz = source.serverTimezone,
            visibleCount = vis,
        )
    }
}
