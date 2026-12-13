package com.dialbird.app.data.config

import com.dialbird.app.recording.SmbRecordingStorage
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

internal actual fun platformDecimalDigitOrNull(ch: Char): Int? =
    if (Character.isDigit(ch)) Character.digit(ch, 10).takeIf { it in 0..9 } else null

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class LanTvCloneClientBase actual constructor() {
    /**
     * Probes the peer LAN TLS server's leaf X.509 certificate over a direct TLS handshake WITHOUT
     * sending any HTTP request or PIN, returning the full colon-separated SHA-256 fingerprint so
     * the receiving TV can display the visual SAS code + 128-bit fingerprint for one-click visual
     * comparison against the sharing TV's screen (UI-P1-14).
     */
    fun probeServerCertificateFingerprint(host: String, port: Int): String {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || !SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
            throw CloneClientException(
                CloneClientErrorCode.INVALID_HOST,
                message = "Clone host must be a private LAN IP address or local hostname.",
            )
        }
        val hostOnly = cleanHost.removePrefix("[").removeSuffix("]")
        val verifiedLanAddresses = runCatching {
            InetAddress.getAllByName(hostOnly).toList()
        }.getOrNull()?.takeIf { list ->
            list.isNotEmpty() && list.all { SmbRecordingStorage.isAllowedLanInetAddress(it) }
        } ?: throw CloneClientException(
            CloneClientErrorCode.INVALID_HOST,
            message = "Clone host did not resolve exclusively to a private LAN address.",
        )
        if (port !in 1024..65535) {
            throw CloneClientException(CloneClientErrorCode.INVALID_PORT, message = "Invalid port number.")
        }
        var capturedSha256: String? = null
        val probeTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client auth not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Missing peer TLS certificate")
                leaf.checkValidity()
                leaf.verify(leaf.publicKey)
                capturedSha256 = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                    .joinToString(":") { String.format(Locale.US, "%02X", it) }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(probeTrustManager), SecureRandom())
        }
        val orderedAddresses = verifiedLanAddresses.sortedBy { if (it is Inet4Address) 0 else 1 }
        var lastIoError: IOException? = null
        for (addr in orderedAddresses) {
            capturedSha256 = null
            try {
                java.net.Socket().use { rawSock ->
                    rawSock.connect(java.net.InetSocketAddress(addr, port), 6_000)
                    rawSock.soTimeout = 6_000
                    (sslCtx.socketFactory.createSocket(rawSock, hostOnly, port, true) as javax.net.ssl.SSLSocket).use { tlsSock ->
                        val modern = tlsSock.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                        if (modern.isNotEmpty()) {
                            tlsSock.enabledProtocols = modern.toTypedArray()
                        }
                        tlsSock.startHandshake()
                    }
                }
                val found = capturedSha256
                if (found != null) return found
            } catch (ssl: javax.net.ssl.SSLHandshakeException) {
                throw CloneClientException(
                    CloneClientErrorCode.FINGERPRINT_MISMATCH,
                    message = "TLS certificate inspection failed",
                    cause = ssl,
                )
            } catch (io: IOException) {
                lastIoError = io
            }
        }
        if (lastIoError != null) {
            throw CloneClientException(
                CloneClientErrorCode.NETWORK_ERROR,
                message = lastIoError.message ?: "Could not connect to source TV",
                cause = lastIoError,
            )
        }
        throw CloneClientException(
            CloneClientErrorCode.FINGERPRINT_MISMATCH,
            message = "Peer did not present a TLS certificate",
        )
    }

    fun discoverSharingTvs(timeoutMs: Long = 1_500L): List<DiscoveredCloneTv> {
        val maxDiscovered = 64
        val found = LinkedHashMap<String, DiscoveredCloneTv>()
        val socket = runCatching { DatagramSocket() }.getOrNull() ?: return emptyList()
        socket.use { sock ->
            runCatching { sock.broadcast = true }
            sock.soTimeout = 350
            val queryBytes = LanTvCloneClient.DISCOVERY_QUERY.toByteArray(Charsets.US_ASCII)
            val targets = LinkedHashSet<InetAddress>()
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces != null && ifaces.hasMoreElements()) {
                    val nif = ifaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address && SmbRecordingStorage.isAllowedLanInetAddress(ia.address)) {
                            targets.add(bcast)
                        }
                    }
                }
            }
            for (dest in targets) {
                runCatching {
                    sock.send(DatagramPacket(queryBytes, queryBytes.size, dest, LanTvCloneClient.DISCOVERY_PORT))
                }
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(400L, 4_000L))
            val recvBuf = ByteArray(512)
            while (System.nanoTime() - deadlineNs < 0L && found.size < maxDiscovered) {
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
                val ip = addr.hostAddress?.substringBefore('%') ?: continue
                val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8).trim()
                val parsed = LanTvCloneClient.parseDiscoveryReply(text, ip) ?: continue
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
        if (cleanHost.isEmpty() || !SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
            throw CloneClientException(
                CloneClientErrorCode.INVALID_HOST,
                message = "Clone host must be a private LAN IP address or local hostname.",
            )
        }
        val verifiedLanAddresses = runCatching {
            val hostOnly = cleanHost.removePrefix("[").removeSuffix("]")
            InetAddress.getAllByName(hostOnly).toList()
        }.getOrNull()?.takeIf { list ->
            list.isNotEmpty() && list.all { SmbRecordingStorage.isAllowedLanInetAddress(it) }
        } ?: throw CloneClientException(
            CloneClientErrorCode.INVALID_HOST,
            message = "Clone host did not resolve exclusively to a private LAN address.",
        )
        if (port !in 1024..65535) {
            throw CloneClientException(CloneClientErrorCode.INVALID_PORT, message = "Invalid port number.")
        }
        val cleanPin = pin.trim()
        if (cleanPin.length != 6 || !cleanPin.all(Char::isDigit)) {
            throw CloneClientException(CloneClientErrorCode.INVALID_PIN, message = "Enter the 6-digit PIN shown on the other TV.")
        }
        val normPrefix = LanTvCloneClient.normalizeFingerprintHex(expectedFingerprintPrefix)
        if (normPrefix.length < LanTvCloneClient.MIN_FINGERPRINT_HEX_CHARS) {
            throw CloneClientException(
                CloneClientErrorCode.INVALID_FINGERPRINT,
                message = "Enter at least ${LanTvCloneClient.MIN_FINGERPRINT_HEX_CHARS} hex characters of the TLS fingerprint shown on the other TV.",
            )
        }

        val pinnedTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client auth not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Missing peer TLS certificate")
                leaf.checkValidity()
                leaf.verify(leaf.publicKey)
                val sha256 = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
                    .joinToString(":") { String.format(Locale.US, "%02X", it) }
                if (!LanTvCloneClient.fingerprintMatchesPrefix(sha256, normPrefix)) {
                    throw CertificateException("TLS fingerprint mismatch — check the fingerprint shown on the other TV.")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(pinnedTrustManager), SecureRandom())
        }
        val orderedAddresses = verifiedLanAddresses.sortedBy { if (it is Inet4Address) 0 else 1 }
        val chosenIp = orderedAddresses.first().hostAddress?.substringBefore('%')?.trim().orEmpty()
        if (chosenIp.isEmpty()) {
            throw CloneClientException(
                CloneClientErrorCode.INVALID_HOST,
                message = "Clone host did not resolve to a usable LAN IP address.",
            )
        }
        val pinnedDns = object : okhttp3.Dns {
            override fun lookup(hostname: String): List<InetAddress> = orderedAddresses
        }
        val client = OkHttpClient.Builder()
            .dns(pinnedDns)
            .sslSocketFactory(sslCtx.socketFactory, pinnedTrustManager)
            .hostnameVerifier { _, _ -> true }
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        // Always use the resolved literal IP (IPv4-first, IPv6 %zone stripped) so Host and Origin headers
        // match LanOnboardingServer's literal-IP Host validation even when the user entered a .local hostname.
        val formattedHost = if (':' in chosenIp) "[$chosenIp]" else chosenIp
        val origin = "https://$formattedHost:$port"
        val req = Request.Builder()
            .url("$origin/api/clone-export")
            .header("Origin", origin)
            .header("X-Setup-Pin", cleanPin)
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        try {
            val resp = try {
                client.newCall(req).execute()
            } catch (ssl: javax.net.ssl.SSLHandshakeException) {
                throw CloneClientException(
                    CloneClientErrorCode.FINGERPRINT_MISMATCH,
                    message = "TLS fingerprint verification failed",
                    cause = ssl,
                )
            } catch (io: IOException) {
                throw CloneClientException(
                    CloneClientErrorCode.NETWORK_ERROR,
                    message = io.message ?: "Could not connect to source TV",
                    cause = io,
                )
            }
            resp.use { r ->
                val bodyBytes = r.body?.source()?.use { src ->
                    if (src.request(LanTvCloneClient.MAX_RESPONSE_BYTES.toLong() + 1L)) {
                        throw CloneClientException(CloneClientErrorCode.RESPONSE_TOO_LARGE, message = "Backup response exceeded 2 MiB limit")
                    }
                    src.readByteArray()
                } ?: throw CloneClientException(CloneClientErrorCode.EMPTY_RESPONSE, message = "Empty response from source TV")
                val bodyText = String(bodyBytes, Charsets.UTF_8)
                val parsed = runCatching { LanTvCloneClient.json.decodeFromString<CloneExportResponse>(bodyText) }.getOrNull()
                if (!r.isSuccessful || parsed == null || !parsed.ok || parsed.backupJson.isBlank()) {
                    val msg = parsed?.error?.takeIf { it.isNotBlank() } ?: "TV clone failed (HTTP ${r.code})"
                    throw CloneClientException(CloneClientErrorCode.SERVER_REJECTED, httpStatus = r.code, message = msg)
                }
                return parsed.backupJson
            }
        } finally {
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
    }
}
