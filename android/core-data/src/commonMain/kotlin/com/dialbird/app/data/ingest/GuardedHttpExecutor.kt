package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okio.IOException

/**
 * Shared commonMain HTTP redirect, SSRF, origin-pinning, and strict-HTTPS credential state machine.
 *
 * Centralizes the security decisions previously duplicated across JVM/Android (`IptvHttpClient.jvmAndAndroid.kt`)
 * and Apple (`IptvHttpClient.apple.kt`) so both platforms enforce identical rules for JSON credential bodies,
 * private-LAN zone pinning, HTTPS-to-HTTP downgrade blocking, and cross-origin header stripping.
 */
object GuardedHttpExecutor {
    internal fun rejectsForwardedBody(sameOrigin: Boolean, preserveMethod: Boolean, hasBody: Boolean): Boolean =
        !sameOrigin && preserveMethod && hasBody

    /** Method for the next hop. Only 307/308 keep a method other than GET/HEAD. */
    @Throws(IOException::class)
    internal fun redirectedMethod(method: String, statusCode: Int, rejectMethodRewrite: Boolean): String {
        if (statusCode == 307 || statusCode == 308 || method == "GET" || method == "HEAD") return method
        if (rejectMethodRewrite) throw HttpMethodRewriteException(statusCode)
        return "GET"
    }

    data class GuardedHopContext(
        val currentUrl: ParsedHttpUrl,
        val method: String,
        val headers: Map<String, String>,
        val allowPrivateLan: Boolean,
        val lanOnly: Boolean,
        val rootOriginHost: String?,
        val rootOriginPortKey: Int?,
        val blockHttpsToHttpDowngrade: Boolean,
        val httpsOrigins: List<ParsedHttpUrl>,
        val leftLanZone: Boolean,
        val carriedCredentials: Boolean,
        val hasCredFormBody: Boolean,
        val hasCredJsonBody: Boolean,
        val activeSecrets: Collection<String>,
        val httpsOnlySecrets: Collection<String>,
        val redirectCount: Int = 0,
        val hasBody: Boolean = false,
    )

    sealed class RedirectDecision {
        data class Follow(
            val context: GuardedHopContext,
            val dropRequestBody: Boolean,
        ) : RedirectDecision()

        data class Reject(val error: IOException) : RedirectDecision()
    }

    /**
     * Validates an initial HTTP request and produces its tracked [GuardedHopContext].
     * Always checks both form-encoded AND JSON raw bodies for credential keys/secrets.
     */
    @Throws(IOException::class)
    fun beginRequest(
        rawUrl: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        formBody: List<Pair<String, String>>? = null,
        rawBody: ByteArray? = null,
        allowPrivateLan: Boolean = false,
        lanOnly: Boolean = false,
        rootOriginHost: String? = null,
        rootOriginPort: Int? = null,
        blockHttpsToHttpDowngrade: Boolean = StreamUrlResolver.isStrictHttpsCredentialsEnabled(),
        activeSecrets: Collection<String> = StreamUrlResolver.activeConfiguredSecrets(),
        httpsOnlySecrets: Collection<String> = StreamUrlResolver.httpsOnlyConfiguredSecrets(),
    ): GuardedHopContext {
        val parsed = rawUrl.trim().toParsedHttpUrlOrNull()
            ?: throw IOException("Blocked unsafe or malformed URL")
        if (!StreamUrlResolver.isSafeHttpUrl(parsed.toString())) {
            throw IOException("Blocked unsafe URL")
        }
        val normalizedHost = IptvHttpSecurity.normalizeHost(parsed.host)
        val isLanHost = StreamUrlResolver.isPrivateLanHostString(normalizedHost)
        val normalizedPinHost = rootOriginHost?.let { IptvHttpSecurity.normalizeHost(it) }?.takeIf { it.isNotEmpty() }
        val normalizedPinPort = rootOriginPort?.let { LanArtworkOriginPolicy.portKey(it) }
            ?: if (normalizedPinHost != null && normalizedHost == normalizedPinHost) LanArtworkOriginPolicy.portKey(parsed.port) else null

        if (isLanHost && !allowPrivateLan) {
            throw PrivateLanResolutionBlocked.exception()
        }
        if (lanOnly && !isLanHost) {
            throw IOException("Blocked non-LAN request under LAN-only origin policy")
        }
        if (isLanHost && normalizedPinHost != null) {
            if (normalizedHost != normalizedPinHost) {
                throw IOException("Blocked cross-host private-LAN request")
            }
            if (normalizedPinPort != null && LanArtworkOriginPolicy.portKey(parsed.port) != normalizedPinPort) {
                throw IOException("Blocked cross-port private-LAN request")
            }
        }

        val hasCredForm = IptvHttpSecurity.hasCredentialFormPairs(formBody, activeSecrets)
        val hasCredJson = IptvHttpSecurity.containsJsonCredentialKeys(rawBody, activeSecrets)
        val headerPairs = headers.entries.map { it.key to it.value }
        val hasPrivateHeaders = StreamUrlResolver.headersContainSensitiveMaterial(headerPairs, activeSecrets)
        val hasUrlCreds = !StreamUrlResolver.isCredentialSafeTransport(parsed.toString(), hasPrivateHeaders, activeSecrets)
        val carriedCredentials = hasPrivateHeaders || hasCredForm || hasCredJson || hasUrlCreds

        IptvHttpSecurity.checkTransport(
            url = parsed,
            headers = headerPairs,
            hasCredFormBody = hasCredForm || hasCredJson,
            activeSecrets = activeSecrets,
            httpsOnlySecrets = httpsOnlySecrets,
            downgraded = false,
            blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade,
        )

        return GuardedHopContext(
            currentUrl = parsed,
            method = method.uppercase(),
            headers = LinkedHashMap(headers),
            allowPrivateLan = allowPrivateLan,
            lanOnly = lanOnly,
            rootOriginHost = normalizedPinHost,
            rootOriginPortKey = normalizedPinPort,
            blockHttpsToHttpDowngrade = blockHttpsToHttpDowngrade,
            httpsOrigins = if (parsed.isHttps) listOf(parsed) else emptyList(),
            leftLanZone = !isLanHost,
            carriedCredentials = carriedCredentials,
            hasCredFormBody = hasCredForm,
            hasBody = formBody != null || rawBody != null,
            hasCredJsonBody = hasCredJson,
            activeSecrets = activeSecrets,
            httpsOnlySecrets = httpsOnlySecrets,
            redirectCount = 0,
        )
    }

    /**
     * Validates a single HTTP 3xx redirect hop from [context] to [locationHeader].
     */
    fun evaluateRedirect(
        context: GuardedHopContext,
        statusCode: Int,
        locationHeader: String,
    ): RedirectDecision {
        if (statusCode !in IptvHttpSecurity.REDIRECT_CODES) {
            return RedirectDecision.Reject(IOException("Not a redirect status: $statusCode"))
        }
        val nextCount = context.redirectCount + 1
        if (nextCount > IptvHttpSecurity.MAX_REDIRECTS) {
            return RedirectDecision.Reject(IOException("Too many redirects (>$nextCount)"))
        }
        val nextUrl = context.currentUrl.resolve(locationHeader.trim())
            ?: return RedirectDecision.Reject(IOException("Blocked malformed redirect location"))
        if (!StreamUrlResolver.isSafeHttpUrl(nextUrl.toString())) {
            return RedirectDecision.Reject(IOException("Blocked unsafe redirect target"))
        }

        val nextHost = IptvHttpSecurity.normalizeHost(nextUrl.host)
        val nextIsLan = StreamUrlResolver.isPrivateLanHostString(nextHost)
        if (nextIsLan && (!context.allowPrivateLan || context.leftLanZone)) {
            return RedirectDecision.Reject(PrivateLanResolutionBlocked.exception())
        }
        if (context.lanOnly && !nextIsLan) {
            return RedirectDecision.Reject(IOException("Blocked redirect leaving LAN-only zone"))
        }
        if (nextIsLan && context.rootOriginHost != null) {
            if (nextHost != context.rootOriginHost) {
                return RedirectDecision.Reject(IOException("Blocked cross-host private-LAN redirect"))
            }
            val pinPort = context.rootOriginPortKey
            if (pinPort != null && LanArtworkOriginPolicy.portKey(nextUrl.port) != pinPort) {
                return RedirectDecision.Reject(IOException("Blocked cross-port private-LAN redirect"))
            }
        }

        val sameOrigin = IptvHttpSecurity.sameOrigin(context.currentUrl, nextUrl)
        val dropBody = (statusCode == 303) ||
            ((statusCode == 301 || statusCode == 302) && context.method !in setOf("GET", "HEAD"))
        if (rejectsForwardedBody(sameOrigin, !dropBody, context.hasBody)) {
            return RedirectDecision.Reject(IOException("Blocked cross-origin request body redirect"))
        }
        val nextMethod = if (dropBody) "GET" else context.method
        val nextHeaders = LinkedHashMap<String, String>()
        for ((k, v) in context.headers) {
            val low = k.trim().lowercase()
            if (dropBody && (low == "content-type" || low == "content-length" || low == "transfer-encoding")) {
                continue
            }
            if (!sameOrigin && low !in IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS) {
                continue
            }
            nextHeaders[k] = v
        }

        val nextHasCredForm = if (dropBody) false else context.hasCredFormBody
        val nextHasCredJson = if (dropBody) false else context.hasCredJsonBody
        val downgraded = context.httpsOrigins.isNotEmpty() && !nextUrl.isHttps

        if (downgraded && context.blockHttpsToHttpDowngrade) {
            val reusesSecrets = IptvHttpSecurity.reusesNonTrivialHttpsSegments(context.httpsOrigins, nextUrl)
            if (context.carriedCredentials || reusesSecrets || nextHasCredForm || nextHasCredJson) {
                return RedirectDecision.Reject(CredentialTransportException(downgraded = true))
            }
        }

        val headerPairs = nextHeaders.entries.map { it.key to it.value }
        try {
            IptvHttpSecurity.checkTransport(
                url = nextUrl,
                headers = headerPairs,
                hasCredFormBody = nextHasCredForm || nextHasCredJson,
                activeSecrets = context.activeSecrets,
                httpsOnlySecrets = context.httpsOnlySecrets,
                downgraded = downgraded,
                blockHttpsToHttpDowngrade = context.blockHttpsToHttpDowngrade,
            )
        } catch (e: IOException) {
            return RedirectDecision.Reject(e)
        }

        val nextHttpsOrigins = if (nextUrl.isHttps) context.httpsOrigins + nextUrl else context.httpsOrigins
        return RedirectDecision.Follow(
            context = context.copy(
                currentUrl = nextUrl,
                method = nextMethod,
                headers = nextHeaders,
                httpsOrigins = nextHttpsOrigins,
                leftLanZone = context.leftLanZone || !nextIsLan,
                hasCredFormBody = nextHasCredForm,
                hasCredJsonBody = nextHasCredJson,
                hasBody = !dropBody && context.hasBody,
                redirectCount = nextCount,
            ),
            dropRequestBody = dropBody,
        )
    }

    /**
     * Validates DNS-resolved IP addresses against special-address, private-LAN, LAN-only, and host-pinning rules.
     */
    @Throws(IOException::class)
    fun validateResolvedAddresses(
        host: String,
        port: Int,
        addresses: List<ByteArray>,
        allowPrivateLan: Boolean,
        lanOnly: Boolean = false,
        rootOriginHost: String? = null,
        rootOriginPortKey: Int? = null,
        leftLanZone: Boolean = false,
    ) {
        if (addresses.isEmpty()) throw IOException("DNS resolution returned no addresses")
        val cleanHost = IptvHttpSecurity.normalizeHost(host)
        val pinHost = rootOriginHost?.let { IptvHttpSecurity.normalizeHost(it) }?.takeIf { it.isNotEmpty() }
        for (addr in addresses) {
            if (DialbirdIpUtils.isBlockedSpecialAddressBytes(addr)) {
                throw IOException("Blocked request to restricted IP address")
            }
            val isPrivate = DialbirdIpUtils.isPrivateLanAddressBytes(addr)
            if (isPrivate) {
                if (!allowPrivateLan || leftLanZone) {
                    throw PrivateLanResolutionBlocked.exception()
                }
                if (pinHost != null && cleanHost != pinHost) {
                    throw IOException("Blocked cross-host private-LAN resolution")
                }
                if (pinHost != null && rootOriginPortKey != null &&
                    LanArtworkOriginPolicy.portKey(port) != rootOriginPortKey
                ) {
                    throw IOException("Blocked cross-port private-LAN resolution")
                }
            } else if (lanOnly) {
                throw IOException("Blocked public IP resolution under LAN-only origin policy")
            }
        }
    }
}
