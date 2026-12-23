package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StoredTlsKeyMaterial
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.windows.PairedCompanionClient
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopCredentialStoreVaultTest {

    @Test
    fun desktopCredentialStoreFailsClosedWhenExistingVaultKeyMissingOrCorrupted() {
        val tempDir = Files.createTempDirectory("dialbird-vault-failclosed-").toFile()
        try {
            for (os in listOf(DesktopOs.MACOS, DesktopOs.LINUX)) {
                val osDir = File(tempDir, os.name.lowercase()).apply { mkdirs() }
                val paths = DesktopPlatformPaths.detect(overrideRootDir = osDir, osOverride = os).ensureDirectories()
                val keyFile = File(paths.secretsFile.parentFile, ".${paths.secretsFile.name}.key")
                fun openStore() = DesktopCredentialStore.withLocalKeyFile(paths)
                val writer = openStore()
                writer.setSecrets("src-1", SourceSecrets(xtreamUsername = "u1", xtreamPassword = "secret-password-99"))
                writer.setPlexConfig(PlexConfig(enabled = true, accountToken = "plex-secret-tok"))

                assertTrue(paths.secretsFile.exists())
                val rawVault = paths.secretsFile.readText(Charsets.UTF_8)
                assertFalse(rawVault.contains("secret-password-99"))
                assertFalse(rawVault.contains("plex-secret-tok"))
                assertTrue(rawVault.contains("AES-256-GCM"))

                val reader = openStore()
                assertEquals("secret-password-99", reader.getSecrets("src-1").xtreamPassword)
                assertEquals("plex-secret-tok", reader.getPlexConfig().accountToken)

                assertTrue(keyFile.isFile)
                assertTrue(keyFile.delete())
                try {
                    openStore().getSecrets("src-1")
                    fail("Expected IllegalStateException when key is missing for existing vault ($os)")
                } catch (_: IllegalStateException) {
                    // Expected fail-closed
                }
                assertFalse("Must not silently regenerate missing key on read", keyFile.exists())

                try {
                    openStore().setSecrets("src-2", SourceSecrets(xtreamPassword = "new"))
                    fail("Expected IllegalStateException when key is missing before write to existing vault ($os)")
                } catch (_: IllegalStateException) {
                    // Expected fail-closed
                }
                assertFalse("Must not silently overwrite missing key on write", keyFile.exists())

                // Corrupted key file must also fail closed without overwriting
                keyFile.writeText("corrupted-not-32-bytes", Charsets.UTF_8)
                try {
                    openStore().getSecrets("src-1")
                    fail("Expected IllegalStateException on corrupted key file ($os)")
                } catch (_: IllegalStateException) {
                    // Expected fail-closed
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun windowsTlsKeyStoreProtectsKeysAndClientsOnMacOsAndLinuxWithoutWindowsDpapi() {
        val tempDir = Files.createTempDirectory("dialbird-tls-crossos-").toFile()
        try {
            for (os in listOf(DesktopOs.MACOS, DesktopOs.LINUX)) {
                val osDir = File(tempDir, os.name.lowercase()).apply { mkdirs() }
                val paths = DesktopPlatformPaths.detect(overrideRootDir = osDir, osOverride = os).ensureDirectories()
                val store = WindowsTlsKeyStore.withLocalKeyFiles(paths)

                val material = StoredTlsKeyMaterial(
                    pkcs8PrivateKey = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
                    certDerChain = listOf(byteArrayOf(9, 10, 11, 12)),
                )
                store.save("companion", material)

                val rawTls = paths.tlsKeysFile.readText(Charsets.UTF_8)
                assertTrue("Expected AES-256-GCM envelope on $os", rawTls.contains("AES-256-GCM"))
                assertTrue(rawTls.contains("\"version\":2"))

                val pairingSecret = store.getOrCreateCompanionPairingSecret()
                assertTrue(pairingSecret.isNotBlank())
                val client = PairedCompanionClient(
                    clientId = "apple-tv-1",
                    label = "Living Room Apple TV",
                    certSha256Fingerprint = "AA:BB:CC:DD",
                    bearerToken = "companion-bearer-secret",
                    createdAtMs = 1_700_000_000_000L,
                )
                store.upsertPairedClient(client)

                val rawClients = paths.pairedClientsFile.readText(Charsets.UTF_8)
                assertFalse(rawClients.contains("companion-bearer-secret"))
                assertFalse(rawClients.contains(pairingSecret))
                assertTrue(rawClients.contains("AES-256-GCM"))

                // Independent instance reads encrypted material back cleanly
                val reader = WindowsTlsKeyStore.withLocalKeyFiles(paths)
                val loaded = reader.load("companion")
                assertNotNull(loaded)
                assertArrayEquals(material.pkcs8PrivateKey, loaded!!.pkcs8PrivateKey)
                assertEquals(1, loaded.certDerChain.size)
                assertArrayEquals(material.certDerChain[0], loaded.certDerChain[0])
                assertEquals(pairingSecret, reader.getOrCreateCompanionPairingSecret())
                assertEquals(listOf(client), reader.listPairedClients())

                // Delete key & remove client
                reader.delete("companion")
                assertNull(reader.load("companion"))
                assertTrue(reader.removePairedClientByToken("companion-bearer-secret", "AA:BB:CC:DD"))
                assertTrue(reader.listPairedClients().isEmpty())

                // Tampering with ciphertext must fail closed
                val tampered = paths.pairedClientsFile.readText(Charsets.UTF_8).let { raw ->
                    val marker = "\"ciphertextBase64\":\""
                    val idx = raw.indexOf(marker) + marker.length
                    val chars = raw.toCharArray()
                    chars[idx + 2] = if (chars[idx + 2] == 'A') 'B' else 'A'
                    String(chars)
                }
                paths.pairedClientsFile.writeText(tampered, Charsets.UTF_8)
                try {
                    WindowsTlsKeyStore.withLocalKeyFiles(paths).listPairedClients()
                    fail("Tampered AES-GCM companion clients vault must fail closed on $os")
                } catch (_: IllegalStateException) {
                    // Expected
                }

                // Windows DPAPI v1 blob on non-Windows OS must fail closed without invoking DPAPI
                paths.tlsKeysFile.writeText("""{"version":1,"ciphertextBase64":"AAAA"}""", Charsets.UTF_8)
                try {
                    WindowsTlsKeyStore.withLocalKeyFiles(paths).load("companion")
                    fail("DPAPI v1 vault must fail closed on $os")
                } catch (_: IllegalStateException) {
                    // Expected
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
