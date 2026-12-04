package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

actual object PlatformSystemInfo {
    actual val osLabel: String get() = "Desktop JVM ${System.getProperty("java.version").orEmpty()}"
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
        onPreviewKeyEvent { ev ->
            if (ev.isBackOrEscapeKey() && ev.type == KeyEventType.KeyUp) {
                registry.dispatchBack()
            } else {
                false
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
    LaunchedEffect(Unit) {
        latestOnResume()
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

@Composable
actual fun rememberPlatformSaveTextDocumentLauncher(
    onResult: (Boolean) -> Unit,
): (suggestedFileName: String, content: String) -> Unit {
    val latestOnResult by rememberUpdatedState(onResult)
    return remember {
        { suggestedFileName: String, content: String ->
            val ok = runCatching {
                val dialog = java.awt.FileDialog(null as java.awt.Frame?, "Save", java.awt.FileDialog.SAVE).apply {
                    file = suggestedFileName
                    isVisible = true
                }
                val dir = dialog.directory
                val file = dialog.file
                if (!dir.isNullOrBlank() && !file.isNullOrBlank()) {
                    File(dir, file).writeText(content, Charsets.UTF_8)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            latestOnResult(ok)
        }
    }
}

@Composable
actual fun rememberPlatformOpenTextDocumentLauncher(
    maxBytes: Int,
    onResult: (String?) -> Unit,
): (mimeTypes: Array<String>) -> Unit {
    val latestOnResult by rememberUpdatedState(onResult)
    return remember(maxBytes) {
        { _: Array<String> ->
            val text = runCatching {
                val dialog = java.awt.FileDialog(null as java.awt.Frame?, "Open", java.awt.FileDialog.LOAD).apply {
                    isVisible = true
                }
                val dir = dialog.directory
                val file = dialog.file
                if (!dir.isNullOrBlank() && !file.isNullOrBlank()) {
                    val target = File(dir, file)
                    if (target.isFile && target.length() <= maxBytes.toLong()) {
                        target.readText(Charsets.UTF_8)
                    } else {
                        null
                    }
                } else {
                    null
                }
            }.getOrNull()
            latestOnResult(text)
        }
    }
}

@Composable
actual fun rememberPlatformOpenDocumentUriLauncher(
    onResult: (String?) -> Unit,
): (mimeTypes: Array<String>) -> Unit {
    val latestOnResult by rememberUpdatedState(onResult)
    return remember {
        { _: Array<String> ->
            val uri = runCatching {
                val dialog = java.awt.FileDialog(null as java.awt.Frame?, "Open", java.awt.FileDialog.LOAD).apply {
                    isVisible = true
                }
                val dir = dialog.directory
                val file = dialog.file
                if (!dir.isNullOrBlank() && !file.isNullOrBlank()) File(dir, file).toURI().toString() else null
            }.getOrNull()
            latestOnResult(uri)
        }
    }
}

@Composable
actual fun rememberPlatformNotificationPermissionRequester(): () -> Unit = remember { {} }

@Composable
actual fun rememberPlatformExactAlarmSettingsLauncher(
    onReturned: () -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit = remember { { onUnavailable() } }

actual fun ImageRequest.Builder.configureSoftwareArgb8888(): ImageRequest.Builder = this
