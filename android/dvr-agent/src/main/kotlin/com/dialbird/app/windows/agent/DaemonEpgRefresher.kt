package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.ingest.ExtraEpgInput
import com.dialbird.app.data.ingest.GuideHealthStore
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LocalDocumentOpener
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import kotlinx.coroutines.CancellationException
import okio.BufferedSource
import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption

/**
 * D-22: headless guide refresh for the agent daemon, run before each [DaemonAutoDvrEvaluator] pass (Android
 * `PeriodicSyncWorker` parity: refresh EPG, then evaluate Auto-DVR). Without it the daemon only saw the guide the
 * GUI last downloaded, so with the app closed for longer than the provider's guide window Auto-DVR found nothing.
 *
 * Only an EPG refresh of sources that were already synced once is done (the first, full catalog sync stays with
 * the GUI), and only when:
 * - DVR and background sync (`bg_sync_enabled`, Settings) are on and [loadDaemonRecordingRules] finds at least one rule;
 * - the desktop GUI is not running (it refreshes in-process on the same interval; two processes must not stage
 *   the same guide concurrently) and the cross-process [EpgRefreshLease] is free. The lease is held for the whole
 *   refresh, so a GUI started mid-refresh waits for it instead of syncing concurrently (no check-then-act race);
 * - no capture is `ACTIVE` (Android defers its background sync the same way), see [Outcome.BUSY];
 * - a source's guide is older than the Settings refresh interval (`epg_refresh_hours`).
 */
class DaemonEpgRefresher(
    private val paths: WindowsPlatformPaths,
    private val prefs: PreferencesStore,
    private val db: DialbirdDatabase,
    private val secretProvider: SourceSecretProvider,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val isDesktopUiRunning: () -> Boolean = { DesktopUiPresence.isRunning(paths.rootDir) },
    /** Non-blocking [EpgRefreshLease] acquisition; null when the GUI (or another holder) owns the lease. */
    private val leaseProvider: () -> Closeable? = { EpgRefreshLease.tryAcquire(paths.rootDir) },
    /**
     * One client for every pass. (`IptvHttpClient()` derives from the process-wide `sharedBaseClient`, so even a new
     * instance per pass shared its connection pool and dispatcher; it has no resources of its own to close.)
     */
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    private val syncRepositoryFactory: () -> SyncRepository = {
        SyncRepository(
            db = db,
            secretProvider = secretProvider,
            httpClient = httpClient,
            localDocumentOpener = REJECTING_LOCAL_DOCUMENT_OPENER,
            // Same guide-health and extra-EPG cache files the GUI uses, so its Guide health view stays accurate.
            guideHealthStore = GuideHealthStore(File(paths.rootDir, GuideHealthStore.FILE_NAME)),
            extraEpgScopePrefs = WindowsPreferencesStore(File(paths.rootDir, EXTRA_EPG_SCOPE_PREFS_FILE)),
        )
    },
    /** Performs a due refresh; defaults to [SyncRepository] (overridable in tests). */
    private val refreshAction: (suspend (RefreshPlan) -> Unit)? = null,
) {
    enum class Outcome { DISABLED, GUI_RUNNING, BUSY, NOT_DUE, REFRESHED, FAILED }

    /** What a due refresh covers: the playlist sources' guides and/or these stale extra XMLTV feeds. */
    data class RefreshPlan(
        val playlistIds: Set<String>,
        val extraSources: List<ExtraEpgSourceEntity>,
        val userAgent: String,
        val nowSec: Long,
    ) {
        val playlistGuides get() = playlistIds.isNotEmpty()
    }

    private var nextDueSec: Long? = null

    internal fun nextDelayMs(): Long {
        val due = nextDueSec ?: return DaemonAutoDvrEvaluator.INTERVAL_MS
        return (due * 1000L - nowMs()).coerceIn(1_000L, DaemonAutoDvrEvaluator.INTERVAL_MS)
    }

    suspend fun refreshIfDue(): Outcome {
        nextDueSec = null
        if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) return Outcome.DISABLED
        if (!prefs.getBoolean(PREF_BG_SYNC_ENABLED, true)) return Outcome.DISABLED
        if (loadDaemonRecordingRules(prefs, db).rules.isEmpty()) return Outcome.DISABLED
        if (isDesktopUiRunning()) return Outcome.GUI_RUNNING
        if (db.recordingDao().pending().any { it.status == Recording.ACTIVE }) return Outcome.BUSY

        val lease = leaseProvider() ?: return Outcome.GUI_RUNNING
        return lease.use {
            // A GUI that started after the first check is waiting for this lease: yield to it instead of making it wait.
            if (isDesktopUiRunning()) Outcome.GUI_RUNNING else refreshUnderLease()
        }
    }

    private suspend fun refreshUnderLease(): Outcome {
        val nowSec = nowMs() / 1000L
        val staleAgeSec = BackgroundSyncPolicy.clampIntervalHours(
            prefs.getInt(PREF_EPG_REFRESH_HOURS, BackgroundSyncPolicy.DEFAULT_INTERVAL_HOURS),
        ) * 3600L
        fun stale(lastSyncSec: Long) = nowSec < lastSyncSec || nowSec - lastSyncSec >= staleAgeSec
        // Never-synced playlists need the GUI's full catalog sync first; an EPG-only pass cannot populate them.
        val playlists = db.playlistSourceDao().getEnabled().filter { it.lastSyncEpochSec > 0L }
        val extras = db.extraEpgSourceDao().getEnabled()
        val playlistsDue = playlists.filter { stale(it.lastSyncEpochSec) }.mapTo(mutableSetOf()) { it.id }
        val extraDue = extras.filter { it.lastSyncEpochSec == 0L || stale(it.lastSyncEpochSec) }
        val stamps = playlists.map { it.lastSyncEpochSec } + extras.map { it.lastSyncEpochSec }
        nextDueSec = stamps.minOfOrNull { stamp ->
            (if (stamp == 0L || stale(stamp)) nowSec else stamp) + staleAgeSec
        }
        if (playlistsDue.isEmpty() && extraDue.isEmpty()) return Outcome.NOT_DUE

        val userAgent = UserAgentPresets.normalizeUpgradedUserAgent(
            prefs.getString(PREF_DEFAULT_USER_AGENT, StreamUrlResolver.DEFAULT_USER_AGENT) ?: StreamUrlResolver.DEFAULT_USER_AGENT,
        ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val plan = RefreshPlan(playlistIds = playlistsDue, extraSources = extraDue, userAgent = userAgent, nowSec = nowSec)
        return try {
            val ok = if (refreshAction != null) {
                refreshAction.invoke(plan)
                true
            } else {
                performRefresh(plan)
            }
            if (ok) Outcome.REFRESHED else Outcome.FAILED
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            System.err.println("DVR daemon guide refresh failed: ${t.javaClass.simpleName}")
            Outcome.FAILED
        }
    }

    /** M109: Returns false when every attempted playlist/extra-EPG source failed so the daemon retries early. */
    private suspend fun performRefresh(plan: RefreshPlan): Boolean {
        val repo = syncRepositoryFactory()
        var playlistFailedAll = false
        var extraFailedAll = false
        if (plan.playlistGuides) {
            val summary = repo.syncEpgOnlyEnabledSources(plan.userAgent, onlySourceIds = plan.playlistIds)
            if (summary.syncedSources == 0 && summary.failedSources > 0) {
                playlistFailedAll = true
                System.err.println("DVR daemon guide refresh: 0 synced, ${summary.failedSources} playlist source(s) failed.")
            }
        }
        if (plan.extraSources.isNotEmpty()) {
            val (okCount, failCount) = refreshExtraEpg(repo, plan.extraSources, plan.userAgent, plan.nowSec)
            if (okCount == 0 && failCount > 0) {
                extraFailedAll = true
                System.err.println("DVR daemon guide refresh: 0 synced, $failCount extra EPG source(s) failed.")
            }
        }
        return !(playlistFailedAll && (!plan.extraSources.isNotEmpty() || extraFailedAll)) &&
            !(extraFailedAll && !plan.playlistGuides)
    }

    private suspend fun refreshExtraEpg(
        repo: SyncRepository,
        sources: List<ExtraEpgSourceEntity>,
        userAgent: String,
        nowSec: Long,
    ): Pair<Int, Int> {
        val inputs = sources.mapNotNull { row ->
            val url = runCatching { secretProvider.getExtraEpgUrl(row.id) }.getOrDefault("").ifBlank { row.epgUrl }.trim()
            if (url.isEmpty()) null else ExtraEpgInput(id = row.id, name = row.name, epgUrl = url, etag = row.etag)
        }
        if (inputs.isEmpty()) return 0 to 0
        val byId = sources.associateBy { it.id }
        var succeededCount = 0
        var failedCount = 0
        for (res in repo.syncExtraEpgSources(inputs, globalDefaultUserAgent = userAgent)) {
            val prev = byId[res.id] ?: continue
            val succeeded = res.error.isNullOrBlank()
            if (succeeded) succeededCount++ else failedCount++
            runSuspendCatching {
                db.extraEpgSourceDao().updateSyncMeta(
                    id = res.id,
                    etag = res.etag,
                    lastSyncEpochSec = if (succeeded) nowSec else prev.lastSyncEpochSec,
                    programCount = if (succeeded) res.programCount else prev.programCount,
                    lastError = res.error,
                )
            }
        }
        return succeededCount to failedCount
    }

    companion object {
        // Keys shared with the GUI's Settings (DialbirdStore / SyncPreferenceKeys).
        const val PREF_BG_SYNC_ENABLED = "bg_sync_enabled"
        const val PREF_EPG_REFRESH_HOURS = "epg_refresh_hours"
        const val PREF_DEFAULT_USER_AGENT = "default_user_agent"

        /** Desktop GUI's persisted extra-EPG cache scope file (DesktopMain `EXTRA_EPG_SCOPE_PREFS_FILE`). */
        const val EXTRA_EPG_SCOPE_PREFS_FILE = "extra-epg-scope.json"

        /** Daemon EPG refresh is HTTP(S)-only and must never open arbitrary local files or UNC shares. */
        private val REJECTING_LOCAL_DOCUMENT_OPENER = object : LocalDocumentOpener {
            override fun handles(uriString: String): Boolean = false
            override fun hasPersistedReadPermission(uriString: String): Boolean = false
            override fun openBufferedSource(uriString: String): BufferedSource? = null
        }
    }
}

/** Detects the desktop GUI through its single-instance lock (`DesktopSingleInstanceCoordinator`). */
object DesktopUiPresence {
    const val LOCK_FILE_NAME = "desktop-ui.lock"

    /**
     * True while a GUI process holds the lock. The probe holds the lock only for an instant; the GUI retries its own
     * acquisition for over a second, so a concurrent GUI start is never refused. Unknown states count as running.
     */
    fun isRunning(rootDir: File): Boolean {
        val lockFile = File(rootDir, LOCK_FILE_NAME)
        if (!lockFile.isFile) return false
        return try {
            FileChannel.open(lockFile.toPath(), StandardOpenOption.WRITE).use { ch ->
                val lock = try {
                    ch.tryLock()
                } catch (_: OverlappingFileLockException) {
                    return true
                }
                if (lock == null) {
                    true
                } else {
                    runCatching { lock.release() }
                    false
                }
            }
        } catch (_: Throwable) {
            true
        }
    }
}
