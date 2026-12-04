package com.dialbird.app.vm.core

import com.dialbird.app.MainUiState

/**
 * Narrow read/update access to the single [MainUiState] flow owned by DialbirdStore.
 * Controllers write only their own sub-fields through [update].
 */
interface UiStateAccess {
    val value: MainUiState
    fun update(transform: (MainUiState) -> MainUiState)
}
