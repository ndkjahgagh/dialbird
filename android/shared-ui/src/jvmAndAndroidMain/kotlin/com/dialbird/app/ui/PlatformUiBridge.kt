package com.dialbird.app.ui

import com.dialbird.app.DialbirdBuildConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.TextCue
import com.dialbird.app.player.TrackType
import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.recording.MultipartTimeline
import com.dialbird.app.ui.theme.LocalDialbirdLocale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

data class VideoBoundsPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

data class SavedRecordingPlaybackState(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isEnded: Boolean = false,
    val hasError: Boolean = false,
    val currentPartIndex: Int = 0,
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val partDurationsMs: List<Long> = emptyList(),
    val playWhenReady: Boolean = isPlaying,
)

data class SavedRecordingTracks(
    val audio: List<MediaTrackOption> = emptyList(),
    val subtitles: List<MediaTrackOption> = emptyList(),
)

private val noRecordingTracks: StateFlow<SavedRecordingTracks> = MutableStateFlow(SavedRecordingTracks())

interface PlatformSavedRecordingPlayer {
    val state: StateFlow<SavedRecordingPlaybackState>
    val tracks: StateFlow<SavedRecordingTracks> get() = noRecordingTracks
    val displayAspectRatio: Float? get() = null
    fun selectTrack(type: TrackType, option: MediaTrackOption?) = Unit
    fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long)
    fun appendMediaItems(uriStrings: List<String>)
    fun prepareAndPlay()
    fun play()
    fun pause()
    fun setPlayWhenReady(playWhenReady: Boolean)
    fun seekTo(partIndex: Int, positionMs: Long)
    fun setPlaybackSpeed(speed: Float)
    fun release()
}

fun interface SavedRecordingPlayerFactory {
    fun create(
        channelId: String?,
        smbRelativePath: String,
        expectedTargetId: String,
        isGrowingProvider: () -> Boolean,
        httpHeaders: Map<String, String>,
        allowedHttpOriginBaseUrl: String?,
    ): PlatformSavedRecordingPlayer

    /**
     * `M130`: Split-recording-aware overload allowing external SMB/SAF sources (part 0) to stop
     * polling once capture has fallen back to internal storage (`trackedUris.size > 1`).
     */
    fun createForSplitGrowing(
        channelId: String?,
        smbRelativePath: String,
        expectedTargetId: String,
        isGrowingProvider: () -> Boolean,
        isExternalPartGrowingProvider: () -> Boolean,
        httpHeaders: Map<String, String>,
        allowedHttpOriginBaseUrl: String?,
    ): PlatformSavedRecordingPlayer = create(
        channelId = channelId,
        smbRelativePath = smbRelativePath,
        expectedTargetId = expectedTargetId,
        isGrowingProvider = isGrowingProvider,
        httpHeaders = httpHeaders,
        allowedHttpOriginBaseUrl = allowedHttpOriginBaseUrl,
    )
}

class NoopSavedRecordingPlayer : PlatformSavedRecordingPlayer {
    private val _state = MutableStateFlow(SavedRecordingPlaybackState())
    override val state: StateFlow<SavedRecordingPlaybackState> = _state

    override fun setMediaItems(uriStrings: List<String>, startPartIndex: Int, startPositionMs: Long) {
        _state.value = _state.value.copy(
            currentPartIndex = startPartIndex.coerceAtLeast(0),
            currentPositionMs = startPositionMs.coerceAtLeast(0L),
            partDurationsMs = List(uriStrings.size.coerceAtLeast(1)) { 0L },
        )
    }

    override fun appendMediaItems(uriStrings: List<String>) {
        if (uriStrings.isEmpty()) return
        _state.value = _state.value.copy(
            partDurationsMs = _state.value.partDurationsMs + List(uriStrings.size) { 0L },
        )
    }

    override fun prepareAndPlay() {
        _state.value = _state.value.copy(isPlaying = true, playWhenReady = true, isBuffering = false)
    }

    override fun play() {
        _state.value = _state.value.copy(isPlaying = true, playWhenReady = true)
    }

    override fun pause() {
        _state.value = _state.value.copy(isPlaying = false, playWhenReady = false)
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        _state.value = _state.value.copy(isPlaying = playWhenReady, playWhenReady = playWhenReady)
    }

    override fun seekTo(partIndex: Int, positionMs: Long) {
        _state.value = _state.value.copy(
            currentPartIndex = partIndex.coerceAtLeast(0),
            currentPositionMs = positionMs.coerceAtLeast(0L),
        )
    }

    override fun setPlaybackSpeed(speed: Float) = Unit
    override fun release() = Unit
}

interface CastUiDelegate {
    @Composable
    fun ToolbarBadge(
        castState: com.dialbird.app.cast.CastSessionUiState,
        onClick: () -> Unit,
        modifier: Modifier,
    )

    @Composable
    fun MiniBar(
        store: DialbirdStore,
        onOpenRemote: () -> Unit,
        modifier: Modifier,
    )

    @Composable
    fun RemotePlayerOverlay(
        store: DialbirdStore,
        channelTitle: String,
        channelSubtitle: String,
        logoUrl: String,
        isLive: Boolean,
        hasFeedOptions: Boolean,
        feedOptionsCount: Int,
        onOpenRoutePicker: () -> Unit,
        onOpenMiniGuide: () -> Unit,
        onOpenRecents: () -> Unit,
        onOpenBroadcastPicker: () -> Unit,
        onOpenSleepTimer: () -> Unit,
        onCloseToMiniController: () -> Unit,
    )

    @Composable
    fun CredentialWarningDialog(
        onCancel: () -> Unit,
        onContinue: () -> Unit,
    )
}

interface PlatformArtworkHost {
    fun defaultImageLoader(): ImageLoader
    fun getOrCreateJellyfinImageLoader(allowedOrigin: okhttp3.HttpUrl?): ImageLoader?
    fun evictJellyfinDiskCacheKeysAsync(keys: Collection<String>) = Unit
}

interface PlatformUiBridge {
    val supportsSavedPip: Boolean get() = false
    fun setSavedPipPlayer(player: PlatformSavedRecordingPlayer, attached: Boolean) = Unit
    fun enterSavedPip() = Unit

    /** The host scheduler cannot resume a sleeping computer for a future capture. */
    val recordingRequiresAwakeHost: Boolean get() = false

    /** Fresh app-owned local file, within the platform player's allowed roots. */
    fun createDemoClipFile(): java.io.File? = null

    /** Pass the exact file from this invocation, even when preparations overlap. */
    fun createDemoPlayer(
        file: java.io.File,
        factory: SavedRecordingPlayerFactory?,
    ): PlatformSavedRecordingPlayer = checkNotNull(factory).create(null, "", "", { false }, emptyMap(), null)

    val versionName: String get() = DialbirdBuildConstants.VERSION_NAME
    fun activeLocale(): Locale = Locale.getDefault()
    fun copyToClipboard(label: String, text: String, sensitive: Boolean = false): Boolean = false
    fun readClipboardText(): String = ""
    /**
     * True when [uriString] is a local playlist document this platform can read and the user chose (Android: a SAF
     * `content://` URI with a persisted grant; Desktop: an existing readable file). Safe default: nothing is local,
     * so an arbitrary typed `file:` URI never bypasses the editor's http(s) validation.
     */
    fun hasPersistedReadPermission(uriString: String): Boolean = false

    /** Optional label for an explicitly picked or previously granted playlist. Called on IO. */
    fun playlistDocumentName(uriString: String): String? = null

    /** Persists read access to a document the user picked or typed; false when it cannot be read. */
    fun takePersistableReadPermission(uriString: String): Boolean = false
    fun sharePlainText(title: String, text: String): Boolean = false
    fun openExternalUrl(url: String): Boolean = false
    fun copyPlaybackDetails(store: DialbirdStore) = Unit
    fun openCurrentStreamInExternalPlayer(store: DialbirdStore) = Unit
    fun openChannelInExternalPlayer(store: DialbirdStore, channel: ChannelEntity) = Unit
    fun hasExactAlarmPermission(): Boolean = true
    fun hasNotificationPermission(): Boolean = true
    fun isBiometricParentalAvailable(): Boolean = false
    fun launchBiometricPrompt(
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onKeyInvalidated: () -> Unit,
        onFailure: (String?) -> Unit,
        onCancelled: () -> Unit = {},
    ) {
        onFailure(null)
    }
    fun getScreenBrightnessFraction(): Float = 0.5f
    fun setScreenBrightnessFraction(fraction: Float) = Unit
    fun restoreScreenBrightness() = Unit
    fun getMediaVolumeFraction(): Float = 0.5f
    fun setMediaVolumeFraction(fraction: Float) = Unit
    fun readAssetText(assetPath: String): String = ""
    suspend fun prefillMultipartTimeline(timeline: MultipartTimeline, uriStrings: List<String>) =
        prefillLocalRecordingParts(timeline, uriStrings)
}

val LocalDialbirdPlatformUi = staticCompositionLocalOf<PlatformUiBridge> {
    object : PlatformUiBridge {}
}

val LocalPlatformArtworkHost = staticCompositionLocalOf<PlatformArtworkHost?> { null }

val LocalPlatformVideoSurface = staticCompositionLocalOf<
    (@Composable (
        slotId: Int,
        aspectMode: VideoAspectMode,
        useTextureView: Boolean,
        isOverlaySurface: Boolean,
        onBoundsChanged: ((VideoBoundsPx?) -> Unit)?,
        modifier: Modifier,
    ) -> Unit)?
> { null }

val LocalPlatformSavedVideoSurface = staticCompositionLocalOf<
    (@Composable (player: PlatformSavedRecordingPlayer, modifier: Modifier) -> Unit)?
> { null }

val LocalPlatformSubtitleOverlay = staticCompositionLocalOf<
    (@Composable (
        cues: List<TextCue>,
        captionStyle: CaptionStylePrefs,
        systemCaptionStyleEnabled: Boolean,
        modifier: Modifier,
    ) -> Unit)?
> { null }

val LocalSavedRecordingPlayerFactory = staticCompositionLocalOf<SavedRecordingPlayerFactory?> { null }

val LocalCastUiSlot = staticCompositionLocalOf<CastUiDelegate?> { null }

/** Launches system/Android TV voice recognition via RecognizerIntent (zero RECORD_AUDIO permission). */
val LocalLaunchVoiceSearch = staticCompositionLocalOf<((prompt: String?, onResult: (String) -> Unit) -> Unit)?> { null }

val LocalIsVoiceSearchAvailable = staticCompositionLocalOf { false }

val LocalLaunchDvrFolderPicker = staticCompositionLocalOf<((onResult: (String?) -> Unit) -> Unit)?> { null }

/** G01: Optional platform launcher for a read-only Local Media folder picker. */
val LocalLaunchLocalMediaFolderPicker = staticCompositionLocalOf<((onResult: (String?) -> Unit) -> Unit)?> { null }

/** G01: Optional platform launcher for a read-only Local Media single-file picker. */
val LocalLaunchLocalMediaFilePicker = staticCompositionLocalOf<((onResult: (String?) -> Unit) -> Unit)?> { null }

/** Opens the confirmed LAN DVR pairing reset. Null where the host does not serve paired companion devices. */
val LocalRequestCompanionPairingReset = staticCompositionLocalOf<(() -> Unit)?> { null }

val LocalShowCastPicker = staticCompositionLocalOf<(() -> Unit)?> { null }

val LocalCastChannel = staticCompositionLocalOf<((ChannelEntity) -> Unit)?> { null }

/** Desktop window fullscreen toggle callback supplied by `:app-desktop`. */
val LocalToggleFullscreen = staticCompositionLocalOf<(() -> Unit)?> { null }

/** Desktop mute toggle callback supplied by `:app-desktop` (`M` key / tray / player bar). */
val LocalDesktopMuteToggle = staticCompositionLocalOf<(() -> Unit)?> { null }

/** Extra desktop-only open-source notices (e.g. libmpv, JNA, Skiko) merged into [OpenSourceLicensesDialog]. */
val LocalPlatformExtraOssComponents = staticCompositionLocalOf<List<com.dialbird.app.ui.settings.OssComponent>> { emptyList() }

@Composable
fun PlatformVideoSurface(
    slotId: Int,
    aspectMode: VideoAspectMode,
    useTextureView: Boolean,
    isOverlaySurface: Boolean = false,
    onBoundsChanged: ((VideoBoundsPx?) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val renderer = LocalPlatformVideoSurface.current
    if (renderer != null) {
        renderer(slotId, aspectMode, useTextureView, isOverlaySurface, onBoundsChanged, modifier)
    } else {
        Box(modifier = modifier.background(Color.Black))
    }
}

@Composable
fun PlatformSavedVideoSurface(
    player: PlatformSavedRecordingPlayer,
    modifier: Modifier = Modifier,
) {
    val renderer = LocalPlatformSavedVideoSurface.current
    if (renderer != null) {
        renderer(player, modifier)
    } else {
        Box(modifier = modifier.background(Color.Black))
    }
}

// Keep the renderer contract stable while allowing Android to apply the same
// transform after replacing the default foreground with the user's OS color.
val LocalCaptionHdr = staticCompositionLocalOf { false }

fun captionForegroundForOutput(argb: Int, isHdr: Boolean): Int {
    if (!isHdr) return argb
    fun channel(shift: Int, factor: Float) =
        (((argb ushr shift) and 0xff) * factor).roundToInt() shl shift
    return channel(24, 0.88f) or channel(16, 0.78f) or channel(8, 0.78f) or channel(0, 0.78f)
}

@Composable
fun PlatformSubtitleOverlay(
    cues: List<TextCue>,
    captionStyle: CaptionStylePrefs,
    systemCaptionStyleEnabled: Boolean,
    modifier: Modifier = Modifier,
    isHdr: Boolean = false,
) {
    val overrideRenderer = LocalPlatformSubtitleOverlay.current
    if (overrideRenderer != null) {
        CompositionLocalProvider(LocalCaptionHdr provides isHdr) {
            overrideRenderer(cues, captionStyle, systemCaptionStyleEnabled, modifier)
        }
        return
    }
    if (cues.isEmpty()) return
    // The incoming style already includes the output transform, even when following OS defaults.
    val normalized = captionStyle.normalized()
    val density = LocalDensity.current.density
    val fgColor = Color(normalized.textColorArgb)
    val bgColor = Color.Black.copy(alpha = (normalized.bgAlphaPercent / 100f).coerceIn(0f, 1f))
    val fontSize = (18f * (normalized.textScalePercent / 100f)).sp
    val edgeShadow = when (normalized.edgeType) {
        2 -> Shadow(
            color = Color.Black.copy(alpha = 0.85f),
            offset = Offset(1.5f * density, 1.5f * density),
            blurRadius = 3f * density,
        )
        1 -> Shadow(
            color = Color.Black,
            offset = Offset(0f, 0f),
            blurRadius = 2f * density,
        )
        else -> null
    }
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            cues.forEach { cue ->
                val text = cue.text.trim()
                if (text.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .background(bgColor, RoundedCornerShape(6.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (normalized.edgeType == 1) {
                            Text(
                                text = text,
                                modifier = Modifier.clearAndSetSemantics { },
                                color = Color.Black,
                                fontSize = fontSize,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center,
                                style = TextStyle(
                                    drawStyle = Stroke(width = 3.5f * density, join = StrokeJoin.Round),
                                ),
                            )
                        }
                        Text(
                            text = text,
                            color = fgColor,
                            fontSize = fontSize,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center,
                            style = TextStyle(shadow = edgeShadow),
                        )
                    }
                }
            }
        }
    }
}

@Composable
expect fun rememberPlatformArtworkHost(): PlatformArtworkHost

@Composable
fun rememberDialbirdLocale(appLanguageTag: String = ""): Locale {
    val localLocale = LocalDialbirdLocale.current
    if (localLocale != null) return localLocale
    val bridge = LocalDialbirdPlatformUi.current
    return remember(appLanguageTag, bridge) {
        if (appLanguageTag.isNotBlank()) {
            DialbirdLocales.resolveLocaleForTag(appLanguageTag)
        } else {
            bridge.activeLocale()
        }
    }
}

/** Triggers [onSecondaryClick] on mouse right-click (`PointerEventType.Press` + secondary button). */
fun Modifier.dialbirdSecondaryClick(onSecondaryClick: (() -> Unit)?): Modifier =
    if (onSecondaryClick == null) this else then(SecondaryClickElement(onSecondaryClick))

private data class SecondaryClickElement(val click: () -> Unit) : ModifierNodeElement<SecondaryClickNode>() {
    override fun create() = SecondaryClickNode(click)
    override fun update(node: SecondaryClickNode) {
        node.click = click
    }
}

private class SecondaryClickNode(var click: () -> Unit) : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass != PointerEventPass.Main || pointerEvent.type != PointerEventType.Press ||
            !pointerEvent.buttons.isSecondaryPressed || pointerEvent.changes.any { it.isConsumed }
        ) return
        pointerEvent.changes.forEach { it.consume() }
        click()
    }

    override fun onCancelPointerInput() = Unit
}
