package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity.RecordingAvailability
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.guide.resolveGuideDepthDisplay
import com.dialbird.app.ui.guide.resolveLogoDiagnosticsDisplay
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.backupProviderNames
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProviderCheckStatus
import com.dialbird.app.vm.ProviderHealth
import com.dialbird.app.vm.StreamOutcome
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.StringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProviderDiagnosticsPanel(state: MainUiState, viewModel: DialbirdStore) {
    if (state.effectiveParentRules.restricted || state.activeProfile.id == ProfileController.LOCKED_PROFILE_ID) return
    val fallback = stringResource(Res.string.provider_health_fallback)
    val names = remember(state.sources, fallback) { backupProviderNames(state.sources, fallback) }
    if (names.isEmpty()) return
    var expanded by remember(state.activeProfile.id) { mutableStateOf(false) }
    val disclosureState = stringResource(if (expanded) Res.string.a11y_expanded else Res.string.a11y_collapsed)
    DialbirdActionPill(
        label = stringResource(Res.string.provider_health_title),
        selected = expanded,
        accentTint = DialbirdGold,
        modifier = Modifier.semantics {
            stateDescription = disclosureState
            if (expanded) {
                collapse {
                    expanded = false
                    true
                }
            } else {
                expand {
                    expanded = true
                    true
                }
            }
        },
        onClick = { expanded = !expanded },
    )
    if (!expanded) return

    var selection by remember(state.activeProfile.id) { mutableStateOf(names.keys.first()) }
    val source = state.sources.firstOrNull { it.enabled && it.id == selection }
        ?: state.sources.firstOrNull { it.enabled }
        ?: return
    val snapshots by viewModel.providerHealth.collectAsStateMultiplatform()
    val health = snapshots[source.id] ?: ProviderHealth()
    val guide = state.guideHealthBySource[source.id]
    val recordings = remember(state.recordings, source.id) { state.recordings.filter { it.sourceId == source.id } }
    val isTv = LocalIsTvDevice.current
    val runCheckFocus = remember { FocusRequester() }
    val isChecking = health.check?.status == ProviderCheckStatus.CHECKING
    var wasChecking by remember(source.id) { mutableStateOf(isChecking) }
    LaunchedEffect(isChecking, isTv) {
        if (wasChecking && !isChecking && isTv) {
            withFrameNanos { }
            runCheckFocus.requestFocusSafely()
        }
        wasChecking = isChecking
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Detail(stringResource(Res.string.provider_health_hint))
        FlowRow(
            modifier = Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            names.forEach { (id, name) ->
                DialbirdActionPill(
                    label = name,
                    selected = id == source.id,
                    selectable = true,
                    accentTint = DialbirdGold,
                    onClick = { selection = id },
                )
            }
        }
        val check = health.check
        if (check != null) {
            val label = when (check.status) {
                ProviderCheckStatus.CHECKING -> Res.string.provider_health_checking
                ProviderCheckStatus.ACTIVE -> Res.string.provider_health_active
                ProviderCheckStatus.INACTIVE -> Res.string.provider_health_inactive
                ProviderCheckStatus.PLAYLIST -> Res.string.provider_health_playlist
                ProviderCheckStatus.UNSUPPORTED -> Res.string.provider_health_unsupported
                ProviderCheckStatus.FAILED -> Res.string.provider_health_failed
                ProviderCheckStatus.TIMEOUT -> Res.string.provider_health_timeout
            }
            val statusColor = when (check.status) {
                ProviderCheckStatus.ACTIVE, ProviderCheckStatus.PLAYLIST -> DialbirdLiveGreen
                ProviderCheckStatus.FAILED, ProviderCheckStatus.TIMEOUT, ProviderCheckStatus.INACTIVE -> DialbirdRose
                ProviderCheckStatus.CHECKING -> DialbirdAccentText
                ProviderCheckStatus.UNSUPPORTED -> DialbirdTextMuted
            }
            val elapsedPart = check.elapsedMs?.let {
                " · " + stringResource(Res.string.settings_unit_ms_fmt, it.toString())
            } ?: ""
            Detail(
                text = stringResource(label) + elapsedPart,
                color = statusColor,
                live = true,
            )
        }
        val hasSyncErr = source.lastSyncError.isNotBlank() || !guide?.lastGuideError.isNullOrBlank()
        val isHorizonFrozen = GuideHealthPolicy.isHorizonFrozen(guide)
        Detail(
            text = listOfNotNull(
                metric(Res.string.provider_health_channels, source.lastSyncChannelCount),
                guide?.takeIf { it.epgConfigured }?.let { metric(Res.string.provider_health_programs, it.programsKept) },
                if (hasSyncErr) stringResource(Res.string.provider_health_sync_error) else null,
                if (isHorizonFrozen) stringResource(Res.string.provider_health_epg_frozen) else null,
            ).joinToString("  ·  "),
            color = when {
                hasSyncErr -> DialbirdRose
                isHorizonFrozen -> DialbirdGold
                else -> DialbirdTextMuted
            },
            live = hasSyncErr || isHorizonFrozen,
        )
        if (guide != null) {
            val depth = resolveGuideDepthDisplay(guide.depthMetrics)
            if (depth != null) {
                Detail(
                    text = stringResource(
                        Res.string.guide_health_depth_summary,
                        depth.onNowCount,
                        depth.hasImmediateNextCount,
                        depth.continuous24hCount,
                    ),
                )
                if (depth.hasCaveats) {
                    Detail(
                        text = stringResource(
                            Res.string.guide_health_depth_caveats,
                            depth.singleBlockStationCount,
                            depth.inferredEndCount,
                        ),
                        color = DialbirdGold,
                    )
                }
            }
            val logos = resolveLogoDiagnosticsDisplay(guide.logoDiagnostics, includeWhenZero = true)
            if (logos != null) {
                Detail(
                    text = stringResource(
                        Res.string.guide_health_logo_diagnostics,
                        logos.missingLogoUrlCount,
                        logos.logoLoadFailureCount,
                    ),
                    color = if (logos.logoLoadFailureCount > 0) DialbirdRose else DialbirdTextMuted,
                )
            }
        }
        PlaybackStatistics(health)
        val capacity = when (viewModel.recordingAvailability(source.id)) {
            RecordingAvailability.FREE -> Res.string.provider_health_free
            RecordingAvailability.WOULD_PAUSE -> Res.string.provider_health_pause
            RecordingAvailability.FULL -> Res.string.provider_health_full
        }
        Detail(
            listOf(
                stringResource(capacity),
                metric(Res.string.provider_health_recording, recordings.count { it.status == Recording.ACTIVE }),
                metric(Res.string.provider_health_scheduled, recordings.count { it.status == Recording.SCHEDULED }),
            ).joinToString("  ·  "),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val type = SourceType.fromString(source.sourceType)
            if (type == SourceType.M3U_PLAYLIST || type == SourceType.XTREAM) {
                DialbirdActionPill(
                    label = stringResource(Res.string.provider_health_run),
                    enabled = !isChecking,
                    accentTint = DialbirdGold,
                    focusRequester = runCheckFocus,
                    onClick = { viewModel.checkProvider(source.id) },
                )
            }
            if (snapshots.isNotEmpty()) {
                DialbirdActionPill(label = stringResource(Res.string.common_clear), onClick = viewModel::clearProviderHealth)
            }
        }
    }
}

@Composable
private fun metric(label: StringResource, value: Any): String =
    stringResource(Res.string.provider_health_metric, stringResource(label), value.toString())

@Composable
private fun PlaybackStatistics(health: ProviderHealth) {
    if (health.samples.isEmpty()) {
        Detail(stringResource(Res.string.provider_health_none))
        return
    }
    val score = health.reliability
    val pictures = health.successes
    val total = health.samples.size
    val stalls = health.samples.count { it.outcome == StreamOutcome.STALLED }
    val denied = health.samples.count { it.outcome == StreamOutcome.REFUSED || it.outcome == StreamOutcome.BUSY }
    val other = total - pictures - stalls - denied
    val median = health.medianStartMs
    val scorePct = stringResource(Res.string.settings_unit_percent_fmt, score.toString())
    Detail(
        listOfNotNull(
            metric(Res.string.provider_health_reliability, "$scorePct ($pictures/$total)"),
            if (median == null) null else metric(Res.string.provider_health_picture, stringResource(Res.string.settings_unit_ms_fmt, median.toString())),
        ).joinToString("  ·  "),
    )
    Detail(
        listOf(
            metric(Res.string.provider_health_stalls, stalls),
            metric(Res.string.provider_health_refusals, denied),
            metric(Res.string.provider_health_other, other),
        ).joinToString("  ·  "),
    )
    Text(
        stringResource(Res.string.provider_health_latest),
        color = DialbirdAccentText,
        fontSize = 14.sp,
        modifier = Modifier.semantics { heading() },
    )
    health.samples.takeLast(5).asReversed().forEach { sample ->
        val outcome = when (sample.outcome) {
            StreamOutcome.PICTURE -> Res.string.provider_health_rendered
            StreamOutcome.AUDIO -> Res.string.player_radio_station_badge
            StreamOutcome.INTERRUPTED -> Res.string.provider_health_interrupted
            StreamOutcome.STALLED -> Res.string.provider_health_stalled
            StreamOutcome.REFUSED -> Res.string.provider_health_refused
            StreamOutcome.BUSY -> Res.string.provider_health_busy
            StreamOutcome.UNAVAILABLE -> Res.string.provider_health_unavailable
        }
        Detail(
            listOfNotNull(
                stringResource(outcome),
                sample.backend,
                sample.firstPictureMs?.let { stringResource(Res.string.settings_unit_ms_fmt, it.toString()) },
                sample.bytesRead?.let { bytes ->
                    if (bytes < 1024L) {
                        stringResource(Res.string.settings_unit_bytes_fmt, bytes.toString())
                    } else {
                        stringResource(Res.string.settings_unit_kib_fmt, (bytes / 1024L).toString())
                    }
                },
            ).joinToString("  ·  "),
        )
    }
}

@Composable
private fun Detail(
    text: String,
    color: Color = DialbirdTextMuted,
    live: Boolean = false,
) {
    Text(
        text = text,
        color = color,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        modifier = if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
    )
}
