package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * D-13: desktop "Open in external player" hand-off.
 *
 * Launches a validated playback target in a configured or discovered mpv or VLC executable.
 * When an [OriginBoundPlaybackProxy] is supplied via [prepareLaunchCommand], HTTP(S) launches are routed
 * through a short-lived local proxy session so auth headers & credentials never leak into process `argv` or
 * across cross-origin 30x redirects, and DNS rebinding is blocked. Without a proxy, sensitive auth headers are
 * stripped before building the direct command. Callers must still pass the one-time [DisclosureGate].
 */
object DesktopExternalPlayer {

    enum class Kind { MPV, VLC }

    data class Player(val kind: Kind, val executable: File)

    enum class Block { INVALID_STREAM, INSECURE_CREDENTIALS, BLOCKED_DESTINATION }

    internal data class PreparedLaunch(
        val command: List<String>,
        val proxySessionUrl: String? = null,
        val unregisterProxySession: () -> Unit = {},
        /** M159: Cancels the fixed fallback expiry once `Process.onExit()` is registered. */
        val cancelExpiry: () -> Unit = {},
        /** M163: Used when a child exits within the fast-exit grace window (e.g., VLC/wrapper hand-off). */
        val activeCallCount: () -> Int = { 0 },
        val idleDurationMs: () -> Long? = { null },
        val onUnregistered: ((() -> Unit) -> Unit) = {},
    )

    /** Optional explicit player path (mpv or VLC executable) persisted in desktop prefs. */
    const val PREF_EXTERNAL_PLAYER_PATH = "desktop_external_player_path"

    /** Same override, for portable/scripted installs: `-Ddialbird.externalPlayer=` or `DIALBIRD_EXTERNAL_PLAYER`. */
    const val PROP_EXTERNAL_PLAYER = "dialbird.externalPlayer"
    const val ENV_EXTERNAL_PLAYER = "DIALBIRD_EXTERNAL_PLAYER"

    /** Default upper bound for short-lived external-player proxy sessions if child process exit isn't observed. */
    internal const val EXTERNAL_PROXY_SESSION_TTL_MS = 4L * 60L * 60_000L

    private val externalProxyTtlScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dialbird-ext-player-proxy-ttl").apply { isDaemon = true }
    }

    /**
     * Non-HTTP schemes the desktop engine plays (D-08) and that mpv/VLC open natively. Kept identical to the
     * engine's allow-list so the hand-off never forwards a transport the in-app player would refuse.
     */
    private val NATIVE_STREAM_SCHEMES: Set<String> =
        LibMpvPlaybackEngine.ALLOWED_REMOTE_PLAYBACK_SCHEMES - setOf("http", "https", "smb", "plexsmb")

    /** Cleartext native transport schemes subject to strict-HTTPS credential checks (excludes rtsps/rtmps). */
    private val CLEARTEXT_NATIVE_SCHEMES: Set<String> = setOf("rtsp", "rtmp", "srt", "udp", "rtp")

    /** Exact executable filenames permitted per OS (rejects scripts like mpv.sh / vlc.py or spoofed mpv.anything.exe). */
    private val WINDOWS_MPV_EXES: Set<String> = setOf("mpv.exe", "mpv.com")
    private val WINDOWS_VLC_EXES: Set<String> = setOf("vlc.exe")
    private val UNIX_MPV_EXES: Set<String> = setOf("mpv", "io.mpv.mpv")
    private val UNIX_VLC_EXES: Set<String> = setOf("vlc", "org.videolan.vlc")

    /** Auth/credential headers that must never be exposed in process argv or global mpv headers without a proxy. */
    private val STRIPPED_DIRECT_HEADERS: Set<String> = StreamUrlResolver.SENSITIVE_AUTH_HEADER_NAMES + setOf("cookie2")

    /** RFC 7230 `tchar` punctuation (header field names are `1*tchar`). */
    private const val HEADER_TOKEN_PUNCTUATION = "!#$%&'*+-.^_`|~"

    private val APP_PATH_KEYS = listOf("mpv.exe" to Kind.MPV, "vlc.exe" to Kind.VLC)

    private val NATIVE_CRED_QUERY_PARAM_RE = Regex(
        """[?&](?:username|user|password|pass|pwd|passphrase|token|tok|access_token|auth_token|auth|apikey|api_key|key|secret|session|session_id|sessionid|sid|jwt|sig|signature)=""",
        RegexOption.IGNORE_CASE,
    )

    /** Pure disclosure gate (mirrors Android `ExternalPlayerLauncher.disclosureGate`). */
    object DisclosureGate {
        fun allows(acknowledged: Boolean): Boolean = acknowledged
    }

    /**
     * Player kind for an mpv/VLC executable, or null. Strictly matches exact allow-listed binary names per OS
     * so script wrappers (`mpv.bat`, `mpv.cmd`, `mpv.sh`, `vlc.py`) and arbitrary prefixed executables
     * (`mpv.anything.exe`) are never launched.
     */
    fun kindFor(file: File, os: DesktopOs = detectDesktopOs()): Kind? {
        val rawName = if (os == DesktopOs.WINDOWS) {
            file.path.substringAfterLast('/').substringAfterLast('\\')
        } else {
            file.name
        }
        val name = rawName.lowercase(Locale.ROOT)
        return when (os) {
            DesktopOs.WINDOWS -> when (name) {
                in WINDOWS_MPV_EXES -> Kind.MPV
                in WINDOWS_VLC_EXES -> Kind.VLC
                else -> null
            }
            DesktopOs.MACOS, DesktopOs.LINUX -> when (name) {
                in UNIX_MPV_EXES -> Kind.MPV
                in UNIX_VLC_EXES -> Kind.VLC
                else -> null
            }
        }
    }

    /**
     * Resolves a player: explicit configuration first (pref, system property, environment), then mpv before VLC
     * (mpv forwards arbitrary request headers, VLC only User-Agent / Referer) from PATH, the Windows registry
     * `App Paths` and the usual install folders.
     */
    fun discover(
        configuredPath: String?,
        os: DesktopOs = detectDesktopOs(),
        env: Map<String, String> = System.getenv(),
        isExecutable: (File) -> Boolean = { it.isFile && it.canExecute() },
        registryAppPath: (String) -> String? = ::readRegistryAppPath,
    ): Player? {
        val explicit = listOfNotNull(
            configuredPath,
            System.getProperty(PROP_EXTERNAL_PLAYER),
            env[ENV_EXTERNAL_PLAYER],
        ).map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() }
        for (raw in explicit) {
            val file = File(raw)
            val kind = kindFor(file, os) ?: continue
            if (isExecutable(file)) return Player(kind, file)
        }
        for (kind in listOf(Kind.MPV, Kind.VLC)) {
            for (candidate in candidatesFor(kind, os, env, registryAppPath)) {
                // Hold registry App Paths and discovered entries to the exact same binary allow-list.
                if (kindFor(candidate, os) != kind) continue
                if (isExecutable(candidate)) return Player(kind, candidate)
            }
        }
        return null
    }

    internal fun candidatesFor(
        kind: Kind,
        os: DesktopOs,
        env: Map<String, String>,
        registryAppPath: (String) -> String?,
    ): List<File> {
        val exeNames = when (os) {
            DesktopOs.WINDOWS -> if (kind == Kind.MPV) listOf("mpv.exe") else listOf("vlc.exe")
            DesktopOs.MACOS, DesktopOs.LINUX -> if (kind == Kind.MPV) listOf("mpv") else listOf("vlc")
        }
        val out = ArrayList<File>()
        val pathValue = env.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value.orEmpty()
        val separator = if (os == DesktopOs.WINDOWS) ';' else ':'
        for (dir in pathValue.split(separator)) {
            val clean = dir.trim().removeSurrounding("\"")
            if (clean.isEmpty()) continue
            exeNames.forEach { out.add(File(clean, it)) }
        }
        when (os) {
            DesktopOs.WINDOWS -> {
                APP_PATH_KEYS.filter { it.second == kind }.forEach { (key, _) ->
                    registryAppPath(key)?.trim()?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() }?.let { out.add(File(it)) }
                }
                val programDirs = listOfNotNull(env["ProgramFiles"], env["ProgramW6432"], env["ProgramFiles(x86)"])
                    .ifEmpty { listOf("C:\\Program Files", "C:\\Program Files (x86)") }
                val localAppData = env["LOCALAPPDATA"]
                val userProfile = env["USERPROFILE"]
                if (kind == Kind.MPV) {
                    programDirs.forEach { out.add(File(File(it, "mpv"), "mpv.exe")) }
                    localAppData?.let { out.add(File(File(File(it, "Programs"), "mpv"), "mpv.exe")) }
                    userProfile?.let { out.add(File(it, "scoop\\apps\\mpv\\current\\mpv.exe")) }
                } else {
                    programDirs.forEach { out.add(File(File(File(it, "VideoLAN"), "VLC"), "vlc.exe")) }
                    userProfile?.let { out.add(File(it, "scoop\\apps\\vlc\\current\\vlc.exe")) }
                }
            }
            DesktopOs.MACOS -> {
                val home = env["HOME"]
                val bundles = if (kind == Kind.MPV) listOf("mpv.app/Contents/MacOS/mpv") else listOf("VLC.app/Contents/MacOS/VLC")
                bundles.forEach { b ->
                    out.add(File("/Applications/$b"))
                    home?.let { out.add(File("$it/Applications/$b")) }
                }
                listOf("/opt/homebrew/bin", "/usr/local/bin").forEach { d -> exeNames.forEach { out.add(File(d, it)) } }
            }
            DesktopOs.LINUX -> {
                listOf("/usr/bin", "/usr/local/bin", "/snap/bin").forEach { d -> exeNames.forEach { out.add(File(d, it)) } }
                val flatpakId = if (kind == Kind.MPV) "io.mpv.Mpv" else "org.videolan.VLC"
                out.add(File("/var/lib/flatpak/exports/bin", flatpakId))
                env["HOME"]?.let { out.add(File("$it/.local/share/flatpak/exports/bin", flatpakId)) }
            }
        }
        return out.distinctBy { it.path.lowercase(Locale.ROOT) }
    }

    private fun readRegistryAppPath(exeName: String): String? {
        if (detectDesktopOs() != DesktopOs.WINDOWS) return null
        val subKey = "SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\$exeName"
        for (root in listOf(WinReg.HKEY_CURRENT_USER, WinReg.HKEY_LOCAL_MACHINE)) {
            val value = runCatching {
                if (Advapi32Util.registryKeyExists(root, subKey)) Advapi32Util.registryGetStringValue(root, subKey, "") else null
            }.getOrNull()
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    /**
     * Sender-side checks before an address leaves Dialbird (mirrors Android `ExternalPlayerLauncher.validateDestination`):
     * syntactically safe http(s) URL, credentials never over plain HTTP or cleartext native schemes (`rtsp`, `rtmp`,
     * `srt`, `udp`, `rtp`) when strict-HTTPS applies, and no link-local / metadata / embedded-IPv4 destinations.
     * Native rtsp/rtmp/udp/rtp/srt URLs (D-08) also pass [LibMpvPlaybackEngine.isAllowedNativeNetworkTarget].
     * Returns null when the request may be handed off.
     */
    fun validateDestination(
        request: ResolvedPlaybackRequest,
        dnsLookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): Block? {
        val trimmed = request.url.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 || it == '"' }) return Block.INVALID_STREAM
        val scheme = trimmed.substringBefore(':', "").lowercase(Locale.ROOT)
        if (scheme in NATIVE_STREAM_SCHEMES) {
            if (!trimmed.startsWith("$scheme://", ignoreCase = true) || trimmed.length <= scheme.length + 3) return Block.INVALID_STREAM
            if (trimmed.any { it.code == 0x7F || it == '\\' }) return Block.INVALID_STREAM
            if (scheme in CLEARTEXT_NATIVE_SCHEMES) {
                if (StreamUrlResolver.containsCredentialPlaceholder(trimmed)) {
                    return Block.INSECURE_CREDENTIALS
                }
                if (StreamUrlResolver.isStrictHttpsCredentialsEnabled() &&
                    hasCleartextNativeCredentials(trimmed, scheme, request.headers)
                ) {
                    return Block.INSECURE_CREDENTIALS
                }
            }
            val dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = dnsLookup(hostname).toList()
            }
            return if (LibMpvPlaybackEngine.isAllowedNativeNetworkTarget(trimmed, request.allowPrivateLan, dns)) null else Block.BLOCKED_DESTINATION
        }
        if (!StreamUrlResolver.isSafeHttpUrl(trimmed)) return Block.INVALID_STREAM
        val parsed = trimmed.toHttpUrlOrNull() ?: return Block.INVALID_STREAM
        val canonical = parsed.toString()
        val hasPrivateHeaders = StreamUrlResolver.headersContainSensitiveMaterial(request.headers)
        if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(raw = canonical, hasPrivateHeaders = hasPrivateHeaders)) {
            return Block.INSECURE_CREDENTIALS
        }
        val addrs = runCatching { dnsLookup(parsed.host) }.getOrNull()
        if (addrs == null || addrs.isEmpty()) return Block.BLOCKED_DESTINATION
        if (addrs.any { StreamUrlResolver.isBlockedSpecialAddress(it) || StreamUrlResolver.isEmbeddedIpv4Address(it) }) {
            return Block.BLOCKED_DESTINATION
        }
        if (!request.allowPrivateLan && addrs.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
            return Block.BLOCKED_DESTINATION
        }
        return null
    }

    private fun hasCleartextNativeCredentials(
        rawUrl: String,
        scheme: String,
        headers: Map<String, String>,
    ): Boolean {
        if (StreamUrlResolver.headersContainSensitiveMaterial(headers)) return true
        val afterScheme = rawUrl.substring(scheme.length + 3)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val atIdx = authority.lastIndexOf('@')
        // `udp://@239.0.0.1:1234` has an empty multicast bind prefix (atIdx == 0), NOT credentials.
        if (atIdx > 0) return true
        if (NATIVE_CRED_QUERY_PARAM_RE.containsMatchIn(afterScheme)) return true
        // Probe the remainder via StreamUrlResolver's credential-safe transport heuristics (known secrets / tokens).
        val probeRest = if (atIdx == 0) afterScheme.substring(1) else afterScheme
        val httpProbe = "http://$probeRest"
        val allKnown = LinkedHashSet<String>().apply {
            addAll(StreamUrlResolver.httpsOnlyConfiguredSecrets())
            addAll(StreamUrlResolver.activeConfiguredSecrets())
        }
        if (httpProbe.toHttpUrlOrNull() != null) {
            if (!StreamUrlResolver.isCredentialSafeTransport(httpProbe, credentialed = false, knownSecrets = allKnown)) {
                return true
            }
        }
        return false
    }

    /**
     * Strips characters that could break Windows command-line quoting or smuggle extra header lines: `"`, every
     * C0 control (CR/LF/NUL/TAB...) and DEL, plus trailing backslashes (which would escape the closing quote
     * `ProcessBuilder` adds around an argument containing spaces).
     */
    internal fun cleanArg(raw: String): String =
        raw.filterNot { it == '"' || it.code < 0x20 || it.code == 0x7F }.trim().trimEnd { it == '\\' || it.isWhitespace() }

    /** True when [name] is an RFC 7230 header field name (`1*tchar`): no quotes, backslashes, separators or controls. */
    internal fun isHeaderToken(name: String): Boolean =
        name.isNotEmpty() && name.all { c ->
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in HEADER_TOKEN_PUNCTUATION
        }

    internal fun isSensitiveHeaderName(name: String): Boolean =
        name.trim().lowercase(Locale.ROOT) in STRIPPED_DIRECT_HEADERS

    private fun headerValue(request: ResolvedPlaybackRequest, name: String): String? =
        request.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }

    /**
     * Prepares an external player launch, routing HTTP(S) requests through a short-lived
     * [OriginBoundPlaybackProxy] session when [proxy] is supplied so auth headers & URL credentials never
     * appear in process `argv`, cross-origin 30x redirects cannot leak auth headers, and DNS rebinding is
     * enforced by the proxy. Falls back to [buildCommand] (which strips sensitive auth headers) for native
     * non-HTTP schemes or when no proxy is supplied.
     */
    internal fun prepareLaunchCommand(
        player: Player,
        request: ResolvedPlaybackRequest,
        title: String,
        proxy: OriginBoundPlaybackProxy? = null,
        sessionTtlMs: Long = EXTERNAL_PROXY_SESSION_TTL_MS,
        scheduler: ScheduledExecutorService = externalProxyTtlScheduler,
    ): PreparedLaunch {
        val trimmedUrl = request.url.trim()
        val isHttp = trimmedUrl.startsWith("http://", ignoreCase = true) ||
            trimmedUrl.startsWith("https://", ignoreCase = true)
        if (proxy != null && isHttp) {
            val effectiveUa = cleanArg(
                headerValue(request, "User-Agent") ?: request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT },
            ).ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
            val proxyUrl = runCatching {
                proxy.registerSession(
                    targetUrl = trimmedUrl,
                    userAgent = effectiveUa,
                    headers = request.headers,
                    allowPrivateLan = request.allowPrivateLan,
                )
            }.getOrNull()
            if (proxyUrl != null) {
                val unregistered = AtomicBoolean(false)
                val expiryFutureRef = AtomicReference<ScheduledFuture<*>?>(null)
                val unregisterHookRef = AtomicReference<(() -> Unit)?>(null)
                val unregister: () -> Unit = {
                    if (unregistered.compareAndSet(false, true)) {
                        runCatching { expiryFutureRef.getAndSet(null)?.cancel(false) }
                        runCatching { proxy.unregisterSession(proxyUrl) }
                        runCatching { unregisterHookRef.getAndSet(null)?.invoke() }
                    }
                }
                val cancelExpiry: () -> Unit = {
                    runCatching { expiryFutureRef.getAndSet(null)?.cancel(false) }
                }
                if (sessionTtlMs > 0L) {
                    val future = runCatching {
                        scheduler.schedule(Runnable { unregister() }, sessionTtlMs, TimeUnit.MILLISECONDS)
                    }.getOrNull()
                    if (unregistered.get()) {
                        runCatching { future?.cancel(false) }
                    } else {
                        expiryFutureRef.set(future)
                    }
                }
                // Pass only the opaque local proxy URL to the external player; target URL & auth stay inside the proxy.
                val proxiedRequest = ResolvedPlaybackRequest(
                    url = proxyUrl,
                    userAgent = "",
                    headers = emptyMap(),
                    allowPrivateLan = request.allowPrivateLan,
                )
                return PreparedLaunch(
                    command = buildCommand(player, proxiedRequest, title),
                    proxySessionUrl = proxyUrl,
                    unregisterProxySession = unregister,
                    cancelExpiry = cancelExpiry,
                    activeCallCount = { proxy.activeCallCount(proxyUrl) },
                    idleDurationMs = { proxy.idleDurationMs(proxyUrl) },
                    onUnregistered = { hook ->
                        if (unregistered.get()) runCatching { hook() }
                        else unregisterHookRef.set(hook)
                    },
                )
            }
        }
        // H08: fail closed if an HTTP stream carries credentials or private headers and safe proxy routing failed.
        if (isHttp && requiresOpaqueProxy(trimmedUrl, request.headers)) {
            throw IllegalStateException("Secure local playback proxy is required to hand off credentialed streams")
        }
        return PreparedLaunch(command = buildCommand(player, request, title))
    }

    private fun requiresOpaqueProxy(url: String, headers: Map<String, String>): Boolean {
        if (StreamUrlResolver.hasPrivateHeaders(headers)) return true
        val allKnown = LinkedHashSet<String>().apply {
            addAll(StreamUrlResolver.httpsOnlyConfiguredSecrets())
            addAll(StreamUrlResolver.activeConfiguredSecrets())
        }
        return !StreamUrlResolver.isCredentialSafeTransport(
            url.replaceFirst("https://", "http://", ignoreCase = true),
            knownSecrets = allKnown,
        )
    }

    /**
     * Builds the argument vector for [player]: mpv gets hardening flags (`--no-ytdl`, `--load-scripts=no`,
     * `--load-unsafe-playlists=no`), `--user-agent`, `--referrer` and non-sensitive `--http-header-fields-append`
     * entries (sensitive auth headers are stripped when launching directly without a proxy); VLC gets per-item
     * `:http-user-agent` / `:http-referrer` options.
     */
    fun buildCommand(player: Player, request: ResolvedPlaybackRequest, title: String): List<String> {
        val url = request.url.trim()
        val userAgent = cleanArg(headerValue(request, "User-Agent") ?: request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT })
        val referrer = (headerValue(request, "Referer") ?: headerValue(request, "Referrer"))?.let(::cleanArg)?.takeIf { it.isNotEmpty() }
        val cleanTitle = cleanArg(title)
        val extraHeaders = request.headers.entries
            .mapNotNull { (k, v) ->
                val key = k.trim()
                val value = cleanArg(v)
                val dropped = !isHeaderToken(key) || value.isEmpty() ||
                    key.equals("User-Agent", ignoreCase = true) ||
                    key.equals("Referer", ignoreCase = true) ||
                    key.equals("Referrer", ignoreCase = true) ||
                    isSensitiveHeaderName(key)
                if (dropped) null else "$key: $value"
            }
        val exe = player.executable.path
        return when (player.kind) {
            Kind.MPV -> buildList {
                add(exe)
                add("--force-window=immediate")
                add("--no-ytdl")
                add("--load-scripts=no")
                add("--load-unsafe-playlists=no")
                if (cleanTitle.isNotEmpty()) add("--force-media-title=$cleanTitle")
                if (userAgent.isNotEmpty()) add("--user-agent=$userAgent")
                referrer?.let { add("--referrer=$it") }
                extraHeaders.forEach { add("--http-header-fields-append=$it") }
                add("--")
                add(url)
            }
            Kind.VLC -> buildList {
                add(exe)
                // M163: Prevent VLC single-instance IPC hand-off from exiting the tracked process immediately.
                add("--no-one-instance")
                add(url)
                if (userAgent.isNotEmpty()) add(":http-user-agent=$userAgent")
                referrer?.let { add(":http-referrer=$it") }
                if (cleanTitle.isNotEmpty()) add(":meta-title=$cleanTitle")
            }
        }
    }

    /** Starts the player detached from Dialbird's console streams. Returns false when the OS refuses to start it. */
    fun launch(command: List<String>, starter: (List<String>) -> Process? = ::startDetached): Boolean =
        runCatching { starter(command) != null }.getOrDefault(false)

    /**
     * Launches a [PreparedLaunch] and ties any short-lived proxy session to the child process lifetime,
     * cancelling the fallback 4 h TTL once `onExit()` attaches (`M159`) and keeping fast-exiting wrapper
     * hand-offs alive until idle (`M163`).
     */
    internal fun launchPrepared(
        prepared: PreparedLaunch,
        scheduler: ScheduledExecutorService = externalProxyTtlScheduler,
        clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        starter: (List<String>) -> Process? = ::startDetached,
    ): Boolean {
        val startedAtMs = clockMs()
        val proc = runCatching { starter(prepared.command) }.getOrNull()
        if (proc == null) {
            runCatching { prepared.unregisterProxySession() }
            return false
        }
        val onExitAttached = runCatching {
            proc.onExit().whenComplete { _, _ ->
                val livedMs = (clockMs() - startedAtMs).coerceAtLeast(0L)
                if (prepared.proxySessionUrl != null && livedMs < FAST_EXIT_GRACE_MS) {
                    // M163: Child exited quickly (e.g. wrapper/IPC shim); keep session until idle.
                    scheduleIdleUnregister(prepared, scheduler, idleDeadlineMs = clockMs() + FAST_EXIT_IDLE_MS, hardDeadlineMs = clockMs() + EXTERNAL_PROXY_SESSION_TTL_MS, clockMs = clockMs)
                } else {
                    runCatching { prepared.unregisterProxySession() }
                }
            }
        }.isSuccess
        if (onExitAttached) {
            // M159: Keep live playback open past 4 h while the tracked player process is running.
            runCatching { prepared.cancelExpiry() }
        }
        return true
    }

    private fun scheduleIdleUnregister(
        prepared: PreparedLaunch,
        scheduler: ScheduledExecutorService,
        idleDeadlineMs: Long,
        hardDeadlineMs: Long,
        clockMs: () -> Long,
    ) {
        val currentIdleDeadlineMs = AtomicLong(idleDeadlineMs)
        val check = object : Runnable {
            override fun run() {
                val now = clockMs()
                if (now >= hardDeadlineMs) {
                    runCatching { prepared.unregisterProxySession() }
                    return
                }
                val active = runCatching { prepared.activeCallCount() }.getOrDefault(0)
                if (active > 0) {
                    currentIdleDeadlineMs.set(now + FAST_EXIT_IDLE_MS)
                    reschedule(this)
                } else if (now >= currentIdleDeadlineMs.get() &&
                    (prepared.idleDurationMs() ?: Long.MAX_VALUE) >= FAST_EXIT_IDLE_MS
                ) {
                    runCatching { prepared.unregisterProxySession() }
                } else {
                    reschedule(this)
                }
            }

            private fun reschedule(task: Runnable) {
                val scheduled = runCatching {
                    scheduler.schedule(task, FAST_EXIT_POLL_MS, TimeUnit.MILLISECONDS)
                }.isSuccess
                if (!scheduled) {
                    runCatching { prepared.unregisterProxySession() }
                }
            }
        }
        val scheduled = runCatching { scheduler.schedule(check, FAST_EXIT_POLL_MS, TimeUnit.MILLISECONDS) }.isSuccess
        if (!scheduled) {
            runCatching { prepared.unregisterProxySession() }
        }
    }

    private const val FAST_EXIT_GRACE_MS = 15_000L
    private const val FAST_EXIT_IDLE_MS = 180_000L
    private const val FAST_EXIT_POLL_MS = 30_000L

    private fun startDetached(command: List<String>): Process =
        ProcessBuilder(command)
            .apply {
                val env = environment()
                val hasProxy = !env["http_proxy"].isNullOrBlank() ||
                    !env["HTTP_PROXY"].isNullOrBlank() ||
                    !env["all_proxy"].isNullOrBlank() ||
                    !env["ALL_PROXY"].isNullOrBlank()
                if (hasProxy) {
                    env["no_proxy"] = com.dialbird.app.windows.desktop.player.LibMpvNative.mergeLoopbackNoProxy(env["no_proxy"])
                    val hasUpperProxy = !env["HTTP_PROXY"].isNullOrBlank() || !env["ALL_PROXY"].isNullOrBlank()
                    if (env.containsKey("NO_PROXY") || hasUpperProxy) {
                        env["NO_PROXY"] = com.dialbird.app.windows.desktop.player.LibMpvNative.mergeLoopbackNoProxy(env["NO_PROXY"])
                    }
                }
            }
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .also { runCatching { it.outputStream.close() } }

    fun configuredPath(prefs: PreferencesStore?): String? =
        prefs?.getString(PREF_EXTERNAL_PLAYER_PATH)?.trim()?.takeIf { it.isNotEmpty() }
}
