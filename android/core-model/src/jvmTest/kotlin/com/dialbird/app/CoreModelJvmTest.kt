package com.dialbird.app

import com.dialbird.app.data.config.PureAes256Gcm
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class CoreModelJvmTest {

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun pureAes256GcmMatchesJavaJcaCipherBitForBit() {
        val rawKey = ByteArray(32) { ((it * 17 + 5) and 0xFF).toByte() }
        val keyBase64 = Base64.Default.encode(rawKey)
        val secrets = SourceSecrets(streamStorageKey = keyBase64)

        val plainText = "https://cdn.example.invalid/live/account_1/stream_42.ts?token=abc-123"
        val jcaSealed = StreamFieldCipher(keyBase64).seal(plainText)
        val combined = Base64.Default.decode(jcaSealed.removePrefix(StreamFieldCipher.PREFIX))
        val jcaIv = combined.copyOfRange(0, 12)
        val jcaBody = combined.copyOfRange(12, combined.size)

        // Exact ciphertext + GCM tag produced by javax.crypto matches PureAes256Gcm byte-for-byte.
        val pureBody = PureAes256Gcm.seal(rawKey, jcaIv, plainText.encodeToByteArray())
        assertArrayEquals(jcaBody, pureBody)
        assertEquals(plainText, PureAes256Gcm.open(rawKey, jcaIv, jcaBody).decodeToString())

        // PureAes256Gcm output opens cleanly under javax.crypto StreamFieldCipher.open.
        val pureEnvelope = StreamFieldCipher.PREFIX + Base64.Default.encode(jcaIv + pureBody)
        assertEquals(plainText, StreamFieldCipher.open(pureEnvelope, secrets))
    }
}
