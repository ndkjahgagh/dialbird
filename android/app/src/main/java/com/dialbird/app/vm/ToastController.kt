package com.dialbird.app.vm

import com.dialbird.app.ToastAction
import com.dialbird.app.ToastState
import com.dialbird.app.vm.core.DomainController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private val _state = MutableStateFlow<ToastState?>(null)
    val state: StateFlow<ToastState?> = _state.asStateFlow()

    private var toastJob: Job? = null
    private var toastSeq: Long = 0L
    private var toastDismissPaused: Boolean = false

    fun setToastDismissPaused(paused: Boolean) {
        scope.launch(mainImmediate) {
            toastDismissPaused = paused
            val activeToast = _state.value
            if (!paused && activeToast != null) {
                val seq = toastSeq
                val durationMs = if (activeToast.action != null) 4_000L else 2_500L
                toastJob?.cancel()
                toastJob = scope.launch(mainImmediate) {
                    delay(durationMs)
                    if (!toastDismissPaused && toastSeq == seq) {
                        _state.value = null
                    }
                }
            }
        }
    }

    fun showToast(msg: String, action: ToastAction? = null) {
        scope.launch(mainImmediate) {
            toastJob?.cancel()
            toastDismissPaused = false
            val seq = ++toastSeq
            _state.value = ToastState(msg, action)
            val durationMs = if (action != null) 6_000L else 3_200L
            toastJob = scope.launch(mainImmediate) {
                delay(durationMs)
                if (!toastDismissPaused && toastSeq == seq) {
                    _state.value = null
                }
            }
        }
    }

    fun invokeToastAction() {
        scope.launch(mainImmediate) {
            val act = _state.value?.action ?: return@launch
            toastJob?.cancel()
            toastDismissPaused = false
            toastSeq++
            _state.value = null
            act.onAction()
        }
    }

    fun dismissToast() {
        scope.launch(mainImmediate) {
            toastJob?.cancel()
            toastDismissPaused = false
            toastSeq++
            _state.value = null
        }
    }
}
