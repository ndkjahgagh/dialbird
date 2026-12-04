package com.dialbird.app.ui.onboarding

import androidx.compose.runtime.Composable
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.ui.ProvideAndroidPlatformUi

@Composable
fun OnboardingScreen(
    state: MainUiState,
    viewModel: MainViewModel,
) {
    ProvideAndroidPlatformUi(viewModel = viewModel) {
        OnboardingScreen(state = state, viewModel = viewModel.store)
    }
}
