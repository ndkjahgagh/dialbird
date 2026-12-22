package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import coil3.request.ImageRequest
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_open_file
import com.dialbird.shared.ui.generated.resources.common_save
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.io.File
import java.io.FilenameFilter
import java.nio.file.StandardCopyOption
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

val LocalDesktopPrimaryWindow = androidx.compose.runtime.staticCompositionLocalOf<java.awt.Window?> { null }

actual object PlatformSystemInfo {
    actual val osLabel: String get() = desktopOsLabel(
        osName = System.getProperty("os.name"),
        osVersion = System.getProperty("os.version"),
        javaVersion = System.getProperty("java.version"),
    )
    actual val sdkInt: Int get() = 0
    actual fun elapsedRealtimeMs(): Long = System.nanoTime() / 1_000_000L
}

actual object PlatformLogging {
    actual fun warn(tag: String, message: String) {
        System.err.println("W/$tag: $message")
    }
}

private class JvmBackEntry(
    var enabled: Boolean,
    var onBack: () -> Unit,
)

private class JvmBackRegistry {
    private val stack = ArrayList<JvmBackEntry>()

    fun register(entry: JvmBackEntry) {
        stack.add(entry)
    }

    fun unregister(entry: JvmBackEntry) {
        stack.remove(entry)
    }

    fun hasEnabled(): Boolean = stack.any { it.enabled }

    fun dispatchBack(): Boolean {
        val target = stack.lastOrNull { it.enabled } ?: return false
        resetJvmBackKeyRepeatState()
        target.onBack()
        return true
    }
}

private val LocalJvmBackRegistry = staticCompositionLocalOf<JvmBackRegistry?> { null }

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) {
    val registry = LocalJvmBackRegistry.current ?: return
    val latestOnBack by rememberUpdatedState(onBack)
    val entry = remember { JvmBackEntry(enabled) { latestOnBack() } }
    SideEffect {
        entry.enabled = enabled
        entry.onBack = { latestOnBack() }
    }
    DisposableEffect(registry, entry) {
        registry.register(entry)
        onDispose { registry.unregister(entry) }
    }
}

@Composable
actual fun ProvidePlatformBackHost(content: @Composable () -> Unit) {
    val registry = remember { JvmBackRegistry() }
    DisposableEffect(registry) {
        onDispose { resetJvmKeyRepeatState() }
    }
    CompositionLocalProvider(LocalJvmBackRegistry provides registry) {
        content()
    }
}

private class JvmBackArmState(var armed: Boolean = false)

actual fun Modifier.dialbirdPlatformBackDispatch(): Modifier = composed {
    val registry = LocalJvmBackRegistry.current
    if (registry == null) {
        this
    } else {
        val backArmState = remember { JvmBackArmState() }
        onPreviewKeyEvent { ev ->
            observeJvmKeyUp(ev)
            if (!ev.isBackOrEscapeKey()) return@onPreviewKeyEvent false
            val repeatCount = ev.dialbirdRepeatCount
            when (ev.type) {
                KeyEventType.KeyDown -> {
                    if (registry.hasEnabled()) {
                        if (repeatCount == 0) backArmState.armed = true
                        true
                    } else {
                        backArmState.armed = false
                        false
                    }
                }
                KeyEventType.KeyUp -> {
                    val shouldDispatch = backArmState.armed
                    backArmState.armed = false
                    if (shouldDispatch && !ev.dialbirdIsCanceled) {
                        registry.dispatchBack()
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }
}

internal actual fun Modifier.desktopTvDpadFocusFallback(enabled: Boolean): Modifier = composed {
    if (!enabled) {
        this
    } else {
        val focusManager = LocalFocusManager.current
        onKeyEvent { ev ->
            if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
            val dir = when {
                ev.isDpadUpKey() -> FocusDirection.Up
                ev.isDpadDownKey() -> FocusDirection.Down
                ev.isDpadLeftKey() -> FocusDirection.Left
                ev.isDpadRightKey() -> FocusDirection.Right
                else -> null
            } ?: return@onKeyEvent false
            focusManager.moveFocus(dir)
        }
    }
}

/** H38: Reference-counted keep-awake registry so saved-recording dialogs inhibit desktop display/system sleep. */
object DesktopKeepAwakeRegistry {
    private val _activeCount = kotlinx.coroutines.flow.MutableStateFlow(0)
    val activeCount: kotlinx.coroutines.flow.StateFlow<Int> = _activeCount

    fun acquire() {
        _activeCount.value = _activeCount.value + 1
    }

    fun release() {
        _activeCount.value = (_activeCount.value - 1).coerceAtLeast(0)
    }
}

@Composable
actual fun PlatformDialogWindowEffect(
    secure: Boolean,
    keepScreenOn: Boolean,
    immersiveBars: Boolean,
) {
    androidx.compose.runtime.DisposableEffect(keepScreenOn) {
        if (keepScreenOn) {
            DesktopKeepAwakeRegistry.acquire()
        }
        onDispose {
            if (keepScreenOn) {
                DesktopKeepAwakeRegistry.release()
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun rememberPlatformDialogBoundsPx(): Pair<Int, Int> {
    val size = LocalWindowInfo.current.containerSize
    return if (size.width > 0 && size.height > 0) size.width to size.height else 1280 to 720
}

@Composable
actual fun PlatformDialogDecorEffect() = Unit

@Composable
actual fun rememberEnsureHostFocus(): () -> Unit = remember { {} }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun rememberViewportHeightDp(): Int {
    val size = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    return if (size.height > 0) with(density) { size.height.toDp().value.toInt() } else 720
}

@Composable
actual fun rememberPlatformFoldingState(): PlatformFoldingState? = null

@Composable
actual fun rememberAccessibilityRecommendedTimeoutMs(desiredMs: Int): Long = desiredMs.toLong()

@Composable
actual fun PlatformLifecycleObserver(
    onResume: () -> Unit,
    onStop: () -> Unit,
) {
    val latestOnResume by rememberUpdatedState(onResume)
    val latestOnStop by rememberUpdatedState(onStop)
    LaunchedEffect(Unit) {
        latestOnResume()
    }
    val window = LocalDesktopPrimaryWindow.current
    DisposableEffect(window) {
        val focusResetListener = object : java.awt.event.WindowAdapter() {
            override fun windowLostFocus(event: java.awt.event.WindowEvent) {
                resetJvmKeyRepeatState()
            }

            override fun windowDeactivated(event: java.awt.event.WindowEvent) {
                resetJvmKeyRepeatState()
            }
        }
        val listener = object : java.awt.event.WindowAdapter() {
            override fun windowIconified(event: java.awt.event.WindowEvent) = latestOnStop()
            override fun windowClosing(event: java.awt.event.WindowEvent) = latestOnStop()
            override fun windowDeiconified(event: java.awt.event.WindowEvent) = latestOnResume()
        }
        // M162: Track AWT componentShown/componentHidden so close-to-tray + restore resumes/stops cleanly.
        val componentListener = object : java.awt.event.ComponentAdapter() {
            override fun componentShown(event: java.awt.event.ComponentEvent) {
                if (window !is java.awt.Frame || (window.extendedState and java.awt.Frame.ICONIFIED) == 0) {
                    latestOnResume()
                }
            }

            override fun componentHidden(event: java.awt.event.ComponentEvent) {
                latestOnStop()
            }
        }
        window?.addWindowFocusListener(focusResetListener)
        window?.addWindowListener(listener)
        window?.addComponentListener(componentListener)
        onDispose {
            window?.removeWindowFocusListener(focusResetListener)
            window?.removeWindowListener(listener)
            window?.removeComponentListener(componentListener)
        }
    }
}

@Composable
actual fun PlatformRepeatWhileStarted(
    key1: Any?,
    key2: Any?,
    key3: Any?,
    block: suspend () -> Unit,
) {
    val latestBlock by rememberUpdatedState(block)
    val window = LocalDesktopPrimaryWindow.current
    val startedFlow = remember(window) {
        val initiallyActive = when (window) {
            is java.awt.Frame -> window.isVisible && (window.extendedState and java.awt.Frame.ICONIFIED) == 0
            is java.awt.Window -> window.isVisible
            else -> true
        }
        MutableStateFlow(initiallyActive)
    }
    DisposableEffect(window, startedFlow) {
        if (window == null) {
            startedFlow.value = true
            return@DisposableEffect onDispose { }
        }
        val listener = object : java.awt.event.WindowAdapter() {
            override fun windowOpened(event: java.awt.event.WindowEvent) {
                startedFlow.value = window.isVisible &&
                    (window !is java.awt.Frame || (window.extendedState and java.awt.Frame.ICONIFIED) == 0)
            }

            override fun windowDeiconified(event: java.awt.event.WindowEvent) {
                startedFlow.value = window.isVisible
            }

            override fun windowIconified(event: java.awt.event.WindowEvent) {
                startedFlow.value = false
            }

            override fun windowClosed(event: java.awt.event.WindowEvent) {
                startedFlow.value = false
            }
        }
        // M162: Track componentShown/componentHidden so PlatformRepeatWhileStarted resumes after tray restore.
        val componentListener = object : java.awt.event.ComponentAdapter() {
            override fun componentShown(event: java.awt.event.ComponentEvent) {
                startedFlow.value = window !is java.awt.Frame ||
                    (window.extendedState and java.awt.Frame.ICONIFIED) == 0
            }

            override fun componentHidden(event: java.awt.event.ComponentEvent) {
                startedFlow.value = false
            }
        }
        window.addWindowListener(listener)
        window.addComponentListener(componentListener)
        onDispose {
            window.removeWindowListener(listener)
            window.removeComponentListener(componentListener)
        }
    }
    LaunchedEffect(startedFlow, key1, key2, key3) {
        startedFlow.collectLatest { isStarted ->
            if (isStarted) {
                latestBlock()
            }
        }
    }
}

@Composable
actual fun <T> StateFlow<T>.collectAsStateMultiplatform(): State<T> = collectAsState()

@Composable
actual fun <T> Flow<T>.collectAsStateMultiplatform(initial: T): State<T> = collectAsState(initial = initial)

/** D-40: diagnostics OS label naming the actual desktop OS (Windows / Linux / macOS) and version. */
internal fun desktopOsLabel(osName: String?, osVersion: String?, javaVersion: String?): String {
    val os = listOf(osName, osVersion).mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
        .joinToString(" ")
        .ifEmpty { "Desktop" }
    val jvm = javaVersion?.trim()?.takeIf(String::isNotEmpty)
    return if (jvm != null) "$os (JVM $jvm)" else os
}

internal fun mimeTypesToAllowedExtensions(mimeTypes: Array<String>): Set<String>? {
    if (mimeTypes.isEmpty()) return null
    val exts = LinkedHashSet<String>()
    for (raw in mimeTypes) {
        val mime = raw.trim().lowercase()
        if (mime.isEmpty() || mime == "*/*" || mime == "application/octet-stream") return null
        when (mime) {
            "application/json", "text/json" -> exts.add(".json")
            "audio/x-mpegurl", "application/vnd.apple.mpegurl", "audio/mpegurl", "application/x-mpegurl" -> {
                exts.add(".m3u")
                exts.add(".m3u8")
            }
            "text/plain" -> {
                exts.add(".txt")
                exts.add(".m3u")
                exts.add(".m3u8")
                exts.add(".json")
            }
            "application/xml", "text/xml" -> {
                exts.add(".xml")
                exts.add(".xmltv")
            }
            "application/gzip", "application/x-gzip" -> exts.add(".gz")
            "application/x-xz" -> exts.add(".xz")
            else -> if (mime.startsWith("text/")) {
                exts.add(".txt")
            } else {
                return null
            }
        }
    }
    return exts.takeIf { it.isNotEmpty() }
}

private fun restrictNonPosixOwnerOnly(path: java.nio.file.Path, target: File) {
    runCatching {
        val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        if (aclView != null) {
            val owner = Files.getOwner(path)
            val ownerEntry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(
                    AclEntryPermission.READ_DATA,
                    AclEntryPermission.WRITE_DATA,
                    AclEntryPermission.APPEND_DATA,
                    AclEntryPermission.READ_NAMED_ATTRS,
                    AclEntryPermission.WRITE_NAMED_ATTRS,
                    AclEntryPermission.READ_ATTRIBUTES,
                    AclEntryPermission.WRITE_ATTRIBUTES,
                    AclEntryPermission.DELETE,
                    AclEntryPermission.READ_ACL,
                    AclEntryPermission.WRITE_ACL,
                    AclEntryPermission.SYNCHRONIZE,
                )
                .build()
            aclView.acl = listOf(ownerEntry)
        }
    }
    runCatching {
        target.setReadable(false, false)
        target.setWritable(false, false)
        target.setReadable(true, true)
        target.setWritable(true, true)
    }
}

internal fun writeOwnerOnlyTextFile(
    target: File,
    content: String,
    write: (java.nio.channels.FileChannel, ByteArray) -> Unit = { channel, bytes ->
        val buffer = java.nio.ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) channel.write(buffer)
    },
) {
    val destination = target.toPath().toAbsolutePath()
    val parent = requireNotNull(destination.parent)
    Files.createDirectories(parent)
    val posix = Files.getFileStore(parent).supportsFileAttributeView("posix")
    val staged = if (posix) {
        Files.createTempFile(parent, ".dialbird-", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    } else Files.createTempFile(parent, ".dialbird-", ".tmp")
    try {
        if (!posix) restrictNonPosixOwnerOnly(staged, staged.toFile())
        java.nio.channels.FileChannel.open(staged, StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS).use {
            write(it, content.toByteArray(Charsets.UTF_8))
            it.force(true)
        }
        // A filesystem without atomic replacement must leave the last backup untouched.
        Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(staged)
    }
}

private suspend fun chooseDocument(
    window: java.awt.Window?,
    suggestedName: String?,
    title: String,
    mimeTypes: Array<String> = emptyArray(),
): File? = withContext(Dispatchers.Main) {
    if (java.awt.GraphicsEnvironment.isHeadless()) return@withContext null
    val save = suggestedName != null
    val mode = if (save) java.awt.FileDialog.SAVE else java.awt.FileDialog.LOAD
    val dialog = when (window) {
        is java.awt.Frame -> java.awt.FileDialog(window, title, mode)
        is java.awt.Dialog -> java.awt.FileDialog(window, title, mode)
        else -> java.awt.FileDialog(null as java.awt.Frame?, title, mode)
    }
    try {
        dialog.file = suggestedName
        if (!save) {
            val allowedExts = mimeTypesToAllowedExtensions(mimeTypes)
            if (allowedExts != null) {
                dialog.filenameFilter = FilenameFilter { _, name ->
                    val lower = name.lowercase()
                    allowedExts.any { lower.endsWith(it) }
                }
            }
        }
        dialog.isVisible = true
        dialog.file?.let { File(dialog.directory, it) }
    } finally {
        dialog.dispose()
    }
}

@Composable
actual fun rememberPlatformSaveTextDocumentLauncher(
    onResult: (DocumentSaveOutcome) -> Unit,
): (suggestedFileName: String, content: String) -> Unit {
    val scope = rememberCoroutineScope()
    val latestOnResult by rememberUpdatedState(onResult)
    val window = LocalDesktopPrimaryWindow.current
    val latestTitle by rememberUpdatedState(stringResource(Res.string.common_save))
    val inFlight = remember { mutableStateOf(false) }
    return remember(window, scope) {
        { suggestedFileName: String, content: String ->
            if (!inFlight.value) {
                inFlight.value = true
                scope.launch {
                    try {
                        val target = chooseDocument(window, suggestedFileName, latestTitle)
                        if (target == null) {
                            // D-39: a dismissed file dialog is a cancellation, not a write failure.
                            latestOnResult(DocumentSaveOutcome.CANCELLED)
                        } else {
                            val ok = withContext(Dispatchers.IO) {
                                runCatching {
                                    writeOwnerOnlyTextFile(target, content)
                                    true
                                }.getOrDefault(false)
                            }
                            latestOnResult(if (ok) DocumentSaveOutcome.SAVED else DocumentSaveOutcome.FAILED)
                        }
                    } finally {
                        inFlight.value = false
                    }
                }
            }
        }
    }
}

@Composable
actual fun rememberPlatformOpenTextDocumentLauncher(
    maxBytes: Int,
    onResult: (String?) -> Unit,
): (mimeTypes: Array<String>) -> Unit {
    val latestOnResult by rememberUpdatedState(onResult)
    return rememberPlatformOpenTextDocumentResultLauncher(maxBytes) { result ->
        latestOnResult(result.content)
    }
}

@Composable
actual fun rememberPlatformOpenTextDocumentResultLauncher(
    maxBytes: Int,
    onResult: (DocumentOpenResult) -> Unit,
): (mimeTypes: Array<String>) -> Unit {
    val scope = rememberCoroutineScope()
    val latestOnResult by rememberUpdatedState(onResult)
    val window = LocalDesktopPrimaryWindow.current
    val latestTitle by rememberUpdatedState(stringResource(Res.string.common_open_file))
    return remember(window, scope, maxBytes) {
        { mimeTypes: Array<String> ->
            scope.launch {
                val target = chooseDocument(window, null, latestTitle, mimeTypes)
                if (target == null) {
                    latestOnResult(DocumentOpenResult(DocumentOpenOutcome.CANCELLED, null))
                } else {
                    val text = withContext(Dispatchers.IO) {
                        runCatching {
                            if (target.isFile && target.length() <= maxBytes.toLong()) {
                                target.inputStream().use { it.readBoundedDocumentText(maxBytes) }
                            } else {
                                null
                            }
                        }.getOrNull()
                    }
                    if (text != null) {
                        latestOnResult(DocumentOpenResult(DocumentOpenOutcome.LOADED, text))
                    } else {
                        latestOnResult(DocumentOpenResult(DocumentOpenOutcome.FAILED, null))
                    }
                }
            }
        }
    }
}

@Composable
actual fun rememberPlatformOpenDocumentUriLauncher(
    onResult: (String?) -> Unit,
): (mimeTypes: Array<String>) -> Unit {
    val scope = rememberCoroutineScope()
    val latestOnResult by rememberUpdatedState(onResult)
    val window = LocalDesktopPrimaryWindow.current
    val latestTitle by rememberUpdatedState(stringResource(Res.string.common_open_file))
    return remember(window, scope) {
        { mimeTypes: Array<String> ->
            scope.launch {
                val target = chooseDocument(window, null, latestTitle, mimeTypes)
                if (target == null) {
                    latestOnResult(null)
                } else {
                    val uri = withContext(Dispatchers.IO) {
                        runCatching { target.toURI().toString() }.getOrNull()
                    }
                    latestOnResult(uri)
                }
            }
        }
    }
}

@Composable
actual fun rememberPlatformNotificationPermissionRequester(): () -> Unit = remember { {} }

@Composable
actual fun rememberPlatformExactAlarmSettingsLauncher(
    onReturned: () -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit {
    val latestOnUnavailable by rememberUpdatedState(onUnavailable)
    return remember { { latestOnUnavailable() } }
}

actual fun ImageRequest.Builder.configureSoftwareArgb8888(): ImageRequest.Builder = this
