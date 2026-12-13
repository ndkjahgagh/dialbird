package com.dialbird.app

import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ModuleUpgradeSignals
import com.dialbird.app.data.config.PreferencesStore

/** Cold start only. Restores can override saved choices and must use the full policy. */
internal suspend fun resolveStartupModules(
    prefs: PreferencesStore,
    currentModules: EnabledAppModules,
    modulesAlreadyConfigured: Boolean,
    readLegacySignals: suspend () -> ModuleUpgradeSignals,
): Pair<EnabledAppModules, Boolean> {
    if (modulesAlreadyConfigured) {
        // The policy also understands older individual toggles when the JSON is absent or invalid.
        ModuleGatingPolicy.readPersistedModulesOrNull(prefs)?.let { return it to true }
    }
    return ModuleGatingPolicy.resolveModulesForUpgradeOrRestore(
        prefs = prefs,
        currentModules = currentModules,
        modulesAlreadyConfigured = modulesAlreadyConfigured,
        signals = readLegacySignals(),
    )
}
