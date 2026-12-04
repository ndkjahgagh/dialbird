package com.dialbird.app.data.config

import okio.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal actual object PlatformAesGcm {
    private val random = SecureRandom()

    actual fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    actual fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(plaintext)
    }

    actual fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray =
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.doFinal(ciphertextWithTag)
        } catch (e: GeneralSecurityException) {
            throw IOException("Could not decrypt stream reference; re-sync source", e)
        }
}
