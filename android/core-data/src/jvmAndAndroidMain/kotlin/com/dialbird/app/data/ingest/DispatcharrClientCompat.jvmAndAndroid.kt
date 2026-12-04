package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import kotlinx.coroutines.runBlocking
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal actual fun platformClassifyDispatcharrNetworkError(e: Throwable): DispatcharrProbeError {
    var t: Throwable? = e
    while (t != null) {
        when (t) {
            is SocketTimeoutException -> return DispatcharrProbeError.TIMEOUT
            is UnknownHostException, is ConnectException, is NoRouteToHostException ->
                return DispatcharrProbeError.UNREACHABLE
            is InterruptedIOException ->
                if (t.message?.contains("timeout", ignoreCase = true) == true) return DispatcharrProbeError.TIMEOUT
        }
        t = t.cause
    }
    return DispatcharrProbeError.UNREACHABLE
}

internal actual suspend fun discoverHdhrResponderHostsAsync(timeoutMs: Long): List<String> =
    HdHomeRunClient().discoverLanTuners(timeoutMs).map { it.host }

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class DispatcharrClientBase actual constructor() {
    private val selfClient: DispatcharrClient get() = this as DispatcharrClient

    fun fetchVersion(cfg: DispatcharrConfig, userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT): String =
        runBlocking { selfClient.fetchVersionAsync(cfg, userAgent) }

    fun fetchDiscover(cfg: DispatcharrConfig, userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT): HdHomeRunDiscoverInfo =
        runBlocking { selfClient.fetchDiscoverAsync(cfg, userAgent) }

    fun fetchPlaylistBytes(
        cfg: DispatcharrConfig,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        maxBytes: Int = DispatcharrClient.MAX_PLAYLIST_BYTES,
    ): ByteArray = runBlocking { selfClient.fetchPlaylistBytesAsync(cfg, userAgent, maxBytes) }

    fun probe(
        rawUrl: String,
        profile: String,
        username: String,
        password: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): DispatcharrProbeResult = runBlocking { selfClient.probeAsync(rawUrl, profile, username, password, userAgent) }

    fun discoverOnLan(
        extraCandidateHosts: Collection<String>,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        timeoutMs: Long = 1_500L,
    ): List<DiscoveredDispatcharr> = runBlocking { selfClient.discoverOnLanAsync(extraCandidateHosts, userAgent, timeoutMs) }
}
