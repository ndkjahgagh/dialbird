package com.dialbird.app.sports

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import java.util.Locale

class SportsChannelMatcher(
    private val myTeams: List<MyTeamConfig>,
    private val dmaDirectory: Map<String, Map<String, List<String>>>,
    private val feedHealthStore: FeedHealthStore = FeedHealthStore(),
    allMetros: List<MetroRegionConfig> = emptyList(),
) {
    private val effectiveCityToDmaKey: Map<String, String> = buildMap {
        putAll(CITY_TO_DMA_KEY)
        for (metro in allMetros) {
            val dmaKey = metro.key.uppercase(Locale.US).trim()
            if (dmaKey.isEmpty()) continue
            put(dmaKey.replace('_', ' '), dmaKey)
            if (metro.displayName.isNotBlank()) {
                put(metro.displayName.uppercase(Locale.US).trim(), dmaKey)
            }
            for (city in metro.cities) {
                val cUp = city.uppercase(Locale.US).trim()
                if (cUp.isNotEmpty()) put(cUp, dmaKey)
            }
        }
    }

    class CatalogIndex(
        val channels: List<ChannelEntity>,
        val sourcesById: Map<String, PlaylistSourceEntity>,
        val epgBySourceAndTvgIdLower: Map<Pair<String, String>, List<EpgProgramEntity>>,
        val epgByTvgIdLower: Map<String, List<EpgProgramEntity>>,
        @Volatile var replays: List<SportsReplayEntity> = emptyList(),
        val queryProgramsOnDemand: Boolean = false,
    ) {
        val byCallSign: Map<String, List<ChannelEntity>>
        val visibleByNetwork: Map<String, List<ChannelEntity>>
        val channelsByWord: Map<String, List<ChannelEntity>>
        val ukCaEpgChannels: List<ChannelEntity>
        val candidatesByCanonKey: Map<String, List<ChannelEntity>>
        val candidatesBySecNetKey: Map<String, List<ChannelEntity>>

        init {
            val csTmp = HashMap<String, MutableList<ChannelEntity>>()
            val netTmp = HashMap<String, MutableList<ChannelEntity>>()
            val wordTmp = HashMap<String, MutableList<ChannelEntity>>()
            val ukCaList = mutableListOf<ChannelEntity>()
            val canonTmp = HashMap<String, MutableList<ChannelEntity>>()
            val secNetTmp = HashMap<String, MutableList<ChannelEntity>>()

            for (ch in channels) {
                if (ch.callSign.isNotEmpty()) {
                    csTmp.getOrPut(ch.callSign.uppercase(Locale.US)) { mutableListOf() }.add(ch)
                }
                if (ch.network.isNotEmpty() && ch.bucket != "Live Events") {
                    val cNet = SmartChannelMapper.canonicalizeBroadcastNetwork(ch.network)
                    netTmp.getOrPut(cNet) { mutableListOf() }.add(ch)
                }
                if (ch.normBlob.isNotEmpty()) {
                    for (w in ch.normBlob.split(' ')) {
                        if (w.isNotEmpty()) {
                            wordTmp.getOrPut(w) { mutableListOf() }.add(ch)
                        }
                    }
                }
                if (SmartChannelMapper.isUkCaChannel(ch)) {
                    val hasEpg = epgBySourceAndTvgIdLower.containsKey(ch.sourceId to ch.tvgIdLower) ||
                        epgByTvgIdLower.containsKey(ch.tvgIdLower)
                    if (queryProgramsOnDemand || hasEpg) ukCaList.add(ch)
                }
                if (ch.canonicalKey.isNotEmpty()) {
                    canonTmp.getOrPut(ch.canonicalKey) { mutableListOf() }.add(ch)
                }
                if (ch.secondaryNetworkKey.isNotEmpty()) {
                    secNetTmp.getOrPut(ch.secondaryNetworkKey) { mutableListOf() }.add(ch)
                }
            }
            byCallSign = csTmp
            visibleByNetwork = netTmp
            channelsByWord = wordTmp
            ukCaEpgChannels = ukCaList
            candidatesByCanonKey = canonTmp
            candidatesBySecNetKey = secNetTmp
        }

        fun getPrograms(ch: ChannelEntity): List<EpgProgramEntity> {
            if (ch.tvgIdLower.isEmpty()) return emptyList()
            return epgBySourceAndTvgIdLower[ch.sourceId to ch.tvgIdLower]
                ?: epgByTvgIdLower[ch.tvgIdLower]
                ?: emptyList()
        }

        fun getFailoverPeers(ch: ChannelEntity, triedIds: Set<String>): List<ChannelEntity> {
            val pool = ArrayList<ChannelEntity>()
            candidatesByCanonKey[ch.canonicalKey]?.let { pool.addAll(it) }
            if (ch.secondaryNetworkKey.isNotEmpty()) {
                candidatesBySecNetKey[ch.secondaryNetworkKey]?.let { pool.addAll(it) }
            }
            return SmartChannelMapper.selectFailoverPeers(
                target = ch,
                candidates = pool,
                sourcesById = sourcesById,
                triedChannelIds = triedIds,
                limit = 4,
            )
        }
    }

    fun attachFeedsToGame(
        game: GameEventItem,
        index: CatalogIndex,
        nowMs: Long = System.currentTimeMillis(),
        loadPrograms: ((List<ChannelEntity>) -> Map<String, List<EpgProgramEntity>>)? = null,
    ): GameEventItem {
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
        val paddedTeamTokens = normTeamTokens.map { " $it " }

        fun teamNormToks(team: TeamCompetitor): List<String> =
            listOf(team.nickname, team.location, team.shortName, team.name)
                .filter { it.isNotBlank() }
                .map { SmartChannelMapper.normalizeSearchBlob(it) }
                .filter { it.length >= 3 }
                .distinct()

        fun teamSpecificPaddedToks(team: TeamCompetitor): List<String> {
            val locCf = team.location.trim().lowercase(Locale.US)
            val shortVal = team.shortName.trim()
            val vals = mutableListOf(team.name, team.nickname)
            if (shortVal.isNotEmpty() && shortVal.lowercase(Locale.US) != locCf) {
                vals.add(shortVal)
            }
            return vals
                .filter { it.isNotBlank() }
                .map { SmartChannelMapper.normalizeSearchBlob(it) }
                .filter { norm ->
                    norm.length >= 3 && (' ' in norm || norm !in AMBIGUOUS_SINGLE_WORD_NICKNAMES)
                }
                .distinct()
                .map { " $it " }
        }

        val homePadded = teamNormToks(home).map { " $it " }
        val awayPadded = teamNormToks(away).map { " $it " }
        val homeSpecific = teamSpecificPaddedToks(home)
        val awaySpecific = teamSpecificPaddedToks(away)
        val teamSpecificToks = (homeSpecific + awaySpecific).distinct()

        val singleEventNorm = if (away.name.isBlank()) SmartChannelMapper.normalizeSearchBlob(game.title) else ""
        val singleEventPadded = if (singleEventNorm.length >= 3) " $singleEventNorm " else ""

        val (homeDma, homeRsns, homePrio) = teamDmaCallSigns(home, league)
        val (awayDma, awayRsns, awayPrio) = teamDmaCallSigns(away, league)

        val localCallSignMeta = HashMap<String, Pair<String, Int>>()
        val allTeamCallSigns = HashMap<String, Int>()
        for ((csMap, prio) in listOf(homeDma to homePrio, awayDma to awayPrio)) {
            for ((net, signs) in csMap) {
                for (cs in signs) {
                    val csUp = cs.uppercase(Locale.US)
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
            val canon = SmartChannelMapper.canonicalizeBroadcastNetwork(net)
            index.visibleByNetwork[canon]?.forEach { candById[it.channelId] = it }
        }
        for (rk in rsnKeywords) {
            val rkWords = rk.split(' ').filter { it.isNotEmpty() }
            val smallest = rkWords.map { index.channelsByWord[it].orEmpty() }.minByOrNull { it.size }.orEmpty()
            for (ch in smallest) {
                if (ch.bucket != "Live Events") candById[ch.channelId] = ch
            }
        }
        if (normTeamTokens.isNotEmpty()) {
            for (nt in normTeamTokens) {
                val words = nt.split(' ').filter { it.isNotEmpty() }
                val smallest = words.map { index.channelsByWord[it].orEmpty() }.minByOrNull { it.size }.orEmpty()
                for (ch in smallest) {
                    if (ch.bucket == "Live Events" || ch.bucket == "Hidden UK/CA Sports" || ch.bucket == "Hidden US Team Feeds") {
                        candById[ch.channelId] = ch
                    }
                }
            }
        } else if (singleEventNorm.isNotEmpty()) {
            val sigWords = singleEventNorm.split(' ').filter { it.length >= 4 }.take(4)
            for (w in sigWords) {
                index.channelsByWord[w].orEmpty().forEach { ch ->
                    if (ch.bucket == "Live Events") candById[ch.channelId] = ch
                }
            }
        }
        for (ch in index.ukCaEpgChannels) {
            candById[ch.channelId] = ch
        }

        val programs = loadPrograms?.invoke(candById.values.toList())
        fun programsFor(ch: ChannelEntity): List<EpgProgramEntity> =
            if (programs == null) index.getPrograms(ch) else programs[ch.channelId].orEmpty()

        val epgMatchupPairs = Pair(homePadded - awayPadded.toSet(), awayPadded - homePadded.toSet())
        val eventTitle = singleEventPadded.takeIf { it.isNotEmpty() }
        val scoredCandidates = mutableListOf<ScoredFeed>()

        for (ch in candById.values) {
            val epgState = epgStatusForChannel(programsFor(ch), game.startTs, eventTitle, epgMatchupPairs)
            var confidence: String? = null
            var rankTier = 99
            var badge = ""
            var teamPrio = 1
            val csUp = ch.callSign.uppercase(Locale.US)

            // 1 & 2. Competing Team Home-DMA Station Check
            if (csUp.isNotEmpty() && csUp in allTeamCallSigns) {
                teamPrio = allTeamCallSigns[csUp] ?: 1
                if (epgState == "confirmed") {
                    confidence = "confirmed_xmltv"
                    rankTier = 1
                    badge = "Verified EPG"
                } else if (csUp in localCallSignMeta && epgState != "contradicted") {
                    val (listedNet, metaPrio) = localCallSignMeta.getValue(csUp)
                    teamPrio = metaPrio
                    if (ch.network.isEmpty() || ch.network == listedNet || listedNet in ch.normBlob) {
                        confidence = "inferred_home_dma"
                        rankTier = 2
                        badge = "Home Market (Inferred)"
                    }
                }
            }

            // RSN check
            if (confidence == null &&
                ch.visibility != "hidden_pool" &&
                ch.bucket != "Live Events" &&
                paddedRsnKeywords.isNotEmpty() &&
                paddedRsnKeywords.any { it in ch.paddedBlob }
            ) {
                if (epgState == "confirmed") {
                    confidence = "confirmed_xmltv"
                    rankTier = 1
                    badge = "Verified EPG"
                } else if (epgState != "contradicted") {
                    confidence = "inferred_home_dma"
                    rankTier = 2
                    badge = "Home Market (Inferred)"
                }
            }

            // 3. Confirmed National Network
            if (confidence == null &&
                ch.visibility != "hidden_pool" &&
                ch.bucket != "Live Events" &&
                ch.network.isNotEmpty()
            ) {
                val canonNet = SmartChannelMapper.canonicalizeBroadcastNetwork(ch.network)
                val mismatchedEspnVariant = canonNet == "ESPN" && OTHER_ESPN_FEED.containsMatchIn(ch.title)
                if (!mismatchedEspnVariant && canonNet in bcasts && (canonNet in NATIONAL_NETWORKS || ch.bucket in LOCAL_RECOGNIZED_BUCKETS)) {
                    if (epgState != "contradicted") {
                        confidence = "network_suggestion"
                        rankTier = 3
                        badge = "Network suggestion"
                    }
                }
            }

            // 4. Dynamic Live Events
            if (confidence == null && ch.bucket == "Live Events") {
                val bothTeams = homePadded.isNotEmpty() && awayPadded.isNotEmpty() &&
                    homePadded.any { it in ch.paddedBlob } &&
                    awayPadded.any { it in ch.paddedBlob }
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
            if (confidence == null && ch.bucket == "Hidden US Team Feeds" && teamSpecificToks.isNotEmpty()) {
                val feedLeague = teamFeedLeague(ch)
                val gameLeague = league.trim().lowercase(Locale.US)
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
            if (confidence == null && (ch.bucket == "Hidden UK/CA Sports" || SmartChannelMapper.isUkCaChannel(ch))) {
                val bothTeams = homePadded.isNotEmpty() && awayPadded.isNotEmpty() &&
                    homePadded.any { it in ch.paddedBlob } &&
                    awayPadded.any { it in ch.paddedBlob }
                if (epgState == "confirmed" || bothTeams || (
                        awayPadded.isEmpty() && paddedTeamTokens.size >= 2 &&
                            paddedTeamTokens.count { it in ch.paddedBlob } >= 2
                        )
                ) {
                    confidence = "unverified_regional"
                    rankTier = 6
                    badge = "UK/CA Sports Backup"
                }
            }

            if (epgState == "confirmed") {
                confidence = "confirmed_xmltv"
                rankTier = 1
                badge = "Verified EPG"
            } else if (confidence == "inferred_home_dma") {
                rankTier = 4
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

        scoredCandidates.sortWith(
            compareBy<ScoredFeed>(
                { it.hTier },
                { it.rankTier },
                { it.teamPrio },
                { it.srcPrio },
                { it.isStandby },
                { -it.channel.fpsTier },
                { -it.channel.heightPx },
                { it.failCnt },
                { it.channel.title.uppercase(Locale.US) },
            )
        )

        val feeds = mutableListOf<GameFeedOption>()
        val matchedChannels = mutableListOf<Pair<ChannelEntity, GameFeedOption>>()
        val seenIds = HashSet<String>()
        for (item in scoredCandidates) {
            if (!seenIds.add(item.channel.channelId)) continue
            feeds.add(item.feed)
            matchedChannels.add(item.channel to item.feed)
            if (feeds.size >= 18) break
        }

        if (feeds.size < 18 && matchedChannels.isNotEmpty()) {
            val seenAltKeys = matchedChannels.map { (c, _) -> c.canonicalKey to c.sourceId }.toHashSet()
            for ((baseCh, baseFeed) in matchedChannels.take(4)) {
                for (peer in index.getFailoverPeers(baseCh, seenIds)) {
                    seenIds.add(peer.channelId)
                    val pKey = peer.canonicalKey to peer.sourceId
                    if (pKey in seenAltKeys) continue
                    val peerEpg = epgStatusForChannel(if (loadPrograms != null && peer.channelId !in candById) loadPrograms(listOf(peer))[peer.channelId].orEmpty() else programsFor(peer), game.startTs, eventTitle, epgMatchupPairs)
                    if (peerEpg == "contradicted") continue
                    seenAltKeys.add(pKey)
                    val (hTier, _) = feedHealthStore.healthTier(peer.channelId, nowMs)
                    val (altConf, altLabel, altRank) = if (peerEpg == "confirmed") {
                        Triple("confirmed_xmltv", "Verified EPG • Alt", 1)
                    } else {
                        val c = if (baseFeed.carriageConfidence == "confirmed_xmltv") "inferred_home_dma" else baseFeed.carriageConfidence
                        val baseBadge = if (baseFeed.badge == "Verified EPG") "Alternate Feed" else baseFeed.badge
                        Triple(c, "$baseBadge • Alt", maxOf(baseFeed.rankTier, 2))
                    }
                    feeds.add(
                        GameFeedOption(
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
                        )
                    )
                    if (feeds.size >= 18) break
                }
                if (feeds.size >= 18) break
            }
        }

        // Link Catch-Up or Sports Replay VOD for completed games
        var catchupChanId: String? = null
        var catchupProg: EpgProgramEntity? = null
        var matchedReplay: SportsReplayEntity? = null
        if (game.isCompleted && game.startTs > 0L) {
            for ((ch, _) in matchedChannels) {
                if (!ch.hasCatchup) continue
                val winStart = game.startTs - 1800L
                val winEnd = game.startTs + 14_400L
                val progs = programsFor(ch).filter { it.endEpochSec > winStart && it.startEpochSec < winEnd }
                val hit = progs.firstOrNull { prog ->
                    val pad = " ${prog.normBlob} "
                    matchesEvent(pad, eventTitle, epgMatchupPairs)
                }
                if (hit != null) {
                    catchupChanId = ch.channelId
                    catchupProg = hit
                    break
                }
            }
            if (index.replays.isNotEmpty()) {
                matchedReplay = findMatchingSportsReplay(game, index.replays, homePadded, awayPadded, teamSpecificToks)
            }
        }

        return game.copy(
            feeds = feeds,
            primaryChannelId = feeds.firstOrNull()?.channelId,
            catchupChannelId = catchupChanId,
            catchupProgram = catchupProg,
            matchedReplay = matchedReplay,
        )
    }

    private fun findMatchingSportsReplay(
        game: GameEventItem,
        replays: List<SportsReplayEntity>,
        homePadded: List<String>,
        awayPadded: List<String>,
        teamSpecificToks: List<String>,
    ): SportsReplayEntity? {
        val dateRegexes = if (game.startTs > 0L) {
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getDefault(), Locale.US).apply {
                timeInMillis = game.startTs * 1000L
            }
            val yr = cal.get(java.util.Calendar.YEAR)
            val mo = cal.get(java.util.Calendar.MONTH) + 1
            val dy = cal.get(java.util.Calendar.DAY_OF_MONTH)
            val iso = String.format(Locale.US, "%04d-%02d-%02d", yr, mo, dy)
            val monthShort = java.text.SimpleDateFormat("MMM", Locale.US).apply {
                timeZone = java.util.TimeZone.getDefault()
            }.format(java.util.Date(game.startTs * 1000L)).lowercase(Locale.US)
            listOf(
                Regex("""(?<!\d)${Regex.escape(iso)}(?!\d)"""),
                Regex("""(?<!\d)0?$mo[/\-.]0?$dy(?!\d)"""),
                Regex("""(?<![a-z])${Regex.escape(monthShort)}\s+0?$dy(?!\d)"""),
            )
        } else {
            emptyList()
        }

        val candidates = ArrayList<Pair<Long, SportsReplayEntity>>()
        for (rep in replays) {
            if (game.startTs > 0L && rep.addedEpochSec > 0L) {
                val delta = kotlin.math.abs(rep.addedEpochSec - game.startTs)
                if (delta > 6L * 86_400L) continue
            }
            val padded = " ${rep.normBlob} "
            val teamMatch = if (homePadded.isNotEmpty() && awayPadded.isNotEmpty()) {
                homePadded.any { it in padded } && awayPadded.any { it in padded }
            } else if (teamSpecificToks.isNotEmpty()) {
                teamSpecificToks.any { it in padded }
            } else {
                false
            }
            if (!teamMatch) continue

            val titleLow = rep.title.lowercase(Locale.US)
            val dateHit = dateRegexes.any { it.containsMatchIn(titleLow) }
            val timeScore = if (game.startTs > 0L && rep.addedEpochSec > 0L) {
                kotlin.math.abs(rep.addedEpochSec - game.startTs)
            } else {
                Long.MAX_VALUE / 4L
            }
            val rankScore = (if (dateHit) 0L else 1_000_000_000L) + timeScore
            candidates.add(rankScore to rep)
        }
        return candidates.minByOrNull { it.first }?.second
    }

    private fun teamDmaCallSigns(
        team: TeamCompetitor,
        league: String,
    ): Triple<Map<String, List<String>>, List<String>, Int> {
        for (mt in myTeams) {
            for (lg in mt.leagues) {
                if (lg.leagueKey == league && lg.espnId == team.espnId) {
                    return Triple(mt.homeDmaCallSigns, mt.rsnKeywords, 0)
                }
            }
        }
        val locUp = team.location.uppercase(Locale.US).trim()
        val dmaKey = effectiveCityToDmaKey[locUp]
        if (dmaKey != null) {
            dmaDirectory[dmaKey]?.let { return Triple(it, emptyList(), 1) }
        }
        return Triple(emptyMap(), emptyList(), 1)
    }

    private fun matchesEvent(text: String, eventTitle: String?, teams: Pair<List<String>, List<String>>): Boolean =
        (eventTitle != null && eventTitle in text) ||
            (teams.first.any { it in text } && teams.second.any { it in text })

    private fun epgStatusForChannel(
        progs: List<EpgProgramEntity>,
        gameStartTs: Long,
        eventTitle: String?,
        matchupPairs: Pair<List<String>, List<String>>,
    ): String {
        if (gameStartTs <= 0L || progs.isEmpty()) return "blank"
        val winStart = gameStartTs - 1800L
        val winEnd = gameStartTs + 12_600L
        val overlapping = progs.filter { it.endEpochSec > winStart && it.startEpochSec < winEnd }
        if (overlapping.isEmpty()) return "blank"

        if (overlapping.any { matchesEvent(" ${it.normBlob} ", eventTitle, matchupPairs) }) return "confirmed"
        val startWinStart = gameStartTs - 600L
        val startWinEnd = gameStartTs + 2400L
        for (p in overlapping) {
            if (p.endEpochSec > startWinStart && p.startEpochSec < startWinEnd && p.isSpecificMatchup) {
                val tUp = p.title.uppercase(Locale.US)
                if (GENERIC_EPG_EXCLUSIONS.none { it in tUp }) {
                    return "contradicted"
                }
            }
        }
        return "blank"
    }

    private fun teamFeedLeague(ch: ChannelEntity): String? {
        for (raw in listOf(ch.rawGroup, ch.title)) {
            val m = TEAM_FEED_LEAGUE_RE.find(raw)
            if (m != null) return m.groupValues[1].lowercase(Locale.US)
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
        private val LOCAL_RECOGNIZED_BUCKETS = setOf("Local TV", "Regional TV", "US Local TV")
        private val TEAM_FEED_LEAGUE_RE = Regex("""\b(NFL|NBA|NHL|MLB)\b""", RegexOption.IGNORE_CASE)
        private val GENERIC_EPG_EXCLUSIONS = listOf("NFL FOOTBALL", "COLLEGE FOOTBALL", "SPORTSCENTER", "TO BE ANNOUNCED", "TBA")
        private val AMBIGUOUS_SINGLE_WORD_NICKNAMES = setOf(
            "heat", "magic", "jazz", "nets", "reds", "rays", "blues", "stars", "wild",
            "fire", "crew", "union", "united", "city", "real", "inter", "suns", "bills",
            "jets", "rams", "wave", "pride", "spirit", "current", "racing", "rush", "storm",
        )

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
            "MIAMI" to "MIAMI", "FORT LAUDERDALE" to "MIAMI", "SOUTH FLORIDA" to "MIAMI", "FLORIDA" to "MIAMI",
            "TAMPA" to "TAMPA", "TAMPA BAY" to "TAMPA", "ST PETERSBURG" to "TAMPA",
            "ORLANDO" to "ORLANDO",
            "JACKSONVILLE" to "JACKSONVILLE",
            "CHARLOTTE" to "CHARLOTTE", "CAROLINA" to "CHARLOTTE",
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
            "GREEN BAY" to "GREEN_BAY", "WISCONSIN" to "GREEN_BAY",
            "OMAHA" to "OMAHA", "LINCOLN" to "OMAHA", "NEBRASKA" to "OMAHA",
            "DALLAS" to "DALLAS", "FORT WORTH" to "DALLAS", "DFW" to "DALLAS", "ARLINGTON" to "DALLAS", "TEXAS" to "DALLAS",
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

        fun normalizeBroadcastToken(raw: String): String {
            val up = raw.uppercase(Locale.US).trim()
            if (up.isEmpty()) return ""
            return when {
                up in setOf("SECN+", "SEC NETWORK+", "SEC+") -> "SEC+"
                up in setOf("SECN", "SEC NETWORK") -> "SEC NETWORK"
                up in setOf("ACCN", "ACC NETWORK") -> "ACC NETWORK"
                up in setOf("BTN+", "BIG TEN+") -> SmartChannelMapper.canonicalizeBroadcastNetwork("BTN+")
                up in setOf("BTN", "BIG TEN", "BIG TEN NETWORK") -> SmartChannelMapper.canonicalizeBroadcastNetwork("BTN")
                Regex("""(?<![A-Z0-9])CNBC(?![A-Z0-9])""").containsMatchIn(up) -> "CNBC"
                Regex("""(?<![A-Z0-9])MSNBC(?![A-Z0-9])""").containsMatchIn(up) -> "MSNBC"
                "NBC SPORTS" in up || Regex("""(?<![A-Z0-9])NBCSN(?![A-Z0-9])""").containsMatchIn(up) -> "NBC SPORTS"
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
                    for (tok in listOf(
                        "ESPN+", "ESPN2", "ESPNU", "ESPNEWS", "ESPN", "FS1", "FS2",
                        "NFL NETWORK", "NFL REDZONE", "NBA TV", "MLB NETWORK", "NHL NETWORK",
                        "TNT", "TBS", "TRUTV", "USA NETWORK", "GOLF CHANNEL",
                        "ABC", "CBS", "FOX", "NBC", "CW",
                    )) {
                        if (Regex("""(?<![A-Z0-9+])${Regex.escape(tok)}(?![A-Z0-9+])""").containsMatchIn(up)) {
                            return tok
                        }
                    }
                    up
                }
            }
        }
    }
}
