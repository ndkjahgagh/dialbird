package com.dialbird.app.windows.agent

import com.dialbird.app.data.net.DialbirdIpUtils
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.StandardSocketOptions
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight pure-JVM mDNS / Bonjour responder (`224.0.0.251:5353`) advertising
 * `_dialbird-dvr._tcp.local.` so iOS, iPadOS, and Apple TV clients running
 * `NetServiceBrowser` automatically discover Windows Companion PCs on the LAN.
 */
class MdnsCompanionAdvertiser(
    private val servicePort: Int,
    private val fingerprint: String,
    private val instanceName: String = defaultInstanceName(),
    private val hostLabel: String = defaultHostLabel(),
    private val addressProvider: () -> Inet4Address? = DEFAULT_ADDRESS_PROVIDER,
) : Closeable {

    private val running = AtomicBoolean(false)
    private val sendLock = Any()
    private val rateLimitLock = Any()
    private val hasCustomAddressProvider = (addressProvider !== DEFAULT_ADDRESS_PROVIDER)

    @Volatile
    private var socket: MulticastSocket? = null

    @Volatile
    private var joinedInterfaces: List<NetworkInterface> = emptyList()

    private val joinedByName = LinkedHashMap<String, NetworkInterface>()
    private var joinedDefaultFallback = false

    @Volatile
    private var responderThread: Thread? = null

    @Volatile
    private var announcerThread: Thread? = null

    private var lastMulticastResponseMs: Long = Long.MIN_VALUE
    private var lastGlobalUnicastResponseMs: Long = Long.MIN_VALUE
    private val lastUnicastByPeerMs = LinkedHashMap<String, Long>(64, 0.75f, true)

    val serviceFqdn: String = "$SERVICE_TYPE$LOCAL_DOMAIN"
    val instanceFqdn: String = "${sanitizeLabel(instanceName)}.$serviceFqdn"
    val hostFqdn: String = "${sanitizeLabel(hostLabel)}.$LOCAL_DOMAIN"

    private fun localAddressForPeer(peer: InetAddress): Inet4Address? {
        if (hasCustomAddressProvider || peer !is Inet4Address) return null
        return joinedInterfaces.flatMap { it.interfaceAddresses }
            .filter { entry ->
                val ip = entry.address as? Inet4Address ?: return@filter false
                val bits = entry.networkPrefixLength.toInt()
                bits in 1..32 && (0 until bits).all { bit ->
                    val mask = 128 ushr (bit % 8)
                    (ip.address[bit / 8].toInt() xor peer.address[bit / 8].toInt()) and mask == 0
                }
            }.maxByOrNull { it.networkPrefixLength }?.address as? Inet4Address
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val mcastGroup = InetAddress.getByName(MDNS_GROUP_V4)
        val sock = try {
            createMulticastSocket(MDNS_PORT)
        } catch (t: Throwable) {
            running.set(false)
            System.err.println("MdnsCompanionAdvertiser failed to bind UDP port $MDNS_PORT: ${t.message}")
            throw IllegalStateException("Failed to bind mDNS multicast socket on UDP $MDNS_PORT: ${t.message}", t)
        }
        socket = sock

        refreshJoinedInterfaces(sock, mcastGroup)

        responderThread = Thread {
            val buf = ByteArray(4096)
            while (running.get() && !sock.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (_: Throwable) {
                    break
                }
                val questions = parseQueryQuestions(pkt.data, pkt.length)
                val matched = matchingQuestions(questions)
                if (matched.isEmpty()) continue
                val wantsUnicast = matched.any { it.unicastResponse }
                if (wantsUnicast && (pkt.port <= 0 || !DialbirdIpUtils.isAllowedLanAddressBytes(pkt.address.address))) continue
                val peerKey = pkt.address?.hostAddress.orEmpty()
                if (!shouldAllowResponse(isUnicast = wantsUnicast, peerKey = peerKey)) continue

                if (wantsUnicast) {
                    val ipv4 = localAddressForPeer(pkt.address) ?: addressProvider() ?: continue
                    val respBytes = buildAnnouncementPacket(
                        ipv4 = ipv4,
                        ttlSeconds = DEFAULT_TTL_SEC,
                    )
                    val destAddr = InetSocketAddress(pkt.address, pkt.port)
                    synchronized(sendLock) {
                        runCatching {
                            sock.send(DatagramPacket(respBytes, respBytes.size, destAddr))
                        }
                    }
                } else {
                    // RFC 6762 §6: wait a random 20-120 ms before transmitting a shared multicast response.
                    val delayMs = ThreadLocalRandom.current().nextLong(MULTICAST_JITTER_MIN_MS, MULTICAST_JITTER_MAX_MS + 1L)
                    try {
                        Thread.sleep(delayMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (!running.get() || sock.isClosed) break
                    sendMulticastOnJoinedInterfaces(sock, mcastGroup, DEFAULT_TTL_SEC)
                }
            }
        }.apply {
            isDaemon = true
            name = "dialbird-mdns-responder"
            start()
        }

        announcerThread = Thread {
            // Initial unsolicited announcement burst per RFC 6762 section 8.3, then periodic refresh.
            var burst = 0
            while (running.get() && !sock.isClosed) {
                if (burst >= 2) {
                    refreshJoinedInterfaces(sock, mcastGroup)
                }
                sendMulticastOnJoinedInterfaces(sock, mcastGroup, DEFAULT_TTL_SEC)
                val sleepMs = if (burst < 2) {
                    burst++
                    1_000L
                } else {
                    45_000L
                }
                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(sleepMs)
                while (running.get() && !sock.isClosed) {
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) break
                    val chunkMs = minOf(500L, ((remainingNs + 999_999L) / 1_000_000L).coerceAtLeast(1L))
                    try {
                        Thread.sleep(chunkMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "dialbird-mdns-announcer"
            start()
        }
    }

    /**
     * Reconciles multicast group membership against current OS LAN interfaces: joins newly up LAN
     * interfaces, refreshes interface address snapshots, and prunes down or removed interfaces.
     */
    internal fun refreshJoinedInterfaces(
        sock: MulticastSocket,
        mcastGroup: InetAddress,
        interfacesOverride: List<NetworkInterface>? = null,
    ) {
        val currentIfaces = interfacesOverride ?: runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        }.onFailure { err ->
            System.err.println("MdnsCompanionAdvertiser interface enumeration failed: ${err.message}")
        }.getOrNull() ?: return

        val desiredByName = LinkedHashMap<String, NetworkInterface>()
        for (iface in currentIfaces) {
            val usable = runCatching {
                isUsableLanInterface(iface) && iface.supportsMulticast() && resolveIpv4ForInterface(iface) != null
            }.getOrDefault(false)
            if (usable) {
                desiredByName[iface.name] = iface
            }
        }

        val groupSocketAddr = InetSocketAddress(mcastGroup, MDNS_PORT)
        synchronized(sendLock) {
            if (sock.isClosed) return

            // Prune down or removed interfaces.
            val staleNames = joinedByName.keys.filter { it !in desiredByName }
            for (name in staleNames) {
                val oldIface = joinedByName.remove(name) ?: continue
                runCatching { sock.leaveGroup(groupSocketAddr, oldIface) }
            }

            // Join newly up interfaces and refresh snapshots for existing ones.
            for ((name, iface) in desiredByName) {
                if (name in joinedByName) {
                    joinedByName[name] = iface
                } else {
                    runCatching {
                        sock.joinGroup(groupSocketAddr, iface)
                        joinedByName[name] = iface
                    }.onFailure { err ->
                        System.err.println("MdnsCompanionAdvertiser failed to join multicast on ${iface.name}: ${err.message}")
                    }
                }
            }

            if (joinedByName.isEmpty()) {
                if (!joinedDefaultFallback) {
                    runCatching {
                        @Suppress("DEPRECATION")
                        sock.joinGroup(mcastGroup)
                        joinedDefaultFallback = true
                    }.onFailure { err ->
                        System.err.println("MdnsCompanionAdvertiser multicast group join failed: ${err.message}")
                    }
                }
            } else if (joinedDefaultFallback) {
                runCatching {
                    @Suppress("DEPRECATION")
                    sock.leaveGroup(mcastGroup)
                }
                joinedDefaultFallback = false
            }

            joinedInterfaces = joinedByName.values.toList()
        }
    }

    /**
     * Transmits an announcement (or goodbye when `ttlSeconds == 0`) explicitly on every joined LAN
     * interface so multi-homed hosts (WSL/Hyper-V/Docker/VPN) never misroute mDNS onto a virtual NIC (`VP2-OPS-07`).
     */
    private fun sendMulticastOnJoinedInterfaces(
        sock: MulticastSocket,
        mcastGroup: InetAddress,
        ttlSeconds: Int,
    ) {
        val target = InetSocketAddress(mcastGroup, MDNS_PORT)
        val ifaces = joinedInterfaces
        synchronized(sendLock) {
            if (sock.isClosed) return
            if (ifaces.isNotEmpty()) {
                for (iface in ifaces) {
                    val ipv4 = if (hasCustomAddressProvider) {
                        addressProvider()
                    } else {
                        resolveIpv4ForInterface(iface) ?: addressProvider()
                    } ?: continue
                    val bytes = buildAnnouncementPacket(ipv4 = ipv4, ttlSeconds = ttlSeconds)
                    runCatching {
                        sock.networkInterface = iface
                        sock.send(DatagramPacket(bytes, bytes.size, target))
                    }
                }
            } else {
                val ipv4 = addressProvider() ?: return
                val bytes = buildAnnouncementPacket(ipv4 = ipv4, ttlSeconds = ttlSeconds)
                runCatching {
                    sock.send(DatagramPacket(bytes, bytes.size, target))
                }
            }
        }
    }

    /**
     * RFC 6762 §6 response rate-limiter: enforces at most 1 multicast response per second and bounds
     * unicast `QU` responses both globally and per peer (`VP2-OPS-07`).
     */
    internal fun shouldAllowResponse(
        isUnicast: Boolean,
        peerKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(rateLimitLock) {
        if (!isUnicast) {
            if (lastMulticastResponseMs != Long.MIN_VALUE && nowMs - lastMulticastResponseMs < MULTICAST_MIN_INTERVAL_MS) {
                return@synchronized false
            }
            lastMulticastResponseMs = nowMs
            return@synchronized true
        }
        if (lastGlobalUnicastResponseMs != Long.MIN_VALUE &&
            nowMs - lastGlobalUnicastResponseMs < UNICAST_GLOBAL_MIN_INTERVAL_MS
        ) {
            return@synchronized false
        }
        val key = peerKey.ifBlank { "unknown" }
        val lastPeer = lastUnicastByPeerMs[key]
        if (lastPeer != null && nowMs - lastPeer < UNICAST_PEER_MIN_INTERVAL_MS) {
            return@synchronized false
        }
        lastGlobalUnicastResponseMs = nowMs
        lastUnicastByPeerMs[key] = nowMs
        if (lastUnicastByPeerMs.size > MAX_RATE_LIMIT_PEERS) {
            val iter = lastUnicastByPeerMs.entries.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        true
    }

    internal fun buildAnnouncementPacket(
        ipv4: Inet4Address,
        ttlSeconds: Int = DEFAULT_TTL_SEC,
    ): ByteArray {
        val baos = ByteArrayOutputStream(512)
        val out = DataOutputStream(baos)

        // DNS header: ID=0, Flags=0x8400 (Response + Authoritative), QD=0, AN=5, NS=0, AR=0
        out.writeShort(0)
        out.writeShort(0x8400)
        out.writeShort(0)
        out.writeShort(5)
        out.writeShort(0)
        out.writeShort(0)

        // 1. PTR _dialbird-dvr._tcp.local. -> <instance>._dialbird-dvr._tcp.local.
        writeDnsName(out, serviceFqdn)
        out.writeShort(TYPE_PTR)
        out.writeShort(CLASS_IN)
        out.writeInt(ttlSeconds)
        val ptrRdata = encodeNameBytes(instanceFqdn)
        out.writeShort(ptrRdata.size)
        out.write(ptrRdata)

        // 2. PTR _services._dns-sd._udp.local. -> _dialbird-dvr._tcp.local.
        writeDnsName(out, DNS_SD_ENUM_FQDN)
        out.writeShort(TYPE_PTR)
        out.writeShort(CLASS_IN)
        out.writeInt(ttlSeconds)
        val sdRdata = encodeNameBytes(serviceFqdn)
        out.writeShort(sdRdata.size)
        out.write(sdRdata)

        // 3. SRV <instance>._dialbird-dvr._tcp.local. -> 0 0 <servicePort> <hostFqdn>
        writeDnsName(out, instanceFqdn)
        out.writeShort(TYPE_SRV)
        out.writeShort(CLASS_IN_CACHE_FLUSH)
        out.writeInt(ttlSeconds)
        val hostBytes = encodeNameBytes(hostFqdn)
        out.writeShort(6 + hostBytes.size)
        out.writeShort(0) // priority
        out.writeShort(0) // weight
        out.writeShort(servicePort and 0xFFFF)
        out.write(hostBytes)

        // 4. TXT <instance>._dialbird-dvr._tcp.local.
        val compactFp = fingerprint.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT).take(64)
        val txtEntries = listOf(
            "app=DialbirdDvrAgent",
            "ver=1",
            "fp=$compactFp",
        )
        val txtBaos = ByteArrayOutputStream()
        for (entry in txtEntries) {
            val raw = entry.toByteArray(Charsets.UTF_8)
            val len = raw.size.coerceAtMost(255)
            txtBaos.write(len)
            txtBaos.write(raw, 0, len)
        }
        val txtBytes = txtBaos.toByteArray()
        writeDnsName(out, instanceFqdn)
        out.writeShort(TYPE_TXT)
        out.writeShort(CLASS_IN_CACHE_FLUSH)
        out.writeInt(ttlSeconds)
        out.writeShort(txtBytes.size)
        out.write(txtBytes)

        // 5. A <hostFqdn> -> IPv4 (use CLASS_IN without cache-flush so OS <hostname>.local. A/AAAA records are never flushed)
        writeDnsName(out, hostFqdn)
        out.writeShort(TYPE_A)
        out.writeShort(CLASS_IN)
        out.writeInt(ttlSeconds)
        val addrBytes = ipv4.address
        out.writeShort(addrBytes.size)
        out.write(addrBytes)

        out.flush()
        return baos.toByteArray()
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        val sock = socket
        socket = null
        if (sock != null && !sock.isClosed) {
            runCatching {
                val mcastGroup = InetAddress.getByName(MDNS_GROUP_V4)
                sendMulticastOnJoinedInterfaces(sock, mcastGroup, ttlSeconds = 0)
            }
            runCatching { sock.close() }
        }
        val ann = announcerThread
        val resp = responderThread
        ann?.interrupt()
        resp?.interrupt()
        runCatching { ann?.join(SHUTDOWN_JOIN_MS) }
        runCatching { resp?.join(SHUTDOWN_JOIN_MS) }
        announcerThread = null
        responderThread = null
        synchronized(sendLock) {
            joinedByName.clear()
            joinedDefaultFallback = false
            joinedInterfaces = emptyList()
        }
    }

    internal fun matchingQuestions(questions: List<DnsQuestion>): List<DnsQuestion> {
        val svcLower = serviceFqdn.lowercase(Locale.ROOT)
        val instLower = instanceFqdn.lowercase(Locale.ROOT)
        val hostLower = hostFqdn.lowercase(Locale.ROOT)
        return questions.filter { q ->
            if (q.qclass != CLASS_IN && q.qclass != CLASS_ANY) return@filter false
            when (q.name.lowercase(Locale.ROOT)) {
                svcLower, DNS_SD_ENUM_FQDN -> q.qtype == TYPE_PTR || q.qtype == TYPE_ANY
                instLower -> q.qtype == TYPE_SRV || q.qtype == TYPE_TXT || q.qtype == TYPE_ANY
                hostLower -> q.qtype == TYPE_A || q.qtype == TYPE_ANY
                else -> false
            }
        }
    }

    internal fun shouldRespondToQuestions(questions: List<DnsQuestion>): Boolean =
        matchingQuestions(questions).isNotEmpty()

    internal data class DnsQuestion(
        val name: String,
        val qtype: Int,
        val qclass: Int,
        val unicastResponse: Boolean,
    )

    companion object {
        const val MDNS_GROUP_V4 = "224.0.0.251"
        const val MDNS_PORT = 5353
        const val MULTICAST_MIN_INTERVAL_MS = 1_000L
        const val UNICAST_PEER_MIN_INTERVAL_MS = 1_000L
        const val UNICAST_GLOBAL_MIN_INTERVAL_MS = 200L
        private const val MULTICAST_JITTER_MIN_MS = 20L
        private const val MULTICAST_JITTER_MAX_MS = 120L
        private const val MAX_RATE_LIMIT_PEERS = 256
        private const val SHUTDOWN_JOIN_MS = 500L

        private val DEFAULT_ADDRESS_PROVIDER: () -> Inet4Address? = ::resolveBestLanIpv4

        internal fun createMulticastSocket(port: Int = MDNS_PORT): MulticastSocket =
            MulticastSocket(null).apply {
                reuseAddress = true
                runCatching { setOption(StandardSocketOptions.SO_REUSEPORT, true) }
                timeToLive = 255
                soTimeout = 1_500
                bind(InetSocketAddress(port))
            }

        const val SERVICE_TYPE = "_dialbird-dvr._tcp."
        const val LOCAL_DOMAIN = "local."
        const val DNS_SD_ENUM_FQDN = "_services._dns-sd._udp.local."
        const val DEFAULT_TTL_SEC = 120

        const val TYPE_A = 1
        const val TYPE_PTR = 12
        const val TYPE_TXT = 16
        const val TYPE_SRV = 33
        const val TYPE_ANY = 255
        const val CLASS_IN = 0x0001
        const val CLASS_ANY = 0x00FF
        const val CLASS_IN_CACHE_FLUSH = 0x8001

        private fun sanitizeLabel(raw: String): String {
            val cleaned = raw.trim()
                .replace(Regex("[^A-Za-z0-9_-]"), "-")
                .trim('-')
                .take(48)
            return cleaned.ifEmpty { "DialbirdPC" }
        }

        private fun defaultHostLabel(): String {
            val host = runCatching { InetAddress.getLocalHost().hostName }.getOrNull().orEmpty()
            return sanitizeLabel(host.substringBefore('.'))
        }

        private fun defaultInstanceName(): String = "Dialbird-${defaultHostLabel()}"

        private val VIRTUAL_OR_TUNNEL_IFACE_RE = Regex(
            """(^|[^a-z0-9])(vethernet|hyper-v|virtualbox|vboxnet|vbox|vmware|vmnet|docker\d*|br-[a-f0-9]+|veth|wsl|tailscale|wireguard|zerotier|utun\d*|tun\d+|tap\d+|wg\d+|teredo|isatap|loopback|npcap|km-test|virtual)([^a-z0-9]|$)""",
        )

        internal fun isVirtualOrTunnelInterfaceName(name: String, displayName: String): Boolean {
            val lowName = name.trim().lowercase(Locale.ROOT)
            val lowDisplay = displayName.trim().lowercase(Locale.ROOT)
            return VIRTUAL_OR_TUNNEL_IFACE_RE.containsMatchIn(lowName) ||
                VIRTUAL_OR_TUNNEL_IFACE_RE.containsMatchIn(lowDisplay)
        }

        internal fun isUsableLanInterface(iface: NetworkInterface): Boolean {
            if (!iface.isUp || iface.isLoopback || iface.isVirtual || iface.isPointToPoint) return false
            if (isVirtualOrTunnelInterfaceName(iface.name.orEmpty(), iface.displayName.orEmpty())) return false
            return true
        }

        internal fun resolveIpv4ForInterface(iface: NetworkInterface): Inet4Address? {
            val addrs = iface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isMulticastAddress && !it.isAnyLocalAddress }
            return addrs.firstOrNull { it.isSiteLocalAddress } ?: addrs.firstOrNull()
        }

        fun resolveBestLanIpv4(): Inet4Address? = runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces().toList()
            val addrs = ifaces
                .filter(::isUsableLanInterface)
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isMulticastAddress && !it.isAnyLocalAddress }
            addrs.firstOrNull { it.isSiteLocalAddress } ?: addrs.firstOrNull()
        }.getOrNull()

        private fun encodeNameBytes(fqdn: String): ByteArray {
            val baos = ByteArrayOutputStream(64)
            writeDnsName(DataOutputStream(baos), fqdn)
            return baos.toByteArray()
        }

        private fun writeDnsName(out: DataOutputStream, fqdn: String) {
            val labels = fqdn.trimEnd('.').split('.').filter { it.isNotEmpty() }
            for (label in labels) {
                val bytes = label.toByteArray(Charsets.UTF_8)
                val len = bytes.size.coerceAtMost(63)
                out.writeByte(len)
                out.write(bytes, 0, len)
            }
            out.writeByte(0)
        }

        internal fun parseQueryQuestions(data: ByteArray, length: Int): List<DnsQuestion> {
            val len = minOf(length, data.size)
            if (len < 12) return emptyList()
            val flags = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
            if ((flags and 0x8000) != 0) return emptyList() // Response, not query
            val qdCount = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
            if (qdCount <= 0 || qdCount > 64) return emptyList()

            val questions = ArrayList<DnsQuestion>(qdCount)
            var offset = 12
            for (i in 0 until qdCount) {
                val decoded = readDnsName(data, len, offset) ?: return questions
                offset = decoded.second
                if (offset + 4 > len) return questions
                val qtype = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
                val rawClass = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
                offset += 4
                val unicast = (rawClass and 0x8000) != 0
                questions.add(
                    DnsQuestion(
                        name = decoded.first,
                        qtype = qtype,
                        qclass = rawClass and 0x7FFF,
                        unicastResponse = unicast,
                    ),
                )
            }
            return questions
        }

        private fun readDnsName(data: ByteArray, len: Int, startOffset: Int): Pair<String, Int>? {
            val labels = ArrayList<String>()
            var pos = startOffset
            var endPos = -1
            var jumps = 0
            while (pos < len) {
                val b = data[pos].toInt() and 0xFF
                if (b == 0) {
                    if (endPos < 0) endPos = pos + 1
                    break
                }
                if ((b and 0xC0) == 0xC0) {
                    if (pos + 1 >= len) return null
                    val ptr = ((b and 0x3F) shl 8) or (data[pos + 1].toInt() and 0xFF)
                    if (ptr >= len || ++jumps > 16) return null
                    if (endPos < 0) endPos = pos + 2
                    pos = ptr
                    continue
                }
                if ((b and 0xC0) != 0) return null
                val labelLen = b and 0x3F
                pos++
                if (pos + labelLen > len) return null
                labels.add(String(data, pos, labelLen, Charsets.UTF_8))
                pos += labelLen
            }
            if (endPos < 0 || labels.isEmpty()) return null
            return (labels.joinToString(".") + ".") to endPos
        }
    }
}
