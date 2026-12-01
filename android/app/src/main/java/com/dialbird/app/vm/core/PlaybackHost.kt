package com.dialbird.app.vm.core

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.data.db.ChannelEntity

/**
 * Shared view of the player core that stays in MainViewModel. Controllers that must close or
 * open playback, or stop a matching Cast session, go through this instead of a VM reference.
 * Implemented by MainViewModel; never called from a controller's constructor or init.
 *
 * Introduced with the DVR step; its first consumer is the Jellyfin controller (step 5).
 */
interface PlaybackHost {
    val activeTarget: ActivePlaybackTarget?
    fun isSinglePlayerOpen(): Boolean
    fun closeSinglePlayer()
    fun openChannelInSinglePlayer(channel: ChannelEntity, gameId: String?)
    /** playerPool.getSlot(0)?.player?.currentPosition: the raw slot-0 position, null without a player. */
    fun slot0PositionMs(): Long?
    fun stopCastPlaybackIfMatches(predicate: (ActivePlaybackTarget?) -> Boolean)
}
