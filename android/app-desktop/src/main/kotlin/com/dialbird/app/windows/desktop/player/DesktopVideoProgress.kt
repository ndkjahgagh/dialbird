package com.dialbird.app.windows.desktop.player

import com.dialbird.app.player.VideoFrameStallDetector
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus

/** A single slot. All samples run on its mpv event thread, including after a surface restart. */
internal class DesktopVideoProgress {
    private val detector = VideoFrameStallDetector(requireProgressBeforeArming = true, rearmAfterMs = 60_000L)
    private var channel: String? = null
    private var tileGeneration: Long? = null
    private var epoch = -1L
    private var previousSampleMs = 0L

    fun sample(nowMs: Long, channelId: String, observationEpoch: Long, frame: Long?, tileGen: Long? = null): Boolean {
        if (channelId != channel || tileGen != tileGeneration) {
            tileGeneration = tileGen
            detector.reset()
            channel = channelId
        } else if (observationEpoch != epoch || nowMs - previousSampleMs > 3_000L) {
            // A seek, surface transition, or suspended machine isn't a frozen picture.
            detector.suspendObservation()
        }
        epoch = observationEpoch
        previousSampleMs = nowMs
        return detector.sample(nowMs, frame, eligible = frame != null)
    }
}

internal fun PlayerSlotState.canObserveVideo(
    visible: Boolean,
    activeVideo: Boolean,
    interrupted: Boolean,
): Boolean =
    visible && activeVideo && !interrupted && channelId.isNotBlank() && hasMediaItem &&
        status == SlotPlaybackStatus.READY && isPlaying && playWhenReady && !isConnecting && !isBuffering &&
        firstFrameRendered && videoWidth > 0 && videoHeight > 0 && (videoFpsFloat == 0f || videoFpsFloat >= 1f)
