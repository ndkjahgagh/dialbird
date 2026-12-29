package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.sun.jna.Platform
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fires desktop notifications from `dialbird-dvr-agent` or `DialbirdDesktop` when DVR captures
 * complete or fail across Windows (WinRT Toast), Linux (`notify-send`), and macOS (`osascript`).
 *
 * All user/channel strings are passed strictly via environment variables (`DIALBIRD_TOAST_TITLE`,
 * `DIALBIRD_TOAST_BODY`, `DIALBIRD_TOAST_AUMID`) or argv after `--` so untrusted channel/program
 * titles can never be interpreted as PowerShell, AppleScript, or shell code.
 */
object WindowsToastNotifier {
    @Volatile
    var enabled: Boolean = !java.lang.Boolean.getBoolean("dialbird.disableToasts")

    const val DEFAULT_TOAST_TIMEOUT_MS = 5_000L
    private const val APP_ID_SUFFIX = "DialbirdDesktop"
    private const val MAX_TITLE_LEN = 120
    private const val MAX_BODY_LEN = 240

    internal enum class DesktopToastOs {
        WINDOWS,
        LINUX,
        MACOS,
        OTHER,
    }

    internal data class NotificationCommand(
        val args: List<String>,
        val env: Map<String, String>,
    )

    @Volatile
    internal var osOverrideForTest: DesktopToastOs? = null

    @Volatile
    internal var commandRunnerForTest: ((List<String>, Map<String, String>, Long) -> Boolean)? = null

    internal fun currentOs(): DesktopToastOs = osOverrideForTest ?: when {
        Platform.isWindows() -> DesktopToastOs.WINDOWS
        Platform.isLinux() -> DesktopToastOs.LINUX
        Platform.isMac() -> DesktopToastOs.MACOS
        else -> DesktopToastOs.OTHER
    }

    internal fun resolveAppUserModelId(paths: WindowsPlatformPaths = WindowsPlatformPaths.detect()): String {
        val family = paths.packageFamilyName?.trim()?.takeIf { it.isNotEmpty() }
        return if (paths.isPackaged && family != null) {
            "$family!$APP_ID_SUFFIX"
        } else {
            "Dialbird"
        }
    }

    private val appUserModelId: String by lazy { resolveAppUserModelId() }

    private val scriptEncoded: String by lazy {
        val ps = listOf(
            "try {",
            "  if (\$env:DIALBIRD_TOAST_AUMID -eq 'Dialbird') {",
            "    \$key = 'HKCU:\\Software\\Classes\\AppUserModelId\\Dialbird'",
            "    if (-not (Test-Path -LiteralPath \$key)) {",
            "      New-Item -Path \$key -Force | Out-Null",
            "      New-ItemProperty -LiteralPath \$key -Name DisplayName -Value 'Dialbird' -PropertyType String -Force | Out-Null",
            "    }",
            "  }",
            "  [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null",
            "  [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] | Out-Null",
            "  \$t = [System.Security.SecurityElement]::Escape(\$env:DIALBIRD_TOAST_TITLE)",
            "  \$b = [System.Security.SecurityElement]::Escape(\$env:DIALBIRD_TOAST_BODY)",
            "  \$xml = \"<toast><visual><binding template='ToastGeneric'><text>\$t</text><text>\$b</text></binding></visual></toast>\"",
            "  \$doc = New-Object Windows.Data.Xml.Dom.XmlDocument",
            "  \$doc.LoadXml(\$xml)",
            "  \$toast = [Windows.UI.Notifications.ToastNotification]::new(\$doc)",
            "  \$aumid = if (\$env:DIALBIRD_TOAST_AUMID) { \$env:DIALBIRD_TOAST_AUMID } else { 'Dialbird' }",
            "  [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier(\$aumid).Show(\$toast)",
            "} catch {",
            "  exit 0",
            "}",
        ).joinToString("\n")
        Base64.getEncoder().encodeToString(ps.toByteArray(StandardCharsets.UTF_16LE))
    }

    private const val MACOS_APPLESCRIPT =
        "display notification (system attribute \"DIALBIRD_TOAST_BODY\") with title (system attribute \"DIALBIRD_TOAST_TITLE\")"

    internal fun sanitizeToastText(raw: String, maxLen: Int): String {
        val out = StringBuilder(minOf(raw.length, maxLen))
        for (ch in raw) {
            if (out.length >= maxLen) break
            val code = ch.code
            when {
                ch == '\u0000' -> out.append(' ')
                code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r' -> continue
                code == 0x7F || code == 0xFFFE || code == 0xFFFF -> continue
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    internal fun buildNotificationCommand(
        os: DesktopToastOs,
        title: String,
        body: String,
        aumid: String = appUserModelId,
    ): NotificationCommand? {
        val cleanTitle = sanitizeToastText(title, MAX_TITLE_LEN)
        val cleanBody = sanitizeToastText(body, MAX_BODY_LEN)
        return when (os) {
            DesktopToastOs.WINDOWS -> NotificationCommand(
                args = listOf(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-WindowStyle",
                    "Hidden",
                    "-EncodedCommand",
                    scriptEncoded,
                ),
                env = mapOf(
                    "DIALBIRD_TOAST_TITLE" to cleanTitle,
                    "DIALBIRD_TOAST_BODY" to cleanBody,
                    "DIALBIRD_TOAST_AUMID" to aumid,
                ),
            )
            DesktopToastOs.LINUX -> NotificationCommand(
                args = listOf(
                    "notify-send",
                    "--app-name=Dialbird",
                    "--",
                    cleanTitle,
                    cleanBody,
                ),
                env = emptyMap(),
            )
            DesktopToastOs.MACOS -> NotificationCommand(
                args = listOf(
                    "/usr/bin/osascript",
                    "-e",
                    MACOS_APPLESCRIPT,
                ),
                env = mapOf(
                    "DIALBIRD_TOAST_TITLE" to cleanTitle,
                    "DIALBIRD_TOAST_BODY" to cleanBody,
                ),
            )
            DesktopToastOs.OTHER -> null
        }
    }

    /**
     * Delivers a notification synchronously up to [timeoutMs] so short-lived CLI workers
     * (`dialbird-dvr-agent --record`) do not terminate the JVM before the OS receives the toast.
     */
    fun notifyAndAwait(
        title: String,
        body: String,
        timeoutMs: Long = DEFAULT_TOAST_TIMEOUT_MS,
    ): Boolean {
        if (!enabled) return false
        val command = buildNotificationCommand(currentOs(), title, body) ?: return false
        val clampedTimeoutMs = timeoutMs.coerceAtLeast(100L)
        commandRunnerForTest?.let { runner ->
            return runCatching { runner(command.args, command.env, clampedTimeoutMs) }.getOrDefault(false)
        }
        return runCatching {
            val pb = ProcessBuilder(command.args)
            if (command.env.isNotEmpty()) {
                pb.environment().putAll(command.env)
            }
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            pb.redirectError(ProcessBuilder.Redirect.DISCARD)
            val proc = pb.start()
            try {
                runCatching { proc.outputStream.close() }
                if (!proc.waitFor(clampedTimeoutMs, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                    false
                } else {
                    proc.exitValue() == 0
                }
            } finally {
                runCatching { proc.inputStream.close() }
                runCatching { proc.errorStream.close() }
            }
        }.getOrDefault(false)
    }

    private val asyncThreadSeq = AtomicInteger(1)
    private val asyncExecutor = ThreadPoolExecutor(
        2,
        2,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        ThreadFactory { r ->
            Thread(r, "dialbird-desktop-toast-${asyncThreadSeq.getAndIncrement()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    fun notifyAsync(title: String, body: String) {
        if (!enabled) return
        if (currentOs() == DesktopToastOs.OTHER) return
        runCatching {
            asyncExecutor.execute {
                notifyAndAwait(title, body, DEFAULT_TOAST_TIMEOUT_MS)
            }
        }
    }
}
