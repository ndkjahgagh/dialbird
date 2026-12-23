package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.PlatformTrust
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.playback.ProxyTrustStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val POSITIVE_DNS_TTL_MS = 240_000L
internal const val SHARED_BASE_POOL_KEEP_ALIVE_MINUTES = 5L
internal const val MAX_REDIRECT_DRAIN_BYTES = 4_096L
internal const val REDIRECT_DRAIN_TIMEOUT_MS = 100L
private const val DOH_PARALLEL_WAIT_TIMEOUT_MS = 3_500L

private val dohQueryExecutor: ExecutorService by lazy {
    val seq = AtomicInteger(1)
    ThreadPoolExecutor(
        4,
        8,
        60L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue<Runnable>(64),
        { runnable ->
            Thread(runnable, "dialbird-doh-${seq.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.CallerRunsPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
}

/**
 * Drains a small unread redirect body (<= [maxBytes] within [timeoutMs]) before closing [response]
 * so OkHttp can return HTTP/1.1 keep-alive sockets to the connection pool instead of discarding them.
 */
internal fun drainSmallRedirectBodyAndClose(
    response: Response,
    maxBytes: Long = MAX_REDIRECT_DRAIN_BYTES,
    timeoutMs: Long = REDIRECT_DRAIN_TIMEOUT_MS,
) {
    val body = response.body
    if (maxBytes <= 0L ||
        timeoutMs <= 0L ||
        response.header("Connection").equals("close", ignoreCase = true)
    ) {
        runCatching { response.close() }
        return
    }
    val contentLength = body.contentLength()
    if (contentLength == 0L || contentLength > maxBytes) {
        runCatching { response.close() }
        return
    }
    val source = body.source()
    val timeout = source.timeout()
    val prevTimeoutNanos = timeout.timeoutNanos()
    val prevHasDeadline = timeout.hasDeadline()
    val prevDeadlineNanos = if (prevHasDeadline) timeout.deadlineNanoTime() else 0L
    val drainTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    val drainDeadlineNanos = System.nanoTime() + drainTimeoutNanos
    try {
        val effectiveTimeoutNanos = if (prevTimeoutNanos > 0L) minOf(prevTimeoutNanos, drainTimeoutNanos) else drainTimeoutNanos
        val effectiveDeadlineNanos = if (prevHasDeadline) minOf(prevDeadlineNanos, drainDeadlineNanos) else drainDeadlineNanos
        timeout.timeout(effectiveTimeoutNanos, TimeUnit.NANOSECONDS)
        timeout.deadlineNanoTime(effectiveDeadlineNanos)
        val sink = okio.Buffer()
        var total = 0L
        while (total <= maxBytes) {
            if (System.nanoTime() >= drainDeadlineNanos) break
            val toRead = (maxBytes + 1L) - total
            val n = source.read(sink, minOf(toRead, 2_048L))
            sink.clear()
            if (n < 0L) break
            total += n
        }
    } catch (_: Throwable) {
        // Timed out or errored; closing below discards the socket safely.
    } finally {
        timeout.timeout(prevTimeoutNanos, TimeUnit.NANOSECONDS)
        if (prevHasDeadline) {
            timeout.deadlineNanoTime(prevDeadlineNanos)
        } else {
            timeout.clearDeadline()
        }
        runCatching { response.close() }
    }
}

sealed class ConditionalHttpResult {
    data object NotModified : ConditionalHttpResult()
    data class Modified(
        val response: Response,
        val etag: String,
        val lastModified: String,
    ) : ConditionalHttpResult()
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual class IptvHttpClient private constructor(
    private val baseClientProvider: () -> OkHttpClient,
) {
    constructor(baseClient: OkHttpClient) : this({ baseClient })
    actual constructor() : this({ sharedBaseClient })

    // P167: Defer OkHttpClient / Windows trust-store initialization off pre-window & Android main thread.
    val client: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        baseClientProvider().newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(240, TimeUnit.SECONDS)
            .build()
    }

    actual suspend fun openStreamBufferedAsync(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        longCatalogImport: Boolean,
        allowPrivateLan: Boolean,
        unboundedBodyTimeout: Boolean,
    ): HttpBufferedResponse {
        val syncReqs = SyncRequests.currentSuspendOrNull()
        val req = buildRequest(url, userAgent, headers, etag = "", lastModified = "", allowPrivateLan = allowPrivateLan)
        val call = client.newCall(req)
        // H41: Large VOD transfers clear the whole-call deadline while keeping the 45s readTimeout for stalls.
        when {
            unboundedBodyTimeout -> call.timeout().clearTimeout()
            longCatalogImport -> call.timeout().timeout(20, TimeUnit.MINUTES)
        }
        val (resp, cancelHook) = awaitEnqueuedResponse(call, syncReqs)
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            syncReqs?.unregisterCancel(cancelHook)
            throw IOException("HTTP $code")
        }
        return toBufferedResponse(wrapUnregisterOnClose(resp, call, syncReqs, cancelHook))
    }

    actual suspend fun openStreamConditionalBufferedAsync(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String,
        longGuideImport: Boolean,
        allowPrivateLan: Boolean,
        zonePolicy: OriginZonePolicy?,
    ): ConditionalBufferedResult {
        val syncReqs = SyncRequests.currentSuspendOrNull()
        val req = buildRequest(
            url = url,
            userAgent = userAgent,
            headers = headers,
            etag = etag,
            lastModified = lastModified,
            allowPrivateLan = allowPrivateLan,
            zonePolicy = zonePolicy,
        )
        val call = client.newCall(req)
        if (longGuideImport) call.timeout().timeout(20, TimeUnit.MINUTES)
        val (resp, cancelHook) = awaitEnqueuedResponse(call, syncReqs)
        if (resp.code == 304) {
            resp.close()
            syncReqs?.unregisterCancel(cancelHook)
            if (resp.request.header("If-None-Match").isNullOrBlank() && resp.request.header("If-Modified-Since").isNullOrBlank()) {
                throw IOException("Unexpected 304 for an unconditional request")
            }
            return ConditionalBufferedResult.NotModified
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            syncReqs?.unregisterCancel(cancelHook)
            throw IOException("HTTP $code")
        }
        val newEtag = resp.header("ETag").orEmpty().trim()
        val newLastMod = resp.header("Last-Modified").orEmpty().trim()
        return ConditionalBufferedResult.Modified(
            response = toBufferedResponse(wrapUnregisterOnClose(resp, call, syncReqs, cancelHook)),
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
    ): String {
        val syncReqs = SyncRequests.currentSuspendOrNull()
        val req = buildRequest(url, userAgent, headers, etag = "", lastModified = "", allowPrivateLan = allowPrivateLan)
        val call = client.newCall(req)
        return executeEnqueuedWithBodyCancellably(
            call = call,
            syncReqs = syncReqs,
            registerWithSyncRequests = true,
        ) { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
            }
            readResponseTextBounded(resp, maxBytes)
        }
    }

    private fun buildRawCall(spec: HttpRequestSpec): Call {
        val sanitizedHeaders = IptvHttpSecurity.sanitizeRequestHeaders(
            userAgent = spec.userAgent,
            headers = spec.headers,
        )
        val reqBuilder = Request.Builder().url(spec.url)
        for ((k, v) in sanitizedHeaders) {
            reqBuilder.header(k, v)
        }
        if (spec.forceCloseConnection) {
            reqBuilder.header("Connection", "close")
        }
        spec.cookieHeader?.let(StreamUrlResolver::sanitizeHeaderValue)?.takeIf { it.isNotEmpty() }?.let { safeCookie ->
            reqBuilder.header("Cookie", safeCookie)
        }
        val policy = spec.zonePolicy ?: defaultZonePolicyForUrl(
            url = spec.url,
            allowPrivateLan = spec.allowPrivateLan,
            lanOnly = spec.lanOnly,
            rootOriginHost = spec.rootOriginHost,
        )
        reqBuilder.tag(OriginZonePolicy::class.java, policy)
        if (spec.rawBody != null && spec.rawBody.isNotEmpty() && IptvHttpSecurity.containsJsonCredentialKeys(spec.rawBody, StreamUrlResolver.activeConfiguredSecrets())) {
            reqBuilder.tag(RawBodyCredentialsTag::class.java, RawBodyCredentialsTag)
        }
        if (spec.rejectMethodRewrite) {
            reqBuilder.tag(RejectMethodRewriteTag::class.java, RejectMethodRewriteTag)
        }

        val methodUpper = spec.method.trim().uppercase(Locale.ROOT)
        val body = when {
            spec.formBody != null -> FormBody.Builder().apply {
                for ((k, v) in spec.formBody) add(k, v)
            }.build()
            spec.rawBody != null -> {
                val media = spec.contentType?.toMediaTypeOrNull()
                spec.rawBody.toRequestBody(media)
            }
            methodUpper in METHODS_REQUIRING_BODY -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        reqBuilder.method(methodUpper, body)

        val effectiveClient = if (
            spec.connectTimeoutMs != null ||
            spec.readTimeoutMs != null ||
            spec.callTimeoutMs != null
        ) {
            client.newBuilder().apply {
                spec.connectTimeoutMs?.let { connectTimeout(it, TimeUnit.MILLISECONDS) }
                spec.readTimeoutMs?.let { readTimeout(it, TimeUnit.MILLISECONDS) }
                spec.callTimeoutMs?.let { callTimeout(it, TimeUnit.MILLISECONDS) }
            }.build()
        } else {
            client
        }

        return effectiveClient.newCall(reqBuilder.build())
    }

    actual suspend fun executeRawAsync(spec: HttpRequestSpec): HttpRawResponse {
        val syncReqs = if (spec.registerWithSyncRequests) SyncRequests.currentSuspendOrNull() else null
        syncReqs?.checkActive()
        val call = buildRawCall(spec)
        return executeEnqueuedWithBodyCancellably(
            call = call,
            syncReqs = syncReqs,
            registerWithSyncRequests = spec.registerWithSyncRequests,
        ) { resp ->
            val rawBody = resp.body
            val bytes = rawBody.source().let { src ->
                val contentLength = rawBody.contentLength()
                val limit = spec.maxResponseBytes.coerceAtLeast(0L)
                val initialCap = if (contentLength in 1..limit) contentLength.toInt().coerceAtMost(1_048_576) else 16_384
                val out = java.io.ByteArrayOutputStream(initialCap)
                val buf = ByteArray(16_384)
                var total = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > spec.maxResponseBytes) {
                        throw IOException("Response exceeded ${spec.maxResponseBytes} byte limit")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            HttpRawResponse(
                code = resp.code,
                finalUrl = resp.request.url.toString(),
                bodyBytes = bytes,
                headers = resp.headers.toMultimap(),
                contentType = rawBody.contentType()?.toString() ?: resp.header("Content-Type"),
            )
        }
    }

    actual suspend fun openRawStreamAsync(spec: HttpRequestSpec): HttpBufferedResponse {
        val syncReqs = if (spec.registerWithSyncRequests) SyncRequests.currentSuspendOrNull() else null
        syncReqs?.checkActive()
        val call = buildRawCall(spec)
        val (resp, cancelHook) = awaitEnqueuedResponse(call, syncReqs)
        val wrapped = wrapUnregisterOnClose(resp, call, syncReqs, cancelHook)
        return toBufferedResponse(wrapped)
    }

    private suspend fun awaitEnqueuedResponse(
        call: Call,
        syncReqs: SyncRequests?,
    ): Pair<Response, SyncCancelHandle> {
        val cancelHook = SyncCancelHandle { runCatching { call.cancel() } }
        syncReqs?.registerCancel(cancelHook)
        return try {
            val resp = suspendCancellableCoroutine<Response> { cont ->
                cont.invokeOnCancellation {
                    runCatching { call.cancel() }
                    syncReqs?.unregisterCancel(cancelHook)
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        syncReqs?.unregisterCancel(cancelHook)
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isCancelled) {
                            runCatching { response.close() }
                            syncReqs?.unregisterCancel(cancelHook)
                            return
                        }
                        cont.resume(response) { _, res, _ ->
                            runCatching { res.close() }
                            syncReqs?.unregisterCancel(cancelHook)
                        }
                    }
                })
            }
            resp to cancelHook
        } catch (t: Throwable) {
            if (t is CancellationException) runCatching { call.cancel() }
            syncReqs?.unregisterCancel(cancelHook)
            throw t
        }
    }

    fun openStream(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        longCatalogImport: Boolean = false,
        allowPrivateLan: Boolean = false,
    ): Response = executeStreamBlocking(
        url = url,
        userAgent = userAgent,
        headers = headers,
        longTimeout = longCatalogImport,
        allowPrivateLan = allowPrivateLan,
    )

    fun openStreamConditional(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        etag: String = "",
        lastModified: String = "",
        longGuideImport: Boolean = false,
        allowPrivateLan: Boolean = false,
    ): ConditionalHttpResult = executeStreamConditionalBlocking(
        url = url,
        userAgent = userAgent,
        headers = headers,
        etag = etag,
        lastModified = lastModified,
        longGuideImport = longGuideImport,
        allowPrivateLan = allowPrivateLan,
    )

    fun fetchText(
        url: String,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 16 * 1024 * 1024,
        allowPrivateLan: Boolean = false,
    ): String {
        openStream(url, userAgent, headers, allowPrivateLan = allowPrivateLan).use { resp ->
            return readResponseTextBounded(resp, maxBytes)
        }
    }

    private fun readResponseTextBounded(resp: Response, maxBytes: Int): String {
        val body = resp.body
        val source = body.source()
        val limit = maxBytes.toLong().coerceAtLeast(0L)
        val contentLength = body.contentLength()
        val initialCap = if (contentLength in 1..limit) contentLength.toInt().coerceAtMost(1_048_576) else 16_384
        val out = java.io.ByteArrayOutputStream(initialCap)
        val buf = ByteArray(16_384)
        var total = 0L
        while (true) {
            val n = source.read(buf)
            if (n < 0) break
            total += n.toLong()
            if (total > limit) {
                throw IOException("Response exceeded $maxBytes byte limit")
            }
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    private fun toBufferedResponse(resp: Response): HttpBufferedResponse {
        val body = resp.body
        val contentType = body.contentType()?.toString() ?: resp.header("Content-Type")
        val charsetName = body.contentType()?.charset(null)?.name()
            ?: extractCharsetNameFromContentType(contentType)
        return HttpBufferedResponse(
            source = body.source(),
            code = resp.code,
            finalUrl = resp.request.url.toString(),
            contentType = contentType,
            charsetName = charsetName,
            contentLength = body.contentLength(),
            closeAction = { runCatching { resp.close() } },
            contentRangeHeader = resp.header("Content-Range"),
            etagHeader = resp.header("ETag"),
            lastModifiedHeader = resp.header("Last-Modified"),
        )
    }

    private fun executeStreamBlocking(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        longTimeout: Boolean,
        allowPrivateLan: Boolean,
    ): Response {
        val req = buildRequest(url, userAgent, headers, etag = "", lastModified = "", allowPrivateLan = allowPrivateLan)
        val call = client.newCall(req)
        if (longTimeout) call.timeout().timeout(20, TimeUnit.MINUTES)
        val cancelHook = SyncCancelHandle { runCatching { call.cancel() } }
        SyncRequests.register(call)
        val resp = try {
            call.execute()
        } catch (t: Throwable) {
            SyncRequests.unregister(call)
            throw t
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            SyncRequests.unregister(call)
            throw IOException("HTTP $code")
        }
        return wrapUnregisterOnClose(resp, call, null, cancelHook)
    }

    private fun executeStreamConditionalBlocking(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String,
        longGuideImport: Boolean,
        allowPrivateLan: Boolean,
    ): ConditionalHttpResult {
        val req = buildRequest(url, userAgent, headers, etag = etag, lastModified = lastModified, allowPrivateLan = allowPrivateLan)
        val call = client.newCall(req)
        // The call remains open while parsing and Room stage batches. A large guide
        // can make continuous progress beyond the interactive request deadline on a TV.
        if (longGuideImport) call.timeout().timeout(20, TimeUnit.MINUTES)
        val cancelHook = SyncCancelHandle { runCatching { call.cancel() } }
        SyncRequests.register(call)
        val resp = try {
            call.execute()
        } catch (t: Throwable) {
            SyncRequests.unregister(call)
            throw t
        }
        if (resp.code == 304) {
            resp.close()
            SyncRequests.unregister(call)
            if (resp.request.header("If-None-Match").isNullOrBlank() && resp.request.header("If-Modified-Since").isNullOrBlank()) {
                throw IOException("Unexpected 304 for an unconditional request")
            }
            return ConditionalHttpResult.NotModified
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            SyncRequests.unregister(call)
            throw IOException("HTTP $code")
        }
        val newEtag = resp.header("ETag").orEmpty().trim()
        val newLastMod = resp.header("Last-Modified").orEmpty().trim()
        return ConditionalHttpResult.Modified(
            response = wrapUnregisterOnClose(resp, call, null, cancelHook),
            etag = newEtag,
            lastModified = newLastMod,
        )
    }

    private fun wrapUnregisterOnClose(
        resp: Response,
        call: Call,
        syncReqs: SyncRequests?,
        cancelHook: SyncCancelHandle,
    ): Response {
        val body = resp.body
        val done = AtomicBoolean(false)
        val unregister = {
            if (done.compareAndSet(false, true)) {
                if (syncReqs != null) syncReqs.unregisterCancel(cancelHook) else SyncRequests.unregister(call)
            }
        }
        val wrappedSource = object : ForwardingSource(body.source()) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    unregister()
                }
            }
        }.buffer()
        val wrappedBody = object : ResponseBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun source(): BufferedSource = wrappedSource
            override fun close() {
                try {
                    super.close()
                } finally {
                    runCatching { body.close() }
                    unregister()
                }
            }
        }
        return resp.newBuilder().body(wrappedBody).build()
    }

    private fun buildRequest(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        etag: String,
        lastModified: String,
        allowPrivateLan: Boolean = false,
        zonePolicy: OriginZonePolicy? = null,
    ): Request {
        val sanitized = IptvHttpSecurity.sanitizeRequestHeaders(
            userAgent = userAgent,
            headers = headers,
            etag = etag,
            lastModified = lastModified,
        )
        val reqBuilder = Request.Builder().url(url)
        for ((k, v) in sanitized) {
            reqBuilder.header(k, v)
        }
        // Always tag explicitly: the shared client's untagged default is fail-closed (no private LAN),
        // so only callers whose source is itself a configured private-LAN source opt in.
        reqBuilder.tag(
            OriginZonePolicy::class.java,
            zonePolicy ?: defaultZonePolicyForUrl(url = url, allowPrivateLan = allowPrivateLan),
        )
        return reqBuilder.build()
    }

    private class LanOnlyFilteringDns(
        private val delegate: Dns,
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = delegate.lookup(hostname)
            if (!isLanOnly()) return all
            val lanOnlyAddrs = all.filter { DialbirdIpUtils.isAllowedLanAddressBytes(it.address) }
            if (lanOnlyAddrs.isEmpty()) {
                throw UnknownHostException("Blocked LAN-only dial to non-LAN host: $hostname")
            }
            return lanOnlyAddrs
        }

        companion object {
            private val lanOnlyFlag = ThreadLocal<Boolean>()

            fun isLanOnly(): Boolean = lanOnlyFlag.get() == true

            fun setLanOnly(enabled: Boolean) {
                if (enabled) lanOnlyFlag.set(true) else lanOnlyFlag.remove()
            }

            fun clear() {
                lanOnlyFlag.remove()
            }
        }
    }

    actual data class OriginZonePolicy actual constructor(
        actual val allowPrivateLan: Boolean,
        actual val lanOnly: Boolean,
        actual val rootOriginHost: String?,
    )

    class CachedIpv4FirstDns(
        private val upstreamDns: Dns = Dns.SYSTEM,
        private val negativeTtlMs: Long = 10 * 60_000L,
        private val maxNegativeEntries: Int = 256,
        private val dohExecutor: ((Request) -> ByteArray?)? = null,
        private val allowDoh: Boolean = (upstreamDns === Dns.SYSTEM),
        private val positiveTtlMs: Long = POSITIVE_DNS_TTL_MS,
    ) : Dns {
        private data class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)
        private val startNanos = System.nanoTime()
        private val cache = ConcurrentHashMap<String, Entry>()
        private val negativeCache = ConcurrentHashMap<String, Long>()

        // A lookup that began before a flush may carry the previous network's answer, so it must not be stored.
        private val flushLock = Any()
        private var generation = 0L

        private fun monotonicNowMs(): Long = (System.nanoTime() - startNanos) / 1_000_000L

        private inline fun storeUnlessFlushed(startedGeneration: Long, store: () -> Unit) = synchronized(flushLock) {
            if (generation == startedGeneration) store()
        }

        override fun lookup(hostname: String): List<InetAddress> {
            val cleanHost = hostname.trim()
            if (!StreamUrlResolver.isSafeHostString(cleanHost)) {
                throw UnknownHostException("Blocked unsafe host: $cleanHost")
            }
            // A playback resolver can outlive the preference that populated its cache.
            // Isolate both positive and negative answers, including in-flight lookups.
            val provider = if (shouldUseDoh(cleanHost)) PublicDohResolver.currentProvider() else null
            val cacheKey = (provider?.id ?: "system") + ":" + cleanHost.lowercase(Locale.ROOT)
            val now = monotonicNowMs()
            val hit = cache[cacheKey]
            if (hit != null && hit.expiresAtMs > now && hit.addresses.isNotEmpty()) {
                return hit.addresses
            }
            val startedGeneration = synchronized(flushLock) { generation }
            val negUntil = negativeCache[cacheKey]
            if (negUntil != null) {
                if (negUntil > now) {
                    throw UnknownHostException("Cached NXDOMAIN for host: $cleanHost")
                } else {
                    negativeCache.remove(cacheKey, negUntil)
                }
            }
            val raw = try {
                if (provider != null) {
                    resolveViaDohRequired(cleanHost, provider)
                } else {
                    upstreamDns.lookup(cleanHost)
                }
            } catch (e: UnknownHostException) {
                // Bounded TTL-expiring negative cache for dead provider logo/CDN hostnames;
                // never negative-cache IP literals and clear on connectivity change.
                if ((provider == null || e is DohNameNotFound) && negativeTtlMs > 0L && !isLikelyIpLiteral(cleanHost)) {
                    storeUnlessFlushed(startedGeneration) {
                        if (negativeCache.size >= maxNegativeEntries) {
                            negativeCache.entries.removeIf { it.value <= now }
                            if (negativeCache.size >= maxNegativeEntries) {
                                val oldest = negativeCache.entries.minByOrNull { it.value }?.key
                                if (oldest != null) negativeCache.remove(oldest)
                            }
                        }
                        negativeCache[cacheKey] = now + negativeTtlMs
                    }
                }
                throw e
            }
            negativeCache.remove(cacheKey)
            val safe = raw.filter { !StreamUrlResolver.isBlockedSpecialAddress(it) }
            if (safe.isEmpty()) {
                throw UnknownHostException("Host resolved exclusively to blocked special addresses: $cleanHost")
            }
            val ordered = safe.sortedBy { if (it is Inet4Address) 0 else 1 }
            storeUnlessFlushed(startedGeneration) {
                if (cache.size >= 512) {
                    cache.entries.removeIf { it.value.expiresAtMs <= now }
                    if (cache.size >= 512) {
                        val oldestKey = cache.entries.minByOrNull { it.value.expiresAtMs }?.key
                        if (oldestKey != null) cache.remove(oldestKey)
                    }
                }
                cache[cacheKey] = Entry(ordered, now + positiveTtlMs)
            }
            return ordered
        }

        private fun shouldUseDoh(cleanHost: String): Boolean =
            allowDoh &&
                PublicDohResolver.isEnabled() &&
                !PublicDohPolicy.shouldBypassDoh(cleanHost) &&
                com.dialbird.app.data.net.LanHostAddressPolicy.parsePlexDirectIpBytes(cleanHost) == null

        private class DohNameNotFound(host: String) : UnknownHostException(host)

        private data class DohRecordResult(
            val addresses: List<InetAddress>,
            val isNegative: Boolean,
        )

        private fun queryDohRecord(
            provider: DohProvider,
            accept: String,
            cleanHost: String,
            recordType: String,
        ): DohRecordResult {
            if (Thread.currentThread().isInterrupted) {
                return DohRecordResult(emptyList(), false)
            }
            val url = PublicDohPolicy.buildDohQueryUrl(provider, cleanHost, recordType)
            val req = Request.Builder()
                .url(url)
                .header("Accept", accept)
                .header("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                .get()
                .build()
            return runCatching {
                val custom = dohExecutor
                if (custom != null) {
                    val rawBody = custom(req) ?: return@runCatching DohRecordResult(emptyList(), false)
                    if (rawBody.size > 65_536) return@runCatching DohRecordResult(emptyList(), false)
                    val negative = PublicDohPolicy.isNegativeReply(provider, rawBody)
                    val addrs = PublicDohPolicy.parseDohResponse(provider, rawBody)
                        .mapNotNull { runCatching { InetAddress.getByAddress(cleanHost, it) }.getOrNull() }
                    DohRecordResult(addrs, negative)
                } else {
                    dohBootstrapClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use DohRecordResult(emptyList(), false)
                        val bodySource = resp.body.source()
                        if (bodySource.request(65_537L)) return@use DohRecordResult(emptyList(), false)
                        val body = bodySource.readByteArray()
                        val negative = PublicDohPolicy.isNegativeReply(provider, body)
                        val addrs = PublicDohPolicy.parseDohResponse(provider, body)
                            .mapNotNull { runCatching { InetAddress.getByAddress(cleanHost, it) }.getOrNull() }
                        DohRecordResult(addrs, negative)
                    }
                }
            }.getOrDefault(DohRecordResult(emptyList(), false))
        }

        private fun resolveViaDohRequired(cleanHost: String, provider: DohProvider): List<InetAddress> {
            if (Thread.currentThread().isInterrupted) {
                throw UnknownHostException("DoH lookup interrupted for host: $cleanHost")
            }
            val accept = PublicDohPolicy.acceptHeaderFor(provider)
            // Dispatch AAAA concurrently while running A inline so CallerRunsPolicy degrades safely without deadlock.
            val aaaaFuture = dohQueryExecutor.submit<DohRecordResult> {
                queryDohRecord(provider, accept, cleanHost, "AAAA")
            }
            val aResult = queryDohRecord(provider, accept, cleanHost, "A")
            val aaaaResult = try {
                aaaaFuture.get(DOH_PARALLEL_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                aaaaFuture.cancel(true)
                Thread.currentThread().interrupt()
                throw UnknownHostException("DoH lookup interrupted for host: $cleanHost")
            } catch (_: TimeoutException) {
                aaaaFuture.cancel(true)
                DohRecordResult(emptyList(), false)
            } catch (_: Throwable) {
                DohRecordResult(emptyList(), false)
            }
            val resolved = ArrayList<InetAddress>(aResult.addresses.size + aaaaResult.addresses.size)
            resolved.addAll(aResult.addresses)
            resolved.addAll(aaaaResult.addresses)
            if (resolved.isEmpty()) {
                if (aResult.isNegative && aaaaResult.isNegative) throw DohNameNotFound(cleanHost)
                throw UnknownHostException("DoH lookup failed for host: $cleanHost")
            }
            return resolved
        }

        private fun isLikelyIpLiteral(host: String): Boolean {
            if (':' in host) return true
            return host.all { it in '0'..'9' || it == '.' }
        }

        fun clearNegativeCache() = synchronized(flushLock) {
            generation++
            negativeCache.clear()
        }

        fun clearPositiveCache() = synchronized(flushLock) {
            generation++
            cache.clear()
        }
    }

    class SocketZoneGuardInterceptor(
        private val defaultAllowPrivateLan: Boolean = false,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val policy = req.tag(OriginZonePolicy::class.java)
            val allowPrivateLan = policy?.allowPrivateLan ?: defaultAllowPrivateLan
            val lanOnly = policy?.lanOnly ?: false
            val peerAddr = chain.connection()?.socket()?.inetAddress
            if (peerAddr == null) {
                if (!allowPrivateLan || lanOnly) {
                    throw IOException("Blocked socket connection with unavailable peer address")
                }
                return chain.proceed(req)
            }
            if (StreamUrlResolver.isBlockedSpecialAddress(peerAddr)) {
                runCatching { chain.connection()?.socket()?.close() }
                throw IOException("Blocked socket connection to special address")
            }
            if (lanOnly && !DialbirdIpUtils.isAllowedLanAddressBytes(peerAddr.address)) {
                runCatching { chain.connection()?.socket()?.close() }
                throw IOException("Blocked LAN-only request connected to non-LAN peer")
            }
            if (!allowPrivateLan && StreamUrlResolver.isPrivateLanAddress(peerAddr)) {
                runCatching { chain.connection()?.socket()?.close() }
                throw IOException("Blocked public-origin socket connection to private LAN IP")
            }
            return chain.proceed(req)
        }
    }

    class SafeRedirectAndSsrfInterceptor(
        private val dns: CachedIpv4FirstDns,
        private val activeSecretsProvider: () -> Collection<String> = StreamUrlResolver::activeConfiguredSecrets,
        private val httpsOnlySecretsProvider: () -> Collection<String> = StreamUrlResolver::httpsOnlyConfiguredSecrets,
        private val defaultAllowPrivateLan: Boolean = false,
        private val blockHttpsToHttpDowngradeProvider: () -> Boolean = StreamUrlResolver::isStrictHttpsCredentialsEnabled,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val initialRequest = chain.request()
            val initialUrl = initialRequest.url
            val activeSecrets = activeSecretsProvider()
            val httpsOnlySecrets = httpsOnlySecretsProvider()
            val blockHttpsToHttpDowngrade = blockHttpsToHttpDowngradeProvider()
            val zonePolicy = initialRequest.tag(OriginZonePolicy::class.java)
            var allowPrivateLan = zonePolicy?.allowPrivateLan ?: defaultAllowPrivateLan
            val lanOnly = zonePolicy?.lanOnly ?: false
            val rootOriginHost = zonePolicy?.rootOriginHost?.trim()?.takeIf { it.isNotEmpty() }
            if (allowPrivateLan && rootOriginHost != null &&
                !IptvHttpSecurity.normalizeHost(rootOriginHost)
                    .equals(IptvHttpSecurity.normalizeHost(initialUrl.host), ignoreCase = true)
            ) {
                // Never allow a sub-request scoped to rootOriginHost to pivot onto a different private LAN host.
                allowPrivateLan = false
            }
            checkTransport(initialRequest, activeSecrets, httpsOnlySecrets, blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade)
            if (!StreamUrlResolver.isSafeHttpUrl(initialUrl.toString())) {
                throw IOException("Blocked unsafe URL scheme or host")
            }
            var chainCarriedCredentials: Boolean? = null
            fun computeInitialCarriedCredentials(): Boolean {
                if (StreamUrlResolver.headersContainSensitiveMaterial(initialRequest.headers, activeSecrets)) return true
                if (hasCredentialFormBody(initialRequest, activeSecrets)) return true
                val initialHttpProbe = initialUrl.newBuilder().scheme("http").build().toString()
                return !StreamUrlResolver.isCredentialSafeTransport(initialHttpProbe, credentialed = false, knownSecrets = activeSecrets)
            }
            val httpsOrigins = ArrayList<ParsedHttpUrl>(2)
            initialUrl.toString().toParsedHttpUrlOrNull()?.takeIf { it.isHttps }?.let { httpsOrigins.add(it) }
            val initialResolved = dns.lookup(initialUrl.host)
            if (initialResolved.isEmpty()) {
                throw UnknownHostException("Blocked request to unresolved/unsafe host: ${initialUrl.host}")
            }
            if (lanOnly) {
                if (initialResolved.none { DialbirdIpUtils.isAllowedLanAddressBytes(it.address) }) {
                    throw IOException("Blocked LAN-only request resolving outside private LAN")
                }
            }
            if (!allowPrivateLan && initialResolved.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
                throw PrivateLanResolutionBlocked.exception()
            }
            val isConfiguredDualStackLanRoot = allowPrivateLan &&
                rootOriginHost != null &&
                IptvHttpSecurity.normalizeHost(rootOriginHost)
                    .equals(IptvHttpSecurity.normalizeHost(initialUrl.host), ignoreCase = true) &&
                StreamUrlResolver.isPrivateLanHostString(rootOriginHost) &&
                initialResolved.any { StreamUrlResolver.isPrivateLanAddress(it) }
            // Treat any mixed public+private RRset as public-origin so dual-stack spoofing cannot bypass cross-zone checks,
            // except for an explicitly configured private LAN root hostname (e.g. *.local / *.ts.net) resolving dual-stack.
            val initialStartedPublic = !allowPrivateLan ||
                (!isConfiguredDualStackLanRoot && initialResolved.any { !StreamUrlResolver.isPrivateLanAddress(it) })
            val initialLanHost = initialUrl.host
            val initialLanPort = initialUrl.port
            var leftLanZone = false
            val effectivePolicy = OriginZonePolicy(
                allowPrivateLan = allowPrivateLan && !initialStartedPublic,
                lanOnly = lanOnly,
            )

            var currentRequest = initialRequest.newBuilder().tag(OriginZonePolicy::class.java, effectivePolicy).build()
            var response = try {
                LanOnlyFilteringDns.setLanOnly(lanOnly)
                chain.proceed(currentRequest)
            } finally {
                LanOnlyFilteringDns.clear()
            }
            var hops = 0
            while (response.code in IptvHttpSecurity.REDIRECT_CODES && hops < IptvHttpSecurity.MAX_REDIRECTS) {
                val location = response.header("Location")?.trim().orEmpty()
                if (location.isEmpty()) break
                val nextUrl = currentRequest.url.resolve(location)
                if (nextUrl == null || !StreamUrlResolver.isSafeHttpUrl(nextUrl.toString())) {
                    response.close()
                    throw IOException("Blocked unsafe HTTP redirect target")
                }
                val targetResolved = runCatching { dns.lookup(nextUrl.host) }.getOrNull()
                if (targetResolved.isNullOrEmpty()) {
                    response.close()
                    throw IOException("Blocked HTTP redirect to unresolved/unsafe host")
                }
                if (lanOnly && targetResolved.none { DialbirdIpUtils.isAllowedLanAddressBytes(it.address) }) {
                    response.close()
                    throw IOException("Blocked LAN-only redirect outside private LAN")
                }
                val targetHasLan = targetResolved.any { StreamUrlResolver.isPrivateLanAddress(it) }
                if (targetHasLan) {
                    if (initialStartedPublic) {
                        response.close()
                        throw IOException("Blocked cross-zone redirect from public host to LAN IP")
                    }
                    if (leftLanZone) {
                        response.close()
                        throw IOException("Blocked redirect bouncing from public host back into private LAN")
                    }
                    if (!nextUrl.host.equals(initialLanHost, ignoreCase = true) || nextUrl.port != initialLanPort) {
                        response.close()
                        throw IOException("Blocked cross-host/port private-LAN redirect")
                    }
                } else if (!initialStartedPublic) {
                    leftLanZone = true
                }

                drainSmallRedirectBodyAndClose(response)
                val sameOrigin = sameOrigin(currentRequest.url, nextUrl)
                val downgradeToHttp = (currentRequest.url.isHttps || httpsOrigins.isNotEmpty()) && !nextUrl.isHttps
                val parsedNext = nextUrl.toString().toParsedHttpUrlOrNull()
                if (blockHttpsToHttpDowngrade) {
                    if (chainCarriedCredentials == null) {
                        chainCarriedCredentials = computeInitialCarriedCredentials()
                    }
                    if (downgradeToHttp && (
                            chainCarriedCredentials == true ||
                                (parsedNext != null && (
                                    StreamUrlResolver.containsKnownSecret(parsedNext, activeSecrets) ||
                                        IptvHttpSecurity.reusesNonTrivialHttpsSegments(httpsOrigins, parsedNext)
                                    ))
                            )
                    ) {
                        throw CredentialTransportException(downgraded = true)
                    }
                    if (!sameOrigin && !nextUrl.isHttps && parsedNext != null && StreamUrlResolver.containsKnownSecret(parsedNext, httpsOnlySecrets)) {
                        throw CredentialTransportException(downgraded = true)
                    }
                }
                val preserveMethod = response.code == 307 || response.code == 308
                if (GuardedHttpExecutor.rejectsForwardedBody(sameOrigin, preserveMethod, currentRequest.body != null)) {
                    throw IOException("Provider redirected an authenticated form to another origin")
                }
                val nextBuilder = currentRequest.newBuilder().url(nextUrl)
                nextBuilder.tag(
                    OriginZonePolicy::class.java,
                    OriginZonePolicy(
                        allowPrivateLan = effectivePolicy.allowPrivateLan && !leftLanZone && targetHasLan,
                        lanOnly = lanOnly,
                        rootOriginHost = rootOriginHost,
                    ),
                )
                val nextMethod = GuardedHttpExecutor.redirectedMethod(
                    method = currentRequest.method,
                    statusCode = response.code,
                    rejectMethodRewrite = currentRequest.tag(RejectMethodRewriteTag::class.java) != null,
                )
                if (nextMethod != currentRequest.method) {
                    nextBuilder.method(nextMethod, null)
                    // Drop body-credential tag once POST/PUT/PATCH body is stripped on 301/302/303 redirect.
                    nextBuilder.tag(RawBodyCredentialsTag::class.java, null)
                }
                if (!sameOrigin || downgradeToHttp) {
                    // Strip sensitive custom/auth headers on cross-origin or HTTPS->HTTP redirects
                    for (name in currentRequest.headers.names()) {
                        if (name.lowercase(Locale.ROOT) !in IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS) {
                            nextBuilder.removeHeader(name)
                        }
                    }
                }
                currentRequest = nextBuilder.build()
                if (nextUrl.isHttps && parsedNext != null) {
                    httpsOrigins.add(parsedNext)
                }
                if (chainCarriedCredentials != true) {
                    val hopHttpProbe = nextUrl.newBuilder().scheme("http").build().toString()
                    if (!StreamUrlResolver.isCredentialSafeTransport(hopHttpProbe, credentialed = false, knownSecrets = activeSecrets)) {
                        chainCarriedCredentials = true
                    }
                }
                checkTransport(currentRequest, activeSecrets, httpsOnlySecrets, downgradeToHttp, blockHttpsToHttpDowngrade)
                response = try {
                    LanOnlyFilteringDns.setLanOnly(lanOnly)
                    chain.proceed(currentRequest)
                } finally {
                    LanOnlyFilteringDns.clear()
                }
                hops++
            }
            if (response.code in IptvHttpSecurity.REDIRECT_CODES && hops >= IptvHttpSecurity.MAX_REDIRECTS) {
                response.close()
                throw IOException("Too many redirects (${IptvHttpSecurity.MAX_REDIRECTS})")
            }
            return response
        }

        private fun hasCredentialFormBody(
            request: Request,
            activeSecrets: Collection<String>,
        ): Boolean {
            if (request.tag(RawBodyCredentialsTag::class.java) != null) return true
            val form = request.body as? FormBody ?: return false
            val pairs = ArrayList<Pair<String, String>>(form.size)
            for (i in 0 until form.size) {
                pairs.add(form.name(i) to form.value(i))
            }
            return IptvHttpSecurity.hasCredentialFormPairs(pairs, activeSecrets)
        }

        private fun checkTransport(
            request: Request,
            activeSecrets: Collection<String>,
            httpsOnlySecrets: Collection<String>,
            downgraded: Boolean = false,
            blockHttpsToHttpDowngrade: Boolean = false,
        ) {
            if (request.url.isHttps) return
            val hasPrivateHeaders = StreamUrlResolver.headersContainSensitiveMaterial(request.headers, activeSecrets)
            val hasCredBody = hasCredentialFormBody(request, activeSecrets)
            if (blockHttpsToHttpDowngrade) {
                if (hasPrivateHeaders || hasCredBody ||
                    !StreamUrlResolver.isCredentialSafeTransport(request.url.toString(), hasPrivateHeaders, activeSecrets) ||
                    !StreamUrlResolver.isSafePlaybackOrProviderTransport(
                        raw = request.url.toString(),
                        httpsOnlySecrets = httpsOnlySecrets,
                        enforceHttpsOnlySecrets = true,
                        hasPrivateHeaders = hasPrivateHeaders,
                    )
                ) {
                    throw CredentialTransportException(downgraded = downgraded)
                }
                return
            }
            if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(
                    raw = request.url.toString(),
                    httpsOnlySecrets = httpsOnlySecrets,
                    enforceHttpsOnlySecrets = false,
                )
            ) {
                throw CredentialTransportException(downgraded = false)
            }
        }
    }

    private object RawBodyCredentialsTag

    private object RejectMethodRewriteTag

    actual companion object {
        actual val COIL_ACCEPT_HEADER: String = IptvHttpSecurity.COIL_ACCEPT_HEADER

        internal suspend fun <T> executeEnqueuedWithBodyCancellably(
            call: Call,
            syncReqs: SyncRequests?,
            registerWithSyncRequests: Boolean,
            readBody: (Response) -> T,
        ): T {
            val effectiveSyncReqs = if (registerWithSyncRequests) syncReqs else null
            val cancelHook = SyncCancelHandle { runCatching { call.cancel() } }
            effectiveSyncReqs?.registerCancel(cancelHook)
            val unregistered = AtomicBoolean(false)
            fun unregisterOnce() {
                if (unregistered.compareAndSet(false, true)) {
                    effectiveSyncReqs?.unregisterCancel(cancelHook)
                }
            }
            return try {
                val response = suspendCancellableCoroutine<Response> { cont ->
                    cont.invokeOnCancellation {
                        runCatching { call.cancel() }
                        unregisterOnce()
                    }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            unregisterOnce()
                            if (cont.isActive) cont.resumeWithException(e)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (cont.isCancelled) {
                                runCatching { response.close() }
                                unregisterOnce()
                                return
                            }
                            cont.resume(response) { _, res, _ ->
                                runCatching { res.close() }
                                unregisterOnce()
                            }
                        }
                    })
                }
                response.use { resp ->
                    withContext(Dispatchers.IO) {
                        // Completion callbacks cannot interrupt a blocked read. An undispatched
                        // child observes cancellation as soon as the parent begins cancelling.
                        val reading = java.util.concurrent.atomic.AtomicBoolean(true)
                        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                awaitCancellation()
                            } finally {
                                if (reading.get()) call.cancel()
                            }
                        }
                        try {
                            readBody(resp)
                        } finally {
                            reading.set(false)
                            watcher.cancel()
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) runCatching { call.cancel() }
                // A cancelled socket typically surfaces as IOException. Preserve structured
                // cancellation so the parent does not report a provider error or retry.
                currentCoroutineContext().ensureActive()
                throw t
            } finally {
                unregisterOnce()
            }
        }
        private fun defaultZonePolicyForUrl(
            url: String,
            allowPrivateLan: Boolean,
            lanOnly: Boolean = false,
            rootOriginHost: String? = null,
        ): OriginZonePolicy {
            val effectiveRoot = rootOriginHost?.trim()?.takeIf { it.isNotEmpty() } ?: if (allowPrivateLan) {
                url.toParsedHttpUrlOrNull()?.host?.takeIf { StreamUrlResolver.isPrivateLanHostString(it) }
            } else {
                null
            }
            return OriginZonePolicy(
                allowPrivateLan = allowPrivateLan,
                lanOnly = lanOnly,
                rootOriginHost = effectiveRoot,
            )
        }

        private val METHODS_REQUIRING_BODY = setOf("POST", "PUT", "PATCH")
        private val dohBootstrapClient: OkHttpClient by lazy {
            PlatformTrust.applyTo(OkHttpClient.Builder())
                .proxy(Proxy.NO_PROXY)
                .dns(Dns.SYSTEM)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(2_000, TimeUnit.MILLISECONDS)
                .readTimeout(2_500, TimeUnit.MILLISECONDS)
                .callTimeout(3_000, TimeUnit.MILLISECONDS)
                .build()
        }
        private val sharedDns = CachedIpv4FirstDns(negativeTtlMs = 15_000L)
        private val imageNegativeDns = CachedIpv4FirstDns(negativeTtlMs = 10 * 60_000L)

        /**
         * Shared guarded client. Untagged requests are fail-closed (private LAN blocked): every caller
         * that legitimately targets a private-LAN source (HDHomeRun, LAN M3U/Xtream/Stalker/Dispatcharr,
         * Jellyfin on LAN, LAN playback/recording/probes) tags an explicit [OriginZonePolicy] derived
         * from the source's own configured host. Clients derived via `newBuilder()` inherit this.
         */
        val sharedBaseClient: OkHttpClient by lazy {
            // Desktop: JDK roots + OS trust store (PlatformTrust); Android keeps its platform default.
            PlatformTrust.applyTo(OkHttpClient.Builder())
                .proxy(Proxy.NO_PROXY)
                .connectionPool(ConnectionPool(12, SHARED_BASE_POOL_KEEP_ALIVE_MINUTES, TimeUnit.MINUTES))
                .dns(LanOnlyFilteringDns(sharedDns))
                .addInterceptor(SafeRedirectAndSsrfInterceptor(sharedDns, defaultAllowPrivateLan = false))
                .addNetworkInterceptor(SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(true)
                .build()
        }

        fun createGuardedClient(
            upstreamDns: Dns = Dns.SYSTEM,
            activeSecretsProvider: () -> Collection<String> = StreamUrlResolver::activeConfiguredSecrets,
            httpsOnlySecretsProvider: () -> Collection<String> = StreamUrlResolver::httpsOnlyConfiguredSecrets,
            defaultAllowPrivateLan: Boolean = false,
            blockHttpsToHttpDowngrade: Boolean = false,
        ): OkHttpClient {
            val guardedDns = CachedIpv4FirstDns(upstreamDns)
            return PlatformTrust.applyTo(OkHttpClient.Builder())
                .proxy(Proxy.NO_PROXY)
                .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
                .dns(LanOnlyFilteringDns(guardedDns))
                .addInterceptor(
                    SafeRedirectAndSsrfInterceptor(
                        dns = guardedDns,
                        activeSecretsProvider = activeSecretsProvider,
                        httpsOnlySecretsProvider = httpsOnlySecretsProvider,
                        defaultAllowPrivateLan = defaultAllowPrivateLan,
                        blockHttpsToHttpDowngradeProvider = { blockHttpsToHttpDowngrade },
                    ),
                )
                .addNetworkInterceptor(SocketZoneGuardInterceptor(defaultAllowPrivateLan = defaultAllowPrivateLan))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(true)
                .build()
        }

        private data class JellyfinArtworkAuthBinding(
            val origin: ParsedHttpUrl,
            val authHeader: String,
        )

        private val jellyfinLoaderLock = Any()

        @Volatile
        private var jellyfinArtworkAuthRef: JellyfinArtworkAuthBinding? = null

        actual fun setJellyfinArtworkAuth(originUrl: String?, authHeader: String?) {
            val parsed = originUrl?.toParsedHttpUrlOrNull()
            val cleanHeader = authHeader?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
            synchronized(jellyfinLoaderLock) {
                if (parsed == null || cleanHeader.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(parsed.toString())) {
                    jellyfinArtworkAuthRef = null
                    return
                }
                jellyfinArtworkAuthRef = JellyfinArtworkAuthBinding(origin = parsed, authHeader = cleanHeader)
            }
        }

        fun setJellyfinArtworkAuth(origin: HttpUrl?, authHeader: String?) {
            setJellyfinArtworkAuth(origin?.toString(), authHeader)
        }

        actual fun clearJellyfinArtworkAuth() {
            synchronized(jellyfinLoaderLock) {
                jellyfinArtworkAuthRef = null
            }
        }

        actual fun resolveJellyfinArtworkAuthHeader(allowedOriginUrl: String): String? {
            val allowed = allowedOriginUrl.toParsedHttpUrlOrNull() ?: return null
            val binding = jellyfinArtworkAuthRef ?: return null
            if (!IptvHttpSecurity.sameOrigin(binding.origin, allowed)) return null
            return binding.authHeader.takeIf { it.isNotBlank() }
        }

        fun resolveJellyfinArtworkAuthHeader(allowedOrigin: HttpUrl): String? =
            resolveJellyfinArtworkAuthHeader(allowedOrigin.toString())

        private data class PlexArtworkAuthBinding(
            val origin: ParsedHttpUrl,
            val token: String,
        )

        private val plexArtworkLock = Any()

        @Volatile
        private var plexArtworkAuthRef: PlexArtworkAuthBinding? = null

        actual fun setPlexArtworkAuth(originUrl: String?, token: String?) {
            val parsed = originUrl?.toParsedHttpUrlOrNull()
            val cleanToken = token?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
            synchronized(plexArtworkLock) {
                if (parsed == null || cleanToken.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(parsed.toString())) {
                    plexArtworkAuthRef = null
                    return
                }
                plexArtworkAuthRef = PlexArtworkAuthBinding(origin = parsed, token = cleanToken)
            }
        }

        actual fun clearPlexArtworkAuth() {
            synchronized(plexArtworkLock) {
                plexArtworkAuthRef = null
            }
        }

        actual fun resolvePlexArtworkToken(candidateUrl: String): String? {
            val candidate = candidateUrl.toParsedHttpUrlOrNull() ?: return null
            val binding = plexArtworkAuthRef ?: return null
            if (!IptvHttpSecurity.sameOrigin(binding.origin, candidate)) return null
            return binding.token.takeIf { it.isNotBlank() }
        }

        actual fun clearNegativeDnsCache() {
            sharedDns.clearNegativeCache()
            imageNegativeDns.clearNegativeCache()
            ProxyTrustStore.guardedDns.clearNegativeCache()
        }

        actual fun clearDnsCaches() {
            sharedDns.clearPositiveCache()
            imageNegativeDns.clearPositiveCache()
            ProxyTrustStore.guardedDns.clearPositiveCache()
            clearNegativeDnsCache()
        }

        actual fun configureDoh(enabled: Boolean, providerId: String) {
            PublicDohResolver.configure(enabled = enabled, providerId = providerId)
            clearDnsCaches()
        }

        actual fun isDohEnabled(): Boolean = PublicDohResolver.isEnabled()

        actual fun currentDohProvider(): DohProvider = PublicDohResolver.currentProvider()

        actual fun hydrateDohPrefs(prefs: PreferencesStore) {
            PublicDohResolver.hydrateFromPrefs(prefs)
            clearDnsCaches()
        }

        actual fun isRetryableStaleStreamIo(e: IOException): Boolean =
            generateSequence<Throwable>(e) { it.cause }.take(6).any { t ->
                t is java.io.EOFException ||
                    t is java.net.SocketException ||
                    t is java.net.ProtocolException ||
                    t is StreamResetException ||
                    t is ConnectionShutdownException ||
                    t.message?.contains("unexpected end of stream", ignoreCase = true) == true
            }

        private fun validateJellyfinArtworkResponse(resp: Response): Response {
            if (!resp.isSuccessful) return resp
            val body = resp.body
            if (body.contentLength() == 0L) {
                resp.close()
                throw NonImageArtworkResponseException("empty")
            }
            val mediaType = body.contentType() ?: resp.header("Content-Type")?.toMediaTypeOrNull()
            if (mediaType != null) {
                val type = mediaType.type.lowercase(Locale.ROOT)
                val subtype = mediaType.subtype.lowercase(Locale.ROOT)
                if (type == "text" || "json" in subtype || "xml" in subtype || "html" in subtype) {
                    resp.close()
                    throw NonImageArtworkResponseException("$type/$subtype")
                }
            } else {
                val rawCt = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (rawCt.isNotEmpty() && (rawCt.startsWith("text/") || "json" in rawCt || "xml" in rawCt || "html" in rawCt)) {
                    resp.close()
                    throw NonImageArtworkResponseException(rawCt)
                }
            }
            return resp
        }

        fun createJellyfinArtworkHttpClient(
            allowedOrigin: HttpUrl,
            upstreamDns: Dns? = null,
            authHeaderProvider: () -> String? = { resolveJellyfinArtworkAuthHeader(allowedOrigin) },
            strictHttpsProvider: () -> Boolean = StreamUrlResolver::isStrictHttpsCredentialsEnabled,
        ): OkHttpClient {
            val allowLan = StreamUrlResolver.isPrivateLanHostString(allowedOrigin.host)
            val effectiveDns = if (upstreamDns != null) CachedIpv4FirstDns(upstreamDns) else sharedDns
            return sharedBaseClient.newBuilder()
                .proxy(Proxy.NO_PROXY)
                .apply {
                    interceptors().clear()
                    networkInterceptors().clear()
                }
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(4, 15, TimeUnit.SECONDS))
                .dns(effectiveDns)
                .addInterceptor { chain ->
                    val req = chain.request()
                    if (!sameOrigin(req.url, allowedOrigin)) {
                        throw IOException("Blocked cross-origin Jellyfin artwork request")
                    }
                    val strictHttps = strictHttpsProvider()
                    val builder = req.newBuilder()
                        .header("Accept", COIL_ACCEPT_HEADER)
                        .header("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                        .tag(
                            OriginZonePolicy::class.java,
                            OriginZonePolicy(
                                allowPrivateLan = allowLan,
                                rootOriginHost = allowedOrigin.host,
                            ),
                        )
                    val authHeader = authHeaderProvider()?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
                    if (authHeader.isNotEmpty() && isTrustedJellyfinAuthOrigin(req.url, allowedOrigin) && (req.url.isHttps || !strictHttps)) {
                        builder.header("Authorization", authHeader)
                    }
                    val prepared = builder.build()
                    val resp = try {
                        chain.proceed(prepared)
                    } catch (e: IOException) {
                        if (!prepared.method.equals("GET", ignoreCase = true) ||
                            chain.call().isCanceled() ||
                            !isRetryableStaleStreamIo(e)
                        ) {
                            throw e
                        }
                        chain.proceed(prepared.newBuilder().header("Connection", "close").build())
                    }
                    validateJellyfinArtworkResponse(resp)
                }
                .addInterceptor(
                    SafeRedirectAndSsrfInterceptor(
                        dns = effectiveDns,
                        defaultAllowPrivateLan = false,
                        blockHttpsToHttpDowngradeProvider = strictHttpsProvider,
                    ),
                )
                .addInterceptor { chain ->
                    val req = chain.request()
                    val strictHttps = strictHttpsProvider()
                    if (!isAllowedJellyfinArtworkUrl(req.url, allowedOrigin, strictHttps = strictHttps)) {
                        throw IOException("Blocked redirected cross-origin Jellyfin artwork request")
                    }
                    val isCrossHost = !req.url.host.equals(allowedOrigin.host, ignoreCase = true)
                    val builder = req.newBuilder()
                    if (isCrossHost) {
                        val resolved = runCatching { effectiveDns.lookup(req.url.host) }.getOrNull()
                        if (resolved.isNullOrEmpty() || resolved.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
                            throw IOException("Blocked redirected cross-origin Jellyfin artwork request to private LAN IP")
                        }
                        builder.tag(OriginZonePolicy::class.java, OriginZonePolicy(allowPrivateLan = false, lanOnly = false))
                    }
                    if (!isTrustedJellyfinAuthOrigin(req.url, allowedOrigin)) {
                        builder.removeHeader("Authorization")
                    } else if (req.header("Authorization").isNullOrBlank()) {
                        val authHeader = authHeaderProvider()?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
                        if (authHeader.isNotEmpty() && (req.url.isHttps || !strictHttps)) {
                            builder.header("Authorization", authHeader)
                        }
                    }
                    chain.proceed(builder.build())
                }
                .addNetworkInterceptor { chain ->
                    val req = chain.request()
                    if (!isAllowedJellyfinArtworkUrl(req.url, allowedOrigin, strictHttps = strictHttpsProvider())) {
                        throw IOException("Blocked redirected cross-origin Jellyfin artwork request")
                    }
                    if (!isTrustedJellyfinAuthOrigin(req.url, allowedOrigin) && !req.header("Authorization").isNullOrBlank()) {
                        throw IOException("Blocked unauthorized cross-origin Jellyfin artwork credential header")
                    }
                    chain.proceed(req)
                }
                .addNetworkInterceptor(SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .callTimeout(35, TimeUnit.SECONDS)
                .build()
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

        fun isTrustedJellyfinAuthOrigin(candidate: HttpUrl, allowedOrigin: HttpUrl): Boolean =
            sameOrigin(candidate, allowedOrigin)

        fun isAllowedJellyfinArtworkUrl(
            candidate: HttpUrl,
            allowedOrigin: HttpUrl,
            strictHttps: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        ): Boolean {
            if (!StreamUrlResolver.isSafeHttpUrl(candidate.toString())) return false
            if (sameOrigin(candidate, allowedOrigin)) return true
            if (strictHttps && allowedOrigin.isHttps && !candidate.isHttps) return false
            if (candidate.host.equals(allowedOrigin.host, ignoreCase = true)) {
                // Prevent cross-port private-LAN pivots while still allowing public-host CDN port variance.
                return !StreamUrlResolver.isPrivateLanHostString(allowedOrigin.host) || candidate.port == allowedOrigin.port
            }
            return StreamUrlResolver.isPublicNonLanHttpUrl(candidate.toString())
        }

        fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                a.port == b.port

        fun createArtworkHttpClient(): OkHttpClient =
            PlatformTrust.applyTo(OkHttpClient.Builder())
                .proxy(Proxy.NO_PROXY)
                .connectionPool(ConnectionPool(6, 1, TimeUnit.MINUTES))
                .dns(imageNegativeDns)
                .addInterceptor { chain ->
                    val original = chain.request()
                    val builder = original.newBuilder()
                        .header("Accept", COIL_ACCEPT_HEADER)
                    val lanOrigin = LanArtworkOriginPolicy.pinnedLanOriginFor(
                        original.url.host,
                        original.url.port,
                        LanArtworkOriginPolicy.configuredLanOrigins(),
                    )
                    if (lanOrigin != null) {
                        builder.tag(
                            OriginZonePolicy::class.java,
                            OriginZonePolicy(allowPrivateLan = true, rootOriginHost = original.url.host),
                        )
                        builder.tag(LanArtworkOriginPolicy.Pin::class.java, lanOrigin)
                    } else {
                        builder.tag(OriginZonePolicy::class.java, OriginZonePolicy(allowPrivateLan = false))
                    }
                    val plexToken = resolvePlexArtworkToken(original.url.toString())
                    val strictHttps = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
                    if (plexToken != null && (original.url.isHttps || !strictHttps)) {
                        if (original.header("X-Plex-Token").isNullOrBlank()) {
                            builder.header("X-Plex-Token", plexToken)
                        }
                    } else if (!original.header("X-Plex-Token").isNullOrBlank()) {
                        builder.removeHeader("X-Plex-Token")
                    }
                    chain.proceed(builder.build())
                }
                .addInterceptor(
                    SafeRedirectAndSsrfInterceptor(
                        dns = imageNegativeDns,
                        defaultAllowPrivateLan = false,
                        blockHttpsToHttpDowngradeProvider = StreamUrlResolver::isStrictHttpsCredentialsEnabled,
                    ),
                )
                .addNetworkInterceptor { chain ->
                    val req = chain.request()
                    if (!req.header("X-Plex-Token").isNullOrBlank()) {
                        val trusted = resolvePlexArtworkToken(req.url.toString()) != null &&
                            (req.url.isHttps || !StreamUrlResolver.isStrictHttpsCredentialsEnabled())
                        if (!trusted) {
                            throw IOException("Blocked unauthorized cross-origin Plex artwork token")
                        }
                    }
                    chain.proceed(req)
                }
                .addNetworkInterceptor(LanArtworkOriginPolicy.hopGuardNetworkInterceptor())
                .addNetworkInterceptor(SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
    }
}
