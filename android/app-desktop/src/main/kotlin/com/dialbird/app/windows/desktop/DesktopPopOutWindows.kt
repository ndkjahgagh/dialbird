package com.dialbird.app.windows.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.zIndex
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.MultiViewLayoutPreset
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.LocalDesktopMuteToggle
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.isDesktopFullscreenShortcut
import com.dialbird.app.ui.isMKey
import com.dialbird.app.ui.isMinusKey
import com.dialbird.app.ui.isPlusKey
import com.dialbird.app.ui.multiview.AdaptiveTileLayout
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdPalette
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalDialbirdLocale
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.WindowsLiveVideoSurface
import com.sun.jna.Platform
import java.awt.AWTEvent
import java.awt.Dimension
import java.awt.Frame
import java.awt.Image
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.WindowStateListener
import java.util.Locale
import javax.swing.SwingUtilities

// These controls sit on dark video overlays even when the main window uses the light theme.
private val videoAccent: Color
    @Composable get() {
        val palette = LocalDialbirdColors.current
        return if (palette.isDark) palette.accent else CinemaGlassDarkPalette.accent
    }

// The video panel and the tile behind the ring stay dark in both application themes.
internal val DialbirdPalette.videoOverlayFocusRing: Color
    get() = if (isDark) focusRing else CinemaGlassDarkPalette.focusRing

internal fun adjustVolumeFromWheelDelta(
    scrollDeltaY: Float,
    uiBridge: WindowsPlatformUiBridge,
    stepFraction: Float = WindowsPlatformUiBridge.WHEEL_VOLUME_STEP_FRACTION,
): Float? {
    if (scrollDeltaY == 0f || scrollDeltaY.isNaN()) return null
    val delta = if (scrollDeltaY < 0f) stepFraction else -stepFraction
    return uiBridge.adjustMediaVolumeByStep(delta)
}

@Composable
internal fun Modifier.desktopVolumeWheel(
    enabled: Boolean = true,
    onScrollDelta: (Float) -> Any?,
): Modifier {
    val onScroll by rememberUpdatedState(onScrollDelta)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                if (event.type == PointerEventType.Scroll) {
                    val unconsumed = event.changes.firstOrNull { !it.isConsumed && it.scrollDelta.y != 0f }
                    if (unconsumed != null && onScroll(unconsumed.scrollDelta.y) != null) {
                        unconsumed.consume()
                    }
                }
            }
        }
    }
}

/**
 * Shared fullscreen keyboard shortcut handler (`F11` on Windows/Linux, `Alt+Enter`, `Ctrl+Cmd+F`
 * on macOS, `Escape`) reused across the main window and every pop-out Multi-View / tile window (VP2-DSK-10).
 */
internal class DesktopFullscreenToggleState(
    private val windowState: WindowState,
    initialPrePlacement: WindowPlacement = WindowPlacement.Floating,
) {
    val isFullscreen: Boolean get() = windowState.placement == WindowPlacement.Fullscreen
    private var preFullscreenPlacement by mutableStateOf(initialPrePlacement)
    private var consumeNextEscapeKeyUp by mutableStateOf(false)

    fun enterFullscreen() {
        if (isFullscreen) return
        preFullscreenPlacement = if (windowState.placement == WindowPlacement.Maximized) {
            WindowPlacement.Maximized
        } else {
            WindowPlacement.Floating
        }
        windowState.placement = WindowPlacement.Fullscreen
    }

    fun exitFullscreen() {
        if (!isFullscreen) return
        windowState.placement = preFullscreenPlacement
    }

    fun toggleFullscreen() {
        if (isFullscreen) exitFullscreen() else enterFullscreen()
    }

    fun cancelPendingEscape() { consumeNextEscapeKeyUp = false }

    internal fun consumePendingEscape(type: KeyEventType): Boolean {
        if (!consumeNextEscapeKeyUp) return false
        if (type == KeyEventType.KeyUp) cancelPendingEscape()
        return true
    }

    fun handleKeyEvent(ev: KeyEvent): Boolean = when {
        ev.isDesktopFullscreenShortcut() -> {
            if (ev.dialbirdRepeatCount == 0) toggleFullscreen()
            true
        }
        ev.key == Key.Escape -> consumePendingEscape(ev.type)
        else -> false
    }

    // Bubble only. Inline dialogs, text editors and other focused children get first refusal.
    fun handleUnconsumedKey(ev: KeyEvent): Boolean =
        ev.key == Key.Escape && ev.type == KeyEventType.KeyDown && exitOnEscape()

    internal fun exitOnEscape(): Boolean {
        if (!isFullscreen) return false
        consumeNextEscapeKeyUp = true
        exitFullscreen()
        return true
    }
}

private val LocalHideTileLabels = staticCompositionLocalOf { false }

internal fun initialPopOutBounds(
    work: Rectangle,
    requested: Rectangle,
    minimum: Dimension,
    tile: Int?,
): Rectangle {
    val maxWidth = if (tile == null) work.width else maxOf(minimum.width, work.width / 2)
    val maxHeight = if (tile == null) work.height else maxOf(minimum.height, work.height / 2)
    val width = requested.width.coerceIn(minimum.width.coerceAtMost(maxWidth), maxWidth).coerceAtMost(work.width)
    val height = requested.height.coerceIn(minimum.height.coerceAtMost(maxHeight), maxHeight).coerceAtMost(work.height)
    val right = work.x + work.width - width
    val bottom = work.y + work.height - height
    val x = if (tile == null) requested.x.coerceIn(work.x, right) else if (tile % 2 == 0) work.x else right
    val y = if (tile == null) requested.y.coerceIn(work.y, bottom) else if (tile < 2) work.y else bottom
    return Rectangle(x, y, width, height)
}

/**
 * Attaches idle cursor auto-hide during fullscreen playback, focused-window Win32 media keys
 * (deduplicated with SMTC), and minimize parental relock to any desktop window (main or pop-out, VP2-DSK-10).
 */
@Composable
internal fun DesktopSecondaryWindowEffects(
    window: java.awt.Window,
    fullscreenState: DesktopFullscreenToggleState,
    tile: Int? = null,
    playbackActive: Boolean,
    store: DialbirdStore,
    onMediaKey: (Int) -> Boolean,
    isSmtcHandlingActive: () -> Boolean,
    isDarkTitlebar: Boolean,
    windowIcons: List<Image>,
    minWidth: Int,
    minHeight: Int,
    onVisibilityChanged: (java.awt.Window, Boolean) -> Unit,
): Boolean {
    val isFullscreen = fullscreenState.isFullscreen
    var idle by remember(isFullscreen) { mutableStateOf(false) }
    val dark by rememberUpdatedState(isDarkTitlebar)
    LaunchedEffect(window) {
        val usable = DesktopMainWindowPolicies.usableBoundsForConfig(window.graphicsConfiguration)
        window.minimumSize = Dimension(
            minOf(minWidth, usable?.width ?: minWidth),
            minOf(minHeight, usable?.height ?: minHeight),
        )
        if (usable != null && !isFullscreen) {
            window.bounds = initialPopOutBounds(usable, window.bounds, window.minimumSize, tile)
        }
    }
    if (Platform.isWindows()) {
        LaunchedEffect(window, isDarkTitlebar) {
            Win32WindowStyle.applyTitlebarTheme(window, isDarkTitlebar)
        }
    }
    // Minimize parental relock on pop-out windows (D-20 / VP2-DSK-10).
    DisposableEffect(window) {
        window.iconImages = windowIcons
        fun reportVisibility() {
            val iconified = window is Frame && window.extendedState and Frame.ICONIFIED != 0
            onVisibilityChanged(window, window.isShowing && !iconified)
        }
        val visibilityListener = object : java.awt.event.ComponentAdapter() {
            override fun componentShown(event: java.awt.event.ComponentEvent) {
                reportVisibility()
                Win32WindowStyle.applyTitlebarTheme(window, dark)
            }
            override fun componentHidden(event: java.awt.event.ComponentEvent) = reportVisibility()
        }
        val stateListener = WindowStateListener { e ->
            reportVisibility()
            val iconified = (e.newState and Frame.ICONIFIED) != 0 && (e.oldState and Frame.ICONIFIED) == 0
            if (iconified) {
                store.relockOnHostDeactivated()
            }
        }
        val focusListener = object : java.awt.event.WindowAdapter() {
            override fun windowLostFocus(event: java.awt.event.WindowEvent) = fullscreenState.cancelPendingEscape()
        }
        window.addWindowFocusListener(focusListener)
        window.addWindowStateListener(stateListener)
        window.addComponentListener(visibilityListener)
        reportVisibility()
        onDispose {
            window.removeWindowFocusListener(focusListener)
            window.removeWindowStateListener(stateListener)
            window.removeComponentListener(visibilityListener)
            onVisibilityChanged(window, false)
        }
    }
    // Focused-window hardware media keys on pop-out windows (VP2-DSK-10).
    DisposableEffect(window, onMediaKey) {
        val hook = if (Platform.isWindows()) {
            Win32MediaKeyHook.install(
                window = window,
                isSmtcHandlingActive = isSmtcHandlingActive,
                onMediaKey = onMediaKey,
            )
        } else {
            null
        }
        onDispose { hook?.close() }
    }
    // Idle cursor auto-hide in fullscreen pop-out windows (VP2-DSK-10).
    DesktopIdleCursorEffect(
        window = window,
        isFullscreen = isFullscreen,
        isPlaybackActive = playbackActive,
        onIdleChanged = { idle = it },
    )
    return idle && isFullscreen
}

@Composable
internal fun DesktopIdleCursorEffect(
    window: java.awt.Window,
    isFullscreen: Boolean,
    isPlaybackActive: Boolean,
    onIdleChanged: (Boolean) -> Unit = {},
) {
    val reportIdle by rememberUpdatedState(onIdleChanged)
    DisposableEffect(window, isFullscreen, isPlaybackActive) {
        val blank = if (isFullscreen && isPlaybackActive) IdleCursorController.createTransparentBlankCursor() else null
        if (blank == null) {
            onDispose { }
        } else {
            val toolkit = Toolkit.getDefaultToolkit()
            val cursor = DesktopCursorOverride(blank)
            // One deadline per window. After hiding there are no wakeups until the next input.
            val timer = javax.swing.Timer(IdleCursorController.DEFAULT_IDLE_HIDE_DELAY_MS.toInt()) {
                if (window.isShowing) {
                    cursor.hide(window)
                    reportIdle(true)
                }
            }.apply { isRepeats = false }
            val awtListener = AWTEventListener { event ->
                val src = event.source
                if (src === window ||
                    (src is java.awt.Component && SwingUtilities.getWindowAncestor(src) === window)
                ) {
                    cursor.restore()
                    reportIdle(false)
                    timer.restart()
                }
            }
            val mask = AWTEvent.MOUSE_MOTION_EVENT_MASK or
                AWTEvent.MOUSE_EVENT_MASK or
                AWTEvent.MOUSE_WHEEL_EVENT_MASK or
                AWTEvent.KEY_EVENT_MASK
            toolkit.addAWTEventListener(awtListener, mask)
            timer.start()
            onDispose {
                timer.stop()
                toolkit.removeAWTEventListener(awtListener)
                cursor.restore()
                reportIdle(false)
            }
        }
    }
}

@Composable
internal fun DesktopPopOutWindows(
    uiState: MainUiState,
    playbackSlots: Map<Int, PlayerSlotState>,
    rawPlaybackEngine: LibMpvPlaybackEngine,
    store: DialbirdStore,
    onMediaKey: (Int) -> Boolean,
    uiBridge: WindowsPlatformUiBridge,
    activePalette: DialbirdPalette,
    activeLocale: Locale,
    activeDesktopStrings: DesktopUiStrings,
    desktopWindowIcons: List<Image>,
    popOutMultiViewWorkspace: Boolean,
    poppedOutTileIndices: Set<Int>,
    volumeOsdPercent: Int?,
    motionEnabled: Boolean,
    toggleMute: () -> Unit,
    isSmtcHandlingActive: () -> Boolean,
    onVisibilityChanged: (java.awt.Window, Boolean) -> Unit,
    onCloseWorkspace: () -> Unit,
    onReturnTile: (Int) -> Unit,
    onPromoteFromWorkspace: (Int) -> Unit,
    onPromoteFromTile: (Int) -> Unit,
    onShowVolumeOsd: (Float) -> Unit,
    suppressed: Boolean = false,
    acceptsInput: () -> Boolean = { true },
) {
    fun handleKeys(fullscreen: DesktopFullscreenToggleState, event: KeyEvent, tile: Int? = null): Boolean {
        if (suppressed || !acceptsInput()) return false
        if (fullscreen.handleKeyEvent(event)) return true
        if (event.isShiftPressed && !event.isAltPressed && (event.isCtrlPressed || (Platform.isMac() && event.isMetaPressed))) {
            val returnKey = if (tile == null) Key.M else listOf(Key.One, Key.Two, Key.Three, Key.Four).getOrNull(tile)
            if (event.key == returnKey) {
                if (event.type == KeyEventType.KeyDown && event.dialbirdRepeatCount == 0) {
                    if (tile == null) onCloseWorkspace() else onReturnTile(tile)
                }
                return true
            }
        }
        if (event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) return false
        return when {
            event.isMKey() -> {
                if (event.type == KeyEventType.KeyUp) toggleMute()
                true
            }
            event.isPlusKey() || event.isMinusKey() -> {
                if (event.type == KeyEventType.KeyDown) {
                    adjustVolumeFromWheelDelta(if (event.isPlusKey()) -1f else 1f, uiBridge)?.also(onShowVolumeOsd)
                }
                true
            }
            else -> false
        }
    }

    if (!suppressed &&
        popOutMultiViewWorkspace &&
        uiState.activeSection == NavSection.MULTI_VIEW &&
        !uiState.singlePlayer.isSinglePlayerOpen &&
        uiState.multiView.tileChannels.isNotEmpty()
    ) {
        val mv = uiState.multiView
        val workspaceWindowState = rememberWindowState(width = 1120.dp, height = 660.dp)
        val fullscreenState = remember(workspaceWindowState) { DesktopFullscreenToggleState(workspaceWindowState) }
        Window(
            onCloseRequest = onCloseWorkspace,
            state = workspaceWindowState,
            title = activeDesktopStrings.workspaceWindowTitle(mv.tileChannels.size),
            onPreviewKeyEvent = { handleKeys(fullscreenState, it) },
            onKeyEvent = fullscreenState::handleUnconsumedKey,
        ) {
            val hideLabels = DesktopSecondaryWindowEffects(
                window = window,
                onVisibilityChanged = onVisibilityChanged,
                fullscreenState = fullscreenState,
                playbackActive = mv.tileChannels.isNotEmpty(),
                store = store,
                onMediaKey = onMediaKey,
                isSmtcHandlingActive = isSmtcHandlingActive,
                isDarkTitlebar = activePalette.isDark,
                windowIcons = desktopWindowIcons,
                minWidth = 640,
                minHeight = 380,
            )
            CompositionLocalProvider(
                LocalHideTileLabels provides hideLabels,
                LocalDialbirdLocale provides activeLocale,
                LocalMotionEnabled provides motionEnabled,
                LocalDesktopMuteToggle provides toggleMute,
            ) {
                ProvideAppResourceLocale(activeLocale) {
                    DialbirdAppTheme(palette = activePalette, locale = activeLocale) {
                        PopOutMultiViewWorkspaceContent(
                            layoutKey = mv.layout,
                            primaryTileIndex = mv.primaryTileIndex,
                            zoomedTileIndex = mv.zoomedTileIndex,
                            tileChannels = mv.tileChannels,
                            focusedTileIndex = mv.focusedTileIndex,
                            audioPlayingTileIndex = mv.audioPlayingTileIndex,
                            tileErrors = mv.tileErrors,
                            playbackSlots = playbackSlots,
                            playbackEngine = rawPlaybackEngine,
                            poppedOutTileIndices = poppedOutTileIndices,
                            desktopStrings = activeDesktopStrings,
                            onReturnTile = onReturnTile,
                            onFocusTile = { if (!suppressed && acceptsInput()) store.focusMultiViewTile(it) },
                            onPromoteTile = { if (!suppressed && acceptsInput()) onPromoteFromWorkspace(it) },
                            onScrollVolume = { deltaY ->
                                if (suppressed || !acceptsInput()) null
                                else adjustVolumeFromWheelDelta(deltaY, uiBridge)?.also(onShowVolumeOsd)
                            },
                            volumeOsdPercent = volumeOsdPercent,
                        )
                    }
                }
            }
        }
    }

    if (!suppressed && !uiState.singlePlayer.isSinglePlayerOpen && uiState.activeSection == NavSection.MULTI_VIEW) {
        for (tileIdx in poppedOutTileIndices.sorted()) {
            val channel = uiState.multiView.tileChannels.getOrNull(tileIdx) ?: continue
            key(tileIdx) {
                val tileWindowState = rememberWindowState(width = 720.dp, height = 430.dp)
                val fullscreenState = remember(tileWindowState) { DesktopFullscreenToggleState(tileWindowState) }
                Window(
                    onCloseRequest = { onReturnTile(tileIdx) },
                    state = tileWindowState,
                    title = activeDesktopStrings.tileWindowTitle(channel.title, tileIdx + 1),
                    onPreviewKeyEvent = { handleKeys(fullscreenState, it, tileIdx) },
                    onKeyEvent = fullscreenState::handleUnconsumedKey,
                ) {
                    val hideLabels = DesktopSecondaryWindowEffects(
                        window = window,
                        onVisibilityChanged = onVisibilityChanged,
                        fullscreenState = fullscreenState,
                        tile = tileIdx,
                        playbackActive = true,
                        store = store,
                        onMediaKey = onMediaKey,
                        isSmtcHandlingActive = isSmtcHandlingActive,
                        isDarkTitlebar = activePalette.isDark,
                        windowIcons = desktopWindowIcons,
                        minWidth = 400,
                        minHeight = 250,
                    )
                    CompositionLocalProvider(
                        LocalHideTileLabels provides hideLabels,
                        LocalDialbirdLocale provides activeLocale,
                        LocalMotionEnabled provides motionEnabled,
                        LocalDesktopMuteToggle provides toggleMute,
                    ) {
                        ProvideAppResourceLocale(activeLocale) {
                            DialbirdAppTheme(palette = activePalette, locale = activeLocale) {
                                PopOutMultiViewTileContent(
                                    tileIndex = tileIdx,
                                    channel = channel,
                                    isFocusedAudio = uiState.multiView.audioPlayingTileIndex == tileIdx,
                                    errorMessage = uiState.multiView.tileErrors[tileIdx],
                                    slotState = playbackSlots[tileIdx],
                                    playbackEngine = rawPlaybackEngine,
                                    desktopStrings = activeDesktopStrings,
                                    onFocusAudio = { if (!suppressed && acceptsInput()) store.focusMultiViewTile(tileIdx) },
                                    onPromoteFullscreen = { if (!suppressed && acceptsInput()) onPromoteFromTile(tileIdx) },
                                    onScrollVolume = { deltaY ->
                                        if (suppressed || !acceptsInput()) null
                                        else adjustVolumeFromWheelDelta(deltaY, uiBridge)?.also(onShowVolumeOsd)
                                    },
                                    volumeOsdPercent = volumeOsdPercent,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal data class DesktopUiStrings(
    val mutedZero: String,
    val volumeFmt: (Int) -> String,
    val returnTileFmt: (Int) -> String,
    val popOutTileFmt: (Int) -> String,
    val closePopOutGrid: String,
    val popOutGrid: String,
    val tilePoppedOutFmt: (Int) -> String,
    val returnToGrid: String,
    val audioActive: String,
    val clickForAudio: String,
    val workspaceWindowTitle: (Int) -> String,
    val tileWindowTitle: (String, Int) -> String,
) {
    companion object {
        fun forLanguageTag(rawTag: String): DesktopUiStrings {
            val norm = DialbirdLocales.normalizeTag(rawTag).lowercase()
            return when {
                norm.startsWith("es") -> DesktopUiStrings(
                    mutedZero = "Silenciado (0%)",
                    volumeFmt = { "Volumen $it%" },
                    returnTileFmt = { "Devolver mosaico $it" },
                    popOutTileFmt = { "Desacoplar mosaico $it" },
                    closePopOutGrid = "Cerrar cuadrícula externa",
                    popOutGrid = "Desacoplar cuadrícula",
                    tilePoppedOutFmt = { "Mosaico $it — Desacoplado" },
                    returnToGrid = "Volver a la cuadrícula",
                    audioActive = "AUDIO",
                    clickForAudio = "CLIC PARA AUDIO",
                    workspaceWindowTitle = { "Dialbird — Multivista ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (Mosaico $idx)" },
                )
                norm.startsWith("zh") -> DesktopUiStrings(
                    mutedZero = "已静音 (0%)",
                    volumeFmt = { "音量 $it%" },
                    returnTileFmt = { "还原分屏 $it" },
                    popOutTileFmt = { "弹出分屏 $it" },
                    closePopOutGrid = "关闭弹出多画面",
                    popOutGrid = "弹出多画面网格",
                    tilePoppedOutFmt = { "分屏 $it — 已弹出" },
                    returnToGrid = "返回网格",
                    audioActive = "音频",
                    clickForAudio = "点击切换音频",
                    workspaceWindowTitle = { "Dialbird — 多画面 ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (分屏 $idx)" },
                )
                norm.startsWith("hi") -> DesktopUiStrings(
                    mutedZero = "म्यूट (0%)",
                    volumeFmt = { "वॉल्यूम $it%" },
                    returnTileFmt = { "टाइल $it वापस करें" },
                    popOutTileFmt = { "टाइल $it पॉप-आउट करें" },
                    closePopOutGrid = "पॉप-आउट ग्रिड बंद करें",
                    popOutGrid = "ग्रिड पॉप-आउट करें",
                    tilePoppedOutFmt = { "टाइल $it — पॉप-आउट" },
                    returnToGrid = "ग्रिड पर लौटें",
                    audioActive = "ऑडियो",
                    clickForAudio = "ऑडियो के लिए क्लिक करें",
                    workspaceWindowTitle = { "Dialbird — मल्टी-व्यू ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (टाइल $idx)" },
                )
                norm.startsWith("ar") -> DesktopUiStrings(
                    mutedZero = "مكتوم (0%)",
                    volumeFmt = { "مستوى الصوت $it%" },
                    returnTileFmt = { "إرجاع الإطار $it" },
                    popOutTileFmt = { "فصل الإطار $it" },
                    closePopOutGrid = "إغلاق الشبكة المنبثقة",
                    popOutGrid = "فصل الشبكة",
                    tilePoppedOutFmt = { "الإطار $it — نافذة منفصلة" },
                    returnToGrid = "العودة إلى الشبكة",
                    audioActive = "صوت",
                    clickForAudio = "انقر للصوت",
                    workspaceWindowTitle = { "Dialbird — العرض المتعدد ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (الإطار $idx)" },
                )
                norm.startsWith("pt") -> DesktopUiStrings(
                    mutedZero = "Sem som (0%)",
                    volumeFmt = { "Volume $it%" },
                    returnTileFmt = { "Recolocar bloco $it" },
                    popOutTileFmt = { "Destacar bloco $it" },
                    closePopOutGrid = "Fechar grade destacada",
                    popOutGrid = "Destacar grade",
                    tilePoppedOutFmt = { "Bloco $it — Destacado" },
                    returnToGrid = "Voltar para a grade",
                    audioActive = "ÁUDIO",
                    clickForAudio = "CLIQUE PARA ÁUDIO",
                    workspaceWindowTitle = { "Dialbird — Multivisualização ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (Bloco $idx)" },
                )
                norm.startsWith("fr") -> DesktopUiStrings(
                    mutedZero = "Muet (0%)",
                    volumeFmt = { "Volume $it%" },
                    returnTileFmt = { "Rattacher la vignette $it" },
                    popOutTileFmt = { "Détacher la vignette $it" },
                    closePopOutGrid = "Fermer la grille détachée",
                    popOutGrid = "Détacher la grille",
                    tilePoppedOutFmt = { "Vignette $it — Détachée" },
                    returnToGrid = "Revenir à la grille",
                    audioActive = "AUDIO",
                    clickForAudio = "CLIQUER POUR L'AUDIO",
                    workspaceWindowTitle = { "Dialbird — Multi-Vues ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (Vignette $idx)" },
                )
                else -> DesktopUiStrings(
                    mutedZero = "Muted (0%)",
                    volumeFmt = { "Volume $it%" },
                    returnTileFmt = { "Return Tile $it" },
                    popOutTileFmt = { "Pop Out Tile $it" },
                    closePopOutGrid = "Close Pop-Out Grid",
                    popOutGrid = "Pop Out Grid",
                    tilePoppedOutFmt = { "Tile $it — Popped out" },
                    returnToGrid = "Return to Grid",
                    audioActive = "AUDIO",
                    clickForAudio = "CLICK FOR AUDIO",
                    workspaceWindowTitle = { "Dialbird — Multi-View ($it)" },
                    tileWindowTitle = { title, idx -> "Dialbird — $title (Tile $idx)" },
                )
            }
        }
    }
}

@Composable
internal fun DesktopVolumeOsdPill(
    volumePercent: Int,
    desktopStrings: DesktopUiStrings,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    val clamped = volumePercent.coerceIn(0, 100)
    Column(
        modifier = modifier
            .width(164.dp)
            .clip(shape)
            .background(LocalDialbirdColors.current.overlayPanel)
            .border(1.dp, LocalDialbirdColors.current.overlayBorder, shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = if (clamped == 0) desktopStrings.mutedZero else desktopStrings.volumeFmt(clamped),
            color = LocalDialbirdColors.current.overlayText,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(LocalDialbirdColors.current.overlayDivider),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped / 100f)
                    .fillMaxHeight()
                    .background(videoAccent),
            )
        }
    }
}

/** D-25: persistent (non-expiring) notice that the libmpv video engine could not be loaded/started. */
@Composable
internal fun DesktopPlayerEngineUnavailableBanner(
    message: String,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .widthIn(max = 760.dp)
            .clip(shape)
            .background(LocalDialbirdColors.current.overlayScrimStrong)
            .border(1.dp, LocalDialbirdColors.current.overlayErrorText, shape)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text = message,
            color = LocalDialbirdColors.current.overlayErrorText,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun DesktopMultiViewPopOutBar(
    focusedTileIndex: Int,
    isTilePoppedOut: Boolean,
    isWorkspacePoppedOut: Boolean,
    desktopStrings: DesktopUiStrings,
    onTogglePopOutTile: () -> Unit,
    onTogglePopOutWorkspace: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .background(LocalDialbirdColors.current.overlayPanel)
            .border(1.dp, LocalDialbirdColors.current.overlayBorder, shape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DesktopPopOutButton(
            label = if (isTilePoppedOut) desktopStrings.returnTileFmt(focusedTileIndex + 1) else desktopStrings.popOutTileFmt(focusedTileIndex + 1),
            active = isTilePoppedOut,
            onClick = onTogglePopOutTile,
        )
        DesktopPopOutButton(
            label = if (isWorkspacePoppedOut) desktopStrings.closePopOutGrid else desktopStrings.popOutGrid,
            active = isWorkspacePoppedOut,
            onClick = onTogglePopOutWorkspace,
        )
    }
}

@Composable
internal fun DesktopPopOutButton(
    label: String,
    active: Boolean,
    maxLines: Int = 1,
    onClick: () -> Unit,
) {
    val pillShape = RoundedCornerShape(7.dp)
    var focused by remember { mutableStateOf(false) }
    val colors = LocalDialbirdColors.current
    val borderColor = when {
        focused -> colors.videoOverlayFocusRing
        active -> videoAccent
        else -> colors.overlayBorder
    }
    val fillColor = if (active || focused) colors.overlayCardFocused else colors.overlayPillIdle
    Box(
        modifier = Modifier
            .clip(pillShape)
            .background(fillColor)
            .border(if (focused) 2.dp else 1.dp, borderColor, pillShape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = if (active) videoAccent else LocalDialbirdColors.current.overlayText,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun DesktopPoppedOutSlotPlaceholder(
    slotId: Int,
    desktopStrings: DesktopUiStrings,
    onReturnToGrid: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier
            .background(CinemaGlassDarkPalette.canvas)
            .border(1.dp, LocalDialbirdColors.current.overlayBorder, RoundedCornerShape(6.dp)),
        contentAlignment = Alignment.Center,
    ) {
        val caption = desktopStrings.tilePoppedOutFmt(slotId + 1)
        val compact = useCompactReturnButton(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale)
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = if (compact) {
                Modifier.padding(4.dp).semantics { contentDescription = caption }
            } else Modifier.padding(12.dp),
        ) {
            if (!compact) Text(
                text = caption,
                color = videoAccent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            DesktopPopOutButton(
                label = desktopStrings.returnToGrid,
                active = true,
                maxLines = 2,
                onClick = onReturnToGrid,
            )
        }
    }
}

internal fun useCompactReturnButton(widthDp: Float, heightDp: Float, fontScale: Float): Boolean =
    widthDp < 152f * fontScale || heightDp < 104f * fontScale

/** The inset must paint and receive pointer input above either choice of main tile. */
internal fun detachedPipInset(layout: String, count: Int, primary: Int, zoomed: Int?): Int? {
    if (count != 2 || (zoomed != null && zoomed in 0..1) || MultiViewLayoutPreset.fromLayoutId(layout) != MultiViewLayoutPreset.PIP) {
        return null
    }
    return 1 - primary.coerceIn(0, 1)
}

@Composable
private fun PopOutMultiViewWorkspaceContent(
    layoutKey: String,
    primaryTileIndex: Int,
    zoomedTileIndex: Int?,
    tileChannels: List<ChannelEntity>,
    focusedTileIndex: Int,
    audioPlayingTileIndex: Int,
    tileErrors: Map<Int, String>,
    playbackSlots: Map<Int, PlayerSlotState>,
    playbackEngine: LibMpvPlaybackEngine,
    poppedOutTileIndices: Set<Int>,
    desktopStrings: DesktopUiStrings,
    onReturnTile: (Int) -> Unit,
    onFocusTile: (Int) -> Unit,
    onPromoteTile: (Int) -> Unit,
    onScrollVolume: (Float) -> Any?,
    volumeOsdPercent: Int?,
) {
    val inset = detachedPipInset(layoutKey, tileChannels.size, primaryTileIndex, zoomedTileIndex)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .desktopVolumeWheel(onScrollDelta = onScrollVolume),
    ) {
        AdaptiveTileLayout(
            layoutKey = layoutKey,
            modifier = Modifier.fillMaxSize().padding(4.dp),
            separating = null,
            primaryTileIndex = primaryTileIndex.coerceIn(0, tileChannels.lastIndex.coerceAtLeast(0)),
            zoomedTileIndex = zoomedTileIndex?.takeIf { it in tileChannels.indices },
        ) {
            tileChannels.forEachIndexed { idx, channel ->
                val tileModifier = Modifier.fillMaxSize().let { if (idx == inset) it.zIndex(2f) else it }
                when {
                    zoomedTileIndex != null && zoomedTileIndex in tileChannels.indices && zoomedTileIndex != idx ->
                        Box(Modifier.fillMaxSize())
                    idx in poppedOutTileIndices -> DesktopPoppedOutSlotPlaceholder(
                        slotId = idx,
                        desktopStrings = desktopStrings,
                        onReturnToGrid = { onReturnTile(idx) },
                        modifier = tileModifier,
                    )
                    else -> PopOutMultiViewTileSurface(
                        tileIndex = idx,
                        channel = channel,
                        isFocused = idx == focusedTileIndex,
                        isAudio = idx == audioPlayingTileIndex && idx !in tileErrors,
                        errorMessage = tileErrors[idx],
                        slotState = playbackSlots[idx],
                        playbackEngine = playbackEngine,
                        desktopStrings = desktopStrings,
                        onClick = { onFocusTile(idx) },
                        onDoubleClick = { onPromoteTile(idx) },
                        pipInset = inset,
                        modifier = tileModifier,
                    )
                }
            }
        }
        volumeOsdPercent?.let { pct ->
            DesktopVolumeOsdPill(
                volumePercent = pct,
                desktopStrings = desktopStrings,
                modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
            )
        }
    }
}

@Composable
private fun PopOutMultiViewTileContent(
    tileIndex: Int,
    channel: ChannelEntity,
    isFocusedAudio: Boolean,
    errorMessage: String?,
    slotState: PlayerSlotState?,
    playbackEngine: LibMpvPlaybackEngine,
    desktopStrings: DesktopUiStrings,
    onFocusAudio: () -> Unit,
    onPromoteFullscreen: () -> Unit,
    onScrollVolume: (Float) -> Any?,
    volumeOsdPercent: Int?,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .desktopVolumeWheel(onScrollDelta = onScrollVolume),
    ) {
        PopOutMultiViewTileSurface(
            tileIndex = tileIndex,
            channel = channel,
            isFocused = isFocusedAudio,
            isAudio = isFocusedAudio && errorMessage == null,
            errorMessage = errorMessage,
            slotState = slotState,
            playbackEngine = playbackEngine,
            desktopStrings = desktopStrings,
            onClick = onFocusAudio,
            onDoubleClick = onPromoteFullscreen,
            modifier = Modifier.fillMaxSize(),
        )
        volumeOsdPercent?.let { pct ->
            DesktopVolumeOsdPill(
                volumePercent = pct,
                desktopStrings = desktopStrings,
                modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
            )
        }
    }
}

internal enum class DetachedTilePresentation(val mountVideo: Boolean, val showPicture: Boolean) {
    WAITING(true, false),
    PLAYING(true, true),
    FAILED(false, false),
}

internal fun detachedTilePresentation(
    channelId: String,
    slot: PlayerSlotState?,
    error: String?,
): DetachedTilePresentation = when {
    error != null -> DetachedTilePresentation.FAILED
    slot?.channelId != channelId -> DetachedTilePresentation.WAITING
    slot.status == SlotPlaybackStatus.ERROR -> DetachedTilePresentation.FAILED
    slot.firstFrameRendered -> DetachedTilePresentation.PLAYING
    else -> DetachedTilePresentation.WAITING
}

@Composable
private fun PopOutMultiViewTileSurface(
    tileIndex: Int,
    channel: ChannelEntity,
    isFocused: Boolean,
    isAudio: Boolean,
    errorMessage: String?,
    slotState: PlayerSlotState?,
    playbackEngine: LibMpvPlaybackEngine,
    desktopStrings: DesktopUiStrings,
    onClick: () -> Unit,
    onDoubleClick: () -> Unit,
    modifier: Modifier = Modifier,
    pipInset: Int? = null,
) {
    var keyboardFocus by remember(tileIndex) { mutableStateOf(false) }
    val borderColor = when {
        keyboardFocus -> LocalDialbirdColors.current.videoOverlayFocusRing
        isAudio -> videoAccent
        isFocused -> DialbirdLiveGreen
        else -> LocalDialbirdColors.current.overlayBorder
    }
    val presentation = detachedTilePresentation(channel.channelId, slotState, errorMessage)
    val failed = presentation == DetachedTilePresentation.FAILED
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black)
            .border(2.dp, borderColor, RoundedCornerShape(6.dp))
            .onFocusChanged { keyboardFocus = it.isFocused }
            .semantics { contentDescription = channel.title }
            .combinedClickable(
                role = Role.Button,
                onClickLabel = if (!failed && !isAudio) desktopStrings.clickForAudio else null,
                onClick = { if (!failed) onClick() },
                onDoubleClick = onDoubleClick,
                onLongClick = onDoubleClick,
            ),
    ) {
        // Mount before the first decoded frame so viewport and focus reach the player.
        // Keep the last channel's pixels covered during a slot handoff.
        if (presentation.mountVideo) {
            WindowsLiveVideoSurface(
                engine = playbackEngine,
                slotId = tileIndex,
                aspectMode = VideoAspectMode.FIT,
                onBoundsChanged = null,
                modifier = Modifier.fillMaxSize(),
            )
            if (!presentation.showPicture) Box(Modifier.fillMaxSize().background(Color.Black))
        }
        if (errorMessage != null) {
            Text(
                text = errorMessage,
                color = LocalDialbirdColors.current.overlayErrorText,
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center).padding(16.dp),
            )
        }
        if (!LocalHideTileLabels.current || failed) BoxWithConstraints(
            modifier = Modifier
                .align(if (pipInset != null && tileIndex != pipInset) Alignment.TopStart else Alignment.BottomStart)
                .fillMaxWidth()
                .background(LocalDialbirdColors.current.overlayPanel)
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            // Keep the source name readable on a small inset. The action remains in semantics.
            val showHint = tileIndex != pipInset || maxWidth >= 180.dp * LocalDensity.current.fontScale
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${tileIndex + 1}. ${channel.title}",
                    color = LocalDialbirdColors.current.overlayText,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (!failed && (isAudio || showHint)) {
                    Text(
                        text = if (isAudio) desktopStrings.audioActive else desktopStrings.clickForAudio,
                        color = if (isAudio) videoAccent else LocalDialbirdColors.current.overlayTextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
