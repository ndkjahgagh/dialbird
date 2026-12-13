package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.StoredTlsKeyMaterial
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

    @Test
    fun tlsKeyLoadSaveDeleteAndAtomicLoadOrCreateRoundTrip() {
        val dir = Files.createTempDirectory("tls-roundtrip").toFile()
        try {
            val s = store(dir, FixedKeyProvider(PlatformCrypto.randomBytes(32)))
            assertNull(s.load("lan-dvr"))

            val material1 = StoredTlsKeyMaterial(
                pkcs8PrivateKey = byteArrayOf(1, 2, 3, 4, 5, 6),
                certDerChain = listOf(byteArrayOf(10, 20, 30), byteArrayOf(40, 50)),
            )
            s.save("lan-dvr", material1)
            assertEquals(material1, s.load("lan-dvr"))

            var createCalls = 0
            val loaded = s.loadOrCreate("lan-dvr", rotateKey = false) {
                createCalls++
                StoredTlsKeyMaterial(byteArrayOf(9, 9), listOf(byteArrayOf(8, 8)))
            }
            assertEquals(0, createCalls, "loadOrCreate must reuse valid existing key without invoking creator")
            assertEquals(material1, loaded)

            val material2 = StoredTlsKeyMaterial(
                pkcs8PrivateKey = byteArrayOf(7, 8, 9, 10),
                certDerChain = listOf(byteArrayOf(11, 22, 33)),
            )
            val rotated = s.loadOrCreate("lan-dvr", rotateKey = true) {
                createCalls++
                material2
            }
            assertEquals(1, createCalls)
            assertEquals(material2, rotated)
            assertEquals(material2, s.load("lan-dvr"))

            s.delete("lan-dvr")
            assertNull(s.load("lan-dvr"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gcmDecryptFailureEvictsCachedVaultKey() {
        val dir = Files.createTempDirectory("tls-cache-evict").toFile()
        try {
            val realKey = PlatformCrypto.randomBytes(32)
            val wrongKey = PlatformCrypto.randomBytes(32)
            val writer = store(dir, FixedKeyProvider(realKey))
            val secret = writer.getOrCreateCompanionPairingSecret()

            var readCalls = 0
            val rotatingDelegate = object : DesktopCredentialStore.AesVaultKeyProvider {
                override fun getOrCreateKey(): ByteArray =
                    if (++readCalls == 1) wrongKey.copyOf() else realKey.copyOf()
                override fun readExistingKey(): ByteArray = getOrCreateKey()
            }
            val cachingProvider = DesktopCredentialStore.CachingAesVaultKeyProvider(rotatingDelegate)
            val reader = store(dir, cachingProvider)
            // First read caches wrongKey, fails GCM authentication, and must evict the cache.
            assertNull(reader.companionPairingSecretOrNull())
            assertEquals(1, readCalls)
            // After cache eviction, the next read re-queries rotatingDelegate, gets realKey, and succeeds.
            assertEquals(secret, reader.companionPairingSecretOrNull())
            assertEquals(2, readCalls, "GCM authentication failure must evict CachingAesVaultKeyProvider so the next read re-queries the delegate")
        } finally {
            dir.deleteRecursively()
        }
    }
}
