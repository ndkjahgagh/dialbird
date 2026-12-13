package com.dialbird.app.vm

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.vm.core.PreferencesSportsPrefs
import com.dialbird.app.vm.core.SportsPrefKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D-02 / D-32: restored market and league selections are validated against what this install loaded. */
class SportsSelectionSanitizerTest {

    private val metros = listOf(
        MetroRegionConfig(key = "BOSTON", displayName = "Boston", region = "Northeast"),
        MetroRegionConfig(key = "CHICAGO", displayName = "Chicago", region = "Midwest"),
    )
    private val leagues = listOf(LeagueMeta("nfl", "NFL"), LeagueMeta("nba", "NBA"))

    @Test
    fun unknownMetrosRegionsAndLeaguesAreDroppedWhenTheBundleIsLoaded() {
        val r = SportsSelectionSanitizer.sanitizeImported(
            selectedRegions = listOf("Northeast", "Atlantis"),
            selectedMetros = listOf("BOSTON", "GONE"),
            enabledLeagues = listOf("nfl", "xfl"),
            availableMetros = metros,
            availableLeagues = leagues,
        )
        assertEquals(setOf("Northeast"), r.selectedRegions)
        assertEquals(setOf("BOSTON"), r.selectedMetros)
        assertEquals(setOf("nfl"), r.enabledLeagues)
        assertEquals(setOf("nfl"), r.effectiveEnabledLeagues)
    }

    @Test
    fun selectionsAreKeptVerbatimWhileNoBundleIsAvailable() {
        val r = SportsSelectionSanitizer.sanitizeImported(
            selectedRegions = listOf("Northeast"),
            selectedMetros = listOf("BOSTON"),
            enabledLeagues = listOf("nfl"),
            availableMetros = emptyList(),
            availableLeagues = emptyList(),
        )
        assertEquals(setOf("Northeast"), r.selectedRegions)
        assertEquals(setOf("BOSTON"), r.selectedMetros)
        assertEquals(setOf("nfl"), r.enabledLeagues)
    }

    @Test
    fun emptyOrUnknownLeagueListMeansDefaultToAllInsteadOfNone() {
        val empty = SportsSelectionSanitizer.sanitizeImported(emptyList(), emptyList(), emptyList(), metros, leagues)
        assertNull(empty.enabledLeagues, "an empty imported list must remove enabled_leagues, not persist {}")
        assertEquals(setOf("nfl", "nba"), empty.effectiveEnabledLeagues)

        val unknownOnly = SportsSelectionSanitizer.sanitizeImported(emptyList(), emptyList(), listOf("xfl"), metros, leagues)
        assertNull(unknownOnly.enabledLeagues)
        assertEquals(setOf("nfl", "nba"), unknownOnly.effectiveEnabledLeagues)

        val noBundle = SportsSelectionSanitizer.sanitizeImported(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        assertNull(noBundle.enabledLeagues)
        assertTrue(noBundle.effectiveEnabledLeagues.isEmpty())
    }

    @Test
    fun emptyEnabledLeaguesPrefIsRepairedExactlyOnce() {
        val prefs = InMemoryPreferencesStore()
        prefs.edit { putStringSet(SportsPrefKeys.ENABLED_LEAGUES, emptySet()) }
        val sportsPrefs = PreferencesSportsPrefs(prefs)
        assertTrue(sportsPrefs.hasEnabledLeagues())
        assertTrue(sportsPrefs.repairEmptyEnabledLeaguesOnce())
        assertFalse(sportsPrefs.hasEnabledLeagues())

        // A later deliberate "Clear" on a build with leagues is respected: the repair never runs again.
        sportsPrefs.putEnabledLeagues(emptySet())
        assertFalse(sportsPrefs.repairEmptyEnabledLeaguesOnce())
        assertTrue(sportsPrefs.hasEnabledLeagues())
    }

    @Test
    fun nonEmptyEnabledLeaguesPrefIsLeftAlone() {
        val prefs = InMemoryPreferencesStore()
        prefs.edit { putStringSet(SportsPrefKeys.ENABLED_LEAGUES, setOf("nfl")) }
        val sportsPrefs = PreferencesSportsPrefs(prefs)
        assertFalse(sportsPrefs.repairEmptyEnabledLeaguesOnce())
        assertEquals(setOf("nfl"), prefs.getStringSet(SportsPrefKeys.ENABLED_LEAGUES, emptySet()))
        assertTrue(prefs.getBoolean(SportsPrefKeys.EMPTY_LEAGUES_REPAIR_DONE, false))
    }
}
