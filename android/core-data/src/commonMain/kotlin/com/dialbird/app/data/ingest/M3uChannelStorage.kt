package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okio.IOException

/** Retain installed IDs when only a request signature rotates. Distinct feeds stay distinct. */
class M3uChannelStorage(
    previous: List<StoredStreamIdentity>,
    secrets: SourceSecrets,
) {
    private data class OpenedIdentity(val stored: StoredStreamIdentity, val openedRef: String)
    private val cipher = StreamFieldCipher(secrets.streamStorageKey)
    private val unreadableIds = HashSet<String>()
    private val openedRows = previous.mapNotNull { row ->
        val opened = runCatching {
            cipher.open(row.streamRef, allowLegacyPlaintext = true)
        }.getOrNull() ?: run {
            unreadableIds.add(row.channelId)
            return@mapNotNull null
        }
        OpenedIdentity(row, opened)
    }
    private val existing = openedRows.groupBy {
        identity(it.openedRef, it.stored.tvgId, it.stored.title, it.stored.rawGroup)
    }
    private val existingByMeta = previous
        .filter { it.tvgId.isNotBlank() || it.title.isNotBlank() }
        .groupBy { Triple(it.tvgId, it.title, it.rawGroup) }
    private val reserved = previous.mapTo(HashSet()) { it.channelId }
    private val claimed = HashSet<String>()
    private val provisionalOwners = mutableMapOf<String, String>()
    private val filteredExactIds = mutableSetOf<String>()
    private val conflictedIds = mutableMapOf<String, String?>()
    private val pendingMoves = mutableMapOf<String, String>()
    private val filteredMoves = mutableMapOf<String, String>()
    internal val hasInstalledRows = previous.isNotEmpty()

    private fun stableId(channel: ChannelEntity, key: List<String>): String =
        if (channel.streamRef.toParsedHttpUrlOrNull() == null) channel.channelId
        else SmartChannelMapper.makeDeterministicChannelId(channel.sourceId, key.joinToString("\u0000"))

    /** Protect the stable ID and any installed ID retained across a signed URL rotation. */
    internal fun preserveFilteredIds(channel: ChannelEntity, candidates: MutableSet<String>?) {
        val key = identity(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val stable = stableId(channel, key)
        trackUnreadableOwner(channel, stable)
        if (channel.channelId in unreadableIds) filteredExactIds.add(channel.channelId)
        candidates?.remove(stable)
        existing[key]?.forEach { candidates?.remove(it.stored.channelId) }
        val old = installedId(channel, key) ?: channel.channelId.takeIf { it in unreadableIds }
            ?: uniqueMetadataId(channel) ?: return
        candidates?.remove(old)
        // A filtered sibling must also count when deciding whether a move is unique.
        noteMove(old, stable)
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
            next.isNotEmpty() && old !in conflictedIds && next !in conflictedIds && pendingMoves[old] != "" && counts[next] == 1 &&
                old in saved && next !in saved && old !in present && next !in present
        }
    }

    private fun installedId(channel: ChannelEntity, key: List<String>): String? {
        val options = existing[key] ?: return null
        options.firstOrNull {
            it.stored.channelId == channel.channelId || it.openedRef == channel.streamRef
        }?.let { return it.stored.channelId }
        // Stable path hashes may intentionally omit the CDN host. A second host
        // is a possible move, while rotating a signature on one endpoint is not.
        val endpoint = channel.streamRef.substringBefore('?')
        return options.singleOrNull { it.openedRef.substringBefore('?') == endpoint }?.stored?.channelId
    }

    private fun uniqueMetadataId(channel: ChannelEntity): String? =
        existingByMeta[Triple(channel.tvgId, channel.title, channel.rawGroup)]?.singleOrNull()?.channelId

    private fun noteMove(old: String, next: String) {
        val prior = pendingMoves[old]
        pendingMoves[old] = if (prior == null || prior == next) next else ""
    }

    // A stable key can omit the host. After key loss, a distinct per-URL ID is stronger
    // evidence, otherwise every host sharing that key is a possible owner until EOF.
    private fun trackUnreadableOwner(channel: ChannelEntity, stable: String) {
        if (stable !in unreadableIds || channel.channelId in unreadableIds || stable in conflictedIds) return
        val first = provisionalOwners.getOrPut(stable) { channel.channelId }
        if (first == channel.channelId) return
        // The first candidate might have been Smart-filtered without ever being staged.
        conflictedIds[stable] = if (stable in claimed) claimUniqueId(first, first, channel.sourceId) else null
    }

    // Only the complete feed can distinguish a relocated station from a new sibling
    // listed before the original. Retain just the IDs while streaming, not whole rows.
    internal suspend fun resolveStagedMoves(db: DialbirdDatabase, stagingId: String) {
        // Ambiguous metadata cannot recover a legacy ID. Publishing the new rows would
        // make its saved state look orphaned to the full-sync cleanup.
        for ((old, next) in pendingMoves) {
            if (next.isEmpty() && old in unreadableIds && old !in claimed &&
                old !in provisionalOwners && old !in filteredExactIds
            ) conflictedIds[old] = null
        }
        if (conflictedIds.isNotEmpty()) {
            val saved = ChannelIdRemapper.collectUserReferencedIds(db) + db.channelDao().savedChannelIds()
            if (conflictedIds.keys.any { it in saved }) {
                throw IOException("Multiple playlist feeds match a saved channel. Existing catalog retained.")
            }
            for ((old, replacement) in conflictedIds) {
                if (replacement != null) db.channelDao().retainStagedM3uId(stagingId, old, replacement)
            }
        }
        for ((old, next) in pendingMoves) {
            if (old in claimed || old in conflictedIds || next.isEmpty() || next !in claimed) continue
            if (db.channelDao().retainStagedM3uId(stagingId, next, old) == 1) claimed.add(old)
        }
    }

    /** A standalone import can recover an unreadable legacy ID from unique stored metadata. */
    fun prepare(channel: ChannelEntity): ChannelEntity = prepare(channel, staged = false)

    /** Playlist imports defer metadata-only recovery until [resolveStagedMoves] sees all siblings. */
    internal fun prepareForStaging(channel: ChannelEntity): ChannelEntity = prepare(channel, staged = true)

    private fun prepare(channel: ChannelEntity, staged: Boolean): ChannelEntity {
        val key = identity(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val matched = installedId(channel, key)
        val stable = if (matched == null) stableId(channel, key) else null
        if (stable != null && staged) trackUnreadableOwner(channel, stable)
        // The old secret may be gone, but a deterministic ID still identifies its feed.
        val installed = when {
            matched != null -> matched
            unreadableIds.isEmpty() -> null
            channel.channelId in unreadableIds -> channel.channelId
            stable != null && stable in unreadableIds && stable !in conflictedIds -> stable
            !staged -> uniqueMetadataId(channel)?.takeIf { it in unreadableIds }
            else -> null
        }
        val id = if (installed != null && claimed.add(installed)) {
            installed
        } else {
            claimUniqueId(stable ?: stableId(channel, key), channel.channelId, channel.sourceId)
        }
        if (installed == null && hasInstalledRows) {
            uniqueMetadataId(channel)?.let { old -> if (old !in claimed) noteMove(old, id) }
        }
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
        if (suggested !in reserved && claimed.add(suggested)) return suggested
        if (fallbackId !in reserved && claimed.add(fallbackId)) return fallbackId
        var suffix = 2
        while (true) {
            val candidate = SmartChannelMapper.makeDeterministicChannelId(sourceId, "$fallbackId#$suffix")
            if (candidate !in reserved && claimed.add(candidate)) return candidate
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
