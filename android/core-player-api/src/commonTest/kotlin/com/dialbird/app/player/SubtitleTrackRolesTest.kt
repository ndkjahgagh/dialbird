package com.dialbird.app.player

import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleTrackRolesTest {
    private val english = MediaTrackOption(1, 0, "English", "en", false, 3)
    private val sidecar = ExternalSubtitleConfig(
        "file:///fixture.srt", "application/x-subrip", label = "English", isHearingImpaired = true, streamId = 21L,
    )

    @Test
    fun embeddedSdhMarkerSurvivesMissingContainerFlag() {
        val input = listOf("English (SDH)", "sdh", "SDH", "UnrelatedSDH", "").map { english.copy(rawLabel = it) }
        val roles = MpvTrackList.attachSidecarRoles(input, emptyList()).map { it.isHearingImpaired }
        assertEquals(listOf(true, true, true, false, false), roles)
    }

    @Test
    fun offSuppressesAllClientSidecarsAndDoesNotLeakIntoTheNextItem() {
        val off = SlotPlaybackConfig(externalSubtitles = listOf(sidecar), subtitlesDisabled = true)
        assertTrue(off.activeSubtitles.isEmpty())
        assertEquals("no", off.mpvSubtitleSelection)
        assertEquals("no", off.copy(preserveTrackOverrides = true).mpvSubtitleSelection)
        assertEquals("auto", SlotPlaybackConfig().mpvSubtitleSelection)
        assertNull(SlotPlaybackConfig(preserveTrackOverrides = true).mpvSubtitleSelection)
    }

    @Test
    fun mpvScalarFallbackReadsFlagsWhenTheNodeIsNotJson() {
        val props = mapOf(
            "track-list" to "human-readable",
            "track-list/count" to "1",
            "track-list/0/type" to "sub",
            "track-list/0/id" to "2",
            "track-list/0/forced" to "yes",
            "track-list/0/hearing-impaired" to "no",
        )
        val record = requireNotNull(MpvTrackList.read { props[it] }).single().jsonObject
        assertEquals("2", record.getValue("id").jsonPrimitive.content)
        assertEquals(true, record.getValue("forced").jsonPrimitive.booleanOrNull)
        assertEquals(false, record.getValue("hearing-impaired").jsonPrimitive.booleanOrNull)
    }

    @Test
    fun externallySuppliedRolesOnlyMatchUniqueSidecarNames() {
        // Keep the title neutral so only a matching sidecar can supply the role.
        val embedded = english.copy(rawLabel = "English")
        val external = embedded.copy(isExternal = true)
        val tracks = MpvTrackList.attachSidecarRoles(listOf(embedded, external), listOf(sidecar))
        assertFalse(tracks.first().isHearingImpaired)
        assertTrue(tracks.last().isHearingImpaired)
        assertEquals(21L, tracks.last().externalStreamId)
        val duplicate = sidecar.copy(streamId = 22L)
        assertNull(MpvTrackList.attachSidecarRoles(listOf(external), listOf(sidecar, duplicate)).single().externalStreamId)
    }

    @Test
    fun savedSubtitleRoleBreaksLanguageAndLabelTies() {
        val pref = VodTrackPreferenceEntry(
            scopeKey = "fixture", subtitleMode = SavedSubtitleMode.SELECTED,
            subtitle = SavedTrackDescriptor(language = "eng", isForced = false, isHearingImpaired = true),
        )
        val sdh = english.copy(isHearingImpaired = true)
        val options = listOf(english.copy(isDefault = true), english.copy(isForced = true), sdh)
        assertEquals(SubtitleApplyDecision.Select(sdh), VodTrackMatcher.resolveSubtitleDecision(options, pref))
    }
}
