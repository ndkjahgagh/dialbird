package com.dialbird.app

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.player.DialbirdStereoDownmixAudioProcessor
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.player.PresentationFrameRateEstimator
import com.dialbird.app.player.ViewerTransport
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PlaybackRecoveryRegressionTest {
    @After
    fun tearDown() {
        ViewerTransport.resetForTests()
    }
    @Test fun rateLimitHonorsServerDelayAndStopsAtAttemptBudget() {
        val breaker = FailoverCircuitBreaker(maxConsecutiveFailuresPerUrl = 3)
        fun throttled() = breaker.classifyPlaybackEndingOrError(
            streamUrl = "https://example.invalid/channel", httpStatusCode = 429,
            retryAfterMs = 60_000, nowMs = 0,
        )
        repeat(2) {
            assertEquals(PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT to 60_000L, throttled())
        }
        assertEquals(PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, throttled().first)
        breaker.resetChannelFailures()
        assertEquals(PlaybackEventDisposition.CIRCUIT_OPEN_HOLD_CURRENT, throttled().first)
        assertEquals(60_000L, FailoverCircuitBreaker.parseRetryAfterMs("60", 0))
        assertEquals(60_000L, FailoverCircuitBreaker.parseRetryAfterMs("Thu, 1 Jan 1970 00:01:00 GMT", 0))
        assertNull(FailoverCircuitBreaker.parseRetryAfterMs("invalid", 0))
    }

    @Test fun mediaRequestUsesHeadersOnlyForExactOrigin() {
        val origin = "https://video.example.invalid/live".toHttpUrl()
        val headers = mapOf("Authorization" to "test-only", "Referer" to "private-referrer")
        val req = Request.Builder().url("https://video.example.invalid/track").header("Range", "bytes=0-").build()
        val local = IptvPlayerPool.withOriginHeaders(req, origin, headers)
        assertEquals("test-only", local.header("Authorization"))
        assertEquals("bytes=0-", local.header("Range"))
        for (url in listOf("https://cdn.example.invalid/file", "https://video.example.invalid:444/file",
                "http://video.example.invalid/file")) {
            val child = IptvPlayerPool.withOriginHeaders(req.newBuilder().url(url).build(), origin, headers)
            assertNull(child.header("Authorization"))
            assertNull(child.header("Referer"))
        }
    }

    @Test fun retiredPlayerCancelsItsCallsAndFencesTheNextDeviceAdmission() = runBlocking {
        val transport = ViewerTransport("first")
        val client = OkHttpClient()
        val request = Request.Builder().url("https://example.invalid/stream.ts").build()
        val streaming = client.newCall(request)
        transport.callStart(streaming)
        transport.retire()
        assertTrue(streaming.isCanceled())
        val next = async(start = CoroutineStart.UNDISPATCHED) { ViewerTransport.awaitHandoff("first") }
        assertFalse(next.isCompleted)
        val other = async(start = CoroutineStart.UNDISPATCHED) { ViewerTransport.awaitHandoff("other") }
        assertFalse(other.isCompleted)
        val stale = client.newCall(request)
        transport.callStart(stale)
        assertTrue(stale.isCanceled())
        transport.callFailed(streaming, java.io.IOException("cancelled"))
        assertTrue(withTimeout(2500) { next.await() && other.await() })
    }

    @Test fun recordingConfirmationReflectsSharedViewerCapacity() {
        val capacity = StreamCapacity()
        val limit = ProviderQuota("account", 1)
        assertFalse(capacity.willInterruptViewing(limit))
        assertTrue(capacity.watch("screen", limit) {})
        assertTrue(capacity.willInterruptViewing(limit))
        assertTrue(capacity.record("recorder", limit))
        assertFalse(capacity.owns("screen"))
        assertFalse(capacity.willInterruptViewing(limit))
        assertFalse(capacity.watch("screen", limit) {})
        capacity.release("recorder")
        assertTrue(capacity.watch("screen", limit) {})
    }

    @Test fun unavailableSourcesDoNotExposeMultiViewOrRelaxSharedAccountQuotas() {
        val ready = PlaylistSourceEntity("one", "Live", "M3U", "RAW", maxConnections = 1)
        val unavailable = ready.copy(id = "two")
        val channels = (1..3).map { ChannelEntity("ch$it", "one", "url", title = "ESPN $it") }
        val budget = MultiViewBudgetPolicy.computeBudget(listOf(ready, unavailable), 4, emptyMap(), channels)
        assertFalse(budget.isMultiViewSupported)
        val shared = MultiViewBudgetPolicy.computeBudget(listOf(ready.copy(maxConnections = 4), unavailable),
            4, mapOf("one" to "shared", "two" to "shared"), channels)
        assertEquals(1, shared.maxConcurrentTiles)
        val second = channels + ChannelEntity("other", "two", "url", title = "Tennis")
        assertEquals(2, MultiViewBudgetPolicy.computeBudget(listOf(ready, unavailable), 4, emptyMap(), second).maxConcurrentTiles)
    }

    @Test fun fiveConnectionDeviceCapIncludesAllAccountsAndRecorders() {
        val capacity = StreamCapacity()
        val first = ProviderQuota("one", 8)
        val second = ProviderQuota("two", 8)
        repeat(4) { assertTrue(capacity.record("rec$it", first)) }
        var evicted = false
        assertTrue(capacity.watch("screen", second) { evicted = true })
        assertFalse(capacity.watch("extra", second) {})
        assertTrue(capacity.willInterruptViewing(first))
        assertTrue(capacity.record("fifth", first))
        assertTrue(evicted)
        assertFalse(capacity.record("sixth", second))
        assertFalse(capacity.owns("screen"))
    }

    @Test fun fiveConnectionAccountAllowsFourTilesPlusOneRecorderInBothOrders() {
        val quota = ProviderQuota("p1", 5)
        // Order A: recorder first, then 4 live Multi-View tiles
        val capA = StreamCapacity()
        assertTrue(capA.record("dvrE", quota))
        repeat(4) { i -> assertTrue(capA.watch("tile$i", quota, isAudible = { i == 0 }) {}) }
        assertFalse(capA.watch("tile5", quota) {})
        // Order B: 4 live Multi-View tiles first, then scheduled recorder E
        val capB = StreamCapacity()
        var displaced = false
        repeat(4) { i -> assertTrue(capB.watch("tile$i", quota, isAudible = { i == 0 }) { displaced = true }) }
        assertFalse(capB.willInterruptViewing(quota))
        assertTrue(capB.record("dvrE", quota))
        assertFalse(displaced)
        assertFalse(capB.watch("tile5", quota) {})
    }

    @Test fun autoFillSkipsMatureAndUnrelatedChannelsEvenInASportsBucket() {
        val source = PlaylistSourceEntity("s", "Provider", "M3U", "RAW", maxConnections = 4)
        val safe = ChannelEntity("sports", "s", "media", title = "ESPN")
        val candidates = listOf(safe.copy(channelId = "unsafe", bucket = "Sports", rawGroup = "１８＋"),
            safe.copy(channelId = "news", title = "News 24"), safe.copy(channelId = "mature", title = "Sports After Dark"), safe)
        val picked = MultiViewBudgetPolicy.pickAutoFillSportsChannels(candidates, mapOf("s" to source), 4)
        assertEquals(listOf("sports"), picked.map { it.channelId })
    }

    @Test fun accountAliasesShareTheSmallestLimitAcrossPickerAndAutofill() {
        val a = PlaylistSourceEntity("a", "Main", "XTREAM", "RAW", maxConnections = 1)
        val b = a.copy(id = "b", name = "Mirror", maxConnections = 4)
        val c = a.copy(id = "c", name = "Other", maxConnections = 2)
        val secrets = SourceSecrets(xtreamBaseUrl = "https://provider.example.invalid", xtreamUsername = "one",
            xtreamBackupBaseUrl = "https://mirror.example.invalid")
        val stored = mapOf("a" to secrets, "b" to secrets.copy(xtreamBaseUrl = secrets.xtreamBackupBaseUrl),
            "c" to secrets.copy(xtreamUsername = "another"))
        val sources = listOf(a, b, c)
        val groups = MultiViewBudgetPolicy.groupAccounts(sources, stored::getValue)
        val budget = MultiViewBudgetPolicy.computeBudget(sources, 4, groups)
        assertEquals(3, budget.maxConcurrentTiles)
        assertEquals(2, budget.maxTilesForLayout("2-split"))
        val channels = sources.map { ChannelEntity(it.id, it.id, "media", title = "ESPN ${it.name}") }
        val allocation = MultiViewBudgetPolicy.assignChannelsRespectingSourceLimits(channels, channels,
            sources.associateBy { it.id }, 4, groups)
        assertEquals(listOf("a", "c"), allocation.map { it.sourceId })
        val automatic = MultiViewBudgetPolicy.pickAutoFillSportsChannels(channels, sources.associateBy { it.id },
            maxTiles = 4, accountBySource = groups)
        assertEquals(2, automatic.size)
    }

    @Test fun explicitPoolLinksAccountsAcrossHostsAndPreservesIndependentLogins() {
        val sources = (1..3).map { PlaylistSourceEntity("source-$it", "Source $it", "XTREAM", "RAW", maxConnections = 2) }
        val shared = SourceSecrets(xtreamBaseUrl = "https://first.example.invalid", xtreamUsername = "one",
            sharedConnectionAccount = "Family")
        val secrets = listOf(shared, shared.copy(xtreamBaseUrl = "https://other.example.invalid", xtreamUsername = "two",
            sharedConnectionAccount = " family "), shared.copy(xtreamUsername = "three", sharedConnectionAccount = ""))
        val stored = sources.mapIndexed { index, source -> source.id to secrets[index] }.toMap()
        val groups = MultiViewBudgetPolicy.groupAccounts(sources, stored::getValue)
        assertEquals(groups["source-1"], groups["source-2"])
        assertNotEquals(groups["source-1"], groups["source-3"])
        assertEquals(4, MultiViewBudgetPolicy.computeBudget(sources, 4, groups).maxConcurrentTiles)
    }

    @Test fun layoutReductionKeepsAudibleChannelAndFirstChosenTile() {
        val tiles = (1..4).map { ChannelEntity("ch-$it", "source", "media-$it", title = "Tile $it") }
        assertEquals(listOf(tiles[0], tiles[3]), MultiViewBudgetPolicy.fitSelectionToLayout(tiles, 3, 2))
        assertEquals(tiles.take(2), MultiViewBudgetPolicy.fitSelectionToLayout(tiles, 1, 2))
    }

    @Test fun frameRateUsesMediaTimeAndStartsFreshAfterPauseOrSeekDiscontinuities() {
        val estimator = PresentationFrameRateEstimator()
        val beforePause = (0..24).map { estimator.sample(it * 41_667L) }
        assertTrue(beforePause.all { it == 0f })
        // A pause adds no media timestamps. The next presented frame continues the same 24 fps sequence.
        val resumed = (25..48).map { estimator.sample(it * 41_667L) }
        assertEquals(24f, resumed.last(), 0.01f)

        // A forward discontinuity drops the partially accumulated window.
        repeat(12) { estimator.sample((49 + it) * 41_667L) }
        assertEquals(0f, estimator.sample(20_000_000L), 0f)
        assertTrue((1..47).all { estimator.sample(20_000_000L + it * 41_667L) == 0f })
        // A subsequent backward seek starts at 60 fps, with no contribution from the old frames.
        assertEquals(0f, estimator.sample(0L), 0f)
        val afterSeek = (1..48).map { estimator.sample(it * 16_667L) }
        assertTrue(afterSeek.dropLast(1).all { it == 0f })
        assertEquals(60f, afterSeek.last(), 0.01f)
    }

    @Test fun stereoDownmixRoutesEverySpeakerToItsExpectedOutputs() {
        // Each label describes the outputs that must receive an isolated input channel.
        val outputs = mapOf(
            3 to listOf("L", "R", "LR"),
            4 to listOf("L", "R", "L", "R"),
            5 to listOf("L", "R", "LR", "L", "R"),
            6 to listOf("L", "R", "LR", "LR", "L", "R"),
            7 to listOf("L", "R", "LR", "LR", "LR", "L", "R"),
            8 to listOf("L", "R", "LR", "LR", "L", "R", "L", "R"),
        )
        for ((channels, expected) in outputs) {
            val mixer = DialbirdStereoDownmixAudioProcessor()
            mixer.configure(AudioProcessor.AudioFormat(48_000, channels, C.ENCODING_PCM_16BIT))
            mixer.flush()
            for (input in expected.indices) {
                val samples = ByteBuffer.allocate(channels * 2).order(ByteOrder.LITTLE_ENDIAN)
                repeat(channels) { samples.putShort(if (it == input) 30_000 else 0) }
                samples.flip()
                mixer.queueInput(samples)
                val output = mixer.output.order(ByteOrder.LITTLE_ENDIAN)
                assertEquals("Left, $channels channels, input $input", 'L' in expected[input], output.short > 0)
                assertEquals("Right, $channels channels, input $input", 'R' in expected[input], output.short > 0)
            }
            mixer.reset()
        }
    }

    @Test fun stereoDownmixHasHeadroomForEverySupportedLayout() {
        for (channels in 3..8) {
            val mixer = DialbirdStereoDownmixAudioProcessor()
            mixer.configure(AudioProcessor.AudioFormat(48_000, channels, C.ENCODING_PCM_16BIT))
            mixer.flush()
            val samples = ByteBuffer.allocate(channels * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(channels) { samples.putShort(30_000) }
            samples.flip()
            mixer.queueInput(samples)
            val output = mixer.output.order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("Left, $channels channels", 30_000, output.short.toInt())
            assertEquals("Right, $channels channels", 30_000, output.short.toInt())
            mixer.reset()
        }
    }
}
