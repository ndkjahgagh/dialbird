package com.dialbird.app.data.windows

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.StoredTlsKeyMaterial
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import java.io.File
import java.nio.file.Files
import java.util.Base64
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

    /** Linux without a Secret Service, where each vault's key is in a local file. */
    private fun localKeyStore(dir: File) = WindowsTlsKeyStore(
        tlsKeysFile = File(dir, "tls-keys.vault.json"),
        pairedClientsFile = File(dir, "clients.vault.json"),
        os = DesktopOs.LINUX,
        keyProviderFactory = { file ->
            DesktopCredentialStore.CachingAesVaultKeyProvider(
                DesktopCredentialStore.LinuxSecretToolKeyProvider(
                    fallbackKeyFile = keyFileOf(file),
                    commandRunner = object : DesktopCredentialStore.VaultCommandRunner {
                        override fun run(cmd: List<String>, stdinText: String?) =
                            DesktopCredentialStore.VaultCommandResult(127, "", "")
                    },
                ),
            )
        },
    )

    private fun keyFileOf(vault: File) = File(vault.parentFile, ".${vault.name}.key")

    @Test
    fun confirmedResetReplacesADamagedKeyFile() {
        for (vaultFile in listOf("intact", "damaged", "missing")) {
            val dir = Files.createTempDirectory("tls-reset-keyfile").toFile()
            try {
                val old = localKeyStore(dir)
                val oldSecret = old.getOrCreateCompanionPairingSecret()
                old.upsertPairedClient(PairedCompanionClient("tv", "TV", null, "tok", 1L))
                old.save("companion", material)
                for (vault in listOf(old.pairedClientsFile, old.tlsKeysFile)) {
                    keyFileOf(vault).writeText("not a key")
                    if (vaultFile == "damaged") vault.writeText("damaged")
                    if (vaultFile == "missing") vault.delete()
                }

                val s = localKeyStore(dir)
                assertNull(s.companionPairingSecretOrNull(), vaultFile)
                val secret = s.rotateCompanionPairingSecret(clearClients = true)
                assertTrue(secret != oldSecret, vaultFile)
                assertTrue(s.replaceUnreadableTlsKeyVault(), vaultFile)
                val fresh = StoredTlsKeyMaterial(byteArrayOf(9), listOf(byteArrayOf(8)))
                assertEquals(fresh, s.loadOrCreate("companion") { fresh }, vaultFile)

                val restarted = localKeyStore(dir)
                assertEquals(secret, restarted.companionPairingSecretOrNull(), vaultFile)
                assertEquals(emptyList(), restarted.listPairedClients(), vaultFile)
                assertEquals(fresh, restarted.load("companion"), vaultFile)
                assertFalse(restarted.replaceUnreadableTlsKeyVault(), vaultFile)
                assertEquals(2, setAsideFiles(dir).count { it.readText() == "not a key" }, vaultFile)
                assertEquals(if (vaultFile == "missing") 2 else 4, setAsideFiles(dir).size, vaultFile)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun aDamagedKeyFileIsNotReplacedByARotationThatKeepsClients() {
        val dir = Files.createTempDirectory("tls-rotate-keyfile").toFile()
        try {
            val old = localKeyStore(dir)
            old.getOrCreateCompanionPairingSecret()
            val before = old.pairedClientsFile.readBytes()
            keyFileOf(old.pairedClientsFile).writeText("not a key")
            assertFailsWith<IllegalStateException> { localKeyStore(dir).rotateCompanionPairingSecret(clearClients = false) }
            assertContentEquals(before, old.pairedClientsFile.readBytes())
            assertEquals("not a key", keyFileOf(old.pairedClientsFile).readText())
            assertTrue(setAsideFiles(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    private val material = StoredTlsKeyMaterial(byteArrayOf(1, 2, 3), listOf(byteArrayOf(4, 5)))

    private fun tlsVault(dir: File, key: ByteArray = PlatformCrypto.randomBytes(32)): ByteArray {
        val writer = store(dir, FixedKeyProvider(key))
        writer.save("companion", material)
        return writer.tlsKeysFile.readBytes()
    }

    @Test
    fun aTlsKeyVaultThatCannotBeDecryptedIsSetAsideAndTakesANewIdentity() {
        for (provider in listOf(FixedKeyProvider(PlatformCrypto.randomBytes(32)), MissingKeyProvider(available = true))) {
            val dir = Files.createTempDirectory("tls-keys-badkey").toFile()
            try {
                val before = tlsVault(dir)
                val s = store(dir, provider)
                assertFailsWith<IllegalStateException> { s.loadOrCreate("companion") { material } }
                assertTrue(s.replaceUnreadableTlsKeyVault())
                assertContentEquals(before, setAsideFiles(dir).single().readBytes())
                val fresh = StoredTlsKeyMaterial(byteArrayOf(9), listOf(byteArrayOf(8)))
                assertEquals(fresh, s.loadOrCreate("companion") { fresh })
                assertFalse(s.replaceUnreadableTlsKeyVault(), "a readable vault must be kept")
                assertEquals(fresh, store(dir, provider).load("companion"))
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun aTlsKeyVaultStaysWhileItsKeyMayOnlyBeOutOfReach() {
        val oldFallbackKeyWhileKeyStoreIsDown = object : DesktopCredentialStore.AesVaultKeyProvider {
            private val key = PlatformCrypto.randomBytes(32)
            override fun getOrCreateKey(): ByteArray = key.copyOf()
            override fun isKeyStoreAvailable(): Boolean = false
        }
        val unwritable = object : DesktopCredentialStore.AesVaultKeyProvider {
            override fun readExistingKey(): ByteArray? = null
            override fun createKeyOnFirstUse(): ByteArray = throw IllegalStateException("cannot store key")
            override fun getOrCreateKey(): ByteArray = createKeyOnFirstUse()
        }
        val providers =
            listOf(SecretServiceDownProvider, MissingKeyProvider(available = false), oldFallbackKeyWhileKeyStoreIsDown, unwritable)
        for (provider in providers) {
            val dir = Files.createTempDirectory("tls-keys-nokey").toFile()
            try {
                val before = tlsVault(dir)
                val s = store(dir, provider)
                assertFailsWith<IllegalStateException> { s.replaceUnreadableTlsKeyVault() }
                assertContentEquals(before, s.tlsKeysFile.readBytes())
                assertTrue(setAsideFiles(dir).isEmpty())
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun aKeyStoreThatRecoversDuringTheResetKeepsTheTlsKeyVault() {
        val dir = Files.createTempDirectory("tls-keys-flaky").toFile()
        try {
            val key = PlatformCrypto.randomBytes(32)
            tlsVault(dir, key)
            var reads = 0
            val s = store(
                dir,
                object : DesktopCredentialStore.AesVaultKeyProvider {
                    override fun readExistingKey(): ByteArray =
                        if (++reads == 1) throw IllegalStateException("lookup timed out") else key.copyOf()
                    override fun getOrCreateKey(): ByteArray = readExistingKey()
                },
            )
            assertFailsWith<IllegalStateException> { s.replaceUnreadableTlsKeyVault() }
            assertTrue(setAsideFiles(dir).isEmpty())
            assertEquals(material, s.load("companion"))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** A `secret-tool` stand-in: missing while [installed] is false, otherwise holding [storedKey]. */
    private class SecretToolRunner(
        var installed: Boolean,
        private val storedKey: ByteArray? = null,
    ) : DesktopCredentialStore.VaultCommandRunner {
        override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult = when {
            !installed -> DesktopCredentialStore.VaultCommandResult(
                exitCode = null,
                stdout = "",
                stderr = "",
                spawnError = java.io.IOException("secret-tool: not found"),
            )
            storedKey != null -> DesktopCredentialStore.VaultCommandResult(
                exitCode = 0,
                stdout = Base64.getEncoder().encodeToString(storedKey),
                stderr = "",
            )
            else -> DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "")
        }
    }

    private fun fallbackKeyFile(dir: File) = File(dir, ".vault.key")

    private fun linuxProvider(dir: File, runner: DesktopCredentialStore.VaultCommandRunner) =
        DesktopCredentialStore.LinuxSecretToolKeyProvider(fallbackKeyFile(dir), runner, "dialbird:test")

    private fun createFallbackKey(dir: File) {
        DesktopCredentialStore.Local0600KeyFileProvider(fallbackKeyFile(dir)).createKeyOnFirstUse().fill(0)
    }

    private fun damagedVaults(): Map<String, String> {
        fun envelope(iv: ByteArray, cipher: ByteArray): String {
            val enc = Base64.getEncoder()
            return """{"version":2,"algorithm":"AES-256-GCM","ivBase64":"${enc.encodeToString(iv)}",""" +
                """"ciphertextBase64":"${enc.encodeToString(cipher)}"}"""
        }
        val good = envelope(ByteArray(12), ByteArray(64))
        return mapOf(
            "empty" to "",
            "blank" to " \n",
            "truncated" to good.take(good.length / 2),
            "not an envelope" to "junk",
            "ciphertext is not Base64" to """{"version":2,"algorithm":"AES-256-GCM","ivBase64":"","ciphertextBase64":"***"}""",
            "IV is not Base64" to good.replace("\"ivBase64\":\"", "\"ivBase64\":\"***"),
            "short IV" to envelope(ByteArray(4), ByteArray(64)),
            "no room for the tag" to envelope(ByteArray(12), ByteArray(15)),
        )
    }

    @Test
    fun confirmedResetRepairsADamagedClientsVaultWithoutASecretService() {
        for ((name, damaged) in damagedVaults()) {
            val dir = Files.createTempDirectory("tls-reset-damaged").toFile()
            try {
                createFallbackKey(dir)
                val keyBefore = fallbackKeyFile(dir).readBytes()
                val s = store(dir, linuxProvider(dir, SecretToolRunner(installed = false)))
                s.pairedClientsFile.writeText(damaged)
                assertFailsWith<IllegalStateException>(name) { s.rotateCompanionPairingSecret(clearClients = false) }
                assertEquals(damaged, s.pairedClientsFile.readText(), name)

                val secret = s.rotateCompanionPairingSecret(clearClients = true)
                val reopened = store(dir, linuxProvider(dir, SecretToolRunner(installed = false)))
                assertEquals(secret, reopened.companionPairingSecretOrNull(), name)
                assertEquals(emptyList(), reopened.listPairedClients(), name)
                assertEquals(damaged, setAsideFiles(dir).single().readText(), name)
                assertContentEquals(keyBefore, fallbackKeyFile(dir).readBytes(), name)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun aDamagedTlsKeyVaultIsReplacedWithoutASecretService() {
        for ((name, damaged) in damagedVaults()) {
            val dir = Files.createTempDirectory("tls-keys-damaged").toFile()
            try {
                createFallbackKey(dir)
                val keyBefore = fallbackKeyFile(dir).readBytes()
                val s = store(dir, linuxProvider(dir, SecretToolRunner(installed = false)))
                s.tlsKeysFile.writeText(damaged)
                assertFailsWith<IllegalStateException>(name) { s.loadOrCreate("companion") { material } }
                assertEquals(damaged, s.tlsKeysFile.readText(), name)

                assertTrue(s.replaceUnreadableTlsKeyVault(), name)
                assertEquals(material, s.loadOrCreate("companion") { material }, name)
                val reopened = store(dir, linuxProvider(dir, SecretToolRunner(installed = false)))
                assertEquals(material, reopened.load("companion"), name)
                assertEquals(damaged, setAsideFiles(dir).single().readText(), name)
                assertContentEquals(keyBefore, fallbackKeyFile(dir).readBytes(), name)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun aGoodVaultIsNeverReplacedWhileTheSecretServiceIsTemporarilyDown() {
        // Without a fallback key the key is missing; with an old one, authentication fails.
        for (oldFallbackKey in listOf(false, true)) {
            val dir = Files.createTempDirectory("tls-outage").toFile()
            try {
                val runner = SecretToolRunner(installed = true, storedKey = PlatformCrypto.randomBytes(32))
                val writer = store(dir, linuxProvider(dir, runner))
                val secret = writer.getOrCreateCompanionPairingSecret()
                writer.save("companion", material)
                val clientsBefore = writer.pairedClientsFile.readBytes()
                val keysBefore = writer.tlsKeysFile.readBytes()
                if (oldFallbackKey) createFallbackKey(dir)

                runner.installed = false
                val s = store(dir, linuxProvider(dir, runner))
                assertFailsWith<IllegalStateException> { s.rotateCompanionPairingSecret(clearClients = true) }
                assertFailsWith<IllegalStateException> { s.replaceUnreadableTlsKeyVault() }
                assertContentEquals(clientsBefore, s.pairedClientsFile.readBytes())
                assertContentEquals(keysBefore, s.tlsKeysFile.readBytes())
                assertTrue(setAsideFiles(dir).isEmpty())

                runner.installed = true
                assertEquals(secret, s.companionPairingSecretOrNull())
                assertEquals(material, s.load("companion"))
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
