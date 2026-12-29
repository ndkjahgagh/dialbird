package com.dialbird.app.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes as Media3AudioAttributes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.player.AndroidMpvPlaybackEngine.AudioPassthroughStage
import com.dialbird.app.player.AndroidMpvPlaybackEngine.DirectAudioProbeResult
import com.dialbird.app.player.AndroidMpvPlaybackEngine.MpvHdrInfo
import com.dialbird.app.player.api.ExternalSubtitleConfig
import com.dialbird.app.player.api.SlotPlaybackConfig
import dev.jdtech.mpv.MPVLib
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.Locale

/**
 * Pure and stateless configuration, option, HDR/audio classification, header/cookie scoping,
 * and log-parsing helpers for [AndroidMpvPlaybackEngine].
 */
@OptIn(UnstableApi::class)
internal object MpvOptionsBuilder {

    // On ES 2.0 the Android gpu-next path can report playing without presenting a
    // single frame. Keep the previous policy when the device omits its GLES version.
    internal fun allowGpuNext(reportedGlEsVersion: Int?): Boolean =
        reportedGlEsVersion == null || reportedGlEsVersion <= 0 || reportedGlEsVersion >= 0x0003_0000

    internal const val DEFAULT_SUB_MARGIN_Y = 58
    // Match Desktop (LibMpvPlaybackEngine) & Apple (AppleMpvOptionBuilder) to avoid FFmpeg's 5 MB / 5.0 s defaults.
    internal const val DEFAULT_DEMUXER_PROBESIZE = SharedMpvOptions.DEFAULT_DEMUXER_PROBESIZE
    internal const val DEFAULT_DEMUXER_ANALYZE_DURATION = SharedMpvOptions.DEFAULT_DEMUXER_ANALYZE_DURATION

    /**
     * Structural options that require rebuilding a slot's native `MPVLib` handle when changed.
     * Matching zaps reuse the warm handle via `loadfile <url> replace`.
     */
    internal data class MpvStructuralReuseKey(
        val vo: String,
        val hwdec: String,
        val hwdecCodecs: String,
        val ao: String,
        val audioSpdif: String,
        val audioChannels: String,
        val audioSamplerate: String,
        val audioFormat: String,
        val doviProfile7Mode: DoviProfile7Mode,
        val demuxerMaxBytes: String,
        val cacheSecs: String,
        val demuxerMaxBackBytes: String,
        val isLive: Boolean,
        val isMultiView: Boolean,
        val enableMediaSession: Boolean,
        val memoryTier: DeviceMemoryTier,
    )

    internal fun buildStructuralReuseKey(
        preInitOptions: Map<String, String>,
        doviProfile7Mode: DoviProfile7Mode,
        isLive: Boolean,
        isMultiView: Boolean,
        enableMediaSession: Boolean,
        memoryTier: DeviceMemoryTier,
    ): MpvStructuralReuseKey = MpvStructuralReuseKey(
        vo = preInitOptions["vo"].orEmpty(),
        hwdec = preInitOptions["hwdec"].orEmpty(),
        hwdecCodecs = preInitOptions["hwdec-codecs"].orEmpty(),
        ao = preInitOptions["ao"].orEmpty(),
        audioSpdif = preInitOptions["audio-spdif"].orEmpty(),
        audioChannels = preInitOptions["audio-channels"].orEmpty(),
        audioSamplerate = preInitOptions["audio-samplerate"].orEmpty(),
        audioFormat = preInitOptions["audio-format"].orEmpty(),
        doviProfile7Mode = doviProfile7Mode,
        demuxerMaxBytes = preInitOptions["demuxer-max-bytes"].orEmpty(),
        cacheSecs = preInitOptions["cache-secs"].orEmpty(),
        demuxerMaxBackBytes = preInitOptions["demuxer-max-back-bytes"].orEmpty(),
        isLive = isLive,
        isMultiView = isMultiView,
        enableMediaSession = enableMediaSession,
        memoryTier = memoryTier,
    )

    internal val RUNTIME_NETWORK_OPTION_KEYS = SharedMpvOptions.COMMON_RUNTIME_NETWORK_OPTION_KEYS
    internal val RUNTIME_NETWORK_OPTION_KEYS_SET = RUNTIME_NETWORK_OPTION_KEYS.toSet()

    private val COOKIE_NAME_RE = Regex("""^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$""")

    private val HTTP_DEMUXER_PROTOCOLS = SharedMpvStreamSecurity.HTTP_DEMUXER_PROTOCOLS

    internal fun resolveSubtitleValidationRequest(
        resolved: ResolvedPlaybackRequest,
        playbackRequestForLoad: ResolvedPlaybackRequest,
    ): ResolvedPlaybackRequest {
        val subOriginUrl = resolved.headers[PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER]
            ?.trim()
            ?.takeIf { it.isNotEmpty() && MpvStreamSecurity.isHttpOrHttpsUrl(it) }
        return if (subOriginUrl != null) {
            resolved.copy(
                url = subOriginUrl,
                headers = resolved.headers - PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER,
            )
        } else {
            playbackRequestForLoad
        }
    }

    internal fun validateExternalSubtitles(
        subtitles: List<ExternalSubtitleConfig>,
        mainRequest: ResolvedPlaybackRequest,
        mainIsVerifiedLocal: Boolean,
        isVerifiedLocalFile: (String) -> Boolean = { false },
        subtitleHttpClient: OkHttpClient = MpvStreamSecurity.defaultRedirectProbeClient,
    ): List<ExternalSubtitleConfig> {
        if (subtitles.isEmpty()) return emptyList()
        val result = ArrayList<ExternalSubtitleConfig>(subtitles.size)
        val mainOrigin = mainRequest.url.toHttpUrlOrNull()
        fun sharesOrigin(url: String): Boolean = mainOrigin != null &&
            url.toHttpUrlOrNull()?.let { MpvStreamSecurity.isSameOrigin(mainOrigin, it) } == true
        val privateHeaders = StreamUrlResolver.hasPrivateHeaders(mainRequest.headers) ||
            MpvStreamSecurity.hasSensitiveAuthHeaders(mainRequest.headers)
        val mainIsPlexDirect = mainOrigin != null && LanHostAddressPolicy.parsePlexDirectIpBytes(mainOrigin.host) != null
        val hasGlobalRequestHeaders = mainRequest.headers.any { (k, _) ->
            !k.equals("User-Agent", ignoreCase = true) &&
                !k.equals(PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true)
        }
        val requireSameOrigin = privateHeaders || hasGlobalRequestHeaders || mainIsPlexDirect
        for (sub in subtitles) {
            val sameOrigin = sharesOrigin(sub.url)
            val isVerifiedLocalSub = mainIsVerifiedLocal && isVerifiedLocalFile(sub.url)
            val validation = MpvStreamSecurity.validateExternalSubtitleUrl(
                rawUrl = sub.url,
                allowPrivateLan = mainRequest.allowPrivateLan && sameOrigin,
                isVerifiedLocalSubtitle = isVerifiedLocalSub,
                userAgent = mainRequest.userAgent,
                headers = if (sameOrigin) mainRequest.headers else emptyMap(),
                httpClient = subtitleHttpClient,
            )
            if (validation is MpvStreamSecurity.RedirectResolutionResult.Success) {
                if (!requireSameOrigin || isVerifiedLocalSub || sharesOrigin(validation.request.url)) {
                    result.add(sub.copy(url = validation.request.url))
                }
            }
        }
        return result
    }

    /**
     * FFmpeg `cookies` AVOption value (Set-Cookie lines separated by newlines) for the playlist `Cookie`
     * header(s), each scoped with `path=/; domain=<stream host>`. FFmpeg's http protocol only sends a cookie
     * whose domain matches the request host, and the hls/dash demuxers propagate `cookies` to nested opens
     * while honouring that match, so a master playlist that points at another CDN host never receives the
     * playlist session cookie (parity with Media3 `withOriginHeaders` and the Desktop origin-bound proxy).
     * Returns null when there is nothing to send or [streamUrl] is not an HTTP(S) URL.
     */
    internal fun buildScopedFfmpegCookies(cookieHeaderValues: List<String>, streamUrl: String): String? {
        val domain = ffmpegCookieDomain(streamUrl) ?: return null
        val lines = LinkedHashMap<String, String>()
        for (raw in cookieHeaderValues) {
            for (part in sanitizeMpvOptionValue(raw).split(';')) {
                val pair = part.trim()
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (!COOKIE_NAME_RE.matches(name)) continue
                lines[name] = "$name=$value; path=/; domain=$domain"
            }
        }
        return lines.values.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /**
     * The `domain=` value FFmpeg's http protocol matches a cookie against: `get_cookies()` is given the
     * request's `hoststr`, which `ff_url_join(hostname, port)` renders as the host (bracketed when it is an
     * IPv6 literal) plus `:port` whenever the URL spells out a port, and the match is a case-insensitive
     * suffix compare. So the domain must carry the same `[...]` and `:port`, taken from the raw authority
     * (OkHttp drops an explicit default port), or the cookie is never sent. Null for non-HTTP(S) URLs.
     */
    internal fun ffmpegCookieDomain(streamUrl: String): String? {
        val trimmed = streamUrl.trim()
        if (trimmed.toHttpUrlOrNull() == null) return null
        val afterScheme = trimmed.substringAfter("://", "")
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) afterScheme.length else it }
        val hostPort = afterScheme.substring(0, authorityEnd).substringAfterLast('@')
        val rawHost: String
        val portText: String?
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close <= 1) return null
            rawHost = hostPort.substring(1, close)
            val rest = hostPort.substring(close + 1)
            if (rest.isNotEmpty() && !rest.startsWith(":")) return null
            portText = if (rest.isEmpty()) null else rest.substring(1)
        } else {
            if (hostPort.count { it == ':' } > 1) return null
            rawHost = hostPort.substringBefore(':')
            portText = if (':' in hostPort) hostPort.substringAfter(':') else null
        }
        if (rawHost.isBlank()) return null
        val host = if (':' in rawHost) "[$rawHost]" else rawHost
        if (portText == null) return host
        // FFmpeg prints the parsed port with %d (so `:080` becomes `:80`); an empty port cannot connect anyway.
        val port = portText.takeIf { it.isNotEmpty() && it.length <= 5 && it.all { c -> c in '0'..'9' } }
            ?.toInt()?.takeIf { it in 0..65535 } ?: return null
        return "$host:$port"
    }

    internal fun protocolWhitelistLavfOption(protocols: List<String>): String =
        SharedMpvStreamSecurity.protocolWhitelistLavfOption(protocols)

    internal fun encodeMpvKeyValueListValue(value: String): String =
        SharedMpvOptions.encodeMpvKeyValueListValue(value)

    fun sanitizeMpvOptionValue(raw: String): String =
        SharedMpvOptions.sanitizeMpvOptionValue(raw)

    internal fun isBluetoothAudioOutputActive(context: Context): Boolean =
        DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context)

    /**
     * Pure helper for API < 29 (e.g., Fire TV Cube / Android 9 API 28 preview) HDMI bitstream
     * capability probing via Media3 [AudioCapabilities] + [AudioTrack.getMinBufferSize].
     */
    internal fun probeLegacyDirectAudioCapabilities(
        configuredEncodings: List<Int>,
        supportsEncoding: (Int) -> Boolean,
        maxChannelCount: Int,
        iec192k8chMinBufferBytes: () -> Int,
    ): DirectAudioProbeResult {
        if (configuredEncodings.isEmpty()) {
            return DirectAudioProbeResult(bluetoothAudioActive = false)
        }
        val hasIec192k8ch = supportsEncoding(AudioFormat.ENCODING_IEC61937) &&
            maxChannelCount >= 8 &&
            runCatching { iec192k8chMinBufferBytes() > 0 }.getOrDefault(false)
        val hasRawDirect = configuredEncodings.any { enc -> supportsEncoding(enc) }
        return DirectAudioProbeResult(
            bluetoothAudioActive = false,
            supportsIec192k8ch = hasIec192k8ch,
            supportsRawDirectBitstream = hasRawDirect,
        )
    }

    /**
     * Probes direct bitstream capabilities using `AudioManager.getDirectProfilesForAttributes`
     * (API 33+), `AudioTrack.isDirectPlaybackSupported` (API 29–32), or Media3
     * [AudioCapabilities.getCapabilities] (API < 29, e.g. Fire TV Cube Android 9) to pick the
     * initial `ao_audiotrack` stage without a failed-open audio stall.
     */
    internal fun requiresLocalPcmForDsp(
        loudnessMode: BroadcastLoudnessMode,
        audioGainPercent: Int,
    ): Boolean = loudnessMode != BroadcastLoudnessMode.OFF ||
        PlaybackConstants.clampAudioGainPercent(audioGainPercent) > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT

    @Suppress("DEPRECATION")
    fun probeDirectAudioCapabilities(
        context: Context,
        config: PlayerEngineConfig,
        loudnessModeOverride: BroadcastLoudnessMode? = null,
    ): DirectAudioProbeResult {
        val btActive = isBluetoothAudioOutputActive(context)
        val effectiveLoudness = loudnessModeOverride ?: config.broadcastLoudnessMode
        val forceLocalPcmForDsp = requiresLocalPcmForDsp(effectiveLoudness, config.clampedAudioGainPercent)
        if (btActive || config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM || config.stereoDownmix || forceLocalPcmForDsp) {
            return DirectAudioProbeResult(
                bluetoothAudioActive = btActive,
                supportsIec192k8ch = false,
                supportsRawDirectBitstream = false,
            )
        }
        val configuredEncodings = buildList {
            if (PlexAudioPassthroughCodec.AC3 in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_AC3)
            if (PlexAudioPassthroughCodec.EAC3 in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_E_AC3)
            if (PlexAudioPassthroughCodec.EAC3_JOC in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_E_AC3_JOC)
            if (PlexAudioPassthroughCodec.DTS in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_DTS)
            if (PlexAudioPassthroughCodec.DTS_HD in config.plexAudioPassthroughCodecs) add(AudioFormat.ENCODING_DTS_HD)
            if (PlexAudioPassthroughCodec.TRUEHD in config.plexAudioPassthroughCodecs || config.forceTrueHdPassthrough) {
                add(AudioFormat.ENCODING_DOLBY_TRUEHD)
            }
        }
        if (configuredEncodings.isEmpty()) {
            return DirectAudioProbeResult(bluetoothAudioActive = false)
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val appCtx = context.applicationContext ?: context
            val deviceCaps = runCatching {
                AudioCapabilities.getCapabilities(appCtx, Media3AudioAttributes.DEFAULT, null)
            }.getOrElse {
                AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES
            }
            return probeLegacyDirectAudioCapabilities(
                configuredEncodings = configuredEncodings,
                supportsEncoding = deviceCaps::supportsEncoding,
                maxChannelCount = deviceCaps.maxChannelCount,
                iec192k8chMinBufferBytes = {
                    AudioTrack.getMinBufferSize(
                        192_000,
                        AudioFormat.CHANNEL_OUT_7POINT1_SURROUND,
                        AudioFormat.ENCODING_IEC61937,
                    )
                },
            )
        }

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val am = runCatching { context.applicationContext.getSystemService(AudioManager::class.java) }.getOrNull()
            val profiles = runCatching { am?.getDirectProfilesForAttributes(attrs) }.getOrNull().orEmpty()
            val hasIec192k8ch = profiles.any { profile ->
                profile.format == AudioFormat.ENCODING_IEC61937 &&
                    (profile.sampleRates.isEmpty() || 192_000 in profile.sampleRates) &&
                    (profile.channelMasks.isEmpty() ||
                        AudioFormat.CHANNEL_OUT_7POINT1_SURROUND in profile.channelMasks)
            } || runCatching {
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_IEC61937)
                    .setSampleRate(192_000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
                    .build()
                AudioManager.getDirectPlaybackSupport(fmt, attrs) != AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
            }.getOrDefault(false)

            val hasRawDirect = profiles.any { it.format in configuredEncodings } ||
                configuredEncodings.any { enc ->
                    runCatching {
                        val fmt = AudioFormat.Builder()
                            .setEncoding(enc)
                            .setSampleRate(48_000)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
                            .build()
                        AudioManager.getDirectPlaybackSupport(fmt, attrs) != AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
                    }.getOrDefault(false)
                }

            return DirectAudioProbeResult(
                bluetoothAudioActive = false,
                supportsIec192k8ch = hasIec192k8ch,
                supportsRawDirectBitstream = hasRawDirect,
            )
        }

        val hasIec192k8ch = runCatching {
            val iecFmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_IEC61937)
                .setSampleRate(192_000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
                .build()
            @Suppress("DEPRECATION")
            AudioTrack.isDirectPlaybackSupported(iecFmt, attrs)
        }.getOrDefault(false)

        val hasRawDirect = configuredEncodings.any { enc ->
            runCatching {
                val fmt = AudioFormat.Builder()
                    .setEncoding(enc)
                    .setSampleRate(48_000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
                    .build()
                @Suppress("DEPRECATION")
                AudioTrack.isDirectPlaybackSupported(fmt, attrs)
            }.getOrDefault(false)
        }

        return DirectAudioProbeResult(
            bluetoothAudioActive = false,
            supportsIec192k8ch = hasIec192k8ch,
            supportsRawDirectBitstream = hasRawDirect,
        )
    }

    internal fun selectInitialAudioPassthroughStage(
        config: PlayerEngineConfig,
        bluetoothAudioActive: Boolean,
        supportsIec192k8ch: Boolean,
        supportsRawDirectBitstream: Boolean,
        loudnessMode: BroadcastLoudnessMode = config.broadcastLoudnessMode,
    ): AudioPassthroughStage = when {
        bluetoothAudioActive -> AudioPassthroughStage.LPCM_7_1_FALLBACK
        config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
            config.stereoDownmix ||
            requiresLocalPcmForDsp(loudnessMode, config.clampedAudioGainPercent) ->
            AudioPassthroughStage.LPCM_7_1_FALLBACK
        config.plexAudioPassthroughCodecs.isEmpty() && !config.forceTrueHdPassthrough ->
            AudioPassthroughStage.LPCM_7_1_FALLBACK
        supportsIec192k8ch -> AudioPassthroughStage.IEC_CARRIER_8CH_192K
        supportsRawDirectBitstream || config.forceTrueHdPassthrough ->
            AudioPassthroughStage.RAW_DIRECT_FORMAT
        else -> AudioPassthroughStage.LPCM_7_1_FALLBACK
    }

    /**
     * Builds the `audio-spdif` codec list for `ao_audiotrack`.
     *
     * CRITICAL ordering rule: NEVER include `dts` alongside or before `dts-hd`, or libmpv/FFmpeg
     * will match lossy DTS core instead of lossless DTS-HD MA. Whenever
     * [PlexAudioPassthroughCodec.DTS_HD] is enabled, `dts` is omitted so `dts-hd` handles both
     * DTS-HD MA/HRA and legacy DTS streams cleanly.
     */
    fun buildAudioSpdifString(
        codecs: Set<PlexAudioPassthroughCodec>,
        forceTrueHd: Boolean = false,
        bluetoothAudioActive: Boolean = false,
    ): String = SharedMpvOptions.buildAudioSpdifString(
        codecs = codecs,
        forceTrueHd = forceTrueHd,
        bluetoothAudioActive = bluetoothAudioActive,
    )

    /**
     * Builds the FFmpeg `lavfi` audio filter chain for broadcast loudness leveling and
     * `>100%` gain soft-limiting in libmpv.
     */
    internal fun buildMpvAudioFilterChain(
        loudnessMode: BroadcastLoudnessMode,
        audioGainPercent: Int,
    ): String {
        val clampedGain = PlaybackConstants.clampAudioGainPercent(audioGainPercent)
        val gainBoost = clampedGain > PlaybackConstants.MIN_AUDIO_GAIN_PERCENT
        if (loudnessMode == BroadcastLoudnessMode.OFF && !gainBoost) {
            return ""
        }
        val filters = ArrayList<String>(3)
        if (gainBoost) {
            val gainLinear = String.format(Locale.US, "%.4f", BroadcastLoudnessDsp.gainPercentToLinear(clampedGain))
            filters.add("volume=$gainLinear")
        }
        when (loudnessMode) {
            BroadcastLoudnessMode.OFF -> {
                filters.add("alimiter=limit=0.95")
            }
            BroadcastLoudnessMode.STANDARD -> {
                filters.add("acompressor=threshold=0.1585:ratio=2.6:attack=8:release=180:makeup=2.0")
                filters.add("alimiter=limit=0.891")
            }
            BroadcastLoudnessMode.SPEECH -> {
                filters.add("highpass=f=220")
                filters.add("acompressor=threshold=0.1259:ratio=3.0:attack=8:release=180:makeup=2.24")
                filters.add("alimiter=limit=0.891")
            }
            BroadcastLoudnessMode.NIGHT -> {
                filters.add("acompressor=threshold=0.0794:ratio=6.0:attack=8:release=180:makeup=2.82")
                filters.add("alimiter=limit=0.668")
            }
        }
        return "lavfi=[${filters.joinToString(",")}]"
    }

    internal fun buildVideoFilterString(deinterlaceActive: Boolean): String =
        SharedMpvOptions.buildVideoFilterChain(deinterlaceActive = deinterlaceActive)

    internal fun isMediaTekSoc(
        hardware: String = Build.HARDWARE.orEmpty(),
        board: String = Build.BOARD.orEmpty(),
        socManufacturer: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MANUFACTURER.orEmpty()
        } else {
            ""
        },
    ): Boolean {
        val combined = "$hardware $board $socManufacturer".lowercase(Locale.US)
        return "mt" in combined && (
            "mediatek" in combined ||
                hardware.lowercase(Locale.US).startsWith("mt") ||
                board.lowercase(Locale.US).startsWith("mt")
            ) || "mediatek" in combined
    }

    internal fun buildHwdecCodecs(
        supportsVvcHardware: Boolean = false,
        supportsVc1Hardware: Boolean = false,
        hasBrokenMediaTekVc1: Boolean = false,
        isMediaTekDevice: Boolean = false,
    ): String {
        val codecs = ArrayList<String>(7).apply {
            add("h264")
            add("hevc")
            add("vp9")
            add("av1")
            add("mpeg2video")
        }
        if (supportsVvcHardware) {
            codecs.add("vvc")
        }
        // Broken MediaTek VC-1 hardware decoders corrupt interlaced/progressive VC-1; keep on SW.
        if (supportsVc1Hardware && !hasBrokenMediaTekVc1 && !isMediaTekDevice) {
            codecs.add("vc1")
        }
        return codecs.joinToString(",")
    }

    internal fun probeDeviceHwdecCodecs(context: Context): String {
        val report = runCatching { DeviceMediaCapabilities.probeStaticCodecReport(context.applicationContext) }
            .getOrNull()
        return buildHwdecCodecs(
            supportsVvcHardware = report?.supportsVvcHardware == true,
            supportsVc1Hardware = report?.supportsVc1Hardware == true,
            hasBrokenMediaTekVc1 = report?.hasMediaTekVc1Quirk == true,
            isMediaTekDevice = isMediaTekSoc(),
        )
    }

    internal fun classifyMpvHdrInfo(
        colormatrix: String,
        primaries: String,
        gamma: String,
        videoCodec: String = "",
        videoFormat: String = "",
        dynamicHdr10Plus: String = "",
        maxCllHint: String = "",
    ): MpvHdrInfo {
        val info = SharedMpvHdrUtils.classifyHdr(
            colormatrix = colormatrix,
            primaries = primaries,
            gamma = gamma,
            videoCodec = videoCodec,
            videoFormat = videoFormat,
            dynamicHdr10Plus = dynamicHdr10Plus,
            maxCllHint = maxCllHint,
            strictTransferMode = false,
        )
        return MpvHdrInfo(
            hdrFormat = info.hdrFormat,
            dolbyVisionProfile = info.dolbyVisionProfile,
            hdr10PlusPresent = info.hdr10PlusPresent,
        )
    }

    internal fun classifyMpvAudioObjectAndImax(
        audioCodec: String,
        audioCodecDesc: String = "",
        trackTitle: String = "",
        mediaTitle: String = "",
        aspectRatio: Float = 0f,
    ): Pair<String, Boolean> = SharedMpvHdrUtils.classifyAudioObjectAndImax(
        audioCodec = audioCodec,
        audioCodecDescription = audioCodecDesc,
        audioTrackTitle = trackTitle,
        mediaTitle = mediaTitle,
        aspectRatio = aspectRatio,
        detailedAtmosLabels = false,
    )

    internal fun demuxerMaxBytesForProfile(
        profile: LiveBufferProfile,
        isLive: Boolean,
        memoryTier: DeviceMemoryTier,
    ): String = when (memoryTier) {
        DeviceMemoryTier.LOW -> when {
            !isLive -> "20MiB"
            profile == LiveBufferProfile.FAST_ZAP -> "8MiB"
            profile == LiveBufferProfile.NORMAL -> "12MiB"
            else -> "16MiB"
        }
        DeviceMemoryTier.STANDARD -> when {
            !isLive -> "40MiB"
            profile == LiveBufferProfile.FAST_ZAP -> "12MiB"
            profile == LiveBufferProfile.NORMAL -> "24MiB"
            profile == LiveBufferProfile.LARGE -> "32MiB"
            else -> "40MiB"
        }
        DeviceMemoryTier.HIGH -> when {
            !isLive -> "64MiB"
            profile == LiveBufferProfile.FAST_ZAP -> "16MiB"
            profile == LiveBufferProfile.NORMAL -> "32MiB"
            profile == LiveBufferProfile.LARGE -> "48MiB"
            else -> "64MiB"
        }
    }

    internal fun cacheSecsForProfile(
        profile: LiveBufferProfile,
        isLive: Boolean,
        memoryTier: DeviceMemoryTier,
    ): Int = when (memoryTier) {
        DeviceMemoryTier.LOW -> when {
            !isLive -> 15
            profile == LiveBufferProfile.FAST_ZAP -> 4
            profile == LiveBufferProfile.NORMAL -> 8
            else -> 12
        }
        DeviceMemoryTier.STANDARD -> when {
            !isLive -> 24
            profile == LiveBufferProfile.FAST_ZAP -> 5
            profile == LiveBufferProfile.NORMAL -> 10
            profile == LiveBufferProfile.LARGE -> 16
            else -> 20
        }
        DeviceMemoryTier.HIGH -> when {
            !isLive -> 30
            profile == LiveBufferProfile.FAST_ZAP -> 6
            profile == LiveBufferProfile.NORMAL -> 12
            profile == LiveBufferProfile.LARGE -> 20
            else -> 30
        }
    }

    internal fun parseHttpStatusFromMpvLog(text: String): Int? =
        SharedMpvStreamSecurity.parseHttpStatusFromMpvLog(text)

    internal fun isAudioOutputInitFailure(prefix: String, level: Int, text: String): Boolean {
        val lowerPrefix = prefix.lowercase(Locale.US)
        val lowerText = text.lowercase(Locale.US)
        val isAoPrefix = lowerPrefix == "ao" || lowerPrefix.startsWith("ao/")
        if (isAoPrefix && level <= MPVLib.MpvLogLevel.MPV_LOG_LEVEL_ERROR) {
            return true
        }
        return "could not open/initialize audio device" in lowerText ||
            ("audiotrack" in lowerText && ("failed" in lowerText || "error" in lowerText || "init" in lowerText))
    }

    fun buildRuntimeMpvOptions(
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
        audioAttemptStage: AudioPassthroughStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
        caBundlePath: String? = null,
        bluetoothAudioActive: Boolean = false,
        memoryTier: DeviceMemoryTier = DeviceMemoryTier.STANDARD,
        useGpuNext: Boolean = false,
        hwdecCodecs: String = buildHwdecCodecs(isMediaTekDevice = isMediaTekSoc()),
        deinterlaceActive: Boolean = false,
        pictureControls: PictureAdjustments = PictureAdjustments.DEFAULT,
        loudnessMode: BroadcastLoudnessMode = config.loudnessMode,
        enableOpenSlesFallback: Boolean = true,
    ): LinkedHashMap<String, String> = buildMpvOptionsInternal(
        request = request,
        config = config,
        audioAttemptStage = audioAttemptStage,
        caBundlePath = caBundlePath,
        enableOpenSlesFallback = enableOpenSlesFallback,
        bluetoothAudioActive = bluetoothAudioActive,
        memoryTier = memoryTier,
        useGpuNext = useGpuNext,
        hwdecCodecs = hwdecCodecs,
        deinterlaceActive = deinterlaceActive,
        pictureControls = pictureControls,
        loudnessMode = loudnessMode,
    )

    private fun buildMpvOptionsInternal(
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
        audioAttemptStage: AudioPassthroughStage,
        caBundlePath: String?,
        enableOpenSlesFallback: Boolean,
        bluetoothAudioActive: Boolean,
        memoryTier: DeviceMemoryTier,
        useGpuNext: Boolean,
        hwdecCodecs: String,
        deinterlaceActive: Boolean,
        pictureControls: PictureAdjustments,
        loudnessMode: BroadcastLoudnessMode,
    ): LinkedHashMap<String, String> {
        val opts = LinkedHashMap<String, String>(40)
        val engineCfg = config.engineConfig.normalized()
        val requestedDecoder = config.videoDecoderOverride ?: engineCfg.videoDecoderMode
        val softwareOnly = requestedDecoder == VideoDecoderMode.SOFTWARE

        // Video output & Android MediaCodec hardware acceleration
        opts["vo"] = if (useGpuNext && engineCfg.doviProfile7Mode != DoviProfile7Mode.FORCE_HDR10) {
            "gpu-next"
        } else {
            "gpu"
        }
        opts["gpu-context"] = "android"
        opts["opengl-es"] = "yes"
        opts["hwdec"] = if (softwareOnly) "no" else "mediacodec-copy"
        opts["hwdec-codecs"] = hwdecCodecs

        // Dolby Vision & HDR (libplacebo / FFmpeg) + optional BWDIF deinterlacing
        val vfChain = buildVideoFilterString(deinterlaceActive)
        opts.putAll(
            SharedMpvHdrUtils.buildHdrToneMappingOptions(
                doviProfile7Mode = engineCfg.doviProfile7Mode,
                includeAutoToneMapping = false,
                includeEmptyVfForForceHdr10 = false,
            ),
        )
        when (engineCfg.doviProfile7Mode) {
            DoviProfile7Mode.FORCE_HDR10 -> opts["vf"] = vfChain
            DoviProfile7Mode.CONVERT_TO_8_1,
            DoviProfile7Mode.PASS_RAW,
            -> if (vfChain.isNotEmpty()) opts["vf"] = vfChain
        }

        // Live video picture controls when non-default
        opts.putAll(SharedMpvHdrUtils.buildPictureAdjustmentOptions(pictureControls, onlyNonDefault = true))

        // Native libass / PGS subtitle rendering (zero Android 14 SELinux Fontconfig stall)
        opts["sub-ass"] = "yes"
        opts["sub-ass-override"] = "no"
        // Safe fallback when the private Fontconfig directory cannot be prepared.
        // The native executor installs per-instance glyph fallback before init.
        opts["sub-font-provider"] = "none"
        opts["sub-fonts-dir"] = "/system/fonts"
        opts["sub-font"] = "Roboto"
        opts["sub-visibility"] = "yes"
        opts["sub-margin-y"] = DEFAULT_SUB_MARGIN_Y.toString()
        opts["osd-level"] = "0"

        // Stability & fast-zap probe guards (match Desktop/Apple; avoid FFmpeg 5 MB / 5.0 s defaults)
        opts.putAll(SharedMpvOptions.PLEX_STABILITY_OPTIONS)
        opts["demuxer-lavf-probesize"] = DEFAULT_DEMUXER_PROBESIZE
        opts["demuxer-lavf-analyzeduration"] = DEFAULT_DEMUXER_ANALYZE_DURATION

        // Carrier-then-raw ao_audiotrack passthrough + Bluetooth guard + LPCM fallback
        opts["ao"] = if (enableOpenSlesFallback) "audiotrack,opensles" else "audiotrack"
        val forceLocalPcmForDsp = requiresLocalPcmForDsp(loudnessMode, engineCfg.clampedAudioGainPercent)
        val effectiveStage = if (bluetoothAudioActive ||
            engineCfg.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
            engineCfg.stereoDownmix ||
            forceLocalPcmForDsp
        ) {
            AudioPassthroughStage.LPCM_7_1_FALLBACK
        } else {
            audioAttemptStage
        }
        val spdif = buildAudioSpdifString(
            codecs = engineCfg.plexAudioPassthroughCodecs,
            forceTrueHd = engineCfg.forceTrueHdPassthrough,
            bluetoothAudioActive = bluetoothAudioActive,
        )
        if (effectiveStage != AudioPassthroughStage.LPCM_7_1_FALLBACK && spdif.isNotEmpty()) {
            opts["audio-spdif"] = spdif
            opts["audio-channels"] = "7.1,5.1,stereo"
            opts["audio-samplerate"] = when (effectiveStage) {
                AudioPassthroughStage.IEC_CARRIER_8CH_192K -> "192000"
                AudioPassthroughStage.RAW_DIRECT_FORMAT -> "0"
                AudioPassthroughStage.LPCM_7_1_FALLBACK -> "0"
            }
        } else {
            opts["audio-spdif"] = ""
            opts["audio-channels"] = if (engineCfg.stereoDownmix || bluetoothAudioActive) {
                "stereo"
            } else {
                "7.1,5.1,stereo"
            }
            opts["audio-format"] = "s24"
            val afChain = buildMpvAudioFilterChain(loudnessMode, engineCfg.clampedAudioGainPercent)
            if (afChain.isNotEmpty()) {
                opts["af"] = afChain
            }
        }

        // Volume gain ceiling, lifecycle, buffering, security hardening, and TLS
        opts["volume-max"] = PlaybackConstants.MAX_AUDIO_GAIN_PERCENT.toString()
        opts["keep-open"] = "no"
        opts["idle"] = "yes"
        opts["terminal"] = "no"
        opts["msg-level"] = "all=warn"
        opts.putAll(
            SharedMpvStreamSecurity.buildBaseMpvSecurityOptions(
                caBundlePath = caBundlePath,
                includeDefaultLavfWhitelists = false,
                includeOrderedChapters = true,
            ),
        )
        opts["network-timeout"] = "15"
        opts["cache"] = "yes"
        val baseCacheSecs = cacheSecsForProfile(engineCfg.liveBufferProfile, config.isLive, memoryTier)
        val maxBytes = demuxerMaxBytesForProfile(engineCfg.liveBufferProfile, config.isLive, memoryTier)
        if (config.isLive && engineCfg.liveTimeshiftSec > 0 && !config.isMultiView) {
            // mpv lends unused forward space to rewind. Sizing the rewind share as forward space keeps the
            // live connection reading after a rewind, when the kept data is ahead of the playback position.
            val rewindMiB = when (memoryTier) {
                DeviceMemoryTier.LOW -> 16
                DeviceMemoryTier.STANDARD -> 32
                DeviceMemoryTier.HIGH -> 64
            }
            opts["demuxer-max-bytes"] = "${maxBytes.removeSuffix("MiB").toInt() + rewindMiB}MiB"
            opts["demuxer-max-back-bytes"] = "1MiB"
            opts["cache-secs"] = maxOf(baseCacheSecs, engineCfg.liveTimeshiftSec).toString()
        } else {
            opts["demuxer-max-bytes"] = maxBytes
            opts["cache-secs"] = baseCacheSecs.toString()
            opts["demuxer-max-back-bytes"] = when (memoryTier) {
                DeviceMemoryTier.LOW -> "4MiB"
                DeviceMemoryTier.STANDARD -> "8MiB"
                DeviceMemoryTier.HIGH -> "16MiB"
            }
        }

        if (engineCfg.audioSyncOffsetMs != 0) {
            val clampedMs = engineCfg.audioSyncOffsetMs.coerceIn(-1000, 1000)
            opts["audio-delay"] = String.format(Locale.US, "%.3f", clampedMs / 1000.0)
        }

        val (mpvUrl, verifyHost) = LanHostAddressPolicy.rewritePlexDirectForMpv(request.url)
        // Playlist session cookies never go into `http-header-fields`: FFmpeg's HLS/DASH demuxers copy that
        // option into every nested open (variant playlists, segments, EXT-X-KEY) whatever its host. The
        // domain-matched `cookies` AVOption keeps them on the stream host instead (see buildScopedFfmpegCookies).
        val scopedCookiesOption = buildScopedFfmpegCookies(
            cookieHeaderValues = request.headers.entries
                .filter { it.key.equals("Cookie", ignoreCase = true) }
                .map { it.value },
            streamUrl = mpvUrl,
        )?.let { "cookies=${encodeMpvKeyValueListValue(it)}" }

        // Restrict FFmpeg demuxer sub-requests on HTTP(S) and native schemes (`rtsp`/`rtsps`/`rtmp`/`rtmps`/`srt`/`udp`/`rtp`)
        // so a remote manifest or redirect can never invoke file://, smb://, or ftp:// protocols.
        val requestScheme = SharedMpvStreamSecurity.extractScheme(request.url)
        if (MpvStreamSecurity.isHttpOrHttpsUrl(request.url)) {
            opts["demuxer-lavf-o"] = listOfNotNull(
                protocolWhitelistLavfOption(HTTP_DEMUXER_PROTOCOLS),
                scopedCookiesOption,
            ).joinToString(",")
        } else if (requestScheme in SharedMpvStreamSecurity.NATIVE_NETWORK_SCHEMES) {
            opts["demuxer-lavf-o"] = SharedMpvStreamSecurity.buildRuntimeDemuxerLavfOptions(
                effectiveLoadUrl = request.url,
                isVerifiedLocalFile = false,
                includeDisableDrefs = true,
            )
            opts["stream-lavf-o"] = SharedMpvStreamSecurity.buildRuntimeStreamLavfOptions(
                effectiveLoadUrl = request.url,
                isVerifiedLocalFile = false,
            )
        }

        // DNS-rebinding-safe *.plex.direct TLS hostname verification (+ the scoped cookies for the
        // non-demuxer stream open of progressive/TS URLs).
        val streamLavfOptions = listOfNotNull(
            opts["stream-lavf-o"]?.takeIf { it.isNotBlank() },
            verifyHost?.takeIf { it.isNotBlank() }?.let { "verifyhost=${sanitizeMpvOptionValue(it)}" },
            scopedCookiesOption?.takeIf { MpvStreamSecurity.isHttpOrHttpsUrl(request.url) },
        )
        if (streamLavfOptions.isNotEmpty()) {
            opts["stream-lavf-o"] = streamLavfOptions.joinToString(",")
        }

        // Sanitized HTTP User-Agent, Referer, and custom header fields
        val resolvedUa = sanitizeMpvOptionValue(
            request.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                ?: request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT },
        )
        if (resolvedUa.isNotEmpty()) {
            opts["user-agent"] = resolvedUa
        }
        val referer = request.headers.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) || it.key.equals("Referrer", ignoreCase = true) }
            ?.value
            ?.let(::sanitizeMpvOptionValue)
            .orEmpty()
        if (referer.isNotEmpty()) {
            opts["referrer"] = referer
        }
        val isHttpManifest = run {
            val lowerPath = request.url.trim().substringBefore('?').substringBefore('#').lowercase(Locale.US)
            (lowerPath.startsWith("http://") || lowerPath.startsWith("https://")) &&
                (lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".mpd"))
        }
        val extraHeaderPairs = request.headers.entries
            .filterNot {
                val low = it.key.trim().lowercase(Locale.US)
                it.key.equals("User-Agent", ignoreCase = true) ||
                    it.key.equals("Referer", ignoreCase = true) ||
                    it.key.equals("Referrer", ignoreCase = true) ||
                    it.key.equals("Cookie", ignoreCase = true) ||
                    it.key.equals(PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) ||
                    // M04: Never place non-allowlisted credential headers into global http-header-fields for HLS/DASH manifests.
                    (isHttpManifest && low !in com.dialbird.app.data.ingest.IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS && low != "origin")
            }
            .mapNotNull { (rawKey, rawValue) ->
                val k = sanitizeMpvOptionValue(rawKey)
                val v = sanitizeMpvOptionValue(rawValue)
                if (k.isEmpty() || v.isEmpty()) null else (k to v)
            }
        val formattedHeaders = StreamUrlResolver.formatMpvHttpHeaderFields(extraHeaderPairs)
        if (formattedHeaders.isNotEmpty()) {
            opts["http-header-fields"] = formattedHeaders
        }

        return opts
    }
}
