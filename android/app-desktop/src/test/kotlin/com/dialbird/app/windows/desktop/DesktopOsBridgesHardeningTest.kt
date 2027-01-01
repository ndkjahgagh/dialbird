package com.dialbird.app.windows.desktop

import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.AfrScope
import com.dialbird.app.player.api.PlayerSlotState
import com.dialbird.app.player.api.SlotPlaybackStatus
import com.dialbird.app.data.playback.OriginBoundPlaybackProxy
import com.sun.jna.Memory
import com.sun.jna.platform.win32.WinUser
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Domain hardening tests covering Desktop OS Integration Bridges:
 * - VP0-01: WinRT SMTC ButtonPressedHandler COM pinning/ref-counting & RoInitialize/RoUninitialize pairing
 * - VP0-02: Cross-OS session lock/unlock monitors (Windows/Linux/macOS), tray pairing-secret parental lock & sensitive clipboard
 * - VP1-DSK-04: External player exact binary allow-list, mpv hardening flags, native strict-HTTPS & short-lived proxy routing
 * - VP1-DSK-08/09: Single-instance accept-loop IOException recovery, open client tracking, 0600 wakeup file & NFS/FUSE fallback
 * - VP1-DSK-10: Global media key lock serialization, Win32HotKeyBackend startup-close race & SMTC HWND rebind / isBackendAttached
 * - VP1-DSK-11 / VP3-DSK-05: Long-lived Linux power inhibitor READY handshake + stdin-EOF grace, visibility/status OLED gate, single owner thread
 * - VP1-DSK-12: Linux MPRIS2 D-Bus backend & cross-OS DesktopOsDarkModeMonitor (Windows/Linux XDG Portal/macOS)
 * - VP1-DSK-17 / VP3-DSK-04: Display AFR cache invalidation on geometry/bit-depth/device change & shared Win32DisplayNative.MONITORINFOEXW
 * - VP2-DSK-09: Shortened 15s tray notification click window & clearPendingNotificationAction()
 */
class DesktopOsBridgesHardeningTest {

    // ==================== VP0-01: WinRT SMTC COM lifetime & RoUninitialize ====================

    @Test
    fun winRtButtonPressedHandlerStaysPinnedUntilComRefsHitZeroAndIgnoresPostCloseInvoke() {
        assumeTrue("WinRT COM StdCall callbacks require Windows", detectDesktopOs() == DesktopOs.WINDOWS)
        val baselineLive = WinRtSmtcBackend.liveHandlerCountForTest()
        val received = CopyOnWriteArrayList<Int>()
        val fakeArgs = Memory(8)
        val handler = WinRtSmtcBackend.ButtonPressedHandler(
            onButton = { received.add(it) },
            buttonExtractor = { 1 }, // Pause
        )
        assertTrue("Handler must be pinned in liveHandlers on creation", handler.isPinnedForTest())
        assertEquals(baselineLive + 1, WinRtSmtcBackend.liveHandlerCountForTest())
        assertEquals(1, handler.refCountForTest())

        // Pre-close Invoke dispatches button
        assertEquals(WinRtSmtcBackend.S_OK, handler.invokeForTest(fakeArgs))
        assertEquals(listOf(1), received)

        // Simulate WinRT holding an external COM ref while async callback is queued
        assertEquals(2, handler.addRefFromCom())
        assertEquals(2, handler.refCountForTest())

        // Backend closes and releases its own reference: handler MUST stay pinned until external ref releases
        assertEquals(1, handler.closeAndReleaseSelf())
        assertTrue(handler.isClosedForTest)
        assertTrue("Handler must remain pinned while WinRT still holds a COM reference", handler.isPinnedForTest())
        assertEquals(baselineLive + 1, WinRtSmtcBackend.liveHandlerCountForTest())

        // Second closeAndReleaseSelf must be idempotent and never double-release WinRT's reference
        assertEquals(1, handler.closeAndReleaseSelf())
        assertTrue(handler.isPinnedForTest())

        // Post-close Invoke immediately returns S_OK without calling onButton
        assertEquals(WinRtSmtcBackend.S_OK, handler.invokeForTest(fakeArgs))
        assertEquals("Post-close Invoke must be a no-op", listOf(1), received)

        // Final WinRT Release drops refs to 0 and unpins handler for GC
        assertEquals(0, handler.releaseFromCom())
        assertFalse("Handler must unpin once COM refcount reaches 0", handler.isPinnedForTest())
        assertEquals(baselineLive, WinRtSmtcBackend.liveHandlerCountForTest())
    }

    @Test
    fun winRtSmtcBackendPairsRoInitializeWithRoUninitialize() {
        // S_OK -> RoUninitialize called once on close()
        val uninitOk = AtomicInteger(0)
        val b1 = WinRtSmtcBackend(roInitFn = { WinRtSmtcBackend.S_OK }, roUninitFn = { uninitOk.incrementAndGet() })
        assertTrue(b1.initWinRtApartment())
        b1.close()
        b1.close() // idempotent
        assertEquals(1, uninitOk.get())

        // S_FALSE -> RoUninitialize called once on close()
        val uninitFalse = AtomicInteger(0)
        val b2 = WinRtSmtcBackend(roInitFn = { WinRtSmtcBackend.S_FALSE }, roUninitFn = { uninitFalse.incrementAndGet() })
        assertTrue(b2.initWinRtApartment())
        b2.close()
        assertEquals(1, uninitFalse.get())

        // RPC_E_CHANGED_MODE -> init succeeds, MUST NOT call RoUninitialize()
        val uninitChanged = AtomicInteger(0)
        val b3 = WinRtSmtcBackend(roInitFn = { WinRtSmtcBackend.RPC_E_CHANGED_MODE }, roUninitFn = { uninitChanged.incrementAndGet() })
        assertTrue(b3.initWinRtApartment())
        b3.close()
        assertEquals(0, uninitChanged.get())

        // Hard error -> init fails, MUST NOT call RoUninitialize()
        val uninitErr = AtomicInteger(0)
        val b4 = WinRtSmtcBackend(roInitFn = { 0x80004005.toInt() }, roUninitFn = { uninitErr.incrementAndGet() })
        assertFalse(b4.initWinRtApartment())
        b4.close()
        assertEquals(0, uninitErr.get())
    }

    // ==================== VP0-02 & VP1-DSK-12: Session Lock Monitors (Win/Linux/macOS) ====================

    @Test
    fun sessionLockMonitorRecognizesWindowsUnlockLinuxDbusAndMacOsNotifications() {
        // Windows lock & unlock events
        val msg = WindowsSessionLockMonitor.WM_WTSSESSION_CHANGE
        assertTrue(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_LOCK.toLong()))
        assertFalse(WindowsSessionLockMonitor.isSessionUnlockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_LOCK.toLong()))
        assertTrue(WindowsSessionLockMonitor.isSessionUnlockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_UNLOCK.toLong()))
        assertFalse(WindowsSessionLockMonitor.isSessionLockEvent(msg, WindowsSessionLockMonitor.WTS_SESSION_UNLOCK.toLong()))

        // Linux gdbus monitor single-line formats
        val scoped = WindowsSessionLockMonitor.LinuxDbusEventParser("/org/freedesktop/login1/session/_1")
        assertNull(scoped.feedLine("/org/freedesktop/login1/session/_2: org.freedesktop.login1.Session.Lock ()"))
        assertNull(scoped.feedLine("signal path=/org/freedesktop/login1/session/_2; member=PropertiesChanged"))
        assertNull(scoped.feedLine("string \"LockedHint\""))
        assertNull(scoped.feedLine("variant boolean true"))
        assertEquals(WindowsSessionLockMonitor.SessionEvent.UNLOCKED,
            scoped.feedLine("/org/freedesktop/login1/session/_1: org.freedesktop.login1.Session.Unlock ()"))
        val parser = WindowsSessionLockMonitor.LinuxDbusEventParser()
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.LOCKED,
            parser.feedLine("/org/freedesktop/login1/session/_32: org.freedesktop.login1.Session.Lock ()"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.UNLOCKED,
            parser.feedLine("/org/freedesktop/login1/session/_32: org.freedesktop.login1.Session.Unlock ()"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.LOCKED,
            parser.feedLine("/org/freedesktop/ScreenSaver: org.freedesktop.ScreenSaver.ActiveChanged (true,)"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.UNLOCKED,
            parser.feedLine("/org/freedesktop/ScreenSaver: org.freedesktop.ScreenSaver.ActiveChanged (false,)"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.LOCKED,
            parser.feedLine("/org/freedesktop/login1/session/_32: org.freedesktop.DBus.Properties.PropertiesChanged ('org.freedesktop.login1.Session', {'LockedHint': <true>}, @as [])"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.UNLOCKED,
            parser.feedLine("/org/freedesktop/login1/session/_32: org.freedesktop.DBus.Properties.PropertiesChanged ('org.freedesktop.login1.Session', {'LockedHint': <false>}, @as [])"),
        )

        // Linux dbus-monitor multi-line formats
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.LOCKED,
            parser.feedLine("signal time=1.0 sender=:1.0 -> destination=(null) serial=1 path=/org/freedesktop/login1/session/c1; interface=org.freedesktop.login1.Session; member=Lock"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.UNLOCKED,
            parser.feedLine("signal time=1.1 sender=:1.0 -> destination=(null) serial=2 path=/org/freedesktop/login1/session/c1; interface=org.freedesktop.login1.Session; member=Unlock"),
        )
        assertNull(
            parser.feedLine("signal time=1.2 sender=:1.9 -> destination=(null) serial=3 path=/org/gnome/ScreenSaver; interface=org.gnome.ScreenSaver; member=ActiveChanged"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.LOCKED,
            parser.feedLine("   boolean true"),
        )
        assertNull(
            parser.feedLine("signal time=1.3 sender=:1.9 -> destination=(null) serial=4 path=/org/gnome/ScreenSaver; interface=org.gnome.ScreenSaver; member=ActiveChanged"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.UNLOCKED,
            parser.feedLine("   boolean false"),
        )

        // macOS distributed notifications
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.LOCKED,
            WindowsSessionLockMonitor.classifyMacOsNotification("com.apple.screenIsLocked"),
        )
        assertEquals(
            WindowsSessionLockMonitor.SessionEvent.UNLOCKED,
            WindowsSessionLockMonitor.classifyMacOsNotification("com.apple.screenIsUnlocked"),
        )
        assertNull(WindowsSessionLockMonitor.classifyMacOsNotification("com.apple.screensaver.didlaunch"))
    }

    @Test
    fun linuxDbusLockBackendStreamsEventsAndDestroysProcessesOnClose() {
        val lockLatch = CountDownLatch(1)
        val unlockLatch = CountDownLatch(1)
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val spawned = CopyOnWriteArrayList<ControllableProcess>()

        val backend = WindowsSessionLockMonitor.LinuxDbusLockBackend(
            resolveSessionPath = { "/org/freedesktop/login1/session/_1" },
            onSessionLocked = { lockLatch.countDown() },
            onSessionUnlocked = { unlockLatch.countDown() },
            processStarter = { cmd ->
                val proc = if (cmd.contains("org.freedesktop.login1")) {
                    ControllableProcess(customStdout = pipeIn)
                } else {
                    ControllableProcess(stayAlive = true)
                }
                spawned.add(proc)
                proc
            },
        )
        backend.start()
        try {
            pipeOut.write("/org/freedesktop/login1/session/_1: org.freedesktop.login1.Session.Lock ()\n".toByteArray(StandardCharsets.UTF_8))
            pipeOut.write("/org/freedesktop/login1/session/_1: org.freedesktop.login1.Session.Unlock ()\n".toByteArray(StandardCharsets.UTF_8))
            pipeOut.flush()
            assertTrue("Expected Linux D-Bus lock callback", lockLatch.await(2, TimeUnit.SECONDS))
            assertTrue("Expected Linux D-Bus unlock callback", unlockLatch.await(2, TimeUnit.SECONDS))
        } finally {
            backend.close()
            runCatching { pipeOut.close() }
        }
        assertTrue(spawned.isNotEmpty())
        assertTrue("All watcher processes must be terminated on close()", spawned.all { !it.isAlive })
    }

    // ==================== VP0-02 & VP2-DSK-09: Tray Secret Parental Gate & Notification Window ====================

    @Test
    fun trayPairingResetFollowsParentalGateAndDvrModule() {
        var locked = true
        val resetCalls = AtomicInteger(0)
        val tray = DesktopTrayManager(isTraySupportedProvider = { false })
        assertFalse("No reset is offered before the host supplies one", tray.triggerResetPairingForTest())

        tray.install(
            onOpen = {},
            onTogglePause = {},
            onPopOutMultiView = {},
            onQuit = {},
            canCopyPairingSecret = { false },
            onResetPairing = { resetCalls.incrementAndGet() },
            canResetPairing = { !locked },
        )
        assertFalse(tray.triggerResetPairingForTest())

        // Still offered when the current secret cannot be read or copied.
        locked = false
        assertFalse(tray.isCopyPairingSecretVisible)
        assertTrue(tray.triggerResetPairingForTest())
        assertEquals(1, resetCalls.get())

        tray.setCopyPairingSecretVisible(false)
        assertFalse(tray.triggerResetPairingForTest())
        assertEquals(1, resetCalls.get())
    }

    @Test
    fun trayPairingSecretEnforcesParentalGateAndShortNotificationWindowClearsOnFocus() {
        var locked = true
        val copyCalls = AtomicInteger(0)
        val tray = DesktopTrayManager(isTraySupportedProvider = { false })

        tray.install(
            onOpen = {},
            onTogglePause = {},
            onPopOutMultiView = {},
            onQuit = {},
            onCopyPairingSecret = { copyCalls.incrementAndGet() },
            copyPairingSecretVisible = true,
            canCopyPairingSecret = { !locked },
        )

        // While parental/Kids lock is active, visibility AND action execution MUST be refused
        assertFalse("Pairing secret item must be hidden while parental lock is active", tray.isCopyPairingSecretVisible)
        assertFalse("Pairing secret action must be refused while parental lock is active", tray.triggerCopyPairingSecretForTest())
        assertEquals(0, copyCalls.get())

        // Once unlocked with DVR visible, both visibility and action succeed
        locked = false
        assertTrue(tray.isCopyPairingSecretVisible)
        assertTrue(tray.triggerCopyPairingSecretForTest())
        assertEquals(1, copyCalls.get())

        // Re-locking (e.g. hide-to-tray auto-relock) immediately blocks click even before menu refresh
        locked = true
        assertFalse(tray.isCopyPairingSecretVisible)
        assertFalse(tray.triggerCopyPairingSecretForTest())
        assertEquals(1, copyCalls.get())

        // DVR off also blocks even when unlocked
        locked = false
        tray.setCopyPairingSecretVisible(false)
        assertFalse(tray.isCopyPairingSecretVisible)
        assertFalse(tray.triggerCopyPairingSecretForTest())
        assertEquals(1, copyCalls.get())

        // Sensitive clipboard entry point respects headless & empty guards
        assertFalse(DesktopTrayManager.copySensitiveTextToClipboard("", isHeadless = { false }))
        assertFalse(DesktopTrayManager.copySensitiveTextToClipboard("secret-key", isHeadless = { true }))
        assertFalse(DesktopSensitiveClipboard.copy("secret-key", sensitive = true, isHeadless = { true }))

        val tunes = mutableListOf<String>()
        tray.setPendingNotificationActionForTest({ tunes += "A" }, timestampMs = 1_000L)
        tray.setPendingNotificationActionForTest({ tunes += "B" }, timestampMs = 1_010L)
        tray.takePendingNotificationAction(nowMs = 1_020L)?.invoke()
        assertTrue("An ambiguous click must never tune the latest channel", tunes.isEmpty())

        // VP2-DSK-09: Notification click window is shortened to 15s and clears on clearPendingNotificationAction()
        assertEquals(15_000L, DesktopTrayManager.NOTIFICATION_CLICK_WINDOW_MS)
        val ran = AtomicInteger(0)
        tray.setPendingNotificationActionForTest({ ran.incrementAndGet() }, timestampMs = 1_000L)
        val withinWindow = tray.takePendingNotificationAction(nowMs = 16_000L)
        assertNotNull("Click within 15s window should return pending action", withinWindow)
        withinWindow!!.invoke()
        assertEquals(1, ran.get())

        tray.setPendingNotificationActionForTest({ ran.incrementAndGet() }, timestampMs = 1_000L)
        assertNull(
            "Click after 15s window must NOT hijack tray open",
            tray.takePendingNotificationAction(nowMs = 16_001L),
        )

        tray.setPendingNotificationActionForTest({ ran.incrementAndGet() }, timestampMs = 1_000L)
        tray.clearPendingNotificationAction()
        assertNull(
            "clearPendingNotificationAction() must clear pending action immediately",
            tray.takePendingNotificationAction(nowMs = 1_500L),
        )
    }

    // ==================== VP1-DSK-04: External Player Short-Lived Proxy Routing ====================

    @Test
    fun externalPlayerRoutesHttpLaunchThroughShortLivedProxyAndUnregistersOnExit() {
        val prevStrict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        val observedAuth = AtomicReference<String?>(null)
        val observedPlexToken = AtomicReference<String?>(null)
        val upstream = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 0)
        upstream.createContext("/live/stream.ts") { ex ->
            observedAuth.set(ex.requestHeaders.getFirst("Authorization"))
            observedPlexToken.set(ex.requestHeaders.getFirst("X-Plex-Token"))
            val payload = "TS-PAYLOAD".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.set("Content-Type", "video/mp2t")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        upstream.start()
        val proxy = OriginBoundPlaybackProxy()
        try {
            val request = ResolvedPlaybackRequest(
                url = "http://127.0.0.1:${upstream.address.port}/live/stream.ts",
                userAgent = "DialbirdExternalTest/1.0",
                headers = mapOf(
                    "Authorization" to "Bearer ultra-secret-token",
                    "X-Plex-Token" to "plex-secret-42",
                ),
                allowPrivateLan = true,
            )
            val player = DesktopExternalPlayer.Player(DesktopExternalPlayer.Kind.MPV, File("mpv.exe"))
            val prepared = DesktopExternalPlayer.prepareLaunchCommand(player, request, "Live News", proxy = proxy)
            assertNotNull("HTTP launch with proxy must produce a loopback proxy session URL", prepared.proxySessionUrl)
            assertTrue(prepared.command.last().startsWith("http://127.0.0.1:${proxy.boundPort}/"))
            assertTrue(prepared.command.contains("--no-ytdl"))
            assertTrue(prepared.command.contains("--load-scripts=no"))
            assertTrue(prepared.command.contains("--load-unsafe-playlists=no"))
            // Secrets MUST NOT appear anywhere in process argv
            assertFalse(prepared.command.any { it.contains("ultra-secret-token") || it.contains("plex-secret-42") })

            // Verify proxy forwards auth headers to allowed origin
            val conn = URI(prepared.proxySessionUrl!!).toURL().openConnection() as HttpURLConnection
            try {
                assertEquals(200, conn.responseCode)
                assertEquals("TS-PAYLOAD", conn.inputStream.bufferedReader().readText())
            } finally {
                conn.disconnect()
            }
            assertEquals("Bearer ultra-secret-token", observedAuth.get())
            assertEquals("plex-secret-42", observedPlexToken.get())

            assertNotNull("an external stream must expose per-session idle time", prepared.idleDurationMs())
            // Launch failure immediately unregisters the short-lived proxy session
            assertFalse(DesktopExternalPlayer.launchPrepared(prepared) { null })
            assertNull(prepared.idleDurationMs())
            val afterUnreg = URI(prepared.proxySessionUrl!!).toURL().openConnection() as HttpURLConnection
            try {
                assertTrue("Unregistered proxy session must reject subsequent fetches", afterUnreg.responseCode in 400..499)
            } finally {
                afterUnreg.disconnect()
            }
        } finally {
            proxy.close()
            upstream.stop(0)
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevStrict)
        }
    }

    @Test
    fun fastExitKeepsAProxyWhenShortRequestsCompleteBetweenPolls() {
        val checks = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val scheduler = object : java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): java.util.concurrent.ScheduledFuture<*> {
                checks.add(command)
                return super.schedule(Runnable {}, 1L, TimeUnit.DAYS)
            }
        }
        var now = 0L
        var lastSegment = 0L
        var revoked = false
        val prepared = DesktopExternalPlayer.PreparedLaunch(
            command = listOf("wrapper"),
            proxySessionUrl = "http://127.0.0.1/stream",
            unregisterProxySession = { revoked = true },
            idleDurationMs = { now - lastSegment },
        )
        try {
            assertTrue(DesktopExternalPlayer.launchPrepared(prepared, scheduler, { now }) {
                ControllableProcess(stayAlive = false)
            })
            fun poll() = checkNotNull(checks.poll(5L, TimeUnit.SECONDS)).run()
            // The wrapper has exited. Every GET completes between polls.
            val firstCheck = checkNotNull(checks.poll(5L, TimeUnit.SECONDS))
            now = 210_000L
            lastSegment = 209_000L
            firstCheck.run()
            assertFalse(revoked)
            now += 180_000L
            poll()
            assertTrue(revoked)
        } finally {
            scheduler.shutdownNow()
        }
    }

    // ==================== VP1-DSK-08 & VP1-DSK-09: Single-Instance Resilience, Permissions & NFS Fallback ====================

    @Test
    fun singleInstanceSurvivesTransientAcceptIoExceptionsTracksClientsAndSetsOwnerOnlyWakeup() {
        val tempDir = Files.createTempDirectory("dialbird-si-hardening-").toFile()
        try {
            val wakeupFile = File(tempDir, "desktop-ui.wakeup")
            DesktopSingleInstanceCoordinator.writeWakeupFileAtomically(wakeupFile, "12345:deadbeef")
            assertTrue(wakeupFile.isFile)
            assertEquals("12345:deadbeef", wakeupFile.readText(StandardCharsets.UTF_8))
            val supportsPosix = runCatching {
                Files.getFileStore(wakeupFile.toPath()).supportsFileAttributeView(PosixFileAttributeView::class.java)
            }.getOrDefault(false)
            if (supportsPosix) {
                val perms = Files.getPosixFilePermissions(wakeupFile.toPath())
                assertEquals(PosixFilePermissions.fromString("rw-------"), perms)
            }

            // Custom ServerSocket whose first 2 accept() calls throw transient IOException("EMFILE")
            val transientFailuresRemaining = AtomicInteger(2)
            val realLoopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val flakyServer = object : ServerSocket(0, 8, realLoopback) {
                override fun accept(): Socket {
                    if (transientFailuresRemaining.getAndDecrement() > 0) {
                        throw IOException("EMFILE transient")
                    }
                    return super.accept()
                }
            }
            val lockFile = File(tempDir, "test.lock")
            val ch = FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val fl = ch.tryLock()!!
            val raisedLatch = CountDownLatch(1)
            val nonce = "0123456789abcdef0123456789abcdef"
            DesktopSingleInstanceCoordinator.writeWakeupFileAtomically(wakeupFile, "${flakyServer.localPort}:$nonce")

            val coord = DesktopSingleInstanceCoordinator.createForTest(
                channel = ch,
                lock = fl,
                wakeupFile = wakeupFile,
                serverSocket = flakyServer,
                nonce = nonce,
                onRaiseRequested = { raisedLatch.countDown() },
                dispatchOnEdt = false,
            )
            try {
                // Even after 2 transient accept IOExceptions, the accept loop recovers and handles RAISE
                val deadline = System.currentTimeMillis() + 3_000L
                var signaled = false
                while (!signaled && System.currentTimeMillis() < deadline) {
                    signaled = DesktopSingleInstanceCoordinator.signalExistingInstance(wakeupFile, timeoutMs = 500)
                    if (!signaled) Thread.sleep(40)
                }
                assertTrue("Accept loop must recover after transient IOExceptions", signaled)
                assertTrue(raisedLatch.await(2, TimeUnit.SECONDS))

                // Connect a slow/idle client (never sends newline) and verify close() forcibly closes it
                val idleClient = Socket()
                idleClient.connect(InetSocketAddress(realLoopback, coord.wakeupPort), 1_000)
                idleClient.soTimeout = 500
                val waitTracked = System.currentTimeMillis() + 1_500L
                while (coord.activeClientCountForTest == 0 && System.currentTimeMillis() < waitTracked) {
                    Thread.sleep(20)
                }
                assertEquals(1, coord.activeClientCountForTest)
                coord.close()
                assertEquals(0, coord.activeClientCountForTest)
                // After coord.close(), reading from idleClient must promptly hit EOF or SocketException
                val readResult = try { idleClient.getInputStream().read() } catch (_: java.net.SocketException) { -1 }
                assertEquals(-1, readResult)
                runCatching { idleClient.close() }
            } finally {
                coord.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun singleInstanceCloseDoesNotThrowWhenLastClientRemovedBetweenSizeAndIteration() {
        val tempDir = Files.createTempDirectory("dialbird-si-race-").toFile()
        try {
            val wakeupFile = File(tempDir, "desktop-ui.wakeup")
            val lockFile = File(tempDir, "test.lock")
            val ch = FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val fl = ch.tryLock()!!
            val server = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            val coord = DesktopSingleInstanceCoordinator.createForTest(
                channel = ch,
                lock = fl,
                wakeupFile = wakeupFile,
                serverSocket = server,
                nonce = "0123456789abcdef0123456789abcdef",
                onRaiseRequested = {},
                dispatchOnEdt = false,
            )
            try {
                Socket().use { clientSock ->
                    // Force Kotlin Collection.toList()'s size==1 race (removes element on size check).
                    val adversarialClients = object : ConcurrentHashMap<Socket, Boolean>() {
                        override val size: Int
                            get() = super.size.also {
                                if (remove(clientSock) != null) clientSock.close()
                            }
                    }.keySet(true)
                    adversarialClients.add(clientSock)

                    DesktopSingleInstanceCoordinator::class.java
                        .getDeclaredField("activeClients")
                        .apply { isAccessible = true }
                        .set(coord, adversarialClients)

                    coord.close()
                    assertTrue("Client socket must be closed on coordinator.close()", clientSock.isClosed)
                    assertEquals(0, coord.activeClientCountForTest)
                }
            } finally {
                runCatching { coord.close() }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun singleInstanceFallsBackToDeterministicRuntimeDirOnNfsLockIoException() {
        val tempDir = Files.createTempDirectory("dialbird-si-nfs-").toFile()
        try {
            val nfsRoot = File(tempDir, "nfs-home-dialbird").apply { mkdirs() }
            val fallbackBase = File(tempDir, "xdg-runtime").apply { mkdirs() }

            // Verify resolveFallbackLockDir prefers XDG_RUNTIME_DIR and is deterministic per rootDir
            val xdgDir = DesktopSingleInstanceCoordinator.resolveFallbackLockDir(
                rootDir = nfsRoot,
                env = mapOf("XDG_RUNTIME_DIR" to fallbackBase.absolutePath),
            )
            val xdgDirAgain = DesktopSingleInstanceCoordinator.resolveFallbackLockDir(
                rootDir = nfsRoot,
                env = mapOf("XDG_RUNTIME_DIR" to fallbackBase.absolutePath),
            )
            val otherRootDir = DesktopSingleInstanceCoordinator.resolveFallbackLockDir(
                rootDir = File(tempDir, "other-root"),
                env = mapOf("XDG_RUNTIME_DIR" to fallbackBase.absolutePath),
            )
            assertEquals(xdgDir, xdgDirAgain)
            assertNotEquals(xdgDir, otherRootDir)
            assertTrue(xdgDir.absolutePath.startsWith(File(fallbackBase, "dialbird").absolutePath))

            // Simulate primary FileChannel.tryLock() throwing IOException("No locks available")
            val raisedLatch = CountDownLatch(1)
            val primaryRes = DesktopSingleInstanceCoordinator.acquireOrSignalExistingResultInternal(
                rootDir = nfsRoot,
                onRaiseRequested = { raisedLatch.countDown() },
                lockAttemptFn = { _ -> null to IOException("ENOLCK: No locks available") },
                fallbackDirProvider = { xdgDir },
            )
            assertTrue("Expected Acquired via fallback lock dir, got $primaryRes", primaryRes is DesktopSingleInstanceCoordinator.AcquireResult.Acquired)
            val primary = (primaryRes as DesktopSingleInstanceCoordinator.AcquireResult.Acquired).coordinator
            primary.use {
                assertEquals(xdgDir.canonicalFile, it.lockDirectory.canonicalFile)
                // Second instance hitting the same NFS IOException must converge on the same fallback dir and signal primary
                val secondRes = DesktopSingleInstanceCoordinator.acquireOrSignalExistingResultInternal(
                    rootDir = nfsRoot,
                    onRaiseRequested = {},
                    lockAttemptFn = { _ -> null to IOException("ENOLCK: No locks available") },
                    fallbackDirProvider = { xdgDir },
                )
                assertEquals(DesktopSingleInstanceCoordinator.AcquireResult.SignaledExisting, secondRes)
                assertTrue("Primary instance in fallback dir must receive wakeup", raisedLatch.await(10, TimeUnit.SECONDS))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ==================== VP1-DSK-10: Global Media Keys Serialization & Startup-Close Race ====================

    @Test
    fun globalMediaKeysSerializesConcurrentSetActiveAndCloseAndWin32BackendAwaitsReadyOnClose() {
        val afterCloseRegister = AtomicBoolean(false)
        val backendClosed = AtomicBoolean(false)
        val inFlight = AtomicInteger(0)
        val overlapDetected = AtomicBoolean(false)
        val keys = DesktopGlobalMediaKeys(
            object : DesktopGlobalMediaKeys.Backend {
                override fun setRegistered(registered: Boolean) {
                    if (inFlight.incrementAndGet() > 1) overlapDetected.set(true)
                    try {
                        if (registered && backendClosed.get()) {
                            afterCloseRegister.set(true)
                        }
                        Thread.sleep(2)
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }

                override fun close() {
                    if (inFlight.incrementAndGet() > 1) overlapDetected.set(true)
                    try {
                        backendClosed.set(true)
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            },
        )
        val pool = Executors.newFixedThreadPool(4)
        val startGate = CountDownLatch(1)
        try {
            val f1 = pool.submit {
                startGate.await()
                repeat(20) { keys.setActive(it % 2 == 0) }
            }
            val f2 = pool.submit {
                startGate.await()
                repeat(20) { keys.setActive(it % 2 != 0) }
            }
            val f3 = pool.submit {
                startGate.await()
                Thread.sleep(10)
                keys.close()
            }
            startGate.countDown()
            f1.get(5, TimeUnit.SECONDS)
            f2.get(5, TimeUnit.SECONDS)
            f3.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertFalse("Backend calls must never overlap concurrently", overlapDetected.get())
        assertFalse("setRegistered(true) must never run after close()", afterCloseRegister.get())
        assertTrue(backendClosed.get())
        assertFalse(keys.isActive)

        // Win32HotKeyBackend startup-close race: close() called while worker thread hasn't published threadId yet
        val postedMessages = CopyOnWriteArrayList<Pair<Int, Int>>()
        val workerStarted = CountDownLatch(1)
        val releaseWorkerInit = CountDownLatch(1)
        val win32Backend = Win32HotKeyBackend(
            onMediaKey = {},
            postMessageFn = { tid, msg -> postedMessages.add(tid to msg) },
            loopRunner = { onThreadReady ->
                workerStarted.countDown()
                // Hold threadId publication briefly to force startup-close overlap
                releaseWorkerInit.await(2, TimeUnit.SECONDS)
                onThreadReady(7777)
            },
        )
        val registerFuture = Executors.newSingleThreadExecutor().let { ex ->
            ex.submit { win32Backend.setRegistered(true) }.also { ex.shutdown() }
        }
        assertTrue(workerStarted.await(2, TimeUnit.SECONDS))
        val closeThread = Thread { win32Backend.close() }.apply { start() }
        Thread.sleep(30)
        releaseWorkerInit.countDown()
        closeThread.join(2_000)
        registerFuture.get(2, TimeUnit.SECONDS)
        assertTrue(
            "close() must await ready latch and post WM_QUIT to threadId 7777; got $postedMessages",
            postedMessages.contains(7777 to WinUser.WM_QUIT),
        )
    }

    // ==================== VP1-DSK-11 & VP3-DSK-05: Power Inhibitor Single Thread & Linux Handshake ====================

    @Test
    fun powerInhibitorRunsWindowsBackendOnSingleOwnerThreadAndLinuxRequiresReadyHandshake() = runBlocking {
        // VP3-DSK-05: Windows backend executes all acquire/system-only/release calls on ONE OS owner thread
        val threadIds = CopyOnWriteArrayList<Long>()
        val threadNames = CopyOnWriteArrayList<String>()
        val winCalls = CopyOnWriteArrayList<Int>()
        val winInhibitor = DesktopPowerInhibitor(
            os = DesktopOs.WINDOWS,
            backend = DesktopPowerInhibitor.WindowsPowerInhibitorBackend { flags ->
                threadIds.add(Thread.currentThread().id)
                threadNames.add(Thread.currentThread().name.substringBefore(" @"))
                winCalls.add(flags)
                1
            },
        )
        try {
            winInhibitor.updatePlaybackActive(displayActive = true, systemActive = true)
            winInhibitor.updatePlaybackActive(displayActive = false, systemActive = true)
            winInhibitor.setPlaybackActive(false)
            assertEquals("all Windows power-inhibitor calls must execute on one OS thread", 1, threadIds.distinct().size)
            assertEquals(listOf("dialbird-power-inhibitor-owner"), threadNames.distinct())
            assertEquals(
                listOf(
                    DesktopPowerInhibitor.ES_CONTINUOUS or DesktopPowerInhibitor.ES_DISPLAY_REQUIRED or DesktopPowerInhibitor.ES_SYSTEM_REQUIRED,
                    DesktopPowerInhibitor.ES_CONTINUOUS or DesktopPowerInhibitor.ES_SYSTEM_REQUIRED,
                    DesktopPowerInhibitor.ES_CONTINUOUS,
                ),
                winCalls,
            )
        } finally {
            winInhibitor.close()
        }

        // VP1-DSK-11: Linux backend rejects processes that fail to emit READY even if they stay alive briefly
        val launchedCmds = CopyOnWriteArrayList<List<String>>()
        val silentInhibitor = DesktopPowerInhibitor(
            os = DesktopOs.LINUX,
            backend = DesktopPowerInhibitor.LinuxPowerInhibitorBackend(
                commandTimeoutMs = 150L,
                graceExitTimeoutMs = 50L,
                shutdownTimeoutMs = 50L,
                processStarter = { cmd ->
                    launchedCmds.add(cmd)
                    // Never writes READY -> must be rejected & terminated
                    ControllableProcess(stayAlive = true, stdout = "")
                },
            ),
        )
        try {
            silentInhibitor.setPlaybackActive(true)
            assertFalse("Process without READY handshake must not mark isInhibited=true", silentInhibitor.isInhibited)
            assertFalse("Must never fall back to broken short-lived gdbus call", launchedCmds.any { it.first() == "gdbus" })
        } finally {
            silentInhibitor.close()
        }

        // Linux SYSTEM_ONLY uses systemd-inhibit --what=sleep (never ScreenSaver.Inhibit)
        val sysOnlyCmds = CopyOnWriteArrayList<List<String>>()
        val sysOnlyInhibitor = DesktopPowerInhibitor(
            os = DesktopOs.LINUX,
            backend = DesktopPowerInhibitor.LinuxPowerInhibitorBackend(
                processStarter = { cmd ->
                    sysOnlyCmds.add(cmd)
                    ControllableProcess(stayAlive = true, stdout = "READY\n", exitOnStdinClose = true)
                },
            ),
        )
        try {
            sysOnlyInhibitor.updatePlaybackActive(displayActive = false, systemActive = true)
            assertTrue(sysOnlyInhibitor.isInhibited)
            assertEquals(DesktopPowerInhibitor.InhibitionLevel.SYSTEM_ONLY, sysOnlyInhibitor.inhibitionLevel)
            assertTrue(sysOnlyCmds.single().contains("--what=sleep"))
        } finally {
            sysOnlyInhibitor.close()
        }

        // VP1-DSK-11: shouldInhibitDesktopSleep gates display wake on windowVisible + active READY/BUFFERING slot
        val activeSlot0 = mapOf(
            0 to PlayerSlotState(slotId = 0, status = SlotPlaybackStatus.READY, playWhenReady = true, isPlaying = true),
        )
        val endedSlot0 = mapOf(
            0 to PlayerSlotState(slotId = 0, status = SlotPlaybackStatus.ENDED, playWhenReady = true, isPlaying = false),
        )
        val openSingle = MainUiState(
            activeSection = NavSection.TV_GUIDE,
            singlePlayer = ActivePlaybackState(isSinglePlayerOpen = true, isPaused = false),
        )
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSleep(openSingle, activeSlot0, windowVisible = true))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(openSingle, activeSlot0, windowVisible = false))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSleep(openSingle, endedSlot0, windowVisible = true))
        assertTrue(DesktopPowerInhibitor.shouldInhibitDesktopSystemSleep(openSingle, activeSlot0))
        assertFalse(DesktopPowerInhibitor.shouldInhibitDesktopSystemSleep(openSingle, endedSlot0))
    }

    // ==================== VP1-DSK-12: Linux MPRIS2 Backend & Cross-OS Dark Mode Monitor ====================

    @Test
    fun linuxMprisRaiseRequiresARegisteredHandlerAndNeverRoutesAsPlayback() {
        for (enabled in listOf(false, true)) {
            val input = PipedOutputStream()
            val process = ControllableProcess(customStdout = PipedInputStream(input), exitOnStdinClose = true)
            val events = CopyOnWriteArrayList<String>()
            val finished = CountDownLatch(1)
            val backend = MprisDbusBackend(
                processStarter = { cmd ->
                    assertEquals(enabled, "--allow-raise" in cmd)
                    process
                },
                onRaise = if (enabled) ({ events.add("raise") }) else null,
            )
            try {
                input.write("READY\n".toByteArray())
                input.flush()
                assertTrue(backend.attach(1L) { events.add("button:$it"); finished.countDown() })
                input.write("RAISE\nBTN:PLAY\n".toByteArray())
                input.flush()
                assertTrue(finished.await(2, TimeUnit.SECONDS))
                assertEquals(if (enabled) listOf("raise", "button:0") else listOf("button:0"), events)
            } finally {
                backend.close()
                input.close()
            }
        }
    }

    @Test
    fun linuxMprisDbusBackendHandshakesPublishesJsonAndRoutesButtons() {
        assertEquals(0, MprisDbusBackend.parseMprisEventLine("BTN:PLAY", currentlyPlaying = false))
        assertEquals(1, MprisDbusBackend.parseMprisEventLine("BTN:PAUSE", currentlyPlaying = true))
        assertEquals(1, MprisDbusBackend.parseMprisEventLine("BTN:PLAYPAUSE", currentlyPlaying = true))
        assertEquals(0, MprisDbusBackend.parseMprisEventLine("BTN:PLAYPAUSE", currentlyPlaying = false))
        assertEquals(2, MprisDbusBackend.parseMprisEventLine("BTN:STOP", currentlyPlaying = true))
        assertEquals(6, MprisDbusBackend.parseMprisEventLine("BTN:NEXT", currentlyPlaying = true))
        assertEquals(7, MprisDbusBackend.parseMprisEventLine("BTN:PREVIOUS", currentlyPlaying = true))
        assertNull(MprisDbusBackend.parseMprisEventLine("UNKNOWN", currentlyPlaying = false))

        val encoded = MprisDbusBackend.encodeStateUpdateJson(
            WindowsSystemMediaControls.MediaState(
                active = true,
                title = "News \"Live\"\nHD",
                subtitle = "Channel\\1",
                isPlaying = true,
                canSkip = true,
            ),
        )
        assertTrue(encoded.contains("\"status\":\"Playing\""))
        assertTrue(encoded.contains("\"title\":\"News \\\"Live\\\" HD\""))
        assertTrue(encoded.contains("\"subtitle\":\"Channel\\\\1\""))
        assertFalse(encoded.contains("\n"))

        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val proc = ControllableProcess(customStdout = pipeIn, exitOnStdinClose = true)
        val receivedButtons = CopyOnWriteArrayList<Int>()
        val buttonLatch = CountDownLatch(2)
        val backend = MprisDbusBackend(processStarter = { proc })
        try {
            pipeOut.write("READY\n".toByteArray(StandardCharsets.UTF_8))
            pipeOut.flush()
            assertTrue(
                backend.attach(1L) { code ->
                    receivedButtons.add(code)
                    buttonLatch.countDown()
                },
            )
            backend.apply(WindowsSystemMediaControls.MediaState(active = true, title = "ESPN", isPlaying = true, canSkip = true))
            pipeOut.write("BTN:PLAYPAUSE\nBTN:NEXT\n".toByteArray(StandardCharsets.UTF_8))
            pipeOut.flush()
            assertTrue(buttonLatch.await(2, TimeUnit.SECONDS))
            // Because lastIsPlaying == true, PLAYPAUSE maps to PAUSE (1), NEXT maps to 6
            assertEquals(listOf(1, 6), receivedButtons)
        } finally {
            backend.close()
            runCatching { pipeOut.close() }
        }
        assertTrue(proc.stdinClosed)
        assertFalse(proc.isAlive)
    }

    @Test
    fun desktopOsDarkModeMonitorSupportsWindowsLinuxXdgPortalGsettingsAndMacOs() {
        // Windows Registry AppsUseLightTheme
        assertTrue(DesktopOsDarkModeMonitor.isSystemDarkMode(DesktopOs.WINDOWS, windowsRegistryReader = { 0 }))
        assertFalse(DesktopOsDarkModeMonitor.isSystemDarkMode(DesktopOs.WINDOWS, windowsRegistryReader = { 1 }))
        assertTrue(DesktopOsDarkModeMonitor.isSystemDarkMode(DesktopOs.WINDOWS, windowsRegistryReader = { null }))

        // Linux XDG Desktop Portal parsers & fallback chain
        assertEquals(true, DesktopOsDarkModeMonitor.parseXdgPortalColorScheme("(<<uint32 1>>,)"))
        assertEquals(false, DesktopOsDarkModeMonitor.parseXdgPortalColorScheme("(<<uint32 2>>,)"))
        assertNull(DesktopOsDarkModeMonitor.parseXdgPortalColorScheme("(<<uint32 0>>,)"))
        assertEquals(true, DesktopOsDarkModeMonitor.parseGsettingsColorScheme("'prefer-dark'\n"))
        assertEquals(false, DesktopOsDarkModeMonitor.parseGsettingsColorScheme("'prefer-light'\n"))
        assertNull(DesktopOsDarkModeMonitor.parseGsettingsColorScheme("'default'\n"))
        assertEquals(true, DesktopOsDarkModeMonitor.parseGtkThemeName("'Adwaita-dark'"))
        assertEquals(false, DesktopOsDarkModeMonitor.parseGtkThemeName("'Adwaita'"))

        // Linux Portal returns prefer-light (2) -> false without calling gsettings
        val portalLightCmds = ArrayList<List<String>>()
        assertFalse(
            DesktopOsDarkModeMonitor.isSystemDarkMode(
                os = DesktopOs.LINUX,
                commandRunner = { cmd, _ ->
                    portalLightCmds.add(cmd)
                    DesktopOsDarkModeMonitor.CommandResult(0, "(<<uint32 2>>,)")
                },
            ),
        )
        assertEquals(listOf(DesktopOsDarkModeMonitor.XDG_PORTAL_COLOR_SCHEME_CMD), portalLightCmds)

        // Linux Portal returns no-preference (0) -> falls back to gsettings color-scheme -> falls back to gtk-theme
        assertFalse(
            DesktopOsDarkModeMonitor.isSystemDarkMode(
                os = DesktopOs.LINUX,
                commandRunner = { cmd, _ ->
                    when (cmd) {
                        DesktopOsDarkModeMonitor.XDG_PORTAL_COLOR_SCHEME_CMD -> DesktopOsDarkModeMonitor.CommandResult(0, "(<<uint32 0>>,)")
                        DesktopOsDarkModeMonitor.GSETTINGS_COLOR_SCHEME_CMD -> DesktopOsDarkModeMonitor.CommandResult(0, "'default'")
                        DesktopOsDarkModeMonitor.GSETTINGS_GTK_THEME_CMD -> DesktopOsDarkModeMonitor.CommandResult(0, "'Yaru'")
                        else -> null
                    }
                },
            ),
        )
        assertTrue(
            DesktopOsDarkModeMonitor.isSystemDarkMode(
                os = DesktopOs.LINUX,
                commandRunner = { _, _ -> null },
                env = mapOf("GTK_THEME" to "Adwaita:dark"),
            ),
        )

        // macOS defaults read -g AppleInterfaceStyle
        assertTrue(
            DesktopOsDarkModeMonitor.isSystemDarkMode(
                os = DesktopOs.MACOS,
                commandRunner = { _, _ -> DesktopOsDarkModeMonitor.CommandResult(0, "Dark\n") },
            ),
        )
        assertFalse(
            DesktopOsDarkModeMonitor.isSystemDarkMode(
                os = DesktopOs.MACOS,
                commandRunner = { _, _ -> DesktopOsDarkModeMonitor.CommandResult(1, "") },
            ),
        )
        assertTrue(
            DesktopOsDarkModeMonitor.isSystemDarkMode(
                os = DesktopOs.MACOS,
                commandRunner = { _, _ -> null },
            ),
        )

        // DSK-07: poll interval is 5s on Windows (in-process registry) and 30s on Linux/macOS (subprocess).
        assertEquals(5_000L, DesktopOsDarkModeMonitor.pollIntervalMs(DesktopOs.WINDOWS))
        assertEquals(30_000L, DesktopOsDarkModeMonitor.pollIntervalMs(DesktopOs.LINUX))
        assertEquals(30_000L, DesktopOsDarkModeMonitor.pollIntervalMs(DesktopOs.MACOS))

        // DSK-07: missing binaries (ENOENT / error=2) are cached for the process session; transient errors are not.
        DesktopOsDarkModeMonitor.clearMissingExecutablesCacheForTest()
        try {
            val missingCalls = AtomicInteger(0)
            repeat(3) {
                assertNull(
                    DesktopOsDarkModeMonitor.runBoundedCommandWithStarter(
                        command = listOf("dialbird-missing-probe-bin", "--test"),
                        timeoutMs = 500L,
                    ) {
                        missingCalls.incrementAndGet()
                        throw IOException("Cannot run program \"dialbird-missing-probe-bin\": error=2, No such file or directory")
                    },
                )
            }
            assertEquals("Missing binary must only be probed once per session", 1, missingCalls.get())

            val transientCalls = AtomicInteger(0)
            repeat(2) {
                assertNull(
                    DesktopOsDarkModeMonitor.runBoundedCommandWithStarter(
                        command = listOf("dialbird-transient-probe-bin", "--test"),
                        timeoutMs = 500L,
                    ) {
                        transientCalls.incrementAndGet()
                        throw IOException("Cannot run program \"dialbird-transient-probe-bin\": error=24, Too many open files")
                    },
                )
            }
            assertEquals("Transient IOException must not permanently blacklist binary", 2, transientCalls.get())
        } finally {
            DesktopOsDarkModeMonitor.clearMissingExecutablesCacheForTest()
        }

        // DSK-06: AFR video FPS quantization stabilizes sub-0.01 jitter without losing NTSC/cinema matching.
        assertEquals(23.98f, DesktopMainWindowPolicies.quantizeAfrFps(23.976023f), 0.0001f)
        assertEquals(23.98f, DesktopMainWindowPolicies.quantizeAfrFps(23.979f), 0.0001f)
        assertEquals(59.94f, DesktopMainWindowPolicies.quantizeAfrFps(59.941f), 0.0001f)
        assertEquals(0f, DesktopMainWindowPolicies.quantizeAfrFps(Float.NaN), 0.0001f)
    }

    // ==================== VP1-DSK-17 & VP3-DSK-04: AFR Cache Invalidation & Shared MONITORINFOEXW ====================

    @Test
    fun windowsDisplayAfrInvalidatesCachedModesOnResolutionBitDepthOrDeviceChange() {
        val mode1080p60 = WindowsDisplayAfrManager.DisplayModeSpec(1920, 1080, 32, 60f, 60)
        val mode1080p24 = WindowsDisplayAfrManager.DisplayModeSpec(1920, 1080, 32, 24f, 24)
        val mode4k60 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 60f, 60)
        val mode4k24 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 32, 24f, 24)
        val mode4k16bit60 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 16, 60f, 60)
        val mode4k16bit24 = WindowsDisplayAfrManager.DisplayModeSpec(3840, 2160, 16, 24f, 24)

        val display1 = "\\\\.\\DISPLAY1"
        val display2 = "\\\\.\\DISPLAY2"
        var currentDevice = display1
        val activeModeByDevice = mutableMapOf(
            display1 to mode1080p60,
            display2 to mode4k60,
        )
        val availableModesByDevice = mutableMapOf(
            display1 to listOf(mode1080p60, mode1080p24),
            display2 to listOf(mode4k60, mode4k24),
        )
        val enumerateCalls = AtomicInteger(0)
        val appliedModes = CopyOnWriteArrayList<WindowsDisplayAfrManager.DisplayModeSpec>()

        val backend = object : WindowsDisplayAfrManager.AfrDisplayBackend {
            override fun resolveDeviceName(window: java.awt.Window?): String = currentDevice
            override fun getCurrentMode(deviceName: String?) = activeModeByDevice[deviceName ?: currentDevice]
            override fun enumerateModes(deviceName: String?): List<WindowsDisplayAfrManager.DisplayModeSpec> {
                enumerateCalls.incrementAndGet()
                return availableModesByDevice[deviceName ?: currentDevice].orEmpty()
            }
            override fun applyMode(deviceName: String?, mode: WindowsDisplayAfrManager.DisplayModeSpec, cdsFlags: Int): Boolean {
                appliedModes.add(mode)
                activeModeByDevice[deviceName ?: currentDevice] = mode
                return true
            }
            override fun restoreDefaultMode(deviceName: String?, baselineMode: WindowsDisplayAfrManager.DisplayModeSpec?): Boolean {
                val dev = deviceName ?: currentDevice
                if (baselineMode != null) {
                    activeModeByDevice[dev] = baselineMode
                }
                return true
            }
        }

        val manager = WindowsDisplayAfrManager(backend = backend, isWindowsHost = { true })
        try {
            val req = WindowsDisplayAfrManager.AfrUpdateRequest(
                afrMode = AfrMode.ALWAYS_MATCH,
                afrScope = AfrScope.ALL,
                videoActive = true,
                isLiveStream = false,
                videoFpsFloat = 23.976f,
            )
            // Initial 1080p enumeration
            assertTrue(manager.updateForPlayback(req))
            assertEquals(1, enumerateCalls.get())
            assertEquals(mode1080p24, activeModeByDevice[display1])

            // Same resolution/depth/device -> uses cache without re-enumerating
            assertFalse(manager.updateForPlayback(req))
            assertEquals(1, enumerateCalls.get())

            // External resolution change (1080p -> 4K) on SAME device must invalidate cache and match 4K@24
            activeModeByDevice[display1] = mode4k60
            availableModesByDevice[display1] = listOf(mode4k60, mode4k24)
            assertTrue(manager.updateForPlayback(req))
            assertEquals(2, enumerateCalls.get())
            assertEquals(mode4k24, activeModeByDevice[display1])

            // External bit-depth change (32-bit -> 16-bit) on SAME device must invalidate cache
            activeModeByDevice[display1] = mode4k16bit60
            availableModesByDevice[display1] = listOf(mode4k16bit60, mode4k16bit24)
            assertTrue(manager.updateForPlayback(req))
            assertEquals(3, enumerateCalls.get())
            assertEquals(mode4k16bit24, activeModeByDevice[display1])

            // Moving to DISPLAY2 must restore DISPLAY1 baseline, invalidate cache, and match DISPLAY2 4K@24
            currentDevice = display2
            assertTrue(manager.updateForPlayback(req))
            assertEquals(4, enumerateCalls.get())
            assertEquals(mode4k16bit60, activeModeByDevice[display1])
            assertEquals(mode4k24, activeModeByDevice[display2])
            assertFalse(manager.updateForPlayback(req.copy(videoFpsFloat = 0f)))
            assertEquals(mode4k24, activeModeByDevice[display2])
            assertTrue(manager.updateForPlayback(req.copy(videoFpsFloat = 50f)))
            assertEquals(mode4k60, activeModeByDevice[display2])
        } finally {
            manager.close()
        }

        // VP3-DSK-04: Win32DisplayNative.MONITORINFOEXW is used cleanly (no duplicate class in WindowsDisplayAfrManager)
        val info = Win32DisplayNative.MONITORINFOEXW()
        assertEquals(info.size(), info.cbSize)
        val sampleName = "\\\\.\\DISPLAY1"
        sampleName.forEachIndexed { idx, ch -> info.szDevice[idx] = ch }
        assertEquals(sampleName, info.deviceNameString())
        assertTrue(
            "WindowsDisplayAfrManager must not define a duplicate nested MONITORINFOEXW",
            WindowsDisplayAfrManager::class.java.declaredClasses.none { it.simpleName == "MONITORINFOEXW" },
        )
    }

    private class ControllableProcess(
        stayAlive: Boolean = true,
        private val exitCode: Int = 0,
        stdout: String = "",
        customStdout: InputStream? = null,
        private val exitOnStdinClose: Boolean = false,
    ) : Process() {
        private val alive = AtomicBoolean(stayAlive)
        private val exitLatch = CountDownLatch(if (stayAlive) 1 else 0)
        @Volatile var stdinClosed = false
            private set
        @Volatile var destroyed = false
            private set

        private val out = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                stdinClosed = true
                if (exitOnStdinClose) {
                    alive.set(false)
                    exitLatch.countDown()
                }
            }
        }
        private val inp: InputStream = customStdout ?: ByteArrayInputStream(stdout.toByteArray(StandardCharsets.UTF_8))

        override fun getOutputStream(): OutputStream = out
        override fun getInputStream(): InputStream = inp
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            alive.set(false)
            exitLatch.countDown()
            return exitCode
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean =
            if (!alive.get()) true else exitLatch.await(timeout, unit)
        override fun exitValue(): Int = exitCode
        override fun destroy() {
            destroyed = true
            alive.set(false)
            exitLatch.countDown()
            runCatching { inp.close() }
        }
        override fun destroyForcibly(): Process {
            destroyed = true
            alive.set(false)
            exitLatch.countDown()
            runCatching { inp.close() }
            return this
        }
        override fun isAlive(): Boolean = alive.get()
    }
}
