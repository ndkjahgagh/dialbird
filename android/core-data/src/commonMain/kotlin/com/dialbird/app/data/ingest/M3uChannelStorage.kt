package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull

/** Retain installed IDs when only a request signature rotates. Distinct feeds stay distinct. */
class M3uChannelStorage(previous: List<StoredStreamIdentity>, secrets: SourceSecrets) {
    private data class OpenedIdentity(val stored: StoredStreamIdentity, val openedRef: String)
    private val cipher = StreamFieldCipher(secrets.streamStorageKey)
    private val openedRows = previous.mapNotNull { row ->
        val opened = runCatching {
            cipher.open(row.streamRef, allowLegacyPlaintext = true)
        }.getOrNull() ?: return@mapNotNull null
        OpenedIdentity(row, opened)
    }
    private val existing = openedRows.groupBy {
        identity(it.openedRef, it.stored.tvgId, it.stored.title, it.stored.rawGroup)
    }
    private val existingByMeta = previous
        .filter { it.tvgId.isNotBlank() || it.title.isNotBlank() }
        .groupBy { Triple(it.tvgId, it.title, it.rawGroup) }
    private val claimed = HashSet<String>()

    private fun stableId(channel: ChannelEntity, key: List<String>): String =
        if (channel.streamRef.toParsedHttpUrlOrNull() == null) channel.channelId
        else SmartChannelMapper.makeDeterministicChannelId(channel.sourceId, key.joinToString("\u0000"))

    /** Protect the stable ID and any installed ID retained across a signed URL rotation. */
    internal fun preserveFilteredIds(channel: ChannelEntity, candidates: MutableSet<String>) {
        val key = identity(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        candidates.remove(stableId(channel, key))
        existing[key]?.forEach { candidates.remove(it.stored.channelId) }
        existingByMeta[Triple(channel.tvgId, channel.title, channel.rawGroup)]?.singleOrNull()?.let {
            candidates.remove(it.channelId)
        }
    }

    fun prepare(channel: ChannelEntity): ChannelEntity {
        val key = identity(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val options = existing[key].orEmpty()
        val priorId = options.firstOrNull {
            it.stored.channelId == channel.channelId || it.openedRef == channel.streamRef
        }?.stored?.channelId
            ?: options.singleOrNull()?.stored?.channelId
            ?: if (channel.tvgId.isNotBlank() || channel.title.isNotBlank()) {
                existingByMeta[Triple(channel.tvgId, channel.title, channel.rawGroup)]?.singleOrNull()?.channelId
            } else {
                null
            }
        val suggested = priorId ?: stableId(channel, key)
        val id = claimUniqueId(suggested, channel.channelId, channel.sourceId)
        return channel.copy(
            channelId = id,
            tvgIdLower = if (channel.tvgId.isBlank()) "dialbird-name:$id" else channel.tvgIdLower,
            streamRef = cipher.seal(channel.streamRef),
            catchupSource = cipher.seal(channel.catchupSource),
            streamReferer = cipher.seal(channel.streamReferer),
            drmLicenseRef = cipher.seal(channel.drmLicenseRef),
            streamHeadersRef = cipher.seal(channel.streamHeadersRef),
        )
    }

    private fun claimUniqueId(suggested: String, fallbackId: String, sourceId: String): String {
        if (claimed.add(suggested)) return suggested
        if (claimed.add(fallbackId)) return fallbackId
        var suffix = 2
        while (true) {
            val candidate = SmartChannelMapper.makeDeterministicChannelId(sourceId, "$fallbackId#$suffix")
            if (claimed.add(candidate)) return candidate
            suffix++
        }
    }

    private fun identity(ref: String, tvgId: String, title: String, group: String): List<String> {
        val url = ref.toParsedHttpUrlOrNull() ?: return listOf(ref, tvgId, title, group)
        val queryParts = ArrayList<String>()
        for (name in url.queryParameterNames.sorted()) {
            if (name.lowercase() in STABLE_IDENTITY_QUERY_KEYS) {
                url.queryParameterValues(name).forEach { value ->
                    queryParts.add(if (value != null) "$name=$value" else name)
                }
            }
        }
        val pathAndQuery = if (queryParts.isEmpty()) url.encodedPath else "${url.encodedPath}?${queryParts.joinToString("&")}"
        val keyLocation = if (queryParts.isEmpty() && url.encodedPath.lowercase() in GENERIC_STREAM_PATHS) {
            "${url.host.lowercase()}:${url.port}$pathAndQuery"
        } else {
            pathAndQuery
        }
        return listOf(keyLocation, tvgId, title, group)
    }

    companion object {
        private val STABLE_IDENTITY_QUERY_KEYS = setOf(
            "id", "stream", "channel", "stream_id", "channel_id", "quality", "variant",
        )
        private val GENERIC_STREAM_PATHS = setOf(
            "/",
            "/playlist.m3u8",
            "/index.m3u8",
            "/master.m3u8",
            "/stream.m3u8",
            "/stream.ts",
            "/live.m3u8",
            "/live.ts",
            "/video.m3u8",
        )
    }
}
