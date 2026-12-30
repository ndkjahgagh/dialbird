package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.forgetCachedCompanionServerIdentity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

@Serializable
data class CompanionPairRequest(
    val label: String = "Companion Device",
    val pairSecret: String = "",
)

@Serializable
data class CompanionPairResponse(
    val ok: Boolean,
    val clientId: String,
    val bearerToken: String,
    val serverFingerprint: String,
)

@Serializable
data class CompanionWindowTrimDto(
    val recordingId: String,
    val startMs: Long,
    val endMs: Long,
    val trimStart: Boolean = false,
    val trimEnd: Boolean = false,
    val prePaddingMinutes: Int = 0,
    val postPaddingMinutes: Int = 0,
)

@Serializable
data class CompanionScheduleRequest(
    val id: String? = null,
    val channelId: String,
    val sourceId: String,
    val channelTitle: String = "",
    val groupKey: String = "",
    val feedKey: String = "",
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val prePaddingMinutes: Int = 0,
    val postPaddingMinutes: Int = 0,
    val applyPadding: Boolean = false,
    val trims: List<CompanionWindowTrimDto> = emptyList(),
    val originDevice: String = "LAN Companion",
    val tvgId: String = "",
    val streamUrl: String? = null,
    val userAgent: String? = null,
    /** Guide rating of the recorded window; blank from clients that do not send it. */
    val contentRating: String = "",
)

@Serializable
data class CompanionSegmentDto(
    val segmentId: String,
    val partIndex: Int,
    val storage: String,
    val availability: String,
    val fileName: String = "",
    val sizeBytes: Long = 0L,
)

@Serializable
data class CompanionRecordingDto(
    val id: String,
    val channelId: String,
    val sourceId: String,
    val channelTitle: String,
    val groupKey: String = "",
    val feedKey: String = "",
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val prePaddingMinutes: Int = 0,
    val postPaddingMinutes: Int = 0,
    val status: String,
    val detail: String,
    val smbRelativePath: String? = null,
    val localBytes: Long = 0L,
    val streamReady: Boolean = false,
    val appliedTrims: List<CompanionRecordingDto> = emptyList(),
    /** D-45: [com.dialbird.app.recording.RecordingDetailCodes] value; clients localize it when [detail] is blank. */
    val detailCode: String? = null,
    /** H14 / M10: multi-part count, failover count, and serialized SCTE-35 ad markers for Apple clients. */
    val failoverCount: Int = 0,
    val partCount: Int = 1,
    val adMarkersJson: String? = null,
    val contentRating: String = "",
    /** D04: Immutable segment descriptors preserving segment IDs and indexes across NAS outages. */
    val segments: List<CompanionSegmentDto> = emptyList(),
    /** D04: Deterministic manifest revision covering segment order and availability state. */
    val manifestRevision: String = "",
)

@Serializable
data class CompanionStatusDto(
    val ok: Boolean,
    val app: String = "DialbirdDvrAgent",
    val packaged: Boolean,
    val activeCount: Int,
    val scheduledCount: Int,
    val serverFingerprint: String,
    val atomicScheduleTrims: Boolean,
)

@Serializable
internal data class CompanionProbeDto(
    val ok: Boolean = true,
    val app: String = "DialbirdDvrAgent",
    val fingerprint: String,
)

@Serializable
internal data class CompanionErrorDto(
    val ok: Boolean = false,
    /** English text for logs and older clients. */
    val error: String,
    /** D-45: machine-readable reason ([com.dialbird.app.vm.core.DvrScheduleErrorReason] name) that clients localize instead of [error]. */
    val code: String? = null,
)

@Serializable
internal data class CompanionActionDto(
    val ok: Boolean = true,
    val id: String,
)

/**
 * TLS/mTLS REST API server hosted inside `dialbird-dvr-agent.exe --daemon` so paired LAN
 * clients (iPhone / iPad / Apple TV) can inspect status, schedule/list/cancel/delete
 * DVR recordings, and stream recorded parts (local disk or SMB NAS) while the desktop UI is closed.
 *
 * Modularized into:
 * - [CompanionHttpCodec]: HTTP/1.1 framing, read deadlines, range & JSON serialization.
 * - [CompanionAuthLimiter]: single-pass bearer/mTLS verification & bounded pair rate limiter.
 * - [CompanionScheduleHandler]: transactional DVR schedule/trim/cancel/delete & `VP0-03` fallback policy.
 * - [CompanionStreamHandler]: local disk, HLS playlist rewriting, and SMB NAS range streaming.
 */
class LanDvrCompanionServer(
    private val paths: WindowsPlatformPaths,
    private val scheduler: DesktopDvrScheduler = DesktopDvrSchedulers.forCurrentOs(paths),
    private val bindAddress: InetAddress = InetAddress.getByName("0.0.0.0"),
    private val requestedPort: Int = DEFAULT_PORT,
    private val allowLoopback: Boolean = false,
    private val scheduleWindowsTasks: Boolean = true,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val outOfProcessRecordingLauncher: ((String) -> Boolean)? = null,
    private val dueStartGraceMs: Long = DvrSchedulePlanner.DEFAULT_DUE_START_GRACE_MS,
    private val dbOverride: DialbirdDatabase? = null,
    private val smbSizeResultProbe: (SmbDvrConfig, String) -> SmbSizeResult = { cfg, rel ->
        SmbRecordingStorage.recordingSizeResult(cfg, rel)
    },
    private val smbReadSessionOpener: ((SmbDvrConfig, String) -> CompanionSmbReadSession)? = null,
) : Closeable {

    private val desktopPaths = DesktopPlatformPaths.detect(paths.rootDir, osOverride = detectDesktopOs())
    private val prefs = WindowsPreferencesStore(paths)
    private val parental = ParentalControls(
        runCatching { prefs.openParentalStore(paths) }.getOrElse { e ->
            System.err.println(
                "DialbirdDvrAgent: failed to open parental store (${e.javaClass.simpleName}); falling back to fail-closed store.",
            )
            WindowsPreferencesStore.failClosedParentalStore()
        },
    )
    private val creds = DesktopCredentialStore(desktopPaths)
    private val tlsKeyStore = WindowsTlsKeyStore(
        tlsKeysFile = desktopPaths.tlsKeysFile,
        pairedClientsFile = desktopPaths.pairedClientsFile,
    ).registerGlobally()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val workerCounter = AtomicInteger(1)
    private val workerPool = ThreadPoolExecutor(
        16,
        16,
        60L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(64),
        ThreadFactory { r ->
            Thread(r, "dialbird-companion-worker-${workerCounter.getAndIncrement()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    private val streamCounter = AtomicInteger(1)
    // M150: Use SynchronousQueue so up to 8 concurrent streams/probes/seeks run immediately
    // instead of stalling behind 2 core threads while 16 requests sit in a blocking queue.
    private val streamPool = ThreadPoolExecutor(
        8,
        8,
        60L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { r ->
            Thread(r, "dialbird-companion-stream-${streamCounter.getAndIncrement()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class PolicyCacheEntry(
        val activeProfileId: String?,
        val rules: ParentRules,
        val policy: ExternalProfilePolicy,
        val expiresAtNs: Long,
        @Volatile var lastAccessNs: Long,
    )

    private val dbLock = Any()
    private val scheduleLock = Any()
    private val ownsDb: Boolean = dbOverride == null
    @Volatile
    private var sharedDb: DialbirdDatabase? = dbOverride

    private val policyMutex = Mutex()
    @Volatile
    private var cachedPolicy: PolicyCacheEntry? = null

    @Volatile
    private var serverSocket: SSLServerSocket? = null

    @Volatile
    private var acceptJob: Job? = null

    @Volatile
    var port: Int = requestedPort
        private set

    @Volatile
    var fingerprint: String = ""
        private set

    @Volatile
    var compactFingerprint: String = ""
        private set

    @Volatile
    private var servedPublicKey: ByteArray? = null
    private val tlsKeysStamper = AgentConfiguredSecretsRegistrar.CachedVaultFileStamper(desktopPaths.tlsKeysFile)
    private var checkedTlsKeysStamp: AgentConfiguredSecretsRegistrar.FileContentStamp? = null
    private var unreadableTlsKeysStamp: AgentConfiguredSecretsRegistrar.FileContentStamp? = null
    private var unreadableTlsKeysRetryNs = 0L

    internal val authLimiter = CompanionAuthLimiter(
        tlsKeyStore = tlsKeyStore,
        json = json,
        nowMsProvider = nowMsProvider,
        serverFingerprintProvider = { fingerprint },
    )

    /** D04: Unified leading-NAS probe cache shared between schedule/manifest and stream handlers. */
    private val sharedNasLeadCache = java.util.concurrent.ConcurrentHashMap<NasLeadCacheKey, NasLeadCacheEntry>()

    private val streamHandler = CompanionStreamHandler(
        paths = paths,
        prefs = prefs,
        creds = creds,
        json = json,
        allowLoopback = allowLoopback,
        getDatabase = ::getDatabase,
        canAccessRecording = ::canAccessRecording,
        nowMsProvider = nowMsProvider,
        nasLeadCache = sharedNasLeadCache,
        smbSizeResultProbe = smbSizeResultProbe,
        smbReadSessionOpener = smbReadSessionOpener ?: CompanionStreamHandler.defaultSmbReadSessionOpener(),
    )

    private val scheduleHandler = CompanionScheduleHandler(
        paths = paths,
        prefs = prefs,
        creds = creds,
        scheduler = scheduler,
        json = json,
        allowLoopback = allowLoopback,
        scheduleWindowsTasks = scheduleWindowsTasks,
        nowMsProvider = nowMsProvider,
        scheduleLock = scheduleLock,
        getDatabase = ::getDatabase,
        loadPolicy = ::policy,
        canAccessRecording = ::canAccessRecording,
        outOfProcessRecordingLauncher = outOfProcessRecordingLauncher,
        dueStartGraceMs = dueStartGraceMs,
        smbSizeResultProbe = smbSizeResultProbe,
        sharedNasLeadCache = sharedNasLeadCache,
        onRecordingMutated = streamHandler::invalidateNasLeadCache,
    )

    private fun getDatabase(): DialbirdDatabase = synchronized(dbLock) {
        sharedDb ?: DialbirdDatabase.buildJvmDatabase(
            dbFile = paths.databaseFile,
            cacheSizeKb = DialbirdDatabase.DVR_AGENT_CACHE_SIZE_KB,
            mmapSizeBytes = DialbirdDatabase.DVR_AGENT_MMAP_SIZE_BYTES,
        ).also { sharedDb = it }
    }

    fun pairingSecret(): String = authLimiter.pairingSecret()

    internal fun isAuthorized(headers: Map<String, String>, peerCertFp: String?): Boolean =
        authLimiter.isAuthorized(headers, peerCertFp)

    fun start(): Int {
        check(ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
            "DVR module is disabled."
        }
        paths.ensureDirectories()
        tlsKeyStore.registerGlobally()
        pairingSecret()
        val db = getDatabase()
        val activeProfilePref = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID)
        if (activeProfilePref.isNullOrBlank() || activeProfilePref == UserProfileEntity.DEFAULT_ID) {
            runBlocking {
                if (db.userProfileDao().getAll().isEmpty()) {
                    db.userProfileDao().upsert(
                        UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
                    )
                }
            }
        }

        val identityBindAddr = if (bindAddress.isAnyLocalAddress) null else bindAddress
        // The desktop app can have replaced the stored identity since this process last loaded it.
        forgetCachedCompanionServerIdentity()
        checkedTlsKeysStamp = tlsKeysStamp()
        val (privateKey, chain) = PairingTls.loadOrCreateCompanionServerIdentity(bindAddress = identityBindAddr)
        servedPublicKey = chain.first().publicKey.encoded
        fingerprint = PairingTls.certificateFingerprint(chain.first())
        compactFingerprint = PairingTls.certificateFingerprintCompact(chain.first())

        val alias = "dialbird_dvr_companion"
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (keyType == "EC") arrayOf(alias) else null

            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
                getServerAliases(keyType, issuers)?.first()

            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
                getServerAliases(keyType, issuers)?.first()

            override fun getCertificateChain(aliasArg: String?): Array<X509Certificate>? =
                if (aliasArg == alias) chain else null

            override fun getPrivateKey(aliasArg: String?): PrivateKey? =
                if (aliasArg == alias) privateKey else null

            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }

        // Accept any client cert during handshake (mTLS pinning checked per-client against DPAPI paired store).
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chainArg: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chainArg: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val ctx = SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(keyManager), arrayOf<TrustManager>(trustManager), null)
        }
        val socket = (ctx.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            wantClientAuth = true
            soTimeout = 1_500
            bind(InetSocketAddress(bindAddress, requestedPort))
        }
        serverSocket = socket
        port = socket.localPort

        val lastAcceptErrLogNs = AtomicLong(0L)
        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept() as SSLSocket
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    // M158: Keep accepting across transient accept errors while socket remains open.
                    if (!isActive || socket.isClosed) break
                    val nowNs = System.nanoTime()
                    val prevNs = lastAcceptErrLogNs.get()
                    if ((prevNs == 0L || nowNs - prevNs >= ACCEPT_ERR_LOG_INTERVAL_NS) &&
                        lastAcceptErrLogNs.compareAndSet(prevNs, nowNs)
                    ) {
                        System.err.println("LanDvrCompanionServer accept warning: ${t.javaClass.simpleName}")
                    }
                    delay(250L)
                    continue
                }
                val peerAddr = client.inetAddress
                val lanAllowed = SmbRecordingStorage.isAllowedLanInetAddress(peerAddr) ||
                    (allowLoopback && peerAddr.isLoopbackAddress)
                if (!lanAllowed) {
                    runCatching { client.close() }
                    continue
                }
                activeSockets.add(client)
                if (!isActive) {
                    closeClient(client)
                    break
                }
                try {
                    workerPool.execute { handleConnection(client) }
                } catch (_: RejectedExecutionException) {
                    closeClient(client)
                }
            }
        }
        return port
    }

    private fun tlsKeysStamp(): AgentConfiguredSecretsRegistrar.FileContentStamp? =
        tlsKeysStamper.currentStamp()

    /**
     * False once the key store holds another identity than the one served, because pairing was reset. New devices would
     * then pin a certificate that the next start no longer has, so the server must be restarted. Reads the store only
     * when its file has changed, or once a minute while it is unreadable. An unreadable or missing identity counts as
     * current. Call from one thread at a time.
     */
    internal fun isIdentityCurrent(): Boolean {
        val served = servedPublicKey ?: return true
        val stamp = tlsKeysStamp()
        if (stamp == checkedTlsKeysStamp) return true
        if (stamp == unreadableTlsKeysStamp && System.nanoTime() - unreadableTlsKeysRetryNs < 0L) return true
        // The first read can fail on a vault key cached before the reset. That failure drops the cached key.
        val stored = runCatching { storedPublicKey() }.recoverCatching { storedPublicKey() }.getOrElse { e ->
            if (e is VirtualMachineError) throw e
            unreadableTlsKeysStamp = stamp
            unreadableTlsKeysRetryNs = System.nanoTime() + TLS_KEYS_RETRY_NS
            return true
        }
        if (stored != null && !stored.contentEquals(served)) return false
        checkedTlsKeysStamp = stamp
        return true
    }

    private fun storedPublicKey(): ByteArray? {
        val material = tlsKeyStore.load(PairingTls.COMPANION_ALIAS) ?: return null
        material.pkcs8PrivateKey.fill(0)
        val certificate = material.certDerChain.firstOrNull() ?: return null
        return CertificateFactory.getInstance("X.509").generateCertificate(certificate.inputStream()).publicKey.encoded
    }

    private val activeSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val pendingHandshakes = HashMap<InetAddress, Int>()

    private fun closeClient(socket: Socket) {
        activeSockets.remove(socket)
        runCatching { socket.close() }
    }

    private class TrackedResponse(private val output: OutputStream) : OutputStream() {
        @Volatile var writeStartedNs = 0L
        /** Refuses further writes. Closing a TLS socket can wait behind a stalled write, so this stops the data itself. */
        @Volatile var revoked = false
        var started = false
            private set

        private inline fun send(block: () -> Unit) {
            if (revoked) throw java.io.IOException("Companion client is no longer paired")
            started = true
            writeStartedNs = System.nanoTime()
            try { block() } finally { writeStartedNs = 0L }
        }

        override fun write(b: Int) = send { output.write(b) }
        override fun write(bytes: ByteArray, offset: Int, len: Int) = send { output.write(bytes, offset, len) }
        override fun flush() = send { output.flush() }
    }

    private fun handleFailure(failure: Throwable, response: TrackedResponse?) {
        if (failure is VirtualMachineError) throw failure
        if (failure is java.io.IOException || failure is InterruptedException || failure is CancellationException) return
        System.err.println("Companion request failed: ${failure.javaClass.simpleName}")
        if (response != null && !response.started) {
            runCatching { CompanionHttpCodec.writeErrorJson(json, response, 500, "Companion request failed") }
        }
    }

    private fun handleConnection(socket: SSLSocket) {
        var handoffToStreamPool = false
        var response: TrackedResponse? = null
        var watchdog: Job? = null
        try {
            val requestDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_READ_DEADLINE_MS)
            socket.soTimeout = REQUEST_READ_DEADLINE_MS.toInt()
            val peer = socket.inetAddress
            synchronized(pendingHandshakes) {
                val count = pendingHandshakes[peer] ?: 0
                if (count >= 4) return
                pendingHandshakes[peer] = count + 1
            }
            val handshakeTimeout = scope.launch {
                delay(REQUEST_READ_DEADLINE_MS)
                closeClient(socket)
            }
            try {
                socket.startHandshake()
            } finally {
                handshakeTimeout.cancel()
                synchronized(pendingHandshakes) {
                    val count = pendingHandshakes.getValue(peer) - 1
                    if (count == 0) pendingHandshakes.remove(peer) else pendingHandshakes[peer] = count
                }
            }
            val peerCertFingerprint = runCatching {
                val certs = socket.session.peerCertificates
                val x509 = certs.firstOrNull() as? X509Certificate
                x509?.let { PairingTls.certificateFingerprint(it) }
            }.getOrNull()
            val remoteIp = socket.inetAddress?.hostAddress.orEmpty().ifBlank { "unknown" }

            val input = BufferedInputStream(socket.inputStream, 16 * 1024)
            val output = TrackedResponse(socket.outputStream)
            response = output
            val streamAuthorization = AtomicReference<(() -> Boolean)?>(null)
            val writeTimeout = scope.launch {
                while (isActive && !socket.isClosed) {
                    delay(1_000L)
                    val stillAuthorized = streamAuthorization.get()
                    if (stillAuthorized != null && !stillAuthorized()) {
                        output.revoked = true
                        closeClient(socket)
                        break
                    }
                    val start = output.writeStartedNs
                    if (start != 0L && System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(30)) {
                        closeClient(socket)
                        break
                    }
                }
            }
            watchdog = writeTimeout

            val req = when (
                val parsed = CompanionHttpCodec.readHttpRequest(
                    input = input,
                    socket = socket,
                    requestDeadlineNs = requestDeadlineNs,
                    isModuleEnabled = { ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs) },
                    checkAuthorized = { headers -> isAuthorized(headers, peerCertFingerprint) },
                )
            ) {
                is CompanionParseResult.Ok -> parsed.request
                is CompanionParseResult.Error -> {
                    runCatching { CompanionHttpCodec.writeErrorJson(json, output, parsed.statusCode, parsed.message) }
                    return
                }
            }
            socket.soTimeout = 15_000

            // Belt-and-suspenders DVR module gate covering every companion route (`VP2-OPS-06`).
            if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
                CompanionHttpCodec.writeErrorJson(json, output, 403, "DVR module is disabled")
                return
            }

            val pathOnly = req.target.substringBefore('?')
            val queryParams = CompanionHttpCodec.parseQueryParams(req.target.substringAfter('?', ""))
            val isStreamRoute = (req.method == "GET" || req.method == "HEAD") &&
                pathOnly.startsWith("/api/dvr/recordings/") &&
                (pathOnly.endsWith("/stream") || "/stream/" in pathOnly)

            if (isStreamRoute) {
                if (!req.authorized) {
                    CompanionHttpCodec.writeErrorJson(json, output, 401, "Unauthorized companion client")
                    return
                }
                // A stream can run for hours, so end it once its device is no longer paired.
                streamAuthorization.set {
                    runCatching { isAuthorized(req.headers, peerCertFingerprint) }.getOrDefault(false)
                }
                try {
                    streamPool.execute {
                        try {
                            streamHandler.routeStreamRequest(
                                req.method,
                                pathOnly,
                                queryParams,
                                req.headers,
                                output,
                            )
                        } catch (failure: Throwable) {
                            handleFailure(failure, output)
                        } finally {
                            writeTimeout.cancel()
                            closeClient(socket)
                        }
                    }
                    handoffToStreamPool = true
                    return
                } catch (_: RejectedExecutionException) {
                    CompanionHttpCodec.writeErrorJson(json, output, 503, "Too many active companion streams")
                    return
                }
            }

            when {
                req.method == "GET" && pathOnly == "/api/dvr/probe" -> {
                    val probeDto = CompanionProbeDto(ok = true, fingerprint = fingerprint)
                    CompanionHttpCodec.writeJsonResponse(
                        output,
                        200,
                        json.encodeToString(CompanionProbeDto.serializer(), probeDto),
                    )
                }
                req.method == "POST" && pathOnly == "/api/dvr/pair" -> {
                    authLimiter.handlePair(req, remoteIp, peerCertFingerprint, output)
                }
                else -> {
                    // Recheck: pairing may have been reset while the request body was still arriving.
                    if (!req.authorized || (req.body.isNotEmpty() && !isAuthorized(req.headers, peerCertFingerprint))) {
                        CompanionHttpCodec.writeErrorJson(json, output, 401, "Unauthorized companion client")
                        return
                    }
                    routeAuthenticated(req, pathOnly, peerCertFingerprint, output)
                }
            }
        } catch (failure: Throwable) {
            handleFailure(failure, response)
        } finally {
            if (!handoffToStreamPool) {
                watchdog?.cancel()
                closeClient(socket)
            }
        }
    }

    private suspend fun policy(db: DialbirdDatabase): ExternalProfilePolicy {
        val activeProfileId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID)
        val currentRules = parental.rules()
        val nowNs = System.nanoTime()
        val existing = cachedPolicy
        if (existing != null) {
            val expired = nowNs - existing.expiresAtNs >= 0L
            val idleTooLong = nowNs - existing.lastAccessNs >= POLICY_IDLE_CLEAR_NS
            if (!expired && !idleTooLong &&
                existing.activeProfileId == activeProfileId &&
                existing.rules == currentRules
            ) {
                existing.lastAccessNs = nowNs
                return existing.policy
            }
        }
        return policyMutex.withLock {
            val recheck = cachedPolicy
            val recheckNowNs = System.nanoTime()
            if (recheck != null) {
                val expired = recheckNowNs - recheck.expiresAtNs >= 0L
                val idleTooLong = recheckNowNs - recheck.lastAccessNs >= POLICY_IDLE_CLEAR_NS
                if (!expired && !idleTooLong &&
                    recheck.activeProfileId == activeProfileId &&
                    recheck.rules == currentRules
                ) {
                    recheck.lastAccessNs = recheckNowNs
                    return@withLock recheck.policy
                }
                if (idleTooLong) {
                    cachedPolicy = null
                }
            }
            val loaded = ExternalProfilePolicy.load(db, activeProfileId, parental)
            cachedPolicy = PolicyCacheEntry(
                activeProfileId = activeProfileId,
                rules = currentRules,
                policy = loaded,
                expiresAtNs = recheckNowNs + POLICY_CACHE_TTL_NS,
                lastAccessNs = recheckNowNs,
            )
            loaded
        }
    }

    private suspend fun visibleRecordings(db: DialbirdDatabase): List<Recording> {
        val access = policy(db)
        return db.recordingDao().getAll().filter { access.allowsRecording(it) }
    }

    private fun canAccessRecording(db: DialbirdDatabase, rec: Recording, mutate: Boolean, output: OutputStream): Boolean {
        val allowed = runBlocking {
            val access = policy(db)
            (!mutate || !access.mutationRestricted) && access.allowsSingleRecording(rec)
        }
        if (!allowed) CompanionHttpCodec.writeErrorJson(json, output, 403, "Recording access denied")
        return allowed
    }

    private fun routeAuthenticated(
        req: CompanionHttpRequest,
        path: String,
        peerCertFingerprint: String?,
        output: OutputStream,
    ) {
        when {
            (req.method == "POST" && path == "/api/dvr/unpair") ||
                (req.method == "DELETE" && path == "/api/dvr/pair") -> {
                // M02: Allow paired clients (e.g. Apple Unpair) to revoke their own bearer token server-side.
                val revoked = authLimiter.revokeByAuthorization(req.headers, peerCertFingerprint)
                CompanionHttpCodec.writeJsonResponse(
                    output,
                    200,
                    """{"ok":true,"revoked":$revoked}""",
                )
            }
            req.method == "GET" && path == "/api/dvr/status" -> {
                val db = getDatabase()
                val all = runBlocking { visibleRecordings(db) }
                val status = CompanionStatusDto(
                    ok = true,
                    packaged = paths.isPackaged,
                    activeCount = all.count { it.status == Recording.ACTIVE },
                    scheduledCount = all.count { it.status == Recording.SCHEDULED },
                    serverFingerprint = fingerprint,
                    atomicScheduleTrims = true,
                )
                CompanionHttpCodec.writeJsonResponse(
                    output,
                    200,
                    json.encodeToString(CompanionStatusDto.serializer(), status),
                )
            }
            req.method == "GET" && path == "/api/dvr/recordings" -> {
                val db = getDatabase()
                val confirmSchedule = CompanionHttpCodec.parseQueryParams(req.target.substringAfter('?', ""))["confirmSchedule"] == "true"
                val all = if (confirmSchedule) {
                    // A schedule receipt must not observe the provisional rows before the
                    // corresponding OS tasks have been installed or rolled back.
                    synchronized(scheduleLock) { runBlocking { visibleRecordings(db) } }
                } else {
                    runBlocking { visibleRecordings(db) }
                }
                val storageRoots = WindowsRecordingStorage.computeStorageRootPaths(paths, prefs)
                val smbConfig = creds.getSmbDvrConfig()
                val dtos = all.map { rec ->
                    scheduleHandler.toCompanionDto(
                        rec = rec,
                        precomputedRoots = storageRoots,
                        precomputedSmbConfig = smbConfig,
                    )
                }
                CompanionHttpCodec.writeJsonResponse(
                    output,
                    200,
                    json.encodeToString(ListSerializer(CompanionRecordingDto.serializer()), dtos),
                    extraHeaders = if (confirmSchedule) "X-Dialbird-Schedule-Confirmed: true\r\n" else "",
                )
            }
            req.method == "POST" && path == "/api/dvr/recordings/schedule" -> {
                scheduleHandler.handleSchedule(req, output)
            }
            req.method == "POST" && path.startsWith("/api/dvr/recordings/") && path.endsWith("/cancel") -> {
                val id = path.removePrefix("/api/dvr/recordings/").removeSuffix("/cancel").trim('/')
                scheduleHandler.handleCancel(id, output)
            }
            req.method == "DELETE" && path.startsWith("/api/dvr/recordings/") -> {
                val id = path.removePrefix("/api/dvr/recordings/").trim('/')
                val queryParams = CompanionHttpCodec.parseQueryParams(req.target.substringAfter('?', ""))
                val rowOnly = queryParams["rowOnly"]?.equals("true", ignoreCase = true) == true ||
                    queryParams["rowOnly"] == "1"
                scheduleHandler.handleDelete(id, rowOnly, output)
            }
            else -> {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Not found")
            }
        }
    }

    override fun close() {
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        scope.cancel()
        // Weakly-consistent direct iteration avoids Kotlin Collection.toList()'s size==1 race.
        for (socket in activeSockets) {
            closeClient(socket)
        }
        workerPool.shutdownNow()
        streamPool.shutdownNow()
        runCatching { workerPool.awaitTermination(2, TimeUnit.SECONDS) }
        runCatching { streamPool.awaitTermination(2, TimeUnit.SECONDS) }
        cachedPolicy = null
        synchronized(dbLock) {
            if (ownsDb) {
                runCatching { sharedDb?.close() }
            }
            sharedDb = null
        }
    }

    companion object {
        const val DEFAULT_PORT = 44789
        // P56: Cache profile policy for 5 min (cleared after 60s idle) instead of reloading 40k channels every 5s.
        private val POLICY_CACHE_TTL_NS = TimeUnit.MINUTES.toNanos(5L)
        private val POLICY_IDLE_CLEAR_NS = TimeUnit.SECONDS.toNanos(60L)
        private val ACCEPT_ERR_LOG_INTERVAL_NS = TimeUnit.SECONDS.toNanos(30L)
        private val TLS_KEYS_RETRY_NS = TimeUnit.SECONDS.toNanos(60L)
        const val MAX_HEADER_BYTES = CompanionHttpCodec.MAX_HEADER_BYTES
        const val MAX_BODY_BYTES = CompanionHttpCodec.MAX_BODY_BYTES
        const val MAX_PAIR_BODY_BYTES = CompanionHttpCodec.MAX_PAIR_BODY_BYTES
        const val HEADER_READ_DEADLINE_MS = CompanionHttpCodec.HEADER_READ_DEADLINE_MS
        const val REQUEST_READ_DEADLINE_MS = CompanionHttpCodec.REQUEST_READ_DEADLINE_MS
        const val MAX_PAIR_TRACKED_IPS = CompanionAuthLimiter.MAX_PAIR_TRACKED_IPS

        internal val ALLOWED_HLS_MEDIA_EXTENSIONS: Set<String> = CompanionStreamHandler.ALLOWED_HLS_MEDIA_EXTENSIONS

        internal fun mimeTypeForMediaFile(file: File): String =
            CompanionStreamHandler.mimeTypeForMediaFile(file)

        internal fun resolveContainedMediaFile(
            baseDir: File,
            currentDirRel: String,
            rawRelativeUri: String,
        ): Pair<File, String>? =
            CompanionStreamHandler.resolveContainedMediaFile(baseDir, currentDirRel, rawRelativeUri)

        internal fun rewriteLocalHlsPlaylist(
            manifestText: String,
            baseDir: File,
            currentPlaylistDirRel: String,
            recordingId: String,
            partIndex: Int,
            allowLoopback: Boolean = false,
        ): String = CompanionStreamHandler.rewriteLocalHlsPlaylist(
            manifestText = manifestText,
            baseDir = baseDir,
            currentPlaylistDirRel = currentPlaylistDirRel,
            recordingId = recordingId,
            partIndex = partIndex,
            allowLoopback = allowLoopback,
        )

        internal fun parseByteRange(rangeHeader: String?, totalLen: Long): Triple<Long, Long, Boolean>? =
            CompanionHttpCodec.parseByteRange(rangeHeader, totalLen)
    }
}
