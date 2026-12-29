package com.dialbird.app.player

import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.sports.GameFeedOption

/** Pure decisions for auto-playing the next VOD/Jellyfin episode or next Catch-Up broadcast. */
object UpNextPlaybackPolicy {

    const val COUNTDOWN_SEC: Int = 10

    fun shouldStartEpisodeCountdown(
        autoPlayNextEpisodeEnabled: Boolean,
        isVodOrJellyfinTarget: Boolean,
        hasNextEpisode: Boolean,
        isHostForeground: Boolean,
        isSinglePlayerOpen: Boolean,
    ): Boolean = autoPlayNextEpisodeEnabled &&
        isVodOrJellyfinTarget &&
        hasNextEpisode &&
        isHostForeground &&
        isSinglePlayerOpen

    /** Finds the next sequential catch-up program after [current] on the same channel, if any. */
    fun findNextCatchupProgram(
        channelPrograms: List<EpgProgramEntity>,
        current: EpgProgramEntity,
        nowEpochSec: Long,
        isCatchupAvailable: (EpgProgramEntity) -> Boolean,
    ): EpgProgramEntity? {
        if (channelPrograms.isEmpty()) return null
        // P1-47: Require start >= current.endEpochSec (prevents overlapping duplicate segments & Long.MAX_VALUE overflow).
        val minStartSec = current.endEpochSec
        return channelPrograms.asSequence()
            .filter { cand ->
                cand.startEpochSec >= minStartSec &&
                    cand.endEpochSec > cand.startEpochSec &&
                    cand.endEpochSec <= nowEpochSec &&
                    isCatchupAvailable(cand)
            }
            .minByOrNull { it.startEpochSec }
    }
}

/**
 * Pure quality-tier and peer-option builder for switching between linked `4K / FHD / HD / Backup`
 * feeds inside the single player while leaving Dispatcharr failover strictly to Dispatcharr.
 */
object ChannelQualityPeerPolicy {

    private val UHD_RE = Regex("""\b(?:4K|UHD|2160P)\b""", RegexOption.IGNORE_CASE)
    private val FHD_RE = Regex("""\b(?:FHD|FULL\s*HD|1080[PI]?)\b""", RegexOption.IGNORE_CASE)
    private val HD_RE = Regex("""\b(?:HD|720P)\b""", RegexOption.IGNORE_CASE)
    private val SD_RE = Regex("""\b(?:SD|480[PI]?|576[PI]?|360P)\b""", RegexOption.IGNORE_CASE)
    private val FPS_HIGH_RE = Regex("""\b(50|60|59\.94)\s*FPS\b""", RegexOption.IGNORE_CASE)

    fun estimateHeightPx(
        title: String,
        verifiedHeight: Int = 0,
        channelHeightPx: Int = 0,
    ): Int {
        if (verifiedHeight > 0) return verifiedHeight
        // ChannelEntity uses 720 as its default even when no height was detected.
        if (channelHeightPx > 0 && channelHeightPx != 720) return channelHeightPx
        return when {
            UHD_RE.containsMatchIn(title) -> 2160
            FHD_RE.containsMatchIn(title) -> 1080
            HD_RE.containsMatchIn(title) -> 720
            SD_RE.containsMatchIn(title) -> 480
            else -> 720
        }
    }

    /**
     * Infers a concise resolution / frame-rate badge. [channelFpsTier] is retained for binary/source
     * compatibility and intentionally ignored so unverified tier metadata never advertises `60fps`.
     */
    fun inferQualityLabel(
        title: String,
        verifiedHeight: Int = 0,
        verifiedFps: Int = 0,
        channelHeightPx: Int = 0,
        @Suppress("UNUSED_PARAMETER") channelFpsTier: Int = 0,
    ): String {
        val h = estimateHeightPx(title, verifiedHeight, channelHeightPx)
        val resTag = when {
            h >= 2000 -> "4K"
            h >= 1000 -> "FHD"
            h >= 700 -> "HD"
            else -> "SD"
        }
        val titleFpsMatch = FPS_HIGH_RE.find(title)?.groupValues?.getOrNull(1)
        val fps = when {
            verifiedFps > 0 -> "${verifiedFps}fps"
            titleFpsMatch != null -> "${if (titleFpsMatch == "59.94") "60" else titleFpsMatch}fps"
            else -> ""
        }
        return if (fps.isNotEmpty()) "$resTag · $fps" else resTag
    }

    /**
     * Builds deterministic [GameFeedOption] choices for [current] from canonical peers and an optional
     * [explicitBackup], returning empty list when only 1 playable option exists or when Dispatcharr owns it.
     */
    fun buildLiveFeedOptions(
        current: ChannelEntity,
        sameKeyPeers: List<ChannelEntity>,
        sameTitlePeers: List<ChannelEntity>,
        explicitBackup: ChannelEntity?,
        sourceTypeBySourceId: Map<String, String>,
        healthTiers: Map<String, Pair<Int, Int>>,
        verifiedStats: Map<String, VerifiedStreamStats>,
        allowsChannel: (ChannelEntity) -> Boolean,
    ): Pair<List<GameFeedOption>, Int> {
        val curType = SourceType.fromString(sourceTypeBySourceId[current.sourceId])
        if (curType == SourceType.DISPATCHARR && explicitBackup == null) {
            return emptyList<GameFeedOption>() to 0
        }

        val candidates = LinkedHashMap<String, ChannelEntity>()
        candidates[current.channelId] = current
        if (explicitBackup != null && explicitBackup.channelId != current.channelId && allowsChannel(explicitBackup)) {
            candidates[explicitBackup.channelId] = explicitBackup
        }
        if (curType != SourceType.DISPATCHARR) {
            for (peer in sameKeyPeers + sameTitlePeers) {
                if (peer.channelId == current.channelId) continue
                if (!SmartChannelMapper.networksCompatibleForSameCallSign(current, peer) || !allowsChannel(peer)) continue
                val peerType = SourceType.fromString(sourceTypeBySourceId[peer.sourceId])
                if (peerType == SourceType.DISPATCHARR) continue
                if (peer.channelId !in candidates) candidates[peer.channelId] = peer
            }
        }
        if (candidates.size <= 1) return emptyList<GameFeedOption>() to 0

        val normCurTitle = ParentalGate.normalizeTitleForMatch(current.title)
        val options = candidates.values.map { ch ->
            val vStat = verifiedStats[ch.channelId]?.takeIf { it.titleHash == ch.title.hashCode() }
            val h = estimateHeightPx(ch.title, vStat?.height ?: 0, ch.heightPx)
            // Unified higher-is-better fpsTier semantics matching ChannelEntity.fpsTier & MultiViewBudgetPolicy (P3-5).
            val fps = when {
                (vStat?.fps ?: 0) > 0 -> if (vStat!!.fps >= 48) 2 else 1
                FPS_HIGH_RE.containsMatchIn(ch.title) -> 2
                ch.fpsTier > 0 -> ch.fpsTier
                else -> 1
            }
            val tierPair = healthTiers[ch.channelId]
            val hTier = tierPair?.first ?: 0
            val rank = when {
                ch.channelId == current.channelId -> 0
                explicitBackup != null && ch.channelId == explicitBackup.channelId -> 1
                ParentalGate.normalizeTitleForMatch(ch.title) == normCurTitle -> 2
                else -> 3
            }
            val qLabel = inferQualityLabel(
                title = ch.title,
                verifiedHeight = vStat?.height ?: 0,
                verifiedFps = vStat?.fps ?: 0,
                channelHeightPx = ch.heightPx,
            )
            GameFeedOption(
                channelId = ch.channelId,
                sourceId = ch.sourceId,
                title = ch.title,
                group = ch.rawGroup,
                bucket = ch.bucket,
                callSign = ch.callSign,
                network = ch.network,
                carriageConfidence = "",
                badge = qLabel,
                rankTier = rank,
                healthTier = hTier,
                fpsTier = fps,
                heightPx = h,
                hasCatchup = ch.hasCatchup,
            )
        }.sortedWith(
            compareBy<GameFeedOption>(
                { it.healthTier },
                { -it.heightPx },
                { -it.fpsTier },
                { it.rankTier },
                { it.title.lowercase() },
            ),
        )
        val activeIdx = options.indexOfFirst { it.channelId == current.channelId }.coerceAtLeast(0)
        return options to activeIdx
    }
}
