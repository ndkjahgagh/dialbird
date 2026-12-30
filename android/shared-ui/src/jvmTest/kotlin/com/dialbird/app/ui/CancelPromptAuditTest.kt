package com.dialbird.app.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.theme.*
import com.dialbird.app.ui.recording.RecordingsScreen
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalTestApi::class)
class CancelPromptAuditTest {
    @org.junit.Test fun promptTracksStatusChanges() {
        val channel = ChannelEntity("ch","src-ui","https://example.invalid/one",title="News",bucket="Local")
        withTestDialbirdStore(listOf(channel),isTvDevice=false,initialSection=NavSection.RECORDINGS,startForeground=true) { store,_ ->
            val now=System.currentTimeMillis()
            val booking=Recording(id="sched001",channelId="ch",sourceId="src-ui",channelTitle="News",
                groupKey="group",feedKey="feed",title="Weather",startMs=now+10_000,endMs=now+70_000,status=Recording.SCHEDULED)
            val item=mutableStateOf(booking)
            val prompt="Cancel scheduled recording?"
            runDesktopComposeUiTest(width=1280,height=900) {
                setContent {
                    val bridge = remember {object:PlatformUiBridge {}}
                    CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides bridge) {
                        DialbirdAppTheme(palette=CinemaGlassDarkPalette,locale=Locale.ENGLISH) {
                            RecordingsScreen(store.uiState.value.copy(recordings=listOf(item.value)),store,TimeZone.getDefault())
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Cancel schedule").performClick()
                waitForIdle()
                onNodeWithText(prompt).assertExists()
                runOnIdle {item.value=booking.copy(status=Recording.ACTIVE)}
                waitForIdle()
                runOnIdle {item.value=booking.copy(status=Recording.COMPLETE)}
                waitForIdle()
                mainClock.advanceTimeBy(1000L)
                waitForIdle()
                onNodeWithText(prompt).assertDoesNotExist()
            }
        }
    }
}
