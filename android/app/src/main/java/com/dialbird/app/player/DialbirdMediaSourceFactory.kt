package com.dialbird.app.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.ParserException
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.source.chunk.Chunk
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.recording.PlexSmbDataSourceFactory
import com.dialbird.app.recording.PlexSmbProbeResult
import com.dialbird.app.recording.PlexSmbUri
import com.dialbird.app.recording.SmbDataSourceFactory
import com.dialbird.app.recording.SmbSessionPool
import com.google.common.collect.ImmutableList
import com.suyashbelekar.exoplayerhdrutils.exoplayer.source.HdrCompatMediaSourceFactory
import io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * Extracted MediaSource, DataSource, cookie/header origin scoping, ClearKey DRM license JSON,
 * ABR chunk abandonment, HLS discontinuity policy (`PL-P1-00d`), and live playback speed control
 * (decomposed from `IptvPlayerPool.kt`, `PL-P3-1`).
 */
@OptIn(UnstableApi::class)
internal object DialbirdMediaSourceFactory {

    internal const val ABR_STALL_THRESHOLD_MS: Long = 3_500L
    internal const val ABR_MAX_COMPLETION_FRACTION: Float = 0.50f
    internal const val ABR_BUFFER_SAFETY_FLOOR_US: Long = 4_000_000L
    internal const val PARSER_TRACK_FALLBACK_EXCLUSION_MS: Long = 60_000L

    internal val DEFAULT_TS_PAYLOAD_FLAGS: Int =
        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS

    private val FAST_FAIL_HTTP_STATUSES = setOf(401, 403, 404, 410, 429, 451, 458, 509)

    private val DRM_SENSITIVE_AUTH_HEADERS: Set<String> =
        StreamUrlResolver.SENSITIVE_AUTH_HEADER_NAMES + setOf(
            "authorization",
            "cookie",
            "proxy-authorization",
            "x-plex-token",
            "x-emby-token",
            "x-mediabrowser-token",
        )

    private data class DrmRequestOriginState(
        val initialOrigin: HttpUrl,
        val sawHttps: AtomicBoolean,
    )

    private fun isSameHttpOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    /**
     * Wraps [sharedOkHttpClient] for Widevine / URL-based ClearKey license HTTP calls so every
     * request inherits Dialbird's SSRF/LAN [IptvHttpClient.OriginZonePolicy], rejects HTTPS->HTTP
     * downgrades, and strips sensitive auth headers on cross-origin redirects.
     */
    internal fun createGuardedDrmCallFactory(
        sharedOkHttpClient: OkHttpClient,
        licenseUrl: String,
        allowPrivateLan: Boolean,
    ): okhttp3.Call.Factory {
        val licenseOrigin = licenseUrl.trim().toHttpUrlOrNull()
        val licenseOriginHost = licenseOrigin?.host
        val drmHopGuard = Interceptor { chain ->
            val req = chain.request()
            val state = req.tag(DrmRequestOriginState::class.java)
            val effectiveOrigin = state?.initialOrigin ?: licenseOrigin
            val sawHttps = state?.sawHttps?.get() ?: (licenseOrigin?.isHttps == true)
            if (req.url.isHttps) {
                state?.sawHttps?.set(true)
            } else if (sawHttps) {
                throw IOException("Blocked HTTPS-to-HTTP downgrade on DRM license request")
            }
            val sameOrigin = effectiveOrigin != null && isSameHttpOrigin(req.url, effectiveOrigin)
            val guardedReq = if (!sameOrigin) {
                req.newBuilder().apply {
                    for (name in req.headers.names()) {
                        if (name.lowercase(Locale.US) in DRM_SENSITIVE_AUTH_HEADERS) {
                            removeHeader(name)
                        }
                    }
                }.build()
            } else {
                req
            }
            chain.proceed(guardedReq)
        }
        val drmClient = sharedOkHttpClient.newBuilder()
            .apply {
                val ssrfIdx = interceptors().indexOfFirst { it is IptvHttpClient.SafeRedirectAndSsrfInterceptor }
                if (ssrfIdx >= 0) {
                    interceptors().add(ssrfIdx + 1, drmHopGuard)
                } else {
                    interceptors().add(0, drmHopGuard)
                }
            }
            .addNetworkInterceptor(drmHopGuard)
            .build()
        return okhttp3.Call.Factory { rawRequest ->
            val initialState = DrmRequestOriginState(
                initialOrigin = rawRequest.url,
                sawHttps = AtomicBoolean(rawRequest.url.isHttps || (licenseOrigin?.isHttps == true)),
            )
            val sameLicenseOrigin = licenseOrigin != null && isSameHttpOrigin(rawRequest.url, licenseOrigin)
            val builder = rawRequest.newBuilder()
                .tag(
                    IptvHttpClient.OriginZonePolicy::class.java,
                    IptvHttpClient.OriginZonePolicy(
                        allowPrivateLan = allowPrivateLan,
                        rootOriginHost = licenseOriginHost,
                    ),
                )
                .tag(DrmRequestOriginState::class.java, initialState)
            if (licenseOrigin != null && !sameLicenseOrigin) {
                for (name in rawRequest.headers.names()) {
                    if (name.lowercase(Locale.US) in DRM_SENSITIVE_AUTH_HEADERS) {
                        builder.removeHeader(name)
                    }
                }
            }
            drmClient.newCall(builder.build())
        }
    }

    internal fun createGuardedDrmHttpDataSourceFactory(
        sharedOkHttpClient: OkHttpClient,
        licenseUrl: String,
        allowPrivateLan: Boolean,
        userAgent: String,
    ): DataSource.Factory = OkHttpDataSource.Factory(
        createGuardedDrmCallFactory(
            sharedOkHttpClient = sharedOkHttpClient,
            licenseUrl = licenseUrl,
            allowPrivateLan = allowPrivateLan,
        ),
    ).setUserAgent(userAgent)

    internal fun createGuardedDrmSessionManagerProvider(
        sharedOkHttpClient: OkHttpClient,
        licenseUrl: String,
        allowPrivateLan: Boolean,
        userAgent: String,
    ): DefaultDrmSessionManagerProvider = DefaultDrmSessionManagerProvider().apply {
        setDrmHttpDataSourceFactory(
            createGuardedDrmHttpDataSourceFactory(
                sharedOkHttpClient = sharedOkHttpClient,
                licenseUrl = licenseUrl,
                allowPrivateLan = allowPrivateLan,
                userAgent = userAgent,
            ),
        )
    }

    /** Configures a 256 KiB TCP receive buffer on OkHttp sockets for high-bitrate 4K VOD remuxes. */
    internal class HighThroughputSocketFactory(
        private val receiveBufferBytes: Int = IptvPlayerPool.OKHTTP_SOCKET_RECEIVE_BUFFER_BYTES,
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

    internal open class DialbirdInMemoryPlaybackCookieJar : CookieJar {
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
                    val hosts = store.values.iterator()
                    while (hosts.hasNext()) {
                        val existing = hosts.next()
                        existing.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                        if (existing.isEmpty() && existing !== list) hosts.remove()
                    }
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
            val nowMs = System.currentTimeMillis()
            synchronized(lock) {
                // Domain cookies can apply to siblings. Cookie.matches also enforces host-only, path and TLS.
                val matches = mutableListOf<Cookie>()
                val hosts = store.values.iterator()
                while (hosts.hasNext()) {
                    val list = hosts.next()
                    list.removeAll { it.expiresAt <= nowMs }
                    if (list.isEmpty()) hosts.remove() else list.filterTo(matches) { it.matches(url) }
                }
                return matches.distinctBy { Triple(it.name, it.domain, it.path) }
            }
        }

        fun clear() {
            synchronized(lock) { store.clear() }
        }
    }

    private class ConfinedLocalFileDataSource(
        private val context: Context,
        private val expectedFile: File?,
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

        override fun getUri(): Uri? = delegate.uri

        override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

        override fun close() = delegate.close()
    }

    internal fun verifyConfinedLocalFileTarget(
        context: Context,
        expectedFile: File?,
        requestedUrl: String,
    ): File {
        val target = expectedFile ?: throw IOException("Blocked unverified local file URI")
        val requested = MpvStreamSecurity.resolveVerifiedLocalFile(context, requestedUrl)
        if (requested == null || requested != target) {
            throw IOException("Blocked unauthorized local file read")
        }
        return requested
    }

    private class ConfinedContentDataSource(
        private val context: Context,
        private val expectedUriString: String?,
    ) : DataSource {
        private val delegate = ContentDataSource(context)

        override fun addTransferListener(transferListener: TransferListener) {
            delegate.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            verifyConfinedContentUriTarget(
                context = context,
                expectedUriString = expectedUriString,
                requestedUrl = dataSpec.uri.toString(),
            )
            return delegate.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            delegate.read(buffer, offset, length)

        override fun getUri(): Uri? = delegate.uri

        override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

        override fun close() = delegate.close()
    }

    internal fun verifyConfinedContentUriTarget(
        context: Context,
        expectedUriString: String?,
        requestedUrl: String,
    ): String {
        val expected = expectedUriString?.trim()?.takeIf { it.startsWith("content://", ignoreCase = true) }
            ?: throw IOException("Blocked unverified content URI")
        val requested = requestedUrl.trim()
        if (requested != expected || !MpvStreamSecurity.isVerifiedLocalFileUrl(context, requested)) {
            throw IOException("Blocked unauthorized content URI read")
        }
        return requested
    }

    fun createContentUriDataSourceFactory(
        context: Context,
        rawUrl: String,
        transferListener: TransferListener? = null,
    ): DataSource.Factory {
        val verifiedUri = rawUrl.trim().takeIf {
            it.startsWith("content://", ignoreCase = true) && MpvStreamSecurity.isVerifiedLocalFileUrl(context, it)
        }
        return DataSource.Factory {
            ConfinedContentDataSource(
                context = context,
                expectedUriString = verifiedUri,
            ).apply {
                if (transferListener != null) {
                    addTransferListener(transferListener)
                }
            }
        }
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

    internal fun withOriginHeaders(request: Request, origin: HttpUrl?, headers: Map<String, String>): Request {
        val url = request.url
        if (headers.isEmpty() || origin == null || origin.scheme != url.scheme ||
            origin.host != url.host || origin.port != url.port
        ) return request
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

    internal fun mergePlaylistCookieHeader(jarHeader: String?, playlistHeader: String): String {
        val jarPairs = jarHeader?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val jarNames = jarPairs.mapTo(HashSet()) { it.substringBefore('=').trim() }
        val extra = playlistHeader.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.substringBefore('=').trim() !in jarNames }
        return (jarPairs + extra).joinToString("; ")
    }

    /** `M123`: Maps `#KODIPROP:inputstream.adaptive.manifest_type` tokens to [StreamFormat]. */
    fun streamFormatFromDrmManifestType(manifestType: String?): StreamFormat? = when (manifestType?.trim()?.lowercase(Locale.US)) {
        "mpd", "dash", "mpeg-dash" -> StreamFormat.DASH
        "hls", "m3u8" -> StreamFormat.HLS
        else -> null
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

    /** `PL-P1-00d`: Disables chunkless HLS preparation for Multi-View or after a discontinuity stall. */
    internal fun shouldAllowHlsChunklessPreparation(
        isMultiView: Boolean,
        hasSeenDiscontinuityStall: Boolean,
    ): Boolean = !isMultiView && !hasSeenDiscontinuityStall

    /** `RD-R2`: SMB data sources already carry a 1 MiB [SmbReadAheadBuffer]; avoid double-buffering them. */
    internal fun shouldWrapProgressiveReadAhead(
        isLive: Boolean,
        isAnySmb: Boolean,
    ): Boolean = !isLive && !isAnySmb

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

    fun resolvePrePlaybackSmbFallback(
        request: ResolvedPlaybackRequest,
        fallbackHttpUrl: String?,
        probeResult: PlexSmbProbeResult,
    ): IptvPlayerPool.Companion.PrePlaybackSmbFallbackPlan {
        val cleanFallback = fallbackHttpUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: request.headers[IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER]?.trim()?.takeIf { it.isNotEmpty() }
        if (probeResult is PlexSmbProbeResult.Unreachable &&
            PlexSmbUri.isAnySmbUri(request.url) &&
            !cleanFallback.isNullOrBlank()
        ) {
            return IptvPlayerPool.Companion.PrePlaybackSmbFallbackPlan(
                request = request.copy(
                    url = cleanFallback,
                    headers = request.headers - IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER,
                    resolvePortalLink = null,
                    resolvePortalLinkSuspend = null,
                ),
                fellBackToHttp = true,
            )
        }
        return IptvPlayerPool.Companion.PrePlaybackSmbFallbackPlan(request = request, fellBackToHttp = false)
    }

    fun buildMediaSource(
        context: Context,
        sharedOkHttpClient: OkHttpClient,
        slot: IptvPlayerPool.ManagedSlot,
        request: ResolvedPlaybackRequest,
        effectiveFormat: StreamFormat,
        inferredFormat: StreamFormat,
        isLive: Boolean,
        isVodReplay: Boolean,
        vodCache: SimpleCache?,
        subtitleConfigurations: List<MediaItem.SubtitleConfiguration>,
        bypassVodDiskCache: Boolean,
        failFastLivePolicy: LoadErrorHandlingPolicy,
        failFastHlsPolicy: LoadErrorHandlingPolicy,
        slotTransferListener: TransferListener,
        resolvePlexConfigOffMain: () -> PlexConfig?,
        resolveFallbackSmbDvrConfigOffMain: () -> SmbDvrConfig?,
        smbSessionPool: SmbSessionPool? = null,
    ): MediaSource {
        val isAnySmb = PlexSmbUri.isAnySmbUri(request.url)
        val isFileUri = request.url.trim().startsWith("file://", ignoreCase = true) ||
            runCatching { request.url.trim().toUri().scheme.equals("file", ignoreCase = true) }.getOrDefault(false)
        val isContentUri = request.url.trim().startsWith("content://", ignoreCase = true) ||
            runCatching { request.url.trim().toUri().scheme.equals("content", ignoreCase = true) }.getOrDefault(false)
        val parsedSmbTarget = if (isAnySmb) PlexSmbUri.parseAnySmbUri(request.url) else null
        val outboundHeaders = if (IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER in request.headers) {
            request.headers - IptvPlayerPool.PLEX_SMB_FALLBACK_URL_HEADER
        } else {
            request.headers
        }
        val ua = request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val origin = request.url.toHttpUrlOrNull()
        val transport = checkNotNull(slot.transport)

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
        val useVodDiskCache = !isAnySmb && !isFileUri && !isContentUri && drmConfig == null && !isLive && isVodReplay && !bypassVodDiskCache && !slot.isMultiViewMode &&
            vodCache != null &&
            (effectiveFormat == StreamFormat.PROGRESSIVE_GENERIC || effectiveFormat == StreamFormat.PROGRESSIVE_TS) &&
            inferredFormat != StreamFormat.HLS &&
            inferredFormat != StreamFormat.DASH

        val dsFactory: DataSource.Factory = when {
            isAnySmb && parsedSmbTarget?.isDvrAuthority == true -> SmbDataSourceFactory(
                configProvider = { resolveFallbackSmbDvrConfigOffMain() ?: SmbDvrConfig() },
                sessionPool = smbSessionPool,
            )
            isAnySmb -> PlexSmbDataSourceFactory(
                plexConfigProvider = resolvePlexConfigOffMain,
                fallbackSmbDvrConfigProvider = resolveFallbackSmbDvrConfigOffMain,
                transferListener = slotTransferListener,
                sessionPool = smbSessionPool,
            )
            isFileUri -> createLocalFileDataSourceFactory(
                context = context,
                rawUrl = request.url,
                transferListener = slotTransferListener,
            )
            isContentUri -> createContentUriDataSourceFactory(
                context = context,
                rawUrl = request.url,
                transferListener = slotTransferListener,
            )
            useVodDiskCache -> VodReplayCache.wrapVodDataSourceFactory(vodCache!!, baseDsFactory)
            else -> baseDsFactory
        }

        val mediaItemBuilder = MediaItem.Builder()
            .setUri(request.url)
            .setMediaId(slot.currentChannelId)
            .setTag(slot.prepGen)
        if (useVodDiskCache && slot.currentChannelId.isNotBlank()) {
            val strippedUrl = com.dialbird.app.vod.VodDownloadManager.stripAuthFromUrl(request.url)
            val urlHash = VodReplayCache.sha256CacheKey("${slot.currentChannelId}|$strippedUrl")
                .removePrefix("vod_sha256:")
                .take(32)
            mediaItemBuilder.setCustomCacheKey("vod_replay:${slot.currentChannelId}:$urlHash")
        }
        var inlineClearKeyDrmManager: DefaultDrmSessionManager? = null
        var urlDrmProvider: DefaultDrmSessionManagerProvider? = null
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
                        urlDrmProvider = createGuardedDrmSessionManagerProvider(
                            sharedOkHttpClient = sharedOkHttpClient,
                            licenseUrl = licenseUrl,
                            allowPrivateLan = request.allowPrivateLan,
                            userAgent = ua,
                        )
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
                            urlDrmProvider = createGuardedDrmSessionManagerProvider(
                                sharedOkHttpClient = sharedOkHttpClient,
                                licenseUrl = licenseUrl,
                                allowPrivateLan = request.allowPrivateLan,
                                userAgent = ua,
                            )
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
        val doviTransformStrategy = HdrBitstreamRewriters.doviTransformStrategyFor(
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
            // M123: Honor effectiveFormat in the inline ClearKey branch instead of letting
            // DefaultMediaSourceFactory re-infer progressive from an extensionless DASH/HLS URL.
            val drmSessionManager = inlineClearKeyDrmManager
            when (effectiveFormat) {
                StreamFormat.DASH -> {
                    val dashFactory = DashMediaSource.Factory(dsFactory)
                        .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                        .setDrmSessionManagerProvider { drmSessionManager }
                    wrapHdrCompatIfNeeded(dashFactory).createMediaSource(mediaItem)
                }
                StreamFormat.HLS -> {
                    val allowChunkless = shouldAllowHlsChunklessPreparation(
                        isMultiView = slot.isMultiViewMode,
                        hasSeenDiscontinuityStall = slot.hlsDiscontinuityStallSeen,
                    )
                    val hlsFactory = HlsMediaSource.Factory(dsFactory)
                        .setExtractorFactory(WholeFrameHlsExtractorFactory(DefaultHlsExtractorFactory(tsPayloadFlags, true)))
                        .setAllowChunklessPreparation(allowChunkless)
                        .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                        .setDrmSessionManagerProvider { drmSessionManager }
                    wrapHdrCompatIfNeeded(hlsFactory).createMediaSource(mediaItem)
                }
                else -> {
                    DefaultMediaSourceFactory(dsFactory)
                        .setSubtitleParserFactory(subtitleParserFactory)
                        .setDrmSessionManagerProvider { drmSessionManager }
                        .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                        .createMediaSource(mediaItem)
                }
            }
        } else {
            when (effectiveFormat) {
                StreamFormat.HLS -> {
                    val allowChunkless = shouldAllowHlsChunklessPreparation(
                        isMultiView = slot.isMultiViewMode,
                        hasSeenDiscontinuityStall = slot.hlsDiscontinuityStallSeen,
                    )
                    val hlsFactory = HlsMediaSource.Factory(dsFactory)
                        .setExtractorFactory(WholeFrameHlsExtractorFactory(DefaultHlsExtractorFactory(tsPayloadFlags, true)))
                        .setAllowChunklessPreparation(allowChunkless)
                        .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                        .apply { if (urlDrmProvider != null) setDrmSessionManagerProvider(urlDrmProvider) }
                    wrapHdrCompatIfNeeded(hlsFactory).createMediaSource(mediaItem)
                }
                StreamFormat.DASH -> {
                    val dashFactory = DashMediaSource.Factory(dsFactory)
                        .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                        .apply { if (urlDrmProvider != null) setDrmSessionManagerProvider(urlDrmProvider) }
                    wrapHdrCompatIfNeeded(dashFactory).createMediaSource(mediaItem)
                }
                StreamFormat.PROGRESSIVE_GENERIC -> {
                    val defaultExtractors = DefaultExtractorsFactory()
                        .setConstantBitrateSeekingEnabled(true)
                        .setConstantBitrateSeekingAlwaysEnabled(true)
                        .setSubtitleParserFactory(subtitleParserFactory)
                    val cuelessExtractorsFactory = object : ExtractorsFactory {
                        private fun wrapMkv(list: Array<Extractor>): Array<Extractor> =
                            list.map { ext ->
                                if (ext is MatroskaExtractor) {
                                    val mkv = if (slotAssHandler != null) {
                                        AssMatroskaExtractor(subtitleParserFactory, slotAssHandler)
                                    } else {
                                        ext
                                    }
                                    CuelessMkvExtractor(mkv)
                                } else {
                                    ext
                                }
                            }.toTypedArray()

                        override fun createExtractors(): Array<Extractor> =
                            wrapMkv(defaultExtractors.createExtractors())

                        override fun createExtractors(
                            uri: Uri,
                            responseHeaders: Map<String, List<String>>,
                        ): Array<Extractor> =
                            wrapMkv(defaultExtractors.createExtractors(uri, responseHeaders))
                    }
                    val progressiveDsFactory = if (shouldWrapProgressiveReadAhead(isLive = isLive, isAnySmb = isAnySmb)) {
                        DataSource.Factory { ReadAheadDataSource(dsFactory.createDataSource()) }
                    } else {
                        dsFactory
                    }
                    val progressiveFactory: MediaSource.Factory = ProgressiveMediaSource.Factory(progressiveDsFactory, cuelessExtractorsFactory)
                        .setLoadErrorHandlingPolicy(failFastLivePolicy)
                        .apply { if (urlDrmProvider != null) setDrmSessionManagerProvider(urlDrmProvider) }
                    wrapHdrCompatIfNeeded(progressiveFactory, allowOnLive = true).createMediaSource(mediaItem)
                }
                StreamFormat.PROGRESSIVE_TS, StreamFormat.AUTO -> {
                    val tsFactory = ExtractorsFactory {
                        val ts = TsExtractor(
                            TsExtractor.MODE_MULTI_PMT,
                            0,
                            subtitleParserFactory,
                            TimestampAdjuster(0L),
                            DefaultTsPayloadReaderFactory(tsPayloadFlags),
                            TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
                        )
                        arrayOf(
                            WholeFrameTsExtractor(ts),
                            // Extensionless Icecast and panel URLs may carry plain audio instead of TS.
                            Mp3Extractor(),
                            AdtsExtractor(),
                        )
                    }
                    val tsMediaSourceFactory: MediaSource.Factory = ProgressiveMediaSource.Factory(dsFactory, tsFactory)
                        .setLoadErrorHandlingPolicy(failFastLivePolicy)
                        .apply { if (urlDrmProvider != null) setDrmSessionManagerProvider(urlDrmProvider) }
                    wrapHdrCompatIfNeeded(tsMediaSourceFactory).createMediaSource(mediaItem)
                }
            }
        }
        return if (subtitleConfigurations.isNotEmpty()) {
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
                    val subUrl = subCfg.uri.toString()
                    val subFactoryForItem = when (subCfg.uri.scheme?.lowercase(Locale.US).orEmpty()) {
                        "file" -> createLocalFileDataSourceFactory(context, subUrl)
                        "content" -> createContentUriDataSourceFactory(context, subUrl)
                        else -> subtitleHttpFactory
                    }
                    @Suppress("DEPRECATION")
                    val subSource = SingleSampleMediaSource.Factory(subFactoryForItem)
                        .setLoadErrorHandlingPolicy(failFastHlsPolicy)
                        .setTreatLoadErrorsAsEndOfStream(true)
                        .createMediaSource(subCfg, C.TIME_UNSET)
                    allSources.add(subSource)
                }
                MergingMediaSource(*allSources.toTypedArray())
            }
        } else {
            baseMediaSource
        }
    }

    internal class DialbirdAdaptiveChunkAbandonmentTracker(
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
        private val abandonmentTracker = DialbirdAdaptiveChunkAbandonmentTracker { selectionClock.elapsedRealtime() }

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
            val tail = queue.lastOrNull()
            val bufferedEndUs = if (tail === loadingChunk) loadingChunk.startTimeUs else tail?.endTimeUs ?: playbackPositionUs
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

    internal open class DialbirdFailFastLoadErrorHandlingPolicy(
        private val maxRetryCount: Int,
        private val retryDelayMs: Long,
        private val useJitteredBackoff: Boolean = false,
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
            val status = IptvPlayerPool.extractHttpStatusCode(loadErrorInfo.exception)
            val baseDelay = retryDelayForHttpStatus(
                statusCode = status,
                errorCount = loadErrorInfo.errorCount,
                maxRetryCount = maxRetryCount,
                defaultDelayMs = retryDelayMs,
            )
            if (baseDelay == C.TIME_UNSET || !useJitteredBackoff) return baseDelay
            val step = loadErrorInfo.errorCount.coerceAtLeast(1)
            val jitter = ((System.nanoTime() and 0x7FL) % 120L)
            return (baseDelay * step + jitter).coerceAtMost(2_500L)
        }

        override fun getMinimumLoadableRetryCount(dataType: Int): Int = maxOf(maxRetryCount, 2)
    }

    /**
     * Profile-aligned [LivePlaybackSpeedControl] that switches live-offset deadband
     * (`1s` Fast Zap / `3.5s` Normal / `8s` Large & Extra Large) without recreating [ExoPlayer],
     * with accelerated `.ts` catch-up (`1.08f`) when [updateProgressiveTsFastCatchup] is active.
     */
    open class DialbirdDynamicLivePlaybackSpeedControl(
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
}
