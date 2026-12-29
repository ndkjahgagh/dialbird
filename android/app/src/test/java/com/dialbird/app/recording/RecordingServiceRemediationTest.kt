package com.dialbird.app.recording

import com.dialbird.app.vod.VodDownloadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class RecordingServiceRemediationTest {

    @Test fun recordingOutcomeTablePreservesMediaAndTerminalCodes() {
        val cases = listOf(
            recordingOutcome(true) to (Recording.COMPLETE to RecordingDetailCodes.COMPLETED),
            recordingOutcome(true, failovers = 2) to (Recording.COMPLETE to RecordingDetailCodes.FAILOVER_RECOVERED),
            recordingOutcome(true, storageFallback = true, failovers = 1) to
                (Recording.COMPLETE to RecordingDetailCodes.STORAGE_FALLBACK),
            recordingOutcome(true, incomplete = true) to (Recording.PARTIAL to RecordingDetailCodes.PARTIAL),
            recordingOutcome(true, interrupted = true) to (Recording.PARTIAL to RecordingDetailCodes.INTERRUPTED),
            recordingOutcome(true, stopped = true) to (Recording.COMPLETE to RecordingDetailCodes.STOPPED_BY_USER),
            recordingOutcome(false, disabled = true) to (Recording.SKIPPED to RecordingDetailCodes.SOURCE_DISABLED),
            recordingOutcome(false, stopped = true) to (Recording.FAILED to RecordingDetailCodes.STOPPED_BY_USER),
            recordingOutcome(false, detailCode = RecordingDetailCodes.MISSED_WINDOW) to
                (Recording.FAILED to RecordingDetailCodes.MISSED_WINDOW),
            recordingOutcome(false) to (Recording.FAILED to RecordingDetailCodes.STREAM_ERROR),
        )
        for ((actual, expected) in cases) {
            assertEquals(expected, actual.status to actual.detailCode)
            assertEquals(!actual.playable, actual.deleteLocal)
            assertFalse(actual.deleteSaf)
            assertFalse(actual.deleteSmb)
        }
        val empty = recordingOutcome(false, safConfirmedEmpty = true, smbReachable = true)
        assertTrue(empty.deleteSaf)
        assertTrue(empty.deleteSmb)
        val playable = recordingOutcome(true, safConfirmedEmpty = true, smbReachable = true)
        assertFalse(playable.deleteSaf)
        assertFalse(playable.deleteSmb)
    }
    // -------------------------------------------------------------------------
    // P0-10: External destination DB path persistence & atomic finalization
    // -------------------------------------------------------------------------

    @Test
    fun persistPathWithRetry_retriesTransientFailuresAndSucceeds() = runBlocking {
        val attempts = AtomicInteger(0)
        val ok = RecordingService.persistPathWithRetry(
            maxAttempts = 3,
            retryDelayMs = 5L,
        ) {
            when (attempts.incrementAndGet()) {
                1 -> throw IOException("SQLITE_BUSY")
                2 -> 0
                else -> 1
            }
        }
        assertTrue(ok)
        assertEquals(3, attempts.get())
    }

    @Test
    fun persistPathWithRetry_failsClosedWhenDbCannotPersist() = runBlocking {
        val attempts = AtomicInteger(0)
        val ok = RecordingService.persistPathWithRetry(
            maxAttempts = 3,
            retryDelayMs = 5L,
        ) {
            attempts.incrementAndGet()
            throw IllegalStateException("disk I/O error")
        }
        assertFalse(ok)
        assertEquals(3, attempts.get())
    }

    @Test
    fun persistExternalDestinationSync_rethrowsCancellationException() {
        var caughtCancellation = false
        try {
            RecordingService.persistExternalDestinationSync(
                timeoutMs = 1_000L,
                maxAttempts = 3,
                retryDelayMs = 5L,
            ) {
                throw CancellationException("scope cancelled")
            }
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("CancellationException must not be swallowed", caughtCancellation)
    }

    @Test
    fun persistFinalRecordingState_commitsPathsMetadataAndStatusAtomically() = runBlocking {
        val txCount = AtomicInteger(0)
        var committedSmbPath: String? = null
        var committedSafUri: String? = null
        var committedStatus: String? = null
        var stagedSmbPath: String? = null
        var stagedSafUri: String? = null
        var stagedStatus: String? = null

        val ok = RecordingService.persistFinalRecordingState(
            maxAttempts = 2,
            retryDelayMs = 5L,
            runInTransaction = { block ->
                txCount.incrementAndGet()
                stagedSmbPath = null
                stagedSafUri = null
                stagedStatus = null
                block()
                committedSmbPath = stagedSmbPath
                committedSafUri = stagedSafUri
                committedStatus = stagedStatus
            },
            persistSmbPath = {
                stagedSmbPath = "Dialbird\\Game.ts"
                1
            },
            persistSafUri = {
                stagedSafUri = "content://saf/doc/42"
                1
            },
            persistCaptureMetadata = { 1 },
            transitionStatus = {
                stagedStatus = Recording.COMPLETE
                1
            },
            requireExternalPathPersisted = true,
        )

        assertTrue(ok)
        assertEquals(1, txCount.get())
        assertEquals("Dialbird\\Game.ts", committedSmbPath)
        assertEquals("content://saf/doc/42", committedSafUri)
        assertEquals(Recording.COMPLETE, committedStatus)
    }

    @Test
    fun persistFinalRecordingState_abortsTransactionAndNeverCommitsCompleteWhenPathWriteFails() = runBlocking {
        var committedStatus: String? = null
        var stagedStatus: String? = null
        val txAttempts = AtomicInteger(0)

        val ok = RecordingService.persistFinalRecordingState(
            maxAttempts = 3,
            retryDelayMs = 5L,
            runInTransaction = { block ->
                txAttempts.incrementAndGet()
                stagedStatus = null
                block()
                committedStatus = stagedStatus
            },
            persistSmbPath = { 0 }, // Simulates SMB path persistence failure
            persistSafUri = { 1 },
            persistCaptureMetadata = { 1 },
            transitionStatus = {
                stagedStatus = Recording.COMPLETE
                1
            },
            requireExternalPathPersisted = true,
        )

        assertFalse(ok)
        assertEquals(3, txAttempts.get())
        assertNull("COMPLETE must NEVER be committed when external path persistence fails", committedStatus)

        // Also verify transactional rollback when SAF persistence throws transiently, then commits on retry.
        val safAttempts = AtomicInteger(0)
        var committedOnRetry: String? = null
        var stagedRetryStatus: String? = null
        val retriedOk = RecordingService.persistFinalRecordingState(
            maxAttempts = 3,
            retryDelayMs = 5L,
            runInTransaction = { block ->
                stagedRetryStatus = null
                block()
                committedOnRetry = stagedRetryStatus
            },
            persistSmbPath = { 1 },
            persistSafUri = {
                if (safAttempts.incrementAndGet() == 1) throw IOException("SQLITE_BUSY") else 1
            },
            persistCaptureMetadata = { 1 },
            transitionStatus = {
                stagedRetryStatus = Recording.COMPLETE
                1
            },
            requireExternalPathPersisted = true,
        )
        assertTrue(retriedOk)
        assertEquals(2, safAttempts.get())
        assertEquals(Recording.COMPLETE, committedOnRetry)
    }

    @Test
    fun persistFinalRecordingState_rethrowsCancellationException() = runBlocking {
        var caughtCancellation = false
        try {
            RecordingService.persistFinalRecordingState(
                runInTransaction = { block -> block() },
                persistSmbPath = { throw CancellationException("cancelled") },
                persistSafUri = { 1 },
                persistCaptureMetadata = { 1 },
                transitionStatus = { 1 },
                requireExternalPathPersisted = true,
            )
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
    }

    // -------------------------------------------------------------------------
    // P0-11: WakeLock ordering, onTimeout <2s SMB budget, & single-stop guard
    // -------------------------------------------------------------------------

    @Test
    fun wakeLockTimeout_includesSafetyMarginAndClampsNegativeDuration() {
        assertEquals(
            RecordingService.WAKELOCK_SAFETY_MARGIN_MS,
            RecordingService.computeWakeLockTimeoutMs(-5_000L),
        )
        assertEquals(
            600_000L + RecordingService.WAKELOCK_SAFETY_MARGIN_MS,
            RecordingService.computeWakeLockTimeoutMs(600_000L),
        )
        assertTrue(RecordingService.WAKELOCK_SAFETY_MARGIN_MS >= 120_000L)
    }

    private class FakeWakeLock(private val events: MutableList<String>) : RecordingWakeLock.Handle {
        override var isHeld = false
        override fun acquire(timeoutMs: Long) {
            isHeld = true
            events.add("acquire:$timeoutMs")
        }
        override fun release() {
            isHeld = false
            events.add("release")
        }
    }

    @Test
    fun recordingWakeLock_extendsOneLockAndReleasesOnlyAfterFinalization() = runBlocking {
        val events = ArrayList<String>()
        var created = 0
        val lock = RecordingWakeLock { created++; FakeWakeLock(events) }
        lock.acquire(60_000L)
        lock.acquire(720_000L)
        lock.releaseAfter {
            events.add("room_persist")
            delay(1)
            events.add("nas_manifest")
        }
        assertEquals(1, created)
        assertEquals(
            listOf("acquire:60000", "acquire:720000", "room_persist", "nas_manifest", "release"),
            events,
        )
    }

    @Test
    fun recordingWakeLock_releasesWhenFinalizationThrows() = runBlocking {
        val events = ArrayList<String>()
        val lock = RecordingWakeLock { FakeWakeLock(events) }
        lock.acquire(1L)
        val failure = runCatching {
            lock.releaseAfter {
                events.add("finalize_fail")
                throw IOException("disk full")
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf("acquire:1", "finalize_fail", "release"), events)
    }

    @Test
    fun recordingWakeLock_staysHeldWhileCancelledCaptureFinalizes() = runBlocking {
        val events = ArrayList<String>()
        val lock = RecordingWakeLock { FakeWakeLock(events) }
        val capturing = CompletableDeferred<Unit>()
        val job = launch {
            lock.acquire(1L)
            try {
                capturing.complete(Unit)
                awaitCancellation()
            } finally {
                lock.releaseAfter {
                    withContext(NonCancellable) {
                        events.add("finalize_start")
                        delay(10)
                        events.add("finalize_end")
                    }
                }
            }
        }
        capturing.await()
        job.cancelAndJoin()
        assertEquals(listOf("acquire:1", "finalize_start", "finalize_end", "release"), events)
    }

    @Test
    fun recordingWakeLock_retriesAfterFailedAcquireAndSkipsReleaseWhenExpired() = runBlocking {
        val events = ArrayList<String>()
        var attempts = 0
        val fake = FakeWakeLock(events)
        val lock = RecordingWakeLock { if (attempts++ == 0) throw SecurityException("denied") else fake }
        lock.acquire(1L)
        assertFalse(fake.isHeld)
        lock.acquire(2L)
        assertTrue(fake.isHeld)
        // The platform drops the lock by itself once its timeout passes.
        fake.isHeld = false
        lock.releaseAfter { events.add("finalize") }
        assertEquals(listOf("acquire:2", "finalize"), events)
    }

    private class FakeWifiLock(private val events: MutableList<String>) : TransferWifiLock.Handle {
        override var isHeld = false
        override fun acquire() {
            isHeld = true
            events.add("wifi_acquire")
        }
        override fun release() {
            isHeld = false
            events.add("wifi_release")
        }
    }

    @Test
    fun recordingWakeLock_holdsWifiUntilFinalizationEndsEvenWhenItThrows() = runBlocking {
        val events = ArrayList<String>()
        val lock = RecordingWakeLock(wifi = TransferWifiLock { FakeWifiLock(events) }) { FakeWakeLock(events) }
        lock.acquire(1L)
        lock.acquire(2L)
        val failure = runCatching {
            lock.releaseAfter {
                events.add("nas_finalize")
                throw IOException("share gone")
            }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(
            listOf("acquire:1", "wifi_acquire", "acquire:2", "nas_finalize", "release", "wifi_release"),
            events,
        )
    }

    @Test
    fun recordingWakeLock_releasesWifiAfterTheWakeLockExpiredOrWasDenied() = runBlocking {
        val events = ArrayList<String>()
        val expired = FakeWakeLock(events)
        val lock = RecordingWakeLock(wifi = TransferWifiLock { FakeWifiLock(events) }) { expired }
        lock.acquire(1L)
        expired.isHeld = false
        lock.releaseAfter { events.add("finalize") }
        assertEquals(listOf("acquire:1", "wifi_acquire", "finalize", "wifi_release"), events)

        events.clear()
        val denied = RecordingWakeLock(wifi = TransferWifiLock { FakeWifiLock(events) }) { throw SecurityException("denied") }
        denied.acquire(1L)
        denied.releaseAfter { events.add("finalize") }
        assertEquals(listOf("wifi_acquire", "finalize", "wifi_release"), events)
    }

    @Test
    fun transferWifiLock_failureNeverReachesTheTransferAndIsRetried() {
        val events = ArrayList<String>()
        var attempts = 0
        val lock = TransferWifiLock { if (attempts++ == 0) throw SecurityException("denied") else FakeWifiLock(events) }
        lock.acquire()
        lock.release()
        assertTrue(events.isEmpty())
        lock.acquire()
        lock.acquire()
        lock.release()
        lock.release()
        assertEquals(2, attempts)
        assertEquals(listOf("wifi_acquire", "wifi_release"), events)
    }

    @Test
    fun vodDownloadService_releasesWifiOnStopTimeoutAndDestroy() {
        val endings = listOf<(VodDownloadService) -> Unit>(
            { it.stopForegroundAndSelf(1) },
            { it.onTimeout(1, 0) },
            { service ->
                // On pure JVM android.jar stubs, super.onDestroy() throws an unmocked-method
                // RuntimeException after VodDownloadService.onDestroy() has already released locks.
                // Tolerate only that stub throw (or normal completion under Robolectric).
                runCatching { service.onDestroy() }.onFailure { err ->
                    if (err !is RuntimeException || !err.message.orEmpty().contains("not mocked", ignoreCase = true)) {
                        throw err
                    }
                }
            },
        )
        try {
            for (end in endings) {
                val events = ArrayList<String>()
                val service = VodDownloadService().apply { wifiLock = TransferWifiLock { FakeWifiLock(events) } }
                VodDownloadService.setRunningForTest(true)
                service.acquireTransferLocks()
                assertEquals(listOf("wifi_acquire"), events)
                end(service)
                assertEquals(listOf("wifi_acquire", "wifi_release"), events)
                assertFalse(VodDownloadService.isRunning)
            }
        } finally {
            VodDownloadService.setRunningForTest(false)
        }
    }

    @Test
    fun timeoutBudget_andBoundedBlocking_enforceSub2sBudgetDuringOnTimeout() = runBlocking {
        assertTrue(RecordingService.ON_TIMEOUT_SMB_TOTAL_BUDGET_MS < 2_000L)
        assertTrue(RecordingService.ON_TIMEOUT_SMB_TOTAL_BUDGET_MS < RecordingService.ON_TIMEOUT_FINALIZE_GRACE_MS)

        val isTimeout = AtomicBoolean(false)
        val fakeClockMs = AtomicLong(1_000L)
        val budget = RecordingService.Companion.TimeoutBudget(
            isTimeoutShutdown = { isTimeout.get() },
            totalBudgetMs = 1_800L,
            clockMs = { fakeClockMs.get() },
        )

        // Normal shutdown preserves full normal timeout.
        assertEquals(5_000L, budget.remainingMs(5_000L))

        // Once onTimeout triggers, all SMB steps share a single bounded countdown.
        isTimeout.set(true)
        assertEquals(1_800L, budget.remainingMs(5_000L))
        fakeClockMs.addAndGet(700L)
        assertEquals(1_100L, budget.remainingMs(5_000L))
        fakeClockMs.addAndGet(1_500L)
        assertEquals(0L, budget.remainingMs(5_000L))

        // Blocking call exceeding timeout returns TimedOut promptly without waiting for blocked I/O.
        val unblock = CountDownLatch(1)
        val startNs = System.nanoTime()
        val outcome = try {
            RecordingService.runBoundedBlocking(timeoutMs = 80L) {
                unblock.await(5, TimeUnit.SECONDS)
                "late"
            }
        } finally {
            unblock.countDown()
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(RecordingService.Companion.BoundedOutcome.TimedOut, outcome)
        assertTrue("Expected fast timeout return, got ${elapsedMs}ms", elapsedMs < 1_000L)

        val fast = RecordingService.runBoundedBlocking(timeoutMs = 500L) { 42 }
        assertEquals(RecordingService.Companion.BoundedOutcome.Completed(42), fast)
    }

    @Test
    fun tryFinalizeStopOnce_preventsDoubleStopForegroundAndStopSelf() {
        val stopFinalized = AtomicBoolean(false)
        val fgStops = AtomicInteger(0)
        val selfStops = AtomicInteger(0)

        assertTrue(
            RecordingService.tryFinalizeStopOnce(
                stopFinalized = stopFinalized,
                onStopForeground = { fgStops.incrementAndGet() },
                onStopSelf = { selfStops.incrementAndGet() },
            ),
        )
        assertFalse(
            RecordingService.tryFinalizeStopOnce(
                stopFinalized = stopFinalized,
                onStopForeground = { fgStops.incrementAndGet() },
                onStopSelf = { selfStops.incrementAndGet() },
            ),
        )
        assertEquals(1, fgStops.get())
        assertEquals(1, selfStops.get())
    }

    // -------------------------------------------------------------------------
    // PL-P1-3: Bounded failover steps & CancellationException propagation
    // -------------------------------------------------------------------------

    @Test
    fun runBoundedFailoverStep_timesOutCleanlyAndRethrowsCancellation() {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // 1. Fast step succeeds.
            val ok = RecordingService.runBoundedFailoverStep(
                parentScope = testScope,
                dispatcher = Dispatchers.Default,
                timeoutMs = 500L,
                isCancelled = { false },
            ) {
                "backup-url"
            }
            assertEquals("backup-url", ok)

            // 2. Hung step times out cleanly instead of deadlocking.
            val timedOut = RecordingService.runBoundedFailoverStep(
                parentScope = testScope,
                dispatcher = Dispatchers.Default,
                timeoutMs = 60L,
                isCancelled = { false },
            ) {
                delay(5_000L)
                "never"
            }
            assertNull(timedOut)

            // 3. Cancellation flag throws CancellationException immediately without swallowing.
            var threwCancelFlag = false
            try {
                RecordingService.runBoundedFailoverStep(
                    parentScope = testScope,
                    dispatcher = Dispatchers.Default,
                    timeoutMs = 500L,
                    isCancelled = { true },
                ) {
                    "should-not-run"
                }
            } catch (_: CancellationException) {
                threwCancelFlag = true
            }
            assertTrue(threwCancelFlag)

            // 4. Cancelling parent scope mid-flight rethrows CancellationException (not swallowed as null).
            val started = CountDownLatch(1)
            val cancelThread = Thread {
                started.await(2, TimeUnit.SECONDS)
                testScope.cancel()
            }.apply { start() }
            var threwOnScopeCancel = false
            try {
                RecordingService.runBoundedFailoverStep(
                    parentScope = testScope,
                    dispatcher = Dispatchers.Default,
                    timeoutMs = 2_000L,
                    isCancelled = { false },
                ) {
                    started.countDown()
                    delay(5_000L)
                    "never"
                }
            } catch (_: CancellationException) {
                threwOnScopeCancel = true
            } finally {
                cancelThread.join(2_000L)
            }
            assertTrue("Parent scope cancellation must rethrow CancellationException", threwOnScopeCancel)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun rollbackRecordingQuotaBounded_executesCleanlyAndBoundsTimeout() {
        val rolledBack = RecordingService.rollbackRecordingQuotaBounded(
            timeoutMs = 500L,
            dispatcher = Dispatchers.Default,
            transferOnMain = { true },
        )
        assertTrue(rolledBack)

        val failedRollback = RecordingService.rollbackRecordingQuotaBounded(
            timeoutMs = 500L,
            dispatcher = Dispatchers.Default,
            transferOnMain = { throw IllegalStateException("closed") },
        )
        assertFalse(failedRollback)
    }

    @Test
    fun requestStop_returnsFalseWhenInactiveOrBlankWithoutCallingStartService() {
        assertFalse(RecordingService.requestStop(""))
        assertFalse(RecordingService.requestStop("   "))
        assertFalse(RecordingService.requestStop("not-running-id"))
    }
}
