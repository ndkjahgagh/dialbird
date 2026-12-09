package com.dialbird.app.data.config

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import okio.IOException
import platform.posix.arc4random_buf

internal actual object PlatformAesGcm {
    @OptIn(ExperimentalForeignApi::class)
    actual fun randomBytes(count: Int): ByteArray {
        AppleAesGcmBridge.delegate?.let { return it.randomBytes(count) }
        val bytes = ByteArray(count)
        if (count > 0) {
            bytes.usePinned { pinned ->
                arc4random_buf(pinned.addressOf(0), count.convert())
            }
        }
        return bytes
    }

    actual fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        if (aad.isEmpty()) {
            AppleAesGcmBridge.delegate?.let { delegate ->
                return delegate.seal(keyBytes, iv, plaintext)
                    ?: throw IllegalStateException("AES-GCM encryption failed")
            }
        }
        return PureAes256Gcm.seal(keyBytes, iv, plaintext, aad)
    }

    actual fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray {
        if (aad.isEmpty()) {
            AppleAesGcmBridge.delegate?.let { delegate ->
                return delegate.open(keyBytes, iv, ciphertextWithTag)
                    ?: throw IOException("AES-GCM decryption/authentication failed")
            }
        }
        return PureAes256Gcm.open(keyBytes, iv, ciphertextWithTag, aad)
    }
}

actual object PlatformCrypto {
    actual fun randomBytes(count: Int): ByteArray = PlatformAesGcm.randomBytes(count)

    actual fun sealAesGcm(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray =
        PlatformAesGcm.seal(keyBytes, iv, plaintext)

    actual fun openAesGcm(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray =
        PlatformAesGcm.open(keyBytes, iv, ciphertextWithTag)

    actual fun sha256(data: ByteArray): ByteArray = PureSha256Pbkdf2.sha256(data)

    actual fun pbkdf2HmacSha256(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyBitLen: Int,
    ): ByteArray {
        val asString = password.concatToString()
        AppleAesGcmBridge.delegate?.pbkdf2HmacSha256(asString, salt, iterations, keyBitLen)?.let { return it }
        return PureSha256Pbkdf2.pbkdf2HmacSha256(password, salt, iterations, keyBitLen)
    }

    actual fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        PureSha256Pbkdf2.constantTimeEquals(a, b)

    actual fun generateUuid(): String {
        val bytes = randomBytes(16)
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
        val hex = "0123456789abcdef"
        return buildString(36) {
            for (i in 0 until 16) {
                if (i == 4 || i == 6 || i == 8 || i == 10) append('-')
                val b = bytes[i].toInt() and 0xFF
                append(hex[b ushr 4])
                append(hex[b and 0x0F])
            }
        }
    }
}
