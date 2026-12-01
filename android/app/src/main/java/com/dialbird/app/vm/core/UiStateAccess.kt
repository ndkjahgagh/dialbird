package com.dialbird.app.vm.core

import com.dialbird.app.MainUiState

/**
 * Narrow read/update access to the single [MainUiState] flow owned by MainViewModel.
 * Controllers write only their own sub-fields through [update]; the UI keeps reading
 * `viewModel.uiState`, so it is unaffected by the controller split.
 */
interface UiStateAccess {
    val value: MainUiState
    fun update(transform: (MainUiState) -> MainUiState)
}
