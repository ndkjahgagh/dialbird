package com.dialbird.app.windows.agent

import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.sun.jna.Platform
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Fires non-blocking Windows Toast notifications from either `dialbird-dvr-agent.exe` or
 * `DialbirdDesktop.exe` when DVR captures complete or fail.
 *
 * Uses environment variables (`DIALBIRD_TOAST_TITLE`, `DIALBIRD_TOAST_BODY`, `DIALBIRD_TOAST_AUMID`)
 * + a fixed Base64-encoded PowerShell script so no user/channel string can ever be interpreted as
 * PowerShell code.
 */
object WindowsToastNotifier {
    @Volatile
    var enabled: Boolean = !java.lang.Boolean.getBoolean("dialbird.disableToasts")

    private const val APP_ID_SUFFIX = "DialbirdDesktop"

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

    fun notifyAsync(title: String, body: String) {
        if (!enabled || !Platform.isWindows()) return
        val thread = Thread {
            runCatching {
                val pb = ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-WindowStyle",
                    "Hidden",
                    "-EncodedCommand",
                    scriptEncoded,
                )
                pb.environment()["DIALBIRD_TOAST_TITLE"] = title.take(120)
                pb.environment()["DIALBIRD_TOAST_BODY"] = body.take(240)
                pb.environment()["DIALBIRD_TOAST_AUMID"] = appUserModelId
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
                pb.redirectError(ProcessBuilder.Redirect.DISCARD)
                val proc = pb.start()
                try {
                    runCatching { proc.outputStream.close() }
                    if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                        proc.destroyForcibly()
                    }
                } finally {
                    runCatching { proc.inputStream.close() }
                    runCatching { proc.errorStream.close() }
                }
            }
        }.apply {
            isDaemon = true
            name = "dialbird-win-toast"
        }
        thread.start()
    }
}
