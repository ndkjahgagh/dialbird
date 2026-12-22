package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.DialbirdStore
import com.dialbird.app.ToastAction
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.FileLocalDocumentOpener
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.PlaybackRecoveryPolicy
import com.dialbird.app.recording.StreamCapacity
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.settings.OssComponent
import com.dialbird.app.ui.settings.OssLicense
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.WindowsSavedRecordingPlayer
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.cast_reject_dns_blocked
import com.dialbird.shared.ui.generated.resources.err_external_disclosure_required
import com.dialbird.shared.ui.generated.resources.err_external_insecure_creds
import com.dialbird.shared.ui.generated.resources.err_external_invalid_stream
import com.dialbird.shared.ui.generated.resources.err_external_player_not_found_desktop
import com.dialbird.shared.ui.generated.resources.err_external_unavailable
import com.dialbird.shared.ui.generated.resources.external_player_copy_url
import com.dialbird.shared.ui.generated.resources.external_player_url_copied
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/** Cross-OS alias for [WindowsPlatformUiBridge]. */
typealias DesktopPlatformUiBridge = WindowsPlatformUiBridge

internal object Win32WindowStyle {
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 = 19
    private const val FOLDER_PICKER_TIMEOUT_SECONDS = 900L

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

    fun isSystemDarkMode(): Boolean = DesktopOsDarkModeMonitor.isSystemDarkMode()

    internal fun buildDirectoryPickerPowerShellLines(
        hasInitialDir: Boolean,
        hasOwnerHwnd: Boolean = false,
    ): List<String> = buildList {
        add("Add-Type -AssemblyName System.Windows.Forms")
        add("\$dlg = New-Object System.Windows.Forms.FolderBrowserDialog")
        add("\$dlg.Description = \$env:DIALBIRD_DLG_TITLE")
        add("\$dlg.UseDescriptionForTitle = \$true")
        if (hasInitialDir) {
            add("\$dlg.SelectedPath = \$env:DIALBIRD_INIT_DIR")
        }
        add("[Console]::OutputEncoding = [System.Text.Encoding]::UTF8")
        if (hasOwnerHwnd) {
            add(
                "Add-Type -TypeDefinition 'using System; using System.Windows.Forms; public sealed class DialbirdWin32Owner : IWin32Window { private readonly IntPtr _h; public DialbirdWin32Owner(long h) { _h = new IntPtr(h); } public IntPtr Handle { get { return _h; } } }' -ReferencedAssemblies System.Windows.Forms",
            )
            add("\$owner = New-Object DialbirdWin32Owner([Int64]::Parse(\$env:DIALBIRD_OWNER_HWND))")
            add("if (\$dlg.ShowDialog(\$owner) -eq [System.Windows.Forms.DialogResult]::OK) { Write-Output ('OK:' + \$dlg.SelectedPath) } else { Write-Output 'CANCEL' }")
        } else {
            add("if (\$dlg.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) { Write-Output ('OK:' + \$dlg.SelectedPath) } else { Write-Output 'CANCEL' }")
        }
    }

    /**
     * Parses stdout from the Windows PowerShell folder picker by scanning from the last non-blank line
     * so any extraneous profile/module output preceding `OK:<path>` or `CANCEL` never triggers a duplicate dialog.
     * Returns `Pair(completed, selectedFile)`.
     */
    internal fun parseDirectoryPickerOutput(stdout: String): Pair<Boolean, File?> {
        val lines = stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        for (line in lines.asReversed()) {
            if (line == "CANCEL") return true to null
            if (line.startsWith("OK:")) {
                val path = line.removePrefix("OK:").trim()
                return true to path.takeIf { it.isNotEmpty() }?.let(::File)
            }
        }
        return false to null
    }

    fun pickDirectoryNative(
        initialDir: File?,
        dialogTitle: String = DesktopTrayAndDialogStrings.forLanguageTag("en").selectDvrFolderTitle,
        owner: Window? = null,
    ): File? {
        if (GraphicsEnvironment.isHeadless()) return null
        val effectiveTitle = dialogTitle.ifBlank {
            DesktopTrayAndDialogStrings.forLanguageTag("en").selectDvrFolderTitle
        }
        val activeOwner = owner?.takeIf { it.isDisplayable }
            ?: KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow?.takeIf { it.isDisplayable }
            ?: Window.getWindows().firstOrNull { it.isShowing && it.isActive }
            ?: Window.getWindows().firstOrNull { it.isShowing }
        if (Platform.isWindows()) {
            var nativeDialogCompleted = false
            val ownerHwnd = activeOwner?.let {
                runCatching { Pointer.nativeValue(Native.getWindowPointer(it)) }.getOrNull()
            }?.takeIf { it != 0L }
            val psRes = runCatching {
                val hasInit = initialDir != null && initialDir.isDirectory
                val script = buildDirectoryPickerPowerShellLines(
                    hasInitialDir = hasInit,
                    hasOwnerHwnd = ownerHwnd != null,
                ).joinToString("\n")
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
                if (ownerHwnd != null) {
                    pb.environment()["DIALBIRD_OWNER_HWND"] = ownerHwnd.toString()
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
                // Concurrently drain stderr so PowerShell warnings/errors never fill the pipe and deadlock the picker.
                val stderrDrainer = Thread({
                    runCatching {
                        proc.errorStream.use { err ->
                            val buf = ByteArray(4096)
                            var discarded = 0
                            while (discarded < 256 * 1024) {
                                val n = err.read(buf)
                                if (n <= 0) break
                                discarded += n
                            }
                        }
                    }
                }, "dialbird-folder-picker-stderr").apply {
                    isDaemon = true
                    start()
                }
                val exited = try {
                    proc.waitFor(FOLDER_PICKER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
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
                    val text = runCatching { stdoutFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("")
                    runCatching { stderrDrainer.join(500L) }
                    runCatching { proc.errorStream.close() }
                    val (completed, selectedFile) = parseDirectoryPickerOutput(text)
                    nativeDialogCompleted = completed
                    selectedFile
                }
            }.getOrNull()
            if (nativeDialogCompleted) return psRes
        }
        var chosen: File? = null
        val showChooser = {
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
    private val demoRoot: File? = null,
    private val stopLeasedSlot: () -> Unit = { playbackEngine.acquireSlot(0).stop() },
) : PlatformUiBridge, AutoCloseable {
    override fun createDemoClipFile(): File? = demoRoot?.let { root ->
        root.mkdirs()
        File.createTempFile("dialbird-demo-", ".mp4", root)
    }

    private val preferenceWriter = DesktopPreferenceWriter()
    private val diagnosticsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSavedPlayers = CopyOnWriteArraySet<WindowsSavedRecordingPlayer>()

    /** M246: Tracks active saved-recording players so desktop volume and mute changes apply live. */
    fun registerSavedRecordingPlayer(player: WindowsSavedRecordingPlayer) {
        activeSavedPlayers.add(player)
        player.setVolume(volumeFraction)
        player.setMuted(volumeFraction <= 0.001f)
    }

    fun unregisterSavedRecordingPlayer(player: WindowsSavedRecordingPlayer) {
        activeSavedPlayers.remove(player)
    }

    override fun close() {
        activeSavedPlayers.clear()
        diagnosticsScope.cancel()
        preferenceWriter.close()
    }

    override val recordingRequiresAwakeHost: Boolean = Platform.isLinux() || Platform.isMac()
    override val versionName: String = DialbirdBuildConstants.VERSION_NAME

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
        activeSavedPlayers.forEach { sp ->
            sp.setVolume(clamped)
            sp.setMuted(muted)
        }
        val activeSlots = playbackEngine.slots.value
        val focusedAudioSlot = playbackEngine.focusedAudioSlotId()
        activeSlots.forEach { (slotId, slotState) ->
            if (muted) {
                playbackEngine.setSlotMute(slotId, true)
            } else if (!slotState.isMultiView || slotId == focusedAudioSlot) {
                // VP1-DSK-06: scrolling volume above 0% in Multi-View must unmute the focused audio tile.
                playbackEngine.setSlotMute(slotId, false)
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
        activeSavedPlayers.forEach { sp -> sp.setMuted(nextMute) }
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

    /**
     * Applies the current persisted volume & mute state to [slotId] (e.g. when a new slot opens).
     * Avoids eagerly allocating [slotId] at startup before playback begins (VP2-DSK-05).
     */
    fun syncSlotVolume(slotId: Int = 0) {
        val cur = volumeFraction
        playbackEngine.setDefaultSlotVolume(cur)
        if (!playbackEngine.hasSlot(slotId)) return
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

    override fun copyToClipboard(label: String, text: String, sensitive: Boolean): Boolean =
        DesktopSensitiveClipboard.copy(text = text, sensitive = sensitive)

    override fun readClipboardText(): String = runCatching {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        val transferable = clipboard.getContents(null)
        if (transferable != null && transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) {
            transferable.getTransferData(DataFlavor.stringFlavor) as? String ?: ""
        } else {
            ""
        }
    }.getOrDefault("")

    private val localDocumentGrants = prefs?.let(::DesktopLocalDocumentGrants)

    // Same resolution the sync path uses (FileLocalDocumentOpener), so the editor only accepts a
    // playlist location that sync can actually read: an existing, readable regular file. Only called for
    // locations the user picked or typed in the source editor.
    override fun hasPersistedReadPermission(uriString: String): Boolean =
        FileLocalDocumentOpener.resolveReadableFile(uriString) != null

    // Called when the user saves a picked/typed local playlist: records it as user-chosen so a later backup restore
    // and open-time document check both honour it.
    override fun takePersistableReadPermission(uriString: String): Boolean {
        if (!hasPersistedReadPermission(uriString)) return false
        localDocumentGrants?.grant(uriString)
        return true
    }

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
            val snap = if (playbackEngine.hasSlot(0)) playbackEngine.acquireSlot(0).snapshotDiagnostics() else null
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

    // ==================== D-13: External player (mpv / VLC) ====================

    private suspend fun uiString(res: StringResource): String =
        getString(ComposeResourceStrings.environmentForTag(localeHost.activeLocaleTag()), res)

    private suspend fun toast(store: DialbirdStore, message: String, action: ToastAction? = null) {
        withContext(Dispatchers.Main) { store.showToast(message, action) }
    }

    internal fun canHandOffExternally(store: DialbirdStore): Boolean = store.uiState.value.let {
        !it.isMutationRestricted && ParentalGate.allowsExternalHandoff(it.effectiveParentRules)
    }

    /** Same gates as Android's MainViewModel: parental / mutation restriction and the one-time disclosure. */
    private fun externalHandOffGateMessage(store: DialbirdStore): (suspend () -> String)? = when {
        !canHandOffExternally(store) -> ({ store.strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED) })
        !DesktopExternalPlayer.DisclosureGate.allows(store.hasAcknowledgedExternalPlayerWarning()) ->
            ({ uiString(Res.string.err_external_disclosure_required) })
        else -> null
    }

    override fun openCurrentStreamInExternalPlayer(store: DialbirdStore) {
        val gate = externalHandOffGateMessage(store)
        val transportBlocked = store.uiState.value.singlePlayer.errorCode == PlaybackErrorCode.TRANSPORT_BLOCKED
        val target = store.activeTarget
        diagnosticsScope.launch {
            if (gate != null) {
                toast(store, gate())
                return@launch
            }
            if (transportBlocked) {
                toast(store, uiString(Res.string.err_external_insecure_creds))
                return@launch
            }
            val resolved = runSuspendCatching { store.resolveCurrentPlaybackRequestCandidates(target) }.getOrNull()
            if (store.activeTarget != target) return@launch
            val unresolved = store.strings.str(VmStringKey.ERR_EXTERNAL_URL_RESOLVE)
            if (resolved == null || resolved.first.isEmpty()) {
                if (store.uiState.value.singlePlayer.errorMessage == null) toast(store, unresolved)
                return@launch
            }
            handOffToExternalPlayer(store, resolved.first, resolved.second, unresolved, { store.activeTarget == target }) {
                store.pauseSinglePlayerIfPlaying()
            }
        }
    }

    override fun openChannelInExternalPlayer(store: DialbirdStore, channel: ChannelEntity) {
        val gate = externalHandOffGateMessage(store)
        val target = store.activeTarget
        diagnosticsScope.launch {
            if (gate != null) {
                toast(store, gate())
                return@launch
            }
            val unableToOpen = store.strings.str(VmStringKey.ERR_UNABLE_OPEN_CHANNEL)
            val candidates = runSuspendCatching {
                val authoritative = store.resolveAuthoritativeChannel(channel)
                val hydrated = if (authoritative.streamRef.isEmpty()) {
                    store.dbProvider().channelDao().getById(authoritative.channelId) ?: authoritative
                } else {
                    authoritative
                }
                if (!store.allowsChannelWithPrefs(hydrated)) return@launch
                val sp = store.uiState.value.singlePlayer
                val active = if (sp.isSinglePlayerOpen && sp.activeChannelId == hydrated.channelId) {
                    store.resolveCurrentPlaybackRequestCandidates(store.activeTarget)?.first
                } else {
                    null
                }
                (active ?: store.liveRequestCandidates(hydrated)) to hydrated.title
            }.getOrNull()
            if (candidates == null || candidates.first.isEmpty()) {
                toast(store, unableToOpen)
                return@launch
            }
            handOffToExternalPlayer(store, candidates.first, candidates.second, unableToOpen, { store.activeTarget == target }) {}
        }
    }

    /**
     * Builds the fallback "Copy URL" [ToastAction], always re-checking [canHandOffExternally] when invoked
     * so engaging Parental Controls / Kids lock after toast display cannot leak a captured stream URL (VP0-02).
     */
    internal fun createExternalCopyUrlAction(
        label: String,
        streamUrl: String,
        copiedMessage: String,
        parentalRequiredMessage: String,
        canHandOff: () -> Boolean,
        copyFn: (String, String, Boolean) -> Boolean = ::copyToClipboard,
        showToastFn: (String) -> Unit,
    ): ToastAction = ToastAction(label = label) {
        if (!canHandOff()) {
            showToastFn(parentalRequiredMessage)
        } else if (copyFn("Dialbird stream URL", streamUrl, true)) {
            showToastFn(copiedMessage)
        }
    }

    /**
     * Materializes the first candidate that passes the sender-side destination checks, then launches the stream
     * in mpv/VLC (routing credentialed HTTP streams through the local origin-bound proxy when supported).
     * With no player installed, or if it cannot be started, the user gets an explicit message plus a guarded
     * "Copy URL" action instead of a silent no-op.
     */
    private suspend fun handOffToExternalPlayer(
        store: DialbirdStore,
        candidates: List<ResolvedPlaybackRequest>,
        title: String,
        unresolvedMessage: String,
        targetStillCurrent: () -> Boolean,
        onLaunched: () -> Unit,
    ) {
        var selected: ResolvedPlaybackRequest? = null
        var lastBlock: DesktopExternalPlayer.Block? = null
        for (cand in candidates) {
            val mat = runSuspendCatching { cand.materializeAsync() }.getOrNull() ?: continue
            val block = DesktopExternalPlayer.validateDestination(mat)
            if (block == null) {
                selected = mat
                break
            }
            lastBlock = block
        }
        if (selected == null) {
            toast(
                store,
                when (lastBlock) {
                    DesktopExternalPlayer.Block.INVALID_STREAM -> uiString(Res.string.err_external_invalid_stream)
                    DesktopExternalPlayer.Block.INSECURE_CREDENTIALS -> uiString(Res.string.err_external_insecure_creds)
                    DesktopExternalPlayer.Block.BLOCKED_DESTINATION -> uiString(Res.string.cast_reject_dns_blocked)
                    null -> unresolvedMessage
                },
            )
            return
        }
        // Re-check after the (possibly slow) resolve: a parental lock may have engaged meanwhile.
        externalHandOffGateMessage(store)?.let { msg ->
            toast(store, msg())
            return
        }
        val player = DesktopExternalPlayer.discover(DesktopExternalPlayer.configuredPath(prefs))
        var restorePlayback: Boolean? = null
        suspend fun restoreLocalSession() = withContext(Dispatchers.Main) {
            val resume = restorePlayback ?: return@withContext
            if (targetStillCurrent() && canHandOffExternally(store) && store.uiState.value.singlePlayer.isSinglePlayerOpen) {
                store.retryCurrentStream(resumePlayback = resume)
            }
        }
        val launched = if (player != null) {
            val quota = selected.quota
            val prepared = runSuspendCatching {
                DesktopExternalPlayer.prepareLaunchCommand(
                    player = player,
                    request = selected,
                    title = title,
                    proxy = runCatching { playbackEngine.sharedOrOwnedPlaybackProxy() }.getOrNull(),
                )
            }.getOrNull()
            if (prepared == null) false else {
                // Release and acquire on the same owner thread. Stopping the raw mpv
                // slot alone would keep its watch lease on a one-stream subscription.
                val admitted = withContext(Dispatchers.Main) {
                    if (!targetStillCurrent() || externalHandOffGateMessage(store) != null) return@withContext false
                    if (quota == null || prepared.proxySessionUrl == null) return@withContext true
                    val single = store.uiState.value.singlePlayer
                    if (playbackEngine.hasSlot(0) && single.isSinglePlayerOpen) {
                        restorePlayback = !single.isPaused
                        onLaunched()
                        stopLeasedSlot()
                    }
                    val capacity = StreamCapacity.device
                    val acquired = capacity.watch(
                        owner = prepared,
                        quota = quota,
                        isAudible = { true },
                        pause = prepared.unregisterProxySession,
                    )
                    if (acquired) prepared.onUnregistered { capacity.release(prepared) }
                    acquired
                }
                if (!admitted || !targetStillCurrent()) {
                    prepared.unregisterProxySession()
                    restoreLocalSession()
                    if (targetStillCurrent()) toast(store, uiString(Res.string.err_external_unavailable))
                    return
                }
                DesktopExternalPlayer.launchPrepared(prepared)
            }
        } else {
            false
        }
        if (launched) {
            withContext(Dispatchers.Main) { if (targetStillCurrent()) onLaunched() }
            return
        }
        restoreLocalSession()
        val streamUrl = selected.url.trim()
        val copiedMessage = uiString(Res.string.external_player_url_copied)
        val parentalRequiredMessage = store.strings.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
        val copyAction = createExternalCopyUrlAction(
            label = uiString(Res.string.external_player_copy_url),
            streamUrl = streamUrl,
            copiedMessage = copiedMessage,
            parentalRequiredMessage = parentalRequiredMessage,
            canHandOff = { canHandOffExternally(store) },
            showToastFn = store::showToast,
        )
        toast(
            store,
            uiString(if (player == null) Res.string.err_external_player_not_found_desktop else Res.string.err_external_unavailable),
            copyAction,
        )
    }

    override fun readAssetText(assetPath: String): String =
        readBundledResourceText(assetPath).orEmpty()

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
            OssComponent("libbluray (LGPL-2.1-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("libudfread (LGPL-2.1-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("FriBidi (LGPL-2.1-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("LAME / libmp3lame (LGPL-2.0-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("libssh (LGPL-2.1-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("libsoxr (LGPL-2.1-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("OpenAL Soft / openal-soft (LGPL-2.0-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("libiconv (LGPL-2.1-or-later, bundled with libmpv)", OssLicense.LGPL_2_1),
            OssComponent("libass (ISC, bundled with libmpv)", OssLicense.ISC),
            OssComponent("FreeType (FreeType License / FTL, bundled with libmpv)", OssLicense.BSD_3),
            OssComponent("Fontconfig (MIT-style, bundled with libmpv)", OssLicense.MIT),
            OssComponent("HarfBuzz (Old MIT, bundled with libmpv)", OssLicense.MIT),
            OssComponent("Expat (MIT, bundled with libmpv)", OssLicense.MIT),
            OssComponent("libunibreak (zlib/libpng permissive, bundled with libmpv)", OssLicense.MIT),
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

        /** Classpath prefix for assets shared with Android (copied from android/app/src/main/assets at build time). */
        internal const val SHARED_ASSET_PREFIX = "dialbird/"

        private val SAFE_SEGMENT_RE = Regex("""^[A-Za-z0-9._-]+$""")
        private val ALLOWED_TOP_LEVEL_ASSETS = setOf(
            "lan_editor.html",
            "default_sports_config.json",
        )
        private val ALLOWED_LICENSE_EXTENSIONS = setOf(".txt", ".json")

        /**
         * Strict allow-list & path-traversal validator for bundled desktop resources (VP1-DSK-01).
         * Rejects `..`, `\`, `:`, control characters, empty segments, and any path outside the
         * known bundled roots (`lan_editor.html`, `default_sports_config.json`, `dialbird/<asset>`, `licenses/<file>.{txt,json}`).
         */
        internal fun sanitizeBundledResourcePath(assetPath: String): String? {
            if (assetPath.isEmpty() || assetPath.length > 256) return null
            if (assetPath.any { it.code < 0x20 || it == '\u007F' || it == '\\' || it == ':' }) return null
            val clean = assetPath.trimStart('/')
            if (clean.isEmpty() || clean.endsWith('/') || ".." in clean || "//" in clean) return null
            val segments = clean.split('/')
            if (segments.any { it.isEmpty() || it == "." || it == ".." || !SAFE_SEGMENT_RE.matches(it) }) {
                return null
            }
            return when (segments.size) {
                1 -> clean.takeIf { it in ALLOWED_TOP_LEVEL_ASSETS }
                2 -> when (segments[0]) {
                    "dialbird" -> clean.takeIf { segments[1] in ALLOWED_TOP_LEVEL_ASSETS }
                    "licenses" -> clean.takeIf {
                        val lower = segments[1].lowercase(Locale.ROOT)
                        ALLOWED_LICENSE_EXTENSIONS.any { ext -> lower.endsWith(ext) }
                    }
                    else -> null
                }
                else -> null
            }
        }

        /**
         * Reads a bundled text resource (classpath first, then validated folders next to the packaged executable).
         * Shared Android assets such as `lan_editor.html` are also looked up under [SHARED_ASSET_PREFIX].
         * Returns null when the resource is missing, disallowed, symlinked, escapes its base directory, or empty.
         */
        fun readBundledResourceText(assetPath: String): String? {
            val selfDir = ProcessHandle.current().info().command().orElse(null)?.let(::File)?.parentFile
            val baseDirs = listOfNotNull(
                selfDir,
                selfDir?.resolve("resources"),
                selfDir?.resolve("app"),
                selfDir?.parentFile?.resolve("app"),
                selfDir?.parentFile?.resolve("app")?.resolve("resources"),
                selfDir?.parentFile?.resolve("Resources"),
                selfDir?.parentFile?.resolve("lib")?.resolve("app"),
            )
            return readBundledResourceTextFromDirs(
                assetPath = assetPath,
                baseDirs = baseDirs,
                allowClasspath = true,
            )
        }

        internal fun readBundledResourceTextFromDirs(
            assetPath: String,
            baseDirs: List<File>,
            allowClasspath: Boolean = true,
        ): String? {
            val clean = sanitizeBundledResourcePath(assetPath) ?: return null
            val names = if (clean.startsWith(SHARED_ASSET_PREFIX)) {
                listOf(clean)
            } else {
                listOf(clean, SHARED_ASSET_PREFIX + clean)
            }
            // Packagers write platform-specific native inventory and replacement
            // instructions next to the executable. The shared JAR has Windows defaults.
            if (clean == "licenses/THIRD-PARTY-NOTICES.txt") {
                for (base in baseDirs) {
                    val staged = readContainedRegularFile(base, clean.split('/'))
                    if (!staged.isNullOrEmpty()) return staged
                }
            }
            if (allowClasspath) {
                val loader = WindowsPlatformUiBridge::class.java.classLoader
                for (name in names) {
                    val fromClasspath = runCatching {
                        loader.getResourceAsStream(name)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    }.getOrNull()
                    if (!fromClasspath.isNullOrEmpty()) return fromClasspath
                }
            }

            // Packaged app-image fallback next to executable (`licenses/...`, `app/licenses/...`, `Resources/...`, `lib/app/...`)
            for (name in names) {
                val relParts = name.split('/')
                for (baseDir in baseDirs) {
                    val content = readContainedRegularFile(baseDir, relParts)
                    if (!content.isNullOrEmpty()) return content
                }
            }
            return null
        }

        private fun readContainedRegularFile(baseDir: File, relParts: List<String>): String? = runCatching {
            if (!baseDir.isDirectory) return null
            val baseCanon: Path = baseDir.toPath().toRealPath()
            var cursor: Path = baseCanon
            for (part in relParts) {
                cursor = cursor.resolve(part)
                if (!Files.exists(cursor) || Files.isSymbolicLink(cursor)) return null
            }
            if (!Files.isRegularFile(cursor)) return null
            val candidateCanon = cursor.toRealPath()
            if (!candidateCanon.startsWith(baseCanon)) return null
            Files.readString(candidateCanon, StandardCharsets.UTF_8)
        }.getOrNull()
    }
}
