package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.Recording

/**
 * Only follow a local growing file from this recording. The service/agent owns the
 * upstream throughout capture. Leaving playback must never stop the writer.
 */
internal object RecordingHandoff {
    // Android libmpv releases the watch lease before its native stop has drained.
    // Decline ambiguous formats rather than closing a working viewer to discover the input.
    fun supportedInput(
        desktop: Boolean,
        backend: String,
        url: String,
        format: com.dialbird.app.player.StreamFormat = com.dialbird.app.player.StreamFormat.AUTO,
    ): Boolean {
        val path = url.substringBefore('?').substringBefore('#')
        val http = path.startsWith("http://", true) || path.startsWith("https://", true)
        val hasExtension = path.substringAfterLast('/', missingDelimiterValue = "").contains('.')
        val supportedFormat = path.endsWith(".ts", true) ||
            (!hasExtension && format == com.dialbird.app.player.StreamFormat.PROGRESSIVE_TS)
        return (if (desktop) backend == "libmpv" else backend == "Media3") && http && supportedFormat
    }

    fun eligible(state: MainUiState, channel: ChannelEntity): Boolean {
        val player = state.singlePlayer
        return player.isSinglePlayerOpen && player.isLiveStream &&
            !player.isCatchupPlayback && !player.isReplayPlayback &&
            player.activeChannelId == channel.channelId && player.activeSourceId == channel.sourceId &&
            !state.cast.isConnected && !state.isInPictureInPictureMode &&
            channel.drmScheme.isBlank() && channel.drmLicenseRef.isBlank() &&
            state.dvrSafTreeUri.isNullOrBlank() && !state.smbDvr.enabled &&
            state.sources.any { it.enabled && it.id == channel.sourceId &&
                (it.sourceType == SourceType.M3U_PLAYLIST.name || it.sourceType == SourceType.XTREAM.name) } &&
            allowed(state)
    }

    fun allowed(state: MainUiState): Boolean =
        state.enabledModules.effectiveDvr && !state.isProfilePickerVisible &&
            !state.isProfileSelectionRequired && !state.effectiveParentRules.run { restricted && lockReplays }

    fun matches(item: Recording, scheduled: Recording): Boolean =
        item.id == scheduled.id && item.sourceId == scheduled.sourceId && item.channelId == scheduled.channelId &&
            item.status == Recording.ACTIVE && !item.isSmbStored && !item.isExternalStorage
}
