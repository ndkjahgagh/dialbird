package com.dialbird.app.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.IptvPlayerPool.Companion.buildSlotAudioAttributes
import com.dialbird.app.player.IptvPlayerPool.ManagedSlot
import com.dialbird.app.player.IptvPlayerPool.SavedTrackSelectionHint
import com.dialbird.app.player.IptvPlayerPool.SavedTrackSelectionSnapshot
import java.util.Locale

/**
 * Track selection snapshot/restoration, override clearing, Multi-View grid audio focus,
 * and track listing/selection extracted from [IptvPlayerPool].
 */

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_captureTrackSelectionSnapshot(slot: ManagedSlot): SavedTrackSelectionSnapshot {
    val overrides = runCatching { slot.trackSelector.parameters.overrides }.getOrDefault(emptyMap())
    val tracks = runCatching { slot.player.currentTracks }.getOrNull()
    fun selectedHint(trackType: Int): SavedTrackSelectionHint? {
        if (tracks == null) return null
        for (group in tracks.groups) {
            if (group.type != trackType) continue
            for (i in 0 until group.length) {
                if (group.isTrackSelected(i)) {
                    val fmt = group.getTrackFormat(i)
                    return SavedTrackSelectionHint(
                        language = fmt.language,
                        label = fmt.label,
                        roleFlags = fmt.roleFlags,
                        sampleMimeType = fmt.sampleMimeType,
                        accessibilityChannel = fmt.accessibilityChannel,
                    )
                }
            }
        }
        return null
    }
    val hasAudioOverride = overrides.values.any { it.type == C.TRACK_TYPE_AUDIO }
    val hasTextOverrideOrSelected = !slot.subtitlesDisabled && (
        overrides.values.any { it.type == C.TRACK_TYPE_TEXT } ||
            tracks?.isTypeSelected(C.TRACK_TYPE_TEXT) == true
        )
    return SavedTrackSelectionSnapshot(
        overrides = LinkedHashMap(overrides),
        audioHint = if (hasAudioOverride) selectedHint(C.TRACK_TYPE_AUDIO) else null,
        textHint = if (hasTextOverrideOrSelected) selectedHint(C.TRACK_TYPE_TEXT) else null,
        subtitlesDisabled = slot.subtitlesDisabled,
    )
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_applyTrackSelectionSnapshot(slot: ManagedSlot, snapshot: SavedTrackSelectionSnapshot) {
    if (snapshot.overrides.isNotEmpty()) {
        val builder = slot.trackSelector.buildUponParameters()
        for (override in snapshot.overrides.values) {
            if (snapshot.subtitlesDisabled && override.type == C.TRACK_TYPE_TEXT) continue
            builder.addOverride(override)
        }
        slot.trackSelector.parameters = builder.build()
    }
    slot.pendingRestoredAudioHint = snapshot.audioHint
    slot.pendingRestoredTextHint = if (snapshot.subtitlesDisabled) null else snapshot.textHint
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_maybeRestorePendingTrackHints(slot: ManagedSlot, tracks: Tracks) {
    fun restoreHint(hint: SavedTrackSelectionHint, trackType: Int): Boolean {
        if (!tracks.containsType(trackType)) return false
        var bestGroup: Tracks.Group? = null
        var bestIdx = -1
        var bestScore = 0
        for (group in tracks.groups) {
            if (group.type != trackType) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val fmt = group.getTrackFormat(i)
                var score = 0
                if (!hint.language.isNullOrBlank() && hint.language.equals(fmt.language, ignoreCase = true)) score += 4
                if (!hint.label.isNullOrBlank() && hint.label.equals(fmt.label, ignoreCase = true)) score += 4
                if (!hint.sampleMimeType.isNullOrBlank() && hint.sampleMimeType.equals(fmt.sampleMimeType, ignoreCase = true)) score += 2
                if (hint.roleFlags != 0 && hint.roleFlags == fmt.roleFlags) score += 2
                if (hint.accessibilityChannel != Format.NO_VALUE && hint.accessibilityChannel == fmt.accessibilityChannel) score += 3
                if (score > bestScore) {
                    bestScore = score
                    bestGroup = group
                    bestIdx = i
                }
            }
        }
        val matchedGroup = bestGroup ?: return true
        if (bestIdx >= 0 && !matchedGroup.isTrackSelected(bestIdx)) {
            val builder = slot.trackSelector.buildUponParameters()
                .clearOverridesOfType(trackType)
                .addOverride(TrackSelectionOverride(matchedGroup.mediaTrackGroup, bestIdx))
            if (trackType == C.TRACK_TYPE_TEXT) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            }
            slot.trackSelector.parameters = builder.build()
        }
        return true
    }
    slot.pendingRestoredAudioHint?.let { hint ->
        if (restoreHint(hint, C.TRACK_TYPE_AUDIO)) {
            slot.pendingRestoredAudioHint = null
        }
    }
    if (!slot.subtitlesDisabled) {
        slot.pendingRestoredTextHint?.let { hint ->
            if (restoreHint(hint, C.TRACK_TYPE_TEXT)) {
                slot.pendingRestoredTextHint = null
            }
        }
    } else {
        slot.pendingRestoredTextHint = null
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_resetTrackOverrides(slotIndex: Int) {
    val slot = slots[slotIndex] ?: return
    if (slot.isMultiViewMode) return
    slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
        .build()
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_gridAudioSelectorChange(slot: ManagedSlot, tracks: Tracks): Boolean? {
    if (!slot.isMultiViewMode || slot.released || slots[slot.slotIndex] !== slot) return null
    val layout = lastMultiViewLayoutParams
    return slot.gridAudio.selectorChange(
        layout = layout?.layout,
        count = layout?.tileCount ?: 0,
        audible = slot.slotIndex == focusedAudioSlot,
        backgroundAudioOnly = isBackgroundAudioOnly,
        videoSelected = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO),
        hasAudio = tracks.containsType(C.TRACK_TYPE_AUDIO),
        audioDisabled = C.TRACK_TYPE_AUDIO in slot.trackSelector.parameters.disabledTrackTypes,
    )
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_refreshGridAudio(slot: ManagedSlot, tracks: Tracks) {
    val disabled = gridAudioSelectorChange(slot, tracks) ?: return
    slot.trackSelector.parameters = slot.trackSelector.buildUponParameters()
        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, disabled)
        .build()
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_setFocusedAudioSlot(focusedSlotIndex: Int) {
    val previous = focusedAudioSlot
    focusedAudioSlot = focusedSlotIndex
    // Relinquish the previous focus owner before asking the newly audible player for focus.
    for ((idx, slot) in slots) {
        if (idx == focusedSlotIndex || slot.released || (slot.isMultiViewMode && idx != previous)) continue
        val attrs = buildSlotAudioAttributes(
            passthroughActive = slot.bitstreamPassthroughActive,
            stereoDownmix = !slot.isMultiViewMode && slot.lastEngineConfig.stereoDownmix && !slot.activeSpatializerSkipDownmix,
        )
        slot.player.volume = 0f
        slot.player.setAudioAttributes(attrs, false)
        if (slot.isMultiViewMode) refreshGridAudio(slot, slot.player.currentTracks)
    }
    slots[focusedSlotIndex]?.takeUnless { it.released }?.let { slot ->
        if (slot.isMultiViewMode) refreshGridAudio(slot, slot.player.currentTracks)
        if (previous != focusedSlotIndex || !slot.isMultiViewMode) {
            val attrs = buildSlotAudioAttributes(
                passthroughActive = slot.bitstreamPassthroughActive,
                stereoDownmix = !slot.isMultiViewMode && slot.lastEngineConfig.stereoDownmix &&
                    !slot.activeSpatializerSkipDownmix,
            )
            slot.player.setAudioAttributes(attrs, true)
        }
        val volume = slot.gridAudio.volume(audible = true, confirmed = slot.audioConfirmed)
        if (slot.player.volume != volume) slot.player.volume = volume
        // M166: If a Multi-View tile was paused by a transient audio-focus/noisy event, resume it.
        if (slot.isMultiViewMode && slot.player.playbackState == Player.STATE_READY && !slot.player.playWhenReady) {
            slot.player.play()
        }
    }
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_getAvailableTracks(slotIndex: Int, trackType: Int): List<MediaTrackOption> {
    val player = slots[slotIndex]?.player ?: return emptyList()
    return player.currentTracks.mediaTrackOptions(context, trackType)
}

@OptIn(UnstableApi::class)
internal fun Tracks.mediaTrackOptions(context: android.content.Context, trackType: Int): List<MediaTrackOption> {
    val tracks = this
    val out = mutableListOf<MediaTrackOption>()
    for ((groupIdx, group) in tracks.groups.withIndex()) {
        if (group.type != trackType) continue
        for (trackIdx in 0 until group.length) {
            if (!group.isTrackSupported(trackIdx)) continue
            val fmt = group.getTrackFormat(trackIdx)
            val lang = fmt.language.orEmpty()
            val labelParts = listOfNotNull(
                fmt.label?.takeIf { it.isNotBlank() },
                lang.takeIf { it.isNotBlank() }?.uppercase(Locale.US),
                if (trackType == C.TRACK_TYPE_AUDIO && fmt.channelCount > 0) "${fmt.channelCount}ch" else null,
                fmt.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US),
            ).distinct()
            val label = labelParts.joinToString(" · ").ifBlank {
                val localized = AppLocaleContext.wrap(context)
                if (trackType == C.TRACK_TYPE_AUDIO) {
                    localized.getString(R.string.player_audio_track_fallback, out.size + 1)
                } else {
                    localized.getString(R.string.player_subtitle_track_fallback, out.size + 1)
                }
            }
            out.add(
                MediaTrackOption(
                    groupIndex = groupIdx,
                    trackIndex = trackIdx,
                    label = label,
                    language = lang,
                    isSelected = group.isTrackSelected(trackIdx),
                    trackType = trackType,
                    rawLabel = fmt.label.orEmpty(),
                    channelCount = if (trackType == C.TRACK_TYPE_AUDIO && fmt.channelCount > 0) fmt.channelCount else 0,
                    mimeType = fmt.sampleMimeType.orEmpty(),
                    isDefault = (fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                    isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
                    isHearingImpaired = (fmt.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0,
                    isExternal = fmt.id?.startsWith("dialbird-sidecar-") == true,
                    externalStreamId = fmt.id?.takeIf { it.startsWith("dialbird-sidecar-") }
                        ?.removePrefix("dialbird-sidecar-")?.toLongOrNull(),
                ),
            )
        }
    }
    return out
}

@OptIn(UnstableApi::class)
internal fun IptvPlayerPool.ext_selectTrack(slotIndex: Int, trackType: Int, option: MediaTrackOption?) {
    val slot = slots[slotIndex] ?: return
    val paramsBuilder = slot.trackSelector.buildUponParameters()
        .clearOverridesOfType(trackType)
    if (option == null) {
        if (trackType == C.TRACK_TYPE_TEXT) {
            paramsBuilder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        }
    } else {
        val group = slot.player.currentTracks.groups.getOrNull(option.groupIndex) ?: return
        // Keep the chosen language override ready for the next audio focus handoff.
        paramsBuilder.setTrackTypeDisabled(trackType, trackType == C.TRACK_TYPE_AUDIO && slot.gridAudio.suppressed)
        paramsBuilder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(option.trackIndex)))
    }
    if (trackType == C.TRACK_TYPE_TEXT) slot.subtitlesDisabled = option == null
    slot.trackSelector.parameters = paramsBuilder.build()
}
