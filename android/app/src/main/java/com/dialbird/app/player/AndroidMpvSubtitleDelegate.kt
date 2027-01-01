package com.dialbird.app.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.R
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.SlotPlaybackStatus
import dev.jdtech.mpv.MPVLib
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun validMpvFps(value: Double?): Float? = value?.toFloat()?.takeIf { it.isFinite() && it > 0f }

/**
 * Manages Android `libmpv` track parsing/selection, external subtitle validation & loading,
 * video/HDR format metrics, DV P5/P10 `gpu-next` upgrade, picture controls, video filters,
 * and stream diagnostics snapshots.
 */
@OptIn(UnstableApi::class)
internal class AndroidMpvSubtitleDelegate(
    private val appContext: Context,
    private val listeners: CopyOnWriteArrayList<PlaybackEngineListener>,
    private val isBackgroundAudioOnly: () -> Boolean,
    private val runOnMain: (() -> Unit) -> Unit,
    private val publishSlotState: (AndroidMpvSlotHolder) -> Unit,
) {
    fun applyPictureControlsOnNativeThread(mpv: MPVLib, controls: PictureAdjustments) {
        val c = controls.clamped()
        runCatching { mpv.setPropertyInt("contrast", c.contrast) }
        runCatching { mpv.setPropertyInt("brightness", c.brightness) }
        runCatching { mpv.setPropertyInt("saturation", c.saturation) }
        runCatching { mpv.setPropertyInt("gamma", c.gamma) }
        runCatching { mpv.setPropertyInt("hue", c.hue) }
        runCatching { mpv.setPropertyDouble("sharpen", c.sharpen.toDouble()) }
    }

    fun applyPictureControlsNativeAsync(holder: AndroidMpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val c = holder.pictureControls.clamped()
        holder.nativeExecutor.submit {
            applyPictureControlsOnNativeThread(holder.mpv, c)
        }
    }

    fun applyVideoFiltersNativeAsync(holder: AndroidMpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        val vf = MpvOptionsBuilder.buildVideoFilterString(holder.streamInterlaced)
        holder.nativeExecutor.submit {
            runCatching { holder.mpv.setPropertyString("vf", vf) }
        }
    }

    fun applyExternalSubtitlesOnNativeThread(
        holder: AndroidMpvSlotHolder,
        extSubs: List<ExternalSubtitleConfig>,
    ) {
        for (sub in extSubs) {
            val isVerifiedLocalSub = MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, holder.streamUrl) &&
                MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, sub.url)
            if (!MpvStreamSecurity.isAllowedPlaybackUrl(sub.url, isVerifiedLocalFile = isVerifiedLocalSub)) {
                continue
            }
            val subUrlForMpv = if (MpvStreamSecurity.isHttpOrHttpsUrl(sub.url)) {
                LanHostAddressPolicy.rewritePlexDirectForMpv(sub.url).first
            } else {
                sub.url
            }
            val flag = if (sub.isDefault) "select" else "auto"
            runCatching {
                holder.mpv.command(
                    arrayOf(
                        "sub-add",
                        MpvOptionsBuilder.sanitizeMpvOptionValue(subUrlForMpv),
                        flag,
                        MpvOptionsBuilder.sanitizeMpvOptionValue(sub.label),
                        MpvOptionsBuilder.sanitizeMpvOptionValue(sub.language),
                    ),
                )
            }
        }
    }

    // Called on IO. Keep the dispatcher private to the probe so cancellation can
    // interrupt a blocking redirect hop without touching video or other slots.
    suspend fun validateSidecar(
        subtitle: ExternalSubtitleConfig,
        mainRequest: ResolvedPlaybackRequest,
        mainIsVerifiedLocal: Boolean,
    ): List<ExternalSubtitleConfig> = kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        val client = MpvStreamSecurity.defaultRedirectProbeClient.newBuilder()
            .dispatcher(okhttp3.Dispatcher())
            .callTimeout(3L, java.util.concurrent.TimeUnit.SECONDS)
            .addInterceptor { chain ->
                if (!continuation.isActive) throw java.io.IOException("Subtitle probe cancelled")
                chain.proceed(chain.request())
            }
            .build()
        continuation.invokeOnCancellation { client.dispatcher.cancelAll() }
        val result = runCatching {
            MpvOptionsBuilder.validateExternalSubtitles(
                subtitles = listOf(subtitle),
                mainRequest = mainRequest,
                mainIsVerifiedLocal = mainIsVerifiedLocal,
                isVerifiedLocalFile = { url -> MpvStreamSecurity.isVerifiedLocalFileUrl(appContext, url) },
                subtitleHttpClient = client,
            )
        }
        continuation.resumeWith(result)
    }

    fun readVideoMetricsNative(holder: AndroidMpvSlotHolder): AndroidMpvVideoMetricsSnapshot? {
        val mpv = holder.mpv
        val w = runCatching { mpv.getPropertyInt("video-params/w") }.getOrNull()
            ?: runCatching { mpv.getPropertyInt("width") }.getOrNull()
            ?: 0
        val h = runCatching { mpv.getPropertyInt("video-params/h") }.getOrNull()
            ?: runCatching { mpv.getPropertyInt("height") }.getOrNull()
            ?: 0
        if (w <= 0 || h <= 0) return null
        val rawFps = validMpvFps(runCatching { mpv.getPropertyDouble("estimated-vf-fps") }.getOrNull())
            ?: validMpvFps(runCatching { mpv.getPropertyDouble("container-fps") }.getOrNull())
            ?: 0f
        val snappedFps = IptvPlayerPool.snapStandardRefreshRate(rawFps).takeIf { it > 0f } ?: rawFps
        val aspect = runCatching { mpv.getPropertyDouble("video-params/aspect") }.getOrNull()?.toFloat()
            ?.takeIf { it in 0.4f..3.2f }
            ?: (w.toFloat() / h.toFloat()).coerceIn(0.4f, 3.2f)
        val colormatrix = runCatching { mpv.getPropertyString("video-params/colormatrix") }.getOrNull().orEmpty()
        val primaries = runCatching { mpv.getPropertyString("video-params/primaries") }.getOrNull().orEmpty()
        val gamma = runCatching { mpv.getPropertyString("video-params/gamma") }.getOrNull().orEmpty()
        val vCodec = runCatching { mpv.getPropertyString("video-codec") }.getOrNull().orEmpty()
        val vFormat = runCatching { mpv.getPropertyString("video-format") }.getOrNull().orEmpty()
        val dhdr10Plus = if (!holder.dhdr10PlusUnsupported) {
            val raw = runCatching { mpv.getPropertyString("video-params/dhdr10-plus") }.getOrNull()
            if (raw == null) {
                holder.dhdr10PlusUnsupported = true
                ""
            } else {
                raw
            }
        } else {
            ""
        }
        val maxCll = runCatching { mpv.getPropertyString("video-params/max-cll") }.getOrNull().orEmpty()
        val interlaced = runCatching { mpv.getPropertyBoolean("video-frame-info/interlaced") }.getOrNull()
            ?: runCatching { mpv.getPropertyBoolean("video-params/interlaced") }.getOrNull()
            ?: false
        val hdrInfo = MpvOptionsBuilder.classifyMpvHdrInfo(
            colormatrix = colormatrix,
            primaries = primaries,
            gamma = gamma,
            videoCodec = vCodec,
            videoFormat = vFormat,
            dynamicHdr10Plus = dhdr10Plus,
            maxCllHint = maxCll,
        )
        return AndroidMpvVideoMetricsSnapshot(
            width = w,
            height = h,
            snappedFps = snappedFps,
            aspect = aspect,
            hdrFormat = hdrInfo.hdrFormat,
            dolbyVisionProfile = hdrInfo.dolbyVisionProfile,
            hdr10PlusPresent = hdrInfo.hdr10PlusPresent,
            interlaced = interlaced,
        )
    }

    fun applyVideoMetricsAndNotify(
        holder: AndroidMpvSlotHolder,
        metrics: AndroidMpvVideoMetricsSnapshot,
    ): Boolean {
        if (holder.isDisposedOrDestroying()) return false
        // bwdif itself reports progressive output. Latch the input classification
        // until a new source gets its own AndroidMpvSlotHolder.
        val interlacedChanged = metrics.interlaced && !holder.streamInterlaced
        if (interlacedChanged) {
            holder.streamInterlaced = true
            applyVideoFiltersNativeAsync(holder)
        }
        val changed = metrics.width != holder.videoWidth ||
            metrics.height != holder.videoHeight ||
            abs(metrics.aspect - holder.displayAspectRatio) > 0.001f ||
            abs(metrics.snappedFps - holder.videoFpsFloat) >= 0.01f ||
            metrics.hdrFormat != holder.hdrFormat ||
            metrics.dolbyVisionProfile != holder.dolbyVisionProfile ||
            metrics.hdr10PlusPresent != holder.hdr10PlusPresent
        holder.videoWidth = metrics.width
        holder.videoHeight = metrics.height
        holder.videoFpsFloat = metrics.snappedFps
        holder.videoFps = metrics.snappedFps.roundToInt()
        holder.displayAspectRatio = metrics.aspect
        holder.hdrFormat = metrics.hdrFormat
        holder.dolbyVisionProfile = metrics.dolbyVisionProfile
        holder.hdr10PlusPresent = metrics.hdr10PlusPresent

        // Upgrade to gpu-next dynamically for Dolby Vision P5 / P10 if not already active or fallen back.
        if (holder.allowGpuNext &&
            (metrics.dolbyVisionProfile == 5 || metrics.dolbyVisionProfile == 10) &&
            holder.engineConfig.doviProfile7Mode != DoviProfile7Mode.FORCE_HDR10 &&
            holder.activeVo != "gpu-next" &&
            !holder.voFallbackAttempted &&
            !isBackgroundAudioOnly()
        ) {
            holder.activeVo = "gpu-next"
            holder.nativeExecutor.submit {
                if (holder.nativeSurfaceAttached && !isBackgroundAudioOnly()) {
                    runCatching { holder.mpv.setPropertyString("vo", "gpu-next") }
                }
                runCatching { holder.mpv.setPropertyString("target-colorspace-hint", "yes") }
            }
        }

        if (!changed) return false

        if (holder.status == SlotPlaybackStatus.BUFFERING && holder.isPlaying) {
            holder.status = SlotPlaybackStatus.READY
            holder.isBuffering = false
        }
        publishSlotState(holder)
        listeners.forEach {
            it.onVideoFormatChanged(
                holder.slotId,
                holder.videoWidth,
                holder.videoHeight,
                holder.videoFps,
                holder.videoFpsFloat,
                holder.displayAspectRatio,
                holder.hdrFormat,
            )
        }
        return true
    }

    fun refreshVideoMetricsAsync(holder: AndroidMpvSlotHolder) {
        if (holder.isDisposedOrDestroying()) return
        if (holder.metricsPending) {
            holder.metricsDirty = true
            return
        }
        holder.metricsPending = true
        val submitted = holder.nativeExecutor.submit {
            val metrics = runCatching { readVideoMetricsNative(holder) }.getOrNull()
            runOnMain {
                holder.metricsPending = false
                if (holder.isDisposedOrDestroying()) return@runOnMain
                if (metrics != null) applyVideoMetricsAndNotify(holder, metrics)
                if (holder.metricsDirty) {
                    holder.metricsDirty = false
                    refreshVideoMetricsAsync(holder)
                }
            }
        }
        if (!submitted) holder.metricsPending = false
    }

    fun parseTracksFromMpvNative(mpv: MPVLib, aspectRatio: Float = 0f): AndroidMpvParsedTrackSnapshot? {
        val arr = MpvTrackList.read { name -> runCatching { mpv.getPropertyString(name) }.getOrNull() }
            ?: return null
        val localizedTrackContext = AppLocaleContext.wrap(appContext)
        val displayLocale = localizedTrackContext.resources.configuration.locales[0] ?: Locale.getDefault()
        val parsed = MpvTrackList.parse(
            tracks = arr,
            audioTrackType = C.TRACK_TYPE_AUDIO,
            subtitleTrackType = C.TRACK_TYPE_TEXT,
            languageLabel = { rawLang ->
                val normalized = MpvTrackList.normalizeLanguageCode(rawLang)
                if (normalized.isEmpty()) {
                    ""
                } else {
                    Locale.forLanguageTag(normalized).getDisplayLanguage(displayLocale)
                        .takeIf { it.isNotBlank() && !it.equals(normalized, ignoreCase = true) }
                        ?.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(displayLocale) else ch.toString() }
                        ?: MpvTrackList.defaultLanguageLabel(rawLang)
                }
            },
            fallbackLabel = { trackType, _, ordinal ->
                if (trackType == TrackType.AUDIO) {
                    localizedTrackContext.getString(R.string.player_audio_track_fallback, ordinal)
                } else {
                    localizedTrackContext.getString(R.string.player_subtitle_track_fallback, ordinal)
                }
            },
        )
        val selectedAudio = parsed.selectedAudio
        val selectedAudioCodec = selectedAudio.codec.ifBlank {
            runCatching { mpv.getPropertyString("audio-codec-name") }.getOrNull().orEmpty()
        }
        val audioCodecFull = runCatching { mpv.getPropertyString("audio-codec") }.getOrNull().orEmpty()
        val mediaTitle = runCatching { mpv.getPropertyString("media-title") }.getOrNull().orEmpty()
        val (objFormat, isImax) = MpvOptionsBuilder.classifyMpvAudioObjectAndImax(
            audioCodec = selectedAudioCodec,
            audioCodecDesc = listOf(selectedAudio.decoderDesc, audioCodecFull, selectedAudio.language).joinToString(" "),
            trackTitle = selectedAudio.title,
            mediaTitle = mediaTitle,
            aspectRatio = aspectRatio,
        )
        return AndroidMpvParsedTrackSnapshot(
            audioOnly = parsed.audioOnly,
            audioTracks = parsed.audioTracks,
            subtitleTracks = parsed.subtitleTracks,
            audioObjectFormat = objFormat,
            isImaxEnhanced = isImax,
        )
    }

    fun applyParsedTracksToHolder(
        holder: AndroidMpvSlotHolder,
        parsed: AndroidMpvParsedTrackSnapshot,
    ) {
        holder.audioTracks = parsed.audioTracks
        holder.audioOnly = parsed.audioOnly
        if (!holder.audioOnly) holder.radioConfirmed = false
        holder.audioOutput = null
        holder.subtitleTracks = MpvTrackList.attachSidecarRoles(parsed.subtitleTracks, holder.validatedExternalSubtitles)
        holder.audioObjectFormat = parsed.audioObjectFormat
        holder.isImaxEnhanced = parsed.isImaxEnhanced
    }

    fun refreshTracksAsync(holder: AndroidMpvSlotHolder, notifyListeners: Boolean = true) {
        if (holder.isDisposedOrDestroying()) return
        val ar = holder.displayAspectRatio
        holder.nativeExecutor.submit {
            val parsed = parseTracksFromMpvNative(holder.mpv, ar) ?: return@submit
            runOnMain {
                if (holder.isDisposedOrDestroying()) return@runOnMain
                applyParsedTracksToHolder(holder, parsed)
                publishSlotState(holder)
                if (notifyListeners) {
                    listeners.forEach { it.onTracksChanged(holder.slotId) }
                }
            }
        }
    }

    fun selectTrackOnHolder(holder: AndroidMpvSlotHolder, type: TrackType, trackId: String?) {
        if (holder.isDisposedOrDestroying()) return
        val ar = holder.displayAspectRatio
        holder.nativeExecutor.submit {
            when (type) {
                TrackType.AUDIO -> {
                    val id = trackId?.toIntOrNull()
                    runCatching {
                        if (id != null && id > 0) {
                            holder.mpv.setPropertyInt("aid", id)
                        } else {
                            holder.mpv.setPropertyString("aid", "auto")
                        }
                    }
                }
                TrackType.TEXT -> {
                    val id = trackId?.toIntOrNull()
                    runCatching {
                        if (id != null && id > 0) {
                            holder.mpv.setPropertyInt("sid", id)
                        } else {
                            holder.mpv.setPropertyString("sid", "no")
                        }
                    }
                }
                TrackType.VIDEO -> Unit
            }
            val parsed = parseTracksFromMpvNative(holder.mpv, ar)
            runOnMain {
                if (holder.isDisposedOrDestroying()) return@runOnMain
                if (parsed != null) {
                    applyParsedTracksToHolder(holder, parsed)
                }
                publishSlotState(holder)
            }
        }
    }

    fun refreshCachedMpvDiagnosticsProperties(holder: AndroidMpvSlotHolder) {
        val posSec = runCatching { holder.mpv.getPropertyDouble("time-pos") }.getOrNull()
        if (posSec != null && posSec.isFinite() && posSec >= 0.0) {
            holder.lastKnownTimePosSec = posSec
            holder.lastKnownPositionMs = (posSec * 1000.0).toLong()
        }
        val durSec = runCatching { holder.mpv.getPropertyDouble("duration") }.getOrNull()
        if (durSec != null && durSec.isFinite() && durSec > 0.0) {
            holder.lastKnownDurationMs = (durSec * 1000.0).toLong()
        }
        val cacheSec = runCatching { holder.mpv.getPropertyDouble("demuxer-cache-duration") }.getOrNull()
        if (cacheSec != null && cacheSec.isFinite() && cacheSec >= 0.0) {
            holder.lastKnownBufferSec = cacheSec
        }
        val cacheEndSec = runCatching { holder.mpv.getPropertyDouble("demuxer-cache-time") }.getOrNull()
        if (cacheEndSec != null && cacheEndSec.isFinite() && cacheEndSec >= 0.0) {
            holder.lastKnownCacheEndSec = cacheEndSec
        }
        val vCodec = runCatching { holder.mpv.getPropertyString("video-codec") }.getOrNull()
            ?.substringBefore(' ')?.trim().orEmpty()
            .ifBlank { runCatching { holder.mpv.getPropertyString("video-format") }.getOrNull().orEmpty().trim() }
        if (vCodec.isNotEmpty()) holder.cachedVideoCodec = vCodec
        val vBitrate = runCatching { holder.mpv.getPropertyDouble("video-bitrate") }.getOrNull()
        if (vBitrate != null && vBitrate.isFinite() && vBitrate > 0.0) {
            holder.cachedVideoBitrateKbps = (vBitrate / 1000.0).roundToInt()
        }
        runCatching { holder.mpv.getPropertyString("audio-codec-name") }.getOrNull()?.trim()?.let {
            if (it.isNotEmpty()) holder.cachedAudioCodec = it
        }
        runCatching { holder.mpv.getPropertyString("audio-codec") }.getOrNull()?.trim()?.let {
            if (it.isNotEmpty()) holder.cachedAudioCodecFull = it
        }
        runCatching { holder.mpv.getPropertyInt("audio-params/channel-count") }.getOrNull()?.let {
            if (it > 0) holder.cachedAudioChannels = it
        }
        runCatching { holder.mpv.getPropertyInt("audio-params/samplerate") }.getOrNull()?.let {
            if (it > 0) holder.cachedAudioSampleRateHz = it
        }
        runCatching { holder.mpv.getPropertyString("hwdec-current") }.getOrNull()?.trim()?.let {
            holder.cachedHwdecCurrent = it
        }
        runCatching { holder.mpv.getPropertyString("media-title") }.getOrNull()?.let {
            holder.cachedMediaTitle = it
        }
        val frameDrops = runCatching { holder.mpv.getPropertyInt("frame-drop-count") }.getOrNull() ?: 0
        val decDrops = runCatching { holder.mpv.getPropertyInt("decoder-frame-drop-count") }.getOrNull() ?: 0
        holder.cachedFrameDropCount = frameDrops.coerceAtLeast(0)
        holder.cachedDecoderFrameDropCount = decDrops.coerceAtLeast(0)
        holder.cachedDroppedFrames = holder.cachedFrameDropCount + holder.cachedDecoderFrameDropCount
    }

    fun buildDiagnosticsSnapshot(holder: AndroidMpvSlotHolder): StreamDiagnosticsSnapshot {
        val thermalStatus = IptvPlayerPool.cachedThermalStatus(appContext)
        val vCodec = holder.cachedVideoCodec
        val vBitrateKbps = holder.cachedVideoBitrateKbps
        val aCodec = holder.cachedAudioCodec
        val aCodecFull = holder.cachedAudioCodecFull
        val aChannels = holder.cachedAudioChannels
        val aRate = holder.cachedAudioSampleRateHz
        val dropFrame = holder.cachedDroppedFrames
        val cacheSec = holder.lastKnownBufferSec
        val hwdecCurrent = holder.cachedHwdecCurrent
        val decoder = when {
            hwdecCurrent.equals("no", ignoreCase = true) -> "SW"
            hwdecCurrent.isBlank() -> "—"
            else -> hwdecCurrent
        }
        val decLabel = "${AndroidMpvPlaybackEngine.BACKEND_NAME} ($decoder · ${holder.activeVo})"
        val (objFmt, imax) = if (holder.audioObjectFormat.isNotBlank() || holder.isImaxEnhanced) {
            holder.audioObjectFormat to holder.isImaxEnhanced
        } else {
            MpvOptionsBuilder.classifyMpvAudioObjectAndImax(
                audioCodec = aCodec,
                audioCodecDesc = aCodecFull,
                trackTitle = "",
                mediaTitle = holder.cachedMediaTitle,
                aspectRatio = holder.displayAspectRatio,
            )
        }
        return StreamDiagnosticsSnapshot(
            videoWidth = holder.videoWidth,
            videoHeight = holder.videoHeight,
            frameRate = holder.videoFpsFloat,
            videoMime = if (vCodec.isNotEmpty()) "video/$vCodec" else "",
            videoCodec = vCodec,
            videoBitrateKbps = vBitrateKbps,
            bitrateEstimated = false,
            audioMime = if (aCodec.isNotEmpty()) "audio/$aCodec" else "",
            audioChannels = aChannels,
            audioOutput = holder.audioOutput.takeIf { holder.isPlaying && holder.playbackRestarted },
            audioSampleRateHz = aRate,
            bufferedDurationMs = (cacheSec.coerceAtLeast(0.0) * 1000.0).toLong(),
            droppedFrames = dropFrame.coerceAtLeast(0),
            decoderMode = decLabel,
            isLive = holder.isLive,
            playbackSpeed = holder.playbackSpeed,
            hdrFormat = holder.hdrFormat,
            rebufferCount = holder.rebufferCount,
            hdr10PlusPresent = holder.hdr10PlusPresent,
            dolbyVisionProfile = holder.dolbyVisionProfile,
            audioObjectFormat = objFmt,
            isImaxEnhanced = imax,
            thermalStatus = thermalStatus,
        )
    }
}
