package com.dialbird.app

import com.dialbird.app.player.MediaTrackOption
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.player.VodTrackMatcher
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexPlaybackPlan

/** A live caption change replaces the stream, without resuming a bookmark or unpausing it. */
internal data class PlexTrackHandoff(
    val positionMs: Long,
    val paused: Boolean,
    val speed: Float,
    val decoder: VideoDecoderMode?,
) {
    companion object {
        fun capture(
            previous: ActivePlaybackTarget.PlexItemTarget,
            current: ActivePlaybackTarget?,
            player: ActivePlaybackState,
            currentPositionMs: Long?,
            originalPositionMs: Long,
        ): PlexTrackHandoff? {
            if (current !is ActivePlaybackTarget.PlexItemTarget ||
                previous.plan.sessionIdentifier != current.plan.sessionIdentifier ||
                previous.item.ratingKey != current.item.ratingKey ||
                !player.isSinglePlayerOpen || !player.isPlexPlayback
            ) return null
            return PlexTrackHandoff(
                positionMs = currentPositionMs?.takeIf { it >= 0L } ?: originalPositionMs.coerceAtLeast(0L),
                paused = player.isPaused,
                speed = player.playbackSpeed,
                decoder = player.videoDecoderOverride,
            )
        }
    }
}

/** Plex stream IDs are server-wide identifiers, never Android group or mpv track numbers. */
internal object PlexTrackMatcher {
    fun descriptor(stream: PlexMediaStream) = MediaTrackOption(
        groupIndex = -1, trackIndex = -1, trackType = stream.streamType,
        label = stream.displayTitle.ifBlank { stream.title },
        language = stream.languageCode.ifBlank { stream.languageTag },
        channelCount = stream.channels, isSelected = true,
        isForced = stream.forced, isHearingImpaired = stream.hearingImpaired,
    )

    fun rematch(
        part: PlexMediaPart?, saved: com.dialbird.app.player.SavedTrackDescriptor?, subtitles: Boolean,
    ): Long? {
        if (part == null || saved == null) return null
        val language = VodTrackMatcher.normalizeLanguageCode(saved.language)
        val options = part.streams.filter {
            it.id > 0 && (if (subtitles) it.isSubtitle else it.isAudio) &&
                (!subtitles || ((saved.isForced == null || it.forced == saved.isForced) &&
                    (saved.isHearingImpaired == null || it.hearingImpaired == saved.isHearingImpaired))) &&
                (language.isBlank() || VodTrackMatcher.normalizeLanguageCode(it.languageCode.ifBlank { it.languageTag }) == language)
        }
        if (saved.label.isNotBlank()) options.singleOrNull {
            it.displayTitle.equals(saved.label, true) || it.title.equals(saved.label, true)
        }?.let { return it.id }
        if (language.isBlank()) return null
        return options.singleOrNull { saved.channelCount <= 0 || it.channels == saved.channelCount }?.id
    }

    private const val DEFERRED_PREFIX = "plex-sidecar:"

    fun isDeferred(option: MediaTrackOption): Boolean =
        option.groupIndex == -2 && option.trackId.startsWith(DEFERRED_PREFIX)

    /** Metadata-only picker entries. No request, authenticated URL or file path enters the picker. */
    fun deferredSubtitles(
        plan: PlexPlaybackPlan,
        part: PlexMediaPart?,
        nativeTracks: List<MediaTrackOption>,
        targetSequence: Long,
    ): List<MediaTrackOption> {
        if (part == null || plan.isOffline || plan.subtitlesBurnedIn ||
            (plan.externalSubtitles.isNotEmpty() && !plan.clientSubtitlesDisabled) ||
            nativeTracks.any { it.isExternal }
        ) return emptyList()
        return part.streams.asSequence()
            .filter { it.isSubtitle && it.id > 0 && it.key.isNotBlank() }
            .filter { PlexClient.resolveServerRelativeUrl(plan.apiBaseUrl, it.key).isNotBlank() }
            .distinctBy { it.id }
            .mapIndexed { index, stream ->
                val language = stream.languageCode.ifBlank { stream.languageTag }.takeIf {
                    it.length <= 16 && it.all { c -> c.isLetterOrDigit() || c == '-' }
                }.orEmpty()
                val label = sequenceOf(stream.displayTitle, stream.language, language, stream.codec)
                    .firstOrNull { text ->
                        text.isNotBlank() && text.length <= 120 &&
                            text.all { it.isLetterOrDigit() || it in " ().,+_-" }
                    } ?: "Plex"
                MediaTrackOption(
                    groupIndex = -2, trackIndex = index, trackType = 3,
                    trackId = "$DEFERRED_PREFIX$targetSequence:${stream.id}",
                    label = "$label · ${index + 1}", language = language, isSelected = false,
                    isForced = stream.forced, isHearingImpaired = stream.hearingImpaired,
                    isExternal = true, externalStreamId = stream.id,
                )
            }.toList()
    }

    /**
     * Keep decoder restarts and the per-part cache in sync with the last in-player change.
     * If the engine cannot identify a Plex stream unambiguously, drop the stale explicit
     * selection so the normal saved language/role preference can take over.
     */
    fun afterSelection(
        target: ActivePlaybackTarget.PlexItemTarget,
        part: PlexMediaPart?,
        option: MediaTrackOption?,
        options: List<MediaTrackOption>,
        subtitles: Boolean,
    ): PlexPlaybackPlan {
        val plan = target.plan
        val streamId = when {
            option == null && subtitles -> 0L
            option == null -> return plan
            subtitles && option.externalStreamId != null -> option.externalStreamId?.takeIf { it > 0L }
            else -> part?.streams?.singleOrNull { stream ->
                stream.id > 0L && (if (subtitles) stream.isSubtitle else stream.isAudio) &&
                    match(target.item, stream.id, options, subtitles)?.trackId == option.trackId
            }?.id
        }
        return if (subtitles) {
            plan.copy(
                selectedSubtitleStreamId = streamId,
                explicitSubtitleSelection = streamId != null,
                automaticSubtitles = false,
                externalSubtitles = plan.externalSubtitles.map { it.copy(isDefault = it.streamId == streamId) },
            )
        } else {
            plan.copy(selectedAudioStreamId = streamId, grantedAudioStreamId = null, explicitAudioSelection = streamId != null)
        }
    }

    fun match(
        item: PlexMediaItem,
        streamId: Long?,
        options: List<MediaTrackOption>,
        subtitles: Boolean,
    ): MediaTrackOption? {
        if (streamId == null || streamId <= 0L || options.isEmpty()) return null
        if (subtitles) options.singleOrNull { it.externalStreamId == streamId }?.let { return it }
        fun matchesType(s: PlexMediaStream) = if (subtitles) s.isSubtitle else s.isAudio
        val part = item.media.asSequence().flatMap { it.parts.asSequence() }
            .firstOrNull { p -> p.streams.any { it.id == streamId && matchesType(it) } } ?: return null
        val stream = part.streams.first { it.id == streamId && matchesType(it) }
        val external = subtitles && stream.key.isNotBlank()
        val tracks = options.filter { it.isExternal == external }
        if (!external && stream.index != null) {
            tracks.singleOrNull { it.streamIndex == stream.index }?.let { return it }
        }
        val language = VodTrackMatcher.normalizeLanguageCode(stream.languageCode.ifBlank { stream.languageTag })
        val matching = tracks.filter { track ->
            val lang = VodTrackMatcher.normalizeLanguageCode(track.language)
            language.isEmpty() || lang.isEmpty() || language == lang
        }
        val titles = listOf(stream.title, stream.displayTitle, stream.extendedDisplayTitle).filter { it.isNotBlank() }
        matching.singleOrNull { track -> titles.any { it.equals(track.rawLabel, ignoreCase = true) } }?.let { return it }
        // External sources may arrive asynchronously. Never guess based on registration order.
        if (external) return null
        val peers = part.streams.filter { matchesType(it) && (!subtitles || it.key.isBlank()) }
        if (tracks.size != peers.size) return null
        val sameRole = matching.filter {
            if (subtitles) it.isForced == stream.forced && it.isHearingImpaired == stream.hearingImpaired
            else stream.channels <= 0 || stream.channels == it.channelCount
        }
        sameRole.singleOrNull()?.let { return it }
        return tracks.getOrNull(peers.indexOf(stream))?.takeIf { it in matching }
    }
}
