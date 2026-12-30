package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.api.*
import com.sun.jna.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.*

class AuditDesktopPlayer {
    private val mpv = FakeLibMpvApi()
    private val commands = CopyOnWriteArrayList<List<String>>()
    private val enteringDestroy = CountDownLatch(1)
    private val releaseDestroy = CountDownLatch(1)
    private var block = false
    private val temp = Files.createTempDirectory("player-review-").toFile()
    private val paths = WindowsPlatformPaths.detect(temp).ensureDirectories()
    private val backend = object : WindowsDisplayHdrBackend {
        @Volatile var hdr = false
        override fun queryDisplayCapability(targetHwnd: Long) = DisplayHdrCapability(true, hdr, displayName = "fake")
        override fun setAdvancedColorEnabled(targetHwnd: Long, enabled: Boolean): Boolean { hdr = enabled; return true }
    }
    private val controller = WindowsDisplayHdrController(backend)
    private val engine = LibMpvPlaybackEngine(paths = paths, audioEndpointMonitor = null, desktopOsProvider = { DesktopOs.WINDOWS }, forceSoftwareRender = true, displayHdrController = controller)
    private val req = ResolvedPlaybackRequest(url = File(paths.recordingsDir, "one.ts").apply { writeBytes(ByteArray(188)) }.absolutePath, userAgent = "Test")
    private val cfg = SlotPlaybackConfig(channelId = "one", isLive = false)

    @Before fun init() {
        LibMpvNative.apiForTest = object : LibMpvApi by mpv {
            override fun mpv_command_async(ctx: Pointer, replyUserdata: Long, args: StringArray): Int {
                commands.add(args.getStringArray(0L, "UTF-8").toList())
                return 0
            }

            override fun mpv_terminate_destroy(ctx: Pointer) {
                if (block) {
                    enteringDestroy.countDown()
                    check(releaseDestroy.await(10, TimeUnit.SECONDS))
                }
            }

            override fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int {
                if (mpv.strings["video-params/gamma"] != null && name in listOf("width", "height") && format == LibMpvNative.MPV_FORMAT_INT64) {
                    data.setLong(0, if (name == "width") 1920L else 1080L)
                    return 0
                }
                return mpv.mpv_get_property(ctx, name, format, data)
            }
        }
        engine.attachNativeWindow(0, 999L)
    }

    @After fun end() {
        releaseDestroy.countDown()
        engine.shutdown()
        LibMpvNative.apiForTest = null
        temp.deleteRecursively()
    }

    private suspend fun untilDone(ready: () -> Boolean) { withTimeout(5000) { while(!ready()) delay(5) } }
    private fun loadEvents() {
        mpv.deliver(LibMpvNative.MPV_EVENT_START_FILE, Memory(8).apply { clear() })
        mpv.deliver(LibMpvNative.MPV_EVENT_FILE_LOADED)
    }
    @Test fun slotReplacedDuringTeardown() = runBlocking {
        val original = engine.acquireSlot(0)
        original.open(req, cfg)
        block = true
        val old = launch(Dispatchers.IO) { engine.releaseSlot(0) }
        try {
            check(enteringDestroy.await(5, TimeUnit.SECONDS))
            engine.acquireSlot(0).open(req, cfg.copy(channelId="two"))
            loadEvents()
            check(engine.slots.value[0]?.channelId == "two")
        } finally { releaseDestroy.countDown() }
        old.join()
        val statuses = CopyOnWriteArrayList<SlotPlaybackStatus>()
        engine.addListener(object : PlaybackEngineListener {
            override fun onPlaybackStatusChanged(slotId: Int, status: SlotPlaybackStatus) {
                statuses += status
            }
        })
        original.stop()
        assertFalse("A retired handle reported its replacement idle", SlotPlaybackStatus.IDLE in statuses)
        assertTrue(engine.hasSlot(0))
        assertEquals("two", engine.slots.value[0]?.channelId)
    }

    @Test fun globalReleaseDoesNotResetTheNewOwnersDisplayOrPlaybackProxy() = runBlocking {
        engine.acquireSlot(0).open(req, cfg)
        block = true
        val old = launch(Dispatchers.IO) { engine.releaseAll() }
        val replacementProxy = try {
            check(enteringDestroy.await(5, TimeUnit.SECONDS))
            startHdr()
            engine.sharedOrOwnedPlaybackProxy()
        } finally {
            releaseDestroy.countDown()
        }
        old.join()
        check(controller.awaitPendingAsyncForTest())
        assertTrue("An old releaseAll restored the replacement's HDR", backend.hdr)
        assertSame(replacementProxy, engine.sharedOrOwnedPlaybackProxy())
    }

    @Test fun reopenRestoresTheSelectedLanguageWhenSidecarsHaveIdenticalLabels() = checkSidecars(false)
    @Test fun reopenMatchesTheFileWhenSidecarsHaveTheSameLabelAndLanguage() = checkSidecars(true)

    private fun checkSidecars(matchFile: Boolean) = runBlocking {
        fun sidecar(lang: String, default: Boolean): ExternalSubtitleConfig {
            val file = File(paths.recordingsDir, "track-$default.srt").apply { writeText("1") }
            return ExternalSubtitleConfig(file.absolutePath, "application/x-subrip", lang, "Subtitles", default)
        }
        val slot = engine.acquireSlot(0)
        val wanted = sidecar("es", false)
        slot.open(req, cfg.copy(externalSubtitles = listOf(sidecar(if (matchFile) "es" else "en", true), wanted)))
        loadEvents()
        untilDone { commands.count { it.first() == "sub-add" } == 2 }
        mpv.strings["track-list"] = """[{"type":"sub","id":7,"title":"Subtitles","lang":"spa","external":true,"selected":true}]"""
        if (matchFile) mpv.strings["track-list/0/external-filename"] = wanted.url
        slot.selectTrack(TrackType.TEXT, "7")
        untilDone { engine.slots.value[0]?.subtitleTracks?.singleOrNull()?.isSelected == true }
        commands.clear()
        engine.detachNativeWindow(0)
        untilDone { mpv.loads.size == 2 }
        loadEvents()
        untilDone { commands.count { it.first() == "sub-add" } == 2 }
        val selected = commands.filter { it.first() == "sub-add" && it[2] == "select" }
        assertEquals(listOf(wanted.url), selected.map { it[1] })
    }

    @Test fun reopenRespectsSubtitlesOff() = runBlocking {
        val srt = File(paths.recordingsDir, "test.srt").apply { writeText("1") }
        val ext = ExternalSubtitleConfig(srt.absolutePath, "application/x-subrip", isDefault = true)
        val slot = engine.acquireSlot(0)
        slot.open(req, cfg.copy(externalSubtitles = listOf(ext)))
        loadEvents()
        untilDone { commands.any { it.first()=="sub-add" } }
        assertEquals("select", commands.last { it.first() == "sub-add" }[2])
        slot.selectTrack(TrackType.TEXT, null)
        untilDone { mpv.strings["sid"] == "no" }
        commands.clear()
        engine.detachNativeWindow(0)
        untilDone { mpv.loads.size == 2 }
        assertEquals("no", mpv.strings["sid"])
        loadEvents()
        untilDone { commands.any { it.first()=="sub-add" } }
        assertNotEquals("select", commands.last { it.first()=="sub-add" }[2])
    }

    private suspend fun startHdr() {
        engine.acquireSlot(0).open(req, cfg)
        loadEvents()
        mpv.strings["video-params/gamma"] = "pq"
        mpv.deliver(LibMpvNative.MPV_EVENT_VIDEO_RECONFIG)
        check(controller.awaitPendingAsyncForTest())
        check(backend.hdr)
    }

    @Test fun restoreHdrOnEnd() = runBlocking {
        startHdr()
        val end = Memory(16).apply { clear() }
        mpv.deliver(LibMpvNative.MPV_EVENT_END_FILE, end)
        assertEquals(SlotPlaybackStatus.ENDED, engine.slots.value[0]?.status)
        mpv.deliver(LibMpvNative.MPV_EVENT_VIDEO_RECONFIG)
        check(controller.awaitPendingAsyncForTest())
        assertFalse("HDR remained enabled at EOF", backend.hdr)
    }

    @Test fun restoreHdrOnErrorButIgnoreStaleEntry() = runBlocking {
        startHdr()
        val event = Memory(16).apply {
            clear()
            setInt(0, LibMpvNative.MPV_END_FILE_REASON_ERROR)
            setLong(8, 99L)
        }
        mpv.deliver(LibMpvNative.MPV_EVENT_END_FILE, event)
        check(controller.awaitPendingAsyncForTest())
        assertTrue("A stale entry changed HDR", backend.hdr)
        event.setLong(8, 0L)
        mpv.deliver(LibMpvNative.MPV_EVENT_END_FILE, event)
        assertEquals(SlotPlaybackStatus.ERROR, engine.slots.value[0]?.status)
        check(controller.awaitPendingAsyncForTest())
        assertFalse("HDR remained enabled on error", backend.hdr)
    }
    @Test fun restoreHdrOnAudioOnly() = runBlocking {
        startHdr()
        mpv.strings.remove("video-params/gamma")
        mpv.strings["track-list"] = """[{"type":"audio","selected":true,"id":1,"codec":"aac"}]"""
        engine.acquireSlot(0).open(req, cfg.copy(channelId = "radio", isLive = true))
        loadEvents()
        mpv.deliver(LibMpvNative.MPV_EVENT_VIDEO_RECONFIG)
        check(controller.awaitPendingAsyncForTest())
        check(engine.slots.value[0]?.audioTracks?.single()?.isSelected == true)
        assertFalse("HDR remained enabled on an audio-only channel", backend.hdr)
    }

    @Test fun videoMetadataArrivingBeforeTheVideoTrackDoesNotSuppressHdr() = runBlocking {
        engine.acquireSlot(0).open(req, cfg)
        mpv.strings["track-list"] = """[{"type":"audio","selected":true,"id":1}]"""
        loadEvents()
        mpv.strings["video-params/gamma"] = "pq"
        mpv.deliver(LibMpvNative.MPV_EVENT_VIDEO_RECONFIG)
        check(controller.awaitPendingAsyncForTest())
        assertFalse(backend.hdr)
        mpv.strings["track-list"] = """[{"type":"video","selected":true,"id":1}]"""
        mpv.deliverIntProperty("track-list/count", 1)
        check(controller.awaitPendingAsyncForTest())
        assertTrue("A suppressed HDR observation was cached as delivered", backend.hdr)
    }
}
