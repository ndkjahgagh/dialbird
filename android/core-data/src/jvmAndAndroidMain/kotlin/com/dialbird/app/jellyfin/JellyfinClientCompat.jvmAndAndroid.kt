package com.dialbird.app.jellyfin

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.player.DeviceCapabilitySnapshot
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

fun JellyfinClient(
    baseClient: OkHttpClient,
): JellyfinClient = JellyfinClient(IptvHttpClient(baseClient))

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class JellyfinClientBase actual constructor() {
    private val selfClient: JellyfinClient get() = this as JellyfinClient

    fun probeServer(rawServerUrl: String): JellyfinPublicSystemInfo =
        runBlocking { selfClient.probeServerAsync(rawServerUrl) }

    fun probeServerCanonical(rawServerUrl: String): Pair<JellyfinPublicSystemInfo, String> =
        runBlocking { selfClient.probeServerCanonicalAsync(rawServerUrl) }

    fun authenticateByName(
        rawServerUrl: String,
        username: String,
        password: String,
        deviceId: String,
        deviceName: String,
    ): JellyfinAuthResult = runBlocking {
        selfClient.authenticateByNameAsync(rawServerUrl, username, password, deviceId, deviceName)
    }

    fun fetchHomeFeed(
        config: JellyfinConfig,
        deviceName: String = "Dialbird",
        allowedViewPredicate: (JellyfinLibraryView) -> Boolean = { true },
        tagMultiViewHomeItems: Boolean = false,
    ): JellyfinHomeFeed = runBlocking {
        selfClient.fetchHomeFeedAsync(config, deviceName, allowedViewPredicate, tagMultiViewHomeItems)
    }

    fun fetchLibraryItems(
        config: JellyfinConfig,
        parentId: String,
        startIndex: Int = 0,
        limit: Int = 60,
        searchTerm: String = "",
        deviceName: String = "Dialbird",
    ): JellyfinItemsPage = runBlocking {
        selfClient.fetchLibraryItemsAsync(config, parentId, startIndex, limit, searchTerm, deviceName)
    }

    fun fetchPlaybackPlan(
        config: JellyfinConfig,
        itemId: String,
        forceTranscode: Boolean = false,
        maxBitrateOverrideBps: Int? = null,
        deviceName: String = "Dialbird",
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
        localMaxBitrateMbps: Int? = null,
        remoteMaxBitrateMbps: Int? = null,
        isLocalNetwork: Boolean? = null,
    ): JellyfinPlaybackPlan = runBlocking {
        selfClient.fetchPlaybackPlanAsync(
            config = config,
            itemId = itemId,
            forceTranscode = forceTranscode,
            maxBitrateOverrideBps = maxBitrateOverrideBps,
            deviceName = deviceName,
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
            localMaxBitrateMbps = localMaxBitrateMbps,
            remoteMaxBitrateMbps = remoteMaxBitrateMbps,
            isLocalNetwork = isLocalNetwork,
        )
    }

    fun reportPlaybackStart(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
    ) = runBlocking {
        selfClient.reportPlaybackStartAsync(
            config = config,
            plan = plan,
            positionMs = positionMs,
            isTranscoding = isTranscoding,
            deviceName = deviceName,
            playMethod = playMethod,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        )
    }

    fun reportPlaybackProgress(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isPaused: Boolean,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
    ) = runBlocking {
        selfClient.reportPlaybackProgressAsync(
            config = config,
            plan = plan,
            positionMs = positionMs,
            isPaused = isPaused,
            isTranscoding = isTranscoding,
            deviceName = deviceName,
            playMethod = playMethod,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        )
    }

    fun reportPlaybackStopped(
        config: JellyfinConfig,
        plan: JellyfinPlaybackPlan,
        positionMs: Long,
        isTranscoding: Boolean,
        deviceName: String = "Dialbird",
        playMethod: JellyfinPlayMethod? = null,
        audioStreamIndex: Int? = plan.selectedAudioStreamIndex,
        subtitleStreamIndex: Int? = plan.selectedSubtitleStreamIndex,
    ) = runBlocking {
        selfClient.reportPlaybackStoppedAsync(
            config = config,
            plan = plan,
            positionMs = positionMs,
            isTranscoding = isTranscoding,
            deviceName = deviceName,
            playMethod = playMethod,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        )
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class JellyfinClientCompanionBase actual constructor()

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
    val targets = LinkedHashSet<InetAddress>()
    if (targetAddresses.isNotEmpty()) {
        for (addr in targetAddresses) {
            val clean = addr.trim()
            if (clean.isNotEmpty()) {
                runCatching { InetAddress.getAllByName(clean) }.getOrNull()?.forEach { resolved ->
                    if (isAllowedLanUdpTargetBytes(resolved.address)) {
                        targets.add(resolved)
                    }
                }
            }
        }
    } else {
        runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()?.let { targets.add(it) }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val bcast = ifaceAddr.broadcast ?: continue
                    if (isAllowedLanUdpTargetBytes(bcast.address)) {
                        targets.add(bcast)
                    }
                }
            }
        }
    }
    if (targets.isEmpty()) return@withContext emptyList()

    val socket = runCatching { DatagramSocket() }.getOrNull() ?: return@withContext emptyList()
    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
        runCatching { socket.close() }
    }
    try {
        socket.broadcast = true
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
    } finally {
        cancelHandle?.dispose()
        runCatching { socket.close() }
    }
}
