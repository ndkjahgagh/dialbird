package com.dialbird.app.player

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaMetadata
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.dialbird.app.R
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.AppLocaleContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import kotlinx.coroutines.*
import com.dialbird.app.recording.SavedRecordingDataSourceFactory
import com.dialbird.app.recording.StreamCapacity
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/** Estimates encoded frame cadence when the decoder omits the declared format rate. */
internal class PresentationFrameRateEstimator {
    private val intervalsUs = LongArray(48)
    private var previousUs: Long? = null
    private var count = 0

    fun sample(presentationUs: Long): Float {
        val previous = previousUs
        previousUs = presentationUs
        if (previous == null) return 0f
        val interval = presentationUs - previous
        if (interval !in 4_000L..100_000L) {
            // Seeks, timestamp resets, and large gaps begin a new sampling window.
            count = 0
            return 0f
        }
        intervalsUs[count++] = interval
        if (count < intervalsUs.size) return 0f
        count = 0
        intervalsUs.sort()
        val middle = intervalsUs.size / 2
        val medianUs = (intervalsUs[middle - 1] + intervalsUs[middle]) / 2f
        return 1_000_000f / medianUs
    }
}

enum class StreamFormat {
    AUTO,
    HLS,
    DASH,
    PROGRESSIVE_TS,
    PROGRESSIVE_GENERIC,
}

enum class VideoAspectMode(@StringRes val labelRes: Int) {
    FIT(R.string.player_aspect_fit),
    FILL(R.string.player_aspect_fill),
    RATIO_16_9(R.string.player_aspect_16_9),
    RATIO_4_3(R.string.player_aspect_4_3),
}

enum class LiveBufferProfile(
    @StringRes val labelRes: Int,
    val minMs: Int,
    val maxMs: Int,
    val playMs: Int,
    val rebufferMs: Int,
    val targetBytes: Int,
) {
    FAST_ZAP(R.string.player_buffer_fast_zap, 1_500, 12_000, 400, 1_200, 16 * 1024 * 1024),
    NORMAL(R.string.player_buffer_normal, 2_500, 22_000, 650, 1_800, 32 * 1024 * 1024),
    LARGE(R.string.player_buffer_large, 5_000, 40_000, 1_500, 3_500, 48 * 1024 * 1024),
    EXTRA_LARGE(R.string.player_buffer_extra_large, 8_000, 60_000, 2_500, 5_000, 64 * 1024 * 1024);

    companion object {
        fun fromString(raw: String?): LiveBufferProfile =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: NORMAL
    }
}

enum class AfrMode(@StringRes val labelRes: Int) {
    OFF(R.string.player_afr_off),
    SEAMLESS_ONLY(R.string.player_afr_seamless_only),
    ALWAYS_MATCH(R.string.player_afr_always_match);

    companion object {
        fun fromString(raw: String?): AfrMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: SEAMLESS_ONLY
    }
}

enum class AudioOutputMode(@StringRes val labelRes: Int) {
    AUTO(R.string.player_audio_auto),
    HDMI_PASSTHROUGH(R.string.player_audio_hdmi_passthrough),
    SOFTWARE_PCM(R.string.player_audio_software_pcm);

    companion object {
        fun fromString(raw: String?): AudioOutputMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class VideoDecoderMode(@StringRes val labelRes: Int) {
    HARDWARE(R.string.player_decoder_hardware),
    SOFTWARE(R.string.player_decoder_software);

    companion object {
        fun fromString(raw: String?): VideoDecoderMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: HARDWARE
    }
}

enum class AbrPolicy(@StringRes val labelRes: Int) {
    AUTO_ABR(R.string.player_abr_auto),
    FORCE_MAX(R.string.player_abr_force_max);

    companion object {
        fun fromString(raw: String?): AbrPolicy =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: AUTO_ABR
    }
}

enum class PlaybackErrorCode {
    NONE,
    RECORDING_HANDOFF,
    TRANSPORT_BLOCKED,
    CODEC_EXHAUSTED,
    UNAVAILABLE,
}

data class StreamDiagnosticsSnapshot(
    val videoWidth: Int,
    val videoHeight: Int,
    val frameRate: Float,
    val videoMime: String,
    val videoCodec: String,
    val videoBitrateKbps: Int,
    val bitrateEstimated: Boolean = false,
    val audioMime: String,
    val audioChannels: Int,
    val audioSampleRateHz: Int,
    val bufferedDurationMs: Long,
    val droppedFrames: Int,
    val decoderMode: String,
    val isLive: Boolean,
    val playbackSpeed: Float,
    val hdrFormat: String = "SDR",
)

data class PlayerEngineConfig(
    val liveBufferProfile: LiveBufferProfile = LiveBufferProfile.NORMAL,
    val audioOutputMode: AudioOutputMode = AudioOutputMode.AUTO,
    val videoDecoderMode: VideoDecoderMode = VideoDecoderMode.HARDWARE,
    val abrPolicy: AbrPolicy = AbrPolicy.AUTO_ABR,
    val tunneledPlayback: Boolean = false,
    val stereoDownmix: Boolean = false,
    val afrMode: AfrMode = AfrMode.SEAMLESS_ONLY,
    val audioSyncOffsetMs: Int = 0,
    val multiViewTileCount: Int = 1,
    val liveBackBufferMs: Int = 0,
    val liveTimeshiftSec: Int = 0,
    val broadcastLoudnessMode: BroadcastLoudnessMode = BroadcastLoudnessMode.OFF,
)

data class MediaTrackOption(
    val groupIndex: Int,
    val trackIndex: Int,
    val label: String,
    val language: String,
    val isSelected: Boolean,
    val trackType: Int,
    val rawLabel: String = "",
    val channelCount: Int = 0,
    val mimeType: String = "",
    val isDefault: Boolean = false,
)

@OptIn(UnstableApi::class)
class IptvPlayerPool(
    private val context: Context,
) {
    private class InMemoryPlaybackCookieJar : CookieJar {
        private val lock = Any()
        private val store = object : LinkedHashMap<String, MutableList<Cookie>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableList<Cookie>>?): Boolean =
                size > 64
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val host = url.host.lowercase(Locale.US)
            val nowMs = System.currentTimeMillis()
            synchronized(lock) {
                val list = store.getOrPut(host) { ArrayList() }
                for (cookie in cookies) {
                    list.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                    if (cookie.expiresAt > nowMs) {
                        list.add(cookie)
                    }
                }
                while (list.size > 32) {
                    list.removeAt(0)
                }
                if (list.isEmpty()) {
                    store.remove(host)
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val host = url.host.lowercase(Locale.US)
            val nowMs = System.currentTimeMillis()
            synchronized(lock) {
                val list = store[host] ?: return emptyList()
                list.removeAll { it.expiresAt <= nowMs }
                if (list.isEmpty()) {
                    store.remove(host)
                    return emptyList()
                }
                return list.filter { it.matches(url) }
            }
        }

        fun clear() {
            synchronized(lock) { store.clear() }
        }
    }

    private val playbackCookieJar = InMemoryPlaybackCookieJar()

    private val sharedOkHttpClient: OkHttpClient by lazy {
        IptvHttpClient.sharedBaseClient.newBuilder()
            .cookieJar(playbackCookieJar)
            .eventListenerFactory { call -> call.request().tag(ViewerTransport::class.java) ?: okhttp3.EventListener.NONE }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(14, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val audioSyncOffsetUs = AtomicLong(0L)
    private val captionOffsetUs = AtomicLong(0L)
    private val broadcastLoudnessModeRef = AtomicReference(BroadcastLoudnessMode.OFF)

    @Volatile
    private var latestAudioCapabilitiesSig: Int = 0
    @Volatile
    private var audioCapabilitiesReceiver: AudioCapabilitiesReceiver? = null
    @Volatile
    private var audioReceiverRegistered = false
    @Volatile
    private var poolReleased = false
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var pendingAudioReceiverRunnable: Runnable? = null
    @Volatile
    private var pendingAudioCapDebounceRunnable: Runnable? = null
    @Volatile
    private var poolScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)

    private val failFastLivePolicy = FailFastLoadErrorHandlingPolicy(maxRetryCount = 1, retryDelayMs = 350L)
    private val failFastHlsPolicy = FailFastLoadErrorHandlingPolicy(maxRetryCount = 2, retryDelayMs = 400L)

    class ManagedSlot(
        val slotIndex: Int,
        val player: ExoPlayer,
        val trackSelector: DefaultTrackSelector,
        val loadControl: DynamicAdaptiveLoadControl,
        val liveSpeedControl: DynamicLivePlaybackSpeedControl,
        val isMultiViewMode: Boolean = false,
        val preferExtensionAudio: Boolean = false,
        val requestedVideoDecoderMode: VideoDecoderMode = VideoDecoderMode.HARDWARE,
        val configSignature: String = "",
        @Volatile var liveTimeshiftSec: Int = 0,
        @Volatile var activeVideoDecoderName: String = "",
        @Volatile var mediaSession: MediaSession? = null,
        @Volatile var prepGen: Long = 0L,
        @Volatile var currentChannelId: String = "",
        @Volatile var currentStreamUrl: String = "",
        @Volatile var currentFormat: StreamFormat = StreamFormat.AUTO,
        @Volatile var isLiveStream: Boolean = true,
        @Volatile var formatFlipAttempted: Boolean = false,
        @Volatile var audioExtensionRetryAttempted: Boolean = false,
        @Volatile var codecRetryAttempted: Boolean = false,
        @Volatile var backupDnsAttempted: Boolean = false,
        @Volatile var jellyfinTranscodeFallbackAttempted: Boolean = false,
        @Volatile var firstFrameRendered: Boolean = false,
        @Volatile var videoWidth: Int = 0,
        @Volatile var videoHeight: Int = 0,
        @Volatile var displayAspectRatio: Float = 16f / 9f,
        @Volatile var videoFps: Int = 0,
        @Volatile var videoFpsFloat: Float = 0f,
        @Volatile var pausedSinceElapsedMs: Long = 0L,
        var portalJob: Job? = null,
        @Volatile var frameListener: VideoFrameMetadataListener? = null,
    ) {
        internal var transport: ViewerTransport? = null
        val renderedChannel = androidx.compose.runtime.mutableStateOf<String?>(null)
        val displayAspectRatioState = androidx.compose.runtime.mutableFloatStateOf(16f / 9f)
        internal var audioConfirmed = false
        internal val bitrateEstimator = StreamBitrateEstimator { android.os.SystemClock.elapsedRealtime() }
    }

    private val slots = LinkedHashMap<Int, ManagedSlot>()
    private var focusedAudioSlot = 0
    @Volatile
    var isBackgroundAudioOnly: Boolean = false
    private val mediaAudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    @Volatile
    var onPoolChanged: (() -> Unit)? = null

    /** (slotIndex, width, height, roundedFps, exactFpsFloat, displayAspectRatio) */
    @Volatile
    var onVideoFormatChanged: ((Int, Int, Int, Int, Float, Float) -> Unit)? = null

    @Volatile
    var onFirstVideoFrame: ((Int, String) -> Unit)? = null

    @Volatile
    var onPlayWhenReadyChanged: ((Int, Boolean) -> Unit)? = null

    @Volatile
    var onPlaybackStateChanged: ((Int, Int) -> Unit)? = null

    @Volatile
    var onSeekableChanged: ((Int, Boolean) -> Unit)? = null

    @Volatile
    var onCuesChanged: ((Int, List<Cue>) -> Unit)? = null

    @Volatile
    var onTracksChanged: ((Int) -> Unit)? = null

    @Volatile
    var onExternalPlaybackCommand: ((Int, Boolean) -> Unit)? = null

    @Volatile
    var onExternalStopCommand: ((Int) -> Unit)? = null

    @Volatile
    var onStreamEnded: ((Int) -> Unit)? = null

    @Volatile
    var onPlayerError: ((Int, PlaybackException, Boolean) -> Unit)? = null

    val supportsJellyfinFfmpegAudio: Boolean by lazy { isFfmpegAudioAvailable() }

    val supportsSoftwareVideoOrAudioDecoding: Boolean by lazy {
        supportsJellyfinFfmpegAudio || hasSoftwareVideoDecoder()
    }

    private fun ensureAudioCapabilitiesReceiver() {
        poolReleased = false
        if (audioReceiverRegistered) return
        val register = Runnable {
            pendingAudioReceiverRunnable = null
            if (audioReceiverRegistered || poolReleased) return@Runnable
            runCatching {
                val receiver = AudioCapabilitiesReceiver(
                    context,
                    { caps ->
                        val newSig = DeviceMediaCapabilities.buildAudioCapabilitiesSignature(caps, caps.maxChannelCount)
                        if (newSig != latestAudioCapabilitiesSig) {
                            pendingAudioCapDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
                            val applyUpdate = Runnable {
                                pendingAudioCapDebounceRunnable = null
                                if (!poolReleased) {
                                    latestAudioCapabilitiesSig = newSig
                                }
                            }
                            pendingAudioCapDebounceRunnable = applyUpdate
                            mainHandler.postDelayed(applyUpdate, 350L)
                        }
                    },
                    mediaAudioAttributes,
                    null,
                )
                val initialCaps = receiver.register()
                latestAudioCapabilitiesSig = DeviceMediaCapabilities.buildAudioCapabilitiesSignature(
                    initialCaps,
                    initialCaps.maxChannelCount,
                )
                audioCapabilitiesReceiver = receiver
                audioReceiverRegistered = true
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

    fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) {
        for (idx in slots.keys.filter { it !in keepSlots }) {
            releaseSlot(idx)
        }
    }

    fun stopStream(slot: ManagedSlot, clearItems: Boolean = true) {
        slot.prepGen++
        slot.player.volume = 0f
        slot.audioConfirmed = false
        slot.firstFrameRendered = false
        slot.activeVideoDecoderName = ""
        slot.renderedChannel.value = null
        slot.displayAspectRatio = 16f / 9f
        slot.displayAspectRatioState.floatValue = 16f / 9f
        slot.portalJob?.cancel()
        slot.portalJob = null
        slot.frameListener?.let { fl ->
            runCatching { slot.player.clearVideoFrameMetadataListener(fl) }
            slot.frameListener = null
        }
        slot.transport?.retire()
        slot.transport = null
        slot.bitrateEstimator.reset()
        slot.player.playWhenReady = false
        slot.player.stop()
        if (clearItems) slot.player.clearMediaItems()
        StreamCapacity.device.release(slot)
        if (slots.values.none { it !== slot && it.player.playbackState != Player.STATE_IDLE }) {
            playbackCookieJar.clear()
        }
    }

    fun releaseSlot(slotIndex: Int) {
        val removed = slots.remove(slotIndex) ?: return
        stopStream(removed)
        removed.mediaSession?.let { session ->
            // Order matters: detach from MediaPlaybackService (removeSession) first so the service never
            // holds a released session, then release the session, and only then the player it wraps.
            runCatching { BackgroundSessionRegistry.withdraw(session) }
            runCatching { session.release() }
        }
        removed.mediaSession = null
        runCatching { removed.frameListener?.let { removed.player.clearVideoFrameMetadataListener(it) } }
        removed.frameListener = null
        runCatching { removed.player.clearVideoSurface() }
        runCatching { removed.player.release() }
        onPoolChanged?.invoke()
    }

    fun releaseMultiViewSlots() {
        focusedAudioSlot = 0
        if (slots.values.all { it.isMultiViewMode }) {
            releaseAll()
        } else {
            slots.values.filter { it.isMultiViewMode }.map { it.slotIndex }.forEach(::releaseSlot)
        }
    }

    fun releaseAll() {
        focusedAudioSlot = 0
        poolReleased = true
        pendingAudioReceiverRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioReceiverRunnable = null
        pendingAudioCapDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioCapDebounceRunnable = null
        poolScope.coroutineContext[Job]?.cancel()
        poolScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)
        for (idx in slots.keys.toList()) {
            releaseSlot(idx)
        }
        playbackCookieJar.clear()
        LiveTimeshiftCache.releaseAndClear(context)
        if (audioReceiverRegistered) {
            val rec = audioCapabilitiesReceiver
            audioCapabilitiesReceiver = null
            audioReceiverRegistered = false
            if (rec != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    runCatching { rec.unregister() }
                } else {
                    mainHandler.post { runCatching { rec.unregister() } }
                }
            }
        }
    }

    fun getSlot(slotIndex: Int): ManagedSlot? = slots[slotIndex]

    fun updateAudioSyncOffsetMs(offsetMs: Int) {
        audioSyncOffsetUs.set(offsetMs.coerceIn(-1000, 1000) * 1_000L)
    }

    fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        broadcastLoudnessModeRef.set(mode)
    }

    /** Updates subtitle timing offset in ms; negative offsets advance TextRenderer reads so earlier captions work (UI-P1-11). */
    fun updateCaptionOffsetMs(offsetMs: Long) {
        captionOffsetUs.set(offsetMs.coerceIn(-10_000L, 10_000L) * 1_000L)
    }

    private fun buildRenderersFactory(
        config: PlayerEngineConfig,
        isMultiView: Boolean,
        effectiveExtAudio: Boolean,
        syncOffsetRef: AtomicLong = audioSyncOffsetUs,
    ): DefaultRenderersFactory {
        val poolDownmix = config.stereoDownmix && !isMultiView
        val poolAudioMode = config.audioOutputMode
        val forcePcmOutput = poolDownmix || poolAudioMode == AudioOutputMode.SOFTWARE_PCM
        val extMode = if (effectiveExtAudio && poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        }
        val baseSelector = when {
            isMultiView -> HardwareOnlyVideoMediaCodecSelector()
            config.videoDecoderMode == VideoDecoderMode.SOFTWARE -> SoftwarePreferringMediaCodecSelector()
            else -> MediaCodecSelector.DEFAULT
        }
        val supportsDvDisplay = DeviceMediaCapabilities.supportsDolbyVisionDisplay(context)
        val codecSelector = if (supportsDvDisplay) {
            baseSelector
        } else {
            DolbyVisionFallbackMediaCodecSelector(baseSelector)
        }
        return object : DefaultRenderersFactory(context) {
            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: java.util.ArrayList<Renderer>,
            ) {
                val amlogicSafeRenderer = object : MediaCodecVideoRenderer(
                    context,
                    codecAdapterFactory,
                    mediaCodecSelector,
                    allowedVideoJoiningTimeMs,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                ) {
                    override fun getCodecMaxValues(
                        codecInfo: androidx.media3.exoplayer.mediacodec.MediaCodecInfo,
                        format: Format,
                        streamFormats: Array<Format>,
                    ): CodecMaxValues {
                        val base = super.getCodecMaxValues(codecInfo, format, streamFormats)
                        return if (codecInfo.name.equals("OMX.amlogic.avc.decoder.awesome", ignoreCase = true)) {
                            CodecMaxValues(maxOf(base.width, 1920), maxOf(base.height, 1089), base.inputSize)
                        } else {
                            base
                        }
                    }
                }
                out.add(amlogicSafeRenderer)
            }

            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParameters: Boolean,
            ): AudioSink {
                val processorList = ArrayList<AudioProcessor>(2)
                if (poolDownmix) {
                    processorList += StereoDownmixAudioProcessor()
                }
                if (!isMultiView && poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH) {
                    processorList += BroadcastLoudnessAudioProcessor { broadcastLoudnessModeRef.get() }
                }
                val processors: Array<AudioProcessor> = processorList.toTypedArray()
                val baseSink = DefaultAudioSink.Builder(context)
                    .setAudioProcessors(processors)
                    .setEnableFloatOutput(
                        enableFloatOutput && !poolDownmix && poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH
                    )
                    .setEnableAudioTrackPlaybackParams(enableAudioOutputPlaybackParameters)
                    .build()

                return object : ForwardingAudioSink(baseSink) {
                    override fun supportsFormat(format: Format): Boolean {
                        if (forcePcmOutput &&
                            (format.sampleMimeType != MimeTypes.AUDIO_RAW || !Util.isEncodingLinearPcm(format.pcmEncoding))
                        ) {
                            return false
                        }
                        return super.supportsFormat(format)
                    }

                    override fun getFormatSupport(format: Format): Int {
                        if (forcePcmOutput &&
                            (format.sampleMimeType != MimeTypes.AUDIO_RAW || !Util.isEncodingLinearPcm(format.pcmEncoding))
                        ) {
                            return AudioSink.SINK_FORMAT_UNSUPPORTED
                        }
                        return super.getFormatSupport(format)
                    }

                    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                        val raw = super.getCurrentPositionUs(sourceEnded)
                        if (raw == AudioSink.CURRENT_POSITION_NOT_SET) return raw
                        val deltaUs = syncOffsetRef.get()
                        return if (deltaUs == 0L) raw else maxOf(0L, raw + deltaUs)
                    }
                }
            }

            override fun buildTextRenderers(
                context: Context,
                output: androidx.media3.exoplayer.text.TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
                val base = androidx.media3.exoplayer.text.TextRenderer(output, outputLooper).apply {
                    experimentalSetLegacyDecodingEnabled(true)
                }
                out.add(CaptionLeadOffsetTextRenderer(base, captionOffsetUs))
            }
        }
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(extMode)
            .setMediaCodecSelector(codecSelector)
    }

    /**
     * Wraps Media3 [TextRenderer] so negative caption offsets advance subtitle presentation time
     * earlier (pulling buffered cues ahead by |offsetMs|), while positive offsets defer to the
     * overlay cue queue so live CEA-608/708 streams delay cleanly too (UI-P1-11).
     */
    private class CaptionLeadOffsetTextRenderer(
        private val delegate: androidx.media3.exoplayer.text.TextRenderer,
        private val captionOffsetUsRef: AtomicLong,
    ) : androidx.media3.exoplayer.Renderer by delegate {
        private fun shiftForLead(positionUs: Long): Long {
            val rawOffsetUs = captionOffsetUsRef.get()
            if (rawOffsetUs >= 0L || positionUs == C.TIME_UNSET) return positionUs
            val leadUs = -rawOffsetUs
            return if (positionUs <= Long.MAX_VALUE - leadUs) positionUs + leadUs else Long.MAX_VALUE
        }

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            delegate.render(shiftForLead(positionUs), elapsedRealtimeUs)
        }

        override fun resetPosition(positionUs: Long) {
            delegate.resetPosition(shiftForLead(positionUs))
        }
    }

    /** Creates an ExoPlayer for saved recordings (local, SAF, SMB/NAS, or Dispatcharr HTTP) using the same FFmpeg audio/video pipeline. */
    fun createSavedRecordingPlayer(
        config: PlayerEngineConfig,
        smbDataSourceFactory: DataSource.Factory? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
    ): ExoPlayer {
        ensureAudioCapabilitiesReceiver()
        val isolatedOffsetUs = AtomicLong(config.audioSyncOffsetMs.coerceIn(-1000, 1000) * 1_000L)
        val forcePcm = config.stereoDownmix || config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM
        val effectiveExtAudio = config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
            (forcePcm && supportsJellyfinFfmpegAudio)
        val renderersFactory = buildRenderersFactory(
            config = config,
            isMultiView = false,
            effectiveExtAudio = effectiveExtAudio,
            syncOffsetRef = isolatedOffsetUs,
        )
        val trackSelector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .clearViewportSizeConstraints()
                .clearVideoSizeConstraints()
                .setTunnelingEnabled(config.tunneledPlayback)
                .build()
        }
        val routingFactory = createSavedRecordingDataSourceFactory(
            smbDataSourceFactory = smbDataSourceFactory,
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
        )
        val extractors = DefaultExtractorsFactory().setSubtitleParserFactory(DefaultSubtitleParserFactory())
        val builder = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setAudioAttributes(mediaAudioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(DefaultMediaSourceFactory(routingFactory, extractors))
        return builder.build()
    }

    fun createSavedRecordingDataSourceFactory(
        smbDataSourceFactory: DataSource.Factory? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
    ): DataSource.Factory {
        val origin = allowedHttpOriginBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
        val httpFactory = if (httpHeaders.isNotEmpty() && origin != null) {
            val originScopedClient = sharedOkHttpClient.newBuilder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    val urlStr = req.url.toString()
                    val lan = StreamUrlResolver.isPrivateLanHostString(req.url.host)
                    val next = req.newBuilder()
                        .tag(
                            IptvHttpClient.OriginZonePolicy::class.java,
                            IptvHttpClient.OriginZonePolicy(
                                allowPrivateLan = lan,
                                lanOnly = lan,
                                rootOriginHost = req.url.host,
                            ),
                        )
                    if (com.dialbird.app.data.ingest.DispatcharrUrls.isExactTokenOrigin(origin, urlStr)) {
                        httpHeaders.forEach { (k, v) -> next.header(k, v) }
                    } else {
                        next.removeHeader("Authorization")
                    }
                    chain.proceed(next.build())
                }
                .build()
            OkHttpDataSource.Factory(originScopedClient)
                .setUserAgent(StreamUrlResolver.DEFAULT_USER_AGENT)
        } else {
            null
        }
        return SavedRecordingDataSourceFactory(context, smbDataSourceFactory, isGrowingProvider, httpFactory)
    }

    fun applyLiveSettings(
        slotIndex: Int,
        config: PlayerEngineConfig,
        aspectMode: VideoAspectMode? = null,
    ) {
        updateAudioSyncOffsetMs(config.audioSyncOffsetMs)
        updateBroadcastLoudnessMode(config.broadcastLoudnessMode)
        val slot = slots[slotIndex] ?: return
        val paramsBuilder = slot.trackSelector.buildUponParameters()
            .setTunnelingEnabled(config.tunneledPlayback && !slot.isMultiViewMode)
            .setForceHighestSupportedBitrate(config.abrPolicy == AbrPolicy.FORCE_MAX && !slot.isMultiViewMode)
        slot.trackSelector.parameters = paramsBuilder.build()
        if (aspectMode != null) {
            slot.player.videoScalingMode = if (aspectMode == VideoAspectMode.FILL) {
                C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            } else {
                C.VIDEO_SCALING_MODE_SCALE_TO_FIT
            }
        }
        slot.player.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
    }

    fun getOrCreateSlot(
        slotIndex: Int,
        isMultiView: Boolean,
        preferExtensionAudio: Boolean = false,
        enableMediaSession: Boolean = !isMultiView && slotIndex == 0,
        config: PlayerEngineConfig = PlayerEngineConfig(),
        isLiveContent: Boolean = true,
    ): ManagedSlot {
        ensureAudioCapabilitiesReceiver()
        updateAudioSyncOffsetMs(config.audioSyncOffsetMs)
        updateBroadcastLoudnessMode(config.broadcastLoudnessMode)

        val poolDownmix = config.stereoDownmix && !isMultiView
        val poolAudioMode = config.audioOutputMode
        val forcePcm = poolDownmix || poolAudioMode == AudioOutputMode.SOFTWARE_PCM
        val effectiveExtAudio = if (poolAudioMode == AudioOutputMode.HDMI_PASSTHROUGH) {
            false
        } else {
            preferExtensionAudio ||
                poolAudioMode == AudioOutputMode.SOFTWARE_PCM ||
                (forcePcm && supportsJellyfinFfmpegAudio)
        }
        val allowTimeStretch = poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH
        val effectiveLiveTimeshiftSec = if (!isMultiView && isLiveContent) {
            com.dialbird.app.data.config.LiveTimeshiftPolicy.clamp(config.liveTimeshiftSec)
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
        val bufferPolicy = DynamicAdaptiveLoadControl.computePolicy(
            isMultiView = isMultiView,
            multiViewTileCount = config.multiViewTileCount,
            isLiveContent = isLiveContent,
            liveBufferProfile = config.liveBufferProfile,
            effectiveLiveBackBufferMs = effectiveLiveBackBufferMs,
            forwardCapBytes = DeviceProfile.media3ForwardBufferCapBytes(context),
            backCapBytes = DeviceProfile.media3BackBufferCapBytes(context),
        )

        // Zero-teardown dynamic LoadControl & LivePlaybackSpeedControl: liveBufferProfile forward
        // tuning updates in place without rebuilding ExoPlayer. ExoPlayerImplInternal caches
        // backBufferDurationUs and retainBackBufferFromKeyframe as final constructor fields, so
        // include those in structuralSignature to ensure back-buffer / live<->VOD changes apply.
        val structuralSignature = buildString {
            append(isMultiView).append('|')
            append(preferExtensionAudio).append('|')
            append(effectiveExtAudio).append('|')
            append(enableMediaSession).append('|')
            append(if (isMultiView) config.multiViewTileCount.coerceIn(2, 4) else 0).append('|')
            append(config.audioOutputMode.name).append('|')
            append(config.videoDecoderMode.name).append('|')
            append(poolDownmix).append('|')
            append(latestAudioCapabilitiesSig).append('|')
            append(bufferPolicy.backBufferDurationUs).append('|')
            append(bufferPolicy.retainBackBufferFromKeyframe)
        }

        var prevChannelId = ""
        var prevStreamUrl = ""
        var prevFormatFlip = false
        var prevAudioExtRetry = false
        var prevCodecRetry = false
        var prevBackupDns = false
        slots[slotIndex]?.let { existing ->
            if (existing.configSignature == structuralSignature) {
                existing.loadControl.updatePolicy(bufferPolicy)
                existing.liveSpeedControl.updateProfile(config.liveBufferProfile)
                existing.liveSpeedControl.updateAllowTimeStretch(allowTimeStretch)
                existing.liveTimeshiftSec = effectiveLiveTimeshiftSec
                applyLiveSettings(slotIndex, config)
                return existing
            }
            prevChannelId = existing.currentChannelId
            prevStreamUrl = existing.currentStreamUrl
            prevFormatFlip = existing.formatFlipAttempted
            prevAudioExtRetry = existing.audioExtensionRetryAttempted
            prevCodecRetry = existing.codecRetryAttempted
            prevBackupDns = existing.backupDnsAttempted
            releaseSlot(slotIndex)
        }

        val loadControl = DynamicAdaptiveLoadControl(bufferPolicy)
        val liveSpeedControl = DynamicLivePlaybackSpeedControl(config.liveBufferProfile, initialAllowTimeStretch = allowTimeStretch)

        val renderersFactory = buildRenderersFactory(config, isMultiView = isMultiView, effectiveExtAudio = effectiveExtAudio)

        val trackSelector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .clearViewportSizeConstraints()
                .clearVideoSizeConstraints()
                .apply {
                    setTunnelingEnabled(config.tunneledPlayback && !isMultiView)
                    if (isMultiView) {
                        setMaxVideoSize(1920, 1080)
                        setMaxVideoFrameRate(60)
                        setExceedVideoConstraintsIfNecessary(true)
                        setForceHighestSupportedBitrate(false)
                    } else {
                        setMaxVideoSize(3840, 2160)
                        setMaxVideoFrameRate(60)
                        setForceHighestSupportedBitrate(config.abrPolicy == AbrPolicy.FORCE_MAX)
                    }
                }
                .build()
        }


        val player = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setLivePlaybackSpeedControl(liveSpeedControl)
            .setAudioAttributes(mediaAudioAttributes, !isMultiView || slotIndex == focusedAudioSlot)
            .setHandleAudioBecomingNoisy(true)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .build()

        // Exactly one Media3 session per player, owned here. Single-view slot 0 publishes it to
        // BackgroundSessionRegistry so the opt-in MediaPlaybackService (a MediaSessionService) adopts
        // this session instead of building a second one for the same player.
        val mediaSession = if (enableMediaSession) {
            runCatching {
                MediaSession.Builder(context, SessionPlayer(player, slotIndex))
                    .setId("dialbird_slot_${slotIndex}_${System.nanoTime()}")
                    .setSessionActivity(MediaPlaybackService.openPlayerPendingIntent(context))
                    .setCallback(SessionCallback(slotIndex))
                    .build()
            }.getOrNull()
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
            preferExtensionAudio = effectiveExtAudio,
            requestedVideoDecoderMode = config.videoDecoderMode,
            configSignature = structuralSignature,
            liveTimeshiftSec = effectiveLiveTimeshiftSec,
            mediaSession = mediaSession,
            currentChannelId = prevChannelId,
            currentStreamUrl = prevStreamUrl,
            formatFlipAttempted = prevFormatFlip,
            audioExtensionRetryAttempted = prevAudioExtRetry,
            codecRetryAttempted = prevCodecRetry,
            backupDnsAttempted = prevBackupDns,
        )


        fun matchesGeneration(event: AnalyticsListener.EventTime): Boolean {
            if (slots[slotIndex] !== managed || event.windowIndex !in 0 until event.timeline.windowCount) return false
            val item = event.timeline.getWindow(event.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem
            return item.mediaId == managed.currentChannelId && item.localConfiguration?.tag == managed.prepGen &&
                player.currentMediaItem?.localConfiguration?.tag == managed.prepGen && player.playerError == null
        }
        fun allowAudio() {
            managed.audioConfirmed = true
            player.volume = if (focusedAudioSlot == slotIndex) 1f else 0f
        }
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadCompleted(
                eventTime: AnalyticsListener.EventTime,
                loadEventInfo: LoadEventInfo,
                mediaLoadData: MediaLoadData,
            ) {
                if (!matchesGeneration(eventTime)) return
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA && loadEventInfo.bytesLoaded > 0L) {
                    val durMs = mediaLoadData.mediaEndTimeMs - mediaLoadData.mediaStartTimeMs
                    if (durMs in 100L..120_000L) {
                        managed.bitrateEstimator.onMediaSegmentLoaded(loadEventInfo.bytesLoaded, durMs)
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
            }

            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (!matchesGeneration(eventTime)) return
                managed.firstFrameRendered = true
                managed.renderedChannel.value = managed.currentChannelId
                allowAudio()
                player.setSeekParameters(if (managed.isLiveStream) SeekParameters.DEFAULT else SeekParameters.CLOSEST_SYNC)
                if (managed.currentStreamUrl.isNotBlank()) onFirstVideoFrame?.invoke(slotIndex, managed.currentStreamUrl)
            }

            override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
                if (state == Player.STATE_READY && matchesGeneration(eventTime)) {
                    val tracks = player.currentTracks
                    val hasVideo = tracks.containsType(C.TRACK_TYPE_VIDEO)
                    val videoSelected = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                    if (tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) && (!hasVideo || (slotIndex == 0 && isBackgroundAudioOnly))) {
                        allowAudio()
                    } else if (hasVideo && !videoSelected && !managed.firstFrameRendered) {
                        val msg = AppLocaleContext.wrap(context).getString(R.string.err_unsupported_video_track)
                        stopStream(managed)
                        onStreamUnavailableCode?.invoke(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    }
                }
            }
        })
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED)) {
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
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (slots[slotIndex] !== managed) return
                managed.bitrateEstimator.setPaused(!playWhenReady)
                managed.pausedSinceElapsedMs = if (playWhenReady) 0L else android.os.SystemClock.elapsedRealtime()
                onPlayWhenReadyChanged?.invoke(slotIndex, playWhenReady)
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (slots[slotIndex] !== managed) return
                onTracksChanged?.invoke(slotIndex)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (slots[slotIndex] !== managed) return
                onPlaybackStateChanged?.invoke(slotIndex, playbackState)
                if (playbackState == Player.STATE_ENDED) {
                    onStreamEnded?.invoke(slotIndex)
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                if (slots[slotIndex] !== managed) return
                onCuesChanged?.invoke(slotIndex, cueGroup.cues)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (slots[slotIndex] !== managed) return
                managed.renderedChannel.value = null
                managed.audioConfirmed = false
                player.volume = 0f
                onPlayerError?.invoke(slotIndex, error, isCodecResourceExhausted(error))
            }
        })

        if (isMultiView && slotIndex != focusedAudioSlot) {
            player.volume = 0f
            trackSelector.parameters = trackSelector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        }
        slots[slotIndex] = managed
        if (mediaSession != null && slotIndex == 0 && !isMultiView) {
            runCatching { BackgroundSessionRegistry.publish(mediaSession) }
        }
        onPoolChanged?.invoke()
        return managed
    }

    /**
     * Player exposed through the slot's MediaSession. Transport commands from system media controls,
     * the lockscreen, Bluetooth keys or the background notification are routed through the ViewModel
     * (so parental, Cast and stream-recovery rules apply) instead of driving ExoPlayer directly.
     * Display metadata (channel / programme) is overlaid here because live MediaItems carry none.
     */
    private inner class SessionPlayer(
        player: ExoPlayer,
        private val slotIndex: Int,
    ) : ForwardingPlayer(player), BackgroundSessionRegistry.DisplayMetadataSink {
        private val sessionListeners = java.util.concurrent.CopyOnWriteArrayList<Player.Listener>()
        @Volatile private var displayTitle: String = ""
        @Volatile private var displaySubtitle: String = ""

        init {
            // Underlying metadata updates (ID3/ICY/MediaItem) would otherwise overwrite the overlay in
            // the session; re-assert it right after the session has processed the underlying event.
            player.addListener(object : Player.Listener {
                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    if (displayTitle.isNotBlank() || displaySubtitle.isNotBlank()) {
                        mainHandler.post { dispatchDisplayMetadata() }
                    }
                }
            })
        }

        override fun addListener(listener: Player.Listener) {
            sessionListeners.addIfAbsent(listener)
            super.addListener(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            sessionListeners.remove(listener)
            super.removeListener(listener)
        }

        override fun getMediaMetadata(): MediaMetadata {
            val base = super.getMediaMetadata()
            val title = displayTitle
            val subtitle = displaySubtitle
            if (title.isBlank() && subtitle.isBlank()) return base
            return base.buildUpon()
                .apply {
                    if (title.isNotBlank()) {
                        setTitle(title)
                        setDisplayTitle(title)
                    }
                    if (subtitle.isNotBlank()) {
                        setSubtitle(subtitle)
                        setArtist(subtitle)
                    }
                }
                .build()
        }

        override fun setDisplayMetadata(title: String, subtitle: String) {
            if (title == displayTitle && subtitle == displaySubtitle) return
            displayTitle = title
            displaySubtitle = subtitle
            if (Looper.myLooper() == Looper.getMainLooper()) dispatchDisplayMetadata() else mainHandler.post { dispatchDisplayMetadata() }
        }

        private fun dispatchDisplayMetadata() {
            if (slots[slotIndex]?.mediaSession?.player !== this) return
            val metadata = getMediaMetadata()
            val events = Player.Events(FlagSet.Builder().add(Player.EVENT_MEDIA_METADATA_CHANGED).build())
            for (listener in sessionListeners) {
                runCatching {
                    listener.onMediaMetadataChanged(metadata)
                    listener.onEvents(this, events)
                }
            }
        }

        override fun play() {
            val cb = onExternalPlaybackCommand
            if (cb != null) cb.invoke(slotIndex, true) else super.play()
        }

        override fun pause() {
            val cb = onExternalPlaybackCommand
            if (cb != null) cb.invoke(slotIndex, false) else super.pause()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            val cb = onExternalPlaybackCommand
            if (cb != null) cb.invoke(slotIndex, playWhenReady) else super.setPlayWhenReady(playWhenReady)
        }

        override fun stop() {
            val cb = onExternalStopCommand
            if (cb != null) cb.invoke(slotIndex) else super.stop()
        }
    }

    /**
     * Session callback: live IPTV has no playlist, so previous/next are not offered to controllers
     * (they would only seek inside the live window), and a Stop button is published for the media
     * notification / system controls.
     */
    private inner class SessionCallback(private val slotIndex: Int) : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val stopButton = CommandButton.Builder(CommandButton.ICON_STOP)
                .setDisplayName(AppLocaleContext.wrap(context).getString(R.string.common_stop))
                .setSessionCommand(SessionCommand(SESSION_COMMAND_STOP, android.os.Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(SESSION_COMMAND_STOP, android.os.Bundle.EMPTY))
                        .build()
                )
                .setAvailablePlayerCommands(
                    MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .removeAll(*BackgroundPlaybackPolicy.SESSION_BLOCKED_PLAYER_COMMANDS)
                        .build()
                )
                .setMediaButtonPreferences(listOf(stopButton))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: android.os.Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == SESSION_COMMAND_STOP) {
                val cb = onExternalStopCommand
                if (cb != null) cb.invoke(slotIndex) else session.player.stop()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }
    }

    fun resetSlotRetryFlags(slotIndex: Int) {
        slots[slotIndex]?.let { slot ->
            slot.codecRetryAttempted = false
            slot.formatFlipAttempted = false
            slot.audioExtensionRetryAttempted = false
            slot.backupDnsAttempted = false
            slot.jellyfinTranscodeFallbackAttempted = false
        }
    }

    @Volatile
    var onPlaybackActivityChanged: (() -> Unit)? = null

    fun hasActivePlayback(): Boolean = slots.values.any { slot ->
        val player = slot.player
        player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE)
    }

    private fun trackFrameRate(slot: ManagedSlot) {
        val generation = slot.prepGen
        val channelId = slot.currentChannelId
        val appLooper = slot.player.applicationLooper
        val handler = if (appLooper == Looper.getMainLooper()) mainHandler else Handler(appLooper)
        val estimator = PresentationFrameRateEstimator()
        var lastPostedFps = 0f
        var lastFormatFps = Float.NaN
        var lastSnappedFormatFps = 0f
        val listener = VideoFrameMetadataListener { presentationUs, _, format, _ ->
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
                    onVideoFormatChanged?.invoke(slot.slotIndex, slot.videoWidth, slot.videoHeight,
                        slot.videoFps, fps, slot.displayAspectRatio)
                }
            }
        }
        slot.frameListener = listener
        slot.player.setVideoFrameMetadataListener(listener)
    }

    fun resetTrackOverrides(slotIndex: Int) {
        val slot = slots[slotIndex] ?: return
        if (slot.isMultiViewMode) return
        slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
    }

    fun playStream(
        slot: ManagedSlot,
        channelId: String,
        request: ResolvedPlaybackRequest,
        isLive: Boolean = true,
        forcedFormat: StreamFormat = StreamFormat.AUTO,
        playWhenReady: Boolean = true,
        startPositionMs: Long = C.TIME_UNSET,
        isVodReplay: Boolean = false,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
        bypassVodDiskCache: Boolean = false,
        preserveTrackOverrides: Boolean = false,
    ) {
        stopStream(slot)
        if (!preserveTrackOverrides && !slot.isMultiViewMode) {
            resetTrackOverrides(slot.slotIndex)
        }
        val isNewChannel = channelId != slot.currentChannelId
        if (isNewChannel) {
            slot.codecRetryAttempted = false
            slot.formatFlipAttempted = false
            slot.audioExtensionRetryAttempted = false
            slot.backupDnsAttempted = false
            slot.jellyfinTranscodeFallbackAttempted = false
        }
        if (isNewChannel || request.url != slot.currentStreamUrl) {
            slot.videoWidth = 0
            slot.videoHeight = 0
            slot.displayAspectRatio = 16f / 9f
            slot.displayAspectRatioState.floatValue = 16f / 9f
            slot.videoFps = 0
            slot.videoFpsFloat = 0f
        }
        slot.currentChannelId = channelId
        slot.currentStreamUrl = request.url
        slot.isLiveStream = isLive
        slot.firstFrameRendered = false
        slot.pausedSinceElapsedMs = if (playWhenReady) 0L else android.os.SystemClock.elapsedRealtime()
        if (isLive) {
            slot.player.playbackParameters = PlaybackParameters.DEFAULT
        }
        val quota = request.quota
        if (quota != null) {
            val acquired = StreamCapacity.device.watch(slot, quota,
                isAudible = { slot.player.playWhenReady && slot.player.volume > 0f }) {
                stopStream(slot)
                val handoffMsg = AppLocaleContext.wrap(context).getString(R.string.err_recording_handoff)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.RECORDING_HANDOFF, handoffMsg)
            }
            if (!acquired) {
                val msg = AppLocaleContext.wrap(context).getString(R.string.err_provider_conn_limit)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                return
            }
        }
        val generation = slot.prepGen
        slot.player.playWhenReady = playWhenReady
        slot.portalJob = poolScope.launch {
            if (quota != null && !ViewerTransport.awaitHandoff(quota.account)) {
                StreamCapacity.device.release(slot)
                val msg = AppLocaleContext.wrap(context).getString(R.string.err_prev_stream_closing)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                return@launch
            }
            val resolvedResult = if (request.resolvePortalLink == null) Result.success(request) else
                runCatching { com.dialbird.app.data.ingest.SyncRequests.run { request.materialize() } }
            if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
            val resolved = resolvedResult.getOrElse { err ->
                StreamCapacity.device.release(slot)
                val transportErr = com.dialbird.app.data.ingest.CredentialTransportException.find(err)
                val localized = AppLocaleContext.wrap(context)
                if (transportErr != null) {
                    val msg = transportErr.message ?: localized.getString(R.string.err_provider_requires_https)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                } else {
                    val msg = localized.getString(R.string.err_portal_open_channel)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                }
                return@launch
            }
            slot.currentStreamUrl = resolved.url
            slot.transport = ViewerTransport(quota?.account.orEmpty())
            val inferredFormat = inferFormatFromUrl(resolved.url, isLive)
            val effectiveFormat = if (forcedFormat != StreamFormat.AUTO) {
                forcedFormat
            } else {
                inferredFormat
            }
            val shouldUseVodDiskCache = !isLive && isVodReplay && !bypassVodDiskCache && !slot.isMultiViewMode &&
                (effectiveFormat == StreamFormat.PROGRESSIVE_GENERIC || effectiveFormat == StreamFormat.PROGRESSIVE_TS) &&
                inferredFormat != StreamFormat.HLS &&
                inferredFormat != StreamFormat.DASH
            val vodCache = if (shouldUseVodDiskCache) {
                withContext(Dispatchers.IO) { VodReplayCache.acquireCacheOffMain(context) }
            } else {
                null
            }
            if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
            prepareResolved(
                slot = slot,
                request = resolved,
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

    @Volatile
    var onStreamUnavailableCode: ((Int, PlaybackErrorCode, String) -> Unit)? = null

    fun setPlaybackSpeed(slotIndex: Int, speed: Float) {
        val slot = slots[slotIndex] ?: return
        val clamped = if (speed.isFinite()) speed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED) else 1.0f
        slot.player.playbackParameters = PlaybackParameters(clamped)
    }

    fun liveBehindOffsetMs(slotIndex: Int): Long {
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

    /**
     * Jumps a live slot back to the live edge. Returns `true` if handled in-place, or `false`
     * when a progressive live stream is unseekable/stalled behind live and must be re-prepared.
     */
    fun jumpToLiveEdge(slotIndex: Int): Boolean {
        val slot = slots[slotIndex] ?: return true
        if (!slot.isLiveStream) return true
        val player = slot.player
        return runCatching {
            val isDynamicLiveWindow = player.isCurrentMediaItemDynamic || player.currentLiveOffset != C.TIME_UNSET
            val pos = player.currentPosition.coerceAtLeast(0L)
            val buffered = player.bufferedPosition
            val pausedDurationMs = if (!player.playWhenReady && slot.pausedSinceElapsedMs > 0L) {
                (android.os.SystemClock.elapsedRealtime() - slot.pausedSinceElapsedMs).coerceAtLeast(0L)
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

    fun captureDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? {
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
        val fps = slot.videoFpsFloat.takeIf { it > 0f }
            ?: vf?.frameRate?.takeIf { it > 0f }
            ?: 0f
        val decName = slot.activeVideoDecoderName
        val decoderMode = if (decName.isNotBlank()) {
            val isSw = decName.startsWith("OMX.google.", ignoreCase = true) ||
                decName.startsWith("c2.android.", ignoreCase = true) ||
                decName.contains("ffmpeg", ignoreCase = true) ||
                decName.contains("dav1d", ignoreCase = true) ||
                decName.contains(".sw.", ignoreCase = true)
            if (isSw) "SW ($decName)" else "HW ($decName)"
        } else {
            slot.requestedVideoDecoderMode.name
        }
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
            audioChannels = af?.channelCount?.takeIf { it > 0 } ?: 0,
            audioSampleRateHz = af?.sampleRate?.takeIf { it > 0 } ?: 0,
            bufferedDurationMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L),
            droppedFrames = dropped.coerceAtLeast(0),
            decoderMode = decoderMode,
            isLive = slot.isLiveStream,
            playbackSpeed = player.playbackParameters.speed,
            hdrFormat = detectHdrFormat(vf),
        )
    }

    private fun prepareResolved(
        slot: ManagedSlot,
        request: ResolvedPlaybackRequest,
        isLive: Boolean,
        forcedFormat: StreamFormat,
        playWhenReady: Boolean,
        startPositionMs: Long,
        isVodReplay: Boolean = false,
        vodCache: androidx.media3.datasource.cache.SimpleCache? = null,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList(),
        bypassVodDiskCache: Boolean = false,
    ) {
        val inferredFormat = inferFormatFromUrl(request.url, isLive)
        val effectiveFormat = if (forcedFormat != StreamFormat.AUTO) {
            forcedFormat
        } else {
            inferredFormat
        }
        slot.currentFormat = effectiveFormat

        val ua = request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val origin = request.url.toHttpUrlOrNull()
        val transport = checkNotNull(slot.transport)
        val gen = slot.prepGen
        val slotTransferListener = object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                if (slots[slot.slotIndex] === slot && slot.prepGen == gen && bytesTransferred > 0) {
                    slot.bitrateEstimator.onBytesTransferred(bytesTransferred.toLong())
                }
            }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        }
        val baseDsFactory: DataSource.Factory = OkHttpDataSource.Factory(okhttp3.Call.Factory { mediaRequest ->
            val tagged = withOriginHeaders(mediaRequest, origin, request.headers).newBuilder()
                .tag(ViewerTransport::class.java, transport)
                .tag(
                    IptvHttpClient.OriginZonePolicy::class.java,
                    IptvHttpClient.OriginZonePolicy(
                        allowPrivateLan = request.allowPrivateLan,
                        rootOriginHost = origin?.host,
                    ),
                )
                .build()
            sharedOkHttpClient.newCall(tagged)
        }).setUserAgent(ua).setTransferListener(slotTransferListener)
        val useVodDiskCache = !isLive && isVodReplay && !bypassVodDiskCache && !slot.isMultiViewMode &&
            vodCache != null &&
            (effectiveFormat == StreamFormat.PROGRESSIVE_GENERIC || effectiveFormat == StreamFormat.PROGRESSIVE_TS) &&
            inferredFormat != StreamFormat.HLS &&
            inferredFormat != StreamFormat.DASH
        val dsFactory: DataSource.Factory = if (useVodDiskCache) {
            VodReplayCache.wrapVodDataSourceFactory(vodCache, baseDsFactory)
        } else {
            baseDsFactory
        }
        trackFrameRate(slot)

        val mediaItemBuilder = MediaItem.Builder()
            .setUri(request.url)
            .setMediaId(slot.currentChannelId)
            .setTag(slot.prepGen)
        if (useVodDiskCache && slot.currentChannelId.isNotBlank()) {
            // Opaque secret-free cache key so SimpleCache never indexes raw provider URLs or credentials.
            mediaItemBuilder.setCustomCacheKey("vod_replay:${slot.currentChannelId}")
        }
        val mediaItem = mediaItemBuilder.build()
        val tsPayloadFlags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
        val baseMediaSource: MediaSource = when (effectiveFormat) {
            StreamFormat.HLS -> HlsMediaSource.Factory(dsFactory)
                .setExtractorFactory(DefaultHlsExtractorFactory(tsPayloadFlags, true))
                .setAllowChunklessPreparation(true)
                .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                .createMediaSource(mediaItem)
            StreamFormat.DASH -> DashMediaSource.Factory(dsFactory)
                .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                .createMediaSource(mediaItem)
            StreamFormat.PROGRESSIVE_GENERIC -> {
                val baseExtractors = DefaultExtractorsFactory().setSubtitleParserFactory(DefaultSubtitleParserFactory())
                val cuelessExtractorsFactory = object : ExtractorsFactory {
                    private fun wrapMkv(list: Array<androidx.media3.extractor.Extractor>): Array<androidx.media3.extractor.Extractor> =
                        list.map { ext -> if (ext is MatroskaExtractor) CuelessMkvExtractor(ext) else ext }.toTypedArray()

                    override fun createExtractors(): Array<androidx.media3.extractor.Extractor> =
                        wrapMkv(baseExtractors.createExtractors())

                    override fun createExtractors(
                        uri: android.net.Uri,
                        responseHeaders: Map<String, List<String>>,
                    ): Array<androidx.media3.extractor.Extractor> =
                        wrapMkv(baseExtractors.createExtractors(uri, responseHeaders))
                }
                ProgressiveMediaSource.Factory(dsFactory, cuelessExtractorsFactory)
                    .setLoadErrorHandlingPolicy(failFastLivePolicy)
                    .createMediaSource(mediaItem)
            }
            StreamFormat.PROGRESSIVE_TS, StreamFormat.AUTO -> {
                val tsFactory = ExtractorsFactory {
                    arrayOf(
                        TsExtractor(
                            TsExtractor.MODE_MULTI_PMT,
                            0,
                            DefaultSubtitleParserFactory(),
                            TimestampAdjuster(0L),
                            DefaultTsPayloadReaderFactory(tsPayloadFlags),
                            TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
                        )
                    )
                }
                ProgressiveMediaSource.Factory(dsFactory, tsFactory)
                    .setLoadErrorHandlingPolicy(failFastLivePolicy)
                    .createMediaSource(mediaItem)
            }
        }
        val mediaSource: MediaSource = if (subtitleConfigurations.isNotEmpty()) {
            @Suppress("DEPRECATION")
            val subFactory = SingleSampleMediaSource.Factory(baseDsFactory)
                .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                .setTreatLoadErrorsAsEndOfStream(true)
            val allSources = ArrayList<MediaSource>(1 + subtitleConfigurations.size)
            allSources.add(baseMediaSource)
            for (subCfg in subtitleConfigurations) {
                allSources.add(subFactory.createMediaSource(subCfg, C.TIME_UNSET))
            }
            MergingMediaSource(*allSources.toTypedArray())
        } else {
            baseMediaSource
        }

        if (!isLive && startPositionMs > 0L) {
            slot.player.setMediaSource(mediaSource, startPositionMs)
        } else {
            slot.player.setMediaSource(mediaSource)
        }
        slot.player.setSeekParameters(if (isLive) SeekParameters.DEFAULT else SeekParameters.CLOSEST_SYNC)
        slot.player.prepare()
        slot.player.playWhenReady = playWhenReady
    }

    /** Updates Multi-View adaptive video caps in place (no ExoPlayer teardown) on focus/layout changes. */
    fun updateMultiViewTileVideoCaps(
        layout: String,
        focusedSlotIndex: Int,
        tileCount: Int,
        smartScalingEnabled: Boolean,
    ) {
        val tier = DeviceProfile.tier(context)
        for ((idx, slot) in slots) {
            if (!slot.isMultiViewMode) continue
            val cap = MultiViewBudgetPolicy.computeTileVideoCap(
                layout = layout,
                tileIndex = idx,
                focusedTileIndex = focusedSlotIndex,
                tileCount = tileCount,
                memoryTier = tier,
                smartScalingEnabled = smartScalingEnabled,
            )
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                .setMaxVideoSize(cap.maxWidth, cap.maxHeight)
                .setMaxVideoFrameRate(cap.maxFrameRate)
                .setMaxVideoBitrate(cap.maxBitrateBps)
                .setExceedVideoConstraintsIfNecessary(true)
                .setForceHighestSupportedBitrate(false)
                .build()
        }
    }

    fun setFocusedAudioSlot(focusedSlotIndex: Int) {
        focusedAudioSlot = focusedSlotIndex
        // Relinquish the previous focus owner before asking the newly audible player for focus.
        for ((idx, slot) in slots) {
            if (idx == focusedSlotIndex) continue
            slot.player.volume = 0f
            slot.player.setAudioAttributes(mediaAudioAttributes, false)
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        }
        slots[focusedSlotIndex]?.let { slot ->
            slot.player.setAudioAttributes(mediaAudioAttributes, true)
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false).build()
            slot.player.volume = if (slot.audioConfirmed) 1f else 0f
        }
    }

    fun getAvailableTracks(slotIndex: Int, trackType: Int): List<MediaTrackOption> {
        val player = slots[slotIndex]?.player ?: return emptyList()
        val tracks: Tracks = player.currentTracks
        val out = mutableListOf<MediaTrackOption>()
        for ((groupIdx, group) in tracks.groups.withIndex()) {
            if (group.type != trackType) continue
            for (trackIdx in 0 until group.length) {
                if (!group.isTrackSupported(trackIdx)) continue
                val fmt = group.getTrackFormat(trackIdx)
                val lang = fmt.language.orEmpty()
                val labelParts = listOfNotNull(
                    fmt.label?.takeIf { it.isNotBlank() },
                    lang.takeIf { it.isNotBlank() }?.uppercase(Locale.US),
                    if (trackType == C.TRACK_TYPE_AUDIO && fmt.channelCount > 0) "${fmt.channelCount}ch" else null,
                    fmt.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US),
                ).distinct()
                val label = labelParts.joinToString(" · ").ifBlank {
                    val localized = AppLocaleContext.wrap(context)
                    if (trackType == C.TRACK_TYPE_AUDIO) {
                        localized.getString(R.string.player_audio_track_fallback, out.size + 1)
                    } else {
                        localized.getString(R.string.player_subtitle_track_fallback, out.size + 1)
                    }
                }
                out.add(
                    MediaTrackOption(
                        groupIndex = groupIdx,
                        trackIndex = trackIdx,
                        label = label,
                        language = lang,
                        isSelected = group.isTrackSelected(trackIdx),
                        trackType = trackType,
                        rawLabel = fmt.label.orEmpty(),
                        channelCount = if (trackType == C.TRACK_TYPE_AUDIO && fmt.channelCount > 0) fmt.channelCount else 0,
                        mimeType = fmt.sampleMimeType.orEmpty(),
                        isDefault = (fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                    )
                )
            }
        }
        return out
    }

    fun selectTrack(slotIndex: Int, trackType: Int, option: MediaTrackOption?) {
        val slot = slots[slotIndex] ?: return
        val paramsBuilder = slot.trackSelector.buildUponParameters()
            .clearOverridesOfType(trackType)
        if (option == null) {
            if (trackType == C.TRACK_TYPE_TEXT) {
                paramsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            }
        } else {
            val group = slot.player.currentTracks.groups.getOrNull(option.groupIndex) ?: return
            paramsBuilder.setTrackTypeDisabled(trackType, false)
            paramsBuilder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
        }
        slot.trackSelector.parameters = paramsBuilder.build()
    }

    /**
     * Profile-aligned [LivePlaybackSpeedControl] that switches live-offset deadband
     * (`1s` Fast Zap / `3.5s` Normal / `8s` Large & Extra Large) without recreating [ExoPlayer].
     * Forwards configuration updates to all delegates so mode switches are always initialized.
     */
    class DynamicLivePlaybackSpeedControl(
        initialProfile: LiveBufferProfile = LiveBufferProfile.NORMAL,
        initialAllowTimeStretch: Boolean = true,
    ) : LivePlaybackSpeedControl {
        private val fastZap = buildDelegate(1_000L)
        private val normal = buildDelegate(3_500L)
        private val large = buildDelegate(8_000L)

        @Volatile
        private var currentProfile: LiveBufferProfile = initialProfile

        @Volatile
        private var allowTimeStretch: Boolean = initialAllowTimeStretch

        fun updateProfile(profile: LiveBufferProfile) {
            currentProfile = profile
        }

        fun updateAllowTimeStretch(allowed: Boolean) {
            allowTimeStretch = allowed
        }

        private fun active(): DefaultLivePlaybackSpeedControl = when (currentProfile) {
            LiveBufferProfile.FAST_ZAP -> fastZap
            LiveBufferProfile.NORMAL -> normal
            LiveBufferProfile.LARGE, LiveBufferProfile.EXTRA_LARGE -> large
        }

        override fun setLiveConfiguration(liveConfiguration: MediaItem.LiveConfiguration) {
            fastZap.setLiveConfiguration(liveConfiguration)
            normal.setLiveConfiguration(liveConfiguration)
            large.setLiveConfiguration(liveConfiguration)
        }

        override fun setTargetLiveOffsetOverrideUs(liveOffsetUs: Long) {
            fastZap.setTargetLiveOffsetOverrideUs(liveOffsetUs)
            normal.setTargetLiveOffsetOverrideUs(liveOffsetUs)
            large.setTargetLiveOffsetOverrideUs(liveOffsetUs)
        }

        override fun notifyRebuffer() {
            active().notifyRebuffer()
        }

        override fun getAdjustedPlaybackSpeed(liveOffsetUs: Long, bufferedDurationUs: Long): Float =
            if (!allowTimeStretch) 1.0f else active().getAdjustedPlaybackSpeed(liveOffsetUs, bufferedDurationUs)

        override fun getTargetLiveOffsetUs(): Long = active().targetLiveOffsetUs

        companion object {
            private fun buildDelegate(maxOffsetErrorMs: Long): DefaultLivePlaybackSpeedControl =
                DefaultLivePlaybackSpeedControl.Builder()
                    .setFallbackMinPlaybackSpeed(0.97f)
                    .setFallbackMaxPlaybackSpeed(1.03f)
                    .setMaxLiveOffsetErrorMsForUnitSpeed(maxOffsetErrorMs)
                    .setTargetLiveOffsetIncrementOnRebufferMs(1_000L)
                    .build()
        }
    }

    private class FailFastLoadErrorHandlingPolicy(
        private val maxRetryCount: Int,
        private val retryDelayMs: Long,
    ) : DefaultLoadErrorHandlingPolicy(maxRetryCount) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            if (com.dialbird.app.data.ingest.CredentialTransportException.find(loadErrorInfo.exception) != null) return C.TIME_UNSET
            val status = extractHttpStatusCode(loadErrorInfo.exception)
            if (status != null && status in FAST_FAIL_HTTP_STATUSES) {
                return C.TIME_UNSET
            }
            return if (loadErrorInfo.errorCount <= maxRetryCount) retryDelayMs else C.TIME_UNSET
        }

        override fun getMinimumLoadableRetryCount(dataType: Int): Int = maxRetryCount
    }

    private class DolbyVisionFallbackMediaCodecSelector(
        private val delegate: MediaCodecSelector,
    ) : MediaCodecSelector {
        override fun getDecoderInfos(
            mimeType: String,
            requiresSecureDecoder: Boolean,
            requiresTunnelingDecoder: Boolean,
        ) = if (mimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
            delegate.getDecoderInfos(MimeTypes.VIDEO_H265, requiresSecureDecoder, requiresTunnelingDecoder)
                .ifEmpty { delegate.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder) }
        } else {
            delegate.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        }
    }

    private class HardwareOnlyVideoMediaCodecSelector : MediaCodecSelector {
        override fun getDecoderInfos(
            mimeType: String,
            requiresSecureDecoder: Boolean,
            requiresTunnelingDecoder: Boolean,
        ) = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            .let { infos ->
                if (!mimeType.startsWith("video/", ignoreCase = true)) {
                    infos
                } else {
                    infos.filterNot { info ->
                        info.softwareOnly ||
                            info.name.startsWith("OMX.google.", ignoreCase = true) ||
                            info.name.startsWith("c2.android.", ignoreCase = true)
                    }
                }
            }
    }

    private class SoftwarePreferringMediaCodecSelector : MediaCodecSelector {
        override fun getDecoderInfos(
            mimeType: String,
            requiresSecureDecoder: Boolean,
            requiresTunnelingDecoder: Boolean,
        ) = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
            .let { infos ->
                if (!mimeType.startsWith("video/", ignoreCase = true) || infos.size <= 1) {
                    infos
                } else {
                    val swFirst = infos.filter { info ->
                        info.softwareOnly ||
                            info.name.startsWith("OMX.google.", ignoreCase = true) ||
                            info.name.startsWith("c2.android.", ignoreCase = true)
                    }
                    val hwRest = infos.filterNot { it in swFirst }
                    (swFirst + hwRest).ifEmpty { infos }
                }
            }
    }

    internal class StereoDownmixAudioProcessor : BaseAudioProcessor() {
        private var inputChannels = 2
        private var pendingBytes = ByteArray(16)
        private var pendingLen = 0

        override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
                throw UnhandledAudioFormatException(inputAudioFormat)
            }
            if (inputAudioFormat.channelCount <= 2) {
                pendingLen = 0
                return AudioFormat.NOT_SET
            }
            inputChannels = inputAudioFormat.channelCount
            val bytesPerFrame = inputChannels * 2
            if (pendingBytes.size < bytesPerFrame) {
                pendingBytes = ByteArray(bytesPerFrame)
            }
            pendingLen = 0
            return AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
        }

        override fun onFlush() {
            pendingLen = 0
        }

        override fun onReset() {
            pendingLen = 0
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            if (!inputBuffer.hasRemaining()) return
            val ch = inputChannels.coerceAtLeast(3)
            val bytesPerInputFrame = ch * 2
            if (pendingBytes.size < bytesPerInputFrame) {
                pendingBytes = ByteArray(bytesPerInputFrame)
            }
            val totalBytes = pendingLen + inputBuffer.remaining()
            val totalFrames = totalBytes / bytesPerInputFrame
            if (totalFrames <= 0) {
                val rem = inputBuffer.remaining()
                if (rem > 0) {
                    inputBuffer.get(pendingBytes, pendingLen, rem)
                    pendingLen += rem
                }
                return
            }

            val order = inputBuffer.order()
            val out = replaceOutputBuffer(totalFrames * 4).order(order)
            if (pendingLen > 0) {
                val need = bytesPerInputFrame - pendingLen
                inputBuffer.get(pendingBytes, pendingLen, need)
                pendingLen = 0
                val pBuf = ByteBuffer.wrap(pendingBytes, 0, bytesPerInputFrame).order(order)
                downmixFrame(pBuf, ch, out)
            }
            val directFrames = inputBuffer.remaining() / bytesPerInputFrame
            for (i in 0 until directFrames) {
                downmixFrame(inputBuffer, ch, out)
            }
            val tail = inputBuffer.remaining()
            if (tail > 0) {
                inputBuffer.get(pendingBytes, 0, tail)
                pendingLen = tail
            }
            out.flip()
        }

        private fun downmixFrame(src: ByteBuffer, ch: Int, dst: ByteBuffer) {
            val s0 = src.short.toInt()
            val s1 = src.short.toInt()
            val s2 = src.short.toInt()
            val s3 = if (ch >= 4) src.short.toInt() else 0
            val s4 = if (ch >= 5) src.short.toInt() else 0
            val s5 = if (ch >= 6) src.short.toInt() else 0
            val s6 = if (ch >= 7) src.short.toInt() else 0
            val s7 = if (ch >= 8) src.short.toInt() else 0
            for (extra in 8 until ch) {
                src.short
            }

            val rawL: Float
            val rawR: Float
            val normGain: Float
            when (ch) {
                3 -> { // 3.0: FL, FR, FC
                    rawL = s0 + 0.707f * s2
                    rawR = s1 + 0.707f * s2
                    normGain = 1f / 1.707f
                }
                4 -> { // 4.0 Quad: FL, FR, RL, RR
                    rawL = s0 + 0.707f * s2
                    rawR = s1 + 0.707f * s3
                    normGain = 1f / 1.707f
                }
                5 -> { // 5.0: FL, FR, FC, RL, RR
                    rawL = s0 + 0.707f * s2 + 0.707f * s3
                    rawR = s1 + 0.707f * s2 + 0.707f * s4
                    normGain = 1f / 2.414f
                }
                6 -> { // 5.1: FL, FR, FC, LFE, RL, RR
                    rawL = s0 + 0.707f * s2 + 0.5f * s3 + 0.707f * s4
                    rawR = s1 + 0.707f * s2 + 0.5f * s3 + 0.707f * s5
                    normGain = 1f / 2.914f
                }
                7 -> { // 6.1: FL, FR, FC, LFE, BC, RL, RR
                    rawL = s0 + 0.707f * s2 + 0.5f * s3 + 0.5f * s4 + 0.707f * s5
                    rawR = s1 + 0.707f * s2 + 0.5f * s3 + 0.5f * s4 + 0.707f * s6
                    normGain = 1f / 3.414f
                }
                else -> { // 7.1+: FL, FR, FC, LFE, RL, RR, SL, SR
                    rawL = s0 + 0.707f * s2 + 0.5f * s3 + 0.5f * s4 + 0.5f * s6
                    rawR = s1 + 0.707f * s2 + 0.5f * s3 + 0.5f * s5 + 0.5f * s7
                    normGain = 1f / 3.207f
                }
            }

            val lMix = (rawL * normGain).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            val rMix = (rawR * normGain).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            dst.putShort(lMix)
            dst.putShort(rMix)
        }
    }

    companion object {
        fun isFfmpegAudioAvailable(): Boolean = runCatching {
            Class.forName("androidx.media3.decoder.ffmpeg.FfmpegLibrary")
            true
        }.getOrDefault(false)

        const val RECORDING_HANDOFF = "Watching paused for recording. You can watch again when a connection is free."
        const val RECORDING_HANDOFF_CODE = "RECORDING_HANDOFF"
        /** Custom session command behind the media notification / system-controls Stop button. */
        const val SESSION_COMMAND_STOP = "com.dialbird.app.session.STOP"
        const val MAX_LIVE_BACK_BUFFER_MS = 120_000
        const val MIN_PLAYBACK_SPEED = 0.5f
        const val MAX_PLAYBACK_SPEED = 2.0f

        // ITU-T T.35 Samsung/SMPTE ST 2094-40 HDR10+ application header: country=0xB5, provider=0x003C, app=0x0001, ver=0x04
        private val SMPTE_2094_40_SIGNATURE = byteArrayOf(
            0xB5.toByte(), 0x00, 0x3C, 0x00, 0x01, 0x04,
        )
        private val DOLBY_VISION_CODEC_PREFIXES = setOf("dvhe", "dvh1", "dvav", "dva1", "dav1")

        fun detectHdrFormat(videoFormat: Format?): String {
            if (videoFormat == null) return "SDR"
            val mime = videoFormat.sampleMimeType.orEmpty().trim()
            val codecsLower = videoFormat.codecs.orEmpty().trim().lowercase(Locale.US)
            if (mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true) ||
                mime.equals("video/dolby-vision", ignoreCase = true) ||
                hasDolbyVisionCodec(codecsLower)
            ) {
                return "Dolby Vision"
            }
            val transfer = videoFormat.colorInfo?.colorTransfer ?: Format.NO_VALUE
            return when (transfer) {
                C.COLOR_TRANSFER_ST2084 -> if (hasHdr10PlusIndicators(videoFormat, codecsLower)) "HDR10+" else "HDR10"
                C.COLOR_TRANSFER_HLG -> "HLG"
                else -> "SDR"
            }
        }

        private fun hasDolbyVisionCodec(codecsLower: String): Boolean {
            if (codecsLower.isEmpty()) return false
            return codecsLower.split(',', ' ', ';').any { raw ->
                val tok = raw.trim()
                if (tok.isEmpty()) false
                else tok.substringBefore('.') in DOLBY_VISION_CODEC_PREFIXES
            }
        }

        private fun hasHdr10PlusIndicators(videoFormat: Format, codecsLower: String): Boolean {
            val labelLower = videoFormat.label.orEmpty().lowercase(Locale.US)
            fun textHasHdr10Plus(text: String): Boolean =
                "hdr10+" in text || "hdr10plus" in text || "2094-40" in text || "2094_40" in text || "smpte2094" in text || "st2094" in text
            if (textHasHdr10Plus(codecsLower) || textHasHdr10Plus(labelLower)) return true
            val isHdr10PlusCapableCodec = codecsLower.contains("av01") ||
                codecsLower.contains("hev1") ||
                codecsLower.contains("hvc1")
            if (isHdr10PlusCapableCodec && ("hdr10p" in codecsLower || "+2094" in codecsLower)) {
                return true
            }
            val metadata = videoFormat.metadata
            if (metadata != null) {
                for (i in 0 until metadata.length()) {
                    if (textHasHdr10Plus(metadata.get(i).toString().lowercase(Locale.US))) {
                        return true
                    }
                }
            }
            val hdrStatic = videoFormat.colorInfo?.hdrStaticInfo
            if (hdrStatic != null && containsSubsequence(hdrStatic, SMPTE_2094_40_SIGNATURE)) {
                return true
            }
            for (initBytes in videoFormat.initializationData) {
                if (containsSubsequence(initBytes, SMPTE_2094_40_SIGNATURE)) {
                    return true
                }
            }
            return false
        }

        private fun containsSubsequence(haystack: ByteArray, needle: ByteArray): Boolean {
            if (needle.isEmpty() || haystack.size < needle.size) return false
            outer@ for (i in 0..(haystack.size - needle.size)) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return true
            }
            return false
        }

        internal enum class LiveEdgeJumpAction {
            SEEK_DEFAULT,
            SEEK_TO_BUFFERED_HEAD,
            RESUME_AT_EDGE,
            REPREPARE,
        }

        internal fun computeLiveBehindOffsetMs(
            currentLiveOffsetMs: Long,
            durationMs: Long,
            currentPositionMs: Long,
            bufferedPositionMs: Long,
        ): Long {
            if (currentLiveOffsetMs != C.TIME_UNSET && currentLiveOffsetMs >= -5_000L) {
                return currentLiveOffsetMs.coerceAtLeast(0L)
            }
            val pos = currentPositionMs.coerceAtLeast(0L)
            if (durationMs != C.TIME_UNSET && durationMs > 0L && durationMs > pos) {
                return (durationMs - pos).coerceAtLeast(0L)
            }
            // Progressive MPEG-TS live streams have TIME_UNSET duration and liveOffset; measure buffered ahead distance.
            if (bufferedPositionMs != C.TIME_UNSET && bufferedPositionMs > pos) {
                return (bufferedPositionMs - pos).coerceAtLeast(0L)
            }
            return 0L
        }

        internal fun planJumpToLiveEdge(
            isDynamicLiveWindow: Boolean,
            isSeekable: Boolean,
            isReady: Boolean,
            currentPositionMs: Long,
            bufferedPositionMs: Long,
            pausedDurationMs: Long = 0L,
        ): LiveEdgeJumpAction {
            if (isDynamicLiveWindow) return LiveEdgeJumpAction.SEEK_DEFAULT
            val pos = currentPositionMs.coerceAtLeast(0L)
            val target = (bufferedPositionMs - 500L).coerceAtLeast(pos)
            return when {
                pausedDurationMs >= 4_000L &&
                    (!isSeekable || bufferedPositionMs == C.TIME_UNSET || (bufferedPositionMs - pos) < pausedDurationMs - 4_000L) ->
                    LiveEdgeJumpAction.REPREPARE
                isSeekable && bufferedPositionMs != C.TIME_UNSET && target > pos + 500L ->
                    LiveEdgeJumpAction.SEEK_TO_BUFFERED_HEAD
                isReady && bufferedPositionMs != C.TIME_UNSET && (bufferedPositionMs - pos) <= 4_000L ->
                    LiveEdgeJumpAction.RESUME_AT_EDGE
                else -> LiveEdgeJumpAction.REPREPARE
            }
        }

        fun classifyErrorCode(error: Throwable?): PlaybackErrorCode = when {
            error == null -> PlaybackErrorCode.NONE
            com.dialbird.app.data.ingest.CredentialTransportException.find(error) != null -> PlaybackErrorCode.TRANSPORT_BLOCKED
            isCodecResourceExhausted(error) -> PlaybackErrorCode.CODEC_EXHAUSTED
            else -> PlaybackErrorCode.UNAVAILABLE
        }

        internal fun withOriginHeaders(request: Request, origin: HttpUrl?, headers: Map<String, String>): Request {
            val url = request.url
            if (headers.isEmpty() || origin == null || origin.scheme != url.scheme ||
                origin.host != url.host || origin.port != url.port) return request
            return request.newBuilder().apply {
                headers.forEach { (name, value) -> header(name, value) }
            }.build()
        }

        private val FAST_FAIL_HTTP_STATUSES = setOf(401, 403, 404, 410, 429, 451, 458, 509)
        private val STANDARD_RATES = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 47.952f, 50f, 59.94f, 60f, 119.88f, 120f)

        fun snapStandardRefreshRate(rawFps: Float): Float {
            if (rawFps <= 1f || rawFps.isNaN()) return 0f
            var best = 0f
            var bestDiff = Float.MAX_VALUE
            for (cand in STANDARD_RATES) {
                val d = abs(rawFps - cand)
                if (d < bestDiff) {
                    bestDiff = d
                    best = cand
                }
            }
            return if (bestDiff <= 0.6f) best else rawFps.coerceIn(15f, 240f)
        }

        fun inferFormatFromUrl(url: String, isLive: Boolean): StreamFormat {
            val path = url.substringBefore('?').lowercase(Locale.US)
            return when {
                path.endsWith(".m3u8") || "type=m3u8" in url.lowercase(Locale.US) || "output=hls" in url.lowercase(Locale.US) ->
                    StreamFormat.HLS
                path.endsWith(".mpd") -> StreamFormat.DASH
                path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".mov") || path.endsWith(".webm") || path.endsWith(".avi") ->
                    StreamFormat.PROGRESSIVE_GENERIC
                !isLive && !path.endsWith(".ts") -> StreamFormat.PROGRESSIVE_GENERIC
                else -> StreamFormat.PROGRESSIVE_TS
            }
        }

        fun alternateLiveFormat(current: StreamFormat): StreamFormat = when (current) {
            StreamFormat.PROGRESSIVE_TS, StreamFormat.AUTO -> StreamFormat.HLS
            StreamFormat.HLS -> StreamFormat.PROGRESSIVE_TS
            else -> StreamFormat.HLS
        }

        fun httpResponse(error: Throwable?): HttpDataSource.InvalidResponseCodeException? {
            var cause = error
            repeat(12) {
                val current = cause ?: return null
                if (current is HttpDataSource.InvalidResponseCodeException) return current
                cause = current.cause
            }
            return null
        }

        fun extractHttpStatusCode(error: Throwable?): Int? = httpResponse(error)?.responseCode

        fun isUnrecognizedFormatError(error: Throwable?): Boolean {
            var cur = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is UnrecognizedInputFormatException) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        fun isAudioDecoderError(error: PlaybackException): Boolean {
            if (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
            ) {
                return true
            }
            if (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
            ) {
                val msg = buildString {
                    var c: Throwable? = error
                    var d = 0
                    while (c != null && d < 6) {
                        append(c.message.orEmpty()).append(' ')
                        c = c.cause
                        d++
                    }
                }.lowercase(Locale.US)
                if ("audio" in msg || "ac3" in msg || "eac3" in msg || "ec-3" in msg || "dolby" in msg || "mp2" in msg) {
                    return true
                }
            }
            return false
        }

        fun hasSoftwareVideoDecoder(): Boolean = runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            list.any { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.startsWith("video/", ignoreCase = true) } &&
                    ((android.os.Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly) ||
                        info.name.startsWith("OMX.google.", ignoreCase = true) ||
                        info.name.startsWith("c2.android.", ignoreCase = true) ||
                        info.name.contains(".sw.", ignoreCase = true))
            }
        }.getOrDefault(true)

        fun isDecoderFailure(error: Throwable?): Boolean {
            val pex = error as? PlaybackException ?: return false
            return pex.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                pex.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                pex.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                isAudioDecoderError(pex) ||
                isCodecResourceExhausted(pex)
        }

        fun isCodecResourceExhausted(error: Throwable?): Boolean {
            var cur = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is MediaCodec.CodecException &&
                    (cur.isTransient ||
                        cur.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
                        cur.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED)
                ) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }
    }
}
