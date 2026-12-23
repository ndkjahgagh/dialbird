package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.vod.VodDetailInfo

/** Takes the whole state so that Swift callers do not bridge the progress map. */
object IptvSeasonSelection {
    /** The season with the most recently watched episode, else the first season; 1 when none are loaded. */
    fun initialSeason(state: MainUiState, detail: VodDetailInfo): Int {
        val progress = state.progressByKey
        val watched = detail.seasons.entries
            .mapNotNull { (season, episodes) ->
                episodes.mapNotNull { episode ->
                    val saved = progress[PlaybackProgressEntity.buildKey("iptv_vod", episode.id)]
                        ?: progress[PlaybackProgressEntity.buildKey("vod", episode.id)]
                    saved?.updatedAtEpochMs
                }.maxOrNull()?.let { season to it }
            }
            .maxByOrNull { it.second }
            ?.first
        return watched ?: detail.seasons.keys.minOrNull() ?: 1
    }
}
