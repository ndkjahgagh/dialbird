package com.dialbird.app.windows.desktop

import com.sun.jna.Platform
import java.awt.EventQueue
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class DesktopPromotionWindowTest {
    @Test
    fun trayHiddenWindowIsShowingBeforeThePromotedTileIsRemoved() = withMainWindow { frame ->
        onEdt {
            frame.isVisible = false
            val previousFocusRequests = frame.requests.get()
            DesktopSingleInstanceCoordinator.raiseAwtWindow(frame)
            // The promotion handler can now remove the last detached view.
            assertTrue("The promotion callback still sees a hidden host", frame.isShowing)
            assertTrue("Keyboard focus must follow the video", frame.requests.get() > previousFocusRequests)
        }
    }

    @Test
    fun minimizedWindowIsRestoredDuringPromotion() = checkMinimizedPromotion(Frame.NORMAL)

    @Test
    fun minimizedMaximizedWindowPreservesItsPlacementDuringPromotion() =
        checkMinimizedPromotion(Frame.MAXIMIZED_BOTH)

    private fun checkMinimizedPromotion(placement: Int) = withMainWindow { frame ->
        val toolkit = Toolkit.getDefaultToolkit()
        assumeTrue(toolkit.isFrameStateSupported(Frame.ICONIFIED))
        if (placement != Frame.NORMAL) assumeTrue(toolkit.isFrameStateSupported(placement))
        onEdt { frame.extendedState = placement }
        awaitState(frame, placement)
        onEdt { frame.extendedState = placement or Frame.ICONIFIED }
        awaitState(frame, placement or Frame.ICONIFIED)
        onEdt {
            DesktopSingleInstanceCoordinator.raiseAwtWindow(frame)
            assertEquals("Promotion cannot wait for another EDT turn", placement, frame.extendedState)
            assertTrue(frame.isShowing)
        }
        awaitState(frame, placement)
    }

    @Test
    fun nonEdtRaiseReturnsWithoutWaitingForTheUiAndRunsThereOnce() = withMainWindow { frame ->
        val worker = Executors.newSingleThreadExecutor()
        try {
            val previousFocusRequests = onEdt {
                frame.isVisible = false
                val before = frame.requests.get()
                worker.submit { DesktopSingleInstanceCoordinator.raiseAwtWindow(frame) }.get(2, TimeUnit.SECONDS)
                assertFalse(frame.isVisible)
                before
            }
            onEdt {
                assertTrue(frame.isShowing)
                assertEquals(previousFocusRequests + 1, frame.requests.get())
            }
        } finally {
            worker.shutdown()
        }
    }

    private class MainFrame : Frame("Dialbird promotion test") {
        val requests = AtomicInteger()

        override fun requestFocus() {
            check(EventQueue.isDispatchThread())
            requests.incrementAndGet()
            super.requestFocus()
        }
    }

    private fun withMainWindow(block: (MainFrame) -> Unit) {
        // Headless runners and macOS AppKit cannot synchronously round-trip ICONIFIED/MAXIMIZED_BOTH Frame states
        // on the EDT without stalling AppKit/WindowServer; real AWT Frame promotion is covered on Windows/X11.
        assumeTrue(!GraphicsEnvironment.isHeadless() && !Platform.isMac())
        val frame = onEdt { MainFrame() }
        try {
            onEdt {
                frame.setSize(360, 210)
                frame.setLocationRelativeTo(null)
                frame.isVisible = true
            }
            block(frame)
        } finally {
            onEdt { frame.dispose() }
        }
    }

    private fun awaitState(frame: Frame, state: Int) = runBlocking {
        withTimeout(3_000L) {
            while (onEdt { frame.extendedState } != state) delay(20)
        }
    }

    private fun <T> onEdt(block: () -> T): T {
        if (EventQueue.isDispatchThread()) return block()
        val task = FutureTask { block() }
        EventQueue.invokeLater(task)
        return task.get(5, TimeUnit.SECONDS)
    }
}
