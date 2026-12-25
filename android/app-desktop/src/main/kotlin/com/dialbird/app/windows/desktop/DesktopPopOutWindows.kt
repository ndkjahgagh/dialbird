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
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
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
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdPalette
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalDialbirdLocale
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import com.dialbird.app.windows.desktop.player.WindowsLiveVideoSurface
import com.sun.jna.Platform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.awt.AWTEvent
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Image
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

internal fun adjustVolumeFromWheelDelta(
    scrollDeltaY: Float,
    uiBridge: WindowsPlatformUiBridge,
    stepFraction: Float = WindowsPlatformUiBridge.WHEEL_VOLUME_STEP_FRACTION,
): Float? {
    if (scrollDeltaY == 0f || scrollDeltaY.isNaN()) return null
    val delta = if (scrollDeltaY < 0f) stepFraction else -stepFraction
    return uiBridge.adjustMediaVolumeByStep(delta)
}

internal fun Modifier.desktopVolumeWheel(
    enabled: Boolean = true,
    onScrollDelta: (Float) -> Any?,
): Modifier = pointerInput(enabled, onScrollDelta) {
    if (!enabled) return@pointerInput
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            if (event.type == PointerEventType.Scroll) {
                val unconsumed = event.changes.firstOrNull { !it.isConsumed && it.scrollDelta.y != 0f }
                if (unconsumed != null) {
                    if (onScrollDelta(unconsumed.scrollDelta.y) != null) {
                        unconsumed.consume()
                    }
                }
            }
        }
    }
}

/**
 * Shared fullscreen keyboard shortcut handler (`F11`, `Alt+Enter`, `Escape`) reused across the main
 * window and every pop-out Multi-View / tile window (VP2-DSK-10).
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

    fun handleKeyEvent(ev: KeyEvent): Boolean = when {
        ev.type == KeyEventType.KeyDown && ev.key == Key.F11 -> {
            toggleFullscreen()
            true
        }
        ev.type == KeyEventType.KeyDown &&
            ev.isAltPressed &&
            (ev.key == Key.Enter || ev.key == Key.NumPadEnter) -> {
            toggleFullscreen()
            true
        }
        ev.type == KeyEventType.KeyDown &&
            ev.isCtrlPressed &&
            ev.isMetaPressed &&
            ev.key == Key.F -> {
            toggleFullscreen()
            true
        }
        ev.type == KeyEventType.KeyDown && ev.key == Key.Escape && isFullscreen -> {
            consumeNextEscapeKeyUp = true
            exitFullscreen()
            true
        }
        ev.type == KeyEventType.KeyUp && ev.key == Key.Escape && consumeNextEscapeKeyUp -> {
            consumeNextEscapeKeyUp = false
            true
        }
        else -> false
    }
}

/**
 * Attaches idle cursor auto-hide during fullscreen playback, focused-window Win32 media keys
 * (deduplicated with SMTC), and minimize parental relock to any desktop window (main or pop-out, VP2-DSK-10).
 */
@Composable
internal fun DesktopSecondaryWindowEffects(
    window: java.awt.Window,
    isFullscreen: Boolean,
    playbackActive: Boolean,
    store: DialbirdStore,
    appScope: CoroutineScope,
    isSmtcHandlingActive: () -> Boolean,
    isDarkTitlebar: Boolean,
    windowIcon: Image,
    minWidth: Int,
    minHeight: Int,
) {
    LaunchedEffect(window) {
        window.minimumSize = Dimension(minWidth, minHeight)
        window.setIconImage(windowIcon)
    }
    if (Platform.isWindows()) {
        LaunchedEffect(window, isDarkTitlebar) {
            Win32WindowStyle.applyTitlebarTheme(window, isDarkTitlebar)
        }
    }
    // Minimize parental relock on pop-out windows (D-20 / VP2-DSK-10).
    DisposableEffect(window) {
        val stateListener = WindowStateListener { e ->
            val iconified = (e.newState and Frame.ICONIFIED) != 0 && (e.oldState and Frame.ICONIFIED) == 0
            if (iconified) {
                store.relockOnHostDeactivated()
            }
        }
        window.addWindowStateListener(stateListener)
        onDispose { window.removeWindowStateListener(stateListener) }
    }
    // Focused-window hardware media keys on pop-out windows (VP2-DSK-10).
    DisposableEffect(window, store) {
        val hook = if (Platform.isWindows()) {
            Win32MediaKeyHook.install(
                window = window,
                isSmtcHandlingActive = isSmtcHandlingActive,
            ) { vkCode ->
                appScope.launch { DesktopMediaKeys.dispatch(store, vkCode) }
            }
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
    )
}

@Composable
internal fun DesktopIdleCursorEffect(
    window: java.awt.Window,
    isFullscreen: Boolean,
    isPlaybackActive: Boolean,
) {
    val idleCursorController = remember { IdleCursorController() }
    val blankCursor = remember { IdleCursorController.createTransparentBlankCursor() }

    DisposableEffect(window, blankCursor) {
        if (GraphicsEnvironment.isHeadless()) {
            onDispose { }
        } else {
            val toolkit = Toolkit.getDefaultToolkit()
            val awtListener = AWTEventListener { event ->
                val src = event.source
                val belongsToWindow = src === window ||
                    (src is java.awt.Component && SwingUtilities.getWindowAncestor(src) === window)
                if (belongsToWindow) {
                    val wasHidden = idleCursorController.onUserActivity()
                    if (wasHidden) {
                        IdleCursorController.applyCursorHidden(window, blankCursor, hidden = false)
                    }
                }
            }
            val mask = AWTEvent.MOUSE_MOTION_EVENT_MASK or
                AWTEvent.MOUSE_EVENT_MASK or
                AWTEvent.MOUSE_WHEEL_EVENT_MASK or
                AWTEvent.KEY_EVENT_MASK
            toolkit.addAWTEventListener(awtListener, mask)
            onDispose {
                toolkit.removeAWTEventListener(awtListener)
                IdleCursorController.applyCursorHidden(window, blankCursor, hidden = false)
            }
        }
    }

    LaunchedEffect(window, isFullscreen, isPlaybackActive) {
        val shouldHideNow = idleCursorController.updatePlaybackContext(
            fullscreen = isFullscreen,
            playbackActive = isPlaybackActive,
        )
        if (!isFullscreen || !isPlaybackActive) {
            IdleCursorController.applyCursorHidden(window, blankCursor, hidden = false)
            return@LaunchedEffect
        }
        IdleCursorController.applyCursorHidden(window, blankCursor, hidden = shouldHideNow)
        while (true) {
            val sleepMs = if (idleCursorController.isCursorHidden) {
                500L
            } else {
                idleCursorController.remainingUntilHideMs().coerceAtLeast(100L)
            }
            delay(sleepMs)
            if (!idleCursorController.isCursorHidden && idleCursorController.evaluate()) {
                IdleCursorController.applyCursorHidden(window, blankCursor, hidden = true)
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
    appScope: CoroutineScope,
    uiBridge: WindowsPlatformUiBridge,
    activePalette: DialbirdPalette,
    activeLocale: Locale,
    activeDesktopStrings: DesktopUiStrings,
    desktopWindowIcon: Image,
    popOutMultiViewWorkspace: Boolean,
    poppedOutTileIndices: Set<Int>,
    volumeOsdPercent: Int?,
    isSmtcHandlingActive: () -> Boolean,
    onCloseWorkspace: () -> Unit,
    onReturnTile: (Int) -> Unit,
    onPromoteFromWorkspace: (Int) -> Unit,
    onPromoteFromTile: (Int) -> Unit,
    onShowVolumeOsd: (Float) -> Unit,
) {
    if (popOutMultiViewWorkspace &&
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
            onPreviewKeyEvent = fullscreenState::handleKeyEvent,
        ) {
            DesktopSecondaryWindowEffects(
                window = window,
                isFullscreen = fullscreenState.isFullscreen,
                playbackActive = mv.tileChannels.isNotEmpty(),
                store = store,
                appScope = appScope,
                isSmtcHandlingActive = isSmtcHandlingActive,
                isDarkTitlebar = activePalette.isDark,
                windowIcon = desktopWindowIcon,
                minWidth = 640,
                minHeight = 380,
            )
            CompositionLocalProvider(LocalDialbirdLocale provides activeLocale) {
                ProvideAppResourceLocale(activeLocale) {
                    DialbirdAppTheme(palette = activePalette, locale = activeLocale) {
                        PopOutMultiViewWorkspaceContent(
                            tileChannels = mv.tileChannels,
                            focusedTileIndex = mv.focusedTileIndex,
                            audioPlayingTileIndex = mv.audioPlayingTileIndex,
                            tileErrors = mv.tileErrors,
                            playbackSlots = playbackSlots,
                            playbackEngine = rawPlaybackEngine,
                            poppedOutTileIndices = poppedOutTileIndices,
                            desktopStrings = activeDesktopStrings,
                            onReturnTile = onReturnTile,
                            onFocusTile = { store.focusMultiViewTile(it) },
                            onPromoteTile = onPromoteFromWorkspace,
                            onScrollVolume = { deltaY ->
                                adjustVolumeFromWheelDelta(deltaY, uiBridge)?.also(onShowVolumeOsd)
                            },
                            volumeOsdPercent = volumeOsdPercent,
                        )
                    }
                }
            }
        }
    }

    if (!uiState.singlePlayer.isSinglePlayerOpen && uiState.activeSection == NavSection.MULTI_VIEW) {
        for (tileIdx in poppedOutTileIndices.sorted()) {
            val channel = uiState.multiView.tileChannels.getOrNull(tileIdx) ?: continue
            key(tileIdx) {
                val tileWindowState = rememberWindowState(width = 720.dp, height = 430.dp)
                val fullscreenState = remember(tileWindowState) { DesktopFullscreenToggleState(tileWindowState) }
                Window(
                    onCloseRequest = { onReturnTile(tileIdx) },
                    state = tileWindowState,
                    title = activeDesktopStrings.tileWindowTitle(channel.title, tileIdx + 1),
                    onPreviewKeyEvent = fullscreenState::handleKeyEvent,
                ) {
                    DesktopSecondaryWindowEffects(
                        window = window,
                        isFullscreen = fullscreenState.isFullscreen,
                        playbackActive = true,
                        store = store,
                        appScope = appScope,
                        isSmtcHandlingActive = isSmtcHandlingActive,
                        isDarkTitlebar = activePalette.isDark,
                        windowIcon = desktopWindowIcon,
                        minWidth = 400,
                        minHeight = 250,
                    )
                    CompositionLocalProvider(LocalDialbirdLocale provides activeLocale) {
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
                                    onFocusAudio = { store.focusMultiViewTile(tileIdx) },
                                    onPromoteFullscreen = { onPromoteFromTile(tileIdx) },
                                    onScrollVolume = { deltaY ->
                                        adjustVolumeFromWheelDelta(deltaY, uiBridge)?.also(onShowVolumeOsd)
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
            .background(Color(0xE00A1016))
            .border(1.dp, Color(0x6652D1E8), shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = if (clamped == 0) desktopStrings.mutedZero else desktopStrings.volumeFmt(clamped),
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Color(0x33FFFFFF)),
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
            .background(Color(0xF0301010))
            .border(1.dp, Color(0xAAE57373), shape)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            text = message,
            color = Color.White,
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
            .background(Color(0xDE0A1016))
            .border(1.dp, Color(0x4D5E7790), shape)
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
    onClick: () -> Unit,
) {
    val pillShape = RoundedCornerShape(7.dp)
    val borderColor = if (active) videoAccent else Color(0x4D5E7790)
    val fillColor = if (active) Color(0x3352D1E8) else Color(0xAA101923)
    Box(
        modifier = Modifier
            .clip(pillShape)
            .background(fillColor)
            .border(1.dp, borderColor, pillShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = if (active) videoAccent else Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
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
    Box(
        modifier = modifier
            .background(Color(0xFF0A1016))
            .border(1.dp, Color(0x5552D1E8), RoundedCornerShape(6.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(12.dp),
        ) {
            Text(
                text = desktopStrings.tilePoppedOutFmt(slotId + 1),
                color = videoAccent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            DesktopPopOutButton(
                label = desktopStrings.returnToGrid,
                active = true,
                onClick = onReturnToGrid,
            )
        }
    }
}

@Composable
private fun PopOutMultiViewWorkspaceContent(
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
    val rows = if (tileChannels.size <= 2) {
        listOf(tileChannels.indices.toList())
    } else {
        tileChannels.indices.toList().chunked(2)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .desktopVolumeWheel(onScrollDelta = onScrollVolume),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            rows.forEach { rowIndices ->
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    rowIndices.forEach { idx ->
                        val ch = tileChannels[idx]
                        if (idx in poppedOutTileIndices) {
                            DesktopPoppedOutSlotPlaceholder(
                                slotId = idx,
                                desktopStrings = desktopStrings,
                                onReturnToGrid = { onReturnTile(idx) },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        } else {
                            PopOutMultiViewTileSurface(
                                tileIndex = idx,
                                channel = ch,
                                isFocused = idx == focusedTileIndex,
                                isAudio = idx == audioPlayingTileIndex && idx !in tileErrors,
                                errorMessage = tileErrors[idx],
                                slotState = playbackSlots[idx],
                                playbackEngine = playbackEngine,
                                desktopStrings = desktopStrings,
                                onClick = { onFocusTile(idx) },
                                onDoubleClick = { onPromoteTile(idx) },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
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
) {
    var keyboardFocus by remember(tileIndex) { mutableStateOf(false) }
    val borderColor = when {
        keyboardFocus -> Color.White
        isAudio -> videoAccent
        isFocused -> DialbirdLiveGreen
        else -> Color(0x335E7790)
    }
    val showPicture = slotState != null &&
        slotState.firstFrameRendered &&
        slotState.status != SlotPlaybackStatus.ERROR &&
        slotState.channelId == channel.channelId
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black)
            .border(2.dp, borderColor, RoundedCornerShape(6.dp))
            .onFocusChanged { keyboardFocus = it.isFocused }
            .semantics { contentDescription = channel.title }
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onDoubleClick = onDoubleClick,
                onLongClick = onDoubleClick,
            ),
    ) {
        if (showPicture) {
            WindowsLiveVideoSurface(
                engine = playbackEngine,
                slotId = tileIndex,
                aspectMode = VideoAspectMode.FIT,
                onBoundsChanged = null,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (errorMessage != null) {
            Text(
                text = errorMessage,
                color = Color(0xFFFCA5A5),
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center).padding(16.dp),
            )
        }
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color(0xE60A1016))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${tileIndex + 1}. ${channel.title}",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (isAudio) desktopStrings.audioActive else desktopStrings.clickForAudio,
                color = if (isAudio) videoAccent else Color(0xFF94A8BE),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
