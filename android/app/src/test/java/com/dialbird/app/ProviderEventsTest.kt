package com.dialbird.app

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.sports.ProviderEvents
import org.junit.Assert.*
import org.junit.Test

class ProviderEventsTest {
    private fun channel(id: String, title: String) = ChannelEntity(channelId = id, sourceId = "a",
        title = title, rawGroup = "Motorsports Events", streamRef = "xtream:live:12", hasCatchup = true, catchupDays = 1)

    @Test fun groupsDuplicateProviderSlotsAndPreservesSeparateStartTimes() {
        val first = channel("a", "ESPN+ 01: Turkey Night Grand Prix HD")
        val second = channel("b", "PPV 02: Turkey Night Grand Prix FHD")
        val slot = channel("c", "NETFLIX 02 Events Only")
        val listing = ProviderEvents.discover(listOf(first, second, slot), emptyMap(), 200000L)
        assertEquals(1, listing.size)
        assertEquals(2, listing.single().feeds.size)
        assertFalse(listing.single().isLive)
        assertEquals("Turkey Night Grand Prix", listing.single().title)
        val race = EpgProgramEntity(sourceId = "a", tvgIdLower = "espn", startEpochSec = 199000,
            endEpochSec = 201000, title = "Turkey Night Grand Prix")
        val archived = race.copy(startEpochSec = 194000, endEpochSec = 196000)
        val expired = race.copy(startEpochSec = 1000, endEpochSec = 7200)
        val events = ProviderEvents.discover(listOf(first, second), mapOf("a" to listOf(race, archived, expired),
            "b" to listOf(race)), 200000L)
        assertEquals(2, events.size)
        assertEquals(2, events.single { it.isLive }.feeds.size)
        assertEquals(archived, events.single { it.isCompleted }.catchupProgram)
    }

    @Test fun guideFillerIsNotAnEvent() {
        val team = channel("a", "Rangers Sports Network")
        fun listed(title: String) = ProviderEvents.discover(
            listOf(team),
            mapOf("a" to listOf(EpgProgramEntity(sourceId = "a", tvgIdLower = "rsn", startEpochSec = 199000, endEpochSec = 201000, title = title))),
            200000L,
        ).map { it.title }
        assertEquals(emptyList<String>(), listed("Next game: Texas Rangers at Kansas City Royals at 02/19/2027 2:35 PM EST"))
        assertEquals(listOf("Texas Rangers at Kansas City Royals"), listed("Texas Rangers at Kansas City Royals"))
    }

    @Test fun rejectsMoviesShowsAndPreviewsInSportsDirectories() {
        for (title in listOf("Grand Prix (1966)", "Ford v Ferrari (2019)", "Rocky (1976)", "Rush (2013)",
                "Alien vs. Predator (2004)", "WWE Raw 11.23.26", "UFC 322 Countdown", "Wimbledon S01E01")) {
            assertFalse(title, SportsReplayFilter.isReplayItem("Sports", title))
        }
        for ((group, title) in listOf("Sports" to "Real Madrid v Barcelona", "Boxing" to "Katie Taylor vs Amanda Serrano (2026)",
                "NBA Full Games" to "Warriors vs Clippers", "Sports Replays" to "Formula 1 Mexico [RACE]")) {
            assertTrue(title, SportsReplayFilter.isReplayItem(group, title))
        }
        assertFalse(SportsReplayFilter.isExplicitReplayCategory("Sports"))
    }
}
