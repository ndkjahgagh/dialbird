package com.dialbird.app.tvhome

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Publishes Dialbird's Android TV Watch Next shelf (IPTV/DVR/offline VOD and Plex Continue
 * Watching), enforcing fail-closed parental/profile filtering, module gating, and off-mutex
 * poster resolution with deterministic content-hash deduplication.
 */
@SuppressLint("RestrictedApi")
internal object TvWatchNextPublisher {
    private val plexPublishGeneration = java.util.concurrent.atomic.AtomicLong()
    private const val MAX_WATCH_NEXT = 12
    private const val WATCH_NEXT_COMPLETE_PERCENT = 95L
    private const val WATCH_NEXT_MIN_POSITION_MS = 15_000L

    @Volatile private var lastWatchNextHash: String = ""
    @Volatile private var lastPlexWatchNextHash: String = ""
    // P14: Track per-item hashes so only rows whose values actually changed trigger TvProvider binder updates.
    private val lastWatchNextItemHashes = LinkedHashMap<String, String>()

    fun invalidateWatchNextHashes() {
        lastWatchNextHash = ""
        lastPlexWatchNextHash = ""
        synchronized(lastWatchNextItemHashes) {
            lastWatchNextItemHashes.clear()
        }
    }

    fun isWatchNextItemModuleEnabled(
        itemType: String,
        iptvLiveEnabled: Boolean,
        sportsEnabled: Boolean,
        dvrEnabled: Boolean,
        iptvVodEnabled: Boolean = true,
        plexEnabled: Boolean = true,
        offlineSourceType: String? = null,
    ): Boolean = when (itemType.trim().lowercase(Locale.ROOT)) {
        "recording", "dvr" -> iptvLiveEnabled && dvrEnabled
        "replay", "vod" -> iptvLiveEnabled && sportsEnabled
        "catchup", "channel", "live" -> iptvLiveEnabled
        "iptv_vod" -> iptvVodEnabled
        "offline_vod" -> when (offlineSourceType?.trim()?.lowercase(Locale.ROOT)) {
            "plex" -> plexEnabled
            "jellyfin" -> true
            "iptv", "iptv_vod", "xtream", "m3u", "stalker", "dispatcharr" -> iptvVodEnabled
            null, "" -> iptvVodEnabled || plexEnabled
            else -> iptvVodEnabled || plexEnabled
        }
        else -> iptvLiveEnabled
    }

    /**
     * Fail-closed profile filter for Watch Next candidates (`P0-15`).
     * On Kids or group-restricted profiles, items with missing or unresolved `channelId` are
     * rejected rather than passing open onto the shared Android TV launcher.
     */
    internal fun filterWatchNextForProfile(
        items: List<PlaybackProgressEntity>,
        activeProfile: UserProfileEntity?,
        rules: ParentRules,
        byIdForProfile: Map<String, ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        sourceTypes: Map<String, String>,
        vodDownloadsById: Map<String, VodDownloadEntity> = emptyMap(),
    ): List<PlaybackProgressEntity> {
        if (activeProfile == null) return emptyList()
        val isRestricted = !TvHomeChannelPublisher.mayKeepUnresolvedCard(activeProfile, rules)
        return items.filter { item ->
            if (item.itemType.equals("offline_vod", ignoreCase = true)) {
                val dl = vodDownloadsById[item.itemId] ?: return@filter false
                if (dl.status != VodDownloadEntity.STATUS_COMPLETED || dl.localPath.isBlank()) return@filter false
                if (dl.profileId != activeProfile.id) return@filter false
                val category = dl.subtitle
                val allowedByParent = ParentalGate.allowsVodCategory(category, rules)
                val allowedByProfile = ProfileController.allowsVodCategory(category, activeProfile)
                return@filter allowedByParent && allowedByProfile
            }
            val chId = item.channelId?.takeIf { it.isNotBlank() }
            if (chId == null) {
                return@filter !isRestricted
            }
            val ch = byIdForProfile[chId]
            if (ch == null) {
                return@filter !isRestricted
            }
            ProfileController.allowsChannel(
                channel = ch,
                profile = activeProfile,
                customGroup = channelPrefs[ch.channelId]?.customGroup,
                sourceType = sourceTypes[ch.sourceId],
            )
        }
    }

    fun selectEligibleWatchNextItems(
        items: List<PlaybackProgressEntity>,
        iptvLiveEnabled: Boolean = true,
        sportsEnabled: Boolean = true,
        dvrEnabled: Boolean = true,
        maxItems: Int = MAX_WATCH_NEXT,
        dismissedAtByKey: Map<String, Long> = emptyMap(),
        iptvVodEnabled: Boolean = true,
        plexEnabled: Boolean = true,
        offlineSourceTypeByDownloadId: Map<String, String> = emptyMap(),
    ): List<PlaybackProgressEntity> {
        if (maxItems <= 0) return emptyList()
        val seenKeys = HashSet<String>()
        val seenTargets = HashSet<String>()
        val selected = ArrayList<PlaybackProgressEntity>(minOf(items.size, maxItems))
        for (item in items.sortedByDescending { it.updatedAtEpochMs }) {
            val normKey = item.itemKey.trim()
            if (normKey.isEmpty() || item.itemId.isBlank() || item.title.isBlank()) continue
            val offlineOrigin = if (item.itemType.equals("offline_vod", ignoreCase = true)) {
                offlineSourceTypeByDownloadId[item.itemId]
            } else {
                null
            }
            if (!isWatchNextItemModuleEnabled(
                    itemType = item.itemType,
                    iptvLiveEnabled = iptvLiveEnabled,
                    sportsEnabled = sportsEnabled,
                    dvrEnabled = dvrEnabled,
                    iptvVodEnabled = iptvVodEnabled,
                    plexEnabled = plexEnabled,
                    offlineSourceType = offlineOrigin,
                )
            ) {
                continue
            }
            if (item.positionMs <= 0L) continue
            if (item.durationMs > 0L) {
                val clampedPos = item.positionMs.coerceIn(0L, item.durationMs)
                val pct = (clampedPos * 100L) / item.durationMs
                if (pct >= WATCH_NEXT_COMPLETE_PERCENT) continue
                if (item.durationMs > 60_000L && clampedPos < WATCH_NEXT_MIN_POSITION_MS) continue
            } else if (item.positionMs < WATCH_NEXT_MIN_POSITION_MS) {
                continue
            }
            val lowerKey = normKey.lowercase(Locale.ROOT)
            val targetIdentity = resolveWatchNextTargetKey(item)
            if (TvHomeDismissalStore.isWatchNextItemDismissed(item, targetIdentity, dismissedAtByKey)) continue
            if (!seenKeys.add(lowerKey) || !seenTargets.add(targetIdentity)) continue
            selected.add(item)
            if (selected.size >= maxItems) break
        }
        return selected
    }

    fun isPlexEpisodeItem(item: PlexMediaItem): Boolean =
        item.type.equals("episode", ignoreCase = true) || item.grandparentTitle.isNotBlank()

    fun selectEligiblePlexWatchNextItems(
        items: List<PlexMediaItem>,
        rules: ParentRules,
        maxItems: Int = MAX_WATCH_NEXT,
        dismissedAtByKey: Map<String, Long> = emptyMap(),
        serverMachineId: String = "",
        activeProfile: UserProfileEntity? = null,
    ): List<PlexMediaItem> {
        if (maxItems <= 0) return emptyList()
        val seenRatingKeys = HashSet<String>()
        val selected = ArrayList<PlexMediaItem>(minOf(items.size, maxItems))
        for (item in items) {
            if (!ParentalGate.allowsVodCategory(item.librarySectionTitle, rules, contentRating = item.contentRating)) continue
            if (activeProfile != null && !ProfileController.allowsVodCategory(item.librarySectionTitle, activeProfile)) continue
            if (item.isWatched) continue
            val cleanKey = item.ratingKey.trim()
            if (cleanKey.isEmpty() || item.title.isBlank()) continue
            val isEpisode = isPlexEpisodeItem(item)
            if (item.viewOffsetMs <= 0L && !isEpisode) continue
            if (item.durationMs > 0L && item.viewOffsetMs > 0L) {
                val clampedOffset = item.viewOffsetMs.coerceIn(0L, item.durationMs)
                val pct = (clampedOffset * 100L) / item.durationMs
                if (pct >= WATCH_NEXT_COMPLETE_PERCENT) continue
            }
            if (TvHomeDismissalStore.isPlexItemDismissed(cleanKey, serverMachineId, dismissedAtByKey)) continue
            if (!seenRatingKeys.add(cleanKey)) continue
            selected.add(item)
            if (selected.size >= maxItems) break
        }
        return selected
    }

    internal fun readIptvVodModuleEnabled(prefs: android.content.SharedPreferences): Boolean {
        val raw = prefs.getString(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON, null)
            ?.takeIf { it.isNotBlank() }
        if (raw != null) {
            val decoded = runCatching {
                TvHomeChannelPublisher.tvHomeJson.decodeFromString<EnabledAppModules>(raw)
            }.getOrNull()
            if (decoded != null) return decoded.iptvVod
        }
        return true
    }

    suspend fun publishWatchNext(
        context: Context,
        progressItems: List<PlaybackProgressEntity>,
        recordings: List<Recording> = emptyList(),
        allEnabledChannels: List<ChannelEntity> = emptyList(),
        liveReplayIds: Set<String>? = null,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        channelsByIdOverride: Map<String, ChannelEntity>? = null,
        channelsByFeedKey: Map<String, List<ChannelEntity>>? = null,
        channelsByNormTitle: Map<String, List<ChannelEntity>>? = null,
        canPublishDownload: (com.dialbird.app.data.db.VodDownloadEntity) -> Boolean = { false },
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext
        TvHomeChannelPublisher.syncMutex.withLock {
            runSuspendCatching {
                ensureActive()
                val prefs = appContext.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
                val flags = PeriodicSyncWorker.readModuleFlags(prefs)
                val iptvLiveEnabled = flags.iptvLive
                val sportsEnabled = flags.sportsEnabled
                val dvrEnabled = flags.dvrEnabled
                val plexEnabled = flags.plexEnabled
                val iptvVodEnabled = readIptvVodModuleEnabled(prefs)

                val activeProfile = TvHomeChannelPublisher.resolveActiveProfile(appContext)
                val db = DialbirdDatabase.getInstance(appContext)
                val sourceTypes = db.playlistSourceDao().getEnabled().associate { it.id to it.sourceType }
                val rules = TvHomeChannelPublisher.resolveExternalRules(appContext, activeProfile)
                val resolver = appContext.contentResolver
                val fallbackPoster = TvPosterCache.defaultBannerUri(appContext)
                val profileProgressItems = progressItems.filter { activeProfile != null && it.profileId == activeProfile.id }
                val byIdForProfile = channelsByIdOverride ?: allEnabledChannels.associateBy { it.channelId }
                val hasOfflineItems = profileProgressItems.any { it.itemType.equals("offline_vod", ignoreCase = true) }
                val vodDownloadsById = if (hasOfflineItems && activeProfile != null) {
                    runSuspendCatching {
                        db.vodDownloadDao().getForProfile(activeProfile.id).associateBy { it.downloadId }
                    }.getOrDefault(emptyMap())
                } else {
                    emptyMap()
                }
                val offlineSourceTypes = vodDownloadsById.mapValues { (_, dl) ->
                    when {
                        dl.sourceId.equals("plex", ignoreCase = true) -> "plex"
                        dl.sourceId.equals("jellyfin", ignoreCase = true) -> "jellyfin"
                        else -> "iptv"
                    }
                }

                val parentSafe = filterWatchNextForProfile(
                    items = ParentalGate.filterContinueWatching(
                        items = profileProgressItems,
                        rules = rules,
                        recordings = recordings,
                        allEnabledChannels = allEnabledChannels,
                        liveReplayIds = liveReplayIds,
                        pruneMissingTargets = allEnabledChannels.isNotEmpty() || recordings.isNotEmpty() || liveReplayIds != null,
                        excludeIptvVod = true,
                        channelPrefs = channelPrefs,
                        channelsByIdOverride = channelsByIdOverride,
                        channelsByFeedKey = channelsByFeedKey,
                        channelsByNormTitle = channelsByNormTitle,
                    ),
                    activeProfile = activeProfile,
                    rules = rules,
                    byIdForProfile = byIdForProfile,
                    channelPrefs = channelPrefs,
                    sourceTypes = sourceTypes,
                    vodDownloadsById = vodDownloadsById,
                ).filter { item ->
                    if (!item.itemType.equals("offline_vod", ignoreCase = true)) return@filter true
                    // Match excludeIptvVod=true semantics: never publish IPTV-origin offline_vod here.
                    val download = vodDownloadsById[item.itemId] ?: return@filter false
                    offlineSourceTypes[item.itemId] != "iptv" && canPublishDownload(download) &&
                        java.io.File(download.localPath).isFile
                }
                val dismissedMap = TvHomeDismissalStore.readDismissedMap(
                    appContext,
                    TvHomeDismissalStore.PREF_WATCH_NEXT_DISMISSED_MAP,
                )
                // Judged before the unchanged-content shortcut below: a rule change alone must still
                // remove a card the user added for a channel that is now blocked.
                ensureActive()
                val existingRows = queryWatchNextRows(resolver)
                val userAdded = planUserAddedRows(existingRows) { row ->
                    isUserAddedRowAllowed(
                        row = row,
                        iptvLiveEnabled = iptvLiveEnabled,
                        activeProfile = activeProfile,
                        rules = rules,
                        channelsById = byIdForProfile,
                        channelPrefs = channelPrefs,
                        sourceTypes = sourceTypes,
                    )
                }
                var allSucceeded = true
                for (rowId in userAdded.deleteRowIds) {
                    if (!TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(rowId))) {
                        allSucceeded = false
                    }
                }
                val eligible = selectEligibleWatchNextItems(
                    items = parentSafe.filter { resolveWatchNextTargetKey(it) !in userAdded.keptTargets },
                    iptvLiveEnabled = iptvLiveEnabled,
                    sportsEnabled = sportsEnabled,
                    dvrEnabled = dvrEnabled,
                    maxItems = MAX_WATCH_NEXT,
                    dismissedAtByKey = dismissedMap,
                    iptvVodEnabled = iptvVodEnabled,
                    plexEnabled = plexEnabled,
                    offlineSourceTypeByDownloadId = offlineSourceTypes,
                )
                if (dismissedMap.isNotEmpty() && eligible.isNotEmpty()) {
                    val replayedKeys = eligible.flatMap { item ->
                        listOf(
                            TvHomeDismissalStore.normalizeDismissalKey(item.itemKey),
                            TvHomeDismissalStore.normalizeDismissalKey(resolveWatchNextTargetKey(item)),
                        )
                    }.filter { it in dismissedMap }
                    if (replayedKeys.isNotEmpty()) {
                        TvHomeDismissalStore.writeDismissedMap(
                            appContext,
                            TvHomeDismissalStore.PREF_WATCH_NEXT_DISMISSED_MAP,
                            TvHomeDismissalStore.pruneAndMergeDismissedMap(dismissedMap, keysToRemove = replayedKeys),
                        )
                    }
                }

                val desired = LinkedHashMap<String, ContentValues>()
                for (item in eligible) {
                    val (programType, deepLink) = resolveWatchNextTarget(item)
                    val builder = WatchNextProgram.Builder()
                        .setType(programType)
                        .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                        .setLastEngagementTimeUtcMillis(item.updatedAtEpochMs.coerceAtLeast(1L))
                        .setTitle(item.title)
                        .setPosterArtUri(fallbackPoster)
                        .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
                        .setIntentUri(deepLink)
                        .setInternalProviderId(item.itemKey)

                    if (item.durationMs > 0L) {
                        val durMs = item.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        val posMs = item.positionMs.coerceIn(0L, item.durationMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        builder.setDurationMillis(durMs)
                        builder.setLastPlaybackPositionMillis(posMs)
                    } else if (item.positionMs > 0L) {
                        val posMs = item.positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        builder.setLastPlaybackPositionMillis(posMs)
                    }
                    desired[item.itemKey] = builder.build().toContentValues()
                }

                val contentHash = TvHomeChannelPublisher.hashDesiredContent(desired)
                if (contentHash == lastWatchNextHash) {
                    if (!allSucceeded) lastWatchNextHash = ""
                    return@runSuspendCatching
                }

                ensureActive()
                val existing = groupByProviderId(existingRows.filterNot(::isUserAddedRow))
                val watchNextIdUpdates = LinkedHashMap<String, String>()
                existing.forEach { (providerId, rowIds) ->
                    rowIds.firstOrNull()?.let { rowId -> watchNextIdUpdates[rowId.toString()] = providerId }
                }
                for ((providerId, rowIds) in existing) {
                    ensureActive()
                    if (providerId !in desired && !(plexEnabled && providerId.startsWith(TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX))) {
                        for (rowId in rowIds) {
                            if (!TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(rowId))) {
                                allSucceeded = false
                            }
                        }
                    } else if (rowIds.size > 1 && !(plexEnabled && providerId.startsWith(TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX))) {
                        for (dupId in rowIds.drop(1)) {
                            if (!TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(dupId))) {
                                allSucceeded = false
                            }
                        }
                    }
                }
                val prevItemHashes = synchronized(lastWatchNextItemHashes) { HashMap(lastWatchNextItemHashes) }
                val nextItemHashes = LinkedHashMap<String, String>(desired.size)
                for ((providerId, values) in desired) {
                    ensureActive()
                    val itemHash = TvHomeChannelPublisher.hashDesiredContent(mapOf(providerId to values))
                    val existingRowId = existing[providerId]?.firstOrNull()
                    if (existingRowId != null) {
                        if (prevItemHashes[providerId] == itemHash) {
                            nextItemHashes[providerId] = itemHash
                        } else if (!TvHomeChannelPublisher.safeProviderUpdate(resolver, TvContractCompat.buildWatchNextProgramUri(existingRowId), values)) {
                            allSucceeded = false
                        } else {
                            nextItemHashes[providerId] = itemHash
                        }
                    } else {
                        val insertedId = TvHomeChannelPublisher.safeProviderInsertAndParseId(
                            resolver,
                            TvContractCompat.WatchNextPrograms.CONTENT_URI,
                            values,
                        )
                        if (insertedId == null) {
                            allSucceeded = false
                        } else {
                            nextItemHashes[providerId] = itemHash
                            watchNextIdUpdates[insertedId.toString()] = providerId
                        }
                    }
                }
                if (watchNextIdUpdates.isNotEmpty()) {
                    TvHomeDismissalStore.recordProgramIdMappings(
                        appContext,
                        TvHomeDismissalStore.PREF_WATCH_NEXT_ID_MAP,
                        watchNextIdUpdates,
                    )
                }
                synchronized(lastWatchNextItemHashes) {
                    lastWatchNextItemHashes.clear()
                    if (allSucceeded) lastWatchNextItemHashes.putAll(nextItemHashes)
                }
                lastWatchNextHash = if (allSucceeded) contentHash else ""
            }
        }
    }

    private suspend fun clearPlexWatchNextLocked(resolver: ContentResolver) {
        val existing = queryWatchNextPrograms(resolver)
        for ((providerId, rowIds) in existing) {
            if (providerId.startsWith(TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX)) {
                for (rowId in rowIds) {
                    TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(rowId))
                }
            }
        }
        lastPlexWatchNextHash = ""
    }

    suspend fun clearPlexWatchNext(context: Context) {
        val sequence = plexPublishGeneration.incrementAndGet()
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext
            TvHomeChannelPublisher.syncMutex.withLock {
                if (sequence != plexPublishGeneration.get()) return@withLock
                runSuspendCatching {
                    clearPlexWatchNextLocked(appContext.contentResolver)
                }
            }
        }
    }

    fun isPlexWatchNextSessionAuthorized(
        plexConfig: PlexConfig,
        latestCfg: PlexConfig?,
        hasActiveProfile: Boolean,
        plexModuleEnabled: Boolean,
        rulesRestrictedLockedReplays: Boolean,
    ): Boolean {
        val effectiveToken = plexConfig.effectiveTokenForUser(strict = plexConfig.hasTrackedHomeUsers)
        val latestToken = latestCfg?.effectiveTokenForUser(strict = latestCfg.hasTrackedHomeUsers).orEmpty()
        return hasActiveProfile &&
            plexModuleEnabled &&
            plexConfig.isConfigured &&
            !plexConfig.homeSessionLocked &&
            effectiveToken.isNotBlank() &&
            !rulesRestrictedLockedReplays &&
            latestCfg?.isConfigured == true &&
            !latestCfg.homeSessionLocked &&
            latestCfg.serverMachineId == plexConfig.serverMachineId &&
            latestCfg.activeHomeUserUuid.trim().equals(plexConfig.activeHomeUserUuid.trim(), ignoreCase = true) &&
            latestToken.isNotBlank()
    }

    /**
     * Pure deterministic deduplication hash for Plex Watch Next (`APP-P1-3`): excludes wall-clock
     * `System.currentTimeMillis()` engagement timestamps so unchanged Plex shelves skip redundant
     * TvProvider writes.
     */
    internal fun computePlexWatchNextDedupHash(
        items: List<PlexMediaItem>,
        serverId: String,
        posterUriStrings: List<String>,
        activeHomeUserUuid: String,
        activeProfileId: String,
        hideUnstartedEpisodeSpoilers: Boolean = false,
    ): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        fun feed(s: String) {
            md.update(s.toByteArray(Charsets.UTF_8))
            md.update(0)
        }
        feed(serverId)
        feed(activeHomeUserUuid.trim())
        feed(activeProfileId)
        feed(if (hideUnstartedEpisodeSpoilers) "spoiler:hide" else "spoiler:show")
        items.forEachIndexed { idx, item ->
            feed(idx.toString())
            feed(item.ratingKey)
            feed(item.type)
            feed(item.title)
            feed(item.grandparentTitle)
            feed(item.parentIndex?.toString().orEmpty())
            feed(item.index?.toString().orEmpty())
            val hideEp = hideUnstartedEpisodeSpoilers && isPlexEpisodeItem(item) && item.viewOffsetMs <= 0L
            feed(if (hideEp) item.librarySectionTitle else item.summary.ifBlank { item.librarySectionTitle })
            feed(item.viewOffsetMs.toString())
            feed(item.durationMs.toString())
            feed(item.lastViewedAt.toString())
            feed(posterUriStrings.getOrNull(idx).orEmpty())
        }
        return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    suspend fun publishPlexWatchNext(
        context: Context,
        items: List<PlexMediaItem>,
        plexConfig: PlexConfig,
        activeBaseUrl: String = "",
    ) {
        val sequence = plexPublishGeneration.incrementAndGet()
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext

            // Hoist network poster resolution OUTSIDE syncMutex (APP-P1-3) so up to 15s HTTP artwork
            // downloads never stall concurrent TV Home broadcasts/syncs on syncMutex.
            val prefs = appContext.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
            val prePlexModuleEnabled = PeriodicSyncWorker.readModuleFlags(prefs).plexEnabled
            val preActiveProfile = TvHomeChannelPublisher.resolveActiveProfile(appContext)
            val preRules = TvHomeChannelPublisher.resolveExternalRules(appContext, preActiveProfile)
            val effectiveToken = plexConfig.effectiveTokenForUser(strict = plexConfig.hasTrackedHomeUsers)
            val preLatestCfg = runCatching { CredentialStore.getInstance(appContext).getPlexConfig() }.getOrNull()
            val preAuthorized = isPlexWatchNextSessionAuthorized(
                plexConfig = plexConfig,
                latestCfg = preLatestCfg,
                hasActiveProfile = preActiveProfile != null,
                plexModuleEnabled = prePlexModuleEnabled,
                rulesRestrictedLockedReplays = preRules.restricted && preRules.lockReplays,
            )
            // H33: Prefer the active raced endpoint URL and never overwrite the app-wide Plex artwork auth binding.
            val configuredOrigins = plexConfig.lanBaseUrls + plexConfig.tailscaleBaseUrls + plexConfig.wanBaseUrls
            val plexBase = activeBaseUrl.trim().takeIf { candidate ->
                candidate.isNotBlank() && configuredOrigins.any { it.trim().trimEnd('/').equals(candidate.trimEnd('/'), ignoreCase = true) }
            } ?: plexConfig.lanBaseUrls.firstOrNull()
                ?: plexConfig.tailscaleBaseUrls.firstOrNull()
                ?: plexConfig.wanBaseUrls.firstOrNull()
                ?: ""
            val serverId = plexConfig.serverMachineId.ifBlank { "default" }
            val fallbackPoster = TvPosterCache.defaultBannerUri(appContext)
            val hideSpoilers = prefs.getBoolean("hide_unstarted_episode_spoilers", false)
            val preResolvedPosters: Map<String, Uri> = if (preAuthorized) {
                LanArtworkOriginPolicy.updateFromPlexConfig(plexConfig)
                val dismissedPre = TvHomeDismissalStore.readDismissedMap(
                    appContext,
                    TvHomeDismissalStore.PREF_WATCH_NEXT_DISMISSED_MAP,
                )
                val eligiblePre = selectEligiblePlexWatchNextItems(
                    items = items,
                    rules = preRules,
                    maxItems = MAX_WATCH_NEXT,
                    dismissedAtByKey = dismissedPre,
                    serverMachineId = serverId,
                    activeProfile = preActiveProfile,
                )
                val artworkUrls = if (plexBase.isNotBlank()) {
                    eligiblePre.mapNotNull { item ->
                        val isEp = isPlexEpisodeItem(item)
                        val rawThumb = if (isEp) {
                            if (hideSpoilers && item.viewOffsetMs <= 0L) {
                                item.grandparentArt.ifBlank { item.grandparentThumb }
                            } else {
                                item.thumb.ifBlank { item.grandparentArt }.ifBlank { item.art }.ifBlank { item.grandparentThumb }
                            }
                        } else {
                            item.art.ifBlank { item.thumb }.ifBlank { item.grandparentThumb }
                        }
                        if (rawThumb.isBlank()) null else PlexClient.buildImageUrl(plexBase, rawThumb, token = "")
                    }
                } else {
                    emptyList()
                }
                if (artworkUrls.isNotEmpty()) {
                    TvPosterCache.preResolvePosterUris(appContext, artworkUrls, fallbackPoster)
                } else {
                    emptyMap()
                }
            } else {
                emptyMap()
            }

            TvHomeChannelPublisher.syncMutex.withLock {
                if (sequence != plexPublishGeneration.get()) return@withLock
                runSuspendCatching {
                    ensureActive()
                    val resolver = appContext.contentResolver
                    val plexModuleEnabled = PeriodicSyncWorker.readModuleFlags(prefs).plexEnabled
                    val activeProfile = TvHomeChannelPublisher.resolveActiveProfile(appContext)
                    val rules = TvHomeChannelPublisher.resolveExternalRules(appContext, activeProfile)
                    val latestCfg = runCatching { CredentialStore.getInstance(appContext).getPlexConfig() }.getOrNull()
                    val samePlexSession = isPlexWatchNextSessionAuthorized(
                        plexConfig = plexConfig,
                        latestCfg = latestCfg,
                        hasActiveProfile = activeProfile != null,
                        plexModuleEnabled = plexModuleEnabled,
                        rulesRestrictedLockedReplays = rules.restricted && rules.lockReplays,
                    )
                    if (!samePlexSession) {
                        clearPlexWatchNextLocked(resolver)
                        return@runSuspendCatching
                    }

                    val dismissedWatchNext = TvHomeDismissalStore.readDismissedMap(
                        appContext,
                        TvHomeDismissalStore.PREF_WATCH_NEXT_DISMISSED_MAP,
                    )
                    val stillEligible = selectEligiblePlexWatchNextItems(
                        items = items,
                        rules = rules,
                        maxItems = MAX_WATCH_NEXT,
                        dismissedAtByKey = dismissedWatchNext,
                        serverMachineId = serverId,
                        activeProfile = activeProfile,
                    )

                    val baseTimeMs = System.currentTimeMillis()
                    val desired = LinkedHashMap<String, ContentValues>()
                    val posterUriStrings = ArrayList<String>(stillEligible.size)
                    stillEligible.forEachIndexed { idx, item ->
                        val providerId = "${TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX}$serverId:${item.ratingKey}"
                        val isEpisode = isPlexEpisodeItem(item)
                        val programType = if (isEpisode) {
                            TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE
                        } else {
                            TvContractCompat.PreviewPrograms.TYPE_MOVIE
                        }
                        val title = if (isEpisode && item.grandparentTitle.isNotBlank()) {
                            val epCode = if (item.parentIndex != null && item.index != null) {
                                "S${item.parentIndex}E${item.index} · "
                            } else {
                                ""
                            }
                            "${item.grandparentTitle}: $epCode${item.title}"
                        } else {
                            item.title
                        }
                        val hideThisEp = hideSpoilers && isEpisode && item.viewOffsetMs <= 0L
                        val rawThumb = if (isEpisode) {
                            if (hideThisEp) {
                                item.grandparentArt.ifBlank { item.grandparentThumb }
                            } else {
                                item.thumb.ifBlank { item.grandparentArt }.ifBlank { item.art }.ifBlank { item.grandparentThumb }
                            }
                        } else {
                            item.art.ifBlank { item.thumb }.ifBlank { item.grandparentThumb }
                        }
                        val redactedPosterUrl = if (plexBase.isNotBlank() && rawThumb.isNotBlank()) {
                            PlexClient.buildImageUrl(plexBase, rawThumb, token = "")
                        } else {
                            null
                        }
                        val posterUri = TvPosterCache.resolveCachedPosterUri(
                            context = appContext,
                            rawUrl = redactedPosterUrl,
                            fallback = fallbackPoster,
                            preResolved = preResolvedPosters,
                            cacheOnly = true,
                        )
                        posterUriStrings.add(posterUri.toString())
                        val watchNextType = if (item.viewOffsetMs > 0L) {
                            TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
                        } else {
                            TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
                        }
                        val engagementMs = if (item.lastViewedAt > 0L) {
                            item.lastViewedAt * 1_000L
                        } else {
                            (baseTimeMs - idx * 1_000L).coerceAtLeast(1L)
                        }
                        val builder = WatchNextProgram.Builder()
                            .setType(programType)
                            .setWatchNextType(watchNextType)
                            .setLastEngagementTimeUtcMillis(engagementMs)
                            .setTitle(title)
                            .setDescription(if (hideThisEp) item.librarySectionTitle else item.summary.ifBlank { item.librarySectionTitle })
                            .setPosterArtUri(posterUri)
                            .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
                            .setIntentUri(TvDeepLinkParser.plexDeepLink(serverId, item.ratingKey))
                            .setInternalProviderId(providerId)

                        if (item.durationMs > 0L) {
                            val durMs = item.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            builder.setDurationMillis(durMs)
                            if (item.viewOffsetMs > 0L) {
                                val posMs = item.viewOffsetMs.coerceIn(0L, item.durationMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                builder.setLastPlaybackPositionMillis(posMs)
                            }
                        } else if (item.viewOffsetMs > 0L) {
                            val posMs = item.viewOffsetMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            builder.setLastPlaybackPositionMillis(posMs)
                        }
                        desired[providerId] = builder.build().toContentValues()
                    }

                    val scopedHash = computePlexWatchNextDedupHash(
                        items = stillEligible,
                        serverId = serverId,
                        posterUriStrings = posterUriStrings,
                        activeHomeUserUuid = plexConfig.activeHomeUserUuid,
                        activeProfileId = activeProfile?.id.orEmpty(),
                        hideUnstartedEpisodeSpoilers = hideSpoilers,
                    )
                    if (scopedHash == lastPlexWatchNextHash) return@runSuspendCatching

                    ensureActive()
                    val existing = queryWatchNextPrograms(resolver)
                    val watchNextIdUpdates = LinkedHashMap<String, String>()
                    existing.forEach { (providerId, rowIds) ->
                        rowIds.firstOrNull()?.let { rowId -> watchNextIdUpdates[rowId.toString()] = providerId }
                    }
                    var allSucceeded = true
                    for ((providerId, rowIds) in existing) {
                        ensureActive()
                        if (!providerId.startsWith(TvHomeChannelPublisher.PLEX_WATCH_NEXT_PREFIX)) continue
                        if (providerId !in desired) {
                            for (rowId in rowIds) {
                                if (!TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(rowId))) {
                                    allSucceeded = false
                                }
                            }
                        } else if (rowIds.size > 1) {
                            for (dupId in rowIds.drop(1)) {
                                if (!TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(dupId))) {
                                    allSucceeded = false
                                }
                            }
                        }
                    }
                    for ((providerId, values) in desired) {
                        ensureActive()
                        val existingRowId = existing[providerId]?.firstOrNull()
                        if (existingRowId != null) {
                            if (!TvHomeChannelPublisher.safeProviderUpdate(resolver, TvContractCompat.buildWatchNextProgramUri(existingRowId), values)) {
                                allSucceeded = false
                            }
                        } else {
                            val insertedId = TvHomeChannelPublisher.safeProviderInsertAndParseId(
                                resolver,
                                TvContractCompat.WatchNextPrograms.CONTENT_URI,
                                values,
                            )
                            if (insertedId == null) {
                                allSucceeded = false
                            } else {
                                watchNextIdUpdates[insertedId.toString()] = providerId
                            }
                        }
                    }
                    if (watchNextIdUpdates.isNotEmpty()) {
                        TvHomeDismissalStore.recordProgramIdMappings(
                            appContext,
                            TvHomeDismissalStore.PREF_WATCH_NEXT_ID_MAP,
                            watchNextIdUpdates,
                        )
                    }
                    lastPlexWatchNextHash = if (allSucceeded) scopedHash else ""
                }
            }
        }
    }

    internal fun resolveWatchNextTargetKey(item: PlaybackProgressEntity): String {
        val type = item.itemType.lowercase(Locale.ROOT)
        return when (type) {
            "recording", "dvr" -> "recording:${item.itemId}"
            "replay", "vod" -> "replay:${item.itemId}"
            "offline_vod" -> "offline_vod:${item.itemId}"
            "catchup" -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() }
                val startSec = item.itemId.substringAfterLast(':').toLongOrNull()
                if (chId != null && startSec != null && startSec > 0L) {
                    "catchup:$chId:$startSec"
                } else if (chId != null) {
                    "channel:$chId"
                } else {
                    "replay:${item.itemId}"
                }
            }
            "channel", "live" -> {
                val targetId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                "channel:$targetId"
            }
            else -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() }
                if (chId != null) "channel:$chId" else "replay:${item.itemId}"
            }
        }
    }

    internal fun resolveWatchNextTarget(item: PlaybackProgressEntity): Pair<Int, Uri> {
        return when (item.itemType.lowercase(Locale.ROOT)) {
            "recording", "dvr" -> TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE to TvDeepLinkParser.recordingDeepLink(item.itemId)
            "replay", "vod" -> TvContractCompat.PreviewPrograms.TYPE_EVENT to TvDeepLinkParser.replayDeepLink(item.itemId)
            "offline_vod" -> TvContractCompat.PreviewPrograms.TYPE_MOVIE to TvDeepLinkParser.offlineVodDeepLink(item.itemId)
            "catchup" -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() }
                val startSec = item.itemId.substringAfterLast(':').toLongOrNull()
                if (chId != null && startSec != null && startSec > 0L) {
                    TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE to TvDeepLinkParser.catchupDeepLink(chId, startSec)
                } else if (chId != null) {
                    TvContractCompat.PreviewPrograms.TYPE_CHANNEL to TvDeepLinkParser.channelDeepLink(chId)
                } else {
                    TvContractCompat.PreviewPrograms.TYPE_EVENT to TvDeepLinkParser.replayDeepLink(item.itemId)
                }
            }
            "channel", "live" -> {
                val targetId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                TvContractCompat.PreviewPrograms.TYPE_CHANNEL to TvDeepLinkParser.channelDeepLink(targetId)
            }
            else -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() }
                if (chId != null) {
                    TvContractCompat.PreviewPrograms.TYPE_CHANNEL to TvDeepLinkParser.channelDeepLink(chId)
                } else {
                    TvContractCompat.PreviewPrograms.TYPE_EVENT to TvDeepLinkParser.replayDeepLink(item.itemId)
                }
            }
        }
    }

    internal data class WatchNextRow(
        val rowId: Long,
        val providerId: String,
        val watchNextType: Int?,
        val target: TvHomeChannelPublisher.DeepLinkTarget?,
    )

    internal data class UserAddedPlan(
        val deleteRowIds: List<Long>,
        /** Kept cards, in the form [resolveWatchNextTargetKey] uses, so no second card is published for them. */
        val keptTargets: Set<String>,
    )

    /**
     * The launcher adds a preview card to Watch Next as a WATCHLIST row that copies the preview
     * program's provider id. This app only writes CONTINUE and NEXT rows and never gives one of them
     * a preview id, so either sign identifies a card the user added. The stored program id map cannot
     * tell the two apart because it also records rows that were added by hand.
     */
    internal fun isUserAddedRow(row: WatchNextRow): Boolean =
        row.watchNextType == TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_WATCHLIST ||
            row.providerId.startsWith("ch:") ||
            row.providerId.startsWith("game:")

    internal fun planUserAddedRows(
        rows: List<WatchNextRow>,
        isAllowed: (WatchNextRow) -> Boolean,
    ): UserAddedPlan {
        val deletes = ArrayList<Long>()
        val seen = HashSet<String>()
        val keptTargets = HashSet<String>()
        for (row in rows) {
            if (!isUserAddedRow(row)) continue
            val target = userAddedChannelId(row)?.let { "channel:$it" }
                ?: row.target?.let(TvDeepLinkParser::resolveProviderIdFromDeepLinkTarget)
            val identity = row.providerId.ifBlank { target ?: "row:${row.rowId}" }
            if (!isAllowed(row) || !seen.add(identity)) {
                deletes.add(row.rowId)
            } else if (target != null) {
                keptTargets.add(target)
            }
        }
        return UserAddedPlan(deletes, keptTargets)
    }

    /** Same fail-closed rule as [filterWatchNextForProfile], for a card that has no progress row behind it. */
    internal fun isUserAddedRowAllowed(
        row: WatchNextRow,
        iptvLiveEnabled: Boolean,
        activeProfile: UserProfileEntity?,
        rules: ParentRules,
        channelsById: Map<String, ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        sourceTypes: Map<String, String>,
    ): Boolean {
        if (!iptvLiveEnabled || activeProfile == null) return false
        val channel = userAddedChannelId(row)?.let { channelsById[it] }
        if (channel == null) {
            return TvHomeChannelPublisher.mayKeepUnresolvedCard(activeProfile, rules)
        }
        val customGroup = channelPrefs[channel.channelId]?.customGroup
        return ParentalGate.allowsChannel(channel, rules, customGroup) &&
            ProfileController.allowsChannel(channel, activeProfile, customGroup, sourceTypes[channel.sourceId])
    }

    private fun userAddedChannelId(row: WatchNextRow): String? =
        (row.target as? TvHomeChannelPublisher.DeepLinkTarget.Channel)?.channelId
            ?: row.providerId.takeIf { it.startsWith("ch:") }?.removePrefix("ch:")?.takeIf { it.isNotBlank() }

    private fun groupByProviderId(rows: List<WatchNextRow>): Map<String, List<Long>> =
        rows.filter { it.providerId.isNotBlank() }.groupBy({ it.providerId }, { it.rowId })

    private suspend fun queryWatchNextPrograms(resolver: ContentResolver): Map<String, List<Long>> =
        groupByProviderId(queryWatchNextRows(resolver))

    internal suspend fun <T> readCompleteShelf(query: () -> T): T {
        try {
            return query()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Discard even a partially read cursor. No provider writes have begun.
            invalidateWatchNextHashes()
            kotlinx.coroutines.delay(200L)
            return query()
        }
    }

    private suspend fun queryWatchNextRows(resolver: ContentResolver): List<WatchNextRow> = readCompleteShelf {
        val result = ArrayList<WatchNextRow>()
        val projection = arrayOf(
            TvContractCompat.WatchNextPrograms._ID,
            TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
            TvContractCompat.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE,
            TvContractCompat.WatchNextPrograms.COLUMN_INTENT_URI,
        )
        checkNotNull(resolver.query(TvContractCompat.WatchNextPrograms.CONTENT_URI, projection, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.isNull(0)) continue
                val intentUri = if (cursor.isNull(3)) "" else cursor.getString(3).orEmpty()
                result.add(
                    WatchNextRow(
                        rowId = cursor.getLong(0),
                        providerId = if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty(),
                        watchNextType = if (cursor.isNull(2)) null else cursor.getInt(2),
                        target = intentUri.takeIf { it.isNotBlank() }?.let { TvDeepLinkParser.parseDeepLink(it.toUri()) },
                    ),
                )
            }
        }
        result
    }
}
