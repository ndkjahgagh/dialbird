package com.dialbird.app.data.config

/**
 * Pure-Kotlin SHA-256, HMAC-SHA256, and PBKDF2-HMAC-SHA256 (RFC 6234 / RFC 2104 / RFC 8018)
 * used on Apple targets as fallback when native delegates are not registered.
 */
internal object PureSha256Pbkdf2 {
    private val K = intArrayOf(
        0x428a2f98, 0x71374491, -0x4a3f0431, -0x164a245b, 0x3956c25b, 0x59f111f1, -0x6dc07d5c, -0x54e3a12b,
        -0x27f85568, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, -0x7f214e02, -0x6423f959, -0x3e640e8c,
        -0x1b64963f, -0x1041b87a, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        -0x67c1aeae, -0x57ce3993, -0x4ffcd838, -0x40a68039, -0x391ff40d, -0x2a586eb9, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, -0x7e3d36d2, -0x6d8dd37b,
        -0x5d40175f, -0x57e599b5, -0x3db47490, -0x3893ae5d, -0x2e6d17e7, -0x2966f9dc, -0x0bf1ca7b, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, -0x7b3787ec, -0x7338fdf8, -0x6f410006, -0x5baf9315, -0x41065c09, -0x398e870e,
    )

    private val H0 = intArrayOf(
        0x6a09e667, -0x4498517b, 0x3c6ef372, -0x5ab00ac6,
        0x510e527f, -0x64fa9774, 0x1f83d9ab, 0x5be0cd19,
    )

    fun sha256(data: ByteArray): ByteArray {
        val bitLen = data.size.toLong() * 8L
        val padZeroCount = ((56 - (data.size + 1) % 64) + 64) % 64
        val padded = ByteArray(data.size + 1 + padZeroCount + 8)
        data.copyInto(padded, 0)
        padded[data.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[padded.size - 8 + i] = ((bitLen ushr (56 - i * 8)) and 0xFFL).toByte()
        }

        val h = H0.copyOf()
        val w = IntArray(64)
        var off = 0
        while (off < padded.size) {
            for (t in 0 until 16) {
                val base = off + t * 4
                w[t] = ((padded[base].toInt() and 0xFF) shl 24) or
                    ((padded[base + 1].toInt() and 0xFF) shl 16) or
                    ((padded[base + 2].toInt() and 0xFF) shl 8) or
                    (padded[base + 3].toInt() and 0xFF)
            }
            for (t in 16 until 64) {
                val wm15 = w[t - 15]
                val s0 = wm15.rotateRight(7) xor wm15.rotateRight(18) xor (wm15 ushr 3)
                val wm2 = w[t - 2]
                val s1 = wm2.rotateRight(17) xor wm2.rotateRight(19) xor (wm2 ushr 10)
                w[t] = w[t - 16] + s0 + w[t - 7] + s1
            }

            var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]
            var e = h[4]; var f = h[5]; var g = h[6]; var hv = h[7]
            for (t in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = hv + s1 + ch + K[t] + w[t]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj
                hv = g; g = f; f = e; e = d + temp1
                d = c; c = b; b = a; a = temp1 + temp2
            }
            h[0] += a; h[1] += b; h[2] += c; h[3] += d
            h[4] += e; h[5] += f; h[6] += g; h[7] += hv
            off += 64
        }

        return ByteArray(32).also { out ->
            for (i in 0 until 8) {
                val v = h[i]
                out[i * 4] = (v ushr 24).toByte()
                out[i * 4 + 1] = (v ushr 16).toByte()
                out[i * 4 + 2] = (v ushr 8).toByte()
                out[i * 4 + 3] = v.toByte()
            }
        }
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val blockKey = ByteArray(64)
        val normKey = if (key.size > 64) sha256(key) else key
        normKey.copyInto(blockKey, 0)
        val ipad = ByteArray(64 + data.size)
        val opad = ByteArray(64 + 32)
        for (i in 0 until 64) {
            val b = blockKey[i].toInt() and 0xFF
            ipad[i] = (b xor 0x36).toByte()
            opad[i] = (b xor 0x5c).toByte()
        }
        data.copyInto(ipad, 64)
        val inner = sha256(ipad)
        inner.copyInto(opad, 64)
        return sha256(opad)
    }

    fun pbkdf2HmacSha256(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyBitLen: Int,
    ): ByteArray {
        require(iterations > 0) { "iterations must be positive" }
        require(keyBitLen > 0 && keyBitLen % 8 == 0) { "keyBitLen must be byte-aligned" }
        val dkLen = keyBitLen / 8
        val passwordBytes = encodeUtf8Zeroable(password)
        return try {
            val hLen = 32
            val blockCount = (dkLen + hLen - 1) / hLen
            val dk = ByteArray(blockCount * hLen)
            val blockInput = ByteArray(salt.size + 4)
            salt.copyInto(blockInput, 0)
            for (blockIndex in 1..blockCount) {
                blockInput[salt.size] = (blockIndex ushr 24).toByte()
                blockInput[salt.size + 1] = (blockIndex ushr 16).toByte()
                blockInput[salt.size + 2] = (blockIndex ushr 8).toByte()
                blockInput[salt.size + 3] = blockIndex.toByte()

                var u = hmacSha256(passwordBytes, blockInput)
                val t = u.copyOf()
                for (iter in 1 until iterations) {
                    u = hmacSha256(passwordBytes, u)
                    for (j in 0 until hLen) {
                        t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                    }
                }
                t.copyInto(dk, (blockIndex - 1) * hLen)
            }
            if (dk.size == dkLen) dk else dk.copyOf(dkLen)
        } finally {
            passwordBytes.fill(0)
        }
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    private fun encodeUtf8Zeroable(chars: CharArray): ByteArray {
        val raw = ByteArray(chars.size * 3 + 3)
        var outIdx = 0
        var i = 0
        while (i < chars.size) {
            val ch = chars[i]
            val code = ch.code
            when {
                code < 0x80 -> raw[outIdx++] = code.toByte()
                code < 0x800 -> {
                    raw[outIdx++] = (0xC0 or (code ushr 6)).toByte()
                    raw[outIdx++] = (0x80 or (code and 0x3F)).toByte()
                }
                ch.isHighSurrogate() && i + 1 < chars.size && chars[i + 1].isLowSurrogate() -> {
                    val cp = 0x10000 + ((code - 0xD800) shl 10) + (chars[i + 1].code - 0xDC00)
                    raw[outIdx++] = (0xF0 or (cp ushr 18)).toByte()
                    raw[outIdx++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                    raw[outIdx++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                    raw[outIdx++] = (0x80 or (cp and 0x3F)).toByte()
                    i++
                }
                ch.isSurrogate() -> {
                    // Replace unpaired surrogate with U+FFFD (EF BF BD) without heap-allocating String
                    raw[outIdx++] = 0xEF.toByte()
                    raw[outIdx++] = 0xBF.toByte()
                    raw[outIdx++] = 0xBD.toByte()
                }
                else -> {
                    raw[outIdx++] = (0xE0 or (code ushr 12)).toByte()
                    raw[outIdx++] = (0x80 or ((code ushr 6) and 0x3F)).toByte()
                    raw[outIdx++] = (0x80 or (code and 0x3F)).toByte()
                }
            }
            i++
        }
        val trimmed = raw.copyOf(outIdx)
        raw.fill(0)
        return trimmed
    }
}
