package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.platformResolveSmbHostBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okio.IOException

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class HdHomeRunClientBase()

internal expect suspend fun platformDiscoverHdHomeRunIps(
    queryPacket: ByteArray,
    port: Int,
    timeoutMs: Long,
): List<String>

/**
 * Clean-room SiliconDust HDHomeRun LAN OTA tuner client (UDP port 65001 discovery + `/discover.json` + `/lineup.json`).
 * Strictly enforces private LAN-only hosts via [LanHostAddressPolicy] so public WAN SSRF is impossible.
 */
class HdHomeRunClient internal constructor(
    private val httpClient: IptvHttpClient,
    private val customJsonGet: (suspend (url: String, userAgent: String) -> String)?,
) : HdHomeRunClientBase() {
    constructor(httpClient: IptvHttpClient = IptvHttpClient()) : this(httpClient, null)

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    fun normalizeHost(raw: String): String = Companion.normalizeHost(raw)

    fun isValidLanHost(rawHost: String): Boolean = Companion.isValidLanHost(rawHost)

    fun normalizeBase(raw: String): String = Companion.normalizeBase(raw)

    fun isValidLanBase(raw: String): Boolean = Companion.isValidLanBase(raw)

    /**
     * [rawBase] is "host[:port][/path]" (e.g. a real tuner "192.168.1.40" or Dispatcharr's emulation
     * "192.168.1.50:9191/hdhr"); fetches http://{base}/discover.json.
     */
    suspend fun fetchDiscoverInfoAsync(
        rawBase: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): HdHomeRunDiscoverInfo = fetchDiscoverInfoInternal(
        rawBase = rawBase,
        userAgent = userAgent,
        connectTimeoutMs = 5_000L,
        readTimeoutMs = 10_000L,
        callTimeoutMs = 20_000L,
    )

    private suspend fun fetchDiscoverInfoInternal(
        rawBase: String,
        userAgent: String,
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        callTimeoutMs: Long,
    ): HdHomeRunDiscoverInfo {
        val base = normalizeBase(rawBase)
        if (base.isEmpty() || !isValidLanBase(base)) {
            throw IOException("HDHomeRun host must be a private LAN IP address or local hostname.")
        }
        val url = "http://$base/discover.json"
        val body = getJsonTextAsync(
            url = url,
            userAgent = userAgent,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            callTimeoutMs = callTimeoutMs,
        )
        return runCatching { json.decodeFromString<HdHomeRunDiscoverInfo>(body) }
            .getOrElse { throw IOException("Invalid HDHomeRun discover.json response", it) }
    }

    suspend fun fetchLineupAsync(
        rawBase: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): HdHomeRunLineupResult {
        val host = normalizeBase(rawBase)
        if (host.isEmpty() || !isValidLanBase(host)) {
            throw IOException("HDHomeRun host must be a private LAN IP address or local hostname.")
        }
        var discoverVerified = true
        val info = try {
            fetchDiscoverInfoAsync(host, userAgent)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            delay(250L)
            try {
                fetchDiscoverInfoAsync(host, userAgent)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                discoverVerified = false
                HdHomeRunDiscoverInfo(friendlyName = "HDHomeRun ($host)", baseUrl = "http://$host")
            }
        }
        val lineupUrl = resolveSafeLineupUrl(host, info.lineupUrl)
        val rawLineup = getJsonTextAsync(lineupUrl, userAgent)
        val entries = parseLineupJson(rawLineup)
        return mapLineupEntries(host, info, entries, discoverVerified = discoverVerified)
    }

    fun parseLineupJson(rawJson: String): List<HdHomeRunLineupEntry> =
        runCatching { json.decodeFromString<List<HdHomeRunLineupEntry>>(rawJson) }
            .getOrElse { throw IOException("Invalid HDHomeRun lineup.json response", it) }

    fun mapLineupEntries(
        host: String,
        info: HdHomeRunDiscoverInfo,
        entries: List<HdHomeRunLineupEntry>,
        discoverVerified: Boolean = true,
        resolvedHostIps: List<ByteArray>? = null,
    ): HdHomeRunLineupResult {
        val normalizedBase = normalizeBase(host)
        val expectedHost = parseAuthority(normalizedBase.ifEmpty { host })?.let { (h, _) ->
            "http://${formatAuthority(h, null)}".toParsedHttpUrlOrNull()?.host?.lowercase()
        }.orEmpty()
        val expectedIsIpLiteral = expectedHost.isNotEmpty() &&
            (DialbirdIpUtils.parseFlexibleIpv4Literal(expectedHost) != null ||
                DialbirdIpUtils.parseIpv6Literal(expectedHost) != null)
        val allowedResolvedIps: List<ByteArray> = if (
            expectedHost.isNotEmpty() &&
            !expectedIsIpLiteral &&
            LanHostAddressPolicy.isSafeHostString(expectedHost)
        ) {
            val rawResolved = resolvedHostIps ?: platformResolveSmbHostBytes(expectedHost)
            if (!rawResolved.isNullOrEmpty() && rawResolved.all(DialbirdIpUtils::isAllowedLanAddressBytes)) {
                rawResolved
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        val candidates = ArrayList<MappedChannelCandidate>(entries.size)
        var skippedDrm = 0
        if (expectedHost.isNotEmpty() && LanHostAddressPolicy.isSafeHostString(expectedHost)) {
            for ((idx, entry) in entries.withIndex()) {
                if (entry.drm != 0) {
                    skippedDrm++
                    continue
                }
                val streamUrl = entry.url.trim()
                val parsedUrl = streamUrl.toParsedHttpUrlOrNull() ?: continue
                if (!parsedUrl.scheme.equals("http", ignoreCase = true) &&
                    !parsedUrl.scheme.equals("https", ignoreCase = true)
                ) {
                    continue
                }
                if (parsedUrl.encodedUsername.isNotEmpty() || parsedUrl.encodedPassword.isNotEmpty()) {
                    continue
                }
                val streamHost = parsedUrl.host.lowercase()
                val streamHostMatchesExpected = streamHost == expectedHost || (
                    allowedResolvedIps.isNotEmpty() &&
                        (DialbirdIpUtils.parseFlexibleIpv4Literal(streamHost)
                            ?: DialbirdIpUtils.parseIpv6Literal(streamHost))?.let { ipBytes ->
                            allowedResolvedIps.any { it.contentEquals(ipBytes) }
                        } == true
                    )
                if (!LanHostAddressPolicy.isSafeHostString(streamHost) ||
                    !streamHostMatchesExpected ||
                    !SmbRecordingStorage.isAllowedLanSmbHost(streamHost)
                ) {
                    continue
                }
                val guideNum = entry.guideNumber.trim()
                val guideName = entry.guideName.trim()
                val title = buildString {
                    if (guideNum.isNotEmpty()) append(guideNum).append(' ')
                    append(guideName.ifBlank { "OTA Channel ${idx + 1}" })
                    if (entry.hd != 0 && !guideName.contains("HD", ignoreCase = true)) {
                        append(" HD")
                    }
                }.trim()
                val majorNum = guideNum.substringBefore('.').toIntOrNull()
                val devKey = info.deviceId.trim().lowercase()
                val gnKey = guideNum.lowercase()
                val idKey = when {
                    devKey.isNotEmpty() && gnKey.isNotEmpty() -> "hdhr:$devKey:$gnKey"
                    gnKey.isNotEmpty() -> "hdhr:guide:$gnKey"
                    else -> ""
                }
                candidates.add(
                    MappedChannelCandidate(
                        streamRef = streamUrl,
                        tvgId = if (guideNum.isNotEmpty()) "hdhr.${guideNum.lowercase()}" else "",
                        tvgName = guideName.ifBlank { title },
                        title = title,
                        rawGroup = OTA_GROUP_NAME,
                        channelNumber = majorNum,
                        logoUrl = "",
                        sortOrder = idx,
                        identityKey = idKey,
                    ),
                )
            }
        }
        val clampedTuners = info.tunerCount.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
        return HdHomeRunLineupResult(
            info = info.copy(tunerCount = clampedTuners),
            candidates = candidates,
            skippedDrmCount = skippedDrm,
            discoverVerified = discoverVerified,
        )
    }

    suspend fun discoverLanTunersAsync(timeoutMs: Long = 1_500L): List<DiscoveredHdHomeRunTuner> {
        val respondingIps = platformDiscoverHdHomeRunIps(
            queryPacket = buildDiscoveryRequestPacket(),
            port = HDHR_DISCOVERY_PORT,
            timeoutMs = timeoutMs.coerceIn(400L, 3_500L),
        ).asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .take(MAX_DISCOVERY_PROBES)
            .toList()
        if (respondingIps.isEmpty()) return emptyList()
        val semaphore = Semaphore(DISCOVERY_PROBE_CONCURRENCY)
        return coroutineScope {
            respondingIps.map { ip ->
                async {
                    semaphore.withPermit {
                        withTimeoutOrNull(DISCOVERY_PROBE_TIMEOUT_MS) {
                            try {
                                val info = fetchDiscoverInfoInternal(
                                    rawBase = ip,
                                    userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                                    connectTimeoutMs = 1_500L,
                                    readTimeoutMs = 2_000L,
                                    callTimeoutMs = DISCOVERY_PROBE_TIMEOUT_MS,
                                )
                                DiscoveredHdHomeRunTuner(
                                    host = ip,
                                    friendlyName = info.friendlyName.ifBlank { "HDHomeRun ($ip)" },
                                    modelNumber = info.modelNumber,
                                    deviceId = info.deviceId,
                                    tunerCount = info.tunerCount.coerceIn(1, ProviderQuota.DEVICE_LIMIT),
                                    looksLikeDispatcharr = DispatcharrUrls.looksLikeDispatcharr(info.friendlyName),
                                    baseUrl = info.baseUrl.trim().take(512),
                                )
                            } catch (c: CancellationException) {
                                throw c
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    /** Accepts the device's LineupURL only on the same host AND port as [base]; else http://{base}/lineup.json. */
    fun resolveSafeLineupUrl(base: String, rawLineupUrl: String): String {
        val normalizedBase = normalizeBase(base)
        val candidate = rawLineupUrl.trim()
        val parsed = candidate.toParsedHttpUrlOrNull()
        val baseAuthority = parseAuthority(normalizedBase)
        val baseHost = baseAuthority?.let { (h, _) ->
            "http://${formatAuthority(h, null)}".toParsedHttpUrlOrNull()?.host
        }
        if (parsed != null && baseAuthority != null && baseHost != null &&
            (parsed.scheme.equals("http", ignoreCase = true) || parsed.scheme.equals("https", ignoreCase = true)) &&
            isValidLanHost(parsed.host) &&
            parsed.host.equals(baseHost, ignoreCase = true) &&
            parsed.port == (baseAuthority.second ?: 80)
        ) {
            return candidate
        }
        return "http://$normalizedBase/lineup.json"
    }

    private suspend fun getJsonTextAsync(
        url: String,
        userAgent: String,
        connectTimeoutMs: Long = 5_000L,
        readTimeoutMs: Long = 10_000L,
        callTimeoutMs: Long = 20_000L,
    ): String {
        customJsonGet?.let { return it(url, userAgent) }
        val rootHost = url.toParsedHttpUrlOrNull()?.host
        val resp = httpClient.executeRawAsync(
            HttpRequestSpec(
                url = url,
                method = "GET",
                headers = mapOf("Accept" to "application/json"),
                userAgent = userAgent,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = true,
                    lanOnly = true,
                    rootOriginHost = rootHost,
                ),
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
                callTimeoutMs = callTimeoutMs,
                maxResponseBytes = MAX_JSON_BYTES,
            ),
        )
        if (resp.code !in 200..299) {
            throw IOException("HDHomeRun returned HTTP ${resp.code}")
        }
        if (resp.bodyBytes.isEmpty()) {
            throw IOException("Empty HDHomeRun response")
        }
        return resp.bodyText
    }

    companion object {
        const val HDHR_DISCOVERY_PORT = 65001
        const val OTA_GROUP_NAME = "OTA Antenna (HDHomeRun)"
        internal const val MAX_JSON_BYTES = 4L * 1024L * 1024L
        internal const val MAX_DISCOVERY_PROBES = 16
        internal const val DISCOVERY_PROBE_CONCURRENCY = 4
        internal const val DISCOVERY_PROBE_TIMEOUT_MS = 2_500L

        fun parseAuthority(raw: String): Pair<String, Int?>? =
            LanHostAddressPolicy.hdhomerunParseAuthority(raw)

        fun formatAuthority(host: String, port: Int?): String =
            LanHostAddressPolicy.hdhomerunFormatAuthority(host, port)

        fun normalizeHost(raw: String): String =
            LanHostAddressPolicy.hdhomerunNormalizeHost(raw)

        fun isValidLanHost(rawHost: String): Boolean =
            LanHostAddressPolicy.hdhomerunIsValidLanHost(rawHost)

        /**
         * Normalizes an HDHomeRun base "host[:port][/path]" (scheme optional, query/fragment dropped, trailing '/'
         * and a trailing discover.json / lineup.json stripped; path chars [A-Za-z0-9._~%-/] only, no "."/".."
         * segments). Returns "" if invalid. "http://192.168.1.50:9191/hdhr/" -> "192.168.1.50:9191/hdhr".
         */
        fun normalizeBase(raw: String): String =
            LanHostAddressPolicy.hdhomerunNormalizeBase(raw)

        /** [isValidLanHost] of the base's authority and a valid path (see [normalizeBase]). */
        fun isValidLanBase(raw: String): Boolean =
            LanHostAddressPolicy.hdhomerunIsValidLanBase(raw)

        /** Builds standard SiliconDust HDHomeRun UDP discovery request frame (type 0x0002 + CRC32). */
        fun buildDiscoveryRequestPacket(): ByteArray {
            // Header (4 bytes): type=0x0002, payload_len=0x000C
            // Payload (12 bytes):
            //   Tag 0x01 (device type), len 4, value 0x00000001 (tuner)
            //   Tag 0x02 (device id), len 4, value 0xFFFFFFFF (wildcard)
            val body = byteArrayOf(
                0x00, 0x02, 0x00, 0x0C,
                0x01, 0x04, 0x00, 0x00, 0x00, 0x01,
                0x02, 0x04, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            )
            val crc = Crc32Util.computeUnsigned(body)
            val out = ByteArray(body.size + 4)
            body.copyInto(out)
            // HDHomeRun protocol appends IEEE CRC32 in little-endian byte order
            out[body.size] = (crc and 0xFF).toByte()
            out[body.size + 1] = ((crc ushr 8) and 0xFF).toByte()
            out[body.size + 2] = ((crc ushr 16) and 0xFF).toByte()
            out[body.size + 3] = ((crc ushr 24) and 0xFF).toByte()
            return out
        }

        fun isDiscoveryReplyPacket(data: ByteArray, length: Int): Boolean {
            if (length < 8 || length > data.size) return false
            val type = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
            if (type != 0x0003) return false
            val payloadLen = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
            val bodyLen = 4 + payloadLen
            if (bodyLen + 4 > length) return false
            val expectedCrc = (data[bodyLen].toLong() and 0xFFL) or
                ((data[bodyLen + 1].toLong() and 0xFFL) shl 8) or
                ((data[bodyLen + 2].toLong() and 0xFFL) shl 16) or
                ((data[bodyLen + 3].toLong() and 0xFFL) shl 24)
            return Crc32Util.computeUnsigned(data, 0, bodyLen) == expectedCrc
        }
    }
}
