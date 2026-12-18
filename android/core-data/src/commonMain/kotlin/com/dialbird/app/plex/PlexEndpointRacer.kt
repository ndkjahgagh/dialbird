package com.dialbird.app.plex

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
        val lanUrls = config.lanBaseUrls.filter { it.isNotBlank() }
        val tsUrls = config.tailscaleBaseUrls.filter { it.isNotBlank() }
        val wanUrls = config.wanBaseUrls.filter { it.isNotBlank() }
        if (lanUrls.isEmpty() && tsUrls.isEmpty() && wanUrls.isEmpty()) return null
        val fastest = coroutineScope {
            val result = CompletableDeferred<PlexEndpointProbeResult?>()
            val lanDeferred = if (lanUrls.isNotEmpty()) {
                async { raceTier(lanUrls, PlexRouteTier.LAN_HTTP, LAN_HTTP_TIMEOUT_MS, expectedMachineId, token) }
            } else {
                null
            }
            val tsDeferred = if (tsUrls.isNotEmpty()) {
                async {
                    if (lanDeferred != null) delay(200L)
                    raceTier(tsUrls, PlexRouteTier.TAILSCALE, TAILSCALE_TIMEOUT_MS, expectedMachineId, token)
                }
            } else {
                null
            }
            val wanDeferred = if (wanUrls.isNotEmpty()) {
                async {
                    val staggerMs = (if (lanDeferred != null) 200L else 0L) + (if (tsDeferred != null) 200L else 0L)
                    if (staggerMs > 0L) delay(staggerMs)
                    raceTier(wanUrls, PlexRouteTier.WAN, WAN_TIMEOUT_MS, expectedMachineId, token)
                }
            } else {
                null
            }
            val activeDeferreds = listOfNotNull(lanDeferred, tsDeferred, wanDeferred)
            val remaining = atomic(activeDeferreds.size)
            val watchers = buildList {
                lanDeferred?.let { lan ->
                    add(
                        launch {
                            val match = lan.await()
                            if (match != null) result.complete(match)
                            else if (remaining.decrementAndGet() == 0) result.complete(null)
                        },
                    )
                }
                tsDeferred?.let { ts ->
                    add(
                        launch {
                            val match = ts.await()
                            if (match != null) {
                                // Prioritize LAN whenever LAN completes within its 800ms window.
                                val lanWinner = lanDeferred?.await()
                                result.complete(lanWinner ?: match)
                            } else if (remaining.decrementAndGet() == 0) {
                                result.complete(null)
                            }
                        },
                    )
                }
                wanDeferred?.let { wan ->
                    add(
                        launch {
                            val match = wan.await()
                            if (match != null) {
                                // Prioritize LAN over WAN whenever LAN completes within its 800ms window.
                                val lanWinner = lanDeferred?.await()
                                if (lanWinner != null) {
                                    result.complete(lanWinner)
                                } else {
                                    val tsAlreadyWon = tsDeferred?.takeIf { it.isCompleted }?.let {
                                        runCatching { it.getCompleted() }.getOrNull()
                                    }
                                    result.complete(tsAlreadyWon ?: match)
                                }
                            } else if (remaining.decrementAndGet() == 0) {
                                result.complete(null)
                            }
                        },
                    )
                }
            }
            try {
                result.await()
            } finally {
                watchers.forEach { it.cancel() }
                activeDeferreds.forEach { it.cancel() }
            }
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
                            // M01: Never send live X-Plex-Token on unverified /identity probes.
                            identityProbe(url, "", timeoutMs)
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
                    val share = SmbRecordingStorage.sanitizeShareName(m.smbShare)
                        ?.takeIf { s -> s.none { it.isWhitespace() } }
                        ?: return@mapNotNull null
                    if (prefix.isEmpty()) return@mapNotNull null
                    val ignoreCase = isWindowsDrivePath(prefix)
                    val matches = normFile.equals(prefix, ignoreCase = ignoreCase) ||
                        normFile.startsWith("$prefix/", ignoreCase = ignoreCase)
                    if (!matches) null else Triple(m, prefix, share)
                }
                .maxByOrNull { (_, prefix, _) -> prefix.length }
                ?: return null

            val (mapping, prefix, cleanShare) = bestMapping
            val suffix = normFile.substring(prefix.length).trimStart('/')
            val subdir = normalizePath(mapping.smbSubdir).trim('/')
            val relParts = listOf(subdir, suffix)
                .filter { it.isNotEmpty() }
                .joinToString("/")
                .split('/')
                .filter { it.isNotEmpty() }
            if (relParts.isEmpty() || relParts.any { it == "." || it == ".." }) return null
            val relPath = relParts.joinToString("/")
            val encodedShare = encodePlexSmbSegment(cleanShare)
            val encodedRelPath = relParts.joinToString("/") { encodePlexSmbSegment(it) }
            return ResolvedPlexSmbTarget(
                host = rawHost,
                share = cleanShare,
                relativePath = relPath,
                plexSmbUri = "plexsmb://$encodedShare/$encodedRelPath",
            )
        }

        /** M101: Percent-encodes SMB URI segments so `#`, `?`, `%`, and spaces round-trip cleanly. */
        internal fun encodePlexSmbSegment(raw: String): String {
            val bytes = raw.encodeToByteArray()
            val sb = StringBuilder(bytes.size)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val unreserved = (c in 'A'.code..'Z'.code) ||
                    (c in 'a'.code..'z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code
                if (unreserved) {
                    sb.append(c.toChar())
                } else {
                    sb.append('%')
                    sb.append(HEX_DIGITS[c ushr 4])
                    sb.append(HEX_DIGITS[c and 0x0F])
                }
            }
            return sb.toString()
        }

        private const val HEX_DIGITS = "0123456789ABCDEF"

        private fun isWindowsDrivePath(normalizedPath: String): Boolean =
            normalizedPath.length >= 2 && normalizedPath[0].isLetter() && normalizedPath[1] == ':'

        private fun normalizePath(raw: String): String =
            raw.trim().replace('\\', '/').replace(Regex("/+"), "/")
    }
}
