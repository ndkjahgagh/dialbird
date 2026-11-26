package com.dialbird.app.data.config

import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

data class DiscoveredCloneTv(
    val hostIp: String,
    val port: Int,
    val fingerprintPrefix: String,
    val deviceLabel: String,
)

@Serializable
private data class CloneExportResponse(
    val ok: Boolean = false,
    val backupJson: String = "",
    val error: String = "",
)

/**
 * LAN-only TV-to-TV Quick Clone ("Easy Setup") client.
 * Discovers sharing Dialbird TVs via local UDP broadcast and fetches the encrypted configuration
 * snapshot over TLS with strict X.509 SHA-256 fingerprint pinning and 6-digit PIN authentication.
 */
object LanTvCloneClient {
    const val DISCOVERY_PORT = 49812
    const val DISCOVERY_QUERY = "DIALBIRD_CLONE_DISCOVER_V1"
    const val DISCOVERY_REPLY_PREFIX = "DIALBIRD_CLONE_HERE_V1|"
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeFingerprintHex(raw: String): String =
        raw.uppercase(Locale.US).filter { it in '0'..'9' || it in 'A'..'F' }

    fun fingerprintMatchesPrefix(certSha256ColonHex: String, expectedPrefix: String): Boolean {
        val full = normalizeFingerprintHex(certSha256ColonHex)
        val prefix = normalizeFingerprintHex(expectedPrefix)
        return prefix.length >= 8 && full.startsWith(prefix)
    }

    fun parseDiscoveryReply(payload: String, senderIp: String): DiscoveredCloneTv? {
        if (!payload.startsWith(DISCOVERY_REPLY_PREFIX)) return null
        val parts = payload.removePrefix(DISCOVERY_REPLY_PREFIX).split('|', limit = 3)
        if (parts.size < 3) return null
        val port = parts[0].toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
        val fpPrefix = normalizeFingerprintHex(parts[1]).takeIf { it.length >= 8 } ?: return null
        val label = parts[2].trim().take(48).ifBlank { "Dialbird TV" }
        return DiscoveredCloneTv(
            hostIp = senderIp,
            port = port,
            fingerprintPrefix = fpPrefix.chunked(2).joinToString(":"),
            deviceLabel = label,
        )
    }

    fun discoverSharingTvs(timeoutMs: Long = 1_500L): List<DiscoveredCloneTv> {
        val found = LinkedHashMap<String, DiscoveredCloneTv>()
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return emptyList()
        socket.use { sock ->
            runCatching { sock.broadcast = true }
            sock.soTimeout = 350
            val queryBytes = DISCOVERY_QUERY.toByteArray(Charsets.US_ASCII)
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
                    sock.send(DatagramPacket(queryBytes, queryBytes.size, dest, DISCOVERY_PORT))
                }
            }
            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(400L, 4_000L)
            val recvBuf = ByteArray(512)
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
                val ip = addr.hostAddress ?: continue
                val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                val parsed = parseDiscoveryReply(text, ip) ?: continue
                found["$ip:${parsed.port}"] = parsed
            }
        }
        return found.values.toList()
    }

    fun pullBackupJson(
        host: String,
        port: Int,
        pin: String,
        expectedFingerprintPrefix: String,
    ): String {
        val cleanHost = host.trim()
        require(cleanHost.isNotEmpty() && SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
            "Clone host must be a private LAN IP address or local hostname."
        }
        require(port in 1024..65535) { "Invalid port number." }
        val cleanPin = pin.trim()
        require(cleanPin.length == 6 && cleanPin.all(Char::isDigit)) { "Enter the 6-digit PIN shown on the other TV." }
        val normPrefix = normalizeFingerprintHex(expectedFingerprintPrefix)
        require(normPrefix.length >= 8) { "Enter at least 8 hex characters of the TLS fingerprint shown on the other TV." }

        val pinnedTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client auth not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Missing peer TLS certificate")
                val sha256 = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                    .joinToString(":") { String.format(Locale.US, "%02X", it) }
                if (!fingerprintMatchesPrefix(sha256, normPrefix)) {
                    throw CertificateException("TLS fingerprint mismatch — check the fingerprint shown on the other TV.")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(pinnedTrustManager), SecureRandom())
        }
        val client = OkHttpClient.Builder()
            .sslSocketFactory(sslCtx.socketFactory, pinnedTrustManager)
            .hostnameVerifier { _, _ -> true } // Verified strictly via leaf certificate SHA-256 pinning above
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        val formattedHost = if (':' in cleanHost && !cleanHost.startsWith("[")) "[$cleanHost]" else cleanHost
        val origin = "https://$formattedHost:$port"
        val req = Request.Builder()
            .url("$origin/api/clone-export")
            .header("Origin", origin)
            .header("X-Setup-Pin", cleanPin)
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            val bodyBytes = resp.body?.source()?.use { src ->
                if (src.request(MAX_RESPONSE_BYTES.toLong() + 1L)) {
                    throw IOException("Backup response exceeded 2 MiB limit")
                }
                src.readByteArray()
            } ?: throw IOException("Empty response from source TV")
            val bodyText = String(bodyBytes, Charsets.UTF_8)
            val parsed = runCatching { json.decodeFromString<CloneExportResponse>(bodyText) }.getOrNull()
            if (!resp.isSuccessful || parsed == null || !parsed.ok || parsed.backupJson.isBlank()) {
                val msg = parsed?.error?.takeIf { it.isNotBlank() } ?: "TV clone failed (HTTP ${resp.code})"
                throw IOException(msg)
            }
            return parsed.backupJson
        }
    }
}
