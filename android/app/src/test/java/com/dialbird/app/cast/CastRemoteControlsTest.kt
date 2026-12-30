package com.dialbird.app.cast

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.dialbird.app.MainUiState
import com.dialbird.app.ui.CastArtworkSource
import com.dialbird.app.ui.WindowBrightnessSession
import com.dialbird.app.ui.castArtworkSource
import com.dialbird.app.ui.castRemoteState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastRemoteControlsTest {
    @Test
    fun rapidVolumeStepsExpireWithoutOverwritingReceiverFeedback() {
        val pending = PendingCastVolume(target = 0.65, sentAtMs = 10_000L)
        assertEquals(0.65, pending.baseForStep(0.5, 10_150L), 0.0)
        assertEquals(0.5, pending.baseForStep(0.5, 10_500L), 0.0)
        assertEquals(0.3, pending.baseForStep(0.3, 9_999L), 0.0)
    }

    @Test
    fun remoteProjectionIgnoresCatalogChangesAndKeepsReceiverAndProtectedSessionChanges() {
        val initial = MainUiState()
        val updated = initial.copy(hasLoadedCatalog = !initial.hasLoadedCatalog)
        assertEquals(castRemoteState(initial), castRemoteState(updated))
        assertFalse(castRemoteState(initial) == castRemoteState(initial.copy(cast = initial.cast.copy(isPaused = true))))
        val media = initial.copy(singlePlayer = initial.singlePlayer.copy(isJellyfinPlayback = true))
        val refreshed = media.copy(jellyfin = media.jellyfin.copy(sessionRevision = media.jellyfin.sessionRevision + 1))
        assertFalse(castRemoteState(media) == castRemoteState(refreshed))
    }

    @Test
    fun queuedProgressCannotRepopulateAfterDisconnectOrRelease() {
        val controller = DialbirdCastController(Application())
        val detached = controller.progressListenerForTest()
        detached.onProgressUpdated(1_000L, 5_000L)
        assertEquals(CastPlaybackProgress(1_000L, 5_000L), controller.progress.value)
        controller.disconnect(stopCasting = false)
        detached.onProgressUpdated(3_000L, 5_000L)
        assertEquals(CastPlaybackProgress(), controller.progress.value)

        val replacement = controller.progressListenerForTest()
        replacement.onProgressUpdated(500L, 9_000L)
        detached.onProgressUpdated(4_000L, 5_000L)
        assertEquals(CastPlaybackProgress(500L, 9_000L), controller.progress.value)
        controller.release()
        replacement.onProgressUpdated(6_000L, 9_000L)
        assertEquals(CastPlaybackProgress(), controller.progress.value)
    }

    @Test
    fun seekRequiresActiveBufferedMediaPositiveDurationAndReceiverPermission() {
        assertTrue(DialbirdCastController.canSeekMedia(false, 50_000L, true, true))
        assertFalse(DialbirdCastController.canSeekMedia(false, 0L, true, true))
        assertFalse(DialbirdCastController.canSeekMedia(true, 50_000L, true, true))
        assertFalse(DialbirdCastController.canSeekMedia(false, 50_000L, false, true))
        assertFalse(DialbirdCastController.canSeekMedia(false, 50_000L, true, false))
        val vod = CastSessionUiState(
            connectionState = CastConnectionState.CONNECTED, isLive = false, canSeek = true, hasActiveMedia = true,
            activeTitle = "Movie", activeSubtitle = "Part 1", activeArtworkUrl = "art",
        )
        val finished = vod.withoutFinishedMedia()
        assertTrue(finished.isConnected)
        assertFalse(finished.hasActiveMedia)
        assertFalse(finished.allowsCastSeeking)
        assertEquals("", finished.activeTitle)
        assertEquals("", finished.activeSubtitle)
        assertEquals("", finished.activeArtworkUrl)
        assertTrue(vod.allowsCastSeeking)
        assertFalse(vod.copy(isLive = true).allowsCastSeeking)
        assertFalse(vod.copy(canSeek = false).allowsCastSeeking)
        assertFalse(vod.copy(connectionState = CastConnectionState.DISCONNECTED).allowsCastSeeking)
    }

    @Test
    fun artworkCannotFallThroughToThePublicLoaderForProtectedOrForeignRequests() {
        val origin = "https://media.example.test:8096/".toHttpUrl()
        val image = "https://media.example.test:8096/Items/42/Images/Primary"
        assertEquals(CastArtworkSource.JELLYFIN, castArtworkSource(image, true, origin))
        assertEquals(CastArtworkSource.NONE, castArtworkSource(image, true, null))
        assertEquals(CastArtworkSource.NONE, castArtworkSource(image.replace("8096", "8097"), true, origin))
        assertEquals(CastArtworkSource.NONE, castArtworkSource(image.replace("https:", "http:"), true, origin))
        assertEquals(CastArtworkSource.NONE, castArtworkSource("https://other.example.test/art", true, origin))
        assertEquals(CastArtworkSource.DEFAULT, castArtworkSource("https://tv.example.test/logo", false, null))
        assertEquals(CastArtworkSource.NONE, castArtworkSource("", false, null))
    }

    @Test
    fun collapseUsesNetVerticalDistanceOrFastFlingAndRespectsDensityAndCancellation() {
        for (density in listOf(1f, 1.5f, 3f, 4f)) {
            fun collapses(dy: Float, speed: Float, dx: Float = 0f, released: Boolean = true) =
                shouldCollapseCast(dx * density, dy * density, speed * density, density, released)
            assertTrue(collapses(141f, 0f))
            assertTrue(collapses(49f, 901f))
            assertFalse(collapses(40f, 2_000f))
            assertFalse(collapses(130f, 800f))
            assertFalse(collapses(160f, 2_000f, released = false))
            assertFalse(collapses(160f, 2_000f, dx = 200f))
            assertFalse(collapses(-160f, -2_000f))
        }
    }

    @Test
    fun cancelledAndCompletedDragsCannotBeSubmittedTwice() {
        val draft = CastSliderDraft()
        draft.update(0.82f)
        draft.cancel()
        assertNull(draft.commit())
        assertNull(draft.fraction)
        draft.update(0.7f)
        assertEquals(0.7f, draft.commit())
        assertEquals(0.7f, draft.fraction)
        assertNull(draft.commit())
        draft.cancel()
        assertNull(draft.fraction)
    }

    @Test
    fun accentFocusSeparatorAndSliderTrackHaveVisibleBoundaries() {
        fun contrast(a: Color, b: Color): Float {
            val l1 = a.luminance()
            val l2 = b.luminance()
            return (maxOf(l1, l2) + 0.05f) / (minOf(l1, l2) + 0.05f)
        }
        for (palette in listOf(CinemaGlassDarkPalette, CinemaGlassLightPalette)) {
            assertTrue(contrast(palette.onAccent, palette.accent) >= 3f)
            assertTrue(contrast(palette.onAccent, palette.focusRing) >= 3f)
        }
        val remote = CinemaGlassDarkPalette
        assertTrue(contrast(castInactiveTrack, remote.card) >= 3f)
        assertTrue(contrast(castInactiveTrack, remote.liveGreen) >= 3f)
        assertTrue(contrast(castInactiveTrack, remote.accent) >= 3f)
    }

    @Test
    fun brightnessFallsBackOnUnknownScalesAndRestoresOnlyTheCurrentOverride() {
        assertEquals(0.5f, WindowBrightnessSession.systemFraction(2048), 0f)
        assertEquals(1f, WindowBrightnessSession.systemFraction(255), 0f)
        assertEquals(0.5f, WindowBrightnessSession.systemFraction(-1), 0f)
        val session = WindowBrightnessSession()
        assertNull(session.restore(0.25f))
        session.beginOrUpdate(0.25f, 0.6f)
        session.beginOrUpdate(0.6f, 0.85f)
        assertEquals(0.25f, session.restore(0.85f))
        assertNull(session.restore(0.85f))
        session.beginOrUpdate(-1f, 0.6f)
        assertNull(session.restore(0.4f))
        session.beginOrUpdate(-1f, 0.5f)
        assertEquals(-1f, session.restore(0.5f))
    }
}
