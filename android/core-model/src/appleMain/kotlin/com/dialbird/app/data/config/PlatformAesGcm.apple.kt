package com.dialbird.app.data.config

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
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

    actual fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray {
        AppleAesGcmBridge.delegate?.let { return it.seal(keyBytes, iv, plaintext) }
        return PureAes256Gcm.seal(keyBytes, iv, plaintext)
    }

    actual fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray {
        AppleAesGcmBridge.delegate?.let { return it.open(keyBytes, iv, ciphertextWithTag) }
        return PureAes256Gcm.open(keyBytes, iv, ciphertextWithTag)
    }
}
