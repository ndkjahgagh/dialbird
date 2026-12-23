package com.dialbird.app

import com.dialbird.app.data.config.BiometricKeyBackend
import com.dialbird.app.data.config.ParentalBiometricKey
import com.dialbird.app.data.config.ParentalBiometricKey.PromptCipherDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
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
        val deleteError: Exception? = null,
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
            deleteError?.let { throw it }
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
        assertSame(PromptCipherDecision.DisableBiometric, ParentalBiometricKey.resolvePromptCipher(backend))
        assertEquals("Prompt flow must never create a key", 0, backend.created)
        assertEquals(1, backend.deleted)
        assertFalse(backend.exists)
    }

    @Test
    fun existingKeyYieldsCipherWithoutCreatingOrInvalidating() {
        val backend = FakeBackend(exists = true)
        val decision = ParentalBiometricKey.resolvePromptCipher(backend)
        assertTrue(decision is PromptCipherDecision.Ready)
        assertEquals(0, backend.created)
        assertEquals(0, backend.deleted)
        assertEquals(listOf("exists", "init"), backend.calls)
    }

    @Test
    fun transientKeystoreErrorsFallBackToPinWithoutDisabling() {
        val lookupFails = FakeBackend(exists = true, existsError = KeyStoreException("busy"))
        assertSame(PromptCipherDecision.TransientFailure, ParentalBiometricKey.resolvePromptCipher(lookupFails))
        val initFails = FakeBackend(exists = true, initError = IllegalStateException("boom"))
        assertSame(PromptCipherDecision.TransientFailure, ParentalBiometricKey.resolvePromptCipher(initFails))
        assertEquals(0, lookupFails.created + initFails.created)
        assertEquals(0, lookupFails.deleted + initFails.deleted)
    }

    @Test
    fun decisionIsDisableWhenKeyMissing() {
        val backend = FakeBackend(exists = false)
        assertSame(PromptCipherDecision.DisableBiometric, ParentalBiometricKey.decidePromptCipher(backend))
        assertEquals(listOf("exists"), backend.calls)
    }

    @Test
    fun failedKeyRemovalStillDisablesBiometric() {
        val backend = FakeBackend(exists = false, deleteError = KeyStoreException("busy"))
        assertSame(PromptCipherDecision.DisableBiometric, ParentalBiometricKey.resolvePromptCipher(backend))
        assertEquals(1, backend.deleted)
    }

    @Test
    fun onlyExplicitEnrolmentCreatesTheKey() {
        val backend = FakeBackend(exists = false)
        assertTrue(ParentalBiometricKey.enrollOrResetKey(backend))
        assertEquals(listOf("delete", "exists", "create", "exists", "init"), backend.calls)
        assertEquals(1, backend.created)
        assertTrue(ParentalBiometricKey.resolvePromptCipher(backend) is PromptCipherDecision.Ready)
        assertEquals(1, backend.created)
    }

    @Test
    fun verifyAuthenticatedCipherAcceptsInitializedAesGcmAndRejectsNullOrUninitialized() {
        assertFalse(ParentalBiometricKey.verifyAuthenticatedCipher(null))

        val uninitialized = Cipher.getInstance("AES/GCM/NoPadding")
        assertFalse(ParentalBiometricKey.verifyAuthenticatedCipher(uninitialized))

        val backend = FakeBackend(exists = true)
        val ready = ParentalBiometricKey.resolvePromptCipher(backend) as PromptCipherDecision.Ready
        assertTrue(ParentalBiometricKey.verifyAuthenticatedCipher(ready.cipher))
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
