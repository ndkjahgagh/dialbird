package com.dialbird.app.store

import com.dialbird.app.MainUiState
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Owns the canonical [MainUiState] flow. */
internal class UiStateHolder(initial: MainUiState) {
    private val updateLock = SynchronizedObject()
    val raw = MutableStateFlow(initial)
    val uiState: StateFlow<MainUiState> = raw.asStateFlow()

    var value: MainUiState
        get() = raw.value
        set(next) {
            synchronized(updateLock) {
                val prev = raw.value
                if (prev == next) return
                next.inheritCatalogCaches(prev)
                raw.value = next
            }
        }

    fun update(transform: (MainUiState) -> MainUiState) {
        updateAndGet(transform)
    }

    fun updateAndGet(transform: (MainUiState) -> MainUiState): MainUiState =
        synchronized(updateLock) { applyLocked(transform) }

    // [raw] can be written without the lock, so publish with compare-and-set: a plain write would discard
    // a raw write made while [transform] was running.
    private fun applyLocked(transform: (MainUiState) -> MainUiState): MainUiState {
        while (true) {
            val prev = raw.value
            val next = transform(prev)
            if (prev === next || prev == next) return prev
            next.inheritCatalogCaches(prev)
            if (raw.compareAndSet(prev, next)) return next
        }
    }
}
