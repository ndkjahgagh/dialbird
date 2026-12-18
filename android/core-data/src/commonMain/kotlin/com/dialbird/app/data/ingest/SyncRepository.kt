package com.dialbird.app.data.ingest

import com.dialbird.app.data.SynchronizedHashMap
import com.dialbird.app.data.config.CredentialRedactor
import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelGuideAliasRow
import com.dialbird.app.data.db.ChannelStagingEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.db.runWithDeferredFtsRebuild
import com.dialbird.app.data.db.toStaging
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.platformIoDispatcher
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
import kotlinx.datetime.Clock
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
    PLURAL_READ_ENTRIES_NONE_SHOWN,
    ERR_REPLAY_INCOMPLETE,
    ERR_PORTAL_REPLAYS_UNAVAILABLE,
    ERR_PLAYLIST_URL_BLANK,
    ERR_PLAYLIST_CATALOG_LIMIT,
    ERR_SELECT_DOC_AGAIN,
    PLURAL_INSECURE_LIVE_ENTRIES,
    ERR_NO_LIVE_CHANNELS,
    ERR_EMPTY_XMLTV_RESPONSE,
    ERR_EMPTY_XMLTV_PRESERVED,
    ERR_EPG_URL_SAFE,
    ERR_DISPATCHARR_AUTH,
    ERR_DISPATCHARR_PROFILE,
    ERR_NOT_DISPATCHARR,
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
    val anyCatalogChanged: Boolean get() = refreshedSourceIds.isNotEmpty()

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
) {
    private val effectiveGuideHealthStore: GuideHealthStore = guideHealthStore ?: GuideHealthStore()

    /**
     * A playlist location that must be read as a local document (`content://`, `file:` URI or absolute path)
     * instead of over HTTP. Unhandled local references fail with a localized error rather than reaching OkHttp.
     */
    private fun isLocalPlaylistDocument(url: String): Boolean =
        localDocumentOpener?.handles(url) == true || LocalPlaylistReference.isLocal(url)

    private val xtreamClient = XtreamClient(httpClient)
    private val hdHomeRunClient = HdHomeRunClient(httpClient)
    private val dispatcharrClient = DispatcharrClient(httpClient)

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

    suspend fun syncAllEnabledSources(
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        marketPrefs: UserMarketPrefs = UserMarketPrefs(),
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
            val sources = db.playlistSourceDao().getEnabled()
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

            suspend fun reconcilePass1Locked() {
                if (pendingMetaUpdates.isEmpty()) return
                db.runInWriteTransaction {
                    deduplicateLocked()
                    for ((srcId, metaInfo) in pendingMetaUpdates) {
                        val updatedSrc = metaInfo.updatedSource
                        val pass1VisCount = db.channelDao().countVisibleForSource(srcId)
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
            }

            try {
                for (source in sources) {
                    val prevIds = db.channelDao().getChannelIdsForSource(source.id)
                    val prevSourceCount = prevIds.size
                    val res = syncPlaylistLocked(source, globalDefaultUserAgent, marketPrefs, previousSourceCount = prevSourceCount)
                    if (res.playlistError != null) {
                        failCount++
                        errors.add("${source.name}: ${res.playlistError}")
                        db.playlistSourceDao().updateSyncError(source.id, res.playlistError)
                        effectiveGuideHealthStore.recordPlaylistFailure(source.id, source.name, res.playlistError)
                    } else {
                        okCount++
                        val afterIds = db.channelDao().getChannelIdsForSource(source.id)
                        val afterCount = afterIds.size
                        val prevIdSet = prevIds.toHashSet()
                        val retainedCount = afterIds.count { it in prevIdSet }
                        val persistedHealthy = effectiveGuideHealthStore.getLastHealthyChannelCount(source.id)
                        val durableBaseline = maxOf(prevSourceCount, persistedHealthy)
                        val belowDurableBaseline = durableBaseline >= 10 && afterCount < durableBaseline / 2
                        val churnedFromPrev = prevSourceCount >= 10 && retainedCount < prevSourceCount / 2
                        // Block orphan pruning if a previously populated source shrank below 50% of its durable
                        // healthy baseline (protecting across consecutive short/empty syncs) OR churned >50% of
                        // its IDs in this sync (H06, D-H1, P1-SYNC-02).
                        if (belowDurableBaseline || churnedFromPrev) {
                            suppressOrphanPrune = true
                            if (persistedHealthy < durableBaseline) {
                                effectiveGuideHealthStore.recordHealthyChannelCount(source.id, source.name, durableBaseline)
                            }
                        } else if (afterCount > 0) {
                            effectiveGuideHealthStore.recordHealthyChannelCount(source.id, source.name, afterCount)
                        }
                        pendingMetaUpdates[source.id] = res
                        epgTargets.add(Triple(res.updatedSource, secretProvider.getSecrets(source.id), res.discoveredEpgUrls))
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
            val (aliasRows, activeTvgIdsLower, maxCatchupDays) = loadActiveGuideContext()
            val aliasesBySource = aliasRows.groupBy { it.sourceId }

            // Pass 2: Atomic EPG streaming sync with conditional 304 caching (iterate all safe discovered URLs)
            for ((src, secrets, discoveredEpgUrls) in epgTargets) {
                val metaInfo = pendingMetaUpdates[src.id] ?: continue
                val updatedSrc = metaInfo.updatedSource
                val visCount = db.channelDao().countVisibleForSource(src.id)
                val epgUrls = StreamUrlResolver.resolveAllEffectiveEpgUrlsAtDnsIndex(
                    source = updatedSrc,
                    secrets = secrets,
                    discoveredThisSync = discoveredEpgUrls,
                    backupDnsIndex = metaInfo.preferredXtreamDnsIndex,
                )
                val srcRows = aliasesBySource[src.id].orEmpty()
                val epgOutcome = if (epgUrls.isEmpty() && metaInfo.inlineGuideOutcome != null) {
                    metaInfo.inlineGuideOutcome
                } else {
                    syncEpgForSourceLocked(
                        source = updatedSrc,
                        secrets = secrets,
                        epgUrls = epgUrls,
                        ua = updatedSrc.userAgent.ifBlank { globalDefaultUserAgent },
                        activeTvgIdsLower = activeTvgIdsLower,
                        displayNameToTvgIdLower = guideAliases(srcRows),
                        fallbackTargets = guideFallbackTargets(srcRows),
                        maxCatchupDays = maxCatchupDays,
                        preferredXtreamDnsIndex = metaInfo.preferredXtreamDnsIndex,
                    )
                }
                val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
                val epgSucceeded = epgOutcome.errorMessage.isBlank()
                val combinedErr = listOf(metaInfo.replayWarning, epgOutcome.errorMessage)
                    .map { it.trim().trimEnd('.') }
                    .filter(String::isNotEmpty)
                    .joinToString(". ")
                if (combinedErr.isNotBlank()) {
                    errors.add("${src.name}: $combinedErr")
                }
                db.playlistSourceDao().updateSyncMeta(
                    id = updatedSrc.id,
                    epochSec = if (epgSucceeded) nowSec else updatedSrc.lastSyncEpochSec,
                    channelCount = visCount,
                    epgCount = if (epgSucceeded) epgOutcome.keptCount else updatedSrc.lastSyncEpgCount,
                    error = combinedErr,
                    maxConnections = updatedSrc.maxConnections,
                    expiryEpochSec = updatedSrc.accountExpiryEpochSec,
                    playlistEtag = updatedSrc.playlistEtag,
                    playlistLastModified = updatedSrc.playlistLastModified,
                    epgEtag = epgOutcome.etag,
                    epgLastModified = epgOutcome.lastModified,
                    serverTimezone = updatedSrc.serverTimezone,
                )
                effectiveGuideHealthStore.recordGuideResult(
                    sourceId = updatedSrc.id,
                    sourceName = updatedSrc.name,
                    attemptEpochSec = nowSec,
                    succeeded = epgSucceeded,
                    epgConfigured = epgOutcome.epgConfigured,
                    programsParsedRaw = epgOutcome.parsedRawCount,
                    programsUnmatchedChannel = epgOutcome.unmatchedChannelCount,
                    programsKept = if (epgSucceeded) epgOutcome.keptCount else updatedSrc.lastSyncEpgCount,
                    emptyFeedReturned = epgOutcome.emptyFeedReturned,
                    errorMessage = epgOutcome.errorMessage,
                )
            }

            val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
            pruneExpiredEpgInBatches(nowSec - 14L * 86_400L)
            // Only prune orphan favorites/recents/prefs when every enabled source synced cleanly without >50% shrink (D-H1).
            if (failCount == 0 && okCount > 0 && !suppressOrphanPrune) {
                db.favoriteDao().deleteOrphans()
                db.recentChannelDao().deleteOrphans()
                db.channelPrefDao().deleteOrphans()
            }
            if (okCount > 0 || failCount > 0) {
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
            val sources = db.playlistSourceDao().getEnabled()
            if (sources.isEmpty()) {
                return@run SyncSummary(0, 0, 0, 0, emptyList())
            }
            var guideCtx = loadActiveGuideContext()

            var okCount = 0
            var failCount = 0
            val errors = mutableListOf<String>()

            for (enabledSrc in sources) {
                var src = enabledSrc
                var catalogCheckError: String? = null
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
                        src = check.updatedSource
                        guideCtx = loadActiveGuideContext()
                    }
                }
                val epgOutcome = refreshEpgOnlyForSourceLocked(src, globalDefaultUserAgent, guideCtx)
                if (catalogCheckError != null) {
                    val combinedCheckErr = listOf(catalogCheckError, epgOutcome.errorMessage.trim())
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .joinToString(" · ")
                    db.playlistSourceDao().updateSyncError(src.id, combinedCheckErr)
                }
                if (epgOutcome.errorMessage.isBlank() && catalogCheckError == null) {
                    okCount++
                } else {
                    failCount++
                    if (epgOutcome.errorMessage.isNotBlank()) errors.add("${src.name}: ${epgOutcome.errorMessage}")
                }
            }

            val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
            pruneExpiredEpgInBatches(nowSec - 14L * 86_400L)
            if (okCount > 0) {
                DialbirdDatabase.runWalMaintenance(db, truncate = true)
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
        deduplicateLocked()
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
                    pruneExpiredEpgInBatches((Clock.System.now().toEpochMilliseconds() / 1000L) - 14L * 86_400L)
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

    /** EPG-only refresh of one source (caller holds [globalSyncMutex]); persists sync meta and returns the outcome. */
    private suspend fun refreshEpgOnlyForSourceLocked(
        src: PlaylistSourceEntity,
        globalDefaultUserAgent: String,
        guideCtx: ActiveGuideContext,
    ): EpgSyncOutcome {
                val (aliasRows, activeTvgIdsLower, maxCatchupDays) = guideCtx
                val aliasesBySource = mapOf(src.id to aliasRows.filter { it.sourceId == src.id })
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
                        val portal = StalkerPortal(secrets, ua, httpClient).connectAsync()
                        val epgIds = HashMap<String, String>()
                        portal.channelsAsync { candidate, _ ->
                            val rawId = candidate.streamRef.removePrefix("stalker:")
                            if (rawId.isNotEmpty() && candidate.tvgId.isNotBlank()) {
                                epgIds[rawId] = candidate.tvgId
                            }
                        }
                        EpgSyncCoordinator.syncStalkerInlineGuideLocked(
                            db = db,
                            source = src,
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
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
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
                    val srcRows = aliasesBySource[src.id].orEmpty()
                    syncEpgForSourceLocked(
                        source = src,
                        secrets = secrets,
                        epgUrls = epgUrls,
                        ua = ua,
                        activeTvgIdsLower = activeTvgIdsLower,
                        displayNameToTvgIdLower = guideAliases(srcRows),
                        fallbackTargets = guideFallbackTargets(srcRows),
                        maxCatchupDays = maxCatchupDays,
                    )
                }

                val epgSucceeded = epgOutcome.errorMessage.isBlank()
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
                    epochSec = if (epgSucceeded) nowSec else src.lastSyncEpochSec,
                    channelCount = visCount,
                    epgCount = if (epgSucceeded) epgOutcome.keptCount else src.lastSyncEpgCount,
                    error = effectiveError,
                    epgEtag = epgOutcome.etag,
                    epgLastModified = epgOutcome.lastModified,
                )
                effectiveGuideHealthStore.recordGuideResult(
                    sourceId = src.id,
                    sourceName = src.name,
                    attemptEpochSec = nowSec,
                    succeeded = epgSucceeded,
                    epgConfigured = epgOutcome.epgConfigured,
                    programsParsedRaw = epgOutcome.parsedRawCount,
                    programsUnmatchedChannel = epgOutcome.unmatchedChannelCount,
                    programsKept = if (epgSucceeded) epgOutcome.keptCount else src.lastSyncEpgCount,
                    emptyFeedReturned = epgOutcome.emptyFeedReturned,
                    errorMessage = epgOutcome.errorMessage,
                )
                return epgOutcome
    }

    suspend fun syncSingleSource(
        sourceId: String,
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        marketPrefs: UserMarketPrefs = UserMarketPrefs(),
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
            val outcome = syncSingleSourceLocked(source, globalDefaultUserAgent, marketPrefs, prefetched = null)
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
    ): SingleSourceOutcome {
        run {
            val ua = source.userAgent.ifBlank { globalDefaultUserAgent }
            val plRes = syncPlaylistLocked(source, globalDefaultUserAgent, marketPrefs, prefetchedDispatcharrPlaylist = prefetched)
            if (plRes.playlistError != null) {
                db.playlistSourceDao().updateSyncError(source.id, plRes.playlistError)
                effectiveGuideHealthStore.recordPlaylistFailure(source.id, source.name, plRes.playlistError)
                return SingleSourceOutcome(playlistError = plRes.playlistError, warning = null)
            }

            deduplicateLocked()
            db.playlistSourceDao().updateSyncMeta(
                id = source.id,
                epochSec = plRes.updatedSource.lastSyncEpochSec,
                channelCount = db.channelDao().countVisibleForSource(source.id),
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

            val (aliasRows, activeTvgIdsLower, maxCatchupDays) = loadActiveGuideContext()
            val srcAliasRows = aliasRows.filter { it.sourceId == source.id }
            val displayMap = guideAliases(srcAliasRows)
            val fallbackTargets = guideFallbackTargets(srcAliasRows)

            val latestSecrets = secretProvider.getSecrets(source.id)
            val epgUrls = StreamUrlResolver.resolveAllEffectiveEpgUrlsAtDnsIndex(
                source = plRes.updatedSource,
                secrets = latestSecrets,
                discoveredThisSync = plRes.discoveredEpgUrls,
                backupDnsIndex = plRes.preferredXtreamDnsIndex,
            )
            val epgOutcome = if (epgUrls.isEmpty() && plRes.inlineGuideOutcome != null) {
                plRes.inlineGuideOutcome
            } else {
                syncEpgForSourceLocked(
                    source = plRes.updatedSource,
                    secrets = latestSecrets,
                    epgUrls = epgUrls,
                    ua = ua,
                    activeTvgIdsLower = activeTvgIdsLower,
                    displayNameToTvgIdLower = displayMap,
                    fallbackTargets = fallbackTargets,
                    maxCatchupDays = maxCatchupDays,
                    preferredXtreamDnsIndex = plRes.preferredXtreamDnsIndex,
                )
            }

            val epgSucceeded = epgOutcome.errorMessage.isBlank()
            val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
            val warning = listOf(plRes.replayWarning, epgOutcome.errorMessage)
                .map { it.trim().trimEnd('.') }
                .filter(String::isNotEmpty)
                .joinToString(". ")
            db.playlistSourceDao().updateSyncMeta(
                id = source.id,
                epochSec = if (epgSucceeded) nowSec else plRes.updatedSource.lastSyncEpochSec,
                channelCount = db.channelDao().countVisibleForSource(source.id),
                epgCount = if (epgSucceeded) epgOutcome.keptCount else plRes.updatedSource.lastSyncEpgCount,
                error = warning,
                maxConnections = plRes.updatedSource.maxConnections,
                expiryEpochSec = plRes.updatedSource.accountExpiryEpochSec,
                playlistEtag = plRes.updatedSource.playlistEtag,
                playlistLastModified = plRes.updatedSource.playlistLastModified,
                epgEtag = epgOutcome.etag,
                epgLastModified = epgOutcome.lastModified,
                serverTimezone = plRes.updatedSource.serverTimezone,
            )
            effectiveGuideHealthStore.recordGuideResult(
                sourceId = source.id,
                sourceName = source.name,
                attemptEpochSec = nowSec,
                succeeded = epgSucceeded,
                epgConfigured = epgOutcome.epgConfigured,
                programsParsedRaw = epgOutcome.parsedRawCount,
                programsUnmatchedChannel = epgOutcome.unmatchedChannelCount,
                programsKept = if (epgSucceeded) epgOutcome.keptCount else plRes.updatedSource.lastSyncEpgCount,
                emptyFeedReturned = epgOutcome.emptyFeedReturned,
                errorMessage = epgOutcome.errorMessage,
            )
            return SingleSourceOutcome(playlistError = null, warning = warning.ifBlank { null })
        }
    }

    private suspend fun recoverPendingDeletions() {
        for (id in secretProvider.pendingDeletions()) {
            if (db.playlistSourceDao().getById(id) == null) secretProvider.deleteSecrets(id)
            else secretProvider.clearPendingDeletion(id)
        }
    }

    suspend fun deleteSource(sourceId: String) = globalSyncMutex.withLock {
        effectiveGuideHealthStore.removeSource(sourceId)
        withContext(platformIoDispatcher) {
            // The durable marker makes a crash between Room commit and vault removal recoverable.
            secretProvider.markPendingDeletion(sourceId)
            db.runInWriteTransaction {
                db.favoriteDao().deleteForSource(sourceId)
                db.recentChannelDao().deleteForSource(sourceId)
                db.channelPrefDao().deleteForSource(sourceId)
                db.reminderDao().deleteForSource(sourceId)
                db.playbackProgressDao().deleteForSource(sourceId)
                db.channelDao().deleteBySource(sourceId)
                db.channelDao().deleteBySource("${sourceId}__staging")
                if (db.extraEpgSourceDao().getById(sourceId) == null) {
                    db.epgProgramDao().deleteBySource(sourceId)
                }
                db.epgProgramDao().deleteBySource("${sourceId}__staging")
                db.epgProgramDao().deleteBySource("${sourceId}__staging_feed")
                db.sportsReplayDao().deleteBySource(sourceId)
                db.playlistSourceDao().deleteById(sourceId)
                deduplicateLocked()
            }
            secretProvider.deleteSecrets(sourceId)
            // Purge deleted credentials & LAN artwork origin pins from in-memory resolver immediately (P1-45).
            runCatching { refreshActiveConfiguredSecrets() }
            DialbirdDatabase.runWalMaintenance(db, truncate = true)
            bumpCatalogRevision()
        }
    }

    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean) = globalSyncMutex.withLock {
        db.runInWriteTransaction {
            if (db.playlistSourceDao().setEnabled(sourceId, enabled) != 0) deduplicateLocked()
        }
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
            var counts = LinkedHashMap<String, Pair<String, Int>>()
            fun tallyInto(targetCounts: MutableMap<String, Pair<String, Int>>, rawGroup: String) {
                val sanitized = SmartChannelMapper.sanitizeMetadataField(SmartChannelMapper.normalizeDisplayText(rawGroup))
                val key = SourceGroupFilter.normalizeKey(sanitized)
                val label = if (SourceGroupFilter.isUngrouped(sanitized)) SourceGroupFilter.UNGROUPED_LABEL else sanitized
                val prev = targetCounts[key]
                targetCounts[key] = if (prev == null) label to 1 else prev.first to (prev.second + 1)
            }
            fun tally(rawGroup: String) = tallyInto(counts, rawGroup)
            when (SourceType.fromString(source.sourceType)) {
                SourceType.XTREAM -> {
                    val candidates = StreamUrlResolver.resolveXtreamBaseCandidates(secrets)
                    val attemptCount = maxOf(1, candidates.size)
                    var lastGroupErr: Exception? = null
                    for (dnsIndex in 0 until attemptCount) {
                        val attemptCounts = LinkedHashMap<String, Pair<String, Int>>()
                        try {
                            xtreamClient.fetchXtreamSourceStreamingAtDnsIndexAsync(
                                sourceId = source.id,
                                secrets = secrets,
                                userAgent = ua,
                                includeSportsReplayVod = false,
                                backupDnsIndex = dnsIndex,
                            ) { cand -> tallyInto(attemptCounts, cand.rawGroup) }
                            counts = attemptCounts
                            lastGroupErr = null
                            break
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            lastGroupErr = e
                        }
                    }
                    if (lastGroupErr != null) throw lastGroupErr
                }
                SourceType.STALKER -> {
                    val portal = StalkerPortal(secrets, ua, httpClient).connectAsync()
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
                SourceType.M3U_PLAYLIST -> {
                    val url = secrets.playlistUrl.trim()
                    val tokenCtx = StreamUrlResolver.buildRedactionContext(source.id, secrets)
                    val allowLanM3u = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, secrets)
                    if (isLocalPlaylistDocument(url)) {
                        val opener = localDocumentOpener?.takeIf { it.handles(url) }
                            ?: throw IOException(msg(SyncStringKey.ERR_LOCAL_DOC_UNAVAILABLE, "Local document access unavailable"))
                        opener.openBufferedSource(url)?.use { stream ->
                            M3uStreamParser.parseStreaming(stream, tokenCtx, includeSportsReplayVod = false, allowPrivateLan = allowLanM3u) { cand ->
                                tally(cand.rawGroup)
                            }
                        } ?: throw IOException(msg(SyncStringKey.ERR_PLAYLIST_DOC_UNAVAILABLE, "Playlist document unavailable"))
                    } else if (url.isNotEmpty()) {
                        httpClient.openStreamBufferedAsync(url, ua, StreamUrlResolver.safeCustomHeadersForUrl(url, secrets), allowPrivateLan = allowLanM3u).use { resp ->
                            M3uStreamParser.parseStreaming(resp.source, tokenCtx, includeSportsReplayVod = false, allowPrivateLan = allowLanM3u) { cand ->
                                tally(cand.rawGroup)
                            }
                        }
                    }
                }
            }
            counts.values
                .map { (name, cnt) -> SourceGroupSummary(groupName = name, channelCount = cnt) }
                .sortedWith(compareByDescending<SourceGroupSummary> { it.channelCount }.thenBy { it.groupName.lowercase() })
        }
    }

    private suspend fun deduplicateLocked() {
        val sources = db.playlistSourceDao().getEnabled().associateBy { it.id }
        val preferredIds = HashSet<String>(db.favoriteDao().getAllIdsAcrossProfiles())
        for (pref in db.channelPrefDao().getAll()) {
            if (!pref.isDefault()) preferredIds.add(pref.channelId)
        }
        val rows = db.channelDao().getDedupRowsForEnabledSources()
        val changes = SmartChannelMapper.computeDeduplicationRowDiffs(rows, sources, preferredIds)
        if (changes.isNotEmpty()) db.channelDao().updateVisibilityPairs(changes)
        catalogPublications.update { it + 1 }
    }

    internal suspend fun remapChannelIdsLocked(oldToNew: Map<String, String>) =
        ChannelIdRemapper.remapChannelIdsLocked(db, oldToNew)

    suspend fun reclassifyLocalChannelsForMarkets(marketPrefs: UserMarketPrefs) = globalSyncMutex.withLock {
        withContext(platformIoDispatcher) {
            db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                val sources = db.playlistSourceDao().getAll()
                for (src in sources) {
                    val existing = db.channelDao().getBySource(src.id)
                    if (existing.isEmpty()) continue
                    val rebound = SmartChannelMapper.reclassifyExistingChannels(src, existing, marketPrefs)
                    if (rebound.isNotEmpty()) {
                        db.channelDao().updateReclassifiedChannels(rebound)
                    }
                }
                deduplicateLocked()
            }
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
    )

    private suspend fun syncPlaylistLocked(
        source: PlaylistSourceEntity,
        globalDefaultUserAgent: String,
        marketPrefs: UserMarketPrefs,
        previousSourceCount: Int? = null,
        prefetchedDispatcharrPlaylist: ByteArray? = null,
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

        return runCatching {
            val sType = SourceType.fromString(source.sourceType)
            val discoveredEpgUrls = mutableListOf<String>()
            val configuredMax = (secrets.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            var effectiveMaxConn = configuredMax
            var accountExpiry = source.accountExpiryEpochSec
            var newPlaylistEtag = source.playlistEtag
            var newPlaylistLastMod = source.playlistLastModified
            var newServerTz = source.serverTimezone
            var preferredXtreamDnsIndex = 0
            var visibleCount = source.lastSyncChannelCount
            var replayWarning = ""
            var inlineGuideOutcome: EpgSyncOutcome? = null
            val primaryMapper = SmartChannelMapper.streamingMapper(source, nowSec, marketPrefs)
            val originalMapper = SmartChannelMapper.streamingMapper(
                source.copy(classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name), nowSec, marketPrefs)
            var sawVisible = false
            var rawCount = 0
            var freshCatalog = true
            var fallbackNotice = ""
            val resolvedPrevSourceCount = previousSourceCount ?: db.channelDao().countForSource(source.id)
            val allowedGroupKeys = SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson)
            fun guardEmptyCatalogOverwrite() {
                // D-H1: Never wipe a previously populated source when provider returns 0 channels.
                if (resolvedPrevSourceCount > 0 && rawCount == 0) {
                    throw IOException(msg(SyncStringKey.ERR_INVALID_PLAYLIST, "Invalid playlist. Existing catalog retained."))
                }
            }
            fun mapChannel(candidate: MappedChannelCandidate): ChannelEntity? {
                if (!SourceGroupFilter.shouldInclude(candidate.rawGroup, allowedGroupKeys)) return null
                rawCount++
                val row = primaryMapper(candidate)
                return row ?: if (!sawVisible && source.classificationMode != ClassificationMode.CURATED_PASSTHROUGH.name)
                    originalMapper(candidate)?.copy(visibility = "import_fallback") else null
            }
            suspend fun finishGroups(visible: Int): Int {
                if (visible > 0) {
                    db.channelDao().discardStagingFallback(stagingId)
                    return visible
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

            when (sType) {
                SourceType.XTREAM -> {
                    val batch = ArrayList<ChannelStagingEntity>(500)
                    val seenIds = HashSet<String>()
                    var vis = 0
                    suspend fun acceptXtreamCandidate(cand: MappedChannelCandidate) {
                        val ent = mapChannel(cand)
                        if (ent != null && seenIds.add(ent.channelId)) {
                            if (ent.visibility == "visible") {
                                sawVisible = true
                                vis++
                            }
                            batch.add(ent.toStaging(stagingId))
                            if (batch.size >= 500) {
                                db.channelDao().insertStagingBatch(batch)
                                batch.clear()
                            }
                        }
                    }
                    suspend fun ingestXtreamAttempt(backupDnsIndex: Int): XtreamStreamingStats {
                        batch.clear()
                        seenIds.clear()
                        vis = 0
                        sawVisible = false
                        rawCount = 0
                        fallbackNotice = ""
                        try {
                            db.channelDao().deleteStagingBySource(stagingId)
                            val stats = xtreamClient.fetchXtreamSourceStreamingAtDnsIndexAsync(
                                sourceId = source.id,
                                secrets = secrets,
                                userAgent = ua,
                                includeSportsReplayVod = source.includeSportsReplayVod,
                                backupDnsIndex = backupDnsIndex,
                                onAuthenticated = authenticated,
                                onLiveCandidate = ::acceptXtreamCandidate,
                            )
                            if (batch.isNotEmpty()) {
                                db.channelDao().insertStagingBatch(batch)
                                batch.clear()
                            }
                            return db.runWithDeferredFtsRebuild(deferChannelsFts = true) {
                                guardEmptyCatalogOverwrite()
                                vis = finishGroups(vis)
                                val xtreamRemap = if (resolvedPrevSourceCount > 0) {
                                    ChannelIdRemapper.computeRemapByStreamRef(db, source.id, seenIds)
                                } else {
                                    emptyMap()
                                }
                                db.channelDao().commitStagingChannels(stagingId, source.id)
                                db.playlistSourceDao().saveProvisionalCounts(source.id, rawCount, vis)
                                remapChannelIdsLocked(xtreamRemap)
                                if (!stats.replayRefreshFailed) {
                                    db.sportsReplayDao().replaceSourceReplays(source.id, stats.sportsReplays)
                                }
                                stats
                            }
                        } catch (e: Exception) {
                            batch.clear()
                            runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
                            throw e
                        }
                    }
                    var usedXtreamDnsIndex = 0
                    val xtreamCandidates = StreamUrlResolver.resolveXtreamBaseCandidates(secrets)
                    val fetchStats = try {
                        retryOnTransientStreamAbort { ingestXtreamAttempt(backupDnsIndex = 0) }
                    } catch (primaryErr: Exception) {
                        if (primaryErr is CancellationException) throw primaryErr
                        if (xtreamCandidates.size <= 1) {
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
                                if (e is CancellationException) throw e
                                lastBackupErr = e
                            }
                        }
                        succeededStats ?: throw lastBackupErr
                    }
                    preferredXtreamDnsIndex = usedXtreamDnsIndex
                    val latestXtreamSecrets = secretProvider.getSecrets(source.id)
                    if (latestXtreamSecrets.configuredMaxConnections == null) {
                        secretProvider.setSecrets(source.id, latestXtreamSecrets.copy(configuredMaxConnections = configuredMax))
                    }
                    effectiveMaxConn = minOf(configuredMax, fetchStats.accountInfo.maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT))
                    accountExpiry = fetchStats.accountInfo.expiryEpochSec
                    newServerTz = fetchStats.accountInfo.serverTimezone
                    visibleCount = vis
                    if (fetchStats.replayRefreshFailed) {
                        replayWarning = msg(SyncStringKey.ERR_REPLAY_INCOMPLETE, "Replay refresh incomplete. Existing replays retained.")
                    }
                }

                SourceType.STALKER -> {
                    val stalkerKeyRotated = secrets.streamStorageKey.isBlank()
                    val secured = if (stalkerKeyRotated) {
                        secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
                    } else secrets
                    val cipher = StreamFieldCipher(secured.streamStorageKey)
                    val portal = StalkerPortal(secured, ua, httpClient).connectAsync()
                    val batch = ArrayList<ChannelStagingEntity>(500)
                    val epgIds = mutableMapOf<String, String>()
                    val seen = HashSet<String>()
                    visibleCount = 0
                    try {
                        db.channelDao().deleteStagingBySource(stagingId)
                        portal.channelsAsync { candidate, command ->
                            SyncRequests.checkActive()
                            val channel = mapChannel(candidate)
                            if (channel != null && seen.add(channel.channelId)) {
                                epgIds[candidate.streamRef.removePrefix("stalker:")] = channel.tvgId
                                if (channel.visibility == "visible") {
                                    sawVisible = true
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
                            guardEmptyCatalogOverwrite()
                            visibleCount = finishGroups(visibleCount)
                            // Stage 2: Durably persist streamStorageKey BEFORE committing live rows so published
                            // sealed rows can never outlive an unpersisted key, while failed fetches never mutate Keystore.
                            persistStreamStorageKeyPreCommit(
                                sourceId = source.id,
                                initialKey = secrets.streamStorageKey,
                                targetKey = secured.streamStorageKey,
                                keyRotated = stalkerKeyRotated,
                            )
                            db.channelDao().commitStagingChannels(stagingId, source.id)
                            db.playlistSourceDao().saveProvisionalCounts(source.id, rawCount, visibleCount)
                        }
                    } catch (e: Exception) {
                        batch.clear()
                        runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
                        throw e
                    }
                    try {
                        val replays = if (source.includeSportsReplayVod) portal.sportsReplaysAsync(source.id, cipher::seal) else emptyList()
                        db.sportsReplayDao().replaceSourceReplays(source.id, replays)
                    } catch (e: IOException) {
                        replayWarning = msg(SyncStringKey.ERR_PORTAL_REPLAYS_UNAVAILABLE, "Portal replay catalog unavailable. Existing sports replays retained.")
                    }
                    if (secured.epgUrl.isBlank()) {
                        inlineGuideOutcome = EpgSyncCoordinator.syncStalkerInlineGuideLocked(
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
                    }
                }

                SourceType.M3U_PLAYLIST -> {
                    val url = secrets.playlistUrl.trim()
                    require(url.isNotEmpty()) { msg(SyncStringKey.ERR_PLAYLIST_URL_BLANK, "Playlist URL is blank") }
                    val hasExistingChannels = resolvedPrevSourceCount > 0
                    val keyRotated = secrets.streamStorageKey.isBlank()
                    val storedSecrets = if (keyRotated) {
                        secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
                    } else secrets
                    val allowLanM3u = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, storedSecrets)
                    val cipher = StreamFieldCipher(storedSecrets.streamStorageKey)
                    val tokenContext = StreamUrlResolver.buildRedactionContext(source.id, storedSecrets)
                    suspend fun parseAndCommit(stream: BufferedSource): Pair<M3uStreamStats, Int> {
                        val storage = M3uChannelStorage(db.channelDao().storedIdentities(source.id), storedSecrets)
                        val batch = ArrayList<ChannelStagingEntity>(500)
                        val seenIds = HashSet<String>()
                        var visible = 0
                        rawCount = 0
                        sawVisible = false
                        fallbackNotice = ""
                        try {
                            db.channelDao().deleteStagingBySource(stagingId)
                            val stats = M3uStreamParser.parseStreamingAsync(
                                stream,
                                tokenContext,
                                includeSportsReplayVod = source.includeSportsReplayVod,
                                allowPrivateLan = allowLanM3u,
                            ) { candidate ->
                                val mapped = mapChannel(candidate)
                                if (mapped != null && seenIds.add(mapped.channelId)) {
                                    val row = storage.prepare(mapped)
                                    if (row.visibility == "visible") {
                                        sawVisible = true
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
                                guardEmptyCatalogOverwrite()
                                visible = finishGroups(visible)
                                if ((stats.parsedCount == 0 && stats.discoveredReplays.isEmpty() && !stats.validHeader) ||
                                    (hasExistingChannels && stats.parsedCount == 0 && stats.discoveredReplays.isEmpty())
                                ) {
                                    throw IOException(msg(SyncStringKey.ERR_INVALID_PLAYLIST, "Invalid playlist. Existing catalog retained."))
                                }
                                val replays = stats.discoveredReplays.map { it.copy(streamRef = cipher.seal(it.streamRef)) }
                                // Stage 2: Durably persist streamStorageKey BEFORE atomic Room commit so published
                                // sealed rows never reference a lost key (while failed fetches/parses never mutate Keystore).
                                persistStreamStorageKeyPreCommit(
                                    sourceId = source.id,
                                    initialKey = secrets.streamStorageKey,
                                    targetKey = storedSecrets.streamStorageKey,
                                    keyRotated = keyRotated,
                                )
                                db.channelDao().commitStagingChannels(stagingId, source.id)
                                db.playlistSourceDao().saveProvisionalCounts(source.id, rawCount, visible)
                                db.sportsReplayDao().replaceSourceReplays(source.id, replays)
                                stats to visible
                            }
                        } catch (e: Exception) {
                            batch.clear()
                            runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
                            throw e
                        }
                    }
                    val result = if (isLocalPlaylistDocument(url)) {
                        val opener = localDocumentOpener?.takeIf { it.handles(url) }
                            ?: throw IOException(msg(SyncStringKey.ERR_LOCAL_DOC_UNAVAILABLE, "Local document access unavailable"))
                        require(opener.hasPersistedReadPermission(url)) {
                            msg(SyncStringKey.ERR_SELECT_DOC_AGAIN, "Select the playlist document again to grant read access")
                        }
                        newPlaylistEtag = ""
                        newPlaylistLastMod = ""
                        opener.openBufferedSource(url)?.use { parseAndCommit(it) } ?: throw IOException(msg(SyncStringKey.ERR_PLAYLIST_DOC_UNAVAILABLE, "Playlist document unavailable"))
                    } else {
                        // Legacy, key-rotated, or undecryptable rows (channels or replays) must be re-read and re-encrypted even if ETag is unchanged.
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
                        val canUseCache = canCheckPlaceholders && !hasLegacyPlaceholder
                        retryOnTransientStreamAbort {
                            when (val response = httpClient.openStreamConditionalBufferedAsync(url, ua,
                                StreamUrlResolver.safeCustomHeadersForUrl(url, storedSecrets),
                                etag = if (canUseCache) source.playlistEtag else "",
                                lastModified = if (canUseCache) source.playlistLastModified else "",
                                longGuideImport = true,
                                allowPrivateLan = allowLanM3u)) {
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
                    if (result == null) {
                        freshCatalog = false
                        discoveredEpgUrls.addAll(
                            storedSecrets.discoveredEpgUrls.filter {
                                if (allowLanM3u) StreamUrlResolver.isSafeHttpUrl(it) else StreamUrlResolver.isPublicNonLanHttpUrl(it)
                            }
                        )
                    } else {
                        val (stats, visible) = result
                        if (stats.insecureLiveEntries > 0 && StreamUrlResolver.isStrictHttpsCredentialsEnabled()) replayWarning = pluralMsg(
                            SyncStringKey.PLURAL_INSECURE_LIVE_ENTRIES,
                            stats.insecureLiveEntries,
                            "Playback requires HTTPS for ${stats.insecureLiveEntries} credentialed channel addresses. Ask your provider for secure stream URLs.",
                        )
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
                }

                SourceType.DISPATCHARR -> {
                    // Dispatcharr is the single source of truth: no group filter, no smart mapper, no fallback.
                    val cfg = DispatcharrConfig.fromSecrets(secrets)
                        ?: throw IOException(
                            msg(SyncStringKey.ERR_DISPATCHARR_URL_INVALID, "The Dispatcharr server address is missing or invalid. Edit the source."),
                        )
                    val hasExistingChannels = resolvedPrevSourceCount > 0
                    val keyRotated = secrets.streamStorageKey.isBlank()
                    val storedSecrets = if (keyRotated) {
                        secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
                    } else secrets
                    val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.DISPATCHARR, storedSecrets)
                    val cipher = StreamFieldCipher(storedSecrets.streamStorageKey)
                    val tokenContext = StreamUrlResolver.buildRedactionContext(source.id, storedSecrets)
                    val bytes = prefetchedDispatcharrPlaylist ?: dispatcharrClient.fetchPlaylistBytesAsync(cfg, ua)
                    val fp = DispatcharrIngest.fingerprint(cfg, bytes)
                    val sampleRef = if (hasExistingChannels && !keyRotated) db.channelDao().sampleSealedStreamRef(source.id) else null
                    val keyMatchesRows = sampleRef == null || runCatching { StreamFieldCipher.open(sampleRef, storedSecrets) }.isSuccess
                    val canUseCache = hasExistingChannels && !keyRotated && keyMatchesRows &&
                        fp == source.playlistEtag && !db.channelDao().needsStreamProtection(source.id)
                    if (canUseCache) {
                        freshCatalog = false
                    } else {
                        var vis = 0
                        val batch = ArrayList<ChannelStagingEntity>(500)
                        val seenIds = HashSet<String>()
                        val newIdByTvgLower = HashMap<String, String>()
                        val newIdByNum = HashMap<Int, String?>()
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
                                rawCount++
                                val ent = SmartChannelMapper.mapDispatcharrCandidate(source, cand)
                                if (seenIds.add(ent.channelId)) {
                                    if (!ent.tvgIdLower.startsWith("dialbird-name:") && ent.tvgIdLower !in newIdByTvgLower) {
                                        newIdByTvgLower[ent.tvgIdLower] = ent.channelId
                                    }
                                    ent.channelNumber?.let { num ->
                                        if (newIdByNum.containsKey(num)) newIdByNum[num] = null else newIdByNum[num] = ent.channelId
                                    }
                                    sawVisible = true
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
                                    guardEmptyCatalogOverwrite()
                                }
                                // Durably persist streamStorageKey BEFORE committing sealed rows (same contract as M3U).
                                persistStreamStorageKeyPreCommit(
                                    sourceId = source.id,
                                    initialKey = secrets.streamStorageKey,
                                    targetKey = storedSecrets.streamStorageKey,
                                    keyRotated = keyRotated,
                                )
                                // Keep favorites/prefs when a channel's identity changes (e.g. auth mode switch) by
                                // re-pointing them via tvg-id (Dispatcharr default: the channel number) or number.
                                val dspRemap = if (hasExistingChannels) {
                                    ChannelIdRemapper.computeRemapByTvgOrNumber(
                                        db = db,
                                        sourceId = source.id,
                                        seenIds = seenIds,
                                        newIdByTvgLower = newIdByTvgLower,
                                        newIdByNum = newIdByNum,
                                    )
                                } else {
                                    emptyMap()
                                }
                                db.channelDao().commitStagingChannels(stagingId, source.id)
                                db.playlistSourceDao().saveProvisionalCounts(source.id, rawCount, vis)
                                remapChannelIdsLocked(dspRemap)
                                db.sportsReplayDao().replaceSourceReplays(source.id, emptyList())
                            }
                        } catch (e: Exception) {
                            batch.clear()
                            runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
                            throw e
                        }
                        visibleCount = vis
                    }
                    newPlaylistEtag = fp
                    newPlaylistLastMod = ""
                    // Discovery describes aggregate tuners, not account capacity. Only probe on demand.
                    effectiveMaxConn = DispatcharrConnectionBudget.effective(secrets.configuredMaxConnections)
                    if (source.providerConnectionLimit != null || source.maxConnections != effectiveMaxConn) {
                        db.playlistSourceDao().clearVerifiedLimit(source.id, effectiveMaxConn)
                    }
                }

                SourceType.HDHOMERUN -> {
                    val host = hdHomeRunClient.normalizeBase(secrets.hdhomerunHost)
                    require(host.isNotEmpty() && hdHomeRunClient.isValidLanBase(host)) {
                        "HDHomeRun host must be a private LAN IP address or local hostname."
                    }
                    val lineup = hdHomeRunClient.fetchLineupAsync(host, ua)
                    val batch = ArrayList<ChannelStagingEntity>(128)
                    val seenIds = HashSet<String>()
                    val newIdByTvgLower = HashMap<String, String>()
                    val newIdByNum = HashMap<Int, String?>()
                    var vis = 0
                    // Map and stage OUTSIDE runWithDeferredFtsRebuild so UI writes are not blocked (P1-45).
                    try {
                        db.channelDao().deleteStagingBySource(stagingId)
                        for (cand in lineup.candidates) {
                            SyncRequests.checkActive()
                            val ent = mapChannel(cand)
                            if (ent != null && seenIds.add(ent.channelId)) {
                                if (ent.tvgIdLower.isNotEmpty() && !ent.tvgIdLower.startsWith("dialbird-name:") && ent.tvgIdLower !in newIdByTvgLower) {
                                    newIdByTvgLower[ent.tvgIdLower] = ent.channelId
                                }
                                ent.channelNumber?.let { num ->
                                    if (newIdByNum.containsKey(num)) newIdByNum[num] = null else newIdByNum[num] = ent.channelId
                                }
                                if (ent.visibility == "visible") {
                                    sawVisible = true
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
                            guardEmptyCatalogOverwrite()
                            vis = finishGroups(vis)
                            val hdhrRemap = if (resolvedPrevSourceCount > 0) {
                                ChannelIdRemapper.computeRemapByTvgOrNumber(
                                    db = db,
                                    sourceId = source.id,
                                    seenIds = seenIds,
                                    newIdByTvgLower = newIdByTvgLower,
                                    newIdByNum = newIdByNum,
                                )
                            } else {
                                emptyMap()
                            }
                            db.channelDao().commitStagingChannels(stagingId, source.id)
                            db.playlistSourceDao().saveProvisionalCounts(source.id, rawCount, vis)
                            remapChannelIdsLocked(hdhrRemap)
                            db.sportsReplayDao().replaceSourceReplays(source.id, emptyList())
                        }
                    } catch (e: Exception) {
                        batch.clear()
                        runCatching { withContext(NonCancellable) { db.channelDao().deleteStagingBySource(stagingId) } }
                        throw e
                    }
                    val tunerLimit = lineup.info.tunerCount.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                    db.playlistSourceDao().saveVerifiedLimit(source.id, tunerLimit, minOf(configuredMax, tunerLimit))
                    effectiveMaxConn = minOf(configuredMax, tunerLimit)
                    visibleCount = vis
                }
            }

            val savedReplayCount = db.sportsReplayDao().countReplaysForSource(source.id)
            if (freshCatalog && visibleCount == 0 && savedReplayCount == 0 && fallbackNotice.isEmpty()) {
                fallbackNotice = msg(SyncStringKey.ERR_NO_LIVE_CHANNELS, "No live channels in this source.")
            }
            val combinedPlaylistWarn = listOf(fallbackNotice, replayWarning).filter(String::isNotBlank).joinToString(" ")
            val playlistSyncSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
            effectiveGuideHealthStore.recordPlaylistSync(
                sourceId = source.id,
                sourceName = source.name,
                syncEpochSec = playlistSyncSec,
                errorMessage = "",
            )
            val updatedSrc = source.copy(
                maxConnections = effectiveMaxConn,
                providerConnectionLimit = source.providerConnectionLimit.takeUnless { sType == SourceType.DISPATCHARR },
                accountExpiryEpochSec = accountExpiry,
                playlistEtag = newPlaylistEtag,
                playlistLastModified = newPlaylistLastMod,
                serverTimezone = newServerTz,
            )
            if (freshCatalog) {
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
                discoveredEpgUrls = discoveredEpgUrls,
                replayWarning = combinedPlaylistWarn,
                inlineGuideOutcome = inlineGuideOutcome,
                preferredXtreamDnsIndex = preferredXtreamDnsIndex,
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
            val safeErr = providerError(exc, secrets)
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
        maxCatchupDays: Int,
        preferredXtreamDnsIndex: Int = 0,
    ): EpgSyncOutcome = EpgSyncCoordinator.syncEpgForSourceLocked(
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
        maxCatchupDays = maxCatchupDays,
        preferredXtreamDnsIndex = preferredXtreamDnsIndex,
        retryOnTransientAbort = { maxRetries, block -> retryOnTransientStreamAbort(maxRetries, block) },
        providerError = ::providerError,
        emptyXmltvPreservedMessage = {
            msg(SyncStringKey.ERR_EMPTY_XMLTV_PRESERVED, "Empty XMLTV response preserved existing guide")
        },
        onPublished = { guidePublications.update { it + 1 } },
    )

    suspend fun syncExtraEpgSources(
        sources: List<ExtraEpgInput>,
        retentionHours: Int = 48,
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): List<ExtraEpgResult> = globalSyncMutex.withLock {
        if (sources.isEmpty()) return@withLock emptyList()
        withContext(platformIoDispatcher) {
            SyncRequests.run {
                // Hydrate active secrets for cold background WorkManager runs (P1-45).
                runCatching { refreshActiveConfiguredSecrets() }
                val (aliasRows, activeTvgIdsLower, maxCatchupDays) = loadActiveGuideContext()
                val displayNameToTvgIdLower = guideAliases(aliasRows)
                val fallbackTargets = guideFallbackTargets(aliasRows)
                val ua = StreamUrlResolver.sanitizeHeaderValue(globalDefaultUserAgent)
                    .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
                val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000L)
                val clampedRetentionHours = retentionHours.coerceIn(6, 336)
                val winStart = nowSec - (maxCatchupDays.coerceAtLeast(1) * 86_400L) - 14L * 3600L
                val winEnd = nowSec + clampedRetentionHours * 3600L + 14L * 3600L

                val results = ArrayList<ExtraEpgResult>(sources.size)
                var anyPublished = false

                for (src in sources) {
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
                    if (activeTvgIdsLower.isEmpty() && displayNameToTvgIdLower.isEmpty() && fallbackTargets.isEmpty()) {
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
                    val scope = EpgSyncCoordinator.computeEpgScope(
                        url = url,
                        day = nowSec / 86_400L,
                        catchupDays = maxCatchupDays,
                        ids = activeTvgIdsLower,
                        displayNameToTvgLower = displayNameToTvgIdLower,
                        fallbackTargets = fallbackTargets,
                    )
                    val feedKey = GuideFeedKeys.forSource(src.id, listOf(url)).getValue(url)
                    val reuseEtag = existingCount > 0 && readExtraEpgScope(src.id) == scope
                    val stagingId = "${src.id}__staging"
                    val outcome = try {
                        retryOnTransientStreamAbort(maxRetries = 2) {
                            val condRes = httpClient.openStreamConditionalBufferedAsync(
                                url = url,
                                userAgent = ua,
                                headers = emptyMap(),
                                etag = if (reuseEtag) src.etag.orEmpty() else "",
                                lastModified = "",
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
                                        ) { batch ->
                                            db.epgProgramDao().insertStagingBatch(
                                                batch.map { it.toStaging(stagingSourceId = stagingId, feedKeyOverride = feedKey) },
                                            )
                                        }
                                    }
                                    if (stats.programsKept > 0) {
                                        val mergedCount = db.runWithDeferredFtsRebuild(deferEpgFts = true) {
                                            db.epgProgramDao().commitStagingProgramsPreservingUnrefreshed(
                                                stagingSourceId = stagingId,
                                                liveSourceId = src.id,
                                                winStart = winStart,
                                                winEnd = winEnd,
                                                configuredKeys = listOf(feedKey),
                                                partialRefresh = false,
                                                refreshedBodyKeys = listOf(feedKey),
                                            )
                                        }
                                        StreamUrlResolver.publishProgrammeIds(src.id, mapOf(feedKey to stats.catchupIdsByProgramKey))
                                        saveExtraEpgScope(src.id, scope)
                                        anyPublished = true
                                        ExtraEpgResult(
                                            id = src.id,
                                            etag = condRes.etag.ifBlank { null },
                                            programCount = mergedCount,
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

                if (anyPublished) {
                    guidePublications.update { it + 1 }
                    DialbirdDatabase.runWalMaintenance(db, truncate = true)
                }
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

    private data class ActiveGuideContext(
        val aliasRows: List<ChannelGuideAliasRow>,
        val activeTvgIdsLower: Set<String>,
        val maxCatchupDays: Int,
    )

    private suspend fun loadActiveGuideContext(): ActiveGuideContext {
        val aliasRows = db.channelDao().getEnabledGuideAliasRows()
        val customTvgIds = db.channelPrefDao().getAll().mapNotNull { pref ->
            pref.customEpgTvgId.trim().lowercase().takeIf { it.isNotEmpty() }
        }
        val activeTvgIdsLower = (aliasRows.asSequence()
            .map { it.tvgIdLower }
            .filter { it.isNotEmpty() } + customTvgIds.asSequence())
            .toSet()
        val maxCatchupDays = aliasRows.maxOfOrNull { it.catchupDays }?.coerceIn(0, 14) ?: 0
        return ActiveGuideContext(aliasRows, activeTvgIdsLower, maxCatchupDays)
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
        private val WHITESPACE_RE = Regex("""\s+""")
        private val extraEpgScopesFallback = SynchronizedHashMap<String, String>()
        val globalSyncMutex = Mutex()
        // All publications, including WorkManager, run under globalSyncMutex in the app process.
        private val guidePublications = MutableStateFlow(0L)
        val epgRevision = guidePublications.asStateFlow()
        private val catalogPublications = MutableStateFlow(0L)
        val catalogRevision = catalogPublications.asStateFlow()

        @Volatile
        var hasRunningRecordingsHook: () -> Boolean = { false }

        fun bumpCatalogRevision() {
            catalogPublications.update { it + 1 }
        }
    }
}
