package com.dialbird.app.store

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.jellyfin.JellyfinPlayMethod
import com.dialbird.app.jellyfin.JellyfinPlaybackPlan
import com.dialbird.app.player.PlaybackRecoveryAction
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.player.api.SlotPlaybackStatus.IDLE
import com.dialbird.app.player.api.SlotPlaybackStatus.READY
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/**
 * Permanent regression suite for T03 (converted from AuditDeepTuner):
 * slow Jellyfin Live TV tuner release must retain the fast 2s first attempt for multi-tuner servers
 * while waiting for active same-account releases and retrying once on 1-tuner capacity exhaustion.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class T03JellyfinLiveTunerRegressionTest {

    private class CapacityFakeServer(var maxTuners: Int = 1) : JellyfinLiveServer {
        val log = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        var openMs = 100L
        var closeMs = 10L
        var externalBusy = false
        var partialFailFirstForItem: String? = null
        private var partialFailedOnce = false

        override suspend fun open(
            config: JellyfinConfig,
            itemId: String,
            forceTranscode: Boolean,
            onOpened: (String) -> Unit,
        ): JellyfinPlaybackPlan {
            log += if (forceTranscode) "convert $itemId" else "open $itemId"
            if (partialFailFirstForItem == itemId && !partialFailedOnce) {
                partialFailedOnce = true
                val partialId = "$itemId-partial-${opened.size + 1}"
                opened += partialId
                onOpened(partialId)
                throw IOException("fixture quota reached after partial open")
            }
            val activeCount = opened.count { it !in closed }
            if (externalBusy || activeCount >= maxTuners) {
                throw IOException("fixture quota reached")
            }
            delay(openMs)
            val id = "$itemId-${opened.size + 1}"
            opened += id
            onOpened(id)
            return JellyfinPlaybackPlan(
                itemId = itemId,
                mediaSourceId = "ms",
                playSessionId = "session-$id",
                directPlayUrl = "https://media.example.com/$id",
                playMethod = if (forceTranscode) JellyfinPlayMethod.TRANSCODE else JellyfinPlayMethod.DIRECT_PLAY,
            )
        }

        override suspend fun close(config: JellyfinConfig, liveStreamId: String): Boolean {
            log += "close $liveStreamId ${config.accessToken}"
            delay(closeMs)
            closed += liveStreamId
            return true
        }

        override suspend fun stopTranscode(config: JellyfinConfig, playSessionId: String) {
            log += "stop $playSessionId"
        }
    }

    private inner class Fixture(
        private val scope: TestScope,
        maxTuners: Int = 1,
        val prefs: InMemoryPreferencesStore = InMemoryPreferencesStore(),
    ) {
        val slots = MutableStateFlow<Map<Int, PlayerSlotState>>(emptyMap())
        val server = CapacityFakeServer(maxTuners = maxTuners)
        val waitingEvents = mutableListOf<Boolean>()
        val recoveryActions = mutableListOf<Pair<PlaybackRecoveryAction, String>>()
        var account = JellyfinConfig(
            enabled = true,
            serverUrl = "https://media.example.com",
            userId = "user-a",
            accessToken = "token-a",
            deviceId = "device-1",
        )
        var nowMs = 1_000_000L
        val tuner = JellyfinLiveTuner(
            slots = slots,
            server = server,
            prefs = prefs,
            config = { account },
            requestFor = { ResolvedPlaybackRequest(it.effectiveStreamUrl(), "agent") },
            nowMs = { nowMs },
            serial = StandardTestDispatcher(scope.testScheduler),
            onWaitingForPreviousTuner = { waitingEvents += it },
            onRecoveryAction = { action, detail -> recoveryActions += action to detail },
        )

        fun show(slot: Int, channel: String, status: SlotPlaybackStatus, connecting: Boolean = false) =
            slots.update { it + (slot to PlayerSlotState(slotId = slot, channelId = channel, status = status, isConnecting = connecting)) }

        fun request(slot: Int, channel: String) =
            tuner.prepare(slot, channel, ResolvedPlaybackRequest("jellyfin:$channel", "agent"))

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

        fun assertAllReturned(drainMs: Long = 90_000L) {
            pass(drainMs)
            assertEquals(server.opened.sorted(), server.closed.sorted(), "every opened tuner must be closed exactly once")
            assertEquals(emptySet(), prefs.getStringSet(JellyfinLiveTuner.PREF_OPEN_TUNERS))
            assertFalse(tuner.waitingForPreviousTuner.value)
            assertNull(tuner.statusMessage.value)
        }
    }

    @Test
    fun oneTunerFastCloseOpensNextChannelQuickly() = runTest {
        val f = Fixture(this, maxTuners = 1)
        f.play(0, "a")
        f.server.closeMs = 10L
        val before = testScheduler.currentTime
        val url = f.play(0, "b")
        assertEquals("https://media.example.com/b-2", url)
        assertEquals(110L, testScheduler.currentTime - before)
        assertTrue(f.waitingEvents.isEmpty(), "fast close completes within RELEASE_WAIT_MS without waiting UI")
        assertTrue(f.recoveryActions.isEmpty())
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun oneTunerSlowCloseWaitsOnQuotaFailureEmitsStatusAndRetriesOnce() = runTest {
        val f = Fixture(this, maxTuners = 1)
        f.play(0, "a")
        f.server.closeMs = 30_000L
        val before = testScheduler.currentTime

        f.show(0, "b", IDLE, connecting = true)
        val pending = async { f.request(0, "b").materializeAsync().url }

        // After RELEASE_WAIT_MS (2s), attempt 1 hits 1-tuner quota and enters waiting state.
        f.pass(JellyfinLiveTuner.RELEASE_WAIT_MS + 100L)
        assertTrue(f.tuner.waitingForPreviousTuner.value, "must surface waitingForPreviousTuner while awaiting slow close")
        assertEquals(JellyfinLiveTuner.STATUS_WAITING_FOR_PREVIOUS_TUNER, f.tuner.statusMessage.value)
        assertEquals(listOf(true), f.waitingEvents)
        assertEquals(
            listOf(PlaybackRecoveryAction.TUNER_RELEASE_WAIT to "waiting_for_previous_tuner"),
            f.recoveryActions,
        )

        val url = pending.await()
        f.show(0, "b", READY)
        runCurrent()

        assertEquals("https://media.example.com/b-2", url)
        assertEquals(30_100L, testScheduler.currentTime - before)
        assertEquals(listOf(true, false), f.waitingEvents)
        assertFalse(f.tuner.waitingForPreviousTuner.value)
        assertNull(f.tuner.statusMessage.value)
        assertEquals(listOf("open a", "close a-1 token-a", "open b", "open b"), f.server.log)
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun twoTunerServerWithSlowCloseStillOpensAfterBoundedWait() = runTest {
        val f = Fixture(this, maxTuners = 2)
        f.play(0, "a")
        f.server.closeMs = 30_000L
        val before = testScheduler.currentTime

        val url = f.play(0, "b")
        assertEquals("https://media.example.com/b-2", url)
        assertEquals(JellyfinLiveTuner.RELEASE_WAIT_MS + 100L, testScheduler.currentTime - before)
        assertTrue(f.waitingEvents.isEmpty(), "spare tuner must not wait 30s or emit waiting status")
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun hungCloseExceedingGracePeriodFailsWithTunerBusyExceptionWithoutDecoderFallback() = runTest {
        val f = Fixture(this, maxTuners = 1)
        f.play(0, "a")
        f.server.closeMs = 60_000L
        val before = testScheduler.currentTime

        f.show(0, "b", IDLE, connecting = true)
        val err = assertFailsWith<JellyfinTunerBusyException> {
            f.request(0, "b").materializeAsync()
        }
        assertTrue(err.message.orEmpty().contains("busy", ignoreCase = true))
        assertEquals(JellyfinLiveTuner.RELEASE_WAIT_MS + JellyfinLiveTuner.CLOSE_GRACE_WAIT_MS, testScheduler.currentTime - before)
        assertEquals(listOf(true, false), f.waitingEvents)
        assertTrue(f.tuner.isTunerBusy(0))
        assertTrue(f.tuner.couldNotOpen(0))
        assertTrue(f.server.log.none { it.startsWith("convert ") }, "tuner exhaustion must never trigger transcode/decoder conversion")

        f.slots.value = emptyMap()
        f.assertAllReturned(drainMs = 90_000L)
    }

    @Test
    fun zapAwayAToBToCWhileWaitingCancelsBAndOpensC() = runTest {
        val f = Fixture(this, maxTuners = 1)
        f.play(0, "a")
        f.server.closeMs = 30_000L

        f.show(0, "b", IDLE, connecting = true)
        val channelB = async { runCatching { f.request(0, "b").materializeAsync().url } }

        // B enters grace wait after RELEASE_WAIT_MS.
        f.pass(5_000L)
        assertTrue(f.tuner.waitingForPreviousTuner.value)

        // User zaps to C without explicitly cancelling B's coroutine.
        f.show(0, "c", IDLE, connecting = true)
        val channelC = async { f.request(0, "c").materializeAsync().url }

        val bResult = channelB.await()
        assertTrue(bResult.isFailure)
        assertTrue(bResult.exceptionOrNull() is CancellationException)

        val cUrl = channelC.await()
        f.show(0, "c", READY)
        runCurrent()
        assertEquals("https://media.example.com/c-2", cUrl)
        assertTrue(f.server.opened.none { it.startsWith("b-") }, "aborted channel B must never acquire a tuner")
        assertEquals(listOf("a-1", "c-2"), f.server.opened)

        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun userCancellationWhileWaitingAbortsWithoutOpeningNextChannel() = runTest {
        val f = Fixture(this, maxTuners = 1)
        f.play(0, "a")
        f.server.closeMs = 30_000L

        f.show(0, "b", IDLE, connecting = true)
        val caller = async { f.request(0, "b").materializeAsync() }
        f.pass(5_000L)
        assertTrue(f.tuner.waitingForPreviousTuner.value)

        f.slots.value = emptyMap()
        caller.cancelAndJoin()
        f.pass(100L)
        assertFalse(f.tuner.waitingForPreviousTuner.value)
        assertNull(f.tuner.statusMessage.value)

        f.assertAllReturned()
        assertEquals(listOf("a-1"), f.server.opened, "cancelled channel B must never retry after A closes")
    }

    @Test
    fun accountChangeWhileWaitingAbortsPendingChannelWithoutRetry() = runTest {
        val f = Fixture(this, maxTuners = 1)
        f.play(0, "a")
        f.server.closeMs = 30_000L

        f.show(0, "b", IDLE, connecting = true)
        val pendingB = async { runCatching { f.request(0, "b").materializeAsync() } }
        f.pass(5_000L)
        assertTrue(f.tuner.waitingForPreviousTuner.value)

        // User switches account while B is waiting for A's tuner to close.
        f.account = f.account.copy(userId = "user-b", accessToken = "token-b")

        val bOutcome = pendingB.await()
        assertTrue(bOutcome.isFailure)
        assertTrue(bOutcome.exceptionOrNull() is CancellationException)
        assertEquals(listOf("a-1"), f.server.opened, "old account must not retry B after account switch")
        assertEquals(listOf("close a-1 token-a"), f.server.log.filter { it.startsWith("close ") })

        f.slots.value = emptyMap()
        f.assertAllReturned()
    }

    @Test
    fun busyServerWithZeroPendingReleasesFailsImmediatelyWithTunerBusyException() = runTest {
        val f = Fixture(this, maxTuners = 1)
        f.server.externalBusy = true
        val before = testScheduler.currentTime

        f.show(0, "a", IDLE, connecting = true)
        val err = assertFailsWith<JellyfinTunerBusyException> {
            f.request(0, "a").materializeAsync()
        }
        assertTrue(err.message.orEmpty().contains("busy", ignoreCase = true))
        assertEquals(0L, testScheduler.currentTime - before, "must fail immediately when no local release is active")
        assertTrue(f.waitingEvents.isEmpty())
        assertTrue(f.tuner.isTunerBusy(0))
        assertTrue(f.tuner.couldNotOpen(0))
        assertTrue(f.server.opened.isEmpty())
        f.assertAllReturned()
    }

    @Test
    fun partialIdOpenedBeforeAttemptOneQuotaFailureIsClosedBeforeRetry() = runTest {
        val f = Fixture(this, maxTuners = 1)
        f.play(0, "a")
        f.server.closeMs = 5_000L
        f.server.partialFailFirstForItem = "b"

        val url = f.play(0, "b")
        assertEquals("https://media.example.com/b-3", url)
        assertTrue("b-partial-2" in f.server.closed, "partial ID from failed attempt 1 must be closed before retry")
        f.slots.value = emptyMap()
        f.assertAllReturned()
    }
}
