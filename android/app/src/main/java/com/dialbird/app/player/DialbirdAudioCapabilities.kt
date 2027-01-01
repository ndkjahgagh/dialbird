package com.dialbird.app.player

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves effective Media3 [AudioCapabilities] and FFmpeg routing policy for Dialbird v3.4.0:
 * - Honors [PlayerEngineConfig.audioOutputMode] and [PlayerEngineConfig.plexAudioPassthroughCodecs].
 * - Supports opt-in TCL QM8L eARC TrueHD bitstream forcing (`forceTrueHdPassthrough`), with automatic
 *   7.1 24-bit LPCM fallback when `bitstreamForceFailed` trips on an [AudioSink] init/write error.
 * - Suppresses compressed passthrough and `forceTrueHdPassthrough` transiently while Bluetooth audio
 *   output sinks (A2DP / SCO / BLE / Hearing Aid) are active without tripping permanent failure.
 * - Probes exact direct audio support via `AudioManager.getDirectProfilesForAttributes` (API 33+)
 *   and `AudioTrack.isDirectPlaybackSupported` (API 29-32) + `AudioTrack` construct/release checks
 *   across AC-4, MPEG-H, DTS-UHD P2 (API 34+), and reflection-safe IAMF (API 36+).
 * - Forces multichannel AAC (`> 2ch`) onto [androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer] so
 *   Android TV platform AAC decoders never silently downmix 5.1/7.1 library streams to 2.0 stereo.
 */
@UnstableApi
object DialbirdAudioCapabilities {

    private const val MIN_TRUEHD_CHANNEL_COUNT = 8
    private const val DEFAULT_LPCM_CHANNEL_COUNT = 8

    /** Pure-Kotlin audio capability spec so filtering and TrueHD override logic are JVM unit-testable. */
    data class EffectiveAudioSpec(
        val encodings: IntArray,
        val maxChannelCount: Int,
        val isPcmOnly: Boolean,
        val trueHdForced: Boolean,
    ) {
        fun supportsEncoding(encoding: Int): Boolean = encodings.any { it == encoding }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is EffectiveAudioSpec) return false
            return encodings.contentEquals(other.encodings) &&
                maxChannelCount == other.maxChannelCount &&
                isPcmOnly == other.isPcmOnly &&
                trueHdForced == other.trueHdForced
        }

        override fun hashCode(): Int {
            var result = encodings.contentHashCode()
            result = 31 * result + maxChannelCount
            result = 31 * result + isPcmOnly.hashCode()
            result = 31 * result + trueHdForced.hashCode()
            return result
        }
    }

    data class DirectAudioProbeResult(
        val encodings: Set<Int>,
        val maxChannelCount: Int,
        val bluetoothAudioActive: Boolean,
    )

    private data class DirectAudioProbeKey(
        val usage: Int,
        val contentType: Int,
        val flags: Int,
        val verifyAudioTrackProbe: Boolean,
    )

    // A route change replaces the whole cache. Delayed reads can only populate their original route.
    private class RouteProbes {
        val results = ConcurrentHashMap<DirectAudioProbeKey, DirectAudioProbeResult>()
        val pending = ConcurrentHashMap.newKeySet<DirectAudioProbeKey>()
    }

    @Volatile private var directAudioProbeCache = RouteProbes()

    private fun AudioAttributes.probeKey(verify: Boolean) =
        DirectAudioProbeKey(usage, contentType, flags, verify)

    internal val mediaMovieAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    private val prewarmScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    @Volatile
    internal var isMainThreadChecker: () -> Boolean = {
        runCatching { android.os.Looper.myLooper() == android.os.Looper.getMainLooper() }.getOrDefault(false)
    }

    fun invalidateDirectAudioProbeCache() {
        directAudioProbeCache = RouteProbes()
    }

    fun prewarmDirectAudioCapabilitiesAsync(
        context: Context,
        audioAttributes: AudioAttributes = mediaMovieAudioAttributes,
    ) {
        val route = directAudioProbeCache
        val key = audioAttributes.probeKey(true)
        if (route.results.containsKey(key) || !route.pending.add(key)) return
        val appCtx = context.applicationContext
        prewarmScope.launch {
            try {
                if (route === directAudioProbeCache) {
                    probeDirectAudioCapabilities(appCtx, audioAttributes)
                }
            } catch (_: RuntimeException) {
                // A disappearing route can interrupt a probe. Leave it uncached for the next request.
            } finally {
                route.pending.remove(key)
            }
        }
    }

    private val iamfEncodingsLazy: IntArray by lazy { resolveIamfEncodingsReflection() }

    private fun resolveIamfEncodingsReflection(): IntArray {
        if (Build.VERSION.SDK_INT < 36) return IntArray(0)
        return runCatching {
            AudioFormat::class.java.fields
                .filter { f ->
                    f.type == Int::class.javaPrimitiveType &&
                        f.name.startsWith("ENCODING_IAMF_")
                }
                .mapNotNull { f -> runCatching { f.getInt(null) }.getOrNull() }
                .filter { it > 0 }
                .distinct()
                .toIntArray()
        }.getOrDefault(IntArray(0))
    }

    fun iamfEncodings(): IntArray = iamfEncodingsLazy

    fun mpeghEncodings(): IntArray = if (Build.VERSION.SDK_INT >= 31) {
        intArrayOf(
            AudioFormat.ENCODING_MPEGH_BL_L3,
            AudioFormat.ENCODING_MPEGH_BL_L4,
            AudioFormat.ENCODING_MPEGH_LC_L3,
            AudioFormat.ENCODING_MPEGH_LC_L4,
        )
    } else {
        IntArray(0)
    }

    fun dtsUhdP2EncodingOrNull(): Int? = if (Build.VERSION.SDK_INT >= 34) {
        AudioFormat.ENCODING_DTS_UHD_P2
    } else {
        null
    }

    private fun buildKnownDeviceEncodings(): IntArray {
        val list = ArrayList<Int>(24)
        list.addAll(
            listOf(
                C.ENCODING_PCM_16BIT,
                C.ENCODING_PCM_24BIT,
                C.ENCODING_PCM_32BIT,
                C.ENCODING_PCM_FLOAT,
                C.ENCODING_AC3,
                C.ENCODING_E_AC3,
                C.ENCODING_E_AC3_JOC,
                C.ENCODING_DTS,
                C.ENCODING_DTS_HD,
                C.ENCODING_DOLBY_TRUEHD,
                C.ENCODING_AC4,
                AudioFormat.ENCODING_IEC61937,
            ),
        )
        for (enc in mpeghEncodings()) list.add(enc)
        dtsUhdP2EncodingOrNull()?.let { list.add(it) }
        for (enc in iamfEncodings()) list.add(enc)
        return list.distinct().toIntArray()
    }

    private val KNOWN_DEVICE_ENCODINGS: IntArray by lazy { buildKnownDeviceEncodings() }

    private val BLUETOOTH_AUDIO_DEVICE_TYPES: Set<Int> by lazy {
        buildSet {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            add(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            add(AudioDeviceInfo.TYPE_HEARING_AID)
            if (Build.VERSION.SDK_INT >= 31) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                add(AudioDeviceInfo.TYPE_BLE_BROADCAST)
            }
        }
    }

    fun isBluetoothAudioDeviceType(type: Int): Boolean = type in BLUETOOTH_AUDIO_DEVICE_TYPES

    fun isBluetoothAudioOutputActive(
        context: Context,
        audioAttributes: AudioAttributes = AudioAttributes.DEFAULT,
    ): Boolean = runCatching {
        val am = context.applicationContext.getSystemService(AudioManager::class.java) ?: return@runCatching false
        if (Build.VERSION.SDK_INT >= 33) {
            val activeDevices = am.getAudioDevicesForAttributes(audioAttributes.audioAttributesV21.audioAttributes)
            if (activeDevices.isNotEmpty()) {
                return@runCatching activeDevices.any { isBluetoothAudioDeviceType(it.type) }
            }
        }
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        outputs.any { isBluetoothAudioDeviceType(it.type) }
    }.getOrDefault(false)

    fun isIamfEncoding(encoding: Int): Boolean = iamfEncodings().any { it == encoding }

    fun isMpeghEncoding(encoding: Int): Boolean = mpeghEncodings().any { it == encoding }

    fun isDtsUhdP2Encoding(encoding: Int): Boolean =
        dtsUhdP2EncodingOrNull() == encoding || encoding == C.ENCODING_DTS_UHD_P2

    fun encodingForCodec(codec: PlexAudioPassthroughCodec): Int = when (codec) {
        PlexAudioPassthroughCodec.AC3 -> C.ENCODING_AC3
        PlexAudioPassthroughCodec.EAC3 -> C.ENCODING_E_AC3
        PlexAudioPassthroughCodec.EAC3_JOC -> C.ENCODING_E_AC3_JOC
        PlexAudioPassthroughCodec.DTS -> C.ENCODING_DTS
        PlexAudioPassthroughCodec.DTS_HD -> C.ENCODING_DTS_HD
        PlexAudioPassthroughCodec.TRUEHD -> C.ENCODING_DOLBY_TRUEHD
    }

    /**
     * Probes exact compressed direct audio capabilities using `AudioManager.getDirectProfilesForAttributes`
     * (API 33+) or `AudioTrack.isDirectPlaybackSupported` (API 29-32), optionally verified with an
     * `AudioTrack.getMinBufferSize` + construct/release check.
     */
    @Suppress("DEPRECATION")
    fun probeDirectAudioCapabilities(
        context: Context,
        audioAttributes: AudioAttributes = AudioAttributes.DEFAULT,
        verifyAudioTrackProbe: Boolean = true,
        bluetoothAudioActiveOverride: Boolean? = null,
    ): DirectAudioProbeResult {
        val appCtx = context.applicationContext
        val route = directAudioProbeCache
        val btActive = bluetoothAudioActiveOverride ?: isBluetoothAudioOutputActive(appCtx, audioAttributes)
        // Pie has no direct-playback query. Media3 can still report HDMI encodings separately.
        if (Build.VERSION.SDK_INT < 29 || btActive) {
            return DirectAudioProbeResult(
                encodings = setOf(C.ENCODING_PCM_16BIT),
                maxChannelCount = 2,
                bluetoothAudioActive = btActive,
            )
        }
        val key = audioAttributes.probeKey(verifyAudioTrackProbe)
        route.results[key]?.let { return it }
        // A verified probe creates AudioTracks. Main never enters this lock or waits for verification.
        if (verifyAudioTrackProbe && !isMainThreadChecker()) {
            return synchronized(route) {
                route.results[key] ?: queryDirectAudio(appCtx, audioAttributes, true).also { route.results[key] = it }
            }
        }
        if (verifyAudioTrackProbe) prewarmDirectAudioCapabilitiesAsync(appCtx, audioAttributes)
        val fastKey = audioAttributes.probeKey(false)
        return route.results.getOrPut(fastKey) { queryDirectAudio(appCtx, audioAttributes, false) }
    }

    @Suppress("DEPRECATION")
    private fun queryDirectAudio(
        appCtx: Context,
        audioAttributes: AudioAttributes,
        effectiveVerify: Boolean,
    ): DirectAudioProbeResult {
        val androidAttrs = audioAttributes.audioAttributesV21.audioAttributes
        val encodings = LinkedHashSet<Int>()
        var maxChannels = 2

        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                val am = appCtx.getSystemService(AudioManager::class.java)
                val profiles = am?.getDirectProfilesForAttributes(androidAttrs).orEmpty()
                for (profile in profiles) {
                    val fmt = profile.format
                    if (fmt == AudioFormat.ENCODING_INVALID) continue
                    val chMasks = profile.channelMasks
                    val profileChannels = chMasks.maxOfOrNull { Integer.bitCount(it) }?.coerceAtLeast(2) ?: 2
                    val probeMask = chMasks.firstOrNull() ?: defaultChannelMaskForEncoding(fmt)
                    if (!effectiveVerify || isLinearPcmPlatformEncoding(fmt) ||
                        probeAudioTrackVerification(fmt, 48_000, probeMask, androidAttrs)
                    ) {
                        encodings.add(fmt)
                        maxChannels = maxOf(maxChannels, profileChannels)
                    }
                }
            }
        } else {
            val candidateEncodings = KNOWN_DEVICE_ENCODINGS.filter { !Util.isEncodingLinearPcm(it) }
            for (enc in candidateEncodings) {
                val chMask = defaultChannelMaskForEncoding(enc)
                val format = runCatching {
                    AudioFormat.Builder()
                        .setEncoding(enc)
                        .setSampleRate(48_000)
                        .setChannelMask(chMask)
                        .build()
                }.getOrNull() ?: continue
                val directSupported = runCatching {
                    AudioTrack.isDirectPlaybackSupported(format, androidAttrs)
                }.getOrDefault(false)
                if (directSupported && (!effectiveVerify || probeAudioTrackVerification(enc, 48_000, chMask, androidAttrs))) {
                    encodings.add(enc)
                    maxChannels = maxOf(maxChannels, Integer.bitCount(chMask))
                }
            }
        }

        val result = DirectAudioProbeResult(
            encodings = encodings,
            maxChannelCount = maxChannels.coerceAtLeast(2),
            bluetoothAudioActive = false,
        )
        return result
    }

    internal fun isLinearPcmPlatformEncoding(encoding: Int): Boolean =
        encoding == AudioFormat.ENCODING_PCM_16BIT ||
            encoding == AudioFormat.ENCODING_PCM_8BIT ||
            encoding == AudioFormat.ENCODING_PCM_FLOAT ||
            (Build.VERSION.SDK_INT >= 31 && (
                encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED ||
                    encoding == AudioFormat.ENCODING_PCM_32BIT
                ))

    /** `M253`: Returns `true` when [capabilities] supports at least one compressed/encoded bitstream format. */
    fun supportsAnyEncodedBitstream(capabilities: AudioCapabilities): Boolean =
        KNOWN_DEVICE_ENCODINGS.any { enc ->
            !Util.isEncodingLinearPcm(enc) && capabilities.supportsEncoding(enc)
        }

    private fun defaultChannelMaskForEncoding(encoding: Int): Int = when (encoding) {
        C.ENCODING_DOLBY_TRUEHD, C.ENCODING_DTS_HD, C.ENCODING_DTS_UHD_P2 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        C.ENCODING_AC3, C.ENCODING_E_AC3, C.ENCODING_E_AC3_JOC, C.ENCODING_DTS, C.ENCODING_AC4 -> AudioFormat.CHANNEL_OUT_5POINT1
        else -> AudioFormat.CHANNEL_OUT_STEREO
    }

    internal fun probeAudioTrackVerification(
        encoding: Int,
        sampleRateHz: Int,
        channelMask: Int,
        audioAttributes: android.media.AudioAttributes,
    ): Boolean = runCatching {
        val minBuf = AudioTrack.getMinBufferSize(sampleRateHz, channelMask, encoding)
        if (minBuf <= 0) return@runCatching false
        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRateHz)
            .setChannelMask(channelMask)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        runCatching { track.release() }
        true
    }.getOrDefault(false)

    /**
     * Pure resolution of effective encodings and max channel count given the raw device-reported
     * encodings, user [config], runtime [bitstreamForceFailed], [bluetoothAudioActive], and
     * [forceLocalPcmForDsp] state.
     */
    fun resolveEffectiveAudioSpec(
        deviceEncodings: Set<Int>,
        deviceMaxChannelCount: Int,
        config: PlayerEngineConfig,
        bitstreamForceFailed: Boolean = false,
        bluetoothAudioActive: Boolean = false,
        forceLocalPcmForDsp: Boolean = false,
    ): EffectiveAudioSpec {
        val safeChannels = deviceMaxChannelCount.coerceAtLeast(2)
        if (bluetoothAudioActive ||
            forceLocalPcmForDsp ||
            config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
            config.stereoDownmix ||
            bitstreamForceFailed
        ) {
            // PCM-only spec so FfmpegAudioRenderer / local DSP handles TrueHD/DTS-HD/EAC3 cleanly,
            // preserving any device-supported 24-bit/32-bit/float linear PCM encodings.
            val pcmEncodings = LinkedHashSet<Int>().apply {
                add(C.ENCODING_PCM_16BIT)
                for (enc in deviceEncodings) {
                    if (Util.isEncodingLinearPcm(enc)) add(enc)
                }
            }
            return EffectiveAudioSpec(
                encodings = pcmEncodings.toIntArray(),
                maxChannelCount = if (config.stereoDownmix || bluetoothAudioActive) {
                    2
                } else {
                    maxOf(safeChannels, DEFAULT_LPCM_CHANNEL_COUNT)
                },
                isPcmOnly = true,
                trueHdForced = false,
            )
        }

        val allowedPassthrough = config.plexAudioPassthroughCodecs.mapTo(LinkedHashSet()) { encodingForCodec(it) }
        val effective = LinkedHashSet<Int>()
        effective.add(C.ENCODING_PCM_16BIT)

        val allowAc3Family = PlexAudioPassthroughCodec.AC3 in config.plexAudioPassthroughCodecs ||
            PlexAudioPassthroughCodec.EAC3 in config.plexAudioPassthroughCodecs ||
            PlexAudioPassthroughCodec.EAC3_JOC in config.plexAudioPassthroughCodecs
        val allowDtsFamily = PlexAudioPassthroughCodec.DTS in config.plexAudioPassthroughCodecs ||
            PlexAudioPassthroughCodec.DTS_HD in config.plexAudioPassthroughCodecs

        for (enc in deviceEncodings) {
            when {
                Util.isEncodingLinearPcm(enc) -> effective.add(enc)
                enc in allowedPassthrough -> effective.add(enc)
                enc == AudioFormat.ENCODING_IEC61937 && allowedPassthrough.isNotEmpty() -> effective.add(enc)
                enc == C.ENCODING_AC4 && allowAc3Family -> effective.add(enc)
                isDtsUhdP2Encoding(enc) && allowDtsFamily -> effective.add(enc)
                (isMpeghEncoding(enc) || isIamfEncoding(enc)) && allowedPassthrough.isNotEmpty() -> effective.add(enc)
            }
        }

        var maxChannels = safeChannels
        var trueHdForced = false
        if (config.forceTrueHdPassthrough &&
            PlexAudioPassthroughCodec.TRUEHD in config.plexAudioPassthroughCodecs
        ) {
            effective.add(C.ENCODING_DOLBY_TRUEHD)
            maxChannels = maxOf(maxChannels, MIN_TRUEHD_CHANNEL_COUNT)
            trueHdForced = true
        }

        val hasCompressed = effective.any { !Util.isEncodingLinearPcm(it) }
        return EffectiveAudioSpec(
            encodings = effective.toIntArray(),
            maxChannelCount = maxChannels,
            isPcmOnly = !hasCompressed,
            trueHdForced = trueHdForced,
        )
    }

    /**
     * Builds the effective Media3 [AudioCapabilities] for a player slot:
     * - Returns PCM-only [AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES] when `SOFTWARE_PCM`,
     *   `stereoDownmix`, `bluetoothAudioActive`, `forceLocalPcmForDsp`, or `bitstreamForceFailed`
     *   is active so `FfmpegAudioRenderer` outputs lossless multichannel LPCM (up to 7.1 24-bit).
     * - Filters hardware-reported compressed encodings to [PlayerEngineConfig.plexAudioPassthroughCodecs].
     * - Injects [C.ENCODING_DOLBY_TRUEHD] with `maxChannelCount >= 8` when `forceTrueHdPassthrough`
     *   and `TRUEHD` are both enabled and Bluetooth is not active (TCL QM8L eARC testing).
     */
    @Suppress("DEPRECATION")
    fun buildEffectiveAudioCapabilities(
        context: Context,
        config: PlayerEngineConfig,
        bitstreamForceFailed: Boolean = false,
        audioAttributes: AudioAttributes = AudioAttributes.DEFAULT,
        forceLocalPcmForDsp: Boolean = false,
        bluetoothAudioActiveOverride: Boolean? = null,
    ): AudioCapabilities {
        val btActive = bluetoothAudioActiveOverride ?: isBluetoothAudioOutputActive(context, audioAttributes)
        if (btActive || config.stereoDownmix) {
            return AudioCapabilities(intArrayOf(C.ENCODING_PCM_16BIT), 2)
        }
        val deviceCaps = runCatching {
            AudioCapabilities.getCapabilities(context, audioAttributes, null)
        }.getOrElse {
            AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES
        }
        val directProbe = probeDirectAudioCapabilities(
            context = context,
            audioAttributes = audioAttributes,
            verifyAudioTrackProbe = true,
            bluetoothAudioActiveOverride = btActive,
        )

        val deviceEncodings = LinkedHashSet<Int>()
        for (enc in KNOWN_DEVICE_ENCODINGS) {
            if (deviceCaps.supportsEncoding(enc) || enc in directProbe.encodings) {
                deviceEncodings.add(enc)
            }
        }
        val spec = resolveEffectiveAudioSpec(
            deviceEncodings = deviceEncodings,
            deviceMaxChannelCount = maxOf(deviceCaps.maxChannelCount, directProbe.maxChannelCount),
            config = config,
            bitstreamForceFailed = bitstreamForceFailed,
            bluetoothAudioActive = btActive,
            forceLocalPcmForDsp = forceLocalPcmForDsp,
        )
        return AudioCapabilities(spec.encodings, spec.maxChannelCount)
    }

    /**
     * Returns `true` when [format] is multichannel AAC (`> 2` channels), which must be routed to
     * `FfmpegAudioRenderer` rather than Android TV's platform AAC decoder to avoid silent 2.0 stereo
     * downmixing across multichannel AAC movie/TV libraries.
     */
    fun shouldForceFfmpegForMultichannelAac(format: Format): Boolean =
        MimeTypes.AUDIO_AAC.equals(format.sampleMimeType, ignoreCase = true) &&
            format.channelCount > 2 &&
            format.cryptoType == C.CRYPTO_TYPE_NONE &&
            format.drmInitData == null

    fun shouldDeferMediaCodecForMultichannelAac(
        format: Format,
        supportsFfmpeg: Boolean,
        ffmpegFormatSupport: Int?,
    ): Boolean =
        supportsFfmpeg &&
            shouldForceFfmpegForMultichannelAac(format) &&
            ffmpegFormatSupport != null &&
            RendererCapabilities.getFormatSupport(ffmpegFormatSupport) == C.FORMAT_HANDLED

    private fun isAudioTrackPlaybackError(error: Throwable): Boolean =
        error is PlaybackException &&
            (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED)

    private fun inspectAudioSinkFailure(error: Throwable?): Pair<Boolean, Format?> {
        if (error == null) return false to null
        var isSinkFailure = isAudioTrackPlaybackError(error)
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 12) {
            val sinkFormat = when (cur) {
                is AudioSink.InitializationException -> {
                    isSinkFailure = true
                    cur.format
                }
                is AudioSink.WriteException -> {
                    isSinkFailure = true
                    cur.format
                }
                else -> null
            }
            if (sinkFormat != null) {
                return true to sinkFormat
            }
            cur = cur.cause
            depth++
        }
        return isSinkFailure to null
    }

    /**
     * `M143`: Returns `true` only when [error] is an AudioSink failure on an *encoded/compressed*
     * output stream (not a benign PCM AudioTrack write/init error), by inspecting the sink's
     * exception `format` (or falling back to the tracked `AudioTrack.audioFormat` encoding).
     */
    fun isEncodedAudioSinkFailure(error: Throwable?, trackedAudioEncoding: Int? = null): Boolean {
        val (isSinkFailure, sinkFormat) = inspectAudioSinkFailure(error)
        if (!isSinkFailure) return false
        if (sinkFormat != null) {
            val mime = sinkFormat.sampleMimeType
            return !mime.isNullOrBlank() && !mime.equals(MimeTypes.AUDIO_RAW, ignoreCase = true)
        }
        return trackedAudioEncoding != null && !isLinearPcmPlatformEncoding(trackedAudioEncoding)
    }

    /**
     * Returns `true` when [error] is an [AudioSink.InitializationException], [AudioSink.WriteException],
     * or Media3 `ERROR_CODE_AUDIO_TRACK_INIT_FAILED` / `ERROR_CODE_AUDIO_TRACK_WRITE_FAILED` that
     * warrants automatic fallback from bitstream passthrough to 7.1 LPCM / FFmpeg decoding.
     */
    fun isAudioSinkFailure(error: Throwable?): Boolean {
        if (error == null) return false
        if (isAudioTrackPlaybackError(error)) return true
        return inspectAudioSinkFailure(error).first
    }

    /** True when bitstream passthrough (or forced TrueHD passthrough) may be attempted for [config]. */
    fun isBitstreamPassthroughEligible(
        config: PlayerEngineConfig,
        bitstreamForceFailed: Boolean,
        bluetoothAudioActive: Boolean = false,
        forceLocalPcmForDsp: Boolean = false,
    ): Boolean = !bitstreamForceFailed &&
        !bluetoothAudioActive &&
        !forceLocalPcmForDsp &&
        !config.stereoDownmix &&
        config.audioOutputMode != AudioOutputMode.SOFTWARE_PCM &&
        (config.plexAudioPassthroughCodecs.isNotEmpty() || config.forceTrueHdPassthrough)
}
