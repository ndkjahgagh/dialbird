package com.dialbird.app.player

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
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
import androidx.media3.common.TrackSelectionParameters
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
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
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
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaMetadata
import androidx.media3.common.ParserException
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.source.chunk.Chunk
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.dialbird.app.R
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.recording.PlexSmbDataSourceFactory
import com.dialbird.app.recording.PlexSmbMedia3DataSource
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SmbDataSourceFactory
import com.dialbird.app.recording.SmbLoopbackHttpProxy
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.suyashbelekar.exoplayerhdrutils.exoplayer.source.HdrCompatMediaSourceFactory
import com.suyashbelekar.exoplayerhdrutils.video.transformers.DoviStrategy
import com.suyashbelekar.exoplayerhdrutils.video.transformers.Hdr10PlusStrategy
import com.suyashbelekar.exoplayerhdrutils.video.transformers.TransformStrategy
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.dialbird.app.recording.SavedRecordingDataSourceFactory
import com.dialbird.app.recording.StreamCapacity
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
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

/**
 * Pure coalescing scheduler for rapid D-pad/scrubber seeks: dispatches an isolated first seek
 * immediately, then coalesces rapid subsequent seeks inside [coalesceWindowMs] to the final target.
 */
internal class SeekCoalescer(
    private val coalesceWindowMs: Long = 100L,
) {
    sealed class Plan {
        data class Immediate(val positionMs: Long) : Plan()
        data class Deferred(val positionMs: Long, val delayMs: Long) : Plan()
    }

    private var lastDispatchElapsedMs: Long = Long.MIN_VALUE
    var pendingPositionMs: Long? = null
        private set

    fun enqueueSeek(positionMs: Long, nowElapsedMs: Long): Plan {
        val safePos = positionMs.coerceAtLeast(0L)
        val elapsedSinceLast = if (lastDispatchElapsedMs == Long.MIN_VALUE) {
            Long.MAX_VALUE
        } else {
            nowElapsedMs - lastDispatchElapsedMs
        }
        return if (pendingPositionMs == null && elapsedSinceLast >= coalesceWindowMs) {
            lastDispatchElapsedMs = nowElapsedMs
            Plan.Immediate(safePos)
        } else {
            pendingPositionMs = safePos
            val delay = (coalesceWindowMs - elapsedSinceLast.coerceAtLeast(0L)).coerceIn(20L, coalesceWindowMs)
            Plan.Deferred(safePos, delay)
        }
    }

    fun consumePending(nowElapsedMs: Long): Long? {
        val pos = pendingPositionMs ?: return null
        pendingPositionMs = null
        lastDispatchElapsedMs = nowElapsedMs
        return pos
    }

    fun reset() {
        pendingPositionMs = null
        lastDispatchElapsedMs = Long.MIN_VALUE
    }
}

/**
 * Sliding-window detector for HFR (>=48fps) dropped-frame bursts inside [windowMs].
 */
internal class HfrDropBurstDetector(
    private val windowMs: Long = 3_000L,
    private val burstThresholdFrames: Int = 15,
    private val cooldownMs: Long = 6_000L,
) {
    private data class Sample(val atElapsedMs: Long, val dropped: Int)

    private val samples = ArrayDeque<Sample>()
    private var lastTriggerElapsedMs: Long = Long.MIN_VALUE

    fun recordDrops(nowElapsedMs: Long, droppedFrames: Int, streamFps: Float): Boolean {
        if (droppedFrames <= 0 || streamFps < 48f) return false
        samples.addLast(Sample(nowElapsedMs, droppedFrames))
        while (samples.isNotEmpty() && nowElapsedMs - samples.first().atElapsedMs > windowMs) {
            samples.removeFirst()
        }
        val total = samples.sumOf { it.dropped }
        if (total < burstThresholdFrames) return false
        if (lastTriggerElapsedMs != Long.MIN_VALUE && nowElapsedMs - lastTriggerElapsedMs < cooldownMs) {
            return false
        }
        lastTriggerElapsedMs = nowElapsedMs
        samples.clear()
        return true
    }

    fun reset() {
        samples.clear()
        lastTriggerElapsedMs = Long.MIN_VALUE
    }
}

/**
 * Detects frozen `AudioTrack.getPlaybackHeadPosition()` stalls (> [stallThresholdMs] while actively
 * writing in `PLAYSTATE_PLAYING`), escalating from `FLUSH_REPRIME` to `RECREATE_OR_LPCM_FALLBACK`.
 */
internal class AudioTrackStallDetector(
    private val stallThresholdMs: Long = 200L,
) {
    enum class Action {
        NONE,
        FLUSH_REPRIME,
        RECREATE_OR_LPCM_FALLBACK,
    }

    private var lastHeadPos: Int = -1
    private var lastProgressElapsedMs: Long = Long.MIN_VALUE
    private var flushAttemptedForCurrentStall: Boolean = false

    @Synchronized
    fun observe(
        headPosition: Int,
        isPlaying: Boolean,
        isActivelyWriting: Boolean,
        nowElapsedMs: Long,
    ): Action {
        if (!isPlaying || !isActivelyWriting) {
            lastHeadPos = headPosition
            lastProgressElapsedMs = Long.MIN_VALUE
            flushAttemptedForCurrentStall = false
            return Action.NONE
        }
        if (lastProgressElapsedMs == Long.MIN_VALUE || headPosition != lastHeadPos) {
            lastHeadPos = headPosition
            lastProgressElapsedMs = nowElapsedMs
            flushAttemptedForCurrentStall = false
            return Action.NONE
        }
        val stalledMs = nowElapsedMs - lastProgressElapsedMs
        if (stalledMs <= stallThresholdMs) {
            return Action.NONE
        }
        return if (!flushAttemptedForCurrentStall) {
            flushAttemptedForCurrentStall = true
            lastProgressElapsedMs = nowElapsedMs
            Action.FLUSH_REPRIME
        } else {
            lastProgressElapsedMs = nowElapsedMs
            Action.RECREATE_OR_LPCM_FALLBACK
        }
    }

    @Synchronized
    fun reset() {
        lastHeadPos = -1
        lastProgressElapsedMs = Long.MIN_VALUE
        flushAttemptedForCurrentStall = false
    }
}

@OptIn(UnstableApi::class)
class IptvPlayerPool(
    context: Context,
) {
    internal val appContext: Context = context.applicationContext
    private val context: Context
        get() = appContext

    init {
        registerActivePool(this)
    }

    internal interface SlotEventObserver {
        fun onSlotUpdated(slotIndex: Int) = Unit
        fun onSlotCuesChanged(slotIndex: Int, cues: List<Cue>) = Unit
        fun onSlotError(slotIndex: Int, errorCode: PlaybackErrorCode, message: String?) = Unit
        fun onSlotRemoved(slotIndex: Int) = Unit
    }

    private val slotEventObservers = java.util.concurrent.CopyOnWriteArrayList<SlotEventObserver>()

    internal fun addSlotEventObserver(observer: SlotEventObserver) {
        slotEventObservers.addIfAbsent(observer)
    }

    internal fun removeSlotEventObserver(observer: SlotEventObserver) {
        slotEventObservers.remove(observer)
    }

    private fun notifySlotUpdated(slotIndex: Int) {
        slotEventObservers.forEach { it.onSlotUpdated(slotIndex) }
    }

    private fun notifySlotError(slotIndex: Int, errorCode: PlaybackErrorCode, message: String?) {
        slotEventObservers.forEach { it.onSlotError(slotIndex, errorCode, message) }
    }
    internal class InMemoryPlaybackCookieJar : CookieJar {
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

    /** Configures a 256 KiB TCP receive buffer on OkHttp sockets for high-bitrate 4K VOD remuxes. */
    private class HighThroughputSocketFactory(
        private val receiveBufferBytes: Int = OKHTTP_SOCKET_RECEIVE_BUFFER_BYTES,
    ) : SocketFactory() {
        private val delegate: SocketFactory = getDefault()

        private fun configure(socket: Socket): Socket = socket.apply {
            runCatching { receiveBufferSize = receiveBufferBytes }
        }

        override fun createSocket(): Socket = configure(delegate.createSocket())
        override fun createSocket(host: String?, port: Int): Socket =
            configure(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            configure(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket =
            configure(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            configure(delegate.createSocket(address, port, localAddress, localPort))
    }

    private val sharedOkHttpClient: OkHttpClient by lazy {
        IptvHttpClient.sharedBaseClient.newBuilder()
            .socketFactory(HighThroughputSocketFactory(OKHTTP_SOCKET_RECEIVE_BUFFER_BYTES))
            .cookieJar(playbackCookieJar)
            .addNetworkInterceptor(PlaylistCookieMergeInterceptor)
            .eventListenerFactory { call -> call.request().tag(ViewerTransport::class.java) ?: okhttp3.EventListener.NONE }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(14, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Volatile
    var plexSmbConfigProvider: (() -> PlexConfig?)? = null

    @Volatile
    var fallbackSmbDvrConfigProvider: (() -> SmbDvrConfig?)? = null

    @Volatile
    internal var smbPrePlaybackProber: (suspend (String) -> PlexSmbProbeResult)? = null

    private val smbLoopbackProxyLock = Any()
    @Volatile
    private var smbLoopbackProxyInstance: SmbLoopbackHttpProxy? = null

    private fun getOrCreateSmbLoopbackProxy(): SmbLoopbackHttpProxy {
        smbLoopbackProxyInstance?.let { return it }
        return synchronized(smbLoopbackProxyLock) {
            smbLoopbackProxyInstance ?: SmbLoopbackHttpProxy().also { smbLoopbackProxyInstance = it }
        }
    }

    internal fun resolvePlexConfigOffMain(): PlexConfig? {
        plexSmbConfigProvider?.let { return runCatching { it.invoke() }.getOrNull() }
        return runCatching { CredentialStore.getInstance(context).getPlexConfig() }.getOrNull()
    }

    internal fun resolveFallbackSmbDvrConfigOffMain(): SmbDvrConfig? {
        fallbackSmbDvrConfigProvider?.let { return runCatching { it.invoke() }.getOrNull() }
        return runCatching { CredentialStore.getInstance(context).getSmbDvrConfig() }.getOrNull()
    }

    suspend fun probeSmbTargetOffMain(
        uriString: String,
        timeoutMs: Long = PlexSmbProber.DEFAULT_PROBE_TIMEOUT_MS,
    ): PlexSmbProbeResult {
        smbPrePlaybackProber?.let { custom ->
            return withContext(Dispatchers.IO) { custom(uriString) }
        }
        return PlexSmbProber.probeOffMain(
            uriString = uriString,
            plexConfigProvider = ::resolvePlexConfigOffMain,
            fallbackSmbDvrConfigProvider = ::resolveFallbackSmbDvrConfigOffMain,
            timeoutMs = timeoutMs,
        )
    }

    /**
     * Probes an SMB target off the main thread and registers a bounded localhost Range-streaming
     * proxy route suitable for `libmpv` or HTTP-only consumers, returning `null` if unreachable.
     */
    suspend fun resolveSmbLoopbackUrlOffMain(
        smbUri: String,
        timeoutMs: Long = PlexSmbProber.DEFAULT_PROBE_TIMEOUT_MS,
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
        return getOrCreateSmbLoopbackProxy().registerTarget(cfg, parsed.relativePath)
    }

    fun revokeSmbLoopbackUrl(proxyUrl: String?) {
        smbLoopbackProxyInstance?.revokeUrl(proxyUrl)
    }

    private val slotBitstreamForceFailed = HashMap<Int, Boolean>()
    private val slotTunnelingFailed = HashMap<Int, Boolean>()
    private val slotHdrFallbackAttempted = HashMap<Int, Boolean>()
    private val slotStripHdr10Plus = HashMap<Int, Boolean>()
    private val slotHdrForceMode = HashMap<Int, DoviProfile7Mode>()
    private val slotAudioGainPercentMap = HashMap<Int, AtomicInteger>()
    private val slotLastAudioSignature = HashMap<Int, String>()

    private val audioSyncOffsetUs = AtomicLong(0L)
    private val captionOffsetUs = AtomicLong(0L)
    private val broadcastLoudnessModeRef = AtomicReference(BroadcastLoudnessMode.OFF)

    @Volatile
    private var latestAudioCapabilitiesSig: Int = 0
    @Volatile
    private var latestBluetoothAudioActive: Boolean = false
    @Volatile
    private var audioCapabilitiesReceiver: AudioCapabilitiesReceiver? = null
    @Volatile
    private var audioDeviceCallback: AudioDeviceCallback? = null
    @Volatile
    private var audioReceiverRegistered = false
    @Volatile
    private var poolReleased = false
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var pendingAudioReceiverRunnable: Runnable? = null
    @Volatile
    private var pendingAudioHotplugRunnable: Runnable? = null
    @Volatile
    private var boundAssOverlayController: AssOverlayController? = null
    @Volatile
    private var lastMultiViewLayoutParams: MultiViewLayoutSnapshot? = null
    @Volatile
    private var poolScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)

    private data class MultiViewLayoutSnapshot(
        val layout: String,
        val focusedSlotIndex: Int,
        val tileCount: Int,
        val smartScalingEnabled: Boolean,
    )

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
        @Volatile var released: Boolean = false,
        @Volatile var frameListener: VideoFrameMetadataListener? = null,
        @Volatile var audioGainPercent: Int = PlaybackConstants.MIN_AUDIO_GAIN_PERCENT,
        @Volatile var doviProfile7Mode: DoviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1,
        @Volatile var pgsHdrBrightnessPercent: Int = PlayerEngineConfig().clampedPgsHdrBrightnessPercent,
        @Volatile var bitstreamPassthroughActive: Boolean = false,
        @Volatile var bitstreamForceFailed: Boolean = false,
        @Volatile var tunnelingActive: Boolean = false,
        @Volatile var smbFallbackAttempted: Boolean = false,
        @Volatile var fallbackHttpUrl: String? = null,
        @Volatile var lastStartPositionMs: Long = C.TIME_UNSET,
        @Volatile var lastPositionMs: Long = C.TIME_UNSET,
        @Volatile var activeSmbProxyUrl: String? = null,
        @Volatile var audioUnderrunCount: Int = 0,
        @Volatile var rebufferCount: Int = 0,
        @Volatile var hfrDropBurstCount: Int = 0,
        @Volatile var stripHdr10PlusSei: Boolean = false,
        @Volatile var mpvRouteNotificationSent: Boolean = false,
        @Volatile var audioPipelineSignature: String = "",
    ) {
        @Volatile internal var currentResolutionTier: VideoResolutionTier? = null
        internal var transport: ViewerTransport? = null
        internal var lastEngineConfig: PlayerEngineConfig = PlayerEngineConfig()
        internal var lastEnableMediaSession: Boolean = false
        internal var lastPlaybackRequest: ResolvedPlaybackRequest? = null
        internal var lastForcedFormat: StreamFormat = StreamFormat.AUTO
        internal var lastIsVodReplay: Boolean = false
        internal var lastSubtitleConfigurations: List<MediaItem.SubtitleConfiguration> = emptyList()
        internal var subtitlesDisabled: Boolean = false
        internal var lastBypassVodDiskCache: Boolean = false
        val renderedChannel = androidx.compose.runtime.mutableStateOf<String?>(null)
        val displayAspectRatioState = androidx.compose.runtime.mutableFloatStateOf(16f / 9f)
        internal var audioConfirmed = false
        internal var hasReachedReady = false
        internal var mediaBytes = AtomicLong()
        @Volatile internal var emptyHttpResponse = false
        internal var trackedAudio = AtomicReference<AudioTrack?>()
        internal var radioConfirmed = false
        internal var radioCheck: Runnable? = null
        internal val bitrateEstimator = StreamBitrateEstimator { android.os.SystemClock.elapsedRealtime() }
        internal var loudnessEnhancer: LoudnessEnhancer? = null
        internal var loudnessAudioSessionId: Int = C.AUDIO_SESSION_ID_UNSET
        internal var loudnessProcessor: BroadcastLoudnessAudioProcessor? = null
        internal var assHandler: AssHandler? = null
        internal val hfrDropBurstDetector = HfrDropBurstDetector()
        internal val seekCoalescer = SeekCoalescer()
        internal val audioTrackStallDetector = AudioTrackStallDetector()
        internal var pendingSeekRunnable: Runnable? = null
        internal var scrubbingOffRunnable: Runnable? = null
        internal var blackScreenWatchdogRunnable: Runnable? = null
        internal var frameWatchdog: Runnable? = null
        internal var renderedSurface: android.view.Surface? = null
        internal var tileView: WeakReference<View>? = null
        internal val tileOutput = Media3TileOutput()
        internal var videoOutputGuard = VideoOutputGuard()
        internal var lastAudioSinkRef: AudioSink? = null
        internal var activeSpatializerSkipDownmix: Boolean = false
    }

    private val slots = ConcurrentHashMap<Int, ManagedSlot>()
    private var focusedAudioSlot = 0
    private val _slot0NativeCues = MutableStateFlow<List<Cue>>(emptyList())
    val slot0NativeCues: StateFlow<List<Cue>> = _slot0NativeCues.asStateFlow()
    @Volatile
    var isBackgroundAudioOnly: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (Looper.myLooper() == Looper.getMainLooper()) {
                refreshAudioOffloadForAllSlots()
            } else {
                mainHandler.post { refreshAudioOffloadForAllSlots() }
            }
        }
    private val mediaAudioAttributes = buildSlotAudioAttributes(passthroughActive = false, stereoDownmix = false)

    @Volatile
    var onPoolChanged: (() -> Unit)? = null

    /** (slotIndex, width, height, roundedFps, exactFpsFloat, displayAspectRatio) */
    @Volatile
    var onVideoFormatChanged: ((Int, Int, Int, Int, Float, Float) -> Unit)? = null

    @Volatile
    var onFirstVideoFrame: ((Int, String) -> Unit)? = null

    @Volatile
    var onVideoStall: ((Int, String) -> Unit)? = null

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

    fun bindAssOverlayController(controller: AssOverlayController?) {
        boundAssOverlayController = controller
        if (controller != null) {
            slots[0]?.assHandler?.let { handler ->
                controller.bindAssHandler(handler)
            }
        }
    }

    private fun ensureAudioCapabilitiesReceiver() {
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

    private fun cancelPendingAudioHotplug() {
        pendingAudioHotplugRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioHotplugRunnable = null
    }

    private fun onAudioDeviceTopologyChanged() {
        if (poolReleased) return
        DialbirdAudioCapabilities.invalidateDirectAudioProbeCache()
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

    private fun scheduleAudioHotplugRenegotiation(newSig: Int, btActive: Boolean) {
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

    private fun resolveHotplugOrRebuildResumePositionMs(slot: ManagedSlot): Long {
        if (slot.isLiveStream) return C.TIME_UNSET
        val playerPos = slot.player.currentPosition.coerceAtLeast(0L)
        if (playerPos > 0L) return playerPos
        val trackedPos = slot.lastPositionMs
        if (trackedPos > 0L && trackedPos != C.TIME_UNSET) return trackedPos
        val initialStartPos = slot.lastStartPositionMs
        if (initialStartPos > 0L && initialStartPos != C.TIME_UNSET) return initialStartPos
        return 0L
    }

    private fun renegotiateActiveSlotsOnAudioHotplug() {
        if (poolReleased || slots.isEmpty()) return
        for (slotIndex in slots.keys.toList()) {
            val slot = slots[slotIndex] ?: continue
            if (slot.released || slot.isMultiViewMode) continue
            val savedReq = slot.lastPlaybackRequest ?: continue
            val state = slot.player.playbackState
            if ((state == Player.STATE_IDLE && slot.portalJob?.isActive != true) || state == Player.STATE_ENDED) continue
            // Hotplug (HDMI/BT change) gives transient bitstream/tunneling states a clean retry slate.
            slotBitstreamForceFailed.remove(slotIndex)
            slotTunnelingFailed.remove(slotIndex)
            val resumePosMs = resolveHotplugOrRebuildResumePositionMs(slot)
            val wasPlayWhenReady = slot.player.playWhenReady
            val savedConfig = slot.lastEngineConfig
            val enableSession = slot.lastEnableMediaSession
            val isLive = slot.isLiveStream
            val channelId = slot.currentChannelId
            val forcedFmt = slot.lastForcedFormat
            val isVodReplay = slot.lastIsVodReplay
            val subs = slot.lastSubtitleConfigurations
            val bypassCache = slot.lastBypassVodDiskCache
            val savedFallbackUrl = slot.fallbackHttpUrl
            val rebuilt = getOrCreateSlot(
                slotIndex = slotIndex,
                isMultiView = false,
                preferExtensionAudio = slot.preferExtensionAudio,
                enableMediaSession = enableSession,
                config = savedConfig,
                isLiveContent = isLive,
            )
            rebuilt.audioPipelineSignature = computeAudioPipelineSignature(
                isMultiView = false,
                preferExtensionAudio = rebuilt.preferExtensionAudio,
                config = savedConfig,
                btActive = latestBluetoothAudioActive,
                bitstreamForceFailed = false,
            )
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
        }
    }

    private fun refreshAudioOffloadForAllSlots() {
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

    fun releaseUnusedBeforeAllocate(keepSlots: Set<Int>) {
        for (idx in slots.keys.filter { it !in keepSlots }) {
            releaseSlot(idx)
        }
    }

    fun stopStream(slot: ManagedSlot, clearItems: Boolean = true) {
        slot.prepGen++
        cancelBlackScreenWatchdog(slot)
        cancelFrameWatchdog(slot)
        slot.renderedSurface = null
        slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.pendingSeekRunnable = null
        slot.scrubbingOffRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.scrubbingOffRunnable = null
        slot.seekCoalescer.reset()
        slot.hfrDropBurstDetector.reset()
        slot.audioTrackStallDetector.reset()
        runCatching { slot.player.setScrubbingModeEnabled(false) }
        slot.player.volume = 0f
        slot.audioConfirmed = false
        slot.hasReachedReady = false
        slot.firstFrameRendered = false
        slot.audioUnderrunCount = 0
        slot.rebufferCount = 0
        slot.hfrDropBurstCount = 0
        slot.mpvRouteNotificationSent = false
        slot.activeVideoDecoderName = ""
        slot.renderedChannel.value = null
        slot.displayAspectRatio = 16f / 9f
        slot.displayAspectRatioState.floatValue = 16f / 9f
        slot.portalJob?.cancel()
        slot.portalJob = null
        slot.activeSmbProxyUrl?.let { proxyUrl ->
            slot.activeSmbProxyUrl = null
            revokeSmbLoopbackUrl(proxyUrl)
        }
        slot.frameListener?.let { fl ->
            runCatching { slot.player.clearVideoFrameMetadataListener(fl) }
            slot.frameListener = null
        }
        slot.transport?.retire()
        slot.transport = null
        slot.mediaBytes = AtomicLong()
        slot.emptyHttpResponse = false
        slot.trackedAudio.set(null)
        slot.radioConfirmed = false
        slot.radioCheck?.let { mainHandler.removeCallbacks(it) }
        slot.radioCheck = null
        slot.bitrateEstimator.reset()
        releaseLoudnessEnhancer(slot)
        if (slot.slotIndex == 0) {
            _slot0NativeCues.value = emptyList()
            NativeSubtitleCueBridge.clearIfOwner(this)
            if (slot.assHandler != null) {
                boundAssOverlayController?.clear()
            }
        }
        slot.player.playWhenReady = false
        slot.player.stop()
        if (clearItems) slot.player.clearMediaItems()
        StreamCapacity.device.release(slot)
        if (slots.values.none { it !== slot && it.player.playbackState != Player.STATE_IDLE }) {
            playbackCookieJar.clear()
        }
        notifySlotUpdated(slot.slotIndex)
    }

    fun releaseSlot(slotIndex: Int) {
        val removed = slots.remove(slotIndex) ?: return
        stopStream(removed)
        releaseLoudnessEnhancer(removed)
        removed.assHandler?.let { handler ->
            if (slotIndex == 0) {
                boundAssOverlayController?.bindAssHandler(null)
            } else if (boundAssOverlayController != null) {
                runCatching {
                    handler.renderCallback = null
                    handler.videoTimeCallback = null
                }
            }
            runCatching { handler.release() }
        }
        removed.assHandler = null
        removed.mediaSession?.let { session ->
            // Order matters: detach from MediaPlaybackService (removeSession) first so the service never
            // holds a released session, then release the session, and only then the player it wraps.
            runCatching { BackgroundSessionRegistry.withdraw(session) }
            runCatching { session.release() }
        }
        removed.mediaSession = null
        runCatching { removed.frameListener?.let { removed.player.clearVideoFrameMetadataListener(it) } }
        removed.frameListener = null
        removed.released = true
        runCatching { removed.player.clearVideoSurface() }
        runCatching { removed.player.release() }
        slotEventObservers.forEach { it.onSlotRemoved(slotIndex) }
        onPoolChanged?.invoke()
    }

    internal fun activeSlotIndices(): List<Int> = slots.keys.toList()

    fun releaseMultiViewSlots() {
        focusedAudioSlot = 0
        lastMultiViewLayoutParams = null
        slots.values.filter { it.isMultiViewMode }.map { it.slotIndex }.forEach(::releaseSlot)
    }

    fun releaseAll() {
        focusedAudioSlot = 0
        lastMultiViewLayoutParams = null
        poolReleased = true
        pendingAudioReceiverRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioReceiverRunnable = null
        pendingAudioHotplugRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAudioHotplugRunnable = null
        poolScope.coroutineContext[Job]?.cancel()
        poolScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)
        for (idx in slots.keys.toList()) {
            releaseSlot(idx)
        }
        boundAssOverlayController?.bindAssHandler(null)
        boundAssOverlayController = null
        _slot0NativeCues.value = emptyList()
        NativeSubtitleCueBridge.clearIfOwner(this)
        slotBitstreamForceFailed.clear()
        slotTunnelingFailed.clear()
        slotHdrFallbackAttempted.clear()
        slotStripHdr10Plus.clear()
        slotHdrForceMode.clear()
        slotAudioGainPercentMap.clear()
        slotLastAudioSignature.clear()
        playbackCookieJar.clear()
        LiveTimeshiftCache.releaseAndClear(context)
        synchronized(smbLoopbackProxyLock) {
            runCatching { smbLoopbackProxyInstance?.close() }
            smbLoopbackProxyInstance = null
        }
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
        val devCb = audioDeviceCallback
        audioDeviceCallback = null
        if (devCb != null) {
            val am = context.applicationContext.getSystemService(AudioManager::class.java)
            if (am != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    runCatching { am.unregisterAudioDeviceCallback(devCb) }
                } else {
                    mainHandler.post { runCatching { am.unregisterAudioDeviceCallback(devCb) } }
                }
            }
        }
        unregisterActivePool(this)
    }

    fun handleTrimMemory(level: Int) {
        if (poolReleased) return
        val dispatch = Runnable {
            if (poolReleased) return@Runnable
            for (slot in slots.values) {
                if (!slot.released) {
                    slot.loadControl.shedBuffersForMemoryPressure(level)
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
    }

    fun handleThermalStatusChanged(status: Int) {
        if (poolReleased) return
        val dispatch = Runnable {
            if (poolReleased) return@Runnable
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                val severeCap = if (status >= PowerManager.THERMAL_STATUS_CRITICAL) {
                    MultiViewTileVideoCap(640, 360, 30, 800_000)
                } else {
                    MultiViewTileVideoCap(854, 480, 30, 1_500_000)
                }
                for ((idx, slot) in slots) {
                    if (slot.released || !slot.isMultiViewMode || idx == focusedAudioSlot) continue
                    slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                        .setMaxVideoSize(severeCap.maxWidth, severeCap.maxHeight)
                        .setMaxVideoFrameRate(severeCap.maxFrameRate)
                        .setMaxVideoBitrate(severeCap.maxBitrateBps)
                        .setExceedVideoConstraintsIfNecessary(true)
                        .setForceHighestSupportedBitrate(false)
                        .build()
                }
            } else {
                lastMultiViewLayoutParams?.let { mv ->
                    updateMultiViewTileVideoCaps(
                        layout = mv.layout,
                        focusedSlotIndex = mv.focusedSlotIndex,
                        tileCount = mv.tileCount,
                        smartScalingEnabled = mv.smartScalingEnabled,
                    )
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run() else mainHandler.post(dispatch)
    }

    fun setScrubbingModeEnabled(slotIndex: Int, enabled: Boolean) {
        val slot = slots[slotIndex] ?: return
        if (slot.released) return
        runCatching {
            slot.player.setScrubbingModeEnabled(enabled && !slot.isLiveStream)
        }
    }

    fun seekCoalesced(slotIndex: Int, positionMs: Long) {
        val slot = slots[slotIndex] ?: return
        if (slot.released) return
        val safePos = positionMs.coerceAtLeast(0L)
        if (slot.isLiveStream) {
            slot.player.seekTo(safePos)
            return
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        when (val plan = slot.seekCoalescer.enqueueSeek(safePos, nowMs)) {
            is SeekCoalescer.Plan.Immediate -> {
                slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
                slot.pendingSeekRunnable = null
                slot.player.seekTo(plan.positionMs)
            }
            is SeekCoalescer.Plan.Deferred -> {
                runCatching { slot.player.setScrubbingModeEnabled(true) }
                slot.scrubbingOffRunnable?.let { mainHandler.removeCallbacks(it) }
                slot.pendingSeekRunnable?.let { mainHandler.removeCallbacks(it) }
                val runSeek = Runnable {
                    slot.pendingSeekRunnable = null
                    if (slots[slotIndex] !== slot || slot.released) return@Runnable
                    val finalPos = slot.seekCoalescer.consumePending(android.os.SystemClock.elapsedRealtime())
                    if (finalPos != null) {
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

    fun getAppliedLoudnessGainDb(slotIndex: Int): Float {
        val slot = slots[slotIndex] ?: return 0f
        val proc = slot.loudnessProcessor
        if (proc != null && proc.isConfiguredAndReady()) {
            return proc.measuredAppliedGainDb
        }
        val userGainDb = BroadcastLoudnessDsp.gainPercentToDb(slot.audioGainPercent)
        val modeGainDb = if (broadcastLoudnessModeRef.get() != BroadcastLoudnessMode.OFF) {
            BroadcastLoudnessDsp.linearToDb(BroadcastLoudnessDsp.paramsFor(broadcastLoudnessModeRef.get()).makeupLinear)
        } else {
            0f
        }
        return userGainDb + modeGainDb
    }

    fun getSlot(slotIndex: Int): ManagedSlot? = slots[slotIndex]

    fun updateAudioSyncOffsetMs(offsetMs: Int) {
        audioSyncOffsetUs.set(offsetMs.coerceIn(-1000, 1000) * 1_000L)
    }

    fun updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        broadcastLoudnessModeRef.set(mode)
    }

    fun setAudioGainPercent(slotIndex: Int, percent: Int) {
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
            // Gain > 100% requires local PCM DSP path so BroadcastLoudnessAudioProcessor runs reliably.
            renegotiateSlotInPlaceForAudioChange(slotIndex, slot.lastEngineConfig.copy(audioGainPercent = clamped))
            return
        }
        applyLoudnessEnhancerForSlot(slot, slot.player.audioSessionId)
        notifySlotUpdated(slotIndex)
    }

    private fun releaseLoudnessEnhancer(slot: ManagedSlot) {
        slot.loudnessEnhancer?.let { enhancer ->
            runCatching { enhancer.enabled = false }
            runCatching { enhancer.release() }
        }
        slot.loudnessEnhancer = null
        slot.loudnessAudioSessionId = C.AUDIO_SESSION_ID_UNSET
    }

    private fun applyLoudnessEnhancerForSlot(slot: ManagedSlot, audioSessionId: Int) {
        if (slot.released || slot.isMultiViewMode) {
            releaseLoudnessEnhancer(slot)
            return
        }
        // When BroadcastLoudnessAudioProcessor is actively configured on local PCM, it handles
        // both loudness leveling and >100% gain boost with soft tanh limiting (avoiding double gain).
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
    fun updateCaptionOffsetMs(offsetMs: Long) {
        captionOffsetUs.set(offsetMs.coerceIn(-10_000L, 10_000L) * 1_000L)
    }

    private fun buildRenderersFactory(
        config: PlayerEngineConfig,
        isMultiView: Boolean,
        effectiveExtAudio: Boolean,
        bitstreamForceFailed: Boolean = false,
        forceLocalPcmForDsp: Boolean = false,
        skipClientDownmixForSpatializer: Boolean = false,
        bluetoothAudioActive: Boolean = false,
        syncOffsetRef: AtomicLong = audioSyncOffsetUs,
        gainPercentProvider: () -> Int = { config.clampedAudioGainPercent },
        enableLowLatencyProvider: () -> Boolean = { false },
        stallDetector: AudioTrackStallDetector = AudioTrackStallDetector(),
        trackedAudioTrackRef: AtomicReference<AudioTrack?> = AtomicReference(),
        onLoudnessProcessorCreated: (BroadcastLoudnessAudioProcessor) -> Unit = {},
        onAudioSinkCreated: (AudioSink) -> Unit = {},
        onAudioTrackStallRecover: () -> Unit = {},
        assHandler: AssHandler? = null,
        slotIndex: Int = 0,
        streamGenProvider: () -> Long = { slots[slotIndex]?.prepGen ?: 0L },
    ): RenderersFactory {
        val poolDownmix = config.stereoDownmix && !isMultiView && !skipClientDownmixForSpatializer
        val poolAudioMode = config.audioOutputMode
        val forcePcmOutput = poolDownmix ||
            forceLocalPcmForDsp ||
            poolAudioMode == AudioOutputMode.SOFTWARE_PCM ||
            bitstreamForceFailed ||
            bluetoothAudioActive
        val preferFfmpegAudio = bitstreamForceFailed ||
            forceLocalPcmForDsp ||
            bluetoothAudioActive ||
            (effectiveExtAudio && poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH)
        val extMode = if (preferFfmpegAudio) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        }
        val effectiveAudioCapabilities = DialbirdAudioCapabilities.buildEffectiveAudioCapabilities(
            context = context,
            config = config,
            bitstreamForceFailed = bitstreamForceFailed,
            audioAttributes = mediaAudioAttributes,
            forceLocalPcmForDsp = forceLocalPcmForDsp,
        )
        val baseSelector = when {
            // Honor an explicit software preference before applying the hardware-only grid
            // default. A device with a failing hardware decoder needs a usable escape hatch.
            config.videoDecoderMode == VideoDecoderMode.SOFTWARE -> SoftwarePreferringMediaCodecSelector()
            isMultiView -> HardwareOnlyVideoMediaCodecSelector()
            else -> MediaCodecSelector.DEFAULT
        }
        val supportsDvDisplay = DeviceMediaCapabilities.supportsDolbyVisionDisplay(context)
        val codecSelector = if (supportsDvDisplay) {
            baseSelector
        } else {
            DolbyVisionFallbackMediaCodecSelector(baseSelector)
        }
        val baseFactory = object : DefaultRenderersFactory(context) {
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
                        val guarded = computeGuardedCodecMaxValues(
                            codecName = codecInfo.name,
                            format = format,
                            baseWidth = base.width,
                            baseHeight = base.height,
                            baseInputSize = base.inputSize,
                        )
                        return CodecMaxValues(guarded.width, guarded.height, guarded.inputSize)
                    }

                    override fun getMediaFormat(
                        format: Format,
                        codecMimeType: String,
                        codecMaxValues: CodecMaxValues,
                        codecOperatingRate: Float,
                        deviceNeedsNoPostProcessWorkaround: Boolean,
                        tunnelingAudioSessionId: Int,
                    ): MediaFormat {
                        val mediaFormat = super.getMediaFormat(
                            format,
                            codecMimeType,
                            codecMaxValues,
                            codecOperatingRate,
                            deviceNeedsNoPostProcessWorkaround,
                            tunnelingAudioSessionId,
                        )
                        applyDeviceMediaFormatQuirks(mediaFormat, format)
                        return mediaFormat
                    }

                    override fun canReuseCodec(
                        codecInfo: androidx.media3.exoplayer.mediacodec.MediaCodecInfo,
                        oldFormat: Format,
                        newFormat: Format,
                        allowMediaFormatReplacement: Boolean,
                    ): DecoderReuseEvaluation {
                        val overrideEval = evaluateCodecReuseOverride(codecInfo.name, oldFormat, newFormat)
                        if (overrideEval != null) {
                            return overrideEval
                        }
                        return super.canReuseCodec(codecInfo, oldFormat, newFormat, allowMediaFormatReplacement)
                    }

                    override fun getMediaCodecConfiguration(
                        codecInfo: androidx.media3.exoplayer.mediacodec.MediaCodecInfo,
                        format: Format,
                        crypto: android.media.MediaCrypto?,
                        codecOperatingRate: Float,
                    ): androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Configuration {
                        val cfg = super.getMediaCodecConfiguration(codecInfo, format, crypto, codecOperatingRate)
                        if (Build.VERSION.SDK_INT >= 30 &&
                            enableLowLatencyProvider() &&
                            codecInfo.capabilities?.isFeatureSupported(
                                MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency,
                            ) == true
                        ) {
                            cfg.mediaFormat.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        return cfg
                    }
                }
                out.add(amlogicSafeRenderer)
            }

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: java.util.ArrayList<Renderer>,
            ) {
                val ffmpegRenderer = if (supportsJellyfinFfmpegAudio) {
                    runCatching {
                        androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer(
                            eventHandler,
                            eventListener,
                            audioSink,
                        )
                    }.getOrNull()
                } else {
                    null
                }
                // Defer multichannel clear AAC (>2ch) on MediaCodecAudioRenderer only when the
                // FFmpeg renderer actually supports the exact format (clear, codec enabled, sink OK)
                // so encrypted AAC or unsupported sink/native setups keep the platform renderer eligible.
                val mediaCodecAudioRenderer = object : MediaCodecAudioRenderer(
                    context,
                    codecAdapterFactory,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    audioSink,
                ) {
                    override fun supportsFormat(
                        mediaCodecSelector: MediaCodecSelector,
                        format: Format,
                    ): Int {
                        val ffmpegSupport = ffmpegRenderer?.let { runCatching { it.supportsFormat(format) }.getOrNull() }
                        if (DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(
                                format = format,
                                supportsFfmpeg = supportsJellyfinFfmpegAudio,
                                ffmpegFormatSupport = ffmpegSupport,
                            )
                        ) {
                            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
                        }
                        return super.supportsFormat(mediaCodecSelector, format)
                    }
                }
                if (preferFfmpegAudio && ffmpegRenderer != null) {
                    out.add(ffmpegRenderer)
                    out.add(mediaCodecAudioRenderer)
                } else {
                    out.add(mediaCodecAudioRenderer)
                    if (ffmpegRenderer != null) {
                        out.add(ffmpegRenderer)
                    }
                }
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
                if (!isMultiView && (poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH || bitstreamForceFailed || forceLocalPcmForDsp || bluetoothAudioActive)) {
                    val loudnessProc = BroadcastLoudnessAudioProcessor(
                        modeProvider = { broadcastLoudnessModeRef.get() },
                        gainPercentProvider = gainPercentProvider,
                    )
                    onLoudnessProcessorCreated(loudnessProc)
                    processorList += loudnessProc
                }
                val processors: Array<AudioProcessor> = processorList.toTypedArray()
                val audioTrackProvider = DefaultAudioSink.AudioTrackProvider { audioTrackConfig, attrs, sessionId, ctx ->
                    val track = DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(
                        audioTrackConfig,
                        attrs,
                        sessionId,
                        ctx,
                    )
                    trackedAudioTrackRef.set(track)
                    stallDetector.reset()
                    track
                }
                // Use no-arg DefaultAudioSink.Builder() + setAudioCapabilities(effectiveAudioCapabilities)
                // so DefaultAudioSink does not register an internal AudioCapabilitiesReceiver that would
                // overwrite Dialbird's per-codec passthrough filtering or forced TrueHD eARC profile.
                @Suppress("DEPRECATION")
                val baseSink = DefaultAudioSink.Builder()
                    .setAudioCapabilities(effectiveAudioCapabilities)
                    .setAudioProcessors(processors)
                    .setAudioTrackBufferSizeProvider(DialbirdAudioTrackBufferSizeProvider())
                    .setAudioTrackProvider(audioTrackProvider)
                    .setEnableFloatOutput(
                        enableFloatOutput && !poolDownmix && !forceLocalPcmForDsp &&
                            (poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH || bitstreamForceFailed || bluetoothAudioActive),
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

                    override fun handleBuffer(
                        buffer: ByteBuffer,
                        presentationTimeUs: Long,
                        encodedAccessUnitCount: Int,
                    ): Boolean {
                        val pendingBytes = buffer.remaining()
                        val consumed = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                        val track = trackedAudioTrackRef.get()
                        if (track != null && pendingBytes > 0) {
                            val headPos = runCatching { track.playbackHeadPosition }.getOrDefault(-1)
                            val playing = runCatching { track.playState == AudioTrack.PLAYSTATE_PLAYING }.getOrDefault(false)
                            if (headPos >= 0) {
                                when (
                                    stallDetector.observe(
                                        headPosition = headPos,
                                        isPlaying = playing,
                                        // Accepted writes are progress, even with a batched AC3 playback head.
                                        isActivelyWriting = !consumed && buffer.remaining() == pendingBytes,
                                        nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
                                    )
                                ) {
                                    AudioTrackStallDetector.Action.FLUSH_REPRIME -> {
                                        if (!consumed) {
                                            runCatching { super.flush() }
                                        }
                                    }
                                    AudioTrackStallDetector.Action.RECREATE_OR_LPCM_FALLBACK -> {
                                        stallDetector.reset()
                                        mainHandler.post { onAudioTrackStallRecover() }
                                    }
                                    AudioTrackStallDetector.Action.NONE -> Unit
                                }
                            }
                        }
                        return consumed
                    }

                    override fun flush() {
                        trackedAudioTrackRef.set(null)
                        stallDetector.reset()
                        super.flush()
                    }

                    override fun pause() {
                        stallDetector.reset()
                        super.pause()
                    }

                    override fun reset() {
                        stallDetector.reset()
                        trackedAudioTrackRef.set(null)
                        super.reset()
                    }

                    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                        val raw = super.getCurrentPositionUs(sourceEnded)
                        if (raw == AudioSink.CURRENT_POSITION_NOT_SET) return raw
                        val deltaUs = syncOffsetRef.get()
                        return if (deltaUs == 0L) raw else maxOf(0L, raw + deltaUs)
                    }
                }.also(onAudioSinkCreated)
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
                out.add(
                    CaptionLeadOffsetTextRenderer(
                        delegate = base,
                        captionOffsetUsRef = captionOffsetUs,
                        slotIndex = slotIndex,
                        streamGenProvider = streamGenProvider,
                    ),
                )
            }
        }
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(extMode)
            .setMediaCodecSelector(codecSelector)
        return AssOverlayController.wrapRenderersFactory(baseFactory, assHandler)
    }

    /**
     * Wraps Media3 [TextRenderer] so negative caption offsets advance subtitle presentation time
     * earlier (pulling buffered cues ahead by |offsetMs|), while positive offsets defer to the
     * overlay cue queue so live CEA-608/708 streams delay cleanly too (UI-P1-11).
     * Isolates unexpected subtitle parser [RuntimeException]s inside [render] so malformed captions
     * do not tear down video/audio playback.
     */
    internal class CaptionLeadOffsetTextRenderer(
        private val delegate: Renderer,
        private val captionOffsetUsRef: AtomicLong,
        private val slotIndex: Int = 0,
        private val streamGenProvider: () -> Long = { 0L },
        private val warnLogger: (String, Throwable) -> Unit = { msg, err ->
            runCatching { android.util.Log.w("IptvPlayerPool", msg, err) }
        },
    ) : Renderer by delegate {
        private var lastWarnedStreamGen: Long = Long.MIN_VALUE

        private fun shiftForLead(positionUs: Long): Long {
            val rawOffsetUs = captionOffsetUsRef.get()
            if (rawOffsetUs >= 0L || positionUs == C.TIME_UNSET) return positionUs
            val leadUs = -rawOffsetUs
            return if (positionUs <= Long.MAX_VALUE - leadUs) positionUs + leadUs else Long.MAX_VALUE
        }

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            try {
                delegate.render(shiftForLead(positionUs), elapsedRealtimeUs)
            } catch (e: RuntimeException) {
                val gen = streamGenProvider()
                if (lastWarnedStreamGen != gen) {
                    lastWarnedStreamGen = gen
                    warnLogger(
                        "Isolated subtitle render failure on slot $slotIndex (streamGen=$gen)",
                        e,
                    )
                }
            }
        }

        override fun disable() {
            lastWarnedStreamGen = Long.MIN_VALUE
            delegate.disable()
        }

        override fun reset() {
            lastWarnedStreamGen = Long.MIN_VALUE
            delegate.reset()
        }

        override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
            delegate.resetPosition(shiftForLead(positionUs), sampleStreamIsResetToKeyFrame)
        }

        override fun supportsResetPositionWithoutKeyFrameReset(positionUs: Long): Boolean =
            delegate.supportsResetPositionWithoutKeyFrameReset(shiftForLead(positionUs))
    }

    /** Creates an ExoPlayer for saved recordings (local, SAF, SMB/NAS, or Dispatcharr HTTP) using the same FFmpeg audio/video pipeline. */
    fun createSavedRecordingPlayer(
        config: PlayerEngineConfig,
        smbDataSourceFactory: DataSource.Factory? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
        allowPrivateLan: Boolean = false,
    ): ExoPlayer {
        ensureAudioCapabilitiesReceiver()
        val isolatedOffsetUs = AtomicLong(config.audioSyncOffsetMs.coerceIn(-1000, 1000) * 1_000L)
        val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
        val forceLocalPcmForDsp = config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
            config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
        val skipDownmixForSpatializer = config.stereoDownmix &&
            DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, isTvDevice(context))
        val forcePcm = (config.stereoDownmix && !skipDownmixForSpatializer) ||
            forceLocalPcmForDsp ||
            config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM
        val effectiveExtAudio = config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
            forceLocalPcmForDsp ||
            (forcePcm && supportsJellyfinFfmpegAudio)
        val renderersFactory = buildRenderersFactory(
            config = config,
            isMultiView = false,
            effectiveExtAudio = effectiveExtAudio,
            forceLocalPcmForDsp = forceLocalPcmForDsp,
            skipClientDownmixForSpatializer = skipDownmixForSpatializer,
            bluetoothAudioActive = btActive,
            syncOffsetRef = isolatedOffsetUs,
        )
        val tunnelingAllowed = shouldEnableTunneling(
            config = config,
            isMultiView = false,
            isLiveContent = false,
            isTvDevice = isTvDevice(context),
            bluetoothAudioActive = btActive,
        )
        val trackSelector = DefaultTrackSelector(context, DialbirdAdaptiveTrackSelectionFactory()).apply {
            parameters = buildUponParameters()
                .clearViewportSizeConstraints()
                .clearVideoSizeConstraints()
                .setTunnelingEnabled(tunnelingAllowed)
                .build()
        }
        val routingFactory = createSavedRecordingDataSourceFactory(
            smbDataSourceFactory = smbDataSourceFactory,
            isGrowingProvider = isGrowingProvider,
            httpHeaders = httpHeaders,
            allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
            allowPrivateLan = allowPrivateLan,
        )
        val pgsMergeFactory = PgsMergeSubtitleParserFactory(useDisplaySetReplacement = true)
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
            .setSubtitleParserFactory(pgsMergeFactory)
            .setTsExtractorFlags(DEFAULT_TS_PAYLOAD_FLAGS)
        val baseMediaSourceFactory: MediaSource.Factory = DefaultMediaSourceFactory(routingFactory, extractors)
            .setSubtitleParserFactory(pgsMergeFactory)
        val doviStrategy = doviTransformStrategyFor(config.doviProfile7Mode)
        val mediaSourceFactory: MediaSource.Factory = if (doviStrategy != null) {
            HdrCompatMediaSourceFactory(baseMediaSourceFactory, doviStrategy)
        } else {
            baseMediaSourceFactory
        }
        val slotAttrs = buildSlotAudioAttributes(
            passthroughActive = !btActive && !forcePcm &&
                DialbirdAudioCapabilities.isBitstreamPassthroughEligible(config, false, btActive, forceLocalPcmForDsp),
            stereoDownmix = config.stereoDownmix && !skipDownmixForSpatializer,
        )
        val builder = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setAudioAttributes(slotAttrs, true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setUsePlatformDiagnostics(false)
            .setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(mediaSourceFactory)
        return builder.build()
    }

    fun createSavedRecordingDataSourceFactory(
        smbDataSourceFactory: DataSource.Factory? = null,
        isGrowingProvider: () -> Boolean = { false },
        httpHeaders: Map<String, String> = emptyMap(),
        allowedHttpOriginBaseUrl: String? = null,
        allowPrivateLan: Boolean = false,
    ): DataSource.Factory {
        val origin = allowedHttpOriginBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
        val httpFactory = if (origin != null) {
            val originScopedClient = okhttp3.Call.Factory { req ->
                    val urlStr = req.url.toString()
                    val sameOrigin = com.dialbird.app.data.ingest.DispatcharrUrls.isExactTokenOrigin(origin, urlStr)
                    val allowLan = sameOrigin && allowPrivateLan
                    val next = req.newBuilder()
                        .tag(
                            IptvHttpClient.OriginZonePolicy::class.java,
                            IptvHttpClient.OriginZonePolicy(
                                allowPrivateLan = allowLan,
                                lanOnly = false,
                                rootOriginHost = origin.toHttpUrlOrNull()?.host,
                            ),
                        )
                    if (sameOrigin) {
                        httpHeaders.forEach { (k, v) -> next.header(k, v) }
                    } else {
                        val safeHeaderNames = StreamUrlResolver.stripSensitiveAuthHeaders(
                            req.headers.names().associateWith { req.headers[it].orEmpty() },
                        ).keys
                        for (name in req.headers.names()) {
                            if (name !in safeHeaderNames) {
                                next.removeHeader(name)
                            }
                        }
                    }
                    sharedOkHttpClient.newCall(next.build())
                }
            OkHttpDataSource.Factory(originScopedClient)
                .setUserAgent(StreamUrlResolver.DEFAULT_USER_AGENT)
        } else {
            null
        }
        return SavedRecordingDataSourceFactory(context, smbDataSourceFactory, isGrowingProvider, httpFactory)
    }

    private fun renegotiateSlotInPlaceForAudioChange(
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
    private fun rebuildAndReplay(
        slot: ManagedSlot,
        updatedConfig: PlayerEngineConfig = slot.lastEngineConfig,
        preferExtensionAudio: Boolean = slot.preferExtensionAudio,
        isMultiView: Boolean = slot.isMultiViewMode,
        resumePositionMs: Long = resolveHotplugOrRebuildResumePositionMs(slot),
    ): Boolean {
        val savedReq = slot.lastPlaybackRequest ?: return false
        if (slot.released || poolReleased) return false
        val slotIndex = slot.slotIndex
        val capturedGen = slot.prepGen
        val channelId = slot.currentChannelId
        val streamUrl = slot.currentStreamUrl
        val wasPlayWhenReady = slot.player.playWhenReady
        val enableSession = slot.lastEnableMediaSession
        val isLive = slot.isLiveStream
        val forcedFmt = slot.lastForcedFormat
        val isVodReplay = slot.lastIsVodReplay
        val subs = slot.lastSubtitleConfigurations
        val bypassCache = slot.lastBypassVodDiskCache
        val savedFallbackUrl = slot.fallbackHttpUrl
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
            val rebuilt = getOrCreateSlot(
                slotIndex = slotIndex,
                isMultiView = isMultiView,
                preferExtensionAudio = preferExtensionAudio,
                enableMediaSession = enableSession,
                config = updatedConfig,
                isLiveContent = isLive,
            )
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
        }
        return true
    }

    private fun scheduleBlackScreenWatchdog(slot: ManagedSlot) {
        cancelBlackScreenWatchdog(slot)
        if (slot.released || slot.firstFrameRendered || isBackgroundAudioOnly) return
        if (!slot.player.playWhenReady) return
        val gen = slot.prepGen
        val runnable = Runnable {
            slot.blackScreenWatchdogRunnable = null
            if (poolReleased || slots[slot.slotIndex] !== slot || slot.prepGen != gen || slot.released) return@Runnable
            if (slot.firstFrameRendered || isBackgroundAudioOnly || !slot.player.playWhenReady) return@Runnable
            val tracks = slot.player.currentTracks
            val hasVideo = tracks.containsType(C.TRACK_TYPE_VIDEO)
            val videoSelected = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
            val hdrFmt = detectHdrFormat(slot.player.videoFormat)
            val action = planBlackScreenWatchdogAction(
                hasVideoTrack = hasVideo,
                videoSelected = videoSelected,
                firstFrameRendered = slot.firstFrameRendered,
                isBackgroundAudioOnly = isBackgroundAudioOnly,
                playWhenReady = slot.player.playWhenReady,
                isMultiView = slot.isMultiViewMode,
                tunnelingActive = slot.tunnelingActive,
                tunnelingAlreadyFailed = slotTunnelingFailed[slot.slotIndex] == true,
                hdrFallbackAttempted = slotHdrFallbackAttempted[slot.slotIndex] == true,
                isDolbyVisionOrHdr10Plus = hdrFmt == "Dolby Vision" || hdrFmt == "HDR10+",
            )
            when (action) {
                BlackScreenWatchdogAction.NONE -> Unit
                BlackScreenWatchdogAction.DISABLE_TUNNELING_AND_RETRY -> {
                    slotTunnelingFailed[slot.slotIndex] = true
                    renegotiateSlotInPlaceForAudioChange(slot.slotIndex, slot.lastEngineConfig)
                }
                BlackScreenWatchdogAction.HDR_FALLBACK_AND_RETRY -> {
                    slotHdrFallbackAttempted[slot.slotIndex] = true
                    slotHdrForceMode[slot.slotIndex] = DoviProfile7Mode.FORCE_HDR10
                    slotStripHdr10Plus[slot.slotIndex] = true
                    renegotiateSlotInPlaceForAudioChange(
                        slot.slotIndex,
                        slot.lastEngineConfig.copy(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10),
                    )
                }
                BlackScreenWatchdogAction.DECODER_FAILURE_FOR_MPV -> {
                    val ex = ExoPlaybackException.createForRenderer(
                        IllegalStateException("Black-screen watchdog triggered after ${BLACK_SCREEN_WATCHDOG_MS}ms without first video frame"),
                        "MediaCodecVideoRenderer",
                        0,
                        slot.player.videoFormat,
                        C.FORMAT_HANDLED,
                        false,
                        PlaybackException.ERROR_CODE_DECODING_FAILED,
                    )
                    slot.renderedChannel.value = null
                    slot.audioConfirmed = false
                    slot.player.volume = 0f
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, ex.localizedMessage)
                    onPlayerError?.invoke(slot.slotIndex, ex, false)
                }
            }
        }
        slot.blackScreenWatchdogRunnable = runnable
        mainHandler.postDelayed(runnable, BLACK_SCREEN_WATCHDOG_MS)
    }

    private fun cancelBlackScreenWatchdog(slot: ManagedSlot) {
        slot.blackScreenWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        slot.blackScreenWatchdogRunnable = null
    }

    private fun cancelFrameWatchdog(slot: ManagedSlot) {
        slot.frameWatchdog?.let { mainHandler.removeCallbacks(it) }
        slot.frameWatchdog = null
        slot.videoOutputGuard.suspendObservation()
    }

    private fun ManagedSlot.validTileView(): View? {
        val view = tileView?.get() ?: return null
        if (!view.isAttachedToWindow || !view.isShown) return null
        return when (view) {
            is SurfaceView -> view.takeIf { it.holder.surface?.isValid == true }
            is TextureView -> view.takeIf { it.isAvailable }
            else -> null
        }
    }

    /** Reconnect only this renderer. Keep the TS reader, audio clock and connection lease intact. */
    private fun rebindTileOutput(slot: ManagedSlot, view: View): Boolean = runCatching {
        when (view) {
            is SurfaceView -> {
                slot.player.clearVideoSurfaceView(view)
                slot.player.setVideoSurfaceView(view)
            }
            is TextureView -> {
                slot.player.clearVideoTextureView(view)
                slot.player.setVideoTextureView(view)
            }
            else -> return@runCatching false
        }
        watchVideoOutput(slot)
        true
    }.getOrDefault(false)

    /** Watch rendered output, not the audio clock. No frame callbacks or pixel readbacks are added. */
    private fun watchVideoOutput(slot: ManagedSlot) {
        if (slot.frameWatchdog != null || slot.released || !slot.player.isPlaying ||
            (!slot.isMultiViewMode && slot.renderedSurface == null) ||
            (!slot.firstFrameRendered && !slot.videoOutputGuard.attemptedRestart)
        ) return
        val gen = slot.prepGen
        val player = slot.player
        val index = slot.slotIndex
        val tick = object : Runnable {
            override fun run() {
                if (poolReleased || slots[index] !== slot || slot.released || slot.prepGen != gen ||
                    slot.frameWatchdog !== this
                ) return
                val tileView = if (slot.isMultiViewMode) slot.validTileView() else null
                val hasOutput = if (slot.isMultiViewMode && slot.tileView != null) tileView != null
                    else slot.renderedSurface?.isValid == true
                val eligible = player.isPlaying && player.playbackState == Player.STATE_READY &&
                    player.playerError == null && player.currentMediaItem?.localConfiguration?.tag == gen &&
                    !isBackgroundAudioOnly && hasOutput &&
                    player.surfaceSize.width != 0 && player.surfaceSize.height != 0 &&
                    slot.pendingSeekRunnable == null && slot.scrubbingOffRunnable == null &&
                    player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                    (slot.lastPlaybackRequest?.quota == null || StreamCapacity.device.owns(slot))
                val rendered = if (!eligible) null else player.videoDecoderCounters?.let {
                    it.ensureUpdated()
                    it.renderedOutputBufferCount.toLong()
                }
                val count = if (slot.isMultiViewMode) slot.tileOutput.counter(rendered, slot.videoOutputGuard)
                    else rendered?.takeIf { it > 0 || slot.videoOutputGuard.attemptedRestart }
                val action = slot.videoOutputGuard.sample(android.os.SystemClock.elapsedRealtime(), count, eligible)
                if (action == VideoOutputGuard.Action.NONE) {
                    mainHandler.postDelayed(this, 2_000L)
                    return
                }
                cancelFrameWatchdog(slot)
                // A local output stall on a READY tile is not evidence of a bad provider.
                if (!slot.isMultiViewMode) onVideoStall?.invoke(index, slot.currentChannelId)
                if (slots[index] !== slot || slot.prepGen != gen || slot.released || !player.isPlaying) return
                if (action == VideoOutputGuard.Action.RESTART && tileView != null &&
                    rebindTileOutput(slot, tileView)
                ) return
                if (action == VideoOutputGuard.Action.RESTART && !slot.isMultiViewMode) {
                    // Flush only this decoder. Retain its media item, credentials, tracks and capacity lease.
                    slot.firstFrameRendered = false
                    slot.renderedChannel.value = null
                    slot.audioConfirmed = false
                    player.volume = 0f
                    player.stop()
                    if (slot.isLiveStream && slot.liveTimeshiftSec == 0) player.seekToDefaultPosition()
                    player.prepare()
                } else {
                    val message = AppLocaleContext.wrap(context).getString(R.string.err_channel_could_not_play)
                    stopStream(slot, clearItems = false)
                    notifySlotError(index, PlaybackErrorCode.UNAVAILABLE, message)
                    onStreamUnavailableCode?.invoke(index, PlaybackErrorCode.UNAVAILABLE, message)
                }
            }
        }
        slot.frameWatchdog = tick
        mainHandler.postDelayed(tick, 2_000L)
    }

    private fun buildAudioSettingKey(config: PlayerEngineConfig): String = buildString {
        append(config.audioOutputMode.name).append('|')
        append(config.forceTrueHdPassthrough).append('|')
        append(config.plexAudioPassthroughCodecs.sortedBy { it.ordinal }.joinToString(",") { it.name })
    }

    private fun computeAudioPipelineSignature(
        isMultiView: Boolean,
        preferExtensionAudio: Boolean,
        config: PlayerEngineConfig,
        btActive: Boolean,
        bitstreamForceFailed: Boolean,
    ): String {
        val tvDevice = isTvDevice(context)
        val forceLocalPcmForDsp = !isMultiView &&
            (config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
                config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT)
        val skipDownmixForSpatializer = !isMultiView &&
            config.stereoDownmix &&
            DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, tvDevice)
        val poolDownmix = config.stereoDownmix && !isMultiView && !skipDownmixForSpatializer
        val poolAudioMode = config.audioOutputMode
        val forcePcm = poolDownmix ||
            forceLocalPcmForDsp ||
            poolAudioMode == AudioOutputMode.SOFTWARE_PCM ||
            bitstreamForceFailed ||
            btActive
        val effectiveExtAudio = when {
            bitstreamForceFailed || forceLocalPcmForDsp -> supportsJellyfinFfmpegAudio
            poolAudioMode == AudioOutputMode.HDMI_PASSTHROUGH && !btActive -> false
            else -> preferExtensionAudio ||
                poolAudioMode == AudioOutputMode.SOFTWARE_PCM ||
                (forcePcm && supportsJellyfinFfmpegAudio)
        }
        val bitstreamPassthroughActive = !isMultiView &&
            DialbirdAudioCapabilities.isBitstreamPassthroughEligible(
                config = config,
                bitstreamForceFailed = bitstreamForceFailed,
                bluetoothAudioActive = btActive,
                forceLocalPcmForDsp = forceLocalPcmForDsp,
            )
        val loudnessProcessorInstalled = !isMultiView &&
            (poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH || bitstreamForceFailed || forceLocalPcmForDsp)
        return buildString {
            append(buildAudioSettingKey(config)).append('|')
            append(poolDownmix).append('|')
            append(skipDownmixForSpatializer).append('|')
            append(effectiveExtAudio).append('|')
            append(loudnessProcessorInstalled).append('|')
            append(bitstreamPassthroughActive).append('|')
            append(bitstreamForceFailed).append('|')
            append(btActive).append('|')
            append(latestAudioCapabilitiesSig)
        }
    }

    fun applyLiveSettings(
        slotIndex: Int,
        config: PlayerEngineConfig,
        aspectMode: VideoAspectMode? = null,
    ) {
        updateAudioSyncOffsetMs(config.audioSyncOffsetMs)
        updateBroadcastLoudnessMode(config.broadcastLoudnessMode)
        slotAudioGainPercentMap.getOrPut(slotIndex) { AtomicInteger(PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) }
            .set(config.clampedAudioGainPercent)
        val slot = slots[slotIndex] ?: return
        val btActive = DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context, mediaAudioAttributes)
        latestBluetoothAudioActive = btActive
        val audioSettingKey = buildAudioSettingKey(config)
        if (slotLastAudioSignature[slotIndex] != audioSettingKey) {
            slotLastAudioSignature[slotIndex] = audioSettingKey
            slotBitstreamForceFailed.remove(slotIndex)
        }
        val bitstreamForceFailed = slotBitstreamForceFailed[slotIndex] == true
        val newAudioSig = computeAudioPipelineSignature(
            isMultiView = slot.isMultiViewMode,
            preferExtensionAudio = slot.preferExtensionAudio,
            config = config,
            btActive = btActive,
            bitstreamForceFailed = bitstreamForceFailed,
        )
        if (newAudioSig != slot.audioPipelineSignature) {
            slot.audioPipelineSignature = newAudioSig
            if (!slot.isMultiViewMode && slot.lastPlaybackRequest != null) {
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
        val tunnelingAllowed = slotTunnelingFailed[slotIndex] != true &&
            shouldEnableTunneling(
                config = config,
                isMultiView = slot.isMultiViewMode,
                isLiveContent = slot.isLiveStream,
                isTvDevice = isTvDevice(context),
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
        val forceLocalPcmForDsp = !isMultiView &&
            (config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
                config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT)
        val effectiveTunneling = !tunnelingFailed && shouldEnableTunneling(
            config = config,
            isMultiView = isMultiView,
            isLiveContent = isLiveContent,
            isTvDevice = isTvDevice(context),
            bluetoothAudioActive = btActive,
        )
        val tvDevice = isTvDevice(context)
        val skipDownmixForSpatializer = !isMultiView &&
            config.stereoDownmix &&
            DeviceMediaCapabilities.shouldSkipClientStereoDownmixForSpatializer(context, tvDevice)
        val poolDownmix = config.stereoDownmix && !isMultiView && !skipDownmixForSpatializer
        val poolAudioMode = config.audioOutputMode
        val forcePcm = poolDownmix ||
            forceLocalPcmForDsp ||
            poolAudioMode == AudioOutputMode.SOFTWARE_PCM ||
            bitstreamForceFailed ||
            btActive
        val effectiveExtAudio = when {
            bitstreamForceFailed || forceLocalPcmForDsp -> supportsJellyfinFfmpegAudio
            poolAudioMode == AudioOutputMode.HDMI_PASSTHROUGH && !btActive -> false
            else -> preferExtensionAudio ||
                poolAudioMode == AudioOutputMode.SOFTWARE_PCM ||
                (forcePcm && supportsJellyfinFfmpegAudio)
        }
        val bitstreamPassthroughActive = !isMultiView &&
            DialbirdAudioCapabilities.isBitstreamPassthroughEligible(
                config = config,
                bitstreamForceFailed = bitstreamForceFailed,
                bluetoothAudioActive = btActive,
                forceLocalPcmForDsp = forceLocalPcmForDsp,
            )
        val allowTimeStretch = poolAudioMode != AudioOutputMode.HDMI_PASSTHROUGH ||
            bitstreamForceFailed ||
            btActive ||
            forceLocalPcmForDsp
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
            append(skipDownmixForSpatializer).append('|')
            append(forceLocalPcmForDsp).append('|')
            append(btActive).append('|')
            append(bitstreamForceFailed).append('|')
            append(config.forceTrueHdPassthrough).append('|')
            append(config.plexAudioPassthroughCodecs.sortedBy { it.ordinal }.joinToString(",") { it.name }).append('|')
            append(effectiveDoviMode.name).append('|')
            append(stripHdr10Plus).append('|')
            append(useLibass).append('|')
            append(effectiveTunneling).append('|')
            append(latestAudioCapabilitiesSig).append('|')
            append(bufferPolicy.backBufferDurationUs).append('|')
            append(bufferPolicy.retainBackBufferFromKeyframe)
        }

        var prevChannelId = ""
        var prevStreamUrl = ""
        var prevPrepGen = 0L
        var prevFormatFlip = false
        var prevAudioExtRetry = false
        var prevCodecRetry = false
        var prevBackupDns = false
        var prevJellyfinTranscodeFallback = false
        var previousVideoGuard: VideoOutputGuard? = null
        val audioPipelineSignature = computeAudioPipelineSignature(
            isMultiView = isMultiView,
            preferExtensionAudio = preferExtensionAudio,
            config = config,
            btActive = btActive,
            bitstreamForceFailed = bitstreamForceFailed,
        )
        slots[slotIndex]?.let { existing ->
            if (existing.configSignature == structuralSignature) {
                existing.audioPipelineSignature = audioPipelineSignature
                existing.loadControl.updatePolicy(bufferPolicy)
                existing.liveSpeedControl.updateProfile(config.liveBufferProfile)
                existing.liveSpeedControl.updateAllowTimeStretch(allowTimeStretch)
                existing.liveTimeshiftSec = effectiveLiveTimeshiftSec
                existing.doviProfile7Mode = effectiveDoviMode
                existing.stripHdr10PlusSei = stripHdr10Plus
                existing.pgsHdrBrightnessPercent = config.clampedPgsHdrBrightnessPercent
                existing.bitstreamPassthroughActive = bitstreamPassthroughActive
                existing.bitstreamForceFailed = bitstreamForceFailed
                existing.tunnelingActive = effectiveTunneling
                existing.activeSpatializerSkipDownmix = skipDownmixForSpatializer
                existing.lastEngineConfig = config
                existing.lastEnableMediaSession = enableMediaSession
                applyLiveSettings(slotIndex, config)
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
            releaseSlot(slotIndex)
        }

        val loadControl = DynamicAdaptiveLoadControl(bufferPolicy)
        val liveSpeedControl = DynamicLivePlaybackSpeedControl(config.liveBufferProfile, initialAllowTimeStretch = allowTimeStretch)
        val assHandler = if (useLibass) AssOverlayController.createOverlayAssHandler() else null
        var createdLoudnessProcessor: BroadcastLoudnessAudioProcessor? = null
        var createdAudioSink: AudioSink? = null
        val stallDetector = AudioTrackStallDetector()
        val trackedAudio = AtomicReference<AudioTrack?>()

        val renderersFactory = buildRenderersFactory(
            config = config,
            isMultiView = isMultiView,
            effectiveExtAudio = effectiveExtAudio,
            bitstreamForceFailed = bitstreamForceFailed,
            forceLocalPcmForDsp = forceLocalPcmForDsp,
            skipClientDownmixForSpatializer = skipDownmixForSpatializer,
            bluetoothAudioActive = btActive,
            gainPercentProvider = { gainAtom.get() },
            enableLowLatencyProvider = {
                val cur = slots[slotIndex]
                cur != null && cur.isLiveStream && !cur.isMultiViewMode &&
                    cur.lastEngineConfig.liveBufferProfile == LiveBufferProfile.FAST_ZAP
            },
            stallDetector = stallDetector,
            trackedAudioTrackRef = trackedAudio,
            onLoudnessProcessorCreated = { createdLoudnessProcessor = it },
            onAudioSinkCreated = { createdAudioSink = it },
            onAudioTrackStallRecover = {
                val cur = slots[slotIndex]
                if (cur != null && cur.trackedAudio === trackedAudio && !cur.released && !poolReleased) {
                    if (cur.bitstreamPassthroughActive && !cur.bitstreamForceFailed) {
                        slotBitstreamForceFailed[slotIndex] = true
                    }
                    renegotiateSlotInPlaceForAudioChange(slotIndex, cur.lastEngineConfig)
                }
            },
            assHandler = assHandler,
            slotIndex = slotIndex,
        )

        val displayMax = queryPrimaryDisplayMaxSizeAndFps(context)
        val offloadPrefs = buildAudioOffloadPreferences(
            isBackgroundAudioOnly = isBackgroundAudioOnly,
            isMultiView = isMultiView,
            config = config,
            bitstreamPassthroughActive = bitstreamPassthroughActive,
        )
        val trackSelector = DefaultTrackSelector(context, DialbirdAdaptiveTrackSelectionFactory()).apply {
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
            passthroughActive = bitstreamPassthroughActive,
            stereoDownmix = poolDownmix,
        )

        val player = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .setLivePlaybackSpeedControl(liveSpeedControl)
            .setAudioAttributes(slotAudioAttrs, !isMultiView || slotIndex == focusedAudioSlot)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setUsePlatformDiagnostics(false)
            .setHandleAudioBecomingNoisy(true)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .build()

        if (assHandler != null) {
            runCatching { assHandler.init(player) }
            boundAssOverlayController?.bindAssHandler(assHandler)
        }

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
            bitstreamPassthroughActive = bitstreamPassthroughActive,
            bitstreamForceFailed = bitstreamForceFailed,
            tunnelingActive = effectiveTunneling,
            stripHdr10PlusSei = stripHdr10Plus,
            audioPipelineSignature = audioPipelineSignature,
        ).apply {
            lastEngineConfig = config
            lastEnableMediaSession = enableMediaSession
            previousVideoGuard?.let { videoOutputGuard = it }
            loudnessProcessor = createdLoudnessProcessor
            lastAudioSinkRef = createdAudioSink
            this.trackedAudio = trackedAudio
            this.assHandler = assHandler
            this.activeSpatializerSkipDownmix = skipDownmixForSpatializer
        }


        fun matchesGeneration(event: AnalyticsListener.EventTime): Boolean {
            if (slots[slotIndex] !== managed || event.windowIndex !in 0 until event.timeline.windowCount) return false
            val item = event.timeline.getWindow(event.windowIndex, androidx.media3.common.Timeline.Window()).mediaItem
            return item.mediaId == managed.currentChannelId && item.localConfiguration?.tag == managed.prepGen &&
                player.currentMediaItem?.localConfiguration?.tag == managed.prepGen && player.playerError == null
        }
        fun allowAudio() {
            managed.audioConfirmed = true
            player.volume = if (focusedAudioSlot == slotIndex) 1f else 0f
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
            if (pref != PlaybackEnginePreference.AUTO) return false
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
                    if (reason != null) {
                        managed.mpvRouteNotificationSent = true
                        val ex = ExoPlaybackException.createForRenderer(
                            IllegalStateException("Routing stream to libmpv: $reason"),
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
                if (mediaLoadData.dataType == C.DATA_TYPE_MEDIA && loadEventInfo.bytesLoaded > 0L) {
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
                        managed.trackSelector.parameters = managed.trackSelector.buildUponParameters()
                            .setMaxVideoFrameRate(30)
                            .setExceedVideoConstraintsIfNecessary(true)
                            .build()
                    } else if (managed.tunnelingActive && slotTunnelingFailed[slotIndex] != true) {
                        slotTunnelingFailed[slotIndex] = true
                        renegotiateSlotInPlaceForAudioChange(slotIndex, managed.lastEngineConfig)
                    } else {
                        managed.trackSelector.parameters = managed.trackSelector.buildUponParameters()
                            .setMaxVideoFrameRate(30)
                            .setExceedVideoConstraintsIfNecessary(true)
                            .build()
                    }
                    notifySlotUpdated(slotIndex)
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
                cancelBlackScreenWatchdog(managed)
                managed.firstFrameRendered = true
                managed.renderedSurface = output as? android.view.Surface
                managed.tileOutput.onFrame()
                managed.videoOutputGuard.suspendObservation()
                watchVideoOutput(managed)
                managed.renderedChannel.value = managed.currentChannelId
                allowAudio()
                player.setSeekParameters(if (managed.isLiveStream) SeekParameters.DEFAULT else SeekParameters.CLOSEST_SYNC)
                if (managed.currentStreamUrl.isNotBlank()) onFirstVideoFrame?.invoke(slotIndex, managed.currentStreamUrl)
                notifySlotUpdated(slotIndex)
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
                        allowAudio()
                    } else if (hasVideo && !videoSelected && !managed.firstFrameRendered) {
                        val msg = AppLocaleContext.wrap(context).getString(R.string.err_unsupported_video_track)
                        stopStream(managed)
                        notifySlotError(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                        onStreamUnavailableCode?.invoke(slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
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
                    notifySlotUpdated(slotIndex)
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
                            pool = this@IptvPlayerPool,
                            hdrFormat = detectHdrFormat(player.videoFormat),
                            brightnessPercent = managed.pgsHdrBrightnessPercent,
                        )
                    }
                    notifySlotUpdated(slotIndex)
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
                notifySlotUpdated(slotIndex)
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (slots[slotIndex] !== managed) return
                maybeRouteIncompatibleFormatToMpv(tracks)
                checkStation(managed)
                onTracksChanged?.invoke(slotIndex)
                notifySlotUpdated(slotIndex)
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
                notifySlotUpdated(slotIndex)
                if (playbackState == Player.STATE_ENDED) {
                    cancelBlackScreenWatchdog(managed)
                    onStreamEnded?.invoke(slotIndex)
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                if (slots[slotIndex] !== managed) return
                val nativeCues = cueGroup.cues
                if (slotIndex == 0) {
                    _slot0NativeCues.value = nativeCues
                    NativeSubtitleCueBridge.updateSlot0Cues(
                        pool = this@IptvPlayerPool,
                        cues = nativeCues,
                        hdrFormat = detectHdrFormat(player.videoFormat),
                        brightnessPercent = managed.pgsHdrBrightnessPercent,
                    )
                }
                onCuesChanged?.invoke(slotIndex, nativeCues)
                slotEventObservers.forEach { it.onSlotCuesChanged(slotIndex, nativeCues) }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (slots[slotIndex] !== managed) return
                val currentTag = player.currentMediaItem?.localConfiguration?.tag
                if (currentTag != null && currentTag != managed.prepGen) return
                cancelBlackScreenWatchdog(managed)
                // Automatic pre-start or mid-stream fallback from LAN plexsmb:// / smb:// to HTTP at resume position.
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

                // Tunnel-first fallback: if tunneled playback hits an AudioSink failure or non-audio decoder
                // failure, disable tunneling and retry BEFORE tripping slotBitstreamForceFailed.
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

                // Automatic fallback from forced TrueHD / bitstream passthrough to 7.1 LPCM via FFmpeg on AudioSink error.
                if (DialbirdAudioCapabilities.isAudioSinkFailure(error) &&
                    managed.bitstreamPassthroughActive &&
                    !managed.bitstreamForceFailed
                ) {
                    if (managed.lastPlaybackRequest != null) {
                        slotBitstreamForceFailed[slotIndex] = true
                        managed.bitstreamForceFailed = true
                        if (rebuildAndReplay(slot = managed, preferExtensionAudio = true)) return
                    }
                }

                // In-engine resolution step-down on CODEC_EXHAUSTED / decoder OOM for Multi-View, DRM,
                // or Media3-pinned paths where libmpv auto-fallback is not permitted.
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

                // Decoder-stage HDR fallback (exoplayerhdrutils): step down DV/HDR10+ to HDR10 (DISCARD RPU + HDR10+ SEI)
                // on video decoder failures before escalating to libmpv/error UI.
                val curHdr = detectHdrFormat(player.videoFormat ?: exoVideoRendererFormat)
                if (isDecoderFailure(error) &&
                    !isAudioDecoderError(error) &&
                    !managed.isMultiViewMode &&
                    slotHdrFallbackAttempted[slotIndex] != true &&
                    (curHdr == "Dolby Vision" || curHdr == "HDR10+")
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
                notifySlotError(slotIndex, classifyErrorCode(error, isMultiView = managed.isMultiViewMode), error.localizedMessage)
                onPlayerError?.invoke(slotIndex, error, isCodecResourceExhausted(error, isMultiView = managed.isMultiViewMode))
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                if (slots[slotIndex] !== managed) return
                applyLoudnessEnhancerForSlot(managed, audioSessionId)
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
        slotHdrFallbackAttempted.remove(slotIndex)
        slotHdrForceMode.remove(slotIndex)
        slotStripHdr10Plus.remove(slotIndex)
        slots[slotIndex]?.let { slot ->
            slot.videoOutputGuard = VideoOutputGuard()
            slot.codecRetryAttempted = false
            slot.formatFlipAttempted = false
            slot.audioExtensionRetryAttempted = false
            slot.backupDnsAttempted = false
            slot.jellyfinTranscodeFallbackAttempted = false
            slot.smbFallbackAttempted = false
            slot.currentResolutionTier = null
            slot.doviProfile7Mode = slot.lastEngineConfig.doviProfile7Mode
            slot.stripHdr10PlusSei = false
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
        fallbackHttpUrl: String? = null,
        subtitlesDisabled: Boolean = false,
    ) {
        stopStream(slot)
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
        if (!isNewChannel && slot.isMultiViewMode) slot.videoOutputGuard = VideoOutputGuard()
        if (isNewChannel) {
            slot.videoOutputGuard = VideoOutputGuard()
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
        slot.lastPlaybackRequest = request
        slot.lastForcedFormat = forcedFormat
        slot.lastIsVodReplay = isVodReplay
        slot.lastSubtitleConfigurations = subtitleConfigurations
        slot.lastBypassVodDiskCache = bypassVodDiskCache
        slot.firstFrameRendered = false
        slot.pausedSinceElapsedMs = if (playWhenReady) 0L else android.os.SystemClock.elapsedRealtime()
        if (isLive) {
            slot.player.playbackParameters = PlaybackParameters.DEFAULT
        }
        if (slot.slotIndex == 0) {
            NativeSubtitleCueBridge.markSlot0Active(
                pool = this,
                hdrFormat = detectHdrFormat(slot.player.videoFormat),
                brightnessPercent = slot.pgsHdrBrightnessPercent,
            )
        }
        val generation = slot.prepGen
        val quota = request.quota
        if (quota != null) {
            val acquired = StreamCapacity.device.watch(slot, quota,
                isAudible = { slot.player.playWhenReady && slot.player.volume > 0f }) {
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
                val msg = AppLocaleContext.wrap(context).getString(R.string.err_provider_conn_limit)
                notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                return
            }
        }
        slot.player.playWhenReady = playWhenReady
        slot.portalJob = poolScope.launch {
            if (quota != null && !ViewerTransport.awaitHandoff(quota.account)) {
                StreamCapacity.device.release(slot)
                slot.player.playWhenReady = false
                slot.portalJob = null
                val msg = AppLocaleContext.wrap(context).getString(R.string.err_prev_stream_closing)
                notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                return@launch
            }
            val resolvedResult = materializePortalRequest(request)
            if (!isActive || slots[slot.slotIndex] !== slot || slot.prepGen != generation) return@launch
            val resolved = resolvedResult.getOrElse { err ->
                StreamCapacity.device.release(slot)
                slot.player.playWhenReady = false
                slot.portalJob = null
                slot.activeSmbProxyUrl?.let { proxyUrl ->
                    slot.activeSmbProxyUrl = null
                    revokeSmbLoopbackUrl(proxyUrl)
                }
                val transportErr = com.dialbird.app.data.ingest.CredentialTransportException.find(err)
                val localized = AppLocaleContext.wrap(context)
                if (transportErr != null) {
                    val msg = transportErr.message ?: localized.getString(R.string.err_provider_requires_https)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.TRANSPORT_BLOCKED, msg)
                } else {
                    val msg = localized.getString(R.string.err_portal_open_channel)
                    notifySlotError(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
                    onStreamUnavailableCode?.invoke(slot.slotIndex, PlaybackErrorCode.UNAVAILABLE, msg)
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
            val effectiveFormat = if (forcedFormat != StreamFormat.AUTO) {
                forcedFormat
            } else {
                inferredFormat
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
            prepareResolved(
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

    private fun observedAudio(track: AudioTrack?): AudioOutput? {
        if (track == null || track.state != AudioTrack.STATE_INITIALIZED ||
            track.playState != AudioTrack.PLAYSTATE_PLAYING
        ) return null
        val encoding = when (track.audioFormat) {
            android.media.AudioFormat.ENCODING_AC3 -> AudioOutput.Encoding.AC3
            android.media.AudioFormat.ENCODING_E_AC3,
            android.media.AudioFormat.ENCODING_E_AC3_JOC -> AudioOutput.Encoding.EAC3
            android.media.AudioFormat.ENCODING_DOLBY_TRUEHD -> AudioOutput.Encoding.TRUEHD
            android.media.AudioFormat.ENCODING_DTS -> AudioOutput.Encoding.DTS
            android.media.AudioFormat.ENCODING_DTS_HD -> AudioOutput.Encoding.DTS_HD
            android.media.AudioFormat.ENCODING_IEC61937 -> AudioOutput.Encoding.IEC61937
            android.media.AudioFormat.ENCODING_AC4 -> AudioOutput.Encoding.AC4
            else -> if (Util.isEncodingLinearPcm(track.audioFormat)) AudioOutput.Encoding.PCM else return null
        }
        return AudioOutput(encoding, track.channelCount, track.sampleRate)
    }

    private fun checkStation(slot: ManagedSlot) {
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
        val hdrFmt = detectHdrFormat(vf)
        val dvProfile = extractDolbyVisionProfile(vf)
        val hdr10Plus = hdrFmt == "HDR10+" || hasHdr10PlusMetadata(vf)
        val audioObjFmt = extractAudioObjectFormat(af, slot.bitstreamPassthroughActive)
        val imaxEnhanced = PremiumFormatFormatter.detectImaxEnhanced(
            audioMime = af?.sampleMimeType.orEmpty(),
            audioCodec = af?.codecs.orEmpty(),
            audioObjectFormat = audioObjFmt,
            title = vf?.label ?: af?.label.orEmpty(),
            aspectRatio = slot.displayAspectRatio,
        )
        val thermal = maxOf(latestThermalStatus, queryThermalStatus(context))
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
        val isAnySmb = PlexSmbUri.isAnySmbUri(request.url)
        val isFileUri = request.url.trim().startsWith("file://", ignoreCase = true) ||
            runCatching { android.net.Uri.parse(request.url.trim()).scheme.equals("file", ignoreCase = true) }.getOrDefault(false)
        val parsedSmbTarget = if (isAnySmb) PlexSmbUri.parseAnySmbUri(request.url) else null
        val inferredFormat = if (PlexSmbUri.isPlexSmbUri(request.url)) StreamFormat.PROGRESSIVE_GENERIC else inferFormatFromUrl(request.url, isLive)
        val effectiveFormat = if (forcedFormat != StreamFormat.AUTO && !isAnySmb) {
            forcedFormat
        } else {
            inferredFormat
        }
        slot.currentFormat = effectiveFormat
        slot.lastPlaybackRequest = request
        val isProgressiveTsLive = isLive && !slot.isMultiViewMode &&
            (effectiveFormat == StreamFormat.PROGRESSIVE_TS ||
                (effectiveFormat == StreamFormat.AUTO && inferredFormat == StreamFormat.PROGRESSIVE_TS))
        slot.liveSpeedControl.updateProgressiveTsFastCatchup(isProgressiveTsLive)
        if (isLive && !slot.isMultiViewMode) {
            val cfg = slot.lastEngineConfig
            val effectiveLiveTimeshiftSec = com.dialbird.app.data.config.LiveTimeshiftPolicy.clamp(cfg.liveTimeshiftSec)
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
        val outboundHeaders = if (PLEX_SMB_FALLBACK_URL_HEADER in request.headers) {
            request.headers - PLEX_SMB_FALLBACK_URL_HEADER
        } else {
            request.headers
        }

        val ua = request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val origin = request.url.toHttpUrlOrNull()
        val transport = checkNotNull(slot.transport)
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
        val baseDsFactory: DataSource.Factory = OkHttpDataSource.Factory(okhttp3.Call.Factory { mediaRequest ->
            val tagged = withOriginHeaders(mediaRequest, origin, outboundHeaders).newBuilder()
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
        val drmConfig = request.drmConfig?.takeIf { it.scheme != DrmScheme.NONE }
        val useVodDiskCache = !isAnySmb && !isFileUri && drmConfig == null && !isLive && isVodReplay && !bypassVodDiskCache && !slot.isMultiViewMode &&
            vodCache != null &&
            (effectiveFormat == StreamFormat.PROGRESSIVE_GENERIC || effectiveFormat == StreamFormat.PROGRESSIVE_TS) &&
            inferredFormat != StreamFormat.HLS &&
            inferredFormat != StreamFormat.DASH
        val dsFactory: DataSource.Factory = when {
            isAnySmb && parsedSmbTarget?.isDvrAuthority == true -> SmbDataSourceFactory(
                configProvider = { resolveFallbackSmbDvrConfigOffMain() ?: SmbDvrConfig() },
            )
            isAnySmb -> PlexSmbDataSourceFactory(
                plexConfigProvider = { resolvePlexConfigOffMain() },
                fallbackSmbDvrConfigProvider = { resolveFallbackSmbDvrConfigOffMain() },
                transferListener = slotTransferListener,
            )
            isFileUri -> createLocalFileDataSourceFactory(
                context = context,
                rawUrl = request.url,
                transferListener = slotTransferListener,
            )
            useVodDiskCache -> VodReplayCache.wrapVodDataSourceFactory(vodCache!!, baseDsFactory)
            else -> baseDsFactory
        }
        trackFrameRate(slot)

        val mediaItemBuilder = MediaItem.Builder()
            .setUri(request.url)
            .setMediaId(slot.currentChannelId)
            .setTag(slot.prepGen)
        if (useVodDiskCache && slot.currentChannelId.isNotBlank()) {
            // Opaque secret-free cache key scoped by ID and auth-stripped URL hash so SimpleCache
            // never collides across sources/feeds or indexes raw provider URLs/credentials.
            val strippedUrl = com.dialbird.app.vod.VodDownloadManager.stripAuthFromUrl(request.url)
            val urlHash = VodReplayCache.sha256CacheKey("${slot.currentChannelId}|$strippedUrl")
                .removePrefix("vod_sha256:")
                .take(32)
            mediaItemBuilder.setCustomCacheKey("vod_replay:${slot.currentChannelId}:$urlHash")
        }
        var inlineClearKeyDrmManager: DefaultDrmSessionManager? = null
        if (drmConfig != null) {
            when (drmConfig.scheme) {
                DrmScheme.WIDEVINE -> {
                    val licenseUrl = drmConfig.licenseUrl?.trim().orEmpty()
                    if (licenseUrl.isNotEmpty()) {
                        val drmBuilder = MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                            .setLicenseUri(licenseUrl)
                        if (drmConfig.headers.isNotEmpty()) {
                            drmBuilder.setLicenseRequestHeaders(drmConfig.headers)
                        }
                        mediaItemBuilder.setDrmConfiguration(drmBuilder.build())
                    }
                }
                DrmScheme.CLEARKEY -> {
                    if (drmConfig.clearKeyPairs.isNotEmpty()) {
                        val clearKeyJsonBytes = buildClearKeyLicenseJsonBytes(drmConfig.clearKeyPairs)
                        val drmCallback = LocalMediaDrmCallback(clearKeyJsonBytes)
                        inlineClearKeyDrmManager = DefaultDrmSessionManager.Builder()
                            .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                            .build(drmCallback)
                    } else {
                        val licenseUrl = drmConfig.licenseUrl?.trim().orEmpty()
                        if (licenseUrl.isNotEmpty()) {
                            val drmBuilder = MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID)
                                .setLicenseUri(licenseUrl)
                            if (drmConfig.headers.isNotEmpty()) {
                                drmBuilder.setLicenseRequestHeaders(drmConfig.headers)
                            }
                            mediaItemBuilder.setDrmConfiguration(drmBuilder.build())
                        }
                    }
                }
                DrmScheme.NONE -> Unit
            }
        }
        val mediaItem = mediaItemBuilder.build()
        val tsPayloadFlags = DEFAULT_TS_PAYLOAD_FLAGS
        val slotAssHandler = slot.assHandler
        val subtitleParserFactory = AssOverlayController.createSubtitleParserFactory(slotAssHandler)
        val doviTransformStrategy = doviTransformStrategyFor(
            mode = slot.doviProfile7Mode,
            stripHdr10PlusSei = slot.stripHdr10PlusSei,
        )
        fun wrapHdrCompatIfNeeded(factory: MediaSource.Factory, allowOnLive: Boolean = false): MediaSource.Factory =
            if (doviTransformStrategy != null && (!isLive || allowOnLive || slot.stripHdr10PlusSei)) {
                HdrCompatMediaSourceFactory(factory, doviTransformStrategy)
            } else {
                factory
            }
        val baseMediaSource: MediaSource = if (inlineClearKeyDrmManager != null) {
            val drmSessionManager = inlineClearKeyDrmManager
            DefaultMediaSourceFactory(dsFactory)
                .setSubtitleParserFactory(subtitleParserFactory)
                .setDrmSessionManagerProvider { drmSessionManager }
                .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                .createMediaSource(mediaItem)
        } else {
            when (effectiveFormat) {
                StreamFormat.HLS -> {
                    val hlsFactory = HlsMediaSource.Factory(dsFactory)
                        .setExtractorFactory(DefaultHlsExtractorFactory(tsPayloadFlags, true))
                        .setAllowChunklessPreparation(true)
                        .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                    wrapHdrCompatIfNeeded(hlsFactory).createMediaSource(mediaItem)
                }
                StreamFormat.DASH -> {
                    val dashFactory = DashMediaSource.Factory(dsFactory)
                        .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                    wrapHdrCompatIfNeeded(dashFactory).createMediaSource(mediaItem)
                }
                StreamFormat.PROGRESSIVE_GENERIC -> {
                    val defaultExtractors = DefaultExtractorsFactory()
                        .setConstantBitrateSeekingEnabled(true)
                        .setConstantBitrateSeekingAlwaysEnabled(true)
                        .setSubtitleParserFactory(subtitleParserFactory)
                    val baseExtractors: ExtractorsFactory = if (slotAssHandler != null) {
                        defaultExtractors.withAssMkvSupport(AssSubtitleParserFactory(slotAssHandler), slotAssHandler)
                    } else {
                        defaultExtractors
                    }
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
                    val progressiveFactory: MediaSource.Factory = ProgressiveMediaSource.Factory(dsFactory, cuelessExtractorsFactory)
                        .setLoadErrorHandlingPolicy(failFastLivePolicy)
                    wrapHdrCompatIfNeeded(progressiveFactory, allowOnLive = true).createMediaSource(mediaItem)
                }
                StreamFormat.PROGRESSIVE_TS, StreamFormat.AUTO -> {
                    val tsFactory = ExtractorsFactory {
                        arrayOf(
                            TsExtractor(
                                TsExtractor.MODE_MULTI_PMT,
                                0,
                                subtitleParserFactory,
                                TimestampAdjuster(0L),
                                DefaultTsPayloadReaderFactory(tsPayloadFlags),
                                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
                            ),
                            // Extensionless Icecast and panel URLs may carry plain audio instead of TS.
                            androidx.media3.extractor.mp3.Mp3Extractor(),
                            androidx.media3.extractor.ts.AdtsExtractor(),
                        )
                    }
                    val tsMediaSourceFactory: MediaSource.Factory = ProgressiveMediaSource.Factory(dsFactory, tsFactory)
                        .setLoadErrorHandlingPolicy(failFastLivePolicy)
                    wrapHdrCompatIfNeeded(tsMediaSourceFactory).createMediaSource(mediaItem)
                }
            }
        }
        val mediaSource: MediaSource = if (subtitleConfigurations.isNotEmpty()) {
            val fallbackOrigin = slot.fallbackHttpUrl?.toHttpUrlOrNull()
            val trustedSubOrigin = origin ?: fallbackOrigin
            val subtitleHttpFactory: DataSource.Factory = OkHttpDataSource.Factory(okhttp3.Call.Factory { subReq ->
                val isSameTrustedOrigin = trustedSubOrigin != null &&
                    trustedSubOrigin.scheme == subReq.url.scheme &&
                    trustedSubOrigin.host.equals(subReq.url.host, ignoreCase = true) &&
                    trustedSubOrigin.port == subReq.url.port
                val subBuilder = if (isSameTrustedOrigin) {
                    withOriginHeaders(subReq, trustedSubOrigin, outboundHeaders).newBuilder()
                } else {
                    val safeNames = StreamUrlResolver.stripSensitiveAuthHeaders(
                        subReq.headers.names().associateWith { subReq.headers[it].orEmpty() },
                    ).keys
                    subReq.newBuilder().apply {
                        for (name in subReq.headers.names()) {
                            if (name !in safeNames) removeHeader(name)
                        }
                    }
                }
                val tagged = subBuilder
                    .tag(
                        IptvHttpClient.OriginZonePolicy::class.java,
                        IptvHttpClient.OriginZonePolicy(
                            allowPrivateLan = request.allowPrivateLan && isSameTrustedOrigin,
                            rootOriginHost = if (isSameTrustedOrigin) trustedSubOrigin?.host else null,
                        ),
                    )
                    .build()
                sharedOkHttpClient.newCall(tagged)
            }).setUserAgent(ua)
            val subtitleDataSourceFactory = DefaultDataSource.Factory(context, subtitleHttpFactory)
            @Suppress("DEPRECATION")
            val subFactory = SingleSampleMediaSource.Factory(subtitleDataSourceFactory)
                .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                .setTreatLoadErrorsAsEndOfStream(true)
            val mainIsVerifiedLocal = MpvStreamSecurity.isVerifiedLocalFileUrl(context, request.url)
            val validSubConfigs = subtitleConfigurations.filter { subCfg ->
                val subUrl = subCfg.uri.toString()
                val scheme = subCfg.uri.scheme?.lowercase(Locale.US).orEmpty()
                when (scheme) {
                    "http", "https" -> StreamUrlResolver.isSafeHttpUrl(subUrl)
                    "file", "content" -> mainIsVerifiedLocal && MpvStreamSecurity.isVerifiedLocalFileUrl(context, subUrl)
                    else -> false
                }
            }
            if (validSubConfigs.isEmpty()) {
                baseMediaSource
            } else {
                val allSources = ArrayList<MediaSource>(1 + validSubConfigs.size)
                allSources.add(CallbackIdentityMediaSource(baseMediaSource))
                for (subCfg in validSubConfigs) {
                    allSources.add(subFactory.createMediaSource(subCfg, C.TIME_UNSET))
                }
                MergingMediaSource(*allSources.toTypedArray())
            }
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
        lastMultiViewLayoutParams = MultiViewLayoutSnapshot(layout, focusedSlotIndex, tileCount, smartScalingEnabled)
        val tier = DeviceProfile.tier(context)
        val thermal = maxOf(latestThermalStatus, queryThermalStatus(context))
        for ((idx, slot) in slots) {
            if (!slot.isMultiViewMode) continue
            val baseCap = MultiViewBudgetPolicy.computeTileVideoCap(
                layout = layout,
                tileIndex = idx,
                focusedTileIndex = focusedSlotIndex,
                tileCount = tileCount,
                memoryTier = tier,
                smartScalingEnabled = smartScalingEnabled,
            )
            val cap = if (thermal >= PowerManager.THERMAL_STATUS_SEVERE && idx != focusedAudioSlot) {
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
            val effectiveMaxFps = if (stepDownTier != null) minOf(cap.maxFrameRate, stepDownTier.maxFps) else cap.maxFrameRate
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                .setMaxVideoSize(effectiveMaxW, effectiveMaxH)
                .setMaxVideoFrameRate(multiViewFrameRateCap(effectiveMaxFps, tileCount, slot.hfrDropBurstCount))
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
            val attrs = buildSlotAudioAttributes(
                passthroughActive = slot.bitstreamPassthroughActive,
                stereoDownmix = !slot.isMultiViewMode && slot.lastEngineConfig.stereoDownmix && !slot.activeSpatializerSkipDownmix,
            )
            slot.player.volume = 0f
            slot.player.setAudioAttributes(attrs, false)
            slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        }
        slots[focusedSlotIndex]?.let { slot ->
            val attrs = buildSlotAudioAttributes(
                passthroughActive = slot.bitstreamPassthroughActive,
                stereoDownmix = !slot.isMultiViewMode && slot.lastEngineConfig.stereoDownmix && !slot.activeSpatializerSkipDownmix,
            )
            slot.player.setAudioAttributes(attrs, true)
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
                        isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
                        isHearingImpaired = (fmt.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0,
                        isExternal = fmt.id?.startsWith("dialbird-sidecar-") == true,
                        externalStreamId = fmt.id?.takeIf { it.startsWith("dialbird-sidecar-") }
                            ?.removePrefix("dialbird-sidecar-")?.toLongOrNull(),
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
        if (trackType == C.TRACK_TYPE_TEXT) slot.subtitlesDisabled = option == null
        slot.trackSelector.parameters = paramsBuilder.build()
    }

    /**
     * Profile-aligned [LivePlaybackSpeedControl] that switches live-offset deadband
     * (`1s` Fast Zap / `3.5s` Normal / `8s` Large & Extra Large) without recreating [ExoPlayer],
     * with accelerated `.ts` catch-up (`1.08f`) when [updateProgressiveTsFastCatchup] is active.
     */
    class DynamicLivePlaybackSpeedControl(
        initialProfile: LiveBufferProfile = LiveBufferProfile.NORMAL,
        initialAllowTimeStretch: Boolean = true,
    ) : LivePlaybackSpeedControl {
        private val fastZap = buildDelegate(1_000L, 1.03f)
        private val normal = buildDelegate(3_500L, 1.03f)
        private val tsFastCatchup = buildDelegate(800L, 1.08f)
        private val large = buildDelegate(8_000L, 1.03f)

        @Volatile
        private var currentProfile: LiveBufferProfile = initialProfile

        @Volatile
        private var allowTimeStretch: Boolean = initialAllowTimeStretch

        @Volatile
        private var progressiveTsFastCatchup: Boolean = false

        fun updateProfile(profile: LiveBufferProfile) {
            currentProfile = profile
        }

        fun updateAllowTimeStretch(allowed: Boolean) {
            allowTimeStretch = allowed
        }

        fun updateProgressiveTsFastCatchup(enabled: Boolean) {
            progressiveTsFastCatchup = enabled
        }

        private fun active(): DefaultLivePlaybackSpeedControl = when (currentProfile) {
            LiveBufferProfile.FAST_ZAP -> if (progressiveTsFastCatchup) tsFastCatchup else fastZap
            LiveBufferProfile.NORMAL -> if (progressiveTsFastCatchup) tsFastCatchup else normal
            LiveBufferProfile.LARGE, LiveBufferProfile.EXTRA_LARGE -> large
        }

        override fun setLiveConfiguration(liveConfiguration: MediaItem.LiveConfiguration) {
            fastZap.setLiveConfiguration(liveConfiguration)
            normal.setLiveConfiguration(liveConfiguration)
            tsFastCatchup.setLiveConfiguration(liveConfiguration)
            large.setLiveConfiguration(liveConfiguration)
        }

        override fun setTargetLiveOffsetOverrideUs(liveOffsetUs: Long) {
            fastZap.setTargetLiveOffsetOverrideUs(liveOffsetUs)
            normal.setTargetLiveOffsetOverrideUs(liveOffsetUs)
            tsFastCatchup.setTargetLiveOffsetOverrideUs(liveOffsetUs)
            large.setTargetLiveOffsetOverrideUs(liveOffsetUs)
        }

        override fun notifyRebuffer() {
            active().notifyRebuffer()
        }

        override fun getAdjustedPlaybackSpeed(liveOffsetUs: Long, bufferedDurationUs: Long): Float =
            if (!allowTimeStretch) 1.0f else active().getAdjustedPlaybackSpeed(liveOffsetUs, bufferedDurationUs)

        override fun getTargetLiveOffsetUs(): Long = active().targetLiveOffsetUs

        companion object {
            private fun buildDelegate(maxOffsetErrorMs: Long, maxSpeed: Float): DefaultLivePlaybackSpeedControl =
                DefaultLivePlaybackSpeedControl.Builder()
                    .setFallbackMinPlaybackSpeed(0.97f)
                    .setFallbackMaxPlaybackSpeed(maxSpeed)
                    .setMaxLiveOffsetErrorMsForUnitSpeed(maxOffsetErrorMs)
                    .setTargetLiveOffsetIncrementOnRebufferMs(1_000L)
                    .build()
        }
    }

    internal class AdaptiveChunkAbandonmentTracker(
        private val elapsedRealtimeMs: () -> Long,
    ) {
        private var trackedLoadTaskId: Long = Long.MIN_VALUE
        private var trackedLoadStartElapsedMs: Long = 0L

        fun shouldCancel(
            loadTaskId: Long,
            isMediaChunk: Boolean,
            bytesLoaded: Long,
            contentLengthBytes: Long,
            playbackPositionUs: Long,
            bufferedEndUs: Long,
            hasLowerBitrateAlternative: Boolean,
        ): Boolean {
            if (!isMediaChunk || !hasLowerBitrateAlternative) return false
            val nowMs = elapsedRealtimeMs()
            if (loadTaskId != trackedLoadTaskId) {
                trackedLoadTaskId = loadTaskId
                trackedLoadStartElapsedMs = nowMs
                return false
            }
            val elapsedLoadMs = (nowMs - trackedLoadStartElapsedMs).coerceAtLeast(0L)
            val bufferedAheadUs = if (playbackPositionUs == C.TIME_UNSET || bufferedEndUs == C.TIME_UNSET) {
                0L
            } else {
                (bufferedEndUs - playbackPositionUs).coerceAtLeast(0L)
            }
            return shouldCancelAdaptiveChunkLoad(
                elapsedLoadMs = elapsedLoadMs,
                bytesLoaded = bytesLoaded,
                contentLengthBytes = contentLengthBytes,
                bufferedAheadUs = bufferedAheadUs,
                hasLowerBitrateAlternative = true,
            )
        }
    }

    internal class DialbirdAdaptiveTrackSelectionFactory : AdaptiveTrackSelection.Factory() {
        override fun createAdaptiveTrackSelection(
            group: TrackGroup,
            tracks: IntArray,
            type: Int,
            bandwidthMeter: BandwidthMeter,
            adaptationCheckpoints: ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint>,
        ): AdaptiveTrackSelection = DialbirdAdaptiveTrackSelection(
            group = group,
            tracks = tracks,
            type = type,
            bandwidthMeter = bandwidthMeter,
            adaptationCheckpoints = adaptationCheckpoints,
        )
    }

    internal class DialbirdAdaptiveTrackSelection(
        group: TrackGroup,
        tracks: IntArray,
        type: Int,
        bandwidthMeter: BandwidthMeter,
        adaptationCheckpoints: ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint>,
        private val selectionClock: Clock = Clock.DEFAULT,
    ) : AdaptiveTrackSelection(
        group,
        tracks,
        type,
        bandwidthMeter,
        DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
        DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
        DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
        DEFAULT_MAX_WIDTH_TO_DISCARD,
        DEFAULT_MAX_HEIGHT_TO_DISCARD,
        DEFAULT_BANDWIDTH_FRACTION,
        DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
        adaptationCheckpoints,
        selectionClock,
    ) {
        private val abandonmentTracker = AdaptiveChunkAbandonmentTracker { selectionClock.elapsedRealtime() }

        override fun shouldCancelChunkLoad(
            playbackPositionUs: Long,
            loadingChunk: Chunk,
            queue: List<MediaChunk>,
        ): Boolean {
            if (super.shouldCancelChunkLoad(playbackPositionUs, loadingChunk, queue)) return true
            if (length() <= 1 || loadingChunk.type != C.DATA_TYPE_MEDIA) return false
            val nowMs = selectionClock.elapsedRealtime()
            val currentBitrate = loadingChunk.trackFormat.bitrate.takeIf { it > 0 }
                ?: selectedFormat.bitrate
            val hasLowerBitrate = currentBitrate > 0 && (0 until length()).any { idx ->
                !isTrackExcluded(idx, nowMs) && getFormat(idx).bitrate in 1 until currentBitrate
            }
            val bufferedEndUs = queue.lastOrNull()?.endTimeUs ?: playbackPositionUs
            return abandonmentTracker.shouldCancel(
                loadTaskId = loadingChunk.loadTaskId,
                isMediaChunk = loadingChunk.type == C.DATA_TYPE_MEDIA,
                bytesLoaded = loadingChunk.bytesLoaded(),
                contentLengthBytes = resolveChunkContentLengthBytes(loadingChunk),
                playbackPositionUs = playbackPositionUs,
                bufferedEndUs = bufferedEndUs,
                hasLowerBitrateAlternative = hasLowerBitrate,
            )
        }
    }

    internal class FailFastLoadErrorHandlingPolicy(
        private val maxRetryCount: Int,
        private val retryDelayMs: Long,
    ) : DefaultLoadErrorHandlingPolicy(maxRetryCount) {
        override fun getFallbackSelectionFor(
            fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
            loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
        ): LoadErrorHandlingPolicy.FallbackSelection? {
            if (hasParserException(loadErrorInfo.exception) &&
                fallbackOptions.isFallbackAvailable(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK)
            ) {
                return LoadErrorHandlingPolicy.FallbackSelection(
                    LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK,
                    PARSER_TRACK_FALLBACK_EXCLUSION_MS,
                )
            }
            return super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)
        }

        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            if (com.dialbird.app.data.ingest.CredentialTransportException.find(loadErrorInfo.exception) != null) return C.TIME_UNSET
            val status = extractHttpStatusCode(loadErrorInfo.exception)
            return retryDelayForHttpStatus(
                statusCode = status,
                errorCount = loadErrorInfo.errorCount,
                maxRetryCount = maxRetryCount,
                defaultDelayMs = retryDelayMs,
            )
        }

        override fun getMinimumLoadableRetryCount(dataType: Int): Int = maxOf(maxRetryCount, 2)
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
                        isSoftwareCodec(info.name, info.softwareOnly)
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
                        isSoftwareCodec(info.name, info.softwareOnly)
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

    internal enum class VideoResolutionTier(
        val maxWidth: Int,
        val maxHeight: Int,
        val maxFps: Int,
    ) {
        UHD_2160P(3840, 2160, 60),
        FHD_1080P(1920, 1080, 60),
        HD_720P(1280, 720, 30),
        SD_480P(854, 480, 30),
    }

    internal data class GuardedCodecMaxValues(
        val width: Int,
        val height: Int,
        val inputSize: Int,
    )

    companion object {
        const val PLEX_SMB_FALLBACK_URL_HEADER: String = "X-Dialbird-Smb-Fallback-Url"
        const val OKHTTP_SOCKET_RECEIVE_BUFFER_BYTES: Int = 256 * 1024
        const val BLACK_SCREEN_WATCHDOG_MS: Long = 4_500L
        const val MAT_FRAME_BYTES: Int = 61_440

        private val activePoolsLock = Any()
        private val activePoolRefs = ArrayList<WeakReference<IptvPlayerPool>>()

        @Volatile
        private var latestThermalStatus: Int = 0

        private fun registerActivePool(pool: IptvPlayerPool) {
            synchronized(activePoolsLock) {
                activePoolRefs.removeAll { it.get() == null || it.get() === pool }
                activePoolRefs.add(WeakReference(pool))
            }
        }

        private fun unregisterActivePool(pool: IptvPlayerPool) {
            synchronized(activePoolsLock) {
                activePoolRefs.removeAll { it.get() == null || it.get() === pool }
            }
        }

        private fun snapshotActivePools(): List<IptvPlayerPool> = synchronized(activePoolsLock) {
            activePoolRefs.removeAll { it.get() == null }
            activePoolRefs.mapNotNull { it.get() }
        }

        /** Cross-worker hook for [DialbirdApplication.onTrimMemory]: sheds media3 allocator buffers across active pools. */
        fun notifyTrimMemory(level: Int) {
            for (pool in snapshotActivePools()) {
                pool.handleTrimMemory(level)
            }
        }

        /** Cross-worker hook for [MainActivity] thermal listener: steps down non-focused Multi-View tile caps on SEVERE/CRITICAL. */
        fun notifyThermalStatus(status: Int) {
            latestThermalStatus = status
            for (pool in snapshotActivePools()) {
                pool.handleThermalStatusChanged(status)
            }
        }

        internal fun queryThermalStatus(context: Context): Int {
            if (Build.VERSION.SDK_INT < 29) return 0
            return runCatching {
                context.applicationContext.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
            }.getOrDefault(0)
        }

        /** Aligns Dolby TrueHD / MAT buffer sizes to integer multiples of [MAT_FRAME_BYTES] (61,440 bytes). */
        fun alignTrueHdMatBufferSizeBytes(rawBytes: Int): Int {
            val minMatBytes = MAT_FRAME_BYTES * 4
            val clamped = maxOf(rawBytes, minMatBytes)
            val rem = clamped % MAT_FRAME_BYTES
            return if (rem == 0) clamped else clamped + (MAT_FRAME_BYTES - rem)
        }

        internal class DialbirdAudioTrackBufferSizeProvider : DefaultAudioTrackBufferSizeProvider(
            Builder()
                .setDtshdBufferMultiplicationFactor(4)
                .setAc3BufferMultiplicationFactor(2)
                .setPassthroughBufferDurationUs(250_000),
        ) {
            override fun getPassthroughBufferSizeInBytes(encoding: Int, bitrate: Int): Int {
                val base = super.getPassthroughBufferSizeInBytes(encoding, bitrate)
                return if (encoding == C.ENCODING_DOLBY_TRUEHD ||
                    encoding == android.media.AudioFormat.ENCODING_DOLBY_TRUEHD ||
                    encoding == android.media.AudioFormat.ENCODING_DOLBY_MAT
                ) {
                    alignTrueHdMatBufferSizeBytes(base)
                } else {
                    base
                }
            }
        }

        internal fun isAmlogicOrMediaTekDecoder(codecName: String): Boolean {
            val lower = codecName.lowercase(Locale.US)
            return "amlogic" in lower || "mtk" in lower || "mediatek" in lower
        }

        /**
         * Pure discard-reason computation for Amlogic/MediaTek decoder reuse checks (returns 0 when
         * default Media3 behavior applies).
         */
        internal fun evaluateCodecReuseDiscardReasons(
            codecName: String,
            oldFormat: Format,
            newFormat: Format,
        ): Int {
            if (!isAmlogicOrMediaTekDecoder(codecName)) return 0
            if (!oldFormat.initializationDataEquals(newFormat)) {
                return DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED
            }
            if (oldFormat.frameRate > 0f &&
                newFormat.frameRate > 0f &&
                abs(oldFormat.frameRate - newFormat.frameRate) > 5.0f
            ) {
                return DecoderReuseEvaluation.DISCARD_REASON_VIDEO_FRAME_RATE_CHANGED
            }
            return 0
        }

        /**
         * Guards codec reuse on Amlogic and MediaTek decoders: forces codec reconfiguration when
         * `initializationData` changes OR frame rate jumps by `> 5 fps`.
         */
        internal fun evaluateCodecReuseOverride(
            codecName: String,
            oldFormat: Format,
            newFormat: Format,
        ): DecoderReuseEvaluation? {
            val discardReasons = evaluateCodecReuseDiscardReasons(codecName, oldFormat, newFormat)
            if (discardReasons == 0) return null
            return DecoderReuseEvaluation(
                codecName,
                oldFormat,
                newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                discardReasons,
            )
        }

        fun buildSlotAudioAttributes(
            passthroughActive: Boolean,
            stereoDownmix: Boolean,
        ): AudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .setSpatializationBehavior(
                if (passthroughActive || stereoDownmix) {
                    C.SPATIALIZATION_BEHAVIOR_NEVER
                } else {
                    C.SPATIALIZATION_BEHAVIOR_AUTO
                },
            )
            .build()

        internal fun buildAudioOffloadPreferences(
            isBackgroundAudioOnly: Boolean,
            isMultiView: Boolean,
            config: PlayerEngineConfig,
            bitstreamPassthroughActive: Boolean,
        ): TrackSelectionParameters.AudioOffloadPreferences {
            val enableOffload = isBackgroundAudioOnly &&
                !isMultiView &&
                !bitstreamPassthroughActive &&
                !config.stereoDownmix &&
                config.broadcastLoudnessMode == BroadcastLoudnessMode.OFF &&
                config.clampedAudioGainPercent <= PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
            return TrackSelectionParameters.AudioOffloadPreferences.Builder()
                .setAudioOffloadMode(
                    if (enableOffload) {
                        TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                    } else {
                        TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                    },
                )
                .build()
        }

        @Suppress("DEPRECATION")
        internal fun queryPrimaryDisplayMaxSizeAndFps(context: Context): Triple<Int, Int, Int> = runCatching {
            val dm = context.applicationContext.getSystemService(DisplayManager::class.java)
            val mode = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return@runCatching Triple(3840, 2160, 60)
            val w = maxOf(mode.physicalWidth, mode.physicalHeight).coerceAtLeast(1280)
            val h = minOf(mode.physicalWidth, mode.physicalHeight).coerceAtLeast(720)
            val fps = mode.refreshRate.roundToInt().coerceIn(60, 240)
            Triple(w, h, fps)
        }.getOrDefault(Triple(3840, 2160, 60))

        internal enum class BlackScreenWatchdogAction {
            NONE,
            DISABLE_TUNNELING_AND_RETRY,
            HDR_FALLBACK_AND_RETRY,
            DECODER_FAILURE_FOR_MPV,
        }

        internal fun planBlackScreenWatchdogAction(
            hasVideoTrack: Boolean,
            videoSelected: Boolean,
            firstFrameRendered: Boolean,
            isBackgroundAudioOnly: Boolean,
            playWhenReady: Boolean,
            isMultiView: Boolean,
            tunnelingActive: Boolean,
            tunnelingAlreadyFailed: Boolean,
            hdrFallbackAttempted: Boolean,
            isDolbyVisionOrHdr10Plus: Boolean,
        ): BlackScreenWatchdogAction {
            if (!playWhenReady || isBackgroundAudioOnly || firstFrameRendered || !hasVideoTrack || !videoSelected) {
                return BlackScreenWatchdogAction.NONE
            }
            if (tunnelingActive && !tunnelingAlreadyFailed) {
                return BlackScreenWatchdogAction.DISABLE_TUNNELING_AND_RETRY
            }
            if (!isMultiView && isDolbyVisionOrHdr10Plus && !hdrFallbackAttempted) {
                return BlackScreenWatchdogAction.HDR_FALLBACK_AND_RETRY
            }
            return if (!isMultiView) BlackScreenWatchdogAction.DECODER_FAILURE_FOR_MPV else BlackScreenWatchdogAction.NONE
        }

        internal fun retryDelayForHttpStatus(
            statusCode: Int?,
            errorCount: Int,
            maxRetryCount: Int,
            defaultDelayMs: Long,
        ): Long {
            if (statusCode == 460) {
                return if (errorCount <= 2) (500L * errorCount).coerceAtMost(1_500L) else C.TIME_UNSET
            }
            if (statusCode != null && statusCode in FAST_FAIL_HTTP_STATUSES) {
                return C.TIME_UNSET
            }
            return if (errorCount <= maxRetryCount) defaultDelayMs else C.TIME_UNSET
        }

        /**
         * Maps Dialbird's [DoviProfile7Mode] to ExoplayerHdrUtils's [TransformStrategy], or `null`
         * when [DoviProfile7Mode.PASS_RAW] requests bypassing bitstream rewriting completely (unless
         * [stripHdr10PlusSei] is requested).
         */
        @JvmOverloads
        fun doviTransformStrategyFor(
            mode: DoviProfile7Mode,
            stripHdr10PlusSei: Boolean = false,
        ): TransformStrategy? {
            val hdr10Plus = if (stripHdr10PlusSei) Hdr10PlusStrategy.DISCARD else Hdr10PlusStrategy.KEEP
            return when (mode) {
                DoviProfile7Mode.CONVERT_TO_8_1 -> TransformStrategy(
                    doviP7Fel = DoviStrategy.CONVERT_TO_P8,
                    doviP7Mel = DoviStrategy.CONVERT_TO_P8,
                    doviHdr10Plus = hdr10Plus,
                )
                DoviProfile7Mode.PASS_RAW -> if (stripHdr10PlusSei) {
                    TransformStrategy(
                        doviP7Fel = DoviStrategy.KEEP,
                        doviP7Mel = DoviStrategy.KEEP,
                        doviHdr10Plus = Hdr10PlusStrategy.DISCARD,
                    )
                } else {
                    null
                }
                DoviProfile7Mode.FORCE_HDR10 -> TransformStrategy(
                    doviP7Fel = DoviStrategy.DISCARD,
                    doviP7Mel = DoviStrategy.DISCARD,
                    doviHdr10Plus = hdr10Plus,
                )
            }
        }

        fun hasTunnelingIncompatibleAudioProcessing(config: PlayerEngineConfig): Boolean =
            config.stereoDownmix ||
                config.broadcastLoudnessMode != BroadcastLoudnessMode.OFF ||
                config.clampedAudioGainPercent > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT ||
                config.audioSyncOffsetMs != 0

        /**
         * Enables hardware tunneling on single-view playback when explicitly requested OR for
         * non-live VOD playback on Android TV devices when Dolby Vision handling is active, while
         * excluding Bluetooth audio sinks and client AudioSink DSP/sync-offset paths.
         */
        @JvmOverloads
        fun shouldEnableTunneling(
            config: PlayerEngineConfig,
            isMultiView: Boolean,
            isLiveContent: Boolean,
            isTvDevice: Boolean,
            bluetoothAudioActive: Boolean = false,
            hasActiveAudioDspOrOffset: Boolean = hasTunnelingIncompatibleAudioProcessing(config),
        ): Boolean {
            if (isMultiView || bluetoothAudioActive || hasActiveAudioDspOrOffset) return false
            if (config.tunneledPlayback) return true
            return !isLiveContent && config.doviProfile7Mode != DoviProfile7Mode.PASS_RAW && isTvDevice
        }

        fun isTvDevice(context: Context): Boolean = runCatching {
            context.packageManager?.hasSystemFeature(PackageManager.FEATURE_LEANBACK) == true
        }.getOrDefault(false)

        data class PrePlaybackSmbFallbackPlan(
            val request: ResolvedPlaybackRequest,
            val fellBackToHttp: Boolean,
        )

        /**
         * Pure pre-playback SMB -> HTTP fallback planner: if an SMB share/file probe fails before
         * Media3 starts and an HTTP fallback URL is available, switches to HTTP and strips
         * [PLEX_SMB_FALLBACK_URL_HEADER].
         */
        fun resolvePrePlaybackSmbFallback(
            request: ResolvedPlaybackRequest,
            fallbackHttpUrl: String?,
            probeResult: PlexSmbProbeResult,
        ): PrePlaybackSmbFallbackPlan {
            val cleanFallback = fallbackHttpUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: request.headers[PLEX_SMB_FALLBACK_URL_HEADER]?.trim()?.takeIf { it.isNotEmpty() }
            if (probeResult is PlexSmbProbeResult.Unreachable &&
                PlexSmbUri.isAnySmbUri(request.url) &&
                !cleanFallback.isNullOrBlank()
            ) {
                return PrePlaybackSmbFallbackPlan(
                    request = request.copy(
                        url = cleanFallback,
                        headers = request.headers - PLEX_SMB_FALLBACK_URL_HEADER,
                        resolvePortalLink = null,
                        resolvePortalLinkSuspend = null,
                    ),
                    fellBackToHttp = true,
                )
            }
            return PrePlaybackSmbFallbackPlan(request = request, fellBackToHttp = false)
        }

        /** True when [error] is an SMB/network I/O failure eligible for pre-start or mid-stream HTTP fallback. */
        fun isSmbIoError(error: Throwable?): Boolean {
            if (error == null) return false
            if (error is PlaybackException &&
                error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                )
            ) {
                return true
            }
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is IOException || cur is SMBApiException || cur is SMBRuntimeException) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        private class ConfinedLocalFileDataSource(
            private val context: Context,
            private val expectedFile: java.io.File?,
        ) : DataSource {
            private val delegate = FileDataSource()

            override fun addTransferListener(transferListener: TransferListener) {
                delegate.addTransferListener(transferListener)
            }

            override fun open(dataSpec: DataSpec): Long {
                verifyConfinedLocalFileTarget(
                    context = context,
                    expectedFile = expectedFile,
                    requestedUrl = dataSpec.uri.toString(),
                )
                return delegate.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                delegate.read(buffer, offset, length)

            override fun getUri(): android.net.Uri? = delegate.uri

            override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

            override fun close() = delegate.close()
        }

        internal fun verifyConfinedLocalFileTarget(
            context: Context,
            expectedFile: java.io.File?,
            requestedUrl: String,
        ): java.io.File {
            val target = expectedFile ?: throw java.io.IOException("Blocked unverified local file URI")
            val requested = MpvStreamSecurity.resolveVerifiedLocalFile(context, requestedUrl)
            if (requested == null || requested != target) {
                throw java.io.IOException("Blocked unauthorized local file read")
            }
            return requested
        }

        fun createLocalFileDataSourceFactory(
            context: Context,
            rawUrl: String,
            transferListener: TransferListener? = null,
        ): DataSource.Factory {
            val verifiedFile = MpvStreamSecurity.resolveVerifiedLocalFile(context, rawUrl)
            return DataSource.Factory {
                ConfinedLocalFileDataSource(
                    context = context,
                    expectedFile = verifiedFile,
                ).apply {
                    if (transferListener != null) {
                        addTransferListener(transferListener)
                    }
                }
            }
        }

        fun isFfmpegAudioAvailable(): Boolean = runCatching {
            androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable()
        }.getOrDefault(false)

        /** Linearly maps audio boost percentage `100..200%` to `LoudnessEnhancer` target gain `0..1000 mB` (+10 dB). */
        fun computeLoudnessEnhancerGainMb(percent: Int): Int {
            val clamped = PlaybackConstants.clampAudioGainPercent(percent)
            return (clamped - PlaybackConstants.MIN_AUDIO_GAIN_PERCENT) * 10
        }

        /** Encodes hex (with optional UUID hyphens) or base64/base64url ClearKey values to unpadded base64url. */
        fun hexOrBase64UrlToBase64Url(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val dehyphenated = if ('-' in trimmed) trimmed.replace("-", "") else trimmed
            val isHex = dehyphenated.length % 2 == 0 &&
                dehyphenated.isNotEmpty() &&
                dehyphenated.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            if (isHex) {
                val bytes = ByteArray(dehyphenated.length / 2)
                for (i in bytes.indices) {
                    val hi = Character.digit(dehyphenated[i * 2], 16)
                    val lo = Character.digit(dehyphenated[i * 2 + 1], 16)
                    bytes[i] = ((hi shl 4) or lo).toByte()
                }
                return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            }
            return trimmed
                .replace('+', '-')
                .replace('/', '_')
                .trimEnd('=')
        }

        /** Builds W3C ClearKey license JSON bytes (`{"keys":[...],"type":"temporary"}`) for [LocalMediaDrmCallback]. */
        fun buildClearKeyLicenseJsonBytes(clearKeyPairs: Map<String, String>): ByteArray {
            val jsonObj = buildJsonObject {
                putJsonArray("keys") {
                    for ((kidRaw, keyRaw) in clearKeyPairs) {
                        val kid = hexOrBase64UrlToBase64Url(kidRaw)
                        val key = hexOrBase64UrlToBase64Url(keyRaw)
                        if (kid.isEmpty() || key.isEmpty()) continue
                        addJsonObject {
                            put("kty", "oct")
                            put("k", key)
                            put("kid", kid)
                        }
                    }
                }
                put("type", "temporary")
            }
            return jsonObj.toString().toByteArray(Charsets.UTF_8)
        }

        const val RECORDING_HANDOFF = "Watching paused for recording. You can watch again when a connection is free."
        const val RECORDING_HANDOFF_CODE = "RECORDING_HANDOFF"
        /** Custom session command behind the media notification / system-controls Stop button. */
        const val SESSION_COMMAND_STOP = "com.dialbird.app.session.STOP"
        const val MAX_LIVE_BACK_BUFFER_MS = 120_000
        internal val DEFAULT_TS_PAYLOAD_FLAGS: Int =
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
                DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS

        internal fun isSoftwareCodec(name: String, softwareOnlyFlag: Boolean): Boolean =
            softwareOnlyFlag ||
                name.startsWith("OMX.google.", ignoreCase = true) ||
                name.startsWith("c2.android.", ignoreCase = true) ||
                name.contains(".sw.", ignoreCase = true) ||
                name.endsWith(".sw", ignoreCase = true) ||
                name.startsWith("OMX.ffmpeg.", ignoreCase = true) ||
                name.startsWith("c2.ffmpeg.", ignoreCase = true)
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

        private val DV_PROFILE_REGEX = Regex("""^(?:dvhe|dvh1|dvav|dva1|dav1)\.(\d{2})(?:\.|$)""", RegexOption.IGNORE_CASE)
        private val INTERLACED_1080I_REGEX = Regex("""(?:^|[^a-z0-9])1080i(?:\d+)?(?:[^a-z0-9]|$)""", RegexOption.IGNORE_CASE)

        /** Extracts numeric Dolby Vision profile (e.g. 5, 7, 8, 10) from codec string, profile info, or label. */
        fun extractDolbyVisionProfile(videoFormat: Format?): Int {
            if (videoFormat == null) return 0
            val codecs = videoFormat.codecs.orEmpty().trim()
            if (codecs.isNotEmpty()) {
                for (raw in codecs.split(',', ' ', ';')) {
                    val match = DV_PROFILE_REGEX.find(raw.trim()) ?: continue
                    val parsed = match.groupValues[1].toIntOrNull()
                    if (parsed != null && parsed in 1..20) return parsed
                }
            }
            val mime = videoFormat.sampleMimeType.orEmpty().lowercase(Locale.US)
            if (mime == MimeTypes.VIDEO_DOLBY_VISION || mime == "video/dolby-vision" || hasDolbyVisionCodec(codecs.lowercase(Locale.US))) {
                val codecProfile = runCatching {
                    MediaCodecUtil.getCodecProfileAndLevel(videoFormat)?.first
                }.getOrNull()
                when (codecProfile) {
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvavPer -> return 1
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvavPen -> return 2
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDer -> return 3
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtr -> return 4
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn -> return 5
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDth -> return 6
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb -> return 7
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt -> return 8
                    MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvavSe -> return 9
                    1024 -> return 10 // CodecProfileLevel.DolbyVisionProfileDvav110 (API 33+)
                }
            }
            val labelLower = videoFormat.label.orEmpty().lowercase(Locale.US)
            Regex("""(?:profile\s*|dv\s*p)(\d{1,2})\b""").find(labelLower)?.let { m ->
                val p = m.groupValues[1].toIntOrNull()
                if (p != null && p in 1..20 && ("dolby" in labelLower || "dovi" in labelLower || "dv" in labelLower)) {
                    return p
                }
            }
            return 0
        }

        /** Returns true when dynamic SMPTE ST 2094-40 HDR10+ metadata or signaling is present on [videoFormat]. */
        fun hasHdr10PlusMetadata(videoFormat: Format?): Boolean {
            if (videoFormat == null) return false
            return hasHdr10PlusIndicators(videoFormat, videoFormat.codecs.orEmpty().trim().lowercase(Locale.US))
        }

        /** Extracts an object/spatial audio format tag (e.g. `"Dolby Atmos"`, `"DTS:X"`, `"IAMF"`, `"MPEG-H 3D"`) for diagnostics & badges. */
        fun extractAudioObjectFormat(
            audioFormat: Format?,
            passthroughActive: Boolean = false,
        ): String {
            if (audioFormat == null) return ""
            val mime = audioFormat.sampleMimeType.orEmpty().lowercase(Locale.US)
            val codecs = audioFormat.codecs.orEmpty().lowercase(Locale.US)
            val label = audioFormat.label.orEmpty().lowercase(Locale.US)
            val combined = "$mime $codecs $label"

            return when {
                "imax" in label || "imax enhanced" in combined -> "IMAX Enhanced"
                mime == MimeTypes.AUDIO_E_AC3_JOC ||
                    "ec+3" in codecs ||
                    "joc" in codecs ||
                    "atmos" in combined -> "Dolby Atmos"
                mime == MimeTypes.AUDIO_DTS_X ||
                    "dtsx" in codecs ||
                    "dts:x" in combined ||
                    "dts-x" in combined ||
                    "dts_uhd" in combined ||
                    mime == "audio/vnd.dts.uhd" -> "DTS:X"
                mime == "audio/iamf" || "iamf" in codecs || "iamf" in label -> "IAMF"
                mime == "audio/mpegh-mha1" ||
                    mime == "audio/mpegh-mhm1" ||
                    "mhm1" in codecs ||
                    "mhm2" in codecs ||
                    "mha1" in codecs ||
                    "mha2" in codecs ||
                    "mpeg-h" in label -> "MPEG-H 3D"
                mime == MimeTypes.AUDIO_AC4 || "ac-4" in codecs || "ac4" in label -> "AC-4"
                mime == MimeTypes.AUDIO_TRUEHD && passthroughActive -> "TrueHD"
                else -> ""
            }
        }

        /** Detects H.264 High 10 (Hi10P, profile_idc = 110) from codec string or AVCC/Annex-B initialization data. */
        fun isH264Hi10pFormat(format: Format?): Boolean {
            if (format == null) return false
            val mime = format.sampleMimeType.orEmpty().lowercase(Locale.US)
            val codecs = format.codecs.orEmpty().trim().lowercase(Locale.US)
            val looksH264 = mime == MimeTypes.VIDEO_H264 ||
                mime == "video/h264" ||
                codecs.startsWith("avc1") ||
                codecs.startsWith("avc3") ||
                codecs.contains("h264")
            if (!looksH264) return false

            for (raw in codecs.split(',', ' ', ';')) {
                val tok = raw.trim()
                if ((tok.startsWith("avc1.") || tok.startsWith("avc3.")) && tok.length >= 7) {
                    val profileHex = tok.substring(5, 7)
                    if (profileHex.equals("6e", ignoreCase = true)) return true
                }
            }
            for (initBytes in format.initializationData) {
                val spsProfileIdc = extractH264ProfileIdc(initBytes)
                if (spsProfileIdc == 110) return true
            }
            val labelLower = format.label.orEmpty().lowercase(Locale.US)
            if ("hi10p" in labelLower || "high 10" in labelLower) return true
            val codecProfile = runCatching {
                MediaCodecUtil.getCodecProfileAndLevel(format)?.first
            }.getOrNull()
            return codecProfile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
        }

        /** Detects interlaced 1080i broadcast streams via H.264 SPS `frame_mbs_only_flag`, MPEG-2 broadcast cues, or labels/URLs. */
        fun isInterlaced1080Broadcast(
            format: Format?,
            streamUrl: String = "",
            isLive: Boolean = false,
        ): Boolean {
            if (format == null) return false
            val label = format.label.orEmpty()
            val urlLower = streamUrl.lowercase(Locale.US)
            if (INTERLACED_1080I_REGEX.containsMatchIn(label) ||
                INTERLACED_1080I_REGEX.containsMatchIn(urlLower)
            ) {
                return true
            }
            val width = format.width
            val height = format.height
            val is1080Height = height in 1072..1088 || (width >= 1440 && height in 540..544)
            if (!is1080Height) return false

            val mime = format.sampleMimeType.orEmpty().lowercase(Locale.US)
            if (mime == MimeTypes.VIDEO_H264 || format.codecs.orEmpty().lowercase(Locale.US).startsWith("avc")) {
                for (initBytes in format.initializationData) {
                    val interlaced = parseH264SpsInterlaced(initBytes)
                    if (interlaced != null) return interlaced
                }
            }
            if (mime == MimeTypes.VIDEO_MPEG2 && isLive) {
                return true
            }
            return false
        }

        /**
         * Determines whether [format] on [streamUrl] should route cleanly to libmpv instead of Media3:
         * H.264 Hi10P without HW decoder, unsupported VVC/H.266, unsupported DV Profile 10,
         * MediaTek VC-1 MKVs (or VC-1 without HW decoder), and interlaced 1080i broadcast streams.
         */
        fun shouldRouteFormatToLibMpv(
            format: Format?,
            streamUrl: String = "",
            isLive: Boolean = false,
            capabilities: DeviceCapabilitySnapshot? = null,
            supportsH264Hi10pHardware: Boolean = false,
            hasMediaTekVc1Quirk: Boolean = false,
        ): String? {
            if (format == null) return null
            val mime = format.sampleMimeType.orEmpty().lowercase(Locale.US)
            val codecs = format.codecs.orEmpty().lowercase(Locale.US)

            if (isH264Hi10pFormat(format) && !supportsH264Hi10pHardware) {
                return "H.264 Hi10P requires libmpv software decode on this device"
            }
            if ((DeviceMediaCapabilities.isVvcMimeType(mime) || "vvc" in codecs || "h266" in codecs) &&
                capabilities?.supportsVvcHardware == false
            ) {
                return "VVC/H.266 hardware decoder unavailable"
            }
            val dvProfile = extractDolbyVisionProfile(format)
            if (dvProfile == 10 && capabilities?.supportsDvProfile10 == false) {
                return "Dolby Vision Profile 10 hardware decoder unavailable"
            }
            if (DeviceMediaCapabilities.isVc1MimeType(mime) || "wvc1" in codecs || "vc1" in codecs) {
                val container = format.containerMimeType.orEmpty().lowercase(Locale.US)
                val urlLower = streamUrl.lowercase(Locale.US)
                val isMkv = "matroska" in container ||
                    "webm" in container ||
                    urlLower.contains(".mkv")
                if ((hasMediaTekVc1Quirk && isMkv) || capabilities?.supportsVc1Hardware == false) {
                    return if (hasMediaTekVc1Quirk && isMkv) {
                        "MediaTek VC-1 MKV routed to libmpv"
                    } else {
                        "VC-1 hardware decoder unavailable"
                    }
                }
            }
            if (isInterlaced1080Broadcast(format, streamUrl, isLive)) {
                return "Interlaced 1080i broadcast stream routed to libmpv"
            }
            return null
        }

        private fun extractH264SpsNal(initBytes: ByteArray): ByteArray? {
            if (initBytes.size < 4) return null
            // AVCC decoder configuration record: configurationVersion == 1
            if (initBytes[0].toInt() == 1 && initBytes.size >= 8) {
                val numSps = initBytes[5].toInt() and 0x1F
                if (numSps > 0) {
                    val spsLen = ((initBytes[6].toInt() and 0xFF) shl 8) or (initBytes[7].toInt() and 0xFF)
                    if (spsLen > 0 && 8 + spsLen <= initBytes.size) {
                        return initBytes.copyOfRange(8, 8 + spsLen)
                    }
                }
            }
            // Annex-B start code scan for nal_unit_type == 7 (SPS)
            var i = 0
            while (i + 3 < initBytes.size) {
                val startCodeLen = when {
                    initBytes[i].toInt() == 0 && initBytes[i + 1].toInt() == 0 && initBytes[i + 2].toInt() == 1 -> 3
                    i + 4 < initBytes.size &&
                        initBytes[i].toInt() == 0 &&
                        initBytes[i + 1].toInt() == 0 &&
                        initBytes[i + 2].toInt() == 0 &&
                        initBytes[i + 3].toInt() == 1 -> 4
                    else -> 0
                }
                if (startCodeLen > 0) {
                    val nalStart = i + startCodeLen
                    if (nalStart < initBytes.size && (initBytes[nalStart].toInt() and 0x1F) == 7) {
                        var nalEnd = initBytes.size
                        var j = nalStart + 1
                        while (j + 2 < initBytes.size) {
                            if (initBytes[j].toInt() == 0 && initBytes[j + 1].toInt() == 0 &&
                                (initBytes[j + 2].toInt() == 1 || (j + 3 < initBytes.size && initBytes[j + 2].toInt() == 0 && initBytes[j + 3].toInt() == 1))
                            ) {
                                nalEnd = j
                                break
                            }
                            j++
                        }
                        return initBytes.copyOfRange(nalStart, nalEnd)
                    }
                    i = nalStart
                } else {
                    i++
                }
            }
            return null
        }

        private fun extractH264ProfileIdc(initBytes: ByteArray): Int? {
            val sps = extractH264SpsNal(initBytes) ?: return null
            return if (sps.size >= 4) (sps[1].toInt() and 0xFF) else null
        }

        /** Parses H.264 SPS RBSP `frame_mbs_only_flag`; returns true if interlaced (flag == 0), false if progressive (flag == 1), null if invalid. */
        internal fun parseH264SpsInterlaced(initBytes: ByteArray): Boolean? {
            val nal = extractH264SpsNal(initBytes) ?: return null
            if (nal.size < 5) return null
            // Strip NAL header byte and emulation_prevention_three_byte (00 00 03 -> 00 00)
            val rbsp = ByteArray(nal.size)
            var rbspLen = 0
            var zeros = 0
            for (idx in 1 until nal.size) {
                val b = nal[idx].toInt() and 0xFF
                if (zeros >= 2 && b == 0x03) {
                    zeros = 0
                    continue
                }
                rbsp[rbspLen++] = nal[idx]
                zeros = if (b == 0) zeros + 1 else 0
            }
            if (rbspLen < 4) return null
            val profileIdc = rbsp[0].toInt() and 0xFF
            var bitOffset = 24 // profile_idc (8) + constraint_flags (8) + level_idc (8)
            val totalBits = rbspLen * 8

            fun readBit(): Int? {
                if (bitOffset >= totalBits) return null
                val byteIdx = bitOffset ushr 3
                val shift = 7 - (bitOffset and 7)
                bitOffset++
                return (rbsp[byteIdx].toInt() ushr shift) and 1
            }

            fun readUe(): Int? {
                var leadingZeros = 0
                while (true) {
                    val b = readBit() ?: return null
                    if (b == 0) leadingZeros++ else break
                    if (leadingZeros > 24) return null
                }
                var value = 1
                repeat(leadingZeros) {
                    val b = readBit() ?: return null
                    value = (value shl 1) or b
                }
                return value - 1
            }

            fun readSe(): Int? {
                val u = readUe() ?: return null
                val mag = (u + 1) ushr 1
                return if ((u and 1) != 0) mag else -mag
            }

            readUe() ?: return null // seq_parameter_set_id
            if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244 ||
                profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118 ||
                profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134 || profileIdc == 135
            ) {
                val chromaFormatIdc = readUe() ?: return null
                if (chromaFormatIdc == 3) {
                    readBit() ?: return null // separate_colour_plane_flag
                }
                readUe() ?: return null // bit_depth_luma_minus8
                readUe() ?: return null // bit_depth_chroma_minus8
                readBit() ?: return null // qpprime_y_zero_transform_bypass_flag
                val seqScalingMatrixPresent = readBit() ?: return null
                if (seqScalingMatrixPresent == 1) {
                    val listCount = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until listCount) {
                        val present = readBit() ?: return null
                        if (present == 1) {
                            val size = if (i < 6) 16 else 64
                            var lastScale = 8
                            var nextScale = 8
                            for (j in 0 until size) {
                                if (nextScale != 0) {
                                    val delta = readSe() ?: return null
                                    nextScale = (lastScale + delta + 256) and 0xFF
                                }
                                lastScale = if (nextScale == 0) lastScale else nextScale
                            }
                        }
                    }
                }
            }
            readUe() ?: return null // log2_max_frame_num_minus4
            val pocType = readUe() ?: return null
            if (pocType == 0) {
                readUe() ?: return null
            } else if (pocType == 1) {
                readBit() ?: return null
                readSe() ?: return null
                readSe() ?: return null
                val numRefFramesInPoc = readUe() ?: return null
                repeat(numRefFramesInPoc) { readSe() ?: return null }
            }
            readUe() ?: return null // max_num_ref_frames
            readBit() ?: return null // gaps_in_frame_num_value_allowed_flag
            readUe() ?: return null // pic_width_in_mbs_minus1
            readUe() ?: return null // pic_height_in_map_units_minus1
            val frameMbsOnlyFlag = readBit() ?: return null
            return frameMbsOnlyFlag == 0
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

        @JvmOverloads
        fun classifyErrorCode(error: Throwable?, isMultiView: Boolean = false): PlaybackErrorCode = when {
            error == null -> PlaybackErrorCode.NONE
            com.dialbird.app.data.ingest.CredentialTransportException.find(error) != null -> PlaybackErrorCode.TRANSPORT_BLOCKED
            isCodecResourceExhausted(error, isMultiView = isMultiView) -> PlaybackErrorCode.CODEC_EXHAUSTED
            else -> PlaybackErrorCode.UNAVAILABLE
        }

        /**
         * Adds the request's playlist/custom headers only to requests for the exact playback [origin].
         *
         * The playlist `Cookie` is not set as a raw header: OkHttp's BridgeInterceptor replaces any user
         * `Cookie` header as soon as the playback cookie jar holds a cookie for the host (for example a CDN
         * load-balancer `Set-Cookie` on the first manifest), which would drop the playlist session cookie from
         * every later reload and segment. It travels as a [PlaylistCookieSeed] tag instead and
         * [PlaylistCookieMergeInterceptor] merges it with the jar's cookies on the same origin.
         */
        internal fun withOriginHeaders(request: Request, origin: HttpUrl?, headers: Map<String, String>): Request {
            val url = request.url
            if (headers.isEmpty() || origin == null || origin.scheme != url.scheme ||
                origin.host != url.host || origin.port != url.port) return request
            return request.newBuilder().apply {
                val playlistCookies = ArrayList<String>(1)
                headers.forEach { (name, value) ->
                    if (name.equals("Cookie", ignoreCase = true)) {
                        value.trim().takeIf { it.isNotEmpty() }?.let(playlistCookies::add)
                    } else {
                        header(name, value)
                    }
                }
                if (playlistCookies.isNotEmpty()) {
                    tag(PlaylistCookieSeed::class.java, PlaylistCookieSeed(origin, playlistCookies.joinToString("; ")))
                }
            }.build()
        }

        /**
         * Joins the jar's `Cookie` header (server `Set-Cookie`s) with the playlist cookie: a server cookie with
         * the same name wins (as in a browser), every other playlist cookie is kept.
         */
        internal fun mergePlaylistCookieHeader(jarHeader: String?, playlistHeader: String): String {
            val jarPairs = jarHeader?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            val jarNames = jarPairs.mapTo(HashSet()) { it.substringBefore('=').trim() }
            val extra = playlistHeader.split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.substringBefore('=').trim() !in jarNames }
            return (jarPairs + extra).joinToString("; ")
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
                path.endsWith(".aac") || path.endsWith(".mp3") || path.endsWith(".m4a") ||
                    path.endsWith(".flac") || path.endsWith(".ogg") || path.endsWith(".opus") -> StreamFormat.PROGRESSIVE_GENERIC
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

        internal fun isOriginPolicyBlock(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.take(12).any {
                it is IOException && it.message?.startsWith("Blocked ", ignoreCase = true) == true
            }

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
                val renderer = error as? ExoPlaybackException
                when (MimeTypes.getTrackType(renderer?.rendererFormat?.sampleMimeType)) {
                    C.TRACK_TYPE_VIDEO -> return false
                    C.TRACK_TYPE_AUDIO -> return true
                }
                val msg = buildString {
                    var c: Throwable? = error
                    var d = 0
                    while (c != null && d < 6) {
                        append(c.message.orEmpty()).append(' ')
                        c = c.cause
                        d++
                    }
                }.lowercase(Locale.US)
                if ("video/" in msg || "videorenderer" in msg) return false
                if ("audio" in msg || "ac3" in msg || "ec-3" in msg || "truehd" in msg || "atmos" in msg || "mp2" in msg) {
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
                    isSoftwareCodec(
                        name = info.name,
                        softwareOnlyFlag = android.os.Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly,
                    )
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

        @JvmOverloads
        fun isCodecResourceExhausted(error: Throwable?, isMultiView: Boolean = false): Boolean {
            if (error == null) return false
            val pex = error as? PlaybackException
            return isCodecResourceExhausted(
                error = error,
                errorCode = pex?.errorCode,
                isAudioError = pex != null && isAudioDecoderError(pex),
                isHttpError = httpResponse(error) != null,
                isMultiView = isMultiView,
            )
        }

        internal fun isCodecResourceExhausted(
            error: Throwable?,
            errorCode: Int?,
            isAudioError: Boolean,
            isHttpError: Boolean,
            isMultiView: Boolean = false,
        ): Boolean {
            if (error == null) return false
            val isDecoderInitFailed = errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
            val isDecoderErrorCode = errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is MediaCodec.CodecException) {
                    if (cur.isTransient ||
                        cur.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
                        cur.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED
                    ) {
                        return true
                    }
                    val diag = runCatching { cur.diagnosticInfo }.getOrNull().orEmpty()
                    if (hasResourceExhaustionDiagnostic(diag) || hasResourceExhaustionDiagnostic(cur.message.orEmpty())) {
                        return true
                    }
                } else if (cur is IllegalStateException && isDecoderInitFailed && !isAudioError) {
                    return true
                } else if (cur is OutOfMemoryError && !isHttpError && !isAudioError) {
                    return true
                }
                if (!isHttpError && !isAudioError) {
                    val isCodecOrMv = isDecoderErrorCode ||
                        isMultiView ||
                        cur is IllegalStateException ||
                        cur::class.java.simpleName.contains("Codec", ignoreCase = true) ||
                        cur::class.java.simpleName.contains("Decoder", ignoreCase = true)
                    if (isCodecOrMv && hasResourceExhaustionDiagnostic(cur.message.orEmpty())) {
                        return true
                    }
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        private fun hasResourceExhaustionDiagnostic(text: String): Boolean {
            if (text.isBlank()) return false
            val lower = text.lowercase(Locale.US)
            return "no_memory" in lower ||
                "no memory" in lower ||
                "out of memory" in lower ||
                "decoder oom" in lower ||
                "codec oom" in lower ||
                "insufficient" in lower ||
                "reclaimed" in lower ||
                "no_more_instances" in lower ||
                "max concurrent" in lower ||
                "omx_errorinsufficientresources" in lower ||
                ("resource" in lower && ("exhaust" in lower || "unavailable" in lower || "busy" in lower || "limit" in lower)) ||
                ("too many" in lower && ("codec" in lower || "decoder" in lower || "instance" in lower))
        }

        internal const val ABR_STALL_THRESHOLD_MS: Long = 3_500L
        internal const val ABR_MAX_COMPLETION_FRACTION: Float = 0.50f
        internal const val ABR_BUFFER_SAFETY_FLOOR_US: Long = 4_000_000L
        internal const val PARSER_TRACK_FALLBACK_EXCLUSION_MS: Long = 60_000L
        private const val MAX_GUARDED_HEVC_DV_INPUT_SIZE_BYTES: Int = 16 * 1024 * 1024

        internal fun isMedia3PinnedForCodecStepDown(
            slotIndex: Int,
            isMultiView: Boolean,
            request: ResolvedPlaybackRequest?,
            engineConfig: PlayerEngineConfig,
        ): Boolean {
            if (isMultiView || slotIndex != 0) return true
            val drm = request?.drmConfig
            if (drm != null && drm.scheme != DrmScheme.NONE) return true
            val effectivePref = if (request != null && request.preferredEngine != PlaybackEnginePreference.AUTO) {
                request.preferredEngine
            } else {
                engineConfig.playbackEnginePreference
            }
            return effectivePref != PlaybackEnginePreference.AUTO
        }

        internal fun nextResolutionStepDownTier(
            currentTier: VideoResolutionTier?,
            observedHeight: Int = 0,
            isMultiView: Boolean = false,
            displayMaxHeight: Int = 0,
        ): VideoResolutionTier? {
            if (currentTier != null) {
                val tiers = VideoResolutionTier.entries
                val nextIdx = currentTier.ordinal + 1
                return if (nextIdx < tiers.size) tiers[nextIdx] else null
            }
            val effectiveHeight = when {
                observedHeight > 0 -> observedHeight
                isMultiView -> 1080
                displayMaxHeight > 0 -> displayMaxHeight
                else -> 2160
            }
            return when {
                effectiveHeight > 2160 -> VideoResolutionTier.UHD_2160P
                effectiveHeight > 1080 -> VideoResolutionTier.FHD_1080P
                effectiveHeight > 720 -> VideoResolutionTier.HD_720P
                effectiveHeight > 480 -> VideoResolutionTier.SD_480P
                else -> null
            }
        }

        internal fun resolveCodecStepDownResumePositionMs(
            isLive: Boolean,
            currentPositionMs: Long,
            lastPositionMs: Long,
            lastStartPositionMs: Long,
        ): Long {
            if (isLive) return C.TIME_UNSET
            if (currentPositionMs > 0L) return currentPositionMs
            if (lastPositionMs > 0L) return lastPositionMs
            if (lastStartPositionMs > 0L) return lastStartPositionMs
            return C.TIME_UNSET
        }

        internal fun resolveChunkContentLengthBytes(chunk: Chunk): Long {
            val specLen = chunk.dataSpec.length
            if (specLen > 0L) return specLen
            val headerVal = chunk.responseHeaders["Content-Length"]?.firstOrNull()
                ?: chunk.responseHeaders.entries
                    .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
                    ?.value?.firstOrNull()
            return headerVal?.toLongOrNull()?.takeIf { it > 0L } ?: C.LENGTH_UNSET.toLong()
        }

        internal fun shouldCancelAdaptiveChunkLoad(
            elapsedLoadMs: Long,
            bytesLoaded: Long,
            contentLengthBytes: Long,
            bufferedAheadUs: Long,
            hasLowerBitrateAlternative: Boolean,
            stallThresholdMs: Long = ABR_STALL_THRESHOLD_MS,
            maxCompletionFraction: Float = ABR_MAX_COMPLETION_FRACTION,
            bufferSafetyFloorUs: Long = ABR_BUFFER_SAFETY_FLOOR_US,
        ): Boolean {
            if (!hasLowerBitrateAlternative) return false
            if (elapsedLoadMs <= stallThresholdMs) return false
            if (bufferedAheadUs >= bufferSafetyFloorUs) return false
            if (contentLengthBytes > 0L) {
                val fraction = bytesLoaded.coerceAtLeast(0L).toFloat() / contentLengthBytes.toFloat()
                if (fraction >= maxCompletionFraction) return false
            }
            return true
        }

        internal fun hasParserException(error: Throwable?): Boolean {
            var cur = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is ParserException) return true
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun isFireTvStick4kMax(deviceModel: String = Build.MODEL.orEmpty()): Boolean =
            deviceModel.trim().equals("AFTKA", ignoreCase = true)

        internal fun isHev1Codec(format: Format): Boolean =
            format.sampleMimeType.equals(MimeTypes.VIDEO_H265, ignoreCase = true) &&
                (format.codecs?.contains("hev1", ignoreCase = true) == true)

        internal fun shouldStripHdrStaticInfoForQuirk(
            deviceModel: String,
            format: Format,
        ): Boolean = isFireTvStick4kMax(deviceModel) && isHev1Codec(format)

        internal fun applyDeviceMediaFormatQuirks(
            mediaFormat: MediaFormat,
            format: Format,
            deviceModel: String = Build.MODEL.orEmpty(),
        ) {
            if (shouldStripHdrStaticInfoForQuirk(deviceModel, format) &&
                mediaFormat.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
            ) {
                mediaFormat.removeKey(MediaFormat.KEY_HDR_STATIC_INFO)
            }
        }

        internal fun computeGuardedCodecMaxValues(
            codecName: String,
            format: Format,
            baseWidth: Int,
            baseHeight: Int,
            baseInputSize: Int,
            deviceModel: String = Build.MODEL.orEmpty(),
        ): GuardedCodecMaxValues {
            val guardedWidth = if (codecName.equals("OMX.amlogic.avc.decoder.awesome", ignoreCase = true)) {
                maxOf(baseWidth, 1920)
            } else {
                baseWidth
            }
            val guardedHeight = if (codecName.equals("OMX.amlogic.avc.decoder.awesome", ignoreCase = true)) {
                maxOf(baseHeight, 1089)
            } else {
                baseHeight
            }
            val mime = format.sampleMimeType.orEmpty()
            val isHevcOrDv = mime.equals(MimeTypes.VIDEO_H265, ignoreCase = true) ||
                mime.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)
            val guardedInputSize = if (isHevcOrDv) {
                val effectiveW = maxOf(guardedWidth, format.width).coerceAtLeast(0)
                val effectiveH = maxOf(guardedHeight, format.height).coerceAtLeast(0)
                val floorBytes = if (effectiveW > 0 && effectiveH > 0) {
                    ((effectiveW.toLong() * effectiveH.toLong() * 3L) / 6L)
                        .coerceAtMost(MAX_GUARDED_HEVC_DV_INPUT_SIZE_BYTES.toLong())
                        .toInt()
                } else {
                    0
                }
                when {
                    baseInputSize > 0 -> {
                        val boosted = ((baseInputSize.toLong() * 3L) / 2L)
                            .coerceAtMost(MAX_GUARDED_HEVC_DV_INPUT_SIZE_BYTES.toLong())
                            .toInt()
                        maxOf(baseInputSize, boosted, floorBytes)
                    }
                    isFireTvStick4kMax(deviceModel) && floorBytes > 0 -> floorBytes
                    else -> baseInputSize
                }
            } else {
                baseInputSize
            }
            return GuardedCodecMaxValues(guardedWidth, guardedHeight, guardedInputSize)
        }

        internal suspend fun materializePortalRequest(
            request: ResolvedPlaybackRequest,
        ): Result<ResolvedPlaybackRequest> {
            if (request.resolvePortalLink == null && request.resolvePortalLinkSuspend == null) {
                return Result.success(request)
            }
            return com.dialbird.app.data.config.runSuspendCatching {
                com.dialbird.app.data.ingest.SyncRequests.run { request.materializeAsync() }
            }
        }
    }
}
