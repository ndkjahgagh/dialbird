package com.dialbird.app.player

import android.os.PowerManager
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.dialbird.app.R
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.StreamCapacity
import kotlin.math.roundToInt

/**
 * Pool of Media3 [ExoPlayer] slots supporting single-view (live/VOD/DRM/SMB/HDR/ASS) and
 * Multi-View (`2x2`, `1+3`, `1+1`, `PiP`) playback.
 *
 * Modular architecture (`PL-P3-1`):
 * - [DialbirdRenderersFactory]: video/audio/text renderers, Multi-View VDEC QoS & temporal decimation
 * - [DialbirdAudioSinkWrapper]: AudioSink wrapper, LPCM/passthrough routing, stall detection
 * - [DialbirdMediaSourceFactory]: HLS/DASH/TS/MKV/SMB media sources, cookies, ClearKey, ABR
 * - [HdrBitstreamRewriters]: Dolby Vision/HDR10+/SPS parsing & MTK/Amlogic codec reuse rules
 * - [SlotWatchdogController]: black-screen & rendered-output watchdogs + FPS collapse detection
 * - [DialbirdMediaSessionAdapter]: Media3 MediaSession wrapper & callback
 */
import com.dialbird.app.player.IptvPlayerPool.Companion.MULTI_VIEW_STALL_TIMEOUT_MS
import com.dialbird.app.player.IptvPlayerPool.Companion.PLEX_SMB_FALLBACK_URL_HEADER
import com.dialbird.app.player.IptvPlayerPool.Companion.cachedThermalStatus
import com.dialbird.app.player.IptvPlayerPool.Companion.classifyErrorCode
import com.dialbird.app.player.IptvPlayerPool.Companion.detectHdrFormat
import com.dialbird.app.player.IptvPlayerPool.Companion.isAudioDecoderError
import com.dialbird.app.player.IptvPlayerPool.Companion.isCodecResourceExhausted
import com.dialbird.app.player.IptvPlayerPool.Companion.isDecoderFailure
import com.dialbird.app.player.IptvPlayerPool.Companion.isMedia3PinnedForCodecStepDown
import com.dialbird.app.player.IptvPlayerPool.Companion.isSmbIoError
import com.dialbird.app.player.IptvPlayerPool.Companion.isSoftwareCodec
import com.dialbird.app.player.IptvPlayerPool.Companion.nextResolutionStepDownTier
import com.dialbird.app.player.IptvPlayerPool.Companion.queryPrimaryDisplayMaxSizeAndFps
import com.dialbird.app.player.IptvPlayerPool.Companion.resolveCodecStepDownResumePositionMs
import com.dialbird.app.player.IptvPlayerPool.Companion.shouldRouteFormatToLibMpv
import com.dialbird.app.player.IptvPlayerPool.Companion.snapStandardRefreshRate
import com.dialbird.app.player.IptvPlayerPool.ManagedSlot
import com.dialbird.app.player.IptvPlayerPool.MultiViewLayoutSnapshot

/**
 * Phase 2 (`R3`): Slot renegotiation/rebuild, black-screen/frame watchdogs, Multi-View tile
 * video-cap escalation, and player listener attachment extracted from [IptvPlayerPool].
 */

internal fun estimatesVideoBitrate(trackType: Int): Boolean =
    trackType == C.TRACK_TYPE_VIDEO || trackType == C.TRACK_TYPE_DEFAULT || trackType == C.TRACK_TYPE_UNKNOWN

internal fun IptvPlayerPool.ext_renegotiateSlotInPlaceForAudioChange(
    slotIndex: Int,
    updatedConfig: PlayerEngineConfig,
) {
    val managed = slots[slotIndex] ?: return
    rebuildAndReplay(
        slot = managed,
        updatedConfig = updatedConfig,
    )
}

/**
 * Rebuilds [slot] with [updatedConfig] / [preferExtensionAudio] and replays the active stream
 * on the Main thread only if [slot], its `prepGen`, `currentChannelId`, `currentStreamUrl`,
 * and `lastPlaybackRequest` are still active (preventing delayed fallbacks from overwriting a zapped channel).
 */
internal fun IptvPlayerPool.ext_rebuildAndReplay(
    slot: ManagedSlot,
    updatedConfig: PlayerEngineConfig = slot.lastEngineConfig,
    preferExtensionAudio: Boolean = slot.requestedPreferExtensionAudio,
    isMultiView: Boolean = slot.isMultiViewMode,
    resumePositionMs: Long = resolveHotplugOrRebuildResumePositionMs(slot),
    automaticSoftwareRetry: Boolean = slot.automaticSoftwareRetry,
): Boolean {
    val savedReq = slot.lastPlaybackRequest ?: return false
    if (slot.released || poolReleased) return false
    val slotIndex = slot.slotIndex
    val capturedGen = slot.prepGen
    val channelId = slot.currentChannelId
    val streamUrl = slot.currentStreamUrl
    val wasPlayWhenReady = slot.player.playWhenReady
    // M125: Snapshot non-live playback speed across structural rebuilds.
    val savedSpeed = slot.player.playbackParameters.speed
    val enableSession = slot.lastEnableMediaSession
    val isLive = slot.isLiveStream
    val forcedFmt = slot.lastForcedFormat
    val isVodReplay = slot.lastIsVodReplay
    val subs = slot.lastSubtitleConfigurations
    val bypassCache = slot.lastBypassVodDiskCache
    val savedFallbackUrl = slot.fallbackHttpUrl
    val savedAspect = slot.lastAspectMode
    mainHandler.post {
        if (poolReleased || slot.released) return@post
        val currentSlot = slots[slotIndex] ?: return@post
        if (currentSlot !== slot ||
            currentSlot.prepGen != capturedGen ||
            currentSlot.currentChannelId != channelId ||
            currentSlot.currentStreamUrl != streamUrl ||
            currentSlot.lastPlaybackRequest !== savedReq
        ) {
            return@post
        }
        val savedResolutionTier = slot.currentResolutionTier
        val savedHfrDropBursts = slot.hfrDropBurstCount
        val savedHfrRecovery = slot.multiViewHfrRecovery
        val savedDegradedComposition = slot.degradedCompositionDetected
        // M269: Capture active audio/caption overrides and format hints before releasing the old selector.
        val savedTrackSnapshot = captureTrackSelectionSnapshot(slot)
        val rebuilt = getOrCreateSlot(
            slotIndex = slotIndex,
            isMultiView = isMultiView,
            preferExtensionAudio = preferExtensionAudio,
            enableMediaSession = enableSession,
            // A gain slider may have crossed back before this posted rebuild ran.
            config = updatedConfig.copy(audioGainPercent = currentSlot.audioGainPercent),
            isLiveContent = isLive,
            aspectMode = savedAspect,
            channelId = channelId,
        )
        if (isMultiView) rebuilt.gridAudio.requestedVolume = slot.gridAudio.requestedVolume
        rebuilt.automaticSoftwareRetry = automaticSoftwareRetry && updatedConfig.videoDecoderMode == VideoDecoderMode.SOFTWARE
        applyTrackSelectionSnapshot(rebuilt, savedTrackSnapshot)
        playStream(
            slot = rebuilt,
            channelId = channelId,
            request = savedReq,
            isLive = isLive,
            forcedFormat = forcedFmt,
            playWhenReady = wasPlayWhenReady,
            startPositionMs = resumePositionMs,
            isVodReplay = isVodReplay,
            subtitleConfigurations = subs,
            subtitlesDisabled = slot.subtitlesDisabled,
            bypassVodDiskCache = bypassCache,
            preserveTrackOverrides = true,
            fallbackHttpUrl = savedFallbackUrl,
        )
        // playStream starts by stopping the previous item, which clears all drop/thermal flags.
        // Restore only this channel's adaptation, then recompute the current layout and temperature.
        if (isMultiView && slots[slotIndex] === rebuilt && !rebuilt.released && rebuilt.currentChannelId == channelId) {
            rebuilt.currentResolutionTier = savedResolutionTier
            rebuilt.hfrDropBurstCount = savedHfrDropBursts
            rebuilt.multiViewHfrRecovery = savedHfrRecovery
            rebuilt.degradedCompositionDetected = savedDegradedComposition
            lastMultiViewLayoutParams?.let { snap ->
                updateMultiViewTileVideoCaps(
                    layout = snap.layout,
                    focusedSlotIndex = snap.focusedSlotIndex,
                    tileCount = snap.tileCount,
                    smartScalingEnabled = snap.smartScalingEnabled,
                )
            }
        }
        if (!isLive && savedSpeed != 1f) {
            setPlaybackSpeed(slotIndex, savedSpeed)
        }
    }
    return true
}

internal fun IptvPlayerPool.ext_scheduleBlackScreenWatchdog(slot: ManagedSlot) {
    SlotWatchdogController.scheduleBlackScreenWatchdog(
        mainHandler = mainHandler,
        slot = slot,
        isPoolReleased = { poolReleased },
        isSlotCurrent = { idx, s -> slots[idx] === s },
        isBackgroundAudioOnly = { isBackgroundAudioOnly },
        isTunnelingAlreadyFailed = { slotTunnelingFailed[it] == true },
        isHdrFallbackAttempted = { slotHdrFallbackAttempted[it] == true },
        onDisableTunnelingAndRetry = { s ->
            slotTunnelingFailed[s.slotIndex] = true
            renegotiateSlotInPlaceForAudioChange(s.slotIndex, s.lastEngineConfig)
        },
        onHdrFallbackAndRetry = { s ->
            slotHdrFallbackAttempted[s.slotIndex] = true
            slotHdrForceMode[s.slotIndex] = DoviProfile7Mode.FORCE_HDR10
            slotStripHdr10Plus[s.slotIndex] = true
            renegotiateSlotInPlaceForAudioChange(
                s.slotIndex,
                s.lastEngineConfig.copy(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10),
            )
        },
        onDecoderFailureForMpv = { s, ex ->
            s.renderedChannel.value = null
            s.audioConfirmed = false
            s.player.volume = 0f
            s.transport?.retire()
            s.transport = null
            s.activeSmbProxyUrl?.let { proxyUrl ->
                s.activeSmbProxyUrl = null
                revokeSmbLoopbackUrl(proxyUrl)
            }
            StreamCapacity.device.release(s)
            notifySlotError(s.slotIndex, PlaybackErrorCode.UNAVAILABLE, ex.localizedMessage)
            onPlayerError?.invoke(s.slotIndex, ex, false)
        },
    )
}

internal fun IptvPlayerPool.ext_cancelBlackScreenWatchdog(slot: ManagedSlot) {
    SlotWatchdogController.cancelBlackScreenWatchdog(mainHandler, slot)
}

internal fun IptvPlayerPool.ext_cancelFrameWatchdog(slot: ManagedSlot) {
    SlotWatchdogController.cancelFrameWatchdog(mainHandler, slot)
}

internal fun IptvPlayerPool.ext_newVideoOutputGuard(isMultiView: Boolean): VideoOutputGuard =
    VideoOutputGuard(
        stallTimeoutMs = if (isMultiView) MULTI_VIEW_STALL_TIMEOUT_MS else VideoOutputGuard.DEFAULT_STALL_TIMEOUT_MS,
    )

internal fun IptvPlayerPool.ext_watchVideoOutput(slot: ManagedSlot) {
    SlotWatchdogController.watchVideoOutput(
        context = context,
        mainHandler = mainHandler,
        slot = slot,
        isPoolReleased = { poolReleased },
        isSlotCurrent = { idx, s -> slots[idx] === s },
        isBackgroundAudioOnly = { isBackgroundAudioOnly },
        onRestoreFrameRateCap = {
            // Reapply the current layout rather than overriding the adaptive or thermal limit.
            lastMultiViewLayoutParams?.let { snap ->
                updateMultiViewTileVideoCaps(snap.layout, snap.focusedSlotIndex, snap.tileCount, snap.smartScalingEnabled)
            }
        },
        onVideoStall = { idx, channelId ->
            if (slots[idx]?.currentFormat == StreamFormat.HLS) {
                slots[idx]?.hlsDiscontinuityStallSeen = true
            }
            onVideoStall?.invoke(idx, channelId)
        },
        onEscalateTileToSoftwareDecoder = { wedgedSlot ->
            escalateMultiViewTileToSoftwareDecoder(wedgedSlot)
        },
        onStopStreamPreserveItems = { s -> stopStream(s, clearItems = false) },
        onStreamUnavailable = { idx, code, msg ->
            notifySlotError(idx, code, msg)
            onStreamUnavailableCode?.invoke(idx, code, msg)
        },
    )
}

internal fun IptvPlayerPool.ext_scheduleTileNoFirstFrameWatchdog(slot: ManagedSlot) {
    SlotWatchdogController.scheduleTileNoFirstFrameWatchdog(
        context = context,
        mainHandler = mainHandler,
        slot = slot,
        isPoolReleased = { poolReleased },
        isSlotCurrent = { idx, s -> slots[idx] === s },
        onEscalateTileToSoftwareDecoder = { wedgedSlot ->
            escalateMultiViewTileToSoftwareDecoder(wedgedSlot)
        },
        onStopStreamPreserveItems = { s -> stopStream(s, clearItems = false) },
        onStreamUnavailable = { idx, code, msg ->
            notifySlotError(idx, code, msg)
            onStreamUnavailableCode?.invoke(idx, code, msg)
        },
    )
}

internal fun IptvPlayerPool.ext_escalateMultiViewTileToSoftwareDecoder(slot: ManagedSlot): Boolean {
    if (!slot.isMultiViewMode || slot.requestedVideoDecoderMode == VideoDecoderMode.SOFTWARE) return false
    if (slots[slot.slotIndex] !== slot || slot.released || poolReleased) return false
    return ext_rebuildAndReplay(
        slot = slot,
        updatedConfig = slot.lastEngineConfig.copy(videoDecoderMode = VideoDecoderMode.SOFTWARE),
        automaticSoftwareRetry = true,
    )
}


internal fun IptvPlayerPool.ext_attachSlotListeners(
    slotIndex: Int,
    managed: ManagedSlot,
    player: ExoPlayer,
) {
    fun matchesGeneration(event: AnalyticsListener.EventTime): Boolean {
        if (slots[slotIndex] !== managed || event.windowIndex !in 0 until event.timeline.windowCount) return false
        val item = event.timeline.getWindow(event.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem
        return item.mediaId == managed.currentChannelId && item.localConfiguration?.tag == managed.prepGen &&
            player.currentMediaItem?.localConfiguration?.tag == managed.prepGen && player.playerError == null
    }

    fun allowAudio() {
        managed.audioConfirmed = true
        player.volume = managed.gridAudio.volume(audible = focusedAudioSlot == slotIndex, confirmed = true)
        applyLoudnessEnhancerForSlot(managed, player.audioSessionId)
    }

    fun maybeRouteIncompatibleFormatToMpv(tracks: Tracks): Boolean {
        if (slotIndex != 0 || managed.isMultiViewMode || managed.mpvRouteNotificationSent) return false
        val req = managed.lastPlaybackRequest ?: return false
        val drm = req.drmConfig
        if (drm != null && drm.scheme != DrmScheme.NONE) return false
        val pref = if (req.preferredEngine != PlaybackEnginePreference.AUTO) {
            req.preferredEngine
        } else {
            managed.lastEngineConfig.playbackEnginePreference
        }
        if (pref != PlaybackEnginePreference.AUTO ||
            !DualEngineRoutingPolicy.canAutoRoute(req, managed.isLiveStream) || onPlayerError == null
        ) return false
        val caps = DeviceMediaCapabilities.get(context)
        val supportsHi10p = DeviceMediaCapabilities.supportsH264Hi10pHardware(context)
        val hasMtkVc1Quirk = DeviceMediaCapabilities.hasMediaTekVc1Quirk(context)
        val hasSelectedVideo = tracks.groups.any { g ->
            g.type == C.TRACK_TYPE_VIDEO && (0 until g.length).any { idx -> g.isTrackSelected(idx) }
        }
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                if (hasSelectedVideo && !group.isTrackSelected(i)) continue
                val fmt = group.getTrackFormat(i)
                val reason = shouldRouteFormatToLibMpv(
                    format = fmt,
                    streamUrl = managed.currentStreamUrl,
                    isLive = managed.isLiveStream,
                    capabilities = caps,
                    supportsH264Hi10pHardware = supportsHi10p,
                    hasMediaTekVc1Quirk = hasMtkVc1Quirk,
                )
                val unsupported = !hasSelectedVideo && !isBackgroundAudioOnly &&
                    !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO)
                if (reason != null || unsupported) {
                    managed.mpvRouteNotificationSent = true
                    val ex = ExoPlaybackException.createForRenderer(
                        IllegalStateException("Routing stream to libmpv: " + (reason ?: "unsupported video")),
                        "MediaCodecVideoRenderer",
                        0,
                        fmt,
                        C.FORMAT_UNSUPPORTED_SUBTYPE,
                        false,
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    )
                    stopStream(managed)
                    notifySlotError(slotIndex, PlaybackErrorCode.UNAVAILABLE, ex.localizedMessage)
                    onPlayerError?.invoke(slotIndex, ex, false)
                    return true
                }
            }
        }
        return false
    }

    player.addAnalyticsListener(object : AnalyticsListener {
        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) {
            if (!matchesGeneration(eventTime)) return
            if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA && loadEventInfo.bytesLoaded > 0L &&
                estimatesVideoBitrate(mediaLoadData.trackType)
            ) {
                val durMs = mediaLoadData.mediaEndTimeMs - mediaLoadData.mediaStartTimeMs
                if (durMs in 100L..120_000L) {
                    managed.bitrateEstimator.onMediaSegmentLoaded(loadEventInfo.bytesLoaded, durMs)
                }
            }
        }

        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime,
            bufferSize: Int,
            bufferSizeMs: Long,
            elapsedSinceLastFeedMs: Long,
        ) {
            if (!matchesGeneration(eventTime)) return
            managed.audioUnderrunCount++
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long,
        ) {
            if (!matchesGeneration(eventTime)) return
            val fps = managed.videoFpsFloat.takeIf { it > 0f } ?: (player.videoFormat?.frameRate ?: 0f)
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (managed.hfrDropBurstDetector.recordDrops(nowMs, droppedFrames, fps)) {
                managed.hfrDropBurstCount++
                if (managed.isMultiViewMode) {
                    managed.fpsCollapseDetector.onDropBurst()
                    // P0-09: Guard TrackSelector mutation idempotently (`maxVideoFrameRate > 30`)
                    // and NEVER invoke notifySlotUpdated() on drop bursts (avoiding 6s thermal IPC + Compose storm).
                    val curParams = managed.trackSelector.parameters
                    if (curParams.maxVideoFrameRate > 30) {
                        managed.trackSelector.parameters = curParams.buildUpon()
                            .setMaxVideoFrameRate(30)
                            .setExceedVideoConstraintsIfNecessary(true)
                            .build()
                    }
                    if (!managed.isPrimaryOrFocusedMultiViewTile) {
                        managed.dropBurstForceDecimation = true
                    }
                } else if (managed.tunnelingActive && slotTunnelingFailed[slotIndex] != true) {
                    slotTunnelingFailed[slotIndex] = true
                    renegotiateSlotInPlaceForAudioChange(slotIndex, managed.lastEngineConfig)
                } else {
                    val curParams = managed.trackSelector.parameters
                    // A selector limit cannot reduce a fixed TS decoder's input rate. Only
                    // switch when the selected group actually offers a supported alternative.
                    val lowerRate = curParams.overrides.keys.none { it.type == C.TRACK_TYPE_VIDEO } &&
                        player.currentTracks.groups.any { group ->
                            group.type == C.TRACK_TYPE_VIDEO && group.isSelected &&
                                (0 until group.length).any { i ->
                                    group.isTrackSupported(i) && group.getTrackFormat(i).frameRate.let { it > 0f && it <= 30f }
                                }
                        }
                    if (!managed.uhdFrameRateRecovery.shouldLimit(nowMs, curParams.maxVideoFrameRate, lowerRate)) return
                    managed.fpsCollapseDetector.reset()
                    if (curParams.maxVideoFrameRate > 30) {
                        managed.trackSelector.parameters = curParams.buildUpon()
                            .setMaxVideoFrameRate(30)
                            .setExceedVideoConstraintsIfNecessary(true)
                            .build()
                    }
                }
            }
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            if (slots[slotIndex] !== managed) return
            managed.activeVideoDecoderName = decoderName
            // PL-P1-00b: Surface explicit diagnostic warning when SOFTWARE mode falls back to HW.
            if (managed.requestedVideoDecoderMode == VideoDecoderMode.SOFTWARE &&
                !isSoftwareCodec(decoderName, false)
            ) {
                runCatching {
                    android.util.Log.w(
                        "IptvPlayerPool",
                        "VideoDecoderMode.SOFTWARE requested on slot=$slotIndex but Media3 fell back to hardware decoder '$decoderName'",
                    )
                }
            }
            notifySlotUpdated(slotIndex)
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            // A decoder kept from the previous channel is never initialized again, so its name comes from here.
            val reused = decoderReuseEvaluation?.takeIf { it.result != DecoderReuseEvaluation.REUSE_RESULT_NO } ?: return
            if (managed.activeVideoDecoderName.isNotEmpty() || !matchesGeneration(eventTime)) return
            managed.activeVideoDecoderName = reused.decoderName
            notifySlotUpdated(slotIndex)
        }

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            if (!matchesGeneration(eventTime)) return
            cancelBlackScreenWatchdog(managed)
            cancelTileNoFirstFrameWatchdog(managed)
            managed.firstFrameRendered = true
            managed.renderedSurface = output as? android.view.Surface
            managed.tileOutput.onFrame()
            managed.videoOutputGuard.suspendObservation()
            watchVideoOutput(managed)
            managed.renderedChannel.value = managed.currentChannelId
            allowAudio()
            player.setSeekParameters(if (managed.isLiveStream) SeekParameters.DEFAULT else SeekParameters.CLOSEST_SYNC)
            // Publish the direct-pool slot once before first-frame listeners inspect it.
            val generation = managed.prepGen
            notifySlotUpdated(slotIndex)
            if (slots[slotIndex] === managed && managed.prepGen == generation && managed.currentStreamUrl.isNotBlank()) {
                onFirstVideoFrame?.invoke(slotIndex, managed.currentStreamUrl)
            }
            // The new channel owns its decoders now. Posted because it briefly waits for the playback thread.
            if (managed.zapDecoders.active) {
                mainHandler.post {
                    if (slots[slotIndex] === managed && managed.prepGen == generation) managed.zapDecoders.end()
                }
            }
        }

        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            if (!matchesGeneration(eventTime)) return
            if (state == Player.STATE_READY) {
                managed.hasReachedReady = true
                val tracks = player.currentTracks
                if (maybeRouteIncompatibleFormatToMpv(tracks)) {
                    return
                }
                val hasVideo = tracks.containsType(C.TRACK_TYPE_VIDEO)
                val videoSelected = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                if (tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) && (!hasVideo || (slotIndex == 0 && isBackgroundAudioOnly))) {
                    managed.zapDecoders.end()
                    allowAudio()
                } else if (hasVideo && !videoSelected && !managed.firstFrameRendered) {
                    val guardedGrid = managed.isMultiViewMode && tracks.groups.any { group ->
                        group.type == C.TRACK_TYPE_VIDEO && (0 until group.length).any { index ->
                            DialbirdRenderersFactory.isUnsafeGridFormat(true, group.getTrackFormat(index))
                        }
                    }
                    val msg = AppLocaleContext.wrap(context).getString(
                        if (guardedGrid) R.string.err_uhd_grid_tcl else R.string.err_unsupported_video_track,
                    )
                    stopStream(managed)
                    notifySlotError(slotIndex, PlaybackErrorCode.UNSUPPORTED, msg)
                    onStreamUnavailableCode?.invoke(slotIndex, PlaybackErrorCode.UNSUPPORTED, msg)
                } else if (hasVideo && videoSelected && !managed.firstFrameRendered && player.playWhenReady) {
                    scheduleBlackScreenWatchdog(managed)
                }
            } else if (state == Player.STATE_BUFFERING && managed.hasReachedReady && player.playWhenReady) {
                managed.rebufferCount++
            }
        }
    })

    player.addListener(object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (slots[slotIndex] !== managed) return
            if (isPlaying) watchVideoOutput(managed) else cancelFrameWatchdog(managed)
            checkStation(managed)
        }

        override fun onSurfaceSizeChanged(width: Int, height: Int) {
            if (slots[slotIndex] !== managed) return
            val rearm = managed.isMultiViewMode && managed.tileOutput.onSizeChanged(
                width, height, managed.firstFrameRendered, managed.videoOutputGuard,
            )
            if (width == 0 || height == 0) {
                cancelFrameWatchdog(managed)
                if (managed.isMultiViewMode) managed.renderedSurface = null
            } else if (rearm || managed.firstFrameRendered) {
                watchVideoOutput(managed)
            }
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
                )
            ) {
                onPlaybackActivityChanged?.invoke()
            }
            if (slots[slotIndex] === managed && events.containsAny(
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                )
            ) {
                onSeekableChanged?.invoke(slotIndex, player.isCurrentMediaItemSeekable)
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (slots[slotIndex] !== managed) return
            if (!managed.isLiveStream && oldPosition.positionMs > 0L) {
                managed.lastPositionMs = oldPosition.positionMs
            }
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                managed.audioTrackStallDetector.reset()
                managed.fpsCollapseDetector.reset()
                managed.videoOutputGuard.suspendObservation()
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (slots[slotIndex] !== managed) return
            if (videoSize.width > 0 && videoSize.height > 0) {
                managed.videoWidth = videoSize.width
                managed.videoHeight = videoSize.height
                val par = videoSize.pixelWidthHeightRatio.takeIf { it > 0.1f } ?: 1f
                val dar = ((videoSize.width * par) / videoSize.height.toFloat()).coerceIn(0.4f, 3.2f)
                managed.displayAspectRatio = dar
                managed.displayAspectRatioState.floatValue = dar
                val fmtFpsExact = snapStandardRefreshRate(player.videoFormat?.frameRate ?: 0f)
                if (fmtFpsExact > 0f) {
                    managed.videoFpsFloat = fmtFpsExact
                    managed.videoFps = fmtFpsExact.roundToInt()
                }
                onVideoFormatChanged?.invoke(
                    slotIndex,
                    managed.videoWidth,
                    managed.videoHeight,
                    managed.videoFps,
                    managed.videoFpsFloat,
                    managed.displayAspectRatio,
                )
                if (slotIndex == 0) {
                    NativeSubtitleCueBridge.updateSlot0HdrState(
                        pool = this@ext_attachSlotListeners,
                        hdrFormat = detectHdrFormat(player.videoFormat),
                        brightnessPercent = managed.pgsHdrBrightnessPercent,
                    )
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (slots[slotIndex] !== managed) return
            managed.bitrateEstimator.setPaused(!playWhenReady)
            managed.pausedSinceElapsedMs = if (playWhenReady) 0L else android.os.SystemClock.elapsedRealtime()
            if (!playWhenReady) {
                cancelBlackScreenWatchdog(managed)
            } else if (player.playbackState == Player.STATE_READY && !managed.firstFrameRendered) {
                scheduleBlackScreenWatchdog(managed)
            }
            onPlayWhenReadyChanged?.invoke(slotIndex, playWhenReady)
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (slots[slotIndex] !== managed) return
            if (maybeRouteIncompatibleFormatToMpv(tracks) || slots[slotIndex] !== managed || managed.released) return
            // M269: Re-select saved live/VOD caption & audio tracks after structural rebuild.
            maybeRestorePendingTrackHints(managed, tracks)
            if (managed.isMultiViewMode) refreshGridAudio(managed, tracks)
            checkStation(managed)
            onTracksChanged?.invoke(slotIndex)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (slots[slotIndex] !== managed) return
            if (!managed.isLiveStream) {
                val pos = player.currentPosition
                if (pos > 0L) {
                    managed.lastPositionMs = pos
                }
            }
            onPlaybackStateChanged?.invoke(slotIndex, playbackState)
            if (playbackState == Player.STATE_ENDED) {
                managed.zapDecoders.end()
                cancelBlackScreenWatchdog(managed)
                managed.transport?.retire()
                managed.transport = null
                managed.activeSmbProxyUrl?.let { proxyUrl ->
                    managed.activeSmbProxyUrl = null
                    revokeSmbLoopbackUrl(proxyUrl)
                }
                StreamCapacity.device.release(managed)
                // RC-05: If non-live VOD ends at position ~0 without rendering a single frame
                // (e.g. end-indexed MP4 on a server ignoring Range requests), surface an actionable error.
                if (!managed.isLiveStream &&
                    !managed.firstFrameRendered &&
                    !managed.isMultiViewMode &&
                    managed.currentChannelId.isNotBlank() &&
                    player.currentPosition <= 1_000L
                ) {
                    val msg = AppLocaleContext.wrap(context).getString(R.string.err_channel_could_not_play)
                    notifySlotError(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    onStreamUnavailableCode?.invoke(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                } else {
                    onStreamEnded?.invoke(slotIndex)
                }
            }
        }

        override fun onCues(cueGroup: CueGroup) {
            if (slots[slotIndex] !== managed) return
            val nativeCues = cueGroup.cues
            if (slotIndex == 0) {
                NativeSubtitleCueBridge.updateSlot0HdrState(
                    pool = this@ext_attachSlotListeners,
                    hdrFormat = detectHdrFormat(player.videoFormat),
                    brightnessPercent = managed.pgsHdrBrightnessPercent,
                )
            }
            onCuesChanged?.invoke(slotIndex, nativeCues)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (slots[slotIndex] !== managed) return
            val currentTag = player.currentMediaItem?.localConfiguration?.tag
            if (currentTag != null && currentTag != managed.prepGen) return
            // No item is loaded: a stop between two channels timed out while releasing a slow decoder.
            if (currentTag == null && managed.zapDecoders.releasing) return
            // A source error alone would leave kept decoders allocated.
            managed.zapDecoders.end()
            cancelBlackScreenWatchdog(managed)
            if (managed.currentFormat == StreamFormat.HLS) {
                managed.hlsDiscontinuityStallSeen = true
            }
            val fallbackUrl = managed.fallbackHttpUrl
            if (PlexSmbUri.isAnySmbUri(managed.currentStreamUrl) &&
                !managed.smbFallbackAttempted &&
                !fallbackUrl.isNullOrBlank() &&
                isSmbIoError(error)
            ) {
                val savedReq = managed.lastPlaybackRequest
                if (savedReq != null) {
                    managed.smbFallbackAttempted = true
                    val resumePosMs = if (!managed.isLiveStream) {
                        val curPos = player.currentPosition.coerceAtLeast(0L)
                        if (curPos > 0L) curPos else managed.lastStartPositionMs
                    } else {
                        C.TIME_UNSET
                    }
                    val wasPlayWhenReady = player.playWhenReady
                    val channelId = managed.currentChannelId
                    val forcedFmt = managed.lastForcedFormat
                    val isLive = managed.isLiveStream
                    val isVodReplay = managed.lastIsVodReplay
                    val subs = managed.lastSubtitleConfigurations
                    val bypassCache = managed.lastBypassVodDiskCache
                    val capturedGen = managed.prepGen
                    val fallbackReq = savedReq.copy(
                        url = fallbackUrl,
                        headers = savedReq.headers - PLEX_SMB_FALLBACK_URL_HEADER,
                        resolvePortalLink = null,
                        resolvePortalLinkSuspend = null,
                    )
                    mainHandler.post {
                        if (poolReleased || managed.released) return@post
                        val currentSlot = slots[slotIndex] ?: return@post
                        if (currentSlot !== managed ||
                            currentSlot.prepGen != capturedGen ||
                            currentSlot.currentChannelId != channelId ||
                            currentSlot.lastPlaybackRequest !== savedReq
                        ) {
                            return@post
                        }
                        playStream(
                            slot = currentSlot,
                            channelId = channelId,
                            request = fallbackReq,
                            isLive = isLive,
                            forcedFormat = forcedFmt,
                            playWhenReady = wasPlayWhenReady,
                            startPositionMs = resumePosMs,
                            isVodReplay = isVodReplay,
                            subtitleConfigurations = subs,
                            subtitlesDisabled = managed.subtitlesDisabled,
                            bypassVodDiskCache = bypassCache,
                            preserveTrackOverrides = true,
                            fallbackHttpUrl = null,
                        )
                    }
                    return
                }
            }

            if (managed.tunnelingActive &&
                slotTunnelingFailed[slotIndex] != true &&
                (DialbirdAudioCapabilities.isAudioSinkFailure(error) ||
                    (isDecoderFailure(error) && !isAudioDecoderError(error)))
            ) {
                if (managed.lastPlaybackRequest != null) {
                    slotTunnelingFailed[slotIndex] = true
                    if (rebuildAndReplay(slot = managed)) return
                }
            }

            // P0-07 / M143: Trigger LPCM fallback only when the AudioSink failure occurred on an
            // actual encoded/compressed bitstream output — never on a benign PCM AudioTrack error.
            val trackedAudioEncoding = runCatching { managed.trackedAudio.get()?.audioFormat }.getOrNull()
            if (DialbirdAudioCapabilities.isEncodedAudioSinkFailure(error, trackedAudioEncoding) &&
                !managed.bitstreamForceFailed
            ) {
                if (managed.lastPlaybackRequest != null) {
                    slotBitstreamForceFailed[slotIndex] = true
                    managed.bitstreamForceFailed = true
                    if (rebuildAndReplay(slot = managed, preferExtensionAudio = true)) return
                }
            }

            val exoVideoRendererFormat = (error as? ExoPlaybackException)
                ?.takeIf { MimeTypes.getTrackType(it.rendererFormat?.sampleMimeType) == C.TRACK_TYPE_VIDEO }
                ?.rendererFormat
            val codecExhausted = isCodecResourceExhausted(error, isMultiView = managed.isMultiViewMode)
            if (codecExhausted &&
                isMedia3PinnedForCodecStepDown(
                    slotIndex = slotIndex,
                    isMultiView = managed.isMultiViewMode,
                    request = managed.lastPlaybackRequest,
                    engineConfig = managed.lastEngineConfig,
                    isLive = managed.isLiveStream,
                )
            ) {
                val observedHeight = maxOf(managed.videoHeight, player.videoFormat?.height ?: 0, exoVideoRendererFormat?.height ?: 0)
                val displayMaxHeight = if (managed.isMultiViewMode) {
                    1080
                } else {
                    queryPrimaryDisplayMaxSizeAndFps(context).second
                }
                val nextTier = nextResolutionStepDownTier(
                    currentTier = managed.currentResolutionTier,
                    observedHeight = observedHeight,
                    isMultiView = managed.isMultiViewMode,
                    displayMaxHeight = displayMaxHeight,
                )
                if (nextTier != null) {
                    managed.currentResolutionTier = nextTier
                    managed.tileOutput.reset(managed.videoOutputGuard)
                    managed.renderedSurface = null
                    managed.firstFrameRendered = false
                    managed.hasReachedReady = false
                    val resumePosMs = resolveCodecStepDownResumePositionMs(
                        isLive = managed.isLiveStream,
                        currentPositionMs = player.currentPosition,
                        lastPositionMs = managed.lastPositionMs,
                        lastStartPositionMs = managed.lastStartPositionMs,
                    )
                    if (!managed.isLiveStream && resumePosMs != C.TIME_UNSET) {
                        managed.lastPositionMs = resumePosMs
                        managed.lastStartPositionMs = resumePosMs
                    }
                    val capturedPrepGen = managed.prepGen
                    val wasPlayWhenReady = player.playWhenReady
                    mainHandler.post {
                        val currentSlot = slots[slotIndex] ?: return@post
                        if (poolReleased ||
                            currentSlot.released ||
                            currentSlot !== managed ||
                            currentSlot.prepGen != capturedPrepGen
                        ) return@post
                        currentSlot.trackSelector.parameters = currentSlot.trackSelector.buildUponParameters()
                            .setMaxVideoSize(nextTier.maxWidth, nextTier.maxHeight)
                            .setMaxVideoFrameRate(nextTier.maxFps)
                            .setExceedVideoConstraintsIfNecessary(true)
                            .setForceHighestSupportedBitrate(false)
                            .build()
                        if (!currentSlot.isLiveStream && resumePosMs > 0L) {
                            currentSlot.player.seekTo(resumePosMs)
                        }
                        currentSlot.player.prepare()
                        currentSlot.player.playWhenReady = wasPlayWhenReady
                        notifySlotUpdated(slotIndex)
                    }
                    return
                }
            }

            if (isDecoderFailure(error) &&
                !isAudioDecoderError(error) &&
                !managed.isMultiViewMode &&
                slotHdrFallbackAttempted[slotIndex] != true &&
                (player.videoFormat ?: exoVideoRendererFormat).let { format ->
                    HdrBitstreamRewriters.hdr10RetryCanChange(format, managed.hasFrameHdr10Plus(format))
                }
            ) {
                if (managed.lastPlaybackRequest != null) {
                    slotHdrFallbackAttempted[slotIndex] = true
                    slotHdrForceMode[slotIndex] = DoviProfile7Mode.FORCE_HDR10
                    slotStripHdr10Plus[slotIndex] = true
                    val savedConfig = managed.lastEngineConfig.copy(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10)
                    if (rebuildAndReplay(slot = managed, updatedConfig = savedConfig, isMultiView = false)) return
                }
            }

            managed.renderedChannel.value = null
            managed.audioConfirmed = false
            player.volume = 0f
            managed.transport?.retire()
            managed.transport = null
            managed.activeSmbProxyUrl?.let { proxyUrl ->
                managed.activeSmbProxyUrl = null
                revokeSmbLoopbackUrl(proxyUrl)
            }
            StreamCapacity.device.release(managed)
            notifySlotError(slotIndex, classifyErrorCode(error, isMultiView = managed.isMultiViewMode), error.localizedMessage)
            onPlayerError?.invoke(slotIndex, error, isCodecResourceExhausted(error, isMultiView = managed.isMultiViewMode))
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            if (slots[slotIndex] !== managed) return
            applyLoudnessEnhancerForSlot(managed, audioSessionId)
        }
    })
}


// Extra tiles on a two-decoder TV can exhaust video throughput even with adequate RAM.
// Ask adaptive feeds for a smaller secondary rendition. Fixed feeds retain the fallback below.
internal fun tileScalingTier(
    tier: DeviceMemoryTier, constrained: Boolean, tileCount: Int, focused: Boolean,
): DeviceMemoryTier = if (constrained && tileCount >= 3 && !focused) DeviceMemoryTier.LOW else tier

// Four simultaneous 480p feeds sustained playback on the G17. Prefer that rendition when
// available. Fixed feeds can still exceed these limits via setExceedVideoConstraintsIfNecessary.
internal fun adaptiveGridCap(
    base: MultiViewTileVideoCap,
    smartScaling: Boolean,
    tileCount: Int,
    focused: Boolean,
    tclG17: Boolean,
): MultiViewTileVideoCap {
    if (!smartScaling || !tclG17 || tileCount != 4 || focused) return base
    return base.copy(
        maxWidth = minOf(base.maxWidth, 854),
        maxHeight = minOf(base.maxHeight, 480),
        maxFrameRate = minOf(base.maxFrameRate, 30),
    )
}

internal fun IptvPlayerPool.ext_updateMultiViewTileVideoCaps(
    layout: String,
    focusedSlotIndex: Int,
    tileCount: Int,
    smartScalingEnabled: Boolean,
) {
    lastMultiViewLayoutParams = MultiViewLayoutSnapshot(layout, focusedSlotIndex, tileCount, smartScalingEnabled)
    val tier = DeviceProfile.tier(context)
    val constrained = smartScalingEnabled && tileCount >= 3 && isConstrainedMultiViewSoc(context)
    val thermal = cachedThermalStatus(context)
    val forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(context)
    val backCapBytes = DeviceProfile.media3BackBufferCapBytes(context)
    val totalMemBytes = DynamicAdaptiveLoadControl.queryDeviceTotalMemBytes(context)
    for ((idx, slot) in slots) {
        if (!slot.isMultiViewMode || slot.released) continue
        val isPrimaryOrFocused = idx == focusedSlotIndex
        slot.isPrimaryOrFocusedMultiViewTile = isPrimaryOrFocused
        slot.thermalForceDecimation = thermal >= PowerManager.THERMAL_STATUS_SEVERE && !isPrimaryOrFocused
        slot.dropBurstForceDecimation = multiViewDropDecimation(
            isPrimary = isPrimaryOrFocused,
            tileCount = tileCount,
            dropBursts = slot.hfrDropBurstCount,
            degradedComposition = slot.degradedCompositionDetected,
        )
        // V-NEW-3: Update surviving Multi-View tiles' LoadControl buffer policy in place when
        // transitioning tile counts (e.g., 1+3 -> PiP expands 6 MiB -> 10 MiB forward budget).
        val updatedPolicy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = true,
            multiViewTileCount = tileCount,
            isLiveContent = slot.isLiveStream,
            liveBufferProfile = slot.lastEngineConfig.liveBufferProfile,
            effectiveLiveBackBufferMs = 0,
            forwardCapBytes = forwardCapBytes,
            backCapBytes = backCapBytes,
            totalMemBytes = totalMemBytes,
        )
        slot.loadControl.updatePolicy(updatedPolicy)
        slot.lastEngineConfig = slot.lastEngineConfig.copy(multiViewTileCount = tileCount.coerceIn(2, 4))

        val layoutCap = MultiViewBudgetPolicy.computeTileVideoCap(
            layout = layout,
            tileIndex = idx,
            focusedTileIndex = focusedSlotIndex,
            tileCount = tileCount,
            memoryTier = tileScalingTier(tier, constrained, tileCount, isPrimaryOrFocused),
            smartScalingEnabled = smartScalingEnabled,
        )
        val baseCap = adaptiveGridCap(
            layoutCap, smartScalingEnabled, tileCount, isPrimaryOrFocused, MultiViewAvcBudget.isTclG17(),
        )
        val cap = if (slot.thermalForceDecimation) {
            val maxW = if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL) 640 else 854
            val maxH = if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL) 360 else 480
            val maxBps = if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL) 800_000 else 1_500_000
            MultiViewTileVideoCap(
                maxWidth = minOf(baseCap.maxWidth, maxW),
                maxHeight = minOf(baseCap.maxHeight, maxH),
                maxFrameRate = minOf(baseCap.maxFrameRate, 30),
                maxBitrateBps = minOf(baseCap.maxBitrateBps, maxBps),
            )
        } else {
            baseCap
        }
        val stepDownTier = slot.currentResolutionTier
        val effectiveMaxW = if (stepDownTier != null) minOf(cap.maxWidth, stepDownTier.maxWidth) else cap.maxWidth
        val effectiveMaxH = if (stepDownTier != null) minOf(cap.maxHeight, stepDownTier.maxHeight) else cap.maxHeight
        val effectiveMaxFps = multiViewFrameRateCap(
            requestedFps = if (stepDownTier != null) minOf(cap.maxFrameRate, stepDownTier.maxFps) else cap.maxFrameRate,
            tileCount = tileCount,
            dropBursts = slot.hfrDropBurstCount,
        )
        val curParams = slot.trackSelector.parameters
        val audioDisabled = gridAudioSelectorChange(slot, slot.player.currentTracks)
        val videoChanged = curParams.maxVideoWidth != effectiveMaxW ||
            curParams.maxVideoHeight != effectiveMaxH ||
            curParams.maxVideoFrameRate != effectiveMaxFps ||
            curParams.maxVideoBitrate != cap.maxBitrateBps
        if (audioDisabled != null || videoChanged) {
            val builder = curParams.buildUpon()
            if (videoChanged) {
                builder.setMaxVideoSize(effectiveMaxW, effectiveMaxH)
                    .setMaxVideoFrameRate(effectiveMaxFps)
                    .setMaxVideoBitrate(cap.maxBitrateBps)
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setForceHighestSupportedBitrate(false)
            }
            if (audioDisabled != null) builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, audioDisabled)
            slot.trackSelector.parameters = builder.build()
        }
    }
}
