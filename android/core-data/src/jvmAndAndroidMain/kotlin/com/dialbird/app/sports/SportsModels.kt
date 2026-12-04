package com.dialbird.app.sports

import com.dialbird.app.data.platformBestDateTimePattern
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SportsReplayEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class GameStatusCategory {
    LIVE,
    SCHEDULED,
    FINAL,
    POSTPONED,
    CANCELED,
}

enum class PrimaryActionKind {
    WATCH_LIVE,
    TUNE_PREGAME,
    VIEW_BROADCASTS,
    SET_REMINDER,
    REMOVE_REMINDER,
    WATCH_REPLAY,
    NONE,
}

fun withWesternDigits(locale: Locale = Locale.getDefault()): Locale = runCatching {
    Locale.Builder()
        .setLocale(locale)
        .setUnicodeLocaleKeyword("nu", "latn")
        .build()
}.getOrDefault(locale)

fun bestDateTimePattern(
    skeleton: String,
    fallbackPattern: String,
    locale: Locale = Locale.getDefault(),
): String {
    val latnLocale = withWesternDigits(locale)
    val best = runCatching {
        platformBestDateTimePattern(latnLocale, skeleton)
    }.getOrNull()
    return if (!best.isNullOrBlank()) best else fallbackPattern
}

fun formatDisplayDate(
    epochMs: Long,
    skeleton: String,
    fallbackPattern: String,
    timeZone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val latnLocale = withWesternDigits(locale)
    val pattern = bestDateTimePattern(skeleton, fallbackPattern, latnLocale)
    return SimpleDateFormat(pattern, latnLocale).apply {
        this.timeZone = timeZone
    }.format(Date(epochMs))
}

@Serializable
data class TeamLeagueConfig(
    @SerialName("league_key") val leagueKey: String,
    @SerialName("sport_path") val sportPath: String,
    @SerialName("espn_id") val espnId: String,
    @SerialName("expected_substr") val expectedSubstr: String = "",
    @SerialName("forbidden_substrs") val forbiddenSubstrs: List<String> = emptyList(),
)

@Serializable
data class MyTeamConfig(
    val key: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("short_name") val shortName: String,
    @SerialName("primary_color") val primaryColor: String = "#1E293B",
    @SerialName("accent_color") val accentColor: String = "#38BDF8",
    @SerialName("badge_code") val badgeCode: String,
    val aliases: List<String> = emptyList(),
    @SerialName("home_dma_cities") val homeDmaCities: List<String> = emptyList(),
    @SerialName("home_dma_call_signs") val homeDmaCallSigns: Map<String, List<String>> = emptyMap(),
    @SerialName("rsn_keywords") val rsnKeywords: List<String> = emptyList(),
    val leagues: List<TeamLeagueConfig> = emptyList(),
)

@Serializable
data class ScoreboardConfig(
    val key: String,
    val label: String,
    @SerialName("sport_path") val sportPath: String,
    @SerialName("extra_params") val extraParams: Map<String, String> = emptyMap(),
)

@Serializable
data class MetroRegionConfig(
    val key: String,
    @SerialName("display_name") val displayName: String,
    val region: String,
    val cities: List<String> = emptyList(),
    @SerialName("call_signs") val callSigns: Map<String, List<String>> = emptyMap(),
)

data class UserMarketPrefs(
    val primaryMetroKeys: Set<String> = emptySet(),
    val regionalMetroKeys: Set<String> = emptySet(),
    val enabledRegions: Set<String> = emptySet(),
    val allMetros: List<MetroRegionConfig> = emptyList(),
)

@Serializable
data class SportsConfigBundle(
    val regions: List<MetroRegionConfig> = emptyList(),
    @SerialName("my_teams") val myTeams: List<MyTeamConfig> = emptyList(),
    val scoreboards: List<ScoreboardConfig> = emptyList(),
    @SerialName("dma_directory") val dmaDirectory: Map<String, Map<String, List<String>>> = emptyMap(),
)

data class TeamCompetitor(
    val espnId: String = "",
    val name: String = "",
    val shortName: String = "",
    val abbreviation: String = "",
    val location: String = "",
    val nickname: String = "",
    val score: String = "",
    val rank: Int? = null,
)

data class GameFeedOption(
    val channelId: String,
    val sourceId: String,
    val title: String,
    val group: String = "",
    val bucket: String = "",
    val callSign: String = "",
    val network: String = "",
    val carriageConfidence: String = "",
    val badge: String = "",
    val rankTier: Int = 99,
    val healthTier: Int = 0,
    val fpsTier: Int = 1,
    val heightPx: Int = 720,
    val hasCatchup: Boolean = false,
)

data class GameEventItem(
    val gameId: String,
    val espnEventId: String = "",
    val league: String = "",
    val leagueLabel: String = "",
    val title: String = "",
    val shortTitle: String = "",
    val startTs: Long = 0L,
    val statusName: String = "",
    val statusDetail: String = "",
    val isLive: Boolean = false,
    val isCompleted: Boolean = false,
    val period: Int = 0,
    val homeTeam: TeamCompetitor = TeamCompetitor(),
    val awayTeam: TeamCompetitor = TeamCompetitor(),
    val broadcastNetworks: List<String> = emptyList(),
    val isTop25: Boolean = false,
    val bestRank: Int? = null,
    val isSec: Boolean = false,
    val myTeamKeys: List<String> = emptyList(),
    val feeds: List<GameFeedOption> = emptyList(),
    val primaryChannelId: String? = null,
    val catchupChannelId: String? = null,
    val catchupProgram: EpgProgramEntity? = null,
    val matchedReplay: SportsReplayEntity? = null,
)

data class MyTeamCard(
    val key: String,
    val displayName: String,
    val shortName: String,
    val badgeCode: String,
    val primaryColor: String = "#1E293B",
    val accentColor: String = "#38BDF8",
    val liveGame: GameEventItem? = null,
    val nextGame: GameEventItem? = null,
    val upcoming14d: List<GameEventItem> = emptyList(),
)

data class LeagueMeta(
    val key: String,
    val label: String,
)

object ChannelDirectoryPolicy {
    private val WHITESPACE_RE = Regex("""\s+""")

    fun formatQualityBadge(heightPx: Int, fpsTier: Int): String = when {
        heightPx >= 2160 && fpsTier >= 2 -> "4K60"
        heightPx >= 2160 -> "4K"
        heightPx == 1080 && fpsTier >= 2 -> "FHD60"
        heightPx == 1080 -> "FHD"
        heightPx == 720 && fpsTier >= 2 -> "HD60"
        heightPx == 720 -> "HD"
        heightPx > 0 -> "${heightPx}p${if (fpsTier >= 2) "60" else ""}"
        else -> "HD"
    }

    fun filterChannels(
        channels: List<ChannelEntity>,
        query: String,
        favoriteIds: Set<String> = emptySet(),
        favoritesOnly: Boolean = false,
    ): List<ChannelEntity> {
        val tokens = query.trim().split(WHITESPACE_RE).filter { it.isNotEmpty() }
        if (!favoritesOnly && tokens.isEmpty()) return channels
        return channels.filter { ch ->
            if (favoritesOnly && ch.channelId !in favoriteIds) return@filter false
            if (tokens.isEmpty()) return@filter true
            tokens.all { tok ->
                ch.title.contains(tok, ignoreCase = true) ||
                    ch.bucket.contains(tok, ignoreCase = true) ||
                    ch.rawGroup.contains(tok, ignoreCase = true) ||
                    ch.callSign.contains(tok, ignoreCase = true) ||
                    ch.network.contains(tok, ignoreCase = true)
            }
        }
    }

    fun resolveFavoriteChannels(
        channels: List<ChannelEntity>,
        favoriteIds: Set<String>,
    ): List<ChannelEntity> {
        if (favoriteIds.isEmpty()) return emptyList()
        val byId = channels.associateBy { it.channelId }
        return favoriteIds.mapNotNull { byId[it] }
    }
}

object EpgSelectionPolicy {
    fun selectCurrentAndNext(
        programs: List<EpgProgramEntity>,
        nowSec: Long,
    ): Pair<EpgProgramEntity?, EpgProgramEntity?> {
        val active = programs.filter { it.endEpochSec > nowSec }.sortedBy { it.startEpochSec }
        if (active.isEmpty()) return null to null
        val current = active.firstOrNull { it.startEpochSec <= nowSec } ?: return null to active.first()
        val next = active.firstOrNull { it !== current && it.startEpochSec >= current.endEpochSec }
            ?: active.firstOrNull { it !== current && it.startEpochSec > current.startEpochSec }
        return current to next
    }
}

data class ScheduledMyTeamGame(
    val game: GameEventItem,
    val matchedTeams: List<MyTeamCard>,
    val sportDisambiguationLabel: String? = null,
)

data class DayScheduleGroup(
    val dayOffset: Int,
    val dayKey: String,
    val dayHeader: String,
    val games: List<ScheduledMyTeamGame>,
)

data class MyTeamsScheduleResult(
    val gamesToday: List<ScheduledMyTeamGame>,
    val next7Days: List<DayScheduleGroup>,
)

object MyTeamsSchedulePolicy {
    fun extractSchoolOrClubName(team: MyTeamCard): String {
        val disp = team.displayName.trim()
        val short = team.shortName.trim()
        if (disp.isNotEmpty() && short.isNotEmpty() && !disp.equals(short, ignoreCase = true) && disp.endsWith(short, ignoreCase = true)) {
            val prefix = disp.dropLast(short.length).trim()
            if (prefix.isNotEmpty()) return prefix
        }
        return short.ifEmpty { disp.ifEmpty { team.key } }
    }

    fun friendlySportLabel(game: GameEventItem): String {
        val lg = game.league.trim().lowercase(Locale.US)
        val lbl = game.leagueLabel.trim()
        val lblLow = lbl.lowercase(Locale.US)
        return when (lg) {
            "cfb", "ncaaf", "nfl", "football" -> "Football"
            "ncaab", "cbb", "ncaam", "mens-college-basketball" -> "Men's basketball"
            "ncaaw", "wcbb", "womens-college-basketball" -> "Women's basketball"
            "nba", "wnba", "basketball" -> "Basketball"
            "college-baseball", "mlb", "baseball" -> "Baseball"
            "nhl", "hockey" -> "Hockey"
            else -> when {
                "men's" in lblLow && "basketball" in lblLow -> "Men's basketball"
                "women's" in lblLow && "basketball" in lblLow -> "Women's basketball"
                "football" in lblLow -> "Football"
                "basketball" in lblLow -> "Basketball"
                "baseball" in lblLow -> "Baseball"
                "hockey" in lblLow -> "Hockey"
                lbl.isNotEmpty() -> lbl
                lg.isNotEmpty() -> lg.uppercase(Locale.US)
                else -> "Sports"
            }
        }
    }

    fun collectTeamUpcomingGames(
        team: MyTeamCard,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): List<GameEventItem> {
        val byId = LinkedHashMap<String, GameEventItem>()
        fun putGame(g: GameEventItem?) {
            if (g == null || g.gameId.isBlank()) return
            val existing = byId[g.gameId]
            if (existing == null || (g.isLive && !existing.isLive) || (g.feeds.size > existing.feeds.size)) {
                byId[g.gameId] = g
            }
        }
        putGame(team.liveGame)
        putGame(team.nextGame)
        for (g in team.upcoming14d) putGame(g)
        return byId.values
            .filter { g ->
                val statusLow = "${g.statusName} ${g.statusDetail}".lowercase(Locale.US)
                val isCanceledOrPostponed = "cancel" in statusLow || "postponed" in statusLow
                val hasReplay = g.matchedReplay != null || (g.catchupChannelId != null && g.catchupProgram != null)
                if (isCanceledOrPostponed) {
                    false
                } else if (g.isCompleted) {
                    hasReplay && (nowEpochSec - g.startTs) <= 7L * 86_400L
                } else if (g.isLive) {
                    true
                } else {
                    // Keep delayed / recently tipped-off non-final games visible for up to 4 hours (SP-M4).
                    g.startTs <= 0L || g.startTs >= nowEpochSec - 4L * 3600L
                }
            }
            .sortedWith(compareBy<GameEventItem> { !it.isLive }.thenBy { it.isCompleted }.thenBy { it.startTs }.thenBy { it.gameId })
    }

    fun buildSchedule(
        teams: List<MyTeamCard>,
        nowEpochSec: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault(),
        tomorrowLabel: String = "Tomorrow",
    ): MyTeamsScheduleResult {
        if (teams.isEmpty()) return MyTeamsScheduleResult(emptyList(), emptyList())

        val gameById = LinkedHashMap<String, GameEventItem>()
        val matchedTeamKeysByGameId = LinkedHashMap<String, LinkedHashSet<String>>()
        val teamByKey = teams.associateBy { it.key }

        fun register(teamKey: String, g: GameEventItem?) {
            if (g == null || g.gameId.isBlank()) return
            val cur = gameById[g.gameId]
            if (cur == null || (g.isLive && !cur.isLive) || (g.feeds.size > cur.feeds.size)) {
                gameById[g.gameId] = g
            }
            val set = matchedTeamKeysByGameId.getOrPut(g.gameId) { LinkedHashSet() }
            if (teamKey in teamByKey) set.add(teamKey)
            for (k in g.myTeamKeys) {
                if (k in teamByKey) set.add(k)
            }
        }

        for (team in teams) {
            register(team.key, team.liveGame)
            register(team.key, team.nextGame)
            for (g in team.upcoming14d) register(team.key, g)
        }

        val todayMidnightCal = Calendar.getInstance(timeZone, Locale.US).apply {
            timeInMillis = nowEpochSec * 1000L
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val dayBoundariesSec = LongArray(10) { idx ->
            val c = todayMidnightCal.clone() as Calendar
            c.add(Calendar.DAY_OF_YEAR, idx)
            c.timeInMillis / 1000L
        }
        val todayStartSec = dayBoundariesSec[0]
        val tomorrowStartSec = dayBoundariesSec[1]
        val dayPlus8StartSec = dayBoundariesSec[8]

        val rawToday = mutableListOf<Pair<GameEventItem, List<MyTeamCard>>>()
        val rawByDayOffset = LinkedHashMap<Int, MutableList<Pair<GameEventItem, List<MyTeamCard>>>>()

        for ((gid, game) in gameById) {
            val matchedTeams = matchedTeamKeysByGameId[gid].orEmpty().mapNotNull { teamByKey[it] }
            if (matchedTeams.isEmpty()) continue
            val statusLow = "${game.statusName} ${game.statusDetail}".lowercase(Locale.US)
            val isCanceledOrPostponed = "cancel" in statusLow || "postponed" in statusLow
            val hasReplay = game.matchedReplay != null || (game.catchupChannelId != null && game.catchupProgram != null)
            val isLiveNow = game.isLive && !game.isCompleted && !isCanceledOrPostponed
            val isCompletedTodayWithReplay = game.isCompleted && hasReplay && game.startTs >= todayStartSec - 43_200L
            val isUpcomingToday = !isLiveNow &&
                !game.isCompleted &&
                !isCanceledOrPostponed &&
                game.startTs > 0L &&
                game.startTs in (nowEpochSec - 4L * 3600L) until tomorrowStartSec
            if (isLiveNow || isUpcomingToday || isCompletedTodayWithReplay) {
                rawToday += game to matchedTeams
            } else if (!isLiveNow && !game.isCompleted && !isCanceledOrPostponed && game.startTs in tomorrowStartSec until dayPlus8StartSec) {
                var foundOffset = -1
                for (d in 1..7) {
                    if (game.startTs in dayBoundariesSec[d] until dayBoundariesSec[d + 1]) {
                        foundOffset = d
                        break
                    }
                }
                if (foundOffset in 1..7) {
                    rawByDayOffset.getOrPut(foundOffset) { mutableListOf() }.add(game to matchedTeams)
                }
            }
        }

        val latnLocale = withWesternDigits(locale)
        val dayHeaderPattern = bestDateTimePattern("EEEMMMd", "EEE, MMM d", latnLocale)
        val dayHeaderFmt = SimpleDateFormat(dayHeaderPattern, latnLocale).apply { this.timeZone = timeZone }
        val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { this.timeZone = timeZone }

        fun annotateBucket(items: List<Pair<GameEventItem, List<MyTeamCard>>>): List<ScheduledMyTeamGame> {
            val teamDaySports = HashMap<Pair<String, String>, HashSet<String>>()
            for ((game, mTeams) in items) {
                val calDay = dayKeyFmt.format(Date(game.startTs * 1000L))
                val sport = friendlySportLabel(game)
                for (t in mTeams.distinctBy { it.key }) {
                    teamDaySports.getOrPut(t.key to calDay) { HashSet() }.add(sport)
                }
            }
            return items.map { (game, mTeams) ->
                val calDay = dayKeyFmt.format(Date(game.startTs * 1000L))
                val multiSportTeams = mTeams.filter { (teamDaySports[it.key to calDay]?.size ?: 0) >= 2 }
                val label = if (multiSportTeams.isNotEmpty()) {
                    val schoolNames = multiSportTeams.map { extractSchoolOrClubName(it) }.distinct().joinToString(" / ")
                    "$schoolNames · ${friendlySportLabel(game)}"
                } else {
                    null
                }
                ScheduledMyTeamGame(game = game, matchedTeams = mTeams, sportDisambiguationLabel = label)
            }
        }

        val sortedTodayRaw = rawToday.sortedWith(
            compareBy<Pair<GameEventItem, List<MyTeamCard>>> { !it.first.isLive }
                .thenBy { it.first.isCompleted }
                .thenBy { it.first.startTs }
                .thenBy { it.first.gameId }
        )
        val gamesToday = annotateBucket(sortedTodayRaw)

        val next7Groups = (1..7).mapNotNull { d ->
            val dayItems = rawByDayOffset[d] ?: return@mapNotNull null
            val sortedDayRaw = dayItems.sortedWith(compareBy<Pair<GameEventItem, List<MyTeamCard>>> { it.first.startTs }.thenBy { it.first.gameId })
            val dayDate = Date(dayBoundariesSec[d] * 1000L)
            val header = if (d == 1) tomorrowLabel else dayHeaderFmt.format(dayDate)
            val key = dayKeyFmt.format(dayDate)
            DayScheduleGroup(dayOffset = d, dayKey = key, dayHeader = header, games = annotateBucket(sortedDayRaw))
        }

        return MyTeamsScheduleResult(gamesToday = gamesToday, next7Days = next7Groups)
    }
}

object GameScorecardPolicy {
    private val VERIFIED_LIVE_CONFIDENCES = setOf(
        "confirmed_xmltv",
        "live_event",
        "verified_event",
    )

    fun isVerifiedLiveBroadcast(feed: GameFeedOption?): Boolean {
        if (feed == null) return false
        val conf = feed.carriageConfidence.trim().lowercase(Locale.US)
        if (conf !in VERIFIED_LIVE_CONFIDENCES) return false
        if (feed.rankTier in 5..98) return false
        return true
    }

    fun classifyGameStatus(game: GameEventItem): GameStatusCategory {
        val statusLow = "${game.statusName} ${game.statusDetail}".lowercase(Locale.US)
        return when {
            "postponed" in statusLow -> GameStatusCategory.POSTPONED
            "cancel" in statusLow -> GameStatusCategory.CANCELED
            game.isCompleted -> GameStatusCategory.FINAL
            game.isLive -> GameStatusCategory.LIVE
            else -> GameStatusCategory.SCHEDULED
        }
    }

    fun resolvePrimaryActionKind(
        game: GameEventItem,
        topFeed: GameFeedOption?,
        allFeedsOffline: Boolean = false,
        hasReminder: Boolean? = null,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        preferBroadcastPickerWhenMultiple: Boolean = false,
    ): PrimaryActionKind {
        val status = classifyGameStatus(game)
        val isCanceledOrPostponed = status == GameStatusCategory.CANCELED || status == GameStatusCategory.POSTPONED
        val hasHealthyFeed = game.feeds.isNotEmpty() && topFeed != null && !allFeedsOffline
        val hasReplay = game.matchedReplay != null || (game.catchupChannelId != null && game.catchupProgram != null)
        if (status == GameStatusCategory.LIVE && hasHealthyFeed) {
            return when {
                preferBroadcastPickerWhenMultiple && game.feeds.size > 1 -> PrimaryActionKind.VIEW_BROADCASTS
                isVerifiedLiveBroadcast(topFeed) -> PrimaryActionKind.WATCH_LIVE
                else -> PrimaryActionKind.TUNE_PREGAME
            }
        }
        if (hasReplay && (status == GameStatusCategory.FINAL || !hasHealthyFeed)) {
            return PrimaryActionKind.WATCH_REPLAY
        }
        if (status == GameStatusCategory.FINAL || isCanceledOrPostponed) {
            return PrimaryActionKind.NONE
        }
        if (hasHealthyFeed) {
            return if (preferBroadcastPickerWhenMultiple && game.feeds.size > 1) {
                PrimaryActionKind.VIEW_BROADCASTS
            } else {
                PrimaryActionKind.TUNE_PREGAME
            }
        }
        if (hasReminder != null && game.startTs > nowEpochSec) {
            return if (hasReminder) PrimaryActionKind.REMOVE_REMINDER else PrimaryActionKind.SET_REMINDER
        }
        return PrimaryActionKind.NONE
    }

    fun resolvePrimaryActionLabel(
        game: GameEventItem,
        topFeed: GameFeedOption?,
        allFeedsOffline: Boolean = false,
    ): String = when (resolvePrimaryActionKind(game, topFeed, allFeedsOffline)) {
        PrimaryActionKind.WATCH_LIVE -> "Watch live"
        PrimaryActionKind.WATCH_REPLAY -> "Watch replay"
        PrimaryActionKind.TUNE_PREGAME -> "Open channel"
        PrimaryActionKind.VIEW_BROADCASTS -> "Broadcasts"
        PrimaryActionKind.SET_REMINDER -> "Set reminder"
        PrimaryActionKind.REMOVE_REMINDER -> "Remove reminder"
        PrimaryActionKind.NONE -> "No broadcast available"
    }

    fun formatScheduledStartTime(
        startTs: Long,
        includeDate: Boolean = false,
        timeZone: TimeZone = TimeZone.getDefault(),
        use24Hour: Boolean = false,
        locale: Locale = Locale.getDefault(),
    ): String {
        val epochMs = startTs * 1000L
        val timeSkeleton = if (use24Hour) "HHmm z" else "hma z"
        val timeFallback = if (use24Hour) "HH:mm z" else "h:mm a z"
        val timeStr = formatDisplayDate(epochMs, timeSkeleton, timeFallback, timeZone, locale)
        if (!includeDate) return timeStr
        val dateStr = formatDisplayDate(epochMs, "EEEMMMd", "EEE, MMM d", timeZone, locale)
        return "$dateStr · $timeStr"
    }

    fun formatTopStatus(
        game: GameEventItem,
        includeDateForScheduled: Boolean = false,
        timeZone: TimeZone = TimeZone.getDefault(),
        use24Hour: Boolean = false,
        locale: Locale = Locale.getDefault(),
    ): String = when (classifyGameStatus(game)) {
        GameStatusCategory.POSTPONED -> "Postponed"
        GameStatusCategory.CANCELED -> "Canceled"
        GameStatusCategory.LIVE -> {
            val cleaned = game.statusDetail
                .replace("•", "·")
                .replace(Regex("""^\s*LIVE\s*[·•-]?\s*""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (cleaned.isNotEmpty()) "LIVE · $cleaned" else "LIVE"
        }
        GameStatusCategory.FINAL -> {
            val det = game.statusDetail.replace("•", "·").trim()
            if (det.startsWith("Final", ignoreCase = true)) det else "Final"
        }
        GameStatusCategory.SCHEDULED -> {
            if (game.startTs > 0L) {
                formatScheduledStartTime(game.startTs, includeDateForScheduled, timeZone, use24Hour, locale)
            } else {
                game.statusDetail.replace("•", "·").ifBlank { "Scheduled" }
            }
        }
    }

    fun formatPrimaryNetwork(game: GameEventItem, topFeed: GameFeedOption? = null): String {
        val net = game.broadcastNetworks.firstOrNull { it.isNotBlank() }?.trim()
        if (!net.isNullOrEmpty()) return net
        val feedNet = topFeed?.network?.takeIf { it.isNotBlank() }?.trim()
        if (!feedNet.isNullOrEmpty()) return feedNet
        val callSign = topFeed?.callSign?.takeIf { it.isNotBlank() }?.trim()
        if (!callSign.isNullOrEmpty()) return callSign
        return ""
    }

    fun formatTeamDisplayName(competitor: TeamCompetitor): String {
        val base = competitor.name.ifBlank { competitor.shortName.ifBlank { competitor.abbreviation } }.trim()
        val rankPrefix = competitor.rank?.takeIf { it in 1..25 }?.let { "#$it " }.orEmpty()
        return "$rankPrefix$base"
    }

    fun formatTeamScore(game: GameEventItem, isHome: Boolean): String {
        val statusLow = "${game.statusName} ${game.statusDetail}".lowercase(Locale.US)
        if (!game.isLive && !game.isCompleted) return ""
        if ("postponed" in statusLow || "cancel" in statusLow) return ""
        return (if (isHome) game.homeTeam.score else game.awayTeam.score).trim()
    }
}

fun classifyGameStatus(game: GameEventItem): GameStatusCategory =
    GameScorecardPolicy.classifyGameStatus(game)

fun resolvePrimaryActionKind(
    game: GameEventItem,
    topFeed: GameFeedOption?,
    allFeedsOffline: Boolean = false,
    hasReminder: Boolean? = null,
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    preferBroadcastPickerWhenMultiple: Boolean = false,
): PrimaryActionKind = GameScorecardPolicy.resolvePrimaryActionKind(
    game = game,
    topFeed = topFeed,
    allFeedsOffline = allFeedsOffline,
    hasReminder = hasReminder,
    nowEpochSec = nowEpochSec,
    preferBroadcastPickerWhenMultiple = preferBroadcastPickerWhenMultiple,
)

fun selectHealthyFeedIndex(
    feeds: List<GameFeedOption>,
    unhealthyIds: Set<String>,
    preferredIndex: Int = 0,
): Int {
    if (feeds.isEmpty()) return 0
    val safePref = preferredIndex.coerceIn(0, feeds.lastIndex)
    if (feeds[safePref].channelId !in unhealthyIds) return safePref
    val healthyIdx = feeds.indexOfFirst { it.channelId !in unhealthyIds }
    return if (healthyIdx >= 0) healthyIdx else safePref
}
