package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.net.DesktopCaBundleExporter
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.MulticastScope
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.DrmPlaybackConfig
import com.dialbird.app.player.DrmScheme
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.recording.SmbRecordingStorage
import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Tracks ownership of `mpv_terminate_destroy` across the reaper thread and a slow render task:
 * `0 = pending`, `1 = render quiesced (reaper destroys)`, `2 = ownership transferred to render task`.
 */
internal class RenderTeardownHandoff(
    val mpvPtr: Pointer,
) {
    val state = AtomicInteger(0)
}

/**
 * Ordered per-slot FIFO command queue backed by an unbounded [Channel] drained by a single
 * sequential worker coroutine, eliminating out-of-order races between back-to-back commands.
 */
internal open class MpvSlotCommandDispatcher(
    scope: CoroutineScope,
    private val mutex: Mutex = Mutex(),
    private val isClosed: () -> Boolean = { false },
) {
    private val channel = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    private val workerJob = scope.launch {
        for (task in channel) {
            if (closed.get() || isClosed()) continue
            runSuspendCatching {
                mutex.withLock {
                    if (!closed.get() && !isClosed()) task()
                }
            }.onFailure { error ->
                Logger.getLogger("DialbirdPlayer").warning("Slot command failed (" + error.javaClass.simpleName + ")")
            }
        }
    }.also { job ->
        job.invokeOnCompletion {
            closed.set(true)
            channel.cancel()
        }
    }

    fun enqueue(block: suspend () -> Unit): Boolean {
        if (closed.get() || isClosed()) return false
        return channel.trySend(block).isSuccess
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        channel.close()
        workerJob.cancel()
    }
}

/**
 * Memoizes Desktop OS CA PEM bundle export & validation by `(path, mtime, size)` so repeated opens
 * (e.g. `rtsps://` / `rtmps://` zaps) do not re-parse hundreds of X.509 certificates on every open.
 */
internal class CaBundleMemoizer(
    private val targetFileProvider: () -> File,
    private val validateFn: (File) -> List<*> = { DesktopCaBundleExporter.validatePemBundleFile(it) },
    private val exportFn: (File) -> DesktopCaBundleExporter.ExportResult = { DesktopCaBundleExporter.exportDefaultCaBundle(it) },
) {
    private data class ValidatedStamp(
        val file: File,
        val lastModifiedMs: Long,
        val lengthBytes: Long,
    )

    private val lock = Any()
    @Volatile
    private var cachedStamp: ValidatedStamp? = null

    fun ensureExported(): File = synchronized(lock) {
        val stamp = cachedStamp
        if (stamp != null && stamp.file.isFile) {
            val curMod = stamp.file.lastModified()
            val curLen = stamp.file.length()
            if (curLen > 0L && curMod == stamp.lastModifiedMs && curLen == stamp.lengthBytes) {
                return@synchronized stamp.file
            }
            if (runCatching { validateFn(stamp.file) }.isSuccess) {
                cachedStamp = ValidatedStamp(stamp.file, curMod, curLen)
                return@synchronized stamp.file
            }
        }
        val target = targetFileProvider()
        val result = try {
            exportFn(target)
        } catch (t: Throwable) {
            Logger.getLogger("com.dialbird.app.tls")
                .log(Level.WARNING, "TLS CA bundle export failed (${t.javaClass.simpleName}: ${t.message})", t)
            throw t
        }
        Logger.getLogger("com.dialbird.app.tls")
            .info("TLS CA bundle exported for libmpv: ${result.certificateCount} certificates")
        cachedStamp = ValidatedStamp(
            file = result.pemFile,
            lastModifiedMs = result.pemFile.lastModified(),
            lengthBytes = result.pemFile.length(),
        )
        result.pemFile
    }
}

/**
 * Parallel slot teardown helper with a single bounded global shutdown deadline so 4 Multi-View
 * tiles tear down concurrently in <= 5s instead of sequentially blocking up to 40s.
 */
internal object MpvParallelShutdown {
    const val DEFAULT_GLOBAL_SHUTDOWN_DEADLINE_MS = 5_000L

    fun <T> releaseAllBounded(
        items: List<T>,
        globalDeadlineMs: Long = DEFAULT_GLOBAL_SHUTDOWN_DEADLINE_MS,
        threadNamePrefix: String = "dialbird-mpv-shutdown",
        releaseAction: (item: T, remainingBudgetMs: Long) -> Unit,
    ): Boolean {
        if (items.isEmpty()) return true
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(globalDeadlineMs.coerceAtLeast(100L))
        // A single native teardown can also stall. Keep it off the caller's thread.
        val latch = CountDownLatch(items.size)
        for ((idx, item) in items.withIndex()) {
            Thread(
                {
                    try {
                        val remMs = TimeUnit.NANOSECONDS.toMillis((deadlineNanos - System.nanoTime()).coerceAtLeast(0L))
                        releaseAction(item, remMs.coerceAtLeast(100L))
                    } finally {
                        latch.countDown()
                    }
                },
                "$threadNamePrefix-$idx",
            ).apply {
                isDaemon = true
                start()
            }
        }
        val waitMs = TimeUnit.NANOSECONDS.toMillis((deadlineNanos - System.nanoTime()).coerceAtLeast(0L))
        return try {
            latch.await(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }
}

/**
 * URL allowlist, native scheme DNS-pinning/SSRF validation, FFmpeg `protocol_whitelist` &
 * `enable_drefs=0` hardening, TLS CA provisioning rules, ClearKey DRM planning, Plex direct/SMB
 * routing, and error attribution for [LibMpvPlaybackEngine].
 */
internal object MpvSlotSecurity {
    const val PLEX_SMB_FALLBACK_URL_HEADER = "X-Dialbird-Smb-Fallback-Url"
    private const val PLEX_SMB_SCHEME = "plexsmb"

    private val SMB_FORBIDDEN_CHARS = Regex("""[*?"<>|:\u0000-\u001F]""")
    private val DRIVE_LETTER_PREFIX = Regex("""^[A-Za-z]:.*""")
    private val SCHEME_PREFIX_RE = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
    private val WINDOWS_LOCAL_PATH_RE = Regex("""^[A-Za-z]:[\\/].*""")
    private val HEX_128_BIT_KEY_RE = Regex("^[0-9a-fA-F]{32}$")

    val RUNTIME_NETWORK_OPTION_KEYS = listOf(
        "user-agent",
        "referrer",
        "http-header-fields",
        "stream-lavf-o",
        "tls-verify",
        "tls-ca-file",
        "load-unsafe-playlists",
        "ordered-chapters",
    )

    val ALLOWED_REMOTE_PLAYBACK_SCHEMES: Set<String> = setOf(
        "http",
        "https",
        "smb",
        "plexsmb",
        "udp",
        "rtp",
        "rtsp",
        "rtsps",
        "rtmp",
        "rtmps",
        "srt",
    )

    val ALLOWED_PLAYBACK_SCHEMES: Set<String> = ALLOWED_REMOTE_PLAYBACK_SCHEMES + "file"

    internal val NATIVE_NETWORK_SCHEMES = ALLOWED_REMOTE_PLAYBACK_SCHEMES - setOf("http", "https", "smb", "plexsmb")
    internal val NATIVE_NON_TLS_PINNABLE_SCHEMES = setOf("rtsp", "rtmp", "srt", "udp", "rtp")
    internal val NATIVE_TLS_SCHEMES = setOf("rtsps", "rtmps")
    internal val NATIVE_REDIRECT_CAPABLE_SCHEMES = setOf("rtsp", "rtsps", "rtmp", "rtmps")
    private val MULTICAST_CAPABLE_SCHEMES = setOf("udp", "rtp")

    internal data class NativeNetworkResolution(
        val pinnedUrl: String,
        val scheme: String,
        val isTls: Boolean,
        val resolvedIpLiteral: String?,
    )

    /**
     * Resolves DNS once for non-HTTP native network schemes (`rtsp`, `rtsps`, `rtmp`, `rtmps`,
     * `srt`, `udp`, `rtp`), failing closed on disallowed/special IPs OR mixed public+private DNS
     * answers. For non-TLS native schemes (`rtsp`, `rtmp`, `srt`, `udp`, `rtp`), pins the returned
     * URL's host to the validated literal IP (preserving userinfo, port, path, query, and fragment)
     * so `libmpv`/FFmpeg never performs a second DNS lookup (preventing DNS-rebinding TOCTOU).
     */
    fun resolveAndPinNativeNetworkTarget(
        rawUrl: String,
        allowPrivateLan: Boolean,
        dns: Dns = OriginBoundPlaybackProxy.guardedDns,
    ): NativeNetworkResolution? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' || it == '\\' }) return null
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = trimmed.substring(0, schemeSep).lowercase(Locale.ROOT)
        if (scheme !in NATIVE_NETWORK_SCHEMES) return null
        val afterScheme = trimmed.substring(schemeSep + 3)
        val tailStart = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val rawAuthority = if (tailStart >= 0) afterScheme.substring(0, tailStart) else afterScheme
        val tail = if (tailStart >= 0) afterScheme.substring(tailStart) else ""

        val atIdx = rawAuthority.lastIndexOf('@')
        val userInfoPrefix = if (atIdx >= 0) rawAuthority.substring(0, atIdx + 1) else ""
        val hostPort = if (atIdx >= 0) rawAuthority.substring(atIdx + 1) else rawAuthority
        val host: String
        val portText: String
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close <= 1) return null
            host = hostPort.substring(1, close)
            val rest = hostPort.substring(close + 1)
            if (rest.isNotEmpty() && !rest.startsWith(":")) return null
            portText = rest.removePrefix(":")
        } else {
            if (hostPort.count { it == ':' } > 1) return null
            host = hostPort.substringBefore(':')
            portText = hostPort.substringAfter(':', "")
        }
        if (host.isBlank()) return null
        if (portText.isNotEmpty() && (portText.length > 5 || !portText.all { it in '0'..'9' } || portText.toInt() !in 1..65535)) {
            return null
        }

        val isTls = scheme in NATIVE_TLS_SCHEMES
        val portSuffix = if (portText.isNotEmpty()) ":$portText" else ""

        // Multicast udp/rtp literal addresses follow multicast scope rules and never resolve DNS.
        if (scheme in MULTICAST_CAPABLE_SCHEMES) {
            val literalBytes = DialbirdIpUtils.parseIpLiteralBytes(host)
            val literal = literalBytes?.let { bytes -> runCatching { InetAddress.getByAddress(bytes) }.getOrNull() }
            if (literal?.isMulticastAddress == true) {
                if (!DialbirdIpUtils.isMulticastScopeAllowed(classifyMulticastScope(literal.address), allowPrivateLan)) {
                    return null
                }
                val ipLiteral = formatIpBytesLiteral(literal.address) ?: return null
                return NativeNetworkResolution(
                    pinnedUrl = "$scheme://$userInfoPrefix$ipLiteral$portSuffix$tail",
                    scheme = scheme,
                    isTls = false,
                    resolvedIpLiteral = ipLiteral,
                )
            }
        }

        val bracketedHost = if (':' in host) "[$host]" else host
        val endpoint = "http://$bracketedHost$portSuffix/".toParsedHttpUrlOrNull() ?: return null
        if (!OriginBoundPlaybackProxy.isAllowedTargetUrl(endpoint.toString(), allowPrivateLan, allowLoopback = false)) {
            return null
        }

        // Handle literal IPs directly (canonicalizing flexible IPv4 / IPv6 literals) or resolve DNS once.
        val literalIpBytes = DialbirdIpUtils.parseFlexibleIpv4Literal(host)
            ?: if (':' in host) DialbirdIpUtils.parseIpv6Literal(host) else null
        val resolvedAddresses: List<InetAddress> = if (literalIpBytes != null) {
            val addr = runCatching { InetAddress.getByAddress(literalIpBytes) }.getOrNull() ?: return null
            listOf(addr)
        } else {
            runCatching { dns.lookup(endpoint.host) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        }

        // Fail closed on disallowed/special IPs or mixed public+private DNS answers (DNS rebinding guard).
        if (!OriginBoundPlaybackProxy.isResolvedZoneAllowed(resolvedAddresses, allowPrivateLan)) {
            return null
        }
        val hasPrivate = resolvedAddresses.any { StreamUrlResolver.isPrivateLanAddress(it) }
        val hasPublic = resolvedAddresses.any {
            !StreamUrlResolver.isPrivateLanAddress(it) && !StreamUrlResolver.isBlockedSpecialAddress(it)
        }
        if (hasPrivate && hasPublic) {
            return null
        }

        val chosen = resolvedAddresses.firstOrNull { it is Inet4Address } ?: resolvedAddresses.first()
        val chosenIpLiteral = formatIpBytesLiteral(chosen.address) ?: return null
        val pinnedUrl = if (scheme in NATIVE_NON_TLS_PINNABLE_SCHEMES) {
            "$scheme://$userInfoPrefix$chosenIpLiteral$portSuffix$tail"
        } else {
            // Preserve hostname for rtsps:// / rtmps:// so TLS SNI and certificate hostname verification stay intact.
            trimmed
        }
        return NativeNetworkResolution(
            pinnedUrl = pinnedUrl,
            scheme = scheme,
            isTls = isTls,
            resolvedIpLiteral = chosenIpLiteral,
        )
    }

    fun isAllowedNativeNetworkTarget(
        rawUrl: String,
        allowPrivateLan: Boolean,
        dns: Dns = OriginBoundPlaybackProxy.guardedDns,
    ): Boolean = resolveAndPinNativeNetworkTarget(rawUrl, allowPrivateLan, dns) != null

    fun classifyMulticastScope(address: ByteArray): MulticastScope =
        DialbirdIpUtils.classifyMulticastScope(address)

    /**
     * Determines whether `libmpv` itself performs TLS and therefore needs `tls-ca-file` exported:
     * - `rtsps://` and `rtmps://` ALWAYS connect directly via `libmpv`/FFmpeg TLS -> `true`.
     * - `https://` is proxied via `OriginBoundPlaybackProxy` (OkHttp handles TLS) -> `false` when proxied,
     *   `true` only if ever loaded directly without the HTTP proxy.
     */
    fun requiresMpvTlsCaBundle(loadTargetUrl: String, usingHttpProxy: Boolean): Boolean {
        val scheme = SCHEME_PREFIX_RE.find(loadTargetUrl.trim())?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            ?: return false
        return when (scheme) {
            "rtsps", "rtmps" -> true
            "https" -> !usingHttpProxy
            else -> false
        }
    }

    /**
     * Builds startup security-hardening `libmpv` options, always enforcing `tls-verify=yes`,
     * `load-unsafe-playlists=no`, `ordered-chapters=no` (disabling external Matroska segment
     * linking), `input-default-bindings=no`, `ytdl=no`, and fail-closed FFmpeg `protocol_whitelist`.
     */
    fun buildMpvSecurityOptions(caBundleFile: File? = null): Map<String, String> {
        val opts = LinkedHashMap<String, String>(8)
        opts["tls-verify"] = "yes"
        opts["load-unsafe-playlists"] = "no"
        opts["ordered-chapters"] = "no"
        opts["input-default-bindings"] = "no"
        opts["ytdl"] = "no"
        val defaultWhitelist = protocolWhitelistLavfOption(PROXIED_HTTP_PROTOCOLS)
        opts["stream-lavf-o"] = defaultWhitelist
        opts["demuxer-lavf-o"] = defaultWhitelist
        if (caBundleFile != null) {
            opts["tls-ca-file"] = caBundleFile.absolutePath
        }
        return opts
    }

    private val PROXIED_HTTP_PROTOCOLS = listOf("http", "tcp", "crypto", "data")
    private val LOCAL_FILE_PROTOCOLS = listOf("file", "crypto", "data")
    private val LOCAL_ONLY_PROTOCOLS = setOf("file", "concat", "concatf", "subfile", "pipe", "fd")

    private val NATIVE_SCHEME_PROTOCOLS: Map<String, List<String>> = mapOf(
        "udp" to listOf("udp"),
        "rtp" to listOf("rtp", "udp"),
        "rtsp" to listOf("rtsp", "rtp", "udp", "tcp"),
        "rtsps" to listOf("rtsps", "rtsp", "rtp", "srtp", "udp", "tcp", "tls"),
        "rtmp" to listOf("rtmp", "tcp"),
        "rtmps" to listOf("rtmps", "rtmp", "tls", "tcp"),
        "srt" to listOf("srt"),
        "smb" to listOf("smb"),
    )

    fun ffmpegProtocolWhitelist(loadUrl: String, isVerifiedLocalFile: Boolean): List<String> {
        if (isVerifiedLocalFile) return LOCAL_FILE_PROTOCOLS
        val scheme = SCHEME_PREFIX_RE.find(loadUrl.trim())?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        return when (scheme) {
            "http" -> PROXIED_HTTP_PROTOCOLS
            "https" -> listOf("https", "tls") + PROXIED_HTTP_PROTOCOLS
            null -> emptyList()
            else -> NATIVE_SCHEME_PROTOCOLS[scheme] ?: listOf(scheme).filter { it !in LOCAL_ONLY_PROTOCOLS }
        }
    }

    fun ffmpegStreamProtocolWhitelist(demuxerWhitelist: List<String>): List<String> =
        (demuxerWhitelist + listOf("http", "tcp")).distinct()

    fun protocolWhitelistLavfOption(protocols: List<String>): String =
        "protocol_whitelist=[${protocols.joinToString(",")}]"

    fun joinLavfOptions(vararg parts: String): String =
        parts.filter { it.isNotBlank() }.joinToString(",")

    /**
     * Builds per-open `demuxer-lavf-o`: always pairs the target `protocol_whitelist` with
     * `enable_drefs=0` (preventing MOV/MP4 external data references from bypassing
     * [OriginBoundPlaybackProxy]), disables FFmpeg redirects on native redirect-capable schemes,
     * and appends any static ClearKey CENC options.
     */
    fun buildRuntimeDemuxerLavfOptions(
        effectiveLoadUrl: String,
        isVerifiedLocalFile: Boolean,
        drmDemuxerLavfOpts: String = "",
    ): String {
        val whitelist = ffmpegProtocolWhitelist(effectiveLoadUrl, isVerifiedLocalFile)
        val scheme = if (isVerifiedLocalFile) null else {
            SCHEME_PREFIX_RE.find(effectiveLoadUrl.trim())?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        }
        val redirectGuard = if (scheme in NATIVE_REDIRECT_CAPABLE_SCHEMES) "follow_redirects=0" else ""
        return joinLavfOptions(
            protocolWhitelistLavfOption(whitelist),
            "enable_drefs=0",
            redirectGuard,
            drmDemuxerLavfOpts,
        )
    }

    /**
     * Builds per-open `stream-lavf-o`: stream-level `protocol_whitelist` plus `follow_redirects=0`
     * on native redirect-capable schemes.
     */
    fun buildRuntimeStreamLavfOptions(
        effectiveLoadUrl: String,
        isVerifiedLocalFile: Boolean,
    ): String {
        val demuxerWhitelist = ffmpegProtocolWhitelist(effectiveLoadUrl, isVerifiedLocalFile)
        val streamWhitelist = ffmpegStreamProtocolWhitelist(demuxerWhitelist)
        val scheme = if (isVerifiedLocalFile) null else {
            SCHEME_PREFIX_RE.find(effectiveLoadUrl.trim())?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        }
        val redirectGuard = if (scheme in NATIVE_REDIRECT_CAPABLE_SCHEMES) "follow_redirects=0" else ""
        return joinLavfOptions(
            protocolWhitelistLavfOption(streamWhitelist),
            redirectGuard,
        )
    }

    fun extractSmbAuthorityHost(authority: String): String? {
        val trimmed = authority.trim()
        if (trimmed.isEmpty() || '@' in trimmed) return null
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            if (close <= 1) return null
            return trimmed.substring(1, close).trim().takeIf { it.isNotEmpty() }
        }
        val colon = trimmed.indexOf(':')
        return (if (colon >= 0) trimmed.substring(0, colon) else trimmed).trim().takeIf { it.isNotEmpty() }
    }

    fun parseUncHostAndShare(uncPath: String): Pair<String, String>? {
        if (!uncPath.startsWith("\\\\")) return null
        val body = uncPath.substring(2)
        if (body.isEmpty() || '@' in body) return null
        val parts = body.split('\\', '/')
        if (parts.size < 3) return null
        val host = parts[0].trim()
        val share = parts[1].trim()
        if (host.isEmpty() || share.isEmpty()) return null
        if (parts.drop(2).all { it.isBlank() }) return null
        if (parts.any { it == ".." }) return null
        return host to share
    }

    fun isAllowedPlaybackUrl(
        rawUrl: String?,
        isVerifiedLocalFile: Boolean = false,
    ): Boolean {
        val trimmed = rawUrl?.trim() ?: return false
        if (trimmed.isEmpty()) return false
        if (trimmed.any { it.code < 0x20 || it == '\u007F' }) return false
        if (trimmed.startsWith("\\\\")) {
            if (!isVerifiedLocalFile) return false
            val (host, share) = parseUncHostAndShare(trimmed) ?: return false
            if (SmbRecordingStorage.sanitizeShareName(share) == null) return false
            return SmbRecordingStorage.isAllowedLanSmbHost(host)
        }
        if (WINDOWS_LOCAL_PATH_RE.matches(trimmed) || trimmed.startsWith("/")) {
            return isVerifiedLocalFile
        }
        val match = SCHEME_PREFIX_RE.find(trimmed) ?: return false
        val scheme = match.groupValues[1].lowercase(Locale.ROOT)
        if (scheme == "file") {
            return isVerifiedLocalFile
        }
        return trimmed.startsWith("$scheme://", ignoreCase = true) && scheme in ALLOWED_REMOTE_PLAYBACK_SCHEMES
    }

    fun isVerifiedLocalFile(
        rawUrl: String,
        allowedRoots: List<File>,
        isConfiguredLanSmbHost: (String) -> Boolean,
    ): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) return false
        if (trimmed.startsWith("\\\\")) {
            val (host, share) = parseUncHostAndShare(trimmed) ?: return false
            if (SmbRecordingStorage.sanitizeShareName(share) == null) return false
            if (!SmbRecordingStorage.isAllowedLanSmbHost(host)) return false
            return isConfiguredLanSmbHost(host)
        }
        val file = when {
            trimmed.startsWith("file:", ignoreCase = true) -> {
                val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
                if (!uri.scheme.equals("file", ignoreCase = true) ||
                    uri.rawQuery != null ||
                    uri.rawFragment != null ||
                    !uri.isAbsolute ||
                    uri.isOpaque
                ) {
                    return false
                }
                val auth = uri.authority
                if (!auth.isNullOrEmpty() && !auth.equals("localhost", ignoreCase = true)) {
                    return false
                }
                val normalizedUri = if (auth.isNullOrEmpty()) uri else URI("file", null, uri.path, null)
                val parsedPath = normalizedUri.path?.takeIf { it.isNotBlank() } ?: return false
                runCatching { File(normalizedUri) }.getOrElse { File(parsedPath) }
            }
            WINDOWS_LOCAL_PATH_RE.matches(trimmed) || trimmed.startsWith("/") -> File(trimmed)
            else -> return false
        }
        val targetCanon = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val targetPath = targetCanon.path
        return allowedRoots.any { root ->
            val rootCanon = runCatching { root.canonicalFile }.getOrNull() ?: return@any false
            val rootPrefix = rootCanon.path.trimEnd(File.separatorChar) + File.separatorChar
            targetPath == rootCanon.path || targetPath.startsWith(rootPrefix)
        }
    }

    /**
     * RC-01: Resolves a verified local `file:` URI (already accepted by [isVerifiedLocalFile]) to its
     * native OS filesystem path before passing to libmpv so spaces, `%`, `#`, `?`, and Unicode work
     * identically on Windows and Linux without relying on mpv's own URI unescaping.
     */
    fun resolveVerifiedLocalFilePath(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
        if (WINDOWS_LOCAL_PATH_RE.matches(trimmed) || trimmed.startsWith("/")) return trimmed
        if (!trimmed.startsWith("file:", ignoreCase = true)) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("file", ignoreCase = true) ||
            uri.rawQuery != null ||
            uri.rawFragment != null ||
            !uri.isAbsolute ||
            uri.isOpaque
        ) {
            return null
        }
        val auth = uri.authority
        if (!auth.isNullOrEmpty() && !auth.equals("localhost", ignoreCase = true)) return null
        val normalizedUri = if (auth.isNullOrEmpty()) uri else URI("file", null, uri.path, null)
        val parsedPath = normalizedUri.path?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { File(normalizedUri) }.getOrElse { File(parsedPath) }.path
    }

    fun isConfiguredLanSmbHost(
        host: String,
        plexConfig: PlexConfig?,
        fallbackSmbDvrConfig: SmbDvrConfig?,
    ): Boolean {
        val normalizedHost = StreamUrlResolver.normalizeHost(host)
        if (normalizedHost.isEmpty()) return false
        val configuredHosts = buildList {
            fallbackSmbDvrConfig?.takeIf { it.isConfigured }?.host?.let(::add)
            plexConfig?.smbHostOverride?.let(::add)
            for (rawUrl in plexConfig?.lanBaseUrls.orEmpty()) {
                val parsedHost = rawUrl.trim().toParsedHttpUrlOrNull()?.host ?: continue
                val plexDirectIp = LanHostAddressPolicy.parsePlexDirectIpBytes(parsedHost)
                if (plexDirectIp != null && plexDirectIp.size == 4) {
                    add(plexDirectIp.joinToString(".") { (it.toInt() and 0xFF).toString() })
                } else {
                    add(parsedHost)
                }
            }
        }
        return configuredHosts.any { candidate ->
            StreamUrlResolver.normalizeHost(candidate) == normalizedHost
        }
    }

    fun resolveDesktopDrmPlan(drm: DrmPlaybackConfig?): LibMpvPlaybackEngine.Companion.DesktopDrmPlan {
        if (drm == null || drm.scheme == DrmScheme.NONE) return LibMpvPlaybackEngine.Companion.DesktopDrmPlan.None
        return when (drm.scheme) {
            DrmScheme.NONE -> LibMpvPlaybackEngine.Companion.DesktopDrmPlan.None
            DrmScheme.WIDEVINE -> LibMpvPlaybackEngine.Companion.DesktopDrmPlan.Unsupported("Widevine")
            DrmScheme.CLEARKEY -> {
                if (drm.clearKeyPairs.isEmpty()) {
                    LibMpvPlaybackEngine.Companion.DesktopDrmPlan.Unsupported("ClearKey license server")
                } else {
                    val keys = drm.clearKeyPairs.entries.map { (kid, key) ->
                        normalizeClearKeyHex(kid) to normalizeClearKeyHex(key)
                    }
                    if (keys.any { it.first == null || it.second == null }) {
                        LibMpvPlaybackEngine.Companion.DesktopDrmPlan.Unsupported("invalid ClearKey key material")
                    } else {
                        LibMpvPlaybackEngine.Companion.DesktopDrmPlan.ClearKey(
                            buildClearKeyDemuxerLavfOptions(keys.map { it.first!! to it.second!! }),
                        )
                    }
                }
            }
        }
    }

    /**
     * D-26: Safe W3C ClearKey JSON license-URL fetch over the origin-fenced Desktop OkHttp client.
     * Note: Widevine CDM is proprietary and unsupported inside LGPL libmpv/FFmpeg.
     * Caller must supply [kidHexList] extracted from manifest/init segment when required by server;
     * response body is capped at 64 KiB, redirects are blocked, and errors never echo key material.
     */
    fun fetchRemoteClearKeyPairs(
        licenseUrl: String,
        headers: Map<String, String> = emptyMap(),
        kidHexList: List<String> = emptyList(),
        allowPrivateLan: Boolean = false,
    ): Map<String, String>? {
        val parsed = licenseUrl.trim().toParsedHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") return null
        val isLan = com.dialbird.app.data.config.UrlSecurityPolicy.isPrivateLanHostString(parsed.host)
        if (isLan && !allowPrivateLan) return null
        if (scheme == "http" && (!isLan || StreamUrlResolver.isStrictHttpsCredentialsEnabled())) return null
        val encodedKids = kidHexList.mapNotNull { normalizeClearKeyHex(it) }.map { hex ->
            val bytes = ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
        val payload = if (encodedKids.isEmpty()) {
            """{"kids":[],"type":"temporary"}"""
        } else {
            val kidsJson = encodedKids.joinToString(",") { "\"$it\"" }
            """{"kids":[$kidsJson],"type":"temporary"}"""
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val reqBuilder = okhttp3.Request.Builder()
            .url(licenseUrl.trim())
            .post(payload.toRequestBody(mediaType))
            .tag(
                com.dialbird.app.data.ingest.IptvHttpClient.OriginZonePolicy::class.java,
                com.dialbird.app.data.ingest.IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = allowPrivateLan,
                    rootOriginHost = StreamUrlResolver.normalizeHost(parsed.host),
                ),
            )
            .tag(
                ProxySsrfPolicy.PinnedOriginPolicy::class.java,
                ProxySsrfPolicy.PinnedOriginPolicy(
                    allowPrivateLan = allowPrivateLan,
                    pinnedPrivateIps = emptySet(),
                ),
            )
        for ((k, v) in headers) {
            if (k.isNotBlank() && '\r' !in k && '\n' !in k && '\r' !in v && '\n' !in v) {
                reqBuilder.header(k.trim(), v.trim())
            }
        }
        val client = ProxyTrustStore.defaultClient().newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(5L, TimeUnit.SECONDS)
            .readTimeout(10L, TimeUnit.SECONDS)
            .build()
        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body
                val src = body.source()
                if (src.request(64L * 1024L + 1L)) return@use null
                val text = src.readUtf8()
                com.dialbird.app.data.config.DrmConfigResolver.parseClearKeyMap(text)
                    .takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }

    fun buildClearKeyDemuxerLavfOptions(kidKeyHexPairs: List<Pair<String, String>>): String {
        require(kidKeyHexPairs.isNotEmpty())
        val firstKey = kidKeyHexPairs.first().second
        val opts = mutableListOf("decryption_key=$firstKey", "cenc_decryption_key=$firstKey")
        if (kidKeyHexPairs.size > 1) {
            opts += "decryption_keys=" + kidKeyHexPairs.joinToString(":") { (kid, key) -> "$kid=$key" }
        }
        return opts.joinToString(",")
    }

    fun normalizeClearKeyHex(raw: String): String? {
        val trimmed = raw.trim()
        val dehyphenated = trimmed.replace("-", "")
        if (HEX_128_BIT_KEY_RE.matches(dehyphenated)) return dehyphenated.lowercase(Locale.ROOT)
        val b64 = trimmed.replace('-', '+').replace('_', '/').trimEnd('=')
        if (b64.isEmpty() || b64.length > 24) return null
        val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
        val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
        if (bytes.size != 16) return null
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun isEngineLibraryLoadFailure(t: Throwable): Boolean =
        generateSequence(t) { it.cause }.take(8).any { it is LinkageError }

    fun describeEngineInitFailure(t: Throwable, loadDiagnostic: String?): String {
        val detail = if (t is LinkageError && !loadDiagnostic.isNullOrBlank()) {
            loadDiagnostic
        } else {
            t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
        return "Video engine (libmpv) failed to start: $detail"
    }

    fun applyCacheBufferingChange(st: PlayerSlotState, buffering: Boolean, isEdge: Boolean): PlayerSlotState {
        val updated = st.copy(
            isBuffering = buffering,
            isPlaying = st.playWhenReady && !buffering && st.hasMediaItem,
        )
        if (!isEdge || !isCacheBufferingDispatchable(st)) return updated
        val status = when {
            buffering -> SlotPlaybackStatus.BUFFERING
            st.hasMediaItem -> SlotPlaybackStatus.READY
            else -> st.status
        }
        return updated.copy(status = status)
    }

    fun isCacheBufferingDispatchable(st: PlayerSlotState): Boolean =
        !st.isConnecting && (st.status == SlotPlaybackStatus.BUFFERING || st.status == SlotPlaybackStatus.READY)

    fun buildDesktopCacheOptions(
        config: PlayerEngineConfig,
        isLive: Boolean,
        bypassVodDiskCache: Boolean,
    ): Map<String, String> {
        val timeshiftActive = isLive && config.liveTimeshiftSec > 0
        val vodBoundedRamCache = !isLive && !bypassVodDiskCache
        val opts = LinkedHashMap<String, String>(8)
        opts["cache"] = "yes"
        // M201/M202: Never use mpv's unbounded append-only on-disk cache (which copies whole multi-GB
        // recordings/replays to temp disk and writes 3.6+ GB/hr during live timeshift). Use bounded RAM buffers.
        opts["cache-on-disk"] = "no"
        if (timeshiftActive) {
            val timeshiftSecs = config.liveTimeshiftSec.coerceAtLeast(30)
            opts["demuxer-max-bytes"] = "134217728"
            opts["demuxer-max-back-bytes"] = if (timeshiftSecs >= 120) "201326592" else "67108864"
            opts["cache-secs"] = timeshiftSecs.toString()
            opts["demuxer-readahead-secs"] = "30"
        } else if (vodBoundedRamCache) {
            opts["demuxer-max-bytes"] = "134217728"
            opts["demuxer-max-back-bytes"] = "67108864"
            opts["cache-secs"] = "30"
            opts["demuxer-readahead-secs"] = "30"
        } else {
            opts["demuxer-max-bytes"] = config.liveBufferProfile.targetBytes.toString()
            val backBytes = (config.liveBackBufferMs.coerceAtLeast(0) * 1024L).coerceAtMost(64L * 1024L * 1024L)
            opts["demuxer-max-back-bytes"] = backBytes.toString()
            // A reused mpv handle retains the previous VOD or timeshift duration until explicitly reset.
            val liveSeconds = (config.liveBufferProfile.maxMs / 1000).coerceAtLeast(4).toString()
            opts["cache-secs"] = liveSeconds
            opts["demuxer-readahead-secs"] = liveSeconds
        }
        return opts
    }

    fun rewritePlexDirectForMpv(url: String): Pair<String, String?> {
        val trimmed = url.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return url to null
        val scheme = trimmed.substring(0, schemeSep)
        if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
            return url to null
        }
        val afterScheme = trimmed.substring(schemeSep + 3)
        val pathIdx = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (pathIdx >= 0) afterScheme.substring(0, pathIdx) else afterScheme
        val tail = if (pathIdx >= 0) afterScheme.substring(pathIdx) else ""
        if (authority.isEmpty() || '@' in authority) return url to null

        val host: String
        val portSuffix: String
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 1) return url to null
            host = authority.substring(1, close)
            portSuffix = authority.substring(close + 1)
        } else {
            val colon = authority.lastIndexOf(':')
            if (colon > 0 && authority.indexOf(':') == colon) {
                host = authority.substring(0, colon)
                portSuffix = authority.substring(colon)
            } else {
                host = authority
                portSuffix = ""
            }
        }

        val ipBytes = LanHostAddressPolicy.parsePlexDirectIpBytes(host) ?: return url to null
        val ipLiteral = formatIpBytesLiteral(ipBytes) ?: return url to null
        val rewritten = "$scheme://$ipLiteral$portSuffix$tail"
        val verifyHost = if (scheme.equals("https", ignoreCase = true)) host else null
        return rewritten to verifyHost
    }

    internal fun formatIpBytesLiteral(bytes: ByteArray): String? = when (bytes.size) {
        4 -> "${bytes[0].toInt() and 0xFF}.${bytes[1].toInt() and 0xFF}.${bytes[2].toInt() and 0xFF}.${bytes[3].toInt() and 0xFF}"
        16 -> {
            val groups = (0 until 16 step 2).joinToString(":") { idx ->
                val v = ((bytes[idx].toInt() and 0xFF) shl 8) or (bytes[idx + 1].toInt() and 0xFF)
                v.toString(16)
            }
            "[$groups]"
        }
        else -> null
    }

    fun isPlexSmbUri(uriString: String?): Boolean =
        uriString != null && uriString.trimStart().startsWith("$PLEX_SMB_SCHEME://", ignoreCase = true)

    internal data class ResolvedPlexSmbTarget(
        val host: String,
        val share: String,
        val relativePathWindows: String,
        val fileName: String,
        val uncPath: String,
        val smbConfig: SmbDvrConfig,
    )

    internal sealed class PlexSmbPlaybackRoute {
        data class WindowsUnc(val uncPath: String) : PlexSmbPlaybackRoute()
        data class LoopbackSmbProxy(val target: ResolvedPlexSmbTarget) : PlexSmbPlaybackRoute()
    }

    /**
     * Routes `plexsmb://` targets by desktop OS:
     * - Windows: native UNC (`\\host\share\relative\path`)
     * - Linux & macOS: [LocalhostSmbRangeProxy] backed by [SmbRecordingStorage.openReadSession]
     */
    internal fun routePlexSmbForOs(
        plexSmbUrl: String,
        plexConfig: PlexConfig?,
        fallbackSmbDvrConfig: SmbDvrConfig? = null,
        os: DesktopOs,
    ): PlexSmbPlaybackRoute? {
        val parsed = parsePlexSmbTarget(plexSmbUrl, plexConfig, fallbackSmbDvrConfig) ?: return null
        return when (os) {
            DesktopOs.WINDOWS -> PlexSmbPlaybackRoute.WindowsUnc(parsed.uncPath)
            DesktopOs.LINUX, DesktopOs.MACOS -> PlexSmbPlaybackRoute.LoopbackSmbProxy(parsed)
        }
    }

    internal fun parsePlexSmbTarget(
        plexSmbUrl: String,
        plexConfig: PlexConfig?,
        fallbackSmbDvrConfig: SmbDvrConfig? = null,
    ): ResolvedPlexSmbTarget? {
        if (plexSmbUrl.any { it.code < 0x20 || it == '\u007F' }) return null
        val trimmed = plexSmbUrl.trim()
        if (!trimmed.startsWith("$PLEX_SMB_SCHEME://", ignoreCase = true)) return null
        val afterScheme = trimmed.substring(PLEX_SMB_SCHEME.length + 3)
            .substringBefore('?')
            .substringBefore('#')
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx <= 0) return null
        val rawShare = afterScheme.substring(0, slashIdx)
        val rawPath = afterScheme.substring(slashIdx + 1)
        if (rawShare.isEmpty() || rawPath.isEmpty()) return null
        if ('\\' in rawShare || '@' in rawShare) return null

        val decodedShare = decodePercentUtf8(rawShare) ?: return null
        val cleanShare = sanitizeSmbShare(decodedShare) ?: return null

        val rawSegments = rawPath.split('/')
        val cleanSegments = ArrayList<String>(rawSegments.size)
        for (rawSeg in rawSegments) {
            if (rawSeg.isEmpty()) continue
            val decoded = decodePercentUtf8(rawSeg) ?: return null
            if ('\\' in decoded || '/' in decoded) return null
            if (decoded.any { it.code < 0x20 || it == '\u007F' }) return null
            val seg = decoded.trim()
            if (seg.isEmpty() || seg == "." || seg == "..") return null
            if (DRIVE_LETTER_PREFIX.matches(seg)) return null
            if (seg.length > 255 || SMB_FORBIDDEN_CHARS.containsMatchIn(seg)) return null
            cleanSegments.add(seg)
        }
        if (cleanSegments.isEmpty()) return null

        val host = resolveSmbLanHost(plexConfig, fallbackSmbDvrConfig) ?: return null
        val relWin = cleanSegments.joinToString("\\")
        val unc = "\\\\$host\\$cleanShare\\$relWin"
        val usePlexCreds = !plexConfig?.smbUsername.isNullOrBlank()
        val sameFallbackHost = fallbackSmbDvrConfig?.host?.trim()?.let {
            StreamUrlResolver.normalizeHost(it) == StreamUrlResolver.normalizeHost(host)
        } == true
        val useFallbackCreds = !usePlexCreds && sameFallbackHost && !fallbackSmbDvrConfig?.username.isNullOrBlank()
        val smbConfig = SmbDvrConfig(
            enabled = true,
            host = host,
            share = cleanShare,
            subdir = "",
            username = when {
                usePlexCreds -> plexConfig?.smbUsername.orEmpty()
                useFallbackCreds -> fallbackSmbDvrConfig?.username.orEmpty()
                else -> ""
            },
            password = when {
                usePlexCreds -> plexConfig?.smbPassword.orEmpty()
                useFallbackCreds -> fallbackSmbDvrConfig?.password.orEmpty()
                else -> ""
            },
            domain = when {
                usePlexCreds -> plexConfig?.smbDomain.orEmpty()
                useFallbackCreds -> fallbackSmbDvrConfig?.domain.orEmpty()
                else -> ""
            },
            allowUnencryptedSmb2Fallback = plexConfig?.smbAllowUnencryptedSmb2Fallback
                ?: fallbackSmbDvrConfig?.allowUnencryptedSmb2Fallback
                ?: false,
        )
        return ResolvedPlexSmbTarget(
            host = host,
            share = cleanShare,
            relativePathWindows = relWin,
            fileName = cleanSegments.last(),
            uncPath = unc,
            smbConfig = smbConfig,
        )
    }

    fun resolvePlexSmbToUnc(
        plexSmbUrl: String,
        plexConfig: PlexConfig?,
        fallbackSmbDvrConfig: SmbDvrConfig? = null,
    ): String? = parsePlexSmbTarget(plexSmbUrl, plexConfig, fallbackSmbDvrConfig)?.uncPath

    private fun resolveSmbLanHost(
        plexConfig: PlexConfig?,
        fallbackSmbDvrConfig: SmbDvrConfig?,
    ): String? {
        val candidates = ArrayList<String>(4)
        plexConfig?.smbHostOverride?.trim()?.takeIf { it.isNotEmpty() }?.let(candidates::add)
        for (rawUrl in plexConfig?.lanBaseUrls.orEmpty()) {
            val parsedHost = rawUrl.trim().toParsedHttpUrlOrNull()?.host.orEmpty()
            if (parsedHost.isEmpty()) continue
            val plexDirectIp = LanHostAddressPolicy.parsePlexDirectIpBytes(parsedHost)
            val extracted = if (plexDirectIp != null && plexDirectIp.size == 4) {
                plexDirectIp.joinToString(".") { (it.toInt() and 0xFF).toString() }
            } else {
                parsedHost
            }
            if (extracted.isNotEmpty()) candidates.add(extracted)
        }
        fallbackSmbDvrConfig?.host?.trim()?.takeIf { it.isNotEmpty() }?.let(candidates::add)

        for (raw in candidates) {
            val clean = raw.trim().trimEnd('.')
            if (clean.isEmpty() || ':' in clean || '/' in clean || '\\' in clean || '@' in clean) continue
            if (clean.any { it.isWhitespace() || it.code < 0x20 || it == '\u007F' }) continue
            if (LanHostAddressPolicy.isAllowedLanHostString(clean)) {
                return clean
            }
        }
        return null
    }

    private fun sanitizeSmbShare(raw: String): String? {
        if (raw.any { it.code < 0x20 || it == '\u007F' }) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 80) return null
        if (trimmed == "." || trimmed == ".." || ".." in trimmed) return null
        if ('/' in trimmed || '\\' in trimmed) return null
        if (DRIVE_LETTER_PREFIX.matches(trimmed) || SMB_FORBIDDEN_CHARS.containsMatchIn(trimmed)) return null
        return SmbRecordingStorage.sanitizeShareName(trimmed)
    }

    private fun decodePercentUtf8(raw: String): String? {
        if ('%' !in raw) return raw
        val out = ArrayList<Byte>(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= raw.length) return null
                val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                out.add(((hi shl 4) or lo).toByte())
                i += 3
            } else {
                val utf8 = ch.toString().encodeToByteArray()
                for (b in utf8) out.add(b)
                i++
            }
        }
        return runCatching { out.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
    }

    fun extractSmbFallbackHeader(headers: Map<String, String>): String? =
        headers.entries.firstOrNull { it.key.equals(PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun stripSmbFallbackHeader(headers: Map<String, String>): Map<String, String> =
        if (headers.keys.any { it.equals(PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) }) {
            headers.filterKeys { !it.equals(PLEX_SMB_FALLBACK_URL_HEADER, ignoreCase = true) }
        } else {
            headers
        }
}

private val MPV_HTTP_STATUS_PATTERNS = listOf(
    Regex("""\bHTTP\s+error\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
    Regex("""\bServer\s+returned\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
    Regex("""\bHTTP/\d(?:\.\d)?\s+(\d{3})\b""", RegexOption.IGNORE_CASE),
    Regex("""\bhttp[_ ]?(?:status|code)\s*[:= ]\s*(\d{3})\b""", RegexOption.IGNORE_CASE),
)

/** Extracts an HTTP 4xx/5xx error code reported by libmpv/FFmpeg log messages. */
internal fun parseHttpStatusFromMpvLog(text: String): Int? {
    for (pattern in MPV_HTTP_STATUS_PATTERNS) {
        val code = pattern.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (code != null && code in 400..599) return code
    }
    return null
}

/** How an END_FILE playback error of a proxied load is reported to DialbirdStore. */
internal data class ProxiedPlaybackErrorAttribution(
    val errorCode: PlaybackErrorCode,
    val httpStatusCode: Int?,
    val retryAfterHeader: String?,
    val transportErrorMessage: String?,
    val isBlockedByNetworkPolicy: Boolean,
)

/**
 * Combines the HTTP status parsed from the mpv log with the origin-bound proxy's record of the session's last
 * failed response, so proxy-synthesised 403/502 answers are not classified as provider refusals/server errors
 * and an upstream Retry-After reaches the failover circuit breaker.
 */
internal fun attributeProxiedPlaybackError(
    logHttpCode: Int?,
    proxyFailure: OriginBoundPlaybackProxy.SessionFailure?,
): ProxiedPlaybackErrorAttribution {
    val plain = ProxiedPlaybackErrorAttribution(
        errorCode = PlaybackErrorCode.UNAVAILABLE,
        httpStatusCode = logHttpCode,
        retryAfterHeader = null,
        transportErrorMessage = null,
        isBlockedByNetworkPolicy = false,
    )
    if (proxyFailure == null) return plain
    if (logHttpCode != null && logHttpCode != proxyFailure.httpStatus) return plain
    return when (proxyFailure.proxyKind) {
        null -> plain.copy(httpStatusCode = proxyFailure.httpStatus, retryAfterHeader = proxyFailure.retryAfter)
        OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_HTTPS_DOWNGRADE -> plain.copy(
            errorCode = PlaybackErrorCode.TRANSPORT_BLOCKED,
            httpStatusCode = null,
            transportErrorMessage = "",
        )
        OriginBoundPlaybackProxy.ProxyFailureKind.BLOCKED_BY_POLICY -> plain.copy(
            errorCode = PlaybackErrorCode.TRANSPORT_BLOCKED,
            httpStatusCode = null,
            transportErrorMessage = "",
            isBlockedByNetworkPolicy = true,
        )
        OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_UNREACHABLE,
        OriginBoundPlaybackProxy.ProxyFailureKind.UPSTREAM_INVALID,
        -> plain.copy(httpStatusCode = null)
    }
}
