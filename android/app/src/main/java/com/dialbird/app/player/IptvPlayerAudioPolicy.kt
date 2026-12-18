package com.dialbird.app.player

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.source.chunk.Chunk
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaSession
import com.dialbird.app.R
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SavedRecordingDataSourceFactory
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.suyashbelekar.exoplayerhdrutils.exoplayer.source.HdrCompatMediaSourceFactory
import com.suyashbelekar.exoplayerhdrutils.video.transformers.TransformStrategy
import io.github.peerless2012.ass.media.AssHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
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
import com.dialbird.app.player.IptvPlayerPool.Companion.STANDARD_RATES
import com.dialbird.app.player.IptvPlayerPool.Companion.alignTrueHdMatBufferSizeBytes
import com.dialbird.app.player.IptvPlayerPool.Companion.applyDeviceMediaFormatQuirks
import com.dialbird.app.player.IptvPlayerPool.Companion.buildAudioOffloadPreferences
import com.dialbird.app.player.IptvPlayerPool.Companion.buildSlotAudioAttributes
import com.dialbird.app.player.IptvPlayerPool.Companion.cachedThermalStatus
import com.dialbird.app.player.IptvPlayerPool.Companion.classifyErrorCode
import com.dialbird.app.player.IptvPlayerPool.Companion.computeGuardedCodecMaxValues
import com.dialbird.app.player.IptvPlayerPool.Companion.computeLoudnessEnhancerGainMb
import com.dialbird.app.player.IptvPlayerPool.Companion.createLocalFileDataSourceFactory
import com.dialbird.app.player.IptvPlayerPool.Companion.detectHdrFormat
import com.dialbird.app.player.IptvPlayerPool.Companion.doviTransformStrategyFor
import com.dialbird.app.player.IptvPlayerPool.Companion.extractAudioObjectFormat
import com.dialbird.app.player.IptvPlayerPool.Companion.extractDolbyVisionProfile
import com.dialbird.app.player.IptvPlayerPool.Companion.extractHttpStatusCode
import com.dialbird.app.player.IptvPlayerPool.Companion.formatDecoderModeLabel
import com.dialbird.app.player.IptvPlayerPool.Companion.hasHdr10PlusMetadata
import com.dialbird.app.player.IptvPlayerPool.Companion.hasTunnelingIncompatibleAudioProcessing
import com.dialbird.app.player.IptvPlayerPool.Companion.isAudioDecoderError
import com.dialbird.app.player.IptvPlayerPool.Companion.isCodecResourceExhausted
import com.dialbird.app.player.IptvPlayerPool.Companion.isDecoderFailure
import com.dialbird.app.player.IptvPlayerPool.Companion.isMedia3PinnedForCodecStepDown
import com.dialbird.app.player.IptvPlayerPool.Companion.isSmbIoError
import com.dialbird.app.player.IptvPlayerPool.Companion.isSoftwareCodec
import com.dialbird.app.player.IptvPlayerPool.Companion.isTvDevice
import com.dialbird.app.player.IptvPlayerPool.Companion.isUnrecognizedFormatError
import com.dialbird.app.player.IptvPlayerPool.Companion.nextResolutionStepDownTier
import com.dialbird.app.player.IptvPlayerPool.Companion.planBlackScreenWatchdogAction
import com.dialbird.app.player.IptvPlayerPool.Companion.queryPrimaryDisplayMaxSizeAndFps
import com.dialbird.app.player.IptvPlayerPool.Companion.registerActivePool
import com.dialbird.app.player.IptvPlayerPool.Companion.resolveCodecStepDownResumePositionMs
import com.dialbird.app.player.IptvPlayerPool.Companion.shouldEnableTunneling
import com.dialbird.app.player.IptvPlayerPool.Companion.shouldRouteFormatToLibMpv
import com.dialbird.app.player.IptvPlayerPool.Companion.snapStandardRefreshRate
import com.dialbird.app.player.IptvPlayerPool.ManagedSlot
import com.dialbird.app.player.IptvPlayerPool.MultiViewLayoutSnapshot
import com.dialbird.app.player.IptvPlayerPool.VideoResolutionTier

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
    for (slotIndex in slots.keys.toList()) {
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
        )
        rebuilt.audioPipelineSignature = computeAudioPipelineSignature(
            isMultiView = false,
            preferExtensionAudio = rebuilt.requestedPreferExtensionAudio,
            config = savedConfig,
            btActive = latestBluetoothAudioActive,
            bitstreamForceFailed = false,
        )
        applyTrackSelectionSnapshot(rebuilt, savedTrackSnapshot)
        applyLiveSettings(slotIndex, savedConfig, savedAspect)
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
        slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
            .setAudioOffloadPreferences(prefs)
            .build()
    }
}

/**
 * `P0-08` & `PL-P1-6`: Releases unused Multi-View slots (such as slots 2–3 during `1+3 -> PiP`)
 * on the Main looper, immediately freeing stream capacity leases and staggering secondary
 * `ExoPlayer.release()` calls across frames to avoid simultaneous ION/EGL memory spikes.
 */

internal fun IptvPlayerPool.ext_setAudioGainPercent(slotIndex: Int, percent: Int) {
    val clamped = PlaybackConstants.clampAudioGainPercent(percent)
    slotAudioGainPercentMap.getOrPut(slotIndex) { AtomicInteger(PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) }.set(clamped)
    val slot = slots[slotIndex] ?: return
    val prevGain = slot.audioGainPercent
    slot.audioGainPercent = clamped
    val crossingPcmBoundary = !slot.isMultiViewMode &&
        slot.bitstreamPassthroughActive &&
        prevGain <= PlaybackConstants.MIN_AUDIO_GAIN_PERCENT &&
        clamped > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
    if (crossingPcmBoundary && slot.lastPlaybackRequest != null) {
        renegotiateSlotInPlaceForAudioChange(slotIndex, slot.lastEngineConfig.copy(audioGainPercent = clamped))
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

internal fun IptvPlayerPool.ext_computeAudioPipelineSignature(
    isMultiView: Boolean,
    preferExtensionAudio: Boolean,
    config: PlayerEngineConfig,
    btActive: Boolean,
    bitstreamForceFailed: Boolean,
): String {
    val tvDevice = isTvDevice(context)
    val skipDownmixForSpatializer = !isMultiView &&
        config.stereoDownmix &&
        DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, tvDevice)
    val plan = DialbirdAudioSinkWrapper.resolveAudioRoutingPlan(
        config = config,
        isMultiView = isMultiView,
        preferExtensionAudio = preferExtensionAudio,
        supportsJellyfinFfmpegAudio = supportsJellyfinFfmpegAudio,
        bitstreamForceFailed = bitstreamForceFailed,
        bluetoothAudioActive = btActive,
        skipDownmixForSpatializer = skipDownmixForSpatializer,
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

