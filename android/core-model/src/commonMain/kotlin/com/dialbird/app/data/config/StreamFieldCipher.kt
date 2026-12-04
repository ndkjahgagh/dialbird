package com.dialbird.app.data.config

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import okio.IOException

internal expect object PlatformAesGcm {
    fun randomBytes(count: Int): ByteArray
    fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray
    fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray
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
    fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray
    fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray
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
    fun seal(value: String): String {
        if (value.isEmpty()) return ""
        val iv = PlatformAesGcm.randomBytes(12)
        val sealed = PlatformAesGcm.seal(keyBytes, iv, value.encodeToByteArray())
        return PREFIX + Base64.Default.encode(iv + sealed)
    }

    companion object {
        const val PREFIX = "gdt-sealed:1:"

        @OptIn(ExperimentalEncodingApi::class)
        fun newKey(): String = Base64.Default.encode(PlatformAesGcm.randomBytes(32))

        @OptIn(ExperimentalEncodingApi::class)
        fun open(value: String, secrets: SourceSecrets): String {
            if (!value.startsWith(PREFIX)) return value
            val keyBytes = runCatching { Base64.Default.decode(secrets.streamStorageKey.trim()) }.getOrNull()
            if (keyBytes == null || keyBytes.size != 32) {
                throw IOException("Missing or invalid stream storage key; re-sync source")
            }
            val bytes = runCatching { Base64.Default.decode(value.removePrefix(PREFIX)) }.getOrNull()
                ?.takeIf { it.size > 12 + 16 }
                ?: throw IOException("Corrupted sealed stream reference")
            val iv = bytes.copyOfRange(0, 12)
            val body = bytes.copyOfRange(12, bytes.size)
            val plain = PlatformAesGcm.open(keyBytes, iv, body)
            return plain.decodeToString()
        }
    }
}
