package com.dialbird.app.player

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pool of Media3 [androidx.media3.exoplayer.ExoPlayer] slots supporting single-view (live/VOD/DRM/SMB/HDR/ASS) and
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
import com.dialbird.app.player.IptvPlayerPool.Companion.buildAudioOffloadPreferences
import com.dialbird.app.player.IptvPlayerPool.Companion.computeLoudnessEnhancerGainMb
import com.dialbird.app.player.IptvPlayerPool.Companion.isTvDevice
import com.dialbird.app.player.IptvPlayerPool.Companion.registerActivePool
import com.dialbird.app.player.IptvPlayerPool.ManagedSlot

/**
 * Phase 2 (`R3`): Audio capabilities receiver, hotplug renegotiation, offload refresh,
 * loudness enhancer, and audio pipeline signatures extracted from [IptvPlayerPool].
 */

internal fun IptvPlayerPool.ext_ensureAudioCapabilitiesReceiver() {
    poolReleased = false
    registerActivePool(this)
    if (audioReceiverRegistered) return
    val register = Runnable {
        pendingAudioReceiverRunnable = null
        if (audioReceiverRegistered || poolReleased) return@Runnable
        runCatching {
            val receiver = AudioCapabilitiesReceiver(
                appContext,
                { caps ->
                    DialbirdAudioCapabilities.invalidateDirectAudioProbeCache()
                    DialbirdAudioCapabilities.prewarmDirectAudioCapabilitiesAsync(appContext, mediaAudioAttributes)
                    DeviceMediaCapabilities.invalidateDynamicCache()
                    val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(appContext, mediaAudioAttributes)
                    val newSig = DeviceMediaCapabilities.buildAudioCapabilitiesSignature(
                        caps = caps,
                        maxChannels = caps.maxChannelCount,
                        bluetoothAudioActive = btActive,
                    )
                    if (newSig != latestAudioCapabilitiesSig || btActive != latestBluetoothAudioActive) {
                        scheduleAudioHotplugRenegotiation(newSig, btActive)
                    } else {
                        cancelPendingAudioHotplug()
                    }
                },
                mediaAudioAttributes,
                null,
            )
            val initialCaps = receiver.register()
            val initialBt = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
            latestBluetoothAudioActive = initialBt
            latestAudioCapabilitiesSig = DeviceMediaCapabilities.buildAudioCapabilitiesSignature(
                caps = initialCaps,
                maxChannels = initialCaps.maxChannelCount,
                bluetoothAudioActive = initialBt,
            )
            audioCapabilitiesReceiver = receiver
            audioReceiverRegistered = true
        }
        runCatching {
            val am = context.applicationContext.getSystemService(AudioManager::class.java)
            if (am != null && audioDeviceCallback == null) {
                val cb = object : AudioDeviceCallback() {
                    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                        onAudioDeviceTopologyChanged()
                    }

                    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                        onAudioDeviceTopologyChanged()
                    }
                }
                am.registerAudioDeviceCallback(cb, mainHandler)
                audioDeviceCallback = cb
            }
        }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
        register.run()
    } else {
        pendingAudioReceiverRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioReceiverRunnable = register
        mainHandler.post(register)
    }
}

internal fun IptvPlayerPool.ext_cancelPendingAudioHotplug() {
    pendingAudioHotplugRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingAudioHotplugRunnable = null
}

internal fun IptvPlayerPool.ext_onAudioDeviceTopologyChanged() {
    if (poolReleased) return
    DialbirdAudioCapabilities.invalidateDirectAudioProbeCache()
    DialbirdAudioCapabilities.prewarmDirectAudioCapabilitiesAsync(appContext, mediaAudioAttributes)
    DeviceMediaCapabilities.invalidateDynamicCache()
    val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
    val caps = runCatching { AudioCapabilities.getCapabilities(context, mediaAudioAttributes, null) }
        .getOrElse { AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES }
    val newSig = DeviceMediaCapabilities.buildAudioCapabilitiesSignature(
        caps = caps,
        maxChannels = caps.maxChannelCount,
        bluetoothAudioActive = btActive,
    )
    if (newSig != latestAudioCapabilitiesSig || btActive != latestBluetoothAudioActive) {
        scheduleAudioHotplugRenegotiation(newSig, btActive)
    } else {
        cancelPendingAudioHotplug()
    }
}

internal fun IptvPlayerPool.ext_scheduleAudioHotplugRenegotiation(newSig: Int, btActive: Boolean) {
    pendingAudioHotplugRunnable?.let { mainHandler.removeCallbacks(it) }
    val applyUpdate = Runnable {
        pendingAudioHotplugRunnable = null
        if (poolReleased) return@Runnable
        val changed = newSig != latestAudioCapabilitiesSig || btActive != latestBluetoothAudioActive
        latestAudioCapabilitiesSig = newSig
        latestBluetoothAudioActive = btActive
        if (changed) {
            renegotiateActiveSlotsOnAudioHotplug()
        }
    }
    pendingAudioHotplugRunnable = applyUpdate
    mainHandler.postDelayed(applyUpdate, 320L)
}

internal fun IptvPlayerPool.ext_resolveHotplugOrRebuildResumePositionMs(slot: ManagedSlot): Long {
    if (slot.isLiveStream) return C.TIME_UNSET
    val playerPos = slot.player.currentPosition.coerceAtLeast(0L)
    if (playerPos > 0L) return playerPos
    val trackedPos = slot.lastPositionMs
    if (trackedPos > 0L && trackedPos != C.TIME_UNSET) return trackedPos
    val initialStartPos = slot.lastStartPositionMs
    if (initialStartPos > 0L && initialStartPos != C.TIME_UNSET) return initialStartPos
    return 0L
}

internal fun IptvPlayerPool.ext_renegotiateActiveSlotsOnAudioHotplug() {
    if (poolReleased || slots.isEmpty()) return
    for (slotIndex in ArrayList(slots.keys)) {
        val slot = slots[slotIndex] ?: continue
        if (slot.released || slot.isMultiViewMode) continue
        val savedReq = slot.lastPlaybackRequest ?: continue
        val state = slot.player.playbackState
        if ((state == Player.STATE_IDLE && slot.portalJob?.isActive != true) || state == Player.STATE_ENDED) continue
        slotBitstreamForceFailed.remove(slotIndex)
        slotTunnelingFailed.remove(slotIndex)
        val resumePosMs = resolveHotplugOrRebuildResumePositionMs(slot)
        val wasPlayWhenReady = slot.player.playWhenReady
        // M125: Snapshot non-live playback speed across structural hotplug rebuilds.
        val savedSpeed = slot.player.playbackParameters.speed
        val savedConfig = slot.lastEngineConfig
        val enableSession = slot.lastEnableMediaSession
        val isLive = slot.isLiveStream
        val channelId = slot.currentChannelId
        val forcedFmt = slot.lastForcedFormat
        val isVodReplay = slot.lastIsVodReplay
        val subs = slot.lastSubtitleConfigurations
        val bypassCache = slot.lastBypassVodDiskCache
        val savedFallbackUrl = slot.fallbackHttpUrl
        val savedAspect = slot.lastAspectMode
        // M269: Snapshot live/VOD track overrides and selected audio/caption hints before release.
        val savedTrackSnapshot = captureTrackSelectionSnapshot(slot)
        val rebuilt = getOrCreateSlot(
            slotIndex = slotIndex,
            isMultiView = false,
            preferExtensionAudio = slot.requestedPreferExtensionAudio,
            enableMediaSession = enableSession,
            config = savedConfig,
            isLiveContent = isLive,
            aspectMode = savedAspect,
        )
        applyTrackSelectionSnapshot(rebuilt, savedTrackSnapshot)
        playStream(
            slot = rebuilt,
            channelId = channelId,
            request = savedReq,
            isLive = isLive,
            forcedFormat = forcedFmt,
            playWhenReady = wasPlayWhenReady,
            startPositionMs = resumePosMs,
            isVodReplay = isVodReplay,
            subtitleConfigurations = subs,
            subtitlesDisabled = slot.subtitlesDisabled,
            bypassVodDiskCache = bypassCache,
            preserveTrackOverrides = true,
            fallbackHttpUrl = savedFallbackUrl,
        )
        if (!isLive && savedSpeed != 1f) {
            setPlaybackSpeed(slotIndex, savedSpeed)
        }
    }
}

internal fun IptvPlayerPool.ext_refreshAudioOffloadForAllSlots() {
    for (slot in slots.values) {
        if (slot.released) continue
        val prefs = buildAudioOffloadPreferences(
            isBackgroundAudioOnly = isBackgroundAudioOnly,
            isMultiView = slot.isMultiViewMode,
            config = slot.lastEngineConfig,
            bitstreamPassthroughActive = slot.bitstreamPassthroughActive,
        )
        val builder = slot.trackSelector.buildUponParameters().setAudioOffloadPreferences(prefs)
        if (slot.isMultiViewMode) {
            val disabled = gridAudioSelectorChange(slot, slot.player.currentTracks)
            if (disabled != null) builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, disabled)
        }
        slot.trackSelector.parameters = builder.build()
    }
}

/**
 * `P0-08` & `PL-P1-6`: Releases unused Multi-View slots (such as slots 2–3 during `1+3 -> PiP`)
 * on the Main looper, immediately freeing stream capacity leases and staggering secondary
 * `ExoPlayer.release()` calls across frames to avoid simultaneous ION/EGL memory spikes.
 */

internal fun gainCrossesPcmBoundary(previous: Int, next: Int, loudness: BroadcastLoudnessMode, multiView: Boolean): Boolean =
    !multiView && loudness == BroadcastLoudnessMode.OFF &&
        ((previous > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) != (next > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT))

internal fun IptvPlayerPool.ext_setAudioGainPercent(slotIndex: Int, percent: Int) {
    val clamped = PlaybackConstants.clampAudioGainPercent(percent)
    slotAudioGainPercentMap.getOrPut(slotIndex) { AtomicInteger(PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) }.set(clamped)
    val slot = slots[slotIndex] ?: return
    val prevGain = slot.audioGainPercent
    slot.audioGainPercent = clamped
    slot.lastEngineConfig = slot.lastEngineConfig.copy(audioGainPercent = clamped)
    val crossingPcmBoundary = gainCrossesPcmBoundary(
        prevGain, clamped, slot.lastEngineConfig.broadcastLoudnessMode, slot.isMultiViewMode,
    )
    if (crossingPcmBoundary && slot.lastPlaybackRequest != null) {
        renegotiateSlotInPlaceForAudioChange(slotIndex, slot.lastEngineConfig)
        return
    }
    applyLoudnessEnhancerForSlot(slot, slot.player.audioSessionId)
    notifySlotUpdated(slotIndex)
}

internal fun IptvPlayerPool.ext_releaseLoudnessEnhancer(slot: ManagedSlot) {
    slot.loudnessEnhancer?.let { enhancer ->
        runCatching { enhancer.enabled = false }
        runCatching { enhancer.release() }
    }
    slot.loudnessEnhancer = null
    slot.loudnessAudioSessionId = C.AUDIO_SESSION_ID_UNSET
}

internal fun IptvPlayerPool.ext_applyLoudnessEnhancerForSlot(slot: ManagedSlot, audioSessionId: Int) {
    if (slot.released || slot.isMultiViewMode) {
        releaseLoudnessEnhancer(slot)
        return
    }
    if (slot.loudnessProcessor?.isConfiguredAndReady() == true) {
        releaseLoudnessEnhancer(slot)
        return
    }
    if (audioSessionId == C.AUDIO_SESSION_ID_UNSET || audioSessionId == 0) {
        releaseLoudnessEnhancer(slot)
        return
    }
    val clamped = PlaybackConstants.clampAudioGainPercent(slot.audioGainPercent)
    if (clamped <= PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) {
        releaseLoudnessEnhancer(slot)
        return
    }
    val gainMb = computeLoudnessEnhancerGainMb(clamped)
    if (slot.loudnessEnhancer != null && slot.loudnessAudioSessionId != audioSessionId) {
        releaseLoudnessEnhancer(slot)
    }
    val existing = slot.loudnessEnhancer
    if (existing != null) {
        runCatching {
            existing.setTargetGain(gainMb)
            existing.enabled = true
        }.onFailure {
            releaseLoudnessEnhancer(slot)
        }
        return
    }
    runCatching {
        LoudnessEnhancer(audioSessionId).apply {
            setTargetGain(gainMb)
            enabled = true
        }
    }.onSuccess { enhancer ->
        slot.loudnessEnhancer = enhancer
        slot.loudnessAudioSessionId = audioSessionId
    }.onFailure {
        slot.loudnessEnhancer = null
        slot.loudnessAudioSessionId = C.AUDIO_SESSION_ID_UNSET
    }
}

/** Updates subtitle timing offset in ms; negative offsets advance TextRenderer reads so earlier captions work (UI-P1-11). */

internal fun IptvPlayerPool.ext_buildAudioSettingKey(config: PlayerEngineConfig): String = buildString {
    append(config.audioOutputMode.name).append('|')
    append(config.forceTrueHdPassthrough).append('|')
    append(config.plexAudioPassthroughCodecs.sortedBy { it.ordinal }.joinToString(",") { it.name })
}

internal fun IptvPlayerPool.ext_buildEffectiveAudioCapabilities(
    config: PlayerEngineConfig,
    isMultiView: Boolean,
    bitstreamForceFailed: Boolean,
    btActive: Boolean? = null,
): AudioCapabilities {
    val forceLocalPcmForDsp = !isMultiView &&
        (config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
            config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT)
    return DialbirdAudioCapabilities.buildEffectiveAudioCapabilities(
        context = context,
        config = config,
        bitstreamForceFailed = bitstreamForceFailed,
        audioAttributes = mediaAudioAttributes,
        forceLocalPcmForDsp = forceLocalPcmForDsp || isMultiView,
        bluetoothAudioActiveOverride = btActive,
    )
}

internal fun IptvPlayerPool.ext_hasPassthroughCaps(
    config: PlayerEngineConfig,
    isMultiView: Boolean,
    bitstreamForceFailed: Boolean,
    btActive: Boolean? = null,
): Boolean = DialbirdAudioCapabilities.supportsAnyEncodedBitstream(
    ext_buildEffectiveAudioCapabilities(
        config = config,
        isMultiView = isMultiView,
        bitstreamForceFailed = bitstreamForceFailed,
        btActive = btActive,
    ),
)

internal fun IptvPlayerPool.ext_computeAudioPipelineSignature(
    isMultiView: Boolean,
    preferExtensionAudio: Boolean,
    config: PlayerEngineConfig,
    btActive: Boolean,
    bitstreamForceFailed: Boolean,
    precomputedHasPassthroughCaps: Boolean? = null,
    precomputedSkipDownmixForSpatializer: Boolean? = null,
): String {
    val skipDownmixForSpatializer = precomputedSkipDownmixForSpatializer ?: run {
        val tvDevice = isTvDevice(context)
        !isMultiView &&
            config.stereoDownmix &&
            DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, tvDevice)
    }
    val hasPassthroughCaps = precomputedHasPassthroughCaps ?: ext_hasPassthroughCaps(
        config = config,
        isMultiView = isMultiView,
        bitstreamForceFailed = bitstreamForceFailed,
        btActive = btActive,
    )
    val plan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
        config = config,
        isMultiView = isMultiView,
        preferExtensionAudio = preferExtensionAudio,
        supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
        bitstreamForceFailed = bitstreamForceFailed,
        bluetoothAudioActive = btActive,
        skipDownmixForSpatializer = skipDownmixForSpatializer,
        hasPassthroughCapabilities = hasPassthroughCaps,
    )
    return buildString {
        append(buildAudioSettingKey(config)).append('|')
        append(plan.poolDownmix).append('|')
        append(plan.skipDownmixForSpatializer).append('|')
        append(plan.effectiveExtAudio).append('|')
        append(plan.loudnessProcessorInstalled).append('|')
        append(plan.bitstreamPassthroughActive).append('|')
        append(bitstreamForceFailed).append('|')
        append(btActive).append('|')
        append(latestAudioCapabilitiesSig)
    }
}

