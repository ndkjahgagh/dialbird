package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.StreamCapacity.RecordingAvailability
import com.dialbird.app.ui.collectAsStateMultiplatform
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.backupProviderNames
import com.dialbird.app.vm.ProfileController
import com.dialbird.app.vm.ProviderCheckStatus
import com.dialbird.app.vm.ProviderHealth
import com.dialbird.app.vm.StreamOutcome
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProviderDiagnosticsPanel(state: MainUiState, viewModel: DialbirdStore) {
    if (state.effectiveParentRules.restricted || state.activeProfile.id == ProfileController.LOCKED_PROFILE_ID) return
    val fallback = stringResource(Res.string.provider_health_fallback)
    val names = remember(state.sources, fallback) { backupProviderNames(state.sources, fallback) }
    if (names.isEmpty()) return
    var expanded by remember(state.activeProfile.id) { mutableStateOf(false) }
    DialbirdActionPill(
        label = stringResource(Res.string.provider_health_title),
        selected = expanded,
        accentTint = DialbirdGold,
        onClick = { expanded = !expanded },
    )
    if (!expanded) return

    var selection by remember { mutableStateOf(names.keys.first()) }
    val source = state.sources.firstOrNull { it.enabled && it.id == selection }
        ?: state.sources.first { it.enabled }
    val snapshots by viewModel.providerHealth.collectAsStateMultiplatform()
    val health = snapshots[source.id] ?: ProviderHealth()
    val guide = state.guideHealthBySource[source.id]
    val recordings = remember(state.recordings, source.id) { state.recordings.filter { it.sourceId == source.id } }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Detail(stringResource(Res.string.provider_health_hint))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            names.forEach { (id, name) ->
                DialbirdActionPill(
                    label = name, selected = id == source.id, selectable = true,
                    accentTint = DialbirdGold, onClick = { selection = id },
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
            Detail(stringResource(label) + (check.elapsedMs?.let { " · $it ms" } ?: ""))
        }
        Detail(listOfNotNull(
            stringResource(Res.string.provider_health_channels) + " " + source.lastSyncChannelCount,
            guide?.takeIf { it.epgConfigured }?.let { stringResource(Res.string.provider_health_programs) + " " + it.programsKept },
            if (source.lastSyncError.isNotBlank() || !guide?.lastGuideError.isNullOrBlank()) {
                stringResource(Res.string.provider_health_sync_error)
            } else null,
        ).joinToString("  ·  "))
        PlaybackStatistics(health)
        val capacity = when (viewModel.recordingAvailability(source.id)) {
            RecordingAvailability.FREE -> Res.string.provider_health_free
            RecordingAvailability.WOULD_PAUSE -> Res.string.provider_health_pause
            RecordingAvailability.FULL -> Res.string.provider_health_full
        }
        Detail(listOf(
            stringResource(capacity),
            stringResource(Res.string.provider_health_recording) + " " + recordings.count { it.status == Recording.ACTIVE },
            stringResource(Res.string.provider_health_scheduled) + " " + recordings.count { it.status == Recording.SCHEDULED },
        ).joinToString("  ·  "))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val type = SourceType.fromString(source.sourceType)
            if (type == SourceType.M3U_PLAYLIST || type == SourceType.XTREAM) {
                DialbirdActionPill(
                    label = stringResource(Res.string.provider_health_run),
                    enabled = check?.status != ProviderCheckStatus.CHECKING,
                    accentTint = DialbirdGold,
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
    Detail(listOfNotNull(
        stringResource(Res.string.provider_health_reliability) + " $score% ($pictures/$total)",
        if (median == null) null else stringResource(Res.string.provider_health_picture) + " $median ms",
    ).joinToString("  ·  "))
    Detail(listOf(
        stringResource(Res.string.provider_health_stalls) + " $stalls",
        stringResource(Res.string.provider_health_refusals) + " $denied",
        stringResource(Res.string.provider_health_other) + " $other",
    ).joinToString("  ·  "))
    Text(stringResource(Res.string.provider_health_latest), color = DialbirdGold, fontSize = 14.sp)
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
        Detail(listOfNotNull(
            stringResource(outcome),
            sample.backend,
            sample.firstPictureMs?.let { "$it ms" },
            sample.bytesRead?.let { if (it < 1024L) "$it B" else (it / 1024).toString() + " KiB" },
        ).joinToString("  ·  "))
    }
}

@Composable
private fun Detail(text: String) {
    Text(text, color = DialbirdTextMuted, fontSize = 14.sp, lineHeight = 20.sp)
}
