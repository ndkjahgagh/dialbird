package com.dialbird.app.windows.desktop

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Cross-OS system dark-mode detector for `AppThemeMode.SYSTEM`:
 * - **Windows:** `HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize\AppsUseLightTheme` (`0` = dark).
 * - **Linux:** XDG Desktop Portal (`org.freedesktop.portal.Settings.Read org.freedesktop.appearance color-scheme`),
 *   falling back to `gsettings` (`org.gnome.desktop.interface color-scheme` / `gtk-theme`) and `GTK_THEME`.
 * - **macOS:** `defaults read -g AppleInterfaceStyle` (`"Dark"` when dark, exit code 1 when light).
 *
 * All subprocess queries enforce strict wall-clock timeouts, discard stderr, and bound stdout reading.
 */
internal object DesktopOsDarkModeMonitor {

    internal const val DEFAULT_COMMAND_TIMEOUT_MS = 1_500L
    internal const val WINDOWS_POLL_INTERVAL_MS = 5_000L
    internal const val UNIX_POLL_INTERVAL_MS = 30_000L
    private const val MAX_STDOUT_BYTES = 8_192

    /** Session-scoped cache of executables confirmed missing via ENOENT so missing tools are not re-forked. */
    private val missingExecutables: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** P186: Backoff deadlines for Linux theme probes that exited non-zero or returned unsupported values. */
    private val linuxProbeBackoffUntilMs: ConcurrentHashMap<List<String>, Long> = ConcurrentHashMap()
    private const val LINUX_UNSUPPORTED_BACKOFF_MS = 10L * 60_000L

    internal fun clearMissingExecutablesCacheForTest() {
        missingExecutables.clear()
        linuxProbeBackoffUntilMs.clear()
    }

    internal fun pollIntervalMs(os: DesktopOs = detectDesktopOs()): Long = when (os) {
        DesktopOs.WINDOWS -> WINDOWS_POLL_INTERVAL_MS
        DesktopOs.LINUX, DesktopOs.MACOS -> UNIX_POLL_INTERVAL_MS
    }

    internal fun isMissingExecutableError(e: IOException): Boolean {
        val combined = buildString {
            e.message?.let(::append)
            e.cause?.message?.let {
                append(' ')
                append(it)
            }
        }.lowercase(Locale.ROOT)
        return "error=2," in combined ||
            "error=2 " in combined ||
            combined.endsWith("error=2") ||
            "no such file or directory" in combined ||
            "cannot find the file" in combined
    }

    internal data class CommandResult(
        val exitCode: Int,
        val stdout: String,
    )

    internal val XDG_PORTAL_COLOR_SCHEME_CMD: List<String> = listOf(
        "gdbus",
        "call",
        "--session",
        "--dest",
        "org.freedesktop.portal.Desktop",
        "--object-path",
        "/org/freedesktop/portal/desktop",
        "--method",
        "org.freedesktop.portal.Settings.Read",
        "org.freedesktop.appearance",
        "color-scheme",
    )

    internal val GSETTINGS_COLOR_SCHEME_CMD: List<String> = listOf(
        "gsettings",
        "get",
        "org.gnome.desktop.interface",
        "color-scheme",
    )

    internal val GSETTINGS_GTK_THEME_CMD: List<String> = listOf(
        "gsettings",
        "get",
        "org.gnome.desktop.interface",
        "gtk-theme",
    )

    internal val MACOS_APPLE_INTERFACE_STYLE_CMD: List<String> = listOf(
        "defaults",
        "read",
        "-g",
        "AppleInterfaceStyle",
    )

    private val defaultCommandRunner: (List<String>, Long) -> CommandResult? = ::runBoundedCommand

    fun isSystemDarkMode(): Boolean = isSystemDarkMode(os = detectDesktopOs())

    internal fun isSystemDarkMode(
        os: DesktopOs,
        commandRunner: (List<String>, Long) -> CommandResult? = defaultCommandRunner,
        windowsRegistryReader: () -> Int? = ::readWindowsAppsUseLightTheme,
        env: Map<String, String> = System.getenv(),
        timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
    ): Boolean = when (os) {
        DesktopOs.WINDOWS -> windowsRegistryReader()?.let { it == 0 } ?: true
        DesktopOs.LINUX -> detectLinuxDarkMode(commandRunner, env, timeoutMs, useBackoff = commandRunner === defaultCommandRunner)
        DesktopOs.MACOS -> detectMacOsDarkMode(commandRunner, timeoutMs)
    }

    private fun detectLinuxDarkMode(
        commandRunner: (List<String>, Long) -> CommandResult?,
        env: Map<String, String>,
        timeoutMs: Long,
        useBackoff: Boolean = false,
    ): Boolean {
        val nowMs = System.nanoTime() / 1_000_000L
        fun runProbe(cmd: List<String>, parse: (String) -> Boolean?): Boolean? {
            if (useBackoff) {
                val backoffUntil = linuxProbeBackoffUntilMs[cmd] ?: 0L
                if (nowMs < backoffUntil) return null
            }
            val res = commandRunner(cmd, timeoutMs)
            val parsed = if (res != null && res.exitCode == 0) parse(res.stdout) else null
            if (useBackoff) {
                val noPreference = res != null && res.exitCode == 0 && when (cmd) {
                    XDG_PORTAL_COLOR_SCHEME_CMD -> Regex("""(?:uint32\s+)?(\d+)""").find(res.stdout)?.groupValues?.get(1) == "0"
                    GSETTINGS_COLOR_SCHEME_CMD -> res.stdout.trim().trim('\'', '"').equals("default", true)
                    else -> false
                }
                if (parsed != null || noPreference) {
                    linuxProbeBackoffUntilMs.remove(cmd)
                } else {
                    linuxProbeBackoffUntilMs[cmd] = nowMs + LINUX_UNSUPPORTED_BACKOFF_MS
                }
            }
            return parsed
        }
        runProbe(XDG_PORTAL_COLOR_SCHEME_CMD, ::parseXdgPortalColorScheme)?.let { return it }
        runProbe(GSETTINGS_COLOR_SCHEME_CMD, ::parseGsettingsColorScheme)?.let { return it }
        runProbe(GSETTINGS_GTK_THEME_CMD, ::parseGtkThemeName)?.let { return it }
        env["GTK_THEME"]?.let { parseGtkThemeName(it) }?.let { return it }
        return true
    }

    private fun detectMacOsDarkMode(
        commandRunner: (List<String>, Long) -> CommandResult?,
        timeoutMs: Long,
    ): Boolean {
        val res = commandRunner(MACOS_APPLE_INTERFACE_STYLE_CMD, timeoutMs) ?: return true
        return parseMacOsAppleInterfaceStyle(res.exitCode, res.stdout) ?: true
    }

    /**
     * Parses XDG Desktop Portal `org.freedesktop.appearance color-scheme` output:
     * - `1` -> prefer dark (`true`)
     * - `2` -> prefer light (`false`)
     * - `0` or unrecognized -> no preference (`null`, fall through to GTK/gsettings)
     */
    internal fun parseXdgPortalColorScheme(stdout: String): Boolean? {
        val match = Regex("""(?:uint32\s+)?(\d+)""").find(stdout) ?: return null
        return when (match.groupValues[1].toIntOrNull()) {
            1 -> true
            2 -> false
            else -> null
        }
    }

    /**
     * Parses `gsettings get org.gnome.desktop.interface color-scheme`:
     * `'prefer-dark'` -> `true`, `'prefer-light'` -> `false`, `'default'` -> `null`.
     */
    internal fun parseGsettingsColorScheme(stdout: String): Boolean? {
        val clean = stdout.trim().trim('\'', '"').lowercase(Locale.ROOT)
        return when (clean) {
            "prefer-dark" -> true
            "prefer-light" -> false
            else -> null
        }
    }

    /**
     * Parses a GTK theme name (from `gsettings` or `GTK_THEME`), returning `true` when it indicates
     * a dark variant (e.g. `Adwaita-dark`, `Adwaita:dark`, `Breeze-Dark`), `false` for explicit non-dark
     * theme names, or `null` when empty.
     */
    internal fun parseGtkThemeName(raw: String): Boolean? {
        val clean = raw.trim().trim('\'', '"')
        if (clean.isEmpty()) return null
        return clean.lowercase(Locale.ROOT).contains("dark")
    }

    /**
     * Parses `defaults read -g AppleInterfaceStyle`:
     * - exit `0` + `"Dark"` -> `true`; exit `0` + other value -> `false`
     * - exit `1` (macOS deletes the key when Light Mode is active) -> `false`
     * - other non-zero exit codes -> `null` (indeterminate)
     */
    internal fun parseMacOsAppleInterfaceStyle(exitCode: Int, stdout: String): Boolean? = when (exitCode) {
        0 -> stdout.trim().equals("Dark", ignoreCase = true)
        1 -> false
        else -> null
    }

    private fun readWindowsAppsUseLightTheme(): Int? {
        if (!Platform.isWindows()) return null
        return runCatching {
            Advapi32Util.registryGetIntValue(
                WinReg.HKEY_CURRENT_USER,
                "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                "AppsUseLightTheme",
            )
        }.getOrNull()
    }

    internal fun runBoundedCommand(command: List<String>, timeoutMs: Long): CommandResult? =
        runBoundedCommandWithStarter(command, timeoutMs) { cmd ->
            ProcessBuilder(cmd)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        }

    internal fun runBoundedCommandWithStarter(
        command: List<String>,
        timeoutMs: Long,
        processStarter: (List<String>) -> Process,
    ): CommandResult? {
        val executable = command.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        if (executable in missingExecutables) return null
        val proc = try {
            processStarter(command)
        } catch (e: IOException) {
            if (isMissingExecutableError(e)) {
                missingExecutables.add(executable)
            }
            return null
        } catch (_: Throwable) {
            return null
        }
        runCatching { proc.outputStream.close() }
        val stdoutRef = AtomicReference("")
        val reader = Thread({
            runCatching {
                proc.inputStream.use { inp ->
                    val out = ByteArrayOutputStream(256)
                    val buf = ByteArray(512)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        val remaining = MAX_STDOUT_BYTES - out.size()
                        if (remaining > 0) {
                            out.write(buf, 0, minOf(n, remaining))
                        }
                    }
                    stdoutRef.set(String(out.toByteArray(), StandardCharsets.UTF_8))
                }
            }
        }, "dialbird-dark-mode-probe").apply {
            isDaemon = true
            start()
        }
        val completed = try {
            proc.waitFor(timeoutMs.coerceAtLeast(100L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) {
            runCatching { proc.destroy() }
            if (!runCatching { proc.waitFor(150L, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                runCatching { proc.destroyForcibly() }
            }
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            return null
        }
        runCatching { reader.join(250L) }
        val exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
        return CommandResult(exitCode = exitCode, stdout = stdoutRef.get())
    }
}
