package com.dialbird.app.data.config

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The per-source AES key lives in the Keystore-protected credential store, outside Room. */
internal class StreamFieldCipher(encodedKey: String) {
    private val key = SecretKeySpec(Base64.getDecoder().decode(encodedKey), "AES")

    fun seal(value: String): String {
        if (value.isEmpty()) return ""
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return PREFIX + Base64.getEncoder().encodeToString(iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)))
    }

    companion object {
        const val PREFIX = "gdt-sealed:1:"
        private val random = SecureRandom()
        fun newKey(): String = Base64.getEncoder().encodeToString(ByteArray(32).also(random::nextBytes))

        fun open(value: String, secrets: SourceSecrets): String {
            if (!value.startsWith(PREFIX)) return value
            val keyBytes = runCatching { Base64.getDecoder().decode(secrets.streamStorageKey.trim()) }.getOrNull()
            if (keyBytes == null || keyBytes.size != 32) {
                throw java.io.IOException("Missing or invalid stream storage key; re-sync source")
            }
            val bytes = runCatching { Base64.getDecoder().decode(value.removePrefix(PREFIX)) }.getOrNull()
                ?.takeIf { it.size > 12 + 16 }
                ?: throw java.io.IOException("Corrupted sealed stream reference")
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, bytes, 0, 12))
                String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
            } catch (e: java.security.GeneralSecurityException) {
                throw java.io.IOException("Could not decrypt stream reference; re-sync source", e)
            }
        }
    }
}
