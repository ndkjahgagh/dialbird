package com.dialbird.app.player

import android.media.MediaCodecInfo
import androidx.media3.common.MimeTypes

/**
 * One budget per player pool, shared across the tile playback threads. A reservation counts
 * immediately, before MediaCodec creation completes. A renderer owns its own token so delayed
 * teardown of one player cannot release a replacement player's reservation for the same tile.
 */
internal class MultiViewAvcBudget {
    enum class Order { HARDWARE, SOFTWARE_FIRST, HARDWARE_FIRST }
    enum class Load { SMALL, MEDIUM, HEAVY }

    private val software = mutableMapOf<Any, Load>()

    @Synchronized
    fun select(owner: Any, tileCount: Int, focused: Boolean, load: Load, retry: Boolean = false): Order {
        software.remove(owner)
        val order = when {
            !retry && (focused || tileCount != 4) -> Order.HARDWARE
            load == Load.SMALL && software.values.singleOrNull() == Load.SMALL -> Order.SOFTWARE_FIRST
            software.isNotEmpty() -> Order.HARDWARE
            // The first eligible background tile reserves a fallback even if the focused
            // tile opens last. Successful hardware initialization returns it to the pool.
            load == Load.HEAVY && !retry -> Order.HARDWARE_FIRST
            else -> Order.SOFTWARE_FIRST
        }
        if (order != Order.HARDWARE) software[owner] = load
        return order
    }

    @Synchronized
    fun initialized(owner: Any, softwareLoad: Load?) {
        if (softwareLoad == null) software.remove(owner) else software[owner] = softwareLoad
    }

    @Synchronized
    fun release(owner: Any) {
        software.remove(owner)
    }

    companion object {
        fun eligible(
            grid: Boolean, constrained: Boolean, secure: Boolean, mime: String?,
            width: Int, height: Int, firstDecoder: String?,
        ): Boolean =
            grid && constrained && !secure && firstDecoder == "c2.mtk.avc.decoder" &&
                mime == MimeTypes.VIDEO_H264 && width in 1..1280 && height in 1..720

        fun load(width: Int, height: Int, frameRate: Float, avcLevel: () -> Int?): Load {
            if (width !in 1..1280 || height !in 1..720 || frameRate > 30f) return Load.HEAVY
            // At most two SD streams, each no larger than half a 720p picture.
            if (width * height <= 1280 * 720 / 2) return Load.SMALL
            if (frameRate > 0f) return Load.MEDIUM
            // Only at full 720p does Level 3.1 reliably bound the rate to 30 fps.
            if (width == 1280 && height == 720 &&
                (avcLevel() ?: 0) in 1..MediaCodecInfo.CodecProfileLevel.AVCLevel31
            ) return Load.MEDIUM
            return Load.HEAVY
        }
    }
}
