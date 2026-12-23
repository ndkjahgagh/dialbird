package com.dialbird.app.player

import com.dialbird.app.recording.StreamCapacity

/** What decides whether the decoders of the outgoing channel may serve the next one. */
internal data class ZapDecoderConditions(
    val isNewChannel: Boolean,
    val wasLive: Boolean,
    val isLive: Boolean,
    val isMultiView: Boolean = false,
    val tunneling: Boolean = false,
    val backgroundAudioOnly: Boolean = false,
    val hdr: Boolean = false,
    val drm: Boolean = false,
    val playbackFailed: Boolean = false,
    /** The decoder stalled, needed a retry or had to step down in resolution on the outgoing channel. */
    val decoderTrouble: Boolean = false,
    val memoryPressure: Boolean = false,
    /** The outgoing channel has a prepared stream (buffering or ready). */
    val playing: Boolean,
    val renderedFrame: Boolean,
)

/**
 * Keeps the decoders of one single-view slot between two live channels.
 *
 * `ExoPlayer.stop()` always closes the old stream, but outside foreground mode it also releases
 * the decoders. This holds foreground mode from the zap until the next channel shows a frame, fails
 * or is stopped, so every other stop and error still releases them. Main thread only, except [active].
 */
internal class ZapDecoderRetention(private val setForegroundMode: (Boolean) -> Unit) {
    @Volatile
    var active = false
        private set

    /** True while decoders are being released, which can report a player timeout synchronously. */
    var releasing = false
        private set

    private var zapsWithoutFrame = 0

    fun canRetain(c: ZapDecoderConditions): Boolean {
        if (!c.isNewChannel || !c.wasLive || !c.isLive) return false
        if (c.isMultiView || c.tunneling || c.backgroundAudioOnly || c.hdr || c.drm) return false
        if (c.playbackFailed || c.decoderTrouble || c.memoryPressure) return false
        if (c.playing && c.renderedFrame) return true
        // Fast surfing leaves channels before their first frame. A wedged decoder looks the same,
        // so only a few such zaps may pass before a fresh decoder is required.
        return active && zapsWithoutFrame < MAX_ZAPS_WITHOUT_FRAME
    }

    /** Call immediately before `player.stop()`. */
    fun begin(renderedFrame: Boolean) {
        zapsWithoutFrame = if (renderedFrame) 0 else zapsWithoutFrame + 1
        if (active) return
        active = true
        setForegroundMode(true)
    }

    /** Restores normal release behaviour. Decoders that are idle at this point are released now. */
    fun end() {
        if (!active) return
        active = false
        zapsWithoutFrame = 0
        releasing = true
        try {
            setForegroundMode(false)
        } finally {
            releasing = false
        }
    }

    internal companion object {
        const val MAX_ZAPS_WITHOUT_FRAME = 4

        /** Leaving foreground mode waits for the playback thread, which may be releasing a slow vendor codec. */
        const val RELEASE_TIMEOUT_MS = 2_000L

        /**
         * Some codec settings are fixed at configuration. A kept decoder must be replaced when the
         * next stream needs different ones, even if the formats are otherwise compatible.
         *
         * Some decoders also keep the old picture size and draw a smaller channel into one corner of the
         * last frame, so a new channel only takes over a decoder that already runs at its size.
         */
        fun needsFreshConfiguration(
            configuredLowLatency: Boolean,
            wantsLowLatency: Boolean,
            configuredUhdRate: Boolean,
            wantsUhdRate: Boolean,
            newChannel: Boolean,
            sameSize: Boolean,
        ): Boolean = configuredLowLatency != wantsLowLatency || (wantsUhdRate && !configuredUhdRate) ||
            (newChannel && !sameSize)
    }
}

/**
 * The next channel cannot start. Frees its lease and the decoders kept for it before [report] runs, because a
 * listener may tune again from there.
 */
internal fun ZapDecoderRetention.abandonTune(
    owner: Any,
    capacity: StreamCapacity = StreamCapacity.device,
    report: () -> Unit,
) {
    capacity.release(owner)
    end()
    report()
}
