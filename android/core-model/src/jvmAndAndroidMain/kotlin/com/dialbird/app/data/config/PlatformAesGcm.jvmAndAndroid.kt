package com.dialbird.app.data.config

import okio.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal actual object PlatformAesGcm {
    private val random = SecureRandom()
    private val cipherLocal = ThreadLocal.withInitial { Cipher.getInstance("AES/GCM/NoPadding") }

    actual fun randomBytes(count: Int): ByteArray {
        require(count >= 0) { "count must be non-negative, got $count" }
        return ByteArray(count).also(random::nextBytes)
    }

    actual fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        require(keyBytes.size == 32) { "Expected 32-byte AES-256 key, got ${keyBytes.size}" }
        require(iv.size == 12) { "Expected 12-byte GCM IV, got ${iv.size}" }
        val cipher = cipherLocal.get()
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    actual fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray {
        require(keyBytes.size == 32) { "Expected 32-byte AES-256 key, got ${keyBytes.size}" }
        require(iv.size == 12) { "Expected 12-byte GCM IV, got ${iv.size}" }
        return try {
            val cipher = cipherLocal.get()
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            if (aad.isNotEmpty()) cipher.updateAAD(aad)
            cipher.doFinal(ciphertextWithTag)
        } catch (e: GeneralSecurityException) {
            throw IOException("Could not decrypt stream reference; re-sync source", e)
        }
    }
}

actual object PlatformCrypto {
    actual fun randomBytes(count: Int): ByteArray = PlatformAesGcm.randomBytes(count)

    actual fun sealAesGcm(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray =
        PlatformAesGcm.seal(keyBytes, iv, plaintext)

    actual fun openAesGcm(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray =
        PlatformAesGcm.open(keyBytes, iv, ciphertextWithTag)

    actual fun sealAesGcmWithAad(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray =
        PlatformAesGcm.seal(keyBytes, iv, plaintext, aad)

    actual fun openAesGcmWithAad(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray =
        PlatformAesGcm.open(keyBytes, iv, ciphertextWithTag, aad)

    actual fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    actual fun pbkdf2HmacSha256(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyBitLen: Int,
    ): ByteArray {
        require(iterations > 0) { "iterations must be positive" }
        require(keyBitLen > 0 && keyBitLen % 8 == 0) { "keyBitLen must be positive and byte-aligned" }
        val spec = PBEKeySpec(password, salt, iterations, keyBitLen)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    actual fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    actual fun generateUuid(): String = UUID.randomUUID().toString()
}
