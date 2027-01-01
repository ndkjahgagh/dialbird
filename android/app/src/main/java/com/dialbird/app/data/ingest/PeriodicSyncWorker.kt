package com.dialbird.app.data.ingest

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dialbird.app.CustomSeedApplier
import com.dialbird.app.data.config.BackgroundSyncPolicy
import com.dialbird.app.data.config.BackgroundSyncScope
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.readChannelCatalog
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.vm.LaunchSyncAction
import com.dialbird.app.vm.LaunchSyncPolicy
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.plex.PlexOfflineOutboxSyncer
import com.dialbird.app.plex.PlexSmartDownloadManager
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.evaluateAndSchedule
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.sports.SportsConfigLoader
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.vm.core.isWifiOrUnmeteredNetwork
import com.dialbird.app.vm.core.readMaxOfflineStorageBytes
import com.dialbird.app.vm.core.resolveAppDownloadsDir
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import java.util.Locale
import java.util.concurrent.TimeUnit

class PeriodicSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    internal data class WorkerModuleFlags(
        val iptvLive: Boolean,
        val sportsEnabled: Boolean,
        val dvrEnabled: Boolean,
        val plexEnabled: Boolean,
        val jellyfinEnabled: Boolean,
    ) {
        val hasAnySyncableModule: Boolean get() = iptvLive || plexEnabled
    }

    override suspend fun doWork(): Result {
        val seedRecovery = runSuspendCatching {
            withContext(Dispatchers.IO) {
                CustomSeedApplier.recoverPendingIfNeeded(applicationContext)
            }
        }
        if (seedRecovery.isFailure) {
            return if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
        StreamUrlResolver.hydrateStrictHttpsPref(applicationContext)
        val prefs = applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_BG_SYNC_ENABLED, true)) {
            runCatching { cancel(applicationContext) }
            return Result.success()
        }
        val flags = readModuleFlags(prefs)
        if (!flags.hasAnySyncableModule) {
            runCatching { cancel(applicationContext) }
            return Result.success()
        }
        if (!networkAllowed(prefs)) return Result.retry()
        val db = DialbirdDatabase.getInstance(applicationContext)
        // M203: Defer background EPG/playlist sync while local video/Cast playback OR an active local
        // recording is running, using a delayed OneTimeWorkRequest instead of burning WorkManager retries.
        val isPlaybackBusy = com.dialbird.app.data.sync.PlaybackActivityGate.isPlaybackActiveOrRecent()
        val hasActiveLocalRecording = runSuspendCatching {
            withContext(Dispatchers.IO) {
                db.recordingDao().pending().any {
                    it.status == com.dialbird.app.recording.Recording.ACTIVE
                }
            }
        }.getOrDefault(false)
        val nowMs = System.currentTimeMillis()
        val deferCount = prefs.getInt(PREF_BG_SYNC_DEFER_COUNT, 0)
        val firstDeferredAtMs = prefs.getLong(PREF_BG_SYNC_DEFER_SINCE_MS, 0L)
        if (shouldDeferBackgroundSync(isPlaybackBusy, hasActiveLocalRecording, deferCount, firstDeferredAtMs, nowMs)) {
            val nextCount = deferCount + 1
            val nextSince = if (firstDeferredAtMs > 0L) firstDeferredAtMs else nowMs
            prefs.edit {
                putInt(PREF_BG_SYNC_DEFER_COUNT, nextCount)
                putLong(PREF_BG_SYNC_DEFER_SINCE_MS, nextSince)
            }
            enqueueDeferredSync(applicationContext, allowMetered = prefs.getBoolean("sync_on_metered", false))
            return Result.success()
        }
        if (deferCount > 0 || firstDeferredAtMs > 0L) {
            prefs.edit {
                remove(PREF_BG_SYNC_DEFER_COUNT)
                remove(PREF_BG_SYNC_DEFER_SINCE_MS)
            }
        }
        val creds = CredentialStore.getInstance(applicationContext)
        val plexCfg = runCatching { creds.getPlexConfig() }.getOrDefault(PlexConfig())

        // M190: Clear prior retry checkpoint on a fresh WorkManager run so only retries after a
        // Plex-only failure skip re-running an already-completed IPTV sync pass.
        if (runAttemptCount == 0 && prefs.contains(PREF_IPTV_PASS_OK_AT_MS)) {
            prefs.edit { remove(PREF_IPTV_PASS_OK_AT_MS) }
        }
        val skipIptvOnRetry = shouldSkipIptvPassOnRetry(
            runAttemptCount = runAttemptCount,
            lastIptvSuccessMs = prefs.getLong(PREF_IPTV_PASS_OK_AT_MS, 0L),
            nowMs = nowMs,
        )

        var summary: SyncSummary? = null
        var didIptvWrite = false
        if (flags.iptvLive && !skipIptvOnRetry) {
            val iptvOutcome = runSuspendCatching { runIptvSyncPass(prefs, db, creds, plexCfg) }
                .getOrElse { return if (runAttemptCount < 3) Result.retry() else Result.failure() }
            summary = iptvOutcome.summary
            didIptvWrite = iptvOutcome.didWriteDb
            if (isStopped) return Result.retry()
            if (summary.syncedSources > 0 || summary.failedSources == 0) {
                prefs.edit { putLong(PREF_IPTV_PASS_OK_AT_MS, System.currentTimeMillis()) }
            }
        } else {
            val plexSecretsInit = runCatching {
                updateSecretRedactionRegistry(creds, plexCfg)
            }
            plexSecretsInit.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        }

        var plexFailed = false
        var didPlexWork = false
        if (flags.plexEnabled && plexCfg.isConfigured) {
            if (!networkAllowed(prefs)) return Result.retry()
            didPlexWork = true
            val plexPass = runSuspendCatching { runPlexSyncAndSmartDownloads(prefs, db, plexCfg) }
            plexPass.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            plexFailed = plexPass.isFailure || plexPass.getOrDefault(false) == false
            if (isStopped) return Result.retry()
        }

        // Compact WAL and refresh SQLite query planner stats once at end of tick when DB writes occurred.
        if (shouldRunWalMaintenanceAtTickEnd(didIptvWrite = didIptvWrite, didPlexWork = didPlexWork)) {
            DialbirdDatabase.runWalMaintenance(
                db = db,
                truncate = !com.dialbird.app.data.sync.PlaybackActivityGate.isPlaybackActiveNow(),
            )
        }

        val result = resolveWorkerResult(
            summary = summary,
            plexFailed = plexFailed,
            runAttemptCount = runAttemptCount,
        )
        if (result == Result.success() && prefs.contains(PREF_IPTV_PASS_OK_AT_MS)) {
            prefs.edit { remove(PREF_IPTV_PASS_OK_AT_MS) }
        }
        return result
    }

    private suspend fun runPlexSyncAndSmartDownloads(
        prefs: android.content.SharedPreferences,
        db: DialbirdDatabase,
        cfg: PlexConfig,
    ): Boolean {
        val raceToken = resolvePlexSyncToken(cfg)
        if (raceToken.isBlank()) return true
        val plexClient = PlexClient()
        val racer = PlexEndpointRacer(plexClient = plexClient)
        val winner = racer.raceBestEndpoint(config = cfg) ?: return false
        val model = Build.MODEL.orEmpty().trim()
        val deviceName = if (model.isNotEmpty()) "Dialbird ($model)" else "Dialbird"

        PlexOfflineOutboxSyncer.flushPending(
            db = db,
            plexClient = plexClient,
            config = cfg,
            baseUrl = winner.baseUrl,
            deviceName = deviceName,
            nowEpochMs = { System.currentTimeMillis() },
            shouldContinue = { !isStopped },
        )
        if (isStopped) return false

        val downloadsDir = resolveAppDownloadsDir(applicationContext).absolutePath.toPath()
        val smartManager = PlexSmartDownloadManager(
            db = db,
            plexClient = plexClient,
            downloadsDir = downloadsDir,
            isWifiConnected = { isWifiOrUnmeteredNetwork(applicationContext) },
            maxStorageBytes = readMaxOfflineStorageBytes(applicationContext),
            originalsOnly = true,
        )
        val parentalControls = ParentalControls(applicationContext)
        smartManager.reconcileInterruptedDownloads()
        if (isStopped) return false
        smartManager.evaluateAndSync(
            config = cfg,
            baseUrl = winner.baseUrl,
            routeTier = winner.tier,
            shouldContinue = { !isStopped },
            isItemAllowed = { rule, episodeItem ->
                val profile = runSuspendCatching { db.userProfileDao().getById(rule.profileId) }.getOrNull()
                    ?: return@evaluateAndSync false
                val rules = parentalControls.rules()
                val effRules = ParentalGate.effectiveRules(rules, profile)
                !(effRules.restricted && effRules.lockReplays) &&
                    ParentalGate.allowsVodCategory(episodeItem.librarySectionTitle, effRules, episodeItem.contentRating) &&
                    ProfileController.allowsVodCategory(episodeItem.librarySectionTitle, profile)
            },
        )
        return true
    }

    private data class IptvSyncPassOutcome(
        val summary: SyncSummary,
        val didWriteDb: Boolean,
    )

    private suspend fun runIptvSyncPass(
        prefs: android.content.SharedPreferences,
        db: DialbirdDatabase,
        creds: CredentialStore,
        plexCfg: PlexConfig,
    ): IptvSyncPassOutcome {
        // Auto-migrate any legacy plaintext extra EPG URLs into CredentialStore before syncing (column-only clear, D09).
        var didLegacyMigration = false
        val legacyMigration = runSuspendCatching {
            val legacyExtra = db.extraEpgSourceDao().getAll().filter { it.epgUrl.isNotBlank() }
            if (legacyExtra.isNotEmpty()) {
                didLegacyMigration = true
                creds.setExtraEpgUrlsBatch(legacyExtra.associate { it.id to it.epgUrl.trim() })
                for (item in legacyExtra) {
                    db.extraEpgSourceDao().clearLegacyUrl(item.id)
                }
            }
            updateSecretRedactionRegistry(creds, plexCfg)
        }
        legacyMigration.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        if (isStopped) return IptvSyncPassOutcome(SyncSummary(0, 0, 0, 0, emptyList()), didLegacyMigration)
        val defaultUa = prefs.getString("default_user_agent", StreamUrlResolver.DEFAULT_USER_AGENT)
            ?: StreamUrlResolver.DEFAULT_USER_AGENT
        val scope = BackgroundSyncScope.fromString(prefs.getString(PREF_BG_SYNC_SCOPE, null))
        val repo = SyncRepository(
            db = db,
            secretProvider = creds,
            contentResolver = applicationContext.contentResolver,
            context = applicationContext,
        )
        val flags = readModuleFlags(prefs)
        // P25: Check per-source staleness before downloading playlists/EPG so sources that were
        // recently synced in the foreground are not redundantly re-downloaded on WorkManager tick.
        val enabledPlaylists = db.playlistSourceDao().getEnabled()
        val enabledExtraEpgs = db.extraEpgSourceDao().getEnabled()
        val intervalHours = BackgroundSyncPolicy.clampIntervalHours(
            prefs.getInt("epg_refresh_hours", BackgroundSyncPolicy.DEFAULT_INTERVAL_HOURS),
        )
        val healthBySourceId = runCatching {
            GuideHealthStore(applicationContext).snapshot()
        }.getOrDefault(emptyMap())
        val duePlan = LaunchSyncPolicy.planDueSources(
            enabled = enabledPlaylists,
            extraEnabled = enabledExtraEpgs,
            nowSec = System.currentTimeMillis() / 1000L,
            intervalHours = intervalHours,
            scope = scope,
            healthBySourceId = healthBySourceId,
            toleranceFraction = BG_SYNC_STALENESS_TOLERANCE_FRACTION,
        )
        val duePlaylistIds = duePlan.duePlaylistIds
        val dueExtraEpgIds = duePlan.dueExtraEpgIds
        val primary = if (duePlan.action == LaunchSyncAction.NONE || (duePlaylistIds != null && duePlaylistIds.isEmpty())) {
            SyncSummary(0, 0, 0, 0, emptyList())
        } else {
            when (duePlan.action) {
                LaunchSyncAction.NONE -> SyncSummary(0, 0, 0, 0, emptyList())
                LaunchSyncAction.EPG_ONLY -> repo.syncEpgOnlyEnabledSources(
                    globalDefaultUserAgent = defaultUa,
                    onlySourceIds = duePlaylistIds,
                    runWalMaintenance = false,
                )
                LaunchSyncAction.FULL_SYNC -> {
                    val marketPrefs = if (flags.sportsEnabled) {
                        val bundle = SportsConfigLoader(applicationContext).loadBundledConfig()
                        val selectedMetros = prefs.getStringSet("selected_metros", emptySet()) ?: emptySet()
                        val selectedRegions = prefs.getStringSet("selected_regions", emptySet()) ?: emptySet()
                        UserMarketPrefs(
                            primaryMetroKeys = selectedMetros,
                            enabledRegions = selectedRegions,
                            allMetros = bundle.regions,
                        )
                    } else {
                        UserMarketPrefs()
                    }
                    repo.syncAllEnabledSources(
                        globalDefaultUserAgent = defaultUa,
                        marketPrefs = marketPrefs,
                        onlySourceIds = duePlaylistIds,
                        runWalMaintenance = false,
                    )
                }
            }
        }
        val guideOnly = duePlan.guideOnlyPlaylistIds
        val summary = if (!isStopped && duePlan.action == LaunchSyncAction.FULL_SYNC && guideOnly.isNotEmpty()) {
            val guide = repo.syncEpgOnlyEnabledSources(
                globalDefaultUserAgent = defaultUa,
                onlySourceIds = guideOnly,
                runWalMaintenance = false,
            )
            primary.copy(
                syncedSources = primary.syncedSources + guide.syncedSources,
                failedSources = primary.failedSources + guide.failedSources,
                errorMessages = primary.errorMessages + guide.errorMessages,
            )
        } else primary
        if (isStopped) return IptvSyncPassOutcome(summary, didLegacyMigration || summary.syncedSources > 0 || summary.failedSources > 0)
        // Also refresh due extra standalone XMLTV feeds during periodic background sync (D-L7, P25).
        val dueFeeds = enabledExtraEpgs.filter { dueExtraEpgIds == null || it.id in dueExtraEpgIds }
        var extraSuccessCount = 0
        var extraEpgDbUpdated = false
        if (duePlan.action != LaunchSyncAction.NONE && (dueExtraEpgIds == null || dueExtraEpgIds.isNotEmpty())) {
            val extraEpgRefresh = runSuspendCatching {
                val extraSources = dueFeeds
                if (extraSources.isNotEmpty()) {
                    val extraById = extraSources.associateBy { it.id }
                    val inputs = extraSources.mapNotNull { src ->
                        val url = creds.getExtraEpgUrl(src.id).ifBlank { src.epgUrl }.trim()
                        if (url.isBlank()) null else ExtraEpgInput(src.id, src.name, url, src.etag)
                    }
                    val results = repo.syncExtraEpgSources(
                        inputs,
                        globalDefaultUserAgent = defaultUa,
                        runWalMaintenance = false,
                    )
                    val nowSec = System.currentTimeMillis() / 1000L
                    for (r in results) {
                        val prev = extraById[r.id]
                        val succeeded = r.error.isNullOrBlank()
                        extraEpgDbUpdated = true
                        if (prev != null) repo.recordExtraEpgOutcome(r.id, prev.name, nowSec, r.error)
                        db.extraEpgSourceDao().updateSyncMeta(
                            id = r.id,
                            etag = r.etag,
                            lastSyncEpochSec = if (succeeded) nowSec else (prev?.lastSyncEpochSec ?: 0L),
                            programCount = if (succeeded) r.programCount else (prev?.programCount ?: 0),
                            lastError = r.error,
                        )
                        if (succeeded) extraSuccessCount++
                    }
                }
            }
            extraEpgRefresh.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        }
        if (isStopped) {
            return IptvSyncPassOutcome(
                summary = summary,
                didWriteDb = didLegacyMigration || summary.syncedSources > 0 || summary.failedSources > 0 || extraEpgDbUpdated,
            )
        }

        // Load catalog metadata once and share across Auto-DVR evaluation and StartupCatalogCache rebuild.
        val rawParentRules = ParentalControls(applicationContext).rules()
        val savedProfileId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: UserProfileEntity.DEFAULT_ID
        val allProfiles = db.userProfileDao().getAll()
        val activeProfile = allProfiles.firstOrNull { it.id == savedProfileId }
            ?: db.userProfileDao().getById(savedProfileId)
            ?: allProfiles.firstOrNull { it.id == UserProfileEntity.DEFAULT_ID }
            ?: db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)
        val sharedParentRules = activeProfile?.let { ParentalGate.effectiveRules(rawParentRules, it) } ?: rawParentRules
        // Evaluate household Auto-DVR rules against their owning (primary/adult) profile rather than
        // whichever transient UI profile (e.g. a Kids profile) happened to be active before sleep (APP-P1-5).
        val autoDvrOwnerProfile = resolveAutoDvrOwnerProfile(allProfiles, activeProfile)
        val autoDvrParentRules = autoDvrOwnerProfile?.let { ParentalGate.effectiveRules(rawParentRules, it) } ?: rawParentRules
        var cachedAllSources: List<PlaylistSourceEntity>? = null
        var cachedChannels: List<ChannelEntity>? = null
        var cachedChannelPrefs: Map<String, com.dialbird.app.data.db.ChannelPrefEntity>? = null
        var cachedAvailableGuideIds: Set<String>? = null
        var cachedEffectiveGuideIds: Map<String, String>? = null
        var autoDvrScheduled = false

        // Evaluate enabled Auto-DVR rules (and autoRecord Follow Program rules, H13) against newly refreshed EPG programs in background only when DVR is enabled.
        if (flags.dvrEnabled && autoDvrOwnerProfile != null) {
            val autoDvrPass = runSuspendCatching {
                val followAutoRecordRules = com.dialbird.app.data.config.UxPreferencesStore
                    .readFollowedProgrammes(
                        prefs = com.dialbird.app.data.config.AndroidSharedPreferencesStore(prefs),
                        profileId = autoDvrOwnerProfile.id,
                        includeDeleted = false,
                    )
                    .filter { it.autoRecord && it.titleQuery.isNotBlank() }
                    .map { r ->
                        com.dialbird.app.data.db.AutoDvrRuleEntity(
                            id = "follow_${r.id}",
                            label = r.titleQuery.trim().take(80),
                            ruleType = com.dialbird.app.recording.AutoDvrRuleTypes.KEYWORD,
                            matchQuery = r.titleQuery.trim().take(120),
                            prePaddingMinutes = prefs.getInt("dvr_pre_padding_min", 0),
                            postPaddingMinutes = prefs.getInt("dvr_post_padding_min", 15),
                            channelId = r.channelId?.trim()?.takeIf { it.isNotEmpty() },
                            enabled = true,
                        )
                    }
                val persistedRules = db.autoDvrRuleDao().getEnabled()
                val autoDvrRules = persistedRules + followAutoRecordRules
                if (autoDvrRules.isNotEmpty()) {
                    val nowSec = System.currentTimeMillis() / 1000L
                    val allSources = db.playlistSourceDao().getAll().also { cachedAllSources = it }
                    val allSourcesById = allSources.associateBy { it.id }
                    val enabledSources = allSources.filter { it.enabled }
                    val sourcesById = enabledSources.associateBy { it.id }
                    val channels = db.readChannelCatalog().also { cachedChannels = it }
                    runCatching { db.recordingDao().pruneExpiredDismissed(nowSec * 1000L - 86_400_000L) }
                    val existingRecordings = db.recordingDao().getAllIncludingDismissed()
                    val channelPrefs = db.channelPrefDao().getAll().associateBy { it.channelId }.also { cachedChannelPrefs = it }
                    val availableGuideIds = db.epgProgramDao().getActiveDistinctTvgIds(nowSec - 1800L)
                        .toHashSet()
                        .also { cachedAvailableGuideIds = it }
                    val autoDvrBlockedGuideIds = if (!autoDvrParentRules.restricted) {
                        emptySet()
                    } else {
                        val allowedIds = HashSet<String>()
                        val blockedIds = HashSet<String>()
                        for (ch in channels) {
                            val own = ch.tvgIdLower
                            if (own.isBlank() || own.startsWith("dialbird-name:")) continue
                            val customGrp = channelPrefs[ch.channelId]?.customGroup
                            if (ParentalGate.allowsChannel(ch, autoDvrParentRules, customGrp)) {
                                allowedIds.add(own)
                            } else {
                                blockedIds.add(own)
                            }
                        }
                        blockedIds - allowedIds
                    }
                    val autoDvrEffectiveGuideIds = com.dialbird.app.data.mapping.EffectiveGuideIdResolver.resolveAll(
                        channels = channels,
                        channelPrefs = channelPrefs,
                        availableTvgIds = availableGuideIds,
                        sourceTypeById = enabledSources.associate { it.id to it.sourceType },
                        parentRules = autoDvrParentRules,
                        blockedGuideIds = autoDvrBlockedGuideIds,
                    )
                    if (!sharedParentRules.enabled && autoDvrParentRules == sharedParentRules) {
                        cachedEffectiveGuideIds = autoDvrEffectiveGuideIds
                    }
                    val maxSrcOff = sourcesById.values.maxOfOrNull {
                        kotlin.math.abs(it.epgOffsetMinutes.toLong()).coerceAtMost(24L * 60L)
                    } ?: 0L
                    val maxChOff = (channelPrefs.values.maxOfOrNull {
                        kotlin.math.abs(it.epgOffsetMinutes.toLong()).coerceAtMost(24L * 60L)
                    } ?: 0L) + (channels.maxOfOrNull { kotlin.math.abs(it.tvgShiftMinutes.toLong()) } ?: 0L)
                    val padSec = (maxSrcOff + maxChOff).coerceAtMost(24L * 60L) * 60L
                    val windowEndSec = nowSec + AutoDvrRuleEvaluator.MAX_BOOKING_LEAD_SEC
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
                        effectiveGuideIds = autoDvrEffectiveGuideIds,
                    )
                    val evalResult = AutoDvrRuleEvaluator.evaluateAndSchedule(
                        guideDb = db,
                        persistedRules = persistedRules.toSet(),
                        context = applicationContext,
                        rules = autoDvrRules,
                        upcomingPrograms = shiftedPrograms,
                        channels = channels,
                        existingRecordings = existingRecordings,
                        nowSec = nowSec,
                        maxPerRule = 5,
                        channelPrefs = channelPrefs,
                        parentAllows = { ch ->
                            val customGrp = channelPrefs[ch.channelId]?.customGroup
                            val source = allSourcesById[ch.sourceId]
                            source?.enabled == true &&
                                ParentalGate.allowsChannel(ch, autoDvrParentRules, customGrp) &&
                                ProfileController.allowsChannel(ch, autoDvrOwnerProfile, customGrp, source.sourceType)
                        },
                        parentAllowsProgram = { _, prog ->
                            ParentalGate.allowsEpgProgramRating(prog.contentRating, autoDvrParentRules)
                        },
                        teamAliasesByQuery = teamAliases,
                        winningSourceByChannelId = winningSourceByCh,
                        // Worker context: never start a foreground service directly (Android 12+ FGS limits).
                        startMode = com.dialbird.app.recording.RecordingStartMode.BACKGROUND,
                        effectiveGuideIds = autoDvrEffectiveGuideIds,
                        retimeFn = { decision ->
                            when (
                                val outcome = com.dialbird.app.recording.RecordingScheduler.retimeScheduledRecording(
                                    context = applicationContext,
                                    recordingId = decision.recordingId,
                                    newStartMs = decision.newStartMs,
                                    newEndMs = decision.newEndMs,
                                    newTitle = decision.newTitle,
                                    programUid = decision.programUid,
                                    startMode = com.dialbird.app.recording.RecordingStartMode.BACKGROUND,
                                )
                            ) {
                                is com.dialbird.app.recording.RecordingScheduler.RetimeOutcome.Retimed,
                                is com.dialbird.app.recording.RecordingScheduler.RetimeOutcome.StartedNow,
                                is com.dialbird.app.recording.RecordingScheduler.RetimeOutcome.Skipped,
                                -> Unit
                                is com.dialbird.app.recording.RecordingScheduler.RetimeOutcome.AlarmFailed -> {
                                    throw IllegalStateException(
                                        "Background Auto-DVR retime alarm failed for ${decision.recordingId}: ${outcome.reason}",
                                    )
                                }
                            }
                        },
                    )
                    // The evaluator isolates individual booking failures. Do not checkpoint
                    // a partial pass. The next attempt excludes rows already committed.
                    check(evalResult.failedCount == 0) { "Auto-DVR submission failed" }
                    if (evalResult.scheduledCount > 0 || evalResult.retimedCount > 0) autoDvrScheduled = true
                }
            }
            autoDvrPass.getOrThrow()
        }
        val didWriteDb = didLegacyMigration ||
            summary.syncedSources > 0 ||
            summary.failedSources > 0 ||
            extraEpgDbUpdated ||
            autoDvrScheduled
        if (isStopped) return IptvSyncPassOutcome(summary, didWriteDb)

        // Keep the fast-startup playlist/channel + EPG summary cache warm after background syncs,
        // skipping full 150k-channel DB rebuilds on no-op ticks when the cached snapshot is still fresh (`R6`).
        val didSyncAnyData = summary.syncedSources > 0 || extraSuccessCount > 0
        val startupCacheRefresh = runSuspendCatching {
            val profileCacheDisallowed = activeProfile == null || (
                activeProfile.isKidsProfile ||
                    !activeProfile.allowedGroupsJson.isNullOrBlank() ||
                    !activeProfile.countryFilterJson.isNullOrBlank() ||
                    !com.dialbird.app.data.mapping.ChannelGrouping.read(
                        com.dialbird.app.data.config.AndroidSharedPreferencesStore(prefs),
                        activeProfile.id,
                    ).isEmpty
                )
            if (sharedParentRules.enabled || profileCacheDisallowed || !StartupCatalogCache.isEnabled(applicationContext)) {
                StartupCatalogCache.clear(applicationContext)
            } else {
                val activeProfileId = activeProfile.id
                val nowSec = System.currentTimeMillis() / 1000L
                val existingSnapshot = if (!didSyncAnyData) StartupCatalogCache.read(applicationContext) else null
                if (shouldRebuildStartupCache(
                        didSyncAnyData = didSyncAnyData,
                        existingSnapshot = existingSnapshot,
                        activeProfileId = activeProfileId,
                        nowEpochSec = nowSec,
                    )
                ) {
                    val sources = cachedAllSources ?: db.playlistSourceDao().getAll()
                    val enabledSources = sources.filter { it.enabled }
                    val groupPrefs = db.groupPrefDao().getAll().associateBy { it.groupKey }
                    val hiddenGroups = groupPrefs.values.filter { it.hidden }.map { it.groupKey }.toSet()
                    val channelPrefs = cachedChannelPrefs ?: db.channelPrefDao().getAll().associateBy { it.channelId }
                    val rawChannels = cachedChannels ?: db.readChannelCatalog()
                    val favoriteIds = db.favoriteDao().getAll(activeProfileId).map { it.channelId }
                    val recentIds = db.recentChannelDao().getRecents(40, activeProfileId).map { it.channelId }
                    val allowedCountries = com.dialbird.app.data.mapping.CountryChannelFilter.normalizeAllowedSet(
                        prefs.getStringSet("allowed_countries", emptySet()).orEmpty()
                    )
                    val includeUntagged = prefs.getBoolean("country_filter_include_untagged", true)
                    val filterMode = CountryFilterMode.fromString(
                        prefs.getString("country_filter_mode", CountryFilterMode.INCLUDE_ONLY.name),
                    )
                    val titleOptEnabled = prefs.getBoolean("title_optimizer_enabled", com.dialbird.app.data.mapping.TitleOptimizer.DEFAULT_ENABLED)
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
                        sourcePriorityById = sources.associate { it.id to it.priority },
                        favoriteChannelIds = favoriteIds.toSet(),
                    )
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
                    val availableGuideIds = cachedAvailableGuideIds
                        ?: db.epgProgramDao().getActiveDistinctTvgIds(nowSec - 1800L).toHashSet()
                    val effGuideIds = cachedEffectiveGuideIds
                        ?: com.dialbird.app.data.mapping.EffectiveGuideIdResolver.resolveAll(
                            channels = rawChannels,
                            channelPrefs = channelPrefs,
                            availableTvgIds = availableGuideIds,
                            sourceTypeById = enabledSources.associate { it.id to it.sourceType },
                        )
                    val tvgIds = topForEpg.mapNotNull { ch ->
                        (channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
                            ?: effGuideIds[ch.channelId]?.takeIf { it.isNotEmpty() }
                            ?: ch.tvgIdLower.takeIf { it.isNotEmpty() })
                    }.distinct()
                    val epgMap = if (tvgIds.isNotEmpty()) {
                        val maxSrcOff = enabledSources.maxOfOrNull { kotlin.math.abs(it.epgOffsetMinutes) } ?: 0
                        val maxChOff = (channelPrefs.values.maxOfOrNull { kotlin.math.abs(it.epgOffsetMinutes) } ?: 0) +
                            (topForEpg.maxOfOrNull { kotlin.math.abs(it.tvgShiftMinutes) } ?: 0)
                        val offsetPadSec = (maxSrcOff + maxChOff).coerceAtMost(24 * 60) * 60L
                        val progs = db.epgProgramDao().getSlimProgramsForTvgsInWindow(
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
                            effectiveGuideIds = effGuideIds,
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
                        profileId = activeProfileId,
                    )
                    StartupCatalogCache.save(applicationContext, snapshot)
                }
            }
        }
        startupCacheRefresh.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val due = if (duePlan.action == LaunchSyncAction.NONE) 0 else dueFeeds.size
        return IptvSyncPassOutcome(withStandaloneOutcomes(summary, due, extraSuccessCount), didWriteDb)
    }

    private fun networkAllowed(prefs: android.content.SharedPreferences): Boolean =
        prefs.getBoolean("sync_on_metered", false) || runCatching {
            applicationContext.getSystemService(android.net.ConnectivityManager::class.java)?.isActiveNetworkMetered == false
        }.getOrDefault(false)

    companion object {
        internal fun withStandaloneOutcomes(base: SyncSummary, due: Int, succeeded: Int): SyncSummary =
            base.copy(
                syncedSources = base.syncedSources + succeeded,
                failedSources = base.failedSources + (due - succeeded).coerceAtLeast(0),
            )

        private const val WORK_NAME = "dialbird_periodic_sync"
        private const val WORK_NAME_DEFERRED = "dialbird_periodic_sync_deferred"
        internal const val PREF_BG_SYNC_DEFER_COUNT = "bg_sync_defer_count"
        internal const val PREF_BG_SYNC_DEFER_SINCE_MS = "bg_sync_defer_since_ms"
        internal const val PREF_IPTV_PASS_OK_AT_MS = "bg_sync_iptv_pass_ok_at_ms"
        internal const val IPTV_RETRY_SKIP_WINDOW_MS = 30L * 60_000L
        internal const val BG_SYNC_STALENESS_TOLERANCE_FRACTION = 0.75
        internal const val MAX_BG_SYNC_DEFERRALS = 8
        internal const val MAX_BG_SYNC_DEFER_WINDOW_MS = 2L * 60L * 60L * 1_000L
        internal const val DEFERRED_SYNC_DELAY_MINUTES = 15L
        internal const val RETRY_BACKOFF_MINUTES = 5L
        internal const val STARTUP_CACHE_NOOP_FRESH_SEC = 2L * 3600L

        /** `R6`: Skip rebuilding StartupCatalogCache on no-op ticks when the cached snapshot is fresh for the active profile. */
        internal fun shouldRebuildStartupCache(
            didSyncAnyData: Boolean,
            existingSnapshot: StartupCatalogSnapshot?,
            activeProfileId: String,
            nowEpochSec: Long,
            maxFreshAgeSec: Long = STARTUP_CACHE_NOOP_FRESH_SEC,
        ): Boolean {
            if (didSyncAnyData || existingSnapshot == null) return true
            if (existingSnapshot.profileId != activeProfileId) return true
            if (existingSnapshot.savedAtEpochSec <= 0L) return true
            val ageSec = nowEpochSec - existingSnapshot.savedAtEpochSec
            if (ageSec < 0L || ageSec >= maxFreshAgeSec) return true
            if (existingSnapshot.guideSummaries.isNotEmpty() &&
                existingSnapshot.guideSummaries.values.none { list -> list.any { it.endEpochSec > nowEpochSec } }
            ) {
                return true
            }
            return false
        }

        /** `R6`: Only run end-of-tick WAL maintenance when the worker actually performed DB writes. */
        internal fun shouldRunWalMaintenanceAtTickEnd(
            didIptvWrite: Boolean,
            didPlexWork: Boolean,
        ): Boolean = didIptvWrite || didPlexWork

        /** `M190`: Skip re-downloading IPTV sources on WorkManager retry when IPTV already succeeded in this retry window. */
        internal fun shouldSkipIptvPassOnRetry(
            runAttemptCount: Int,
            lastIptvSuccessMs: Long,
            nowMs: Long,
        ): Boolean {
            if (runAttemptCount <= 0 || lastIptvSuccessMs <= 0L) return false
            val elapsedMs = nowMs - lastIptvSuccessMs
            return elapsedMs in 0L until IPTV_RETRY_SKIP_WINDOW_MS
        }

        internal fun shouldDeferBackgroundSync(
            isPlaybackActiveOrRecent: Boolean,
            hasActiveLocalRecording: Boolean,
            deferCount: Int,
            firstDeferredAtMs: Long,
            nowMs: Long,
        ): Boolean {
            if (!isPlaybackActiveOrRecent && !hasActiveLocalRecording) return false
            if (deferCount >= MAX_BG_SYNC_DEFERRALS) return false
            if (firstDeferredAtMs > 0L && (nowMs - firstDeferredAtMs) >= MAX_BG_SYNC_DEFER_WINDOW_MS) return false
            return true
        }

        internal fun enqueueDeferredSync(context: Context, allowMetered: Boolean) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (allowMetered) NetworkType.CONNECTED else NetworkType.UNMETERED)
                .build()
            val deferredReq = androidx.work.OneTimeWorkRequestBuilder<PeriodicSyncWorker>()
                .setInitialDelay(DEFERRED_SYNC_DELAY_MINUTES, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_NAME_DEFERRED,
                androidx.work.ExistingWorkPolicy.REPLACE,
                deferredReq,
            )
        }
        private val workerJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        const val PREF_BG_SYNC_ENABLED = "bg_sync_enabled"
        const val PREF_BG_SYNC_SCOPE = "bg_sync_scope"
        const val PREF_MODULE_IPTV_LIVE = ModulePreferenceKeys.PREF_MODULE_IPTV_LIVE
        const val PREF_MODULE_SPORTS = ModulePreferenceKeys.PREF_MODULE_SPORTS
        const val PREF_MODULE_DVR = ModulePreferenceKeys.PREF_MODULE_DVR
        const val PREF_MODULE_PLEX = ModulePreferenceKeys.PREF_MODULE_PLEX
        const val PREF_MODULE_JELLYFIN = ModulePreferenceKeys.PREF_MODULE_JELLYFIN

        internal fun updateSecretRedactionRegistry(
            provider: com.dialbird.app.data.config.SourceSecretProvider,
            plexConfig: PlexConfig,
        ) = StreamUrlResolver.refreshConfiguredSecrets(provider, plexConfig)

        internal fun resolvePlexSyncToken(cfg: PlexConfig): String {
            if (cfg.homeSessionLocked) return ""
            return cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
        }

        internal fun resolveAutoDvrOwnerProfile(
            allProfiles: List<UserProfileEntity>,
            fallbackProfile: UserProfileEntity?,
        ): UserProfileEntity? = AutoDvrRuleEvaluator.resolveAutoDvrOwnerProfile(allProfiles, fallbackProfile)

        internal fun resolveWorkerResult(
            summary: SyncSummary?,
            plexFailed: Boolean,
            runAttemptCount: Int,
        ): Result = when {
            summary == null && !plexFailed -> Result.success()
            summary == null && plexFailed -> if (runAttemptCount < 3) Result.retry() else Result.failure()
            summary != null && (summary.syncedSources > 0 || summary.failedSources == 0) && !plexFailed -> Result.success()
            summary != null && (summary.syncedSources > 0 || summary.failedSources == 0) && plexFailed ->
                if (runAttemptCount < 3) Result.retry() else Result.failure()
            runAttemptCount < 3 -> Result.retry()
            else -> Result.failure()
        }

        internal fun readModuleFlags(prefs: android.content.SharedPreferences): WorkerModuleFlags {
            val decoded = prefs.getString(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON, null)
                ?.takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { workerJson.decodeFromString<EnabledAppModules>(raw) }.getOrNull() }
            val iptvLive = if (prefs.contains(PREF_MODULE_IPTV_LIVE)) {
                prefs.getBoolean(PREF_MODULE_IPTV_LIVE, true)
            } else {
                decoded?.iptvLive ?: true
            }
            val sportsEnabled = iptvLive && if (prefs.contains(PREF_MODULE_SPORTS)) {
                prefs.getBoolean(PREF_MODULE_SPORTS, true)
            } else {
                decoded?.effectiveSports ?: true
            }
            val dvrEnabled = iptvLive && if (prefs.contains(PREF_MODULE_DVR)) {
                prefs.getBoolean(PREF_MODULE_DVR, true)
            } else {
                decoded?.effectiveDvr ?: true
            }
            val plexEnabled = if (prefs.contains(PREF_MODULE_PLEX)) {
                prefs.getBoolean(PREF_MODULE_PLEX, false)
            } else {
                decoded?.plex ?: false
            }
            val jellyfinEnabled = if (prefs.contains(PREF_MODULE_JELLYFIN)) {
                prefs.getBoolean(PREF_MODULE_JELLYFIN, false)
            } else {
                decoded?.jellyfin ?: false
            }
            return WorkerModuleFlags(
                iptvLive = iptvLive,
                sportsEnabled = sportsEnabled,
                dvrEnabled = dvrEnabled,
                plexEnabled = plexEnabled,
                jellyfinEnabled = jellyfinEnabled,
            )
        }

        fun cancel(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_NAME)
            wm.cancelUniqueWork(WORK_NAME_DEFERRED)
        }

        fun schedule(
            context: Context,
            intervalHours: Int,
            enabled: Boolean = true,
            allowMetered: Boolean? = null,
            forceUpdate: Boolean = true,
        ) {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
            if (!enabled || !readModuleFlags(prefs).hasAnySyncableModule) {
                cancel(appCtx)
                return
            }
            val hours = BackgroundSyncPolicy.clampIntervalHours(intervalHours).toLong()
            val metered = allowMetered ?: prefs.getBoolean("sync_on_metered", false)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (metered) NetworkType.CONNECTED else NetworkType.UNMETERED)
                .build()
            val req = PeriodicWorkRequestBuilder<PeriodicSyncWorker>(hours, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, RETRY_BACKOFF_MINUTES, TimeUnit.MINUTES)
                .build()
            if (forceUpdate && prefs.getInt(PREF_BG_SYNC_DEFER_COUNT, 0) > 0) {
                enqueueDeferredSync(appCtx, allowMetered = metered)
            }
            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                WORK_NAME,
                if (forceUpdate) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
                req,
            )
        }
    }
}
