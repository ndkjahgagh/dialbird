package com.dialbird.app.apple

import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.DialbirdStore

/** Expose the current sample independently of the large catalog state. */
object ApplePlaybackState {
    fun diagnostics(store: DialbirdStore): ChannelDiagnostics30sState = store.channelDiagnostics30sFlow.value

    fun saveRemotePart(
        store: DialbirdStore,
        profileId: String,
        itemId: String,
        title: String,
        channelId: String?,
        positionMs: Long,
        durationMs: Long,
        partIndex: Int,
        isLastPart: Boolean,
    ) = store.singlePlayback.saveWatchProgressInternal(
        itemType = "recording",
        itemId = itemId,
        title = title,
        channelId = channelId,
        positionMs = positionMs,
        durationMs = durationMs,
        partIndex = partIndex,
        partPositionMs = positionMs,
        isLastPart = isLastPart,
        profileId = profileId,
    )
}
