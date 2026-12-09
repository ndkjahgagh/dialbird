package com.dialbird.app.ui

/** Converts a PIN field edit to the ASCII decimal digits used by stored PINs and pairing servers. */
internal fun String.normalizedPinOrNull(maxDigits: Int): String? = buildString {
    var index = 0
    while (index < this@normalizedPinOrNull.length) {
        val codePoint = this@normalizedPinOrNull.codePointAt(index)
        val digit = Character.digit(codePoint, 10)
        if (digit < 0 || length >= maxDigits) return null
        append('0' + digit)
        index += Character.charCount(codePoint)
    }
}
