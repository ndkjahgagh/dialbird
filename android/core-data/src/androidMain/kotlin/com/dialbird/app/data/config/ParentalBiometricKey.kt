package com.dialbird.app.data.config

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * P1-PAR-02: Binds Biometric Parental Unlock to an AndroidKeyStore AES-GCM key configured with
 * `setInvalidatedByBiometricEnrollment(true)` so any newly enrolled fingerprint/face invalidates
 * biometric unlock and forces PIN entry instead.
 */
interface BiometricKeyBackend {
    /** True when the enrolled biometric key alias exists. Must never create a key. */
    fun keyExists(): Boolean
    fun ensureKeyCreated()
    fun deleteKey()
    fun initEncryptCipher(): Cipher
}

object AndroidKeyStoreBiometricBackend : BiometricKeyBackend {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "dialbird_parental_bio_v1"

    override fun keyExists(): Boolean {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.containsAlias(KEY_ALIAS)
    }

    override fun ensureKeyCreated() {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) return
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        kg.init(builder.build())
        kg.generateKey()
    }

    override fun deleteKey() {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) {
            ks.deleteEntry(KEY_ALIAS)
        }
    }

    override fun initEncryptCipher(): Cipher {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val key = ks.getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw KeyPermanentlyInvalidatedException("Biometric parental key missing")
        val cipher = Cipher.getInstance("${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher
    }
}

object ParentalBiometricKey {
    private val CHALLENGE_BYTES = "DIALBIRD_PARENTAL_UNLOCK".toByteArray(Charsets.UTF_8)

    fun enrollOrResetKey(backend: BiometricKeyBackend = AndroidKeyStoreBiometricBackend): Boolean = runCatching {
        backend.deleteKey()
        check(!backend.keyExists()) { "Biometric parental key could not be cleared before enrollment" }
        backend.ensureKeyCreated()
        check(backend.keyExists()) { "Biometric parental key missing after enrollment" }
        backend.initEncryptCipher()
        true
    }.getOrDefault(false)

    fun deleteKey(backend: BiometricKeyBackend = AndroidKeyStoreBiometricBackend) {
        runCatching { backend.deleteKey() }
    }

    fun preparePromptCipher(
        backend: BiometricKeyBackend = AndroidKeyStoreBiometricBackend,
        onInvalidated: () -> Unit = {},
    ): Cipher? {
        return when (val decision = decidePromptCipher(backend)) {
            is PromptCipherDecision.Ready -> decision.cipher
            PromptCipherDecision.DisableBiometric -> {
                runCatching { backend.deleteKey() }
                onInvalidated()
                null
            }
            PromptCipherDecision.TransientFailure -> null
        }
    }

    sealed class PromptCipherDecision {
        data class Ready(val cipher: Cipher) : PromptCipherDecision()
        /** Key missing or permanently invalidated: biometric unlock must be turned off. */
        object DisableBiometric : PromptCipherDecision()
        /** Unexpected keystore error: fall back to PIN for this attempt only. */
        object TransientFailure : PromptCipherDecision()
    }

    /** Pure decision step for [preparePromptCipher]; never calls [BiometricKeyBackend.ensureKeyCreated]. */
    fun decidePromptCipher(backend: BiometricKeyBackend): PromptCipherDecision {
        val exists = try {
            backend.keyExists()
        } catch (_: Exception) {
            return PromptCipherDecision.TransientFailure
        }
        if (!exists) return PromptCipherDecision.DisableBiometric
        return try {
            PromptCipherDecision.Ready(backend.initEncryptCipher())
        } catch (_: KeyPermanentlyInvalidatedException) {
            PromptCipherDecision.DisableBiometric
        } catch (_: Exception) {
            PromptCipherDecision.TransientFailure
        }
    }

    fun verifyAuthenticatedCipher(cipher: Cipher?): Boolean {
        if (cipher == null) return false
        return runCatching { cipher.doFinal(CHALLENGE_BYTES).isNotEmpty() }.getOrDefault(false)
    }
}
