package com.dialbird.app.recording

import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.ServerSocket

private typealias CoreSmbLoopbackHttpProxy = com.dialbird.app.data.smb.SmbLoopbackHttpProxy

/**
 * Thin Android adapter over shared JVM [com.dialbird.app.data.smb.SmbLoopbackHttpProxy],
 * adding `plexsmb://` / `smb://` off-main probing and Media3 config resolution while keeping
 * existing `:app` callers and tests compiling seamlessly.
 */
class SmbLoopbackHttpProxy(
    readAheadBytes: Int = SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES,
    writeChunkBytes: Int = DEFAULT_WRITE_CHUNK_BYTES,
    maxConcurrentStreams: Int = DEFAULT_MAX_CONCURRENT_STREAMS,
    maxRegisteredRoutes: Int = DEFAULT_MAX_REGISTERED_ROUTES,
    sessionOpener: (SmbDvrConfig, String) -> SmbReadSession = ::openDefaultSmbReadSession,
    sessionIdleTtlMs: Long = SmbSessionPool.DEFAULT_IDLE_TTL_MS,
    startAcceptThread: (Thread) -> Unit = Thread::start,
) : CoreSmbLoopbackHttpProxy(
    readAheadBytes = readAheadBytes,
    writeChunkBytes = writeChunkBytes,
    maxConcurrentStreams = maxConcurrentStreams,
    maxRegisteredRoutes = maxRegisteredRoutes,
    sessionOpener = sessionOpener,
    sessionIdleTtlMs = sessionIdleTtlMs,
    startAcceptThread = startAcceptThread,
) {
    // Kept synchronized with core acceptLoop state for ShardBRegressionTest reflection hooks.
    @Suppress("unused")
    @Volatile
    private var serverSocket: ServerSocket? = null

    @Suppress("unused")
    @Volatile
    private var acceptThread: Thread? = null

    override fun onAcceptLoopStateChanged(socket: ServerSocket?, thread: Thread?) {
        serverSocket = socket
        acceptThread = thread
    }

    @OptIn(UnstableApi::class)
    suspend fun registerAnySmbUriOffMain(
        smbUri: String,
        plexConfigProvider: () -> PlexConfig?,
        fallbackSmbDvrConfigProvider: () -> SmbDvrConfig? = { null },
        timeoutMs: Long = PlexSmbProber.DEFAULT_PROBE_TIMEOUT_MS,
    ): String? {
        val probe = PlexSmbProber.probeOffMain(
            uriString = smbUri,
            plexConfigProvider = plexConfigProvider,
            fallbackSmbDvrConfigProvider = fallbackSmbDvrConfigProvider,
            timeoutMs = timeoutMs,
        )
        if (probe !is PlexSmbProbeResult.Reachable) return null
        val parsed = PlexSmbUri.parseAnySmbUri(smbUri) ?: return null
        val cfg = withContext(Dispatchers.IO) {
            if (parsed.isDvrAuthority) {
                fallbackSmbDvrConfigProvider()?.takeIf { it.isConfigured }
            } else {
                PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
                    shareName = parsed.shareName,
                    plexConfig = plexConfigProvider(),
                    fallbackSmbDvrConfig = fallbackSmbDvrConfigProvider(),
                    uriHostOverride = parsed.hostOverride,
                )
            }
        } ?: return null
        return registerTarget(cfg, parsed.relativePath)
    }

    companion object {
        const val DEFAULT_WRITE_CHUNK_BYTES: Int = CoreSmbLoopbackHttpProxy.DEFAULT_WRITE_CHUNK_BYTES
        const val DEFAULT_MAX_CONCURRENT_STREAMS: Int = CoreSmbLoopbackHttpProxy.DEFAULT_MAX_CONCURRENT_STREAMS
        const val DEFAULT_MAX_REGISTERED_ROUTES: Int = CoreSmbLoopbackHttpProxy.DEFAULT_MAX_REGISTERED_ROUTES

        fun parseByteRange(header: String, fileSize: Long): ByteRangeSpec? =
            CoreSmbLoopbackHttpProxy.parseByteRange(header, fileSize)

        internal fun contentTypeForPath(path: String): String =
            CoreSmbLoopbackHttpProxy.contentTypeForPath(path)
    }
}
