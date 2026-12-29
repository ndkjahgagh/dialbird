package com.dialbird.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import coil3.request.ImageRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

data class PlatformFoldingState(
    val isSeparating: Boolean = false,
    val isHalfOpenedHorizontal: Boolean = false,
    val isVerticalOrientation: Boolean = false,
    val boundsLeft: Int = 0,
    val boundsTop: Int = 0,
    val boundsRight: Int = 0,
    val boundsBottom: Int = 0,
)

expect object PlatformSystemInfo {
    val osLabel: String
    val sdkInt: Int
    fun elapsedRealtimeMs(): Long
}

expect object PlatformLogging {
    fun warn(tag: String, message: String)
}

@Composable
expect fun PlatformBackHandler(enabled: Boolean = true, onBack: () -> Unit)

@Composable
expect fun ProvidePlatformBackHost(content: @Composable () -> Unit)

expect fun Modifier.dialbirdPlatformBackDispatch(): Modifier

/** Software keyboard visibility, including floating keyboards with no bottom inset. */
@Composable
internal expect fun platformImeVisible(): Boolean

internal expect fun Modifier.desktopTvDpadFocusFallback(enabled: Boolean): Modifier

internal expect fun adaptiveDialogProperties(secure: Boolean): DialogProperties

@Composable
expect fun PlatformDialogWindowEffect(
    secure: Boolean = false,
    keepScreenOn: Boolean = false,
    immersiveBars: Boolean = false,
)

@Composable
expect fun rememberPlatformDialogBoundsPx(): Pair<Int, Int>

@Composable
expect fun PlatformDialogDecorEffect()

@Composable
expect fun rememberEnsureHostFocus(): () -> Unit

@Composable
expect fun rememberViewportHeightDp(): Int

@Composable
expect fun rememberPlatformFoldingState(): PlatformFoldingState?

@Composable
expect fun rememberAccessibilityRecommendedTimeoutMs(desiredMs: Int): Long

@Composable
expect fun PlatformLifecycleObserver(
    onResume: () -> Unit = {},
    onStop: () -> Unit = {},
)

@Composable
expect fun PlatformRepeatWhileStarted(
    key1: Any? = Unit,
    key2: Any? = Unit,
    key3: Any? = Unit,
    block: suspend () -> Unit,
)

@Composable
expect fun <T> StateFlow<T>.collectAsStateMultiplatform(): State<T>

@Composable
expect fun <T> Flow<T>.collectAsStateMultiplatform(initial: T): State<T>

/** Outcome of a "save text document" request; [CANCELLED] means the user dismissed the picker. */
enum class DocumentSaveOutcome { SAVED, FAILED, CANCELLED, UNAVAILABLE }

/** Outcome of an "open text document" request distinguishing user cancellation from read failures. */
enum class DocumentOpenOutcome { LOADED, FAILED, CANCELLED, UNAVAILABLE }

data class DocumentOpenResult(
    val outcome: DocumentOpenOutcome,
    val content: String? = null,
)

@Composable
expect fun rememberPlatformSaveTextDocumentLauncher(
    onResult: (DocumentSaveOutcome) -> Unit,
): (suggestedFileName: String, content: String) -> Unit

@Composable
expect fun rememberPlatformOpenTextDocumentResultLauncher(
    maxBytes: Int,
    onResult: (DocumentOpenResult) -> Unit,
): (mimeTypes: Array<String>) -> Unit

@Composable
expect fun rememberPlatformOpenDocumentUriLauncher(
    onResult: (String?) -> Unit,
): (mimeTypes: Array<String>) -> Unit

@Composable
expect fun rememberPlatformNotificationPermissionRequester(): () -> Unit

@Composable
expect fun rememberPlatformExactAlarmSettingsLauncher(
    onReturned: () -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit

expect fun ImageRequest.Builder.configureSoftwareArgb8888(): ImageRequest.Builder

expect fun ImageRequest.Builder.configureVodPosterBitmapPolicy(): ImageRequest.Builder
