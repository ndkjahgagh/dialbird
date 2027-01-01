package com.dialbird.app.data.config

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrConnectionBudget
import com.dialbird.app.recording.ProviderQuota
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.datetime.toKotlinTimeZone
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.BufferedInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import javax.net.ssl.SSLSocket

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class LanOnboardingServerCompanionBase()

/**
 * Ephemeral LAN-only HTTPS server for TV playlist onboarding, backup restore, LAN playlist editor,
 * and TV-to-TV clone export.
 *
 * Delegates HTTP/1.1 framing to [LanHttpFrameParser], brute-force protection to [LanPinAttemptLimiter],
 * UDP discovery to [LanCloneDiscoveryResponder], route execution to [LanRouteDispatcher], and UI
 * rendering/i18n to [LanSetupPageRenderer] + [LanOnboardingI18n].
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
    private val onCloneTransferComplete: (Long) -> Unit = {},
) : LanOnboardingEndpoint {
    private val stateLock = Any()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val rng = SecureRandom()
    // Guard all access with stateLock so stopLocked sees a stable set for this session.
    private val activeClientSockets = mutableSetOf<Socket>()
    private val pinLimiter = LanPinAttemptLimiter()
    private val discoveryResponder = LanCloneDiscoveryResponder()
    private val clockOriginNanos = System.nanoTime()

    private val routeDispatcher = LanRouteDispatcher(
        json = json,
        onAddSource = onAddSource,
        onImportBackupJson = onImportBackupJson,
        onExportBackupJson = onExportBackupJson,
        onImportBackupJsonWithPassphrase = onImportBackupJsonWithPassphrase,
        zoneIdProvider = zoneIdProvider,
        onConfigureJellyfin = onConfigureJellyfin,
        onConfigureSmb = onConfigureSmb,
        editorHandler = editorHandler,
        resolveEditorHtml = ::resolveEditorHtml,
        buildSetupHtml = ::buildSetupHtml,
        verifyPin = { peerKey, supplied, lang -> verifyPinResult(peerKey, supplied, lang, stopOnSessionLockout = false) },
        onSessionBurned = {
            stop(notifyTimeout = false)
            onLockoutStop?.invoke()
        },
        validateFieldLengths = ::validateSubmissionFieldLengths,
    )

    @Volatile
    private var activeDefaultLang: String = normalizeLanguageTag(defaultLangTag) ?: "en"

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    override var certificateFingerprint: String = ""
        private set

    private var sessionGeneration: Long = 0L

    @Volatile
    override var currentGeneration: Long = 0L
        private set

    private var acceptJob: Job? = null
    private var timeoutJob: Job? = null
    private var discoveryJob: Job? = null

    @Volatile
    var cloneExportMode: Boolean = false
        private set

    @Volatile
    var cloneIncludeCredentials: Boolean = false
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

    /** Whether the setup page should link to `/editor` (re-evaluated dynamically so transient asset I/O errors are not sticky). */
    internal fun isEditorAvailable(): Boolean = resolveEditorHtml() != null

    override fun setDefaultLanguage(langTag: String) {
        activeDefaultLang = normalizeLanguageTag(langTag) ?: "en"
    }

    override fun start(
        scope: CoroutineScope,
        port: Int,
        bindHostIp: String?,
        langTag: String?,
        cloneExportMode: Boolean,
        cloneIncludeCredentials: Boolean,
    ): Int = startListener(scope, port, bindHostIp, langTag, cloneExportMode, cloneIncludeCredentials, null)

    override fun startPhoneRemote(
        scope: CoroutineScope,
        bindHostIp: String,
        langTag: String,
        session: LanPhoneSession,
    ): Int = startListener(scope, 0, bindHostIp, langTag, false, false, session)

    private fun startListener(
        scope: CoroutineScope,
        port: Int,
        bindHostIp: String?,
        langTag: String?,
        cloneExportMode: Boolean,
        cloneIncludeCredentials: Boolean,
        phone: LanPhoneSession?,
    ): Int {
        stop(notifyTimeout = false)
        return synchronized(stateLock) {
            this.cloneExportMode = cloneExportMode
            this.cloneIncludeCredentials = cloneExportMode && cloneIncludeCredentials
            if (!langTag.isNullOrBlank()) {
                activeDefaultLang = normalizeLanguageTag(langTag) ?: activeDefaultLang
            }
            val generatedPin = String.format(Locale.US, "%06d", rng.nextInt(1_000_000))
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
            try {
                try {
                    ss.bind(InetSocketAddress(targetAddr, port))
                } catch (_: Exception) {
                    // Retry on an ephemeral port on the SAME LAN interface rather than falling back to loopback.
                    ss.bind(InetSocketAddress(targetAddr, 0))
                }
            } catch (bindErr: Exception) {
                runCatching { ss.close() }
                throw bindErr
            }
            activePin = generatedPin
            certificateFingerprint = fingerprint
            val myGen = ++sessionGeneration
            currentGeneration = myGen
            boundHostIp = ss.inetAddress?.let(::canonicalizeLanIp) ?: canonicalIp
            boundPort = ss.localPort
            serverSocket = ss
            val sessionSemaphore = Semaphore(MAX_CONCURRENT_CLIENTS)
            val sessionSnap = LanRouteDispatcher.SessionSnapshot(
                cloneExportMode = this.cloneExportMode,
                cloneIncludeCredentials = this.cloneIncludeCredentials,
                phone = phone?.let { LanPhoneAccess(it) { isRunning && currentGeneration == myGen } },
                onCloneTransferComplete = { onCloneTransferComplete(myGen) },
            )
            isRunning = true

            acceptJob = scope.launch(Dispatchers.IO) {
                while (isActive && isRunning && currentGeneration == myGen && !ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        if (!isRunning || currentGeneration != myGen || ss.isClosed) break
                        continue
                    }
                    // Reject non-LAN peers IMMEDIATELY before consuming a concurrency slot or starting TLS handshake.
                    if (!LanHttpFrameParser.isAllowedLanAddress(client.inetAddress)) {
                        runCatching { client.close() }
                        continue
                    }
                    if (!sessionSemaphore.tryAcquire()) {
                        runCatching { client.close() }
                        continue
                    }
                    // stop() may have closed the listener after accept() returned.
                    val registered = synchronized(stateLock) {
                        isRunning && currentGeneration == myGen && activeClientSockets.add(client)
                    }
                    if (!registered) {
                        runCatching { client.close() }
                        sessionSemaphore.release()
                        continue
                    }
                    launch(Dispatchers.IO) {
                        try {
                            handleClient(client, sessionSnap)
                        } catch (_: IOException) {
                            // Browsers can close their first handshake while showing the certificate prompt.
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Throwable) {
                            java.util.logging.Logger.getLogger("LanOnboardingServer")
                                .warning("Client request failed (${failure.javaClass.simpleName})")
                        } finally {
                            synchronized(stateLock) { activeClientSockets.remove(client) }
                            runCatching { client.close() }
                            sessionSemaphore.release()
                        }
                    }
                }
            }
            timeoutJob = scope.launch(Dispatchers.IO) {
                if (sessionSnap.phone == null) {
                    delay(SESSION_TIMEOUT_MS)
                } else {
                    while (sessionSnap.phone.isCurrent()) delay(15_000L)
                }
                stopIfGeneration(myGen, notifyTimeout = true)
            }
            if (this.cloneExportMode) {
                val listeningPort = ss.localPort
                discoveryJob = scope.launch(Dispatchers.IO) {
                    discoveryResponder.runLoop(
                        expectedGeneration = myGen,
                        boundPort = listeningPort,
                        listenerAddress = targetAddr,
                        isSessionActive = { gen -> isRunning && currentGeneration == gen && cloneExportMode },
                    )
                }
            }
            ss.localPort
        }
    }

    override fun stopIfGeneration(expectedGen: Long, notifyTimeout: Boolean) {
        val shouldNotify = synchronized(stateLock) {
            if (sessionGeneration != expectedGen) return
            stopLocked(notifyTimeout)
        }
        if (shouldNotify) {
            onTimeoutStop()
        }
    }

    override fun stop(notifyTimeout: Boolean) {
        val shouldNotify = synchronized(stateLock) {
            stopLocked(notifyTimeout)
        }
        // Always invoke callback outside stateLock to prevent lock-order deadlocks on reentrant/UI listeners.
        if (shouldNotify) {
            onTimeoutStop()
        }
    }

    private fun stopLocked(notifyTimeout: Boolean): Boolean {
        val wasRunning = isRunning
        sessionGeneration++
        currentGeneration = sessionGeneration
        isRunning = false
        cloneExportMode = false
        cloneIncludeCredentials = false
        activePin = ""
        certificateFingerprint = ""
        discoveryJob?.cancel()
        discoveryJob = null
        discoveryResponder.close()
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
        return wasRunning && notifyTimeout
    }

    private suspend fun handleClient(
        socket: Socket,
        sessionSnap: LanRouteDispatcher.SessionSnapshot,
    ) {
        socket.use { s ->
            val remote = s.inetAddress
            if (!LanHttpFrameParser.isAllowedLanAddress(remote)) {
                return
            }
            // Enforce an absolute wall-clock deadline on TLS handshakes so slowloris peers sending
            // 1 byte every 5 seconds cannot pin worker slots across the session lifetime.
            s.soTimeout = HANDSHAKE_TIMEOUT_MS
            if (s is SSLSocket) {
                coroutineScope {
                    val watchdog = launch(Dispatchers.IO) {
                        delay(HANDSHAKE_TIMEOUT_MS.toLong())
                        runCatching { s.close() }
                    }
                    try {
                        s.startHandshake()
                    } finally {
                        watchdog.cancel()
                    }
                }
            }

            val deadlineNanos = System.nanoTime() + REQUEST_READ_DEADLINE_MS * 1_000_000L
            s.soTimeout = REQUEST_READ_DEADLINE_MS.toInt()
            val out = s.getOutputStream()
            val input = BufferedInputStream(s.getInputStream(), 8192)
            // Phase 1: read request line + headers only (<= 32 KiB) before route/PIN validation.
            val head = LanHttpFrameParser.readHttpHead(s, input, deadlineNanos) ?: return
            val lang = negotiateLanguage(
                query = head.query,
                acceptLanguage = head.headers["accept-language"],
                fallbackTag = activeDefaultLang,
                headerOverride = head.headers["x-setup-lang"],
            )
            val strings = LanOnboardingI18n.stringsFor(lang)
            if (head.statusErrorCode != 0) {
                LanHttpFrameParser.writeResponse(
                    out,
                    head.statusErrorCode,
                    "application/json",
                    """{"ok":false,"error":${LanHttpFrameParser.jsonEscape(head.statusErrorMessage)}}""",
                )
                return
            }
            if (!isAllowedHostHeader(head.headers["host"], s.localAddress?.hostAddress, s.localPort)) {
                LanHttpFrameParser.writeResponse(
                    out,
                    403,
                    "application/json",
                    """{"ok":false,"error":${LanHttpFrameParser.jsonEscape(strings.errInvalidHost)}}""",
                )
                return
            }
            if (head.method == "POST" && !isAllowedOriginHeader(head.headers["origin"], s.localAddress?.hostAddress, s.localPort)) {
                LanHttpFrameParser.writeResponse(
                    out,
                    403,
                    "application/json",
                    """{"ok":false,"error":${LanHttpFrameParser.jsonEscape(strings.errInvalidHost)}}""",
                )
                return
            }

            val peerKey = lanPinPeerKey(remote)
            routeDispatcher.dispatch(
                socket = s,
                input = input,
                out = out,
                head = head,
                peerKey = peerKey,
                lang = lang,
                deadlineNanos = deadlineNanos,
                session = sessionSnap,
            )
        }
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
        return LanHttpFrameParser.sameHostOrIp(hostPart, expectedHost) ||
            (boundHostIp.isNotEmpty() && LanHttpFrameParser.sameHostOrIp(hostPart, boundHostIp))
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
        return LanHttpFrameParser.sameHostOrIp(originHost, expectedHost) ||
            (boundHostIp.isNotEmpty() && LanHttpFrameParser.sameHostOrIp(originHost, boundHostIp))
    }

    fun validateSubmissionFieldLengths(
        sub: WebSourceSubmission,
        lang: String = activeDefaultLang,
    ): String? {
        val strings = LanOnboardingI18n.stringsFor(lang)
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
        val strings = LanOnboardingI18n.stringsFor(lang)
        var shouldStopSession = false
        val result = synchronized(pinLimiter) {
            // Anchored non-negative monotonic clock: immune to wall-clock jumps and negative System.nanoTime().
            val nowMs = ((System.nanoTime() - clockOriginNanos) / 1_000_000L).coerceAtLeast(0L)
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

    fun buildSetupHtml(langTag: String = activeDefaultLang): String =
        LanSetupPageRenderer.render(
            langTag = langTag,
            editorAvailable = isEditorAvailable(),
            includeJellyfin = onConfigureJellyfin != null,
            includeSmb = onConfigureSmb != null,
        )

    companion object : LanOnboardingServerCompanionBase() {
        const val DEFAULT_PORT = LanOnboardingDefaults.DEFAULT_PORT
        private const val MAX_CONCURRENT_CLIENTS = 8
        private const val SESSION_TIMEOUT_MS = 10 * 60_000L
        private const val HANDSHAKE_TIMEOUT_MS = 6_000
        private const val REQUEST_READ_DEADLINE_MS = LanHttpFrameParser.REQUEST_READ_DEADLINE_MS
        private const val MAX_URL_LENGTH = LanRouteDispatcher.MAX_URL_LENGTH
        private const val MAX_NAME_LENGTH = LanRouteDispatcher.MAX_NAME_LENGTH
        private const val MAX_HEADER_LENGTH = LanRouteDispatcher.MAX_HEADER_LENGTH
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

        internal fun localizeEditorHtml(rawHtml: String, langTag: String): String =
            LanOnboardingI18n.localizeEditorHtml(rawHtml, langTag)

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
            val strings = LanOnboardingI18n.stringsFor(lang)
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
                SourceType.JELLYFIN_LIVE -> return reject(strings.errUnsupportedType)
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
                        SourceType.JELLYFIN_LIVE -> ""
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
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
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
