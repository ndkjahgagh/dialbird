package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.mapping.SmartChannelMapper
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Retain installed IDs when only a request signature rotates. Distinct feeds stay distinct. */
internal class M3uChannelStorage(previous: List<StoredStreamIdentity>, private val secrets: SourceSecrets) {
    private val cipher = StreamFieldCipher(secrets.streamStorageKey)
    private val existing = previous.groupBy {
        identity(StreamFieldCipher.open(it.streamRef, secrets), it.tvgId, it.title, it.rawGroup)
    }
    private val claimed = HashSet<String>()

    fun prepare(channel: ChannelEntity): ChannelEntity {
        val key = identity(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val options = existing[key].orEmpty()
        // Retain IDs from old backups for public URLs already stable across refreshes.
        val refUrl = channel.streamRef.toHttpUrlOrNull()
        val stableId = if (refUrl == null || refUrl.toString() == key.first()) channel.channelId
            else SmartChannelMapper.makeDeterministicChannelId(channel.sourceId, key.joinToString("\u0000"))
        val prior = options.firstOrNull { it.channelId == channel.channelId ||
            StreamFieldCipher.open(it.streamRef, secrets) == channel.streamRef } ?: options.singleOrNull()
        val suggested = prior?.channelId ?: stableId
        val id = if (claimed.add(suggested)) suggested else channel.channelId.also(claimed::add)
        return channel.copy(channelId = id, tvgIdLower = if (channel.tvgId.isBlank()) "dialbird-name:" + id else channel.tvgIdLower,
            streamRef = cipher.seal(channel.streamRef),
            catchupSource = cipher.seal(channel.catchupSource), streamReferer = cipher.seal(channel.streamReferer))
    }


    private fun identity(ref: String, tvgId: String, title: String, group: String): List<String> {
        val url = ref.toHttpUrlOrNull() ?: return listOf(ref, tvgId, title, group)
        val stable = url.newBuilder().username("").password("").query(null).fragment(null)
        for (name in url.queryParameterNames.sorted()) {
            if (name.lowercase() in setOf("id", "stream", "channel", "stream_id", "channel_id", "quality", "variant")) {
                url.queryParameterValues(name).forEach { stable.addQueryParameter(name, it) }
            }
        }
        return listOf(stable.build().toString(), tvgId, title, group)
    }
}
