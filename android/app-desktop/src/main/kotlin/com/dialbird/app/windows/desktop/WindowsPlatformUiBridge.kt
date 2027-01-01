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
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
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
import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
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
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

internal object Win32WindowStyle {
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 = 19

    internal const val COINIT_APARTMENTTHREADED = 0x2
    internal const val COINIT_DISABLE_OLE1DDE = 0x4
    internal const val CLSCTX_INPROC_SERVER = 0x1
    internal const val FOS_NOCHANGEDIR = 0x00000008
    internal const val FOS_PICKFOLDERS = 0x00000020
    internal const val FOS_FORCEFILESYSTEM = 0x00000040
    internal const val FOS_PATHMUSTEXIST = 0x00000800
    internal const val FOS_FILEMUSTEXIST = 0x00001000
    internal const val SIGDN_FILESYSPATH = 0x80058000.toInt()
    internal const val S_OK = 0
    internal const val S_FALSE = 1
    internal const val HRESULT_ERROR_CANCELLED = 0x800704C7.toInt()

    private const val CLSID_FILE_OPEN_DIALOG = "{DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7}"
    private const val IID_IFILE_OPEN_DIALOG = "{D57C7288-D4AD-4768-BE02-9D969532D960}"
    private const val IID_ISHELL_ITEM = "{43826D1E-E718-42EE-BC55-A1E261C37BFE}"

    // COM vtable slots (IUnknown=0..2, IModalWindow=3, IFileDialog=4..26, IShellItem=3..5).
    private const val VT_RELEASE = 2
    private const val VT_SHOW = 3
    private const val VT_SET_OPTIONS = 9
    private const val VT_GET_OPTIONS = 10
    private const val VT_SET_FOLDER = 12
    private const val VT_SET_TITLE = 17
    private const val VT_GET_RESULT = 20
    private const val VT_SHELL_ITEM_GET_DISPLAY_NAME = 5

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

    private interface Ole32Com : StdCallLibrary {
        fun CoInitializeEx(pvReserved: Pointer?, dwCoInit: Int): Int
        fun CoUninitialize()
        fun CoCreateInstance(
            rclsid: Guid.GUID,
            pUnkOuter: Pointer?,
            dwClsContext: Int,
            riid: Guid.GUID,
            ppv: PointerByReference,
        ): Int
        fun CoTaskMemFree(pv: Pointer?)

        companion object {
            val INSTANCE: Ole32Com? by lazy {
                if (!Platform.isWindows()) null
                else runCatching { Native.load("ole32", Ole32Com::class.java) }.getOrNull()
            }
        }
    }

    private interface Shell32Com : StdCallLibrary {
        fun SHCreateItemFromParsingName(
            pszPath: WString,
            pbc: Pointer?,
            riid: Guid.GUID,
            ppv: PointerByReference,
        ): Int

        companion object {
            val INSTANCE: Shell32Com? by lazy {
                if (!Platform.isWindows()) null
                else runCatching { Native.load("shell32", Shell32Com::class.java) }.getOrNull()
            }
        }
    }

    internal data class ComFolderPickOutcome(
        val completed: Boolean,
        val selectedFile: File?,
    )

    internal interface Win32FolderDialogBridge {
        fun pickFolder(initialDir: File?, title: String, ownerHwnd: Long?): ComFolderPickOutcome
    }

    internal interface Win32FileDialogBridge {
        fun pickFile(initialDir: File?, title: String, ownerHwnd: Long?): ComFolderPickOutcome
    }

    fun applyTitlebarTheme(window: Window?, isDark: Boolean) {
        if (!Platform.isWindows() || window == null || !window.isDisplayable) return
        val hwnd = runCatching { Native.getWindowPointer(window) }.getOrNull() ?: return
        val dwm = Dwmapi.INSTANCE ?: return
        val flag = IntByReference(if (isDark) 1 else 0)
        var hr = dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, flag, 4)
        if (hr != 0) {
            hr = dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, flag, 4)
        }
        if (hr == 0) {
            // Repaint the non-client frame without stealing focus, changing its z-order or resizing video.
            User32.INSTANCE.SetWindowPos(
                HWND(hwnd), null, 0, 0, 0, 0,
                WinUser.SWP_FRAMECHANGED or WinUser.SWP_NOSIZE or WinUser.SWP_NOMOVE or
                    WinUser.SWP_NOACTIVATE or WinUser.SWP_NOZORDER or WinUser.SWP_NOOWNERZORDER,
            )
        }
    }

    fun isSystemDarkMode(): Boolean = DesktopOsDarkModeMonitor.isSystemDarkMode()

    internal fun requiredFolderDialogOptions(existingOptions: Int = 0): Int =
        existingOptions or FOS_PICKFOLDERS or FOS_FORCEFILESYSTEM or FOS_PATHMUSTEXIST or FOS_NOCHANGEDIR

    internal fun requiredFileDialogOptions(existingOptions: Int = 0): Int =
        (existingOptions and FOS_PICKFOLDERS.inv()) or
            FOS_FORCEFILESYSTEM or
            FOS_PATHMUSTEXIST or
            FOS_FILEMUSTEXIST or
            FOS_NOCHANGEDIR

    internal fun interpretDialogShowHresult(showHr: Int, selectedPath: String?): ComFolderPickOutcome = when {
        showHr == HRESULT_ERROR_CANCELLED -> ComFolderPickOutcome(completed = true, selectedFile = null)
        showHr < 0 -> ComFolderPickOutcome(completed = false, selectedFile = null)
        else -> {
            val clean = selectedPath?.trim()?.takeIf { it.isNotEmpty() }
            ComFolderPickOutcome(completed = clean != null, selectedFile = clean?.let(::File))
        }
    }

    private fun vcall(obj: Pointer, index: Int, vararg args: Any?): Int {
        val vtbl = obj.getPointer(0L)
        val fn = Function.getFunction(vtbl.getPointer(index.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
        return fn.invokeInt(arrayOf<Any?>(obj, *args))
    }

    private fun releaseCom(obj: Pointer?) {
        if (obj != null) runCatching { vcall(obj, VT_RELEASE) }
    }

    private fun runComOpenDialog(
        initialDir: File?,
        title: String,
        ownerHwnd: Long?,
        pickFolders: Boolean,
        threadName: String,
    ): ComFolderPickOutcome {
        val ole32 = Ole32Com.INSTANCE ?: return ComFolderPickOutcome(completed = false, selectedFile = null)
        val shell32 = Shell32Com.INSTANCE
        val resultRef = AtomicReference(ComFolderPickOutcome(completed = false, selectedFile = null))
        val staThread = Thread({
            var coInitialized = false
            var dialogPtr: Pointer? = null
            var initialItemPtr: Pointer? = null
            var resultItemPtr: Pointer? = null
            var pathPtr: Pointer? = null
            try {
                val initHr = ole32.CoInitializeEx(null, COINIT_APARTMENTTHREADED or COINIT_DISABLE_OLE1DDE)
                if (initHr == S_OK || initHr == S_FALSE) {
                    coInitialized = true
                } else if (initHr < 0) {
                    return@Thread
                }
                val dlgOut = PointerByReference()
                val createHr = ole32.CoCreateInstance(
                    Guid.GUID.fromString(CLSID_FILE_OPEN_DIALOG),
                    null,
                    CLSCTX_INPROC_SERVER,
                    Guid.GUID.fromString(IID_IFILE_OPEN_DIALOG),
                    dlgOut,
                )
                dialogPtr = dlgOut.value
                if (createHr < 0 || dialogPtr == null) return@Thread

                val optionsRef = IntByReference(0)
                vcall(dialogPtr, VT_GET_OPTIONS, optionsRef)
                val nextOpts = if (pickFolders) {
                    requiredFolderDialogOptions(optionsRef.value)
                } else {
                    requiredFileDialogOptions(optionsRef.value)
                }
                val setOptHr = vcall(dialogPtr, VT_SET_OPTIONS, nextOpts)
                if (setOptHr < 0) return@Thread

                vcall(dialogPtr, VT_SET_TITLE, WString(title))

                if (shell32 != null && initialDir != null && initialDir.isDirectory) {
                    val initOut = PointerByReference()
                    val itemHr = shell32.SHCreateItemFromParsingName(
                        WString(initialDir.absolutePath),
                        null,
                        Guid.GUID.fromString(IID_ISHELL_ITEM),
                        initOut,
                    )
                    initialItemPtr = initOut.value
                    if (itemHr >= 0 && initialItemPtr != null) {
                        vcall(dialogPtr, VT_SET_FOLDER, initialItemPtr)
                    }
                }

                val hwndPtr = ownerHwnd?.takeIf { it != 0L }?.let(::Pointer)
                val showHr = vcall(dialogPtr, VT_SHOW, hwndPtr)
                if (showHr == HRESULT_ERROR_CANCELLED) {
                    resultRef.set(ComFolderPickOutcome(completed = true, selectedFile = null))
                    return@Thread
                }
                if (showHr < 0) return@Thread

                val resItemOut = PointerByReference()
                val getResHr = vcall(dialogPtr, VT_GET_RESULT, resItemOut)
                resultItemPtr = resItemOut.value
                if (getResHr < 0 || resultItemPtr == null) return@Thread

                val pathOut = PointerByReference()
                val dispHr = vcall(resultItemPtr, VT_SHELL_ITEM_GET_DISPLAY_NAME, SIGDN_FILESYSPATH, pathOut)
                pathPtr = pathOut.value
                if (dispHr < 0 || pathPtr == null) return@Thread

                val selectedPath = pathPtr.getWideString(0L)
                resultRef.set(interpretDialogShowHresult(showHr, selectedPath))
            } catch (_: Throwable) {
                resultRef.set(ComFolderPickOutcome(completed = false, selectedFile = null))
            } finally {
                pathPtr?.let { runCatching { ole32.CoTaskMemFree(it) } }
                releaseCom(resultItemPtr)
                releaseCom(initialItemPtr)
                releaseCom(dialogPtr)
                if (coInitialized) {
                    runCatching { ole32.CoUninitialize() }
                }
            }
        }, threadName).apply {
            isDaemon = true
        }
        staThread.start()
        try {
            staThread.join()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ComFolderPickOutcome(completed = true, selectedFile = null)
        }
        return resultRef.get()
    }

    private val jnaComFolderDialogBridge = object : Win32FolderDialogBridge {
        override fun pickFolder(initialDir: File?, title: String, ownerHwnd: Long?): ComFolderPickOutcome =
            runComOpenDialog(
                initialDir = initialDir,
                title = title,
                ownerHwnd = ownerHwnd,
                pickFolders = true,
                threadName = "dialbird-win32-folder-picker",
            )
    }

    private val jnaComFileDialogBridge = object : Win32FileDialogBridge {
        override fun pickFile(initialDir: File?, title: String, ownerHwnd: Long?): ComFolderPickOutcome =
            runComOpenDialog(
                initialDir = initialDir,
                title = title,
                ownerHwnd = ownerHwnd,
                pickFolders = false,
                threadName = "dialbird-win32-file-picker",
            )
    }

    internal fun pickDirectoryWindowsCom(
        initialDir: File?,
        title: String,
        ownerHwnd: Long?,
        bridge: Win32FolderDialogBridge = jnaComFolderDialogBridge,
    ): ComFolderPickOutcome = runCatching {
        bridge.pickFolder(initialDir, title, ownerHwnd)
    }.getOrDefault(ComFolderPickOutcome(completed = false, selectedFile = null))

    internal fun pickFileWindowsCom(
        initialDir: File?,
        title: String,
        ownerHwnd: Long?,
        bridge: Win32FileDialogBridge = jnaComFileDialogBridge,
    ): ComFolderPickOutcome = runCatching {
        bridge.pickFile(initialDir, title, ownerHwnd)
    }.getOrDefault(ComFolderPickOutcome(completed = false, selectedFile = null))

    fun pickDirectoryNative(
        initialDir: File?,
        dialogTitle: String = DesktopTrayAndDialogStrings.forLanguageTag("en").selectDvrFolderTitle,
        owner: Window? = null,
    ): File? {
        if (GraphicsEnvironment.isHeadless()) return null
        val effectiveTitle = dialogTitle.ifBlank {
            DesktopTrayAndDialogStrings.forLanguageTag("en").selectDvrFolderTitle
        }
        val resolveOwner = java.util.concurrent.FutureTask<Pair<Window?, Long?>> {
            val active = owner?.takeIf { it.isShowing }
                ?: KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow?.takeIf { it.isShowing }
                ?: Window.getWindows().firstOrNull { it.isShowing && it.isActive }
                ?: Window.getWindows().firstOrNull { it.isShowing }
            val hwnd = if (Platform.isWindows() && active != null) {
                runCatching { Pointer.nativeValue(Native.getWindowPointer(active)) }.getOrNull()?.takeIf { it != 0L }
            } else null
            active to hwnd
        }
        if (SwingUtilities.isEventDispatchThread()) resolveOwner.run() else SwingUtilities.invokeAndWait(resolveOwner)
        val (activeOwner, ownerHwnd) = resolveOwner.get()
        if (Platform.isWindows()) {
            val outcome = pickDirectoryWindowsCom(
                initialDir = initialDir,
                title = effectiveTitle,
                ownerHwnd = ownerHwnd,
            )
            if (outcome.completed) return outcome.selectedFile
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

    fun pickMediaFileNative(
        initialDir: File?,
        dialogTitle: String = "Select local video file",
        owner: Window? = null,
    ): File? {
        if (GraphicsEnvironment.isHeadless()) return null
        val effectiveTitle = dialogTitle.ifBlank { "Select local video file" }
        val resolveOwner = java.util.concurrent.FutureTask<Pair<Window?, Long?>> {
            val active = owner?.takeIf { it.isShowing }
                ?: KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow?.takeIf { it.isShowing }
                ?: Window.getWindows().firstOrNull { it.isShowing && it.isActive }
                ?: Window.getWindows().firstOrNull { it.isShowing }
            val hwnd = if (Platform.isWindows() && active != null) {
                runCatching { Pointer.nativeValue(Native.getWindowPointer(active)) }.getOrNull()?.takeIf { it != 0L }
            } else null
            active to hwnd
        }
        if (SwingUtilities.isEventDispatchThread()) resolveOwner.run() else SwingUtilities.invokeAndWait(resolveOwner)
        val (activeOwner, ownerHwnd) = resolveOwner.get()
        if (Platform.isWindows()) {
            val outcome = pickFileWindowsCom(
                initialDir = initialDir,
                title = effectiveTitle,
                ownerHwnd = ownerHwnd,
            )
            if (outcome.completed) return outcome.selectedFile
        }
        var chosen: File? = null
        val showChooser = {
            val chooser = JFileChooser(initialDir).apply {
                fileSelectionMode = JFileChooser.FILES_ONLY
                isMultiSelectionEnabled = false
                setDialogTitle(effectiveTitle)
                fileFilter = javax.swing.filechooser.FileNameExtensionFilter(
                    "Video files",
                    "mp4", "m4v", "mkv", "mov", "avi", "ts", "m2ts", "webm", "mpg", "mpeg", "wmv", "flv",
                )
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

    private val preferenceWriter = localeHost.preferenceWriter
    private val diagnosticsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Main-thread window handoff. Fire only after an external process actually starts. */
    internal var onExternalPlayerStarted: (() -> Unit)? = null
    private val activeSavedPlayers = CopyOnWriteArraySet<WindowsSavedRecordingPlayer>()
    @Volatile private var savedVideoHidden = false

    fun setSavedVideoHidden(hidden: Boolean) {
        savedVideoHidden = hidden
        activeSavedPlayers.forEach { it.engine.setBackgroundAudioOnly(hidden) }
    }

    /** M246: Tracks active saved-recording players so desktop volume and mute changes apply live. */
    fun registerSavedRecordingPlayer(player: WindowsSavedRecordingPlayer) {
        activeSavedPlayers.add(player)
        if (savedVideoHidden) player.engine.setBackgroundAudioOnly(true)
        player.setVolume(volumeFraction)
        player.setMuted(volumeFraction <= 0.001f)
    }

    fun unregisterSavedRecordingPlayer(player: WindowsSavedRecordingPlayer) {
        activeSavedPlayers.remove(player)
    }

    override fun close() {
        onExternalPlayerStarted = null
        activeSavedPlayers.clear()
        diagnosticsScope.cancel()
        localeHost.close()
    }

    override val recordingRequiresAwakeHost: Boolean = Platform.isLinux() || Platform.isMac()
    override val versionName: String = DialbirdBuildConstants.VERSION_NAME

    @Volatile
    private var volumeFraction: Float =
        ((prefs?.getInt(PREF_DESKTOP_VOLUME_PERCENT, 100) ?: 100).coerceIn(0, 100)) / 100f

    override fun getMediaVolumeFraction(): Float = volumeFraction

    private var lastAudibleVolume = volumeFraction.takeIf { it > 0.001f } ?: 0.5f

    override fun setMediaVolumeFraction(fraction: Float) {
        setVolume(fraction, includeSavedPlayers = true)
    }

    private fun setVolume(fraction: Float, includeSavedPlayers: Boolean) {
        val clamped = clampVolumeFraction(fraction)
        volumeFraction = clamped
        if (clamped > 0.001f) lastAudibleVolume = clamped
        playbackEngine.setDefaultSlotVolume(clamped)
        val percent = (clamped * 100f).roundToInt().coerceIn(0, 100)
        if (prefs != null) preferenceWriter.queue(PREF_DESKTOP_VOLUME_PERCENT, 150) {
            prefs.edit { putInt(PREF_DESKTOP_VOLUME_PERCENT, percent) }
        }
        val muted = clamped <= 0.001f
        if (includeSavedPlayers) activeSavedPlayers.forEach { sp ->
            sp.setVolume(clamped)
            sp.setMuted(muted)
        }
        val activeSlots = playbackEngine.slots.value
        val focusedAudioSlot = playbackEngine.focusedAudioSlotId()
        activeSlots.forEach { (slotId, slotState) ->
            // A zero global volume already silences the mixer. Do not latch it into per-tile mute.
            if (!muted && (!slotState.isMultiView || slotId == focusedAudioSlot)) {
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

    /** Mute changes the mixer's mute bit only. Each tile keeps its own gain and other players keep their state. */
    fun toggleMuteSlot(slotId: Int = 0): Boolean {
        playbackEngine.acquireSlot(slotId)
        if (volumeFraction <= 0.001f) {
            setVolume(lastAudibleVolume, includeSavedPlayers = false)
            playbackEngine.setSlotMute(slotId, false)
            return false
        }
        val nextMute = !playbackEngine.getSlotMute(slotId)
        playbackEngine.setSlotMute(slotId, nextMute)
        return nextMute
    }

    fun toggleSavedPlayerMute(): Boolean? {
        val player = activeSavedPlayers.lastOrNull() ?: return null
        if (volumeFraction <= 0.001f) {
            setVolume(lastAudibleVolume, includeSavedPlayers = false)
            player.setVolume(lastAudibleVolume)
            player.setMuted(false)
            return false
        }
        return player.toggleMuted()
    }

    /**
     * Applies the current persisted volume & mute state to [slotId] (e.g. when a new slot opens).
     * Avoids eagerly allocating [slotId] at startup before playback begins (VP2-DSK-05).
     */
    fun syncSlotVolume(slotId: Int = 0) {
        val cur = volumeFraction
        playbackEngine.setDefaultSlotVolume(cur)
        if (!playbackEngine.hasSlot(slotId)) return
        playbackEngine.acquireSlot(slotId).setVolume(cur)
    }

    override fun activeLocale(): Locale =
        DialbirdLocales.resolveLocaleForTag(localeHost.activeLocaleTag())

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
            val summary = PlaybackDiagnosticsClipboardFormatter.formatRedactedSummary(
                appVersion = versionName,
                category = category,
                errorCode = sp.errorCode,
                httpStatusCode = sp.lastFailureHttpCode,
                errorSummary = sp.errorMessage,
                diag = snap,
                fallbackDecoderMode = (sp.videoDecoderOverride ?: st.videoDecoderMode).name,
                audioOutputMode = st.audioOutputMode.name,
                loudnessMode = st.broadcastLoudnessMode.name,
                redactor = store.storePlatform::redactDiagnosticText,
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
            withContext(Dispatchers.Main) {
                if (targetStillCurrent()) {
                    onExternalPlayerStarted?.invoke()
                    onLaunched()
                }
            }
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

    /** G01: Native read-only folder chooser for Local Media libraries (separate from writable DVR folder picker). */
    fun pickLocalMediaFolder(owner: Window? = null, initialDir: File? = null): File? {
        if (GraphicsEnvironment.isHeadless()) return null
        val startDir = initialDir?.takeIf { it.isDirectory } ?: defaultUserMediaDir()
        return Win32WindowStyle.pickDirectoryNative(startDir, "Select local media folder", owner)
    }

    /** G01: Native read-only single-file chooser for Local Media playback (separate from writable DVR folder picker). */
    fun pickLocalMediaFile(owner: Window? = null, initialDir: File? = null): File? {
        if (GraphicsEnvironment.isHeadless()) return null
        val startDir = initialDir?.takeIf { it.isDirectory } ?: defaultUserMediaDir()
        return Win32WindowStyle.pickMediaFileNative(startDir, "Select local media file", owner)
    }

    private fun defaultUserMediaDir(): File? =
        System.getProperty("user.home")
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?.takeIf { it.isDirectory }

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
            "lan_remote.html",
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
