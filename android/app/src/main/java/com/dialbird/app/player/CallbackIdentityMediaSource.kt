package com.dialbird.app.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Makes the period returned to a parent source the sender of its callbacks.
 *
 * Media3's merging source tracks unprepared children by identity. The HDR adapter
 * delegates prepare directly, so the inner period reports itself and the merge can
 * wait forever when sidecar subtitles are present. Keep the adapter's sample-stream
 * transformations and give the original source its own period back at release.
 */
@UnstableApi
internal class CallbackIdentityMediaSource(source: MediaSource) : WrappingMediaSource(source) {
    override fun createPeriod(
        id: MediaSource.MediaPeriodId,
        allocator: Allocator,
        startPositionUs: Long,
    ): MediaPeriod = CallbackIdentityPeriod(super.createPeriod(id, allocator, startPositionUs))

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        super.releasePeriod((mediaPeriod as CallbackIdentityPeriod).delegate)
    }
}

@UnstableApi
internal class CallbackIdentityPeriod(
    internal val delegate: MediaPeriod,
) : MediaPeriod by delegate {
    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        delegate.prepare(
            object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) {
                    callback.onPrepared(this@CallbackIdentityPeriod)
                }

                override fun onContinueLoadingRequested(source: MediaPeriod) {
                    callback.onContinueLoadingRequested(this@CallbackIdentityPeriod)
                }
            },
            positionUs,
        )
    }
}
