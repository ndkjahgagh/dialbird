package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.event.WindowEvent

@OptIn(ExperimentalTestApi::class)
class PrimaryWindowLifecycleTest {
    @Test fun secondaryWindowEventsDoNotPauseTheAppAndDisposalDetachesThePrimaryListener() {
        assumeFalse("AWT requires a display to construct real application windows", GraphicsEnvironment.isHeadless())
        runComposeUiTest {
            val primary = Frame()
            val secondary = Frame()
            val observing = mutableStateOf(true)
            val events = mutableListOf<String>()
            fun send(frame: Frame, type: Int) = frame.dispatchEvent(WindowEvent(frame, type))
            try {
                runOnUiThread {
                    // This case exercises a mounted, visible window. Keep it offscreen and non-focusable.
                    primary.isAutoRequestFocus = false
                    primary.focusableWindowState = false
                    primary.isUndecorated = true
                    primary.setBounds(-10_000, -10_000, 1, 1)
                    primary.isVisible = true
                }
                setContent {
                    if (observing.value) {
                        CompositionLocalProvider(LocalDesktopPrimaryWindow provides primary) {
                            PlatformLifecycleObserver(
                                onResume = { events.add("resume") },
                                onStop = { events.add("stop") },
                            )
                        }
                    }
                }
                runOnIdle {
                    assertEquals(listOf("resume"), events)
                    send(secondary, WindowEvent.WINDOW_ICONIFIED)
                    send(secondary, WindowEvent.WINDOW_CLOSING)
                    send(secondary, WindowEvent.WINDOW_DEICONIFIED)
                    assertEquals(listOf("resume"), events)

                    send(primary, WindowEvent.WINDOW_ICONIFIED)
                    send(primary, WindowEvent.WINDOW_DEICONIFIED)
                    send(primary, WindowEvent.WINDOW_CLOSING)
                    assertEquals(listOf("resume", "stop", "resume", "stop"), events)
                    observing.value = false
                }
                runOnIdle {
                    val afterDisposal = listOf("resume", "stop", "resume", "stop")
                    assertEquals(afterDisposal, events)
                    send(primary, WindowEvent.WINDOW_DEICONIFIED)
                    assertEquals(afterDisposal, events)
                }
            } finally {
                runOnIdle {
                    primary.dispose()
                    secondary.dispose()
                }
            }
        }
    }
}
