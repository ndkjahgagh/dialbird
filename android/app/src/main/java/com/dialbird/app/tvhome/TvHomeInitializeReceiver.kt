package com.dialbird.app.tvhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.tvprovider.media.tv.TvContractCompat
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles Android TV launcher `INITIALIZE_PROGRAMS` broadcast (sent on install / launcher reset)
 * so Dialbird's Home Preview Channel publishes automatically without waiting for full UI launch.
 */
class TvHomeInitializeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        if (intent?.action != TvContractCompat.ACTION_INITIALIZE_PROGRAMS) return
        if (!TvHomeChannelPublisher.isTvHomeSupported(appCtx)) return
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                val db = DialbirdDatabase.getInstance(appCtx)
                val sources = db.playlistSourceDao().getAll()
                val allEnabled = db.channelDao().getAllEnabledChannels()
                val chPrefs = db.channelPrefDao().getAll().associateBy { it.channelId }
                val groupPrefs = db.groupPrefDao().getAll().associateBy { it.groupKey }
                val hiddenGroups = groupPrefs.values.filter { it.hidden }.map { it.groupKey }.toSet()
                val prefs = appCtx.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
                val allowedCountries = CountryChannelFilter.normalizeAllowedSet(
                    prefs.getStringSet("allowed_countries", emptySet()).orEmpty(),
                )
                val includeUntagged = prefs.getBoolean("country_filter_include_untagged", true)
                val filterMode = CountryFilterMode.fromString(
                    prefs.getString("country_filter_mode", CountryFilterMode.INCLUDE_ONLY.name),
                )
                val (visibleChannels, _) = CatalogSortPolicy.filterAndSortVisible(
                    allEnabled = allEnabled,
                    hiddenGroups = hiddenGroups,
                    groupPrefs = groupPrefs,
                    channelPrefs = chPrefs,
                    countryFilter = CountryFilterConfig(
                        allowedCountries = allowedCountries,
                        includeUntagged = includeUntagged,
                        mode = filterMode,
                    ),
                    sourceTypeBySourceId = sources.associate { it.id to it.sourceType },
                )
                val favIds = db.favoriteDao().getAllIds().toSet()
                val favs = if (favIds.isEmpty()) emptyList() else visibleChannels.filter { it.channelId in favIds }
                TvHomeChannelPublisher.syncHomeChannel(
                    context = appCtx,
                    favoriteChannels = favs,
                    liveGames = emptyList(),
                    allEnabledChannels = allEnabled,
                    channelPrefs = chPrefs,
                )
            } catch (_: Throwable) {
                // Non-fatal: launcher resets on low-RAM sticks may restrict background time.
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
