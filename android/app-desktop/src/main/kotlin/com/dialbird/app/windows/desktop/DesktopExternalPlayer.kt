package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.InetAddress
import java.util.Locale

/**
 * D-13: desktop "Open in external player" hand-off.
 *
 * Launches the ORIGINAL upstream stream URL (never Dialbird's loopback proxy URL, which dies with the app and is
 * origin-bound) in a configured or discovered mpv or VLC, passing the stream's User-Agent / Referer / extra headers
 * through each player's own flags. Callers must have passed the same credential-disclosure acknowledgement Android
 * uses ([DisclosureGate]) because the full address, including provider logins, is handed to another program.
 */
object DesktopExternalPlayer {

    enum class Kind { MPV, VLC }

    data class Player(val kind: Kind, val executable: File)

    enum class Block { INVALID_STREAM, INSECURE_CREDENTIALS, BLOCKED_DESTINATION }

    /** Optional explicit player path (mpv or VLC executable) persisted in desktop prefs. */
    const val PREF_EXTERNAL_PLAYER_PATH = "desktop_external_player_path"

    /** Same override, for portable/scripted installs: `-Ddialbird.externalPlayer=` or `DIALBIRD_EXTERNAL_PLAYER`. */
    const val PROP_EXTERNAL_PLAYER = "dialbird.externalPlayer"
    const val ENV_EXTERNAL_PLAYER = "DIALBIRD_EXTERNAL_PLAYER"

    /**
     * Non-HTTP schemes the desktop engine plays (D-08) and that mpv/VLC open natively. Kept identical to the
     * engine's allow-list so the hand-off never forwards a transport the in-app player would refuse.
     */
    private val NATIVE_STREAM_SCHEMES: Set<String> =
        LibMpvPlaybackEngine.ALLOWED_REMOTE_PLAYBACK_SCHEMES - setOf("http", "https", "smb", "plexsmb")

    /** RFC 7230 `tchar` punctuation (header field names are `1*tchar`). */
    private const val HEADER_TOKEN_PUNCTUATION = "!#$%&'*+-.^_`|~"

    private val APP_PATH_KEYS = listOf("mpv.exe" to Kind.MPV, "vlc.exe" to Kind.VLC)

    /** Pure disclosure gate (mirrors Android `ExternalPlayerLauncher.disclosureGate`). */
    object DisclosureGate {
        fun allows(acknowledged: Boolean): Boolean = acknowledged
    }

    /**
     * Player kind for an mpv/VLC executable, or null. On Windows only real PE images (`.exe` / `.com`) qualify:
     * `ProcessBuilder` runs `.bat` / `.cmd` (and other script types) through `cmd.exe`, which re-parses the
     * provider-controlled stream URL and headers (`&`, `|`, `^`, `%`) as shell syntax.
     */
    fun kindFor(file: File, os: DesktopOs = detectDesktopOs()): Kind? {
        val name = file.name.lowercase(Locale.ROOT)
        if (os == DesktopOs.WINDOWS && !isWindowsNativeExecutableName(name)) return null
        return when {
            name == "mpv" || name.startsWith("mpv.") || name == "io.mpv.mpv" -> Kind.MPV
            name == "vlc" || name.startsWith("vlc.") || name == "org.videolan.vlc" -> Kind.VLC
            else -> null
        }
    }

    private fun isWindowsNativeExecutableName(lowerName: String): Boolean =
        lowerName.substringAfterLast('.', "").let { it == "exe" || it == "com" }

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
                // A registry App Paths value is free-form: hold it to the same executable rule as configured paths.
                if (os == DesktopOs.WINDOWS && !isWindowsNativeExecutableName(candidate.name.lowercase(Locale.ROOT))) continue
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
     * syntactically safe http(s) URL, credentials never over plain HTTP when strict-HTTPS applies, and no
     * link-local / metadata / embedded-IPv4 destinations. Native rtsp/rtmp/udp/rtp/srt URLs (D-08) go through the
     * engine's own SSRF gate ([LibMpvPlaybackEngine.isAllowedNativeNetworkTarget]): blocked/special and (unless
     * [ResolvedPlaybackRequest.allowPrivateLan]) private-LAN hosts are refused, and literal `udp`/`rtp` multicast groups
     * follow the same scope rules as in-app playback. Returns null when the request may be handed off.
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

    private fun headerValue(request: ResolvedPlaybackRequest, name: String): String? =
        request.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }

    /**
     * Builds the argument vector for [player]: mpv gets `--user-agent`, `--referrer` and one
     * `--http-header-fields-append` per extra header (append never splits values on commas); VLC gets the per-item
     * `:http-user-agent` / `:http-referrer` options (VLC cannot send other headers).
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
                    key.equals("Referrer", ignoreCase = true)
                if (dropped) null else "$key: $value"
            }
        val exe = player.executable.path
        return when (player.kind) {
            Kind.MPV -> buildList {
                add(exe)
                add("--force-window=immediate")
                if (cleanTitle.isNotEmpty()) add("--force-media-title=$cleanTitle")
                if (userAgent.isNotEmpty()) add("--user-agent=$userAgent")
                referrer?.let { add("--referrer=$it") }
                extraHeaders.forEach { add("--http-header-fields-append=$it") }
                add("--")
                add(url)
            }
            Kind.VLC -> buildList {
                add(exe)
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

    private fun startDetached(command: List<String>): Process =
        ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .also { runCatching { it.outputStream.close() } }

    fun configuredPath(prefs: PreferencesStore?): String? =
        prefs?.getString(PREF_EXTERNAL_PLAYER_PATH)?.trim()?.takeIf { it.isNotEmpty() }
}
