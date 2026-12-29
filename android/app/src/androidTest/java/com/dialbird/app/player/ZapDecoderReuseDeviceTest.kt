package com.dialbird.app.player

import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Zaps between two live transport streams of a single-connection account through the real pool.
 * Pass `-e zaps N` for a longer measurement. Results are logged under the tag ZapDecoderReuse.
 */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class ZapDecoderReuseDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val zaps = InstrumentationRegistry.getArguments().getString("zaps")?.toIntOrNull()?.coerceAtLeast(2) ?: 6
    private val videoInits = AtomicInteger()
    private val videoReleases = AtomicInteger()
    private val audioInits = AtomicInteger()
    private lateinit var feed: LiveFeed
    private lateinit var pool: IptvPlayerPool
    private lateinit var slot: IptvPlayerPool.ManagedSlot
    private var nextChannel = 0

    /** Sends the clip, then null packets, so each connection stays open until the viewer closes it. */
    private class LiveFeed(private val clip: ByteArray, private val smallClip: ByteArray) : Closeable {
        private val address = NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            .also { assumeTrue("Requires RFC1918 IPv4 interface", it != null) }!!
        private val socket = ServerSocket(0)
        private val open = AtomicInteger()
        val served = AtomicInteger()
        val mostOpen = AtomicInteger()
        val host: String = address.hostAddress!!
        val base = "http://${address.hostAddress}:${socket.localPort}"

        init {
            thread(isDaemon = true, name = "zap-feed") {
                while (!socket.isClosed) {
                    val peer = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true, name = "zap-feed-viewer") { serve(peer) }
                }
            }
        }

        private fun serve(peer: Socket) = peer.use {
            val countedOpen = AtomicBoolean(true)
            val now = open.incrementAndGet()
            mostOpen.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            served.incrementAndGet()
            val clientClosed = CountDownLatch(1)
            fun releaseOpen() {
                if (countedOpen.compareAndSet(true, false)) {
                    open.decrementAndGet()
                }
                clientClosed.countDown()
            }
            try {
                runCatching {
                    val input = peer.getInputStream().bufferedReader()
                    val small = SMALL_PATH in input.readLine().orEmpty()
                    while (!input.readLine().isNullOrEmpty()) { /* drain headers */ }
                    // Detect client TCP FIN immediately rather than waiting for a write failure
                    // after a Thread.sleep(20) and kernel send-buffer fill.
                    val eofWatcher = thread(isDaemon = true, name = "zap-feed-eof") {
                        runCatching {
                            while (input.read() != -1) { /* wait for client FIN */ }
                        }
                        releaseOpen()
                        runCatching { peer.close() }
                    }
                    try {
                        val out = peer.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(if (small) smallClip else clip)
                        val filler = ByteArray(188) { -1 }
                        filler[0] = 0x47
                        filler[1] = 0x1F
                        filler[3] = 0x10
                        while (!socket.isClosed && clientClosed.count > 0L) {
                            out.write(filler)
                            out.flush()
                            clientClosed.await(5L, TimeUnit.MILLISECONDS)
                        }
                    } finally {
                        releaseOpen()
                        runCatching { peer.close() }
                        eofWatcher.join(500L)
                    }
                }
            } finally {
                releaseOpen()
            }
        }

        override fun close() = socket.close()
    }

    @Before
    fun setUp() {
        fun clip(name: String) = instrumentation.context.assets.open(name).use { it.readBytes() }
        feed = LiveFeed(clip("multiview-av.ts"), smallClip = clip("one-second.ts"))
        rule.runOnUiThread {
            pool = IptvPlayerPool(instrumentation.targetContext)
            slot = openSlot()
        }
        // Let initial audio-route registration and any debounced hotplug callback settle deterministically.
        instrumentation.waitForIdleSync()
        await("audio route capabilities settled") {
            pool.audioReceiverRegistered &&
                pool.pendingAudioReceiverRunnable == null &&
                pool.pendingAudioHotplugRunnable == null
        }
        rule.runOnUiThread {
            val view = SurfaceView(rule.activity)
            rule.activity.setContentView(view)
            slot = openSlot()
            slot.player.setVideoSurfaceView(view)
            slot.player.addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    videoInits.incrementAndGet()
                }

                override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                    videoReleases.incrementAndGet()
                }

                override fun onAudioDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    audioInits.incrementAndGet()
                }
            })
        }
    }

    @After
    fun tearDown() {
        if (::pool.isInitialized) rule.runOnUiThread { pool.releaseAll() }
        if (::feed.isInitialized) feed.close()
    }

    private fun openSlot() = pool.getOrCreateSlot(
        slotIndex = 0,
        isMultiView = false,
        enableMediaSession = false,
        config = PlayerEngineConfig(useLibassForAss = false),
    )

    private fun <T> onMain(block: () -> T): T = rule.runOnUiThread(block)

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        while (!onMain(condition)) {
            if (SystemClock.elapsedRealtime() > deadline) {
                throw AssertionError(
                    "Timed out waiting for $what. " + onMain {
                        "state=${slot.player.playbackState} error=${slot.player.playerError} inits=${videoInits.get()} " +
                            "releases=${videoReleases.get()} open=${feed.mostOpen.get()} served=${feed.served.get()}"
                    },
                )
            }
            SystemClock.sleep(5)
        }
    }

    /** Tunes the way the engine does. The slot must survive, otherwise there is nothing to reuse. */
    private fun zap(
        stopFirst: Boolean = false,
        base: String = feed.base,
        quota: ProviderQuota = ProviderQuota("zap-decoder-test", 1),
    ): String {
        val channel = "zap-${nextChannel++}"
        onMain {
            if (stopFirst) pool.stopStream(slot)
            assertTrue("The zap must reuse the slot", openSlot() === slot)
            pool.playStream(
                slot = slot,
                channelId = channel,
                request = ResolvedPlaybackRequest(
                    url = "$base/$channel.ts",
                    userAgent = "Dialbird test",
                    quota = quota,
                    allowPrivateLan = true,
                ),
            )
        }
        return channel
    }

    private fun zapToPicture(stopFirst: Boolean = false): Long {
        val start = SystemClock.elapsedRealtime()
        val channel = zap(stopFirst)
        await("a frame of $channel") { slot.firstFrameRendered && slot.renderedChannel.value == channel }
        val elapsed = SystemClock.elapsedRealtime() - start
        await("the end of the zap") { !slot.zapDecoders.active }
        onMain {
            assertNull(slot.player.playerError)
            assertTrue("The decoder name must survive reuse", slot.activeVideoDecoderName.isNotBlank())
            assertTrue("The picture size must be reported again", slot.videoWidth > 0 && slot.videoHeight > 0)
            assertTrue("Audio must be audible again", slot.audioConfirmed && slot.player.volume > 0f)
        }
        await("moving pictures on $channel") {
            slot.player.isPlaying && (slot.player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) >= 5
        }
        return elapsed
    }

    @Test
    fun consecutiveZapsShareOneVideoDecoderAndNeverOverlapConnections() {
        zapToPicture()
        assertEquals(1, videoInits.get())
        val audioBefore = audioInits.get()
        val reused = List(zaps) { zapToPicture() }
        val reusedInits = videoInits.get() - 1
        val reusedAudioInits = audioInits.get() - audioBefore
        val stopped = List(zaps) { zapToPicture(stopFirst = true) }
        val stoppedInits = videoInits.get() - 1 - reusedInits
        Log.i(
            "ZapDecoderReuse",
            "zaps=$zaps decoder=${onMain { slot.activeVideoDecoderName }} " +
                "kept: videoInits=$reusedInits audioInits=$reusedAudioInits firstFrameMs=$reused median=${median(reused)} | " +
                "full stop: videoInits=$stoppedInits firstFrameMs=$stopped median=${median(stopped)}",
        )
        assertEquals("A zap between identical formats must not create a video decoder", 0, reusedInits)
        assertEquals("A full stop must still release the decoder", zaps, stoppedInits)
        assertEquals("The old connection must close before the new one opens", 1, feed.mostOpen.get())
    }

    @Test
    fun aChannelWithAnotherPictureSizeGetsItsOwnDecoder() {
        zapToPicture()
        val fullWidth = onMain { slot.videoWidth }
        var keptActive = false
        val channel = onMain {
            zap(base = "${feed.base}/$SMALL_PATH").also {
                keptActive = slot.zapDecoders.active
            }
        }
        assertTrue("The decoder is kept until the new size is known", keptActive)
        await("a frame of $channel") { slot.firstFrameRendered && slot.renderedChannel.value == channel }
        assertTrue("The clips must differ in size", onMain { slot.videoWidth } in 1 until fullWidth)
        assertEquals(2, videoInits.get())
        onMain { assertNull(slot.player.playerError) }
        zapToPicture()
        assertEquals(3, videoInits.get())
    }

    @Test
    fun stoppingBetweenTwoChannelsReleasesTheKeptDecoder() {
        zapToPicture()
        onMain {
            zap()
            assertTrue("The decoder is kept while the old connection settles", slot.zapDecoders.active)
            pool.stopStream(slot)
            assertFalse(slot.zapDecoders.active)
            assertNull(slot.player.playerError)
        }
        await("the decoder release") { videoReleases.get() == videoInits.get() }
        zapToPicture()
        assertEquals(2, videoInits.get())
    }

    @Test
    fun aNextChannelThatFailsToConnectReleasesTheKeptDecoder() {
        val refusingPort = ServerSocket(0).use { it.localPort }
        zapToPicture()
        onMain {
            zap(base = "http://${feed.host}:$refusingPort")
            assertTrue("The decoder is kept until the connection fails", slot.zapDecoders.active)
        }
        await("the failed zap to let go of the decoder") { !slot.zapDecoders.active }
        await("the decoder release") { videoReleases.get() == videoInits.get() }
        onMain { assertFalse(slot.firstFrameRendered) }
        assertEquals("Nothing was decoded on the failed channel", 1, videoInits.get())
        zapToPicture()
        assertEquals(2, videoInits.get())
    }

    @Test
    fun aNextChannelRefusedForCapacityReleasesTheKeptDecoder() {
        val full = ProviderQuota("zap-decoder-full", 1)
        val recorder = Any()
        assertTrue(StreamCapacity.device.record(recorder, full))
        try {
            zapToPicture()
            val served = feed.served.get()
            val reported = mutableListOf<Pair<PlaybackErrorCode, Boolean>>()
            onMain {
                pool.onStreamUnavailableCode = { _, code, _ -> reported += code to slot.zapDecoders.active }
                zap(quota = full)
                assertEquals(listOf(PlaybackErrorCode.UNAVAILABLE to false), reported)
                assertFalse(slot.zapDecoders.active)
            }
            await("the decoder release") { videoReleases.get() == videoInits.get() }
            assertEquals("A refused channel must not connect", served, feed.served.get())
            onMain { pool.onStreamUnavailableCode = null }
            zapToPicture()
            assertEquals(2, videoInits.get())
        } finally {
            StreamCapacity.device.release(recorder)
        }
    }

    @Test
    fun retuningTheSameChannelStartsWithAFreshDecoder() {
        zapToPicture()
        nextChannel--
        zapToPicture()
        assertEquals(2, videoInits.get())
        assertEquals(1, videoReleases.get())
    }

    private fun median(values: List<Long>) = values.sorted()[values.size / 2]

    private companion object {
        const val SMALL_PATH = "small"
    }
}
