package com.dialbird.app.windows.agent

import com.dialbird.app.vm.core.DvrScheduleErrorReason
import com.dialbird.app.vm.core.PendingNasManifestRemoval
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.DvrPaddingPolicy
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.windows.PairedCompanionClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.forSource
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDao
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.SmbDeleteResult
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSharedDvrIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
    /** D-45: machine-readable reason ([DvrScheduleErrorReason] name) that clients localize instead of [error]. */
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
 */
class LanDvrCompanionServer(
    private val paths: WindowsPlatformPaths,
    private val scheduler: DesktopDvrScheduler = DesktopDvrSchedulers.forCurrentOs(paths),
    private val bindAddress: InetAddress = InetAddress.getByName("0.0.0.0"),
    private val requestedPort: Int = DEFAULT_PORT,
    private val allowLoopback: Boolean = false,
    private val scheduleWindowsTasks: Boolean = true,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) : Closeable {

    private val desktopPaths = DesktopPlatformPaths.detect(paths.rootDir, osOverride = detectDesktopOs())
    private val prefs = WindowsPreferencesStore(paths)
    private val parental = ParentalControls(prefs.openParentalStore(paths))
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
        4,
        16,
        60L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(64),
        ThreadFactory { r ->
            Thread(r, "dialbird-companion-worker-${workerCounter.getAndIncrement()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val streamCounter = AtomicInteger(1)
    private val streamPool = ThreadPoolExecutor(
        2,
        8,
        60L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        ThreadFactory { r ->
            Thread(r, "dialbird-companion-stream-${streamCounter.getAndIncrement()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val dbLock = Any()
    private val scheduleLock = Any()
    @Volatile
    private var sharedDb: DialbirdDatabase? = null

    private data class PairRateLimitEntry(
        var windowStartMs: Long = 0L,
        var failureCount: Int = 0,
        var lockedUntilMs: Long = 0L,
    )

    private val pairAttemptsByIp = ConcurrentHashMap<String, PairRateLimitEntry>()

    /** recording id + NAS path -> (probe time, leading NAS part); avoids an SMB size probe per range/segment request. */
    private val nasLeadCache = ConcurrentHashMap<String, Pair<Long, String?>>()

    /** D-24: the NAS part that plays before [localFiles] (see [WindowsRecordingStorage.leadingNasPartRelativePath]). */
    private fun leadingNasPart(rec: Recording, localFiles: List<File>): String? {
        val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() }
        if (localFiles.isEmpty() || rel == null) return null
        val key = "${rec.id}|$rel"
        val now = System.currentTimeMillis()
        nasLeadCache[key]?.let { (probedAt, lead) -> if (now - probedAt in 0 until NAS_LEAD_CACHE_MS) return lead }
        val lead = runCatching {
            WindowsRecordingStorage.leadingNasPartRelativePath(rec, localFiles, creds.getSmbDvrConfig())
        }.getOrNull()
        if (nasLeadCache.size > 256) nasLeadCache.clear()
        nasLeadCache[key] = now to lead
        return lead
    }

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

    private fun getDatabase(): DialbirdDatabase = synchronized(dbLock) {
        sharedDb ?: DialbirdDatabase.buildJvmDatabase(paths.databaseFile).also { sharedDb = it }
    }

    fun pairingSecret(): String = tlsKeyStore.getOrCreateCompanionPairingSecret()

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
        val (privateKey, chain) = PairingTls.loadOrCreateCompanionServerIdentity(bindAddress = identityBindAddr)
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

        acceptJob = scope.launch {
            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept() as SSLSocket
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (_: Throwable) {
                    break
                }
                val peerAddr = client.inetAddress
                val lanAllowed = SmbRecordingStorage.isAllowedLanInetAddress(peerAddr) ||
                    (allowLoopback && peerAddr.isLoopbackAddress)
                if (!lanAllowed) {
                    runCatching { client.close() }
                    continue
                }
                try {
                    workerPool.execute {
                        handleConnection(client)
                    }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        }
        return port
    }

    private fun handleConnection(socket: SSLSocket) {
        var handoffToStreamPool = false
        try {
            val requestDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_READ_DEADLINE_MS)
            socket.soTimeout = REQUEST_READ_DEADLINE_MS.toInt()
            runCatching { socket.startHandshake() }.onFailure { return }
            val peerCertFingerprint = runCatching {
                val certs = socket.session.peerCertificates
                val x509 = certs.firstOrNull() as? X509Certificate
                x509?.let { PairingTls.certificateFingerprint(it) }
            }.getOrNull()
            val remoteIp = socket.inetAddress?.hostAddress.orEmpty().ifBlank { "unknown" }

            val input = BufferedInputStream(socket.inputStream, 16 * 1024)
            val output = socket.outputStream

            val req = when (val parsed = readHttpRequest(input, socket, requestDeadlineNs, peerCertFingerprint)) {
                is ParseResult.Ok -> parsed.request
                is ParseResult.Error -> {
                    runCatching { writeErrorJson(output, parsed.statusCode, parsed.message) }
                    return
                }
            }
            socket.soTimeout = 15_000

            val pathOnly = req.target.substringBefore('?')
            val queryParams = parseQueryParams(req.target.substringAfter('?', ""))
            val isStreamRoute = (req.method == "GET" || req.method == "HEAD") &&
                pathOnly.startsWith("/api/dvr/recordings/") &&
                (pathOnly.endsWith("/stream") || "/stream/" in pathOnly)

            if (isStreamRoute) {
                if (!isAuthorized(req.headers, peerCertFingerprint)) {
                    writeErrorJson(output, 401, "Unauthorized companion client")
                    return
                }
                try {
                    streamPool.execute {
                        socket.use { sslStream ->
                            routeStreamRequest(req.method, pathOnly, queryParams, req.headers, sslStream.outputStream)
                        }
                    }
                    handoffToStreamPool = true
                    return
                } catch (_: RejectedExecutionException) {
                    writeErrorJson(output, 503, "Too many active companion streams")
                    return
                }
            }

            when {
                req.method == "GET" && pathOnly == "/api/dvr/probe" -> {
                    val probeDto = CompanionProbeDto(ok = true, fingerprint = fingerprint)
                    writeJsonResponse(output, 200, json.encodeToString(CompanionProbeDto.serializer(), probeDto))
                }
                req.method == "POST" && pathOnly == "/api/dvr/pair" -> {
                    handlePair(req, remoteIp, peerCertFingerprint, output)
                }
                else -> {
                    if (!isAuthorized(req.headers, peerCertFingerprint)) {
                        writeErrorJson(output, 401, "Unauthorized companion client")
                        return
                    }
                    routeAuthenticated(req, pathOnly, output)
                }
            }
        } finally {
            if (!handoffToStreamPool) {
                runCatching { socket.close() }
            }
        }
    }

    internal fun isAuthorized(headers: Map<String, String>, peerCertFp: String?): Boolean {
        val clients = tlsKeyStore.listPairedClients()
        if (clients.isEmpty()) return false
        val auth = headers["authorization"].orEmpty()
        if (!auth.startsWith("Bearer ", ignoreCase = true)) return false
        val token = auth.substring(7).trim()
        if (token.isEmpty()) return false
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        val normalizedPeerFp = peerCertFp?.let(::normalizeHexFingerprint)

        var authorized = false
        for (client in clients) {
            val tokenMatches = MessageDigest.isEqual(
                client.bearerToken.toByteArray(Charsets.UTF_8),
                tokenBytes,
            )
            if (!tokenMatches) continue
            val boundCert = client.certSha256Fingerprint?.trim()?.takeIf { it.isNotEmpty() }
            if (boundCert != null) {
                val expectedFp = normalizeHexFingerprint(boundCert)
                if (normalizedPeerFp != null &&
                    MessageDigest.isEqual(
                        expectedFp.toByteArray(Charsets.US_ASCII),
                        normalizedPeerFp.toByteArray(Charsets.US_ASCII),
                    )
                ) {
                    authorized = true
                }
            } else {
                // Apple URLSession clients pair without a client certificate and rely on pinned server TLS + Bearer.
                authorized = true
            }
        }
        return authorized
    }

    private fun handlePair(
        req: HttpRequest,
        remoteIp: String,
        peerCertFingerprint: String?,
        output: OutputStream,
    ) {
        val now = nowMsProvider()
        val retryAfterSec = checkPairRateLimitRemainingSec(remoteIp, now)
        if (retryAfterSec > 0L) {
            writeJsonResponse(
                output = output,
                code = 429,
                jsonBody = json.encodeToString(CompanionErrorDto.serializer(), CompanionErrorDto(error = "Too many pairing attempts")),
                extraHeaders = "Retry-After: $retryAfterSec\r\n",
            )
            return
        }

        val parsed = runCatching {
            if (req.body.isNotEmpty()) json.decodeFromString(CompanionPairRequest.serializer(), req.body.toString(Charsets.UTF_8))
            else CompanionPairRequest()
        }.getOrElse {
            writeErrorJson(output, 400, "Invalid pair payload")
            return
        }
        val supplied = req.headers["x-dialbird-pair-secret"]?.takeIf { it.isNotBlank() } ?: parsed.pairSecret
        val expected = pairingSecret()
        if (supplied.isBlank() ||
            !MessageDigest.isEqual(supplied.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
        ) {
            recordPairFailure(remoteIp, now)
            writeErrorJson(output, 403, "Invalid pairing secret")
            return
        }
        clearPairFailures(remoteIp)

        val tokenBytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val bearer = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val client = PairedCompanionClient(
            clientId = UUID.randomUUID().toString(),
            label = parsed.label.ifBlank { "Companion" }.take(64),
            certSha256Fingerprint = peerCertFingerprint,
            bearerToken = bearer,
            createdAtMs = now,
        )
        tlsKeyStore.upsertPairedClient(client)
        val resp = CompanionPairResponse(
            ok = true,
            clientId = client.clientId,
            bearerToken = bearer,
            serverFingerprint = fingerprint,
        )
        writeJsonResponse(output, 200, json.encodeToString(CompanionPairResponse.serializer(), resp))
    }

    private fun checkPairRateLimitRemainingSec(remoteIp: String, nowMs: Long): Long {
        val entry = pairAttemptsByIp[remoteIp] ?: return 0L
        synchronized(entry) {
            if (entry.lockedUntilMs > nowMs) {
                return ((entry.lockedUntilMs - nowMs + 999L) / 1000L).coerceAtLeast(1L)
            }
            if (entry.lockedUntilMs > 0L && entry.lockedUntilMs <= nowMs) {
                entry.lockedUntilMs = 0L
                entry.failureCount = 0
                entry.windowStartMs = nowMs
            }
            return 0L
        }
    }

    private fun recordPairFailure(remoteIp: String, nowMs: Long) {
        if (pairAttemptsByIp.size > 256) {
            pairAttemptsByIp.entries.removeIf { (_, v) ->
                synchronized(v) { v.lockedUntilMs <= nowMs && nowMs - v.windowStartMs > PAIR_WINDOW_MS }
            }
        }
        val entry = pairAttemptsByIp.computeIfAbsent(remoteIp) { PairRateLimitEntry(windowStartMs = nowMs) }
        synchronized(entry) {
            if (nowMs - entry.windowStartMs > PAIR_WINDOW_MS) {
                entry.windowStartMs = nowMs
                entry.failureCount = 0
            }
            entry.failureCount++
            if (entry.failureCount >= MAX_PAIR_FAILURES) {
                entry.lockedUntilMs = nowMs + PAIR_LOCKOUT_MS
            }
        }
    }

    private fun clearPairFailures(remoteIp: String) {
        pairAttemptsByIp.remove(remoteIp)
    }

    private fun routeStreamRequest(
        method: String,
        path: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        output: OutputStream,
    ) {
        if (path.endsWith("/stream")) {
            val id = path.removePrefix("/api/dvr/recordings/").removeSuffix("/stream").trim('/')
            val partIdx = parsePartIndexParam(query["part"]) ?: run {
                writeErrorJson(output, 404, "Recording part not found")
                return
            }
            handleStream(id, partIdx, headers["range"], headOnly = method == "HEAD", output = output)
            return
        }
        val afterPrefix = path.removePrefix("/api/dvr/recordings/")
        val streamIdx = afterPrefix.indexOf("/stream/")
        val id = if (streamIdx > 0) afterPrefix.substring(0, streamIdx).trim('/') else ""
        val suffix = if (streamIdx >= 0) afterPrefix.substring(streamIdx + "/stream/".length) else ""
        val partIdx = parsePartIndexParam(query["part"]) ?: run {
            writeErrorJson(output, 404, "Recording part not found")
            return
        }
        val rawRelPath = if (suffix == "file" && !query["path"].isNullOrBlank()) {
            query["path"]!!
        } else {
            suffix
        }
        handleStreamFile(
            id = id,
            partIndex = partIdx,
            rawRelativePath = rawRelPath,
            rangeHeader = headers["range"],
            headOnly = method == "HEAD",
            output = output,
        )
    }

    private suspend fun policy(db: DialbirdDatabase) =
        ExternalProfilePolicy.load(db, prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID), parental)

    private suspend fun visibleRecordings(db: DialbirdDatabase): List<Recording> {
        val access = policy(db)
        return db.recordingDao().getAll().filter { access.allowsRecording(it) }
    }

    private fun canAccessRecording(db: DialbirdDatabase, rec: Recording, mutate: Boolean, output: OutputStream): Boolean {
        val allowed = runBlocking {
            val access = policy(db)
            (!mutate || !access.mutationRestricted) && access.allowsRecording(rec)
        }
        if (!allowed) writeErrorJson(output, 403, "Recording access denied")
        return allowed
    }

    private fun routeAuthenticated(
        req: HttpRequest,
        path: String,
        output: OutputStream,
    ) {
        when {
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
                writeJsonResponse(output, 200, json.encodeToString(CompanionStatusDto.serializer(), status))
            }
            req.method == "GET" && path == "/api/dvr/recordings" -> {
                val db = getDatabase()
                val confirmSchedule = parseQueryParams(req.target.substringAfter('?', ""))["confirmSchedule"] == "true"
                val all = if (confirmSchedule) {
                    // A schedule receipt must not observe the provisional rows before the
                    // corresponding Windows tasks have been installed or rolled back.
                    synchronized(scheduleLock) { runBlocking { visibleRecordings(db) } }
                } else {
                    runBlocking { visibleRecordings(db) }
                }
                val dtos = all.map { rec -> toCompanionDto(rec, prefs) }
                writeJsonResponse(
                    output,
                    200,
                    json.encodeToString(ListSerializer(CompanionRecordingDto.serializer()), dtos),
                    extraHeaders = if (confirmSchedule) "X-Dialbird-Schedule-Confirmed: true\r\n" else "",
                )
            }
            req.method == "POST" && path == "/api/dvr/recordings/schedule" -> {
                handleSchedule(req, output)
            }
            req.method == "POST" && path.startsWith("/api/dvr/recordings/") && path.endsWith("/cancel") -> {
                val id = path.removePrefix("/api/dvr/recordings/").removeSuffix("/cancel").trim('/')
                handleCancel(id, output)
            }
            req.method == "DELETE" && path.startsWith("/api/dvr/recordings/") -> {
                val id = path.removePrefix("/api/dvr/recordings/").trim('/')
                val queryParams = parseQueryParams(req.target.substringAfter('?', ""))
                val rowOnly = queryParams["rowOnly"]?.equals("true", ignoreCase = true) == true ||
                    queryParams["rowOnly"] == "1"
                handleDelete(id, rowOnly, output)
            }
            else -> {
                writeErrorJson(output, 404, "Not found")
            }
        }
    }

    private data class AppliedTrimRecord(
        val updated: Recording,
        val previous: Recording,
        val startChanged: Boolean,
    )

    private class AbortScheduleTxException(val outcome: ScheduleOutcome) : RuntimeException()

    private sealed class ScheduleOutcome {
        data class Created(
            val recording: Recording,
            val appliedTrims: List<AppliedTrimRecord> = emptyList(),
        ) : ScheduleOutcome()
        data class Updated(
            val recording: Recording,
            val previous: Recording,
            val startChanged: Boolean,
            val appliedTrims: List<AppliedTrimRecord> = emptyList(),
        ) : ScheduleOutcome()
        data class Existing(val recording: Recording, val confirmedTrims: List<Recording> = emptyList()) : ScheduleOutcome()
        data class Conflict(val message: String, val code: DvrScheduleErrorReason? = null) : ScheduleOutcome()
        data class Error(val statusCode: Int, val message: String, val code: DvrScheduleErrorReason? = null) : ScheduleOutcome()
    }

    private fun toCompanionDto(
        rec: Recording,
        prefs: WindowsPreferencesStore,
        appliedTrims: List<CompanionRecordingDto> = emptyList(),
    ): CompanionRecordingDto {
        val localBytes = WindowsRecordingStorage.localMediaBytes(rec, paths, prefs)
        val ready = localBytes >= Recording.MIN_VALID_TS_BYTES || !rec.smbRelativePath.isNullOrBlank()
        return CompanionRecordingDto(
            id = rec.id,
            channelId = rec.channelId,
            sourceId = rec.sourceId,
            channelTitle = rec.channelTitle,
            groupKey = rec.groupKey,
            feedKey = rec.feedKey,
            title = rec.title,
            startMs = rec.startMs,
            endMs = rec.endMs,
            prePaddingMinutes = rec.prePaddingMinutes,
            postPaddingMinutes = rec.postPaddingMinutes,
            status = rec.status,
            detail = rec.detail,
            smbRelativePath = rec.smbRelativePath,
            localBytes = localBytes,
            streamReady = ready,
            appliedTrims = appliedTrims,
            detailCode = rec.detailCode,
        )
    }

    private fun companionTitlesMatch(existingTitle: String, incomingTitle: String): Boolean {
        val normExisting = normalizeTitle(existingTitle)
        val normIncoming = normalizeTitle(incomingTitle)
        return if (normExisting.isNotEmpty() && normIncoming.isNotEmpty()) {
            normExisting == normIncoming
        } else {
            existingTitle == incomingTitle
        }
    }

    private fun isCompatibleSchedule(
        existing: Recording,
        resolvedChannelId: String,
        body: CompanionScheduleRequest,
        effectiveStartMs: Long,
        effectiveEndMs: Long,
    ): Boolean {
        if (existing.channelId != resolvedChannelId) return false
        if (existing.startMs != effectiveStartMs) return false
        if (existing.endMs != effectiveEndMs) return false
        val existingTitle = normalizeTitle(existing.title)
        val incomingTitle = normalizeTitle(body.title)
        if (existingTitle.isNotEmpty() && incomingTitle.isNotEmpty() && existingTitle != incomingTitle) {
            return false
        }
        return true
    }

    private fun handleSchedule(req: HttpRequest, output: OutputStream) {
        if (!ModuleGatingPolicy.isDvrModuleEnabledInPrefs(prefs)) {
            writeErrorJson(output, 403, "DVR module is disabled")
            return
        }
        val body = runCatching {
            json.decodeFromString(CompanionScheduleRequest.serializer(), req.body.toString(Charsets.UTF_8))
        }.getOrNull() ?: run {
            writeErrorJson(output, 400, "Invalid schedule payload")
            return
        }
        if (body.channelId.isBlank() || body.sourceId.isBlank() || body.title.isBlank() || body.endMs <= body.startMs) {
            writeErrorJson(output, 400, "Missing channelId, sourceId, title, or valid window")
            return
        }
        val id = body.id?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            writeErrorJson(output, 400, "Invalid recording id")
            return
        }
        if (body.trims.size > 32) {
            writeErrorJson(output, 400, "Too many trims in request")
            return
        }
        val seenTrimIds = HashSet<String>(body.trims.size)
        for (trim in body.trims) {
            if (!WindowsTaskScheduler.isValidRecordingId(trim.recordingId)) {
                writeErrorJson(output, 400, "Invalid trim recording id")
                return
            }
            if (trim.recordingId == id) {
                writeErrorJson(output, 400, "Trim cannot reference target recording id")
                return
            }
            if (!seenTrimIds.add(trim.recordingId)) {
                writeErrorJson(output, 400, "Duplicate trim recording id: ${trim.recordingId}")
                return
            }
            if (!trim.trimStart && !trim.trimEnd) {
                writeErrorJson(output, 400, "Trim for ${trim.recordingId} must specify trimStart or trimEnd")
                return
            }
        }

        val fallbackUrl = body.streamUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (fallbackUrl != null) {
            val loopbackOk = allowLoopback && StreamUrlResolver.isLoopbackHttpUrl(fallbackUrl)
            if (!loopbackOk && !StreamUrlResolver.isSafeHttpUrl(fallbackUrl)) {
                writeErrorJson(output, 400, "Unsafe or invalid streamUrl")
                return
            }
        }

        val now = nowMsProvider()
        val clampedPre = DvrPaddingPolicy.clampPre(body.prePaddingMinutes)
        val clampedPost = DvrPaddingPolicy.clampPost(body.postPaddingMinutes)
        val effectiveStartMs: Long
        val effectiveEndMs: Long
        val effectivePreMin: Int
        if (body.applyPadding) {
            effectiveStartMs = if (clampedPre > 0 && body.startMs > now) {
                maxOf(now, body.startMs - clampedPre * 60_000L)
            } else {
                body.startMs.coerceAtLeast(now)
            }
            effectivePreMin = if (body.startMs > effectiveStartMs) {
                ((body.startMs - effectiveStartMs) / 60_000L).toInt().coerceIn(0, clampedPre)
            } else {
                0
            }
            val rawPaddedEnd = body.endMs + clampedPost * 60_000L
            if (rawPaddedEnd <= maxOf(now, effectiveStartMs)) {
                writeErrorJson(output, 400, "Recording window has already ended")
                return
            }
            effectiveEndMs = maxOf(rawPaddedEnd, effectiveStartMs + 60_000L)
        } else {
            effectiveStartMs = body.startMs
            effectiveEndMs = body.endMs
            effectivePreMin = clampedPre
        }

        val db = getDatabase()
        val outcome: ScheduleOutcome = try {
            synchronized(scheduleLock) {
                val txOutcome = runBlocking {
                    try {
                        db.runInWriteTransaction {
                            fun failTx(abortOutcome: ScheduleOutcome): Nothing {
                                throw AbortScheduleTxException(abortOutcome)
                            }

                            val matchedChannel = resolveCompanionChannel(db, body)
                            val access = policy(db)
                            if (!access.canScheduleAllowedChannel || !access.allowsChannel(matchedChannel) ||
                                (fallbackUrl != null && access.hasChannelRestrictions)) {
                                failTx(ScheduleOutcome.Error(403, "Scheduling access denied"))
                            }
                            val resolvedChannelId = matchedChannel?.channelId ?: body.channelId
                            val resolvedSourceId = matchedChannel?.sourceId ?: body.sourceId
                            val resolvedFeedKey = matchedChannel?.canonicalKey?.takeIf { it.isNotBlank() } ?: body.feedKey
                            val resolvedGroupKey = if (matchedChannel != null) {
                                db.channelPrefDao().getById(matchedChannel.channelId)
                                    ?.customGroup
                                    ?.trim()
                                    ?.takeIf { it.isNotEmpty() }
                                    ?: matchedChannel.bucket
                            } else {
                                body.groupKey
                            }
                            val resolvedChannelTitle = body.channelTitle.ifBlank { matchedChannel?.title ?: body.channelId }

                            val sourceRow = db.playlistSourceDao().getById(resolvedSourceId)
                            if (sourceRow != null && !sourceRow.enabled) {
                                failTx(ScheduleOutcome.Conflict("Playlist source is disabled", DvrScheduleErrorReason.SOURCE_DISABLED))
                            }

                            val enabledSources = db.playlistSourceDao().getEnabled()
                            val groups = MultiViewBudgetPolicy.groupAccounts(enabledSources) { srcId ->
                                creds.getSecrets(srcId)
                            }
                            val (account, accountLimit) = ProviderQuota.forSource(resolvedSourceId, enabledSources, groups)

                            val dao = db.recordingDao()
                            val appliedTrims = ArrayList<AppliedTrimRecord>(body.trims.size)
                            for (trim in body.trims) {
                                val target = dao.find(trim.recordingId)
                                    ?: failTx(ScheduleOutcome.Conflict("Cannot trim recording ${trim.recordingId} (not found)"))
                                if (!access.allowsRecording(target)) {
                                    failTx(ScheduleOutcome.Error(403, "Scheduling access denied"))
                                }
                                if (target.status != Recording.SCHEDULED) {
                                    failTx(
                                        ScheduleOutcome.Conflict(
                                            "Cannot trim recording ${trim.recordingId} (not scheduled)",
                                        ),
                                    )
                                }
                                val effStart = if (trim.trimStart) maxOf(target.startMs, trim.startMs) else target.startMs
                                val effEnd = if (trim.trimEnd) minOf(target.endMs, trim.endMs) else target.endMs
                                val effPre = if (trim.trimStart) {
                                    DvrPaddingPolicy.clampPre(minOf(target.prePaddingMinutes, trim.prePaddingMinutes))
                                } else {
                                    target.prePaddingMinutes
                                }
                                val effPost = if (trim.trimEnd) {
                                    DvrPaddingPolicy.clampPost(minOf(target.postPaddingMinutes, trim.postPaddingMinutes))
                                } else {
                                    target.postPaddingMinutes
                                }
                                if (effEnd <= effStart) {
                                    failTx(ScheduleOutcome.Conflict("Trimmed window for ${trim.recordingId} is empty"))
                                }
                                val updatedTarget = target.copy(
                                    startMs = effStart,
                                    endMs = effEnd,
                                    prePaddingMinutes = effPre,
                                    postPaddingMinutes = effPost,
                                )
                                if (updatedTarget != target &&
                                    dao.updateScheduledWindow(target.id, effStart, effEnd, effPre, effPost) != 1
                                ) {
                                    failTx(ScheduleOutcome.Conflict("Cannot trim recording ${trim.recordingId} (state changed)"))
                                }
                                appliedTrims.add(
                                    AppliedTrimRecord(
                                        updated = updatedTarget,
                                        previous = target,
                                        startChanged = updatedTarget.startMs != target.startMs,
                                    ),
                                )
                            }

                            val bySlot = dao.findBySlot(resolvedChannelId, effectiveStartMs)
                            val byId = dao.find(id)
                            val confirmedTrims = appliedTrims.filter { it.updated == it.previous }.map { it.updated }

                            // Same-id SCHEDULED padding-trim update allowance: allow narrowing [startMs, endMs]
                            // or adjusting padding in-place when channel + title match and slot isn't held by another id.
                            if (byId != null &&
                                byId.status == Recording.SCHEDULED &&
                                (resolvedChannelId == byId.channelId || body.channelId == byId.channelId) &&
                                companionTitlesMatch(byId.title, body.title) &&
                                (bySlot == null || bySlot.id == byId.id) &&
                                effectiveStartMs >= byId.startMs &&
                                effectiveEndMs <= byId.endMs
                            ) {
                                if (!access.allowsRecording(byId)) {
                                    failTx(ScheduleOutcome.Error(403, "Scheduling access denied"))
                                }
                                if (fallbackUrl == null && byId.startMs == effectiveStartMs && byId.endMs == effectiveEndMs &&
                                    byId.prePaddingMinutes == effectivePreMin && byId.postPaddingMinutes == clampedPost &&
                                    confirmedTrims.size == appliedTrims.size
                                ) {
                                    return@runInWriteTransaction ScheduleOutcome.Existing(byId, confirmedTrims)
                                }
                                dao.updateScheduledWindow(byId.id, effectiveStartMs, effectiveEndMs, effectivePreMin, clampedPost)
                                if (fallbackUrl != null) {
                                    val safeUa = StreamUrlResolver.sanitizeHeaderValue(body.userAgent.orEmpty())
                                    WindowsRecordingStorage.saveCompanionStreamFallback(paths, id, fallbackUrl, safeUa)
                                }
                                val updated = dao.find(byId.id) ?: byId.copy(
                                    startMs = effectiveStartMs,
                                    endMs = effectiveEndMs,
                                    prePaddingMinutes = effectivePreMin,
                                    postPaddingMinutes = clampedPost,
                                )
                                return@runInWriteTransaction ScheduleOutcome.Updated(
                                    recording = updated,
                                    previous = byId,
                                    startChanged = updated.startMs != byId.startMs,
                                    appliedTrims = appliedTrims,
                                )
                            }

                            if (byId != null && bySlot != null && byId.id != bySlot.id &&
                                byId.status in NON_REPLACEABLE_STATUSES
                            ) {
                                failTx(
                                    ScheduleOutcome.Conflict(
                                        "Recording id already exists in ${byId.status.lowercase(Locale.ROOT)} state",
                                    ),
                                )
                            }

                            val occupiedSlot = bySlot?.takeIf { it.status in ACTIVE_OR_PENDING_STATUSES }
                            if (occupiedSlot != null) {
                                if (occupiedSlot.status != Recording.DELETING &&
                                    isCompatibleSchedule(occupiedSlot, resolvedChannelId, body, effectiveStartMs, effectiveEndMs)
                                ) {
                                    // Auto-DVR can retry the same slot with a fresh ID. Acknowledge
                                    // durable trims and roll back any changes from the duplicate.
                                    failTx(ScheduleOutcome.Existing(occupiedSlot, confirmedTrims))
                                } else {
                                    failTx(
                                        ScheduleOutcome.Conflict(
                                            "Conflicting ${occupiedSlot.status.lowercase(Locale.ROOT)} recording exists for this slot",
                                            DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
                                        ),
                                    )
                                }
                            }

                            if (bySlot != null && bySlot.status in PROTECTED_SAVED_STATUSES) {
                                failTx(
                                    ScheduleOutcome.Conflict(
                                        "Conflicting ${bySlot.status.lowercase(Locale.ROOT)} recording exists for this slot",
                                        DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
                                    ),
                                )
                            }

                            if (byId != null && byId.status in ACTIVE_OR_PENDING_STATUSES) {
                                if (byId.status != Recording.DELETING &&
                                    isCompatibleSchedule(byId, resolvedChannelId, body, effectiveStartMs, effectiveEndMs)
                                ) {
                                    failTx(ScheduleOutcome.Existing(byId, confirmedTrims))
                                } else {
                                    failTx(
                                        ScheduleOutcome.Conflict(
                                            "Conflicting ${byId.status.lowercase(Locale.ROOT)} recording exists with id $id",
                                        ),
                                    )
                                }
                            }

                            if (byId != null && byId.status in PROTECTED_SAVED_STATUSES) {
                                failTx(
                                    ScheduleOutcome.Conflict(
                                        "Conflicting ${byId.status.lowercase(Locale.ROOT)} recording exists with id $id",
                                    ),
                                )
                            }

                            val allPending = dao.pending()
                            val overlappingAny = allPending.filter {
                                it.id != id && it.startMs < effectiveEndMs && effectiveStartMs < it.endMs
                            }
                            if (overlappingAny.any { it.channelId == resolvedChannelId }) {
                                failTx(
                                    ScheduleOutcome.Conflict(
                                        "Another recording is already scheduled on this channel at that time",
                                        DvrScheduleErrorReason.CHANNEL_SLOT_TAKEN,
                                    ),
                                )
                            }
                            val accountIntervals = overlappingAny
                                .filter { (groups[it.sourceId] ?: it.sourceId) == account }
                                .map { it.startMs to it.endMs }
                            if (peakConcurrentInWindow(accountIntervals, effectiveStartMs, effectiveEndMs) >= accountLimit) {
                                failTx(
                                    ScheduleOutcome.Conflict(
                                        "This recording overlaps another recording using all available connections for this provider",
                                        DvrScheduleErrorReason.CONNECTION_OVERLAP,
                                    ),
                                )
                            }
                            val deviceIntervals = overlappingAny.map { it.startMs to it.endMs }
                            if (peakConcurrentInWindow(deviceIntervals, effectiveStartMs, effectiveEndMs) >= ProviderQuota.DEVICE_LIMIT) {
                                failTx(
                                    ScheduleOutcome.Conflict(
                                        "At most ${ProviderQuota.DEVICE_LIMIT} concurrent recordings are supported",
                                        DvrScheduleErrorReason.DEVICE_LIMIT,
                                    ),
                                )
                            }

                            // Remove replaceable FAILED/SKIPPED rows explicitly instead of relying on REPLACE.
                            if (bySlot != null && bySlot.id != id) {
                                if (dao.deleteIdle(bySlot.id) != 1) {
                                    failTx(ScheduleOutcome.Conflict("Conflicting recording occupies this slot"))
                                }
                                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, bySlot.id)
                            }
                            if (byId != null) {
                                if (dao.deleteIdle(byId.id) != 1) {
                                    failTx(ScheduleOutcome.Conflict("Recording id is currently busy"))
                                }
                            }

                            if (fallbackUrl != null) {
                                val safeUa = StreamUrlResolver.sanitizeHeaderValue(body.userAgent.orEmpty())
                                WindowsRecordingStorage.saveCompanionStreamFallback(paths, id, fallbackUrl, safeUa)
                            }

                            val rec = Recording(
                                id = id,
                                channelId = resolvedChannelId,
                                sourceId = resolvedSourceId,
                                channelTitle = resolvedChannelTitle,
                                groupKey = resolvedGroupKey,
                                feedKey = resolvedFeedKey,
                                title = body.title,
                                startMs = effectiveStartMs,
                                endMs = effectiveEndMs,
                                status = Recording.SCHEDULED,
                                detail = "", // D-45: localized from detailCode in the UI; originDevice names the client
                                prePaddingMinutes = effectivePreMin,
                                postPaddingMinutes = clampedPost,
                                detailCode = RecordingDetailCodes.SCHEDULED,
                                originDevice = body.originDevice,
                            )
                            dao.insert(rec)
                            ScheduleOutcome.Created(rec, appliedTrims)
                        }
                    } catch (abort: AbortScheduleTxException) {
                        abort.outcome
                    }
                }

                fun rollbackAppliedTrimRows(trims: List<AppliedTrimRecord>) {
                    if (trims.isEmpty()) return
                    runCatching {
                        runBlocking {
                            db.runInWriteTransaction {
                                val dao = db.recordingDao()
                                for (trim in trims) {
                                    val current = dao.find(trim.updated.id)
                                    if (current != null &&
                                        current.status == Recording.SCHEDULED &&
                                        current.startMs == trim.updated.startMs &&
                                        current.endMs == trim.updated.endMs &&
                                        current.prePaddingMinutes == trim.updated.prePaddingMinutes &&
                                        current.postPaddingMinutes == trim.updated.postPaddingMinutes
                                    ) {
                                        dao.updateScheduledWindow(
                                            id = trim.updated.id,
                                            startMs = trim.previous.startMs,
                                            endMs = trim.previous.endMs,
                                            prePad = trim.previous.prePaddingMinutes,
                                            postPad = trim.previous.postPaddingMinutes,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                fun scheduleAppliedTrimTasks(trims: List<AppliedTrimRecord>): Boolean {
                    if (!scheduleWindowsTasks || trims.isEmpty()) return true
                    val rescheduledTrims = ArrayList<AppliedTrimRecord>(trims.size)
                    for (trim in trims) {
                        if (!trim.startChanged) continue
                        scheduler.deleteRecordingTask(trim.updated.id)
                        val trimRes = runCatching {
                            scheduler.scheduleRecordingTask(
                                recordingId = trim.updated.id,
                                startEpochMs = trim.updated.startMs,
                                allowLoopback = allowLoopback,
                            )
                        }.getOrElse { Result.failure(it) }
                        if (trimRes.isFailure) {
                            for (prev in rescheduledTrims.asReversed()) {
                                runCatching {
                                    scheduler.deleteRecordingTask(prev.updated.id)
                                    scheduler.scheduleRecordingTask(
                                        recordingId = prev.updated.id,
                                        startEpochMs = prev.previous.startMs,
                                        allowLoopback = allowLoopback,
                                    )
                                }
                            }
                            runCatching {
                                scheduler.scheduleRecordingTask(
                                    recordingId = trim.updated.id,
                                    startEpochMs = trim.previous.startMs,
                                    allowLoopback = allowLoopback,
                                )
                            }
                            return false
                        }
                        rescheduledTrims.add(trim)
                    }
                    val nowSched = nowMsProvider()
                    for (trim in rescheduledTrims) {
                        if (trim.updated.startMs <= nowSched + 5_000L) {
                            runCatching { scheduler.runTaskNow(scheduler.recordingTaskName(trim.updated.id)) }
                        }
                    }
                    return true
                }

                when (txOutcome) {
                    is ScheduleOutcome.Updated -> {
                        val rec = txOutcome.recording
                        if (scheduleWindowsTasks) {
                            var mainScheduled = false
                            var mainOk = true
                            if (txOutcome.startChanged) {
                                scheduler.deleteRecordingTask(rec.id)
                                val schedRes = runCatching {
                                    scheduler.scheduleRecordingTask(
                                        recordingId = rec.id,
                                        startEpochMs = rec.startMs,
                                        allowLoopback = allowLoopback,
                                    )
                                }.getOrElse { Result.failure(it) }
                                mainOk = schedRes.isSuccess
                                mainScheduled = mainOk
                            }
                            val trimsOk = if (mainOk) scheduleAppliedTrimTasks(txOutcome.appliedTrims) else false
                            if (!mainOk || !trimsOk) {
                                if (mainScheduled) {
                                    runCatching { scheduler.deleteRecordingTask(rec.id) }
                                }
                                var rolledBackRow = false
                                runCatching {
                                    runBlocking {
                                        db.runInWriteTransaction {
                                            val dao = db.recordingDao()
                                            val current = dao.find(rec.id)
                                            if (current != null &&
                                                current.status == Recording.SCHEDULED &&
                                                current.startMs == rec.startMs &&
                                                current.endMs == rec.endMs &&
                                                current.prePaddingMinutes == rec.prePaddingMinutes &&
                                                current.postPaddingMinutes == rec.postPaddingMinutes
                                            ) {
                                                val restored = dao.updateScheduledWindow(
                                                    id = rec.id,
                                                    startMs = txOutcome.previous.startMs,
                                                    endMs = txOutcome.previous.endMs,
                                                    prePad = txOutcome.previous.prePaddingMinutes,
                                                    postPad = txOutcome.previous.postPaddingMinutes,
                                                )
                                                rolledBackRow = (restored == 1)
                                            }
                                        }
                                    }
                                }
                                rollbackAppliedTrimRows(txOutcome.appliedTrims)
                                if (rolledBackRow && txOutcome.startChanged) {
                                    runCatching {
                                        scheduler.scheduleRecordingTask(
                                            recordingId = rec.id,
                                            startEpochMs = txOutcome.previous.startMs,
                                            allowLoopback = allowLoopback,
                                        )
                                    }
                                }
                                ScheduleOutcome.Error(
                                    500,
                                    "Failed to schedule OS DVR task",
                                    DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
                                )
                            } else {
                                if (txOutcome.startChanged && rec.startMs <= nowMsProvider() + 5_000L) {
                                    scheduler.runTaskNow(scheduler.recordingTaskName(rec.id))
                                }
                                txOutcome
                            }
                        } else {
                            txOutcome
                        }
                    }
                    is ScheduleOutcome.Created -> {
                        val rec = txOutcome.recording
                        if (scheduleWindowsTasks) {
                            val schedRes = runCatching {
                                scheduler.scheduleRecordingTask(
                                    recordingId = rec.id,
                                    startEpochMs = rec.startMs,
                                    allowLoopback = allowLoopback,
                                )
                            }.getOrElse { Result.failure(it) }
                            val mainOk = schedRes.isSuccess
                            val trimsOk = if (mainOk) scheduleAppliedTrimTasks(txOutcome.appliedTrims) else false
                            if (!mainOk || !trimsOk) {
                                if (mainOk) {
                                    runCatching { scheduler.deleteRecordingTask(rec.id) }
                                }
                                var rolledBackCreated = false
                                runCatching {
                                    runBlocking {
                                        db.runInWriteTransaction {
                                            val dao = db.recordingDao()
                                            val current = dao.find(rec.id)
                                            if (current != null &&
                                                current.status == Recording.SCHEDULED &&
                                                current.channelId == rec.channelId &&
                                                current.startMs == rec.startMs &&
                                                current.endMs == rec.endMs &&
                                                current.prePaddingMinutes == rec.prePaddingMinutes &&
                                                current.postPaddingMinutes == rec.postPaddingMinutes
                                            ) {
                                                val markedFailed = dao.transitionWithCode(
                                                    id = rec.id,
                                                    expected = Recording.SCHEDULED,
                                                    next = Recording.FAILED,
                                                    detail = "", // D-45: transient row, deleted below in this same transaction
                                                    detailCode = RecordingDetailCodes.STREAM_ERROR,
                                                )
                                                if (markedFailed == 1) {
                                                    rolledBackCreated = (dao.deleteIdle(rec.id) == 1)
                                                }
                                            }
                                        }
                                    }
                                }
                                if (rolledBackCreated) {
                                    WindowsRecordingStorage.deleteCompanionStreamFallback(paths, rec.id)
                                }
                                rollbackAppliedTrimRows(txOutcome.appliedTrims)
                                ScheduleOutcome.Error(
                                    500,
                                    "Failed to schedule OS DVR task",
                                    DvrScheduleErrorReason.OS_SCHEDULER_FAILED,
                                )
                            } else {
                                if (rec.startMs <= nowMsProvider() + 5_000L) {
                                    scheduler.runTaskNow(scheduler.recordingTaskName(rec.id))
                                }
                                txOutcome
                            }
                        } else {
                            txOutcome
                        }
                    }
                    else -> txOutcome
                }
            }
        } catch (_: Throwable) {
            writeErrorJson(output, 500, "Failed to schedule recording safely", DvrScheduleErrorReason.OS_SCHEDULER_FAILED)
            return
        }

        when (outcome) {
            is ScheduleOutcome.Error -> {
                writeErrorJson(output, outcome.statusCode, outcome.message, outcome.code)
            }
            is ScheduleOutcome.Conflict -> {
                writeErrorJson(output, 409, outcome.message, outcome.code)
            }
            is ScheduleOutcome.Existing -> {
                val trims = outcome.confirmedTrims.map { toCompanionDto(it, prefs) }
                val dto = toCompanionDto(outcome.recording, prefs, appliedTrims = trims)
                writeJsonResponse(output, 200, json.encodeToString(CompanionRecordingDto.serializer(), dto))
            }
            is ScheduleOutcome.Updated -> {
                val trimDtos = outcome.appliedTrims.map { toCompanionDto(it.updated, prefs) }
                val dto = toCompanionDto(outcome.recording, prefs, appliedTrims = trimDtos)
                writeJsonResponse(output, 200, json.encodeToString(CompanionRecordingDto.serializer(), dto))
            }
            is ScheduleOutcome.Created -> {
                val trimDtos = outcome.appliedTrims.map { toCompanionDto(it.updated, prefs) }
                val dto = toCompanionDto(outcome.recording, prefs, appliedTrims = trimDtos)
                writeJsonResponse(output, 201, json.encodeToString(CompanionRecordingDto.serializer(), dto))
            }
        }
    }

    private suspend fun resolveCompanionChannel(
        db: DialbirdDatabase,
        body: CompanionScheduleRequest,
    ): ChannelEntity? {
        db.channelDao().getById(body.channelId)?.let { return it }
        val enabled = db.channelDao().getAllEnabledChannels()
        if (enabled.isEmpty()) return null
        val feed = body.feedKey.trim()
        if (feed.isNotEmpty()) {
            enabled.firstOrNull { it.canonicalKey == feed }?.let { return it }
        }
        val tvg = body.tvgId.trim().lowercase(Locale.ROOT)
        if (tvg.isNotEmpty()) {
            enabled.firstOrNull { it.tvgIdLower == tvg }?.let { return it }
        }
        val title = body.channelTitle.trim()
        if (title.isNotEmpty()) {
            enabled.firstOrNull { it.title.trim().equals(title, ignoreCase = true) }?.let { return it }
            val norm = normalizeTitle(title)
            if (norm.isNotEmpty()) {
                enabled.firstOrNull { normalizeTitle(it.title) == norm }?.let { return it }
            }
        }
        return null
    }

    private fun waitForRecordingLockRelease(recordingId: String, timeoutMs: Long = ACTIVE_STOP_WAIT_MS): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)) {
            if (System.currentTimeMillis() >= deadline) return false
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return !WindowsRecordingStorage.isRecordingLockHeld(paths, recordingId)
            }
        }
        return true
    }

    private fun stopActiveAndFinalizeForCancel(
        dao: RecordingDao,
        id: String,
        output: OutputStream,
    ): Boolean {
        WindowsDvrExecutor.stopCaptureById(id)
        // Signal out-of-process capture watcher without prematurely downgrading ACTIVE -> PARTIAL.
        runBlocking {
            dao.transitionWithCode(
                id = id,
                expected = Recording.ACTIVE,
                next = Recording.ACTIVE,
                detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                detailCode = RecordingDetailCodes.STOPPED_BY_USER,
            )
        }
        if (!waitForRecordingLockRelease(id)) {
            writeErrorJson(output, 409, "Recording capture is still stopping")
            return false
        }
        val afterStop = runBlocking { dao.find(id) } ?: run {
            writeErrorJson(output, 404, "Recording not found")
            return false
        }
        if (afterStop.status == Recording.ACTIVE) {
            val hasMedia = WindowsRecordingStorage.hasLocalMediaParts(afterStop, paths, prefs) ||
                !afterStop.smbRelativePath.isNullOrBlank()
            val nextStatus = if (hasMedia) Recording.PARTIAL else Recording.FAILED
            val finalized = runBlocking {
                dao.transitionWithCode(
                    id = id,
                    expected = Recording.ACTIVE,
                    next = nextStatus,
                    detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                    detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                )
            }
            if (finalized == 0) {
                val latest = runBlocking { dao.find(id) }
                if (latest == null) {
                    writeErrorJson(output, 404, "Recording not found")
                    return false
                }
                if (latest.status == Recording.ACTIVE || latest.status == Recording.DELETING) {
                    writeErrorJson(output, 409, "Recording capture state changed concurrently")
                    return false
                }
            }
        } else if (afterStop.status == Recording.DELETING) {
            writeErrorJson(output, 409, "Recording is currently being deleted")
            return false
        }
        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
        return true
    }

    private fun handleCancel(id: String, output: OutputStream) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            writeErrorJson(output, 400, "Invalid recording id")
            return
        }
        val db = getDatabase()
        val dao = db.recordingDao()
        val existing = runBlocking { dao.find(id) } ?: run {
            writeErrorJson(output, 404, "Recording not found")
            return
        }
        if (!canAccessRecording(db, existing, mutate = true, output = output)) return
        when (existing.status) {
            Recording.SCHEDULED -> {
                var needsActiveCancel = false
                synchronized(scheduleLock) {
                    val cancelled = runBlocking {
                        dao.transitionWithCode(
                            id = id,
                            expected = Recording.SCHEDULED,
                            next = Recording.FAILED,
                            detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                            detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                        )
                    }
                    if (cancelled > 0) {
                        if (scheduleWindowsTasks) {
                            scheduler.deleteRecordingTask(id)
                        }
                        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
                    } else {
                        val current = runBlocking { dao.find(id) } ?: run {
                            writeErrorJson(output, 404, "Recording not found")
                            return@handleCancel
                        }
                        when (current.status) {
                            Recording.ACTIVE -> needsActiveCancel = true
                            Recording.DELETING -> {
                                writeErrorJson(output, 409, "Recording is currently being deleted")
                                return@handleCancel
                            }
                            Recording.SCHEDULED -> {
                                val retryCancelled = runBlocking {
                                    dao.transitionWithCode(
                                        id = id,
                                        expected = Recording.SCHEDULED,
                                        next = Recording.FAILED,
                                        detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                                        detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                                    )
                                }
                                if (retryCancelled == 0) {
                                    writeErrorJson(output, 409, "Recording state changed concurrently")
                                    return@handleCancel
                                }
                                if (scheduleWindowsTasks) {
                                    scheduler.deleteRecordingTask(id)
                                }
                                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
                            }
                            else -> {
                                if (scheduleWindowsTasks) {
                                    scheduler.deleteRecordingTask(id)
                                }
                                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
                            }
                        }
                    }
                }
                if (needsActiveCancel) {
                    if (!stopActiveAndFinalizeForCancel(dao, id, output)) return
                    if (scheduleWindowsTasks) {
                        scheduler.deleteRecordingTask(id)
                    }
                }
            }
            Recording.ACTIVE -> {
                if (!stopActiveAndFinalizeForCancel(dao, id, output)) return
                if (scheduleWindowsTasks) {
                    scheduler.deleteRecordingTask(id)
                }
            }
            Recording.DELETING -> {
                writeErrorJson(output, 409, "Recording is currently being deleted")
                return
            }
            else -> {
                if (scheduleWindowsTasks) {
                    scheduler.deleteRecordingTask(id)
                }
                WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
            }
        }
        writeJsonResponse(output, 200, json.encodeToString(CompanionActionDto.serializer(), CompanionActionDto(ok = true, id = id)))
    }

    private fun handleDelete(id: String, rowOnly: Boolean, output: OutputStream) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            writeErrorJson(output, 400, "Invalid recording id")
            return
        }
        val db = getDatabase()
        val dao = db.recordingDao()
        val existing = runBlocking { dao.find(id) } ?: run {
            writeErrorJson(output, 404, "Recording not found")
            return
        }
        if (!canAccessRecording(db, existing, mutate = true, output = output)) return
        val shared = existing.sourceId == Recording.NAS_SHARED_SOURCE_ID
        val expiryCutoff = nowMsProvider() - SmbSharedDvrIndex.STALE_ACTIVE_GRACE_MS
        if (shared && existing.status == Recording.ACTIVE && existing.endMs !in 1L until expiryCutoff) {
            writeErrorJson(output, 409, "Recording is active on another device")
            return
        }
        if (!shared && existing.status == Recording.ACTIVE) {
            WindowsDvrExecutor.stopCaptureById(id)
            runBlocking {
                dao.transitionWithCode(
                    id = id,
                    expected = Recording.ACTIVE,
                    next = Recording.ACTIVE,
                    detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                    detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                )
            }
            if (!waitForRecordingLockRelease(id)) {
                writeErrorJson(output, 409, "Recording capture is still stopping")
                return
            }
            // If no executor finalized the row (e.g. test/orphaned ACTIVE row), transition before claiming DELETING.
            runBlocking {
                val postLock = dao.find(id)
                if (postLock != null && postLock.status == Recording.ACTIVE) {
                    dao.transitionWithCode(
                        id = id,
                        expected = Recording.ACTIVE,
                        next = Recording.PARTIAL,
                        detail = "", // UI shows the localized STOPPED_BY_USER text (D-45)
                        detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                    )
                }
            }
        }

        val current = runBlocking { dao.find(id) } ?: run {
            writeErrorJson(output, 404, "Recording not found")
            return
        }
        val priorStatus = current.status
        val claimed = runBlocking {
            db.runInWriteTransaction {
                val fresh = dao.find(id) ?: return@runInWriteTransaction 0
                when {
                    fresh.status == Recording.DELETING -> 1
                    fresh.sourceId == Recording.NAS_SHARED_SOURCE_ID && fresh.status == Recording.ACTIVE &&
                        fresh.endMs in 1L until expiryCutoff -> dao.claimDeletingExpiredSharedNas(id)
                    else -> dao.claimDeleting(id)
                }
            }
        }
        if (claimed == 0) {
            writeErrorJson(output, 409, "Recording busy")
            return
        }

        val smbRel = current.smbRelativePath?.takeIf { it.isNotBlank() }
        if (smbRel != null && !rowOnly) {
            val smbCfg: SmbDvrConfig = creds.getSmbDvrConfig()
            if (!smbCfg.isConfigured) {
                if (priorStatus != Recording.DELETING) {
                    runBlocking { dao.releaseDeleting(id, priorStatus) }
                }
                writeErrorJson(output, 409, "SMB NAS storage is not configured")
                return
            }
            val currentTarget = SmbRecordingStorage.computeTargetId(smbCfg)
            if (!current.smbTargetId.isNullOrBlank() && current.smbTargetId != currentTarget) {
                if (priorStatus != Recording.DELETING) {
                    runBlocking { dao.releaseDeleting(id, priorStatus) }
                }
                writeErrorJson(output, 409, "Recording belongs to a different NAS share")
                return
            }
            when (val delRes = SmbRecordingStorage.deleteRecordingResult(smbCfg, smbRel)) {
                is SmbDeleteResult.Deleted, is SmbDeleteResult.NotFound -> {
                    if (!SmbSharedDvrIndex.removeRecording(smbCfg, id)) {
                        val entry = PendingNasManifestRemoval(currentTarget.orEmpty(), smbCfg.subdir, id)
                        paths.updatePendingNasRemovals { lines -> (lines + entry.encode()).distinct() }
                    }
                }
                is SmbDeleteResult.Failed -> {
                    if (priorStatus != Recording.DELETING) {
                        runBlocking { dao.releaseDeleting(id, priorStatus) }
                    }
                    writeErrorJson(output, 502, "Failed to delete SMB recording: ${delRes.reason}")
                    return
                }
            }
        }

        if (scheduleWindowsTasks) {
            scheduler.deleteRecordingTask(id)
        }
        if (!rowOnly) {
            val localDeleted = WindowsRecordingStorage.deleteLocalMediaResult(current, paths, prefs)
            if (!localDeleted) {
                if (priorStatus != Recording.DELETING) {
                    runBlocking { dao.releaseDeleting(id, priorStatus) }
                }
                writeErrorJson(output, 500, "Failed to delete local recording media")
                return
            }
        }
        WindowsRecordingStorage.deleteCompanionStreamFallback(paths, id)
        val deletedRows = runBlocking {
            if (shared) dao.deleteClaimedSharedIndexRow(id) else dao.deleteIdle(id)
        }
        if (deletedRows == 0 && runBlocking { dao.find(id) } != null) {
            writeErrorJson(output, 409, "Recording became active during delete")
            return
        }
        writeJsonResponse(output, 200, json.encodeToString(CompanionActionDto.serializer(), CompanionActionDto(ok = true, id = id)))
    }

    private fun handleStream(
        id: String,
        partIndex: Int,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            writeErrorJson(output, 400, "Invalid recording id")
            return
        }
        val db = getDatabase()
        val rec = runBlocking { db.recordingDao().find(id) } ?: run {
            writeErrorJson(output, 404, "Recording not found")
            return
        }
        if (!canAccessRecording(db, rec, mutate = false, output = output)) return

        val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(rec, paths, prefs)
        // D-24: same part order as the GUI: a NAS first part is part 0, the local parts follow it.
        val nasLeads = leadingNasPart(rec, localFiles) != null
        if (localFiles.isNotEmpty() && !(nasLeads && partIndex == 0)) {
            val targetFile = localFiles.getOrNull(if (nasLeads) partIndex - 1 else partIndex)
            if (targetFile == null || !targetFile.isFile) {
                writeErrorJson(output, 404, "Recording part not found")
                return
            }
            if (targetFile.extension.equals("m3u8", ignoreCase = true)) {
                val baseDir = WindowsRecordingStorage.resolveOwnedMediaBaseDir(rec, targetFile, paths, prefs)
                if (baseDir == null) {
                    writeErrorJson(output, 403, "Playlist directory is not owned by recording")
                    return
                }
                serveRewrittenHlsPlaylist(
                    playlistFile = targetFile,
                    baseDir = baseDir,
                    currentPlaylistDirRel = "",
                    recordingId = id,
                    partIndex = partIndex,
                    rangeHeader = rangeHeader,
                    headOnly = headOnly,
                    output = output,
                )
                return
            }
            streamLocalFile(targetFile, rangeHeader, headOnly, output)
            return
        }

        val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() }
        val smbConfig = creds.getSmbDvrConfig()
        if (rel != null) {
            if (!smbConfig.isConfigured) {
                writeErrorJson(output, 404, "SMB NAS storage is not configured")
                return
            }
            if (partIndex != 0) {
                writeErrorJson(output, 404, "Recording part not found")
                return
            }
            if (!rec.matchesSmbConfig(smbConfig)) {
                writeErrorJson(output, 409, "Recording belongs to a different or unverified NAS share")
                return
            }
            val rawSaf = rec.safDocumentUri?.trim().orEmpty()
            if (rawSaf.startsWith("${SmbRecordingStorage.SMB_URI_SCHEME}://", ignoreCase = true)) {
                val safRel = SmbRecordingStorage.parseSmbRelativePathString(rawSaf)
                val normRel = SmbRecordingStorage.sanitizeRelativeFilePath(rel)
                if (safRel == null || normRel == null || !safRel.equals(normRel, ignoreCase = true)) {
                    writeErrorJson(output, 409, "Recording NAS path mismatch")
                    return
                }
            }
            var headersSent = false
            runCatching {
                SmbRecordingStorage.openReadSession(smbConfig, rel).use { session ->
                    val totalLen = session.fileLength
                    val range = parseByteRange(rangeHeader, totalLen)
                    if (range == null) {
                        writeRangeNotSatisfiable(output, totalLen)
                        return
                    }
                    val (start, end, partial) = range
                    val len = if (totalLen == 0L) 0L else (end - start + 1L)
                    val extra = if (partial) "Content-Range: bytes $start-$end/$totalLen\r\n" else ""
                    headersSent = true
                    writeHeaders(
                        output = output,
                        code = if (partial) 206 else 200,
                        reason = if (partial) "Partial Content" else "OK",
                        contentType = "video/mp2t",
                        contentLength = len,
                        extraHeaders = "Accept-Ranges: bytes\r\n$extra",
                    )
                    if (!headOnly && len > 0L) {
                        val buf = ByteArray(64 * 1024)
                        var pos = start
                        var remaining = len
                        while (remaining > 0L) {
                            val toRead = minOf(remaining, buf.size.toLong()).toInt()
                            val read = session.read(pos, buf, 0, toRead)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            pos += read
                            remaining -= read
                        }
                    }
                    output.flush()
                }
            }.onFailure {
                if (!headersSent) {
                    writeErrorJson(output, 502, "SMB read error")
                }
            }
            return
        }

        writeErrorJson(output, 404, "No recorded media available")
    }

    private fun handleStreamFile(
        id: String,
        partIndex: Int,
        rawRelativePath: String,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            writeErrorJson(output, 400, "Invalid recording id")
            return
        }
        val db = getDatabase()
        val rec = runBlocking { db.recordingDao().find(id) } ?: run {
            writeErrorJson(output, 404, "Recording not found")
            return
        }
        if (!canAccessRecording(db, rec, mutate = false, output = output)) return
        val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(rec, paths, prefs)
        // Part indexes count a leading NAS part (D-24); NAS parts are single files without HLS siblings.
        val localIndex = if (leadingNasPart(rec, localFiles) != null) partIndex - 1 else partIndex
        val targetFile: File? = localFiles.getOrNull(localIndex)
        if (targetFile == null || !targetFile.isFile) {
            writeErrorJson(output, 404, "No recorded media available")
            return
        }
        val baseDir = WindowsRecordingStorage.resolveOwnedMediaBaseDir(rec, targetFile, paths, prefs)
        if (baseDir == null) {
            writeErrorJson(output, 403, "Sibling media access is forbidden for single-file recordings")
            return
        }

        val resolved = resolveContainedMediaFile(
            baseDir = baseDir,
            currentDirRel = "",
            rawRelativeUri = rawRelativePath,
        )
        if (resolved == null) {
            writeErrorJson(output, 403, "Invalid or forbidden HLS sibling path")
            return
        }
        val (siblingFile, canonicalRelPath) = resolved
        if (!siblingFile.isFile) {
            writeErrorJson(output, 404, "HLS sibling file not found")
            return
        }
        if (siblingFile.extension.equals("m3u8", ignoreCase = true)) {
            val subDirRel = canonicalRelPath.substringBeforeLast('/', "")
            serveRewrittenHlsPlaylist(
                playlistFile = siblingFile,
                baseDir = baseDir,
                currentPlaylistDirRel = subDirRel,
                recordingId = id,
                partIndex = partIndex,
                rangeHeader = rangeHeader,
                headOnly = headOnly,
                output = output,
            )
            return
        }
        streamLocalFile(siblingFile, rangeHeader, headOnly, output)
    }

    private fun serveRewrittenHlsPlaylist(
        playlistFile: File,
        baseDir: File,
        currentPlaylistDirRel: String,
        recordingId: String,
        partIndex: Int,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        val rawText = runCatching { playlistFile.readText(Charsets.UTF_8) }.getOrNull() ?: run {
            writeErrorJson(output, 500, "Failed reading HLS playlist")
            return
        }
        val rewritten = rewriteLocalHlsPlaylist(
            manifestText = rawText,
            baseDir = baseDir,
            currentPlaylistDirRel = currentPlaylistDirRel,
            recordingId = recordingId,
            partIndex = partIndex,
            allowLoopback = allowLoopback,
        )
        val bytes = rewritten.toByteArray(Charsets.UTF_8)
        val range = parseByteRange(rangeHeader, bytes.size.toLong())
        if (range == null) {
            writeRangeNotSatisfiable(output, bytes.size.toLong())
            return
        }
        val (start, end, partial) = range
        val len = if (bytes.isEmpty()) 0L else (end - start + 1L)
        val extra = if (partial) "Content-Range: bytes $start-$end/${bytes.size}\r\n" else ""
        writeHeaders(
            output = output,
            code = if (partial) 206 else 200,
            reason = if (partial) "Partial Content" else "OK",
            contentType = "application/vnd.apple.mpegurl; charset=utf-8",
            contentLength = len,
            extraHeaders = "Accept-Ranges: bytes\r\n$extra",
        )
        if (!headOnly && len > 0L) {
            output.write(bytes, start.toInt(), len.toInt())
        }
        output.flush()
    }

    private fun streamLocalFile(file: File, rangeHeader: String?, headOnly: Boolean, output: OutputStream) {
        val totalLen = file.length()
        val range = parseByteRange(rangeHeader, totalLen)
        if (range == null) {
            writeRangeNotSatisfiable(output, totalLen)
            return
        }
        val (start, end, partial) = range
        val len = if (totalLen == 0L) 0L else (end - start + 1L)
        val mime = mimeTypeForMediaFile(file)
        val extra = if (partial) "Content-Range: bytes $start-$end/$totalLen\r\n" else ""
        writeHeaders(
            output = output,
            code = if (partial) 206 else 200,
            reason = if (partial) "Partial Content" else "OK",
            contentType = mime,
            contentLength = len,
            extraHeaders = "Accept-Ranges: bytes\r\n$extra",
        )
        if (!headOnly && len > 0L) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(64 * 1024)
                var remaining = len
                while (remaining > 0L) {
                    val n = raf.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    remaining -= n
                }
            }
        }
        output.flush()
    }

    private fun writeRangeNotSatisfiable(output: OutputStream, totalLen: Long) {
        writeHeaders(
            output = output,
            code = 416,
            reason = "Range Not Satisfiable",
            contentType = "text/plain",
            contentLength = 0L,
            extraHeaders = "Content-Range: bytes */$totalLen\r\n",
        )
        output.flush()
    }

    override fun close() {
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        scope.cancel()
        workerPool.shutdownNow()
        streamPool.shutdownNow()
        runCatching { workerPool.awaitTermination(2, TimeUnit.SECONDS) }
        runCatching { streamPool.awaitTermination(2, TimeUnit.SECONDS) }
        synchronized(dbLock) {
            runCatching { sharedDb?.close() }
            sharedDb = null
        }
    }

    private data class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private sealed class ParseResult {
        data class Ok(val request: HttpRequest) : ParseResult()
        data class Error(val statusCode: Int, val message: String) : ParseResult()
    }

    private fun applyRemainingReadTimeout(
        socket: Socket?,
        deadlineNs: Long,
        input: BufferedInputStream,
    ): Boolean {
        if (deadlineNs == Long.MAX_VALUE || input.available() > 0) return true
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
        if (remainingMs <= 0L) return false
        socket?.soTimeout = remainingMs.coerceIn(1L, REQUEST_READ_DEADLINE_MS).toInt()
        return true
    }

    private fun readHttpRequest(
        input: BufferedInputStream,
        socket: Socket? = null,
        requestDeadlineNs: Long = Long.MAX_VALUE,
        peerCertFingerprint: String? = null,
    ): ParseResult {
        val headerBuf = ByteArrayOutputStream()
        var foundEnd = false
        var b0 = 0
        var b1 = 0
        var b2 = 0
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            if (!applyRemainingReadTimeout(socket, requestDeadlineNs, input)) {
                return ParseResult.Error(408, "Request Timeout")
            }
            val b = try {
                input.read()
            } catch (_: java.net.SocketTimeoutException) {
                return ParseResult.Error(408, "Request Timeout")
            }
            if (b < 0) return ParseResult.Error(400, "Bad HTTP request")
            headerBuf.write(b)
            if (b0 == '\r'.code && b1 == '\n'.code && b2 == '\r'.code && b == '\n'.code) {
                foundEnd = true
                break
            }
            b0 = b1
            b1 = b2
            b2 = b
        }
        if (!foundEnd) {
            return ParseResult.Error(431, "Request Header Fields Too Large")
        }
        val lines = headerBuf.toString(Charsets.ISO_8859_1).split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return ParseResult.Error(400, "Bad HTTP request")
        if (requestLine.size < 2) return ParseResult.Error(400, "Bad HTTP request")
        val method = requestLine[0].uppercase(Locale.ROOT)
        val target = requestLine[1]
        val pathOnly = target.substringBefore('?')
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] = line.substring(idx + 1).trim()
            }
        }
        val rawLengthHeader = headers["content-length"]
        val contentLength = if (rawLengthHeader != null) {
            val parsedLen = rawLengthHeader.toLongOrNull()
            if (parsedLen == null || parsedLen < 0L) {
                return ParseResult.Error(400, "Invalid Content-Length")
            }
            if (parsedLen > MAX_BODY_BYTES) {
                return ParseResult.Error(413, "Payload Too Large")
            }
            if (pathOnly == "/api/dvr/pair" && parsedLen > MAX_PAIR_BODY_BYTES) {
                return ParseResult.Error(413, "Payload Too Large")
            }
            if (pathOnly == "/api/dvr/probe" && parsedLen > 0L) {
                return ParseResult.Error(413, "Payload Too Large")
            }
            parsedLen.toInt()
        } else {
            0
        }
        // Reject unauthenticated requests BEFORE allocating body buffers or waiting on slow request bodies.
        if (pathOnly != "/api/dvr/probe" && pathOnly != "/api/dvr/pair") {
            if (!isAuthorized(headers, peerCertFingerprint)) {
                return ParseResult.Error(401, "Unauthorized companion client")
            }
        }
        val body = if (contentLength == 0) ByteArray(0) else ByteArray(contentLength)
        var off = 0
        while (off < contentLength) {
            if (!applyRemainingReadTimeout(socket, requestDeadlineNs, input)) {
                return ParseResult.Error(408, "Request Timeout")
            }
            val r = try {
                input.read(body, off, contentLength - off)
            } catch (_: java.net.SocketTimeoutException) {
                return ParseResult.Error(408, "Request Timeout")
            }
            if (r < 0) return ParseResult.Error(400, "Truncated request body")
            off += r
        }
        return ParseResult.Ok(HttpRequest(method, target, headers, body))
    }

    private fun writeErrorJson(
        output: OutputStream,
        code: Int,
        errorMessage: String,
        reason: DvrScheduleErrorReason? = null,
    ) {
        writeJsonResponse(
            output,
            code,
            json.encodeToString(
                CompanionErrorDto.serializer(),
                CompanionErrorDto(error = errorMessage, code = reason?.name),
            ),
        )
    }

    private fun writeJsonResponse(
        output: OutputStream,
        code: Int,
        jsonBody: String,
        extraHeaders: String = "",
    ) {
        val reason = when (code) {
            200 -> "OK"
            201 -> "Created"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            408 -> "Request Timeout"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        writeHeaders(output, code, reason, "application/json; charset=utf-8", bytes.size.toLong(), extraHeaders)
        output.write(bytes)
        output.flush()
    }

    private fun writeHeaders(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        contentLength: Long,
        extraHeaders: String = "",
    ) {
        val hdr = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: $contentLength\r\n" +
            "Connection: close\r\n" +
            extraHeaders +
            "\r\n"
        output.write(hdr.toByteArray(Charsets.ISO_8859_1))
    }

    private fun parseQueryParams(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else {
                val value = runCatching { java.net.URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8) }
                    .getOrElse { pair.substring(idx + 1) }
                pair.substring(0, idx) to value
            }
        }.toMap()
    }

    companion object {
        private const val NAS_LEAD_CACHE_MS = 60_000L
        const val DEFAULT_PORT = 44789
        const val MAX_HEADER_BYTES = 64 * 1024
        const val MAX_BODY_BYTES = 4 * 1024 * 1024L
        const val MAX_PAIR_BODY_BYTES = 16 * 1024L
        const val HEADER_READ_DEADLINE_MS = 10_000L
        const val REQUEST_READ_DEADLINE_MS = HEADER_READ_DEADLINE_MS
        private const val ACTIVE_STOP_WAIT_MS = 5_000L
        private const val MAX_PAIR_FAILURES = 5
        private const val PAIR_WINDOW_MS = 60_000L
        private const val PAIR_LOCKOUT_MS = 300_000L

        private val ACTIVE_OR_PENDING_STATUSES = setOf(Recording.ACTIVE, Recording.SCHEDULED, Recording.DELETING)
        private val PROTECTED_SAVED_STATUSES = setOf(Recording.COMPLETE, Recording.PARTIAL)
        private val NON_REPLACEABLE_STATUSES = ACTIVE_OR_PENDING_STATUSES + PROTECTED_SAVED_STATUSES

        private val NON_ALNUM_RE = Regex("[^a-z0-9]+")
        private val EXPLICIT_SCHEME_RE = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
        private val URI_ATTR_RE = Regex("""URI="([^"]*)"""", RegexOption.IGNORE_CASE)
        private val DRIVE_PREFIX_RE = Regex("""^[A-Za-z]:.*""")

        private fun parsePartIndexParam(raw: String?): Int? {
            if (raw == null) return 0
            return raw.toIntOrNull()?.takeIf { it >= 0 }
        }

        private fun peakConcurrentInWindow(
            intervals: List<Pair<Long, Long>>,
            windowStartMs: Long,
            windowEndMs: Long,
        ): Int {
            if (windowEndMs <= windowStartMs || intervals.isEmpty()) return 0
            val events = ArrayList<Pair<Long, Int>>(intervals.size * 2)
            for ((s, e) in intervals) {
                if (s < windowEndMs && windowStartMs < e) {
                    events.add(maxOf(s, windowStartMs) to 1)
                    events.add(minOf(e, windowEndMs) to -1)
                }
            }
            if (events.isEmpty()) return 0
            events.sortWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { it.second })
            var active = 0
            var peak = 0
            for ((_, delta) in events) {
                active += delta
                if (active > peak) peak = active
            }
            return peak
        }

        internal val ALLOWED_HLS_MEDIA_EXTENSIONS: Set<String> = setOf(
            "m3u8",
            "ts",
            "m4s",
            "mp4",
            "m4a",
            "m4v",
            "aac",
            "vtt",
            "srt",
            "key",
            "bin",
        )

        private val SENSITIVE_AUTH_HEADERS: Set<String> = setOf(
            "authorization",
            "proxy-authorization",
            "cookie",
            "cookie2",
            "set-cookie",
            "x-api-key",
            "x-auth-token",
            "x-plex-token",
            "x-emby-token",
            "x-emby-authorization",
            "x-mediabrowser-token",
            "x-access-token",
            "x-session-token",
        )

        private fun normalizeTitle(raw: String): String =
            raw.trim().lowercase(Locale.ROOT).replace(NON_ALNUM_RE, " ").trim()

        private fun normalizeHexFingerprint(raw: String): String =
            raw.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)

        internal fun mimeTypeForMediaFile(file: File): String = when (file.extension.lowercase(Locale.ROOT)) {
            "m3u8" -> "application/vnd.apple.mpegurl; charset=utf-8"
            "ts" -> "video/mp2t"
            "m4s" -> "video/iso.segment"
            "mp4", "m4a", "m4v" -> "video/mp4"
            "aac" -> "audio/aac"
            "vtt" -> "text/vtt; charset=utf-8"
            "srt" -> "application/x-subrip; charset=utf-8"
            "key", "bin" -> "application/octet-stream"
            else -> "application/octet-stream"
        }

        internal fun isSameOrigin(urlA: String, urlB: String): Boolean {
            val a = urlA.trim().toParsedHttpUrlOrNull() ?: return false
            val b = urlB.trim().toParsedHttpUrlOrNull() ?: return false
            val hostA = a.host.trim().trimEnd('.').removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
            val hostB = b.host.trim().trimEnd('.').removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
            return a.scheme.equals(b.scheme, ignoreCase = true) &&
                hostA == hostB &&
                a.port == b.port
        }

        internal fun filterForwardHeadersForOrigin(
            targetUrl: String,
            allowedOriginUrl: String,
            headers: Map<String, String>,
        ): Map<String, String> {
            if (headers.isEmpty()) return emptyMap()
            val sameOrigin = isSameOrigin(targetUrl, allowedOriginUrl)
            val out = LinkedHashMap<String, String>(headers.size)
            for ((k, v) in headers) {
                val low = k.trim().lowercase(Locale.ROOT)
                val sensitive = low in SENSITIVE_AUTH_HEADERS ||
                    "auth" in low || "token" in low || "cookie" in low || "secret" in low
                if (!sameOrigin && sensitive) continue
                out[k] = v
            }
            return out
        }

        private fun decodePercentPathStrict(raw: String): String? {
            if ('%' !in raw) return raw
            val bytes = ArrayList<Byte>(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '%') {
                    if (i + 2 >= raw.length) return null
                    val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                    val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                    val b = ((hi shl 4) or lo).toByte()
                    if (b == 0.toByte()) return null
                    bytes.add(b)
                    i += 3
                } else {
                    for (b in ch.toString().toByteArray(Charsets.UTF_8)) bytes.add(b)
                    i++
                }
            }
            return runCatching {
                bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
            }.getOrNull()
        }

        /**
         * Resolves a relative HLS sibling path against [baseDir] + [currentDirRel], validating that
         * the canonicalized path remains strictly inside [baseDir] and uses an allowlisted media/HLS extension.
         */
        internal fun resolveContainedMediaFile(
            baseDir: File,
            currentDirRel: String,
            rawRelativeUri: String,
        ): Pair<File, String>? {
            val cleanQueryless = rawRelativeUri.trim().substringBefore('?').substringBefore('#')
            if (cleanQueryless.isEmpty()) return null
            if (cleanQueryless.any { it.code < 0x20 || it == '\u007F' }) return null
            val decoded = decodePercentPathStrict(cleanQueryless) ?: return null
            if (decoded.isEmpty() || decoded.startsWith("/") || '\\' in decoded) return null
            if (DRIVE_PREFIX_RE.matches(decoded)) return null

            val baseCanonical = runCatching { baseDir.canonicalFile }.getOrNull() ?: return null
            val basePath = baseCanonical.toPath().normalize()
            val currentDir = if (currentDirRel.isBlank()) {
                baseCanonical
            } else {
                File(baseCanonical, currentDirRel)
            }
            val candidateCanonical = runCatching { File(currentDir, decoded).canonicalFile }.getOrNull() ?: return null
            val candidatePath = candidateCanonical.toPath().normalize()
            if (!candidatePath.startsWith(basePath) || candidatePath == basePath) return null

            val ext = candidateCanonical.extension.lowercase(Locale.ROOT)
            if (ext !in ALLOWED_HLS_MEDIA_EXTENSIONS) return null

            val rel = basePath.relativize(candidatePath).toString().replace('\\', '/')
            if (rel.isEmpty() || rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
                return null
            }
            return candidateCanonical to rel
        }

        internal fun rewriteLocalHlsPlaylist(
            manifestText: String,
            baseDir: File,
            currentPlaylistDirRel: String,
            recordingId: String,
            partIndex: Int,
            allowLoopback: Boolean = false,
        ): String {
            val encodedId = java.net.URLEncoder.encode(recordingId, Charsets.UTF_8).replace("+", "%20")
            return rewriteHlsLines(manifestText) { rawUri ->
                rewriteLocalPlaylistUri(
                    rawUri = rawUri,
                    baseDir = baseDir,
                    currentPlaylistDirRel = currentPlaylistDirRel,
                    encodedId = encodedId,
                    partIndex = partIndex,
                    allowLoopback = allowLoopback,
                )
            }
        }

        internal fun rewriteRemoteHlsPlaylist(
            manifestText: String,
            playlistBaseUrl: String,
            allowedOriginUrl: String,
            rewriteSameOriginTarget: (String) -> String,
        ): String {
            val base = playlistBaseUrl.trim().toParsedHttpUrlOrNull() ?: return manifestText
            return rewriteHlsLines(manifestText) { rawUri ->
                val trimmed = rawUri.trim()
                if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) {
                    return@rewriteHlsLines null
                }
                val schemeMatch = EXPLICIT_SCHEME_RE.find(trimmed)
                if (schemeMatch != null) {
                    val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
                    if (scheme != "http" && scheme != "https") return@rewriteHlsLines null
                }
                val resolved = base.resolve(trimmed) ?: return@rewriteHlsLines null
                val resolvedStr = resolved.toString()
                if (!StreamUrlResolver.isSafeHttpUrl(resolvedStr) && !StreamUrlResolver.isLoopbackHttpUrl(resolvedStr)) {
                    return@rewriteHlsLines null
                }
                if (isSameOrigin(resolvedStr, allowedOriginUrl)) {
                    rewriteSameOriginTarget(resolvedStr)
                } else {
                    // Cross-origin URL: canonicalize without userinfo and never forward Companion auth.
                    resolved.newBuilder().username("").password("").build().toString()
                }
            }
        }

        private fun rewriteHlsLines(
            manifestText: String,
            uriRewriter: (String) -> String?,
        ): String {
            val lines = manifestText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            val out = ArrayList<String>(lines.size)
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) {
                    out.add(line)
                    continue
                }
                if (trimmed.startsWith("#")) {
                    if (trimmed.contains("URI=\"", ignoreCase = true)) {
                        val rewrittenTag = URI_ATTR_RE.replace(line) { mr ->
                            val rawUri = mr.groupValues[1]
                            val rewritten = uriRewriter(rawUri)
                            if (rewritten != null) "URI=\"$rewritten\"" else "URI=\"\""
                        }
                        out.add(rewrittenTag)
                    } else {
                        out.add(line)
                    }
                } else {
                    val rewritten = uriRewriter(trimmed)
                    if (rewritten != null) {
                        out.add(rewritten)
                    }
                }
            }
            return out.joinToString("\n")
        }

        private fun rewriteLocalPlaylistUri(
            rawUri: String,
            baseDir: File,
            currentPlaylistDirRel: String,
            encodedId: String,
            partIndex: Int,
            allowLoopback: Boolean,
        ): String? {
            val trimmed = rawUri.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
            val schemeMatch = EXPLICIT_SCHEME_RE.find(trimmed)
            if (schemeMatch != null) {
                val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") return null
                val ok = StreamUrlResolver.isSafeHttpUrl(trimmed) || (allowLoopback && StreamUrlResolver.isLoopbackHttpUrl(trimmed))
                return if (ok) trimmed else null
            }
            val (_, canonicalRel) = resolveContainedMediaFile(
                baseDir = baseDir,
                currentDirRel = currentPlaylistDirRel,
                rawRelativeUri = trimmed,
            ) ?: return null
            val encodedPath = canonicalRel.split('/').joinToString("/") { seg ->
                java.net.URLEncoder.encode(seg, Charsets.UTF_8).replace("+", "%20")
            }
            return "/api/dvr/recordings/$encodedId/stream/$encodedPath?part=$partIndex"
        }

        internal fun parseByteRange(rangeHeader: String?, totalLen: Long): Triple<Long, Long, Boolean>? {
            if (rangeHeader.isNullOrBlank()) {
                return Triple(0L, (totalLen - 1L).coerceAtLeast(0L), false)
            }
            if (!rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                return Triple(0L, (totalLen - 1L).coerceAtLeast(0L), false)
            }
            if (totalLen <= 0L) return null
            val spec = rangeHeader.substringAfter('=').substringBefore(',').trim()
            if ('-' !in spec) return null
            val startStr = spec.substringBefore('-').trim()
            val endStr = spec.substringAfter('-', "").trim()
            if (startStr.isEmpty() && endStr.isEmpty()) return null

            val start: Long
            val end: Long
            if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                start = (totalLen - suffix).coerceAtLeast(0L)
                end = totalLen - 1L
            } else {
                val parsedStart = startStr.toLongOrNull() ?: return null
                if (parsedStart < 0L || parsedStart >= totalLen) return null
                start = parsedStart
                if (endStr.isEmpty()) {
                    end = totalLen - 1L
                } else {
                    val parsedEnd = endStr.toLongOrNull() ?: return null
                    if (parsedEnd < start) return null
                    end = parsedEnd.coerceAtMost(totalLen - 1L)
                }
            }
            return Triple(start, end, true)
        }
    }
}
