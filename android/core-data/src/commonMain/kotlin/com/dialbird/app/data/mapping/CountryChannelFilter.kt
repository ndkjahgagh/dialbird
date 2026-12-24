package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.platformCountryDisplayName

enum class CountryFilterMode {
    INCLUDE_ONLY,
    EXCLUDE_SELECTED,
    ;

    companion object {
        fun fromString(raw: String?): CountryFilterMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: INCLUDE_ONLY
    }
}

data class CountryFilterConfig(
    val allowedCountries: Set<String> = emptySet(),
    val includeUntagged: Boolean = true,
    val mode: CountryFilterMode = CountryFilterMode.INCLUDE_ONLY,
) {
    val isActive: Boolean
        get() = allowedCountries.isNotEmpty()
}

data class CountryPreset(
    val code: String,
    val label: String,
)

/**
 * Multi-signal, allocation-lean country detector and filter for IPTV channels.
 *
 * Detection order (highest confidence first):
 *  1. Regional-indicator flag emoji or country prefix/name in `rawGroup`
 *  2. Regional-indicator flag emoji or country prefix in raw `title`
 *  3. Country TLD suffix on `tvgIdLower` (e.g. `espn.us`, `tf1.fr`, `bbc1.uk`)
 *
 * Local `HDHOMERUN` OTA tuner channels always pass the country filter automatically.
 */
object CountryChannelFilter {
    const val MAX_ALLOWED_COUNTRIES = 64

    val POPULAR_COUNTRIES: List<CountryPreset> = listOf(
        CountryPreset("US", "United States (US)"),
        CountryPreset("CA", "Canada (CA)"),
        CountryPreset("UK", "United Kingdom (UK)"),
        CountryPreset("FR", "France (FR)"),
        CountryPreset("DE", "Germany (DE)"),
        CountryPreset("ES", "Spain (ES)"),
        CountryPreset("IT", "Italy (IT)"),
        CountryPreset("PT", "Portugal (PT)"),
        CountryPreset("NL", "Netherlands (NL)"),
        CountryPreset("IE", "Ireland (IE)"),
        CountryPreset("AU", "Australia (AU)"),
        CountryPreset("NZ", "New Zealand (NZ)"),
        CountryPreset("MX", "Mexico (MX)"),
        CountryPreset("BR", "Brazil (BR)"),
        CountryPreset("AR", "Argentina (AR)"),
        CountryPreset("IN", "India (IN)"),
        CountryPreset("BE", "Belgium (BE)"),
        CountryPreset("CH", "Switzerland (CH)"),
        CountryPreset("AT", "Austria (AT)"),
        CountryPreset("SE", "Sweden (SE)"),
        CountryPreset("NO", "Norway (NO)"),
        CountryPreset("DK", "Denmark (DK)"),
        CountryPreset("FI", "Finland (FI)"),
        CountryPreset("PL", "Poland (PL)"),
        CountryPreset("GR", "Greece (GR)"),
        CountryPreset("TR", "Turkey (TR)"),
        CountryPreset("JP", "Japan (JP)"),
        CountryPreset("KR", "South Korea (KR)"),
        CountryPreset("CN", "China (CN)"),
        CountryPreset("AE", "UAE (AE)"),
        CountryPreset("SA", "Saudi Arabia (SA)"),
        CountryPreset("ZA", "South Africa (ZA)"),
        CountryPreset("PH", "Philippines (PH)"),
    )

    private val PRESET_LABEL_BY_CODE: Map<String, String> = POPULAR_COUNTRIES.associate { it.code to it.label }

    private val ISO_ALIAS_TO_CODE: Map<String, String> = mapOf(
        "US" to "US", "USA" to "US",
        "UK" to "UK", "GB" to "UK", "GBR" to "UK", "ENG" to "UK",
        "CA" to "CA", "CAN" to "CA",
        "FR" to "FR", "FRA" to "FR",
        "DE" to "DE", "DEU" to "DE", "GER" to "DE",
        "ES" to "ES", "ESP" to "ES",
        "IT" to "IT", "ITA" to "IT",
        "PT" to "PT", "PRT" to "PT",
        "NL" to "NL", "NLD" to "NL",
        "IE" to "IE", "IRL" to "IE",
        "AU" to "AU", "AUS" to "AU",
        "NZ" to "NZ", "NZL" to "NZ",
        "MX" to "MX", "MEX" to "MX",
        "BR" to "BR", "BRA" to "BR",
        "AR" to "AR", "ARG" to "AR",
        "CO" to "CO", "COL" to "CO",
        "CL" to "CL", "CHL" to "CL",
        "PE" to "PE", "PER" to "PE",
        "VE" to "VE", "VEN" to "VE",
        "EC" to "EC", "ECU" to "EC",
        "DO" to "DO", "DOM" to "DO",
        "PR" to "PR", "PRI" to "PR",
        "CU" to "CU", "CUB" to "CU",
        "JM" to "JM", "JAM" to "JM",
        "IN" to "IN", "IND" to "IN",
        "PK" to "PK", "PAK" to "PK",
        "BD" to "BD", "BGD" to "BD",
        "BE" to "BE", "BEL" to "BE",
        "CH" to "CH", "CHE" to "CH", "SUI" to "CH",
        "AT" to "AT", "AUT" to "AT",
        "SE" to "SE", "SWE" to "SE",
        "NO" to "NO", "NOR" to "NO",
        "DK" to "DK", "DNK" to "DK",
        "FI" to "FI", "FIN" to "FI",
        "PL" to "PL", "POL" to "PL",
        "GR" to "GR", "GRC" to "GR",
        "TR" to "TR", "TUR" to "TR",
        "RO" to "RO", "ROU" to "RO",
        "CZ" to "CZ", "CZE" to "CZ",
        "HU" to "HU", "HUN" to "HU",
        "UA" to "UA", "UKR" to "UA",
        "RU" to "RU", "RUS" to "RU",
        "BG" to "BG", "BGR" to "BG",
        "HR" to "HR", "HRV" to "HR",
        "RS" to "RS", "SRB" to "RS",
        "SK" to "SK", "SVK" to "SK",
        "SI" to "SI", "SVN" to "SI",
        "JP" to "JP", "JPN" to "JP",
        "KR" to "KR", "KOR" to "KR",
        "CN" to "CN", "CHN" to "CN",
        "TW" to "TW", "TWN" to "TW",
        "HK" to "HK", "HKG" to "HK",
        "SG" to "SG", "SGP" to "SG",
        "MY" to "MY", "MYS" to "MY",
        "ID" to "ID", "IDN" to "ID",
        "TH" to "TH", "THA" to "TH",
        "VN" to "VN", "VNM" to "VN",
        "PH" to "PH", "PHL" to "PH",
        "AE" to "AE", "ARE" to "AE", "UAE" to "AE",
        "SA" to "SA", "SAU" to "SA", "KSA" to "SA",
        "EG" to "EG", "EGY" to "EG",
        "QA" to "QA", "QAT" to "QA",
        "KW" to "KW", "KWT" to "KW",
        "LB" to "LB", "LBN" to "LB",
        "JO" to "JO", "JOR" to "JO",
        "MA" to "MA", "MAR" to "MA",
        "DZ" to "DZ", "DZA" to "DZ",
        "TN" to "TN", "TUN" to "TN",
        "IL" to "IL", "ISR" to "IL",
        "ZA" to "ZA", "ZAF" to "ZA",
        "NG" to "NG", "NGA" to "NG",
        "KE" to "KE", "KEN" to "KE",
    )

    private val VALID_ISO_2: Set<String> = setOf("AD", "AE", "AF", "AG", "AI", "AL", "AM", "AO", "AQ", "AR", "AS", "AT", "AU", "AW", "AX", "AZ", "BA", "BB", "BD", "BE", "BF", "BG", "BH", "BI", "BJ", "BL", "BM", "BN", "BO", "BQ", "BR", "BS", "BT", "BV", "BW", "BY", "BZ", "CA", "CC", "CD", "CF", "CG", "CH", "CI", "CK", "CL", "CM", "CN", "CO", "CR", "CU", "CV", "CW", "CX", "CY", "CZ", "DE", "DJ", "DK", "DM", "DO", "DZ", "EC", "EE", "EG", "EH", "ER", "ES", "ET", "FI", "FJ", "FK", "FM", "FO", "FR", "GA", "GB", "GD", "GE", "GF", "GG", "GH", "GI", "GL", "GM", "GN", "GP", "GQ", "GR", "GS", "GT", "GU", "GW", "GY", "HK", "HM", "HN", "HR", "HT", "HU", "ID", "IE", "IL", "IM", "IN", "IO", "IQ", "IR", "IS", "IT", "JE", "JM", "JO", "JP", "KE", "KG", "KH", "KI", "KM", "KN", "KP", "KR", "KW", "KY", "KZ", "LA", "LB", "LC", "LI", "LK", "LR", "LS", "LT", "LU", "LV", "LY", "MA", "MC", "MD", "ME", "MF", "MG", "MH", "MK", "ML", "MM", "MN", "MO", "MP", "MQ", "MR", "MS", "MT", "MU", "MV", "MW", "MX", "MY", "MZ", "NA", "NC", "NE", "NF", "NG", "NI", "NL", "NO", "NP", "NR", "NU", "NZ", "OM", "PA", "PE", "PF", "PG", "PH", "PK", "PL", "PM", "PN", "PR", "PS", "PT", "PW", "PY", "QA", "RE", "RO", "RS", "RU", "RW", "SA", "SB", "SC", "SD", "SE", "SG", "SH", "SI", "SJ", "SK", "SL", "SM", "SN", "SO", "SR", "SS", "ST", "SV", "SX", "SY", "SZ", "TC", "TD", "TF", "TG", "TH", "TJ", "TK", "TL", "TM", "TN", "TO", "TR", "TT", "TV", "TW", "TZ", "UA", "UG", "UM", "US", "UY", "UZ", "VA", "VC", "VE", "VG", "VI", "VN", "VU", "WF", "WS", "YE", "YT", "ZA", "ZM", "ZW", "UK")

    // ISO-2 codes that collide heavily with generic broadcast/media tokens when used as prefixes or TLDs.
    private val AMBIGUOUS_MEDIA_ISO_2: Set<String> = setOf("TV", "SD", "FM", "AM", "AI", "CC", "DJ", "LA")

    private fun resolveDelimitedIsoCode(rawToken: String, upperToken: String): String? {
        ISO_ALIAS_TO_CODE[upperToken]?.let { return it }
        if (upperToken.length == 2 &&
            upperToken in VALID_ISO_2 &&
            upperToken !in AMBIGUOUS_MEDIA_ISO_2 &&
            rawToken == upperToken
        ) {
            return upperToken
        }
        return null
    }

    // Unambiguous codes safe to match even when separated only by a space (e.g. "US ESPN", "FR TF1").
    // Excludes common English/multilingual words like IN, IT, AT, BE, NO, DO, ME, MY, OR, AM, ID, IS, CH ("CH 7").
    private val SPACE_SAFE_PREFIX_CODES: Set<String> = setOf(
        "US", "USA", "UK", "GB", "GBR", "CA", "CAN", "FR", "FRA", "DE", "DEU", "GER",
        "ES", "ESP", "PT", "PRT", "NL", "NLD", "IE", "IRL", "AU", "AUS", "NZ", "NZL",
        "MX", "MEX", "BR", "BRA", "AR", "ARG", "CO", "COL", "CL", "CHL", "PL", "POL",
        "GR", "GRC", "TR", "TUR", "SE", "SWE", "DK", "DNK", "FI", "FIN", "CHE",
        "SUI", "JP", "JPN", "KR", "KOR", "CN", "CHN", "TW", "HK", "SG", "PH", "ZA",
        "IL", "AE", "UAE", "SA", "KSA", "EG", "RO", "CZ", "HU", "UA", "RU", "PK", "BD",
    )

    private fun isSpaceSafeToken(rawToken: String, upperToken: String): Boolean {
        if (upperToken !in SPACE_SAFE_PREFIX_CODES) return false
        // Require explicit uppercase "DE" when separated only by whitespace so titles like "De Pelicula" aren't German.
        if (upperToken == "DE" && rawToken != "DE") return false
        return true
    }

    fun isKnownCountryAlias(tokenUpper: String): Boolean = tokenUpper in ISO_ALIAS_TO_CODE

    fun countryCodeForAlias(tokenUpper: String): String? = ISO_ALIAS_TO_CODE[tokenUpper]

    fun isSpaceSafeCountryToken(rawToken: String, upperToken: String): Boolean =
        isSpaceSafeToken(rawToken, upperToken)

    fun isProtectedUsPhrase(textUpper: String): Boolean =
        PROTECTED_US_PHRASES.any { phrase ->
            textUpper == phrase ||
                (textUpper.startsWith(phrase) && !textUpper[phrase.length].isLetterOrDigit()) ||
                (textUpper.endsWith(phrase) && !textUpper[textUpper.length - phrase.length - 1].isLetterOrDigit())
        }

    // Full country names recognized at the start of rawGroup.
    private val GROUP_FULL_NAME_PREFIXES: List<Pair<String, String>> = listOf(
        "UNITED STATES" to "US",
        "UNITED KINGDOM" to "UK",
        "GREAT BRITAIN" to "UK",
        "NEW ZEALAND" to "NZ",
        "SOUTH KOREA" to "KR",
        "SOUTH AFRICA" to "ZA",
        "SAUDI ARABIA" to "SA",
        "CANADA" to "CA",
        "FRANCE" to "FR",
        "GERMANY" to "DE",
        "DEUTSCHLAND" to "DE",
        "SPAIN" to "ES",
        "ESPANA" to "ES",
        "ESPAÑA" to "ES",
        "ITALY" to "IT",
        "ITALIA" to "IT",
        "PORTUGAL" to "PT",
        "NETHERLANDS" to "NL",
        "HOLLAND" to "NL",
        "IRELAND" to "IE",
        "AUSTRALIA" to "AU",
        "MEXICO" to "MX",
        "MÉXICO" to "MX",
        "BRAZIL" to "BR",
        "BRASIL" to "BR",
        "ARGENTINA" to "AR",
        "COLOMBIA" to "CO",
        "CHILE" to "CL",
        "INDIA" to "IN",
        "PAKISTAN" to "PK",
        "BELGIUM" to "BE",
        "SWITZERLAND" to "CH",
        "AUSTRIA" to "AT",
        "SWEDEN" to "SE",
        "NORWAY" to "NO",
        "DENMARK" to "DK",
        "FINLAND" to "FI",
        "POLAND" to "PL",
        "GREECE" to "GR",
        "TURKEY" to "TR",
        "TÜRKIYE" to "TR",
        "TÜRK\u0130YE" to "TR",
        "TURKIYE" to "TR",
        "JAPAN" to "JP",
        "CHINA" to "CN",
        "PHILIPPINES" to "PH",
        "ISRAEL" to "IL",
        "EGYPT" to "EG",
    )

    private val HARD_DELIMITERS = charArrayOf('|', ':', '-', '/', '•', '·', ']', ')', '}', '>', '»', '—', '–', '_')
    private val PROTECTED_US_PHRASES = listOf("USA NETWORK", "US OPEN", "US MASTERS", "USA TODAY")

    fun normalizeCode(raw: String): String? {
        val clean = raw.trim().uppercase()
        if (clean.isEmpty()) return null
        ISO_ALIAS_TO_CODE[clean]?.let { return it }
        if (clean.length == 2 && clean in VALID_ISO_2) return clean
        return null
    }

    fun normalizeAllowedSet(raw: Collection<String>): Set<String> {
        if (raw.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        for (item in raw) {
            val code = normalizeCode(item) ?: continue
            out.add(code)
            if (out.size >= MAX_ALLOWED_COUNTRIES) break
        }
        return out
    }

    fun labelForCode(code: String): String {
        val norm = normalizeCode(code) ?: code.trim().uppercase()
        PRESET_LABEL_BY_CODE[norm]?.let { return it }
        val isoForLocale = if (norm == "UK") "GB" else norm
        val display = platformCountryDisplayName(isoForLocale)
        return if (display.isNotEmpty() && !display.equals(isoForLocale, ignoreCase = true)) {
            "$display ($norm)"
        } else {
            norm
        }
    }

    /** Returns `true` if [channel] should be kept under [config]. */
    fun matches(
        channel: ChannelEntity,
        config: CountryFilterConfig,
        sourceType: String? = null,
        groupCountry: String? = null,
        hasGroupCountry: Boolean = false,
    ): Boolean {
        if (!config.isActive) return true
        // Channels of the user's own tuner always belong to the user's own country.
        if (sourceType == SourceType.HDHOMERUN.name || sourceType == SourceType.JELLYFIN_LIVE.name) return true
        // Dispatcharr is the single source of truth for its lineup; never country-filter it.
        if (sourceType == SourceType.DISPATCHARR.name) return true
        val detected = if (hasGroupCountry) {
            groupCountry ?: detectFromTitle(channel.title) ?: detectFromTvgId(channel.tvgIdLower)
        } else {
            detectCountry(channel)
        }
        return when (config.mode) {
            CountryFilterMode.INCLUDE_ONLY -> {
                if (detected != null) {
                    detected in config.allowedCountries
                } else {
                    config.includeUntagged
                }
            }
            CountryFilterMode.EXCLUDE_SELECTED -> {
                if (detected != null) {
                    detected !in config.allowedCountries
                } else {
                    true
                }
            }
        }
    }

    /** Detects a normalized 2-letter country code (e.g. `"US"`, `"UK"`, `"FR"`) or `null` if untagged. */
    fun detectCountry(channel: ChannelEntity): String? {
        detectFromGroup(channel.rawGroup)?.let { return it }
        detectFromTitle(channel.title)?.let { return it }
        detectFromTvgId(channel.tvgIdLower)?.let { return it }
        return null
    }

    /** Tallies detected country codes across [channels], sorted by channel count descending. */
    fun discoverCatalogCountries(channels: List<ChannelEntity>): List<Pair<String, Int>> {
        if (channels.isEmpty()) return emptyList()
        val counts = HashMap<String, Int>(32)
        for (ch in channels) {
            if (ch.visibility != "visible") continue
            val code = detectCountry(ch) ?: continue
            counts[code] = (counts[code] ?: 0) + 1
        }
        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }
    }

    private val REGIONAL_GROUP_PREFIXES: Set<String> = setOf("INT", "EU", "AM", "AS", "AF")
    private val GENERIC_NON_COUNTRY_TAGS: Set<String> = setOf(
        "4K", "UHD", "FHD", "HD", "SD", "HQ", "RAW", "VIP", "HEVC",
        "60FPS", "50FPS", "30FPS", "1080P", "720P", "2160P", "3840P",
        "EN", "ENG", "EU", "NA", "PPV", "LIVE", "NEXT", "PRIME", "SLING", "NOW", "TV",
    )

    private fun skipRegionalGroupPrefix(rawGroup: String): String? {
        val trimmed = rawGroup.trimStart()
        val n = trimmed.length
        var start = 0
        while (start < n && !trimmed[start].isLetterOrDigit()) start++
        var end = start
        while (end < n && trimmed[end].isLetter()) end++
        val token = if (end in (start + 2)..(start + 3)) trimmed.substring(start, end).uppercase() else return null
        if (token !in REGIONAL_GROUP_PREFIXES) return null
        var sep = end
        while (sep < n && trimmed[sep] == ' ') sep++
        if (sep >= n || (trimmed[sep] != '|' && trimmed[sep] != ':')) return null
        val rest = trimmed.substring(sep + 1).trimStart { it.isWhitespace() || it == '|' || it == ':' }
        return rest
    }

    /** True when [rawTitle] carries a leading prefix tag (known country or unknown like `SW|`, `DSTV:`), excluding tier/quality prefixes. */
    fun hasLeadingPrefixTag(rawTitle: String): Boolean {
        val trimmed = rawTitle.trimStart()
        if (trimmed.isEmpty()) return false
        if (leadingFlagEmojiEndIndex(trimmed) > 0) return true
        val delimIdx = trimmed.indexOfAny(charArrayOf('|', ':'))
        if (delimIdx in 2..6) {
            val delim = trimmed[delimIdx]
            val head = trimmed.substring(0, delimIdx).trim()
            if (head.isNotEmpty() && head.all { it.isLetterOrDigit() || it == '-' || it == '.' }) {
                val headUpper = head.uppercase()
                if (headUpper !in GENERIC_NON_COUNTRY_TAGS) {
                    val isTag = if (delim == '|') {
                        head.any(Char::isLetter)
                    } else {
                        resolveDelimitedIsoCode(head, headUpper) != null
                    }
                    if (isTag) return true
                }
            }
        }
        return stripLeadingCountryPrefix(trimmed) != trimmed
    }

    /** 3.8.0 group country detection preserved for [ChannelFeedKeys] previous-key matching. */
    internal fun detectFromGroupLegacy380(rawGroup: String): String? {
        val trimmed = rawGroup.trim()
        if (trimmed.isEmpty()) return null
        detectLeadingFlagEmoji(trimmed)?.let { return it }
        extractLeadingPrefixCode(trimmed, allowSpaceDelimiter = true)?.let { return it }
        val upper = stripLeadingDecorators(trimmed).uppercase()
        for ((name, code) in GROUP_FULL_NAME_PREFIXES) {
            if (upper.startsWith(name)) {
                val nextIdx = name.length
                if (nextIdx == upper.length || !upper[nextIdx].isLetterOrDigit()) {
                    return code
                }
            }
        }
        return null
    }

    fun detectFromGroup(rawGroup: String): String? {
        val trimmed = rawGroup.trim()
        if (trimmed.isEmpty()) return null
        detectLeadingFlagEmoji(trimmed)?.let { return it }
        val afterRegion = skipRegionalGroupPrefix(trimmed)
        if (afterRegion != null) {
            if (afterRegion.isEmpty()) return null
            detectLeadingFlagEmoji(afterRegion)?.let { return it }
            extractLeadingPrefixCode(afterRegion, allowSpaceDelimiter = true)?.let { return it }
            val upper = stripLeadingDecorators(afterRegion).uppercase()
            for ((name, code) in GROUP_FULL_NAME_PREFIXES) {
                if (upper.startsWith(name)) {
                    val nextIdx = name.length
                    if (nextIdx == upper.length || !upper[nextIdx].isLetterOrDigit()) {
                        return code
                    }
                }
            }
            // Never fall back to AS (American Samoa) or AF (Afghanistan) when a regional prefix has no country.
            return null
        }
        return detectFromGroupLegacy380(trimmed)
    }

    fun detectFromTitle(rawTitle: String): String? {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) return null
        detectLeadingFlagEmoji(trimmed)?.let { return it }
        extractLeadingPrefixCode(trimmed, allowSpaceDelimiter = true)?.let { return it }
        return null
    }

    fun detectFromTvgId(tvgIdLower: String): String? {
        val clean = tvgIdLower.trim()
        if (clean.length < 4) return null
        val dotIdx = clean.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx >= clean.length - 1) return null
        var suffix = clean.substring(dotIdx + 1)
        // Strip trailing digits such as ".us2" or ".uk1"
        while (suffix.isNotEmpty() && suffix.last().isDigit()) {
            suffix = suffix.dropLast(1)
        }
        if (suffix.length !in 2..3) return null
        val up = suffix.uppercase()
        ISO_ALIAS_TO_CODE[up]?.let { return it }
        return if (up.length == 2 && up in VALID_ISO_2 && up !in AMBIGUOUS_MEDIA_ISO_2) up else null
    }

    /**
     * Strips a leading country tag/flag prefix (e.g. `"US| ESPN"`, `"[UK] BBC One"`, `"🇺🇸 NBC"`, `"FR - TF1"`)
     * for [TitleOptimizer] while preserving the underlying channel name.
     */
    fun stripLeadingCountryPrefix(rawTitle: String): String {
        var s = rawTitle.trimStart()
        if (s.isEmpty()) return rawTitle
        // 1. Strip leading flag emoji pair (2 regional indicator codepoints = 4 UTF-16 chars)
        val flagEnd = leadingFlagEmojiEndIndex(s)
        if (flagEnd > 0) {
            s = trimLeadingSeparators(s.substring(flagEnd))
        }
        if (s.isEmpty()) return rawTitle
        // 2. Strip optional bracketed prefix like "[US]", "(UK)", "{FR}" or delimited "US| ", "UK: ", "CA - ", "EN/US | "
        val stripped = stripOneCountryTokenPrefix(s)
        return stripped.ifBlank { rawTitle }
    }

    private fun stripOneCountryTokenPrefix(input: String): String {
        val n = input.length
        var i = 0
        // Bracketed form: [US], (UK), {FR}
        if (i < n && (input[i] == '[' || input[i] == '(' || input[i] == '{')) {
            val closeChar = when (input[i]) {
                '[' -> ']'
                '(' -> ')'
                else -> '}'
            }
            val closeIdx = input.indexOf(closeChar, i + 1)
            if (closeIdx in (i + 2)..(i + 8)) {
                val rawInner = input.substring(i + 1, closeIdx).trim()
                val rawToken = rawInner.substringAfterLast('/').trim()
                val token = rawToken.uppercase()
                if (resolveDelimitedIsoCode(rawToken, token) != null || token == "EN" || token == "ENG") {
                    val rest = trimLeadingSeparators(input.substring(closeIdx + 1))
                    if (rest.isNotEmpty()) return rest
                }
            }
        }
        val upperInput = input.uppercase()
        for (phrase in PROTECTED_US_PHRASES) {
            if (upperInput.startsWith(phrase)) {
                val endIdx = phrase.length
                if (endIdx == upperInput.length || !upperInput[endIdx].isLetterOrDigit()) {
                    return input
                }
            }
        }
        // Unbracketed prefix: "US| ...", "USA - ...", "EN/US | ...", "EU/UK: ...", "FR: ...", "US ESPN"
        while (i < n && input[i].isLetter()) i++
        if (i in 2..3) {
            var rawToken = input.substring(0, i)
            var token = rawToken.uppercase()
            var nextPos = i
            // Handle compound non-country prefixes like "EN/US", "ENG-US", or "EU/UK" without overwriting "US-CA"
            if (nextPos + 2 < n && (input[nextPos] == '/' || input[nextPos] == '-')) {
                var j = nextPos + 1
                while (j < n && input[j].isLetter()) j++
                val secondRaw = input.substring(nextPos + 1, j)
                val second = secondRaw.uppercase()
                if ((token == "EN" || token == "ENG" || token == "EU") && resolveDelimitedIsoCode(secondRaw, second) != null) {
                    rawToken = secondRaw
                    token = second
                    nextPos = j
                }
            }
            if (resolveDelimitedIsoCode(rawToken, token) != null) {
                var sepPos = nextPos
                while (sepPos < n && input[sepPos] == ' ') sepPos++
                val hasHardDelim = sepPos < n && input[sepPos] in HARD_DELIMITERS
                val hasSpaceOnly = nextPos < n && input[nextPos] == ' ' && !hasHardDelim
                if (hasHardDelim) {
                    if (input[sepPos] == '-' && sepPos == nextPos && rawToken != token &&
                        input.getOrNull(sepPos + 1)?.isWhitespace() == false
                    ) return input
                    val rest = trimLeadingSeparators(input.substring(sepPos + 1))
                    if (rest.isNotEmpty()) return rest
                } else if (hasSpaceOnly && rawToken.length == 2 && rawToken == token && isSpaceSafeToken(rawToken, token)) {
                    val rest = input.substring(sepPos).trimStart()
                    if (rest.isNotEmpty()) return rest
                }
            }
        }
        return input
    }

    private fun trimLeadingSeparators(s: String): String {
        var idx = 0
        while (idx < s.length && (s[idx].isWhitespace() || s[idx] in HARD_DELIMITERS)) {
            idx++
        }
        return s.substring(idx)
    }

    private fun stripLeadingDecorators(s: String): String {
        var idx = 0
        while (idx < s.length && !s[idx].isLetterOrDigit()) {
            idx++
        }
        return s.substring(idx)
    }

    private fun regionalIndicatorOffsetAt(text: String, index: Int): Int? {
        if (index + 1 >= text.length || text[index] != '\uD83C') return null
        val low = text[index + 1].code
        return if (low in 0xDDE6..0xDDFF) low - 0xDDE6 else null
    }

    private fun detectLeadingFlagEmoji(text: String): String? {
        var idx = 0
        while (idx < text.length && text[idx].isWhitespace()) idx++
        val off1 = regionalIndicatorOffsetAt(text, idx) ?: return null
        val off2 = regionalIndicatorOffsetAt(text, idx + 2) ?: return null
        val c1 = Char('A'.code + off1)
        val c2 = Char('A'.code + off2)
        return normalizeCode("$c1$c2")
    }

    private fun leadingFlagEmojiEndIndex(text: String): Int {
        var idx = 0
        while (idx < text.length && text[idx].isWhitespace()) idx++
        if (regionalIndicatorOffsetAt(text, idx) == null) return 0
        if (regionalIndicatorOffsetAt(text, idx + 2) == null) return 0
        return idx + 4
    }

    private fun extractLeadingPrefixCode(text: String, allowSpaceDelimiter: Boolean): String? {
        val n = text.length
        var start = 0
        // Skip optional leading brackets/stars/bullets (e.g. "[US]", "(UK)", "{FR}", "★ US |")
        while (start < n && !text[start].isLetterOrDigit()) {
            start++
        }
        if (start >= n) return null
        var end = start
        while (end < n && text[end].isLetter()) end++
        val len = end - start
        if (len !in 2..3) return null
        var rawToken = text.substring(start, end)
        var token = rawToken.uppercase()
        var after = end
        // Support compound non-country prefixes like "EN/US | SPORTS" or "EU/UK: NEWS" without breaking "US-CA"
        if (after + 2 < n && (text[after] == '/' || text[after] == '-')) {
            var j = after + 1
            while (j < n && text[j].isLetter()) j++
            val secondLen = j - (after + 1)
            if (secondLen in 2..3) {
                val secondRaw = text.substring(after + 1, j)
                val second = secondRaw.uppercase()
                if ((token == "EN" || token == "ENG" || token == "EU") && resolveDelimitedIsoCode(secondRaw, second) != null) {
                    rawToken = secondRaw
                    token = second
                    after = j
                }
            }
        }
        // Ambiguous provider prefixes. Explicit flags, full names and ISO suffixes still work.
        if (after < n && (token == "NA" || token == "AR")) return null
        val mapped = resolveDelimitedIsoCode(rawToken, token) ?: return null
        if (after == n) {
            // Standalone country group name like "US" or "UK" or "FR"
            return if (isSpaceSafeToken(rawToken, token) || start > 0) mapped else null
        }
        val nextChar = text[after]
        if (nextChar == '-' && rawToken != token && text.getOrNull(after + 1)?.isWhitespace() == false) return null
        if (nextChar in HARD_DELIMITERS) return mapped
        if (nextChar == ' ') {
            var scan = after + 1
            while (scan < n && text[scan] == ' ') scan++
            if (scan < n && text[scan] in HARD_DELIMITERS) return mapped
            if (allowSpaceDelimiter && rawToken == token && isSpaceSafeToken(rawToken, token) && scan < n) {
                return mapped
            }
        }
        return null
    }
}
