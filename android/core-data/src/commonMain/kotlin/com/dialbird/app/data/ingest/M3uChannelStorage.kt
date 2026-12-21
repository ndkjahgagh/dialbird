package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull

/** Retain installed IDs when only a request signature rotates. Distinct feeds stay distinct. */
class M3uChannelStorage(
    previous: List<StoredStreamIdentity>,
    secrets: SourceSecrets,
) {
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
    private val filteredMoves = mutableMapOf<String, String>()
    internal val hasInstalledRows = previous.isNotEmpty()

    private fun stableId(channel: ChannelEntity, key: List<String>): String =
        if (channel.streamRef.toParsedHttpUrlOrNull() == null) channel.channelId
        else SmartChannelMapper.makeDeterministicChannelId(channel.sourceId, key.joinToString("\u0000"))

    /** Protect the stable ID and any installed ID retained across a signed URL rotation. */
    internal fun preserveFilteredIds(channel: ChannelEntity, candidates: MutableSet<String>?) {
        val key = identity(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val stable = stableId(channel, key)
        candidates?.remove(stable)
        existing[key]?.forEach { candidates?.remove(it.stored.channelId) }
        val old = installedId(channel, key) ?: return
        candidates?.remove(old)
        // When a moved feed disappears behind Smart, the next refresh cannot infer
        // its former path. Migrate only an unambiguous saved identity to its current ID.
        if (old != stable) {
            val prior = filteredMoves[old]
            filteredMoves[old] = if (prior == null || prior == stable) stable else ""
        }
    }

    internal suspend fun filteredRemaps(db: DialbirdDatabase, sourceId: String, filtered: Boolean): Map<String, String> {
        if (!hasInstalledRows || (filteredMoves.isEmpty() && !filtered)) return emptyMap()
        // Take this snapshot inside the commit transaction. A user may have added a
        // favorite or scheduled a recording during a long playlist download.
        val saved = ChannelIdRemapper.collectUserReferencedIds(db) + db.channelDao().savedChannelIds()
        if (saved.isEmpty()) return emptyMap()
        if (filtered) {
            // A group allowlist can skip a feed before the parser callback. Use its last
            // installed path when a prior move left a legacy ID on that row.
            for ((key, rows) in existing) {
                val row = rows.singleOrNull() ?: continue
                val old = row.stored.channelId
                if (old !in saved || old in claimed || old in filteredMoves || row.openedRef.toParsedHttpUrlOrNull() == null) continue
                val stable = SmartChannelMapper.makeDeterministicChannelId(sourceId, key.joinToString("\u0000"))
                if (stable != old) filteredMoves[old] = stable
            }
        }
        if (filteredMoves.isEmpty()) return emptyMap()
        val present = db.channelDao().getByIds(filteredMoves.keys.toList() + filteredMoves.values).mapTo(hashSetOf()) { it.channelId }
        val counts = filteredMoves.values.groupingBy { it }.eachCount()
        return filteredMoves.filter { (old, next) ->
            next.isNotEmpty() && counts[next] == 1 && old in saved && next !in saved && old !in present && next !in present
        }
    }

    private fun installedId(channel: ChannelEntity, key: List<String>): String? {
        val options = existing[key].orEmpty()
        return options.firstOrNull {
            it.stored.channelId == channel.channelId || it.openedRef == channel.streamRef
        }?.stored?.channelId
            ?: options.singleOrNull()?.stored?.channelId
            ?: if (channel.tvgId.isNotBlank() || channel.title.isNotBlank()) {
                existingByMeta[Triple(channel.tvgId, channel.title, channel.rawGroup)]?.singleOrNull()?.channelId
            } else {
                null
            }
    }

    fun prepare(channel: ChannelEntity): ChannelEntity {
        val key = identity(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val suggested = installedId(channel, key) ?: stableId(channel, key)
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
