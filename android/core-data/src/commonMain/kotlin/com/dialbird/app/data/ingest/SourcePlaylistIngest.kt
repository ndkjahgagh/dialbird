package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.StoredPrefixRow
import com.dialbird.app.data.db.runWithDeferredFtsRebuild
import com.dialbird.app.data.db.toStaging
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.ProviderQuota
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import okio.Buffer
import okio.BufferedSource
import okio.HashingSink
import okio.IOException
import okio.blackholeSink
import okio.use
import kotlin.math.abs
import kotlin.time.Instant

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
    val rawFilterDsl: String = "",
    val marketPrefsFingerprint: String = "",
    val syncLocalDate: String = "",
    val udpxyBaseUrl: String? = null,
    private val pruneCandidates: MutableSet<String>? = null,
    val preferenceIds: Set<String> = emptySet(),
    val protectedIds: Set<String> = emptySet(),
    /** Saved channels to follow when the provider renumbers them. */
    private val savedIds: Set<String> = emptySet(),
    /** Size of a much shorter playlist that an earlier refresh held back, or 0. */
    private val confirmedReadCount: Int = 0,
    private val onHeld: (Int) -> Unit = {},
    private val impactGuard: PlaylistImpactGuard? = null,
    /** Runs inside the commit transaction, before stored channel rows are replaced. */
    val onCatalogCommit: suspend () -> Unit = {},
) {
    var remapped = ChannelIdRemapper.Effects()
    var unresolvedIds = emptySet<String>()
    var rawCount: Int = 0
    var visibleCount: Int = 0
        private set
    /** Visible linear channels outside `Live Events` — event-only imports must still trigger Smart fallback (A4). */
    var nonEventVisibleCount: Int = 0
        private set
    var fallbackNotice: String = ""
    val seenIds = HashSet<String>()

    private var parsedBeforeFilter = 0
    private val hiddenSavedIds = HashSet<String>()
    private val ambiguousSavedIds = HashSet<String>()
    private val batch = ArrayList<ChannelEntity>(500)
    private var sealRow: ((ChannelEntity) -> ChannelEntity)? = null
    private var lineupHasher = HashingSink.sha256(blackholeSink())
    private val hashScratch = Buffer()
    private val digests = ArrayList<String>()
    private var storedDigests = emptyList<String>()

    /** True while every batch repeats the stored line-up. Its rows are then only noted in [repeatedIds], not staged. */
    private var repeating = false
    private val repeatedIds = ArrayList<String>()
    private var adoptedRawPrefix = false
    private var adjusted = false
    private var discardedFallback = false
    private var unchanged = false

    val isUnchanged: Boolean get() = unchanged
    val isAdjusted: Boolean get() = adjusted
    val hasDiscardedFallback: Boolean get() = discardedFallback

    private fun hashUtf8(s: String) {
        hashScratch.writeUtf8(s).writeByte(0)
        if (hashScratch.size >= 4096L) flushHashScratch()
    }

    private fun hashInt(v: Int) {
        hashScratch.writeInt(v)
    }

    private fun hashBool(v: Boolean) {
        hashScratch.writeByte(if (v) 1 else 0)
    }

    private fun flushHashScratch() {
        if (hashScratch.size > 0L) {
            lineupHasher.write(hashScratch, hashScratch.size)
        }
    }

    private fun writeChannelToHash(rowId: String, ch: ChannelEntity) {
        hashUtf8(rowId)
        hashUtf8(ch.channelId)
        hashUtf8(ch.sourceId)
        hashUtf8(ch.streamRef)
        hashUtf8(ch.tvgId)
        hashUtf8(ch.tvgIdLower)
        hashUtf8(ch.tvgName)
        hashUtf8(ch.title)
        hashUtf8(ch.rawGroup)
        hashUtf8(ch.bucket)
        hashUtf8(ch.visibility)
        hashBool(ch.channelNumber != null)
        hashInt(ch.channelNumber ?: 0)
        hashUtf8(ch.logoUrl)
        hashUtf8(ch.callSign)
        hashUtf8(ch.network)
        hashUtf8(ch.canonicalKey)
        hashUtf8(ch.secondaryNetworkKey)
        hashInt(ch.fpsTier)
        hashInt(ch.heightPx)
        hashBool(ch.hasCatchup)
        hashBool(ch.catchupDisabled)
        hashUtf8(ch.catchupType)
        hashInt(ch.catchupDays)
        hashUtf8(ch.catchupSource)
        hashUtf8(ch.streamUserAgent)
        hashUtf8(ch.streamReferer)
        hashUtf8(ch.normBlob)
        hashUtf8(ch.paddedBlob)
        hashInt(ch.sortOrder)
        hashUtf8(ch.drmScheme)
        hashUtf8(ch.drmLicenseRef)
        hashInt(ch.tvgShiftMinutes)
        hashInt(ch.catchupCorrectionMinutes)
        hashUtf8(ch.streamHeadersRef)
        hashBool(ch.isAdult)
    }

    private suspend fun storedLineup(): String {
        val lineup = db.playlistSourceDao().getById(source.id)?.lineupDigest.orEmpty()
        val size = lineup.substringBefore(':').removePrefix("~")
        return if (size == db.channelDao().countForSource(source.id).toString()) lineup else ""
    }

    fun setSealRow(sealer: ((ChannelEntity) -> ChannelEntity)?) {
        sealRow = sealer
    }

    fun countRawCandidate(candidate: MappedChannelCandidate): Boolean {
        parsedBeforeFilter++
        if (!passesFilters(candidate.rawGroup, candidate.title)) return false
        rawCount++
        return true
    }

    fun revertRawCounters(parsedDelta: Int, acceptedDelta: Int) {
        parsedBeforeFilter -= parsedDelta
        rawCount -= acceptedDelta
    }

    fun adoptUnchangedVisibleCount(count: Int) {
        visibleCount = count
        unchanged = true
    }

    /** Copies stored rows belonging to a matched raw-lineup prefix directly into staging on mid-playlist divergence. */
    suspend fun adoptRepeatedPrefixRows(rows: List<StoredPrefixRow>) {
        repeating = false
        adoptedRawPrefix = true
        if (rows.isEmpty()) return
        val ids = ArrayList<String>(rows.size)
        for (r in rows) {
            ids.add(r.channelId)
            seenIds.add(r.channelId)
            pruneCandidates?.remove(r.channelId)
            if (r.visibility == "visible" || r.visibility == "standby") {
                visibleCount++
                if (r.bucket != "Live Events") nonEventVisibleCount++
            }
        }
        val before = db.channelDao().countStagingForSource(stagingId)
        ids.chunked(900).forEach { db.channelDao().stageStoredChannels(stagingId, source.id, it) }
        if (db.channelDao().countStagingForSource(stagingId) - before != ids.size) {
            throw IOException("The channels changed during their refresh")
        }
    }

    /**
     * Runs one import attempt with empty staging, and empties it again if the attempt fails.
     * [streamKey] is the key that seals the rows. [sealRow] runs only on non-repeating flush batches (`R1a`).
     */
    suspend fun <R> staging(
        streamKey: String = "",
        sealRow: ((ChannelEntity) -> ChannelEntity)? = null,
        block: suspend () -> R,
    ): R {
        batch.clear()
        this.sealRow = sealRow
        seenIds.clear()
        hiddenSavedIds.clear()
        ambiguousSavedIds.clear()
        rawCount = 0
        visibleCount = 0
        nonEventVisibleCount = 0
        parsedBeforeFilter = 0
        fallbackNotice = ""
        adoptedRawPrefix = false
        adjusted = false
        discardedFallback = false
        unchanged = false
        digests.clear()
        repeatedIds.clear()
        hashScratch.clear()
        lineupHasher = HashingSink.sha256(blackholeSink())
        hashUtf8("v3")
        hashUtf8(streamKey)
        hashUtf8(source.classificationMode)
        for (g in allowedGroupKeys) hashUtf8(g)
        val stored = storedLineup()
        storedDigests = stored.substringAfter(':').split(' ')
        repeating = stored.isNotEmpty() && !stored.startsWith("~")
        try {
            db.channelDao().deleteStagingBySource(stagingId)
            return block()
        } catch (e: Exception) {
            runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
            throw e
        }
    }

    /** Stages [row]. [plain] is the same channel before sealing, which gives equal text a different value each time. */
    suspend fun stage(row: ChannelEntity, plain: ChannelEntity = row) {
        if (row.visibility == "visible") {
            visibleCount++
            if (row.bucket != "Live Events") nonEventVisibleCount++
        }
        writeChannelToHash(row.channelId, plain)
        batch.add(row)
        if (batch.size >= 500) flush()
    }

    private suspend fun flush() {
        if (batch.isEmpty()) return
        // Each digest also covers the ones before it.
        flushHashScratch()
        val digest = lineupHasher.hash.substring(0, 12).base64()
        lineupHasher = HashingSink.sha256(blackholeSink())
        hashUtf8(digest)
        if (repeating && storedDigests.getOrNull(digests.size) != digest) stageRepeated()
        digests.add(digest)
        // Fallback rows are never part of the stored line-up; defer AES-GCM sealing until !repeating (R1a).
        val sealer = sealRow
        val toStage = ArrayList<com.dialbird.app.data.db.ChannelStagingEntity>(if (repeating) 0 else batch.size)
        for (row in batch) {
            if (repeating && row.visibility != "import_fallback") {
                repeatedIds.add(row.channelId)
            } else {
                val sealed = if (sealer != null) sealer(row) else row
                toStage.add(sealed.toStaging(stagingId))
            }
        }
        if (toStage.isNotEmpty()) db.channelDao().insertStagingBatch(toStage)
        batch.clear()
    }

    /** The line-up turned out to differ, so staging needs the stored rows it has repeated so far. */
    private suspend fun stageRepeated() {
        repeating = false
        if (repeatedIds.isEmpty()) return
        val before = db.channelDao().countStagingForSource(stagingId)
        repeatedIds.chunked(900).forEach { db.channelDao().stageStoredChannels(stagingId, source.id, it) }
        if (db.channelDao().countStagingForSource(stagingId) - before != repeatedIds.size) {
            throw IOException("The channels changed during their refresh")
        }
        repeatedIds.clear()
    }

    /**
     * Runs [block] in one write transaction. It must call [replaceChannels], which keeps the stored rows, and with
     * them the search index, when they already hold this exact line-up.
     */
    suspend fun <R> commit(complete: Boolean = true, m3uReviewConfig: String? = null, block: suspend () -> R): R {
        flush()
        val stored = storedLineup()
        unchanged = !adoptedRawPrefix && stored.isNotEmpty() && stored.substringAfter(':') == digests.joinToString(" ")
        if (!unchanged) stageRepeated()
        // The shorter-list guard has its own two-read confirmation. Check stable-size
        // substitutions here, after remapping and before the Room transaction can commit.
        val review = impactGuard?.takeIf {
            complete && !unchanged && resolvedPrevSourceCount > 0 &&
                (source.lastSyncReadCount < 10 || 2L * rawCount >= source.lastSyncReadCount)
        }
        return db.runWithDeferredFtsRebuild(deferChannelsFts = !unchanged) {
            if (review == null) block() else review.review(
                candidate = m3uReviewConfig ?: digests.joinToString(" "),
                useStationIdentity = m3uReviewConfig != null,
                includes = ::passesFilters,
                mapping = { remapped.mapping },
                filtered = hiddenSavedIds,
                ambiguous = ambiguousSavedIds,
                commit = block,
            )
        }
    }

    /** [exact] is false when the stored rows end up different from the staged line-up. */
    suspend fun replaceChannels(exact: Boolean = true, rawLineupDigest: String = "") {
        if (unchanged) {
            db.channelDao().deleteStagingBySource(stagingId)
        } else {
            onCatalogCommit()
            db.channelDao().commitStagingChannels(stagingId, source.id)
        }
        val storedCount = db.channelDao().countForSource(source.id)
        val digest = if (exact && !adoptedRawPrefix) {
            (if (adjusted) "~" else "") + "$storedCount:${digests.joinToString(" ")}"
        } else {
            ""
        }
        db.playlistSourceDao().saveLineup(source.id, rawCount, visibleCount, digest, rawLineupDigest)
    }

    suspend fun renumberedChannels(): Map<String, String> = if (resolvedPrevSourceCount == 0) emptyMap() else {
        ChannelIdRemapper.computeRemapByIdentity(db, source.id, stagingId, seenIds, preferenceIds, ambiguousSavedIds) {
            it.channelId !in savedIds || it.channelId in hiddenSavedIds || !passesFilters(it.rawGroup, it.title)
        }
    }

    fun keepSavedChannels() {
        pruneCandidates?.clear()
    }

    fun guardEmptyCatalogOverwrite(parsed: Int = parsedBeforeFilter) {
        if (parsed > 0 && rawCount == 0 && (allowedGroupKeys.isNotEmpty() || filterDsl != null)) {
            throw IOException(pluralMsg(SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN, parsed,
                "Read $parsed live entries. No channels match your selected groups or filter."))
        }
        // D-H1: Never wipe a previously populated source when provider returns 0 channels.
        if (resolvedPrevSourceCount > 0 && rawCount == 0) {
            throw IOException(msg(SyncStringKey.ERR_INVALID_PLAYLIST, "Invalid playlist. Existing catalog retained."))
        }
        // A partial reply must not replace the line-up. A real cut is accepted when the next refresh agrees.
        if (resolvedPrevSourceCount > 0 && source.lastSyncReadCount >= 10 && 2L * rawCount < source.lastSyncReadCount &&
            (confirmedReadCount == 0 || abs(rawCount - confirmedReadCount) * 10L > confirmedReadCount)
        ) {
            onHeld(rawCount)
            throw IOException(msg(SyncStringKey.ERR_PLAYLIST_SHRANK,
                "The provider sent less than half of the usual channels. Existing channels retained. Refresh again to accept the shorter list."))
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

    private fun passesFilters(group: String, title: String): Boolean = acceptsGroup(group) &&
        (source.sourceType == SourceType.DISPATCHARR.name || filterDsl == null || filterDsl.matches(group, title))

    fun mapChannel(candidate: MappedChannelCandidate, m3u: M3uChannelStorage? = null): ChannelEntity? {
        parsedBeforeFilter++
        if (!passesFilters(candidate.rawGroup, candidate.title)) return null
        rawCount++
        primaryMapper(candidate)?.let { return it }
        if (source.classificationMode == ClassificationMode.CURATED_PASSTHROUGH.name) return null

        // Smart rejection is not evidence that a provider removed a channel. Keep only
        // saved IDs in memory, and never claim an M3U ID or persist a rejected stream.
        val fallback = nonEventVisibleCount == 0 || allowedGroupKeys.isNotEmpty()
        val tracking = !pruneCandidates.isNullOrEmpty()
        val trackM3u = m3u != null && (tracking || m3u.hasInstalledRows)
        val original = if (fallback || trackM3u) originalMapper(candidate) else null
        if (tracking || savedIds.isNotEmpty()) {
            val id = original?.channelId ?: SmartChannelMapper.makeDeterministicChannelId(
                source.id, candidate.identityKey.ifBlank { candidate.streamRef },
            )
            pruneCandidates?.remove(id)
            if (id in savedIds) hiddenSavedIds.add(id)
        }
        if (trackM3u && original != null) m3u?.preserveFilteredIds(original, pruneCandidates, hiddenSavedIds)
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

    suspend fun finishGroups() {
        if (nonEventVisibleCount > 0) {
            // Apply the existing empty-lineup fallback per explicit group. A smart match in
            // another group must not hide a whole selected market, or revive rejected peers.
            // A line-up that is still only noted needed no such change when it was stored.
            val restored = if (repeatedIds.isEmpty() && allowedGroupKeys.isNotEmpty() &&
                source.classificationMode != ClassificationMode.CURATED_PASSTHROUGH.name
            ) restoreSelectedGroups() else 0
            val discarded = db.channelDao().discardStagingFallback(stagingId)
            discardedFallback = discarded > 0
            visibleCount += restored
            adjusted = restored > 0
            return
        }
        // Keep Live Events rows in Live Events while rescuing only import_fallback and hidden_pool rows (A4).
        val rescued = db.channelDao().restoreStagingFallbackAndHiddenPool(stagingId)
        adjusted = rescued > 0
        val count = visibleCount + rescued
        // Only treat zero-channel outcomes as a sync warning; graceful fallback to original groups is informational, not an error.
        fallbackNotice = when {
            count > 0 -> ""
            rawCount > 0 -> pluralMsg(SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN, rawCount, "Read $rawCount live entries. None could be shown.")
            else -> ""
        }
        visibleCount = count
        nonEventVisibleCount += rescued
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

        suspend fun ingestXtreamAttempt(backupDnsIndex: Int, scoped: Boolean = true): XtreamStreamingStats = try {
            ctx.staging {
                val stats = xtreamClient.fetchXtreamSourceStreamingAtDnsIndexAsync(
                    sourceId = source.id,
                    secrets = secrets,
                    userAgent = ctx.ua,
                    includeSportsReplayVod = source.includeSportsReplayVod,
                    backupDnsIndex = backupDnsIndex,
                    allowedGroupKeys = if (scoped) ctx.allowedGroupKeys else emptySet(),
                    onAuthenticated = ctx.authenticated,
                    onLiveCandidate = { cand ->
                        val ent = ctx.mapChannel(cand)
                        if (ent != null && ctx.seenIds.add(ent.channelId)) ctx.stage(ent)
                    },
                )
                ctx.commit {
                    ctx.guardEmptyCatalogOverwrite()
                    ctx.finishGroups()
                    val renumbered = ctx.renumberedChannels()
                    ctx.replaceChannels()
                    ctx.remapped = remapChannelIdsLocked(renumbered)
                    if (!stats.replayRefreshFailed) {
                        db.sportsReplayDao().replaceSourceReplays(source.id, stats.sportsReplays)
                    }
                    stats
                }
            }
        } catch (e: UnsupportedLiveCategory) {
            if (!scoped) throw e
            // This provider ignores category_id. Start over with clean staging, keeping the
            // local allowlist in mapChannel even when we must read the entire response.
            SyncRequests.checkActiveSuspend()
            ingestXtreamAttempt(backupDnsIndex, scoped = false)
        }

        var usedXtreamDnsIndex = 0
        val xtreamCandidates = StreamUrlResolver.resolveXtreamBaseCandidates(secrets)
        val fetchStats = try {
            retryOnTransientStreamAbort { ingestXtreamAttempt(backupDnsIndex = 0) }
        } catch (primaryErr: Exception) {
            if (primaryErr is CancellationException || primaryErr is LineupReviewRequired) throw primaryErr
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
                    if (e is CancellationException || e is LineupReviewRequired || e.message == "HTTP 429") throw e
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
            visibleCount = ctx.visibleCount,
            freshCatalog = !ctx.isUnchanged,
            replayWarning = replayWarning,
        )
    }

    suspend fun syncStalker(ctx: PlaylistIngestContext): SourcePlaylistOutcome {
        val source = ctx.source
        val secrets = ctx.secrets
        val stalkerKeyRotated = secrets.streamStorageKey.isBlank()
        val secured = if (stalkerKeyRotated) {
            secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
        } else {
            secrets
        }
        val cipher = StreamFieldCipher(secured.streamStorageKey)
        val portal = StalkerPortal.acquireSharedSessionAsync(source.id, secured, ctx.ua, httpClient)
        val epgIds = mutableMapOf<String, String>()
        val seenGuideIds = HashSet<String>()
        try {
            ctx.staging(
                streamKey = secured.streamStorageKey,
                sealRow = { ch -> ch.copy(streamRef = cipher.seal(ch.streamRef)) },
            ) {
                portal.channelsAsync { candidate, command ->
                    SyncRequests.checkActive()
                    val portalId = candidate.streamRef.removePrefix("stalker:")
                    val channel = ctx.mapChannel(candidate)?.let {
                        // tvgIdLower is already private to this channel. Keep the number so an XMLTV
                        // feed configured for this portal can still match it.
                        if (it.tvgId.isBlank()) it.copy(tvgId = SmartChannelMapper.sanitizeMetadataField(portalId)) else it
                    }
                    if (channel != null && ctx.seenIds.add(channel.channelId)) {
                        if (seenGuideIds.add(channel.tvgIdLower)) epgIds[portalId] = channel.tvgIdLower
                        val plainRow = channel.copy(streamRef = command)
                        ctx.stage(plainRow, plainRow)
                    }
                }
                ctx.commit {
                    ctx.guardEmptyCatalogOverwrite()
                    ctx.finishGroups()
                    // Stage 2: Durably persist streamStorageKey BEFORE committing live rows so published
                    // sealed rows can never outlive an unpersisted key, while failed fetches never mutate Keystore.
                    persistStreamStorageKeyPreCommit(
                        source.id,
                        secrets.streamStorageKey,
                        secured.streamStorageKey,
                        stalkerKeyRotated,
                    )
                    val renumbered = ctx.renumberedChannels()
                    ctx.replaceChannels()
                    ctx.remapped = remapChannelIdsLocked(renumbered)
                }
            }
        } catch (e: IOException) {
            // The shared session may be the reason, so the next refresh signs in again.
            StalkerPortal.invalidateSharedSession(source.id)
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
            EpgSyncCoordinator.syncInlineGuideLocked(
                db = db,
                source = source,
                read = { stagingId, onBatch -> portal.guideStreamingAsync(stagingId, epgIds, batchSize = 500, onBatch = onBatch) },
                onFailure = { StalkerPortal.invalidateSharedSession(source.id) },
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
            visibleCount = ctx.visibleCount,
            freshCatalog = !ctx.isUnchanged,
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
        return hasExistingChannels && !keyRotated && keyMatchesRows && replaysKeyMatch &&
            (source.playlistEtag.isNotBlank() || source.playlistLastModified.isNotBlank()) &&
            !db.channelDao().needsStreamProtection(source.id) &&
            !db.sportsReplayDao().needsStreamProtection(source.id)
    }

    suspend fun syncM3u(ctx: PlaylistIngestContext): SourcePlaylistOutcome {
        val source = ctx.source
        val secrets = ctx.secrets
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

        fun computeM3uRawConfigHash(udpxyBase: String?): String = Companion.computeM3uRawConfigHash(
            sourceId = source.id,
            streamStorageKey = storedSecrets.streamStorageKey,
            classificationMode = source.classificationMode,
            includeUnmatchedGroups = source.includeUnmatchedGroups,
            allowedGroupKeys = ctx.allowedGroupKeys,
            rawFilterDsl = ctx.rawFilterDsl,
            udpxyBase = udpxyBase,
            allowLanM3u = allowLanM3u,
            marketPrefsFingerprint = ctx.marketPrefsFingerprint,
            syncLocalDate = ctx.syncLocalDate,
        )

        fun writeCandidateToRawHash(scratch: Buffer, hasher: HashingSink, c: MappedChannelCandidate) {
            fun add(s: String) {
                scratch.writeUtf8(s).writeByte(0)
                if (scratch.size >= 4096L) hasher.write(scratch, scratch.size)
            }
            add(c.streamRef)
            add(c.tvgId)
            add(c.tvgName)
            add(c.title)
            add(c.rawGroup)
            scratch.writeByte(if (c.channelNumber != null) 1 else 0)
            scratch.writeInt(c.channelNumber ?: 0)
            add(c.logoUrl)
            scratch.writeByte(if (c.hasCatchup) 1 else 0)
            scratch.writeByte(if (c.catchupDisabled) 1 else 0)
            add(c.catchupType)
            scratch.writeInt(c.catchupDays)
            add(c.catchupSource)
            add(c.streamUserAgent)
            add(c.streamReferer)
            scratch.writeLong(c.addedEpochSec)
            scratch.writeInt(c.sortOrder)
            add(c.identityKey)
            add(c.drmScheme)
            add(c.drmLicenseRef)
            scratch.writeInt(c.tvgShiftMinutes)
            scratch.writeInt(c.catchupCorrectionMinutes)
            scratch.writeInt(c.streamHeaders.size)
            if (c.streamHeaders.isNotEmpty()) {
                for ((hk, hv) in c.streamHeaders.entries.sortedBy { it.key }) {
                    add(hk)
                    add(hv)
                }
            }
            scratch.writeByte(if (c.isAdult) 1 else 0)
            if (scratch.size >= 4096L) hasher.write(scratch, scratch.size)
        }

        var rawShortCircuited = false
        suspend fun parseAndCommit(stream: BufferedSource): M3uStreamStats = ctx.staging(storedSecrets.streamStorageKey) {
            val udpxyBase = ctx.udpxyBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
            val udpxyRewrite: ((String) -> String)? = if (udpxyBase != null && allowLanM3u) {
                { raw ->
                    com.dialbird.app.data.config.UdpxyRewritePolicy.rewriteIfEligible(raw, udpxyBase, allowPrivateLan = true) ?: raw
                }
            } else {
                null
            }
            val rawConfigHash = computeM3uRawConfigHash(udpxyBase)
            val storedRowCount = if (hasExistingChannels && !keyRotated) db.channelDao().countForSource(source.id) else 0
            val expectedRawPrefix = "v1|$storedRowCount|$rawConfigHash:"
            val storedRawDigest = if (storedRowCount > 0) {
                db.playlistSourceDao().getById(source.id)?.rawLineupDigest.orEmpty()
            } else {
                ""
            }
            val canUseRawFastPath = storedRowCount > 0 &&
                storedRawDigest.startsWith(expectedRawPrefix) &&
                run {
                    val sampleRef = db.channelDao().sampleSealedStreamRef(source.id)
                    sampleRef != null &&
                        runCatching { cipher.open(sampleRef, allowLegacyV1WithoutAad = true) }.isSuccess &&
                        !db.channelDao().needsStreamProtection(source.id) &&
                        !db.channelDao().hasSaturatedSortOrder(source.id)
                }
            val storedRawChunks = if (canUseRawFastPath) {
                storedRawDigest.substringAfter(':').let { if (it.isEmpty()) emptyList() else it.split(' ') }
            } else {
                emptyList()
            }
            var rawRepeating = canUseRawFastPath && storedRawChunks.isNotEmpty()
            var sawSaturatedSortOrder = false
            var storage: M3uChannelStorage? = null
            val rawBatch = ArrayList<MappedChannelCandidate>(if (rawRepeating) 500 else 0)
            var rawBatchAccepted = 0
            val rawChunks = ArrayList<String>()
            var rawInChunk = 0
            var lastMatchedSortOrder = -1
            val rawScratch = Buffer()
            var rawHasher = HashingSink.sha256(blackholeSink())
            rawScratch.writeUtf8(rawConfigHash).writeByte(0)

            fun finishRawChunk(): String {
                if (rawScratch.size > 0L) rawHasher.write(rawScratch, rawScratch.size)
                val digest = rawHasher.hash.substring(0, 12).base64()
                rawHasher = HashingSink.sha256(blackholeSink())
                rawScratch.writeUtf8(digest).writeByte(0)
                return digest
            }

            suspend fun activateFullIngest(replayCurrentBatch: Boolean) {
                if (storage != null) return
                val st = M3uChannelStorage(db.channelDao().storedIdentities(source.id), storedSecrets, source.id, ctx.protectedIds)
                storage = st
                ctx.setSealRow(st::sealChannel)
                if (canAdoptStoredPrefix(lastMatchedSortOrder)) {
                    val prefixRows = db.channelDao().getStoredPrefixForFastPath(source.id, lastMatchedSortOrder)
                    if (prefixRows.isNotEmpty()) {
                        st.markInstalledIdsClaimed(prefixRows.map { it.channelId })
                        ctx.adoptRepeatedPrefixRows(prefixRows)
                    }
                    if (source.classificationMode != ClassificationMode.CURATED_PASSTHROUGH.name) {
                        ctx.keepSavedChannels()
                    }
                }
                if (replayCurrentBatch && rawBatch.isNotEmpty()) {
                    ctx.revertRawCounters(rawBatch.size, rawBatchAccepted)
                    rawBatchAccepted = 0
                    for (cand in rawBatch) {
                        val mapped = ctx.mapChannel(cand, st)
                        if (mapped != null && ctx.seenIds.add(mapped.channelId)) {
                            ctx.stage(st.prepareIdentityForStaging(mapped), mapped)
                        }
                    }
                    rawBatch.clear()
                }
            }

            if (!rawRepeating) {
                activateFullIngest(replayCurrentBatch = false)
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
                writeCandidateToRawHash(rawScratch, rawHasher, candidate)
                rawInChunk++
                if (isSaturatedSortOrder(candidate.sortOrder)) {
                    sawSaturatedSortOrder = true
                }
                if (rawRepeating) {
                    rawBatch.add(candidate)
                    if (ctx.countRawCandidate(candidate)) rawBatchAccepted++
                    if (sawSaturatedSortOrder) {
                        rawRepeating = false
                        if (rawInChunk >= 500) {
                            rawChunks.add(finishRawChunk())
                            rawInChunk = 0
                        }
                        activateFullIngest(replayCurrentBatch = true)
                    } else if (rawInChunk >= 500) {
                        val chunkDigest = finishRawChunk()
                        rawInChunk = 0
                        if (storedRawChunks.getOrNull(rawChunks.size) == chunkDigest) {
                            rawChunks.add(chunkDigest)
                            lastMatchedSortOrder = candidate.sortOrder
                            rawBatch.clear()
                            rawBatchAccepted = 0
                        } else {
                            rawRepeating = false
                            rawChunks.add(chunkDigest)
                            activateFullIngest(replayCurrentBatch = true)
                        }
                    }
                } else {
                    if (rawInChunk >= 500) {
                        rawChunks.add(finishRawChunk())
                        rawInChunk = 0
                    }
                    val st = storage!!
                    val mapped = ctx.mapChannel(candidate, st)
                    if (mapped != null && ctx.seenIds.add(mapped.channelId)) {
                        ctx.stage(st.prepareIdentityForStaging(mapped), mapped)
                    }
                }
            }

            if (rawInChunk > 0) {
                val finalChunk = finishRawChunk()
                if (rawRepeating) {
                    if (storedRawChunks.getOrNull(rawChunks.size) == finalChunk &&
                        rawChunks.size + 1 == storedRawChunks.size
                    ) {
                        rawChunks.add(finalChunk)
                        rawBatch.clear()
                        rawBatchAccepted = 0
                    } else {
                        rawRepeating = false
                        rawChunks.add(finalChunk)
                        activateFullIngest(replayCurrentBatch = true)
                    }
                } else {
                    rawChunks.add(finalChunk)
                }
            } else if (rawRepeating && rawChunks.size != storedRawChunks.size) {
                rawRepeating = false
                activateFullIngest(replayCurrentBatch = false)
            }

            // R1b: Entire incoming raw M3U lineup matched stored rawLineupDigest -> skip M3uChannelStorage decrypt & commit!
            if (rawRepeating && !stats.truncated && !sawSaturatedSortOrder) {
                rawShortCircuited = true
                if (source.classificationMode != ClassificationMode.CURATED_PASSTHROUGH.name) {
                    ctx.keepSavedChannels()
                }
                val existingReplays = db.sportsReplayDao().countReplaysForSource(source.id)
                if (stats.discoveredReplays.isNotEmpty() || existingReplays > 0) {
                    val replays = stats.discoveredReplays.map { it.copy(streamRef = cipher.seal(it.streamRef)) }
                    db.sportsReplayDao().replaceSourceReplays(source.id, replays)
                }
                ctx.adoptUnchangedVisibleCount(db.channelDao().countVisibleForSource(source.id))
                return@staging stats
            }

            if (storage == null) {
                activateFullIngest(replayCurrentBatch = true)
            }
            val activeStorage = storage!!

            if (stats.truncated && ctx.rawCount == 0) {
                throw IOException(msg(SyncStringKey.ERR_PLAYLIST_CATALOG_LIMIT, "Playlist exceeds the catalog limit. Existing channels retained."))
            }
            // The explicit partial-import path keeps saved data and warns about omitted rows.
            // A channel beyond the read limit is not evidence of a provider removal.
            ctx.commit(complete = !stats.truncated, m3uReviewConfig = rawConfigHash) {
                ctx.guardEmptyCatalogOverwrite(stats.parsedCount)
                ctx.finishGroups()
                if ((stats.parsedCount == 0 && stats.discoveredReplays.isEmpty() && !stats.validHeader) ||
                    (hasExistingChannels && stats.parsedCount == 0 && stats.discoveredReplays.isEmpty())
                ) {
                    throw IOException(msg(SyncStringKey.ERR_INVALID_PLAYLIST, "Invalid playlist. Existing catalog retained."))
                }
                val replays = stats.discoveredReplays.map { it.copy(streamRef = cipher.seal(it.streamRef)) }
                ctx.unresolvedIds = activeStorage.resolveStagedMoves(db, ctx.stagingId, ctx.preferenceIds)
                // Stage 2: Durably persist streamStorageKey BEFORE atomic Room commit so published
                // sealed rows never reference a lost key (while failed fetches/parses never mutate Keystore).
                persistStreamStorageKeyPreCommit(
                    source.id,
                    secrets.streamStorageKey,
                    storedSecrets.streamStorageKey,
                    keyRotated,
                )
                val canSaveRawDigest = canPersistRawLineupDigest(
                    truncated = stats.truncated,
                    adjusted = ctx.isAdjusted,
                    discardedFallback = ctx.hasDiscardedFallback,
                    hasUnresolvedIds = ctx.unresolvedIds.isNotEmpty(),
                    hasRawChunks = rawChunks.isNotEmpty(),
                    sawSaturatedSortOrder = sawSaturatedSortOrder,
                )
                ctx.replaceChannels(exact = !activeStorage.movedStagedIds, rawLineupDigest = "")
                if (canSaveRawDigest) {
                    val finalRowCount = db.channelDao().countForSource(source.id)
                    val nextRawDigest = "v1|$finalRowCount|$rawConfigHash:${rawChunks.joinToString(" ")}"
                    db.playlistSourceDao().updateRawLineupDigest(source.id, nextRawDigest)
                }
                ctx.remapped = remapChannelIdsLocked(activeStorage.filteredRemaps(db, ctx.allowedGroupKeys.isNotEmpty() || ctx.filterDsl != null, ctx.preferenceIds))
                if (stats.truncated) {
                    // Channels and replays past the limit were not read, so their absence means nothing.
                    ctx.keepSavedChannels()
                    val warning = msg(SyncStringKey.ERR_PLAYLIST_PARTIAL,
                        "This playlist is too large, so only part of it was imported. Choose groups to import the channels you want.")
                    ctx.fallbackNotice = listOf(ctx.fallbackNotice, warning).filter(String::isNotBlank).joinToString(" ")
                } else {
                    db.sportsReplayDao().replaceSourceReplays(source.id, replays)
                }
                stats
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
            // Validate the committed raw config hash for all classification modes so UDPXY, filter DSL,
            // group-selection, or key-formula changes invalidate HTTP 304 caching.
            // Smart Filter also includes the local day inside computeM3uRawConfigHash (excluded for
            // CURATED_PASSTHROUGH so unchanged daily refreshes still get HTTP 304).
            val configMatches = source.rawLineupDigest.substringAfterLast('|').substringBefore(':') ==
                computeM3uRawConfigHash(ctx.udpxyBaseUrl?.trim()?.takeIf { it.isNotEmpty() })
            val canUseCache = configMatches && canUseM3uConditionalCache(source, storedSecrets, cipher, hasExistingChannels, keyRotated)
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
                        // An unread remainder must be reported again, so a partial import is never "not modified".
                        newPlaylistEtag = if (committed.truncated) "" else response.etag
                        newPlaylistLastMod = if (committed.truncated) "" else response.lastModified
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
            if (rawShortCircuited) freshCatalog = false
            if (result.insecureLiveEntries > 0 && StreamUrlResolver.isStrictHttpsCredentialsEnabled()) {
                replayWarning = pluralMsg(
                    SyncStringKey.PLURAL_INSECURE_LIVE_ENTRIES,
                    result.insecureLiveEntries,
                    "Playback requires HTTPS for ${result.insecureLiveEntries} credentialed channel addresses. Ask your provider for secure stream URLs.",
                )
            }
            visibleCount = ctx.visibleCount
            discoveredEpgUrls.addAll(result.discoveredEpgUrls)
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
            val newIdByTvgLower = HashMap<String, String>()
            val newIdByNum = HashMap<Int, String?>()
            val titles = HashMap<String, String>()
            // Parse, seal, and stage OUTSIDE runWithDeferredFtsRebuild so UI writes are not blocked (P1-45).
            ctx.staging(
                streamKey = storedSecrets.streamStorageKey,
                sealRow = { ent ->
                    ent.copy(
                        streamRef = cipher.seal(ent.streamRef),
                        streamReferer = cipher.seal(ent.streamReferer),
                        catchupSource = cipher.seal(ent.catchupSource),
                        drmLicenseRef = cipher.seal(ent.drmLicenseRef),
                        streamHeadersRef = cipher.seal(ent.streamHeadersRef),
                    )
                },
            ) {
                val stats = DispatcharrIngest.parsePlaylistAsync(
                    source = Buffer().write(bytes),
                    cfg = cfg,
                    redactionCtx = tokenContext,
                    allowPrivateLan = allowLan,
                ) { cand ->
                    SyncRequests.checkActive()
                    ctx.rawCount++
                    val ent = com.dialbird.app.data.mapping.SmartChannelMapper.mapDispatcharrCandidate(source, cand)
                    if (ctx.seenIds.add(ent.channelId)) {
                        titles[ent.channelId] = ent.title
                        if (ent.tvgIdLower.isNotBlank() && !ent.tvgIdLower.startsWith("dialbird-name:")) {
                            newIdByTvgLower[ent.tvgIdLower] = if (ent.tvgIdLower in newIdByTvgLower) "" else ent.channelId
                        }
                        ent.channelNumber?.let { num ->
                            if (newIdByNum.containsKey(num)) newIdByNum[num] = null else newIdByNum[num] = ent.channelId
                        }
                        ctx.stage(ent, ent)
                    }
                }
                if (stats.truncated) {
                    throw IOException(msg(SyncStringKey.ERR_PLAYLIST_CATALOG_LIMIT, "Playlist exceeds the catalog limit. Existing channels retained."))
                }
                val emptyValidDispatcharrExport = stats.isGenuinelyEmptyValidExport
                if (!emptyValidDispatcharrExport &&
                    ((stats.parsedCount == 0 && !stats.validHeader) || (hasExistingChannels && stats.parsedCount == 0))
                ) {
                    throw IOException(msg(SyncStringKey.ERR_INVALID_PLAYLIST, "Invalid playlist. Existing catalog retained."))
                }
                ctx.commit {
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
                            seenIds = ctx.seenIds,
                            newIdByTvgLower = newIdByTvgLower,
                            preferenceIds = ctx.preferenceIds,
                            newIdByNum = newIdByNum,
                            dispatcharrTitles = titles,
                        )
                    } else {
                        emptyMap()
                    }
                    ctx.replaceChannels()
                    ctx.remapped = remapChannelIdsLocked(dspRemap)
                    db.sportsReplayDao().replaceSourceReplays(source.id, emptyList())
                }
            }
            visibleCount = ctx.visibleCount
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
            freshCatalog = freshCatalog && !ctx.isUnchanged,
        )
    }

    suspend fun syncHdHomeRun(ctx: PlaylistIngestContext): SourcePlaylistOutcome {
        val source = ctx.source
        val secrets = ctx.secrets
        val host = hdHomeRunClient.normalizeBase(secrets.hdhomerunHost)
        require(host.isNotEmpty() && hdHomeRunClient.isValidLanBase(host)) {
            "HDHomeRun host must be a private LAN IP address or local hostname."
        }
        val lineup = hdHomeRunClient.fetchLineupAsync(host, ctx.ua)
        if (!lineup.discoverVerified && ctx.resolvedPrevSourceCount > 0) {
            throw IOException("HDHomeRun discovery failed; existing channels retained.")
        }
        val newIdByTvgLower = HashMap<String, String>()
        // Map and stage OUTSIDE runWithDeferredFtsRebuild so UI writes are not blocked (P1-45).
        ctx.staging {
            for (cand in lineup.candidates) {
                SyncRequests.checkActive()
                val ent = ctx.mapChannel(cand)
                if (ent != null && ctx.seenIds.add(ent.channelId)) {
                    if (ent.tvgIdLower.isNotEmpty() && !ent.tvgIdLower.startsWith("dialbird-name:") && ent.tvgIdLower !in newIdByTvgLower) {
                        newIdByTvgLower[ent.tvgIdLower] = ent.channelId
                    }
                    ctx.stage(ent)
                }
            }
            ctx.commit {
                ctx.guardEmptyCatalogOverwrite()
                ctx.finishGroups()
                val hdhrRemap = if (ctx.resolvedPrevSourceCount > 0) {
                    ChannelIdRemapper.computeRemapByTvgOrNumber(
                        db = db,
                        sourceId = source.id,
                        seenIds = ctx.seenIds,
                        newIdByTvgLower = newIdByTvgLower,
                        preferenceIds = ctx.preferenceIds,
                    )
                } else {
                    emptyMap()
                }
                ctx.replaceChannels()
                ctx.remapped = remapChannelIdsLocked(hdhrRemap)
                db.sportsReplayDao().replaceSourceReplays(source.id, emptyList())
            }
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
            visibleCount = ctx.visibleCount,
            freshCatalog = !ctx.isUnchanged,
        )
    }

    suspend fun syncJellyfinLive(ctx: PlaylistIngestContext, channels: List<MappedChannelCandidate>): SourcePlaylistOutcome {
        ctx.staging {
            for (cand in channels) {
                val ent = ctx.mapChannel(cand)
                if (ent != null && ctx.seenIds.add(ent.channelId)) ctx.stage(ent)
            }
            ctx.commit {
                ctx.guardEmptyCatalogOverwrite()
                ctx.finishGroups()
                val renumbered = ctx.renumberedChannels()
                ctx.replaceChannels()
                ctx.remapped = remapChannelIdsLocked(renumbered)
            }
        }
        return SourcePlaylistOutcome(
            effectiveMaxConn = ctx.configuredMax,
            accountExpiry = null,
            newPlaylistEtag = "",
            newPlaylistLastMod = "",
            newServerTz = "",
            visibleCount = ctx.visibleCount,
            freshCatalog = !ctx.isUnchanged,
        )
    }

    companion object {
        internal fun localCalendarDateString(
            nowEpochSec: Long,
            timeZone: TimeZone = TimeZone.currentSystemDefault(),
        ): String = Instant.fromEpochSeconds(nowEpochSec).toLocalDateTime(timeZone).date.toString()

        internal fun isSaturatedSortOrder(sortOrder: Int): Boolean =
            sortOrder >= SmartChannelMapper.MAX_SORT_ORDER_INDEX

        internal fun canAdoptStoredPrefix(lastMatchedSortOrder: Int): Boolean =
            lastMatchedSortOrder in 0 until SmartChannelMapper.MAX_SORT_ORDER_INDEX

        internal fun canPersistRawLineupDigest(
            truncated: Boolean,
            adjusted: Boolean,
            discardedFallback: Boolean,
            hasUnresolvedIds: Boolean,
            hasRawChunks: Boolean,
            sawSaturatedSortOrder: Boolean,
        ): Boolean = !truncated &&
            !adjusted &&
            !discardedFallback &&
            !hasUnresolvedIds &&
            hasRawChunks &&
            !sawSaturatedSortOrder

        internal fun computeM3uRawConfigHash(
            sourceId: String,
            streamStorageKey: String,
            classificationMode: String,
            includeUnmatchedGroups: Boolean,
            allowedGroupKeys: Set<String>,
            rawFilterDsl: String,
            udpxyBase: String?,
            allowLanM3u: Boolean,
            marketPrefsFingerprint: String,
            syncLocalDate: String,
        ): String {
            val hasher = HashingSink.sha256(blackholeSink())
            val scratch = Buffer()
            fun add(s: String) {
                scratch.writeUtf8(s).writeByte(0)
            }
            add("m3u-raw-v2")
            add(sourceId)
            add(streamStorageKey)
            add(classificationMode)
            add(if (includeUnmatchedGroups) "1" else "0")
            for (g in allowedGroupKeys) add(g)
            add("|dsl|")
            add(rawFilterDsl)
            add(udpxyBase.orEmpty())
            add(if (allowLanM3u) "1" else "0")
            add(marketPrefsFingerprint)
            add(SyncRepository.CHANNEL_KEY_FORMULA_VERSION)
            if (classificationMode != ClassificationMode.CURATED_PASSTHROUGH.name) {
                add(syncLocalDate)
            }
            hasher.write(scratch, scratch.size)
            return hasher.hash.substring(0, 16).base64()
        }
    }
}
