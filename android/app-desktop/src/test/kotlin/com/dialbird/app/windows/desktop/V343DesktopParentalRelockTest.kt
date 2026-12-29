package com.dialbird.app.windows.desktop

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.windows.desktop.player.LibMpvPlaybackEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behavioral regression suite (VP0-02, D-20): session lock/unlock recognition, minimize relock policy,
 * tray pairing-secret parental/Kids gating, sensitive Win32 clipboard exclusion + TTL expiry,
 * and post-lock external player ToastAction re-verification.
 */
class V343DesktopParentalRelockTest {

    @Test
    fun sessionLockAndUnlockNotificationsAreRecognised() {
        val msg = WindowsSessionLockMonitor.WM_WTSSESSION_CHANGE
        assertTrue(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_LOCK.toLong()))
        assertTrue(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_CONSOLE_DISCONNECT.toLong()))
        assertTrue(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_REMOTE_DISCONNECT.toLong()))
        assertFalse(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_UNLOCK.toLong()))
        assertFalse(WindowsSessionLockMonitor.isSessionLockEvent(msg, 0x5L))
        assertFalse(WindowsSessionLockMonitor.isSessionLockEvent(0x0010, WindowsSessionLockMonitor.WTS_SESSION_LOCK.toLong()))

        assertTrue(WindowsSessionLockMonitor.isSessionUnlockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_UNLOCK.toLong()))
        assertFalse(WindowsSessionLockMonitor.isSessionUnlockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_LOCK.toLong()))
    }

    @Test
    fun monitorStartsAndClosesIdempotently() {
        val monitor = WindowsSessionLockMonitor.start(onSessionLocked = {}, onSessionUnlocked = {})
        monitor?.close()
        monitor?.close()
    }

    @Test
    fun minimizeRelockPolicyRelocksImmediatelyOnPlainMinimizeAndHidesWhenTrayEnabled() {
        var hid = 0
        var relocked = 0
        DesktopMainWindowPolicies.handleWindowIconified(
            trayInstalled = true,
            minimizeToTrayEnabled = false,
            onHideToTray = { hid++ },
            onRelockImmediately = { relocked++ },
        )
        assertEquals(0, hid)
        assertEquals(1, relocked)

        DesktopMainWindowPolicies.handleWindowIconified(
            trayInstalled = true,
            minimizeToTrayEnabled = true,
            onHideToTray = { hid++ },
            onRelockImmediately = { relocked++ },
        )
        assertEquals(1, hid)
        assertEquals(1, relocked)
    }

    @Test
    fun trayPairingSecretIsBlockedWhenParentalLockedOrKidsRestrictedOrDvrDisabled() {
        val unlockedAdult = MainUiState(
            enabledModules = EnabledAppModules(dvrRecordings = true),
            activeProfile = UserProfileEntity(id = "adult", name = "Adult", isKidsProfile = false),
            parent = ParentRules(enabled = true, unlocked = true),
        )
        assertTrue(DesktopMainWindowPolicies.shouldAllowTrayPairingSecret(unlockedAdult))
        assertFalse(DesktopMainWindowPolicies.shouldAllowTrayPairingSecret(unlockedAdult, sessionLocked = true))

        val lockedParental = unlockedAdult.copy(parent = ParentRules(enabled = true, unlocked = false))
        assertFalse("locked parental controls must hide/block tray pairing secret", DesktopMainWindowPolicies.shouldAllowTrayPairingSecret(lockedParental))

        val kidsLocked = unlockedAdult.copy(
            activeProfile = UserProfileEntity(id = "kids", name = "Kids", isKidsProfile = true),
            parent = ParentRules(enabled = false),
            kidsSettingsUnlocked = false,
        )
        assertFalse("Kids profile must hide/block tray pairing secret", DesktopMainWindowPolicies.shouldAllowTrayPairingSecret(kidsLocked))

        val dvrOff = unlockedAdult.copy(enabledModules = EnabledAppModules(dvrRecordings = false))
        assertFalse("disabled DVR module must hide/block tray pairing secret", DesktopMainWindowPolicies.shouldAllowTrayPairingSecret(dvrOff))
    }

    @Test
    fun sensitiveClipboardUsesProtectedBackendAndSchedulesTtlExpiry() {
        val sensitiveWrites = mutableListOf<String>()
        val plainWrites = mutableListOf<String>()
        val clearedLatch = CountDownLatch(1)
        val clearedSeq = AtomicInteger(-1)
        val backend = object : DesktopSensitiveClipboard.Backend {
            override fun copySensitive(text: String): Long {
                sensitiveWrites += text
                return 42L
            }

            override fun clearIfUnchanged(expectedSequence: Long, expectedText: String) {
                clearedSeq.set(expectedSequence.toInt())
                clearedLatch.countDown()
            }

            override fun copyPlain(text: String): Boolean {
                if (text == "denied") return false
                plainWrites += text
                return true
            }
        }
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            assertTrue(
                DesktopSensitiveClipboard.copyWithBackend(
                    text = "lan-dvr-pairing-secret-xyz",
                    sensitive = true,
                    ttlMs = 30L,
                    isHeadless = { false },
                    backend = backend,
                    scheduler = scheduler,
                ),
            )
            assertEquals(listOf("lan-dvr-pairing-secret-xyz"), sensitiveWrites)
            assertTrue(plainWrites.isEmpty())
            assertTrue(!DesktopSensitiveClipboard.copyWithBackend("denied", false,
                isHeadless = { false }, backend = backend, scheduler = scheduler))
            assertTrue("sensitive clipboard TTL must clear secret", clearedLatch.await(2, TimeUnit.SECONDS))
            assertEquals(42, clearedSeq.get())

            assertTrue(
                DesktopSensitiveClipboard.copyWithBackend(
                    text = "plain-diagnostics",
                    sensitive = false,
                    isHeadless = { false },
                    backend = backend,
                    scheduler = scheduler,
                ),
            )
            assertEquals(listOf("plain-diagnostics"), plainWrites)
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun externalPlayerCopyUrlToastActionReChecksParentalLockBeforeCopying() {
        val tempDir = Files.createTempDirectory("dialbird-toast-recheck-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val engine = LibMpvPlaybackEngine(paths = paths)
        val prefs = InMemoryPreferencesStore()
        val bridge = WindowsPlatformUiBridge(
            localeHost = WindowsLocaleHost(prefs) {},
            playbackEngine = engine,
            initialDirProvider = { paths.recordingsDir },
            prefs = prefs,
        )
        try {
            val allowed = AtomicBoolean(true)
            val copied = mutableListOf<Pair<String, Boolean>>()
            val toasts = mutableListOf<String>()
            val action = bridge.createExternalCopyUrlAction(
                label = "Copy URL",
                streamUrl = "https://user:pass@stream.example.invalid/live.m3u8",
                copiedMessage = "Copied",
                parentalRequiredMessage = "Parental PIN required",
                canHandOff = { allowed.get() },
                copyFn = { _, text, sensitive ->
                    copied += text to sensitive
                    true
                },
                showToastFn = { toasts += it },
            )

            // Parental lock engages AFTER the toast was constructed.
            allowed.set(false)
            action.onAction()
            assertTrue("credentialed URL must NOT be copied after parental lock engages", copied.isEmpty())
            assertEquals(listOf("Parental PIN required"), toasts)

            // Once unlocked again, copy succeeds with sensitive = true.
            allowed.set(true)
            action.onAction()
            assertEquals(1, copied.size)
            assertTrue("stream URL copy must mark sensitive = true", copied[0].second)
            assertEquals(listOf("Parental PIN required", "Copied"), toasts)
        } finally {
            bridge.close()
            engine.releaseAll()
            tempDir.deleteRecursively()
        }
    }
}
