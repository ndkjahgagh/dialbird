package com.dialbird.app.player

import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.player.api.PlaybackEngineListener
import com.dialbird.app.player.api.PlayerSlotHandle
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Immutable state snapshot published atomically via `@Volatile` into [MpvSessionPlayer] so
 * Media3's `SimpleBasePlayer.getState()` never acquires `AndroidMpvPlaybackEngine.stateLock` on
 * the Android Main thread.
 */
internal data class MpvSessionSnapshot(
    val slotId: Int,
    val prepGen: Long = 0L,
    val channelId: String = "",
    val isLive: Boolean = true,
    val status: SlotPlaybackStatus = SlotPlaybackStatus.IDLE,
    val playWhenReady: Boolean = false,
    val isBuffering: Boolean = false,
    val isSeekable: Boolean = false,
    val playbackSpeed: Float = 1f,
    val hasMediaItem: Boolean = false,
    val durationMs: Long = 0L,
    val positionMsProvider: () -> Long = { 0L },
    val bufferedMsProvider: () -> Long = { 0L },
) {
    fun toMedia3PlaybackState(): Int = when (status) {
        SlotPlaybackStatus.BUFFERING -> Player.STATE_BUFFERING
        SlotPlaybackStatus.READY -> Player.STATE_READY
        SlotPlaybackStatus.ENDED -> Player.STATE_ENDED
        else -> Player.STATE_IDLE
    }

    companion object {
        fun idle(slotId: Int): MpvSessionSnapshot = MpvSessionSnapshot(slotId = slotId)
    }
}

/**
 * Media3 `SimpleBasePlayer` bridge backing [MediaSession] for an active libmpv playback slot.
 *
 * Reads strictly from an immutable `@Volatile` [MpvSessionSnapshot] without locking `stateLock`
 * on the Main thread.
 */
@OptIn(UnstableApi::class)
internal class MpvSessionPlayer(
    private val slotId: Int,
    looper: Looper,
    private val runOnMain: (() -> Unit) -> Unit,
    private val listeners: CopyOnWriteArrayList<PlaybackEngineListener>,
    private val slotHandleProvider: (Int) -> PlayerSlotHandle,
    initialSnapshot: MpvSessionSnapshot = MpvSessionSnapshot.idle(slotId),
) : SimpleBasePlayer(looper), BackgroundSessionRegistry.DisplayMetadataSink {

    @Volatile
    private var snapshot: MpvSessionSnapshot = initialSnapshot

    @Volatile
    private var displayTitle: String = ""

    @Volatile
    private var displaySubtitle: String = ""

    fun currentSnapshot(): MpvSessionSnapshot = snapshot

    fun publishSnapshot(next: MpvSessionSnapshot) {
        snapshot = next
        refreshSessionState()
    }

    override fun setDisplayMetadata(title: String, subtitle: String) {
        if (title == displayTitle && subtitle == displaySubtitle) return
        displayTitle = title
        displaySubtitle = subtitle
        refreshSessionState()
    }

    fun refreshSessionState() {
        runOnMain { invalidateState() }
    }

    override fun getState(): State {
        val snap = snapshot
        // H24: Enforce SimpleBasePlayer.State invariants — empty playlists are only legal in STATE_IDLE/STATE_ENDED,
        // and isLoading must be false in IDLE/ENDED (otherwise MediaSession.Builder.build() throws IllegalArgumentException).
        val (pbState, isLoading) = resolveSafePlaybackStateAndLoading(snap)
        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_SET_SPEED_AND_PITCH,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
            )
            .apply {
                if (snap.isSeekable) {
                    add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                }
            }
            .build()
        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(
                snap.playWhenReady,
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            )
            .setPlaybackState(pbState)
            .setIsLoading(isLoading)
            .setPlaybackParameters(PlaybackParameters(snap.playbackSpeed))
        if (snap.hasMediaItem) {
            val titleSnapshot = displayTitle
            val subtitleSnapshot = displaySubtitle
            val metadata = MediaMetadata.Builder()
                .apply {
                    if (titleSnapshot.isNotBlank()) {
                        setTitle(titleSnapshot)
                        setDisplayTitle(titleSnapshot)
                    }
                    if (subtitleSnapshot.isNotBlank()) {
                        setSubtitle(subtitleSnapshot)
                        setArtist(subtitleSnapshot)
                    }
                }
                .build()
            val mediaItem = MediaItem.Builder()
                .setMediaId(snap.channelId.ifBlank { "slot-$slotId" })
                .setMediaMetadata(metadata)
                .build()
            val durUs = snap.durationMs
                .takeIf { it > 0L && !snap.isLive }
                ?.times(1000L)
                ?: C.TIME_UNSET
            val itemData = MediaItemData.Builder(snap.prepGen)
                .setMediaItem(mediaItem)
                .setMediaMetadata(metadata)
                .setIsSeekable(snap.isSeekable)
                .setIsDynamic(snap.isLive)
                .setDurationUs(durUs)
                .build()
            builder.setPlaylist(listOf(itemData))
            builder.setCurrentMediaItemIndex(0)
            val posProvider = snap.positionMsProvider
            val bufProvider = snap.bufferedMsProvider
            builder.setContentPositionMs { posProvider() }
            builder.setTotalBufferedDurationMs { bufProvider() }
        } else {
            builder.setPlaylist(emptyList())
            builder.setCurrentMediaItemIndex(C.INDEX_UNSET)
        }
        return builder.build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val hasListeners = listeners.isNotEmpty()
        if (hasListeners) {
            listeners.forEach { it.onExternalPlaybackCommand(slotId, playWhenReady) }
        } else {
            slotHandleProvider(slotId).setPlayWhenReady(playWhenReady)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        val hasListeners = listeners.isNotEmpty()
        if (hasListeners) {
            listeners.forEach { it.onExternalStopCommand(slotId) }
        } else {
            slotHandleProvider(slotId).stop()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (positionMs != C.TIME_UNSET && positionMs >= 0L) {
            slotHandleProvider(slotId).seekTo(positionMs)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        slotHandleProvider(slotId).setPlaybackSpeed(playbackParameters.speed)
        return Futures.immediateVoidFuture()
    }
}

/**
 * Manages [MediaSession] creation, publishing into [BackgroundSessionRegistry], custom Stop
 * commands, and release for [AndroidMpvPlaybackEngine].
 */
@OptIn(UnstableApi::class)
internal class MpvSessionAdapter(
    private val appContext: Context,
    private val runOnMain: (() -> Unit) -> Unit,
    private val listeners: CopyOnWriteArrayList<PlaybackEngineListener>,
    private val slotHandleProvider: (Int) -> PlayerSlotHandle,
) {
    data class SessionBinding(
        val sessionPlayer: MpvSessionPlayer,
        val mediaSession: MediaSession,
    )

    private inner class MpvSessionCallback(
        private val slotId: Int,
    ) : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val stopButton = CommandButton.Builder(CommandButton.ICON_STOP)
                .setDisplayName(AppLocaleContext.wrap(appContext).getString(R.string.common_stop))
                .setSessionCommand(SessionCommand(IptvPlayerPool.SESSION_COMMAND_STOP, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(IptvPlayerPool.SESSION_COMMAND_STOP, Bundle.EMPTY))
                        .build(),
                )
                .setAvailablePlayerCommands(
                    MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                        .removeAll(*BackgroundPlaybackPolicy.SESSION_BLOCKED_PLAYER_COMMANDS)
                        .remove(Player.COMMAND_PREPARE)
                        .build(),
                )
                .setMediaButtonPreferences(listOf(stopButton))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == IptvPlayerPool.SESSION_COMMAND_STOP) {
                if (listeners.isNotEmpty()) {
                    listeners.forEach { it.onExternalStopCommand(slotId) }
                } else {
                    slotHandleProvider(slotId).stop()
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }
    }

    fun createAndPublish(
        slotId: Int,
        prepGen: Long,
        initialSnapshot: MpvSessionSnapshot,
    ): SessionBinding? {
        val sessionPlayer = MpvSessionPlayer(
            slotId = slotId,
            looper = Looper.getMainLooper(),
            runOnMain = runOnMain,
            listeners = listeners,
            slotHandleProvider = slotHandleProvider,
            initialSnapshot = initialSnapshot,
        )
        val session = runCatching {
            MediaSession.Builder(appContext, sessionPlayer)
                .setId("dialbird-mpv-$slotId-$prepGen")
                .setSessionActivity(MediaPlaybackService.openPlayerPendingIntent(appContext))
                .setCallback(MpvSessionCallback(slotId))
                .build()
        }.getOrNull() ?: return null
        runCatching { BackgroundSessionRegistry.publish(session) }
        return SessionBinding(sessionPlayer = sessionPlayer, mediaSession = session)
    }

    fun release(session: MediaSession?, sessionPlayer: MpvSessionPlayer?, slotId: Int) {
        sessionPlayer?.publishSnapshot(MpvSessionSnapshot.idle(slotId))
        if (session != null) {
            runOnMain {
                runCatching { BackgroundSessionRegistry.withdraw(session) }
                runCatching { session.release() }
            }
        }
    }
}

internal fun resolveSafePlaybackStateAndLoading(snap: MpvSessionSnapshot): Pair<Int, Boolean> {
    val rawPbState = snap.toMedia3PlaybackState()
    val pbState = if (snap.hasMediaItem) {
        rawPbState
    } else if (rawPbState == Player.STATE_ENDED) {
        Player.STATE_ENDED
    } else {
        Player.STATE_IDLE
    }
    val isLoading = if (pbState == Player.STATE_IDLE || pbState == Player.STATE_ENDED) {
        false
    } else {
        snap.isBuffering
    }
    return pbState to isLoading
}
