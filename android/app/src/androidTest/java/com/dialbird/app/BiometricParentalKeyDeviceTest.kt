package com.dialbird.app

import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.data.config.BiometricKeyBackend
import com.dialbird.app.data.config.ParentalBiometricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import javax.crypto.Cipher

@RunWith(AndroidJUnit4::class)
class BiometricParentalKeyDeviceTest {

    @Test
    fun permanentlyInvalidatedKeyDisablesBiometricAndDeletesStaleKey() {
        var deleted = 0
        var created = 0
        var exists = true
        val backend = object : BiometricKeyBackend {
            override fun keyExists(): Boolean = exists
            override fun ensureKeyCreated() {
                created++
                exists = true
            }
            override fun deleteKey() {
                deleted++
                exists = false
            }
            override fun initEncryptCipher(): Cipher {
                throw KeyPermanentlyInvalidatedException("New biometric enrolled")
            }
        }

        assertTrue(
            ParentalBiometricKey.decidePromptCipher(backend) ===
                ParentalBiometricKey.PromptCipherDecision.DisableBiometric,
        )

        var invalidatedCallbacks = 0
        assertNull(ParentalBiometricKey.preparePromptCipher(backend) { invalidatedCallbacks++ })
        assertEquals(1, invalidatedCallbacks)
        assertEquals(1, deleted)
        assertEquals(0, created)
        assertFalse(exists)
    }
}
