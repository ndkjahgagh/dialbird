package com.dialbird.app.data.playback

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlSecurityPolicy
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okhttp3.Dns
import java.io.IOException
import java.net.InetAddress
import java.util.Locale

/**
 * Origin-binding, header allow-list, DNS/IP-zone pinning, and SSRF policy helpers for
 * [OriginBoundPlaybackProxy].
 *
 * Key invariants (`VP0-04`):
 * 1. Session origin IP zone and resolved private IP set are pinned at registration so split-horizon
 *    LAN DNS hostnames (e.g. `https://dispatcharr.myhome.net` -> `192.168.1.50`) work cleanly when
 *    `allowPrivateLan = true`.
 * 2. Private-LAN resolved IPs are permitted ONLY when `session.allowPrivateLan`, the session origin
 *    itself is pinned to [OriginBoundPlaybackProxy.OriginIpZone.PRIVATE_LAN] (never loopback or
 *    public), the lineage has not left the LAN zone (`!leftLanZone`), AND the request remains
 *    same-origin (`stillSameOrigin && isEquivalentSessionOrigin`).
 * 3. Cross-origin `/fetch/` hops and loopback sessions NEVER grant private-LAN access.
 */
internal object ProxySsrfPolicy {
    private const val MAX_RETRY_AFTER_CHARS = 64
    private val RETRY_AFTER_SAFE_RE = Regex("""^[A-Za-z0-9 ,:\-]+$""")

    /**
     * The only caller headers forwarded to a different origin (as OkHttp does on cross-origin redirects):
     * content negotiation and range. Origin, Referer, Cookie, Authorization and every custom provider
     * header stay on the registered origin, except what [credentialFreeReferrerHeaders] allows for sessions
     * that ask for it.
     */
    private val CROSS_ORIGIN_SAFE_HEADER_NAMES = setOf(
        "user-agent",
        "accept",
        "accept-language",
        "range",
        "if-range",
    )

    private val NON_TOKEN_CHARS_RE = Regex("[^A-Za-z0-9_-]+")
    private val SECRET_QUERY_NAME_PARTS =
        listOf("token", "auth", "secret", "pass", "sig", "session", "key", "hash", "cred")

    internal data class PinnedOriginPolicy(
        val allowPrivateLan: Boolean,
        val pinnedPrivateIps: Set<String>,
    )

    internal data class OriginPinResolution(
        val zone: OriginBoundPlaybackProxy.OriginIpZone,
        val pinnedOriginIps: Set<String>,
    )

    internal fun canonicalIp(addr: InetAddress): String {
        val raw = addr.address
        // Normalize IPv4-mapped IPv6 (::ffff:a.b.c.d) to dotted IPv4 so comparisons match canonical IPv4.
        if (raw.size == 16 &&
            raw[0] == 0.toByte() && raw[1] == 0.toByte() && raw[2] == 0.toByte() && raw[3] == 0.toByte() &&
            raw[4] == 0.toByte() && raw[5] == 0.toByte() && raw[6] == 0.toByte() && raw[7] == 0.toByte() &&
            raw[8] == 0.toByte() && raw[9] == 0.toByte() &&
            raw[10] == 0xFF.toByte() && raw[11] == 0xFF.toByte()
        ) {
            return "${raw[12].toInt() and 0xFF}.${raw[13].toInt() and 0xFF}.${raw[14].toInt() and 0xFF}.${raw[15].toInt() and 0xFF}"
        }
        return InetAddress.getByAddress(raw).hostAddress
            .substringBefore('%')
            .lowercase(Locale.ROOT)
    }

    private fun literalHostBytes(host: String): ByteArray? {
        val clean = host.trim().trimEnd('.').removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        return DialbirdIpUtils.parseFlexibleIpv4Literal(clean)
            ?: DialbirdIpUtils.parseIpv6Literal(clean)
            ?: LanHostAddressPolicy.parsePlexDirectIpBytes(clean)
    }

    /**
     * Syntactic private-LAN host check recognizing private IP literals, local suffixes,
     * `*.plex.direct` private hosts, and Tailscale MagicDNS (`*.ts.net`).
     */
    internal fun isPrivateOrTailscaleHostString(host: String): Boolean =
        StreamUrlResolver.isPrivateLanHostString(host) || LanHostAddressPolicy.isAllowedLanHostString(host)

    internal fun defaultOriginZone(
        allowedOrigin: OriginBoundPlaybackProxy.OriginKey,
        allowPrivateLan: Boolean,
        allowLoopback: Boolean,
    ): OriginBoundPlaybackProxy.OriginIpZone {
        if (isLoopbackHostString(allowedOrigin.host)) {
            return OriginBoundPlaybackProxy.OriginIpZone.LOOPBACK
        }
        if (!allowPrivateLan) {
            return OriginBoundPlaybackProxy.OriginIpZone.PUBLIC
        }
        if (isPrivateOrTailscaleHostString(allowedOrigin.host)) {
            return OriginBoundPlaybackProxy.OriginIpZone.PRIVATE_LAN
        }
        // Check allowLoopback only to keep parameter meaningful; loopback hosts were handled above.
        if (allowLoopback && isLoopbackHostString(allowedOrigin.host)) {
            return OriginBoundPlaybackProxy.OriginIpZone.LOOPBACK
        }
        return OriginBoundPlaybackProxy.OriginIpZone.PUBLIC
    }

    internal fun defaultPinnedOriginIps(
        allowedOrigin: OriginBoundPlaybackProxy.OriginKey,
        allowPrivateLan: Boolean,
        allowLoopback: Boolean,
    ): Set<String> {
        if (!allowPrivateLan || isLoopbackHostString(allowedOrigin.host)) return emptySet()
        val bytes = literalHostBytes(allowedOrigin.host) ?: return emptySet()
        if (DialbirdIpUtils.isBlockedSpecialAddressBytes(bytes)) return emptySet()
        if (!DialbirdIpUtils.isPrivateLanAddressBytes(bytes)) return emptySet()
        val ip = runCatching { canonicalIp(InetAddress.getByAddress(bytes)) }.getOrNull() ?: return emptySet()
        return setOf(ip)
    }

    /**
     * Resolves and pins the origin IP zone and resolved private IP set at session registration.
     *
     * - Loopback hosts always pin to [OriginBoundPlaybackProxy.OriginIpZone.LOOPBACK] (never granting
     *   private-LAN access).
     * - When `allowPrivateLan == false`, always pins to [OriginBoundPlaybackProxy.OriginIpZone.PUBLIC].
     * - When `allowPrivateLan == true` and DNS resolves solely to private-LAN IPs (including split-horizon
     *   hostnames such as `https://dispatcharr.myhome.net` -> `192.168.1.50`), pins to
     *   [OriginBoundPlaybackProxy.OriginIpZone.PRIVATE_LAN] with the exact resolved IP set.
     * - Mixed public + private RRsets are treated as `PUBLIC` unless the configured host string is itself
     *   an explicit private-LAN host (e.g. `.local` / `.ts.net` dual-stack).
     */
    internal fun resolveOriginPinAtRegistration(
        allowedOrigin: OriginBoundPlaybackProxy.OriginKey,
        allowPrivateLan: Boolean,
        allowLoopback: Boolean,
        dns: Dns,
    ): OriginPinResolution {
        if (isLoopbackHostString(allowedOrigin.host)) {
            return OriginPinResolution(OriginBoundPlaybackProxy.OriginIpZone.LOOPBACK, emptySet())
        }
        if (!allowPrivateLan) {
            return OriginPinResolution(OriginBoundPlaybackProxy.OriginIpZone.PUBLIC, emptySet())
        }
        val resolved = runCatching { dns.lookup(allowedOrigin.host) }.getOrNull()
        if (resolved.isNullOrEmpty()) {
            val literalIps = defaultPinnedOriginIps(allowedOrigin, allowPrivateLan, allowLoopback)
            if (literalIps.isNotEmpty()) {
                return OriginPinResolution(OriginBoundPlaybackProxy.OriginIpZone.PRIVATE_LAN, literalIps)
            }
            return OriginPinResolution(OriginBoundPlaybackProxy.OriginIpZone.UNRESOLVED, emptySet())
        }
        if (resolved.any { StreamUrlResolver.isBlockedSpecialAddress(it) }) {
            return OriginPinResolution(OriginBoundPlaybackProxy.OriginIpZone.PUBLIC, emptySet())
        }
        val privateAddrs = resolved.filter { StreamUrlResolver.isPrivateLanAddress(it) }
        val publicAddrs = resolved.filter { !StreamUrlResolver.isPrivateLanAddress(it) }
        if (privateAddrs.isEmpty()) {
            return OriginPinResolution(OriginBoundPlaybackProxy.OriginIpZone.PUBLIC, emptySet())
        }
        if (publicAddrs.isEmpty() || isPrivateOrTailscaleHostString(allowedOrigin.host)) {
            val pinned = privateAddrs.map(::canonicalIp).toSet()
            return OriginPinResolution(OriginBoundPlaybackProxy.OriginIpZone.PRIVATE_LAN, pinned)
        }
        return OriginPinResolution(OriginBoundPlaybackProxy.OriginIpZone.PUBLIC, emptySet())
    }

    /**
     * Strict per-hop private-LAN authorization predicate.
     * Private-LAN resolved IPs are permitted ONLY when:
     * - `session.allowPrivateLan` is true,
     * - the session origin is NOT a loopback host and IS pinned to `PRIVATE_LAN`,
     * - the hop is not a loopback request itself,
     * - the request / manifest lineage has not left the LAN zone (`!leftLanZone`), and
     * - the hop remains on the session's origin (`stillSameOrigin && isEquivalentSessionOrigin`).
     */
    internal fun isPrivateLanPermittedForHop(
        session: OriginBoundPlaybackProxy.ProxySession,
        current: ParsedHttpUrl,
        stillSameOrigin: Boolean,
        leftLanZone: Boolean,
        currentIsLoopback: Boolean,
    ): Boolean {
        if (!session.allowPrivateLan) return false
        if (currentIsLoopback) return false
        if (isLoopbackHostString(session.allowedOrigin.host)) return false
        if (session.effectiveOriginZone() != OriginBoundPlaybackProxy.OriginIpZone.PRIVATE_LAN) return false
        if (leftLanZone) return false
        if (!stillSameOrigin) return false
        return isEquivalentSessionOrigin(OriginBoundPlaybackProxy.OriginKey.from(current), session)
    }

    /** Allow-list (not keyword deny-list) of caller headers that may be sent to a non-session origin. */
    internal fun isCrossOriginSafeHeader(headerName: String): Boolean =
        headerName.trim().lowercase(Locale.ROOT) in CROSS_ORIGIN_SAFE_HEADER_NAMES

    /**
     * The configured Referer and Origin that may follow a stream to another origin, under their canonical names.
     * A value is dropped when it is not a public HTTP(S) URL or could carry a secret: userinfo, a configured
     * credential, or anything token-like in its path or query. No other header is ever returned.
     */
    internal fun credentialFreeReferrerHeaders(headers: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>(2)
        for ((rawKey, rawVal) in headers) {
            val name = when (stripPlaybackHeaderControls(rawKey).replace(":", "").trim().lowercase(Locale.ROOT)) {
                "referer", "referrer" -> "Referer"
                "origin" -> "Origin"
                else -> continue
            }
            val value = stripPlaybackHeaderControls(rawVal).trim()
            if (isCredentialFreeReferrer(name, value)) out[name] = value
        }
        return out
    }

    private fun isCredentialFreeReferrer(name: String, value: String): Boolean {
        if (value.any { it.code !in 0x21..0x7E } || '#' in value || '\\' in value) return false
        val url = value.toParsedHttpUrlOrNull() ?: return false
        if (isPrivateOrTailscaleHostString(url.host)) return false
        if (StreamUrlResolver.headersContainSensitiveMaterial(
                listOf(name to value),
                StreamUrlResolver.activeConfiguredSecrets(),
            )
        ) {
            return false
        }
        fun looksLikeToken(part: String): Boolean =
            part.split(NON_TOKEN_CHARS_RE).any(UrlSecurityPolicy.OPAQUE_PATH_TOKEN_RE::matches)
        if (url.pathSegments.any { '=' in it || looksLikeToken(it) }) return false
        return (0 until url.querySize).none { index ->
            val key = url.queryParameterName(index).lowercase(Locale.ROOT)
            SECRET_QUERY_NAME_PARTS.any { it in key } || looksLikeToken(key) ||
                looksLikeToken(url.queryParameterValue(index).orEmpty())
        }
    }

    internal fun externalSubtitleSessionHeaders(
        mainHeaders: Map<String, String>,
        mainOrigin: OriginBoundPlaybackProxy.OriginKey?,
        subtitleOrigin: OriginBoundPlaybackProxy.OriginKey?,
    ): Map<String, String> =
        if (mainOrigin != null && subtitleOrigin == mainOrigin) {
            mainHeaders
        } else {
            mainHeaders.filterKeys(::isCrossOriginSafeHeader)
        }

    internal fun isEquivalentVerifiedPlexOrigin(
        origin: OriginBoundPlaybackProxy.OriginKey,
        allowedOrigin: OriginBoundPlaybackProxy.OriginKey,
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
        val allowedBytes = DialbirdIpUtils.parseFlexibleIpv4Literal(allowedOrigin.host)
            ?: DialbirdIpUtils.parseIpv6Literal(allowedOrigin.host)
            ?: return false
        return allowedBytes.contentEquals(plexDirectIpBytes)
    }

    internal fun isEquivalentVerifiedPlexOrigin(
        origin: OriginBoundPlaybackProxy.OriginKey,
        session: OriginBoundPlaybackProxy.ProxySession,
    ): Boolean = isEquivalentVerifiedPlexOrigin(origin, session.allowedOrigin, session.verifyHost)

    internal fun isEquivalentSessionOrigin(
        origin: OriginBoundPlaybackProxy.OriginKey,
        session: OriginBoundPlaybackProxy.ProxySession,
    ): Boolean = origin == session.allowedOrigin || isEquivalentVerifiedPlexOrigin(origin, session)

    internal fun shouldForwardAuthHeaders(
        allowedOrigin: OriginBoundPlaybackProxy.OriginKey,
        targetUrl: String,
        verifyHost: String? = null,
    ): Boolean {
        val targetOrigin = OriginBoundPlaybackProxy.OriginKey.fromUrl(targetUrl) ?: return false
        return targetOrigin == allowedOrigin || isEquivalentVerifiedPlexOrigin(targetOrigin, allowedOrigin, verifyHost)
    }

    internal fun buildOutboundHeadersForTarget(
        allowedOrigin: OriginBoundPlaybackProxy.OriginKey,
        targetUrl: String,
        headers: Map<String, String>,
        forceStripAuth: Boolean = false,
        verifyHost: String? = null,
    ): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val forwardAuth = !forceStripAuth && shouldForwardAuthHeaders(allowedOrigin, targetUrl, verifyHost)
        val out = LinkedHashMap<String, String>(headers.size)
        for ((rawKey, rawVal) in headers) {
            val cleanKey = stripPlaybackHeaderControls(rawKey).replace(":", "").trim()
            if (cleanKey.isEmpty()) continue
            if (!forwardAuth && !isCrossOriginSafeHeader(cleanKey)) continue
            out[cleanKey] = stripPlaybackHeaderControls(rawVal).trim()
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

    internal fun hasUrlCredentials(url: ParsedHttpUrl): Boolean = !StreamUrlResolver.isCredentialSafeTransport(
        url.toString().replaceFirst("https://", "http://"),
        knownSecrets = StreamUrlResolver.activeConfiguredSecrets(),
    )

    internal fun isAllowedUpstreamUrl(
        parsed: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
    ): Boolean {
        val scheme = parsed.scheme.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false
        val raw = parsed.toString()
        val authorityAndPath = raw.substringBefore('?').substringBefore('#')
        if ('\\' in authorityAndPath) return false
        val origin = OriginBoundPlaybackProxy.OriginKey.from(parsed)
        if (session.allowedOrigin.scheme == "https" && !parsed.isHttps &&
            (session.credentialed || hasUrlCredentials(parsed)) &&
            StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        ) {
            return false
        }
        if (isLoopbackHttpUrl(raw) || isPrivateOrTailscaleHostString(parsed.host)) {
            if (!isEquivalentSessionOrigin(origin, session)) return false
        }
        if (session.allowLoopback && isLoopbackHttpUrl(raw)) return true
        if (!StreamUrlResolver.isSafeHttpUrl(raw)) return false
        if (!LanHostAddressPolicy.isSafeHostString(parsed.host)) return false
        if (!session.allowPrivateLan && isPrivateOrTailscaleHostString(parsed.host)) {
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
        if (!allowPrivateLan && isPrivateOrTailscaleHostString(parsed.host)) return false
        return true
    }

    internal fun isDnsZoneAllowed(
        parsed: ParsedHttpUrl,
        allowPrivateLan: Boolean,
        dns: Dns = ProxyTrustStore.guardedDns,
    ): Boolean {
        val resolved = runCatching { dns.lookup(parsed.host) }.getOrNull() ?: return false
        return isResolvedZoneAllowed(resolved, allowPrivateLan)
    }

    /**
     * Every resolved address must be outside the special/blocked ranges and, unless [allowPrivateLan],
     * outside private LAN ranges. When [allowPrivateLan] is true and [pinnedPrivateIps] is non-empty,
     * any resolved private LAN address must belong to [pinnedPrivateIps] (preventing cross-LAN DNS
     * pivots and DNS rebinding to unrelated LAN hosts).
     */
    internal fun isResolvedZoneAllowed(
        resolved: List<InetAddress>,
        allowPrivateLan: Boolean,
        pinnedPrivateIps: Set<String> = emptySet(),
    ): Boolean {
        if (resolved.isEmpty()) return false
        if (resolved.any { StreamUrlResolver.isBlockedSpecialAddress(it) }) return false
        if (!allowPrivateLan && resolved.any { StreamUrlResolver.isPrivateLanAddress(it) }) return false
        if (allowPrivateLan && pinnedPrivateIps.isNotEmpty()) {
            val unpinnedPrivate = resolved.any { addr ->
                StreamUrlResolver.isPrivateLanAddress(addr) && canonicalIp(addr) !in pinnedPrivateIps
            }
            if (unpinnedPrivate) return false
        }
        return true
    }

    internal fun preflightDnsZoneFailure(
        parsed: ParsedHttpUrl,
        allowPrivateLan: Boolean,
        dns: Dns,
        pinnedPrivateIps: Set<String> = emptySet(),
    ): OriginBoundPlaybackProxy.ProxyFailureKind? {
        val resolved = try {
            dns.lookup(parsed.host)
        } catch (t: Throwable) {
            return classifyUpstreamCallFailure(t)
        }
        if (resolved.isEmpty()) return OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE
        return if (isResolvedZoneAllowed(resolved, allowPrivateLan, pinnedPrivateIps)) {
            null
        } else {
            OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY
        }
    }

    internal fun isBlockedHttpsDowngrade(
        from: ParsedHttpUrl,
        to: ParsedHttpUrl,
        session: OriginBoundPlaybackProxy.ProxySession,
    ): Boolean = from.isHttps && !to.isHttps &&
        StreamUrlResolver.isStrictHttpsCredentialsEnabled() &&
        (session.credentialed || hasUrlCredentials(from) || hasUrlCredentials(to))

    internal fun sanitizeRetryAfter(raw: String?): String? {
        val clean = raw?.let(::stripPlaybackHeaderControls)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean.length > MAX_RETRY_AFTER_CHARS || !RETRY_AFTER_SAFE_RE.matches(clean)) return null
        return clean
    }

    internal fun classifyUpstreamCallFailure(t: Throwable): OriginBoundPlaybackProxy.ProxyFailureKind {
        if (CredentialTransportException.find(t) != null) {
            return OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE
        }
        val blocked = generateSequence(t) { it.cause }.take(8).any { cause ->
            cause is IOException && cause.message?.startsWith("Blocked ", ignoreCase = true) == true
        }
        return if (blocked) {
            OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY
        } else {
            OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE
        }
    }
}
