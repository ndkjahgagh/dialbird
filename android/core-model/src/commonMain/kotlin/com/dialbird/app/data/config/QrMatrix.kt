package com.dialbird.app.data.config

/**
 * Platform-agnostic QR code matrix (`bits` stored row-major: `y * width + x`, true = dark module).
 */
class QrMatrix(
    val width: Int,
    val height: Int,
    val bits: BooleanArray,
) {
    init {
        require(width >= 0 && height >= 0) { "QrMatrix dimensions must be non-negative: ${width}x$height" }
        require(bits.size == width * height) {
            "QrMatrix bits length ${bits.size} does not match ${width}x$height"
        }
    }

    operator fun get(x: Int, y: Int): Boolean = bits[y * width + x]

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return width == other.width && height == other.height && bits.contentEquals(other.bits)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + bits.contentHashCode()
        return result
    }

    override fun toString(): String = "QrMatrix(width=$width, height=$height)"
}
