package com.dialbird.app

import androidx.media3.common.PlaybackException
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.SlotLifecycleCoordinator
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.ui.AndroidPlatformUiBridge
import com.dialbird.app.ui.VideoBoundsPx
import com.dialbird.app.ui.shouldBypassSinglePlayerAspectWrapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave2bAndroidRemediationTest {

    @Test
    fun openExternalUrl_validationAllowsOnlyHttpAndHttpsWithNonBlankHost() {
        assertEquals(
            "https://example.com/guide?page=1",
            AndroidPlatformUiBridge.validateExternalHttpUrl("  https://example.com/guide?page=1  "),
        )
        assertEquals(
            "http://example.org/status",
            AndroidPlatformUiBridge.validateExternalHttpUrl("http://example.org/status"),
        )

        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl(""))
        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl("   "))
        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl("http:calc.exe"))
        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl("https:///missing-host"))
        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl("javascript:alert(1)"))
        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl("file:///sdcard/secret.txt"))
        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl("content://com.example/item"))
        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl("intent://scan/#Intent;end"))
        assertNull(AndroidPlatformUiBridge.validateExternalHttpUrl("ftp://example.com/file"))
    }

    @Test
    fun iptvPlayerPool_detectsVendorOmxAndCodec2ExhaustionWithoutHttpFalsePositives() {
        val decoderInitIllegalState = IllegalStateException("c2.qti.avc.decoder init failed")
        assertTrue(
            IptvPlayerPool.isCodecResourceExhausted(
                error = decoderInitIllegalState,
                errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                isAudioError = false,
                isHttpError = false,
            ),
        )

        val omxNoMemory = RuntimeException("OMX_ErrorInsufficientResources: NO_MEMORY")
        assertTrue(
            IptvPlayerPool.isCodecResourceExhausted(
                error = omxNoMemory,
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isAudioError = false,
                isHttpError = false,
            ),
        )

        val mvDiagnostic = RuntimeException("Vendor codec insufficient decoder instances")
        assertTrue(IptvPlayerPool.isCodecResourceExhausted(mvDiagnostic, isMultiView = true))
        assertEquals(
            PlaybackErrorCode.CODEC_EXHAUSTED,
            IptvPlayerPool.classifyErrorCode(mvDiagnostic, isMultiView = true),
        )

        val httpStorageError = RuntimeException("HTTP 507 Insufficient Storage")
        assertFalse(
            IptvPlayerPool.isCodecResourceExhausted(
                error = httpStorageError,
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                isAudioError = false,
                isHttpError = true,
            ),
        )

        val audioDecoderInit = IllegalStateException("AudioTrack / eac3 decoder init error")
        assertFalse(
            IptvPlayerPool.isCodecResourceExhausted(
                error = audioDecoderInit,
                errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                isAudioError = true,
                isHttpError = false,
            ),
        )
    }

    @Test
    fun iptvPlayerPool_softwareCodecFilterCoversAllSwIndicators() {
        assertTrue(IptvPlayerPool.isSoftwareCodec("OMX.vendor.avc", softwareOnlyFlag = true))
        assertTrue(IptvPlayerPool.isSoftwareCodec("OMX.google.h264.decoder", softwareOnlyFlag = false))
        assertTrue(IptvPlayerPool.isSoftwareCodec("c2.android.hevc.decoder", softwareOnlyFlag = false))
        assertTrue(IptvPlayerPool.isSoftwareCodec("OMX.SEC.avc.sw.dec", softwareOnlyFlag = false))
        assertTrue(IptvPlayerPool.isSoftwareCodec("c2.qti.avc.decoder.sw", softwareOnlyFlag = false))
        assertTrue(IptvPlayerPool.isSoftwareCodec("OMX.ffmpeg.h264.decoder", softwareOnlyFlag = false))
        assertTrue(IptvPlayerPool.isSoftwareCodec("c2.ffmpeg.hevc.decoder", softwareOnlyFlag = false))

        assertFalse(IptvPlayerPool.isSoftwareCodec("OMX.qcom.video.decoder.avc", softwareOnlyFlag = false))
        assertFalse(IptvPlayerPool.isSoftwareCodec("c2.mtk.hevc.decoder", softwareOnlyFlag = false))
    }

    @Test
    fun videoSurface_multiViewTile0AlwaysBypassesSinglePlayerAspectWrapper() {
        // Explicit isMultiViewTile flag bypasses wrapper for slotId = 0.
        assertTrue(
            shouldBypassSinglePlayerAspectWrapper(
                isOverlaySurface = false,
                isMultiViewTile = true,
                slotId = 0,
                slotIsMultiView = false,
                activeSectionIsMultiView = false,
                onBoundsChanged = null,
            ),
        )
        // Slot marked multi-view bypasses wrapper for slotId = 0.
        assertTrue(
            shouldBypassSinglePlayerAspectWrapper(
                isOverlaySurface = false,
                isMultiViewTile = false,
                slotId = 0,
                slotIsMultiView = true,
                activeSectionIsMultiView = false,
                onBoundsChanged = null,
            ),
        )
        // Active Multi-View section bypasses wrapper for slotId = 0 even before slot is allocated.
        assertTrue(
            shouldBypassSinglePlayerAspectWrapper(
                isOverlaySurface = false,
                isMultiViewTile = false,
                slotId = 0,
                slotIsMultiView = false,
                activeSectionIsMultiView = true,
                onBoundsChanged = null,
            ),
        )
        // Single-player slot 0 with bounds listener uses single-player aspect wrapper.
        val boundsCb: (VideoBoundsPx?) -> Unit = {}
        assertFalse(
            shouldBypassSinglePlayerAspectWrapper(
                isOverlaySurface = false,
                isMultiViewTile = false,
                slotId = 0,
                slotIsMultiView = false,
                activeSectionIsMultiView = false,
                onBoundsChanged = boundsCb,
            ),
        )
    }

    @Test
    fun slotLifecycleCoordinator_preventsAsyncReleaseFromClobberingNewerOpen() {
        val coord = SlotLifecycleCoordinator()

        // Background releaseSlot(0) followed immediately by Main open(0).
        val staleReleaseToken = coord.beginReleaseSlot(0)
        val openToken = coord.beginOpen(0)
        assertFalse(coord.shouldExecuteReleaseSlot(0, staleReleaseToken))
        assertTrue(coord.isOpenStillCurrent(0, openToken))

        // Queued open(1) superseded by releaseSlot(1) before Main runs.
        val supersededOpenToken = coord.beginOpen(1)
        val currentReleaseToken = coord.beginReleaseSlot(1)
        assertFalse(coord.isOpenStillCurrent(1, supersededOpenToken))
        assertTrue(coord.shouldExecuteReleaseSlot(1, currentReleaseToken))

        // Background releaseAll() followed by Main open(0) only releases stale slot 1.
        val releaseAllToken = coord.beginReleaseAll()
        val reopened0 = coord.beginOpen(0)
        assertTrue(coord.isOpenStillCurrent(0, reopened0))
        assertFalse(coord.shouldExecuteReleaseAll(releaseAllToken))
        assertEquals(listOf(1), coord.staleSlotsAfterReleaseAll(listOf(0, 1), releaseAllToken))
    }

    @Test
    fun recordingService_awaitFinalizationsWithinGraceCompletesOrBoundsTimeout() = runBlocking {
        val done = CompletableDeferred<Unit>().apply { complete(Unit) }
        assertTrue(RecordingService.awaitFinalizationsWithinGrace(listOf(done), graceMs = 200L))

        val hung = CompletableDeferred<Unit>()
        assertFalse(RecordingService.awaitFinalizationsWithinGrace(listOf(hung), graceMs = 25L))
    }

    @Test
    fun recordingScheduler_rearmsEarlyAfterBootFinalizationAndReminderUsesDistinctDataUri() {
        val nowMs = 1_000_000L
        assertEquals(
            RecordingScheduler.RecordingAlarmAction.REARM_FINALIZATION,
            RecordingScheduler.decideRecordingAlarmAction(
                status = Recording.ACTIVE,
                startMs = nowMs - 60_000L,
                endMs = nowMs + 500L,
                isAfterBoot = true,
                nowMs = nowMs,
            ),
        )
        assertEquals(
            RecordingScheduler.RecordingAlarmAction.FINISH_UNAVAILABLE,
            RecordingScheduler.decideRecordingAlarmAction(
                status = Recording.ACTIVE,
                startMs = nowMs - 60_000L,
                endMs = nowMs,
                isAfterBoot = true,
                nowMs = nowMs,
            ),
        )
        assertEquals(
            RecordingScheduler.RecordingAlarmAction.START_DUE,
            RecordingScheduler.decideRecordingAlarmAction(
                status = Recording.SCHEDULED,
                startMs = nowMs,
                endMs = nowMs + 60_000L,
                isAfterBoot = false,
                nowMs = nowMs,
            ),
        )
        assertEquals(
            RecordingScheduler.RecordingAlarmAction.REARM_FUTURE,
            RecordingScheduler.decideRecordingAlarmAction(
                status = Recording.SCHEDULED,
                startMs = nowMs + 10_000L,
                endMs = nowMs + 70_000L,
                isAfterBoot = false,
                nowMs = nowMs,
            ),
        )

        val uri1 = ReminderScheduler.reminderDataUriString("rem:1/a b")
        val uri2 = ReminderScheduler.reminderDataUriString("rem:2/a b")
        assertNotNull(uri1)
        assertTrue(uri1.startsWith("dialbird-reminder:"))
        assertNotEquals(uri1, uri2)
    }

    @Test
    fun mainActivity_refreshesAfrBaselineOnSameDisplayResolutionChange() {
        // Same display, same physical resolution, AFR mode active: keep baseline.
        assertFalse(
            MainActivity.shouldRefreshBaselineDisplayMode(
                baselineDisplayId = 0,
                activeDisplayId = 0,
                baselineDisplayModeId = 1,
                lastAppliedDisplayModeId = 2,
                currentModeId = 2,
                currentWidth = 1920,
                currentHeight = 1080,
                baselineWidth = 1920,
                baselineHeight = 1080,
            ),
        )
        // Same display, resolution changed 1080p -> 4K: must refresh baseline.
        assertTrue(
            MainActivity.shouldRefreshBaselineDisplayMode(
                baselineDisplayId = 0,
                activeDisplayId = 0,
                baselineDisplayModeId = 1,
                lastAppliedDisplayModeId = 2,
                currentModeId = 5,
                currentWidth = 3840,
                currentHeight = 2160,
                baselineWidth = 1920,
                baselineHeight = 1080,
            ),
        )
        // Same display, idle (lastAppliedDisplayModeId == 0) and user changed baseline refresh mode.
        assertTrue(
            MainActivity.shouldRefreshBaselineDisplayMode(
                baselineDisplayId = 0,
                activeDisplayId = 0,
                baselineDisplayModeId = 1,
                lastAppliedDisplayModeId = 0,
                currentModeId = 3,
                currentWidth = 1920,
                currentHeight = 1080,
                baselineWidth = 1920,
                baselineHeight = 1080,
            ),
        )
    }
}
