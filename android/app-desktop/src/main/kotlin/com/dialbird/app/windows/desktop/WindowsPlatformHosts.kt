package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.DialbirdStoreKeys
import com.dialbird.app.data.config.DiscoveredCloneTv
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.LanOnboardingEndpoint
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.LanTvCloneClient
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSecretStore
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.QrMatrix
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StartupCacheStats
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.ingest.FileLocalDocumentOpener
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LocalDocumentOpener
import com.dialbird.app.data.ingest.SyncMessageResolver
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.i18n.DesktopAppLocale
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.VerifiedStreamStatsStore
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.player.VodTrackPreferenceStore
import com.dialbird.app.player.api.PlaybackEngine
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.sports.EspnClient
import com.dialbird.app.sports.EspnFetchSnapshot
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.ui.JvmPlatformArtworkHost
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.settings.redactFeedbackText
import com.dialbird.app.vm.core.EspnFetcher
import com.dialbird.app.vm.core.InProcessPeriodicSyncScheduler
import com.dialbird.app.vm.core.JvmStorePlatformHost
import com.dialbird.app.vm.core.LanOnboardingCallbacks
import com.dialbird.app.vm.core.LanPlatform
import com.dialbird.app.vm.core.LazyEspnFetcher
import com.dialbird.app.vm.core.LocaleHost
import com.dialbird.app.vm.core.PlexPlatform
import com.dialbird.app.vm.core.SourceSyncPlatform
import com.dialbird.app.vm.core.StorePlatformHost
import com.dialbird.app.vm.core.VodDownloadPlatformHost
import com.dialbird.app.vm.core.buildJvmLanOnboardingEndpoint
import com.dialbird.app.vod.IptvVodRepository
import com.dialbird.app.windows.agent.DesktopDvrAgentLauncher
import com.dialbird.app.windows.agent.DesktopDvrScheduler
import com.dialbird.app.windows.agent.DesktopDvrSchedulers
import com.dialbird.app.windows.agent.DesktopRecordingRecovery
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.agent.WindowsTaskScheduler
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.SlotRenderFrame
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.ptr.LongByReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.Locale

class WindowsLocaleHost(
    private val prefs: PreferencesStore,
    private val onLanguageChanged: (String) -> Unit,
) : LocaleHost, AutoCloseable {
    private class LanguageWrite(val tag: String)
    private val pending = AtomicReference<LanguageWrite?>()
    internal val preferenceWriter = DesktopPreferenceWriter()

    override fun close() = preferenceWriter.close()

    override fun readStoredLanguageTag(): String =
        pending.get()?.tag ?: prefs.getString(PREF_APP_LANGUAGE).orEmpty()

    override fun writeStoredLanguageTag(normalizedTag: String) {
        // Publish before scheduling I/O. The very next recomposition must see this tag even
        // while the previous write is in flight or the preference file is locked.
        val next = LanguageWrite(normalizedTag)
        pending.set(next)
        preferenceWriter.queue(PREF_APP_LANGUAGE) {
            if (prefs.edit { putString(PREF_APP_LANGUAGE, next.tag) }) pending.compareAndSet(next, null)
        }
        // D-07: switch the JVM default locale before recomposition so stringResource()/getString()
        // and locale-sensitive formatting resolve in the newly selected language.
        DesktopAppLocale.apply(normalizedTag)
        onLanguageChanged(normalizedTag)
    }

    override fun normalizeLanguageTag(tag: String): String =
        DialbirdLocales.normalizeTag(tag)

    override fun activeLocaleTag(): String =
        readStoredLanguageTag().ifBlank { DesktopAppLocale.systemLocale.toLanguageTag() }

    override fun applyApplicationLocale(normalizedTag: String) {
        DesktopAppLocale.apply(normalizedTag)
        onLanguageChanged(normalizedTag)
    }

    override fun systemTimeZone(): TimeZone = TimeZone.currentSystemDefault()

    companion object {
        const val PREF_APP_LANGUAGE = "app_language_tag"
    }
}

class WindowsStorePlatformHost(
    private val paths: WindowsPlatformPaths,
    private val prefs: PreferencesStore,
    private val scheduler: DesktopDvrScheduler = DesktopDvrSchedulers.forCurrentOs(paths),
    private val defaults: JvmStorePlatformHost = JvmStorePlatformHost(),
    private val onModulesChanged: (EnabledAppModules) -> Unit = {},
    private val dbProvider: (() -> DialbirdDatabase)? = null,
    private val onShutdownJellyfinImageLoader: () -> Unit = {},
    private val outOfProcessRecordingLauncher: ((String) -> Boolean)? = null,
    private val syncMessageResolver: SyncMessageResolver? = null,
    private val extraEpgScopePrefs: PreferencesStore? = null,
    private val credentialStore: DesktopCredentialStore? = null,
    private val onClearArtworkCache: () -> Unit = {},
) : StorePlatformHost by defaults {

    init {
        // Earlier builds persisted Android's process-death SavedState into prefs.json, so every cold start replayed
        // the last search filter / bucket / section and auto-played the last channel (bypassing auto-resume).
        purgeLegacyPersistedSavedState(prefs)
    }

    /**
     * Desktop ships `default_sports_config.json` (single source: android/app/src/main/assets) as the classpath
     * resource [SPORTS_CONFIG_RESOURCE]; without this override the shared provider-less default yields an empty
     * bundle, leaving cities/markets, leagues, teams and the DMA directory blank on Windows/Linux/macOS.
     */
    override fun createSportsConfigLoader(prefs: PreferencesStore): SportsConfigLoader =
        SportsConfigLoader(
            rawConfigProvider = { readBundledSportsConfig() },
            prefs = prefs,
            seedVersion = DialbirdBuildConstants.VERSION_CODE,
            onDecodeFailure = { exc ->
                java.util.logging.Logger.getLogger("com.dialbird.app.sports").log(
                    java.util.logging.Level.WARNING,
                    "Bundled sports config $SPORTS_CONFIG_RESOURCE could not be loaded; cities, leagues and teams will be empty",
                    exc,
                )
            },
        )

    private val localDocumentGrants = DesktopLocalDocumentGrants(prefs)
    // VP1-DSK-17: enforce DesktopLocalDocumentGrants at file-open time as well as backup restore.
    private val localPlaylistOpener: LocalDocumentOpener =
        GrantedLocalDocumentOpener(localDocumentGrants, FileLocalDocumentOpener())

    override fun createSyncRepository(
        db: DialbirdDatabase,
        secretProvider: SourceSecretProvider,
        httpClient: IptvHttpClient,
    ): SyncRepository = SyncRepository(
        db = db,
        secretProvider = secretProvider,
        httpClient = httpClient,
        // Local playlists from "Open playlist file" (file: URIs) or typed absolute paths are read from disk;
        // OkHttp only accepts http/https, so without this every sync of a local M3U fails.
        localDocumentOpener = localPlaylistOpener,
        guideHealthStore = GuideHealthStore(File(paths.rootDir, GuideHealthStore.FILE_NAME)),
        // Persisted extra-EPG cache scope (ETag reuse survives restarts) and localized sync status/error messages.
        extraEpgScopePrefs = extraEpgScopePrefs,
        messageResolver = syncMessageResolver,
        userPrefs = prefs,
    )

    override fun createVodRepository(httpClient: IptvHttpClient): IptvVodRepository =
        IptvVodRepository.withLocalSourceOpener(httpClient = httpClient) { uri ->
            if (localPlaylistOpener.handles(uri)) localPlaylistOpener.openBufferedSource(uri) else null
        }

    private val sharedCredentialStore: DesktopCredentialStore by lazy {
        credentialStore ?: DesktopCredentialStore(DesktopPlatformPaths.detect(paths.rootDir))
    }
    private val reconcileMutex = Mutex()
    private val startNs = System.nanoTime()
    val bootSessionToken: Int by lazy {
        detectOsBootCount() ?: (SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1)
    }

    @Volatile
    var lastEnabledModules: EnabledAppModules = EnabledAppModules()
        private set

    override fun isTvDevice(): Boolean = false

    override fun supportsHandheldPip(): Boolean = false

    override fun appVersionName(): String = DialbirdBuildConstants.VERSION_NAME

    /**
     * Monotonic OS uptime in milliseconds matching [bootCount] so parental PIN lockouts survive
     * app restarts within the same OS boot and cannot be bypassed by jumping the wall clock (P0-01/P0-02).
     */
    override fun elapsedRealtimeMs(): Long = detectOsUptimeMs()
        ?: ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    /** Non-negative OS boot token matching [elapsedRealtimeMs] (P0-01/P0-02). */
    override fun bootCount(): Int = bootSessionToken

    /**
     * The savedState* hooks model Android's SavedStateHandle, which only survives process death, never a normal
     * relaunch. A desktop process is never killed and restored by the OS, so this state lives for the process only.
     */
    private val savedStateStrings = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val savedStateLists = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    override fun savedStateGetString(key: String): String? = savedStateStrings[key]

    override fun savedStateSetString(key: String, value: String?) {
        if (value == null) savedStateStrings.remove(key) else savedStateStrings[key] = value
    }

    override fun savedStateGetStringList(key: String): List<String>? = savedStateLists[key]

    override fun savedStateSetStringList(key: String, value: List<String>?) {
        if (value == null) savedStateLists.remove(key) else savedStateLists[key] = value.toList()
    }

    override fun formatVerifiedBadge(stats: VerifiedStreamStats): String =
        VerifiedStreamStatsFormatter.formatBadge(stats)

    /**
     * D-34: persist the resolution / fps / HDR libmpv actually decoded per channel (same bounded LRU JSON store
     * Android uses), so "1080p60 verified" badges and quality-based duplicate-feed ranking work on desktop.
     */
    private val verifiedStreamStatsStore by lazy {
        VerifiedStreamStatsStore(File(paths.rootDir, VerifiedStreamStatsStore.FILE_NAME), asyncPersist = true)
    }

    override fun readVerifiedStreamStats(): Map<String, VerifiedStreamStats> =
        verifiedStreamStatsStore.load()

    override fun recordVerifiedStreamStats(
        channelId: String,
        title: String,
        width: Int,
        height: Int,
        fps: Int,
        hdrFormat: String,
    ): Boolean = verifiedStreamStatsStore.record(channelId, title, width, height, fps, hdrFormat)

    override fun snapshotVerifiedStreamStats(): Map<String, VerifiedStreamStats> =
        verifiedStreamStatsStore.snapshot()

    /** D-14: per-title / per-series VOD audio and subtitle choices (no URLs or credentials are stored). */
    private val vodTrackPrefStore by lazy {
        VodTrackPreferenceStore(File(paths.rootDir, VodTrackPreferenceStore.FILE_NAME), asyncPersist = true)
    }

    override fun getVodTrackPref(scopeKey: String): VodTrackPreferenceEntry? =
        vodTrackPrefStore.get(scopeKey)

    override fun saveVodAudioPref(scopeKey: String, option: MediaTrackOption) {
        vodTrackPrefStore.saveAudio(scopeKey, option)
    }

    override fun saveVodSubtitlePref(scopeKey: String, option: MediaTrackOption?) {
        vodTrackPrefStore.saveSubtitle(scopeKey, option)
    }

    override fun resetVodSubtitlePref(scopeKey: String) = vodTrackPrefStore.resetSubtitle(scopeKey)

    /** D-35: startup catalog snapshot under the per-user cache dir (shared with [WindowsSourceSyncPlatform]). */
    val startupCatalogStore: DesktopStartupCatalogStore by lazy {
        DesktopStartupCatalogStore(File(paths.cacheDir, StartupCatalogCache.FILE_NAME), prefs)
    }

    override fun loadStartupCatalog(enabled: Boolean, parentalEnabled: Boolean): Pair<StartupCatalogSnapshot?, StartupCacheStats> =
        startupCatalogStore.load(enabled, parentalEnabled)

    override fun clearStartupCatalogCache() {
        startupCatalogStore.clear()
    }

    override fun clearArtworkCache() {
        onClearArtworkCache()
    }

    override fun measureStorageDirSizes(): StorePlatformHost.StorageDirSizes {
        fun dirBytes(dir: File): Long = runCatching {
            if (!dir.exists()) return@runCatching 0L
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
        val walFile = File("${paths.databaseFile.absolutePath}-wal")
        val walBytes = runCatching { if (walFile.isFile) walFile.length() else 0L }.getOrDefault(0L)
        val artworkBytes = paths.cacheDir.listFiles().orEmpty()
            .filter { JvmPlatformArtworkHost.isArtworkCacheDirName(it.name) }
            .sumOf { dirBytes(it) }
        return StorePlatformHost.StorageDirSizes(
            walBytes = walBytes,
            artworkCacheBytes = artworkBytes,
            playbackCacheBytes = PLAYBACK_CACHE_DIRS.sumOf { dirBytes(File(paths.cacheDir, it)) },
            offlineDownloadsBytes = dirBytes(paths.downloadsDir),
            recordingsBytes = dirBytes(paths.recordingsDir),
        )
    }

    override fun usableDiskBytes(): Long =
        runCatching { paths.databaseFile.parentFile?.usableSpace ?: -1L }.getOrDefault(-1L)

    /** D-40: feed sync outcomes into the feedback diagnostics ring buffer (parity with Android). */
    override fun recordSyncFeedbackEvent(completed: Boolean) {
        FeedbackEvents.record(
            if (completed) FeedbackEvents.Event.SYNC_COMPLETED else FeedbackEvents.Event.SYNC_FAILED,
        )
    }

    /**
     * D-41: besides the generic endpoint/credential scrub, strip every value of the user's configured
     * credentials (Xtream/M3U/EPG/Plex/Jellyfin/SMB, incl. URL-encoded variants), as Android and Apple do.
     */
    override fun redactDiagnosticText(raw: String): String =
        redactFeedbackText(defaults.redactDiagnosticText(raw))

    override fun deviceCapabilities(): DeviceCapabilitySnapshot = DeviceCapabilitySnapshot(
        videoCodecs = setOf("h264", "hevc", "vp9", "vp8", "av1", "mpeg2video"),
        supportsDolbyVisionDisplay = false,
        passthroughAudioCodecs = setOf("ac3", "eac3", "dts", "dts-hd", "truehd"),
    )

    override fun shutdownJellyfinImageLoader() = onShutdownJellyfinImageLoader()

    // Only consulted when validating a restored backup (untrusted input). Like Android's persisted content:// grants,
    // only a reference the user picked or typed in the source editor on this machine qualifies; anything else is
    // refused WITHOUT touching the file system (no existence oracle, no SMB session to a UNC / file://host target,
    // including percent-encoded ones). Only a granted reference is resolved on disk to confirm it is still readable;
    // that includes a network-share playlist the user typed themselves (sync already reads that share).
    override fun hasPersistedReadUriPermission(uriString: String): Boolean =
        localDocumentGrants.isGranted(uriString) &&
            FileLocalDocumentOpener.resolveReadableFile(uriString) != null

    // Exact-string lookup in the recorded editor choices: no file-system access, so it is safe for remote shares.
    override fun hasRecordedLocalDocumentChoice(uriString: String): Boolean = localDocumentGrants.isGranted(uriString)

    override suspend fun reconcileAlarmsAndRecordings() {
        if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) return
        reconcileMutex.withLock {
            if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) return@withLock
            withContext(Dispatchers.IO) {
                try {
                    val creds = sharedCredentialStore
                    val providedDb = dbProvider?.invoke()
                    val activeDb = providedDb ?: DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                    val now = System.currentTimeMillis()
                    val dueSchedules = LinkedHashMap<String, Long>()
                    val futureSchedules = LinkedHashMap<String, Long>()
                    val scheduleEnds = HashMap<String, Long>()
                    val activeRecordingIds = HashSet<String>()
                    try {
                        val dao = activeDb.recordingDao()
                        DesktopRecordingRecovery.recoverDeleting(dao, paths, prefs) { creds.getSmbDvrConfig() }
                        val pending = dao.pending()
                        val smbConfigProvider = { creds.getSmbDvrConfig() }
                        for (rec in pending) {
                            when (rec.status) {
                                Recording.ACTIVE -> {
                                    val outcome = DesktopRecordingRecovery.recoverInterruptedActive(
                                        rec = rec,
                                        dao = dao,
                                        paths = paths,
                                        prefs = prefs,
                                        smbConfigProvider = smbConfigProvider,
                                        nowMs = now,
                                    )
                                    when (outcome) {
                                        // D-24: the capture died mid-window; hand the remainder to a new agent run.
                                        DesktopRecordingRecovery.Outcome.RESUME -> {
                                            dueSchedules[rec.id] = rec.startMs
                                            scheduleEnds[rec.id] = rec.endMs
                                        }
                                        DesktopRecordingRecovery.Outcome.FINALIZED -> {
                                            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, rec.id)
                                            runCatching { scheduler.deleteRecordingTask(rec.id) }
                                        }
                                        DesktopRecordingRecovery.Outcome.STILL_RUNNING,
                                        DesktopRecordingRecovery.Outcome.UNCHANGED,
                                        -> activeRecordingIds.add(rec.id)
                                    }
                                }
                                Recording.SCHEDULED -> {
                                    if (rec.endMs <= now) {
                                        val updated = if (rec.detailCode == RecordingDetailCodes.INTERRUPTED_RESUMED) {
                                            DesktopRecordingRecovery.finalizeInterrupted(
                                                rec = rec,
                                                expected = Recording.SCHEDULED,
                                                dao = dao,
                                                paths = paths,
                                                prefs = prefs,
                                                smbConfigProvider = smbConfigProvider,
                                            )
                                        } else {
                                            dao.transitionWithCode(
                                                id = rec.id,
                                                expected = Recording.SCHEDULED,
                                                next = Recording.FAILED,
                                                detail = "",
                                                detailCode = RecordingDetailCodes.MISSED_WINDOW,
                                            )
                                        }
                                        if (updated == 0) continue
                                        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, rec.id)
                                        runCatching { scheduler.deleteRecordingTask(rec.id) }
                                    } else if (rec.startMs <= now + 5_000L) {
                                        dueSchedules[rec.id] = rec.startMs
                                        scheduleEnds[rec.id] = rec.endMs
                                    } else {
                                        futureSchedules[rec.id] = rec.startMs
                                        scheduleEnds[rec.id] = rec.endMs
                                    }
                                }
                            }
                        }
                    } finally {
                        if (providedDb == null) {
                            runCatching { activeDb.close() }
                        }
                    }
                    val desiredSchedules = LinkedHashMap<String, Long>(futureSchedules.size + dueSchedules.size).apply {
                        putAll(futureSchedules)
                        putAll(dueSchedules)
                    }
                    val reconcileRes = runCatching {
                        scheduler.reconcileRecordingTasks(
                            desiredSchedules = desiredSchedules,
                            activeRecordingIds = activeRecordingIds,
                            wakeToRun = true,
                            desiredEnds = scheduleEnds,
                        )
                    }.onFailure { err ->
                        System.err.println(
                            "DVR scheduler reconcileRecordingTasks failed: ${schedulerFailureReason(err)}",
                        )
                    }.getOrNull()
                    if (reconcileRes != null && reconcileRes.failedTaskIds.isNotEmpty()) {
                        System.err.println(
                            "DVR scheduler reconcileRecordingTasks reported failures for: ${reconcileRes.failedTaskIds.joinToString(", ")}",
                        )
                    }
                    // Hand off due captures to out-of-process dvr-agent rather than running capture in the UI process.
                    for (id in dueSchedules.keys) {
                        if (!WindowsTaskScheduler.isValidRecordingId(id)) continue
                        val runRes = runCatching {
                            scheduler.runTaskNow(scheduler.recordingTaskName(id))
                        }.getOrElse { Result.failure(it) }
                        if (runRes.isFailure) {
                            val err = runRes.exceptionOrNull()
                            val errMsg = err?.let(::schedulerFailureReason) ?: "unknown error"
                            System.err.println(
                                "DVR scheduler failed to run due task for recording $id ($errMsg); attempting out-of-process launch.",
                            )
                            val launched = runCatching { launchDueRecordingOutOfProcess(id) }.getOrDefault(false)
                            if (!launched) {
                                markDueRecordingLaunchFailure(id, errMsg)
                            }
                        }
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    System.err.println(
                        "DVR alarm/recording reconciliation failed: ${schedulerFailureReason(t)}",
                    )
                }
            }
        }
    }

    private fun launchDueRecordingOutOfProcess(recordingId: String): Boolean {
        if (!WindowsTaskScheduler.isValidRecordingId(recordingId)) return false
        if (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)) return true
        outOfProcessRecordingLauncher?.let { launcher ->
            return launcher(recordingId)
        }
        return DesktopDvrAgentLauncher.launchRecording(paths, scheduler, recordingId)
    }

    private fun schedulerFailureReason(error: Throwable): String =
        PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(error.message.orEmpty())
            .take(160).ifBlank { error.javaClass.simpleName }

    private suspend fun markDueRecordingLaunchFailure(recordingId: String, reason: String?) {
        val cleanReason = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(160) ?: "OS scheduler refused task start"
        val providedDb = dbProvider?.invoke()
        val activeDb = providedDb ?: DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            val dao = activeDb.recordingDao()
            val current = dao.find(recordingId)
            val transitioned = if (current?.detailCode == RecordingDetailCodes.INTERRUPTED_RESUMED) {
                // A resume that could not be launched still keeps the media captured before the interruption.
                DesktopRecordingRecovery.finalizeInterrupted(
                    rec = current,
                    expected = Recording.SCHEDULED,
                    dao = dao,
                    paths = paths,
                    prefs = prefs,
                    smbConfigProvider = { sharedCredentialStore.getSmbDvrConfig() },
                )
            } else {
                dao.transitionWithCode(
                    id = recordingId,
                    expected = Recording.SCHEDULED,
                    next = Recording.FAILED,
                    // Blank detail: the Recordings UI shows the localized INTERRUPTED text (D-45).
                    detail = "",
                    detailCode = RecordingDetailCodes.INTERRUPTED,
                )
            }
            if (transitioned != 0) {
                System.err.println("DVR recording $recordingId marked failed to start: $cleanReason")
            }
            if (transitioned == 0) return
            WindowsRecordingStorage.deleteCompanionStreamFallback(paths, recordingId)
            runCatching { scheduler.deleteRecordingTask(recordingId) }
        } finally {
            if (providedDb == null) {
                runCatching { activeDb.close() }
            }
        }
    }

    override fun hydrateStrictHttpsPref(): Boolean =
        StreamUrlResolver.hydrateStrictHttpsPref(prefs)

    override fun syncStrictHttpsPref(enabled: Boolean) {
        // SettingsCoordinator and BackupRestoreService already commit this flag before
        // notifying us. Update the process policy immediately, including on a persistence failure.
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(enabled)
        if (prefs.getBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, !enabled) != enabled) {
            prefs.edit { putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, enabled) }
        }
    }

    override fun clearLiveTimeshiftCache() {
        for (name in PLAYBACK_CACHE_DIRS) runCatching { File(paths.cacheDir, name).deleteRecursively() }
    }

    // The interface default would run on the delegate, which has no cache directory.
    override fun clearPlaybackCache() = clearLiveTimeshiftCache()

    override fun onEnabledAppModulesChanged(modules: EnabledAppModules) {
        lastEnabledModules = modules
        // ModuleGatingPolicy.persistModules writes all aliases atomically. Repair only missing
        // or stale legacy values for callers that predate that transaction.
        val aliases = mapOf(
            ModulePreferenceKeys.DESKTOP_MODULE_IPTV_LIVE to modules.iptvLive,
            ModulePreferenceKeys.DESKTOP_MODULE_SPORTS to modules.effectiveSports,
            ModulePreferenceKeys.DESKTOP_MODULE_DVR to modules.effectiveDvr,
            ModulePreferenceKeys.DESKTOP_MODULE_PLEX to modules.plex,
            ModulePreferenceKeys.DESKTOP_MODULE_JELLYFIN to modules.jellyfin,
        )
        if (aliases.any { (key, enabled) -> prefs.getBoolean(key, !enabled) != enabled }) {
            prefs.edit { aliases.forEach { (key, enabled) -> putBoolean(key, enabled) } }
        }
        if (!modules.plex) {
            IptvHttpClient.clearPlexArtworkAuth()
        }
        onModulesChanged(modules)
    }

    companion object {
        private val PLAYBACK_CACHE_DIRS = listOf("mpv-cache", "mpv-saved-cache")

        /** SavedState keys that 3.4.2 and earlier wrote to prefs.json as `saved_state_<key>` / `saved_state_list_<key>`. */
        internal val LEGACY_SAVED_STATE_KEYS = listOf(
            DialbirdStoreKeys.KEY_NAV_SECTION,
            DialbirdStoreKeys.KEY_SELECTED_BUCKET,
            DialbirdStoreKeys.KEY_DIRECTORY_SEARCH,
            DialbirdStoreKeys.KEY_PLAYER_CHANNEL_ID,
            DialbirdStoreKeys.KEY_MV_TILE_IDS,
        )

        internal fun purgeLegacyPersistedSavedState(prefs: PreferencesStore) {
            val stale = LEGACY_SAVED_STATE_KEYS.flatMap { listOf("saved_state_$it", "saved_state_list_$it") }
                .filter { prefs.contains(it) }
            if (stale.isEmpty()) return
            runCatching { prefs.edit { stale.forEach { remove(it) } } }
        }

        /** Classpath location of the bundled sports/markets config (packaged by app-desktop processResources). */
        const val SPORTS_CONFIG_RESOURCE = "/dialbird/${SportsConfigLoader.BUNDLED_CONFIG_FILE_NAME}"

        /** Reads [SPORTS_CONFIG_RESOURCE] from the desktop classpath, or null when the resource is not packaged. */
        fun readBundledSportsConfig(): String? =
            WindowsStorePlatformHost::class.java.getResourceAsStream(SPORTS_CONFIG_RESOURCE)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }

        /**
         * Derives a non-negative OS boot token that remains constant across app restarts within the
         * same OS boot and changes on reboot, immune to user wall-clock tampering (P0-01/P0-02).
         */
        internal fun detectOsBootCount(): Int? = runCatching {
            when {
                Platform.isWindows() -> {
                    val shutdownBytes = Advapi32Util.registryGetBinaryValue(
                        WinReg.HKEY_LOCAL_MACHINE,
                        "SYSTEM\\CurrentControlSet\\Control\\Windows",
                        "ShutdownTime",
                    )
                    if (shutdownBytes != null && shutdownBytes.isNotEmpty()) {
                        stablePositiveToken(shutdownBytes)
                    } else {
                        null
                    }
                }
                Platform.isLinux() -> {
                    val bootIdFile = File("/proc/sys/kernel/random/boot_id")
                    if (bootIdFile.isFile) {
                        val text = bootIdFile.readText(Charsets.UTF_8).trim()
                        if (text.isNotEmpty()) stablePositiveToken(text.toByteArray(Charsets.UTF_8)) else null
                    } else {
                        val statFile = File("/proc/stat")
                        val btime = if (statFile.isFile) {
                            statFile.useLines { lines ->
                                lines.firstOrNull { it.startsWith("btime ") }?.substringAfter("btime ")?.trim()
                            }
                        } else null
                        btime?.takeIf { it.isNotEmpty() }?.let { stablePositiveToken(it.toByteArray(Charsets.UTF_8)) }
                    }
                }
                Platform.isMac() -> {
                    val fromSysctlByName = readMacOsBootSessionUuidViaLibc()
                    if (!fromSysctlByName.isNullOrBlank()) {
                        stablePositiveToken(fromSysctlByName.toByteArray(Charsets.UTF_8))
                    } else {
                        val proc = ProcessBuilder("/usr/sbin/sysctl", "-n", "kern.bootsessionuuid")
                            .redirectErrorStream(true)
                            .start()
                        runCatching { proc.outputStream.close() }
                        val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        if (proc.waitFor(2, TimeUnit.SECONDS) && proc.exitValue() == 0) {
                            out.trim().takeIf { it.isNotEmpty() }?.let { stablePositiveToken(it.toByteArray(Charsets.UTF_8)) }
                        } else {
                            proc.destroyForcibly()
                            null
                        }
                    }
                }
                else -> null
            }
        }.getOrNull()

        private interface DarwinLibc : Library {
            fun sysctlbyname(name: String, oldp: Pointer?, oldlenp: LongByReference, newp: Pointer?, newlen: Long): Int

            companion object {
                val INSTANCE: DarwinLibc? by lazy {
                    if (!Platform.isMac()) null
                    else runCatching { Native.load("c", DarwinLibc::class.java) }.getOrNull()
                }
            }
        }

        private fun readMacOsBootSessionUuidViaLibc(): String? = runCatching {
            val libc = DarwinLibc.INSTANCE ?: return@runCatching null
            val lenRef = LongByReference(128L)
            val buf = Memory(128L)
            if (libc.sysctlbyname("kern.bootsessionuuid", buf, lenRef, null, 0L) != 0) return@runCatching null
            val n = lenRef.value.toInt().coerceIn(0, 128)
            if (n <= 0) return@runCatching null
            buf.getString(0L, "UTF-8").trim().takeIf { it.isNotEmpty() }
        }.getOrNull()

        /** Monotonic OS uptime in milliseconds matching [detectOsBootCount]. */
        internal fun detectOsUptimeMs(): Long? = runCatching {
            when {
                Platform.isWindows() -> Kernel32.INSTANCE.GetTickCount64().takeIf { it >= 0L }
                Platform.isLinux() -> {
                    val uptimeFile = File("/proc/uptime")
                    if (uptimeFile.isFile) {
                        val firstToken = uptimeFile.readText(Charsets.UTF_8).trim().substringBefore(' ')
                        val seconds = firstToken.toDoubleOrNull()
                        if (seconds != null && seconds >= 0.0) (seconds * 1000.0).toLong() else null
                    } else null
                }
                Platform.isMac() -> (System.nanoTime() / 1_000_000L).coerceAtLeast(0L)
                else -> null
            }
        }.getOrNull()

        internal fun stablePositiveToken(bytes: ByteArray): Int {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val raw = ByteBuffer.wrap(digest, 0, 4).int and 0x7FFF_FFFF
            return if (raw == 0) 1 else raw
        }
    }
}

/**
 * Desktop [PlexSecretStore] backed by [DesktopCredentialStore] (DPAPI on Windows,
 * AES-256-GCM vault on macOS & Linux).
 */
class WindowsPlexSecretStore(
    private val credentialStore: DesktopCredentialStore,
) : PlexSecretStore by credentialStore {
    constructor(paths: DesktopPlatformPaths) : this(DesktopCredentialStore(paths))
    constructor(paths: WindowsPlatformPaths) : this(DesktopCredentialStore(paths.asDesktopPaths()))
}

/**
 * Cross-OS desktop [PlexPlatform] bridging Plex client metadata, artwork authentication,
 * Windows UNC SMB share readability checks, and non-Windows SMBJ share probing cleanly on [Dispatchers.IO].
 */
class WindowsPlexPlatform(
    private val storePlatform: StorePlatformHost,
    private val osProvider: () -> DesktopOs = { detectDesktopOs() },
    private val uncReadableProbe: (String) -> Boolean = { uncPath ->
        if (detectDesktopOs() != DesktopOs.WINDOWS) {
            false
        } else {
            val file = File(uncPath)
            file.exists() && file.canRead()
        }
    },
    private val smbClientProbe: (SmbDvrConfig, String, Boolean) -> Boolean = ::defaultNonWindowsSmbProbe,
) : PlexPlatform {

    override fun clearPlexArtworkAuth() = IptvHttpClient.clearPlexArtworkAuth()

    override fun setPlexArtworkAuth(origin: ParsedHttpUrl, token: String) =
        IptvHttpClient.setPlexArtworkAuth(origin.toString(), token)

    override fun platformName(): String = when (osProvider()) {
        DesktopOs.WINDOWS -> "Windows"
        DesktopOs.MACOS -> "macOS"
        DesktopOs.LINUX -> "Linux"
    }

    override fun platformVersion(): String = System.getProperty("os.version").orEmpty()

    override fun deviceModel(): String? = runCatching {
        System.getenv("COMPUTERNAME")?.trim()?.takeIf { it.isNotEmpty() }
            ?: java.net.InetAddress.getLocalHost().hostName?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull() ?: "Dialbird Desktop"

    override fun elapsedRealtime(): Long = storePlatform.elapsedRealtimeMs()

    override suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
    ): Boolean = probeSmbShare(
        config = config,
        host = host,
        shareName = shareName,
        relativePath = relativePath,
        isConnectivityProbe = relativePath.isBlank(),
    )

    override suspend fun probeSmbShare(
        config: PlexConfig,
        host: String,
        shareName: String,
        relativePath: String,
        isConnectivityProbe: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val effectiveHost = host.ifBlank { config.smbHostOverride }
        val uncPath = buildValidatedUncProbePath(
            host = effectiveHost,
            shareName = shareName,
            relativePath = if (isConnectivityProbe) "" else relativePath,
        ) ?: return@withContext false
        if (osProvider() == DesktopOs.WINDOWS) {
            runCatching { uncReadableProbe(uncPath) }.getOrDefault(false)
        } else {
            // VP1-DSK-12: probe SMB shares on Linux/macOS via SMBJ instead of hard-returning false.
            val cleanShare = SmbRecordingStorage.sanitizeShareName(shareName.trim()) ?: return@withContext false
            val smbConfig = SmbDvrConfig(
                enabled = true,
                host = effectiveHost.trim().trimEnd('.'),
                share = cleanShare,
                username = config.smbUsername,
                password = config.smbPassword,
                domain = config.smbDomain,
                allowUnencryptedSmb2Fallback = config.smbAllowUnencryptedSmb2Fallback,
            )
            val cleanRel = if (isConnectivityProbe) "" else relativePath.trim().replace('\\', '/').trimStart('/')
            runCatching { smbClientProbe(smbConfig, cleanRel, isConnectivityProbe) }.getOrDefault(false)
        }
    }

    companion object {
        private val FORBIDDEN_UNC_CHARS = Regex("""[*?"<>|:\u0000-\u001F]""")
        private val DRIVE_LETTER_PREFIX = Regex("""^[A-Za-z]:.*""")

        internal fun defaultNonWindowsSmbProbe(
            config: SmbDvrConfig,
            relativePath: String,
            isConnectivityProbe: Boolean,
        ): Boolean {
            if (isConnectivityProbe || relativePath.isBlank()) {
                return SmbRecordingStorage.testConnection(config).ok
            }
            return SmbRecordingStorage.recordingSizeResult(config, relativePath) is SmbSizeResult.Found
        }

        internal fun buildValidatedUncProbePath(
            host: String,
            shareName: String,
            relativePath: String,
        ): String? {
            val cleanHost = host.trim().trimEnd('.')
            if (cleanHost.isEmpty() || ':' in cleanHost || '/' in cleanHost || '\\' in cleanHost || '@' in cleanHost) {
                return null
            }
            if (cleanHost.any { it.isWhitespace() || it.code < 0x20 || it == '\u007F' }) return null
            if (!LanHostAddressPolicy.isAllowedLanHostString(cleanHost)) return null

            val trimmedShare = shareName.trim()
            if (trimmedShare.isEmpty() || trimmedShare.length > 80) return null
            if (trimmedShare == "." || trimmedShare == ".." || ".." in trimmedShare) return null
            if ('/' in trimmedShare || '\\' in trimmedShare) return null
            if (DRIVE_LETTER_PREFIX.matches(trimmedShare) || FORBIDDEN_UNC_CHARS.containsMatchIn(trimmedShare)) return null
            val cleanShare = SmbRecordingStorage.sanitizeShareName(trimmedShare) ?: return null

            val rawRel = relativePath.trim()
            if (rawRel.isEmpty()) {
                return "\\\\$cleanHost\\$cleanShare"
            }
            if (rawRel.any { it.code < 0x20 || it == '\u007F' }) return null
            val parts = rawRel.split('/', '\\').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return "\\\\$cleanHost\\$cleanShare"
            val cleanParts = ArrayList<String>(parts.size)
            for (rawPart in parts) {
                val part = rawPart.trim()
                if (part.isEmpty() || part == "." || part == ".." || ".." in part) return null
                if (DRIVE_LETTER_PREFIX.matches(part)) return null
                if (part.length > 255 || FORBIDDEN_UNC_CHARS.containsMatchIn(part)) return null
                cleanParts.add(part)
            }
            return "\\\\$cleanHost\\$cleanShare\\${cleanParts.joinToString("\\")}"
        }
    }
}

class WindowsSourceSyncPlatform(
    private val playbackActiveProvider: () -> Boolean,
    private val runningRecordingsProvider: () -> Boolean,
    /** Desktop has no WorkManager: the in-process scheduler keeps playlists/EPG fresh while the app runs. */
    private val periodicScheduler: InProcessPeriodicSyncScheduler? = null,
    /** D-35: the same snapshot file [WindowsStorePlatformHost.loadStartupCatalog] reads on cold start. */
    private val startupCatalogStore: DesktopStartupCatalogStore? = null,
    private val cancelBooking: (String) -> Unit = {},
) : SourceSyncPlatform {
    override fun cancelRecordingAlarm(recordingId: String) = cancelBooking(recordingId)
    override fun cancelReminderAlarm(reminderId: String) = Unit
    override fun clearVodReplayCache() = Unit
    override fun clearStartupCache() {
        startupCatalogStore?.clear()
    }
    override fun saveStartupCacheWithStats(snapshot: StartupCatalogSnapshot): Pair<Boolean, StartupCacheStats> =
        startupCatalogStore?.save(snapshot) ?: (false to StartupCacheStats())
    override fun schedulePeriodicSync(
        intervalHours: Int,
        enabled: Boolean,
        allowMetered: Boolean?,
        forceUpdate: Boolean,
    ) {
        periodicScheduler?.configure(intervalHours = intervalHours, enabled = enabled, forceUpdate = forceUpdate)
    }

    override fun hasInternetCapability(): Boolean = true
    override fun isActiveNetworkMetered(): Boolean = false
    override fun isPlaybackActiveOrRecent(): Boolean = playbackActiveProvider()
    override fun hasRunningRecordings(): Boolean = runningRecordingsProvider()
}

class WindowsLanPlatform(
    private val localeHost: LocaleHost,
    private val assetReader: (String) -> String?,
) : LanPlatform {

    override fun resolveLocalLanIp(): String {
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces().toList()
                .filter { !it.isLoopback && it.isUp && !it.isVirtual }
            val physical = ifaces
                .filter { !isVirtualOrTunnelInterface(it) }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { addr -> !addr.isLoopbackAddress && addr.isSiteLocalAddress && !addr.isLinkLocalAddress }
            if (physical != null) return physical.hostAddress
            val fallback = ifaces
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { addr -> !addr.isLoopbackAddress && addr.isSiteLocalAddress && !addr.isLinkLocalAddress }
            if (fallback != null) return fallback.hostAddress
        }
        return "127.0.0.1"
    }

    private fun isVirtualOrTunnelInterface(iface: NetworkInterface): Boolean {
        val label = "${iface.name} ${iface.displayName}".lowercase(Locale.ROOT)
        return VIRTUAL_IFACE_TOKENS.any { it in label }
    }

    private companion object {
        private val VIRTUAL_IFACE_TOKENS = listOf(
            "vethernet",
            "hyper-v",
            "wsl",
            "docker",
            "vmware",
            "virtualbox",
            "vbox",
            "tailscale",
            "zerotier",
            "wireguard",
            "utun",
            "tun",
            "tap",
            "virbr",
            "veth",
            "br-",
            "hamachi",
            "npcap",
        )
    }

    override fun generateQrMatrix(url: String, sizePx: Int): QrMatrix? =
        LanOnboardingServer.generateQrMatrix(content = url, sizePx = sizePx)

    override fun readAssetText(assetName: String): String = assetReader(assetName).orEmpty()

    override fun storedLanguageTag(): String = localeHost.readStoredLanguageTag()

    override fun activeLocaleTag(): String = localeHost.activeLocaleTag()

    override fun discoverSharingTvs(): List<DiscoveredCloneTv> =
        runCatching { LanTvCloneClient.discoverSharingTvs(timeoutMs = 1_800) }.getOrDefault(emptyList())

    override fun probeServerCertificateFingerprint(host: String, port: Int): String =
        LanTvCloneClient.probeServerCertificateFingerprint(host, port)

    override fun pullBackupJson(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String = LanTvCloneClient.pullBackupJson(
        host = host,
        port = port,
        pin = pin,
        expectedFingerprintPrefix = expectedFingerprintPrefix,
    )

    override fun createOnboardingEndpoint(callbacks: LanOnboardingCallbacks): LanOnboardingEndpoint =
        buildJvmLanOnboardingEndpoint(callbacks)
}

/**
 * Cross-OS desktop [VodDownloadPlatformHost] storing offline VOD `.part` and completed
 * media files inside [downloadsDir].
 */
class DesktopVodDownloadPlatformHost(
    private val downloadsDir: File,
    private val maxOfflineStorageBytesProvider: () -> Long = { 0L },
) : VodDownloadPlatformHost {
    override fun downloadsDirPath(): String {
        if (!downloadsDir.exists()) {
            downloadsDir.mkdirs()
        }
        return downloadsDir.absolutePath
    }

    override fun maxOfflineStorageBytes(): Long = maxOfflineStorageBytesProvider().coerceAtLeast(0L)

    override fun deleteLocalFile(path: String): Boolean {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return false
        val rootPath = runCatching { downloadsDir.canonicalFile.toPath() }.getOrNull() ?: return false
        val targetFile = runCatching { File(trimmed).canonicalFile }.getOrNull() ?: return false
        if (!targetFile.toPath().startsWith(rootPath)) return false
        return !targetFile.exists() || (targetFile.isFile && targetFile.delete())
    }
}

/**
 * Desktop [PlaybackEngine] wrapper over [LibMpvPlaybackEngine] that advertises
 * [supportsJellyfinFfmpegAudio] = `true` to match Desktop's bundled LGPL FFmpeg/`libmpv` decoding.
 * D-06: slots hand out [CapacityLeasedSlotHandle]s so live/multi-view playback holds provider watch leases.
 */
class DesktopPlaybackEngine(
    val delegate: LibMpvPlaybackEngine,
    private val viewerLeases: DesktopViewerCapacityLeases = DesktopViewerCapacityLeases(),
) : PlaybackEngine by delegate {
    /** Localized recording hand-off / provider connection limit messages (set by DesktopMain to the app language). */
    @Volatile
    var capacityMessages: DesktopCapacityMessages = DesktopCapacityMessages.English
    private val capacityFailureScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun supportsJellyfinFfmpegAudio(): Boolean = true

    override fun acquireSlot(slotId: Int): PlayerSlotHandle = CapacityLeasedSlotHandle(
        slotId = slotId,
        inner = delegate.acquireSlot(slotId),
        engine = delegate,
        leases = viewerLeases,
        messages = { capacityMessages },
        failureScope = capacityFailureScope,
    )

    override fun releaseSlot(slotId: Int) {
        viewerLeases.forget(slotId)
        delegate.releaseSlot(slotId)
    }

    override fun capacityLeaseOwner(slotId: Int): Any = viewerLeases.capacityOwner(slotId)

    override fun releaseAll() {
        viewerLeases.releaseAll()
        delegate.releaseAll()
        // VP1-DSK-07: cancel children only so reusing the engine after releaseAll() never drops RECORDING_HANDOFF.
        capacityFailureScope.coroutineContext.cancelChildren()
    }

    /** Final application teardown. Unlike releaseAll, this engine cannot be reused. */
    internal fun shutdown() {
        capacityFailureScope.cancel()
        try {
            viewerLeases.releaseAll()
        } finally {
            delegate.shutdown()
        }
    }

    fun frameFlow(slotId: Int): StateFlow<SlotRenderFrame?> = delegate.frameFlow(slotId)
    fun setSurfaceViewportSize(slotId: Int, widthPx: Int, heightPx: Int) =
        delegate.setSurfaceViewportSize(slotId, widthPx, heightPx)
    fun getSlotMute(slotId: Int): Boolean = delegate.getSlotMute(slotId)
    fun setSlotMute(slotId: Int, muted: Boolean) = delegate.setSlotMute(slotId, muted)
}

/**
 * Builds the Desktop [EspnFetcher] backed by [EspnClient] while strictly honoring
 * `enabledModules.effectiveSports` gating so disabled Sports modules issue zero ESPN requests.
 */
fun createDesktopEspnFetcher(
    httpClient: IptvHttpClient,
    isSportsModuleEnabled: () -> Boolean,
    delegateFactory: () -> EspnFetcher = { LazyEspnFetcher { EspnClient(httpClient) } },
): EspnFetcher {
    val lazyDelegate = lazy(delegateFactory)
    return object : EspnFetcher {
        override suspend fun fetchMyTeamsAndLeague(
            myTeams: List<com.dialbird.app.sports.MyTeamConfig>,
            targetScoreboard: com.dialbird.app.sports.ScoreboardConfig?,
            allScoreboards: List<com.dialbird.app.sports.ScoreboardConfig>,
            forceRefresh: Boolean,
            enabledLeagues: Set<String>,
        ): EspnFetchSnapshot = if (!isSportsModuleEnabled()) {
            EspnFetchSnapshot(
                scoreboardEventsByLeague = emptyMap(),
                teamSchedules = emptyMap(),
                allEvents = emptyList(),
                scoresStale = false,
                lastSuccessEpochSec = 0.0,
            )
        } else {
            lazyDelegate.value.fetchMyTeamsAndLeague(
                myTeams = myTeams,
                targetScoreboard = targetScoreboard,
                allScoreboards = allScoreboards,
                forceRefresh = forceRefresh,
                enabledLeagues = enabledLeagues,
            )
        }

        override suspend fun fetchLeagueStandings(
            leagueKey: String,
            leagueLabel: String,
            sportPath: String,
            forceRefresh: Boolean,
        ): com.dialbird.app.sports.LeagueStandings? = if (!isSportsModuleEnabled()) {
            null
        } else {
            lazyDelegate.value.fetchLeagueStandings(
                leagueKey = leagueKey,
                leagueLabel = leagueLabel,
                sportPath = sportPath,
                forceRefresh = forceRefresh,
            )
        }

        override suspend fun fetchGameBoxScore(
            gameId: String,
            espnEventId: String,
            leagueKey: String,
            sportPath: String,
            isLive: Boolean,
            isCompleted: Boolean,
            forceRefresh: Boolean,
        ): com.dialbird.app.sports.GameBoxScore? = if (!isSportsModuleEnabled()) {
            null
        } else {
            lazyDelegate.value.fetchGameBoxScore(
                gameId = gameId,
                espnEventId = espnEventId,
                leagueKey = leagueKey,
                sportPath = sportPath,
                isLive = isLive,
                isCompleted = isCompleted,
                forceRefresh = forceRefresh,
            )
        }
    }
}
