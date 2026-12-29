package com.dialbird.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.focusable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import com.dialbird.app.ui.isDpadDownKey
import com.dialbird.app.ui.isDpadUpKey
import com.dialbird.app.ui.requestFocusSafely
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ActiveSeriesEpisodeOption
import com.dialbird.app.CatchupDiagnosticsState
import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.JellyfinChapterInfo
import com.dialbird.app.StreamVariantOption
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_active
import com.dialbird.shared.ui.generated.resources.common_active_title
import com.dialbird.shared.ui.generated.resources.common_default
import com.dialbird.shared.ui.generated.resources.common_off
import com.dialbird.shared.ui.generated.resources.common_seconds_short
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_archive_type
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_loading
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_no_url
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_not_probed
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_reachable
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_redacted_url
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_title
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_tz_offset
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_unreachable
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_url_status
import com.dialbird.shared.ui.generated.resources.player_catchup_diag_window_bounds
import com.dialbird.shared.ui.generated.resources.player_chapter_number
import com.dialbird.shared.ui.generated.resources.player_chapters_button
import com.dialbird.shared.ui.generated.resources.player_episodes_adjacent_title
import com.dialbird.shared.ui.generated.resources.player_go_back_to
import com.dialbird.shared.ui.generated.resources.player_go_back_to_subtitle
import com.dialbird.shared.ui.generated.resources.player_lookback_15m
import com.dialbird.shared.ui.generated.resources.player_lookback_1h
import com.dialbird.shared.ui.generated.resources.player_lookback_2h
import com.dialbird.shared.ui.generated.resources.player_lookback_30m
import com.dialbird.shared.ui.generated.resources.player_lookback_3h
import com.dialbird.shared.ui.generated.resources.player_lookback_6h
import com.dialbird.shared.ui.generated.resources.player_previous_episode
import com.dialbird.shared.ui.generated.resources.player_stats_rebuffers_line
import com.dialbird.shared.ui.generated.resources.player_switch_stream_button
import com.dialbird.shared.ui.generated.resources.settings_channel_diag_30s_run
import com.dialbird.shared.ui.generated.resources.settings_channel_diag_30s_stop
import com.dialbird.shared.ui.generated.resources.settings_score_out_of_100_fmt
import com.dialbird.shared.ui.generated.resources.settings_unit_fps_fmt
import com.dialbird.shared.ui.generated.resources.settings_unit_kbps_fmt
import com.dialbird.shared.ui.generated.resources.vod_next_episode
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GoBackToCatchupDialog(
    channelTitle: String,
    nowEpochSecProvider: () -> Long = { System.currentTimeMillis() / 1000L },
    onSelectLookback: (startEpochSec: Long, durationMinutes: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val presetLabels = listOf(
        15 to Res.string.player_lookback_15m,
        30 to Res.string.player_lookback_30m,
        60 to Res.string.player_lookback_1h,
        120 to Res.string.player_lookback_2h,
        180 to Res.string.player_lookback_3h,
        360 to Res.string.player_lookback_6h,
    )
    AdaptiveDialogScaffold(
        title = "${stringResource(Res.string.player_go_back_to)} · $channelTitle",
        onDismissRequest = onDismiss,
        maxWidth = 460.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(Res.string.player_go_back_to_subtitle),
                color = PlayerTextMuted,
                fontSize = 13.sp,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                presetLabels.forEachIndexed { idx, (mins, resId) ->
                    DialbirdActionPill(
                        label = stringResource(resId),
                        accentTint = PlayerAccent,
                        focusRequester = if (idx == 0) firstFocus else null,
                    ) {
                        val nowSec = nowEpochSecProvider()
                        val startSec = (nowSec - mins.toLong() * 60L).coerceAtLeast(1L)
                        onSelectLookback(startSec, mins)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CatchupDiagnosticsDialog(
    diagnostics: CatchupDiagnosticsState,
    activeTimeZoneId: String,
    sourceOffsetMinutes: Int,
    onDismiss: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    AdaptiveDialogScaffold(
        title = if (diagnostics.channelTitle.isNotBlank()) {
            "${stringResource(Res.string.player_catchup_diag_title)} · ${diagnostics.channelTitle}"
        } else {
            stringResource(Res.string.player_catchup_diag_title)
        },
        onDismissRequest = onDismiss,
        maxWidth = 540.dp,
        closeFocusRequester = closeFocus,
        autoFocusCloseOnTv = true,
    ) {
        val reportScroll = rememberScrollState()
        val step = with(LocalDensity.current) { 64.dp.toPx() }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when {
                        event.isDpadDownKey() -> {
                            reportScroll.dispatchRawDelta(step)
                            true
                        }
                        event.isDpadUpKey() -> {
                            if (reportScroll.value == 0) closeFocus.requestFocusSafely()
                            else reportScroll.dispatchRawDelta(-step)
                            true
                        }
                        else -> false
                    }
                }
                .focusable(enabled = reportScroll.maxValue > 0)
                .verticalScroll(reportScroll),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when {
                diagnostics.isLoading -> {
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_loading),
                        color = PlayerAccent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                diagnostics.error != null -> {
                    Text(
                        text = diagnostics.error.orEmpty(),
                        color = PlayerRose,
                        fontSize = 13.sp,
                    )
                }
                diagnostics.report != null -> {
                    val rep = diagnostics.report!!
                    val templateLabel = stringResource(if (rep.templatePresent) Res.string.common_active_title else Res.string.common_off)
                    val probeStatus = when {
                        !rep.urlConstructed -> stringResource(Res.string.player_catchup_diag_no_url)
                        !rep.probeAttempted -> stringResource(Res.string.player_catchup_diag_not_probed)
                        rep.probeReachable -> stringResource(Res.string.player_catchup_diag_reachable, rep.httpStatusCode ?: 200)
                        else -> stringResource(Res.string.player_catchup_diag_unreachable)
                    }
                    val defaultArchiveType = stringResource(Res.string.common_default)
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_archive_type, rep.catchupType.ifBlank { defaultArchiveType }),
                        color = PlayerWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_window_bounds, rep.catchupDays, templateLabel),
                        color = PlayerTextMuted,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_tz_offset, activeTimeZoneId, sourceOffsetMinutes),
                        color = PlayerTextMuted,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = stringResource(Res.string.player_catchup_diag_url_status, probeStatus),
                        color = if (rep.probeReachable) PlayerLiveGreen else PlayerAccent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (rep.resolvedSampleUrlRedacted.isNotBlank()) {
                        Text(
                            text = stringResource(Res.string.player_catchup_diag_redacted_url, rep.resolvedSampleUrlRedacted),
                            color = PlayerTextSubtle,
                            fontSize = 12.sp,
                        )
                    }
                    if (rep.detail.isNotBlank()) {
                        Text(
                            text = rep.detail,
                            color = PlayerTextMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChannelDiagnostics30sDialog(
    diag: ChannelDiagnostics30sState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    val activeLocale = rememberActiveDialbirdLocale()
    val numberLocale = remember(activeLocale) { LocaleFormatters.westernDigitLocale(activeLocale) }
    AdaptiveDialogScaffold(
        title = if (diag.channelTitle.isNotBlank()) {
            "${stringResource(Res.string.settings_channel_diag_30s_run)} · ${diag.channelTitle}"
        } else {
            stringResource(Res.string.settings_channel_diag_30s_run)
        },
        onDismissRequest = onDismiss,
        maxWidth = 520.dp,
        closeFocusRequester = closeFocus,
        autoFocusCloseOnTv = true,
        footer = if (diag.isRunning) {
            {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_channel_diag_30s_stop),
                        accentTint = DialbirdRose,
                        onClick = onCancel,
                    )
                }
            }
        } else {
            null
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (diag.isRunning) {
                val latest = diag.samples.lastOrNull()
                val elapsedText = "${diag.elapsedSec}/${stringResource(Res.string.common_seconds_short, diag.totalDurationSec)}"
                val liveLine = if (latest != null) {
                    val kbpsText = stringResource(Res.string.settings_unit_kbps_fmt, latest.bitrateKbps.toString())
                    val fpsText = stringResource(
                        Res.string.settings_unit_fps_fmt,
                        String.format(numberLocale, "%.1f", latest.fps),
                    )
                    "$elapsedText · $kbpsText · $fpsText"
                } else {
                    elapsedText
                }
                Text(
                    text = liveLine,
                    color = DialbirdAccentText,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            diag.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    color = DialbirdRose,
                    fontSize = 13.sp,
                )
            }
            diag.report?.let { report ->
                val avgKbps = stringResource(Res.string.settings_unit_kbps_fmt, report.avgBitrateKbps.toString())
                val avgFpsText = stringResource(
                    Res.string.settings_unit_fps_fmt,
                    String.format(numberLocale, "%.1f", report.avgFps),
                )
                val stabilityScore = stringResource(Res.string.settings_score_out_of_100_fmt, report.bufferStabilityScore)
                Text(
                    text = "$avgKbps (${report.minBitrateKbps}–${report.maxBitrateKbps}) · $avgFpsText · $stabilityScore",
                    color = DialbirdLiveGreen,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(Res.string.player_stats_rebuffers_line, report.totalRebuffers, report.totalAudioUnderruns),
                    color = DialbirdTextMuted,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
internal fun EpisodeSwitcherDialog(
    episodes: List<ActiveSeriesEpisodeOption>,
    prevEpisode: ActiveSeriesEpisodeOption? = null,
    nextEpisode: ActiveSeriesEpisodeOption? = null,
    onSelectEpisode: (ActiveSeriesEpisodeOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val uniqueEpisodes = remember(episodes) {
        episodes.distinctBy { ep -> ep.episodeId.ifBlank { "${ep.seasonNumber}_${ep.episodeNumber}_${ep.title}" } }
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_episodes_adjacent_title),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        if (prevEpisode != null || nextEpisode != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (prevEpisode != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.player_previous_episode),
                        accentTint = DialbirdAccentText,
                        onClick = { onSelectEpisode(prevEpisode) },
                    )
                }
                if (nextEpisode != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.vod_next_episode),
                        selected = true,
                        accentTint = DialbirdLiveGreen,
                        onClick = { onSelectEpisode(nextEpisode) },
                    )
                }
            }
        }
        val currentIndex = uniqueEpisodes.indexOfFirst { it.isCurrent }.coerceAtLeast(0)
        val episodeList = rememberLazyListState(initialFirstVisibleItemIndex = currentIndex)
        LazyColumn(
            state = episodeList,
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                uniqueEpisodes,
                key = { _, ep -> ep.episodeId.ifBlank { "${ep.seasonNumber}_${ep.episodeNumber}_${ep.title}" } },
            ) { idx, ep ->
                val epCode = if (ep.seasonNumber > 0 || ep.episodeNumber > 0) {
                    val code = "S${ep.seasonNumber.toString().padStart(2, '0')}E${ep.episodeNumber.toString().padStart(2, '0')}"
                    "${LocaleFormatters.bidiWrap(code, isRtl)} · "
                } else {
                    ""
                }
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == currentIndex) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectEpisode(ep) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "$epCode${ep.title}",
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (ep.isCurrent) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StreamVariantsDialog(
    variants: List<StreamVariantOption>,
    activeVariantId: String?,
    activeChannelId: String,
    onSelectVariant: (StreamVariantOption) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val uniqueVariants = remember(variants) {
        variants.distinctBy { v -> v.variantId.ifBlank { "${v.channelId}_${v.streamUrl}" } }
    }
    val initialIndex = remember(uniqueVariants, activeVariantId, activeChannelId) {
        uniqueVariants.indexOfFirst { option ->
            if (activeVariantId.isNullOrBlank()) option.channelId == activeChannelId
            else option.variantId == activeVariantId
        }.coerceAtLeast(0)
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_switch_stream_button),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        LazyColumn(
            state = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex),
            modifier = Modifier.fillMaxWidth().heightIn(max = 340.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                uniqueVariants,
                contentType = { _, _ -> "variant" },
                key = { _, v -> v.variantId.ifBlank { "${v.channelId}_${v.streamUrl}" } },
            ) { idx, variant ->
                val isActive = if (!activeVariantId.isNullOrBlank()) {
                    variant.variantId == activeVariantId
                } else {
                    variant.channelId == activeChannelId
                }
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == initialIndex) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectVariant(variant) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = variant.label,
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isActive) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PlayerChaptersModal(
    chapters: List<JellyfinChapterInfo>,
    progressState: PlayerProgressState,
    isRtl: Boolean,
    onSelectChapter: (JellyfinChapterInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    val uniqueChapters = remember(chapters) {
        chapters.distinctBy { ch -> "${ch.index}_${ch.startMs}_${ch.name}" }
    }
    val activeChapterIdx by remember(uniqueChapters, progressState) {
        derivedStateOf {
            val posMs = progressState.positionMs
            uniqueChapters.indexOfLast { it.startMs <= posMs }
        }
    }
    JellyfinChaptersDialogContent(
        uniqueChapters = uniqueChapters,
        activeChapterIdx = activeChapterIdx,
        isRtl = isRtl,
        onSelectChapter = onSelectChapter,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun JellyfinChaptersDialog(
    chapters: List<JellyfinChapterInfo>,
    currentPosMs: Long,
    isRtl: Boolean,
    onSelectChapter: (JellyfinChapterInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    val uniqueChapters = remember(chapters) {
        chapters.distinctBy { ch -> "${ch.index}_${ch.startMs}_${ch.name}" }
    }
    val activeChapterIdx = remember(uniqueChapters, currentPosMs) {
        uniqueChapters.indexOfLast { it.startMs <= currentPosMs }
    }
    JellyfinChaptersDialogContent(
        uniqueChapters = uniqueChapters,
        activeChapterIdx = activeChapterIdx,
        isRtl = isRtl,
        onSelectChapter = onSelectChapter,
        onDismiss = onDismiss,
    )
}

@Composable
private fun JellyfinChaptersDialogContent(
    uniqueChapters: List<JellyfinChapterInfo>,
    activeChapterIdx: Int,
    isRtl: Boolean,
    onSelectChapter: (JellyfinChapterInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val initialIndex = remember(uniqueChapters) { activeChapterIdx.coerceAtLeast(0) }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.player_chapters_button),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus,
    ) {
        LazyColumn(
            state = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex),
            modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(
                uniqueChapters,
                contentType = { _, _ -> "chapter" },
                key = { _, ch -> "${ch.index}_${ch.startMs}_${ch.name}" },
            ) { idx, ch ->
                val isCurrent = idx == activeChapterIdx
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == initialIndex) it.focusRequester(firstFocus) else it
                    },
                    onClick = { onSelectChapter(ch) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = LocaleFormatters.formatDuration(ch.startMs, isRtl = isRtl),
                            color = PlayerAccent,
                            style = TabularTextStyle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = ch.name.ifBlank { stringResource(Res.string.player_chapter_number, ch.index + 1) },
                            color = PlayerWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isCurrent) {
                            DialbirdMetadataTag(stringResource(Res.string.common_active), PlayerLiveGreen)
                        }
                    }
                }
            }
        }
    }
}
