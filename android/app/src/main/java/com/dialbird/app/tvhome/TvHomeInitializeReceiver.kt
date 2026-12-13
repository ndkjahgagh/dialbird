package com.dialbird.app.tvhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.tvprovider.media.tv.TvContractCompat
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.mapping.ChannelGrouping
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles Android TV launcher `INITIALIZE_PROGRAMS`, Watch Next / Preview dismissal, and
 * Preview-to-Watch-Next broadcasts so Dialbird's Home Preview Channel and Watch Next shelf
 * stay in sync with launcher state without waiting for full UI launch.
 */
class TvHomeInitializeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        val targetPkg = intent.component?.packageName
        if (targetPkg != null && targetPkg != appCtx.packageName) return
        if (!TvHomeChannelPublisher.isTvHomeSupported(appCtx)) return
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val flags = PeriodicSyncWorker.readModuleFlags(prefs)
        if (!flags.iptvLive && !flags.plexEnabled) return
        if (action == TvContractCompat.ACTION_INITIALIZE_PROGRAMS && !flags.iptvLive) {
            if (!prefs.contains(PREF_TV_HOME_CHANNEL_ID)) return
        }
        val watchNextProgramId = intent.getLongExtra(TvContractCompat.EXTRA_WATCH_NEXT_PROGRAM_ID, -1L)
        val previewProgramId = intent.getLongExtra(TvContractCompat.EXTRA_PREVIEW_PROGRAM_ID, -1L)
        when (action) {
            TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED -> if (watchNextProgramId <= 0L) return
            TvContractCompat.ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED -> if (previewProgramId <= 0L) return
            TvContractCompat.ACTION_PREVIEW_PROGRAM_ADDED_TO_WATCH_NEXT -> {
                if (watchNextProgramId <= 0L && previewProgramId <= 0L) return
            }
        }
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                when (action) {
                    TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED -> {
                        TvHomeChannelPublisher.handleWatchNextBrowsableDisabled(appCtx, watchNextProgramId)
                    }
                    TvContractCompat.ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED -> {
                        TvHomeChannelPublisher.handlePreviewProgramBrowsableDisabled(appCtx, previewProgramId)
                    }
                    TvContractCompat.ACTION_PREVIEW_PROGRAM_ADDED_TO_WATCH_NEXT -> {
                        TvHomeChannelPublisher.handlePreviewProgramAddedToWatchNext(
                            context = appCtx,
                            previewProgramId = previewProgramId,
                            watchNextProgramId = watchNextProgramId,
                        )
                    }
                    TvContractCompat.ACTION_INITIALIZE_PROGRAMS -> {
                        handleInitializePrograms(appCtx)
                    }
                }
            } catch (_: Throwable) {
                // Non-fatal: launcher resets on low-RAM sticks may restrict background time.
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handleInitializePrograms(appCtx: Context) {
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!PeriodicSyncWorker.readModuleFlags(prefs).iptvLive) {
            TvHomeChannelPublisher.syncHomeChannel(
                context = appCtx,
                favoriteChannels = emptyList(),
                liveGames = emptyList(),
                allEnabledChannels = emptyList(),
                channelPrefs = emptyMap(),
            )
            return
        }
        val db = DialbirdDatabase.getInstance(appCtx)
        val savedProfileId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: UserProfileEntity.DEFAULT_ID
        val activeProfile = db.userProfileDao().getById(savedProfileId)
            ?: db.userProfileDao().getById(UserProfileEntity.DEFAULT_ID)
        val activeProfileId = activeProfile?.id ?: UserProfileEntity.DEFAULT_ID
        val favIds = db.favoriteDao().getAllIds(activeProfileId)
        if (favIds.isEmpty()) {
            TvHomeChannelPublisher.syncHomeChannel(
                context = appCtx,
                favoriteChannels = emptyList(),
                liveGames = emptyList(),
                allEnabledChannels = emptyList(),
                channelPrefs = emptyMap(),
            )
            return
        }
        val sources = db.playlistSourceDao().getEnabled()
        val enabledSourceIds = sources.mapTo(HashSet(sources.size)) { it.id }
        val grouping = ChannelGrouping.read(AndroidSharedPreferencesStore(prefs), activeProfileId)
        val projection = TvHomeFavoriteProjection(favIds, grouping)
        val dao = db.channelDao()
        val candidateIds = if (grouping.isEmpty) favIds else projection.candidateIds(dao.getDedupRowsForEnabledSources())
        // IN queries do not preserve source priority, which matters for standby promotion.
        val fetched = dao.getByIds(candidateIds).associateBy { it.channelId }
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
            val effectiveCountryFilter = if (activeProfile != null) {
                ProfileController.effectiveCountryFilter(globalCountryFilter, activeProfile)
            } else {
                globalCountryFilter
            }
            val sourceTypeMap = sources.associate { it.id to it.sourceType }
            val rawRules = ParentalControls(appCtx).rules()
            val safeProfile = activeProfile ?: UserProfileEntity(
                id = UserProfileEntity.DEFAULT_ID,
                name = "Restricted",
                isKidsProfile = true,
            )
            val effRules = ParentalGate.forExternalLauncher(ParentalGate.effectiveRules(rawRules, safeProfile))
            val permitted = candidates.filter { ch ->
                val customGrp = chPrefs[ch.channelId]?.customGroup
                ParentalGate.allowsChannel(ch, effRules, customGrp) && (
                    activeProfile == null ||
                        ProfileController.allowsChannel(
                            channel = ch,
                            profile = activeProfile,
                            customGroup = customGrp,
                            sourceType = sourceTypeMap[ch.sourceId],
                        )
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
        TvHomeChannelPublisher.syncHomeChannel(
            context = appCtx,
            favoriteChannels = favs,
            liveGames = emptyList(),
            allEnabledChannels = favs,
            channelPrefs = chPrefs,
        )
    }

    companion object {
        private const val PREFS_NAME = "dialbird_prefs"
        private const val PREF_TV_HOME_CHANNEL_ID = "tv_home_channel_id"
        private val SUPPORTED_ACTIONS = setOf(
            TvContractCompat.ACTION_INITIALIZE_PROGRAMS,
            TvContractCompat.ACTION_WATCH_NEXT_PROGRAM_BROWSABLE_DISABLED,
            TvContractCompat.ACTION_PREVIEW_PROGRAM_BROWSABLE_DISABLED,
            TvContractCompat.ACTION_PREVIEW_PROGRAM_ADDED_TO_WATCH_NEXT,
        )
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
