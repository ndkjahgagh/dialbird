package com.dialbird.app.jellyfin

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.ingest.IptvHttpClient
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

internal actual suspend fun discoverJellyfinServersUdpAsync(
    timeoutMs: Long,
    port: Int,
    targetAddresses: List<String>,
): List<JellyfinDiscoveredServer> = withContext(Dispatchers.IO) {
    val boundedTimeoutMs = timeoutMs.coerceIn(100L, 10_000L)
    val probeBytes = JellyfinClient.DISCOVERY_MESSAGE.toByteArray(Charsets.UTF_8)
    val discovered = LinkedHashMap<String, JellyfinDiscoveredServer>()
    val socket = runCatching { DatagramSocket() }.getOrNull() ?: return@withContext emptyList()
    val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
        runCatching { socket.close() }
    }
    try {
        socket.broadcast = true
        val targets = LinkedHashSet<InetAddress>()
        if (targetAddresses.isNotEmpty()) {
            for (addr in targetAddresses) {
                val clean = addr.trim()
                if (clean.isNotEmpty()) {
                    runCatching { InetAddress.getByName(clean) }.getOrNull()?.let { targets.add(it) }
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
                        ifaceAddr.broadcast?.let { targets.add(it) }
                    }
                }
            }
        }
        if (targets.isEmpty()) return@withContext emptyList()
        for (dst in targets) {
            currentCoroutineContext().ensureActive()
            runCatching {
                socket.send(DatagramPacket(probeBytes, probeBytes.size, dst, port))
            }
        }

        val deadlineNs = System.nanoTime() + boundedTimeoutMs * 1_000_000L
        val recvBuf = ByteArray(4096)
        while (true) {
            currentCoroutineContext().ensureActive()
            val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) break
            socket.soTimeout = remainingMs.coerceIn(25L, 200L).toInt()
            val pkt = DatagramPacket(recvBuf, recvBuf.size)
            try {
                socket.receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                break
            }
            if (pkt.length <= 0) continue
            val payload = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
            val parsed = JellyfinClient.parseDiscoveryResponse(payload, sourceHost = pkt.address?.hostAddress)
            if (parsed != null) {
                val key = parsed.id.ifBlank { parsed.address }
                discovered.putIfAbsent(key, parsed)
            }
        }
        discovered.values.toList()
    } finally {
        cancelHandle?.dispose()
        runCatching { socket.close() }
    }
}
