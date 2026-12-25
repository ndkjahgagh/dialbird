package com.dialbird.app

import android.content.Context
import android.content.ContextWrapper
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.dialbird.app.data.config.CachedProgramSummary
import com.dialbird.app.data.config.StartupCatalogSnapshot
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.player.DialbirdMediaSourceFactory
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.recording.GrowingSafDataSource
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.evaluateAndSchedule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

@UnstableApi
class Patch390SmbAndWorkerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun testDataSpec(position: Long = 0L, length: Long = C.LENGTH_UNSET.toLong()): DataSpec {
        // Plain JVM unit tests use returnDefaultValues Android stubs where Uri.EMPTY is null.
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val alloc = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        val spec = alloc.invoke(unsafe, DataSpec::class.java) as DataSpec
        DataSpec::class.java.getDeclaredField("position").apply { isAccessible = true }.setLong(spec, position)
        DataSpec::class.java.getDeclaredField("length").apply { isAccessible = true }.setLong(spec, length)
        return spec
    }

    private fun stubContext(): Context = object : ContextWrapper(null) {}

    @Test
    fun rdR2_progressiveReadAheadSkipsLiveAndSmbStreams() {
        assertTrue(DialbirdMediaSourceFactory.shouldWrapProgressiveReadAhead(isLive = false, isAnySmb = false))
        assertFalse(DialbirdMediaSourceFactory.shouldWrapProgressiveReadAhead(isLive = true, isAnySmb = false))
        assertFalse(DialbirdMediaSourceFactory.shouldWrapProgressiveReadAhead(isLive = false, isAnySmb = true))
        assertFalse(DialbirdMediaSourceFactory.shouldWrapProgressiveReadAhead(isLive = true, isAnySmb = true))
    }

    @Test
    fun rd18_growingSafDataSourceValidatesRangeClampsLengthAndDrainsFinalTailOnStop() {
        val file: File = tempFolder.newFile("saf_capture.ts")
        val initial = ByteArray(1024) { (it * 5 and 0xFF).toByte() }
        val tail = ByteArray(256) { ((it + 100) and 0xFF).toByte() }
        file.writeBytes(initial)

        val growing = AtomicBoolean(false)
        val closedCount = java.util.concurrent.atomic.AtomicInteger(0)
        fun newDataSource() = GrowingSafDataSource(
            context = stubContext(),
            isGrowingProvider = { growing.get() },
            handleOpener = {
                val fis = FileInputStream(file)
                GrowingSafDataSource.SafReadableHandle(
                    fileLength = fis.channel.size(),
                    stream = fis,
                    closeAction = { closedCount.incrementAndGet() },
                )
            },
        )

        // 1. Out-of-range position past EOF must throw ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE and close handle.
        val dsOob = newDataSource()
        var oobReason = -1
        try {
            dsOob.open(testDataSpec(position = 2048L))
        } catch (e: DataSourceException) {
            oobReason = e.reason
        }
        assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, oobReason)
        assertEquals(1, closedCount.get())

        // 2. Bounded length exceeding EOF is clamped to (fileLen - position).
        val dsClamped = newDataSource()
        val openedBytes = dsClamped.open(testDataSpec(position = 900L, length = 500L))
        assertEquals(124L, openedBytes)
        val buf = ByteArray(256)
        val n = dsClamped.read(buf, 0, buf.size)
        assertEquals(124, n)
        assertArrayEquals(initial.copyOfRange(900, 1024), buf.copyOfRange(0, 124))
        assertEquals(C.RESULT_END_OF_INPUT, dsClamped.read(buf, 0, buf.size))
        dsClamped.close()

        // 3. Growing chase-play polls until appended bytes arrive, then drains final tail when ACTIVE -> false.
        growing.set(true)
        val dsGrowing = newDataSource()
        assertEquals(C.LENGTH_UNSET.toLong(), dsGrowing.open(testDataSpec(position = 0L)))
        val firstChunk = ByteArray(1024)
        var readSoFar = 0
        while (readSoFar < initial.size) {
            val r = dsGrowing.read(firstChunk, readSoFar, initial.size - readSoFar)
            assertTrue(r > 0)
            readSoFar += r
        }
        assertArrayEquals(initial, firstChunk)

        val writerThread = Thread {
            Thread.sleep(60L)
            FileOutputStream(file, true).use { it.write(tail); it.flush() }
            growing.set(false)
        }.apply { start() }
        try {
            val tailOut = ByteArray(256)
            var tailRead = 0
            while (tailRead < tail.size) {
                val r = dsGrowing.read(tailOut, tailRead, tail.size - tailRead)
                assertTrue("Expected tail bytes before EOF, got $r at $tailRead", r > 0)
                tailRead += r
            }
            assertArrayEquals(tail, tailOut)
            assertEquals(C.RESULT_END_OF_INPUT, dsGrowing.read(ByteArray(16), 0, 16))
        } finally {
            writerThread.join(2_000L)
            dsGrowing.close()
        }
    }

    @Test
    fun r6_periodicSyncWorkerSkipsStartupCacheRebuildOnFreshNoopTick() {
        val now = 1_700_000_000L
        val freshWithLiveEpg = StartupCatalogSnapshot(
            version = 1,
            savedAtEpochSec = now - 600L,
            totalVisibleCount = 10,
            sources = emptyList(),
            buckets = emptyList(),
            channels = emptyList(),
            guideSummaries = mapOf(
                "ch-1" to listOf(
                    CachedProgramSummary(
                        sourceId = "s1",
                        tvgIdLower = "espn.us",
                        startEpochSec = now - 300L,
                        endEpochSec = now + 1800L,
                        title = "Live Game",
                    ),
                ),
            ),
            profileId = "default",
        )
        assertFalse(
            "Fresh cache on no-op tick must skip rebuild",
            PeriodicSyncWorker.shouldRebuildStartupCache(
                didSyncAnyData = false,
                existingSnapshot = freshWithLiveEpg,
                activeProfileId = "default",
                nowEpochSec = now,
            ),
        )
        assertTrue(
            "Active sync must always rebuild",
            PeriodicSyncWorker.shouldRebuildStartupCache(
                didSyncAnyData = true,
                existingSnapshot = freshWithLiveEpg,
                activeProfileId = "default",
                nowEpochSec = now,
            ),
        )
        assertTrue(
            "Missing snapshot must rebuild",
            PeriodicSyncWorker.shouldRebuildStartupCache(
                didSyncAnyData = false,
                existingSnapshot = null,
                activeProfileId = "default",
                nowEpochSec = now,
            ),
        )
        assertTrue(
            "Profile mismatch must rebuild",
            PeriodicSyncWorker.shouldRebuildStartupCache(
                didSyncAnyData = false,
                existingSnapshot = freshWithLiveEpg,
                activeProfileId = "profile-2",
                nowEpochSec = now,
            ),
        )
        assertTrue(
            "Stale snapshot past freshness window must rebuild",
            PeriodicSyncWorker.shouldRebuildStartupCache(
                didSyncAnyData = false,
                existingSnapshot = freshWithLiveEpg.copy(savedAtEpochSec = now - PeriodicSyncWorker.STARTUP_CACHE_NOOP_FRESH_SEC),
                activeProfileId = "default",
                nowEpochSec = now,
            ),
        )
        assertTrue(
            "Snapshot whose cached EPG summaries are all expired must rebuild",
            PeriodicSyncWorker.shouldRebuildStartupCache(
                didSyncAnyData = false,
                existingSnapshot = freshWithLiveEpg.copy(
                    guideSummaries = mapOf(
                        "ch-1" to listOf(
                            CachedProgramSummary(
                                sourceId = "s1",
                                tvgIdLower = "espn.us",
                                startEpochSec = now - 3600L,
                                endEpochSec = now - 10L,
                                title = "Ended Show",
                            ),
                        ),
                    ),
                ),
                activeProfileId = "default",
                nowEpochSec = now,
            ),
        )
        assertFalse(PeriodicSyncWorker.shouldRunWalMaintenanceAtTickEnd(didIptvWrite = false, didPlexWork = false))
        assertTrue(PeriodicSyncWorker.shouldRunWalMaintenanceAtTickEnd(didIptvWrite = true, didPlexWork = false))
        assertTrue(PeriodicSyncWorker.shouldRunWalMaintenanceAtTickEnd(didIptvWrite = false, didPlexWork = true))
    }

    @Test
    fun b4_androidAutoDvrRuleEvaluatorForwardsEffectiveGuideIds() = runTest {
        val nowSec = 1_700_000_000L
        val channel = ChannelEntity(
            channelId = "ch-no-tvg",
            sourceId = "src-1",
            streamRef = "http://192.168.1.50/live/1.ts",
            tvgId = "",
            tvgIdLower = "",
            title = "ESPN HD",
            bucket = "Sports",
        )
        val program = EpgProgramEntity(
            sourceId = "src-1",
            tvgIdLower = "espn.us",
            startEpochSec = nowSec + 3600L,
            endEpochSec = nowSec + 7200L,
            title = "Championship Final",
        )
        val rule = AutoDvrRuleEntity(
            id = "rule-1",
            label = "Championship",
            ruleType = AutoDvrRuleTypes.KEYWORD,
            matchQuery = "Championship",
            enabled = true,
        )
        val scheduledWithoutMap = ArrayList<Recording>()
        AutoDvrRuleEvaluator.evaluateAndSchedule(
            context = stubContext(),
            rules = listOf(rule),
            upcomingPrograms = listOf(program),
            channels = listOf(channel),
            existingRecordings = emptyList(),
            nowSec = nowSec,
            scheduleFn = { rec, _, _ -> scheduledWithoutMap.add(rec) },
        )
        assertEquals(0, scheduledWithoutMap.size)

        val scheduledWithMap = ArrayList<Recording>()
        val result = AutoDvrRuleEvaluator.evaluateAndSchedule(
            context = stubContext(),
            rules = listOf(rule),
            upcomingPrograms = listOf(program),
            channels = listOf(channel),
            existingRecordings = emptyList(),
            nowSec = nowSec,
            scheduleFn = { rec, _, _ -> scheduledWithMap.add(rec) },
            effectiveGuideIds = mapOf("ch-no-tvg" to "espn.us"),
        )
        assertEquals(1, result.scheduledCount)
        assertEquals(1, scheduledWithMap.size)
        assertEquals("ch-no-tvg", scheduledWithMap.single().channelId)
    }
}
