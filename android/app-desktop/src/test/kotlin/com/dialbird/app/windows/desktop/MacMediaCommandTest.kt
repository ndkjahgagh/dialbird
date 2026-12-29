package com.dialbird.app.windows.desktop

import com.dialbird.app.windows.desktop.WindowsSystemMediaControls.MediaState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable

class MacMediaCommandTest {
    @Test
    fun repeatedMetadataUpdatesKeepOneSubscriptionAndToggleUsesCurrentPlayback() {
        val bridge = RecordingBridge()
        val backend = MacOsNowPlayingBackend { bridge }
        val buttons = mutableListOf<Int>()
        assertTrue(backend.attach(1L) { buttons += it })
        backend.apply(MediaState(active = true, isPlaying = true))
        val dispatch = bridge.handlers.single()
        assertTrue(dispatch(MacRemoteCommand.TOGGLE))
        assertFalse(dispatch(MacRemoteCommand.NEXT))
        backend.apply(MediaState(active = true, isPlaying = false, canSkip = true))
        assertEquals(1, bridge.handlers.size)
        assertTrue(dispatch(MacRemoteCommand.TOGGLE))
        assertTrue(dispatch(MacRemoteCommand.NEXT))
        assertTrue(dispatch(MacRemoteCommand.PREVIOUS))
        assertTrue(dispatch(MacRemoteCommand.STOP))
        assertEquals(listOf(1, 0, 6, 7, 2), buttons)
        backend.close()
        assertFalse(dispatch(MacRemoteCommand.PLAY))
        assertEquals(1, bridge.removals)
    }

    @Test
    fun lockAndCloseRevokeCommandsIncludingQueuedEventsFromAnOlderSession() {
        val bridge = RecordingBridge()
        val backend = MacOsNowPlayingBackend { bridge }
        val buttons = mutableListOf<Int>()
        assertTrue(backend.attach(1L) { buttons += it })
        backend.apply(MediaState(active = true))
        val old = bridge.handlers.single()
        backend.apply(MediaState(active = false))
        assertFalse(old(MacRemoteCommand.PLAY))
        assertEquals(1, bridge.removals)
        backend.apply(MediaState(active = true))
        assertFalse(old(MacRemoteCommand.PAUSE))
        assertTrue(bridge.handlers.last()(MacRemoteCommand.PLAY))
        backend.close()
        backend.close()
        assertEquals(listOf(0), buttons)
        assertEquals(2, bridge.removals)
        assertEquals(1, bridge.closes)
    }

    private class RecordingBridge : MacOsNowPlayingBackend.ObjcNowPlayingBridge {
        val handlers = mutableListOf<(MacRemoteCommand) -> Boolean>()
        var removals = 0
        var closes = 0

        override fun registerCommands(handler: (MacRemoteCommand) -> Boolean): Closeable {
            handlers += handler
            return Closeable { removals++ }
        }

        override fun updateNowPlaying(
            active: Boolean,
            title: String,
            subtitle: String,
            playbackRate: Double,
            playbackState: MacOsNowPlayingBackend.PlaybackState,
        ) = Unit

        override fun close() {
            closes++
        }
    }
}
