package com.dialbird.app.sports

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EspnStandingsTest {
    private val client = EspnClient()

    @Test
    fun nflOrdersSeedsWithinEachConferenceAndNestedDivision() {
        val afc = group("AFC", 14, 15, 16, 1, 2, 3, 4)
        val nfc = group("NFC", 2, 1)
        val division = group("East", 12, 4, 10, 7)
        val groups = parse("nfl", """[$afc,$nfc,{"name":"Divisions","children":[$division]}]""")

        assertEquals(listOf("AFC", "NFC", "Divisions · East"), groups.map { it.name })
        assertEquals(listOf(1, 2, 3, 4, 14, 15, 16), groups[0].entries.map { it.seed })
        assertEquals(listOf("2", "1"), groups[1].entries.map { it.teamId })
        assertEquals(listOf(4, 7, 10, 12), groups[2].entries.map { it.seed })
    }

    @Test
    fun nbaOrdersNumericSeedsAndKeepsTeamStatsTogether() {
        val east = group("East", 15, 14, 12, 13, 11, 9, 10, 2)
        val rows = parse("nba", "[$east]").single().entries

        assertEquals(listOf(2, 9, 10, 11, 12, 13, 14, 15), rows.map { it.seed })
        assertEquals("East Team 8", rows.first().teamName)
        assertEquals("2", rows.first().stats.single().displayValue)
    }

    @Test
    fun missingDuplicateOrInvalidSeedsKeepFeedOrderAndConsistentRowNumbers() {
        val unseeded = group("Unseeded", null, null, null)
        val partial = group("Partial", 3, null, 1)
        val repeated = group("Repeated", 2, 1, 1)
        val invalid = group("Invalid", 2, 0, -1)
        val groups = parse("nhl", "[$unseeded,$partial,$repeated,$invalid]")

        assertEquals(4, groups.size)
        for (group in groups) {
            assertEquals(listOf("1", "2", "3"), group.entries.map { it.teamId })
            assertTrue(group.entries.all { it.seed == null })
        }
        assertEquals("3", groups[1].entries.first().stats.single().displayValue)
    }

    private fun parse(league: String, children: String): List<StandingGroup> =
        client.parseStandingsJson("""{"children":$children}""", league, league.uppercase()).groups

    private fun group(name: String, vararg seeds: Int?): String {
        val entries = seeds.mapIndexed { index, seed ->
            val id = index + 1
            val stat = if (seed == null) "" else """{"name":"playoffSeed","displayValue":"$seed"}"""
            """{"team":{"id":"$id","displayName":"$name Team $id"},"stats":[$stat]}"""
        }
        return """{"name":"$name","standings":{"entries":[${entries.joinToString(",")}]}}"""
    }
}
