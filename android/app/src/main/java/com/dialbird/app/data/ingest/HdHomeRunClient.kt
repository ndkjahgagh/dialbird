package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

@Serializable
data class HdHomeRunDiscoverInfo(
    @SerialName("FriendlyName") val friendlyName: String = "HDHomeRun",
    @SerialName("ModelNumber") val modelNumber: String = "",
    @SerialName("FirmwareVersion") val firmwareVersion: String = "",
    @SerialName("DeviceID") val deviceId: String = "",
    @SerialName("TunerCount") val tunerCount: Int = 2,
    @SerialName("BaseURL") val baseUrl: String = "",
    @SerialName("LineupURL") val lineupUrl: String = "",
)

@Serializable
data class HdHomeRunLineupEntry(
    @SerialName("GuideNumber") val guideNumber: String = "",
    @SerialName("GuideName") val guideName: String = "",
    @SerialName("URL") val url: String = "",
    @SerialName("HD") val hd: Int = 0,
    @SerialName("Favorite") val favorite: Int = 0,
    @SerialName("DRM") val drm: Int = 0,
)

data class DiscoveredHdHomeRunTuner(
    val host: String,
    val friendlyName: String,
    val modelNumber: String,
    val deviceId: String,
    val tunerCount: Int,
    /** True when the discover.json FriendlyName identifies a Dispatcharr HDHomeRun emulation. */
    val looksLikeDispatcharr: Boolean = false,
    /** discover.json BaseURL as reported by the device (informational only). */
    val baseUrl: String = "",
)

data class HdHomeRunLineupResult(
    val info: HdHomeRunDiscoverInfo,
    val candidates: List<MappedChannelCandidate>,
    val skippedDrmCount: Int,
)

/**
 * Clean-room SiliconDust HDHomeRun LAN OTA tuner client (UDP port 65001 discovery + `/discover.json` + `/lineup.json`).
 * Strictly enforces private LAN-only hosts via [SmbRecordingStorage.isAllowedLanSmbHost] so public WAN SSRF is impossible.
 */
class HdHomeRunClient(
    baseClient: OkHttpClient = IptvHttpClient.sharedBaseClient,
) {
    private val okHttpClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    fun normalizeHost(raw: String): String = Companion.normalizeHost(raw)

    fun isValidLanHost(rawHost: String): Boolean = Companion.isValidLanHost(rawHost)

    fun normalizeBase(raw: String): String = Companion.normalizeBase(raw)

    fun isValidLanBase(raw: String): Boolean = Companion.isValidLanBase(raw)

    /**
     * [rawBase] is "host[:port][/path]" (e.g. a real tuner "192.168.1.40" or Dispatcharr's emulation
     * "192.168.1.50:9191/hdhr"); fetches http://{base}/discover.json.
     */
    fun fetchDiscoverInfo(rawBase: String, userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT): HdHomeRunDiscoverInfo {
        val base = normalizeBase(rawBase)
        if (base.isEmpty() || !isValidLanBase(base)) {
            throw IOException("HDHomeRun host must be a private LAN IP address or local hostname.")
        }
        val url = "http://$base/discover.json"
        val body = getJsonText(url, userAgent)
        return runCatching { json.decodeFromString<HdHomeRunDiscoverInfo>(body) }
            .getOrElse { throw IOException("Invalid HDHomeRun discover.json response", it) }
    }

    fun fetchLineup(
        rawBase: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): HdHomeRunLineupResult {
        val host = normalizeBase(rawBase)
        if (host.isEmpty() || !isValidLanBase(host)) {
            throw IOException("HDHomeRun host must be a private LAN IP address or local hostname.")
        }
        val info = try {
            fetchDiscoverInfo(host, userAgent)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Exception) {
            HdHomeRunDiscoverInfo(friendlyName = "HDHomeRun ($host)", baseUrl = "http://$host")
        }
        val lineupUrl = resolveSafeLineupUrl(host, info.lineupUrl)
        val rawLineup = getJsonText(lineupUrl, userAgent)
        val entries = parseLineupJson(rawLineup)
        return mapLineupEntries(host, info, entries)
    }

    internal fun parseLineupJson(rawJson: String): List<HdHomeRunLineupEntry> =
        runCatching { json.decodeFromString<List<HdHomeRunLineupEntry>>(rawJson) }
            .getOrElse { throw IOException("Invalid HDHomeRun lineup.json response", it) }

    internal fun mapLineupEntries(
        host: String,
        info: HdHomeRunDiscoverInfo,
        entries: List<HdHomeRunLineupEntry>,
    ): HdHomeRunLineupResult {
        val expectedHost = parseAuthority(host)?.let { (h, _) ->
            "http://${formatAuthority(h, null)}".toHttpUrlOrNull()?.host?.lowercase(Locale.US)
        }.orEmpty()
        val candidates = ArrayList<MappedChannelCandidate>(entries.size)
        var skippedDrm = 0
        for ((idx, entry) in entries.withIndex()) {
            if (entry.drm != 0) {
                skippedDrm++
                continue
            }
            val streamUrl = entry.url.trim()
            val parsedUrl = streamUrl.toHttpUrlOrNull() ?: continue
            if (!parsedUrl.scheme.equals("http", ignoreCase = true) && !parsedUrl.scheme.equals("https", ignoreCase = true)) {
                continue
            }
            val streamHost = parsedUrl.host.lowercase(Locale.US)
            if (streamHost != expectedHost && !SmbRecordingStorage.isAllowedLanSmbHost(streamHost)) {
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
            val devKey = info.deviceId.trim().lowercase(Locale.US)
            val gnKey = guideNum.lowercase(Locale.US)
            val idKey = when {
                devKey.isNotEmpty() && gnKey.isNotEmpty() -> "hdhr:$devKey:$gnKey"
                gnKey.isNotEmpty() -> "hdhr:guide:$gnKey"
                else -> ""
            }
            candidates.add(
                MappedChannelCandidate(
                    streamRef = streamUrl,
                    tvgId = if (guideNum.isNotEmpty()) "hdhr.${guideNum.lowercase(Locale.US)}" else "",
                    tvgName = guideName.ifBlank { title },
                    title = title,
                    rawGroup = OTA_GROUP_NAME,
                    channelNumber = majorNum,
                    logoUrl = "",
                    sortOrder = idx,
                    identityKey = idKey,
                )
            )
        }
        val clampedTuners = info.tunerCount.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
        return HdHomeRunLineupResult(
            info = info.copy(tunerCount = clampedTuners),
            candidates = candidates,
            skippedDrmCount = skippedDrm,
        )
    }

    fun discoverLanTuners(timeoutMs: Long = 1_500L): List<DiscoveredHdHomeRunTuner> {
        val respondingIps = LinkedHashSet<String>()
        val packet = buildDiscoveryRequestPacket()
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return emptyList()
        socket.use { sock ->
            runCatching { sock.broadcast = true }
            sock.soTimeout = 300
            val targets = LinkedHashSet<InetAddress>()
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address) targets.add(bcast)
                    }
                }
            }
            for (dest in targets) {
                runCatching {
                    sock.send(DatagramPacket(packet, packet.size, dest, HDHR_DISCOVERY_PORT))
                }
            }
            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(400L, 3_500L)
            val recvBuf = ByteArray(1024)
            while (System.currentTimeMillis() < deadline) {
                val pkt = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                val addr = pkt.address ?: continue
                if (!SmbRecordingStorage.isAllowedLanInetAddress(addr)) continue
                if (pkt.length >= 8 && isDiscoveryReplyPacket(pkt.data, pkt.length)) {
                    addr.hostAddress?.let { respondingIps.add(it) }
                }
            }
        }
        return respondingIps.mapNotNull { ip ->
            runCatching {
                val info = fetchDiscoverInfo(ip)
                DiscoveredHdHomeRunTuner(
                    host = ip,
                    friendlyName = info.friendlyName.ifBlank { "HDHomeRun ($ip)" },
                    modelNumber = info.modelNumber,
                    deviceId = info.deviceId,
                    tunerCount = info.tunerCount.coerceIn(1, ProviderQuota.DEVICE_LIMIT),
                    looksLikeDispatcharr = DispatcharrUrls.looksLikeDispatcharr(info.friendlyName),
                    baseUrl = info.baseUrl.trim().take(512),
                )
            }.getOrNull()
        }
    }

    /** Accepts the device's LineupURL only on the same host AND port as [base]; else http://{base}/lineup.json. */
    internal fun resolveSafeLineupUrl(base: String, rawLineupUrl: String): String {
        val normalizedBase = normalizeBase(base)
        val candidate = rawLineupUrl.trim()
        val parsed = candidate.toHttpUrlOrNull()
        val baseAuthority = parseAuthority(normalizedBase)
        val baseHost = baseAuthority?.let { (h, _) -> "http://${formatAuthority(h, null)}".toHttpUrlOrNull()?.host }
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

    private fun getJsonText(url: String, userAgent: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "application/json")
            .tag(IptvHttpClient.OriginZonePolicy::class.java, IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, lanOnly = true))
            .build()
        val call = okHttpClient.newCall(req)
        SyncRequests.register(call)
        call.execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HDHomeRun returned HTTP ${resp.code}")
            }
            val src = resp.body?.source() ?: throw IOException("Empty HDHomeRun response")
            if (src.request(MAX_JSON_BYTES + 1L)) {
                throw IOException("HDHomeRun response exceeded size limit")
            }
            return src.readUtf8()
        }
    }

    companion object {
        const val HDHR_DISCOVERY_PORT = 65001
        const val OTA_GROUP_NAME = "OTA Antenna (HDHomeRun)"
        private const val MAX_JSON_BYTES = 4L * 1024L * 1024L
        private val SCHEME_PREFIX_RE = Regex("^https?://", RegexOption.IGNORE_CASE)

        fun parseAuthority(raw: String): Pair<String, Int?>? {
            var cleaned = raw.trim().replaceFirst(SCHEME_PREFIX_RE, "")
            cleaned = cleaned.substringBefore('/').substringBefore('?').substringBefore('#').trim()
            if (cleaned.isEmpty() || cleaned.any { it.isWhitespace() || it == '@' }) return null
            var host: String
            var port: Int? = null
            if (cleaned.startsWith("[")) {
                val close = cleaned.indexOf(']')
                if (close <= 1) return null
                host = cleaned.substring(1, close).trim()
                val rest = cleaned.substring(close + 1).trim()
                if (rest.isNotEmpty()) {
                    if (!rest.startsWith(":")) return null
                    port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                }
            } else {
                val firstColon = cleaned.indexOf(':')
                val lastColon = cleaned.lastIndexOf(':')
                if (firstColon >= 0 && firstColon == lastColon) {
                    host = cleaned.substring(0, firstColon).trim()
                    port = cleaned.substring(firstColon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                } else {
                    // Bare IPv6 literal (multiple colons) or host without port
                    host = cleaned
                }
            }
            val zoneIdx = host.indexOf('%')
            if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
            while (host.endsWith('.')) host = host.dropLast(1)
            if (host.isEmpty()) return null
            return host to port
        }

        fun formatAuthority(host: String, port: Int?): String {
            val clean = host.trim().removePrefix("[").removeSuffix("]")
            val bracketed = if (':' in clean) "[$clean]" else clean
            return if (port != null) "$bracketed:$port" else bracketed
        }

        fun normalizeHost(raw: String): String {
            val parsed = parseAuthority(raw) ?: return ""
            val canonical = "http://${formatAuthority(parsed.first, parsed.second)}".toHttpUrlOrNull()
            return if (canonical != null) {
                formatAuthority(canonical.host, parsed.second)
            } else {
                formatAuthority(parsed.first, parsed.second)
            }
        }

        fun isValidLanHost(rawHost: String): Boolean {
            val parsed = parseAuthority(rawHost) ?: return false
            val authority = normalizeHost(rawHost)
            if (authority.isEmpty()) return false
            if ("http://$authority/discover.json".toHttpUrlOrNull() == null) return false
            return SmbRecordingStorage.isAllowedLanSmbHost(authority) &&
                StreamUrlResolver.isSafeHostString(parsed.first)
        }

        private val BASE_PATH_RE = Regex("""^[A-Za-z0-9._~%\-/]+$""")
        private val DEVICE_DOC_RE = Regex("""^(?:discover|lineup)\.json$""", RegexOption.IGNORE_CASE)

        /**
         * Normalizes an HDHomeRun base "host[:port][/path]" (scheme optional, query/fragment dropped, trailing '/'
         * and a trailing discover.json / lineup.json stripped; path chars [A-Za-z0-9._~%-/] only, no "."/".."
         * segments). Returns "" if invalid. "http://192.168.1.50:9191/hdhr/" -> "192.168.1.50:9191/hdhr".
         */
        fun normalizeBase(raw: String): String {
            val noScheme = raw.trim().replaceFirst(SCHEME_PREFIX_RE, "")
            val cut = noScheme.substringBefore('?').substringBefore('#').trim()
            if (cut.isEmpty() || cut.any { it.isWhitespace() || it == '\\' }) return ""
            val slash = cut.indexOf('/')
            val authorityPart = if (slash >= 0) cut.substring(0, slash) else cut
            val rawPath = if (slash >= 0) cut.substring(slash + 1) else ""
            val authority = normalizeHost(authorityPart)
            if (authority.isEmpty()) return ""
            val segs = rawPath.split('/').filter { it.isNotEmpty() }.toMutableList()
            if (segs.isNotEmpty() && DEVICE_DOC_RE.matches(segs.last())) segs.removeAt(segs.size - 1)
            if (segs.isEmpty()) return authority
            if (segs.any { it == "." || it == ".." }) return ""
            val path = segs.joinToString("/")
            if (!BASE_PATH_RE.matches(path) || path.length > 512) return ""
            return "$authority/$path"
        }

        /** [isValidLanHost] of the base's authority and a valid path (see [normalizeBase]). */
        fun isValidLanBase(raw: String): Boolean {
            val base = normalizeBase(raw)
            if (base.isEmpty()) return false
            val authority = base.substringBefore('/')
            if (!isValidLanHost(authority)) return false
            return "http://$base/discover.json".toHttpUrlOrNull() != null
        }

        /** Builds standard SiliconDust HDHomeRun UDP discovery request frame (type 0x0002 + CRC32). */
        internal fun buildDiscoveryRequestPacket(): ByteArray {
            // Header (4 bytes): type=0x0002, payload_len=0x000C
            // Payload (12 bytes):
            //   Tag 0x01 (device type), len 4, value 0x00000001 (tuner)
            //   Tag 0x02 (device id), len 4, value 0xFFFFFFFF (wildcard)
            val body = byteArrayOf(
                0x00, 0x02, 0x00, 0x0C,
                0x01, 0x04, 0x00, 0x00, 0x00, 0x01,
                0x02, 0x04, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            )
            val crc = CRC32().apply { update(body) }.value
            val out = ByteArray(body.size + 4)
            System.arraycopy(body, 0, out, 0, body.size)
            // HDHomeRun protocol appends IEEE CRC32 in little-endian byte order
            out[body.size] = (crc and 0xFF).toByte()
            out[body.size + 1] = ((crc ushr 8) and 0xFF).toByte()
            out[body.size + 2] = ((crc ushr 16) and 0xFF).toByte()
            out[body.size + 3] = ((crc ushr 24) and 0xFF).toByte()
            return out
        }

        internal fun isDiscoveryReplyPacket(data: ByteArray, length: Int): Boolean {
            if (length < 8) return false
            val type = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
            return type == 0x0003
        }
    }
}
