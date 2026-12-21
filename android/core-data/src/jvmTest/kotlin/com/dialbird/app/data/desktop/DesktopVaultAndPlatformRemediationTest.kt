package com.dialbird.app.data.desktop

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlatformTlsKeyStoreRegistry
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.loadOrCreateTlsIdentity
import com.dialbird.app.data.ingest.BoundedInputStream
import com.dialbird.app.data.ingest.CredentialTransportException
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.FileLocalDocumentOpener
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.PrivateLanResolutionBlocked
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Remediation regressions covering P0-12, P1-49, P1-51, P1-53, P2-19, P2-36, and P2-38
 * across IptvHttpClient, BoundedInputStream, DesktopCredentialStore, DesktopPlatformPaths,
 * WindowsPlatformPaths, PairingTls, FileLocalDocumentOpener, and DispatcharrUrlsCompat.
 */
class DesktopVaultAndPlatformRemediationTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
        StreamUrlResolver.resetConfiguredSecretsForTest()
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    @Test
    fun artworkHttpClientsEnforceStrictHttpsCredentials() {
        StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
        val req = Request.Builder()
            .url("http://example.invalid/poster.jpg")
            .header("Authorization", "Bearer topsecret123")
            .build()

        assertFailsWith<CredentialTransportException> {
            IptvHttpClient.createArtworkHttpClient().newCall(req).execute()
        }
        assertFailsWith<CredentialTransportException> {
            IptvHttpClient.createJellyfinArtworkHttpClient(
                allowedOrigin = "http://example.invalid".toHttpUrl(),
            ).newCall(req).execute()
        }
    }

    @Test
    fun safeRedirectInterceptorBlocksCrossHostRootOriginLanPivot() {
        val client = IptvHttpClient.createGuardedClient(defaultAllowPrivateLan = false)
        val pivotReq = Request.Builder()
            .url("http://192.168.1.99/admin")
            .tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = true,
                    rootOriginHost = "192.168.1.10",
                ),
            )
            .build()
        val err = assertFailsWith<IOException> {
            client.newCall(pivotReq).execute()
        }
        assertTrue(PrivateLanResolutionBlocked.isIn(err), "expected PrivateLanResolutionBlocked, got: ${err.message}")
    }

    @Test
    fun boundedInputStreamEnforcesMaxBytesDuringSkip() {
        val bounded = BoundedInputStream(ByteArrayInputStream(ByteArray(1024)), maxBytes = 100L)
        assertEquals(60L, bounded.skip(60L))
        assertFailsWith<IOException> {
            bounded.skip(100L)
        }
    }

    @Test
    fun macOsKeychainProviderUsesAbsoluteBinaryAndDeletesFallbackKeyOnlyAfterConfirmedStore() {
        val dir = tempDir("dialbird-macos-vault-")
        val fallbackKeyFile = File(dir, "secrets.vault.json.key")
        val legacyKey = PlatformCrypto.randomBytes(32)
        fallbackKeyFile.writeText(Base64.getEncoder().encodeToString(legacyKey))

        val recordedCommands = mutableListOf<List<String>>()
        // Case 1: Keychain store fails -> legacy .key must NOT be deleted.
        val failingRunner = object : DesktopCredentialStore.VaultCommandRunner {
            override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult {
                recordedCommands += cmd
                return when {
                    cmd.getOrNull(1) == "find-generic-password" ->
                        DesktopCredentialStore.VaultCommandResult(exitCode = 44, stdout = "", stderr = "", timedOut = false, spawnError = null)
                    else ->
                        DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "SecKeychain errSecAuthFailed", timedOut = false, spawnError = null)
                }
            }
        }
        val providerFail = DesktopCredentialStore.MacOsKeychainKeyProvider(
            fallbackKeyFile = fallbackKeyFile,
            commandRunner = failingRunner,
        )
        assertContentEquals(legacyKey, providerFail.readExistingKey())
        assertTrue(recordedCommands.all { it.firstOrNull() == "/usr/bin/security" }, "must invoke absolute /usr/bin/security: $recordedCommands")
        assertTrue(fallbackKeyFile.exists(), "fallback .key must remain when Keychain migration fails")

        // Case 2: both the store and the independent Keychain read-back succeed.
        val okRunner = object : DesktopCredentialStore.VaultCommandRunner {
            var stored: String? = null
            override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult {
                if (cmd.getOrNull(1) == "find-generic-password") {
                    return DesktopCredentialStore.VaultCommandResult(if (stored == null) 44 else 0, stored.orEmpty(), "")
                }
                stored = checkNotNull(stdinText).substringAfter(" -w \"").substringBefore('"')
                return DesktopCredentialStore.VaultCommandResult(0, "", "")
            }
        }
        val providerOk = DesktopCredentialStore.MacOsKeychainKeyProvider(
            fallbackKeyFile = fallbackKeyFile,
            commandRunner = okRunner,
        )
        assertContentEquals(legacyKey, providerOk.readExistingKey())
        assertFalse(fallbackKeyFile.exists(), "fallback .key must be deleted once migrated into Keychain")
        assertContentEquals(legacyKey, DesktopCredentialStore.MacOsKeychainKeyProvider(fallbackKeyFile, okRunner).readExistingKey())
    }

    @Test
    fun macOsKeychainSilentStoreFailurePreservesLegacyKeyAndBlocksUnverifiedFirstUse() {
        val dir = tempDir("dialbird-keychain-readback-")
        val key = ByteArray(32) { it.toByte() }
        val encoded = Base64.getEncoder().encodeToString(key)
        val other = Base64.getEncoder().encodeToString(ByteArray(32) { 42 })
        val missing = DesktopCredentialStore.VaultCommandResult(44, "", "")
        for (readBack in listOf(
            missing,
            DesktopCredentialStore.VaultCommandResult(0, other, ""),
            DesktopCredentialStore.VaultCommandResult(0, "malformed", ""),
            DesktopCredentialStore.VaultCommandResult(51, "", "locked"),
            DesktopCredentialStore.VaultCommandResult(null, "", "", timedOut = true),
        )) {
            fun provider(file: File) = DesktopCredentialStore.MacOsKeychainKeyProvider(
                file,
                object : DesktopCredentialStore.VaultCommandRunner {
                    var wrote = false
                    override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult {
                        if (cmd[1] == "find-generic-password") return if (wrote) readBack else missing
                        wrote = true
                        return DesktopCredentialStore.VaultCommandResult(0, "", "")
                    }
                },
            )
            val fallback = File(dir, ".legacy.key").apply { writeText(encoded) }
            assertContentEquals(key, provider(fallback).readExistingKey())
            assertEquals(encoded, fallback.readText())
            assertContentEquals(key, provider(fallback).createKeyOnFirstUse())
            assertEquals(encoded, fallback.readText())
            val fresh = File(dir, ".fresh.key")
            assertFailsWith<IllegalStateException> { provider(fresh).createKeyOnFirstUse() }
            assertFalse(fresh.exists())
        }
    }

    @Test
    fun linuxSecretToolProviderUsesTrustedBinaryAndDeletesFallbackKeyOnMigration() {
        val dir = tempDir("dialbird-linux-vault-")
        val fallbackKeyFile = File(dir, "secrets.vault.json.key")
        val legacyKey = PlatformCrypto.randomBytes(32)
        fallbackKeyFile.writeText(Base64.getEncoder().encodeToString(legacyKey))

        val recordedCommands = mutableListOf<List<String>>()
        var storedSecret: String? = null
        val runner = object : DesktopCredentialStore.VaultCommandRunner {
            override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult {
                recordedCommands += cmd
                return when {
                    cmd.getOrNull(1) == "lookup" -> {
                        val value = storedSecret
                        if (value != null) {
                            DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = value, stderr = "", timedOut = false, spawnError = null)
                        } else {
                            DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "", timedOut = false, spawnError = null)
                        }
                    }
                    else -> {
                        storedSecret = stdinText
                        DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = "", stderr = "", timedOut = false, spawnError = null)
                    }
                }
            }
        }
        val provider = DesktopCredentialStore.LinuxSecretToolKeyProvider(
            fallbackKeyFile = fallbackKeyFile,
            commandRunner = runner,
        )
        assertContentEquals(legacyKey, provider.readExistingKey())
        assertTrue(recordedCommands.all { it.firstOrNull()?.startsWith("/") == true }, "must invoke absolute secret-tool path: $recordedCommands")
        assertFalse(fallbackKeyFile.exists(), "fallback .key must be deleted once migrated into Secret Service")
    }

    @Test
    fun desktopAndWindowsPlatformPathsValidateReservedNamesLogsDirAndMacOsDetection() {
        assertEquals(DesktopOs.MACOS, detectDesktopOs("Mac OS X"))
        assertEquals(DesktopOs.WINDOWS, detectDesktopOs("Windows 11"))
        assertEquals(DesktopOs.LINUX, detectDesktopOs("Linux"))

        val dir = tempDir("dialbird-paths-")
        val macPaths = DesktopPlatformPaths.detect(overrideRootDir = dir, osOverride = DesktopOs.MACOS).ensureDirectories()
        assertEquals(DesktopOs.MACOS, macPaths.os)
        assertTrue(macPaths.logsDir.isDirectory, "ensureDirectories must create logsDir")
        assertEquals("secrets.vault.json", WindowsPlatformPaths.fromDesktopPaths(macPaths).secretsFile.name)

        for (reserved in listOf("CON", "con", "NUL", "PRN.ts", "AUX.m3u", "COM1", "LPT9.mp4")) {
            assertFailsWith<IllegalArgumentException>("reserved Win32 device name $reserved must be rejected") {
                macPaths.dvrRecordingDir(reserved)
            }
        }
        assertEquals("rec-123", macPaths.dvrRecordingDir("rec-123").name)

        assertNull(DesktopPlatformPaths.sanitizePackageFamilyName("../evil"))
        assertNull(DesktopPlatformPaths.sanitizePackageFamilyName("bad/name"))
        assertNull(DesktopPlatformPaths.sanitizePackageFamilyName("a".repeat(129)))
        assertEquals("Dialbird.App_1234", DesktopPlatformPaths.sanitizePackageFamilyName("Dialbird.App_1234"))
    }

    @Test
    fun pairingTlsRotateKeyPersistsToKeyStoreForSubsequentLoads() {
        val dir = tempDir("dialbird-pairing-tls-")
        val key = PlatformCrypto.randomBytes(32)
        val store = WindowsTlsKeyStore(
            tlsKeysFile = File(dir, "tls-keys.vault.json"),
            pairedClientsFile = File(dir, "clients.vault.json"),
            os = DesktopOs.LINUX,
            keyProviderFactory = { _ ->
                object : DesktopCredentialStore.AesVaultKeyProvider {
                    override fun getOrCreateKey(): ByteArray = key.copyOf()
                }
            },
        )
        val previous = PlatformTlsKeyStoreRegistry.currentOrNull()
        PlatformTlsKeyStoreRegistry.register(store)
        try {
            val alias = "test_rotate_persist_${System.nanoTime()}"
            val initial = loadOrCreateTlsIdentity(alias = alias, rotateKey = false)
            val initialFp = PairingTls.certificateFingerprint(initial.certificateChain.first())

            val rotated = loadOrCreateTlsIdentity(alias = alias, rotateKey = true)
            val rotatedFp = PairingTls.certificateFingerprint(rotated.certificateChain.first())
            assertNotEquals(initialFp, rotatedFp, "rotateKey=true must produce a new identity")

            // Reload directly from disk store (bypassing in-memory cache by verifying persisted material).
            val persisted = assertNotNull(store.load(alias), "rotated key must be persisted to PlatformTlsKeyStore")
            val reloaded = loadOrCreateTlsIdentity(alias = alias, rotateKey = false)
            assertEquals(rotatedFp, PairingTls.certificateFingerprint(reloaded.certificateChain.first()))
            assertTrue(persisted.certDerChain.isNotEmpty())
        } finally {
            if (previous != null) PlatformTlsKeyStoreRegistry.register(previous)
            else PlatformTlsKeyStoreRegistry.unregister(store)
        }
    }

    @Test
    fun fileLocalDocumentOpenerRejectsDevicePathsAndNonPlaylistExtensions() {
        val dir = tempDir("dialbird-local-opener-")
        val opener = FileLocalDocumentOpener()

        for (device in listOf("\\\\.\\PhysicalDrive0", "\\\\?\\C:\\list.m3u", "/dev/zero", "/proc/self/environ", "/sys/kernel/notes")) {
            assertNull(FileLocalDocumentOpener.resolveFile(device), "device path must be blocked: $device")
            assertFalse(opener.hasPersistedReadPermission(device), "device path must not be readable: $device")
        }

        val secretJson = File(dir, "secrets.json").apply { writeText("""{"password":"x"}""") }
        val binaryExe = File(dir, "tool.exe").apply { writeText("MZ") }
        assertNull(FileLocalDocumentOpener.resolveReadableFile(secretJson.absolutePath))
        assertNull(FileLocalDocumentOpener.resolveReadableFile(binaryExe.absolutePath))

        for (ext in listOf("m3u", "m3u8", "txt", "xml", "xmltv")) {
            val allowed = File(dir, "feed.$ext").apply { writeText("#EXTM3U\n") }
            assertNotNull(FileLocalDocumentOpener.resolveReadableFile(allowed.absolutePath), ".$ext must be allowed")
        }
    }

    @Test
    fun dispatcharrIsSameOriginEnforcesSchemeMatch() {
        val cfg = DispatcharrConfig(baseUrl = "https://192.168.1.10:9191")
        assertTrue(DispatcharrUrls.isSameOrigin(cfg, "https://192.168.1.10:9191/api/channels".toHttpUrl()))
        assertFalse(DispatcharrUrls.isSameOrigin(cfg, "http://192.168.1.10:9191/api/channels".toHttpUrl()))
        assertFalse(DispatcharrUrls.isSameOrigin(cfg, "https://192.168.1.10:8080/api/channels".toHttpUrl()))
    }
}
