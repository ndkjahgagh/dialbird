package com.dialbird.app.data.windows

import com.dialbird.app.data.config.ParentalControls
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
        paths.parentalPrefsFile.writeText(paths.parentalPrefsFile.readText().replace("payload\": \"", "payload\": \"AAAA"))
        assertTrue(ParentalControls(open(paths)).rules().enabled)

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
    fun realDpapiProtectsTheStoreOnWindows() {
        if (!Platform.isWindows()) return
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
