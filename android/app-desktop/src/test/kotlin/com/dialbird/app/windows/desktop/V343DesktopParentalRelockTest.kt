package com.dialbird.app.windows.desktop

import com.sun.jna.Platform
import java.io.File
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** D-20: desktop minimize and Windows session lock re-lock Parental Controls and Kids settings. */
class V343DesktopParentalRelockTest {

    private val desktopMain: String by lazy {
        listOf(
            File("src/main/kotlin/com/dialbird/app/windows/desktop/DesktopMain.kt"),
            File("app-desktop/src/main/kotlin/com/dialbird/app/windows/desktop/DesktopMain.kt"),
        ).first { it.isFile }.readText()
    }

    @Test
    fun sessionLockNotificationsAreRecognised() {
        val msg = WindowsSessionLockMonitor.WM_WTSSESSION_CHANGE
        assertTrue(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_LOCK.toLong()))
        assertTrue(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_CONSOLE_DISCONNECT.toLong()))
        assertTrue(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_REMOTE_DISCONNECT.toLong()))
        // WTS_SESSION_UNLOCK (0x8) and WTS_SESSION_LOGON (0x5) never re-lock; other messages are ignored.
        assertFalse(WindowsSessionLockMonitor.isSessionLockEvent(msg, 0x8L))
        assertFalse(WindowsSessionLockMonitor.isSessionLockEvent(msg, 0x5L))
        assertFalse(WindowsSessionLockMonitor.isSessionLockEvent(0x0010, WindowsSessionLockMonitor.WTS_SESSION_LOCK.toLong()))
    }

    @Test
    fun monitorStartsAndClosesCleanlyOnWindowsAndIsInertElsewhere() {
        val monitor = WindowsSessionLockMonitor.start { }
        if (!Platform.isWindows()) {
            assertNull(monitor)
            return
        }
        monitor?.close()
        monitor?.close()
    }

    @Test
    fun minimizeAndSessionLockAreWiredToTheStoreRelock() {
        val iconify = desktopMain.substringAfter("val stateListener = WindowStateListener").substringBefore("addWindowStateListener")
        assertTrue("a plain minimize must re-lock", "store.relockOnHostDeactivated()" in iconify)
        assertTrue("isMinimizeToTrayEnabled" in iconify)
        assertTrue("WindowsSessionLockMonitor.start" in desktopMain)
        assertTrue(Regex("""WindowsSessionLockMonitor\.start \{\s*SwingUtilities\.invokeLater \{ store\.relockOnHostDeactivated\(\) \}""").containsMatchIn(desktopMain))
    }
}
