package com.dialbird.app.player

import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.deviceConnectionBudget
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.ProviderQuota

object MultiViewBudgetPolicy {
    /** Maps each saved source to a representative source ID, without retaining credentials in UI state. */
    fun groupAccounts(sources: List<PlaylistSourceEntity>, secretsFor: (String) -> SourceSecrets): Map<String, String> {
        val groups = mutableListOf<Pair<MutableSet<String>, MutableList<String>>>()
        for (source in sources) {
            val secrets = secretsFor(source.id)
            val aliases = mutableSetOf<String>()
            secrets.sharedConnectionAccount.trim().lowercase().takeIf { it.isNotEmpty() }?.let {
                aliases += "shared|$it"
            }
            if (source.sourceType == "STALKER" && secrets.portalMac.isNotBlank()) {
                val host = secrets.portalUrl.trim().toParsedHttpUrlOrNull()
                if (host != null) {
                    val normHost = host.host.trim().lowercase()
                    val normMac = secrets.portalMac.trim().uppercase()
                    aliases += "portal|$normHost|${host.port}|$normMac"
                }
            }
            if (secrets.dispatcharrUrl.isNotBlank()) {
                val url = secrets.dispatcharrUrl.trim().toParsedHttpUrlOrNull()
                if (url != null) {
                    val user = secrets.xtreamUsername.trim()
                        .takeIf { it.isNotEmpty() && secrets.xtreamPassword.isNotEmpty() }
                        ?.lowercase()
                        ?: "anon"
                    aliases += "dispatcharr|${url.host.trim().lowercase()}|${url.port}|$user"
                }
            }
            val endpoints = listOf(
                secrets.xtreamBaseUrl,
                secrets.xtreamBackupBaseUrl,
                secrets.playlistUrl,
            ) + secrets.xtreamFallbackBaseUrls
            for (raw in endpoints) {
                val url = raw.trim().toParsedHttpUrlOrNull() ?: continue
                val normHost = url.host.trim().lowercase()
                val user = secrets.xtreamUsername.trim()
                    .ifBlank { (url.queryParameter("username") ?: url.username).trim() }
                    .lowercase()
                if (user.isNotEmpty()) aliases += "account|$normHost|${url.port}|$user"
                else aliases += "playlist|${url.newBuilder().fragment(null).build()}"
            }
            val members = mutableListOf(source.id)
            val overlaps = groups.filter { (keys, _) -> keys.any { it in aliases } }
            for ((keys, ids) in overlaps) {
                aliases.addAll(keys)
                members.addAll(ids)
            }
            groups.removeAll(overlaps.toSet())
            groups += aliases to members
        }
        return buildMap {
            for ((_, members) in groups) {
                val representative = members.min()
                for (id in members) put(id, representative)
            }
        }
    }

    fun fitSelectionToLayout(
        channels: List<ChannelEntity>,
        audibleIndex: Int,
        capacity: Int,
    ): List<ChannelEntity> {
        if (capacity <= 0) return emptyList()
        if (channels.size <= capacity || audibleIndex !in capacity until channels.size) return channels.take(capacity)
        return channels.take(capacity - 1) + channels[audibleIndex]
    }

    fun computeBudget(
        enabledSources: List<PlaylistSourceEntity>,
        deviceDecoderCap: Int,
        accountBySource: Map<String, String> = emptyMap(),
        eligibleChannels: List<ChannelEntity>? = null,
        maxDistinctVisibleChannels: Int? = null,
    ): MultiViewBudget {
        val safeDecoderCap = deviceDecoderCap.coerceIn(1, 4)
        val limit = ProviderQuota.DEVICE_LIMIT
        val eligibleCounts = eligibleChannels?.groupingBy { accountBySource[it.sourceId] ?: it.sourceId }?.eachCount()
        val rawConnSum = enabledSources.groupBy { accountBySource[it.id] ?: it.id }.entries.sumOf { (account, aliases) ->
            val accountCap = aliases.minOf { it.deviceConnectionBudget }
            if (eligibleCounts == null) accountCap else minOf(accountCap, eligibleCounts[account] ?: 0)
        }
        val connSum = rawConnSum
            .let { sum -> if (maxDistinctVisibleChannels != null) minOf(sum, maxDistinctVisibleChannels.coerceAtLeast(0)) else sum }
            .coerceAtMost(limit)
        val maxTiles = minOf(connSum, safeDecoderCap)
        val supported = maxTiles >= 2
        val layouts = when {
            maxTiles >= 3 -> listOf("2-split", "2x2", "1+3")
            maxTiles == 2 -> listOf("2-split")
            else -> emptyList()
        }
        return MultiViewBudget(
            sourceConnectionSum = connSum,
            deviceDecoderCap = safeDecoderCap,
            maxConcurrentTiles = maxTiles,
            isMultiViewSupported = supported,
            allowedLayouts = layouts,
            accountBySource = accountBySource,
        )
    }

    fun assignChannelsRespectingSourceLimits(
        requestedChannels: List<ChannelEntity>,
        allEnabledChannels: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        maxTiles: Int,
        accountBySource: Map<String, String> = emptyMap(),
        reservedByAccount: Map<String, Int> = emptyMap(),
        peerAllowed: (ChannelEntity) -> Boolean = { true },
    ): List<ChannelEntity> {
        if (requestedChannels.isEmpty() || maxTiles <= 0) return emptyList()
        fun account(sourceId: String): String = accountBySource[sourceId] ?: sourceId
        val deviceLimit = ProviderQuota.DEVICE_LIMIT
        val limits = sourcesById.values.groupBy { account(it.id) }
            .mapValues { (_, group) -> group.minOf { it.deviceConnectionBudget } }
        val used = HashMap<String, Int>()
        var totalUsed = 0
        for ((acct, count) in reservedByAccount) {
            val safe = count.coerceAtLeast(0)
            if (safe > 0) {
                // Normalize reserved account keys through `account()` so source-ID reservations map to shared accounts (P1-40).
                val key = account(acct)
                used[key] = (used[key] ?: 0) + safe
                totalUsed += safe
            }
        }
        fun hasRoom(sourceId: String): Boolean = sourceId in sourcesById &&
            totalUsed < deviceLimit &&
            (used[account(sourceId)] ?: 0) < (limits[account(sourceId)] ?: 0)
        fun reserve(sourceId: String) {
            val key = account(sourceId)
            used[key] = (used[key] ?: 0) + 1
            totalUsed++
        }
        val assigned = ArrayList<ChannelEntity>(maxTiles)
        val usedChannelIds = HashSet<String>()
        val usedFeeds = ArrayList<ChannelEntity>(maxTiles)
        fun usedFeed(channel: ChannelEntity) = channel.canonicalKey.isNotEmpty() && usedFeeds.any {
            it.canonicalKey == channel.canonicalKey && SmartChannelMapper.networksCompatibleForSameCallSign(channel, it)
        }

        for (req in requestedChannels) {
            if (assigned.size >= maxTiles) break
            // Never fall through to peer fallback for duplicate requested channelIds or already-assigned broadcasts (P1-40).
            if (req.channelId in usedChannelIds) continue
            if (usedFeed(req)) continue

            if (hasRoom(req.sourceId) && usedChannelIds.add(req.channelId)) {
                usedFeeds.add(req)
                assigned.add(req)
                reserve(req.sourceId)
                continue
            }
            // Consult the fallback policy only for matching peers. In the common case
            // the requested feeds fit and we never scan the rest of the playlist.
            if (totalUsed >= deviceLimit) break
            if (req.canonicalKey.isEmpty() && req.secondaryNetworkKey.isEmpty()) continue
            val reqPlus = SmartChannelMapper.plusMarkers(SmartChannelMapper.normalizeCopyFallbackKey(req.title))
            val peer = allEnabledChannels.firstOrNull { cand ->
                val exactMatch = req.canonicalKey.isNotEmpty() && cand.canonicalKey == req.canonicalKey
                val netMatch = !exactMatch &&
                    req.secondaryNetworkKey.isNotEmpty() &&
                    cand.secondaryNetworkKey == req.secondaryNetworkKey &&
                    SmartChannelMapper.plusMarkers(SmartChannelMapper.normalizeCopyFallbackKey(cand.title)) == reqPlus
                (exactMatch || netMatch) &&
                    SmartChannelMapper.networksCompatibleForSameCallSign(req, cand) &&
                    cand.channelId !in usedChannelIds &&
                    !usedFeed(cand) &&
                    hasRoom(cand.sourceId) && peerAllowed(cand)
            }
            if (peer != null && usedChannelIds.add(peer.channelId)) {
                usedFeeds.add(peer)
                usedFeeds.add(req)
                assigned.add(peer)
                reserve(peer.sourceId)
            }
        }
        return assigned
    }

    private val sports = Regex("""\b(?:sports?|sportsnet|eurosport\d*|espn\w*|bein|fs[12]|nfl|nba|wnba|nhl|mlb|mls|ufc|mma|pga|golf|tennis|cricket|football|soccer|rugby|boxing|racing|nascar|formula\s*(?:one|1)|motogp|f1|olympics?)\b""", RegexOption.IGNORE_CASE)

    fun isEligibleSports(channel: ChannelEntity): Boolean {
        val metadata = SmartChannelMapper.normalizeProviderText(
            "${channel.title} ${channel.rawGroup} ${channel.bucket} ${channel.network} ${channel.tvgName} ${channel.tvgId}",
        ).replace('_', ' ')
        // Reuse ParentalGate.isAdultCategory (P3-2) so adult/NC-17/NSFW/TV-MA detection stays unified.
        return !ParentalGate.isAdultCategory(metadata) && sports.containsMatchIn(metadata)
    }

    fun computeEligibleSportsIds(channels: List<ChannelEntity>): Set<String> {
        if (channels.isEmpty()) return emptySet()
        val seen = HashSet<String>(channels.size)
        val eligible = HashSet<String>()
        for (ch in channels) {
            if (seen.add(ch.channelId) && isEligibleSports(ch)) {
                eligible.add(ch.channelId)
            }
        }
        return eligible
    }

    fun pickAutoFillSportsChannels(
        channels: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        maxTiles: Int,
        unhealthyIds: Set<String> = emptySet(),
        accountBySource: Map<String, String> = emptyMap(),
        peerPool: List<ChannelEntity> = emptyList(),
        reservedByAccount: Map<String, Int> = emptyMap(),
        precomputedSportsIds: Set<String>? = null,
    ): List<ChannelEntity> {
        val preferredOrder = listOf("US Sports", "Live Events", "Regional TV", "Local TV", "US Local TV")
        val localSportsMemo = if (precomputedSportsIds == null) HashMap<String, Boolean>() else null
        fun isSports(ch: ChannelEntity): Boolean {
            if (precomputedSportsIds != null) return ch.channelId in precomputedSportsIds
            return localSportsMemo!!.getOrPut(ch.channelId) { isEligibleSports(ch) }
        }
        val eligibleVisible = channels
            .filter {
                it.visibility == "visible" &&
                    it.sourceId in sourcesById &&
                    it.channelId !in unhealthyIds &&
                    isSports(it)
            }
        val eligiblePeers = (eligibleVisible + peerPool.filter {
            (it.visibility == "visible" || it.visibility == "standby") &&
                it.channelId !in unhealthyIds &&
                it.sourceId in sourcesById &&
                isSports(it)
        }).distinctBy { it.channelId }
        val hdPeerComparator = compareBy<ChannelEntity>(
            { if (it.heightPx in 1..1080) 0 else 1 },
            { -it.fpsTier },
            { -it.heightPx.coerceAtMost(1080) },
            { it.channelNumber ?: Int.MAX_VALUE },
            { it.title },
        )
        val allPeersOrdered = eligiblePeers.sortedWith(hdPeerComparator)
        val hdByCanonical = HashMap<String, MutableList<ChannelEntity>>()
        for (peer in allPeersOrdered) {
            if (peer.canonicalKey.isNotEmpty() && peer.heightPx in 1..1080) {
                hdByCanonical.getOrPut(peer.canonicalKey) { mutableListOf() }.add(peer)
            }
        }

        val rankedBase = eligibleVisible
            .sortedWith(
                compareBy<ChannelEntity>(
                    { preferredOrder.indexOf(it.bucket).let { idx -> if (idx >= 0) idx else preferredOrder.size } },
                    { if (it.heightPx > 1080) 1 else 0 },
                    { -it.fpsTier },
                    { -it.heightPx.coerceAtMost(1080) },
                    { it.channelNumber ?: Int.MAX_VALUE },
                    { it.title },
                ),
            )
        val seenFeeds = HashMap<String, MutableList<ChannelEntity>>()
        val pool = ArrayList<ChannelEntity>(rankedBase.size)
        for (ch in rankedBase) {
            if (ch.canonicalKey.isNotEmpty()) {
                val sameKey = seenFeeds.getOrPut(ch.canonicalKey) { mutableListOf() }
                if (sameKey.any { SmartChannelMapper.networksCompatibleForSameCallSign(ch, it) }) continue
                sameKey.add(ch)
            }
            val preferred = if (ch.heightPx > 1080 && ch.canonicalKey.isNotEmpty()) {
                hdByCanonical[ch.canonicalKey]?.firstOrNull {
                    SmartChannelMapper.networksCompatibleForSameCallSign(ch, it)
                } ?: ch
            } else {
                ch
            }
            pool.add(preferred)
        }
        return assignChannelsRespectingSourceLimits(
            requestedChannels = pool,
            allEnabledChannels = allPeersOrdered,
            sourcesById = sourcesById,
            maxTiles = maxTiles,
            accountBySource = accountBySource,
            reservedByAccount = reservedByAccount,
        )
    }

    fun computeHardwareDecoderCap(
        hwAvcInstances: Int,
        hwHevcInstances: Int,
        hwAv1Instances: Int,
    ): Int {
        val coreInstances = listOf(hwAvcInstances, hwHevcInstances).filter { it > 0 }.minOrNull() ?: 0
        if (coreInstances == 0) return hwAv1Instances.coerceAtLeast(0)
        return coreInstances
    }

    private val HERO_PRIMARY_LAYOUTS = setOf(
        "1+3",
        "2-SPLIT",
        "1+1",
        "TWO_SIDE_BY_SIDE",
        "PIP",
        "PICTURE_IN_PICTURE",
    )

    fun computeTileVideoCap(
        layout: String,
        tileIndex: Int,
        focusedTileIndex: Int,
        tileCount: Int,
        memoryTier: DeviceMemoryTier,
        smartScalingEnabled: Boolean = true,
    ): MultiViewTileVideoCap {
        // P1-40: Leave video uncapped (allowing 4K/60+) when smart scaling is disabled or single tile is active.
        if (!smartScalingEnabled || tileCount <= 1) {
            return MultiViewTileVideoCap(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE)
        }
        val isFocused = tileIndex == focusedTileIndex
        val normLayout = layout.trim().uppercase()
        // For 1+3, 2-split/1+1, and PiP, the controller supplies the large picture's actual player slot.
        val isHeroPrimary = isFocused && normLayout in HERO_PRIMARY_LAYOUTS
        return when {
            isHeroPrimary -> {
                if (memoryTier == DeviceMemoryTier.LOW && tileCount >= 3) {
                    MultiViewTileVideoCap(1280, 720, 60, 8_000_000)
                } else {
                    MultiViewTileVideoCap(1920, 1080, 60, Int.MAX_VALUE)
                }
            }
            isFocused -> {
                when (memoryTier) {
                    DeviceMemoryTier.HIGH -> MultiViewTileVideoCap(1920, 1080, 60, Int.MAX_VALUE)
                    DeviceMemoryTier.STANDARD, DeviceMemoryTier.LOW -> MultiViewTileVideoCap(1280, 720, 60, 8_000_000)
                }
            }
            else -> {
                when (memoryTier) {
                    DeviceMemoryTier.LOW -> MultiViewTileVideoCap(960, 540, 30, 2_500_000)
                    DeviceMemoryTier.STANDARD, DeviceMemoryTier.HIGH -> MultiViewTileVideoCap(1280, 720, 30, 4_500_000)
                }
            }
        }
    }
}
