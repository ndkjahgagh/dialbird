package com.dialbird.app.data.ingest

import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.ParsedHttpUrl
import okio.IOException

/**
 * Per-hop redirect rules for the guarded HTTP clients.
 *
 * Both clients share the request-body and method rules. The Apple redirect loop also takes its private-LAN zone and
 * header rules from here; JVM/Android applies its own in `SafeRedirectAndSsrfInterceptor`.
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

    /** Where a redirect chain began, which decides the private-LAN targets it may still reach. */
    internal data class RedirectChainZone(
        val startedPublic: Boolean,
        val lanOnly: Boolean,
        val lanHost: String,
        val lanPort: Int,
        val leftLan: Boolean = false,
        val lanIsHttps: Boolean = false,
    )

    /**
     * Allows a single same-host `http -> https` scheme upgrade on a private-LAN redirect
     * (e.g. `:80 -> :443`, `:8096 -> :8920`) while keeping cross-port SSRF pivots blocked
     * when the scheme does not upgrade (or after an HTTPS origin has already been pinned).
     */
    internal fun isAllowedLanSchemeUpgrade(
        pinnedLanIsHttps: Boolean,
        nextIsHttps: Boolean,
    ): Boolean = !pinnedLanIsHttps && nextIsHttps

    /**
     * Checks a redirect target by the addresses it resolved to, not by how its host is spelled, and returns the
     * zone for the next hop.
     */
    @Throws(IOException::class)
    internal fun zoneAfterRedirect(
        zone: RedirectChainZone,
        nextUrl: ParsedHttpUrl,
        targetAddresses: List<ByteArray>,
    ): RedirectChainZone {
        if (zone.lanOnly && targetAddresses.none { DialbirdIpUtils.isAllowedLanAddressBytes(it) }) {
            throw IOException("Blocked LAN-only redirect outside private LAN")
        }
        if (targetAddresses.none { DialbirdIpUtils.isPrivateLanAddressBytes(it) }) {
            return if (zone.startedPublic) zone else zone.copy(leftLan = true)
        }
        if (zone.startedPublic) {
            throw IOException("Blocked cross-zone redirect from public host to LAN IP")
        }
        if (zone.leftLan) {
            throw IOException("Blocked redirect bouncing from public host back into private LAN")
        }
        val sameLanHost = nextUrl.host.equals(zone.lanHost, ignoreCase = true)
        val allowedSchemeUpgrade = sameLanHost &&
            isAllowedLanSchemeUpgrade(pinnedLanIsHttps = zone.lanIsHttps, nextIsHttps = nextUrl.isHttps)
        if (!sameLanHost || (nextUrl.port != zone.lanPort && !allowedSchemeUpgrade)) {
            throw IOException("Blocked cross-host/port private-LAN redirect")
        }
        return if (allowedSchemeUpgrade) {
            zone.copy(lanPort = nextUrl.port, lanIsHttps = true)
        } else {
            zone
        }
    }

    /** Headers for the next hop. Only allowlisted ones survive a change of origin or a downgrade to HTTP. */
    internal fun headersAfterRedirect(
        headers: Map<String, String>,
        currentUrl: ParsedHttpUrl,
        nextUrl: ParsedHttpUrl,
        downgradedToHttp: Boolean,
    ): Map<String, String> {
        if (IptvHttpSecurity.sameOrigin(currentUrl, nextUrl) && !downgradedToHttp) return headers
        return headers.filterKeys { it.lowercase() in IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS }
    }
}
