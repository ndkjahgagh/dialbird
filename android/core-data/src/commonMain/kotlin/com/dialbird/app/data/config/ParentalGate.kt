package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem

/**
 * Single authoritative parental-control evaluator used across catalog filtering,
 * Android TV Home / Watch Next publishing, DVR recordings, search, multi-view,
 * deep links, and backup/clone imports.
 */
object ParentalGate {
    const val KIDS_DEFAULT_MAX_RATING = "TV-PG"
    /** Refused by every rating ceiling and by "Block adult content". */
    const val ADULT_RATING = "ADULT"
    private val REPLAY_LIKE_TYPES = setOf("replay", "vod", "catchup", "iptv_vod")
    private val RECORDING_TYPES = setOf("recording", "dvr")
    private val ADULT_CATEGORY_RE = Regex(
        """\b(?:adult(?:o|a|e|i)?s?|xxx\w*|porn\w*|eroti\w*|playboy|hustler|penthouse|brazzers|sex(?!t(?:[ao]s?|ons?|ante?s?|ett?[eo]?s?|upl\w*|il\w*)\b)\w*|after[\s-]*dark|nsfw|nc[\s-]*17|tv[\s-]*ma|r[\s-]*rated)\b|(?:^|[^A-Za-z0-9]|[xr])18\s*\+|(?:^|[^A-Za-z0-9])\+\s*18(?:\b|[^0-9])""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Sentinel default for [allowsVodCategory]'s `contentRating`: the call is a category-level check
     * (library section, view, VOD category) with no item behind it, so the rating ceiling is skipped.
     * Any explicitly passed rating — including null/blank — is item-level and fails closed under a ceiling.
     */
    const val CATEGORY_ONLY_RATING: String = "\u0000category-only"

    /** Alphabetic country/board slash prefixes such as `AU/MA15+`, `UK/12A`, `NZ/RP13`, `DE/FSK 12`, `US/TV-PG`. */
    private val SLASH_BOARD_PREFIX_RE = Regex("""^[A-Z]{2,8}\s*/\s*(.+)$""")

    private val TV_Y7_FV_RE = Regex("""^TV[-\s]*Y7[-\s]*FV(?:[-\s]+[DLSV]{1,4})*$""")
    private val TV_VCHIP_RE = Regex("""^TV[-\s]*(Y7|Y|G|PG|14|MA)(?:[-\s]+[DLSV]{1,4})*$""")
    private val MA15_DESCRIPTOR_RE = Regex("""^MA[-\s]*15\+?(?:[-\s]+[A-Z]{1,4})*$""")
    private val MA_DESCRIPTOR_RE = Regex("""^MA(?:[-\s]+[DLSV]{1,4})+$""")

    /**
     * Country / board prefixes Plex, Jellyfin and IPTV providers put in front of the actual rating.
     * Two-letter country prefixes explicitly exclude rating tokens (`TV`, `PG`, `MA`, `NC`, `RP`, `NR`, etc.)
     * so ratings such as `MA-L` or `TV-MA-L` can never be misread as country-prefixed codes.
     */
    private val RATING_PREFIX_RE = Regex(
        """^(?:(?:FSK|FSF|BBFC|MPAA|MPA|ACB|OFLC|CHVRS|RCQ|CBFC|KMRB|KMRC|EIRIN|DJCTQ|INCAA|ICAA|CNC|IFCO|NICAM|RATED|RATING|AGE|AGES)(?:[\s:_.-]+|(?=\d))|(?!(?:TV|PG|MA|NC|RP|NR|UA|AL|RC|AO|XX)\b)[A-Z]{2}[\s:_.-]+)""",
    )

    /** Age-number ratings with an optional board letter prefix / suffix: R18, 18A, 14A, PG12, R15+, RP16, -12, 16+. */
    private val AGE_RATING_RE = Regex("""^(?:[A-Z]{1,2})?-?(\d{1,2})\s*[A-Z]?\+?$""")
    private val WHITESPACE_RE = Regex("""\s+""")

    private fun normalizeRatingDescriptors(token: String): String {
        if (TV_Y7_FV_RE.matches(token)) return "TV-Y7-FV"
        TV_VCHIP_RE.matchEntire(token)?.let { m -> return "TV-${m.groupValues[1]}" }
        if (MA15_DESCRIPTOR_RE.matches(token)) return "MA15+"
        if (MA_DESCRIPTOR_RE.matches(token)) return "MA"
        return token
    }

    private val ADULT_RATING_TOKENS = setOf(
        "NC-17", "NC17", "X", "XX", "XXX", "AO", "X18+", "ADULT",
    )

    private fun ratingRankExact(clean: String): Int? = when (clean) {
        "TV-Y", "TVY", "Y", "G", "TV-G", "TVG", "U", "ALL", "E", "L", "AL", "TP", "APTA" -> 0
        "TV-Y7", "TVY7", "TV-Y7-FV", "TVY7FV", "Y7" -> 1
        "PG", "TV-PG", "TVPG" -> 2
        "PG-13", "PG13", "TV-14", "TV14", "12", "12A", "13+", "14+", "M", "UA" -> 3
        "R", "TV-MA", "TVMA", "15", "16", "18", "18+", "MA",
        "MA15+", "MA 15+", "MA15", "R18+", "R 18+", "R18", "RC", "A", "18A", "R-18", "R-18+" -> 4
        "NC-17", "NC17", "X", "XX", "XXX", "AO", "X18+", "ADULT", "NR", "UNRATED", "NOT RATED" -> 5
        else -> null
    }

    private fun ageToRank(age: Int): Int = when {
        age <= 5 -> 0
        age <= 8 -> 1
        age <= 11 -> 2
        age <= 14 -> 3
        else -> 4
    }

    private fun isExplicitAdultRatingToken(raw: String): Boolean {
        var clean = raw.trim().uppercase().replace(WHITESPACE_RE, " ")
        if (clean.isEmpty()) return false
        SLASH_BOARD_PREFIX_RE.matchEntire(clean)?.let { m ->
            clean = m.groupValues[1].trim()
        }
        if (clean in ADULT_RATING_TOKENS) return true
        repeat(2) {
            val stripped = RATING_PREFIX_RE.find(clean)?.let { m -> clean.substring(m.range.last + 1).trim() }
            if (!stripped.isNullOrEmpty() && stripped != clean) {
                clean = stripped
                if (clean in ADULT_RATING_TOKENS) return true
            }
        }
        return false
    }

    /**
     * Maps a provider rating to a 0 (all ages) .. 4 (adult) rank, or null when unrecognised.
     * Normalises country/board prefixes (`nz/R18`, `GB-18`, `FSK-18`, `BBFC 15`, `MPAA R`, `au/MA15+`)
     * and age-number families (R16/R18, 14A/18A, numeric ages, FSK, TV-*).
     *
     * A bare number or numeric fraction (`7`, `7.5/10`, `4/5`) is an IMDb/review score rather than an age
     * rating and fails closed (`null`).
     */
    private fun ratingRank(raw: String?): Int? {
        var clean = raw?.trim()?.uppercase()?.replace(WHITESPACE_RE, " ").orEmpty()
        if (clean.isEmpty()) return null
        var qualified = false
        SLASH_BOARD_PREFIX_RE.matchEntire(clean)?.let { m ->
            clean = m.groupValues[1].trim()
            qualified = true
        }
        if ('/' in clean || clean.isEmpty()) return null
        clean = normalizeRatingDescriptors(clean)
        ratingRankExact(clean)?.let { return it }
        repeat(2) { _ ->
            val stripped = RATING_PREFIX_RE.find(clean)?.let { m -> clean.substring(m.range.last + 1).trim() }
            if (!stripped.isNullOrEmpty() && stripped != clean) {
                clean = normalizeRatingDescriptors(stripped)
                qualified = true
                ratingRankExact(clean)?.let { return it }
            }
        }
        AGE_RATING_RE.matchEntire(clean)?.let { m ->
            val age = m.groupValues[1].toIntOrNull() ?: return null
            if (!qualified && age < 12 && clean.all { it.isDigit() }) return null
            return ageToRank(age)
        }
        return null
    }

    internal fun stricterMaxRating(a: String?, b: String?): String? {
        val cleanA = a?.trim()?.takeIf { it.isNotEmpty() }
        val cleanB = b?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanA == null) return cleanB
        if (cleanB == null) return cleanA
        val rankA = ratingRank(cleanA)
        val rankB = ratingRank(cleanB)
        return when {
            // Unrecognized non-blank ceilings fail closed in allowsRating (strictest possible).
            // Never relax an unrecognized non-blank ceiling to a looser known tier (e.g. Kids "TV-PG").
            rankA == null -> cleanA
            rankB == null -> cleanB
            rankA <= rankB -> cleanA
            else -> cleanB
        }
    }

    /**
     * D-44: the Maximum rating choices offered in Parental settings, strictest first, by rank 0, 2, 3 and 4
     * (all ages, PG / TV-PG, PG-13 / TV-14, R / TV-MA). `null` means no rating ceiling.
     */
    val MAX_RATING_CHOICES: List<String> = listOf("G", "PG", "PG-13", "R")

    /**
     * Maps a stored or restored rating ceiling onto [MAX_RATING_CHOICES], rounding toward the stricter choice
     * (TV-Y7 becomes G). Blank means no ceiling; an unrecognised non-blank ceiling already blocks every rated item
     * ([allowsRating] fails closed), so it maps to the strictest choice rather than being dropped.
     */
    fun normalizeMaxRatingChoice(raw: String?): String? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return null
        return when (ratingRank(clean)) {
            2 -> "PG"
            3 -> "PG-13"
            4, 5 -> "R"
            else -> "G"
        }
    }

    fun isAdultCategory(raw: String): Boolean {
        val clean = com.dialbird.app.data.mapping.SmartChannelMapper.normalizeProviderText(raw)
        return clean.isNotEmpty() && ADULT_CATEGORY_RE.containsMatchIn(clean)
    }

    /**
     * Synthesizes a baseline restricted policy for all Kids profiles (`restricted = true`, `blockAdult = true`, `TV-PG`/`PG` rating ceiling),
     * while preserving any stricter explicit [rules] already configured.
     */
    fun effectiveRules(rules: ParentRules, profile: UserProfileEntity): ParentRules {
        if (!profile.isKidsProfile) return rules
        return rules.copy(
            enabled = true,
            unlocked = false,
            blockAdult = true,
            maxRating = stricterMaxRating(rules.maxRating, KIDS_DEFAULT_MAX_RATING),
        )
    }

    /**
     * External launcher surfaces (Android TV Home row & Watch Next) are visible on a
     * shared screen and must NEVER publish parentally restricted metadata even while the
     * app itself is temporarily unlocked.
     */
    fun forExternalLauncher(rules: ParentRules): ParentRules =
        if (rules.enabled) rules.copy(unlocked = false) else rules

    fun allowsExternalHandoff(rules: ParentRules): Boolean =
        !(rules.enabled && !rules.unlocked)

    /** True when [rules] are restricted and carry a non-blank rating ceiling. */
    fun hasRatingCeiling(rules: ParentRules): Boolean =
        rules.restricted && !rules.maxRating.isNullOrBlank()

    /**
     * Item rating with an episode -> series fallback: an episode with a blank rating inherits
     * [seriesRating] (when the caller has it) before the ceiling is evaluated.
     */
    fun effectiveItemRating(itemRating: String?, seriesRating: String?): String =
        itemRating?.trim()?.takeIf { it.isNotEmpty() } ?: seriesRating?.trim().orEmpty()

    /**
     * Rating ceiling check. Fails CLOSED under a restricted ceiling when the rating is blank or
     * cannot be mapped (unknown board/country system), matching the watchlist and offline-download
     * policy. Unrestricted rules, and restricted rules without a ceiling, still allow unrated items.
     */
    fun allowsRating(contentRating: String?, rules: ParentRules): Boolean {
        if (!rules.restricted) return true
        val raw = contentRating?.trim().orEmpty()
        val ceiling = rules.maxRating?.trim().orEmpty()
        if (raw.isEmpty()) return ceiling.isEmpty()
        if (rules.blockAdult && (isAdultCategory(raw) || isExplicitAdultRatingToken(raw))) return false
        if (ceiling.isEmpty()) return true
        val ceilingRank = ratingRank(ceiling) ?: return false
        val itemRank = ratingRank(raw) ?: return false
        return itemRank <= ceilingRank
    }

    /**
     * EPG programme rating check for Live TV & Auto-DVR. When [contentRating] is blank, defaults to
     * fail-open unless [failClosedUnrated] is true so feeds omitting XMLTV `<rating>` remain usable.
     */
    fun allowsEpgProgramRating(
        contentRating: String?,
        rules: ParentRules,
        failClosedUnrated: Boolean = false,
    ): Boolean {
        if (!rules.restricted) return true
        val raw = contentRating?.trim().orEmpty()
        if (raw.isEmpty()) {
            return if (failClosedUnrated) allowsRating(raw, rules) else true
        }
        return allowsRating(raw, rules)
    }

    /**
     * One rating that [allowsEpgProgramRating] refuses exactly when it would refuse any of [ratings], for a
     * recording or archive window that spans several programmes. Blank when no programme carries a rating.
     */
    fun strictestRating(ratings: Iterable<String?>): String {
        val known = ratings.mapNotNull { raw -> raw?.trim()?.takeIf { it.isNotEmpty() } }
        if (known.isEmpty()) return ""
        // Every ceiling refuses an unrecognised rating, so it ranks above the known ones.
        fun rank(rating: String): Int = ratingRank(rating) ?: Int.MAX_VALUE
        fun isAdult(rating: String): Boolean = isAdultCategory(rating) || isExplicitAdultRatingToken(rating)
        val strictest = known.maxOf(::rank)
        val anyAdult = known.any(::isAdult)
        // No single programme may be both the strictest and the adult one.
        return known.firstOrNull { rank(it) == strictest && (!anyAdult || isAdult(it)) } ?: ADULT_RATING
    }

    /**
     * Category gate plus (when [contentRating] is passed) the item rating ceiling. Omitting
     * [contentRating] performs a category-only check; passing null/blank for an item fails closed
     * under a restricted ceiling.
     */
    fun allowsVodCategory(
        categoryName: String,
        rules: ParentRules,
        contentRating: String? = CATEGORY_ONLY_RATING,
    ): Boolean {
        if (!rules.restricted) return true
        if (rules.lockReplays) return false
        if (contentRating != CATEGORY_ONLY_RATING && !allowsRating(contentRating, rules)) return false
        val clean = categoryName.trim()
        if (rules.blockAdult && isAdultCategory(clean)) return false
        if (rules.groups.isEmpty()) return true
        if (clean.isEmpty()) return false
        return rules.groups.none { it.trim().equals(clean, ignoreCase = true) }
    }

    /**
     * Item-level VOD parental gate that additionally enforces a provider-declared [isAdult] flag
     * (e.g. Xtream `is_adult=1`) independently of category/title keyword matching (M10).
     */
    fun allowsVodItem(
        categoryName: String,
        rules: ParentRules,
        contentRating: String? = CATEGORY_ONLY_RATING,
        isAdult: Boolean = false,
    ): Boolean {
        if (!rules.restricted) return true
        if (rules.lockReplays) return false
        if (rules.blockAdult && isAdult) return false
        return allowsVodCategory(categoryName, rules, contentRating)
    }

    fun allowsChannel(
        channel: ChannelEntity,
        rules: ParentRules,
        customGroup: String? = null,
    ): Boolean {
        if (!rules.allows(channel)) return false
        val effCustom = customGroup?.trim().orEmpty()
        if (effCustom.isNotEmpty() && rules.blocks(channel.channelId, effCustom, channel.canonicalKey)) {
            return false
        }
        return true
    }

    /**
     * Evaluates a channel ID against the live catalog. When parental controls are
     * restricted, unresolvable channel IDs fail closed so deleted/unknown entries
     * cannot bypass group or feed locks.
     */
    fun allowsChannelId(
        channelId: String?,
        channelsById: Map<String, ChannelEntity>,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    ): Boolean {
        if (!rules.restricted) return true
        val id = channelId?.trim().orEmpty()
        if (id.isEmpty()) return false
        val ch = channelsById[id] ?: return false
        return allowsChannel(ch, rules, channelPrefs[id]?.customGroup)
    }

    fun normalizeTitleForMatch(title: String): String =
        com.dialbird.app.data.mapping.SmartChannelMapper.normalizeProviderText(title).uppercase()

    fun allowsRecording(
        recording: Recording,
        channelsById: Map<String, ChannelEntity>,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        channelsByFeedKey: Map<String, List<ChannelEntity>>? = null,
        channelsByNormTitle: Map<String, List<ChannelEntity>>? = null,
    ): Boolean {
        if (!rules.restricted) return true
        if (rules.blocks(recording.channelId, recording.groupKey, recording.feedKey)) return false
        if (!allowsEpgProgramRating(recording.contentRating, rules)) return false
        val ch = channelsById[recording.channelId]
        if (ch != null) return allowsChannel(ch, rules, channelPrefs[ch.channelId]?.customGroup)
        // Shared NAS recordings from another TV use synthetic channelIds; cross-check against local
        // catalog entries by feedKey and normalized channel title so custom groups / mode differences
        // on this device cannot be bypassed.
        if (recording.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
            if (recording.groupKey.isBlank()) return false
            if (rules.blockAdult && (isAdultCategory(recording.channelTitle) || isAdultCategory(recording.title))) {
                return false
            }
            var matchedLocalChannel = false
            val feedKey = recording.feedKey.trim()
            if (feedKey.isNotEmpty()) {
                val feedMatches = if (channelsByFeedKey != null) {
                    channelsByFeedKey[feedKey].orEmpty()
                } else {
                    channelsById.values.filter { it.canonicalKey == feedKey }
                }
                if (feedMatches.isNotEmpty()) {
                    matchedLocalChannel = true
                    if (feedMatches.any { !allowsChannel(it, rules, channelPrefs[it.channelId]?.customGroup) }) {
                        return false
                    }
                }
            }
            val normTitle = normalizeTitleForMatch(recording.channelTitle)
            if (normTitle.isNotEmpty()) {
                val titleMatches = if (channelsByNormTitle != null) {
                    channelsByNormTitle[normTitle].orEmpty()
                } else {
                    channelsById.values.filter { normalizeTitleForMatch(it.title) == normTitle }
                }
                if (titleMatches.isNotEmpty()) {
                    matchedLocalChannel = true
                    if (titleMatches.any { !allowsChannel(it, rules, channelPrefs[it.channelId]?.customGroup) }) {
                        return false
                    }
                }
            }
            // Fail closed when a shared NAS recording matches zero local channels under restricted rules.
            return matchedLocalChannel
        }
        return false
    }

    fun filterLiveGames(
        games: List<GameEventItem>,
        channelsById: Map<String, ChannelEntity>,
        rules: ParentRules,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    ): List<GameEventItem> {
        if (!rules.restricted) return games
        return games.filter { game ->
            val chId = game.primaryChannelId?.takeIf { it.isNotBlank() } ?: return@filter false
            val ch = channelsById[chId] ?: return@filter false
            allowsChannel(ch, rules, channelPrefs[chId]?.customGroup)
        }
    }

    fun filterContinueWatching(
        items: List<PlaybackProgressEntity>,
        rules: ParentRules,
        recordings: List<Recording>,
        allEnabledChannels: List<ChannelEntity>,
        liveReplayIds: Set<String>? = null,
        pruneMissingTargets: Boolean = false,
        excludeIptvVod: Boolean = false,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        channelsByIdOverride: Map<String, ChannelEntity>? = null,
        channelsByFeedKey: Map<String, List<ChannelEntity>>? = null,
        channelsByNormTitle: Map<String, List<ChannelEntity>>? = null,
    ): List<PlaybackProgressEntity> {
        if (items.isEmpty()) return emptyList()
        if (!rules.restricted && !pruneMissingTargets && !excludeIptvVod) {
            return items.filter { it.title.isNotBlank() && it.itemId.isNotBlank() }
        }
        val chById = channelsByIdOverride ?: allEnabledChannels.associateBy { it.channelId }
        val recById = recordings.associateBy { it.id }
        return items.filter { item ->
            if (item.title.isBlank() || item.itemId.isBlank()) return@filter false
            if (rules.restricted && rules.blockAdult && isAdultCategory(item.title)) return@filter false
            val typeLower = item.itemType.lowercase()
            when (typeLower) {
                in REPLAY_LIKE_TYPES -> {
                    if (excludeIptvVod && typeLower == "iptv_vod") return@filter false
                    if (rules.restricted && rules.lockReplays) return@filter false
                    // Blank means unknown and follows the same policy as opening the programme.
                    if (!allowsEpgProgramRating(item.contentRating, rules)) return@filter false
                    if (pruneMissingTargets && (typeLower == "replay" || typeLower == "vod") &&
                        liveReplayIds != null && item.itemId !in liveReplayIds
                    ) {
                        return@filter false
                    }
                    val chId = item.channelId?.takeIf { it.isNotBlank() }
                    if (typeLower == "iptv_vod") {
                        if (rules.restricted) {
                            // Rows can predate the stored rating or miss a later catalogue change; fail closed under any rating ceiling.
                            if (rules.hasRatingCeiling) return@filter false
                            if ((rules.blockAdult || rules.groups.isNotEmpty()) && (chId == null || !allowsVodCategory(chId, rules))) {
                                return@filter false
                            }
                        }
                    } else if (chId != null) {
                        val ch = chById[chId]
                        if (ch != null) {
                            if (rules.restricted && !allowsChannel(ch, rules, channelPrefs[chId]?.customGroup)) return@filter false
                        } else {
                            if (rules.restricted || pruneMissingTargets) return@filter false
                        }
                    } else if (typeLower == "catchup" && (rules.restricted || pruneMissingTargets)) {
                        return@filter false
                    }
                    true
                }
                in RECORDING_TYPES -> {
                    val rec = recById[item.itemId]
                    if (rec != null) {
                        allowsRecording(rec, chById, rules, channelPrefs, channelsByFeedKey, channelsByNormTitle)
                    } else if (pruneMissingTargets || rules.restricted) {
                        false
                    } else {
                        true
                    }
                }
                "offline_vod" -> {
                    // M144: Offline Plex/Jellyfin downloads have no channelId; never prune them
                    // against channel IDs here (per-download checks run in filterWatchNextForProfile).
                    !rules.restricted
                }
                else -> {
                    val chId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                    val ch = chById[chId]
                    if (ch != null) {
                        !rules.restricted || allowsChannel(ch, rules, channelPrefs[chId]?.customGroup)
                    } else {
                        !rules.restricted && !pruneMissingTargets
                    }
                }
            }
        }
    }
}
