package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class MpvSubtitleSelectionTest {
    private val tile = SlotPlaybackConfig(isLive = true, isMultiView = true)

    @Test
    fun nativeSubtitleRenderingObservesTrackChangesWithoutStreamingDuplicateText() {
        val observed = MpvHdrMetadataExtractor.OBSERVED_MPV_PROPERTIES.toMap()
        assertEquals(LibMpvNative.MPV_FORMAT_INT64, observed["track-list/count"])
        assertFalse("sub-text" in observed)
    }

    @Test
    fun onlyFreshLiveTilesSuppressAutomaticEmbeddedCaptions() {
        assertEquals("no", LibMpvPlaybackEngine.subtitleSelectionForOpen(tile, null))
        assertEquals("auto", LibMpvPlaybackEngine.subtitleSelectionForOpen(tile.copy(isMultiView = false), null))
        assertEquals("auto", LibMpvPlaybackEngine.subtitleSelectionForOpen(tile.copy(isLive = false), null))
        assertEquals("auto", LibMpvPlaybackEngine.subtitleSelectionForOpen(tile.copy(isVodReplay = true), null))
    }

    @Test
    fun reopenAndTrackOverridesPreserveTheCurrentSelection() {
        assertEquals("3", LibMpvPlaybackEngine.subtitleSelectionForOpen(tile, "3"))
        assertEquals("no", LibMpvPlaybackEngine.subtitleSelectionForOpen(tile, "no"))
        val preserved = tile.copy(preserveTrackOverrides = true)
        assertNull(LibMpvPlaybackEngine.subtitleSelectionForOpen(preserved, null))
        assertEquals("2", LibMpvPlaybackEngine.subtitleSelectionForOpen(preserved, "2"))
    }

    @Test
    fun sidecarsRemainSelectableAndExplicitOffStillWinsOnFreshOpen() {
        val sidecar = ExternalSubtitleConfig("https://example.invalid/en.vtt", "text/vtt", isDefault = true)
        val withSidecar = tile.copy(externalSubtitles = listOf(sidecar))
        assertEquals("auto", LibMpvPlaybackEngine.subtitleSelectionForOpen(withSidecar, null))
        val disabled = withSidecar.copy(subtitlesDisabled = true, preserveTrackOverrides = true)
        assertEquals("no", LibMpvPlaybackEngine.subtitleSelectionForOpen(disabled, null))
    }
}
