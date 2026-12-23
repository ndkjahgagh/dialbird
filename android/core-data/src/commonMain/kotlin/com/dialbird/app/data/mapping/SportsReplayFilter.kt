package com.dialbird.app.data.mapping

import com.dialbird.app.data.UnicodeTextUtils
import com.dialbird.app.data.db.SportsReplayEntity
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * Strict allowlist filtering Xtream VOD categories so ONLY sports game replays
 * (never Movies or TV Series) are ingested.
 */
object SportsReplayFilter {
    private val SPORTS_REPLAY_CAT_RE = Regex(
        """(?:\b(?:SPORTS?\s+REPLAYS?|GAME\s+REPLAYS?|REPLAY\s+ARCHIVE|(?:NFL|NCAAF|CFB|NBA|NCAAB|NHL|MLB|MLS|UFC|MMA|BOXING|WWE|AEW|F1|FORMULA\s*1|NASCAR|INDYCAR|MOTOGP|GOLF|PGA|TENNIS|WNBA|RUGBY|SOCCER|PREMIER\s+LEAGUE|UCL)\s+REPLAYS?|PPV\s+REPLAYS?|FULL\s+MATCH\s+REPLAYS?)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val NON_SPORTS_EXCLUDE_RE = Regex(
        """\b(?:MOVIES?|CINEMA|FILMS?|SERIES|TV\s+SHOWS?|ANIME|CARTOONS?|KIDS|DOCUMENTAR(?:Y|IES)|COMEDY|HORROR|ACTION|DRAMA|THRILLER|ROMANCE|SCI[\s-]*FI|ADULT|XXX|MUSIC|CONCERTS?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val PROTECTED_SPORTS_PHRASES_RE = Regex(
        """\b(?:world\s+series|championship\s+series|division\s+series|wild\s+card\s+series|nascar\s+(?:cup|xfinity|craftsman\s+truck|truck)\s+series|indycar\s+series|stadium\s+series|college\s+world\s+series|music\s+city\s+bowl|music\s+city\s+grand\s+prix)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val EPISODE = Regex("""(?i)\b(?:s\d{1,2}[\s._-]*e\d{1,3}|\d{1,2}x\d{2}|season\s+\d+|episode\s+\d+|talk\s+show|tv\s+show|sitcom|highlights?|preview|podcast|interview|behind\s+the\s+scenes|pregame|postgame)\b""")
    private val EVENT = Regex("""(?i)\b(?:vs\.?|v\.|versus|full\s+(?:game|match|race|fight|event)|game\s+\d+|week\s+\d+|(?:game|match)\s*day\s+\d+|round\s+\d+|qualifying|practice\s+\d+|world\s+(?:cup|series)|super\s+bowl|(?:semi|quarter)[\s-]?finals?|(?:nba|nhl|wnba|ncaa|cup|conference|singles|doubles|men.s|women.s)\s+finals?|playoffs?|ufc\s+\d+|fight\s+night|wrestlemania|day\s+\d+|stage\s+\d+|inning\s+\d+|race\s+\d+)\b""")

    private val DATED_EVENT = Regex("""\b(?:20\d\d[-/.]\d{1,2}[-/.]\d{1,2}|\d{1,2}[-/.]\d{1,2}[-/.](?:20)?\d{2})\b""")
    private val SPORTS_GROUP = Regex("""(?i)\b(?:sports?|sporting events|nba|nhl|nfl|mlb|soccer|football|ufc|mma|boxing|wwe|aew|wrestling|f1|formula\s*1|motogp|nascar|golf|pga|tennis|rugby|wc\s+20\d{2}\s+replays?)\b""")
    private val MATCHUP = Regex("""(?i)\s+(?:vs?\.?|versus|@|at)\s+""")
    private val RELEASE_YEAR = Regex("""\s*\((?:19|20)\d{2}\)\s*$""")
    private val STRONG_EVENT = Regex("""(?i)\b(?:ufc\s+\d{2,}|wrestlemania(?:\s+\w+)?|wimbledon|full\s+(?:game|match|race|fight|event)|(?:game|week|round|stage)\s+\d+|grand slam|royal rumble|fight night|super bowl|world cup|wwe backlash|summerslam)\b""")
    private val RACING = Regex("""(?i)\b(?:f1|formula\s*1|motogp|nascar|indycar|racing)\b""")
    private val RACE_FORMAT = Regex("""(?i)\b(?:race|grand prix|qualifying|practice|sprint|gp)\b""")
    private val EXTRA = Regex("""(?i)\b(?:countdown|documentary|docuseries|the monday night war|(?:monday night|friday night)\s+(?:raw|smackdown)|smackdown|wwe raw|best of|highlights?|trailer|weigh[- ]in|press conference|recap)\b""")
    private val SPECIFIC_LEAGUE_CAT_RE = Regex(
        """(?i)\b(?:nfl|ncaaf|cfb|nba|ncaab|wnba|nhl|mlb|mls|ufc|mma|wwe|aew|soccer|premier\s+league|ucl|la\s+liga|bundesliga|serie\s+a|tennis|rugby|cricket|afl|nrl|full\s+games?)\b""",
    )

    fun isReplayItem(category: String, title: String): Boolean {
        if (!isSportsReplayCategory(category) || title.isBlank()) return false
        val normalized = SmartChannelMapper.normalizeProviderText(title)
        if (EPISODE.containsMatchIn(normalized) || EXTRA.containsMatchIn(normalized) || NON_SPORTS_EXCLUDE_RE.containsMatchIn(
            normalized.replace(PROTECTED_SPORTS_PHRASES_RE, "Sports Event"))) return false
        if (STRONG_EVENT.containsMatchIn(normalized)) return true
        val opponents = normalized.replace(RELEASE_YEAR, "").split(MATCHUP, limit = 2)
        if (RELEASE_YEAR.containsMatchIn(normalized)) {
            // Providers also put film release years in generic Sports and race directories
            // (e.g., "Ford v Ferrari (2019)", "Alien vs. Predator (2004)", "Grand Prix (1966)").
            // Permit matchups ending in (YYYY) inside Boxing (person-name check), explicit replay
            // categories (e.g., "NBA Replays", "Sports Replays"), or specific league/combat-sport categories.
            if (opponents.size != 2 || !opponents.all { it.any(Char::isLetter) }) return false
            if (category.contains("boxing", true)) {
                return opponents.all { UnicodeTextUtils.isPersonName(it.substringAfterLast(" - ").trim()) }
            }
            val atVenue = normalized.contains(" at ", ignoreCase = true)
            if (atVenue && !DATED_EVENT.containsMatchIn(normalized)) return false
            val normCat = SmartChannelMapper.normalizeProviderText(category)
            return SPORTS_REPLAY_CAT_RE.containsMatchIn(normCat) || SPECIFIC_LEAGUE_CAT_RE.containsMatchIn(normCat)
        }
        if (opponents.size == 2 && opponents.all { it.any(Char::isLetter) }) {
            val atVenue = normalized.contains(" at ", ignoreCase = true)
            return !atVenue || DATED_EVENT.containsMatchIn(normalized)
        }
        if (RACING.containsMatchIn("$category $normalized") && RACE_FORMAT.containsMatchIn(normalized)) return true
        return DATED_EVENT.containsMatchIn(normalized) && " - " in normalized ||
            EVENT.containsMatchIn(normalized)
    }

    fun isExplicitReplayCategory(categoryName: String): Boolean {
        val normalized = SmartChannelMapper.normalizeProviderText(categoryName)
        return normalized.contains("replay", true) && isSportsReplayCategory(normalized)
    }

    private val QUALITY_TAG_RE = Regex("""(?i)\b(?:4k|uhd|fhd|full\s*hd|hd|sd|2160p|1080p|720p|60fps|50fps|hevc|h\.?265|h\.?264|x265|x264|raw)\b""")
    private val GENERIC_CAT_RE = Regex("""(?i)\b(?:vod|replays?|archive|sports?)\b""")
    private val YMD_DATE_RE = Regex("""\b((?:19|20)\d{2})[-/.](\d{1,2})[-/.](\d{1,2})\b""")
    private val MDY_OR_DMY_DATE_RE = Regex("""\b(\d{1,2})[-/.](\d{1,2})[-/.]((?:19|20)?\d{2})\b""")
    private val MONTH_DAY_YEAR_RE = Regex(
        """(?i)\b(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\.?[\s-]+(\d{1,2})(?:st|nd|rd|th)?(?:,|\s)+((?:19|20)\d{2})\b""",
    )
    private val DAY_MONTH_YEAR_RE = Regex(
        """(?i)\b(\d{1,2})(?:st|nd|rd|th)?[\s-]+(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\.?(?:,|\s)+((?:19|20)\d{2})\b""",
    )
    private val STANDALONE_YEAR_RE = Regex("""\b((?:19|20)\d{2})\b""")

    private fun parseMonthNumber(raw: String): Int? = when (raw.lowercase().take(3)) {
        "jan" -> 1
        "feb" -> 2
        "mar" -> 3
        "apr" -> 4
        "may" -> 5
        "jun" -> 6
        "jul" -> 7
        "aug" -> 8
        "sep" -> 9
        "oct" -> 10
        "nov" -> 11
        "dec" -> 12
        else -> null
    }

    private fun extractTitleDateToken(normalizedTitle: String): Pair<String, String> {
        fun formatYmd(y: Int, mo: Int, d: Int): String =
            "${y.toString().padStart(4, '0')}-${mo.toString().padStart(2, '0')}-${d.toString().padStart(2, '0')}"

        YMD_DATE_RE.find(normalizedTitle)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null && mo in 1..12 && d in 1..31) {
                return formatYmd(y, mo, d) to m.value
            }
        }
        MDY_OR_DMY_DATE_RE.find(normalizedTitle)?.let { m ->
            val p1 = m.groupValues[1].toIntOrNull()
            val p2 = m.groupValues[2].toIntOrNull()
            val rawY = m.groupValues[3].toIntOrNull()
            if (p1 != null && p2 != null && rawY != null) {
                val y = if (rawY < 100) 2000 + rawY else rawY
                val (mo, d) = if (p1 > 12 && p2 in 1..12) p2 to p1 else p1 to p2
                if (mo in 1..12 && d in 1..31) {
                    return formatYmd(y, mo, d) to m.value
                }
            }
        }
        MONTH_DAY_YEAR_RE.find(normalizedTitle)?.let { m ->
            val mo = parseMonthNumber(m.groupValues[1])
            val d = m.groupValues[2].toIntOrNull()
            val y = m.groupValues[3].toIntOrNull()
            if (mo != null && d != null && y != null && d in 1..31) {
                return formatYmd(y, mo, d) to m.value
            }
        }
        DAY_MONTH_YEAR_RE.find(normalizedTitle)?.let { m ->
            val d = m.groupValues[1].toIntOrNull()
            val mo = parseMonthNumber(m.groupValues[2])
            val y = m.groupValues[3].toIntOrNull()
            if (mo != null && d != null && y != null && d in 1..31) {
                return formatYmd(y, mo, d) to m.value
            }
        }
        STANDALONE_YEAR_RE.find(normalizedTitle)?.let { m ->
            return m.groupValues[1] to m.value
        }
        return "" to ""
    }

    /** Full title dates are authoritative even if the provider supplied no upload timestamp. */
    internal fun replayTitleDates(title: String): Set<String> {
        val (day, raw) = extractTitleDateToken(title)
        if (day.length != 10) return emptySet()
        val mdy = MDY_OR_DMY_DATE_RE.matchEntire(raw) ?: return setOf(day)
        val first = mdy.groupValues[1].toInt()
        val second = mdy.groupValues[2].toInt()
        if (first !in 1..12 || second !in 1..12) return setOf(day)
        // Both day-first and month-first dates appear in international playlists.
        return setOf(day, day.take(5) + day.takeLast(2) + "-" + day.substring(5, 7))
    }

    private fun normalizeCategoryForKey(category: String): String {
        val raw = SmartChannelMapper.normalizeProviderText(category)
        if (raw.isBlank()) return ""
        val stripped = UnicodeTextUtils.replaceNonAlnumWithSpace(
            raw
                .replace(QUALITY_TAG_RE, " ")
                .replace(GENERIC_CAT_RE, " ")
                .lowercase(),
        ).trim()
        return stripped.ifEmpty {
            UnicodeTextUtils.replaceNonAlnumWithSpace(raw.lowercase()).trim()
        }
    }

    private fun normalizeTitleWithoutDate(normalizedTitle: String, matchedDateRaw: String): String {
        val withoutDate = if (matchedDateRaw.isNotEmpty()) normalizedTitle.replace(matchedDateRaw, " ") else normalizedTitle
        return UnicodeTextUtils.replaceNonAlnumWithSpace(
            withoutDate
                .replace(QUALITY_TAG_RE, " ")
                .lowercase(),
        ).trim()
    }

    private fun isFullDate(titleDate: String): Boolean = titleDate.length == 10

    /**
     * A bare year does not identify one game (teams meet several times a season), so the upload day
     * is added to it whenever the provider supplied one.
     */
    private fun replayDateToken(titleDate: String, addedEpochSec: Long): String {
        if (isFullDate(titleDate)) return titleDate
        val uploadDate = if (addedEpochSec > 86_400L) {
            runCatching {
                Instant.fromEpochSeconds(addedEpochSec).toLocalDateTime(TimeZone.UTC).date.toString()
            }.getOrDefault("")
        } else {
            ""
        }
        return joinKey(titleDate, uploadDate)
    }

    private fun joinKey(vararg parts: String): String = parts.filter { it.isNotEmpty() }.joinToString("|")

    fun canonicalReplayKey(
        title: String,
        category: String = "",
        addedEpochSec: Long = 0L,
    ): String {
        val normalized = SmartChannelMapper.normalizeProviderText(title)
        val (titleDate, matchedRaw) = extractTitleDateToken(normalized)
        val normTitle = normalizeTitleWithoutDate(normalized, matchedRaw)
        val normCat = normalizeCategoryForKey(category)
        return joinKey(normCat, normTitle, replayDateToken(titleDate, addedEpochSec))
    }

    /**
     * Deduplicates identical sports replays across multiple sources using normalized category,
     * title, and date token so identical titles from different games/years do not collide,
     * preferring newer [SportsReplayEntity.addedEpochSec] when two sources carry the exact same replay.
     */
    fun deduplicateReplays(
        replays: List<SportsReplayEntity>,
        sourcePriorityById: Map<String, Int>,
    ): List<SportsReplayEntity> {
        if (replays.size <= 1) return replays
        val groups = LinkedHashMap<String, MutableList<SportsReplayEntity>>()
        val datedKeyByBase = HashMap<String, String>()
        val undatedInvalid = ArrayList<Triple<String, String, SportsReplayEntity>>()

        for (entity in replays) {
            val normalized = SmartChannelMapper.normalizeProviderText(entity.title)
            val (titleDate, matchedRaw) = extractTitleDateToken(normalized)
            val normTitle = normalizeTitleWithoutDate(normalized, matchedRaw)
            val normCat = normalizeCategoryForKey(entity.categoryName)
            val titleKey = joinKey(normCat, normTitle)
            // A year in the title stays part of the base, so undated copies only join a game of that year.
            val baseKey = if (isFullDate(titleDate)) titleKey else joinKey(titleKey, titleDate)
            if (!isFullDate(titleDate) && entity.addedEpochSec <= 86_400L && baseKey.isNotEmpty()) {
                undatedInvalid.add(Triple(baseKey, titleKey, entity))
                continue
            }
            val dateToken = replayDateToken(titleDate, entity.addedEpochSec)
            val fullKey = joinKey(titleKey, dateToken).ifEmpty { entity.replayId }
            groups.getOrPut(fullKey) { mutableListOf() }.add(entity)
            if (dateToken.isNotEmpty()) {
                if (baseKey.isNotEmpty()) datedKeyByBase.getOrPut(baseKey) { fullKey }
                if (titleKey.isNotEmpty()) datedKeyByBase.getOrPut(titleKey) { fullKey }
            }
        }

        // Rows with a year go first: a copy without any date may join them.
        for ((baseKey, titleKey, entity) in undatedInvalid.sortedByDescending { it.first != it.second }) {
            val targetKey = datedKeyByBase[baseKey] ?: baseKey
            groups.getOrPut(targetKey) { mutableListOf() }.add(entity)
            if (titleKey.isNotEmpty()) datedKeyByBase.getOrPut(titleKey) { targetKey }
        }

        return groups.values
            .map { group ->
                group.minWith(
                    compareByDescending<SportsReplayEntity> { it.addedEpochSec }
                        .thenBy { sourcePriorityById[it.sourceId] ?: Int.MAX_VALUE }
                        .thenBy { it.iconUrl.isBlank() }
                        .thenBy { it.replayId }
                )
            }
            .sortedWith(compareByDescending<SportsReplayEntity> { it.addedEpochSec }.thenBy { it.title.lowercase() })
    }

    fun isSportsReplayCategory(categoryName: String?): Boolean {
        val clean = SmartChannelMapper.normalizeProviderText(categoryName).trim()
        if (clean.isEmpty()) return false
        val genreWords = clean.replace(PROTECTED_SPORTS_PHRASES_RE, "Sports Event")
        if (NON_SPORTS_EXCLUDE_RE.containsMatchIn(genreWords)) return false
        return SPORTS_REPLAY_CAT_RE.containsMatchIn(genreWords) || SPORTS_GROUP.containsMatchIn(genreWords)
    }
}
