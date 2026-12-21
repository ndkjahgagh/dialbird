package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChannelDisplaySettingsTest {
    @Test
    fun defaultCleansNamesAndOptOutSurvivesRestart() {
        val prefs = InMemoryPreferencesStore()
        val channel = ChannelEntity("test", "source", "ref", title = "VIP - ESPN 4k")
        runIsolatedStoreTest(prefs = prefs) { store, _, _, _, _, _ ->
            assertTrue(store.uiState.value.titleOptimizerEnabled)
            assertEquals("ESPN", store.resolveDisplayChannelTitle(channel))
            assertEquals(channel.title, store.resolveDisplayChannelTitle(channel.copy(canonicalKey = "dsp:test")))
            store.setTitleOptimizerEnabled(false)
            assertEquals(channel.title, store.resolveDisplayChannelTitle(channel))
        }
        runIsolatedStoreTest(prefs = prefs) { store, _, _, _, _, _ ->
            assertFalse(store.uiState.value.titleOptimizerEnabled)
            assertEquals(channel.title, store.resolveDisplayChannelTitle(channel))
        }
    }
}
