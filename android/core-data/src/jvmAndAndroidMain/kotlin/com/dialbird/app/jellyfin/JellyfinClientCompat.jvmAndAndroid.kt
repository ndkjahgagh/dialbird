package com.dialbird.app.jellyfin

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanUdpDiscovery
import java.net.DatagramPacket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

fun JellyfinClient(
    baseClient: OkHttpClient,
): JellyfinClient = JellyfinClient(IptvHttpClient(baseClient))

private const val MAX_DISCOVERED_SERVERS = 64

private fun isLimitedBroadcastIpv4(bytes: ByteArray): Boolean =
    bytes.size == 4 && bytes.all { (it.toInt() and 0xFF) == 255 }

internal fun isAllowedLanUdpTargetBytes(bytes: ByteArray): Boolean =
    DialbirdIpUtils.isAllowedLanAddressBytes(bytes) || isLimitedBroadcastIpv4(bytes)

internal fun isAllowedLanUdpReplySourceBytes(bytes: ByteArray): Boolean =
    DialbirdIpUtils.isAllowedLanAddressBytes(bytes)

internal data class ReceivedUdpDiscoveryPacket(
    val sourceAddressBytes: ByteArray,
    val sourceHost: String,
    val payload: String,
)

internal suspend fun collectDiscoveredJellyfinServers(
    timeoutMs: Long,
    nanoTime: () -> Long = System::nanoTime,
    shouldStop: () -> Boolean = { false },
    receiveNext: (remainingMs: Long) -> ReceivedUdpDiscoveryPacket?,
): List<JellyfinDiscoveredServer> {
    val boundedTimeoutMs = timeoutMs.coerceIn(100L, 10_000L)
    val startNs = nanoTime()
    val budgetNs = boundedTimeoutMs * 1_000_000L
    val discovered = LinkedHashMap<String, JellyfinDiscoveredServer>()
    while (discovered.size < MAX_DISCOVERED_SERVERS && !shouldStop()) {
        currentCoroutineContext().ensureActive()
        val elapsedNs = nanoTime() - startNs
        val remainingMs = (budgetNs - elapsedNs) / 1_000_000L
        if (remainingMs <= 0L) break
        val pkt = receiveNext(remainingMs.coerceIn(25L, 200L)) ?: continue
        if (!isAllowedLanUdpReplySourceBytes(pkt.sourceAddressBytes)) continue
        val parsed = JellyfinClient.parseDiscoveryResponse(pkt.payload, sourceHost = pkt.sourceHost)
        if (parsed != null) {
            val key = parsed.id.ifBlank { parsed.address }
            discovered.putIfAbsent(key, parsed)
        }
    }
    return discovered.values.toList()
}

internal actual suspend fun discoverJellyfinServersUdpAsync(
    timeoutMs: Long,
    port: Int,
    targetAddresses: List<String>,
): List<JellyfinDiscoveredServer> = withContext(Dispatchers.IO) {
    val boundedTimeoutMs = timeoutMs.coerceIn(100L, 10_000L)
    val probeBytes = JellyfinClient.DISCOVERY_MESSAGE.toByteArray(Charsets.UTF_8)
    val targets = LanUdpDiscovery.collectBroadcastTargets(
        explicitAddresses = targetAddresses,
        allowExplicitTarget = { isAllowedLanUdpTargetBytes(it.address) },
        allowInterfaceBroadcast = { _, bcast -> isAllowedLanUdpTargetBytes(bcast.address) },
    )
    if (targets.isEmpty()) return@withContext emptyList()

    LanUdpDiscovery.withCancellableSocket(closeOnNormalCompletion = true) { socket ->
        for (dst in targets) {
            currentCoroutineContext().ensureActive()
            runCatching {
                socket.send(DatagramPacket(probeBytes, probeBytes.size, dst, port))
            }
        }

        val recvBuf = ByteArray(4096)
        var socketClosedOrFailed = false
        collectDiscoveredJellyfinServers(
            timeoutMs = boundedTimeoutMs,
            shouldStop = { socketClosedOrFailed },
            receiveNext = { sliceMs ->
                if (socketClosedOrFailed) return@collectDiscoveredJellyfinServers null
                socket.soTimeout = sliceMs.toInt()
                val pkt = DatagramPacket(recvBuf, recvBuf.size)
                try {
                    socket.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    return@collectDiscoveredJellyfinServers null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    socketClosedOrFailed = true
                    return@collectDiscoveredJellyfinServers null
                }
                if (pkt.length <= 0) return@collectDiscoveredJellyfinServers null
                val srcAddr = pkt.address ?: return@collectDiscoveredJellyfinServers null
                val payload = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                ReceivedUdpDiscoveryPacket(
                    sourceAddressBytes = srcAddr.address,
                    sourceHost = srcAddr.hostAddress.orEmpty(),
                    payload = payload,
                )
            },
        ).also {
            currentCoroutineContext().ensureActive()
        }
    } ?: emptyList()
}
