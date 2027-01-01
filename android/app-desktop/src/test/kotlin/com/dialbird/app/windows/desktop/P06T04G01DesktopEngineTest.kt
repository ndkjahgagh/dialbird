package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.windows.desktop.player.FakeLibMpvApi
import com.dialbird.app.windows.desktop.player.LibMpvApi
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.MpvEventProperty
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Permanent asserting desktop unit tests covering:
 * - P06: `confirmedPositionMs()` unaffected by optimistic `seekTo` while `currentPositionMs()`
 *   stays responsive, stale pre-seek `time-pos` ignored, `onSeekCompleted` emitted on confirmation,
 *   non-live seeks use `"absolute+exact"`, and ENDED slots reject seeks.
 * - T04: `seekableRangeMs()` parsed from `demuxer-cache-state` and cleared on stop/new open.
 * - G01: `extraAllowedLocalRootsProvider` + `DesktopLocalMediaAccessRegistry` (directory & exact
 *   single-file grants, rejecting siblings / revoked / outside paths), drive-letter-independent
 *   volume ID formatting, and head/tail content fingerprint helper.
 * - D06: Room v23 `ReminderDao.markFiredIfTriggerMatches` protecting a postponed reminder.
 */
class P06T04G01DesktopEngineTest {

    private lateinit var tempDir: File
    private lateinit var paths: WindowsPlatformPaths
    private lateinit var mpv: FakeLibMpvApi
    private val recordedCommands = CopyOnWriteArrayList<List<String>>()
    private val retainedMemory = CopyOnWriteArrayList<Any>()

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("dialbird-p06-t04-g01-").toFile()
        paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        mpv = FakeLibMpvApi()
        recordedCommands.clear()
        retainedMemory.clear()
        LibMpvNative.apiForTest = object : LibMpvApi by mpv {
            override fun mpv_command(ctx: Pointer, args: StringArray): Int {
                recordedCommands.add(args.getStringArray(0L, "UTF-8").toList())
                return mpv.mpv_command(ctx, args)
            }
        }
    }

    @After
    fun tearDown() {
        LibMpvNative.apiForTest = null
        tempDir.deleteRecursively()
    }

    private fun deliverDoubleProperty(name: String, value: Double) {
        val property = MpvEventProperty()
        val memory = Memory(8).apply { setDouble(0, value) }
        property.name = name
        property.format = LibMpvNative.MPV_FORMAT_DOUBLE
        property.data = memory
        property.write()
        retainedMemory.add(property)
        retainedMemory.add(memory)
        mpv.deliver(LibMpvNative.MPV_EVENT_PROPERTY_CHANGE, property.pointer)
    }

    private suspend fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            delay(10)
        }
    }

    private fun localClip(dir: File, name: String): File =
        File(dir, name).apply { writeBytes(ByteArray(188) { 0x47 }) }

    @Test
    fun p06_confirmedClockIgnoresOptimisticSeekAndPreSeekSamplesAndGuardsEndedAndUsesAbsoluteExact() {
        val engine = LibMpvPlaybackEngine(
            paths = paths,
            useCustomGlRender = false,
            audioEndpointMonitor = null,
            desktopOsProvider = { DesktopOs.LINUX },
        )
        try {
            runBlocking {
                val seekCompletedEvents = CopyOnWriteArrayList<Pair<Int, Long>>()
                engine.addListener(
                    object : PlaybackEngineListener {
                        override fun onSeekCompleted(slotId: Int, confirmedPositionMs: Long) {
                            seekCompletedEvents.add(slotId to confirmedPositionMs)
                        }
                    },
                )
                val clip = localClip(paths.recordingsDir, "movie.ts")
                val slot = engine.acquireSlot(0)
                mpv.entryId = 1L
                slot.open(
                    ResolvedPlaybackRequest(url = clip.absolutePath, userAgent = "DialbirdTest/1.0", allowPrivateLan = true),
                    SlotPlaybackConfig(channelId = "movie-1", isLive = false, playWhenReady = true),
                )
                val startMem = Memory(8).apply { setLong(0, 1L) }
                retainedMemory.add(startMem)
                mpv.deliver(LibMpvNative.MPV_EVENT_START_FILE, startMem)
                mpv.deliver(LibMpvNative.MPV_EVENT_FILE_LOADED)

                // Initial decoder progress confirms 45s.
                deliverDoubleProperty("time-pos", 45.0)
                assertEquals(45_000L, slot.confirmedPositionMs())
                assertEquals(45_000L, slot.currentPositionMs())
                assertNull(slot.pendingSeekPositionMs())

                // Optimistic seek moves currentPositionMs() immediately while confirmedPositionMs() stays 45s.
                slot.seekTo(180_000L)
                assertEquals(180_000L, slot.currentPositionMs())
                assertEquals(180_000L, slot.pendingSeekPositionMs())
                assertEquals(45_000L, slot.confirmedPositionMs())

                // Wait for async seek command and verify non-live seek uses "absolute+exact".
                awaitUntil("absolute+exact seek command") {
                    recordedCommands.any { it.size >= 3 && it[0] == "seek" && it[2] == "absolute+exact" }
                }

                // Stale pre-seek time-pos sample before PLAYBACK_RESTART must be ignored.
                deliverDoubleProperty("time-pos", 46.5)
                assertEquals(45_000L, slot.confirmedPositionMs())
                assertEquals(180_000L, slot.pendingSeekPositionMs())
                assertTrue(seekCompletedEvents.isEmpty())

                // PLAYBACK_RESTART + post-seek time-pos settles confirmedPositionMs and fires onSeekCompleted.
                mpv.deliver(LibMpvNative.MPV_EVENT_PLAYBACK_RESTART)
                deliverDoubleProperty("time-pos", 179.75)
                assertEquals(179_750L, slot.confirmedPositionMs())
                assertNull(slot.pendingSeekPositionMs())
                assertEquals(179_750L, slot.currentPositionMs())
                awaitUntil("onSeekCompleted callback") { seekCompletedEvents.isNotEmpty() }
                assertEquals(listOf(0 to 179_750L), seekCompletedEvents.toList())

                // Transition slot to ENDED via MPV_EVENT_END_FILE(EOF) and verify seekTo is rejected.
                val eofMem = Memory(16).apply {
                    setInt(0, LibMpvNative.MPV_END_FILE_REASON_EOF)
                    setInt(4, 0)
                    setLong(8, 1L)
                }
                retainedMemory.add(eofMem)
                mpv.deliver(LibMpvNative.MPV_EVENT_END_FILE, eofMem)
                assertEquals(SlotPlaybackStatus.ENDED, engine.slots.value[0]?.status)

                val seekCountBeforeEnded = recordedCommands.count { it.firstOrNull() == "seek" }
                slot.seekTo(10_000L)
                delay(50)
                assertEquals(179_750L, slot.confirmedPositionMs())
                assertNull(slot.pendingSeekPositionMs())
                assertEquals(seekCountBeforeEnded, recordedCommands.count { it.firstOrNull() == "seek" })
            }
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun d18_playbackRestartWhileSeekUndispatchedDoesNotPrematurelySettlePendingSeek() {
        val liveTimePosSec = AtomicReference<Double?>(45.0)
        LibMpvNative.apiForTest = object : LibMpvApi by mpv {
            override fun mpv_command(ctx: Pointer, args: StringArray): Int {
                recordedCommands.add(args.getStringArray(0L, "UTF-8").toList())
                return mpv.mpv_command(ctx, args)
            }

            override fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int {
                if (name == "time-pos" && format == LibMpvNative.MPV_FORMAT_DOUBLE) {
                    val value = liveTimePosSec.get() ?: return -1
                    data.setDouble(0, value)
                    return 0
                }
                return mpv.mpv_get_property(ctx, name, format, data)
            }
        }
        val engine = LibMpvPlaybackEngine(
            paths = paths,
            useCustomGlRender = false,
            audioEndpointMonitor = null,
            desktopOsProvider = { DesktopOs.LINUX },
        )
        val allowSeek1 = CountDownLatch(1)
        val allowSeek2 = CountDownLatch(1)
        try {
            runBlocking {
                val seekCompletedEvents = CopyOnWriteArrayList<Pair<Int, Long>>()
                engine.addListener(
                    object : PlaybackEngineListener {
                        override fun onSeekCompleted(slotId: Int, confirmedPositionMs: Long) {
                            seekCompletedEvents.add(slotId to confirmedPositionMs)
                        }
                    },
                )
                val clip = localClip(paths.recordingsDir, "d18-seek.ts")
                val slot = engine.acquireSlot(0)
                mpv.entryId = 1L
                slot.open(
                    ResolvedPlaybackRequest(url = clip.absolutePath, userAgent = "DialbirdTest/1.0", allowPrivateLan = true),
                    SlotPlaybackConfig(channelId = "movie-d18", isLive = false, playWhenReady = true),
                )
                val startMem = Memory(8).apply { setLong(0, 1L) }
                retainedMemory.add(startMem)
                mpv.deliver(LibMpvNative.MPV_EVENT_START_FILE, startMem)
                mpv.deliver(LibMpvNative.MPV_EVENT_FILE_LOADED)
                deliverDoubleProperty("time-pos", 45.0)
                assertEquals(45_000L, slot.confirmedPositionMs())

                // Gate seek #1 before markSeekDispatched() runs so dispatchedSeekSeq stays 0L.
                val seek1Queued = CountDownLatch(1)
                engine.beforeSeekDispatchHookForTest = { _, _ ->
                    seek1Queued.countDown()
                    allowSeek1.await(5, TimeUnit.SECONDS)
                }
                slot.seekTo(180_000L)
                assertTrue("Timed out waiting for seek #1 worker pickup", seek1Queued.await(5, TimeUnit.SECONDS))

                // An unrelated MPV_EVENT_PLAYBACK_RESTART while dispatchedSeekSeq == 0L must NOT settle pending seek #1.
                mpv.deliver(LibMpvNative.MPV_EVENT_PLAYBACK_RESTART)
                assertEquals(180_000L, slot.pendingSeekPositionMs())
                assertEquals(45_000L, slot.confirmedPositionMs())
                assertTrue("Undispatched seek must not emit onSeekCompleted", seekCompletedEvents.isEmpty())

                // Release seek #1 dispatch, then deliver the real restart at 180s.
                allowSeek1.countDown()
                awaitUntil("seek #1 mpv command") {
                    recordedCommands.any { it.size >= 3 && it[0] == "seek" && it[1] == "180.000" }
                }
                liveTimePosSec.set(180.0)
                mpv.deliver(LibMpvNative.MPV_EVENT_PLAYBACK_RESTART)
                assertNull(slot.pendingSeekPositionMs())
                assertEquals(180_000L, slot.confirmedPositionMs())
                awaitUntil("seek #1 onSeekCompleted") { seekCompletedEvents.size == 1 }
                assertEquals(listOf(0 to 180_000L), seekCompletedEvents.toList())

                // Verify dispatchedSeekSeq was reset to 0L on completion: seek #2 undispatched must also reject restart.
                val seek2Queued = CountDownLatch(1)
                engine.beforeSeekDispatchHookForTest = { _, _ ->
                    seek2Queued.countDown()
                    allowSeek2.await(5, TimeUnit.SECONDS)
                }
                slot.seekTo(240_000L)
                assertTrue("Timed out waiting for seek #2 worker pickup", seek2Queued.await(5, TimeUnit.SECONDS))

                mpv.deliver(LibMpvNative.MPV_EVENT_PLAYBACK_RESTART)
                assertEquals(240_000L, slot.pendingSeekPositionMs())
                assertEquals(180_000L, slot.confirmedPositionMs())
                assertEquals(1, seekCompletedEvents.size)

                allowSeek2.countDown()
                awaitUntil("seek #2 mpv command") {
                    recordedCommands.any { it.size >= 3 && it[0] == "seek" && it[1] == "240.000" }
                }
                liveTimePosSec.set(240.0)
                mpv.deliver(LibMpvNative.MPV_EVENT_PLAYBACK_RESTART)
                assertNull(slot.pendingSeekPositionMs())
                assertEquals(240_000L, slot.confirmedPositionMs())
                awaitUntil("seek #2 onSeekCompleted") { seekCompletedEvents.size == 2 }
                assertEquals(listOf(0 to 180_000L, 0 to 240_000L), seekCompletedEvents.toList())
            }
        } finally {
            allowSeek1.countDown()
            allowSeek2.countDown()
            engine.shutdown()
        }
    }

    @Test
    fun t04_seekableRangeParsedFromDemuxerCacheStateAndClearedOnStop() {
        val engine = LibMpvPlaybackEngine(
            paths = paths,
            useCustomGlRender = false,
            audioEndpointMonitor = null,
            desktopOsProvider = { DesktopOs.LINUX },
        )
        try {
            runBlocking {
                val clip = localClip(paths.recordingsDir, "live-timeshift.ts")
                val slot = engine.acquireSlot(0)
                slot.open(
                    ResolvedPlaybackRequest(url = clip.absolutePath, userAgent = "DialbirdTest/1.0", allowPrivateLan = true),
                    SlotPlaybackConfig(channelId = "live-1", isLive = true, playWhenReady = true),
                )
                mpv.strings["demuxer-cache-state"] =
                    """{"seekable-ranges":[{"start":15.0,"end":240.5}]}"""
                mpv.deliver(LibMpvNative.MPV_EVENT_START_FILE)
                mpv.deliver(LibMpvNative.MPV_EVENT_FILE_LOADED)

                assertEquals(SeekableRangeMs(15_000L, 240_500L), slot.seekableRangeMs())

                slot.stop()
                assertNull("stop() must clear cached seekable range", slot.seekableRangeMs())
            }
        } finally {
            engine.shutdown()
        }
    }

    @Test
    fun g01_localMediaRegistryConfinesDirectoryAndSingleFileGrantsAndVolumeIdentityIsDriveLetterIndependent() {
        val grantedDir = File(tempDir, "granted-movies").apply { mkdirs() }
        val singleDir = File(tempDir, "single-folder").apply { mkdirs() }
        val revokedDir = File(tempDir, "revoked-folder").apply { mkdirs() }
        val outsideDir = File(tempDir, "outside-secret").apply { mkdirs() }

        val nestedMovie = localClip(File(grantedDir, "Action").apply { mkdirs() }, "film.mkv")
        val grantedSingle = localClip(singleDir, "allowed.mp4")
        val siblingSingle = localClip(singleDir, "sibling.mp4")
        val revokedFile = localClip(revokedDir, "revoked.mkv")
        val outsideFile = localClip(outsideDir, "private.mkv")

        val registry = DesktopLocalMediaAccessRegistry()
        registry.updateFromEntities(
            listOf(
                LocalMediaRootEntity(
                    rootId = "root-dir",
                    deviceId = "dev-1",
                    platformAccessRef = grantedDir.absolutePath,
                    displayName = "Movies",
                    scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
                    permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
                ),
                LocalMediaRootEntity(
                    rootId = "root-file",
                    deviceId = "dev-1",
                    platformAccessRef = grantedSingle.absolutePath,
                    displayName = "allowed.mp4",
                    scope = LocalMediaRootEntity.SCOPE_SINGLE_FILE,
                    permissionStatus = LocalMediaRootEntity.STATUS_GRANTED,
                ),
                LocalMediaRootEntity(
                    rootId = "root-revoked",
                    deviceId = "dev-1",
                    platformAccessRef = revokedDir.absolutePath,
                    displayName = "Revoked",
                    scope = LocalMediaRootEntity.SCOPE_DIRECTORY,
                    permissionStatus = LocalMediaRootEntity.STATUS_REVOKED,
                ),
            ),
        )

        assertTrue(registry.isAuthorizedLocalFile(nestedMovie.absolutePath))
        assertTrue(registry.isAuthorizedLocalFile(grantedSingle.absolutePath))
        assertFalse("Single-file grant must NEVER authorize sibling files", registry.isAuthorizedLocalFile(siblingSingle.absolutePath))
        assertFalse("REVOKED root must not authorize playback", registry.isAuthorizedLocalFile(revokedFile.absolutePath))
        assertFalse("Arbitrary outside path must be rejected", registry.isAuthorizedLocalFile(outsideFile.absolutePath))

        // Engine wired with extraAllowedLocalRootsProvider opens granted file and blocks outside file.
        val engine = LibMpvPlaybackEngine(
            paths = paths,
            useCustomGlRender = false,
            audioEndpointMonitor = null,
            extraAllowedLocalRootsProvider = registry::allowedLocalRoots,
            desktopOsProvider = { DesktopOs.LINUX },
        )
        try {
            runBlocking {
                val slot = engine.acquireSlot(0)
                slot.open(
                    ResolvedPlaybackRequest(url = nestedMovie.absolutePath, userAgent = "DialbirdTest/1.0", allowPrivateLan = true),
                    SlotPlaybackConfig(channelId = "local-1", isLive = false, playWhenReady = true),
                )
                assertEquals(1, mpv.loads.size)

                slot.open(
                    ResolvedPlaybackRequest(url = outsideFile.absolutePath, userAgent = "DialbirdTest/1.0", allowPrivateLan = true),
                    SlotPlaybackConfig(channelId = "local-blocked", isLive = false, playWhenReady = true),
                )
                assertEquals("Blocked local file must not reach mpv loadfile", 1, mpv.loads.size)
                assertEquals(SlotPlaybackStatus.ERROR, engine.slots.value[0]?.status)
            }
        } finally {
            engine.shutdown()
        }

        // Volume identity formatting is independent of drive letter.
        assertEquals(
            "win-vol:12345678-abcd-4000-8000-0123456789ab",
            DesktopLocalVolumeIdentity.formatWindowsVolumeId(
                volumeGuid = """\\?\Volume{12345678-ABCD-4000-8000-0123456789AB}\""",
                volumeSerialNumber = 0x1A2B3C4D,
            ),
        )
        assertEquals(
            "win-vsn:1a2b3c4d",
            DesktopLocalVolumeIdentity.formatWindowsVolumeId(volumeGuid = null, volumeSerialNumber = 0x1A2B3C4D),
        )
        assertNull(DesktopLocalVolumeIdentity.formatWindowsVolumeId(volumeGuid = null, volumeSerialNumber = 0))

        // Head/tail content fingerprint distinguishes same-size files with different payload bytes.
        val fileA = File(tempDir, "fp-a.bin").apply { writeBytes(ByteArray(131_072) { 0x11 }) }
        val fileB = File(tempDir, "fp-b.bin").apply {
            val bytes = ByteArray(131_072) { 0x11 }
            bytes[bytes.lastIndex] = 0x22
            writeBytes(bytes)
        }
        val fs = DesktopLocalMediaPlatform(
            com.dialbird.app.data.config.InMemoryPreferencesStore(),
            DesktopLocalMediaAccessRegistry(),
        ).platformFs
        fun fingerprint(file: File) = runBlocking {
            fs.computeLightweightFingerprint(tempDir.absolutePath, file.name, "", file.length())
        }
        val fpA = fingerprint(fileA)
        assertTrue(fpA.isNotEmpty())
        assertNotEquals(fpA, fingerprint(fileB))
        assertEquals(fpA, fingerprint(fileA))

        // File dialog options clear FOS_PICKFOLDERS and enforce FOS_FILEMUSTEXIST.
        val fileOpts = Win32WindowStyle.requiredFileDialogOptions(Win32WindowStyle.FOS_PICKFOLDERS)
        assertEquals(0, fileOpts and Win32WindowStyle.FOS_PICKFOLDERS)
        assertTrue((fileOpts and Win32WindowStyle.FOS_FILEMUSTEXIST) != 0)
        assertTrue((fileOpts and Win32WindowStyle.FOS_FORCEFILESYSTEM) != 0)
    }

    @Test
    fun d06_roomMarkFiredIfTriggerMatchesProtectsPostponedReminderFromStaleBroadcast() {
        val dbFile = File(tempDir, "dialbird-d06-test.db")
        val db = DialbirdDatabase.buildJvmDatabase(dbFile)
        try {
            runBlocking {
                val dao = db.reminderDao()
                // Rescheduled reminder now points to 1_750_003_600L (postponed by 1 hour from 1_750_000_000L).
                dao.upsert(
                    ReminderEntity(
                        reminderId = "rem-postponed",
                        title = "Big Game",
                        channelId = "ch-1",
                        gameId = "g-1",
                        triggerEpochSec = 1_750_003_600L,
                        fired = false,
                    ),
                )
                // Stale broadcast for old triggerEpochSec MUST NOT mark the postponed reminder fired.
                val staleUpdated = dao.markFiredIfTriggerMatches("rem-postponed", 1_750_000_000L)
                assertEquals(0, staleUpdated)
                assertFalse(dao.getById("rem-postponed")!!.fired)

                // Matching triggerEpochSec marks it fired exactly once.
                val matchedUpdated = dao.markFiredIfTriggerMatches("rem-postponed", 1_750_003_600L)
                assertEquals(1, matchedUpdated)
                assertTrue(dao.getById("rem-postponed")!!.fired)
                assertEquals(0, dao.markFiredIfTriggerMatches("rem-postponed", 1_750_003_600L))
            }
        } finally {
            db.close()
        }
    }
}
