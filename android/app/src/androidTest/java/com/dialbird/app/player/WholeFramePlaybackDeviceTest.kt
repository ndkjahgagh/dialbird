package com.dialbird.app.player

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The clip marks every frame with an access unit delimiter, as broadcast streams do. Splitting each
 * frame at the marker doubles the decoder's input, and some decoders stop after a few frames.
 */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class WholeFramePlaybackDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val clip by lazy { instrumentation.context.assets.open("multiview-av.ts").use { it.readBytes() } }
    private lateinit var pool: IptvPlayerPool
    private lateinit var view: SurfaceView

    @Before
    fun setUp() {
        rule.runOnUiThread {
            view = SurfaceView(rule.activity)
            rule.activity.setContentView(view)
            pool = IptvPlayerPool(instrumentation.targetContext)
        }
    }

    @After
    fun tearDown() {
        if (::pool.isInitialized) rule.runOnUiThread { pool.releaseAll() }
    }

    private fun withHttpFeed(block: (base: String) -> Unit) {
        val address = NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
        assumeTrue("Requires RFC1918 IPv4 interface", address != null)
        ServerSocket(0).use { socket ->
            val base = "http://${address!!.hostAddress}:${socket.localPort}"
            val acceptThread = thread(isDaemon = true, name = "whole-frame-http-feed") {
                while (!socket.isClosed) {
                    val peer = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true, name = "whole-frame-http-peer") {
                        runCatching {
                            peer.use {
                                val input = it.getInputStream().bufferedReader()
                                val playlist = ".m3u8" in input.readLine().orEmpty()
                                while (!input.readLine().isNullOrEmpty()) { /* drain headers */ }
                                val body = if (playlist) PLAYLIST.toByteArray() else clip
                                val type = if (playlist) "application/vnd.apple.mpegurl" else "video/mp2t"
                                it.getOutputStream().write(
                                    "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                        .toByteArray() + body,
                                )
                            }
                        }
                    }
                }
            }
            try {
                block(base)
            } finally {
                runCatching { socket.close() }
                acceptThread.join(2_000)
            }
        }
    }

    @Test
    fun tenLocalChannelChangesRenderTheirFirstVideoFrame() = withHttpFeed { base ->
        val slot = rule.runOnUiThread {
            pool.getOrCreateSlot(
                slotIndex = 0,
                isMultiView = false,
                enableMediaSession = false,
                config = PlayerEngineConfig(useLibassForAss = false),
            ).also { it.player.setVideoSurfaceView(view) }
        }
        repeat(10) { index ->
            val path = "channel-$index.ts"
            val rendered = CountDownLatch(1)
            var startedAt = 0L
            var firstFrameMs = 0L
            val listener = object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (rendered.count == 0L) return
                    if (slot.player.currentMediaItem?.localConfiguration?.uri?.lastPathSegment != path) return
                    firstFrameMs = SystemClock.elapsedRealtime() - startedAt
                    rendered.countDown()
                }
            }
            try {
                rule.runOnUiThread {
                    slot.player.addListener(listener)
                    startedAt = SystemClock.elapsedRealtime()
                    pool.playStream(slot, path, ResolvedPlaybackRequest("$base/$path", "Dialbird test", allowPrivateLan = true))
                }
                assertTrue("No rendered frame for channel $index", rendered.await(20, TimeUnit.SECONDS))
                instrumentation.sendStatus(2, Bundle().apply {
                    putInt("channelIndex", index)
                    putLong("firstFrameMs", firstFrameMs)
                })
            } finally {
                rule.runOnUiThread { slot.player.removeListener(listener) }
            }
        }
    }

    @Test fun liveTransportStreamKeepsMoving() = withHttpFeed { base -> assertKeepsMoving { openLive(base, "live.ts") } }

    @Test fun hlsStreamKeepsMoving() = withHttpFeed { base -> assertKeepsMoving { openLive(base, "live.m3u8") } }

    @Test
    fun recordingKeepsMoving() {
        val file = File(instrumentation.targetContext.cacheDir, "whole-frame.ts").apply { writeBytes(clip) }
        var player: ExoPlayer? = null
        try {
            assertKeepsMoving {
                pool.createSavedRecordingPlayer(PlayerEngineConfig(useLibassForAss = false)).also {
                    player = it
                    it.setVideoSurfaceView(view)
                    it.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                    it.prepare()
                    it.play()
                }
            }
        } finally {
            rule.runOnUiThread { player?.release() }
            file.delete()
        }
    }

    private fun openLive(base: String, path: String): ExoPlayer {
        val slot = pool.getOrCreateSlot(
            slotIndex = 0,
            isMultiView = false,
            enableMediaSession = false,
            config = PlayerEngineConfig(useLibassForAss = false),
        )
        slot.player.setVideoSurfaceView(view)
        pool.playStream(slot, path, ResolvedPlaybackRequest("$base/$path", "Dialbird test", allowPrivateLan = true))
        return slot.player
    }

    private fun assertKeepsMoving(open: () -> ExoPlayer) {
        val player = rule.runOnUiThread(open)
        val deadline = SystemClock.elapsedRealtime() + 20_000L
        var shown = 0
        var sent = 0
        while (shown < FRAMES && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50)
            rule.runOnUiThread {
                player.videoDecoderCounters?.let {
                    shown = it.renderedOutputBufferCount + it.droppedBufferCount + it.skippedOutputBufferCount
                    sent = it.queuedInputBufferCount
                }
            }
        }
        val state = rule.runOnUiThread<String> { "shown=$shown sent=$sent state=${player.playbackState} error=${player.playerError}" }
        assertTrue("The picture stopped. $state", shown >= FRAMES)
        assertTrue("Frames reached the decoder in pieces. $state", sent < shown + FRAMES / 2)
    }

    private companion object {
        const val FRAMES = 120
        const val PLAYLIST = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:30\n#EXT-X-MEDIA-SEQUENCE:0\n" +
            "#EXTINF:24.0,\nclip.ts\n#EXT-X-ENDLIST\n"
    }
}
