package com.dialbird.app.vm

import com.dialbird.app.vm.core.SuspendStartupCatalogWriter
import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.IptvVodUiState
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.HeadUnsupportedCache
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
import com.dialbird.app.data.ingest.ExtraEpgResult
import com.dialbird.app.data.ingest.HdHomeRunClient
import com.dialbird.app.data.ingest.HdHomeRunDiscoverInfo
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.mapping.SourceFilterDsl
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
import com.dialbird.app.vm.core.SynchronizedVmMap
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.vmCurrentTimeMs
import com.dialbird.app.vm.core.vmIoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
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
    fun onSourceProgressRemoved(rows: List<com.dialbird.app.data.db.PlaybackProgressEntity>) {}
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
    /** Notify dependents (e.g. Dispatcharr DVR caches) when secrets change or a source is disabled/deleted. */
    fun onSourceSecretsChanged(sourceId: String? = null) {}
    /** Evict cached Dispatcharr DVR JWT logins for [baseUrl] when credentials change or a source is removed/disabled. */
    fun evictDispatcharrLogins(baseUrl: String) {}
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
            // M185: Skip SyncRepository creation, secret reads, and M3U downloads while busy in production.
            if (busy()) return@DispatcharrChangeChecker com.dialbird.app.data.ingest.DispatcharrChangeCheckResult.EMPTY
            syncRepository.checkDispatcharrSourcesForChanges(
                globalDefaultUserAgent = ua,
                marketPrefs = market,
                isBusy = busy,
            )
        }

    private val _syncStatusText = MutableStateFlow("")
    val syncStatusText: StateFlow<String> = _syncStatusText.asStateFlow()

    /** A5: Per-provider active & queued sync indicators for source cards. */
    private val _activeSyncSourceId = MutableStateFlow<String?>(null)
    val activeSyncSourceId: StateFlow<String?> = _activeSyncSourceId.asStateFlow()
    private val _queuedSyncSourceIds = MutableStateFlow<Set<String>>(emptySet())
    val queuedSyncSourceIds: StateFlow<Set<String>> = _queuedSyncSourceIds.asStateFlow()

    private val queuedSourceIds = LinkedHashSet<String>()
    private val queuedGuideSourceIds = LinkedHashSet<String>()
    private val queuedExtraEpgIds = LinkedHashSet<String>()
    private var queuedEpgOnlyAll = false
    private var queuedExtraEpgAll = false
    private val completedPlaylistIds = HashSet<String>()
    private val completedGuideIds = HashSet<String>()
    private val queueLock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val extraEpgSyncJobs = SynchronizedVmMap<String, Job>()

    private data class QueuedSyncBatch(
        val fullIds: Set<String>,
        val guideIds: Set<String>,
        val epgOnlyAll: Boolean,
        val extraEpgAll: Boolean,
        val extraEpgIds: Set<String>,
    ) {
        val isEmpty: Boolean
            get() = fullIds.isEmpty() && guideIds.isEmpty() && !epgOnlyAll && !extraEpgAll && extraEpgIds.isEmpty()
    }

    private fun enqueueSource(sourceId: String) {
        if (sourceId.isBlank()) return
        kotlinx.atomicfu.locks.synchronized(queueLock) {
            queuedSourceIds.add(sourceId)
            queuedGuideSourceIds.remove(sourceId)
            _queuedSyncSourceIds.value = queuedSourceIds.toSet()
        }
    }

    private fun enqueueGuideSource(sourceId: String) {
        if (sourceId.isBlank()) return
        kotlinx.atomicfu.locks.synchronized(queueLock) {
            if (!queuedEpgOnlyAll && sourceId !in queuedSourceIds) {
                queuedGuideSourceIds.add(sourceId)
            }
        }
    }

    private fun enqueueEpgOnlyAll() {
        kotlinx.atomicfu.locks.synchronized(queueLock) {
            queuedEpgOnlyAll = true
            queuedGuideSourceIds.clear()
            queuedExtraEpgIds.clear()
            queuedExtraEpgAll = false
        }
    }

    private fun enqueueExtraEpgAll() {
        kotlinx.atomicfu.locks.synchronized(queueLock) {
            if (!queuedEpgOnlyAll) {
                queuedExtraEpgAll = true
                queuedExtraEpgIds.clear()
            }
        }
    }

    private fun removeQueuedExtraEpg(extraId: String) {
        if (extraId.isBlank()) return
        kotlinx.atomicfu.locks.synchronized(queueLock) {
            queuedExtraEpgIds.remove(extraId)
        }
    }

    private fun cancelAllExtraEpgSyncJobs() {
        for ((id, job) in extraEpgSyncJobs.snapshot()) {
            extraEpgSyncJobs.remove(id, job)
            job.cancel()
        }
    }

    private fun removeQueuedSource(sourceId: String) {
        if (sourceId.isBlank()) return
        kotlinx.atomicfu.locks.synchronized(queueLock) {
            queuedGuideSourceIds.remove(sourceId)
            if (queuedSourceIds.remove(sourceId)) {
                _queuedSyncSourceIds.value = queuedSourceIds.toSet()
            }
        }
    }

    private fun clearQueuedSources() {
        kotlinx.atomicfu.locks.synchronized(queueLock) {
            if (queuedSourceIds.isNotEmpty()) {
                queuedSourceIds.clear()
            }
            queuedGuideSourceIds.clear()
            queuedExtraEpgIds.clear()
            queuedEpgOnlyAll = false
            queuedExtraEpgAll = false
            _queuedSyncSourceIds.value = emptySet()
        }
    }

    private fun drainQueuedSourcesIfIdle(finishingJob: Job? = null) {
        val batch = kotlinx.atomicfu.locks.synchronized(queueLock) {
            val active = syncJob
            if (active != null && active !== finishingJob && active.isActive) return
            val snapshot = QueuedSyncBatch(
                fullIds = queuedSourceIds.toSet(),
                guideIds = queuedGuideSourceIds.toSet(),
                epgOnlyAll = queuedEpgOnlyAll,
                extraEpgAll = queuedExtraEpgAll,
                extraEpgIds = queuedExtraEpgIds.toSet(),
            )
            if (snapshot.isEmpty) return
            queuedSourceIds.clear()
            queuedGuideSourceIds.clear()
            queuedExtraEpgIds.clear()
            queuedEpgOnlyAll = false
            queuedExtraEpgAll = false
            _queuedSyncSourceIds.value = emptySet()
            snapshot
        }
        if (ui.value.isMutationRestricted) return
        if (finishingJob != null && syncJob === finishingJob) {
            syncJob = null
        }
        when {
            batch.fullIds.isNotEmpty() -> {
                if (!batch.epgOnlyAll && !batch.extraEpgAll && batch.guideIds.isEmpty() && batch.extraEpgIds.isEmpty()) {
                    syncSources(batch.fullIds)
                } else {
                    val guideOnlyIds = if (batch.epgOnlyAll) {
                        ui.value.sources.filter { it.enabled && it.id !in batch.fullIds }.mapTo(mutableSetOf()) { it.id }
                    } else {
                        batch.guideIds - batch.fullIds
                    }
                    val dueExtra = if (batch.epgOnlyAll || batch.extraEpgAll) null else batch.extraEpgIds
                    syncDueSources(
                        LaunchSyncPlan(
                            action = LaunchSyncAction.FULL_SYNC,
                            duePlaylistIds = batch.fullIds,
                            dueExtraEpgIds = dueExtra,
                            guideOnlyPlaylistIds = guideOnlyIds,
                        ),
                    )
                }
            }
            batch.epgOnlyAll -> syncEpgOnlyNow()
            batch.guideIds.isNotEmpty() -> syncDueSources(
                LaunchSyncPlan(
                    action = LaunchSyncAction.EPG_ONLY,
                    duePlaylistIds = batch.guideIds,
                    dueExtraEpgIds = if (batch.extraEpgAll) null else batch.extraEpgIds,
                ),
            )
            batch.extraEpgAll -> syncExtraEpgSourcesNow()
            batch.extraEpgIds.isNotEmpty() -> syncDueSources(
                LaunchSyncPlan(
                    action = LaunchSyncAction.EPG_ONLY,
                    duePlaylistIds = emptySet(),
                    dueExtraEpgIds = batch.extraEpgIds,
                ),
            )
        }
    }

    private fun resetActiveRunTracking() {
        kotlinx.atomicfu.locks.synchronized(queueLock) {
            completedPlaylistIds.clear()
            completedGuideIds.clear()
            _activeSyncSourceId.value = null
        }
    }

    private fun markPlaylistDone(sourceId: String) {
        kotlinx.atomicfu.locks.synchronized(queueLock) { completedPlaylistIds.add(sourceId) }
    }

    private fun markGuideDone(sourceId: String) {
        kotlinx.atomicfu.locks.synchronized(queueLock) { completedGuideIds.add(sourceId) }
    }

    private fun recordSourceProgress(sourceId: String, @Suppress("UNUSED_PARAMETER") stage: String) {
        _activeSyncSourceId.value = sourceId
    }

    @Volatile private var syncJob: Job? = null
        set(value) {
            field = value
            value?.invokeOnCompletion {
                if (syncJob === value) {
                    activeSyncScope = null
                    _activeSyncSourceId.value = null
                }
            }
        }
    @Volatile private var launchSyncGraceJob: Job? = null

    /** M89: Tracks the active sync's scope so source edits/toggles/deletes can resume interrupted other-source syncs. */
    private sealed interface ActiveSyncScope {
        data object All : ActiveSyncScope
        data object EpgOnly : ActiveSyncScope
        data object ExtraEpg : ActiveSyncScope
        data class Sources(val ids: Set<String>) : ActiveSyncScope
        class Due(val plan: LaunchSyncPlan) : ActiveSyncScope
    }

    @Volatile private var activeSyncScope: ActiveSyncScope? = null

    private data class InterruptedSync(
        val job: Job,
        val operation: ActiveSyncScope,
        val donePlaylists: Set<String>,
        val doneGuides: Set<String>,
    )

    private fun cancelActiveSyncAndCaptureScope(): InterruptedSync? {
        val job = syncJob
        if (job?.isActive != true) return null
        val captured = activeSyncScope
        val (doneP, doneG) = kotlinx.atomicfu.locks.synchronized(queueLock) {
            completedPlaylistIds.toSet() to completedGuideIds.toSet()
        }
        activeSyncScope = null
        job.cancel()
        return captured?.let { InterruptedSync(job, it, doneP, doneG) }
    }

    private fun resumeInterruptedSyncScope(
        interrupted: InterruptedSync?,
        includeSourceId: String? = null,
        excludeSourceId: String? = null,
        includeSourceIds: Set<String> = setOfNotNull(includeSourceId),
    ) {
        // Only the mutation that cancelled this job may restart it. Another refresh,
        // module shutdown or a profile change invalidates its right to resume.
        if (ui.value.isMutationRestricted || (interrupted != null && syncJob !== interrupted.job)) return
        val donePlaylists = interrupted?.donePlaylists.orEmpty()
        val doneGuides = interrupted?.doneGuides.orEmpty()
        when (val operation = interrupted?.operation) {
            null -> syncSources(includeSourceIds)
            ActiveSyncScope.All -> {
                val allEnabled = ui.value.sources.filter { it.enabled }.mapTo(mutableSetOf()) { it.id }
                val remainingPlaylists = (allEnabled - donePlaylists) + includeSourceIds - listOfNotNull(excludeSourceId)
                val remainingGuides = (allEnabled - doneGuides) - remainingPlaylists - listOfNotNull(excludeSourceId)
                if (remainingPlaylists.size == allEnabled.size && remainingGuides.isEmpty()) {
                    syncAllSources()
                } else if (remainingPlaylists.isNotEmpty() || remainingGuides.isNotEmpty() || ui.value.extraEpgSources.any { it.enabled }) {
                    syncDueSources(
                        LaunchSyncPlan(
                            action = if (remainingPlaylists.isEmpty()) LaunchSyncAction.EPG_ONLY else LaunchSyncAction.FULL_SYNC,
                            duePlaylistIds = remainingPlaylists.ifEmpty { remainingGuides },
                            dueExtraEpgIds = null,
                            guideOnlyPlaylistIds = if (remainingPlaylists.isEmpty()) emptySet() else remainingGuides,
                        ),
                    )
                }
            }
            ActiveSyncScope.EpgOnly -> {
                val remainingGuides = ui.value.sources
                    .filter { it.enabled && it.id !in includeSourceIds && it.id !in doneGuides && it.id != excludeSourceId }
                    .mapTo(mutableSetOf()) { it.id }
                if (includeSourceIds.isNotEmpty()) {
                    syncDueSources(
                        LaunchSyncPlan(
                            action = LaunchSyncAction.FULL_SYNC,
                            duePlaylistIds = includeSourceIds,
                            dueExtraEpgIds = null,
                            guideOnlyPlaylistIds = remainingGuides,
                        ),
                    )
                } else if (remainingGuides.isEmpty() && doneGuides.isNotEmpty()) {
                    syncExtraEpgSourcesNow()
                } else {
                    if (doneGuides.isEmpty()) {
                        syncEpgOnlyNow()
                    } else {
                        syncDueSources(
                            LaunchSyncPlan(
                                action = LaunchSyncAction.EPG_ONLY,
                                duePlaylistIds = remainingGuides,
                                dueExtraEpgIds = null,
                            ),
                        )
                    }
                }
            }
            ActiveSyncScope.ExtraEpg -> {
                if (includeSourceIds.isNotEmpty()) {
                    syncDueSources(
                        LaunchSyncPlan(
                            action = LaunchSyncAction.FULL_SYNC,
                            duePlaylistIds = includeSourceIds,
                            dueExtraEpgIds = null,
                        ),
                    )
                } else {
                    syncExtraEpgSourcesNow()
                }
            }
            is ActiveSyncScope.Due -> {
                val plan = operation.plan
                val full = plan.action == LaunchSyncAction.FULL_SYNC
                val primary = plan.duePlaylistIds ?: ui.value.sources.filter { it.enabled }.mapTo(mutableSetOf()) { it.id }
                val interruptedPrimaryGuides = if (full) (primary intersect donePlaylists) - doneGuides else emptySet()
                val fullIds = ((if (full) primary else emptySet()) - donePlaylists) + includeSourceIds - listOfNotNull(excludeSourceId)
                val guideIds = (((if (full) plan.guideOnlyPlaylistIds else primary) + interruptedPrimaryGuides) - doneGuides) - fullIds - listOfNotNull(excludeSourceId)
                if (fullIds.isNotEmpty() || guideIds.isNotEmpty() || plan.dueExtraEpgIds?.isEmpty() != true) {
                    syncDueSources(
                        plan.copy(
                            action = if (fullIds.isEmpty()) LaunchSyncAction.EPG_ONLY else LaunchSyncAction.FULL_SYNC,
                            duePlaylistIds = fullIds.ifEmpty { guideIds },
                            guideOnlyPlaylistIds = if (fullIds.isEmpty()) emptySet() else guideIds,
                        )
                    )
                }
            }
            is ActiveSyncScope.Sources -> {
                val fullIds = buildSet {
                    addAll(operation.ids)
                    removeAll(donePlaylists)
                    addAll(includeSourceIds)
                    if (excludeSourceId != null) remove(excludeSourceId)
                }
                val guideIds = ((operation.ids intersect donePlaylists) - doneGuides) - fullIds - listOfNotNull(excludeSourceId)
                when {
                    guideIds.isEmpty() -> syncSources(fullIds)
                    fullIds.isEmpty() -> syncDueSources(
                        LaunchSyncPlan(
                            action = LaunchSyncAction.EPG_ONLY,
                            duePlaylistIds = guideIds,
                            dueExtraEpgIds = emptySet(),
                        ),
                    )
                    else -> syncDueSources(
                        LaunchSyncPlan(
                            action = LaunchSyncAction.FULL_SYNC,
                            duePlaylistIds = fullIds,
                            dueExtraEpgIds = emptySet(),
                            guideOnlyPlaylistIds = guideIds,
                        ),
                    )
                }
            }
        }
        if (interrupted != null && syncJob === interrupted.job) {
            drainQueuedSourcesIfIdle(interrupted.job)
        }
    }

    internal fun syncSources(ids: Set<String>) {
        when {
            ids.size == 1 -> requestSingleSource(ids.first(), displayedHold = null)
            ids.size > 1 -> syncDueSources(
                LaunchSyncPlan(
                    action = LaunchSyncAction.FULL_SYNC,
                    duePlaylistIds = ids,
                    dueExtraEpgIds = emptySet(),
                ),
            )
        }
    }

    /** Foreground-only watcher that follows Dispatcharr edits (see [startDispatcharrWatcherIfNeeded]). */
    private var dispatcharrWatchJob: Job? = null
    private var dispatcharrCheckFailing = false
    private val startupCacheMutex = Mutex()
    private val startupCacheGen = VmAtomicLong(0L)
    private var startupCacheSaveJob: Job? = null
    private var recentsCacheSaveJob: Job? = null
    @Volatile private var activeSyncCount = 0
    private val syncCountLock = kotlinx.atomicfu.locks.SynchronizedObject()
    private val prefJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val db: DialbirdDatabase get() = dbProvider()

    private fun showToast(msg: String) = toasts.showToast(msg)
    private fun str(key: VmStringKey, vararg args: Any): String = strings.str(key, *args)
    private fun quantity(key: VmPluralKey, count: Int, vararg args: Any): String = strings.quantity(key, count, *args)

    /** True while a full, single-source, EPG-only or extra-EPG sync launched here is running. */
    val isSyncRunning: Boolean get() = syncJob?.isActive == true

    /** Cancels any pending launch-sync grace delay (e.g. playback started or manual sync triggered). */
    fun cancelPendingLaunchSync() {
        launchSyncGraceJob?.cancel()
        launchSyncGraceJob = null
    }

    internal val isLaunchSyncGracePending: Boolean get() = launchSyncGraceJob?.isActive == true

    fun readGuideHealthSnapshot() = syncRepository.readGuideHealthSnapshot()

    /** T01: Clears guide-health shrinkage baselines after legitimate EPG URL, group filter, or mapping edits. */
    fun resetGuideBaselinesForSource(sourceId: String) {
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty()) return
        runCatching { syncRepository.resetGuideBaselinesForSource(cleanId) }
    }

    /** T01: Explicitly accepts a held reduced guide feed for [sourceId]/[feedKey] and triggers a guide refresh. */
    suspend fun acceptHeldGuideFeed(sourceId: String, feedKey: String = "*") {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty()) return
        val cleanFeedKey = feedKey.trim().ifEmpty { "*" }
        val result = withContext(ioDispatcher) {
            configMutex.withLock {
                if (ui.value.isMutationRestricted) return@withLock null
                val isExtra = db.extraEpgSourceDao().getById(cleanId) != null
                syncRepository.acceptHeldGuideFeed(cleanId, cleanFeedKey)
                isExtra to runCatching { syncRepository.readGuideHealthSnapshot() }.getOrNull()
            }
        }
        if (result == null) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val (isExtraEpg, snapshot) = result
        host.onGuideHealthUpdated()
        withContext(mainImmediate) {
            if (snapshot != null) {
                ui.update { cur -> cur.copy(guideHealthBySource = snapshot) }
            }
            if (isExtraEpg) {
                syncExtraEpgSourcesNow()
            } else {
                retryGuideForSource(cleanId)
            }
        }
    }

    /** A9: Apply a suggested EPG offset (minutes) using a metadata-only save (zero download). */
    fun acceptSuggestedEpgOffset(sourceId: String, offsetMinutes: Int) {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty()) return
        val clamped = offsetMinutes.coerceIn(-720, 720)
        scope.launch(ioDispatcher) {
            var updated = false
            var blockedByParental = false
            configMutex.withLock {
                if (ui.value.isMutationRestricted) {
                    blockedByParental = true
                    return@withLock
                }
                val existing = db.playlistSourceDao().getById(cleanId) ?: return@withLock
                db.playlistSourceDao().updateSourceMetadata(
                    id = existing.id,
                    name = existing.name,
                    priority = existing.priority,
                    epgOffsetMinutes = clamped,
                    manualExpiryEpochSec = existing.manualExpiryEpochSec,
                    maxConnections = existing.maxConnections,
                )
                syncRepository.clearSuggestedOffset(cleanId)
                updated = true
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            if (!updated) return@launch
            host.onGuideHealthUpdated()
            withContext(mainImmediate) {
                ui.update { cur ->
                    cur.copy(
                        guideMappingRevision = cur.guideMappingRevision + 1,
                        guideHealthBySource = syncRepository.readGuideHealthSnapshot(),
                    )
                }
            }
        }
    }

    /** A9: Dismiss a suggested EPG offset without modifying the provider configuration. */
    fun dismissSuggestedEpgOffset(sourceId: String) {
        if (ui.value.isMutationRestricted) {
            showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty()) return
        scope.launch(ioDispatcher) {
            var dismissed = false
            var blockedByParental = false
            configMutex.withLock {
                if (ui.value.isMutationRestricted) {
                    blockedByParental = true
                    return@withLock
                }
                syncRepository.dismissSuggestedOffset(cleanId)
                dismissed = true
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            if (!dismissed) return@launch
            host.onGuideHealthUpdated()
            withContext(mainImmediate) {
                ui.update { cur -> cur.copy(guideHealthBySource = syncRepository.readGuideHealthSnapshot()) }
            }
        }
    }

    /** The VM's own idle-status writes (catalogue projection, startup cache hydrate, language change). */
    fun publishSyncStatusText(text: String) {
        _syncStatusText.value = text
    }

    /** Backup restore: `syncJob?.cancel()` before it rewrites the source tables. */
    fun cancelSyncJob() {
        cancelPendingLaunchSync()
        activeSyncScope = null
        clearQueuedSources()
        cancelAllExtraEpgSyncJobs()
        syncJob?.cancel()
    }

    /** Module gating: cancel active IPTV sync/watcher jobs without killing [scope]. */
    fun shutdownForModuleDisabled() {
        cancelPendingLaunchSync()
        activeSyncScope = null
        clearQueuedSources()
        cancelAllExtraEpgSyncJobs()
        syncJob?.cancel()
        syncJob = null
        dispatcharrWatchJob?.cancel()
        dispatcharrWatchJob = null
        startupCacheGen.incrementAndGet()
        startupCacheSaveJob?.cancel()
        startupCacheSaveJob = null
        cancelRecentsCacheSave()
    }

    override fun onCleared() {
        super.onCleared()
        cancelPendingLaunchSync()
        clearQueuedSources()
        cancelAllExtraEpgSyncJobs()
        syncJob?.cancel()
        syncJob = null
        dispatcharrWatchJob?.cancel()
        dispatcharrWatchJob = null
        startupCacheGen.incrementAndGet()
        startupCacheSaveJob?.cancel()
        startupCacheSaveJob = null
        cancelRecentsCacheSave()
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
            StreamUrlResolver.refreshConfiguredSecrets(secretStore)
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

    internal fun isNetworkOnline(): Boolean = platform.hasInternetCapability()

    private fun isPlaybackOrSyncBlockingLaunchSync(): Boolean =
        syncJob?.isActive == true ||
            platform.isPlaybackActiveOrRecent() ||
            ui.value.singlePlayer.isSinglePlayerOpen ||
            ui.value.multiView.tileChannels.isNotEmpty()

    fun maybeSyncOnLaunch() = maybeSyncOnLaunch(graceDelayMs = LAUNCH_SYNC_GRACE_MS)

    internal fun maybeSyncOnLaunch(graceDelayMs: Long) {
        val st = ui.value
        if (!st.enabledModules.iptvLive) return
        if (!st.syncOnLaunch) return
        if (isPlaybackOrSyncBlockingLaunchSync()) return
        launchSyncGraceJob?.cancel()
        launchSyncGraceJob = scope.launch(ioDispatcher) {
            try {
                if (graceDelayMs > 0L) {
                    delay(graceDelayMs)
                }
                val current = ui.value
                if (!current.enabledModules.iptvLive || !current.syncOnLaunch) return@launch
                if (isPlaybackOrSyncBlockingLaunchSync()) return@launch
                if (!platform.hasInternetCapability()) return@launch
                if (!ui.value.syncOnMetered && platform.isActiveNetworkMetered()) return@launch
                val enabled = db.playlistSourceDao().getEnabled()
                val extraEnabled = db.extraEpgSourceDao().getEnabled()
                if (enabled.isEmpty() && extraEnabled.isEmpty()) return@launch
                val nowSec = nowMs() / 1000L
                val prelimPlan = LaunchSyncPolicy.planDueSources(
                    enabled = enabled,
                    extraEnabled = extraEnabled,
                    nowSec = nowSec,
                    intervalHours = ui.value.epgRefreshIntervalHours,
                    scope = ui.value.bgSyncScope,
                )
                if (prelimPlan.action == LaunchSyncAction.NONE) return@launch
                val needsBackoffCheck = enabled.any { it.lastSyncError.isNotBlank() || it.lastSyncEpochSec == 0L } ||
                    extraEnabled.any { !it.lastError.isNullOrBlank() || it.lastSyncEpochSec == 0L }
                val plan = if (needsBackoffCheck) {
                    LaunchSyncPolicy.planDueSources(
                        enabled = enabled,
                        extraEnabled = extraEnabled,
                        nowSec = nowSec,
                        intervalHours = ui.value.epgRefreshIntervalHours,
                        scope = ui.value.bgSyncScope,
                        healthBySourceId = runSuspendCatching { syncRepository.guideHealthSnapshot() }.getOrDefault(emptyMap()),
                    )
                } else {
                    prelimPlan
                }
                if (plan.action == LaunchSyncAction.NONE) return@launch
                if (isPlaybackOrSyncBlockingLaunchSync()) return@launch
                withContext(mainImmediate) {
                    if (!isPlaybackOrSyncBlockingLaunchSync()) {
                        syncDueSources(plan, cancelLaunchGrace = false)
                    }
                }
            } finally {
                val thisJob = currentCoroutineContext()[Job]
                if (launchSyncGraceJob === thisJob) {
                    launchSyncGraceJob = null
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
        val nowSec = nowMs() / 1000L
        val prelimPlan = LaunchSyncPolicy.planDueSources(
            enabled = enabled,
            extraEnabled = extraEnabled,
            nowSec = nowSec,
            intervalHours = cur.epgRefreshIntervalHours,
            scope = cur.bgSyncScope,
        )
        if (prelimPlan.action == LaunchSyncAction.NONE) return PeriodicRefreshOutcome.NOT_DUE
        if (!allowWhileBusy && (platform.isPlaybackActiveOrRecent() || platform.hasRunningRecordings())) {
            return PeriodicRefreshOutcome.DEFERRED_BUSY
        }
        val needsBackoffCheck = enabled.any { it.lastSyncError.isNotBlank() || it.lastSyncEpochSec == 0L } ||
            extraEnabled.any { !it.lastError.isNullOrBlank() || it.lastSyncEpochSec == 0L }
        val plan = if (needsBackoffCheck) {
            val healthBySourceId = withContext(ioDispatcher) {
                runSuspendCatching { syncRepository.guideHealthSnapshot() }.getOrDefault(emptyMap())
            }
            LaunchSyncPolicy.planDueSources(
                enabled = enabled,
                extraEnabled = extraEnabled,
                nowSec = nowSec,
                intervalHours = cur.epgRefreshIntervalHours,
                scope = cur.bgSyncScope,
                healthBySourceId = healthBySourceId,
            )
        } else {
            prelimPlan
        }
        if (plan.action == LaunchSyncAction.NONE) return PeriodicRefreshOutcome.NOT_DUE
        return withContext(mainImmediate) {
            if (syncJob?.isActive == true) return@withContext PeriodicRefreshOutcome.ALREADY_SYNCING
            syncDueSources(plan)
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

    /** The saved include/exclude filter text for [sourceId], or "" when the source is unfiltered. */
    fun sourceFilterExpression(sourceId: String): String = readSourceFilters()[sourceId].orEmpty()

    internal fun readSourceFilters(): Map<String, String> =
        prefs.getString(SyncRepository.PREF_SOURCE_FILTER_DSL_JSON)?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { prefJson.decodeFromString<Map<String, String>>(raw) }.getOrNull()
        }.orEmpty()

    private fun writeSourceFilter(sourceId: String, expression: String) {
        val current = readSourceFilters()
        if (current[sourceId].orEmpty() == expression) return
        val next = if (expression.isEmpty()) current - sourceId else current + (sourceId to expression)
        if (next.isEmpty()) {
            prefs.remove(SyncRepository.PREF_SOURCE_FILTER_DSL_JSON)
        } else {
            prefs.putString(SyncRepository.PREF_SOURCE_FILTER_DSL_JSON, prefJson.encodeToString(next))
        }
    }

    /**
     * Stored stream addresses embed the udpxy relay, so an unchanged playlist (HTTP 304) must still be read
     * again after the relay changes. Only enabled LAN playlists can use the relay, so only those are synced.
     */
    fun resyncPlaylistsForRelayChange() {
        scope.launch {
            val interrupted = cancelActiveSyncAndCaptureScope()
            val affected = try {
                withContext(ioDispatcher) {
                    configMutex.withLock {
                        SyncRepository.globalSyncMutex.withLock {
                            val playlists = db.playlistSourceDao().getAll()
                                .filter {
                                    SourceType.fromString(it.sourceType) == SourceType.M3U_PLAYLIST &&
                                        StreamUrlResolver.isSourceConfiguredOnPrivateLan(
                                            SourceType.M3U_PLAYLIST, secretStore.getSecrets(it.id),
                                        )
                                }
                            playlists.forEach {
                                db.playlistSourceDao().upsert(it.copy(playlistEtag = "", playlistLastModified = ""))
                            }
                            playlists.filter { it.enabled }.mapTo(mutableSetOf()) { it.id }
                        }
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                resumeInterruptedSyncScope(interrupted)
                showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                return@launch
            }
            resumeInterruptedSyncScope(interrupted, includeSourceIds = affected)
        }
    }

    fun updateSourceIncludedGroups(sourceId: String, selectedGroups: Collection<String>) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        val encoded = SourceGroupFilter.encodeAllowedGroups(selectedGroups)
        val savedCount = if (encoded == null) 0 else SourceGroupFilter.parseDisplayGroups(encoded).size
        scope.launch {
            val interrupted = cancelActiveSyncAndCaptureScope()
            var blockedByParental = false
            try {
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
                                    lastSyncReadCount = -1,
                                    playlistEtag = "",
                                    playlistLastModified = "",
                                    epgEtag = "",
                                    epgLastModified = "",
                                )
                            )
                            resetGuideBaselinesForSource(sourceId)
                        }
                    }
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                resumeInterruptedSyncScope(interrupted)
                showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                return@launch
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            showToast(
                if (encoded == null) str(VmStringKey.SOURCE_GROUPS_FILTER_CLEARED)
                else quantity(VmPluralKey.SOURCE_GROUPS_FILTER_SAVED_PLURAL, savedCount)
            )
            resumeInterruptedSyncScope(interrupted, includeSourceId = sourceId)
        }
    }

    private suspend fun runTrackedExtraEpgSync(entity: ExtraEpgSourceEntity): String? {
        var syncError: String? = null
        val job = scope.launch(ioDispatcher, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var started = false
            var ended = false
            try {
                withContext(mainImmediate) {
                    beginSync(str(VmStringKey.ERR_SYNCING_EXTRA_EPG))
                    started = true
                }
                syncError = syncExtraEpgSourcesLocked(listOf(entity))
                ended = true
                withContext(NonCancellable + mainImmediate) { endSync(syncError) }
            } finally {
                if (started && !ended) {
                    withContext(NonCancellable + mainImmediate) { endSync(null) }
                }
            }
        }
        extraEpgSyncJobs.replace(entity.id, job)?.cancel()
        job.start()
        try {
            job.join()
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            job.cancel()
            throw cancel
        } finally {
            extraEpgSyncJobs.remove(entity.id, job)
        }
        return syncError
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
            resetGuideBaselinesForSource(entity.id)
            refreshActiveConfiguredSecrets()
            val extraHosts = buildExtraEpgDisplayHosts()
            withContext(mainImmediate) {
                ui.update { it.copy(extraEpgDisplayHosts = extraHosts) }
            }
            showToast(str(VmStringKey.ERR_EXTRA_EPG_ADDED, cleanName))
            val syncedErr = runTrackedExtraEpgSync(entity)
            if (db.extraEpgSourceDao().getById(entity.id) == null) return@launch
            withContext(mainImmediate) {
                host.rebuildEpgAndSportsIndex()
                if (syncedErr == null) runPostSyncHooks(refreshSports = false, forceSports = false)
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
        scope.launch {
            runSuspendCatching { toggleExtraEpgSourceAndAwait(id) }
                .onFailure { showToast(str(VmStringKey.ERR_SYNC_COULD_NOT_FINISH)) }
        }
    }

    internal suspend fun toggleExtraEpgSourceAndAwait(id: String) = withContext(ioDispatcher) {
        var blockedByParental = false
        val needsSync = configMutex.withLock {
            if (ui.value.isMutationRestricted) {
                blockedByParental = true
                return@withLock null
            }
            val existing = checkNotNull(db.extraEpgSourceDao().getById(id))
            val nextEnabled = !existing.enabled
            SyncRepository.globalSyncMutex.withLock {
                db.extraEpgSourceDao().setEnabled(id, nextEnabled)
                SyncRepository.invalidateGuideProjection()
            }
            if (nextEnabled && existing.programCount == 0) existing.copy(enabled = true, epgUrl = "") else null
        }
        if (blockedByParental) {
            error(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
        }
        if (needsSync != null) {
            runTrackedExtraEpgSync(needsSync)
            if (db.extraEpgSourceDao().getById(id) == null) return@withContext
        }
        withContext(mainImmediate) {
            host.rebuildEpgAndSportsIndex()
            runPostSyncHooks(refreshSports = false, forceSports = false)
        }
    }

    fun deleteExtraEpgSource(id: String) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        scope.launch {
            runSuspendCatching { deleteExtraEpgSourceAndAwait(id) }
                .onFailure { showToast(str(VmStringKey.ERR_SYNC_COULD_NOT_FINISH)) }
        }
    }

    internal suspend fun deleteExtraEpgSourceAndAwait(id: String) = withContext(ioDispatcher) {
        if (ui.value.isMutationRestricted) {
            error(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
        }
        removeQueuedExtraEpg(id)
        extraEpgSyncJobs.remove(id)?.let { job ->
            if (job !== currentCoroutineContext()[Job]) job.cancelAndJoin() else job.cancel()
        }
        var blockedByParental = false
        configMutex.withLock {
            if (ui.value.isMutationRestricted) {
                blockedByParental = true
                return@withLock
            }
            SyncRepository.globalSyncMutex.withLock {
                checkNotNull(db.extraEpgSourceDao().getById(id))
                if (db.playlistSourceDao().getById(id) == null) {
                    db.epgProgramDao().deleteBySource(id)
                    db.epgProgramDao().deleteStagingBySource("${id}__staging")
                }
                db.extraEpgSourceDao().deleteById(id)
                syncRepository.removeExtraEpgHealth(id)
                SyncRepository.invalidateGuideProjection()
                secretStore.deleteExtraEpgUrl(id)
                refreshActiveConfiguredSecrets()
            }
        }
        if (blockedByParental) {
            error(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
        }
        val extraHosts = buildExtraEpgDisplayHosts()
        withContext(mainImmediate) {
            ui.update { it.copy(extraEpgDisplayHosts = extraHosts) }
            host.rebuildEpgAndSportsIndex()
        }
        showToast(str(VmStringKey.ERR_EXTRA_EPG_REMOVED))
    }

    private fun launchManagedSync(
        scopeTag: ActiveSyncScope,
        initialStatus: String? = null,
        resetTracking: Boolean = true,
        cancelStatus: String? = null,
        errorStatus: String? = str(VmStringKey.ERR_SYNC_INTERRUPTED),
        errorToast: String? = str(VmStringKey.ERR_SYNC_COULD_NOT_FINISH),
        refreshSportsOnSuccess: Boolean = false,
        forceSportsOnSuccess: Boolean = false,
        onCancel: ((kotlinx.coroutines.CancellationException) -> Unit)? = null,
        onFailure: ((Throwable) -> Unit)? = null,
        body: suspend (beginIfDeferred: (String) -> Unit, finishSync: (String?) -> Unit) -> Boolean,
    ) {
        activeSyncScope = scopeTag
        if (resetTracking) resetActiveRunTracking()
        syncJob = scope.launch {
            val thisJob = currentCoroutineContext()[Job]
            var syncStarted = false
            var syncEnded = false
            fun startSync(status: String) {
                if (!syncStarted) {
                    syncStarted = true
                    beginSync(status)
                }
            }
            fun finishSync(status: String? = null) {
                if (syncStarted && !syncEnded) {
                    syncEnded = true
                    endSync(status)
                }
            }
            if (initialStatus != null) {
                startSync(initialStatus)
            }
            var failedWithThrowable = false
            try {
                val synced = try {
                    body(::startSync, ::finishSync)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    finishSync(cancelStatus)
                    onCancel?.invoke(cancel)
                    throw cancel
                } catch (err: Throwable) {
                    if (onFailure != null) {
                        finishSync(errorStatus)
                        onFailure(err)
                        false
                    } else if (err is Exception) {
                        if (activeSyncScope == scopeTag) activeSyncScope = null
                        finishSync(errorStatus)
                        if (errorToast != null) showToast(errorToast)
                        false
                    } else {
                        failedWithThrowable = true
                        throw err
                    }
                }
                if (synced) {
                    runPostSyncHooks(refreshSports = refreshSportsOnSuccess, forceSports = forceSportsOnSuccess)
                }
            } finally {
                finishSync(if (failedWithThrowable) errorStatus else null)
                if (activeSyncScope == scopeTag) activeSyncScope = null
                if (currentCoroutineContext().isActive) {
                    drainQueuedSourcesIfIdle(thisJob)
                }
            }
        }
    }

    fun syncExtraEpgSourcesNow() {
        cancelPendingLaunchSync()
        if (syncJob?.isActive == true) {
            enqueueExtraEpgAll()
            return
        }
        launchManagedSync(
            scopeTag = ActiveSyncScope.ExtraEpg,
            initialStatus = null,
            resetTracking = false,
            errorStatus = null,
            errorToast = str(VmStringKey.ERR_EXTRA_EPG_SYNC_FAILED),
            refreshSportsOnSuccess = false,
            forceSportsOnSuccess = false,
        ) { startSync, finishSync ->
            val enabled = withContext(ioDispatcher) { db.extraEpgSourceDao().getEnabled() }
            if (enabled.isEmpty()) return@launchManagedSync false
            startSync(str(VmStringKey.ERR_SYNCING_EXTRA_EPG))
            val result = withContext(ioDispatcher) { refreshExtraGuides(enabled) }
            if (result.anySucceeded) host.rebuildEpgAndSportsIndex()
            if (activeSyncScope == ActiveSyncScope.ExtraEpg) activeSyncScope = null
            finishSync(result.error)
            if (result.error != null) showToast(str(VmStringKey.ERR_EXTRA_EPG_WARNING, result.error))
            else showToast(str(VmStringKey.ERR_SYNCED_EXTRA_EPG))
            result.anySucceeded
        }
    }

    fun retryGuideForSource(id: String) {
        if (id.isBlank() || ui.value.isMutationRestricted) return
        cancelPendingLaunchSync()
        if (syncJob?.isActive == true) {
            enqueueGuideSource(id)
            return
        }
        syncDueSources(LaunchSyncPlan(LaunchSyncAction.EPG_ONLY, setOf(id), emptySet()))
    }

    private suspend fun refreshEpgOnly(): List<String> {
        val summary = syncRepository.syncEpgOnlyEnabledSources(
            globalDefaultUserAgent = ui.value.defaultUserAgent,
            onGuideFinished = ::markGuideDone,
            onSourceProgress = ::recordSourceProgress,
        )
        val extraError = withContext(ioDispatcher) {
            val enabled = db.extraEpgSourceDao().getEnabled()
            if (enabled.isEmpty()) null else syncExtraEpgSourcesLocked(enabled)
        }
        host.rebuildEpgAndSportsIndex()
        return summary.errorMessages + listOfNotNull(extraError)
    }

    internal suspend fun syncEpgForEditor(): String {
        val deferred = kotlinx.coroutines.CompletableDeferred<String>()
        withContext(mainImmediate) {
            check(!ui.value.isMutationRestricted && !ui.value.isSyncing && syncJob?.isActive != true)
            cancelPendingLaunchSync()
            // P11-03: Assign to shared syncJob so edits/restores/module shutdown see and cancel it,
            // and closing the browser tab cannot abort an in-flight guide refresh.
            val interruptedStatus = str(VmStringKey.ERR_SYNC_INTERRUPTED)
            launchManagedSync(
                scopeTag = ActiveSyncScope.EpgOnly,
                initialStatus = str(VmStringKey.SETTINGS_BG_SYNC_EPG_RUNNING),
                cancelStatus = interruptedStatus,
                errorStatus = interruptedStatus,
                errorToast = null,
                onCancel = { deferred.cancel(it) },
                onFailure = { deferred.completeExceptionally(it) },
            ) { _, finishSync ->
                val errors = refreshEpgOnly()
                val status = errors.firstOrNull() ?: str(VmStringKey.SETTINGS_BG_SYNC_EPG_DONE)
                runPostSyncHooks(refreshSports = true, forceSports = false)
                if (activeSyncScope == ActiveSyncScope.EpgOnly) activeSyncScope = null
                finishSync(status)
                if (errors.isEmpty()) {
                    deferred.complete(status)
                } else {
                    deferred.completeExceptionally(IllegalStateException(status))
                }
                false
            }
        }
        return deferred.await()
    }

    fun syncEpgOnlyNow() {
        cancelPendingLaunchSync()
        if (syncJob?.isActive == true) {
            enqueueEpgOnlyAll()
            return
        }
        launchManagedSync(
            scopeTag = ActiveSyncScope.EpgOnly,
            initialStatus = str(VmStringKey.SETTINGS_BG_SYNC_EPG_RUNNING),
            refreshSportsOnSuccess = true,
            forceSportsOnSuccess = false,
        ) { _, finishSync ->
            val allErrors = refreshEpgOnly()
            val doneStatus = if (allErrors.isEmpty()) {
                str(VmStringKey.SETTINGS_BG_SYNC_EPG_DONE)
            } else {
                allErrors.first()
            }
            if (activeSyncScope == ActiveSyncScope.EpgOnly) activeSyncScope = null
            finishSync(doneStatus)
            if (allErrors.isNotEmpty()) {
                showToast(str(VmStringKey.ERR_SYNC_WARNING, allErrors.first()))
            } else {
                showToast(str(VmStringKey.SETTINGS_BG_SYNC_EPG_DONE))
            }
            true
        }
    }

    suspend fun syncExtraEpgSourcesLocked(sources: List<ExtraEpgSourceEntity>): String? =
        refreshExtraGuides(sources).error

    private data class ExtraRefresh(val error: String?, val anySucceeded: Boolean)

    private suspend fun refreshExtraGuides(sources: List<ExtraEpgSourceEntity>): ExtraRefresh {
        val results = mutableListOf<ExtraEpgResult>()
        val inputs = sources.mapNotNull { row ->
            val stored = try {
                secretStore.getExtraEpgUrl(row.id)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            val url = stored.orEmpty().ifBlank { row.epgUrl }.trim()
            if (url.isEmpty()) {
                val error = if (stored == null) VmStringKey.ERR_EXTRA_EPG_SYNC_FAILED else VmStringKey.ERR_EPG_URL_INVALID
                results += ExtraEpgResult(row.id, row.etag, row.programCount, str(error))
                null
            } else ExtraEpgInput(id = row.id, name = row.name, epgUrl = url, etag = row.etag)
        }
        if (inputs.isNotEmpty()) {
            results += syncRepository.syncExtraEpgSources(
                sources = inputs,
                globalDefaultUserAgent = ui.value.defaultUserAgent,
            )
        }
        val byId = sources.associateBy { it.id }
        val nowSec = nowMs() / 1000L
        var firstError: String? = null
        var anySucceeded = false
        configMutex.withLock {
            for (res in results) {
                val prev = byId[res.id] ?: continue
                if (db.extraEpgSourceDao().getById(res.id) == null) continue
                val succeeded = res.error.isNullOrBlank()
                if (succeeded) anySucceeded = true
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
                syncRepository.recordExtraEpgOutcome(
                    extraEpgId = res.id,
                    sourceName = prev.name,
                    attemptEpochSec = nowSec,
                    errorMessage = res.error,
                )
            }
        }
        return ExtraRefresh(firstError, anySucceeded)
    }

    internal fun beginSync(status: String) {
        kotlinx.atomicfu.locks.synchronized(syncCountLock) {
            activeSyncCount += 1
        }
        _syncStatusText.value = status
        ui.update { it.copy(isSyncing = true) }
        host.onGuideHealthUpdated()
    }

    internal fun endSync(customStatus: String? = null) {
        val stillSyncing = kotlinx.atomicfu.locks.synchronized(syncCountLock) {
            activeSyncCount = (activeSyncCount - 1).coerceAtLeast(0)
            activeSyncCount > 0
        }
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
        cancelPendingLaunchSync()
        if (syncJob?.isActive == true) return
        launchManagedSync(
            scopeTag = ActiveSyncScope.All,
            initialStatus = str(VmStringKey.ERR_SYNCING_PLAYLISTS_EPG),
            refreshSportsOnSuccess = true,
            forceSportsOnSuccess = true,
        ) { _, finishSync ->
            val summary = syncRepository.syncAllEnabledSources(
                globalDefaultUserAgent = ui.value.defaultUserAgent,
                marketPrefs = host.buildUserMarketPrefs(),
                onPlaylistFinished = ::markPlaylistDone,
                onGuideFinished = ::markGuideDone,
                onSourceProgress = ::recordSourceProgress,
            )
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
            if (activeSyncScope == ActiveSyncScope.All) activeSyncScope = null
            finishSync(doneStatus)
            if (allErrors.isNotEmpty()) {
                showToast(str(VmStringKey.ERR_SYNC_WARNING, allErrors.first()))
            } else if (summary.syncedSources > 0) {
                showToast(quantity(VmPluralKey.COMMON_SYNCED_LIVE_CHANNELS, summary.totalVisibleChannels))
            }
            true
        }
    }

    /** P45 / M89: Syncs only the due playlist / extra-EPG source IDs instead of all enabled sources. */
    internal fun syncDueSources(plan: LaunchSyncPlan, cancelLaunchGrace: Boolean = true) {
        if (cancelLaunchGrace) cancelPendingLaunchSync()
        if (plan.action == LaunchSyncAction.NONE) return
        if (syncJob?.isActive == true) return
        val playlistFilter = plan.duePlaylistIds
        val extraFilter = plan.dueExtraEpgIds
        val scopeTag = ActiveSyncScope.Due(plan)
        val statusStr = if (plan.action == LaunchSyncAction.FULL_SYNC) {
            str(VmStringKey.ERR_SYNCING_PLAYLISTS_EPG)
        } else {
            str(VmStringKey.SETTINGS_BG_SYNC_EPG_RUNNING)
        }
        launchManagedSync(
            scopeTag = scopeTag,
            initialStatus = statusStr,
            refreshSportsOnSuccess = true,
            forceSportsOnSuccess = plan.action == LaunchSyncAction.FULL_SYNC,
        ) { _, finishSync ->
            val summary = if (playlistFilter == null || playlistFilter.isNotEmpty()) {
                when (plan.action) {
                    LaunchSyncAction.FULL_SYNC -> syncRepository.syncAllEnabledSources(
                        globalDefaultUserAgent = ui.value.defaultUserAgent,
                        marketPrefs = host.buildUserMarketPrefs(),
                        onlySourceIds = playlistFilter,
                        onPlaylistFinished = ::markPlaylistDone,
                        onGuideFinished = ::markGuideDone,
                        onSourceProgress = ::recordSourceProgress,
                    )
                    LaunchSyncAction.EPG_ONLY -> syncRepository.syncEpgOnlyEnabledSources(
                        globalDefaultUserAgent = ui.value.defaultUserAgent,
                        onlySourceIds = playlistFilter,
                        onGuideFinished = ::markGuideDone,
                        onSourceProgress = ::recordSourceProgress,
                    )
                    LaunchSyncAction.NONE -> com.dialbird.app.data.ingest.SyncSummary(0, 0, 0, 0, emptyList())
                }
            } else {
                com.dialbird.app.data.ingest.SyncSummary(0, 0, 0, 0, emptyList())
            }
            val guideErrors = if (plan.guideOnlyPlaylistIds.isNotEmpty()) {
                syncRepository.syncEpgOnlyEnabledSources(
                    globalDefaultUserAgent = ui.value.defaultUserAgent,
                    onlySourceIds = plan.guideOnlyPlaylistIds,
                    onGuideFinished = ::markGuideDone,
                    onSourceProgress = ::recordSourceProgress,
                ).errorMessages
            } else emptyList()
            val enabledExtra = withContext(ioDispatcher) {
                val allExtra = db.extraEpgSourceDao().getEnabled()
                if (extraFilter == null) allExtra else allExtra.filter { it.id in extraFilter }
            }
            val extraError = if (enabledExtra.isNotEmpty()) {
                withContext(ioDispatcher) { syncExtraEpgSourcesLocked(enabledExtra) }
            } else {
                null
            }
            host.rebuildEpgAndSportsIndex()
            val allErrors = summary.errorMessages + guideErrors + listOfNotNull(extraError)
            val doneStatus = if (allErrors.isEmpty()) {
                if (plan.action == LaunchSyncAction.FULL_SYNC) {
                    quantity(VmPluralKey.COMMON_SYNCED_CHANNELS, summary.totalVisibleChannels)
                } else {
                    str(VmStringKey.SETTINGS_BG_SYNC_EPG_DONE)
                }
            } else {
                allErrors.first()
            }
            host.recordSyncEvent(completed = allErrors.isEmpty())
            if (activeSyncScope == scopeTag) activeSyncScope = null
            finishSync(doneStatus)
            if (allErrors.isNotEmpty()) {
                showToast(str(VmStringKey.ERR_SYNC_WARNING, allErrors.first()))
            } else if (plan.action == LaunchSyncAction.FULL_SYNC && summary.syncedSources > 0) {
                showToast(quantity(VmPluralKey.COMMON_SYNCED_LIVE_CHANNELS, summary.totalVisibleChannels))
            }
            true
        }
    }

    fun syncSingleSource(sourceId: String) {
        // Only a deliberate retry of a displayed hold can approve the same candidate.
        // A queued run must not inherit approval or accept a different lineup.
        val displayed = ui.value.sources.firstOrNull { it.id == sourceId }?.lastSyncError
        requestSingleSource(sourceId, displayed?.takeIf { it.isNotBlank() && !ui.value.isMutationRestricted })
    }

    private fun requestSingleSource(sourceId: String, displayedHold: String?) {
        cancelPendingLaunchSync()
        // A5: Queue new or single-source requests while another refresh runs instead of silently dropping them.
        if (syncJob?.isActive == true) {
            enqueueSource(sourceId)
            return
        }
        val scopeTag = ActiveSyncScope.Sources(setOf(sourceId))
        resetActiveRunTracking()
        recordSourceProgress(sourceId, "playlist")
        val retryProfile = ui.value.activeProfile.id
        launchManagedSync(
            scopeTag = scopeTag,
            initialStatus = str(VmStringKey.ERR_SYNCING_SOURCE),
            resetTracking = false,
            refreshSportsOnSuccess = true,
            forceSportsOnSuccess = false,
        ) { _, finishSync ->
            val reviewedLineup = displayedHold?.let { error ->
                withContext(ioDispatcher) { syncRepository.pendingLineupReview(sourceId, error) }
            }?.takeIf { ui.value.activeProfile.id == retryProfile && !ui.value.isMutationRestricted }
            val summary = syncRepository.syncAllEnabledSources(
                globalDefaultUserAgent = ui.value.defaultUserAgent,
                marketPrefs = host.buildUserMarketPrefs(),
                onlySourceIds = setOf(sourceId),
                reviewedLineup = reviewedLineup,
                onPlaylistFinished = ::markPlaylistDone,
                onGuideFinished = ::markGuideDone,
                onSourceProgress = ::recordSourceProgress,
            )
            val err = if (summary.syncedSources == 0 && summary.failedSources == 0 && summary.errorMessages.isEmpty()) {
                syncRepository.syncSingleSource(sourceId, ui.value.defaultUserAgent, host.buildUserMarketPrefs(), reviewedLineup).also { singleErr ->
                    if (singleErr == null) {
                        markPlaylistDone(sourceId)
                        markGuideDone(sourceId)
                    }
                }
            } else {
                summary.errorMessages.firstOrNull()
            }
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
            if (activeSyncScope == scopeTag) activeSyncScope = null
            finishSync(displayErr)
            if (displayErr != null) {
                showToast(str(VmStringKey.ERR_SYNC_ERROR, displayErr))
            } else {
                showToast(str(VmStringKey.ERR_SOURCE_SYNCED))
            }
            true
        }
    }

    private data class PersistOutcome(
        val interrupted: InterruptedSync? = null,
        val existingSource: Boolean = false,
        val metadataOnly: Boolean = false,
        val priorityChanged: Boolean = false,
        val epgOffsetChanged: Boolean = false,
        val needsDownload: Boolean = true,
    )

    private data class SourcePersistDiff(
        val sameType: Boolean,
        val sameXtream: Boolean,
        val samePlaylist: Boolean,
        val sameAuthHeaders: Boolean,
        val sameFilterSettings: Boolean,
        val sameFunctionalSecrets: Boolean,
        val knownLimit: Int?,
        val effectiveMaxConnections: Int,
        val sameMaxConnections: Boolean,
        val configuredConnectionsChanged: Boolean,
        val dvrApiSecretsChanged: Boolean,
        val isMetadataOnly: Boolean,
        val keepCaches: Boolean,
    )

    // DA-R2: Dispatcharr DVR API creds do not change M3U/EPG playlist ingest; exclude them so editing
    // DVR credentials takes the metadata-only fast path without cancelling active sync or re-fetching M3U.
    internal fun normalizedSecretsForMetadataCheck(
        secrets: SourceSecrets,
        keepDiscovered: Boolean,
    ): SourceSecrets = secrets.copy(
        configuredMaxConnections = null,
        streamStorageKey = "",
        epgCacheScope = "",
        discoveredEpgUrls = if (keepDiscovered) emptyList() else secrets.discoveredEpgUrls,
        dispatcharrApiUsername = "",
        dispatcharrApiPassword = "",
        dispatcharrApiToken = "",
    )

    private fun computeSourcePersistDiff(
        existing: PlaylistSourceEntity?,
        source: PlaylistSourceEntity,
        srcTypeEnum: SourceType,
        previous: SourceSecrets,
        cleanIncomingSecrets: SourceSecrets,
        newFilter: String?,
        requested: Int,
        dispatcharrOverride: Int?,
    ): SourcePersistDiff {
        val isDispatcharr = srcTypeEnum == SourceType.DISPATCHARR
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
            SourceType.JELLYFIN_LIVE -> true
            // Same server, profile and XC account: keep the fingerprint, guide validators and tuner count.
            SourceType.DISPATCHARR -> previous.dispatcharrUrl == cleanIncomingSecrets.dispatcharrUrl &&
                previous.dispatcharrProfile == cleanIncomingSecrets.dispatcharrProfile &&
                previous.xtreamUsername == cleanIncomingSecrets.xtreamUsername &&
                previous.xtreamPassword == cleanIncomingSecrets.xtreamPassword
        }
        val sameAuthHeaders = previous.exportHeaderName == cleanIncomingSecrets.exportHeaderName &&
            previous.exportHeaderValue == cleanIncomingSecrets.exportHeaderValue
        val sameFilterSettings = existing != null &&
            (newFilter == null || newFilter == sourceFilterExpression(source.id)) &&
            ClassificationMode.fromString(existing.classificationMode) == ClassificationMode.fromString(source.classificationMode) &&
            existing.includeUnmatchedGroups == source.includeUnmatchedGroups &&
            existing.includeSportsReplayVod == source.includeSportsReplayVod &&
            SourceGroupFilter.parseAllowedKeys(existing.includedGroupsJson) == SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson)
        val keepDiscovered = cleanIncomingSecrets.discoveredEpgUrls.isEmpty() ||
            cleanIncomingSecrets.discoveredEpgUrls == previous.discoveredEpgUrls
        val sameFunctionalSecrets =
            normalizedSecretsForMetadataCheck(previous, keepDiscovered = true) ==
                normalizedSecretsForMetadataCheck(cleanIncomingSecrets, keepDiscovered = keepDiscovered)
        val knownLimit = existing?.providerConnectionLimit?.takeIf { sameXtream }
        val effectiveMaxConnections = when {
            isDispatcharr -> DispatcharrConnectionBudget.effective(dispatcharrOverride)
            source.sourceType == SourceType.XTREAM.name -> minOf(requested, knownLimit ?: 1)
            else -> requested
        }
        val sameMaxConnections = existing?.maxConnections == effectiveMaxConnections
        val targetConfiguredMax = if (isDispatcharr) dispatcharrOverride else requested
        val configuredConnectionsChanged = previous.configuredMaxConnections != targetConfiguredMax
        val dvrApiSecretsChanged = previous.dispatcharrApiUsername != cleanIncomingSecrets.dispatcharrApiUsername ||
            previous.dispatcharrApiPassword != cleanIncomingSecrets.dispatcharrApiPassword ||
            previous.dispatcharrApiToken != cleanIncomingSecrets.dispatcharrApiToken
        val isMetadataOnly = existing != null &&
            sameType &&
            existing.enabled == source.enabled &&
            existing.userAgent == source.userAgent &&
            sameFilterSettings &&
            sameFunctionalSecrets
        // Stored stream addresses can hold placeholders for the credentials in the guide address too.
        val keepCaches = samePlaylist && sameFilterSettings && sameAuthHeaders && previous.epgUrl == cleanIncomingSecrets.epgUrl
        return SourcePersistDiff(
            sameType = sameType,
            sameXtream = sameXtream,
            samePlaylist = samePlaylist,
            sameAuthHeaders = sameAuthHeaders,
            sameFilterSettings = sameFilterSettings,
            sameFunctionalSecrets = sameFunctionalSecrets,
            knownLimit = knownLimit,
            effectiveMaxConnections = effectiveMaxConnections,
            sameMaxConnections = sameMaxConnections,
            configuredConnectionsChanged = configuredConnectionsChanged,
            dvrApiSecretsChanged = dvrApiSecretsChanged,
            isMetadataOnly = isMetadataOnly,
            keepCaches = keepCaches,
        )
    }

    private fun evictDispatcharrLogins(vararg secretSnapshots: SourceSecrets?) {
        for (snapshot in secretSnapshots) {
            if (snapshot == null) continue
            val normalizedBase = DispatcharrConfig.fromSecrets(snapshot)?.baseUrl
            if (!normalizedBase.isNullOrBlank()) {
                host.evictDispatcharrLogins(normalizedBase)
            }
            val rawUrl = snapshot.dispatcharrUrl.trim()
            if (rawUrl.isNotEmpty() && !rawUrl.equals(normalizedBase, ignoreCase = true)) {
                host.evictDispatcharrLogins(rawUrl)
            }
        }
    }

    private suspend fun persistMetadataOnlyLocked(
        existing: PlaylistSourceEntity,
        source: PlaylistSourceEntity,
        isDispatcharr: Boolean,
        previous: SourceSecrets,
        cleanIncomingSecrets: SourceSecrets,
        requested: Int,
        dispatcharrOverride: Int?,
        sanitizedManualExpiry: Long?,
        diff: SourcePersistDiff,
        interrupted: InterruptedSync?,
    ): PersistOutcome {
        val priorityChanged = existing.priority != source.priority
        val epgOffsetChanged = existing.epgOffsetMinutes != source.epgOffsetMinutes
        val secretsChanged = diff.configuredConnectionsChanged || diff.dvrApiSecretsChanged
        withContext(kotlinx.coroutines.NonCancellable) {
            check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
            if (secretsChanged) {
                secretStore.setSecrets(
                    source.id,
                    previous.copy(
                        configuredMaxConnections = if (isDispatcharr) dispatcharrOverride else requested,
                        dispatcharrApiUsername = cleanIncomingSecrets.dispatcharrApiUsername,
                        dispatcharrApiPassword = cleanIncomingSecrets.dispatcharrApiPassword,
                        dispatcharrApiToken = cleanIncomingSecrets.dispatcharrApiToken,
                    ),
                )
            }
            try {
                db.playlistSourceDao().updateSourceMetadata(
                    id = source.id,
                    name = source.name,
                    priority = source.priority,
                    epgOffsetMinutes = source.epgOffsetMinutes,
                    manualExpiryEpochSec = sanitizedManualExpiry,
                    maxConnections = diff.effectiveMaxConnections,
                )
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if (secretsChanged) {
                    runCatching { secretStore.setSecrets(source.id, previous) }
                        .onFailure { failure.addSuppressed(it) }
                    refreshActiveConfiguredSecrets()
                }
                throw failure
            }
            if (secretsChanged) {
                refreshActiveConfiguredSecrets()
                if (diff.dvrApiSecretsChanged) {
                    evictDispatcharrLogins(previous, cleanIncomingSecrets)
                    host.onSourceSecretsChanged(source.id)
                }
            }
        }
        return PersistOutcome(
            interrupted = interrupted,
            existingSource = true,
            metadataOnly = true,
            priorityChanged = priorityChanged,
            epgOffsetChanged = epgOffsetChanged,
            needsDownload = false,
        )
    }

    private suspend fun applyMetadataOnlyEffects(outcome: PersistOutcome) {
        if (outcome.priorityChanged) {
            if (!isSyncRunning) {
                withContext(ioDispatcher) { syncRepository.deduplicateAndPublish() }
            } else {
                scope.launch(ioDispatcher) {
                    runSuspendCatching { syncRepository.deduplicateAndPublish() }
                    host.reloadCatalogFromDb()
                }
            }
        }
        host.reloadCatalogFromDb()
        if (outcome.priorityChanged || outcome.epgOffsetChanged) {
            withContext(mainImmediate) {
                ui.update { cur -> cur.copy(guideMappingRevision = cur.guideMappingRevision + 1) }
            }
        }
        if (outcome.epgOffsetChanged) {
            host.rebuildEpgAndSportsIndex()
        }
    }

    suspend fun persistSource(rawSource: PlaylistSourceEntity, secrets: SourceSecrets) {
        val outcome = persistSourceInternal(rawSource, secrets, resumeInterruptedIfCallerHandlesSync = true)
        if (outcome.metadataOnly) {
            applyMetadataOnlyEffects(outcome)
        }
    }

    private suspend fun persistSourceInternal(
        rawSource: PlaylistSourceEntity,
        secrets: SourceSecrets,
        resumeInterruptedIfCallerHandlesSync: Boolean,
        filterExpression: String? = null,
    ): PersistOutcome {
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
        // null keeps the saved filter. Dispatcharr lineups are never filtered.
        val newFilter = if (SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR) "" else filterExpression?.trim()
        require(newFilter == null || SourceFilterDsl.isValid(newFilter)) { str(VmStringKey.ERR_SOURCE_SAVE_FAILED) }
        check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }

        val srcTypeEnum = SourceType.fromString(source.sourceType)
        val cleanIncomingSecrets = StreamUrlResolver.sanitizeSecretsForSourceType(srcTypeEnum, secrets)
        val isDispatcharr = srcTypeEnum == SourceType.DISPATCHARR
        val requested = (cleanIncomingSecrets.configuredMaxConnections ?: source.maxConnections).coerceIn(1, ProviderQuota.DEVICE_LIMIT)
        val dispatcharrOverride = cleanIncomingSecrets.configuredMaxConnections?.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
        val sanitizedManualExpiry = com.dialbird.app.data.config.SourceExpiryPolicy.sanitizeEpochSec(source.manualExpiryEpochSec)

        // A5: Peek existing source BEFORE cancelling any active sync so adding a new provider
        // or saving metadata-only changes (name, priority, offset, expiry, connections when idle)
        // never aborts an unrelated refresh or triggers unnecessary downloads.
        val fastOutcome: PersistOutcome? = withContext(ioDispatcher) {
            configMutex.withLock {
                check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                if (ConfigBackupCodec.isReservedSourceId(source.id)) {
                    throw IllegalArgumentException(str(VmStringKey.ERR_BACKUP_INVALID_SOURCE_ID))
                }
                if (db.extraEpgSourceDao().getById(source.id) != null) {
                    throw IllegalArgumentException(str(VmStringKey.ERR_BACKUP_ID_COLLISION))
                }
                val previous = secretStore.getSecrets(source.id)
                val existing = db.playlistSourceDao().getById(source.id)
                if (existing == null) {
                    if (db.playlistSourceDao().getAll().size >= ConfigBackupCodec.MAX_PLAYLIST_SOURCES) {
                        throw IllegalStateException(str(VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES, ConfigBackupCodec.MAX_PLAYLIST_SOURCES))
                    }
                    val mergedSecrets = cleanIncomingSecrets.copy(
                        configuredMaxConnections = if (isDispatcharr) dispatcharrOverride else requested,
                        streamStorageKey = cleanIncomingSecrets.streamStorageKey.ifBlank { previous.streamStorageKey },
                        epgCacheScope = "",
                    )
                    withContext(kotlinx.coroutines.NonCancellable) {
                        check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                        secretStore.setSecrets(source.id, mergedSecrets)
                        try {
                            db.playlistSourceDao().upsert(source.copy(
                                maxConnections = when {
                                    isDispatcharr -> DispatcharrConnectionBudget.effective(dispatcharrOverride)
                                    source.sourceType == SourceType.XTREAM.name -> minOf(requested, 1)
                                    else -> requested
                                },
                                providerConnectionLimit = null,
                                lastSyncEpochSec = 0L,
                                lastSyncReadCount = -1,
                                lineupDigest = "",
                                lastSyncChannelCount = 0,
                                lastSyncEpgCount = 0,
                                lastSyncError = "",
                                accountExpiryEpochSec = null,
                                playlistEtag = "",
                                playlistLastModified = "",
                                epgEtag = "",
                                epgLastModified = "",
                                serverTimezone = "",
                                manualExpiryEpochSec = sanitizedManualExpiry,
                            ))
                        } catch (failure: Exception) {
                            if (failure is kotlinx.coroutines.CancellationException) throw failure
                            runCatching { secretStore.setSecrets(source.id, previous) }
                                .onFailure { failure.addSuppressed(it) }
                            refreshActiveConfiguredSecrets()
                            throw failure
                        }
                        if (newFilter != null) writeSourceFilter(source.id, newFilter)
                        resetGuideBaselinesForSource(source.id)
                        refreshActiveConfiguredSecrets()
                        evictDispatcharrLogins(previous, mergedSecrets)
                        host.onSourceSecretsChanged(source.id)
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
                    return@withLock PersistOutcome(
                        interrupted = null,
                        existingSource = false,
                        metadataOnly = false,
                        needsDownload = source.enabled,
                    )
                }

                val diff = computeSourcePersistDiff(
                    existing = existing,
                    source = source,
                    srcTypeEnum = srcTypeEnum,
                    previous = previous,
                    cleanIncomingSecrets = cleanIncomingSecrets,
                    newFilter = newFilter,
                    requested = requested,
                    dispatcharrOverride = dispatcharrOverride,
                )
                // If maxConnections changed while a sync is running, updateSyncMeta could overwrite it;
                // fall through to the cancelling path so the write runs under globalSyncMutex (still without downloading).
                if (diff.isMetadataOnly && (diff.sameMaxConnections || !isSyncRunning)) {
                    return@withLock persistMetadataOnlyLocked(
                        existing = existing,
                        source = source,
                        isDispatcharr = isDispatcharr,
                        previous = previous,
                        cleanIncomingSecrets = cleanIncomingSecrets,
                        requested = requested,
                        dispatcharrOverride = dispatcharrOverride,
                        sanitizedManualExpiry = sanitizedManualExpiry,
                        diff = diff,
                        interrupted = null,
                    )
                }
                null
            }
        }
        if (fastOutcome != null) {
            return fastOutcome
        }

        val interrupted = withContext(mainImmediate) { cancelActiveSyncAndCaptureScope() }
        var outcome = PersistOutcome(interrupted = interrupted, existingSource = true)
        try {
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
                    val diff = computeSourcePersistDiff(
                        existing = existing,
                        source = source,
                        srcTypeEnum = srcTypeEnum,
                        previous = previous,
                        cleanIncomingSecrets = cleanIncomingSecrets,
                        newFilter = newFilter,
                        requested = requested,
                        dispatcharrOverride = dispatcharrOverride,
                    )
                    if (diff.isMetadataOnly && existing != null) {
                        outcome = persistMetadataOnlyLocked(
                            existing = existing,
                            source = source,
                            isDispatcharr = isDispatcharr,
                            previous = previous,
                            cleanIncomingSecrets = cleanIncomingSecrets,
                            requested = requested,
                            dispatcharrOverride = dispatcharrOverride,
                            sanitizedManualExpiry = sanitizedManualExpiry,
                            diff = diff,
                            interrupted = interrupted,
                        )
                    } else {
                        val sameXtream = diff.sameXtream
                        val samePlaylist = diff.samePlaylist
                        val sameFilterSettings = diff.sameFilterSettings
                        val keepCaches = diff.keepCaches
                        val knownLimit = diff.knownLimit
                        val effectiveMaxConnections = diff.effectiveMaxConnections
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
                            epgCacheScope = if (keepCaches) cleanIncomingSecrets.epgCacheScope.ifBlank { previous.epgCacheScope } else "",
                            discoveredEpgUrls = if (samePlaylist && cleanIncomingSecrets.discoveredEpgUrls.isEmpty()) previous.discoveredEpgUrls else cleanIncomingSecrets.discoveredEpgUrls,
                        )
                        withContext(kotlinx.coroutines.NonCancellable) {
                            check(!ui.value.isMutationRestricted) { str(VmStringKey.PARENTAL_ACCESS_REQUIRED) }
                            secretStore.setSecrets(source.id, mergedSecrets)
                            try {
                                db.playlistSourceDao().upsert(source.copy(
                                    maxConnections = effectiveMaxConnections,
                                    providerConnectionLimit = knownLimit.takeIf { srcTypeEnum == SourceType.XTREAM },
                                    lastSyncEpochSec = if (samePlaylist) existing?.lastSyncEpochSec ?: 0L else 0L,
                                    lastSyncReadCount = if (samePlaylist && sameFilterSettings) existing?.lastSyncReadCount ?: -1 else -1,
                                    lineupDigest = "",
                                    lastSyncChannelCount = if (samePlaylist) existing?.lastSyncChannelCount ?: 0 else 0,
                                    lastSyncEpgCount = if (samePlaylist) existing?.lastSyncEpgCount ?: 0 else 0,
                                    lastSyncError = if (samePlaylist) existing?.lastSyncError.orEmpty() else "",
                                    accountExpiryEpochSec = if (sameXtream) existing?.accountExpiryEpochSec else null,
                                    playlistEtag = if (keepCaches) existing?.playlistEtag.orEmpty() else "",
                                    playlistLastModified = if (keepCaches) existing?.playlistLastModified.orEmpty() else "",
                                    epgEtag = if (keepCaches) existing?.epgEtag.orEmpty() else "",
                                    epgLastModified = if (keepCaches) existing?.epgLastModified.orEmpty() else "",
                                    serverTimezone = if (sameXtream) existing?.serverTimezone.orEmpty() else "",
                                    manualExpiryEpochSec = sanitizedManualExpiry,
                                ))
                            } catch (failure: Exception) {
                                if (failure is kotlinx.coroutines.CancellationException) throw failure
                                runCatching { secretStore.setSecrets(source.id, previous) }
                                    .onFailure { failure.addSuppressed(it) }
                                refreshActiveConfiguredSecrets()
                                throw failure
                            }
                            if (newFilter != null) writeSourceFilter(source.id, newFilter)
                            if (!keepCaches) resetGuideBaselinesForSource(source.id)
                            refreshActiveConfiguredSecrets()
                            evictDispatcharrLogins(previous, mergedSecrets)
                            host.onSourceSecretsChanged(source.id)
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
                        outcome = PersistOutcome(
                            interrupted = interrupted,
                            existingSource = existing != null,
                            metadataOnly = false,
                            needsDownload = source.enabled,
                        )
                    }
                    }
                }
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            withContext(mainImmediate) { resumeInterruptedSyncScope(interrupted) }
            throw failure
        }
        if (resumeInterruptedIfCallerHandlesSync && interrupted != null) {
            withContext(mainImmediate) {
                resumeInterruptedSyncScope(
                    interrupted = interrupted,
                    excludeSourceId = if (!source.enabled) source.id else null,
                )
            }
        }
        return outcome
    }

    fun saveSourceAndSync(source: PlaylistSourceEntity, secrets: SourceSecrets, onSaved: (Boolean) -> Unit = {}) =
        saveSourceWithFilterAndSync(source, secrets, filterExpression = null, onSaved = onSaved)

    /** Saves the source and its include/exclude filter together, so the first sync already applies the filter. */
    fun saveSourceWithFilterAndSync(
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        filterExpression: String?,
        onSaved: (Boolean) -> Unit,
    ) {
        scope.launch {
            try {
                val outcome = persistSourceInternal(
                    source,
                    secrets,
                    resumeInterruptedIfCallerHandlesSync = false,
                    filterExpression = filterExpression,
                )
                if (outcome.metadataOnly) {
                    applyMetadataOnlyEffects(outcome)
                    onSaved(true)
                    if (outcome.interrupted != null) {
                        resumeInterruptedSyncScope(interrupted = outcome.interrupted)
                    }
                } else if (!outcome.existingSource) {
                    onSaved(true)
                    if (source.enabled) requestSingleSource(source.id, displayedHold = null)
                } else {
                    onSaved(true)
                    resumeInterruptedSyncScope(
                        interrupted = outcome.interrupted,
                        includeSourceId = if (source.enabled) source.id else null,
                        excludeSourceId = if (!source.enabled) source.id else null,
                    )
                }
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
            val interrupted = cancelActiveSyncAndCaptureScope()
            var blockedByParental = false
            try {
                configMutex.withLock {
                    if (ui.value.isMutationRestricted) {
                        blockedByParental = true
                        return@withLock
                    }
                    val remindersToCancel = withContext(ioDispatcher) {
                        val srcChannelIds = db.channelDao().getChannelIdsForSource(sourceId).toSet()
                        if (srcChannelIds.isEmpty()) emptyList()
                        else db.reminderDao().getPending().filter { it.channelId in srcChannelIds }.map { it.reminderId }
                    }
                    val prevSecrets = withContext(ioDispatcher) {
                        runCatching { secretStore.getSecrets(sourceId) }.getOrNull()
                    }
                    val cancelledBookings = syncRepository.deleteSource(sourceId, host::onSourceProgressRemoved)
                    withContext(ioDispatcher) {
                        cancelledBookings.forEach { id -> runCatching { platform.cancelRecordingAlarm(id) } }
                    }
                    remindersToCancel.forEach(platform::cancelReminderAlarm)
                    withContext(ioDispatcher) { refreshActiveConfiguredSecrets() }
                    evictDispatcharrLogins(prevSecrets)
                    host.onSourceSecretsChanged(sourceId)
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                resumeInterruptedSyncScope(interrupted)
                showToast(str(VmStringKey.ERR_SOURCE_REMOVE_FAILED))
                return@launch
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            removeQueuedSource(sourceId)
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
                CatchupTemplateEngine.removeXtreamTimeshiftFormat(sourceId) { encoded ->
                    if (encoded == null) {
                        prefs.remove(CatchupTemplateEngine.PREF_XTREAM_TIMESHIFT_FORMATS_JSON)
                    } else {
                        prefs.putString(CatchupTemplateEngine.PREF_XTREAM_TIMESHIFT_FORMATS_JSON, encoded)
                    }
                }
                writeSourceFilter(sourceId, "")
                HeadUnsupportedCache.shared.invalidateSource(sourceId)
            }
            platform.clearVodReplayCache()
            clearStartupCacheSilently()
            host.reloadCatalogFromDb()
            host.refreshSportsData(force = false)
            showToast(str(VmStringKey.ERR_SOURCE_REMOVED))
            if (interrupted != null) {
                resumeInterruptedSyncScope(interrupted, excludeSourceId = sourceId)
            } else {
                drainQueuedSourcesIfIdle()
            }
        }
    }

    fun toggleSourceEnabled(source: PlaylistSourceEntity, enabled: Boolean) {
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        scope.launch {
            val interrupted = cancelActiveSyncAndCaptureScope()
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
                resumeInterruptedSyncScope(interrupted)
                showToast(str(VmStringKey.ERR_SOURCE_CHANGE_FAILED))
                return@launch
            }
            if (blockedByParental) {
                showToast(str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
                return@launch
            }
            if (!enabled && SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR) {
                val prevSecrets = withContext(ioDispatcher) {
                    runCatching { secretStore.getSecrets(source.id) }.getOrNull()
                }
                evictDispatcharrLogins(prevSecrets)
            }
            host.onSourceSecretsChanged(source.id)
            if (!enabled) {
                removeQueuedSource(source.id)
                if (ui.value.singlePlayer.isSinglePlayerOpen && ui.value.singlePlayer.activeSourceId == source.id) {
                    playback.closeSinglePlayer()
                }
                playback.stopGuidePreviewIfMatches { ch -> ch == null || ch.sourceId == source.id }
                playback.stopCastPlaybackIfMatches { targetMatchesSource(it, source.id) }
                clearStartupCacheSilently()
            }
            ui.update { cur -> cur.copy(guideMappingRevision = cur.guideMappingRevision + 1) }
            host.reloadCatalogFromDb()
            host.refreshSportsData(force = false)
            if (interrupted != null) {
                resumeInterruptedSyncScope(
                    interrupted = interrupted,
                    excludeSourceId = if (!enabled) source.id else null,
                )
            } else {
                drainQueuedSourcesIfIdle()
            }
        }
    }

    fun setJellyfinLiveTvEnabled(enabled: Boolean, serverName: String = "") {
        val existing = ui.value.sources.firstOrNull { it.id == SourceType.JELLYFIN_LIVE_SOURCE_ID }
        if (!enabled) {
            if (existing?.enabled == true) toggleSourceEnabled(existing, enabled = false)
            return
        }
        if (ui.value.isMutationRestricted) {
            host.openSettings()
            return
        }
        // Tuners are few and shared with others in the home, so any other source of a channel comes first.
        val fresh = PlaylistSourceEntity(
            id = SourceType.JELLYFIN_LIVE_SOURCE_ID,
            name = "${serverName.ifBlank { "Jellyfin" }} TV",
            sourceType = SourceType.JELLYFIN_LIVE.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            priority = LOWEST_SOURCE_PRIORITY,
            maxConnections = 1,
            includeSportsReplayVod = false,
        )
        val source = when (existing?.sourceType) {
            null -> fresh
            fresh.sourceType -> existing.copy(enabled = true)
            else -> fresh.copy(name = existing.name)
        }
        scope.launch {
            val secrets = withContext(ioDispatcher) {
                runCatching { secretStore.getSecrets(source.id) }.getOrDefault(SourceSecrets())
            }
            saveSourceAndSync(source, secrets)
        }
    }

    fun refreshJellyfinLiveTv() {
        if (ui.value.jellyfinLiveTvEnabled) requestSingleSource(SourceType.JELLYFIN_LIVE_SOURCE_ID, displayedHold = null)
    }

    internal fun targetMatchesSource(target: ActivePlaybackTarget?, sourceId: String): Boolean = when (target) {
        is ActivePlaybackTarget.LiveChannel -> target.channel.sourceId == sourceId
        is ActivePlaybackTarget.CatchupProgram -> target.channel.sourceId == sourceId
        is ActivePlaybackTarget.ReplayVod -> target.replay.sourceId == sourceId
        is ActivePlaybackTarget.IptvVodItem -> target.item.sourceId == sourceId
        is ActivePlaybackTarget.JellyfinItemTarget,
        is ActivePlaybackTarget.PlexItemTarget,
        is ActivePlaybackTarget.LocalMediaItem,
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
        cancelRecentsCacheSave()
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
        cancelRecentsCacheSave()
        scope.launch(ioDispatcher) {
            startupCacheMutex.withLock {
                platform.clearStartupCache()
                withContext(mainImmediate) {
                    ui.update { it.copy(startupCacheStats = StartupCacheStats()) }
                }
            }
        }
    }

    fun scheduleStartupCatalogCacheSave() = saveStartupCatalogCacheAfter(1_500L)

    /**
     * Each channel change updates only the short recents list, but a save rewrites the whole snapshot. Batch those
     * saves without restarting the timer, so continuous surfing still saves once per interval.
     */
    fun scheduleStartupCatalogCacheSaveForRecents() {
        if (recentsCacheSaveJob?.isActive == true) return
        recentsCacheSaveJob = scope.launch(ioDispatcher) {
            delay(RECENTS_CACHE_SAVE_DELAY_MS)
            saveStartupCatalogCacheAfter(0L)
        }
    }

    /** onBackgroundStop: the process may not live long enough for the batched recents save. */
    fun flushRecentsCacheSave() {
        if (recentsCacheSaveJob?.isActive == true) saveStartupCatalogCacheAfter(0L)
    }

    private fun cancelRecentsCacheSave() {
        recentsCacheSaveJob?.cancel()
        recentsCacheSaveJob = null
    }

    private fun saveStartupCatalogCacheAfter(delayMs: Long) {
        if (!ui.value.enabledModules.iptvLive) {
            clearStartupCacheSilently()
            return
        }
        val myGen = startupCacheGen.incrementAndGet()
        startupCacheSaveJob?.cancel()
        // This save writes the latest recents too.
        cancelRecentsCacheSave()
        startupCacheSaveJob = scope.launch(ioDispatcher) {
            delay(delayMs)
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
    private fun isDispatcharrWatcherBusy(): Boolean {
        val cur = ui.value
        return platform.isPlaybackActiveOrRecent() ||
            platform.hasRunningRecordings() ||
            cur.cast.isConnectingOrConnected ||
            cur.effectiveParentRules.restricted ||
            cur.isProfileSelectionRequired
    }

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
                    isBusy = ::isDispatcharrWatcherBusy,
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
            runPostSyncHooks(refreshSports = true, forceSports = false)
        }
        host.onGuideHealthUpdated()
    }

    companion object {
        internal const val LAUNCH_SYNC_GRACE_MS = 5_000L
        internal const val RECENTS_CACHE_SAVE_DELAY_MS = 60_000L

        /** Sources are used in ascending order, and a backup keeps values up to this one. */
        const val LOWEST_SOURCE_PRIORITY = 100
    }
}

enum class LaunchSyncAction { NONE, FULL_SYNC, EPG_ONLY }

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
data class LaunchSyncPlan(
    val action: LaunchSyncAction,
    /** Null means all enabled playlist sources; non-null means only these IDs are due. */
    val duePlaylistIds: Set<String>? = null,
    /** Null means all enabled extra EPG sources; non-null means only these IDs are due. */
    val dueExtraEpgIds: Set<String>? = null,
    /** In a mixed plan only new sources need a catalog. The other due guides stay guide-only. */
    val guideOnlyPlaylistIds: Set<String> = emptySet(),
)

object LaunchSyncPolicy {
    private const val MIN_FAILURE_BACKOFF_SEC = 30L * 60L

    private fun isDue(
        lastSuccessSec: Long,
        hasError: Boolean,
        health: com.dialbird.app.data.ingest.SourceGuideHealthEntry?,
        nowSec: Long,
        staleAgeSec: Long,
    ): Boolean {
        val lastAttempt = maxOf(
            lastSuccessSec,
            health?.lastAttemptEpochSec ?: 0L,
            health?.lastGuideAttemptEpochSec ?: 0L,
        )
        // The stored error text also carries warnings from successful syncs. Only the health entry tells them apart.
        val failing = if (health != null) {
            health.lastPlaylistError.isNotBlank() || health.lastGuideError.isNotBlank()
        } else {
            hasError
        }
        if (failing && lastAttempt > 0L && nowSec >= lastAttempt) {
            // A playlist success resets the shared streak right before a broken guide is counted again.
            val streak = maxOf(health?.consecutiveFailures ?: 1, health?.consecutiveGuideFailures ?: 0, 1)
            val shift = (streak - 1).coerceIn(0, 4)
            val backoffSec = minOf(staleAgeSec, MIN_FAILURE_BACKOFF_SEC shl shift)
            return (nowSec - lastAttempt) >= backoffSec
        }
        return lastSuccessSec == 0L || nowSec < lastSuccessSec || (nowSec - lastSuccessSec) >= staleAgeSec
    }

    fun planDueSources(
        enabled: List<PlaylistSourceEntity>,
        extraEnabled: List<ExtraEpgSourceEntity>,
        nowSec: Long,
        intervalHours: Int,
        scope: BackgroundSyncScope,
        healthBySourceId: Map<String, com.dialbird.app.data.ingest.SourceGuideHealthEntry> = emptyMap(),
        toleranceFraction: Double = 1.0,
    ): LaunchSyncPlan {
        val baseAgeSec = BackgroundSyncPolicy.clampIntervalHours(intervalHours) * 3600L
        val safeFraction = toleranceFraction.coerceIn(0.1, 1.0)
        val staleAgeSec = (baseAgeSec * safeFraction).toLong().coerceAtLeast(60L)
        val duePlaylists = LinkedHashSet<String>()
        val firstSyncIds = LinkedHashSet<String>()
        for (src in enabled) {
            if (isDue(src.lastSyncEpochSec, src.lastSyncError.isNotBlank(), healthBySourceId[src.id], nowSec, staleAgeSec)) {
                duePlaylists += src.id
                if (src.lastSyncEpochSec == 0L) firstSyncIds += src.id
            }
        }
        val dueExtras = LinkedHashSet<String>()
        for (extra in extraEnabled) {
            val hKey = com.dialbird.app.data.ingest.GuideHealthStore.extraEpgKey(extra.id)
            if (isDue(extra.lastSyncEpochSec, !extra.lastError.isNullOrBlank(), hKey?.let { healthBySourceId[it] }, nowSec, staleAgeSec)) {
                dueExtras += extra.id
            }
        }
        if (duePlaylists.isEmpty() && dueExtras.isEmpty()) {
            return LaunchSyncPlan(LaunchSyncAction.NONE)
        }
        val action = if (firstSyncIds.isNotEmpty() || (duePlaylists.isNotEmpty() && scope == BackgroundSyncScope.FULL_CATALOG_AND_EPG)) {
            LaunchSyncAction.FULL_SYNC
        } else {
            LaunchSyncAction.EPG_ONLY
        }
        val split = scope == BackgroundSyncScope.EPG_ONLY && firstSyncIds.isNotEmpty()
        return LaunchSyncPlan(
            action = action,
            duePlaylistIds = if (split) firstSyncIds else duePlaylists,
            guideOnlyPlaylistIds = if (split) duePlaylists - firstSyncIds else emptySet(),
            dueExtraEpgIds = dueExtras,
        )
    }

    fun decide(
        enabled: List<PlaylistSourceEntity>,
        extraEnabled: List<ExtraEpgSourceEntity>,
        nowSec: Long,
        intervalHours: Int,
        scope: BackgroundSyncScope,
    ): LaunchSyncAction = planDueSources(enabled, extraEnabled, nowSec, intervalHours, scope).action
}
