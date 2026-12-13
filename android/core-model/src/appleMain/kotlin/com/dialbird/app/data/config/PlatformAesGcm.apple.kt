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
        require(count >= 0) { "count must be non-negative, got $count" }
        AppleAesGcmBridge.delegate?.let { delegate ->
            val out = delegate.randomBytes(count)
            check(out.size == count) {
                "AppleAesGcmDelegate.randomBytes($count) returned ${out.size} bytes"
            }
            return out
        }
        val bytes = ByteArray(count)
        if (count > 0) {
            bytes.usePinned { pinned ->
                arc4random_buf(pinned.addressOf(0), count.convert())
            }
        }
        return bytes
    }

    actual fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        require(keyBytes.size == 32) { "Expected 32-byte AES-256 key, got ${keyBytes.size}" }
        require(iv.size == 12) { "Expected 12-byte GCM IV, got ${iv.size}" }
        val delegate = AppleAesGcmBridge.delegate
        if (delegate is AppleAesGcmAadDelegate) {
            val out = delegate.sealWithAad(keyBytes, iv, plaintext, aad)
                ?: throw IllegalStateException("AES-GCM encryption failed")
            check(out.size == plaintext.size + 16) {
                "AppleAesGcmAadDelegate.sealWithAad returned ${out.size} bytes, expected ${plaintext.size + 16}"
            }
            return out
        }
        if (aad.isEmpty() && delegate != null) {
            val out = delegate.seal(keyBytes, iv, plaintext)
                ?: throw IllegalStateException("AES-GCM encryption failed")
            check(out.size == plaintext.size + 16) {
                "AppleAesGcmDelegate.seal returned ${out.size} bytes, expected ${plaintext.size + 16}"
            }
            return out
        }
        return PureAes256Gcm.seal(keyBytes, iv, plaintext, aad)
    }

    actual fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray {
        require(keyBytes.size == 32) { "Expected 32-byte AES-256 key, got ${keyBytes.size}" }
        require(iv.size == 12) { "Expected 12-byte GCM IV, got ${iv.size}" }
        if (ciphertextWithTag.size < 16) {
            throw IOException("Corrupted sealed stream reference")
        }
        val delegate = AppleAesGcmBridge.delegate
        if (delegate is AppleAesGcmAadDelegate) {
            val out = delegate.openWithAad(keyBytes, iv, ciphertextWithTag, aad)
                ?: throw IOException("AES-GCM decryption/authentication failed")
            check(out.size == ciphertextWithTag.size - 16) {
                "AppleAesGcmAadDelegate.openWithAad returned ${out.size} bytes, expected ${ciphertextWithTag.size - 16}"
            }
            return out
        }
        if (aad.isEmpty() && delegate != null) {
            val out = delegate.open(keyBytes, iv, ciphertextWithTag)
                ?: throw IOException("AES-GCM decryption/authentication failed")
            check(out.size == ciphertextWithTag.size - 16) {
                "AppleAesGcmDelegate.open returned ${out.size} bytes, expected ${ciphertextWithTag.size - 16}"
            }
            return out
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

    actual fun sealAesGcmWithAad(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray =
        PlatformAesGcm.seal(keyBytes, iv, plaintext, aad)

    actual fun openAesGcmWithAad(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray): ByteArray =
        PlatformAesGcm.open(keyBytes, iv, ciphertextWithTag, aad)

    actual fun sha256(data: ByteArray): ByteArray = PureSha256Pbkdf2.sha256(data)

    actual fun pbkdf2HmacSha256(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyBitLen: Int,
    ): ByteArray {
        require(iterations > 0) { "iterations must be positive" }
        require(keyBitLen > 0 && keyBitLen % 8 == 0) { "keyBitLen must be positive and byte-aligned" }
        val expectedLen = keyBitLen / 8
        AppleAesGcmBridge.delegate?.let { delegate ->
            val asString = password.concatToString()
            delegate.pbkdf2HmacSha256(asString, salt, iterations, keyBitLen)?.let { dk ->
                check(dk.size == expectedLen) {
                    "AppleAesGcmDelegate.pbkdf2HmacSha256 returned ${dk.size} bytes, expected $expectedLen"
                }
                return dk
            }
        }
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
