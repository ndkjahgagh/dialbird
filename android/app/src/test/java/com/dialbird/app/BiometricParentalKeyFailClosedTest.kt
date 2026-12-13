package com.dialbird.app

import com.dialbird.app.data.config.BiometricKeyBackend
import com.dialbird.app.data.config.ParentalBiometricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

class BiometricParentalKeyFailClosedTest {

    private class FakeBackend(
        var exists: Boolean,
        val existsError: Exception? = null,
        val initError: Exception? = null,
    ) : BiometricKeyBackend {
        var created = 0
        var deleted = 0
        val calls = mutableListOf<String>()

        override fun keyExists(): Boolean {
            calls += "exists"
            existsError?.let { throw it }
            return exists
        }

        override fun ensureKeyCreated() {
            calls += "create"
            created++
            exists = true
        }

        override fun deleteKey() {
            calls += "delete"
            deleted++
            exists = false
        }

        override fun initEncryptCipher(): Cipher {
            calls += "init"
            initError?.let { throw it }
            val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
            return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        }
    }

    @Test
    fun missingKeyDisablesBiometricInsteadOfSilentlyCreatingOne() {
        val backend = FakeBackend(exists = false)
        var invalidated = 0
        val cipher = ParentalBiometricKey.preparePromptCipher(backend) { invalidated++ }
        assertNull(cipher)
        assertEquals("Prompt flow must never create a key", 0, backend.created)
        assertEquals(1, invalidated)
        assertEquals(1, backend.deleted)
        assertFalse(backend.exists)
    }

    @Test
    fun existingKeyYieldsCipherWithoutCreatingOrInvalidating() {
        val backend = FakeBackend(exists = true)
        var invalidated = 0
        val cipher = ParentalBiometricKey.preparePromptCipher(backend) { invalidated++ }
        assertNotNull(cipher)
        assertEquals(0, backend.created)
        assertEquals(0, invalidated)
        assertEquals(listOf("exists", "init"), backend.calls)
    }

    @Test
    fun transientKeystoreErrorsFallBackToPinWithoutDisabling() {
        val lookupFails = FakeBackend(exists = true, existsError = KeyStoreException("busy"))
        var invalidated = 0
        assertNull(ParentalBiometricKey.preparePromptCipher(lookupFails) { invalidated++ })
        val initFails = FakeBackend(exists = true, initError = IllegalStateException("boom"))
        assertNull(ParentalBiometricKey.preparePromptCipher(initFails) { invalidated++ })
        assertEquals(0, invalidated)
        assertEquals(0, lookupFails.created + initFails.created)
        assertEquals(0, lookupFails.deleted + initFails.deleted)
    }

    @Test
    fun decisionIsDisableWhenKeyMissing() {
        val backend = FakeBackend(exists = false)
        assertTrue(
            ParentalBiometricKey.decidePromptCipher(backend) ===
                ParentalBiometricKey.PromptCipherDecision.DisableBiometric,
        )
        assertEquals(listOf("exists"), backend.calls)
    }

    @Test
    fun onlyExplicitEnrolmentCreatesTheKey() {
        val backend = FakeBackend(exists = false)
        assertTrue(ParentalBiometricKey.enrollOrResetKey(backend))
        assertEquals(listOf("delete", "exists", "create", "exists", "init"), backend.calls)
        assertEquals(1, backend.created)
        assertNotNull(ParentalBiometricKey.preparePromptCipher(backend))
        assertEquals(1, backend.created)
    }

    @Test
    fun verifyAuthenticatedCipherAcceptsInitializedAesGcmAndRejectsNullOrUninitialized() {
        assertFalse(ParentalBiometricKey.verifyAuthenticatedCipher(null))

        val uninitialized = Cipher.getInstance("AES/GCM/NoPadding")
        assertFalse(ParentalBiometricKey.verifyAuthenticatedCipher(uninitialized))

        val backend = FakeBackend(exists = true)
        val validCipher = ParentalBiometricKey.preparePromptCipher(backend)
        assertNotNull(validCipher)
        assertTrue(ParentalBiometricKey.verifyAuthenticatedCipher(validCipher))
    }

    @Test
    fun enrollOrResetKeyFailsClosedWhenDeleteOrCipherInitFails() {
        val initFailsBackend = FakeBackend(exists = false, initError = IllegalStateException("keystore init failed"))
        assertFalse(ParentalBiometricKey.enrollOrResetKey(initFailsBackend))
        assertEquals(1, initFailsBackend.created)

        val deleteFailsBackend = object : BiometricKeyBackend {
            override fun keyExists(): Boolean = true
            override fun ensureKeyCreated() {}
            override fun deleteKey() {}
            override fun initEncryptCipher(): Cipher = error("should not init when stale key could not be deleted")
        }
        assertFalse(ParentalBiometricKey.enrollOrResetKey(deleteFailsBackend))
    }
}
