package com.dialbird.app

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.store.SlicedUiStateHolder
import org.junit.Assert.assertEquals
import org.junit.Test

class SliceProjection364Test {
    @Test fun isolatedCatalogAndLiveSearchChangesRepublishTheirSlices() {
        val holder = SlicedUiStateHolder(MainUiState())
        holder.update { it.copy(catalogRevision = it.catalogRevision + 1) }
        assertEquals(holder.uiState.value.toCatalogUiState(), holder.catalogState.value)
        val channel = ChannelEntity(channelId = "a", sourceId = "s", title = "A",
            tvgIdLower = "a", streamRef = "https://example.org/a")
        holder.update { it.copy(liveNowSearchResults = listOf(
            LiveNowSearchHit(channel, matchKind = LiveSearchMatchKind.CHANNEL_NAME)
        )) }
        assertEquals(holder.uiState.value.toEpgUiState(), holder.epgState.value)
    }

    @Test
    fun updateKeepsARawWriteMadeWhileItsTransformRuns() {
        val holder = SlicedUiStateHolder(MainUiState())
        val vodHub = holder.vodHubState
        var transforms = 0

        val result = holder.updateAndGet { cur ->
            if (transforms++ == 0) holder.raw.value = cur.copy(personFilterQuery = "Nolan")
            cur.copy(selectedOnDemandSourceKey = "jellyfin")
        }

        assertEquals(2, transforms)
        assertEquals("Nolan", result.personFilterQuery)
        assertEquals("jellyfin", result.selectedOnDemandSourceKey)
        assertEquals(result, holder.value)
        assertEquals("Nolan", vodHub.value.personFilterQuery)
        assertEquals("jellyfin", vodHub.value.selectedOnDemandSourceKey)
    }
}
