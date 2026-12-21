package com.dialbird.app.data.ingest

private fun singleByteTableFromHighHalf(highHalf: String): CharArray {
    require(highHalf.length == 128) { "Expected 128 high-half code points, got ${highHalf.length}" }
    return CharArray(256) { i ->
        if (i < 128) i.toChar() else highHalf[i - 128]
    }
}

private val ISO_8859_1_TABLE: CharArray by lazy { CharArray(256) { it.toChar() } }

private val ISO_8859_15_TABLE: CharArray by lazy {
    CharArray(256) { i ->
        when (i) {
            0xA4 -> '\u20AC'
            0xA6 -> '\u0160'
            0xA8 -> '\u0161'
            0xB4 -> '\u017D'
            0xB8 -> '\u017E'
            0xBC -> '\u0152'
            0xBD -> '\u0153'
            0xBE -> '\u0178'
            else -> i.toChar()
        }
    }
}

// Windows-1252 (CP1252): 0x80..0x9F differ from ISO-8859-1.
private val WINDOWS_1252_TABLE: CharArray by lazy {
    CharArray(256) { i ->
        when (i) {
            0x80 -> '\u20AC'
            0x82 -> '\u201A'
            0x83 -> '\u0192'
            0x84 -> '\u201E'
            0x85 -> '\u2026'
            0x86 -> '\u2020'
            0x87 -> '\u2021'
            0x88 -> '\u02C6'
            0x89 -> '\u2030'
            0x8A -> '\u0160'
            0x8B -> '\u2039'
            0x8C -> '\u0152'
            0x8E -> '\u017D'
            0x91 -> '\u2018'
            0x92 -> '\u2019'
            0x93 -> '\u201C'
            0x94 -> '\u201D'
            0x95 -> '\u2022'
            0x96 -> '\u2013'
            0x97 -> '\u2014'
            0x98 -> '\u02DC'
            0x99 -> '\u2122'
            0x9A -> '\u0161'
            0x9B -> '\u203A'
            0x9C -> '\u0153'
            0x9E -> '\u017E'
            0x9F -> '\u0178'
            else -> i.toChar()
        }
    }
}

// Windows-1251 (Cyrillic)
private val WINDOWS_1251_TABLE: CharArray by lazy {
    singleByteTableFromHighHalf(
        "\u0402\u0403\u201A\u0453\u201E\u2026\u2020\u2021\u20AC\u2030\u0409\u2039\u040A\u040C\u040B\u040F" +
            "\u0452\u2018\u2019\u201C\u201D\u2022\u2013\u2014\uFFFD\u2122\u0459\u203A\u045A\u045C\u045B\u045F" +
            "\u00A0\u040E\u045E\u0408\u00A4\u0490\u00A6\u00A7\u0401\u00A9\u0404\u00AB\u00AC\u00AD\u00AE\u0407" +
            "\u00B0\u00B1\u0406\u0456\u0491\u00B5\u00B6\u00B7\u0451\u2116\u0454\u00BB\u0458\u0405\u0455\u0457" +
            "\u0410\u0411\u0412\u0413\u0414\u0415\u0416\u0417\u0418\u0419\u041A\u041B\u041C\u041D\u041E\u041F" +
            "\u0420\u0421\u0422\u0423\u0424\u0425\u0426\u0427\u0428\u0429\u042A\u042B\u042C\u042D\u042E\u042F" +
            "\u0430\u0431\u0432\u0433\u0434\u0435\u0436\u0437\u0438\u0439\u043A\u043B\u043C\u043D\u043E\u043F" +
            "\u0440\u0441\u0442\u0443\u0444\u0445\u0446\u0447\u0448\u0449\u044A\u044B\u044C\u044D\u044E\u044F",
    )
}

// Windows-1250 (Central European)
private val WINDOWS_1250_TABLE: CharArray by lazy {
    singleByteTableFromHighHalf(
        "\u20AC\uFFFD\u201A\uFFFD\u201E\u2026\u2020\u2021\uFFFD\u2030\u0160\u2039\u015A\u0164\u017D\u0179" +
            "\uFFFD\u2018\u2019\u201C\u201D\u2022\u2013\u2014\uFFFD\u2122\u0161\u203A\u015B\u0165\u017E\u017A" +
            "\u00A0\u02C7\u02D8\u0141\u00A4\u0104\u00A6\u00A7\u00A8\u00A9\u015E\u00AB\u00AC\u00AD\u00AE\u017B" +
            "\u00B0\u00B1\u02DB\u0142\u00B4\u00B5\u00B6\u00B7\u00B8\u0105\u015F\u00BB\u013D\u02DD\u013E\u017C" +
            "\u0154\u00C1\u00C2\u0102\u00C4\u0139\u0106\u00C7\u010C\u00C9\u0118\u00CB\u011A\u00CD\u00CE\u010E" +
            "\u0110\u0143\u0147\u00D3\u00D4\u0150\u00D6\u00D7\u0158\u016E\u00DA\u0170\u00DC\u00DD\u0162\u00DF" +
            "\u0155\u00E1\u00E2\u0103\u00E4\u013A\u0107\u00E7\u010D\u00E9\u0119\u00EB\u011B\u00ED\u00EE\u010F" +
            "\u0111\u0144\u0148\u00F3\u00F4\u0151\u00F6\u00F7\u0159\u016F\u00FA\u0171\u00FC\u00FD\u0163\u02D9",
    )
}

// ISO-8859-2 (Central European)
private val ISO_8859_2_TABLE: CharArray by lazy {
    singleByteTableFromHighHalf(
        "\u0080\u0081\u0082\u0083\u0084\u0085\u0086\u0087\u0088\u0089\u008A\u008B\u008C\u008D\u008E\u008F" +
            "\u0090\u0091\u0092\u0093\u0094\u0095\u0096\u0097\u0098\u0099\u009A\u009B\u009C\u009D\u009E\u009F" +
            "\u00A0\u0104\u02D8\u0141\u00A4\u013D\u015A\u00A7\u00A8\u0160\u015E\u0164\u0179\u00AD\u017D\u017B" +
            "\u00B0\u0105\u02DB\u0142\u00B4\u013E\u015B\u02C7\u00B8\u0161\u015F\u0165\u017A\u02DD\u017E\u017C" +
            "\u0154\u00C1\u00C2\u0102\u00C4\u0139\u0106\u00C7\u010C\u00C9\u0118\u00CB\u011A\u00CD\u00CE\u010E" +
            "\u0110\u0143\u0147\u00D3\u00D4\u0150\u00D6\u00D7\u0158\u016E\u00DA\u0170\u00DC\u00DD\u0162\u00DF" +
            "\u0155\u00E1\u00E2\u0103\u00E4\u013A\u0107\u00E7\u010D\u00E9\u0119\u00EB\u011B\u00ED\u00EE\u010F" +
            "\u0111\u0144\u0148\u00F3\u00F4\u0151\u00F6\u00F7\u0159\u016F\u00FA\u0171\u00FC\u00FD\u0163\u02D9",
    )
}

// ISO-8859-5 (Cyrillic)
private val ISO_8859_5_TABLE: CharArray by lazy {
    CharArray(256) { i ->
        when (i) {
            in 0x00..0xA0 -> i.toChar()
            0xAD -> '\u00AD'
            0xF0 -> '\u2116'
            0xFD -> '\u00A7'
            in 0xA1..0xFF -> (0x0400 + (i - 0xA0)).toChar()
            else -> i.toChar()
        }
    }
}

// ISO-8859-7 (Greek)
private val ISO_8859_7_TABLE: CharArray by lazy {
    singleByteTableFromHighHalf(
        "\u0080\u0081\u0082\u0083\u0084\u0085\u0086\u0087\u0088\u0089\u008A\u008B\u008C\u008D\u008E\u008F" +
            "\u0090\u0091\u0092\u0093\u0094\u0095\u0096\u0097\u0098\u0099\u009A\u009B\u009C\u009D\u009E\u009F" +
            "\u00A0\u2018\u2019\u00A3\u20AC\u20AF\u00A6\u00A7\u00A8\u00A9\u037A\u00AB\u00AC\u00AD\uFFFD\u2015" +
            "\u00B0\u00B1\u00B2\u00B3\u0384\u0385\u0386\u00B7\u0388\u0389\u038A\u00BB\u038C\u00BD\u038E\u038F" +
            "\u0390\u0391\u0392\u0393\u0394\u0395\u0396\u0397\u0398\u0399\u039A\u039B\u039C\u039D\u039E\u039F" +
            "\u03A0\u03A1\uFFFD\u03A3\u03A4\u03A5\u03A6\u03A7\u03A8\u03A9\u03AA\u03AB\u03AC\u03AD\u03AE\u03AF" +
            "\u03B0\u03B1\u03B2\u03B3\u03B4\u03B5\u03B6\u03B7\u03B8\u03B9\u03BA\u03BB\u03BC\u03BD\u03BE\u03BF" +
            "\u03C0\u03C1\u03C2\u03C3\u03C4\u03C5\u03C6\u03C7\u03C8\u03C9\u03CA\u03CB\u03CC\u03CD\u03CE\uFFFD",
    )
}

// ISO-8859-8 (Hebrew)
private val ISO_8859_8_TABLE: CharArray by lazy {
    CharArray(256) { i ->
        when (i) {
            in 0x00..0xA0 -> i.toChar()
            0xAA -> '\u00D7'
            0xBA -> '\u00F7'
            0xDF -> '\u2017'
            in 0xE0..0xFA -> (0x05D0 + (i - 0xE0)).toChar()
            0xFD -> '\u200E'
            0xFE -> '\u200F'
            else -> i.toChar()
        }
    }
}

// ISO-8859-9 (Turkish / Latin-5)
private val ISO_8859_9_TABLE: CharArray by lazy {
    CharArray(256) { i ->
        when (i) {
            0xD0 -> '\u011E'
            0xDD -> '\u0130'
            0xDE -> '\u015E'
            0xF0 -> '\u011F'
            0xFD -> '\u0131'
            0xFE -> '\u015F'
            else -> i.toChar()
        }
    }
}

private val WINDOWS_1254_TABLE: CharArray by lazy {
    CharArray(256) { i ->
        when (i) {
            0x81, 0x8D, 0x8E, 0x8F, 0x90, 0x9D, 0x9E -> '\uFFFD'
            in 0x80..0x9F -> WINDOWS_1252_TABLE[i]
            else -> ISO_8859_9_TABLE[i]
        }
    }
}

// ISO-8859-6 (Arabic)
private val ISO_8859_6_TABLE: CharArray by lazy {
    CharArray(256) { i ->
        when (i) {
            in 0x00..0xA0 -> i.toChar()
            0xA4 -> '\u00A4'
            0xAC -> '\u060C'
            0xAD -> '\u00AD'
            0xBB -> '\u061B'
            0xBF -> '\u061F'
            in 0xC1..0xDA -> (0x0621 + (i - 0xC1)).toChar()
            in 0xE0..0xF2 -> (0x0640 + (i - 0xE0)).toChar()
            else -> '\uFFFD'
        }
    }
}

// KOI8-R (Russian)
private val KOI8_R_TABLE: CharArray by lazy {
    singleByteTableFromHighHalf(
        "\u2500\u2502\u250C\u2510\u2514\u2518\u251C\u2524\u252C\u2534\u253C\u2580\u2584\u2588\u258C\u2590" +
            "\u2591\u2592\u2593\u2320\u25A0\u2219\u221A\u2248\u2264\u2265\u00A0\u2321\u00B0\u00B2\u00B7\u00F7" +
            "\u2550\u2551\u2552\u0451\u2553\u2554\u2555\u2556\u2557\u2558\u2559\u255A\u255B\u255C\u255D\u255E" +
            "\u255F\u2560\u2561\u0401\u2562\u2563\u2564\u2565\u2566\u2567\u2568\u2569\u256A\u256B\u256C\u00A9" +
            "\u044E\u0430\u0431\u0446\u0434\u0435\u0444\u0433\u0445\u0438\u0439\u043A\u043B\u043C\u043D\u043E" +
            "\u043F\u044F\u0440\u0441\u0442\u0443\u0436\u0432\u044C\u044B\u0437\u0448\u044D\u0449\u0447\u044A" +
            "\u042E\u0410\u0411\u0426\u0414\u0415\u0424\u0413\u0425\u0418\u0419\u041A\u041B\u041C\u041D\u041E" +
            "\u041F\u042F\u0420\u0421\u0422\u0423\u0416\u0412\u042C\u042B\u0417\u0428\u042D\u0429\u0427\u042A",
    )
}

internal actual fun platformResolveSingleByteCharsetTable(charsetName: String): CharArray? {
    val norm = charsetName.trim().uppercase().replace('_', '-')
    return when (norm) {
        "ISO-8859-1", "ISO8859-1", "LATIN1", "LATIN-1", "US-ASCII", "ASCII" -> ISO_8859_1_TABLE
        "ISO-8859-15", "ISO8859-15", "LATIN9", "LATIN-9" -> ISO_8859_15_TABLE
        "WINDOWS-1252", "CP1252", "CP-1252", "WIN1252", "ANSI-1252" -> WINDOWS_1252_TABLE
        "WINDOWS-1251", "CP1251", "CP-1251", "WIN1251" -> WINDOWS_1251_TABLE
        "WINDOWS-1250", "CP1250", "CP-1250", "WIN1250" -> WINDOWS_1250_TABLE
        "ISO-8859-2", "ISO8859-2", "LATIN2", "LATIN-2" -> ISO_8859_2_TABLE
        "ISO-8859-5", "ISO8859-5", "CYRILLIC" -> ISO_8859_5_TABLE
        "ISO-8859-6", "ISO8859-6", "ARABIC" -> ISO_8859_6_TABLE
        "ISO-8859-7", "ISO8859-7", "GREEK", "GREEK8" -> ISO_8859_7_TABLE
        "ISO-8859-8", "ISO8859-8", "ISO-8859-8-I", "HEBREW" -> ISO_8859_8_TABLE
        "ISO-8859-9", "ISO8859-9", "LATIN5", "LATIN-5" -> ISO_8859_9_TABLE
        "WINDOWS-1254", "CP1254", "CP-1254", "WIN1254" -> WINDOWS_1254_TABLE
        "KOI8-R", "KOI8R" -> KOI8_R_TABLE
        else -> null
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
actual open class XmltvStreamParserBase actual constructor()
