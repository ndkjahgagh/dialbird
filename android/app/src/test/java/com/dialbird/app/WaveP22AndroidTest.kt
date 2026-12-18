package com.dialbird.app

import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.player.AndroidMpvPlaybackEngine
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.SmbReadAheadBuffer
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class WaveP22AndroidTest {

    @Test
    fun periodicSyncDeferralHonorsPlaybackRecordingAndCap() {
        val t0 = 1_000_000L
        assertFalse(PeriodicSyncWorker.shouldDeferBackgroundSync(false, false, 0, 0L, t0))
        assertTrue(PeriodicSyncWorker.shouldDeferBackgroundSync(true, false, 0, 0L, t0))
        assertTrue(PeriodicSyncWorker.shouldDeferBackgroundSync(false, true, 0, 0L, t0))
        // Stops deferring once max deferrals or 2h window reached
        assertFalse(
            PeriodicSyncWorker.shouldDeferBackgroundSync(
                true,
                true,
                PeriodicSyncWorker.MAX_BG_SYNC_DEFERRALS,
                t0,
                t0 + 60_000L,
            ),
        )
        assertFalse(
            PeriodicSyncWorker.shouldDeferBackgroundSync(
                true,
                false,
                2,
                t0,
                t0 + PeriodicSyncWorker.MAX_BG_SYNC_DEFER_WINDOW_MS,
            ),
        )
    }

    @Test
    fun smbReadAheadBufferBatchesSequentialReadsAndShortFillsGrowingFiles() {
        val totalSize = 256 * 1024
        val payload = ByteArray(totalSize) { (it % 251).toByte() }
        var readCalls = 0
        val buf = SmbReadAheadBuffer(capacityBytes = 64 * 1024)
        val out = ByteArray(9_400)
        var offset = 0L
        val targetBytes = 20L * 9_400L
        while (offset < targetBytes) {
            val reqLen = minOf(9_400L, targetBytes - offset).toInt()
            val n = buf.read(
                fileOffset = offset,
                dst = out,
                dstOffset = 0,
                length = reqLen,
                refillToCapacity = true,
                maxFetchBytes = buf.capacityBytes,
                allowShortFill = false,
            ) { srcOffset, target, targetOffset, maxLen ->
                readCalls++
                val avail = (totalSize - srcOffset.toInt()).coerceAtLeast(0)
                if (avail == 0) return@read -1
                val copy = minOf(maxLen, avail)
                System.arraycopy(payload, srcOffset.toInt(), target, targetOffset, copy)
                copy
            }
            assertTrue("Expected positive read, got $n", n > 0)
            assertEquals(payload[offset.toInt()], out[0])
            offset += n.toLong()
        }
        assertEquals(targetBytes, offset)
        // 20 * 9,400 = 188,000 bytes -> ceil(188,000 / 65,536) = 3 SMB reads instead of 20.
        assertTrue("Expected <= 3 SMB reads with 64 KiB read-ahead, got $readCalls", readCalls <= 3)

        // Growing file short fill returns immediately in 1 underlying read without a second EOF probe.
        val growingBuf = SmbReadAheadBuffer(capacityBytes = 64 * 1024)
        var growingCalls = 0
        val n = growingBuf.read(
            fileOffset = 0L,
            dst = out,
            dstOffset = 0,
            length = 4_096,
            refillToCapacity = true,
            maxFetchBytes = growingBuf.capacityBytes,
            allowShortFill = true,
        ) { _, target, targetOffset, maxLen ->
            growingCalls++
            val copy = minOf(maxLen, 4_096)
            System.arraycopy(payload, 0, target, targetOffset, copy)
            copy
        }
        assertEquals(4_096, n)
        assertEquals(1, growingCalls)
    }

    @Test
    fun androidMpvComputeLiveConfigDeltaDetectsAllRelevantChanges() {
        val base = PlayerEngineConfig()
        val noChange = AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(base, base)
        assertFalse(noChange.videoDecoderChanged)
        assertFalse(noChange.doviModeChanged)
        assertFalse(noChange.audioRoutingChanged)
        assertTrue(
            AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(
                base,
                base.copy(videoDecoderMode = VideoDecoderMode.SOFTWARE),
            ).videoDecoderChanged,
        )
        assertTrue(
            AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(
                base,
                base.copy(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10),
            ).doviModeChanged,
        )
        assertTrue(
            AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(
                base,
                base.copy(audioOutputMode = AudioOutputMode.SOFTWARE_PCM),
            ).audioRoutingChanged,
        )
        assertTrue(
            AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(
                base,
                base.copy(stereoDownmix = true),
            ).audioRoutingChanged,
        )
        assertTrue(
            AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(
                base,
                base.copy(forceTrueHdPassthrough = true),
            ).audioRoutingChanged,
        )
        assertTrue(
            AndroidMpvPlaybackEngine.computeLiveMpvConfigDelta(
                base,
                base.copy(plexAudioPassthroughCodecs = setOf(PlexAudioPassthroughCodec.AC3)),
            ).audioRoutingChanged,
        )
    }

    @Test
    fun mpvStreamSecurityDistinguishesDnsNetworkFailureFromPolicyBlock() {
        val failingDnsClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    throw UnknownHostException("temporary dns timeout")
                }
            })
            .build()
        val netRes = MpvStreamSecurity.resolveAuthenticatedRedirects(
            request = ResolvedPlaybackRequest(url = "https://stream.example.com/live.ts", userAgent = "DialbirdTest"),
            isLive = true,
            httpClient = failingDnsClient,
        )
        assertTrue("DNS failure must be retryable NetworkFailure, got $netRes", netRes is MpvStreamSecurity.RedirectResolutionResult.NetworkFailure)
        assertTrue((netRes as MpvStreamSecurity.RedirectResolutionResult.NetworkFailure).isDnsFailure)

        val blockedRes = MpvStreamSecurity.resolveAuthenticatedRedirects(
            request = ResolvedPlaybackRequest(url = "http://192.168.1.50/live.ts", userAgent = "DialbirdTest", allowPrivateLan = false),
            isLive = true,
            httpClient = failingDnsClient,
        )
        assertTrue("Private LAN SSRF must remain Blocked", blockedRes is MpvStreamSecurity.RedirectResolutionResult.Blocked)
    }

    @Test
    fun recordingSchedulerOutcomeNotificationFilter() {
        assertTrue(RecordingScheduler.shouldNotifyRecordingOutcome(Recording.FAILED, RecordingDetailCodes.MISSED_WINDOW))
        assertTrue(RecordingScheduler.shouldNotifyRecordingOutcome(Recording.FAILED, RecordingDetailCodes.ANDROID_LIMIT))
        assertTrue(RecordingScheduler.shouldNotifyRecordingOutcome(Recording.PARTIAL, RecordingDetailCodes.INTERRUPTED))
        assertFalse(RecordingScheduler.shouldNotifyRecordingOutcome(Recording.COMPLETE, RecordingDetailCodes.COMPLETED))
        assertFalse(RecordingScheduler.shouldNotifyRecordingOutcome(Recording.SCHEDULED, RecordingDetailCodes.SCHEDULED))
        assertFalse(RecordingScheduler.shouldNotifyRecordingOutcome(Recording.PARTIAL, RecordingDetailCodes.STOPPED_BY_USER))
        assertFalse(RecordingScheduler.shouldNotifyRecordingOutcome(Recording.FAILED, RecordingDetailCodes.STOPPED_BY_USER))
    }
}
