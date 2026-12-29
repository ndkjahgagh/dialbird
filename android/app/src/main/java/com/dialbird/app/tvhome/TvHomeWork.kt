package com.dialbird.app.tvhome

import android.content.Context
import android.os.Build
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CancellationException

/**
 * Expedited WorkManager worker executing Android TV Home broadcast jobs (`INITIALIZE_PROGRAMS`,
 * Watch Next / Preview dismissal updates, and live sports card expiry pruning) off the
 * `BroadcastReceiver` 10-second ANR window (`P0-12`).
 */
class TvHomeSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val op = inputData.getString(KEY_OP).orEmpty()
        return try {
            when (op) {
                OP_INITIALIZE_PROGRAMS -> handleInitializePrograms(applicationContext)
                OP_WATCH_NEXT_DISABLED -> {
                    val programId = inputData.getLong(KEY_WATCH_NEXT_PROGRAM_ID, -1L)
                    if (programId > 0L) {
                        TvHomeChannelPublisher.handleWatchNextBrowsableDisabled(applicationContext, programId)
                    }
                }
                OP_PREVIEW_DISABLED -> {
                    val programId = inputData.getLong(KEY_PREVIEW_PROGRAM_ID, -1L)
                    if (programId > 0L) {
                        TvHomeChannelPublisher.handlePreviewProgramBrowsableDisabled(applicationContext, programId)
                    }
                }
                OP_PREVIEW_ADDED_TO_WATCH_NEXT -> {
                    val previewProgramId = inputData.getLong(KEY_PREVIEW_PROGRAM_ID, -1L)
                    val watchNextProgramId = inputData.getLong(KEY_WATCH_NEXT_PROGRAM_ID, -1L)
                    if (previewProgramId > 0L || watchNextProgramId > 0L) {
                        TvHomeChannelPublisher.handlePreviewProgramAddedToWatchNext(
                            context = applicationContext,
                            previewProgramId = previewProgramId,
                            watchNextProgramId = watchNextProgramId,
                        )
                    }
                }
                OP_PRUNE_EXPIRED_LIVE -> {
                    val isRearm = inputData.getBoolean(KEY_IS_REARM, false)
                    handleLiveExpiry(applicationContext, isRearm)
                }
                else -> return Result.failure()
            }
            Result.success()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            if (shouldRetryFailure(runAttemptCount, failure)) Result.retry() else Result.failure()
        }
    }

    companion object {
        internal const val CHANNEL_QUERY_CHUNK_SIZE = 500
        private const val KEY_OP = "tvhome_op"
        private const val KEY_WATCH_NEXT_PROGRAM_ID = "tvhome_wn_id"
        private const val KEY_PREVIEW_PROGRAM_ID = "tvhome_pv_id"
        private const val KEY_IS_REARM = "tvhome_is_rearm"

        internal const val OP_INITIALIZE_PROGRAMS = "initialize_programs"
        internal const val OP_WATCH_NEXT_DISABLED = "watch_next_disabled"
        internal const val OP_PREVIEW_DISABLED = "preview_disabled"
        internal const val OP_PREVIEW_ADDED_TO_WATCH_NEXT = "preview_added_to_watch_next"
        internal const val OP_PRUNE_EXPIRED_LIVE = "prune_expired_live"

        internal const val WORK_INIT_PROGRAMS = "dialbird_tvhome_init_programs"
        internal const val WORK_LIVE_EXPIRY = "dialbird_tvhome_live_expiry"

        // A provider or database may still be unavailable at boot. Retry twice, with
        // WorkManager's backoff, and leave persistent or invalid requests visibly failed.
        internal fun shouldRetryFailure(attempt: Int, failure: Exception): Boolean =
            attempt < 2 && failure !is SecurityException && failure !is IllegalArgumentException &&
                failure !is CancellationException

        internal fun shouldUseExpeditedWork(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
            sdkInt >= Build.VERSION_CODES.S

        internal fun enqueueAction(
            context: Context,
            action: String,
            previewProgramId: Long = -1L,
            watchNextProgramId: Long = -1L,
        ): Boolean {
            val (op, uniqueName, policy) = when (action) {
                TvContractCompat.ACTION_INITIALIZE_PROGRAMS -> Triple(
                    OP_INITIALIZE_PROGRAMS,
                    WORK_INIT_PROGRAMS,
                    ExistingWorkPolicy.KEEP,
                )
                TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED -> Triple(
                    OP_WATCH_NEXT_DISABLED,
                    "dialbird_tvhome_wn_dis_$watchNextProgramId",
                    ExistingWorkPolicy.REPLACE,
                )
                TvContractCompat.ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED -> Triple(
                    OP_PREVIEW_DISABLED,
                    "dialbird_tvhome_pv_dis_$previewProgramId",
                    ExistingWorkPolicy.REPLACE,
                )
                TvContractCompat.ACTION_PREVIEW_PROGRAM_ADDED_TO_WATCH_NEXT -> Triple(
                    OP_PREVIEW_ADDED_TO_WATCH_NEXT,
                    "dialbird_tvhome_pv_add_${previewProgramId}_$watchNextProgramId",
                    ExistingWorkPolicy.REPLACE,
                )
                else -> return false
            }
            val data = Data.Builder()
                .putString(KEY_OP, op)
                .putLong(KEY_PREVIEW_PROGRAM_ID, previewProgramId)
                .putLong(KEY_WATCH_NEXT_PROGRAM_ID, watchNextProgramId)
                .build()
            val req = OneTimeWorkRequestBuilder<TvHomeSyncWorker>()
                .setInputData(data)
                .apply {
                    if (shouldUseExpeditedWork()) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                }
                .build()
            return runCatching {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(uniqueName, policy, req)
                true
            }.getOrDefault(false)
        }

        internal fun enqueueLiveExpiry(context: Context, isRearm: Boolean): Boolean {
            val data = Data.Builder()
                .putString(KEY_OP, OP_PRUNE_EXPIRED_LIVE)
                .putBoolean(KEY_IS_REARM, isRearm)
                .build()
            val req = OneTimeWorkRequestBuilder<TvHomeSyncWorker>()
                .setInputData(data)
                .apply {
                    if (shouldUseExpeditedWork()) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                }
                .build()
            return runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(WORK_LIVE_EXPIRY, ExistingWorkPolicy.REPLACE, req)
                true
            }.getOrDefault(false)
        }

        /**
         * Chunks `IN (:ids)` channel queries into batches of <= 500 to avoid Android 10 (API 29)
         * SQLite's `SQLITE_MAX_VARIABLE_NUMBER = 999` crash (`P0-12`).
         */
        internal suspend fun fetchChannelsByIdsChunked(
            ids: List<String>,
            chunkSize: Int = CHANNEL_QUERY_CHUNK_SIZE,
            fetcher: suspend (List<String>) -> List<ChannelEntity>,
        ): Map<String, ChannelEntity> {
            if (ids.isEmpty()) return emptyMap()
            val safeChunkSize = chunkSize.coerceIn(1, 500)
            val result = LinkedHashMap<String, ChannelEntity>(ids.size)
            for (chunk in ids.distinct().chunked(safeChunkSize)) {
                for (row in fetcher(chunk)) {
                    result[row.channelId] = row
                }
            }
            return result
        }

        internal suspend fun handleInitializePrograms(appCtx: Context) {
            val prefs = appCtx.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
            val savedProfileId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: UserProfileEntity.DEFAULT_ID
            if (!PeriodicSyncWorker.readModuleFlags(prefs).iptvLive) {
                TvPreviewChannelPublisher.syncHomeChannel(
                    initializeForProfile = savedProfileId,
                    context = appCtx,
                    favoriteChannels = emptyList(),
                    liveGames = emptyList(),
                    allEnabledChannels = emptyList(),
                    channelPrefs = emptyMap(),
                )
                return
            }
            val db = DialbirdDatabase.getInstance(appCtx)
            val activeProfile = db.userProfileDao().getById(savedProfileId)
            val favIds = if (activeProfile == null) emptyList() else db.favoriteDao().getAllIds(savedProfileId)
            if (activeProfile == null || favIds.isEmpty()) {
                TvPreviewChannelPublisher.syncHomeChannel(
                    initializeForProfile = savedProfileId,
                    context = appCtx,
                    favoriteChannels = emptyList(),
                    liveGames = emptyList(),
                    allEnabledChannels = emptyList(),
                    channelPrefs = emptyMap(),
                    preserveExistingLiveCards = activeProfile != null,
                )
                return
            }
            val sources = db.playlistSourceDao().getEnabled()
            val enabledSourceIds = sources.mapTo(HashSet(sources.size)) { it.id }
            val grouping = ChannelGrouping.read(AndroidSharedPreferencesStore(prefs), savedProfileId)
            val projection = TvHomeFavoriteProjection(favIds, grouping)
            val dao = db.channelDao()
            val candidateIds = if (grouping.isEmpty) favIds else projection.candidateIds(dao.getDedupRowsForEnabledSources())
            // Chunked IN queries prevent SQLITE_MAX_VARIABLE_NUMBER (999) crashes on API 29.
            val fetched = fetchChannelsByIdsChunked(candidateIds) { chunk -> dao.getByIds(chunk) }
            val candidates = candidateIds.mapNotNull { fetched[it]?.takeIf { row -> row.sourceId in enabledSourceIds } }
            val chPrefs = if (candidates.isEmpty()) {
                emptyMap()
            } else {
                db.channelPrefDao().getAll().associateBy { it.channelId }
            }
            val favs = if (candidates.isEmpty()) {
                emptyList()
            } else {
                val groupPrefs = db.groupPrefDao().getAll().associateBy { it.groupKey }
                val allowedCountries = CountryChannelFilter.normalizeAllowedSet(
                    prefs.getStringSet("allowed_countries", emptySet()).orEmpty(),
                )
                val includeUntagged = prefs.getBoolean("country_filter_include_untagged", true)
                val filterMode = CountryFilterMode.fromString(
                    prefs.getString("country_filter_mode", CountryFilterMode.INCLUDE_ONLY.name),
                )
                val globalCountryFilter = CountryFilterConfig(
                    allowedCountries = allowedCountries,
                    includeUntagged = includeUntagged,
                    mode = filterMode,
                )
                val effectiveCountryFilter = ProfileController.effectiveCountryFilter(globalCountryFilter, activeProfile)
                val sourceTypeMap = sources.associate { it.id to it.sourceType }
                val rawRules = ParentalControls(appCtx).rules()
                val effRules = ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(rawRules, activeProfile))
                val permitted = candidates.filter { ch ->
                    val customGrp = chPrefs[ch.channelId]?.customGroup
                    ParentalGate.allowsChannel(ch, effRules, customGrp) &&
                        ProfileController.allowsChannel(
                            channel = ch,
                            profile = activeProfile,
                            customGroup = customGrp,
                            sourceType = sourceTypeMap[ch.sourceId],
                        )
                }
                projection.visibleFavorites(
                    permitted = permitted,
                    sources = sources,
                    groupPrefs = groupPrefs,
                    channelPrefs = chPrefs,
                    countryFilter = effectiveCountryFilter,
                )
            }
            TvPreviewChannelPublisher.syncHomeChannel(
                initializeForProfile = savedProfileId,
                context = appCtx,
                favoriteChannels = favs,
                liveGames = emptyList(),
                allEnabledChannels = favs,
                channelPrefs = chPrefs,
                preserveExistingLiveCards = true,
            )
        }

        internal suspend fun handleLiveExpiry(appCtx: Context, isRearm: Boolean) {
            TvHomeChannelPublisher.pruneExpiredLivePrograms(appCtx)
            if (isRearm) {
                val rekeyed = runCatching { TvHomeChannelPublisher.ensurePosterNamingMigrated(appCtx) }
                    .getOrDefault(false)
                if (rekeyed) {
                    runSuspendCatching {
                        val publishedIds = TvHomeChannelPublisher.queryPublishedChannelIds(appCtx)
                        if (publishedIds.isNotEmpty()) {
                            val dao = DialbirdDatabase.getInstance(appCtx).channelDao()
                            val channels = fetchChannelsByIdsChunked(publishedIds.toList()) { chunk ->
                                dao.getByIds(chunk)
                            }.values.toList()
                            TvHomeChannelPublisher.refreshPublishedPosterArt(appCtx, channels)
                        }
                    }
                }
            }
        }
    }
}
