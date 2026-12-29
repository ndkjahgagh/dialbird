package com.dialbird.app.player

import android.media.AudioTrack
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.dialbird.app.data.config.LiveTimeshiftPolicy
import com.dialbird.app.player.IptvPlayerPool.Companion.MAX_LIVE_BACK_BUFFER_MS
import com.dialbird.app.player.IptvPlayerPool.Companion.buildAudioOffloadPreferences
import com.dialbird.app.player.IptvPlayerPool.Companion.buildSlotAudioAttributes
import com.dialbird.app.player.IptvPlayerPool.Companion.computeSlotStructuralSignature
import com.dialbird.app.player.IptvPlayerPool.Companion.detectHdrFormat
import com.dialbird.app.player.IptvPlayerPool.Companion.isTvDevice
import com.dialbird.app.player.IptvPlayerPool.Companion.queryPrimaryDisplayMaxSizeAndFps
import com.dialbird.app.player.IptvPlayerPool.Companion.shouldEnableTunneling
import com.dialbird.app.player.IptvPlayerPool.DynamicLivePlaybackSpeedControl
import com.dialbird.app.player.IptvPlayerPool.ManagedSlot
import io.github.peerless2012.ass.media.AssHandler
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Slot creation, renderer factory construction, live settings application, and retry-flag resets
 * extracted from [IptvPlayerPool].
 */

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_buildRenderersFactory(
    config: PlayerEngineConfig,
    isMultiView: Boolean,
    routingPlan: DialbirdAudioRoutingPlan,
    bitstreamForceFailed: Boolean,
    bluetoothAudioActive: Boolean,
    syncOffsetRef: AtomicLong,
    gainPercentProvider: () -> Int,
    enableLowLatencyProvider: () -> Boolean,
    singleLiveTsProvider: () -> Boolean,
    changingChannelProvider: () -> Boolean,
    stallDetector: AudioTrackStallDetector,
    trackedAudioTrackRef: AtomicReference<AudioTrack?>,
    onLoudnessProcessorCreated: (BroadcastLoudnessAudioProcessor) -> Unit,
    onAudioSinkCreated: (AudioSink) -> Unit,
    onAudioTrackStallRecover: (AudioTrack, Long) -> Unit,
    assHandler: AssHandler?,
    slotIndex: Int,
    streamGenProvider: () -> Long,
    precomputedAudioCapabilities: AudioCapabilities? = null,
): RenderersFactory = DialbirdRenderersFactory.build(
    context = context,
    config = config,
    isMultiView = isMultiView,
    routingPlan = routingPlan,
    supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
    mediaAudioAttributes = mediaAudioAttributes,
    bitstreamForceFailed = bitstreamForceFailed,
    bluetoothAudioActive = bluetoothAudioActive,
    isConstrainedSoc = isConstrainedMultiViewSoc(context),
    avcBudget = multiViewAvcBudget,
    automaticSoftwareRetry = { slots[slotIndex]?.automaticSoftwareRetry == true },
    tileCountProvider = {
        // The renderer survives layout changes. Read the latest in-place slot config.
        slots[slotIndex]?.lastEngineConfig?.multiViewTileCount ?: config.multiViewTileCount
    },
    syncOffsetRef = syncOffsetRef,
    captionOffsetUsRef = captionOffsetUs,
    broadcastLoudnessModeProvider = { broadcastLoudnessModeRef.get() },
    gainPercentProvider = gainPercentProvider,
    enableLowLatencyProvider = enableLowLatencyProvider,
    singleLiveTsProvider = singleLiveTsProvider,
    changingChannelProvider = changingChannelProvider,
    isPrimaryOrFocusedTileProvider = {
        slots[slotIndex]?.isPrimaryOrFocusedMultiViewTile
            ?: isMultiViewVideoPrimary(slotIndex, lastMultiViewLayoutParams?.focusedSlotIndex, focusedAudioSlot)
    },
    forceTemporalDecimationProvider = { slots[slotIndex]?.forceTemporalDecimation == true },
    firstFrameRenderedProvider = { slots[slotIndex]?.firstFrameRendered == true },
    declaredFpsProvider = { slots[slotIndex]?.videoFpsFloat ?: 0f },
    stallDetector = stallDetector,
    trackedAudioTrackRef = trackedAudioTrackRef,
    mainHandler = mainHandler,
    onLoudnessProcessorCreated = onLoudnessProcessorCreated,
    onAudioSinkCreated = onAudioSinkCreated,
    onAudioTrackStallRecover = onAudioTrackStallRecover,
    assHandler = assHandler,
    slotIndex = slotIndex,
    streamGenProvider = streamGenProvider,
    precomputedAudioCapabilities = precomputedAudioCapabilities,
)

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_applyLiveSettings(
    slotIndex: Int,
    config: PlayerEngineConfig,
    aspectMode: VideoAspectMode?,
    precomputedBtActive: Boolean? = null,
    precomputedAudioPipelineSignature: String? = null,
) {
    updateAudioSyncOffsetMs(config.audioSyncOffsetMs)
    updateBroadcastLoudnessMode(config.broadcastLoudnessMode)
    slotAudioGainPercentMap.getOrPut(slotIndex) { AtomicInteger(PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) }
        .set(config.clampedAudioGainPercent)
    val slot = slots[slotIndex] ?: return
    if (aspectMode != null) {
        slot.lastAspectMode = aspectMode
    }
    val btActive = precomputedBtActive ?: DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
    latestBluetoothAudioActive = btActive
    val audioSettingKey = buildAudioSettingKey(config)
    if (slotLastAudioSignature[slotIndex] != audioSettingKey) {
        slotLastAudioSignature[slotIndex] = audioSettingKey
        slotBitstreamForceFailed.remove(slotIndex)
    }
    val bitstreamForceFailed = slotBitstreamForceFailed[slotIndex] == true

    // PL-P1-00b: Live videoDecoderMode toggle triggers rebuildAndReplay immediately across
    // single-view AND all active Multi-View tiles.
    val videoDecoderChanged = config.videoDecoderMode != slot.lastEngineConfig.videoDecoderMode
    if (videoDecoderChanged) {
        if (slot.isMultiViewMode) {
            for (mvSlot in ArrayList(slots.values)) {
                if (mvSlot.released || !mvSlot.isMultiViewMode) continue
                val targetCfg = mvSlot.lastEngineConfig.copy(
                    videoDecoderMode = config.videoDecoderMode,
                    audioOutputMode = config.audioOutputMode,
                    stereoDownmix = config.stereoDownmix,
                    broadcastLoudnessMode = config.broadcastLoudnessMode,
                    audioSyncOffsetMs = config.audioSyncOffsetMs,
                )
                if (mvSlot.lastPlaybackRequest != null) {
                    rebuildAndReplay(slot = mvSlot, updatedConfig = targetCfg)
                } else {
                    mvSlot.lastEngineConfig = targetCfg
                }
            }
            return
        } else if (slot.lastPlaybackRequest != null) {
            rebuildAndReplay(slot = slot, updatedConfig = config)
            return
        }
    }

    val newAudioSig = precomputedAudioPipelineSignature ?: computeAudioPipelineSignature(
        isMultiView = slot.isMultiViewMode,
        preferExtensionAudio = slot.requestedPreferExtensionAudio,
        config = config,
        btActive = btActive,
        bitstreamForceFailed = bitstreamForceFailed,
    )
    // PL-P1-12: Renegotiate audio settings live on BOTH single-view and Multi-View slots.
    if (newAudioSig != slot.audioPipelineSignature) {
        slot.audioPipelineSignature = newAudioSig
        if (slot.lastPlaybackRequest != null) {
            renegotiateSlotInPlaceForAudioChange(slotIndex, config)
            return
        }
    }
    slot.doviProfile7Mode = slotHdrForceMode[slotIndex] ?: config.doviProfile7Mode
    slot.stripHdr10PlusSei = slotStripHdr10Plus[slotIndex] == true
    slot.pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent
    if (slotIndex == 0) {
        NativeSubtitleCueBridge.updateSlot0HdrState(
            pool = this,
            hdrFormat = detectHdrFormat(slot.player.videoFormat),
            brightnessPercent = slot.pgsHdrBrightnessPercent,
        )
    }
    slot.lastEngineConfig = config
    val tunnelingAllowed = slot.player.playbackParameters.speed == 1f && slotTunnelingFailed[slotIndex] != true &&
        shouldEnableTunneling(
            config = config,
            isMultiView = slot.isMultiViewMode,
            bluetoothAudioActive = btActive,
        )
    slot.tunnelingActive = tunnelingAllowed
    val offloadPrefs = buildAudioOffloadPreferences(
        isBackgroundAudioOnly = isBackgroundAudioOnly,
        isMultiView = slot.isMultiViewMode,
        config = config,
        bitstreamPassthroughActive = slot.bitstreamPassthroughActive,
    )
    val stepDownTier = slot.currentResolutionTier
    val paramsBuilder = slot.trackSelector.buildUponParameters()
        .setTunnelingEnabled(tunnelingAllowed)
        .setAudioOffloadPreferences(offloadPrefs)
        .setForceHighestSupportedBitrate(
            stepDownTier == null && config.abrPolicy == AbrPolicy.FORCE_MAX && !slot.isMultiViewMode,
        )
    if (stepDownTier != null) {
        paramsBuilder
            .setMaxVideoSize(stepDownTier.maxWidth, stepDownTier.maxHeight)
            .setMaxVideoFrameRate(stepDownTier.maxFps)
            .setExceedVideoConstraintsIfNecessary(true)
    }
    slot.trackSelector.parameters = paramsBuilder.build()
    val slotAttrs = buildSlotAudioAttributes(
        passthroughActive = slot.bitstreamPassthroughActive,
        stereoDownmix = !slot.isMultiViewMode && config.stereoDownmix && !slot.activeSpatializerSkipDownmix,
    )
    slot.player.setAudioAttributes(slotAttrs, !slot.isMultiViewMode || slotIndex == focusedAudioSlot)
    slot.audioGainPercent = config.clampedAudioGainPercent
    applyLoudnessEnhancerForSlot(slot, slot.player.audioSessionId)
    if (aspectMode != null) {
        // Single-player Fill uses a uniformly scaled view. A configuration refresh
        // must not re-enable a second, source-pixel crop while that view is attached.
        slot.player.videoScalingMode = if (slot.isMultiViewMode && aspectMode == VideoAspectMode.FILL) {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
        } else {
            C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
    }
    slot.player.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_getOrCreateSlot(
    slotIndex: Int,
    isMultiView: Boolean,
    preferExtensionAudio: Boolean,
    enableMediaSession: Boolean,
    config: PlayerEngineConfig,
    isLiveContent: Boolean,
    aspectMode: VideoAspectMode? = null,
    channelId: String? = null,
): ManagedSlot {
    synchronized(lifecycleLock) {
        slotLifecycleCoordinator.beginOpen(slotIndex)
    }
    ensureAudioCapabilitiesReceiver()
    updateAudioSyncOffsetMs(config.audioSyncOffsetMs)
    updateBroadcastLoudnessMode(config.broadcastLoudnessMode)
    val gainAtom = slotAudioGainPercentMap.getOrPut(slotIndex) {
        AtomicInteger(config.clampedAudioGainPercent)
    }
    gainAtom.set(config.clampedAudioGainPercent)

    val audioSettingKey = buildAudioSettingKey(config)
    if (slotLastAudioSignature[slotIndex] != audioSettingKey) {
        slotLastAudioSignature[slotIndex] = audioSettingKey
        slotBitstreamForceFailed.remove(slotIndex)
    }

    val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
    latestBluetoothAudioActive = btActive
    val bitstreamForceFailed = slotBitstreamForceFailed[slotIndex] == true
    val tunnelingFailed = slotTunnelingFailed[slotIndex] == true
    val tvDevice = isTvDevice(context)
    val skipDownmixForSpatializer = !isMultiView &&
        config.stereoDownmix &&
        DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, tvDevice)
    val effectiveAudioCapabilities = ext_buildEffectiveAudioCapabilities(
        config = config,
        isMultiView = isMultiView,
        bitstreamForceFailed = bitstreamForceFailed,
        btActive = btActive,
    )
    val hasPassthroughCaps = DialbirdAudioCapabilities.supportsAnyEncodedBitstream(effectiveAudioCapabilities)
    val routingPlan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
        config = config,
        isMultiView = isMultiView,
        preferExtensionAudio = preferExtensionAudio,
        supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
        bitstreamForceFailed = bitstreamForceFailed,
        bluetoothAudioActive = btActive,
        skipDownmixForSpatializer = skipDownmixForSpatializer,
        hasPassthroughCapabilities = hasPassthroughCaps,
    )
    val effectiveTunneling = !tunnelingFailed && shouldEnableTunneling(
        config = config,
        isMultiView = isMultiView,
        bluetoothAudioActive = btActive,
    )
    val effectiveLiveTimeshiftSec = if (!isMultiView && isLiveContent) {
        LiveTimeshiftPolicy.clamp(config.liveTimeshiftSec)
    } else {
        0
    }
    val effectiveLiveBackBufferMs = if (!isMultiView && isLiveContent) {
        maxOf(
            config.liveBackBufferMs.coerceIn(0, MAX_LIVE_BACK_BUFFER_MS),
            if (effectiveLiveTimeshiftSec > 0) minOf(effectiveLiveTimeshiftSec * 1000, MAX_LIVE_BACK_BUFFER_MS) else 0,
        )
    } else {
        0
    }
    val existingForChannelCheck = slots[slotIndex]
    if (channelId != null &&
        existingForChannelCheck != null &&
        existingForChannelCheck.currentChannelId.isNotBlank() &&
        channelId != existingForChannelCheck.currentChannelId
    ) {
        slotHdrFallbackAttempted.remove(slotIndex)
        slotHdrForceMode.remove(slotIndex)
        slotStripHdr10Plus.remove(slotIndex)
    }
    val effectiveDoviMode = slotHdrForceMode[slotIndex] ?: config.doviProfile7Mode
    val stripHdr10Plus = slotStripHdr10Plus[slotIndex] == true
    val useLibass = !isMultiView && slotIndex == 0 && config.useLibassForAss
    val bufferPolicy = DynamicAdaptiveLoadControl.computePolicy(
        isMultiView = isMultiView,
        multiViewTileCount = config.multiViewTileCount,
        isLiveContent = isLiveContent,
        liveBufferProfile = config.liveBufferProfile,
        effectiveLiveBackBufferMs = effectiveLiveBackBufferMs,
        forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(context),
        backCapBytes = DeviceProfile.media3BackBufferCapBytes(context),
        totalMemBytes = DynamicAdaptiveLoadControl.queryDeviceTotalMemBytes(context),
    )

    // P0-08 / V-NEW-3: multiViewTileCount is EXCLUDED from structuralSignature so 1+3 -> PiP
    // (4 -> 2 tiles) never tears down and recreates ExoPlayer; LoadControl updates in place!
    val structuralSignature = computeSlotStructuralSignature(
        isMultiView = isMultiView,
        preferExtensionAudio = preferExtensionAudio,
        effectiveExtAudio = routingPlan.effectiveExtAudio,
        enableMediaSession = enableMediaSession,
        config = config,
        poolDownmix = routingPlan.poolDownmix,
        skipDownmixForSpatializer = routingPlan.skipDownmixForSpatializer,
        forceLocalPcmForDsp = routingPlan.forceLocalPcmForDsp,
        btActive = btActive,
        bitstreamForceFailed = bitstreamForceFailed,
        effectiveDoviMode = effectiveDoviMode,
        stripHdr10Plus = stripHdr10Plus,
        useLibass = useLibass,
        effectiveTunneling = effectiveTunneling,
        latestAudioCapabilitiesSig = latestAudioCapabilitiesSig,
        backBufferDurationUs = bufferPolicy.backBufferDurationUs,
        retainBackBufferFromKeyframe = bufferPolicy.retainBackBufferFromKeyframe,
    )

    var prevChannelId = ""
    var prevStreamUrl = ""
    var prevPrepGen = 0L
    var prevFormatFlip = false
    var prevAudioExtRetry = false
    var prevCodecRetry = false
    var prevBackupDns = false
    var prevJellyfinTranscodeFallback = false
    var previousVideoGuard: VideoOutputGuard? = null
    var previousAudioRecovery: AudioStallRecovery? = null
    val audioPipelineSignature = computeAudioPipelineSignature(
        isMultiView = isMultiView,
        preferExtensionAudio = preferExtensionAudio,
        config = config,
        btActive = btActive,
        bitstreamForceFailed = bitstreamForceFailed,
        precomputedHasPassthroughCaps = hasPassthroughCaps,
        precomputedSkipDownmixForSpatializer = skipDownmixForSpatializer,
    )
    slots[slotIndex]?.let { existing ->
        if (existing.configSignature == structuralSignature) {
            // Watchdog rebuilds reapply their retry marker before preparing the item.
            existing.automaticSoftwareRetry = false
            existing.audioPipelineSignature = audioPipelineSignature
            existing.loadControl.updatePolicy(bufferPolicy)
            existing.liveSpeedControl.updateProfile(config.liveBufferProfile)
            existing.liveSpeedControl.updateAllowTimeStretch(routingPlan.allowTimeStretch)
            existing.liveTimeshiftSec = effectiveLiveTimeshiftSec
            existing.doviProfile7Mode = effectiveDoviMode
            existing.stripHdr10PlusSei = stripHdr10Plus
            existing.pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent
            existing.bitstreamPassthroughActive = routingPlan.bitstreamPassthroughActive
            existing.bitstreamForceFailed = bitstreamForceFailed
            existing.tunnelingActive = effectiveTunneling
            existing.activeSpatializerSkipDownmix = routingPlan.skipDownmixForSpatializer
            existing.lastEngineConfig = config
            existing.lastEnableMediaSession = enableMediaSession
            ext_applyLiveSettings(
                slotIndex = slotIndex,
                config = config,
                aspectMode = aspectMode,
                precomputedBtActive = btActive,
                precomputedAudioPipelineSignature = audioPipelineSignature,
            )
            return existing
        }
        prevChannelId = existing.currentChannelId
        prevStreamUrl = existing.currentStreamUrl
        prevPrepGen = existing.prepGen
        prevFormatFlip = existing.formatFlipAttempted
        prevAudioExtRetry = existing.audioExtensionRetryAttempted
        prevCodecRetry = existing.codecRetryAttempted
        prevBackupDns = existing.backupDnsAttempted
        prevJellyfinTranscodeFallback = existing.jellyfinTranscodeFallbackAttempted
        previousVideoGuard = existing.videoOutputGuard
        previousAudioRecovery = existing.audioStallRecovery
        ext_releaseSlotOnMain(slotIndex, staggerReleaseDelayMs = 0L)
    }

    val loadControl = DynamicAdaptiveLoadControl(bufferPolicy).also {
        if (underMemoryPressure) it.shedBuffersForMemoryPressure(memoryTrimLevel)
    }
    val liveSpeedControl = DynamicLivePlaybackSpeedControl(
        initialProfile = config.liveBufferProfile,
        initialAllowTimeStretch = routingPlan.allowTimeStretch,
    )
    val assHandler = if (useLibass) AssOverlayController.createOverlayAssHandler() else null
    var createdLoudnessProcessor: BroadcastLoudnessAudioProcessor? = null
    var createdAudioSink: AudioSink? = null
    val stallDetector = AudioTrackStallDetector()
    val trackedAudio = AtomicReference<AudioTrack?>()

    val renderersFactory = buildRenderersFactory(
        config = config,
        isMultiView = isMultiView,
        routingPlan = routingPlan,
        bitstreamForceFailed = bitstreamForceFailed,
        bluetoothAudioActive = btActive,
        gainPercentProvider = { gainAtom.get() },
        enableLowLatencyProvider = {
            val cur = slots[slotIndex]
            cur != null && cur.isLiveStream && !cur.isMultiViewMode &&
                cur.lastEngineConfig.liveBufferProfile == LiveBufferProfile.FAST_ZAP
        },
        singleLiveTsProvider = {
            val cur = slots[slotIndex]
            cur != null && cur.trackedAudio === trackedAudio && cur.isLiveStream &&
                !cur.isMultiViewMode && cur.currentFormat == StreamFormat.PROGRESSIVE_TS
        },
        changingChannelProvider = { slots[slotIndex]?.zapDecoders?.active == true },
        stallDetector = stallDetector,
        trackedAudioTrackRef = trackedAudio,
        onLoudnessProcessorCreated = { createdLoudnessProcessor = it },
        onAudioSinkCreated = { createdAudioSink = it },
        onAudioTrackStallRecover = { stalledTrack, generation ->
            val cur = slots[slotIndex]
            if (cur != null && !poolReleased && !cur.released && cur.trackedAudio === trackedAudio &&
                cur.lastPlaybackRequest != null && cur.player.playWhenReady && cur.player.playerError == null &&
                cur.audioStallRecovery.tryClaim(stalledTrack, generation, trackedAudio.get(), cur.prepGen)
            ) {
                // M143: Classify AudioTrack stalls by actual platform AudioTrack output encoding
                // so a benign PCM stall never permanently disables bitstream passthrough.
                val isEncodedOutput = runCatching {
                    !DialbirdAudioCapabilities.isLinearPcmPlatformEncoding(stalledTrack.audioFormat)
                }.getOrDefault(false)
                if (isEncodedOutput && !cur.bitstreamForceFailed) {
                    slotBitstreamForceFailed[slotIndex] = true
                    cur.bitstreamForceFailed = true
                }
                renegotiateSlotInPlaceForAudioChange(slotIndex, cur.lastEngineConfig)
            }
        },
        assHandler = assHandler,
        slotIndex = slotIndex,
        precomputedAudioCapabilities = effectiveAudioCapabilities,
    )

    val displayMax = queryPrimaryDisplayMaxSizeAndFps(context)
    val offloadPrefs = buildAudioOffloadPreferences(
        isBackgroundAudioOnly = isBackgroundAudioOnly,
        isMultiView = isMultiView,
        config = config,
        bitstreamPassthroughActive = routingPlan.bitstreamPassthroughActive,
    )
    val trackSelector = DefaultTrackSelector(context, DialbirdMediaSourceFactory.DialbirdAdaptiveTrackSelectionFactory()).apply {
        parameters = buildUponParameters()
            .clearViewportSizeConstraints()
            .clearVideoSizeConstraints()
            .apply {
                setTunnelingEnabled(effectiveTunneling)
                setAudioOffloadPreferences(offloadPrefs)
                if (isMultiView) {
                    setMaxVideoSize(1920, 1080)
                    setMaxVideoFrameRate(60)
                    setExceedVideoConstraintsIfNecessary(true)
                    setForceHighestSupportedBitrate(false)
                } else {
                    setMaxVideoSize(displayMax.first, displayMax.second)
                    setMaxVideoFrameRate(displayMax.third)
                    setExceedVideoConstraintsIfNecessary(true)
                    setForceHighestSupportedBitrate(config.abrPolicy == AbrPolicy.FORCE_MAX)
                }
            }
            .build()
    }

    val slotAudioAttrs = buildSlotAudioAttributes(
        passthroughActive = routingPlan.bitstreamPassthroughActive,
        stereoDownmix = routingPlan.poolDownmix,
    )

    val player = ExoPlayer.Builder(context, renderersFactory)
        .setTrackSelector(trackSelector)
        .setLoadControl(loadControl)
        .setLivePlaybackSpeedControl(liveSpeedControl)
        .setAudioAttributes(slotAudioAttrs, !isMultiView || slotIndex == focusedAudioSlot)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setUsePlatformDiagnostics(false)
        // M166: Do not auto-pause Multi-View tiles on ACTION_AUDIO_BECOMING_NOISY; Multi-View
        // has no per-tile pause UI and unplugging headphones would otherwise freeze every tile.
        .setHandleAudioBecomingNoisy(!isMultiView)
        .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        .experimentalSetForegroundModeTimeoutMs(ZapDecoderRetention.RELEASE_TIMEOUT_MS)
        .build()

    if (assHandler != null) {
        runCatching { assHandler.init(player) }
        boundAssOverlayController?.bindAssHandler(assHandler)
    }

    val mediaSession = if (enableMediaSession) {
        DialbirdMediaSessionAdapter.createSlotMediaSession(
            context = context,
            player = player,
            slotIndex = slotIndex,
            mainHandler = mainHandler,
            isCurrentSessionPlayer = { sp -> slots[slotIndex]?.mediaSession?.player === sp },
            externalPlaybackCommandProvider = { onExternalPlaybackCommand },
            externalStopCommandProvider = { onExternalStopCommand },
        )
    } else {
        null
    }

    val managed = ManagedSlot(
        slotIndex = slotIndex,
        player = player,
        trackSelector = trackSelector,
        loadControl = loadControl,
        liveSpeedControl = liveSpeedControl,
        isMultiViewMode = isMultiView,
        preferExtensionAudio = routingPlan.effectiveExtAudio,
        requestedPreferExtensionAudio = preferExtensionAudio,
        requestedVideoDecoderMode = config.videoDecoderMode,
        configSignature = structuralSignature,
        liveTimeshiftSec = effectiveLiveTimeshiftSec,
        mediaSession = mediaSession,
        prepGen = prevPrepGen,
        currentChannelId = prevChannelId,
        currentStreamUrl = prevStreamUrl,
        formatFlipAttempted = prevFormatFlip,
        audioExtensionRetryAttempted = prevAudioExtRetry,
        codecRetryAttempted = prevCodecRetry,
        backupDnsAttempted = prevBackupDns,
        jellyfinTranscodeFallbackAttempted = prevJellyfinTranscodeFallback,
        audioGainPercent = config.clampedAudioGainPercent,
        doviProfile7Mode = effectiveDoviMode,
        pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent,
        bitstreamPassthroughActive = routingPlan.bitstreamPassthroughActive,
        bitstreamForceFailed = bitstreamForceFailed,
        tunnelingActive = effectiveTunneling,
        stripHdr10PlusSei = stripHdr10Plus,
        audioPipelineSignature = audioPipelineSignature,
    ).apply {
        lastEngineConfig = config
        lastEnableMediaSession = enableMediaSession
        isPrimaryOrFocusedMultiViewTile = !isMultiView ||
            isMultiViewVideoPrimary(slotIndex, lastMultiViewLayoutParams?.focusedSlotIndex, focusedAudioSlot)
        previousVideoGuard?.let { videoOutputGuard = it }
        previousAudioRecovery?.let { audioStallRecovery = it }
        loudnessProcessor = createdLoudnessProcessor
        lastAudioSinkRef = createdAudioSink
        this.trackedAudio = trackedAudio
        this.assHandler = assHandler
        this.activeSpatializerSkipDownmix = routingPlan.skipDownmixForSpatializer
    }

    attachSlotListeners(slotIndex, managed, player)

    // Mute before preparation. Once tracks are known, only four-way video grids also
    // suspend decoding of the secondary audio tracks. Radio needs its audio clock.
    if (isMultiView && slotIndex != focusedAudioSlot) {
        player.volume = 0f
    }
    slots[slotIndex] = managed
    ext_applyLiveSettings(
        slotIndex = slotIndex,
        config = config,
        aspectMode = aspectMode,
        precomputedBtActive = btActive,
        precomputedAudioPipelineSignature = audioPipelineSignature,
    )
    if (mediaSession != null && slotIndex == 0 && !isMultiView) {
        runCatching { BackgroundSessionRegistry.publish(mediaSession) }
    }
    onPoolChanged?.invoke()
    return managed
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_resetSlotRetryFlags(slotIndex: Int) {
    slotHdrFallbackAttempted.remove(slotIndex)
    slotHdrForceMode.remove(slotIndex)
    slotStripHdr10Plus.remove(slotIndex)
    slots[slotIndex]?.let { slot ->
        slot.videoOutputGuard = newVideoOutputGuard(slot.isMultiViewMode)
        slot.audioStallRecovery = AudioStallRecovery()
        slot.tileLivenessTracker.reset()
        slot.fpsCollapseDetector.reset()
        slot.codecRetryAttempted = false
        slot.formatFlipAttempted = false
        slot.audioExtensionRetryAttempted = false
        slot.backupDnsAttempted = false
        slot.jellyfinTranscodeFallbackAttempted = false
        slot.smbFallbackAttempted = false
        slot.hlsDiscontinuityStallSeen = false
        slot.currentResolutionTier = null
        slot.doviProfile7Mode = slot.lastEngineConfig.doviProfile7Mode
        slot.stripHdr10PlusSei = false
    }
}

internal fun IptvPlayerPool.ext_hasActivePlayback(): Boolean = slots.values.any { slot ->
    val player = slot.player
    player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING &&
        player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE)
}
