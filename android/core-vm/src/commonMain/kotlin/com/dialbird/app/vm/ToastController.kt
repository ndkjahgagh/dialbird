package com.dialbird.app.vm

import com.dialbird.app.ToastAction
import com.dialbird.app.ToastState
import com.dialbird.app.vm.core.DomainController
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Transient toast queue: show + auto-dismiss timing, pause-on-focus and the action callback.
 * Moved verbatim from MainViewModel; [mainImmediate] defaults to the dispatcher it hard-coded.
 */
class ToastController(
    parent: CoroutineScope,
    private val mainImmediate: CoroutineDispatcher = Dispatchers.Main.immediate,
) : DomainController(parent) {
    private val lock = SynchronizedObject()
    private val _state = MutableStateFlow<ToastState?>(null)
    val state: StateFlow<ToastState?> = _state.asStateFlow()

    private var toastJob: Job? = null
    private var toastSeq: Long = 0L
    private var toastDismissPaused: Boolean = false

    fun setToastDismissPaused(paused: Boolean) {
        synchronized(lock) {
            if (toastDismissPaused == paused) return
            toastDismissPaused = paused
            val activeToast = _state.value
            if (!paused && activeToast != null) {
                val seq = toastSeq
                val durationMs = if (activeToast.action != null) 4_000L else 2_500L
                toastJob?.cancel()
                toastJob = scope.launch(mainImmediate) {
                    delay(durationMs)
                    synchronized(lock) {
                        if (!toastDismissPaused && toastSeq == seq) {
                            _state.value = null
                        }
                    }
                }
            }
        }
    }

    fun showToast(msg: String, action: ToastAction? = null) {
        val (seq, durationMs) = synchronized(lock) {
            toastJob?.cancel()
            toastDismissPaused = false
            val nextSeq = ++toastSeq
            _state.value = ToastState(msg, action)
            nextSeq to if (action != null) 6_000L else 3_200L
        }
        val timerJob = scope.launch(mainImmediate) {
            delay(durationMs)
            synchronized(lock) {
                if (!toastDismissPaused && toastSeq == seq) {
                    _state.value = null
                }
            }
        }
        synchronized(lock) {
            if (toastSeq == seq) {
                toastJob = timerJob
            } else {
                timerJob.cancel()
            }
        }
    }

    fun invokeToastAction() {
        val act = synchronized(lock) {
            val current = _state.value?.action ?: return
            toastJob?.cancel()
            toastJob = null
            toastDismissPaused = false
            toastSeq++
            _state.value = null
            current
        }
        scope.launch(mainImmediate) {
            act.onAction()
        }
    }

    fun dismissToast() {
        synchronized(lock) {
            toastJob?.cancel()
            toastJob = null
            toastDismissPaused = false
            toastSeq++
            _state.value = null
        }
    }

    override fun onCleared() {
        super.onCleared()
        synchronized(lock) {
            toastJob?.cancel()
            toastJob = null
            toastDismissPaused = false
            toastSeq++
            _state.value = null
        }
        scope.cancel()
    }
}
