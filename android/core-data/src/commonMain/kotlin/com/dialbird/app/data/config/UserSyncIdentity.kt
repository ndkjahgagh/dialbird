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
    private class Provider(val id: String, val type: SourceType, val key: String, val auth: SourceSecrets) {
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

    private suspend fun providers(): Map<String, Provider> = db.playlistSourceDao().getAll().mapNotNull { row ->
        val type = SourceType.fromString(row.sourceType)
        val auth = secrets.getSecrets(row.id)
        val fields = with(auth) {
            when (type) {
                SourceType.XTREAM -> listOf(xtreamBaseUrl, xtreamUsername)
                SourceType.DISPATCHARR -> listOf(dispatcharrUrl, dispatcharrProfile, xtreamUsername, dispatcharrApiUsername)
                SourceType.STALKER -> listOf(portalUrl, portalMac.uppercase(), portalUser)
                SourceType.M3U_PLAYLIST -> listOf(playlistUrl, exportHeaderName, exportHeaderValue)
                SourceType.HDHOMERUN -> listOf(hdhomerunHost)
            }
        }
        val raw = fields.first().trim().ifBlank { return@mapNotNull null }
        val endpoint = raw.toParsedHttpUrlOrNull()?.let {
            val path = if (type == SourceType.M3U_PLAYLIST) it.encodedPath else it.encodedPath.trimEnd('/')
            listOf(it.scheme, it.host.lowercase(), it.port.toString(), path, it.encodedQuery.orEmpty(), it.encodedUsername, it.encodedPassword)
        } ?: if (type == SourceType.HDHOMERUN) listOf(raw.lowercase()) else return@mapNotNull null
        Provider(row.id, type, digest(listOf(type.name) + endpoint + fields.drop(1)), auth)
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
        return payload.copy(sourceKeys = sources.mapValues { it.value.key }, channelKeys = keys)
    }

    // Resolve newly arrived favorites even when the receiving device has no preferences
    // yet. Walk only relevant sources in bounded pages, outside SMB locks and Room writes.
    suspend fun forLocalApply(payload: UserSyncPayload, snapshot: UserSyncPayload?): UserSyncPayload {
        if (payload.sourceKeys.isEmpty() && payload.channelKeys.isEmpty()) return payload
        val sources = providers()
        val localKeys = sources.mapValues { it.value.key }
        val known = payload.channelKeys.filter { (id, key) ->
            snapshot?.channelKeys?.get(id) == key && key.substringBefore(':') in localKeys.values
        }
        val wanted = (payload.channelKeys - known.keys).values.toHashSet()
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
        val channelMap = payload.channelKeys.mapNotNull { (id, key) ->
            matches[key]?.takeIf { it.isNotEmpty() }?.let { id to it }
        }.toMap() + known.keys.associateWith { it }
        return payload.translate(localKeys, channelMap, localOnly = true)
    }

    companion object {
        private fun digest(values: List<String>): String =
            values.joinToString("") { "${it.length}:$it" }.encodeUtf8().sha256().hex()

        /** Normalize competing edits to one key before timestamp resolution, including tombstones. */
        fun align(local: UserSyncPayload, remote: UserSyncPayload): UserSyncPayload {
            if (remote.sourceKeys.isEmpty() && remote.channelKeys.isEmpty()) return remote
            return remote.translate(local.sourceKeys, aliases(local.channelKeys, remote.channelKeys), localOnly = false)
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

        private val vodTypes = setOf("xc_vod", "xc_ser", "xc_ep", "st_vod", "st_ep")
        private val liveExtensions = setOf("ts", "m3u8", "mpegts", "mp4")
        private val liveTypes = setOf("live", "channel", "catchup")

        private fun UserSyncPayload.translate(
            localKeys: Map<String, String>,
            channels: Map<String, String>,
            localOnly: Boolean,
        ): UserSyncPayload {
            val sources = aliases(localKeys, sourceKeys)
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
                favorites = favorites.filter { available(it.channelId) }.map { it.copy(channelId = channel(it.channelId)) },
                channelPrefs = channelPrefs.filter { available(it.channelId) }.map {
                    it.copy(
                        channelId = channel(it.channelId),
                        backupChannelId = it.backupChannelId?.takeIf(::available)?.let(::channel),
                        backupChannelIds = it.backupChannelIds?.filter(::available)?.map(::channel),
                    )
                },
                followedProgrammes = followedProgrammes.filter { it.channelId == null || available(it.channelId) }
                    .map { it.copy(channelId = it.channelId?.let(::channel)) },
                watchProgress = watchProgress.mapNotNull {
                    val id = item(it.itemId, it.itemType) ?: return@mapNotNull null
                    it.copy(
                        itemId = id, itemKey = if (id == it.itemId) it.itemKey else "${it.itemType}:$id",
                        channelId = it.channelId?.takeIf(::available)?.let(::channel),
                    )
                },
                vodWatchlist = vodWatchlist.mapNotNull {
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
