package com.dialbird.app.player

import com.dialbird.app.data.ingest.IptvHttpSecurity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import com.dialbird.app.data.config.HeadUnsupportedCache
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Playback URL scheme allowlist, cross-origin redirect credential guard, and mbedtls/TLS log
 * diagnostics for [AndroidMpvPlaybackEngine].
 */
internal object MpvStreamSecurity {
    const val MAX_REDIRECTS = 5
    internal const val MAX_REDIRECT_DRAIN_BYTES = 4 * 1024L
    internal const val REDIRECT_DRAIN_TIMEOUT_MS = 100L

    // Mirrors MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN without triggering MPVLib native library load.
    private const val MPV_LOG_LEVEL_WARN = SharedMpvStreamSecurity.MPV_LOG_LEVEL_WARN

    val ALLOWED_REMOTE_PLAYBACK_SCHEMES: Set<String> = SharedMpvStreamSecurity.ALLOWED_REMOTE_PLAYBACK_SCHEMES
    val LOCAL_PLAYBACK_SCHEMES: Set<String> = SharedMpvStreamSecurity.LOCAL_PLAYBACK_SCHEMES
    private val HTTP_SCHEMES: Set<String> = SharedMpvStreamSecurity.HTTP_SCHEMES
    private val REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

    internal fun hasNonSafeRedirectHeaders(headers: Map<String, String>): Boolean =
        headers.entries.any { (rawKey, rawValue) ->
            if (rawValue.isBlank()) return@any false
            val low = rawKey.trim().lowercase(Locale.US)
            low.isNotEmpty() &&
                low !in IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS &&
                low != "user-agent" &&
                low != "origin" &&
                low != "referer" &&
                low != "referrer" &&
                low != "cookie" &&
                !rawKey.equals(PlaybackConstants.PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true)
        }

    val SENSITIVE_AUTH_HEADER_NAMES: Set<String> = SharedMpvStreamSecurity.SENSITIVE_AUTH_HEADER_NAMES

    val defaultRedirectProbeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // The socket guard judges the connected peer, which must be the origin and not a system proxy.
            .proxy(Proxy.NO_PROXY)
            // Shared with the playback proxy so connectivity changes flush every playback lookup together.
            .dns(OriginBoundPlaybackProxy.guardedDns)
            .addNetworkInterceptor(IptvHttpClient.SocketZoneGuardInterceptor(defaultAllowPrivateLan = false))
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    sealed interface RedirectResolutionResult {
        data class Success(
            val request: ResolvedPlaybackRequest,
            val strippedCrossOriginHeaders: Boolean = false,
            val redirectCount: Int = 0,
        ) : RedirectResolutionResult

        data class Blocked(
            val reason: String,
            val cause: Throwable? = null,
        ) : RedirectResolutionResult

        /** M230: Transient DNS/connect/read IOException — retryable (backup DNS & feed failover), not a policy block. */
        data class NetworkFailure(
            val reason: String,
            val cause: IOException,
            val isDnsFailure: Boolean = false,
        ) : RedirectResolutionResult
    }

    private fun isPolicyBlockException(e: IOException): Boolean {
        if (CredentialTransportException.find(e) != null) return true
        val msg = e.message.orEmpty()
        return msg.contains("Blocked", ignoreCase = true) ||
            msg.contains("restricted", ignoreCase = true) ||
            msg.contains("private LAN", ignoreCase = true)
    }

    @JvmOverloads
    fun isAllowedPlaybackUrl(
        rawUrl: String,
        isVerifiedLocalFile: Boolean = false,
    ): Boolean {
        if (SharedMpvStreamSecurity.isAllowedRemotePlaybackUrl(rawUrl)) return true
        if (!isVerifiedLocalFile) return false
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || SharedMpvStreamSecurity.hasControlChars(trimmed)) return false
        return SharedMpvStreamSecurity.isLocalFileOrContentUrl(trimmed)
    }

    fun isLocalFileOrContentUrl(rawUrl: String): Boolean =
        SharedMpvStreamSecurity.isLocalFileOrContentUrl(rawUrl)

    fun requiresMpvTlsCaBundle(rawUrl: String, usingHttpProxy: Boolean = false): Boolean =
        SharedMpvStreamSecurity.requiresMpvTlsCaBundle(rawUrl, usingHttpProxy)

    private data class ParsedLocalUriParts(
        val scheme: String,
        val authority: String?,
        val path: String?,
    )

    private fun decodePercentEncodedUtf8(raw: String): String? =
        SharedMpvStreamSecurity.decodePercentEncodedUtf8(raw)

    private fun parseLocalUriParts(trimmed: String): ParsedLocalUriParts? {
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code < 0x20 || it == '\u007F' }) return null

        val androidUri = runCatching { trimmed.toUri() }.getOrNull()
        val androidScheme = androidUri?.scheme?.takeIf { it.isNotBlank() }
        if (androidUri != null && androidScheme != null) {
            val decodedPath = androidUri.path
            if (decodedPath != null && decodedPath.any { it.code < 0x20 || it == '\u007F' }) return null
            return ParsedLocalUriParts(
                scheme = androidScheme.lowercase(Locale.US),
                authority = androidUri.authority,
                path = decodedPath,
            )
        }

        // Pure JVM fallback when android.net.Uri stubs return null (unitTests.isReturnDefaultValues = true).
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = trimmed.substring(0, schemeSep).lowercase(Locale.US)
        val afterSchemeRaw = trimmed.substring(schemeSep + 3)
        val stopIdx = afterSchemeRaw.indexOfAny(charArrayOf('?', '#'))
        val authorityAndPath = if (stopIdx >= 0) afterSchemeRaw.substring(0, stopIdx) else afterSchemeRaw
        if (authorityAndPath.isEmpty()) return null

        val authority: String?
        val rawPath: String
        if (authorityAndPath.startsWith("/")) {
            authority = ""
            rawPath = authorityAndPath
        } else {
            val slashIdx = authorityAndPath.indexOf('/')
            if (slashIdx >= 0) {
                authority = authorityAndPath.substring(0, slashIdx)
                rawPath = authorityAndPath.substring(slashIdx)
            } else {
                authority = authorityAndPath
                rawPath = ""
            }
        }
        val decodedPath = decodePercentEncodedUtf8(rawPath) ?: return null
        if (decodedPath.any { it.code < 0x20 || it == '\u007F' }) return null
        val normalizedPath = if (
            File.separatorChar == '\\' &&
            decodedPath.length >= 3 &&
            decodedPath[0] == '/' &&
            decodedPath[1].isLetter() &&
            decodedPath[2] == ':'
        ) {
            decodedPath.substring(1)
        } else {
            decodedPath
        }
        return ParsedLocalUriParts(
            scheme = scheme,
            authority = authority,
            path = normalizedPath,
        )
    }

    internal data class PersistedUriGrant(
        val uriString: String,
        val isReadPermission: Boolean,
    )

    private data class ParsedContentUriStructure(
        val authority: String,
        val segments: List<String>,
        val rawQuery: String?,
        val rawFragment: String?,
    )

    private fun parseContentUriStructure(rawUrl: String): ParsedContentUriStructure? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || SharedMpvStreamSecurity.hasControlChars(trimmed)) return null
        if (!trimmed.startsWith("content://", ignoreCase = true)) return null
        val afterScheme = trimmed.substring("content://".length)
        val fragIdx = afterScheme.indexOf('#')
        val beforeFrag = if (fragIdx >= 0) afterScheme.substring(0, fragIdx) else afterScheme
        val rawFragment = if (fragIdx >= 0) afterScheme.substring(fragIdx + 1) else null
        val queryIdx = beforeFrag.indexOf('?')
        val authorityAndPath = if (queryIdx >= 0) beforeFrag.substring(0, queryIdx) else beforeFrag
        val rawQuery = if (queryIdx >= 0) beforeFrag.substring(queryIdx + 1) else null
        val slashIdx = authorityAndPath.indexOf('/')
        if (slashIdx <= 0) return null
        val rawAuthority = authorityAndPath.substring(0, slashIdx)
        if (rawAuthority.isEmpty() || rawAuthority.any { it.isWhitespace() || it == '@' } || SharedMpvStreamSecurity.hasControlChars(rawAuthority)) return null
        val authority = rawAuthority
        val rawPath = authorityAndPath.substring(slashIdx + 1)
        if (rawPath.isEmpty()) return null
        val rawSegments = rawPath.split('/')
        val decodedSegments = ArrayList<String>(rawSegments.size)
        for (rawSeg in rawSegments) {
            if (rawSeg.isEmpty()) return null
            val decoded = decodePercentEncodedUtf8(rawSeg) ?: return null
            if (decoded.isEmpty() || SharedMpvStreamSecurity.hasControlChars(decoded)) return null
            if (decoded.split('/', '\\').any { part -> part == ".." }) return null
            if ('%' in decoded) {
                val decodedTwice = decodePercentEncodedUtf8(decoded) ?: return null
                if (decodedTwice.isEmpty() || SharedMpvStreamSecurity.hasControlChars(decodedTwice)) return null
                if (decodedTwice.split('/', '\\').any { part -> part == ".." }) return null
            }
            decodedSegments.add(decoded)
        }
        return ParsedContentUriStructure(
            authority = authority,
            segments = decodedSegments,
            rawQuery = rawQuery,
            rawFragment = rawFragment,
        )
    }

    /**
     * Validates a SAF `content://` URI strictly against persisted read-permission grants (G01):
     * - A single-document grant matches ONLY that exact URI (never sibling files or directories).
     * - A document-tree grant (`/tree/<treeId>`) matches ONLY `/tree/<treeId>/document/<childDocId>`
     *   on the same authority without query/fragment smuggling or `..` traversal, enforcing volume &
     *   relative-path prefix containment for hierarchical `<volume>:<path>` document IDs.
     */
    internal fun isContentUriCoveredByPersistedGrants(
        rawUrl: String,
        grants: Collection<PersistedUriGrant>,
    ): Boolean {
        if (grants.isEmpty()) return false
        val target = parseContentUriStructure(rawUrl) ?: return false
        for (grant in grants) {
            if (!grant.isReadPermission) continue
            val granted = parseContentUriStructure(grant.uriString) ?: continue
            if (!granted.authority.equals(target.authority, ignoreCase = true)) continue
            val isTreeGrant = granted.segments.size == 2 &&
                granted.segments[0] == "tree" &&
                granted.rawQuery == null &&
                granted.rawFragment == null
            if (isTreeGrant) {
                val treeDocId = granted.segments[1]
                val matchesTreeChild = target.segments.size == 4 &&
                    target.segments[0] == "tree" &&
                    target.segments[1] == treeDocId &&
                    target.segments[2] == "document" &&
                    target.rawQuery == null &&
                    target.rawFragment == null
                if (!matchesTreeChild) continue
                val childDocId = target.segments[3]
                if (':' in treeDocId) {
                    if (':' !in childDocId) continue
                    val treeVol = treeDocId.substringBefore(':')
                    val childVol = childDocId.substringBefore(':')
                    if (treeVol != childVol) continue
                    val treeRel = treeDocId.substringAfter(':').trim('/', '\\')
                    val childRel = childDocId.substringAfter(':').trim('/', '\\')
                    if (treeRel.isNotEmpty() && childRel != treeRel && !childRel.startsWith("$treeRel/")) {
                        continue
                    }
                }
                return true
            } else {
                // Single-document grant: exact match only — never confers sibling access.
                if (granted.segments == target.segments &&
                    granted.rawQuery == target.rawQuery &&
                    granted.rawFragment == target.rawFragment
                ) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Checks whether a SAF directory tree root URI (`/tree/<treeId>`) itself has a persisted read-only
     * grant, keeping [isContentUriCoveredByPersistedGrants] strictly child-only for media playback URIs.
     */
    internal fun isTreeRootGrantCoveredByPersistedGrants(
        rawTreeUri: String,
        grants: Collection<PersistedUriGrant>,
    ): Boolean {
        if (grants.isEmpty()) return false
        val target = parseContentUriStructure(rawTreeUri) ?: return false
        if (target.segments.size != 2 || target.segments[0] != "tree" || target.rawQuery != null || target.rawFragment != null) {
            return false
        }
        return grants.any { grant ->
            if (!grant.isReadPermission) return@any false
            val granted = parseContentUriStructure(grant.uriString) ?: return@any false
            granted.authority.equals(target.authority, ignoreCase = true) &&
                granted.segments == target.segments &&
                granted.rawQuery == null &&
                granted.rawFragment == null
        }
    }

    fun isGrantedSafTreeRoot(context: Context, rawTreeUri: String): Boolean {
        val persisted = runCatching { context.contentResolver?.persistedUriPermissions }.getOrNull().orEmpty()
        if (persisted.isEmpty()) return false
        val grants = persisted.mapNotNull { perm ->
            val uriStr = runCatching { perm.uri?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            PersistedUriGrant(uriString = uriStr, isReadPermission = perm.isReadPermission)
        }
        return isTreeRootGrantCoveredByPersistedGrants(rawTreeUri, grants)
    }

    fun isAppOwnedContentUri(context: Context, rawUrl: String): Boolean {
        val parsed = parseLocalUriParts(rawUrl.trim()) ?: return false
        if (parsed.scheme != "content") return false
        val authority = parsed.authority?.trim().orEmpty()
        val pkg = context.packageName
        return pkg.isNotBlank() && (authority == pkg || authority.startsWith("$pkg."))
    }

    fun isGrantedSafReadUri(context: Context, rawUrl: String): Boolean {
        val persisted = runCatching { context.contentResolver?.persistedUriPermissions }.getOrNull().orEmpty()
        if (persisted.isEmpty()) return false
        val grants = persisted.mapNotNull { perm ->
            val uriStr = runCatching { perm.uri?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            PersistedUriGrant(uriString = uriStr, isReadPermission = perm.isReadPermission)
        }
        return isContentUriCoveredByPersistedGrants(rawUrl, grants)
    }

    /** Persists a strictly read-only SAF permission (never requests write access, separate from DVR SAF). */
    fun takeReadOnlySafPermission(context: Context, uri: Uri): Boolean {
        if (!uri.scheme.equals("content", ignoreCase = true)) return false
        return runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        }.getOrDefault(false)
    }

    fun takeReadOnlySafPermission(context: Context, rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("content://", ignoreCase = true)) return false
        val uri = runCatching { trimmed.toUri() }.getOrNull() ?: return false
        return takeReadOnlySafPermission(context, uri)
    }

    /**
     * Opens a strictly read-only [ParcelFileDescriptor] for a verified `content://` URI (app-owned or
     * covered by a persisted SAF read grant) suitable for handing off to Android `libmpv` via `fdclose://`.
     */
    fun openValidatedSafReadOnlyFd(context: Context, rawUrl: String): ParcelFileDescriptor? {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("content://", ignoreCase = true)) return null
        if (!isVerifiedLocalFileUrl(context, trimmed)) return null
        val uri = runCatching { trimmed.toUri() }.getOrNull() ?: return null
        return runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
    }

    /**
     * Returns `true` only when [rawUrl] points to an app-owned recording/download file, an
     * app-scoped `content://` authority, or a SAF `content://` URI covered by a persisted read grant,
     * preventing arbitrary local-file disclosure via playlists, servers, or sidecars.
     */
    fun resolveVerifiedLocalFile(context: Context, rawUrl: String): File? {
        val trimmed = rawUrl.trim()
        val parsed = parseLocalUriParts(trimmed) ?: return null
        if (parsed.scheme != "file") return null
        if (!parsed.authority.isNullOrBlank()) return null
        val parsedPath = parsed.path?.takeIf { it.isNotBlank() } ?: return null
        val targetCanonical = runCatching { File(parsedPath).canonicalFile }.getOrNull() ?: return null
        val allowedRoots = buildList {
            context.noBackupFilesDir?.let { add(File(it, "recordings")) }
            add(File(context.filesDir, "downloads"))
            runCatching { context.getExternalFilesDir("downloads") }.getOrNull()?.let(::add)
        }
        return if (SharedMpvStreamSecurity.isWithinAllowedRoots(targetCanonical, allowedRoots)) targetCanonical else null
    }

    fun isVerifiedLocalFileUrl(context: Context, rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        val parsed = parseLocalUriParts(trimmed) ?: return false
        return when (parsed.scheme) {
            "file" -> resolveVerifiedLocalFile(context, trimmed) != null
            "content" -> isAppOwnedContentUri(context, trimmed) || isGrantedSafReadUri(context, trimmed)
            else -> false
        }
    }

    fun isHttpOrHttpsUrl(rawUrl: String): Boolean = SharedMpvStreamSecurity.isHttpOrHttpsUrl(rawUrl)

    fun hasSensitiveAuthHeaders(headers: Map<String, String>): Boolean =
        SharedMpvStreamSecurity.hasSensitiveAuthHeaders(headers)

    fun stripSensitiveAuthHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return headers
        val filtered = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            if (k.trim().lowercase(Locale.US) in IptvHttpSecurity.SAFE_CROSS_ORIGIN_REDIRECT_HEADERS) {
                filtered[k] = v
            }
        }
        return filtered
    }

    fun isSameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port

    private fun isBlockedHostLiteral(host: String, allowPrivateLan: Boolean): Boolean {
        val normalized = StreamUrlResolver.normalizeHost(host).substringBefore('%')
        if (!StreamUrlResolver.isSafeHostString(normalized)) return true
        DialbirdIpUtils.parseFlexibleIpv4Literal(normalized)?.let { ipv4 ->
            if (DialbirdIpUtils.isBlockedSpecialAddressBytes(ipv4)) return true
            if (!allowPrivateLan && DialbirdIpUtils.isPrivateLanAddressBytes(ipv4)) return true
        }
        if (':' in normalized) {
            val ipv6 = DialbirdIpUtils.parseIpv6Literal(normalized) ?: return true
            if (DialbirdIpUtils.isBlockedSpecialAddressBytes(ipv6)) return true
            if (!allowPrivateLan && DialbirdIpUtils.isPrivateLanAddressBytes(ipv6)) return true
        }
        return false
    }

    /**
     * Zone check for the resolved addresses of a non-HTTP network playback host. Unicast addresses must be
     * outside the special/blocked ranges (incl. embedded IPv4) and, unless [allowPrivateLan], outside private
     * LAN. When [allowMulticastGroups] (udp/rtp), a multicast address is judged by its scope exactly like a
     * multicast literal (Desktop `isAllowedNativeNetworkTarget` / [DialbirdIpUtils.isMulticastScopeAllowed]):
     * routed groups pass, local-network groups need [allowPrivateLan], node/interface-local never pass.
     */
    internal fun isResolvedNativeTargetAllowed(
        resolved: List<InetAddress>,
        allowPrivateLan: Boolean,
        allowMulticastGroups: Boolean,
    ): Boolean {
        if (resolved.isEmpty()) return false
        return resolved.all { addr ->
            if (allowMulticastGroups && addr.isMulticastAddress) {
                DialbirdIpUtils.isMulticastScopeAllowed(DialbirdIpUtils.classifyMulticastScope(addr.address), allowPrivateLan)
            } else {
                !StreamUrlResolver.isBlockedSpecialAddress(addr) &&
                    !StreamUrlResolver.isEmbeddedIpv4Address(addr) &&
                    (allowPrivateLan || !StreamUrlResolver.isPrivateLanAddress(addr))
            }
        }
    }

    /**
     * Validates HTTP(S) playback requests and resolves redirects before handing the final URL
     * and headers to `libmpv`, enforcing DNS + socket-zone SSRF policy on all HTTP(S) URLs and
     * stripping `Authorization`, `X-Plex-Token`, `X-Emby-Token`, and related credentials whenever
     * a redirect crosses origins or downgrades from HTTPS to HTTP. A credential-free Referer or Origin is kept.
     *
     * For live streams without sensitive auth headers, validates URL safety and DNS/IP zone
     * without opening an extra streaming HTTP connection that could burn a single-slot provider limit.
     * That check cannot bind the request made later: [MpvDohRouter] applies the same policy to the actual
     * connection, its redirects and its sub-resources.
     */
    @JvmOverloads
    fun resolveAuthenticatedRedirects(
        request: ResolvedPlaybackRequest,
        httpClient: OkHttpClient = defaultRedirectProbeClient,
        isLive: Boolean = false,
        isVerifiedLocalFile: Boolean = false,
        allowGetFallbackWithoutAuth: Boolean = false,
    ): RedirectResolutionResult {
        if (!isAllowedPlaybackUrl(request.url, isVerifiedLocalFile = isVerifiedLocalFile)) {
            return RedirectResolutionResult.Blocked("Blocked playback URL with unsupported scheme")
        }
        if (!isHttpOrHttpsUrl(request.url)) {
            if (!isLocalFileOrContentUrl(request.url)) {
                val parsedAuthority = SharedMpvStreamSecurity.parseNetworkAuthority(request.url, rejectBackslash = true)
                    ?: return RedirectResolutionResult.Blocked("Blocked network playback URL missing host")
                val parsedScheme = parsedAuthority.scheme
                val rawHost = parsedAuthority.host
                val isMulticastScheme = parsedScheme in SharedMpvStreamSecurity.MULTICAST_CAPABLE_SCHEMES
                val literalAddr = runCatching {
                    DialbirdIpUtils.parseIpLiteralBytes(rawHost)?.let { InetAddress.getByAddress(it) }
                }.getOrNull()
                val isMulticastGroup = isMulticastScheme && literalAddr?.isMulticastAddress == true
                // Same scope policy as Desktop (DialbirdIpUtils.classifyMulticastScope): routed ISP IPTV groups are
                // exempt from the unicast host/DNS checks, local-network scopes need allowPrivateLan, and
                // node/interface-local scopes never leave the host.
                if (isMulticastGroup &&
                    !DialbirdIpUtils.isMulticastScopeAllowed(
                        DialbirdIpUtils.classifyMulticastScope(literalAddr!!.address),
                        request.allowPrivateLan,
                    )
                ) {
                    return RedirectResolutionResult.Blocked("Blocked multicast group outside the allowed scope")
                }
                if (!isMulticastGroup) {
                    if (isBlockedHostLiteral(rawHost, request.allowPrivateLan) ||
                        (!request.allowPrivateLan && StreamUrlResolver.isPrivateLanHostString(rawHost))
                    ) {
                        return RedirectResolutionResult.Blocked("Blocked playback URL targeting restricted or private LAN host")
                    }
                    // udp/rtp IP literals were fully judged above; a udp/rtp *name* is resolved like any other host,
                    // because FFmpeg resolves it and joins (or, for rtp, sends to) whatever it points at.
                    if (!isMulticastScheme || literalAddr == null) {
                        val resolved = try {
                            httpClient.dns.lookup(rawHost)
                        } catch (e: IOException) {
                            return if (isPolicyBlockException(e)) {
                                RedirectResolutionResult.Blocked(
                                    reason = "Blocked playback host: ${e.message ?: e::class.simpleName}",
                                    cause = e,
                                )
                            } else {
                                RedirectResolutionResult.NetworkFailure(
                                    reason = "Failed to resolve playback host: ${e.message ?: e::class.simpleName}",
                                    cause = e,
                                    isDnsFailure = true,
                                )
                            }
                        }
                        if (!isResolvedNativeTargetAllowed(resolved, request.allowPrivateLan, allowMulticastGroups = isMulticastScheme)) {
                            return RedirectResolutionResult.Blocked("Blocked playback URL resolving to restricted IP address")
                        }
                    }
                }
            }
            return RedirectResolutionResult.Success(request)
        }
        if (!StreamUrlResolver.isSafeHttpUrl(request.url)) {
            return RedirectResolutionResult.Blocked("Blocked unsafe HTTP playback URL")
        }
        var currentUrl = request.url.trim().toHttpUrlOrNull()
            ?: return RedirectResolutionResult.Blocked("Malformed HTTP playback URL")
        if (isBlockedHostLiteral(currentUrl.host, request.allowPrivateLan) ||
            (!request.allowPrivateLan && StreamUrlResolver.isPrivateLanHostString(currentUrl.host))
        ) {
            return RedirectResolutionResult.Blocked("Blocked playback URL targeting restricted or private LAN host")
        }

        // M04: Treat any non-allowlisted custom header (not only denylisted names) as auth so redirects are pre-resolved.
        val hasAuth = hasSensitiveAuthHeaders(request.headers) || hasNonSafeRedirectHeaders(request.headers)
        if (isLive && !hasAuth && !allowGetFallbackWithoutAuth) {
            val resolved = try {
                httpClient.dns.lookup(currentUrl.host)
            } catch (e: IOException) {
                return if (isPolicyBlockException(e)) {
                    RedirectResolutionResult.Blocked(
                        reason = "Blocked playback host: ${e.message ?: e::class.simpleName}",
                        cause = e,
                    )
                } else {
                    RedirectResolutionResult.NetworkFailure(
                        reason = "Failed to resolve playback host: ${e.message ?: e::class.simpleName}",
                        cause = e,
                        isDnsFailure = true,
                    )
                }
            }
            if (resolved.isEmpty() ||
                resolved.any { StreamUrlResolver.isBlockedSpecialAddress(it) || StreamUrlResolver.isEmbeddedIpv4Address(it) } ||
                (!request.allowPrivateLan && resolved.any { StreamUrlResolver.isPrivateLanAddress(it) })
            ) {
                return RedirectResolutionResult.Blocked("Blocked playback URL resolving to restricted IP address")
            }
            return RedirectResolutionResult.Success(request)
        }

        val initialHost = currentUrl.host
        val initialPort = currentUrl.port
        val initialStartedPublic = if (!request.allowPrivateLan) {
            true
        } else if (StreamUrlResolver.isPrivateLanHostString(initialHost) ||
            LanHostAddressPolicy.parsePlexDirectIpBytes(initialHost) != null
        ) {
            false
        } else {
            val initialAddrs = runCatching { httpClient.dns.lookup(initialHost) }.getOrNull().orEmpty()
            if (initialAddrs.isEmpty()) {
                httpClient === defaultRedirectProbeClient
            } else {
                initialAddrs.none { StreamUrlResolver.isPrivateLanAddress(it) }
            }
        }
        var leftLanZone = false
        var currentHeaders: Map<String, String> = LinkedHashMap(request.headers)
        var strippedCrossOrigin = false
        var hops = 0

        while (hops < MAX_REDIRECTS) {
            val allowPrivateForHop = request.allowPrivateLan && !initialStartedPublic && !leftLanZone
            val zonePolicy = IptvHttpClient.OriginZonePolicy(
                allowPrivateLan = allowPrivateForHop,
                lanOnly = false,
                rootOriginHost = initialHost,
            )
            val (code, location) = try {
                probeHop(
                    client = httpClient,
                    url = currentUrl,
                    headers = currentHeaders,
                    userAgent = request.userAgent,
                    zonePolicy = zonePolicy,
                    allowGetFallback = hasAuth || allowGetFallbackWithoutAuth,
                ).use { response ->
                    val status = response.code
                    val loc = response.header("Location")?.trim().orEmpty()
                    if (status in REDIRECT_CODES) {
                        drainBoundedRedirectBody(response)
                    }
                    status to loc
                }
            } catch (e: IOException) {
                return if (isPolicyBlockException(e)) {
                    RedirectResolutionResult.Blocked(
                        reason = "Failed to verify redirect policy for stream: ${e.message ?: e::class.simpleName}",
                        cause = e,
                    )
                } else {
                    RedirectResolutionResult.NetworkFailure(
                        reason = "Failed to verify redirect policy for stream: ${e.message ?: e::class.simpleName}",
                        cause = e,
                        isDnsFailure = e is java.net.UnknownHostException,
                    )
                }
            }

            if (code !in REDIRECT_CODES || location.isEmpty()) {
                return RedirectResolutionResult.Success(
                    request = request.copy(
                        url = currentUrl.toString(),
                        headers = currentHeaders,
                    ),
                    strippedCrossOriginHeaders = strippedCrossOrigin,
                    redirectCount = hops,
                )
            }

            val nextUrl = currentUrl.resolve(location)
                ?: return RedirectResolutionResult.Blocked("Blocked malformed redirect target")
            if (nextUrl.scheme.lowercase(Locale.US) !in HTTP_SCHEMES ||
                !StreamUrlResolver.isSafeHttpUrl(nextUrl.toString())
            ) {
                return RedirectResolutionResult.Blocked("Blocked redirect to disallowed or unsafe target: ${nextUrl.scheme}")
            }
            if (isBlockedHostLiteral(nextUrl.host, request.allowPrivateLan) ||
                (!request.allowPrivateLan && StreamUrlResolver.isPrivateLanHostString(nextUrl.host))
            ) {
                return RedirectResolutionResult.Blocked("Blocked redirect to restricted or private LAN host")
            }
            val nextIsPrivateLanHost = StreamUrlResolver.isPrivateLanHostString(nextUrl.host) ||
                LanHostAddressPolicy.parsePlexDirectIpBytes(nextUrl.host) != null
            if (nextIsPrivateLanHost) {
                if (initialStartedPublic) {
                    return RedirectResolutionResult.Blocked("Blocked cross-zone redirect from public host to private LAN")
                }
                if (leftLanZone) {
                    return RedirectResolutionResult.Blocked("Blocked redirect bouncing from public host back into private LAN")
                }
                if (!nextUrl.host.equals(initialHost, ignoreCase = true) || nextUrl.port != initialPort) {
                    return RedirectResolutionResult.Blocked("Blocked cross-host/port private LAN redirect")
                }
            } else if (!initialStartedPublic) {
                leftLanZone = true
            }

            val sameOrigin = isSameOrigin(currentUrl, nextUrl)
            val downgradeToHttp = currentUrl.isHttps && !nextUrl.isHttps
            if (downgradeToHttp && StreamUrlResolver.isStrictHttpsCredentialsEnabled() && hasSensitiveAuthHeaders(currentHeaders)) {
                return RedirectResolutionResult.Blocked(
                    reason = "Blocked HTTPS-to-HTTP credential downgrade on redirect",
                    cause = CredentialTransportException(downgraded = true),
                )
            }
            if (!sameOrigin || downgradeToHttp) {
                val stripped = stripSensitiveAuthHeaders(currentHeaders) +
                    OriginBoundPlaybackProxy.credentialFreeReferrerHeaders(currentHeaders)
                if (stripped.size != currentHeaders.size) {
                    strippedCrossOrigin = true
                }
                currentHeaders = stripped
            }
            currentUrl = nextUrl
            hops++
        }

        return RedirectResolutionResult.Blocked("Exceeded maximum HTTP redirects ($MAX_REDIRECTS)")
    }

    /**
     * The main request to validate subtitles against. Any request header limits subtitles to the origin of the
     * stream. A Referer kept across a redirect carries no secret, so it must not reject subtitles of the first host.
     */
    internal fun subtitleRequestAfterRedirects(
        original: ResolvedPlaybackRequest,
        resolved: ResolvedPlaybackRequest,
    ): ResolvedPlaybackRequest {
        if (resolved.url == original.url) return resolved
        val harmless = OriginBoundPlaybackProxy.credentialFreeReferrerHeaders(resolved.headers).keys
        return resolved.copy(
            headers = resolved.headers.filterKeys { name -> harmless.none { it.equals(name.trim(), ignoreCase = true) } },
        )
    }

    fun validateExternalSubtitleUrl(
        rawUrl: String,
        allowPrivateLan: Boolean,
        isVerifiedLocalSubtitle: Boolean = false,
        userAgent: String = StreamUrlResolver.DEFAULT_USER_AGENT,
        headers: Map<String, String> = emptyMap(),
        httpClient: OkHttpClient = defaultRedirectProbeClient,
    ): RedirectResolutionResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) {
            return RedirectResolutionResult.Blocked("Blocked external subtitle URL with unsupported scheme")
        }
        if (!isHttpOrHttpsUrl(trimmed)) {
            if (isVerifiedLocalSubtitle && isLocalFileOrContentUrl(trimmed)) {
                return RedirectResolutionResult.Success(
                    ResolvedPlaybackRequest(
                        url = trimmed,
                        userAgent = userAgent,
                        headers = headers,
                        allowPrivateLan = allowPrivateLan,
                    ),
                )
            }
            return RedirectResolutionResult.Blocked("Blocked external subtitle URL with unsupported scheme")
        }
        return resolveAuthenticatedRedirects(
            request = ResolvedPlaybackRequest(
                url = trimmed,
                userAgent = userAgent,
                headers = headers,
                allowPrivateLan = allowPrivateLan,
            ),
            httpClient = httpClient,
            isLive = false,
            isVerifiedLocalFile = false,
            allowGetFallbackWithoutAuth = true,
        )
    }

    /**
     * Drains small unread redirect/error bodies (bounded by [maxBytes] and [timeoutMs]) before
     * closing so HTTP/1.1 keep-alive connections can be reused without risking tarpit stalls.
     * Returns `true` when EOF was reached within budget (or no body exists).
     */
    internal fun drainBoundedRedirectBody(
        response: Response,
        maxBytes: Long = MAX_REDIRECT_DRAIN_BYTES,
        timeoutMs: Long = REDIRECT_DRAIN_TIMEOUT_MS,
    ): Boolean {
        if (maxBytes <= 0L || timeoutMs <= 0L) return false
        val body = response.body
        val isHeadResponse = response.request.method.equals("HEAD", ignoreCase = true)
        val contentLength = body.contentLength()
        if (contentLength == 0L) return true
        if (!isHeadResponse && contentLength > maxBytes) return false
        return runCatching {
            val source = body.source()
            val timeout = source.timeout()
            val prevTimeoutNanos = timeout.timeoutNanos()
            val prevHasDeadline = timeout.hasDeadline()
            val prevDeadlineNanos = if (prevHasDeadline) timeout.deadlineNanoTime() else 0L
            val drainDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val effectiveDeadlineNs = if (prevHasDeadline && prevDeadlineNanos - drainDeadlineNs < 0L) {
                prevDeadlineNanos
            } else {
                drainDeadlineNs
            }
            val sink = okio.Buffer()
            try {
                timeout.timeout(timeoutMs, TimeUnit.MILLISECONDS)
                timeout.deadlineNanoTime(effectiveDeadlineNs)
                var totalRead = 0L
                var drained = false
                while (true) {
                    if (System.nanoTime() - effectiveDeadlineNs >= 0L) break
                    val maxStep = (maxBytes - totalRead) + 1L
                    val n = source.read(sink, maxStep)
                    sink.clear()
                    if (n == -1L) {
                        drained = true
                        break
                    }
                    totalRead += n
                    if (totalRead > maxBytes) break
                }
                drained
            } finally {
                sink.clear()
                if (prevHasDeadline) {
                    timeout.deadlineNanoTime(prevDeadlineNanos)
                } else {
                    timeout.clearDeadline()
                }
                timeout.timeout(prevTimeoutNanos, TimeUnit.NANOSECONDS)
            }
        }.getOrDefault(false)
    }

    private fun probeHop(
        client: OkHttpClient,
        url: HttpUrl,
        headers: Map<String, String>,
        userAgent: String,
        zonePolicy: IptvHttpClient.OriginZonePolicy,
        allowGetFallback: Boolean,
    ): Response {
        val urlStr = url.toString()
        val skipHead = allowGetFallback && HeadUnsupportedCache.shared.isHeadUnsupported("", urlStr)
        if (!skipHead) {
            val headReq = buildProbeRequest(url, headers, userAgent, method = "HEAD", zonePolicy = zonePolicy)
            val headResp = runCatching { client.newCall(headReq).execute() }
            if (headResp.isSuccess) {
                val resp = headResp.getOrThrow()
                if ((resp.code != 405 && resp.code != 501) || !allowGetFallback) {
                    return resp
                }
                HeadUnsupportedCache.shared.recordHeadUnsupported("", urlStr)
                drainBoundedRedirectBody(resp)
                resp.close()
            } else {
                // Never silently turn a HEAD timeout or network/SSRF error into a second GET probe.
                throw headResp.exceptionOrNull() as? IOException
                    ?: IOException("HEAD probe failed", headResp.exceptionOrNull())
            }
        }
        val getReq = buildProbeRequest(url, headers, userAgent, method = "GET", zonePolicy = zonePolicy)
        return client.newCall(getReq).execute()
    }

    private fun buildProbeRequest(
        url: HttpUrl,
        headers: Map<String, String>,
        userAgent: String,
        method: String,
        zonePolicy: IptvHttpClient.OriginZonePolicy,
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .tag(IptvHttpClient.OriginZonePolicy::class.java, zonePolicy)
        var hasUa = false
        for ((k, v) in headers) {
            val cleanK = k.replace("\r", "").replace("\n", "").replace("\u0000", "").trim()
            val cleanV = v.replace("\r", "").replace("\n", "").replace("\u0000", "").trim()
            if (cleanK.isEmpty() || cleanV.isEmpty()) continue
            if (cleanK.equals("User-Agent", ignoreCase = true)) {
                hasUa = true
            }
            builder.header(cleanK, cleanV)
        }
        if (!hasUa) {
            val resolvedUa = userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
                .replace("\r", "").replace("\n", "").replace("\u0000", "").trim()
            if (resolvedUa.isNotEmpty()) {
                builder.header("User-Agent", resolvedUa)
            }
        }
        if (method == "GET") {
            builder.header("Range", "bytes=0-0")
            builder.get()
        } else {
            builder.head()
        }
        return builder.build()
    }

    fun parseTlsErrorFromMpvLog(prefix: String, level: Int, text: String): String? =
        SharedMpvStreamSecurity.parseTlsErrorFromMpvLog(
            prefix = prefix,
            level = level,
            text = text,
            warnLogLevel = MPV_LOG_LEVEL_WARN,
        )
}
