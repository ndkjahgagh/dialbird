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
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.UserMarketPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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

            for (source in sources) {
                val res = syncPlaylistLocked(source, globalDefaultUserAgent, marketPrefs)
                if (res.playlistError != null) {
                    failCount++
                    errors.add("${source.name}: ${res.playlistError}")
                    db.playlistSourceDao().updateSyncError(source.id, res.playlistError)
                } else {
                    okCount++
                    pendingMetaUpdates[source.id] = res
                    epgTargets.add(Triple(res.updatedSource, secretProvider.getSecrets(source.id), res.discoveredEpgUrls))
                }
            }

            // Re-run cross-source deduplication updating ONLY changed visibility rows before UI meta notification
            deduplicateLocked()

            // Collect union of active tvgIds (including ChannelPrefEntity customEpgTvgId) & aliases across ALL enabled sources
            val latestEnabled = db.channelDao().getAllEnabledChannels()
            val customTvgIds = db.channelPrefDao().getAll().mapNotNull { pref ->
                pref.customEpgTvgId.trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }
            }
            val activeTvgIdsLower = (latestEnabled.asSequence()
                .map { it.tvgIdLower }
                .filter { it.isNotEmpty() } + customTvgIds.asSequence())
                .toSet()

            val channelsBySource = latestEnabled.groupBy { it.sourceId }

            // Pass 2: Atomic EPG streaming sync with conditional 304 caching (iterate all safe discovered URLs)
            for ((src, secrets, discoveredEpgUrls) in epgTargets) {
                val metaInfo = pendingMetaUpdates[src.id] ?: continue
                val updatedSrc = metaInfo.updatedSource
                val visCount = db.channelDao().countVisibleForSource(src.id)
                val epgUrls = StreamUrlResolver.resolveAllEffectiveEpgUrls(updatedSrc, secrets, discoveredEpgUrls)
                val epgOutcome = syncEpgForSourceLocked(
                    source = updatedSrc,
                    secrets = secrets,
                    epgUrls = epgUrls,
                    ua = updatedSrc.userAgent.ifBlank { globalDefaultUserAgent },
                    activeTvgIdsLower = activeTvgIdsLower,
                    displayNameToTvgIdLower = guideAliases(channelsBySource[src.id].orEmpty()),
                    latestChannels = latestEnabled,
                )
                val nowSec = System.currentTimeMillis() / 1000L
                val combinedErr = listOf(metaInfo.replayWarning, epgOutcome.errorMessage)
                    .map { it.trim().trimEnd('.') }
                    .filter(String::isNotEmpty)
                    .joinToString(". ")
                if (combinedErr.isNotBlank()) {
                    errors.add("${src.name}: $combinedErr")
                }
                db.playlistSourceDao().updateSyncMeta(
                    id = updatedSrc.id,
                    epochSec = nowSec,
                    channelCount = visCount,
                    epgCount = epgOutcome.keptCount,
                    error = combinedErr,
                    maxConnections = updatedSrc.maxConnections,
                    expiryEpochSec = updatedSrc.accountExpiryEpochSec,
                    playlistEtag = updatedSrc.playlistEtag,
                    playlistLastModified = updatedSrc.playlistLastModified,
                    epgEtag = epgOutcome.etag,
                    epgLastModified = epgOutcome.lastModified,
                    serverTimezone = updatedSrc.serverTimezone,
                )
            }

            val nowSec = System.currentTimeMillis() / 1000L
            db.epgProgramDao().pruneExpired(nowSec - 14L * 86_400L)
            // Only prune orphan favorites/recents/prefs when every enabled source synced cleanly
            if (failCount == 0 && okCount > 0) {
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

    suspend fun syncSingleSource(
        sourceId: String,
        globalDefaultUserAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        marketPrefs: UserMarketPrefs = UserMarketPrefs(),
    ): String? = globalSyncMutex.withLock {
        SyncRequests.run {
            val source = db.playlistSourceDao().getById(sourceId)
                ?: return@run msg(R.string.err_sync_source_not_found, "Source not found")
            val ua = source.userAgent.ifBlank { globalDefaultUserAgent }
            val plRes = syncPlaylistLocked(source, globalDefaultUserAgent, marketPrefs)
            if (plRes.playlistError != null) {
                db.playlistSourceDao().updateSyncError(source.id, plRes.playlistError)
                return@run plRes.playlistError
            }

            deduplicateLocked()

            val latestEnabled = db.channelDao().getAllEnabledChannels()
            val customTvgIds = db.channelPrefDao().getAll().mapNotNull { pref ->
                pref.customEpgTvgId.trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }
            }
            val activeTvgIdsLower = (latestEnabled.asSequence()
                .map { it.tvgIdLower }
                .filter { it.isNotEmpty() } + customTvgIds.asSequence())
                .toSet()

            val displayMap = guideAliases(latestEnabled.filter { it.sourceId == source.id })

            val latestSecrets = secretProvider.getSecrets(source.id)
            val epgUrls = StreamUrlResolver.resolveAllEffectiveEpgUrls(plRes.updatedSource, latestSecrets, plRes.discoveredEpgUrls)
            val epgOutcome = syncEpgForSourceLocked(
                source = plRes.updatedSource,
                secrets = latestSecrets,
                epgUrls = epgUrls,
                ua = ua,
                activeTvgIdsLower = activeTvgIdsLower,
                displayNameToTvgIdLower = displayMap,
                latestChannels = latestEnabled,
            )

            val warning = listOf(plRes.replayWarning, epgOutcome.errorMessage)
                .map { it.trim().trimEnd('.') }
                .filter(String::isNotEmpty)
                .joinToString(". ")
            db.playlistSourceDao().updateSyncMeta(
                id = source.id,
                epochSec = System.currentTimeMillis() / 1000L,
                channelCount = db.channelDao().countVisibleForSource(source.id),
                epgCount = epgOutcome.keptCount,
                error = warning,
                maxConnections = plRes.updatedSource.maxConnections,
                expiryEpochSec = plRes.updatedSource.accountExpiryEpochSec,
                playlistEtag = plRes.updatedSource.playlistEtag,
                playlistLastModified = plRes.updatedSource.playlistLastModified,
                epgEtag = epgOutcome.etag,
                epgLastModified = epgOutcome.lastModified,
                serverTimezone = plRes.updatedSource.serverTimezone,
            )
            warning.ifBlank { null }
        }
    }

    private suspend fun recoverPendingDeletions() {
        for (id in secretProvider.pendingDeletions()) {
            if (db.playlistSourceDao().getById(id) == null) secretProvider.deleteSecrets(id)
            else secretProvider.clearPendingDeletion(id)
        }
    }

    suspend fun deleteSource(sourceId: String) = globalSyncMutex.withLock {
        withContext(Dispatchers.IO) {
            // The durable marker makes a crash between Room commit and vault removal recoverable.
            secretProvider.markPendingDeletion(sourceId)
            db.withTransaction {
                db.favoriteDao().deleteForSource(sourceId)
                db.recentChannelDao().deleteForSource(sourceId)
                db.channelPrefDao().deleteForSource(sourceId)
                db.reminderDao().deleteForSource(sourceId)
                db.channelDao().deleteBySource(sourceId)
                db.channelDao().deleteBySource("${sourceId}__staging")
                db.epgProgramDao().deleteBySource(sourceId)
                db.epgProgramDao().deleteBySource("${sourceId}__staging")
                db.sportsReplayDao().deleteBySource(sourceId)
                db.playlistSourceDao().deleteById(sourceId)
                deduplicateLocked()
            }
            secretProvider.deleteSecrets(sourceId)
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
        val ua = StreamUrlResolver.sanitizeHeaderValue(
            source.userAgent.ifBlank { globalDefaultUserAgent },
        ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val counts = LinkedHashMap<String, Pair<String, Int>>()
        fun tally(rawGroup: String) {
            val clean = rawGroup.trim()
            if (clean.isEmpty()) return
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
                val host = hdHomeRunClient.normalizeHost(secrets.hdhomerunHost)
                if (host.isNotEmpty() && hdHomeRunClient.isValidLanHost(host)) {
                    hdHomeRunClient.fetchLineup(host, ua).candidates.forEach { tally(it.rawGroup) }
                }
            }
            SourceType.M3U_PLAYLIST -> {
                val url = secrets.playlistUrl.trim()
                val tokenCtx = StreamUrlResolver.buildRedactionContext(source.id, secrets)
                if (url.startsWith("content://")) {
                    val resolver = contentResolver ?: throw IOException("Local document access unavailable")
                    resolver.openInputStream(Uri.parse(url))?.use { stream ->
                        M3uStreamParser.parseStreaming(stream, tokenCtx, includeSportsReplayVod = false) { cand ->
                            tally(cand.rawGroup)
                        }
                    } ?: throw IOException("Playlist document unavailable")
                } else if (url.isNotEmpty()) {
                    httpClient.openStream(url, ua, StreamUrlResolver.safeCustomHeadersForUrl(url, secrets)).use { resp ->
                        val body = resp.body?.byteStream() ?: throw IOException("Empty playlist response")
                        M3uStreamParser.parseStreaming(body, tokenCtx, includeSportsReplayVod = false) { cand ->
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

    private suspend fun deduplicateLocked() {
        val sources = db.playlistSourceDao().getEnabled().associateBy { it.id }
        val changes = SmartChannelMapper.computeDeduplicationDiffs(db.channelDao().getAllEnabledChannels(), sources)
        if (changes.isNotEmpty()) db.channelDao().updateVisibilityChanges(changes)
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
                        db.channelDao().updateVisibilityChanges(rebound)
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
    )

    private suspend fun syncPlaylistLocked(
        source: PlaylistSourceEntity,
        globalDefaultUserAgent: String,
        marketPrefs: UserMarketPrefs,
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
            val primaryMapper = SmartChannelMapper.streamingMapper(source, nowSec, marketPrefs)
            val originalMapper = SmartChannelMapper.streamingMapper(
                source.copy(classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name), nowSec, marketPrefs)
            var sawVisible = false
            var rawCount = 0
            var freshCatalog = true
            var fallbackNotice = ""
            val allowedGroupKeys = SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson)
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
                    val fetchStats = try {
                        xtreamClient.fetchXtreamSourceStreaming(
                            sourceId = source.id,
                            secrets = secrets,
                            userAgent = ua,
                            includeSportsReplayVod = source.includeSportsReplayVod,
                            useBackupDns = false,
                            onAuthenticated = authenticated,
                        ) { cand ->
                            val ent = mapChannel(cand)
                            if (ent != null && seenIds.add(ent.channelId)) {
                                if (ent.visibility == "visible") {
                                    sawVisible = true
                                    vis++
                                }
                                // Use disjoint __stg__ PK prefix so staging never overwrites live rows on mid-sync failure
                                batch.add(ent.copy(channelId = "__stg__${ent.channelId}", sourceId = stagingId))
                                if (batch.size >= 500) {
                                    db.channelDao().insertBatchSync(ArrayList(batch))
                                    batch.clear()
                                }
                            }
                        }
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
                            ) { cand ->
                                val ent = mapChannel(cand)
                                if (ent != null && seenIds.add(ent.channelId)) {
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
                        } else {
                            throw primaryErr
                        }
                    }
                    if (batch.isNotEmpty()) {
                        db.channelDao().insertBatchSync(batch)
                        batch.clear()
                    }
                    vis = finishGroups(vis)
                    db.channelDao().commitStagingChannels(stagingId, source.id)
                    if (secrets.configuredMaxConnections == null) {
                        secretProvider.setSecrets(source.id, secrets.copy(configuredMaxConnections = configuredMax))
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
                    val secured = if (secrets.streamStorageKey.isBlank()) {
                        secrets.copy(streamStorageKey = StreamFieldCipher.newKey()).also { secretProvider.setSecrets(source.id, it) }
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
                    visibleCount = finishGroups(visibleCount)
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
                                guidePublications.value++
                            }
                        } catch (e: IOException) {
                            replayWarning = listOf(
                                replayWarning,
                                msg(R.string.err_sync_portal_guide_unavailable, "Portal guide unavailable. You can add an XMLTV URL."),
                            ).filter { it.isNotBlank() }.joinToString(" ")
                        }
                    }
                }

                SourceType.M3U_PLAYLIST -> {
                    val url = secrets.playlistUrl.trim()
                    require(url.isNotEmpty()) { msg(R.string.err_sync_playlist_url_blank, "Playlist URL is blank") }
                    val hasExistingChannels = db.channelDao().countForSource(source.id) > 0
                    val storedSecrets = if (secrets.streamStorageKey.isBlank()) {
                        secrets.copy(streamStorageKey = StreamFieldCipher.newKey()).also { secretProvider.setSecrets(source.id, it) }
                    } else secrets
                    val cipher = StreamFieldCipher(storedSecrets.streamStorageKey)
                    val tokenContext = StreamUrlResolver.buildRedactionContext(source.id, storedSecrets)
                    suspend fun parse(stream: InputStream): Pair<M3uStreamStats, Int> {
                        val storage = M3uChannelStorage(db.channelDao().storedIdentities(source.id), storedSecrets)
                        db.channelDao().deleteBySourceSync(stagingId)
                        val batch = ArrayList<ChannelEntity>(500)
                        val seenIds = HashSet<String>()
                        var visible = 0
                        val stats = M3uStreamParser.parseStreaming(stream, tokenContext,
                            includeSportsReplayVod = source.includeSportsReplayVod) { candidate ->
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
                        // Legacy rows must be re-read and encrypted even if the server still has the same ETag.
                        val canUseCache = hasExistingChannels && !db.channelDao().needsStreamProtection(source.id)
                        when (val response = httpClient.openStreamConditional(url, ua,
                            StreamUrlResolver.safeCustomHeadersForUrl(url, storedSecrets),
                            etag = if (canUseCache) source.playlistEtag else "",
                            lastModified = if (canUseCache) source.playlistLastModified else "")) {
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
                        discoveredEpgUrls.addAll(storedSecrets.discoveredEpgUrls)
                    } else {
                        val (stats, visible) = result
                        if (stats.insecureLiveEntries > 0) replayWarning = pluralMsg(
                            R.plurals.source_insecure_live_entries,
                            stats.insecureLiveEntries,
                            "Playback requires HTTPS for ${stats.insecureLiveEntries} credentialed channel addresses. Ask your provider for secure stream URLs.",
                        )
                        if (stats.parsedCount == 0 && stats.discoveredReplays.isEmpty() && !stats.validHeader)
                            throw IOException(msg(R.string.err_sync_invalid_playlist, "Invalid playlist. Existing catalog retained."))
                        val replays = stats.discoveredReplays.map { it.copy(streamRef = cipher.seal(it.streamRef)) }
                        db.withTransaction {
                            db.channelDao().commitStagingChannels(stagingId, source.id)
                            db.sportsReplayDao().replaceSourceReplays(source.id, replays)
                        }
                        visibleCount = visible
                        discoveredEpgUrls.addAll(stats.discoveredEpgUrls)
                        val safeUrls = discoveredEpgUrls.filter(StreamUrlResolver::isSafeHttpUrl).distinct().take(4)
                        if (safeUrls != storedSecrets.discoveredEpgUrls) {
                            secretProvider.setSecrets(source.id, storedSecrets.copy(discoveredEpgUrls = safeUrls))
                        }
                    }
                }

                SourceType.HDHOMERUN -> {
                    val host = hdHomeRunClient.normalizeHost(secrets.hdhomerunHost)
                    require(host.isNotEmpty() && hdHomeRunClient.isValidLanHost(host)) {
                        "HDHomeRun host must be a private LAN IP address or local hostname."
                    }
                    val lineup = hdHomeRunClient.fetchLineup(host, ua)
                    val batch = ArrayList<ChannelEntity>(128)
                    val seenIds = HashSet<String>()
                    db.channelDao().deleteBySourceSync(stagingId)
                    var vis = 0
                    for (cand in lineup.candidates) {
                        SyncRequests.checkActive()
                        val ent = mapChannel(cand)
                        if (ent != null && seenIds.add(ent.channelId)) {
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
                    vis = finishGroups(vis)
                    db.channelDao().commitStagingChannels(stagingId, source.id)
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
    private fun guideAliases(channels: List<ChannelEntity>): Map<String, String> {
        val aliases = hashMapOf<String, String>()
        val ambiguous = hashSetOf<String>()
        for (channel in channels) {
            if (channel.tvgIdLower.isEmpty()) continue
            for (label in listOf(channel.title, channel.tvgName)) {
                val name = SmartChannelMapper.normalizeSearchBlob(label)
                if (name.isEmpty()) continue
                val previous = aliases.putIfAbsent(name, channel.tvgIdLower)
                if (previous != null && previous != channel.tvgIdLower) ambiguous.add(name)
            }
        }
        ambiguous.forEach(aliases::remove)
        return aliases
    }

    private fun epgScope(url: String, day: Long, catchupDays: Int, ids: Set<String>,
                         displayNameToTvgLower: Map<String, String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(s: String) { digest.update(s.toByteArray(Charsets.UTF_8)); digest.update(0.toByte()) }
        add(url)
        add(day.toString())
        add(catchupDays.toString())
        ids.sorted().forEach(::add)
        displayNameToTvgLower.toSortedMap().forEach { (name, id) -> add(name); add(id) }
        return java.util.Base64.getEncoder().encodeToString(digest.digest())
    }

    private data class EpgSyncOutcome(
        val keptCount: Int,
        val etag: String,
        val lastModified: String,
        val errorMessage: String = "",
    )

    private suspend fun syncEpgForSourceLocked(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        epgUrls: List<String>,
        ua: String,
        activeTvgIdsLower: Set<String>,
        displayNameToTvgIdLower: Map<String, String>,
        latestChannels: List<ChannelEntity>,
    ): EpgSyncOutcome {
        val existingCount = db.epgProgramDao().countForSource(source.id)
        if (epgUrls.isEmpty() || activeTvgIdsLower.isEmpty()) {
            return EpgSyncOutcome(existingCount, source.epgEtag, source.epgLastModified)
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val maxCatchupDays = latestChannels.maxOfOrNull { it.catchupDays }?.coerceIn(0, 14) ?: 0
        val winStart = nowSec - (maxCatchupDays.coerceAtLeast(1) * 86_400L) - 14L * 3600L
        val winEnd = nowSec + 48L * 3600L + 14L * 3600L
        val stagingId = "${source.id}__staging"

        return runCatching {
            val singleFeed = epgUrls.size == 1
            val scope = if (singleFeed) epgScope(epgUrls.single(), nowSec / 86_400L, maxCatchupDays,
                activeTvgIdsLower, displayNameToTvgLower = displayNameToTvgIdLower) else ""
            val reuseValidators = singleFeed && existingCount > 0 && scope == secrets.epgCacheScope
            var latestEtag = source.epgEtag
            var latestLastMod = source.epgLastModified
            var totalKept = 0
            var emptyXmltvFeedCount = 0
            var anyModified = false
            var anyFeedSucceeded = false
            val stagedTvgIds = HashSet<String>()
            val feedErrors = mutableListOf<String>()

            db.epgProgramDao().deleteBySourceSync(stagingId)
            for (epgUrl in epgUrls) {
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
                        )
                    } catch (primaryErr: Exception) {
                        if (primaryErr is CancellationException) throw primaryErr
                        if (SourceType.fromString(source.sourceType) == SourceType.XTREAM && secrets.xtreamBackupBaseUrl.isNotBlank()) {
                            usedBackup = true
                            val backupEpgUrl = StreamUrlResolver.resolveEffectiveEpgUrl(source, secrets, useBackupDns = true)
                            httpClient.openStreamConditional(
                                url = backupEpgUrl,
                                userAgent = ua,
                                headers = StreamUrlResolver.safeCustomHeadersForUrl(backupEpgUrl, secrets),
                                etag = "",
                                lastModified = "",
                                longGuideImport = true,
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
                            anyFeedSucceeded = true
                            anyModified = true
                            latestEtag = if (singleFeed && !usedBackup) condRes.etag else ""
                            latestLastMod = if (singleFeed && !usedBackup) condRes.lastModified else ""
                            val stats = condRes.response.use { resp ->
                                val bodyStream = resp.body?.byteStream() ?: error(msg(R.string.err_sync_empty_xmltv_response, "Empty XMLTV response"))
                                XmltvStreamParser.parseAndStreamBatches(
                                    rawStream = bodyStream,
                                    sourceId = stagingId,
                                    activeTvgIdsLower = activeTvgIdsLower,
                                    windowStartEpochSec = winStart,
                                    windowEndEpochSec = winEnd,
                                    epgOffsetMinutes = 0, // Applied dynamically so offset tweaks don't need re-download
                                    displayNameToTvgIdLower = displayNameToTvgIdLower,
                                    batchSize = 500,
                                ) { batch ->
                                    for (prog in batch) stagedTvgIds.add(prog.tvgIdLower)
                                    db.epgProgramDao().insertBatchSync(batch)
                                }
                            }
                            if (stats.programsKept == 0 && stats.programsSkipped == 0) {
                                emptyXmltvFeedCount++
                            }
                            totalKept += stats.programsKept
                        }
                    }
                }
                feedRes.onFailure { exc ->
                    if (exc is CancellationException) throw exc
                    val safeErr = providerError(exc, secrets)
                    feedErrors.add(safeErr)
                }
            }

            if (totalKept > 0 && feedErrors.isEmpty()) {
                // Per-feed empty-<tv/> guard: if another feed in this source returned an empty <tv/>,
                // preserve existing programs for channels not refreshed by the non-empty feed(s)
                // instead of wiping them on commit, while still allowing the non-empty feed(s) to succeed.
                if (emptyXmltvFeedCount > 0 && existingCount > 0) {
                    val preserved = if (source.enabled) {
                        db.epgProgramDao().getAllProgramsInWindow(winStart, winEnd)
                            .filter { it.sourceId == source.id && it.tvgIdLower !in stagedTvgIds }
                    } else {
                        (activeTvgIdsLower - stagedTvgIds).flatMap { tvg ->
                            db.epgProgramDao().getProgramsForSourceChannelInWindow(source.id, tvg, winStart, winEnd)
                        }
                    }
                    if (preserved.isNotEmpty()) {
                        preserved
                            .map { it.copy(id = 0L, sourceId = stagingId) }
                            .chunked(500)
                            .forEach { chunk -> db.epgProgramDao().insertBatchSync(chunk) }
                        totalKept += preserved.size
                    }
                }
                db.epgProgramDao().commitStagingPrograms(stagingId, source.id)
                guidePublications.value++
                if (emptyXmltvFeedCount == 0 && scope != secrets.epgCacheScope) {
                    secretProvider.setSecrets(source.id, secrets.copy(epgCacheScope = scope))
                }
                EpgSyncOutcome(
                    keptCount = totalKept,
                    etag = if (emptyXmltvFeedCount == 0) latestEtag else "",
                    lastModified = if (emptyXmltvFeedCount == 0) latestLastMod else "",
                    errorMessage = if (emptyXmltvFeedCount > 0 && existingCount > 0) {
                        msg(R.string.err_sync_empty_xmltv_preserved, "Empty XMLTV response preserved existing guide")
                    } else {
                        ""
                    },
                )
            } else if (!anyModified && anyFeedSucceeded && feedErrors.isEmpty()) {
                EpgSyncOutcome(existingCount, source.epgEtag, source.epgLastModified)
            } else {
                // Guard existing cached EPG against transient empty <tv/> 200 OK or total feed failure
                db.epgProgramDao().deleteBySourceSync(stagingId)
                val warnMsg = feedErrors.firstOrNull()
                    ?: if (existingCount > 0) msg(R.string.err_sync_empty_xmltv_preserved, "Empty XMLTV response preserved existing guide") else ""
                EpgSyncOutcome(
                    keptCount = existingCount,
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    errorMessage = warnMsg,
                )
            }
        }.getOrElse { exc ->
            if (exc is CancellationException) throw exc
            runCatching { db.epgProgramDao().deleteBySourceSync(stagingId) }
            val safeErr = providerError(exc, secrets)
            EpgSyncOutcome(existingCount, source.epgEtag, source.epgLastModified, errorMessage = safeErr)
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
                val latestEnabled = db.channelDao().getAllEnabledChannels()
                val customTvgIds = db.channelPrefDao().getAll().mapNotNull { pref ->
                    pref.customEpgTvgId.trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }
                }
                val activeTvgIdsLower = (latestEnabled.asSequence()
                    .map { it.tvgIdLower }
                    .filter { it.isNotEmpty() } + customTvgIds.asSequence())
                    .toSet()
                val displayNameToTvgIdLower = guideAliases(latestEnabled)
                val ua = StreamUrlResolver.sanitizeHeaderValue(globalDefaultUserAgent)
                    .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
                val nowSec = System.currentTimeMillis() / 1000L
                val clampedRetentionHours = retentionHours.coerceIn(6, 336)
                val maxCatchupDays = latestEnabled.maxOfOrNull { it.catchupDays }?.coerceIn(0, 14) ?: 0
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
                    if (!StreamUrlResolver.isCredentialSafeTransport(url, credentialed = false)) {
                        results.add(
                            ExtraEpgResult(
                                id = src.id,
                                etag = src.etag,
                                programCount = existingCount,
                                error = msg(R.string.err_sync_epg_url_https, "Use HTTPS for authenticated EPG URLs"),
                            )
                        )
                        continue
                    }
                    if (activeTvgIdsLower.isEmpty() && displayNameToTvgIdLower.isEmpty()) {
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

                    val stagingId = "${src.id}__staging"
                    val outcome = try {
                        val condRes = httpClient.openStreamConditional(
                            url = url,
                            userAgent = ua,
                            headers = emptyMap(),
                            etag = if (existingCount > 0) src.etag.orEmpty() else "",
                            lastModified = "",
                            longGuideImport = true,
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
                                    ) { batch ->
                                        db.epgProgramDao().insertBatchSync(batch)
                                    }
                                }
                                if (stats.programsKept > 0) {
                                    db.epgProgramDao().commitStagingPrograms(stagingId, src.id)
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
                    guidePublications.value++
                }
                results
            }
        }
    }

    private fun providerError(error: Throwable, secrets: SourceSecrets): String = when (error) {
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
        val globalSyncMutex = Mutex()
        // All publications, including WorkManager, run under globalSyncMutex in the app process.
        private val guidePublications = MutableStateFlow(0L)
        val epgRevision = guidePublications.asStateFlow()
    }
}

class PeriodicSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = DialbirdDatabase.getInstance(applicationContext)
        val creds = CredentialStore.getInstance(applicationContext)
        val prefs = applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        val defaultUa = prefs.getString("default_user_agent", StreamUrlResolver.DEFAULT_USER_AGENT)
            ?: StreamUrlResolver.DEFAULT_USER_AGENT
        val bundle = SportsConfigLoader(applicationContext).loadBundledConfig()
        val selectedMetros = prefs.getStringSet("selected_metros", emptySet()) ?: emptySet()
        val selectedRegions = prefs.getStringSet("selected_regions", emptySet()) ?: emptySet()
        val marketPrefs = UserMarketPrefs(
            primaryMetroKeys = selectedMetros,
            enabledRegions = selectedRegions,
            allMetros = bundle.regions,
        )
        val repo = SyncRepository(
            db = db,
            secretProvider = creds,
            contentResolver = applicationContext.contentResolver,
            context = applicationContext,
        )
        val summary = repo.syncAllEnabledSources(defaultUa, marketPrefs)
        return if (summary.syncedSources > 0 || summary.failedSources == 0) {
            Result.success()
        } else {
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "dialbird_periodic_sync"

        fun schedule(context: Context, intervalHours: Int) {
            val hours = intervalHours.coerceIn(1, 24).toLong()
            val allowMetered = context.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
                .getBoolean("sync_on_metered", false)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (allowMetered) NetworkType.CONNECTED else NetworkType.UNMETERED)
                .build()
            val req = PeriodicWorkRequestBuilder<PeriodicSyncWorker>(hours, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
        }
    }
}
