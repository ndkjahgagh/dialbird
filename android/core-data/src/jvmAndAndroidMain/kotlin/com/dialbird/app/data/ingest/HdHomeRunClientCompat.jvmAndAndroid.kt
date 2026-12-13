package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class HdHomeRunClientBase actual constructor() {
    private val selfClient: HdHomeRunClient get() = this as HdHomeRunClient

    fun fetchDiscoverInfo(
        rawBase: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): HdHomeRunDiscoverInfo = runBlocking { selfClient.fetchDiscoverInfoAsync(rawBase, userAgent) }

    fun fetchLineup(
        rawBase: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
    ): HdHomeRunLineupResult = runBlocking { selfClient.fetchLineupAsync(rawBase, userAgent) }
}

internal actual suspend fun platformDiscoverHdHomeRunIps(
    queryPacket: ByteArray,
    port: Int,
    timeoutMs: Long,
): List<String> = withContext(Dispatchers.IO) {
    val maxResponders = 64
    val respondingIps = LinkedHashSet<String>()
    val socket = runCatching { DatagramSocket() }.getOrNull() ?: return@withContext emptyList()
    val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
        if (cause != null) runCatching { socket.close() }
    }
    try {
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
                        if (bcast is Inet4Address && SmbRecordingStorage.isAllowedLanInetAddress(ia.address)) {
                            targets.add(bcast)
                        }
                    }
                }
            }
            for (dest in targets) {
                runCatching {
                    sock.send(DatagramPacket(queryPacket, queryPacket.size, dest, port))
                }
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(400L, 3_500L))
            val recvBuf = ByteArray(1024)
            while (System.nanoTime() - deadlineNs < 0L && respondingIps.size < maxResponders) {
                coroutineContext.ensureActive()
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
                if (pkt.length >= 8 && HdHomeRunClient.isDiscoveryReplyPacket(pkt.data, pkt.length)) {
                    addr.hostAddress?.substringBefore('%')?.let { respondingIps.add(it) }
                }
            }
        }
    } finally {
        cancelHandle?.dispose()
    }
    respondingIps.toList()
}

fun HdHomeRunClient(baseClient: OkHttpClient): HdHomeRunClient {
    val okHttpClient = baseClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    return HdHomeRunClient(
        httpClient = IptvHttpClient(baseClient),
        customJsonGet = { url, userAgent ->
            val safeUa = StreamUrlResolver.sanitizeHeaderValue(userAgent).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", safeUa)
                .header("Accept", "application/json")
                .tag(
                    IptvHttpClient.OriginZonePolicy::class.java,
                    IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, lanOnly = true),
                )
                .build()
            val call = okHttpClient.newCall(req)
            IptvHttpClient.executeEnqueuedWithBodyCancellably(
                call = call,
                syncReqs = SyncRequests.currentSuspendOrNull(),
                registerWithSyncRequests = true,
            ) { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HDHomeRun returned HTTP ${resp.code}")
                }
                val src = resp.body?.source() ?: throw IOException("Empty HDHomeRun response")
                if (src.request(HdHomeRunClient.MAX_JSON_BYTES + 1L)) {
                    throw IOException("HDHomeRun response exceeded size limit")
                }
                src.readUtf8()
            }
        },
    )
}
