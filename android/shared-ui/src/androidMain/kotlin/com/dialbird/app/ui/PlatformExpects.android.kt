package com.dialbird.app.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.net.toUri
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowMetricsCalculator
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.request.bitmapConfig
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalVideoOverlaySurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

actual object PlatformSystemInfo {
    actual val osLabel: String get() = "Android API ${Build.VERSION.SDK_INT}"
    actual val sdkInt: Int get() = Build.VERSION.SDK_INT
    actual fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
}

actual object PlatformLogging {
    actual fun warn(tag: String, message: String) {
        Log.w(tag, message)
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) {
    BackHandler(enabled = enabled, onBack = onBack)
}

@Composable
actual fun ProvidePlatformBackHost(content: @Composable () -> Unit) {
    content()
}

actual fun Modifier.dialbirdPlatformBackDispatch(): Modifier = this

@Composable
internal actual fun platformImeVisible(): Boolean = WindowInsets.isImeVisible

internal actual fun Modifier.desktopTvDpadFocusFallback(enabled: Boolean): Modifier = this

internal actual fun adaptiveDialogProperties(secure: Boolean): DialogProperties =
    DialogProperties(
        usePlatformDefaultWidth = false,
        securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        decorFitsSystemWindows = false,
    )

@Composable
actual fun PlatformDialogWindowEffect(
    secure: Boolean,
    keepScreenOn: Boolean,
    immersiveBars: Boolean,
) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    DisposableEffect(window, secure, keepScreenOn) {
        val requestedFlags = (if (secure) WindowManager.LayoutParams.FLAG_SECURE else 0) or
            (if (keepScreenOn) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0)
        val addedFlags = requestedFlags and window.attributes.flags.inv()
        if (addedFlags != 0) window.addFlags(addedFlags)
        onDispose {
            if (addedFlags != 0) window.clearFlags(addedFlags)
        }
    }

    val controller = remember(window) { WindowCompat.getInsetsController(window, window.decorView) }
    val originalBehavior = remember(controller) { controller.systemBarsBehavior }
    val wasImmersive = remember(controller) { mutableStateOf(false) }
    val darkIcons = !immersiveBars && !LocalVideoOverlaySurface.current && !LocalDialbirdColors.current.isDark
    // On Android the dialog can compose before the system hands it control of
    // the bars. Retry at window focus, without fighting a transient swipe.
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val immersiveFocus = immersiveBars && windowFocused
    DisposableEffect(controller, darkIcons, immersiveBars, windowFocused) {
        controller.isAppearanceLightStatusBars = darkIcons
        controller.isAppearanceLightNavigationBars = darkIcons
        if (immersiveBars) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (!wasImmersive.value || immersiveFocus) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        } else if (wasImmersive.value) {
            // Only reveal bars when this same dialog switches modes. On dismissal the host owns them.
            controller.systemBarsBehavior = originalBehavior
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        wasImmersive.value = immersiveBars
        onDispose { }
    }
    // Android 11+ can grant control after focus, notably between successive
    // playback dialogs. Request only newly granted bars, once per transfer.
    // A user swipe or an unrelated IME change must not trigger another hide.
    if (immersiveBars && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val bars = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
        if (windowFocused) {
            DisposableEffect(window, controller) {
                val decor = window.decorView
                // A previous dialog's show animation can finish after a hidden frame.
                // For the first 1.8 s, retry only a full bar restore. A status-only reveal
                // and later playback updates must leave the user's controls alone.
                val confirm = object : Runnable {
                    private var delayMs = 120L
                    override fun run() {
                        if (!decor.isAttachedToWindow) return
                        if (decor.hasWindowFocus()) {
                            val insets = ViewCompat.getRootWindowInsets(decor)
                            if (delayMs == 120L || insets?.isVisible(bars) == true) controller.hide(bars)
                        }
                        if (delayMs <= 960L) {
                            decor.postDelayed(this, delayMs)
                            delayMs *= 2
                        }
                    }
                }
                val firstDraw = decor.doOnPreDraw { it.postOnAnimation(confirm) }
                decor.postInvalidateOnAnimation()
                onDispose {
                    firstDraw.removeListener()
                    decor.removeCallbacks(confirm)
                }
            }
        }
        DisposableEffect(controller) {
            var controlled = 0
            val listener = WindowInsetsControllerCompat.OnControllableInsetsChangedListener { owner, mask ->
                val available = mask and bars
                val gained = available and controlled.inv()
                controlled = available
                if (gained != 0) owner.hide(gained)
            }
            controller.addOnControllableInsetsChangedListener(listener)
            onDispose { controller.removeOnControllableInsetsChangedListener(listener) }
        }
    }
}

@Composable
actual fun rememberPlatformDialogBoundsPx(): Pair<Int, Int> {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val container = LocalWindowInfo.current.containerSize
    return remember(context, configuration, container) {
        val activity = context.findActivity()
        if (activity != null) {
            val bounds = WindowMetricsCalculator.getOrCreate().computeCurrentWindowMetrics(activity).bounds
            bounds.width() to bounds.height()
        } else {
            container.width to container.height
        }
    }
}

@Composable
actual fun PlatformDialogDecorEffect() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(window) {
        if (window != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
            } else {
                @Suppress("DEPRECATION")
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
        }
        onDispose { }
    }
}

@Composable
actual fun rememberEnsureHostFocus(): () -> Unit {
    val hostView = LocalView.current
    return remember(hostView) {
        {
            if (!hostView.hasFocus()) {
                hostView.requestFocus()
            }
        }
    }
}

@Composable
actual fun rememberViewportHeightDp(): Int {
    val height = LocalWindowInfo.current.containerSize.height
    return with(LocalDensity.current) { height.toDp().value.toInt() }
}

@Composable
actual fun rememberPlatformFoldingState(): PlatformFoldingState? {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val flow = remember(activity) { activity?.let { WindowInfoTracker.getOrCreate(it).windowLayoutInfo(it) } }
    val info = flow?.collectAsStateWithLifecycle(initialValue = null)?.value
    val folds = info?.displayFeatures?.filterIsInstance<FoldingFeature>() ?: return null
    val fold = folds.firstOrNull { it.occlusionType == FoldingFeature.OcclusionType.FULL }
        ?: folds.firstOrNull { it.isSeparating } ?: folds.firstOrNull() ?: return null
    return PlatformFoldingState(
        isSeparating = fold.isSeparating || fold.occlusionType == FoldingFeature.OcclusionType.FULL,
        isHalfOpenedHorizontal = fold.state == FoldingFeature.State.HALF_OPENED &&
            fold.orientation == FoldingFeature.Orientation.HORIZONTAL,
        isVerticalOrientation = fold.orientation == FoldingFeature.Orientation.VERTICAL,
        boundsLeft = fold.bounds.left,
        boundsTop = fold.bounds.top,
        boundsRight = fold.bounds.right,
        boundsBottom = fold.bounds.bottom,
    )
}

@Composable
actual fun rememberAccessibilityRecommendedTimeoutMs(desiredMs: Int): Long {
    if (Build.VERSION.SDK_INT < 29) return desiredMs.toLong()
    val ctx = LocalContext.current
    val accessibilityManager = remember(ctx) {
        ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    }
    // Re-read when the window returns from accessibility settings, not on every OSD frame.
    val focused = LocalWindowInfo.current.isWindowFocused
    return remember(accessibilityManager, desiredMs, LocalConfiguration.current, focused) {
        accessibilityManager?.getRecommendedTimeoutMillis(
            desiredMs,
            AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT,
        )?.toLong()?.coerceAtLeast(desiredMs.toLong()) ?: desiredMs.toLong()
    }
}

@Composable
actual fun PlatformLifecycleObserver(
    onResume: () -> Unit,
    onStop: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestOnResume by rememberUpdatedState(onResume)
    val latestOnStop by rememberUpdatedState(onStop)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> latestOnResume()
                Lifecycle.Event.ON_STOP -> latestOnStop()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
}

@Composable
actual fun PlatformRepeatWhileStarted(
    key1: Any?,
    key2: Any?,
    key3: Any?,
    block: suspend () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestBlock by rememberUpdatedState(block)
    LaunchedEffect(lifecycle, key1, key2, key3) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            latestBlock()
        }
    }
}

@Composable
actual fun <T> StateFlow<T>.collectAsStateMultiplatform(): State<T> = collectAsStateWithLifecycle()

@Composable
actual fun <T> Flow<T>.collectAsStateMultiplatform(initial: T): State<T> =
    collectAsStateWithLifecycle(initialValue = initial)

fun sweepStaleBackupExports(cacheDir: File, retained: String? = null) {
    val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
    cacheDir.listFiles()?.forEach { file ->
        if (file.name != retained && file.name.startsWith("dialbird_export_") &&
            file.name.endsWith(".tmp") && file.isFile && file.lastModified() < cutoff
        ) file.delete()
    }
}

@Composable
actual fun rememberPlatformSaveTextDocumentLauncher(
    onResult: (DocumentSaveOutcome) -> Unit,
): (suggestedFileName: String, content: String) -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pendingTempName = rememberSaveable { mutableStateOf<String?>(null) }
    val inFlight = remember { mutableStateOf(false) }
    LaunchedEffect(ctx.cacheDir) {
        val retained = pendingTempName.value
        withContext(Dispatchers.IO) { sweepStaleBackupExports(ctx.cacheDir, retained) }
    }
    val latestOnResult by rememberUpdatedState(onResult)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val tempName = pendingTempName.value
        pendingTempName.value = null
        val stagedFile = tempName?.takeIf { it.isNotBlank() }?.let { File(ctx.cacheDir, it) }
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    when {
                        uri == null -> DocumentSaveOutcome.CANCELLED
                        stagedFile == null || !stagedFile.isFile -> DocumentSaveOutcome.FAILED
                        else -> {
                            val written = runCatching {
                                val stream = runCatching { ctx.contentResolver.openOutputStream(uri, "wt") }
                                    .getOrNull() ?: ctx.contentResolver.openOutputStream(uri, "rwt")
                                stream?.use { out ->
                                    stagedFile.inputStream().use { input -> input.copyTo(out) }
                                } != null
                            }.getOrDefault(false)
                            if (written) DocumentSaveOutcome.SAVED else DocumentSaveOutcome.FAILED
                        }
                    }
                } finally {
                    runCatching { stagedFile?.delete() }
                }
            }
            inFlight.value = false
            latestOnResult(outcome)
        }
    }
    return remember(launcher) {
        { suggestedFileName: String, content: String ->
            if (!inFlight.value) {
                inFlight.value = true
                val priorName = pendingTempName.value
                pendingTempName.value = null
                scope.launch {
                    val nextName = withContext(Dispatchers.IO) {
                        if (!priorName.isNullOrBlank()) {
                            runCatching { File(ctx.cacheDir, priorName).delete() }
                        }
                        runCatching {
                            val tmp = try {
                                java.nio.file.Files.createTempFile(
                                    ctx.cacheDir.toPath(),
                                    "dialbird_export_",
                                    ".tmp",
                                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                                    ),
                                ).toFile()
                            } catch (_: UnsupportedOperationException) {
                                java.nio.file.Files.createTempFile(
                                    ctx.cacheDir.toPath(),
                                    "dialbird_export_",
                                    ".tmp",
                                ).toFile().apply {
                                    setReadable(false, false)
                                    setWritable(false, false)
                                    setReadable(true, true)
                                    setWritable(true, true)
                                }
                            }
                            tmp.writeText(content, Charsets.UTF_8)
                            tmp.name
                        }.getOrNull()
                    }
                    if (nextName == null) {
                        inFlight.value = false
                        latestOnResult(DocumentSaveOutcome.FAILED)
                    } else {
                        pendingTempName.value = nextName
                        val launchResult = runCatching { launcher.launch(suggestedFileName) }
                        if (launchResult.isFailure) {
                            val err = launchResult.exceptionOrNull()
                            pendingTempName.value = null
                            withContext(Dispatchers.IO) {
                                runCatching { File(ctx.cacheDir, nextName).delete() }
                            }
                            inFlight.value = false
                            latestOnResult(
                                if (err is ActivityNotFoundException) {
                                    DocumentSaveOutcome.UNAVAILABLE
                                } else {
                                    DocumentSaveOutcome.FAILED
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
actual fun rememberPlatformOpenTextDocumentResultLauncher(
    maxBytes: Int,
    onResult: (DocumentOpenResult) -> Unit,
): (mimeTypes: Array<String>) -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestOnResult by rememberUpdatedState(onResult)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            latestOnResult(DocumentOpenResult(DocumentOpenOutcome.CANCELLED, null))
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    val reportedSize = ctx.contentResolver.query(
                        uri,
                        arrayOf(OpenableColumns.SIZE),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) cursor.getLong(idx) else null
                    }
                    if (reportedSize != null && reportedSize > maxBytes.toLong()) {
                        return@runCatching null
                    }
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBoundedDocumentText(maxBytes) }
                }.getOrNull()
            }
            if (content != null) {
                latestOnResult(DocumentOpenResult(DocumentOpenOutcome.LOADED, content))
            } else {
                latestOnResult(DocumentOpenResult(DocumentOpenOutcome.FAILED, null))
            }
        }
    }
    return remember(launcher) {
        { mimeTypes: Array<String> ->
            runCatching { launcher.launch(mimeTypes) }.onFailure { err ->
                latestOnResult(
                    DocumentOpenResult(
                        outcome = if (err is ActivityNotFoundException) {
                            DocumentOpenOutcome.UNAVAILABLE
                        } else {
                            DocumentOpenOutcome.FAILED
                        },
                        content = null,
                    ),
                )
            }
        }
    }
}

@Composable
actual fun rememberPlatformOpenDocumentUriLauncher(
    onResult: (String?) -> Unit,
): (mimeTypes: Array<String>) -> Unit {
    val latestOnResult by rememberUpdatedState(onResult)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        latestOnResult(uri?.toString())
    }
    return remember(launcher) {
        { mimeTypes: Array<String> ->
            runCatching { launcher.launch(mimeTypes) }.onFailure {
                latestOnResult(null)
            }
        }
    }
}

@Composable
actual fun rememberPlatformNotificationPermissionRequester(): () -> Unit {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    return remember(ctx, launcher) {
        {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }
    }
}

@Composable
actual fun rememberPlatformExactAlarmSettingsLauncher(
    onReturned: () -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit {
    val ctx = LocalContext.current
    val latestReturned by rememberUpdatedState(onReturned)
    val latestUnavailable by rememberUpdatedState(onUnavailable)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        latestReturned()
    }
    return remember(ctx, launcher) {
        {
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching {
                    launcher.launch(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            "package:${ctx.packageName}".toUri(),
                        ),
                    )
                }.onFailure { latestUnavailable() }
            } else {
                latestReturned()
            }
        }
    }
}

actual fun ImageRequest.Builder.configureSoftwareArgb8888(): ImageRequest.Builder =
    allowHardware(false)
        .allowRgb565(false)
        .bitmapConfig(Bitmap.Config.ARGB_8888)

actual fun ImageRequest.Builder.configureVodPosterBitmapPolicy(): ImageRequest.Builder =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        // AND-PERF-5: Allow hardware bitmaps on Android API 29+ (cuts poster bitmap RAM and skips CPU->GPU upload);
        // keep conservative software ARGB_8888 on API 28 (Fire TV Cube preview) for GPU stability.
        allowHardware(true).allowRgb565(false)
    } else {
        configureSoftwareArgb8888()
    }
