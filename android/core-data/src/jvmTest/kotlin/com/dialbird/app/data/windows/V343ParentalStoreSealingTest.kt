package com.dialbird.app.data.windows

import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.sun.jna.Platform
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D-43: the desktop parental store is sealed (DPAPI on Windows) and fails closed when deleted or tampered with. */
class V343ParentalStoreSealingTest {

    /** Deterministic stand-in for DPAPI: XOR with a magic header that rejects foreign or edited blobs. */
    private object FakeProtector : PrefsPayloadProtector {
        private val magic = "DPAPI-FAKE:".encodeToByteArray()
        override fun protect(plaintext: ByteArray): ByteArray = magic + plaintext.map { (it.toInt() xor 0x5A).toByte() }
        override fun unprotect(ciphertext: ByteArray): ByteArray {
            check(ciphertext.size >= magic.size && ciphertext.copyOfRange(0, magic.size).contentEquals(magic)) { "bad blob" }
            return ciphertext.copyOfRange(magic.size, ciphertext.size).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }
    }

    private fun withPaths(block: (WindowsPlatformPaths) -> Unit) {
        val dir = Files.createTempDirectory("dialbird-parental-seal-").toFile()
        try {
            block(WindowsPlatformPaths.detect(dir).ensureDirectories())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun open(paths: WindowsPlatformPaths, protector: PrefsPayloadProtector? = FakeProtector) =
        WindowsPreferencesStore(paths).openParentalStore(paths, protector)

    private fun sealedMarker(paths: WindowsPlatformPaths): Boolean =
        WindowsPreferencesStore(paths).getBoolean(WindowsPreferencesStore.KEY_PARENTAL_STORE_SEALED, false)

    @Test
    fun pinStoreIsProtectedOnDiskAndRoundTrips() = withPaths { paths ->
        ParentalControls(open(paths)).setPin("2468")
        val raw = paths.parentalPrefsFile.readText()
        assertFalse("verifier" in raw || "salt" in raw, "parental store must not be readable plaintext: $raw")
        assertTrue(sealedMarker(paths))
        val reopened = ParentalControls(open(paths))
        assertTrue(reopened.rules().enabled)
        assertFalse(reopened.integrityFailed(), "a healthy sealed store is not reported as failed")
        assertTrue(reopened.verify("2468"))
    }

    @Test
    fun unavailableKeyringStaysLockedAndReverifiesWithoutAFileChange() = withPaths { paths ->
        ParentalControls(open(paths)).setPin("2468")
        var locked = true
        var calls = 0
        val protector = object : PrefsPayloadProtector by FakeProtector {
            override fun unprotect(ciphertext: ByteArray): ByteArray {
                calls++
                check(!locked)
                return FakeProtector.unprotect(ciphertext)
            }
        }
        val store = open(paths, protector)
        val parental = ParentalControls(store)
        assertTrue(parental.integrityFailed())
        assertTrue(parental.rules().restricted)
        assertEquals(1, calls)
        locked = false
        store.retryClockNs = { System.nanoTime() + 6_000_000_000L }
        assertTrue(parental.verify("2468"))
        assertFalse(parental.integrityFailed())
    }

    @Test
    fun deletedStoreFailsClosed() = withPaths { paths ->
        ParentalControls(open(paths)).setPin("2468")
        assertTrue(paths.parentalPrefsFile.delete())
        val parental = ParentalControls(open(paths))
        val rules = parental.rules()
        assertTrue(rules.enabled, "a deleted sealed store must keep Parental Controls on")
        assertTrue(rules.restricted)
        assertTrue(rules.blockAdult)
        assertTrue(parental.integrityFailed(), "the UI must be able to explain the fail-closed state")
        assertFalse(parental.verify("2468"))
    }

    @Test
    fun editedCiphertextOrPlaintextReplacementFailsClosed() = withPaths { paths ->
        ParentalControls(open(paths)).setPin("2468")
        val original = paths.parentalPrefsFile.readText()
        val damaged = Regex(""""payload"\s*:\s*"""").replaceFirst(original, "\"payload\":\"AAAA")
        assertFalse(original == damaged)
        paths.parentalPrefsFile.writeText(damaged)
        val compromised = ParentalControls(open(paths))
        assertTrue(compromised.rules().enabled)
        assertTrue(compromised.integrityFailed())
        assertFalse(compromised.verify("2468"))

        paths.parentalPrefsFile.writeText("""{"version":1,"entries":{"groups":{"type":"set","setVal":[]}}}""")
        val replaced = ParentalControls(open(paths))
        assertTrue(replaced.rules().enabled, "plaintext without a verifier must not disable a sealed store")
        assertTrue(replaced.integrityFailed())
        assertFalse(replaced.verify("2468"))
    }

    @Test
    fun legacyPlaintextStoreIsMigratedAndSealed() = withPaths { paths ->
        // A 3.4.2-era plaintext parental store with a PIN.
        val plain = WindowsPreferencesStore(paths.parentalPrefsFile)
        ParentalControls(plain).setPin("1357")
        assertTrue("verifier" in paths.parentalPrefsFile.readText())
        assertFalse(sealedMarker(paths))

        val migrated = ParentalControls(open(paths))
        assertTrue(migrated.rules().enabled)
        assertFalse("verifier" in paths.parentalPrefsFile.readText(), "plaintext must be DPAPI-protected on first read")
        assertTrue(sealedMarker(paths))
        assertTrue(migrated.verify("1357"))
    }

    @Test
    fun legacySharedPrefsKeysMigrateIntoSealedStore() = withPaths { paths ->
        val shared = WindowsPreferencesStore(paths)
        shared.edit {
            putString("verifier", "old-verifier")
            putStringSet("groups", setOf("Blocked"))
            putString("lang", "fr")
        }
        val dedicated = shared.openParentalStore(paths, FakeProtector)
        assertEquals("old-verifier", dedicated.getString("verifier", null))
        assertEquals(setOf("Blocked"), dedicated.getStringSet("groups", emptySet()))
        val reloaded = WindowsPreferencesStore(paths)
        assertFalse(reloaded.contains("verifier"))
        assertEquals("fr", reloaded.getString("lang", null))
        assertTrue(sealedMarker(paths))
    }

    @Test
    fun disablingClearsTheSealSoARemovedStoreStaysOff() = withPaths { paths ->
        val store = open(paths)
        val parental = ParentalControls(store)
        parental.setPin("2468")
        parental.disable()
        assertFalse(sealedMarker(paths))
        assertFalse(ParentalControls(open(paths)).rules().enabled)
        assertTrue(paths.parentalPrefsFile.delete())
        assertFalse(ParentalControls(open(paths)).rules().enabled)
    }

    @Test
    fun neverProtectedStoreWithoutPinOpensNormally() = withPaths { paths ->
        assertFalse(ParentalControls(open(paths)).rules().enabled)
        assertFalse(ParentalControls(open(paths)).integrityFailed())
        paths.parentalPrefsFile.writeText("")
        assertFalse(ParentalControls(open(paths)).rules().enabled)
    }

    @Test
    fun nonWindowsPlaintextStoreStillFailsClosedOnDeleteOrStrippedVerifier() = withPaths { paths ->
        ParentalControls(open(paths, protector = null)).setPin("2468")
        assertTrue("verifier" in paths.parentalPrefsFile.readText())
        assertTrue(sealedMarker(paths))
        assertTrue(ParentalControls(open(paths, protector = null)).verify("2468"))

        val stripped = paths.parentalPrefsFile.readText().replace("\"verifier\"", "\"removed\"")
        paths.parentalPrefsFile.writeText(stripped)
        assertTrue(ParentalControls(open(paths, protector = null)).rules().enabled)

        assertTrue(paths.parentalPrefsFile.delete())
        assertTrue(ParentalControls(open(paths, protector = null)).rules().enabled)
    }

    @Test
    fun aesGcmProtectorSealsNonWindowsStoreAndRejectsTampering() = withPaths { paths ->
        val key = PlatformCrypto.randomBytes(32)
        val provider = object : DesktopCredentialStore.AesVaultKeyProvider {
            override fun getOrCreateKey(): ByteArray = key.copyOf()
        }
        val protector = AesGcmParentalPayloadProtector(paths.parentalPrefsFile, provider)
        ParentalControls(open(paths, protector)).setPin("8642")

        val raw = paths.parentalPrefsFile.readText()
        assertTrue(WindowsPreferencesStore.PROTECTION_AES_GCM in raw, "expected aes-gcm-v1 envelope: $raw")
        assertFalse("verifier" in raw || "salt" in raw, "parental store must not be plaintext on non-Windows: $raw")
        assertTrue(sealedMarker(paths))

        val reopened = ParentalControls(open(paths, protector))
        assertTrue(reopened.rules().enabled)
        assertFalse(reopened.integrityFailed())
        assertTrue(reopened.verify("8642"))

        // Tampering ciphertext or replacing with plaintext must fail closed.
        paths.parentalPrefsFile.writeText(raw.replace(Regex("\"payload\"\\s*:\\s*\""), "\"payload\":\"AAAA"))
        val tampered = ParentalControls(open(paths, protector))
        assertTrue(tampered.rules().enabled)
        assertTrue(tampered.integrityFailed())
        assertFalse(tampered.verify("8642"))
    }

    @Test
    fun legacy354PlaintextParentalStoreMigratesToAesGcmWithoutFalseTamper() = withPaths { paths ->
        // H03: Simulate v3.5.4 macOS/Linux state: plaintext parental-prefs.json + parental_store_sealed=true
        // with NO parental_store_sealed_protection tag in prefs.json.
        ParentalControls(open(paths, protector = null)).setPin("1357")
        val mainPrefs = WindowsPreferencesStore(paths)
        mainPrefs.edit(commit = true) { remove(WindowsPreferencesStore.KEY_PARENTAL_STORE_SEALED_PROTECTION) }
        assertTrue(sealedMarker(paths))
        assertEquals(null, mainPrefs.getString(WindowsPreferencesStore.KEY_PARENTAL_STORE_SEALED_PROTECTION, null))

        val key = PlatformCrypto.randomBytes(32)
        val provider = object : DesktopCredentialStore.AesVaultKeyProvider {
            override fun getOrCreateKey(): ByteArray = key.copyOf()
        }
        val aesProtector = AesGcmParentalPayloadProtector(paths.parentalPrefsFile, provider)
        val migrated = ParentalControls(open(paths, aesProtector))
        assertFalse(migrated.integrityFailed())
        assertTrue(migrated.verify("1357"))

        // On-disk parental store must now be sealed with aes-gcm-v1 and prefs.json must record the protection tag.
        val upgradedRaw = paths.parentalPrefsFile.readText()
        assertTrue(WindowsPreferencesStore.PROTECTION_AES_GCM in upgradedRaw)
        assertEquals(
            WindowsPreferencesStore.PROTECTION_AES_GCM,
            WindowsPreferencesStore(paths).getString(WindowsPreferencesStore.KEY_PARENTAL_STORE_SEALED_PROTECTION, null),
        )

        // Once the protection tag is recorded, replacing the file with plaintext MUST fail closed (Tampered).
        paths.parentalPrefsFile.writeText("""{"version":1,"entries":{"verifier":{"type":"str","strVal":"fake"}}}""")
        val swapped = ParentalControls(open(paths, aesProtector))
        assertTrue(swapped.integrityFailed())
        assertFalse(swapped.verify("1357"))
    }

    @Test
    fun opportunisticResealFailureDoesNotCrashConstructor() = withPaths { paths ->
        // M160: Plaintext parental store without sealed marker + failing OS keyring must not throw out of constructor.
        paths.parentalPrefsFile.writeText("""{"version":1,"entries":{}}""")
        val failingProtector = object : PrefsPayloadProtector {
            override val protectionTag: String = WindowsPreferencesStore.PROTECTION_AES_GCM
            override fun protect(clear: ByteArray): ByteArray = throw IllegalStateException("keyring locked")
            override fun unprotect(protectedBytes: ByteArray): ByteArray = throw IllegalStateException("keyring locked")
        }
        val store = open(paths, failingProtector)
        assertFalse(ParentalControls(store).rules().enabled)
    }

    @Test
    fun parentalDisableRemovesOnlyParentalKeysAndPreservesUnrelatedPrefs() = withPaths { paths ->
        // H56: ParentalControls.disable() must never call clear() on a shared PreferencesStore.
        val sharedPrefs = WindowsPreferencesStore(paths)
        sharedPrefs.edit(commit = true) {
            putBoolean("onboarding_completed", true)
            putString("app_language_tag", "es")
        }
        val pc = ParentalControls(sharedPrefs)
        pc.setPin("4321")
        assertTrue(pc.rules().enabled)
        pc.disable()
        assertFalse(pc.rules().enabled)
        assertTrue(sharedPrefs.getBoolean("onboarding_completed", false))
        assertEquals("es", sharedPrefs.getString("app_language_tag", null))
    }

    @Test
    fun tamperedSealedStoreRefusesEditOverwriteAndKeepsSealedMarker() = withPaths { paths ->
        ParentalControls(open(paths)).setPin("2468")
        // Corrupt the sealed file so it enters Tampered state.
        paths.parentalPrefsFile.writeText("""{"version":1,"entries":{"groups":{"type":"set","setVal":[]}}}""")
        val store = open(paths)
        val before = paths.parentalPrefsFile.readText()
        // Attempting an edit (e.g., disable() or clearing keys) while tampered must NOT clear the sealed marker or overwrite disk.
        store.edit { clear() }
        assertTrue(sealedMarker(paths), "edit() on a tampered sealed store must never clear KEY_PARENTAL_STORE_SEALED")
        assertEquals(before, paths.parentalPrefsFile.readText(), "edit() on a tampered sealed store must not overwrite disk")
        assertTrue(ParentalControls(open(paths)).integrityFailed())
    }

    @Test
    fun corruptUnsealedPrefsJsonIsQuarantinedAndRecoversCleanly() = withPaths { paths ->
        paths.prefsFile.writeText("{not valid json")
        val store = WindowsPreferencesStore(paths)
        assertEquals("fallback", store.getString("theme", "fallback"))
        val quarantined = paths.prefsFile.parentFile?.listFiles { f -> f.name.startsWith("${paths.prefsFile.name}.corrupt.") }.orEmpty()
        assertTrue(quarantined.isNotEmpty(), "corrupt unsealed prefs.json must be quarantined rather than crash-looping")
        store.edit { putString("theme", "dark") }
        assertEquals("dark", WindowsPreferencesStore(paths).getString("theme", "fallback"))
    }

    @Test
    fun realDpapiProtectsTheStoreOnWindows() {
        org.junit.Assume.assumeTrue("Windows-only DPAPI test", Platform.isWindows())
        withPaths { paths ->
            val shared = WindowsPreferencesStore(paths)
            ParentalControls(shared.openParentalStore(paths)).setPin("97531")
            val raw = paths.parentalPrefsFile.readText()
            assertTrue("dpapi-v1" in raw)
            assertFalse("verifier" in raw)
            assertTrue(ParentalControls(WindowsPreferencesStore(paths).openParentalStore(paths)).verify("97531"))
            File(paths.parentalPrefsFile.path).delete()
            assertTrue(ParentalControls(WindowsPreferencesStore(paths).openParentalStore(paths)).rules().enabled)
        }
    }
}
