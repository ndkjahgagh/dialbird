package com.dialbird.app.sports

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.mapping.SmartChannelMapper

object ProviderEvents {
    private val prefix = Regex("""^(?:(?:US|UK|CA)\s*(?:\||:)\s*)?(?:(?:ESPN\+?|PPV|FLOWRESTLING|FLORACING|DAZN|FLO|VI[XZ]|EVENT[S]?)\s*(?:#?\d+\s*)?[|:\-]\s*)+""", RegexOption.IGNORE_CASE)
    private val quality = Regex("""\s*(?:[|(]\s*)?(?:FHD|UHD|HD|4K|1080P|720P)\s*\)?\s*$""", RegexOption.IGNORE_CASE)
    private val unsuitable = Regex("""\b(?:adult|xxx\w*|porn\w*|erotic|movie|cinema|series|24\s*/\s*7)\b""", RegexOption.IGNORE_CASE)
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
            val feed = GameFeedOption(
                channel.channelId, channel.sourceId, channel.title, channel.rawGroup,
                channel.bucket, channel.callSign, channel.network,
                if (guide != null) "confirmed_xmltv" else "live_event",
                if (guide != null) "Verified EPG" else "Provider event",
                if (guide != null) 1 else 2,
                fpsTier = channel.fpsTier, heightPx = channel.heightPx, hasCatchup = channel.hasCatchup,
            )
            val existing = result[key]
            if (existing != null) {
                if (existing.feeds.none { it.channelId == channel.channelId }) {
                    result[key] = existing.copy(feeds = existing.feeds + feed)
                }
                return
            }
            result[key] = GameEventItem(
                gameId = "provider-${deterministicUuid(key.first + "|" + start)}",
                league = "provider", leagueLabel = "Provider event", title = name, shortTitle = name,
                startTs = start, statusDetail = if (guide == null) "Provider listing" else "",
                isLive = guide != null && now in start until guide.endEpochSec, isCompleted = completed,
                feeds = listOf(feed), primaryChannelId = channel.channelId,
                catchupChannelId = channel.channelId.takeIf { catchup }, catchupProgram = guide.takeIf { catchup },
            )
        }
        channels.filter(::candidate).forEach { channel ->
            val guide = programs[channel.channelId].orEmpty().filter { it.endEpochSec > it.startEpochSec }
            if (guide.isEmpty()) add(channel, channel.title, null) else guide.forEach { add(channel, it.title, it) }
        }
        return result.values.sortedWith(compareByDescending<GameEventItem> { it.isLive }.thenBy { it.isCompleted }.thenBy { it.startTs }.thenBy { it.title })
    }
}
