package com.dialbird.app.windows.desktop

import com.dialbird.app.windows.agent.EpgRefreshLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Follow-up of D-22: the GUI never syncs concurrently with a DVR agent daemon guide refresh still in flight. */
class V343DesktopGuiSyncLeaseTest {

    private fun <T> withRoot(block: (File) -> T): T {
        val dir = Files.createTempDirectory("dialbird-gui-lease-").toFile()
        try {
            return block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun freeLeaseIsTakenImmediatelyWithoutGatingSyncs() = withRoot { root ->
        val mutex = Mutex()
        val lease = DesktopGuiSyncLease(tryAcquire = { EpgRefreshLease.tryAcquireDetailed(root) }, syncMutex = mutex)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            assertNull(lease.start(scope))
            assertTrue(lease.isHeld)
            assertFalse(mutex.isLocked)
            assertTrue("the daemon now sees the lease taken", EpgRefreshLease.isHeld(root))
        } finally {
            lease.close()
            scope.cancel()
        }
        assertFalse(EpgRefreshLease.isHeld(root))
    }

    @Test
    fun guiSyncsWaitForAnInFlightDaemonRefreshThenTheGuiOwnsTheLease() = withRoot { root ->
        val mutex = Mutex()
        val daemonRefresh = EpgRefreshLease.tryAcquire(root)!!
        val lease = DesktopGuiSyncLease(tryAcquire = { EpgRefreshLease.tryAcquireDetailed(root) }, syncMutex = mutex, pollMs = 20L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val job = lease.start(scope)!!
            assertTrue("GUI syncs are queued synchronously, before any can start", mutex.isLocked)
            assertFalse(lease.isHeld)
            runBlocking { delay(150L) }
            assertTrue("still waiting while the daemon refreshes", mutex.isLocked)

            daemonRefresh.close()
            runBlocking {
                withTimeout(5_000L) { job.join() }
                // The first GUI sync proceeds now.
                withTimeout(1_000L) { mutex.lock() }
                mutex.unlock()
            }
            assertTrue(lease.isHeld)
            assertTrue(EpgRefreshLease.isHeld(root))
        } finally {
            lease.close()
            scope.cancel()
        }
    }

    @Test
    fun aStuckDaemonCannotBlockGuiSyncsForeverAndTheLeaseIsTakenLater() = withRoot { root ->
        val mutex = Mutex()
        val stuckDaemon = EpgRefreshLease.tryAcquire(root)!!
        val lease = DesktopGuiSyncLease(
            tryAcquire = { EpgRefreshLease.tryAcquireDetailed(root) },
            syncMutex = mutex,
            waitTimeoutMs = 100L,
            pollMs = 20L,
            retryMs = 20L,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val job = lease.start(scope)!!
            runBlocking {
                withTimeout(5_000L) {
                    while (mutex.isLocked) delay(10L)
                }
            }
            assertFalse("syncs are released after the bounded wait", mutex.isLocked)
            assertFalse(lease.isHeld)
            stuckDaemon.close()
            runBlocking { withTimeout(5_000L) { job.join() } }
            assertTrue("the GUI keeps trying and takes the lease once it is free", lease.isHeld)
        } finally {
            lease.close()
            scope.cancel()
        }
    }

    @Test
    fun cancellingBeforeTheWaitStartsNeverLeavesSyncsGated() = withRoot { root ->
        val mutex = Mutex()
        val daemonRefresh = EpgRefreshLease.tryAcquire(root)!!
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.cancel()
        val lease = DesktopGuiSyncLease(tryAcquire = { EpgRefreshLease.tryAcquireDetailed(root) }, syncMutex = mutex)
        try {
            val job = lease.start(scope)!!
            runBlocking { withTimeout(5_000L) { job.join() } }
            assertFalse(mutex.isLocked)
        } finally {
            lease.close()
            daemonRefresh.close()
        }
    }

    @Test
    fun anUnavailableLeaseIsNotTreatedAsAnInFlightDaemonRefresh() = withRoot { root ->
        // Byte-range locks unsupported (ENOLCK on an NFS/SMB-redirected profile): no daemon can hold the lease either.
        val mutex = Mutex()
        val locksWork = AtomicBoolean(false)
        val attempts = AtomicInteger(0)
        val lease = DesktopGuiSyncLease(
            tryAcquire = {
                attempts.incrementAndGet()
                if (locksWork.get()) {
                    EpgRefreshLease.tryAcquireDetailed(root)
                } else {
                    EpgRefreshLease.Attempt.Unavailable(IOException("No locks available"))
                }
            },
            syncMutex = mutex,
            retryMs = 20L,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val job = lease.start(scope)!!
            assertFalse("syncs must not wait the 15 minute daemon timeout", mutex.isLocked)
            assertFalse(lease.isHeld)
            runBlocking { withTimeout(5_000L) { while (attempts.get() < 3) delay(10L) } }
            assertFalse(mutex.isLocked)

            locksWork.set(true)
            runBlocking { withTimeout(5_000L) { job.join() } }
            assertTrue("the lease is taken once locking works", lease.isHeld)
        } finally {
            lease.close()
            scope.cancel()
        }
    }

    @Test
    fun aLeaseThatBecomesUnavailableWhileWaitingReleasesTheGateAtOnce() = withRoot { root ->
        val mutex = Mutex()
        val calls = AtomicInteger(0)
        val allowUnavailable = java.util.concurrent.CountDownLatch(1)
        val lease = DesktopGuiSyncLease(
            tryAcquire = {
                if (calls.incrementAndGet() == 1) {
                    EpgRefreshLease.Attempt.Busy
                } else {
                    allowUnavailable.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    EpgRefreshLease.Attempt.Unavailable(IOException("Function not implemented"))
                }
            },
            syncMutex = mutex,
            pollMs = 20L,
            retryMs = 60_000L,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            lease.start(scope)!!
            assertTrue(mutex.isLocked)
            allowUnavailable.countDown()
            runBlocking { withTimeout(5_000L) { while (mutex.isLocked) delay(10L) } }
            assertFalse(lease.isHeld)
            assertFalse(EpgRefreshLease.isHeld(root))
        } finally {
            allowUnavailable.countDown()
            lease.close()
            scope.cancel()
        }
    }

    @Test
    fun leaseAttemptsTellABusyLeaseFromAnUnusableOne() = withRoot { root ->
        val held = EpgRefreshLease.tryAcquireDetailed(root)
        assertTrue(held is EpgRefreshLease.Attempt.Acquired)
        try {
            assertEquals(EpgRefreshLease.Attempt.Busy, EpgRefreshLease.tryAcquireDetailed(root))
        } finally {
            (held as EpgRefreshLease.Attempt.Acquired).lease.close()
        }
        // A regular file where the locks directory belongs: the lock file can never be opened.
        val blocked = File(root, "blocked").apply { mkdirs() }
        File(blocked, EpgRefreshLease.LOCK_DIR_NAME).writeText("not a directory")
        val attempt = EpgRefreshLease.tryAcquireDetailed(blocked)
        assertTrue("got $attempt", attempt is EpgRefreshLease.Attempt.Unavailable)
        assertNull(EpgRefreshLease.tryAcquire(blocked))
    }

    @Test
    fun trayPairingSecretVisibilityFollowsTheDvrModule() {
        val tray = DesktopTrayManager(isTraySupportedProvider = { false })
        assertTrue(tray.isCopyPairingSecretVisible)
        tray.setCopyPairingSecretVisible(false)
        assertFalse(tray.isCopyPairingSecretVisible)
        assertFalse(tray.install(onOpen = {}, onTogglePause = {}, onPopOutMultiView = {}, onQuit = {}, copyPairingSecretVisible = true))
        assertTrue(tray.isCopyPairingSecretVisible)
        tray.setCopyPairingSecretVisible(false)
        assertEquals(false, tray.isCopyPairingSecretVisible)
    }

    @Test
    fun closeCancelsActiveRetryJobImmediately() = withRoot { _ ->
        val mutex = Mutex()
        val lease = DesktopGuiSyncLease(
            tryAcquire = { EpgRefreshLease.Attempt.Unavailable(IOException("ENOLCK")) },
            syncMutex = mutex,
            retryMs = 60_000L,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val job = lease.start(scope)!!
            assertTrue("retry job should be active while open", job.isActive)
            lease.close()
            runBlocking { withTimeout(2_000L) { job.join() } }
            assertTrue("VP1-DSK-15: close() must cancel the retry job", job.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun closeCancelsActiveJobDeterministicallyAcrossTightStartCloseLoop() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            repeat(150) { i ->
                val mutex = Mutex()
                val attempt = if (i % 2 == 0) {
                    EpgRefreshLease.Attempt.Unavailable(IOException("ENOLCK"))
                } else {
                    EpgRefreshLease.Attempt.Busy
                }
                val lease = DesktopGuiSyncLease(
                    tryAcquire = { attempt },
                    syncMutex = mutex,
                    waitTimeoutMs = 60_000L,
                    pollMs = 20L,
                    retryMs = 60_000L,
                )
                val job = lease.start(scope)!!
                lease.close()
                runBlocking { withTimeout(2_000L) { job.join() } }
                assertTrue("iteration $i ($attempt): close() must cancel job", job.isCancelled)
                assertFalse("iteration $i ($attempt): syncMutex must be unlocked after close()", mutex.isLocked)
                assertFalse("iteration $i ($attempt): lease must not be held after close()", lease.isHeld)
            }
        } finally {
            scope.cancel()
        }
    }
}
