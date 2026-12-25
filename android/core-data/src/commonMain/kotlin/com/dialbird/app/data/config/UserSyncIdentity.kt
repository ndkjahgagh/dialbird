package com.dialbird.app.data.config

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.ingest.M3uChannelStorage
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okio.ByteString.Companion.encodeUtf8

/**
 * Source IDs belong to a single installation. Only identities for rows referenced by
 * the encrypted snapshot travel with it. Do not match by title, channel number or tvg-id.
 */
internal class UserSyncIdentity(
    private val db: DialbirdDatabase,
    private val secrets: SourceSecretProvider,
) {
    private class Provider(
        val id: String,
        val type: SourceType,
        val key: String,
        val auth: SourceSecrets,
        val legacyKeys: List<String> = emptyList(),
    ) {
        fun channel(row: StoredStreamIdentity): String? {
            val ref = runCatching {
                StreamFieldCipher.open(row.streamRef, auth, allowLegacyPlaintext = true)
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
            val parts = when (type) {
                SourceType.XTREAM -> listOf(
                    if (ref.startsWith("xtream:live:") && ref.substringAfterLast('.').lowercase() in liveExtensions)
                        ref.substringBeforeLast('.') else ref,
                )
                SourceType.M3U_PLAYLIST -> M3uChannelStorage.identity(ref, row.tvgId, row.title, row.rawGroup)
                else -> listOf(ref)
            }
            return "$key:${digest(parts)}"
        }
    }

    /**
     * Rows this device already had when the sync started. A provider outage or unreadable secrets can
     * make their channel or source unidentifiable, which must not read as a removal by another device.
     */
    private class LocalRows(snapshot: UserSyncPayload, private val unidentifiedSources: Set<String>) {
        private val favorites = snapshot.favorites.filterNot { it.deleted }
            .mapTo(hashSetOf()) { it.profileId to it.channelId }
        private val followed = snapshot.followedProgrammes.filterNot { it.deleted }
            .mapTo(hashSetOf()) { Triple(it.profileId, it.id, it.channelId) }
        private val watchlist = snapshot.vodWatchlist.filterNot { it.deleted }
            .mapTo(hashSetOf()) { it.profileId to it.canonicalWatchlistItem().itemKey }

        operator fun contains(row: SyncedFavorite) = (row.profileId to row.channelId) in favorites
        operator fun contains(row: FollowedProgrammeRule) = Triple(row.profileId, row.id, row.channelId) in followed
        operator fun contains(row: VodWatchlistItem) = row.sourceId in unidentifiedSources &&
            (row.profileId to row.canonicalWatchlistItem().itemKey) in watchlist
    }

    private suspend fun providers(): Map<String, Provider> = db.playlistSourceDao().getAll().mapNotNull { row ->
        val type = SourceType.fromString(row.sourceType)
        val auth = secrets.getSecrets(row.id)
        val fields = with(auth) {
            when (type) {
                SourceType.XTREAM -> listOf(xtreamBaseUrl, xtreamUsername)
                // DA-7: Canonical Dispatcharr identity omits optional DVR API username so watch-only
                // and DVR-configured devices on the same server/profile/XC account sync seamlessly.
                SourceType.DISPATCHARR -> listOf(dispatcharrUrl, dispatcharrProfile, xtreamUsername)
                SourceType.STALKER -> listOf(portalUrl, portalMac.uppercase(), portalUser)
                SourceType.M3U_PLAYLIST -> listOf(playlistUrl, exportHeaderName, exportHeaderValue)
                SourceType.HDHOMERUN -> listOf(hdhomerunHost)
                SourceType.JELLYFIN_LIVE -> return@mapNotNull null
            }
        }
        val raw = fields.first().trim().ifBlank { return@mapNotNull null }
        val endpoint = raw.toParsedHttpUrlOrNull()?.let {
            val path = if (type == SourceType.M3U_PLAYLIST) it.encodedPath else it.encodedPath.trimEnd('/')
            listOf(it.scheme, it.host.lowercase(), it.port.toString(), path, it.encodedQuery.orEmpty(), it.encodedUsername, it.encodedPassword)
        } ?: if (type == SourceType.HDHOMERUN) listOf(raw.lowercase()) else return@mapNotNull null
        val canonicalKey = digest(listOf(type.name) + endpoint + fields.drop(1))
        val legacyKeys = if (type == SourceType.DISPATCHARR) {
            buildList {
                add(digest(listOf(type.name) + endpoint + listOf(auth.dispatcharrProfile, auth.xtreamUsername, auth.dispatcharrApiUsername)))
                if (auth.dispatcharrApiUsername.isNotEmpty()) {
                    add(digest(listOf(type.name) + endpoint + listOf(auth.dispatcharrProfile, auth.xtreamUsername, "")))
                }
            }.distinct().filter { it != canonicalKey }
        } else {
            emptyList()
        }
        Provider(row.id, type, canonicalKey, auth, legacyKeys)
    }.associateBy { it.id }

    suspend fun export(payload: UserSyncPayload): UserSyncPayload {
        val sources = providers()
        if (sources.isEmpty()) return payload
        val keys = mutableMapOf<String, String>()
        for (ids in payload.referencedChannels().chunked(256)) {
            for (row in db.channelDao().getByIds(ids)) {
                val provider = sources[row.sourceId] ?: continue
                val identity = StoredStreamIdentity(row.channelId, row.streamRef, row.tvgId, row.title, row.rawGroup)
                provider.channel(identity)?.let { keys[row.channelId] = it }
            }
        }
        val legacyMap = sources.mapNotNull { (id, provider) ->
            provider.legacyKeys.takeIf { it.isNotEmpty() }?.let { id to it }
        }.toMap()
        return payload.copy(
            sourceKeys = sources.mapValues { it.value.key },
            channelKeys = keys,
            legacySourceKeys = legacyMap,
        )
    }

    // Resolve newly arrived favorites even when the receiving device has no preferences
    // yet. Walk only relevant sources in bounded pages, outside SMB locks and Room writes.
    suspend fun forLocalApply(payload: UserSyncPayload, snapshot: UserSyncPayload?): UserSyncPayload {
        if (payload.sourceKeys.isEmpty() && payload.channelKeys.isEmpty()) return payload
        val sources = providers()
        val localKeys = sources.mapValues { it.value.key }
        val legacyToCanonical = buildLocalLegacyKeyMap(sources.values, payload, snapshot)
        val normalizedPayload = payload.normalizeLegacyKeys(legacyToCanonical)
        val normalizedSnapshot = snapshot?.normalizeLegacyKeys(legacyToCanonical)
        val known = normalizedPayload.channelKeys.filter { (id, key) ->
            normalizedSnapshot?.channelKeys?.get(id) == key && key.substringBefore(':') in localKeys.values
        }
        val wanted = (normalizedPayload.channelKeys - known.keys).values.toHashSet()
        val byProvider = wanted.mapTo(hashSetOf()) { it.substringBefore(':') }
        val matches = mutableMapOf<String, String>()
        val uniqueSources = sources.values.groupBy { it.key }
        for (key in byProvider) {
            val provider = uniqueSources[key]?.singleOrNull() ?: continue
            var after = ""
            while (true) {
                val page = db.channelDao().syncIdentityPage(provider.id, after)
                if (page.isEmpty()) break
                for (row in page) {
                    val identity = provider.channel(row) ?: continue
                    if (identity in wanted) {
                        matches[identity] = if (identity in matches) "" else row.channelId
                    }
                }
                after = page.last().channelId
                if (page.size < 256) break
            }
        }
        val channelMap = normalizedPayload.channelKeys.mapNotNull { (id, key) ->
            matches[key]?.takeIf { it.isNotEmpty() }?.let { id to it }
        }.toMap() + known.keys.associateWith { it }
        val existing = normalizedSnapshot?.let { local ->
            LocalRows(local, db.playlistSourceDao().getAll().mapTo(hashSetOf()) { it.id } - localKeys.keys)
        }
        return normalizedPayload.translate(localKeys, channelMap, localOnly = true, existing = existing)
    }

    private fun buildLocalLegacyKeyMap(
        localProviders: Collection<Provider>,
        vararg payloads: UserSyncPayload?,
    ): Map<String, String> {
        val owners = HashMap<String, MutableSet<String>>()
        for (provider in localProviders) {
            for (legacy in provider.legacyKeys) {
                if (legacy.isNotEmpty() && legacy != provider.key) {
                    owners.getOrPut(legacy) { LinkedHashSet() }.add(provider.key)
                }
            }
        }
        for (p in payloads) {
            if (p == null) continue
            for ((srcId, legacyList) in p.legacySourceKeys) {
                val canonical = p.sourceKeys[srcId] ?: continue
                for (legacy in legacyList) {
                    if (legacy.isNotEmpty() && legacy != canonical) {
                        owners.getOrPut(legacy) { LinkedHashSet() }.add(canonical)
                    }
                }
            }
        }
        return owners.mapNotNull { (legacy, canonicals) ->
            canonicals.singleOrNull()?.let { legacy to it }
        }.toMap()
    }

    companion object {
        private fun digest(values: List<String>): String =
            values.joinToString("") { "${it.length}:$it" }.encodeUtf8().sha256().hex()

        /** Normalize competing edits to one key before timestamp resolution, including tombstones. */
        fun align(local: UserSyncPayload, remote: UserSyncPayload): UserSyncPayload {
            if (remote.sourceKeys.isEmpty() && remote.channelKeys.isEmpty()) return remote
            val legacyToCanonical = buildPayloadLegacyKeyMap(local, remote)
            val normLocal = local.normalizeLegacyKeys(legacyToCanonical)
            val normRemote = remote.normalizeLegacyKeys(legacyToCanonical)
            return normRemote.translate(
                normLocal.sourceKeys,
                alignKeys(normLocal.channelKeys, normRemote.channelKeys),
                localOnly = false,
            )
        }

        private fun buildPayloadLegacyKeyMap(vararg payloads: UserSyncPayload): Map<String, String> {
            val owners = HashMap<String, MutableSet<String>>()
            for (p in payloads) {
                for ((srcId, legacyList) in p.legacySourceKeys) {
                    val canonical = p.sourceKeys[srcId] ?: continue
                    for (legacy in legacyList) {
                        if (legacy.isNotEmpty() && legacy != canonical) {
                            owners.getOrPut(legacy) { LinkedHashSet() }.add(canonical)
                        }
                    }
                }
            }
            return owners.mapNotNull { (legacy, canonicals) ->
                canonicals.singleOrNull()?.let { legacy to it }
            }.toMap()
        }

        private fun rewriteChannelKey(key: String, legacyToCanonical: Map<String, String>): String {
            val sep = key.indexOf(':')
            if (sep <= 0) return key
            val prefix = key.substring(0, sep)
            val canonical = legacyToCanonical[prefix] ?: return key
            return "$canonical${key.substring(sep)}"
        }

        private fun UserSyncPayload.normalizeLegacyKeys(legacyToCanonical: Map<String, String>): UserSyncPayload {
            if (legacyToCanonical.isEmpty()) return this
            var sourceChanged = false
            val nextSourceKeys = LinkedHashMap<String, String>(sourceKeys.size)
            for ((id, key) in sourceKeys) {
                val mapped = legacyToCanonical[key] ?: key
                if (mapped != key) sourceChanged = true
                nextSourceKeys[id] = mapped
            }
            var channelChanged = false
            val nextChannelKeys = LinkedHashMap<String, String>(channelKeys.size)
            for ((id, key) in channelKeys) {
                val mapped = rewriteChannelKey(key, legacyToCanonical)
                if (mapped != key) channelChanged = true
                nextChannelKeys[id] = mapped
            }
            if (!sourceChanged && !channelChanged) return this
            return copy(
                sourceKeys = if (sourceChanged) nextSourceKeys else sourceKeys,
                channelKeys = if (channelChanged) nextChannelKeys else channelKeys,
            )
        }

        private fun aliases(local: Map<String, String>, remote: Map<String, String>): Map<String, String> {
            val targets = local.keys.groupBy { local.getValue(it) }
            val incoming = remote.keys.groupBy { remote.getValue(it) }
            return remote.mapNotNull { (id, key) ->
                when {
                    local[id] == key -> id to id
                    id in local || incoming[key]?.size != 1 -> null
                    else -> targets[key]?.singleOrNull()?.let { id to it }
                }
            }.toMap()
        }

        private const val SYNC_DISAMBIG_MARKER = "~sync_"

        private fun disambiguateId(id: String, key: String, occupied: Set<String>): String {
            val base = id.substringBefore(SYNC_DISAMBIG_MARKER)
            val tag = key.take(16).ifEmpty { "0" }
            var candidate = "$base$SYNC_DISAMBIG_MARKER$tag"
            var n = 2
            while (candidate in occupied) {
                candidate = "$base$SYNC_DISAMBIG_MARKER$tag#$n"
                n++
            }
            return candidate
        }

        // Preserve colliding remote source/channel IDs under a deterministic digest-scoped key
        // during align() so merging local + remote never overwrites a different provider/channel
        // that happened to share the same local primary key.
        private fun alignKeys(local: Map<String, String>, remote: Map<String, String>): Map<String, String> {
            val direct = aliases(local, remote)
            val occupied = HashSet<String>(local.keys.size + remote.keys.size + direct.size)
            occupied.addAll(local.keys)
            occupied.addAll(remote.keys)
            occupied.addAll(direct.values)
            val out = LinkedHashMap<String, String>(remote.size)
            out.putAll(direct)
            for ((id, key) in remote) {
                if (id in out) continue
                if (id in local && local[id] != key) {
                    val disambiguated = disambiguateId(id, key, occupied)
                    occupied.add(disambiguated)
                    out[id] = disambiguated
                }
            }
            return out
        }

        private val vodTypes = setOf("xc_vod", "xc_ser", "xc_ep", "st_vod", "st_ep")
        // M3U VOD IDs (m3u_vod_*, m3u_ser_*, m3u_ep_*) embed redactionCtx.sourceId in a one-way
        // 16-hex SHA-256 digest of the tokenized stream ref / series key, and M3U VOD catalogs are
        // parsed strictly on-demand without Room persistence. Because sync payloads must never
        // expose stream URLs or match across playlists by title, M3U VOD cannot be translated
        // across independent installs with different sourceIds and is explicitly excluded here.
        private val m3uVodPrefixes = listOf("m3u_vod_", "m3u_ser_", "m3u_ep_")
        private fun isM3uVodId(id: String): Boolean = m3uVodPrefixes.any { id.startsWith(it) }
        private val liveExtensions = setOf("ts", "m3u8", "mpegts", "mp4")
        private val liveTypes = setOf("live", "channel", "catchup")

        private fun UserSyncPayload.translate(
            localKeys: Map<String, String>,
            channels: Map<String, String>,
            localOnly: Boolean,
            existing: LocalRows? = null,
        ): UserSyncPayload {
            val sources = if (localOnly) aliases(localKeys, sourceKeys) else alignKeys(localKeys, sourceKeys)
            fun available(id: String) = !localOnly || id !in channelKeys || id in channels
            fun channel(id: String) = channels[id] ?: id
            fun item(id: String, type: String): String? {
                val prefix = id.substringBefore(':')
                if (type in liveTypes) return if (available(prefix)) channel(prefix) + id.removePrefix(prefix) else null
                if (type !in setOf("iptv_vod", "vod") || prefix !in vodTypes) return id
                val source = id.substringAfter(':').substringBefore(':')
                val target = sources[source] ?: return if (localOnly && source in sourceKeys) null else id
                return "$prefix:$target:" + id.substringAfter("$prefix:$source:")
            }
            return copy(
                sourceKeys = sourceKeys.mapKeys { sources[it.key] ?: it.key },
                channelKeys = channelKeys.mapKeys { channel(it.key) },
                legacySourceKeys = legacySourceKeys.mapKeys { sources[it.key] ?: it.key },
                favorites = favorites.filter { available(it.channelId) || (existing != null && it in existing) }.map { it.copy(channelId = channel(it.channelId)) },
                channelPrefs = channelPrefs.filter { available(it.channelId) }.map {
                    it.copy(
                        channelId = channel(it.channelId),
                        backupChannelId = it.backupChannelId?.takeIf(::available)?.let(::channel),
                        backupChannelIds = it.backupChannelIds?.filter(::available)?.map(::channel),
                    )
                },
                followedProgrammes = followedProgrammes.filter { it.channelId == null || available(it.channelId) || (existing != null && it in existing) }
                    .map { it.copy(channelId = it.channelId?.let(::channel)) },
                watchProgress = watchProgress.mapNotNull {
                    val id = item(it.itemId, it.itemType) ?: return@mapNotNull null
                    it.copy(
                        itemId = id, itemKey = if (id == it.itemId) it.itemKey else "${it.itemType}:$id",
                        channelId = it.channelId?.takeIf(::available)?.let(::channel),
                    )
                },
                vodWatchlist = vodWatchlist.mapNotNull {
                    if (existing != null && it in existing) return@mapNotNull it
                    if (isM3uVodId(it.itemId)) {
                        val rawSrc = it.sourceId
                        val origSrc = rawSrc.substringBefore(SYNC_DISAMBIG_MARKER)
                        val embeddedPrefix = rawSrc.substringAfter(SYNC_DISAMBIG_MARKER, "").substringBefore('#')
                        if (!localOnly) {
                            if (SYNC_DISAMBIG_MARKER in rawSrc) {
                                val localDigest = localKeys[origSrc]
                                return@mapNotNull if (localDigest != null && embeddedPrefix.isNotEmpty() && localDigest.startsWith(embeddedPrefix)) {
                                    val key = "${watchlistKind(it.itemKind, origSrc)}:$origSrc:${it.itemId}"
                                    it.copy(sourceId = origSrc, itemKey = key)
                                } else {
                                    it
                                }
                            }
                            val mapped = sources[rawSrc]
                            if (mapped == null || mapped == rawSrc) return@mapNotNull it
                            val remoteDigest = sourceKeys[rawSrc] ?: return@mapNotNull it
                            val pinnedSrc = if (SYNC_DISAMBIG_MARKER in mapped && mapped.substringBefore(SYNC_DISAMBIG_MARKER) == origSrc) {
                                mapped
                            } else {
                                "$origSrc$SYNC_DISAMBIG_MARKER${remoteDigest.take(16)}"
                            }
                            val key = "${watchlistKind(it.itemKind, pinnedSrc)}:$pinnedSrc:${it.itemId}"
                            return@mapNotNull it.copy(sourceId = pinnedSrc, itemKey = key)
                        } else {
                            val localDigest = localKeys[origSrc] ?: return@mapNotNull null
                            val digestMatches = if (SYNC_DISAMBIG_MARKER in rawSrc) {
                                val keyMatch = sourceKeys[rawSrc]?.let { k -> k == localDigest } ?: true
                                keyMatch && embeddedPrefix.isNotEmpty() && localDigest.startsWith(embeddedPrefix)
                            } else {
                                rawSrc in sourceKeys && sourceKeys[rawSrc] == localDigest
                            }
                            if (!digestMatches) return@mapNotNull null
                            return@mapNotNull if (rawSrc == origSrc) {
                                it
                            } else {
                                val key = "${watchlistKind(it.itemKind, origSrc)}:$origSrc:${it.itemId}"
                                it.copy(sourceId = origSrc, itemKey = key)
                            }
                        }
                    }
                    val src = sources[it.sourceId] ?: return@mapNotNull if (localOnly && it.sourceId in sourceKeys) null else it
                    val id = item(it.itemId, "iptv_vod") ?: return@mapNotNull null
                    val key = "${watchlistKind(it.itemKind, src)}:$src:$id"
                    it.copy(itemId = id, sourceId = src, itemKey = key)
                },
            )
        }
    }
}

internal fun UserSyncPayload.referencedChannels() = buildSet {
    favorites.forEach { add(it.channelId) }
    channelPrefs.forEach {
        add(it.channelId)
        it.backupChannelId?.let(::add)
        addAll(it.backupChannelIds.orEmpty())
    }
    watchProgress.forEach {
        it.channelId?.let(::add)
        if (it.itemType in setOf("catchup", "live", "channel")) add(it.itemId.substringBefore(':'))
    }
    followedProgrammes.forEach { it.channelId?.let(::add) }
}
