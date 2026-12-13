package com.dialbird.app.data.config



import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.recording.ProviderQuota
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.datetime.toKotlinTimeZone
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class LanOnboardingServerCompanionBase()

/**
 * Per-peer key for [LanPinAttemptLimiter]: the FULL remote address (IPv6 scope id dropped).
 *
 * IPv6 used to be keyed by its /64 prefix, but every SLAAC host on a home LAN shares that /64, so
 * any IPv6 LAN host (a) shared the user's per-peer lockout and could lock the user's phone/PC out
 * with 5 bad PINs, and (b) inherited the user's "authenticated" status and bypassed the global
 * guess budget. Address rotation no longer buys extra guesses because unauthenticated guesses are
 * capped by the limiter's global budget regardless of how many peer keys exist.
 */
fun lanPinPeerKey(remote: InetAddress?): String = when (remote) {
    null -> "unknown"
    is Inet6Address -> remote.address.joinToString("") { String.format(Locale.US, "%02x", it) }
    else -> remote.hostAddress ?: "unknown"
}

/**
 * Pure (clock-injected, not thread-safe: callers synchronize) brute-force limiter for the 6-digit
 * LAN onboarding PIN.
 *
 * Goals: brute force stays infeasible within one session, while unauthenticated LAN hosts can no
 * longer end a user's setup/clone session (previously 15 failures from ANY peer stopped it).
 *
 * Layers:
 *  1. Per-peer lockout with escalating backoff: every [perPeerMaxFailures] wrong PINs lock that
 *     peer for 60 s, then 120 s, 240 s, 480 s, capped at [maxPeerLockoutMs] (10 min).
 *  2. Global token bucket shared by all NOT-yet-authenticated peers: [globalBurst] tokens, one
 *     token refilled every [globalRefillIntervalMs]. Each wrong PIN costs one token. With no token
 *     left the request is throttled (429) WITHOUT evaluating the PIN, so throttled requests give
 *     an attacker no oracle and rotating spoofed IPs does not raise the guess rate. Correct PINs
 *     cost nothing. Peers that already authenticated this session bypass the global bucket (they
 *     stay subject to their own per-peer lockout) so an attacker draining the bucket cannot lock
 *     out the user's own phone/PC.
 *  3. Hard ceiling of [globalHardCeiling] total wrong PINs per session (backstop): afterwards the
 *     PIN is treated as burned for unauthenticated peers. The session is only stopped when no
 *     peer has authenticated yet; unauthenticated failures never end a session that has already
 *     served an authenticated peer.
 *
 * Math (defaults, 10-minute session lifetime, PIN space 10^6):
 *  - Unauthenticated wrong guesses that get evaluated, summed over ANY number of peers/IPs:
 *    <= burst + lifetime / refill = 20 + 600 s / 3 s = 220.
 *  - An attacker spoofing an already-authenticated peer key bypasses the bucket but is held by
 *    that peer's escalating lockout: 5 guesses per window at t=0, 60, 180, 420 s -> <= 20 more
 *    (25 with generous rounding) per authenticated peer.
 *  - Success probability per session <= ~245 / 10^6 ~= 0.025 %.
 *  - Expected brute-force time at the sustained global rate (1 guess / 3 s): 5*10^5 guesses
 *    * 3 s ~= 1.5*10^6 s ~= 17 days, i.e. ~2,500 back-to-back sessions, each requiring the user
 *    to restart QR setup on the TV (which also rotates the PIN) -- far beyond the 10-minute
 *    session lifetime.
 *  - The hard ceiling (1,000) cannot be reached within one session at these rates (max 220), so
 *    it is pure defence in depth if the rates or lifetime are ever changed.
 */
class LanPinAttemptLimiter(
    private val perPeerMaxFailures: Int = 5,
    private val basePeerLockoutMs: Long = 60_000L,
    private val maxPeerLockoutMs: Long = 10 * 60_000L,
    private val globalBurst: Int = 20,
    private val globalRefillIntervalMs: Long = 3_000L,
    private val globalHardCeiling: Int = 1_000,
    private val maxTrackedPeers: Int = 1_024,
) {
    enum class Kind {
        /** PIN matched; the peer is now authenticated for this session. */
        ACCEPTED,
        /** Wrong PIN, no lockout yet. */
        INVALID,
        /** Wrong PIN that just triggered this peer's lockout. */
        PEER_LOCKED_NOW,
        /** Peer is in its lockout window; PIN not evaluated. */
        PEER_LOCKED,
        /** Global failure budget exhausted; PIN not evaluated. Throttle only, never stops the session. */
        GLOBAL_THROTTLED,
        /** Peer table is full of locked/tracked peers; PIN not evaluated. */
        TOO_MANY_PEERS,
        /** Session-wide hard ceiling of wrong PINs reached; PIN not evaluated for unauthenticated peers. */
        PIN_BURNED,
    }

    data class Outcome(val kind: Kind, val stopSession: Boolean = false, val retryAfterMs: Long = 0L)

    private class PeerState(var failedAttempts: Int = 0, var lockoutUntilMs: Long = 0L, var lockoutCount: Int = 0)

    private val peers = HashMap<String, PeerState>()
    private val authenticatedPeers = HashSet<String>()
    private var tokens: Double = globalBurst.toDouble()
    private var lastRefillMs: Long = Long.MIN_VALUE
    var totalFailures: Int = 0
        private set

    val hasAuthenticatedPeer: Boolean get() = authenticatedPeers.isNotEmpty()

    fun reset() {
        peers.clear()
        authenticatedPeers.clear()
        tokens = globalBurst.toDouble()
        lastRefillMs = Long.MIN_VALUE
        totalFailures = 0
    }

    /**
     * Decides whether [peerKey] may have its PIN checked at [nowMs] (monotonic ms) and records the
     * result. [pinMatches] is only invoked when the attempt is allowed to be evaluated.
     */
    fun attempt(peerKey: String, nowMs: Long, pinMatches: () -> Boolean): Outcome {
        refill(nowMs)
        val authenticated = peerKey in authenticatedPeers
        val existing = peers[peerKey]
        if (existing != null && nowMs < existing.lockoutUntilMs) {
            return Outcome(Kind.PEER_LOCKED, retryAfterMs = existing.lockoutUntilMs - nowMs)
        }
        if (!authenticated) {
            if (totalFailures >= globalHardCeiling) {
                return Outcome(Kind.PIN_BURNED, stopSession = !hasAuthenticatedPeer)
            }
            if (tokens < 1.0) {
                val wait = ((1.0 - tokens) * globalRefillIntervalMs).toLong().coerceAtLeast(1L)
                return Outcome(Kind.GLOBAL_THROTTLED, retryAfterMs = wait)
            }
            if (existing == null && peers.size >= maxTrackedPeers) {
                peers.entries.removeIf { (key, s) ->
                    key !in authenticatedPeers && s.lockoutUntilMs <= nowMs && s.failedAttempts == 0 && s.lockoutCount == 0
                }
                if (peers.size >= maxTrackedPeers) {
                    peers.entries.removeIf { (key, s) -> key !in authenticatedPeers && s.lockoutUntilMs <= nowMs }
                }
                if (peers.size >= maxTrackedPeers) return Outcome(Kind.TOO_MANY_PEERS)
            }
        }
        if (pinMatches()) {
            authenticatedPeers += peerKey
            peers[peerKey]?.failedAttempts = 0
            return Outcome(Kind.ACCEPTED)
        }
        totalFailures++
        if (!authenticated) tokens -= 1.0
        val state = existing ?: PeerState().also { peers[peerKey] = it }
        state.failedAttempts++
        if (state.failedAttempts >= perPeerMaxFailures) {
            state.failedAttempts = 0
            state.lockoutCount++
            val duration = peerLockoutDurationMs(state.lockoutCount)
            state.lockoutUntilMs = nowMs + duration
            return Outcome(Kind.PEER_LOCKED_NOW, retryAfterMs = duration)
        }
        return Outcome(Kind.INVALID)
    }

    /** Escalating per-peer lockout: base * 2^(n-1), capped. [lockoutNumber] is 1-based. */
    fun peerLockoutDurationMs(lockoutNumber: Int): Long {
        val shift = (lockoutNumber - 1).coerceIn(0, 20)
        return (basePeerLockoutMs shl shift).coerceAtMost(maxPeerLockoutMs)
    }

    private fun refill(nowMs: Long) {
        if (lastRefillMs == Long.MIN_VALUE) {
            lastRefillMs = nowMs
            return
        }
        val elapsed = nowMs - lastRefillMs
        if (elapsed <= 0L) return
        tokens = (tokens + elapsed.toDouble() / globalRefillIntervalMs).coerceAtMost(globalBurst.toDouble())
        lastRefillMs = nowMs
    }
}

/**
 * Ephemeral LAN-only HTTPS server for TV playlist onboarding from a phone or PC browser.
 * Binds to the selected LAN interface, enforces Host validation,
 * per-peer PIN rate-limiting, concurrency caps, and 10-minute auto-expiry.
 */
class LanOnboardingServer(
    private val onAddSource: suspend (PlaylistSourceEntity, SourceSecrets) -> String,
    private val onImportBackupJson: suspend (String) -> String,
    private val onTimeoutStop: () -> Unit = {},
    private val defaultLangTag: String = "en",
    private val onExportBackupJson: (suspend (Boolean) -> String)? = null,
    private val onLockoutStop: (() -> Unit)? = null,
    private val onImportBackupJsonWithPassphrase: (suspend (String, String?) -> String)? = null,
    private val zoneIdProvider: () -> java.time.ZoneId = { java.time.ZoneId.systemDefault() },
    private val onConfigureJellyfin: (suspend (serverUrl: String, username: String, password: String) -> String)? = null,
    private val onConfigureSmb: (suspend (WebSmbSubmission) -> String)? = null,
    private val editorHandler: LanPlaylistEditorHandler? = null,
    private val editorHtmlProvider: (() -> String?)? = null,
) : LanOnboardingEndpoint {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val rng = SecureRandom()
    private val activeClientSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val pinLimiter = LanPinAttemptLimiter()

    @Volatile
    private var activeDefaultLang: String = normalizeLanguageTag(defaultLangTag) ?: "en"

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile override var certificateFingerprint: String = ""
        private set
    private var sessionGeneration: Long = 0L
    @Volatile override var currentGeneration: Long = 0L
        private set
    private var acceptJob: Job? = null
    private var timeoutJob: Job? = null
    private var discoveryJob: Job? = null
    @Volatile private var discoverySocket: java.net.DatagramSocket? = null
    @Volatile var cloneExportMode: Boolean = false
        private set
    @Volatile var cloneIncludeCredentials: Boolean = false
        private set

    @Volatile
    override var boundHostIp: String = ""
        private set

    @Volatile
    var boundPort: Int = DEFAULT_PORT
        private set

    @Volatile
    override var activePin: String = ""
        private set

    @Volatile
    override var isRunning: Boolean = false
        private set

    /**
     * The LAN playlist editor page, or null when the editor is unavailable: no backend handler, or the
     * platform does not bundle the page (a missing or blank asset). Never serve an empty 200 page.
     */
    internal fun resolveEditorHtml(): String? {
        if (editorHandler == null) return null
        val provider = editorHtmlProvider ?: return null
        return runCatching { provider() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** Whether the setup page should link to `/editor` (cached: bundled assets do not change at runtime). */
    internal fun isEditorAvailable(): Boolean = editorAvailable

    private val editorAvailable: Boolean by lazy { resolveEditorHtml() != null }

    override fun setDefaultLanguage(langTag: String) {
        activeDefaultLang = normalizeLanguageTag(langTag) ?: "en"
    }

    @Synchronized
    override fun start(
        scope: CoroutineScope,
        port: Int,
        bindHostIp: String?,
        langTag: String?,
        cloneExportMode: Boolean,
        cloneIncludeCredentials: Boolean,
    ): Int {
        stop(notifyTimeout = false)
        this.cloneExportMode = cloneExportMode
        this.cloneIncludeCredentials = cloneExportMode && cloneIncludeCredentials
        if (!langTag.isNullOrBlank()) {
            activeDefaultLang = normalizeLanguageTag(langTag) ?: activeDefaultLang
        }
        activePin = String.format(Locale.US, "%06d", rng.nextInt(1_000_000))
        synchronized(pinLimiter) {
            pinLimiter.reset()
        }

        val rawIp = bindHostIp?.trim()?.removePrefix("[")?.removeSuffix("]")?.substringBefore('%')?.trim().orEmpty()
        if (rawIp.isEmpty() || rawIp == "0.0.0.0" || rawIp == "127.0.0.1" || rawIp == "::1") {
            throw IllegalStateException("No non-loopback LAN address available for QR setup")
        }
        val targetAddr = InetAddress.getByName(rawIp)
        if (targetAddr.isLoopbackAddress || targetAddr.isAnyLocalAddress) {
            throw IllegalStateException("Refusing to bind LAN onboarding server to loopback/any-local address")
        }
        val canonicalIp = canonicalizeLanIp(targetAddr)

        val (ss, fingerprint) = PairingTls.createServer(rotateKey = cloneExportMode, bindAddress = targetAddr)
        ss.reuseAddress = true
        certificateFingerprint = fingerprint
        try {
            try {
                ss.bind(InetSocketAddress(targetAddr, port))
            } catch (_: Exception) {
                // Retry on an ephemeral port on the SAME LAN interface rather than falling back to loopback
                ss.bind(InetSocketAddress(targetAddr, 0))
            }
        } catch (bindErr: Exception) {
            runCatching { ss.close() }
            throw bindErr
        }
        val myGen = ++sessionGeneration
        currentGeneration = myGen
        boundHostIp = ss.inetAddress?.let(::canonicalizeLanIp) ?: canonicalIp
        boundPort = ss.localPort
        serverSocket = ss
        val sessionSemaphore = Semaphore(8)
        isRunning = true

        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && isRunning && currentGeneration == myGen && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Exception) {
                    if (!isRunning || currentGeneration != myGen || ss.isClosed) break
                    continue
                }
                if (!sessionSemaphore.tryAcquire()) {
                    runCatching { client.close() }
                    continue
                }
                activeClientSockets.add(client)
                launch(Dispatchers.IO) {
                    try {
                        handleClient(client)
                    } catch (_: IOException) {
                        // Browsers can close their first handshake while showing the certificate prompt.
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (failure: Throwable) {
                        java.util.logging.Logger.getLogger("LanOnboardingServer").warning("Client request failed (${failure.javaClass.simpleName})")
                    } finally {
                        activeClientSockets.remove(client)
                        runCatching { client.close() }
                        sessionSemaphore.release()
                    }
                }
            }
        }
        timeoutJob = scope.launch(Dispatchers.IO) {
            delay(10 * 60_000L)
            stopIfGeneration(myGen, notifyTimeout = true)
        }
        if (this.cloneExportMode) {
            discoveryJob = scope.launch(Dispatchers.IO) {
                runCloneDiscoveryResponder(myGen)
            }
        }
        return ss.localPort
    }

    private fun runCloneDiscoveryResponder(myGen: Long) {
        val rawSock = runCatching { java.net.DatagramSocket(null) }.getOrNull() ?: return
        val sock = try {
            rawSock.apply {
                reuseAddress = true
                bind(InetSocketAddress(LanTvCloneClient.DISCOVERY_PORT))
                soTimeout = 600
            }
        } catch (_: Exception) {
            runCatching { rawSock.close() }
            return
        }
        discoverySocket = sock
        val deviceLabel = com.dialbird.app.recording.SmbSharedDvrIndex.localDeviceLabel()
            .replace('|', ' ')
            .take(36)
        // Do not broadcast TLS fingerprint bytes over unauthenticated UDP; importing TVs must
        // read >=32 hex characters directly from the sharing TV's screen.
        val replyBytes = "${LanTvCloneClient.DISCOVERY_REPLY_PREFIX}$boundPort|VERIFY_ON_TV|$deviceLabel"
            .toByteArray(Charsets.UTF_8)
        val recvBuf = ByteArray(256)
        try {
            sock.use { s ->
                while (isRunning && currentGeneration == myGen && cloneExportMode && !s.isClosed) {
                    val pkt = java.net.DatagramPacket(recvBuf, recvBuf.size)
                    try {
                        s.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    if (!isAllowedLanAddress(pkt.address)) continue
                    val msg = String(pkt.data, 0, pkt.length, Charsets.US_ASCII).trim()
                    if (msg == LanTvCloneClient.DISCOVERY_QUERY) {
                        runCatching {
                            s.send(java.net.DatagramPacket(replyBytes, replyBytes.size, pkt.address, pkt.port))
                        }
                    }
                }
            }
        } finally {
            if (discoverySocket === sock) {
                discoverySocket = null
            }
        }
    }

    @Synchronized
    override fun stopIfGeneration(expectedGen: Long, notifyTimeout: Boolean) {
        if (sessionGeneration != expectedGen) return
        stop(notifyTimeout = notifyTimeout)
    }

    @Synchronized
    override fun stop(notifyTimeout: Boolean) {
        val wasRunning = isRunning
        sessionGeneration++
        currentGeneration = sessionGeneration
        isRunning = false
        cloneExportMode = false
        cloneIncludeCredentials = false
        discoveryJob?.cancel()
        discoveryJob = null
        runCatching { discoverySocket?.close() }
        discoverySocket = null
        timeoutJob?.cancel()
        timeoutJob = null
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        val socketsSnapshot = activeClientSockets.toList()
        activeClientSockets.clear()
        for (client in socketsSnapshot) {
            runCatching { client.close() }
        }
        runCatching { editorHandler?.cancelAllProbes() }
        if (wasRunning && notifyTimeout) {
            onTimeoutStop()
        }
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { s ->
            // Guard slow TLS handshakes against starving the 8 worker slots.
            s.soTimeout = HANDSHAKE_TIMEOUT_MS
            if (s is javax.net.ssl.SSLSocket) {
                s.startHandshake()
            }
            val deadlineNanos = System.nanoTime() + REQUEST_READ_DEADLINE_MS * 1_000_000L
            s.soTimeout = REQUEST_READ_DEADLINE_MS.toInt()
            val out = s.getOutputStream()
            val remote = s.inetAddress
            val defaultStrings = stringsFor(activeDefaultLang)
            if (!isAllowedLanAddress(remote)) {
                writeResponse(out, 403, "application/json", """{"ok":false,"error":${jsonEscape(defaultStrings.errLanOnly)}}""")
                return
            }

            val input = BufferedInputStream(s.getInputStream(), 8192)
            val req = readHttpRequest(s, input, deadlineNanos) ?: return
            val lang = negotiateLanguage(
                query = req.query,
                acceptLanguage = req.headers["accept-language"],
                fallbackTag = activeDefaultLang,
                headerOverride = req.headers["x-setup-lang"],
            )
            val strings = stringsFor(lang)
            if (req.statusErrorCode != 0) {
                writeResponse(
                    out,
                    req.statusErrorCode,
                    "application/json",
                    """{"ok":false,"error":${jsonEscape(req.statusErrorMessage)}}""",
                )
                return
            }
            if (!isAllowedHostHeader(req.headers["host"], s.localAddress?.hostAddress)) {
                writeResponse(out, 403, "application/json", """{"ok":false,"error":${jsonEscape(strings.errInvalidHost)}}""")
                return
            }
            if (req.method == "POST" && !isAllowedOriginHeader(req.headers["origin"], s.localAddress?.hostAddress, s.localPort)) {
                writeResponse(out, 403, "application/json", """{"ok":false,"error":${jsonEscape(strings.errInvalidHost)}}""")
                return
            }

            // Strict mode isolation: while clone sharing is active, reject all onboarding/restore routes.
            if (cloneExportMode && !(req.method == "POST" && req.path == "/api/clone-export")) {
                writeResponse(out, 403, "application/json", """{"ok":false,"error":${jsonEscape(strings.errRouteDisabledClone)}}""")
                return
            }

            val peerKey = lanPinPeerKey(remote)
            when {
                req.method == "GET" && (req.path == "/" || req.path.startsWith("/?")) -> {
                    writeResponse(out, 200, "text/html; charset=utf-8", buildSetupHtml(lang))
                }
                req.method == "GET" && (req.path == "/editor" || req.path.startsWith("/editor?")) -> {
                    val editorHtml = resolveEditorHtml()
                    if (editorHtml == null) {
                        writeResponse(out, 404, "text/plain; charset=utf-8", strings.errNotFound)
                    } else {
                        writeResponse(out, 200, "text/html; charset=utf-8", localizeEditorHtml(editorHtml, lang))
                    }
                }
                req.method == "POST" && req.path == "/api/source" -> {
                    val pinCheck = verifyPinResult(peerKey, req.headers["x-setup-pin"].orEmpty(), lang, stopOnSessionLockout = false)
                    if (!pinCheck.ok) {
                        writeResponse(
                            out,
                            pinCheck.httpStatus,
                            "application/json",
                            """{"ok":false,"errorCode":${jsonEscape(pinCheck.errorCode)},"error":${jsonEscape(pinCheck.message)}}""",
                        )
                        if (pinCheck.shouldStopSession) {
                            stop(notifyTimeout = false)
                            onLockoutStop?.invoke()
                        }
                        return
                    }
                    if (req.body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
                        writeResponse(out, 413, "application/json", """{"ok":false,"error":${jsonEscape(strings.errPayloadTooLarge)}}""")
                        return
                    }
                    val sub = runCatching { json.decodeFromString<WebSourceSubmission>(req.body) }.getOrNull()
                    if (sub == null) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errMalformedJson)}}""")
                        return
                    }
                    val lengthError = validateSubmissionFieldLengths(sub, lang)
                    if (lengthError != null) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(lengthError)}}""")
                        return
                    }
                    val (entity, secrets) = when (val built = buildSourceFromSubmission(sub, lang, zoneIdProvider())) {
                        is SourceSubmissionBuild.Rejected -> {
                            writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(built.error)}}""")
                            return
                        }
                        is SourceSubmissionBuild.Ok -> built.entity to built.secrets
                    }
                    val msg = try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            onAddSource(entity, secrets)
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (bad: IllegalArgumentException) {
                        val safeErr = bad.message?.trim()?.take(180)?.takeIf { it.isNotEmpty() } ?: strings.errSaveFailed
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(safeErr)}}""")
                        return
                    } catch (badState: IllegalStateException) {
                        val safeErr = badState.message?.trim()?.take(180)?.takeIf { it.isNotEmpty() } ?: strings.errSaveFailed
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(safeErr)}}""")
                        return
                    } catch (_: Exception) {
                        writeResponse(out, 503, "application/json", """{"ok":false,"error":${jsonEscape(strings.errSaveFailed)}}""")
                        return
                    }
                    writeResponse(out, 200, "application/json", """{"ok":true,"message":${jsonEscape(msg)}}""")
                }
                req.method == "POST" && req.path == "/api/jellyfin" -> {
                    val handler = onConfigureJellyfin
                    if (handler == null) {
                        writeResponse(out, 404, "application/json", """{"ok":false,"error":${jsonEscape(strings.errNotFound)}}""")
                        return
                    }
                    val pinCheck = verifyPinResult(peerKey, req.headers["x-setup-pin"].orEmpty(), lang, stopOnSessionLockout = false)
                    if (!pinCheck.ok) {
                        writeResponse(
                            out,
                            pinCheck.httpStatus,
                            "application/json",
                            """{"ok":false,"errorCode":${jsonEscape(pinCheck.errorCode)},"error":${jsonEscape(pinCheck.message)}}""",
                        )
                        if (pinCheck.shouldStopSession) {
                            stop(notifyTimeout = false)
                            onLockoutStop?.invoke()
                        }
                        return
                    }
                    if (req.body.toByteArray(Charsets.UTF_8).size > 8 * 1024) {
                        writeResponse(out, 413, "application/json", """{"ok":false,"error":${jsonEscape(strings.errPayloadTooLarge)}}""")
                        return
                    }
                    val sub = runCatching { json.decodeFromString<WebJellyfinSubmission>(req.body) }.getOrNull()
                    if (sub == null) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errMalformedJson)}}""")
                        return
                    }
                    val cleanUrl = sub.serverUrl.trim().trimEnd('/')
                    val cleanUser = sub.username.trim()
                    if (cleanUrl.length > MAX_URL_LENGTH || cleanUser.length > MAX_NAME_LENGTH || sub.password.length > MAX_HEADER_LENGTH) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errFieldTooLong)}}""")
                        return
                    }
                    if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(cleanUrl)) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errUnsafeUrl)}}""")
                        return
                    }
                    if (StreamUrlResolver.isStrictHttpsCredentialsEnabled() && !cleanUrl.startsWith("https://", ignoreCase = true)) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errHttpsRequired)}}""")
                        return
                    }
                    if (cleanUser.isEmpty()) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(jellyfinStringsFor(lang).userRequiredError)}}""")
                        return
                    }
                    val res = runCatching {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            handler.invoke(cleanUrl, cleanUser, sub.password)
                        }
                    }
                    res.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                    if (res.isSuccess) {
                        writeResponse(out, 200, "application/json", """{"ok":true,"message":${jsonEscape(res.getOrDefault(strings.jsDone))}}""")
                    } else {
                        val safeErr = res.exceptionOrNull()?.message?.take(180)?.ifBlank { strings.errSaveFailed } ?: strings.errSaveFailed
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(safeErr)}}""")
                    }
                }
                req.method == "POST" && req.path == "/api/restore" -> {
                    val pinCheck = verifyPinResult(peerKey, req.headers["x-setup-pin"].orEmpty(), lang, stopOnSessionLockout = false)
                    if (!pinCheck.ok) {
                        writeResponse(
                            out,
                            pinCheck.httpStatus,
                            "application/json",
                            """{"ok":false,"errorCode":${jsonEscape(pinCheck.errorCode)},"error":${jsonEscape(pinCheck.message)}}""",
                        )
                        if (pinCheck.shouldStopSession) {
                            stop(notifyTimeout = false)
                            onLockoutStop?.invoke()
                        }
                        return
                    }
                    if (req.body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
                        writeResponse(out, 413, "application/json", """{"ok":false,"error":${jsonEscape(strings.errPayloadTooLarge)}}""")
                        return
                    }
                    val rawPassB64 = req.headers["x-backup-passphrase-b64"]?.trim()
                    val passphrase = if (!rawPassB64.isNullOrEmpty()) {
                        val decoded = runCatching { String(Base64.getDecoder().decode(rawPassB64), Charsets.UTF_8) }.getOrNull()
                        if (decoded == null) {
                            val errMsg = "${strings.errRestoreFailedPrefix}${strings.errBackupPassInvalid}"
                            writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(errMsg)}}""")
                            return
                        }
                        decoded.takeIf { it.isNotEmpty() }
                    } else {
                        req.headers["x-backup-passphrase"]?.takeIf { it.isNotEmpty() }
                    }
                    val result = runCatching {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            onImportBackupJsonWithPassphrase?.invoke(req.body, passphrase) ?: onImportBackupJson(req.body)
                        }
                    }
                    result.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                    if (result.isSuccess) {
                        writeResponse(out, 200, "application/json", """{"ok":true,"message":${jsonEscape(result.getOrDefault(strings.jsRestored))}}""")
                    } else {
                        val err = result.exceptionOrNull()
                        val chain = generateSequence(err) { it.cause }
                        val detail = when {
                            chain.any { it is EncryptedBackupPassphraseRequiredException } -> strings.errBackupPassRequired
                            chain.any { it is InvalidBackupPassphraseException } -> strings.errBackupPassInvalid
                            err is IllegalArgumentException && !err.message.isNullOrBlank() -> err.message!!.trim().take(180)
                            else -> strings.errInvalidBackup
                        }
                        val errMsg = "${strings.errRestoreFailedPrefix}$detail"
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(errMsg)}}""")
                    }
                }
                req.method == "POST" && req.path == "/api/clone-export" -> {
                    val exporter = onExportBackupJson
                    if (!cloneExportMode || exporter == null) {
                        writeResponse(out, 403, "application/json", """{"ok":false,"error":${jsonEscape(strings.errCloneNotActive)}}""")
                        return
                    }
                    val pinCheck = verifyPinResult(peerKey, req.headers["x-setup-pin"].orEmpty(), lang, stopOnSessionLockout = false)
                    if (!pinCheck.ok) {
                        writeResponse(
                            out,
                            pinCheck.httpStatus,
                            "application/json",
                            """{"ok":false,"errorCode":${jsonEscape(pinCheck.errorCode)},"error":${jsonEscape(pinCheck.message)}}""",
                        )
                        if (pinCheck.shouldStopSession) {
                            stop(notifyTimeout = false)
                            onLockoutStop?.invoke()
                        }
                        return
                    }
                    val exported = runCatching { exporter.invoke(cloneIncludeCredentials) }
                    exported.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                    if (exported.isSuccess) {
                        val backupStr = exported.getOrThrow()
                        writeResponse(out, 200, "application/json", """{"ok":true,"backupJson":${jsonEscape(backupStr)}}""")
                    } else {
                        writeResponse(out, 500, "application/json", """{"ok":false,"error":${jsonEscape(strings.errCloneExportFailed)}}""")
                    }
                }
                req.method == "POST" && req.path == "/api/smb" -> {
                    val handler = onConfigureSmb
                    if (handler == null) {
                        writeResponse(out, 404, "application/json", """{"ok":false,"error":${jsonEscape(strings.errNotFound)}}""")
                        return
                    }
                    val pinCheck = verifyPinResult(peerKey, req.headers["x-setup-pin"].orEmpty(), lang, stopOnSessionLockout = false)
                    if (!pinCheck.ok) {
                        writeResponse(
                            out,
                            pinCheck.httpStatus,
                            "application/json",
                            """{"ok":false,"errorCode":${jsonEscape(pinCheck.errorCode)},"error":${jsonEscape(pinCheck.message)}}""",
                        )
                        if (pinCheck.shouldStopSession) {
                            stop(notifyTimeout = false)
                            onLockoutStop?.invoke()
                        }
                        return
                    }
                    if (req.body.toByteArray(Charsets.UTF_8).size > 8 * 1024) {
                        writeResponse(out, 413, "application/json", """{"ok":false,"error":${jsonEscape(strings.errPayloadTooLarge)}}""")
                        return
                    }
                    val sub = runCatching { json.decodeFromString<WebSmbSubmission>(req.body) }.getOrNull()
                    if (sub == null) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errMalformedJson)}}""")
                        return
                    }
                    val cleanHost = sub.host.trim()
                    val cleanShareRaw = sub.share.trim()
                    if (cleanHost.length > MAX_NAME_LENGTH || cleanShareRaw.length > MAX_NAME_LENGTH ||
                        sub.subdir.length > MAX_NAME_LENGTH || sub.username.length > MAX_NAME_LENGTH ||
                        sub.password.length > MAX_HEADER_LENGTH || sub.domain.length > MAX_NAME_LENGTH
                    ) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errFieldTooLong)}}""")
                        return
                    }
                    if (cleanHost.isNotEmpty() && !com.dialbird.app.recording.SmbRecordingStorage.isAllowedLanSmbHost(cleanHost)) {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errUnsafeUrl)}}""")
                        return
                    }
                    val cleanShare = if (cleanShareRaw.isEmpty()) "" else {
                        com.dialbird.app.recording.SmbRecordingStorage.sanitizeShareName(cleanShareRaw) ?: run {
                            writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errMalformedJson)}}""")
                            return
                        }
                    }
                    val cleanSubdir = com.dialbird.app.recording.SmbRecordingStorage.sanitizeSubdir(sub.subdir) ?: run {
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(strings.errMalformedJson)}}""")
                        return
                    }
                    val sanitized = sub.copy(
                        host = cleanHost,
                        share = cleanShare,
                        subdir = cleanSubdir.ifEmpty { "Dialbird" },
                        username = sub.username.trim(),
                        domain = sub.domain.trim(),
                    )
                    val res = runCatching {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            handler.invoke(sanitized)
                        }
                    }
                    res.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                    if (res.isSuccess) {
                        writeResponse(out, 200, "application/json", """{"ok":true,"message":${jsonEscape(res.getOrDefault(strings.jsDone))}}""")
                    } else {
                        val safeErr = res.exceptionOrNull()?.message?.take(180)?.ifBlank { strings.errSaveFailed } ?: strings.errSaveFailed
                        writeResponse(out, 400, "application/json", """{"ok":false,"error":${jsonEscape(safeErr)}}""")
                    }
                }
                req.path == "/api/editor/catalog" || req.path.startsWith("/api/editor/") -> {
                    val handler = editorHandler
                    if (handler == null) {
                        writeResponse(out, 404, "application/json", """{"ok":false,"error":${jsonEscape(strings.errNotFound)}}""")
                        return
                    }
                    val pinCheck = verifyPinResult(peerKey, req.headers["x-setup-pin"].orEmpty(), lang, stopOnSessionLockout = false)
                    if (!pinCheck.ok) {
                        writeResponse(
                            out,
                            pinCheck.httpStatus,
                            "application/json",
                            """{"ok":false,"errorCode":${jsonEscape(pinCheck.errorCode)},"error":${jsonEscape(pinCheck.message)}}""",
                        )
                        if (pinCheck.shouldStopSession) {
                            stop(notifyTimeout = false)
                            onLockoutStop?.invoke()
                        }
                        return
                    }
                    if (req.method == "POST" && req.body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
                        writeResponse(out, 413, "application/json", """{"ok":false,"error":${jsonEscape(strings.errPayloadTooLarge)}}""")
                        return
                    }
                    val (status, jsonBody) = when {
                        req.method == "GET" && (req.path == "/api/editor/catalog" || req.path.startsWith("/api/editor/catalog?")) ->
                            handler.handleGetCatalog()
                        req.method == "POST" && req.path == "/api/editor/channels" ->
                            handler.handlePatchChannels(req.body)
                        req.method == "POST" && req.path == "/api/editor/groups" ->
                            handler.handlePatchGroups(req.body)
                        req.method == "POST" && req.path == "/api/editor/epg" ->
                            handler.handleEpgAction(req.body)
                        req.method == "POST" && req.path == "/api/editor/probe" ->
                            handler.handleProbe(req.body)
                        req.method == "POST" && req.path == "/api/editor/probe/cancel" ->
                            handler.handleCancelProbe()
                        else -> 404 to """{"ok":false,"error":${jsonEscape(strings.errNotFound)}}"""
                    }
                    writeResponse(out, status, "application/json", jsonBody)
                }
                else -> {
                    writeResponse(out, 404, "text/plain; charset=utf-8", strings.errNotFound)
                }
            }
        }
    }

    private fun parseLiteralIpBytes(raw: String): ByteArray? {
        val clean = raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        if (clean.isEmpty()) return null
        if (':' in clean) {
            // Strict IPv6 literal syntax check so InetAddress.getByName never performs DNS lookup.
            if (!clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
                return null
            }
            return runCatching {
                val addr = InetAddress.getByName(clean)
                if (addr is java.net.Inet6Address) addr.address else null
            }.getOrNull()
        }
        // Strict dotted-quad IPv4 literal check (no DNS resolution).
        val parts = clean.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return bytes
    }

    fun sameHostOrIp(a: String, b: String): Boolean {
        val bytesA = parseLiteralIpBytes(a) ?: return false
        val bytesB = parseLiteralIpBytes(b) ?: return false
        return bytesA.contentEquals(bytesB)
    }

    fun isAllowedHostHeader(
        rawHostHeader: String?,
        localSocketIp: String?,
        localPort: Int = boundPort,
    ): Boolean {
        val hdr = rawHostHeader?.trim()?.lowercase(Locale.US) ?: return false
        val expectedHost = (localSocketIp ?: boundHostIp).trim().lowercase(Locale.US)
        val expectedPort = localPort.takeIf { it > 0 } ?: boundPort
        val hostPart: String
        val portPart: String?
        if (hdr.startsWith("[")) {
            val closeIdx = hdr.indexOf(']')
            if (closeIdx <= 1) return false
            hostPart = hdr.substring(1, closeIdx)
            val rest = hdr.substring(closeIdx + 1)
            portPart = when {
                rest.isEmpty() -> null
                rest.startsWith(":") -> rest.substring(1)
                else -> return false
            }
        } else {
            val colonIdx = hdr.indexOf(':')
            if (colonIdx >= 0) {
                if (hdr.indexOf(':', colonIdx + 1) >= 0) return false
                hostPart = hdr.substring(0, colonIdx)
                portPart = hdr.substring(colonIdx + 1)
            } else {
                hostPart = hdr
                portPart = null
            }
        }
        if (portPart != null) {
            val parsedPort = portPart.toIntOrNull() ?: return false
            if (parsedPort != expectedPort) return false
        }
        return sameHostOrIp(hostPart, expectedHost) || (boundHostIp.isNotEmpty() && sameHostOrIp(hostPart, boundHostIp))
    }

    fun isAllowedOriginHeader(
        rawOriginHeader: String?,
        localSocketIp: String?,
        localPort: Int = boundPort,
    ): Boolean {
        if (rawOriginHeader == null) return true
        val origin = rawOriginHeader.trim()
        if (origin.isEmpty()) return false
        val afterScheme = origin.substringAfter("://", "")
        if (!origin.startsWith("https://", ignoreCase = true) || afterScheme.isEmpty()) return false
        if (afterScheme.any { it == '/' || it == '?' || it == '#' || it == '@' }) return false
        val parsed = origin.toHttpUrlOrNull() ?: return false
        if (!parsed.isHttps || parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) return false
        val expectedPort = localPort.takeIf { it > 0 } ?: boundPort
        if (parsed.port != expectedPort) return false
        val originHost = parsed.host
        val expectedHost = (localSocketIp ?: boundHostIp)
        return sameHostOrIp(originHost, expectedHost) || (boundHostIp.isNotEmpty() && sameHostOrIp(originHost, boundHostIp))
    }

    fun validateSubmissionFieldLengths(
        sub: WebSourceSubmission,
        lang: String = activeDefaultLang,
    ): String? {
        val strings = stringsFor(lang)
        if (sub.name.trim().length > MAX_NAME_LENGTH) return strings.errNameTooLong
        val urlFields = listOf(
            sub.portalUrl,
            sub.playlistUrl,
            sub.epgUrl,
            sub.xtreamBaseUrl,
            sub.xtreamBackupBaseUrl,
            sub.dispatcharrUrl,
        )
        if (urlFields.any { it.trim().length > MAX_URL_LENGTH }) {
            return strings.errUrlTooLong
        }
        if (sub.dispatcharrProfile.trim().length > MAX_DISPATCHARR_PROFILE_LENGTH) {
            return strings.errFieldTooLong
        }
        val headerAndCredFields = listOf(
            sub.exportHeaderName,
            sub.exportHeaderValue,
            sub.userAgent,
            sub.xtreamUsername,
            sub.xtreamPassword,
            sub.portalUser,
            sub.portalPassword,
            sub.portalMac,
            sub.classificationMode,
            sub.preset,
            sub.hdhomerunHost,
            sub.manualExpiryDate,
        )
        if (headerAndCredFields.any { it.trim().length > MAX_HEADER_LENGTH }) {
            return strings.errFieldTooLong
        }
        return null
    }

    fun verifyPinResult(
        peerKey: String,
        supplied: String,
        lang: String = activeDefaultLang,
        stopOnSessionLockout: Boolean = true,
    ): PinCheckResult {
        val strings = stringsFor(lang)
        var shouldStopSession = false
        val result = synchronized(pinLimiter) {
            // Monotonic clock: wall-clock jumps must not shorten or lengthen lockouts.
            val nowMs = System.nanoTime() / 1_000_000L
            val outcome = pinLimiter.attempt(peerKey, nowMs) {
                val expected = activePin.toByteArray(Charsets.US_ASCII)
                val actual = supplied.trim().toByteArray(Charsets.US_ASCII)
                expected.isNotEmpty() && MessageDigest.isEqual(expected, actual)
            }
            when (outcome.kind) {
                LanPinAttemptLimiter.Kind.ACCEPTED -> PinCheckResult(ok = true, httpStatus = 200)
                LanPinAttemptLimiter.Kind.INVALID -> PinCheckResult(
                    ok = false,
                    httpStatus = 403,
                    errorCode = "PIN_INVALID",
                    message = strings.errPinInvalid,
                )
                LanPinAttemptLimiter.Kind.PEER_LOCKED_NOW -> PinCheckResult(
                    ok = false,
                    httpStatus = 429,
                    errorCode = "PIN_LOCKED_COOLDOWN",
                    message = pinLockoutMessage(strings.errPinLockedAttempts, lang, outcome.retryAfterMs),
                )
                LanPinAttemptLimiter.Kind.PEER_LOCKED -> PinCheckResult(
                    ok = false,
                    httpStatus = 429,
                    errorCode = "PIN_LOCKED_COOLDOWN",
                    message = pinLockoutMessage(strings.errPinLockedCooldown, lang, outcome.retryAfterMs),
                )
                LanPinAttemptLimiter.Kind.GLOBAL_THROTTLED -> PinCheckResult(
                    ok = false,
                    httpStatus = 429,
                    errorCode = "PIN_RATE_LIMITED",
                    message = strings.errPinLockedPeers,
                )
                LanPinAttemptLimiter.Kind.TOO_MANY_PEERS -> PinCheckResult(
                    ok = false,
                    httpStatus = 429,
                    errorCode = "PIN_LOCKED_TOO_MANY_PEERS",
                    message = strings.errPinLockedPeers,
                )
                LanPinAttemptLimiter.Kind.PIN_BURNED -> {
                    // Only reachable via the session-wide hard ceiling; it stops the session only
                    // when no peer has authenticated yet (see LanPinAttemptLimiter).
                    shouldStopSession = outcome.stopSession
                    PinCheckResult(
                        ok = false,
                        httpStatus = 429,
                        errorCode = "PIN_LOCKED_SESSION",
                        message = strings.errPinLockedSession,
                        shouldStopSession = outcome.stopSession,
                    )
                }
            }
        }
        if (shouldStopSession && stopOnSessionLockout) {
            stop(notifyTimeout = false)
            onLockoutStop?.invoke()
        }
        return result
    }

    private fun isAllowedLanAddress(addr: InetAddress?): Boolean {
        if (addr == null) return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        // Support RFC 4193 IPv6 ULA (fc00::/7)
        if (addr is Inet6Address) {
            val b0 = addr.address[0].toInt() and 0xFE
            if (b0 == 0xFC) return true
        }
        return false
    }

    private data class ParsedHttpReq(
        val method: String = "",
        val path: String = "",
        val query: String = "",
        val headers: Map<String, String> = emptyMap(),
        val body: String = "",
        val statusErrorCode: Int = 0,
        val statusErrorMessage: String = "",
    )

    private fun applyRemainingTimeout(socket: Socket, deadlineNanos: Long) {
        val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
        if (remainingMs <= 0L) {
            throw SocketTimeoutException("Request read deadline exceeded")
        }
        socket.soTimeout = remainingMs.coerceIn(1L, REQUEST_READ_DEADLINE_MS).toInt()
    }

    private fun readHttpRequest(socket: Socket, input: BufferedInputStream, deadlineNanos: Long): ParsedHttpReq? {
        return try {
            val headerBuf = ByteArrayOutputStream()
            var prev4 = 0
            var count = 0
            var foundEnd = false
            while (count < MAX_HEADER_BYTES) {
                if (System.nanoTime() >= deadlineNanos) {
                    return ParsedHttpReq(statusErrorCode = 408, statusErrorMessage = "Request timed out")
                }
                if (input.available() == 0) {
                    applyRemainingTimeout(socket, deadlineNanos)
                }
                val b = input.read()
                if (b < 0) return null
                headerBuf.write(b)
                count++
                prev4 = ((prev4 shl 8) or (b and 0xFF))
                if (prev4 == 0x0D0A0D0A) {
                    foundEnd = true
                    break
                }
            }
            if (!foundEnd) {
                return ParsedHttpReq(statusErrorCode = 431, statusErrorMessage = "Request headers too large")
            }
            val rawHeaders = headerBuf.toString("UTF-8")
            val lines = rawHeaders.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return null
            val reqParts = lines[0].split(' ')
            if (reqParts.size < 2) return ParsedHttpReq(statusErrorCode = 400, statusErrorMessage = "Malformed request line")
            val method = reqParts[0].uppercase(Locale.US)
            val fullTarget = reqParts[1]
            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val query = if (qIdx >= 0) fullTarget.substring(qIdx + 1) else ""
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val cIdx = lines[i].indexOf(':')
                if (cIdx > 0) {
                    headers[lines[i].substring(0, cIdx).trim().lowercase(Locale.US)] =
                        lines[i].substring(cIdx + 1).trim()
                }
            }

            val te = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
            val bodyBytes: ByteArray = if ("chunked" in te) {
                try {
                    readChunkedBody(socket, input, deadlineNanos)
                } catch (tooLarge: PayloadTooLargeException) {
                    return ParsedHttpReq(method, path, query, headers, statusErrorCode = 413, statusErrorMessage = tooLarge.message ?: "Payload Too Large")
                } catch (_: SocketTimeoutException) {
                    return ParsedHttpReq(method, path, query, headers, statusErrorCode = 408, statusErrorMessage = "Request timed out")
                } catch (_: Exception) {
                    return ParsedHttpReq(method, path, query, headers, statusErrorCode = 400, statusErrorMessage = "Malformed chunked body")
                }
            } else {
                val lenHdr = headers["content-length"]
                val parsedLen = if (lenHdr == null) 0L else (lenHdr.trim().toLongOrNull() ?: return ParsedHttpReq(
                    method,
                    path,
                    query,
                    headers,
                    statusErrorCode = 400,
                    statusErrorMessage = "Invalid Content-Length",
                ))
                if (parsedLen < 0L) {
                    return ParsedHttpReq(method, path, query, headers, statusErrorCode = 400, statusErrorMessage = "Negative Content-Length")
                }
                if (parsedLen > MAX_BODY_BYTES) {
                    return ParsedHttpReq(method, path, query, headers, statusErrorCode = 413, statusErrorMessage = "Payload exceeds 2 MiB limit")
                }
                val lenInt = parsedLen.toInt()
                val buf = ByteArray(lenInt)
                var readTotal = 0
                while (readTotal < lenInt) {
                    applyRemainingTimeout(socket, deadlineNanos)
                    val n = input.read(buf, readTotal, lenInt - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal < lenInt) {
                    return ParsedHttpReq(method, path, query, headers, statusErrorCode = 400, statusErrorMessage = "Truncated request body")
                }
                buf
            }
            val body = String(bodyBytes, Charsets.UTF_8)
            ParsedHttpReq(method, path, query, headers, body)
        } catch (_: SocketTimeoutException) {
            ParsedHttpReq(statusErrorCode = 408, statusErrorMessage = "Request timed out")
        }
    }

    private class PayloadTooLargeException(message: String) : RuntimeException(message)

    private fun readChunkedBody(socket: Socket, input: BufferedInputStream, deadlineNanos: Long): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readCrlfLine(socket, input, deadlineNanos) ?: throw EOFException("Unexpected EOF in chunk header")
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IllegalArgumentException("Bad chunk size")
            if (chunkSize < 0) throw IllegalArgumentException("Negative chunk")
            if (chunkSize == 0) {
                // Consume optional trailing empty line
                readCrlfLine(socket, input, deadlineNanos)
                break
            }
            if (out.size().toLong() + chunkSize.toLong() > MAX_BODY_BYTES) {
                throw PayloadTooLargeException("Payload exceeds 2 MiB limit")
            }
            val chunkBuf = ByteArray(chunkSize)
            var read = 0
            while (read < chunkSize) {
                applyRemainingTimeout(socket, deadlineNanos)
                val n = input.read(chunkBuf, read, chunkSize - read)
                if (n < 0) throw EOFException("Truncated chunk payload")
                read += n
            }
            out.write(chunkBuf)
            readCrlfLine(socket, input, deadlineNanos) ?: throw EOFException("Missing chunk CRLF")
        }
        return out.toByteArray()
    }

    private fun readCrlfLine(socket: Socket, input: BufferedInputStream, deadlineNanos: Long): String? {
        val buf = ByteArrayOutputStream(64)
        var prev = 0
        while (buf.size() < 4096) {
            if (System.nanoTime() >= deadlineNanos) {
                throw SocketTimeoutException("Request read deadline exceeded")
            }
            if (input.available() == 0) {
                applyRemainingTimeout(socket, deadlineNanos)
            }
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code && prev == '\r'.code) {
                val raw = buf.toByteArray()
                val len = (raw.size - 1).coerceAtLeast(0)
                return String(raw, 0, len, Charsets.ISO_8859_1)
            }
            buf.write(b)
            prev = b
        }
        throw IllegalArgumentException("Line too long")
    }

    private fun writeResponse(
        out: java.io.OutputStream,
        status: Int,
        contentType: String,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            408 -> "Request Timeout"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val cspHeader = if (contentType.startsWith("text/html", ignoreCase = true)) {
            "Content-Security-Policy: default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'\r\n" +
                "X-Frame-Options: DENY\r\n"
        } else {
            ""
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            cspHeader +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun jsonEscape(value: String): String {
        val sb = StringBuilder("\"")
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun htmlEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    fun buildSetupHtml(langTag: String = activeDefaultLang): String {
        val lang = normalizeLanguageTag(langTag) ?: "en"
        val dir = if (lang == "ar") "rtl" else "ltr"
        val s = stringsFor(lang)
        val langOptions = SUPPORTED_LANGUAGES.joinToString("\n") { (code, endonym) ->
            val selected = if (code == lang) " selected" else ""
            """      <option value="$code"$selected>${htmlEscape(endonym)}</option>"""
        }
        return """<!doctype html>
<html lang="$lang" dir="$dir">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
<title>${htmlEscape(s.pageTitle)}</title>
<style>
  :root { color-scheme: dark; }
  body { font-family: system-ui, -apple-system, sans-serif; background:#000000; color:#ECE9E0; margin:0; padding:18px; padding-bottom: calc(24px + env(safe-area-inset-bottom)); }
  .wrap { max-width:560px; margin:0 auto; }
  .topbar { display:flex; align-items:center; justify-content:space-between; gap:12px; margin-bottom:6px; }
  .topbar select { width:auto; padding:6px 10px; font-size:13px; }
  h1 { font-size:22px; margin:0; color:#4ADE80; }
  p.sub { color:#A5B2AA; font-size:13px; margin:0 0 18px; }
  .card { background:#0D1110; border:1px solid #626E69; border-radius:12px; padding:16px; margin-bottom:16px; }
  label { display:block; font-size:12px; color:#A5B2AA; margin:10px 0 4px; font-weight:600; }
  input, select, textarea { width:100%; box-sizing:border-box; padding:10px; border-radius:8px; border:1px solid #626E69; background:#070908; color:#ECE9E0; font-size:16px; }
  input:focus-visible, select:focus-visible, textarea:focus-visible, button:focus-visible { outline: 2px solid #E07A47; outline-offset: 2px; }
  button { margin-top:14px; width:100%; padding:12px; border-radius:8px; border:none; background:#2E946B; color:#0A110E; font-weight:800; font-size:15px; cursor:pointer; }
  button.sec { background:#16201C; color:#ECE9E0; border:1px solid #626E69; }
  button:disabled { opacity:0.55; cursor:wait; }
  .pw-wrap { display:flex; gap:6px; align-items:stretch; }
  .pw-wrap input { flex:1 1 auto; min-width:0; }
  .pw-toggle { margin-top:0; width:auto; flex:0 0 auto; padding:0 12px; min-height:44px; font-size:12px; font-weight:700; background:#16201C; color:#ECE9E0; border:1px solid #626E69; }
  .chip-row { display:flex; gap:6px; flex-wrap:wrap; margin-top:8px; }
  .chip { margin-top:0; width:auto; padding:8px 12px; min-height:40px; font-size:13px; font-weight:700; background:#16201C; color:#ECE9E0; border:1px solid #626E69; border-radius:8px; }
  .chip.clear { color:#F87171; border-color:#F87171; }
  .row { display:flex; gap:10px; flex-wrap:wrap; } .row > div { flex:1 1 200px; min-width:0; }
  .status-msg { margin-top:12px; padding:10px; border-radius:8px; display:none; font-size:13px; font-weight:600; }
  .ok { background:rgba(74,222,128,0.16); border:1px solid #4ADE80; color:#4ADE80; }
  .err { background:rgba(248,113,113,0.16); border:1px solid #F87171; color:#F87171; }
</style>
</head>
<body>
<div class="wrap">
  <div class="topbar">
    <h1>${htmlEscape(s.heading)}</h1>
    <select id="langSel" aria-label="${htmlEscape(s.langLabel)}" onchange="switchLanguage(this.value)">
$langOptions
    </select>
  </div>
  <p class="sub">${htmlEscape(s.subtitle)}${if (isEditorAvailable()) """ · <a href="/editor?lang=${htmlEscape(lang)}" style="color:#4ADE80;font-weight:700">${htmlEscape(s.openEditorLink)}</a>""" else ""}</p>
  <form id="sourceForm" class="card" onsubmit="event.preventDefault();saveSource()">
    <label for="pin">${htmlEscape(s.pinLabel)}</label>
    <input id="pin" dir="ltr" inputmode="numeric" maxlength="6" autocomplete="one-time-code" placeholder="${htmlEscape(s.pinPlaceholder)}" />
    <label for="preset">${htmlEscape(s.sourceTypeLabel)}</label>
    <select id="preset" onchange="toggleFields()">
      <option value="xtream">${htmlEscape(s.optXtream)}</option>
      <option value="stalker">${htmlEscape(s.optStalker)}</option>
      <option value="m3u">${htmlEscape(s.optM3u)}</option>
      <option value="hdhomerun">${htmlEscape(s.optHdhr)}</option>
      <option value="dispatcharr">${htmlEscape(s.optDispatcharr)}</option>
    </select>
    <label for="name">${htmlEscape(s.sourceNameLabel)}</label>
    <input id="name" placeholder="${htmlEscape(s.sourceNamePlaceholder)}" />
    <div id="xtreamFields">
      <label for="xBase">${htmlEscape(s.xtreamUrlLabel)}</label>
      <input id="xBase" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://provider.example" />
      <label for="xBackup">${htmlEscape(s.xtreamBackupLabel)}</label>
      <input id="xBackup" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.xtreamBackupPlaceholder)}" />
      <div class="row">
        <div><label for="xUser">${htmlEscape(s.usernameLabel)}</label><input id="xUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
        <div>
          <label for="xPass">${htmlEscape(s.passwordLabel)}</label>
          <div class="pw-wrap">
            <input id="xPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
            <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('xPass',this)">${htmlEscape(s.showPassLabel)}</button>
          </div>
        </div>
      </div>
      <label for="xEpg">${htmlEscape(s.xtreamEpgLabel)}</label>
      <input id="xEpg" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.xtreamEpgPlaceholder)}" />
    </div>
    <div id="portalFields" style="display:none">
      <label for="portalUrl">${htmlEscape(s.portalUrlLabel)}</label><input id="portalUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://provider.example/stalker_portal/c/" />
      <label for="portalMac">${htmlEscape(s.portalMacLabel)}</label><input id="portalMac" dir="ltr" maxlength="17" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="00:1A:79:00:00:00" />
      <label for="portalUser">${htmlEscape(s.portalUserLabel)}</label><input id="portalUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" />
      <label for="portalPass">${htmlEscape(s.portalPassLabel)}</label>
      <div class="pw-wrap">
        <input id="portalPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
        <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('portalPass',this)">${htmlEscape(s.showPassLabel)}</button>
      </div>
      <label for="portalEpg">${htmlEscape(s.portalEpgLabel)}</label><input id="portalEpg" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.portalEpgPlaceholder)}" />
    </div>
    <div id="m3uFields" style="display:none">
      <label for="playlistUrl">${htmlEscape(s.playlistUrlLabel)}</label>
      <input id="playlistUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://example.com/playlist.m3u" />
      <label for="epgUrl">${htmlEscape(s.epgUrlLabel)}</label>
      <input id="epgUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://example.com/epg.xml.gz" />
      <div class="row">
        <div><label for="hdrName">${htmlEscape(s.authHeaderLabel)}</label><input id="hdrName" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="X-Api-Key" /></div>
        <div>
          <label for="hdrVal">${htmlEscape(s.authHeaderValueLabel)}</label>
          <div class="pw-wrap">
            <input id="hdrVal" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.authHeaderValuePlaceholder)}" />
            <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('hdrVal',this)">${htmlEscape(s.showPassLabel)}</button>
          </div>
        </div>
      </div>
    </div>
    <div id="hdhrFields" style="display:none">
      <label for="hdhrHost">${htmlEscape(s.hdhrHostLabel)}</label>
      <input id="hdhrHost" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="192.168.1.42" />
      <label for="hdhrEpg">${htmlEscape(s.epgUrlLabel)}</label>
      <input id="hdhrEpg" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://example.com/epg.xml.gz" />
    </div>
    <div id="dispatcharrFields" style="display:none">
      <label for="dspUrl">${htmlEscape(s.dispatcharrUrlLabel)}</label>
      <input id="dspUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="http://192.168.1.50:9191" />
      <label for="dspProfile">${htmlEscape(s.dispatcharrProfileLabel)}</label>
      <input id="dspProfile" dir="ltr" maxlength="128" autocapitalize="none" autocorrect="off" spellcheck="false" />
      <div class="row">
        <div><label for="dspUser">${htmlEscape(s.dispatcharrUserLabel)}</label><input id="dspUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
        <div>
          <label for="dspPass">${htmlEscape(s.dispatcharrPassLabel)}</label>
          <div class="pw-wrap">
            <input id="dspPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
            <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('dspPass',this)">${htmlEscape(s.showPassLabel)}</button>
          </div>
        </div>
      </div>
      <label for="dspAuto"><input id="dspAuto" type="checkbox" checked onchange="toggleFields()" aria-describedby="dspStreamsHint" style="width:auto;margin-inline-end:6px" />${htmlEscape(s.dispatcharrAutoStreamsLabel)}</label>
      <p class="sub" id="dspStreamsHint">${htmlEscape(s.dispatcharrStreamsHint)}</p>
    </div>
    <div class="row">
      <div id="modeWrap">
        <label for="mode">${htmlEscape(s.mappingModeLabel)}</label>
        <select id="mode" onchange="toggleModeFields()">
          <option value="RAW_PROVIDER_SMART_FILTER">${htmlEscape(s.modeSmart)}</option>
          <option value="CURATED_PASSTHROUGH">${htmlEscape(s.modePassthrough)}</option>
        </select>
      </div>
      <div id="maxConnWrap">
        <label for="maxConn">${htmlEscape(s.maxConnLabel)}</label>
        <input id="maxConn" dir="ltr" type="number" min="1" max="5" value="1" />
      </div>
    </div>
    <label for="expiryDate">${htmlEscape(s.expiryDateLabel)}</label>
    <input id="expiryDate" type="date" dir="ltr" min="2000-01-01" max="2100-12-31" />
    <div class="chip-row">
      <button type="button" class="chip" onclick="setExpiryPreset(30,0)">${htmlEscape(s.preset30d)}</button>
      <button type="button" class="chip" onclick="setExpiryPreset(90,0)">${htmlEscape(s.preset90d)}</button>
      <button type="button" class="chip" onclick="setExpiryPreset(0,6)">${htmlEscape(s.preset6m)}</button>
      <button type="button" class="chip" onclick="setExpiryPreset(0,12)">${htmlEscape(s.preset1y)}</button>
      <button type="button" class="chip clear" onclick="clearExpiry()">${htmlEscape(s.clearLabel)}</button>
    </div>
    <label id="unmatchedWrap" for="unmatched"><input id="unmatched" type="checkbox" style="width:auto;margin-inline-end:6px" />${htmlEscape(s.includeUnmatchedLabel)}</label>
    <label id="replayWrap" for="replays"><input id="replays" type="checkbox" checked style="width:auto;margin-inline-end:6px" />${htmlEscape(s.includeReplaysLabel)}</label>
    <button id="saveBtn" type="submit">${htmlEscape(s.saveBtnLabel)}</button>
    <div id="msg" class="status-msg" role="status" aria-live="polite"></div>
  </form>${if (onConfigureJellyfin != null) """
  <form id="jellyfinForm" class="card" onsubmit="event.preventDefault();saveJellyfin()">
    <label for="jfUrl">${htmlEscape(jellyfinStringsFor(lang).urlLabel)}</label>
    <input id="jfUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="http://192.168.1.50:8096" />
    <div class="row">
      <div><label for="jfUser">${htmlEscape(s.usernameLabel)}</label><input id="jfUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
      <div>
        <label for="jfPass">${htmlEscape(s.passwordLabel)}</label>
        <div class="pw-wrap">
          <input id="jfPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
          <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('jfPass',this)">${htmlEscape(s.showPassLabel)}</button>
        </div>
      </div>
    </div>
    <button id="jfSaveBtn" class="sec" type="submit">${htmlEscape(jellyfinStringsFor(lang).saveBtnLabel)}</button>
    <div id="jfMsg" class="status-msg" role="status" aria-live="polite"></div>
  </form>""" else ""}${if (onConfigureSmb != null) { val smb = smbStringsFor(lang); """
  <form id="smbForm" class="card" onsubmit="event.preventDefault();saveSmb()">
    <label for="smbHost">${htmlEscape(smb.hostLabel)}</label>
    <input id="smbHost" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="192.168.1.50" />
    <div class="row">
      <div><label for="smbShare">${htmlEscape(smb.shareLabel)}</label><input id="smbShare" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="recordings" /></div>
      <div><label for="smbSubdir">${htmlEscape(smb.subdirLabel)}</label><input id="smbSubdir" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" value="Dialbird" /></div>
    </div>
    <div class="row">
      <div><label for="smbUser">${htmlEscape(s.usernameLabel)}</label><input id="smbUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
      <div>
        <label for="smbPass">${htmlEscape(s.passwordLabel)}</label>
        <div class="pw-wrap">
          <input id="smbPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
          <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('smbPass',this)">${htmlEscape(s.showPassLabel)}</button>
        </div>
      </div>
    </div>
    <div class="row">
      <div><label for="smbDomain">${htmlEscape(smb.domainLabel)}</label><input id="smbDomain" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
      <div style="display:flex;align-items:flex-end"><label for="smbFall" style="margin:0"><input id="smbFall" type="checkbox" style="width:auto;margin-inline-end:6px" />${htmlEscape(smb.allowFallbackLabel)}</label></div>
    </div>
    <button id="smbSaveBtn" class="sec" type="submit">${htmlEscape(smb.saveBtnLabel)}</button>
    <div id="smbMsg" class="status-msg" role="status" aria-live="polite"></div>
  </form>""" } else ""}
  <form id="restoreForm" class="card" onsubmit="event.preventDefault();restoreBackup()">
    <label for="bakFile">${htmlEscape(s.restoreLabel)}</label>
    <input id="bakFile" type="file" accept=".json,application/json" />
    <label for="bakPass">${htmlEscape(s.backupPassphraseLabel)}</label>
    <div class="pw-wrap">
      <input id="bakPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.passwordLabel)}" />
      <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('bakPass',this)">${htmlEscape(s.showPassLabel)}</button>
    </div>
    <button id="restoreBtn" class="sec" type="submit">${htmlEscape(s.restoreBtnLabel)}</button>
    <div id="restoreMsg" class="status-msg" role="status" aria-live="polite"></div>
  </form>
</div>
<script>
var LANG = ${jsonEscape(lang)};
var DRAFT_KEY = 'dialbird_setup_draft_v1';
var T = {
  done: ${jsonEscape(s.jsDone)},
  saving: ${jsonEscape(s.jsSaving)},
  restoring: ${jsonEscape(s.jsRestoring)},
  saveBtn: ${jsonEscape(s.saveBtnLabel)},
  restoreBtn: ${jsonEscape(s.restoreBtnLabel)},
  showPass: ${jsonEscape(s.showPassLabel)},
  hidePass: ${jsonEscape(s.hidePassLabel)},
  reqFail: ${jsonEscape(s.jsRequestFailed)},
  selectFile: ${jsonEscape(s.jsSelectBackupFirst)},
  tooLarge: ${jsonEscape(s.jsBackupTooLarge)},
  invalidShape: ${jsonEscape(s.jsInvalidBackupShape)},
  confirmRestore: ${jsonEscape(s.jsConfirmRestore)},
  restored: ${jsonEscape(s.jsRestored)},
  restoreFail: ${jsonEscape(s.jsRestoreFailed)}
};
var DRAFT_IDS = ['preset','name','xBase','xBackup','xUser','xEpg','portalUrl','portalMac','portalUser','portalEpg','playlistUrl','epgUrl','hdrName','hdhrHost','hdhrEpg','dspUrl','dspProfile','dspUser','mode','maxConn','expiryDate'];
function switchLanguage(nextLang) {
  try {
    var snap = { checks: { unmatched: document.getElementById('unmatched').checked, replays: document.getElementById('replays').checked, dspAuto: document.getElementById('dspAuto').checked } };
    for (var i = 0; i < DRAFT_IDS.length; i++) {
      var el = document.getElementById(DRAFT_IDS[i]);
      if (el && el.type !== 'password') snap[DRAFT_IDS[i]] = el.value;
    }
    sessionStorage.setItem(DRAFT_KEY, JSON.stringify(snap));
  } catch (e) {}
  location.search = '?lang=' + encodeURIComponent(nextLang);
}
function restoreDraftOnce() {
  try {
    var raw = sessionStorage.getItem(DRAFT_KEY);
    if (!raw) return;
    sessionStorage.removeItem(DRAFT_KEY);
    var snap = JSON.parse(raw);
    for (var i = 0; i < DRAFT_IDS.length; i++) {
      var id = DRAFT_IDS[i];
      var el = document.getElementById(id);
      if (el && typeof snap[id] === 'string') el.value = snap[id];
    }
    if (snap.checks) {
      if (typeof snap.checks.unmatched === 'boolean') document.getElementById('unmatched').checked = snap.checks.unmatched;
      if (typeof snap.checks.replays === 'boolean') document.getElementById('replays').checked = snap.checks.replays;
      if (typeof snap.checks.dspAuto === 'boolean') document.getElementById('dspAuto').checked = snap.checks.dspAuto;
    }
  } catch (e) {}
}
function toggleSecret(id, btn) {
  var el = document.getElementById(id);
  if (!el) return;
  var showing = el.type === 'text';
  el.type = showing ? 'password' : 'text';
  btn.textContent = showing ? T.showPass : T.hidePass;
  btn.setAttribute('aria-pressed', showing ? 'false' : 'true');
}
function setExpiryPreset(days, months) {
  var d = new Date();
  d.setHours(12, 0, 0, 0);
  if (months) d.setMonth(d.getMonth() + months);
  if (days) d.setDate(d.getDate() + days);
  var y = Math.min(2100, Math.max(2000, d.getFullYear()));
  var m = String(d.getMonth() + 1).padStart(2, '0');
  var day = String(d.getDate()).padStart(2, '0');
  document.getElementById('expiryDate').value = y + '-' + m + '-' + day;
}
function clearExpiry() {
  document.getElementById('expiryDate').value = '';
}
function toggleModeFields() {
  var m = document.getElementById('mode').value;
  var dsp = document.getElementById('preset').value === 'dispatcharr';
  document.getElementById('unmatchedWrap').style.display = (dsp || m === 'CURATED_PASSTHROUGH') ? 'none' : 'block';
}
function toggleFields() {
  var p = document.getElementById('preset').value;
  var dsp = (p==='dispatcharr');
  document.getElementById('xtreamFields').style.display = (p==='xtream')?'block':'none';
  document.getElementById('portalFields').style.display = (p==='stalker')?'block':'none';
  document.getElementById('m3uFields').style.display = (p==='m3u')?'block':'none';
  document.getElementById('hdhrFields').style.display = (p==='hdhomerun')?'block':'none';
  document.getElementById('dispatcharrFields').style.display = dsp?'block':'none';
  document.getElementById('replayWrap').style.display = (p==='hdhomerun' || dsp)?'none':'block';
  // Dispatcharr manages names, groups and numbering itself: no mapping mode, guide URL or unmatched-groups choice.
  document.getElementById('modeWrap').style.display = dsp?'none':'block';
  var serverManaged = dsp && document.getElementById('dspAuto').checked;
  document.getElementById('maxConn').disabled = serverManaged;
  document.getElementById('maxConnWrap').style.display = serverManaged ? 'none' : 'block';
  toggleModeFields();
}
function showBanner(id, ok, text) {
  var el = document.getElementById(id);
  el.style.display = 'block';
  el.className = 'status-msg ' + (ok ? 'ok' : 'err');
  el.textContent = text;
  if (el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
}
function showMsg(ok, text) { showBanner('msg', ok, text); }
function showJfMsg(ok, text) { showBanner('jfMsg', ok, text); }
function showSmbMsg(ok, text) { showBanner('smbMsg', ok, text); }
function showRestoreMsg(ok, text) { showBanner('restoreMsg', ok, text); }
async function saveSmb() {
  var btn = document.getElementById('smbSaveBtn');
  if (!btn || btn.disabled) return;
  var pin = document.getElementById('pin').value.trim();
  var payload = {
    enabled: true,
    host: document.getElementById('smbHost').value.trim(),
    share: document.getElementById('smbShare').value.trim(),
    subdir: document.getElementById('smbSubdir').value.trim() || 'Dialbird',
    username: document.getElementById('smbUser').value.trim(),
    password: document.getElementById('smbPass').value,
    domain: document.getElementById('smbDomain').value.trim(),
    allowUnencryptedSmb2Fallback: document.getElementById('smbFall').checked
  };
  var orig = btn.textContent;
  btn.disabled = true;
  btn.textContent = T.saving;
  try {
    var r = await fetch('/api/smb?lang=' + encodeURIComponent(LANG), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Setup-Pin': pin, 'X-Setup-Lang': LANG },
      body: JSON.stringify(payload)
    });
    var d = await r.json();
    showSmbMsg(!!d.ok, d.message || d.error || T.done);
  } catch (e) { showSmbMsg(false, T.reqFail + e); }
  finally { btn.disabled = false; btn.textContent = orig; }
}
async function saveJellyfin() {
  var btn = document.getElementById('jfSaveBtn');
  if (!btn || btn.disabled) return;
  var pin = document.getElementById('pin').value.trim();
  var payload = {
    serverUrl: document.getElementById('jfUrl').value.trim(),
    username: document.getElementById('jfUser').value.trim(),
    password: document.getElementById('jfPass').value
  };
  var origLabel = btn.textContent;
  btn.disabled = true;
  btn.textContent = T.saving;
  try {
    var r = await fetch('/api/jellyfin?lang=' + encodeURIComponent(LANG), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Setup-Pin': pin, 'X-Setup-Lang': LANG },
      body: JSON.stringify(payload)
    });
    var d = await r.json();
    showJfMsg(!!d.ok, d.message || d.error || T.done);
  } catch (e) { showJfMsg(false, T.reqFail + e); }
  finally { btn.disabled = false; btn.textContent = origLabel; }
}
async function saveSource() {
  var btn = document.getElementById('saveBtn');
  if (btn.disabled) return;
  var p=document.getElementById('preset').value;
  var pin=document.getElementById('pin').value.trim();
  var payload={
    name:document.getElementById('name').value.trim(),
    preset:p,
    playlistUrl:p==='m3u'?document.getElementById('playlistUrl').value.trim():'',
    portalUrl:p==='stalker'?document.getElementById('portalUrl').value.trim():'',
    portalMac:p==='stalker'?document.getElementById('portalMac').value.trim():'',
    portalUser:p==='stalker'?document.getElementById('portalUser').value.trim():'',
    portalPassword:p==='stalker'?document.getElementById('portalPass').value:'',
    hdhomerunHost:p==='hdhomerun'?document.getElementById('hdhrHost').value.trim():'',
    epgUrl:p==='dispatcharr'?'':document.getElementById(p==='stalker'?'portalEpg':p==='xtream'?'xEpg':p==='hdhomerun'?'hdhrEpg':'epgUrl').value.trim(),
    exportHeaderName:p==='m3u'?document.getElementById('hdrName').value.trim():'',
    exportHeaderValue:p==='m3u'?document.getElementById('hdrVal').value.trim():'',
    xtreamBaseUrl:p==='xtream'?document.getElementById('xBase').value.trim():'',
    xtreamBackupBaseUrl:p==='xtream'?document.getElementById('xBackup').value.trim():'',
    xtreamUsername:p==='xtream'?document.getElementById('xUser').value.trim():p==='dispatcharr'?document.getElementById('dspUser').value.trim():'',
    xtreamPassword:p==='xtream'?document.getElementById('xPass').value:p==='dispatcharr'?document.getElementById('dspPass').value:'',
    dispatcharrUrl:p==='dispatcharr'?document.getElementById('dspUrl').value.trim():'',
    dispatcharrProfile:p==='dispatcharr'?document.getElementById('dspProfile').value.trim():'',
    autoConnections:p==='dispatcharr' && document.getElementById('dspAuto').checked,
    classificationMode:p==='dispatcharr'?'CURATED_PASSTHROUGH':document.getElementById('mode').value,
    maxConnections:parseInt(document.getElementById('maxConn').value,10)||1,
    includeUnmatchedGroups:p==='dispatcharr' || document.getElementById('unmatched').checked,
    includeSportsReplayVod:p!=='hdhomerun' && p!=='dispatcharr' && document.getElementById('replays').checked,
    manualExpiryDate:document.getElementById('expiryDate').value.trim()
  };
  btn.disabled = true;
  btn.textContent = T.saving;
  try{
    var r=await fetch('/api/source?lang='+encodeURIComponent(LANG),{method:'POST',headers:{'Content-Type':'application/json','X-Setup-Pin':pin,'X-Setup-Lang':LANG},body:JSON.stringify(payload)});
    var d=await r.json();
    showMsg(!!d.ok, d.message||d.error||T.done);
  }catch(e){showMsg(false,T.reqFail+e);}
  finally{btn.disabled = false; btn.textContent = T.saveBtn;}
}
async function restoreBackup(){
  var btn = document.getElementById('restoreBtn');
  if (btn.disabled) return;
  var f=document.getElementById('bakFile').files[0];
  if(!f){showRestoreMsg(false,T.selectFile);return;}
  var pin=document.getElementById('pin').value.trim();
  if (f.size > 2097152) { showRestoreMsg(false, T.tooLarge); return; }
  btn.disabled = true;
  btn.textContent = T.restoring;
  try{
    var text = await f.text();
    var backup = JSON.parse(text);
    var isEncrypted = !!(backup && backup.format === 'dialbird-encrypted-backup' && typeof backup.envelopeVersion === 'number' && typeof backup.ciphertextB64 === 'string');
    if (!isEncrypted && (!Array.isArray(backup.sources) || !Array.isArray(backup.favoriteChannelIds) || !backup.settings)) {
      showRestoreMsg(false, T.invalidShape);
      return;
    }
    var summary = isEncrypted
      ? T.confirmRestore.replace('{sources}', '?').replace('{favorites}', '?')
      : T.confirmRestore
          .replace('{sources}', String(backup.sources.length))
          .replace('{favorites}', String(backup.favoriteChannelIds.length));
    if (!window.confirm(summary)) return;
    function utf8ToBase64(str){
      var bytes = new TextEncoder().encode(str);
      var bin = '';
      for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
      return btoa(bin);
    }
    var bakPass = document.getElementById('bakPass').value;
    var hdrs = {'Content-Type':'application/json','X-Setup-Pin':pin,'X-Setup-Lang':LANG};
    if (bakPass) hdrs['X-Backup-Passphrase-B64'] = utf8ToBase64(bakPass);
    var r=await fetch('/api/restore?lang='+encodeURIComponent(LANG),{method:'POST',headers:hdrs,body:text});
    var d=await r.json();
    showRestoreMsg(!!d.ok, d.message||d.error||T.restored);
  }catch(e){showRestoreMsg(false,T.restoreFail+e);}
  finally{btn.disabled = false; btn.textContent = T.restoreBtn;}
}
restoreDraftOnce();
toggleFields();
</script>
</body>
</html>"""
    }

    private data class JellyfinPairingStrings(
        val urlLabel: String,
        val saveBtnLabel: String,
        val userRequiredError: String,
    )

    private fun jellyfinStringsFor(lang: String): JellyfinPairingStrings = when (lang) {
        "es" -> JellyfinPairingStrings("Servidor Jellyfin (URL opcional)", "Conectar Jellyfin", "Se requiere usuario de Jellyfin")
        "zh-CN" -> JellyfinPairingStrings("Jellyfin 媒体服务器（可选 URL）", "连接 Jellyfin", "需要 Jellyfin 用户名")
        "hi" -> JellyfinPairingStrings("Jellyfin मीडिया सर्वर (वैकल्पिक URL)", "Jellyfin कनेक्ट करें", "Jellyfin उपयोगकर्ता नाम आवश्यक है")
        "ar" -> JellyfinPairingStrings("خادم Jellyfin (رابط اختياري)", "الاتصال بـ Jellyfin", "اسم مستخدم Jellyfin مطلوب")
        "pt-BR" -> JellyfinPairingStrings("Servidor Jellyfin (URL opcional)", "Conectar Jellyfin", "O nome de usuário do Jellyfin é obrigatório")
        "fr" -> JellyfinPairingStrings("Serveur Jellyfin (URL optionnelle)", "Connecter Jellyfin", "Le nom d'utilisateur Jellyfin est requis")
        else -> JellyfinPairingStrings("Jellyfin Media Server (optional URL)", "Connect Jellyfin", "Jellyfin username is required")
    }

    private data class SmbPairingStrings(
        val hostLabel: String,
        val shareLabel: String,
        val subdirLabel: String,
        val domainLabel: String,
        val allowFallbackLabel: String,
        val saveBtnLabel: String,
    )

    private fun smbStringsFor(lang: String): SmbPairingStrings = when (lang) {
        "es" -> SmbPairingStrings(
            "Host / IP del NAS SMB para DVR",
            "Recurso compartido SMB",
            "Subcarpeta",
            "Grupo de trabajo / Dominio",
            "Permitir respaldo SMB2 sin cifrar",
            "Guardar configuración NAS SMB",
        )
        "zh-CN" -> SmbPairingStrings(
            "SMB NAS DVR 主机 / IP",
            "SMB 共享",
            "子文件夹",
            "工作组 / 域",
            "允许 SMB2 未加密回退",
            "保存 SMB NAS 配置",
        )
        "hi" -> SmbPairingStrings(
            "SMB NAS DVR होस्ट / IP",
            "SMB शेयर",
            "सबफ़ोल्डर",
            "वर्कग्रुप / डोमेन",
            "SMB2 अनएन्क्रिप्टेड फ़ॉलबैक की अनुमति दें",
            "SMB NAS कॉन्फ़िगरेशन सहेजें",
        )
        "ar" -> SmbPairingStrings(
            "مضيف / عنوان IP لـ SMB NAS DVR",
            "مشاركة SMB",
            "مجلد فرعي",
            "مجموعة العمل / النطاق",
            "السماح بالرجوع إلى SMB2 غير المشفّر",
            "حفظ إعدادات SMB NAS",
        )
        "pt-BR" -> SmbPairingStrings(
            "Host / IP do NAS SMB para DVR",
            "Compartilhamento SMB",
            "Subpasta",
            "Grupo de trabalho / Domínio",
            "Permitir fallback SMB2 sem criptografia",
            "Salvar configuração NAS SMB",
        )
        "fr" -> SmbPairingStrings(
            "Hôte / IP du NAS SMB pour DVR",
            "Partage SMB",
            "Sous-dossier",
            "Groupe de travail / Domaine",
            "Autoriser le repli SMB2 non chiffré",
            "Enregistrer la configuration NAS SMB",
        )
        else -> SmbPairingStrings(
            "SMB NAS DVR Host / IP",
            "SMB Share",
            "Subfolder",
            "Workgroup / Domain",
            "Allow SMB2 unencrypted fallback",
            "Save SMB NAS Config",
        )
    }

    private data class PairingStrings(
        val pageTitle: String,
        val heading: String,
        val subtitle: String,
        val langLabel: String,
        val pinLabel: String,
        val pinPlaceholder: String,
        val sourceTypeLabel: String,
        val optXtream: String,
        val optStalker: String,
        val optM3u: String,
        val optHdhr: String,
        val hdhrHostLabel: String,
        val sourceNameLabel: String,
        val sourceNamePlaceholder: String,
        val xtreamUrlLabel: String,
        val xtreamBackupLabel: String,
        val xtreamBackupPlaceholder: String,
        val usernameLabel: String,
        val passwordLabel: String,
        val showPassLabel: String,
        val hidePassLabel: String,
        val backupPassphraseLabel: String,
        val xtreamEpgLabel: String,
        val xtreamEpgPlaceholder: String,
        val portalUrlLabel: String,
        val portalMacLabel: String,
        val portalUserLabel: String,
        val portalPassLabel: String,
        val portalEpgLabel: String,
        val portalEpgPlaceholder: String,
        val playlistUrlLabel: String,
        val epgUrlLabel: String,
        val authHeaderLabel: String,
        val authHeaderValueLabel: String,
        val authHeaderValuePlaceholder: String,
        val mappingModeLabel: String,
        val modeSmart: String,
        val modePassthrough: String,
        val maxConnLabel: String,
        val expiryDateLabel: String,
        val preset30d: String,
        val preset90d: String,
        val preset6m: String,
        val preset1y: String,
        val clearLabel: String,
        val includeUnmatchedLabel: String,
        val includeReplaysLabel: String,
        val saveBtnLabel: String,
        val restoreLabel: String,
        val restoreBtnLabel: String,
        val jsDone: String,
        val jsSaving: String,
        val jsRestoring: String,
        val jsRequestFailed: String,
        val jsSelectBackupFirst: String,
        val jsBackupTooLarge: String,
        val jsInvalidBackupShape: String,
        val jsConfirmRestore: String,
        val jsRestored: String,
        val jsRestoreFailed: String,
        val errLanOnly: String,
        val errInvalidHost: String,
        val errMalformedJson: String,
        val errUnsupportedType: String,
        val errInvalidStalker: String,
        val errUnsafeUrl: String,
        val errXtreamCredsRequired: String,
        val errUnsafeBackupUrl: String,
        val errUnsafeEpgUrl: String,
        val errHttpsRequired: String,
        val errInvalidHeaderName: String,
        val errInvalidExpiryDate: String,
        val errSaveFailed: String,
        val errRestoreFailedPrefix: String,
        val errInvalidBackup: String,
        val errPinLockedPeers: String,
        val errPinLockedCooldown: String,
        val errPinLockedSession: String,
        val errPinLockedAttempts: String,
        val errPinInvalid: String,
        val errRouteDisabledClone: String,
        val errPayloadTooLarge: String,
        val errBackupPassRequired: String,
        val errBackupPassInvalid: String,
        val errCloneNotActive: String,
        val errCloneExportFailed: String,
        val errNameTooLong: String,
        val errUrlTooLong: String,
        val errFieldTooLong: String,
        val errNotFound: String,
        val optDispatcharr: String,
        val dispatcharrUrlLabel: String,
        val dispatcharrProfileLabel: String,
        val dispatcharrUserLabel: String,
        val dispatcharrPassLabel: String,
        val dispatcharrAutoStreamsLabel: String,
        val dispatcharrStreamsHint: String,
        val errDispatcharrUrl: String,
        val errDispatcharrCredsPair: String,
        val openEditorLink: String,
    )

    companion object : LanOnboardingServerCompanionBase() {
        const val DEFAULT_PORT = LanOnboardingDefaults.DEFAULT_PORT
        private const val HANDSHAKE_TIMEOUT_MS = 6_000
        private const val REQUEST_READ_DEADLINE_MS = 15_000L
        private const val MAX_BODY_BYTES = ConfigBackupCodec.MAX_BACKUP_BYTES
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_URL_LENGTH = 2048
        private const val MAX_NAME_LENGTH = 120
        private const val MAX_HEADER_LENGTH = 512
        private const val MAX_DISPATCHARR_PROFILE_LENGTH = 128

        val SUPPORTED_LANGUAGES: List<Pair<String, String>> = LanOnboardingDefaults.SUPPORTED_LANGUAGES

        /** Placeholder in errPinLockedCooldown / errPinLockedAttempts replaced by [lockoutWaitLabel]. */
        const val WAIT_PLACEHOLDER = LanOnboardingDefaults.WAIT_PLACEHOLDER

        fun lockoutWaitLabel(lang: String?, retryAfterMs: Long): String =
            LanOnboardingDefaults.lockoutWaitLabel(lang, retryAfterMs)

        /** Fills [template]'s [WAIT_PLACEHOLDER] with the localized remaining wait. */
        fun pinLockoutMessage(template: String, lang: String?, retryAfterMs: Long): String =
            LanOnboardingDefaults.pinLockoutMessage(template, lang, retryAfterMs)

        fun normalizeLanguageTag(raw: String?): String? =
            LanOnboardingDefaults.normalizeLanguageTag(raw)

        fun negotiateLanguage(
            query: String,
            acceptLanguage: String?,
            fallbackTag: String = "en",
            headerOverride: String? = null,
        ): String {
            if (query.isNotEmpty()) {
                for (pair in query.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    val k = pair.substring(0, eq).trim().lowercase(Locale.US)
                    if (k == "lang") {
                        val rawVal = StreamUrlResolver.decodePercentPreservingPlus(pair.substring(eq + 1))
                        normalizeLanguageTag(rawVal)?.let { return it }
                    }
                }
            }
            normalizeLanguageTag(headerOverride)?.let { return it }
            if (!acceptLanguage.isNullOrBlank()) {
                val ranked = acceptLanguage.split(',')
                    .mapIndexedNotNull { idx, rawItem ->
                        val parts = rawItem.split(';')
                        val tag = parts.firstOrNull()?.trim().orEmpty()
                        if (tag.isEmpty()) return@mapIndexedNotNull null
                        var q = 1.0
                        for (i in 1 until parts.size) {
                            val param = parts[i].trim()
                            if (param.startsWith("q=", ignoreCase = true)) {
                                q = param.substring(2).trim().toDoubleOrNull() ?: 0.0
                            }
                        }
                        if (q <= 0.0) null else Triple(tag, q, idx)
                    }
                    .sortedWith(compareByDescending<Triple<String, Double, Int>> { it.second }.thenBy { it.third })
                for ((tag, _, _) in ranked) {
                    normalizeLanguageTag(tag)?.let { return it }
                }
            }
            return normalizeLanguageTag(fallbackTag) ?: "en"
        }

        private val STRINGS_BY_LANG: Map<String, PairingStrings> by lazy {
            mapOf(
                "en" to PairingStrings(
                pageTitle = "Dialbird — Quick Setup",
                heading = "Dialbird — Phone Setup",
                subtitle = "Add your M3U playlist, Xtream Codes account or Stalker portal from your phone.",
                langLabel = "Language",
                pinLabel = "TV Setup PIN (shown on TV screen)",
                pinPlaceholder = "6-digit PIN",
                sourceTypeLabel = "Source Type",
                optXtream = "Xtream Codes Provider",
                optStalker = "Stalker Portal",
                optM3u = "M3U / M3U8 Playlist + XMLTV",
                optHdhr = "HDHomeRun OTA Network Tuner (LAN)",
                hdhrHostLabel = "HDHomeRun LAN IP or Hostname",
                sourceNameLabel = "Source Name",
                sourceNamePlaceholder = "e.g. Primary IPTV or Local OTA",
                xtreamUrlLabel = "Xtream Server URL",
                xtreamBackupLabel = "Backup DNS URL (optional)",
                xtreamBackupPlaceholder = "Optional failover host",
                usernameLabel = "Username",
                passwordLabel = "Password",
                showPassLabel = "Show",
                hidePassLabel = "Hide",
                backupPassphraseLabel = "Backup passphrase (if encrypted)",
                xtreamEpgLabel = "Custom XMLTV URL (optional, defaults to xmltv.php)",
                xtreamEpgPlaceholder = "Leave blank for provider xmltv.php",
                portalUrlLabel = "Portal URL",
                portalMacLabel = "Provider-assigned MAC address",
                portalUserLabel = "Portal username (optional)",
                portalPassLabel = "Portal password (optional)",
                portalEpgLabel = "XMLTV guide URL (optional)",
                portalEpgPlaceholder = "Leave blank for the portal guide",
                playlistUrlLabel = "M3U / M3U8 Playlist URL",
                epgUrlLabel = "XMLTV EPG URL (.xml / .xml.gz, optional)",
                authHeaderLabel = "Optional Auth Header",
                authHeaderValueLabel = "Header Value",
                authHeaderValuePlaceholder = "Optional token",
                mappingModeLabel = "Channel Mapping Mode",
                modeSmart = "Smart Auto-Categorize",
                modePassthrough = "Keep Playlist Groups",
                maxConnLabel = "Max Connections (1–5)",
                expiryDateLabel = "Expiration Date (optional, YYYY-MM-DD)",
                preset30d = "+30d",
                preset90d = "+90d",
                preset6m = "+6m",
                preset1y = "+1y",
                clearLabel = "Clear",
                includeUnmatchedLabel = "Include other channel groups (Smart Auto-Categorize)",
                includeReplaysLabel = "Include Sports Game Replays VOD (excludes Movies/Series)",
                saveBtnLabel = "Save Source & Sync TV",
                restoreLabel = "Restore Backup JSON",
                restoreBtnLabel = "Upload & Restore Backup",
                jsDone = "Done",
                jsSaving = "Saving…",
                jsRestoring = "Restoring…",
                jsRequestFailed = "Request failed: ",
                jsSelectBackupFirst = "Select a JSON backup file first.",
                jsBackupTooLarge = "Backup exceeds the 2 MB limit.",
                jsInvalidBackupShape = "Choose a Dialbird backup with sources, favorites and settings.",
                jsConfirmRestore = "Restore {sources} sources, {favorites} favorites and the saved settings on your TV?",
                jsRestored = "Restored",
                jsRestoreFailed = "Restore failed: ",
                errLanOnly = "LAN connections only",
                errInvalidHost = "Invalid Host header",
                errMalformedJson = "Malformed JSON",
                errUnsupportedType = "Choose a supported source type",
                errInvalidStalker = "Enter an HTTPS portal URL and the MAC assigned by your provider. Supply both login fields if needed.",
                errUnsafeUrl = "URL must be a safe http:// or https:// address",
                errXtreamCredsRequired = "Xtream username and password are required",
                errUnsafeBackupUrl = "Backup URL must be a safe http:// or https:// address",
                errUnsafeEpgUrl = "EPG URL must be a safe http:// or https:// address",
                errHttpsRequired = "Use HTTPS for authenticated provider URLs",
                errInvalidHeaderName = "Invalid custom HTTP header name",
                errInvalidExpiryDate = "Expiration date must be a valid YYYY-MM-DD date (2000–2100)",
                errSaveFailed = "Unable to save the source. Unlock the Android device and try again.",
                errRestoreFailedPrefix = "Restore failed: ",
                errInvalidBackup = "Invalid backup",
                errPinLockedPeers = "PIN locked — too many pairing attempts",
                errPinLockedCooldown = "PIN locked after repeated failures; try again in {wait}",
                errPinLockedSession = "PIN locked — too many failed attempts; restart QR setup on TV",
                errPinLockedAttempts = "Too many wrong PIN attempts; locked for {wait}",
                errPinInvalid = "Invalid PIN",
                errRouteDisabledClone = "Route disabled during TV clone sharing",
                errPayloadTooLarge = "Payload exceeds 2 MiB limit",
                errBackupPassRequired = "Encrypted backup requires a passphrase. Enter the backup passphrase and retry.",
                errBackupPassInvalid = "Incorrect backup passphrase or corrupted encrypted backup.",
                errCloneNotActive = "TV clone sharing is not active on this device",
                errCloneExportFailed = "Could not export TV configuration",
                errNameTooLong = "Source name exceeds 120 characters",
                errUrlTooLong = "URL exceeds 2048 character limit",
                errFieldTooLong = "Header or credential field exceeds 512 character limit",
                errNotFound = "Not found",
                optDispatcharr = "Dispatcharr Server (LAN or remote)",
                dispatcharrUrlLabel = "Dispatcharr URL (e.g. http://192.168.1.50:9191)",
                dispatcharrProfileLabel = "Channel profile (optional)",
                dispatcharrUserLabel = "XC username (optional)",
                dispatcharrPassLabel = "XC password (optional)",
                dispatcharrAutoStreamsLabel = "No app limit on simultaneous streams",
                dispatcharrStreamsHint = "Dispatcharr controls stream availability. Device playback limits still apply.",
                errDispatcharrUrl = "Enter a valid Dispatcharr URL, e.g. http://192.168.1.50:9191",
                errDispatcharrCredsPair = "Enter both the XC username and password, or leave both blank",
                openEditorLink = "Open Playlist & EPG Editor →",
            ),
            "es" to PairingStrings(
                pageTitle = "Dialbird — Configuración rápida",
                heading = "Dialbird — Configuración móvil",
                subtitle = "Agrega tu lista M3U, cuenta Xtream Codes o portal Stalker desde tu teléfono.",
                langLabel = "Idioma",
                pinLabel = "PIN de configuración de TV (visible en la pantalla)",
                pinPlaceholder = "PIN de 6 dígitos",
                sourceTypeLabel = "Tipo de fuente",
                optXtream = "Proveedor Xtream Codes",
                optStalker = "Portal Stalker",
                optM3u = "Lista M3U / M3U8 + XMLTV",
                optHdhr = "Sintonizador de red HDHomeRun OTA (LAN)",
                hdhrHostLabel = "IP LAN o nombre de host de HDHomeRun",
                sourceNameLabel = "Nombre de la fuente",
                sourceNamePlaceholder = "p. ej. IPTV principal o antena local",
                xtreamUrlLabel = "URL del servidor Xtream",
                xtreamBackupLabel = "URL DNS de respaldo (opcional)",
                xtreamBackupPlaceholder = "Servidor alternativo opcional",
                usernameLabel = "Usuario",
                passwordLabel = "Contraseña",
                showPassLabel = "Mostrar",
                hidePassLabel = "Ocultar",
                backupPassphraseLabel = "Frase secreta de copia (si está cifrada)",
                xtreamEpgLabel = "URL XMLTV personalizada (opcional, por defecto xmltv.php)",
                xtreamEpgPlaceholder = "Déjalo vacío para usar xmltv.php del proveedor",
                portalUrlLabel = "URL del portal",
                portalMacLabel = "Dirección MAC asignada por el proveedor",
                portalUserLabel = "Usuario del portal (opcional)",
                portalPassLabel = "Contraseña del portal (opcional)",
                portalEpgLabel = "URL de guía XMLTV (opcional)",
                portalEpgPlaceholder = "Déjalo vacío para usar la guía del portal",
                playlistUrlLabel = "URL de lista M3U / M3U8",
                epgUrlLabel = "URL EPG XMLTV (.xml / .xml.gz, opcional)",
                authHeaderLabel = "Encabezado de auth opcional",
                authHeaderValueLabel = "Valor del encabezado",
                authHeaderValuePlaceholder = "Token opcional",
                mappingModeLabel = "Modo de clasificación",
                modeSmart = "Categorización inteligente",
                modePassthrough = "Conservar grupos de la lista",
                maxConnLabel = "Conexiones máx. (1–5)",
                expiryDateLabel = "Fecha de vencimiento (opcional, AAAA-MM-DD)",
                preset30d = "+30d",
                preset90d = "+90d",
                preset6m = "+6m",
                preset1y = "+1a",
                clearLabel = "Limpiar",
                includeUnmatchedLabel = "Incluir otros grupos de canales (Categorización inteligente)",
                includeReplaysLabel = "Incluir repeticiones deportivas VOD (sin películas/series)",
                saveBtnLabel = "Guardar fuente y sincronizar TV",
                restoreLabel = "Restaurar copia de seguridad JSON",
                restoreBtnLabel = "Subir y restaurar copia",
                jsDone = "Listo",
                jsSaving = "Guardando…",
                jsRestoring = "Restaurando…",
                jsRequestFailed = "Error en la solicitud: ",
                jsSelectBackupFirst = "Selecciona primero un archivo de copia JSON.",
                jsBackupTooLarge = "La copia supera el límite de 2 MB.",
                jsInvalidBackupShape = "Elige una copia de Dialbird con fuentes, favoritos y ajustes.",
                jsConfirmRestore = "¿Restaurar {sources} fuentes, {favorites} favoritos y los ajustes guardados en tu TV?",
                jsRestored = "Restaurado",
                jsRestoreFailed = "Error al restaurar: ",
                errLanOnly = "Solo se permiten conexiones LAN",
                errInvalidHost = "Encabezado Host no válido",
                errMalformedJson = "JSON con formato incorrecto",
                errUnsupportedType = "Elige un tipo de fuente compatible",
                errInvalidStalker = "Ingresa una URL HTTPS del portal y la MAC asignada por tu proveedor. Completa ambos campos de acceso si aplica.",
                errUnsafeUrl = "La URL debe ser una dirección http:// o https:// segura",
                errXtreamCredsRequired = "Se requieren usuario y contraseña de Xtream",
                errUnsafeBackupUrl = "La URL de respaldo debe ser http:// o https:// segura",
                errUnsafeEpgUrl = "La URL EPG debe ser http:// o https:// segura",
                errHttpsRequired = "Usa HTTPS para URLs de proveedores autenticados",
                errInvalidHeaderName = "Nombre de encabezado HTTP personalizado no válido",
                errInvalidExpiryDate = "La fecha de vencimiento debe ser una fecha válida AAAA-MM-DD (2000–2100)",
                errSaveFailed = "No se pudo guardar la fuente. Desbloquea el dispositivo Android e inténtalo de nuevo.",
                errRestoreFailedPrefix = "Error al restaurar: ",
                errInvalidBackup = "Copia de seguridad no válida",
                errPinLockedPeers = "PIN bloqueado: demasiados intentos de emparejamiento",
                errPinLockedCooldown = "PIN bloqueado tras varios errores; inténtalo de nuevo en {wait}",
                errPinLockedSession = "PIN bloqueado: demasiados intentos fallidos; reinicia el QR en la TV",
                errPinLockedAttempts = "Demasiados intentos de PIN incorrectos; bloqueado {wait}",
                errPinInvalid = "PIN incorrecto",
                errRouteDisabledClone = "Ruta deshabilitada durante la clonación de TV",
                errPayloadTooLarge = "El archivo supera el límite de 2 MiB",
                errBackupPassRequired = "La copia cifrada requiere una frase secreta. Ingrésala e inténtalo de nuevo.",
                errBackupPassInvalid = "Frase secreta incorrecta o copia cifrada dañada.",
                errCloneNotActive = "La clonación de TV no está activa en este dispositivo",
                errCloneExportFailed = "No se pudo exportar la configuración del TV",
                errNameTooLong = "El nombre de la fuente supera los 120 caracteres",
                errUrlTooLong = "La URL supera el límite de 2048 caracteres",
                errFieldTooLong = "El campo de encabezado o credencial supera los 512 caracteres",
                errNotFound = "No encontrado",
                optDispatcharr = "Servidor Dispatcharr (LAN o remoto)",
                dispatcharrUrlLabel = "URL de Dispatcharr (p. ej. http://192.168.1.50:9191)",
                dispatcharrProfileLabel = "Perfil de canales (opcional)",
                dispatcharrUserLabel = "Usuario XC (opcional)",
                dispatcharrPassLabel = "Contraseña XC (opcional)",
                dispatcharrAutoStreamsLabel = "Sin límite de streams simultáneos en la aplicación",
                dispatcharrStreamsHint = "Dispatcharr gestiona la disponibilidad de los streams. Se siguen aplicando los límites de reproducción del dispositivo.",
                errDispatcharrUrl = "Introduce una URL de Dispatcharr válida, p. ej. http://192.168.1.50:9191",
                errDispatcharrCredsPair = "Introduce el usuario y la contraseña XC, o deja ambos en blanco",
                openEditorLink = "Abrir editor de listas y EPG →",
            ),
            "zh-CN" to PairingStrings(
                pageTitle = "Dialbird — 快速设置",
                heading = "Dialbird — 手机配对设置",
                subtitle = "通过手机添加 M3U 播放列表、Xtream Codes 账号或 Stalker 门户。",
                langLabel = "语言",
                pinLabel = "电视设置 PIN 码（显示在电视屏幕上）",
                pinPlaceholder = "6 位 PIN 码",
                sourceTypeLabel = "源类型",
                optXtream = "Xtream Codes 提供商",
                optStalker = "Stalker 门户",
                optM3u = "M3U / M3U8 播放列表 + XMLTV",
                optHdhr = "HDHomeRun OTA 局域网调谐器",
                hdhrHostLabel = "HDHomeRun 局域网 IP 或主机名",
                sourceNameLabel = "源名称",
                sourceNamePlaceholder = "例如：主 IPTV 或本地频道",
                xtreamUrlLabel = "Xtream 服务器网址",
                xtreamBackupLabel = "备用 DNS 网址（可选）",
                xtreamBackupPlaceholder = "可选故障切换地址",
                usernameLabel = "用户名",
                passwordLabel = "密码",
                showPassLabel = "显示",
                hidePassLabel = "隐藏",
                backupPassphraseLabel = "备份密码（若已加密）",
                xtreamEpgLabel = "自定义 XMLTV 网址（可选，默认 xmltv.php）",
                xtreamEpgPlaceholder = "留空以使用提供商 xmltv.php",
                portalUrlLabel = "门户网址",
                portalMacLabel = "提供商分配的 MAC 地址",
                portalUserLabel = "门户用户名（可选）",
                portalPassLabel = "门户密码（可选）",
                portalEpgLabel = "XMLTV 节目单网址（可选）",
                portalEpgPlaceholder = "留空以使用门户节目单",
                playlistUrlLabel = "M3U / M3U8 播放列表网址",
                epgUrlLabel = "XMLTV EPG 网址（.xml / .xml.gz，可选）",
                authHeaderLabel = "可选认证请求头",
                authHeaderValueLabel = "请求头值",
                authHeaderValuePlaceholder = "可选令牌",
                mappingModeLabel = "频道分类模式",
                modeSmart = "智能自动分类",
                modePassthrough = "保留播放列表分组",
                maxConnLabel = "最大连接数（1–5）",
                expiryDateLabel = "到期日期（可选，YYYY-MM-DD）",
                preset30d = "+30天",
                preset90d = "+90天",
                preset6m = "+6个月",
                preset1y = "+1年",
                clearLabel = "清除",
                includeUnmatchedLabel = "包含其他频道分组（智能自动分类）",
                includeReplaysLabel = "包含体育比赛点播回放（排除电影/剧集）",
                saveBtnLabel = "保存源并同步电视",
                restoreLabel = "恢复 JSON 备份",
                restoreBtnLabel = "上传并恢复备份",
                jsDone = "完成",
                jsSaving = "保存中…",
                jsRestoring = "恢复中…",
                jsRequestFailed = "请求失败：",
                jsSelectBackupFirst = "请先选择 JSON 备份文件。",
                jsBackupTooLarge = "备份文件超过 2 MB 限制。",
                jsInvalidBackupShape = "请选择包含源、收藏和设置的 Dialbird 备份文件。",
                jsConfirmRestore = "是否在电视上恢复 {sources} 个源、{favorites} 个收藏以及已保存的设置？",
                jsRestored = "已恢复",
                jsRestoreFailed = "恢复失败：",
                errLanOnly = "仅允许局域网连接",
                errInvalidHost = "Host 请求头无效",
                errMalformedJson = "JSON 格式错误",
                errUnsupportedType = "请选择受支持的源类型",
                errInvalidStalker = "请输入 HTTPS 门户网址及提供商分配的 MAC 地址；如需登录请填写完整用户名和密码。",
                errUnsafeUrl = "网址必须是安全的 http:// 或 https:// 地址",
                errXtreamCredsRequired = "必须填写 Xtream 用户名和密码",
                errUnsafeBackupUrl = "备用网址必须是安全的 http:// 或 https:// 地址",
                errUnsafeEpgUrl = "EPG 网址必须是安全的 http:// 或 https:// 地址",
                errHttpsRequired = "带认证的提供商网址必须使用 HTTPS",
                errInvalidHeaderName = "自定义 HTTP 请求头名称无效",
                errInvalidExpiryDate = "到期日期必须为有效的 YYYY-MM-DD 日期（2000–2100）",
                errSaveFailed = "无法保存源。请解锁 Android 设备后重试。",
                errRestoreFailedPrefix = "恢复失败：",
                errInvalidBackup = "备份文件无效",
                errPinLockedPeers = "PIN 已锁定：配对尝试过多",
                errPinLockedCooldown = "连续失败过多，PIN 已锁定，请在 {wait}后重试",
                errPinLockedSession = "PIN 已锁定：失败次数过多，请在电视上重新启动扫码设置",
                errPinLockedAttempts = "错误 PIN 次数过多，已锁定 {wait}",
                errPinInvalid = "PIN 码无效",
                errRouteDisabledClone = "电视克隆共享期间已禁用此路径",
                errPayloadTooLarge = "提交内容超过 2 MiB 限制",
                errBackupPassRequired = "加密备份需要输入密码。请输入备份密码后重试。",
                errBackupPassInvalid = "备份密码错误或加密备份已损坏。",
                errCloneNotActive = "此设备未启用电视克隆共享",
                errCloneExportFailed = "无法导出电视配置",
                errNameTooLong = "源名称不能超过 120 个字符",
                errUrlTooLong = "网址不能超过 2048 个字符",
                errFieldTooLong = "请求头或凭据字段不能超过 512 个字符",
                errNotFound = "未找到",
                optDispatcharr = "Dispatcharr 服务器（局域网或远程）",
                dispatcharrUrlLabel = "Dispatcharr 地址（例如 http://192.168.1.50:9191）",
                dispatcharrProfileLabel = "频道配置文件（可选）",
                dispatcharrUserLabel = "XC 用户名（可选）",
                dispatcharrPassLabel = "XC 密码（可选）",
                dispatcharrAutoStreamsLabel = "应用不限制同时播放的流数",
                dispatcharrStreamsHint = "可用的流由 Dispatcharr 管理。设备的播放限制仍然适用。",
                errDispatcharrUrl = "请输入有效的 Dispatcharr 地址，例如 http://192.168.1.50:9191",
                errDispatcharrCredsPair = "请同时填写 XC 用户名和密码，或两者都留空",
                openEditorLink = "打开播放列表与 EPG 编辑器 →",
            ),
            "hi" to PairingStrings(
                pageTitle = "Dialbird — त्वरित सेटअप",
                heading = "Dialbird — फ़ोन सेटअप",
                subtitle = "अपने फ़ोन से M3U प्लेलिस्ट, Xtream Codes खाता या Stalker पोर्टल जोड़ें।",
                langLabel = "भाषा",
                pinLabel = "TV सेटअप PIN (TV स्क्रीन पर दिखाया गया)",
                pinPlaceholder = "6-अंकीय PIN",
                sourceTypeLabel = "स्रोत प्रकार",
                optXtream = "Xtream Codes प्रदाता",
                optStalker = "Stalker पोर्टल",
                optM3u = "M3U / M3U8 प्लेलिस्ट + XMLTV",
                optHdhr = "HDHomeRun OTA नेटवर्क ट्यूनर (LAN)",
                hdhrHostLabel = "HDHomeRun LAN IP या होस्टनाम",
                sourceNameLabel = "स्रोत का नाम",
                sourceNamePlaceholder = "जैसे: प्राइमरी IPTV या लोकल OTA",
                xtreamUrlLabel = "Xtream सर्वर URL",
                xtreamBackupLabel = "बैकअप DNS URL (वैकल्पिक)",
                xtreamBackupPlaceholder = "वैकल्पिक फ़ेलओवर होस्ट",
                usernameLabel = "उपयोगकर्ता नाम",
                passwordLabel = "पासवर्ड",
                showPassLabel = "दिखाएँ",
                hidePassLabel = "छिपाएँ",
                backupPassphraseLabel = "बैकअप पासफ़्रेज़ (यदि एन्क्रिप्टेड है)",
                xtreamEpgLabel = "कस्टम XMLTV URL (वैकल्पिक, डिफ़ॉल्ट xmltv.php)",
                xtreamEpgPlaceholder = "प्रदाता xmltv.php के लिए खाली छोड़ें",
                portalUrlLabel = "पोर्टल URL",
                portalMacLabel = "प्रदाता द्वारा दिया गया MAC पता",
                portalUserLabel = "पोर्टल उपयोगकर्ता नाम (वैकल्पिक)",
                portalPassLabel = "पोर्टल पासवर्ड (वैकल्पिक)",
                portalEpgLabel = "XMLTV गाइड URL (वैकल्पिक)",
                portalEpgPlaceholder = "पोर्टल गाइड के लिए खाली छोड़ें",
                playlistUrlLabel = "M3U / M3U8 प्लेलिस्ट URL",
                epgUrlLabel = "XMLTV EPG URL (.xml / .xml.gz, वैकल्पिक)",
                authHeaderLabel = "वैकल्पिक ऑथ हेडर",
                authHeaderValueLabel = "हेडर मान",
                authHeaderValuePlaceholder = "वैकल्पिक टोकन",
                mappingModeLabel = "चैनल मैपिंग मोड",
                modeSmart = "स्मार्ट ऑटो-श्रेणीकरण",
                modePassthrough = "प्लेलिस्ट समूह रखें",
                maxConnLabel = "अधिकतम कनेक्शन (1–5)",
                expiryDateLabel = "समाप्ति तिथि (वैकल्पिक, YYYY-MM-DD)",
                preset30d = "+30 दिन",
                preset90d = "+90 दिन",
                preset6m = "+6 माह",
                preset1y = "+1 वर्ष",
                clearLabel = "साफ़ करें",
                includeUnmatchedLabel = "अन्य चैनल समूह शामिल करें (स्मार्ट ऑटो-श्रेणीकरण)",
                includeReplaysLabel = "स्पोर्ट्स रीप्ले VOD शामिल करें (फ़िल्में/सीरीज़ नहीं)",
                saveBtnLabel = "स्रोत सहेजें और TV सिंक करें",
                restoreLabel = "JSON बैकअप पुनर्स्थापित करें",
                restoreBtnLabel = "बैकअप अपलोड व पुनर्स्थापित करें",
                jsDone = "पूर्ण",
                jsSaving = "सहेजा जा रहा है…",
                jsRestoring = "पुनर्स्थापित हो रहा है…",
                jsRequestFailed = "अनुरोध विफल: ",
                jsSelectBackupFirst = "पहले एक JSON बैकअप फ़ाइल चुनें।",
                jsBackupTooLarge = "बैकअप 2 MB की सीमा से अधिक है।",
                jsInvalidBackupShape = "स्रोत, पसंदीदा और सेटिंग्स वाला Dialbird बैकअप चुनें।",
                jsConfirmRestore = "क्या TV पर {sources} स्रोत, {favorites} पसंदीदा और सहेजी गई सेटिंग्स पुनर्स्थापित करें?",
                jsRestored = "पुनर्स्थापित",
                jsRestoreFailed = "पुनर्स्थापना विफल: ",
                errLanOnly = "केवल LAN कनेक्शन की अनुमति है",
                errInvalidHost = "अमान्य Host हेडर",
                errMalformedJson = "अमान्य JSON प्रारूप",
                errUnsupportedType = "समर्थित स्रोत प्रकार चुनें",
                errInvalidStalker = "HTTPS पोर्टल URL और प्रदाता द्वारा दिया गया MAC दर्ज करें। यदि आवश्यक हो तो दोनों लॉगिन फ़ील्ड भरें।",
                errUnsafeUrl = "URL एक सुरक्षित http:// या https:// पता होना चाहिए",
                errXtreamCredsRequired = "Xtream उपयोगकर्ता नाम और पासवर्ड आवश्यक हैं",
                errUnsafeBackupUrl = "बैकअप URL सुरक्षित http:// या https:// पता होना चाहिए",
                errUnsafeEpgUrl = "EPG URL सुरक्षित http:// या https:// पता होना चाहिए",
                errHttpsRequired = "प्रमाणीकृत प्रदाता URL के लिए HTTPS का उपयोग करें",
                errInvalidHeaderName = "अमान्य कस्टम HTTP हेडर नाम",
                errInvalidExpiryDate = "समाप्ति तिथि एक मान्य YYYY-MM-DD दिनांक (2000–2100) होनी चाहिए",
                errSaveFailed = "स्रोत सहेजा नहीं जा सका। Android डिवाइस अनलॉक करें और पुनः प्रयास करें।",
                errRestoreFailedPrefix = "पुनर्स्थापना विफल: ",
                errInvalidBackup = "अमान्य बैकअप",
                errPinLockedPeers = "PIN लॉक है — बहुत अधिक पेयरिंग प्रयास",
                errPinLockedCooldown = "बार-बार विफलता के बाद PIN लॉक है; {wait} बाद फिर से प्रयास करें",
                errPinLockedSession = "PIN लॉक है — बहुत अधिक विफल प्रयास; TV पर QR सेटअप फिर से शुरू करें",
                errPinLockedAttempts = "बहुत अधिक गलत PIN प्रयास; {wait} के लिए लॉक",
                errPinInvalid = "अमान्य PIN",
                errRouteDisabledClone = "TV क्लोन शेयरिंग के दौरान यह मार्ग अक्षम है",
                errPayloadTooLarge = "डेटा 2 MiB की सीमा से अधिक है",
                errBackupPassRequired = "एन्क्रिप्टेड बैकअप के लिए पासफ़्रेज़ आवश्यक है। पासफ़्रेज़ दर्ज कर पुनः प्रयास करें।",
                errBackupPassInvalid = "गलत बैकअप पासफ़्रेज़ या दूषित एन्क्रिप्टेड बैकअप।",
                errCloneNotActive = "इस डिवाइस पर TV क्लोन शेयरिंग सक्रिय नहीं है",
                errCloneExportFailed = "TV कॉन्फ़िगरेशन निर्यात नहीं किया जा सका",
                errNameTooLong = "स्रोत नाम 120 अक्षरों से अधिक है",
                errUrlTooLong = "URL 2048 अक्षरों की सीमा से अधिक है",
                errFieldTooLong = "हेडर या क्रेडेंशियल फ़ील्ड 512 अक्षरों से अधिक है",
                errNotFound = "नहीं मिला",
                optDispatcharr = "Dispatcharr सर्वर (LAN या रिमोट)",
                dispatcharrUrlLabel = "Dispatcharr URL (उदा. http://192.168.1.50:9191)",
                dispatcharrProfileLabel = "चैनल प्रोफ़ाइल (वैकल्पिक)",
                dispatcharrUserLabel = "XC उपयोगकर्ता नाम (वैकल्पिक)",
                dispatcharrPassLabel = "XC पासवर्ड (वैकल्पिक)",
                dispatcharrAutoStreamsLabel = "ऐप में एक साथ चलने वाली स्ट्रीम की कोई सीमा नहीं",
                dispatcharrStreamsHint = "स्ट्रीम की उपलब्धता Dispatcharr तय करता है। डिवाइस की प्लेबैक सीमाएँ लागू रहेंगी।",
                errDispatcharrUrl = "मान्य Dispatcharr URL दर्ज करें, उदा. http://192.168.1.50:9191",
                errDispatcharrCredsPair = "XC उपयोगकर्ता नाम और पासवर्ड दोनों दर्ज करें, या दोनों खाली छोड़ें",
                openEditorLink = "प्लेलिस्ट और EPG संपादक खोलें →",
            ),
            "ar" to PairingStrings(
                pageTitle = "Dialbird — إعداد سريع",
                heading = "Dialbird — الإعداد من الهاتف",
                subtitle = "أضف قائمة M3U أو حساب Xtream Codes أو بوابة Stalker من هاتفك.",
                langLabel = "اللغة",
                pinLabel = "رمز PIN لإعداد التلفاز (ظاهر على شاشة التلفاز)",
                pinPlaceholder = "رمز PIN من 6 أرقام",
                sourceTypeLabel = "نوع المصدر",
                optXtream = "مزوّد Xtream Codes",
                optStalker = "بوابة Stalker",
                optM3u = "قائمة M3U / M3U8 + XMLTV",
                optHdhr = "موالف شبكة HDHomeRun OTA (محلي)",
                hdhrHostLabel = "عنوان IP المحلي أو اسم مضيف HDHomeRun",
                sourceNameLabel = "اسم المصدر",
                sourceNamePlaceholder = "مثال: IPTV الرئيسي أو البث المحلي",
                xtreamUrlLabel = "رابط خادم Xtream",
                xtreamBackupLabel = "رابط DNS احتياطي (اختياري)",
                xtreamBackupPlaceholder = "خادم بديل اختياري",
                usernameLabel = "اسم المستخدم",
                passwordLabel = "كلمة المرور",
                showPassLabel = "إظهار",
                hidePassLabel = "إخفاء",
                backupPassphraseLabel = "عبارة مرور النسخة الاحتياطية (إن كانت مشفرة)",
                xtreamEpgLabel = "رابط XMLTV مخصص (اختياري، الافتراضي xmltv.php)",
                xtreamEpgPlaceholder = "اتركه فارغاً لاستخدام xmltv.php من المزوّد",
                portalUrlLabel = "رابط البوابة",
                portalMacLabel = "عنوان MAC المخصص من المزوّد",
                portalUserLabel = "اسم مستخدم البوابة (اختياري)",
                portalPassLabel = "كلمة مرور البوابة (اختياري)",
                portalEpgLabel = "رابط دليل XMLTV (اختياري)",
                portalEpgPlaceholder = "اتركه فارغاً لاستخدام دليل البوابة",
                playlistUrlLabel = "رابط قائمة M3U / M3U8",
                epgUrlLabel = "رابط دليل XMLTV EPG (.xml / .xml.gz، اختياري)",
                authHeaderLabel = "ترويسة مصادقة اختيارية",
                authHeaderValueLabel = "قيمة الترويسة",
                authHeaderValuePlaceholder = "رمز اختياري",
                mappingModeLabel = "وضع تصنيف القنوات",
                modeSmart = "تصنيف ذكي تلقائي",
                modePassthrough = "الاحتفاظ بمجموعات القائمة",
                maxConnLabel = "الحد الأقصى للاتصالات (1–5)",
                expiryDateLabel = "تاريخ انتهاء الصلاحية (اختياري، YYYY-MM-DD)",
                preset30d = "\u2066+30\u2069 يومًا",
                preset90d = "\u2066+90\u2069 يومًا",
                preset6m = "\u2066+6\u2069 أشهر",
                preset1y = "\u2066+1\u2069 سنة",
                clearLabel = "مسح",
                includeUnmatchedLabel = "تضمين مجموعات القنوات الأخرى (التصنيف الذكي)",
                includeReplaysLabel = "تضمين إعادات المباريات الرياضية VOD (دون الأفلام/المسلسلات)",
                saveBtnLabel = "حفظ المصدر ومزامنة التلفاز",
                restoreLabel = "استعادة نسخة احتياطية JSON",
                restoreBtnLabel = "رفع واستعادة النسخة الاحتياطية",
                jsDone = "تم",
                jsSaving = "جارٍ الحفظ…",
                jsRestoring = "جارٍ الاستعادة…",
                jsRequestFailed = "فشل الطلب: ",
                jsSelectBackupFirst = "اختر ملف نسخة احتياطية JSON أولاً.",
                jsBackupTooLarge = "يتجاوز ملف النسخة الاحتياطية حد 2 ميغابايت.",
                jsInvalidBackupShape = "اختر نسخة Dialbird احتياطية تحتوي على المصادر والمفضلة والإعدادات.",
                jsConfirmRestore = "هل تريد استعادة {sources} مصادر و{favorites} مفضلة والإعدادات المحفوظة على التلفاز؟",
                jsRestored = "تمت الاستعادة",
                jsRestoreFailed = "فشلت الاستعادة: ",
                errLanOnly = "يُسمح باتصالات الشبكة المحلية فقط",
                errInvalidHost = "ترويسة Host غير صالحة",
                errMalformedJson = "تنسيق JSON غير صالح",
                errUnsupportedType = "اختر نوع مصدر مدعوم",
                errInvalidStalker = "أدخل رابط بوابة HTTPS وعنوان MAC المخصص من المزوّد، وأكمل حقلي الدخول عند الحاجة.",
                errUnsafeUrl = "يجب أن يكون الرابط عنوان http:// أو https:// آمناً",
                errXtreamCredsRequired = "اسم المستخدم وكلمة المرور لـ Xtream مطلوبان",
                errUnsafeBackupUrl = "يجب أن يكون الرابط الاحتياطي عنوان http:// أو https:// آمناً",
                errUnsafeEpgUrl = "يجب أن يكون رابط EPG عنوان http:// أو https:// آمناً",
                errHttpsRequired = "استخدم HTTPS لروابط المزوّدين التي تتطلب مصادقة",
                errInvalidHeaderName = "اسم ترويسة HTTP المخصصة غير صالح",
                errInvalidExpiryDate = "يجب أن يكون تاريخ الانتهاء بصيغة YYYY-MM-DD صالحة (2000–2100)",
                errSaveFailed = "تعذر حفظ المصدر. افتح قفل جهاز Android وحاول مرة أخرى.",
                errRestoreFailedPrefix = "فشلت الاستعادة: ",
                errInvalidBackup = "نسخة احتياطية غير صالحة",
                errPinLockedPeers = "تم قفل رمز PIN — محاولات اقتران كثيرة جداً",
                errPinLockedCooldown = "تم قفل رمز PIN بعد محاولات فاشلة متكررة؛ أعد المحاولة بعد {wait}",
                errPinLockedSession = "تم قفل رمز PIN — محاولات فاشلة كثيرة جداً؛ أعد تشغيل إعداد QR على التلفاز",
                errPinLockedAttempts = "محاولات PIN خاطئة كثيرة جداً؛ مقفل لمدة {wait}",
                errPinInvalid = "رمز PIN غير صحيح",
                errRouteDisabledClone = "تم تعطيل هذا المسار أثناء مشاركة نسخ التلفاز",
                errPayloadTooLarge = "يتجاوز حجم البيانات الحد المسموح به (2 ميغابايت)",
                errBackupPassRequired = "تتطلب النسخة الاحتياطية المشفرة عبارة مرور. أدخل عبارة المرور وحاول مرة أخرى.",
                errBackupPassInvalid = "عبارة مرور النسخة الاحتياطية غير صحيحة أو الملف تالف.",
                errCloneNotActive = "مشاركة نسخ التلفاز غير مفعّلة على هذا الجهاز",
                errCloneExportFailed = "تعذر تصدير إعدادات التلفاز",
                errNameTooLong = "يتجاوز اسم المصدر 120 حرفاً",
                errUrlTooLong = "يتجاوز الرابط الحد المسموح به وهو 2048 حرفاً",
                errFieldTooLong = "يتجاوز حقل الترويسة أو بيانات الاعتماد 512 حرفاً",
                errNotFound = "غير موجود",
                optDispatcharr = "خادم Dispatcharr (الشبكة المحلية أو عن بُعد)",
                dispatcharrUrlLabel = "عنوان Dispatcharr (مثل ⁦http://192.168.1.50:9191⁩)",
                dispatcharrProfileLabel = "ملف تعريف القنوات (اختياري)",
                dispatcharrUserLabel = "اسم مستخدم XC (اختياري)",
                dispatcharrPassLabel = "كلمة مرور XC (اختيارية)",
                dispatcharrAutoStreamsLabel = "لا يفرض التطبيق حدًا لعدد عمليات البث المتزامنة",
                dispatcharrStreamsHint = "يتحكم Dispatcharr في توفر البث. تظل حدود التشغيل على الجهاز سارية.",
                errDispatcharrUrl = "أدخل عنوان Dispatcharr صالحًا، مثل ⁦http://192.168.1.50:9191⁩",
                errDispatcharrCredsPair = "أدخل اسم مستخدم XC وكلمة المرور معًا، أو اترك كليهما فارغين",
                openEditorLink = "فتح محرر القوائم ودليل البرامج ←",
            ),
            "pt-BR" to PairingStrings(
                pageTitle = "Dialbird — Configuração rápida",
                heading = "Dialbird — Configurar pelo celular",
                subtitle = "Adicione sua lista M3U, conta Xtream Codes ou portal Stalker pelo celular.",
                langLabel = "Idioma",
                pinLabel = "PIN de configuração da TV (exibido na tela da TV)",
                pinPlaceholder = "PIN de 6 dígitos",
                sourceTypeLabel = "Tipo de fonte",
                optXtream = "Provedor Xtream Codes",
                optStalker = "Portal Stalker",
                optM3u = "Lista M3U / M3U8 + XMLTV",
                optHdhr = "Sintonizador de rede HDHomeRun OTA (LAN)",
                hdhrHostLabel = "IP LAN ou hostname do HDHomeRun",
                sourceNameLabel = "Nome da fonte",
                sourceNamePlaceholder = "ex.: IPTV Principal ou TV Local",
                xtreamUrlLabel = "URL do servidor Xtream",
                xtreamBackupLabel = "URL DNS de backup (opcional)",
                xtreamBackupPlaceholder = "Servidor alternativo opcional",
                usernameLabel = "Usuário",
                passwordLabel = "Senha",
                showPassLabel = "Mostrar",
                hidePassLabel = "Ocultar",
                backupPassphraseLabel = "Frase secreta do backup (se criptografado)",
                xtreamEpgLabel = "URL XMLTV personalizada (opcional, padrão xmltv.php)",
                xtreamEpgPlaceholder = "Deixe em branco para usar xmltv.php do provedor",
                portalUrlLabel = "URL do portal",
                portalMacLabel = "Endereço MAC atribuído pelo provedor",
                portalUserLabel = "Usuário do portal (opcional)",
                portalPassLabel = "Senha do portal (opcional)",
                portalEpgLabel = "URL do guia XMLTV (opcional)",
                portalEpgPlaceholder = "Deixe em branco para usar o guia do portal",
                playlistUrlLabel = "URL da lista M3U / M3U8",
                epgUrlLabel = "URL EPG XMLTV (.xml / .xml.gz, opcional)",
                authHeaderLabel = "Cabeçalho de auth opcional",
                authHeaderValueLabel = "Valor do cabeçalho",
                authHeaderValuePlaceholder = "Token opcional",
                mappingModeLabel = "Modo de organização",
                modeSmart = "Categorização inteligente",
                modePassthrough = "Manter grupos da lista",
                maxConnLabel = "Conexões máx. (1–5)",
                expiryDateLabel = "Data de validade (opcional, AAAA-MM-DD)",
                preset30d = "+30d",
                preset90d = "+90d",
                preset6m = "+6m",
                preset1y = "+1a",
                clearLabel = "Limpar",
                includeUnmatchedLabel = "Incluir outros grupos de canais (Categorização inteligente)",
                includeReplaysLabel = "Incluir replays esportivos VOD (sem filmes/séries)",
                saveBtnLabel = "Salvar fonte e sincronizar TV",
                restoreLabel = "Restaurar backup JSON",
                restoreBtnLabel = "Enviar e restaurar backup",
                jsDone = "Concluído",
                jsSaving = "Salvando…",
                jsRestoring = "Restaurando…",
                jsRequestFailed = "Falha na solicitação: ",
                jsSelectBackupFirst = "Selecione primeiro um arquivo de backup JSON.",
                jsBackupTooLarge = "O backup excede o limite de 2 MB.",
                jsInvalidBackupShape = "Escolha um backup do Dialbird com fontes, favoritos e configurações.",
                jsConfirmRestore = "Restaurar {sources} fontes, {favorites} favoritos e as configurações salvas na sua TV?",
                jsRestored = "Restaurado",
                jsRestoreFailed = "Falha ao restaurar: ",
                errLanOnly = "Somente conexões LAN são permitidas",
                errInvalidHost = "Cabeçalho Host inválido",
                errMalformedJson = "JSON inválido",
                errUnsupportedType = "Escolha um tipo de fonte compatível",
                errInvalidStalker = "Informe uma URL HTTPS do portal e o MAC atribuído pelo provedor. Preencha ambos os campos de login se necessário.",
                errUnsafeUrl = "A URL deve ser um endereço http:// ou https:// seguro",
                errXtreamCredsRequired = "Usuário e senha do Xtream são obrigatórios",
                errUnsafeBackupUrl = "A URL de backup deve ser um endereço http:// ou https:// seguro",
                errUnsafeEpgUrl = "A URL EPG deve ser um endereço http:// ou https:// seguro",
                errHttpsRequired = "Use HTTPS para URLs de provedores autenticados",
                errInvalidHeaderName = "Nome de cabeçalho HTTP personalizado inválido",
                errInvalidExpiryDate = "A data de validade deve ser uma data AAAA-MM-DD válida (2000–2100)",
                errSaveFailed = "Não foi possível salvar a fonte. Desbloqueie o dispositivo Android e tente novamente.",
                errRestoreFailedPrefix = "Falha ao restaurar: ",
                errInvalidBackup = "Backup inválido",
                errPinLockedPeers = "PIN bloqueado — muitas tentativas de pareamento",
                errPinLockedCooldown = "PIN bloqueado após falhas repetidas; tente novamente em {wait}",
                errPinLockedSession = "PIN bloqueado — muitas tentativas falhas; reinicie o QR na TV",
                errPinLockedAttempts = "Muitas tentativas incorretas de PIN; bloqueado por {wait}",
                errPinInvalid = "PIN inválido",
                errRouteDisabledClone = "Rota desativada durante o compartilhamento de clonagem de TV",
                errPayloadTooLarge = "Os dados excedem o limite de 2 MiB",
                errBackupPassRequired = "O backup criptografado exige uma frase secreta. Informe-a e tente novamente.",
                errBackupPassInvalid = "Frase secreta incorreta ou backup criptografado corrompido.",
                errCloneNotActive = "O compartilhamento de clonagem de TV não está ativo neste dispositivo",
                errCloneExportFailed = "Não foi possível exportar a configuração da TV",
                errNameTooLong = "O nome da fonte excede 120 caracteres",
                errUrlTooLong = "A URL excede o limite de 2048 caracteres",
                errFieldTooLong = "O campo de cabeçalho ou credencial excede 512 caracteres",
                errNotFound = "Não encontrado",
                optDispatcharr = "Servidor Dispatcharr (LAN ou remoto)",
                dispatcharrUrlLabel = "URL do Dispatcharr (ex.: http://192.168.1.50:9191)",
                dispatcharrProfileLabel = "Perfil de canais (opcional)",
                dispatcharrUserLabel = "Usuário XC (opcional)",
                dispatcharrPassLabel = "Senha XC (opcional)",
                dispatcharrAutoStreamsLabel = "Sem limite de streams simultâneos no app",
                dispatcharrStreamsHint = "O Dispatcharr controla a disponibilidade dos streams. Os limites de reprodução do dispositivo continuam valendo.",
                errDispatcharrUrl = "Informe uma URL do Dispatcharr válida, ex.: http://192.168.1.50:9191",
                errDispatcharrCredsPair = "Informe o usuário e a senha XC, ou deixe ambos em branco",
                openEditorLink = "Abrir editor de listas e EPG →",
            ),
            "fr" to PairingStrings(
                pageTitle = "Dialbird — Configuration rapide",
                heading = "Dialbird — Configuration mobile",
                subtitle = "Ajoutez votre liste M3U, compte Xtream Codes ou portail Stalker depuis votre téléphone.",
                langLabel = "Langue",
                pinLabel = "Code PIN TV (affiché sur l'écran du téléviseur)",
                pinPlaceholder = "PIN à 6 chiffres",
                sourceTypeLabel = "Type de source",
                optXtream = "Fournisseur Xtream Codes",
                optStalker = "Portail Stalker",
                optM3u = "Liste M3U / M3U8 + XMLTV",
                optHdhr = "Tuner réseau HDHomeRun OTA (LAN)",
                hdhrHostLabel = "IP LAN ou nom d'hôte HDHomeRun",
                sourceNameLabel = "Nom de la source",
                sourceNamePlaceholder = "ex. IPTV principale ou TNT locale",
                xtreamUrlLabel = "URL du serveur Xtream",
                xtreamBackupLabel = "URL DNS de secours (facultatif)",
                xtreamBackupPlaceholder = "Hôte de secours facultatif",
                usernameLabel = "Nom d'utilisateur",
                passwordLabel = "Mot de passe",
                showPassLabel = "Afficher",
                hidePassLabel = "Masquer",
                backupPassphraseLabel = "Phrase secrète de sauvegarde (si chiffrée)",
                xtreamEpgLabel = "URL XMLTV personnalisée (facultatif, xmltv.php par défaut)",
                xtreamEpgPlaceholder = "Laisser vide pour xmltv.php du fournisseur",
                portalUrlLabel = "URL du portail",
                portalMacLabel = "Adresse MAC attribuée par le fournisseur",
                portalUserLabel = "Identifiant du portail (facultatif)",
                portalPassLabel = "Mot de passe du portail (facultatif)",
                portalEpgLabel = "URL du guide XMLTV (facultatif)",
                portalEpgPlaceholder = "Laisser vide pour le guide du portail",
                playlistUrlLabel = "URL de la liste M3U / M3U8",
                epgUrlLabel = "URL EPG XMLTV (.xml / .xml.gz, facultatif)",
                authHeaderLabel = "En-tête d'auth facultatif",
                authHeaderValueLabel = "Valeur de l'en-tête",
                authHeaderValuePlaceholder = "Jeton facultatif",
                mappingModeLabel = "Mode de classement",
                modeSmart = "Catégorisation intelligente",
                modePassthrough = "Conserver les groupes de la liste",
                maxConnLabel = "Connexions max. (1–5)",
                expiryDateLabel = "Date d'expiration (facultatif, AAAA-MM-JJ)",
                preset30d = "+30 j",
                preset90d = "+90 j",
                preset6m = "+6 m",
                preset1y = "+1 an",
                clearLabel = "Effacer",
                includeUnmatchedLabel = "Inclure les autres groupes de chaînes (Catégorisation intelligente)",
                includeReplaysLabel = "Inclure les replays sportifs VOD (hors films/séries)",
                saveBtnLabel = "Enregistrer la source et synchroniser la TV",
                restoreLabel = "Restaurer une sauvegarde JSON",
                restoreBtnLabel = "Importer et restaurer la sauvegarde",
                jsDone = "Terminé",
                jsSaving = "Enregistrement…",
                jsRestoring = "Restauration…",
                jsRequestFailed = "Échec de la requête : ",
                jsSelectBackupFirst = "Sélectionnez d'abord un fichier de sauvegarde JSON.",
                jsBackupTooLarge = "La sauvegarde dépasse la limite de 2 Mo.",
                jsInvalidBackupShape = "Choisissez une sauvegarde Dialbird contenant les sources, favoris et réglages.",
                jsConfirmRestore = "Restaurer {sources} sources, {favorites} favoris et les réglages enregistrés sur votre TV ?",
                jsRestored = "Restauré",
                jsRestoreFailed = "Échec de la restauration : ",
                errLanOnly = "Connexions LAN uniquement",
                errInvalidHost = "En-tête Host non valide",
                errMalformedJson = "JSON mal formé",
                errUnsupportedType = "Choisissez un type de source pris en charge",
                errInvalidStalker = "Saisissez une URL HTTPS de portail et l'adresse MAC attribuée par votre fournisseur. Remplissez les deux champs d'identifiants si nécessaire.",
                errUnsafeUrl = "L'URL doit être une adresse http:// ou https:// sûre",
                errXtreamCredsRequired = "Le nom d'utilisateur et le mot de passe Xtream sont requis",
                errUnsafeBackupUrl = "L'URL de secours doit être une adresse http:// ou https:// sûre",
                errUnsafeEpgUrl = "L'URL EPG doit être une adresse http:// ou https:// sûre",
                errHttpsRequired = "Utilisez HTTPS pour les URL de fournisseurs authentifiés",
                errInvalidHeaderName = "Nom d'en-tête HTTP personnalisé non valide",
                errInvalidExpiryDate = "La date d'expiration doit être une date AAAA-MM-JJ valide (2000–2100)",
                errSaveFailed = "Impossible d'enregistrer la source. Déverrouillez l'appareil Android et réessayez.",
                errRestoreFailedPrefix = "Échec de la restauration : ",
                errInvalidBackup = "Sauvegarde non valide",
                errPinLockedPeers = "PIN verrouillé — trop de tentatives d'appairage",
                errPinLockedCooldown = "PIN verrouillé après plusieurs échecs ; réessayez dans {wait}",
                errPinLockedSession = "PIN verrouillé — trop de tentatives échouées ; relancez le QR sur la TV",
                errPinLockedAttempts = "Trop de tentatives de PIN erronées ; verrouillé {wait}",
                errPinInvalid = "PIN non valide",
                errRouteDisabledClone = "Route désactivée pendant le partage de clonage TV",
                errPayloadTooLarge = "Les données dépassent la limite de 2 Mio",
                errBackupPassRequired = "La sauvegarde chiffrée nécessite une phrase secrète. Saisissez-la et réessayez.",
                errBackupPassInvalid = "Phrase secrète incorrecte ou sauvegarde chiffrée corrompue.",
                errCloneNotActive = "Le partage de clonage TV n'est pas actif sur cet appareil",
                errCloneExportFailed = "Impossible d'exporter la configuration TV",
                errNameTooLong = "Le nom de la source dépasse 120 caractères",
                errUrlTooLong = "L'URL dépasse la limite de 2048 caractères",
                errFieldTooLong = "Le champ d'en-tête ou d'identifiant dépasse 512 caractères",
                errNotFound = "Introuvable",
                optDispatcharr = "Serveur Dispatcharr (LAN ou distant)",
                dispatcharrUrlLabel = "URL de Dispatcharr (ex. http://192.168.1.50:9191)",
                dispatcharrProfileLabel = "Profil de chaînes (facultatif)",
                dispatcharrUserLabel = "Nom d'utilisateur XC (facultatif)",
                dispatcharrPassLabel = "Mot de passe XC (facultatif)",
                dispatcharrAutoStreamsLabel = "Aucune limite de flux simultanés dans l’application",
                dispatcharrStreamsHint = "Dispatcharr gère la disponibilité des flux. Les limites de lecture de l’appareil restent en vigueur.",
                errDispatcharrUrl = "Saisissez une URL Dispatcharr valide, ex. http://192.168.1.50:9191",
                errDispatcharrCredsPair = "Saisissez le nom d'utilisateur et le mot de passe XC, ou laissez les deux vides",
                openEditorLink = "Ouvrir l’éditeur de listes et d’EPG →",
            ),
            )
        }

        private fun stringsFor(lang: String): PairingStrings =
            STRINGS_BY_LANG[normalizeLanguageTag(lang) ?: "en"] ?: STRINGS_BY_LANG.getValue("en")

        private val EDITOR_I18N_BY_LANG: Map<String, Map<String, String>> by lazy {
            mapOf(
                "es" to mapOf(
                    "pageTitle" to "Editor LAN de listas y EPG de Dialbird",
                    "heading" to "Editor LAN de Dialbird",
                    "subtitle" to "Edita canales, grupos, fuentes XMLTV EPG y prueba duplicados por HTTPS.",
                    "pinPlaceholder" to "PIN de 6 dígitos",
                    "loadCatalog" to "Cargar catálogo",
                    "backSetup" to "Configurar fuentes y NAS",
                    "tabChannels" to "Canales",
                    "tabGroups" to "Grupos",
                    "tabEpg" to "Fuentes EPG",
                    "tabDups" to "Duplicados y prueba",
                    "tabUndo" to "Deshacer",
                    "searchPlaceholder" to "Buscar título, grupo, TVG ID…",
                    "allSources" to "Todas las fuentes",
                    "allGroups" to "Todos los grupos",
                    "ungrouped" to "(Sin grupo)",
                    "hiddenOnly" to "Solo ocultos",
                    "hideShown" to "Ocultar visibles",
                    "showShown" to "Mostrar visibles",
                    "enterPinPrompt" to "Ingresa el PIN y haz clic en Cargar catálogo.",
                    "colChannel" to "Canal",
                    "colCustomTitle" to "Título personalizado",
                    "colCustomGroup" to "Grupo personalizado",
                    "colCustomTvg" to "TVG ID personalizado",
                    "colBackup" to "Respaldo",
                    "colFav" to "Fav",
                    "colShow" to "Ver",
                    "colSave" to "Guardar",
                    "prev" to "Anterior",
                    "next" to "Siguiente",
                    "grpHelp" to "Cambia la visibilidad, el orden o renombra el grupo personalizado de sus canales.",
                    "colGroupKey" to "Grupo",
                    "colChannels" to "Canales",
                    "colRenameTo" to "Renombrar canales a",
                    "colVisible" to "Visible",
                    "colOrder" to "Orden",
                    "renamePlaceholder" to "Nuevo grupo personalizado (opcional)",
                    "epgNamePlaceholder" to "Nombre EPG (opcional)",
                    "addXmltv" to "Agregar XMLTV",
                    "syncEpgNow" to "Sincronizar EPG",
                    "colName" to "Nombre",
                    "colHost" to "Host",
                    "colPrograms" to "Programas",
                    "colStatus" to "Estado",
                    "colActions" to "Acciones",
                    "probeSelected" to "Probar seleccionados (máx. 25)",
                    "cancelProbe" to "Cancelar prueba",
                    "selectUnchecked" to "Seleccionar sin probar",
                    "probeHint" to "Selecciona streams duplicados para verificar disponibilidad HTTP y latencia.",
                    "colPick" to "Elegir",
                    "colCluster" to "Grupo / Clúster",
                    "colSource" to "Fuente",
                    "colQuality" to "Calidad",
                    "colProbeResult" to "Resultado",
                    "colAction" to "Acción",
                    "undoLast" to "Deshacer último cambio",
                    "undoHelp" to "Vuelve a enviar el estado anterior de canales o grupos en esta sesión LAN.",
                    "autoLabel" to "(Auto)",
                    "matchingChannels" to "{matching} canales coincidentes (mostrando {shown})",
                    "pageInfo" to "Página {cur} / {total}",
                    "loadedSummary" to "Cargados {channels} canales y {groups} grupos.",
                    "savedPrefix" to "Guardado ",
                    "updatedChannels" to "Se actualizaron {count} canales.",
                    "savedGroupPrefix" to "Grupo guardado ",
                    "enabledLabel" to "Activo",
                    "pausedLabel" to "Pausado",
                    "pauseBtn" to "Pausar",
                    "enableBtn" to "Activar",
                    "removeBtn" to "Eliminar",
                    "addedEpg" to "EPG agregado",
                    "doneLabel" to "Listo",
                    "probeOk" to "OK",
                    "probeFail" to "FALLO",
                    "notProbed" to "Sin probar",
                    "hideBtn" to "Ocultar",
                    "unhideBtn" to "Mostrar",
                    "noDups" to "No se detectaron grupos de canales duplicados.",
                    "hidPrefix" to "Ocultado ",
                    "restoredPrefix" to "Mostrado ",
                    "selectProbeFirst" to "Selecciona hasta 25 canales primero.",
                    "probingMsg" to "Probando {count} streams (máx. 5 s)…",
                    "probeDone" to "Listo: {up} / {total} disponibles.",
                    "probeCancelled" to "Prueba cancelada.",
                    "nothingToUndo" to "Nada para deshacer.",
                    "undidPrefix" to "Deshecho: ",
                    "editPrefix" to "Editar ",
                    "groupPrefix" to "Grupo ",
                    "reorderLabel" to "Reordenar grupos",
                    "visibilityLabel" to "Visibilidad del canal",
                    "hideActionPrefix" to "Ocultar ",
                    "showActionPrefix" to "Mostrar ",
                    "invalidResponse" to "Respuesta no válida del servidor",
                ),
                "zh-CN" to mapOf(
                    "pageTitle" to "Dialbird 局域网播放列表与 EPG 编辑器",
                    "heading" to "Dialbird 局域网编辑器",
                    "subtitle" to "通过 HTTPS 编辑频道、分组、XMLTV EPG 源并检测重复频道。",
                    "pinPlaceholder" to "6 位 PIN 码",
                    "loadCatalog" to "加载目录",
                    "backSetup" to "源与 NAS 设置",
                    "tabChannels" to "频道",
                    "tabGroups" to "分组",
                    "tabEpg" to "EPG 源",
                    "tabDups" to "重复与检测",
                    "tabUndo" to "撤销",
                    "searchPlaceholder" to "搜索名称、分组、TVG ID…",
                    "allSources" to "所有源",
                    "allGroups" to "所有分组",
                    "ungrouped" to "（未分组）",
                    "hiddenOnly" to "仅显示已隐藏",
                    "hideShown" to "隐藏当前列表",
                    "showShown" to "显示当前列表",
                    "enterPinPrompt" to "输入 PIN 码并点击“加载目录”。",
                    "colChannel" to "频道",
                    "colCustomTitle" to "自定义名称",
                    "colCustomGroup" to "自定义分组",
                    "colCustomTvg" to "自定义 TVG ID",
                    "colBackup" to "备用频道",
                    "colFav" to "收藏",
                    "colShow" to "显示",
                    "colSave" to "保存",
                    "prev" to "上一页",
                    "next" to "下一页",
                    "grpHelp" to "切换显示状态、调整分组顺序，或重命名分组内频道的自定义分组。",
                    "colGroupKey" to "分组名",
                    "colChannels" to "频道数",
                    "colRenameTo" to "重命名频道至",
                    "colVisible" to "可见",
                    "colOrder" to "排序",
                    "renamePlaceholder" to "新自定义分组（可选）",
                    "epgNamePlaceholder" to "EPG 名称（可选）",
                    "addXmltv" to "添加 XMLTV",
                    "syncEpgNow" to "立即同步 EPG",
                    "colName" to "名称",
                    "colHost" to "主机",
                    "colPrograms" to "节目数",
                    "colStatus" to "状态",
                    "colActions" to "操作",
                    "probeSelected" to "检测所选（最多 25 个）",
                    "cancelProbe" to "取消检测",
                    "selectUnchecked" to "选择未检测项",
                    "probeHint" to "选择重复流以检查 HTTP 可达性与延迟。",
                    "colPick" to "选择",
                    "colCluster" to "分组 / 簇",
                    "colSource" to "源",
                    "colQuality" to "画质",
                    "colProbeResult" to "检测结果",
                    "colAction" to "操作",
                    "undoLast" to "撤销上次更改",
                    "undoHelp" to "在此局域网会话中重放先前的频道/分组状态。",
                    "autoLabel" to "（自动）",
                    "matchingChannels" to "匹配 {matching} 个频道（显示 {shown} 个）",
                    "pageInfo" to "第 {cur} / {total} 页",
                    "loadedSummary" to "已加载 {channels} 个频道，{groups} 个分组。",
                    "savedPrefix" to "已保存 ",
                    "updatedChannels" to "已更新 {count} 个频道。",
                    "savedGroupPrefix" to "已保存分组 ",
                    "enabledLabel" to "已启用",
                    "pausedLabel" to "已暂停",
                    "pauseBtn" to "暂停",
                    "enableBtn" to "启用",
                    "removeBtn" to "移除",
                    "addedEpg" to "已添加 EPG",
                    "doneLabel" to "完成",
                    "probeOk" to "正常",
                    "probeFail" to "失败",
                    "notProbed" to "未检测",
                    "hideBtn" to "隐藏",
                    "unhideBtn" to "取消隐藏",
                    "noDups" to "未检测到重复频道。",
                    "hidPrefix" to "已隐藏 ",
                    "restoredPrefix" to "已恢复 ",
                    "selectProbeFirst" to "请先选择最多 25 个频道。",
                    "probingMsg" to "正在检测 {count} 个流（最长 5 秒超时）…",
                    "probeDone" to "完成：{up} / {total} 可用。",
                    "probeCancelled" to "检测已取消。",
                    "nothingToUndo" to "没有可撤销的操作。",
                    "undidPrefix" to "已撤销：",
                    "editPrefix" to "编辑 ",
                    "groupPrefix" to "分组 ",
                    "reorderLabel" to "调整分组顺序",
                    "visibilityLabel" to "频道可见性",
                    "hideActionPrefix" to "隐藏 ",
                    "showActionPrefix" to "显示 ",
                    "invalidResponse" to "服务器返回无效",
                ),
                "hi" to mapOf(
                    "pageTitle" to "Dialbird LAN प्लेलिस्ट और EPG संपादक",
                    "heading" to "Dialbird LAN संपादक",
                    "subtitle" to "HTTPS पर चैनल, समूह, XMLTV EPG स्रोत संपादित करें और डुप्लिकेट जांचें।",
                    "pinPlaceholder" to "6-अंकों का PIN",
                    "loadCatalog" to "कैटलॉग लोड करें",
                    "backSetup" to "स्रोत और NAS सेटअप",
                    "tabChannels" to "चैनल",
                    "tabGroups" to "समूह",
                    "tabEpg" to "EPG स्रोत",
                    "tabDups" to "डुप्लिकेट व जांच",
                    "tabUndo" to "पूर्ववत करें",
                    "searchPlaceholder" to "शीर्षक, समूह, TVG ID खोजें…",
                    "allSources" to "सभी स्रोत",
                    "allGroups" to "सभी समूह",
                    "ungrouped" to "(बिना समूह)",
                    "hiddenOnly" to "केवल छिपे हुए",
                    "hideShown" to "दिखे चैनल छिपाएँ",
                    "showShown" to "दिखे चैनल दिखाएँ",
                    "enterPinPrompt" to "PIN दर्ज करें और कैटलॉग लोड करें पर क्लिक करें।",
                    "colChannel" to "चैनल",
                    "colCustomTitle" to "कस्टम शीर्षक",
                    "colCustomGroup" to "कस्टम समूह",
                    "colCustomTvg" to "कस्टम TVG ID",
                    "colBackup" to "बैकअप",
                    "colFav" to "पसंदीदा",
                    "colShow" to "दिखाएँ",
                    "colSave" to "सहेजें",
                    "prev" to "पिछला",
                    "next" to "अगला",
                    "grpHelp" to "दृश्यता बदलें, क्रम समायोजित करें, या समूह के चैनलों का कस्टम समूह नाम बदलें।",
                    "colGroupKey" to "समूह कुंजी",
                    "colChannels" to "चैनल",
                    "colRenameTo" to "चैनलों का नया समूह",
                    "colVisible" to "दिखाई दे",
                    "colOrder" to "क्रम",
                    "renamePlaceholder" to "नया कस्टम समूह (वैकल्पिक)",
                    "epgNamePlaceholder" to "EPG नाम (वैकल्पिक)",
                    "addXmltv" to "XMLTV जोड़ें",
                    "syncEpgNow" to "अभी EPG सिंक करें",
                    "colName" to "नाम",
                    "colHost" to "होस्ट",
                    "colPrograms" to "कार्यक्रम",
                    "colStatus" to "स्थिति",
                    "colActions" to "कार्रवाई",
                    "probeSelected" to "चयनित जांचें (अधिकतम 25)",
                    "cancelProbe" to "जांच रद्द करें",
                    "selectUnchecked" to "अनजांचे चुनें",
                    "probeHint" to "HTTP पहुंच और विलंबता जांचने के लिए डुप्लिकेट स्ट्रीम चुनें।",
                    "colPick" to "चुनें",
                    "colCluster" to "समूह / क्लस्टर",
                    "colSource" to "स्रोत",
                    "colQuality" to "गुणवत्ता",
                    "colProbeResult" to "जांच परिणाम",
                    "colAction" to "कार्रवाई",
                    "undoLast" to "अंतिम बदलाव पूर्ववत करें",
                    "undoHelp" to "इस LAN सत्र में पिछली चैनल/समूह स्थिति फिर से लागू करता है।",
                    "autoLabel" to "(स्वतः)",
                    "matchingChannels" to "{matching} मिलते चैनल ({shown} दिखाए जा रहे हैं)",
                    "pageInfo" to "पृष्ठ {cur} / {total}",
                    "loadedSummary" to "{channels} चैनल, {groups} समूह लोड किए गए।",
                    "savedPrefix" to "सहेजा गया ",
                    "updatedChannels" to "{count} चैनल अपडेट किए गए।",
                    "savedGroupPrefix" to "समूह सहेजा गया ",
                    "enabledLabel" to "सक्रिय",
                    "pausedLabel" to "रुका हुआ",
                    "pauseBtn" to "रोकें",
                    "enableBtn" to "सक्रिय करें",
                    "removeBtn" to "हटाएँ",
                    "addedEpg" to "EPG जोड़ा गया",
                    "doneLabel" to "पूर्ण",
                    "probeOk" to "ठीक",
                    "probeFail" to "विफल",
                    "notProbed" to "जांचा नहीं",
                    "hideBtn" to "छिपाएँ",
                    "unhideBtn" to "दिखाएँ",
                    "noDups" to "कोई डुप्लिकेट चैनल नहीं मिला।",
                    "hidPrefix" to "छिपाया गया ",
                    "restoredPrefix" to "बहाल किया गया ",
                    "selectProbeFirst" to "पहले अधिकतम 25 चैनल चुनें।",
                    "probingMsg" to "{count} स्ट्रीम जांचे जा रहे हैं (अधिकतम 5 सेकंड)…",
                    "probeDone" to "पूर्ण: {up} / {total} उपलब्ध।",
                    "probeCancelled" to "जांच रद्द।",
                    "nothingToUndo" to "पूर्ववत करने के लिए कुछ नहीं।",
                    "undidPrefix" to "पूर्ववत: ",
                    "editPrefix" to "संपादित ",
                    "groupPrefix" to "समूह ",
                    "reorderLabel" to "समूह क्रम बदलें",
                    "visibilityLabel" to "चैनल दृश्यता",
                    "hideActionPrefix" to "छिपाएँ ",
                    "showActionPrefix" to "दिखाएँ ",
                    "invalidResponse" to "अमान्य सर्वर उत्तर",
                ),
                "ar" to mapOf(
                    "pageTitle" to "محرر القوائم ودليل البرامج LAN في Dialbird",
                    "heading" to "محرر LAN في Dialbird",
                    "subtitle" to "عدّل القنوات والمجموعات ومصادر XMLTV وافحص التكرارات عبر HTTPS.",
                    "pinPlaceholder" to "PIN من 6 أرقام",
                    "loadCatalog" to "تحميل الدليل",
                    "backSetup" to "إعداد المصادر وNAS",
                    "tabChannels" to "القنوات",
                    "tabGroups" to "المجموعات",
                    "tabEpg" to "مصادر EPG",
                    "tabDups" to "التكرارات والفحص",
                    "tabUndo" to "تراجع",
                    "searchPlaceholder" to "ابحث بالاسم أو المجموعة أو TVG ID…",
                    "allSources" to "كل المصادر",
                    "allGroups" to "كل المجموعات",
                    "ungrouped" to "(بدون مجموعة)",
                    "hiddenOnly" to "المخفية فقط",
                    "hideShown" to "إخفاء الظاهر",
                    "showShown" to "إظهار الظاهر",
                    "enterPinPrompt" to "أدخل رمز PIN ثم اضغط تحميل الدليل.",
                    "colChannel" to "القناة",
                    "colCustomTitle" to "الاسم المخصص",
                    "colCustomGroup" to "المجموعة المخصصة",
                    "colCustomTvg" to "معرف TVG المخصص",
                    "colBackup" to "الاحتياط",
                    "colFav" to "مفضلة",
                    "colShow" to "إظهار",
                    "colSave" to "حفظ",
                    "prev" to "السابق",
                    "next" to "التالي",
                    "grpHelp" to "بدّل الظهور أو غيّر ترتيب المجموعات أو أعد تسمية المجموعة المخصصة لقنواتها.",
                    "colGroupKey" to "المجموعة",
                    "colChannels" to "القنوات",
                    "colRenameTo" to "تغيير اسم المجموعة إلى",
                    "colVisible" to "مرئية",
                    "colOrder" to "الترتيب",
                    "renamePlaceholder" to "مجموعة مخصصة جديدة (اختياري)",
                    "epgNamePlaceholder" to "اسم EPG (اختياري)",
                    "addXmltv" to "إضافة XMLTV",
                    "syncEpgNow" to "مزامنة EPG الآن",
                    "colName" to "الاسم",
                    "colHost" to "المضيف",
                    "colPrograms" to "البرامج",
                    "colStatus" to "الحالة",
                    "colActions" to "إجراءات",
                    "probeSelected" to "فحص المحدد (حد 25)",
                    "cancelProbe" to "إلغاء الفحص",
                    "selectUnchecked" to "تحديد غير المفحوص",
                    "probeHint" to "اختر القنوات المكررة لفحص الاتصال وزمن الاستجابة.",
                    "colPick" to "تحديد",
                    "colCluster" to "المجموعة / العنقود",
                    "colSource" to "المصدر",
                    "colQuality" to "الجودة",
                    "colProbeResult" to "نتيجة الفحص",
                    "colAction" to "إجراء",
                    "undoLast" to "تراجع عن آخر تعديل",
                    "undoHelp" to "يعيد تطبيق الحالة السابقة للقنوات أو المجموعات في جلسة LAN.",
                    "autoLabel" to "(تلقائي)",
                    "matchingChannels" to "{matching} قناة مطابقة (يُعرض {shown})",
                    "pageInfo" to "صفحة {cur} / {total}",
                    "loadedSummary" to "تم تحميل {channels} قناة و{groups} مجموعة.",
                    "savedPrefix" to "تم حفظ ",
                    "updatedChannels" to "تم تحديث {count} قناة.",
                    "savedGroupPrefix" to "تم حفظ المجموعة ",
                    "enabledLabel" to "مفعّل",
                    "pausedLabel" to "متوقف مؤقتًا",
                    "pauseBtn" to "إيقاف مؤقت",
                    "enableBtn" to "تفعيل",
                    "removeBtn" to "إزالة",
                    "addedEpg" to "تمت إضافة EPG",
                    "doneLabel" to "تم",
                    "probeOk" to "نجح",
                    "probeFail" to "فشل",
                    "notProbed" to "غير مفحوص",
                    "hideBtn" to "إخفاء",
                    "unhideBtn" to "إظهار",
                    "noDups" to "لم يتم العثور على قنوات مكررة.",
                    "hidPrefix" to "تم إخفاء ",
                    "restoredPrefix" to "تمت استعادة ",
                    "selectProbeFirst" to "اختر ما يصل إلى 25 قناة أولًا.",
                    "probingMsg" to "جارٍ فحص {count} بث (مهلة 5 ثوانٍ)…",
                    "probeDone" to "تم: {up} / {total} متاح.",
                    "probeCancelled" to "تم إلغاء الفحص.",
                    "nothingToUndo" to "لا يوجد ما يمكن التراجع عنه.",
                    "undidPrefix" to "تم التراجع: ",
                    "editPrefix" to "تعديل ",
                    "groupPrefix" to "مجموعة ",
                    "reorderLabel" to "إعادة ترتيب المجموعات",
                    "visibilityLabel" to "ظهور القناة",
                    "hideActionPrefix" to "إخفاء ",
                    "showActionPrefix" to "إظهار ",
                    "invalidResponse" to "استجابة غير صالحة من الخادم",
                ),
                "pt-BR" to mapOf(
                    "pageTitle" to "Editor LAN de Listas e EPG do Dialbird",
                    "heading" to "Editor LAN do Dialbird",
                    "subtitle" to "Edite canais, grupos, fontes XMLTV EPG e teste duplicados por HTTPS.",
                    "pinPlaceholder" to "PIN de 6 dígitos",
                    "loadCatalog" to "Carregar catálogo",
                    "backSetup" to "Configurar fontes e NAS",
                    "tabChannels" to "Canais",
                    "tabGroups" to "Grupos",
                    "tabEpg" to "Fontes EPG",
                    "tabDups" to "Duplicados e Teste",
                    "tabUndo" to "Desfazer",
                    "searchPlaceholder" to "Buscar título, grupo, TVG ID…",
                    "allSources" to "Todas as fontes",
                    "allGroups" to "Todos os grupos",
                    "ungrouped" to "(Sem grupo)",
                    "hiddenOnly" to "Apenas ocultos",
                    "hideShown" to "Ocultar exibidos",
                    "showShown" to "Mostrar exibidos",
                    "enterPinPrompt" to "Informe o PIN e clique em Carregar catálogo.",
                    "colChannel" to "Canal",
                    "colCustomTitle" to "Título personalizado",
                    "colCustomGroup" to "Grupo personalizado",
                    "colCustomTvg" to "TVG ID personalizado",
                    "colBackup" to "Backup",
                    "colFav" to "Fav",
                    "colShow" to "Exibir",
                    "colSave" to "Salvar",
                    "prev" to "Anterior",
                    "next" to "Próxima",
                    "grpHelp" to "Altere a visibilidade, a ordem ou renomeie o grupo personalizado dos canais.",
                    "colGroupKey" to "Grupo",
                    "colChannels" to "Canais",
                    "colRenameTo" to "Renomear canais para",
                    "colVisible" to "Visível",
                    "colOrder" to "Ordem",
                    "renamePlaceholder" to "Novo grupo personalizado (opcional)",
                    "epgNamePlaceholder" to "Nome EPG (opcional)",
                    "addXmltv" to "Adicionar XMLTV",
                    "syncEpgNow" to "Sincronizar EPG",
                    "colName" to "Nome",
                    "colHost" to "Host",
                    "colPrograms" to "Programas",
                    "colStatus" to "Status",
                    "colActions" to "Ações",
                    "probeSelected" to "Testar selecionados (máx. 25)",
                    "cancelProbe" to "Cancelar teste",
                    "selectUnchecked" to "Selecionar não testados",
                    "probeHint" to "Selecione streams duplicados para verificar disponibilidade HTTP e latência.",
                    "colPick" to "Marcar",
                    "colCluster" to "Grupo / Cluster",
                    "colSource" to "Fonte",
                    "colQuality" to "Qualidade",
                    "colProbeResult" to "Resultado",
                    "colAction" to "Ação",
                    "undoLast" to "Desfazer última alteração",
                    "undoHelp" to "Reaplica o estado anterior de canais/grupos nesta sessão LAN.",
                    "autoLabel" to "(Automático)",
                    "matchingChannels" to "{matching} canais correspondentes (exibindo {shown})",
                    "pageInfo" to "Página {cur} / {total}",
                    "loadedSummary" to "Carregados {channels} canais e {groups} grupos.",
                    "savedPrefix" to "Salvo ",
                    "updatedChannels" to "{count} canais atualizados.",
                    "savedGroupPrefix" to "Grupo salvo ",
                    "enabledLabel" to "Ativo",
                    "pausedLabel" to "Pausado",
                    "pauseBtn" to "Pausar",
                    "enableBtn" to "Ativar",
                    "removeBtn" to "Remover",
                    "addedEpg" to "EPG adicionado",
                    "doneLabel" to "Concluído",
                    "probeOk" to "OK",
                    "probeFail" to "FALHA",
                    "notProbed" to "Não testado",
                    "hideBtn" to "Ocultar",
                    "unhideBtn" to "Mostrar",
                    "noDups" to "Nenhum grupo duplicado encontrado.",
                    "hidPrefix" to "Ocultado ",
                    "restoredPrefix" to "Restaurado ",
                    "selectProbeFirst" to "Selecione até 25 canais primeiro.",
                    "probingMsg" to "Testando {count} streams (limite de 5s)…",
                    "probeDone" to "Concluído: {up} / {total} acessíveis.",
                    "probeCancelled" to "Teste cancelado.",
                    "nothingToUndo" to "Nada para desfazer.",
                    "undidPrefix" to "Desfeito: ",
                    "editPrefix" to "Editar ",
                    "groupPrefix" to "Grupo ",
                    "reorderLabel" to "Reordenar grupos",
                    "visibilityLabel" to "Visibilidade do canal",
                    "hideActionPrefix" to "Ocultar ",
                    "showActionPrefix" to "Mostrar ",
                    "invalidResponse" to "Resposta inválida do servidor",
                ),
                "fr" to mapOf(
                    "pageTitle" to "Éditeur LAN de listes et d'EPG Dialbird",
                    "heading" to "Éditeur LAN Dialbird",
                    "subtitle" to "Modifiez chaînes, groupes et sources XMLTV et testez les doublons via HTTPS.",
                    "pinPlaceholder" to "PIN à 6 chiffres",
                    "loadCatalog" to "Charger le catalogue",
                    "backSetup" to "Sources et NAS",
                    "tabChannels" to "Chaînes",
                    "tabGroups" to "Groupes",
                    "tabEpg" to "Sources EPG",
                    "tabDups" to "Doublons et test",
                    "tabUndo" to "Annuler",
                    "searchPlaceholder" to "Rechercher titre, groupe, TVG ID…",
                    "allSources" to "Toutes les sources",
                    "allGroups" to "Tous les groupes",
                    "ungrouped" to "(Sans groupe)",
                    "hiddenOnly" to "Masquées uniquement",
                    "hideShown" to "Masquer la sélection",
                    "showShown" to "Afficher la sélection",
                    "enterPinPrompt" to "Saisissez le PIN et cliquez sur Charger le catalogue.",
                    "colChannel" to "Chaîne",
                    "colCustomTitle" to "Titre personnalisé",
                    "colCustomGroup" to "Groupe personnalisé",
                    "colCustomTvg" to "TVG ID personnalisé",
                    "colBackup" to "Secours",
                    "colFav" to "Fav",
                    "colShow" to "Afficher",
                    "colSave" to "Enregistrer",
                    "prev" to "Préc.",
                    "next" to "Suiv.",
                    "grpHelp" to "Modifiez la visibilité, l'ordre ou renommez le groupe personnalisé des chaînes.",
                    "colGroupKey" to "Groupe",
                    "colChannels" to "Chaînes",
                    "colRenameTo" to "Renommer les chaînes vers",
                    "colVisible" to "Visible",
                    "colOrder" to "Ordre",
                    "renamePlaceholder" to "Nouveau groupe personnalisé (facultatif)",
                    "epgNamePlaceholder" to "Nom EPG (facultatif)",
                    "addXmltv" to "Ajouter XMLTV",
                    "syncEpgNow" to "Synchroniser EPG",
                    "colName" to "Nom",
                    "colHost" to "Hôte",
                    "colPrograms" to "Programmes",
                    "colStatus" to "État",
                    "colActions" to "Actions",
                    "probeSelected" to "Tester sélection (max 25)",
                    "cancelProbe" to "Annuler le test",
                    "selectUnchecked" to "Sélectionner non testés",
                    "probeHint" to "Sélectionnez les flux en double pour vérifier l'accessibilité HTTP et la latence.",
                    "colPick" to "Choix",
                    "colCluster" to "Groupe / Grappe",
                    "colSource" to "Source",
                    "colQuality" to "Qualité",
                    "colProbeResult" to "Résultat",
                    "colAction" to "Action",
                    "undoLast" to "Annuler la dernière modification",
                    "undoHelp" to "Réapplique l'état précédent des chaînes/groupes sur cette session LAN.",
                    "autoLabel" to "(Auto)",
                    "matchingChannels" to "{matching} chaînes correspondantes ({shown} affichées)",
                    "pageInfo" to "Page {cur} / {total}",
                    "loadedSummary" to "{channels} chaînes et {groups} groupes chargés.",
                    "savedPrefix" to "Enregistré : ",
                    "updatedChannels" to "{count} chaînes mises à jour.",
                    "savedGroupPrefix" to "Groupe enregistré : ",
                    "enabledLabel" to "Activé",
                    "pausedLabel" to "En pause",
                    "pauseBtn" to "Mettre en pause",
                    "enableBtn" to "Activer",
                    "removeBtn" to "Supprimer",
                    "addedEpg" to "EPG ajouté",
                    "doneLabel" to "Terminé",
                    "probeOk" to "OK",
                    "probeFail" to "ÉCHEC",
                    "notProbed" to "Non testé",
                    "hideBtn" to "Masquer",
                    "unhideBtn" to "Afficher",
                    "noDups" to "Aucun groupe de chaînes en double détecté.",
                    "hidPrefix" to "Masqué : ",
                    "restoredPrefix" to "Rétabli : ",
                    "selectProbeFirst" to "Sélectionnez jusqu'à 25 chaînes d'abord.",
                    "probingMsg" to "Test de {count} flux (délai max 5 s)…",
                    "probeDone" to "Terminé : {up} / {total} accessibles.",
                    "probeCancelled" to "Test annulé.",
                    "nothingToUndo" to "Rien à annuler.",
                    "undidPrefix" to "Annulé : ",
                    "editPrefix" to "Modifier ",
                    "groupPrefix" to "Groupe ",
                    "reorderLabel" to "Réorganiser groupes",
                    "visibilityLabel" to "Visibilité chaîne",
                    "hideActionPrefix" to "Masquer ",
                    "showActionPrefix" to "Afficher ",
                    "invalidResponse" to "Réponse serveur invalide",
                ),
            )
        }

        private fun escapeInlineJsonString(raw: String): String {
            val sb = StringBuilder(raw.length + 16)
            sb.append('"')
            for (ch in raw) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    '<' -> sb.append("\\u003c")
                    '>' -> sb.append("\\u003e")
                    '&' -> sb.append("\\u0026")
                    '\u2028' -> sb.append("\\u2028")
                    '\u2029' -> sb.append("\\u2029")
                    else -> if (ch < ' ') {
                        sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }

        internal fun localizeEditorHtml(rawHtml: String, langTag: String): String {
            val lang = normalizeLanguageTag(langTag) ?: "en"
            val dir = if (lang == "ar") "rtl" else "ltr"
            val dict = EDITOR_I18N_BY_LANG[lang].orEmpty()
            val entriesJson = dict.entries.joinToString(",", prefix = "{", postfix = "}") { (k, v) ->
                "${escapeInlineJsonString(k)}:${escapeInlineJsonString(v)}"
            }
            val inject = "<script>window.__DIALBIRD_LANG__=${escapeInlineJsonString(lang)};window.__DIALBIRD_I18N__=$entriesJson;</script>"
            return rawHtml
                .replaceFirst("<html lang=\"en\" dir=\"ltr\">", "<html lang=\"$lang\" dir=\"$dir\">")
                .replaceFirst("<html lang=\"en\">", "<html lang=\"$lang\" dir=\"$dir\">")
                .replace("<!--DIALBIRD_I18N-->", inject)
        }

        /**
         * Pure mapping of a phone-form submission (POST /api/source) to a new source entity + secrets.
         * Field lengths are validated separately by [validateSubmissionFieldLengths]. Every rejection is
         * an HTTP 400 with the localized [SourceSubmissionBuild.Rejected.error].
         */
        fun buildSourceFromSubmission(
            sub: WebSourceSubmission,
            lang: String,
            zone: java.time.ZoneId,
            newSourceId: () -> String = { "src_" + UUID.randomUUID().toString().replace("-", "").take(10) },
        ): SourceSubmissionBuild {
            val strings = stringsFor(lang)
            fun reject(msg: String) = SourceSubmissionBuild.Rejected(msg)
            val sType = when (sub.preset.trim().lowercase(Locale.US)) {
                "xtream" -> SourceType.XTREAM
                "m3u" -> SourceType.M3U_PLAYLIST
                "stalker" -> SourceType.STALKER
                "hdhomerun" -> SourceType.HDHOMERUN
                "dispatcharr" -> SourceType.DISPATCHARR
                else -> return reject(strings.errUnsupportedType)
            }
            val isDispatcharr = sType == SourceType.DISPATCHARR
            // HDHomeRun accepts host[:port][/path] (e.g. a Dispatcharr HDHR emulation at 192.168.1.50:9191/hdhr).
            val hdhrCleanBase = com.dialbird.app.data.ingest.HdHomeRunClient.normalizeBase(sub.hdhomerunHost)
            val dispatcharrInput = if (isDispatcharr) {
                com.dialbird.app.data.ingest.DispatcharrUrls.normalizeBaseUrl(sub.dispatcharrUrl)
            } else {
                null
            }
            val primaryUrl = when (sType) {
                SourceType.XTREAM -> StreamUrlResolver.normalizeXtreamBaseUrl(sub.xtreamBaseUrl)
                SourceType.M3U_PLAYLIST -> sub.playlistUrl.trim()
                SourceType.STALKER -> sub.portalUrl.trim()
                SourceType.HDHOMERUN -> if (hdhrCleanBase.isNotEmpty()) "http://$hdhrCleanBase" else ""
                SourceType.DISPATCHARR -> dispatcharrInput?.baseUrl.orEmpty()
            }
            if (isDispatcharr && primaryUrl.isEmpty()) return reject(strings.errDispatcharrUrl)
            if (sType == SourceType.HDHOMERUN &&
                (hdhrCleanBase.isEmpty() || !com.dialbird.app.data.ingest.HdHomeRunClient.isValidLanBase(hdhrCleanBase))
            ) {
                return reject(strings.errUnsafeUrl)
            }
            if (sType == SourceType.STALKER && (runCatching { com.dialbird.app.data.ingest.StalkerPortal.endpoints(primaryUrl) }.isFailure ||
                    !com.dialbird.app.data.ingest.StalkerPortal.validMac(sub.portalMac.trim()) ||
                    sub.portalUser.isBlank() != sub.portalPassword.isBlank())
            ) {
                return reject(strings.errInvalidStalker)
            }
            val hasCredentials = sType == SourceType.XTREAM || sub.exportHeaderValue.isNotBlank()
            if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(
                    primaryUrl,
                    requireInitializedSecrets = !isDispatcharr && sType != SourceType.HDHOMERUN,
                    hasPrivateHeaders = hasCredentials,
                )
            ) {
                return reject(if (isDispatcharr) strings.errDispatcharrUrl else strings.errUnsafeUrl)
            }
            if (sType == SourceType.XTREAM && (sub.xtreamUsername.isBlank() || sub.xtreamPassword.isBlank())) {
                return reject(strings.errXtreamCredsRequired)
            }
            val dispatcharrUser = sub.xtreamUsername.trim().takeIf { isDispatcharr }.orEmpty()
            val dispatcharrPass = sub.xtreamPassword.takeIf { isDispatcharr && it.isNotBlank() }.orEmpty()
            if (isDispatcharr) {
                if (dispatcharrUser.isEmpty() != dispatcharrPass.isEmpty()) return reject(strings.errDispatcharrCredsPair)
                // Strict-HTTPS mode never lets Dispatcharr XC credentials travel over cleartext http.
                if (dispatcharrUser.isNotEmpty() && StreamUrlResolver.isStrictHttpsCredentialsEnabled() &&
                    !primaryUrl.startsWith("https://", ignoreCase = true)
                ) {
                    return reject(strings.errHttpsRequired)
                }
            }
            val cleanBackupUrl = StreamUrlResolver.normalizeXtreamBaseUrl(sub.xtreamBackupBaseUrl).takeIf { sType == SourceType.XTREAM }.orEmpty()
            if (sType == SourceType.XTREAM && cleanBackupUrl.isNotEmpty() && !StreamUrlResolver.isSafePlaybackOrProviderTransport(cleanBackupUrl, hasPrivateHeaders = true)) {
                return reject(strings.errUnsafeBackupUrl)
            }
            // Dispatcharr's guide URL is always derived from its base URL; any submitted epgUrl is ignored.
            if (!isDispatcharr && sub.epgUrl.isNotBlank() && !StreamUrlResolver.isSafePlaybackOrProviderTransport(sub.epgUrl, hasPrivateHeaders = sub.exportHeaderValue.isNotBlank())) {
                return reject(strings.errUnsafeEpgUrl)
            }
            if (sType == SourceType.STALKER && !StreamUrlResolver.isCredentialSafeTransport(primaryUrl, true)) {
                return reject(strings.errHttpsRequired)
            }
            val headerName = sub.exportHeaderName.trim().takeIf { !isDispatcharr }.orEmpty()
            if (headerName.isNotEmpty() && !StreamUrlResolver.isValidCustomHeaderName(headerName)) {
                return reject(strings.errInvalidHeaderName)
            }
            val manualExpiryDateTrimmed = sub.manualExpiryDate.trim()
            val parsedManualExpiryEpochSec = if (manualExpiryDateTrimmed.isEmpty()) {
                null
            } else {
                SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec(manualExpiryDateTrimmed, zone.toKotlinTimeZone())
                    ?: return reject(strings.errInvalidExpiryDate)
            }

            val requestedConnections = sub.maxConnections.coerceIn(1, ProviderQuota.DEVICE_LIMIT)
            val configuredConnections = requestedConnections.takeUnless { isDispatcharr && sub.autoConnections }
            val cMode = if (isDispatcharr) ClassificationMode.CURATED_PASSTHROUGH else ClassificationMode.fromString(sub.classificationMode)
            val entity = PlaylistSourceEntity(
                id = newSourceId(),
                name = sub.name.trim().ifBlank {
                    when (sType) {
                        SourceType.XTREAM -> strings.optXtream
                        SourceType.STALKER -> strings.optStalker
                        SourceType.M3U_PLAYLIST -> strings.optM3u
                        SourceType.HDHOMERUN -> strings.optHdhr
                        SourceType.DISPATCHARR -> strings.optDispatcharr
                    }
                },
                sourceType = sType.name,
                classificationMode = cMode.name,
                priority = if (cMode == ClassificationMode.CURATED_PASSTHROUGH) 0 else 10,
                maxConnections = when {
                    sType == SourceType.XTREAM -> 1
                    isDispatcharr -> DispatcharrConnectionBudget.effective(configuredConnections)
                    else -> requestedConnections
                },
                includeUnmatchedGroups = isDispatcharr || sub.includeUnmatchedGroups || cMode == ClassificationMode.CURATED_PASSTHROUGH,
                includeSportsReplayVod = !isDispatcharr && sub.includeSportsReplayVod,
                userAgent = StreamUrlResolver.sanitizeHeaderValue(sub.userAgent),
                enabled = true,
                manualExpiryEpochSec = parsedManualExpiryEpochSec,
            )
            val secrets = SourceSecrets(
                configuredMaxConnections = configuredConnections,
                portalUrl = primaryUrl.takeIf { sType == SourceType.STALKER }.orEmpty(),
                portalMac = sub.portalMac.trim().takeIf { sType == SourceType.STALKER }.orEmpty(),
                portalUser = sub.portalUser.trim().takeIf { sType == SourceType.STALKER }.orEmpty(),
                portalPassword = sub.portalPassword.takeIf { sType == SourceType.STALKER }.orEmpty(),
                playlistUrl = primaryUrl.takeIf { sType == SourceType.M3U_PLAYLIST }.orEmpty(),
                epgUrl = if (isDispatcharr) "" else sub.epgUrl.trim(),
                xtreamBaseUrl = primaryUrl.takeIf { sType == SourceType.XTREAM }.orEmpty(),
                xtreamBackupBaseUrl = cleanBackupUrl,
                xtreamUsername = when (sType) {
                    SourceType.XTREAM -> sub.xtreamUsername.trim()
                    SourceType.DISPATCHARR -> dispatcharrUser
                    else -> ""
                },
                xtreamPassword = when (sType) {
                    SourceType.XTREAM -> sub.xtreamPassword
                    SourceType.DISPATCHARR -> dispatcharrPass
                    else -> ""
                },
                exportHeaderName = headerName.takeIf { sType == SourceType.M3U_PLAYLIST }.orEmpty(),
                exportHeaderValue = StreamUrlResolver.sanitizeHeaderValue(sub.exportHeaderValue).takeIf { sType == SourceType.M3U_PLAYLIST }.orEmpty(),
                hdhomerunHost = hdhrCleanBase.takeIf { sType == SourceType.HDHOMERUN }.orEmpty(),
                dispatcharrUrl = primaryUrl.takeIf { isDispatcharr }.orEmpty(),
                dispatcharrProfile = if (isDispatcharr) {
                    sub.dispatcharrProfile.filterNot { it.isISOControl() }.trim()
                        .ifBlank { dispatcharrInput?.profileFromPath.orEmpty() }
                } else {
                    ""
                },
            )
            return SourceSubmissionBuild.Ok(entity, secrets)
        }

        internal fun isEligibleUlaIpv6(addr: InetAddress): Boolean {
            if (addr !is Inet6Address) return false
            if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isMulticastAddress || addr.isAnyLocalAddress) {
                return false
            }
            val bytes = addr.address
            if (bytes.size != 16 || (bytes[0].toInt() and 0xFE) != 0xFC) return false
            return !StreamUrlResolver.isBlockedSpecialAddress(addr)
        }

        fun canonicalizeLanIp(addr: InetAddress): String {
            val raw = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
            if (raw.isEmpty()) return ""
            if (':' !in raw) return raw
            return runCatching {
                okhttp3.HttpUrl.Builder()
                    .scheme("https")
                    .host(raw)
                    .port(DEFAULT_PORT)
                    .build()
                    .host
            }.getOrDefault(raw)
        }

        fun resolveLocalLanIp(initialUlaFallback: String? = null): String {
            var ulaFallback: String? = initialUlaFallback
            runCatching {
                val blockedPrefixes = listOf("tun", "tap", "wg", "ppp", "rmnet", "ccmni", "v4-", "utun", "ipsec")
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    val nameLow = iface.name.orEmpty().lowercase(Locale.US)
                    if (!iface.isUp || iface.isLoopback || iface.isPointToPoint || blockedPrefixes.any { nameLow.startsWith(it) }) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                            val v4 = canonicalizeLanIp(addr)
                            if (v4.isNotBlank()) return v4
                        } else if (ulaFallback == null && isEligibleUlaIpv6(addr)) {
                            ulaFallback = canonicalizeLanIp(addr).takeIf { it.isNotBlank() }
                        }
                    }
                }
            }
            return ulaFallback ?: "127.0.0.1"
        }

        fun generateQrMatrix(content: String, sizePx: Int = 360): QrMatrix? {
            return runCatching {
                val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
                val bits = BooleanArray(sizePx * sizePx)
                for (y in 0 until sizePx) {
                    val rowOffset = y * sizePx
                    for (x in 0 until sizePx) {
                        bits[rowOffset + x] = matrix.get(x, y)
                    }
                }
                QrMatrix(width = sizePx, height = sizePx, bits = bits)
            }.getOrNull()
        }

    }
}
