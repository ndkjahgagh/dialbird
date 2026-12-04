package com.dialbird.app.data.ingest

import android.content.Context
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
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.evaluateAndSchedule
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.UserMarketPrefs
import kotlinx.coroutines.CancellationException
import java.util.Locale
import java.util.concurrent.TimeUnit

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
