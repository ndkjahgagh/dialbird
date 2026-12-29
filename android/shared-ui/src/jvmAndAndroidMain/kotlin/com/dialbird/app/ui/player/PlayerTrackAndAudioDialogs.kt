package com.dialbird.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_active
import com.dialbird.shared.ui.generated.resources.common_global
import com.dialbird.shared.ui.generated.resources.common_reset
import com.dialbird.shared.ui.generated.resources.guide_column_channel
import com.dialbird.shared.ui.generated.resources.guide_ctx_per_channel_audio_sync_global
import com.dialbird.shared.ui.generated.resources.guide_ctx_per_channel_audio_sync_ms
import com.dialbird.shared.ui.generated.resources.player_audio_sync_inline_title
import com.dialbird.shared.ui.generated.resources.player_audio_tracks
import com.dialbird.shared.ui.generated.resources.player_captions_off_disable
import com.dialbird.shared.ui.generated.resources.player_captions_subtitles
import com.dialbird.shared.ui.generated.resources.player_no_subtitles
import com.dialbird.shared.ui.generated.resources.player_only_default_audio
import com.dialbird.shared.ui.generated.resources.player_subtitle_delay_inline_title
import com.dialbird.shared.ui.generated.resources.plex_track_forced
import org.jetbrains.compose.resources.stringResource

private val PLAYER_AUDIO_INLINE_DELTAS = listOf(-100, -50, 0, 50, 100)

internal enum class PlayerAudioSyncScope {
    CHANNEL,
    GLOBAL,
}

internal data class PlayerAudioSyncUiState(
    val canUseChannelScope: Boolean,
    val scope: PlayerAudioSyncScope,
    val channelOffsetMs: Int,
    val globalOffsetMs: Int,
    val hasChannelOverride: Boolean,
    val canEdit: Boolean = true,
) {
    /**
     * Value shown and stepped by the currently selected scope so resetting a channel override to 0ms
     * never snaps the control back to a non-zero global offset or silently mutates global sync.
     */
    val displayedOffsetMs: Int
        get() = if (canUseChannelScope && scope == PlayerAudioSyncScope.CHANNEL) {
            channelOffsetMs
        } else {
            globalOffsetMs
        }
}

internal fun resolveInitialAudioSyncScope(
    canUseChannelScope: Boolean,
    channelOffsetMs: Int,
): PlayerAudioSyncScope =
    if (canUseChannelScope && channelOffsetMs != 0) {
        PlayerAudioSyncScope.CHANNEL
    } else {
        PlayerAudioSyncScope.GLOBAL
    }

internal fun resolveAudioSyncUiState(
    activeChannelId: String,
    isLiveStream: Boolean,
    hasActiveChannel: Boolean,
    isMutationRestricted: Boolean,
    channelPrefOffsetMs: Int,
    globalOffsetMs: Int,
    selectedScope: PlayerAudioSyncScope,
): PlayerAudioSyncUiState {
    val canUseChannel = activeChannelId.isNotBlank() && isLiveStream && hasActiveChannel
    val clampedChannel = channelPrefOffsetMs.coerceIn(-1000, 1000)
    val clampedGlobal = globalOffsetMs.coerceIn(-1000, 1000)
    val hasOverride = canUseChannel && clampedChannel != 0
    val effectiveScope = when {
        !canUseChannel -> PlayerAudioSyncScope.GLOBAL
        isMutationRestricted && hasOverride -> PlayerAudioSyncScope.CHANNEL
        isMutationRestricted -> PlayerAudioSyncScope.GLOBAL
        else -> selectedScope
    }
    return PlayerAudioSyncUiState(
        canUseChannelScope = canUseChannel,
        scope = effectiveScope,
        channelOffsetMs = clampedChannel,
        globalOffsetMs = clampedGlobal,
        hasChannelOverride = hasOverride,
        canEdit = !isMutationRestricted,
    )
}

internal fun applyAudioSyncAdjustment(
    syncState: PlayerAudioSyncUiState,
    activeChannelId: String,
    nextOffsetMs: Int,
    onSetChannelOffset: (channelId: String, offsetMs: Int) -> Unit,
    onSetGlobalOffset: (offsetMs: Int) -> Unit,
) {
    if (!syncState.canEdit) return
    val clamped = nextOffsetMs.coerceIn(-1000, 1000)
    if (syncState.canUseChannelScope && syncState.scope == PlayerAudioSyncScope.CHANNEL && activeChannelId.isNotBlank()) {
        onSetChannelOffset(activeChannelId, clamped)
    } else {
        onSetGlobalOffset(clamped)
    }
}

private fun mediaTrackStableKey(track: MediaTrackOption): String =
    "${track.trackType}|${track.trackId}|${track.groupIndex}:${track.trackIndex}|${track.streamIndex ?: -1}|${track.isExternal}|${track.label}"

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlayerAudioSyncScopeHeader(
    syncState: PlayerAudioSyncUiState,
    onSelectScope: (PlayerAudioSyncScope) -> Unit,
) {
    if (!syncState.canUseChannelScope) return
    FlowRow(
        modifier = Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DialbirdActionPill(
            label = stringResource(Res.string.guide_column_channel),
            selected = syncState.scope == PlayerAudioSyncScope.CHANNEL,
            enabled = syncState.canEdit,
            selectable = true,
            accentTint = DialbirdAccentText,
            onClick = { onSelectScope(PlayerAudioSyncScope.CHANNEL) },
        )
        DialbirdActionPill(
            label = stringResource(Res.string.common_global),
            selected = syncState.scope == PlayerAudioSyncScope.GLOBAL,
            enabled = syncState.canEdit,
            selectable = true,
            accentTint = DialbirdAccentText,
            onClick = { onSelectScope(PlayerAudioSyncScope.GLOBAL) },
        )
    }
    if (syncState.scope == PlayerAudioSyncScope.CHANNEL && !syncState.hasChannelOverride && syncState.globalOffsetMs != 0) {
        Text(
            text = "${stringResource(Res.string.guide_ctx_per_channel_audio_sync_global)} (${formatSignedMsLabel(syncState.globalOffsetMs)})",
            color = DialbirdTextMuted,
            fontSize = 11.sp,
        )
    } else if (syncState.scope == PlayerAudioSyncScope.GLOBAL && syncState.hasChannelOverride) {
        Text(
            text = stringResource(Res.string.guide_ctx_per_channel_audio_sync_ms, syncState.channelOffsetMs),
            color = DialbirdTextMuted,
            fontSize = 11.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrackSelectionDialog(
    findSubtitles: @Composable () -> Unit,
    mode: TrackPickerMode,
    tracks: List<MediaTrackOption>,
    audioSyncState: PlayerAudioSyncUiState,
    onSelectAudioSyncScope: (PlayerAudioSyncScope) -> Unit,
    captionOffsetMs: Long,
    onAdjustAudioSync: (Int) -> Unit,
    onAdjustCaptionOffset: (Long) -> Unit,
    onOpenEdgeSyncBar: () -> Unit,
    onSelect: (MediaTrackOption?) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    val uniqueTracks = remember(tracks) { tracks.distinctBy(::mediaTrackStableKey) }
    val audioEmptyFocusFallback = mode == TrackPickerMode.AUDIO && uniqueTracks.isEmpty()
    val displayedAudioOffsetMs = audioSyncState.displayedOffsetMs
    AdaptiveDialogScaffold(
        title = stringResource(if (mode == TrackPickerMode.AUDIO) Res.string.player_audio_tracks else Res.string.player_captions_subtitles),
        onDismissRequest = onDismiss,
        maxWidth = 500.dp,
        initialFocusRequester = firstFocus.takeUnless { audioEmptyFocusFallback && !audioSyncState.canEdit },
        autoFocusCloseOnTv = audioEmptyFocusFallback && !audioSyncState.canEdit,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (mode == TrackPickerMode.CAPTIONS) {
                item(key = "caption_off") {
                    val noneSelected = uniqueTracks.none { it.isSelected }
                    DialbirdDoubleRingCard(
                        modifier = Modifier.fillMaxWidth().focusRequester(firstFocus),
                        onClick = { onSelect(null) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(Res.string.player_captions_off_disable),
                                color = DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (noneSelected) DialbirdMetadataTag(stringResource(Res.string.common_active), DialbirdLiveGreen)
                        }
                    }
                }
                item(key = "find_subtitles") { findSubtitles() }
            }
            if (uniqueTracks.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(if (mode == TrackPickerMode.AUDIO) Res.string.player_only_default_audio else Res.string.player_no_subtitles),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                    )
                }
            } else {
                itemsIndexed(uniqueTracks, key = { _, t -> mediaTrackStableKey(t) }, contentType = { _, _ -> "track_opt" }) { idx, opt ->
                    DialbirdDoubleRingCard(
                        modifier = Modifier.fillMaxWidth().let {
                            if (mode == TrackPickerMode.AUDIO && idx == 0) it.focusRequester(firstFocus) else it
                        },
                        onClick = { onSelect(opt) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.Start),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val forced = stringResource(Res.string.plex_track_forced)
                            val trackLabel = buildList {
                                add(opt.label)
                                if (mode == TrackPickerMode.CAPTIONS) {
                                    if (opt.isForced && !opt.label.contains(forced, ignoreCase = true)) add(forced)
                                    if (opt.isHearingImpaired && !opt.label.contains("SDH", ignoreCase = true)) add("SDH")
                                }
                            }.joinToString(" · ")
                            Text(
                                trackLabel,
                                color = DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (opt.isSelected) DialbirdMetadataTag(stringResource(Res.string.common_active), DialbirdLiveGreen)
                        }
                    }
                }
            }
            item(key = "track_sync") {
                Column {
                    // Inline 2-click Audio Sync / Subtitle Delay controls directly inside the track picker.
                    Spacer(Modifier.height(6.dp))
                    if (mode == TrackPickerMode.AUDIO) {
                        Text(
                            text = stringResource(Res.string.player_audio_sync_inline_title, formatSignedMsLabel(displayedAudioOffsetMs)),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        PlayerAudioSyncScopeHeader(
                            syncState = audioSyncState,
                            onSelectScope = onSelectAudioSyncScope,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PLAYER_AUDIO_INLINE_DELTAS.forEach { delta ->
                                val lbl = if (delta == 0) {
                                    stringResource(Res.string.common_reset)
                                } else {
                                    formatSignedMsLabel(delta)
                                }
                                DialbirdActionPill(
                                    label = lbl,
                                    enabled = audioSyncState.canEdit,
                                    selected = delta == 0 && displayedAudioOffsetMs == 0,
                                    accentTint = DialbirdGold,
                                    focusRequester = if (audioEmptyFocusFallback && audioSyncState.canEdit && delta == 0) firstFocus else null,
                                    onClick = {
                                        val next = if (delta == 0) 0 else (displayedAudioOffsetMs + delta).coerceIn(-1000, 1000)
                                        onAdjustAudioSync(next)
                                    },
                                )
                            }
                        }
                    } else {
                        Text(
                            text = stringResource(Res.string.player_subtitle_delay_inline_title, formatSignedMsLabel(captionOffsetMs)),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        SubtitleSyncControls(
                            offsetMs = captionOffsetMs,
                            onAdjustOffset = onAdjustCaptionOffset,
                            resetAccentTint = DialbirdGold,
                            onOpenEdgeSyncBar = onOpenEdgeSyncBar,
                        )
                    }
                }
            }
        }
    }
}
