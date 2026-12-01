package com.dialbird.app.player

import android.app.ActivityManager
import android.content.Context
import android.media.MediaFormat
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class MultiViewTileVideoCap(
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFrameRate: Int,
    val maxBitrateBps: Int,
)

data class MultiViewBudget(
    val sourceConnectionSum: Int,
    val deviceDecoderCap: Int,
    val maxConcurrentTiles: Int,
    val isMultiViewSupported: Boolean,
    val allowedLayouts: List<String>,
    val accountBySource: Map<String, String> = emptyMap(),
) {
    fun maxTilesForLayout(layout: String): Int =
        minOf(maxConcurrentTiles, if (layout == "2-split") 2 else 4)
}

object MultiViewBudgetPolicy {
    /** Maps each saved source to a representative source ID, without retaining credentials in UI state. */
    fun groupAccounts(sources: List<PlaylistSourceEntity>, secretsFor: (String) -> SourceSecrets): Map<String, String> {
        val groups = mutableListOf<Pair<MutableSet<String>, MutableList<String>>>()
        for (source in sources) {
            val secrets = secretsFor(source.id)
            val aliases = mutableSetOf<String>()
            secrets.sharedConnectionAccount.trim().lowercase(java.util.Locale.ROOT).takeIf { it.isNotEmpty() }?.let {
                aliases += "shared|$it"
            }
            if (source.sourceType == "STALKER" && secrets.portalMac.isNotBlank()) {
                val host = secrets.portalUrl.toHttpUrlOrNull()
                if (host != null) aliases += "portal|${host.host}|${host.port}|${secrets.portalMac.uppercase()}"
            }
            // Two Dialbird sources on one Dispatcharr server (and XC user) share that server's budget.
            if (secrets.dispatcharrUrl.isNotBlank()) {
                val url = secrets.dispatcharrUrl.trim().toHttpUrlOrNull()
                if (url != null) {
                    val user = secrets.xtreamUsername.trim().takeIf { it.isNotEmpty() && secrets.xtreamPassword.isNotEmpty() } ?: "anon"
                    aliases += "dispatcharr|${url.host.lowercase(java.util.Locale.ROOT)}|${url.port}|$user"
                }
            }
            for (raw in listOf(secrets.xtreamBaseUrl, secrets.xtreamBackupBaseUrl, secrets.playlistUrl)) {
                val url = raw.toHttpUrlOrNull() ?: continue
                val user = secrets.xtreamUsername.ifBlank { url.queryParameter("username") ?: url.username }
                if (user.isNotEmpty()) aliases += "account|${url.host}|${url.port}|$user"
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
        val limit = com.dialbird.app.recording.ProviderQuota.DEVICE_LIMIT
        val eligibleCounts = eligibleChannels?.groupingBy { accountBySource[it.sourceId] ?: it.sourceId }?.eachCount()
        val rawConnSum = enabledSources.groupBy { accountBySource[it.id] ?: it.id }.entries.sumOf { (account, aliases) ->
            val accountCap = aliases.minOf { it.maxConnections.coerceIn(1, limit) }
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

    /**
     * Resolves concrete ChannelEntity slots for Multi-View tiles without exceeding any
     * source's `maxConnections` budget by swapping duplicate-source tiles to equivalent peers
     * on another source when available.
     */
    fun assignChannelsRespectingSourceLimits(
        requestedChannels: List<ChannelEntity>,
        allEnabledChannels: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        maxTiles: Int,
        accountBySource: Map<String, String> = emptyMap(),
        reservedByAccount: Map<String, Int> = emptyMap(),
    ): List<ChannelEntity> {
        if (requestedChannels.isEmpty() || maxTiles <= 0) return emptyList()
        fun account(sourceId: String): String = accountBySource[sourceId] ?: sourceId
        val deviceLimit = com.dialbird.app.recording.ProviderQuota.DEVICE_LIMIT
        val limits = sourcesById.values.groupBy { account(it.id) }
            .mapValues { (_, group) -> group.minOf { it.maxConnections.coerceIn(1, deviceLimit) } }
        val used = HashMap<String, Int>()
        var totalUsed = 0
        for ((acct, count) in reservedByAccount) {
            val safe = count.coerceAtLeast(0)
            if (safe > 0) {
                used[acct] = (used[acct] ?: 0) + safe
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

        for (req in requestedChannels) {
            if (assigned.size >= maxTiles) break
            if (hasRoom(req.sourceId) && usedChannelIds.add(req.channelId)) {
                assigned.add(req)
                reserve(req.sourceId)
                continue
            }
            // Source slot full or source disabled/unknown: look for a canonical or network peer on an active source with spare slots
            val peer = allEnabledChannels.firstOrNull { cand ->
                cand.channelId !in usedChannelIds &&
                    hasRoom(cand.sourceId) &&
                    ((req.canonicalKey.isNotEmpty() && cand.canonicalKey == req.canonicalKey) ||
                        (req.secondaryNetworkKey.isNotEmpty() && cand.secondaryNetworkKey == req.secondaryNetworkKey))
            }
            if (peer != null && usedChannelIds.add(peer.channelId)) {
                assigned.add(peer)
                reserve(peer.sourceId)
            }
        }
        return assigned
    }

    private val sports = Regex("""\b(?:sports?|sportsnet|eurosport\d*|espn\w*|bein|fs[12]|nfl|nba|wnba|nhl|mlb|mls|ufc|mma|pga|golf|tennis|cricket|football|soccer|rugby|boxing|racing|nascar|formula\s*(?:one|1)|motogp|f1|olympics?)\b""", RegexOption.IGNORE_CASE)
    private val mature = Regex("""\b(?:adults?|xxx\w*|porn\w*|eroti\w*|playboy|hustler|penthouse|brazzers|sex\w*|after[\s-]*dark)\b|(?:^|\D)18\s*\+""", RegexOption.IGNORE_CASE)

    fun isEligibleSports(channel: ChannelEntity): Boolean {
        val metadata = com.dialbird.app.data.mapping.SmartChannelMapper.normalizeProviderText(
            "${channel.title} ${channel.rawGroup} ${channel.bucket} ${channel.network} ${channel.tvgName} ${channel.tvgId}"
        ).replace('_', ' ')
        return !mature.containsMatchIn(metadata) && sports.containsMatchIn(metadata)
    }

    fun pickAutoFillSportsChannels(
        channels: List<ChannelEntity>,
        sourcesById: Map<String, PlaylistSourceEntity>,
        maxTiles: Int,
        unhealthyIds: Set<String> = emptySet(),
        accountBySource: Map<String, String> = emptyMap(),
        peerPool: List<ChannelEntity> = emptyList(),
    ): List<ChannelEntity> {
        val preferredOrder = listOf("US Sports", "Live Events", "Regional TV", "Local TV", "US Local TV")
        val eligibleVisible = channels
            .filter { it.visibility == "visible" && it.channelId !in unhealthyIds && isEligibleSports(it) }
        val eligiblePeers = (eligibleVisible + peerPool.filter {
            it.channelId !in unhealthyIds && it.sourceId in sourcesById && isEligibleSports(it)
        }).distinctBy { it.channelId }
        val hdPeerComparator = compareBy<ChannelEntity>(
            { if (it.heightPx in 1..1080) 0 else 1 },
            { -it.fpsTier },
            { -it.heightPx.coerceAtMost(1080) },
            { it.channelNumber ?: Int.MAX_VALUE },
            { it.title },
        )
        val hdPeersByCanonical = eligiblePeers
            .filter { it.canonicalKey.isNotEmpty() && it.heightPx in 1..1080 }
            .groupBy { it.canonicalKey }
            .mapValues { (_, list) -> list.sortedWith(hdPeerComparator) }

        val rankedBase = eligibleVisible
            .sortedWith(
                compareBy<ChannelEntity>(
                    { preferredOrder.indexOf(it.bucket).let { idx -> if (idx >= 0) idx else preferredOrder.size } },
                    { if (it.heightPx > 1080) 1 else 0 },
                    { -it.fpsTier },
                    { -it.heightPx.coerceAtMost(1080) },
                    { it.channelNumber ?: Int.MAX_VALUE },
                    { it.title },
                )
            )
        val seenCanonicalKeys = HashSet<String>()
        val pool = ArrayList<ChannelEntity>(rankedBase.size)
        for (ch in rankedBase) {
            if (ch.canonicalKey.isNotEmpty() && !seenCanonicalKeys.add(ch.canonicalKey)) continue
            val preferred = if (ch.heightPx > 1080 && ch.canonicalKey.isNotEmpty()) {
                hdPeersByCanonical[ch.canonicalKey]?.firstOrNull() ?: ch
            } else {
                ch
            }
            pool.add(preferred)
        }
        val allPeersOrdered = eligiblePeers.sortedWith(hdPeerComparator)
        return assignChannelsRespectingSourceLimits(
            requestedChannels = pool,
            allEnabledChannels = allPeersOrdered,
            sourcesById = sourcesById,
            maxTiles = maxTiles,
            accountBySource = accountBySource,
        )
    }

    internal fun computeHardwareDecoderCap(
        hwAvcInstances: Int,
        hwHevcInstances: Int,
        hwAv1Instances: Int,
    ): Int {
        val coreInstances = listOf(hwAvcInstances, hwHevcInstances).filter { it > 0 }.minOrNull() ?: 0
        if (coreInstances == 0) return hwAv1Instances.coerceAtLeast(0)
        // Live IPTV streams are overwhelmingly H.264/HEVC; do not let a weak/experimental AV1 decoder
        // instance count artificially cap 4-tile AVC/HEVC Multi-View on capable devices.
        return coreInstances
    }

    @Volatile
    private var cachedDecoderCap: Int? = null

    private fun probeHardwareDecoderInstances(
        codecs: Array<android.media.MediaCodecInfo>,
        mimeType: String,
    ): Int = runCatching {
        codecs
            .filter { info ->
                !info.isEncoder &&
                    info.isHardwareAccelerated &&
                    info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
            }
            .maxOfOrNull { info ->
                runCatching {
                    info.getCapabilitiesForType(mimeType).maxSupportedInstances
                }.getOrDefault(0)
            } ?: 0
    }.getOrDefault(0)

    /**
     * Probes device hardware video decoder instance count (AVC, HEVC, AV1) + system memory to pick a
     * safe default Multi-View decoder cap (`1..4`) tailored to low-RAM boxes vs flagship shields/phones.
     */
    fun probeRecommendedDecoderCap(context: Context): Int {
        cachedDecoderCap?.let { return it }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true
        val memInfo = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val totalGiB = memInfo.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val computed = if (isLowRam || (memInfo.totalMem > 0L && totalGiB < 1.8)) {
            1
        } else {
            val codecs = DeviceMediaCapabilities.getCodecInfos()
            val hwAvcInstances = probeHardwareDecoderInstances(codecs, MediaFormat.MIMETYPE_VIDEO_AVC)
            val hwHevcInstances = probeHardwareDecoderInstances(codecs, MediaFormat.MIMETYPE_VIDEO_HEVC)
            val hwAv1Instances = probeHardwareDecoderInstances(codecs, MediaFormat.MIMETYPE_VIDEO_AV1)
            val hardwareDecoderCap = computeHardwareDecoderCap(hwAvcInstances, hwHevcInstances, hwAv1Instances)

            when {
                hardwareDecoderCap == 1 -> 1
                memInfo.totalMem > 0L && totalGiB < 2.6 -> 2
                hardwareDecoderCap >= 4 && totalGiB >= 3.8 -> 4
                hardwareDecoderCap >= 3 && totalGiB >= 2.8 -> 3
                totalGiB >= 5.5 && hardwareDecoderCap == 0 -> 3
                else -> 2
            }.let { base ->
                val isFireTv = android.os.Build.MODEL.orEmpty().startsWith("AFT", ignoreCase = true)
                if (isFireTv && memInfo.totalMem > 0L && totalGiB < 3.0) {
                    base.coerceAtMost(2)
                } else {
                    base
                }
            }.coerceIn(1, 4)
        }
        cachedDecoderCap = computed
        return computed
    }

    /**
     * Computes per-tile adaptive video resolution, frame-rate, and bitrate caps for Multi-View.
     * Unfocused miniature tiles step down to 720p@30 (or 540p@30 on low-RAM devices) on adaptive
     * HLS/DASH streams while preserving full playback on single-rendition streams via
     * `setExceedVideoConstraintsIfNecessary(true)`.
     */
    fun computeTileVideoCap(
        layout: String,
        tileIndex: Int,
        focusedTileIndex: Int,
        tileCount: Int,
        memoryTier: DeviceMemoryTier,
        smartScalingEnabled: Boolean = true,
    ): MultiViewTileVideoCap {
        if (!smartScalingEnabled || tileCount <= 1) {
            return MultiViewTileVideoCap(1920, 1080, 60, Int.MAX_VALUE)
        }
        val isHeroPrimary = (layout == "1+3" && tileIndex == 0) ||
            (layout == "2-split" && tileIndex == focusedTileIndex)
        val isFocused = tileIndex == focusedTileIndex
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
