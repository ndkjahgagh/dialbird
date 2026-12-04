package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.headers
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.TextContent
import io.ktor.http.contentLength
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import okio.Buffer
import okio.BufferedSource
import okio.EOFException
import okio.IOException
import okio.Source
import okio.Timeout
import okio.buffer
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.memcpy
import platform.posix.size_t
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6

private class AppleDnsCache(
    private val negativeTtlMs: Long = 15_000L,
    private val maxNegativeEntries: Int = 256,
) {
    private data class Entry(val addresses: List<ByteArray>, val expiresAtMs: Long)

    private val lock = SynchronizedObject()
    private val positive = LinkedHashMap<String, Entry>()
    private val negative = LinkedHashMap<String, Long>()

    @OptIn(ExperimentalForeignApi::class)
    fun lookup(hostname: String): List<ByteArray> {
        val cleanHost = hostname.trim()
        if (!StreamUrlResolver.isSafeHostString(cleanHost)) {
            throw IOException("Blocked unsafe host: $cleanHost")
        }
        DialbirdIpUtils.parseIpLiteralBytes(cleanHost)?.let { literalBytes ->
            if (DialbirdIpUtils.isBlockedSpecialAddressBytes(literalBytes)) {
                throw IOException("Host resolved exclusively to blocked special addresses: $cleanHost")
            }
            return listOf(literalBytes)
        }

        val cacheKey = cleanHost.lowercase()
        val now = Clock.System.now().toEpochMilliseconds()
        synchronized(lock) {
            val hit = positive[cacheKey]
            if (hit != null && hit.expiresAtMs > now && hit.addresses.isNotEmpty()) {
                return hit.addresses
            }
            val negUntil = negative[cacheKey]
            if (negUntil != null) {
                if (negUntil > now) {
                    throw IOException("Cached NXDOMAIN for host: $cleanHost")
                } else {
                    negative.remove(cacheKey)
                }
            }
        }

        val resolvedRaw = try {
            resolvePosix(cleanHost)
        } catch (e: IOException) {
            if (negativeTtlMs > 0L) {
                synchronized(lock) {
                    if (negative.size >= maxNegativeEntries) {
                        val expired = negative.entries.filter { it.value <= now }.map { it.key }
                        for (k in expired) negative.remove(k)
                        if (negative.size >= maxNegativeEntries) {
                            negative.entries.minByOrNull { it.value }?.key?.let { negative.remove(it) }
                        }
                    }
                    negative[cacheKey] = now + negativeTtlMs
                }
            }
            throw e
        }

        val safe = resolvedRaw.filter { !DialbirdIpUtils.isBlockedSpecialAddressBytes(it) }
        if (safe.isEmpty()) {
            throw IOException("Host resolved exclusively to blocked special addresses: $cleanHost")
        }
        val ordered = safe.sortedBy { if (it.size == 4) 0 else 1 }
        synchronized(lock) {
            negative.remove(cacheKey)
            if (positive.size >= 512) {
                val expired = positive.entries.filter { it.value.expiresAtMs <= now }.map { it.key }
                for (k in expired) positive.remove(k)
                if (positive.size >= 512) {
                    positive.entries.minByOrNull { it.value.expiresAtMs }?.key?.let { positive.remove(it) }
                }
            }
            positive[cacheKey] = Entry(ordered, now + 90_000L)
        }
        return ordered
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun resolvePosix(host: String): List<ByteArray> = memScoped {
        val hints = alloc<addrinfo>().apply {
            ai_family = AF_UNSPEC
            ai_socktype = SOCK_STREAM
        }
        val resultPtr = alloc<CPointerVar<addrinfo>>()
        val rc = getaddrinfo(host, null, hints.ptr, resultPtr.ptr)
        try {
            if (rc != 0 || resultPtr.value == null) {
                throw IOException("Unable to resolve host: $host (getaddrinfo=$rc)")
            }
            val out = ArrayList<ByteArray>(4)
            var cur = resultPtr.value
            while (cur != null) {
                val info = cur.pointed
                val sa = info.ai_addr
                if (sa != null) {
                    when (info.ai_family) {
                        AF_INET -> {
                            val sin = sa.reinterpret<sockaddr_in>().pointed
                            val bytes = ByteArray(4)
                            bytes.usePinned { pinned ->
                                memcpy(pinned.addressOf(0), sin.sin_addr.ptr, 4.convert<size_t>())
                            }
                            out.add(bytes)
                        }
                        AF_INET6 -> {
                            val sin6 = sa.reinterpret<sockaddr_in6>().pointed
                            val bytes = ByteArray(16)
                            bytes.usePinned { pinned ->
                                memcpy(pinned.addressOf(0), sin6.sin6_addr.ptr, 16.convert<size_t>())
                            }
                            out.add(bytes)
                        }
                    }
                }
                cur = info.ai_next
            }
            if (out.isEmpty()) {
                throw IOException("No A/AAAA addresses for host: $host")
            }
            out
        } finally {
            resultPtr.value?.let { freeaddrinfo(it) }
        }
    }

    fun clearNegativeCache() {
        synchronized(lock) { negative.clear() }
    }
}

private class ByteReadChannelOkioSource(
    private val stmt: HttpStatement,
    private val response: HttpResponse,
    private val channel: ByteReadChannel,
    private val syncReqs: SyncRequests?,
    private val cancelHook: SyncCancelHandle,
) : Source {
    private val closed = atomic(false)
    private val scratch = ByteArray(32_768)

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount == 0L) return 0L
        if (byteCount < 0L) throw IllegalArgumentException("byteCount < 0: $byteCount")
        if (closed.value) throw IOException("Stream closed")
        if (syncReqs != null) syncReqs.checkActive() else SyncRequests.checkActive()
        val toRead = minOf(byteCount, scratch.size.toLong()).toInt()
        val n = try {
            runBlocking { channel.readAvailable(scratch, 0, toRead) }
        } catch (t: CancellationException) {
            throw IOException("Cancelled", t)
        } catch (e: IOException) {
            throw e
        } catch (t: Throwable) {
            throw IOException(t.message ?: "HTTP stream read error", t)
        }
        if (n < 0) return -1L
        if (n > 0) sink.write(scratch, 0, n)
        return n.toLong()
    }

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            channel.cancel()
        } catch (_: Throwable) {
        }
        try {
            response.coroutineContext[Job]?.cancel()
        } catch (_: Throwable) {
        }
        try {
            runBlocking { runCatching { stmt.cleanup(response) } }
        } catch (_: Throwable) {
        }
        if (syncReqs != null) syncReqs.unregisterCancel(cancelHook)
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual class IptvHttpClient actual constructor() {
    actual suspend fun openStreamBufferedAsync(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        longCatalogImport: Boolean,
        allowPrivateLan: Boolean,
    ): HttpBufferedResponse = withContext(Dispatchers.IO) {
        val syncReqs = SyncRequests.currentSuspendOrNull()
        val callTimeout = if (longCatalogImport) 20L * 60_000L else DEFAULT_CALL_TIMEOUT_MS
        val opened = executeWithGuardedRedirects(
            url = url,
            method = "GET",
            headers = IptvHttpSecurity.sanitizeRequestHeaders(userAgent, headers),
            formBody = null,
            rawBody = null,
            contentType = null,
            zonePolicy = OriginZonePolicy(allowPrivateLan = allowPrivateLan),
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DEFAULT_READ_TIMEOUT_MS,
            callTimeoutMs = callTimeout,
            syncReqs = syncReqs,
        )
        val resp = opened.response
        val status = resp.status.value
        if (status !in 200..299) {
            opened.close()
            throw IOException("HTTP $status")
        }
        wrapOpenedStream(opened, syncReqs)
    }

    actual suspend fun openStreamConditionalBufferedAsync(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String,
        longGuideImport: Boolean,
        allowPrivateLan: Boolean,
    ): ConditionalBufferedResult = withContext(Dispatchers.IO) {
        val syncReqs = SyncRequests.currentSuspendOrNull()
        val reqHeaders = IptvHttpSecurity.sanitizeRequestHeaders(
            userAgent = userAgent,
            headers = headers,
            etag = etag,
            lastModified = lastModified,
        )
        val callTimeout = if (longGuideImport) 20L * 60_000L else DEFAULT_CALL_TIMEOUT_MS
        val opened = executeWithGuardedRedirects(
            url = url,
            method = "GET",
            headers = reqHeaders,
            formBody = null,
            rawBody = null,
            contentType = null,
            zonePolicy = OriginZonePolicy(allowPrivateLan = allowPrivateLan),
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DEFAULT_READ_TIMEOUT_MS,
            callTimeoutMs = callTimeout,
            syncReqs = syncReqs,
        )
        val resp = opened.response
        val status = resp.status.value
        if (status == 304) {
            opened.close()
            if (reqHeaders["If-None-Match"].isNullOrBlank() && reqHeaders["If-Modified-Since"].isNullOrBlank()) {
                throw IOException("Unexpected 304 for an unconditional request")
            }
            return@withContext ConditionalBufferedResult.NotModified
        }
        if (status !in 200..299) {
            opened.close()
            throw IOException("HTTP $status")
        }
        val newEtag = resp.headers["ETag"].orEmpty().trim()
        val newLastMod = resp.headers["Last-Modified"].orEmpty().trim()
        val buffered = wrapOpenedStream(opened, syncReqs)
        ConditionalBufferedResult.Modified(
            response = buffered,
            etag = newEtag,
            lastModified = newLastMod,
        )
    }

    actual suspend fun fetchTextAsync(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        maxBytes: Int,
        allowPrivateLan: Boolean,
    ): String = withContext(Dispatchers.IO) {
        val syncReqs = SyncRequests.currentSuspendOrNull()
        val opened = executeWithGuardedRedirects(
            url = url,
            method = "GET",
            headers = IptvHttpSecurity.sanitizeRequestHeaders(userAgent, headers),
            formBody = null,
            rawBody = null,
            contentType = null,
            zonePolicy = OriginZonePolicy(allowPrivateLan = allowPrivateLan),
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DEFAULT_READ_TIMEOUT_MS,
            callTimeoutMs = DEFAULT_CALL_TIMEOUT_MS,
            syncReqs = syncReqs,
        )
        try {
            val status = opened.response.status.value
            if (status !in 200..299) {
                throw IOException("HTTP $status")
            }
            val channel = opened.response.bodyAsChannel()
            val bytes = readChannelBounded(channel, maxBytes.toLong(), syncReqs)
            bytes.decodeToString()
        } finally {
            opened.close()
        }
    }

    actual suspend fun executeRawAsync(spec: HttpRequestSpec): HttpRawResponse = withContext(Dispatchers.IO) {
        val syncReqs = if (spec.registerWithSyncRequests) SyncRequests.currentSuspendOrNull() else null
        syncReqs?.checkActive()
        val policy = spec.zonePolicy ?: OriginZonePolicy(
            allowPrivateLan = spec.allowPrivateLan,
            lanOnly = spec.lanOnly,
            rootOriginHost = spec.rootOriginHost,
        )
        val reqHeaders = IptvHttpSecurity.sanitizeRequestHeaders(spec.userAgent, spec.headers).apply {
            if (spec.forceCloseConnection) put("Connection", "close")
            spec.cookieHeader?.let(StreamUrlResolver::sanitizeHeaderValue)?.takeIf { it.isNotEmpty() }?.let { safeCookie ->
                put("Cookie", safeCookie)
            }
        }
        val opened = executeWithGuardedRedirects(
            url = spec.url,
            method = spec.method.trim().uppercase(),
            headers = reqHeaders,
            formBody = spec.formBody,
            rawBody = spec.rawBody,
            contentType = spec.contentType,
            zonePolicy = policy,
            connectTimeoutMs = spec.connectTimeoutMs ?: DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = spec.readTimeoutMs ?: DEFAULT_READ_TIMEOUT_MS,
            callTimeoutMs = spec.callTimeoutMs ?: DEFAULT_CALL_TIMEOUT_MS,
            syncReqs = syncReqs,
        )
        try {
            val resp = opened.response
            val channel = resp.bodyAsChannel()
            val bytes = readChannelBounded(channel, spec.maxResponseBytes, syncReqs)
            val hdrMap = LinkedHashMap<String, List<String>>()
            for ((k, v) in resp.headers.entries()) {
                hdrMap[k] = v
            }
            HttpRawResponse(
                code = resp.status.value,
                finalUrl = opened.finalUrl.toString(),
                bodyBytes = bytes,
                bodyText = bytes.decodeToString(),
                headers = hdrMap,
                contentType = resp.headers["Content-Type"],
            )
        } finally {
            opened.close()
        }
    }

    private suspend fun readChannelBounded(
        channel: ByteReadChannel,
        maxBytes: Long,
        syncReqs: SyncRequests?,
    ): ByteArray {
        val buffer = Buffer()
        val scratch = ByteArray(16_384)
        var total = 0L
        while (true) {
            syncReqs?.checkActive()
            val n = channel.readAvailable(scratch, 0, scratch.size)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) {
                throw IOException("Response exceeded $maxBytes byte limit")
            }
            buffer.write(scratch, 0, n)
        }
        return buffer.readByteArray()
    }

    private suspend fun wrapOpenedStream(
        opened: OpenedStream,
        syncReqs: SyncRequests?,
    ): HttpBufferedResponse {
        val resp = opened.response
        val channel = resp.bodyAsChannel()
        val src = ByteReadChannelOkioSource(
            stmt = opened.stmt,
            response = resp,
            channel = channel,
            syncReqs = syncReqs,
            cancelHook = opened.cancelHook,
        )
        val contentType = resp.headers["Content-Type"]
        val charsetName = extractCharsetNameFromContentType(contentType)
        val contentLen = resp.contentLength() ?: resp.headers["Content-Length"]?.toLongOrNull() ?: -1L
        return HttpBufferedResponse(
            source = src.buffer(),
            code = resp.status.value,
            finalUrl = opened.finalUrl.toString(),
            contentType = contentType,
            charsetName = charsetName,
            contentLength = contentLen,
            closeAction = { src.close() },
        )
    }

    private class OpenedStream(
        val stmt: HttpStatement,
        val response: HttpResponse,
        val finalUrl: ParsedHttpUrl,
        val syncReqs: SyncRequests?,
        val cancelHook: SyncCancelHandle,
    ) {
        suspend fun close() {
            runCatching { response.coroutineContext[Job]?.cancel() }
            runCatching { stmt.cleanup(response) }
            syncReqs?.unregisterCancel(cancelHook)
        }
    }

    private suspend fun executeWithGuardedRedirects(
        url: String,
        method: String,
        headers: MutableMap<String, String>,
        formBody: List<Pair<String, String>>?,
        rawBody: ByteArray?,
        contentType: String?,
        zonePolicy: OriginZonePolicy,
        connectTimeoutMs: Long,
        readTimeoutMs: Long,
        callTimeoutMs: Long,
        syncReqs: SyncRequests?,
    ): OpenedStream {
        syncReqs?.checkActive()
        val initialParsed = url.toParsedHttpUrlOrNull()
            ?: throw IOException("Blocked unsafe URL scheme or host")
        if (!StreamUrlResolver.isSafeHttpUrl(initialParsed.toString())) {
            throw IOException("Blocked unsafe URL scheme or host")
        }

        val activeSecrets = StreamUrlResolver.activeConfiguredSecrets()
        val httpsOnlySecrets = StreamUrlResolver.httpsOnlyConfiguredSecrets()
        val blockHttpsToHttpDowngrade = StreamUrlResolver.isStrictHttpsCredentialsEnabled()

        var allowPrivateLan = zonePolicy.allowPrivateLan
        val lanOnly = zonePolicy.lanOnly
        val rootOriginHost = zonePolicy.rootOriginHost?.trim()?.takeIf { it.isNotEmpty() }
        if (allowPrivateLan && rootOriginHost != null && !rootOriginHost.equals(initialParsed.host, ignoreCase = true)) {
            val rootResolved = runCatching { sharedDns.lookup(rootOriginHost) }.getOrNull()
            if (rootResolved.isNullOrEmpty() || rootResolved.any { !DialbirdIpUtils.isPrivateLanAddressBytes(it) }) {
                allowPrivateLan = false
            }
        }

        var currentUrl = initialParsed
        var currentMethod = method
        var currentFormBody = formBody
        var currentRawBody = rawBody
        var currentContentType = contentType
        val currentHeaders = LinkedHashMap(headers)
        val hasInitialCredForm = IptvHttpSecurity.hasCredentialFormPairs(currentFormBody, activeSecrets)

        IptvHttpSecurity.checkTransport(
            url = currentUrl,
            headers = currentHeaders.entries.map { it.key to it.value },
            hasCredFormBody = hasInitialCredForm,
            activeSecrets = activeSecrets,
            httpsOnlySecrets = httpsOnlySecrets,
            downgraded = false,
            blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade,
        )

        var chainCarriedCredentials: Boolean? = null
        fun computeInitialCarriedCredentials(): Boolean {
            if (StreamUrlResolver.headersContainSensitiveMaterial(currentHeaders, activeSecrets)) return true
            val httpProbe = currentUrl.newBuilder().scheme("http").build().toString()
            return !StreamUrlResolver.isCredentialSafeTransport(httpProbe, credentialed = false, knownSecrets = activeSecrets)
        }

        val httpsOrigins = ArrayList<ParsedHttpUrl>(2)
        if (currentUrl.isHttps) httpsOrigins.add(currentUrl)

        val initialResolved = sharedDns.lookup(currentUrl.host)
        if (initialResolved.isEmpty()) {
            throw IOException("Blocked request to unresolved/unsafe host: ${currentUrl.host}")
        }
        if (lanOnly && !initialResolved.all { DialbirdIpUtils.isAllowedLanAddressBytes(it) }) {
            throw IOException("Blocked LAN-only request resolving outside private LAN")
        }
        if (!allowPrivateLan && initialResolved.any { DialbirdIpUtils.isPrivateLanAddressBytes(it) }) {
            throw PrivateLanResolutionBlocked.exception()
        }
        val isConfiguredDualStackLanRoot = allowPrivateLan &&
            rootOriginHost != null &&
            rootOriginHost.equals(currentUrl.host, ignoreCase = true) &&
            StreamUrlResolver.isPrivateLanHostString(rootOriginHost) &&
            initialResolved.any { DialbirdIpUtils.isPrivateLanAddressBytes(it) }
        val initialStartedPublic = !allowPrivateLan ||
            (!isConfiguredDualStackLanRoot && initialResolved.any { !DialbirdIpUtils.isPrivateLanAddressBytes(it) })

        var hops = 0
        while (true) {
            syncReqs?.checkActive()
            val stmt = darwinClient.prepareRequest {
                this.method = HttpMethod.parse(currentMethod)
                url(currentUrl.toString())
                headers {
                    for ((k, v) in currentHeaders) {
                        append(k, v)
                    }
                }
                when {
                    currentFormBody != null -> {
                        val encoded = currentFormBody.joinToString("&") { (k, v) ->
                            "${urlEncodeFormUtf8(k)}=${urlEncodeFormUtf8(v)}"
                        }
                        setBody(TextContent(encoded, ContentType.Application.FormUrlEncoded))
                    }
                    currentRawBody != null -> {
                        val ct = currentContentType?.let { runCatching { ContentType.parse(it) }.getOrNull() }
                            ?: ContentType.Application.OctetStream
                        setBody(ByteArrayContent(currentRawBody, ct))
                    }
                }
                timeout {
                    this.connectTimeoutMillis = connectTimeoutMs
                    this.socketTimeoutMillis = readTimeoutMs
                    this.requestTimeoutMillis = callTimeoutMs
                }
            }
            val resp = stmt.fetchStreamingResponse()
            val liveHook = SyncCancelHandle { runCatching { resp.coroutineContext[Job]?.cancel() } }
            syncReqs?.registerCancel(liveHook)

            val code = resp.status.value
            if (code in IptvHttpSecurity.REDIRECT_CODES) {
                if (hops >= IptvHttpSecurity.MAX_REDIRECTS) {
                    runCatching { resp.coroutineContext[Job]?.cancel() }
                    runCatching { stmt.cleanup(resp) }
                    syncReqs?.unregisterCancel(liveHook)
                    throw IOException("Too many redirects (${IptvHttpSecurity.MAX_REDIRECTS})")
                }
                val location = resp.headers["Location"]?.trim().orEmpty()
                if (location.isEmpty()) {
                    return OpenedStream(stmt, resp, currentUrl, syncReqs, liveHook)
                }
                val nextUrl = currentUrl.resolve(location)
                if (nextUrl == null || !StreamUrlResolver.isSafeHttpUrl(nextUrl.toString())) {
                    runCatching { resp.coroutineContext[Job]?.cancel() }
                    runCatching { stmt.cleanup(resp) }
                    syncReqs?.unregisterCancel(liveHook)
                    throw IOException("Blocked unsafe HTTP redirect target")
                }
                runCatching { resp.coroutineContext[Job]?.cancel() }
                runCatching { stmt.cleanup(resp) }
                syncReqs?.unregisterCancel(liveHook)

                val targetResolved = runCatching { sharedDns.lookup(nextUrl.host) }.getOrNull()
                if (targetResolved.isNullOrEmpty()) {
                    throw IOException("Blocked HTTP redirect to unresolved/unsafe host")
                }
                if (lanOnly && !targetResolved.all { DialbirdIpUtils.isAllowedLanAddressBytes(it) }) {
                    throw IOException("Blocked LAN-only redirect outside private LAN")
                }
                if (initialStartedPublic && targetResolved.any { DialbirdIpUtils.isPrivateLanAddressBytes(it) }) {
                    throw IOException("Blocked cross-zone redirect from public host to LAN IP")
                }

                val sameOrigin = IptvHttpSecurity.sameOrigin(currentUrl, nextUrl)
                val downgradeToHttp = (currentUrl.isHttps || httpsOrigins.isNotEmpty()) && !nextUrl.isHttps
                if (blockHttpsToHttpDowngrade) {
                    if (chainCarriedCredentials == null) {
                        chainCarriedCredentials = computeInitialCarriedCredentials()
                    }
                    if (downgradeToHttp && (
                            chainCarriedCredentials == true ||
                                StreamUrlResolver.containsKnownSecret(nextUrl, activeSecrets) ||
                                IptvHttpSecurity.reusesNonTrivialHttpsSegments(httpsOrigins, nextUrl)
                            )
                    ) {
                        throw CredentialTransportException(downgraded = true)
                    }
                    if (!sameOrigin && !nextUrl.isHttps && StreamUrlResolver.containsKnownSecret(nextUrl, httpsOnlySecrets)) {
                        throw CredentialTransportException(downgraded = true)
                    }
                }
                val preserveMethod = code == 307 || code == 308
                val hasBody = currentFormBody != null || currentRawBody != null
                if (!sameOrigin && preserveMethod && hasBody) {
                    throw IOException("Provider redirected an authenticated form to another origin")
                }
                if (!preserveMethod && currentMethod != "GET" && currentMethod != "HEAD") {
                    currentMethod = "GET"
                    currentFormBody = null
                    currentRawBody = null
                    currentContentType = null
                }
                if (!sameOrigin || downgradeToHttp) {
                    val keysToRemove = currentHeaders.keys.filter {
                        it.lowercase() !in IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS
                    }
                    for (k in keysToRemove) currentHeaders.remove(k)
                }
                currentUrl = nextUrl
                if (nextUrl.isHttps) httpsOrigins.add(nextUrl)
                if (chainCarriedCredentials != true) {
                    val hopHttpProbe = nextUrl.newBuilder().scheme("http").build().toString()
                    if (!StreamUrlResolver.isCredentialSafeTransport(hopHttpProbe, credentialed = false, knownSecrets = activeSecrets)) {
                        chainCarriedCredentials = true
                    }
                }
                IptvHttpSecurity.checkTransport(
                    url = currentUrl,
                    headers = currentHeaders.entries.map { it.key to it.value },
                    hasCredFormBody = IptvHttpSecurity.hasCredentialFormPairs(currentFormBody, activeSecrets),
                    activeSecrets = activeSecrets,
                    httpsOnlySecrets = httpsOnlySecrets,
                    downgraded = downgradeToHttp,
                    blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade,
                )
                hops++
                continue
            }

            return OpenedStream(stmt, resp, currentUrl, syncReqs, liveHook)
        }
    }

    actual data class OriginZonePolicy actual constructor(
        actual val allowPrivateLan: Boolean,
        actual val lanOnly: Boolean,
        actual val rootOriginHost: String?,
    )

    actual companion object {
        actual val COIL_ACCEPT_HEADER: String = IptvHttpSecurity.COIL_ACCEPT_HEADER
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 12_000L
        private const val DEFAULT_READ_TIMEOUT_MS = 45_000L
        private const val DEFAULT_CALL_TIMEOUT_MS = 240_000L

        private val sharedDns = AppleDnsCache(negativeTtlMs = 15_000L)
        private val imageNegativeDns = AppleDnsCache(negativeTtlMs = 10L * 60_000L)

        private val darwinClient: HttpClient by lazy {
            HttpClient(Darwin) {
                followRedirects = false
                expectSuccess = false
                install(HttpTimeout) {
                    connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = DEFAULT_READ_TIMEOUT_MS
                    requestTimeoutMillis = DEFAULT_CALL_TIMEOUT_MS
                }
            }
        }

        private data class JellyfinArtworkAuthBinding(
            val origin: ParsedHttpUrl,
            val authHeader: String,
        )

        private val jellyfinLoaderLock = SynchronizedObject()
        private val jellyfinArtworkAuthRef = atomic<JellyfinArtworkAuthBinding?>(null)

        actual fun setJellyfinArtworkAuth(originUrl: String?, authHeader: String?) {
            val parsed = originUrl?.toParsedHttpUrlOrNull()
            val cleanHeader = authHeader?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
            synchronized(jellyfinLoaderLock) {
                if (parsed == null || cleanHeader.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(parsed.toString())) {
                    jellyfinArtworkAuthRef.value = null
                    return
                }
                jellyfinArtworkAuthRef.value = JellyfinArtworkAuthBinding(origin = parsed, authHeader = cleanHeader)
            }
        }

        actual fun clearJellyfinArtworkAuth() {
            synchronized(jellyfinLoaderLock) {
                jellyfinArtworkAuthRef.value = null
            }
        }

        actual fun resolveJellyfinArtworkAuthHeader(allowedOriginUrl: String): String? {
            val allowed = allowedOriginUrl.toParsedHttpUrlOrNull() ?: return null
            val binding = jellyfinArtworkAuthRef.value ?: return null
            if (!IptvHttpSecurity.sameOrigin(binding.origin, allowed)) return null
            return binding.authHeader.takeIf { it.isNotBlank() }
        }

        actual fun clearNegativeDnsCache() {
            sharedDns.clearNegativeCache()
            imageNegativeDns.clearNegativeCache()
        }

        actual fun sameOrigin(aUrl: String, bUrl: String): Boolean =
            IptvHttpSecurity.sameOriginUrl(aUrl, bUrl)

        actual fun isTrustedJellyfinAuthOrigin(candidateUrl: String, allowedOriginUrl: String): Boolean =
            IptvHttpSecurity.isTrustedJellyfinAuthOriginUrl(candidateUrl, allowedOriginUrl)

        actual fun isAllowedJellyfinArtworkUrl(
            candidateUrl: String,
            allowedOriginUrl: String,
            strictHttps: Boolean,
        ): Boolean = IptvHttpSecurity.isAllowedJellyfinArtworkUrlString(candidateUrl, allowedOriginUrl, strictHttps)

        actual fun isRetryableStaleStreamIo(e: IOException): Boolean =
            generateSequence<Throwable>(e) { it.cause }.take(6).any { t ->
                t is EOFException ||
                    t.message?.contains("unexpected end of stream", ignoreCase = true) == true ||
                    t.message?.contains("connection reset", ignoreCase = true) == true
            }
    }
}
