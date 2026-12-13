package com.dialbird.app.vm.core

import android.content.SharedPreferences

class SharedPrefsSportsPrefs(private val prefs: SharedPreferences) : SportsPrefs {
    override fun hasEnabledLeagues(): Boolean = prefs.contains("enabled_leagues")

    override fun putScoreAlertsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("score_alerts_enabled", enabled).apply()
    }

    override fun putScoreAlertsSpoilerSafe(spoilerSafe: Boolean) {
        prefs.edit().putBoolean("score_alerts_spoiler_safe", spoilerSafe).apply()
    }

    override fun putRegionsAndMetros(regions: Set<String>, metros: Set<String>) {
        prefs.edit()
            .putStringSet("selected_regions", regions.toHashSet())
            .putStringSet("selected_metros", metros.toHashSet())
            .apply()
    }

    override fun putEnabledLeagues(leagues: Set<String>) {
        prefs.edit().putStringSet("enabled_leagues", leagues.toHashSet()).apply()
    }

    // repairEmptyEnabledLeaguesOnce() intentionally keeps the interface no-op default: Android always shipped the
    // sports bundle, so an empty enabled_leagues here is a deliberate "Clear", not the Desktop <= 3.4.2 poisoning.
}
