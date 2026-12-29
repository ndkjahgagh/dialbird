package com.dialbird.app.data.config

import com.dialbird.app.data.ingest.HttpMethodRewriteException
import com.dialbird.app.data.ingest.HttpRawResponse
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import io.ktor.http.encodeURLPathPart
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import okio.IOException

/**
 * Self-hosted WebDAV transport for user-owned encrypted sync blobs (`GET`, `PUT`, `MKCOL`).
 * Enforces HTTPS for all public endpoints and permits HTTP only when the user explicitly opts in
 * on a verified private-LAN host.
 */
class WebDavSyncTransport(
    private val httpClient: IptvHttpClient = IptvHttpClient(),
    internal val rawExecutor: (suspend (HttpRequestSpec) -> HttpRawResponse)? = null,
) {
    data class ValidatedEndpoint(
        val baseUrl: String,
        val parsedBase: ParsedHttpUrl,
        val allowPrivateLan: Boolean,
    )

    data class WebDavReadResult(
        val text: String?,
        val etag: String?,
        val lastModified: String? = null,
        val hadWeakEtag: Boolean = false,
    )

    class WebDavPreconditionFailedException(
        message: String = "WebDAV PUT failed with HTTP 412 Precondition Failed",
    ) : IOException(message)

    fun validateEndpoint(config: UserSyncConfig): ValidatedEndpoint {
        val rawBase = config.webDavBaseUrl.trim().trimEnd('/')
        if (rawBase.isEmpty()) throw IllegalArgumentException("WebDAV URL is required")
        if (!StreamUrlResolver.isSafeHttpUrl(rawBase)) {
            throw IllegalArgumentException("Blocked unsafe WebDAV URL")
        }
        val parsed = rawBase.toParsedHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid WebDAV URL")
        if (parsed.encodedUsername.isNotEmpty() || parsed.encodedPassword.isNotEmpty()) {
            throw IllegalArgumentException("Do not embed credentials in the WebDAV URL")
        }
        val isLan = StreamUrlResolver.isPrivateLanHostString(parsed.host)
        if (!parsed.isHttps) {
            if (!isLan || !config.webDavAllowPrivateLanHttp || StreamUrlResolver.isStrictHttpsCredentialsEnabled()) {
                throw IllegalArgumentException("WebDAV sync requires HTTPS (or explicit private-LAN HTTP opt-in)")
            }
        }
        val cleanBase = parsed.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
        return ValidatedEndpoint(baseUrl = cleanBase, parsedBase = parsed, allowPrivateLan = isLan)
    }

    fun sanitizeRelativePath(rawPath: String): List<String> {
        val clean = rawPath.trim().replace('\\', '/')
        val segments = clean.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) throw IllegalArgumentException("Sync file path must not be empty")
        for (seg in segments) {
            if (seg == "." || seg == ".." || ".." in seg || seg.any { it.code < 0x20 || it.code == 0x7F }) {
                throw IllegalArgumentException("Invalid WebDAV relative path segment")
            }
        }
        return segments
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun authHeaders(config: UserSyncConfig, endpoint: ValidatedEndpoint): Map<String, String> {
        val user = config.webDavUsername
        val pass = config.webDavPassword
        if (user.isEmpty() && pass.isEmpty()) return emptyMap()
        if (!endpoint.parsedBase.isHttps &&
            (!endpoint.allowPrivateLan || !config.webDavAllowPrivateLanHttp || StreamUrlResolver.isStrictHttpsCredentialsEnabled())
        ) {
            throw IllegalArgumentException("Blocked sending WebDAV Basic authentication over cleartext non-LAN HTTP")
        }
        require('\r' !in user && '\n' !in user && '\r' !in pass && '\n' !in pass) {
            "WebDAV credentials must not contain control characters"
        }
        require(':' !in user) {
            "WebDAV username must not contain ':'"
        }
        val token = Base64.Default.encode("$user:$pass".encodeToByteArray())
        return mapOf("Authorization" to "Basic $token")
    }

    suspend fun ensureCollection(
        config: UserSyncConfig,
        collectionSegments: List<String>,
    ) {
        if (collectionSegments.isEmpty()) return
        val endpoint = validateEndpoint(config)
        val headers = authHeaders(config, endpoint)
        var currentUrl = endpoint.baseUrl
        for (seg in collectionSegments) {
            currentUrl = "$currentUrl/${seg.encodeURLPathPart()}"
            val spec = HttpRequestSpec(
                url = "$currentUrl/",
                method = "MKCOL",
                headers = headers,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = endpoint.allowPrivateLan,
                    rootOriginHost = endpoint.parsedBase.host,
                ),
                connectTimeoutMs = 8_000L,
                readTimeoutMs = 15_000L,
                callTimeoutMs = 20_000L,
                maxResponseBytes = 256L * 1024L,
                registerWithSyncRequests = false,
                rejectMethodRewrite = true,
            )
            val code = try {
                (rawExecutor?.invoke(spec) ?: httpClient.executeRawAsync(spec)).code
            } catch (e: HttpMethodRewriteException) {
                if (e.statusCode != 301) throw redirected(spec.method, e)
                e.statusCode
            }
            // 200/201/204 = created, 405/301 = collection already exists on standard WebDAV servers
            if (code !in setOf(200, 201, 204, 301, 405)) {
                throw IOException("WebDAV MKCOL failed with HTTP $code")
            }
        }
    }

    suspend fun readTextWithEtag(
        config: UserSyncConfig,
        relativePath: String,
    ): WebDavReadResult {
        val endpoint = validateEndpoint(config)
        val segments = sanitizeRelativePath(relativePath)
        val targetUrl = "${endpoint.baseUrl}/${segments.joinToString("/") { it.encodeURLPathPart() }}"
        val resp = execute(
            HttpRequestSpec(
                url = targetUrl,
                method = "GET",
                headers = authHeaders(config, endpoint),
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = endpoint.allowPrivateLan,
                    rootOriginHost = endpoint.parsedBase.host,
                ),
                connectTimeoutMs = 8_000L,
                readTimeoutMs = 20_000L,
                callTimeoutMs = 25_000L,
                maxResponseBytes = ConfigBackupCodec.MAX_BACKUP_BYTES.toLong(),
                registerWithSyncRequests = false,
            ),
        )
        if (resp.code == 404) return WebDavReadResult(text = null, etag = null)
        if (resp.code !in 200..299) {
            throw IOException("WebDAV GET failed with HTTP ${resp.code}")
        }
        val rawEtag = resp.headers.entries
            .firstOrNull { it.key.equals("ETag", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val hadWeakEtag = rawEtag?.startsWith("W/", ignoreCase = true) == true
        val etag = rawEtag?.takeUnless { hadWeakEtag }
        val lastModified = resp.headers.entries
            .firstOrNull { it.key.equals("Last-Modified", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return WebDavReadResult(
            text = resp.bodyText,
            etag = etag,
            lastModified = lastModified,
            hadWeakEtag = hadWeakEtag,
        )
    }

    suspend fun readText(
        config: UserSyncConfig,
        relativePath: String,
    ): String? = readTextWithEtag(config, relativePath).text

    suspend fun writeText(
        config: UserSyncConfig,
        relativePath: String,
        content: String,
        expectedEtag: String? = null,
        createOnly: Boolean? = null,
        expectedLastModified: String? = null,
    ) {
        val endpoint = validateEndpoint(config)
        val segments = sanitizeRelativePath(relativePath)
        val strongExpectedEtag = expectedEtag?.trim()
            ?.takeIf { it.isNotEmpty() && !it.startsWith("W/", ignoreCase = true) }
        val cleanExpectedLastModified = expectedLastModified?.trim()?.takeIf { it.isNotEmpty() }
        val creating = createOnly ?: (expectedEtag == null && expectedLastModified == null)
        if (!creating && strongExpectedEtag == null && cleanExpectedLastModified == null) {
            throw IOException("WebDAV server supplied no version for this file. Enable strong ETags or Last-Modified before syncing.")
        }
        if (segments.size > 1 && strongExpectedEtag == null && cleanExpectedLastModified == null) {
            ensureCollection(config, segments.dropLast(1))
        }
        val targetUrl = "${endpoint.baseUrl}/${segments.joinToString("/") { it.encodeURLPathPart() }}"
        val bytes = content.encodeToByteArray()
        if (bytes.size > ConfigBackupCodec.MAX_BACKUP_BYTES) {
            throw IOException("Encrypted sync payload exceeds 2 MiB limit")
        }
        val baseHeaders = authHeaders(config, endpoint)
        val headers = when {
            creating -> baseHeaders + ("If-None-Match" to "*")
            strongExpectedEtag != null -> baseHeaders + ("If-Match" to strongExpectedEtag)
            cleanExpectedLastModified != null -> baseHeaders + ("If-Unmodified-Since" to cleanExpectedLastModified)
            else -> error("Missing WebDAV write condition")
        }
        val resp = execute(
            HttpRequestSpec(
                url = targetUrl,
                method = "PUT",
                headers = headers,
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                rawBody = bytes,
                contentType = "application/json; charset=utf-8",
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = endpoint.allowPrivateLan,
                    rootOriginHost = endpoint.parsedBase.host,
                ),
                connectTimeoutMs = 8_000L,
                readTimeoutMs = 20_000L,
                callTimeoutMs = 25_000L,
                maxResponseBytes = 256L * 1024L,
                registerWithSyncRequests = false,
                rejectMethodRewrite = true,
            ),
        )
        if (resp.code == 412) {
            throw WebDavPreconditionFailedException()
        }
        if (resp.code !in 200..299) {
            throw IOException("WebDAV PUT failed with HTTP ${resp.code}")
        }
    }

    suspend fun testConnection(config: UserSyncConfig): Boolean {
        val endpoint = validateEndpoint(config)
        val resp = execute(
            HttpRequestSpec(
                url = "${endpoint.baseUrl}/",
                method = "PROPFIND",
                headers = authHeaders(config, endpoint) + ("Depth" to "0"),
                userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
                zonePolicy = IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = endpoint.allowPrivateLan,
                    rootOriginHost = endpoint.parsedBase.host,
                ),
                connectTimeoutMs = 6_000L,
                readTimeoutMs = 10_000L,
                callTimeoutMs = 12_000L,
                maxResponseBytes = 256L * 1024L,
                registerWithSyncRequests = false,
                rejectMethodRewrite = true,
            ),
        )
        // Only 207 proves WebDAV: a login page or a plain web server can answer with another 2xx.
        return resp.code == 207
    }

    private suspend fun execute(spec: HttpRequestSpec): HttpRawResponse =
        try {
            rawExecutor?.invoke(spec) ?: httpClient.executeRawAsync(spec)
        } catch (e: HttpMethodRewriteException) {
            throw redirected(spec.method, e)
        }

    private fun redirected(method: String, cause: HttpMethodRewriteException) = IOException(
        "The WebDAV server redirected $method (HTTP ${cause.statusCode}). Update the server URL to its new address.",
        cause,
    )
}
