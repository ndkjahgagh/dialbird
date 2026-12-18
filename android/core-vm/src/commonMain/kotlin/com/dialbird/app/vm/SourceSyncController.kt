package com.dialbird.app.vm

import com.dialbird.app.vm.core.SuspendStartupCatalogWriter
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.ingest.DiscoveredDispatcharr
import com.dialbird.app.data.ingest.DiscoveredHdHomeRunTuner
import com.dialbird.app.data.ingest.DispatcharrClient
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.data.ingest.withDispatcharrConnectionPolicy
import com.dialbird.app.data.ingest.fromSecrets
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrHttpException
import com.dialbird.app.data.ingest.DispatcharrProbeResult
import com.dialbird.app.data.ingest.DispatcharrRefreshPolicy
import com.dialbird.app.data.ingest.ExtraEpgInput
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.vm.core.DispatcharrChangeChecker
import com.dialbird.app.vm.core.DomainController
import com.dialbird.app.vm.core.PlaybackHost
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.SyncPreferenceKeys
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.SyncPrefs
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/** What the source/sync domain needs from the rest of MainViewModel. Never called from construction. */
interface SourceSyncHost {
    /** selectSection(NavSection.SETTINGS) */
    fun openSettings()
    fun isHostForeground(): Boolean
    /** catalogProjectionGen.get() */
    fun catalogGen(): Long
    fun buildUserMarketPrefs(): UserMarketPrefs
    suspend fun reloadCatalogFromDb()
    fun rebuildEpgAndSportsIndex()
    fun refreshSportsData(force: Boolean)
    /** dvr.evaluateAutoDvrRules() */
    fun evaluateAutoDvrRules()
    /** vod.clearSourceCache(sourceId) */
    fun clearVodSourceCache(sourceId: String)
    /** Re-evaluate Guide Health status (optional default no-op for unit-test hosts). */
    fun onGuideHealthUpdated() {}
    fun recordSyncEvent(completed: Boolean) {}
}

/**
 * Source CRUD and secrets persistence, full/single/EPG-only sync with the begin/end ref-count and
 * the [syncStatusText] flow, HDHomeRun/Dispatcharr discovery and probing, group inclusion,
 * per-source catch-up offsets, extra XMLTV sources, the foreground Dispatcharr change watcher,
 * sync-on-launch, PeriodicSyncWorker scheduling prefs and the startup catalogue cache save/clear.
 *
 * Moved verbatim from MainViewModel. Dispatchers and the clock are injectable with production
 * defaults equal to what the VM used. [dbProvider] and [syncRepositoryFactory] are only invoked
 * on the code paths that touch Room or the network, so JVM tests can exercise the rest.
 */
class SourceSyncController(
    parent: CoroutineScope,
    private val ui: UiStateAccess,
    private val host: SourceSyncHost,
    private val playback: PlaybackHost,
    private val platform: SourceSyncPlatform,
    private val prefs: SyncPrefs,
    private val secretStore: SourceSecretProvider,
    private val dbProvider: () -> DialbirdDatabase,
    syncRepositoryFactory: () -> SyncRepository,
    private val configMutex: Mutex,
    private val toasts: ToastController,
    private val strings: Strings,
    private val ioDispatcher: CoroutineDispatcher = vmIoDispatcher,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMs: () -> Long = { vmCurrentTimeMs() },
    dispatcharrChangeCheckerOverride: DispatcharrChangeChecker? = null,
    private val httpClient: IptvHttpClient = IptvHttpClient(),
) : DomainController(parent) {
    val syncRepository by lazy { syncRepositoryFactory() }

    private val dispatcharrChangeChecker: DispatcharrChangeChecker = dispatcharrChangeCheckerOverride
        ?: DispatcharrChangeChecker { ua, market, busy ->
            syncRepository.checkDispatcharrSourcesForChanges(
                globalDefaultUserAgent = ua,
                marketPrefs = market,
                isBusy = busy,
            )
        }

    private val _syncStatusText = MutableStateFlow("")
    val syncStatusText: StateFlow<String> = _syncStatusText.asStateFlow()

    @Volatile private var syncJob: Job? = null
    /** Foreground-only watcher that follows Dispatcharr edits (see [startDispatcharrWatcherIfNeeded]). */
    private var dispatcharrWatchJob: Job? = null
    private var dispatcharrCheckFailing = false
    private val startupCacheMutex = Mutex()
    private val startupCacheGen = VmAtomicLong(0L)
    private var startupCacheSaveJob: Job? = null
    private var activeSyncCount = 0
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val db: DialbirdDatabase get() = dbProvider()

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)
    private fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String = strings.quantity(key, count, *args)

    /** True while a full, single-source, EPG-only or extra-EPG sync launched here is running. */
    val isSyncRunning: Boolean get() = syncJob?.isActive == true

    fun readGuideHealthSnapshot() = syncRepository.readGuideHealthSnapshot()

    /** The VM's own idle-status writes (catalogue projection, startup cache hydrate, language change). */
    fun publishSyncStatusText(text: String) {
        _syncStatusText.value = text
    }

    /** Backup restore: `syncJob?.cancel()` before it rewrites the source tables. */
    fun cancelSyncJob() {
        syncJob?.cancel()
    }

    /** Module gating: cancel active IPTV sync/watcher jobs without killing [scope]. */
    fun shutdownForModuleDisabled() {
        syncJob?.cancel()
        syncJob = null
        dispatcharrWatchJob?.cancel()
        dispatcharrWatchJob = null
        startupCacheGen.incrementAndGet()
        startupCacheSaveJob?.cancel()
        startupCacheSaveJob = null
    }

    override fun onCleared() {
        super.onCleared()
        syncJob?.cancel()
        syncJob = null
        dispatcharrWatchJob?.cancel()
        dispatcharrWatchJob = null
        startupCacheGen.incrementAndGet()
        startupCacheSaveJob?.cancel()
        startupCacheSaveJob = null
        scope.cancel()
    }

    /** onBackgroundStop: stop the foreground-only Dispatcharr watcher. */
    fun stopDispatcharrWatcher() {
        dispatcharrWatchJob?.cancel()
        dispatcharrWatchJob = null
    }

    fun computeIdleSyncStatusText(sources: List<PlaylistSourceEntity>, visibleCount: Int): String {
        val enabled = sources.filter { it.enabled }
        val errSources = enabled.filter { it.lastSyncError.isNotBlank() }
        return when {
            enabled.isEmpty() -> str(VmStringKey.COMMON_NO_IPTV_SOURCES_CONFIGURED)
            errSources.isNotEmpty() -> {
                val first = errSources.first()
                if (errSources.size == 1) "${first.name}: ${first.lastSyncError}"
                else "${first.name}: ${first.lastSyncError} (+${errSources.size - 1})"
            }
            else -> str(
                VmStringKey.COMMON_SOURCE_STATUS_PAIR,
                quantity(VmPluralKey.SOURCES, enabled.size),
                quantity(VmPluralKey.CHANNELS, visibleCount),
            )
        }
    }

    fun refreshActiveConfiguredSecrets() {
        runCatching {
            StreamUrlResolver.updateActiveConfiguredSecrets(
                allSecrets = secretStore.allSecrets().values,
                extraEpgUrls = secretStore.allExtraEpgUrls().values,
                smbDvrConfig = secretStore.getSmbDvrConfig(),
                jellyfinConfig = secretStore.getJellyfinConfig(),
                plexConfig = secretStore.getPlexConfig(),
                userSyncConfig = secretStore.getUserSyncConfig(),
                tmdbConfig = secretStore.getTmdbConfig(),
            )
        }
    }

    fun extractDisplayOrigin(rawUrl: String): String {
        val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: return ""
        return "${parsed.scheme}://${parsed.host}"
    }

    fun buildExtraEpgDisplayHosts(): Map<String, String> {
        val urls = runCatching { secretStore.allExtraEpgUrls() }.getOrDefault(emptyMap())
        val out = HashMap<String, String>(urls.size)
        for ((id, rawUrl) in urls) {
            val origin = extractDisplayOrigin(rawUrl)
            if (origin.isNotEmpty()) out[id] = origin
        }
        return out
    }

    suspend fun migrateDispatcharrConnections() {
        configMutex.withLock {
            val dao = db.playlistSourceDao()
            for (row in dao.getAll()) {
                val updated = row.withDispatcharrConnectionPolicy(secretStore::getSecrets)
                if (updated != row) {
                    // Source edits and restores take configMutex. A concurrent sync derives
                    // the same budget. Never overwrite unrelated playlist or guide metadata.
                    dao.clearVerifiedLimit(row.id, updated.maxConnections)
                }
            }
        }
    }

    suspend fun migrateLegacyExtraEpgUrlsLocked() {
        configMutex.withLock {
            runSuspendCatching {
                val all = db.extraEpgSourceDao().getAll()
                val legacy = all.filter { it.epgUrl.isNotBlank() }
                if (legacy.isEmpty()) return
                val existingEncrypted = secretStore.allExtraEpgUrls()
                val toEncrypt = LinkedHashMap<String, String>()
                for (row in legacy) {
                    val url = row.epgUrl.trim()
                    if (url.isNotEmpty() && existingEncrypted[row.id].isNullOrBlank()) {
                        toEncrypt[row.id] = url
                    }
                }
                if (toEncrypt.isNotEmpty()) {
                    secretStore.setExtraEpgUrlsBatch(toEncrypt)
                }
                // Conditional column-only scrub so concurrent toggle/delete mutations are never overwritten.
                for (row in legacy) {
                    db.extraEpgSourceDao().clearLegacyUrl(row.id)
                }
            }
        }
    }

    fun maybeSyncOnLaunch() {
        val st = ui.value
        if (!st.enabledModules.iptvLive) return
        if (!st.syncOnLaunch) return
        if (platform.isPlaybackActiveOrRecent()) return
        scope.launch(ioDispatcher) {
            if (!platform.hasInternetCapability()) return@launch
            if (!ui.value.syncOnMetered && platform.isActiveNetworkMetered()) return@launch
            val enabled = db.playlistSourceDao().getEnabled()
            val extraEnabled = db.extraEpgSourceDao().getEnabled()
            if (enabled.isEmpty() && extraEnabled.isEmpty()) return@launch
            val action = LaunchSyncPolicy.decide(
                enabled = enabled,
                extraEnabled = extraEnabled,
                nowSec = nowMs() / 1000L,
                intervalHours = ui.value.epgRefreshIntervalHours,
                scope = ui.value.bgSyncScope,
            )
            if (action == LaunchSyncAction.NONE) return@launch
            withContext(mainImmediate) {
                when (action) {
                    LaunchSyncAction.FULL_SYNC -> syncAllSources()
                    LaunchSyncAction.EPG_ONLY -> syncEpgOnlyNow()
                    LaunchSyncAction.NONE -> Unit
                }
            }
        }
    }

    /**
     * One in-process periodic refresh check for hosts without an OS background scheduler (Desktop, where
     * [SourceSyncPlatform.schedulePeriodicSync] cannot use WorkManager). Honors Background Auto-Refresh, the refresh
     * interval and scope exactly like [maybeSyncOnLaunch]'s staleness rule ([LaunchSyncPolicy]), but instead of
     * skipping while something is playing or recording it reports [PeriodicRefreshOutcome.DEFERRED_BUSY] so the
     * caller can retry later; [allowWhileBusy] lets the caller force the refresh once a deferral has lasted too long.
     */
    suspend fun runPeriodicRefresh(allowWhileBusy: Boolean): PeriodicRefreshOutcome {
        val st = ui.value
        if (!st.bgSyncEnabled || !st.enabledModules.iptvLive) return PeriodicRefreshOutcome.DISABLED
        if (syncJob?.isActive == true) return PeriodicRefreshOutcome.ALREADY_SYNCING
        if (!platform.hasInternetCapability()) return PeriodicRefreshOutcome.OFFLINE
        if (!st.syncOnMetered && platform.isActiveNetworkMetered()) return PeriodicRefreshOutcome.OFFLINE
        val (enabled, extraEnabled) = withContext(ioDispatcher) {
            db.playlistSourceDao().getEnabled() to db.extraEpgSourceDao().getEnabled()
        }
        if (enabled.isEmpty() && extraEnabled.isEmpty()) return PeriodicRefreshOutcome.NOT_DUE
        val cur = ui.value
        val action = LaunchSyncPolicy.decide(
            enabled = enabled,
            extraEnabled = extraEnabled,
            nowSec = nowMs() / 1000L,
            intervalHours = cur.epgRefreshIntervalHours,
            scope = cur.bgSyncScope,
        )
        if (action == LaunchSyncAction.NONE) return PeriodicRefreshOutcome.NOT_DUE
        if (!allowWhileBusy && (platform.isPlaybackActiveOrRecent() || platform.hasRunningRecordings())) {
            return PeriodicRefreshOutcome.DEFERRED_BUSY
        }
        return withContext(mainImmediate) {
            if (syncJob?.isActive == true) return@withContext PeriodicRefreshOutcome.ALREADY_SYNCING
            when (action) {
                LaunchSyncAction.FULL_SYNC -> syncAllSources()
                LaunchSyncAction.EPG_ONLY -> syncEpgOnlyNow()
                LaunchSyncAction.NONE -> Unit
            }
            PeriodicRefreshOutcome.STARTED
        }
    }

    suspend fun discoverHdHomeRunTuners(): List<DiscoveredHdHomeRunTuner> = withContext(ioDispatcher) {
        runSuspendCatching { HdHomeRunClient(httpClient).discoverLanTunersAsync() }.getOrDefault(emptyList())
    }

    /** Source editor "Test connection" for a Dispatcharr server (never throws except cancellation). */
    suspend fun testDispatcharrConnection(
        rawUrl: String,
        profile: String,
        username: String,
        password: String,
        apiUsername: String = "",
        apiPassword: String = "",
        apiToken: String = "",
    ): DispatcharrProbeResult = withContext(ioDispatcher) {
        val baseProbe = DispatcharrClient(httpClient).probeAsync(rawUrl, profile, username, password, ui.value.defaultUserAgent)
        if (!baseProbe.ok) return@withContext baseProbe
        val cleanApiUser = apiUsername.trim()
        val cleanApiPass = apiPassword.trim()
        val cleanApiToken = apiToken.trim()
        if (cleanApiToken.isEmpty() && (cleanApiUser.isEmpty() || cleanApiPass.isEmpty())) {
            return@withContext baseProbe
        }
        val secrets = SourceSecrets(
            dispatcharrUrl = baseProbe.normalizedBaseUrl,
            dispatcharrProfile = profile.trim(),
            xtreamUsername = username.trim(),
            xtreamPassword = password.trim(),
            dispatcharrApiUsername = cleanApiUser,
            dispatcharrApiPassword = cleanApiPass,
            dispatcharrApiToken = cleanApiToken,
        )
        val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@withContext baseProbe
        try {
            val cap = DispatcharrDvrClient(httpClient).authenticateAndCheckCapability(
                cfg = cfg,
                secrets = secrets,
                userAgent = ui.value.defaultUserAgent,
            )
            baseProbe.copy(
                dvrPrivilege = cap.privilege,
                dvrError = if (cap.authenticated) null else str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_AUTH),
            )
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: DispatcharrHttpException) {
            baseProbe.copy(
                dvrPrivilege = DispatcharrDvrPrivilege.UNKNOWN,
                dvrError = if (e.code == 401 || e.code == 403) {
                    str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_AUTH)
                } else {
                    "HTTP ${e.code}"
                },
            )
        } catch (_: Exception) {
            baseProbe.copy(
                dvrPrivilege = DispatcharrDvrPrivilege.UNKNOWN,
                dvrError = str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE),
            )
        }
    }

    /**
     * Source editor "Find on network". Dispatcharr does not answer HDHomeRun UDP discovery, so besides UDP
     * responders this probes the hosts of already-configured private-LAN sources on port 9191 (and their port).
     */
    suspend fun discoverDispatcharrServers(): List<DiscoveredDispatcharr> = withContext(ioDispatcher) {
        val candidates = LanArtworkOriginPolicy.configuredLanOrigins().map { pin ->
            if (pin.port == LanArtworkOriginPolicy.DEFAULT_WEB_PORT_KEY) pin.host else HdHomeRunClient.formatAuthority(pin.host, pin.port)
        }
        try {
            DispatcharrClient(httpClient).discoverOnLanAsync(candidates, ui.value.defaultUserAgent)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** discover.json of an HDHomeRun "host[:port][/path]" base, or null (used to spot Dispatcharr's emulation). */
    suspend fun probeHdHomeRunBase(rawBase: String): HdHomeRunDiscoverInfo? {
        val base = HdHomeRunClient.normalizeBase(rawBase)
        if (base.isEmpty() || !HdHomeRunClient.isValidLanBase(base)) return null
        val ua = ui.value.defaultUserAgent
        // Runs when the user presses Save on an HDHomeRun source: keep it short so an offline tuner never stalls Save.
        return try {
            withTimeoutOrNull(4_000L) {
                withContext(ioDispatcher) { HdHomeRunClient(httpClient).fetchDiscoverInfoAsync(base, ua) }
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }
    }

    @Throws(Exception::class)
    suspend fun fetchSourceAvailableGroups(sourceId: String): List<SourceGroupSummary> = withContext(ioDispatcher) {
        val src = db.playlistSourceDao().getById(sourceId) ?: return@withContext emptyList()
        val sec = secretStore.getSecrets(sourceId)
        syncRepository.fetchAvailableGroupsForSource(src, sec, ui.value.defaultUserAgent)
    }

    fun updateSourceIncludedGroups(sourceId: String, selectedGroups: Collection<String>) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        val encoded = SourceGroupFilter.encodeAllowedGroups(selectedGroups)
        val savedCount = if (encoded == null) 0 else SourceGroupFilter.parseDisplayGroups(encoded).size
        scope.launch {
            syncJob?.cancel()
            var blockedByParental = false
            withContext(ioDispatcher) {
                configMutex.withLock {
                    if (ui.value.isMutationRestricted) {
                        blockedByParental = true
                        return@withLock
                    }
                    SyncRepository.globalSyncMutex.withLock {
                        val existing = db.playlistSourceDao().getById(sourceId) ?: return@withLock
                        db.playlistSourceDao().upsert(
                            existing.copy(
                                includedGroupsJson = encoded,
                                playlistEtag = "",
                                playlistLastModified = "",
                            )
                        )
                    }
                }
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            showToast(
                if (encoded == null) str(VmStringKey.SOURCE_GROUPS_FILTER_CLEARED)
                else quantity(VmPluralKey.SOURCE_GROUPS_FILTER_SAVED_PLURAL, savedCount)
            )
            syncSingleSource(sourceId)
        }
    }

    fun addExtraEpgSource(name: String, url: String): String? {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
        }
        if (ui.value.extraEpgSources.size >= ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
            return str(VmStringKey.ERR_LIMIT_EXTRA_EPG_SOURCES, ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES)
        }
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(cleanUrl)) {
            return str(VmStringKey.ERR_EPG_URL_INVALID)
        }
        val cleanName = name.trim().take(64).ifBlank {
            cleanUrl.toParsedHttpUrlOrNull()?.host ?: str(VmStringKey.SETTINGS_EXTRA_EPG_DEFAULT_NAME)
        }
        val entity = ExtraEpgSourceEntity(
            id = "xepg_${PlatformCrypto.generateUuid().take(8)}",
            name = cleanName,
            epgUrl = "",
            enabled = true,
        )
        scope.launch(ioDispatcher) {
            var blockedByParental = false
            val saved = configMutex.withLock {
                if (ui.value.isMutationRestricted) {
                    blockedByParental = true
                    return@withLock false
                }
                val atCap = db.extraEpgSourceDao().getAll().size >= ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES
                if (atCap) {
                    false
                } else {
                    try {
                        secretStore.setExtraEpgUrl(entity.id, cleanUrl)
                        db.runInWriteTransaction {
                            check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                            if (db.extraEpgSourceDao().getAll().size >= ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES) {
                                throw IllegalStateException("limit")
                            }
                            db.extraEpgSourceDao().upsert(entity)
                        }
                        true
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        runCatching { secretStore.deleteExtraEpgUrl(entity.id) }
                        if (e.message == "limit") {
                            false
                        } else if (ui.value.isMutationRestricted) {
                            blockedByParental = true
                            false
                        } else {
                            showToast(str(VmStringKey.ERR_SOURCE_SAVE_FAILED))
                            return@launch
                        }
                    }
                }
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            if (!saved) {
                showToast(str(VmStringKey.ERR_LIMIT_EXTRA_EPG_SOURCES, ConfigBackupCodec.MAX_EXTRA_EPG_SOURCES))
                return@launch
            }
            refreshActiveConfiguredSecrets()
            val extraHosts = buildExtraEpgDisplayHosts()
            withContext(mainImmediate) {
                ui.update { it.copy(extraEpgDisplayHosts = extraHosts) }
            }
            showToast(str(VmStringKey.ERR_EXTRA_EPG_ADDED, cleanName))
            val syncedErr = syncExtraEpgSourcesLocked(listOf(entity))
            withContext(mainImmediate) {
                host.rebuildEpgAndSportsIndex()
                if (syncedErr != null) showToast(str(VmStringKey.ERR_EXTRA_EPG_WARNING, syncedErr))
            }
        }
        return null
    }

    fun toggleExtraEpgSource(id: String) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        scope.launch(ioDispatcher) {
            var blockedByParental = false
            val needsSync = configMutex.withLock {
                if (ui.value.isMutationRestricted) {
                    blockedByParental = true
                    return@withLock null
                }
                val existing = db.extraEpgSourceDao().getById(id) ?: return@withLock null
                val nextEnabled = !existing.enabled
                db.extraEpgSourceDao().setEnabled(id, nextEnabled)
                if (nextEnabled && existing.programCount == 0) existing.copy(enabled = true, epgUrl = "") else null
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            if (needsSync != null) {
                syncExtraEpgSourcesLocked(listOf(needsSync))
            }
            withContext(mainImmediate) {
                host.rebuildEpgAndSportsIndex()
            }
        }
    }

    fun deleteExtraEpgSource(id: String) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        scope.launch(ioDispatcher) {
            var blockedByParental = false
            configMutex.withLock {
                if (ui.value.isMutationRestricted) {
                    blockedByParental = true
                    return@withLock
                }
                SyncRepository.globalSyncMutex.withLock {
                    if (db.playlistSourceDao().getById(id) == null) {
                        db.epgProgramDao().deleteBySource(id)
                    }
                    db.extraEpgSourceDao().deleteById(id)
                    runCatching { secretStore.deleteExtraEpgUrl(id) }
                    refreshActiveConfiguredSecrets()
                }
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            val extraHosts = buildExtraEpgDisplayHosts()
            withContext(mainImmediate) {
                ui.update { it.copy(extraEpgDisplayHosts = extraHosts) }
                host.rebuildEpgAndSportsIndex()
            }
            showToast(str(VmStringKey.ERR_EXTRA_EPG_REMOVED))
        }
    }

    fun syncExtraEpgSourcesNow() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            val enabled = withContext(ioDispatcher) { db.extraEpgSourceDao().getEnabled() }
            if (enabled.isEmpty()) return@launch
            beginSync(str(VmStringKey.ERR_SYNCING_EXTRA_EPG))
            var syncEnded = false
            fun finishSync(status: String? = null) {
                if (!syncEnded) {
                    syncEnded = true
                    endSync(status)
                }
            }
            val synced = try {
                val err = withContext(ioDispatcher) { syncExtraEpgSourcesLocked(enabled) }
                host.rebuildEpgAndSportsIndex()
                finishSync(err)
                if (err != null) showToast(str(VmStringKey.ERR_EXTRA_EPG_WARNING, err))
                else showToast(str(VmStringKey.ERR_SYNCED_EXTRA_EPG))
                true
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                finishSync()
                throw cancel
            } catch (_: Exception) {
                finishSync()
                showToast(str(VmStringKey.ERR_EXTRA_EPG_SYNC_FAILED))
                false
            }
            if (synced) {
                runPostSyncHooks(refreshSports = false, forceSports = false)
            }
        }
    }

    fun syncEpgOnlyNow() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            beginSync(str(VmStringKey.SETTINGS_BG_SYNC_EPG_RUNNING))
            var syncEnded = false
            fun finishSync(status: String? = null) {
                if (!syncEnded) {
                    syncEnded = true
                    endSync(status)
                }
            }
            val synced = try {
                val summary = syncRepository.syncEpgOnlyEnabledSources(ui.value.defaultUserAgent)
                val enabledExtra = withContext(ioDispatcher) { db.extraEpgSourceDao().getEnabled() }
                val extraError = if (enabledExtra.isNotEmpty()) {
                    withContext(ioDispatcher) { syncExtraEpgSourcesLocked(enabledExtra) }
                } else {
                    null
                }
                host.rebuildEpgAndSportsIndex()
                val allErrors = summary.errorMessages + listOfNotNull(extraError)
                val doneStatus = if (allErrors.isEmpty()) {
                    str(VmStringKey.SETTINGS_BG_SYNC_EPG_DONE)
                } else {
                    allErrors.first()
                }
                finishSync(doneStatus)
                if (allErrors.isNotEmpty()) {
                    showToast(str(VmStringKey.ERR_SYNC_WARNING, allErrors.first()))
                } else {
                    showToast(str(VmStringKey.SETTINGS_BG_SYNC_EPG_DONE))
                }
                true
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                finishSync()
                throw cancel
            } catch (_: Exception) {
                finishSync(str(VmStringKey.ERR_SYNC_INTERRUPTED))
                showToast(str(VmStringKey.ERR_SYNC_COULD_NOT_FINISH))
                false
            }
            if (synced) {
                runPostSyncHooks(refreshSports = true, forceSports = false)
            }
        }
    }

    suspend fun syncExtraEpgSourcesLocked(sources: List<ExtraEpgSourceEntity>): String? {
        if (sources.isEmpty()) return null
        val inputs = sources.mapNotNull { row ->
            val resolvedUrl = runCatching { secretStore.getExtraEpgUrl(row.id) }.getOrDefault("")
                .ifBlank { row.epgUrl }
                .trim()
            if (resolvedUrl.isEmpty()) null
            else ExtraEpgInput(id = row.id, name = row.name, epgUrl = resolvedUrl, etag = row.etag)
        }
        if (inputs.isEmpty()) return null
        val results = syncRepository.syncExtraEpgSources(
            sources = inputs,
            retentionHours = 48,
            globalDefaultUserAgent = ui.value.defaultUserAgent,
        )
        val byId = sources.associateBy { it.id }
        val nowSec = nowMs() / 1000L
        var firstError: String? = null
        for (res in results) {
            val prev = byId[res.id] ?: continue
            val succeeded = res.error.isNullOrBlank()
            if (firstError == null && !succeeded) {
                firstError = "${prev.name}: ${res.error}"
            }
            db.extraEpgSourceDao().updateSyncMeta(
                id = res.id,
                etag = res.etag,
                lastSyncEpochSec = if (succeeded) nowSec else prev.lastSyncEpochSec,
                programCount = if (succeeded) res.programCount else prev.programCount,
                lastError = res.error,
            )
        }
        return firstError
    }

    internal fun beginSync(status: String) {
        activeSyncCount += 1
        _syncStatusText.value = status
        ui.update { it.copy(isSyncing = true) }
        host.onGuideHealthUpdated()
    }

    internal fun endSync(customStatus: String? = null) {
        activeSyncCount = (activeSyncCount - 1).coerceAtLeast(0)
        val stillSyncing = activeSyncCount > 0
        ui.update { it.copy(isSyncing = stillSyncing) }
        if (!stillSyncing) {
            val cur = ui.value
            _syncStatusText.value = customStatus ?: computeIdleSyncStatusText(cur.sources, cur.visibleChannels.size)
        }
        host.onGuideHealthUpdated()
    }

    fun setSourceCatchupOffsetMinutes(sourceId: String, offsetMinutes: Int) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty()) return
        val clamped = offsetMinutes.coerceIn(-720, 720)
        lateinit var persisted: Map<String, Int>
        ui.update { cur ->
            val nextMap = cur.sourceCatchupOffsets.toMutableMap()
            if (clamped == 0) nextMap.remove(cleanId) else nextMap[cleanId] = clamped
            persisted = nextMap.toMap()
            cur.copy(sourceCatchupOffsets = persisted)
        }
        if (persisted.isEmpty()) {
            prefs.remove("source_catchup_offsets_json")
        } else {
            prefs.putString("source_catchup_offsets_json", prefJson.encodeToString(persisted))
        }
    }

    private fun runPostSyncHooks(refreshSports: Boolean, forceSports: Boolean) {
        if (refreshSports) {
            try {
                host.refreshSportsData(force = forceSports)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Post-sync hooks must never re-enter sync error handling or emit contradictory sync toasts.
            }
        }
        try {
            host.evaluateAutoDvrRules()
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Post-sync hooks must never re-enter sync error handling or emit contradictory sync toasts.
        }
    }

    fun syncAllSources() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            beginSync(str(VmStringKey.ERR_SYNCING_PLAYLISTS_EPG))
            var syncEnded = false
            fun finishSync(status: String? = null) {
                if (!syncEnded) {
                    syncEnded = true
                    endSync(status)
                }
            }
            val synced = try {
                val summary = syncRepository.syncAllEnabledSources(ui.value.defaultUserAgent, host.buildUserMarketPrefs())
                val enabledExtra = withContext(ioDispatcher) { db.extraEpgSourceDao().getEnabled() }
                val extraError = if (enabledExtra.isNotEmpty()) {
                    withContext(ioDispatcher) { syncExtraEpgSourcesLocked(enabledExtra) }
                } else {
                    null
                }
                host.rebuildEpgAndSportsIndex()
                val allErrors = summary.errorMessages + listOfNotNull(extraError)
                val doneStatus = if (allErrors.isEmpty()) {
                    quantity(VmPluralKey.COMMON_SYNCED_CHANNELS, summary.totalVisibleChannels)
                } else {
                    allErrors.first()
                }
                host.recordSyncEvent(completed = allErrors.isEmpty())
                finishSync(doneStatus)
                if (allErrors.isNotEmpty()) {
                    showToast(str(VmStringKey.ERR_SYNC_WARNING, allErrors.first()))
                } else if (summary.syncedSources > 0) {
                    showToast(quantity(VmPluralKey.COMMON_SYNCED_LIVE_CHANNELS, summary.totalVisibleChannels))
                }
                true
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                finishSync()
                throw cancel
            } catch (_: Exception) {
                finishSync(str(VmStringKey.ERR_SYNC_INTERRUPTED))
                showToast(str(VmStringKey.ERR_SYNC_COULD_NOT_FINISH))
                false
            }
            if (synced) {
                runPostSyncHooks(refreshSports = true, forceSports = true)
            }
        }
    }

    fun syncSingleSource(sourceId: String) {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            beginSync(str(VmStringKey.ERR_SYNCING_SOURCE))
            var syncEnded = false
            fun finishSync(status: String? = null) {
                if (!syncEnded) {
                    syncEnded = true
                    endSync(status)
                }
            }
            val synced = try {
                val err = syncRepository.syncSingleSource(sourceId, ui.value.defaultUserAgent, host.buildUserMarketPrefs())
                val srcName = if (err != null) {
                    ui.value.sources.firstOrNull { it.id == sourceId }?.name
                        ?: try {
                            withContext(ioDispatcher) { db.playlistSourceDao().getById(sourceId)?.name }
                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            null
                        }.orEmpty()
                } else {
                    ""
                }
                val displayErr = if (err != null && srcName.isNotBlank() && !err.startsWith("$srcName:")) {
                    "$srcName: $err"
                } else {
                    err
                }
                host.reloadCatalogFromDb()
                host.recordSyncEvent(completed = displayErr == null)
                finishSync(displayErr)
                if (displayErr != null) {
                    showToast(str(VmStringKey.ERR_SYNC_ERROR, displayErr))
                } else {
                    showToast(str(VmStringKey.ERR_SOURCE_SYNCED))
                }
                true
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                finishSync()
                throw cancel
            } catch (_: Exception) {
                finishSync(str(VmStringKey.ERR_SYNC_INTERRUPTED))
                showToast(str(VmStringKey.ERR_SYNC_COULD_NOT_FINISH))
                false
            }
            if (synced) {
                runPostSyncHooks(refreshSports = true, forceSports = false)
            }
        }
    }

    suspend fun persistSource(rawSource: PlaylistSourceEntity, secrets: SourceSecrets) {
        // Dispatcharr is the single source of truth for its lineup: passthrough mapping, no smart filters,
        // no group filter, never merged with other sources (whatever the caller sent).
        val source = if (SourceType.fromString(rawSource.sourceType) == SourceType.DISPATCHARR) {
            rawSource.copy(
                classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                priority = 0,
                includeUnmatchedGroups = true,
                includeSportsReplayVod = false,
                includedGroupsJson = null,
            )
        } else {
            rawSource
        }
        check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
        withContext(mainImmediate) { syncJob?.cancel() }
        withContext(ioDispatcher) {
            configMutex.withLock {
                check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                SyncRepository.globalSyncMutex.withLock {
                if (ConfigBackupCodec.isReservedSourceId(source.id)) {
                    throw IllegalArgumentException(str(VmStringKey.ERR_BACKUP_INVALID_SOURCE_ID))
                }
                if (db.extraEpgSourceDao().getById(source.id) != null) {
                    throw IllegalArgumentException(str(VmStringKey.ERR_BACKUP_ID_COLLISION))
                }
                val previous = secretStore.getSecrets(source.id)
                val existing = db.playlistSourceDao().getById(source.id)
                if (existing == null && db.playlistSourceDao().getAll().size >= ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
                    throw IllegalStateException(str(VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES, ConfigBackupCodec.MAX_PLAYLIST_SOURCES))
                }
                val srcTypeEnum = SourceType.fromString(source.sourceType)
                val cleanIncomingSecrets = StreamUrlResolver.sanitizeSecretsForSourceType(srcTypeEnum, secrets)
                val sameType = existing?.sourceType == source.sourceType
                val sameXtream = existing?.sourceType == SourceType.XTREAM.name &&
                    previous.xtreamBaseUrl == cleanIncomingSecrets.xtreamBaseUrl &&
                    previous.xtreamUsername == cleanIncomingSecrets.xtreamUsername &&
                    previous.xtreamPassword == cleanIncomingSecrets.xtreamPassword
                val samePlaylist = sameType && when (srcTypeEnum) {
                    SourceType.XTREAM -> sameXtream
                    SourceType.STALKER -> previous.portalUrl == cleanIncomingSecrets.portalUrl && previous.portalMac == cleanIncomingSecrets.portalMac
                    SourceType.M3U_PLAYLIST -> previous.playlistUrl == cleanIncomingSecrets.playlistUrl
                    SourceType.HDHOMERUN -> previous.hdhomerunHost == cleanIncomingSecrets.hdhomerunHost
                    // Same server, profile and XC account: keep the fingerprint, guide validators and tuner count.
                    SourceType.DISPATCHARR -> previous.dispatcharrUrl == cleanIncomingSecrets.dispatcharrUrl &&
                        previous.dispatcharrProfile == cleanIncomingSecrets.dispatcharrProfile &&
                        previous.xtreamUsername == cleanIncomingSecrets.xtreamUsername &&
                        previous.xtreamPassword == cleanIncomingSecrets.xtreamPassword
                }
                val isDispatcharr = srcTypeEnum == SourceType.DISPATCHARR
                val sameAuthHeaders = previous.exportHeaderName == cleanIncomingSecrets.exportHeaderName &&
                    previous.exportHeaderValue == cleanIncomingSecrets.exportHeaderValue
                val sameFilterSettings = existing != null &&
                    ClassificationMode.fromString(existing.classificationMode) == ClassificationMode.fromString(source.classificationMode) &&
                    existing.includeUnmatchedGroups == source.includeUnmatchedGroups &&
                    existing.includeSportsReplayVod == source.includeSportsReplayVod &&
                    SourceGroupFilter.parseAllowedKeys(existing.includedGroupsJson) == SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson)
                val keepPlaylistCache = samePlaylist && sameFilterSettings && sameAuthHeaders
                val sameEpg = samePlaylist && sameAuthHeaders && previous.epgUrl == cleanIncomingSecrets.epgUrl
                val keepEpgCache = sameEpg && sameFilterSettings
                val knownLimit = existing?.providerConnectionLimit?.takeIf { sameXtream }
                val requested = (cleanIncomingSecrets.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                val dispatcharrOverride = cleanIncomingSecrets.configuredMaxConnections?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
                val reboundEndpoints = if (srcTypeEnum == SourceType.XTREAM && existing?.sourceType == SourceType.XTREAM.name && !sameXtream) {
                    StreamUrlResolver.resolveXtreamEditorEndpoints(
                        previous = previous,
                        primaryUrl = cleanIncomingSecrets.xtreamBaseUrl,
                        username = cleanIncomingSecrets.xtreamUsername,
                        password = cleanIncomingSecrets.xtreamPassword,
                        backupUrl = cleanIncomingSecrets.xtreamBackupBaseUrl,
                        fallbackUrls = cleanIncomingSecrets.xtreamFallbackBaseUrls,
                    )
                } else {
                    null
                }
                val mergedSecrets = cleanIncomingSecrets.copy(
                    xtreamBackupBaseUrl = reboundEndpoints?.backupBaseUrl ?: cleanIncomingSecrets.xtreamBackupBaseUrl,
                    xtreamFallbackBaseUrls = reboundEndpoints?.fallbackBaseUrls ?: cleanIncomingSecrets.xtreamFallbackBaseUrls,
                    configuredMaxConnections = if (isDispatcharr) dispatcharrOverride else requested,
                    streamStorageKey = cleanIncomingSecrets.streamStorageKey.ifBlank { previous.streamStorageKey },
                    epgCacheScope = if (keepEpgCache) cleanIncomingSecrets.epgCacheScope.ifBlank { previous.epgCacheScope } else "",
                    discoveredEpgUrls = if (samePlaylist && cleanIncomingSecrets.discoveredEpgUrls.isEmpty()) previous.discoveredEpgUrls else cleanIncomingSecrets.discoveredEpgUrls,
                )
                withContext(kotlinx.coroutines.NonCancellable) {
                    check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                    secretStore.setSecrets(source.id, mergedSecrets)
                    try {
                        db.playlistSourceDao().upsert(source.copy(
                            maxConnections = when {
                                isDispatcharr -> DispatcharrConnectionBudget.effective(dispatcharrOverride)
                                source.sourceType == SourceType.XTREAM.name -> minOf(requested, knownLimit ?: 1)
                                else -> requested
                            },
                            providerConnectionLimit = knownLimit.takeIf { srcTypeEnum == SourceType.XTREAM },
                            lastSyncEpochSec = if (samePlaylist) existing?.lastSyncEpochSec ?: 0L else 0L,
                            lastSyncReadCount = if (samePlaylist) existing?.lastSyncReadCount ?: -1 else -1,
                            lastSyncChannelCount = if (samePlaylist) existing?.lastSyncChannelCount ?: 0 else 0,
                            lastSyncEpgCount = if (samePlaylist) existing?.lastSyncEpgCount ?: 0 else 0,
                            lastSyncError = if (samePlaylist) existing?.lastSyncError.orEmpty() else "",
                            accountExpiryEpochSec = if (sameXtream) existing?.accountExpiryEpochSec else null,
                            playlistEtag = if (keepPlaylistCache) existing?.playlistEtag.orEmpty() else "",
                            playlistLastModified = if (keepPlaylistCache) existing?.playlistLastModified.orEmpty() else "",
                            epgEtag = if (keepEpgCache) existing?.epgEtag.orEmpty() else "",
                            epgLastModified = if (keepEpgCache) existing?.epgLastModified.orEmpty() else "",
                            serverTimezone = if (sameXtream) existing?.serverTimezone.orEmpty() else "",
                            manualExpiryEpochSec = com.dialbird.app.data.config.SourceExpiryPolicy.sanitizeEpochSec(source.manualExpiryEpochSec),
                        ))
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        runCatching { secretStore.setSecrets(source.id, previous) }
                            .onFailure { failure.addSuppressed(it) }
                        refreshActiveConfiguredSecrets()
                        throw failure
                    }
                    refreshActiveConfiguredSecrets()
                    // M25: Invalidate cached IPTV VOD catalog & UI state on source edit.
                    host.clearVodSourceCache(source.id)
                    withContext(mainImmediate) {
                        ui.update { cur ->
                            if (cur.iptvVod.selectedSourceId == source.id) {
                                cur.copy(iptvVod = IptvVodUiState())
                            } else {
                                cur
                            }
                        }
                    }
                }
                }
            }
        }
    }

    fun saveSourceAndSync(source: PlaylistSourceEntity, secrets: SourceSecrets, onSaved: (Boolean) -> Unit = {}) {
        scope.launch {
            try {
                persistSource(source, secrets)
                onSaved(true)
                syncSingleSource(source.id)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onSaved(false)
                showToast(str(VmStringKey.ERR_SOURCE_SAVE_FAILED))
            }
        }
    }

    fun deleteSource(sourceId: String) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        scope.launch {
            syncJob?.cancel()
            var blockedByParental = false
            try {
                configMutex.withLock {
                    if (ui.value.isMutationRestricted) {
                        blockedByParental = true
                        return@withLock
                    }
                    val remindersToCancel = withContext(ioDispatcher) {
                        val srcChannelIds = db.channelDao().getBySource(sourceId).map { it.channelId }.toSet()
                        if (srcChannelIds.isEmpty()) emptyList()
                        else db.reminderDao().getPending().filter { it.channelId in srcChannelIds }.map { it.reminderId }
                    }
                    syncRepository.deleteSource(sourceId)
                    remindersToCancel.forEach(platform::cancelReminderAlarm)
                    withContext(ioDispatcher) { refreshActiveConfiguredSecrets() }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                showToast(str(VmStringKey.ERR_SOURCE_REMOVE_FAILED))
                return@launch
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            if (ui.value.singlePlayer.isSinglePlayerOpen && ui.value.singlePlayer.activeSourceId == sourceId) {
                playback.closeSinglePlayer()
            }
            playback.stopGuidePreviewIfMatches { ch -> ch == null || ch.sourceId == sourceId }
            playback.stopCastPlaybackIfMatches { targetMatchesSource(it, sourceId) }
            host.clearVodSourceCache(sourceId)
            lateinit var nextOffsets: Map<String, Int>
            ui.update { cur ->
                nextOffsets = cur.sourceCatchupOffsets - sourceId
                cur.copy(
                    sourceCatchupOffsets = nextOffsets,
                    iptvVod = if (cur.iptvVod.selectedSourceId == sourceId) IptvVodUiState() else cur.iptvVod,
                )
            }
            withContext(ioDispatcher) {
                if (nextOffsets.isEmpty()) {
                    prefs.remove("source_catchup_offsets_json")
                } else {
                    prefs.putString("source_catchup_offsets_json", prefJson.encodeToString(nextOffsets))
                }
            }
            platform.clearVodReplayCache()
            clearStartupCacheSilently()
            host.reloadCatalogFromDb()
            host.refreshSportsData(force = false)
            showToast(str(VmStringKey.ERR_SOURCE_REMOVED))
        }
    }

    fun toggleSourceEnabled(source: PlaylistSourceEntity, enabled: Boolean) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        scope.launch {
            syncJob?.cancel()
            var blockedByParental = false
            try {
                configMutex.withLock {
                    if (ui.value.isMutationRestricted) {
                        blockedByParental = true
                        return@withLock
                    }
                    syncRepository.setSourceEnabled(source.id, enabled)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                return@launch
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            if (!enabled) {
                if (ui.value.singlePlayer.isSinglePlayerOpen && ui.value.singlePlayer.activeSourceId == source.id) {
                    playback.closeSinglePlayer()
                }
                playback.stopGuidePreviewIfMatches { ch -> ch == null || ch.sourceId == source.id }
                playback.stopCastPlaybackIfMatches { targetMatchesSource(it, source.id) }
                clearStartupCacheSilently()
            }
            host.reloadCatalogFromDb()
            host.refreshSportsData(force = false)
        }
    }

    internal fun targetMatchesSource(target: ActivePlaybackTarget?, sourceId: String): Boolean = when (target) {
        is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId == sourceId
        is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId == sourceId
        is ActivePlaybackTarget.ReplayVod -> target.replay.sourceId == sourceId
        is ActivePlaybackTarget.IptvVodItem -> target.item.sourceId == sourceId
        is ActivePlaybackTarget.JellyfinItemTarget,
        is ActivePlaybackTarget.PlexItemTarget,
        null -> false
    }

    fun reschedulePeriodicSyncAsync(forceUpdate: Boolean = true) {
        val st = ui.value
        scope.launch(ioDispatcher) {
            platform.schedulePeriodicSync(
                intervalHours = st.epgRefreshIntervalHours,
                enabled = st.bgSyncEnabled && (st.enabledModules.iptvLive || st.enabledModules.plex),
                allowMetered = st.syncOnMetered,
                forceUpdate = forceUpdate,
            )
        }
    }

    fun setBgSyncEnabled(enabled: Boolean) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        prefs.putBoolean(SyncPreferenceKeys.PREF_BG_SYNC_ENABLED, enabled)
        ui.update { it.copy(bgSyncEnabled = enabled) }
        reschedulePeriodicSyncAsync(forceUpdate = true)
        showToast(
            str(
                if (enabled) VmStringKey.SETTINGS_BG_SYNC_ENABLED_TOAST
                else VmStringKey.SETTINGS_BG_SYNC_DISABLED_TOAST,
            ),
        )
    }

    fun setBgSyncScope(scope: BackgroundSyncScope) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        prefs.putString(SyncPreferenceKeys.PREF_BG_SYNC_SCOPE, scope.name)
        ui.update { it.copy(bgSyncScope = scope) }
    }

    fun setSyncOnLaunch(enabled: Boolean) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        prefs.putBoolean("sync_on_launch", enabled)
        ui.update { it.copy(syncOnLaunch = enabled) }
    }

    fun setSyncOnMetered(enabled: Boolean) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        prefs.putBoolean("sync_on_metered", enabled)
        ui.update { it.copy(syncOnMetered = enabled) }
        reschedulePeriodicSyncAsync(forceUpdate = true)
    }

    fun setEpgRefreshIntervalHours(hours: Int) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        val safe = BackgroundSyncPolicy.clampIntervalHours(hours)
        prefs.putInt("epg_refresh_hours", safe)
        ui.update { it.copy(epgRefreshIntervalHours = safe) }
        reschedulePeriodicSyncAsync(forceUpdate = true)
        showToast(str(VmStringKey.ERR_BG_REFRESH_SET, safe))
    }

    fun setStartupCatalogCacheEnabled(enabled: Boolean) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        prefs.putBoolean(StartupCatalogCache.PREF_ENABLED, enabled)
        ui.update { it.copy(startupCatalogCacheEnabled = enabled) }
        if (!enabled) {
            clearStartupCacheSilently()
        } else {
            scheduleStartupCatalogCacheSave()
        }
    }

    private fun isStartupCacheDisallowed(st: com.dialbird.app.MainUiState): Boolean {
        val profileCacheDisallowed = st.activeProfile.isKidsProfile ||
            !st.channelGrouping.isEmpty ||
            !st.activeProfile.allowedGroupsJson.isNullOrBlank() ||
            !st.activeProfile.countryFilterJson.isNullOrBlank()
        return !st.enabledModules.iptvLive ||
            st.parent.enabled ||
            st.effectiveParentRules.restricted ||
            profileCacheDisallowed ||
            !st.startupCatalogCacheEnabled ||
            st.sources.isEmpty()
    }

    fun clearStartupCatalogCache() {
        if (ControllerAccessPolicy.isMutationBlocked(ui.value)) {
            host.openSettings()
            return
        }
        startupCacheGen.incrementAndGet()
        val priorSave = startupCacheSaveJob
        startupCacheSaveJob = null
        priorSave?.cancel()
        scope.launch(ioDispatcher) {
            startupCacheMutex.withLock {
                if (ControllerAccessPolicy.isMutationBlocked(ui.value)) return@withLock
                platform.clearStartupCache()
                withContext(mainImmediate) {
                    ui.update { it.copy(startupCacheStats = StartupCacheStats()) }
                    showToast(str(VmStringKey.SETTINGS_STARTUP_CACHE_CLEARED))
                }
            }
        }
    }

    fun clearStartupCacheSilently() {
        startupCacheGen.incrementAndGet()
        val priorSave = startupCacheSaveJob
        startupCacheSaveJob = null
        priorSave?.cancel()
        scope.launch(ioDispatcher) {
            startupCacheMutex.withLock {
                platform.clearStartupCache()
                withContext(mainImmediate) {
                    ui.update { it.copy(startupCacheStats = StartupCacheStats()) }
                }
            }
        }
    }

    fun scheduleStartupCatalogCacheSave() {
        if (!ui.value.enabledModules.iptvLive) {
            clearStartupCacheSilently()
            return
        }
        val myGen = startupCacheGen.incrementAndGet()
        startupCacheSaveJob?.cancel()
        startupCacheSaveJob = scope.launch(ioDispatcher) {
            delay(1_500L)
            startupCacheMutex.withLock {
                if (!isActive || startupCacheGen.get() != myGen) return@withLock
                val st = ui.value
                // PAR-01: the D-17 locked placeholder is a Kids-rules stand-in, not a Kids profile: keep (never clear or
                // overwrite) the restored profile's cache until its PIN is verified.
                if (st.isProfileSelectionRequired) return@withLock
                if (isStartupCacheDisallowed(st)) {
                    platform.clearStartupCache()
                    withContext(mainImmediate) {
                        ui.update { it.copy(startupCacheStats = StartupCacheStats()) }
                    }
                    return@withLock
                }
                if (!st.hasLoadedCatalog || host.catalogGen() == 0L) return@withLock
                val snapshot = StartupCatalogCache.buildSnapshot(
                    sources = st.sources,
                    visibleChannels = st.visibleChannels,
                    buckets = st.buckets,
                    favoriteOrderIds = st.favoriteOrderIds,
                    recentChannelIds = st.recentChannelIds,
                    epgByChannelId = st.epgByChannelId,
                    profileId = st.activeProfile.id,
                )
                // Re-check generation and parental/profile restrictions immediately before touching disk.
                val latest = ui.value
                if (!isActive || startupCacheGen.get() != myGen || latest.isProfileSelectionRequired) return@withLock
                if (isStartupCacheDisallowed(latest)) {
                    platform.clearStartupCache()
                    withContext(mainImmediate) {
                        ui.update { it.copy(startupCacheStats = StartupCacheStats()) }
                    }
                    return@withLock
                }
                val (_, stats) = if (platform is SuspendStartupCatalogWriter) {
                    platform.persistStartupCache(snapshot)
                } else {
                    platform.saveStartupCacheWithStats(snapshot)
                }
                withContext(mainImmediate) {
                    if (startupCacheGen.get() == myGen) {
                        ui.update { it.copy(startupCacheStats = stats) }
                    }
                }
            }
        }
    }

    private fun hasEnabledDispatcharrSource(): Boolean =
        ui.value.sources.any { it.enabled && it.sourceType == SourceType.DISPATCHARR.name }

    /**
     * Dispatcharr is the single source of truth, like Plex's HDHomeRun tuner: while the app is in the foreground,
     * cheaply fingerprint each Dispatcharr M3U every few minutes and refresh only that source when it changed
     * (EPG-only when just the guide is stale). Playback, Cast and recordings defer the refresh to the next tick.
     * Ticks are no-ops while no enabled Dispatcharr source exists (sources may still be loading on a cold
     * start, or be added later) or parental controls are restricted. No toasts on routine checks.
     */
    fun startDispatcharrWatcherIfNeeded() {
        if (!ui.value.enabledModules.iptvLive) return
        if (!host.isHostForeground() || !ui.value.isHostWindowVisible || dispatcharrWatchJob?.isActive == true) return
        dispatcharrWatchJob = scope.launch {
            delay(DispatcharrRefreshPolicy.FIRST_CHECK_DELAY_MS)
            while (isActive) {
                val st = ui.value
                if (st.enabledModules.iptvLive &&
                    host.isHostForeground() &&
                    st.isHostWindowVisible &&
                    hasEnabledDispatcharrSource() &&
                    syncJob?.isActive != true &&
                    !st.effectiveParentRules.restricted &&
                    !st.isProfileSelectionRequired
                ) {
                    runDispatcharrChangeCheck()
                }
                delay(DispatcharrRefreshPolicy.FOREGROUND_CHECK_INTERVAL_MS)
            }
        }
    }

    private suspend fun runDispatcharrChangeCheck() {
        val result = try {
            withContext(ioDispatcher) {
                dispatcharrChangeChecker.check(
                    globalDefaultUserAgent = ui.value.defaultUserAgent,
                    marketPrefs = host.buildUserMarketPrefs(),
                    isBusy = {
                        val cur = ui.value
                        platform.isPlaybackActiveOrRecent() ||
                            platform.hasRunningRecordings() ||
                            cur.cast.isConnectingOrConnected ||
                            cur.effectiveParentRules.restricted ||
                            cur.isProfileSelectionRequired
                    },
                )
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        val failed = result == null || result.errors.isNotEmpty()
        if (failed && !dispatcharrCheckFailing) {
            // Once per failure streak so an offline server does not flood the diagnostics ring.
            host.recordSyncEvent(completed = false)
        }
        dispatcharrCheckFailing = failed
        if (result != null && (result.refreshedSourceIds.isNotEmpty() || result.epgRefreshedSourceIds.isNotEmpty())) {
            host.reloadCatalogFromDb()
            host.refreshSportsData(force = false)
        }
        host.onGuideHealthUpdated()
    }
}

internal enum class LaunchSyncAction { NONE, FULL_SYNC, EPG_ONLY }

/** Result of [SourceSyncController.runPeriodicRefresh]. */
enum class PeriodicRefreshOutcome {
    /** Background Auto-Refresh is off, the IPTV module is disabled, or the store is not ready yet. */
    DISABLED,
    /** Nothing is older than the refresh interval. */
    NOT_DUE,
    /** A refresh is due but playback or a recording is active; try again later. */
    DEFERRED_BUSY,
    /** A sync launched elsewhere is already running. */
    ALREADY_SYNCING,
    /** No usable network (or metered network while metered refresh is off). */
    OFFLINE,
    /** A full or EPG-only refresh was started. */
    STARTED,
}

/**
 * The stale/never-synced decision of [SourceSyncController.maybeSyncOnLaunch], kept pure so it can be
 * unit-tested: a never-synced playlist (or a stale one under the full-catalogue scope) forces a full sync,
 * any other stale playlist or extra XMLTV source gets an EPG-only refresh, and a clock that went backwards
 * (now < last sync) counts as stale.
 */
internal object LaunchSyncPolicy {
    fun decide(
        enabled: List<PlaylistSourceEntity>,
        extraEnabled: List<ExtraEpgSourceEntity>,
        nowSec: Long,
        intervalHours: Int,
        scope: BackgroundSyncScope,
    ): LaunchSyncAction {
        val staleAgeSec = BackgroundSyncPolicy.clampIntervalHours(intervalHours) * 3600L
        val anyNeverSynced = enabled.any { it.lastSyncEpochSec == 0L }
        val anyPlaylistStale = enabled.any {
            it.lastSyncEpochSec == 0L || nowSec < it.lastSyncEpochSec || (nowSec - it.lastSyncEpochSec) >= staleAgeSec
        }
        val anyExtraStale = extraEnabled.any {
            it.lastSyncEpochSec == 0L || nowSec < it.lastSyncEpochSec || (nowSec - it.lastSyncEpochSec) >= staleAgeSec
        }
        if (!anyPlaylistStale && !anyExtraStale) return LaunchSyncAction.NONE
        return if (anyNeverSynced || (anyPlaylistStale && scope == BackgroundSyncScope.FULL_CATALOG_AND_EPG)) {
            LaunchSyncAction.FULL_SYNC
        } else {
            LaunchSyncAction.EPG_ONLY
        }
    }
}
