package com.dialbird.app.data.config

internal actual fun platformDecimalDigitOrNull(ch: Char): Int? {
    val c = ch.code
    return when (c) {
        in 0x0030..0x0039 -> c - 0x0030 // ASCII 0-9
        in 0x0660..0x0669 -> c - 0x0660 // Arabic-Indic
        in 0x06F0..0x06F9 -> c - 0x06F0 // Extended Arabic-Indic / Persian
        in 0x07C0..0x07C9 -> c - 0x07C0 // NKo
        in 0x0966..0x096F -> c - 0x0966 // Devanagari
        in 0x09E6..0x09EF -> c - 0x09E6 // Bengali
        in 0x0A66..0x0A6F -> c - 0x0A66 // Gurmukhi
        in 0x0AE6..0x0AEF -> c - 0x0AE6 // Gujarati
        in 0x0B66..0x0B6F -> c - 0x0B66 // Oriya
        in 0x0BE6..0x0BEF -> c - 0x0BE6 // Tamil
        in 0x0C66..0x0C6F -> c - 0x0C66 // Telugu
        in 0x0CE6..0x0CEF -> c - 0x0CE6 // Kannada
        in 0x0D66..0x0D6F -> c - 0x0D66 // Malayalam
        in 0x0DE6..0x0DEF -> c - 0x0DE6 // Sinhala
        in 0x0E50..0x0E59 -> c - 0x0E50 // Thai
        in 0x0ED0..0x0ED9 -> c - 0x0ED0 // Lao
        in 0x0F20..0x0F29 -> c - 0x0F20 // Tibetan
        in 0x1040..0x1049 -> c - 0x1040 // Myanmar
        in 0x17E0..0x17E9 -> c - 0x17E0 // Khmer
        in 0x1810..0x1819 -> c - 0x1810 // Mongolian
        in 0xFF10..0xFF19 -> c - 0xFF10 // Fullwidth CJK
        else -> null
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class LanTvCloneClientBase actual constructor()

/** Transport and decoded limits are deliberately distinct for an escaped clone response. */
object AppleCloneLimits {
    val responseBytes: Int get() = LanTvCloneClient.MAX_RESPONSE_BYTES
    val backupBytes: Int get() = ConfigBackupCodec.MAX_BACKUP_BYTES
}
