package com.dialbird.app.windows.agent

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopDiagnosticsLogging
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.logging.Logger

/** D-59: the packaged agent launcher has no console, so daemon/record/recover runs must persist logs. */
class V343DvrAgentLoggingTest {
    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        DesktopDiagnosticsLogging.current()?.close()
        StreamUrlResolver.resetConfiguredSecretsForTest()
        StreamUrlResolver.hydrateStrictHttpsPref(com.dialbird.app.data.config.InMemoryPreferencesStore())
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newDataDir(): File = Files.createTempDirectory("dialbird-agent-logging-").toFile().also { tempDirs += it }

    @Test
    fun daemonRunWritesAgentLogUnderDataDirLogs() {
        val dataDir = newDataDir()
        val code = DvrAgentRunner.runCli(
            arrayOf("--daemon", "--data-dir", dataDir.absolutePath),
            daemonStarter = { _, _, _, _ ->
                Logger.getLogger("com.dialbird.app.windows.agent").warning("daemon-started-marker")
                System.err.println("agent-stderr-marker")
            },
            installDiagnosticsLogging = true,
        )
        assertEquals(0, code)
        DesktopDiagnosticsLogging.current()!!.flush()

        // The daemon has its own log family, apart from the --record/--recover workers it spawns.
        val log = File(File(dataDir, "Logs"), "dvr-agent-daemon-0.log")
        assertTrue("expected ${log.absolutePath}", log.isFile)
        val text = log.readText(Charsets.UTF_8)
        assertTrue(text, text.contains("Dialbird dvr-agent-daemon ${DialbirdBuildConstants.VERSION_NAME}"))
        assertTrue(text, text.contains("daemon-started-marker"))
        assertTrue(text, text.contains("agent-stderr-marker"))
    }

    @Test
    fun probeAndDefaultRunCliDoNotInstallLogging() {
        val dataDir = newDataDir()
        val origOut = System.out
        try {
            System.setOut(PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8))
            assertEquals(0, DvrAgentRunner.runCli(arrayOf("--probe", "--data-dir", dataDir.absolutePath), installDiagnosticsLogging = true))
        } finally {
            System.setOut(origOut)
        }
        assertNull(DesktopDiagnosticsLogging.current())
        assertTrue(File(dataDir, "Logs").listFiles().orEmpty().none { it.name.endsWith(".log") })

        val code = DvrAgentRunner.runCli(
            arrayOf("--daemon", "--data-dir", dataDir.absolutePath),
            daemonStarter = { _, _, _, _ -> },
        )
        assertEquals(0, code)
        assertNull("tests/embedders must opt in to global logging", DesktopDiagnosticsLogging.current())
    }

    @Test
    fun workersAndDaemonUseDistinctLogFamilies() {
        assertEquals("dvr-agent-daemon", DvrAgentRunner.agentLogBaseName(DvrAgentRunner.AgentCliMode.DAEMON))
        assertEquals("dvr-agent-worker-record", DvrAgentRunner.agentLogBaseName(DvrAgentRunner.AgentCliMode.RECORD))
        assertEquals("dvr-agent-worker-recover", DvrAgentRunner.agentLogBaseName(DvrAgentRunner.AgentCliMode.RECOVER))
    }

    @Test
    fun configuredSecretsAreRegisteredBeforeTheModeRunsSoTheAgentLogRedactsThem() {
        val dataDir = newDataDir()
        val store = InMemorySecretStore().apply {
            setSecrets(
                "src-1",
                SourceSecrets(
                    xtreamBaseUrl = "http://example.invalid:8080",
                    xtreamUsername = "agentuser91",
                    xtreamPassword = "Zq7PlainPw",
                ),
            )
        }
        val code = DvrAgentRunner.runCli(
            arrayOf("--daemon", "--data-dir", dataDir.absolutePath),
            daemonStarter = { _, _, _, _ ->
                // A provider error that echoes the credentials in a shape no generic pattern recognises.
                Logger.getLogger("com.dialbird.app.windows.agent").warning("login agentuser91 / Zq7PlainPw rejected")
                System.err.println("retrying as agentuser91:Zq7PlainPw")
            },
            installDiagnosticsLogging = true,
            configuredSecretsRegistration = { _, _ -> AgentConfiguredSecretsRegistrar(store).register() },
        )
        assertEquals(0, code)
        DesktopDiagnosticsLogging.current()!!.flush()
        val text = File(File(dataDir, "Logs"), "dvr-agent-daemon-0.log").readText(Charsets.UTF_8)
        assertTrue(text, text.contains("rejected"))
        assertFalse(text, text.contains("agentuser91"))
        assertFalse(text, text.contains("Zq7PlainPw"))
    }

    @Test
    fun theOriginalStderrCopyIsRedactedToo() {
        // For the agent the original stderr is never a console: it is the launcher's redirect file, launchd's
        // StandardErrorPath or journald. Capture it and make sure no secret reaches it raw.
        val dataDir = newDataDir()
        val store = InMemorySecretStore().apply {
            setSecrets("src-1", SourceSecrets(xtreamBaseUrl = "http://example.invalid:8080", xtreamUsername = "agentuser91", xtreamPassword = "Zq7PlainPw"))
        }
        val captured = ByteArrayOutputStream()
        val realErr = System.err
        System.setErr(PrintStream(captured, true, Charsets.UTF_8))
        try {
            val code = DvrAgentRunner.runCli(
                arrayOf("--daemon", "--data-dir", dataDir.absolutePath),
                daemonStarter = { _, _, _, _ ->
                    // JUL's default root ConsoleHandler also writes to the original stderr.
                    Logger.getLogger("com.dialbird.app.windows.agent").warning("login agentuser91 / Zq7PlainPw rejected")
                    System.err.println("DVR daemon recording rec_1 failed (FAILED): retrying as agentuser91:Zq7PlainPw")
                    System.err.println("http://example.invalid:8080/rawuser7/rawpass7/123.ts: Input/output error")
                    // A secret split across two raw writes must still be redacted as one line.
                    System.err.print("DVR daemon execution error for rec_2: login Zq7Pl")
                    System.err.print("ainPw refused")
                    System.err.println()
                },
                installDiagnosticsLogging = true,
                configuredSecretsRegistration = { _, _ -> AgentConfiguredSecretsRegistrar(store).register() },
            )
            assertEquals(0, code)
            DesktopDiagnosticsLogging.current()!!.close()
        } finally {
            System.setErr(realErr)
        }
        val raw = captured.toString(Charsets.UTF_8)
        assertTrue(raw, raw.contains("DVR daemon recording rec_1 failed"))
        assertTrue(raw, raw.contains("Input/output error"))
        assertTrue(raw, raw.contains("refused"))
        for (secret in listOf("agentuser91", "Zq7PlainPw", "rawuser7", "rawpass7")) {
            assertFalse("$secret leaked to the original stderr: $raw", raw.contains(secret))
        }
    }

    @Test
    fun productionVaultRegistrationRedactsTheAgentLog() {
        // The default `configuredSecretsRegistration` (forDesktopVault + DesktopCredentialStore + WindowsPreferencesStore
        // strict-HTTPS hydration), with only the vault key source swapped for a local key file.
        val dataDir = newDataDir()
        val desktopPaths = DesktopPlatformPaths.detect(dataDir).ensureDirectories()
        DesktopCredentialStore.withLocalKeyFile(desktopPaths).setSecrets(
            "src-1",
            SourceSecrets(xtreamBaseUrl = "http://example.invalid:8080", xtreamUsername = "vaultuser42", xtreamPassword = "Vq9VaultPw"),
        )
        WindowsPreferencesStore(WindowsPlatformPaths.detect(desktopPaths.rootDir).ensureDirectories()).edit(commit = true) {
            putBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, true)
        }
        val code = DvrAgentRunner.runCli(
            arrayOf("--daemon", "--data-dir", dataDir.absolutePath),
            daemonStarter = { _, _, _, _ ->
                Logger.getLogger("com.dialbird.app.windows.agent").warning("provider said vaultuser42 / Vq9VaultPw is rejected")
            },
            installDiagnosticsLogging = true,
            vaultStoreFactory = { DesktopCredentialStore.withLocalKeyFile(it) },
        )
        assertEquals(0, code)
        assertTrue("Vq9VaultPw" in StreamUrlResolver.activeConfiguredSecrets())
        assertTrue("strict-HTTPS pref hydrated from the agent's prefs", StreamUrlResolver.isStrictHttpsCredentialsEnabled())
        DesktopDiagnosticsLogging.current()!!.flush()
        val text = File(File(dataDir, "Logs"), "dvr-agent-daemon-0.log").readText(Charsets.UTF_8)
        assertTrue(text, text.contains("is rejected"))
        assertFalse(text, text.contains("vaultuser42"))
        assertFalse(text, text.contains("Vq9VaultPw"))
    }

    @Test
    fun desktopVaultRegistrarPicksUpSourcesTheGuiAddsLater() {
        // The registrar the daemon polls (forDesktopVault keyed on the vault file stamp).
        val dataDir = newDataDir()
        val desktopPaths = DesktopPlatformPaths.detect(dataDir).ensureDirectories()
        DesktopCredentialStore.withLocalKeyFile(desktopPaths).setSecrets(
            "src-1",
            SourceSecrets(xtreamBaseUrl = "http://example.invalid", xtreamUsername = "firstuser3", xtreamPassword = "FirstPw33"),
        )
        val registrar = AgentConfiguredSecretsRegistrar.forDesktopVault(
            desktopPaths,
            store = DesktopCredentialStore.withLocalKeyFile(desktopPaths),
        )
        assertTrue(registrar.registerIfChanged())
        assertTrue("FirstPw33" in StreamUrlResolver.activeConfiguredSecrets())
        assertFalse("unchanged vault: no re-registration", registrar.registerIfChanged())

        // The GUI (another store instance, as in another process) adds a source while the daemon runs.
        DesktopCredentialStore.withLocalKeyFile(desktopPaths).setSecrets(
            "src-2",
            SourceSecrets(xtreamBaseUrl = "http://example.invalid", xtreamUsername = "seconduser4", xtreamPassword = "SecondPw44"),
        )
        assertTrue(registrar.registerIfChanged())
        assertTrue("SecondPw44" in StreamUrlResolver.activeConfiguredSecrets())
        assertTrue("FirstPw33" in StreamUrlResolver.activeConfiguredSecrets())
    }

    @Test(timeout = 10_000L)
    fun aDuplicateDaemonExitsBeforeTouchingTheDaemonLogFamilyOrTheVault() {
        val dataDir = newDataDir()
        val paths = WindowsPlatformPaths.detect(DesktopPlatformPaths.detect(dataDir).rootDir).ensureDirectories()
        com.dialbird.app.data.config.ModuleGatingPolicy.persistModules(
            WindowsPreferencesStore(paths), com.dialbird.app.data.config.EnabledAppModules(iptvLive = true, dvrRecordings = true),
        )
        val liveDaemonLock = DvrAgentRunner.tryAcquireDaemonInstanceLock(DvrAgentRunner.resolveDaemonPaths(paths).windows)!!
        val captured = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(captured, true, Charsets.UTF_8))
        try {
            val code = DvrAgentRunner.runCli(
                arrayOf("--daemon", "--data-dir", dataDir.absolutePath),
                installDiagnosticsLogging = true,
                configuredSecretsRegistration = { _, _ -> fail("a duplicate daemon must not read the vault") },
            )
            assertEquals(0, code)
            assertTrue(captured.toString(Charsets.UTF_8).contains("already running"))
            assertNull(DvrAgentRunner.tryAcquireDaemonInstanceLock(paths))
            assertNull("no FileHandler on the live daemon's log family", DesktopDiagnosticsLogging.current())
            assertTrue(File(dataDir, "Logs").listFiles().orEmpty().none { it.name.startsWith("dvr-agent-daemon") })
        } finally {
            System.setErr(original)
            liveDaemonLock.close()
        }
    }

    @Test
    fun registrarReRegistersOnlyWhenTheVaultChanges() {
        val store = InMemorySecretStore()
        var stamp = 1L
        var reads = 0
        val provider = object : com.dialbird.app.data.config.SourceSecretProvider by store {
            override fun allSecrets(): Map<String, SourceSecrets> {
                reads++
                return store.allSecrets()
            }
        }
        val registrar = AgentConfiguredSecretsRegistrar(provider, vaultStamp = { stamp })
        assertTrue(registrar.registerIfChanged())
        assertFalse("unchanged vault: no re-registration", registrar.registerIfChanged())
        assertEquals(1, reads)
        store.setSecrets("src-2", SourceSecrets(xtreamBaseUrl = "http://example.invalid", xtreamUsername = "lateuser55", xtreamPassword = "LatePw77x"))
        stamp = 2L
        assertTrue(registrar.registerIfChanged())
        assertEquals(2, reads)
        assertTrue("LatePw77x" in StreamUrlResolver.activeConfiguredSecrets())
    }

    @Test
    fun agentRuntimeBindsSlf4jToJavaUtilLogging() {
        val factory = Class.forName("org.slf4j.LoggerFactory").getMethod("getILoggerFactory").invoke(null)
        assertEquals("org.slf4j.jul.JDK14LoggerFactory", factory.javaClass.name)
    }
}
