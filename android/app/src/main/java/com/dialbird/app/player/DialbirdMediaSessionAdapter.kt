package com.dialbird.app.player

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.dialbird.app.R
import com.dialbird.app.i18n.AppLocaleContext
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Extracted Media3 `MediaSession` player wrapper and callback for `IptvPlayerPool` slots (`PL-P3-1`).
 */
@OptIn(UnstableApi::class)
internal object DialbirdMediaSessionAdapter {

    fun createSlotMediaSession(
        context: Context,
        player: ExoPlayer,
        slotIndex: Int,
        mainHandler: Handler,
        isCurrentSessionPlayer: (Player) -> Boolean,
        externalPlaybackCommandProvider: () -> ((Int, Boolean) -> Unit)?,
        externalStopCommandProvider: () -> ((Int) -> Unit)?,
    ): MediaSession? = runCatching {
        val sessionPlayer = DialbirdSessionPlayer(
            player = player,
            slotIndex = slotIndex,
            mainHandler = mainHandler,
            isCurrentSessionPlayer = isCurrentSessionPlayer,
            externalPlaybackCommandProvider = externalPlaybackCommandProvider,
            externalStopCommandProvider = externalStopCommandProvider,
        )
        MediaSession.Builder(context, sessionPlayer)
            .setId("dialbird_slot_${slotIndex}_${System.nanoTime()}")
            .setSessionActivity(MediaPlaybackService.openPlayerPendingIntent(context))
            .setCallback(
                DialbirdSessionCallback(
                    context = context,
                    slotIndex = slotIndex,
                    externalStopCommandProvider = externalStopCommandProvider,
                ),
            )
            .build()
    }.getOrNull()

    /**
     * Player exposed through the slot's MediaSession. Transport commands from system media controls,
     * the lockscreen, Bluetooth keys or the background notification are routed through the ViewModel
     * (so parental, Cast and stream-recovery rules apply) instead of driving ExoPlayer directly.
     * Display metadata (channel / programme) is overlaid here because live MediaItems carry none.
     */
    internal class DialbirdSessionPlayer(
        player: ExoPlayer,
        private val slotIndex: Int,
        private val mainHandler: Handler,
        private val isCurrentSessionPlayer: (Player) -> Boolean,
        private val externalPlaybackCommandProvider: () -> ((Int, Boolean) -> Unit)?,
        private val externalStopCommandProvider: () -> ((Int) -> Unit)?,
    ) : ForwardingPlayer(player), BackgroundSessionRegistry.DisplayMetadataSink {
        private val sessionListeners = CopyOnWriteArrayList<Player.Listener>()
        @Volatile private var displayTitle: String = ""
        @Volatile private var displaySubtitle: String = ""

        init {
            // Underlying metadata updates (ID3/ICY/MediaItem) would otherwise overwrite the overlay in
            // the session; re-assert it right after the session has processed the underlying event.
            player.addListener(object : Player.Listener {
                override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                    if (displayTitle.isNotBlank() || displaySubtitle.isNotBlank()) {
                        mainHandler.post { dispatchDisplayMetadata() }
                    }
                }
            })
        }

        override fun addListener(listener: Player.Listener) {
            sessionListeners.addIfAbsent(listener)
            super.addListener(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            sessionListeners.remove(listener)
            super.removeListener(listener)
        }

        override fun getMediaMetadata(): MediaMetadata {
            val base = super.getMediaMetadata()
            val title = displayTitle
            val subtitle = displaySubtitle
            if (title.isBlank() && subtitle.isBlank()) return base
            return base.buildUpon()
                .apply {
                    if (title.isNotBlank()) {
                        setTitle(title)
                        setDisplayTitle(title)
                    }
                    if (subtitle.isNotBlank()) {
                        setSubtitle(subtitle)
                        setArtist(subtitle)
                    }
                }
                .build()
        }

        override fun setDisplayMetadata(title: String, subtitle: String) {
            if (title == displayTitle && subtitle == displaySubtitle) return
            displayTitle = title
            displaySubtitle = subtitle
            if (Looper.myLooper() == Looper.getMainLooper()) {
                dispatchDisplayMetadata()
            } else {
                mainHandler.post { dispatchDisplayMetadata() }
            }
        }

        private fun dispatchDisplayMetadata() {
            if (!isCurrentSessionPlayer(this)) return
            val metadata = getMediaMetadata()
            val events = Player.Events(FlagSet.Builder().add(Player.EVENT_MEDIA_METADATA_CHANGED).build())
            for (listener in sessionListeners) {
                runCatching {
                    listener.onMediaMetadataChanged(metadata)
                    listener.onEvents(this, events)
                }
            }
        }

        override fun play() {
            val cb = externalPlaybackCommandProvider()
            if (cb != null) cb.invoke(slotIndex, true) else super.play()
        }

        override fun pause() {
            val cb = externalPlaybackCommandProvider()
            if (cb != null) cb.invoke(slotIndex, false) else super.pause()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            val cb = externalPlaybackCommandProvider()
            if (cb != null) cb.invoke(slotIndex, playWhenReady) else super.setPlayWhenReady(playWhenReady)
        }

        override fun stop() {
            val cb = externalStopCommandProvider()
            if (cb != null) cb.invoke(slotIndex) else super.stop()
        }
    }

    /**
     * Session callback: live IPTV has no playlist, so previous/next are not offered to controllers
     * (they would only seek inside the live window), and a Stop button is published for the media
     * notification / system controls.
     */
    internal class DialbirdSessionCallback(
        private val context: Context,
        private val slotIndex: Int,
        private val externalStopCommandProvider: () -> ((Int) -> Unit)?,
    ) : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val stopButton = CommandButton.Builder(CommandButton.ICON_STOP)
                .setDisplayName(AppLocaleContext.wrap(context).getString(R.string.common_stop))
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
                val cb = externalStopCommandProvider()
                if (cb != null) cb.invoke(slotIndex) else session.player.stop()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }
    }
}
