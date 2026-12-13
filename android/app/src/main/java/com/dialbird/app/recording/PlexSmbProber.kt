package com.dialbird.app.recording

import androidx.media3.common.util.UnstableApi
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

sealed class PlexSmbProbeResult {
    data class Reachable(
        val fileLengthBytes: Long,
        val verifiedBytes: Int = 0,
    ) : PlexSmbProbeResult()

    data class Unreachable(
        val reason: String,
        val errorCode: String = "UNREACHABLE",
        val cause: Throwable? = null,
    ) : PlexSmbProbeResult()
}

/**
 * Off-main-thread bounded SMB share/file prober with strict connect/read timeouts.
 */
object PlexSmbProber {
    const val DEFAULT_PROBE_TIMEOUT_MS: Long = 2_500L
    const val MIN_PROBE_TIMEOUT_MS: Long = 250L
    const val MAX_PROBE_TIMEOUT_MS: Long = 10_000L
    private const val MAX_CONCURRENT_PROBES: Int = 4
    private const val MAX_QUEUED_PROBES: Int = 8

    private val probeThreadCounter = AtomicInteger(1)
    private val probeExecutor: ExecutorService by lazy {
        ThreadPoolExecutor(
            MAX_CONCURRENT_PROBES,
            MAX_CONCURRENT_PROBES,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(MAX_QUEUED_PROBES),
            { runnable ->
                Thread(runnable, "dialbird-smb-probe-${probeThreadCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy(),
        ).apply {
            allowCoreThreadTimeOut(true)
        }
    }

    @OptIn(UnstableApi::class)
    suspend fun probeOffMain(
        uriString: String,
        plexConfigProvider: () -> PlexConfig?,
        fallbackSmbDvrConfigProvider: () -> SmbDvrConfig? = { null },
        timeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
        verifyReadByte: Boolean = true,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        sessionOpener: (SmbDvrConfig, String) -> SmbReadSession = ::openDefaultSmbReadSession,
    ): PlexSmbProbeResult {
        val boundedTimeoutMs = timeoutMs.coerceIn(MIN_PROBE_TIMEOUT_MS, MAX_PROBE_TIMEOUT_MS)
        return withContext(ioDispatcher) {
            if (isRunningOnAndroidMainThread()) {
                return@withContext PlexSmbProbeResult.Unreachable(
                    reason = "SMB probe must not run on the main thread",
                    errorCode = "MAIN_THREAD_BLOCKED",
                )
            }
            val parsed = PlexSmbUri.parseAnySmbUri(uriString)
                ?: return@withContext PlexSmbProbeResult.Unreachable(
                    reason = "Invalid SMB URI",
                    errorCode = "INVALID_URI",
                )
            val targetCfg = if (parsed.isDvrAuthority) {
                fallbackSmbDvrConfigProvider()?.takeIf { it.isConfigured }
            } else {
                PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
                    shareName = parsed.shareName,
                    plexConfig = plexConfigProvider(),
                    fallbackSmbDvrConfig = fallbackSmbDvrConfigProvider(),
                    uriHostOverride = parsed.hostOverride,
                )
            } ?: return@withContext PlexSmbProbeResult.Unreachable(
                reason = "Plex SMB credentials or LAN host not configured",
                errorCode = "NOT_CONFIGURED",
            )

            val sessionRef = AtomicReference<SmbReadSession?>(null)
            val timedOutOrCancelled = AtomicBoolean(false)
            val future = CompletableFuture<PlexSmbProbeResult>()

            try {
                probeExecutor.execute {
                    if (timedOutOrCancelled.get()) {
                        future.complete(PlexSmbProbeResult.Unreachable("SMB probe cancelled", "CANCELLED"))
                        return@execute
                    }
                    var session: SmbReadSession? = null
                    try {
                        session = sessionOpener(targetCfg, parsed.relativePath)
                        sessionRef.set(session)
                        if (timedOutOrCancelled.get()) {
                            runCatching { session.close() }
                            future.complete(PlexSmbProbeResult.Unreachable("SMB probe timed out", "TIMED_OUT"))
                            return@execute
                        }
                        val len = session.fileLength
                        var verified = 0
                        if (verifyReadByte && len != 0L) {
                            val oneByte = ByteArray(1)
                            val n = session.readAt(0L, oneByte, 0, 1)
                            if (n < 0) {
                                future.complete(PlexSmbProbeResult.Unreachable("SMB file unreadable", "UNREADABLE"))
                                return@execute
                            }
                            verified = n
                        }
                        future.complete(PlexSmbProbeResult.Reachable(fileLengthBytes = len, verifiedBytes = verified))
                    } catch (t: Throwable) {
                        future.complete(
                            PlexSmbProbeResult.Unreachable(
                                reason = t.message ?: "SMB probe failed",
                                errorCode = if (t is SecurityException) "AUTH_FAILED" else "IO_ERROR",
                                cause = t,
                            ),
                        )
                    } finally {
                        runCatching { session?.close() }
                        sessionRef.set(null)
                    }
                }
            } catch (_: RejectedExecutionException) {
                return@withContext PlexSmbProbeResult.Unreachable(
                    reason = "Too many concurrent SMB probes",
                    errorCode = "PROBE_BUSY",
                )
            }

            val result = withTimeoutOrNull(boundedTimeoutMs) {
                suspendCancellableCoroutine<PlexSmbProbeResult> { cont ->
                    cont.invokeOnCancellation {
                        timedOutOrCancelled.set(true)
                        runCatching { sessionRef.getAndSet(null)?.close() }
                        future.cancel(true)
                    }
                    future.whenComplete { res, err ->
                        if (cont.isActive) {
                            if (res != null) {
                                cont.resumeWith(Result.success(res))
                            } else {
                                cont.resumeWith(
                                    Result.success(
                                        PlexSmbProbeResult.Unreachable(
                                            reason = err?.message ?: "SMB probe failed",
                                            errorCode = "IO_ERROR",
                                            cause = err,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            if (result == null) {
                timedOutOrCancelled.set(true)
                runCatching { sessionRef.getAndSet(null)?.close() }
                future.cancel(true)
                return@withContext PlexSmbProbeResult.Unreachable(
                    reason = "SMB probe timed out after ${boundedTimeoutMs}ms",
                    errorCode = "TIMED_OUT",
                )
            }
            result
        }
    }
}
