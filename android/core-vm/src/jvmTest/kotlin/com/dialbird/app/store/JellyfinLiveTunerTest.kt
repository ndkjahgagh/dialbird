package com.dialbird.app.store

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.player.api.SlotPlaybackStatus.BUFFERING
import com.dialbird.app.player.api.SlotPlaybackStatus.ENDED
import com.dialbird.app.player.api.SlotPlaybackStatus.ERROR
import com.dialbird.app.player.api.SlotPlaybackStatus.IDLE
import com.dialbird.app.player.api.SlotPlaybackStatus.READY
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Every test ends with [Fixture.assertAllReturned]: whatever was opened has been closed exactly once. */
@OptIn(ExperimentalCoroutinesApi::class)
class JellyfinLiveTunerTest {
    private class FakeServer : JellyfinLiveServer {
        val log = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        var openMs = 100L
        var closeMs = 10L
        var reachable = true
        var method = JellyfinPlayMethod.DIRECT_PLAY
        var refusal: IOException? = null
        var givesId = true

        override suspend fun open(
            config: JellyfinConfig,
            itemId: String,
            forceTranscode: Boolean,
            onOpened: (String) -> Unit,
        ): JellyfinPlaybackPlan {
            log += if (forceTranscode) "convert $itemId" else "open $itemId"
            delay(openMs)
            val id = "$itemId-${opened.size + 1}"
            if (givesId) {
                opened += id
                onOpened(id)
            }
            refusal?.let { throw it }
            return JellyfinPlaybackPlan(
                itemId = itemId, mediaSourceId = "ms", playSessionId = "session-$id", directPlayUrl = "https://media.example.com/$id",
                playMethod = if (forceTranscode) JellyfinPlayMethod.TRANSCODE else method,
            )
        }

        override suspend fun close(config: JellyfinConfig, liveStreamId: String): Boolean {
            log += "close $liveStreamId ${config.accessToken}"
            delay(closeMs)
            if (reachable) closed += liveStreamId
            return reachable
        }

        override suspend fun stopTranscode(config: JellyfinConfig, playSessionId: String) {
            log += "stop $playSessionId"
        }
    }

    private inner class Fixture(private val scope: TestScope, val prefs: InMemoryPreferencesStore = InMemoryPreferencesStore()) {
        val slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        val server = FakeServer()
        var account = JellyfinConfig(
            enabled = true, serverUrl = "https://media.example.com", userId = "user", accessToken = "token-a", deviceId = "device",
        )
        var nowMs = 1_000_000L
        val tuner = JellyfinLiveTuner(
            slots = slots, server = server, prefs = prefs, config = { account },
            requestFor = { ResolvedPlaybackRequest(it.effectiveStreamUrl(), "agent") },
            nowMs = { nowMs }, serial = StandardTestDispatcher(scope.testScheduler),
        )

        fun show(slot: Int, channel: String, status: SlotPlaybackStatus, connecting: Boolean = false) =
            slots.update { it + (slot to PlayerSlotState(slotId = slot, channelId = channel, status = status, isConnecting = connecting)) }

        fun request(slot: Int, channel: String) = tuner.prepare(slot, channel, ResolvedPlaybackRequest("jellyfin:$channel", "agent"))

        /** Opens [channel] as an engine does: it connects, then it plays the address it was given. */
        suspend fun play(slot: Int, channel: String): String {
            show(slot, channel, IDLE, connecting = true)
            val url = request(slot, channel).materializeAsync().url
            show(slot, channel, READY)
            scope.runCurrent()
            return url
        }

        fun pass(ms: Long) {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }

        fun saved() = prefs.getStringSet(JellyfinLiveTuner.PREF_OPEN_TUNERS)

        fun assertAllReturned() {
            pass(60_000L)
            assertEquals(server.opened.sorted(), server.closed.sorted())
            assertEquals(emptySet(), saved())
        }
    }

    @Test
    fun otherRequestsAreLeftAlone() = runTest {
        val request = ResolvedPlaybackRequest("https://cdn.example.com/1.ts", "agent")
        assertSame(request, Fixture(this).tuner.prepare(0, "one", request))
    }

    @Test
    fun preparingOpensNothingUntilThePlayerAsksForTheAddress() = runTest {
        val f = Fixture(this)
        f.request(0, "a")
        f.pass(60_000L)
        assertEquals(emptyList(), f.server.log)
        assertEquals("https://media.example.com/a-1", f.play(0, "a"))
        f.pass(3_600_000L)
        assertEquals(listOf("open a"), f.server.log)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun everyWayAPlayerStopsClosesTheTuner() = runTest {
        val stops = mapOf<String, Fixture.() -> Unit>(
            "slot released" to { slots.value = emptyMap() },
            "stopped" to { show(0, "a", IDLE) },
            "failed" to { show(0, "a", ERROR) },
            "ended" to { show(0, "a", ENDED) },
            "another channel" to { show(0, "b", READY) },
            "another channel connects" to { show(0, "b", IDLE, connecting = true) },
        )
        for ((name, stop) in stops) {
            val f = Fixture(this)
            f.play(0, "a")
            f.stop()
            f.pass(JellyfinLiveTuner.IDLE_GRACE_MS + 100L)
            assertEquals(listOf("a-1"), f.server.closed, name)
            f.assertAllReturned()
        }
    }

    @Test
    fun changingTheChannelReturnsTheTunerBeforeAskingForTheNext() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        f.play(0, "b")
        assertEquals(listOf("open a", "close a-1 token-a", "open b"), f.server.log)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun aServerThatIsSlowToCloseDelaysTheNextChannelOnlyBriefly() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        f.server.closeMs = 30_000L
        val before = testScheduler.currentTime
        f.play(0, "b")
        assertEquals(JellyfinLiveTuner.RELEASE_WAIT_MS + 100L, testScheduler.currentTime - before)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun aPlayerThatNeverStartsReturnsItsTuner() = runTest {
        val f = Fixture(this)
        f.request(0, "a").materializeAsync()
        f.pass(JellyfinLiveTuner.START_LIMIT_MS - 100L)
        assertEquals(emptyList(), f.server.closed)
        f.pass(200L)
        assertEquals(listOf("a-1"), f.server.closed)
        f.assertAllReturned()
    }

    @Test
    fun aBriefRebuildOfThePlayerKeepsTheTuner() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        repeat(3) {
            f.slots.value = emptyMap()
            f.pass(JellyfinLiveTuner.IDLE_GRACE_MS - 100L)
            f.show(0, "a", BUFFERING)
            f.pass(10_000L)
        }
        assertEquals(emptyList(), f.server.closed)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun openingTheSameChannelAgainReplacesItsTuner() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        f.play(0, "a")
        assertEquals(listOf("open a", "close a-1 token-a", "open a"), f.server.log)
        f.pass(60_000L)
        assertEquals(listOf("a-1"), f.server.closed)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun leavingAtAnyMomentWhileTheTunerOpensReturnsIt() = runTest {
        for (leaveAfterMs in listOf(0L, 1L, 50L, 99L, 100L, 101L)) {
            val f = Fixture(this)
            f.show(0, "a", IDLE, connecting = true)
            val caller = async { f.request(0, "a").materializeAsync() }
            f.pass(leaveAfterMs)
            f.slots.value = emptyMap()
            caller.cancelAndJoin()
            f.assertAllReturned()
            assertTrue(f.server.opened.size <= 1)
        }
    }

    @Test
    fun zappingFasterThanTheServerReturnsEveryTuner() = runTest {
        for (stepMs in listOf(0L, 1L, 30L, 100L, 150L, 2_050L)) {
            val f = Fixture(this)
            f.server.closeMs = 500L
            var caller: Job? = null
            for (channel in listOf("a", "b", "c", "a", "d")) {
                caller?.cancel()
                f.show(0, channel, IDLE, connecting = true)
                caller = async { f.request(0, channel).materializeAsync() }
                f.pass(stepMs)
            }
            f.pass(5_000L)
            f.show(0, "d", READY)
            f.pass(60_000L)
            assertEquals(listOf("d"), (f.server.opened - f.server.closed.toSet()).map { it.substringBefore('-') }, "$stepMs")
            f.slots.value = emptyMap()
            f.assertAllReturned()
        }
    }

    @Test
    fun aCallerThatWasReplacedWithoutBeingCancelledDoesNotKeepItsTuner() = runTest {
        val f = Fixture(this)
        f.show(0, "a", IDLE, connecting = true)
        val first = async { runCatching { f.request(0, "a").materializeAsync() } }
        f.pass(50L)
        f.play(0, "b")
        assertTrue(first.await().isFailure)
        assertEquals(listOf("a-1"), f.server.closed)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun aRefusedReplyReturnsTheTunerItOpened() = runTest {
        val f = Fixture(this)
        f.server.refusal = IOException("cannot be played")
        assertFailsWith<IOException> { f.request(0, "a").materializeAsync() }
        f.pass(100L)
        assertEquals(listOf("a-1"), f.server.closed)
        f.assertAllReturned()
    }

    @Test
    fun aServerWithoutATunerIdLeavesNothingToClose() = runTest {
        val f = Fixture(this)
        f.server.givesId = false
        f.server.method = JellyfinPlayMethod.TRANSCODE
        f.play(0, "a")
        f.slots.value = emptyMap()
        f.assertAllReturned()
        assertEquals(1, f.server.log.count { it.startsWith("stop ") })
        assertEquals(0, f.server.log.count { it.startsWith("close ") })
    }

    @Test
    fun aConversionIsStoppedToo() = runTest {
        val f = Fixture(this)
        f.server.method = JellyfinPlayMethod.TRANSCODE
        f.play(0, "a")
        f.slots.value = emptyMap()
        f.assertAllReturned()
        assertEquals(listOf("open a", "close a-1 token-a", "stop session-a-1"), f.server.log)
    }

    @Test
    fun aStreamThatFailsIsAskedForAsAConversionOnlyOnThatChannel() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        f.show(0, "a", ERROR)
        f.pass(100L)
        f.play(0, "a")
        f.play(0, "b")
        f.play(0, "a")
        assertEquals(listOf("open a", "convert a", "open b", "open a"), f.server.log.filter { it.startsWith("open") || it.startsWith("convert") })
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun twoTilesHoldTheirOwnTuners() = runTest {
        val f = Fixture(this)
        f.play(1, "a")
        f.play(2, "a")
        f.play(3, "b")
        f.pass(60_000L)
        assertEquals(emptyList(), f.server.closed)
        f.slots.update { it - 2 }
        f.pass(3_000L)
        assertEquals(listOf("a-2"), f.server.closed)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun aPlayerThatJustStoppedGivesItsTunerToAnotherAtOnce() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        f.slots.value = emptyMap()
        f.play(1, "a")
        assertEquals(listOf("open a", "close a-1 token-a", "open a"), f.server.log)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun aTunerThatIsStillClosingIsWaitedFor() = runTest {
        val f = Fixture(this)
        f.server.closeMs = 1_000L
        f.play(0, "a")
        f.tuner.closeAll()
        runCurrent()
        assertEquals("close a-1 token-a", f.server.log.last())
        val before = testScheduler.currentTime
        f.play(1, "b")
        assertTrue(testScheduler.currentTime - before >= 1_000L)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun closingEverythingUsesTheAccountThatOpenedEach() = runTest {
        val f = Fixture(this)
        f.play(1, "a")
        f.show(2, "b", IDLE, connecting = true)
        val opening = async { runCatching { f.request(2, "b").materializeAsync() } }
        f.pass(50L)
        f.account = f.account.copy(accessToken = "token-b")
        f.tuner.closeAll().join()
        assertEquals(setOf("a-1", "b-2"), f.server.closed.toSet())
        assertTrue(opening.await().isFailure)
        assertEquals(listOf("close a-1 token-a", "close b-2 token-a"), f.server.log.filter { it.startsWith("close") }.sorted())
        f.assertAllReturned()
    }

    @Test
    fun shuttingDownClosesTunersAndOpensNoMore() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        f.tuner.shutdown()
        f.pass(1_000L)
        assertEquals(listOf("a-1"), f.server.closed)
        assertTrue(runCatching { f.request(0, "b").materializeAsync() }.isFailure)
        assertEquals(1, f.server.opened.size)
        f.assertAllReturned()
    }

    @Test
    fun aTunerLeftByAnEarlierRunIsClosedOnTheNextStartOrChannel() = runTest {
        for (nextRun in listOf<suspend Fixture.() -> Unit>({ tuner.closeLeftovers().join() }, { play(0, "b") })) {
            val killed = Fixture(this)
            killed.play(0, "a")
            assertTrue(killed.saved().single().endsWith(" https://media.example.com a-1"))
            assertTrue("token" !in killed.saved().single())
            val f = Fixture(this, killed.prefs)
            f.nextRun()
            assertEquals("close a-1 token-a", f.server.log.first())
            f.slots.value = emptyMap()
            f.pass(60_000L)
            assertEquals(emptySet(), f.saved())
        }
    }

    @Test
    fun failedCloseIsRetriedAfterTheServerRecovers() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        f.server.reachable = false
        f.slots.value = emptyMap()
        f.pass(3_000L)
        assertEquals(1, f.saved().size)
        f.server.reachable = true
        f.pass(6_000L)
        f.assertAllReturned()
    }

    @Test
    fun leftoversWaitForTheirServerButNotForever() = runTest {
        val f = Fixture(this)
        f.play(0, "a")
        f.tuner.closeLeftovers().join()
        assertEquals(emptyList(), f.server.closed, "a tuner in use is not a leftover")
        f.server.reachable = false
        f.slots.value = emptyMap()
        f.pass(3_000L)
        assertEquals(1, f.saved().size)

        val home = f.account
        f.account = home.copy(serverUrl = "https://other.example.com")
        val attempts = f.server.log.size
        f.tuner.closeLeftovers().join()
        assertEquals(attempts, f.server.log.size, "another server is not asked")
        assertEquals(1, f.saved().size)

        f.account = home
        f.tuner.closeLeftovers().join()
        assertEquals(1, f.saved().size)
        f.server.reachable = true
        f.tuner.closeLeftovers().join()
        f.assertAllReturned()

        f.play(0, "b")
        f.server.reachable = false
        f.slots.value = emptyMap()
        f.pass(3_000L)
        f.nowMs += JellyfinLiveTuner.LEFTOVER_LIFETIME_MS + 1L
        f.tuner.closeLeftovers().join()
        assertEquals(emptySet(), f.saved())
    }
}
