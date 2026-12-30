package com.dialbird.app.windows.desktop
import com.dialbird.app.MainUiState
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import org.junit.Assert.*
import org.junit.Test

class RadioWakeAuditTest {
    @Test fun checkVisibleRadioWake() {
        val state = MainUiState(singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true,isPaused = false, activeChannelId = "radio"))
        val radio = mapOf(0 to PlayerSlotState(slotId=0, status=SlotPlaybackStatus.READY,playWhenReady=true,isPlaying=true,isRadio=true,isLive=true,channelId="radio",firstFrameRendered=false))
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSystemSleep(state, radio))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(state, radio, windowVisible=false))
        assertTrue("Current implementation holds display awake on radio",DesktopPowerInhibitor.shouldInhibitDesktopSleep(state,radio,windowVisible=true))
    }
}
