package com.dialbird.app

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.player.SavedTrackDescriptor
import com.dialbird.app.plex.*
import kotlin.test.*

class PlexPlaybackPolicyTest {
    @Test fun shortEndNeverBecomesCompletionOrAnUnboundedRetry() {
        val position = 18 * 60_000L
        val length = 120 * 60_000L
        assertEquals(PlexEndDecision.INTERRUPTED, PlexEndDecision.classify(position, length))
        assertEquals(PlexEndDecision.RETRY, PlexEndDecision.classify(position, length, null, true, true))
        assertEquals(PlexEndDecision.INTERRUPTED, PlexEndDecision.classify(position, length, null, true, false))
        assertEquals(PlexEndDecision.INTERRUPTED, PlexEndDecision.classify(position, null))
        assertEquals(PlexEndDecision.INTERRUPTED, PlexEndDecision.classify(null, length))
        assertEquals(PlexEndDecision.INTERRUPTED, PlexEndDecision.classify(1000, 2000))
        assertEquals(PlexEndDecision.FINISH, PlexEndDecision.classify(length - 500, length))
        val first = PlexPartSpan(10, 1, 0, 45_000, 90_000)
        assertEquals(PlexEndDecision.NEXT_PART, PlexEndDecision.classify(45_000, 45_000, first))
        assertEquals(PlexEndDecision.FINISH, PlexEndDecision.classify(45_000, 45_000, first.copy(startMs = 45_000)))
    }

    @Test fun identicalRatingKeysCannotShareSettingsAcrossHouseholdsOrServers() {
        val item = PlexMediaItem("42", "key", type = "episode", title = "Episode", grandparentRatingKey = "7")
        val cfg = PlexConfig(ownerUserUuid = "one", activeHomeUserUuid = "a", serverMachineId = "s")
        fun state(c: PlexConfig) = PlexUiState(accountScope = PlexOwnership.account(c),
            activeHomeUserUuid = c.activeHomeUserUuid, serverMachineId = c.serverMachineId)
        val key = assertNotNull(PlexOwnership.tracks("profile", state(cfg), item))
        assertEquals(key, PlexOwnership.tracks("profile", state(cfg), item.copy(ratingKey = "43")))
        assertNotEquals(key, PlexOwnership.tracks("second", state(cfg), item))
        for (other in listOf(cfg.copy(ownerUserUuid = "two"), cfg.copy(activeHomeUserUuid = "b"),
            cfg.copy(serverMachineId = "another"))) assertNotEquals(key, PlexOwnership.tracks("profile", state(other), item))
        assertNull(PlexOwnership.tracks("profile", state(cfg.copy(ownerUserUuid = "")), item))
        assertNotEquals(PlexOwnership.artwork(state(cfg), item, "/parent/old", "poster"),
            PlexOwnership.artwork(state(cfg), item, "/parent/new", "poster"))
    }

    @Test fun rematchAcrossFilesUsesLanguageAndRole() {
        val stream = PlexMediaStream(21, 3, languageCode = "eng", forced = true)
        val part = PlexMediaPart(2, "p", streams = listOf(stream, stream.copy(id = 22, forced = false)))
        val saved = SavedTrackDescriptor(language = "en", isForced = true, isHearingImpaired = false)
        assertEquals(21L, PlexTrackMatcher.rematch(part, saved, true))
        assertNull(PlexTrackMatcher.rematch(part, saved.copy(isHearingImpaired = true), true))
    }
}
