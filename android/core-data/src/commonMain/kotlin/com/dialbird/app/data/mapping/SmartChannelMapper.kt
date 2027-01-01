package com.dialbird.app.data.mapping

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DedupRow
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.player.VerifiedStreamStats
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.sports.UserMarketPrefs
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.StoredStreamHeaders
import com.dialbird.app.data.UnicodeTextUtils
import com.dialbird.app.data.platformNormalizeNfc
import com.dialbird.app.data.platformNormalizeNfkd
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.toLocalDateTime

data class ClassificationOutcome(
    val visibility: String, // "visible" | "hidden_pool" | "dropped"
    val bucket: String,
)

data class NormalizedEpgIdentity(
    val countryCode: String?,
    val baseKey: String,
    val qualifiedKey: String?,
)

data class MappedChannelCandidate(
    val streamRef: String,
    val tvgId: String,
    val tvgName: String,
    val title: String,
    val rawGroup: String,
    val channelNumber: Int?,
    val logoUrl: String,
    val hasCatchup: Boolean = false,
    val catchupType: String = "",
    val catchupDays: Int = 0,
    val catchupSource: String = "",
    val streamUserAgent: String = "",
    val streamReferer: String = "",
    val addedEpochSec: Long = 0L,
    val sortOrder: Int = 0,
    val identityKey: String = "",
    val drmScheme: String = "",
    val drmLicenseRef: String = "",
    /** M3U `tvg-shift` (per entry, else the `#EXTM3U` header default) in minutes; applied as a guide display offset. */
    val tvgShiftMinutes: Int = 0,
    /** M3U `catchup-correction` in minutes; applied to archive/catch-up request times. */
    val catchupCorrectionMinutes: Int = 0,
    /** Extra per-entry request headers (`Cookie`, `Origin`) from `#EXTVLCOPT`, `cookies=` or `|Cookie=&Origin=` suffixes. */
    val streamHeaders: Map<String, String> = emptyMap(),
    /** Provider-declared adult flag (e.g. Xtream `is_adult=1`). */
    val isAdult: Boolean = false,
    /** Explicit provider declaration that catch-up/archive is disabled on this channel (T02). */
    val catchupDisabled: Boolean = false,
)

object SmartChannelMapper {

    private val SUPERSCRIPT_MAP: Map<Char, Char> = mapOf(
        '\u00A0' to ' ',
        'ᴿ' to 'R', 'ᴬ' to 'A', 'ᵂ' to 'W', 'ᴴ' to 'H', 'ᴰ' to 'D', 'ᵁ' to 'U', 'ᴾ' to 'P',
        'ᵀ' to 'T', 'ᴱ' to 'E', 'ᴮ' to 'B', 'ᴳ' to 'G', 'ᴵ' to 'I', 'ᴶ' to 'J', 'ᴷ' to 'K',
        'ᴸ' to 'L', 'ᴹ' to 'M', 'ᴺ' to 'N', 'ᴼ' to 'O', 'ᶜ' to 'C', 'ᶦ' to 'I', 'ᵗ' to 'T',
        'ʸ' to 'Y', 'ᶠ' to 'F', 'ᵖ' to 'P', 'ˢ' to 'S', 'ᵃ' to 'A', 'ᵇ' to 'B', 'ᵈ' to 'D',
        'ᵉ' to 'E', 'ᵍ' to 'G', 'ʰ' to 'H', 'ʲ' to 'J', 'ᵏ' to 'K', 'ˡ' to 'L', 'ᵐ' to 'M',
        'ⁿ' to 'N', 'ᵒ' to 'O', 'ʳ' to 'R', 'ᵘ' to 'U', 'ᵛ' to 'V', 'ʷ' to 'W', 'ˣ' to 'X',
        'ᶻ' to 'Z',
        '⁰' to '0', '¹' to '1', '²' to '2', '³' to '3', '⁴' to '4',
        '⁵' to '5', '⁶' to '6', '⁷' to '7', '⁸' to '8', '⁹' to '9',
        '\u272A' to ' ',
        '\u24E7' to ' ',
        '\u2503' to '|',
    )

    private val MULTI_SPACE_RE = Regex("""\s+""")
    private val GROUP_SUFFIX_RE = Regex(
        """(?:\s+(?:RAW|60FPS|30FPS|HD|FHD|UHD|4K|HEVC|VIP))+$""",
        RegexOption.IGNORE_CASE,
    )
    private val XTREAM_LIVE_EXT_RE = Regex("""^xtream:live:(\d+)\.[a-z0-9]+$""", RegexOption.IGNORE_CASE)
    private val HIGH_FPS_TOKENS = listOf("60FPS", "60 FPS", "UHD", "3840P", "2160P", "FHD")
    private val UHD_WORD_RE = Regex("""\b(?:4K|UHD|3840P|2160P?)(?:50|60)?\b""")
    private val FHD_NETWORK_FALLBACK_GROUPS = setOf("US| CBS NETWORK", "US| NBC NETWORK")

    private val VISIBLE_CABLE_GROUP_MAP_RAW = mapOf(
        "US | Sport" to "US Sports",
        "US | Sports" to "US Sports",
        "US | Entertaintment" to "US Entertainment",
        "US | Entertainment" to "US Entertainment",
        "US | News" to "US News",
        "US | Movies" to "US Movies",
        "US | Documentaries" to "US Documentaries",
        "US | Kids" to "US Kids",
        "US| SPORTS NETWORK" to "US Sports",
        "US| MAX ESPN HD/RAW 60FPS" to "US Sports",
        "US| RSN" to "US Sports",
        "US| REGIONAL SPORTS" to "US Sports",
        "US| REGIONAL SPORTS NETWORK" to "US Sports",
        "US| BALLY SPORTS" to "US Sports",
        "US| BALLY SPORTS NETWORK" to "US Sports",
        "US| FANDUEL SPORTS" to "US Sports",
        "US| FANDUEL SPORTS NETWORK" to "US Sports",
        "US| NBC SPORTS" to "US Sports",
        "US| NBC SPORTS NETWORK" to "US Sports",
        "US| CBS SPORTS" to "US Sports",
        "US| CBS SPORTS NETWORK" to "US Sports",
        "US| FOX SPORTS" to "US Sports",
        "US| FOX SPORTS NETWORK" to "US Sports",
        "US| YES NETWORK" to "US Sports",
        "US| NESN" to "US Sports",
        "US| MASN" to "US Sports",
        "US| MSG NETWORK" to "US Sports",
        "US| MARQUEE SPORTS" to "US Sports",
        "US | RSN" to "US Sports",
        "US | Regional Sports" to "US Sports",
        "US| ENTERTAINMENT" to "US Entertainment",
        "US| NEWS NETWORK" to "US News",
        "US| MOVIES NETWORK" to "US Movies",
        "US| CINEMANIA HOLLYWOOD" to "US Movies",
        "US| HBO MAX NETWORK" to "US Movies",
        "US| KIDS NETWORK" to "US Kids",
        "US| DISNEY+ NETWORK" to "US Kids",
        "US| DOCUMENTARIES" to "US Documentaries",
        "|US| SPORTS" to "US Sports",
        "|US| SLING SPORTS" to "US Sports",
        "|US| SLING FILMRISE" to "US Entertainment",
        "|US| PRIME SPORTS" to "US Sports",
        "|US| FANDUEL SPORTS" to "US Sports",
        "|US| BALLY SPORTS" to "US Sports",
        "|US| TENNIS PLUS" to "US Sports",
        "|US| F1" to "US Sports",
        "|US| WWE" to "US Sports",
        "|US| ENTERTAINMENT" to "US Entertainment",
        "|US| METV" to "US Entertainment",
        "|US| NEWS" to "US News",
        "|US| MOVIES CHANNELS" to "US Movies",
        "|US| DOCUMENTARY" to "US Documentaries",
        "|US| KIDS NETWORK" to "US Kids",
    )
    private val VISIBLE_CABLE_GROUP_MAP_NORM: Map<String, String> =
        VISIBLE_CABLE_GROUP_MAP_RAW.entries.associate { normGroupKey(it.key) to it.value }

    private val UHD_4K_MIXED_GROUPS_NORM = setOf(
        "4K UHD 3840P", "4K UHD", "UHD 4K", "4K| UHD 3840P",
        "US| 4K UHD 3840P", "US| 4K UHD", "4K | UHD", "|4K| UHD 3840P",
    )

    private val US_BROADCAST_GROUPS_NORM = setOf(
        "US | ABC", "US | CBS", "US | FOX", "US | NBC", "US | CW & PBS",
        "US | All Locals (Backup)", "US | Locals",
        "US| ABC NETWORK", "US| CBS NETWORK", "US| FOX NETWORK", "US| NBC NETWORK",
        "US| CW/MY NETWORK", "US| PBS NETWORK", "US| TV CITY RAW 60FPS",
        "|US| LOCAL", "|US| LOCAL - ABC", "|US| LOCAL - CBS", "|US| LOCAL - NBC",
        "|US| LOCAL - FOX", "|US| LOCAL - MISC", "|US| LOCAL - PBS",
    ).map(::normGroupKey).toSet()

    private val MIXED_US_TV_GROUPS_NORM = setOf(
        "US| TV RAW 60FPS", "US| PRIME", "|US| USA 60 FPS", "|US| SLING", "|US| PRIME LIVE",
    ).map(::normGroupKey).toSet()

    private val NFL_TEAMS_LINEAR_GROUPS_NORM = setOf("|US| NFL TEAMS", "US| NFL TEAMS")
    private val EVENT_3840P_GROUPS_NORM = setOf("|US| EVENT 3840P", "US| EVENT 3840P")
    private val TEAM_FEED_GROUPS_NORM = setOf(
        "|US| NBA TEAM", "US| NBA TEAM",
        "|US| NHL TEAM", "US| NHL TEAM",
        "|US| MLB TEAMS", "US| MLB TEAMS",
    ).map(::normGroupKey).toSet()

    private val LIVE_EVENT_GROUPS_NORM = setOf(
        "|US| SEC NETWORK+", "US| SEC NETWORK+", "|US| SEC PLUS", "US| SEC PLUS",
        "|US| BTN+", "US| BTN+", "|US| BTN PLUS", "US| BTN PLUS",
        "|US| ESPN+ DAILY UPDATED", "US| ESPN+ DAILY UPDATED", "|US| ESPN PLUS", "US| ESPN PLUS",
        "|US| DISNEY + PPV", "US| DISNEY + PPV", "|US| DISNEY PLUS PPV", "US| DISNEY PLUS PPV",
        "|US| DISNEY+ PPV", "US| DISNEY+ PPV", "|UK| DISNEY+ SPORTS EVENTS", "UK| DISNEY+ SPORTS EVENTS",
        "|US| AMAZON PRIME EVENTS", "US| AMAZON PRIME EVENTS",
        "|US| AMAZON PRIME EVENTS B", "US| AMAZON PRIME EVENTS B",
        "|CA| AMAZON PRIME EVENTS", "CA| AMAZON PRIME EVENTS",
        "|CA| AMAZON PRIME EVENTS B", "CA| AMAZON PRIME EVENTS B",
        "|CA| AMAZON PRIME PPV", "CA| AMAZON PRIME PPV",
        "|UK| AMAZON PRIME EVENTS", "UK| AMAZON PRIME EVENTS",
        "|US| PEACOCK", "US| PEACOCK", "|US| PEACOCK PPV", "US| PEACOCK PPV",
        "|US| PARAMOUNT+ EVENT", "US| PARAMOUNT+ EVENT", "|US| PARAMOUNT+ US", "US| PARAMOUNT+ US",
        "|US| PARAMOUNT PPV", "US| PARAMOUNT PPV", "|US| MAX SPORT", "US| MAX SPORT",
        "|UK| HBO MAX / TNT EVENT", "UK| HBO MAX / TNT EVENT",
        "|US| FOX ONE SPORTS PPV", "US| FOX ONE SPORTS PPV",
        "|US| VICTORY+ PPV", "US| VICTORY+ PPV",
        "|US| NCAAF", "US| NCAAF", "|US| NCAAB", "US| NCAAB", "|US| NCAAW B", "US| NCAAW B",
        "|US| NFL", "US| NFL", "|US| NBA PPV", "US| NBA PPV", "|US| NHL", "US| NHL",
        "|US| MLB", "US| MLB", "|US| MILB", "US| MILB", "|US| WNBA", "US| WNBA",
        "|US| TENNIS PPV", "US| TENNIS PPV", "|US| UFC", "US| UFC",
        "|US| BOXING", "US| BOXING", "|US| PAY PER VIEW", "US| PAY PER VIEW",
        "|US| PPV EVENTS", "US| PPV EVENTS", "|US| SLING PPV", "US| SLING PPV",
        "|US| DAZN", "US| DAZN", "|US| DAZN EVENT", "US| DAZN EVENT",
        "|US| FLO SPORTS", "US| FLO SPORTS", "|US| FLO FLSP", "US| FLO FLSP",
        "|US| FLO RUSH", "US| FLO RUSH", "|US| FLOSPORTS TV", "US| FLOSPORTS TV",
        "|US| SUPER LEAGUE +", "US| SUPER LEAGUE +", "|US| TRILLER TV", "US| TRILLER TV",
        "|US| DIRTVISION", "US| DIRTVISION", "|US| CLUBBER", "US| CLUBBER",
        "|US| WORLD FOOTBALL EVENTS", "US| WORLD FOOTBALL EVENTS",
        "|US| MLS PPV", "US| MLS PPV", "|US| EXTRA EVENTS", "US| EXTRA EVENTS",
        "|US| NETFLIX EVENT", "US| NETFLIX EVENT", "|US| UEFA EUROPA LEAGUE", "US| UEFA EUROPA LEAGUE",
        "|PPV| ALL PPV EVENT", "PPV| ALL PPV EVENT", "|UK| LIVE EVENT", "UK| LIVE EVENT",
        "|UK| PPV UFC", "UK| PPV UFC", "|UK| OXING EVENT", "UK| OXING EVENT",
        "|UK| DAZN EVENT", "UK| DAZN EVENT", "|UK| DAZN PPV", "UK| DAZN PPV",
        "|UK| SKY SPORT + PPV", "UK| SKY SPORT + PPV", "|UK| SKY SPORTS + PPV B", "UK| SKY SPORTS + PPV B",
        "|UK| TNT SPORTS EVENT", "UK| TNT SPORTS EVENT", "|UK| DISCOVERY PPV", "UK| DISCOVERY PPV",
        "|UK| EPL PREMIER LEAGUE", "UK| EPL PREMIER LEAGUE",
        "|UK| EFL CHAMPION SHIP PPV", "UK| EFL CHAMPION SHIP PPV",
        "|UK| SUPER LEAGUE + EVENT", "UK| SUPER LEAGUE + EVENT",
        "|CA| TSN+ EVENT", "CA| TSN+ EVENT", "|CA| TSN+ PPV", "CA| TSN+ PPV",
        "|CA| SN+ EVENT", "CA| SN+ EVENT", "|CA| DAZN PPV", "CA| DAZN PPV",
        "|CA| DAZN EVENT PPV", "CA| DAZN EVENT PPV", "|CA| FUBO SPORT PPV", "CA| FUBO SPORT PPV",
        "|CA| AHL PPV", "CA| AHL PPV", "|CA| CFL PPV", "CA| CFL PPV",
        "|CA| NFL PPV", "CA| NFL PPV", "|CA| HOCKY PPV", "CA| HOCKY PPV",
        "|EN| STAN EVENTS", "EN| STAN EVENTS",
        "US| ESPN+ PPV VIP", "US| ESPN PLAY", "US| PARAMOUNT+ PPV",
        "US| PARAMOUNT+ PPV RAW", "US| PARAMOUNT+ PPV VIP", "US| BTN+ PPV", "US| B1G+ PPV",
        "US| NFL PACKAGE", "US| NCAAF PACKAGE", "US| NCAAB PACKAGE",
        "US| NBA PACKAGE", "US| NHL PACKAGE", "US| MLB PACKAGE",
        "US| MILB TV PPV", "US| WNBA PACKAGE", "US| MLS PPV VIP",
        "US| DAZN PPV", "US| DIRTVISION PPV", "US| MAX PPV", "US| B/R MAX SPORTS PPV",
        "US| APPLE TV F1 PPV", "US| TENNIS CHANNEL PLUS", "US| FLO COLLEGE PPV",
        "US| FLO RACING PPV", "US| FITE TV PPV", "US| NETFLIX PPV",
        "NA| PPV & LIVE EVENTS", "NA| HOCKEY LEAGUE",
    ).map(::normGroupKey).toSet()

    private val HIDDEN_UK_CA_SPORTS_GROUPS_NORM = setOf(
        "CA | Sport", "UK | Sky Sports", "UK | Sky Sports+", "UK | TNT Sport", "UK | Sport",
        "CA| SPORT", "CA| SPORTSNET", "CA| TSN",
        "UK| SPORTS", "UK| SPORTS HEVC", "UK| SKY SPORT", "UK| SKY SPORT+",
        "UK| SKY SPORTS", "UK| SKY SPORTS+", "UK| TNT SPORT", "UK| TNT SPORTS", "UK| PREMIER SPORTS",
        "|CA| SPORT", "|CA| SPORTSNET PPV", "|UK| SPORTS", "|UK| TNT SPORTS", "|UK| NOW SPORTS",
        "|EN| PREMIER LEAGUE UHD/HD",
    ).map(::normGroupKey).toSet()

    private val CALL_SIGN_RE = Regex("""\b([KW][A-Z]{2,3})(?:\d{1,2})?(?:-TV|-DT\d*|-CD\d*|-LD\d*|-LP|-D\d+)?\b""")
    private val PAREN_CALL_SIGN_RE = Regex("""\(\s*([KW][A-Z]{2,3})(?:\d{1,2})?(?:-TV|-DT\d*|-CD\d*|-LD\d*|-LP|-D\d+)?\s*\)""")
    private val DIGITAL_SUBCHANNEL_RE = Regex("""-(?:DT|CD|LD|D)(\d+)$""")
    private val KNOWN_3LETTER_CALLSIGNS = setOf(
        "KSL", "KYW", "WGN", "WLS", "WMA", "WOR", "WMC", "WWJ", "WJZ", "WSB", "WRC", "WHO", "KGO", "WBB", "WPV",
    )
    private val KNOWN_WORD_CALLSIGNS = setOf("WISH", "KING", "KISS", "WINS", "WAVE", "WOLF", "WEEK", "WHO", "WIRE")
    private val CALL_SIGN_CH_NUM_RE = Regex("""\b(?:CH\.?\s*)?\d{1,2}\b""")
    private val SUBCHANNEL_NET_TOKENS = listOf(
        "TELEMUNDO", "UNIVISION", "UNIMAS", "METV", "MYTV", "ION", "ABC", "CBS", "NBC", "FOX", "CW", "PBS",
    )
    private val SUBCHANNEL_NET_RE = Regex(
        """\b(?:${SUBCHANNEL_NET_TOKENS.joinToString("|")})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EVENT_TIME_WORD_RE = Regex(
        """^(?:\d{1,2}(?::\d{2})?(?:am|pm)?|noon|midnight|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve)$""",
        RegexOption.IGNORE_CASE,
    )
    private val KNOWN_ALL_AFFILIATE_CALLSIGNS = setOf(
        "KDFW", "KXAS", "WFAA", "KTVT", "KERA", "KDAF", "KTXA", "KDFI", "KMPX", "KFWD", "KAZD", "KFAA",
        "KHOU", "KRIV", "KTRK", "KPRC", "KIAH", "KTXH", "KUHT",
        "KTBC", "KVUE", "KXAN", "KEYE", "KNVA", "KBVO",
        "KENS", "KMYS", "KSAT", "WOAI", "KABB", "KLRN",
        "WCBS", "WNYW", "WNBC", "WABC", "WPIX", "WBZ", "WFXT", "WBTS", "WCVB", "WLVI",
        "WTXF", "KYW", "WCAU", "WPVI", "KDKA", "WPGH", "WPXI", "WTAE", "WPCW",
        "WTTG", "WUSA", "WJLA", "WJZ", "WBFF", "WBAL", "WMAR",
        "WFLD", "WBBM", "WMAQ", "WLS", "WGN", "WJBK", "WWJ", "WDIV", "WXYZ",
        "KTTV", "KCBS", "KNBC", "KABC", "KTLA", "KTVU", "KPIX", "KNTV", "KGO",
        "WAGA", "WANF", "WXIA", "WSB", "WFOR", "WSVN", "WTVJ", "WPLG",
        "KMOV", "KSDK", "KTVI", "KDNL", "KCNC", "KMGH", "KDVR", "KUSA",
        "KIRO", "KOMO", "KCPQ", "KMSP", "WCCO", "KARE", "KSTP",
        "WJW", "WOIO", "WKYC", "WEWS", "KMBC", "WDAF", "KCTV", "KSHB",
        "WBNS", "WSYX", "WCMH", "WKRN", "WSMV", "WTVF", "WZTV",
        "WRTV", "WTHR", "WXIN", "WTTV", "WISH", "KTVX", "KUTV", "KSTU", "KSL",
        "WESH", "WFTV", "WKMG", "WOFL", "KGW", "KOIN", "KATU", "KPTV",
        "WHAS", "WDRB", "WLKY", "WREG", "WMC", "WHBQ", "WLMT",
        "KSAZ", "KNXV", "KPNX", "KPHO", "KASW", "KFOR", "KOCO", "KWTV", "KOKH",
    )
    private val SPANISH_NOISE_RE = Regex(
        """(?:\b(?:ZZZ-OFFLINE|HECHIZADA|LAT\s+24/7|TELEMUNDO|UNIVISION|UNIMAS|GALAVISION|UNIVERSO|DEPORTES|ESPANOL|PORTUGUES|SUBTITULADO)\b|\(\s*ES\s*\)|\bVIX\+)""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_LANG_ES_RE = Regex("""\s+ES(?:\s*\(|$)""")
    private val DIVIDER_PLACEHOLDER_RE = Regex(
        """(?:#{2,}|✦\s*✦|NO\s+EVENT\s+STREAMING|2098-12-31|\bOFFLINE\b|\bSERVICE\s+INFORMATION\b|\bNO\s+(?:SCHEDULED\s+)?EVENT\b|\(\s*EVENTS?\s+ONLY\s*\)|\[\s*EVENTS?\s+ONLY\s*\]|\(\s*ONLY\s+ON\s+LIVE\s*\)|^[A-Z0-9+/&\s-]+\|\s*(?:\d+|4K|UHD|FHD|HD|SD|HEVC|RAW)\s*-\s*$)""",
        RegexOption.IGNORE_CASE,
    )

    private fun isNonAsciiBmpSymbol(c: Char): Boolean =
        c.code > 127 && !c.isLetterOrDigit() && !c.isWhitespace() && !c.isHighSurrogate() && !c.isLowSurrogate()

    internal fun isDividerOrPlaceholder(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (DIVIDER_PLACEHOLDER_RE.containsMatchIn(trimmed)) return true
        val afterCountry = CountryChannelFilter.stripLeadingCountryPrefix(trimmed)
        val core = afterCountry.trimStart().trimEnd { it.isWhitespace() || it in ",.!?:;-|" }
        if (core.length < 4) return false
        var lead = 0
        while (lead < core.length && isNonAsciiBmpSymbol(core[lead])) lead++
        if (lead < 2) return false
        var trail = 0
        var i = core.length - 1
        while (i >= lead && isNonAsciiBmpSymbol(core[i])) {
            trail++
            i--
        }
        return trail >= 2
    }

    private val CALL_SIGN_STOPLIST = setOf(
        "WEST", "KIDS", "WEAR", "WILD", "WORK",
        "WHAT", "WHEN", "WITH", "WELL", "WILL", "WOOD", "WALL", "WORD",
        "KEEP", "KISS", "KNOW", "WAS", "KIM", "WOO", "WIFI",
        "WNBA", "WWE", "WTA", "WEC", "WPT", "KBO", "WIFE", "WISE", "WINE",
    )
    private val CONTEXT_CALL_SIGNS = setOf("WEEK", "WHO", "WOLF", "WAVE", "WRC", "KING", "WIRE", "WINS")
    private val CALL_SIGN_NET_CTX_RE = Regex("""\b(?:ABC|CBS|FOX|NBC|CW|PBS|MYNETWORK|MYTV|METV|TELEMUNDO|ION|UNIMAS|UNIVISION)\b""", RegexOption.IGNORE_CASE)
    private val MIXED_SPORTS_NETWORKS = setOf(
        "ESPN", "ESPN2", "ESPNU", "ESPNEWS", "SEC NETWORK", "ACC NETWORK",
        "BIG TEN", "BTN", "FS1", "FS2", "NFL REDZONE", "NFL NETWORK",
        "NBA TV", "MLB NETWORK", "NHL NETWORK", "CBS SPORTS", "CBSSN",
        "GOLF CHANNEL", "TNT", "TBS", "TRUTV", "USA NETWORK",
    )

    private val DOC_CHANNEL_RE = Regex(
        """(?!.*\bDISCOVERY\s+(?:FAMILY|KIDS)\b)\b(?:NATIONAL\s+GEOGRAPHIC|NAT\s*GEO|NATGEO|DISCOVERY(?:\s+(?:CHANNEL|SCIENCE|TURBO|LIFE|ID))?|INVESTIGATION\s+DISCOVERY|ID\s+(?:HD|FHD|4K)|SCIENCE(?:\s+CHANNEL|\s+(?:HD|FHD))?|ANIMAL\s+PLANET|SMITHSONIAN|HISTORY(?:\s+(?:CHANNEL|2))?|AMERICAN\s+HEROES|AHC|DESTINATION\s+AMERICA|LOVE\s+NATURE|CURIOSITY\s*STREAM|TRAVEL\s+CHANNEL|OUTDOOR\s+CHANNEL|SPORTSMAN\s+CHANNEL|MOTOR\s*TREND|VICE(?:\s+TV)?|NASA(?:\s+TV)?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_ENGLISH_4K_RE = Regex(
        """(?:\b(?:BEIN|MOVISTAR|DAZN\s+(?:ES|DE|IT|PT)|SKY\s+(?:SPORT\s+)?(?:DE|IT|AT|NZ|CH)|CANAL\+|ELEVEN\s+SPORTS|POLSAT|EUROSPORT\s+(?:PL|DE|ES|FR|IT|NL|RO)|LALIGA\s+TV\s+BAR|COSMOTE|VIASAT|ZDF|ARD|ORF|SRF|RAI|TF1|TELECINCO)\b|^(?:FR|ES|DE|IT|PT|NL|BE|TR|AR|PL|RO|GR|SE|NO|DK|FI|CZ|HU|BG|RS|HR|AL|BR|MX|CO|CL|IN|PK|AF|KU)\s*[|:\-]|\[\s*(?:FR|ES|DE|IT|PT|NL|TR|AR|PL)\s*\])""",
        RegexOption.IGNORE_CASE,
    )
    private val UK_CA_4K_SPORTS_RE = Regex(
        """\b(?:SKY\s+SPORTS?|TNT\s+SPORTS?|PREMIER\s+SPORTS?|SPORTS\s+MAIN\s+EVENT|TSN(?:\d|\b)|SPORTSNET)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val US_SPORTS_4K_RE = Regex(
        """\b(?:ESPN2?|ESPNU|ESPNEWS|FS1|FS2|CBS\s+SPORTS|CBSSN|NBC\s+SPORTS|NBCSN|FOX\s+SPORTS|NESN|YES\s+NETWORK|MASN|MSG|MARQUEE|BALLY\s+SPORTS|FANDUEL\s+SPORTS|SPECTRUM\s+SPORTS|SEC\s+NETWORK|ACC\s+NETWORK|BIG\s+TEN|BTN|NFL\s+NETWORK|NFL\s+REDZONE|NBA\s+TV|MLB\s+NETWORK|NHL\s+NETWORK|GOLF\s+CHANNEL|TENNIS\s+CHANNEL|(?:FOX|NBC|CBS|ABC)\s+(?:4K(?:\s+UHD)?|UHD|3840P|2160P))\b""",
        RegexOption.IGNORE_CASE,
    )
    private val US_NEWS_4K_RE = Regex(
        """\b(?:CNN|FOX\s+NEWS|MSNBC|CNBC|BLOOMBERG|BBC\s+WORLD\s+NEWS|NEWSMAX|C-?SPAN)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val US_MOVIES_4K_RE = Regex(
        """\b(?:ULTRA\s+CINEMA|ULTRA\s+FILM|HBO2?|SHOWTIME|CINEMAX|STARZ|MGM\+?|PARAMOUNT\s+NETWORK|THE\s+MOVIE\s+CHANNEL|TMC(?:\s+XTRA)?|AMC|FXM|TCM)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val US_ENT_4K_RE = Regex(
        """\b(?:FXX|FX|USA\s+NETWORK|SYFY|BRAVO|TBS|TNT|TRU\s*TV|HGTV|FOOD\s+NETWORK|TLC)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MIXED_SPORTS_RSN_RE = Regex(
        """(?:\b(?:BALLY\s+SPORTS|FANDUEL\s+SPORTS|NBC\s+SPORTS|CBS\s+SPORTS|FOX\s+SPORTS|YES\s+NETWORK|NESN|MSG(?:\s+NETWORK|\s+SPORTSNET)?|MASN|MARQUEE|SNY|ALTITUDE|ROOT\s+SPORTS|SPECTRUM\s+SPORTS|TENNIS\s+CHANNEL|GOLF\s+CHANNEL|BEIN\s+SPORTS\s+USA|SPORTSGRID|WILLOW|MAVTV|FS1|FS2|SPORTS\s+BAY\s+AREA|SPORTS\s+NBC\s+CALIFORNIA)\b|^(?:\|?US\|?\s*)(?:MLB|NBA|NFL|NHL|GOLF)\s+(?:HD|FHD|60FPS|UHD)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val US_NEWS_MIXED_RE = Regex(
        """\b(?:CNN|HLN|FOX\s+NEWS|FOX\s+BUSINESS|FOX\s+WEATHER|MSNBC|CNBC|BLOOMBERG|NEWSMAX|NEWSNATION|BBC\s+NEWS|BBC\s+WORLD\s+NEWS|C-?SPAN|WEATHER\s+CHANNEL|ACCUWEATHER|ABC\s+NEWS|CBS\s+NEWS|NBC\s+NEWS|SCRIPPS\s+NEWS)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val US_KIDS_MIXED_RE = Regex(
        """\b(?:DISNEY(?:\s+(?:CHANNEL|JR|JUNIOR|XD))?|NICKELODEON|NICK\s+JR|NICKTOONS|TEENNICK|CARTOON\s+NETWORK|BOOMERANG|PBS\s+KIDS|UNIVERSAL\s+KIDS|BABY\s+TV|DISCOVERY\s+FAMILY)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val US_MOVIES_MIXED_RE = Regex(
        """\b(?:HALLMARK\s+MOVIES|SONY\s+MOVIES|SUNDANCE|IFC|REEL\s*Z|LMN|LIFETIME\s+MOVIE)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val US_ENT_MIXED_RE = Regex(
        """(?:\bE!(?!\w)|\b(?:A&E|A\s+AND\s+E|AMC|BBC\s+AMERICA|BET|BRAVO|CMT|COMEDY\s+CENTRAL|COOKING\s+CHANNEL|COURT\s+TV|FOOD\s+NETWORK|FREEFORM|FXX|FX|FYI|GAME\s+SHOW|GSN|HALLMARK|HGTV|ION|LIFETIME|LOGO|MAGNOLIA|METV|MTV|OWN|OXYGEN|PARAMOUNT\s+NETWORK|POP\s+TV|REVOLT|SYFY|TBS|TLC|TNT|TRU\s*TV|TV\s+LAND|TV\s+ONE|UP\s+TV|USA\s+NETWORK|VH\s*1|WE\s+TV)\b)""",
        RegexOption.IGNORE_CASE,
    )
    internal val AFFILIATE_BUCKETS = setOf("Local TV", "Regional TV", "US Local TV", "Hidden US Affiliates")

    private val NETWORK_TOKENS = listOf(
        "ESPN+", "ESPN2", "ESPNU", "ESPNEWS", "SEC NETWORK+", "SECN+", "SEC NETWORK", "SECN",
        "ACC NETWORK", "ACCN", "BTN+", "BIG TEN", "BTN", "FS1", "FS2", "NFL REDZONE", "NFL NETWORK",
        "NBA TV", "MLB NETWORK", "NHL NETWORK", "TNT SPORTS", "TNT", "TBS", "TRUTV", "USA NETWORK",
        "GOLF CHANNEL", "CBS SPORTS", "CBSSN", "NBC SPORTS", "NBCSN", "FOX ONE", "VICTORY+", "DISNEY+",
        "PEACOCK", "PARAMOUNT+", "PRIME VIDEO", "AMAZON", "SKY SPORTS", "DAZN",
        "FOX", "CBS", "NBC", "ABC", "CW", "PBS", "TELEMUNDO", "UNIVISION", "UNIMAS", "METV", "MYTV", "ION", "ESPN",
    )
    private val NETWORK_PRIORITY: Map<String, Int> = NETWORK_TOKENS.withIndex().associate { it.value to it.index }
    private val NETWORK_ALIASES = mapOf(
        "SECN" to "SEC NETWORK",
        "ACCN" to "ACC NETWORK",
        "SEC NETWORK+" to "SEC+",
        "SECN+" to "SEC+",
        "BIG TEN" to "BTN",
        "BIG TEN NETWORK" to "BTN",
        "BIG TEN+" to "BTN+",
        "CBS SPORTS" to "CBSSN",
        "CBS SPORTS NETWORK" to "CBSSN",
        "NBCSN" to "NBC SPORTS",
        "AMAZON" to "PRIME VIDEO",
    )
    private val NETWORK_DETECT_RE = Regex(
        """\b(?:${NETWORK_TOKENS.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }})(?:\b|(?<=\+)(?!\w))""",
    )
    private val NON_AFFILIATE_BRAND_RE = Regex(
        """\b(?:NBC\s+SPORTS|CBS\s+SPORTS|FOX\s+SPORTS|BALLY\s+SPORTS|FANDUEL\s+SPORTS|FOX\s+(?:NEWS|BUSINESS|WEATHER|SOUL)|(?:ABC|CBS|NBC)\s+NEWS|CNBC|MSNBC|NBCSN|CBSSN|YES\s+NETWORK|NESN|MSG|MASN|MARQUEE|SNY|ALTITUDE|ROOT\s+SPORTS|SPECTRUM\s+SPORTS)\b""",
        RegexOption.IGNORE_CASE,
    )

    init {
        val overlap = LIVE_EVENT_GROUPS_NORM.intersect(VISIBLE_CABLE_GROUP_MAP_NORM.keys)
        check(overlap.isEmpty()) { "SmartChannelMapper group sets must be disjoint; overlap=$overlap" }
    }
    private val FOX_NON_SPORTS_EXCLUSIONS_RE = Regex(
        """\bFOX\s+(?:NEWS|BUSINESS|WEATHER|SOUL)(?:\s+(?:CHANNEL|NETWORK|MEDIA))?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LINEAR_PIPE_PREFIXES = setOf("US-P", "US-S", "US-B", "CA-P", "UK.VIP", "USA", "US", "UK", "CA", "EN")
    private val LINEAR_DELIM_PREFIXES = listOf(
        "UK.VIP", "SLING", "PRIME", "US-P", "US-S", "US-B", "CA-P", "USA", "NOW", "US", "TV", "UK", "CA", "EN", "4K",
    )

    /**
     * Pure-Kotlin replacement for the former `LINEAR_PREFIX_RE` (`(?:\||:|-\s)`),
     * avoiding a Kotlin/Native 2.5.0 regex bug that stripped `"TV "` from `"TV 8"`.
     */
    internal fun stripLeadingLinearPrefix(text: String): String {
        val n = text.length
        var idx = 0
        while (idx < n) {
            var matched = false
            if (text[idx] == '|') {
                val close = text.indexOf('|', startIndex = idx + 1)
                if (close > idx + 1 && close - (idx + 1) in 2..6 &&
                    text.substring(idx + 1, close).uppercase() in LINEAR_PIPE_PREFIXES
                ) {
                    idx = close + 1
                    while (idx < n && text[idx].isWhitespace()) idx++
                    matched = true
                }
            } else {
                for (tok in LINEAR_DELIM_PREFIXES) {
                    if (text.startsWith(tok, startIndex = idx, ignoreCase = true)) {
                        var d = idx + tok.length
                        while (d < n && text[d].isWhitespace()) d++
                        if (d < n && (text[d] == '|' || text[d] == ':' || (text[d] == '-' && d + 1 < n && text[d + 1].isWhitespace()))) {
                            idx = d + (if (text[d] == '-') 2 else 1)
                            while (idx < n && text[idx].isWhitespace()) idx++
                            matched = true
                            break
                        }
                    }
                }
            }
            if (!matched) break
        }
        return if (idx == 0) text else text.substring(idx)
    }
    private val TRAILING_VARIANT_TAG_RE = Regex("""\(\s*(?:S|P|B|BK|BACKUP|\d+)\s*\)""", RegexOption.IGNORE_CASE)
    private val PRE_NOISE_PHRASE_RE = Regex("""\b(?:(?:60|50|30|25)\s*FPS|BACK[\s-]*UP)\b""", RegexOption.IGNORE_CASE)
    private val QUALITY_NOISE_WORDS = setOf(
        "RAW", "60FPS", "30FPS", "25FPS", "50FPS", "FPS", "FHD", "UHD", "4K",
        "3840P", "2160P", "1080P", "720P", "480P", "HD", "SD", "HDTV", "HEVC", "H265", "H264",
        "VIP", "BACKUP", "CHANNEL", "NETWORK",
        "US", "USA", "THE", "NATIONAL", "NATL",
    )
    private val QUALITY_ONLY_WORDS = setOf(
        "RAW", "60FPS", "30FPS", "25FPS", "50FPS", "FPS", "FHD", "UHD", "4K",
        "3840P", "2160P", "1080P", "720P", "480P", "HD", "SD", "HDTV", "HEVC", "H265", "H264",
        "VIP", "BACKUP",
    )
    private val TIMESHIFT_PLUS_RE = Regex("""(?<=\s)\+\s*(\d{1,2})\b""")

    /** All `plus*` markers in a space-separated normalized key or token set (`P26-02`/`P26-03`). */
    fun plusMarkers(normalizedKey: String): Set<String> =
        if (normalizedKey.isEmpty()) emptySet()
        else normalizedKey.split(' ').filterTo(HashSet()) { it.startsWith("plus") }

    fun plusMarkers(tokens: Set<String>): Set<String> =
        tokens.filterTo(HashSet()) { it.startsWith("plus") }

    fun detectSubchannelNetwork(title: String): String =
        SUBCHANNEL_NET_RE.find(normalizeProviderText(title))?.value?.uppercase().orEmpty()

    /** True when two channels sharing a `cs:` key do not name conflicting broadcast networks. */
    fun networksCompatibleForSameCallSign(target: ChannelEntity, candidate: ChannelEntity): Boolean {
        if (!target.canonicalKey.startsWith("cs:") || !candidate.canonicalKey.startsWith("cs:")) return true
        val tNet = detectSubchannelNetwork(target.title)
        val cNet = detectSubchannelNetwork(candidate.title)
        return tNet.isEmpty() || cNet.isEmpty() || tNet == cNet
    }

    internal fun stripLinearPrefixLayers(cleaned: String): String {
        var cur = cleaned
        repeat(3) {
            val afterLinear = stripLeadingLinearPrefix(cur)
            val afterCountry = CountryChannelFilter.stripLeadingCountryPrefix(afterLinear)
            val next = afterCountry.trimStart()
            if (next == cur) return cur
            cur = next
        }
        return cur
    }
    private val UNAMBIGUOUS_NATIONAL_NETS = setOf(
        "ESPN", "ESPN2", "ESPNU", "ESPNEWS", "SEC NETWORK", "ACC NETWORK", "BTN",
        "FS1", "FS2", "NFL REDZONE", "NFL NETWORK", "NBA TV", "MLB NETWORK", "NHL NETWORK",
        "TNT", "TBS", "TRUTV", "USA NETWORK", "GOLF CHANNEL", "CBSSN",
    )
    private val REGIONAL_QUALIFIER_RE = Regex(
        """\b(?:BOSTON|PHILADELPHIA|PHILLY|BAY\s+AREA|CALIFORNIA|CHICAGO|WASHINGTON|NEW\s+YORK|NYC|NEW\s+ENGLAND|DETROIT|OHIO|MIDWEST|SOUTH|SOUTHEAST|SOUTHWEST|NORTH|NORTHWEST|FLORIDA|SUN|ARIZONA|INDIANA|KANSAS\s+CITY|MINNESOTA|OKLAHOMA|WISCONSIN|TEXAS|DALLAS|HOUSTON|MIAMI|ATLANTA|CAROLINA|CLEVELAND|DENVER|COLORADO|PITTSBURGH|SEATTLE|PORTLAND|SACRAMENTO|LOS\s+ANGELES|SAN\s+DIEGO|ST\s+LOUIS|TAMPA|ORLANDO|WEST|PACIFIC|CENTRAL|MOUNTAIN|SNY|NESN|YES|MSG|MARQUEE|MASN|ALTITUDE|ROOT|SPACE\s+CITY|SPECTRUM|VICTORY|FANDUEL|BALLY|REGIONAL|RSN)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val ACTIVE_EVENT_SIGNAL_RE = Regex(
        """(?:\bvs\.?\b|\bv\.?\b|\bat\b|\bx\b|@|^\s*(?:live|next)\s*\||\(\s*20\d{2}-\d{2}-\d{2}\b|\bufc\s+\d{2,4}\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val EMPTY_EVENT_PHRASE_RE = Regex(
        """(?:\b(?:no\s+(?:live\s+)?(?:event|game|match|stream)|off[\s-]*air|coming\s+soon|starting\s+soon|to\s+be\s+announced|tba|placeholder|standby|stay\s+tuned|only\s+on\s+live)\b|\|\s*upcoming\b|\bupcoming\s*$)""",
        RegexOption.IGNORE_CASE,
    )
    private val GUIDE_FILLER_RE = Regex(
        """\bno (live )?(games?|events?|match(es)?|fights?|races?|broadcasts?) """ +
            """(right now|scheduled|today|tonight|currently|available|airing|at this time)\b|""" +
            """\bno (active|further|upcoming|scheduled) (games?|events?|match(es)?|fights?|races?|broadcasts?)\b|""" +
            """^\s*past\s*:.*\b(vs?|at)\b|""" +
            """^\s*(next|upcoming) (scheduled )?(game|event|match|fight|race)\s*[:\-–—]|^\s*upcoming\s*[:\-–—]""",
        RegexOption.IGNORE_CASE,
    )
    private val ENDED_EVENT_RE = Regex("""^\s*(?:end|ended|off\s*air)\s*\|""", RegexOption.IGNORE_CASE)
    private val COLON_SLOT_ONLY_RE = Regex("""^\s*:[^:]{1,40}\s*$""")
    private val TRAILING_EMPTY_DELIM_RE = Regex("""[|:\-]\s*$""")
    private val GENERIC_EVENT_SLOT_RE = Regex(
        """^\s*(?:\|?(?:US|UK|CA|EN|PPV)\|?\s*)?(?:(?:SEC\+|SECN\+|ACCNX|B1G\+|BTN\+|ESPN\+|PEACOCK|PARAMOUNT\+|DISNEY\s*\+?|D\+\s*(?:US|UK|CA)?|PRIME(?:\s*[-\s]\s*(?:US|CA|UK))?|MAX(?:\s+US)?|DAZN|FLO(?:\s+RACING|\s+FOOTBALL|\s+HOCKEY|\s+WRESTLING|\s+BASEBALL|\s+SOFTBALL|\s+LIVE|\s+SPORTS|\s*\(FLSP\)|\s+RUSH)?|FLSP|NBA\s+LEAGUE\s+PASS|NFL\s+SUNDAY\s+TICKET|MLB\s+EXTRA\s+INNINGS|NHL\s+CENTER\s+ICE|MLS\s+SEASON\s+PASS|WNBA\s+LEAGUE\s+PASS|PPV|TSN\+|SN\+|SPORTSNET\+|FUBO|AHL|NHL|NBA|MLB|MILB|NCAAF|NCAAB|NCAAW|WNBA|UFC|BOXING(?:\s+TV|\s+PPV)?|DIRTVISION|FLOSPORTS(?:\.TV)?|CLUBBER(?:\s+TV)?|SAUDI\s+PRO\s+LEAGUE|LIVE\s+EVENT|SUPER\s+LEAGUE\s*\+?|VICTORY\+|FOX\s+ONE|MONOMAX|TNT\s+SPORTS|CHL|OHL|WHL|QMJHL|UK\s+SKY\+?\s+SPORT\+?|SKY\s+SPORT\+?|PAY\s+PER\s+VIEW|NBA\s+REPLAY|NFL\s+REPLAY|NHL\s+REPLAY)(?:\s+(?:EVENT|EVENTS|PPV|GAME|PASS|TV|CH|CHANNEL|REPLAY|SPORTS|US|CA|UK|HD|FHD|UHD|4K|\(D\)|X)){0,4}(?:\s*[|:/-]\s*(?:EVENT|GAME|CH|CHANNEL)?)?\s*\d{0,3}(?:\s*(?:HD|FHD|UHD|4K|US|\(D\)|X)){0,3}|US\s*\(P\+\)\s*UEFA\s+EUROPA(?:\s+CONFERENCE)?\s+LEAGUE\s*\d*|NBA\s+EVENT|USA?\s*\|\s*UFC\s+EVENT|US\s*\|\s*EVENT)\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val ISO_EVENT_DATE_RE = Regex("""\b(20\d{2})-(\d{2})-(\d{2})\b""")
    private val MONTH_MAP = mapOf(
        "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
        "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
    )
    private val NAMED_DATE_YEAR = Regex("""^(?:\s*,\s*|\s+)((?:19|20)\d{2})\b(?!\s*:\d)""")
    private val DAY_MONTH_RE = Regex(
        """(?:^|[\s(@|:\-–])(\d{1,2})(?:st|nd|rd|th)?\s+(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?|July?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)\.?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val AT_MONTH_DAY_RE = Regex(
        """(?:@\s*|\(\s*|[-–:|]\s*|\b)(Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?|July?|Aug(?:ust)?|Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)\.?\s+(\d{1,2})\b(?!\s*:\d)""",
        RegexOption.IGNORE_CASE,
    )
    private val SLASH_MONTH_DAY_RE = Regex(
        """(?:^|[\s(@|:-])(0?[1-9]|[12]\d|3[01])/(0?[1-9]|[12]\d|3[01])(?:/(\d{2,4}))?(?=$|[\s)|:,])""",
    )
    private val DAY_FIRST_GROUP_RE = Regex(
        """(?:^|[\s|_/\-(])(?:UK|GB|IE|EU|AU|NZ|DE|FR|ES|IT|NL|BE|PT|PL|ZA|BR|EPL|UEFA|SKY|BT|EFL|SPFL|UCL|UEL|FA\s*CUP|PREMIER\s*LEAGUE|CHAMPIONS\s*LEAGUE|EUROPA\s*LEAGUE|BUNDESLIGA|LA\s*LIGA|SERIE\s*A|LIGUE\s*1)(?:$|[\s|_/\-)])""",
        RegexOption.IGNORE_CASE,
    )
    private val SLASH_SCORE_AMBIGUOUS = setOf(
        1 to 2, 1 to 3, 1 to 4, 2 to 3, 3 to 4, 5 to 5, 7 to 12, 9 to 10, 10 to 10,
    )
    private val US_24_7_LOOP_RE = Regex("""^(?:\|?[A-Z]{2}\|?\s*)?24/7\b""", RegexOption.IGNORE_CASE)
    private val RAW_FPS_WORD_RE = Regex("""\bRAW\b""")

    private val BUCKET_ORDER = listOf(
        "Local TV",
        "Regional TV",
        "US Local TV",
        "US Sports",
        "Live Events",
        "US News",
        "US Entertainment",
        "US Movies",
        "US Documentaries",
        "US Kids",
    )
    internal const val MAX_SORT_ORDER_INDEX: Int = 999_999
    private val BUCKET_ORDER_RANK: Map<String, Int> = BUCKET_ORDER.withIndex().associate { it.value to it.index }
    private val BUCKET_UK_CA_RE = Regex("""(?:^|[_/\s-])(?:UK|CA|CAN|CANADA|UK_CA)(?:$|[_/\s-])""")

    private val CANON_ALIAS_COMBINED_RE = Regex(
        """\b(?:FOX\s+SPORTS\s+1|FOX\s+SPORTS\s+2|FS\s+1|FS\s+2|ESPN\s+1|ESPN\s+2|ESPN\s+U|ESPN\s+NEWS|BIG\s+(?:TEN|10)(?:\s+NETWORK)?|CBS\s+SPORTS(?:\s+NETWORK)?|TURNER\s+CLASSIC\s+MOVIES|NATIONAL\s+GEOGRAPHIC|INVESTIGATION\s+DISCOVERY|LIFETIME\s+MOVIES?(?:\s+NETWORK)?|A\s*(?:&|AND)\s*E)\b""",
    )
    private val LOW_FPS_RE = Regex("""\b(?:30\s*FPS|25\s*FPS|50\s*FPS|PAL|SD)\b""")
    private val HD_WORD_RE = Regex("""\bHD\b""")
    private val SD_WORD_RE = Regex("""\bSD\b""")
    private val EVENT_STRIP_WORDS_RE = Regex(
        """\b(?:US|UK|CA|EN|PPV|HD|FHD|UHD|4K|EVENT|EVENTS|LIVE|GAME|PASS|TV|CH|CHANNEL|SPORTS|SEC|ESPN|NBA|NFL|MLB|NHL|MLS|WNBA|PEACOCK|PARAMOUNT|PRIME|DISNEY|DAZN|FLSP|FLO|UFC|SECN|ACCNX|B1G|HOCKEY|WRESTLING|BASEBALL|SOFTBALL|RACING|LEAGUE|SUNDAY|TICKET|EXTRA|INNINGS|CENTER|ICE|SEASON)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ALPHA3_RE = Regex("""[A-Za-z]{3,}""")
    private val PPV_OR_EVENT_COMBINED_RE = Regex("""\b(?:PPV|RED\s+BUTTON|BOX\s+OFFICE|EVENTS)\b|(?<!MAIN\s)\bEVENT\b""", RegexOption.IGNORE_CASE)
    private val PPV_ONLY_RE = Regex("""\b(?:PPV|BOX\s+OFFICE|EVENTS)\b|(?<!MAIN\s)\bEVENT\b""", RegexOption.IGNORE_CASE)
    private val NFL_NET_RE = Regex("""\bNFL\s+(?:NETWORK|RED\s*ZONE|NOW|FANTASY\s+ZONE)\b""", RegexOption.IGNORE_CASE)
    private val NFL_REDZONE_RE = Regex("""\bNFL\s+RED\s*ZONE\b""", RegexOption.IGNORE_CASE)
    private val SKY_SPORTS_NFL_RE = Regex("""\bSKY\s+SPORTS\s+NFL\b""", RegexOption.IGNORE_CASE)
    private val NFL_TEAMS_PLAYER_RE = Regex(
        """\b(?:NFL\s+TEAMS|BEARS|PACKERS|COWBOYS|SEAHAWKS|VIKINGS|CHIEFS|EAGLES|BILLS|LIONS|49ERS|RAVENS|STEELERS|TEXANS|BENGALS|BROWNS|PATRIOTS|DOLPHINS|JETS|TITANS|COLTS|JAGUARS|BRONCOS|CHARGERS|RAIDERS|GIANTS|COMMANDERS|FALCONS|PANTHERS|SAINTS|BUCCANEERS|RAMS|CARDINALS)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SPORTSNET_PLUS_RE = Regex("""(?:^|:|\()\s*SPORTSNET\+""", RegexOption.IGNORE_CASE)
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    
    data class PrecompiledMetro(
        val cityRegex: Regex?,
        val networkMatchers: List<Triple<Regex, List<Pair<String, Regex>>, String>>,
        val orderIndex: Int = 0,
    )

    class CompiledMarketMatcher(
        val hasSelectedMarkets: Boolean,
        val primaryCallSigns: Set<String>,
        val regionalCallSigns: Set<String>,
        val precompiledMetros: List<PrecompiledMetro> = emptyList(),
        val combinedCityRegex: Regex? = null,
        val metrosByCity: Map<String, List<PrecompiledMetro>> = emptyMap(),
    )

    private fun precompileMetro(metro: MetroRegionConfig, orderIndex: Int = 0): Pair<PrecompiledMetro, List<String>> {
        val cities = metro.cities
            .map { it.trim().uppercase() }
            .filter { it.length >= 3 }
            .distinct()
            .sortedByDescending { it.length }
        val cityRegex = if (cities.isEmpty()) null
        else Regex("""\b(?:${cities.joinToString("|") { Regex.escape(it) }})\b""")
        val netMatchers = metro.callSigns.mapNotNull { (net, signs) ->
            val cleanSigns = signs.map { it.trim().uppercase() }.filter { it.isNotEmpty() }
            val firstSign = cleanSigns.firstOrNull() ?: return@mapNotNull null
            val netUp = net.trim().uppercase()
            if (netUp.isEmpty()) return@mapNotNull null
            val netRegex = Regex("""\b${Regex.escape(netUp)}\b""")
            val signRegexes = cleanSigns.map { cs -> cs to Regex("""\b${Regex.escape(cs)}\b""") }
            Triple(netRegex, signRegexes, firstSign)
        }
        return PrecompiledMetro(cityRegex, netMatchers, orderIndex) to cities
    }

    fun compileMarketMatcher(prefs: UserMarketPrefs): CompiledMarketMatcher {
        val all = prefs.allMetros
        val primMetros = all.filter { it.key in prefs.primaryMetroKeys }
        val regMetros = all.filter {
            it.key !in prefs.primaryMetroKeys &&
                (it.key in prefs.regionalMetroKeys || it.region in prefs.enabledRegions)
        }
        val primCs = LinkedHashSet<String>()
        for (m in primMetros) {
            m.callSigns.values.forEach { list -> list.forEach { primCs.add(it.uppercase()) } }
        }
        val regCs = LinkedHashSet<String>()
        for (m in regMetros) {
            m.callSigns.values.forEach { list -> list.forEach { regCs.add(it.uppercase()) } }
        }
        val orderedMetros = (primMetros + regMetros + all).distinctBy { it.key }
        val precompiled = ArrayList<PrecompiledMetro>(orderedMetros.size)
        val metrosByCityMut = LinkedHashMap<String, MutableList<PrecompiledMetro>>()
        orderedMetros.forEachIndexed { idx, metro ->
            val (compiled, cities) = precompileMetro(metro, idx)
            precompiled.add(compiled)
            for (city in cities) {
                metrosByCityMut.getOrPut(city) { ArrayList(2) }.add(compiled)
            }
        }
        val allCities = metrosByCityMut.keys.sortedByDescending { it.length }
        val combinedCityRegex = if (allCities.isEmpty()) {
            null
        } else {
            Regex("""\b(?:${allCities.joinToString("|") { Regex.escape(it) }})\b""")
        }
        // Only selections that resolve to a known metro count as "configured". Stale or unknown keys (a backup
        // from another device, or a platform whose sports bundle failed to load and so has no metros) must fall
        // back to the unconfigured classification instead of hiding every US affiliate.
        val configured = primMetros.isNotEmpty() || regMetros.isNotEmpty()
        return CompiledMarketMatcher(
            hasSelectedMarkets = configured,
            primaryCallSigns = primCs,
            regionalCallSigns = regCs,
            precompiledMetros = precompiled,
            combinedCityRegex = combinedCityRegex,
            metrosByCity = metrosByCityMut,
        )
    }

    /** Trims [text] and collapses its spaces, or returns null when it holds more than printable ASCII. */
    private fun cleanAsciiOrNull(text: String): String? {
        var clean = !text.startsWith(' ') && !text.endsWith(' ')
        for (i in text.indices) {
            val ch = text[i]
            if (ch < ' ' || ch > '~') return null
            if (ch == ' ' && i > 0 && text[i - 1] == ' ') clean = false
        }
        return if (clean) text else MULTI_SPACE_RE.replace(text, " ").trim()
    }

    fun sanitizeMetadataField(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        cleanAsciiOrNull(text)?.let { return it.replace('"', '\'') }
        val sb = StringBuilder(text.length)
        for (ch in text) {
            val cat = ch.category
            when {
                cat == CharCategory.FORMAT -> Unit
                cat == CharCategory.CONTROL -> sb.append(' ')
                ch == '"' -> sb.append('\'')
                else -> sb.append(ch)
            }
        }
        return MULTI_SPACE_RE.replace(sb.toString(), " ").trim()
    }

    fun normalizeProviderText(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        cleanAsciiOrNull(text)?.let { return it }
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(SUPERSCRIPT_MAP[ch] ?: ch)
        }
        val decomposed = platformNormalizeNfkd(sb.toString())
        val stripped = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            val cat = ch.category
            if (cat != CharCategory.NON_SPACING_MARK &&
                cat != CharCategory.FORMAT &&
                cat != CharCategory.CONTROL
            ) {
                stripped.append(ch)
            }
        }
        return MULTI_SPACE_RE.replace(stripped.toString(), " ").trim()
    }

    /**
     * P1-I18N-01: Normalizes display metadata while preserving combining marks and accents
     * (Devanagari matras, Arabic diacritics, French/Spanish/Portuguese accents, etc.).
     */
    fun normalizeDisplayText(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        cleanAsciiOrNull(text)?.let { return it }
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(SUPERSCRIPT_MAP[ch] ?: ch)
        }
        val composed = platformNormalizeNfc(sb.toString())
        val cleaned = StringBuilder(composed.length)
        for (ch in composed) {
            val cat = ch.category
            when {
                cat == CharCategory.FORMAT -> Unit
                cat == CharCategory.CONTROL -> cleaned.append(' ')
                else -> cleaned.append(ch)
            }
        }
        return MULTI_SPACE_RE.replace(cleaned.toString(), " ").trim()
    }

    private fun normGroupKey(groupTitle: String): String =
        normalizeProviderText(groupTitle).uppercase()

    private fun stripGroupQualitySuffix(grpNorm: String): String =
        GROUP_SUFFIX_RE.replace(grpNorm, "").trim()

    fun normalizeSearchBlob(text: String?): String {
        val cleaned = normalizeProviderText(text)
        return UnicodeTextUtils.replaceNonAlnumWithSpace(cleaned.uppercase()).trim()
    }

    fun canonicalizeBroadcastNetwork(raw: String?): String {
        val key = (raw ?: "").trim().uppercase()
        if (key.isEmpty()) return ""
        return NETWORK_ALIASES[key] ?: key
    }

    private fun normalizeCanonicalNetworkAliases(text: String): String {
        val s = text.uppercase()
        return CANON_ALIAS_COMBINED_RE.replace(s) { m ->
            val v = m.value
            when {
                v.startsWith("FOX") || v.startsWith("FS") -> if (v.endsWith('1')) "FS1" else "FS2"
                v.startsWith("ESPN") -> when {
                    v.endsWith('1') -> "ESPN"
                    v.endsWith('2') -> "ESPN2"
                    v.endsWith('U') -> "ESPNU"
                    else -> "ESPNEWS"
                }
                v.startsWith("BIG") -> "BTN"
                v.startsWith("CBS") -> "CBSSN"
                v.startsWith("TURNER") -> "TCM"
                v.startsWith("NATIONAL") -> "NAT GEO"
                v.startsWith("INVESTIGATION") -> "ID"
                v.startsWith("LIFETIME") -> "LMN"
                else -> "AE"
            }
        }
    }

    fun hasRegionalQualifier(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return REGIONAL_QUALIFIER_RE.containsMatchIn(normalizeProviderText(text))
    }

    fun inferLocalCallSign(
        title: String,
        groupTitle: String,
        marketMatcher: CompiledMarketMatcher? = null,
    ): String {
        val precompiled = marketMatcher?.precompiledMetros
        if (precompiled.isNullOrEmpty()) return ""
        val combo = normalizeProviderText("$title $groupTitle").uppercase()
        // Never misclassify cable RSNs / news channels (e.g. "NBC Sports Boston", "Fox News Chicago")
        // as local over-the-air broadcast affiliates (SP-M1).
        if (NON_AFFILIATE_BRAND_RE.containsMatchIn(combo)) return ""
        val combinedCityRe = marketMatcher.combinedCityRegex
        val byCity = marketMatcher.metrosByCity
        if (combinedCityRe != null && byCity.isNotEmpty()) {
            var matched: MutableList<PrecompiledMetro>? = null
            for (m in combinedCityRe.findAll(combo)) {
                val metros = byCity[m.value] ?: continue
                val list = matched ?: ArrayList<PrecompiledMetro>(metros.size).also { matched = it }
                for (metro in metros) {
                    if (metro !in list) list.add(metro)
                }
            }
            val candidates = matched ?: return ""
            val titleUp = normalizeProviderText(title).uppercase()
            if (candidates.size > 1) candidates.sortBy { it.orderIndex }
            for (metro in candidates) {
                for ((netRe, signMatchers, firstSign) in metro.networkMatchers) {
                    for ((cs, csRe) in signMatchers) {
                        if (csRe.containsMatchIn(combo)) return cs
                    }
                    if (netRe.containsMatchIn(combo)) {
                        val hasDifferentExplicitSign = CALL_SIGN_RE.findAll(titleUp).any { m ->
                            val cand = m.groupValues[1]
                            cand !in CALL_SIGN_STOPLIST &&
                                (cand !in CONTEXT_CALL_SIGNS || "($cand)" in titleUp) &&
                                signMatchers.none { (cs, _) -> cs == cand }
                        }
                        if (!hasDifferentExplicitSign) return firstSign
                    }
                }
            }
            return ""
        }
        val titleUp = normalizeProviderText(title).uppercase()
        for (metro in precompiled) {
            val cityRe = metro.cityRegex ?: continue
            if (!cityRe.containsMatchIn(combo)) continue
            for ((netRe, signMatchers, firstSign) in metro.networkMatchers) {
                for ((cs, csRe) in signMatchers) {
                    if (csRe.containsMatchIn(combo)) return cs
                }
                if (netRe.containsMatchIn(combo)) {
                    val hasDifferentExplicitSign = CALL_SIGN_RE.findAll(titleUp).any { m ->
                        val cand = m.groupValues[1]
                        cand !in CALL_SIGN_STOPLIST &&
                            (cand !in CONTEXT_CALL_SIGNS || "($cand)" in titleUp) &&
                            signMatchers.none { (cs, _) -> cs == cand }
                    }
                    if (!hasDifferentExplicitSign) return firstSign
                }
            }
        }
        return ""
    }

    private fun extractParenCallSign(title: String): String {
        val norm = normalizeProviderText(title).uppercase()
        for (m in PAREN_CALL_SIGN_RE.findAll(norm)) {
            val cand = m.groupValues[1]
            if (cand in CALL_SIGN_STOPLIST) continue
            if (cand.length == 3 &&
                cand !in KNOWN_ALL_AFFILIATE_CALLSIGNS &&
                cand !in CONTEXT_CALL_SIGNS &&
                cand !in KNOWN_3LETTER_CALLSIGNS
            ) continue
            return cand
        }
        return ""
    }

    internal fun resolveCallSign(
        title: String,
        tvgName: String,
        rawGroup: String,
        allowAmbiguous: Boolean,
        marketMatcher: CompiledMarketMatcher?,
    ): String {
        extractParenCallSign(title).takeIf { it.isNotEmpty() }?.let { return it }
        extractCallSign(title, tvgName, allowAmbiguous = allowAmbiguous).takeIf { it.isNotEmpty() }?.let { return it }
        return inferLocalCallSign(title, rawGroup, marketMatcher)
    }

    fun extractCallSign(title: String, tvgName: String, allowAmbiguous: Boolean = true): String {
        val combined = normalizeProviderText("$title $tvgName").uppercase()
        val hasNetCtx = CALL_SIGN_NET_CTX_RE.containsMatchIn(combined)
        val hasChNum = CALL_SIGN_CH_NUM_RE.containsMatchIn(combined)
        for (m in CALL_SIGN_RE.findAll(combined)) {
            val cand = m.groupValues[1]
            val isParen = "($cand)" in combined
            if (cand in KNOWN_ALL_AFFILIATE_CALLSIGNS) {
                if (cand !in KNOWN_WORD_CALLSIGNS || allowAmbiguous || isParen || hasNetCtx || hasChNum) return cand
                continue
            }
            if (cand in CALL_SIGN_STOPLIST) continue
            if (cand in CONTEXT_CALL_SIGNS && !(isParen || hasNetCtx)) continue
            if (!allowAmbiguous && !(isParen || hasNetCtx || hasChNum)) continue
            return cand
        }
        return ""
    }

    fun detectNetwork(groupTitle: String, title: String, tvgName: String): String {
        var combined = normalizeProviderText("$groupTitle $title $tvgName").uppercase()
        combined = normalizeCanonicalNetworkAliases(combined)
        combined = FOX_NON_SPORTS_EXCLUSIONS_RE.replace(combined, " ")
        val matches = NETWORK_DETECT_RE.findAll(combined).map { it.value }.toList()
        if (matches.isEmpty()) return ""
        val best = if (matches.size == 1) matches[0] else matches.minByOrNull { NETWORK_PRIORITY[it] ?: 999 } ?: matches[0]
        return NETWORK_ALIASES[best] ?: best
    }

    fun detectQualityMetrics(title: String, tvgName: String, groupTitle: String = ""): Pair<Int, Int> {
        val txt = normalizeProviderText("$title $tvgName").uppercase()
        val grp = normalizeProviderText(groupTitle).uppercase()
        val lowFps = LOW_FPS_RE.containsMatchIn(txt) ||
            "30FPS" in txt || "25FPS" in txt || "50FPS" in txt
        var fpsTier = when {
            !lowFps && (RAW_FPS_WORD_RE.containsMatchIn(txt) || RAW_FPS_WORD_RE.containsMatchIn(grp) ||
                HIGH_FPS_TOKENS.any { it in txt || it in grp }) -> 2
            lowFps -> 0
            else -> 1
        }
        val height = when {
            UHD_WORD_RE.containsMatchIn(txt) -> {
                if (!lowFps) fpsTier = maxOf(fpsTier, 2)
                2160
            }
            "FHD" in txt || "1080" in txt -> 1080
            HD_WORD_RE.containsMatchIn(txt) || "720" in txt -> 720
            SD_WORD_RE.containsMatchIn(txt) || "480" in txt -> 480
            UHD_WORD_RE.containsMatchIn(grp) -> {
                if (!lowFps) fpsTier = maxOf(fpsTier, 2)
                2160
            }
            "FHD" in grp || "1080" in grp || grp in FHD_NETWORK_FALLBACK_GROUPS -> {
                if (!lowFps) fpsTier = maxOf(fpsTier, 2)
                1080
            }
            else -> 720
        }
        return fpsTier to height
    }

    private fun isPrimaryMarketAffiliate(
        cs: String,
        matcher: CompiledMarketMatcher,
    ): Boolean = matcher.hasSelectedMarkets && cs.isNotEmpty() && cs in matcher.primaryCallSigns

    private fun isRegionalMarketAffiliate(
        cs: String,
        matcher: CompiledMarketMatcher,
    ): Boolean = matcher.hasSelectedMarkets && cs.isNotEmpty() && cs in matcher.regionalCallSigns

    private fun classifyAffiliate(
        cs: String,
        matcher: CompiledMarketMatcher,
        allowUnconfiguredFallback: Boolean,
    ): ClassificationOutcome? {
        if (isPrimaryMarketAffiliate(cs, matcher)) {
            return ClassificationOutcome("visible", "Local TV")
        }
        if (isRegionalMarketAffiliate(cs, matcher)) {
            return ClassificationOutcome("visible", "Regional TV")
        }
        if (!matcher.hasSelectedMarkets && allowUnconfiguredFallback && cs.isNotEmpty()) {
            return ClassificationOutcome("visible", "US Local TV")
        }
        return null
    }

    private val simpleGroups = mapOf(
        "SPORTS" to "Sports", "NEWS" to "News", "KIDS" to "Kids", "LIFESTYLE" to "Lifestyle",
        "INTERNATIONAL" to "International", "ENTERTAINMENT" to "Entertainment",
        "DOCUMENTARY" to "Documentary", "MUSIC" to "Music", "UNCATEGORIZED" to "Live TV",
    )
    private val eventContext = Regex("""(?i)sport|event|fight|boxing|racing|motorsport|espn|ppv|flo[rw]|ufc|dazn|tennis|basketball|football|baseball|wrestling|hockey|soccer|cricket|rugby|college|olympic|grand prix""")
    private val namedEventKeyword = Regex(
        """(?i)\b(?:grand prix|fight night|(?:\d+-cylinder|[a-z]+cross) nationals|UFC\s+\d{2,3}|wrestlemania|world (?:cup|series) (?:final|qualifier)|championship (?:final|semifinal))\b""",
    )
    private val namedEventMatchupSep = Regex("""(?i)\s+(?:v\.?|vs\.?|versus|at|@)\s+""")
    private val nonEvent = Regex("""(?i)\b(?:24\s*/\s*7|events? only|placeholder|trailers?|preview|countdown|documentary|adult|xxx|porn|erotic|highlights?)\b""")

    private fun hasUnicodeMatchup(title: String): Boolean {
        for (m in namedEventMatchupSep.findAll(title)) {
            val rightIdx = m.range.last + 1
            if (rightIdx >= title.length || !title[rightIdx].isLetterOrDigit()) continue
            val sep = m.value.trim().lowercase()
            if (sep == "at") {
                var rEnd = rightIdx
                while (rEnd < title.length && (title[rEnd].isLetterOrDigit() || title[rEnd] == ':')) rEnd++
                val rightTok = title.substring(rightIdx, rEnd)
                if (EVENT_TIME_WORD_RE.matches(rightTok)) continue
            }
            val leftEnd = m.range.first - 1
            if (leftEnd < 0) continue
            var i = leftEnd
            while (i >= 0 && (title[i].isLetterOrDigit() || title[i] == '.' || title[i] == '\'' || title[i] == '-')) {
                i--
            }
            val tokenStart = i + 1
            if (tokenStart <= leftEnd && title[tokenStart].isLetterOrDigit()) {
                return true
            }
        }
        return false
    }

    fun isEventContext(group: String): Boolean = eventContext.containsMatchIn(group)

    /** Guides fill the gaps on team and event channels with a title or subtitle that names the team but shows nothing to record. */
    fun isGuideFiller(title: String, subtitle: String = ""): Boolean =
        GUIDE_FILLER_RE.containsMatchIn(title) || GUIDE_FILLER_RE.containsMatchIn(subtitle)

    fun isNamedProviderEvent(title: String): Boolean =
        (namedEventKeyword.containsMatchIn(title) || hasUnicodeMatchup(title)) && !nonEvent.containsMatchIn(title)

    private fun isDayFirstGroup(grpNorm: String): Boolean =
        DAY_FIRST_GROUP_RE.containsMatchIn(grpNorm)

    fun isActiveDynamicEvent(
        titleClean: String,
        addedTs: Long = 0L,
        nowTs: Long = Clock.System.now().toEpochMilliseconds() / 1000L,
        refDate: LocalDate? = null,
        dayFirst: Boolean = false,
    ): Boolean {
        val t = titleClean.trim()
        if (t.isEmpty()) return false
        if (SPANISH_NOISE_RE.containsMatchIn(t) || TRAILING_LANG_ES_RE.containsMatchIn(t) || isDividerOrPlaceholder(t)) {
            return false
        }
        if (ENDED_EVENT_RE.containsMatchIn(t) || EMPTY_EVENT_PHRASE_RE.containsMatchIn(t) ||
            COLON_SLOT_ONLY_RE.matches(t) || TRAILING_EMPTY_DELIM_RE.containsMatchIn(t)
        ) {
            return false
        }
        if (GENERIC_EVENT_SLOT_RE.matches(t)) return false

        val resolvedRefDate = refDate ?: Instant.fromEpochSeconds(nowTs).toLocalDateTime(TimeZone.currentSystemDefault()).date
        val refYear = resolvedRefDate.year

        fun dayDelta(year: Int, month1Based: Int, day: Int): Int? {
            if (month1Based !in 1..12 || day !in 1..31) return null
            val evDate = runCatching { LocalDate(year, month1Based, day) }.getOrNull() ?: return null
            return resolvedRefDate.daysUntil(evDate)
        }

        var hasFreshDate = false
        val isoM = ISO_EVENT_DATE_RE.find(t)
        if (isoM != null) {
            val d = dayDelta(
                isoM.groupValues[1].toIntOrNull() ?: 0,
                isoM.groupValues[2].toIntOrNull() ?: 0,
                isoM.groupValues[3].toIntOrNull() ?: 0,
            ) ?: return false
            if (d < -2 || d > 14) return false
            hasFreshDate = true
        } else {
            val dayMonM = DAY_MONTH_RE.find(t)
            val monM = if (dayMonM == null) AT_MONTH_DAY_RE.find(t) else null
            if (dayMonM != null || monM != null) {
                val monNum = MONTH_MAP[
                    (if (dayMonM != null) dayMonM.groupValues[2] else monM!!.groupValues[1]).lowercase().take(3),
                ] ?: 0
                val dayNum = (if (dayMonM != null) dayMonM.groupValues[1] else monM!!.groupValues[2]).toIntOrNull() ?: 0
                var bestDelta: Int? = null
                val dateEnd = (dayMonM ?: monM!!).range.last + 1
                    val explicitYear = NAMED_DATE_YEAR.find(t.substring(dateEnd))?.groupValues?.get(1)?.toIntOrNull()
                    val years = if (explicitYear == null) (refYear - 1)..(refYear + 1) else explicitYear..explicitYear
                    for (yr in years) {
                    val d = dayDelta(yr, monNum, dayNum) ?: continue
                    if (bestDelta == null || kotlin.math.abs(d) < kotlin.math.abs(bestDelta)) {
                        bestDelta = d
                    }
                }
                if (bestDelta == null || bestDelta < -2 || bestDelta > 14) return false
                hasFreshDate = true
            } else {
                val slashM = SLASH_MONTH_DAY_RE.find(t)
                if (slashM != null) {
                    val firstNum = slashM.groupValues[1].toIntOrNull() ?: 0
                    val secondNum = slashM.groupValues[2].toIntOrNull() ?: 0
                    val (monNum, dayNum) = when {
                        firstNum > 12 && secondNum in 1..12 -> secondNum to firstNum
                        secondNum > 12 && firstNum in 1..12 -> firstNum to secondNum
                        dayFirst -> secondNum to firstNum
                        else -> firstNum to secondNum
                    }
                    val yrRaw = slashM.groupValues[3]
                    if (yrRaw.isNotEmpty() || (firstNum to secondNum) !in SLASH_SCORE_AMBIGUOUS) {
                        val yrList = if (yrRaw.isNotEmpty()) {
                            val yi = yrRaw.toIntOrNull() ?: 0
                            listOf(if (yi < 100) yi + 2000 else yi)
                        } else {
                            listOf(refYear - 1, refYear, refYear + 1)
                        }
                        var bestDelta: Int? = null
                        for (yr in yrList) {
                            val d = dayDelta(yr, monNum, dayNum) ?: continue
                            if (bestDelta == null || kotlin.math.abs(d) < kotlin.math.abs(bestDelta)) {
                                bestDelta = d
                            }
                        }
                        if (bestDelta == null || bestDelta < -2 || bestDelta > 14) return false
                        hasFreshDate = true
                    }
                }
            }
        }

        if (addedTs > 0L && !hasFreshDate && (nowTs - addedTs) > 10L * 86_400L) {
            return false
        }
        if (ACTIVE_EVENT_SIGNAL_RE.containsMatchIn(t)) return true

        val stripped = EVENT_STRIP_WORDS_RE.replace(t, " ")
        return ALPHA3_RE.containsMatchIn(stripped)
    }

    fun classifyChannelGroup(
        mode: ClassificationMode,
        includeUnmatchedGroups: Boolean,
        groupTitle: String,
        title: String,
        tvgName: String,
        addedTs: Long = 0L,
        nowTs: Long = Clock.System.now().toEpochMilliseconds() / 1000L,
        marketMatcher: CompiledMarketMatcher = CompiledMarketMatcher(false, emptySet(), emptySet()),
        refDate: LocalDate? = null,
    ): ClassificationOutcome {
        val grpClean = normalizeProviderText(groupTitle)
        val grpNorm = grpClean.uppercase()
        val grpBase = stripGroupQualitySuffix(grpNorm)
        val titleRaw = title.trim()
        val titleClean = normalizeProviderText(title)
        val tvgClean = normalizeProviderText(tvgName)
        val combined = "$titleClean $tvgClean".trim()
        val combinedUp = combined.uppercase()

        if (mode == ClassificationMode.CURATED_PASSTHROUGH) {
            if (isDividerOrPlaceholder(titleClean)) {
                return ClassificationOutcome("dropped", "Dropped")
            }
            val effectiveBucket = grpClean.ifBlank { "Live TV" }
            return ClassificationOutcome("visible", effectiveBucket)
        }

        // RAW_PROVIDER_SMART_FILTER mode
        if (SPANISH_NOISE_RE.containsMatchIn(combined) ||
            SPANISH_NOISE_RE.containsMatchIn(grpClean) ||
            TRAILING_LANG_ES_RE.containsMatchIn(titleClean) ||
            TRAILING_LANG_ES_RE.containsMatchIn(titleRaw)
        ) {
            return ClassificationOutcome("dropped", "Dropped")
        }
        if (isDividerOrPlaceholder(titleClean) ||
            (tvgClean.isNotEmpty() && isDividerOrPlaceholder(tvgClean))
        ) {
            if (grpNorm !in EVENT_3840P_GROUPS_NORM && grpBase !in EVENT_3840P_GROUPS_NORM) {
                return ClassificationOutcome("dropped", "Dropped")
            }
        }

        if (isNamedProviderEvent(titleClean) && isEventContext(grpClean) &&
            isActiveDynamicEvent(titleClean, addedTs, nowTs, refDate, dayFirst = isDayFirstGroup(grpNorm))) {
            return ClassificationOutcome("visible", "Live Events")
        }
        simpleGroups[grpNorm]?.let { return ClassificationOutcome("visible", it) }
        if (grpNorm in EVENT_3840P_GROUPS_NORM || grpBase in EVENT_3840P_GROUPS_NORM) {
            return if (US_SPORTS_4K_RE.containsMatchIn(combined) ||
                detectNetwork("", titleClean, tvgClean) in MIXED_SPORTS_NETWORKS
            ) {
                ClassificationOutcome("visible", "US Sports")
            } else {
                ClassificationOutcome("dropped", "Dropped")
            }
        }

        if (grpNorm in LIVE_EVENT_GROUPS_NORM || grpBase in LIVE_EVENT_GROUPS_NORM) {
            if (NFL_REDZONE_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("visible", "US Sports")
            }
            if (SKY_SPORTS_NFL_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("hidden_pool", "Hidden UK/CA Sports")
            }
            return if (isActiveDynamicEvent(titleClean, addedTs = addedTs, nowTs = nowTs, refDate = refDate, dayFirst = isDayFirstGroup(grpNorm))) {
                ClassificationOutcome("visible", "Live Events")
            } else {
                ClassificationOutcome("dropped", "Dropped")
            }
        }

        if ("ESPN+" in combinedUp || PPV_OR_EVENT_COMBINED_RE.containsMatchIn(combined)) {
            if (grpNorm !in HIDDEN_UK_CA_SPORTS_GROUPS_NORM && grpBase !in HIDDEN_UK_CA_SPORTS_GROUPS_NORM) {
                return ClassificationOutcome("dropped", "Dropped")
            }
        }

        VISIBLE_CABLE_GROUP_MAP_NORM[grpNorm]?.let { bucket ->
            if (bucket == "US Movies" && US_24_7_LOOP_RE.containsMatchIn(titleClean)) {
                return ClassificationOutcome("dropped", "Dropped")
            }
            if (bucket == "US Entertainment" && DOC_CHANNEL_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("visible", "US Documentaries")
            }
            return ClassificationOutcome("visible", bucket)
        }
        VISIBLE_CABLE_GROUP_MAP_NORM[grpBase]?.let { bucket ->
            if (bucket == "US Movies" && US_24_7_LOOP_RE.containsMatchIn(titleClean)) {
                return ClassificationOutcome("dropped", "Dropped")
            }
            if (bucket == "US Entertainment" && DOC_CHANNEL_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("visible", "US Documentaries")
            }
            return ClassificationOutcome("visible", bucket)
        }

        if (grpNorm in NFL_TEAMS_LINEAR_GROUPS_NORM || grpBase in NFL_TEAMS_LINEAR_GROUPS_NORM) {
            if (NFL_NET_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("visible", "US Sports")
            }
            if (NFL_TEAMS_PLAYER_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("hidden_pool", "Hidden US Team Feeds")
            }
            return ClassificationOutcome("dropped", "Dropped")
        }

        if (grpNorm in TEAM_FEED_GROUPS_NORM || grpBase in TEAM_FEED_GROUPS_NORM) {
            return if (!DIVIDER_PLACEHOLDER_RE.containsMatchIn(titleClean)) {
                ClassificationOutcome("hidden_pool", "Hidden US Team Feeds")
            } else {
                ClassificationOutcome("dropped", "Dropped")
            }
        }

        if (grpNorm in UHD_4K_MIXED_GROUPS_NORM || grpBase in UHD_4K_MIXED_GROUPS_NORM) {
            if (NON_ENGLISH_4K_RE.containsMatchIn(titleClean) || NON_ENGLISH_4K_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("dropped", "Dropped")
            }
            if (PPV_ONLY_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("dropped", "Dropped")
            }
            val cs = extractCallSign(titleClean, tvgClean).ifBlank { inferLocalCallSign(titleClean, grpClean, marketMatcher) }
            classifyAffiliate(cs, marketMatcher, allowUnconfiguredFallback = false)?.let { return it }
            if (UK_CA_4K_SPORTS_RE.containsMatchIn(combined)) return ClassificationOutcome("hidden_pool", "Hidden UK/CA Sports")
            if (US_SPORTS_4K_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US Sports")
            if (US_NEWS_4K_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US News")
            if (DOC_CHANNEL_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US Documentaries")
            if (US_MOVIES_4K_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US Movies")
            if (US_ENT_4K_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US Entertainment")
            return ClassificationOutcome("dropped", "Dropped")
        }

        if (grpNorm in US_BROADCAST_GROUPS_NORM || grpBase in US_BROADCAST_GROUPS_NORM) {
            val cs = extractCallSign(titleClean, tvgClean).ifBlank { inferLocalCallSign(titleClean, grpClean, marketMatcher) }
            classifyAffiliate(cs, marketMatcher, allowUnconfiguredFallback = true)?.let { return it }
            if (cs.isEmpty()) {
                if (detectNetwork("", titleClean, tvgClean) in MIXED_SPORTS_NETWORKS ||
                    MIXED_SPORTS_RSN_RE.containsMatchIn(combined)
                ) {
                    return ClassificationOutcome("visible", "US Sports")
                }
                if (US_NEWS_MIXED_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US News")
            }
            return ClassificationOutcome("hidden_pool", "Hidden US Affiliates")
        }

        if (grpNorm in MIXED_US_TV_GROUPS_NORM || grpBase in MIXED_US_TV_GROUPS_NORM) {
            if ("ESPN+" in combinedUp || PPV_ONLY_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("dropped", "Dropped")
            }
            val cs = extractCallSign(titleClean, tvgClean, allowAmbiguous = false).ifBlank {
                inferLocalCallSign(titleClean, grpClean, marketMatcher)
            }
            classifyAffiliate(cs, marketMatcher, allowUnconfiguredFallback = false)?.let { return it }
            if (detectNetwork("", titleClean, tvgClean) in MIXED_SPORTS_NETWORKS ||
                MIXED_SPORTS_RSN_RE.containsMatchIn(combined)
            ) {
                return ClassificationOutcome("visible", "US Sports")
            }
            if (DOC_CHANNEL_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US Documentaries")
            if (US_NEWS_MIXED_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US News")
            if (US_KIDS_MIXED_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US Kids")
            if (US_MOVIES_4K_RE.containsMatchIn(combined) || US_MOVIES_MIXED_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("visible", "US Movies")
            }
            if (cs.isNotEmpty()) return ClassificationOutcome("hidden_pool", "Hidden US Affiliates")
            if (US_ENT_MIXED_RE.containsMatchIn(combined)) return ClassificationOutcome("visible", "US Entertainment")
            return ClassificationOutcome("dropped", "Dropped")
        }

        if (grpNorm in HIDDEN_UK_CA_SPORTS_GROUPS_NORM || grpBase in HIDDEN_UK_CA_SPORTS_GROUPS_NORM) {
            if (SPORTSNET_PLUS_RE.containsMatchIn(combined)) {
                return if (isActiveDynamicEvent(titleClean, addedTs = addedTs, nowTs = nowTs, refDate = refDate, dayFirst = isDayFirstGroup(grpNorm))) {
                    ClassificationOutcome("visible", "Live Events")
                } else {
                    ClassificationOutcome("dropped", "Dropped")
                }
            }
            if (PPV_OR_EVENT_COMBINED_RE.containsMatchIn(combined)) {
                return ClassificationOutcome("dropped", "Dropped")
            }
            return ClassificationOutcome("hidden_pool", "Hidden UK/CA Sports")
        }

        return if (includeUnmatchedGroups && grpClean.isNotEmpty()) {
            ClassificationOutcome("visible", grpClean)
        } else {
            ClassificationOutcome("dropped", "Dropped")
        }
    }

    /**
     * Source-agnostic canonical key pair `(primaryCanonicalKey, secondaryNetworkKey)` enabling
     * deduplication AND cross-source failover linking between enabled playlists and providers.
     */
    private val LEGACY_QUALITY_NOISE_WORDS = setOf(
        "RAW", "60FPS", "30FPS", "25FPS", "50FPS", "PAL", "FPS", "60", "30", "FHD", "UHD", "4K",
        "3840P", "2160P", "1080P", "720P", "480P", "HD", "SD", "HDTV", "HEVC", "H265", "H264",
        "VIP", "BACKUP", "BACK", "UP", "CHANNEL", "NETWORK", "A1", "A2", "A3", "B1", "B2",
        "US", "USA", "S", "THE", "NATIONAL", "NATL",
    )
    private val LEGACY_QUALITY_ONLY_WORDS = setOf(
        "RAW", "60FPS", "30FPS", "25FPS", "50FPS", "PAL", "FPS", "60", "30", "FHD", "UHD", "4K",
        "3840P", "2160P", "1080P", "720P", "480P", "HD", "SD", "HDTV", "HEVC", "H265", "H264",
        "VIP", "BACKUP", "BACK", "UP", "A1", "A2", "A3", "B1", "B2",
    )
    private val LEGACY_CALL_SIGN_RE = Regex("""\b([KW][A-Z]{2,3})(?:\d{1,2})?(?:-TV|-DT|-CD|-LP|-D\d+)?\b""")

    private fun extractCallSignLegacy380(title: String, tvgName: String, allowAmbiguous: Boolean): String {
        val combined = normalizeProviderText("$title $tvgName").uppercase()
        val hasNetCtx = CALL_SIGN_NET_CTX_RE.containsMatchIn(combined)
        for (m in LEGACY_CALL_SIGN_RE.findAll(combined)) {
            val cand = m.groupValues[1]
            if (cand in KNOWN_ALL_AFFILIATE_CALLSIGNS) return cand
            if (cand in CALL_SIGN_STOPLIST) continue
            val isParen = "($cand)" in combined
            if (cand in CONTEXT_CALL_SIGNS && !(isParen || hasNetCtx)) continue
            if (!allowAmbiguous && !(isParen || hasNetCtx)) continue
            return cand
        }
        return ""
    }

    private fun regionSuffixForCountry(country: String?): String =
        country?.takeUnless { it == "US" }?.let { "@$it" }.orEmpty()

    private fun isAffiliateEligibleBucket(bucket: String): Boolean =
        bucket in AFFILIATE_BUCKETS || bucket !in BUCKET_ORDER || bucket == "Live TV"

    private fun formatCallSignKey(cs: String, digital: String?, region: String): String =
        if (digital == null) "cs:$cs$region" else "cs:$cs-D$digital$region"

    private fun selectEffectiveLinearWords(
        rawWords: List<String>,
        noiseWords: Set<String>,
        qualityOnlyWords: Set<String>,
    ): List<String> {
        val filteredWords = rawWords.filter { it !in noiseWords }
        return if (filteredWords.any { w -> w.any(Char::isLetter) }) {
            filteredWords
        } else {
            rawWords.filter { it !in qualityOnlyWords }.ifEmpty { rawWords }
        }
    }

    private fun formatLinearPrimaryKey(linTok: String, channelId: String, bucket: String): String = when {
        linTok.isEmpty() -> "id:$channelId"
        bucket == "Live Events" -> "ev:$linTok"
        else -> "lin:$linTok"
    }

    /**
     * Computes the canonical key that Dialbird 3.8.0 produced for the supplied channel fields, so
     * bookings, parental locks, and companion schedules created before 3.8.1's A8 key cleanup still
     * recognise the same channel without allocating a full [ChannelEntity].
     */
    internal fun legacyCanonicalKey380(
        channelId: String,
        title: String,
        tvgName: String,
        bucket: String,
        rawGroup: String,
        callSign: String,
        canonicalKey: String,
    ): String {
        if (canonicalKey.startsWith(DISPATCHARR_CANONICAL_PREFIX)) return canonicalKey
        val country = CountryChannelFilter.detectFromTitle(title)
            ?: CountryChannelFilter.detectFromGroupLegacy380(rawGroup)
        val region = regionSuffixForCountry(country)
        val isAffiliateEligible = isAffiliateEligibleBucket(bucket)
        val cs = if (isAffiliateEligible) {
            extractCallSignLegacy380(title, tvgName, allowAmbiguous = bucket in AFFILIATE_BUCKETS)
                .ifEmpty {
                    if (bucket in AFFILIATE_BUCKETS) callSign.trim().uppercase() else ""
                }
        } else {
            ""
        }
        if (cs.isNotEmpty() && isAffiliateEligible) {
            val digital = LEGACY_CALL_SIGN_RE.findAll(title.uppercase()).firstOrNull {
                it.groupValues[1] == cs && it.value.substringAfterLast("-D", "").toIntOrNull() != null
            }?.value?.substringAfterLast("-D")
            return formatCallSignKey(cs, digital, region)
        }
        var cleaned = stripLeadingLinearPrefix(normalizeProviderText(title).uppercase())
        cleaned = TRAILING_VARIANT_TAG_RE.replace(cleaned, " ")
        cleaned = normalizeCanonicalNetworkAliases(cleaned)
        cleaned = TIMESHIFT_PLUS_RE.replace(cleaned, " PLUS$1 ").replace("+", " PLUS ")
        val rawWords = UnicodeTextUtils.splitAlnum(cleaned)
        val effectiveWords = selectEffectiveLinearWords(rawWords, LEGACY_QUALITY_NOISE_WORDS, LEGACY_QUALITY_ONLY_WORDS)
        val linTok = effectiveWords.joinToString(" ")
        return formatLinearPrimaryKey(linTok, channelId, bucket) + region
    }

    internal fun legacyCanonicalKey380(ch: ChannelEntity): String = legacyCanonicalKey380(
        channelId = ch.channelId,
        title = ch.title,
        tvgName = ch.tvgName,
        bucket = ch.bucket,
        rawGroup = ch.rawGroup,
        callSign = ch.callSign,
        canonicalKey = ch.canonicalKey,
    )

    fun canonicalChannelIdentity(
        channelId: String,
        title: String,
        rawGroup: String,
        bucket: String,
        visibility: String,
        callSign: String,
        network: String,
        marketMatcher: CompiledMarketMatcher? = null,
        callSignAlreadyInferred: Boolean = false,
    ): Pair<String, String> {
        val hasTitleTag = CountryChannelFilter.hasLeadingPrefixTag(title)
        val country = CountryChannelFilter.detectFromTitle(title)
            ?: if (!hasTitleTag) CountryChannelFilter.detectFromGroup(rawGroup) else null
        // Preserve existing keys for untagged and US feeds, distinguish explicit foreign markets.
        val region = regionSuffixForCountry(country)
        var cs = callSign.trim().uppercase()
        val isAffiliateEligible = isAffiliateEligibleBucket(bucket)
        if (cs.isEmpty() && isAffiliateEligible && !callSignAlreadyInferred) {
            cs = resolveCallSign(title = title, tvgName = "", rawGroup = rawGroup, allowAmbiguous = false, marketMatcher = marketMatcher)
        }
        if (cs.isNotEmpty() && isAffiliateEligible) {
            val titleUp = normalizeProviderText(title).uppercase()
            val digital = CALL_SIGN_RE.findAll(titleUp).firstOrNull { m ->
                m.groupValues[1] == cs && DIGITAL_SUBCHANNEL_RE.containsMatchIn(m.value)
            }?.value?.let { DIGITAL_SUBCHANNEL_RE.find(it)?.groupValues?.get(1) }
            return formatCallSignKey(cs, digital, region) to ""
        }

        var cleaned = stripLinearPrefixLayers(normalizeProviderText(title).uppercase())
        cleaned = TRAILING_VARIANT_TAG_RE.replace(cleaned, " ")
        cleaned = PRE_NOISE_PHRASE_RE.replace(cleaned, " ")
        cleaned = normalizeCanonicalNetworkAliases(cleaned)
        cleaned = TIMESHIFT_PLUS_RE.replace(cleaned, " PLUS$1 ").replace("+", " PLUS ")
        val rawWordsAll = UnicodeTextUtils.splitAlnum(cleaned)
        val rawWords = if (country != null && rawWordsAll.size > 1 &&
            (rawWordsAll[0] == country || (country == "UK" && rawWordsAll[0] == "GB"))
        ) {
            rawWordsAll.drop(1)
        } else {
            rawWordsAll
        }
        // Fallback to quality-stripped raw tokens when noise stripping leaves no letters
        // (e.g. "USA Network HD" or "Channel 4 HD") so distinct networks never collapse (M70).
        val effectiveWords = selectEffectiveLinearWords(rawWords, QUALITY_NOISE_WORDS, QUALITY_ONLY_WORDS)
            .map { if (it == "SPORTS") "SPORT" else it }
        val linTok = UnicodeTextUtils.collapseLetterDigitGap(effectiveWords.joinToString(" "))
        val primaryKey = formatLinearPrimaryKey(linTok, channelId, bucket)

        var secondaryKey = ""
        val netUp = network.trim().uppercase()
        if (visibility == "visible" &&
            bucket != "Live Events" &&
            netUp in UNAMBIGUOUS_NATIONAL_NETS &&
            !REGIONAL_QUALIFIER_RE.containsMatchIn(cleaned)
        ) {
            secondaryKey = "net:$netUp"
        }
        return primaryKey + region to if (secondaryKey.isEmpty()) "" else secondaryKey + region
    }

    fun sha256Hex16(sourceId: String, key: String): String {
        val digest = PlatformCrypto.sha256("$sourceId|$key".encodeToByteArray())
        val hex = CharArray(16)
        for (i in 0 until 8) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = HEX_CHARS[v ushr 4]
            hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return hex.concatToString()
    }

    fun makeDeterministicChannelId(sourceId: String, streamRef: String): String {
        val stableKey = XTREAM_LIVE_EXT_RE.replace(streamRef, "xtream:live:$1.ts")
        return "ch_${sha256Hex16(sourceId, stableKey)}"
    }

    private val EMPTY_MARKET_MATCHER = CompiledMarketMatcher(false, emptySet(), emptySet())

    private fun buildChannelNormBlob(title: String, tvgName: String): String {
        val raw = if (tvgName.isBlank() || tvgName.equals(title, ignoreCase = true)) {
            title
        } else {
            "$title $tvgName"
        }
        return normalizeSearchBlob(raw)
    }

    fun streamingMapper(
        source: PlaylistSourceEntity,
        nowEpochSec: Long,
        marketPrefs: UserMarketPrefs,
        precompiledMatcher: CompiledMarketMatcher? = null,
    ): (MappedChannelCandidate) -> ChannelEntity? {
        val mode = ClassificationMode.fromString(source.classificationMode)
        val matcher = precompiledMatcher ?: if (mode == ClassificationMode.CURATED_PASSTHROUGH && marketPrefs.allMetros.isEmpty()) {
            EMPTY_MARKET_MATCHER
        } else {
            compileMarketMatcher(marketPrefs)
        }
        val refDate = if (mode == ClassificationMode.CURATED_PASSTHROUGH) {
            null
        } else {
            Instant.fromEpochSeconds(nowEpochSec).toLocalDateTime(TimeZone.currentSystemDefault()).date
        }
        return { candidate -> mapCandidateWithMatcher(source, mode, candidate, candidate.sortOrder, nowEpochSec, matcher, refDate) }
    }

    private fun mapCandidateWithMatcher(
        source: PlaylistSourceEntity,
        mode: ClassificationMode,
        cand: MappedChannelCandidate,
        idx: Int,
        nowEpochSec: Long,
        marketMatcher: CompiledMarketMatcher,
        refDate: LocalDate? = null,
    ): ChannelEntity? {
        val grp = sanitizeMetadataField(normalizeDisplayText(cand.rawGroup)).ifBlank { "Uncategorized" }
        val tvgId = sanitizeMetadataField(cand.tvgId)
        val tvgName = sanitizeMetadataField(normalizeDisplayText(cand.tvgName))
        val title = sanitizeMetadataField(normalizeDisplayText(cand.title.ifBlank { tvgName }.ifBlank { "Untitled" }))
            .ifBlank { "Untitled" }

        val outcome = classifyChannelGroup(
            mode = mode,
            includeUnmatchedGroups = source.includeUnmatchedGroups,
            groupTitle = grp,
            title = title,
            tvgName = tvgName,
            addedTs = cand.addedEpochSec,
            nowTs = nowEpochSec,
            marketMatcher = marketMatcher,
            refDate = refDate,
        )
        if (outcome.visibility == "dropped") return null

        val channelId = makeDeterministicChannelId(source.id, cand.identityKey.ifBlank { cand.streamRef })
        val affiliateLookup = outcome.bucket in AFFILIATE_BUCKETS || mode == ClassificationMode.CURATED_PASSTHROUGH
        val cs = if (affiliateLookup) {
            val allowAmb = mode == ClassificationMode.RAW_PROVIDER_SMART_FILTER && outcome.bucket in AFFILIATE_BUCKETS
            extractParenCallSign(title).ifEmpty {
                extractCallSign(title = title, tvgName = tvgName, allowAmbiguous = allowAmb)
            }.ifEmpty {
                inferLocalCallSign(title, grp, marketMatcher)
            }
        } else {
            // A8: Still extract explicit paren/unambiguous call signs for smart-filtered linear rows outside affiliate buckets.
            resolveCallSign(title = title, tvgName = "", rawGroup = grp, allowAmbiguous = false, marketMatcher = null)
        }
        val net = detectNetwork(grp, title, tvgName)
        val (fpsTier, heightPx) = detectQualityMetrics(title, tvgName, groupTitle = grp)
        val (canonKey, secNetKey) = canonicalChannelIdentity(
            channelId = channelId,
            title = title,
            rawGroup = grp,
            bucket = outcome.bucket,
            visibility = outcome.visibility,
            callSign = cs,
            network = net,
            marketMatcher = marketMatcher,
            callSignAlreadyInferred = affiliateLookup,
        )
        val normBlob = buildChannelNormBlob(title, tvgName)
        val paddedBlob = if (normBlob.isNotEmpty()) " $normBlob " else " "
        val baseOrder = (BUCKET_ORDER_RANK[outcome.bucket] ?: 50) * 1_000_000 + idx.coerceAtMost(MAX_SORT_ORDER_INDEX)

        return ChannelEntity(
            channelId = channelId,
            sourceId = source.id,
            streamRef = cand.streamRef,
            tvgId = tvgId,
            tvgIdLower = tvgId.lowercase().ifEmpty { "dialbird-name:" + channelId },
            tvgName = tvgName,
            title = title,
            rawGroup = grp,
            bucket = outcome.bucket,
            visibility = outcome.visibility,
            channelNumber = cand.channelNumber,
            logoUrl = cand.logoUrl,
            callSign = cs,
            network = net,
            canonicalKey = canonKey,
            secondaryNetworkKey = secNetKey,
            fpsTier = fpsTier,
            heightPx = heightPx,
            hasCatchup = cand.hasCatchup,
            catchupType = cand.catchupType,
            catchupDays = cand.catchupDays,
            catchupSource = cand.catchupSource,
            streamUserAgent = cand.streamUserAgent,
            streamReferer = cand.streamReferer,
            normBlob = normBlob,
            paddedBlob = paddedBlob,
            sortOrder = baseOrder,
            drmScheme = cand.drmScheme,
            drmLicenseRef = cand.drmLicenseRef,
            tvgShiftMinutes = cand.tvgShiftMinutes.coerceIn(-1440, 1440),
            catchupCorrectionMinutes = cand.catchupCorrectionMinutes.coerceIn(-1440, 1440),
            streamHeadersRef = StoredStreamHeaders.encode(cand.streamHeaders),
            isAdult = cand.isAdult,
            catchupDisabled = cand.catchupDisabled,
        )
    }

    /** canonicalKey prefix of every Dispatcharr row (see [mapDispatcharrCandidate]). */
    const val DISPATCHARR_CANONICAL_PREFIX: String = "dsp:"

    fun isDispatcharrRow(ch: ChannelEntity): Boolean = ch.canonicalKey.startsWith(DISPATCHARR_CANONICAL_PREFIX)

    private val DISPATCHARR_TEAM_GROUP_RE = Regex("""\bTEAMS?\b""", RegexOption.IGNORE_CASE)
    private val DISPATCHARR_EVENT_GROUP_RE = Regex("""\b(?:EVENTS?|GAMES?|MATCH(?:ES)?|PPV|LIVE SPORTS?)\b""", RegexOption.IGNORE_CASE)
    private val DISPATCHARR_TEAM_LEAGUE_RE = Regex("""\b(?:NFL|NBA|NHL|MLB)\b""", RegexOption.IGNORE_CASE)
    private val SPORTS_SEMANTIC_BUCKETS = setOf("Live Events", "Hidden US Team Feeds", "Hidden UK/CA Sports")

    /**
     * Hidden, never-displayed sports-matching bucket for a Dispatcharr row. Dispatcharr rows keep the server's
     * group-title as their visible bucket, but SportsChannelMatcher keys its tiers on Dialbird's semantic buckets
     * (Live Events / Hidden US Team Feeds / local affiliates). This derives the equivalent semantic class from the
     * raw metadata so locals, team feeds and event channels still match games. Non-Dispatcharr rows return their
     * own bucket unchanged.
     */
    fun sportsMatchBucket(ch: ChannelEntity): String {
        if (!isDispatcharrRow(ch)) return ch.bucket
        val smart = classifyChannelGroup(
            mode = ClassificationMode.RAW_PROVIDER_SMART_FILTER,
            includeUnmatchedGroups = true,
            groupTitle = ch.rawGroup,
            title = ch.title,
            tvgName = ch.tvgName,
        ).bucket
        return when {
            smart in SPORTS_SEMANTIC_BUCKETS -> smart
            ch.callSign.isNotEmpty() && ch.network.isNotEmpty() -> "US Local TV"
            DISPATCHARR_TEAM_GROUP_RE.containsMatchIn(ch.rawGroup) &&
                (DISPATCHARR_TEAM_LEAGUE_RE.containsMatchIn(ch.rawGroup) || DISPATCHARR_TEAM_LEAGUE_RE.containsMatchIn(ch.title)) ->
                "Hidden US Team Feeds"
            DISPATCHARR_TEAM_GROUP_RE.containsMatchIn(ch.rawGroup) || DISPATCHARR_EVENT_GROUP_RE.containsMatchIn(ch.rawGroup) ->
                "Live Events"
            else -> ch.bucket
        }
    }

    /** True when [source] is a Dispatcharr-managed source (single source of truth; no smart rewriting). */
    fun isDispatcharrSource(source: PlaylistSourceEntity?): Boolean =
        source != null && SourceType.fromString(source.sourceType) == SourceType.DISPATCHARR

    /**
     * Maps a Dispatcharr candidate WITHOUT any smart renaming/grouping/filtering/dedup: title, tvg-name,
     * group-title, logo, tvg-chno and M3U order are kept as Dispatcharr publishes them. Call sign, network and
     * quality metrics are still derived as hidden metadata (sports matching, search, parental, multiview).
     * canonicalKey is unique per channel ("dsp:<channelId>") so cross-source dedup never touches these rows.
     */
    fun mapDispatcharrCandidate(source: PlaylistSourceEntity, cand: MappedChannelCandidate): ChannelEntity {
        val channelId = makeDeterministicChannelId(source.id, cand.identityKey.ifBlank { cand.streamRef })
        val tvgId = sanitizeMetadataField(cand.tvgId)
        val tvgName = sanitizeMetadataField(cand.tvgName)
        val title = sanitizeMetadataField(cand.title).ifBlank { tvgName }.ifBlank { "Untitled" }
        val grp = sanitizeMetadataField(cand.rawGroup).ifBlank { "Uncategorized" }
        val cs = extractCallSign(title = title, tvgName = tvgName, allowAmbiguous = false)
        val net = detectNetwork(grp, title, tvgName)
        val (fpsTier, heightPx) = detectQualityMetrics(title, tvgName, groupTitle = grp)
        val normBlob = buildChannelNormBlob(title, tvgName)
        val paddedBlob = if (normBlob.isNotEmpty()) " $normBlob " else " "
        return ChannelEntity(
            channelId = channelId,
            sourceId = source.id,
            streamRef = cand.streamRef,
            tvgId = tvgId,
            tvgIdLower = tvgId.lowercase().ifEmpty { "dialbird-name:" + channelId },
            tvgName = tvgName,
            title = title,
            rawGroup = grp,
            bucket = grp,
            visibility = "visible",
            channelNumber = cand.channelNumber,
            logoUrl = cand.logoUrl,
            callSign = cs,
            network = net,
            canonicalKey = DISPATCHARR_CANONICAL_PREFIX + channelId,
            secondaryNetworkKey = "",
            fpsTier = fpsTier,
            heightPx = heightPx,
            hasCatchup = cand.hasCatchup,
            catchupType = cand.catchupType,
            catchupDays = cand.catchupDays,
            catchupSource = cand.catchupSource,
            streamUserAgent = cand.streamUserAgent,
            streamReferer = cand.streamReferer,
            normBlob = normBlob,
            paddedBlob = paddedBlob,
            sortOrder = cand.sortOrder.coerceAtLeast(0),
            drmScheme = cand.drmScheme,
            drmLicenseRef = cand.drmLicenseRef,
            tvgShiftMinutes = cand.tvgShiftMinutes.coerceIn(-1440, 1440),
            catchupCorrectionMinutes = cand.catchupCorrectionMinutes.coerceIn(-1440, 1440),
            streamHeadersRef = StoredStreamHeaders.encode(cand.streamHeaders),
            isAdult = cand.isAdult,
            catchupDisabled = cand.catchupDisabled,
        )
    }

    /** A8: Recomputes `(callSign, network, canonicalKey, secondaryNetworkKey)` for an already-stored non-Dispatcharr row. */
    fun recomputeStoredRowIdentity(
        source: PlaylistSourceEntity,
        ch: ChannelEntity,
        marketMatcher: CompiledMarketMatcher,
    ): ChannelEntity? {
        if (isDispatcharrSource(source) || isDispatcharrRow(ch)) return null
        if (ch.canonicalKey.isNotEmpty()) {
            val prevKey = legacyCanonicalKey380(ch)
            val matches380 = ch.canonicalKey == prevKey || ChannelFeedKeys.withoutRegion(prevKey) == ch.canonicalKey
            if (!matches380) return null
        }
        val mode = ClassificationMode.fromString(source.classificationMode)
        val affiliateLookup = ch.bucket in AFFILIATE_BUCKETS || mode == ClassificationMode.CURATED_PASSTHROUGH
        val cs = if (affiliateLookup) {
            val allowAmb = mode == ClassificationMode.RAW_PROVIDER_SMART_FILTER && ch.bucket in AFFILIATE_BUCKETS
            extractParenCallSign(ch.title).ifEmpty {
                extractCallSign(title = ch.title, tvgName = ch.tvgName, allowAmbiguous = allowAmb)
            }.ifEmpty {
                inferLocalCallSign(ch.title, ch.rawGroup, marketMatcher)
            }
        } else {
            resolveCallSign(title = ch.title, tvgName = "", rawGroup = ch.rawGroup, allowAmbiguous = false, marketMatcher = null)
        }
        val net = detectNetwork(ch.rawGroup, ch.title, ch.tvgName)
        val (canonKey, secNetKey) = canonicalChannelIdentity(
            channelId = ch.channelId,
            title = ch.title,
            rawGroup = ch.rawGroup,
            bucket = ch.bucket,
            visibility = ch.visibility,
            callSign = cs,
            network = net,
            marketMatcher = marketMatcher,
            callSignAlreadyInferred = affiliateLookup,
        )
        if (cs == ch.callSign && net == ch.network && canonKey == ch.canonicalKey && secNetKey == ch.secondaryNetworkKey) {
            return null
        }
        return ch.copy(callSign = cs, network = net, canonicalKey = canonKey, secondaryNetworkKey = secNetKey)
    }

    /**
     * Re-evaluates Local TV / Regional TV / Hidden US Affiliates visibility & bucket
     * on existing channels when the user updates their chosen Markets/Regions in Onboarding or Settings.
     */
    fun reclassifyExistingChannels(
        source: PlaylistSourceEntity,
        channels: List<ChannelEntity>,
        marketPrefs: UserMarketPrefs,
        matcher: CompiledMarketMatcher = compileMarketMatcher(marketPrefs),
    ): List<ChannelEntity> {
        if (isDispatcharrSource(source)) return emptyList()
        if (ClassificationMode.fromString(source.classificationMode) != ClassificationMode.RAW_PROVIDER_SMART_FILTER) {
            return emptyList()
        }
        val changed = mutableListOf<ChannelEntity>()
        for (ch in channels) {
            if (ch.bucket !in AFFILIATE_BUCKETS) continue
            val cs = extractParenCallSign(ch.title)
                .ifEmpty { ch.callSign }
                .ifEmpty { extractCallSign(ch.title, ch.tvgName, allowAmbiguous = false) }
                .ifEmpty { inferLocalCallSign(ch.title, ch.rawGroup, matcher) }
            val nextOutcome = classifyAffiliate(cs, matcher, allowUnconfiguredFallback = true)
                ?: ClassificationOutcome("hidden_pool", "Hidden US Affiliates")
            val normalizedVis = if (nextOutcome.visibility == "visible") "visible" else nextOutcome.visibility
            val nextVisibility = if (ch.visibility == "standby" && normalizedVis == "visible") "standby" else normalizedVis
            val nextSortOrder = (BUCKET_ORDER_RANK[nextOutcome.bucket] ?: 50) * 1_000_000 + (ch.sortOrder % 1_000_000)
            val (nextCanon, nextSecNet) = canonicalChannelIdentity(
                channelId = ch.channelId,
                title = ch.title,
                rawGroup = ch.rawGroup,
                bucket = nextOutcome.bucket,
                visibility = nextVisibility,
                callSign = cs,
                network = ch.network,
                marketMatcher = matcher,
            )
            if (ch.bucket != nextOutcome.bucket ||
                (ch.visibility != normalizedVis && ch.visibility != "standby") ||
                ch.callSign != cs ||
                ch.sortOrder != nextSortOrder ||
                ch.canonicalKey != nextCanon ||
                ch.secondaryNetworkKey != nextSecNet
            ) {
                changed.add(
                    ch.copy(
                        bucket = nextOutcome.bucket,
                        visibility = nextVisibility,
                        callSign = cs,
                        sortOrder = nextSortOrder,
                        canonicalKey = nextCanon,
                        secondaryNetworkKey = nextSecNet,
                    ),
                )
            }
        }
        return changed
    }

    private fun dedupKey(key: String, visibility: String, bucket: String): String? =
        if ((visibility == "visible" || visibility == "standby") && bucket != "Live Events") key else null

    /** A8: Split `cs:` keys when rows explicitly name different broadcast networks (untitled rows join the station's main network). */
    private fun <T : Any> buildDedupGroupKeys(
        rows: List<T>,
        canonicalKeyOf: (T) -> String,
        titleOf: (T) -> String,
        visibilityOf: (T) -> String,
        bucketOf: (T) -> String,
    ): List<String?> {
        val rawKeys = ArrayList<String?>(rows.size)
        val csIndicesByKey = HashMap<String, MutableList<Int>>()
        for (i in rows.indices) {
            val row = rows[i]
            val dk = dedupKey(canonicalKeyOf(row), visibilityOf(row), bucketOf(row))
            rawKeys.add(dk)
            if (dk != null && dk.startsWith("cs:")) {
                csIndicesByKey.getOrPut(dk) { ArrayList(2) }.add(i)
            }
        }
        for ((baseKey, indices) in csIndicesByKey) {
            if (indices.size < 2) continue
            val netCounts = HashMap<String, Int>()
            val rowNets = Array(indices.size) { "" }
            for (k in indices.indices) {
                val net = detectSubchannelNetwork(titleOf(rows[indices[k]]))
                rowNets[k] = net
                if (net.isNotEmpty()) netCounts[net] = (netCounts[net] ?: 0) + 1
            }
            if (netCounts.size < 2) continue
            val mainNet = netCounts.entries.maxByOrNull { it.value }!!.key
            for (k in indices.indices) {
                val effNet = rowNets[k].ifEmpty { mainNet }
                rawKeys[indices[k]] = "$baseKey|$effNet"
            }
        }
        return rawKeys
    }

    private fun resolveDedupTargetVisibility(
        channelId: String,
        sourceId: String,
        visibility: String,
        winnerId: String?,
        winnerSourceId: String?,
        sourcesById: Map<String, PlaylistSourceEntity>,
    ): String {
        if (winnerId == null) return visibility
        if (winnerId == channelId) return "visible"
        if (winnerSourceId == sourceId &&
            sourcesById[sourceId]?.classificationMode == ClassificationMode.CURATED_PASSTHROUGH.name
        ) return "visible"
        return "standby"
    }

    private fun <T : Any> selectDedupWinners(
        rows: List<T>,
        groupKeys: List<String?>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        preferredIds: Set<String>,
        channelIdOf: (T) -> String,
        sourceIdOf: (T) -> String,
        fpsTierOf: (T) -> Int,
        heightPxOf: (T) -> Int,
        channelNumberOf: (T) -> Int?,
        titleOf: (T) -> String,
    ): Map<String, T> {
        val rank = compareBy<T>(
            { if (channelIdOf(it) in preferredIds) 0 else 1 },
            { sourcesById[sourceIdOf(it)]?.priority ?: 100 },
            { -fpsTierOf(it) },
            { -heightPxOf(it) },
            { channelNumberOf(it) ?: Int.MAX_VALUE },
            { titleOf(it).uppercase() },
        )
        val winnersByKey = HashMap<String, T>()
        for (i in rows.indices) {
            val key = groupKeys[i] ?: continue
            val row = rows[i]
            val current = winnersByKey[key]
            if (current == null || rank.compare(row, current) < 0) winnersByKey[key] = row
        }
        return winnersByKey
    }

    /**
     * Deduplicates visible linear channels across all enabled sources and resets demoted `standby`
     * peers back to `visible` when a higher-priority source is disabled/deleted or drops a channel.
     * Prefers [preferredIds] (favorites / customized channels) so user preferences aren't silently stranded (P1-MAP-01).
     */
    fun deduplicateAcrossSources(
        channels: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
    ): List<ChannelEntity> = deduplicateAcrossSources(channels, sourcesById, emptySet())

    fun deduplicateAcrossSources(
        channels: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        preferredIds: Set<String> = emptySet(),
    ): List<ChannelEntity> {
        if (channels.isEmpty()) return emptyList()
        val groupKeys = buildDedupGroupKeys(channels, { it.canonicalKey }, { it.title }, { it.visibility }, { it.bucket })
        val winnersByKey = selectDedupWinners(
            rows = channels,
            groupKeys = groupKeys,
            sourcesById = sourcesById,
            preferredIds = preferredIds,
            channelIdOf = { it.channelId },
            sourceIdOf = { it.sourceId },
            fpsTierOf = { it.fpsTier },
            heightPxOf = { it.heightPx },
            channelNumberOf = { it.channelNumber },
            titleOf = { it.title },
        )
        return channels.mapIndexed { i, ch ->
            val winner = groupKeys[i]?.let(winnersByKey::get)
            val nextVis = resolveDedupTargetVisibility(
                ch.channelId, ch.sourceId, ch.visibility, winner?.channelId, winner?.sourceId, sourcesById,
            )
            if (nextVis != ch.visibility) ch.copy(visibility = nextVis) else ch
        }
    }

    fun computeDeduplicationDiffs(
        channels: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
    ): List<ChannelEntity> = computeDeduplicationDiffs(channels, sourcesById, emptySet())

    fun computeDeduplicationDiffs(
        channels: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        preferredIds: Set<String> = emptySet(),
    ): List<ChannelEntity> {
        if (channels.isEmpty()) return emptyList()
        val deduped = deduplicateAcrossSources(channels, sourcesById, preferredIds)
        val out = ArrayList<ChannelEntity>()
        for (i in channels.indices) {
            if (channels[i].visibility != deduped[i].visibility) {
                out.add(deduped[i])
            }
        }
        return out
    }

    /** Lightweight dedup diff projection (P2-PERF-01) avoiding full [ChannelEntity] cursor hydration. */
    fun computeDeduplicationRowDiffs(
        rows: List<DedupRow>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        preferredIds: Set<String> = emptySet(),
    ): List<Pair<String, String>> {
        if (rows.isEmpty()) return emptyList()
        val groupKeys = buildDedupGroupKeys(rows, { it.canonicalKey }, { it.title }, { it.visibility }, { it.bucket })
        val winnersByKey = selectDedupWinners(
            rows = rows,
            groupKeys = groupKeys,
            sourcesById = sourcesById,
            preferredIds = preferredIds,
            channelIdOf = { it.channelId },
            sourceIdOf = { it.sourceId },
            fpsTierOf = { it.fpsTier },
            heightPxOf = { it.heightPx },
            channelNumberOf = { it.channelNumber },
            titleOf = { it.title },
        )
        val out = ArrayList<Pair<String, String>>()
        for (i in rows.indices) {
            val row = rows[i]
            val winner = groupKeys[i]?.let(winnersByKey::get)
            val nextVis = resolveDedupTargetVisibility(
                row.channelId, row.sourceId, row.visibility, winner?.channelId, winner?.sourceId, sourcesById,
            )
            if (nextVis != row.visibility) out.add(row.channelId to nextVis)
        }
        return out
    }

    fun isUkCaChannel(ch: ChannelEntity): Boolean {
        val b = ch.bucket.uppercase()
        if (BUCKET_UK_CA_RE.containsMatchIn(b)) return true
        val g = normalizeProviderText(ch.rawGroup).uppercase()
        return g.startsWith("UK|") || g.startsWith("|UK|") || g.startsWith("UK:") || g.startsWith("UK ") ||
            g.startsWith("UK-") || g.startsWith("CA|") || g.startsWith("|CA|") || g.startsWith("CA:") ||
            g.startsWith("CA ") || g.startsWith("CA-") || g.startsWith("CAN|") || g.startsWith("CAN:") ||
            g.startsWith("CAN ") || g.startsWith("CANADA") || g.startsWith("|EN|") || g.startsWith("EN|")
    }

    private val COPY_TIERS = setOf("EN", "ENG", "EU", "VIP", "HD", "FHD", "UHD")
    private val COPY_PREFIX_RE = Regex("""^([A-Z]{2,3})\s*[|:\-]\s*""", RegexOption.IGNORE_CASE)
    private val COPY_BRACKET_RE = Regex("""[\[(][^\])]{1,32}[\])]""")
    private val COPY_NOISE_WORD_RE = Regex(
        """\b(?:4K|UHD|FHD|HD|SD|HEVC|H265|H\.265|H264|H\.264|60FPS|50FPS|30FPS|RAW|VIP|BACKUP|BU|ALT|MIRROR)\b|\b(?:FEED|COPY|BACKUP|CH)\s*\d+\b""",
        RegexOption.IGNORE_CASE,
    )

    private val EPG_LEADING_TIER_TAG_SET = setOf(
        "4K", "UHD", "FHD", "HD", "SD", "HQ", "RAW", "VIP", "HEVC",
        "60FPS", "50FPS", "30FPS", "1080P", "720P", "2160P", "3840P",
        "EN", "ENG", "EU", "NA", "PPV",
    )
    private val EPG_ID_QUALITY_TOKENS = setOf(
        "hd", "fhd", "uhd", "4k", "sd", "hq", "hdtv", "hevc", "h265", "h264", "x265", "x264",
        "raw", "vip", "1080p", "720p", "480p", "2160p", "3840p", "60fps", "50fps", "30fps", "25fps",
        "backup", "bk", "alt", "mirror",
    )
    private val EPG_BRACKET_NOISE_RE = Regex(
        """[\[(]\s*(?:4K|UHD|FHD|HD|SD|HQ|HDTV|HEVC|H\.?265|H\.?264|X265|X264|(?:60|50|30|25)\s*FPS|RAW|VIP|BACKUP(?:\s*\d+)?|BU|ALT|MIRROR|S|P|B|BK|1080P|720P|480P|2160P|3840P|HDR10?|10BIT|8BIT|US|USA|UK|GB|GBR|CA|CAN|AU|AUS|NZ|FR|FRA|DE|DEU|GER|ES|ESP|IT|ITA|PT|PRT|NL|BR|MX|IN|AR|AE|SA|EN|ENG)\s*[\])]""",
        RegexOption.IGNORE_CASE,
    )
    private val EPG_QUALITY_NOISE_RE = Regex(
        """\b(?:4K|UHD|FHD|HD|SD|HQ|HDTV|HEVC|H\.?265|H\.?264|X265|X264|(?:60|50|30|25)\s*FPS|FPS|RAW|VIP|BACKUP(?:\s*\d+)?|MIRROR|1080P|720P|480P|2160P|3840P|HDR10?|10BIT|8BIT)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EPG_GENERIC_STOPLIST = setOf(
        "untitled", "offline", "placeholder", "unknown", "channel", "live", "stream", "tv", "backup", "feed", "test",
    )

    /**
     * Produces country-aware and country-stripped fallback EPG matching keys from a channel
     * `tvg-id`, `tvg-name`, display title, or XMLTV `<channel id>` / `<display-name>`.
     * Pure numeric IDs and `dialbird-name:...` synthetic keys return `null` so only exact matching applies.
     */
    fun normalizeEpgIdentity(raw: String?, fallbackCountry: String? = null): NormalizedEpgIdentity? {
        val clean = normalizeProviderText(raw).trim()
        if (clean.isEmpty() || clean.startsWith("dialbird-name:", ignoreCase = true)) return null

        var detectedCountry = detectEpgCountryCode(clean)
        var working = clean

        // Strip leading country/tier/delimiter prefixes (up to 3 layers, e.g. "|US| 4K| ESPN").
        repeat(3) {
            val next = stripOneEpgLeadingPrefix(working)
            if (next == working) return@repeat
            working = next
        }

        // Strip trailing ID country/quality suffixes on single-token IDs (e.g. "espn_fhd.us", "bbc1.uk2").
        if (!working.contains(' ')) {
            working = stripTrailingIdTags(working) { code ->
                if (detectedCountry == null) detectedCountry = code
            }
        }

        // Preserve "+" semantics ("ESPN+" != "ESPN", "Disney+" != "Disney") before punctuation collapse.
        working = working.replace("+", " plus ")
        working = EPG_BRACKET_NOISE_RE.replace(working, " ")
        working = EPG_QUALITY_NOISE_RE.replace(working, " ")
        working = stripTrailingCountrySuffix(working) { code ->
            if (detectedCountry == null) detectedCountry = code
        }

        var baseKey = UnicodeTextUtils.replaceNonAlnumWithSpace(working.lowercase()).trim()
        baseKey = UnicodeTextUtils.collapseLetterDigitGap(baseKey)
        val alnumCount = baseKey.count { it.isLetterOrDigit() }
        val hasLetter = baseKey.any { it.isLetter() }
        if (alnumCount < 2 || !hasLetter || baseKey in EPG_GENERIC_STOPLIST) return null

        val resolvedCountry = detectedCountry ?: fallbackCountry?.let { CountryChannelFilter.normalizeCode(it) }
        val qualifiedKey = resolvedCountry?.let { "${it.lowercase()}|$baseKey" }
        return NormalizedEpgIdentity(
            countryCode = resolvedCountry,
            baseKey = baseKey,
            qualifiedKey = qualifiedKey,
        )
    }

    private fun detectEpgCountryCode(text: String): String? {
        if (!text.contains(' ')) {
            CountryChannelFilter.detectFromTvgId(text.lowercase())?.let { return it }
            val idxSep = maxOf(text.lastIndexOf('_'), text.lastIndexOf('-'))
            if (idxSep in 2 until text.length - 1) {
                var tail = text.substring(idxSep + 1)
                tail = tail.trimEnd { it.isDigit() }
                if (tail.length in 2..3) {
                    val tailUp = tail.uppercase()
                    val allowSepCountry = tail == tailUp || CountryChannelFilter.isSpaceSafeCountryToken(tailUp, tailUp)
                    if (allowSepCountry) {
                        CountryChannelFilter.countryCodeForAlias(tailUp)?.let { return it }
                    }
                }
            }
        }
        if (!CountryChannelFilter.isProtectedUsPhrase(text.uppercase())) {
            CountryChannelFilter.detectFromTitle(text)?.let { return it }
        }
        // Check trailing bracketed country tag such as "ESPN (US)" or "BBC [UK]"
        val closeIdx = text.length - 1
        if (closeIdx >= 3 && (text[closeIdx] == ')' || text[closeIdx] == ']')) {
            val openChar = if (text[closeIdx] == ')') '(' else '['
            val openIdx = text.lastIndexOf(openChar, closeIdx - 1)
            if (openIdx >= 1 && closeIdx - openIdx <= 5) {
                val inner = text.substring(openIdx + 1, closeIdx).trim().uppercase()
                CountryChannelFilter.countryCodeForAlias(inner)?.let { return it }
            }
        }
        return null
    }

    private fun stripOneEpgLeadingPrefix(input: String): String {
        var s = input.trimStart { it.isWhitespace() || it == '|' || it == ':' || it == '-' || it == '/' || it == '•' || it == '·' || it == '★' }
        if (s.isEmpty()) return input
        val afterCountry = CountryChannelFilter.stripLeadingCountryPrefix(s)
        if (afterCountry != s) return afterCountry.trimStart()
        val sUp = s.uppercase()
        if (CountryChannelFilter.isProtectedUsPhrase(sUp)) return s
        val delimIdx = s.indexOfAny(charArrayOf('|', ':', '-', '/'))
        if (delimIdx in 2..8) {
            val rawPrefix = s.substring(0, delimIdx).trim()
            val prefixUp = rawPrefix.uppercase()
            val subPrefix = prefixUp.substringBefore('-').trim()
            val isRegionOrTag = CountryChannelFilter.isKnownCountryAlias(prefixUp) ||
                CountryChannelFilter.isKnownCountryAlias(subPrefix) ||
                prefixUp in EPG_LEADING_TIER_TAG_SET
            if (isRegionOrTag) {
                val rest = s.substring(delimIdx + 1).trimStart { it.isWhitespace() || it == '|' || it == ':' || it == '-' || it == '/' }
                if (rest.isNotEmpty()) return rest
            }
        }
        return s
    }

    private fun stripTrailingIdTags(input: String, onCountry: (String) -> Unit): String {
        var working = input
        repeat(3) {
            val sepIdx = maxOf(working.lastIndexOf('.'), working.lastIndexOf('_'), working.lastIndexOf('-'))
            if (sepIdx <= 1 || sepIdx >= working.length - 1) return working
            val sep = working[sepIdx]
            val rawTail = working.substring(sepIdx + 1)
            val tailLower = rawTail.lowercase()
            val prefix = working.substring(0, sepIdx)
            if (prefix.count { it.isLetterOrDigit() } < 2) return working
            if (sep == '.') {
                val tldCountry = CountryChannelFilter.detectFromTvgId(working.lowercase())
                if (tldCountry != null) {
                    onCountry(tldCountry)
                    working = prefix
                    return@repeat
                }
            }
            if (tailLower in EPG_ID_QUALITY_TOKENS) {
                working = prefix
                return@repeat
            }
            var alphaTail = rawTail
            alphaTail = alphaTail.trimEnd { it.isDigit() }
            val alphaUpper = alphaTail.uppercase()
            val allowSepCountry = sep == '.' || alphaTail == alphaUpper ||
                CountryChannelFilter.isSpaceSafeCountryToken(alphaUpper, alphaUpper)
            val aliasCountry = if (alphaTail.length in 2..3 && allowSepCountry) {
                CountryChannelFilter.countryCodeForAlias(alphaUpper)
            } else {
                null
            }
            if (aliasCountry != null) {
                onCountry(aliasCountry)
                working = prefix
                return@repeat
            }
            return working
        }
        return working
    }

    private fun stripTrailingCountrySuffix(input: String, onCountry: (String) -> Unit): String {
        val trimmed = input.trimEnd { it.isWhitespace() || it == '|' || it == ':' || it == '-' || it == '/' }
        if (trimmed.isEmpty()) return input
        if (CountryChannelFilter.isProtectedUsPhrase(trimmed.uppercase())) return trimmed
        val lastSepIdx = trimmed.lastIndexOfAny(charArrayOf(' ', '-', '|', ':'))
        if (lastSepIdx <= 0 || lastSepIdx >= trimmed.length - 1) return trimmed
        val sepChar = trimmed[lastSepIdx]
        val rawTail = trimmed.substring(lastSepIdx + 1).trim()
        val upperTail = rawTail.uppercase()
        // Require explicit uppercase token when space-separated so words like "This Is Us" are never stripped.
        val caseOk = sepChar != ' ' || rawTail == upperTail
        if (caseOk && rawTail.length in 2..3 && CountryChannelFilter.isSpaceSafeCountryToken(rawTail, upperTail)) {
            val candidateHead = trimmed.substring(0, lastSepIdx).trimEnd { it.isWhitespace() || it == '-' || it == '|' || it == ':' }
            if (candidateHead.count { it.isLetterOrDigit() } >= 2 && candidateHead.any { it.isLetter() }) {
                CountryChannelFilter.countryCodeForAlias(upperTail)?.let(onCountry)
                return candidateHead
            }
        }
        return trimmed
    }

    fun normalizeCopyFallbackKey(title: String): String {
        var clean = normalizeProviderText(title).trim()
        while (true) {
            val match = COPY_PREFIX_RE.find(clean) ?: break
            val prefix = match.groupValues[1].uppercase()
            if (!CountryChannelFilter.isKnownCountryAlias(prefix) && prefix !in COPY_TIERS) break
            clean = clean.substring(match.range.last + 1)
        }
        clean = COPY_BRACKET_RE.replace(clean, " ")
        clean = COPY_NOISE_WORD_RE.replace(clean, " ")
        clean = TIMESHIFT_PLUS_RE.replace(clean, " PLUS$1 ").replace("+", " PLUS ")
        clean = UnicodeTextUtils.replaceNonAlnumWithSpace(clean.lowercase()).trim()
        val alnumCount = clean.count { it.isLetterOrDigit() }
        return if (clean.any(Char::isLetter) && alnumCount >= 2) clean else ""
    }

    fun selectFailoverPeers(
        target: ChannelEntity,
        candidates: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        triedChannelIds: Set<String> = emptySet(),
        limit: Int = 4,
        healthTiers: Map<String, Pair<Int, Int>> = emptyMap(),
        verifiedStats: Map<String, VerifiedStreamStats> = emptyMap(),
        providerPenalties: Map<String, Int> = emptyMap(),
    ): List<ChannelEntity> {
        val typeMap = sourcesById.mapValues { it.value.sourceType }
        val targetCopyKey = normalizeCopyFallbackKey(target.title)
        val targetCountry = CountryChannelFilter.detectCountry(target)
        val filtered = candidates.filter { cand ->
            cand.channelId != target.channelId && cand.channelId !in triedChannelIds &&
                (targetCountry == null || (CountryChannelFilter.detectCountry(cand) ?: targetCountry) == targetCountry) &&
                ChannelGrouping.allowsAutomaticPeer(target, cand) &&
                !DispatcharrFailoverPolicy.isRedundantHop(target, cand, typeMap)
        }
        val exactSameSrc = mutableListOf<ChannelEntity>()
        val exactAltSrc = mutableListOf<ChannelEntity>()
        val copyAltSrc = mutableListOf<ChannelEntity>()
        val copySameSrc = mutableListOf<ChannelEntity>()
        val netSameSrc = mutableListOf<ChannelEntity>()
        val netAltSrc = mutableListOf<ChannelEntity>()

        val targetPlus = plusMarkers(targetCopyKey)
        for (cand in filtered) {
            val isExact = cand.canonicalKey.isNotEmpty() && cand.canonicalKey == target.canonicalKey
            val sameSrc = cand.sourceId == target.sourceId
            // A8: Never fail over between conflicting broadcast networks sharing a call sign.
            if (!networksCompatibleForSameCallSign(target, cand)) continue
            // P26-03: A base feed and its + subscription or +1/+2 time-shift variant are not interchangeable.
            val candCopyKey = normalizeCopyFallbackKey(cand.title)
            if (!isExact && plusMarkers(candCopyKey) != targetPlus) continue
            val isCopy = !isExact && targetCopyKey.isNotEmpty() && candCopyKey == targetCopyKey
            val isNet = !isExact && !isCopy &&
                target.secondaryNetworkKey.isNotEmpty() &&
                cand.secondaryNetworkKey == target.secondaryNetworkKey
            when {
                isExact && !sameSrc -> exactAltSrc.add(cand)
                isExact && sameSrc -> exactSameSrc.add(cand)
                isCopy && !sameSrc -> copyAltSrc.add(cand)
                isCopy && sameSrc -> copySameSrc.add(cand)
                isNet && !sameSrc -> netAltSrc.add(cand)
                isNet && sameSrc -> netSameSrc.add(cand)
            }
        }

        fun effHeight(c: ChannelEntity): Int =
            verifiedStats[c.channelId]?.takeIf { it.titleHash == c.title.hashCode() }?.height ?: c.heightPx

        fun effFps(c: ChannelEntity): Int =
            verifiedStats[c.channelId]?.takeIf { it.titleHash == c.title.hashCode() }?.fps
                ?: if (c.fpsTier >= 2) 60 else 30

        val cmp = compareBy<ChannelEntity>(
            { healthTiers[it.channelId]?.first ?: 0 },
            { providerPenalties[it.sourceId] ?: 0 },
            { sourcesById[it.sourceId]?.priority ?: 100 },
            { -effHeight(it) },
            { -effFps(it) },
            { it.title.uppercase() },
        )
        exactSameSrc.sortWith(cmp)
        exactAltSrc.sortWith(cmp)
        copyAltSrc.sortWith(cmp)
        copySameSrc.sortWith(cmp)
        netSameSrc.sortWith(cmp)
        netAltSrc.sortWith(cmp)

        // Pass by health tier (0 healthy -> 1 soft penalty -> 2 dead) across prioritized peer buckets.
        val ordered = ArrayList<ChannelEntity>(limit)
        val seen = HashSet<String>()
        val buckets = listOf(exactAltSrc, exactSameSrc, copyAltSrc, copySameSrc, netAltSrc, netSameSrc)
        val pickedPerBucket = IntArray(buckets.size)
        for (tier in 0..2) {
            for (bIdx in buckets.indices) {
                for (c in buckets[bIdx]) {
                    if (ordered.size >= limit || pickedPerBucket[bIdx] >= 2) break
                    val h = (healthTiers[c.channelId]?.first ?: 0).coerceIn(0, 2)
                    if (h == tier && seen.add(c.channelId)) {
                        ordered.add(c)
                        pickedPerBucket[bIdx]++
                    }
                }
            }
        }
        return ordered.take(limit)
    }
}
