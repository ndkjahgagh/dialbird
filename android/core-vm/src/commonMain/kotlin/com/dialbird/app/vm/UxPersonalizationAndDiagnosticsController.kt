package com.dialbird.app.vm

import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.CatchupDiagnosticsState
import com.dialbird.app.ChannelDiagnostics30sReport
import com.dialbird.app.ChannelDiagnostics30sSample
import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.FollowedProgrammeMatch
import com.dialbird.app.MainUiState
import com.dialbird.app.SpeedTestUiState
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.SyncedUxSettings
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.VodWatchlistItem
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmElapsedRealtimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import com.dialbird.app.vod.IntroDbClient
import com.dialbird.app.vod.IntroDbSegment
import com.dialbird.app.vod.IntroDbSegmentType
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Host callbacks required by [UxPersonalizationAndDiagnosticsController]. */
interface UxPersonalizationHost {
    val activeTarget: ActivePlaybackTarget?
    fun isHostForeground(): Boolean
    fun allowsChannelWithPrefs(
        channel: ChannelEntity,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity>,
    ): Boolean
    fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String
    fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity
    suspend fun scheduleFollowedProgrammeRecording(
        channel: ChannelEntity,
        title: String,
        startEpochSec: Long,
        endEpochSec: Long,
    ): Boolean
    fun canAccessRecording(recording: Recording): Boolean
    fun resolveVodCategoryName(item: VodCatalogItem, state: MainUiState): String
    fun resolveJellyfinViewName(item: JellyfinItem, state: MainUiState): String
    fun openPlexPlayback(item: PlexMediaItem, startOver: Boolean)
    fun openJellyfinPlayback(item: JellyfinItem, startOver: Boolean)
    fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean)
    fun captureCurrentDiagnostics(slotIndex: Int = 0): StreamDiagnosticsSnapshot?
    fun getVodCaptionOffsetMs(scopeKey: String): Int?
    fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int)
    fun updateCaptionOffsetMs(offsetMs: Long)
    fun activeVodCaptionScopeKey(): String?
    fun readGlobalCaptionStyle(): CaptionStylePrefs
}

/**
 * Domain controller for UX personalization, VOD watchlist, followed programmes,
 * TMDB metadata enrichment & cast filtering, opt-in IntroDB segment lookup,
 * unified continue watching, per-VOD caption offset persistence, network speed tests,
 * catch-up readiness diagnostics, and 30-second live stream diagnostics.
 */
class UxPersonalizationAndDiagnosticsController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val prefs: PreferencesStore,
    private val dbProvider: () -> DialbirdDatabase,
    private val secretStore: SourceSecretProvider,
    private val tmdbSecretStore: TmdbSecretStore,
    private val httpClient: IptvHttpClient,
    private val host: UxPersonalizationHost,
    private val toasts: ToastController,
    private val strings: Strings,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMs: () -> Long = { vmCurrentTimeMs() },
    private val elapsedMs: () -> Long = { vmElapsedRealtimeMs() },
    introDbClientOverride: IntroDbClient? = null,
    private val speedTestRunnerOverride: (suspend (String?, String?) -> SpeedTestHistoryEntry?)? = null,
) : DomainController(parent) {
    private val db: DialbirdDatabase get() = dbProvider()
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private var tmdbEnrichJob: Job? = null
    private var followedEvalJob: Job? = null
    private var introDbLookupJob: Job? = null
    private var speedTestJob: Job? = null
    private val diagnosticsGeneration = VmAtomicLong()
    private var diagnostics30sJob: Job? = null
    private var catchupDiagnosticsJob: Job? = null

    private val followedDedupLock = SynchronizedObject()
    private val notifiedFollowedKeys = LinkedHashSet<String>()
    private val scheduledFollowedDvrKeys = LinkedHashSet<String>()
    private val inFlightFollowedDvrKeys = HashSet<String>()

    private val captionOffsetLock = SynchronizedObject()
    private val captionOffsetFlushLock = SynchronizedObject()
    private var captionOffsetMapLoaded = false
    private val cachedCaptionOffsets = LinkedHashMap<String, Int>()
    private val pendingCaptionOffsets = LinkedHashMap<String, Int>()
    private var captionOffsetPersistJob: Job? = null

    private val _channelDiagnostics30sFlow = MutableStateFlow(ChannelDiagnostics30sState())
    val channelDiagnostics30sFlow: StateFlow<ChannelDiagnostics30sState> = _channelDiagnostics30sFlow.asStateFlow()

    private val vodMetadataEnricher: VodMetadataEnricher by lazy {
        VodMetadataEnricher(
            cacheDao = db.vodMetadataCacheDao(),
            secretProvider = secretStore,
            httpClient = httpClient,
            tmdbConfigProvider = { tmdbSecretStore.getTmdbConfig() },
        )
    }

    private val introDbClient: IntroDbClient by lazy {
        introDbClientOverride ?: IntroDbClient(
            httpClient = httpClient,
            enabledProvider = {
                val st = ui.value
                st.introDbEnabled && st.enabledModules.iptvVod && st.iptvVodEnabled
            },
            isOnlineProvider = { host.isHostForeground() },
        )
    }

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)

    // ==================== OPT-IN TMDB ENRICHMENT & CAST FILTER ====================

    fun setTmdbReadToken(token: String) {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val clean = token.trim()
        if (clean.isEmpty()) {
            tmdbEnrichJob?.cancel()
            tmdbEnrichJob = null
            runCatching { tmdbSecretStore.clearTmdbConfig() }
                .onFailure {
                    showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                    return
                }
            ui.update { it.copy(tmdbConfigured = false) }
            showToast(str(VmStringKey.TMDB_KEY_CLEARED))
            return
        }
        val cfg = TmdbConfig(enabled = true, apiReadAccessToken = clean)
        runCatching { tmdbSecretStore.setTmdbConfig(cfg) }
            .onFailure {
                showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                return
            }
        ui.update { it.copy(tmdbConfigured = cfg.isConfigured) }
        showToast(str(VmStringKey.TMDB_KEY_SAVED))
    }

    fun cancelTmdbEnrichment() {
        tmdbEnrichJob?.cancel()
        tmdbEnrichJob = null
    }

    fun enrichVodMetadata(kind: VodKind, title: String, year: String = "") {
        if (!ui.value.enabledModules.hasAnyVod) return
        val prev = tmdbEnrichJob
        prev?.cancel()
        tmdbEnrichJob = scope.launch {
            enrichVodMetadataNow(kind, title, year)
        }
    }

    suspend fun enrichVodMetadataNow(
        kind: VodKind,
        title: String,
        year: String = "",
    ): VodMetadataCacheEntity? {
        if (!ui.value.enabledModules.hasAnyVod && !ui.value.tmdbConfigured) return null
        val cleanTitle = VodMetadataEnricher.cleanSearchTitle(title)
        if (cleanTitle.isEmpty()) return null
        val key = VodMetadataEnricher.buildCacheKey(kind, title, year)
        val entry = withContext(ioDispatcher) {
            vodMetadataEnricher.enrichOrGetCached(kind = kind, title = title, year = year)
        } ?: return null
        withContext(mainImmediate) {
            ui.update { cur ->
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
        ui.update { it.copy(personFilterQuery = personName.trim()) }
    }

    fun vodMatchesPersonFilter(
        kind: VodKind,
        title: String,
        year: String = "",
        castCsv: String = "",
        directorCsv: String = "",
    ): Boolean {
        val q = ui.value.personFilterQuery.trim()
        if (q.isEmpty()) return true
        if (VodMetadataEnricher.matchesPerson(castCsv, directorCsv, q)) return true
        val cacheKey = VodMetadataEnricher.buildCacheKey(kind, title, year)
        val cached = ui.value.tmdbMetadataByKey[cacheKey]
            ?: ui.value.tmdbMetadataByKey[VodMetadataEnricher.buildCacheKey(kind, title, "")]
            ?: return false
        return VodMetadataEnricher.matchesPerson(cached, q)
    }

    fun filteredIptvVodItems(): List<VodCatalogItem> {
        val st = ui.value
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
        val st = ui.value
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

    private fun updateUxSettings(transform: (SyncedUxSettings) -> SyncedUxSettings): SyncedUxSettings {
        val now = nowMs()
        val current = UxPreferencesStore.readUxSettings(prefs)
        val written = UxPreferencesStore.writeUxSettings(prefs, transform(current), updatedAtMs = now)
        IptvHttpClient.configureDoh(written.dohEnabled, written.dohProvider)
        ui.update { cur ->
            val next = cur.copy(
                showFormatBadges = written.showFormatBadges,
                subUseMargins = written.subUseMargins,
                simpleTvMode = written.simpleTvMode,
                rewindOnResumeSec = written.rewindOnResumeSec,
                watchedThresholdPercent = written.watchedThresholdPercent,
                dohEnabled = written.dohEnabled,
                dohProvider = DohProvider.fromId(written.dohProvider),
            )
            next.copy(unifiedContinueWatching = computeUnifiedContinueWatching(next))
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

    fun setDohSettings(enabled: Boolean, providerId: String) {
        setDohSettings(enabled, DohProvider.fromId(providerId))
    }

    fun setIntroDbEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("introdb_enabled", enabled) }
        if (!enabled) {
            cancelIntroDbLookup()
            introDbClient.clearCache()
        }
        ui.update { cur ->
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

    fun reloadUxAndProfilePrefs(profileId: String) {
        val cleanPid = profileId.trim().ifEmpty { UserProfileEntity.DEFAULT_ID }
        val ux = UxPreferencesStore.readUxSettings(prefs)
        IptvHttpClient.configureDoh(ux.dohEnabled, ux.dohProvider)
        val watchlist = UxPreferencesStore.readVodWatchlist(prefs, profileId = cleanPid)
        val followed = UxPreferencesStore.readFollowedProgrammes(prefs, profileId = cleanPid)
        val speedHistory = UxPreferencesStore.readSpeedTestHistory(prefs)
        ui.update { cur ->
            val next = cur.copy(
                showFormatBadges = ux.showFormatBadges,
                subUseMargins = ux.subUseMargins,
                simpleTvMode = ux.simpleTvMode,
                rewindOnResumeSec = ux.rewindOnResumeSec,
                watchedThresholdPercent = ux.watchedThresholdPercent,
                dohEnabled = ux.dohEnabled,
                dohProvider = DohProvider.fromId(ux.dohProvider),
                vodWatchlist = watchlist,
                followedProgrammes = followed,
                speedTest = cur.speedTest.copy(
                    lastResult = speedHistory.firstOrNull(),
                    history = speedHistory,
                ),
            )
            next.copy(unifiedContinueWatching = computeUnifiedContinueWatching(next))
        }
    }

    // ==================== VOD WATCHLIST ====================

    fun buildVodWatchlistKey(itemId: String, kind: String, sourceId: String = ""): String {
        val cleanKind = kind.trim().lowercase().ifEmpty { "vod" }
        val cleanSource = sourceId.trim()
        val cleanId = itemId.trim()
        return if (cleanSource.isNotEmpty()) "$cleanKind:$cleanSource:$cleanId" else "$cleanKind:$cleanId"
    }

    fun isInVodWatchlist(itemId: String, kind: String, sourceId: String = ""): Boolean {
        val cleanId = itemId.trim()
        val cleanKind = kind.trim()
        val cleanSrc = sourceId.trim()
        if (cleanId.isEmpty()) return false
        val canonicalKey = buildVodWatchlistKey(cleanId, cleanKind, cleanSrc)
        val legacyKey = "${cleanKind.lowercase()}:$cleanId"
        return ui.value.vodWatchlist.any { item ->
            !item.deleted && (
                item.itemKey == canonicalKey ||
                    item.itemKey == legacyKey ||
                    (item.itemId == cleanId &&
                        item.itemKind.equals(cleanKind, ignoreCase = true) &&
                        (cleanSrc.isEmpty() || item.sourceId.isEmpty() || item.sourceId == cleanSrc))
                )
        }
    }

    fun isInVodWatchlist(itemKey: String): Boolean {
        val cleanKey = itemKey.trim()
        if (cleanKey.isEmpty()) return false
        return ui.value.vodWatchlist.any { !it.deleted && it.itemKey == cleanKey }
    }

    fun toggleVodWatchlist(item: VodWatchlistItem): Boolean {
        val st = ui.value
        if (st.effectiveParentRules.restricted && st.effectiveParentRules.lockReplays) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return false
        }
        val profileId = st.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
        val now = nowMs()
        val effectiveKey = item.itemKey.trim().ifEmpty {
            buildVodWatchlistKey(item.itemId, item.itemKind, item.sourceId)
        }
        val currentList = UxPreferencesStore.readVodWatchlist(prefs, profileId = profileId)
        val existing = currentList.firstOrNull { cur ->
            cur.itemKey == effectiveKey ||
                (cur.itemId == item.itemId &&
                    cur.itemKind.equals(item.itemKind, ignoreCase = true) &&
                    (item.sourceId.isBlank() || cur.sourceId.isBlank() || cur.sourceId == item.sourceId))
        }
        return if (existing != null) {
            val updated = UxPreferencesStore.removeVodWatchlistItem(prefs, profileId, existing.itemKey, nowMs = now)
            ui.update { it.copy(vodWatchlist = updated) }
            false
        } else {
            val normalized = item.copy(
                profileId = profileId,
                itemKey = effectiveKey,
            )
            val updated = UxPreferencesStore.upsertVodWatchlistItem(prefs, normalized, nowMs = now)
            ui.update { it.copy(vodWatchlist = updated) }
            true
        }
    }

    fun toggleVodWatchlist(
        itemId: String,
        itemKind: String,
        sourceId: String = "",
        title: String = "",
        posterUrl: String = "",
        year: String = "",
    ): Boolean = toggleVodWatchlist(
        VodWatchlistItem(
            profileId = ui.value.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID },
            itemKey = buildVodWatchlistKey(itemId, itemKind, sourceId),
            itemKind = itemKind,
            itemId = itemId,
            sourceId = sourceId,
            title = title,
            posterUrl = posterUrl,
            year = year,
        ),
    )

    // ==================== FOLLOW-A-PROGRAMME & AUTO-DVR HOOK ====================

    fun toggleFollowProgramme(
        title: String,
        channelId: String? = null,
        channelName: String? = null,
        notifyBeforeMinutes: Int = 10,
        notifyEnabled: Boolean = true,
        autoRecord: Boolean = false,
    ): FollowedProgrammeRule? {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val cleanChannelId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        val st = ui.value
        val profileId = st.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
        val now = nowMs()
        val currentRules = UxPreferencesStore.readFollowedProgrammes(prefs, profileId = profileId)
        val existing = currentRules.firstOrNull { rule ->
            rule.titleQuery.equals(cleanTitle, ignoreCase = true) &&
                (rule.channelId?.trim().orEmpty() == (cleanChannelId ?: ""))
        }
        return if (existing != null) {
            val updated = UxPreferencesStore.removeFollowedProgramme(prefs, profileId, existing.id, nowMs = now)
            ui.update { it.copy(followedProgrammes = updated) }
            evaluateFollowedProgrammesAsync()
            null
        } else {
            val rule = FollowedProgrammeRule(
                id = "fp_${PlatformCrypto.generateUuid().take(12)}",
                profileId = profileId,
                titleQuery = cleanTitle,
                channelId = cleanChannelId,
                channelName = channelName?.trim()?.takeIf { it.isNotEmpty() },
                notifyBeforeMinutes = notifyBeforeMinutes.coerceIn(0, 120),
                notifyEnabled = notifyEnabled,
                autoRecord = autoRecord,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            )
            val updated = UxPreferencesStore.upsertFollowedProgramme(prefs, rule, nowMs = now)
            ui.update { it.copy(followedProgrammes = updated) }
            evaluateFollowedProgrammesAsync()
            rule
        }
    }

    fun removeFollowedProgramme(id: String) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return
        val profileId = ui.value.activeProfile.id.ifBlank { UserProfileEntity.DEFAULT_ID }
        val updated = UxPreferencesStore.removeFollowedProgramme(prefs, profileId, cleanId, nowMs = nowMs())
        ui.update { it.copy(followedProgrammes = updated) }
        evaluateFollowedProgrammesAsync()
    }

    fun evaluateFollowedProgrammesAsync() {
        if (ui.value.followedProgrammes.isEmpty()) {
            followedEvalJob?.cancel()
            ui.update {
                if (it.upcomingFollowedMatches.isEmpty()) it else it.copy(upcomingFollowedMatches = emptyList())
            }
            return
        }
        followedEvalJob?.cancel()
        followedEvalJob = scope.launch {
            evaluateFollowedProgrammesInternal()
        }
    }

    private suspend fun evaluateFollowedProgrammesInternal(
        programsByChannel: Map<String, List<EpgProgramEntity>> = ui.value.epgByChannelId,
        nowEpochSec: Long = nowMs() / 1000L,
    ): List<FollowedProgrammeMatch> {
        val st = ui.value
        val effectiveRules = ParentalGate.effectiveRules(st.effectiveParentRules, st.activeProfile)
        val rules = st.followedProgrammes.filterNot { it.deleted }
        if (rules.isEmpty() || !st.enabledModules.iptvLive) {
            withContext(mainImmediate) {
                ui.update {
                    if (it.upcomingFollowedMatches.isEmpty()) it else it.copy(upcomingFollowedMatches = emptyList())
                }
            }
            return emptyList()
        }
        val channelsById = st.allEnabledChannels.associateBy { it.channelId }
        val matches = ArrayList<FollowedProgrammeMatch>()
        val seenMatches = HashSet<String>()
        for ((chId, progs) in programsByChannel) {
            val ch = channelsById[chId] ?: continue
            if (!host.allowsChannelWithPrefs(ch, effectiveRules, st.channelPrefs)) continue
            val chTitle = host.resolveDisplayChannelTitle(ch, st)
            for (prog in progs) {
                if (prog.endEpochSec <= nowEpochSec) continue
                for (rule in rules) {
                    if (!UxPreferencesStore.matchesFollowedProgramme(rule, prog.title, chId)) continue
                    val dedupKey = "${rule.id}|$chId|${prog.providerStartEpochSec()}"
                    if (!seenMatches.add(dedupKey)) continue
                    val leadSec = rule.notifyBeforeMinutes.coerceIn(0, 120) * 60L
                    val inNotifyWindow = prog.startEpochSec <= nowEpochSec + leadSec
                    val shouldNotify = rule.notifyEnabled && inNotifyWindow && synchronized(followedDedupLock) {
                        addBoundedDedupKey(notifiedFollowedKeys, dedupKey)
                    }
                    if (shouldNotify) {
                        showToast("Followed programme: ${prog.title} on $chTitle")
                    }
                    var scheduledDvr = false
                    val canAttemptDvr = rule.autoRecord &&
                        st.enabledModules.effectiveDvr &&
                        !effectiveRules.restricted &&
                        prog.endEpochSec > nowEpochSec + 60L &&
                        synchronized(followedDedupLock) {
                            dedupKey !in scheduledFollowedDvrKeys && inFlightFollowedDvrKeys.add(dedupKey)
                        }
                    if (canAttemptDvr) {
                        scheduledDvr = try {
                            host.scheduleFollowedProgrammeRecording(
                                channel = ch,
                                title = prog.title,
                                startEpochSec = prog.startEpochSec,
                                endEpochSec = prog.endEpochSec,
                            )
                        } finally {
                            synchronized(followedDedupLock) {
                                inFlightFollowedDvrKeys.remove(dedupKey)
                            }
                        }
                        val confirmedDuplicate = if (scheduledDvr) {
                            false
                        } else {
                            val targetStartMs = prog.startEpochSec * 1000L
                            val matchesExisting: (Recording) -> Boolean = { rec ->
                                rec.channelId == chId &&
                                    (rec.status == Recording.SCHEDULED ||
                                        rec.status == Recording.ACTIVE ||
                                        rec.status == Recording.COMPLETE ||
                                        rec.status == Recording.PARTIAL) &&
                                    kotlin.math.abs(rec.startMs - targetStartMs) <= 15L * 60_000L
                            }
                            st.recordings.any(matchesExisting) ||
                                runSuspendCatching { db.recordingDao().getAll() }
                                    .getOrDefault(emptyList())
                                    .any(matchesExisting)
                        }
                        if (scheduledDvr || confirmedDuplicate) {
                            synchronized(followedDedupLock) {
                                addBoundedDedupKey(scheduledFollowedDvrKeys, dedupKey)
                            }
                        }
                    }
                    matches.add(
                        FollowedProgrammeMatch(
                            ruleId = rule.id,
                            ruleTitleQuery = rule.titleQuery,
                            channelId = chId,
                            channelTitle = chTitle,
                            programTitle = prog.title,
                            startEpochSec = prog.startEpochSec,
                            endEpochSec = prog.endEpochSec,
                            autoRecordScheduled = scheduledDvr,
                        ),
                    )
                }
            }
        }
        val sortedMatches = matches.sortedBy { it.startEpochSec }
        withContext(mainImmediate) {
            ui.update { it.copy(upcomingFollowedMatches = sortedMatches) }
        }
        return sortedMatches
    }

    // ==================== UNIFIED CONTINUE WATCHING ====================

    fun computeUnifiedContinueWatching(state: MainUiState = ui.value): List<UnifiedContinueWatchingItem> {
        val threshold = state.watchedThresholdPercent.coerceIn(75, 98)
        val out = ArrayList<UnifiedContinueWatchingItem>()
        val seenKeys = HashSet<String>()

        fun completionPercentOf(posMs: Long, durMs: Long): Int =
            if (durMs > 0L) ((posMs.coerceIn(0L, durMs).toDouble() / durMs.toDouble()) * 100.0).toInt().coerceIn(0, 100) else 0

        val downloads = state.vodDownloads.associateBy { it.downloadId }
        val recordingsById = state.recordings.associateBy { it.id }
        val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
        for (p in state.continueWatching) {
            if (p.durationMs > 0L && hasReachedWatchedThreshold(p.positionMs, p.durationMs, threshold)) continue
            val src = when (p.itemType.lowercase()) {
                "iptv_vod", "vod" -> {
                    if (replaysLocked) continue
                    if (!state.enabledModules.iptvVod && p.itemType.equals("iptv_vod", true)) continue
                    ContinueWatchingSource.IPTV_VOD
                }
                "offline_vod" -> {
                    val entry = downloads[p.itemId] ?: continue
                    if (!OfflineDownloadPolicy.canAccess(entry, state)) continue
                    ContinueWatchingSource.OFFLINE_VOD
                }
                "recording", "dvr" -> {
                    if (!state.enabledModules.effectiveDvr) continue
                    val rec = recordingsById[p.itemId]
                    if (rec != null && !host.canAccessRecording(rec)) continue
                    ContinueWatchingSource.DVR_RECORDING
                }
                "replay" -> {
                    if (replaysLocked) continue
                    ContinueWatchingSource.REPLAY
                }
                "catchup" -> {
                    if (!state.enabledModules.iptvLive || replaysLocked) continue
                    ContinueWatchingSource.CATCHUP
                }
                else -> continue
            }
            if (!seenKeys.add(p.itemKey)) continue
            out.add(
                UnifiedContinueWatchingItem(
                    key = p.itemKey,
                    source = src,
                    title = p.title,
                    positionMs = p.positionMs,
                    durationMs = p.durationMs,
                    updatedAtEpochMs = p.updatedAtEpochMs,
                    completionPercent = completionPercentOf(p.positionMs, p.durationMs),
                    progressEntity = p,
                ),
            )
        }

        if (state.enabledModules.plex && !state.plex.homeSessionLocked && !replaysLocked) {
            val plexItems = state.plex.hubs
                .asSequence()
                .filter { hub ->
                    hub.hubIdentifier.contains("ondeck", ignoreCase = true) ||
                        hub.hubIdentifier.contains("continue", ignoreCase = true) ||
                        hub.title.contains("continue", ignoreCase = true) ||
                        hub.title.contains("on deck", ignoreCase = true)
                }
                .flatMap { it.items.asSequence() }
                .distinctBy { it.ratingKey }
            for (item in plexItems) {
                if (item.viewOffsetMs < 5_000L) continue
                if (item.durationMs > 0L && hasReachedWatchedThreshold(item.viewOffsetMs, item.durationMs, threshold)) continue
                if (!ParentalGate.allowsVodCategory(item.librarySectionTitle, state.effectiveParentRules, item.contentRating) ||
                    !ProfileController.allowsVodCategory(item.librarySectionTitle, state.activeProfile)
                ) continue
                val key = "plex:${item.ratingKey}"
                if (!seenKeys.add(key)) continue
                val title = if (item.grandparentTitle.isNotBlank() && item.parentIndex != null && item.index != null) {
                    "${item.grandparentTitle} · S${item.parentIndex}E${item.index} · ${item.title}"
                } else {
                    item.title
                }
                val localProgMs = state.progressByKey[key]?.updatedAtEpochMs ?: 0L
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.PLEX,
                        title = title,
                        subtitle = item.librarySectionTitle,
                        posterUrl = item.thumb,
                        positionMs = item.viewOffsetMs,
                        durationMs = item.durationMs,
                        updatedAtEpochMs = localProgMs,
                        completionPercent = completionPercentOf(item.viewOffsetMs, item.durationMs),
                        plexItem = item,
                    ),
                )
            }
        }

        if (state.enabledModules.jellyfin && !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays)) {
            for (item in state.jellyfin.resumeItems) {
                if (item.resumePositionMs < 5_000L) continue
                if (item.durationMs > 0L && hasReachedWatchedThreshold(item.resumePositionMs, item.durationMs, threshold)) continue
                val viewName = host.resolveJellyfinViewName(item, state)
                if (!ParentalGate.allowsVodCategory(viewName, state.effectiveParentRules, item.officialRating) ||
                    !ProfileController.allowsVodCategory(viewName, state.activeProfile)
                ) continue
                val key = "jellyfin:${item.id}"
                if (!seenKeys.add(key)) continue
                val title = if (item.seriesName.isNotBlank() && item.seasonNumber != null && item.episodeNumber != null) {
                    "${item.seriesName} · S${item.seasonNumber}E${item.episodeNumber} · ${item.name}"
                } else {
                    item.name
                }
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.JELLYFIN,
                        title = title,
                        subtitle = viewName,
                        positionMs = item.resumePositionMs,
                        durationMs = item.durationMs,
                        updatedAtEpochMs = 0L,
                        completionPercent = completionPercentOf(item.resumePositionMs, item.durationMs),
                        jellyfinItem = item,
                    ),
                )
            }
        }

        if (state.enabledModules.effectiveDvr && !replaysLocked) {
            for (rec in state.recordings) {
                if (rec.status != Recording.COMPLETE && rec.status != Recording.PARTIAL) continue
                if (!host.canAccessRecording(rec)) continue
                val key = PlaybackProgressEntity.buildKey("recording", rec.id)
                if (key in seenKeys) continue
                val prog = state.progressByKey[key] ?: continue
                if (prog.positionMs < 5_000L) continue
                if (prog.durationMs > 0L && hasReachedWatchedThreshold(prog.positionMs, prog.durationMs, threshold)) continue
                seenKeys.add(key)
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.DVR_RECORDING,
                        title = rec.title.ifBlank { rec.channelTitle },
                        subtitle = rec.channelTitle,
                        positionMs = prog.positionMs,
                        durationMs = prog.durationMs,
                        updatedAtEpochMs = prog.updatedAtEpochMs,
                        completionPercent = completionPercentOf(prog.positionMs, prog.durationMs),
                        progressEntity = prog,
                        recording = rec,
                    ),
                )
            }
        }

        return out.sortedWith(
            compareByDescending<UnifiedContinueWatchingItem> { it.updatedAtEpochMs }
                .thenByDescending { it.completionPercent in 1 until threshold }
                .thenByDescending { it.completionPercent },
        )
    }

    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> {
        val computed = computeUnifiedContinueWatching(ui.value)
        ui.update { it.copy(unifiedContinueWatching = computed) }
        return computed
    }

    fun openUnifiedContinueWatchingItem(item: UnifiedContinueWatchingItem, startOver: Boolean = false) {
        when (item.source) {
            ContinueWatchingSource.PLEX -> item.plexItem?.let { host.openPlexPlayback(it, startOver) }
            ContinueWatchingSource.JELLYFIN -> item.jellyfinItem?.let { host.openJellyfinPlayback(it, startOver) }
            else -> item.progressEntity?.let { host.openContinueWatchingItem(it, startOver) }
        }
    }

    // ==================== OPT-IN INTRODB SEGMENT LOOKUP ====================

    fun launchIntroDbLookupIfEnabled(item: VodCatalogItem, episode: VodEpisodeItem? = null) {
        if (!ui.value.introDbEnabled) return
        introDbLookupJob?.cancel()
        introDbLookupJob = scope.launch(ioDispatcher) {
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
        val st = ui.value
        if (!st.introDbEnabled || !st.enabledModules.iptvVod || !st.iptvVodEnabled) {
            return emptyList()
        }
        val effectiveCat = host.resolveVodCategoryName(item, st)
        if ((st.effectiveParentRules.restricted && (st.effectiveParentRules.lockReplays || !ParentalGate.allowsVodCategory(effectiveCat, st.effectiveParentRules, item.rating))) ||
            !ProfileController.allowsVodCategory(effectiveCat, st.activeProfile)
        ) {
            return emptyList()
        }
        val resolvedTmdbId = tmdbId ?: run {
            val cacheKey = VodMetadataEnricher.buildCacheKey(item.kind, item.title, item.year)
            val fallbackKey = VodMetadataEnricher.buildCacheKey(item.kind, item.title, "")
            st.tmdbMetadataByKey[cacheKey]?.tmdbId
                ?: st.tmdbMetadataByKey[fallbackKey]?.tmdbId
                ?: runSuspendCatching { db.vodMetadataCacheDao().getByKey(cacheKey)?.tmdbId }.getOrNull()
        }
        val segments = introDbClient.fetchSegments(
            imdbId = imdbId,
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
            withContext(mainImmediate) {
                val curTarget = host.activeTarget as? ActivePlaybackTarget.IptvVodItem
                val targetItemId = episode?.id ?: item.id
                if (curTarget != null && curTarget.item.sourceId == item.sourceId &&
                    curTarget.item.id == item.id && (curTarget.episode?.id ?: curTarget.item.id) == targetItemId
                ) {
                    ui.update { cur ->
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

    // ==================== CATCH-UP READINESS DIAGNOSTICS ====================

    fun runCatchupDiagnostics(channel: ChannelEntity) {
        val rawChannel = host.resolveAuthoritativeChannel(channel)
        val st = ui.value
        if (!host.allowsChannelWithPrefs(rawChannel, st.effectiveParentRules, st.channelPrefs)) return
        val displayTitle = host.resolveDisplayChannelTitle(rawChannel, st)
        val source = st.sources.firstOrNull { it.id == rawChannel.sourceId }
        catchupDiagnosticsJob?.cancel()
        ui.update {
            it.copy(
                catchupDiagnostics = CatchupDiagnosticsState(
                    isLoading = true,
                    channelId = rawChannel.channelId,
                    channelTitle = displayTitle,
                    report = null,
                    error = null,
                ),
            )
        }
        catchupDiagnosticsJob = scope.launch {
            val reportOrErr = withContext(ioDispatcher) {
                runSuspendCatching {
                    val secrets = secretStore.getSecrets(rawChannel.sourceId)
                    StreamUrlResolver.inspectCatchupReadiness(
                        channel = rawChannel,
                        source = source,
                        secrets = secrets,
                        httpClient = httpClient,
                        globalDefaultUserAgent = st.defaultUserAgent,
                        nowEpochSec = nowMs() / 1000L,
                    )
                }
            }
            reportOrErr.fold(
                onSuccess = { report ->
                    ui.update { cur ->
                        if (cur.catchupDiagnostics.channelId != rawChannel.channelId) cur
                        else cur.copy(
                            catchupDiagnostics = cur.catchupDiagnostics.copy(
                                isLoading = false,
                                report = report,
                                error = null,
                            ),
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) throw err
                    val safeMsg = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(
                        err.message ?: err::class.simpleName ?: "Catch-up probe failed",
                    ).take(200)
                    ui.update { cur ->
                        if (cur.catchupDiagnostics.channelId != rawChannel.channelId) cur
                        else cur.copy(
                            catchupDiagnostics = cur.catchupDiagnostics.copy(
                                isLoading = false,
                                report = null,
                                error = safeMsg,
                            ),
                        )
                    }
                },
            )
        }
    }

    fun dismissCatchupDiagnostics() {
        catchupDiagnosticsJob?.cancel()
        catchupDiagnosticsJob = null
        ui.update { it.copy(catchupDiagnostics = CatchupDiagnosticsState()) }
    }

    // ==================== NETWORK SPEED TEST & 30S CHANNEL DIAGNOSTICS ====================

    private val speedTestGen = VmAtomicLong(0L)

    fun runNetworkSpeedTest(
        targetUrl: String? = null,
        targetLabel: String? = null,
    ): Job {
        speedTestJob?.cancel()
        val myGen = speedTestGen.incrementAndGet()
        val job = scope.launch {
            runNetworkSpeedTestInternal(myGen, targetUrl, targetLabel)
        }
        speedTestJob = job
        return job
    }

    private suspend fun runNetworkSpeedTestInternal(
        myGen: Long,
        targetUrl: String? = null,
        targetLabel: String? = null,
    ): SpeedTestHistoryEntry? {
        withContext(mainImmediate) {
            if (speedTestGen.get() == myGen) {
                ui.update { cur ->
                    cur.copy(speedTest = cur.speedTest.copy(isRunning = true, error = null))
                }
            }
        }
        return try {
            val entry = withContext(ioDispatcher) {
                val override = speedTestRunnerOverride
                if (override != null) {
                    override(targetUrl, targetLabel)
                } else {
                    val url = targetUrl?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SPEED_TEST_URL
                    require(StreamUrlResolver.isSafeHttpUrl(url)) { "Unsafe speed test URL" }
                    val allowLan = StreamUrlResolver.isPrivateLanHostString(
                        url.toParsedHttpUrlOrNull()?.host.orEmpty(),
                    )
                    val label = targetLabel?.trim()?.takeIf { it.isNotEmpty() }
                        ?: url.toParsedHttpUrlOrNull()?.host
                        ?: "Configured Endpoint"
                    val t0 = elapsedMs()
                    val resp = httpClient.executeRawAsync(
                        HttpRequestSpec(
                            url = url,
                            method = "GET",
                            userAgent = ui.value.defaultUserAgent,
                            allowPrivateLan = allowLan,
                            connectTimeoutMs = 8_000L,
                            readTimeoutMs = 15_000L,
                            callTimeoutMs = 20_000L,
                            maxResponseBytes = 10L * 1024L * 1024L,
                            registerWithSyncRequests = false,
                        ),
                    )
                    val elapsed = (elapsedMs() - t0).coerceAtLeast(1L)
                    if (resp.code !in 200..299) {
                        throw IllegalStateException("Speed test failed (HTTP ${resp.code})")
                    }
                    val bytes = resp.bodyBytes.size.toLong().coerceAtLeast(resp.bodyText.length.toLong())
                    val mbps = (bytes * 8.0) / (elapsed.toDouble() / 1000.0) / 1_000_000.0
                    SpeedTestHistoryEntry(
                        id = "spd_${PlatformCrypto.generateUuid().take(8)}",
                        testedAtEpochMs = nowMs(),
                        targetLabel = label,
                        downloadMbps = (kotlin.math.round(mbps * 100.0) / 100.0),
                        latencyMs = elapsed,
                        protocol = if (url.startsWith("https://", ignoreCase = true)) "HTTPS" else "HTTP",
                        detail = "HTTP ${resp.code} · ${bytes}B",
                    )
                }
            }
            if (speedTestGen.get() == myGen) {
                if (entry != null) {
                    val updatedHistory = UxPreferencesStore.appendSpeedTestHistory(prefs, entry)
                    withContext(mainImmediate) {
                        if (speedTestGen.get() == myGen) {
                            ui.update { cur ->
                                cur.copy(
                                    speedTest = SpeedTestUiState(
                                        isRunning = false,
                                        lastResult = entry,
                                        history = updatedHistory,
                                        error = null,
                                    ),
                                )
                            }
                        }
                    }
                } else {
                    withContext(mainImmediate) {
                        if (speedTestGen.get() == myGen) {
                            ui.update { cur ->
                                cur.copy(speedTest = cur.speedTest.copy(isRunning = false, error = "Speed test returned no result"))
                            }
                        }
                    }
                }
            }
            entry
        } catch (c: CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable + mainImmediate) {
                if (speedTestGen.get() == myGen && ui.value.speedTest.isRunning) {
                    ui.update { cur ->
                        cur.copy(speedTest = cur.speedTest.copy(isRunning = false))
                    }
                }
            }
            throw c
        } catch (t: Throwable) {
            val safeError = PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(t.message.orEmpty())
                .ifBlank { "Speed test failed" }
            if (speedTestGen.get() == myGen) {
                withContext(mainImmediate) {
                    if (speedTestGen.get() == myGen) {
                        ui.update { cur ->
                            cur.copy(
                                speedTest = cur.speedTest.copy(
                                    isRunning = false,
                                    error = safeError,
                                ),
                            )
                        }
                    }
                }
            }
            null
        }
    }

    fun cancelNetworkSpeedTest() {
        speedTestJob?.cancel()
        speedTestJob = null
        ui.update { cur ->
            cur.copy(speedTest = cur.speedTest.copy(isRunning = false))
        }
    }

    fun clearSpeedTestHistory() {
        UxPreferencesStore.clearSpeedTestHistory(prefs)
        ui.update { cur ->
            cur.copy(speedTest = SpeedTestUiState())
        }
    }

    fun runChannelDiagnostics30s(
        channelId: String,
        durationSec: Int = 30,
        sampleIntervalMs: Long = 1_000L,
    ): Job {
        val generation = diagnosticsGeneration.incrementAndGet()
        diagnostics30sJob?.cancel()
        val job = scope.launch {
            runChannelDiagnostics30sInternal(channelId, durationSec, sampleIntervalMs, generation)
        }
        diagnostics30sJob = job
        return job
    }

    private suspend fun runChannelDiagnostics30sInternal(
        channelId: String,
        durationSec: Int,
        sampleIntervalMs: Long,
        generation: Long,
    ): ChannelDiagnostics30sReport? {
        val cleanId = channelId.trim()
        if (cleanId.isEmpty()) return null
        val boundedDuration = durationSec.coerceIn(1, 30)
        val intervalMs = sampleIntervalMs.coerceIn(1L, 5_000L)
        val channel = ui.value.allEnabledChannels.firstOrNull { it.channelId == cleanId }
        val displayTitle = channel?.let { host.resolveDisplayChannelTitle(it, ui.value) }
            ?: ui.value.singlePlayer.title.ifBlank { cleanId }

        val startState = ChannelDiagnostics30sState(
            isRunning = true,
            channelId = cleanId,
            channelTitle = displayTitle,
            elapsedSec = 0,
            totalDurationSec = boundedDuration,
            samples = emptyList(),
            report = null,
            error = null,
        )

        val samples = ArrayList<ChannelDiagnostics30sSample>(boundedDuration)
        var initialRebuffers: Int? = null
        var initialUnderruns: Int? = null
        var completed = false
        var finalReport: ChannelDiagnostics30sReport? = null
        try {
            withContext(mainImmediate) {
                if (diagnosticsGeneration.get() == generation) {
                    _channelDiagnostics30sFlow.value = startState
                    ui.update { cur -> cur.copy(channelDiagnostics30s = startState) }
                }
            }
            for (step in 1..boundedDuration) {
                delay(intervalMs)
                val snap = host.captureCurrentDiagnostics(0) ?: StreamDiagnosticsSnapshot.EMPTY
                if (initialRebuffers == null) initialRebuffers = snap.rebufferCount
                if (initialUnderruns == null) initialUnderruns = snap.audioUnderrunCount
                val sample = ChannelDiagnostics30sSample(
                    elapsedSec = step,
                    bitrateKbps = snap.videoBitrateKbps.coerceAtLeast(0),
                    bufferedMs = snap.bufferedDurationMs.coerceAtLeast(0L),
                    rebufferCount = snap.rebufferCount.coerceAtLeast(0),
                    fps = snap.frameRate.coerceAtLeast(0f),
                    audioUnderrunCount = snap.audioUnderrunCount.coerceAtLeast(0),
                )
                samples.add(sample)
                val tickState = _channelDiagnostics30sFlow.value
                if (tickState.channelId == cleanId) {
                    _channelDiagnostics30sFlow.value = tickState.copy(
                        elapsedSec = step,
                        samples = samples.toList(),
                    )
                }
            }
            completed = true
        } finally {
            finalReport = if (samples.isNotEmpty()) {
                val totalRebuffers = (samples.last().rebufferCount - (initialRebuffers ?: 0)).coerceAtLeast(0)
                val totalUnderruns = (samples.last().audioUnderrunCount - (initialUnderruns ?: 0)).coerceAtLeast(0)
                val avgBitrate = samples.map { it.bitrateKbps }.average().toInt()
                val minBitrate = samples.minOf { it.bitrateKbps }
                val maxBitrate = samples.maxOf { it.bitrateKbps }
                val avgBuf = samples.map { it.bufferedMs }.average().toLong()
                val minBuf = samples.minOf { it.bufferedMs }
                val avgFps = samples.map { it.fps.toDouble() }.average().toFloat()
                val stabilityScore = (100 - (totalRebuffers * 15) - (totalUnderruns * 5) - (if (minBuf < 500L) 15 else 0))
                    .coerceIn(0, 100)
                ChannelDiagnostics30sReport(
                    channelId = cleanId,
                    channelTitle = displayTitle,
                    durationSec = samples.size,
                    completed = completed,
                    avgBitrateKbps = avgBitrate,
                    minBitrateKbps = minBitrate,
                    maxBitrateKbps = maxBitrate,
                    avgBufferedMs = avgBuf,
                    minBufferedMs = minBuf,
                    totalRebuffers = totalRebuffers,
                    avgFps = avgFps,
                    totalAudioUnderruns = totalUnderruns,
                    bufferStabilityScore = stabilityScore,
                    samples = samples.toList(),
                )
            } else {
                null
            }
            withContext(NonCancellable + mainImmediate) {
                if (diagnosticsGeneration.get() == generation) {
                    val done = startState.copy(isRunning = false, elapsedSec = samples.size, samples = samples.toList(), report = finalReport)
                    _channelDiagnostics30sFlow.value = done
                    ui.update { it.copy(channelDiagnostics30s = done) }
                }
            }
        }
        return finalReport
    }

    fun cancelChannelDiagnostics30s() {
        diagnosticsGeneration.incrementAndGet()
        diagnostics30sJob?.cancel()
        diagnostics30sJob = null
        val curLeaf = _channelDiagnostics30sFlow.value
        val stopped = curLeaf.copy(isRunning = false)
        _channelDiagnostics30sFlow.value = stopped
        ui.update { cur ->
            cur.copy(channelDiagnostics30s = cur.channelDiagnostics30s.copy(isRunning = false, elapsedSec = stopped.elapsedSec, samples = stopped.samples))
        }
    }

    fun dismissChannelDiagnostics30s() {
        diagnosticsGeneration.incrementAndGet()
        diagnostics30sJob?.cancel()
        diagnostics30sJob = null
        val cleared = ChannelDiagnostics30sState()
        _channelDiagnostics30sFlow.value = cleared
        ui.update { it.copy(channelDiagnostics30s = cleared) }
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
        val raw = prefs.getString(KEY_VOD_CAPTION_OFFSETS_JSON, null)?.takeIf { it.isNotBlank() }
            ?: return LinkedHashMap()
        return runCatching {
            val decoded = prefJson.decodeFromString<Map<String, Int>>(raw)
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
            host.getVodCaptionOffsetMs(scopeKey)?.let { return it.coerceIn(-10_000, 10_000).toLong() }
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
            captionOffsetPersistJob = scope.launch(ioDispatcher) {
                delay(150)
                flushPendingCaptionOffsetsLocked()
            }
        }
    }

    private fun flushPendingCaptionOffsetsLocked() {
        synchronized(captionOffsetFlushLock) {
            val batch: Map<String, Int> = synchronized(captionOffsetLock) {
                if (pendingCaptionOffsets.isEmpty()) return
                LinkedHashMap(pendingCaptionOffsets).also { pendingCaptionOffsets.clear() }
            }
            for ((key, value) in batch) {
                host.saveVodCaptionOffsetMs(key, value)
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
            prefs.edit(commit = true) {
                putString(KEY_VOD_CAPTION_OFFSETS_JSON, prefJson.encodeToString(map.toMap()))
            }
        }
    }

    fun setCaptionStyle(style: CaptionStylePrefs) {
        val normalized = style.normalized()
        val scopedKey = host.activeVodCaptionScopeKey()
        if (scopedKey != null) {
            // Persist subtitle delay strictly per VOD scope so it never bleeds into unrelated titles.
            writeVodCaptionOffsetMs(scopedKey, normalized.offsetMs)
            val globalSafe = normalized.copy(offsetMs = host.readGlobalCaptionStyle().offsetMs)
            scope.launch(ioDispatcher) {
                prefs.edit { putString("caption_style_json", prefJson.encodeToString(globalSafe)) }
            }
        } else {
            val encoded = prefJson.encodeToString(normalized)
            scope.launch(ioDispatcher) {
                prefs.edit { putString("caption_style_json", encoded) }
            }
        }
        host.updateCaptionOffsetMs(normalized.offsetMs)
        ui.update { it.copy(captionStyle = normalized) }
    }

    fun setVodCaptionOffsetMs(offsetMs: Long) {
        val clamped = offsetMs.coerceIn(-10_000L, 10_000L)
        setCaptionStyle(ui.value.captionStyle.copy(offsetMs = clamped))
    }

    fun resetCaptionStyle() = setCaptionStyle(CaptionStylePrefs())

    fun syncCaptionOffsetForActiveTarget() {
        val scopedKey = host.activeVodCaptionScopeKey()
        val effectiveOffsetMs = if (scopedKey != null) {
            readVodCaptionOffsetMs(scopedKey)
        } else {
            host.readGlobalCaptionStyle().offsetMs
        }
        host.updateCaptionOffsetMs(effectiveOffsetMs)
        ui.update { cur ->
            if (cur.captionStyle.offsetMs == effectiveOffsetMs) cur
            else cur.copy(captionStyle = cur.captionStyle.copy(offsetMs = effectiveOffsetMs))
        }
    }

    override fun onCleared() {
        super.onCleared()
        tmdbEnrichJob?.cancel()
        followedEvalJob?.cancel()
        introDbLookupJob?.cancel()
        speedTestJob?.cancel()
        diagnostics30sJob?.cancel()
        catchupDiagnosticsJob?.cancel()
        captionOffsetPersistJob?.cancel()
        runCatching { flushPendingCaptionOffsetsLocked() }
    }

    private fun addBoundedDedupKey(
        set: LinkedHashSet<String>,
        key: String,
        maxEntries: Int = MAX_FOLLOWED_DEDUP_KEYS,
    ): Boolean {
        if (!set.add(key)) return false
        while (set.size > maxEntries) {
            val oldest = set.iterator().let { if (it.hasNext()) it.next() else null } ?: break
            set.remove(oldest)
        }
        return true
    }

    companion object {
        private const val MAX_TMDB_METADATA_CACHE_ENTRIES = 256
        private const val MAX_FOLLOWED_DEDUP_KEYS = 500
        private const val DEFAULT_SPEED_TEST_URL = "https://speed.cloudflare.com/__down?bytes=1048576"
        private const val KEY_VOD_CAPTION_OFFSETS_JSON = "vod_caption_offsets_json"

        fun hasReachedWatchedThreshold(
            positionMs: Long,
            durationMs: Long,
            thresholdPercent: Int,
        ): Boolean {
            if (durationMs <= 0L || positionMs <= 0L) return false
            val clampedThreshold = thresholdPercent.coerceIn(75, 98)
            return positionMs.toDouble() * 100.0 >= durationMs.toDouble() * clampedThreshold.toDouble()
        }

        fun applyRewindOnResume(
            resumePositionMs: Long,
            rewindSec: Int,
        ): Long {
            if (resumePositionMs <= 0L || resumePositionMs == PlaybackConstants.TIME_UNSET) return resumePositionMs
            val safeRewindSec = rewindSec.coerceIn(0, 30)
            val rewindMs = safeRewindSec * 1000L
            return if (rewindMs > 0L && resumePositionMs > rewindMs) {
                (resumePositionMs - rewindMs).coerceAtLeast(0L)
            } else {
                resumePositionMs
            }
        }
    }
}
