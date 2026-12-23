package com.dialbird.app.vm

import com.dialbird.app.player.api.SlotPlaybackStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Calls [onSustained] once after [intervalMs] of uninterrupted playback. A rebuffer need not emit another first
 * frame, so buffering restarts the interval at the next READY. [currentStatus] is null once the preparation this
 * was armed for has been replaced, and BUFFERING while playback is paused.
 */
internal class SustainedPlay(
    private val scope: CoroutineScope,
    private val intervalMs: Long,
    val generation: Long,
    private val currentStatus: () -> SlotPlaybackStatus?,
    private val onSustained: () -> Unit,
) {
    private var timer: Job? = null
    private var finished = false

    fun onStatus(status: SlotPlaybackStatus) {
        if (finished) return
        val current = currentStatus()
        when {
            current == null || (status != SlotPlaybackStatus.READY && status != SlotPlaybackStatus.BUFFERING) -> cancel()
            status == SlotPlaybackStatus.BUFFERING || current == SlotPlaybackStatus.BUFFERING -> timer?.cancel()
            timer?.isActive != true -> timer = scope.launch {
                delay(intervalMs)
                val now = currentStatus()
                if (now == SlotPlaybackStatus.BUFFERING) return@launch
                finished = true
                if (now == SlotPlaybackStatus.READY) onSustained()
            }
        }
    }

    fun cancel() {
        finished = true
        timer?.cancel()
    }
}
