package com.dialbird.app.sports

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.player.VerifiedStreamStats
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlin.concurrent.Volatile

class SportsChannelMatcher(
    private val myTeams: List<MyTeamConfig>,
    private val dmaDirectory: Map<String, Map<String, List<String>>>,
    private val feedHealthStore: FeedHealthStore = FeedHealthStore(),
    allMetros: List<MetroRegionConfig> = emptyList(),
) {
    private val effectiveCityToDmaKey: Map<String, String> = buildMap {
        putAll(CITY_TO_DMA_KEY)
        for (metro in allMetros) {
            val dmaKey = metro.key.uppercase().trim()
            if (dmaKey.isEmpty()) continue
            put(dmaKey.replace('_', ' '), dmaKey)
            if (metro.displayName.isNotBlank()) {
                put(metro.displayName.uppercase().trim(), dmaKey)
            }
            for (city in metro.cities) {
                val cUp = city.uppercase().trim()
                if (cUp.isNotEmpty()) put(cUp, dmaKey)
            }
        }
    }

    class CatalogIndex(
        val channels: List<ChannelEntity>,
        /** Replaceable: sync metadata changes without affecting any of the channel lookups below. */
        @Volatile var sourcesById: Map<String, PlaylistSourceEntity>,
        val epgBySourceAndTvgIdLower: Map<Pair<String, String>, List<EpgProgramEntity>>,
        val epgByTvgIdLower: Map<String, List<EpgProgramEntity>>,
        @Volatile var replays: List<SportsReplayEntity> = emptyList(),
        val queryProgramsOnDemand: Boolean = false,
    ) {
        private class FailoverLookups(
            val byCanonKey: Map<String, List<ChannelEntity>>,
            val bySecNetKey: Map<String, List<ChannelEntity>>,
            val byCopyKey: Map<String, List<ChannelEntity>>,
        )

        // DATA-3 / C3: Build failover maps lazily in a single pass on first playback failover lookup
        // instead of eagerly running normalizeCopyFallbackKey across 150k channels during cold start.
        private val failoverLookups by lazy { buildFailoverLookups() }
        val candidatesByCanonKey: Map<String, List<ChannelEntity>> get() = failoverLookups.byCanonKey
        val candidatesBySecNetKey: Map<String, List<ChannelEntity>> get() = failoverLookups.bySecNetKey
        val candidatesByCopyKey: Map<String, List<ChannelEntity>> get() = failoverLookups.byCopyKey

        private fun buildFailoverLookups(): FailoverLookups {
            val canonTmp = HashMap<String, MutableList<ChannelEntity>>()
            val secNetTmp = HashMap<String, MutableList<ChannelEntity>>()
            val copyTmp = HashMap<String, MutableList<ChannelEntity>>()
            for (ch in channels) {
                if (ch.canonicalKey.isNotEmpty()) {
                    canonTmp.getOrPut(ch.canonicalKey) { ArrayList(2) }.add(ch)
                }
                if (ch.secondaryNetworkKey.isNotEmpty()) {
                    secNetTmp.getOrPut(ch.secondaryNetworkKey) { ArrayList(2) }.add(ch)
                }
                val copyKey = SmartChannelMapper.normalizeCopyFallbackKey(ch.title)
                if (copyKey.isNotEmpty()) {
                    copyTmp.getOrPut(copyKey) { ArrayList(2) }.add(ch)
                }
            }
            return FailoverLookups(
                byCanonKey = canonTmp,
                bySecNetKey = secNetTmp,
                byCopyKey = copyTmp,
            )
        }

        private class SportsLookups(
            /** Hidden sports-matching bucket for Dispatcharr rows (their visible bucket is the server's group-title). */
            val matchBucketById: Map<String, String>,
            val byCallSign: Map<String, List<ChannelEntity>>,
            val visibleByNetwork: Map<String, List<ChannelEntity>>,
            val channelsByWord: Map<String, List<ChannelEntity>>,
            val ukCaEpgChannels: List<ChannelEntity>,
        )

        // Only game matching reads these. Failover needs the index even when the Sports module is off.
        private val sportsLookups by lazy { buildSportsLookups() }
        val byCallSign: Map<String, List<ChannelEntity>> get() = sportsLookups.byCallSign
        val visibleByNetwork: Map<String, List<ChannelEntity>> get() = sportsLookups.visibleByNetwork
        val channelsByWord: Map<String, List<ChannelEntity>> get() = sportsLookups.channelsByWord
        val ukCaEpgChannels: List<ChannelEntity> get() = sportsLookups.ukCaEpgChannels

        /** Bucket used for sports-matching tiers: the semantic class for Dispatcharr rows, else the row's own bucket. */
        fun matchBucket(ch: ChannelEntity): String = sportsLookups.matchBucketById[ch.channelId] ?: ch.bucket

        private fun buildSportsLookups(): SportsLookups {
            val mbTmp = HashMap<String, String>()
            val csTmp = HashMap<String, MutableList<ChannelEntity>>()
            val netTmp = HashMap<String, MutableList<ChannelEntity>>()
            val wordTmp = HashMap<String, MutableList<ChannelEntity>>()
            val ukCaList = mutableListOf<ChannelEntity>()

            for (ch in channels) {
                if (SmartChannelMapper.isDispatcharrRow(ch)) {
                    mbTmp[ch.channelId] = SmartChannelMapper.sportsMatchBucket(ch)
                }
                if (ch.callSign.isNotEmpty()) {
                    csTmp.getOrPut(ch.callSign.uppercase()) { mutableListOf() }.add(ch)
                }
                if (ch.visibility != "hidden_pool" && ch.network.isNotEmpty() && (mbTmp[ch.channelId] ?: ch.bucket) != "Live Events") {
                    val cNet = SmartChannelMapper.canonicalizeBroadcastNetwork(ch.network)
                    netTmp.getOrPut(cNet) { mutableListOf() }.add(ch)
                }
                if (ch.normBlob.ifEmpty { ch.paddedBlob }.isNotEmpty()) {
                    val blob = ch.normBlob.ifEmpty { ch.paddedBlob }
                    val len = blob.length
                    var i = 0
                    while (i < len) {
                        while (i < len && blob[i] == ' ') i++
                        val start = i
                        while (i < len && blob[i] != ' ') i++
                        if (i > start) {
                            val w = blob.substring(start, i)
                            val list = wordTmp.getOrPut(w) { ArrayList(4) }
                            if (list.isEmpty() || list[list.lastIndex] !== ch) {
                                list.add(ch)
                            }
                        }
                    }
                }
                if (SmartChannelMapper.isUkCaChannel(ch)) {
                    val hasEpg = epgBySourceAndTvgIdLower.containsKey(ch.sourceId to ch.tvgIdLower) ||
                        epgByTvgIdLower.containsKey(ch.tvgIdLower)
                    if (queryProgramsOnDemand || hasEpg) ukCaList.add(ch)
                }
            }
            return SportsLookups(
                matchBucketById = mbTmp,
                byCallSign = csTmp,
                visibleByNetwork = netTmp,
                channelsByWord = wordTmp,
                ukCaEpgChannels = ukCaList,
            )
        }

        fun getPrograms(ch: ChannelEntity): List<EpgProgramEntity> {
            if (ch.tvgIdLower.isEmpty()) return emptyList()
            return epgBySourceAndTvgIdLower[ch.sourceId to ch.tvgIdLower]
                ?: epgByTvgIdLower[ch.tvgIdLower]
                ?: emptyList()
        }

        fun getFailoverPeers(
            ch: ChannelEntity,
            triedIds: Set<String>,
            healthTiers: Map<String, Pair<Int, Int>> = emptyMap(),
            verifiedStats: Map<String, VerifiedStreamStats> = emptyMap(),
            providerPenalties: Map<String, Int> = emptyMap(),
        ): List<ChannelEntity> {
            val pool = ArrayList<ChannelEntity>()
            candidatesByCanonKey[ch.canonicalKey]?.let { pool.addAll(it) }
            if (ch.secondaryNetworkKey.isNotEmpty()) {
                candidatesBySecNetKey[ch.secondaryNetworkKey]?.let { pool.addAll(it) }
            }
            val copyKey = SmartChannelMapper.normalizeCopyFallbackKey(ch.title)
            if (copyKey.isNotEmpty()) {
                candidatesByCopyKey[copyKey]?.let { pool.addAll(it) }
            }
            return SmartChannelMapper.selectFailoverPeers(
                target = ch,
                candidates = pool,
                sourcesById = sourcesById,
                triedChannelIds = triedIds,
                limit = 4,
                healthTiers = healthTiers,
                providerPenalties = providerPenalties,
                verifiedStats = verifiedStats,
            )
        }
    }

    data class MatchedFeedAttachment(
        val feeds: List<GameFeedOption>,
        val primaryChannelId: String?,
        val catchupChannelId: String?,
        val catchupProgram: EpgProgramEntity?,
        val matchedReplay: SportsReplayEntity?,
        private val replayChannel: ChannelEntity? = null,
    ) {
        fun replayStillAvailable(nowSec: Long): Boolean =
            catchupProgram == null || (replayChannel != null &&
                StreamUrlResolver.isCatchupAvailable(replayChannel, catchupProgram, nowSec))

        fun applyTo(game: GameEventItem): GameEventItem = game.copy(
            feeds = feeds,
            primaryChannelId = primaryChannelId,
            catchupChannelId = catchupChannelId,
            catchupProgram = catchupProgram,
            matchedReplay = matchedReplay,
        )
    }

    private class GameCandidatePlan(
        val league: String,
        val bcasts: Set<String>,
        val teamSpecificToks: List<String>,
        val homeMatchToks: List<String>,
        val awayMatchToks: List<String>,
        val singleEventNorm: String,
        val singleEventPadded: String,
        val localCallSignMeta: HashMap<String, Pair<String, Int>>,
        val allTeamCallSigns: HashMap<String, Int>,
        val paddedRsnKeywords: List<String>,
        val candById: LinkedHashMap<String, ChannelEntity>,
        val epgMatchupPairs: Pair<List<String>, List<String>>,
        val eventTitle: String?,
    )

    fun prefilterCandidateChannelsForGame(
        game: GameEventItem,
        index: CatalogIndex,
    ): List<ChannelEntity> = buildGameCandidatePlan(game, index).candById.values.toList()

    private fun buildGameCandidatePlan(
        game: GameEventItem,
        index: CatalogIndex,
    ): GameCandidatePlan {
        val home = game.homeTeam
        val away = game.awayTeam
        val league = game.league
        val bcasts = game.broadcastNetworks.map(SmartChannelMapper::canonicalizeBroadcastNetwork).toSet()

        val rawTeamTokens = listOf(
            home.name, home.location, home.nickname, home.shortName,
            away.name, away.location, away.nickname, away.shortName,
        ).filter { it.length >= 3 }
        val normTeamTokens = rawTeamTokens
            .map { SmartChannelMapper.normalizeSearchBlob(it) }
            .filter { it.length >= 3 }
            .distinct()

        val isCollegeLeague = league.trim().lowercase() in COLLEGE_LEAGUES
        fun teamSpecificPaddedToks(team: TeamCompetitor): List<String> {
            val locNorm = SmartChannelMapper.normalizeSearchBlob(team.location)
            val nickNorm = SmartChannelMapper.normalizeSearchBlob(team.nickname)
            val shortVal = team.shortName.trim()
            val vals = mutableListOf(team.name)
            // M75: For college leagues, do not include bare single-word nicknames (e.g. WILDCATS/TIGERS/BULLDOGS)
            // as standalone team tokens because dozens of schools share them.
            if (!isCollegeLeague || ' ' in nickNorm) {
                vals.add(team.nickname)
            }
            if (isCollegeLeague) {
                // In NCAA sports, ESPN's location/shortName is the university name ("Alabama", "Tennessee"),
                // which TV guides and replays use directly ("Alabama at Tennessee").
                if (shortVal.isNotEmpty()) vals.add(shortVal)
                if (team.location.isNotBlank()) vals.add(team.location)
            } else if (shortVal.isNotEmpty() && SmartChannelMapper.normalizeSearchBlob(shortVal) != locNorm) {
                vals.add(shortVal)
            }
            val specific = vals
                .filter { it.isNotBlank() }
                .map { SmartChannelMapper.normalizeSearchBlob(it) }
                .filter { norm ->
                    norm.length >= 3 &&
                        (isCollegeLeague || norm != locNorm) &&
                        (' ' in norm || norm !in AMBIGUOUS_SINGLE_WORD_NICKNAMES)
                }
                .distinct()
                .map { " $it " }
            if (specific.isNotEmpty()) return specific
            // Single-word team with no distinct nickname (e.g. "Arsenal"): fall back to full normalized name.
            val fullNorm = SmartChannelMapper.normalizeSearchBlob(team.name)
            return if (fullNorm.length >= 3 && (' ' in fullNorm || fullNorm !in AMBIGUOUS_SINGLE_WORD_NICKNAMES)) {
                listOf(" $fullNorm ")
            } else {
                emptyList()
            }
        }

        val homeSpecific = teamSpecificPaddedToks(home)
        val awaySpecific = teamSpecificPaddedToks(away)
        val teamSpecificToks = (homeSpecific + awaySpecific).distinct()
        // Strictly require team-specific tokens (not bare city names!) for matchup confirmation so
        // Chicago Bulls vs Detroit Pistons never falsely verifies a Bears vs Lions broadcast (SP-H1).
        val homeMatchToks = (homeSpecific - awaySpecific.toSet()).ifEmpty { homeSpecific }
        val awayMatchToks = (awaySpecific - homeSpecific.toSet()).ifEmpty { awaySpecific }

        val singleEventNorm = if (away.name.isBlank()) SmartChannelMapper.normalizeSearchBlob(game.title) else ""
        val singleEventPadded = if (singleEventNorm.length >= 3) " $singleEventNorm " else ""

        val (homeDma, homeRsns, homePrio) = teamDmaCallSigns(home, league)
        val (awayDma, awayRsns, awayPrio) = teamDmaCallSigns(away, league)

        val localCallSignMeta = HashMap<String, Pair<String, Int>>()
        val allTeamCallSigns = HashMap<String, Int>()
        for ((csMap, prio) in listOf(homeDma to homePrio, awayDma to awayPrio)) {
            for ((net, signs) in csMap) {
                for (cs in signs) {
                    val csUp = cs.uppercase()
                    allTeamCallSigns[csUp] = minOf(prio, allTeamCallSigns[csUp] ?: prio)
                    if (net in bcasts) {
                        val prevPrio = localCallSignMeta[csUp]?.second ?: prio
                        localCallSignMeta[csUp] = net to minOf(prio, prevPrio)
                    }
                }
            }
        }

        val rsnKeywords = (homeRsns + awayRsns)
            .map { SmartChannelMapper.normalizeSearchBlob(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        val paddedRsnKeywords = rsnKeywords.filter { it.length >= 2 }.map { " $it " }

        val candById = LinkedHashMap<String, ChannelEntity>()
        for (csUp in allTeamCallSigns.keys) {
            index.byCallSign[csUp]?.forEach { candById[it.channelId] = it }
        }
        for (net in bcasts) {
            index.visibleByNetwork[net]?.forEach { candById[it.channelId] = it }
        }
        for (rk in rsnKeywords) {
            val rkWords = rk.split(' ').filter { it.isNotEmpty() }
            val smallest = rkWords.map { index.channelsByWord[it].orEmpty() }.minByOrNull { it.size }.orEmpty()
            for (ch in smallest) {
                if (index.matchBucket(ch) != "Live Events") candById[ch.channelId] = ch
            }
        }
        if (normTeamTokens.isNotEmpty()) {
            for (nt in normTeamTokens) {
                val words = nt.split(' ').filter { it.isNotEmpty() }
                val smallest = words.map { index.channelsByWord[it].orEmpty() }.minByOrNull { it.size }.orEmpty()
                for (ch in smallest) {
                    if (index.matchBucket(ch) == "Live Events" || index.matchBucket(ch) == "Hidden UK/CA Sports" || index.matchBucket(ch) == "Hidden US Team Feeds") {
                        candById[ch.channelId] = ch
                    }
                }
            }
        } else if (singleEventNorm.isNotEmpty()) {
            val sigWords = singleEventNorm.split(' ').filter { it.length >= 4 }.take(4)
            for (w in sigWords) {
                index.channelsByWord[w].orEmpty().forEach { ch ->
                    if (index.matchBucket(ch) == "Live Events") candById[ch.channelId] = ch
                }
            }
        }
        val epgMatchupPairs = Pair(homeMatchToks, awayMatchToks)
        val eventTitle = singleEventPadded.takeIf { it.isNotEmpty() }

        // Pre-filter UK/CA EPG channels so we don't blindly query Room for every UK/CA channel on every game (SP-M3).
        val ukCaSportHint = when (league.trim().lowercase()) {
            "nfl", "cfb", "ncaaf" -> "NFL"
            "nba", "wnba", "ncaab", "ncaaw" -> "NBA"
            "nhl" -> "NHL"
            "mlb" -> "MLB"
            "f1" -> "F1"
            "ufc" -> "UFC"
            else -> ""
        }
        for (ch in index.ukCaEpgChannels) {
            if (ch.channelId in candById) continue
            if (!index.queryProgramsOnDemand) {
                val cachedProgs = index.getPrograms(ch)
                if (epgStatusForChannel(cachedProgs, game.startTs, eventTitle, epgMatchupPairs, game.league) == "confirmed") {
                    candById[ch.channelId] = ch
                }
            } else {
                val hintMatch = ukCaSportHint.isNotEmpty() && " $ukCaSportHint " in ch.paddedBlob
                val titleMatch = teamSpecificToks.any { it in ch.paddedBlob }
                if (hintMatch || titleMatch) {
                    candById[ch.channelId] = ch
                }
            }
        }
        return GameCandidatePlan(
            league = league,
            bcasts = bcasts,
            teamSpecificToks = teamSpecificToks,
            homeMatchToks = homeMatchToks,
            awayMatchToks = awayMatchToks,
            singleEventNorm = singleEventNorm,
            singleEventPadded = singleEventPadded,
            localCallSignMeta = localCallSignMeta,
            allTeamCallSigns = allTeamCallSigns,
            paddedRsnKeywords = paddedRsnKeywords,
            candById = candById,
            epgMatchupPairs = epgMatchupPairs,
            eventTitle = eventTitle,
        )
    }

    fun matchFeeds(
        game: GameEventItem,
        index: CatalogIndex,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
        loadPrograms: ((List<ChannelEntity>) -> Map<String, List<EpgProgramEntity>>)? = null,
    ): MatchedFeedAttachment {
        val plan = buildGameCandidatePlan(game, index)
        val league = plan.league
        val bcasts = plan.bcasts
        val teamSpecificToks = plan.teamSpecificToks
        val homeMatchToks = plan.homeMatchToks
        val awayMatchToks = plan.awayMatchToks
        val singleEventNorm = plan.singleEventNorm
        val singleEventPadded = plan.singleEventPadded
        val localCallSignMeta = plan.localCallSignMeta
        val allTeamCallSigns = plan.allTeamCallSigns
        val paddedRsnKeywords = plan.paddedRsnKeywords
        val candById = plan.candById
        val epgMatchupPairs = plan.epgMatchupPairs
        val eventTitle = plan.eventTitle

        val programs = loadPrograms?.invoke(candById.values.toList())
        fun programsFor(ch: ChannelEntity): List<EpgProgramEntity> =
            if (programs == null) index.getPrograms(ch) else programs[ch.channelId].orEmpty()

        val scoredCandidates = mutableListOf<ScoredFeed>()

        val isCollegeLeague = league.trim().lowercase() in COLLEGE_LEAGUES
        for (ch in candById.values) {
            val epgState = epgStatusForChannel(programsFor(ch), game.startTs, eventTitle, epgMatchupPairs, league)
            var confidence: String? = null
            var rankTier = 99
            var badge = ""
            var teamPrio = 1
            val csUp = ch.callSign.uppercase()

            // 1 & 2. Competing Team Home-DMA Station Check
            if (ch.visibility != "hidden_pool" && csUp.isNotEmpty() && csUp in allTeamCallSigns) {
                teamPrio = allTeamCallSigns[csUp] ?: 1
                if (epgState == "confirmed") {
                    confidence = "confirmed_xmltv"
                    rankTier = 1
                    badge = "Verified EPG"
                } else if (csUp in localCallSignMeta && epgState != "contradicted") {
                    val (listedNet, metaPrio) = localCallSignMeta.getValue(csUp)
                    teamPrio = metaPrio
                    val listedNetPadded = SmartChannelMapper.normalizeSearchBlob(listedNet)
                        .takeIf { it.isNotEmpty() }
                        ?.let { " $it " }
                    if (ch.network.isEmpty() ||
                        SmartChannelMapper.canonicalizeBroadcastNetwork(ch.network) == listedNet ||
                        (listedNetPadded != null && listedNetPadded in ch.paddedBlob)
                    ) {
                        confidence = "inferred_home_dma"
                        rankTier = 3
                        badge = "Home Market (Inferred)"
                    }
                }
            }

            // RSN check
            if (confidence == null &&
                ch.visibility != "hidden_pool" &&
                index.matchBucket(ch) != "Live Events" &&
                paddedRsnKeywords.isNotEmpty() &&
                paddedRsnKeywords.any { it in ch.paddedBlob }
            ) {
                if (epgState == "confirmed") {
                    confidence = "confirmed_xmltv"
                    rankTier = 1
                    badge = "Verified EPG"
                } else if (epgState != "contradicted") {
                    confidence = "inferred_home_dma"
                    rankTier = 4
                    badge = "Home Market (Inferred)"
                }
            }

            // 3. Confirmed National Network
            if (confidence == null &&
                ch.visibility != "hidden_pool" &&
                index.matchBucket(ch) != "Live Events" &&
                ch.network.isNotEmpty()
            ) {
                val canonNet = SmartChannelMapper.canonicalizeBroadcastNetwork(ch.network)
                val mismatchedEspnVariant = canonNet == "ESPN" && OTHER_ESPN_FEED.containsMatchIn(ch.title)
                // Do not treat regional NBC Sports RSNs (e.g. NBC Sports Boston/Bay Area) as national NBC Sports (SP-M6).
                val regionalNbcSportsRsn = canonNet == "NBC SPORTS" && SmartChannelMapper.hasRegionalQualifier(ch.title)
                if (!mismatchedEspnVariant && !regionalNbcSportsRsn && canonNet in bcasts && (canonNet in NATIONAL_NETWORKS || index.matchBucket(ch) in LOCAL_RECOGNIZED_BUCKETS)) {
                    if (epgState != "contradicted") {
                        confidence = "network_suggestion"
                        rankTier = 4
                        badge = "Network suggestion"
                    }
                }
            }

            // 4. Dynamic Live Events
            if (confidence == null && index.matchBucket(ch) == "Live Events" && !hasConflictingSportOrGender(ch.paddedBlob, league)) {
                val bothTeams = homeMatchToks.isNotEmpty() && awayMatchToks.isNotEmpty() &&
                    homeMatchToks.any { containsTeamToken(ch.paddedBlob, it, isCollegeLeague) } &&
                    awayMatchToks.any { containsTeamToken(ch.paddedBlob, it, isCollegeLeague) }
                val singleEv = singleEventPadded.isNotEmpty() && (
                    singleEventPadded in ch.paddedBlob ||
                        singleEventNorm.split(' ').count { it.length >= 4 && " $it " in ch.paddedBlob } >= 2
                    )
                if (epgState == "confirmed" || (epgState != "contradicted" && (bothTeams || singleEv))) {
                    confidence = "live_event"
                    rankTier = 2
                    badge = "Provider event"
                }
            }

            // 5. Dedicated US Team Feeds
            if (confidence == null && index.matchBucket(ch) == "Hidden US Team Feeds" && teamSpecificToks.isNotEmpty()) {
                val feedLeague = teamFeedLeague(ch)
                val gameLeague = league.trim().lowercase()
                if (feedLeague != null &&
                    feedLeague == gameLeague &&
                    epgState != "contradicted" &&
                    teamSpecificToks.any { it in ch.paddedBlob }
                ) {
                    confidence = "inferred_team_feed"
                    rankTier = 5
                    badge = "Team Feed"
                }
            }

            // 6. UK / CA English Sports Backups
            if (confidence == null && (index.matchBucket(ch) == "Hidden UK/CA Sports" || SmartChannelMapper.isUkCaChannel(ch))) {
                val bothTeams = homeMatchToks.isNotEmpty() && awayMatchToks.isNotEmpty() &&
                    homeMatchToks.any { containsTeamToken(ch.paddedBlob, it, isCollegeLeague) } &&
                    awayMatchToks.any { containsTeamToken(ch.paddedBlob, it, isCollegeLeague) }
                if (epgState == "confirmed" || bothTeams || (
                        awayMatchToks.isEmpty() && teamSpecificToks.size >= 2 &&
                            teamSpecificToks.count { containsTeamToken(ch.paddedBlob, it, isCollegeLeague) } >= 2
                        )
                ) {
                    confidence = "unverified_regional"
                    rankTier = 6
                    badge = "UK/CA Sports Backup"
                }
            }

            if (confidence != null && epgState == "confirmed") {
                confidence = "confirmed_xmltv"
                rankTier = 1
                badge = "Verified EPG"
            }
            if (confidence == null || epgState == "contradicted") continue

            val isStandby = ch.visibility == "standby"
            if (isStandby && badge.isNotEmpty() && "• Alt" !in badge) {
                badge = "$badge • Alt"
            }
            val (hTier, failCnt) = feedHealthStore.healthTier(ch.channelId, nowMs)
            val srcPrio = index.sourcesById[ch.sourceId]?.priority ?: 100

            scoredCandidates.add(
                ScoredFeed(
                    channel = ch,
                    feed = GameFeedOption(
                        channelId = ch.channelId,
                        sourceId = ch.sourceId,
                        title = ch.title,
                        group = ch.rawGroup,
                        bucket = ch.bucket,
                        callSign = ch.callSign,
                        network = ch.network,
                        carriageConfidence = confidence,
                        badge = badge,
                        rankTier = rankTier,
                        healthTier = hTier,
                        fpsTier = ch.fpsTier,
                        heightPx = ch.heightPx,
                        hasCatchup = ch.hasCatchup,
                    ),
                    hTier = hTier,
                    rankTier = rankTier,
                    teamPrio = teamPrio,
                    srcPrio = srcPrio,
                    isStandby = if (isStandby) 1 else 0,
                    failCnt = failCnt,
                )
            )
        }

        val scoredComparator = Comparator<ScoredFeed> { a, b ->
            var c = a.hTier.compareTo(b.hTier)
            if (c != 0) return@Comparator c
            c = a.rankTier.compareTo(b.rankTier)
            if (c != 0) return@Comparator c
            c = a.teamPrio.compareTo(b.teamPrio)
            if (c != 0) return@Comparator c
            c = a.srcPrio.compareTo(b.srcPrio)
            if (c != 0) return@Comparator c
            c = a.isStandby.compareTo(b.isStandby)
            if (c != 0) return@Comparator c
            c = b.channel.fpsTier.compareTo(a.channel.fpsTier)
            if (c != 0) return@Comparator c
            c = b.channel.heightPx.compareTo(a.channel.heightPx)
            if (c != 0) return@Comparator c
            c = a.failCnt.compareTo(b.failCnt)
            if (c != 0) return@Comparator c
            String.CASE_INSENSITIVE_ORDER.compare(a.channel.title, b.channel.title)
        }
        scoredCandidates.sortWith(scoredComparator)

        val combinedScored = mutableListOf<ScoredFeed>()
        val seenIds = HashSet<String>()
        for (item in scoredCandidates) {
            if (!seenIds.add(item.channel.channelId)) continue
            combinedScored.add(item)
            if (combinedScored.size >= 18) break
        }

        val resolvedPeerPrograms = HashMap<String, List<EpgProgramEntity>>()
        if (combinedScored.isNotEmpty() && (combinedScored.size < 18 || combinedScored.first().hTier > 0)) {
            val healthSnapshot = feedHealthStore.healthSnapshot(nowMs)
            val seenAltKeys = combinedScored.map { it.channel.canonicalKey to it.channel.sourceId }.toHashSet()
            val candidatePeers = ArrayList<Pair<ChannelEntity, ScoredFeed>>()
            val peerIdsSeen = HashSet(seenIds)
            for (baseScored in combinedScored.take(4)) {
                for (peer in index.getFailoverPeers(baseScored.channel, peerIdsSeen, healthTiers = healthSnapshot)) {
                    if (peerIdsSeen.add(peer.channelId)) {
                        candidatePeers.add(peer to baseScored)
                    }
                }
            }
            val missingPeerPrograms = if (loadPrograms != null) {
                val missing = candidatePeers.map { it.first }.filter { it.channelId !in candById }
                if (missing.isNotEmpty()) loadPrograms(missing) else emptyMap()
            } else {
                emptyMap()
            }
            for ((peer, baseScored) in candidatePeers) {
                seenIds.add(peer.channelId)
                val pKey = peer.canonicalKey to peer.sourceId
                if (pKey in seenAltKeys) continue
                val peerProgs = if (loadPrograms != null && peer.channelId !in candById) {
                    missingPeerPrograms[peer.channelId].orEmpty()
                } else {
                    programsFor(peer)
                }
                resolvedPeerPrograms[peer.channelId] = peerProgs
                val peerEpg = epgStatusForChannel(peerProgs, game.startTs, eventTitle, epgMatchupPairs, league)
                if (peerEpg == "contradicted") continue
                seenAltKeys.add(pKey)
                val baseFeed = baseScored.feed
                val (hTier, failCnt) = healthSnapshot[peer.channelId] ?: feedHealthStore.healthTier(peer.channelId, nowMs)
                val srcPrio = index.sourcesById[peer.sourceId]?.priority ?: 100
                val (altConf, altLabel, altRank) = if (peerEpg == "confirmed") {
                    Triple("confirmed_xmltv", "Verified EPG • Alt", 1)
                } else {
                    val c = if (baseFeed.carriageConfidence == "confirmed_xmltv") "inferred_home_dma" else baseFeed.carriageConfidence
                    val baseBadge = if (baseFeed.badge == "Verified EPG") "Alternate Feed" else baseFeed.badge
                    val altBadge = if (baseBadge.endsWith("• Alt")) baseBadge else "$baseBadge • Alt"
                    Triple(c, altBadge, maxOf(baseFeed.rankTier, 2))
                }
                combinedScored.add(
                    ScoredFeed(
                        channel = peer,
                        feed = GameFeedOption(
                            channelId = peer.channelId,
                            sourceId = peer.sourceId,
                            title = peer.title,
                            group = peer.rawGroup,
                            bucket = peer.bucket,
                            callSign = peer.callSign,
                            network = peer.network,
                            carriageConfidence = altConf,
                            badge = altLabel,
                            rankTier = altRank,
                            healthTier = hTier,
                            fpsTier = peer.fpsTier,
                            heightPx = peer.heightPx,
                            hasCatchup = peer.hasCatchup,
                        ),
                        hTier = hTier,
                        rankTier = altRank,
                        teamPrio = baseScored.teamPrio,
                        srcPrio = srcPrio,
                        isStandby = 1,
                        failCnt = failCnt,
                    ),
                )
            }
            combinedScored.sortWith(scoredComparator)
        }

        val finalScored = combinedScored.take(18)
        val feeds = finalScored.map { it.feed }

        // Link Catch-Up or Sports Replay VOD for completed games
        var catchupChanId: String? = null
        var catchupProg: EpgProgramEntity? = null
        var matchedReplay: SportsReplayEntity? = null
        if (game.isCompleted && game.startTs > 0L) {
            val nowSec = nowMs / 1000L
            for (scored in finalScored) {
                val ch = scored.channel
                if (!ch.hasCatchup) continue
                val winStart = game.startTs - 1800L
                val winEnd = game.startTs + 14_400L
                val chProgs = resolvedPeerPrograms[ch.channelId] ?: programsFor(ch)
                val progs = chProgs.filter { it.endEpochSec > winStart && it.startEpochSec < winEnd }
                val hit = progs.firstOrNull { prog ->
                    StreamUrlResolver.isCatchupAvailable(ch, prog, nowSec) &&
                    !hasConflictingSportOrGender(" ${prog.normBlob} ", league) &&
                        matchesEvent(" ${prog.normBlob} ", eventTitle, epgMatchupPairs, isCollegeLeague)
                }
                if (hit != null) {
                    catchupChanId = ch.channelId
                    catchupProg = hit
                    break
                }
            }
            if (index.replays.isNotEmpty()) {
                matchedReplay = findMatchingSportsReplay(game, index.replays, homeMatchToks, awayMatchToks, teamSpecificToks)
            }
        }

        return MatchedFeedAttachment(
            feeds = feeds,
            primaryChannelId = feeds.firstOrNull()?.channelId,
            catchupChannelId = catchupChanId,
            replayChannel = catchupChanId?.let { id -> finalScored.first { it.channel.channelId == id }.channel },
            catchupProgram = catchupProg,
            matchedReplay = matchedReplay,
        )
    }

    private fun buildDateRegexes(date: kotlinx.datetime.LocalDate): List<Regex> {
        val yr = date.year
        val mo = date.month.number
        val moIdx = mo - 1
        val dy = date.day
        val iso = "${yr.toString().padStart(4, '0')}-${mo.toString().padStart(2, '0')}-${dy.toString().padStart(2, '0')}"
        val monthShort = MONTH_ABBREVS_LOWER[moIdx.coerceIn(0, 11)]
        return listOf(
            Regex("""(?<!\d)${Regex.escape(iso)}(?!\d)"""),
            Regex("""(?<!\d)0?$mo[/\-.]0?$dy(?!\d)"""),
            Regex("""(?<![a-z])${Regex.escape(monthShort)}\s+0?$dy(?!\d)"""),
        )
    }

    private fun findMatchingSportsReplay(
        game: GameEventItem,
        replays: List<SportsReplayEntity>,
        homePadded: List<String>,
        awayPadded: List<String>,
        teamSpecificToks: List<String>,
    ): SportsReplayEntity? {
        if (homePadded.isEmpty() && awayPadded.isEmpty() && teamSpecificToks.isEmpty()) return null
        val isCollegeLeague = game.league.trim().lowercase() in COLLEGE_LEAGUES
        val leagueKeyLow = game.league.trim().lowercase()
        val leagueTz = if (leagueKeyLow in US_TIMEZONE_LEAGUES) {
            runCatching { TimeZone.of("America/New_York") }.getOrElse { TimeZone.currentSystemDefault() }
        } else {
            TimeZone.currentSystemDefault()
        }
        val localTz = TimeZone.currentSystemDefault()
        val leagueDate = if (game.startTs > 0L) {
            Instant.fromEpochSeconds(game.startTs).toLocalDateTime(leagueTz).date
        } else {
            null
        }
        val localDate = if (game.startTs > 0L) {
            Instant.fromEpochSeconds(game.startTs).toLocalDateTime(localTz).date
        } else {
            null
        }
        val acceptedDates = setOfNotNull(leagueDate?.toString(), localDate?.toString())
        val acceptedYears = setOfNotNull(leagueDate?.year, localDate?.year)
        // Providers name January-June games by the year the season started ("NFL 2026 Week 18").
        val seasonStartYear = leagueDate
            ?.takeIf { leagueKeyLow in CROSS_YEAR_SEASON_LEAGUES && it.month.number <= 6 }
            ?.let { it.year - 1 }
        val leagueDateRegexes = leagueDate?.let(::buildDateRegexes).orEmpty()
        val localDateRegexes = if (localDate != null && localDate != leagueDate) buildDateRegexes(localDate) else emptyList()

        val candidates = ArrayList<Triple<Int, Long, SportsReplayEntity>>()
        for (rep in replays) {
            if (game.startTs > 0L && rep.addedEpochSec > 0L) {
                val delta = kotlin.math.abs(rep.addedEpochSec - game.startTs)
                if (delta > 6L * 86_400L) continue
            }
            val padded = " ${rep.normBlob} "
            if (hasConflictingSportOrGender(padded, game.league)) continue
            val teamMatch = if (homePadded.isNotEmpty() && awayPadded.isNotEmpty()) {
                homePadded.any { containsTeamToken(padded, it, isCollegeLeague) } &&
                    awayPadded.any { containsTeamToken(padded, it, isCollegeLeague) }
            } else if (teamSpecificToks.isNotEmpty()) {
                teamSpecificToks.any { containsTeamToken(padded, it, isCollegeLeague) }
            } else {
                false
            }
            if (!teamMatch) continue
            val titleDates = com.dialbird.app.data.mapping.SportsReplayFilter.replayTitleDates(rep.title)
            if (acceptedYears.isNotEmpty()) {
                val titleYears = REPLAY_TITLE_YEAR_RE.findAll(REPLAY_RESOLUTION.replace(rep.title, " "))
                    .flatMap { hit ->
                        val year = hit.groupValues[1].toInt()
                        val suffix = hit.groupValues[2].toIntOrNull()
                        if (suffix == (year + 1) % 100) listOf(year, year + 1) else listOf(year)
                    }
                    .toList()
                // Without an upload time, last season's replay of the same matchup is indistinguishable.
                val seasonYearAccepted = seasonStartYear != null && rep.addedEpochSec > 0L && titleDates.isEmpty() &&
                    seasonStartYear in titleYears
                if (titleYears.isNotEmpty() && titleYears.none { it in acceptedYears } && !seasonYearAccepted) continue
            }

            if (acceptedDates.isNotEmpty() && titleDates.isNotEmpty() && titleDates.none { it in acceptedDates }) continue
            val titleLow = rep.title.lowercase()
            val leagueDateHit = leagueDateRegexes.any { it.containsMatchIn(titleLow) }
            val localDateHit = !leagueDateHit && localDateRegexes.any { it.containsMatchIn(titleLow) }
            val timeScore = if (game.startTs > 0L && rep.addedEpochSec > 0L) {
                kotlin.math.abs(rep.addedEpochSec - game.startTs)
            } else {
                Long.MAX_VALUE / 4L
            }
            val dateRank = when {
                leagueDateHit || leagueDate?.toString() in titleDates -> 0
                localDateHit || localDate?.toString() in titleDates -> 1
                else -> 2
            }
            candidates.add(Triple(dateRank, timeScore, rep))
        }
        return candidates.minWithOrNull(compareBy({ it.first }, { it.second }))?.third
    }

    private fun teamDmaCallSigns(
        team: TeamCompetitor,
        league: String,
    ): Triple<Map<String, List<String>>, List<String>, Int> {
        for (mt in myTeams) {
            for (lg in mt.leagues) {
                if (lg.leagueKey == league && lg.espnId.isNotBlank() && lg.espnId == team.espnId) {
                    return Triple(mt.homeDmaCallSigns, mt.rsnKeywords, 0)
                }
            }
        }
        val locUp = team.location.uppercase().trim()
        val dmaKey = if (locUp == "WASHINGTON" && league.trim().lowercase() in COLLEGE_LEAGUES &&
            (team.nickname.equals("Huskies", true) || team.name.contains("Huskies", true))
        ) "SEATTLE" else effectiveCityToDmaKey[locUp]
        if (dmaKey != null) {
            dmaDirectory[dmaKey]?.let { return Triple(it, emptyList(), 1) }
        }
        return Triple(emptyMap(), emptyList(), 1)
    }

    private fun matchesEvent(
        text: String,
        eventTitle: String?,
        teams: Pair<List<String>, List<String>>,
        isCollegeLeague: Boolean = false,
    ): Boolean =
        (eventTitle != null && eventTitle in text) ||
            (teams.first.any { containsTeamToken(text, it, isCollegeLeague) } &&
                teams.second.any { containsTeamToken(text, it, isCollegeLeague) })

    private fun epgStatusForChannel(
        progs: List<EpgProgramEntity>,
        gameStartTs: Long,
        eventTitle: String?,
        matchupPairs: Pair<List<String>, List<String>>,
        league: String,
    ): String {
        val isCollegeLeague = league.trim().lowercase() in COLLEGE_LEAGUES
        if (gameStartTs <= 0L || progs.isEmpty()) return "blank"
        val nearStart = progs.filter { it.endEpochSec > gameStartTs && it.startEpochSec <= gameStartTs + 600L }
        fun matches(p: EpgProgramEntity): Boolean {
            val text = " " + p.normBlob + " "
            return !hasConflictingSportOrGender(text, league) &&
                matchesEvent(text, eventTitle, matchupPairs, isCollegeLeague)
        }
        val atKickoff = nearStart.filter { it.startEpochSec <= gameStartTs }
        if (atKickoff.any(::matches)) return "confirmed"
        if (atKickoff.any { program ->
                val title = program.title.trim().uppercase()
                hasConflictingSportOrGender(" " + program.normBlob + " ", league) ||
                    (program.isSpecificMatchup && title !in GENERIC_EPG_EXCLUSIONS)
            }
        ) return "contradicted"
        if (nearStart.any(::matches)) return "confirmed"
        if (nearStart.any { it.isSpecificMatchup && it.title.trim().uppercase() !in GENERIC_EPG_EXCLUSIONS }) {
            return "contradicted"
        }
        return "blank"
    }

    private fun teamFeedLeague(ch: ChannelEntity): String? {
        for (raw in listOf(ch.rawGroup, ch.title)) {
            val m = TEAM_FEED_LEAGUE_RE.find(raw)
            if (m != null) return m.groupValues[1].lowercase()
        }
        return null
    }

    private data class ScoredFeed(
        val channel: ChannelEntity,
        val feed: GameFeedOption,
        val hTier: Int,
        val rankTier: Int,
        val teamPrio: Int,
        val srcPrio: Int,
        val isStandby: Int,
        val failCnt: Int,
    )

    companion object {
        private val OTHER_ESPN_FEED = Regex("""(?i)\bESPN\s*(?:8|DEPORTES|COLLEGE EXTRA|NEWS|U\b|\+)|\bESPNU\b""")
        private val COLLEGE_LEAGUES = setOf("cfb", "ncaaf", "ncaab", "ncaaw", "college-baseball", "college-softball", "sec")
        private val US_TIMEZONE_LEAGUES = setOf(
            "nfl", "nba", "wnba", "mlb", "nhl", "mls", "cfb", "ncaaf", "ncaab", "ncaaw",
            "college-baseball", "college-softball", "sec", "ufc",
        )
        private val CROSS_YEAR_SEASON_LEAGUES = setOf(
            "nfl", "cfb", "ncaaf", "nba", "nhl", "ncaab", "ncaaw",
            "epl", "ucl", "uel", "laliga", "bundesliga", "seriea", "ligue1",
        )
        private val SCHOOL_FOLLOWING_QUALIFIERS = setOf(
            "STATE", "ST", "TECH", "SOUTHERN", "A", "AM", "CHRISTIAN", "INTERNATIONAL", "OH", "FL",
        )
        private val SCHOOL_PRECEDING_QUALIFIERS = setOf(
            "EASTERN", "WESTERN", "NORTHERN", "SOUTHERN", "CENTRAL", "NORTH", "SOUTH", "EAST", "WEST", "MIDDLE", "UT",
        )
        private val WOMENS_GENDER_TOKENS = setOf("WOMEN", "WOMENS", "WBB", "NCAAW", "WNBA", "W SOCCER", "W BASKETBALL", "W VOLLEYBALL", "W HOCKEY")
        private val MENS_GENDER_TOKENS = setOf("MEN", "MENS", "MBB", "NBA", "NCAAB")

        internal fun containsTeamToken(
            paddedBlob: String,
            paddedTok: String,
            isCollegeLeague: Boolean,
        ): Boolean {
            if (paddedTok.isEmpty()) return false
            val trimmed = paddedTok.trim()
            val singleWordSchool = isCollegeLeague && ' ' !in trimmed
            if (!singleWordSchool) return paddedTok in paddedBlob
            var start = 0
            while (true) {
                val idx = paddedBlob.indexOf(paddedTok, startIndex = start)
                if (idx < 0) return false
                // Inspect previous word before idx
                var prevEnd = idx - 1
                while (prevEnd >= 0 && paddedBlob[prevEnd] == ' ') prevEnd--
                val prevWord = if (prevEnd >= 0) {
                    var prevStart = prevEnd
                    while (prevStart > 0 && paddedBlob[prevStart - 1] != ' ') prevStart--
                    paddedBlob.substring(prevStart, prevEnd + 1)
                } else {
                    ""
                }
                // Inspect next word after idx + paddedTok.length
                var nextStart = idx + paddedTok.length
                while (nextStart < paddedBlob.length && paddedBlob[nextStart] == ' ') nextStart++
                val nextWord = if (nextStart < paddedBlob.length) {
                    var nextEnd = nextStart
                    while (nextEnd < paddedBlob.length && paddedBlob[nextEnd] != ' ') nextEnd++
                    paddedBlob.substring(nextStart, nextEnd)
                } else {
                    ""
                }
                if (prevWord !in SCHOOL_PRECEDING_QUALIFIERS && nextWord !in SCHOOL_FOLLOWING_QUALIFIERS) {
                    return true
                }
                start = idx + 1
            }
        }

        internal fun hasConflictingSportOrGender(paddedBlob: String, league: String): Boolean {
            val l = league.trim().lowercase()
            val isWomensLeague = l == "wnba" || l == "ncaaw" || l == "college-softball"
            if (!isWomensLeague && WOMENS_GENDER_TOKENS.any { " $it " in paddedBlob }) return true
            if (isWomensLeague && MENS_GENDER_TOKENS.any { " $it " in paddedBlob }) return true
            val isSoccer = l in setOf("epl", "mls", "ucl", "laliga", "bundesliga", "seriea", "ligue1", "soccer")
            val isBaseball = l in setOf("mlb", "college-baseball")
            val isSoftball = l == "college-softball"
            val isHockey = l == "nhl"
            val isFootball = l in setOf("nfl", "cfb", "ncaaf")
            val isBasketball = l in setOf("nba", "wnba", "ncaab", "ncaaw")
            if (isFootball && " BASKETBALL " in paddedBlob) return true
            if (isBasketball && " FOOTBALL " in paddedBlob) return true
            if (!isSoccer && " SOCCER " in paddedBlob) return true
            if (" VOLLEYBALL " in paddedBlob) return true
            if (!isSoftball && " SOFTBALL " in paddedBlob) return true
            if (!isBaseball && (" BASEBALL " in paddedBlob || " MLB " in paddedBlob)) return true
            if (!isHockey && (" HOCKEY " in paddedBlob || " NHL " in paddedBlob)) return true
            if (!isFootball && (" NFL " in paddedBlob || " NCAAF " in paddedBlob)) return true
            if (!isBasketball && (" NBA " in paddedBlob || " NCAAB " in paddedBlob)) return true
            if (l != "ufc" && " UFC " in paddedBlob) return true
            if (l != "f1" && " F1 " in paddedBlob) return true
            return false
        }
        private val LOCAL_RECOGNIZED_BUCKETS = setOf("Local TV", "Regional TV", "US Local TV")
        private val TEAM_FEED_LEAGUE_RE = Regex("""\b(NFL|NBA|NHL|MLB)\b""", RegexOption.IGNORE_CASE)
        private val GENERIC_EPG_EXCLUSIONS = listOf("NFL FOOTBALL", "COLLEGE FOOTBALL", "SPORTSCENTER", "TO BE ANNOUNCED", "TBA")
        // Uppercase to match SmartChannelMapper.normalizeSearchBlob() output (SP-L4).
        private val AMBIGUOUS_SINGLE_WORD_NICKNAMES = setOf(
            "HEAT", "MAGIC", "JAZZ", "NETS", "REDS", "RAYS", "BLUES", "STARS", "WILD",
            "FIRE", "CREW", "UNION", "UNITED", "CITY", "REAL", "INTER", "SUNS", "BILLS",
            "JETS", "RAMS", "WAVE", "PRIDE", "SPIRIT", "CURRENT", "RACING", "RUSH", "STORM",
        )
        private val CNBC_RE = Regex("""(?<![A-Z0-9])CNBC(?![A-Z0-9])""")
        private val MSNBC_RE = Regex("""(?<![A-Z0-9])MSNBC(?![A-Z0-9])""")
        private val NBCSN_RE = Regex("""(?<![A-Z0-9])NBCSN(?![A-Z0-9])""")
        private val BROADCAST_TOKEN_REGEXES: List<Pair<String, Regex>> = listOf(
            "ESPN+", "ESPN2", "ESPNU", "ESPNEWS", "ESPN", "FS1", "FS2",
            "NFL NETWORK", "NFL REDZONE", "NBA TV", "MLB NETWORK", "NHL NETWORK",
            "TNT SPORTS", "TNT", "TBS", "TRUTV", "USA NETWORK", "GOLF CHANNEL",
            "ABC", "CBS", "FOX", "NBC", "CW",
        ).map { tok -> tok to Regex("""(?<![A-Z0-9+])${Regex.escape(tok)}(?![A-Z0-9+])""") }

        val NATIONAL_NETWORKS = setOf(
            "ESPN", "ESPN2", "ESPNU", "ESPNEWS", "ESPN+", "SEC NETWORK", "SEC+", "ACC NETWORK",
            "BIG TEN", "BTN", "BTN+", "FS1", "FS2", "NFL NETWORK", "NFL REDZONE", "NBA TV",
            "MLB NETWORK", "NHL NETWORK", "TNT", "TBS", "TRUTV", "USA NETWORK",
            "NBC SPORTS", "NBCSN",
            "GOLF CHANNEL", "CBS SPORTS", "CBSSN", "FOX ONE", "VICTORY+", "DISNEY+",
            "PEACOCK", "PARAMOUNT+", "PRIME VIDEO", "AMAZON",
        )

        val CITY_TO_DMA_KEY = mapOf(
            "NEW YORK" to "NEW_YORK", "NYC" to "NEW_YORK", "BROOKLYN" to "NEW_YORK", "NEW JERSEY" to "NEW_YORK",
            "BOSTON" to "BOSTON", "NEW ENGLAND" to "BOSTON",
            "PHILADELPHIA" to "PHILADELPHIA", "PHILLY" to "PHILADELPHIA",
            "PITTSBURGH" to "PITTSBURGH",
            "WASHINGTON" to "WASHINGTON", "DC" to "WASHINGTON",
            "BALTIMORE" to "BALTIMORE",
            "BUFFALO" to "BUFFALO",
            "HARTFORD" to "HARTFORD", "NEW HAVEN" to "HARTFORD", "STORRS" to "HARTFORD", "CONNECTICUT" to "HARTFORD",
            "PROVIDENCE" to "PROVIDENCE",
            "ATLANTA" to "ATLANTA", "GEORGIA" to "ATLANTA", "ATHENS" to "ATLANTA",
            "MIAMI" to "MIAMI", "FORT LAUDERDALE" to "MIAMI", "SOUTH FLORIDA" to "MIAMI",
            "TAMPA" to "TAMPA", "TAMPA BAY" to "TAMPA", "ST PETERSBURG" to "TAMPA",
            "ORLANDO" to "ORLANDO",
            "JACKSONVILLE" to "JACKSONVILLE",
            "CHARLOTTE" to "CHARLOTTE",
            "RALEIGH" to "RALEIGH", "DURHAM" to "RALEIGH", "CHAPEL HILL" to "RALEIGH",
            "NASHVILLE" to "NASHVILLE", "TENNESSEE" to "NASHVILLE",
            "MEMPHIS" to "MEMPHIS",
            "NEW ORLEANS" to "NEW_ORLEANS", "BATON ROUGE" to "NEW_ORLEANS", "LOUISIANA" to "NEW_ORLEANS",
            "BIRMINGHAM" to "BIRMINGHAM", "TUSCALOOSA" to "BIRMINGHAM", "ALABAMA" to "BIRMINGHAM",
            "LITTLE ROCK" to "LITTLE_ROCK", "FAYETTEVILLE" to "LITTLE_ROCK", "FORT SMITH" to "LITTLE_ROCK", "ARKANSAS" to "LITTLE_ROCK",
            "LOUISVILLE" to "LOUISVILLE", "LEXINGTON" to "LOUISVILLE", "KENTUCKY" to "LOUISVILLE",
            "CHICAGO" to "CHICAGO",
            "DETROIT" to "DETROIT", "ANN ARBOR" to "DETROIT", "MICHIGAN" to "DETROIT",
            "MINNEAPOLIS" to "MINNEAPOLIS", "ST PAUL" to "MINNEAPOLIS", "MINNESOTA" to "MINNEAPOLIS",
            "CLEVELAND" to "CLEVELAND",
            "CINCINNATI" to "CINCINNATI",
            "COLUMBUS" to "COLUMBUS", "OHIO STATE" to "COLUMBUS",
            "INDIANAPOLIS" to "INDIANAPOLIS", "INDIANA" to "INDIANAPOLIS",
            "KANSAS CITY" to "KANSAS_CITY",
            "ST LOUIS" to "ST_LOUIS", "SAINT LOUIS" to "ST_LOUIS",
            "MILWAUKEE" to "MILWAUKEE",
            "GREEN BAY" to "GREEN_BAY",
            "OMAHA" to "OMAHA", "LINCOLN" to "OMAHA", "NEBRASKA" to "OMAHA",
            "DALLAS" to "DALLAS", "FORT WORTH" to "DALLAS", "DFW" to "DALLAS", "ARLINGTON" to "DALLAS",
            "HOUSTON" to "HOUSTON",
            "AUSTIN" to "AUSTIN",
            "SAN ANTONIO" to "SAN_ANTONIO",
            "PHOENIX" to "PHOENIX", "ARIZONA" to "PHOENIX", "TEMPE" to "PHOENIX",
            "OKLAHOMA CITY" to "OKLAHOMA_CITY", "NORMAN" to "OKLAHOMA_CITY", "OKLAHOMA" to "OKLAHOMA_CITY",
            "LOS ANGELES" to "LOS_ANGELES", "LA" to "LOS_ANGELES", "ANAHEIM" to "LOS_ANGELES",
            "SAN FRANCISCO" to "SAN_FRANCISCO", "SAN JOSE" to "SAN_FRANCISCO", "OAKLAND" to "SAN_FRANCISCO", "GOLDEN STATE" to "SAN_FRANCISCO", "BAY AREA" to "SAN_FRANCISCO",
            "SEATTLE" to "SEATTLE", "TACOMA" to "SEATTLE",
            "PORTLAND" to "PORTLAND",
            "SAN DIEGO" to "SAN_DIEGO",
            "SACRAMENTO" to "SACRAMENTO",
            "LAS VEGAS" to "LAS_VEGAS", "VEGAS" to "LAS_VEGAS",
            "DENVER" to "DENVER", "COLORADO" to "DENVER", "BOULDER" to "DENVER",
            "SALT LAKE CITY" to "SALT_LAKE_CITY", "UTAH" to "SALT_LAKE_CITY", "PROVO" to "SALT_LAKE_CITY",
        )

        private val REPLAY_RESOLUTION = Regex("""\b\d{3,4}\s*[xX]\s*\d{3,4}\b""")
        private val REPLAY_TITLE_YEAR_RE = Regex("""(?<!\d)((?:19|20)\d{2})(?:[-/](\d{2})(?![-/\d]))?(?!\d)""")
        private val MONTH_ABBREVS_LOWER = arrayOf(
            "jan", "feb", "mar", "apr", "may", "jun",
            "jul", "aug", "sep", "oct", "nov", "dec",
        )

        fun normalizeBroadcastToken(raw: String): String {
            val up = raw.uppercase().trim()
            if (up.isEmpty()) return ""
            return when {
                up in setOf("SECN+", "SEC NETWORK+", "SEC+") -> "SEC+"
                up in setOf("SECN", "SEC NETWORK") -> "SEC NETWORK"
                up in setOf("ACCN", "ACC NETWORK") -> "ACC NETWORK"
                up in setOf("BTN+", "BIG TEN+") -> SmartChannelMapper.canonicalizeBroadcastNetwork("BTN+")
                up in setOf("BTN", "BIG TEN", "BIG TEN NETWORK") -> SmartChannelMapper.canonicalizeBroadcastNetwork("BTN")
                CNBC_RE.containsMatchIn(up) -> "CNBC"
                MSNBC_RE.containsMatchIn(up) -> "MSNBC"
                "NBC SPORTS" in up || NBCSN_RE.containsMatchIn(up) -> if (SmartChannelMapper.hasRegionalQualifier(up)) up else "NBC SPORTS"
                "FOX DEPORTES" in up -> "FOX DEPORTES"
                "ESPN DEPORTES" in up -> "ESPN DEPORTES"
                "FOX SOCCER" in up -> up
                "FOX NEWS" in up || "FOX BUSINESS" in up -> up
                "FOX ONE" in up -> "FOX ONE"
                "VICTORY+" in up -> "VICTORY+"
                "DISNEY+" in up -> "DISNEY+"
                "PARAMOUNT" in up -> "PARAMOUNT+"
                "PEACOCK" in up -> "PEACOCK"
                "PRIME" in up || "AMAZON" in up -> "PRIME VIDEO"
                "CBS SPORTS" in up || up == "CBSSN" -> SmartChannelMapper.canonicalizeBroadcastNetwork("CBSSN")
                else -> {
                    for ((tok, re) in BROADCAST_TOKEN_REGEXES) {
                        if (re.containsMatchIn(up)) {
                            return tok
                        }
                    }
                    up
                }
            }
        }
    }
}
