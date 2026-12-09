package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.sun.jna.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files

class WindowsCredentialStoreTest {
    @Test
    fun dpapiRoundTripAcrossIndependentInstancesAndRejectsTampering() {
        assumeTrue("Windows DPAPI requires Windows", Platform.isWindows())
        val tempDir = Files.createTempDirectory("dialbird-dpapi-test-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val writer = DesktopCredentialStore(paths.secretsFile)
            val secretPass = "synth-pass-9876"
            writer.setSecrets(
                "src-1",
                SourceSecrets(
                    xtreamBaseUrl = "http://192.0.2.10:8080",
                    xtreamUsername = "testuser",
                    xtreamPassword = secretPass,
                ),
            )
            writer.setSmbDvrConfig(
                SmbDvrConfig(
                    enabled = true,
                    host = "192.0.2.20",
                    share = "Recordings",
                    subdir = "Dialbird",
                    username = "smbuser",
                    password = "smb-secret-value",
                ),
            )
            writer.setJellyfinConfig(
                JellyfinConfig(
                    enabled = true,
                    serverUrl = "http://192.0.2.30:8096",
                    userId = "u1",
                    username = "jfuser",
                    accessToken = "jf-token-abc",
                ),
            )

            // File must be DPAPI encrypted, never plaintext.
            val rawEnvelope = paths.secretsFile.readText(Charsets.UTF_8)
            assertFalse(rawEnvelope.contains(secretPass))
            assertFalse(rawEnvelope.contains("smb-secret-value"))
            assertFalse(rawEnvelope.contains("jf-token-abc"))

            // Second independent instance simulating separate process (`dialbird-dvr-agent.exe`).
            val reader = DesktopCredentialStore(paths.secretsFile)
            assertEquals(secretPass, reader.getSecrets("src-1").xtreamPassword)
            assertEquals("smb-secret-value", reader.getSmbDvrConfig().password)
            assertEquals("jf-token-abc", reader.getJellyfinConfig().accessToken)

            // Flip a character near the end of the Base64 ciphertext/HMAC payload -> DPAPI must fail closed!
            val key = "\"ciphertextBase64\":\""
            val idx = rawEnvelope.indexOf(key)
            val endQuote = rawEnvelope.indexOf('"', idx + key.length)
            assertTrue(idx >= 0 && endQuote > idx + key.length + 24)
            val flipPos = endQuote - 12
            val chars = rawEnvelope.toCharArray()
            chars[flipPos] = if (chars[flipPos] == 'A') 'B' else 'A'
            paths.secretsFile.writeText(String(chars), Charsets.UTF_8)

            var rejected = false
            try {
                DesktopCredentialStore(paths.secretsFile).getSecrets("src-1")
            } catch (_: IllegalStateException) {
                rejected = true
            }
            assertTrue("Tampered DPAPI ciphertext must throw instead of silently resetting", rejected)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
