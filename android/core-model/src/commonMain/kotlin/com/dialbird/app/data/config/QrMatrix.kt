package com.dialbird.app.data.config

/**
 * Platform-agnostic QR code matrix (`bits` stored row-major: `y * width + x`, true = dark module).
 */
class QrMatrix private constructor(
    val width: Int,
    val height: Int,
    private val rawBits: BooleanArray,
    @Suppress("UNUSED_PARAMETER") validated: Boolean,
) {
    constructor(
        width: Int,
        height: Int,
        bits: BooleanArray,
    ) : this(
        width = width,
        height = height,
        rawBits = validateAndCopy(width, height, bits),
        validated = true,
    )

    /** Returns a defensive copy of the backing row-major matrix; prefer indexed [get] inside pixel loops. */
    val bits: BooleanArray
        get() = rawBits.copyOf()

    operator fun get(x: Int, y: Int): Boolean {
        require(x in 0 until width && y in 0 until height) {
            "QrMatrix coordinates ($x, $y) out of bounds for ${width}x$height"
        }
        return rawBits[y * width + x]
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return width == other.width && height == other.height && rawBits.contentEquals(other.rawBits)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + rawBits.contentHashCode()
        return result
    }

    override fun toString(): String = "QrMatrix(width=$width, height=$height)"

    companion object {
        private fun validateAndCopy(width: Int, height: Int, bits: BooleanArray): BooleanArray {
            require(width >= 0 && height >= 0) { "QrMatrix dimensions must be non-negative: ${width}x$height" }
            val expectedSize = width.toLong() * height.toLong()
            require(bits.size.toLong() == expectedSize) {
                "QrMatrix bits length ${bits.size} does not match ${width}x$height"
            }
            return bits.copyOf()
        }
    }
}
