package com.dialbird.app.data.config

import okio.IOException

/**
 * Pure-Kotlin NIST FIPS-197 (AES-256) + SP 800-38D (GCM, 128-bit tag, 96-bit IV) fallback used on
 * Apple targets when no native Swift CryptoKit delegate is registered (e.g. standalone K/N tests)
 * or when a legacy [AppleAesGcmDelegate] without [AppleAesGcmAadDelegate] receives non-empty AAD.
 */
internal object PureAes256Gcm {
    private val SBOX = intArrayOf(
        0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
        0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
        0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
        0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
        0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
        0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
        0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
        0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
        0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
        0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
        0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
        0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
        0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
        0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
        0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
        0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16,
    )

    private val RCON = intArrayOf(0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40)

    private fun expandKey256(key: ByteArray): IntArray {
        require(key.size == 32) { "Expected 32-byte AES-256 key" }
        val w = IntArray(60)
        for (i in 0 until 8) {
            w[i] = ((key[4 * i].toInt() and 0xFF) shl 24) or
                ((key[4 * i + 1].toInt() and 0xFF) shl 16) or
                ((key[4 * i + 2].toInt() and 0xFF) shl 8) or
                (key[4 * i + 3].toInt() and 0xFF)
        }
        for (i in 8 until 60) {
            var temp = w[i - 1]
            if (i % 8 == 0) {
                temp = ((temp shl 8) or (temp ushr 24))
                temp = ((SBOX[(temp ushr 24) and 0xFF] shl 24) or
                    (SBOX[(temp ushr 16) and 0xFF] shl 16) or
                    (SBOX[(temp ushr 8) and 0xFF] shl 8) or
                    SBOX[temp and 0xFF]) xor (RCON[i / 8 - 1] shl 24)
            } else if (i % 8 == 4) {
                temp = ((SBOX[(temp ushr 24) and 0xFF] shl 24) or
                    (SBOX[(temp ushr 16) and 0xFF] shl 16) or
                    (SBOX[(temp ushr 8) and 0xFF] shl 8) or
                    SBOX[temp and 0xFF])
            }
            w[i] = w[i - 8] xor temp
        }
        return w
    }

    private fun xtime(b: Int): Int {
        val mask = -((b ushr 7) and 1)
        return ((b shl 1) xor (0x1b and mask)) and 0xFF
    }

    private fun encryptBlock(w: IntArray, input: ByteArray): ByteArray {
        val s = IntArray(16) { input[it].toInt() and 0xFF }
        return try {
            addRoundKey(s, w, 0)
            for (round in 1 until 14) {
                for (i in 0 until 16) s[i] = SBOX[s[i]]
                shiftRows(s)
                mixColumns(s)
                addRoundKey(s, w, round * 4)
            }
            for (i in 0 until 16) s[i] = SBOX[s[i]]
            shiftRows(s)
            addRoundKey(s, w, 14 * 4)
            ByteArray(16) { s[it].toByte() }
        } finally {
            s.fill(0)
        }
    }

    private fun addRoundKey(s: IntArray, w: IntArray, offset: Int) {
        for (c in 0 until 4) {
            val kw = w[offset + c]
            s[4 * c] = s[4 * c] xor ((kw ushr 24) and 0xFF)
            s[4 * c + 1] = s[4 * c + 1] xor ((kw ushr 16) and 0xFF)
            s[4 * c + 2] = s[4 * c + 2] xor ((kw ushr 8) and 0xFF)
            s[4 * c + 3] = s[4 * c + 3] xor (kw and 0xFF)
        }
    }

    private fun shiftRows(s: IntArray) {
        val t1 = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t1
        val t2a = s[2]; val t2b = s[6]; s[2] = s[10]; s[6] = s[14]; s[10] = t2a; s[14] = t2b
        val t3 = s[15]; s[15] = s[11]; s[11] = s[7]; s[7] = s[3]; s[3] = t3
    }

    private fun mixColumns(s: IntArray) {
        for (c in 0 until 4) {
            val i = 4 * c
            val a0 = s[i]; val a1 = s[i + 1]; val a2 = s[i + 2]; val a3 = s[i + 3]
            val t = a0 xor a1 xor a2 xor a3
            s[i] = a0 xor t xor xtime(a0 xor a1)
            s[i + 1] = a1 xor t xor xtime(a1 xor a2)
            s[i + 2] = a2 xor t xor xtime(a2 xor a3)
            s[i + 3] = a3 xor t xor xtime(a3 xor a0)
        }
    }

    private fun gfMul(x: ByteArray, h: ByteArray): ByteArray {
        val z = ByteArray(16)
        val v = h.copyOf()
        try {
            for (i in 0 until 128) {
                val bitMask = -((x[i ushr 3].toInt() ushr (7 - (i and 7))) and 1)
                for (j in 0 until 16) {
                    z[j] = (z[j].toInt() xor (v[j].toInt() and bitMask)).toByte()
                }
                val lsbMask = -(v[15].toInt() and 1)
                var carry = 0
                for (j in 0 until 16) {
                    val b = v[j].toInt() and 0xFF
                    v[j] = ((b ushr 1) or carry).toByte()
                    carry = (b and 1) shl 7
                }
                v[0] = (v[0].toInt() xor (0xE1 and lsbMask)).toByte()
            }
            return z
        } finally {
            v.fill(0)
        }
    }

    private fun ghash(h: ByteArray, aad: ByteArray, data: ByteArray): ByteArray {
        var y = ByteArray(16)
        val lenBlock = ByteArray(16)
        try {
            fun updateBlocks(src: ByteArray) {
                var offset = 0
                while (offset < src.size) {
                    val len = minOf(16, src.size - offset)
                    for (i in 0 until len) {
                        y[i] = (y[i].toInt() xor src[offset + i].toInt()).toByte()
                    }
                    val next = gfMul(y, h)
                    y.fill(0)
                    y = next
                    offset += 16
                }
            }
            updateBlocks(aad)
            updateBlocks(data)
            val aadBits = aad.size.toLong() * 8L
            val dataBits = data.size.toLong() * 8L
            for (i in 0 until 8) {
                lenBlock[i] = ((aadBits ushr (56 - i * 8)) and 0xFFL).toByte()
                lenBlock[8 + i] = ((dataBits ushr (56 - i * 8)) and 0xFFL).toByte()
            }
            updateBlocks(lenBlock)
            return y
        } finally {
            lenBlock.fill(0)
        }
    }

    private fun gctr(w: IntArray, icb: ByteArray, input: ByteArray): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        val out = ByteArray(input.size)
        val cb = icb.copyOf()
        try {
            var offset = 0
            while (offset < input.size) {
                val stream = encryptBlock(w, cb)
                try {
                    val len = minOf(16, input.size - offset)
                    for (i in 0 until len) {
                        out[offset + i] = (input[offset + i].toInt() xor stream[i].toInt()).toByte()
                    }
                } finally {
                    stream.fill(0)
                }
                offset += 16
                // inc32 on last 4 bytes big-endian
                for (k in 15 downTo 12) {
                    val next = (cb[k].toInt() and 0xFF) + 1
                    cb[k] = next.toByte()
                    if ((next and 0x100) == 0) break
                }
            }
            return out
        } finally {
            cb.fill(0)
        }
    }

    private fun initialCounter(iv: ByteArray): ByteArray {
        require(iv.size == 12) { "Expected 12-byte GCM IV" }
        return ByteArray(16).also { j0 ->
            iv.copyInto(j0, 0, 0, 12)
            j0[15] = 1
        }
    }

    private fun inc32Copy(j0: ByteArray): ByteArray = j0.copyOf().also { cb ->
        for (k in 15 downTo 12) {
            val next = (cb[k].toInt() and 0xFF) + 1
            cb[k] = next.toByte()
            if ((next and 0x100) == 0) break
        }
    }

    fun seal(keyBytes: ByteArray, iv: ByteArray, plaintext: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        val w = expandKey256(keyBytes)
        var h: ByteArray? = null
        var j0: ByteArray? = null
        var icb: ByteArray? = null
        var s: ByteArray? = null
        var tagMask: ByteArray? = null
        try {
            h = encryptBlock(w, ByteArray(16))
            j0 = initialCounter(iv)
            icb = inc32Copy(j0)
            val ciphertext = gctr(w, icb, plaintext)
            s = ghash(h, aad, ciphertext)
            tagMask = gctr(w, j0, s)
            val out = ByteArray(ciphertext.size + tagMask.size)
            ciphertext.copyInto(out, 0)
            tagMask.copyInto(out, ciphertext.size)
            return out
        } finally {
            w.fill(0)
            h?.fill(0)
            j0?.fill(0)
            icb?.fill(0)
            s?.fill(0)
            tagMask?.fill(0)
        }
    }

    fun open(keyBytes: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        require(keyBytes.size == 32) { "Expected 32-byte AES-256 key" }
        require(iv.size == 12) { "Expected 12-byte GCM IV" }
        if (ciphertextWithTag.size < 16) {
            throw IOException("Corrupted sealed stream reference")
        }
        val cipherLen = ciphertextWithTag.size - 16
        val ciphertext = ciphertextWithTag.copyOfRange(0, cipherLen)
        val tag = ciphertextWithTag.copyOfRange(cipherLen, ciphertextWithTag.size)
        val w = expandKey256(keyBytes)
        var h: ByteArray? = null
        var j0: ByteArray? = null
        var icb: ByteArray? = null
        var s: ByteArray? = null
        var tagMask: ByteArray? = null
        try {
            h = encryptBlock(w, ByteArray(16))
            j0 = initialCounter(iv)
            s = ghash(h, aad, ciphertext)
            tagMask = gctr(w, j0, s)
            var diff = 0
            for (i in 0 until 16) {
                diff = diff or (tag[i].toInt() xor tagMask[i].toInt())
            }
            if (diff != 0) {
                throw IOException("Could not decrypt stream reference; re-sync source")
            }
            icb = inc32Copy(j0)
            return gctr(w, icb, ciphertext)
        } finally {
            w.fill(0)
            h?.fill(0)
            j0?.fill(0)
            icb?.fill(0)
            s?.fill(0)
            tagMask?.fill(0)
        }
    }
}
