package com.dialbird.app.plex

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlexActivityEventsTest {
    private val stream = PlexActivityEvents("self")

    private fun event(state: String, id: String = "remote", type: String = "playing"): Boolean {
        stream.accept("event: message")
        stream.accept("""data: {"NotificationContainer":{"type":"$type","PlaySessionStateNotification":[""")
        stream.accept("""data: {"state":"$state","clientIdentifier":"$id"}]}}""")
        return stream.accept("")
    }

    @Test fun singleObjectServerSentEvent() {
        stream.accept("""data: {"PlaySessionStateNotification":{"state":"stopped","clientIdentifier":"remote"}}""")
        assertTrue(stream.accept(""))
        stream.accept("""data: {"PlaySessionStateNotification":{"state":"stopped","clientIdentifier":"self"}}""")
        assertFalse(stream.accept(""))
    }

    @Test fun onlyRemotePlaybackStopsInvalidate() {
        assertFalse(event("playing"))
        assertFalse(event("paused"))
        assertFalse(event("stopped", "self"))
        assertFalse(event("stopped", type = "timeline"))
        assertTrue(event("stopped"))
        assertFalse(stream.accept(""))
    }

    @Test fun malformedFramesCannotContaminateTheNextEvent() {
        stream.accept("data: {broken")
        assertFalse(stream.accept(""))
        stream.accept("data: " + " ".repeat(PlexActivityEvents.MAX_FRAME))
        assertFalse(event("stopped"))
        assertTrue(event("stopped"))
    }
}
