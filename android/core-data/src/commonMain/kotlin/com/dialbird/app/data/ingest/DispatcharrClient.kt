package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.Buffer
import okio.IOException

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class DispatcharrClientBase()

internal expect fun platformClassifyDispatcharrNetworkError(e: Throwable): DispatcharrProbeError

internal expect suspend fun discoverHdhrResponderHostsAsync(timeoutMs: Long): List<String>

/**
 * Minimal Dispatcharr HTTP client: version, HDHR discover (TunerCount), M3U output, connection probe and
 * best-effort LAN discovery. Every request is tagged with an [IptvHttpClient.OriginZonePolicy] derived from
 * the configured Dispatcharr host (LAN-only for a private-LAN server, public-only otherwise).
 */
class DispatcharrClient(internal val http: IptvHttpClient = IptvHttpClient()) : DispatcharrClientBase() {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    /** Thrown when the version endpoint answers 2xx but not with Dispatcharr's version JSON. */
    private class NotDispatcharrException : IOException("Not a Dispatcharr version response")

    suspend fun fetchVersionAsync(cfg: DispatcharrConfig, userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT): String =
        fetchVersionAsync(cfg, userAgent, timeoutMs = 0L)

    private suspend fun fetchVersionAsync(cfg: DispatcharrConfig, userAgent: String, timeoutMs: Long): String {
        val body = getAsync(DispatcharrUrls.versionUrl(cfg), userAgent, MAX_JSON_BYTES, timeoutMs, json = true).decodeToString()
        val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw NotDispatcharrException()
        val v = obj["version"] as? JsonPrimitive ?: throw NotDispatcharrException()
        if (!v.isString) throw NotDispatcharrException()
        val clean = v.content.trim().take(64)
        if (clean.isEmpty()) throw NotDispatcharrException()
        return clean
    }

    suspend fun fetchDiscoverAsync(cfg: DispatcharrConfig, userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT): HdHomeRunDiscoverInfo =
        fetchDiscoverAsync(cfg, userAgent, timeoutMs = 0L)

    private suspend fun fetchDiscoverAsync(cfg: DispatcharrConfig, userAgent: String, timeoutMs: Long): HdHomeRunDiscoverInfo {
        val body = getAsync(DispatcharrUrls.discoverUrl(cfg), userAgent, MAX_JSON_BYTES, timeoutMs, json = true).decodeToString()
        return runCatching { json.decodeFromString<HdHomeRunDiscoverInfo>(body) }
            .getOrElse { throw IOException("Invalid Dispatcharr discover.json response", it) }
    }

    suspend fun fetchPlaylistBytesAsync(
        cfg: DispatcharrConfig,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        maxBytes: Int = MAX_PLAYLIST_BYTES,
    ): ByteArray = getAsync(DispatcharrUrls.playlistUrl(cfg), userAgent, maxBytes.toLong(), timeoutMs = 0L, json = false)

    /** Never throws (except [CancellationException]). */
    suspend fun probeAsync(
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
            fetchVersionAsync(cfg, userAgent)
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
            fetchDiscoverAsync(cfg, userAgent)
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
            fetchPlaylistBytesAsync(cfg, userAgent)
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
                source = Buffer().write(bytes),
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
            result.copy(
                error = if (parsed.getOrNull()?.validHeader == false) {
                    DispatcharrProbeError.NOT_DISPATCHARR
                } else {
                    DispatcharrProbeError.EMPTY_PLAYLIST
                },
            )
        } else {
            result.copy(ok = true)
        }
    }

    /**
     * UDP HDHR responders + [extraCandidateHosts] (bare hosts, optionally host:port) probed on port 9191 and any
     * explicit port; <=16 probes, [timeoutMs] each, private-LAN hosts only.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun discoverOnLanAsync(
        extraCandidateHosts: Collection<String>,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        timeoutMs: Long = 1_500L,
    ): List<DiscoveredDispatcharr> {
        val udpHosts = try {
            discoverHdhrResponderHostsAsync(1_200L)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            emptyList()
        }
        val targets = buildDiscoveryTargets(udpHosts + extraCandidateHosts)
        if (targets.isEmpty()) return emptyList()
        val perCall = timeoutMs.coerceIn(300L, 5_000L)
        val found = withContext(Dispatchers.IO.limitedParallelism(4)) {
            coroutineScope {
                targets.map { base ->
                    async {
                        try {
                            probeDiscoveryTargetAsync(base, userAgent, perCall)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Exception) {
                            null
                        }
                    }
                }.awaitAll()
            }
        }
        return found.filterNotNull().distinctBy { it.baseUrl }
    }

    private suspend fun probeDiscoveryTargetAsync(baseUrl: String, userAgent: String, timeoutMs: Long): DiscoveredDispatcharr? {
        val cfg = DispatcharrConfig(baseUrl = baseUrl)
        val version = runCatching { fetchVersionAsync(cfg, userAgent, timeoutMs) }
        if (version.exceptionOrNull() is CancellationException) throw version.exceptionOrNull()!!
        val info = try {
            fetchDiscoverAsync(cfg, userAgent, timeoutMs)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }
        val friendly = info?.friendlyName.orEmpty()
        if (version.isFailure && !DispatcharrUrls.looksLikeDispatcharr(friendly)) return null
        return DiscoveredDispatcharr(
            baseUrl = baseUrl,
            friendlyName = friendly.ifBlank { "Dispatcharr" },
            version = version.getOrNull().orEmpty(),
            tunerCount = info?.tunerCount,
        )
    }

    private suspend fun getAsync(url: String, userAgent: String, maxBytes: Long, timeoutMs: Long, json: Boolean): ByteArray {
        val parsed = url.toParsedHttpUrlOrNull() ?: throw IOException("Invalid Dispatcharr URL")
        val host = parsed.host
        val lan = StreamUrlResolver.isPrivateLanHostString(host)
        val resp = http.executeRawAsync(
            HttpRequestSpec(
                url = parsed.toString(),
                method = "GET",
                headers = mapOf("Accept" to if (json) "application/json" else "*/*"),
                userAgent = userAgent,
                zonePolicy = IptvHttpClient.OriginZonePolicy(allowPrivateLan = lan, lanOnly = lan, rootOriginHost = host),
                callTimeoutMs = timeoutMs.takeIf { it > 0L },
                maxResponseBytes = maxBytes,
            ),
        )
        if (resp.code !in 200..299) throw DispatcharrHttpException(resp.code)
        return resp.bodyBytes
    }

    private fun isLanHost(cfg: DispatcharrConfig): Boolean {
        val host = cfg.baseUrl.toParsedHttpUrlOrNull()?.host ?: return false
        return StreamUrlResolver.isSafeHostString(host) && StreamUrlResolver.isPrivateLanHostString(host)
    }

    companion object {
        const val MAX_PLAYLIST_BYTES: Int = 32 * 1024 * 1024
        private const val MAX_JSON_BYTES: Long = 1L * 1024L * 1024L
        private const val MAX_DISCOVERY_PROBES = 16

        fun mapNetworkError(e: Throwable): DispatcharrProbeError {
            if (CredentialTransportException.find(e) != null) return DispatcharrProbeError.HTTPS_REQUIRED
            if (PrivateLanResolutionBlocked.isIn(e)) return DispatcharrProbeError.LAN_ADDRESS_BLOCKED
            return platformClassifyDispatcharrNetworkError(e)
        }

        /** Distinct "http://host:port" probe targets (private-LAN only, port 9191 + explicit ports), at most 16. */
        fun buildDiscoveryTargets(rawHosts: Collection<String>): List<String> {
            val out = LinkedHashSet<String>()
            for (raw in rawHosts) {
                val (host, port) = LanHostAddressPolicy.hdhomerunParseAuthority(raw) ?: continue
                if (!StreamUrlResolver.isSafeHostString(host) || !StreamUrlResolver.isPrivateLanHostString(host)) continue
                val ports = LinkedHashSet<Int>().apply {
                    add(DispatcharrUrls.DEFAULT_PORT)
                    if (port != null) add(port)
                }
                for (p in ports) {
                    val base = "http://${LanHostAddressPolicy.hdhomerunFormatAuthority(host.lowercase(), p)}"
                    val norm = DispatcharrUrls.normalizeBaseUrl(base)?.baseUrl ?: continue
                    out.add(norm)
                    if (out.size >= MAX_DISCOVERY_PROBES) return out.toList()
                }
            }
            return out.toList()
        }
    }
}
