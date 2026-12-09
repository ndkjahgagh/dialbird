package com.dialbird.app.vm.core

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.data.db.ChannelEntity

/**
 * Shared view of the player core owned by DialbirdStore. Controllers that must close or
 * open playback, or stop a matching Cast session, go through this port.
 */
interface PlaybackHost {
    val activeTarget: ActivePlaybackTarget?
    fun isSinglePlayerOpen(): Boolean
    fun closeSinglePlayer()
    fun stopGuidePreviewIfMatches(predicate: (ChannelEntity?) -> Boolean) {}
    fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?)
    /** Raw slot-0 playback position in ms, or null without an active slot-0 player. */
    fun slot0PositionMs(): Long?
    fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean)
}
