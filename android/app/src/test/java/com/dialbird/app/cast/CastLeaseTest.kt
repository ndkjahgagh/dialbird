package com.dialbird.app.cast

import com.dialbird.app.data.sync.PlaybackActivityGate
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.vm.core.CastPrefs
import com.google.android.gms.cast.MediaStatus
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CastLeaseTest {
    private class FakePrefs(var sid: String?, var json: String?) : CastPrefs {
        override fun lastCastSessionId() = sid
        override fun lastCastRefJson() = json
        var unreachable: String? = null
        override fun clearLastCastRef() { sid = null; json = null; unreachable = null }
        override fun putLastCastRef(json: String, sessionId: String) {
            this.json = json
            sid = sessionId
            unreachable = null
        }
        override fun unreachableCastSessionId() = unreachable
        override fun markCastSessionUnreachable(sessionId: String) { unreachable = sessionId }
        override fun isCastWarningAcknowledged(scopeKey: String) = false
        override fun acknowledgeCastWarning(scopeKey: String) = Unit
    }

    private class FakeSession : UnattendedCastSession {
        var ends = 0
        var closes = 0
        override fun end() { ends++ }
        override fun close() { closes++ }
    }

    private val capacity = StreamCapacity()
    private val lease = CastLease(capacity)
    private val session = FakeSession()
    private val prefs = FakePrefs("sid-1", """{"type":"live","channelId":"c1","sourceId":"s1"}""")
    private val connects = mutableListOf<String>()

    @Before fun setUp() = reset()
    @After fun tearDown() = reset()

    private fun reset() {
        PlaybackActivityGate.resetForTests()
        ViewerTransport.resetForTests()
    }

    private suspend fun reclaim(recording: ProviderQuota, limit: Int = recording.limit, running: Boolean = true) =
        lease.reclaim(
            prefs = prefs,
            recording = recording,
            quotaFor = { ProviderQuota(it, limit) },
        ) { sessionId, ref ->
            connects += "$sessionId:${ref.channelId}"
            val watcher: CastSessionWatcher = { session }
            watcher.takeIf { running }
        }

    @Test
    fun recordingEndsACastThatOutlivedTheProcessAndWaitsForItToClose() = runBlocking {
        val quota = ProviderQuota("s1", 1)
        reclaim(quota)
        assertEquals(listOf("sid-1:c1"), connects)
        assertTrue(capacity.owns(lease.owner))
        assertTrue(PlaybackActivityGate.isPlaybackActiveNow())

        assertTrue(capacity.record(Any(), quota))
        assertEquals(1, session.ends)
        assertEquals(1, session.closes)
        assertNull(prefs.sid)
        assertFalse(PlaybackActivityGate.isPlaybackActiveNow())
        assertNull(withTimeoutOrNull(100L) { ViewerTransport.awaitHandoff("s1") })
    }

    @Test
    fun persistedCastIsLeftAloneWhenItCannotCollideWithTheRecording() = runBlocking {
        reclaim(ProviderQuota("other", 1))
        reclaim(ProviderQuota("s1", 2))
        prefs.clearLastCastRef()
        reclaim(ProviderQuota("s1", 1))
        assertTrue(connects.isEmpty())
        assertEquals(0, capacity.totalUsage())
    }

    @Test
    fun aSessionThatIsGoneTakesNoConnectionAndKeepsTheSavedReference() = runBlocking {
        reclaim(ProviderQuota("s1", 1), running = false)
        assertEquals(1, connects.size)
        assertEquals(0, capacity.totalUsage())
        assertEquals("sid-1", prefs.sid)
        assertFalse(PlaybackActivityGate.isPlaybackActiveNow())
    }

    @Test
    fun aSessionThatIsGoneDelaysOnlyTheFirstRecording() = runBlocking {
        val quota = ProviderQuota("s1", 1)
        reclaim(quota, running = false)
        reclaim(quota, running = false)
        assertEquals(1, connects.size)
        assertEquals("sid-1", prefs.sid)

        prefs.putLastCastRef(checkNotNull(prefs.json), "sid-1")
        reclaim(quota)
        assertEquals(2, connects.size)
        assertTrue(capacity.owns(lease.owner))
    }

    @Test
    fun aCancelledReconnectIsTriedAgain() = runBlocking {
        val quota = ProviderQuota("s1", 1)
        assertNull(
            withTimeoutOrNull(50L) {
                lease.reclaim(prefs, quota, quotaFor = { quota }) { _, _ -> awaitCancellation() }
            },
        )
        reclaim(quota)
        assertEquals(1, connects.size)
        assertTrue(capacity.owns(lease.owner))
    }

    @Test
    fun aCastHeldByAControllerIsNotReconnected() = runBlocking {
        var paused = 0
        val quota = ProviderQuota("s1", 1)
        assertTrue(lease.acquire(this@CastLeaseTest, quota) { paused++ })
        reclaim(quota)
        assertTrue(connects.isEmpty())
        assertTrue(capacity.record(Any(), quota))
        assertEquals(1, paused)
        assertEquals(0, session.ends)
    }

    @Test
    fun receiverReplacementCannotBeStoppedByAnOldLease() {
        assertTrue(matchesUnattendedSession("original", "original", sameInstance = false))
        assertFalse(matchesUnattendedSession("original", "replacement", sameInstance = true))
        assertFalse(matchesUnattendedSession(null, null, sameInstance = false))
        assertTrue(matchesUnattendedSession("original", null, sameInstance = true))
        val tracker = UnattendedMediaTracker("same-content", "our-load")
        assertTrue(tracker.isOurs(MediaStatus.PLAYER_STATE_PLAYING, "same-content"))
        assertFalse(tracker.isFinished(MediaStatus.PLAYER_STATE_PLAYING, "same-content", "our-load"))
        assertFalse(tracker.isOurs(MediaStatus.PLAYER_STATE_PLAYING, "same-content", "new-load"))
        assertTrue(tracker.isFinished(MediaStatus.PLAYER_STATE_PLAYING, "same-content", "new-load"))
    }

    @Test
    fun trackerIgnoresStatusFromBeforeOurMediaAndDetectsItsEnd() {
        val tracker = UnattendedMediaTracker("ours")
        assertFalse(tracker.isFinished(MediaStatus.PLAYER_STATE_IDLE, ""))
        assertFalse(tracker.isFinished(MediaStatus.PLAYER_STATE_PLAYING, "previous"))
        assertFalse(tracker.isFinished(MediaStatus.PLAYER_STATE_BUFFERING, "ours"))
        assertFalse(tracker.isFinished(MediaStatus.PLAYER_STATE_UNKNOWN, ""))
        assertTrue(tracker.isFinished(MediaStatus.PLAYER_STATE_PLAYING, "someone-else"))
        assertTrue(tracker.isFinished(MediaStatus.PLAYER_STATE_IDLE, "ours"))
    }
}
