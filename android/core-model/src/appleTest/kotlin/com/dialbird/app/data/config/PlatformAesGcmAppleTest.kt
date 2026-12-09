package com.dialbird.app.data.config

import okio.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PlatformAesGcmAppleTest {

    @Test
    fun delegateReturningNullFailsClosedOnSealAndOpen() {
        val delegate = object : AppleAesGcmDelegate {
            override fun randomBytes(count: Int): ByteArray = ByteArray(count) { 1 }
            override fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray? = null
            override fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray? = null
        }
        AppleAesGcmBridge.register(delegate)
        try {
            val key = ByteArray(32) { it.toByte() }
            val iv = ByteArray(12) { it.toByte() }
            assertFailsWith<IllegalStateException> {
                PlatformCrypto.sealAesGcm(key, iv, "secret".encodeToByteArray())
            }
            assertFailsWith<IOException> {
                PlatformCrypto.openAesGcm(key, iv, ByteArray(32))
            }
        } finally {
            AppleAesGcmBridge.register(null)
        }

        // Restoring null delegate falls back to PureAes256Gcm cleanly.
        val key = ByteArray(32) { it.toByte() }
        val iv = ByteArray(12) { it.toByte() }
        val ct = PlatformCrypto.sealAesGcm(key, iv, "hello".encodeToByteArray())
        assertEquals("hello", PlatformCrypto.openAesGcm(key, iv, ct).decodeToString())
    }
}
