package com.dialbird.app.data.db

import com.dialbird.app.recording.Recording
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * D-05: two [DialbirdDatabase] instances on one file stand in for the Desktop GUI and the out-of-process
 * DVR agent. Writes made by the "agent" instance must reach the "GUI" instance's Room observers.
 */
class CrossProcessRecordingInvalidatorTest {
    private fun recording(id: String) = Recording(
        id = id,
        channelId = "ch-1",
        sourceId = "src-1",
        channelTitle = "Channel 1",
        groupKey = "news",
        feedKey = "ch-1",
        title = "Evening News",
        startMs = 1_000_000L,
        endMs = 2_000_000L,
        status = Recording.SCHEDULED,
    )

    @Test
    fun agentStatusTransitionsReachGuiObserversOnlyThroughInvalidator() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-inval-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        val gui = DialbirdDatabase.buildJvmDatabase(dbFile)
        val agent = DialbirdDatabase.buildJvmDatabase(dbFile)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val invalidator = CrossProcessRecordingInvalidator(gui, dbFile, pollIntervalMs = 60_000L)
        try {
            gui.recordingDao().insert(recording("rec-1"))
            val latest = MutableStateFlow<List<Recording>?>(null)
            scope.launch { gui.recordingDao().observe().collect { latest.value = it } }
            withTimeout(10_000L) { latest.first { it?.singleOrNull()?.status == Recording.SCHEDULED } }

            assertFalse(invalidator.pollOnce(), "first poll only records the baseline")

            // "Agent" claims the recording in its own Room instance.
            assertEquals(1, agent.recordingDao().transitionWithCode("rec-1", Recording.SCHEDULED, Recording.ACTIVE))

            // Without cross-process invalidation the GUI observer stays stale (the original D-05 defect).
            val staleWindow = withTimeoutOrNull(750L) {
                latest.first { it?.singleOrNull()?.status == Recording.ACTIVE }
            }
            assertNull(staleWindow, "Room alone must not see another instance's write; otherwise this test is vacuous")

            assertTrue(invalidator.pollOnce(), "external write must be detected and propagated")
            withTimeout(10_000L) { latest.first { it?.singleOrNull()?.status == Recording.ACTIVE } }

            // Agent completes the capture; the GUI follows again.
            assertEquals(1, agent.recordingDao().transitionWithCode("rec-1", Recording.ACTIVE, Recording.COMPLETE))
            assertTrue(invalidator.pollOnce())
            withTimeout(10_000L) { latest.first { it?.singleOrNull()?.status == Recording.COMPLETE } }

            // The nudge itself is net-zero: no sentinel is left behind and the next poll does not loop.
            assertFalse(invalidator.pollOnce(), "the invalidator's own net-zero write must not re-trigger itself")
            val rows = gui.recordingDao().getAll()
            assertEquals(listOf("rec-1"), rows.map { it.id })
            assertNull(agent.recordingDao().find(CrossProcessRecordingInvalidator.SENTINEL_ID))
        } finally {
            invalidator.close()
            scope.cancel()
            gui.close()
            agent.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun unrelatedTableWritesDoNotTriggerARecordingsNudge() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-inval-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        val gui = DialbirdDatabase.buildJvmDatabase(dbFile)
        val agent = DialbirdDatabase.buildJvmDatabase(dbFile)
        val invalidator = CrossProcessRecordingInvalidator(gui, dbFile, pollIntervalMs = 60_000L)
        try {
            gui.recordingDao().insert(recording("rec-2"))
            assertFalse(invalidator.pollOnce())
            agent.userProfileDao().upsert(UserProfileEntity(id = "kids-xproc", name = "Kids"))
            assertFalse(invalidator.pollOnce(), "only recordings content changes should be replayed")
            agent.recordingDao().insert(recording("rec-3").copy(channelId = "ch-2"))
            assertTrue(invalidator.pollOnce())
        } finally {
            invalidator.close()
            gui.close()
            agent.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingDatabaseFileIsNotCreatedByThePoller() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-inval-").toFile()
        val dbFile = dir.resolve("absent.db")
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val invalidator = CrossProcessRecordingInvalidator(db, dbFile, pollIntervalMs = 60_000L)
        try {
            assertFalse(invalidator.pollOnce())
            assertFalse(dbFile.exists())
        } finally {
            invalidator.close()
            db.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun transientNudgeFailureDoesNotSwallowTheInvalidation() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-inval-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        val gui = DialbirdDatabase.buildJvmDatabase(dbFile)
        val agent = DialbirdDatabase.buildJvmDatabase(dbFile)
        var failNextNudge = false
        var nudges = 0
        val invalidator = CrossProcessRecordingInvalidator(
            db = gui,
            dbFile = dbFile,
            pollIntervalMs = 60_000L,
            driver = androidx.sqlite.driver.bundled.BundledSQLiteDriver(),
            nudgeOverride = {
                if (failNextNudge) {
                    failNextNudge = false
                    throw IllegalStateException("database is locked (SQLITE_BUSY)")
                }
                nudges++
            },
        )
        try {
            gui.recordingDao().insert(recording("rec-busy"))
            assertFalse(invalidator.pollOnce(), "baseline")

            assertEquals(1, agent.recordingDao().transitionWithCode("rec-busy", Recording.SCHEDULED, Recording.ACTIVE))
            failNextNudge = true
            val failure = runCatching { invalidator.pollOnce() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException, "the busy nudge failure surfaces to the poll loop")
            assertEquals(0, nudges)

            // The next poll must replay the same change instead of treating it as already seen.
            assertTrue(invalidator.pollOnce(), "a change whose nudge failed must be retried")
            assertEquals(1, nudges)
            assertFalse(invalidator.pollOnce(), "once replayed, the change is not replayed again")
            assertEquals(1, nudges)
        } finally {
            invalidator.close()
            gui.close()
            agent.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun closeAndAwaitStopsThePollerBeforeTheDatabaseCloses() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-inval-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        val gui = DialbirdDatabase.buildJvmDatabase(dbFile)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val invalidator = CrossProcessRecordingInvalidator(gui, dbFile, pollIntervalMs = 10L)
        try {
            gui.recordingDao().insert(recording("rec-close"))
            val job = invalidator.start(scope)
            assertTrue(invalidator.closeAndAwait(5_000L), "the poller must stop within the timeout")
            assertTrue(job.isCompleted, "no poll or nudge may still be running when the database is closed")
            assertFalse(invalidator.pollOnce(), "a closed invalidator never polls again")
        } finally {
            scope.cancel()
            gui.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun closeAndAwaitWaitsForANudgeInFlightBeforeReturning() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-inval-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        val gui = DialbirdDatabase.buildJvmDatabase(dbFile)
        val agent = DialbirdDatabase.buildJvmDatabase(dbFile)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val nudgeEntered = CompletableDeferred<Unit>()
        val releaseNudge = CompletableDeferred<Unit>()
        val nudgeFinished = AtomicBoolean(false)
        val invalidator = CrossProcessRecordingInvalidator(
            db = gui,
            dbFile = dbFile,
            pollIntervalMs = 10L,
            driver = androidx.sqlite.driver.bundled.BundledSQLiteDriver(),
            nudgeOverride = {
                nudgeEntered.complete(Unit)
                // Like a Room write transaction that is already committing: cancellation does not cut it short.
                withContext(NonCancellable) { releaseNudge.await() }
                nudgeFinished.set(true)
            },
        )
        try {
            gui.recordingDao().insert(recording("rec-inflight"))
            val job = invalidator.start(scope)
            // Keep changing the table from the "agent" until the poller has a baseline and replays a change.
            var n = 0
            while (withTimeoutOrNull(100L) { nudgeEntered.await() } == null) {
                assertTrue(n < 100, "the poller never replayed an agent-side change")
                agent.recordingDao().insert(recording("rec-agent-${n++}").copy(channelId = "ch-agent-$n"))
            }

            val returned = AtomicBoolean(false)
            val closeResult = AtomicReference<Boolean?>(null)
            val closer = thread(name = "close-and-await") {
                closeResult.set(invalidator.closeAndAwait(10_000L))
                returned.set(true)
            }
            closer.join(500L)
            assertFalse(returned.get(), "closeAndAwait must not return while a nudge is still writing to the database")
            assertFalse(job.isCompleted)

            releaseNudge.complete(Unit)
            closer.join(10_000L)
            assertTrue(returned.get())
            assertEquals(true, closeResult.get(), "the poller stopped within the timeout")
            assertTrue(nudgeFinished.get(), "the nudge in flight completed before closeAndAwait returned")
            assertTrue(job.isCompleted, "nothing runs against the database once it is closed next")
        } finally {
            releaseNudge.complete(Unit)
            invalidator.close()
            scope.cancel()
            gui.close()
            agent.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun finalCommitDuringNudgeStillChangesTheNextPoll() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-race-").toFile()
        val file = dir.resolve("dialbird.db")
        val gui = DialbirdDatabase.buildJvmDatabase(file)
        val agent = DialbirdDatabase.buildJvmDatabase(file)
        var calls = 0
        val invalidator = CrossProcessRecordingInvalidator(gui, file, pollIntervalMs = 60_000L,
            driver = androidx.sqlite.driver.bundled.BundledSQLiteDriver(), nudgeOverride = {
            if (++calls == 1) {
                assertEquals(1, agent.recordingDao().transitionWithCode("race", Recording.ACTIVE, Recording.COMPLETE))
            }
        })
        try {
            gui.recordingDao().insert(recording("race"))
            assertFalse(invalidator.pollOnce())
            agent.recordingDao().transitionWithCode("race", Recording.SCHEDULED, Recording.ACTIVE)
            assertTrue(invalidator.pollOnce())
            assertTrue(invalidator.pollOnce())
            assertFalse(invalidator.pollOnce())
            assertEquals(2, calls)
        } finally {
            invalidator.close()
            gui.close()
            agent.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun selfNudgeDoesNotTriggerFollowUpNotification() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-self-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        val gui = DialbirdDatabase.buildJvmDatabase(dbFile)
        val agent = DialbirdDatabase.buildJvmDatabase(dbFile)
        val invalidator = CrossProcessRecordingInvalidator(gui, dbFile, pollIntervalMs = 60_000L)
        try {
            gui.recordingDao().insert(recording("rec-self"))
            assertFalse(invalidator.pollOnce(), "baseline")
            assertEquals(1, agent.recordingDao().transitionWithCode("rec-self", Recording.SCHEDULED, Recording.ACTIVE))
            assertTrue(invalidator.pollOnce(), "external change detected and nudged")
            // A self-nudge changes data_version but preserves the signature.
            assertFalse(invalidator.pollOnce(), "self-nudge must update cached data_version and not trigger a second nudge")
        } finally {
            invalidator.close()
            gui.close()
            agent.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun startAfterCloseReturnsImmediatelyCompletedJob() = runBlocking {
        val dir = Files.createTempDirectory("dialbird-xproc-closed-").toFile()
        val dbFile = dir.resolve("dialbird.db")
        val gui = DialbirdDatabase.buildJvmDatabase(dbFile)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val invalidator = CrossProcessRecordingInvalidator(gui, dbFile, pollIntervalMs = 10L)
        try {
            invalidator.close()
            val job = invalidator.start(scope)
            assertTrue(job.isCompleted, "start() after close() must not launch a live polling loop")
            assertFalse(invalidator.pollOnce(), "pollOnce() after close() must return false")
        } finally {
            scope.cancel()
            gui.close()
            dir.deleteRecursively()
        }
    }
}
