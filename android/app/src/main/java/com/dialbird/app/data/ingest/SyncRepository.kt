package com.dialbird.app.data.ingest

import android.content.Context
import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.room.withTransaction
import com.dialbird.app.R
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.i18n.AppLocaleContext
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelGuideAliasRow
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.UserMarketPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.TimeUnit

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
    private val contentResolver: ContentResolver? = null,
    private val context: Context? = null,
) {
    private val xtreamClient = XtreamClient(httpClient)
    private val hdHomeRunClient = HdHomeRunClient(httpClient.client)
    private val dispatcharrClient = DispatcharrClient(httpClient)
    private val guideHealthStore: GuideHealthStore? = context?.let(::GuideHealthStore)

    fun readGuideHealthSnapshot(): Map<String, SourceGuideHealthEntry> =
        guideHealthStore?.snapshot().orEmpty()

    private fun msg(@StringRes id: Int, fallback: String, vararg args: Any): String {
        val ctx = context ?: return fallback
        val wrapped = AppLocaleContext.wrap(ctx)
        return if (args.isEmpty()) wrapped.getString(id) else wrapped.getString(id, *args)
    }

    private fun pluralMsg(@PluralsRes id: Int, count: Int, fallback: String, vararg args: Any): String {
        val ctx = context ?: return fallback
        val wrapped = AppLocaleContext.wrap(ctx)
        return if (args.isEmpty()) wrapped.resources.getQuantityString(id, count, count)
        else wrapped.resources.getQuantityString(id, count, *args)
    }

    suspend fun syncAllEnabledSources(
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        marketPrefs: UserMarketPrefs = UserMarketPrefs(),
    ): SyncSummary = globalSyncMutex.withLock {
        SyncRequests.run {
            try {
                recoverPendingDeletions()
                StreamUrlResolver.updateActiveConfiguredSecrets(
                    allSecrets = secretProvider.allSecrets().values,
                    extraEpgUrls = secretProvider.allExtraEpgUrls().values,
                    smbDvrConfig = secretProvider.getSmbDvrConfig(),
                    jellyfinConfig = secretProvider.getJellyfinConfig(),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return@run SyncSummary(
                    0,
                    1,
                    0,
                    0,
                    listOf(msg(R.string.err_sync_creds_unavailable, "Credential storage unavailable. Unlock the device and retry.")),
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

            for (source in sources) {
                val prevIds = db.channelDao().getChannelIdsForSource(source.id)
                val prevSourceCount = prevIds.size
                val res = syncPlaylistLocked(source, globalDefaultUserAgent, marketPrefs, previousSourceCount = prevSourceCount)
                if (res.playlistError != null) {
                    failCount++
                    errors.add("${source.name}: ${res.playlistError}")
                    db.playlistSourceDao().updateSyncError(source.id, res.playlistError)
                } else {
                    okCount++
                    val afterIds = db.channelDao().getChannelIdsForSource(source.id)
                    val prevIdSet = prevIds.toHashSet()
                    val retainedCount = afterIds.count { it in prevIdSet }
                    // Block orphan pruning if a previously populated source shrank OR churned >50% of its IDs (D-H1, P1-SYNC-02).
                    if (prevSourceCount >= 10 && (afterIds.size < prevSourceCount / 2 || retainedCount < prevSourceCount / 2)) {
                        suppressOrphanPrune = true
                    }
                    // Deduplicate after each source commit so cross-source duplicates aren't transiently exposed (D-L4).
                    deduplicateLocked()
                    pendingMetaUpdates[source.id] = res
                    epgTargets.add(Triple(res.updatedSource, secretProvider.getSecrets(source.id), res.discoveredEpgUrls))
                }
            }

            // Collect union of active tvgIds & guide aliases via lightweight projection (D-M6)
            val (aliasRows, activeTvgIdsLower, maxCatchupDays) = loadActiveGuideContext()
            val aliasesBySource = aliasRows.groupBy { it.sourceId }

            // Pass 2: Atomic EPG streaming sync with conditional 304 caching (iterate all safe discovered URLs)
            for ((src, secrets, discoveredEpgUrls) in epgTargets) {
                val metaInfo = pendingMetaUpdates[src.id] ?: continue
                val updatedSrc = metaInfo.updatedSource
                val visCount = db.channelDao().countVisibleForSource(src.id)
                val epgUrls = StreamUrlResolver.resolveAllEffectiveEpgUrls(updatedSrc, secrets, discoveredEpgUrls)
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
                    )
                }
                val nowSec = System.currentTimeMillis() / 1000L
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
                guideHealthStore?.recordGuideResult(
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

            val nowSec = System.currentTimeMillis() / 1000L
            pruneExpiredEpgInBatches(nowSec - 14L * 86_400L)
            // Only prune orphan favorites/recents/prefs when every enabled source synced cleanly without >50% shrink (D-H1).
            if (failCount == 0 && okCount > 0 && !suppressOrphanPrune) {
                db.favoriteDao().deleteOrphans()
                db.recentChannelDao().deleteOrphans()
                db.channelPrefDao().deleteOrphans()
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
                StreamUrlResolver.updateActiveConfiguredSecrets(
                    allSecrets = secretProvider.allSecrets().values,
                    extraEpgUrls = secretProvider.allExtraEpgUrls().values,
                    smbDvrConfig = secretProvider.getSmbDvrConfig(),
                    jellyfinConfig = secretProvider.getJellyfinConfig(),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return@run SyncSummary(
                    0,
                    1,
                    0,
                    0,
                    listOf(msg(R.string.err_sync_creds_unavailable, "Credential storage unavailable. Unlock the device and retry.")),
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
                    }
                    if (check.catalogRefreshed) {
                        src = check.updatedSource
                        guideCtx = loadActiveGuideContext()
                    }
                }
                val epgOutcome = refreshEpgOnlyForSourceLocked(src, globalDefaultUserAgent, guideCtx)
                if (catalogCheckError != null) {
                    // updateSyncMeta in the EPG step overwrote lastSyncError; keep the catalog error visible.
                    db.playlistSourceDao().updateSyncError(src.id, catalogCheckError)
                }
                if (epgOutcome.errorMessage.isBlank() && catalogCheckError == null) {
                    okCount++
                } else {
                    failCount++
                    if (epgOutcome.errorMessage.isNotBlank()) errors.add("${src.name}: ${epgOutcome.errorMessage}")
                }
            }

            val nowSec = System.currentTimeMillis() / 1000L
            pruneExpiredEpgInBatches(nowSec - 14L * 86_400L)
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
            com.dialbird.app.recording.RecordingService.hasRunningRecordings()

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
        nowSec: Long = System.currentTimeMillis() / 1000L,
        runFullSourceSync: Boolean = false,
    ): DispatcharrCatalogCheck {
        val secrets = try {
            secretProvider.getSecrets(source.id)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return DispatcharrCatalogCheck(
                source,
                DispatcharrRefreshAction.NONE,
                error = msg(R.string.err_sync_creds_unlock_retry, "Credential storage unavailable. Try again after unlocking the device."),
            )
        }
        val cfg = DispatcharrConfig.fromSecrets(secrets)
            ?: return DispatcharrCatalogCheck(
                source,
                DispatcharrRefreshAction.NONE,
                error = msg(R.string.err_sync_dispatcharr_url_invalid, "The Dispatcharr server address is missing or invalid. Edit the source."),
            )
        val ua = StreamUrlResolver.sanitizeHeaderValue(source.userAgent.ifBlank { globalDefaultUserAgent })
            .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val bytes = try {
            dispatcharrClient.fetchPlaylistBytes(cfg, ua)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            SyncRequests.checkActive()
            return DispatcharrCatalogCheck(source, DispatcharrRefreshAction.NONE, error = providerError(e, secrets))
        }
        val fp = DispatcharrIngest.fingerprint(cfg, bytes)
        val action = DispatcharrRefreshPolicy.decide(
            storedFingerprint = source.playlistEtag,
            freshFingerprint = fp,
            hasChannels = db.channelDao().countForSource(source.id) > 0,
            lastSyncEpochSec = source.lastSyncEpochSec,
            nowSec = nowSec,
            busy = busy,
            guideFailedLastSync = SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR && source.lastSyncError.isNotBlank(),
        )
        if (action != DispatcharrRefreshAction.FULL_SOURCE_SYNC) return DispatcharrCatalogCheck(source, action)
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
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): DispatcharrChangeCheckResult {
        if (!globalSyncMutex.tryLock()) return DispatcharrChangeCheckResult.EMPTY
        try {
            return SyncRequests.run {
                val dispatcharrSources = db.playlistSourceDao().getEnabled()
                    .filter { SourceType.fromString(it.sourceType) == SourceType.DISPATCHARR }
                if (dispatcharrSources.isEmpty()) return@run DispatcharrChangeCheckResult.EMPTY
                try {
                    StreamUrlResolver.updateActiveConfiguredSecrets(
                        allSecrets = secretProvider.allSecrets().values,
                        extraEpgUrls = secretProvider.allExtraEpgUrls().values,
                        smbDvrConfig = secretProvider.getSmbDvrConfig(),
                        jellyfinConfig = secretProvider.getJellyfinConfig(),
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    return@run DispatcharrChangeCheckResult.EMPTY.copy(
                        errors = listOf(msg(R.string.err_sync_creds_unavailable, "Credential storage unavailable. Unlock the device and retry.")),
                    )
                }
                val refreshed = ArrayList<String>()
                val epgRefreshed = ArrayList<String>()
                val deferred = ArrayList<String>()
                val errors = ArrayList<String>()
                var guideCtx: ActiveGuideContext? = null
                for (src in dispatcharrSources) {
                    CalmWorkGate.awaitCalm(quietMs = CalmWorkGate.DEFAULT_QUIET_MS, maxPauseMs = 15_000L)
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
                    pruneExpiredEpgInBatches(System.currentTimeMillis() / 1000L - 14L * 86_400L)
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
                val secrets = secretProvider.getSecrets(src.id)
                val ua = src.userAgent.ifBlank { globalDefaultUserAgent }
                val visCount = db.channelDao().countVisibleForSource(src.id)
                val nowSec = System.currentTimeMillis() / 1000L

                val epgOutcome: EpgSyncOutcome = if (
                    SourceType.fromString(src.sourceType) == SourceType.STALKER && secrets.epgUrl.isBlank()
                ) {
                    val stagingId = "${src.id}__staging"
                    try {
                        val portal = StalkerPortal(secrets, ua, httpClient.client).connect()
                        val epgIds = HashMap<String, String>()
                        portal.channels { candidate, _ ->
                            val rawId = candidate.streamRef.removePrefix("stalker:")
                            if (rawId.isNotEmpty() && candidate.tvgId.isNotBlank()) {
                                epgIds[rawId] = candidate.tvgId
                            }
                        }
                        val programs = portal.guide(stagingId, epgIds)
                        if (programs.isNotEmpty()) {
                            db.withTransaction {
                                db.epgProgramDao().deleteBySource(stagingId)
                                programs.chunked(500).forEach { db.epgProgramDao().insertBatch(it) }
                                db.epgProgramDao().commitStagingPrograms(stagingId, src.id)
                            }
                            guidePublications.update { it + 1 }
                            EpgSyncOutcome(
                                keptCount = programs.size,
                                etag = src.epgEtag,
                                lastModified = src.epgLastModified,
                                parsedRawCount = programs.size,
                                epgConfigured = true,
                            )
                        } else {
                            EpgSyncOutcome(
                                keptCount = db.epgProgramDao().countForSource(src.id),
                                etag = src.epgEtag,
                                lastModified = src.epgLastModified,
                                parsedRawCount = 0,
                                epgConfigured = true,
                                emptyFeedReturned = true,
                            )
                        }
                    } catch (e: Exception) {
                        runCatching { db.epgProgramDao().deleteBySourceSync(stagingId) }
                        if (e is CancellationException) throw e
                        EpgSyncOutcome(
                            keptCount = db.epgProgramDao().countForSource(src.id),
                            etag = src.epgEtag,
                            lastModified = src.epgLastModified,
                            epgConfigured = true,
                            errorMessage = msg(
                                R.string.err_sync_portal_guide_unavailable,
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
                db.playlistSourceDao().updateSyncMeta(
                    id = src.id,
                    epochSec = if (epgSucceeded) nowSec else src.lastSyncEpochSec,
                    channelCount = visCount,
                    epgCount = if (epgSucceeded) epgOutcome.keptCount else src.lastSyncEpgCount,
                    error = epgOutcome.errorMessage,
                    maxConnections = src.maxConnections,
                    expiryEpochSec = src.accountExpiryEpochSec,
                    playlistEtag = src.playlistEtag,
                    playlistLastModified = src.playlistLastModified,
                    epgEtag = epgOutcome.etag,
                    epgLastModified = epgOutcome.lastModified,
                    serverTimezone = src.serverTimezone,
                )
                guideHealthStore?.recordGuideResult(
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
                ?: return@run msg(R.string.err_sync_source_not_found, "Source not found")
            try {
                StreamUrlResolver.updateActiveConfiguredSecrets(
                    allSecrets = secretProvider.allSecrets().values,
                    extraEpgUrls = secretProvider.allExtraEpgUrls().values,
                    smbDvrConfig = secretProvider.getSmbDvrConfig(),
                    jellyfinConfig = secretProvider.getJellyfinConfig(),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                return@run msg(R.string.err_sync_creds_unavailable, "Credential storage unavailable. Unlock the device and retry.")
            }
            val outcome = syncSingleSourceLocked(source, globalDefaultUserAgent, marketPrefs, prefetched = null)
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
                return SingleSourceOutcome(playlistError = plRes.playlistError, warning = null)
            }

            deduplicateLocked()

            val (aliasRows, activeTvgIdsLower, maxCatchupDays) = loadActiveGuideContext()
            val srcAliasRows = aliasRows.filter { it.sourceId == source.id }
            val displayMap = guideAliases(srcAliasRows)
            val fallbackTargets = guideFallbackTargets(srcAliasRows)

            val latestSecrets = secretProvider.getSecrets(source.id)
            val epgUrls = StreamUrlResolver.resolveAllEffectiveEpgUrls(plRes.updatedSource, latestSecrets, plRes.discoveredEpgUrls)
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
                )
            }

            val epgSucceeded = epgOutcome.errorMessage.isBlank()
            val nowSec = System.currentTimeMillis() / 1000L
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
            guideHealthStore?.recordGuideResult(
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
        guideHealthStore?.removeSource(sourceId)
        withContext(Dispatchers.IO) {
            // The durable marker makes a crash between Room commit and vault removal recoverable.
            secretProvider.markPendingDeletion(sourceId)
            db.withTransaction {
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
            bumpCatalogRevision()
        }
    }

    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean) = globalSyncMutex.withLock {
        db.withTransaction {
            if (db.playlistSourceDao().setEnabled(sourceId, enabled) != 0) deduplicateLocked()
        }
    }

    /**
     * Lightweight read-only scan of channel groups available on [source] for the Selective Group Sync picker.
     */
    suspend fun fetchAvailableGroupsForSource(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): List<SourceGroupSummary> = withContext(Dispatchers.IO) {
        SyncRequests.run {
            val ua = StreamUrlResolver.sanitizeHeaderValue(
                source.userAgent.ifBlank { globalDefaultUserAgent },
            ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
            val counts = LinkedHashMap<String, Pair<String, Int>>()
            fun tally(rawGroup: String) {
                val clean = rawGroup.trim().ifEmpty { SourceGroupFilter.UNGROUPED_LABEL }
                val key = SourceGroupFilter.normalizeKey(clean)
                val prev = counts[key]
                counts[key] = if (prev == null) clean to 1 else prev.first to (prev.second + 1)
            }
            when (SourceType.fromString(source.sourceType)) {
                SourceType.XTREAM -> {
                    xtreamClient.fetchXtreamSourceStreaming(
                        sourceId = source.id,
                        secrets = secrets,
                        userAgent = ua,
                        includeSportsReplayVod = false,
                        useBackupDns = false,
                    ) { cand -> tally(cand.rawGroup) }
                }
                SourceType.STALKER -> {
                    val portal = StalkerPortal(secrets, ua, httpClient.client).connect()
                    portal.channels { cand, _ -> tally(cand.rawGroup) }
                }
                SourceType.HDHOMERUN -> {
                    val host = hdHomeRunClient.normalizeBase(secrets.hdhomerunHost)
                    if (host.isNotEmpty() && hdHomeRunClient.isValidLanBase(host)) {
                        hdHomeRunClient.fetchLineup(host, ua).candidates.forEach { tally(it.rawGroup) }
                    }
                }
                SourceType.DISPATCHARR -> {
                    val cfg = DispatcharrConfig.fromSecrets(secrets)
                        ?: throw IOException(msg(R.string.err_sync_dispatcharr_url_invalid, "The Dispatcharr server address is missing or invalid. Edit the source."))
                    val bytes = dispatcharrClient.fetchPlaylistBytes(cfg, ua)
                    DispatcharrIngest.parsePlaylist(
                        stream = java.io.ByteArrayInputStream(bytes),
                        cfg = cfg,
                        redactionCtx = StreamUrlResolver.buildRedactionContext(source.id, secrets),
                        allowPrivateLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.DISPATCHARR, secrets),
                    ) { cand -> tally(cand.rawGroup) }
                }
                SourceType.M3U_PLAYLIST -> {
                    val url = secrets.playlistUrl.trim()
                    val tokenCtx = StreamUrlResolver.buildRedactionContext(source.id, secrets)
                    val allowLanM3u = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, secrets)
                    if (url.startsWith("content://")) {
                        val resolver = contentResolver ?: throw IOException(msg(R.string.err_sync_local_doc_unavailable, "Local document access unavailable"))
                        resolver.openInputStream(Uri.parse(url))?.use { stream ->
                            M3uStreamParser.parseStreaming(stream, tokenCtx, includeSportsReplayVod = false, allowPrivateLan = allowLanM3u) { cand ->
                                tally(cand.rawGroup)
                            }
                        } ?: throw IOException(msg(R.string.err_sync_playlist_doc_unavailable, "Playlist document unavailable"))
                    } else if (url.isNotEmpty()) {
                        httpClient.openStream(url, ua, StreamUrlResolver.safeCustomHeadersForUrl(url, secrets), allowPrivateLan = allowLanM3u).use { resp ->
                            val body = resp.body?.byteStream() ?: throw IOException(msg(R.string.err_sync_empty_playlist, "Empty playlist response"))
                            M3uStreamParser.parseStreaming(body, tokenCtx, includeSportsReplayVod = false, allowPrivateLan = allowLanM3u) { cand ->
                                tally(cand.rawGroup)
                            }
                        }
                    }
                }
            }
            counts.values
                .map { (name, cnt) -> SourceGroupSummary(groupName = name, channelCount = cnt) }
                .sortedWith(compareByDescending<SourceGroupSummary> { it.channelCount }.thenBy { it.groupName.lowercase(Locale.US) })
        }
    }

    private suspend fun deduplicateLocked() {
        val sources = db.playlistSourceDao().getEnabled().associateBy { it.id }
        val preferredIds = HashSet<String>(db.favoriteDao().getAllIds())
        for (pref in db.channelPrefDao().getAll()) {
            if (!pref.isDefault()) preferredIds.add(pref.channelId)
        }
        val rows = db.channelDao().getDedupRowsForEnabledSources()
        val changes = SmartChannelMapper.computeDeduplicationRowDiffs(rows, sources, preferredIds)
        if (changes.isNotEmpty()) db.channelDao().updateVisibilityPairs(changes)
        catalogPublications.update { it + 1 }
    }

    private suspend fun collectUserReferencedIds(): Set<String> {
        val ids = HashSet<String>()
        ids.addAll(db.favoriteDao().getAllIds())
        db.recentChannelDao().getRecents(1000).forEach { ids.add(it.channelId) }
        db.channelPrefDao().getAll().forEach { pref ->
            ids.add(pref.channelId)
            pref.backupChannelId?.takeIf { it.isNotEmpty() }?.let(ids::add)
        }
        db.reminderDao().getAll().forEach { if (it.channelId.isNotEmpty()) ids.add(it.channelId) }
        db.playbackProgressDao().getAllWithChannelId().forEach { it.channelId?.takeIf(String::isNotEmpty)?.let(ids::add) }
        db.autoDvrRuleDao().getAll().forEach { it.channelId?.takeIf(String::isNotEmpty)?.let(ids::add) }
        for (preset in db.multiViewPresetDao().getAll()) {
            runCatching { kotlinx.serialization.json.Json.decodeFromString<List<String>>(preset.channelIdsJson) }
                .getOrNull()
                ?.forEach { if (it.isNotEmpty()) ids.add(it) }
        }
        return ids
    }

    private suspend fun remapChannelIdsLocked(oldToNew: Map<String, String>) {
        if (oldToNew.isEmpty()) return
        val favs = db.favoriteDao().getAll()
        val favRemapped = favs.filter { it.channelId in oldToNew }
        if (favRemapped.isNotEmpty()) {
            db.favoriteDao().deleteByIds(favRemapped.map { it.channelId })
            db.favoriteDao().upsertAll(favRemapped.map { it.copy(channelId = oldToNew.getValue(it.channelId)) })
        }

        val recents = db.recentChannelDao().getRecents(1000)
        val recRemapped = recents.filter { it.channelId in oldToNew }
        if (recRemapped.isNotEmpty()) {
            db.recentChannelDao().deleteByIds(recRemapped.map { it.channelId })
            db.recentChannelDao().upsertAll(recRemapped.map { it.copy(channelId = oldToNew.getValue(it.channelId)) })
        }

        val prefs = db.channelPrefDao().getAll()
        val existingPrefIds = prefs.mapTo(HashSet()) { it.channelId }
        val prefsToDelete = ArrayList<String>()
        val prefsToUpsert = ArrayList<com.dialbird.app.data.db.ChannelPrefEntity>()
        for (pref in prefs) {
            val nextId = oldToNew[pref.channelId]
            val nextBackup = pref.backupChannelId?.let { oldToNew[it] ?: it }
            if (nextId != null || nextBackup != pref.backupChannelId) {
                val targetId = nextId ?: pref.channelId
                if (nextId != null) prefsToDelete.add(pref.channelId)
                // Preserve an explicit preference already written for the target ID if both existed.
                if (nextId == null || targetId !in existingPrefIds) {
                    prefsToUpsert.add(pref.copy(channelId = targetId, backupChannelId = nextBackup))
                }
            }
        }
        if (prefsToDelete.isNotEmpty()) db.channelPrefDao().deleteByIds(prefsToDelete)
        if (prefsToUpsert.isNotEmpty()) db.channelPrefDao().upsertAll(prefsToUpsert)

        val remUpdates = db.reminderDao().getAll().mapNotNull { rem ->
            val nextId = oldToNew[rem.channelId] ?: return@mapNotNull null
            rem.copy(channelId = nextId)
        }
        if (remUpdates.isNotEmpty()) db.reminderDao().upsertAll(remUpdates)

        val progUpdates = db.playbackProgressDao().getAllWithChannelId().mapNotNull { prog ->
            val chId = prog.channelId ?: return@mapNotNull null
            val nextId = oldToNew[chId] ?: return@mapNotNull null
            prog.copy(channelId = nextId)
        }
        if (progUpdates.isNotEmpty()) db.playbackProgressDao().upsertAll(progUpdates)

        val ruleUpdates = db.autoDvrRuleDao().getAll().mapNotNull { rule ->
            val chId = rule.channelId ?: return@mapNotNull null
            val nextId = oldToNew[chId] ?: return@mapNotNull null
            rule.copy(channelId = nextId)
        }
        if (ruleUpdates.isNotEmpty()) db.autoDvrRuleDao().upsertAll(ruleUpdates)

        val presetUpdates = db.multiViewPresetDao().getAll().mapNotNull { preset ->
            val list = runCatching { kotlinx.serialization.json.Json.decodeFromString<List<String>>(preset.channelIdsJson) }.getOrNull()
                ?: return@mapNotNull null
            val updated = list.map { oldToNew[it] ?: it }
            if (updated == list) null else preset.copy(
                channelIdsJson = org.json.JSONArray(updated).toString(),
            )
        }
        if (presetUpdates.isNotEmpty()) db.multiViewPresetDao().upsertAll(presetUpdates)
    }

    suspend fun reclassifyLocalChannelsForMarkets(marketPrefs: UserMarketPrefs) = globalSyncMutex.withLock {
        withContext(Dispatchers.IO) {
            db.withTransaction {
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
                playlistError = msg(R.string.err_sync_creds_unlock_retry, "Credential storage unavailable. Try again after unlocking the device."),
            )
        }
        val ua = StreamUrlResolver.sanitizeHeaderValue(
            source.userAgent.ifBlank { globalDefaultUserAgent },
        ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val nowSec = System.currentTimeMillis() / 1000L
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
                    throw IOException(msg(R.string.err_sync_invalid_playlist, "Invalid playlist. Existing catalog retained."))
                }
            }
            fun mapChannel(candidate: MappedChannelCandidate): ChannelEntity? {
                rawCount++
                if (!SourceGroupFilter.shouldInclude(candidate.rawGroup, allowedGroupKeys)) return null
                val row = primaryMapper(candidate)
                return row ?: if (!sawVisible && source.classificationMode != ClassificationMode.CURATED_PASSTHROUGH.name)
                    originalMapper(candidate)?.copy(visibility = "import_fallback") else null
            }
            fun finishGroups(visible: Int): Int {
                if (visible > 0) {
                    db.channelDao().discardFallback(stagingId)
                    return visible
                }
                val count = db.channelDao().keepOriginalGroups(stagingId)
                // Only treat zero-channel outcomes as a sync warning; graceful fallback to original groups is informational, not an error.
                fallbackNotice = when {
                    count > 0 -> ""
                    rawCount > 0 -> pluralMsg(R.plurals.source_read_entries_none_shown, rawCount, "Read $rawCount live entries. None could be shown.")
                    else -> ""
                }
                return count
            }
            val authenticated: (XtreamAccountInfo) -> Unit = { account ->
                val allowed = account.maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                db.playlistSourceDao().saveVerifiedLimit(source.id, allowed, minOf(configuredMax, allowed))
            }

            when (sType) {
                SourceType.XTREAM -> {
                    db.channelDao().deleteBySourceSync(stagingId)
                    val batch = ArrayList<ChannelEntity>(500)
                    val seenIds = HashSet<String>()
                    var vis = 0
                    fun acceptXtreamCandidate(cand: MappedChannelCandidate) {
                        val ent = mapChannel(cand)
                        if (ent != null && seenIds.add(ent.channelId)) {
                            if (ent.visibility == "visible") {
                                sawVisible = true
                                vis++
                            }
                            // Use disjoint __stg__ PK prefix so staging never overwrites live rows on mid-sync failure
                            batch.add(ent.copy(channelId = "__stg__${ent.channelId}", sourceId = stagingId))
                            if (batch.size >= 500) {
                                db.channelDao().insertBatchSync(batch)
                                batch.clear()
                            }
                        }
                    }
                    val fetchStats = try {
                        xtreamClient.fetchXtreamSourceStreaming(
                            sourceId = source.id,
                            secrets = secrets,
                            userAgent = ua,
                            includeSportsReplayVod = source.includeSportsReplayVod,
                            useBackupDns = false,
                            onAuthenticated = authenticated,
                            onLiveCandidate = ::acceptXtreamCandidate,
                        )
                    } catch (primaryErr: Exception) {
                        if (primaryErr is CancellationException) throw primaryErr
                        if (secrets.xtreamBackupBaseUrl.isNotBlank()) {
                            batch.clear()
                            seenIds.clear()
                            vis = 0
                            sawVisible = false
                            rawCount = 0
                            db.channelDao().deleteBySourceSync(stagingId)
                            xtreamClient.fetchXtreamSourceStreaming(
                                sourceId = source.id,
                                secrets = secrets,
                                userAgent = ua,
                                includeSportsReplayVod = source.includeSportsReplayVod,
                                useBackupDns = true,
                                onAuthenticated = authenticated,
                                onLiveCandidate = ::acceptXtreamCandidate,
                            )
                        } else {
                            throw primaryErr
                        }
                    }
                    if (batch.isNotEmpty()) {
                        db.channelDao().insertBatchSync(batch)
                        batch.clear()
                    }
                    guardEmptyCatalogOverwrite()
                    vis = finishGroups(vis)
                    val xtreamRemap = if (resolvedPrevSourceCount > 0) {
                        val refIds = collectUserReferencedIds()
                        if (refIds.isEmpty()) emptyMap() else {
                            val oldRows = db.channelDao().getByIds(refIds.toList()).filter { it.sourceId == source.id && it.channelId !in seenIds }
                            buildMap {
                                for (old in oldRows) {
                                    val candidateNewId = SmartChannelMapper.makeDeterministicChannelId(source.id, old.streamRef)
                                    if (candidateNewId in seenIds && candidateNewId != old.channelId) {
                                        put(old.channelId, candidateNewId)
                                    }
                                }
                            }
                        }
                    } else {
                        emptyMap()
                    }
                    db.withTransaction {
                        db.channelDao().commitStagingChannels(stagingId, source.id)
                        remapChannelIdsLocked(xtreamRemap)
                    }
                    val latestXtreamSecrets = secretProvider.getSecrets(source.id)
                    if (latestXtreamSecrets.configuredMaxConnections == null) {
                        secretProvider.setSecrets(source.id, latestXtreamSecrets.copy(configuredMaxConnections = configuredMax))
                    }
                    effectiveMaxConn = minOf(configuredMax, fetchStats.accountInfo.maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT))
                    accountExpiry = fetchStats.accountInfo.expiryEpochSec
                    newServerTz = fetchStats.accountInfo.serverTimezone
                    visibleCount = vis
                    if (fetchStats.replayRefreshFailed) {
                        replayWarning = msg(R.string.err_sync_replay_incomplete, "Replay refresh incomplete. Existing replays retained.")
                    } else db.sportsReplayDao().replaceSourceReplays(source.id, fetchStats.sportsReplays)
                }

                SourceType.STALKER -> {
                    val stalkerKeyRotated = secrets.streamStorageKey.isBlank()
                    val secured = if (stalkerKeyRotated) {
                        secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
                    } else secrets
                    val cipher = StreamFieldCipher(secured.streamStorageKey)
                    val portal = StalkerPortal(secured, ua, httpClient.client).connect()
                    val batch = ArrayList<ChannelEntity>(500)
                    val epgIds = mutableMapOf<String, String>()
                    val seen = HashSet<String>()
                    db.channelDao().deleteBySourceSync(stagingId)
                    visibleCount = 0
                    portal.channels { candidate, command ->
                        SyncRequests.checkActive()
                        val channel = mapChannel(candidate)
                        if (channel != null && seen.add(channel.channelId)) {
                            epgIds[candidate.streamRef.removePrefix("stalker:")] = channel.tvgId
                            if (channel.visibility == "visible") {
                                sawVisible = true
                                visibleCount++
                            }
                            batch += channel.copy(channelId = "__stg__${channel.channelId}", sourceId = stagingId,
                                streamRef = cipher.seal(command))
                            if (batch.size == 500) {
                                db.channelDao().insertBatchSync(batch)
                                batch.clear()
                            }
                        }
                    }
                    if (batch.isNotEmpty()) db.channelDao().insertBatchSync(batch)
                    guardEmptyCatalogOverwrite()
                    visibleCount = finishGroups(visibleCount)
                    // Stage 2: Durably persist streamStorageKey BEFORE committing live rows so published
                    // sealed rows can never outlive an unpersisted key, while failed fetches never mutate Keystore.
                    if (stalkerKeyRotated || secretProvider.getSecrets(source.id).streamStorageKey != secured.streamStorageKey) {
                        val latestStalkerPreCommit = secretProvider.getSecrets(source.id)
                        secretProvider.setSecrets(source.id, latestStalkerPreCommit.copy(streamStorageKey = secured.streamStorageKey))
                        if (secretProvider.getSecrets(source.id).streamStorageKey != secured.streamStorageKey) {
                            throw IOException("Could not persist stream encryption key")
                        }
                    }
                    db.channelDao().commitStagingChannels(stagingId, source.id)
                    try {
                        val replays = if (source.includeSportsReplayVod) portal.sportsReplays(source.id, cipher::seal) else emptyList()
                        db.sportsReplayDao().replaceSourceReplays(source.id, replays)
                    } catch (e: IOException) {
                        replayWarning = msg(R.string.err_sync_portal_replays_unavailable, "Portal replay catalog unavailable. Existing sports replays retained.")
                    }
                    if (secured.epgUrl.isBlank()) {
                        try {
                            val programs = portal.guide(stagingId, epgIds)
                            if (programs.isNotEmpty()) {
                                db.withTransaction {
                                    db.epgProgramDao().deleteBySource(stagingId)
                                    programs.chunked(500).forEach { db.epgProgramDao().insertBatch(it) }
                                    db.epgProgramDao().commitStagingPrograms(stagingId, source.id)
                                }
                                guidePublications.update { it + 1 }
                                inlineGuideOutcome = EpgSyncOutcome(
                                    keptCount = programs.size,
                                    etag = source.epgEtag,
                                    lastModified = source.epgLastModified,
                                    parsedRawCount = programs.size,
                                    epgConfigured = true,
                                )
                            } else {
                                inlineGuideOutcome = EpgSyncOutcome(
                                    keptCount = db.epgProgramDao().countForSource(source.id),
                                    etag = source.epgEtag,
                                    lastModified = source.epgLastModified,
                                    parsedRawCount = 0,
                                    epgConfigured = true,
                                    emptyFeedReturned = true,
                                )
                            }
                        } catch (e: IOException) {
                            val guideErr = msg(R.string.err_sync_portal_guide_unavailable, "Portal guide unavailable. You can add an XMLTV URL.")
                            replayWarning = listOf(replayWarning, guideErr)
                                .filter { it.isNotBlank() }
                                .joinToString(" ")
                            inlineGuideOutcome = EpgSyncOutcome(
                                keptCount = db.epgProgramDao().countForSource(source.id),
                                etag = source.epgEtag,
                                lastModified = source.epgLastModified,
                                epgConfigured = true,
                                errorMessage = guideErr,
                            )
                        }
                    }
                }

                SourceType.M3U_PLAYLIST -> {
                    val url = secrets.playlistUrl.trim()
                    require(url.isNotEmpty()) { msg(R.string.err_sync_playlist_url_blank, "Playlist URL is blank") }
                    val hasExistingChannels = resolvedPrevSourceCount > 0
                    val keyRotated = secrets.streamStorageKey.isBlank()
                    val storedSecrets = if (keyRotated) {
                        secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
                    } else secrets
                    val allowLanM3u = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, storedSecrets)
                    val cipher = StreamFieldCipher(storedSecrets.streamStorageKey)
                    val tokenContext = StreamUrlResolver.buildRedactionContext(source.id, storedSecrets)
                    suspend fun parse(stream: InputStream): Pair<M3uStreamStats, Int> {
                        val storage = M3uChannelStorage(db.channelDao().storedIdentities(source.id), storedSecrets)
                        db.channelDao().deleteBySourceSync(stagingId)
                        val batch = ArrayList<ChannelEntity>(500)
                        val seenIds = HashSet<String>()
                        var visible = 0
                        val stats = M3uStreamParser.parseStreaming(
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
                                batch.add(row.copy(channelId = "__stg__${row.channelId}", sourceId = stagingId))
                                if (batch.size >= 500) {
                                    db.channelDao().insertBatchSync(batch)
                                    batch.clear()
                                }
                            }
                        }
                        if (stats.truncated) throw IOException(msg(R.string.err_sync_playlist_catalog_limit, "Playlist exceeds the catalog limit. Existing channels retained."))
                        if (batch.isNotEmpty()) db.channelDao().insertBatchSync(batch)
                        return stats to finishGroups(visible)
                    }
                    val result = if (url.startsWith("content://")) {
                        val resolver = contentResolver ?: throw IOException(msg(R.string.err_sync_local_doc_unavailable, "Local document access unavailable"))
                        val uri = Uri.parse(url)
                        require(resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) {
                            msg(R.string.err_sync_select_doc_again, "Select the playlist document again to grant read access")
                        }
                        newPlaylistEtag = ""
                        newPlaylistLastMod = ""
                        resolver.openInputStream(uri)?.use { parse(it) } ?: throw IOException(msg(R.string.err_sync_playlist_doc_unavailable, "Playlist document unavailable"))
                    } else {
                        // Legacy, key-rotated, or undecryptable rows (channels or replays) must be re-read and re-encrypted even if ETag is unchanged.
                        val sampleRef = if (hasExistingChannels && !keyRotated) db.channelDao().sampleSealedStreamRef(source.id) else null
                        val keyMatchesRows = sampleRef == null || runCatching { StreamFieldCipher.open(sampleRef, storedSecrets) }.isSuccess
                        val sampleReplayRef = if (hasExistingChannels && !keyRotated && keyMatchesRows) {
                            db.sportsReplayDao().sampleSealedStreamRef(source.id)
                        } else {
                            null
                        }
                        val replaysKeyMatch = sampleReplayRef == null || runCatching { StreamFieldCipher.open(sampleReplayRef, storedSecrets) }.isSuccess
                        val canUseCache = hasExistingChannels && !keyRotated && keyMatchesRows && replaysKeyMatch &&
                            !db.channelDao().needsStreamProtection(source.id) &&
                            !db.sportsReplayDao().needsStreamProtection(source.id)
                        when (val response = httpClient.openStreamConditional(url, ua,
                            StreamUrlResolver.safeCustomHeadersForUrl(url, storedSecrets),
                            etag = if (canUseCache) source.playlistEtag else "",
                            lastModified = if (canUseCache) source.playlistLastModified else "",
                            longGuideImport = true,
                            allowPrivateLan = allowLanM3u)) {
                            ConditionalHttpResult.NotModified -> null
                            is ConditionalHttpResult.Modified -> {
                                newPlaylistEtag = response.etag
                                newPlaylistLastMod = response.lastModified
                                response.response.use { parse(it.body?.byteStream() ?: throw IOException(msg(R.string.err_sync_empty_playlist, "Empty playlist response"))) }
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
                        if (stats.insecureLiveEntries > 0) replayWarning = pluralMsg(
                            R.plurals.source_insecure_live_entries,
                            stats.insecureLiveEntries,
                            "Playback requires HTTPS for ${stats.insecureLiveEntries} credentialed channel addresses. Ask your provider for secure stream URLs.",
                        )
                        if ((stats.parsedCount == 0 && stats.discoveredReplays.isEmpty() && !stats.validHeader) ||
                            (hasExistingChannels && stats.parsedCount == 0 && stats.discoveredReplays.isEmpty())
                        )
                            throw IOException(msg(R.string.err_sync_invalid_playlist, "Invalid playlist. Existing catalog retained."))
                        val replays = stats.discoveredReplays.map { it.copy(streamRef = cipher.seal(it.streamRef)) }
                        // Stage 2: Durably persist streamStorageKey BEFORE atomic Room commit so published
                        // sealed rows never reference a lost key (while failed fetches/parses never mutate Keystore).
                        val latestM3uPreCommit = secretProvider.getSecrets(source.id)
                        if (keyRotated || latestM3uPreCommit.streamStorageKey != storedSecrets.streamStorageKey) {
                            secretProvider.setSecrets(
                                source.id,
                                latestM3uPreCommit.copy(streamStorageKey = storedSecrets.streamStorageKey),
                            )
                            if (secretProvider.getSecrets(source.id).streamStorageKey != storedSecrets.streamStorageKey) {
                                throw IOException("Could not persist stream encryption key")
                            }
                        }
                        db.withTransaction {
                            db.channelDao().commitStagingChannels(stagingId, source.id)
                            db.sportsReplayDao().replaceSourceReplays(source.id, replays)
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
                }

                SourceType.DISPATCHARR -> {
                    // Dispatcharr is the single source of truth: no group filter, no smart mapper, no fallback.
                    val cfg = DispatcharrConfig.fromSecrets(secrets)
                        ?: throw IOException(
                            msg(R.string.err_sync_dispatcharr_url_invalid, "The Dispatcharr server address is missing or invalid. Edit the source."),
                        )
                    val hasExistingChannels = resolvedPrevSourceCount > 0
                    val keyRotated = secrets.streamStorageKey.isBlank()
                    val storedSecrets = if (keyRotated) {
                        secrets.copy(streamStorageKey = StreamFieldCipher.newKey())
                    } else secrets
                    val allowLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.DISPATCHARR, storedSecrets)
                    val cipher = StreamFieldCipher(storedSecrets.streamStorageKey)
                    val tokenContext = StreamUrlResolver.buildRedactionContext(source.id, storedSecrets)
                    val discover = try {
                        dispatcharrClient.fetchDiscover(cfg, ua)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Exception) {
                        null
                    }
                    val bytes = prefetchedDispatcharrPlaylist ?: dispatcharrClient.fetchPlaylistBytes(cfg, ua)
                    val fp = DispatcharrIngest.fingerprint(cfg, bytes)
                    val sampleRef = if (hasExistingChannels && !keyRotated) db.channelDao().sampleSealedStreamRef(source.id) else null
                    val keyMatchesRows = sampleRef == null || runCatching { StreamFieldCipher.open(sampleRef, storedSecrets) }.isSuccess
                    val canUseCache = hasExistingChannels && !keyRotated && keyMatchesRows &&
                        fp == source.playlistEtag && !db.channelDao().needsStreamProtection(source.id)
                    if (canUseCache) {
                        freshCatalog = false
                    } else {
                        db.channelDao().deleteBySourceSync(stagingId)
                        val batch = ArrayList<ChannelEntity>(500)
                        val seenIds = HashSet<String>()
                        val newIdByTvgLower = HashMap<String, String>()
                        val newIdByNum = HashMap<Int, String?>()
                        var vis = 0
                        val stats = DispatcharrIngest.parsePlaylist(
                            stream = java.io.ByteArrayInputStream(bytes),
                            cfg = cfg,
                            redactionCtx = tokenContext,
                            allowPrivateLan = allowLan,
                        ) { cand ->
                            SyncRequests.checkActive()
                            rawCount++
                            val ent = SmartChannelMapper.mapDispatcharrCandidate(source, cand)
                            if (seenIds.add(ent.channelId)) {
                                if (!ent.tvgIdLower.startsWith("dialbird-name:")) {
                                    newIdByTvgLower.putIfAbsent(ent.tvgIdLower, ent.channelId)
                                }
                                ent.channelNumber?.let { num ->
                                    if (newIdByNum.containsKey(num)) newIdByNum[num] = null else newIdByNum[num] = ent.channelId
                                }
                                sawVisible = true
                                vis++
                                batch.add(
                                    ent.copy(
                                        channelId = "__stg__${ent.channelId}",
                                        sourceId = stagingId,
                                        streamRef = cipher.seal(ent.streamRef),
                                        streamReferer = cipher.seal(ent.streamReferer),
                                    ),
                                )
                                if (batch.size >= 500) {
                                    db.channelDao().insertBatchSync(batch)
                                    batch.clear()
                                }
                            }
                        }
                        if (stats.truncated) {
                            throw IOException(msg(R.string.err_sync_playlist_catalog_limit, "Playlist exceeds the catalog limit. Existing channels retained."))
                        }
                        if (batch.isNotEmpty()) {
                            db.channelDao().insertBatchSync(batch)
                            batch.clear()
                        }
                        val emptyValidDispatcharrExport = stats.isGenuinelyEmptyValidExport
                        if (!emptyValidDispatcharrExport &&
                            ((stats.parsedCount == 0 && !stats.validHeader) || (hasExistingChannels && stats.parsedCount == 0))
                        ) {
                            throw IOException(msg(R.string.err_sync_invalid_playlist, "Invalid playlist. Existing catalog retained."))
                        }
                        if (!emptyValidDispatcharrExport) {
                            guardEmptyCatalogOverwrite()
                        }
                        // Durably persist streamStorageKey BEFORE committing sealed rows (same contract as M3U).
                        val latestPreCommit = secretProvider.getSecrets(source.id)
                        if (keyRotated || latestPreCommit.streamStorageKey != storedSecrets.streamStorageKey) {
                            secretProvider.setSecrets(
                                source.id,
                                latestPreCommit.copy(streamStorageKey = storedSecrets.streamStorageKey),
                            )
                            if (secretProvider.getSecrets(source.id).streamStorageKey != storedSecrets.streamStorageKey) {
                                throw IOException("Could not persist stream encryption key")
                            }
                        }
                        // Keep favorites/prefs when a channel's identity changes (e.g. auth mode switch) by
                        // re-pointing them via tvg-id (Dispatcharr default: the channel number) or number.
                        val dspRemap = if (hasExistingChannels) {
                            val refIds = collectUserReferencedIds()
                            if (refIds.isEmpty()) emptyMap() else {
                                val oldRows = db.channelDao().getByIds(refIds.toList())
                                    .filter { it.sourceId == source.id && it.channelId !in seenIds }
                                buildMap {
                                    for (old in oldRows) {
                                        val candidateNewId = newIdByTvgLower[old.tvgIdLower]
                                            ?: old.channelNumber?.let { newIdByNum[it] }
                                        if (candidateNewId != null && candidateNewId in seenIds && candidateNewId != old.channelId) {
                                            put(old.channelId, candidateNewId)
                                        }
                                    }
                                }
                            }
                        } else {
                            emptyMap()
                        }
                        db.withTransaction {
                            db.channelDao().commitStagingChannels(stagingId, source.id)
                            remapChannelIdsLocked(dspRemap)
                            db.sportsReplayDao().replaceSourceReplays(source.id, emptyList())
                        }
                        visibleCount = vis
                    }
                    newPlaylistEtag = fp
                    newPlaylistLastMod = ""
                    // Budget = min(user override, Dispatcharr TunerCount), device-clamped. configuredMaxConnections is
                    // never written back for DISPATCHARR: null means "Auto (from Dispatcharr)". TunerCount is an
                    // aggregate over all provider profiles; above the device limit it says nothing about real
                    // capacity, so Auto stays conservative and no "verified" limit is shown for it.
                    val rawTuner = discover?.tunerCount
                    effectiveMaxConn = DispatcharrConnectionBudget.effective(secrets.configuredMaxConnections, rawTuner, source.maxConnections)
                    val usableTuner = DispatcharrConnectionBudget.usableTunerCount(rawTuner)
                    if (usableTuner != null) {
                        db.playlistSourceDao().saveVerifiedLimit(source.id, usableTuner, effectiveMaxConn)
                    } else if (rawTuner != null) {
                        db.playlistSourceDao().clearVerifiedLimit(source.id, effectiveMaxConn)
                    }
                }

                SourceType.HDHOMERUN -> {
                    val host = hdHomeRunClient.normalizeBase(secrets.hdhomerunHost)
                    require(host.isNotEmpty() && hdHomeRunClient.isValidLanBase(host)) {
                        "HDHomeRun host must be a private LAN IP address or local hostname."
                    }
                    val lineup = hdHomeRunClient.fetchLineup(host, ua)
                    val batch = ArrayList<ChannelEntity>(128)
                    val seenIds = HashSet<String>()
                    val newIdByTvgLower = HashMap<String, String>()
                    val newIdByNum = HashMap<Int, String?>()
                    db.channelDao().deleteBySourceSync(stagingId)
                    var vis = 0
                    for (cand in lineup.candidates) {
                        SyncRequests.checkActive()
                        val ent = mapChannel(cand)
                        if (ent != null && seenIds.add(ent.channelId)) {
                            if (ent.tvgIdLower.isNotEmpty() && !ent.tvgIdLower.startsWith("dialbird-name:")) {
                                newIdByTvgLower.putIfAbsent(ent.tvgIdLower, ent.channelId)
                            }
                            ent.channelNumber?.let { num ->
                                if (newIdByNum.containsKey(num)) newIdByNum[num] = null else newIdByNum[num] = ent.channelId
                            }
                            if (ent.visibility == "visible") {
                                sawVisible = true
                                vis++
                            }
                            batch.add(ent.copy(channelId = "__stg__${ent.channelId}", sourceId = stagingId))
                            if (batch.size >= 500) {
                                db.channelDao().insertBatchSync(ArrayList(batch))
                                batch.clear()
                            }
                        }
                    }
                    if (batch.isNotEmpty()) {
                        db.channelDao().insertBatchSync(batch)
                        batch.clear()
                    }
                    guardEmptyCatalogOverwrite()
                    vis = finishGroups(vis)
                    val hdhrRemap = if (resolvedPrevSourceCount > 0) {
                        val refIds = collectUserReferencedIds()
                        if (refIds.isEmpty()) emptyMap() else {
                            val oldRows = db.channelDao().getByIds(refIds.toList()).filter { it.sourceId == source.id && it.channelId !in seenIds }
                            buildMap {
                                for (old in oldRows) {
                                    val candidateNewId = newIdByTvgLower[old.tvgIdLower]
                                        ?: old.channelNumber?.let { newIdByNum[it] }
                                    if (candidateNewId != null && candidateNewId in seenIds && candidateNewId != old.channelId) {
                                        put(old.channelId, candidateNewId)
                                    }
                                }
                            }
                        }
                    } else {
                        emptyMap()
                    }
                    db.withTransaction {
                        db.channelDao().commitStagingChannels(stagingId, source.id)
                        remapChannelIdsLocked(hdhrRemap)
                    }
                    val tunerLimit = lineup.info.tunerCount.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                    db.playlistSourceDao().saveVerifiedLimit(source.id, tunerLimit, minOf(configuredMax, tunerLimit))
                    effectiveMaxConn = minOf(configuredMax, tunerLimit)
                    visibleCount = vis
                    db.sportsReplayDao().replaceSourceReplays(source.id, emptyList())
                }
            }

            if (freshCatalog) db.playlistSourceDao().saveReadCount(source.id, rawCount)
            val savedReplayCount = db.sportsReplayDao().countReplaysForSource(source.id)
            if (freshCatalog && visibleCount == 0 && savedReplayCount == 0 && fallbackNotice.isEmpty()) {
                fallbackNotice = msg(R.string.err_sync_no_live_channels, "No live channels in this source.")
            }
            guideHealthStore?.recordPlaylistSync(
                sourceId = source.id,
                sourceName = source.name,
                syncEpochSec = System.currentTimeMillis() / 1000L,
            )
            val updatedSrc = source.copy(
                maxConnections = effectiveMaxConn,
                accountExpiryEpochSec = accountExpiry,
                playlistEtag = newPlaylistEtag,
                playlistLastModified = newPlaylistLastMod,
                serverTimezone = newServerTz,
            )
            PlaylistSyncInternalResult(
                updatedSource = updatedSrc,
                channelCount = visibleCount,
                discoveredEpgUrls = discoveredEpgUrls,
                replayWarning = listOf(fallbackNotice, replayWarning).filter(String::isNotBlank).joinToString(" "),
                inlineGuideOutcome = inlineGuideOutcome,
            )
        }.getOrElse { exc ->
            runCatching { db.channelDao().deleteBySourceSync(stagingId) }
            if (exc is CancellationException) throw exc
            SyncRequests.checkActive()
            val safeErr = providerError(exc, secrets)
            PlaylistSyncInternalResult(updatedSource = source, playlistError = safeErr)
        }
    }

    // A 304 describes the provider's complete document. The locally cached subset also depends
    // on import filters and the rolling time window, even when the provider's ETag is unchanged.
    private fun guideAliases(channels: List<ChannelGuideAliasRow>): Map<String, String> {
        val aliases = hashMapOf<String, String>()
        val ambiguous = hashSetOf<String>()
        fun recordAlias(label: String, tvgIdLower: String) {
            val name = SmartChannelMapper.normalizeSearchBlob(label)
            if (name.isEmpty()) return
            val previous = aliases.putIfAbsent(name, tvgIdLower)
            if (previous != null && previous != tvgIdLower) ambiguous.add(name)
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

    private fun guideFallbackTargets(channels: List<ChannelGuideAliasRow>): List<XmltvFallbackTarget> {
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

    private fun readExtraEpgScope(id: String): String {
        val ctx = context ?: return extraEpgScopesFallback[id].orEmpty()
        return runCatching {
            ctx.getSharedPreferences(EXTRA_EPG_SCOPE_PREFS, Context.MODE_PRIVATE).getString(id, "").orEmpty()
        }.getOrDefault("")
    }

    private fun saveExtraEpgScope(id: String, scope: String) {
        extraEpgScopesFallback[id] = scope
        val ctx = context ?: return
        runCatching {
            ctx.getSharedPreferences(EXTRA_EPG_SCOPE_PREFS, Context.MODE_PRIVATE).edit().putString(id, scope).apply()
        }
    }

    private fun epgScope(
        url: String,
        day: Long,
        catchupDays: Int,
        ids: Set<String>,
        displayNameToTvgLower: Map<String, String>,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(s: String) { digest.update(s.toByteArray(Charsets.UTF_8)); digest.update(0.toByte()) }
        add("v2-fallback")
        add(url)
        add(day.toString())
        add(catchupDays.toString())
        ids.sorted().forEach(::add)
        displayNameToTvgLower.toSortedMap().forEach { (name, id) -> add(name); add(id) }
        fallbackTargets
            .sortedBy { it.tvgIdLower }
            .forEach { t -> add(t.tvgIdLower); add(t.title); add(t.tvgName); add(t.rawGroup) }
        return java.util.Base64.getEncoder().encodeToString(digest.digest())
    }

    private data class EpgSyncOutcome(
        val keptCount: Int,
        val etag: String,
        val lastModified: String,
        val errorMessage: String = "",
        val parsedRawCount: Int = 0,
        val unmatchedChannelCount: Int = 0,
        val epgConfigured: Boolean = false,
        val emptyFeedReturned: Boolean = false,
    )

    private suspend fun syncEpgForSourceLocked(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        epgUrls: List<String>,
        ua: String,
        activeTvgIdsLower: Set<String>,
        displayNameToTvgIdLower: Map<String, String>,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        maxCatchupDays: Int,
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

        val nowSec = System.currentTimeMillis() / 1000L
        val winStart = nowSec - (maxCatchupDays.coerceAtLeast(1) * 86_400L) - 14L * 3600L
        val winEnd = nowSec + 48L * 3600L + 14L * 3600L
        val stagingId = "${source.id}__staging"
        val feedStagingId = "${source.id}__staging_feed"

        return runCatching {
            val singleFeed = epgUrls.size == 1
            val scope = if (singleFeed) epgScope(epgUrls.single(), nowSec / 86_400L, maxCatchupDays,
                activeTvgIdsLower, displayNameToTvgLower = displayNameToTvgIdLower, fallbackTargets = fallbackTargets) else ""
            val reuseValidators = singleFeed && existingCount > 0 && scope == secrets.epgCacheScope
            var latestEtag = source.epgEtag
            var latestLastMod = source.epgLastModified
            var totalKept = 0
            var totalParsedRaw = 0
            var totalUnmatchedChannel = 0
            var emptyXmltvFeedCount = 0
            var anyModified = false
            var anyFeedSucceeded = false
            val feedErrors = mutableListOf<String>()

            val baseSourceAllowsLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.fromString(source.sourceType), secrets)
            db.epgProgramDao().deleteBySourceSync(stagingId)
            db.epgProgramDao().deleteBySourceSync(feedStagingId)
            for (epgUrl in epgUrls) {
                val epgAllowsLan = baseSourceAllowsLan ||
                    StreamUrlResolver.isPrivateLanHostString(epgUrl.trim().toHttpUrlOrNull()?.host.orEmpty())
                val feedRes = runCatching {
                    val headers = StreamUrlResolver.safeCustomHeadersForUrl(epgUrl, secrets)
                    var usedBackup = false
                    val condRes = try {
                        httpClient.openStreamConditional(
                            url = epgUrl,
                            userAgent = ua,
                            headers = headers,
                            etag = if (reuseValidators) source.epgEtag else "",
                            lastModified = if (reuseValidators) source.epgLastModified else "",
                            longGuideImport = true,
                            allowPrivateLan = epgAllowsLan,
                        )
                    } catch (primaryErr: Exception) {
                        if (primaryErr is CancellationException) throw primaryErr
                        if (SourceType.fromString(source.sourceType) == SourceType.XTREAM && secrets.xtreamBackupBaseUrl.isNotBlank()) {
                            usedBackup = true
                            val backupEpgUrl = StreamUrlResolver.resolveEffectiveEpgUrl(source, secrets, useBackupDns = true)
                            val backupEpgAllowsLan = baseSourceAllowsLan ||
                                StreamUrlResolver.isPrivateLanHostString(backupEpgUrl.trim().toHttpUrlOrNull()?.host.orEmpty())
                            httpClient.openStreamConditional(
                                url = backupEpgUrl,
                                userAgent = ua,
                                headers = StreamUrlResolver.safeCustomHeadersForUrl(backupEpgUrl, secrets),
                                etag = "",
                                lastModified = "",
                                longGuideImport = true,
                                allowPrivateLan = backupEpgAllowsLan,
                            )
                        } else {
                            throw primaryErr
                        }
                    }

                    when (condRes) {
                        ConditionalHttpResult.NotModified -> {
                            anyFeedSucceeded = true
                        }
                        is ConditionalHttpResult.Modified -> {
                            // Stage each feed in isolation so truncated downloads never contaminate shared stagingId.
                            db.epgProgramDao().deleteBySourceSync(feedStagingId)
                            val stats = condRes.response.use { resp ->
                                val bodyStream = resp.body?.byteStream() ?: error(msg(R.string.err_sync_empty_xmltv_response, "Empty XMLTV response"))
                                XmltvStreamParser.parseAndStreamBatches(
                                    rawStream = bodyStream,
                                    sourceId = feedStagingId,
                                    activeTvgIdsLower = activeTvgIdsLower,
                                    windowStartEpochSec = winStart,
                                    windowEndEpochSec = winEnd,
                                    epgOffsetMinutes = 0, // Applied dynamically so offset tweaks don't need re-download
                                    displayNameToTvgIdLower = displayNameToTvgIdLower,
                                    batchSize = 500,
                                    fallbackCharset = resp.body?.contentType()?.charset(null),
                                    fallbackTargets = fallbackTargets,
                                ) { batch ->
                                    db.epgProgramDao().insertBatchSync(batch)
                                }
                            }
                            if (stats.programsKept > 0) {
                                db.epgProgramDao().promoteStagingProgramsSync(feedStagingId, stagingId)
                            } else {
                                db.epgProgramDao().deleteBySourceSync(feedStagingId)
                            }
                            anyFeedSucceeded = true
                            anyModified = true
                            latestEtag = if (singleFeed && !usedBackup) condRes.etag else ""
                            latestLastMod = if (singleFeed && !usedBackup) condRes.lastModified else ""
                            if (stats.programsKept == 0 && stats.programsParsedRaw == 0 && stats.programsSkipped == 0) {
                                emptyXmltvFeedCount++
                            }
                            totalParsedRaw += stats.programsParsedRaw
                            totalUnmatchedChannel += stats.programsUnmatchedChannel
                            totalKept += stats.programsKept
                        }
                    }
                }
                feedRes.onFailure { exc ->
                    runCatching { db.epgProgramDao().deleteBySourceSync(feedStagingId) }
                    if (exc is CancellationException) throw exc
                    val safeErr = providerError(exc, secrets)
                    feedErrors.add(safeErr)
                }
            }

            if (totalKept > 0) {
                // D-M2 & D-L3: If another feed returned an empty <tv/> or failed, preserve existing
                // programs for unrefreshed channels atomically in SQL without loading rows into JVM heap,
                // and still commit the healthy feeds' staged rows.
                val partialSuccess = emptyXmltvFeedCount > 0 || feedErrors.isNotEmpty()
                if (partialSuccess && existingCount > 0) {
                    totalKept = db.epgProgramDao().commitStagingProgramsPreservingUnrefreshed(
                        stagingSourceId = stagingId,
                        liveSourceId = source.id,
                        winStart = winStart,
                        winEnd = winEnd,
                    )
                } else {
                    db.epgProgramDao().commitStagingPrograms(stagingId, source.id)
                }
                guidePublications.update { it + 1 }
                val latestEpgSecrets = secretProvider.getSecrets(source.id)
                if (!partialSuccess && scope != latestEpgSecrets.epgCacheScope) {
                    secretProvider.setSecrets(source.id, latestEpgSecrets.copy(epgCacheScope = scope))
                }
                val warnMsg = feedErrors.firstOrNull()
                    ?: if (emptyXmltvFeedCount > 0 && existingCount > 0) {
                        msg(R.string.err_sync_empty_xmltv_preserved, "Empty XMLTV response preserved existing guide")
                    } else {
                        ""
                    }
                EpgSyncOutcome(
                    keptCount = totalKept,
                    etag = if (!partialSuccess) latestEtag else "",
                    lastModified = if (!partialSuccess) latestLastMod else "",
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
                // Guard existing cached EPG against transient empty <tv/> 200 OK or total feed failure
                db.epgProgramDao().deleteBySourceSync(stagingId)
                db.epgProgramDao().deleteBySourceSync(feedStagingId)
                val warnMsg = feedErrors.firstOrNull()
                    ?: if (existingCount > 0) msg(R.string.err_sync_empty_xmltv_preserved, "Empty XMLTV response preserved existing guide") else ""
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
            if (exc is CancellationException) throw exc
            runCatching { db.epgProgramDao().deleteBySourceSync(feedStagingId) }
            runCatching { db.epgProgramDao().deleteBySourceSync(stagingId) }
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

    suspend fun syncExtraEpgSources(
        sources: List<ExtraEpgInput>,
        retentionHours: Int = 48,
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): List<ExtraEpgResult> = globalSyncMutex.withLock {
        if (sources.isEmpty()) return@withLock emptyList()
        withContext(Dispatchers.IO) {
            SyncRequests.run {
                val (aliasRows, activeTvgIdsLower, maxCatchupDays) = loadActiveGuideContext()
                val displayNameToTvgIdLower = guideAliases(aliasRows)
                val fallbackTargets = guideFallbackTargets(aliasRows)
                val ua = StreamUrlResolver.sanitizeHeaderValue(globalDefaultUserAgent)
                    .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
                val nowSec = System.currentTimeMillis() / 1000L
                val clampedRetentionHours = retentionHours.coerceIn(6, 336)
                val winStart = nowSec - (maxCatchupDays.coerceAtLeast(1) * 86_400L) - 14L * 3600L
                val winEnd = nowSec + clampedRetentionHours * 3600L + 14L * 3600L

                val results = ArrayList<ExtraEpgResult>(sources.size)
                var anyPublished = false

                for (src in sources) {
                    val existingCount = db.epgProgramDao().countForSource(src.id)
                    val url = src.epgUrl.trim()
                    if (url.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(url)) {
                        results.add(
                            ExtraEpgResult(
                                id = src.id,
                                etag = src.etag,
                                programCount = existingCount,
                                error = msg(R.string.err_sync_epg_url_safe, "EPG URL must be a safe http:// or https:// address"),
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
                    val scope = epgScope(url, nowSec / 86_400L, maxCatchupDays, activeTvgIdsLower, displayNameToTvgIdLower, fallbackTargets)
                    val reuseEtag = existingCount > 0 && readExtraEpgScope(src.id) == scope
                    val stagingId = "${src.id}__staging"
                    val extraAllowsLan = StreamUrlResolver.isPrivateLanHostString(url.toHttpUrlOrNull()?.host.orEmpty())
                    val outcome = try {
                        val condRes = httpClient.openStreamConditional(
                            url = url,
                            userAgent = ua,
                            headers = emptyMap(),
                            etag = if (reuseEtag) src.etag.orEmpty() else "",
                            lastModified = "",
                            longGuideImport = true,
                            allowPrivateLan = extraAllowsLan,
                        )
                        when (condRes) {
                            ConditionalHttpResult.NotModified -> {
                                ExtraEpgResult(
                                    id = src.id,
                                    etag = src.etag,
                                    programCount = existingCount,
                                    error = null,
                                )
                            }
                            is ConditionalHttpResult.Modified -> {
                                db.epgProgramDao().deleteBySourceSync(stagingId)
                                val stats = condRes.response.use { resp ->
                                    val bodyStream = resp.body?.byteStream() ?: error(msg(R.string.err_sync_empty_xmltv_response, "Empty XMLTV response"))
                                    XmltvStreamParser.parseAndStreamBatches(
                                        rawStream = bodyStream,
                                        sourceId = stagingId,
                                        activeTvgIdsLower = activeTvgIdsLower,
                                        windowStartEpochSec = winStart,
                                        windowEndEpochSec = winEnd,
                                        epgOffsetMinutes = 0,
                                        displayNameToTvgIdLower = displayNameToTvgIdLower,
                                        batchSize = 500,
                                        fallbackCharset = resp.body?.contentType()?.charset(null),
                                        fallbackTargets = fallbackTargets,
                                    ) { batch ->
                                        db.epgProgramDao().insertBatchSync(batch)
                                    }
                                }
                                if (stats.programsKept > 0) {
                                    db.epgProgramDao().commitStagingPrograms(stagingId, src.id)
                                    saveExtraEpgScope(src.id, scope)
                                    anyPublished = true
                                    ExtraEpgResult(
                                        id = src.id,
                                        etag = condRes.etag.ifBlank { null },
                                        programCount = stats.programsKept,
                                        error = null,
                                    )
                                } else {
                                    db.epgProgramDao().deleteBySourceSync(stagingId)
                                    ExtraEpgResult(
                                        id = src.id,
                                        etag = src.etag,
                                        programCount = existingCount,
                                        error = if (stats.programsSkipped == 0 && existingCount > 0) {
                                            msg(R.string.err_sync_empty_xmltv_preserved, "Empty XMLTV response preserved existing guide")
                                        } else {
                                            null
                                        },
                                    )
                                }
                            }
                        }
                    } catch (exc: Exception) {
                        runCatching { db.epgProgramDao().deleteBySourceSync(stagingId) }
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
            pref.customEpgTvgId.trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }
        }
        val activeTvgIdsLower = (aliasRows.asSequence()
            .map { it.tvgIdLower }
            .filter { it.isNotEmpty() } + customTvgIds.asSequence())
            .toSet()
        val maxCatchupDays = aliasRows.maxOfOrNull { it.catchupDays }?.coerceIn(0, 14) ?: 0
        return ActiveGuideContext(aliasRows, activeTvgIdsLower, maxCatchupDays)
    }

    private fun providerError(error: Throwable, secrets: SourceSecrets): String = when (error) {
        is DispatcharrHttpException -> when {
            error.code == 401 || error.code == 403 ->
                msg(R.string.err_sync_dispatcharr_auth, "Dispatcharr refused access. Check the XC username and password or Network Access settings.")
            // Same rule as DispatcharrClient.probe: the profile is ignored in XC mode (get.php/xmltv.php), so a
            // 404 there means a wrong address / unavailable XC output, not a missing profile.
            error.code == 404 && secrets.dispatcharrProfile.isNotBlank() &&
                DispatcharrConfig.fromSecrets(secrets)?.usesXcAuth != true ->
                msg(R.string.err_sync_dispatcharr_profile, "The Dispatcharr channel profile was not found. Check its name.")
            error.code == 404 && secrets.dispatcharrUrl.isNotBlank() ->
                msg(R.string.source_dispatcharr_err_not_dispatcharr, "This address does not look like a Dispatcharr server.")
            else -> StreamUrlResolver.redactSecretsForLog(error.message ?: "HTTP ${error.code}", secrets).take(180)
        }
        is java.net.SocketTimeoutException -> msg(R.string.err_sync_provider_timeout, "The provider took too long to respond. Try syncing again.")
        is java.net.ConnectException, is java.net.NoRouteToHostException -> msg(R.string.err_sync_provider_connect, "Could not connect to the provider. Check the server address and try again.")
        is java.net.UnknownHostException -> msg(R.string.err_sync_provider_host, "The provider address could not be found. Check the server address.")
        is javax.net.ssl.SSLException -> msg(R.string.err_sync_provider_ssl, "Could not establish a secure connection to the provider.")
        else -> StreamUrlResolver.redactSecretsForLog(
            error.message ?: msg(R.string.err_sync_generic_failed, "Source sync failed."),
            secrets,
        ).take(180)
    }

    companion object {
        private const val EXTRA_EPG_SCOPE_PREFS = "dialbird_extra_epg_scope"
        private val extraEpgScopesFallback = java.util.concurrent.ConcurrentHashMap<String, String>()
        val globalSyncMutex = Mutex()
        // All publications, including WorkManager, run under globalSyncMutex in the app process.
        private val guidePublications = MutableStateFlow(0L)
        val epgRevision = guidePublications.asStateFlow()
        private val catalogPublications = MutableStateFlow(0L)
        val catalogRevision = catalogPublications.asStateFlow()

        internal fun bumpCatalogRevision() {
            catalogPublications.update { it + 1 }
        }
    }
}

class PeriodicSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        StreamUrlResolver.hydrateStrictHttpsPref(applicationContext)
        val prefs = applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_BG_SYNC_ENABLED, true)) {
            return Result.success()
        }
        // Defer background EPG/playlist sync while local video or Cast playback is active (or just stopped).
        if (com.dialbird.app.data.sync.PlaybackActivityGate.isPlaybackActiveOrRecent() && runAttemptCount < 3) {
            return Result.retry()
        }
        val db = DialbirdDatabase.getInstance(applicationContext)
        val creds = CredentialStore.getInstance(applicationContext)
        // Auto-migrate any legacy plaintext extra EPG URLs into CredentialStore before syncing (column-only clear, D09).
        val legacyMigration = runCatching {
            val legacyExtra = db.extraEpgSourceDao().getAll().filter { it.epgUrl.isNotBlank() }
            if (legacyExtra.isNotEmpty()) {
                creds.setExtraEpgUrlsBatch(legacyExtra.associate { it.id to it.epgUrl.trim() })
                for (item in legacyExtra) {
                    db.extraEpgSourceDao().clearLegacyUrl(item.id)
                }
            }
            StreamUrlResolver.updateActiveConfiguredSecrets(
                allSecrets = creds.allSecrets().values,
                extraEpgUrls = creds.allExtraEpgUrls().values,
                smbDvrConfig = creds.getSmbDvrConfig(),
                jellyfinConfig = creds.getJellyfinConfig(),
            )
        }
        legacyMigration.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        if (isStopped) return Result.retry()
        val defaultUa = prefs.getString("default_user_agent", StreamUrlResolver.DEFAULT_USER_AGENT)
            ?: StreamUrlResolver.DEFAULT_USER_AGENT
        val scope = BackgroundSyncScope.fromString(prefs.getString(PREF_BG_SYNC_SCOPE, null))
        val repo = SyncRepository(
            db = db,
            secretProvider = creds,
            contentResolver = applicationContext.contentResolver,
            context = applicationContext,
        )
        val summary = when (scope) {
            BackgroundSyncScope.EPG_ONLY -> repo.syncEpgOnlyEnabledSources(defaultUa)
            BackgroundSyncScope.FULL_CATALOG_AND_EPG -> {
                val bundle = SportsConfigLoader(applicationContext).loadBundledConfig()
                val selectedMetros = prefs.getStringSet("selected_metros", emptySet()) ?: emptySet()
                val selectedRegions = prefs.getStringSet("selected_regions", emptySet()) ?: emptySet()
                val marketPrefs = UserMarketPrefs(
                    primaryMetroKeys = selectedMetros,
                    enabledRegions = selectedRegions,
                    allMetros = bundle.regions,
                )
                repo.syncAllEnabledSources(defaultUa, marketPrefs)
            }
        }
        if (isStopped) return Result.retry()
        // Also refresh extra standalone XMLTV feeds during periodic background sync (D-L7).
        val extraEpgRefresh = runCatching {
            val extraSources = db.extraEpgSourceDao().getEnabled()
            if (extraSources.isNotEmpty()) {
                val extraById = extraSources.associateBy { it.id }
                val retentionHours = prefs.getInt("epg_retention_hours", 48).coerceIn(6, 336)
                val inputs = extraSources.mapNotNull { src ->
                    val url = creds.getExtraEpgUrl(src.id).ifBlank { src.epgUrl }.trim()
                    if (url.isBlank()) null else ExtraEpgInput(src.id, src.name, url, src.etag)
                }
                val results = repo.syncExtraEpgSources(inputs, retentionHours, defaultUa)
                val nowSec = System.currentTimeMillis() / 1000L
                for (r in results) {
                    val prev = extraById[r.id]
                    val succeeded = r.error.isNullOrBlank()
                    db.extraEpgSourceDao().updateSyncMeta(
                        id = r.id,
                        etag = r.etag,
                        lastSyncEpochSec = if (succeeded) nowSec else (prev?.lastSyncEpochSec ?: 0L),
                        programCount = if (succeeded) r.programCount else (prev?.programCount ?: 0),
                        lastError = r.error,
                    )
                }
            }
        }
        extraEpgRefresh.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        if (isStopped) return Result.retry()

        // Load catalog metadata once and share across Auto-DVR evaluation and StartupCatalogCache rebuild.
        val sharedParentRules = ParentalControls(applicationContext).rules()
        var cachedAllSources: List<PlaylistSourceEntity>? = null
        var cachedChannels: List<ChannelEntity>? = null
        var cachedChannelPrefs: Map<String, com.dialbird.app.data.db.ChannelPrefEntity>? = null

        // Evaluate enabled Auto-DVR rules against newly refreshed EPG programs in background.
        val autoDvrPass = runCatching {
            val autoDvrRules = db.autoDvrRuleDao().getEnabled()
            if (autoDvrRules.isNotEmpty()) {
                val nowSec = System.currentTimeMillis() / 1000L
                val allSources = db.playlistSourceDao().getAll().also { cachedAllSources = it }
                val allSourcesById = allSources.associateBy { it.id }
                val enabledSources = allSources.filter { it.enabled }
                val sourcesById = enabledSources.associateBy { it.id }
                val channels = db.channelDao().getAllEnabledChannels().also { cachedChannels = it }
                val existingRecordings = db.recordingDao().getAll()
                val channelPrefs = db.channelPrefDao().getAll().associateBy { it.channelId }.also { cachedChannelPrefs = it }
                val maxSrcOff = sourcesById.values.maxOfOrNull {
                    kotlin.math.abs(it.epgOffsetMinutes.toLong()).coerceAtMost(24L * 60L)
                } ?: 0L
                val maxChOff = channelPrefs.values.maxOfOrNull {
                    kotlin.math.abs(it.epgOffsetMinutes.toLong()).coerceAtMost(24L * 60L)
                } ?: 0L
                val padSec = (maxSrcOff + maxChOff).coerceAtMost(24L * 60L) * 60L
                val windowEndSec = nowSec + 7L * 86_400L
                val teamAliases = HashMap<String, List<String>>()
                for (team in db.myTeamDao().getAll()) {
                    val aliases = runCatching { workerJson.decodeFromString<List<String>>(team.aliasesJson) }
                        .getOrDefault(emptyList())
                    val allNames = (listOf(team.displayName, team.shortName) + aliases)
                        .map { it.trim() }
                        .filter { it.length >= 2 }
                        .distinct()
                    if (allNames.isNotEmpty()) {
                        val dispKey = team.displayName.trim().lowercase(Locale.US)
                        if (dispKey.isNotEmpty()) teamAliases[dispKey] = allNames
                        val shortKey = team.shortName.trim().lowercase(Locale.US)
                        if (shortKey.isNotEmpty()) teamAliases[shortKey] = allNames
                        val key = team.teamKey.trim().lowercase(Locale.US)
                        if (key.isNotEmpty()) teamAliases[key] = allNames
                    }
                }
                val (shiftedPrograms, winningSourceByCh) = AutoDvrRuleEvaluator.loadBoundedProgramsAndWinners(
                    db = db,
                    rules = autoDvrRules,
                    channels = channels,
                    channelPrefs = channelPrefs,
                    allSourcesById = allSourcesById,
                    enabledSourcesById = sourcesById,
                    teamAliasesByQuery = teamAliases,
                    windowStartSec = nowSec - padSec,
                    windowEndSec = windowEndSec + padSec,
                )
                AutoDvrRuleEvaluator.evaluateAndSchedule(
                    context = applicationContext,
                    rules = autoDvrRules,
                    upcomingPrograms = shiftedPrograms,
                    channels = channels,
                    existingRecordings = existingRecordings,
                    nowSec = nowSec,
                    maxPerRule = 5,
                    channelPrefs = channelPrefs,
                    parentAllows = { ch ->
                        ParentalGate.allowsChannel(ch, sharedParentRules, channelPrefs[ch.channelId]?.customGroup)
                    },
                    teamAliasesByQuery = teamAliases,
                    winningSourceByChannelId = winningSourceByCh,
                    // Worker context: never start a foreground service directly (Android 12+ FGS limits).
                    startMode = com.dialbird.app.recording.RecordingStartMode.BACKGROUND,
                )
            }
        }
        autoDvrPass.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        if (isStopped) return Result.retry()

        // Keep the fast-startup playlist/channel + EPG summary cache warm after background syncs.
        val startupCacheRefresh = runCatching {
            if (!sharedParentRules.enabled && StartupCatalogCache.isEnabled(applicationContext)) {
                val sources = cachedAllSources ?: db.playlistSourceDao().getAll()
                val enabledSources = sources.filter { it.enabled }
                val groupPrefs = db.groupPrefDao().getAll().associateBy { it.groupKey }
                val hiddenGroups = groupPrefs.values.filter { it.hidden }.map { it.groupKey }.toSet()
                val channelPrefs = cachedChannelPrefs ?: db.channelPrefDao().getAll().associateBy { it.channelId }
                val rawChannels = cachedChannels ?: db.channelDao().getAllEnabledChannels()
                val favoriteIds = db.favoriteDao().getAll().map { it.channelId }
                val recentIds = db.recentChannelDao().getRecents(40).map { it.channelId }
                val allowedCountries = com.dialbird.app.data.mapping.CountryChannelFilter.normalizeAllowedSet(
                    prefs.getStringSet("allowed_countries", emptySet()).orEmpty()
                )
                val includeUntagged = prefs.getBoolean("country_filter_include_untagged", true)
                val filterMode = CountryFilterMode.fromString(
                    prefs.getString("country_filter_mode", CountryFilterMode.INCLUDE_ONLY.name),
                )
                val titleOptEnabled = prefs.getBoolean("title_optimizer_enabled", false)
                val titleOptStripCountry = prefs.getBoolean("title_optimizer_strip_country", true)
                val titleOptWords = prefs.getString("title_optimizer_words_json", null)?.let { raw ->
                    runCatching {
                        com.dialbird.app.data.mapping.TitleOptimizer.normalizeWords(
                            workerJson.decodeFromString<List<String>>(raw)
                        )
                    }.getOrNull()
                } ?: com.dialbird.app.data.mapping.TitleOptimizer.DEFAULT_WORDS
                val sourceTypeMap = sources.associate { it.id to it.sourceType }
                val (visible, buckets) = com.dialbird.app.data.mapping.CatalogSortPolicy.filterAndSortVisible(
                    allEnabled = rawChannels,
                    hiddenGroups = hiddenGroups,
                    groupPrefs = groupPrefs,
                    channelPrefs = channelPrefs,
                    countryFilter = com.dialbird.app.data.mapping.CountryFilterConfig(
                        allowedCountries = allowedCountries,
                        includeUntagged = includeUntagged,
                        mode = filterMode,
                    ),
                    titleOptimizer = com.dialbird.app.data.mapping.TitleOptimizerConfig(
                        enabled = titleOptEnabled,
                        stripCountryPrefixes = titleOptStripCountry,
                        words = titleOptWords,
                    ),
                    sourceTypeBySourceId = sourceTypeMap,
                )
                val nowSec = System.currentTimeMillis() / 1000L
                val priorityIds = LinkedHashSet<String>(favoriteIds.size + recentIds.size).apply {
                    addAll(favoriteIds)
                    addAll(recentIds)
                }
                val topForEpg = buildList(StartupCatalogCache.MAX_CACHED_EPG_CHANNELS) {
                    val seen = HashSet<String>(StartupCatalogCache.MAX_CACHED_EPG_CHANNELS)
                    for (ch in visible) {
                        if (size >= StartupCatalogCache.MAX_CACHED_EPG_CHANNELS) break
                        if (ch.channelId in priorityIds && seen.add(ch.channelId)) add(ch)
                    }
                    for (ch in visible) {
                        if (size >= StartupCatalogCache.MAX_CACHED_EPG_CHANNELS) break
                        if (seen.add(ch.channelId)) add(ch)
                    }
                }
                val tvgIds = topForEpg.mapNotNull { ch ->
                    (channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
                        ?: ch.tvgIdLower.takeIf { it.isNotEmpty() })
                }.distinct()
                val epgMap = if (tvgIds.isNotEmpty()) {
                    val maxSrcOff = enabledSources.maxOfOrNull { kotlin.math.abs(it.epgOffsetMinutes) } ?: 0
                    val maxChOff = channelPrefs.values.maxOfOrNull { kotlin.math.abs(it.epgOffsetMinutes) } ?: 0
                    val offsetPadSec = (maxSrcOff + maxChOff).coerceAtMost(24 * 60) * 60L
                    val progs = db.epgProgramDao().getProgramsForTvgsInWindow(
                        tvgIdsLower = tvgIds,
                        windowStartSec = nowSec - 1800L - offsetPadSec,
                        windowEndSec = nowSec + GuideSummaryCache.SEARCH_HORIZON + offsetPadSec,
                    )
                    GuideSummaryCache.buildSummaryMap(
                        channels = topForEpg,
                        programs = progs,
                        channelPrefs = channelPrefs,
                        sourcesById = enabledSources.associateBy { it.id },
                        nowEpochSec = nowSec,
                    )
                } else {
                    emptyMap()
                }
                val snapshot = StartupCatalogCache.buildSnapshot(
                    sources = sources,
                    visibleChannels = visible,
                    buckets = buckets,
                    favoriteOrderIds = favoriteIds,
                    recentChannelIds = recentIds,
                    epgByChannelId = epgMap,
                    nowEpochSec = nowSec,
                )
                StartupCatalogCache.save(applicationContext, snapshot)
            }
        }
        startupCacheRefresh.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        // Never run the blocking WAL checkpoint after WorkManager has stopped this worker.
        if (isStopped) return Result.retry()

        // Compact WAL and refresh SQLite query planner stats once sync completes.
        DialbirdDatabase.runWalMaintenance(
            db = db,
            truncate = !com.dialbird.app.data.sync.PlaybackActivityGate.isPlaybackActiveNow(),
        )

        return when {
            summary.syncedSources > 0 || summary.failedSources == 0 -> Result.success()
            runAttemptCount < 3 -> Result.retry()
            else -> Result.failure()
        }
    }

    companion object {
        private const val WORK_NAME = "dialbird_periodic_sync"
        private val workerJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        const val PREF_BG_SYNC_ENABLED = "bg_sync_enabled"
        const val PREF_BG_SYNC_SCOPE = "bg_sync_scope"

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        }

        fun schedule(
            context: Context,
            intervalHours: Int,
            enabled: Boolean = true,
            allowMetered: Boolean? = null,
            forceUpdate: Boolean = true,
        ) {
            val appCtx = context.applicationContext
            if (!enabled) {
                cancel(appCtx)
                return
            }
            val hours = BackgroundSyncPolicy.clampIntervalHours(intervalHours).toLong()
            val metered = allowMetered ?: appCtx.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
                .getBoolean("sync_on_metered", false)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (metered) NetworkType.CONNECTED else NetworkType.UNMETERED)
                .build()
            val req = PeriodicWorkRequestBuilder<PeriodicSyncWorker>(hours, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                WORK_NAME,
                if (forceUpdate) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
                req,
            )
        }
    }
}
