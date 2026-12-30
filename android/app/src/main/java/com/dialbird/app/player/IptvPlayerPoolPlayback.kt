package com.dialbird.app.player

import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.IptvPlayerPool.Companion.LiveEdgeJumpAction
import com.dialbird.app.player.IptvPlayerPool.Companion.MAX_LIVE_BACK_BUFFER_MS
import com.dialbird.app.player.IptvPlayerPool.Companion.MAX_PLAYBACK_SPEED
import com.dialbird.app.player.IptvPlayerPool.Companion.MIN_PLAYBACK_SPEED
import com.dialbird.app.player.IptvPlayerPool.Companion.PLEX_SMB_FALLBACK_URL_HEADER
import com.dialbird.app.player.IptvPlayerPool.Companion.PrePlaybackSmbFallbackPlan
import com.dialbird.app.player.IptvPlayerPool.Companion.cachedThermalStatus
import com.dialbird.app.player.IptvPlayerPool.Companion.computeLiveBehindOffsetMs
import com.dialbird.app.player.IptvPlayerPool.Companion.detectHdrFormat
import com.dialbird.app.player.IptvPlayerPool.Companion.extractAudioObjectFormat
import com.dialbird.app.player.IptvPlayerPool.Companion.extractDolbyVisionProfile
import com.dialbird.app.player.IptvPlayerPool.Companion.formatDecoderModeLabel
import com.dialbird.app.player.IptvPlayerPool.Companion.hasHdr10PlusMetadata
import com.dialbird.app.player.IptvPlayerPool.Companion.inferFormatFromUrl
import com.dialbird.app.player.IptvPlayerPool.Companion.materializePortalRequest
import com.dialbird.app.player.IptvPlayerPool.Companion.planJumpToLiveEdge
import com.dialbird.app.player.IptvPlayerPool.Companion.queryPrimaryDisplayMaxSizeAndFps
import com.dialbird.app.player.IptvPlayerPool.Companion.resolvePrePlaybackSmbFallback
import com.dialbird.app.player.IptvPlayerPool.Companion.snapStandardRefreshRate
import com.dialbird.app.player.IptvPlayerPool.ManagedSlot
import com.dialbird.app.player.SeekableRangeMs
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.SmbSessionPool
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Playback execution, media source preparation, seeking, live-edge jump, frame-rate & station
 * probes, diagnostics snapshots, and SMB loopback/session pool helpers extracted from [IptvPlayerPool].
 */

internal fun IptvPlayerPool.ext_getOrCreateSmbLoopbackProxy(): SmbLoopbackHttpProxy {
    smbLoopbackProxyInstance?.let { return it }
    return synchronized(smbLoopbackProxyLock) {
        smbLoopbackProxyInstance ?: SmbLoopbackHttpProxy().also { smbLoopbackProxyInstance = it }
    }
}

internal fun IptvPlayerPool.ext_getOrCreateSmbMedia3SessionPool(): SmbSessionPool {
    smbMedia3PoolInstance?.let { return it }
    return synchronized(smbMedia3PoolLock) {
        smbMedia3PoolInstance ?: SmbSessionPool(
            idleTtlMs = 20_000L,
            maxIdlePerRoute = 2,
            maxTotalIdle = 4,
            closeExecutor = com.dialbird.app.recording.smbCloseExecutor,
        ).also { smbMedia3PoolInstance = it }
    }
}

internal fun IptvPlayerPool.ext_resolvePlexConfigOffMain(): PlexConfig? {
    plexSmbConfigProvider?.let { return runCatching { it.invoke() }.getOrNull() }
    return runCatching { CredentialStore.getInstance(context).getPlexConfig() }.getOrNull()
}

internal fun IptvPlayerPool.ext_resolveFallbackSmbDvrConfigOffMain(): SmbDvrConfig? {
    fallbackSmbDvrConfigProvider?.let { return runCatching { it.invoke() }.getOrNull() }
    return runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
}

internal suspend fun IptvPlayerPool.ext_probeSmbTargetOffMain(
    uriString: String,
    timeoutMs: Long,
): PlexSmbProbeResult {
    smbPrePlaybackProber?.let { custom ->
        return withContext(Dispatchers.IO) { custom(uriString) }
    }
    return PlexSmbProber.probeOffMain(
        uriString = uriString,
        plexConfigProvider = this::resolvePlexConfigOffMain,
        fallbackSmbDvrConfigProvider = this::resolveFallbackSmbDvrConfigOffMain,
        timeoutMs = timeoutMs,
    )
}

internal suspend fun IptvPlayerPool.ext_resolveSmbLoopbackUrlOffMain(
    smbUri: String,
    timeoutMs: Long,
): String? {
    val probe = probeSmbTargetOffMain(smbUri, timeoutMs = timeoutMs)
    if (probe !is PlexSmbProbeResult.Reachable) return null
    val parsed = PlexSmbUri.parseAnySmbUri(smbUri) ?: return null
    val cfg = withContext(Dispatchers.IO) {
        if (parsed.isDvrAuthority) {
            resolveFallbackSmbDvrConfigOffMain()?.takeIf { it.isConfigured }
        } else {
            PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
                shareName = parsed.shareName,
                plexConfig = resolvePlexConfigOffMain(),
                fallbackSmbDvrConfig = resolveFallbackSmbDvrConfigOffMain(),
                uriHostOverride = parsed.hostOverride,
            )
        }
    } ?: return null
    return ext_getOrCreateSmbLoopbackProxy().registerTarget(cfg, parsed.relativePath)
}

internal fun IptvPlayerPool.ext_revokeSmbLoopbackUrl(proxyUrl: String?) {
    smbLoopbackProxyInstance?.revokeUrl(proxyUrl)
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_seekCoalesced(slotIndex: Int, positionMs: Long) {
    val slot = slots[slotIndex] ?: return
    if (slot.released) return
    if (!IptvPlayerPool.isSeekAllowedForMedia3State(slot.player.playbackState, slot.player.mediaItemCount)) {
        return
    }
    val safePos = positionMs.coerceAtLeast(0L)
    val nowMs = SystemClock.elapsedRealtime()
    val seekGen = slot.prepGen
    if (slot.pendingSeekPositionMs == null || slot.pendingSeekGen != seekGen) {
        slot.confirmedPositionMs = slot.player.currentPosition.coerceAtLeast(0L)
        slot.confirmedPositionGen = seekGen
    }
    val seekSeq = ++slot.nextSeekSeq
    slot.pendingSeekGen = seekGen
    slot.pendingSeekSeq = seekSeq
    slot.pendingSeekPositionMs = safePos
    slot.pendingSeekRequestedAtMs = nowMs
    if (slot.isLiveStream) {
        slot.dispatchedSeekSeq = seekSeq
        slot.player.seekTo(safePos)
        return
    }
    when (val plan = slot.seekCoalescer.enqueueSeek(safePos, nowMs)) {
        is SeekCoalescer.Plan.Immediate -> {
            slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
            slot.pendingSeekRunnable = null
            slot.dispatchedSeekSeq = seekSeq
            slot.player.seekTo(plan.positionMs)
        }
        is SeekCoalescer.Plan.Deferred -> {
            runCatching { slot.player.setScrubbingModeEnabled(true) }
            slot.scrubbingOffRunnable?.let { mainHandler.removeCallbacks(it) }
            slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
            val runSeek = Runnable {
                slot.pendingSeekRunnable = null
                if (slots[slotIndex] !== slot || slot.released || slot.prepGen != seekGen) return@Runnable
                val finalPos = slot.seekCoalescer.consumePending(SystemClock.elapsedRealtime())
                if (finalPos != null) {
                    if (!IptvPlayerPool.isSeekAllowedForMedia3State(slot.player.playbackState, slot.player.mediaItemCount)) {
                        slot.pendingSeekPositionMs = null
                        return@Runnable
                    }
                    slot.pendingSeekPositionMs = finalPos
                    slot.dispatchedSeekSeq = slot.pendingSeekSeq
                    slot.player.seekTo(finalPos)
                }
                val disableScrub = Runnable {
                    slot.scrubbingOffRunnable = null
                    if (slots[slotIndex] === slot && !slot.released) {
                        runCatching { slot.player.setScrubbingModeEnabled(false) }
                    }
                }
                slot.scrubbingOffRunnable = disableScrub
                mainHandler.postDelayed(disableScrub, 300L)
            }
            slot.pendingSeekRunnable = runSeek
            mainHandler.postDelayed(runSeek, plan.delayMs)
        }
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_trackFrameRate(slot: ManagedSlot) {
    val generation = slot.prepGen
    val channelId = slot.currentChannelId
    val appLooper = slot.player.applicationLooper
    val handler = if (appLooper == Looper.getMainLooper()) mainHandler else Handler(appLooper)
    val estimator = PresentationFrameRateEstimator()
    var lastPostedFps = 0f
    var lastFormatFps = Float.NaN
    var lastSnappedFormatFps = 0f
    slot.hdr10PlusFrameFormat = null
    var reportedHdr10Plus: Format? = null
    val listener = VideoFrameMetadataListener { presentationUs, _, format, mediaFormat ->
        // A decoder can supply dynamic HDR10+ data only with an output frame. Post once
        // per rendition and discard stale callbacks from the previous tune.
        if (reportedHdr10Plus !== format && HdrBitstreamRewriters.hasFrameHdr10Plus(mediaFormat)) {
            reportedHdr10Plus = format
            handler.post {
                if (slots[slot.slotIndex] === slot && slot.prepGen == generation && slot.currentChannelId == channelId) {
                    slot.hdr10PlusFrameFormat = format
                }
            }
        }
        val rawFmtFps = format.frameRate
        if (rawFmtFps != lastFormatFps) {
            lastFormatFps = rawFmtFps
            lastSnappedFormatFps = snapStandardRefreshRate(rawFmtFps)
        }
        val fps = if (lastSnappedFormatFps > 0f) lastSnappedFormatFps else snapStandardRefreshRate(estimator.sample(presentationUs))
        if (fps > 0f && abs(fps - lastPostedFps) > 0.01f) {
            lastPostedFps = fps
            handler.post {
                if (slots[slot.slotIndex] !== slot || slot.prepGen != generation || slot.currentChannelId != channelId) return@post
                slot.videoFpsFloat = fps
                slot.videoFps = fps.roundToInt()
                onVideoFormatChanged?.invoke(
                    slot.slotIndex,
                    slot.videoWidth,
                    slot.videoHeight,
                    slot.videoFps,
                    fps,
                    slot.displayAspectRatio,
                )
            }
        }
    }
    slot.frameListener = listener
    slot.player.setVideoFrameMetadataListener(listener)
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_canKeepDecoders(
    slot: ManagedSlot,
    channelId: String,
    request: ResolvedPlaybackRequest,
    isLive: Boolean,
): Boolean {
    fun ResolvedPlaybackRequest.isProtected() = drmConfig != null && drmConfig?.scheme != DrmScheme.NONE
    val state = slot.player.playbackState
    return slot.zapDecoders.canRetain(
        ZapDecoderConditions(
            isNewChannel = channelId != slot.currentChannelId,
            wasLive = slot.isLiveStream,
            isLive = isLive,
            isMultiView = slot.isMultiViewMode,
            tunneling = slot.tunnelingActive,
            backgroundAudioOnly = isBackgroundAudioOnly,
            hdr = detectHdrFormat(slot.player.videoFormat) != "SDR",
            drm = request.isProtected() || slot.lastPlaybackRequest?.isProtected() == true,
            playbackFailed = slot.player.playerError != null,
            decoderTrouble = slot.videoOutputGuard.attemptedRestart || slot.codecRetryAttempted ||
                slot.currentResolutionTier != null,
            memoryPressure = underMemoryPressure,
            playing = state == Player.STATE_BUFFERING || state == Player.STATE_READY,
            renderedFrame = slot.firstFrameRendered,
        ),
    )
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_playStream(
    slot: ManagedSlot,
    channelId: String,
    request: ResolvedPlaybackRequest,
    isLive: Boolean,
    forcedFormat: StreamFormat,
    playWhenReady: Boolean,
    startPositionMs: Long,
    isVodReplay: Boolean,
    subtitleConfigurations: List<MediaItem.SubtitleConfiguration>,
    bypassVodDiskCache: Boolean,
    preserveTrackOverrides: Boolean,
    fallbackHttpUrl: String?,
    subtitlesDisabled: Boolean,
) {
    ext_stopStream(slot, clearItems = true, keepDecoders = ext_canKeepDecoders(slot, channelId, request, isLive))
    if (!preserveTrackOverrides && !slot.isMultiViewMode) {
        resetTrackOverrides(slot.slotIndex)
    }
    slot.subtitlesDisabled = subtitlesDisabled
    if (subtitlesDisabled) {
        slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }
    val effectiveFallbackHttpUrl = fallbackHttpUrl?.trim()?.takeIf { it.isNotEmpty() }
        ?: request.headers[PLEX_SMB_FALLBACK_URL_HEADER]?.trim()?.takeIf { it.isNotEmpty() }
    val isNewChannel = channelId != slot.currentChannelId
    // A tune clears the old stream's drop history, but the device may still be hot.
    slot.thermalForceDecimation = slot.isMultiViewMode && !slot.isPrimaryOrFocusedMultiViewTile &&
        cachedThermalStatus(context) >= PowerManager.THERMAL_STATUS_SEVERE
    if (!isNewChannel && slot.isMultiViewMode) {
        slot.videoOutputGuard = newVideoOutputGuard(isMultiView = true)
        slot.audioStallRecovery = AudioStallRecovery()
    }
    if (isNewChannel) {
        slot.loadControl.shedBuffersForMemoryPressure(memoryTrimLevel)
        slot.videoOutputGuard = newVideoOutputGuard(slot.isMultiViewMode)
        slot.audioStallRecovery = AudioStallRecovery()
        slot.tileLivenessTracker.reset()
        slot.fpsCollapseDetector.reset()
        slot.hlsDiscontinuityStallSeen = false
        slotHdrFallbackAttempted.remove(slot.slotIndex)
        slotHdrForceMode.remove(slot.slotIndex)
        slotStripHdr10Plus.remove(slot.slotIndex)
        slot.doviProfile7Mode = slot.lastEngineConfig.doviProfile7Mode
        slot.stripHdr10PlusSei = false
        slot.codecRetryAttempted = false
        slot.formatFlipAttempted = false
        slot.audioExtensionRetryAttempted = false
        slot.backupDnsAttempted = false
        slot.jellyfinTranscodeFallbackAttempted = false
        slot.smbFallbackAttempted = false
        slot.pendingRestoredAudioHint = null
        slot.pendingRestoredTextHint = null
    } else if (PlexSmbUri.isAnySmbUri(request.url) && request.url != slot.currentStreamUrl) {
        slot.smbFallbackAttempted = false
    }
    if (isNewChannel || request.url != slot.currentStreamUrl) {
        slot.videoWidth = 0
        slot.videoHeight = 0
        slot.displayAspectRatio = 16f / 9f
        slot.displayAspectRatioState.floatValue = 16f / 9f
        slot.videoFps = 0
        slot.videoFpsFloat = 0f
        slot.measuredPresentedFpsFloat = 0f
        if (!preserveTrackOverrides) {
            slot.currentResolutionTier = null
            if (!slot.isMultiViewMode) {
                val displayMax = queryPrimaryDisplayMaxSizeAndFps(context)
                slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                    .setMaxVideoSize(displayMax.first, displayMax.second)
                    .setMaxVideoFrameRate(displayMax.third)
                    .setExceedVideoConstraintsIfNecessary(true)
                    .setForceHighestSupportedBitrate(slot.lastEngineConfig.abrPolicy == AbrPolicy.FORCE_MAX)
                    .build()
            }
        }
    }
    TvHomeChannelPublisher.unDismissItemOnPlayback(context, channelId)
    slot.currentChannelId = channelId
    slot.currentStreamUrl = request.url
    slot.isLiveStream = isLive
    slot.fallbackHttpUrl = effectiveFallbackHttpUrl
    slot.lastStartPositionMs = startPositionMs
    slot.lastPositionMs = startPositionMs
    slot.confirmedPositionMs = 0L
    slot.confirmedPositionGen = slot.prepGen
    slot.pendingSeekPositionMs = null
    slot.pendingSeekGen = -1L
    slot.pendingSeekSeq = 0L
    slot.dispatchedSeekSeq = 0L
    slot.pendingSeekRequestedAtMs = 0L
    slot.lastPlaybackRequest = request
    slot.lastForcedFormat = forcedFormat
    slot.lastIsVodReplay = isVodReplay
    slot.lastSubtitleConfigurations = subtitleConfigurations
    slot.lastBypassVodDiskCache = bypassVodDiskCache
    slot.firstFrameRendered = false
    slot.pausedSinceElapsedMs = if (playWhenReady) 0L else SystemClock.elapsedRealtime()
    // M127: Reset playback speed on live streams OR whenever tuning a different VOD title/episode
    // on a reused ExoPlayer slot so the previous episode's 1.5x speed never leaks into the next.
    if (isLive || isNewChannel) {
        slot.player.playbackParameters = PlaybackParameters.DEFAULT
    }
    if (slot.slotIndex == 0) {
        NativeSubtitleCueBridge.markSlot0Active(
            pool = this,
            hdrFormat = detectHdrFormat(slot.player.videoFormat),
            brightnessPercent = slot.pgsHdrBrightnessPercent,
        )
    }
    notifySlotUpdated(slot.slotIndex)
    val generation = slot.prepGen
    val quota = request.quota
    if (quota != null) {
        val acquired = StreamCapacity.device.watch(
            slot,
            quota,
            isAudible = { slot.player.playWhenReady && slot.player.volume > 0f },
        ) {
            val handleEviction = {
                if (!poolReleased && !slot.released && slots[slot.slotIndex] === slot && slot.prepGen == generation) {
                    stopStream(slot)
                    val handoffMsg = AppLocaleContext.wrap(context).getString(R.string.err_recording_handoff)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.RECORDING_HANDOFF, handoffMsg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.RECORDING_HANDOFF, handoffMsg)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                handleEviction()
            } else {
                mainHandler.post(handleEviction)
            }
        }
        if (!acquired) {
            slot.zapDecoders.abandonTune(owner = slot) {
                val msg = AppLocaleContext.wrap(context).getString(R.string.err_provider_conn_limit)
                notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
            }
            return
        }
    }
    slot.player.playWhenReady = playWhenReady
    slot.portalJob = poolScope.launch {
        if (quota != null && !ViewerTransport.awaitHandoffForQuota(quota.account, quota.limit)) {
            slot.zapDecoders.abandonTune(owner = slot) {
                slot.player.playWhenReady = false
                slot.portalJob = null
                val msg = AppLocaleContext.wrap(context).getString(R.string.err_prev_stream_closing)
                notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
            }
            return@launch
        }
        val resolvedResult = materializePortalRequest(request)
        if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
        val resolved = resolvedResult.getOrElse { err ->
            slot.zapDecoders.abandonTune(owner = slot) {
                slot.player.playWhenReady = false
                slot.portalJob = null
                slot.activeSmbProxyUrl?.let { proxyUrl ->
                    slot.activeSmbProxyUrl = null
                    revokeSmbLoopbackUrl(proxyUrl)
                }
                val transportErr = CredentialTransportException.find(err)
                val localized = AppLocaleContext.wrap(context)
                if (transportErr != null) {
                    val msg = localized.getString(R.string.err_provider_requires_https)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                } else {
                    val msg = localized.getString(R.string.err_portal_open_channel)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                }
            }
            return@launch
        }
        slot.currentStreamUrl = resolved.url
        slot.transport = ViewerTransport(quota?.account.orEmpty())
        val preFallbackPlan = if (PlexSmbUri.isAnySmbUri(resolved.url) &&
            !effectiveFallbackHttpUrl.isNullOrBlank() &&
            !slot.smbFallbackAttempted
        ) {
            val probe = probeSmbTargetOffMain(resolved.url)
            if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
            resolvePrePlaybackSmbFallback(
                request = resolved,
                fallbackHttpUrl = effectiveFallbackHttpUrl,
                probeResult = probe,
            )
        } else {
            PrePlaybackSmbFallbackPlan(request = resolved, fellBackToHttp = false)
        }
        val effectiveResolved = preFallbackPlan.request
        if (preFallbackPlan.fellBackToHttp) {
            slot.smbFallbackAttempted = true
            slot.fallbackHttpUrl = null
            slot.currentStreamUrl = effectiveResolved.url
        }
        val inferredFormat = inferFormatFromUrl(effectiveResolved.url, isLive)
        val drmManifestFormat = DialbirdMediaSourceFactory.streamFormatFromDrmManifestType(
            effectiveResolved.drmConfig?.manifestType,
        )
        val effectiveFormat = when {
            forcedFormat != StreamFormat.AUTO -> forcedFormat
            drmManifestFormat != null -> drmManifestFormat
            else -> inferredFormat
        }
        val shouldUseVodDiskCache = !PlexSmbUri.isAnySmbUri(effectiveResolved.url) &&
            !isLive && isVodReplay && !bypassVodDiskCache && !slot.isMultiViewMode &&
            (effectiveFormat == StreamFormat.PROGRESSIVE_GENERIC || effectiveFormat == StreamFormat.PROGRESSIVE_TS) &&
            inferredFormat != StreamFormat.HLS &&
            inferredFormat != StreamFormat.DASH
        val vodCache = if (shouldUseVodDiskCache) {
            withContext(Dispatchers.IO) { VodReplayCache.acquireCacheOffMain(context) }
        } else {
            null
        }
        if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
        ext_prepareResolved(
            slot = slot,
            request = effectiveResolved,
            isLive = isLive,
            forcedFormat = forcedFormat,
            playWhenReady = slot.player.playWhenReady,
            startPositionMs = startPositionMs,
            isVodReplay = isVodReplay,
            vodCache = vodCache,
            subtitleConfigurations = subtitleConfigurations,
            bypassVodDiskCache = bypassVodDiskCache,
        )
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_prepareResolved(
    slot: ManagedSlot,
    request: ResolvedPlaybackRequest,
    isLive: Boolean,
    forcedFormat: StreamFormat,
    playWhenReady: Boolean,
    startPositionMs: Long,
    isVodReplay: Boolean = false,
    vodCache: SimpleCache? = null,
    subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
    bypassVodDiskCache: Boolean = false,
) {
    val isAnySmb = PlexSmbUri.isAnySmbUri(request.url)
    val inferredFormat = if (PlexSmbUri.isPlexSmbUri(request.url)) StreamFormat.PROGRESSIVE_GENERIC else inferFormatFromUrl(request.url, isLive)
    val drmManifestFormat = DialbirdMediaSourceFactory.streamFormatFromDrmManifestType(
        request.drmConfig?.manifestType,
    )
    val effectiveFormat = when {
        forcedFormat != StreamFormat.AUTO && !isAnySmb -> forcedFormat
        drmManifestFormat != null && !isAnySmb -> drmManifestFormat
        else -> inferredFormat
    }
    slot.currentFormat = effectiveFormat
    // Keep the original request (portal resolver, quota and engine preference) for subsequent rebuilds.
    val isProgressiveTsLive = isLive && !slot.isMultiViewMode &&
        (effectiveFormat == StreamFormat.PROGRESSIVE_TS ||
            (effectiveFormat == StreamFormat.AUTO && inferredFormat == StreamFormat.PROGRESSIVE_TS))
    slot.liveSpeedControl.updateProgressiveTsFastCatchup(isProgressiveTsLive)
    if (isLive && !slot.isMultiViewMode) {
        val cfg = slot.lastEngineConfig
        val effectiveLiveTimeshiftSec = LiveTimeshiftPolicy.clamp(cfg.liveTimeshiftSec)
        val effectiveLiveBackBufferMs = maxOf(
            cfg.liveBackBufferMs.coerceIn(0, MAX_LIVE_BACK_BUFFER_MS),
            if (effectiveLiveTimeshiftSec > 0) minOf(effectiveLiveTimeshiftSec * 1000, MAX_LIVE_BACK_BUFFER_MS) else 0,
        )
        slot.loadControl.updatePolicy(
            DynamicAdaptiveLoadControl.computePolicy(
                isMultiView = false,
                multiViewTileCount = 1,
                isLiveContent = true,
                liveBufferProfile = cfg.liveBufferProfile,
                effectiveLiveBackBufferMs = effectiveLiveBackBufferMs,
                forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(context),
                backCapBytes = DeviceProfile.media3BackBufferCapBytes(context),
                totalMemBytes = DynamicAdaptiveLoadControl.queryDeviceTotalMemBytes(context),
                isProgressiveTsLive = isProgressiveTsLive,
            ),
        )
    }

    val gen = slot.prepGen
    val counter = slot.mediaBytes
    val slotTransferListener = object : TransferListener {
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            if (slot.prepGen == gen && isNetwork && dataSpec.position == 0L && dataSpec.uri.toString() == request.url) {
                slot.emptyHttpResponse = (source as? HttpDataSource)?.responseCode == 200
            }
        }
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (!slot.released && slot.prepGen == gen && bytesTransferred > 0) {
                if (isNetwork) {
                    counter.addAndGet(bytesTransferred.toLong())
                    if (slot.emptyHttpResponse) slot.emptyHttpResponse = false
                }
                slot.bitrateEstimator.onBytesTransferred(bytesTransferred.toLong())
            }
        }
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    }
    ext_trackFrameRate(slot)
    val mediaSource = DialbirdMediaSourceFactory.buildMediaSource(
        context = context,
        sharedOkHttpClient = sharedOkHttpClient,
        slot = slot,
        request = request,
        effectiveFormat = effectiveFormat,
        inferredFormat = inferredFormat,
        isLive = isLive,
        isVodReplay = isVodReplay,
        vodCache = vodCache,
        subtitleConfigurations = subtitleConfigurations,
        bypassVodDiskCache = bypassVodDiskCache,
        failFastLivePolicy = failFastLivePolicy,
        failFastHlsPolicy = failFastHlsPolicy,
        slotTransferListener = slotTransferListener,
        resolvePlexConfigOffMain = this::resolvePlexConfigOffMain,
        resolveFallbackSmbDvrConfigOffMain = this::resolveFallbackSmbDvrConfigOffMain,
        smbSessionPool = getOrCreateSmbMedia3SessionPool(),
    )

    if (!isLive && startPositionMs > 0L) {
        slot.player.setMediaSource(mediaSource, startPositionMs)
    } else {
        slot.player.setMediaSource(mediaSource)
    }
    slot.player.setSeekParameters(if (isLive) SeekParameters.DEFAULT else SeekParameters.CLOSEST_SYNC)
    slot.player.prepare()
    slot.player.playWhenReady = playWhenReady
    // M128: Arm the 8s no-first-frame watchdog for Multi-View tiles so a silently wedged HW
    // decoder escalates to software decoding instead of spinning in STATE_BUFFERING for 10 min.
    if (slot.isMultiViewMode && playWhenReady) {
        scheduleTileNoFirstFrameWatchdog(slot)
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_setPlaybackSpeed(slotIndex: Int, speed: Float) {
    val slot = slots[slotIndex] ?: return
    val clamped = if (speed.isFinite()) speed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED) else 1.0f
    val tunnel = slotTunnelingFailed[slotIndex] != true && DialbirdAudioSinkWrapper.shouldEnableTunneling(
        config = slot.lastEngineConfig,
        isMultiView = slot.isMultiViewMode,
        bluetoothAudioActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes),
        playbackSpeed = clamped,
    )
    if (slot.tunnelingActive != tunnel) {
        slot.trackSelector.parameters = slot.trackSelector.buildUponParameters().setTunnelingEnabled(tunnel).build()
        slot.tunnelingActive = tunnel
    }
    slot.player.playbackParameters = PlaybackParameters(clamped)
}

internal fun IptvPlayerPool.ext_liveBehindOffsetMs(slotIndex: Int): Long {
    val slot = slots[slotIndex] ?: return 0L
    if (!slot.isLiveStream) return 0L
    val player = slot.player
    return computeLiveBehindOffsetMs(
        currentLiveOffsetMs = player.currentLiveOffset,
        durationMs = player.duration,
        currentPositionMs = player.currentPosition,
        bufferedPositionMs = player.bufferedPosition,
    )
}

internal fun IptvPlayerPool.ext_resolveSeekableRangeMs(slotIndex: Int): SeekableRangeMs? {
    val slot = slots[slotIndex] ?: return null
    if (slot.released) return null
    val player = slot.player
    val timeline = player.currentTimeline
    if (timeline.isEmpty) return null
    val idx = player.currentMediaItemIndex
    if (idx !in 0 until timeline.windowCount) return null
    val window = timeline.getWindow(idx, Timeline.Window())
    val cfg = slot.lastEngineConfig
    val effectiveTimeshiftSec = LiveTimeshiftPolicy.clamp(cfg.liveTimeshiftSec)
    val configuredBackBufferMs = maxOf(
        cfg.liveBackBufferMs.coerceIn(0, MAX_LIVE_BACK_BUFFER_MS),
        if (effectiveTimeshiftSec > 0) minOf(effectiveTimeshiftSec * 1000, MAX_LIVE_BACK_BUFFER_MS) else 0,
    ).toLong()
    return IptvPlayerPool.computeMedia3SeekableRangeMs(
        isSeekable = player.isCurrentMediaItemSeekable,
        isLiveStream = slot.isLiveStream,
        isDynamicWindow = window.isDynamic,
        windowDurationMs = window.durationMs,
        playerDurationMs = player.duration,
        currentPositionMs = player.currentPosition,
        bufferedPositionMs = player.bufferedPosition,
        currentLiveOffsetMs = player.currentLiveOffset,
        configuredBackBufferMs = configuredBackBufferMs,
    )
}

internal fun IptvPlayerPool.ext_jumpToLiveEdge(slotIndex: Int): Boolean {
    val slot = slots[slotIndex] ?: return true
    if (!slot.isLiveStream) return true
    val player = slot.player
    return runCatching {
        val isDynamicLiveWindow = player.isCurrentMediaItemDynamic || player.currentLiveOffset != C.TIME_UNSET
        val pos = player.currentPosition.coerceAtLeast(0L)
        val buffered = player.bufferedPosition
        val pausedDurationMs = if (!player.playWhenReady && slot.pausedSinceElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - slot.pausedSinceElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        when (
            planJumpToLiveEdge(
                isDynamicLiveWindow = isDynamicLiveWindow,
                isSeekable = player.isCurrentMediaItemSeekable,
                isReady = player.playbackState == Player.STATE_READY,
                currentPositionMs = pos,
                bufferedPositionMs = buffered,
                pausedDurationMs = pausedDurationMs,
            )
        ) {
            LiveEdgeJumpAction.SEEK_DEFAULT -> {
                player.seekToDefaultPosition()
                player.playWhenReady = true
                true
            }
            LiveEdgeJumpAction.SEEK_TO_BUFFERED_HEAD -> {
                player.seekTo((buffered - 500L).coerceAtLeast(pos))
                player.playWhenReady = true
                true
            }
            LiveEdgeJumpAction.RESUME_AT_EDGE -> {
                player.playWhenReady = true
                true
            }
            LiveEdgeJumpAction.REPREPARE -> false
        }
    }.getOrDefault(false)
}

@OptIn(UnstableApi::class)
private fun observedAudio(track: AudioTrack?): AudioOutput? {
    if (track == null || track.state != AudioTrack.STATE_INITIALIZED ||
        track.playState != AudioTrack.PLAYSTATE_PLAYING
    ) return null
    val encoding = when (track.audioFormat) {
        AudioFormat.ENCODING_AC3 -> AudioOutput.Encoding.AC3
        AudioFormat.ENCODING_E_AC3,
        AudioFormat.ENCODING_E_AC3_JOC -> AudioOutput.Encoding.EAC3
        AudioFormat.ENCODING_DOLBY_TRUEHD -> AudioOutput.Encoding.TRUEHD
        AudioFormat.ENCODING_DTS -> AudioOutput.Encoding.DTS
        AudioFormat.ENCODING_DTS_HD -> AudioOutput.Encoding.DTS_HD
        AudioFormat.ENCODING_IEC61937 -> AudioOutput.Encoding.IEC61937
        AudioFormat.ENCODING_AC4 -> AudioOutput.Encoding.AC4
        else -> if (Util.isEncodingLinearPcm(track.audioFormat)) AudioOutput.Encoding.PCM else return null
    }
    return AudioOutput(encoding, track.channelCount, track.sampleRate)
}

internal fun IptvPlayerPool.ext_checkStation(slot: ManagedSlot) {
    val player = slot.player
    slot.radioCheck?.let { mainHandler.removeCallbacks(it) }
    slot.radioCheck = null
    fun hasAudioOnly() = slot.isLiveStream && !slot.firstFrameRendered &&
        !player.currentTracks.containsType(C.TRACK_TYPE_VIDEO) && player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
    if (!hasAudioOnly()) slot.radioConfirmed = false
    if (slot.radioConfirmed || !player.isPlaying || !hasAudioOnly()) return
    val generation = slot.prepGen
    val progress = RadioProgress()
    val tick = object : Runnable {
        override fun run() {
            if (slot.radioCheck !== this || slot.prepGen != generation || slot.released ||
                slots[slot.slotIndex] !== slot || !player.isPlaying || !hasAudioOnly() ||
                player.currentMediaItem?.localConfiguration?.tag != generation
            ) return
            val track = slot.trackedAudio.get()
            val head = runCatching {
                track?.takeIf { it.playState == AudioTrack.PLAYSTATE_PLAYING }?.playbackHeadPosition?.toDouble()
            }.getOrNull()
            if (progress.sample(generation, System.identityHashCode(track).toString(), true, head)) {
                slot.radioCheck = null
                slot.radioConfirmed = true
                notifySlotUpdated(slot.slotIndex)
            } else mainHandler.postDelayed(this, 650L)
        }
    }
    slot.radioCheck = tick
    mainHandler.post(tick)
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_captureDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? {
    val slot = slots[slotIndex] ?: return null
    val player = slot.player
    val vf = player.videoFormat
    val af = player.audioFormat
    val counters = player.videoDecoderCounters
    val dropped = counters?.let {
        it.ensureUpdated()
        it.droppedBufferCount
    } ?: 0
    val rawBitrateBps = vf?.bitrate?.takeIf { it > 0 }
        ?: vf?.averageBitrate?.takeIf { it > 0 }
        ?: vf?.peakBitrate?.takeIf { it > 0 }
        ?: 0
    val measuredKbps = if (rawBitrateBps > 0) 0 else slot.bitrateEstimator.estimateKbps()
    val effectiveBitrateKbps = if (rawBitrateBps > 0) rawBitrateBps / 1000 else measuredKbps
    val bitrateEstimated = rawBitrateBps <= 0 && measuredKbps > 0
    val declaredFps = slot.videoFpsFloat.takeIf { it > 0f }
        ?: vf?.frameRate?.takeIf { it > 0f }
        ?: 0f
    // PL-P2-3: Report measured presented FPS when throughput collapses below declared cadence
    // so stats/HUD reflect actual presented motion instead of masking 5.2 fps behind 59.94 fps.
    val measuredFps = slot.measuredPresentedFpsFloat
    val fps = if (measuredFps > 0f && (declaredFps <= 0f || measuredFps < declaredFps * 0.85f)) {
        measuredFps
    } else {
        declaredFps
    }
    val decoderMode = formatDecoderModeLabel(
        activeVideoDecoderName = slot.activeVideoDecoderName,
        requestedMode = slot.requestedVideoDecoderMode,
    )
    val frameHdr10Plus = slot.hasFrameHdr10Plus(vf)
    val hdrFmt = detectHdrFormat(vf).let { if (it == "HDR10" && frameHdr10Plus) "HDR10+" else it }
    val dvProfile = extractDolbyVisionProfile(vf)
    val hdr10Plus = frameHdr10Plus || hdrFmt == "HDR10+" || hasHdr10PlusMetadata(vf)
    val audioObjFmt = extractAudioObjectFormat(af, slot.bitstreamPassthroughActive)
    val imaxEnhanced = PremiumFormatFormatter.detectImaxEnhanced(
        audioMime = af?.sampleMimeType.orEmpty(),
        audioCodec = af?.codecs.orEmpty(),
        audioObjectFormat = audioObjFmt,
        title = vf?.label ?: af?.label.orEmpty(),
        aspectRatio = slot.displayAspectRatio,
    )
    val thermal = cachedThermalStatus(context)
    return StreamDiagnosticsSnapshot(
        videoWidth = vf?.width?.takeIf { it > 0 } ?: slot.videoWidth,
        videoHeight = vf?.height?.takeIf { it > 0 } ?: slot.videoHeight,
        frameRate = fps,
        videoMime = vf?.sampleMimeType.orEmpty(),
        videoCodec = vf?.codecs?.takeIf { it.isNotBlank() }
            ?: vf?.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US).orEmpty(),
        videoBitrateKbps = effectiveBitrateKbps,
        bitrateEstimated = bitrateEstimated,
        audioMime = af?.sampleMimeType.orEmpty(),
        audioOutput = if (af != null && player.isPlaying) runCatching { observedAudio(slot.trackedAudio.get()) }.getOrNull() else null,
        audioChannels = af?.channelCount?.takeIf { it > 0 } ?: 0,
        audioSampleRateHz = af?.sampleRate?.takeIf { it > 0 } ?: 0,
        bufferedDurationMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L),
        droppedFrames = dropped.coerceAtLeast(0),
        decoderMode = decoderMode,
        isLive = slot.isLiveStream,
        playbackSpeed = player.playbackParameters.speed,
        hdrFormat = hdrFmt,
        audioUnderrunCount = slot.audioUnderrunCount,
        rebufferCount = slot.rebufferCount,
        hdr10PlusPresent = hdr10Plus,
        dolbyVisionProfile = dvProfile,
        audioObjectFormat = audioObjFmt,
        isImaxEnhanced = imaxEnhanced,
        thermalStatus = thermal,
    )
}
