package com.dialbird.app.windows.desktop

import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.PlaybackRecoveryPolicy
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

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

    internal fun buildDirectoryPickerPowerShellLines(hasInitialDir: Boolean): List<String> = listOf(
        "Add-Type -AssemblyName System.Windows.Forms",
        "\$dlg = New-Object System.Windows.Forms.FolderBrowserDialog",
        "\$dlg.Description = \$env:DIALBIRD_DLG_TITLE",
        "\$dlg.UseDescriptionForTitle = \$true",
        if (hasInitialDir) "\$dlg.SelectedPath = \$env:DIALBIRD_INIT_DIR" else "",
        "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
        "if (\$dlg.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) { Write-Output ('OK:' + \$dlg.SelectedPath) } else { Write-Output 'CANCEL' }",
    ).filter { it.isNotEmpty() }

    fun pickDirectoryNative(
        initialDir: File?,
        dialogTitle: String = DesktopTrayAndDialogStrings.forLanguageTag("en").selectDvrFolderTitle,
        owner: Window? = null,
    ): File? {
        if (GraphicsEnvironment.isHeadless()) return null
        val effectiveTitle = dialogTitle.ifBlank {
            DesktopTrayAndDialogStrings.forLanguageTag("en").selectDvrFolderTitle
        }
        if (Platform.isWindows()) {
            var nativeDialogCompleted = false
            val psRes = runCatching {
                val hasInit = initialDir != null && initialDir.isDirectory
                val script = buildDirectoryPickerPowerShellLines(hasInit).joinToString("\n")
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
                pb.environment()["DIALBIRD_DLG_TITLE"] = effectiveTitle
                if (hasInit) {
                    pb.environment()["DIALBIRD_INIT_DIR"] = initialDir!!.absolutePath
                }
                val proc = pb.start()
                runCatching { proc.outputStream.close() }
                val stdoutFuture = CompletableFuture<String>()
                Thread({
                    runCatching {
                        proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    }.onSuccess { stdoutFuture.complete(it) }
                        .onFailure { stdoutFuture.complete("") }
                }, "dialbird-folder-picker-stdout").apply {
                    isDaemon = true
                    start()
                }
                val exited = try {
                    proc.waitFor(120, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    proc.destroyForcibly()
                    runCatching { proc.inputStream.close() }
                    runCatching { proc.errorStream.close() }
                    nativeDialogCompleted = true
                    return@runCatching null
                }
                if (!exited) {
                    proc.destroyForcibly()
                    runCatching { proc.inputStream.close() }
                    runCatching { proc.errorStream.close() }
                    nativeDialogCompleted = true
                    null
                } else {
                    val text = runCatching { stdoutFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("").trim()
                    runCatching { proc.errorStream.close() }
                    if (text == "CANCEL") {
                        nativeDialogCompleted = true
                        null
                    } else if (text.startsWith("OK:")) {
                        nativeDialogCompleted = true
                        text.removePrefix("OK:").trim().takeIf { it.isNotEmpty() }?.let(::File)
                    } else {
                        null
                    }
                }
            }.getOrNull()
            if (nativeDialogCompleted) return psRes
        }
        var chosen: File? = null
        val showChooser = {
            val activeOwner = owner?.takeIf { it.isDisplayable }
                ?: KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow?.takeIf { it.isDisplayable }
                ?: Window.getWindows().firstOrNull { it.isShowing && it.isActive }
                ?: Window.getWindows().firstOrNull { it.isShowing }
            val chooser = JFileChooser(initialDir).apply {
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                setDialogTitle(effectiveTitle)
            }
            if (chooser.showOpenDialog(activeOwner) == JFileChooser.APPROVE_OPTION) {
                chosen = chooser.selectedFile
            }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            showChooser()
        } else {
            SwingUtilities.invokeAndWait(showChooser)
        }
        return chosen
    }
}

class WindowsPlatformUiBridge(
    private val localeHost: WindowsLocaleHost,
    private val playbackEngine: LibMpvPlaybackEngine,
    private val initialDirProvider: () -> File,
    private val prefs: PreferencesStore? = null,
) : PlatformUiBridge, AutoCloseable {
    private val preferenceWriter = DesktopPreferenceWriter()
    private val diagnosticsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun close() {
        diagnosticsScope.cancel()
        preferenceWriter.close()
    }

    override val versionName: String = "3.4.1"

    @Volatile
    private var volumeFraction: Float =
        ((prefs?.getInt(PREF_DESKTOP_VOLUME_PERCENT, 100) ?: 100).coerceIn(0, 100)) / 100f

    override fun getMediaVolumeFraction(): Float = volumeFraction

    override fun setMediaVolumeFraction(fraction: Float) {
        val clamped = clampVolumeFraction(fraction)
        volumeFraction = clamped
        playbackEngine.setDefaultSlotVolume(clamped)
        val percent = (clamped * 100f).roundToInt().coerceIn(0, 100)
        if (prefs != null) preferenceWriter.queue(PREF_DESKTOP_VOLUME_PERCENT, 150) {
            prefs.edit { putInt(PREF_DESKTOP_VOLUME_PERCENT, percent) }
        }
        val muted = clamped <= 0.001f
        val activeSlots = playbackEngine.slots.value
        activeSlots.forEach { (slotId, slotState) ->
            if (muted || !slotState.isMultiView) {
                playbackEngine.setSlotMute(slotId, muted)
            }
            playbackEngine.acquireSlot(slotId).setVolume(clamped)
        }
    }

    /** Adjusts desktop media volume by [deltaFraction] (e.g. +/-0.05f), clamped to [0f..1f]. */
    fun adjustMediaVolumeByStep(deltaFraction: Float): Float {
        val next = clampVolumeFraction(volumeFraction + deltaFraction)
        setMediaVolumeFraction(next)
        return next
    }

    /** Toggles mute on slot 0 while preserving the stored non-zero [volumeFraction]. */
    fun toggleMuteSlot(slotId: Int = 0): Boolean {
        val slot = playbackEngine.acquireSlot(slotId)
        val nextMute = !playbackEngine.getSlotMute(slotId)
        playbackEngine.setSlotMute(slotId, nextMute)
        if (nextMute) {
            slot.setVolume(0f)
        } else {
            val restored = if (volumeFraction <= 0.001f) {
                val fallback = 0.5f
                volumeFraction = fallback
                playbackEngine.setDefaultSlotVolume(fallback)
                if (prefs != null) {
                    preferenceWriter.queue(PREF_DESKTOP_VOLUME_PERCENT, 150) {
                        prefs.edit { putInt(PREF_DESKTOP_VOLUME_PERCENT, 50) }
                    }
                }
                fallback
            } else {
                volumeFraction
            }
            slot.setVolume(restored)
        }
        return nextMute
    }

    /** Applies the current persisted volume & mute state to [slotId] (e.g. when a new slot opens). */
    fun syncSlotVolume(slotId: Int = 0) {
        val cur = volumeFraction
        playbackEngine.setDefaultSlotVolume(cur)
        val muted = playbackEngine.getSlotMute(slotId) || cur <= 0.001f
        playbackEngine.setSlotMute(slotId, muted)
        playbackEngine.acquireSlot(slotId).setVolume(if (muted) 0f else cur)
    }

    override fun activeLocale(): Locale =
        DialbirdLocales.resolveLocaleForTag(localeHost.activeLocaleTag())

    override fun is24HourFormat(): Boolean {
        if (Platform.isWindows()) {
            val winResult = runCatching {
                val sTime = Advapi32Util.registryGetStringValue(
                    WinReg.HKEY_CURRENT_USER,
                    "Control Panel\\International",
                    "sShortTime",
                )
                sTime.takeIf { it.isNotBlank() }?.contains('H')
            }.getOrNull()
            if (winResult != null) return winResult
        }
        val fmt = DateFormat.getTimeInstance(DateFormat.SHORT, activeLocale()) as? SimpleDateFormat
        return fmt?.toPattern()?.contains('H') == true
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

    override fun openExternalUrl(url: String): Boolean = validateAndOpenExternalUrl(url) { uri ->
        if (Desktop.isDesktopSupported()) {
            Desktop.getDesktop().browse(uri)
            true
        } else {
            false
        }
    }

    override fun copyPlaybackDetails(store: DialbirdStore) {
        val st = store.uiState.value
        val sp = st.singlePlayer
        diagnosticsScope.launch {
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
            withContext(Dispatchers.Main) { copyToClipboard("Dialbird Diagnostics", summary, sensitive = false) }
        }
    }

    override fun readAssetText(assetPath: String): String =
        readBundledResourceText(assetPath)

    fun pickDvrFolder(owner: Window? = null): File? {
        if (GraphicsEnvironment.isHeadless()) return null
        val title = DesktopTrayAndDialogStrings.forLanguageTag(activeLocale().toLanguageTag()).selectDvrFolderTitle
        return Win32WindowStyle.pickDirectoryNative(initialDirProvider(), title, owner)
    }

    companion object {
        const val PREF_DESKTOP_VOLUME_PERCENT = "desktop_volume_percent"
        const val WHEEL_VOLUME_STEP_FRACTION = 0.05f

        fun clampVolumeFraction(fraction: Float): Float =
            if (fraction.isNaN()) 1f else fraction.coerceIn(0f, 1f)

        val DESKTOP_EXTRA_OSS_COMPONENTS: List<OssComponent> = listOf(
            OssComponent("libmpv (LGPL-2.1-or-later Desktop build)", OssLicense.LGPL_2_1),
            OssComponent("FFmpeg (LGPL-3.0-or-later, bundled with libmpv)", OssLicense.LGPL_3),
            OssComponent("libplacebo (LGPL-2.1-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("libass (ISC, bundled with libmpv)", OssLicense.ISC),
            OssComponent("Compose Multiplatform (Desktop)", OssLicense.APACHE_2),
            OssComponent("Skiko (JetBrains Skia bindings for JVM Desktop)", OssLicense.APACHE_2),
            OssComponent("Skia (BSD-3-Clause, bundled by Skiko)", OssLicense.BSD_3),
            OssComponent("ICU (International Components for Unicode, bundled by Skiko)", OssLicense.UNICODE_ICU),
            OssComponent("AndroidX SQLite Bundled & Lifecycle / Collection", OssLicense.APACHE_2),
            OssComponent("Java Native Access (JNA & jna-platform)", OssLicense.APACHE_2),
            OssComponent("OpenJDK Runtime (GPL-2.0 with Classpath Exception)", OssLicense.GPL_2_CPE),
        )

        internal fun parseSafeExternalUri(url: String): URI? {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            if ((scheme != "http" && scheme != "https") || uri.isOpaque || uri.host.isNullOrBlank()) {
                return null
            }
            trimmed.toHttpUrlOrNull() ?: return null
            return uri
        }

        internal fun validateAndOpenExternalUrl(url: String, launcher: (URI) -> Boolean): Boolean {
            val uri = parseSafeExternalUri(url) ?: return false
            return runCatching { launcher(uri) }.getOrDefault(false)
        }

        fun readBundledResourceText(assetPath: String): String {
            val clean = assetPath.trimStart('/')
            val fromClasspath = WindowsPlatformUiBridge::class.java.classLoader
                .getResourceAsStream(clean)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
            if (fromClasspath != null) return fromClasspath

            // Packaged app-image fallback next to executable (`licenses/...`, `app/licenses/...`, `Resources/...`, `lib/app/...`)
            val selfDir = ProcessHandle.current().info().command().orElse(null)?.let(::File)?.parentFile
            listOfNotNull(
                selfDir?.resolve(clean),
                selfDir?.resolve("resources")?.resolve(clean),
                selfDir?.resolve("app")?.resolve(clean),
                selfDir?.parentFile?.resolve("app")?.resolve(clean),
                selfDir?.parentFile?.resolve("app")?.resolve("resources")?.resolve(clean),
                selfDir?.parentFile?.resolve("Resources")?.resolve(clean),
                selfDir?.parentFile?.resolve("lib")?.resolve("app")?.resolve(clean),
            ).firstOrNull { it.isFile }?.let { return it.readText(Charsets.UTF_8) }

            return ""
        }
    }
}
