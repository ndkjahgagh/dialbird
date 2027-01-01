package com.dialbird.app.vm.core

import com.dialbird.app.MainUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal class TestUiStateAccess(
    val flow: MutableStateFlow<MainUiState> = MutableStateFlow(MainUiState()),
) : UiStateAccess {
    constructor(initial: MainUiState) : this(MutableStateFlow(initial))

    override val value: MainUiState get() = flow.value
    override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
}
