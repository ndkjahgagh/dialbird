package com.dialbird.app.player

import com.dialbird.app.player.VideoOutputGuard.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VideoOutputGuardTest {
    @Test
    fun retryBelongsOnlyToTheFrozenTileAndRepeatedFreezeIsTerminal() {
        val frozen = VideoOutputGuard()
        val healthy = VideoOutputGuard()
        for (n in 0L..12L) {
            assertEquals(Action.NONE, healthy.sample(n * 1000, n, true))
            val expected = if (n == 12L) Action.RESTART else Action.NONE
            assertEquals(expected, frozen.sample(n * 1000, 3L, true))
        }
        frozen.suspendObservation()
        assertEquals(Action.NONE, frozen.sample(18_000, 0, true))
        assertEquals(Action.FAIL, frozen.sample(30_000, 0, true))
        assertEquals(Action.NONE, frozen.sample(60_000, 0, true))
        assertEquals(Action.NONE, healthy.sample(60_000, 99, true))
    }

    @Test
    fun unsupportedTimersAndReattachedSurfacesCannotCausePrematureRecovery() {
        val guard = VideoOutputGuard(timingProbe = true)
        assertEquals(Action.NONE, guard.sample(0, null, true))
        assertEquals(Action.NONE, guard.sample(1_000, 35, true))
        assertEquals(Action.NONE, guard.sample(20_000, 35, true))
        assertEquals(Action.NONE, guard.sample(21_000, 83, true))
        assertEquals(Action.NONE, guard.sample(33_000, 83, false))
        assertEquals(Action.NONE, guard.sample(52_000, 83, true))
        assertEquals(Action.NONE, guard.sample(53_000, 10, true))
        assertEquals(Action.RESTART, guard.sample(65_000, 10, true))
        assertEquals(Action.NONE, guard.sample(69_000, 10, true))
        assertEquals(Action.NONE, guard.sample(80_000, 22, true))
    }

    @Test
    fun freshGpuPassSamplesIgnoreSubtitlesAndRejectInvalidOutput() {
        val first = MpvRenderSample.freshToken("""{"fresh":[{"samples":[13,17]}],"redraw":[{"samples":[3]}]}""")
        assertNotNull(first)
        assertEquals(first, MpvRenderSample.freshToken("""{"fresh":[{"samples":[13,17]}],"redraw":[]}"""))
        assertNotEquals(first, MpvRenderSample.freshToken("""{"fresh":[{"samples":[17,21]}]}"""))
        assertNull(MpvRenderSample.freshToken(null))
        assertNull(MpvRenderSample.freshToken("unsupported"))
        assertNull(MpvRenderSample.freshToken("""{"fresh":[{"samples":[0,0]}]}"""))
        assertNull(MpvRenderSample.freshToken("""{"fresh":[]}"""))
        assertNull(MpvRenderSample.freshToken("""{"fresh":[{"samples":["unknown"]}]}"""))
    }
}
