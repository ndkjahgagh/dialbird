package com.dialbird.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.DohProvider
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.SessionPerformance
import com.dialbird.app.ui.PerformanceDisplay
import com.dialbird.app.ui.SessionPerformanceOverlay
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NetworkDiagnosticsSettingsCard(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    activeLocale: Locale,
    cardModifier: Modifier = Modifier,
) {
    val isTv = LocalIsTvDevice.current
    val numberLocale = remember(activeLocale) { LocaleFormatters.westernDigitLocale(activeLocale) }
    val speedActionFocus = remember { FocusRequester() }
    val searchSpeedFocus = LocalSettingRequesters.current[SettingTarget.SpeedTest]
    val effectiveSpeedFocus = searchSpeedFocus ?: speedActionFocus
    var wasSpeedRunning by remember { mutableStateOf(state.speedTest.isRunning) }

    // Preserve TV D-pad focus across Speed Test Run <-> Cancel transitions (P2-14).
    LaunchedEffect(state.speedTest.isRunning, isTv) {
        if (wasSpeedRunning != state.speedTest.isRunning && isTv) {
            withFrameNanos { }
            effectiveSpeedFocus.requestFocusSafely()
        }
        wasSpeedRunning = state.speedTest.isRunning
    }

    SettingsCard(
        title = stringResource(Res.string.settings_network_diagnostics_title),
        subtitle = stringResource(Res.string.settings_network_diagnostics_subtitle),
        modifier = cardModifier,
    ) {
        ProviderDiagnosticsPanel(state, viewModel)
        SettingToggleRow(
            title = stringResource(Res.string.perf_title),
            subtitle = stringResource(Res.string.perf_explanation),
            checked = PerformanceDisplay.enabled,
            onCheckedChange = { PerformanceDisplay.enabled = it },
        )
        if (PerformanceDisplay.enabled) {
            SessionPerformanceOverlay(state.allEnabledChannels.size, Modifier.fillMaxWidth())
            DialbirdActionPill(
                label = stringResource(Res.string.common_clear),
                onClick = { SessionPerformance.local.clear() },
            )
        }
        SettingToggleRow(
            focusRequester = LocalSettingRequesters.current[SettingTarget.DnsOverHttps],
            modifier = Modifier.settingTargetAnchor(SettingTarget.DnsOverHttps),
            title = stringResource(Res.string.settings_doh_title),
            subtitle = stringResource(Res.string.settings_doh_subtitle),
            checked = state.dohEnabled,
            onCheckedChange = { enabled -> viewModel.setDohSettings(enabled, state.dohProvider) },
        )

        if (state.dohEnabled) {
            OptionChipGroup(title = stringResource(Res.string.settings_doh_provider_label)) {
                DohProvider.entries.forEach { provider ->
                    DialbirdActionPill(
                        label = provider.displayName,
                        selected = state.dohProvider == provider,
                        accentTint = DialbirdGold,
                        selectable = true,
                        onClick = { viewModel.setDohSettings(true, provider) },
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .settingTargetAnchor(SettingTarget.SpeedTest)
                .clip(SettingsInsetShape)
                .background(DialbirdDrawerBlack)
                .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.speedTest.isRunning) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_cancel),
                        selected = true,
                        accentTint = DialbirdRose,
                        focusRequester = effectiveSpeedFocus,
                        onClick = { viewModel.cancelNetworkSpeedTest() },
                    )
                } else {
                    DialbirdActionPill(
                        label = stringResource(Res.string.settings_speed_test_run),
                        selected = true,
                        accentTint = DialbirdGold,
                        focusRequester = effectiveSpeedFocus,
                        onClick = { viewModel.runNetworkSpeedTest() },
                    )
                }
                if (state.speedTest.history.isNotEmpty() && !state.speedTest.isRunning) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_clear),
                        onClick = { viewModel.clearSpeedTestHistory() },
                    )
                }
            }
            state.speedTest.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    color = DialbirdRose,
                    fontSize = 12.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            state.speedTest.lastResult?.let { res ->
                val mbpsText = stringResource(
                    Res.string.settings_unit_mbps_fmt,
                    String.format(numberLocale, "%.2f", res.downloadMbps),
                )
                val latencyText = stringResource(Res.string.settings_unit_ms_fmt, res.latencyMs.toString())
                val summary = listOfNotNull(
                    res.targetLabel.takeIf { it.isNotBlank() },
                    mbpsText,
                    latencyText,
                    res.protocol.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                Text(
                    text = summary,
                    color = DialbirdLiveGreen,
                    style = TabularTextStyle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (state.speedTest.history.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.speedTest.history.take(5).forEach { entry ->
                        val whenLabel = LocaleFormatters.formatDateTimeWithZone(
                            epochMillis = entry.testedAtEpochMs,
                            zoneId = activeTimeZone.toZoneId(),
                            use24Hour = state.use24HourTime,
                            locale = activeLocale,
                        )
                        val mbpsText = stringResource(
                            Res.string.settings_unit_mbps_fmt,
                            String.format(numberLocale, "%.2f", entry.downloadMbps),
                        )
                        val latencyText = stringResource(Res.string.settings_unit_ms_fmt, entry.latencyMs.toString())
                        Text(
                            text = "$whenLabel · $mbpsText · $latencyText",
                            color = DialbirdTextMuted,
                            style = TabularTextStyle,
                            fontSize = if (isTv) 13.sp else 11.sp,
                        )
                    }
                }
            }
        }

        ChannelDiagnostics30sCard(
            diagnosticsFlow = viewModel.channelDiagnostics30sFlow,
            activePlayerChannelId = state.singlePlayer.activeChannelId,
            lastChannelId = state.lastChannelId,
            visibleChannels = state.visibleChannels,
            allEnabledChannels = state.allEnabledChannels,
            activeLocale = activeLocale,
            onRunDiagnostics = viewModel::runChannelDiagnostics30s,
            onCancelDiagnostics = viewModel::cancelChannelDiagnostics30s,

        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChannelDiagnostics30sCard(
    diagnosticsFlow: StateFlow<ChannelDiagnostics30sState>,
    activePlayerChannelId: String,
    lastChannelId: String?,
    visibleChannels: List<ChannelEntity>,
    allEnabledChannels: List<ChannelEntity>,
    activeLocale: Locale,
    onRunDiagnostics: (String) -> Unit,
    onCancelDiagnostics: () -> Unit,

) {
    val diag by diagnosticsFlow.collectAsStateMultiplatform()

    val isTv = LocalIsTvDevice.current
    val numberLocale = remember(activeLocale) { LocaleFormatters.westernDigitLocale(activeLocale) }
    val diagActionFocus = remember { FocusRequester() }
    var wasDiagRunning by remember { mutableStateOf(diag.isRunning) }

    // Preserve TV D-pad focus across 30s Diagnostics Run <-> Stop button swap (P2-14).
    LaunchedEffect(diag.isRunning, isTv) {
        if (wasDiagRunning != diag.isRunning && isTv) {
            withFrameNanos { }
            diagActionFocus.requestFocusSafely()
        }
        wasDiagRunning = diag.isRunning
    }

    val diagChannelId = remember(
        diag.channelId,
        activePlayerChannelId,
        lastChannelId,
        visibleChannels,
    ) {
        diag.channelId.ifBlank {
            activePlayerChannelId.ifBlank {
                lastChannelId ?: visibleChannels.firstOrNull()?.channelId.orEmpty()
            }
        }
    }
    val diagChannelTitle = remember(diag.channelTitle, diagChannelId, visibleChannels, allEnabledChannels) {
        diag.channelTitle.ifBlank {
            visibleChannels.firstOrNull { it.channelId == diagChannelId }?.title
                ?: allEnabledChannels.firstOrNull { it.channelId == diagChannelId }?.title
                ?: diagChannelId
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SettingsInsetShape)
            .background(DialbirdDrawerBlack)
            .border(0.75.dp, DialbirdBorderSubtle.copy(alpha = 0.45f), SettingsInsetShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (diagChannelTitle.isNotBlank()) {
            Text(
                text = diagChannelTitle,
                color = DialbirdWhite,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (diag.isRunning) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_channel_diag_30s_stop),
                    selected = true,
                    accentTint = DialbirdRose,
                    focusRequester = diagActionFocus,
                    onClick = onCancelDiagnostics,
                )
            } else {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_channel_diag_30s_run),
                    selected = true,
                    accentTint = DialbirdAccentText,
                    enabled = diagChannelId.isNotBlank(),
                    focusRequester = diagActionFocus,
                    onClick = { onRunDiagnostics(diagChannelId) },
                )
            }
        }
        if (diag.isRunning) {
            val latest = diag.samples.lastOrNull()
            val liveLine = if (latest != null) {
                val kbpsText = stringResource(Res.string.settings_unit_kbps_fmt, latest.bitrateKbps.toString())
                val fpsText = stringResource(
                    Res.string.settings_unit_fps_fmt,
                    String.format(numberLocale, "%.1f", latest.fps),
                )
                "${diag.elapsedSec}/${stringResource(Res.string.common_seconds_short, diag.totalDurationSec)} · $kbpsText · $fpsText"
            } else {
                "${diag.elapsedSec}/${stringResource(Res.string.common_seconds_short, diag.totalDurationSec)}"
            }
            Text(
                text = liveLine,
                color = DialbirdAccentText,
                style = TabularTextStyle,
                fontSize = 12.sp,
            )
        }
        diag.error?.takeIf { it.isNotBlank() }?.let { err ->
            Text(
                text = err,
                color = DialbirdRose,
                fontSize = 12.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        diag.report?.let { report ->
            val avgKbps = stringResource(Res.string.settings_unit_kbps_fmt, report.avgBitrateKbps.toString())
            val avgFps = stringResource(
                Res.string.settings_unit_fps_fmt,
                String.format(numberLocale, "%.1f", report.avgFps),
            )
            val stabilityScore = stringResource(Res.string.settings_score_out_of_100_fmt, report.bufferStabilityScore)
            Text(
                text = "${report.channelTitle} · $avgKbps (${report.minBitrateKbps}–${report.maxBitrateKbps}) · $avgFps · $stabilityScore",
                color = DialbirdLiveGreen,
                style = TabularTextStyle,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Text(
                text = stringResource(Res.string.player_stats_rebuffers_line, report.totalRebuffers, report.totalAudioUnderruns),
                color = DialbirdTextMuted,
                style = TabularTextStyle,
                fontSize = if (isTv) 13.sp else 11.sp,
            )
        }
    }
}
