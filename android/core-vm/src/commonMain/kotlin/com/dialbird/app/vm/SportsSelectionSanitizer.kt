package com.dialbird.app.vm

import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.MetroRegionConfig

/**
 * Validates city/market and league selections restored from a config backup against the bundled sports config
 * this install actually loaded.
 *
 * - Unknown metro keys and region names (a backup from another device or build) are dropped, so Settings never
 *   counts selections the Markets wizard cannot show or deselect. When this install has no metros at all (bundle
 *   unavailable) the selections are kept verbatim so a later build with the bundle still honours them; market
 *   classification ignores keys that do not resolve to a known metro.
 * - An empty league list means "no explicit choice" (older backups and backups taken while no leagues were
 *   available), never "disable every league": [SanitizedSportsSelection.enabledLeagues] is then null so the caller
 *   removes the pref and bootstrap defaults to all leagues.
 */
object SportsSelectionSanitizer {

    data class SanitizedSportsSelection(
        val selectedRegions: Set<String>,
        val selectedMetros: Set<String>,
        /** Leagues to persist, or null to remove `enabled_leagues` (default: all leagues). */
        val enabledLeagues: Set<String>?,
        /** Leagues to publish in UI state right away (all available leagues when [enabledLeagues] is null). */
        val effectiveEnabledLeagues: Set<String>,
    )

    fun sanitizeImported(
        selectedRegions: Collection<String>,
        selectedMetros: Collection<String>,
        enabledLeagues: Collection<String>,
        availableMetros: List<MetroRegionConfig>,
        availableLeagues: List<LeagueMeta>,
    ): SanitizedSportsSelection {
        val regions: Set<String>
        val metros: Set<String>
        if (availableMetros.isEmpty()) {
            regions = selectedRegions.filter { it.isNotBlank() }.toSet()
            metros = selectedMetros.filter { it.isNotBlank() }.toSet()
        } else {
            val knownMetroKeys = availableMetros.mapTo(HashSet()) { it.key }
            val knownRegions = availableMetros.mapNotNullTo(HashSet()) { it.region.takeIf(String::isNotBlank) }
            regions = selectedRegions.filter { it in knownRegions }.toSet()
            metros = selectedMetros.filter { it in knownMetroKeys }.toSet()
        }
        val requestedLeagues = enabledLeagues.filter { it.isNotBlank() }.toSet()
        val leagues = if (availableLeagues.isEmpty()) {
            requestedLeagues
        } else {
            val knownLeagueKeys = availableLeagues.mapTo(HashSet()) { it.key }
            requestedLeagues.filter { it in knownLeagueKeys }.toSet()
        }
        return if (leagues.isEmpty()) {
            SanitizedSportsSelection(
                selectedRegions = regions,
                selectedMetros = metros,
                enabledLeagues = null,
                effectiveEnabledLeagues = availableLeagues.mapTo(LinkedHashSet()) { it.key },
            )
        } else {
            SanitizedSportsSelection(
                selectedRegions = regions,
                selectedMetros = metros,
                enabledLeagues = leagues,
                effectiveEnabledLeagues = leagues,
            )
        }
    }
}
