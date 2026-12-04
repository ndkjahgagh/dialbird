package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.windows.PairedCompanionClient
import com.dialbird.app.data.windows.WindowsCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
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
import java.util.concurrent.Executors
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
    val originDevice: String = "LAN Companion",
)

@Serializable
data class CompanionRecordingDto(
    val id: String,
    val channelId: String,
    val sourceId: String,
    val channelTitle: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val status: String,
    val detail: String,
    val smbRelativePath: String? = null,
    val localBytes: Long = 0L,
    val streamReady: Boolean = false,
)

@Serializable
data class CompanionStatusDto(
    val ok: Boolean,
    val app: String = "DialbirdDvrAgent",
    val packaged: Boolean,
    val activeCount: Int,
    val scheduledCount: Int,
    val serverFingerprint: String,
)

/**
 * TLS/mTLS REST API server hosted inside `dialbird-dvr-agent.exe --daemon` so paired LAN
 * clients (iPhone / iPad / Apple TV in Phase 4) can inspect status, schedule/list/cancel/delete
 * DVR recordings, and stream recorded parts (local disk or SMB NAS) while the desktop UI is closed.
 */
class LanDvrCompanionServer(
    private val paths: WindowsPlatformPaths,
    private val scheduler: WindowsTaskScheduler = WindowsTaskScheduler(paths),
    private val bindAddress: InetAddress = InetAddress.getByName("0.0.0.0"),
    private val requestedPort: Int = DEFAULT_PORT,
    private val allowLoopback: Boolean = false,
    private val scheduleWindowsTasks: Boolean = true,
) : Closeable {

    private val tlsKeyStore = WindowsTlsKeyStore(paths).registerGlobally()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val workerPool = Executors.newCachedThreadPool { r ->
        Thread(r, "dialbird-companion-worker").apply { isDaemon = true }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

    fun pairingSecret(): String = tlsKeyStore.getOrCreateCompanionPairingSecret()

    fun start(): Int {
        paths.ensureDirectories()
        tlsKeyStore.registerGlobally()
        pairingSecret()

        val identityBindAddr = if (bindAddress.isAnyLocalAddress) null else bindAddress
        val (privateKey, chain) = PairingTls.loadOrCreateCompanionServerIdentity(bindAddress = identityBindAddr)
        fingerprint = PairingTls.certificateFingerprint(chain.first())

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
                workerPool.execute {
                    handleConnection(client)
                }
            }
        }
        return port
    }

    private fun handleConnection(socket: SSLSocket) {
        socket.use { ssl ->
            ssl.soTimeout = 15_000
            runCatching { ssl.startHandshake() }.onFailure { return }
            val peerCertFingerprint = runCatching {
                val certs = ssl.session.peerCertificates
                val x509 = certs.firstOrNull() as? X509Certificate
                x509?.let { PairingTls.certificateFingerprint(it) }
            }.getOrNull()

            val input = BufferedInputStream(ssl.inputStream, 16 * 1024)
            val output = ssl.outputStream

            val req = readHttpRequest(input) ?: run {
                writeJsonResponse(output, 400, """{"ok":false,"error":"Bad HTTP request"}""")
                return
            }

            val pathOnly = req.target.substringBefore('?')
            val queryParams = parseQueryParams(req.target.substringAfter('?', ""))

            when {
                req.method == "GET" && pathOnly == "/api/dvr/probe" -> {
                    writeJsonResponse(output, 200, """{"ok":true,"app":"DialbirdDvrAgent","fingerprint":"$fingerprint"}""")
                }
                req.method == "POST" && pathOnly == "/api/dvr/pair" -> {
                    handlePair(req, peerCertFingerprint, output)
                }
                else -> {
                    if (!isAuthorized(req.headers, peerCertFingerprint)) {
                        writeJsonResponse(output, 401, """{"ok":false,"error":"Unauthorized companion client"}""")
                        return
                    }
                    routeAuthenticated(req, pathOnly, queryParams, output)
                }
            }
        }
    }

    private fun isAuthorized(headers: Map<String, String>, peerCertFp: String?): Boolean {
        val clients = tlsKeyStore.listPairedClients()
        if (clients.isEmpty()) return false
        if (peerCertFp != null && clients.any { it.certSha256Fingerprint.equals(peerCertFp, ignoreCase = true) }) {
            return true
        }
        val auth = headers["authorization"].orEmpty()
        if (auth.startsWith("Bearer ", ignoreCase = true)) {
            val token = auth.substring(7).trim()
            if (token.isNotEmpty()) {
                val tokenBytes = token.toByteArray(Charsets.UTF_8)
                return clients.any {
                    MessageDigest.isEqual(it.bearerToken.toByteArray(Charsets.UTF_8), tokenBytes)
                }
            }
        }
        return false
    }

    private fun handlePair(
        req: HttpRequest,
        peerCertFingerprint: String?,
        output: OutputStream,
    ) {
        val parsed = runCatching {
            if (req.body.isNotEmpty()) json.decodeFromString(CompanionPairRequest.serializer(), req.body.toString(Charsets.UTF_8))
            else CompanionPairRequest()
        }.getOrElse {
            writeJsonResponse(output, 400, """{"ok":false,"error":"Invalid pair payload"}""")
            return
        }
        val supplied = req.headers["x-dialbird-pair-secret"]?.takeIf { it.isNotBlank() } ?: parsed.pairSecret
        val expected = pairingSecret()
        if (supplied.isBlank() ||
            !MessageDigest.isEqual(supplied.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
        ) {
            writeJsonResponse(output, 403, """{"ok":false,"error":"Invalid pairing secret"}""")
            return
        }
        val tokenBytes = ByteArray(24).also(SecureRandom()::nextBytes)
        val bearer = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        val client = PairedCompanionClient(
            clientId = UUID.randomUUID().toString(),
            label = parsed.label.ifBlank { "Companion" }.take(64),
            certSha256Fingerprint = peerCertFingerprint,
            bearerToken = bearer,
            createdAtMs = System.currentTimeMillis(),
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

    private fun routeAuthenticated(
        req: HttpRequest,
        path: String,
        query: Map<String, String>,
        output: OutputStream,
    ) {
        when {
            req.method == "GET" && path == "/api/dvr/status" -> {
                val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                try {
                    val all = runBlocking { db.recordingDao().getAll() }
                    val status = CompanionStatusDto(
                        ok = true,
                        packaged = paths.isPackaged,
                        activeCount = all.count { it.status == Recording.ACTIVE },
                        scheduledCount = all.count { it.status == Recording.SCHEDULED },
                        serverFingerprint = fingerprint,
                    )
                    writeJsonResponse(output, 200, json.encodeToString(CompanionStatusDto.serializer(), status))
                } finally {
                    db.close()
                }
            }
            req.method == "GET" && path == "/api/dvr/recordings" -> {
                val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
                val prefs = WindowsPreferencesStore(paths)
                try {
                    val all = runBlocking { db.recordingDao().getAll() }
                    val dtos = all.map { rec ->
                        val localBytes = WindowsRecordingStorage.localMediaBytes(rec, paths, prefs)
                        val ready = localBytes >= Recording.MIN_VALID_TS_BYTES || !rec.smbRelativePath.isNullOrBlank()
                        CompanionRecordingDto(
                            id = rec.id,
                            channelId = rec.channelId,
                            sourceId = rec.sourceId,
                            channelTitle = rec.channelTitle,
                            title = rec.title,
                            startMs = rec.startMs,
                            endMs = rec.endMs,
                            status = rec.status,
                            detail = rec.detail,
                            smbRelativePath = rec.smbRelativePath,
                            localBytes = localBytes,
                            streamReady = ready,
                        )
                    }
                    writeJsonResponse(
                        output,
                        200,
                        json.encodeToString(kotlinx.serialization.builtins.ListSerializer(CompanionRecordingDto.serializer()), dtos),
                    )
                } finally {
                    db.close()
                }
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
                handleDelete(id, output)
            }
            req.method == "GET" && path.startsWith("/api/dvr/recordings/") && path.endsWith("/stream") -> {
                val id = path.removePrefix("/api/dvr/recordings/").removeSuffix("/stream").trim('/')
                val partIdx = query["part"]?.toIntOrNull() ?: 0
                handleStream(id, partIdx, req.headers["range"], output)
            }
            else -> {
                writeJsonResponse(output, 404, """{"ok":false,"error":"Not found"}""")
            }
        }
    }

    private fun handleSchedule(req: HttpRequest, output: OutputStream) {
        val body = runCatching {
            json.decodeFromString(CompanionScheduleRequest.serializer(), req.body.toString(Charsets.UTF_8))
        }.getOrNull() ?: run {
            writeJsonResponse(output, 400, """{"ok":false,"error":"Invalid schedule payload"}""")
            return
        }
        if (body.channelId.isBlank() || body.sourceId.isBlank() || body.title.isBlank() || body.endMs <= body.startMs) {
            writeJsonResponse(output, 400, """{"ok":false,"error":"Missing channelId, sourceId, title, or valid window"}""")
            return
        }
        val id = body.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val rec = Recording(
            id = id,
            channelId = body.channelId,
            sourceId = body.sourceId,
            channelTitle = body.channelTitle.ifBlank { body.channelId },
            groupKey = body.groupKey,
            feedKey = body.feedKey,
            title = body.title,
            startMs = body.startMs,
            endMs = body.endMs,
            status = Recording.SCHEDULED,
            detail = "Scheduled via LAN Companion",
            prePaddingMinutes = body.prePaddingMinutes,
            postPaddingMinutes = body.postPaddingMinutes,
            detailCode = RecordingDetailCodes.SCHEDULED,
            originDevice = body.originDevice,
        )
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        try {
            runBlocking { db.recordingDao().upsert(rec) }
        } finally {
            db.close()
        }
        if (scheduleWindowsTasks) {
            scheduler.scheduleRecordingTask(
                recordingId = rec.id,
                startEpochMs = rec.startMs,
                allowLoopback = allowLoopback,
            )
        }
        val dto = CompanionRecordingDto(
            id = rec.id,
            channelId = rec.channelId,
            sourceId = rec.sourceId,
            channelTitle = rec.channelTitle,
            title = rec.title,
            startMs = rec.startMs,
            endMs = rec.endMs,
            status = rec.status,
            detail = rec.detail,
        )
        writeJsonResponse(output, 201, json.encodeToString(CompanionRecordingDto.serializer(), dto))
    }

    private fun handleCancel(id: String, output: OutputStream) {
        if (id.isBlank()) {
            writeJsonResponse(output, 400, """{"ok":false,"error":"Invalid recording id"}""")
            return
        }
        if (scheduleWindowsTasks) {
            scheduler.deleteRecordingTask(id)
        }
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val prefs = WindowsPreferencesStore(paths)
        try {
            val existing = runBlocking { db.recordingDao().find(id) }
            if (existing == null) {
                writeJsonResponse(output, 404, """{"ok":false,"error":"Recording not found"}""")
                return
            }
            when (existing.status) {
                Recording.SCHEDULED -> {
                    runBlocking {
                        db.recordingDao().transitionWithCode(
                            id = id,
                            expected = Recording.SCHEDULED,
                            next = Recording.FAILED,
                            detail = "Cancelled by LAN Companion",
                            detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                        )
                    }
                }
                Recording.ACTIVE -> {
                    val hasMedia = WindowsRecordingStorage.hasLocalMediaParts(existing, paths, prefs) ||
                        !existing.smbRelativePath.isNullOrBlank()
                    val nextStatus = if (hasMedia) Recording.PARTIAL else Recording.FAILED
                    runBlocking {
                        db.recordingDao().transitionWithCode(
                            id = id,
                            expected = Recording.ACTIVE,
                            next = nextStatus,
                            detail = "Stopped by LAN Companion",
                            detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                        )
                    }
                }
            }
            writeJsonResponse(output, 200, """{"ok":true,"id":"$id"}""")
        } finally {
            db.close()
        }
    }

    private fun handleDelete(id: String, output: OutputStream) {
        if (id.isBlank()) {
            writeJsonResponse(output, 400, """{"ok":false,"error":"Invalid recording id"}""")
            return
        }
        if (scheduleWindowsTasks) {
            scheduler.deleteRecordingTask(id)
        }
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val prefs = WindowsPreferencesStore(paths)
        val creds = WindowsCredentialStore(paths)
        try {
            val dao = db.recordingDao()
            val existing = runBlocking { dao.find(id) }
            if (existing == null) {
                writeJsonResponse(output, 404, """{"ok":false,"error":"Recording not found"}""")
                return
            }
            if (existing.status == Recording.ACTIVE) {
                runBlocking {
                    dao.transitionWithCode(
                        id = id,
                        expected = Recording.ACTIVE,
                        next = Recording.PARTIAL,
                        detail = "Deleted via LAN Companion",
                        detailCode = RecordingDetailCodes.STOPPED_BY_USER,
                    )
                }
            }
            val claimed = runBlocking { dao.claimDeleting(id) }
            if (claimed == 0 && existing.status != Recording.DELETING) {
                writeJsonResponse(output, 409, """{"ok":false,"error":"Recording busy"}""")
                return
            }
            WindowsRecordingStorage.deleteLocalMedia(existing, paths, prefs)
            existing.smbRelativePath?.takeIf { it.isNotBlank() }?.let { rel ->
                val smbCfg: SmbDvrConfig = creds.getSmbDvrConfig()
                if (smbCfg.isConfigured) {
                    runCatching { SmbRecordingStorage.deleteRecordingResult(smbCfg, rel) }
                    runCatching { SmbSharedDvrIndex.removeRecording(smbCfg, id) }
                }
            }
            runBlocking { dao.deleteIdle(id) }
            writeJsonResponse(output, 200, """{"ok":true,"id":"$id"}""")
        } finally {
            db.close()
        }
    }

    private fun handleStream(
        id: String,
        partIndex: Int,
        rangeHeader: String?,
        output: OutputStream,
    ) {
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val prefs = WindowsPreferencesStore(paths)
        val creds = WindowsCredentialStore(paths)
        val rec = try {
            runBlocking { db.recordingDao().find(id) }
        } finally {
            db.close()
        } ?: run {
            writeJsonResponse(output, 404, """{"ok":false,"error":"Recording not found"}""")
            return
        }

        val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(rec, paths, prefs)
        val targetFile: File? = localFiles.getOrNull(partIndex) ?: localFiles.firstOrNull()
        if (targetFile != null && targetFile.isFile) {
            streamLocalFile(targetFile, rangeHeader, output)
            return
        }

        val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() }
        val smbConfig = creds.getSmbDvrConfig()
        if (rel != null && smbConfig.isConfigured) {
            runCatching {
                SmbRecordingStorage.openReadSession(smbConfig, rel).use { session ->
                    val totalLen = session.fileLength
                    val (start, end, partial) = parseByteRange(rangeHeader, totalLen)
                    if (start >= totalLen && totalLen > 0L) {
                        writeHeaders(output, 416, "Range Not Satisfiable", "text/plain", 0L, "Content-Range: bytes */$totalLen\r\n")
                        return
                    }
                    val len = if (totalLen == 0L) 0L else (end - start + 1L)
                    val extra = if (partial) "Content-Range: bytes $start-$end/$totalLen\r\n" else ""
                    writeHeaders(
                        output = output,
                        code = if (partial) 206 else 200,
                        reason = if (partial) "Partial Content" else "OK",
                        contentType = "video/mp2t",
                        contentLength = len,
                        extraHeaders = "Accept-Ranges: bytes\r\n$extra",
                    )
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
                    output.flush()
                }
            }.onFailure {
                writeJsonResponse(output, 502, """{"ok":false,"error":"SMB read error"}""")
            }
            return
        }

        writeJsonResponse(output, 404, """{"ok":false,"error":"No recorded media available"}""")
    }

    private fun streamLocalFile(file: File, rangeHeader: String?, output: OutputStream) {
        val totalLen = file.length()
        val (start, end, partial) = parseByteRange(rangeHeader, totalLen)
        if (start >= totalLen && totalLen > 0L) {
            writeHeaders(output, 416, "Range Not Satisfiable", "text/plain", 0L, "Content-Range: bytes */$totalLen\r\n")
            return
        }
        val len = if (totalLen == 0L) 0L else (end - start + 1L)
        val mime = if (file.extension.equals("m3u8", ignoreCase = true)) "application/vnd.apple.mpegurl" else "video/mp2t"
        val extra = if (partial) "Content-Range: bytes $start-$end/$totalLen\r\n" else ""
        writeHeaders(
            output = output,
            code = if (partial) 206 else 200,
            reason = if (partial) "Partial Content" else "OK",
            contentType = mime,
            contentLength = len,
            extraHeaders = "Accept-Ranges: bytes\r\n$extra",
        )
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
            output.flush()
        }
    }

    private fun parseByteRange(rangeHeader: String?, totalLen: Long): Triple<Long, Long, Boolean> {
        if (totalLen <= 0L || rangeHeader.isNullOrBlank() || !rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            return Triple(0L, (totalLen - 1L).coerceAtLeast(0L), false)
        }
        val spec = rangeHeader.substringAfter('=').substringBefore(',').trim()
        val startStr = spec.substringBefore('-').trim()
        val endStr = spec.substringAfter('-', "").trim()
        val start = if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: 0L
            (totalLen - suffix).coerceAtLeast(0L)
        } else {
            startStr.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        }
        val end = if (startStr.isEmpty() || endStr.isEmpty()) {
            totalLen - 1L
        } else {
            (endStr.toLongOrNull() ?: (totalLen - 1L)).coerceAtMost(totalLen - 1L)
        }
        return Triple(start, end.coerceAtLeast(start), true)
    }

    override fun close() {
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        scope.cancel()
        workerPool.shutdownNow()
    }

    private data class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var prev = 0
        var crlfCount = 0
        while (headerBuf.size() < 64 * 1024) {
            val b = input.read()
            if (b < 0) return null
            headerBuf.write(b)
            if (b == '\n'.code) {
                crlfCount = if (prev == '\r'.code) crlfCount + 1 else crlfCount + 1
                if (headerBuf.size() >= 4) {
                    val arr = headerBuf.toByteArray()
                    val n = arr.size
                    if (arr[n - 4] == '\r'.code.toByte() && arr[n - 3] == '\n'.code.toByte() &&
                        arr[n - 2] == '\r'.code.toByte() && arr[n - 1] == '\n'.code.toByte()
                    ) {
                        break
                    }
                }
            }
            prev = b
        }
        val lines = headerBuf.toString(Charsets.ISO_8859_1).split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase(Locale.ROOT)
        val target = requestLine[1]
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] = line.substring(idx + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 4 * 1024 * 1024) ?: 0
        val body = ByteArray(contentLength)
        var off = 0
        while (off < contentLength) {
            val r = input.read(body, off, contentLength - off)
            if (r < 0) break
            off += r
        }
        return HttpRequest(method, target, headers, body.copyOf(off))
    }

    private fun writeJsonResponse(output: OutputStream, code: Int, jsonBody: String) {
        val reason = when (code) {
            200 -> "OK"
            201 -> "Created"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            502 -> "Bad Gateway"
            else -> "Error"
        }
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        writeHeaders(output, code, reason, "application/json; charset=utf-8", bytes.size.toLong())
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
            else pair.substring(0, idx) to java.net.URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8)
        }.toMap()
    }

    companion object {
        const val DEFAULT_PORT = 44789
    }
}
