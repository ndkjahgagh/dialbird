package com.dialbird.app.data.config

import okio.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
            // Legacy AppleAesGcmDelegate without AAD support falls back to PureAes256Gcm when AAD is non-empty.
            val aad = "src_1|ch_1".encodeToByteArray()
            val ct = PlatformAesGcm.seal(key, iv, "hello-aad".encodeToByteArray(), aad)
            assertEquals("hello-aad", PlatformAesGcm.open(key, iv, ct, aad).decodeToString())
        } finally {
            AppleAesGcmBridge.register(null)
        }

        // Restoring null delegate falls back to PureAes256Gcm cleanly.
        val key = ByteArray(32) { it.toByte() }
        val iv = ByteArray(12) { it.toByte() }
        val ct = PlatformCrypto.sealAesGcm(key, iv, "hello".encodeToByteArray())
        assertEquals("hello", PlatformCrypto.openAesGcm(key, iv, ct).decodeToString())
    }

    @Test
    fun aadDelegateHandlesV2AadAndRejectsInvalidLengths() {
        var sealWithAadCalls = 0
        var openWithAadCalls = 0
        val aadDelegate = object : AppleAesGcmAadDelegate {
            override fun randomBytes(count: Int): ByteArray = ByteArray(count) { 7 }
            override fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray? =
                error("legacy seal should not be called when AppleAesGcmAadDelegate is registered")
            override fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray? =
                error("legacy open should not be called when AppleAesGcmAadDelegate is registered")
            override fun sealWithAad(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray? {
                sealWithAadCalls++
                return PureAes256Gcm.seal(keyBytes, iv, plaintext, aad)
            }
            override fun openWithAad(
                keyBytes: ByteArray,
                iv: ByteArray,
                ciphertextWithTag: ByteArray,
                aad: ByteArray,
            ): ByteArray? {
                openWithAadCalls++
                return runCatching { PureAes256Gcm.open(keyBytes, iv, ciphertextWithTag, aad) }.getOrNull()
            }
            override fun pbkdf2HmacSha256(password: String, salt: ByteArray, iterations: Int, keyBitLen: Int): ByteArray? =
                PureSha256Pbkdf2.pbkdf2HmacSha256(password.toCharArray(), salt, iterations, keyBitLen)
        }
        AppleAesGcmBridge.register(aadDelegate)
        try {
            val key = ByteArray(32) { (it + 3).toByte() }
            val iv = ByteArray(12) { (it + 9).toByte() }
            val aad = "src_9|ch_42".encodeToByteArray()

            val ct = PlatformAesGcm.seal(key, iv, "v2-payload".encodeToByteArray(), aad)
            assertEquals("v2-payload", PlatformAesGcm.open(key, iv, ct, aad).decodeToString())
            assertEquals(1, sealWithAadCalls)
            assertEquals(1, openWithAadCalls)
            assertFailsWith<IOException> {
                PlatformAesGcm.open(key, iv, ct, "wrong-aad".encodeToByteArray())
            }
            assertEquals(2, openWithAadCalls)

            // Enforce strict key/IV/count/PBKDF2 input validation.
            assertFailsWith<IllegalArgumentException> { PlatformCrypto.randomBytes(-1) }
            assertFailsWith<IllegalArgumentException> { PlatformAesGcm.seal(ByteArray(16), iv, ByteArray(4), aad) }
            assertFailsWith<IllegalArgumentException> { PlatformAesGcm.seal(key, ByteArray(8), ByteArray(4), aad) }
            assertFailsWith<IllegalArgumentException> { PlatformAesGcm.open(ByteArray(24), iv, ct, aad) }
            assertFailsWith<IllegalArgumentException> { PlatformAesGcm.open(key, ByteArray(16), ct, aad) }
            assertFailsWith<IllegalArgumentException> {
                PlatformCrypto.pbkdf2HmacSha256("pw".toCharArray(), ByteArray(8), iterations = 0, keyBitLen = 256)
            }
            assertFailsWith<IllegalArgumentException> {
                PlatformCrypto.pbkdf2HmacSha256("pw".toCharArray(), ByteArray(8), iterations = 10, keyBitLen = 13)
            }
        } finally {
            AppleAesGcmBridge.register(null)
        }

        // Delegate returning truncated randomBytes / PBKDF2 / ciphertext must fail closed via check().
        val badLengthDelegate = object : AppleAesGcmAadDelegate {
            override fun randomBytes(count: Int): ByteArray = ByteArray(maxOf(0, count - 1))
            override fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray? = ByteArray(4)
            override fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray? = ByteArray(0)
            override fun sealWithAad(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray? =
                ByteArray(4)
            override fun openWithAad(
                keyBytes: ByteArray,
                iv: ByteArray,
                ciphertextWithTag: ByteArray,
                aad: ByteArray,
            ): ByteArray? = ByteArray(1)
            override fun pbkdf2HmacSha256(password: String, salt: ByteArray, iterations: Int, keyBitLen: Int): ByteArray? =
                ByteArray(4)
        }
        AppleAesGcmBridge.register(badLengthDelegate)
        try {
            val key = ByteArray(32) { it.toByte() }
            val iv = ByteArray(12) { it.toByte() }
            assertFailsWith<IllegalStateException> { PlatformCrypto.randomBytes(16) }
            assertFailsWith<IllegalStateException> { PlatformAesGcm.seal(key, iv, "abc".encodeToByteArray(), ByteArray(0)) }
            assertFailsWith<IllegalStateException> { PlatformAesGcm.open(key, iv, ByteArray(32), ByteArray(0)) }
            assertFailsWith<IllegalStateException> {
                PlatformCrypto.pbkdf2HmacSha256("pw".toCharArray(), ByteArray(8), iterations = 10, keyBitLen = 256)
            }
        } finally {
            AppleAesGcmBridge.register(null)
        }
        assertTrue(PlatformCrypto.randomBytes(0).isEmpty())
    }
}
