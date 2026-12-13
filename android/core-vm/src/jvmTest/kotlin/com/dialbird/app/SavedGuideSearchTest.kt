package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.recording.Recording
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class SavedGuideSearchTest {
    private val channel = ChannelEntity("first", "provider", "", title = "Local", canonicalKey = "local-us")
    private val preset = SavedGuideSearch("After work", "football", "sports", GuideSearchTime.WEEKNIGHTS, true)
    private fun program(start: String) = Instant.parse(start).epochSeconds.let {
        EpgProgramEntity(sourceId = "provider", tvgIdLower = "local", startEpochSec = it,
            endEpochSec = it + 3_600, title = "Football", category = "Sports")
    }

    @Test
    fun profileIsolationAndLockingSurviveReopeningAndUpdating() {
        val prefs = InMemoryPreferencesStore()
        var state = MainUiState()
        fun open() = SavedGuideSearches(prefs) { state }
        val owner = state.activeProfile.id
        assertTrue(open().save(owner, preset))
        assertEquals(preset, open().list(owner).single())
        val original = state
        state = state.copy(activeProfile = state.activeProfile.copy(id = "other"))
        assertTrue(open().list("other").isEmpty())
        assertTrue(open().list(owner).isEmpty())
        assertFalse(open().remove(owner, preset))
        state = original.copy(parent = ParentRules(enabled = true, unlocked = false))
        assertFalse(open().save(owner, preset.copy(query = "changed")))
        assertTrue(open().list(owner).isEmpty())
        state = original
        val updated = preset.copy(name = "AFTER WORK", query = "hockey")
        assertTrue(open().save(owner, updated))
        assertEquals(listOf(updated), open().list(owner))
        assertFalse(open().remove(owner, preset))
        assertTrue(open().remove(owner, updated))
        assertTrue(open().list(owner).isEmpty())
    }

    @Test
    fun weeknightUsesTheDisplayZoneOnBothSidesOfDaylightSaving() {
        val filter = GuideProgramFilter(preset, TimeZone.of("America/Chicago"), MainUiState())
        assertTrue(filter.accepts(channel, program("2026-03-07T00:00:00Z"))) // Friday 6 pm CST
        assertFalse(filter.accepts(channel, program("2026-03-09T22:59:59Z")))
        assertTrue(filter.accepts(channel, program("2026-03-09T23:00:00Z"))) // Monday 6 pm CDT
        assertFalse(filter.accepts(channel, program("2026-03-08T23:00:00Z"))) // Sunday
        assertFalse(filter.accepts(channel, program("2026-03-09T23:00:00Z").copy(category = "News")))
    }

    @Test
    fun equivalentFeedsShareAnAiringAndTimerButAdjacentOrOtherStationsRemainVisible() {
        val show = program("2026-03-09T23:00:00Z")
        val timer = Recording(
            id = "local", channelId = channel.channelId, sourceId = channel.sourceId, channelTitle = channel.title,
            groupKey = "", feedKey = channel.canonicalKey, title = show.title,
            startMs = show.startEpochSec * 1000, endMs = (show.endEpochSec + 120) * 1000,
        )
        val filter = GuideProgramFilter(preset.copy(time = GuideSearchTime.ANY), TimeZone.UTC, MainUiState(recordings = listOf(timer)))
        val duplicate = channel.copy(channelId = "second", sourceId = "backup")
        assertEquals(filter.airingKey(EpgSearchResult(channel, show)), filter.airingKey(EpgSearchResult(duplicate, show)))
        assertFalse(filter.accepts(duplicate, show))
        assertTrue(filter.accepts(duplicate.copy(canonicalKey = "other"), show))
        assertTrue(filter.accepts(duplicate, program("2026-03-10T00:00:00Z")))
    }

    @Test
    fun serverTimersMatchOnlyTheirProviderAndProgramme() {
        val show = program("2026-03-09T23:00:00Z")
        val timer = DispatcharrServerRecording(
            id = 1, channelId = 9, channelName = channel.title, sourceId = channel.sourceId,
            status = DispatcharrRecordingStatus.SCHEDULED, startEpochSec = show.startEpochSec, endEpochSec = show.endEpochSec,
        )
        val filter = GuideProgramFilter(preset, TimeZone.UTC, MainUiState(dispatcharrRecordings = listOf(timer)))
        assertFalse(filter.accepts(channel, show))
        assertTrue(filter.accepts(channel.copy(sourceId = "other"), show))
    }
}
