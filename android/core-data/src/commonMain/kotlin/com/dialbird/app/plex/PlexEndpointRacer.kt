package com.dialbird.app.plex

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class ResolvedPlexSmbTarget(
    val host: String,
    val share: String,
    val relativePath: String,
    val plexSmbUri: String,
)

/**
 * Staggered endpoint race. A fast LAN response never sends a remote probe.
 * 1. `LAN_HTTP` (800 ms) -> optional 500 ms SMB probe upgrade to `LAN_SMB` (`plexsmb://share/relPath`)
 * 2. `TAILSCALE` (1,500 ms)
 * 3. `WAN` (`*.plex.direct`, 3,000 ms)
 */
class PlexEndpointRacer(
    private val identityProbe: suspend (baseUrl: String, token: String, timeoutMs: Long) -> PlexEndpointProbeResult?,
    private val smbProbe: suspend (host: String, share: String, relPath: String) -> Boolean = { _, _, _ -> false },
) {
    constructor(
        plexClient: PlexClient,
        smbProbe: suspend (host: String, share: String, relPath: String) -> Boolean = { _, _, _ -> false },
    ) : this(
        identityProbe = { baseUrl, token, timeoutMs ->
            try {
                plexClient.probeIdentity(baseUrl = baseUrl, token = token, timeoutMs = timeoutMs)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                null
            }
        },
        smbProbe = smbProbe,
    )

    suspend fun raceBestEndpoint(
        config: PlexConfig,
        token: String = config.effectiveTokenForUser(),
        sampleServerFilePath: String? = null,
    ): PlexEndpointProbeResult? {
        val expectedMachineId = config.serverMachineId.trim()
        val candidates = listOf(
            Triple(config.lanBaseUrls, PlexRouteTier.LAN_HTTP, LAN_HTTP_TIMEOUT_MS),
            Triple(config.tailscaleBaseUrls, PlexRouteTier.TAILSCALE, TAILSCALE_TIMEOUT_MS),
            Triple(config.wanBaseUrls, PlexRouteTier.WAN, WAN_TIMEOUT_MS),
        ).filter { (urls) -> urls.any { it.isNotBlank() } }
        if (candidates.isEmpty()) return null
        val fastest = coroutineScope {
            val result = CompletableDeferred<PlexEndpointProbeResult?>()
            val remaining = atomic(candidates.size)
            val jobs = candidates.mapIndexed { index, (urls, tier, deadline) ->
                launch {
                    delay(index * 200L)
                    val match = raceTier(urls, tier, deadline, expectedMachineId, token)
                    if (match != null) result.complete(match)
                    else if (remaining.decrementAndGet() == 0) result.complete(null)
                }
            }
            try { result.await() } finally { jobs.forEach { it.cancel() } }
        } ?: return null
        return if (fastest.tier == PlexRouteTier.LAN_HTTP) {
            maybeUpgradeToSmb(config, fastest, sampleServerFilePath)
        } else fastest
    }

    private suspend fun maybeUpgradeToSmb(
        config: PlexConfig,
        lanWinner: PlexEndpointProbeResult,
        sampleServerFilePath: String?,
    ): PlexEndpointProbeResult {
        if (!config.allowSmbDirectPath || sampleServerFilePath.isNullOrBlank()) return lanWinner
        val target = resolveSmbTarget(config = config, baseUrl = lanWinner.baseUrl, serverFilePath = sampleServerFilePath)
            ?: return lanWinner
        val reachable = withTimeoutOrNull(SMB_PROBE_TIMEOUT_MS) {
            try {
                smbProbe(target.host, target.share, target.relativePath)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                false
            }
        } == true
        if (!reachable) return lanWinner
        return lanWinner.copy(
            tier = PlexRouteTier.LAN_SMB,
            smbPath = target.plexSmbUri,
            smbShare = target.share,
            smbRelativePath = target.relativePath,
        )
    }

    private suspend fun raceTier(
        urls: List<String>,
        tier: PlexRouteTier,
        timeoutMs: Long,
        expectedMachineId: String,
        token: String,
    ): PlexEndpointProbeResult? {
        val cleanUrls = urls.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
        if (cleanUrls.isEmpty()) return null
        return withTimeoutOrNull(timeoutMs) {
            coroutineScope {
                val winner = CompletableDeferred<PlexEndpointProbeResult?>()
                val remaining = atomic(cleanUrls.size)
                val jobs = cleanUrls.map { url ->
                    launch {
                        val res = try {
                            identityProbe(url, token, timeoutMs)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            null
                        }
                        val valid = res?.takeIf {
                            expectedMachineId.isBlank() ||
                                it.machineIdentifier.equals(expectedMachineId, ignoreCase = true)
                        }?.copy(baseUrl = url, tier = tier)
                        if (valid != null) {
                            winner.complete(valid)
                        } else if (remaining.decrementAndGet() == 0) {
                            winner.complete(null)
                        }
                    }
                }
                val chosen = winner.await()
                jobs.forEach { it.cancel() }
                chosen
            }
        }
    }

    companion object {
        const val LAN_HTTP_TIMEOUT_MS = 800L
        const val TAILSCALE_TIMEOUT_MS = 1_500L
        const val WAN_TIMEOUT_MS = 3_000L
        const val SMB_PROBE_TIMEOUT_MS = 500L

        fun resolveSmbTarget(
            config: PlexConfig,
            baseUrl: String,
            serverFilePath: String,
        ): ResolvedPlexSmbTarget? {
            if (!config.allowSmbDirectPath || config.smbPathMappings.isEmpty()) return null
            val rawHost = config.smbHostOverride.trim().ifBlank {
                val parsedHost = baseUrl.trim().toParsedHttpUrlOrNull()?.host.orEmpty()
                val plexDirectIp = LanHostAddressPolicy.parsePlexDirectIpBytes(parsedHost)
                if (plexDirectIp != null && plexDirectIp.size == 4) {
                    plexDirectIp.joinToString(".") { (it.toInt() and 0xFF).toString() }
                } else {
                    parsedHost
                }
            }
            if (rawHost.isEmpty() || !LanHostAddressPolicy.isAllowedLanHostString(rawHost)) return null

            val normFile = normalizePath(serverFilePath)
            if (normFile.isEmpty()) return null
            val bestMapping = config.smbPathMappings
                .mapNotNull { m ->
                    val prefix = normalizePath(m.serverPathPrefix).trimEnd('/')
                    val share = m.smbShare.trim().trim('/', '\\')
                    if (prefix.isEmpty() || share.isEmpty()) return@mapNotNull null
                    val matches = normFile == prefix || normFile.startsWith("$prefix/")
                    if (!matches) null else (m to prefix)
                }
                .maxByOrNull { (_, prefix) -> prefix.length }
                ?: return null

            val (mapping, prefix) = bestMapping
            val suffix = normFile.removePrefix(prefix).trimStart('/')
            val subdir = normalizePath(mapping.smbSubdir).trim('/')
            val relParts = listOf(subdir, suffix)
                .filter { it.isNotEmpty() }
                .joinToString("/")
                .split('/')
                .filter { it.isNotEmpty() }
            if (relParts.isEmpty() || relParts.any { it == "." || it == ".." }) return null
            val relPath = relParts.joinToString("/")
            val cleanShare = mapping.smbShare.trim().trim('/', '\\')
            return ResolvedPlexSmbTarget(
                host = rawHost,
                share = cleanShare,
                relativePath = relPath,
                plexSmbUri = "plexsmb://$cleanShare/$relPath",
            )
        }

        private fun normalizePath(raw: String): String =
            raw.trim().replace('\\', '/').replace(Regex("/+"), "/")
    }
}
