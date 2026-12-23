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

    private class MissingKeyProvider(private val available: Boolean) : DesktopCredentialStore.AesVaultKeyProvider {
        private var key: ByteArray? = null
        override fun readExistingKey(): ByteArray? = key?.copyOf()
        override fun createKeyOnFirstUse(): ByteArray = PlatformCrypto.randomBytes(32).also { key = it.copyOf() }
        override fun getOrCreateKey(): ByteArray = readExistingKey() ?: createKeyOnFirstUse()
        override fun isKeyStoreAvailable(): Boolean = available
    }

    private fun pairedVault(dir: File): Pair<String, ByteArray> {
        val writer = store(dir, FixedKeyProvider(PlatformCrypto.randomBytes(32)))
        val secret = writer.getOrCreateCompanionPairingSecret()
        writer.upsertPairedClient(PairedCompanionClient("tv", "TV", null, "tok", 1L))
        return secret to writer.pairedClientsFile.readBytes()
    }

    private fun setAsideFiles(dir: File) = dir.listFiles().orEmpty().filter { ".unreadable." in it.name }

    @Test
    fun confirmedResetReplacesAVaultThatCannotBeDecrypted() {
        val providers = listOf(FixedKeyProvider(PlatformCrypto.randomBytes(32)), MissingKeyProvider(available = true))
        for (provider in providers) {
            val dir = Files.createTempDirectory("tls-reset-badkey").toFile()
            try {
                val (oldSecret, before) = pairedVault(dir)
                val s = store(dir, provider)
                val secret = s.rotateCompanionPairingSecret(clearClients = true)
                assertTrue(secret.isNotBlank() && secret != oldSecret)
                val reopened = store(dir, provider)
                assertEquals(secret, reopened.companionPairingSecretOrNull())
                assertEquals(emptyList(), reopened.listPairedClients())
                assertContentEquals(before, setAsideFiles(dir).single().readBytes())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun rotationThatKeepsClientsLeavesAnUndecryptableVaultUntouched() {
        val dir = Files.createTempDirectory("tls-rotate-badkey").toFile()
        try {
            val (_, before) = pairedVault(dir)
            val s = store(dir, FixedKeyProvider(PlatformCrypto.randomBytes(32)))
            assertFailsWith<IllegalStateException> { s.rotateCompanionPairingSecret(clearClients = false) }
            assertContentEquals(before, s.pairedClientsFile.readBytes())
            assertTrue(setAsideFiles(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resetKeepsTheVaultWhileItsKeyIsOutOfReachOrTheWriteFails() {
        val unwritable = object : DesktopCredentialStore.AesVaultKeyProvider {
            override fun readExistingKey(): ByteArray? = null
            override fun createKeyOnFirstUse(): ByteArray = throw IllegalStateException("cannot store key")
            override fun getOrCreateKey(): ByteArray = createKeyOnFirstUse()
        }
        for (provider in listOf(SecretServiceDownProvider, MissingKeyProvider(available = false), unwritable)) {
            val dir = Files.createTempDirectory("tls-reset-nokey").toFile()
            try {
                val (_, before) = pairedVault(dir)
                val s = store(dir, provider)
                assertFailsWith<IllegalStateException> { s.rotateCompanionPairingSecret(clearClients = true) }
                assertContentEquals(before, s.pairedClientsFile.readBytes())
                assertTrue(setAsideFiles(dir).isEmpty())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun osKeyProvidersReportAnUnreachableKeyStore() {
        fun runner(exitCode: Int, spawnError: Throwable? = null) = object : DesktopCredentialStore.VaultCommandRunner {
            override fun run(cmd: List<String>, stdinText: String?) =
                DesktopCredentialStore.VaultCommandResult(exitCode, stdout = "", stderr = "", spawnError = spawnError)
        }
        val fallback = File("unused.key")
        val down = runner(127, java.io.IOException("not found"))
        assertFalse(DesktopCredentialStore.LinuxSecretToolKeyProvider(fallback, down, "acct").isKeyStoreAvailable())
        assertFalse(DesktopCredentialStore.MacOsKeychainKeyProvider(fallback, down, "acct").isKeyStoreAvailable())
        assertTrue(DesktopCredentialStore.LinuxSecretToolKeyProvider(fallback, runner(1), "acct").isKeyStoreAvailable())
        assertTrue(DesktopCredentialStore.MacOsKeychainKeyProvider(fallback, runner(44), "acct").isKeyStoreAvailable())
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

    @Test
    fun listPairedClientsCachesByFileStampAndInvalidatesOnWritesAndExternalChanges() {
        val dir = Files.createTempDirectory("tls-clients-cache").toFile()
        try {
            val key = PlatformCrypto.randomBytes(32)
            val s = store(dir, FixedKeyProvider(key))
            val external = store(dir, FixedKeyProvider(key))

            // Missing file returns emptyList and caches the missing-file stamp.
            assertEquals(emptyList(), s.listPairedClients())
            assertEquals(1, s.pairedClientsVaultReadCount.get())
            assertEquals(emptyList(), s.listPairedClients())
            assertEquals(1, s.pairedClientsVaultReadCount.get(), "repeated reads of missing file should hit cache")

            // Local upsert updates cache immediately without needing a re-read on listPairedClients().
            val c1 = PairedCompanionClient(
                clientId = "apple-tv-1",
                label = "Living Room",
                certSha256Fingerprint = "aa:bb",
                bearerToken = "tok-1",
                createdAtMs = 1_000L,
            )
            s.upsertPairedClient(c1)
            val readsAfterUpsert = s.pairedClientsVaultReadCount.get()
            assertEquals(listOf(c1), s.listPairedClients())
            assertEquals(listOf(c1), s.listPairedClients())
            assertEquals(readsAfterUpsert, s.pairedClientsVaultReadCount.get(), "repeated reads on unmodified file must hit cache")

            // External process/instance write changes file stamp -> cache miss -> picks up new client.
            val c2 = PairedCompanionClient(
                clientId = "iphone-2",
                label = "Noah iPhone",
                certSha256Fingerprint = "cc:dd",
                bearerToken = "tok-2",
                createdAtMs = 2_000L,
            )
            external.upsertPairedClient(c2)
            assertEquals(listOf(c1, c2), s.listPairedClients())
            val readsAfterExternal = s.pairedClientsVaultReadCount.get()
            assertTrue(readsAfterExternal > readsAfterUpsert, "external modification must invalidate cache and re-read")
            assertEquals(listOf(c1, c2), s.listPairedClients())
            assertEquals(readsAfterExternal, s.pairedClientsVaultReadCount.get())

            // Local remove updates cache immediately.
            assertTrue(s.removePairedClientByToken(c1.bearerToken, c1.certSha256Fingerprint))
            val readsAfterRemove = s.pairedClientsVaultReadCount.get()
            assertEquals(listOf(c2), s.listPairedClients())
            assertEquals(readsAfterRemove, s.pairedClientsVaultReadCount.get())

            // External deletion invalidates cache and returns emptyList cleanly.
            assertTrue(s.pairedClientsFile.delete())
            assertEquals(emptyList(), s.listPairedClients())
        } finally {
            dir.deleteRecursively()
        }
    }
}
