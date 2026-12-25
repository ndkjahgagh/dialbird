package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.LanUdpDiscovery
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit

internal actual suspend fun platformDiscoverHdHomeRunIps(
    queryPacket: ByteArray,
    port: Int,
    timeoutMs: Long,
): List<String> = withContext(Dispatchers.IO) {
    val targets = LanUdpDiscovery.collectIpv4LanBroadcastTargets(SmbRecordingStorage::isAllowedLanInetAddress)
    LanUdpDiscovery.withCancellableSocket { sock ->
        collectHdHomeRunResponders(
            sock = sock,
            queryPacket = queryPacket,
            port = port,
            targets = targets,
            timeoutMs = timeoutMs,
            isAllowedResponder = SmbRecordingStorage::isAllowedLanInetAddress,
        )
    } ?: emptyList()
}

/**
 * Queries every target, then once more a third of the way through the window: Wi-Fi power save or a
 * short burst can drop all of the back-to-back first datagrams.
 */
internal suspend fun collectHdHomeRunResponders(
    sock: DatagramSocket,
    queryPacket: ByteArray,
    port: Int,
    targets: Collection<InetAddress>,
    timeoutMs: Long,
    isAllowedResponder: (InetAddress) -> Boolean,
): List<String> {
    val respondingIps = LinkedHashSet<String>()
    LanUdpDiscovery.sendAndReceiveLoop(
        socket = sock,
        payload = queryPacket,
        targets = targets,
        port = port,
        timeoutMs = timeoutMs.coerceIn(400L, 3_500L),
        soTimeoutMs = 300,
        recvBufferSize = 1024,
        resendAtThirdWindow = true,
        maxResults = LanUdpDiscovery.MAX_RESPONDERS,
        currentResultCount = { respondingIps.size },
    ) { addr, data, _, length ->
        if (!isAllowedResponder(addr)) return@sendAndReceiveLoop
        if (length >= 8 && HdHomeRunClient.isDiscoveryReplyPacket(data, length)) {
            addr.hostAddress?.substringBefore('%')?.let { respondingIps.add(it) }
        }
    }
    return respondingIps.toList()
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
                val src = resp.body.source()
                if (src.request(HdHomeRunClient.MAX_JSON_BYTES + 1L)) {
                    throw IOException("HDHomeRun response exceeded size limit")
                }
                src.readUtf8()
            }
        },
    )
}
