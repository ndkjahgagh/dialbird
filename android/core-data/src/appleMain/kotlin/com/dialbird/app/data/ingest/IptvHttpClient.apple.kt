package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.data.platformElapsedRealtimeMs
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.headers
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpMethod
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.EOFException
import okio.IOException
import okio.Source
import okio.Timeout
import okio.buffer
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseCancel
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask
import platform.Foundation.data
import platform.Foundation.dataWithBytes
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setHTTPShouldHandleCookies
import platform.Foundation.setValue
import platform.darwin.NSObject
import platform.darwin.NSUInteger
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.EAI_NONAME
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.memcpy
import platform.posix.size_t
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6

private val appleDohClient: HttpClient by lazy {
    HttpClient(Darwin) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 2_000L
            socketTimeoutMillis = 2_500L
            requestTimeoutMillis = 3_000L
        }
    }
}

internal class AppleDnsCache(
    private val negativeTtlMs: Long = 15_000L,
    private val maxNegativeEntries: Int = 256,
    private val resolver: ((String) -> List<ByteArray>)? = null,
) {
    private data class Entry(val addresses: List<ByteArray>, val expiresAtMs: Long)

    private val lock = SynchronizedObject()
    private val positive = LinkedHashMap<String, Entry>()
    private val negative = LinkedHashMap<String, Long>()

    // A lookup that began before a flush may carry the previous network's answer, so it must not be stored.
    private var generation = 0L

    private class DohNameNotFound(host: String) : IOException("DoH NXDOMAIN for host: $host")
    internal class PosixNameNotFound(host: String, rc: Int) : IOException("Unable to resolve host: $host (getaddrinfo=$rc)")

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
        val now = platformElapsedRealtimeMs()
        val startedGeneration = synchronized(lock) {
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
            generation
        }

        val useDoh = PublicDohResolver.isEnabled() && !PublicDohPolicy.shouldBypassDoh(cleanHost)
        val resolvedRaw = try {
            when {
                resolver != null -> resolver.invoke(cleanHost)
                useDoh -> resolveViaDohRequired(cleanHost)
                else -> resolvePosix(cleanHost)
            }
        } catch (e: IOException) {
            val isDefinitiveNotFound = e is DohNameNotFound || e is PosixNameNotFound
            if (isDefinitiveNotFound && negativeTtlMs > 0L) {
                val negNow = platformElapsedRealtimeMs()
                synchronized(lock) {
                    if (generation != startedGeneration) throw e
                    if (negative.size >= maxNegativeEntries) {
                        val expired = negative.entries.filter { it.value <= negNow }.map { it.key }
                        for (k in expired) negative.remove(k)
                        if (negative.size >= maxNegativeEntries) {
                            negative.entries.minByOrNull { it.value }?.key?.let { negative.remove(it) }
                        }
                    }
                    negative[cacheKey] = negNow + negativeTtlMs
                }
            }
            throw e
        }

        val safe = resolvedRaw.filter { !DialbirdIpUtils.isBlockedSpecialAddressBytes(it) }
        if (safe.isEmpty()) {
            throw IOException("Host resolved exclusively to blocked special addresses: $cleanHost")
        }
        val ordered = safe.sortedBy { if (it.size == 4) 0 else 1 }
        val posNow = platformElapsedRealtimeMs()
        synchronized(lock) {
            if (generation != startedGeneration) return ordered
            negative.remove(cacheKey)
            if (positive.size >= 512) {
                val expired = positive.entries.filter { it.value.expiresAtMs <= posNow }.map { it.key }
                for (k in expired) positive.remove(k)
                if (positive.size >= 512) {
                    positive.entries.minByOrNull { it.value.expiresAtMs }?.key?.let { positive.remove(it) }
                }
            }
            positive[cacheKey] = Entry(ordered, posNow + POSITIVE_DNS_TTL_MS)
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
                if (rc == EAI_NONAME) {
                    throw PosixNameNotFound(host, rc)
                }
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

    private suspend fun readDohResponseBounded(resp: HttpResponse): ByteArray? {
        val channel = resp.bodyAsChannel()
        val buf = Buffer()
        val chunk = ByteArray(8_192)
        var total = 0
        while (true) {
            val n = channel.readAvailable(chunk, 0, chunk.size)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > MAX_DOH_RESPONSE_BYTES) return null
            buf.write(chunk, 0, n)
        }
        return buf.readByteArray()
    }

    private data class DohRecordResult(
        val addresses: List<ByteArray>,
        val isNegative: Boolean,
    )

    private suspend fun queryDohRecord(
        provider: DohProvider,
        accept: String,
        cleanHost: String,
        recordType: String,
    ): DohRecordResult {
        return runCatching {
            val dohUrl = PublicDohPolicy.buildDohQueryUrl(provider, cleanHost, recordType)
            val stmt = appleDohClient.prepareRequest {
                this.method = HttpMethod.Get
                url(dohUrl)
                headers {
                    append("Accept", accept)
                    append("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                }
                timeout {
                    connectTimeoutMillis = 2_000L
                    socketTimeoutMillis = 2_500L
                    requestTimeoutMillis = 3_000L
                }
            }
            stmt.execute { resp ->
                if (resp.status.value in 200..299) {
                    val bytes = readDohResponseBounded(resp)
                    if (bytes != null) {
                        val negative = PublicDohPolicy.isNegativeReply(provider, bytes)
                        val addrs = PublicDohPolicy.parseDohResponse(provider, bytes)
                        return@execute DohRecordResult(addrs, negative)
                    }
                }
                DohRecordResult(emptyList(), false)
            }
        }.getOrElse { t ->
            if (t is CancellationException) throw t
            DohRecordResult(emptyList(), false)
        }
    }

    fun resolveViaDohRequired(
        cleanHost: String,
        provider: DohProvider = PublicDohResolver.currentProvider(),
    ): List<ByteArray> {
        val accept = PublicDohPolicy.acceptHeaderFor(provider)
        val (aResult, aaaaResult) = runBlocking {
            val aDeferred = async { queryDohRecord(provider, accept, cleanHost, "A") }
            val aaaaDeferred = async { queryDohRecord(provider, accept, cleanHost, "AAAA") }
            aDeferred.await() to aaaaDeferred.await()
        }
        val out = ArrayList<ByteArray>(aResult.addresses.size + aaaaResult.addresses.size)
        out.addAll(aResult.addresses)
        out.addAll(aaaaResult.addresses)
        if (out.isEmpty()) {
            if (aResult.isNegative && aaaaResult.isNegative) throw DohNameNotFound(cleanHost)
            throw IOException("DoH lookup failed for host: $cleanHost")
        }
        return out
    }

    fun clearNegativeCache() {
        synchronized(lock) {
            generation++
            negative.clear()
        }
    }

    fun clearPositiveCache() {
        synchronized(lock) {
            generation++
            positive.clear()
        }
    }

    private companion object {
        const val MAX_DOH_RESPONSE_BYTES = 65_536
        const val POSITIVE_DNS_TTL_MS = 240_000L
    }
}

internal class DarwinNetworkIOException(
    val nsDomain: String,
    val nsCode: Long,
    message: String,
) : IOException(message)

private fun formatDarwinNetworkError(err: NSError): DarwinNetworkIOException {
    val domain = err.domain ?: ""
    val code = err.code.toLong()
    val tag = if (domain == "NSURLErrorDomain") {
        when (code) {
            -1001L -> "NSURLErrorTimedOut (-1001, timeout)"
            -1005L -> "NSURLErrorNetworkConnectionLost (-1005)"
            -1200L -> "NSURLErrorSecureConnectionFailed (-1200, TLS/SSL)"
            -1201L -> "NSURLErrorServerCertificateHasBadDate (-1201, SSL certificate)"
            -1202L -> "NSURLErrorServerCertificateUntrusted (-1202, SSL certificate)"
            -1203L -> "NSURLErrorServerCertificateHasUnknownRoot (-1203, SSL certificate)"
            -1204L -> "NSURLErrorServerCertificateNotYetValid (-1204, SSL certificate)"
            -1205L -> "NSURLErrorClientCertificateRejected (-1205, SSL certificate)"
            -1206L -> "NSURLErrorClientCertificateRequired (-1206, SSL certificate)"
            else -> "$domain:$code"
        }
    } else {
        "$domain:$code"
    }
    return DarwinNetworkIOException(
        nsDomain = domain,
        nsCode = code,
        message = "${err.localizedDescription} [$tag]",
    )
}

internal data class GuardedResponseMeta(
    val statusCode: Int,
    val headers: Map<String, List<String>>,
    val contentLength: Long,
)

internal sealed interface HeaderOutcome {
    data class Ok(val meta: GuardedResponseMeta) : HeaderOutcome
    data class Err(val error: IOException) : HeaderOutcome
}

/**
 * A hop-specific Network.framework route, configured with direct fallback disabled.
 * Kotlin must install it before passing the origin request to URLSession.
 */
interface ApplePinnedHttpRoute {
    fun configure(configuration: NSURLSessionConfiguration): Boolean
    fun close()
}

interface ApplePinnedHttpRouteProvider {
    fun createRoute(host: String, port: Int, approvedAddressLiterals: List<String>, connectTimeoutMs: Long): ApplePinnedHttpRoute?
}

object ApplePinnedHttpBridge {
    private val provider = atomic<ApplePinnedHttpRouteProvider?>(null)

    fun register(provider: ApplePinnedHttpRouteProvider) {
        this.provider.value = provider
    }

    internal fun createRoute(host: String, port: Int, addresses: List<String>, budgetMs: Long): ApplePinnedHttpRoute? =
        provider.value?.createRoute(host, port, addresses, budgetMs)
}

internal class GuardedTaskContext(
    private val route: ApplePinnedHttpRoute,
    private val ownsSessionAndRoute: Boolean = true,
    private val onRelease: ((poisoned: Boolean) -> Unit)? = null,
) {
    // Preserve response, data and completion order per hop without serializing unrelated streams.
    // Lazy so pooled requests reuse the pooled session's serial queue without allocating an unused queue.
    val delegateQueue: NSOperationQueue by lazy {
        NSOperationQueue().apply {
            maxConcurrentOperationCount = 1
            name = "com.dialbird.apple.http.transport"
        }
    }
    val headersDeferred = CompletableDeferred<HeaderOutcome>()
    // The channel's close cause is the terminal result. A reader must never wait for
    // another delegate callback after cancelFromCaller() invalidates the session.
    val dataQueue = Channel<ByteArray>(capacity = Channel.UNLIMITED)

    private val lock = SynchronizedObject()
    private val routeClosed = atomic(false)
    private val released = atomic(false)
    private var sessionRef: NSURLSession? = null
    private var taskRef: NSURLSessionDataTask? = null
    private var bufferedBytes: Long = 0L
    private var suspendedForBackpressure: Boolean = false
    private var closedByCaller: Boolean = false
    private var completedNaturally: Boolean = false

    private fun closeRouteOnce() {
        if (ownsSessionAndRoute && routeClosed.compareAndSet(false, true)) {
            runCatching { route.close() }
        }
    }

    private fun releaseOnce(poisoned: Boolean) {
        if (released.compareAndSet(false, true)) {
            onRelease?.invoke(poisoned)
        }
    }

    fun attachSessionAndTask(session: NSURLSession, task: NSURLSessionDataTask) {
        synchronized(lock) {
            sessionRef = session
            taskRef = task
        }
    }

    fun start() {
        synchronized(lock) {
            if (!closedByCaller) taskRef?.resume()
        }
    }

    fun deliverHeaders(meta: GuardedResponseMeta): Boolean = synchronized(lock) {
        if (closedByCaller) return@synchronized false
        headersDeferred.complete(HeaderOutcome.Ok(meta))
        true
    }

    fun failHeaders(error: IOException) {
        headersDeferred.complete(HeaderOutcome.Err(error))
    }

    fun enqueueChunk(bytes: ByteArray): Boolean = synchronized(lock) {
        if (closedByCaller) return@synchronized false
        bufferedBytes += bytes.size.toLong()
        if (!suspendedForBackpressure && bufferedBytes >= HIGH_WATER_BYTES) {
            taskRef?.suspend()
            suspendedForBackpressure = true
        }
        dataQueue.trySend(bytes).isSuccess
    }

    fun onBytesConsumed(count: Long) {
        if (count <= 0L) return
        synchronized(lock) {
            bufferedBytes = maxOf(0L, bufferedBytes - count)
            if (suspendedForBackpressure && bufferedBytes <= LOW_WATER_BYTES && !closedByCaller) {
                taskRef?.resume()
                suspendedForBackpressure = false
            }
        }
    }

    fun complete(transportError: IOException?) {
        val shouldComplete = synchronized(lock) {
            if (closedByCaller) {
                false
            } else {
                completedNaturally = true
                sessionRef = null
                taskRef = null
                true
            }
        }
        if (!shouldComplete) {
            releaseOnce(poisoned = false)
            return
        }
        if (!headersDeferred.isCompleted) {
            failHeaders(transportError ?: IOException("Connection closed before HTTP headers"))
        }
        dataQueue.close(transportError)
        closeRouteOnce()
        releaseOnce(poisoned = transportError != null)
    }

    fun cancelFromCaller(poisonSession: Boolean = false) {
        val (sessionToCancel, taskToCancel, wasNatural) = synchronized(lock) {
            if (closedByCaller) return
            closedByCaller = true
            val s = sessionRef
            val t = taskRef
            sessionRef = null
            taskRef = null
            Triple(s, t, completedNaturally)
        }
        val cancellation = CancellationException("HTTP request cancelled")
        dataQueue.cancel(cancellation)
        headersDeferred.cancel(cancellation)
        taskToCancel?.cancel()
        if (ownsSessionAndRoute) {
            sessionToCancel?.invalidateAndCancel()
            closeRouteOnce()
        } else {
            releaseOnce(poisoned = poisonSession && !wasNatural)
        }
    }

    companion object {
        private const val HIGH_WATER_BYTES = 2L * 1024L * 1024L
        private const val LOW_WATER_BYTES = 1L * 1024L * 1024L
    }
}

private data class SessionPoolKey(
    val hostLower: String,
    val port: Int,
    val approvedAddressKey: String,
    val connectTimeoutMs: Long,
    val readTimeoutMs: Long,
    val callTimeoutMs: Long,
)

private class PooledPinnedSession(
    val key: SessionPoolKey,
    val route: ApplePinnedHttpRoute,
) {
    private val tasksLock = SynchronizedObject()
    private val tasks = HashMap<NSURLSessionTask, GuardedTaskContext>()
    private val routeClosed = atomic(false)

    // Guarded by ApplePinnedSessionPool.poolLock.
    var session: NSURLSession? = null
    var activeTasks: Int = 0
    var lastUsedAtMs: Long = platformElapsedRealtimeMs()
    var retired: Boolean = false

    val delegateQueue = NSOperationQueue().apply {
        maxConcurrentOperationCount = 1
        name = "com.dialbird.apple.http.pool"
    }

    fun registerTask(task: NSURLSessionTask, ctx: GuardedTaskContext) {
        synchronized(tasksLock) {
            tasks[task] = ctx
        }
    }

    fun lookupTask(task: NSURLSessionTask): GuardedTaskContext? = synchronized(tasksLock) {
        tasks[task]
    }

    fun removeTask(task: NSURLSessionTask): GuardedTaskContext? = synchronized(tasksLock) {
        tasks.remove(task)
    }

    fun drainTasks(): List<GuardedTaskContext> = synchronized(tasksLock) {
        tasks.values.toList().also { tasks.clear() }
    }

    fun closeRouteOnce() {
        if (routeClosed.compareAndSet(false, true)) {
            runCatching { route.close() }
        }
    }
}

/**
 * R8: Pools pinned [NSURLSession] instances per `(host, port, approvedAddressKey, timeouts)` strictly
 * inside an active [SyncRequests] scope so sequential/parallel sync requests (Xtream API calls,
 * Stalker portal pages, XMLTV/M3U fetches) reuse TLS/TCP connections without weakening DNS pinning.
 */
private object ApplePinnedSessionPool {
    private const val MAX_SESSIONS_PER_SCOPE = 8
    private const val IDLE_EVICT_MS = 45_000L

    private class ScopePool {
        val entries = LinkedHashMap<SessionPoolKey, PooledPinnedSession>()
    }

    private class AcquireStep(
        val scope: ScopePool,
        val needRegisterHook: Boolean,
        val hit: Pair<PooledPinnedSession, NSURLSession>?,
        val startGen: Long,
    )

    private class CommitStep(
        val chosen: Pair<PooledPinnedSession, NSURLSession>?,
        val scopeClosed: Boolean,
    )

    private val poolLock = SynchronizedObject()
    private val scopes = HashMap<SyncRequests, ScopePool>()
    private var clearGeneration: Long = 0L

    private fun finishDetached(entries: List<Pair<PooledPinnedSession, NSURLSession?>>) {
        for ((entry, sess) in entries) {
            sess?.finishTasksAndInvalidate()
            entry.closeRouteOnce()
        }
    }

    private fun evictIdleLocked(
        scope: ScopePool,
        nowMs: Long,
        outDetached: MutableList<Pair<PooledPinnedSession, NSURLSession?>>,
    ) {
        val expiredKeys = ArrayList<SessionPoolKey>()
        for ((k, entry) in scope.entries) {
            if (entry.activeTasks == 0 && (nowMs - entry.lastUsedAtMs) >= IDLE_EVICT_MS) {
                expiredKeys.add(k)
            }
        }
        for (k in expiredKeys) {
            val entry = scope.entries.remove(k) ?: continue
            entry.retired = true
            val sess = entry.session
            entry.session = null
            outDetached.add(entry to sess)
        }
    }

    private fun evictLruIdleIfFullLocked(
        scope: ScopePool,
        outDetached: MutableList<Pair<PooledPinnedSession, NSURLSession?>>,
    ) {
        while (scope.entries.size >= MAX_SESSIONS_PER_SCOPE) {
            var oldestKey: SessionPoolKey? = null
            var oldestTs = Long.MAX_VALUE
            for ((k, entry) in scope.entries) {
                if (entry.activeTasks == 0 && entry.lastUsedAtMs < oldestTs) {
                    oldestTs = entry.lastUsedAtMs
                    oldestKey = k
                }
            }
            val keyToDrop = oldestKey ?: break
            val dropped = scope.entries.remove(keyToDrop) ?: break
            dropped.retired = true
            val sess = dropped.session
            dropped.session = null
            outDetached.add(dropped to sess)
        }
    }

    fun acquire(
        syncReqs: SyncRequests,
        key: SessionPoolKey,
        createEntry: () -> Pair<PooledPinnedSession, NSURLSession>,
    ): Pair<PooledPinnedSession, NSURLSession> {
        val nowMs = platformElapsedRealtimeMs()
        val detached = ArrayList<Pair<PooledPinnedSession, NSURLSession?>>()

        val step = synchronized(poolLock) {
            val gen = clearGeneration
            val existingScope = scopes[syncReqs]
            if (existingScope == null) {
                val createdScope = ScopePool()
                scopes[syncReqs] = createdScope
                AcquireStep(scope = createdScope, needRegisterHook = true, hit = null, startGen = gen)
            } else {
                evictIdleLocked(existingScope, nowMs, detached)
                val existing = existingScope.entries[key]
                val sess = existing?.session
                val found = if (existing != null && !existing.retired && sess != null) {
                    existing.activeTasks++
                    existing.lastUsedAtMs = nowMs
                    existing to sess
                } else {
                    null
                }
                AcquireStep(scope = existingScope, needRegisterHook = false, hit = found, startGen = gen)
            }
        }

        if (step.needRegisterHook) {
            try {
                syncReqs.registerCancel(SyncCancelHandle { closeScope(syncReqs) })
            } catch (t: Throwable) {
                closeScope(syncReqs)
                throw t
            }
        }

        if (detached.isNotEmpty()) {
            finishDetached(detached)
            detached.clear()
        }

        step.hit?.let { return it }

        val (created, createdSession) = createEntry()

        val commit = synchronized(poolLock) {
            val curScope = scopes[syncReqs]
            if (curScope !== step.scope) {
                created.retired = true
                created.session = null
                created.activeTasks = 0
                CommitStep(chosen = null, scopeClosed = true)
            } else if (clearGeneration != step.startGen) {
                // DNS cache was flushed while creating this route: allow this request to complete,
                // but mark retired so release() immediately tears it down instead of caching it.
                created.retired = true
                created.session = createdSession
                created.activeTasks = 1
                created.lastUsedAtMs = platformElapsedRealtimeMs()
                CommitStep(chosen = created to createdSession, scopeClosed = false)
            } else {
                val raceWinner = curScope.entries[key]
                val raceSess = raceWinner?.session
                if (raceWinner != null && !raceWinner.retired && raceSess != null) {
                    raceWinner.activeTasks++
                    raceWinner.lastUsedAtMs = platformElapsedRealtimeMs()
                    created.retired = true
                    created.session = null
                    created.activeTasks = 0
                    detached.add(created to createdSession)
                    CommitStep(chosen = raceWinner to raceSess, scopeClosed = false)
                } else {
                    evictLruIdleIfFullLocked(curScope, detached)
                    created.session = createdSession
                    created.activeTasks = 1
                    created.lastUsedAtMs = platformElapsedRealtimeMs()
                    curScope.entries[key] = created
                    CommitStep(chosen = created to createdSession, scopeClosed = false)
                }
            }
        }

        if (detached.isNotEmpty()) {
            finishDetached(detached)
        }

        if (commit.scopeClosed) {
            createdSession.invalidateAndCancel()
            created.closeRouteOnce()
            syncReqs.checkActive()
            throw CancellationException("Sync cancelled")
        }

        return commit.chosen ?: throw CancellationException("Sync cancelled")
    }

    fun release(
        syncReqs: SyncRequests,
        entry: PooledPinnedSession,
        task: NSURLSessionTask?,
        poisoned: Boolean,
    ) {
        if (task != null) entry.removeTask(task)
        val sessToFinish: NSURLSession? = synchronized(poolLock) {
            if (entry.activeTasks > 0) entry.activeTasks--
            entry.lastUsedAtMs = platformElapsedRealtimeMs()
            if (poisoned) {
                entry.retired = true
                val scope = scopes[syncReqs]
                if (scope != null && scope.entries[entry.key] === entry) {
                    scope.entries.remove(entry.key)
                }
            }
            if (entry.retired && entry.activeTasks == 0) {
                val s = entry.session
                entry.session = null
                s
            } else {
                null
            }
        }
        if (sessToFinish != null) {
            sessToFinish.finishTasksAndInvalidate()
            entry.closeRouteOnce()
        }
    }

    fun closeScope(syncReqs: SyncRequests) {
        val toClose = ArrayList<Pair<PooledPinnedSession, NSURLSession?>>()
        synchronized(poolLock) {
            val scope = scopes.remove(syncReqs) ?: return
            for (entry in scope.entries.values) {
                entry.retired = true
                val sess = entry.session
                entry.session = null
                entry.activeTasks = 0
                toClose.add(entry to sess)
            }
            scope.entries.clear()
        }
        for ((entry, sess) in toClose) {
            for (ctx in entry.drainTasks()) {
                ctx.cancelFromCaller()
            }
            sess?.invalidateAndCancel()
            entry.closeRouteOnce()
        }
    }

    fun clearAll() {
        val detachedIdle = ArrayList<Pair<PooledPinnedSession, NSURLSession?>>()
        synchronized(poolLock) {
            clearGeneration++
            for (scope in scopes.values) {
                for (entry in scope.entries.values) {
                    entry.retired = true
                    if (entry.activeTasks == 0) {
                        val sess = entry.session
                        entry.session = null
                        detachedIdle.add(entry to sess)
                    }
                }
                scope.entries.clear()
            }
        }
        finishDetached(detachedIdle)
    }
}

// POSIX resolution is synchronous. Keep outstanding workers bounded and stop waiting on cancellation.
private val guardedDnsWorkers = kotlinx.coroutines.CoroutineScope(
    kotlinx.coroutines.SupervisorJob() + Dispatchers.IO.limitedParallelism(8),
)

internal class AppleConnectionBudget(connectMs: Long, callMs: Long, private val started: Long = platformElapsedRealtimeMs()) {
    private val limit = minOf(connectMs.takeIf { it > 0 } ?: 240_000L, callMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
    fun remaining(now: Long = platformElapsedRealtimeMs()): Long {
        val remaining = limit - (now - started).coerceAtLeast(0L)
        if (remaining <= 0L) throw IOException("Guarded HTTP connection timed out")
        return remaining
    }
}
private object GuardedAppleHttpTransport {
    private fun buildResponseMeta(httpResp: NSHTTPURLResponse): GuardedResponseMeta {
        val headerMap = LinkedHashMap<String, MutableList<String>>()
        for ((rawKey, rawVal) in httpResp.allHeaderFields) {
            val key = (rawKey as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val value = (rawVal as? String) ?: rawVal?.toString() ?: continue
            headerMap.getOrPut(key) { ArrayList(1) }.add(value)
        }
        val contentLength = httpResp.expectedContentLength.let { len ->
            if (len >= 0L) len else {
                findHeaderIgnoreCase(headerMap, "Content-Length")?.toLongOrNull() ?: -1L
            }
        }
        return GuardedResponseMeta(
            statusCode = httpResp.statusCode.toInt(),
            headers = headerMap,
            contentLength = contentLength,
        )
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun copyNsData(data: NSData): ByteArray? {
        val byteLen = data.length.toInt()
        if (byteLen <= 0) return null
        val srcPtr = data.bytes ?: return null
        val bytes = ByteArray(byteLen)
        bytes.usePinned { pinned ->
            platform.posix.memcpy(pinned.addressOf(0), srcPtr, data.length.convert<size_t>())
        }
        return bytes
    }

    private fun buildSessionConfiguration(
        readTimeoutMs: Long,
        callTimeoutMs: Long,
    ): NSURLSessionConfiguration = NSURLSessionConfiguration.ephemeralSessionConfiguration().apply {
        URLCache = null
        HTTPCookieStorage = null
        HTTPShouldSetCookies = false
        requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
        waitsForConnectivity = false
        timeoutIntervalForRequest = if (readTimeoutMs <= 0L) {
            UNBOUNDED_STREAM_TIMEOUT_SEC
        } else {
            maxOf(1.0, readTimeoutMs.toDouble() / 1000.0)
        }
        timeoutIntervalForResource = if (callTimeoutMs <= 0L) {
            UNBOUNDED_STREAM_TIMEOUT_SEC
        } else {
            maxOf(5.0, callTimeoutMs.toDouble() / 1000.0)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun delegate(ctx: GuardedTaskContext) = object : NSObject(), NSURLSessionDataDelegateProtocol {
        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            willPerformHTTPRedirection: NSHTTPURLResponse,
            newRequest: NSURLRequest,
            completionHandler: (NSURLRequest?) -> Unit,
        ) {
            // Suppress URLSession automatic redirects so executeWithGuardedRedirects validates every hop.
            completionHandler(null)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveResponse: NSURLResponse,
            completionHandler: (NSURLSessionResponseDisposition) -> Unit,
        ) {
            val httpResp = didReceiveResponse as? NSHTTPURLResponse
            if (httpResp == null) {
                ctx.failHeaders(IOException("Non-HTTP response"))
                completionHandler(NSURLSessionResponseCancel)
                return
            }
            val allow = ctx.deliverHeaders(buildResponseMeta(httpResp))
            completionHandler(if (allow) NSURLSessionResponseAllow else NSURLSessionResponseCancel)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveData: NSData,
        ) {
            val bytes = copyNsData(didReceiveData) ?: return
            if (!ctx.enqueueChunk(bytes)) {
                dataTask.cancel()
            }
        }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            didCompleteWithError: NSError?,
        ) {
            val ioErr = didCompleteWithError?.let(::formatDarwinNetworkError)
            ctx.complete(ioErr)
            session.finishTasksAndInvalidate()
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun pooledDelegate(entry: PooledPinnedSession) = object : NSObject(), NSURLSessionDataDelegateProtocol {
        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            willPerformHTTPRedirection: NSHTTPURLResponse,
            newRequest: NSURLRequest,
            completionHandler: (NSURLRequest?) -> Unit,
        ) {
            // Suppress URLSession automatic redirects so executeWithGuardedRedirects validates every hop.
            completionHandler(null)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveResponse: NSURLResponse,
            completionHandler: (NSURLSessionResponseDisposition) -> Unit,
        ) {
            val ctx = entry.lookupTask(dataTask)
            if (ctx == null) {
                completionHandler(NSURLSessionResponseCancel)
                return
            }
            val httpResp = didReceiveResponse as? NSHTTPURLResponse
            if (httpResp == null) {
                ctx.failHeaders(IOException("Non-HTTP response"))
                completionHandler(NSURLSessionResponseCancel)
                return
            }
            val allow = ctx.deliverHeaders(buildResponseMeta(httpResp))
            completionHandler(if (allow) NSURLSessionResponseAllow else NSURLSessionResponseCancel)
        }

        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveData: NSData,
        ) {
            val ctx = entry.lookupTask(dataTask)
            if (ctx == null) {
                dataTask.cancel()
                return
            }
            val bytes = copyNsData(didReceiveData) ?: return
            if (!ctx.enqueueChunk(bytes)) {
                dataTask.cancel()
            }
        }

        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            didCompleteWithError: NSError?,
        ) {
            val ctx = entry.removeTask(task) ?: return
            val ioErr = didCompleteWithError?.let(::formatDarwinNetworkError)
            ctx.complete(ioErr)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    suspend fun openHop(
        originUrl: ParsedHttpUrl,
        approvedAddresses: List<ByteArray>,
        method: String,
        headers: Map<String, String>,
        bodyBytes: ByteArray?,
        contentType: String?,
        connectionBudget: AppleConnectionBudget,
        readTimeoutMs: Long,
        callTimeoutMs: Long,
        syncReqs: SyncRequests?,
    ): Pair<GuardedTaskContext, GuardedResponseMeta> {
        val nsUrl = NSURL.URLWithString(originUrl.toString())
            ?: throw IOException("Invalid guarded HTTP URL")
        var forceClose = false
        val req = NSMutableURLRequest.requestWithURL(nsUrl).apply {
            setHTTPMethod(method)
            setTimeoutInterval(
                if (readTimeoutMs <= 0L) UNBOUNDED_STREAM_TIMEOUT_SEC
                else maxOf(1.0, readTimeoutMs.toDouble() / 1000.0),
            )
            setHTTPShouldHandleCookies(false)
            var hasContentType = false
            for ((k, v) in headers) {
                if (k.equals("host", ignoreCase = true)) continue
                if (k.equals("content-type", ignoreCase = true)) hasContentType = true
                if (k.equals("connection", ignoreCase = true) && v.equals("close", ignoreCase = true)) {
                    forceClose = true
                }
                setValue(v, forHTTPHeaderField = k)
            }
            if (bodyBytes != null) {
                if (!hasContentType && !contentType.isNullOrBlank()) {
                    setValue(contentType, forHTTPHeaderField = "Content-Type")
                }
                val nsData = if (bodyBytes.isEmpty()) {
                    NSData.data()
                } else {
                    bodyBytes.usePinned { pinned ->
                        NSData.dataWithBytes(pinned.addressOf(0), bodyBytes.size.convert<NSUInteger>())
                    }
                }
                setHTTPBody(nsData)
            }
        }

        val addressLiterals = approvedAddresses.take(3).map(::formatIpLiteralForConnectUrl)
        val remainingMs = connectionBudget.remaining()
        // Bound pool key cardinality without extending a caller's deadline.
        val routeMs = if (remainingMs >= 1000L) (remainingMs / 100L) * 100L else remainingMs
        val canPool = syncReqs != null &&
            !forceClose &&
            readTimeoutMs > 0L &&
            callTimeoutMs > 0L &&
            callTimeoutMs < (7L * 24L * 3600L * 1000L)

        // Keep the origin URL for platform TLS verification, SNI and Host. Each
        // connection in this session is made by the route to a vetted address.
        val ctx: GuardedTaskContext = if (canPool && syncReqs != null) {
            val poolKey = SessionPoolKey(
                hostLower = originUrl.host.lowercase(),
                port = originUrl.port,
                approvedAddressKey = addressLiterals.joinToString(","),
                connectTimeoutMs = routeMs,
                readTimeoutMs = readTimeoutMs,
                callTimeoutMs = callTimeoutMs,
            )
            val (pooledEntry, pooledSession) = ApplePinnedSessionPool.acquire(syncReqs, poolKey) {
                val route = ApplePinnedHttpBridge.createRoute(
                    originUrl.host,
                    originUrl.port,
                    addressLiterals,
                    routeMs,
                ) ?: throw IOException("Unable to establish guarded HTTP route")
                val cfg = buildSessionConfiguration(readTimeoutMs, callTimeoutMs)
                if (!route.configure(cfg)) {
                    route.close()
                    throw IOException("Unable to configure guarded HTTP route")
                }
                val entry = PooledPinnedSession(poolKey, route)
                val sess = NSURLSession.sessionWithConfiguration(
                    cfg,
                    delegate = pooledDelegate(entry),
                    delegateQueue = entry.delegateQueue,
                )
                entry to sess
            }
            try {
                syncReqs.checkActive()
                val task = pooledSession.dataTaskWithRequest(req)
                val taskCtx = GuardedTaskContext(
                    route = pooledEntry.route,
                    ownsSessionAndRoute = false,
                    onRelease = { poisoned ->
                        ApplePinnedSessionPool.release(syncReqs, pooledEntry, task, poisoned)
                    },
                )
                pooledEntry.registerTask(task, taskCtx)
                taskCtx.attachSessionAndTask(pooledSession, task)
                taskCtx
            } catch (t: Throwable) {
                ApplePinnedSessionPool.release(syncReqs, pooledEntry, task = null, poisoned = true)
                throw t
            }
        } else {
            val route = ApplePinnedHttpBridge.createRoute(
                originUrl.host,
                originUrl.port,
                addressLiterals,
                routeMs,
            ) ?: throw IOException("Unable to establish guarded HTTP route")
            val cfg = buildSessionConfiguration(readTimeoutMs, callTimeoutMs)
            if (!route.configure(cfg)) {
                route.close()
                throw IOException("Unable to configure guarded HTTP route")
            }
            val oneShotCtx = GuardedTaskContext(route)
            val session = NSURLSession.sessionWithConfiguration(
                cfg,
                delegate = delegate(oneShotCtx),
                delegateQueue = oneShotCtx.delegateQueue,
            )
            val task = session.dataTaskWithRequest(req)
            oneShotCtx.attachSessionAndTask(session, task)
            oneShotCtx
        }

        val cancelHook = SyncCancelHandle { ctx.cancelFromCaller() }
        try {
            connectionBudget.remaining()
            syncReqs?.registerCancel(cancelHook)
        } catch (t: Throwable) {
            ctx.cancelFromCaller()
            throw t
        }
        ctx.start()
        val headerWaitTimeoutMs = when {
            callTimeoutMs <= 0L && readTimeoutMs <= 0L -> 240_000L
            callTimeoutMs <= 0L -> minOf(readTimeoutMs, 240_000L)
            readTimeoutMs <= 0L -> minOf(callTimeoutMs, 240_000L)
            else -> minOf(callTimeoutMs, maxOf(readTimeoutMs, 240_000L))
        }
        val outcome = try {
            withTimeoutOrNull(headerWaitTimeoutMs) {
                ctx.headersDeferred.await()
            } ?: run {
                ctx.cancelFromCaller(poisonSession = true)
                throw IOException("HTTP request timed out waiting for headers (${callTimeoutMs}ms)")
            }
        } catch (t: Throwable) {
            syncReqs?.unregisterCancel(cancelHook)
            ctx.cancelFromCaller()
            throw t
        }
        syncReqs?.unregisterCancel(cancelHook)
        return when (outcome) {
            is HeaderOutcome.Ok -> ctx to outcome.meta
            is HeaderOutcome.Err -> {
                ctx.cancelFromCaller(poisonSession = true)
                throw outcome.error
            }
        }
    }
}

private const val UNBOUNDED_STREAM_TIMEOUT_SEC = 7.0 * 86_400.0

private fun findHeaderIgnoreCase(headers: Map<String, List<String>>, name: String): String? {
    for ((k, values) in headers) {
        if (k.equals(name, ignoreCase = true)) {
            return values.firstOrNull()
        }
    }
    return null
}

private fun formatIpLiteralForConnectUrl(bytes: ByteArray): String {
    if (bytes.size == 4) {
        return "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
    }
    return DialbirdIpUtils.canonicalizeIpv6Bytes(bytes)
}

private class OpenedStream(
    val ctx: GuardedTaskContext,
    val meta: GuardedResponseMeta,
    val finalUrl: ParsedHttpUrl,
    val syncReqs: SyncRequests?,
    val cancelHook: SyncCancelHandle,
    val readTimeoutMs: Long,
) {
    fun close(poisonSession: Boolean = false) {
        syncReqs?.unregisterCancel(cancelHook)
        ctx.cancelFromCaller(poisonSession = poisonSession)
    }
}

private class GuardedChannelOkioSource(
    private val opened: OpenedStream,
) : Source {
    private val closed = atomic(false)
    private val stagingBuffer = Buffer()

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount == 0L) return 0L
        if (byteCount < 0L) throw IllegalArgumentException("byteCount < 0: $byteCount")
        if (closed.value) throw IOException("Stream closed")
        val syncReqs = opened.syncReqs
        if (syncReqs != null) syncReqs.checkActive() else SyncRequests.checkActive()

        val targetBytes = minOf(byteCount, MAX_DRAIN_BYTES)
        while (stagingBuffer.size < targetBytes) {
            val nonBlocking = opened.ctx.dataQueue.tryReceive()
            if (nonBlocking.isSuccess) {
                val chunk = nonBlocking.getOrThrow()
                stagingBuffer.write(chunk)
                opened.ctx.onBytesConsumed(chunk.size.toLong())
                continue
            }
            if (nonBlocking.isClosed) {
                val err = nonBlocking.exceptionOrNull()
                if (err is CancellationException) throw err
                if (stagingBuffer.size > 0L) break
                if (err != null) throw err
                return -1L
            }
            if (stagingBuffer.size > 0L) break
            val awaited = try {
                runBlocking {
                    if (opened.readTimeoutMs <= 0L) {
                        opened.ctx.dataQueue.receiveCatching()
                    } else {
                        val effectiveReadTimeout = maxOf(1_000L, opened.readTimeoutMs)
                        withTimeoutOrNull(effectiveReadTimeout) {
                            opened.ctx.dataQueue.receiveCatching()
                        }
                    }
                }
            } catch (t: CancellationException) {
                opened.close()
                throw t
            } ?: run {
                val effectiveReadTimeout = maxOf(1_000L, opened.readTimeoutMs)
                opened.close(poisonSession = true)
                throw IOException("HTTP stream read timed out (${effectiveReadTimeout}ms)")
            }
            if (awaited.isSuccess) {
                val chunk = awaited.getOrThrow()
                stagingBuffer.write(chunk)
                opened.ctx.onBytesConsumed(chunk.size.toLong())
            } else {
                awaited.exceptionOrNull()?.let { throw it }
                return -1L
            }
        }

        val toWrite = minOf(byteCount, stagingBuffer.size)
        if (toWrite <= 0L) return -1L
        sink.write(stagingBuffer, toWrite)
        return toWrite
    }

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        opened.close()
    }

    companion object {
        private const val MAX_DRAIN_BYTES = 524_288L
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
        unboundedBodyTimeout: Boolean,
    ): HttpBufferedResponse = handOffStream { own ->
        val syncReqs = SyncRequests.currentSuspendOrNull()
        val callTimeout = when {
            unboundedBodyTimeout -> UNBOUNDED_BODY_CALL_TIMEOUT_MS
            longCatalogImport -> 20L * 60_000L
            else -> DEFAULT_CALL_TIMEOUT_MS
        }
        val opened = executeWithGuardedRedirects(
            url = url,
            method = "GET",
            headers = IptvHttpSecurity.sanitizeRequestHeaders(userAgent, headers),
            formBody = null,
            rawBody = null,
            contentType = null,
            zonePolicy = defaultZonePolicyForUrl(url = url, allowPrivateLan = allowPrivateLan),
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DEFAULT_READ_TIMEOUT_MS,
            callTimeoutMs = callTimeout,
            syncReqs = syncReqs,
        )
        val status = opened.meta.statusCode
        if (status !in 200..299) {
            opened.close()
            throw IOException("HTTP $status")
        }
        own(opened)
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
    ): ConditionalBufferedResult = handOffStream { own ->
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
            zonePolicy = zonePolicy ?: defaultZonePolicyForUrl(url = url, allowPrivateLan = allowPrivateLan),
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DEFAULT_READ_TIMEOUT_MS,
            callTimeoutMs = callTimeout,
            syncReqs = syncReqs,
        )
        val status = opened.meta.statusCode
        if (status == 304) {
            opened.close()
            val hasConditionalHeader = reqHeaders.entries.any { (k, v) ->
                (k.equals("If-None-Match", ignoreCase = true) || k.equals("If-Modified-Since", ignoreCase = true)) &&
                    v.isNotBlank()
            }
            if (!hasConditionalHeader) {
                throw IOException("Unexpected 304 for an unconditional request")
            }
            return@handOffStream ConditionalBufferedResult.NotModified
        }
        if (status !in 200..299) {
            opened.close()
            throw IOException("HTTP $status")
        }
        val newEtag = findHeaderIgnoreCase(opened.meta.headers, "ETag").orEmpty().trim()
        val newLastMod = findHeaderIgnoreCase(opened.meta.headers, "Last-Modified").orEmpty().trim()
        val buffered = own(opened)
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
            zonePolicy = defaultZonePolicyForUrl(url = url, allowPrivateLan = allowPrivateLan),
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DEFAULT_READ_TIMEOUT_MS,
            callTimeoutMs = DEFAULT_CALL_TIMEOUT_MS,
            syncReqs = syncReqs,
        )
        try {
            val status = opened.meta.statusCode
            if (status !in 200..299) {
                throw IOException("HTTP $status")
            }
            val bytes = readChannelBounded(opened, maxBytes.toLong(), DEFAULT_READ_TIMEOUT_MS, syncReqs)
            bytes.decodeToString()
        } finally {
            opened.close()
        }
    }

    actual suspend fun executeRawAsync(spec: HttpRequestSpec): HttpRawResponse = withContext(Dispatchers.IO) {
        val syncReqs = if (spec.registerWithSyncRequests) SyncRequests.currentSuspendOrNull() else null
        syncReqs?.checkActive()
        val policy = spec.zonePolicy ?: defaultZonePolicyForUrl(
            url = spec.url,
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
        val readTimeout = spec.readTimeoutMs ?: DEFAULT_READ_TIMEOUT_MS
        val opened = executeWithGuardedRedirects(
            url = spec.url,
            method = spec.method.trim().uppercase(),
            headers = reqHeaders,
            formBody = spec.formBody,
            rawBody = spec.rawBody,
            contentType = spec.contentType,
            zonePolicy = policy,
            connectTimeoutMs = spec.connectTimeoutMs ?: DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = readTimeout,
            callTimeoutMs = spec.callTimeoutMs ?: DEFAULT_CALL_TIMEOUT_MS,
            syncReqs = syncReqs,
            rejectMethodRewrite = spec.rejectMethodRewrite,
        )
        try {
            val bytes = readChannelBounded(opened, spec.maxResponseBytes, readTimeout, syncReqs)
            HttpRawResponse(
                code = opened.meta.statusCode,
                finalUrl = opened.finalUrl.toString(),
                bodyBytes = bytes,
                headers = opened.meta.headers,
                contentType = findHeaderIgnoreCase(opened.meta.headers, "Content-Type"),
            )
        } finally {
            opened.close()
        }
    }

    actual suspend fun openRawStreamAsync(spec: HttpRequestSpec): HttpBufferedResponse = handOffStream { own ->
        val syncReqs = if (spec.registerWithSyncRequests) SyncRequests.currentSuspendOrNull() else null
        syncReqs?.checkActive()
        val policy = spec.zonePolicy ?: defaultZonePolicyForUrl(
            url = spec.url,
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
        val readTimeout = spec.readTimeoutMs ?: DEFAULT_READ_TIMEOUT_MS
        val opened = executeWithGuardedRedirects(
            url = spec.url,
            method = spec.method.trim().uppercase(),
            headers = reqHeaders,
            formBody = spec.formBody,
            rawBody = spec.rawBody,
            contentType = spec.contentType,
            zonePolicy = policy,
            connectTimeoutMs = spec.connectTimeoutMs ?: DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = readTimeout,
            callTimeoutMs = spec.callTimeoutMs ?: DEFAULT_CALL_TIMEOUT_MS,
            syncReqs = syncReqs,
            rejectMethodRewrite = spec.rejectMethodRewrite,
        )
        own(opened)
    }

    /**
     * Headers-only status probe (used by [AppleEditorProbeRunner]) that returns the final HTTP status code
     * after guarded redirects and closes the response stream immediately without buffering live media bodies.
     */
    internal suspend fun probeStatusAsync(spec: HttpRequestSpec): Int = withContext(Dispatchers.IO) {
        val syncReqs = if (spec.registerWithSyncRequests) SyncRequests.currentSuspendOrNull() else null
        syncReqs?.checkActive()
        val policy = spec.zonePolicy ?: defaultZonePolicyForUrl(
            url = spec.url,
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
        val readTimeout = spec.readTimeoutMs ?: DEFAULT_READ_TIMEOUT_MS
        val opened = executeWithGuardedRedirects(
            url = spec.url,
            method = spec.method.trim().uppercase(),
            headers = reqHeaders,
            formBody = spec.formBody,
            rawBody = spec.rawBody,
            contentType = spec.contentType,
            zonePolicy = policy,
            connectTimeoutMs = spec.connectTimeoutMs ?: DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = readTimeout,
            callTimeoutMs = spec.callTimeoutMs ?: DEFAULT_CALL_TIMEOUT_MS,
            syncReqs = syncReqs,
            rejectMethodRewrite = spec.rejectMethodRewrite,
        )
        try {
            opened.meta.statusCode
        } finally {
            opened.close()
        }
    }

    private suspend fun readChannelBounded(
        opened: OpenedStream,
        maxBytes: Long,
        readTimeoutMs: Long,
        syncReqs: SyncRequests?,
    ): ByteArray {
        val buffer = Buffer()
        var total = 0L
        val effectiveReadTimeout = if (readTimeoutMs <= 0L) 0L else maxOf(1_000L, readTimeoutMs)
        while (true) {
            syncReqs?.checkActive()
            val received = if (effectiveReadTimeout <= 0L) {
                opened.ctx.dataQueue.receiveCatching()
            } else {
                withTimeoutOrNull(effectiveReadTimeout) {
                    opened.ctx.dataQueue.receiveCatching()
                } ?: run {
                    opened.close(poisonSession = true)
                    throw IOException("HTTP response read timed out (${effectiveReadTimeout}ms)")
                }
            }
            if (received.isSuccess) {
                val chunk = received.getOrThrow()
                total += chunk.size.toLong()
                if (total > maxBytes) {
                    opened.close()
                    throw IOException("Response exceeded $maxBytes byte limit")
                }
                buffer.write(chunk)
                opened.ctx.onBytesConsumed(chunk.size.toLong())
            } else {
                received.exceptionOrNull()?.let { throw it }
                break
            }
        }
        return buffer.readByteArray()
    }

    // withContext may discard a successful result if its caller is cancelled while dispatching back.
    private suspend fun <T> handOffStream(
        block: suspend ((OpenedStream) -> HttpBufferedResponse) -> T,
    ): T {
        var pending: OpenedStream? = null
        try {
            return withContext(Dispatchers.IO) {
                block { stream ->
                    pending = stream
                    wrapOpenedStream(stream)
                }
            }
        } catch (error: Throwable) {
            pending?.close()
            throw error
        }
    }

    private fun wrapOpenedStream(opened: OpenedStream): HttpBufferedResponse {
        val src = GuardedChannelOkioSource(opened)
        val contentType = findHeaderIgnoreCase(opened.meta.headers, "Content-Type")
        val charsetName = extractCharsetNameFromContentType(contentType)
        val contentLen = opened.meta.contentLength
        return HttpBufferedResponse(
            source = src.buffer(),
            code = opened.meta.statusCode,
            finalUrl = opened.finalUrl.toString(),
            contentType = contentType,
            charsetName = charsetName,
            contentLength = contentLen,
            closeAction = { src.close() },
            contentRangeHeader = findHeaderIgnoreCase(opened.meta.headers, "Content-Range"),
            etagHeader = findHeaderIgnoreCase(opened.meta.headers, "ETag"),
            lastModifiedHeader = findHeaderIgnoreCase(opened.meta.headers, "Last-Modified"),
        )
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
        rejectMethodRewrite: Boolean = false,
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
        if (allowPrivateLan && rootOriginHost != null &&
            !IptvHttpSecurity.normalizeHost(rootOriginHost)
                .equals(IptvHttpSecurity.normalizeHost(initialParsed.host), ignoreCase = true)
        ) {
            // Never permit a sub-request scoped to rootOriginHost to pivot onto a different private LAN host.
            allowPrivateLan = false
        }

        var currentUrl = initialParsed
        var currentMethod = method
        var currentFormBody = formBody
        var currentRawBody = rawBody
        var currentContentType = contentType
        var currentHeaders: Map<String, String> = LinkedHashMap(headers)
        fun hasCredentialBody(form: List<Pair<String, String>>?, raw: ByteArray?): Boolean =
            IptvHttpSecurity.hasCredentialFormPairs(form, activeSecrets) ||
                IptvHttpSecurity.containsJsonCredentialKeys(raw, activeSecrets)
        val hasInitialCredBody = hasCredentialBody(currentFormBody, currentRawBody)

        IptvHttpSecurity.checkTransport(
            url = currentUrl,
            headers = currentHeaders.entries.map { it.key to it.value },
            hasCredFormBody = hasInitialCredBody,
            activeSecrets = activeSecrets,
            httpsOnlySecrets = httpsOnlySecrets,
            downgraded = false,
            blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade,
        )

        var chainCarriedCredentials: Boolean? = null
        fun computeInitialCarriedCredentials(): Boolean {
            if (hasInitialCredBody) return true
            if (StreamUrlResolver.headersContainSensitiveMaterial(currentHeaders, activeSecrets)) return true
            val httpProbe = currentUrl.newBuilder().scheme("http").build().toString()
            return !StreamUrlResolver.isCredentialSafeTransport(httpProbe, credentialed = false, knownSecrets = activeSecrets)
        }

        val httpsOrigins = ArrayList<ParsedHttpUrl>(2)
        if (currentUrl.isHttps) httpsOrigins.add(currentUrl)

        val connectionBudget = AppleConnectionBudget(connectTimeoutMs, callTimeoutMs)
        suspend fun resolveInBudget(host: String): List<ByteArray> {
            val waitMs = connectionBudget.remaining()
            val worker = guardedDnsWorkers.async { sharedDns.lookup(host) }
            return try {
                withTimeoutOrNull(waitMs) { worker.await() } ?: throw IOException("Guarded DNS resolution timed out")
            } finally {
                worker.cancel()
            }
        }
        val initialResolved = resolveInBudget(currentUrl.host)
        if (initialResolved.isEmpty()) {
            throw IOException("Blocked request to unresolved/unsafe host: ${currentUrl.host}")
        }
        if (lanOnly && initialResolved.none { DialbirdIpUtils.isAllowedLanAddressBytes(it) }) {
            throw IOException("Blocked LAN-only request resolving outside private LAN")
        }
        if (!allowPrivateLan && initialResolved.any { DialbirdIpUtils.isPrivateLanAddressBytes(it) }) {
            throw PrivateLanResolutionBlocked.exception()
        }
        val isConfiguredDualStackLanRoot = allowPrivateLan &&
            rootOriginHost != null &&
            IptvHttpSecurity.normalizeHost(rootOriginHost)
                .equals(IptvHttpSecurity.normalizeHost(currentUrl.host), ignoreCase = true) &&
            (StreamUrlResolver.isPrivateLanHostString(rootOriginHost) ||
                LanHostAddressPolicy.isAllowedLanHostString(rootOriginHost)) &&
            initialResolved.any { DialbirdIpUtils.isPrivateLanAddressBytes(it) }
        val initialStartedPublic = !allowPrivateLan ||
            (!isConfiguredDualStackLanRoot && initialResolved.any { !DialbirdIpUtils.isPrivateLanAddressBytes(it) })
        var chainZone = GuardedHttpExecutor.RedirectChainZone(
            startedPublic = initialStartedPublic,
            lanOnly = lanOnly,
            lanHost = currentUrl.host,
            lanPort = currentUrl.port,
            lanIsHttps = currentUrl.isHttps,
        )

        var currentHopResolved = initialResolved
        var hops = 0
        while (true) {
            syncReqs?.checkActive()
            val effectiveAllowPrivateLan = allowPrivateLan && !chainZone.startedPublic && !chainZone.leftLan
            val permittedIps = currentHopResolved.filter { ip ->
                !DialbirdIpUtils.isBlockedSpecialAddressBytes(ip) &&
                    (!lanOnly || DialbirdIpUtils.isAllowedLanAddressBytes(ip)) &&
                    (effectiveAllowPrivateLan || !DialbirdIpUtils.isPrivateLanAddressBytes(ip))
            }
            if (permittedIps.isEmpty()) {
                if (lanOnly) {
                    throw IOException("Blocked LAN-only request resolving outside private LAN")
                }
                if (!effectiveAllowPrivateLan && currentHopResolved.any { DialbirdIpUtils.isPrivateLanAddressBytes(it) }) {
                    throw PrivateLanResolutionBlocked.exception()
                }
                throw IOException("Blocked request to unsafe or unresolved host: ${currentUrl.host}")
            }

            val (bodyBytes, resolvedBodyCt) = when {
                currentFormBody != null -> {
                    val encoded = currentFormBody.joinToString("&") { (k, v) ->
                        "${urlEncodeFormUtf8(k)}=${urlEncodeFormUtf8(v)}"
                    }
                    encoded.encodeToByteArray() to "application/x-www-form-urlencoded; charset=utf-8"
                }
                currentRawBody != null -> currentRawBody to (currentContentType ?: "application/octet-stream")
                else -> null to null
            }

            val openPair = GuardedAppleHttpTransport.openHop(
                originUrl = currentUrl,
                approvedAddresses = permittedIps,
                method = currentMethod,
                headers = currentHeaders,
                bodyBytes = bodyBytes,
                contentType = resolvedBodyCt,
                connectionBudget = connectionBudget,
                readTimeoutMs = readTimeoutMs,
                callTimeoutMs = callTimeoutMs,
                syncReqs = syncReqs,
            )

            val ctx = openPair.first
            val meta = openPair.second
            val liveHook = SyncCancelHandle { ctx.cancelFromCaller() }
            try {
                syncReqs?.registerCancel(liveHook)
            } catch (t: Throwable) {
                ctx.cancelFromCaller()
                throw t
            }

            val code = meta.statusCode
            if (code in IptvHttpSecurity.REDIRECT_CODES) {
                val location = findHeaderIgnoreCase(meta.headers, "Location")?.trim().orEmpty()
                if (location.isEmpty()) {
                    return OpenedStream(ctx, meta, currentUrl, syncReqs, liveHook, readTimeoutMs)
                }
                ctx.cancelFromCaller()
                syncReqs?.unregisterCancel(liveHook)

                if (hops >= IptvHttpSecurity.MAX_REDIRECTS) {
                    throw IOException("Too many redirects (${IptvHttpSecurity.MAX_REDIRECTS})")
                }
                val nextUrl = currentUrl.resolve(location)
                if (nextUrl == null || !StreamUrlResolver.isSafeHttpUrl(nextUrl.toString())) {
                    throw IOException("Blocked unsafe HTTP redirect target")
                }

                val targetResolved = resolveInBudget(nextUrl.host)
                if (targetResolved.isNullOrEmpty()) {
                    throw IOException("Blocked HTTP redirect to unresolved/unsafe host")
                }
                chainZone = GuardedHttpExecutor.zoneAfterRedirect(chainZone, nextUrl, targetResolved)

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
                if (GuardedHttpExecutor.rejectsForwardedBody(sameOrigin, preserveMethod, hasBody)) {
                    throw IOException("Provider redirected an authenticated form to another origin")
                }
                val nextMethod = GuardedHttpExecutor.redirectedMethod(currentMethod, code, rejectMethodRewrite)
                if (nextMethod != currentMethod) {
                    currentMethod = nextMethod
                    currentFormBody = null
                    currentRawBody = null
                    currentContentType = null
                }
                currentHeaders = GuardedHttpExecutor.headersAfterRedirect(currentHeaders, currentUrl, nextUrl, downgradeToHttp)
                currentUrl = nextUrl
                currentHopResolved = targetResolved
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
                    hasCredFormBody = hasCredentialBody(currentFormBody, currentRawBody),
                    activeSecrets = activeSecrets,
                    httpsOnlySecrets = httpsOnlySecrets,
                    downgraded = downgradeToHttp,
                    blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade,
                )
                hops++
                continue
            }

            return OpenedStream(ctx, meta, currentUrl, syncReqs, liveHook, readTimeoutMs)
        }
    }

    actual data class OriginZonePolicy actual constructor(
        actual val allowPrivateLan: Boolean,
        actual val lanOnly: Boolean,
        actual val rootOriginHost: String?,
    )

    private fun defaultZonePolicyForUrl(
        url: String,
        allowPrivateLan: Boolean,
        lanOnly: Boolean = false,
        rootOriginHost: String? = null,
    ): OriginZonePolicy {
        val effectiveRoot = rootOriginHost?.trim()?.takeIf { it.isNotEmpty() } ?: if (allowPrivateLan) {
            url.toParsedHttpUrlOrNull()?.host?.takeIf {
                StreamUrlResolver.isPrivateLanHostString(it) || LanHostAddressPolicy.isAllowedLanHostString(it)
            }
        } else {
            null
        }
        return OriginZonePolicy(
            allowPrivateLan = allowPrivateLan,
            lanOnly = lanOnly,
            rootOriginHost = effectiveRoot,
        )
    }

    actual companion object {
        actual val COIL_ACCEPT_HEADER: String = IptvHttpSecurity.COIL_ACCEPT_HEADER
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 12_000L
        private const val DEFAULT_READ_TIMEOUT_MS = 45_000L
        private const val DEFAULT_CALL_TIMEOUT_MS = 240_000L
        private const val UNBOUNDED_BODY_CALL_TIMEOUT_MS = 7L * 24L * 3600L * 1000L

        private val sharedDns = AppleDnsCache(negativeTtlMs = 15_000L)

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

        private data class PlexArtworkAuthBinding(
            val origin: ParsedHttpUrl,
            val token: String,
        )

        private val plexArtworkLock = SynchronizedObject()
        private val plexArtworkAuthRef = atomic<PlexArtworkAuthBinding?>(null)

        actual fun setPlexArtworkAuth(originUrl: String?, token: String?) {
            val parsed = originUrl?.toParsedHttpUrlOrNull()
            val cleanToken = token?.let(StreamUrlResolver::sanitizeHeaderValue).orEmpty()
            synchronized(plexArtworkLock) {
                if (parsed == null || cleanToken.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(parsed.toString())) {
                    plexArtworkAuthRef.value = null
                    return
                }
                plexArtworkAuthRef.value = PlexArtworkAuthBinding(origin = parsed, token = cleanToken)
            }
        }

        actual fun clearPlexArtworkAuth() {
            synchronized(plexArtworkLock) {
                plexArtworkAuthRef.value = null
            }
        }

        actual fun resolvePlexArtworkToken(candidateUrl: String): String? {
            val candidate = candidateUrl.toParsedHttpUrlOrNull() ?: return null
            val binding = plexArtworkAuthRef.value ?: return null
            if (!IptvHttpSecurity.sameOrigin(binding.origin, candidate)) return null
            return binding.token.takeIf { it.isNotBlank() }
        }

        actual fun clearNegativeDnsCache() {
            sharedDns.clearNegativeCache()
        }

        actual fun clearDnsCaches() {
            ApplePinnedSessionPool.clearAll()
            sharedDns.clearPositiveCache()
            clearNegativeDnsCache()
        }

        actual fun configureDoh(enabled: Boolean, providerId: String) {
            PublicDohResolver.configure(enabled = enabled, providerId = providerId)
            clearDnsCaches()
        }

        actual fun isDohEnabled(): Boolean = PublicDohResolver.isEnabled()

        actual fun currentDohProvider(): DohProvider = PublicDohResolver.currentProvider()

        // Synchronous Swift bridge used only on the playback proxy's DNS queue. Swift caches
        // by provider and network generation. Never consult the POSIX cache or fall back to it.
        @Throws(Exception::class)
        fun resolvePlaybackDoh(host: String, providerId: String): List<String> {
            val provider = PublicDohResolver.currentProvider()
            if (!PublicDohResolver.isEnabled() || provider.id != providerId ||
                !StreamUrlResolver.isSafeHostString(host) || PublicDohPolicy.shouldBypassDoh(host)
            ) return emptyList()
            return sharedDns.resolveViaDohRequired(host, provider)
                .filterNot { DialbirdIpUtils.isBlockedSpecialAddressBytes(it) || DialbirdIpUtils.isPrivateLanAddressBytes(it) }
                .map(::formatIpLiteralForConnectUrl)
        }

        actual fun hydrateDohPrefs(prefs: PreferencesStore) {
            PublicDohResolver.hydrateFromPrefs(prefs)
            clearDnsCaches()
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
                    (t is DarwinNetworkIOException && (
                        (t.nsDomain == "NSURLErrorDomain" && t.nsCode == -1005L) ||
                            (t.nsDomain == "NSPOSIXErrorDomain" && (t.nsCode == 54L || t.nsCode == 32L))
                        )) ||
                    t.message?.contains("unexpected end of stream", ignoreCase = true) == true ||
                    t.message?.contains("connection reset", ignoreCase = true) == true ||
                    t.message?.contains("NSURLErrorNetworkConnectionLost", ignoreCase = true) == true ||
                    t.message?.contains("-1005") == true
            }
    }
}
