package com.dialbird.app

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PureAes256Gcm
import com.dialbird.app.data.config.PureSha256Pbkdf2
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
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

        // V2 AAD parity between javax.crypto and PureAes256Gcm
        val aad = "source-7|channel-42".encodeToByteArray()
        val jcaV2 = StreamFieldCipher(keyBase64).seal(plainText, aad)
        val v2Combined = Base64.Default.decode(jcaV2.removePrefix(StreamFieldCipher.PREFIX_V2))
        val v2Iv = v2Combined.copyOfRange(0, 12)
        val v2Body = v2Combined.copyOfRange(12, v2Combined.size)
        val pureV2Body = PureAes256Gcm.seal(rawKey, v2Iv, plainText.encodeToByteArray(), aad)
        assertArrayEquals(v2Body, pureV2Body)
        assertEquals(plainText, StreamFieldCipher.open(jcaV2, secrets, aad))
    }

    @Test
    fun pureSha256AndPbkdf2MatchJavaJcaBitForBit() {
        val sample = "Dialbird-KMP-SHA256-Test-Vector".encodeToByteArray()
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(sample), PureSha256Pbkdf2.sha256(sample))
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(sample), PlatformCrypto.sha256(sample))

        val salt = ByteArray(16) { (it * 11 + 3).toByte() }
        for (pw in listOf("1234", "Pässwörd-1234!")) {
            val jca = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(pw.toCharArray(), salt, 2000, 256)).encoded
            val pure = PureSha256Pbkdf2.pbkdf2HmacSha256(pw.toCharArray(), salt, 2000, 256)
            assertArrayEquals("Mismatch for PBKDF2 password", jca, pure)
            assertArrayEquals(jca, PlatformCrypto.pbkdf2HmacSha256(pw.toCharArray(), salt, 2000, 256))
        }
    }
}
