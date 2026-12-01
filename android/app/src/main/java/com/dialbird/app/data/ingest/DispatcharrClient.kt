package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Minimal Dispatcharr HTTP client: version, HDHR discover (TunerCount), M3U output, connection probe and
 * best-effort LAN discovery. Every request is tagged with an [IptvHttpClient.OriginZonePolicy] derived from
 * the configured Dispatcharr host (LAN-only for a private-LAN server, public-only otherwise).
 */
class DispatcharrClient(private val http: IptvHttpClient = IptvHttpClient()) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    /** Thrown when the version endpoint answers 2xx but not with Dispatcharr's version JSON. */
    private class NotDispatcharrException : IOException("Not a Dispatcharr version response")

    fun fetchVersion(cfg: DispatcharrConfig, userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT): String =
        fetchVersion(cfg, userAgent, timeoutMs = 0L)

    private fun fetchVersion(cfg: DispatcharrConfig, userAgent: String, timeoutMs: Long): String {
        val body = String(get(DispatcharrUrls.versionUrl(cfg), userAgent, MAX_JSON_BYTES, timeoutMs, json = true), Charsets.UTF_8)
        val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw NotDispatcharrException()
        val v = obj["version"] as? JsonPrimitive ?: return ""
        return if (v.isString) v.content.trim().take(64) else ""
    }

    fun fetchDiscover(cfg: DispatcharrConfig, userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT): HdHomeRunDiscoverInfo =
        fetchDiscover(cfg, userAgent, timeoutMs = 0L)

    private fun fetchDiscover(cfg: DispatcharrConfig, userAgent: String, timeoutMs: Long): HdHomeRunDiscoverInfo {
        val body = String(get(DispatcharrUrls.discoverUrl(cfg), userAgent, MAX_JSON_BYTES, timeoutMs, json = true), Charsets.UTF_8)
        return runCatching { json.decodeFromString<HdHomeRunDiscoverInfo>(body) }
            .getOrElse { throw IOException("Invalid Dispatcharr discover.json response", it) }
    }

    fun fetchPlaylistBytes(
        cfg: DispatcharrConfig,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        maxBytes: Int = MAX_PLAYLIST_BYTES,
    ): ByteArray = get(DispatcharrUrls.playlistUrl(cfg), userAgent, maxBytes.toLong(), timeoutMs = 0L, json = false)

    /** Never throws (except [CancellationException]). */
    fun probe(
        rawUrl: String,
        profile: String,
        username: String,
        password: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): DispatcharrProbeResult {
        val normalized = DispatcharrUrls.normalizeBaseUrl(rawUrl)
            ?: return DispatcharrProbeResult(ok = false, error = DispatcharrProbeError.INVALID_URL)
        val cfg = DispatcharrConfig(
            baseUrl = normalized.baseUrl,
            profile = profile.trim().ifEmpty { normalized.profileFromPath },
            username = username.trim(),
            password = password.trim(),
        )
        val authMode = if (cfg.usesXcAuth) DispatcharrAuthMode.XC else DispatcharrAuthMode.NONE
        val base = DispatcharrProbeResult(ok = false, authMode = authMode, normalizedBaseUrl = cfg.baseUrl)
        if (DispatcharrUrls.requiresHttpsForCredentials(cfg, StreamUrlResolver.isStrictHttpsCredentialsEnabled())) {
            return base.copy(error = DispatcharrProbeError.HTTPS_REQUIRED)
        }

        val version = try {
            fetchVersion(cfg, userAgent)
        } catch (c: CancellationException) {
            throw c
        } catch (e: DispatcharrHttpException) {
            return base.copy(
                error = when (e.code) {
                    401 -> DispatcharrProbeError.AUTH_REQUIRED
                    403 -> DispatcharrProbeError.FORBIDDEN
                    else -> DispatcharrProbeError.NOT_DISPATCHARR
                },
            )
        } catch (_: NotDispatcharrException) {
            return base.copy(error = DispatcharrProbeError.NOT_DISPATCHARR)
        } catch (e: Exception) {
            return base.copy(error = mapNetworkError(e))
        }
        val withVersion = base.copy(version = version)

        val discover = try {
            fetchDiscover(cfg, userAgent)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }
        val withDiscover = withVersion.copy(
            friendlyName = discover?.friendlyName.orEmpty(),
            tunerCount = discover?.tunerCount,
        )

        val bytes = try {
            fetchPlaylistBytes(cfg, userAgent)
        } catch (c: CancellationException) {
            throw c
        } catch (e: DispatcharrHttpException) {
            return withDiscover.copy(
                error = when (e.code) {
                    401 -> DispatcharrProbeError.AUTH_REQUIRED
                    403 -> DispatcharrProbeError.FORBIDDEN
                    404 -> if (!cfg.usesXcAuth && cfg.profile.isNotEmpty()) {
                        DispatcharrProbeError.PROFILE_NOT_FOUND
                    } else {
                        DispatcharrProbeError.NOT_DISPATCHARR
                    }
                    else -> DispatcharrProbeError.NOT_DISPATCHARR
                },
            )
        } catch (e: Exception) {
            return withDiscover.copy(error = mapNetworkError(e))
        }

        var channels = 0
        val groups = HashSet<String>()
        val parsed = runCatching {
            DispatcharrIngest.parsePlaylist(
                stream = ByteArrayInputStream(bytes),
                cfg = cfg,
                redactionCtx = UrlRedactionContext(
                    sourceId = "probe",
                    xtreamUsername = cfg.username,
                    xtreamPassword = cfg.password,
                ),
                allowPrivateLan = isLanHost(cfg),
            ) { cand ->
                channels++
                groups.add(SmartChannelMapper.sanitizeMetadataField(cand.rawGroup).ifBlank { "Uncategorized" })
            }
        }
        if (parsed.exceptionOrNull() is CancellationException) throw parsed.exceptionOrNull()!!
        val result = withDiscover.copy(channelCount = channels, groupCount = groups.size)
        return if (parsed.isFailure || channels == 0) {
            result.copy(error = if (parsed.getOrNull()?.validHeader == false) {
                DispatcharrProbeError.NOT_DISPATCHARR
            } else {
                DispatcharrProbeError.EMPTY_PLAYLIST
            })
        } else {
            result.copy(ok = true)
        }
    }

    /**
     * UDP HDHR responders + [extraCandidateHosts] (bare hosts, optionally host:port) probed on port 9191 and any
     * explicit port; <=16 probes, [timeoutMs] each, private-LAN hosts only. Dispatcharr's HDHR emulation does
     * not answer SiliconDust UDP discovery, so this only finds servers on already-known LAN hosts.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun discoverOnLan(
        extraCandidateHosts: Collection<String>,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        timeoutMs: Long = 1_500L,
    ): List<DiscoveredDispatcharr> {
        val udpHosts = runCatching { HdHomeRunClient().discoverLanTuners(1_200L).map { it.host } }.getOrDefault(emptyList())
        val targets = buildDiscoveryTargets(udpHosts + extraCandidateHosts)
        if (targets.isEmpty()) return emptyList()
        val perCall = timeoutMs.coerceIn(300L, 5_000L)
        val found = runBlocking(Dispatchers.IO.limitedParallelism(4)) {
            targets.map { base ->
                async {
                    try {
                        probeDiscoveryTarget(base, userAgent, perCall)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Exception) {
                        null
                    }
                }
            }.awaitAll()
        }
        return found.filterNotNull().distinctBy { it.baseUrl }
    }

    private fun probeDiscoveryTarget(baseUrl: String, userAgent: String, timeoutMs: Long): DiscoveredDispatcharr? {
        val cfg = DispatcharrConfig(baseUrl = baseUrl)
        val version = runCatching { fetchVersion(cfg, userAgent, timeoutMs) }
        if (version.exceptionOrNull() is CancellationException) throw version.exceptionOrNull()!!
        val info = runCatching { fetchDiscover(cfg, userAgent, timeoutMs) }.getOrNull()
        val friendly = info?.friendlyName.orEmpty()
        if (version.isFailure && !DispatcharrUrls.looksLikeDispatcharr(friendly)) return null
        return DiscoveredDispatcharr(
            baseUrl = baseUrl,
            friendlyName = friendly.ifBlank { "Dispatcharr" },
            version = version.getOrNull().orEmpty(),
            tunerCount = info?.tunerCount,
        )
    }

    private fun get(url: String, userAgent: String, maxBytes: Long, timeoutMs: Long, json: Boolean): ByteArray {
        val parsed = url.toHttpUrlOrNull() ?: throw IOException("Invalid Dispatcharr URL")
        val host = parsed.host
        val lan = StreamUrlResolver.isPrivateLanHostString(host)
        val safeUa = StreamUrlResolver.sanitizeHeaderValue(userAgent).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val req = Request.Builder()
            .url(parsed)
            .header("User-Agent", safeUa)
            .header("Accept", if (json) "application/json" else "*/*")
            .tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(allowPrivateLan = lan, lanOnly = lan, rootOriginHost = host),
            )
            .build()
        val call = http.client.newCall(req)
        if (timeoutMs > 0L) call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        SyncRequests.register(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw DispatcharrHttpException(resp.code)
                val source = resp.body?.source() ?: throw IOException("Empty Dispatcharr response")
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16_384)
                var total = 0L
                while (true) {
                    SyncRequests.checkActive()
                    val n = source.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("Dispatcharr response exceeded $maxBytes byte limit")
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            SyncRequests.unregister(call)
        }
    }

    private fun isLanHost(cfg: DispatcharrConfig): Boolean {
        val host = cfg.baseUrl.toHttpUrlOrNull()?.host ?: return false
        return StreamUrlResolver.isSafeHostString(host) && StreamUrlResolver.isPrivateLanHostString(host)
    }

    companion object {
        const val MAX_PLAYLIST_BYTES: Int = 32 * 1024 * 1024
        private const val MAX_JSON_BYTES: Long = 1L * 1024L * 1024L
        private const val MAX_DISCOVERY_PROBES = 16

        internal fun mapNetworkError(e: Throwable): DispatcharrProbeError {
            // Requests Dialbird itself refused are not "unreachable": say why instead.
            if (CredentialTransportException.find(e) != null) return DispatcharrProbeError.HTTPS_REQUIRED
            if (PrivateLanResolutionBlocked.isIn(e)) return DispatcharrProbeError.LAN_ADDRESS_BLOCKED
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

        /** Distinct "http://host:port" probe targets (private-LAN only, port 9191 + explicit ports), at most 16. */
        internal fun buildDiscoveryTargets(rawHosts: Collection<String>): List<String> {
            val out = LinkedHashSet<String>()
            for (raw in rawHosts) {
                val (host, port) = HdHomeRunClient.parseAuthority(raw) ?: continue
                if (!StreamUrlResolver.isSafeHostString(host) || !StreamUrlResolver.isPrivateLanHostString(host)) continue
                val ports = LinkedHashSet<Int>().apply {
                    add(DispatcharrUrls.DEFAULT_PORT)
                    if (port != null) add(port)
                }
                for (p in ports) {
                    val base = "http://${HdHomeRunClient.formatAuthority(host.lowercase(Locale.US), p)}"
                    val norm = DispatcharrUrls.normalizeBaseUrl(base)?.baseUrl ?: continue
                    out.add(norm)
                    if (out.size >= MAX_DISCOVERY_PROBES) return out.toList()
                }
            }
            return out.toList()
        }
    }
}
