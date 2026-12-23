package com.dialbird.app

import com.dialbird.app.store.UiStateHolder
import org.junit.Assert.assertEquals
import org.junit.Test

class UiStateHolderTest {
    @Test
    fun updateKeepsARawWriteMadeWhileItsTransformRuns() {
        val holder = UiStateHolder(MainUiState())
        var transforms = 0

        val result = holder.updateAndGet { cur ->
            if (transforms++ == 0) holder.raw.value = cur.copy(personFilterQuery = "Nolan")
            cur.copy(selectedOnDemandSourceKey = "jellyfin")
        }

        assertEquals(2, transforms)
        assertEquals("Nolan", result.personFilterQuery)
        assertEquals("jellyfin", result.selectedOnDemandSourceKey)
        assertEquals(result, holder.value)
        assertEquals(result, holder.uiState.value)
    }
}
