package com.dialbird.app.data.config

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import okio.IOException

internal expect object PlatformAesGcm {
    fun randomBytes(count: Int): ByteArray
    fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray
    fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray
}

expect object PlatformCrypto {
    fun randomBytes(count: Int): ByteArray
    fun sealAesGcm(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray
    fun openAesGcm(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray
    fun sha256(data: ByteArray): ByteArray
    fun pbkdf2HmacSha256(password: CharArray, salt: ByteArray, iterations: Int, keyBitLen: Int): ByteArray
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean
    fun generateUuid(): String
}

/**
 * Optional native CryptoKit / CommonCrypto hook populated by the Apple host application at startup.
 * Falls back to [PureAes256Gcm] / [PureSha256Pbkdf2] when unset (such as inside standalone Apple tests).
 */
interface AppleAesGcmDelegate {
    fun randomBytes(count: Int): ByteArray
    fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray?
    fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray?
    fun pbkdf2HmacSha256(password: String, salt: ByteArray, iterations: Int, keyBitLen: Int): ByteArray? = null
}

object AppleAesGcmBridge {
    @kotlin.concurrent.Volatile
    internal var delegate: AppleAesGcmDelegate? = null

    fun register(delegate: AppleAesGcmDelegate?) {
        this.delegate = delegate
    }
}

/** The per-source AES key lives in the Keystore/Keychain/DPAPI-protected credential store, outside Room. */
class StreamFieldCipher @OptIn(ExperimentalEncodingApi::class) constructor(encodedKey: String) {
    @OptIn(ExperimentalEncodingApi::class)
    private val keyBytes: ByteArray = Base64.Default.decode(encodedKey.trim()).also {
        require(it.size == 32) { "Expected 32-byte AES-256 key, got ${it.size}" }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun seal(value: String, aad: ByteArray = ByteArray(0)): String {
        if (value.isEmpty()) return ""
        val iv = PlatformAesGcm.randomBytes(12)
        val sealed = PlatformAesGcm.seal(keyBytes, iv, value.encodeToByteArray(), aad)
        val prefix = if (aad.isEmpty()) PREFIX else PREFIX_V2
        return prefix + Base64.Default.encode(iv + sealed)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Throws(IOException::class, IllegalArgumentException::class)
    fun open(value: String, aad: ByteArray = ByteArray(0)): String =
        openWithKeyBytes(value = value, keyBytes = keyBytes, aad = aad)

    companion object {
        const val PREFIX = "gdt-sealed:1:"
        const val PREFIX_V2 = "gdt-sealed:2:"

        fun isSealed(value: String): Boolean = value.startsWith(PREFIX) || value.startsWith(PREFIX_V2)

        @OptIn(ExperimentalEncodingApi::class)
        fun newKey(): String = Base64.Default.encode(PlatformAesGcm.randomBytes(32))

        @OptIn(ExperimentalEncodingApi::class)
        private fun openWithKeyBytes(value: String, keyBytes: ByteArray?, aad: ByteArray): String {
            val (prefix, effectiveAad) = when {
                value.startsWith(PREFIX_V2) -> PREFIX_V2 to aad
                // Legacy v1 envelopes were always sealed without AAD.
                value.startsWith(PREFIX) -> PREFIX to ByteArray(0)
                else -> return value
            }
            if (keyBytes == null || keyBytes.size != 32) {
                throw IOException("Missing or invalid stream storage key; re-sync source")
            }
            val bytes = runCatching { Base64.Default.decode(value.removePrefix(prefix)) }.getOrNull()
                ?.takeIf { it.size > 12 + 16 }
                ?: throw IOException("Corrupted sealed stream reference")
            val iv = bytes.copyOfRange(0, 12)
            val body = bytes.copyOfRange(12, bytes.size)
            val plain = PlatformAesGcm.open(keyBytes, iv, body, effectiveAad)
            return plain.decodeToString()
        }

        @OptIn(ExperimentalEncodingApi::class)
        @Throws(IOException::class, IllegalArgumentException::class)
        fun open(value: String, secrets: SourceSecrets, aad: ByteArray = ByteArray(0)): String {
            val keyBytes = if (isSealed(value)) {
                runCatching { Base64.Default.decode(secrets.streamStorageKey.trim()) }.getOrNull()
            } else {
                null
            }
            return openWithKeyBytes(value = value, keyBytes = keyBytes, aad = aad)
        }
    }
}
