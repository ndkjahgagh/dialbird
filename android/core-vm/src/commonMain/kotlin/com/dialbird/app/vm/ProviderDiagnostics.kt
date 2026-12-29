package com.dialbird.app.vm

import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrClient
import com.dialbird.app.data.ingest.DispatcharrProbeError
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.XtreamClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.use

enum class ProviderCheckStatus { CHECKING, ACTIVE, INACTIVE, PLAYLIST, FAILED, UNSUPPORTED, TIMEOUT }
data class ProviderCheck(val status: ProviderCheckStatus, val elapsedMs: Long? = null)

/** Main-dispatcher owner of explicit account checks. No media URL or player lease is used. */
internal class ProviderDiagnostics(
    private val scope: CoroutineScope,
    private val main: CoroutineDispatcher,
    private val io: CoroutineDispatcher,
    private val secrets: SourceSecretProvider,
    private val http: IptvHttpClient,
    private val reliability: ProviderReliability,
    private val elapsedMs: () -> Long,
) {
    private val pending = mutableMapOf<String, Job>()

    internal companion object {
        fun looksLikePlaylist(prefix: String): Boolean {
            val text = prefix.trimStart().removePrefix("\uFEFF").trimStart()
            return text.takeWhile { !it.isWhitespace() }.equals("#EXTM3U", true) ||
                text.startsWith("#EXTINF:", true) ||
                text.contains(",#genre#", true) || text.contains(", #genre#", true) ||
                (text.startsWith("[") && text.contains("\"url\"", true))
        }
    }

    fun check(source: PlaylistSourceEntity, defaultUserAgent: String) {
        if (!source.enabled || source.id in pending) return
        lateinit var job: Job
        job = scope.launch(main, start = CoroutineStart.LAZY) {
            val start = elapsedMs()
            val result = try {
                try {
                    withTimeoutOrNull(10_000L) {
                        withContext(io) { probe(source, defaultUserAgent) }
                    } ?: ProviderCheckStatus.TIMEOUT
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // HTTP exceptions can contain the request URI, including credentials.
                    ProviderCheckStatus.FAILED
                }
            } finally {
                if (pending[source.id] === job) {
                    pending.remove(source.id)
                }
            }
            reliability.check(source.id, ProviderCheck(result, (elapsedMs() - start).coerceAtLeast(0L)))
        }
        pending[source.id] = job
        reliability.check(source.id, ProviderCheck(ProviderCheckStatus.CHECKING))
        job.start()
    }

    fun retainSources(ids: Set<String>) {
        for (id in pending.keys - ids) pending.remove(id)?.cancel()
        reliability.retainSources(ids)
    }

    fun clear() {
        pending.values.forEach { it.cancel() }
        pending.clear()
        reliability.clear()
    }

    private suspend fun probe(source: PlaylistSourceEntity, defaultUserAgent: String): ProviderCheckStatus {
        val credentials = secrets.getSecrets(source.id)
        val agent = source.userAgent.ifBlank { defaultUserAgent }.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        return when (SourceType.fromString(source.sourceType)) {
            SourceType.XTREAM -> {
                val account = XtreamClient(http).checkAccount(credentials, agent)
                if (account.active) ProviderCheckStatus.ACTIVE else ProviderCheckStatus.INACTIVE
            }
            SourceType.M3U_PLAYLIST -> {
                val url = credentials.playlistUrl.trim()
                if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) {
                    return ProviderCheckStatus.UNSUPPORTED
                }
                val header = http.openStreamBufferedAsync(
                    url = url,
                    userAgent = agent,
                    headers = StreamUrlResolver.safeCustomHeadersForUrl(url, credentials),
                    allowPrivateLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(SourceType.M3U_PLAYLIST, credentials),
                ).use {
                    val source = it.source
                    source.request(4_096L)
                    source.readUtf8(minOf(4_096L, source.buffer.size))
                }
                if (looksLikePlaylist(header)) {
                    ProviderCheckStatus.PLAYLIST
                } else ProviderCheckStatus.FAILED
            }
            SourceType.DISPATCHARR -> {
                val rawUrl = credentials.dispatcharrUrl.trim()
                if (rawUrl.isEmpty()) return ProviderCheckStatus.UNSUPPORTED
                val res = DispatcharrClient(http).probeAsync(
                    rawUrl = rawUrl,
                    profile = credentials.dispatcharrProfile,
                    username = credentials.xtreamUsername,
                    password = credentials.xtreamPassword,
                    userAgent = agent,
                )
                when {
                    res.ok -> ProviderCheckStatus.ACTIVE
                    res.error == DispatcharrProbeError.TIMEOUT -> ProviderCheckStatus.TIMEOUT
                    res.error == DispatcharrProbeError.AUTH_REQUIRED ||
                        res.error == DispatcharrProbeError.FORBIDDEN -> ProviderCheckStatus.INACTIVE
                    else -> ProviderCheckStatus.FAILED
                }
            }
            else -> ProviderCheckStatus.UNSUPPORTED
        }
    }
}
