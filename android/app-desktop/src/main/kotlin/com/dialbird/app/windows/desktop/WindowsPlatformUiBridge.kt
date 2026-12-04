package com.dialbird.app.windows.desktop

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.ui.PlatformArtworkHost
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.settings.OssComponent
import com.dialbird.app.ui.settings.OssLicense
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import okhttp3.HttpUrl
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

internal object Win32WindowStyle {
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 = 19

    private interface Dwmapi : StdCallLibrary {
        fun DwmSetWindowAttribute(
            hwnd: Pointer,
            dwAttribute: Int,
            pvAttribute: IntByReference,
            cbAttribute: Int,
        ): Int

        companion object {
            val INSTANCE: Dwmapi? by lazy {
                if (!Platform.isWindows()) null
                else runCatching { Native.load("dwmapi", Dwmapi::class.java) }.getOrNull()
            }
        }
    }

    fun applyTitlebarTheme(window: Window?, isDark: Boolean) {
        if (!Platform.isWindows() || window == null || !window.isDisplayable) return
        val hwnd = runCatching { Native.getWindowPointer(window) }.getOrNull() ?: return
        val dwm = Dwmapi.INSTANCE ?: return
        val flag = IntByReference(if (isDark) 1 else 0)
        val hr = dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, flag, 4)
        if (hr != 0) {
            dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, flag, 4)
        }
    }

    fun isSystemDarkMode(): Boolean {
        if (!Platform.isWindows()) return true
        return runCatching {
            val light = Advapi32Util.registryGetIntValue(
                WinReg.HKEY_CURRENT_USER,
                "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                "AppsUseLightTheme",
            )
            light == 0
        }.getOrDefault(true)
    }

    fun pickDirectoryNative(initialDir: File?): File? {
        if (Platform.isWindows()) {
            val psRes = runCatching {
                val script = listOf(
                    "Add-Type -AssemblyName System.Windows.Forms",
                    "\$dlg = New-Object System.Windows.Forms.FolderBrowserDialog",
                    "\$dlg.Description = 'Select Dialbird DVR Recordings Folder'",
                    "\$dlg.UseDescriptionForTitle = \$true",
                    if (initialDir != null && initialDir.isDirectory) "\$dlg.SelectedPath = \$env:DIALBIRD_INIT_DIR" else "",
                    "if (\$dlg.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8; Write-Output \$dlg.SelectedPath }",
                ).filter { it.isNotEmpty() }.joinToString("\n")
                val encoded = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_16LE))
                val pb = ProcessBuilder(
                    "powershell.exe",
                    "-NoProfile",
                    "-NonInteractive",
                    "-Sta",
                    "-WindowStyle",
                    "Hidden",
                    "-EncodedCommand",
                    encoded,
                )
                if (initialDir != null && initialDir.isDirectory) {
                    pb.environment()["DIALBIRD_INIT_DIR"] = initialDir.absolutePath
                }
                val proc = pb.start()
                val text = proc.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
                if (!proc.waitFor(120, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    null
                } else {
                    text.takeIf { it.isNotEmpty() }?.let(::File)
                }
            }.getOrNull()
            if (psRes != null) return psRes
        }
        var chosen: File? = null
        SwingUtilities.invokeAndWait {
            val chooser = JFileChooser(initialDir).apply {
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                dialogTitle = "Select Dialbird DVR Folder"
            }
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                chosen = chooser.selectedFile
            }
        }
        return chosen
    }
}

class WindowsPlatformArtworkHost(
    private val context: PlatformContext,
) : PlatformArtworkHost {

    private val defaultLoader: ImageLoader by lazy {
        ImageLoader.Builder(context)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { IptvHttpClient.createArtworkHttpClient() },
                    ),
                )
            }
            .build()
    }

    @Volatile
    private var jellyfinOrigin: HttpUrl? = null

    @Volatile
    private var jellyfinLoader: ImageLoader? = null

    override fun defaultImageLoader(): ImageLoader = defaultLoader

    override fun getOrCreateJellyfinImageLoader(allowedOrigin: HttpUrl?): ImageLoader? {
        if (allowedOrigin == null) return defaultLoader
        val current = jellyfinLoader
        if (current != null && jellyfinOrigin == allowedOrigin) return current
        val created = ImageLoader.Builder(context)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = {
                            IptvHttpClient.createJellyfinArtworkHttpClient(
                                allowedOrigin = allowedOrigin,
                                authHeaderProvider = { IptvHttpClient.resolveJellyfinArtworkAuthHeader(allowedOrigin) },
                            )
                        },
                    ),
                )
            }
            .build()
        jellyfinOrigin = allowedOrigin
        jellyfinLoader = created
        return created
    }
}

class WindowsPlatformUiBridge(
    private val localeHost: WindowsLocaleHost,
    private val playbackEngine: LibMpvPlaybackEngine,
    private val initialDirProvider: () -> File,
) : PlatformUiBridge {

    override val versionName: String = "1.0.0-win"

    override fun activeLocale(): Locale =
        DialbirdLocales.resolveLocaleForTag(localeHost.activeLocaleTag())

    override fun is24HourFormat(): Boolean {
        if (!Platform.isWindows()) return false
        return runCatching {
            val sTime = Advapi32Util.registryGetStringValue(
                WinReg.HKEY_CURRENT_USER,
                "Control Panel\\International",
                "sShortTime",
            )
            sTime.contains('H')
        }.getOrDefault(false)
    }

    override fun copyToClipboard(label: String, text: String, sensitive: Boolean): Boolean = runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        true
    }.getOrDefault(false)

    override fun readClipboardText(): String = runCatching {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        val transferable = clipboard.getContents(null)
        if (transferable != null && transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) {
            transferable.getTransferData(DataFlavor.stringFlavor) as? String ?: ""
        } else {
            ""
        }
    }.getOrDefault("")

    override fun hasPersistedReadPermission(uriString: String): Boolean {
        val file = runCatching {
            if (uriString.startsWith("file:", ignoreCase = true)) File(URI(uriString)) else File(uriString)
        }.getOrNull() ?: return false
        return file.exists() && file.canRead()
    }

    override fun takePersistableReadPermission(uriString: String): Boolean =
        hasPersistedReadPermission(uriString)

    override fun sharePlainText(title: String, text: String): Boolean =
        copyToClipboard(title, text, sensitive = false)

    override fun openExternalUrl(url: String): Boolean = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false
        if (Desktop.isDesktopSupported()) {
            Desktop.getDesktop().browse(uri)
            true
        } else {
            false
        }
    }.getOrDefault(false)

    override fun copyPlaybackDetails(store: DialbirdStore) {
        val st = store.uiState.value
        val sp = st.singlePlayer
        val snap = playbackEngine.acquireSlot(0).snapshotDiagnostics()
        val category = PlaybackRecoveryPolicy.classifyFailure(
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            isDecoderFailure = sp.isDecoderFailure,
        )
        val summary = store.storePlatform.formatRedactedPlaybackDiagnostics(
            appVersion = versionName,
            category = category,
            errorCode = sp.errorCode,
            httpStatusCode = sp.lastFailureHttpCode,
            errorSummary = sp.errorMessage,
            diag = snap,
            fallbackDecoderMode = (sp.videoDecoderOverride ?: st.videoDecoderMode).name,
            audioOutputMode = st.audioOutputMode.name,
            loudnessMode = st.broadcastLoudnessMode.name,
        )
        copyToClipboard("Dialbird Diagnostics", summary, sensitive = false)
    }

    override fun readAssetText(assetPath: String): String =
        readBundledResourceText(assetPath)

    fun pickDvrFolder(): File? = Win32WindowStyle.pickDirectoryNative(initialDirProvider())

    companion object {
        val DESKTOP_EXTRA_OSS_COMPONENTS: List<OssComponent> = listOf(
            OssComponent("libmpv (LGPL-2.1-or-later Windows build)", OssLicense.LGPL_2_1),
            OssComponent("Java Native Access (JNA)", OssLicense.APACHE_2),
            OssComponent("Skiko (JetBrains Skia for Desktop)", OssLicense.APACHE_2),
        )

        fun readBundledResourceText(assetPath: String): String {
            val clean = assetPath.trimStart('/')
            val fromClasspath = WindowsPlatformUiBridge::class.java.classLoader
                .getResourceAsStream(clean)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
            if (fromClasspath != null) return fromClasspath

            // Packaged app-image fallback next to executable (`licenses/...` or `app/licenses/...`)
            val selfDir = ProcessHandle.current().info().command().orElse(null)?.let(::File)?.parentFile
            listOfNotNull(
                selfDir?.resolve(clean),
                selfDir?.resolve("app")?.resolve(clean),
            ).firstOrNull { it.isFile }?.let { return it.readText(Charsets.UTF_8) }

            return ""
        }
    }
}
