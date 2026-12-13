package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import coil3.request.ImageRequest
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_open_file
import com.dialbird.shared.ui.generated.resources.common_save
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.io.File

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
    entry.enabled = enabled
    entry.onBack = { latestOnBack() }
    DisposableEffect(registry, entry) {
        registry.register(entry)
        onDispose { registry.unregister(entry) }
    }
}

@Composable
actual fun ProvidePlatformBackHost(content: @Composable () -> Unit) {
    val registry = remember { JvmBackRegistry() }
    CompositionLocalProvider(LocalJvmBackRegistry provides registry) {
        content()
    }
}

actual fun Modifier.dialbirdPlatformBackDispatch(): Modifier = composed {
    val registry = LocalJvmBackRegistry.current
    if (registry == null) {
        this
    } else {
        var backArmed by remember { mutableStateOf(false) }
        onPreviewKeyEvent { ev ->
            if (!ev.isBackOrEscapeKey()) return@onPreviewKeyEvent false
            val repeatCount = ev.dialbirdRepeatCount
            when (ev.type) {
                KeyEventType.KeyDown -> {
                    if (registry.hasEnabled()) {
                        if (repeatCount == 0) backArmed = true
                        true
                    } else {
                        backArmed = false
                        false
                    }
                }
                KeyEventType.KeyUp -> {
                    val shouldDispatch = backArmed
                    backArmed = false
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

@Composable
actual fun PlatformDialogWindowEffect(
    secure: Boolean,
    keepScreenOn: Boolean,
    immersiveBars: Boolean,
) = Unit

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
        window?.addWindowFocusListener(focusResetListener)
        window?.addWindowListener(listener)
        onDispose {
            window?.removeWindowFocusListener(focusResetListener)
            window?.removeWindowListener(listener)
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
    LaunchedEffect(key1, key2, key3) {
        latestBlock()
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

private suspend fun chooseDocument(
    window: java.awt.Window?,
    suggestedName: String?,
    title: String,
): File? = withContext(Dispatchers.Main) {
    if (java.awt.GraphicsEnvironment.isHeadless()) return@withContext null
    val save = suggestedName != null
    val dialog = java.awt.FileDialog(window as? java.awt.Frame, title,
        if (save) java.awt.FileDialog.SAVE else java.awt.FileDialog.LOAD)
    try {
        dialog.file = suggestedName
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
    return remember(window, scope) {
        { suggestedFileName: String, content: String ->
            scope.launch {
                val target = chooseDocument(window, suggestedFileName, latestTitle)
                if (target == null) {
                    // D-39: a dismissed file dialog is a cancellation, not a write failure.
                    latestOnResult(DocumentSaveOutcome.CANCELLED)
                } else {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            target.writeText(content, Charsets.UTF_8)
                            true
                        }.getOrDefault(false)
                    }
                    latestOnResult(if (ok) DocumentSaveOutcome.SAVED else DocumentSaveOutcome.FAILED)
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
    val scope = rememberCoroutineScope()
    val latestOnResult by rememberUpdatedState(onResult)
    val window = LocalDesktopPrimaryWindow.current
    val latestTitle by rememberUpdatedState(stringResource(Res.string.common_open_file))
    return remember(window, scope, maxBytes) {
        { _: Array<String> ->
            scope.launch {
                val target = chooseDocument(window, null, latestTitle)
                if (target == null) {
                    latestOnResult(null)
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
                    latestOnResult(text)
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
        { _: Array<String> ->
            scope.launch {
                val target = chooseDocument(window, null, latestTitle)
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
