package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** C10: an unkeyable/undecryptable companion pairing vault must not abort desktop startup. */
class WindowsTlsKeyStoreFailClosedTest {

    private class FixedKeyProvider(private val key: ByteArray) : DesktopCredentialStore.AesVaultKeyProvider {
        override fun getOrCreateKey(): ByteArray = key.copyOf()
    }

    private object SecretServiceDownProvider : DesktopCredentialStore.AesVaultKeyProvider {
        override fun readExistingKey(): ByteArray? = throw IllegalStateException("Linux Secret Service lookup failed (no daemon)")
        override fun createKeyOnFirstUse(): ByteArray = throw IllegalStateException("Linux Secret Service lookup failed (no daemon)")
        override fun getOrCreateKey(): ByteArray = readExistingKey() ?: createKeyOnFirstUse()
    }

    private fun store(dir: File, provider: DesktopCredentialStore.AesVaultKeyProvider) = WindowsTlsKeyStore(
        tlsKeysFile = File(dir, "tls-keys.vault.json"),
        pairedClientsFile = File(dir, "clients.vault.json"),
        os = DesktopOs.LINUX,
        keyProviderFactory = { _ -> provider },
    )

    @Test
    fun healthyVaultReturnsSameSecretAsThrowingVariant() {
        val dir = Files.createTempDirectory("tls-failclosed-ok").toFile()
        try {
            val s = store(dir, FixedKeyProvider(PlatformCrypto.randomBytes(32)))
            var failures = 0
            val secret = s.companionPairingSecretOrNull { failures++ }
            assertNotNull(secret)
            assertEquals(secret, s.getOrCreateCompanionPairingSecret())
            assertEquals(0, failures)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun unkeyableVaultReturnsNullWithoutCreatingVault() {
        val dir = Files.createTempDirectory("tls-failclosed-nokey").toFile()
        try {
            val s = store(dir, SecretServiceDownProvider)
            assertFailsWith<IllegalStateException> { s.getOrCreateCompanionPairingSecret() }
            val failures = mutableListOf<Throwable>()
            assertNull(s.companionPairingSecretOrNull { failures += it })
            assertEquals(1, failures.size)
            assertFalse(s.pairedClientsFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun undecryptableVaultReturnsNullAndIsLeftUntouched() {
        val dir = Files.createTempDirectory("tls-failclosed-badkey").toFile()
        try {
            val writer = store(dir, FixedKeyProvider(PlatformCrypto.randomBytes(32)))
            val original = writer.getOrCreateCompanionPairingSecret()
            val before = writer.pairedClientsFile.readBytes()

            val reader = store(dir, FixedKeyProvider(PlatformCrypto.randomBytes(32)))
            var failures = 0
            assertNull(reader.companionPairingSecretOrNull { failures++ })
            assertEquals(1, failures)
            assertContentEquals(before, reader.pairedClientsFile.readBytes())
            // A throwing onFailure callback must not escape either.
            assertNull(reader.companionPairingSecretOrNull { throw IllegalStateException("logger broke") })
            assertTrue(original.isNotBlank())
            assertEquals(original, writer.getOrCreateCompanionPairingSecret())
        } finally {
            dir.deleteRecursively()
        }
    }
}
