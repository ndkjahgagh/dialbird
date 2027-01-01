package com.dialbird.app.data.ingest

import com.dialbird.app.data.SynchronizedHashMap
import com.dialbird.app.data.config.CredentialRedactor
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelGuideAliasRow
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramDepthRow
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.db.runWithDeferredFtsRebuild
import com.dialbird.app.data.db.commitStagedGuide
import com.dialbird.app.data.db.stageAgainstLive
import com.dialbird.app.data.db.UnchangedRows
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.platformIoDispatcher
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.sports.UserMarketPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.use
import kotlin.concurrent.Volatile

interface LocalDocumentOpener {
    /** True when this opener reads [uriString] (Android: `content://`; Desktop: `file:` URIs and absolute paths). */
    fun handles(uriString: String): Boolean = LocalPlaylistReference.isContentUri(uriString)
    fun hasPersistedReadPermission(uriString: String): Boolean = true
    fun openBufferedSource(uriString: String): BufferedSource?
}

internal expect fun platformClassifySyncNetworkError(e: Throwable): SyncStringKey?
internal expect fun platformIsTransientSyncStreamAbort(e: Throwable): Boolean
internal expect fun platformPrepareTransientSyncRetry(httpClient: IptvHttpClient)

enum class SyncStringKey {
    ERR_CREDS_UNAVAILABLE,
    ERR_CREDS_UNLOCK_RETRY,
    ERR_DISPATCHARR_URL_INVALID,
    ERR_PORTAL_GUIDE_UNAVAILABLE,
    ERR_SOURCE_NOT_FOUND,
    ERR_LOCAL_DOC_UNAVAILABLE,
    ERR_PLAYLIST_DOC_UNAVAILABLE,
    ERR_EMPTY_PLAYLIST,
    ERR_INVALID_PLAYLIST,
    ERR_AMBIGUOUS_SAVED_CHANNELS,
    PLURAL_READ_ENTRIES_NONE_SHOWN,
    ERR_REPLAY_INCOMPLETE,
    ERR_PORTAL_REPLAYS_UNAVAILABLE,
    ERR_PLAYLIST_URL_BLANK,
    ERR_PLAYLIST_CATALOG_LIMIT,
    ERR_PLAYLIST_PARTIAL,
    ERR_PLAYLIST_SHRANK,
    ERR_LINEUP_IMPACT,
    ERR_GUIDE_SHRANK,
    ERR_SELECT_DOC_AGAIN,
    PLURAL_INSECURE_LIVE_ENTRIES,
    ERR_NO_LIVE_CHANNELS,
    ERR_EMPTY_XMLTV_RESPONSE,
    ERR_EMPTY_XMLTV_PRESERVED,
    ERR_EPG_URL_SAFE,
    ERR_DISPATCHARR_AUTH,
    ERR_DISPATCHARR_PROFILE,
    ERR_NOT_DISPATCHARR,
    ERR_JELLYFIN_SIGN_IN,
    ERR_JELLYFIN_GUIDE_UNAVAILABLE,
    ERR_PROVIDER_TIMEOUT,
    ERR_PROVIDER_CONNECT,
    ERR_PROVIDER_HOST,
    ERR_PROVIDER_SSL,
    ERR_GENERIC_FAILED,
}

interface SyncMessageResolver {
    fun resolveString(key: SyncStringKey, fallback: String, vararg args: Any): String
    fun resolvePlural(key: SyncStringKey, count: Int, fallback: String, vararg args: Any): String
}

data class SyncSummary(
    val syncedSources: Int,
    val failedSources: Int,
    val totalVisibleChannels: Int,
    val totalReplays: Int,
    val errorMessages: List<String>,
)

data class DispatcharrChangeCheckResult(
    val checkedSources: Int,
    val refreshedSourceIds: List<String>,
    val epgRefreshedSourceIds: List<String>,
    val deferredSourceIds: List<String>,
    val errors: List<String>,
) {
    companion object {
        val EMPTY = DispatcharrChangeCheckResult(0, emptyList(), emptyList(), emptyList(), emptyList())
    }
}

data class ExtraEpgInput(
    val id: String,
    val name: String,
    val epgUrl: String,
    val etag: String? = null,
)

data class ExtraEpgResult(
    val id: String,
    val etag: String?,
    val programCount: Int,
    val error: String?,
)

class SyncRepository(
    private val db: DialbirdDatabase,
    private val secretProvider: SourceSecretProvider,
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    private val localDocumentOpener: LocalDocumentOpener? = null,
    private val guideHealthStore: GuideHealthStore? = null,
    private val extraEpgScopePrefs: PreferencesStore? = null,
    private val messageResolver: SyncMessageResolver? = null,
    private val userPrefs: PreferencesStore = com.dialbird.app.data.config.InMemoryPreferencesStore(),
    private val replaceReminderAlarms: (Map<String, com.dialbird.app.data.db.ReminderEntity>) -> Unit = {},
    private val lowMemoryDevice: Boolean = false,
) {
    private val effectiveGuideHealthStore: GuideHealthStore = guideHealthStore ?: GuideHealthStore()

    /** Overridable clock for deterministic T01 held-guide confirmation tests. */
    internal var clockNowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() }

    /**
     * A playlist location that must be read as a local document (`content://`, `file:` URI or absolute path)
     * instead of over HTTP. Unhandled local references fail with a localized error rather than reaching OkHttp.
     */
    private fun isLocalPlaylistDocument(url: String): Boolean =
        localDocumentOpener?.handles(url) == true || LocalPlaylistReference.isLocal(url)

    private val xtreamClient = XtreamClient(httpClient)
    private val hdHomeRunClient = HdHomeRunClient(httpClient)
    private val dispatcharrClient = DispatcharrClient(httpClient)
    private val jellyfinClient = JellyfinClient(httpClient)
    private val playlistIngest = SourcePlaylistIngest(
        db = db,
        secretProvider = secretProvider,
        httpClient = httpClient,
        localDocumentOpener = localDocumentOpener,
        xtreamClient = xtreamClient,
        hdHomeRunClient = hdHomeRunClient,
        dispatcharrClient = dispatcharrClient,
        msg = { key, fallback -> msg(key, fallback) },
        pluralMsg = { key, count, fallback -> pluralMsg(key, count, fallback) },
        persistStreamStorageKeyPreCommit = ::persistStreamStorageKeyPreCommit,
        remapChannelIdsLocked = ::remapChannelIdsLocked,
        retryTransient = { maxRetries, block -> retryOnTransientStreamAbort(maxRetries = maxRetries) { block() } },
    )

    private suspend fun <T> retryOnTransientStreamAbort(
        maxRetries: Int = 2,
        block: suspend () -> T,
    ): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                SyncRequests.checkActiveSuspend()
                if (attempt >= maxRetries || !platformIsTransientSyncStreamAbort(e)) {
                    throw e
                }
                attempt++
                platformPrepareTransientSyncRetry(httpClient)
                delay(if (attempt == 1) 450L else 1_000L)
                SyncRequests.checkActiveSuspend()
            }
        }
    }

    fun readGuideHealthSnapshot(): Map<String, SourceGuideHealthEntry> =
        effectiveGuideHealthStore.snapshot()

    /** Read only for an explicit single-source retry. Background refreshes must not accept a hold. */
    fun pendingLineupReview(sourceId: String, displayedError: String? = null): String? {
        val held = userPrefs.getString("lineup_review_v1_$sourceId") ?: return null
        if (displayedError != null && held.substringAfter('\n', "") != displayedError) return null
        return held.substringBefore('\n').takeIf { it.isNotBlank() }
    }

    private fun msg(key: SyncStringKey, fallback: String, vararg args: Any): String =
        messageResolver?.resolveString(key, fallback, *args) ?: fallback

    private fun pluralMsg(key: SyncStringKey, count: Int, fallback: String, vararg args: Any): String =
        messageResolver?.resolvePlural(key, count, fallback, *args) ?: fallback

    private fun refreshActiveConfiguredSecrets() {
        StreamUrlResolver.updateActiveConfiguredSecrets(
            allSecrets = secretProvider.allSecrets().values,
            extraEpgUrls = secretProvider.allExtraEpgUrls().values,
            smbDvrConfig = secretProvider.getSmbDvrConfig(),
            jellyfinConfig = secretProvider.getJellyfinConfig(),
            plexConfig = secretProvider.getPlexConfig(),
            userSyncConfig = secretProvider.getUserSyncConfig(),
            tmdbConfig = secretProvider.getTmdbConfig(),
        )
    }

    /**
     * Stage 2 key persistence guard (`P1-45`): verifies no concurrent sync rotated `streamStorageKey`
     * while catalog parsing/sealing was in flight before durably persisting the key prior to Room commit.
     */
    private fun persistStreamStorageKeyPreCommit(
        sourceId: String,
        initialKey: String,
        targetKey: String,
        keyRotated: Boolean,
    ) {
        val latestPreCommit = secretProvider.getSecrets(sourceId)
        val latestKey = latestPreCommit.streamStorageKey
        if (latestKey.isNotBlank() && latestKey != initialKey && latestKey != targetKey) {
            throw IOException("Stream encryption key changed concurrently; aborting catalog commit")
        }
        if (keyRotated || latestKey != targetKey) {
            secretProvider.setSecrets(sourceId, latestPreCommit.copy(streamStorageKey = targetKey))
            if (secretProvider.getSecrets(sourceId).streamStorageKey != targetKey) {
                throw IOException("Could not persist stream encryption key")
            }
        }
    }

    fun guideHealthSnapshot(): Map<String, SourceGuideHealthEntry> = effectiveGuideHealthStore.snapshot()

    /** T01: Explicitly accept a held reduced guide feed on the next refresh of [sourceId]. */
    fun acceptHeldGuideFeed(sourceId: String, feedKey: String = "*") {
        effectiveGuideHealthStore.markFeedAcceptedByUser(sourceId, feedKey)
    }

    /** T01: Reset stored guide coverage baselines when group filters, mapping, or EPG URLs change. */
    fun resetGuideBaselinesForSource(sourceId: String) {
        effectiveGuideHealthStore.resetBaselinesForSource(sourceId)
    }

    /** A9: Clear any stored offset suggestion for [sourceId] after accepting it. */
    fun clearSuggestedOffset(sourceId: String) = effectiveGuideHealthStore.recordSuggestedOffset(sourceId, 0)

    /** A9: Dismiss the current suggested offset for [sourceId] so unchanged refreshes keep it hidden. */
    fun dismissSuggestedOffset(sourceId: String) = effectiveGuideHealthStore.dismissSuggestedOffset(sourceId)

    /** X2-01: Remove health metadata for a deleted extra XMLTV source. */
    fun removeExtraEpgHealth(extraEpgId: String) {
        GuideHealthStore.extraEpgKey(extraEpgId)?.let(effectiveGuideHealthStore::removeSource)
    }

    fun recordExtraEpgOutcome(extraEpgId: String, sourceName: String, attemptEpochSec: Long, errorMessage: String?) {
        effectiveGuideHealthStore.recordExtraEpgOutcome(extraEpgId, sourceName, attemptEpochSec, errorMessage)
    }

    /** A5: Re-run deduplication without downloading playlists (e.g. after a priority-only edit). */
    suspend fun deduplicateAndPublish() = globalSyncMutex.withLock {
        db.runInWriteTransaction {
            deduplicateLocked(publish = false)
        }
        publishCatalogChangesLocked()
    }

    /**
     * A8: One-time batched recompute of stored canonical keys across all non-Dispatcharr sources.
     * Leaves the old list visible (never deletes rows), clears `lineupDigest` only for sources that
     * had identity changes or newly-detected divider/empty-slot rows, and stamps [PREF_CHANNEL_KEY_VERSION].
     */
    private suspend fun recomputeStoredChannelKeysLocked(marketPrefs: UserMarketPrefs): Int {
        if (userPrefs.getString(PREF_CHANNEL_KEY_VERSION) == CHANNEL_KEY_FORMULA_VERSION) return 0
        val sources = db.playlistSourceDao().getAll()
        if (sources.isEmpty()) {
            userPrefs.edit { putString(PREF_CHANNEL_KEY_VERSION, CHANNEL_KEY_FORMULA_VERSION) }
            return 0
        }
        val matcher = SmartChannelMapper.compileMarketMatcher(marketPrefs)
        var totalChanged = 0
        val digestsToClear = ArrayList<String>()
        val ftsUpdates = ArrayList<com.dialbird.app.data.db.ChannelEntity>()
        for (src in sources) {
            if (SmartChannelMapper.isDispatcharrSource(src)) continue
            var afterRowId = Long.MIN_VALUE
            var srcChanged = false
            var hasNewDivider = false
            val keyOnlyBuffer = ArrayList<com.dialbird.app.data.db.ChannelEntity>(500)
            suspend fun flushKeyOnly() {
                if (keyOnlyBuffer.isEmpty()) return
                db.runInWriteTransaction {
                    for (u in keyOnlyBuffer) {
                        db.channelDao().updateChannelKeysOnly(
                            channelId = u.channelId,
                            canonicalKey = u.canonicalKey,
                            secondaryNetworkKey = u.secondaryNetworkKey,
                        )
                    }
                }
                totalChanged += keyOnlyBuffer.size
                keyOnlyBuffer.clear()
            }
            while (true) {
                val page = db.channelDao().getSourceChannelsPage(src.id, afterRowId, 1024)
                if (page.isEmpty()) break
                for (row in page) {
                    val ch = row.channel
                    if (!hasNewDivider && SmartChannelMapper.isDividerOrPlaceholder(ch.title)) {
                        hasNewDivider = true
                    }
                    val next = SmartChannelMapper.recomputeStoredRowIdentity(src, ch, matcher) ?: continue
                    srcChanged = true
                    if (next.callSign == ch.callSign && next.network == ch.network) {
                        keyOnlyBuffer.add(next)
                        if (keyOnlyBuffer.size >= 500) flushKeyOnly()
                    } else {
                        ftsUpdates.add(next)
                    }
                }
                if (page.size < 1024) break
                afterRowId = page.last().pageKey
                kotlinx.coroutines.yield()
            }
            flushKeyOnly()
            if (srcChanged || hasNewDivider) {
                digestsToClear.add(src.id)
            }
        }
        if (ftsUpdates.isNotEmpty()) {
            db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                for (u in ftsUpdates) {
                    db.channelDao().updateChannelIdentity(
                        channelId = u.channelId,
                        callSign = u.callSign,
                        network = u.network,
                        canonicalKey = u.canonicalKey,
                        secondaryNetworkKey = u.secondaryNetworkKey,
                    )
                }
            }
            totalChanged += ftsUpdates.size
        }
        if (digestsToClear.isNotEmpty() || totalChanged > 0) {
            db.runInWriteTransaction {
                for (srcId in digestsToClear) {
                    db.playlistSourceDao().clearLineupDigest(srcId)
                    val stored = db.playlistSourceDao().getById(srcId)
                    if (stored != null && (stored.playlistEtag.isNotEmpty() || stored.playlistLastModified.isNotEmpty())) {
                        db.playlistSourceDao().upsert(
                            stored.copy(
                                playlistEtag = "",
                                playlistLastModified = "",
                            ),
                        )
                    }
                }
                if (totalChanged > 0) {
                    deduplicateLocked(publish = false)
                }
            }
            if (totalChanged > 0) publishCatalogChangesLocked()
        }
        userPrefs.edit { putString(PREF_CHANNEL_KEY_VERSION, CHANNEL_KEY_FORMULA_VERSION) }
        return totalChanged
    }

    suspend fun syncAllEnabledSources(
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        marketPrefs: UserMarketPrefs = UserMarketPrefs(),
        onlySourceIds: Set<String>? = null,
        onPlaylistFinished: (String) -> Unit = {},
        onGuideFinished: (String) -> Unit = {},
        onSourceProgress: (sourceId: String, stage: String) -> Unit = { _, _ -> },
        runWalMaintenance: Boolean = true,
        reviewedLineup: String? = null,
    ): SyncSummary = globalSyncMutex.withLock {
        SyncRequests.run {
            try {
                recoverPendingDeletions()
                refreshActiveConfiguredSecrets()
                recomputeStoredChannelKeysLocked(marketPrefs)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return@run SyncSummary(
                    0,
                    1,
                    0,
                    0,
                    listOf(msg(SyncStringKey.ERR_CREDS_UNAVAILABLE, "Credential storage unavailable. Unlock the device and retry.")),
                )
            }
            val sources = db.playlistSourceDao().getEnabled().let { all ->
                if (onlySourceIds == null) all else all.filter { it.id in onlySourceIds }
            }
            if (sources.isEmpty()) {
                return@run SyncSummary(0, 0, 0, 0, emptyList())
            }
            var okCount = 0
            var failCount = 0
            val errors = mutableListOf<String>()

            // Pass 1: Ingest playlists/channels & VOD replays with conditional HTTP caching
            val epgTargets = ArrayList<Triple<PlaylistSourceEntity, SourceSecrets, List<String>>>()
            val pendingMetaUpdates = LinkedHashMap<String, PlaylistSyncInternalResult>()
            var suppressOrphanPrune = false
            // Only consider state that existed when this refresh began. Discard candidates
            // as their provider identities are seen, including channels hidden by Smart.
            val pruneCandidates = if (sources.all { it.includedGroupsJson.isNullOrBlank() } &&
                userPrefs.getString(PREF_SOURCE_FILTER_DSL_JSON).isNullOrBlank()
            ) db.channelDao().savedChannelIds().toHashSet() else null

            suspend fun reconcilePass1Locked() {
                if (pendingMetaUpdates.isEmpty()) return
                val visibleCountsBySource = LinkedHashMap<String, Int>(pendingMetaUpdates.size)
                db.runInWriteTransaction {
                    deduplicateLocked(publish = false)
                    for ((srcId, metaInfo) in pendingMetaUpdates) {
                        val updatedSrc = metaInfo.updatedSource
                        val pass1VisCount = db.channelDao().countVisibleForSource(srcId)
                        visibleCountsBySource[srcId] = pass1VisCount
                        db.playlistSourceDao().updateSyncMeta(
                            id = updatedSrc.id,
                            epochSec = updatedSrc.lastSyncEpochSec,
                            channelCount = pass1VisCount,
                            epgCount = updatedSrc.lastSyncEpgCount,
                            error = metaInfo.replayWarning,
                            maxConnections = updatedSrc.maxConnections,
                            expiryEpochSec = updatedSrc.accountExpiryEpochSec,
                            playlistEtag = updatedSrc.playlistEtag,
                            playlistLastModified = updatedSrc.playlistLastModified,
                            epgEtag = updatedSrc.epgEtag,
                            epgLastModified = updatedSrc.epgLastModified,
                            serverTimezone = updatedSrc.serverTimezone,
                        )
                    }
                }
                publishCatalogChangesLocked()
                for ((srcId, metaInfo) in pendingMetaUpdates) {
                    val pass1VisCount = visibleCountsBySource[srcId] ?: continue
                    val prevDiag = effectiveGuideHealthStore.snapshot()[srcId]?.logoDiagnostics
                    if (metaInfo.catalogChanged || prevDiag == null || prevDiag.totalVisibleChannels != pass1VisCount) {
                        recordLogoDiagnosticsLocked(srcId, metaInfo.updatedSource.name)
                    }
                }
            }

            try {
                for (source in sources) {
                    onSourceProgress(source.id, "playlist")
                    val prevSourceCount = db.channelDao().countForSource(source.id)
                    var catalogReplaced = false
                    var capturedPrevIds: HashSet<String>? = null
                    val res = syncPlaylistLocked(
                        source,
                        globalDefaultUserAgent,
                        marketPrefs,
                        previousSourceCount = prevSourceCount,
                        reviewedLineup = reviewedLineup?.takeIf { onlySourceIds?.singleOrNull() == source.id },
                        pruneCandidates = pruneCandidates,
                        onBeforeCatalogReplace = {
                            catalogReplaced = true
                            if (prevSourceCount >= 10 && capturedPrevIds == null) {
                                capturedPrevIds = db.channelDao().getChannelIdsForSource(source.id).toHashSet()
                            }
                        },
                    )
                    if (res.playlistError != null) {
                        failCount++
                        errors.add("${source.name}: ${res.playlistError}")
                        db.playlistSourceDao().updateSyncError(source.id, res.playlistError)
                        effectiveGuideHealthStore.recordPlaylistFailure(source.id, source.name, res.playlistError)
                    } else {
                        okCount++
                        val afterCount: Int
                        val retainedCount: Int
                        if (!catalogReplaced) {
                            // Unchanged / 304 / rawLineupDigest short-circuit: stored rows for this source were not modified.
                            afterCount = prevSourceCount
                            retainedCount = prevSourceCount
                        } else if (capturedPrevIds != null) {
                            val afterIds = db.channelDao().getChannelIdsForSource(source.id)
                            if (!pruneCandidates.isNullOrEmpty()) afterIds.forEach { pruneCandidates.remove(it) }
                            afterCount = afterIds.size
                            val prevIdSet = capturedPrevIds!!
                            retainedCount = afterIds.count { it in prevIdSet }
                        } else {
                            afterCount = db.channelDao().countForSource(source.id)
                            retainedCount = 0
                        }
                        val persistedHealthy = effectiveGuideHealthStore.getLastHealthyChannelCount(source.id)
                        val durableBaseline = maxOf(prevSourceCount, persistedHealthy)
                        val belowDurableBaseline = durableBaseline >= 10 && 2L * afterCount < durableBaseline
                        val churnedFromPrev = prevSourceCount >= 10 && 2L * retainedCount < prevSourceCount
                        // Block orphan pruning if a previously populated source shrank below 50% of its durable
                        // healthy baseline (protecting across consecutive short/empty syncs) OR churned >50% of
                        // its IDs in this sync (H06, D-H1, P1-SYNC-02).
                        if (afterCount == 0 || belowDurableBaseline || churnedFromPrev) {
                            suppressOrphanPrune = true
                            if (persistedHealthy < durableBaseline) {
                                effectiveGuideHealthStore.recordHealthyChannelCount(source.id, source.name, durableBaseline)
                            }
                        } else if (afterCount > 0) {
                            effectiveGuideHealthStore.recordHealthyChannelCount(source.id, source.name, afterCount)
                        }
                        pendingMetaUpdates[source.id] = res.copy(catalogChanged = catalogReplaced)
                        epgTargets.add(Triple(res.updatedSource, secretProvider.getSecrets(source.id), res.discoveredEpgUrls))
                        onPlaylistFinished(source.id)
                    }
                }
            } catch (c: CancellationException) {
                if (okCount > 0) {
                    withContext(NonCancellable) {
                        runCatching { reconcilePass1Locked() }
                    }
                }
                throw c
            }

            // Deduplicate once after all Pass 1 sources commit rather than per source.
            if (okCount > 0) {
                reconcilePass1Locked()
            }

            // Collect union of active tvgIds & guide aliases via lightweight projection (D-M6)
            val guideCtx = loadActiveGuideContext()
            val catchupDaysById = guideCtx.catchupDaysById

            // Pass 2: Atomic EPG streaming sync with conditional 304 caching (iterate all safe discovered URLs)
            for ((src, secrets, _) in epgTargets) {
                onSourceProgress(src.id, "guide")
                val metaInfo = pendingMetaUpdates[src.id] ?: continue
                val (epgOutcome, combinedErr) = syncSourceGuideAfterPlaylistLocked(
                    metaInfo = metaInfo,
                    secrets = secrets,
                    ua = metaInfo.updatedSource.userAgent.ifBlank { globalDefaultUserAgent },
                    guideCtx = guideCtx,
                )
                if (combinedErr.isNotBlank()) {
                    errors.add("${src.name}: $combinedErr")
                }
                if (epgOutcome.errorMessage.isBlank()) onGuideFinished(metaInfo.updatedSource.id)
            }

            val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
            pruneExpiredEpgByChannel(nowSec, catchupDaysById)
            refreshSuggestedOffsetsLocked(nowSec)
            // A scheduled refresh can cover the entire catalog. All three deletes are global,
            // so check actual successful sources, including any disabled or newly added sources.
            if (failCount == 0 && okCount > 0 && !suppressOrphanPrune && !pruneCandidates.isNullOrEmpty() &&
                userPrefs.getString(PREF_SOURCE_FILTER_DSL_JSON).isNullOrBlank()
            ) {
                db.runInWriteTransaction {
                    val configured = db.playlistSourceDao().getAll()
                    if (configured.size == pendingMetaUpdates.size && configured.all {
                            it.enabled && it.id in pendingMetaUpdates && it.includedGroupsJson.isNullOrBlank()
                        }
                    ) {
                        // Resolve remaining IDs once across all sources. Unchanged providers need no
                        // per-source reads of saved channels or their encrypted playback metadata.
                        for (batch in pruneCandidates.chunked(450)) {
                            val installed = db.channelDao().installedIdsInBatch(batch)
                            if (installed.size == batch.size) continue
                            val missing = batch - installed.toSet()
                            db.favoriteDao().deleteOrphans(missing)
                            db.recentChannelDao().deleteOrphans(missing)
                            db.channelPrefDao().deleteOrphans(missing)
                        }
                    }
                }
            }
            if (runWalMaintenance && (okCount > 0 || failCount > 0)) {
                DialbirdDatabase.runWalMaintenance(db, truncate = true)
            }

            val visibleCount = db.channelDao().countVisibleChannels()
            val replayCount = db.sportsReplayDao().countEnabledReplays()
            SyncSummary(
                syncedSources = okCount,
                failedSources = failCount,
                totalVisibleChannels = visibleCount,
                totalReplays = replayCount,
                errorMessages = errors,
            )
        }
    }

    /**
     * Lightweight background/manual EPG-only refresh for all enabled sources.
     * Refreshes XMLTV feeds and Stalker portal guides without re-downloading playlists,
     * rebuilding channel rows, or touching FTS tables.
     */
    suspend fun syncEpgOnlyEnabledSources(
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        onlySourceIds: Set<String>? = null,
        onGuideFinished: (String) -> Unit = {},
        onSourceProgress: (sourceId: String, stage: String) -> Unit = { _, _ -> },
        runWalMaintenance: Boolean = true,
    ): SyncSummary = globalSyncMutex.withLock {
        SyncRequests.run {
            try {
                recoverPendingDeletions()
                refreshActiveConfiguredSecrets()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return@run SyncSummary(
                    0,
                    1,
                    0,
                    0,
                    listOf(msg(SyncStringKey.ERR_CREDS_UNAVAILABLE, "Credential storage unavailable. Unlock the device and retry.")),
                )
            }
            val sources = db.playlistSourceDao().getEnabled().let { all ->
                if (onlySourceIds == null) all else all.filter { it.id in onlySourceIds }
            }
            if (sources.isEmpty()) {
                return@run SyncSummary(0, 0, 0, 0, emptyList())
            }
            var guideCtx = loadActiveGuideContext()

            var okCount = 0
            var failCount = 0
            val errors = mutableListOf<String>()

            for (enabledSrc in sources) {
                onSourceProgress(enabledSrc.id, "guide")
                var src = enabledSrc
                var catalogCheckError: String? = null
                var catalogRefreshed = false
                if (SourceType.fromString(src.sourceType) == SourceType.DISPATCHARR) {
                    // Dispatcharr changes (numbering, names, groups, logos) are followed even in EPG-only scope:
                    // a cheap M3U fingerprint check triggers a catalog refresh only when something changed. Like
                    // the foreground watcher, the catalog rebuild is deferred while playback, Cast or a recording
                    // is active (DEFER); the guide refresh below still runs in that case.
                    val check = refreshDispatcharrCatalogIfChangedLocked(
                        src,
                        globalDefaultUserAgent,
                        UserMarketPrefs(),
                        busy = isDispatcharrRefreshBusy(),
                    )
                    if (check.error != null) {
                        // Record the catalog-check error but still try the guide (the M3U fetch alone may fail).
                        catalogCheckError = check.error
                        errors.add("${src.name}: ${check.error}")
                        effectiveGuideHealthStore.recordPlaylistFailure(src.id, src.name, check.error)
                    }
                    if (check.catalogRefreshed) {
                        catalogRefreshed = true
                        src = check.updatedSource
                        guideCtx = loadActiveGuideContext()
                    }
                }
                val epgOutcome = refreshEpgOnlyForSourceLocked(src, globalDefaultUserAgent, guideCtx, catalogChanged = catalogRefreshed)
                if (catalogCheckError != null) {
                    val combinedCheckErr = listOf(catalogCheckError, epgOutcome.errorMessage.trim())
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .joinToString(" · ")
                    db.playlistSourceDao().updateSyncError(src.id, combinedCheckErr)
                }
                if (epgOutcome.guideAdvanced && catalogCheckError == null) okCount++ else failCount++
                if (epgOutcome.errorMessage.isBlank() && catalogCheckError == null) onGuideFinished(src.id)
                if (epgOutcome.errorMessage.isNotBlank()) errors.add("${src.name}: ${epgOutcome.errorMessage}")
            }

            val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
            pruneExpiredEpgByChannel(nowSec, guideCtx.catchupDaysById)
            if (okCount > 0) {
                refreshSuggestedOffsetsLocked(nowSec)
                if (runWalMaintenance) {
                    DialbirdDatabase.runWalMaintenance(db, truncate = true)
                }
            }
            SyncSummary(
                syncedSources = okCount,
                failedSources = failCount,
                totalVisibleChannels = db.channelDao().countVisibleChannels(),
                totalReplays = db.sportsReplayDao().countEnabledReplays(),
                errorMessages = errors,
            )
        }
    }

    /** Playback (incl. Cast) or a recording is active: Dispatcharr catalog rebuilds wait for the next idle check. */
    private fun isDispatcharrRefreshBusy(): Boolean =
        com.dialbird.app.data.sync.PlaybackActivityGate.isPlaybackActiveOrRecent() ||
            hasRunningRecordingsHook()

    private data class DispatcharrCatalogCheck(
        val updatedSource: PlaylistSourceEntity,
        val action: DispatcharrRefreshAction,
        val catalogRefreshed: Boolean = false,
        val error: String? = null,
        val warning: String? = null,
    )

    /**
     * Cheap Dispatcharr change check (caller holds [globalSyncMutex]): downloads the small M3U output, compares
     * its fingerprint with the stored one and, when it changed (or the source has no channels yet), refreshes the
     * catalog from the already-downloaded bytes and re-runs cross-source dedup. Never throws (except cancellation).
     */
    private suspend fun refreshDispatcharrCatalogIfChangedLocked(
        source: PlaylistSourceEntity,
        globalDefaultUserAgent: String,
        marketPrefs: UserMarketPrefs,
        busy: Boolean,
        nowSec: Long = (Clock.System.now().toEpochMilliseconds() / 1000L),
        runFullSourceSync: Boolean = false,
    ): DispatcharrCatalogCheck {
        // M185: Never download or SHA-256-hash the full Dispatcharr M3U while playback, recording, or Cast is active.
        if (busy) {
            return DispatcharrCatalogCheck(source, DispatcharrRefreshAction.DEFER)
        }
        val secrets = try {
            secretProvider.getSecrets(source.id)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return DispatcharrCatalogCheck(
                source,
                DispatcharrRefreshAction.NONE,
                error = msg(SyncStringKey.ERR_CREDS_UNLOCK_RETRY, "Credential storage unavailable. Try again after unlocking the device."),
            )
        }
        val cfg = DispatcharrConfig.fromSecrets(secrets)
            ?: return DispatcharrCatalogCheck(
                source,
                DispatcharrRefreshAction.NONE,
                error = msg(SyncStringKey.ERR_DISPATCHARR_URL_INVALID, "The Dispatcharr server address is missing or invalid. Edit the source."),
            )
        val ua = StreamUrlResolver.sanitizeHeaderValue(source.userAgent.ifBlank { globalDefaultUserAgent })
            .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val bytes = try {
            dispatcharrClient.fetchPlaylistBytesAsync(cfg, ua)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            SyncRequests.checkActive()
            return DispatcharrCatalogCheck(source, DispatcharrRefreshAction.NONE, error = providerError(e, secrets))
        }
        val fp = DispatcharrIngest.fingerprint(cfg, bytes)
        val hasChannels = db.channelDao().countForSource(source.id) > 0
        if (fp == source.playlistEtag && (hasChannels || source.playlistEtag.isNotBlank())) {
            effectiveGuideHealthStore.recordPlaylistSync(
                sourceId = source.id,
                sourceName = source.name,
                syncEpochSec = nowSec,
                errorMessage = "",
            )
        }
        val healthEntry = effectiveGuideHealthStore.snapshot()[source.id]
        val guideFailedLastSync = SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR &&
            (healthEntry?.lastGuideError?.isNotBlank() ?: source.lastSyncError.isNotBlank())
        val action = DispatcharrRefreshPolicy.decide(
            storedFingerprint = source.playlistEtag,
            freshFingerprint = fp,
            hasChannels = hasChannels,
            lastSyncEpochSec = source.lastSyncEpochSec,
            nowSec = nowSec,
            busy = busy,
            guideFailedLastSync = guideFailedLastSync,
            lastGuideAttemptEpochSec = healthEntry?.lastGuideAttemptEpochSec ?: 0L,
            consecutiveGuideFailures = healthEntry?.consecutiveGuideFailures ?: 0,
        )
        if (action != DispatcharrRefreshAction.FULL_SOURCE_SYNC) {
            if (action != DispatcharrRefreshAction.EPG_ONLY && fp == source.playlistEtag && source.lastSyncError.isNotBlank()) {
                val remainingGuideErr = healthEntry?.lastGuideError?.trim().orEmpty()
                db.playlistSourceDao().updateSyncError(source.id, remainingGuideErr)
                return DispatcharrCatalogCheck(source.copy(lastSyncError = remainingGuideErr), action)
            }
            return DispatcharrCatalogCheck(source, action)
        }
        if (runFullSourceSync) {
            val outcome = syncSingleSourceLocked(source, globalDefaultUserAgent, marketPrefs, prefetched = bytes)
            if (outcome.playlistError != null) {
                return DispatcharrCatalogCheck(source, action, error = outcome.playlistError)
            }
            val refreshed = db.playlistSourceDao().getById(source.id) ?: source
            return DispatcharrCatalogCheck(refreshed, action, catalogRefreshed = true, warning = outcome.warning)
        }
        val res = syncPlaylistLocked(source, globalDefaultUserAgent, marketPrefs, prefetchedDispatcharrPlaylist = bytes)
        if (res.playlistError != null) {
            return DispatcharrCatalogCheck(source, action, error = res.playlistError)
        }
        db.runInWriteTransaction {
            deduplicateLocked(publish = false)
        }
        publishCatalogChangesLocked()
        recordLogoDiagnosticsLocked(source.id, source.name)
        // The caller's EPG step persists sync meta (fingerprint, budget) from the returned source.
        return DispatcharrCatalogCheck(res.updatedSource, action, catalogRefreshed = true, warning = res.replayWarning.ifBlank { null })
    }

    /**
     * Foreground/background change watcher for Dispatcharr sources (Plex-style "follow the server"). For each
     * enabled DISPATCHARR source it fetches the M3U output, compares fingerprints and runs a full source refresh
     * (catalog + EPG) only on change, or an EPG-only refresh when the guide is older than
     * [DispatcharrRefreshPolicy.EPG_MAX_AGE_SEC]. Work is deferred while [isBusy] (playback/recording). Returns an
     * empty result without waiting when another sync holds the lock. Errors are collected, never thrown.
     */
    suspend fun checkDispatcharrSourcesForChanges(
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        marketPrefs: UserMarketPrefs = UserMarketPrefs(),
        isBusy: () -> Boolean = ::isDispatcharrRefreshBusy,
        nowSec: Long = (Clock.System.now().toEpochMilliseconds() / 1000L),
    ): DispatcharrChangeCheckResult {
        val hasEnabledDispatcharr = db.playlistSourceDao().getEnabled()
            .any { SourceType.fromString(it.sourceType) == SourceType.DISPATCHARR }
        if (!hasEnabledDispatcharr) return DispatcharrChangeCheckResult.EMPTY
        // Await UI calm OUTSIDE globalSyncMutex so user-initiated syncs/deletes are never starved for 15s/source (P1-45).
        CalmWorkGate.awaitCalm(quietMs = CalmWorkGate.DEFAULT_QUIET_MS, maxPauseMs = 15_000L)
        if (!globalSyncMutex.tryLock()) return DispatcharrChangeCheckResult.EMPTY
        try {
            return SyncRequests.run {
                val dispatcharrSources = db.playlistSourceDao().getEnabled()
                    .filter { SourceType.fromString(it.sourceType) == SourceType.DISPATCHARR }
                if (dispatcharrSources.isEmpty()) return@run DispatcharrChangeCheckResult.EMPTY
                // M185: Skip secret reads and full M3U downloads when busy with playback, recording, or Cast.
                if (isBusy()) {
                    return@run DispatcharrChangeCheckResult.EMPTY.copy(
                        deferredSourceIds = dispatcharrSources.map { it.id },
                    )
                }
                try {
                    refreshActiveConfiguredSecrets()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    return@run DispatcharrChangeCheckResult.EMPTY.copy(
                        errors = listOf(msg(SyncStringKey.ERR_CREDS_UNAVAILABLE, "Credential storage unavailable. Unlock the device and retry.")),
                    )
                }
                val refreshed = ArrayList<String>()
                val epgRefreshed = ArrayList<String>()
                val deferred = ArrayList<String>()
                val errors = ArrayList<String>()
                var guideCtx: ActiveGuideContext? = null
                for (src in dispatcharrSources) {
                    val check = refreshDispatcharrCatalogIfChangedLocked(
                        source = src,
                        globalDefaultUserAgent = globalDefaultUserAgent,
                        marketPrefs = marketPrefs,
                        busy = isBusy(),
                        nowSec = nowSec,
                        runFullSourceSync = true,
                    )
                    if (check.error != null) {
                        errors.add("${src.name}: ${check.error}")
                        db.playlistSourceDao().updateSyncError(src.id, check.error)
                        effectiveGuideHealthStore.recordPlaylistFailure(src.id, src.name, check.error)
                        continue
                    }
                    when (check.action) {
                        DispatcharrRefreshAction.FULL_SOURCE_SYNC -> {
                            refreshed.add(src.id)
                            guideCtx = null
                            check.warning?.let { errors.add("${src.name}: $it") }
                        }
                        DispatcharrRefreshAction.EPG_ONLY -> {
                            val ctx = guideCtx ?: loadActiveGuideContext().also { guideCtx = it }
                            val outcome = refreshEpgOnlyForSourceLocked(src, globalDefaultUserAgent, ctx)
                            if (outcome.errorMessage.isBlank()) {
                                epgRefreshed.add(src.id)
                            } else {
                                errors.add("${src.name}: ${outcome.errorMessage}")
                            }
                        }
                        DispatcharrRefreshAction.DEFER -> deferred.add(src.id)
                        DispatcharrRefreshAction.NONE -> Unit
                    }
                }
                if (epgRefreshed.isNotEmpty()) {
                    pruneExpiredEpgInBatches((Clock.System.now().toEpochMilliseconds() / 1000L) - 30L * 86_400L - 14L * 3600L)
                }
                if (refreshed.isNotEmpty() || epgRefreshed.isNotEmpty()) {
                    DialbirdDatabase.runWalMaintenance(db, truncate = true)
                }
                DispatcharrChangeCheckResult(
                    checkedSources = dispatcharrSources.size,
                    refreshedSourceIds = refreshed,
                    epgRefreshedSourceIds = epgRefreshed,
                    deferredSourceIds = deferred,
                    errors = errors,
                )
            }
        } finally {
            globalSyncMutex.unlock()
        }
    }

    private suspend fun recordLogoDiagnosticsLocked(sourceId: String, sourceName: String) {
        var totalVisible = 0
        var missingLogoUrl = 0
        var afterRowId = Long.MIN_VALUE
        while (true) {
            val page = db.channelDao().getSourceChannelsPage(sourceId, afterRowId, 1024)
            if (page.isEmpty()) break
            for (row in page) {
                val ch = row.channel
                if (ch.visibility == "visible") {
                    totalVisible++
                    if (ch.logoUrl.isBlank()) missingLogoUrl++
                }
            }
            if (page.size < 1024) break
            afterRowId = page.last().pageKey
            kotlinx.coroutines.yield()
        }
        val prevLoadFailures = effectiveGuideHealthStore.snapshot()[sourceId]?.logoDiagnostics?.logoLoadFailureCount ?: 0
        effectiveGuideHealthStore.recordLogoDiagnostics(
            sourceId = sourceId,
            sourceName = sourceName,
            diagnostics = LogoDiagnosticsSummary(
                totalVisibleChannels = totalVisible,
                missingLogoUrlCount = missingLogoUrl,
                logoLoadFailureCount = prevLoadFailures,
            ),
            nowMs = clockNowMs(),
        )
    }

    private suspend fun recordGuideHealthLocked(
        source: PlaylistSourceEntity,
        epgOutcome: EpgSyncOutcome,
        nowSec: Long,
        visCount: Int,
        catalogChanged: Boolean,
    ) {
        val epgSucceeded = epgOutcome.errorMessage.isBlank()
        val prevHealth = effectiveGuideHealthStore.snapshot()[source.id]
        val maxEndEpochSec = when {
            !epgSucceeded -> null
            !epgOutcome.committedNewPrograms && prevHealth != null && prevHealth.maxProgramEndEpochSec > 0L ->
                prevHealth.maxProgramEndEpochSec
            else -> db.epgProgramDao().maxEndEpochSecForSource(source.id)
        }
        // R7: Skip the channels x epg_programs EXISTS join on HTTP 304 or failed EPG
        // when catalog & visible count are unchanged and a valid matchedChannels count is already recorded.
        val matchedCount = if (
            (!epgSucceeded || (!epgOutcome.committedNewPrograms && !catalogChanged)) &&
            prevHealth != null && prevHealth.matchedChannels >= 0 && prevHealth.guideChannels == visCount
        ) {
            -1
        } else {
            db.channelDao().countVisibleChannelsWithGuideForSource(source.id)
        }
        val mergedCount = db.channelDao().countStandbyForSource(source.id)
        effectiveGuideHealthStore.recordGuideResult(
            sourceId = source.id,
            sourceName = source.name,
            attemptEpochSec = nowSec,
            succeeded = epgSucceeded,
            epgConfigured = epgOutcome.epgConfigured,
            programsParsedRaw = epgOutcome.parsedRawCount,
            programsUnmatchedChannel = epgOutcome.unmatchedChannelCount,
            programsKept = if (epgOutcome.guideAdvanced) epgOutcome.keptCount else source.lastSyncEpgCount,
            emptyFeedReturned = epgOutcome.emptyFeedReturned,
            errorMessage = epgOutcome.errorMessage,
            maxProgramEndEpochSec = maxEndEpochSec,
            matchedChannels = matchedCount,
            guideChannels = visCount,
            mergedChannels = mergedCount,
        )
        val depthNowMs = clockNowMs()
        val depthNowSec = depthNowMs / 1000L
        val depthStale = prevHealth == null ||
            !prevHealth.depthMetrics.hasAnyMetrics ||
            depthNowMs < prevHealth.updatedAtMs ||
            (depthNowMs - prevHealth.updatedAtMs) >= DEPTH_REFRESH_INTERVAL_MS
        if (epgOutcome.committedNewPrograms || depthStale) {
            val depthRows = db.epgProgramDao().listLiveDepthRowsForSource(
                sourceId = source.id,
                windowStartSec = depthNowSec,
                windowEndSec = depthNowSec + 7L * 86_400L,
            )
            effectiveGuideHealthStore.recordGuideDepthMetrics(
                sourceId = source.id,
                sourceName = source.name,
                metrics = EpgSyncCoordinator.computeGuideDepthMetrics(depthRows, depthNowSec),
                nowMs = depthNowMs,
            )
        }
    }

    /** Shared Pass-2 / single-source guide sync, source meta persistence, and health recording (`CR1`). */
    private suspend fun syncSourceGuideAfterPlaylistLocked(
        metaInfo: PlaylistSyncInternalResult,
        secrets: SourceSecrets,
        ua: String,
        guideCtx: ActiveGuideContext,
    ): Pair<EpgSyncOutcome, String> {
        val updatedSrc = metaInfo.updatedSource
        val visCount = db.channelDao().countVisibleForSource(updatedSrc.id)
        val epgUrls = StreamUrlResolver.resolveAllEffectiveEpgUrlsAtDnsIndex(
            source = updatedSrc,
            secrets = secrets,
            discoveredThisSync = metaInfo.discoveredEpgUrls,
            backupDnsIndex = metaInfo.preferredXtreamDnsIndex,
        )
        val srcRows = guideCtx.aliasesBySource[updatedSrc.id].orEmpty()
        val epgOutcome = if (epgUrls.isEmpty() && metaInfo.inlineGuideOutcome != null) {
            metaInfo.inlineGuideOutcome
        } else {
            syncEpgForSourceLocked(
                source = updatedSrc,
                secrets = secrets,
                epgUrls = epgUrls,
                ua = ua,
                activeTvgIdsLower = guideCtx.activeTvgIdsLower,
                displayNameToTvgIdLower = guideAliases(srcRows),
                fallbackTargets = guideFallbackTargets(srcRows),
                sourceLocalIds = EpgSyncCoordinator.sourceLocalGuideIds(srcRows),
                maxCatchupDays = guideCtx.maxCatchupDays,
                futureHours = guideCtx.futureHours,
                preferredXtreamDnsIndex = metaInfo.preferredXtreamDnsIndex,
                catchupDaysById = guideCtx.catchupDaysById,
                sharedScope = guideCtx.sharedScope,
            )
        }
        val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
        val combinedErr = listOf(metaInfo.replayWarning, epgOutcome.errorMessage)
            .map { it.trim().trimEnd('.') }
            .filter(String::isNotEmpty)
            .joinToString(". ")
        db.playlistSourceDao().updateSyncMeta(
            id = updatedSrc.id,
            epochSec = if (epgOutcome.guideAdvanced) nowSec else updatedSrc.lastSyncEpochSec,
            channelCount = visCount,
            epgCount = if (epgOutcome.guideAdvanced) epgOutcome.keptCount else updatedSrc.lastSyncEpgCount,
            error = combinedErr,
            maxConnections = updatedSrc.maxConnections,
            expiryEpochSec = updatedSrc.accountExpiryEpochSec,
            playlistEtag = updatedSrc.playlistEtag,
            playlistLastModified = updatedSrc.playlistLastModified,
            epgEtag = epgOutcome.etag,
            epgLastModified = epgOutcome.lastModified,
            serverTimezone = updatedSrc.serverTimezone,
        )
        recordGuideHealthLocked(
            source = updatedSrc,
            epgOutcome = epgOutcome,
            nowSec = nowSec,
            visCount = visCount,
            catalogChanged = metaInfo.catalogChanged,
        )
        return epgOutcome to combinedErr
    }

    /** EPG-only refresh of one source (caller holds [globalSyncMutex]); persists sync meta and returns the outcome. */
    private suspend fun refreshEpgOnlyForSourceLocked(
        src: PlaylistSourceEntity,
        globalDefaultUserAgent: String,
        guideCtx: ActiveGuideContext,
        catalogChanged: Boolean = false,
    ): EpgSyncOutcome {
                val activeTvgIdsLower = guideCtx.activeTvgIdsLower
                val maxCatchupDays = guideCtx.maxCatchupDays
                val futureHours = guideCtx.futureHours
                val srcRows = guideCtx.aliasesBySource[src.id].orEmpty()
                val secrets = try {
                    secretProvider.getSecrets(src.id)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
                val ua = src.userAgent.ifBlank { globalDefaultUserAgent }
                val visCount = db.channelDao().countVisibleForSource(src.id)
                val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)

                val epgOutcome: EpgSyncOutcome = if (secrets == null) {
                    EpgSyncOutcome(
                        keptCount = src.lastSyncEpgCount,
                        etag = src.epgEtag,
                        lastModified = src.epgLastModified,
                        errorMessage = msg(SyncStringKey.ERR_CREDS_UNAVAILABLE, "Credential storage unavailable. Unlock the device and retry."),
                    )
                } else if (
                    SourceType.fromString(src.sourceType) == SourceType.STALKER && secrets.epgUrl.isBlank()
                ) {
                    try {
                        val portal = StalkerPortal.acquireSharedSessionAsync(src.id, secrets, ua, httpClient)
                        val epgIds = HashMap<String, String>()
                        val seenGuideIds = HashSet<String>()
                        val published = srcRows.mapTo(HashSet()) { it.tvgIdLower }
                        portal.channelsAsync { candidate, _ ->
                            val rawId = candidate.streamRef.removePrefix("stalker:")
                            val tvgId = SmartChannelMapper.sanitizeMetadataField(candidate.tvgId).lowercase()
                            val guideId = if (tvgId.isNotEmpty()) tvgId else {
                                val local = "dialbird-name:" + SmartChannelMapper.makeDeterministicChannelId(src.id, candidate.streamRef)
                                // Rows imported before numbers became source-local keep theirs until the next playlist sync.
                                if (local in published) local else SmartChannelMapper.sanitizeMetadataField(rawId).lowercase()
                            }
                            if (rawId.isNotEmpty() && guideId in published && seenGuideIds.add(guideId)) {
                                epgIds[rawId] = guideId
                            }
                        }
                        EpgSyncCoordinator.syncInlineGuideLocked(
                            db = db,
                            source = src,
                            read = { stagingId, onBatch -> portal.guideStreamingAsync(stagingId, epgIds, batchSize = 500, onBatch = onBatch) },
                            onFailure = { StalkerPortal.invalidateSharedSession(src.id) },
                            unavailableMessage = {
                                msg(
                                    SyncStringKey.ERR_PORTAL_GUIDE_UNAVAILABLE,
                                    "Portal guide unavailable. You can add an XMLTV URL.",
                                )
                            },
                            guideHealthStore = effectiveGuideHealthStore,
                            activeTvgIdsLower = activeTvgIdsLower,
                            mappingSignature = GuideCoverageGuard.computeMappingSignature(src.includedGroupsJson, activeTvgIdsLower),
                            futureHours = futureHours,
                            nowMs = clockNowMs,
                            guideShrankMessage = {
                                msg(
                                    SyncStringKey.ERR_GUIDE_SHRANK,
                                    "The guide feed shrank unexpectedly. Existing listings retained. Refresh again after confirming or accept the reduced guide.",
                                )
                            },
                        )
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        StalkerPortal.invalidateSharedSession(src.id)
                        EpgSyncOutcome(
                            keptCount = db.epgProgramDao().countForSource(src.id),
                            etag = src.epgEtag,
                            lastModified = src.epgLastModified,
                            epgConfigured = true,
                            errorMessage = msg(
                                SyncStringKey.ERR_PORTAL_GUIDE_UNAVAILABLE,
                                "Portal guide unavailable. You can add an XMLTV URL.",
                            ),
                        )
                    }
                } else {
                    val epgUrls = StreamUrlResolver.resolveAllEffectiveEpgUrls(src, secrets, secrets.discoveredEpgUrls)
                    syncEpgForSourceLocked(
                        source = src,
                        secrets = secrets,
                        epgUrls = epgUrls,
                        ua = ua,
                        activeTvgIdsLower = activeTvgIdsLower,
                        displayNameToTvgIdLower = guideAliases(srcRows),
                        fallbackTargets = guideFallbackTargets(srcRows),
                        sourceLocalIds = EpgSyncCoordinator.sourceLocalGuideIds(srcRows),
                        maxCatchupDays = maxCatchupDays,
                        futureHours = futureHours,
                        catchupDaysById = guideCtx.catchupDaysById,
                sharedScope = guideCtx.sharedScope,
                    )
                }

                val health = effectiveGuideHealthStore.snapshot()[src.id]
                // Legacy databases can have an undifferentiated error and no sidecar entry.
                // Carry it until a playlist sync can resolve it.
                val unresolvedPlaylistErr = health?.lastPlaylistError?.trim() ?: src.lastSyncError.trim()
                if (health == null && unresolvedPlaylistErr.isNotEmpty()) {
                    effectiveGuideHealthStore.recordPlaylistFailure(src.id, src.name, unresolvedPlaylistErr)
                }
                val effectiveError = listOf(unresolvedPlaylistErr, epgOutcome.errorMessage.trim())
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .joinToString(" · ")
                db.playlistSourceDao().updateGuideMeta(
                    id = src.id,
                    epochSec = if (epgOutcome.guideAdvanced) nowSec else src.lastSyncEpochSec,
                    channelCount = visCount,
                    epgCount = if (epgOutcome.guideAdvanced) epgOutcome.keptCount else src.lastSyncEpgCount,
                    error = effectiveError,
                    epgEtag = epgOutcome.etag,
                    epgLastModified = epgOutcome.lastModified,
                )
                recordGuideHealthLocked(
                    source = src,
                    epgOutcome = epgOutcome,
                    nowSec = nowSec,
                    visCount = visCount,
                    catalogChanged = catalogChanged,
                )
                return epgOutcome
    }

    suspend fun syncSingleSource(
        sourceId: String,
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        marketPrefs: UserMarketPrefs = UserMarketPrefs(),
        reviewedLineup: String? = null,
    ): String? = globalSyncMutex.withLock {
        SyncRequests.run {
            val source = db.playlistSourceDao().getById(sourceId)
                ?: return@run msg(SyncStringKey.ERR_SOURCE_NOT_FOUND, "Source not found")
            try {
                refreshActiveConfiguredSecrets()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return@run msg(SyncStringKey.ERR_CREDS_UNAVAILABLE, "Credential storage unavailable. Unlock the device and retry.")
            }
            val outcome = syncSingleSourceLocked(source, globalDefaultUserAgent, marketPrefs, prefetched = null, reviewedLineup = reviewedLineup)
            if (outcome.playlistError == null) {
                DialbirdDatabase.runWalMaintenance(db, truncate = true)
            }
            outcome.playlistError ?: outcome.warning
        }
    }

    private data class SingleSourceOutcome(val playlistError: String?, val warning: String?)

    /** Full refresh (catalog + EPG) of one source; caller holds [globalSyncMutex] inside [SyncRequests.run]. */
    private suspend fun syncSingleSourceLocked(
        source: PlaylistSourceEntity,
        globalDefaultUserAgent: String,
        marketPrefs: UserMarketPrefs,
        prefetched: ByteArray?,
        reviewedLineup: String? = null,
    ): SingleSourceOutcome {
        val ua = source.userAgent.ifBlank { globalDefaultUserAgent }
        var catalogReplaced = false
        val plRes = syncPlaylistLocked(
            source,
            globalDefaultUserAgent,
            marketPrefs,
            prefetchedDispatcharrPlaylist = prefetched,
            reviewedLineup = reviewedLineup,
            onBeforeCatalogReplace = { catalogReplaced = true },
        )
        if (plRes.playlistError != null) {
            db.playlistSourceDao().updateSyncError(source.id, plRes.playlistError)
            effectiveGuideHealthStore.recordPlaylistFailure(source.id, source.name, plRes.playlistError)
            return SingleSourceOutcome(playlistError = plRes.playlistError, warning = null)
        }

        var singleVisCount = 0
        db.runInWriteTransaction {
            deduplicateLocked(publish = false)
            singleVisCount = db.channelDao().countVisibleForSource(source.id)
            db.playlistSourceDao().updateSyncMeta(
                id = source.id,
                epochSec = plRes.updatedSource.lastSyncEpochSec,
                channelCount = singleVisCount,
                epgCount = plRes.updatedSource.lastSyncEpgCount,
                error = plRes.replayWarning,
                maxConnections = plRes.updatedSource.maxConnections,
                expiryEpochSec = plRes.updatedSource.accountExpiryEpochSec,
                playlistEtag = plRes.updatedSource.playlistEtag,
                playlistLastModified = plRes.updatedSource.playlistLastModified,
                epgEtag = plRes.updatedSource.epgEtag,
                epgLastModified = plRes.updatedSource.epgLastModified,
                serverTimezone = plRes.updatedSource.serverTimezone,
            )
        }
        publishCatalogChangesLocked()
        val prevDiag = effectiveGuideHealthStore.snapshot()[source.id]?.logoDiagnostics
        if (catalogReplaced || prevDiag == null || prevDiag.totalVisibleChannels != singleVisCount) {
            recordLogoDiagnosticsLocked(source.id, plRes.updatedSource.name)
        }

        val guideCtx = loadActiveGuideContext()
        val latestSecrets = secretProvider.getSecrets(source.id)
        val (_, warning) = syncSourceGuideAfterPlaylistLocked(
            metaInfo = plRes.copy(catalogChanged = catalogReplaced),
            secrets = latestSecrets,
            ua = ua,
            guideCtx = guideCtx,
        )
        return SingleSourceOutcome(playlistError = null, warning = warning.ifBlank { null })
    }

    private suspend fun recoverPendingDeletions() {
        for (id in secretProvider.pendingDeletions()) {
            if (db.playlistSourceDao().getById(id) == null) secretProvider.deleteSecrets(id)
            else secretProvider.clearPendingDeletion(id)
        }
    }

    suspend fun deleteSource(
        sourceId: String,
        onProgressRemoved: (List<com.dialbird.app.data.db.PlaybackProgressEntity>) -> Unit = {},
    ) = globalSyncMutex.withLock {
        effectiveGuideHealthStore.removeSource(sourceId)
        withContext(platformIoDispatcher) {
            userPrefs.edit { remove("lineup_review_v1_$sourceId") }
            // The durable marker makes a crash between Room commit and vault removal recoverable.
            secretProvider.markPendingDeletion(sourceId)
            val cancelledBookings = mutableListOf<String>()
            val removedProgress = mutableListOf<com.dialbird.app.data.db.PlaybackProgressEntity>()
            val hasChannels = db.channelDao().countForSource(sourceId) > 0
            val hasEpgHint = db.extraEpgSourceDao().getById(sourceId) == null &&
                db.epgProgramDao().countForSource(sourceId) > 0
            var deletedEpg = false
            db.runWithDeferredFtsRebuild(deferChannelsFts = hasChannels, deferEpgFts = hasEpgHint) {
                // Never let a removed provider's booking silently retune another account.
                // Active captures, saved files and other providers are independent of this removal.
                val recordings = db.recordingDao()
                for (row in recordings.pending()) {
                    if (row.sourceId == sourceId && row.status == Recording.SCHEDULED &&
                        recordings.transitionWithCode(
                            row.id, Recording.SCHEDULED, Recording.FAILED, detailCode = RecordingDetailCodes.SOURCE_DISABLED,
                        ) == 1
                    ) cancelledBookings.add(row.id)
                }
                db.favoriteDao().deleteForSource(sourceId)
                db.recentChannelDao().deleteForSource(sourceId)
                db.channelPrefDao().deleteForSource(sourceId)
                db.reminderDao().deleteForSource(sourceId)
                removedProgress.addAll(db.playbackProgressDao().progressForSource(sourceId))
                db.playbackProgressDao().deleteForSource(sourceId)
                db.channelDao().deleteBySource(sourceId)
                db.channelDao().deleteStagingBySource("${sourceId}__staging")
                if (db.extraEpgSourceDao().getById(sourceId) == null) {
                    if (hasEpgHint || db.epgProgramDao().countForSource(sourceId) > 0) {
                        deletedEpg = true
                    }
                    db.epgProgramDao().deleteBySource(sourceId)
                }
                db.epgProgramDao().deleteStagingBySource("${sourceId}__staging")
                db.epgProgramDao().deleteStagingBySource("${sourceId}__staging_feed")
                db.sportsReplayDao().deleteBySource(sourceId)
                db.playlistSourceDao().deleteById(sourceId)
                catalogChangesPending = true
                deduplicateLocked(publish = false)
            }
            publishCatalogChangesLocked()
            if (deletedEpg) invalidateGuideProjection()
            if (removedProgress.isNotEmpty()) onProgressRemoved(removedProgress)
            secretProvider.deleteSecrets(sourceId)
            StalkerPortal.invalidateSharedSession(sourceId)
            // Purge deleted credentials & LAN artwork origin pins from in-memory resolver immediately (P1-45).
            runCatching { refreshActiveConfiguredSecrets() }
            DialbirdDatabase.runWalMaintenance(db, truncate = true)
            cancelledBookings.toList()
        }
    }

    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean) = globalSyncMutex.withLock {
        var updated = false
        db.runInWriteTransaction {
            if (db.playlistSourceDao().setEnabled(sourceId, enabled) != 0) {
                updated = true
                catalogChangesPending = true
                deduplicateLocked(publish = false)
            }
        }
        if (updated) publishCatalogChangesLocked()
    }

    /**
     * Lightweight read-only scan of channel groups available on [source] for the Selective Group Sync picker.
     * Rethrows provider/network failures; annotated so Kotlin/Native propagates them to Swift as errors.
     */
    @Throws(Exception::class)
    suspend fun fetchAvailableGroupsForSource(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): List<SourceGroupSummary> = withContext(platformIoDispatcher) {
        SyncRequests.run {
            val ua = StreamUrlResolver.sanitizeHeaderValue(
                source.userAgent.ifBlank { globalDefaultUserAgent },
            ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
            val counts = LinkedHashMap<String, Pair<String, Int>>()
            fun tally(rawGroup: String, countKnown: Boolean = true) {
                val sanitized = providerGroupLabel(rawGroup)
                val key = SourceGroupFilter.normalizeKey(sanitized)
                val label = if (SourceGroupFilter.isUngrouped(sanitized)) SourceGroupFilter.UNGROUPED_LABEL else sanitized
                val prev = counts[key]
                counts[key] = (prev?.first ?: label) to if (countKnown) (prev?.second ?: 0) + 1 else -1
            }
            when (SourceType.fromString(source.sourceType)) {
                SourceType.XTREAM -> {
                    val candidates = StreamUrlResolver.resolveXtreamBaseCandidates(secrets)
                    val attemptCount = maxOf(1, candidates.size)
                    var lastGroupErr: Exception? = null
                    for (dnsIndex in 0 until attemptCount) {
                        try {
                            val names = xtreamClient.fetchLiveCategoryNames(secrets, ua, dnsIndex)
                            names.forEach { tally(it, countKnown = false) }
                            // Missing category IDs are only known after an import. Avoid a full
                            // provider download just to check for uncategorized streams.
                            if (db.channelDao().hasUngroupedChannels(source.id)) {
                                tally(SourceGroupFilter.UNGROUPED_LABEL, countKnown = false)
                            }
                            lastGroupErr = null
                            break
                        } catch (e: Exception) {
                            if (e is CancellationException || e.message == "HTTP 429") throw e
                            lastGroupErr = e
                        }
                    }
                    if (lastGroupErr != null) throw lastGroupErr
                }
                SourceType.STALKER -> {
                    val portal = StalkerPortal.acquireSharedSessionAsync(source.id, secrets, ua, httpClient)
                    portal.channelsAsync { cand, _ -> tally(cand.rawGroup) }
                }
                SourceType.HDHOMERUN -> {
                    val host = hdHomeRunClient.normalizeBase(secrets.hdhomerunHost)
                    if (host.isNotEmpty() && hdHomeRunClient.isValidLanBase(host)) {
                        hdHomeRunClient.fetchLineupAsync(host, ua).candidates.forEach { tally(it.rawGroup) }
                    }
                }
                SourceType.DISPATCHARR -> {
                    val cfg = DispatcharrConfig.fromSecrets(secrets)
                        ?: throw IOException(msg(SyncStringKey.ERR_DISPATCHARR_URL_INVALID, "The Dispatcharr server address is missing or invalid. Edit the source."))
                    val bytes = dispatcharrClient.fetchPlaylistBytesAsync(cfg, ua)
                    DispatcharrIngest.parsePlaylist(
                        source = Buffer().write(bytes),
                        cfg = cfg,
                        redactionCtx = StreamUrlResolver.buildRedactionContext(source.id, secrets),
                        allowPrivateLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.DISPATCHARR, secrets),
                    ) { cand -> tally(cand.rawGroup) }
                }
                SourceType.JELLYFIN_LIVE -> fetchJellyfinChannels().forEach { tally(it.rawGroup) }
                SourceType.M3U_PLAYLIST -> {
                    val url = secrets.playlistUrl.trim()
                    val tokenCtx = StreamUrlResolver.buildRedactionContext(source.id, secrets)
                    val allowLanM3u = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, secrets)
                    val udpxyBase = userPrefs.getString(PREF_UDPXY_BASE_URL)?.trim()?.takeIf { it.isNotEmpty() }
                    val udpxyRewrite: ((String) -> String)? = if (udpxyBase != null && allowLanM3u) {
                        { raw -> com.dialbird.app.data.config.UdpxyRewritePolicy.rewriteIfEligible(raw, udpxyBase, allowPrivateLan = true) ?: raw }
                    } else null
                    suspend fun scan(stream: BufferedSource) {
                        val stats = M3uStreamParser.parseStreamingWithCommunityFallbackAsync(
                            stream, tokenCtx, allowPrivateLan = allowLanM3u, rewriteStreamUrl = udpxyRewrite,
                            // Count valid rows before building playback metadata and tokenizing URLs.
                            acceptLiveGroup = { group ->
                                tally(group)
                                false
                            },
                        ) {}
                        if (stats.truncated) throw IOException(msg(SyncStringKey.ERR_PLAYLIST_CATALOG_LIMIT, "Playlist exceeds the catalog limit."))
                    }
                    if (isLocalPlaylistDocument(url)) {
                        val opener = localDocumentOpener?.takeIf { it.handles(url) }
                            ?: throw IOException(msg(SyncStringKey.ERR_LOCAL_DOC_UNAVAILABLE, "Local document access unavailable"))
                        opener.openBufferedSource(url)?.use { stream ->
                            scan(stream)
                        } ?: throw IOException(msg(SyncStringKey.ERR_PLAYLIST_DOC_UNAVAILABLE, "Playlist document unavailable"))
                    } else if (url.isNotEmpty()) {
                        httpClient.openStreamBufferedAsync(url, ua, StreamUrlResolver.safeCustomHeadersForUrl(url, secrets), longCatalogImport = true, allowPrivateLan = allowLanM3u).use { resp ->
                            scan(resp.source)
                        }
                    }
                }
            }
            counts.values
                .map { (name, cnt) -> SourceGroupSummary(groupName = name, channelCount = cnt) }
                .sortedWith(compareByDescending<SourceGroupSummary> { it.channelCount }.thenBy { it.groupName.lowercase() })
        }
    }

    /** With [publish] false, the caller follows up with [publishCatalogChangesLocked] once its transaction commits. */
    private suspend fun deduplicateLocked(publish: Boolean = true) {
        val sources = db.playlistSourceDao().getEnabled().associateBy { it.id }
        val preferredIds = HashSet<String>(db.favoriteDao().getAllIdsAcrossProfiles())
        for (pref in db.channelPrefDao().getAll()) {
            if (!pref.isDefault()) preferredIds.add(pref.channelId)
        }
        val rows = db.channelDao().getDedupRowsForEnabledSources()
        val changes = SmartChannelMapper.computeDeduplicationRowDiffs(rows, sources, preferredIds)
        if (changes.isNotEmpty()) {
            catalogChangesPending = true
            db.channelDao().updateVisibilityPairs(changes)
        }
        // A6: Keep stored visible channel counts accurate for every enabled source after dedup.
        val visibleCounts = db.channelDao().countVisibleGroupedBySource().associate { it.sourceId to it.count }
        for ((srcId, src) in sources) {
            val actual = visibleCounts[srcId] ?: 0
            if (src.lastSyncChannelCount != actual) {
                db.playlistSourceDao().updateChannelCount(srcId, actual)
            }
        }
        if (publish) {
            catalogChangesPending = false
            catalogPublications.update { it + 1 }
        }
    }

    /** Publishes only when channel rows changed, so an unchanged refresh does not reload the whole catalogue. */
    private fun publishCatalogChangesLocked() {
        if (!catalogChangesPending) return
        catalogChangesPending = false
        catalogPublications.update { it + 1 }
    }

    internal suspend fun remapChannelIdsLocked(oldToNew: Map<String, String>) =
        ChannelIdRemapper.remapChannelIdsLocked(db, oldToNew)

    suspend fun reclassifyLocalChannelsForMarkets(marketPrefs: UserMarketPrefs) = globalSyncMutex.withLock {
        withContext(platformIoDispatcher) {
            val sources = db.playlistSourceDao().getAll().filter {
                it.enabled && !SmartChannelMapper.isDispatcharrSource(it) &&
                    ClassificationMode.fromString(it.classificationMode) == ClassificationMode.RAW_PROVIDER_SMART_FILTER
            }
            if (sources.isEmpty()) return@withContext
            val matcher = SmartChannelMapper.compileMarketMatcher(marketPrefs)
            val buckets = SmartChannelMapper.AFFILIATE_BUCKETS.toList()
            db.runInWriteTransaction {
                for (source in sources) {
                    var cursor = Long.MIN_VALUE
                    var changed = false
                    while (true) {
                        val page = db.channelDao().getMarketPage(source.id, buckets, cursor)
                        if (page.isEmpty()) break
                        cursor = page.last().pageKey
                        val rebound = SmartChannelMapper.reclassifyExistingChannels(source, page.map { it.channel }, marketPrefs, matcher)
                        if (rebound.isNotEmpty()) {
                            db.channelDao().updateReclassifiedChannels(rebound)
                            changed = true
                        }
                    }
                    if (changed) {
                        db.playlistSourceDao().clearLineupDigest(source.id)
                        catalogChangesPending = true
                    }
                }
                deduplicateLocked(publish = false)
            }
            publishCatalogChangesLocked()
        }
    }

    private data class PlaylistSyncInternalResult(
        val updatedSource: PlaylistSourceEntity,
        val channelCount: Int = 0,
        val discoveredEpgUrls: List<String> = emptyList(),
        val playlistError: String? = null,
        val replayWarning: String = "",
        val inlineGuideOutcome: EpgSyncOutcome? = null,
        val preferredXtreamDnsIndex: Int = 0,
        val catalogChanged: Boolean = false,
    )

    private fun marketPrefsFingerprint(marketPrefs: UserMarketPrefs): String {
        if (marketPrefs.primaryMetroKeys.isEmpty() &&
            marketPrefs.regionalMetroKeys.isEmpty() &&
            marketPrefs.enabledRegions.isEmpty() &&
            marketPrefs.allMetros.isEmpty()
        ) return ""
        val sb = StringBuilder(128)
        sb.append("p=")
        marketPrefs.primaryMetroKeys.sorted().joinTo(sb, ",")
        sb.append("|r=")
        marketPrefs.regionalMetroKeys.sorted().joinTo(sb, ",")
        sb.append("|e=")
        marketPrefs.enabledRegions.sorted().joinTo(sb, ",")
        sb.append("|m=")
        marketPrefs.allMetros.joinTo(sb, ",") { "${it.key}:${it.callSigns.size}" }
        return sb.toString()
    }

    private suspend fun syncPlaylistLocked(
        source: PlaylistSourceEntity,
        globalDefaultUserAgent: String,
        marketPrefs: UserMarketPrefs,
        previousSourceCount: Int? = null,
        pruneCandidates: MutableSet<String>? = null,
        prefetchedDispatcharrPlaylist: ByteArray? = null,
        reviewedLineup: String? = null,
        onBeforeCatalogReplace: suspend () -> Unit = {},
    ): PlaylistSyncInternalResult {
        val secrets = try {
            secretProvider.getSecrets(source.id)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return PlaylistSyncInternalResult(
                source,
                playlistError = msg(SyncStringKey.ERR_CREDS_UNLOCK_RETRY, "Credential storage unavailable. Try again after unlocking the device."),
            )
        }
        val ua = StreamUrlResolver.sanitizeHeaderValue(
            source.userAgent.ifBlank { globalDefaultUserAgent },
        ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
        val stagingId = "${source.id}__staging"
        var heldReadCount = 0
        val reviewKey = "lineup_review_v1_${source.id}"

        return runCatching {
            val sType = SourceType.fromString(source.sourceType)
            val configuredMax = (secrets.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            val resolvedPrevSourceCount = previousSourceCount ?: db.channelDao().countForSource(source.id)
            val parsedGroups = SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson)
            if (SourceGroupFilter.INVALID_FILTER_SENTINEL in parsedGroups) {
                throw IOException("Invalid source group selection. Choose groups again.")
            }
            val allowedGroupKeys = parsedGroups.mapTo(LinkedHashSet()) {
                SourceGroupFilter.normalizeKey(providerGroupLabel(it))
            }
            // Choosing a group opts it into the lineup even if its market isn't recognized.
            // The remaining Smart rules still apply to individual channels in that group.
            val mappingSource = if (allowedGroupKeys.isEmpty()) source else source.copy(includeUnmatchedGroups = true)
            val isDispatcharr = sType == SourceType.DISPATCHARR
            val isCurated = ClassificationMode.fromString(mappingSource.classificationMode) == ClassificationMode.CURATED_PASSTHROUGH
            // R5: Compile the market matcher at most once per source (0 times for Dispatcharr or empty curated metros).
            val sharedMatcher = if (isDispatcharr || (isCurated && marketPrefs.allMetros.isEmpty())) {
                null
            } else {
                SmartChannelMapper.compileMarketMatcher(marketPrefs)
            }
            val primaryMapper = if (isDispatcharr) {
                { candidate: MappedChannelCandidate -> SmartChannelMapper.mapDispatcharrCandidate(source, candidate) }
            } else {
                SmartChannelMapper.streamingMapper(mappingSource, nowSec, marketPrefs, precompiledMatcher = sharedMatcher)
            }
            val originalMapper = if (isDispatcharr || isCurated) {
                primaryMapper
            } else {
                SmartChannelMapper.streamingMapper(
                    source.copy(classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name),
                    nowSec,
                    marketPrefs,
                    precompiledMatcher = sharedMatcher,
                )
            }
            val rawFilterMap = userPrefs.getString(PREF_SOURCE_FILTER_DSL_JSON)?.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { kotlinx.serialization.json.Json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
            }.orEmpty()
            val rawFilterDsl = rawFilterMap[source.id]?.trim().orEmpty()
            val compiledFilterDsl = rawFilterDsl.takeIf { it.isNotEmpty() }?.let {
                com.dialbird.app.data.mapping.SourceFilterDsl.compile(it)
            }
            val udpxyBaseUrl = userPrefs.getString(PREF_UDPXY_BASE_URL)?.trim()?.takeIf { it.isNotEmpty() }
            val profileIds = db.userProfileDao().getAll().mapTo(mutableSetOf()) { it.id }
            profileIds += com.dialbird.app.data.db.UserProfileEntity.DEFAULT_ID
            val preferenceIds = ChannelIdRemapper.preferenceChannelIds(userPrefs, profileIds)
            val protectionKey = "ambiguous_m3u_channels_" + source.id
            val protectedIds = userPrefs.getStringSet(protectionKey)
            pruneCandidates?.removeAll(protectedIds)
            val ingestCtx = PlaylistIngestContext(
                preferenceIds = preferenceIds,
                savedIds = if (sType == SourceType.XTREAM || sType == SourceType.STALKER || sType == SourceType.JELLYFIN_LIVE) {
                    ChannelIdRemapper.collectUserReferencedIds(db) + preferenceIds
                } else {
                    emptySet()
                },
                confirmedReadCount = effectiveGuideHealthStore.snapshot()[source.id]?.heldReadCount ?: 0,
                impactGuard = PlaylistImpactGuard(
                    db, source.id, reviewedLineup?.takeIf { it == pendingLineupReview(source.id) },
                ),
                onHeld = { heldReadCount = it },
                protectedIds = protectedIds,
                source = source,
                secrets = secrets,
                ua = ua,
                stagingId = stagingId,
                configuredMax = configuredMax,
                resolvedPrevSourceCount = resolvedPrevSourceCount,
                allowedGroupKeys = allowedGroupKeys,
                primaryMapper = primaryMapper,
                originalMapper = originalMapper,
                prefetchedDispatcharrPlaylist = prefetchedDispatcharrPlaylist,
                db = db,
                msg = { key, fallback -> msg(key, fallback) },
                pluralMsg = { key, count, fallback -> pluralMsg(key, count, fallback) },
                filterDsl = compiledFilterDsl,
                rawFilterDsl = rawFilterDsl,
                marketPrefsFingerprint = marketPrefsFingerprint(marketPrefs),
                syncLocalDate = SourcePlaylistIngest.localCalendarDateString(nowSec),
                pruneCandidates = pruneCandidates,
                udpxyBaseUrl = udpxyBaseUrl,
                onCatalogCommit = {
                    catalogChangesPending = true
                    onBeforeCatalogReplace()
                },
            )
            val outcome = when (sType) {
                SourceType.XTREAM -> playlistIngest.syncXtream(ingestCtx)
                SourceType.STALKER -> playlistIngest.syncStalker(ingestCtx)
                SourceType.M3U_PLAYLIST -> playlistIngest.syncM3u(ingestCtx)
                SourceType.DISPATCHARR -> playlistIngest.syncDispatcharr(ingestCtx)
                SourceType.HDHOMERUN -> playlistIngest.syncHdHomeRun(ingestCtx)
                SourceType.JELLYFIN_LIVE -> playlistIngest.syncJellyfinLive(
                    ingestCtx, fetchJellyfinChannels(replacingLineup = resolvedPrevSourceCount > 0),
                )
            }
            // Preferences and alarm services are external to Room. Never publish an uncommitted remap.
            if (userPrefs.contains(reviewKey)) userPrefs.edit(commit = true) { remove(reviewKey) }
            val effects = ingestCtx.remapped
            if (effects.mapping.isNotEmpty()) {
                ChannelIdRemapper.remapPreferences(userPrefs, profileIds, effects.mapping, Clock.System.now().toEpochMilliseconds())
                if (effects.reminderChanges.isNotEmpty()) replaceReminderAlarms(effects.reminderChanges)
            }
            var fallbackNotice = ingestCtx.fallbackNotice
            if (ingestCtx.unresolvedIds.isNotEmpty()) {
                pruneCandidates?.removeAll(ingestCtx.unresolvedIds)
                userPrefs.edit(commit = true) { putStringSet(protectionKey, protectedIds + ingestCtx.unresolvedIds) }
                val warning = msg(SyncStringKey.ERR_AMBIGUOUS_SAVED_CHANNELS,
                    "Some saved channels could not be matched. Review your favorites and channel links.")
                fallbackNotice = listOf(fallbackNotice, warning).filter(String::isNotBlank).joinToString(" ")
            }
            val visibleCount = outcome.visibleCount
            val freshCatalog = outcome.freshCatalog
            // A 304 only confirms the stored representation. We cannot reconstruct
            // which Smart-rejected identities were present in the original response.
            if (!freshCatalog && source.classificationMode != ClassificationMode.CURATED_PASSTHROUGH.name) {
                pruneCandidates?.clear()
            }
            val savedReplayCount = db.sportsReplayDao().countReplaysForSource(source.id)
            if (freshCatalog && visibleCount == 0 && savedReplayCount == 0 && fallbackNotice.isEmpty()) {
                fallbackNotice = msg(SyncStringKey.ERR_NO_LIVE_CHANNELS, "No live channels in this source.")
            }
            val combinedPlaylistWarn = listOf(fallbackNotice, outcome.replayWarning).filter(String::isNotBlank).joinToString(" ")
            val playlistSyncSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
            effectiveGuideHealthStore.recordPlaylistSync(
                sourceId = source.id,
                sourceName = source.name,
                syncEpochSec = playlistSyncSec,
                errorMessage = "",
            )
            val updatedSrc = source.copy(
                maxConnections = outcome.effectiveMaxConn,
                providerConnectionLimit = source.providerConnectionLimit.takeUnless { sType == SourceType.DISPATCHARR },
                accountExpiryEpochSec = outcome.accountExpiry,
                playlistEtag = outcome.newPlaylistEtag,
                playlistLastModified = outcome.newPlaylistLastMod,
                serverTimezone = outcome.newServerTz,
            )
            if (freshCatalog || (sType == SourceType.DISPATCHARR && updatedSrc.playlistEtag != source.playlistEtag)) {
                withContext(NonCancellable) {
                    runCatching {
                        db.playlistSourceDao().updateSyncMeta(
                            id = updatedSrc.id,
                            epochSec = updatedSrc.lastSyncEpochSec,
                            channelCount = visibleCount,
                            epgCount = updatedSrc.lastSyncEpgCount,
                            error = combinedPlaylistWarn,
                            maxConnections = updatedSrc.maxConnections,
                            expiryEpochSec = updatedSrc.accountExpiryEpochSec,
                            playlistEtag = updatedSrc.playlistEtag,
                            playlistLastModified = updatedSrc.playlistLastModified,
                            epgEtag = updatedSrc.epgEtag,
                            epgLastModified = updatedSrc.epgLastModified,
                            serverTimezone = updatedSrc.serverTimezone,
                        )
                    }
                }
            }
            PlaylistSyncInternalResult(
                updatedSource = updatedSrc,
                channelCount = visibleCount,
                discoveredEpgUrls = outcome.discoveredEpgUrls,
                replayWarning = combinedPlaylistWarn,
                inlineGuideOutcome = outcome.inlineGuideOutcome,
                preferredXtreamDnsIndex = outcome.preferredXtreamDnsIndex,
            )
        }.getOrElse { exc ->
            withContext(NonCancellable) {
                runCatching { db.channelDao().deleteStagingBySource(stagingId) }
                runCatching { db.channelDao().deleteBySource(stagingId) }
                runCatching { db.epgProgramDao().deleteStagingBySource(stagingId) }
                runCatching { db.epgProgramDao().deleteBySource(stagingId) }
            }
            if (exc is CancellationException) throw exc
            SyncRequests.checkActive()
            // Saved only now, so that a backup address tried in the same refresh cannot confirm the short list.
            if (heldReadCount > 0) effectiveGuideHealthStore.recordHeldReadCount(source.id, heldReadCount)
            val safeErr = providerError(exc, secrets)
            if (exc is LineupReviewRequired) {
                userPrefs.edit(commit = true) { putString(reviewKey, exc.token + "\n" + safeErr) }
            } else if (userPrefs.contains(reviewKey)) {
                userPrefs.edit(commit = true) { remove(reviewKey) }
            }
            PlaylistSyncInternalResult(updatedSource = source, playlistError = safeErr)
        }
    }

    // A 304 describes the provider's complete document. The locally cached subset also depends
    // on import filters and the rolling time window, even when the provider's ETag is unchanged.
    private fun guideAliases(channels: List<ChannelGuideAliasRow>): Map<String, String> =
        EpgSyncCoordinator.guideAliases(channels)

    private fun guideFallbackTargets(channels: List<ChannelGuideAliasRow>): List<XmltvFallbackTarget> =
        EpgSyncCoordinator.guideFallbackTargets(channels)

    private fun readExtraEpgScope(id: String): String {
        val prefs = extraEpgScopePrefs ?: return extraEpgScopesFallback[id].orEmpty()
        return runCatching { prefs.getString(id, "").orEmpty() }.getOrDefault("")
    }

    private fun saveExtraEpgScope(id: String, scope: String) {
        extraEpgScopesFallback[id] = scope
        val prefs = extraEpgScopePrefs ?: return
        runCatching { prefs.edit { putString(id, scope) } }
    }

    private suspend fun syncEpgForSourceLocked(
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
        sharedScope: String,
    ): EpgSyncOutcome = if (source.sourceType == SourceType.JELLYFIN_LIVE.name && epgUrls.isEmpty()) {
        syncJellyfinGuideLocked(source, futureHours, activeTvgIdsLower)
    } else EpgSyncCoordinator.syncEpgForSourceLocked(
        db = db,
        secretProvider = secretProvider,
        httpClient = httpClient,
        source = source,
        secrets = secrets,
        epgUrls = epgUrls,
        ua = ua,
        activeTvgIdsLower = activeTvgIdsLower,
        displayNameToTvgIdLower = displayNameToTvgIdLower,
        fallbackTargets = fallbackTargets,
        sourceLocalIds = sourceLocalIds,
        sharedScope = sharedScope,
        maxCatchupDays = maxCatchupDays,
        futureHours = futureHours,
        preferredXtreamDnsIndex = preferredXtreamDnsIndex,
        catchupDaysById = catchupDaysById,
        lowMemoryDevice = lowMemoryDevice,
        retryOnTransientAbort = { maxRetries, block -> retryOnTransientStreamAbort(maxRetries, block) },
        providerError = ::providerError,
        emptyXmltvPreservedMessage = {
            msg(SyncStringKey.ERR_EMPTY_XMLTV_PRESERVED, "Empty XMLTV response preserved existing guide")
        },
        readFeedValidators = { readExtraEpgScope(source.id) },
        saveFeedValidators = { saveExtraEpgScope(source.id, it) },
        guideHealthStore = effectiveGuideHealthStore,
        mappingSignature = GuideCoverageGuard.computeMappingSignature(source.includedGroupsJson, activeTvgIdsLower),
        nowMs = clockNowMs,
        guideShrankMessage = {
            msg(
                SyncStringKey.ERR_GUIDE_SHRANK,
                "The guide feed shrank unexpectedly. Existing listings retained. Refresh again after confirming or accept the reduced guide.",
            )
        },
    )

    private fun requireJellyfinConfig(): JellyfinConfig =
        secretProvider.getJellyfinConfig()?.takeIf { it.isConfigured } ?: throw IOException(jellyfinSignInMessage())

    private fun jellyfinSignInMessage(): String =
        msg(SyncStringKey.ERR_JELLYFIN_SIGN_IN, "Sign in to Jellyfin with a user who can watch live TV.")

    private suspend fun fetchJellyfinChannels(replacingLineup: Boolean = false): List<MappedChannelCandidate> =
        jellyfinClient.fetchLiveChannelsAsync(requireJellyfinConfig(), replacingLineup = replacingLineup)

    private suspend fun syncJellyfinGuideLocked(
        source: PlaylistSourceEntity,
        futureHours: Int,
        activeTvgIdsLower: Set<String> = emptySet(),
    ): EpgSyncOutcome {
        val nowSec = clockNowMs() / 1000L
        return EpgSyncCoordinator.syncInlineGuideLocked(
            db = db,
            source = source,
            read = { stagingId, onBatch ->
                jellyfinClient.fetchLiveProgramsAsync(
                    config = requireJellyfinConfig(),
                    channelIds = db.channelDao().getBySource(source.id)
                        .map { it.streamRef.removePrefix(StreamUrlResolver.JELLYFIN_LIVE_SCHEME) },
                    fromEpochSec = nowSec,
                    untilEpochSec = nowSec + futureHours * 3_600L,
                    sourceId = stagingId,
                    onBatch = onBatch,
                )
            },
            unavailableMessage = { msg(SyncStringKey.ERR_JELLYFIN_GUIDE_UNAVAILABLE, "Could not read the guide from Jellyfin.") },
            guideHealthStore = effectiveGuideHealthStore,
            activeTvgIdsLower = activeTvgIdsLower,
            mappingSignature = GuideCoverageGuard.computeMappingSignature(source.includedGroupsJson, activeTvgIdsLower),
            futureHours = futureHours,
            nowMs = clockNowMs,
            guideShrankMessage = {
                msg(
                    SyncStringKey.ERR_GUIDE_SHRANK,
                    "The guide feed shrank unexpectedly. Existing listings retained. Refresh again after confirming or accept the reduced guide.",
                )
            },
        )
    }

    suspend fun syncExtraEpgSources(
        sources: List<ExtraEpgInput>,
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        runWalMaintenance: Boolean = true,
    ): List<ExtraEpgResult> = globalSyncMutex.withLock {
        if (sources.isEmpty()) return@withLock emptyList()
        withContext(platformIoDispatcher) {
            SyncRequests.run {
                // Hydrate active secrets for cold background WorkManager runs (P1-45).
                runCatching { refreshActiveConfiguredSecrets() }
                val guideCtx = loadActiveGuideContext()
                val aliasRows = guideCtx.aliasRows
                val activeTvgIdsLower = guideCtx.activeTvgIdsLower
                val maxCatchupDays = guideCtx.maxCatchupDays
                val futureHours = guideCtx.futureHours
                val catchupDaysById = guideCtx.catchupDaysById
                val displayNameToTvgIdLower = guideAliases(aliasRows)
                val fallbackTargets = guideFallbackTargets(aliasRows)
                val ua = StreamUrlResolver.sanitizeHeaderValue(globalDefaultUserAgent)
                    .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
                val nowEpochMs = clockNowMs()
                val nowSec = nowEpochMs / 1000L
                val winStart = nowSec - (maxCatchupDays.coerceAtLeast(1) * 86_400L) - 14L * 3600L
                val winEnd = nowSec + futureHours * 3600L + 14L * 3600L
                val covWinStart = nowSec - 3600L
                val covWinEnd = nowSec + futureHours.coerceAtLeast(1) * 3600L
                val extraMappingSignature = GuideCoverageGuard.computeMappingSignature(null, activeTvgIdsLower)
                val hasActiveTargets = activeTvgIdsLower.isNotEmpty() ||
                    displayNameToTvgIdLower.isNotEmpty() ||
                    fallbackTargets.isNotEmpty()
                // R4: Hoist the 150k-ID/alias sort+SHA-256 scope hash once outside the per-extra-EPG loop.
                val catalogScopeHash = if (hasActiveTargets) {
                    EpgSyncCoordinator.computeEpgCatalogScopeHash(
                        day = nowSec / 86_400L,
                        catchupDays = maxCatchupDays,
                        ids = activeTvgIdsLower,
                        displayNameToTvgLower = displayNameToTvgIdLower,
                        fallbackTargets = fallbackTargets,
                        catchupDaysById = catchupDaysById,
                    )
                } else {
                    ""
                }

                val results = ArrayList<ExtraEpgResult>(sources.size)
                var anyPublished = false

                for (src in sources) {
                    // X2-01: Skip extra guides deleted or disabled while playlists were refreshing.
                    val storedExtra = db.extraEpgSourceDao().getById(src.id)
                    if (storedExtra == null || !storedExtra.enabled) continue
                    val existingCount = db.epgProgramDao().countForSource(src.id)
                    val url = src.epgUrl.trim()
                    // Explicit user-configured extra EPG: pin private LAN hosts strictly to lanOnly + rootOriginHost,
                    // and keep public hosts strictly allowPrivateLan = false (P0-08).
                    val zonePolicy = EpgSyncCoordinator.originZonePolicyForEpgUrl(
                        candidateUrl = url,
                        allowLanForExplicitSource = true,
                    )
                    if (zonePolicy == null) {
                        results.add(
                            ExtraEpgResult(
                                id = src.id,
                                etag = src.etag,
                                programCount = existingCount,
                                error = msg(SyncStringKey.ERR_EPG_URL_SAFE, "EPG URL must be a safe http:// or https:// address"),
                            )
                        )
                        continue
                    }
                    if (!hasActiveTargets) {
                        results.add(
                            ExtraEpgResult(
                                id = src.id,
                                etag = src.etag,
                                programCount = existingCount,
                                error = null,
                            )
                        )
                        continue
                    }

                    // D-M1: Only reuse ETag validator when the rolling day window, active IDs, and aliases match.
                    val scope = EpgSyncCoordinator.computeEpgScopeForCatalogHash(
                        url = url,
                        catalogScopeHash = catalogScopeHash,
                    ) + ":retention=$futureHours"
                    val feedKey = GuideFeedKeys.forSource(src.id, listOf(url)).getValue(url)
                    val saved = readExtraEpgScope(src.id).split('\n')
                    val reuseValidators = existingCount > 0 && saved[0] == scope
                    val stagingId = "${src.id}__staging"
                    val outcome = try {
                        retryOnTransientStreamAbort(maxRetries = 2) {
                            val condRes = httpClient.openStreamConditionalBufferedAsync(
                                url = url,
                                userAgent = ua,
                                headers = emptyMap(),
                                etag = if (reuseValidators) src.etag.orEmpty() else "",
                                lastModified = if (reuseValidators) saved.getOrNull(1).orEmpty() else "",
                                longGuideImport = true,
                                allowPrivateLan = zonePolicy.allowPrivateLan,
                                zonePolicy = zonePolicy,
                            )
                            when (condRes) {
                                ConditionalBufferedResult.NotModified -> {
                                    ExtraEpgResult(
                                        id = src.id,
                                        etag = src.etag,
                                        programCount = existingCount,
                                        error = null,
                                    )
                                }
                                is ConditionalBufferedResult.Modified -> {
                                    val same = UnchangedRows()
                                    val unchanged = mapOf(feedKey to same)
                                    val covAcc = IncomingCoverageAccumulator(covWinStart, covWinEnd)
                                    val lanPin = if (zonePolicy.allowPrivateLan) {
                                        url.toParsedHttpUrlOrNull()?.let { LanArtworkOriginPolicy.pinOf(it.host, it.port) }
                                    } else null
                                    val stats = condRes.response.use { resp ->
                                        db.epgProgramDao().deleteStagingBySource(stagingId)
                                        XmltvStreamParser.parseAndStreamBatchesAsync(
                                            source = resp.source,
                                            sourceId = stagingId,
                                            activeTvgIdsLower = activeTvgIdsLower,
                                            windowStartEpochSec = winStart,
                                            windowEndEpochSec = winEnd,
                                            epgOffsetMinutes = 0,
                                            displayNameToTvgIdLower = displayNameToTvgIdLower,
                                            batchSize = 500,
                                            fallbackCharsetName = resp.charsetName,
                                            fallbackTargets = fallbackTargets,
                                            deferCatchupPublication = true,
                                            lanOrigin = lanPin,
                                            catchupDaysById = catchupDaysById,
                                            nowEpochSec = nowSec,
                                            lowMemory = lowMemoryDevice,
                                        ) { batch ->
                                            covAcc.addBatch(batch)
                                            db.stageAgainstLive(src.id, stagingId, batch, same, feedKey, liveEmpty = existingCount == 0)
                                        }
                                    }
                                    val extraHealthKey = GuideHealthStore.extraEpgKey(src.id) ?: src.id
                                    val incomingMetrics = covAcc.snapshot()
                                    val incomingValidator = "${condRes.etag.trim()}|${condRes.lastModified.trim()}"
                                    val coverageDecision = if (existingCount > 0) {
                                        GuideCoverageGuard.evaluateFeedBeforeCommit(
                                            db = db,
                                            guideHealthStore = effectiveGuideHealthStore,
                                            healthKey = extraHealthKey,
                                            liveSourceId = src.id,
                                            feedKey = feedKey,
                                            singleFeedSource = true,
                                            activeTvgIdsLower = activeTvgIdsLower,
                                            mappingSignature = extraMappingSignature,
                                            covWinStartSec = covWinStart,
                                            covWinEndSec = covWinEnd,
                                            windowHours = futureHours,
                                            incoming = incomingMetrics,
                                            incomingValidator = incomingValidator,
                                            nowMs = nowEpochMs,
                                        )
                                    } else {
                                        GuideCoverageGuard.Decision.Accept
                                    }
                                    if (coverageDecision is GuideCoverageGuard.Decision.Hold) {
                                        db.epgProgramDao().deleteStagingBySource(stagingId)
                                        effectiveGuideHealthStore.recordFeedHeld(
                                            sourceId = extraHealthKey,
                                            sourceName = src.name,
                                            feedKey = feedKey.toString(),
                                            prevAcceptedStations = coverageDecision.prevStations,
                                            prevAcceptedStationHours = coverageDecision.prevStationHours,
                                            prevAcceptedProgramCount = coverageDecision.prevProgramCount,
                                            prevMappingSignature = extraMappingSignature,
                                            prevWindowHours = futureHours,
                                            candidateStations = incomingMetrics.distinctStations,
                                            candidateStationHours = incomingMetrics.stationHours,
                                            candidateProgramCount = incomingMetrics.programCount,
                                            candidateFingerprint = incomingMetrics.fingerprint,
                                            candidateValidator = incomingValidator,
                                            candidateBodyDigest = incomingMetrics.bodyDigest,
                                            feedUrl = url,
                                            reason = coverageDecision.reason,
                                            candidateStationDigest = incomingMetrics.stationDigest,
                                            candidateStationIds = incomingMetrics.stationIds,
                                            candidateStationSketch = incomingMetrics.stationSketch,
                                            nowMs = nowEpochMs,
                                        )
                                        ExtraEpgResult(
                                            id = src.id,
                                            etag = src.etag,
                                            programCount = existingCount,
                                            error = msg(
                                                SyncStringKey.ERR_GUIDE_SHRANK,
                                                "The guide feed shrank unexpectedly. Existing listings retained. Refresh again after confirming or accept the reduced guide.",
                                            ),
                                        )
                                    } else if (stats.programsKept > 0) {
                                        val extraNarrowIds = EpgSyncCoordinator.collectNarrowChangedTvgIds(
                                            db = db,
                                            stagingSourceId = stagingId,
                                            existingCount = existingCount,
                                            unchangedCount = unchanged.values.sumOf { it.count },
                                        )
                                        val extraCommitted = db.commitStagedGuide(stagingId, src.id, unchanged, winStart) {
                                            if (existingCount > 0) {
                                                db.epgProgramDao().commitStagingProgramsPreservingUnrefreshed(
                                                    stagingSourceId = stagingId,
                                                    liveSourceId = src.id,
                                                    winStart = winStart,
                                                    winEnd = winEnd,
                                                    configuredKeys = listOf(feedKey),
                                                    partialRefresh = false,
                                                    refreshedBodyKeys = listOf(feedKey),
                                                    unchanged = unchanged,
                                                )
                                            } else {
                                                db.epgProgramDao().commitStagingPrograms(stagingId, src.id)
                                            }
                                        }
                                        if (extraCommitted) EpgSyncCoordinator.emitGuideTvgIdsChanged(extraNarrowIds)
                                        anyPublished = extraCommitted || anyPublished
                                        effectiveGuideHealthStore.recordFeedBaselineAccepted(
                                            sourceId = extraHealthKey,
                                            sourceName = src.name,
                                            feedKey = feedKey.toString(),
                                            distinctStations = incomingMetrics.distinctStations,
                                            stationHours = incomingMetrics.stationHours,
                                            programCount = incomingMetrics.programCount,
                                            fingerprint = incomingMetrics.fingerprint,
                                            mappingSignature = extraMappingSignature,
                                            windowHours = futureHours,
                                            nowMs = nowEpochMs,
                                        )
                                        val extraDepthRows = db.epgProgramDao().listLiveDepthRowsForSource(
                                            sourceId = src.id,
                                            windowStartSec = nowSec,
                                            windowEndSec = nowSec + 7L * 86_400L,
                                        )
                                        effectiveGuideHealthStore.recordGuideDepthMetrics(
                                            sourceId = extraHealthKey,
                                            sourceName = src.name,
                                            metrics = EpgSyncCoordinator.computeGuideDepthMetrics(extraDepthRows, nowSec),
                                            nowMs = nowEpochMs,
                                        )
                                        StreamUrlResolver.publishProgrammeIds(src.id, mapOf(feedKey to stats.catchupIdsByProgramKey))
                                        saveExtraEpgScope(src.id, "$scope\n${condRes.lastModified}")
                                        db.epgProgramDao().maxEndEpochSecForSource(src.id)?.let {
                                            effectiveGuideHealthStore.recordExtraGuideEnd(src.id, it)
                                        }
                                        ExtraEpgResult(
                                            id = src.id,
                                            etag = condRes.etag.ifBlank { null },
                                            programCount = db.epgProgramDao().countForSource(src.id),
                                            error = null,
                                        )
                                    } else {
                                        db.epgProgramDao().deleteStagingBySource(stagingId)
                                        ExtraEpgResult(
                                            id = src.id,
                                            etag = src.etag,
                                            programCount = existingCount,
                                            error = if (stats.programsSkipped == 0 && existingCount > 0) {
                                                msg(SyncStringKey.ERR_EMPTY_XMLTV_PRESERVED, "Empty XMLTV response preserved existing guide")
                                            } else {
                                                null
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    } catch (exc: Exception) {
                        runCatching {
                            withContext(NonCancellable) {
                                db.epgProgramDao().deleteStagingBySource(stagingId)
                                db.epgProgramDao().deleteBySource(stagingId)
                            }
                        }
                        if (exc is CancellationException) throw exc
                        SyncRequests.checkActive()
                        val safeErr = providerError(exc, SourceSecrets(epgUrl = url))
                        ExtraEpgResult(
                            id = src.id,
                            etag = src.etag,
                            programCount = existingCount,
                            error = safeErr,
                        )
                    }
                    results.add(outcome)
                }

                if (runWalMaintenance && anyPublished) DialbirdDatabase.runWalMaintenance(db, truncate = true)
                results
            }
        }
    }

    private suspend fun pruneExpiredEpgInBatches(cutoffSec: Long, batchSize: Int = 2000) {
        repeat(200) {
            val deleted = db.epgProgramDao().pruneExpiredChunk(cutoffSec, batchSize)
            if (deleted < batchSize) return
            kotlinx.coroutines.yield()
        }
    }

    /** A7: Shrink past guide rows per effective guide ID without hitting SQLite's 999 variable limit. */
    private suspend fun pruneExpiredEpgByChannel(nowSec: Long, catchupDaysById: Map<String, Int>) {
        pruneExpiredEpgInBatches(nowSec - 30L * 86_400L - 14L * 3600L)
        val defaultCutoff = nowSec - 86_400L - 14L * 3600L
        val oldIds = db.epgProgramDao().getDistinctTvgIdsOlderThan(defaultCutoff)
        if (oldIds.isEmpty()) return
        val groupedByDays = HashMap<Int, MutableList<String>>()
        for (id in oldIds) {
            val days = (catchupDaysById[id] ?: 1).coerceIn(1, 30)
            if (days < 30) groupedByDays.getOrPut(days) { ArrayList() }.add(id)
        }
        for ((days, ids) in groupedByDays) {
            val cutoff = nowSec - (days * 86_400L) - 14L * 3600L
            for (batch in ids.chunked(450)) {
                db.epgProgramDao().deleteExpiredForTvgIds(cutoff, batch)
                kotlinx.coroutines.yield()
            }
        }
    }

    /** A9: Compare shared guide IDs across enabled sources and record advisory offset suggestions. */
    private suspend fun refreshSuggestedOffsetsLocked(nowSec: Long) {
        val enabled = db.playlistSourceDao().getEnabled()
        if (enabled.size < 3) {
            for (src in enabled) effectiveGuideHealthStore.recordSuggestedOffset(src.id, 0)
            return
        }
        val samples = db.epgProgramDao().getSampledProgramStartsForSources(
            sourceIds = enabled.map { it.id },
            fromSec = nowSec - 6L * 3600L,
            toSec = nowSec + 30L * 3600L,
            limit = 12_000,
        )
        val offsetSecBySource = enabled.associate { it.id to it.epgOffsetMinutes * 60L }
        val adjustedSamples = samples.map { row ->
            val off = offsetSecBySource[row.sourceId] ?: 0L
            if (off == 0L) row else row.copy(startEpochSec = row.startEpochSec + off)
        }
        val suggested = GuideOffsetSuggester.suggestOffsets(adjustedSamples)
        for (src in enabled) {
            val suggestion = if (src.epgOffsetMinutes == 0) (suggested[src.id] ?: 0) else 0
            effectiveGuideHealthStore.recordSuggestedOffset(src.id, suggestion)
        }
    }

    private data class ActiveGuideContext(
        val aliasRows: List<ChannelGuideAliasRow>,
        val activeTvgIdsLower: Set<String>,
        val maxCatchupDays: Int,
        /** How far ahead guides are kept, before the margin for time offsets. */
        val futureHours: Int,
        /** A7: Effective guide ID -> max catch-up retention days (1..30). */
        val catchupDaysById: Map<String, Int> = emptyMap(),
    ) {
        val sharedScope: String by lazy {
            EpgSyncCoordinator.computeEpgCatalogScopeHash(
                day = 0L, catchupDays = maxCatchupDays, ids = activeTvgIdsLower,
                displayNameToTvgLower = emptyMap(), catchupDaysById = catchupDaysById,
            )
        }
        val aliasesBySource: Map<String, List<ChannelGuideAliasRow>> by lazy {
            aliasRows.groupBy { it.sourceId }
        }
    }

    private suspend fun loadActiveGuideContext(): ActiveGuideContext {
        val aliasRows = db.channelDao().getEnabledGuideAliasRows()
        val prefsByChannel = HashMap<String, String>()
        val customTvgIds = ArrayList<String>()
        for (pref in db.channelPrefDao().getAll()) {
            val custom = pref.customEpgTvgId.trim().lowercase()
            if (custom.isNotEmpty()) {
                prefsByChannel[pref.channelId] = custom
                customTvgIds.add(custom)
            }
        }
        val activeTvgIdsLower = (aliasRows.asSequence()
            .map { it.tvgIdLower }
            .filter { it.isNotEmpty() } + customTvgIds.asSequence())
            .toSet()
        val catchupDaysById = HashMap<String, Int>()
        for (row in aliasRows) {
            val days = row.catchupDays.coerceIn(0, 30)
            if (days <= 0) continue
            val effId = prefsByChannel[row.channelId] ?: row.tvgIdLower
            if (effId.isEmpty()) continue
            val cur = catchupDaysById[effId] ?: 0
            if (days > cur) catchupDaysById[effId] = days
        }
        val maxCatchupDays = aliasRows.maxOfOrNull { it.catchupDays }?.coerceIn(0, 30) ?: 0
        val futureHours = if (!lowMemoryDevice && activeTvgIdsLower.size <= MAX_WEEK_GUIDE_IDS) 168 else 48
        return ActiveGuideContext(aliasRows, activeTvgIdsLower, maxCatchupDays, futureHours, catchupDaysById)
    }

    internal fun appendRedactedDetail(base: String, error: Throwable, secrets: SourceSecrets): String {
        val rawDetail = generateSequence(error) { it.cause }
            .mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
            .firstOrNull()
            .orEmpty()
        if (rawDetail.isEmpty()) return base
        var scrubbed = StreamUrlResolver.redactSecretsForLog(rawDetail, secrets)
        for (rawUrl in listOf(
            secrets.playlistUrl,
            secrets.epgUrl,
            secrets.xtreamBaseUrl,
            secrets.xtreamBackupBaseUrl,
            secrets.portalUrl,
            secrets.dispatcharrUrl,
        ) + secrets.xtreamFallbackBaseUrls) {
            val trimmed = rawUrl.trim()
            if (trimmed.isNotEmpty()) {
                scrubbed = scrubbed.replace(trimmed, CredentialRedactor.redactUrlForLog(trimmed))
            }
        }
        // Strips user:pass@ userinfo and path/query/fragment secrets uniformly (P1-06, P3-4).
        scrubbed = CredentialRedactor.redactUrlsInText(scrubbed)
        val clean = scrubbed
            .replace(WHITESPACE_RE, " ")
            .trim()
            .trimEnd('.')
            .take(120)
        if (clean.isEmpty() || base.contains(clean, ignoreCase = true)) return base
        return "${base.trimEnd('.')} ($clean)."
    }

    private fun providerError(error: Throwable, secrets: SourceSecrets): String = when (error) {
        is LineupReviewRequired -> with(error.impact) {
            msg(SyncStringKey.ERR_LINEUP_IMPACT,
                "Kept your lineup. Missing favorites $favorites, recordings $recordings, sports channels $sports, " +
                    "followed teams $teams, guide IDs $guide. Sync this source again to accept.",
                favorites, recordings, sports, teams, guide)
        }
        is EpgSyncCoordinator.GuideFeedHeldErrorException -> error.message.orEmpty().ifBlank {
            msg(
                SyncStringKey.ERR_GUIDE_SHRANK,
                "The guide feed shrank unexpectedly. Existing listings retained. Refresh again after confirming or accept the reduced guide.",
            )
        }
        is DispatcharrHttpException -> when {
            error.code == 401 || error.code == 403 ->
                msg(SyncStringKey.ERR_DISPATCHARR_AUTH, "Dispatcharr refused access. Check the XC username and password or Network Access settings.")
            // Same rule as DispatcharrClient.probe: the profile is ignored in XC mode (get.php/xmltv.php), so a
            // 404 there means a wrong address / unavailable XC output, not a missing profile.
            error.code == 404 && secrets.dispatcharrProfile.isNotBlank() &&
                DispatcharrConfig.fromSecrets(secrets)?.usesXcAuth != true ->
                msg(SyncStringKey.ERR_DISPATCHARR_PROFILE, "The Dispatcharr channel profile was not found. Check its name.")
            error.code == 404 && secrets.dispatcharrUrl.isNotBlank() ->
                msg(SyncStringKey.ERR_NOT_DISPATCHARR, "This address does not look like a Dispatcharr server.")
            else -> StreamUrlResolver.redactSecretsForLog(error.message ?: "HTTP ${error.code}", secrets).take(180)
        }
        is JellyfinClient.Companion.JellyfinHttpException -> when (error.statusCode) {
            401, 403 -> jellyfinSignInMessage()
            else -> error.message ?: "HTTP ${error.statusCode}"
        }
        else -> when (platformClassifySyncNetworkError(error)) {
            SyncStringKey.ERR_PROVIDER_TIMEOUT ->
                appendRedactedDetail(
                    msg(SyncStringKey.ERR_PROVIDER_TIMEOUT, "The provider took too long to respond. Try syncing again."),
                    error,
                    secrets,
                )
            SyncStringKey.ERR_PROVIDER_CONNECT ->
                appendRedactedDetail(
                    msg(SyncStringKey.ERR_PROVIDER_CONNECT, "Could not connect to the provider. Check the server address and try again."),
                    error,
                    secrets,
                )
            SyncStringKey.ERR_PROVIDER_HOST ->
                appendRedactedDetail(
                    msg(SyncStringKey.ERR_PROVIDER_HOST, "The provider address could not be found. Check the server address."),
                    error,
                    secrets,
                )
            SyncStringKey.ERR_PROVIDER_SSL ->
                appendRedactedDetail(
                    msg(SyncStringKey.ERR_PROVIDER_SSL, "Could not establish a secure connection to the provider."),
                    error,
                    secrets,
                )
            else -> StreamUrlResolver.redactSecretsForLog(
                error.message ?: msg(SyncStringKey.ERR_GENERIC_FAILED, "Source sync failed."),
                secrets,
            ).take(180)
        }
    }

    companion object {
        const val PREF_SOURCE_FILTER_DSL_JSON = "source_filter_dsl_json"
        const val PREF_UDPXY_BASE_URL = "network_udpxy_base_url"
        const val PREF_CHANNEL_KEY_VERSION = "channel_key_formula_version"
        const val CHANNEL_KEY_FORMULA_VERSION = "3.8.1-a8"
        /** A guide wanted for at most this many ids is kept for a week, so its size stays bounded. */
        internal const val MAX_WEEK_GUIDE_IDS = 750
        private const val DEPTH_REFRESH_INTERVAL_MS = 15L * 60_000L
        private val WHITESPACE_RE = Regex("""\s+""")
        private val extraEpgScopesFallback = SynchronizedHashMap<String, String>()
        val globalSyncMutex = Mutex()
        // All publications, including WorkManager, run under globalSyncMutex in the app process.
        private val guidePublications = MutableStateFlow(0L)
        val epgRevision = guidePublications.asStateFlow()

        /** Hot stream of changed `tvgIdLower` sets emitted on guide commits (empty set = full refresh, Sec 8). */
        val guideTvgIdsInvalidations = EpgSyncCoordinator.guideTvgIdsInvalidations

        /** Registers the narrow guide-invalidation callback invoked after guide commits (Sec 8). */
        fun setGuideTvgIdsChangedListener(listener: ((Set<String>) -> Unit)?) {
            EpgSyncCoordinator.setGuideTvgIdsChangedListener(listener)
        }

        /** Call under globalSyncMutex after changing guide availability outside a normal publication. */
        fun invalidateGuideProjection() {
            guidePublications.update { it + 1 }
        }
        private val catalogPublications = MutableStateFlow(0L)
        val catalogRevision = catalogPublications.asStateFlow()

        // Survives a sync that fails after its rows commit, so the next reconciliation still publishes them.
        // Written only under globalSyncMutex.
        @Volatile
        private var catalogChangesPending = false

        @Volatile
        var hasRunningRecordingsHook: () -> Boolean = { false }

        fun bumpCatalogRevision() {
            catalogPublications.update { it + 1 }
        }

        /** Pure schedule-depth, single-block, and inferred-end metrics calculator (Live Dispatcharr). */
        fun computeGuideDepthMetrics(
            rows: List<EpgProgramDepthRow>,
            nowEpochSec: Long,
        ): GuideDepthMetrics = EpgSyncCoordinator.computeGuideDepthMetrics(rows, nowEpochSec)
    }
}
