package com.dialbird.app.vm.ux

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.SyncedUxSettings
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.store.ParentalSessionCoordinator
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.IntroDbSegmentType
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlin.concurrent.Volatile

/** TMDB enrichment & cast filter, synced UX preferences, DoH, IntroDB, and per-VOD caption offsets. */
internal class UxPreferencesDelegate(
    private val ctx: UxSharedContext,
    private val continueWatching: UnifiedContinueWatchingProjector,
    introDbClientOverride: IntroDbClient?,
) {
    @Volatile
    private var tmdbEnrichJob: Job? = null
    private val tmdbConfigMutex = Mutex()
    private val tmdbTokenGen = VmAtomicLong(0L)
    private var introDbLookupJob: Job? = null

    private val captionOffsetLock = SynchronizedObject()
    private val captionOffsetFlushLock = SynchronizedObject()
    private var captionOffsetMapLoaded = false
    private val cachedCaptionOffsets = LinkedHashMap<String, Int>()
    private val pendingCaptionOffsets = LinkedHashMap<String, Int>()
    private var captionOffsetPersistJob: Job? = null

    private val vodMetadataEnricher: VodMetadataEnricher by lazy {
        VodMetadataEnricher(
            cacheDao = ctx.db.vodMetadataCacheDao(),
            secretProvider = ctx.secretStore,
            httpClient = ctx.httpClient,
            tmdbConfigProvider = { ctx.tmdbSecretStore.getTmdbConfig() },
        )
    }

    private val introDbClient: IntroDbClient by lazy {
        introDbClientOverride ?: IntroDbClient(
            httpClient = ctx.httpClient,
            enabledProvider = {
                val st = ctx.ui.value
                st.introDbEnabled && st.enabledModules.iptvVod && st.iptvVodEnabled
            },
            isOnlineProvider = { ctx.host.isHostForeground() },
        )
    }

    // ==================== OPT-IN TMDB ENRICHMENT & CAST FILTER ====================

    private fun refreshConfiguredSecretsForRedaction(tmdbOverride: TmdbConfig?) {
        runCatching {
            StreamUrlResolver.refreshConfiguredSecrets(ctx.secretStore, tmdbConfig = tmdbOverride ?: ctx.tmdbSecretStore.getTmdbConfig())
        }
    }

    // A startup or restore snapshot may predate a user edit. Re-read and publish
    // under the same lock as the setter so no stale snapshot can overwrite it.
    suspend fun refreshTmdbConfiguration() = withContext(ctx.ioDispatcher) {
        tmdbConfigMutex.withLock {
            val cfg = runSuspendCatching { ctx.tmdbSecretStore.getTmdbConfig() }.getOrNull() ?: return@withLock
            withContext(ctx.mainImmediate) {
                ctx.ui.update { it.copy(tmdbConfigured = cfg.isConfigured) }
            }
        }
    }

    fun setTmdbReadToken(token: String) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val clean = token.trim()
        if (clean.isEmpty()) {
            tmdbEnrichJob?.cancel()
            tmdbEnrichJob = null
        }
        val myGen = tmdbTokenGen.incrementAndGet()
        ctx.scope.launch(ctx.ioDispatcher) {
            tmdbConfigMutex.withLock {
                if (tmdbTokenGen.get() != myGen) return@withLock
                if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
                    withContext(ctx.mainImmediate) {
                        ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                    }
                    return@withLock
                }
                if (clean.isEmpty()) {
                    val cleared = runSuspendCatching { ctx.tmdbSecretStore.clearTmdbConfig() }.isSuccess
                    if (!cleared) {
                        withContext(ctx.mainImmediate) {
                            ctx.showToast(ctx.str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                        }
                        return@withLock
                    }
                    refreshConfiguredSecretsForRedaction(TmdbConfig())
                    withContext(ctx.mainImmediate) {
                        if (tmdbTokenGen.get() == myGen) {
                            ctx.ui.update { it.copy(tmdbConfigured = false) }
                            ctx.showToast(ctx.str(VmStringKey.TMDB_KEY_CLEARED))
                        }
                    }
                    return@withLock
                }
                val cfg = TmdbConfig(enabled = true, apiReadAccessToken = clean)
                val saved = runSuspendCatching { ctx.tmdbSecretStore.setTmdbConfig(cfg) }.isSuccess
                if (!saved) {
                    withContext(ctx.mainImmediate) {
                        ctx.showToast(ctx.str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                    }
                    return@withLock
                }
                refreshConfiguredSecretsForRedaction(cfg)
                withContext(ctx.mainImmediate) {
                    if (tmdbTokenGen.get() == myGen) {
                        ctx.ui.update { it.copy(tmdbConfigured = cfg.isConfigured) }
                        ctx.showToast(ctx.str(VmStringKey.TMDB_KEY_SAVED))
                    }
                }
            }
        }
    }

    fun cancelTmdbEnrichment() {
        tmdbEnrichJob?.cancel()
        tmdbEnrichJob = null
    }

    fun enrichVodMetadata(kind: VodKind, title: String, year: String = "") {
        if (!ctx.ui.value.enabledModules.hasAnyVod) return
        val prev = tmdbEnrichJob
        prev?.cancel()
        tmdbEnrichJob = ctx.scope.launch {
            enrichVodMetadataNow(kind, title, year)
        }
    }

    suspend fun enrichVodMetadataNow(
        kind: VodKind,
        title: String,
        year: String = "",
    ): VodMetadataCacheEntity? {
        if (!ctx.ui.value.enabledModules.hasAnyVod) return null
        val cleanTitle = VodMetadataEnricher.cleanSearchTitle(title)
        if (cleanTitle.isEmpty()) return null
        val key = VodMetadataEnricher.buildCacheKey(kind, title, year)
        val entry = withContext(ctx.ioDispatcher) {
            vodMetadataEnricher.enrichOrGetCached(kind = kind, title = title, year = year)
        } ?: return null
        withContext(ctx.mainImmediate) {
            ctx.ui.update { cur ->
                val nextMap = LinkedHashMap<String, VodMetadataCacheEntity>(cur.tmdbMetadataByKey.size + 2)
                nextMap.putAll(cur.tmdbMetadataByKey)
                nextMap.remove(entry.cacheKey)
                nextMap[entry.cacheKey] = entry
                nextMap.remove(key)
                nextMap[key] = entry
                while (nextMap.size > MAX_TMDB_METADATA_CACHE_ENTRIES) {
                    val oldest = nextMap.keys.firstOrNull() ?: break
                    nextMap.remove(oldest)
                }
                cur.copy(tmdbMetadataByKey = nextMap)
            }
        }
        return entry
    }

    fun filterVodByPerson(personName: String) {
        ctx.ui.update { it.copy(personFilterQuery = personName.trim()) }
    }

    fun vodMatchesPersonFilter(
        kind: VodKind,
        title: String,
        year: String = "",
        castCsv: String = "",
        directorCsv: String = "",
    ): Boolean {
        val q = ctx.ui.value.personFilterQuery.trim()
        if (q.isEmpty()) return true
        if (VodMetadataEnricher.matchesPerson(castCsv, directorCsv, q)) return true
        val cacheKey = VodMetadataEnricher.buildCacheKey(kind, title, year)
        val cached = ctx.ui.value.tmdbMetadataByKey[cacheKey]
            ?: ctx.ui.value.tmdbMetadataByKey[VodMetadataEnricher.buildCacheKey(kind, title, "")]
            ?: return false
        return VodMetadataEnricher.matchesPerson(cached, q)
    }

    fun filteredIptvVodItems(): List<VodCatalogItem> {
        val st = ctx.ui.value
        val q = st.personFilterQuery.trim()
        if (q.isEmpty()) return st.iptvVod.items
        return st.iptvVod.items.filter { item ->
            vodMatchesPersonFilter(
                kind = item.kind,
                title = item.title,
                year = item.year,
            )
        }
    }

    fun filteredJellyfinBrowseItems(): List<JellyfinItem> {
        val st = ctx.ui.value
        val q = st.personFilterQuery.trim()
        if (q.isEmpty()) return st.jellyfin.browseItems
        return st.jellyfin.browseItems.filter { item ->
            val kind = if (item.type.equals("Series", ignoreCase = true) ||
                item.type.equals("Episode", ignoreCase = true)
            ) {
                VodKind.SERIES
            } else {
                VodKind.MOVIE
            }
            val year = item.productionYear?.toString().orEmpty()
            val title = item.seriesName.ifBlank { item.name }
            vodMatchesPersonFilter(kind = kind, title = title, year = year)
        }
    }

    // ==================== SYNCED UX SETTINGS & PROFILE PREFS ====================

    private fun updateUxSettings(transform: (SyncedUxSettings) -> SyncedUxSettings): SyncedUxSettings? {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return null
        }
        val now = ctx.nowMs()
        val current = UxPreferencesStore.readUxSettings(ctx.prefs)
        val written = UxPreferencesStore.writeUxSettings(ctx.prefs, transform(current), updatedAtMs = now, commit = false)
        IptvHttpClient.configureDoh(written.dohEnabled, written.dohProvider)
        ctx.ui.update { cur ->
            val next = cur.copy(
                showFormatBadges = written.showFormatBadges,
                subUseMargins = written.subUseMargins,
                simpleTvMode = written.simpleTvMode,
                rewindOnResumeSec = written.rewindOnResumeSec,
                watchedThresholdPercent = written.watchedThresholdPercent,
                dohEnabled = written.dohEnabled,
                dohProvider = DohProvider.fromId(written.dohProvider),
            )
            next.copy(unifiedContinueWatching = continueWatching.computeUnifiedContinueWatching(next))
        }
        return written
    }

    fun setShowFormatBadges(enabled: Boolean) {
        updateUxSettings { it.copy(showFormatBadges = enabled) }
    }

    fun setSubUseMargins(enabled: Boolean) {
        updateUxSettings { it.copy(subUseMargins = enabled) }
    }

    fun setSimpleTvMode(enabled: Boolean) {
        updateUxSettings { it.copy(simpleTvMode = enabled) }
    }

    fun setRewindOnResumeSec(seconds: Int) {
        updateUxSettings { it.copy(rewindOnResumeSec = seconds.coerceIn(0, 30)) }
    }

    fun setWatchedThresholdPercent(percent: Int) {
        updateUxSettings { it.copy(watchedThresholdPercent = percent.coerceIn(75, 98)) }
    }

    fun setDohSettings(enabled: Boolean, provider: DohProvider) {
        updateUxSettings { it.copy(dohEnabled = enabled, dohProvider = provider.id) }
    }

    fun setIntroDbEnabled(enabled: Boolean) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        ctx.prefs.edit { putBoolean("introdb_enabled", enabled) }
        if (!enabled) {
            cancelIntroDbLookup()
            introDbClient.clearCache()
        }
        ctx.ui.update { cur ->
            cur.copy(
                introDbEnabled = enabled,
                singlePlayer = if (enabled) {
                    cur.singlePlayer
                } else {
                    cur.singlePlayer.copy(
                        activeIntroDbSegments = emptyList(),
                        activeMediaSegments = cur.singlePlayer.activeMediaSegments.filterNot { it.id.startsWith("introdb_") },
                    )
                },
            )
        }
    }

    fun setHideUnstartedEpisodeSpoilers(enabled: Boolean) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val prev = ctx.ui.value.hideUnstartedEpisodeSpoilers
        ctx.prefs.edit { putBoolean("hide_unstarted_episode_spoilers", enabled) }
        ctx.ui.update { cur -> cur.copy(hideUnstartedEpisodeSpoilers = enabled) }
        if (prev != enabled) {
            ctx.host.republishWatchNextForPreferenceChange()
        }
    }

    fun reloadUxAndProfilePrefs(profileId: String) {
        val cleanPid = profileId.trim().ifEmpty { UserProfileEntity.DEFAULT_ID }
        val ux = UxPreferencesStore.readUxSettings(ctx.prefs)
        IptvHttpClient.configureDoh(ux.dohEnabled, ux.dohProvider)
        val watchlistBeforeRead = ctx.ui.value.vodWatchlist
        val followedBeforeRead = ctx.ui.value.followedProgrammes
        val watchlist = UxPreferencesStore.readVodWatchlist(ctx.prefs, profileId = cleanPid)
        val followed = UxPreferencesStore.readFollowedProgrammes(ctx.prefs, profileId = cleanPid)
        val speedHistory = UxPreferencesStore.readSpeedTestHistory(ctx.prefs)
        ctx.ui.update { cur ->
            val next = cur.copy(
                showFormatBadges = ux.showFormatBadges,
                subUseMargins = ux.subUseMargins,
                simpleTvMode = ux.simpleTvMode,
                rewindOnResumeSec = ux.rewindOnResumeSec,
                watchedThresholdPercent = ux.watchedThresholdPercent,
                dohEnabled = ux.dohEnabled,
                dohProvider = DohProvider.fromId(ux.dohProvider),
                vodWatchlist = if (cur.activeProfile.id == cleanPid && cur.vodWatchlist === watchlistBeforeRead) {
                    ParentalSessionCoordinator.visibleWatchlist(watchlist, cur)
                } else cur.vodWatchlist,
                followedProgrammes = if (cur.activeProfile.id == cleanPid && cur.followedProgrammes === followedBeforeRead) {
                    followed
                } else cur.followedProgrammes,
                speedTest = cur.speedTest.copy(
                    lastResult = speedHistory.firstOrNull(),
                    history = speedHistory,
                ),
            )
            next.copy(unifiedContinueWatching = continueWatching.computeUnifiedContinueWatching(next))
        }
    }

    // ==================== OPT-IN INTRODB SEGMENT LOOKUP ====================

    fun launchIntroDbLookupIfEnabled(item: VodCatalogItem, episode: VodEpisodeItem? = null) {
        if (!ctx.ui.value.introDbEnabled) return
        introDbLookupJob?.cancel()
        introDbLookupJob = ctx.scope.launch(ctx.ioDispatcher) {
            lookupIntroDbSegmentsForIptvVod(item, episode)
        }
    }

    fun cancelIntroDbLookup() {
        introDbLookupJob?.cancel()
        introDbLookupJob = null
    }

    suspend fun lookupIntroDbSegmentsForIptvVod(
        item: VodCatalogItem,
        episode: VodEpisodeItem? = null,
        imdbId: String? = null,
        tmdbId: Int? = null,
    ): List<IntroDbSegment> {
        val st = ctx.ui.value
        if (!st.introDbEnabled || !st.enabledModules.iptvVod || !st.iptvVodEnabled) {
            return emptyList()
        }
        val effectiveCat = ctx.host.resolveVodCategoryName(item, st)
        if (!ParentalGate.allowsVodItem(
                categoryName = effectiveCat,
                rules = st.effectiveParentRules,
                contentRating = item.rating,
                isAdult = item.isAdult,
            ) ||
            !ProfileController.allowsVodCategory(effectiveCat, st.activeProfile)
        ) {
            return emptyList()
        }
        val resolvedTmdbId = tmdbId ?: run {
            val cacheKey = VodMetadataEnricher.buildCacheKey(item.kind, item.title, item.year)
            st.tmdbMetadataByKey[cacheKey]?.tmdbId
                ?: withContext(ctx.ioDispatcher) {
                    runSuspendCatching { ctx.db.vodMetadataCacheDao().getByKey(cacheKey)?.tmdbId }.getOrNull()
                }
        }
        val resolvedImdbId = imdbId ?: withContext(ctx.ioDispatcher) {
            runSuspendCatching {
                vodMetadataEnricher.resolveImdbId(item.kind, item.title, item.year, resolvedTmdbId)
            }.getOrNull()
        } ?: return emptyList()
        if (!ctx.ui.value.introDbEnabled) return emptyList()
        val segments = introDbClient.fetchSegments(
            imdbId = resolvedImdbId,
            tmdbId = resolvedTmdbId,
            season = episode?.seasonNumber,
            episode = episode?.episodeNumber,
        )
        if (segments.isNotEmpty()) {
            val mapped = segments.mapIndexed { idx, seg ->
                JellyfinMediaSegment(
                    id = "introdb_${item.id}_${episode?.id.orEmpty()}_$idx",
                    type = when (seg.type) {
                        IntroDbSegmentType.INTRO -> MediaSegmentType.INTRO
                        IntroDbSegmentType.OUTRO -> MediaSegmentType.OUTRO
                        IntroDbSegmentType.RECAP -> MediaSegmentType.RECAP
                        IntroDbSegmentType.PREVIEW -> MediaSegmentType.PREVIEW
                    },
                    startMs = seg.startMs,
                    endMs = seg.endMs,
                )
            }
            withContext(ctx.mainImmediate) {
                val curTarget = ctx.host.activeTarget as? ActivePlaybackTarget.IptvVodItem
                val targetItemId = episode?.id ?: item.id
                if (curTarget != null && curTarget.item.sourceId == item.sourceId &&
                    curTarget.item.id == item.id && (curTarget.episode?.id ?: curTarget.item.id) == targetItemId
                ) {
                    ctx.ui.update { cur ->
                        if (!cur.introDbEnabled || !cur.enabledModules.iptvVod || !cur.iptvVodEnabled ||
                            !cur.singlePlayer.isIptvVodPlayback || cur.activeProfile.id != st.activeProfile.id
                        ) return@update cur
                        cur.copy(
                            singlePlayer = cur.singlePlayer.copy(
                                activeIntroDbSegments = segments,
                                activeMediaSegments = mapped,
                            ),
                        )
                    }
                }
            }
        }
        return segments
    }

    // ==================== PER-VOD CAPTION OFFSET PERSISTENCE ====================

    fun warmCaptionOffsetsOnIo() {
        synchronized(captionOffsetLock) {
            if (!captionOffsetMapLoaded) {
                cachedCaptionOffsets.clear()
                cachedCaptionOffsets.putAll(readVodCaptionOffsetMapFromPrefs())
                captionOffsetMapLoaded = true
            }
        }
    }

    private fun readVodCaptionOffsetMapFromPrefs(): LinkedHashMap<String, Int> {
        val raw = ctx.prefs.getString(KEY_VOD_CAPTION_OFFSETS_JSON, null)?.takeIf { it.isNotBlank() }
            ?: return LinkedHashMap()
        return runCatching {
            val decoded = ctx.prefJson.decodeFromString<Map<String, Int>>(raw)
            LinkedHashMap<String, Int>(decoded.size).apply {
                decoded.entries.take(500).forEach { (k, v) ->
                    if (k.isNotBlank()) put(k, v.coerceIn(-10_000, 10_000))
                }
            }
        }.getOrElse { LinkedHashMap() }
    }

    private fun readVodCaptionOffsetMs(scopeKey: String): Long {
        if (scopeKey.isBlank()) return 0L
        synchronized(captionOffsetLock) {
            pendingCaptionOffsets[scopeKey]?.let { return it.coerceIn(-10_000, 10_000).toLong() }
            ctx.host.getVodCaptionOffsetMs(scopeKey)?.let { return it.coerceIn(-10_000, 10_000).toLong() }
            if (!captionOffsetMapLoaded) {
                cachedCaptionOffsets.clear()
                cachedCaptionOffsets.putAll(readVodCaptionOffsetMapFromPrefs())
                captionOffsetMapLoaded = true
            }
            return (cachedCaptionOffsets[scopeKey] ?: 0).coerceIn(-10_000, 10_000).toLong()
        }
    }

    private fun writeVodCaptionOffsetMs(scopeKey: String, offsetMs: Long) {
        if (scopeKey.isBlank()) return
        val clamped = offsetMs.coerceIn(-10_000L, 10_000L).toInt()
        synchronized(captionOffsetLock) {
            if (captionOffsetMapLoaded) {
                cachedCaptionOffsets.remove(scopeKey)
                if (clamped != 0) {
                    while (cachedCaptionOffsets.size >= 500) {
                        val oldestKey = cachedCaptionOffsets.keys.firstOrNull() ?: break
                        cachedCaptionOffsets.remove(oldestKey)
                    }
                    cachedCaptionOffsets[scopeKey] = clamped
                }
            }
            pendingCaptionOffsets[scopeKey] = clamped
            captionOffsetPersistJob?.cancel()
            captionOffsetPersistJob = ctx.scope.launch(ctx.ioDispatcher) {
                delay(150)
                flushPendingCaptionOffsetsLocked(commitSync = true)
            }
        }
    }

    private fun flushPendingCaptionOffsetsLocked(commitSync: Boolean) {
        synchronized(captionOffsetFlushLock) {
            val batch: Map<String, Int> = synchronized(captionOffsetLock) {
                if (pendingCaptionOffsets.isEmpty()) return
                LinkedHashMap(pendingCaptionOffsets).also { pendingCaptionOffsets.clear() }
            }
            for ((key, value) in batch) {
                ctx.host.saveVodCaptionOffsetMs(key, value)
            }
            val map = readVodCaptionOffsetMapFromPrefs()
            for ((key, value) in batch) {
                map.remove(key)
                if (value != 0) {
                    while (map.size >= 500) {
                        val oldestKey = map.keys.firstOrNull() ?: break
                        map.remove(oldestKey)
                    }
                    map[key] = value
                }
            }
            synchronized(captionOffsetLock) {
                cachedCaptionOffsets.clear()
                cachedCaptionOffsets.putAll(map)
                captionOffsetMapLoaded = true
            }
            ctx.prefs.edit(commit = commitSync) {
                putString(KEY_VOD_CAPTION_OFFSETS_JSON, ctx.prefJson.encodeToString(map.toMap()))
            }
        }
    }

    fun setCaptionStyle(style: CaptionStylePrefs) {
        val normalized = style.normalized()
        val scopedKey = ctx.host.activeVodCaptionScopeKey()
        if (scopedKey != null) {
            writeVodCaptionOffsetMs(scopedKey, normalized.offsetMs)
            val globalSafe = normalized.copy(offsetMs = ctx.host.readGlobalCaptionStyle().offsetMs)
            ctx.scope.launch(ctx.ioDispatcher) {
                ctx.prefs.edit { putString("caption_style_json", ctx.prefJson.encodeToString(globalSafe)) }
            }
        } else {
            val encoded = ctx.prefJson.encodeToString(normalized)
            ctx.scope.launch(ctx.ioDispatcher) {
                ctx.prefs.edit { putString("caption_style_json", encoded) }
            }
        }
        ctx.host.updateCaptionOffsetMs(normalized.offsetMs)
        ctx.ui.update { it.copy(captionStyle = normalized) }
    }

    fun setVodCaptionOffsetMs(offsetMs: Long) {
        val clamped = offsetMs.coerceIn(-10_000L, 10_000L)
        setCaptionStyle(ctx.ui.value.captionStyle.copy(offsetMs = clamped))
    }

    fun resetCaptionStyle() = setCaptionStyle(CaptionStylePrefs())

    fun syncCaptionOffsetForActiveTarget() {
        val scopedKey = ctx.host.activeVodCaptionScopeKey()
        val effectiveOffsetMs = if (scopedKey != null) {
            readVodCaptionOffsetMs(scopedKey)
        } else {
            ctx.host.readGlobalCaptionStyle().offsetMs
        }
        ctx.host.updateCaptionOffsetMs(effectiveOffsetMs)
        ctx.ui.update { cur ->
            if (cur.captionStyle.offsetMs == effectiveOffsetMs) cur
            else cur.copy(captionStyle = cur.captionStyle.copy(offsetMs = effectiveOffsetMs))
        }
    }

    fun onCleared() {
        tmdbEnrichJob?.cancel()
        tmdbEnrichJob = null
        introDbLookupJob?.cancel()
        introDbLookupJob = null
        captionOffsetPersistJob?.cancel()
        captionOffsetPersistJob = null
        // Use non-blocking async commit on teardown so Main is never stalled on disk fsync.
        runCatching { flushPendingCaptionOffsetsLocked(commitSync = false) }
    }

    companion object {
        private const val MAX_TMDB_METADATA_CACHE_ENTRIES = 256
        private const val KEY_VOD_CAPTION_OFFSETS_JSON = "vod_caption_offsets_json"
    }
}
