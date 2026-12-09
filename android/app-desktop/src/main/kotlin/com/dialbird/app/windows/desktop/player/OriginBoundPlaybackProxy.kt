package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.io.StringWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Localhost (`127.0.0.1`) origin-bound HTTP/HTTPS playback proxy for `libmpv`.
 *
 * Prevents `libmpv` / FFmpeg from leaking `Authorization`, `Cookie`, or token headers across
 * cross-origin HTTP redirects or cross-origin HLS sub-playlists/segments/keys:
 * - Auth headers & cookies are forwarded ONLY when `scheme + host + normalizedPort` matches
 *   the initial playback request's [OriginKey].
 * - On any cross-origin redirect or cross-origin HLS resource fetch, all auth headers and
 *   cookies are stripped.
 * - HLS `.m3u8` playlists are rewritten to route sub-resources back through the proxy while
 *   blocking unsafe schemes (`file:`, `lua:`, `memory:`, `app:`, `avfilter:`, etc.).
 */
internal class OriginBoundPlaybackProxy(
    providedUpstreamClient: OkHttpClient? = null,
) : Closeable {
    private val ownsUpstreamClient: Boolean = providedUpstreamClient == null
    private val upstreamClient: OkHttpClient = providedUpstreamClient ?: defaultClient()

    data class OriginKey(
        val scheme: String,
        val host: String,
        val normalizedPort: Int,
    ) {
        fun toOriginUrl(): String {
            val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
            return "$scheme://$formattedHost:$normalizedPort/"
        }

        companion object {
            fun from(parsed: ParsedHttpUrl): OriginKey {
                val cleanScheme = parsed.scheme.trim().lowercase(Locale.ROOT)
                val cleanHost = parsed.host
                    .trim()
                    .trimEnd('.')
                    .removePrefix("[")
                    .removeSuffix("]")
                    .lowercase(Locale.ROOT)
                return OriginKey(
                    scheme = cleanScheme,
                    host = cleanHost,
                    normalizedPort = parsed.port,
                )
            }

            fun fromUrl(rawUrl: String): OriginKey? {
                val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: return null
                return from(parsed)
            }
        }
    }

    internal data class ProxySession(
        val sessionId: String,
        val allowedOrigin: OriginKey,
        val userAgent: String,
        val headers: Map<String, String>,
        val allowPrivateLan: Boolean,
        val allowLoopback: Boolean,
        val verifyHost: String? = null,
        val credentialed: Boolean = false,
    )

    private data class ClientCacheKey(
        val verifyHost: String?,
        val loopback: Boolean,
    )

    private val token: String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        ByteArray(24).also(SecureRandom()::nextBytes),
    )
    private val tokenBytes: ByteArray = token.toByteArray(StandardCharsets.US_ASCII)
    private val sessionSeq = AtomicLong(0L)
    private val sessions = ConcurrentHashMap<String, ProxySession>()
    private val derivedClients = ConcurrentHashMap<ClientCacheKey, OkHttpClient>()
    private val closed = AtomicBoolean(false)
    private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val acceptExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-mpv-proxy-accept").apply { isDaemon = true }
    }
    private val workerExecutor: ExecutorService = ThreadPoolExecutor(
        16,
        32,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(128),
        { r -> Thread(r, "dialbird-mpv-proxy-worker").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    val boundPort: Int get() = serverSocket.localPort

    init {
        acceptExecutor.execute {
            while (!closed.get() && !serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    break
                }
                if (closed.get()) {
                    runCatching { client.close() }
                    break
                }
                try {
                    workerExecutor.execute { handleClient(client) }
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        }
    }

    fun registerSession(
        targetUrl: String,
        userAgent: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
        allowLoopback: Boolean = allowPrivateLan && isLoopbackHttpUrl(targetUrl),
        verifyHost: String? = null,
    ): String {
        check(!closed.get()) { "OriginBoundPlaybackProxy is closed" }
        val parsed = targetUrl.trim().toParsedHttpUrlOrNull()
            ?: throw IllegalArgumentException("Proxy requires http/https URL: $targetUrl")
        val origin = OriginKey.from(parsed)
        val sid = "s${sessionSeq.incrementAndGet()}"
        val sanitizedHeaders = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            val cleanKey = LibMpvNative.stripCrlfAndControl(k).replace(":", "").trim()
            if (cleanKey.isEmpty()) continue
            val cleanVal = LibMpvNative.stripCrlfAndControl(v).trim()
            sanitizedHeaders[cleanKey] = cleanVal
        }
        val cleanUa = LibMpvNative.stripCrlfAndControl(userAgent).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val session = ProxySession(
            sessionId = sid,
            allowedOrigin = origin,
            userAgent = cleanUa,
            headers = sanitizedHeaders,
            credentialed = StreamUrlResolver.hasPrivateHeaders(sanitizedHeaders) ||
                hasUrlCredentials(parsed),
            allowPrivateLan = allowPrivateLan,
            allowLoopback = allowLoopback,
            verifyHost = verifyHost?.trim()?.takeIf { it.isNotEmpty() },
        )
        require(isAllowedUpstreamUrl(parsed, session)) {
            "Blocked upstream playback target: ${parsed.host}"
        }
        sessions[sid] = session
        return buildProxyFetchUrl(sid, parsed.toString())
    }

    fun registerExternalSubtitleSession(
        targetUrl: String,
        userAgent: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
        allowLoopback: Boolean = allowPrivateLan && isLoopbackHttpUrl(targetUrl),
        verifyHost: String? = null,
    ): String {
        val parsed = targetUrl.trim().toParsedHttpUrlOrNull()
            ?: throw IllegalArgumentException("External subtitle requires http/https URL: $targetUrl")
        if (!allowLoopback && !isDnsZoneAllowed(parsed, allowPrivateLan = allowPrivateLan, dns = upstreamClient.dns)) {
            throw IllegalArgumentException("External subtitle target failed DNS/IP-zone SSRF check: ${parsed.host}")
        }
        return registerSession(
            targetUrl = targetUrl,
            userAgent = userAgent,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
            allowLoopback = allowLoopback,
            verifyHost = verifyHost,
        )
    }

    fun unregisterSession(proxyUrlOrSessionId: String) {
        val sid = if (proxyUrlOrSessionId.startsWith("http://", ignoreCase = true)) {
            val parsed = proxyUrlOrSessionId.toParsedHttpUrlOrNull()
            parsed?.queryParameter("s")
        } else {
            proxyUrlOrSessionId
        }
        if (!sid.isNullOrBlank()) {
            sessions.remove(sid)
        }
    }

    private fun buildProxyFetchUrl(sessionId: String, upstreamUrl: String): String {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(upstreamUrl.toByteArray(StandardCharsets.UTF_8))
        return "http://127.0.0.1:$boundPort/$token/fetch?s=$sessionId&u=$encoded"
    }

    private fun handleClient(client: Socket) {
        try {
            client.use { sock ->
                sock.soTimeout = 30_000
                val input = BufferedInputStream(sock.inputStream, 8192)
                val output = sock.getOutputStream()

                val headerLines = ArrayList<String>()
                val lineBuf = StringBuilder()
                var totalBytes = 0
                var terminated = false
                while (totalBytes < MAX_HEADER_BYTES) {
                    val b = input.read()
                    if (b < 0) return
                    totalBytes++
                    val ch = b.toChar()
                    if (ch == '\n') {
                        val line = lineBuf.toString().trimEnd('\r')
                        lineBuf.clear()
                        if (line.isEmpty()) {
                            terminated = true
                            break
                        }
                        headerLines.add(line)
                    } else {
                        lineBuf.append(ch)
                    }
                }
                if (!terminated || headerLines.isEmpty()) {
                    writePlainError(output, 431, "Request Header Fields Too Large")
                    return
                }

                val reqParts = headerLines.first().split(' ')
                if (reqParts.size < 2) {
                    writePlainError(output, 400, "Bad Request")
                    return
                }
                val method = reqParts[0].uppercase(Locale.ROOT)
                if (method != "GET" && method != "HEAD") {
                    writePlainError(output, 405, "Method Not Allowed")
                    return
                }

                val target = reqParts[1]
                val pathOnly = target.substringBefore('?')
                val pathSegments = pathOnly.trimStart('/').split('/')
                if (pathSegments.size < 2 || pathSegments[1] != "fetch") {
                    writePlainError(output, 404, "Not Found")
                    return
                }
                val suppliedTokenBytes = pathSegments[0].toByteArray(StandardCharsets.US_ASCII)
                if (!MessageDigest.isEqual(tokenBytes, suppliedTokenBytes)) {
                    writePlainError(output, 403, "Forbidden")
                    return
                }

                val session: ProxySession
                val parsedUpstream: ParsedHttpUrl
                if (pathSegments.size == 2) {
                    val query = parseQueryParams(target.substringAfter('?', ""))
                    val sid = query["s"].orEmpty()
                    val foundSession = sessions[sid]
                    if (foundSession == null) {
                        writePlainError(output, 404, "Unknown session")
                        return
                    }
                    val rawEncodedUrl = query["u"].orEmpty()
                    val upstreamUrl = runCatching {
                        String(Base64.getUrlDecoder().decode(rawEncodedUrl), StandardCharsets.UTF_8)
                    }.getOrNull()
                    val candidateUpstream = upstreamUrl?.toParsedHttpUrlOrNull()
                    if (candidateUpstream == null || !isAllowedUpstreamUrl(candidateUpstream, foundSession)) {
                        writePlainError(output, 403, "Blocked upstream target")
                        return
                    }
                    session = foundSession
                    parsedUpstream = candidateUpstream
                } else if (pathSegments.size >= 4) {
                    val sid = pathSegments[2]
                    val foundSession = sessions[sid]
                    if (foundSession == null) {
                        writePlainError(output, 404, "Unknown session")
                        return
                    }
                    val baseUrlStr = runCatching {
                        String(Base64.getUrlDecoder().decode(pathSegments[3]), StandardCharsets.UTF_8)
                    }.getOrNull()
                    val parsedBase = baseUrlStr?.toParsedHttpUrlOrNull()
                    if (parsedBase == null || !isAllowedUpstreamUrl(parsedBase, foundSession)) {
                        writePlainError(output, 403, "Blocked upstream base target")
                        return
                    }
                    val tail = extractDashFetchTail(target)
                    if (tail == null || !isSafeRelativeFetchTail(tail)) {
                        writePlainError(output, 403, "Blocked relative upstream path")
                        return
                    }
                    val candidateUpstream = if (tail.isEmpty()) parsedBase else parsedBase.resolve(tail)
                    if (candidateUpstream == null ||
                        OriginKey.from(candidateUpstream) != OriginKey.from(parsedBase) ||
                        !isAllowedUpstreamUrl(candidateUpstream, foundSession)
                    ) {
                        writePlainError(output, 403, "Blocked upstream target")
                        return
                    }
                    session = foundSession
                    parsedUpstream = candidateUpstream
                } else {
                    writePlainError(output, 404, "Not Found")
                    return
                }

                val rangeHeader = headerLines.drop(1)
                    .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }

                forwardWithOriginBoundRedirects(
                    session = session,
                    initialTarget = parsedUpstream,
                    method = method,
                    rangeHeader = rangeHeader,
                    output = output,
                )
            }
        } catch (_: IOException) {
            // Client aborted HTTP connection mid-transfer (e.g. seek/close).
        }
    }

    private fun forwardWithOriginBoundRedirects(
        session: ProxySession,
        initialTarget: ParsedHttpUrl,
        method: String,
        rangeHeader: String?,
        output: OutputStream,
    ) {
        var current = initialTarget
        var stillSameOrigin = isEquivalentSessionOrigin(OriginKey.from(current), session)
        val initialStartedPublic = !session.allowPrivateLan ||
            (!StreamUrlResolver.isPrivateLanHostString(session.allowedOrigin.host) &&
                !isLoopbackHostString(session.allowedOrigin.host))
        var leftLanZone = false
        var hops = 0
        while (true) {
            val currentIsLoopback = session.allowLoopback && isLoopbackHttpUrl(current.toString())
            val allowPrivateForHop = session.allowPrivateLan && !initialStartedPublic && !leftLanZone && !currentIsLoopback
            val sendAuth = stillSameOrigin && isEquivalentSessionOrigin(OriginKey.from(current), session)
            val outboundHeaders = buildOutboundHeadersForTarget(
                allowedOrigin = session.allowedOrigin,
                targetUrl = current.toString(),
                headers = session.headers,
                forceStripAuth = !sendAuth,
                verifyHost = session.verifyHost,
            )
            val client = clientForTarget(current, session)
            val reqBuilder = Request.Builder()
                .url(current.toString())
                .header("User-Agent", session.userAgent)
                .tag(
                    IptvHttpClient.OriginZonePolicy::class.java,
                    IptvHttpClient.OriginZonePolicy(
                        allowPrivateLan = allowPrivateForHop,
                        lanOnly = false,
                        rootOriginHost = session.allowedOrigin.host,
                    ),
                )
            if (method == "HEAD") {
                reqBuilder.head()
            } else {
                reqBuilder.get()
            }
            for ((k, v) in outboundHeaders) {
                if (k.equals("user-agent", ignoreCase = true)) continue
                reqBuilder.header(k, v)
            }
            if (rangeHeader != null) {
                reqBuilder.header("Range", LibMpvNative.stripCrlfAndControl(rangeHeader))
            }

            val resp: Response = try {
                client.newCall(reqBuilder.build()).execute()
            } catch (_: Throwable) {
                writePlainError(output, 502, "Upstream connection failed")
                return
            }

            if (resp.code in REDIRECT_CODES) {
                val location = resp.header("Location")?.trim()
                resp.close()
                if (location.isNullOrBlank() || hops >= MAX_REDIRECTS) {
                    writePlainError(output, 502, "Invalid or excessive redirects")
                    return
                }
                val resolvedNext = current.resolve(location)
                val downgrade = current.isHttps && resolvedNext?.isHttps == false &&
                    StreamUrlResolver.isStrictHttpsCredentialsEnabled() &&
                    (session.credentialed || hasUrlCredentials(current) || hasUrlCredentials(resolvedNext))
                if (resolvedNext == null || downgrade || !isAllowedUpstreamUrl(resolvedNext, session)) {
                    writePlainError(output, 403, "Blocked redirect target")
                    return
                }
                val nextIsLoopback = isLoopbackHttpUrl(resolvedNext.toString())
                if (nextIsLoopback && !session.allowLoopback) {
                    writePlainError(output, 403, "Blocked redirect to loopback")
                    return
                }
                val nextIsPrivateLan = !nextIsLoopback && StreamUrlResolver.isPrivateLanHostString(resolvedNext.host)
                if (nextIsPrivateLan) {
                    if (initialStartedPublic || leftLanZone) {
                        writePlainError(output, 403, "Blocked cross-zone redirect to private LAN")
                        return
                    }
                } else if (!initialStartedPublic && !nextIsLoopback) {
                    leftLanZone = true
                }
                val nextOrigin = OriginKey.from(resolvedNext)
                if (!isEquivalentSessionOrigin(nextOrigin, session)) {
                    stillSameOrigin = false
                }
                current = resolvedNext
                hops++
                continue
            }

            resp.use { finalResp ->
                val contentType = finalResp.header("Content-Type")
                val looksLikeHls = isHlsPlaylistResponse(current, contentType)
                val explicitDash = !looksLikeHls && isExplicitDashManifest(current, contentType)
                val candidateXml = !looksLikeHls && !explicitDash && isCandidateXmlForDash(contentType)
                val rewritesManifest = finalResp.isSuccessful && (looksLikeHls || explicitDash || candidateXml)
                val contentLenHint = finalResp.body?.contentLength() ?: -1L
                val shouldBufferForInspection = method != "HEAD" &&
                    rewritesManifest &&
                    (!candidateXml || contentLenHint <= MAX_PLAYLIST_BYTES)
                if (shouldBufferForInspection) {
                    val bodyBytes = readBoundedBytes(finalResp, MAX_PLAYLIST_BYTES)
                    if (bodyBytes == null) {
                        writePlainError(output, 502, "Playlist too large")
                        return
                    }
                    val rawText = bodyBytes.toString(StandardCharsets.UTF_8)
                    if (looksLikeHls && rawText.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) {
                        val rewritten = rewriteHlsPlaylistForProxy(
                            manifestText = rawText,
                            playlistBaseUrl = current,
                            session = session,
                        )
                        val outBytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                        writeHttpHeaders(
                            output = output,
                            code = finalResp.code,
                            reason = finalResp.message.ifBlank { "OK" },
                            contentType = contentType ?: "application/vnd.apple.mpegurl; charset=utf-8",
                            contentLength = outBytes.size.toLong(),
                            extraHeaders = "",
                        )
                        if (outBytes.isNotEmpty()) {
                            output.write(outBytes)
                        }
                        output.flush()
                        return
                    } else if (explicitDash || (candidateXml && looksLikeDashMpdBody(rawText))) {
                        val rewritten = rewriteDashManifestForProxy(
                            manifestText = rawText,
                            manifestBaseUrl = current,
                            session = session,
                        )
                        if (rewritten == null) {
                            writePlainError(output, 502, "Invalid DASH manifest")
                            return
                        }
                        val outBytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                        writeHttpHeaders(
                            output = output,
                            code = finalResp.code,
                            reason = finalResp.message.ifBlank { "OK" },
                            contentType = contentType ?: "application/dash+xml; charset=utf-8",
                            contentLength = outBytes.size.toLong(),
                            extraHeaders = "",
                        )
                        if (outBytes.isNotEmpty()) {
                            output.write(outBytes)
                        }
                        output.flush()
                        return
                    }
                    writeHttpHeaders(
                        output = output,
                        code = finalResp.code,
                        reason = finalResp.message.ifBlank { "OK" },
                        contentType = contentType ?: "application/octet-stream",
                        contentLength = bodyBytes.size.toLong(),
                        extraHeaders = "",
                    )
                    if (bodyBytes.isNotEmpty()) {
                        output.write(bodyBytes)
                    }
                    output.flush()
                    return
                }

                val len = when {
                    method != "HEAD" -> finalResp.body?.contentLength() ?: -1L
                    looksLikeHls || explicitDash -> -1L // The rewritten representation length is unknown on HEAD.
                    else -> finalResp.header("Content-Length")?.toLongOrNull() ?: -1L
                }
                val extra = buildString {
                    finalResp.header("Accept-Ranges")?.let {
                        append("Accept-Ranges: ").append(LibMpvNative.stripCrlfAndControl(it)).append("\r\n")
                    }
                    finalResp.header("Content-Range")?.let {
                        append("Content-Range: ").append(LibMpvNative.stripCrlfAndControl(it)).append("\r\n")
                    }
                }
                writeHttpHeaders(
                    output = output,
                    code = finalResp.code,
                    reason = finalResp.message.ifBlank { "OK" },
                    contentType = contentType ?: "application/octet-stream",
                    contentLength = len,
                    extraHeaders = extra,
                )
                if (method != "HEAD") {
                    finalResp.body?.byteStream()?.use { stream ->
                        val buf = ByteArray(64 * 1024)
                        while (!closed.get()) {
                            val n = stream.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                        }
                    }
                }
                output.flush()
            }
            return
        }
    }

    private fun clientForTarget(target: ParsedHttpUrl, session: ProxySession): OkHttpClient {
        val targetOrigin = OriginKey.from(target)
        val isLoopbackTarget = session.allowLoopback && isLoopbackHttpUrl(target.toString())
        val effectiveVerifyHost = session.verifyHost?.takeIf {
            target.isHttps && targetOrigin == session.allowedOrigin
        }
        if (effectiveVerifyHost == null && !isLoopbackTarget) {
            return upstreamClient
        }
        val key = ClientCacheKey(verifyHost = effectiveVerifyHost, loopback = isLoopbackTarget)
        return derivedClients.computeIfAbsent(key) { k ->
            val builder = upstreamClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
            if (k.loopback) {
                builder.dns(loopbackOnlyDns)
                builder.networkInterceptors().removeAll { it is IptvHttpClient.SocketZoneGuardInterceptor }
                builder.addNetworkInterceptor(loopbackOnlySocketGuard)
            }
            if (k.verifyHost != null) {
                val vh = k.verifyHost
                builder.hostnameVerifier(HostnameVerifier { _, sslSession ->
                    upstreamClient.hostnameVerifier.verify(vh, sslSession)
                })
            }
            builder.build()
        }
    }

    internal fun rewriteHlsPlaylistForProxy(
        manifestText: String,
        playlistBaseUrl: ParsedHttpUrl,
        session: ProxySession,
    ): String {
        val lines = manifestText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<String>(lines.size)
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                out.add(rawLine)
                continue
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.contains("URI=\"", ignoreCase = true)) {
                    val rewrittenTag = URI_ATTR_RE.replace(rawLine) { mr ->
                        val rawUri = mr.groupValues[1]
                        val proxied = rewritePlaylistEntryUri(rawUri, playlistBaseUrl, session)
                        if (proxied != null) "URI=\"$proxied\"" else "URI=\"\""
                    }
                    out.add(rewrittenTag)
                } else {
                    out.add(rawLine)
                }
            } else {
                val proxied = rewritePlaylistEntryUri(trimmed, playlistBaseUrl, session)
                if (proxied != null) {
                    out.add(proxied)
                }
            }
        }
        return out.joinToString("\n")
    }

    internal fun rewriteDashManifestForProxy(
        manifestText: String,
        manifestBaseUrl: ParsedHttpUrl,
        session: ProxySession,
    ): String? {
        val cleanXml = manifestText.trimStart('\uFEFF')
        if (!looksLikeDashMpdBody(cleanXml)) return null
        val doc: Document = try {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
                isNamespaceAware = true
            }
            dbf.newDocumentBuilder().parse(ByteArrayInputStream(cleanXml.toByteArray(StandardCharsets.UTF_8)))
        } catch (_: Throwable) {
            return null
        }
        val root = doc.documentElement ?: return null
        if (!localXmlName(root).equals("MPD", ignoreCase = true)) return null

        rewriteDashElement(root, manifestBaseUrl, session)

        return try {
            val tf = TransformerFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
                runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "") }
            }
            val transformer = tf.newTransformer().apply {
                setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                setOutputProperty(OutputKeys.METHOD, "xml")
                val hasXmlDecl = cleanXml.trimStart().startsWith("<?xml", ignoreCase = true)
                setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, if (hasXmlDecl) "no" else "yes")
            }
            val writer = StringWriter()
            transformer.transform(DOMSource(doc), StreamResult(writer))
            writer.toString()
        } catch (_: Throwable) {
            null
        }
    }

    private fun rewriteDashElement(
        element: Element,
        parentBaseUrl: ParsedHttpUrl,
        session: ProxySession,
    ) {
        val childElements = ArrayList<Element>()
        val childNodes = element.childNodes
        for (i in 0 until childNodes.length) {
            val node = childNodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node is Element) {
                childElements.add(node)
            }
        }

        var effectiveBaseUrl = parentBaseUrl
        var adoptedBase = false
        for (child in childElements) {
            val name = localXmlName(child)
            if (name.equals("BaseURL", ignoreCase = true)) {
                val rawBase = child.textContent?.trim().orEmpty()
                if (rawBase.isEmpty()) continue
                val resolvedBase = resolvePlaylistEntryUrl(rawBase, parentBaseUrl, session)
                if (resolvedBase != null) {
                    if (!adoptedBase) {
                        effectiveBaseUrl = resolvedBase
                        adoptedBase = true
                    }
                    child.textContent = buildProxyFetchUrl(session.sessionId, resolvedBase.toString())
                } else {
                    element.removeChild(child)
                }
            } else if (name.equals("Location", ignoreCase = true)) {
                val rawLoc = child.textContent?.trim().orEmpty()
                if (rawLoc.isEmpty()) continue
                val proxiedLoc = rewritePlaylistEntryUri(rawLoc, effectiveBaseUrl, session)
                if (proxiedLoc != null) {
                    child.textContent = proxiedLoc
                } else {
                    element.removeChild(child)
                }
            }
        }

        for (attrName in DASH_URL_ATTR_NAMES) {
            if (element.hasAttribute(attrName)) {
                val rawVal = element.getAttribute(attrName).trim()
                if (rawVal.isNotEmpty()) {
                    val proxied = rewriteDashUrlAttribute(rawVal, effectiveBaseUrl, session)
                    if (proxied != null) {
                        element.setAttribute(attrName, proxied)
                    } else {
                        element.removeAttribute(attrName)
                    }
                }
            }
        }
        val attrs = element.attributes
        for (i in attrs.length - 1 downTo 0) {
            val attr = attrs.item(i)
            val attrLocal = attr.localName ?: attr.nodeName.substringAfter(':')
            if (attrLocal == "href" && attr.nodeName.contains(":")) {
                val rawHref = attr.nodeValue?.trim().orEmpty()
                if (rawHref.isNotEmpty() && !rawHref.startsWith("urn:", ignoreCase = true)) {
                    val proxied = rewritePlaylistEntryUri(rawHref, effectiveBaseUrl, session)
                    if (proxied != null) {
                        attr.nodeValue = proxied
                    } else {
                        element.removeAttributeNode(attr as org.w3c.dom.Attr)
                    }
                }
            }
        }

        for (child in childElements) {
            val name = localXmlName(child)
            if (!name.equals("BaseURL", ignoreCase = true) && !name.equals("Location", ignoreCase = true)) {
                rewriteDashElement(child, effectiveBaseUrl, session)
            }
        }
    }

    private fun rewriteDashUrlAttribute(
        rawAttr: String,
        activeBaseUrl: ParsedHttpUrl,
        session: ProxySession,
    ): String? {
        val trimmed = rawAttr.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
        if (!DASH_TEMPLATE_TOKEN_RE.containsMatchIn(trimmed)) {
            return rewritePlaylistEntryUri(trimmed, activeBaseUrl, session)
        }
        val schemeMatch = EXPLICIT_SCHEME_RE.find(trimmed)
        if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                return null
            }
        }
        val tokens = ArrayList<String>()
        val substituted = DASH_TEMPLATE_TOKEN_RE.replace(trimmed) { mr ->
            val idx = tokens.size
            tokens.add(mr.value)
            "__DBTMPL_${idx}__"
        }
        val resolved = activeBaseUrl.resolve(substituted) ?: return null
        if (!isAllowedUpstreamUrl(resolved, session)) return null
        val baseIsPublic = !session.allowPrivateLan ||
            (!StreamUrlResolver.isPrivateLanHostString(activeBaseUrl.host) && !isLoopbackHttpUrl(activeBaseUrl.toString()))
        if (baseIsPublic && !isLoopbackHttpUrl(resolved.toString()) && StreamUrlResolver.isPrivateLanHostString(resolved.host)) {
            return null
        }
        if ("__DBTMPL_" in resolved.scheme || "__DBTMPL_" in resolved.host) return null

        val resolvedStr = resolved.toString()
        val firstTokenIdx = resolvedStr.indexOf("__DBTMPL_")
        if (firstTokenIdx < 0) {
            return buildProxyFetchUrl(session.sessionId, resolvedStr)
        }
        val authorityStart = resolvedStr.indexOf("://").let { if (it >= 0) it + 3 else return null }
        val authoritySlash = resolvedStr.indexOf('/', authorityStart)
        if (authoritySlash < 0 || firstTokenIdx <= authoritySlash) return null
        val queryIdx = resolvedStr.indexOf('?').let { if (it >= 0) it else resolvedStr.length }
        val searchLimit = minOf(firstTokenIdx, queryIdx)
        val splitSlash = resolvedStr.lastIndexOf('/', searchLimit)
        if (splitSlash < authoritySlash) return null

        val upstreamBaseDir = resolvedStr.substring(0, splitSlash + 1)
        val parsedDir = upstreamBaseDir.toParsedHttpUrlOrNull() ?: return null
        if (!isAllowedUpstreamUrl(parsedDir, session)) return null

        val rawTail = resolvedStr.substring(splitSlash + 1)
        var restoredTail = rawTail
        for ((idx, tok) in tokens.withIndex()) {
            restoredTail = restoredTail.replace("__DBTMPL_${idx}__", tok)
        }
        val encodedBase = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(upstreamBaseDir.toByteArray(StandardCharsets.UTF_8))
        return "http://127.0.0.1:$boundPort/$token/fetch/${session.sessionId}/$encodedBase/$restoredTail"
    }

    private fun resolvePlaylistEntryUrl(
        rawUri: String,
        playlistBaseUrl: ParsedHttpUrl,
        session: ProxySession,
    ): ParsedHttpUrl? {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
        val schemeMatch = EXPLICIT_SCHEME_RE.find(trimmed)
        if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                return null
            }
        }
        val resolved = playlistBaseUrl.resolve(trimmed) ?: return null
        if (!isAllowedUpstreamUrl(resolved, session)) return null
        val playlistIsPublic = !session.allowPrivateLan ||
            (!StreamUrlResolver.isPrivateLanHostString(playlistBaseUrl.host) && !isLoopbackHttpUrl(playlistBaseUrl.toString()))
        if (playlistIsPublic && !isLoopbackHttpUrl(resolved.toString()) && StreamUrlResolver.isPrivateLanHostString(resolved.host)) {
            return null
        }
        return resolved
    }

    private fun rewritePlaylistEntryUri(
        rawUri: String,
        playlistBaseUrl: ParsedHttpUrl,
        session: ProxySession,
    ): String? {
        val resolved = resolvePlaylistEntryUrl(rawUri, playlistBaseUrl, session) ?: return null
        return buildProxyFetchUrl(session.sessionId, resolved.toString())
    }

    private fun localXmlName(el: Element): String =
        el.localName ?: el.tagName.substringAfter(':')

    private fun extractDashFetchTail(target: String): String? {
        val raw = target.trimStart('/')
        var slashes = 0
        for (i in raw.indices) {
            val ch = raw[i]
            if (ch == '?') return null
            if (ch == '/') {
                slashes++
                if (slashes == 4) {
                    return raw.substring(i + 1)
                }
            }
        }
        return ""
    }

    private fun isSafeRelativeFetchTail(tail: String): Boolean {
        if (tail.isEmpty()) return true
        if (tail.startsWith("/") || '\\' in tail) return false
        if (tail.any { it.code < 0x20 || it == '\u007F' }) return false
        if (EXPLICIT_SCHEME_RE.containsMatchIn(tail.substringBefore('?'))) return false
        val pathPart = tail.substringBefore('?').substringBefore('#')
        if (pathPart.split('/').any { it == ".." }) return false
        return true
    }

    private fun readBoundedBytes(resp: Response, maxBytes: Int): ByteArray? {
        val len = resp.body?.contentLength() ?: -1L
        if (len > maxBytes) return null
        val stream = resp.body?.byteStream() ?: return ByteArray(0)
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        stream.use { s ->
            while (true) {
                val n = s.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return null
                baos.write(buf, 0, n)
            }
        }
        return baos.toByteArray()
    }

    private fun isHlsPlaylistResponse(url: ParsedHttpUrl, contentType: String?): Boolean {
        val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
        if ("mpegurl" in ct) return true
        return url.encodedPath.endsWith(".m3u8", ignoreCase = true)
    }

    private fun isExplicitDashManifest(url: ParsedHttpUrl, contentType: String?): Boolean {
        val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
        if ("dash+xml" in ct) return true
        return url.encodedPath.endsWith(".mpd", ignoreCase = true)
    }

    private fun isCandidateXmlForDash(contentType: String?): Boolean {
        val ct = contentType?.lowercase(Locale.ROOT).orEmpty()
        return "xml" in ct && "ttml" !in ct
    }

    private fun looksLikeDashMpdBody(rawText: String): Boolean {
        val sample = rawText.trimStart('\uFEFF', ' ', '\t', '\r', '\n').take(4096)
        if (sample.isEmpty()) return false
        return DASH_MPD_ROOT_RE.containsMatchIn(sample)
    }

    private fun writeHttpHeaders(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        contentLength: Long,
        extraHeaders: String,
    ) {
        val cleanReason = LibMpvNative.stripCrlfAndControl(reason).ifBlank { "OK" }
        val cleanCt = LibMpvNative.stripCrlfAndControl(contentType).ifBlank { "application/octet-stream" }
        val lenLine = if (contentLength >= 0L) "Content-Length: $contentLength\r\n" else ""
        val hdr = "HTTP/1.1 $code $cleanReason\r\n" +
            "Content-Type: $cleanCt\r\n" +
            lenLine +
            extraHeaders +
            "Connection: close\r\n\r\n"
        output.write(hdr.toByteArray(StandardCharsets.ISO_8859_1))
    }

    private fun writePlainError(output: OutputStream, code: Int, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        writeHttpHeaders(
            output = output,
            code = code,
            reason = text,
            contentType = "text/plain; charset=utf-8",
            contentLength = bytes.size.toLong(),
            extraHeaders = "",
        )
        output.write(bytes)
        output.flush()
    }

    private fun parseQueryParams(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq)
            val v = pair.substring(eq + 1)
            map[k] = v
        }
        return map
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sessions.clear()
        derivedClients.clear()
        runCatching { serverSocket.close() }
        acceptExecutor.shutdownNow()
        workerExecutor.shutdownNow()
        if (ownsUpstreamClient) {
            runCatching { upstreamClient.dispatcher.executorService.shutdown() }
            runCatching { upstreamClient.connectionPool.evictAll() }
        }
    }

    companion object {
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val EXPLICIT_SCHEME_RE = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
        private val URI_ATTR_RE = Regex("""URI="([^"]*)"""", RegexOption.IGNORE_CASE)
        private val DASH_TEMPLATE_TOKEN_RE = Regex("""\$[^$\r\n]*\$""")
        private val DASH_MPD_ROOT_RE = Regex("""<(?:[A-Za-z_][\w.\-]*:)?MPD\b""", RegexOption.IGNORE_CASE)
        private val DASH_URL_ATTR_NAMES = listOf("media", "initialization", "sourceURL", "index")

        private val SENSITIVE_HEADER_NAMES = setOf(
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
            "x-csrf-token",
            "x-xsrf-token",
        )

        private val SENSITIVE_HEADER_SUBSTRINGS = listOf(
            "auth",
            "token",
            "cookie",
            "secret",
            "session",
            "credential",
        )

        private val plexDirectAwareDns: Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                LanHostAddressPolicy.parsePlexDirectIpBytes(hostname)?.let { bytes ->
                    return listOf(InetAddress.getByAddress(hostname, bytes))
                }
                return Dns.SYSTEM.lookup(hostname)
            }
        }

        internal val guardedDns: IptvHttpClient.CachedIpv4FirstDns =
            IptvHttpClient.CachedIpv4FirstDns(plexDirectAwareDns)

        private val loopbackOnlyDns: Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addrs = Dns.SYSTEM.lookup(hostname).filter { it.isLoopbackAddress }
                if (addrs.isEmpty()) {
                    throw UnknownHostException("Blocked non-loopback address for loopback proxy target: $hostname")
                }
                return addrs
            }
        }

        private val loopbackOnlySocketGuard: Interceptor = Interceptor { chain ->
            val peerAddr = chain.connection()?.socket()?.inetAddress
            if (peerAddr != null && !peerAddr.isLoopbackAddress) {
                runCatching { chain.connection()?.socket()?.close() }
                throw IOException("Blocked non-loopback socket connection for loopback proxy session")
            }
            chain.proceed(chain.request())
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .dns(guardedDns)
            .addNetworkInterceptor(IptvHttpClient.SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        internal fun isSensitiveAuthHeader(headerName: String): Boolean {
            val low = headerName.trim().lowercase(Locale.ROOT)
            if (low.isEmpty()) return false
            if (low in SENSITIVE_HEADER_NAMES) return true
            return SENSITIVE_HEADER_SUBSTRINGS.any { it in low }
        }

        internal fun isEquivalentVerifiedPlexOrigin(
            origin: OriginKey,
            allowedOrigin: OriginKey,
            verifyHost: String?,
        ): Boolean {
            val cleanVerify = verifyHost?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: return false
            if (origin.scheme != allowedOrigin.scheme || origin.normalizedPort != allowedOrigin.normalizedPort) {
                return false
            }
            if (!origin.host.equals(cleanVerify, ignoreCase = true)) {
                return false
            }
            val plexDirectIpBytes = LanHostAddressPolicy.parsePlexDirectIpBytes(cleanVerify) ?: return false
            val allowedBytes = com.dialbird.app.data.net.DialbirdIpUtils.parseFlexibleIpv4Literal(allowedOrigin.host)
                ?: com.dialbird.app.data.net.DialbirdIpUtils.parseIpv6Literal(allowedOrigin.host)
                ?: return false
            return allowedBytes.contentEquals(plexDirectIpBytes)
        }

        internal fun isEquivalentVerifiedPlexOrigin(origin: OriginKey, session: ProxySession): Boolean =
            isEquivalentVerifiedPlexOrigin(origin, session.allowedOrigin, session.verifyHost)

        private fun isEquivalentSessionOrigin(origin: OriginKey, session: ProxySession): Boolean =
            origin == session.allowedOrigin || isEquivalentVerifiedPlexOrigin(origin, session)

        internal fun shouldForwardAuthHeaders(
            allowedOrigin: OriginKey,
            targetUrl: String,
            verifyHost: String? = null,
        ): Boolean {
            val targetOrigin = OriginKey.fromUrl(targetUrl) ?: return false
            return targetOrigin == allowedOrigin || isEquivalentVerifiedPlexOrigin(targetOrigin, allowedOrigin, verifyHost)
        }

        internal fun buildOutboundHeadersForTarget(
            allowedOrigin: OriginKey,
            targetUrl: String,
            headers: Map<String, String>,
            forceStripAuth: Boolean = false,
            verifyHost: String? = null,
        ): Map<String, String> {
            if (headers.isEmpty()) return emptyMap()
            val forwardAuth = !forceStripAuth && shouldForwardAuthHeaders(allowedOrigin, targetUrl, verifyHost)
            val out = LinkedHashMap<String, String>(headers.size)
            for ((rawKey, rawVal) in headers) {
                val cleanKey = LibMpvNative.stripCrlfAndControl(rawKey).replace(":", "").trim()
                if (cleanKey.isEmpty()) continue
                if (!forwardAuth && isSensitiveAuthHeader(cleanKey)) continue
                out[cleanKey] = LibMpvNative.stripCrlfAndControl(rawVal).trim()
            }
            return out
        }

        internal fun isLoopbackHostString(rawHost: String): Boolean {
            val host = rawHost.trim().trimEnd('.').removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
            return host == "127.0.0.1" || host == "localhost" || host == "::1" || host.startsWith("127.")
        }

        internal fun isLoopbackHttpUrl(url: String): Boolean {
            val parsed = url.trim().toParsedHttpUrlOrNull() ?: return false
            return isLoopbackHostString(parsed.host)
        }

        private fun hasUrlCredentials(url: ParsedHttpUrl): Boolean = !StreamUrlResolver.isCredentialSafeTransport(
            url.toString().replaceFirst("https://", "http://"), knownSecrets = StreamUrlResolver.activeConfiguredSecrets(),
        )

        internal fun isAllowedUpstreamUrl(parsed: ParsedHttpUrl, session: ProxySession): Boolean {
            val scheme = parsed.scheme.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return false
            val raw = parsed.toString()
            val authorityAndPath = raw.substringBefore('?').substringBefore('#')
            if ('\\' in authorityAndPath) return false
            val origin = OriginKey.from(parsed)
            if (session.allowedOrigin.scheme == "https" && !parsed.isHttps && (session.credentialed || hasUrlCredentials(parsed)) &&
                StreamUrlResolver.isStrictHttpsCredentialsEnabled()) return false
            if (isLoopbackHttpUrl(raw) || StreamUrlResolver.isPrivateLanHostString(parsed.host)) {
                if (!isEquivalentSessionOrigin(origin, session)) return false
            }
            if (session.allowLoopback && isLoopbackHttpUrl(raw)) return true
            if (!StreamUrlResolver.isSafeHttpUrl(raw)) return false
            if (!LanHostAddressPolicy.isSafeHostString(parsed.host)) return false
            if (!session.allowPrivateLan && StreamUrlResolver.isPrivateLanHostString(parsed.host)) {
                return false
            }
            return true
        }

        internal fun isAllowedTargetUrl(
            rawUrl: String,
            allowPrivateLan: Boolean,
            allowLoopback: Boolean = allowPrivateLan && isLoopbackHttpUrl(rawUrl),
        ): Boolean {
            val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: return false
            val scheme = parsed.scheme.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return false
            val raw = parsed.toString()
            val authorityAndPath = raw.substringBefore('?').substringBefore('#')
            if ('\\' in authorityAndPath) return false
            if (allowLoopback && isLoopbackHttpUrl(raw)) return true
            if (!StreamUrlResolver.isSafeHttpUrl(raw)) return false
            if (!LanHostAddressPolicy.isSafeHostString(parsed.host)) return false
            if (!allowPrivateLan && StreamUrlResolver.isPrivateLanHostString(parsed.host)) return false
            return true
        }

        internal fun isDnsZoneAllowed(
            parsed: ParsedHttpUrl,
            allowPrivateLan: Boolean,
            dns: Dns = guardedDns,
        ): Boolean {
            val resolved = runCatching { dns.lookup(parsed.host) }.getOrNull() ?: return false
            if (resolved.isEmpty()) return false
            if (resolved.any { StreamUrlResolver.isBlockedSpecialAddress(it) }) return false
            if (!allowPrivateLan && resolved.any { StreamUrlResolver.isPrivateLanAddress(it) }) return false
            return true
        }
    }
}
