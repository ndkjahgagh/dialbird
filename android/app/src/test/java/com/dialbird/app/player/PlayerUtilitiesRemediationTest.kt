package com.dialbird.app.player

import android.app.Activity
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CuesWithTiming
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.util.Base64
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

@OptIn(UnstableApi::class)
class PlayerUtilitiesRemediationTest {
    @Test
    fun unsupportedVideoTimestampsAreNotPolledAsAnAudioClockFallback() {
        assertFalse(advertisesVideoPts(null))
        assertFalse(advertisesVideoPts("vo-passes,estimated-frame-number,playback-time,time-pos"))
        assertFalse(advertisesVideoPts("some-video-pts,video-pts-other"))
        assertTrue(advertisesVideoPts("vo-passes, video-pts,playback-time"))
    }


    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // 1. PL-P1-5: CuelessMkvExtractor Cluster 0xE7 Timecode parsing & no-poison
    // -------------------------------------------------------------------------

    private fun buildSyntheticCluster(
        timecodeMs: Long?,
        prependVoidBytes: Int = 0,
        unknownClusterSize: Boolean = false,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        if (prependVoidBytes > 0) {
            body.write(0xEC) // EBML Void ID
            body.write(0x80 or prependVoidBytes)
            repeat(prependVoidBytes) { body.write(0x00) }
        }
        if (timecodeMs != null) {
            body.write(0xE7) // Cluster Timecode ID
            val tcBytes = ByteArray(4) { i -> ((timecodeMs ushr (24 - i * 8)) and 0xFF).toByte() }
            body.write(0x84) // 4-byte uint size VINT
            body.write(tcBytes)
        }
        // SimpleBlock (0xA3) with 4 bytes payload
        body.write(0xA3)
        body.write(0x84)
        body.write(byteArrayOf(0x81.toByte(), 0x00, 0x00, 0x80.toByte()))

        val payload = body.toByteArray()
        val cluster = ByteArrayOutputStream()
        cluster.write(byteArrayOf(0x1F, 0x43, 0xB6.toByte(), 0x75)) // Cluster ID
        if (unknownClusterSize) {
            cluster.write(0xFF) // 1-byte unknown size VINT
        } else {
            cluster.write(0x80 or payload.size)
        }
        cluster.write(payload)
        return cluster.toByteArray()
    }

    private fun buildSyntheticInfoWithTimecodeScale(scaleNs: Long): ByteArray {
        val child = ByteArrayOutputStream()
        child.write(byteArrayOf(0x2A, 0xD7.toByte(), 0xB1.toByte())) // TimecodeScale ID
        child.write(0x84) // 4-byte uint
        for (i in 0 until 4) {
            child.write(((scaleNs ushr (24 - i * 8)) and 0xFF).toInt())
        }
        val childBytes = child.toByteArray()
        val info = ByteArrayOutputStream()
        info.write(byteArrayOf(0x15, 0x49, 0xA9.toByte(), 0x66)) // Info ID
        info.write(0x80 or childBytes.size)
        info.write(childBytes)
        return info.toByteArray()
    }

    @Test
    fun seekHeadReferenceCannotShadowRealInfo() {
        val segment = byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0xff.toByte())
        val seekHead = byteArrayOf(
            0x11, 0x4d, 0x9b.toByte(), 0x74, 0x8e.toByte(),
            0x4d, 0xbb.toByte(), 0x8b.toByte(),
            0x53, 0xab.toByte(), 0x84.toByte(), 0x15, 0x49, 0xa9.toByte(), 0x66,
            0x53, 0xac.toByte(), 0x81.toByte(), 0x13,
        )
        val scale = CuelessMkvSeekPolicy.parseInfoTimecodeScaleNs(
            segment + seekHead + buildSyntheticInfoWithTimecodeScale(100_000L),
        )
        assertEquals(100_000L, scale)
        assertEquals(1_000_000L, CuelessMkvSeekPolicy.parseClusterTimecodeUs(
            buildSyntheticCluster(timecodeMs = 10_000L), 0, timecodeScaleNs = scale!!,
        ))
    }

    @Test
    fun cuelessMkvParsesActualClusterTimecodeWithDefaultAndCustomScale() {
        val cluster = buildSyntheticCluster(timecodeMs = 42_500L, prependVoidBytes = 3)
        val prefixed = byteArrayOf(0x00, 0x01, 0x02) + cluster
        val idx = CuelessMkvSeekPolicy.findClusterMarkerIndex(prefixed)
        assertEquals(3, idx)
        assertEquals(
            42_500_000L,
            CuelessMkvSeekPolicy.parseClusterTimecodeUs(prefixed, clusterOffset = idx),
        )

        // Streaming / unknown-size Cluster (0xFF size VINT) parses cleanly too.
        val streamingCluster = buildSyntheticCluster(timecodeMs = 15_000L, unknownClusterSize = true)
        assertEquals(
            15_000_000L,
            CuelessMkvSeekPolicy.parseClusterTimecodeUs(streamingCluster, clusterOffset = 0),
        )

        // Custom TimecodeScale from Matroska Info (0x2AD7B1): 500_000 ns (0.5 ms per tick).
        val info = buildSyntheticInfoWithTimecodeScale(500_000L)
        val parsedScale = CuelessMkvSeekPolicy.parseInfoTimecodeScaleNs(info)
        assertEquals(500_000L, parsedScale)
        assertEquals(
            21_250_000L,
            CuelessMkvSeekPolicy.parseClusterTimecodeUs(
                buf = prefixed,
                clusterOffset = idx,
                timecodeScaleNs = parsedScale!!,
            ),
        )

        // Cluster lacking 0xE7 before 0xA3 SimpleBlock returns null (never fabricates a timestamp).
        val noTimecodeCluster = buildSyntheticCluster(timecodeMs = null)
        assertNull(CuelessMkvSeekPolicy.parseClusterTimecodeUs(noTimecodeCluster, clusterOffset = 0))
    }

    private class ByteArrayExtractorInput(
        private val data: ByteArray,
        private var pos: Long = 0L,
    ) : ExtractorInput {
        private var peekPos: Long = pos

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val avail = (data.size - pos.toInt()).coerceAtLeast(0)
            if (avail == 0) return C.RESULT_END_OF_INPUT
            val n = minOf(length, avail)
            System.arraycopy(data, pos.toInt(), buffer, offset, n)
            pos += n
            peekPos = pos
            return n
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            if (pos + length > data.size) return false
            System.arraycopy(data, pos.toInt(), target, offset, length)
            pos += length
            peekPos = pos
            return true
        }

        override fun readFully(target: ByteArray, offset: Int, length: Int) {
            check(readFully(target, offset, length, false))
        }

        override fun skip(length: Int): Int {
            val n = minOf(length, (data.size - pos.toInt()).coerceAtLeast(0))
            pos += n
            peekPos = pos
            return n
        }

        override fun skipFully(length: Int, allowEndOfInput: Boolean): Boolean {
            if (pos + length > data.size) return false
            pos += length
            peekPos = pos
            return true
        }

        override fun skipFully(length: Int) {
            check(skipFully(length, false))
        }

        override fun peek(target: ByteArray, offset: Int, length: Int): Int {
            val avail = (data.size - peekPos.toInt()).coerceAtLeast(0)
            if (avail == 0) return C.RESULT_END_OF_INPUT
            val n = minOf(length, avail)
            System.arraycopy(data, peekPos.toInt(), target, offset, n)
            peekPos += n
            return n
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
            if (peekPos + length > data.size) return false
            System.arraycopy(data, peekPos.toInt(), target, offset, length)
            peekPos += length
            return true
        }

        override fun peekFully(target: ByteArray, offset: Int, length: Int) {
            check(peekFully(target, offset, length, false))
        }

        override fun advancePeekPosition(length: Int, allowEndOfInput: Boolean): Boolean {
            if (peekPos + length > data.size) return false
            peekPos += length
            return true
        }

        override fun advancePeekPosition(length: Int) {
            check(advancePeekPosition(length, false))
        }

        override fun resetPeekPosition() {
            peekPos = pos
        }

        override fun getPeekPosition(): Long = peekPos
        override fun getPosition(): Long = pos
        override fun getLength(): Long = data.size.toLong()
        override fun <E : Throwable> setRetryPosition(position: Long, e: E) {
            pos = position
            peekPos = position
            throw e
        }
    }

    @Test
    fun cuelessMkvExtractorRecordsRealTimecodeAndNeverPoisonsIndexWhen0xE7Absent() {
        val fileBytes = ByteArray(16_384)
        val info = buildSyntheticInfoWithTimecodeScale(1_000_000L)
        System.arraycopy(info, 0, fileBytes, 0, info.size)

        // Cluster A at byte offset 8_200 carries ACTUAL timecode 75_000_000 us (75s), even though
        // the caller sought with a linear guess of 50_000_000 us (50s).
        val clusterA = buildSyntheticCluster(timecodeMs = 75_000L)
        System.arraycopy(clusterA, 0, fileBytes, 8_200, clusterA.size)

        // Cluster B at byte offset 12_100 has NO 0xE7 timecode (must NOT poison seekIndex!).
        val clusterB = buildSyntheticCluster(timecodeMs = null)
        System.arraycopy(clusterB, 0, fileBytes, 12_100, clusterB.size)

        var emittedSeekMap: SeekMap? = null
        val delegate = object : Extractor {
            override fun sniff(input: ExtractorInput): Boolean = true
            override fun init(output: ExtractorOutput) {
                output.seekMap(SeekMap.Unseekable(100_000_000L))
            }
            override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = Extractor.RESULT_CONTINUE
            override fun seek(position: Long, timeUs: Long) = Unit
            override fun release() = Unit
        }
        val extractor = CuelessMkvExtractor(delegate)
        extractor.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = error("unused")
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) {
                emittedSeekMap = seekMap
            }
        })

        // Initial read at offset 0 probes Info TimecodeScale and totalLength.
        val posHolder = PositionHolder()
        extractor.read(ByteArrayExtractorInput(fileBytes, pos = 0L), posHolder)
        val seekMap = checkNotNull(emittedSeekMap)
        assertTrue(seekMap.isSeekable)

        // Seek near Cluster A with guessed pendingSeekTimeUs = 50s -> finds Cluster A at 8_200 with real 75s timecode.
        extractor.seek(position = 8_000L, timeUs = 50_000_000L)
        val resA = extractor.read(ByteArrayExtractorInput(fileBytes, pos = 8_000L), posHolder)
        assertEquals(Extractor.RESULT_SEEK, resA)
        assertEquals(8_200L, posHolder.position)
        // Seeking to 75s now hits the recorded real offset 8_200 (proving 75s was recorded, not guessed 50s!).
        assertEquals(8_200L, seekMap.getSeekPoints(75_000_000L).first.position)
        assertNotEquals(8_200L, seekMap.getSeekPoints(50_000_000L).first.position)

        // Seek near Cluster B (missing 0xE7) with guessed 90s -> falls back to verified Cluster A and does not poison the index.
        val beforePoisonEstimate = seekMap.getSeekPoints(90_000_000L).first.position
        extractor.seek(position = 12_000L, timeUs = 90_000_000L)
        val resB = extractor.read(ByteArrayExtractorInput(fileBytes, pos = 12_000L), posHolder)
        assertEquals(Extractor.RESULT_SEEK, resB)
        assertEquals(8_200L, posHolder.position)
        assertEquals(beforePoisonEstimate, seekMap.getSeekPoints(90_000_000L).first.position)
    }

    private class CuelessSeekHarness(private val fileBytes: ByteArray, durationUs: Long) {
        val delegateReadPositions = mutableListOf<Long>()
        val delegateSeeks = mutableListOf<Pair<Long, Long>>()
        lateinit var seekMap: SeekMap
        private val extractor = CuelessMkvExtractor(object : Extractor {
            override fun sniff(input: ExtractorInput): Boolean = true
            override fun init(output: ExtractorOutput) = output.seekMap(SeekMap.Unseekable(durationUs))
            override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
                delegateReadPositions += input.position
                return Extractor.RESULT_CONTINUE
            }
            override fun seek(position: Long, timeUs: Long) {
                delegateSeeks += position to timeUs
            }
            override fun release() = Unit
        })

        init {
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = error("unused")
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) {
                    this@CuelessSeekHarness.seekMap = seekMap
                }
            })
            extractor.read(ByteArrayExtractorInput(fileBytes), PositionHolder())
        }

        /** Seeks like the player does and returns the offset at which the delegate resumes parsing. */
        fun seekTo(timeUs: Long): Long {
            delegateReadPositions.clear()
            delegateSeeks.clear()
            val holder = PositionHolder()
            var position = seekMap.getSeekPoints(timeUs).first.position
            extractor.seek(position, timeUs)
            repeat(32) {
                if (extractor.read(ByteArrayExtractorInput(fileBytes, position), holder) != Extractor.RESULT_SEEK) {
                    return delegateReadPositions.single()
                }
                assertTrue("delegate must not read before a Cluster is found", delegateReadPositions.isEmpty())
                position = holder.position
            }
            error("seek did not settle")
        }
    }

    private fun cuelessFile(sizeBytes: Int, vararg clusters: Pair<Int, Long>): ByteArray {
        val fileBytes = ByteArray(sizeBytes)
        for ((offset, timecodeMs) in clusters) {
            val cluster = buildSyntheticCluster(timecodeMs = timecodeMs)
            System.arraycopy(cluster, 0, fileBytes, offset, cluster.size)
        }
        return fileBytes
    }

    @Test
    fun cuelessMkvSeekPastLastClusterHeaderResumesAtLastClusterInsteadOfFileStart() {
        val mib = 1024 * 1024
        val harness = CuelessSeekHarness(
            cuelessFile(6 * mib, mib to 10_000L, 3 * mib - 5_000 to 85_000L, 3 * mib to 90_000L),
            durationUs = 100_000_000L,
        )
        assertEquals(3L * mib, harness.seekTo(100_000_000L))
        assertEquals(3L * mib to 90_000_000L, harness.delegateSeeks.last())
        // The cluster found behind the estimate is indexed for later seeks.
        assertEquals(3L * mib, harness.seekMap.getSeekPoints(90_000_000L).first.position)
    }

    @Test
    fun cuelessMkvBackwardScanFindsClusterHeaderStraddlingWindowBoundary() {
        val mib = 1024 * 1024
        val size = 5 * mib
        val clusterOffset = size - 64 - 2 * mib - 2
        val harness = CuelessSeekHarness(cuelessFile(size, clusterOffset to 80_000L), durationUs = 100_000_000L)
        assertEquals(clusterOffset.toLong(), harness.seekTo(100_000_000L))
        assertEquals(clusterOffset.toLong() to 80_000_000L, harness.delegateSeeks.last())
    }

    @Test
    fun cuelessMkvBackwardScanUsesEarliestLaterClusterAndOtherwiseRestartsAtZero() {
        val mib = 1024 * 1024
        val onlyLater = CuelessSeekHarness(
            cuelessFile(4 * mib, mib to 95_000L, 2 * mib to 97_000L),
            durationUs = 100_000_000L,
        )
        assertEquals(mib.toLong(), onlyLater.seekTo(90_000_000L))
        assertEquals(mib.toLong() to 95_000_000L, onlyLater.delegateSeeks.last())

        val noClusters = CuelessSeekHarness(cuelessFile(5 * mib), durationUs = 100_000_000L)
        assertEquals(0L, noClusters.seekTo(100_000_000L))
        assertEquals(0L to 0L, noClusters.delegateSeeks.last())
    }

    // -------------------------------------------------------------------------
    // 2. PL-P1-7 & PL-P2-9: VodReplayCache active-reader clear & async orphan sweeps
    // -------------------------------------------------------------------------

    @Test
    fun delayedVideoSelectionGetsAFullStallWindowAndStarvationNeverTriggersFallback() {
        val delayed = TileStartupWindow(0L, 8_000L)
        assertEquals(TileStartupWindow.Action.RECHECK, delayed.poll(8_000L, false))
        assertEquals(TileStartupWindow.Action.RECHECK, delayed.poll(9_000L, true))
        assertEquals(TileStartupWindow.Action.RECHECK, delayed.poll(15_000L, false))
        assertEquals(TileStartupWindow.Action.RECHECK, delayed.poll(16_000L, true))
        assertEquals(TileStartupWindow.Action.RECHECK, delayed.poll(23_999L, true))
        assertEquals(TileStartupWindow.Action.ESCALATE, delayed.poll(24_000L, true))
        val starved = TileStartupWindow(0L, 8_000L)
        assertEquals(TileStartupWindow.Action.STOP, starved.poll(68_000L, false))
    }

    @Test
    fun vodReplayCacheDefersReleaseAndWipeUntilAllActiveReadersClose() {
        val coordinator = VodReplayCache.ActiveCacheLifecycleCoordinator()
        assertEquals(
            VodReplayCache.ActiveCacheLifecycleCoordinator.ClearAction.RELEASE_AND_WIPE_NOW,
            coordinator.requestClear(hasLiveCache = true),
        )
        coordinator.onTeardownComplete()
        val teardowns = mutableListOf<VodReplayCache.ActiveCacheLifecycleCoordinator.DeferredTeardown>()

        var openCount = 0
        var closeCount = 0
        val okDelegate = object : DataSource {
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long {
                openCount++
                return 100L
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
            override fun getUri(): Uri? = null
            override fun close() {
                closeCount++
            }
        }
        val reader1 = VodReplayCache.RefCountedCacheDataSource(
            cached = DataSource.Factory { okDelegate },
            upstream = DataSource.Factory { error("unexpected fallback") },
            onAcquireReader = coordinator::tryOpenReader,
            onReleaseReader = { teardowns += coordinator.onReaderClosed() },
        )
        val reader2 = VodReplayCache.RefCountedCacheDataSource(
            cached = DataSource.Factory { okDelegate },
            upstream = DataSource.Factory { error("unexpected fallback") },
            onAcquireReader = coordinator::tryOpenReader,
            onReleaseReader = { teardowns += coordinator.onReaderClosed() },
        )

        assertEquals(100L, reader1.openInternal { openCount++; 100L })
        assertEquals(100L, reader2.openInternal { openCount++; 100L })
        assertEquals(2, coordinator.activeReaderCount)

        // Clearing while active readers are open must evict keys in-place and defer full wipe.
        assertEquals(
            VodReplayCache.ActiveCacheLifecycleCoordinator.ClearAction.EVICT_KEYS_AND_DEFER_WIPE,
            coordinator.requestClear(hasLiveCache = true),
        )
        // A reader opened after the clear must bypass the cache instead of extending its life.
        assertFalse(coordinator.tryOpenReader())
        assertEquals(2, coordinator.activeReaderCount)

        // Closing first reader keeps activeReaderCount == 1; deferred wipe must wait.
        reader1.close()
        assertEquals(1, coordinator.activeReaderCount)
        assertEquals(listOf(VodReplayCache.ActiveCacheLifecycleCoordinator.DeferredTeardown.NONE), teardowns)

        // Closing final reader triggers the wipe, and the cache stays unpinnable until it has run.
        reader2.close()
        assertEquals(0, coordinator.activeReaderCount)
        assertEquals(VodReplayCache.ActiveCacheLifecycleCoordinator.DeferredTeardown.WIPE, teardowns.last())
        assertFalse(coordinator.tryOpenReader())
        assertEquals(
            VodReplayCache.ActiveCacheLifecycleCoordinator.ClearAction.RELEASE_AND_WIPE_NOW,
            coordinator.requestClear(hasLiveCache = true),
        )
        assertFalse(coordinator.tryOpenReader())
        coordinator.onTeardownComplete()

        // A release alone is deferred the same way, and a pending wipe takes precedence over it.
        assertTrue(coordinator.tryOpenReader())
        assertFalse(coordinator.requestRelease())
        assertFalse(coordinator.tryOpenReader())
        assertEquals(
            VodReplayCache.ActiveCacheLifecycleCoordinator.DeferredTeardown.RELEASE,
            coordinator.onReaderClosed(),
        )
        assertFalse(coordinator.tryOpenReader())
        assertTrue(coordinator.requestRelease())
        assertTrue(coordinator.tryOpenReader())
        assertFalse(coordinator.requestRelease())
        coordinator.requestClear(hasLiveCache = true)
        assertEquals(
            VodReplayCache.ActiveCacheLifecycleCoordinator.DeferredTeardown.WIPE,
            coordinator.onReaderClosed(),
        )
        coordinator.onTeardownComplete()

        // Failed open() must roll back reader refcount cleanly (never leak active reader count).
        val failingReader = VodReplayCache.RefCountedCacheDataSource(
            cached = DataSource.Factory { okDelegate },
            upstream = DataSource.Factory { error("unexpected fallback") },
            onAcquireReader = coordinator::tryOpenReader,
            onReleaseReader = { coordinator.onReaderClosed() },
        )
        val err = runCatching {
            failingReader.openInternal { throw IOException("simulated open failure") }
        }.exceptionOrNull()
        assertTrue(err is IOException)
        assertEquals(0, coordinator.activeReaderCount)
        assertEquals(2, openCount)
        assertEquals(3, closeCount)

        var cacheAlive = true
        var releases = 0
        var upstreamReads = 0
        val survivingReader = VodReplayCache.RefCountedCacheDataSource(
            cached = DataSource.Factory { check(cacheAlive); okDelegate },
            upstream = DataSource.Factory { upstreamReads++; okDelegate },
            onAcquireReader = { cacheAlive },
            onReleaseReader = { releases++ },
        )
        survivingReader.openInternal { 10L }
        survivingReader.close()
        cacheAlive = false
        survivingReader.openInternal { 7L }
        survivingReader.close()
        assertEquals(1, upstreamReads)
        assertEquals(1, releases)
    }

    @Test
    fun legacyOrphanSweepsRunAsynchronouslyOffCallerThread() = runBlocking {
        val cacheRoot = tempFolder.newFolder("async_cache_sweeps")
        val tsDir = File(cacheRoot, "dialbird_timeshift_sessions").apply { mkdirs() }
        val orphanBin = File(tsDir, "timeshift_old.bin").apply { writeText("stale") }
        val keepTxt = File(tsDir, "keep.txt").apply { writeText("keep") }

        val vodDir = File(cacheRoot, "media3_vod_cache").apply { mkdirs() }
        val orphanTmp = File(vodDir, "partial.tmp").apply { writeText("stale") }
        val keepExo = File(vodDir, "valid.exo").apply { writeText("valid") }

        val calls = AtomicInteger()
        val caller = Thread.currentThread()
        var worker: Thread? = null
        val context = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getCacheDir(): File {
                calls.incrementAndGet()
                worker = Thread.currentThread()
                return cacheRoot
            }
        }
        val cleanup = LiveTimeshiftCache.Cleanup()
        val first = checkNotNull(cleanup.schedule(context))
        assertNull(cleanup.schedule(context))
        first.join()
        assertFalse(first.isCancelled)
        assertEquals(1, calls.get())
        assertTrue(worker !== caller)
        VodReplayCache.sweepOrphanCacheFilesAsync(cacheRoot).join()

        assertFalse(orphanBin.exists())
        assertTrue(keepTxt.exists())
        assertFalse(orphanTmp.exists())
        assertTrue(keepExo.exists())
    }

    // -------------------------------------------------------------------------
    // 3. PL-P2-4: PgsMergeSubtitleParserFactory cue count & bitmap pixel budget
    // -------------------------------------------------------------------------

    @Test
    fun pgsMergeEnforcesCueCountAndBitmapPixelBudgetDroppingOldestFirst() {
        assertEquals(16, PgsMergeSubtitleParserFactory.MAX_MERGED_CUES)
        assertEquals(4_194_304L, PgsMergeSubtitleParserFactory.MAX_MERGED_PIXELS)

        // 24 overlapping cues -> capped to newest 16 cues in chronological order.
        val manyCues = (1..24).map { i -> Cue.Builder().setText("Cue #$i").build() }
        val normalized = PgsMergeSubtitleParserFactory.normalizeBitmapCuesWithTiming(
            CuesWithTiming(manyCues, 1_000_000L, C.TIME_UNSET),
        )
        assertEquals(16, normalized.cues.size)
        assertEquals("Cue #9", normalized.cues.first().text.toString())
        assertEquals("Cue #24", normalized.cues.last().text.toString())

        // Bitmap pixel budget: 4 bitmap cues * 1.5M px = 6.0M px > 4_194_304 px budget.
        // Oldest 2 bitmap cues must be evicted while preserving text cue and newest 2 bitmap cues.
        val bmpOld1 = Cue.Builder().setText("bmp-old-1").build()
        val bmpOld2 = Cue.Builder().setText("bmp-old-2").build()
        val textMid = Cue.Builder().setText("text-mid").build()
        val bmpNew1 = Cue.Builder().setText("bmp-new-1").build()
        val bmpNew2 = Cue.Builder().setText("bmp-new-2").build()
        val pixelSizes = mapOf(
            bmpOld1 to 1_500_000L,
            bmpOld2 to 1_500_000L,
            textMid to 0L,
            bmpNew1 to 1_500_000L,
            bmpNew2 to 1_500_000L,
        )

        val bounded = PgsMergeSubtitleParserFactory.enforceCueMemoryBudget(
            cues = listOf(bmpOld1, bmpOld2, textMid, bmpNew1, bmpNew2),
            pixelCounter = { cue -> pixelSizes[cue] ?: 0L },
        )
        assertEquals(listOf(textMid, bmpNew1, bmpNew2), bounded)
        assertTrue(bounded.sumOf { pixelSizes[it] ?: 0L } <= PgsMergeSubtitleParserFactory.MAX_MERGED_PIXELS)
    }

    // -------------------------------------------------------------------------
    // 4. PL-P2-6: BroadcastLoudnessAudioProcessor bulk block DSP parity
    // -------------------------------------------------------------------------

    @Test
    fun bulkBlockLoudnessProcessorMatchesScalarPerFrameDspBitForBit() {
        val configs = listOf(
            BroadcastLoudnessMode.OFF to 140,
            BroadcastLoudnessMode.STANDARD to 100,
            BroadcastLoudnessMode.SPEECH to 135,
            BroadcastLoudnessMode.NIGHT to 125,
        )
        val channels = 6
        val sampleRate = 48_000
        val totalFrames = 1024 // spans multiple 256-frame bulk blocks

        for ((mode, gainPercent) in configs) {
            // --- PCM 16-bit unaligned 3 x 4096-byte chunks (= 1024 6-ch frames) ---
            val pcm16Input = ByteArray(totalFrames * channels * 2)
            val inBuf16 = ByteBuffer.wrap(pcm16Input).order(ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until totalFrames) {
                for (c in 0 until channels) {
                    val wave = sin(2.0 * PI * (300.0 + c * 170.0) * f / sampleRate)
                    val amp = if (f % 97 == 0) 29_000.0 else 4_500.0
                    inBuf16.putShort((wave * amp).roundToInt().toShort())
                }
            }

            // Reference scalar frame-by-frame output
            val refOut16 = ByteArray(pcm16Input.size)
            val refSrc16 = ByteBuffer.wrap(pcm16Input).order(ByteOrder.LITTLE_ENDIAN)
            val refDst16 = ByteBuffer.wrap(refOut16).order(ByteOrder.LITTLE_ENDIAN)
            val refState16 = BroadcastLoudnessDsp.ProcessorState()
            val refCfg16 = BroadcastLoudnessDsp.compileConfig(mode, gainPercent, sampleRate, refState16)
            val scratch16 = FloatArray(channels)
            for (f in 0 until totalFrames) {
                for (c in 0 until channels) scratch16[c] = refSrc16.getShort().toFloat() / 32_768f
                BroadcastLoudnessDsp.processFrameCompiled(scratch16, channels, refCfg16, refState16)
                for (c in 0 until channels) {
                    val s = (scratch16[c] * 32_767f).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                    refDst16.putShort(s)
                }
            }

            // Bulk processor fed in unaligned 4096-byte chunks
            val proc16 = BroadcastLoudnessAudioProcessor(
                modeProvider = { mode },
                gainPercentProvider = { gainPercent },
            )
            proc16.configure(AudioProcessor.AudioFormat(sampleRate, channels, C.ENCODING_PCM_16BIT))
            proc16.flush()
            val bulkOut16 = ByteArrayOutputStream(pcm16Input.size)
            var offset16 = 0
            while (offset16 < pcm16Input.size) {
                val len = minOf(4096, pcm16Input.size - offset16)
                val slice = ByteBuffer.wrap(pcm16Input, offset16, len).order(ByteOrder.LITTLE_ENDIAN)
                proc16.queueInput(slice)
                assertEquals(0, slice.remaining())
                val out = proc16.output
                val chunk = ByteArray(out.remaining())
                out.get(chunk)
                bulkOut16.write(chunk)
                offset16 += len
            }
            assertArrayEquals("PCM-16 bulk mismatch for mode=$mode gain=$gainPercent", refOut16, bulkOut16.toByteArray())

            // --- PCM Float32 unaligned 4096-byte chunks ---
            val pcmFloatInput = ByteArray(totalFrames * channels * 4)
            val inBufF = ByteBuffer.wrap(pcmFloatInput).order(ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until totalFrames) {
                for (c in 0 until channels) {
                    val wave = sin(2.0 * PI * (240.0 + c * 210.0) * f / sampleRate).toFloat()
                    val amp = if (f % 53 == 0) 0.92f else 0.14f
                    inBufF.putFloat(wave * amp)
                }
            }

            val refOutF = ByteArray(pcmFloatInput.size)
            val refSrcF = ByteBuffer.wrap(pcmFloatInput).order(ByteOrder.LITTLE_ENDIAN)
            val refDstF = ByteBuffer.wrap(refOutF).order(ByteOrder.LITTLE_ENDIAN)
            val refStateF = BroadcastLoudnessDsp.ProcessorState()
            val refCfgF = BroadcastLoudnessDsp.compileConfig(mode, gainPercent, sampleRate, refStateF)
            val scratchF = FloatArray(channels)
            for (f in 0 until totalFrames) {
                for (c in 0 until channels) scratchF[c] = refSrcF.getFloat()
                BroadcastLoudnessDsp.processFrameCompiled(scratchF, channels, refCfgF, refStateF)
                for (c in 0 until channels) refDstF.putFloat(scratchF[c].coerceIn(-1.0f, 1.0f))
            }

            val procF = BroadcastLoudnessAudioProcessor(
                modeProvider = { mode },
                gainPercentProvider = { gainPercent },
            )
            procF.configure(AudioProcessor.AudioFormat(sampleRate, channels, C.ENCODING_PCM_FLOAT))
            procF.flush()
            val bulkOutF = ByteArrayOutputStream(pcmFloatInput.size)
            var offsetF = 0
            while (offsetF < pcmFloatInput.size) {
                val len = minOf(4096, pcmFloatInput.size - offsetF)
                val slice = ByteBuffer.wrap(pcmFloatInput, offsetF, len).order(ByteOrder.LITTLE_ENDIAN)
                procF.queueInput(slice)
                assertEquals(0, slice.remaining())
                val out = procF.output
                val chunk = ByteArray(out.remaining())
                out.get(chunk)
                bulkOutF.write(chunk)
                offsetF += len
            }
            assertArrayEquals("PCM-Float bulk mismatch for mode=$mode gain=$gainPercent", refOutF, bulkOutF.toByteArray())
        }
    }

    // -------------------------------------------------------------------------
    // 5. PL-P2-8: AndroidCaBundleExporter process-boot cache & 0600 hardening
    // -------------------------------------------------------------------------

    @Test
    fun caBundleExporterCachesAcrossInstancesPerProcessAndHardensPermissions() = runBlocking {
        AndroidCaBundleExporter.clearProcessCacheForTest()
        try {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val cert = tmf.trustManagers
                .filterIsInstance<X509TrustManager>()
                .flatMap { it.acceptedIssuers.toList() }
                .first()

            val apexDir = tempFolder.newFolder("ca_cache_apex")
            val sysDir = tempFolder.newFolder("ca_cache_sys")
            val outFile = File(tempFolder.newFolder("ca_cache_out"), "cacerts.pem")
            val pemBody = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded)
            File(apexDir, "0001.0").writeText("-----BEGIN CERTIFICATE-----\n$pemBody\n-----END CERTIFICATE-----\n")

            val exporter1 = AndroidCaBundleExporter(
                outputFile = outFile,
                apexConscryptDir = apexDir,
                systemCacertsDir = sysDir,
                androidKeyStoreProvider = { null },
            )
            val res1 = exporter1.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
            assertEquals(1, exporter1.exportAttempts)
            assertTrue(res1.pemFile.isFile && res1.pemFile.canRead() && res1.pemFile.canWrite())

            // On POSIX filesystems, verify strict 0600 permissions were applied before rename.
            runCatching { Files.getPosixFilePermissions(outFile.toPath()) }.getOrNull()?.let { perms ->
                assertEquals(PosixFilePermissions.fromString("rw-------"), perms)
            }

            // Second exporter instance pointing at the same target hits process cache with 0 re-scans.
            val exporter2 = AndroidCaBundleExporter(
                outputFile = outFile,
                apexConscryptDir = apexDir,
                systemCacertsDir = sysDir,
                androidKeyStoreProvider = { null },
            )
            val res2 = exporter2.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
            assertEquals(0, exporter2.exportAttempts)
            assertEquals(res1.certificateCount, res2.certificateCount)

            // Deleting the exported bundle invalidates the process cache and re-exports cleanly.
            assertTrue(outFile.delete())
            val res3 = exporter2.ensureCaBundlePem() as AndroidCaBundleExporter.CaBundleResult.Success
            assertEquals(1, exporter2.exportAttempts)
            assertTrue(res3.pemFile.isFile && res3.pemFile.length() > 0L)
        } finally {
            AndroidCaBundleExporter.clearProcessCacheForTest()
        }
    }

    // -------------------------------------------------------------------------
    // 6. PL-P2-10: ExternalPlayerLauncher resultCode gating & async DNS validation
    // -------------------------------------------------------------------------

    @Test
    fun externalPlayerResultParserRejectsBogusCanceledZeroAndFailedIntents() {
        // RESULT_CANCELED with bogus position = 0 must be rejected (never clobber resume progress).
        assertNull(
            ExternalPlayerLauncher.parseResultExtras(
                resultCode = Activity.RESULT_CANCELED,
                endBy = null,
                positionRaw = 0L,
                durationRaw = 3_600_000L,
            ),
        )
        assertNull(
            ExternalPlayerLauncher.parseResultExtras(
                resultCode = Activity.RESULT_CANCELED,
                endBy = "user",
                positionRaw = null,
                durationRaw = 3_600_000L,
            ),
        )
        // Explicit error exits must be rejected even with RESULT_OK or positive position.
        assertNull(
            ExternalPlayerLauncher.parseResultExtras(
                resultCode = Activity.RESULT_OK,
                endBy = "error",
                positionRaw = 120_000L,
                durationRaw = 3_600_000L,
            ),
        )
        assertNull(
            ExternalPlayerLauncher.parseResultExtras(
                resultCode = Activity.RESULT_CANCELED,
                endBy = "error",
                positionRaw = 120_000L,
                durationRaw = 3_600_000L,
            ),
        )
        // Arbitrary unknown/failed result codes must be rejected.
        assertNull(
            ExternalPlayerLauncher.parseResultExtras(
                resultCode = Activity.RESULT_FIRST_USER,
                endBy = "user",
                positionRaw = 240_000L,
                durationRaw = 3_600_000L,
            ),
        )
        // Valid RESULT_OK and VLC RESULT_CANCELED with genuine positive progress still succeed.
        val okRes = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_OK,
            endBy = "user",
            positionRaw = 180_000L,
            durationRaw = 3_600_000L,
        )
        assertNotNull(okRes)
        assertEquals(180_000L, okRes!!.positionMs)
        assertFalse(okRes.completed)

        val vlcCanceledPositive = ExternalPlayerLauncher.parseResultExtras(
            resultCode = Activity.RESULT_CANCELED,
            endBy = null,
            positionRaw = 960_000L,
            durationRaw = 1_000_000L,
        )
        assertNotNull(vlcCanceledPositive)
        assertFalse(vlcCanceledPositive!!.completed)
        assertEquals(960_000L, vlcCanceledPositive.positionMs)
    }

    @Test
    fun externalPlayerValidateDestinationAsyncRunsOffCallerThreadAndBlocksPrivateLan() = runBlocking {
        val callerThread = Thread.currentThread().name
        var lookupThread: String? = null
        val publicReq = ResolvedPlaybackRequest(
            url = "https://cdn.example.com/movie.mp4",
            userAgent = "Dialbird/3.5.4",
            allowPrivateLan = false,
        )
        val ok = ExternalPlayerLauncher.validateDestinationAsync(
            request = publicReq,
            dnsLookup = {
                lookupThread = Thread.currentThread().name
                arrayOf(InetAddress.getByName("93.184.216.34"))
            },
        )
        assertNull(ok)
        assertNotNull(lookupThread)
        assertNotEquals("DNS validation must dispatch off caller thread onto Dispatchers.IO", callerThread, lookupThread)

        val blockedLan = ExternalPlayerLauncher.validateDestinationAsync(
            request = publicReq,
            dnsLookup = { arrayOf(InetAddress.getByName("192.168.1.50")) },
        )
        assertEquals(ExternalPlayerLauncher.Result.BLOCKED_DESTINATION, blockedLan)

        // APP-P1-9: Public RFC 6052 Well-Known NAT64 (64:ff9b::/96) is allowed on IPv6-only carriers,
        // while private/IMDS NAT64 and non-NAT64 embedded IPv4 (6to4 / Teredo) remain blocked.
        val allowedPublicNat64 = ExternalPlayerLauncher.validateDestinationAsync(
            request = publicReq,
            dnsLookup = { arrayOf(InetAddress.getByName("64:ff9b::8.8.8.8")) },
        )
        assertNull(allowedPublicNat64)

        val blockedImdsNat64 = ExternalPlayerLauncher.validateDestinationAsync(
            request = publicReq,
            dnsLookup = { arrayOf(InetAddress.getByName("64:ff9b::169.254.169.254")) },
        )
        assertEquals(ExternalPlayerLauncher.Result.BLOCKED_DESTINATION, blockedImdsNat64)

        val blockedPrivateNat64 = ExternalPlayerLauncher.validateDestinationAsync(
            request = publicReq,
            dnsLookup = { arrayOf(InetAddress.getByName("64:ff9b::192.168.1.50")) },
        )
        assertEquals(ExternalPlayerLauncher.Result.BLOCKED_DESTINATION, blockedPrivateNat64)

        val blockedSixToFour = ExternalPlayerLauncher.validateDestinationAsync(
            request = publicReq,
            dnsLookup = { arrayOf(InetAddress.getByName("2002:0808:0808::1")) },
        )
        assertEquals(ExternalPlayerLauncher.Result.BLOCKED_DESTINATION, blockedSixToFour)
    }

    // -------------------------------------------------------------------------
    // 7. PL-P3-1 + libmpv defensive polish: split delegates, snapshot, frame guard
    // -------------------------------------------------------------------------

    @Test
    fun mpvDecompositionPreservesSessionSnapshotAndZeroFrameGuard() {
        assertEquals(
            MpvSurfaceCoordinator.resolveForegroundRestoreVo(false, true, "gpu-next"),
            AndroidMpvPlaybackEngine.resolveForegroundRestoreVo(false, true, "gpu-next"),
        )

        // Lock-free immutable session snapshot state mapping
        val snap = MpvSessionSnapshot(
            slotId = 0,
            prepGen = 7L,
            channelId = "ch_mpv",
            isLive = false,
            status = SlotPlaybackStatus.READY,
            playWhenReady = true,
            isSeekable = true,
            playbackSpeed = 1.25f,
            hasMediaItem = true,
            durationMs = 7_200_000L,
            positionMsProvider = { 90_000L },
            bufferedMsProvider = { 12_000L },
        )
        assertEquals(Player.STATE_READY, snap.toMedia3PlaybackState())
        assertEquals(90_000L, snap.positionMsProvider())
        assertEquals(12_000L, snap.bufferedMsProvider())
        assertEquals(Player.STATE_IDLE, MpvSessionSnapshot.idle(0).toMedia3PlaybackState())

        // Zero-frame guard: when GPU vo-passes token is null and zero frames have rendered,
        // firstFrameRendered must NOT be falsely latched.
        val (zeroConfirmed, zeroToken) = AndroidMpvPlaybackEngine.shouldLatchFirstFrameRendered(
            sample = AndroidMpvPlaybackEngine.VideoOutputSample(
                token = null,
                estimatedFrameNumber = 0L,
                videoPtsMs = 0L,
            ),
            previousFallbackToken = null,
        )
        assertFalse(zeroConfirmed)
        assertNull(zeroToken)

        // Positive estimated-frame-number confirms real frame presentation and yields a liveness token.
        val (estConfirmed, estToken) = AndroidMpvPlaybackEngine.shouldLatchFirstFrameRendered(
            sample = AndroidMpvPlaybackEngine.VideoOutputSample(
                token = null,
                estimatedFrameNumber = 4L,
                videoPtsMs = null,
            ),
            previousFallbackToken = null,
        )
        assertTrue(estConfirmed)
        assertEquals(4L, estToken)

        // Without estimated-frame-number, video-pts requires progression across two samples.
        val (ptsFirstConfirmed, ptsFirstToken) = AndroidMpvPlaybackEngine.shouldLatchFirstFrameRendered(
            sample = AndroidMpvPlaybackEngine.VideoOutputSample(
                token = null,
                estimatedFrameNumber = null,
                videoPtsMs = 1_000L,
            ),
            previousFallbackToken = null,
        )
        assertFalse(ptsFirstConfirmed)
        assertEquals(1_000L, ptsFirstToken)

        val (ptsSecondConfirmed, ptsSecondToken) = AndroidMpvPlaybackEngine.shouldLatchFirstFrameRendered(
            sample = AndroidMpvPlaybackEngine.VideoOutputSample(
                token = null,
                estimatedFrameNumber = null,
                videoPtsMs = 1_042L,
            ),
            previousFallbackToken = ptsFirstToken,
        )
        assertTrue(ptsSecondConfirmed)
        assertEquals(1_042L, ptsSecondToken)

        // GPU vo-passes token confirms immediately.
        val (gpuConfirmed, gpuToken) = AndroidMpvPlaybackEngine.shouldLatchFirstFrameRendered(
            sample = AndroidMpvPlaybackEngine.VideoOutputSample(token = 0x1234L),
            previousFallbackToken = null,
        )
        assertTrue(gpuConfirmed)
        assertEquals(0x1234L, gpuToken)
    }

    @Test
    fun assOverlayConvertsNativeVideoTimeMicrosToMillisAndIgnoresNegative() {
        assertEquals(10_000L, AssOverlayController.subtitleTimeMs(12_000L, 2_000L))
        assertEquals(10_000L, AssOverlayController.subtitleTimeMs(8_000L, -2_000L))
        assertNull(AssOverlayController.subtitleTimeMs(1_999L, 2_000L))
        assertEquals(0L, AssOverlayController.subtitleTimeMs(2_000L, 2_000L))
        assertNull(AssOverlayController.nativeVideoTimeUsToMs(C.TIME_UNSET))
        assertNull(AssOverlayController.nativeVideoTimeUsToMs(-1L))
        assertEquals(0L, AssOverlayController.nativeVideoTimeUsToMs(0L))
        assertEquals(0L, AssOverlayController.nativeVideoTimeUsToMs(999L))
        assertEquals(1_234L, AssOverlayController.nativeVideoTimeUsToMs(1_234_567L))
        assertEquals(3_600_000L, AssOverlayController.nativeVideoTimeUsToMs(3_600_000_000L))
    }

    @Test
    fun mpvSessionStateClampsEmptyPlaylistToIdleOrEndedAndClearsLoading() {
        val bufferingWithoutItem = MpvSessionSnapshot(
            slotId = 0,
            prepGen = 1L,
            channelId = "ch_1",
            isLive = true,
            status = SlotPlaybackStatus.BUFFERING,
            playWhenReady = true,
            isBuffering = true,
            hasMediaItem = false,
        )
        val (emptyBufState, emptyBufLoading) = resolveSafePlaybackStateAndLoading(bufferingWithoutItem)
        assertEquals(Player.STATE_IDLE, emptyBufState)
        assertFalse(emptyBufLoading)

        val endedWithoutItem = bufferingWithoutItem.copy(status = SlotPlaybackStatus.ENDED)
        val (emptyEndedState, emptyEndedLoading) = resolveSafePlaybackStateAndLoading(endedWithoutItem)
        assertEquals(Player.STATE_ENDED, emptyEndedState)
        assertFalse(emptyEndedLoading)

        val bufferingWithItem = bufferingWithoutItem.copy(hasMediaItem = true)
        val (validBufState, validBufLoading) = resolveSafePlaybackStateAndLoading(bufferingWithItem)
        assertEquals(Player.STATE_BUFFERING, validBufState)
        assertTrue(validBufLoading)

        val endedWithItemAndStaleLoading = bufferingWithItem.copy(status = SlotPlaybackStatus.ENDED, isBuffering = true)
        val (endedState, endedLoading) = resolveSafePlaybackStateAndLoading(endedWithItemAndStaleLoading)
        assertEquals(Player.STATE_ENDED, endedState)
        assertFalse(endedLoading)
    }
}
