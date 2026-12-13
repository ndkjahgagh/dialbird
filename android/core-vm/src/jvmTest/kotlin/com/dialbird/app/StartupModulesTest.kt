package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.ModuleUpgradeSignals
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class StartupModulesTest {
    @Test fun configuredSelectionSkipsLegacyReadsAndFallsBackToIndividualToggles() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val saved = EnabledAppModules(iptvLive = false, sportsHub = false, dvrRecordings = false, plex = true)
        ModuleGatingPolicy.persistModules(prefs, saved)
        suspend fun load() = resolveStartupModules(prefs, EnabledAppModules(), modulesAlreadyConfigured = true) {
            error("Configured startup must not query legacy tables")
        }
        assertEquals(saved to true, load())
        prefs.edit { putString(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON, "{broken") }
        assertEquals(saved to true, load())
        prefs.edit { remove(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON) }
        assertEquals(saved to true, load())
    }

    @Test fun missingSelectionAndUnconfiguredInstallsStillInferWithExplicitFalsePreserved() = runBlocking {
        val signals = ModuleUpgradeSignals(hasIptvSources = true, hasDvrData = true, jellyfinConfigured = true)
        for (configured in listOf(false, true)) {
            val prefs = InMemoryPreferencesStore()
            prefs.edit {
                putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, false)
                // A stale configured flag without readable preferences, or valid JSON before setup.
                putString(ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON, if (configured) "{broken" else "{}")
            }
            var reads = 0
            val result = resolveStartupModules(prefs, EnabledAppModules(), configured) {
                reads++
                signals
            }
            assertEquals(1, reads)
            assertEquals(EnabledAppModules(dvrRecordings = false, jellyfin = true) to true, result)
        }
    }
}
