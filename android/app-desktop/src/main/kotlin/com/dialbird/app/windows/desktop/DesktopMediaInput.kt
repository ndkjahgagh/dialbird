package com.dialbird.app.windows.desktop

import com.dialbird.app.MainUiState

/**
 * The Windows hook, tray and system player can post a command from a native thread. Recheck
 * the destination on the UI thread so queued work cannot cross a lock, profile or channel change.
 */
internal class DesktopMediaInput(
    private val currentState: () -> MainUiState,
    private val canReachPlayer: () -> Boolean,
    private val enqueue: (() -> Unit) -> Unit,
) {
    @Volatile private var session: Any? = Any()
    @Volatile private var windowVisibleMirror: Boolean = true
    @Volatile private var windowMinimizedMirror: Boolean = false

    fun lock() { session = null }
    fun unlock() { session = Any() }

    /**
     * Mirrors Compose window visibility/minimized state into volatile fields so native hook / SMTC /
     * MPRIS callbacks can evaluate [isWindowVisibleAndUnminimized] off-EDT without reading Compose snapshots.
     */
    fun updateWindowVisibility(visible: Boolean, minimized: Boolean) {
        windowVisibleMirror = visible
        windowMinimizedMirror = minimized
    }

    val isWindowVisibleAndUnminimized: Boolean
        get() = windowVisibleMirror && !windowMinimizedMirror

    fun acceptsInput(state: MainUiState): Boolean =
        session != null && !state.showProfilePicker &&
            !state.isProfileSelectionRequired && !state.isProfilePickerVisible

    /** MPRIS Raise may restore an idle window. It never starts playback. */
    fun submitRaise(action: () -> Unit): Boolean = submitForSession(::acceptsInput, action)

    fun submit(fromTray: Boolean = false, action: () -> Unit): Boolean =
        submitForSession({ eligible(it, fromTray) }, action)

    private fun submitForSession(allowed: (MainUiState) -> Boolean, action: () -> Unit): Boolean {
        val owner = session ?: return false
        val before = currentState()
        if (!allowed(before)) return false
        enqueue {
            val now = currentState()
            if (owner === session && allowed(now) &&
                now.activeProfile.id == before.activeProfile.id &&
                now.singlePlayer.activeChannelId == before.singlePlayer.activeChannelId
            ) {
                action()
            }
        }
        return true
    }

    private fun eligible(state: MainUiState, fromTray: Boolean): Boolean =
        acceptsInput(state) && state.singlePlayer.isSinglePlayerOpen && !state.cast.isConnected &&
            (fromTray || canReachPlayer())
}
