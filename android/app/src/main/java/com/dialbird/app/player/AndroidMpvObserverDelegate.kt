package com.dialbird.app.player

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.R
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy.ProxyFailureKind
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.AndroidMpvPlaybackEngine.SmoothnessEscalation
import com.dialbird.app.player.AndroidMpvPlaybackEngine.VideoOutputSample
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotErrorEvent
import com.dialbird.app.player.api.SlotPlaybackConfig
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.StreamCapacity
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.roundToInt

// The bundled mpv does not advertise video-pts. Only use it on engines that explicitly
// provide it; playback-time can advance on audio alone and is not a video output signal.
internal fun advertisesVideoPts(properties: String?): Boolean =
    properties?.splitToSequence(',', '\n')?.any { it.trim() == "video-pts" } == true

/**
 * Manages `MPVLib` event/log observers, property observation wiring, audio/video output stall
 * sampling, first-frame latching, and smoothness fallback telemetry for [AndroidMpvPlaybackEngine].
 */
@OptIn(UnstableApi::class)
internal class AndroidMpvObserverDelegate(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val stateLock: Any,
    private val slotHolders: LinkedHashMap<Int, AndroidMpvSlotHolder>,
    private val lifecycleCoordinator: SlotLifecycleCoordinator,
    private val listeners: CopyOnWriteArrayList<PlaybackEngineListener>,
    private val audioDelegate: AndroidMpvAudioDelegate,
    private val subtitleDelegate: AndroidMpvSubtitleDelegate,
    private val seekAndRangeTracker: AndroidMpvPlaybackEngine.AndroidMpvSeekAndRangeTracker,
    private val isBackgroundAudioOnly: () -> Boolean,
    private val runOnMain: (() -> Unit) -> Unit,
    private val publishSlotState: (AndroidMpvSlotHolder) -> Unit,
    private val releaseDohSession: (AndroidMpvSlotHolder) -> MpvDohRouter.Session?,
    private val revokeSmbLoopbackRoute: (String?) -> Unit,
    private val failActiveHolder: (AndroidMpvSlotHolder, PlaybackErrorCode, String, Boolean) -> Unit,
    private val reopenSlot: suspend (Int, ResolvedPlaybackRequest, SlotPlaybackConfig) -> Unit,
) {
    fun attachMpvObservers(holder: AndroidMpvSlotHolder, observeProperties: Boolean = true) {
        val logObserver = object : MPVLib.LogObserver {
            override fun logMessage(prefix: String, level: Int, text: String) {
                if (holder.isDisposedOrDestroying() || (holder.reusedHandle && !holder.loadfileSubmitted)) return
                MpvOptionsBuilder.parseHttpStatusFromMpvLog(text)?.let { code ->
                    holder.lastObservedHttpStatus = code
                }
                MpvStreamSecurity.parseTlsErrorFromMpvLog(prefix, level, text)?.let { tlsErr ->
                    holder.lastObservedTlsError = tlsErr
                }
                if (MpvOptionsBuilder.isAudioOutputInitFailure(prefix, level, text)) {
                    val failedAttempt = holder.audioFallbackGate.currentAttempt()
                    runOnMain {
                        if (!holder.isDisposedOrDestroying()) {
                            audioDelegate.triggerAudioStageFallback(holder, failedAttempt)
                        }
                    }
                }
            }
        }
        val eventObserver = object : MPVLib.EventObserver {
            override fun eventProperty(property: String) = Unit

            override fun eventProperty(property: String, value: Long) {
                if (holder.isDisposedOrDestroying() || holder.awaitingStartFile) return
                when (property) {
                    "video-params/w", "video-params/h" -> runOnMain {
                        if (!holder.isDisposedOrDestroying()) subtitleDelegate.refreshVideoMetricsAsync(holder)
                    }
                    "track-list/count" -> runOnMain {
                        if (!holder.isDisposedOrDestroying()) {
                            subtitleDelegate.refreshTracksAsync(holder, notifyListeners = true)
                        }
                    }
                    "audio-params/channel-count" -> {
                        holder.cachedAudioChannels = value.toInt().coerceAtLeast(0)
                    }
                    "audio-params/samplerate" -> {
                        holder.cachedAudioSampleRateHz = value.toInt().coerceAtLeast(0)
                    }
                    "frame-drop-count" -> {
                        holder.cachedFrameDropCount = value.toInt().coerceAtLeast(0)
                        holder.cachedDroppedFrames = holder.cachedFrameDropCount + holder.cachedDecoderFrameDropCount
                    }
                    "decoder-frame-drop-count" -> {
                        holder.cachedDecoderFrameDropCount = value.toInt().coerceAtLeast(0)
                        holder.cachedDroppedFrames = holder.cachedFrameDropCount + holder.cachedDecoderFrameDropCount
                    }
                }
            }

            override fun eventProperty(property: String, value: Double) {
                if (holder.isDisposedOrDestroying() || holder.awaitingStartFile) return
                when (property) {
                    "time-pos" -> if (value.isFinite() && value >= 0.0) {
                        val completed = seekAndRangeTracker.onTimePosSample(holder, value)
                        holder.lastKnownPositionMs = seekAndRangeTracker.confirmedPositionMs(holder)
                        holder.lastKnownTimePosSec = seekAndRangeTracker.confirmedTimePosSec(holder)
                        if (completed != null) {
                            runOnMain {
                                if (!holder.isDisposedOrDestroying()) {
                                    listeners.forEach { it.onSeekCompleted(holder.slotId, completed.confirmedPositionMs) }
                                }
                            }
                        }
                    }
                    "duration" -> if (value.isFinite() && value > 0.0) {
                        holder.lastKnownDurationMs = (value * 1000.0).toLong()
                    }
                    "demuxer-cache-duration" -> if (value.isFinite() && value >= 0.0) {
                        holder.lastKnownBufferSec = value
                    }
                    "demuxer-cache-time" -> if (value.isFinite() && value >= 0.0) {
                        holder.lastKnownCacheEndSec = value
                    }
                    "video-bitrate" -> if (value.isFinite() && value > 0.0) {
                        holder.cachedVideoBitrateKbps = (value / 1000.0).roundToInt()
                    }
                    "estimated-vf-fps" -> {
                        if (value.isFinite() && value > 0.0 && abs(value - holder.lastObservedVfFps) >= 0.25) {
                            holder.lastObservedVfFps = value
                            runOnMain {
                                if (!holder.isDisposedOrDestroying()) subtitleDelegate.refreshVideoMetricsAsync(holder)
                            }
                        }
                    }
                }
            }

            override fun eventProperty(property: String, value: Boolean) {
                if (holder.isDisposedOrDestroying() || holder.awaitingStartFile) return
                when (property) {
                    "pause" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        val hasPendingResumeSeek = !holder.isLive &&
                            holder.pendingSeekMs > 0L &&
                            holder.pendingSeekMs != C.TIME_UNSET &&
                            holder.pendingSeekMs != PlaybackConstants.TIME_UNSET
                        if (!holder.hasMediaItem || hasPendingResumeSeek) return@runOnMain
                        if (value) holder.interruptOutputObservation()
                        val wantPlay = !value
                        holder.playWhenReady = wantPlay
                        holder.isPlaying = wantPlay && !holder.isBuffering && holder.hasMediaItem
                        if (holder.isPlaying) {
                            startTelemetryJob(holder)
                        } else {
                            holder.telemetryJob?.cancel()
                            holder.telemetryJob = null
                            holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                        }
                        audioDelegate.updateAudioFocusForActiveHolders()
                        publishSlotState(holder)
                        listeners.forEach {
                            it.onPlayWhenReadyChanged(holder.slotId, wantPlay)
                            it.onPlaybackActivityChanged()
                        }
                    }
                    "paused-for-cache" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        if (value) holder.interruptOutputObservation()
                        val wasBuffering = holder.isBuffering
                        if (value && !wasBuffering && holder.firstFrameRendered) {
                            holder.rebufferCount++
                        }
                        holder.isBuffering = value
                        holder.isPlaying = holder.playWhenReady && !value && holder.hasMediaItem
                        holder.status = when {
                            value -> SlotPlaybackStatus.BUFFERING
                            holder.hasMediaItem -> SlotPlaybackStatus.READY
                            else -> holder.status
                        }
                        if (holder.isPlaying) {
                            startTelemetryJob(holder)
                        } else if (value) {
                            holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
                        }
                        publishSlotState(holder)
                        listeners.forEach { it.onPlaybackStatusChanged(holder.slotId, holder.status) }
                    }
                    "seekable" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        holder.isSeekable = value
                        publishSlotState(holder)
                        listeners.forEach { it.onSeekableChanged(holder.slotId, value) }
                    }
                    "video-frame-info/interlaced", "video-params/interlaced" -> runOnMain {
                        if (holder.isDisposedOrDestroying()) return@runOnMain
                        if (value && !holder.streamInterlaced) {
                            holder.streamInterlaced = value
                            subtitleDelegate.applyVideoFiltersNativeAsync(holder)
                        }
                    }
                    "eof-reached" -> {
                        holder.eofReached = value
                    }
                }
            }

            override fun eventProperty(property: String, value: String) {
                if (holder.isDisposedOrDestroying() || holder.awaitingStartFile) return
                when (property) {
                    "video-codec" -> {
                        val codec = value.substringBefore(' ').trim()
                        if (codec.isNotEmpty()) holder.cachedVideoCodec = codec
                    }
                    "video-format" -> {
                        if (holder.cachedVideoCodec.isBlank()) {
                            holder.cachedVideoCodec = value.trim()
                        }
                    }
                    "audio-codec-name" -> holder.cachedAudioCodec = value.trim()
                    "audio-codec" -> holder.cachedAudioCodecFull = value.trim()
                    "hwdec-current" -> holder.cachedHwdecCurrent = value.trim()
                    "media-title" -> holder.cachedMediaTitle = value
                }
            }

            override fun event(eventId: Int) {
                // Capture on the native event thread, before either the UI hop or the position read.
                val observedSeekSeq = if (eventId == MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART) {
                    seekAndRangeTracker.dispatchedSeekSeq(holder)
                } else 0L
                runOnMain {
                    handleMpvEventOnMain(holder, eventId, observedSeekSeq)
                }
            }
        }
        holder.logObserver = logObserver
        holder.eventObserver = eventObserver
        holder.nativeExecutor.submit {
            holder.mpv.addLogObserver(logObserver)
            holder.mpv.addObserver(eventObserver)
            if (observeProperties) {
                for ((prop, fmt) in OBSERVED_PROPERTIES) {
                    holder.mpv.observeProperty(prop, fmt)
                }
            }
        }
    }

    private fun handleMpvEventOnMain(holder: AndroidMpvSlotHolder, eventId: Int, observedSeekSeq: Long) {
        if (holder.isDisposedOrDestroying()) return
        if (eventId == MPVLib.MpvEvent.MPV_EVENT_START_FILE) {
            if (holder.reusedHandle && !holder.loadfileSubmitted) return
            holder.awaitingStartFile = false
        } else if (holder.awaitingStartFile && eventId != MPVLib.MpvEvent.MPV_EVENT_SHUTDOWN) {
            return
        }
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_START_FILE -> onStartFile(holder)
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> onFileLoaded(holder)
            MPVLib.MpvEvent.MPV_EVENT_VIDEO_RECONFIG -> subtitleDelegate.refreshVideoMetricsAsync(holder)
            MPVLib.MpvEvent.MPV_EVENT_AUDIO_RECONFIG -> {
                holder.audioOutput = null
                holder.outputEpoch++
                subtitleDelegate.refreshTracksAsync(holder, notifyListeners = true)
            }
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> onPlaybackRestart(holder, observedSeekSeq)
            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> onEndFile(holder)
            MPVLib.MpvEvent.MPV_EVENT_SHUTDOWN -> {
                holder.telemetryJob?.cancel()
                holder.telemetryJob = null
                holder.isPlaying = false
                holder.isBuffering = false
                holder.status = SlotPlaybackStatus.IDLE
                audioDelegate.updateAudioFocusForActiveHolders()
                publishSlotState(holder)
            }
        }
    }

    private fun onStartFile(holder: AndroidMpvSlotHolder) {
        holder.interruptOutputObservation()
        seekAndRangeTracker.resetForOpen(holder)
        holder.lastKnownPositionMs = 0L
        holder.lastKnownTimePosSec = Double.NaN
        holder.playbackRestarted = false
        holder.firstFrameRendered = false
        holder.lastFallbackFrameToken = null
        holder.eofReached = false
        holder.stoppingIntentionally = false
        holder.lastObservedHttpStatus = null
        holder.lastObservedTlsError = null
        holder.lastKnownDurationMs = 0L
        holder.lastKnownBufferSec = 0.0
        holder.lastObservedVfFps = 0.0
        holder.cachedVideoCodec = ""
        holder.cachedVideoBitrateKbps = 0
        holder.audioOnly = false
        holder.radioConfirmed = false
        holder.audioOutput = null
        holder.cachedAudioCodec = ""
        holder.cachedAudioCodecFull = ""
        holder.cachedAudioChannels = 0
        holder.cachedAudioSampleRateHz = 0
        holder.cachedDroppedFrames = 0
        holder.cachedFrameDropCount = 0
        holder.cachedDecoderFrameDropCount = 0
        holder.cachedHwdecCurrent = ""
        holder.cachedMediaTitle = ""
        holder.status = SlotPlaybackStatus.BUFFERING
        holder.isBuffering = true
        holder.isPlaying = false
        holder.errorCode = PlaybackErrorCode.NONE
        holder.errorMessage = null
        holder.smoothnessDetector.reset(nowMs = SystemClock.elapsedRealtime())
        publishSlotState(holder)
        listeners.forEach { it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.BUFFERING) }
    }

    private fun onFileLoaded(holder: AndroidMpvSlotHolder) {
        holder.hasMediaItem = true
        holder.isBuffering = false
        val wantPlayAfterLoad = holder.desiredPlayWhenReady
        holder.playWhenReady = wantPlayAfterLoad
        if (wantPlayAfterLoad) audioDelegate.resumeAudioRoute(holder)
        holder.isPlaying = wantPlayAfterLoad
        holder.status = SlotPlaybackStatus.READY
        holder.errorCode = PlaybackErrorCode.NONE
        holder.errorMessage = null
        val (afChain, effectiveVol) = audioDelegate.resolveAudioFiltersAndVolume(holder)
        val audioDelayMs = holder.audioDelayMs
        val captionOffsetMs = holder.captionOffsetMs
        val playbackSpeed = holder.playbackSpeed
        val extSubs = if (!holder.externalSubtitlesApplied) {
            holder.externalSubtitlesApplied = true
            holder.validatedExternalSubtitles
        } else {
            emptyList()
        }
        val picControls = holder.pictureControls.clamped()
        val pendingSeek = if (!holder.isLive && holder.pendingSeekMs > 0L &&
            holder.pendingSeekMs != C.TIME_UNSET &&
            holder.pendingSeekMs != PlaybackConstants.TIME_UNSET
        ) {
            holder.pendingSeekMs.also { holder.pendingSeekMs = PlaybackConstants.TIME_UNSET }
        } else {
            PlaybackConstants.TIME_UNSET
        }
        audioDelegate.updateAudioFocusForActiveHolders()
        val playWhenReady = holder.desiredPlayWhenReady
        holder.nativeExecutor.submit {
            runCatching { holder.mpv.setPropertyString("af", afChain) }
            runCatching { holder.mpv.setPropertyInt("volume", effectiveVol) }
            subtitleDelegate.applyPictureControlsOnNativeThread(holder.mpv, picControls)
            if (audioDelayMs != 0L) {
                runCatching { holder.mpv.setPropertyDouble("audio-delay", audioDelayMs / 1000.0) }
            }
            if (captionOffsetMs != 0L) {
                runCatching { holder.mpv.setPropertyDouble("sub-delay", captionOffsetMs / 1000.0) }
            }
            if (playbackSpeed != 1f) {
                runCatching { holder.mpv.setPropertyDouble("speed", playbackSpeed.toDouble()) }
            }
            subtitleDelegate.applyExternalSubtitlesOnNativeThread(holder, extSubs)
            if (pendingSeek > 0L && pendingSeek != PlaybackConstants.TIME_UNSET) {
                val targetSec = SharedMpvOptions.formatSecondsMillis(pendingSeek)
                runCatching { holder.mpv.command(arrayOf("seek", targetSec, "absolute+exact")) }
            }
            val shouldPause = !playWhenReady || ((!holder.isMultiView || holder.volumeFactor > 0f) && !audioDelegate.hasAudioFocus)
            runCatching { holder.mpv.setPropertyBoolean("pause", shouldPause) }
            subtitleDelegate.refreshCachedMpvDiagnosticsProperties(holder)
            val metrics = subtitleDelegate.readVideoMetricsNative(holder)
            val parsedTracks = subtitleDelegate.parseTracksFromMpvNative(holder.mpv, metrics?.aspect ?: holder.displayAspectRatio)
            val seekable = runCatching { holder.mpv.getPropertyBoolean("seekable") }.getOrNull()
            val cacheStateJson = if (holder.isLive || seekable == true) {
                runCatching { holder.mpv.getPropertyString("demuxer-cache-state") }.getOrNull()
            } else {
                null
            }
            runOnMain {
                if (holder.isDisposedOrDestroying()) return@runOnMain
                if (parsedTracks != null) {
                    subtitleDelegate.applyParsedTracksToHolder(holder, parsedTracks)
                }
                if (seekable != null) {
                    holder.isSeekable = seekable
                }
                if (cacheStateJson != null) {
                    seekAndRangeTracker.updateSeekableRange(
                        holder = holder,
                        cacheStateJson = cacheStateJson,
                        currentTimeSec = holder.lastKnownTimePosSec.takeIf { it.isFinite() },
                    )
                }
                if (metrics == null || !subtitleDelegate.applyVideoMetricsAndNotify(holder, metrics)) {
                    publishSlotState(holder)
                }
                if (holder.isPlaying) {
                    startTelemetryJob(holder)
                }
                listeners.forEach {
                    it.onPlayWhenReadyChanged(holder.slotId, holder.playWhenReady)
                    it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.READY)
                    it.onTracksChanged(holder.slotId)
                    it.onPlaybackActivityChanged()
                }
            }
        }
    }

    private fun onPlaybackRestart(holder: AndroidMpvSlotHolder, observedSeekSeq: Long) {
        holder.interruptOutputObservation()
        holder.playbackRestarted = true
        holder.isBuffering = false
        holder.isPlaying = holder.playWhenReady && holder.hasMediaItem
        if (holder.hasMediaItem) {
            holder.status = SlotPlaybackStatus.READY
        }
        if (holder.isPlaying) {
            startTelemetryJob(holder)
        }
        audioDelegate.updateAudioFocusForActiveHolders()
        publishSlotState(holder)
        holder.nativeExecutor.submit {
            val metrics = subtitleDelegate.readVideoMetricsNative(holder)
            val liveTimePosSec = runCatching { holder.mpv.getPropertyDouble("time-pos") }.getOrNull()
            val cacheStateJson = if (holder.isLive || holder.isSeekable) {
                runCatching { holder.mpv.getPropertyString("demuxer-cache-state") }.getOrNull()
            } else {
                null
            }
            runOnMain {
                if (holder.isDisposedOrDestroying()) return@runOnMain
                val completed = seekAndRangeTracker.onPlaybackRestart(holder, liveTimePosSec, observedSeekSeq)
                holder.lastKnownPositionMs = seekAndRangeTracker.confirmedPositionMs(holder)
                holder.lastKnownTimePosSec = seekAndRangeTracker.confirmedTimePosSec(holder)
                if (cacheStateJson != null) {
                    seekAndRangeTracker.updateSeekableRange(
                        holder = holder,
                        cacheStateJson = cacheStateJson,
                        currentTimeSec = holder.lastKnownTimePosSec.takeIf { it.isFinite() },
                    )
                }
                if (metrics != null) {
                    subtitleDelegate.applyVideoMetricsAndNotify(holder, metrics)
                }
                if (completed != null) {
                    listeners.forEach { it.onSeekCompleted(holder.slotId, completed.confirmedPositionMs) }
                }
                listeners.forEach {
                    it.onPlaybackStatusChanged(holder.slotId, holder.status)
                    it.onPlaybackActivityChanged()
                }
            }
        }
    }

    private fun onEndFile(holder: AndroidMpvSlotHolder) {
        holder.telemetryJob?.cancel()
        holder.telemetryJob = null
        val confirmedPosMs = seekAndRangeTracker.confirmedPositionMs(holder)
        seekAndRangeTracker.clearPendingAndRange(holder)
        if (holder.stoppingIntentionally) {
            holder.isPlaying = false
            holder.isBuffering = false
            holder.status = SlotPlaybackStatus.IDLE
            audioDelegate.updateAudioFocusForActiveHolders()
            publishSlotState(holder)
            listeners.forEach { it.onPlaybackActivityChanged() }
            return
        }
        val endedCleanly = holder.eofReached || (
            !holder.isLive &&
                holder.hasMediaItem &&
                holder.lastKnownDurationMs > 0L &&
                confirmedPosMs >= (holder.lastKnownDurationMs - 3_000L)
            )
        if (endedCleanly) {
            holder.isPlaying = false
            holder.isBuffering = false
            holder.status = SlotPlaybackStatus.ENDED
            holder.providerDrain.begin()
            StreamCapacity.device.release(holder)
            val routedSession = releaseDohSession(holder)
            holder.activeSmbProxyUrl?.let { proxyUrl ->
                holder.activeSmbProxyUrl = null
                revokeSmbLoopbackRoute(proxyUrl)
            }
            holder.providerDrain.stopRouted(holder.nativeExecutor, routedSession) {}
            audioDelegate.updateAudioFocusForActiveHolders()
            publishSlotState(holder)
            listeners.forEach {
                it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.ENDED)
                it.onStreamEnded(holder.slotId)
                it.onPlaybackActivityChanged()
            }
            return
        }
        val fallbackReq = holder.pendingSmbFallbackRequest
        val fallbackCfg = holder.pendingSmbFallbackConfig
        if (holder.activeSmbProxyUrl != null &&
            !holder.smbFallbackAttempted &&
            fallbackReq != null &&
            fallbackCfg != null &&
            isCurrentOutput(holder)
        ) {
            holder.smbFallbackAttempted = true
            holder.pendingSmbFallbackRequest = null
            holder.pendingSmbFallbackConfig = null
            holder.stoppingIntentionally = true
            holder.structuralReuseKey = null
            val staleProxy = holder.activeSmbProxyUrl
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(staleProxy)
            val resumePos = if (!holder.isLive) {
                confirmedPosMs.takeIf { it > 0L } ?: holder.pendingSmbFallbackResumePosMs
            } else {
                PlaybackConstants.TIME_UNSET
            }
            val nextCfg = fallbackCfg.copy(
                startPositionMs = resumePos.takeIf { it > 0L && it != PlaybackConstants.TIME_UNSET },
                playWhenReady = holder.desiredPlayWhenReady,
            )
            val targetSlotId = holder.slotId
            scope.launch {
                val stillOwner = synchronized(stateLock) { slotHolders[targetSlotId] === holder }
                if (stillOwner && !holder.released) {
                    reopenSlot(targetSlotId, fallbackReq, nextCfg)
                }
            }
            return
        }
        holder.isPlaying = false
        holder.isBuffering = false
        holder.status = SlotPlaybackStatus.ERROR
        val session = holder.dohSession
        val failure = session?.lastFailure()
        val kind = failure?.proxyKind
        val policyBlock = kind == ProxyFailureKind.BLOCKED_BY_POLICY
        val transportBlock = policyBlock || kind == ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE
        val httpCode = if (kind == null) failure?.httpStatus ?: holder.lastObservedHttpStatus else null
        val errorCode = if (transportBlock) PlaybackErrorCode.TRANSPORT_BLOCKED else PlaybackErrorCode.UNAVAILABLE
        holder.errorCode = errorCode
        val localized = AppLocaleContext.wrap(appContext)
        val generic = localized.getString(R.string.err_channel_could_not_play)
        val msg = when {
            policyBlock -> localized.getString(R.string.err_stream_target_blocked)
            transportBlock -> localized.getString(R.string.err_provider_https_stream)
            httpCode != null -> "$generic (HTTP $httpCode)"
            !holder.lastObservedTlsError.isNullOrBlank() -> "$generic (TLS)"
            else -> generic
        }
        holder.errorMessage = msg
        val errEvent = SlotErrorEvent(
            errorCode = errorCode,
            localizedMessage = msg,
            httpStatusCode = httpCode,
            retryAfterHeader = failure?.retryAfter,
            transportErrorMessage = if (transportBlock) "" else null,
            isBlockedByNetworkPolicy = policyBlock,
            isTransientTransportError = kind == ProxyFailureKind.UPSTREAM_UNREACHABLE,
            emptyHttpResponse = failure == null && httpCode == null && session?.emptyHttpResponse() == true,
        )
        holder.providerDrain.begin()
        StreamCapacity.device.release(holder)
        val routedSession = releaseDohSession(holder)
        holder.activeSmbProxyUrl?.let { proxyUrl ->
            holder.activeSmbProxyUrl = null
            revokeSmbLoopbackRoute(proxyUrl)
        }
        holder.providerDrain.stopRouted(holder.nativeExecutor, routedSession) {}
        audioDelegate.updateAudioFocusForActiveHolders()
        publishSlotState(holder)
        listeners.forEach {
            it.onPlaybackStatusChanged(holder.slotId, SlotPlaybackStatus.ERROR)
            it.onSlotError(holder.slotId, errEvent)
            it.onPlaybackActivityChanged()
        }
    }

    fun isCurrentOutput(holder: AndroidMpvSlotHolder): Boolean =
        !holder.isDisposedOrDestroying() && !holder.stoppingIntentionally && synchronized(stateLock) {
            slotHolders[holder.slotId] === holder &&
                lifecycleCoordinator.isOpenStillCurrent(holder.slotId, holder.openToken)
        }

    private fun canWatchOutput(holder: AndroidMpvSlotHolder): Boolean =
        isCurrentOutput(holder) && !isBackgroundAudioOnly() && holder.hasMediaItem && holder.playbackRestarted &&
            holder.isPlaying && holder.playWhenReady && !holder.isBuffering && holder.status == SlotPlaybackStatus.READY &&
            holder.videoWidth > 0 && holder.videoHeight > 0 && holder.surfaceAttachedToMpv &&
            holder.nativeSurfaceAttached && holder.attachedSurfaceView?.holder?.surface?.isValid == true &&
            (!holder.requiresLease || StreamCapacity.device.owns(holder))

    /** Use the existing telemetry coroutine and serialized native executor, never the render thread. */
    private suspend fun sampleAudioOutput(holder: AndroidMpvSlotHolder) {
        if (!isCurrentOutput(holder) || !holder.playbackRestarted || holder.isBuffering) return
        val epoch = holder.outputEpoch
        val station = holder.isLive && holder.audioOnly && !holder.firstFrameRendered && !holder.radioConfirmed
        val sample = holder.nativeExecutor.executeSuspend {
            val mpv = holder.mpv
            if (mpv.getPropertyString("current-ao").let { it.isNullOrBlank() || it == "null" } || mpv.getPropertyBoolean("seeking") == true) {
                return@executeSuspend null
            }
            val output = AudioOutput.mpv(
                mpv.getPropertyString("audio-out-params/format"),
                mpv.getPropertyInt("audio-out-params/channel-count"),
                mpv.getPropertyInt("audio-out-params/samplerate"),
            )
            output to if (station) mpv.getPropertyDouble("audio-pts") else null
        }
        if (epoch != holder.outputEpoch || !isCurrentOutput(holder) || !holder.isPlaying) return
        holder.audioOutput = sample?.first
        if (station && holder.audioOnly && holder.radioProgress.sample(
                holder.prepGen, holder.audioTracks.firstOrNull { it.isSelected }?.trackId.orEmpty(), true, sample?.second,
            )
        ) {
            holder.radioConfirmed = true
            publishSlotState(holder)
        }
    }

    private suspend fun sampleVideoOutput(holder: AndroidMpvSlotHolder) {
        if (!canWatchOutput(holder)) {
            holder.videoOutputGuard.suspendObservation()
            return
        }
        val epoch = holder.outputEpoch
        val sample = holder.nativeExecutor.executeSuspend {
            val mpv = holder.mpv
            if (mpv.getPropertyBoolean("vo-configured") != true || mpv.getPropertyBoolean("seeking") == true ||
                mpv.getPropertyBoolean("current-tracks/video/image") == true ||
                mpv.getPropertyBoolean("current-tracks/video/albumart") == true
            ) return@executeSuspend null
            val last = if (!holder.voPassesSubPropUnsupported) {
                mpv.getPropertyInt("vo-passes/fresh/0/last")?.takeIf { it > 0 }
                    ?: run { holder.voPassesSubPropUnsupported = true; null }
            } else null
            val token = if (last != null) {
                val avg = mpv.getPropertyInt("vo-passes/fresh/0/avg") ?: 0
                (last.toLong() shl 32) + avg
            } else if (!holder.voPassesUnsupported) {
                val raw = mpv.getPropertyString("vo-passes")
                if (raw == null) {
                    holder.voPassesUnsupported = true
                    null
                } else {
                    MpvRenderSample.freshToken(raw)
                }
            } else {
                null
            }
            val estFrame = if (token == null) {
                runCatching { mpv.getPropertyInt("estimated-frame-number") }.getOrNull()?.toLong()
            } else {
                null
            }
            val videoPtsMs = if (token == null && (estFrame ?: 0L) <= 0L) {
                val supported = holder.supportsVideoPts ?: advertisesVideoPts(
                    runCatching { mpv.getPropertyString("property-list") }.getOrNull(),
                ).also { holder.supportsVideoPts = it }
                if (supported) {
                    runCatching { mpv.getPropertyDouble("video-pts") }.getOrNull()
                        ?.takeIf { it.isFinite() && it > 0.0 }
                        ?.let { (it * 1_000.0).toLong() }
                } else null
            } else null
            VideoOutputSample(
                token = token,
                estimatedFrameNumber = estFrame,
                videoPtsMs = videoPtsMs,
            )
        }
        if (holder.outputEpoch != epoch || !canWatchOutput(holder)) return
        if (sample == null) {
            holder.videoOutputGuard.suspendObservation()
            return
        }
        val (frameConfirmed, effectiveToken) = AndroidMpvPlaybackEngine.shouldLatchFirstFrameRendered(
            sample = sample,
            previousFallbackToken = holder.lastFallbackFrameToken,
        )
        holder.lastFallbackFrameToken = if (sample.token == null) effectiveToken else null
        if (frameConfirmed && !holder.firstFrameRendered && holder.streamUrl.isNotBlank()) {
            holder.firstFrameRendered = true
            if (holder.slotId == 0 && holder.isLive && !holder.zapPhaseLogged && holder.openStartElapsedMs > 0L) {
                holder.zapPhaseLogged = true
                val totalMs = SystemClock.elapsedRealtime() - holder.openStartElapsedMs
                runCatching {
                    android.util.Log.d(
                        "DialbirdZap",
                        "engine=libmpv slot=0 live reused=${holder.reusedHandle} " +
                            "handoffMs=${holder.handoffElapsedMs} redirectMs=${holder.redirectElapsedMs} " +
                            "loadMs=${holder.loadfileElapsedMs} firstFrameMs=$totalMs",
                    )
                }
            }
            publishSlotState(holder)
            listeners.forEach { it.onFirstVideoFrame(holder.slotId, holder.streamUrl) }
        }
        val action = holder.videoOutputGuard.sample(
            SystemClock.elapsedRealtime(), effectiveToken, true,
            isLive = holder.isLive, positionMs = holder.lastKnownPositionMs, durationMs = holder.lastKnownDurationMs,
        )
        if (action == VideoOutputGuard.Action.NONE) return
        listeners.forEach { it.onVideoStall(holder.slotId, holder.channelId) }
        if (!canWatchOutput(holder) || holder.outputEpoch != epoch) return
        if (action == VideoOutputGuard.Action.RESTART) {
            val vo = holder.activeVo
            holder.nativeExecutor.submit {
                if (!isCurrentOutput(holder) || !holder.nativeSurfaceAttached || isBackgroundAudioOnly()) return@submit
                holder.mpv.setPropertyString("vo", "null")
                holder.mpv.setPropertyString("vo", vo)
            }
        } else {
            holder.stoppingIntentionally = true
            val routedSession = releaseDohSession(holder)
            holder.providerDrain.stopRouted(holder.nativeExecutor, routedSession) {
                holder.mpv.command(arrayOf("stop"))
            }
            val message = AppLocaleContext.wrap(appContext).getString(R.string.err_channel_could_not_play)
            failActiveHolder(holder, PlaybackErrorCode.UNAVAILABLE, message, false)
        }
    }

    private suspend fun sampleSeekableRange(holder: AndroidMpvSlotHolder) {
        if (!isCurrentOutput(holder) || (!holder.isLive && !holder.isSeekable)) return
        if (!seekAndRangeTracker.shouldPollSeekableRange(holder)) return
        val epoch = holder.outputEpoch
        val cacheStateJson = holder.nativeExecutor.executeSuspend {
            runCatching { holder.mpv.getPropertyString("demuxer-cache-state") }.getOrNull()
        }
        if (epoch != holder.outputEpoch || !isCurrentOutput(holder)) return
        seekAndRangeTracker.updateSeekableRange(
            holder = holder,
            cacheStateJson = cacheStateJson,
            currentTimeSec = holder.lastKnownTimePosSec.takeIf { it.isFinite() },
        )
    }

    fun startTelemetryJob(holder: AndroidMpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        if (holder.telemetryJob?.isActive == true) return
        holder.interruptOutputObservation()
        holder.telemetryJob = scope.launch {
            while (isActive && !holder.isDisposedOrDestroying() && holder.isPlaying) {
                delay(TELEMETRY_POLL_INTERVAL_MS)
                if (holder.isDisposedOrDestroying() || !holder.isPlaying) break
                sampleAudioOutput(holder)
                sampleVideoOutput(holder)
                sampleSeekableRange(holder)
                if (!isActive || !isCurrentOutput(holder) || !holder.isPlaying) break
                val drops = holder.cachedDroppedFrames
                val nowMs = SystemClock.elapsedRealtime()
                val escalation = holder.smoothnessDetector.evaluate(
                    totalDroppedFrames = drops,
                    expectedFps = holder.videoFpsFloat,
                    nowMs = nowMs,
                    isPlaying = holder.isPlaying,
                    isBuffering = holder.isBuffering,
                    firstFrameRendered = holder.firstFrameRendered,
                    activeVo = holder.activeVo,
                    decoderMode = holder.decoderMode,
                    swFallbackAttempted = holder.swFallbackAttempted,
                )
                when (escalation) {
                    SmoothnessEscalation.FALLBACK_VO_TO_GPU -> {
                        holder.voFallbackAttempted = true
                        holder.activeVo = "gpu"
                        holder.nativeExecutor.submit {
                            if (holder.nativeSurfaceAttached && !isBackgroundAudioOnly()) {
                                runCatching { holder.mpv.setPropertyString("vo", "gpu") }
                            }
                        }
                        publishSlotState(holder)
                    }
                    SmoothnessEscalation.FALLBACK_HWDEC_TO_SW -> {
                        holder.swFallbackAttempted = true
                        holder.decoderMode = VideoDecoderMode.SOFTWARE
                        holder.nativeExecutor.submit {
                            runCatching { holder.mpv.setPropertyString("hwdec", "no") }
                        }
                        publishSlotState(holder)
                    }
                    SmoothnessEscalation.NONE -> Unit
                }
            }
        }
    }

    private companion object {
        const val TELEMETRY_POLL_INTERVAL_MS = 1_000L

        val OBSERVED_PROPERTIES: List<Pair<String, Int>> = listOf(
            "pause" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "paused-for-cache" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "time-pos" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "duration" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "demuxer-cache-duration" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "demuxer-cache-time" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "seekable" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "video-params/w" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "video-params/h" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "estimated-vf-fps" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "video-frame-info/interlaced" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "track-list/count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "eof-reached" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "video-codec" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "video-format" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "video-bitrate" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "audio-codec-name" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "audio-codec" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "audio-params/channel-count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "audio-params/samplerate" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "frame-drop-count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "decoder-frame-drop-count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "hwdec-current" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "media-title" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
        )
    }
}
