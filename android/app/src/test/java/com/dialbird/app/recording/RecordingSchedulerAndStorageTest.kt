package com.dialbird.app.recording

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RecordingSchedulerAndStorageTest {
    @Test
    fun listOnlyRemovalKeepsTheLocalIdentityAndDetachesExternalParts() {
        val original = Recording(channelId = "ch", sourceId = "src", channelTitle = "Channel", groupKey = "",
            feedKey = "", title = "Film", startMs = 1L, endMs = 2L, status = Recording.DELETING)
        for (row in listOf(original.copy(smbRelativePath = "film.ts", smbTargetId = "nas"),
            original.copy(safDocumentUri = "content://usb/film"))) {
            val kept = RecordingScheduler.retainedLocalPart(row)
            assertEquals(original.id, kept.id)
            assertEquals(Recording.PARTIAL, kept.status)
            assertNull(kept.safDocumentUri)
            assertNull(kept.smbRelativePath)
            assertNull(kept.smbTargetId)
        }
    }

    @Test
    fun boundedBroadcastRetriesOnlyFailureAndTimeout() = runBlocking {
        val retries = mutableListOf<Int>()
        var completed = 0
        for (attempt in 0..2) {
            RecordingAlarmReceiver.launchBoundedBroadcast(
                scope = this, timeoutMs = 75L, onFinish = {}, onFailure = { retries += attempt },
            ) {
                if (attempt == 0) error("transient read")
                if (attempt == 1) delay(5_000)
                completed++
            }.join()
        }
        assertEquals(listOf(0, 1), retries)
        assertEquals(1, completed)
        assertEquals(3, (0..10).mapNotNull { RecordingScheduler.nextAlarmRetryMs(it) }.size)
    }

    @Test
    fun deniedExactAccessArmsBothFutureStartsWithoutReplacingEither() {
        val scheduled = mutableMapOf<String, Long>()
        val future = mapOf("first" to 600_000L, "second" to 1_200_000L)
        repeat(2) {
            for ((id, start) in future) {
                RecordingScheduler.rearmWithFallback(
                    hasExactAccess = { false },
                    exact = { error("Exact alarm unavailable") },
                    inexact = { scheduled[id] = start },
                )
            }
            assertEquals(future, scheduled)
        }
        var hasAccess = true
        var retried = false
        RecordingScheduler.rearmWithFallback(
            hasExactAccess = { hasAccess },
            exact = { hasAccess = false; throw SecurityException("revoked") },
            inexact = { retried = true },
        )
        assertTrue(retried)
    }

    // -------------------------------------------------------------------------
    // PL-P1-10: Synchronized readPendingNasManifestRemovals & bounded receiver
    // -------------------------------------------------------------------------

    private class LiveSetSharedPreferences : SharedPreferences {
        // Deliberately stores and returns a live mutable HashSet (matching Android's SharedPreferencesImpl
        // behavior where unsynchronized reads alongside writes trigger ConcurrentModificationException).
        private val data = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private class FakePrefsContext(
        private val prefs: SharedPreferences,
    ) : Application() {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun readPendingNasManifestRemovals_isSynchronizedAndThreadSafeUnderConcurrentMutations() {
        val readMethod = RecordingScheduler::class.java.declaredMethods.firstOrNull {
            it.name.startsWith("readPendingNasManifestRemovals")
        }
        assertTrue(
            "readPendingNasManifestRemovals must be @Synchronized",
            readMethod != null && Modifier.isSynchronized(readMethod.modifiers),
        )

        val prefs = LiveSetSharedPreferences()
        val ctx = FakePrefsContext(prefs)
        val failure = AtomicReference<Throwable?>(null)
        val startGate = CountDownLatch(1)

        val writer = Thread {
            try {
                startGate.await(2, TimeUnit.SECONDS)
                for (i in 0 until 250) {
                    RecordingScheduler.recordPendingNasManifestRemoval(ctx, "tgt1", "Dialbird", "rec-$i")
                    if (i % 3 == 0) {
                        RecordingScheduler.clearPendingNasManifestRemoval(
                            ctx,
                            RecordingScheduler.PendingNasManifestRemoval("tgt1", "Dialbird", "rec-$i"),
                        )
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        val reader = Thread {
            try {
                startGate.await(2, TimeUnit.SECONDS)
                for (i in 0 until 250) {
                    val snapshot = RecordingScheduler.readPendingNasManifestRemovals(ctx)
                    // Iterate snapshot to ensure no ConcurrentModificationException escapes.
                    snapshot.forEach { entry ->
                        assertEquals("tgt1", entry.targetId)
                    }
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        writer.start()
        reader.start()
        startGate.countDown()
        writer.join(5_000L)
        reader.join(5_000L)

        assertNull("Unexpected concurrent error: ${failure.get()}", failure.get())
        val remaining = RecordingScheduler.readPendingNasManifestRemovals(ctx)
        assertTrue(remaining.isNotEmpty())
    }

    @Test
    fun recordingAlarmReceiver_launchBoundedBroadcast_guaranteesFinishBeforeAnrAndIsolatesErrors() = runBlocking {
        assertTrue(RecordingAlarmReceiver.BROADCAST_TIMEOUT_MS < 10_000L)
        val supervisedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // 1. Hung alarm work times out promptly and STILL calls onFinish().
            val timedOutFinished = CountDownLatch(1)
            val startNs = System.nanoTime()
            val hungJob = RecordingAlarmReceiver.launchBoundedBroadcast(
                scope = supervisedScope,
                timeoutMs = 80L,
                onFinish = { timedOutFinished.countDown() },
            ) {
                delay(10_000L)
            }
            hungJob.join()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue(timedOutFinished.await(1, TimeUnit.SECONDS))
            assertTrue("Expected bounded timeout finish, got ${elapsedMs}ms", elapsedMs < 2_000L)

            // 2. Exception in one broadcast finishes cleanly and does NOT break the shared supervised scope.
            val errFinished = CountDownLatch(1)
            val errJob = RecordingAlarmReceiver.launchBoundedBroadcast(
                scope = supervisedScope,
                timeoutMs = 500L,
                onFinish = { errFinished.countDown() },
            ) {
                throw IllegalStateException("simulated DB failure")
            }
            errJob.join()
            assertTrue(errFinished.await(1, TimeUnit.SECONDS))

            val followUpRan = CountDownLatch(1)
            val followUpFinished = CountDownLatch(1)
            val followUpJob = RecordingAlarmReceiver.launchBoundedBroadcast(
                scope = supervisedScope,
                timeoutMs = 500L,
                onFinish = { followUpFinished.countDown() },
            ) {
                followUpRan.countDown()
            }
            followUpJob.join()
            assertTrue(followUpRan.await(1, TimeUnit.SECONDS))
            assertTrue(followUpFinished.await(1, TimeUnit.SECONDS))
        } finally {
            supervisedScope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // PL-P2-7: SAF short-circuiting & recursive finalizeOpenHlsPlaylistsInDir
    // -------------------------------------------------------------------------

    @Test
    fun resolveSafDocumentByteSize_shortCircuitsWithoutOpeningFdWhenQueryReturnsPositiveSize() {
        val openFdCalls = AtomicInteger(0)
        val size = RecordingStorage.resolveSafDocumentByteSize(
            querySize = { 128_000L },
            openStatSize = {
                openFdCalls.incrementAndGet()
                128_000L
            },
        )
        assertEquals(128_000L, size)
        assertEquals("openFileDescriptor must NOT be called when query returned > 0 size", 0, openFdCalls.get())

        // Falls back to openFileDescriptor when query returns 0L or null.
        val fromFdWhenZero = RecordingStorage.resolveSafDocumentByteSize(
            querySize = { 0L },
            openStatSize = {
                openFdCalls.incrementAndGet()
                4_096L
            },
        )
        assertEquals(4_096L, fromFdWhenZero)
        assertEquals(1, openFdCalls.get())

        val unknownSizeReadable = RecordingStorage.resolveSafDocumentByteSize(
            querySize = { null },
            openStatSize = {
                openFdCalls.incrementAndGet()
                -1L
            },
        )
        assertEquals(-1L, unknownSizeReadable)
        assertEquals(2, openFdCalls.get())

        val unreadable = RecordingStorage.resolveSafDocumentByteSize(
            querySize = { null },
            openStatSize = { null },
        )
        assertNull(unreadable)
    }

    @Test
    fun finalizeOpenHlsPlaylistsInDir_recursivelyFinalizesSessionSubdirsAndIgnoresSymlinks() {
        val rootDir = Files.createTempDirectory("dialbird_hls_recursive_test").toFile()
        try {
            val eventPlaylist = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXT-X-MEDIA-SEQUENCE:0\n#EXTINF:6.0,\nseg-0.ts\n"
            val masterPlaylist = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3000000\nvideo.m3u8\n"

            val rootPl = File(rootDir, "index.m3u8").apply { writeText(eventPlaylist) }
            val masterPl = File(rootDir, "master.m3u8").apply { writeText(masterPlaylist) }
            val session1 = File(rootDir, "session-1").apply { mkdirs() }
            val session1Pl = File(session1, "index.m3u8").apply { writeText(eventPlaylist) }
            val session2 = File(rootDir, "session-2").apply { mkdirs() }
            val session2Pl = File(session2, "video.m3u8").apply { writeText(eventPlaylist) }
            val nestedSession = File(session1, "session-3").apply { mkdirs() }
            val nestedPl = File(nestedSession, "index.m3u8").apply { writeText(eventPlaylist) }
            val unrelatedDir = File(rootDir, "other").apply { mkdirs() }
            val unrelatedPl = File(unrelatedDir, "index.m3u8").apply { writeText(eventPlaylist) }

            // Create a symlink loop back to root if the OS/user allows symlink creation.
            val symlinkLoop = File(rootDir, "session-99").toPath()
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(symlinkLoop, rootDir.toPath())
                true
            }.getOrDefault(false)

            finalizeOpenHlsPlaylistsInDir(rootDir)

            for (pl in listOf(rootPl, session1Pl, session2Pl, nestedPl)) {
                val text = pl.readText()
                assertTrue("Expected VOD in ${pl.path}", "#EXT-X-PLAYLIST-TYPE:VOD" in text)
                assertFalse("Expected EVENT removed in ${pl.path}", "#EXT-X-PLAYLIST-TYPE:EVENT" in text)
                assertTrue("Expected ENDLIST in ${pl.path}", "#EXT-X-ENDLIST" in text)
            }
            // Master multivariant playlist and non-session subdir must stay untouched.
            assertEquals(masterPlaylist, masterPl.readText())
            assertEquals(eventPlaylist, unrelatedPl.readText())
            if (symlinkCreated) {
                assertTrue(Files.isSymbolicLink(symlinkLoop))
            }
        } finally {
            rootDir.deleteRecursively()
        }
    }
}
