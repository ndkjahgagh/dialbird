package com.dialbird.app.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.PremiumFormatFormatter
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.ui.PlatformRepeatWhileStarted
import com.dialbird.app.ui.PlatformSystemInfo
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

@Composable
internal fun StatsForNerdsOverlay(
    diag: StreamDiagnosticsSnapshot?,
    sp: ActivePlaybackState,
    pgsHdrBrightnessPercent: Int,
    useLibassForAss: Boolean,
    playerPoolRevision: Int,
    modifier: Modifier = Modifier,
) {
    val isTv = LocalIsTvDevice.current
    var memorySample by remember(sp.activeChannelId) { mutableStateOf<ProcessMemorySample?>(null) }
    PlatformRepeatWhileStarted(key1 = sp.activeChannelId, key2 = playerPoolRevision) {
        var hasSampledPss = false
        var cachedPssMb: Int? = null
        var lastPssSampleAtMs = 0L
        while (true) {
            val nowMs = PlatformSystemInfo.elapsedRealtimeMs()
            val shouldSamplePss = !hasSampledPss || (nowMs - lastPssSampleAtMs) >= 10_000L
            memorySample = withContext(Dispatchers.IO) {
                val sample = sampleProcessMemory(includePss = shouldSamplePss, fallbackPssMb = cachedPssMb)
                if (shouldSamplePss) {
                    hasSampledPss = true
                    cachedPssMb = sample.pssMb
                    lastPssSampleAtMs = nowMs
                }
                sample
            }
            delay(1_000L)
        }
    }
    val snap = diag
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
                .widthIn(max = 360.dp)
                .clip(PlayerClockPillShape)
                .background(Color(0xCC070C0A))
                .border(1.dp, PlayerBorderSubtle, PlayerClockPillShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(Res.string.player_stats_header),
                color = PlayerAccent,
                style = TabularTextStyle,
                fontSize = if (isTv) 12.sp else 11.sp,
                fontWeight = FontWeight.Bold,
            )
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
                if (sp.isPlexPlayback) {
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
                    text = listOf(stringResource(Res.string.player_stats_input_line, friendlyAudio), aCh, aRate)
                        .filter { it.isNotBlank() }
                        .joinToString(" · "),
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
        }
    }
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

private data class ProcessMemorySample(
    val pssMb: Int?,
    val heapUsedMb: Int,
)

private val androidDebugGetPssMethod: java.lang.reflect.Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
    runCatching {
        Class.forName("android.os.Debug").getMethod("getPss")
    }.getOrNull()
}

private fun sampleProcessMemory(
    includePss: Boolean = true,
    fallbackPssMb: Int? = null,
): ProcessMemorySample {
    val rt = Runtime.getRuntime()
    val heapUsedMb = ((rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L) / (1024L * 1024L)).toInt()
    val pssMb = if (includePss) readProcessPssMb() else fallbackPssMb
    return ProcessMemorySample(pssMb = pssMb, heapUsedMb = heapUsedMb)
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
