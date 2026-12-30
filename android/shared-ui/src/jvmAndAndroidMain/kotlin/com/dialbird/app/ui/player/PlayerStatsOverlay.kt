package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PlaybackRecoveryEvent
import com.dialbird.app.player.PlaybackRouteSummary
import com.dialbird.app.player.PlaybackRouteTier
import com.dialbird.app.player.PremiumFormatFormatter
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.vm.PlaybackDiagnosticsUiState
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

@Composable
internal fun StatsForNerdsOverlay(
    diag: StreamDiagnosticsSnapshot?,
    sp: ActivePlaybackState,
    pgsHdrBrightnessPercent: Int,
    useLibassForAss: Boolean,
    memorySample: ProcessMemorySample?,
    modifier: Modifier = Modifier,
    playbackDiagnostics: PlaybackDiagnosticsUiState = PlaybackDiagnosticsUiState(),
    onCopyRedactedDetails: (() -> Unit)? = null,
) {
    val isTv = LocalIsTvDevice.current
    val snap = diag
    val routeSummary = playbackDiagnostics.routeSummary
    val viewerExplanation = playbackDiagnostics.viewerExplanation.trim()
    val recoveryEvents = playbackDiagnostics.recoveryEvents
    val engineName = sp.activeEngineBackend.ifBlank { "—" }
    val memoryLabel = memorySample?.let { sample ->
        val pssMb = sample.pssMb
        if (pssMb != null && pssMb > 0) {
            stringResource(Res.string.player_stats_memory_pss_heap, pssMb, sample.heapUsedMb)
        } else {
            stringResource(Res.string.player_stats_memory_heap, sample.heapUsedMb)
        }
    }.orEmpty()
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = modifier
                .widthIn(max = 390.dp)
                .clip(PlayerClockPillShape)
                .background(CinemaGlassDarkPalette.overlayCard.copy(alpha = 0.92f))
                .verticalScroll(rememberScrollState())
                .border(1.dp, PlayerBorderSubtle, PlayerClockPillShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = stringResource(Res.string.player_stats_header),
                color = PlayerAccent,
                style = TabularTextStyle,
                fontSize = if (isTv) 12.sp else 11.sp,
                fontWeight = FontWeight.Bold,
            )
            if (viewerExplanation.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(PlayerScrubBadgeShape)
                        .background(CinemaGlassDarkPalette.overlayPanel.copy(alpha = 0.85f))
                        .border(1.dp, PlayerAccent.copy(alpha = 0.45f), PlayerScrubBadgeShape)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = viewerExplanation,
                        color = PlayerWhite,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (routeSummary != null) {
                RouteDiagnosticsLines(route = routeSummary)
            }
            if (snap == null) {
                Text(stringResource(Res.string.player_stats_sampling), color = PlayerTextMuted, style = TabularTextStyle, fontSize = 11.sp)
            } else {
                val decSummary = snap.decoderMode.ifBlank { engineName }
                val engineSummary = if (decSummary.startsWith(engineName, ignoreCase = true)) {
                    decSummary
                } else {
                    "$engineName · $decSummary"
                }
                val engineLine = stringResource(Res.string.player_stats_engine_line, engineSummary)
                Text(
                    text = engineLine,
                    color = PlayerAccent,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (routeSummary == null && sp.isPlexPlayback) {
                    val methodLabel = formatPlexPlayMethodLabel(sp.activePlexPlayMethod, sp.isOfflinePlayback)
                    val routeLabel = formatPlexRouteTierLabel(sp.activePlexRouteTier)
                    Text(
                        text = stringResource(Res.string.player_stats_plex_route_line, methodLabel, routeLabel),
                        color = PlayerLiveGreen,
                        style = TabularTextStyle,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val resStr = if (snap.videoWidth > 0 && snap.videoHeight > 0) "${snap.videoWidth}x${snap.videoHeight}" else "—"
                val fpsStr = if (snap.frameRate > 1f) String.format(Locale.US, "%.2ffps", snap.frameRate) else "—"
                val bitrateStr = when {
                    snap.videoBitrateKbps <= 0 -> ""
                    snap.bitrateEstimated -> " · ~${snap.videoBitrateKbps} kbps"
                    else -> " · ${snap.videoBitrateKbps} kbps"
                }
                val vCodec = snap.videoCodec.ifBlank { snap.videoMime.substringAfter('/') }.ifBlank { "—" }
                Text(
                    text = stringResource(Res.string.player_stats_video_line, resStr, fpsStr, vCodec, bitrateStr),
                    color = PlayerWhite,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val friendlyHdr = PremiumFormatFormatter.formatVideoHdrLabel(
                    hdrFormat = snap.hdrFormat,
                    dolbyVisionProfile = snap.dolbyVisionProfile,
                )
                val isHdr = !friendlyHdr.equals("SDR", ignoreCase = true)
                val hdrSummary = if (snap.isImaxEnhanced) "$friendlyHdr · IMAX Enhanced" else friendlyHdr
                Text(
                    text = stringResource(Res.string.player_stats_hdr_line, hdrSummary),
                    color = if (isHdr) PlayerAccent else PlayerTextMuted,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    fontWeight = if (isHdr) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val friendlyAudio = PremiumFormatFormatter.formatAudioLabel(
                    audioMime = snap.audioMime,
                    audioCodec = snap.audioMime.substringAfter('/'),
                    audioChannels = snap.audioChannels,
                    audioObjectFormat = snap.audioObjectFormat,
                ).ifBlank { "—" }
                val aCh = if (snap.audioChannels > 0) "${snap.audioChannels}ch" else ""
                val aRate = if (snap.audioSampleRateHz > 0) String.format(Locale.US, "%.1fkHz", snap.audioSampleRateHz / 1000f) else ""
                Text(
                    text = stringResource(
                        Res.string.player_stats_input_line,
                        listOf(friendlyAudio, aCh, aRate).filter { it.isNotBlank() }.joinToString(" · "),
                    ),
                    color = PlayerTextMuted,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(Res.string.player_stats_output_line,
                        snap.audioOutput?.label ?: stringResource(Res.string.player_stats_unknown_output)),
                    color = PlayerAccent, style = TabularTextStyle, fontSize = 11.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val subRenderer = resolveStatsSubtitleRendererLabel(
                    engineBackend = engineName,
                    subtitleTracks = sp.subtitleTracks,
                    useLibassForAss = useLibassForAss,
                    pgsHdrBrightnessPercent = pgsHdrBrightnessPercent,
                )
                Text(
                    text = stringResource(Res.string.player_stats_subtitles_prefix, subRenderer),
                    color = PlayerTextMuted,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val bufStr = String.format(Locale.US, "%.1fs", snap.bufferedDurationMs.coerceAtLeast(0L) / 1000f)
                val spdStr = if (!snap.isLive) " · ${formatPlaybackSpeed(snap.playbackSpeed)}" else ""
                val memSuffix = if (memoryLabel.isNotBlank()) " · $memoryLabel" else ""
                Text(
                    text = stringResource(Res.string.player_stats_buffer_line, bufStr, snap.droppedFrames, spdStr, memSuffix),
                    color = PlayerTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(Res.string.player_stats_rebuffers_line, snap.rebufferCount, snap.audioUnderrunCount),
                    color = PlayerTextSubtle,
                    style = TabularTextStyle,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (recoveryEvents.isNotEmpty()) {
                RecoveryTimelineSection(events = recoveryEvents)
            }
            if (onCopyRedactedDetails != null) {
                DialbirdActionPill(
                    label = stringResource(Res.string.player_stats_copy_redacted),
                    accentTint = PlayerAccent,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 4.dp),
                    onClick = onCopyRedactedDetails,
                )
            }
        }
    }
}

@Composable
private fun RouteDiagnosticsLines(route: PlaybackRouteSummary) {
    val provider = route.providerKind.ifBlank { "Media" }
    val routeLabel = formatPlaybackRouteTierLabel(route.routeTier)
    Text(
        text = stringResource(Res.string.player_stats_route_line, provider, routeLabel),
        color = PlayerLiveGreen,
        style = TabularTextStyle,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    val reqMethod = route.requestedMethod.trim()
    val confMethod = route.confirmedMethod.trim()
    if (reqMethod.isNotEmpty() || confMethod.isNotEmpty()) {
        val reqDesc = buildString {
            append(if (reqMethod.isNotEmpty()) formatPlexPlayMethodLabel(reqMethod, route.routeTier == PlaybackRouteTier.OFFLINE) else "—")
            if (route.requestedVideoCodec.isNotBlank()) append(" (${route.requestedVideoCodec})")
        }
        val isConversionReq = reqMethod.contains("transcode", ignoreCase = true) ||
            reqMethod.contains("convert", ignoreCase = true)
        val confDesc = when {
            confMethod.isNotEmpty() -> buildString {
                append(formatPlexPlayMethodLabel(confMethod, route.routeTier == PlaybackRouteTier.OFFLINE))
                if (route.confirmedVideoCodec.isNotBlank()) append(" (${route.confirmedVideoCodec})")
            }
            isConversionReq -> stringResource(Res.string.player_stats_conversion_requested)
            else -> stringResource(Res.string.player_stats_unknown_output)
        }
        Text(
            text = stringResource(Res.string.player_stats_plan_line, reqDesc, confDesc),
            color = PlayerWhite,
            style = TabularTextStyle,
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    val confirmedPos = route.confirmedPositionMs
    val pendingPos = route.pendingSeekPositionMs
    if (confirmedPos != null && pendingPos != null && pendingPos != confirmedPos) {
        Text(
            text = stringResource(
                Res.string.player_stats_seek_confirmed_pending,
                LocaleFormatters.formatDuration(confirmedPos, isRtl = false),
                LocaleFormatters.formatDuration(pendingPos, isRtl = false),
            ),
            color = PlayerAccent,
            style = TabularTextStyle,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    } else if (confirmedPos != null) {
        Text(
            text = stringResource(
                Res.string.player_stats_seek_confirmed,
                LocaleFormatters.formatDuration(confirmedPos, isRtl = false),
            ),
            color = PlayerTextMuted,
            style = TabularTextStyle,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (route.tunerWaitActive) {
        Text(
            text = stringResource(Res.string.player_waiting_previous_tuner),
            color = PlayerAccent,
            style = TabularTextStyle,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (route.activeTrackSummary.isNotBlank()) {
        Text(
            text = route.activeTrackSummary,
            color = PlayerTextMuted,
            style = TabularTextStyle,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (route.unavailableSubtitleNote.isNotBlank()) {
        Text(
            text = route.unavailableSubtitleNote,
            color = PlayerAccent,
            style = TabularTextStyle,
            fontSize = 10.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RecoveryTimelineSection(events: List<PlaybackRecoveryEvent>) {
    val visible = events.takeLast(6)
    Text(
        text = stringResource(Res.string.player_stats_recovery_header),
        color = PlayerAccent,
        style = TabularTextStyle,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 3.dp),
    )
    visible.forEach { ev ->
        val detail = ev.detailCode.trim().takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
        val repeat = if (ev.repeatCount > 1) " ×${ev.repeatCount}" else ""
        Text(
            text = "• ${ev.action.name}$detail$repeat",
            color = PlayerTextSubtle,
            style = TabularTextStyle,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun formatPlaybackRouteTierLabel(tier: PlaybackRouteTier): String = when (tier) {
    PlaybackRouteTier.OFFLINE -> stringResource(Res.string.plex_route_offline)
    PlaybackRouteTier.LOCAL_FILE -> stringResource(Res.string.player_route_local_file)
    PlaybackRouteTier.LAN_SMB -> stringResource(Res.string.plex_route_lan_smb)
    PlaybackRouteTier.LAN_HTTP -> stringResource(Res.string.plex_route_lan)
    PlaybackRouteTier.TAILSCALE -> stringResource(Res.string.plex_route_tailscale)
    PlaybackRouteTier.WAN -> stringResource(Res.string.plex_route_wan)
    PlaybackRouteTier.RELAY -> stringResource(Res.string.plex_route_relay)
    PlaybackRouteTier.PROXY_LOOPBACK -> stringResource(Res.string.player_route_proxy_loopback)
    PlaybackRouteTier.DOH_ROUTED -> stringResource(Res.string.player_route_doh)
}

@Composable
internal fun formatPlexPlayMethodLabel(rawMethod: String, isOffline: Boolean): String = when {
    isOffline || rawMethod.equals("OFFLINE", ignoreCase = true) -> stringResource(Res.string.plex_route_offline)
    rawMethod.equals("DIRECT_PLAY", ignoreCase = true) -> stringResource(Res.string.player_stats_play_method_direct_play)
    rawMethod.equals("DIRECT_STREAM", ignoreCase = true) -> stringResource(Res.string.player_stats_play_method_direct_stream)
    rawMethod.equals("TRANSCODE", ignoreCase = true) -> stringResource(Res.string.player_stats_play_method_transcode)
    else -> rawMethod.ifBlank { stringResource(Res.string.player_stats_play_method_direct_play) }
}

@Composable
internal fun formatPlexRouteTierLabel(rawTier: String): String = when (rawTier.trim().uppercase(Locale.US)) {
    "LAN_SMB" -> stringResource(Res.string.plex_route_lan_smb)
    "LAN_HTTP" -> stringResource(Res.string.plex_route_lan)
    "TAILSCALE" -> stringResource(Res.string.plex_route_tailscale)
    "OFFLINE" -> stringResource(Res.string.plex_route_offline)
    "WAN" -> stringResource(Res.string.plex_route_wan)
    "RELAY" -> stringResource(Res.string.plex_route_relay)
    else -> rawTier.ifBlank { stringResource(Res.string.plex_route_lan) }
}

@Composable
internal fun resolveStatsSubtitleRendererLabel(
    engineBackend: String,
    subtitleTracks: List<MediaTrackOption>,
    useLibassForAss: Boolean,
    pgsHdrBrightnessPercent: Int,
): String {
    val selected = subtitleTracks.firstOrNull { it.isSelected && !it.trackId.equals("off", ignoreCase = true) }
        ?: return stringResource(Res.string.common_off)
    if (engineBackend.equals("libmpv", ignoreCase = true)) {
        return "libass"
    }
    val mime = selected.mimeType.lowercase(Locale.US)
    val label = selected.label.lowercase(Locale.US)
    return when {
        "pgs" in mime || "hdmv" in mime || "pgs" in label ->
            stringResource(Res.string.player_stats_sub_pgs_merge_hdr_dim, pgsHdrBrightnessPercent)
        useLibassForAss && ("ssa" in mime || "ass" in mime || "ass" in label) -> "libass"
        else -> stringResource(Res.string.player_stats_sub_media3_text)
    }
}

internal data class ProcessMemorySample(
    val pssTimeMs: Long,
    val pssMb: Int?,
    val heapUsedMb: Int,
)

private val androidDebugGetPssMethod: java.lang.reflect.Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
    runCatching {
        Class.forName("android.os.Debug").getMethod("getPss")
    }.getOrNull()
}

internal fun sampleProcessMemory(
    pssTimeMs: Long,
    includePss: Boolean = true,
    fallbackPssMb: Int? = null,
): ProcessMemorySample {
    val rt = Runtime.getRuntime()
    val heapUsedMb = ((rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L) / (1024L * 1024L)).toInt()
    val pssMb = if (includePss) readProcessPssMb() else fallbackPssMb
    return ProcessMemorySample(pssTimeMs = pssTimeMs, pssMb = pssMb, heapUsedMb = heapUsedMb)
}

private fun readProcessPssMb(): Int? {
    // Prefer Android's official Debug.getPss() cached via lazy reflection (null on Desktop JVM).
    val androidPssKb = androidDebugGetPssMethod?.let { method ->
        runCatching {
            (method.invoke(null) as? Long)?.takeIf { it > 0L }
        }.getOrNull()
    }
    if (androidPssKb != null) {
        return (androidPssKb / 1024L).toInt().coerceAtLeast(1)
    }
    return runCatching {
        val rollup = java.io.File("/proc/self/smaps_rollup")
        if (!rollup.canRead()) return@runCatching null
        rollup.useLines { lines ->
            for (line in lines) {
                if (line.startsWith("Pss:")) {
                    val kb = line.substringAfter("Pss:").trim().substringBefore(' ').toLongOrNull()
                    if (kb != null && kb > 0L) return@useLines (kb / 1024L).toInt().coerceAtLeast(1)
                }
            }
            null
        }
    }.getOrNull()
}
