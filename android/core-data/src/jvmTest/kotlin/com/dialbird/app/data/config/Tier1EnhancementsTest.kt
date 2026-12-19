package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.mapping.BackupSuggestionEngine
import com.dialbird.app.recording.RecordingDiskSpacePolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Tier1EnhancementsTest {
    private fun ch(id: String, src: String, title: String) = ChannelEntity(
        channelId = id,
        sourceId = src,
        streamRef = "https://example.invalid/$id.ts",
        tvgId = "",
        tvgIdLower = "",
        tvgName = title,
        title = title,
        rawGroup = "Sports",
        bucket = "Sports",
        visibility = "visible",
    )

    @Test
    fun jaccardBackupSuggestionsStripNoiseAndSkipDispatcharr() {
        val target = ch("a1", "srcA", "USA ESPN HD Live")
        val candidates = listOf(
            target,
            ch("b1", "srcB", "US ESPN FHD 60fps"),
            ch("d1", "srcD", "US ESPN HD"),
            ch("c1", "srcC", "CNN International"),
        )
        val suggestions = BackupSuggestionEngine.suggestBackups(
            target = target,
            candidates = candidates,
            sourceTypeById = mapOf("srcA" to "XTREAM", "srcB" to "M3U_PLAYLIST", "srcD" to "DISPATCHARR", "srcC" to "XTREAM"),
        )
        assertEquals(listOf("b1"), suggestions.map { it.channel.channelId })
    }

    @Test
    fun diskSpacePolicyAndEpgRatingCeilingBehaveSafely() {
        assertEquals(RecordingDiskSpacePolicy.Status.OK, RecordingDiskSpacePolicy.evaluate(-1L))
        assertEquals(RecordingDiskSpacePolicy.Status.OK, RecordingDiskSpacePolicy.evaluate(2L * 1024 * 1024 * 1024))
        assertEquals(RecordingDiskSpacePolicy.Status.WARN, RecordingDiskSpacePolicy.evaluate(1L * 1024 * 1024 * 1024))
        assertEquals(RecordingDiskSpacePolicy.Status.STOP_PARTIAL, RecordingDiskSpacePolicy.evaluate(256L * 1024 * 1024))

        val rules = ParentRules(enabled = true, unlocked = false, maxRating = "PG")
        assertTrue(ParentalGate.allowsEpgProgramRating("", rules, failClosedUnrated = false))
        assertFalse(ParentalGate.allowsEpgProgramRating("", rules, failClosedUnrated = true))
        assertTrue(ParentalGate.allowsEpgProgramRating("TV-PG", rules))
        assertFalse(ParentalGate.allowsEpgProgramRating("TV-MA", rules))
    }

    @Test
    fun liveHandoffPolicyFormatsAndExpiresProperly() {
        assertFalse(LiveHandoffPolicy.shouldRecord(false, 200, 1000, 4600, 2000))
        assertFalse(LiveHandoffPolicy.shouldRecord(true, 60, 1000, 4600, 2000))
        assertFalse(LiveHandoffPolicy.shouldRecord(true, 200, 1000, 4600, 4580))
        assertTrue(LiveHandoffPolicy.shouldRecord(true, 200, 1000, 4600, 2000))

        val bm = LiveHandoffBookmark(
            profileId = "default",
            channelId = "ch1",
            sourceId = "src1",
            programTitle = "Evening Match",
            programStartEpochSec = 1_000L,
            programEndEpochSec = 4_600L,
            resumePositionMs = 600_000L, // 10 min in
            savedAtEpochSec = 2_000L,
        )
        assertEquals("-06:40 behind", bm.formatBehindLabel(2_000L))
        assertTrue(LiveHandoffPolicy.isFresh(bm, 2_000L + 3600L))
        assertFalse(LiveHandoffPolicy.isFresh(bm, 2_000L + 25 * 3600L))

        val prefs = InMemoryPreferencesStore()
        val store = LiveHandoffStore(prefs)
        store.save(bm)
        assertNotNull(store.loadFresh("default", 2_100L))
        assertNull(store.loadFresh("kids", 2_100L))
        assertNull(store.loadFresh("default", 2_000L + 25 * 3600L))
    }
}
