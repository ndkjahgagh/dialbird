package com.dialbird.app.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.player.AndroidMpvPlaybackEngine.AudioPassthroughStage
import com.dialbird.app.player.AndroidMpvPlaybackEngine.DirectAudioProbeResult
import com.dialbird.app.player.AndroidMpvPlaybackEngine.MpvHdrInfo
import com.dialbird.app.player.AndroidMpvPlaybackEngine.PictureControls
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

    internal const val DEFAULT_SUB_MARGIN_Y = 58
    internal const val DEFAULT_HWDEC_CODECS = "h264,hevc,vp9,av1,mpeg2video"
    // Match Desktop (LibMpvPlaybackEngine) & Apple (AppleMpvOptionBuilder) to avoid FFmpeg's 5 MB / 5.0 s defaults.
    internal const val DEFAULT_DEMUXER_PROBESIZE = "1048576"
    internal const val DEFAULT_DEMUXER_ANALYZE_DURATION = "1.2"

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
        val cacheOnDisk: Boolean,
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
        cacheOnDisk = preInitOptions["cache-on-disk"] == "yes",
        demuxerMaxBytes = preInitOptions["demuxer-max-bytes"].orEmpty(),
        cacheSecs = preInitOptions["cache-secs"].orEmpty(),
        demuxerMaxBackBytes = preInitOptions["demuxer-max-back-bytes"].orEmpty(),
        isLive = isLive,
        isMultiView = isMultiView,
        enableMediaSession = enableMediaSession,
        memoryTier = memoryTier,
    )

    internal val RUNTIME_NETWORK_OPTION_KEYS = listOf(
        "user-agent",
        "referrer",
        "http-header-fields",
        "stream-lavf-o",
        "demuxer-lavf-o",
        "tls-verify",
        "tls-ca-file",
    )
    internal val RUNTIME_NETWORK_OPTION_KEYS_SET = RUNTIME_NETWORK_OPTION_KEYS.toSet()

    private val MPV_HTTP_STATUS_PATTERNS = listOf(
        Regex("""\bHTTP\s+error\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
        Regex("""\bServer\s+returned\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
        Regex("""\bHTTP/\d(?:\.\d)?\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
        Regex("""\bhttp[_ ]?(?:status|code)\s*[:= ]\s*(\d{3})\b""", RegexOption.IGNORE_CASE),
    )

    private val DV_PROFILE_REGEX = Regex(
        """(?:dv(?:he|h1|av|a1)|dav1)\.(\d{2})|\bp(?:rofile)?[\s._-]*(\d{1,2})(?:\.\d+)?\b""",
        RegexOption.IGNORE_CASE,
    )

    private val COOKIE_NAME_RE = Regex("""^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$""")

    /**
     * FFmpeg protocols an HTTP(S) stream's demuxer may open: HLS/DASH playlists and segments over
     * `http`/`https` (+`tls`/`tcp`), AES-128 HLS (`crypto`) and inline `data:` URIs, never `file`/`smb`/`ftp`.
     * Same set as the Desktop engine's direct HTTPS whitelist.
     */
    private val HTTP_DEMUXER_PROTOCOLS = listOf("http", "https", "tls", "tcp", "crypto", "data")

    internal fun resolveSubtitleValidationRequest(
        resolved: ResolvedPlaybackRequest,
        playbackRequestForLoad: ResolvedPlaybackRequest,
    ): ResolvedPlaybackRequest {
        val subOriginUrl = resolved.headers[IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER]
            ?.trim()
            ?.takeIf { it.isNotEmpty() && MpvStreamSecurity.isHttpOrHttpsUrl(it) }
        return if (subOriginUrl != null) {
            resolved.copy(url = subOriginUrl, headers = emptyMap())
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
        val mainVerifyHost = rewritePlexDirectForMpv(mainRequest.url).second
        val hasGlobalRequestHeaders = mainRequest.headers.any { (k, _) ->
            !k.equals("User-Agent", ignoreCase = true) &&
                !k.equals(IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true)
        }
        val requireSameOrigin = privateHeaders || hasGlobalRequestHeaders || !mainVerifyHost.isNullOrBlank()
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

    /**
     * `protocol_whitelist=[a,b]`: mpv key/value lists split on `,`, so a value containing commas must be
     * `[...]`-quoted (as on Desktop) or mpv either rejects the whole option or splits it into junk keys.
     */
    internal fun protocolWhitelistLavfOption(protocols: List<String>): String =
        "protocol_whitelist=[${protocols.joinToString(",")}]"

    /** Length-prefixed (`%n%value`) mpv key/value-list value, safe for any `,`, `=`, `;` or newline inside. */
    internal fun encodeMpvKeyValueListValue(value: String): String =
        "%${value.encodeToByteArray().size}%$value"

    /** Strips CR/LF/NUL from libmpv option values to prevent header or option injection. */
    fun sanitizeMpvOptionValue(raw: String): String =
        raw.replace("\r", "")
            .replace("\n", "")
            .replace("\u0000", "")
            .trim()

    internal fun isBluetoothOutputDeviceType(type: Int): Boolean =
        DialbirdAudioCapabilities.isBluetoothAudioDeviceType(type)

    internal fun isBluetoothAudioOutputActive(context: Context): Boolean =
        DialbirdAudioCapabilities.isBluetoothAudioOutputActive(context)

    /**
     * Probes direct bitstream capabilities using `AudioManager.getDirectProfilesForAttributes`
     * (API 33+) or `AudioTrack.isDirectPlaybackSupported` (API 29–32) to pick the initial
     * `ao_audiotrack` stage without a failed-open audio stall.
     */
    fun probeDirectAudioCapabilities(
        context: Context,
        config: PlayerEngineConfig,
    ): DirectAudioProbeResult {
        val btActive = isBluetoothAudioOutputActive(context)
        if (Build.VERSION.SDK_INT < 29 || btActive || config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM || config.stereoDownmix) {
            return DirectAudioProbeResult(
                bluetoothAudioActive = btActive,
                supportsIec192k8ch = false,
                supportsRawDirectBitstream = false,
            )
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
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
    ): AudioPassthroughStage = when {
        bluetoothAudioActive -> AudioPassthroughStage.LPCM_7_1_FALLBACK
        config.audioOutputMode == AudioOutputMode.SOFTWARE_PCM || config.stereoDownmix ->
            AudioPassthroughStage.LPCM_7_1_FALLBACK
        config.plexAudioPassthroughCodecs.isEmpty() && !config.forceTrueHdPassthrough ->
            AudioPassthroughStage.LPCM_7_1_FALLBACK
        supportsIec192k8ch -> AudioPassthroughStage.IEC_CARRIER_8CH_192K
        supportsRawDirectBitstream || config.forceTrueHdPassthrough ->
            AudioPassthroughStage.RAW_DIRECT_FORMAT
        else -> AudioPassthroughStage.LPCM_7_1_FALLBACK
    }

    /**
     * Avoids reporting `IEC61937` in stats HUD when the active audio stream (e.g., AAC/Opus/PCM)
     * is decoded locally as LPCM rather than passed through via `audio-spdif`.
     */
    internal fun resolveEffectiveStatsAudioStage(
        configuredStage: AudioPassthroughStage,
        audioCodec: String,
        audioCodecFull: String,
        passthroughCodecs: Set<PlexAudioPassthroughCodec>,
        forceTrueHd: Boolean,
        bluetoothAudioActive: Boolean,
    ): AudioPassthroughStage {
        if (bluetoothAudioActive || configuredStage == AudioPassthroughStage.LPCM_7_1_FALLBACK) {
            return AudioPassthroughStage.LPCM_7_1_FALLBACK
        }
        val fullLower = audioCodecFull.lowercase(Locale.US)
        if ("spdif" in fullLower) {
            return configuredStage
        }
        val codecLower = audioCodec.trim().lowercase(Locale.US)
        if (codecLower.isEmpty() && fullLower.isEmpty()) {
            return configuredStage
        }
        val eligible = when {
            codecLower == "ac3" -> PlexAudioPassthroughCodec.AC3 in passthroughCodecs
            codecLower == "eac3" -> PlexAudioPassthroughCodec.EAC3 in passthroughCodecs ||
                PlexAudioPassthroughCodec.EAC3_JOC in passthroughCodecs
            codecLower == "dts" || codecLower == "dca" || codecLower == "dts-hd" ->
                PlexAudioPassthroughCodec.DTS in passthroughCodecs ||
                    PlexAudioPassthroughCodec.DTS_HD in passthroughCodecs
            codecLower == "truehd" || codecLower == "mlp" ->
                PlexAudioPassthroughCodec.TRUEHD in passthroughCodecs || forceTrueHd
            else -> false
        }
        return if (eligible) configuredStage else AudioPassthroughStage.LPCM_7_1_FALLBACK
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
    ): String {
        if (bluetoothAudioActive) return ""
        val ordered = ArrayList<String>(4)
        if (PlexAudioPassthroughCodec.AC3 in codecs) {
            ordered.add("ac3")
        }
        if (PlexAudioPassthroughCodec.EAC3 in codecs || PlexAudioPassthroughCodec.EAC3_JOC in codecs) {
            ordered.add("eac3")
        }
        if (PlexAudioPassthroughCodec.DTS_HD in codecs) {
            ordered.add("dts-hd")
        } else if (PlexAudioPassthroughCodec.DTS in codecs) {
            ordered.add("dts")
        }
        if (PlexAudioPassthroughCodec.TRUEHD in codecs || forceTrueHd) {
            ordered.add("truehd")
        }
        return ordered.joinToString(",")
    }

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
            val gainLinear = String.format(Locale.US, "%.2f", clampedGain / 100.0)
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
        if (deinterlaceActive) "bwdif=mode=send_field" else ""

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

    internal fun hasBrokenMediaTekVc1Decoder(decoderNames: Iterable<String>): Boolean =
        decoderNames.any { raw ->
            val n = raw.lowercase(Locale.US)
            ("mtk" in n || "mediatek" in n) && ("vc1" in n || "wvc1" in n)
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

    internal fun parseDolbyVisionProfile(vararg hints: String): Int {
        for (raw in hints) {
            if (raw.isBlank()) continue
            val match = DV_PROFILE_REGEX.find(raw)
            val token = match?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
            val parsed = token?.toIntOrNull()
            if (parsed != null && parsed in 1..20) {
                return parsed
            }
            val lower = raw.lowercase(Locale.US)
            if ("dolby" in lower || "dovi" in lower) {
                if ("av1" in lower || "dav1" in lower) return 10
            }
        }
        return 0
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
        val cm = colormatrix.lowercase(Locale.US)
        val pr = primaries.lowercase(Locale.US)
        val gm = gamma.lowercase(Locale.US)
        val vc = videoCodec.lowercase(Locale.US)
        val vf = videoFormat.lowercase(Locale.US)
        val dyn = "$dynamicHdr10Plus $maxCllHint".lowercase(Locale.US)

        val isDv = "dolbyvision" in cm ||
            "dovi" in cm ||
            "dvhe" in vc ||
            "dvh1" in vc ||
            "dvav" in vc ||
            "dva1" in vc ||
            "dav1" in vc ||
            "dolby" in vc ||
            "dovi" in vf
        if (isDv) {
            val profile = parseDolbyVisionProfile(vc, vf, cm)
            return MpvHdrInfo(
                hdrFormat = "Dolby Vision",
                dolbyVisionProfile = profile,
                hdr10PlusPresent = false,
            )
        }

        val isHdr10Plus = "hdr10+" in dyn ||
            "hdr10plus" in dyn ||
            "2094" in dyn ||
            "yes" in dynamicHdr10Plus.lowercase(Locale.US) ||
            "true" in dynamicHdr10Plus.lowercase(Locale.US) ||
            "hdr10+" in vc ||
            "hdr10plus" in vc
        if (isHdr10Plus) {
            return MpvHdrInfo(
                hdrFormat = "HDR10+",
                dolbyVisionProfile = 0,
                hdr10PlusPresent = true,
            )
        }

        return when {
            "pq" in gm || "st2084" in gm -> MpvHdrInfo("HDR10", 0, false)
            "hlg" in gm -> MpvHdrInfo("HLG", 0, false)
            "bt.2020" in pr -> MpvHdrInfo("HDR", 0, false)
            else -> MpvHdrInfo("SDR", 0, false)
        }
    }

    internal fun classifyMpvAudioObjectAndImax(
        audioCodec: String,
        audioCodecDesc: String = "",
        trackTitle: String = "",
        mediaTitle: String = "",
        aspectRatio: Float = 0f,
    ): Pair<String, Boolean> {
        val combined = "$audioCodec $audioCodecDesc $trackTitle".lowercase(Locale.US)
        val objectFormat = when {
            "atmos" in combined || "joc" in combined || "ec+3" in combined -> "Dolby Atmos"
            "dtsx-p2" in combined || "dtsx_p2" in combined || "dts-uhd" in combined ||
                ("dts" in combined && "p2" in combined) -> "DTS:X P2"
            "dtsx" in combined || "dts-x" in combined || "dts:x" in combined -> "DTS:X"
            "iamf" in combined || "eclipsa" in combined -> "Eclipsa Audio (IAMF)"
            else -> ""
        }
        val imax = PremiumFormatFormatter.detectImaxEnhanced(
            audioCodec = audioCodec,
            audioObjectFormat = objectFormat,
            title = mediaTitle,
            editionTitle = trackTitle,
            aspectRatio = aspectRatio,
        )
        return objectFormat to imax
    }

    /**
     * DNS-rebinding-safe `*.plex.direct` URL rewriter for libmpv/FFmpeg.
     */
    fun rewritePlexDirectForMpv(url: String): Pair<String, String?> {
        val trimmed = url.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return url to null
        val scheme = trimmed.substring(0, schemeSep)
        if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
            return url to null
        }
        val afterScheme = trimmed.substring(schemeSep + 3)
        val pathIdx = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (pathIdx >= 0) afterScheme.substring(0, pathIdx) else afterScheme
        val tail = if (pathIdx >= 0) afterScheme.substring(pathIdx) else ""
        if (authority.isEmpty() || '@' in authority) return url to null

        val host: String
        val portSuffix: String
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 1) return url to null
            host = authority.substring(1, close)
            portSuffix = authority.substring(close + 1)
        } else {
            val colon = authority.lastIndexOf(':')
            if (colon > 0 && authority.indexOf(':') == colon) {
                host = authority.substring(0, colon)
                portSuffix = authority.substring(colon)
            } else {
                host = authority
                portSuffix = ""
            }
        }

        val ipBytes = LanHostAddressPolicy.parsePlexDirectIpBytes(host) ?: return url to null
        val ipLiteral = formatIpBytesLiteral(ipBytes) ?: return url to null
        val rewritten = "$scheme://$ipLiteral$portSuffix$tail"
        val verifyHost = if (scheme.equals("https", ignoreCase = true)) host else null
        return rewritten to verifyHost
    }

    private fun formatIpBytesLiteral(bytes: ByteArray): String? = when (bytes.size) {
        4 -> "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
        16 -> {
            val groups = (0 until 16 step 2).joinToString(":") { idx ->
                val v = ((bytes[idx].toInt() and 0xFF) shl 8) or (bytes[idx + 1].toInt() and 0xFF)
                v.toString(16)
            }
            "[$groups]"
        }
        else -> null
    }

    internal fun demuxerMaxBytesForProfile(profile: LiveBufferProfile, isLive: Boolean): String =
        demuxerMaxBytesForProfile(profile, isLive, DeviceMemoryTier.HIGH)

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

    internal fun cacheSecsForProfile(profile: LiveBufferProfile, isLive: Boolean): Int =
        cacheSecsForProfile(profile, isLive, DeviceMemoryTier.HIGH)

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

    internal fun parseHttpStatusFromMpvLog(text: String): Int? {
        for (pattern in MPV_HTTP_STATUS_PATTERNS) {
            val code = pattern.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (code != null && code in 400..599) return code
        }
        return null
    }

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
        pictureControls: PictureControls = PictureControls(),
        loudnessMode: BroadcastLoudnessMode = config.loudnessMode,
        timeshiftCacheDir: String? = null,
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
        timeshiftCacheDir = timeshiftCacheDir,
    )

    fun buildMpvOptions(
        request: ResolvedPlaybackRequest,
        config: SlotPlaybackConfig,
        audioAttemptStage: AudioPassthroughStage = AudioPassthroughStage.IEC_CARRIER_8CH_192K,
        caBundlePath: String? = null,
    ): LinkedHashMap<String, String> = buildMpvOptionsInternal(
        request = request,
        config = config,
        audioAttemptStage = audioAttemptStage,
        caBundlePath = caBundlePath,
        enableOpenSlesFallback = false,
        bluetoothAudioActive = false,
        memoryTier = DeviceMemoryTier.HIGH,
        useGpuNext = false,
        hwdecCodecs = DEFAULT_HWDEC_CODECS,
        deinterlaceActive = false,
        pictureControls = PictureControls(),
        loudnessMode = config.loudnessMode,
        timeshiftCacheDir = null,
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
        pictureControls: PictureControls,
        loudnessMode: BroadcastLoudnessMode,
        timeshiftCacheDir: String?,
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
        when (engineCfg.doviProfile7Mode) {
            DoviProfile7Mode.FORCE_HDR10 -> {
                opts["vf"] = vfChain
                opts["target-colorspace-hint"] = "no"
                opts["tone-mapping"] = "bt.2446a"
                opts["hdr-compute-peak"] = "no"
            }
            DoviProfile7Mode.CONVERT_TO_8_1,
            DoviProfile7Mode.PASS_RAW,
            -> {
                opts["target-colorspace-hint"] = "yes"
                opts["hdr-compute-peak"] = "no"
                if (vfChain.isNotEmpty()) {
                    opts["vf"] = vfChain
                }
            }
        }

        // Live video picture controls when non-default
        val pic = pictureControls.clamped()
        if (pic.contrast != 0) opts["contrast"] = pic.contrast.toString()
        if (pic.brightness != 0) opts["brightness"] = pic.brightness.toString()
        if (pic.saturation != 0) opts["saturation"] = pic.saturation.toString()
        if (pic.gamma != 0) opts["gamma"] = pic.gamma.toString()
        if (pic.hue != 0) opts["hue"] = pic.hue.toString()
        if (pic.sharpen > 0f) opts["sharpen"] = String.format(Locale.US, "%.2f", pic.sharpen)

        // Native libass / PGS subtitle rendering (zero Android 14 SELinux Fontconfig stall)
        opts["sub-ass"] = "yes"
        opts["sub-ass-override"] = "no"
        opts["sub-font-provider"] = "none"
        opts["sub-visibility"] = "yes"
        opts["sub-margin-y"] = DEFAULT_SUB_MARGIN_Y.toString()
        opts["osd-level"] = "0"

        // Stability & fast-zap probe guards (match Desktop/Apple; avoid FFmpeg 5 MB / 5.0 s defaults)
        opts["audio-fallback-to-null"] = "yes"
        opts["ad-lavc-downmix"] = "no"
        opts["demuxer-mkv-probe-start-time"] = "no"
        opts["demuxer-lavf-probesize"] = DEFAULT_DEMUXER_PROBESIZE
        opts["demuxer-lavf-analyzeduration"] = DEFAULT_DEMUXER_ANALYZE_DURATION
        opts["af-defaults"] = "lavrresample:o=[surround_mix_level=1]"
        opts["audio-swresample-o"] = "surround_mix_level=1"

        // Carrier-then-raw ao_audiotrack passthrough + Bluetooth guard + LPCM fallback
        opts["ao"] = if (enableOpenSlesFallback) "audiotrack,opensles" else "audiotrack"
        val effectiveStage = if (bluetoothAudioActive ||
            engineCfg.audioOutputMode == AudioOutputMode.SOFTWARE_PCM ||
            engineCfg.stereoDownmix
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
        opts["ytdl"] = "no"
        opts["load-unsafe-playlists"] = "no"
        opts["input-default-bindings"] = "no"
        opts["tls-verify"] = "yes"
        if (!caBundlePath.isNullOrBlank()) {
            opts["tls-ca-file"] = sanitizeMpvOptionValue(caBundlePath)
        }
        opts["network-timeout"] = "15"
        opts["cache"] = "yes"
        val baseCacheSecs = cacheSecsForProfile(engineCfg.liveBufferProfile, config.isLive, memoryTier)
        opts["demuxer-max-bytes"] = demuxerMaxBytesForProfile(engineCfg.liveBufferProfile, config.isLive, memoryTier)
        if (config.isLive && engineCfg.liveTimeshiftSec > 0 && !timeshiftCacheDir.isNullOrBlank()) {
            opts["cache-on-disk"] = "yes"
            opts["demuxer-cache-dir"] = sanitizeMpvOptionValue(timeshiftCacheDir)
            opts["cache-secs"] = maxOf(baseCacheSecs, engineCfg.liveTimeshiftSec).toString()
            opts["demuxer-max-back-bytes"] = when (memoryTier) {
                DeviceMemoryTier.LOW -> "16MiB"
                DeviceMemoryTier.STANDARD -> "32MiB"
                DeviceMemoryTier.HIGH -> "64MiB"
            }
        } else {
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

        val (mpvUrl, verifyHost) = rewritePlexDirectForMpv(request.url)
        // Playlist session cookies never go into `http-header-fields`: FFmpeg's HLS/DASH demuxers copy that
        // option into every nested open (variant playlists, segments, EXT-X-KEY) whatever its host. The
        // domain-matched `cookies` AVOption keeps them on the stream host instead (see buildScopedFfmpegCookies).
        val scopedCookiesOption = buildScopedFfmpegCookies(
            cookieHeaderValues = request.headers.entries
                .filter { it.key.equals("Cookie", ignoreCase = true) }
                .map { it.value },
            streamUrl = mpvUrl,
        )?.let { "cookies=${encodeMpvKeyValueListValue(it)}" }

        // Restrict FFmpeg demuxer sub-requests on HTTP(S) streams (e.g. nested HLS playlists)
        // so a remote manifest can never invoke file://, smb://, or ftp:// protocols.
        if (MpvStreamSecurity.isHttpOrHttpsUrl(request.url)) {
            opts["demuxer-lavf-o"] = listOfNotNull(
                protocolWhitelistLavfOption(HTTP_DEMUXER_PROTOCOLS),
                scopedCookiesOption,
            ).joinToString(",")
        }

        // DNS-rebinding-safe *.plex.direct TLS hostname verification (+ the scoped cookies for the
        // non-demuxer stream open of progressive/TS URLs).
        val streamLavfOptions = listOfNotNull(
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
                    it.key.equals(IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) ||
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
