package com.dialbird.app.sports

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.mapping.SmartChannelMapper

object ProviderEvents {
    private val prefix = Regex("""^(?:(?:US|UK|CA)\s*(?:\||:)\s*)?(?:(?:ESPN\+?|PPV|FLOWRESTLING|FLORACING|DAZN|FLO|VI[XZ]|EVENT[S]?)\s*(?:#?\d+\s*)?[|:\-]\s*)+""", RegexOption.IGNORE_CASE)
    private val quality = Regex("""\s*(?:[|(]\s*)?(?:FHD|UHD|HD|4K|1080P|720P)\s*\)?\s*$""", RegexOption.IGNORE_CASE)
    private val unsuitable = Regex("""\b(?:adult|xxx\w*|porn\w*|erotic|movie|cinema|tv\s+series|24\s*/\s*7)\b""", RegexOption.IGNORE_CASE)
    private const val HEX = "0123456789abcdef"

    private fun deterministicUuid(seed: String): String {
        val b = PlatformCrypto.sha256(seed.encodeToByteArray()).copyOf(16)
        b[6] = ((b[6].toInt() and 0x0F) or 0x50).toByte()
        b[8] = ((b[8].toInt() and 0x3F) or 0x80).toByte()
        return buildString(36) {
            for (i in 0 until 16) {
                if (i == 4 || i == 6 || i == 8 || i == 10) append('-')
                val v = b[i].toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
    }

    fun candidate(channel: ChannelEntity): Boolean =
        channel.visibility == "visible" && !channel.rawGroup.trim().equals("series", ignoreCase = true) &&
            !unsuitable.containsMatchIn(channel.rawGroup + " " + channel.title) &&
            (SmartChannelMapper.isEventContext(channel.rawGroup) || SmartChannelMapper.isEventContext(channel.bucket))

    fun discover(
        channels: List<ChannelEntity>,
        programs: Map<String, List<EpgProgramEntity>>,
        now: Long,
    ): List<GameEventItem> {
        val result = linkedMapOf<Pair<String, Long>, GameEventItem>()
        val scheduledKeysByNormName = HashMap<String, MutableList<Pair<String, Long>>>()
        val feedComparator = compareBy<GameFeedOption> { it.rankTier }
            .thenByDescending { it.fpsTier }
            .thenByDescending { it.heightPx }
            .thenBy { it.title }

        fun mergeInto(
            existing: GameEventItem,
            feed: GameFeedOption,
            channel: ChannelEntity,
            guide: EpgProgramEntity?,
            isLiveNow: Boolean,
            completed: Boolean,
            catchup: Boolean,
        ): GameEventItem {
            val mergedFeeds = if (existing.feeds.any { it.channelId == feed.channelId }) {
                existing.feeds.map { cur ->
                    if (cur.channelId == feed.channelId && feed.rankTier < cur.rankTier) feed else cur
                }
            } else {
                existing.feeds + feed
            }.sortedWith(feedComparator)
            val bestPrimary = mergedFeeds.firstOrNull()?.channelId ?: existing.primaryChannelId
            val useNewCatchup = catchup && guide != null && (
                existing.catchupProgram == null ||
                    guide.endEpochSec > existing.catchupProgram.endEpochSec ||
                    (guide.endEpochSec == existing.catchupProgram.endEpochSec && existing.catchupChannelId == null)
                )
            return existing.copy(
                statusDetail = if (guide != null && existing.statusDetail == "Provider listing") "" else existing.statusDetail,
                isLive = existing.isLive || isLiveNow,
                isCompleted = if (existing.isLive || isLiveNow) false else (existing.isCompleted && completed),
                feeds = mergedFeeds,
                primaryChannelId = bestPrimary,
                catchupChannelId = if (useNewCatchup) channel.channelId else existing.catchupChannelId,
                catchupProgram = if (useNewCatchup) guide else existing.catchupProgram,
            )
        }

        fun add(channel: ChannelEntity, title: String, guide: EpgProgramEntity?) {
            val name = title.replace(prefix, "").replace(quality, "").trim()
            if (!SmartChannelMapper.isNamedProviderEvent(name)) return
            if (guide != null && (SmartChannelMapper.isGuideFiller(name) || SmartChannelMapper.isGuideFiller(guide.subtitle))) return
            val start = guide?.startEpochSec ?: 0L
            val completed = guide != null && guide.endEpochSec <= now
            val catchup = guide != null && completed && StreamUrlResolver.isCatchupAvailable(channel, guide, now)
            if (completed && !catchup) return
            val isLiveNow = guide != null && now in start until guide.endEpochSec
            val normName = SmartChannelMapper.normalizeSearchBlob(name)
            val key = normName to start
            val feed = GameFeedOption(
                channel.channelId, channel.sourceId, channel.title, channel.rawGroup,
                channel.bucket, channel.callSign, channel.network,
                if (guide != null) "confirmed_xmltv" else "live_event",
                if (guide != null) "Verified EPG" else "Provider event",
                if (guide != null) 1 else 2,
                fpsTier = channel.fpsTier, heightPx = channel.heightPx, hasCatchup = channel.hasCatchup,
            )
            // Non-EPG channel listing: fold into an existing live/upcoming EPG card for the same event instead of duplicating.
            if (guide == null) {
                val epgKey = scheduledKeysByNormName[normName]
                    ?.filter { k -> result[k]?.isCompleted == false }
                    ?.minWithOrNull(compareByDescending<Pair<String, Long>> { result[it]?.isLive == true }.thenBy { it.second })
                if (epgKey != null) {
                    val target = result.getValue(epgKey)
                    result[epgKey] = mergeInto(target, feed, channel, null, false, false, false)
                    return
                }
            }
            val existing = result[key]
            if (existing != null) {
                result[key] = mergeInto(existing, feed, channel, guide, isLiveNow, completed, catchup)
                return
            }
            var created = GameEventItem(
                gameId = "provider-${deterministicUuid(key.first + "|" + start)}",
                league = "provider", leagueLabel = "Provider event", title = name, shortTitle = name,
                startTs = start, statusDetail = if (guide == null) "Provider listing" else "",
                isLive = isLiveNow, isCompleted = completed,
                feeds = listOf(feed), primaryChannelId = channel.channelId,
                catchupChannelId = channel.channelId.takeIf { catchup }, catchupProgram = guide.takeIf { catchup },
            )
            // If an unscheduled (non-EPG) placeholder card was already created for this same event,
            // fold its feeds into the live/upcoming EPG card so we never emit duplicate cards.
            if (guide != null && !completed) {
                val placeholder = result.remove(normName to 0L)
                if (placeholder != null) {
                    val combined = (created.feeds + placeholder.feeds.filter { pf -> created.feeds.none { it.channelId == pf.channelId } })
                        .sortedWith(feedComparator)
                    created = created.copy(
                        feeds = combined,
                        primaryChannelId = combined.firstOrNull()?.channelId ?: created.primaryChannelId,
                    )
                }
            }
            result[key] = created
            if (key.second > 0L) {
                val bucket = scheduledKeysByNormName.getOrPut(normName) { ArrayList(2) }
                if (key !in bucket) bucket.add(key)
            }
        }
        channels.filter(::candidate).forEach { channel ->
            val guide = programs[channel.channelId].orEmpty().filter { it.endEpochSec > it.startEpochSec }
            if (guide.isEmpty()) add(channel, channel.title, null) else guide.forEach { add(channel, it.title, it) }
        }
        return result.values.sortedWith(compareByDescending<GameEventItem> { it.isLive }.thenBy { it.isCompleted }.thenBy { it.startTs }.thenBy { it.title })
    }
}
