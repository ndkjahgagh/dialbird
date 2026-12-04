package com.dialbird.app.player

import androidx.annotation.StringRes
import com.dialbird.app.R
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.sports.GameFeedOption
import java.util.Locale

enum class AfrScope(@StringRes val labelRes: Int) {
    ALL(R.string.settings_afr_scope_all),
    VOD_ONLY(R.string.settings_afr_scope_vod_only),
    LIVE_ONLY(R.string.settings_afr_scope_live_only);

    fun appliesTo(isLiveStream: Boolean): Boolean = when (this) {
        ALL -> true
        VOD_ONLY -> !isLiveStream
        LIVE_ONLY -> isLiveStream
    }

    companion object {
        fun fromString(raw: String?): AfrScope =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: ALL
    }
}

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
        val minStartSec = current.startEpochSec + 1L
        return channelPrograms.asSequence()
            .filter { cand ->
                cand.startEpochSec >= minStartSec &&
                    cand.endEpochSec > cand.startEpochSec &&
                    cand.endEpochSec <= nowEpochSec &&
                    isCatchupAvailable(cand)
            }
            .sortedBy { it.startEpochSec }
            .firstOrNull()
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
    private val SD_RE = Regex("""\b(?:SD|480P|576P|360P)\b""", RegexOption.IGNORE_CASE)
    private val FPS60_RE = Regex("""\b(?:50|60|59\.94)\s*FPS\b""", RegexOption.IGNORE_CASE)

    fun estimateHeightPx(
        title: String,
        verifiedHeight: Int = 0,
    ): Int {
        if (verifiedHeight > 0) return verifiedHeight
        return when {
            UHD_RE.containsMatchIn(title) -> 2160
            FHD_RE.containsMatchIn(title) -> 1080
            HD_RE.containsMatchIn(title) -> 720
            SD_RE.containsMatchIn(title) -> 480
            else -> 720
        }
    }

    fun inferQualityLabel(
        title: String,
        verifiedHeight: Int = 0,
        verifiedFps: Int = 0,
    ): String {
        val h = estimateHeightPx(title, verifiedHeight)
        val resTag = when {
            h >= 2000 -> "4K"
            h >= 1000 -> "FHD"
            h >= 700 -> "HD"
            else -> "SD"
        }
        val fps = when {
            verifiedFps >= 48 -> "${verifiedFps}fps"
            FPS60_RE.containsMatchIn(title) -> "60fps"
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
                if (!allowsChannel(peer)) continue
                val peerType = SourceType.fromString(sourceTypeBySourceId[peer.sourceId])
                if (peerType == SourceType.DISPATCHARR) continue
                candidates.putIfAbsent(peer.channelId, peer)
            }
        }
        if (candidates.size <= 1) return emptyList<GameFeedOption>() to 0

        val normCurTitle = ParentalGate.normalizeTitleForMatch(current.title)
        val options = candidates.values.map { ch ->
            val vStat = verifiedStats[ch.channelId]
            val h = estimateHeightPx(ch.title, vStat?.height ?: 0)
            val fps = if ((vStat?.fps ?: 0) >= 48 || FPS60_RE.containsMatchIn(ch.title)) 0 else 1
            val tierPair = healthTiers[ch.channelId]
            val hTier = tierPair?.first ?: 0
            val rank = when {
                ch.channelId == current.channelId -> 0
                explicitBackup != null && ch.channelId == explicitBackup.channelId -> 1
                ParentalGate.normalizeTitleForMatch(ch.title) == normCurTitle -> 2
                else -> 3
            }
            val qLabel = inferQualityLabel(ch.title, vStat?.height ?: 0, vStat?.fps ?: 0)
            GameFeedOption(
                channelId = ch.channelId,
                sourceId = ch.sourceId,
                title = ch.title,
                group = ch.rawGroup,
                bucket = ch.bucket,
                callSign = "",
                network = "",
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
                { it.fpsTier },
                { it.rankTier },
                { it.title.lowercase(Locale.US) },
            ),
        )
        val activeIdx = options.indexOfFirst { it.channelId == current.channelId }.coerceAtLeast(0)
        return options to activeIdx
    }
}
