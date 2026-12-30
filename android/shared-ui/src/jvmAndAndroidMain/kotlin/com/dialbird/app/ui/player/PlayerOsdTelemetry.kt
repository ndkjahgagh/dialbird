package com.dialbird.app.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.focus.focusProperties
import com.dialbird.app.ui.PlatformSystemInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.player.PremiumFormatFormatter
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.player.VerifiedStreamStatsFormatter
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.vm.PlaybackDiagnosticsUiState
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.player_radio_station_badge
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

private val PLAYER_RESOLUTION_PILLS = setOf("8K", "4K", "1440p", "1080p", "720p")
private const val STREAM_LOCK_POPUP_TIMEOUT_MS = 6_000L

@Immutable
private data class OsdFormatBadgeKey(
    val width: Int,
    val height: Int,
    val fpsInt: Int,
    val isRadio: Boolean,
    val outputReady: Boolean,
    val popupPills: List<String>,
)

@Stable
internal class PlayerDiagnosticsState {
    var lockDiag by mutableStateOf<StreamDiagnosticsSnapshot?>(null)
    var popupPills by mutableStateOf<List<String>>(emptyList())
    var showStreamLockPopup by mutableStateOf(false)
    var outputReady by mutableStateOf(false)
    var isRadioStation by mutableStateOf(false)
    var memorySample by mutableStateOf<ProcessMemorySample?>(null)
}

private data class TelemetrySlotProjection(
    val prepGen: Long = 0L,
    val activeEngineBackend: String = "",
    val firstFrameRendered: Boolean = false,
    val isRadio: Boolean = false,
    val channelId: String = "",
    val status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
    val isPlaying: Boolean = false,
    val selectedAudioKey: String = "",
)

/**
 * UI-PB-P1-1: Dedicated leaf composable that collects only the minimal slot-0 projection needed
 * for diagnostics/format badges (via `.map { ... }.distinctUntilChanged()`) and runs the 1 Hz
 * `captureCurrentDiagnostics(0)` poller. `PlayerScreen` never reads `diagnosticsState` fields, so
 * root composition never recomposes per-frame or at 1 Hz.
 */
@Composable
internal fun PlayerTelemetryCollectorLeaf(
    viewModel: DialbirdStore,
    playbackSessionKey: String,
    activeChannelId: String,
    isLiveStream: Boolean,
    errorMessage: String?,
    decodedWidth: Int,
    isCasting: Boolean,
    showOsd: Boolean,
    showStatsForNerds: Boolean,
    showFormatBadges: Boolean,
    diagnosticsState: PlayerDiagnosticsState,
) {
    val playerPoolRevision by viewModel.playerPoolRevision.collectAsStateMultiplatform()
    val slotProj by remember(viewModel) {
        viewModel.playbackEngine.slots
            .map { slots ->
                val s = slots[0]
                if (s == null) {
                    TelemetrySlotProjection()
                } else {
                    val selectedAudio = s.audioTracks.firstOrNull { it.isSelected }
                    TelemetrySlotProjection(
                        prepGen = s.prepGen,
                        activeEngineBackend = s.activeEngineBackend,
                        firstFrameRendered = s.firstFrameRendered,
                        isRadio = s.isRadio,
                        channelId = s.channelId,
                        status = s.status,
                        isPlaying = s.isPlaying,
                        selectedAudioKey = selectedAudio?.let {
                            "${it.groupIndex}:${it.trackIndex}:${it.trackId}:${it.label}"
                        }.orEmpty(),
                    )
                }
            }
            .distinctUntilChanged()
    }.collectAsStateMultiplatform(initial = TelemetrySlotProjection())

    val isRadioStation = !isCasting && isLiveStream && errorMessage == null &&
        slotProj.isRadio && slotProj.channelId == activeChannelId && !slotProj.firstFrameRendered
    val outputReady = slotProj.firstFrameRendered || isRadioStation
    val streamLockKey = "$playbackSessionKey|${slotProj.prepGen}|${slotProj.activeEngineBackend}"
    var streamLockPopupShown by remember(streamLockKey) { mutableStateOf(false) }

    LaunchedEffect(outputReady, isRadioStation) {
        diagnosticsState.outputReady = outputReady
        diagnosticsState.isRadioStation = isRadioStation
    }

    LaunchedEffect(streamLockKey) {
        diagnosticsState.lockDiag = null
        diagnosticsState.popupPills = emptyList()
        diagnosticsState.showStreamLockPopup = false
    }

    val needSnapshot = !isCasting && (
        showStatsForNerds ||
            (showFormatBadges && (showOsd || diagnosticsState.showStreamLockPopup || !streamLockPopupShown))
        )

    val telemetryPollKey = remember(
        streamLockKey,
        slotProj.selectedAudioKey,
        outputReady,
        playerPoolRevision,
        needSnapshot,
        showStatsForNerds,
        slotProj.status,
        slotProj.isPlaying,
    ) {
        listOf(
            streamLockKey,
            slotProj.selectedAudioKey,
            outputReady,
            playerPoolRevision,
            needSnapshot,
            showStatsForNerds,
            slotProj.status,
            slotProj.isPlaying,
        )
    }

    // AND-BUG-7: Never clear lockDiag/popupPills on pause/resume/OSD toggle (only streamLockKey clears them),
    // and suspend 1 Hz polling while backgrounded via PlatformRepeatWhileStarted.
    PlatformRepeatWhileStarted(key1 = telemetryPollKey) {
        if (!needSnapshot || (!outputReady && !showStatsForNerds)) return@PlatformRepeatWhileStarted
        while (true) {
            val sampled = if (showStatsForNerds) {
                val cached = diagnosticsState.memorySample
                val nowMs = PlatformSystemInfo.elapsedRealtimeMs()
                val samplePss = cached == null || nowMs - cached.pssTimeMs >= 10_000L
                withContext(Dispatchers.IO) {
                    sampleProcessMemory(
                        includePss = samplePss,
                        fallbackPssMb = cached?.pssMb,
                        pssTimeMs = if (samplePss) nowMs else cached?.pssTimeMs ?: nowMs,
                    )
                }
            } else null
            // Publish both observations in a single main-thread turn.
            val snap = viewModel.captureCurrentDiagnostics(0)
            diagnosticsState.memorySample = sampled
            diagnosticsState.lockDiag = snap
            val nextPills = if (snap == null) {
                emptyList()
            } else {
                PremiumFormatFormatter.buildPopupBadgePills(
                    hdrFormat = snap.hdrFormat,
                    dolbyVisionProfile = snap.dolbyVisionProfile,
                    audioMime = snap.audioMime,
                    audioCodec = snap.audioMime.substringAfter('/'),
                    audioObjectFormat = snap.audioObjectFormat,
                    isImaxEnhanced = snap.isImaxEnhanced,
                    width = snap.videoWidth,
                    height = snap.videoHeight,
                    audioOutput = snap.audioOutput,
                )
            }
            if (diagnosticsState.popupPills != nextPills) {
                diagnosticsState.popupPills = nextPills
            }
            delay(1_000L)
        }
    }

    // Bound post-outputReady lock polling so genuinely metadata-less/silent streams stop 1 Hz
    // diagnostic capture after a short lock window even when popupPills stays empty.
    val awaitingStreamLockPopup = !isCasting && showFormatBadges && !showStatsForNerds &&
        !streamLockPopupShown && outputReady
    PlatformRepeatWhileStarted(key1 = streamLockKey, key2 = awaitingStreamLockPopup) {
        if (!awaitingStreamLockPopup) return@PlatformRepeatWhileStarted
        delay(STREAM_LOCK_POPUP_TIMEOUT_MS)
        if (!streamLockPopupShown) {
            streamLockPopupShown = true
        }
    }

    val currentPopupPills = diagnosticsState.popupPills
    LaunchedEffect(
        streamLockKey,
        showFormatBadges,
        showStatsForNerds,
        slotProj.firstFrameRendered,
        outputReady,
        decodedWidth,
        currentPopupPills,
    ) {
        if (showFormatBadges && !showStatsForNerds && !streamLockPopupShown &&
            outputReady && currentPopupPills.isNotEmpty()
        ) {
            streamLockPopupShown = true
            diagnosticsState.showStreamLockPopup = true
        }
    }

    val popupVisible = diagnosticsState.showStreamLockPopup
    LaunchedEffect(popupVisible, streamLockKey) {
        if (popupVisible) {
            delay(3_500L)
            diagnosticsState.showStreamLockPopup = false
        }
    }
}

@Composable
internal fun PlayerStatsOverlayHost(
    diagnosticsState: PlayerDiagnosticsState,
    sp: ActivePlaybackState,
    pgsHdrBrightnessPercent: Int,
    useLibassForAss: Boolean,
    modifier: Modifier = Modifier,
    playbackDiagnosticsFlow: StateFlow<PlaybackDiagnosticsUiState>? = null,
    onCopyRedactedDetails: (() -> Unit)? = null,
) {
    val emptyFlow = remember { MutableStateFlow(PlaybackDiagnosticsUiState()) }
    val playbackDiagnostics by (playbackDiagnosticsFlow ?: emptyFlow).collectAsStateMultiplatform()
    StatsForNerdsOverlay(
        diag = diagnosticsState.lockDiag,
        sp = sp,
        pgsHdrBrightnessPercent = pgsHdrBrightnessPercent,
        useLibassForAss = useLibassForAss,
        memorySample = diagnosticsState.memorySample,
        modifier = modifier,
        playbackDiagnostics = playbackDiagnostics,
        onCopyRedactedDetails = onCopyRedactedDetails,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerStreamLockPopupHost(
    diagnosticsState: PlayerDiagnosticsState,
    showFormatBadges: Boolean,
    showStatsForNerds: Boolean,
    touchLocked: Boolean,
    hasModalOpen: Boolean,
    modifier: Modifier = Modifier,
) {
    val pills = diagnosticsState.popupPills
    AnimatedVisibility(
        visible = diagnosticsState.showStreamLockPopup && showFormatBadges && !showStatsForNerds &&
            !touchLocked && !hasModalOpen && pills.isNotEmpty(),
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.focusProperties { canFocus = false },
    ) {
        FlowRow(
            modifier = Modifier
                .clip(PlayerHudCardShape)
                .background(CinemaGlassDarkPalette.overlayScrim)
                .border(1.dp, PlayerBorderSubtle, PlayerHudCardShape)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            pills.forEach { pill ->
                DialbirdMetadataTag(
                    text = pill,
                    tint = PlayerAccent,
                )
            }
        }
    }
}

@Composable
internal fun PlayerOsdFormatBadgesHost(
    diagnosticsState: PlayerDiagnosticsState,
    showFormatBadges: Boolean,
) {
    if (!showFormatBadges) return
    val badgeKey by remember(diagnosticsState) {
        derivedStateOf {
            val snap = diagnosticsState.lockDiag
            OsdFormatBadgeKey(
                width = snap?.videoWidth ?: 0,
                height = snap?.videoHeight ?: 0,
                fpsInt = snap?.frameRate?.takeIf { it.isFinite() }?.roundToInt() ?: 0,
                isRadio = diagnosticsState.isRadioStation,
                outputReady = diagnosticsState.outputReady,
                popupPills = diagnosticsState.popupPills,
            )
        }
    }
    val liveVerifiedBadge = remember(badgeKey.width, badgeKey.height, badgeKey.fpsInt) {
        if (badgeKey.width > 0 && badgeKey.height > 0) {
            VerifiedStreamStatsFormatter.formatBadge(
                VerifiedStreamStats(
                    width = badgeKey.width,
                    height = badgeKey.height,
                    fps = badgeKey.fpsInt,
                    // The shared HDR pill below carries the current detected format.
                    hdrFormat = "SDR",
                    titleHash = 0,
                    observedAtMs = 0L,
                ),
            )
        } else {
            null
        }
    }
    if (!badgeKey.isRadio && badgeKey.outputReady && !liveVerifiedBadge.isNullOrBlank()) {
        DialbirdMetadataTag(liveVerifiedBadge, PlayerLiveGreen)
    }
    val popupPills = badgeKey.popupPills
    if (popupPills.isNotEmpty()) {
        val hudPills = remember(popupPills, liveVerifiedBadge) {
            if (!liveVerifiedBadge.isNullOrBlank()) {
                popupPills.dropWhile { it in PLAYER_RESOLUTION_PILLS || it.endsWith("p") }
            } else {
                popupPills
            }
        }
        hudPills.forEach { pill ->
            DialbirdMetadataTag(
                text = pill,
                tint = PlayerAccent,
            )
        }
    }
}

@Composable
internal fun PlayerRadioStationOverlay(
    activeChannel: ChannelEntity,
    currentProgramTitle: String,
    subtitle: String,
    isTvDevice: Boolean,
    compact: Boolean,
    idle: Boolean = false,
) {
    // Keep the audio session alive. Never dim video, PiP, or another Multi-View tile.
    val opacity = animateFloatAsState(if (idle) 0f else 1f, tween(if (idle) 700 else 0))
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black))
    Box(
        Modifier.fillMaxSize().graphicsLayer { alpha = opacity.value }
            .background(CinemaGlassDarkPalette.overlayPanel.copy(alpha = 1f)),
        contentAlignment = Alignment.Center,
    ) {
        if (compact) {
            ChannelBadgeOrLogo(activeChannel, size = 40.dp)
            return@Box
        }
        Row(
            Modifier.widthIn(max = 480.dp).padding(24.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChannelBadgeOrLogo(activeChannel, size = if (isTvDevice) 96.dp else 64.dp)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DialbirdMetadataTag(stringResource(Res.string.player_radio_station_badge), PlayerAccent)
                Text(
                    activeChannel.title,
                    color = PlayerWhite,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val title = currentProgramTitle.ifBlank { subtitle }
                if (title.isNotBlank() && title != activeChannel.title) {
                    Text(title, color = PlayerTextMuted, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
