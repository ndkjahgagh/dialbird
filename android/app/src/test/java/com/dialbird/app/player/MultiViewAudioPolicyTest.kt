package com.dialbird.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiViewAudioPolicyTest {
    private class Tile(var disabled: Boolean = false) {
        val policy = MultiViewAudioPolicy()

        fun update(
            audible: Boolean = false,
            layout: String? = "2x2",
            count: Int = 4,
            background: Boolean = false,
            video: Boolean = true,
            audio: Boolean = true,
        ): Boolean? {
            val change = policy.selectorChange(layout, count, audible, background, video, audio, disabled)
            if (change != null) disabled = change
            return change
        }
    }

    @Test
    fun fourWayHandoffChangesOnlyOldAndNewAudioOwners() {
        val tiles = List(4) { Tile() }
        fun focus(index: Int, layout: String = "2x2") =
            tiles.mapIndexed { i, tile -> tile.update(audible = i == index, layout = layout) }

        assertEquals(listOf(null, true, true, true), focus(0))
        assertTrue(focus(0).all { it == null })
        assertEquals(listOf(true, null, false, null), focus(2))
        assertTrue(focus(2, "1+3").all { it == null })
        assertEquals(listOf(true, true, false, true), tiles.map { it.disabled })
        assertEquals(listOf(null, null, true, null), focus(-1))
        assertEquals(listOf(null, false, null, null), focus(1))
    }

    @Test
    fun leavingFourWayVideoRestoresAudioExactlyOnce() {
        val tile = Tile()
        for ((layout, count) in listOf("2x2" to 2, "1+3" to 3, "2-split" to 4, null to 0)) {
            assertEquals(true, tile.update())
            assertEquals(false, tile.update(layout = layout, count = count))
            assertNull(tile.update(layout = layout, count = count))
        }
        assertEquals(true, tile.update(layout = "1+3"))
        assertEquals(false, tile.update(background = true))
        assertNull(tile.update(background = true))
    }

    @Test
    fun radioAndSilentVideoStayUntouchedAndSuppressionCannotOscillate() {
        val tile = Tile()
        assertNull(tile.update(video = false, audio = false))
        assertNull(tile.update(video = false))
        assertNull(tile.update(audio = false))
        assertEquals(true, tile.update())
        assertNull(tile.update(audio = false))
        assertTrue(tile.disabled)
        assertEquals(false, tile.update(video = false))
        assertFalse(tile.disabled)
        assertNull(tile.update(video = false))
    }

    @Test
    fun existingUserDisableIsNeverClaimedOrRestoredByTheGrid() {
        val tile = Tile(disabled = true)
        assertNull(tile.update())
        assertFalse(tile.policy.suppressed)
        assertNull(tile.update(audible = true))
        assertNull(tile.update(count = 2))
        assertTrue(tile.disabled)
    }

    @Test
    fun focusAndFirstFrameRespectVolumeAndMuteWithoutLeakingToReplacementSlot() {
        val tile = Tile()
        val policy = tile.policy
        policy.requestedVolume = 0.4f
        assertEquals(0f, policy.volume(audible = true, confirmed = false), 0f)
        assertEquals(0f, policy.volume(audible = false, confirmed = true), 0f)
        assertEquals(0.4f, policy.volume(audible = true, confirmed = true), 0f)
        policy.requestedVolume = 0f
        tile.update()
        tile.update(audible = true)
        assertEquals(0f, policy.volume(audible = true, confirmed = true), 0f)
        tile.update()
        val replacement = Tile()
        assertNull(replacement.update(audible = true))
        assertFalse(replacement.policy.suppressed)
        assertEquals(1f, replacement.policy.volume(audible = true, confirmed = true), 0f)
    }
}
