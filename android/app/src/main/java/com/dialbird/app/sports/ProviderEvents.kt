package com.dialbird.app.sports

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.mapping.SmartChannelMapper
import java.util.UUID

internal object ProviderEvents {
    private val prefix = Regex("""(?i)^(?:(?:US|UK|CA)\s*(?:\||:)\s*)?(?:(?:ESPN\+?|PPV|FLOWRESTLING|FLORACING|DAZN|FLO|VI[XZ]|EVENT[S]?)\s*(?:#?\d+\s*)?[|:\-]\s*)+""")
    private val quality = Regex("""(?i)\s*(?:[|(]\s*)?(?:FHD|UHD|HD|4K|1080P|720P)\s*\)?\s*$""")
    private val unsuitable = Regex("""(?i)\b(?:adult|xxx|porn|erotic|movie|cinema|series|24\s*/\s*7)\b""")
    fun candidate(channel: ChannelEntity): Boolean =
        channel.visibility == "visible" && !unsuitable.containsMatchIn(channel.rawGroup + " " + channel.title) &&
            (SmartChannelMapper.isEventContext(channel.rawGroup) || SmartChannelMapper.isEventContext(channel.bucket))

    fun discover(
        channels: List<ChannelEntity>,
        programs: Map<String, List<EpgProgramEntity>>,
        now: Long,
    ): List<GameEventItem> {
        val result = linkedMapOf<Pair<String, Long>, GameEventItem>()
        fun add(channel: ChannelEntity, title: String, guide: EpgProgramEntity?) {
            val name = title.replace(prefix, "").replace(quality, "").trim()
            if (!SmartChannelMapper.isNamedProviderEvent(name)) return
            val start = guide?.startEpochSec ?: 0L
            val completed = guide != null && guide.endEpochSec <= now
            val catchup = guide != null && completed && StreamUrlResolver.isCatchupAvailable(channel, guide, now)
            if (completed && !catchup) return
            val key = SmartChannelMapper.normalizeSearchBlob(name) to start
            val feed = GameFeedOption(channel.channelId, channel.sourceId, channel.title, channel.rawGroup,
                channel.bucket, channel.callSign, channel.network, if (guide != null) "confirmed_xmltv" else "live_event",
                if (guide != null) "Verified EPG" else "Provider event", if (guide != null) 1 else 2,
                fpsTier = channel.fpsTier, heightPx = channel.heightPx, hasCatchup = channel.hasCatchup)
            val existing = result[key]
            if (existing != null) {
                if (existing.feeds.none { it.channelId == channel.channelId }) {
                    result[key] = existing.copy(feeds = existing.feeds + feed)
                }
                return
            }
            result[key] = GameEventItem(
                gameId = "provider-" + UUID.nameUUIDFromBytes((key.first + "|" + start).toByteArray(Charsets.UTF_8)),
                league = "provider", leagueLabel = "Provider event", title = name, shortTitle = name,
                startTs = start, statusDetail = if (guide == null) "Provider listing" else "",
                isLive = guide != null && now in start until guide.endEpochSec, isCompleted = completed,
                feeds = listOf(feed), primaryChannelId = channel.channelId,
                catchupChannelId = channel.channelId.takeIf { catchup }, catchupProgram = guide.takeIf { catchup },
            )
        }
        for (ch in channels) {
            if (!candidate(ch)) continue
            val rows = programs[ch.channelId].orEmpty()
            for (row in rows) {
                if (unsuitable.containsMatchIn(row.category)) continue
                val title = if (SmartChannelMapper.isNamedProviderEvent(row.title)) row.title else row.subtitle
                if (title.isNotBlank()) add(ch, title, row)
            }
            if (rows.none { now in it.startEpochSec until it.endEpochSec } &&
                SmartChannelMapper.isActiveDynamicEvent(ch.title, nowTs = now)) add(ch, ch.title, null)
        }
        return result.values.sortedWith(compareBy<GameEventItem> { !it.isLive }
            .thenBy { it.isCompleted }.thenBy { if (it.startTs == 0L) Long.MAX_VALUE else it.startTs }
            .thenBy { it.title })
    }
}
