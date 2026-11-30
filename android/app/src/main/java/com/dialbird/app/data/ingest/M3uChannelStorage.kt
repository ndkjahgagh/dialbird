package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.mapping.SmartChannelMapper
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/** Retain installed IDs when only a request signature rotates. Distinct feeds stay distinct. */
internal class M3uChannelStorage(previous: List<StoredStreamIdentity>, private val secrets: SourceSecrets) {
    private data class OpenedIdentity(val stored: StoredStreamIdentity, val openedRef: String)
    private val cipher = StreamFieldCipher(secrets.streamStorageKey)
    private val openedRows = previous.mapNotNull { row ->
        // Skip undecryptable rows after streamStorageKey rotation or Keystore recovery so fresh sync replaces them.
        val opened = runCatching { StreamFieldCipher.open(row.streamRef, secrets) }.getOrNull() ?: return@mapNotNull null
        OpenedIdentity(row, opened)
    }
    private val existing = openedRows.groupBy {
        identity(it.openedRef, it.stored.tvgId, it.stored.title, it.stored.rawGroup)
    }
    private val existingByMeta = openedRows
        .filter { it.stored.tvgId.isNotBlank() || it.stored.title.isNotBlank() }
        .groupBy { Triple(it.stored.tvgId, it.stored.title, it.stored.rawGroup) }
    private val claimed = HashSet<String>()

    fun prepare(channel: ChannelEntity): ChannelEntity {
        val key = identity(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val options = existing[key].orEmpty()
        // Retain IDs from old backups for public URLs already stable across refreshes.
        val refUrl = channel.streamRef.toHttpUrlOrNull()
        val stableId = if (refUrl == null || refUrl.toString() == key.first()) channel.channelId
            else SmartChannelMapper.makeDeterministicChannelId(channel.sourceId, key.joinToString("\u0000"))
        val prior = options.firstOrNull { it.stored.channelId == channel.channelId ||
            it.openedRef == channel.streamRef }
            ?: options.singleOrNull()
            ?: if (channel.tvgId.isNotBlank() || channel.title.isNotBlank()) {
                existingByMeta[Triple(channel.tvgId, channel.title, channel.rawGroup)]?.singleOrNull()
            } else {
                null
            }
        val suggested = prior?.stored?.channelId ?: stableId
        val id = if (claimed.add(suggested)) suggested else channel.channelId.also(claimed::add)
        return channel.copy(channelId = id, tvgIdLower = if (channel.tvgId.isBlank()) "dialbird-name:" + id else channel.tvgIdLower,
            streamRef = cipher.seal(channel.streamRef),
            catchupSource = cipher.seal(channel.catchupSource), streamReferer = cipher.seal(channel.streamReferer))
    }


    private fun identity(ref: String, tvgId: String, title: String, group: String): List<String> {
        val url = ref.toHttpUrlOrNull() ?: return listOf(ref, tvgId, title, group)
        val queryParts = ArrayList<String>()
        for (name in url.queryParameterNames.sorted()) {
            if (name.lowercase(Locale.ROOT) in STABLE_IDENTITY_QUERY_KEYS) {
                url.queryParameterValues(name).forEach { value ->
                    queryParts.add(if (value != null) "$name=$value" else name)
                }
            }
        }
        val pathAndQuery = if (queryParts.isEmpty()) url.encodedPath else "${url.encodedPath}?${queryParts.joinToString("&")}"
        return listOf(pathAndQuery, tvgId, title, group)
    }

    companion object {
        private val STABLE_IDENTITY_QUERY_KEYS = setOf(
            "id", "stream", "channel", "stream_id", "channel_id", "quality", "variant",
        )
    }
}
